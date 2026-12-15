"""전사 결과 LLM 교정 도구(2026-12-08).
설계: Documents/전사 LLM 교정·사람별 힌트.md 3절.

- API 과금 없이 로컬에 설치된 `claude -p` 또는 `agy -p` CLI를 직접 호출해 구독 사용량 안에서 교정한다.
- 잘못 들은 단어·고유명사·띄어쓰기만 고치고, 바뀐 구절 짝만 교정 층(JSON)으로 저장한다.
- 자동 전사·대기열에는 넣지 않고, 사용자가 직접 실행한다.

사용 예:
  # 로컬 JSON 파일 교정 (테스트·비교용)
  python llm_correct.py --in hyp.json --out corr.json --provider agy --participants "안재겸,이현우"

  # 서버 녹음 교정 후 교정 층 업로드
  python llm_correct.py --device laptop --file "2026-12-07/..." --pipeline whisper-cpp@2#1 --provider claude
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
import evalmetrics as EM
import person_hints as PH

DEFAULT_MAX_SEGS = 80
DEFAULT_MAX_CHARS = 6000
DEFAULT_CTX_BEFORE = 5
DEFAULT_CTX_AFTER = 3
DEFAULT_TIMEOUT_SEC = 180

_QUOTA_PATTERNS = (
    "rate limit",
    "usage limit",
    "quota",
    "limit reached",
    "out of credits",
    "too many requests",
    "429",
    "overloaded",
    "capacity",
    "exhausted",
    "한도",
    "토큰이",
)

_CODE_FENCE_RE = re.compile(r"```(?:json)?\s*([\s\S]*?)```", re.IGNORECASE)


class ProviderError(RuntimeError):
    """LLM CLI 실행 실패."""

    def __init__(self, message: str, *, kind: str = "error", provider: str = ""):
        super().__init__(message)
        self.kind = kind  # "quota" | "timeout" | "not_found" | "parse" | "error"
        self.provider = provider


def segment_hash(segments: list[dict]) -> str:
    """구간 목록의 (seq, startMs, text) 기반 해시(16자). 재전사 여부 판별용."""
    h = hashlib.sha256()
    for idx, s in enumerate(segments):
        seq = s.get("seq") if isinstance(s.get("seq"), int) else idx
        start = int(s.get("startMs", 0))
        text = s.get("text") or ""
        h.update(f"{seq}|{start}|{text}\n".encode("utf-8"))
    return h.hexdigest()[:16]


def chunk_segments(
    segments: list[dict],
    *,
    max_segs: int = DEFAULT_MAX_SEGS,
    max_chars: int = DEFAULT_MAX_CHARS,
    ctx_before: int = DEFAULT_CTX_BEFORE,
    ctx_after: int = DEFAULT_CTX_AFTER,
) -> list[dict]:
    """구간 목록을 청크로 나누고 앞뒤 문맥 구간을 겹쳐 붙인다."""
    if not segments:
        return []
    indexed = []
    for idx, s in enumerate(segments):
        ns = dict(s)
        if not isinstance(ns.get("seq"), int):
            ns["seq"] = idx
        indexed.append(ns)

    ranges: list[tuple[int, int]] = []
    start = 0
    n = len(indexed)
    while start < n:
        end = start
        chars = 0
        while end < n and (end - start) < max_segs:
            seg_len = len(indexed[end].get("text") or "")
            if end > start and chars + seg_len > max_chars:
                break
            chars += seg_len
            end += 1
        ranges.append((start, end))
        start = end

    chunks = []
    for s, e in ranges:
        chunks.append({
            "before": indexed[max(0, s - ctx_before):s],
            "targets": indexed[s:e],
            "after": indexed[e:min(n, e + ctx_after)],
        })
    return chunks


def _fmt_seg_line(s: dict) -> str:
    spk = (s.get("speaker") or "").strip()
    prefix = f"[{s['seq']}]" + (f" {spk}:" if spk else "")
    return f"{prefix} {s.get('text') or ''}"


def build_prompt(
    chunk: dict,
    *,
    participants: list[str] | None = None,
    vocab_hints: dict | None = None,
    person_hints: dict[str, list[str]] | None = None,
    custom_instructions: str | None = None,
    system_contract: str | None = None,
) -> str:
    """교정 규칙·컨텍스트·청크 구간을 담은 프롬프트를 만든다."""
    if custom_instructions and custom_instructions.strip():
        lines = [custom_instructions.strip()]
        if system_contract and system_contract.strip():
            lines.append(system_contract.strip())
        lines.append("")
    else:
        lines = [
            "당신은 한국어 음성 전사(STT) 오인식 교정기입니다.",
            "아래 규칙을 반드시 지키세요:",
            "1. 잘못 들은 단어, 고유명사(인명·지명·서비스명·전문용어), 띄어쓰기 오류만 고칩니다.",
            "2. 문장부호만 바꾸거나, 말투를 다듬거나, 구어체를 문어체로 바꾸거나, 없는 말을 덧붙이지 마세요.",
            "3. 화자 이름, 구간 번호(seq), 구간 순서는 바꾸지 마세요.",
            "4. 문맥상 확실히 오인식인 부분만 고치고, 애매하면 원문을 유지하세요.",
            "5. 오직 [교정 대상] 구간만 교정하세요. [앞 문맥]과 [뒤 문맥]은 참고용입니다.",
            "6. 반드시 아래 JSON 형식만 출력하세요(설명·인사말·마크다운 금지):",
            '{"edits": [{"seq": 3, "pairs": [{"from": "원문 속 바꿀 구절", "to": "고친 구절"}]}]}',
            '바꿀 내용이 없으면 {"edits": []} 만 출력하세요.',
            '각 "from"은 해당 seq 원문에 그대로 존재하는 부분 문자열이어야 합니다.',
            "",
        ]

    ctx_parts = []
    if participants:
        ctx_parts.append("참가자 이름: " + ", ".join(p for p in participants if p))
    if vocab_hints:
        prompt_terms = (vocab_hints.get("prompt") or "").strip()
        if prompt_terms:
            ctx_parts.append("단어장 힌트: " + prompt_terms)
        fixes = vocab_hints.get("fixes") or []
        if fixes:
            fix_strs = [f"{f.get('wrong')}→{f.get('right') or f.get('text')}" for f in fixes[:30] if f.get("wrong")]
            if fix_strs:
                ctx_parts.append("자주 틀리는 표현: " + ", ".join(fix_strs))
    if person_hints:
        for person, words in person_hints.items():
            if words:
                ctx_parts.append(f"사람별 단어({person}): " + ", ".join(words[:20]))
    if ctx_parts:
        lines.append("## 참고 정보")
        lines.extend(ctx_parts)
        lines.append("")

    if chunk.get("before"):
        lines.append("## [앞 문맥 — 참고만]")
        lines.extend(_fmt_seg_line(s) for s in chunk["before"])
        lines.append("")

    lines.append("## [교정 대상]")
    lines.extend(_fmt_seg_line(s) for s in chunk["targets"])
    lines.append("")

    if chunk.get("after"):
        lines.append("## [뒤 문맥 — 참고만]")
        lines.extend(_fmt_seg_line(s) for s in chunk["after"])
        lines.append("")

    return "\n".join(lines)


def _extract_json_object(text: str) -> dict:
    """문자열(래퍼 JSON·코드펜스·잡문 포함 가능)에서 edits JSON 객체를 뽑는다."""
    raw = (text or "").strip()
    if not raw:
        raise ProviderError("빈 응답을 받았습니다.", kind="parse")

    # 1) 전체가 JSON인 경우 (CLI --output-format json 래퍼 처리 포함)
    try:
        obj = json.loads(raw)
        if isinstance(obj, dict):
            if "edits" in obj:
                return obj
            for key in ("result", "response", "text", "content", "output"):
                val = obj.get(key)
                if isinstance(val, dict) and "edits" in val:
                    return val
                if isinstance(val, str) and val.strip():
                    return _extract_json_object(val)
    except ValueError:
        pass

    # 2) 코드펜스 안의 JSON
    for m in _CODE_FENCE_RE.finditer(raw):
        try:
            obj = json.loads(m.group(1).strip())
            if isinstance(obj, dict) and "edits" in obj:
                return obj
        except ValueError:
            continue

    # 3) 첫 '{'부터 마지막 '}'까지
    lo = raw.find("{")
    hi = raw.rfind("}")
    if lo >= 0 and hi > lo:
        try:
            obj = json.loads(raw[lo:hi + 1])
            if isinstance(obj, dict) and "edits" in obj:
                return obj
        except ValueError:
            pass

    raise ProviderError(f"JSON 응답을 해석하지 못했습니다: {raw[:200]}", kind="parse")


def _is_punct_only_change(src: str, dst: str) -> bool:
    """문장부호·대소문자만 바뀐 변경인지 판별한다(띄어쓰기 변경은 허용)."""
    return EM.normalize_text(src, keep_space=True) == EM.normalize_text(dst, keep_space=True)


def validate_chunk_edits(raw_obj: dict, targets: list[dict]) -> tuple[list[dict], list[str]]:
    """LLM이 반환한 edits를 검증·정제해 (유효한 edits, 버린 사유 목록)을 돌려준다."""
    by_seq = {s["seq"]: s for s in targets}
    valid_by_seq: dict[int, list[dict]] = {}
    dropped: list[str] = []

    raw_edits = raw_obj.get("edits")
    if not isinstance(raw_edits, list):
        return [], ["edits가 배열이 아님"]

    for item in raw_edits:
        if not isinstance(item, dict):
            continue
        seq = item.get("seq")
        if not isinstance(seq, int) or seq not in by_seq:
            dropped.append(f"대상 밖 seq={seq}")
            continue
        seg = by_seq[seq]
        cur_text = seg.get("text") or ""
        pairs = item.get("pairs")
        if not isinstance(pairs, list):
            continue
        for p in pairs:
            if not isinstance(p, dict):
                continue
            src = p.get("from")
            dst = p.get("to")
            if not isinstance(src, str) or not isinstance(dst, str) or not src:
                dropped.append(f"seq={seq}: 빈/잘못된 짝")
                continue
            if src == dst:
                continue
            if _is_punct_only_change(src, dst):
                dropped.append(f"seq={seq}: 문장부호만 변경({src!r}→{dst!r})")
                continue
            if len(dst) > len(src) * 3 + 12:
                dropped.append(f"seq={seq}: 과도한 길이 증가({src!r}→{dst!r})")
                continue
            if src not in cur_text:
                dropped.append(f"seq={seq}: 원문에 없음({src!r})")
                continue
            cur_text = cur_text.replace(src, dst, 1)
            valid_by_seq.setdefault(seq, []).append({"from": src, "to": dst})

    out = []
    for s in targets:
        seq = s["seq"]
        if seq in valid_by_seq:
            out.append({
                "seq": seq,
                "startMs": int(s.get("startMs", 0)),
                "pairs": valid_by_seq[seq],
            })
    return out, dropped


def _looks_like_quota(text: str) -> bool:
    low = (text or "").lower()
    return any(pat in low for pat in _QUOTA_PATTERNS)


def build_cli_command(provider: str, *, prompt: str = "", model: str | None = None) -> tuple[list[str], str | None]:
    """프로바이더별 (명령줄, stdin 입력)을 만든다.
    - claude: -p + stdin으로 프롬프트 전달
    - agy: --output-format json -p <prompt> 인자로 직접 전달(stdin 미수신)
    """
    if provider == "claude":
        exe = shutil.which("claude") or "claude"
        cmd = [exe, "-p", "--output-format", "json", "--no-session-persistence", "--tools", ""]
        if model:
            cmd += ["--model", model]
        return cmd, prompt
    if provider == "agy":
        exe = shutil.which("agy") or "agy"
        cmd = [exe, "--output-format", "json"]
        if model:
            cmd += ["--model", model]
        cmd += ["-p", prompt]
        return cmd, None
    raise ValueError(f"지원하지 않는 제공자: {provider} (claude 또는 agy)")


def run_provider(
    provider: str,
    prompt: str,
    *,
    model: str | None = None,
    timeout_sec: int = DEFAULT_TIMEOUT_SEC,
    runner=subprocess.run,
) -> dict:
    """로컬 CLI(`claude` 또는 `agy`)를 호출해 edits JSON 객체를 받는다."""
    cmd, stdin_text = build_cli_command(provider, prompt=prompt, model=model)
    try:
        proc = runner(
            cmd,
            input=stdin_text,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout_sec,
        )
    except FileNotFoundError as e:
        raise ProviderError(f"{provider} CLI를 찾을 수 없습니다: {e}", kind="not_found", provider=provider) from e
    except subprocess.TimeoutExpired as e:
        raise ProviderError(f"{provider} 응답 시간 초과({timeout_sec}초)", kind="timeout", provider=provider) from e

    combined = (proc.stderr or "") + "\n" + (proc.stdout or "")
    if proc.returncode != 0:
        if _looks_like_quota(combined):
            raise ProviderError(f"{provider} 사용량 한도에 걸렸습니다: {combined.strip()[:240]}", kind="quota", provider=provider)
        raise ProviderError(f"{provider} 실행 실패(코드 {proc.returncode}): {combined.strip()[:240]}", kind="error", provider=provider)

    # CLI가 exit 0이어도 is_error: true로 한도 메시지를 돌려줄 수 있다
    try:
        outer = json.loads((proc.stdout or "").strip())
        if isinstance(outer, dict) and outer.get("is_error"):
            msg = str(outer.get("result") or outer.get("error") or proc.stdout)[:240]
            kind = "quota" if _looks_like_quota(msg) else "error"
            raise ProviderError(f"{provider} 오류: {msg}", kind=kind, provider=provider)
    except ValueError:
        pass

    return _extract_json_object(proc.stdout or "")


def fetch_remote_prompt(api_call, key: str = "stt_correct") -> tuple[str | None, str | None]:
    """SecondBrainApi 프롬프트 편집기에 저장된 (본문, 잠금 출력 계약)을 가져온다. 실패 시 (None, None)."""
    try:
        obj = api_call("GET", f"/api/ai/prompts/{urllib.parse.quote(key)}")
        if isinstance(obj, dict):
            body = (obj.get("body") or "").strip() or None
            contract = (obj.get("systemContract") or "").strip() or None
            return body, contract
    except Exception:
        pass
    return None, None


def run_provider_via_worker(
    api_call,
    provider: str,
    prompt: str,
    *,
    system_prompt: str = "",
    model: str | None = None,
    timeout_sec: int = DEFAULT_TIMEOUT_SEC,
    poll_interval: float = 1.0,
    sleep_fn=time.sleep,
) -> dict:
    """범용 구독 AI 워커 잡 큐(/api/ai/jobs)를 통해 교정 JSON을 받는다."""
    job = api_call("POST", "/api/ai/jobs", {
        "kind": "stt_correct",
        "lane": "batch",
        "priority": 10,
        "provider": provider,
        "model": model,
        "executionMode": "structured",
        "sessionPolicy": "stateless",
        "promptKey": "stt_correct",
        "systemPrompt": system_prompt,
        "userPrompt": prompt,
    })
    job_id = job["id"] if isinstance(job, dict) else None
    if not job_id:
        raise ProviderError("워커 잡 생성 응답에 id가 없습니다.", kind="error", provider=provider)

    deadline = time.monotonic() + max(5, timeout_sec)
    while time.monotonic() < deadline:
        cur = api_call("GET", f"/api/ai/jobs/{job_id}")
        status = (cur.get("status") or "").lower() if isinstance(cur, dict) else ""
        if status == "done":
            out_json = cur.get("outputJson")
            if isinstance(out_json, dict) and "edits" in out_json:
                return out_json
            return _extract_json_object(cur.get("outputText") or "")
        if status == "rate_limited":
            raise ProviderError(
                cur.get("error") or f"{provider} 사용량 한도에 걸렸습니다.",
                kind="quota",
                provider=provider,
            )
        if status in ("auth_required", "failed", "cancelled"):
            err_kind = cur.get("errorKind") or ("auth" if status == "auth_required" else "error")
            raise ProviderError(
                cur.get("error") or f"{provider} 워커 잡 실패({status})",
                kind=err_kind,
                provider=provider,
            )
        sleep_fn(poll_interval)

    raise ProviderError(f"{provider} 워커 잡 #{job_id} 응답 시간 초과({timeout_sec}초)", kind="timeout", provider=provider)


def correct_segments(
    segments: list[dict],
    *,
    provider: str = "claude",
    model: str | None = None,
    participants: list[str] | None = None,
    vocab_hints: dict | None = None,
    person_hints: dict[str, list[str]] | None = None,
    custom_instructions: str | None = None,
    system_contract: str | None = None,
    via_worker: bool = False,
    api_call=None,
    max_segs: int = DEFAULT_MAX_SEGS,
    max_chars: int = DEFAULT_MAX_CHARS,
    ctx_before: int = DEFAULT_CTX_BEFORE,
    ctx_after: int = DEFAULT_CTX_AFTER,
    timeout_sec: int = DEFAULT_TIMEOUT_SEC,
    on_progress=None,
    runner=subprocess.run,
) -> dict:
    """구간 목록 전체를 청킹해 LLM 교정 층 객체를 만든다."""
    chunks = chunk_segments(
        segments,
        max_segs=max_segs,
        max_chars=max_chars,
        ctx_before=ctx_before,
        ctx_after=ctx_after,
    )
    all_edits: list[dict] = []
    all_dropped: list[str] = []
    total = len(chunks)

    for idx, ch in enumerate(chunks, 1):
        if on_progress:
            on_progress(round((idx - 1) / max(total, 1) * 100.0, 1), f"LLM 교정 청크 {idx}/{total}")
        prompt = build_prompt(
            ch,
            participants=participants,
            vocab_hints=vocab_hints,
            person_hints=person_hints,
            custom_instructions=custom_instructions,
            system_contract=system_contract,
        )
        if via_worker:
            if api_call is None:
                raise ValueError("via_worker=True일 때 api_call이 필요합니다.")
            raw_obj = run_provider_via_worker(
                api_call, provider, prompt, model=model, timeout_sec=timeout_sec
            )
        else:
            raw_obj = run_provider(provider, prompt, model=model, timeout_sec=timeout_sec, runner=runner)
        edits, dropped = validate_chunk_edits(raw_obj, ch["targets"])
        all_edits.extend(edits)
        all_dropped.extend(dropped)

    if on_progress:
        on_progress(100.0, "LLM 교정 완료")

    return {
        "provider": provider,
        "model": model,
        "segmentHash": segment_hash(segments),
        "chunks": total,
        "edits": all_edits,
        "dropped": all_dropped,
    }


def _api_call():
    """analyze.py와 동일한 API 클라이언트(sbpaths.api_json + Authorization: Bearer)."""
    from analyze import api
    return api()


def _parse_pipeline_spec(spec: str) -> tuple[str, str, int]:
    body, _, sv = spec.partition("#")
    name, _, ver = body.partition("@")
    if not name or not ver:
        raise ValueError(f"파이프라인 형식은 name@version#settingsVersion: {spec}")
    return name, ver, int(sv) if sv else 1


def main():
    ap = argparse.ArgumentParser(description="전사 결과 LLM 교정(claude -p / agy -p)")
    ap.add_argument("--provider", choices=("claude", "agy"), default="claude", help="LLM CLI 제공자(기본 claude)")
    ap.add_argument("--model", help="선택적 모델 이름")
    ap.add_argument("--in", dest="in_path", help="로컬 전사 결과 JSON 경로")
    ap.add_argument("--out", dest="out_path", help="교정 층 JSON 저장 경로")
    ap.add_argument("--hints", help="로컬 단어장 힌트 JSON 경로")
    ap.add_argument("--participants", help="참가자 이름(쉼표 구분)")
    ap.add_argument("--device", help="서버 모드: 녹음 device")
    ap.add_argument("--file", dest="rec_file", help="서버 모드: 녹음 file")
    ap.add_argument("--pipeline", help="서버 모드: name@version#settingsVersion")
    ap.add_argument("--max-segs", type=int, default=DEFAULT_MAX_SEGS)
    ap.add_argument("--max-chars", type=int, default=DEFAULT_MAX_CHARS)
    ap.add_argument("--timeout", type=int, default=DEFAULT_TIMEOUT_SEC)
    ap.add_argument("--via-worker", action="store_true", help="로컬 CLI 대신 homedesk 범용 AI 워커(/api/ai/jobs)로 실행")
    ap.add_argument("--progress-json", action="store_true", help="@@progress JSON 줄 출력")
    a = ap.parse_args()

    try:
        sys.stdout.reconfigure(encoding="utf-8", line_buffering=True)
    except (AttributeError, ValueError):
        pass

    def emit_progress(pct: float, text: str):
        if a.progress_json:
            print("@@progress " + json.dumps({"percent": pct, "text": text}, ensure_ascii=False), flush=True)
        else:
            print(f"[{pct:5.1f}%] {text}", file=sys.stderr, flush=True)

    participants = [p.strip() for p in (a.participants or "").split(",") if p.strip()]
    vocab_hints = json.loads(Path(a.hints).read_text(encoding="utf-8")) if a.hints else None

    if a.in_path:
        rows = EM.load_eval_rows(Path(a.in_path))
        if not rows:
            sys.exit("입력 JSON에 구간이 없습니다.")
        segs = rows[0]["segments"]
        if not participants:
            seen = []
            for s in segs:
                spk = (s.get("speaker") or "").strip()
                if spk and spk != "나" and spk not in seen:
                    seen.append(spk)
            participants = seen
        try:
            result = correct_segments(
                segs,
                provider=a.provider,
                model=a.model,
                participants=participants,
                vocab_hints=vocab_hints,
                max_segs=a.max_segs,
                max_chars=a.max_chars,
                timeout_sec=a.timeout,
                on_progress=emit_progress,
            )
        except ProviderError as e:
            print(json.dumps({"error": str(e), "kind": e.kind, "provider": e.provider}, ensure_ascii=False), file=sys.stderr)
            sys.exit(2 if e.kind == "quota" else 1)

        out_text = json.dumps(result, ensure_ascii=False, indent=2)
        if a.out_path:
            Path(a.out_path).write_text(out_text, encoding="utf-8")
        else:
            print(out_text)
        return

    if not (a.device and a.rec_file and a.pipeline):
        ap.error("--in 또는 (--device, --file, --pipeline)을 지정하세요.")

    call = _api_call()
    p_name, p_ver, p_sv = _parse_pipeline_spec(a.pipeline)
    qs = urllib.parse.urlencode({
        "device": a.device,
        "file": a.rec_file,
        "pipeline": p_name,
        "version": p_ver,
        "settingsVersion": p_sv,
    })
    detail = call("GET", f"/api/recordings/detail?{qs}")
    if not detail:
        sys.exit("해당 녹음 분석 결과를 찾지 못했습니다.")
    segs = detail[0].get("segments") or []
    if not segs:
        sys.exit("전사 구간이 비어 있습니다.")

    if not participants:
        seen = []
        for s in segs:
            spk = (s.get("speaker") or "").strip()
            if spk and spk != "나" and spk not in seen:
                seen.append(spk)
        participants = seen

    if vocab_hints is None:
        try:
            vocab_hints = call("POST", "/api/vocab/pick", {"people": participants, "max": 30, "maxChars": 400})
        except Exception:
            vocab_hints = None

    person_hints_map = None
    try:
        all_ph = PH.load_from_api(call)
        relevant = {p: all_ph[p] for p in [*participants, "나"] if p in all_ph}
        if relevant:
            person_hints_map = relevant
    except Exception:
        person_hints_map = None

    remote_body, remote_contract = fetch_remote_prompt(call, "stt_correct")

    try:
        result = correct_segments(
            segs,
            provider=a.provider,
            model=a.model,
            participants=participants,
            vocab_hints=vocab_hints,
            person_hints=person_hints_map,
            custom_instructions=remote_body,
            system_contract=remote_contract,
            via_worker=a.via_worker,
            api_call=call,
            max_segs=a.max_segs,
            max_chars=a.max_chars,
            timeout_sec=a.timeout,
            on_progress=emit_progress,
        )
    except ProviderError as e:
        print(json.dumps({"error": str(e), "kind": e.kind, "provider": e.provider}, ensure_ascii=False), file=sys.stderr)
        sys.exit(2 if e.kind == "quota" else 1)

    flat_edits = []
    for item in result["edits"]:
        for pair in item["pairs"]:
            flat_edits.append({
                "seq": item["seq"],
                "startMs": item["startMs"],
                "originalPhrase": pair["from"],
                "correctedPhrase": pair["to"],
            })

    saved = call("PUT", "/api/recordings/llm-correction", {
        "device": a.device,
        "file": a.rec_file,
        "pipeline": p_name,
        "version": p_ver,
        "settingsVersion": p_sv,
        "provider": result["provider"],
        "model": result["model"],
        "segmentHash": result["segmentHash"],
        "edits": flat_edits,
    })
    print(json.dumps(saved, ensure_ascii=False))


if __name__ == "__main__":
    main()
