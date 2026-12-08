"""전사 정확도 지표(CER·공백 CER·WER·용어 적중률) 계산(2026-12-08).
설계: Documents/전사 LLM 교정·사람별 힌트.md 2절.

외부 의존성 없이 표준 라이브러리만 사용한다.
- 정규화: 문장부호(.,?! 등)를 떼고 비교한다. 공백 제외 CER(소리 오인식)과 공백 포함 CER(띄어쓰기 포함)을 함께 낸다.
- 매칭: 정답 구간(ref)과 예측 구간(hyp)을 시간 겹침으로 맞춘다.
  한 예측 구간이 여러 정답 구간에 걸치면 가장 많이 겹치는 정답 구간 하나에 배정한다.
  양쪽에 speaker(또는 speakerId)가 있으면 같은 화자끼리만 맞춘다(디스코드 동시 발화 대응).
"""
from __future__ import annotations

import json
import re
from pathlib import Path

_PUNCT_RE = re.compile(r"[^\w\s]", re.UNICODE)
_SPACE_RE = re.compile(r"\s+")


def normalize_text(text: str, *, keep_space: bool) -> str:
    """문장부호를 제거하고 소문자·공백을 정규화한다."""
    s = _PUNCT_RE.sub("", (text or "").lower())
    s = _SPACE_RE.sub(" ", s).strip()
    return s if keep_space else s.replace(" ", "")


def edit_distance(ref: list | str, hyp: list | str) -> int:
    """Levenshtein 편집 거리(치환·삭제·삽입 각 1)."""
    n, m = len(ref), len(hyp)
    if n == 0:
        return m
    if m == 0:
        return n
    if n < m:
        ref, hyp = hyp, ref
        n, m = m, n
    prev = list(range(m + 1))
    for i in range(1, n + 1):
        rc = ref[i - 1]
        curr = [i] + [0] * m
        for j in range(1, m + 1):
            cost = 0 if rc == hyp[j - 1] else 1
            curr[j] = min(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
        prev = curr
    return prev[m]


def _speaker_key(seg: dict) -> str | None:
    v = seg.get("speakerId") or seg.get("speaker")
    if v is None:
        return None
    s = str(v).strip()
    return s if s else None


def _overlap_ms(a: dict, b: dict) -> int:
    start = max(int(a.get("startMs", 0)), int(b.get("startMs", 0)))
    end = min(int(a.get("endMs", 0)), int(b.get("endMs", 0)))
    return max(0, end - start)


def align_segments(refs: list[dict], hyps: list[dict]) -> list[tuple[dict, list[dict]]]:
    """정답 구간마다 겹치는 예측 구간을 배정한다.
    한 예측 구간은 가장 많이 겹치는 정답 구간 하나에만 속한다.
    양쪽 모두 화자 정보가 있으면 같은 화자끼리만 겹침을 인정한다.
    """
    if not refs:
        return []
    buckets: list[list[dict]] = [[] for _ in refs]
    for h in hyps:
        h_spk = _speaker_key(h)
        best_idx = -1
        best_ov = 0
        for idx, r in enumerate(refs):
            r_spk = _speaker_key(r)
            if r_spk and h_spk and r_spk != h_spk:
                continue
            ov = _overlap_ms(r, h)
            if ov > best_ov:
                best_ov = ov
                best_idx = idx
        if best_idx >= 0:
            buckets[best_idx].append(h)
    for b in buckets:
        b.sort(key=lambda s: (int(s.get("startMs", 0)), int(s.get("endMs", 0))))
    return list(zip(refs, buckets))


def shift_and_filter_refs(refs: list[dict], start_sec: float | None, duration_sec: float | None) -> list[dict]:
    """원본 녹음 기준 시각의 정답 구간을 --start/--duration 조각 기준 시각(0부터)으로 옮긴다."""
    if start_sec is None and duration_sec is None:
        return [dict(r) for r in refs]
    start_ms = int(round((start_sec or 0.0) * 1000))
    end_ms = start_ms + int(round(duration_sec * 1000)) if duration_sec is not None else None
    out = []
    for r in refs:
        rs = int(r.get("startMs", 0))
        re_ = int(r.get("endMs", rs))
        if re_ <= start_ms:
            continue
        if end_ms is not None and rs >= end_ms:
            continue
        nr = dict(r)
        nr["startMs"] = max(0, rs - start_ms)
        nr["endMs"] = max(nr["startMs"], (min(re_, end_ms) if end_ms is not None else re_) - start_ms)
        out.append(nr)
    return out


def evaluate(refs: list[dict], hyps: list[dict], *, terms: list[str] | None = None) -> dict:
    """정답 구간 대비 예측 구간의 CER(공백 제외/포함)·WER·용어 적중률을 계산한다."""
    aligned = align_segments(refs, hyps)
    c_dist = c_len = 0
    cs_dist = cs_len = 0
    w_dist = w_len = 0
    matched_refs = 0

    clean_terms = []
    if terms:
        seen = set()
        for t in terms:
            nt = normalize_text(t, keep_space=False)
            if nt and nt not in seen:
                seen.add(nt)
                clean_terms.append(nt)
    term_total = 0
    term_hits = 0

    for r, hs in aligned:
        ref_raw = r.get("text") or ""
        hyp_raw = " ".join((h.get("text") or "").strip() for h in hs if (h.get("text") or "").strip())
        if hs:
            matched_refs += 1

        rc = normalize_text(ref_raw, keep_space=False)
        hc = normalize_text(hyp_raw, keep_space=False)
        c_dist += edit_distance(rc, hc)
        c_len += len(rc)

        rcs = normalize_text(ref_raw, keep_space=True)
        hcs = normalize_text(hyp_raw, keep_space=True)
        cs_dist += edit_distance(rcs, hcs)
        cs_len += len(rcs)

        rw = rcs.split() if rcs else []
        hw = hcs.split() if hcs else []
        w_dist += edit_distance(rw, hw)
        w_len += len(rw)

        if clean_terms and rc:
            for nt in clean_terms:
                cnt_ref = rc.count(nt)
                if cnt_ref > 0:
                    term_total += cnt_ref
                    term_hits += min(cnt_ref, hc.count(nt))

    def _pct(num: int, den: int) -> float | None:
        return round(num / den * 100.0, 1) if den > 0 else None

    res = {
        "refSegments": len(refs),
        "matchedSegments": matched_refs,
        "refChars": c_len,
        "cer": _pct(c_dist, c_len),
        "cerSpace": _pct(cs_dist, cs_len),
        "wer": _pct(w_dist, w_len),
    }
    if clean_terms:
        res["termTotal"] = term_total
        res["termHits"] = term_hits
        res["termHitRate"] = _pct(term_hits, term_total)
    return res


def apply_correction_layer(segments: list[dict], correction: dict) -> tuple[list[dict], int]:
    """교정 층({edits: [{seq, pairs: [{from, to}]}]})을 구간 목록에 적용한다.
    원본 목록을 변경하지 않고 새 목록과 적용된 짝 수를 돌려준다.
    """
    by_seq: dict[int, list[dict]] = {}
    for item in correction.get("edits") or []:
        seq = item.get("seq")
        if isinstance(seq, int):
            by_seq.setdefault(seq, []).extend(item.get("pairs") or [])
    out = []
    applied = 0
    for idx, seg in enumerate(segments):
        ns = dict(seg)
        seq = seg.get("seq") if isinstance(seg.get("seq"), int) else idx
        pairs = by_seq.get(seq)
        if pairs:
            text = ns.get("text") or ""
            for p in pairs:
                if p.get("reverted"):
                    continue
                src = p.get("from") if "from" in p else p.get("originalPhrase")
                dst = p.get("to") if "to" in p else p.get("correctedPhrase")
                if src and dst is not None and src in text:
                    text = text.replace(src, dst, 1)
                    applied += 1
            ns["text"] = text
        out.append(ns)
    return out, applied


def load_refs(path: Path, *, only_edited: bool = True) -> list[dict]:
    """정답 구간 JSON을 읽는다.
    지원 형식:
    - 구간 배열: [{startMs, endMs, text, speaker?}, ...]
    - API /api/recordings/detail 응답(배열 또는 객체): segments 중 edited=true만(없으면 전체)
    - {segments: [...]} 객체
    """
    data = json.loads(path.read_text(encoding="utf-8"))
    segs: list[dict] = []
    if isinstance(data, list):
        if data and isinstance(data[0], dict) and "segments" in data[0]:
            segs = data[0].get("segments") or []
        else:
            segs = data
    elif isinstance(data, dict):
        segs = data.get("segments") or []
    else:
        raise ValueError(f"지원하지 않는 정답 JSON 형식: {path}")

    if only_edited and any(s.get("edited") for s in segs):
        segs = [s for s in segs if s.get("edited")]
    return segs


def load_eval_rows(path: Path) -> list[dict]:
    """--eval-only 입력 JSON을 compare.py 행 형식 리스트로 읽는다.
    지원 형식:
    - compare.py --json 출력 배열: [{clip, pipeline, settingsVersion, segments, ...}, ...]
    - API /api/recordings/detail 응답 배열/객체
    - {segments: [...]} 또는 구간 배열 [...]
    """
    data = json.loads(path.read_text(encoding="utf-8"))
    if isinstance(data, list):
        if not data:
            return []
        if isinstance(data[0], dict) and "segments" in data[0]:
            rows = []
            for idx, item in enumerate(data):
                pipe = item.get("pipeline")
                if isinstance(pipe, dict):
                    p_label = f"{pipe.get('name', '?')}@{pipe.get('version', '?')}"
                    sv = pipe.get("settingsVersion", 1)
                else:
                    p_label = str(pipe or path.stem)
                    sv = item.get("settingsVersion", 1)
                rows.append({
                    "clip": item.get("clip") or item.get("file") or f"{path.name}#{idx + 1}",
                    "pipeline": p_label,
                    "settingsVersion": sv,
                    "runOptions": item.get("runOptions") or {},
                    "seconds": item.get("seconds", 0.0),
                    "segments": item.get("segments") or [],
                })
            return rows
        return [{
            "clip": path.name,
            "pipeline": path.stem,
            "settingsVersion": 1,
            "runOptions": {},
            "seconds": 0.0,
            "segments": data,
        }]
    if isinstance(data, dict) and "segments" in data:
        pipe = data.get("pipeline")
        if isinstance(pipe, dict):
            p_label = f"{pipe.get('name', '?')}@{pipe.get('version', '?')}"
            sv = pipe.get("settingsVersion", 1)
        else:
            p_label = str(pipe or path.stem)
            sv = data.get("settingsVersion", 1)
        return [{
            "clip": data.get("clip") or data.get("file") or path.name,
            "pipeline": p_label,
            "settingsVersion": sv,
            "runOptions": data.get("runOptions") or {},
            "seconds": data.get("seconds", 0.0),
            "segments": data.get("segments") or [],
        }]
    raise ValueError(f"지원하지 않는 전사 결과 JSON 형식: {path}")


def load_terms(spec: str | None, hints_path: Path | None = None) -> list[str]:
    """--terms(파일 경로 또는 쉼표 목록) 또는 --hints 파일에서 용어 목록을 뽑는다."""
    terms: list[str] = []
    if spec:
        p = Path(spec)
        if p.exists() and p.is_file():
            raw = p.read_text(encoding="utf-8")
            try:
                obj = json.loads(raw)
                terms.extend(_terms_from_obj(obj))
            except ValueError:
                for line in raw.splitlines():
                    for part in line.split(","):
                        if part.strip():
                            terms.append(part.strip())
        else:
            terms.extend(part.strip() for part in spec.split(",") if part.strip())
    elif hints_path and hints_path.exists():
        try:
            obj = json.loads(hints_path.read_text(encoding="utf-8"))
            terms.extend(_terms_from_obj(obj))
        except (OSError, ValueError):
            pass
    return terms


def _terms_from_obj(obj) -> list[str]:
    out: list[str] = []
    if isinstance(obj, list):
        for x in obj:
            if isinstance(x, str) and x.strip():
                out.append(x.strip())
            elif isinstance(x, dict):
                v = x.get("text") or x.get("right")
                if isinstance(v, str) and v.strip():
                    out.append(v.strip())
    elif isinstance(obj, dict):
        prompt = obj.get("prompt")
        if isinstance(prompt, str):
            out.extend(p.strip() for p in prompt.split(",") if p.strip())
        for h in obj.get("hints") or []:
            if isinstance(h, dict) and h.get("text"):
                out.append(str(h["text"]).strip())
        for f in obj.get("fixes") or []:
            if isinstance(f, dict):
                v = f.get("right") or f.get("text")
                if v:
                    out.append(str(v).strip())
    return out
