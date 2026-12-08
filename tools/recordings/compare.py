"""전사 파이프라인 비교(2026-11-16). 계획: 음성 전사 개선 계획.md "확인 방법"·"개발 중 전사 최소화".
녹음 조각 × 파이프라인(설정 버전) → 지표 표. 서버에 올리지도 읽지도 않는다. 잘라 둔 조각만 돌린다(GPU가 약해 긴 녹음은 돌리지 않음).

  python compare.py 조각.wav --pipeline whisper-cpp@1#1 --pipeline whisper-cpp@2 --words
  python compare.py "통화.m4a" --start 1360 --duration 300 --pipeline whisper-cpp@1#1 --pipeline whisper-cpp@2#1 --words --show 15 --json 결과.json

- 입력: wav·m4a 등(ffmpeg로 16kHz 모노 wav). --start·--duration(초)을 주면 그 부분만 잘라 쓴다(모든 입력에).
- --pipeline <이름>@<버전>[#설정 버전]: 여러 번. 설정 버전을 안 주면 이 PC의 최신. 설정 파일을 새로 쓰지 않는다.
- --words: 단어 단위 전사(화자 구분 대상 phone·call·laptop-mic과 같음) 뒤 analyze.py처럼 문장 구간으로 묶어(speakers.group_words, 화자 없이) 잰다.
- 지표 잣대: pipelines/whisper-cpp@2/quality.py의 metrics(같은 구절 연속 반복, 같은 글자 연속, 압축률, 말 1초당 글자 수).
- analyze.py와 같은 잠금(runlock)을 잡는다: 전사와 GPU를 같이 쓰지 않게.
- --hints H.json: 단어장 힌트 파일(pipelines.py 약속 {prompt, fixes: [{id, wrong, right}], ids})을 손으로 써서 hints 파이프라인에 넘긴다(서버 단어장은 읽지 않음).
  힌트 켬/끔은 설정 버전의 useHints로 가른다(같은 파이프라인의 두 설정 버전을 나란히).
- --ref R.json: 고친 구간 등 정답 구간 JSON과 비교해 CER(공백 제외/포함)·WER·용어 적중률(--terms 또는 --hints)을 표와 --json에 더한다.
  --start·--duration을 주면 정답 구간 시각도 조각 기준(0부터)으로 자동 이동·필터링한다.
- --eval-only: 오디오 전사를 건너뛰고 입력(JSON)을 바로 평가한다(--pipeline 불필요, runlock 안 잡음).
  --correction C.json을 함께 주면 원문과 교정 층 적용 결과를 나란히 비교한다.
- --json은 실행 하나가 끝날 때마다 다시 쓴다(중간에 실패해도 돈 결과는 남게).
- 실행 옵션(2026-11-18): --pipeline 'whisper-lite@1#1?parallel=2&yield=false'처럼 ? 뒤에 키=값(&로 여럿). 없으면 매니페스트 기본값
  (이 기기 설정 파일의 runOptions는 쓰지 않는다: 비교가 기기 설정에 흔들리지 않게). 같은 설정 버전을 동시 실행 수만 바꿔 나란히 잴 때.
"""
import argparse, importlib.util, json, subprocess, sys, tempfile, time
from pathlib import Path
sys.path.insert(0, str(Path(__file__).parent))
import analyze as AN
import evalmetrics as EM
import pipelines as P
import runlock
import speakers as SP

QUALITY = P.REPO / "whisper-cpp@2" / "quality.py"


def load_quality():
    spec = importlib.util.spec_from_file_location("wc2_quality", QUALITY)
    q = importlib.util.module_from_spec(spec); spec.loader.exec_module(q)
    return q


Q = load_quality()


def parse_spec(text: str) -> tuple:
    """'whisper-cpp@2#1' → ('whisper-cpp@2', 1), 'whisper-cpp@2' → ('whisper-cpp@2', None). run=True면 셋째로 실행 옵션 {키: 값}('...?parallel=2&yield=false')"""
    return parse_spec_run(text)[:2]


def parse_spec_run(text: str) -> tuple:
    body, _, query = text.strip().partition("?")
    key, _, n = body.partition("#")
    P.parse_key(key)
    if n and (not n.isdigit() or int(n) < 1): raise ValueError(f"설정 버전은 1 이상 정수: {text}")
    run = dict(P.parse_run_option(kv) for kv in query.split("&") if kv) if query else {}
    return key, int(n) if n else None, run


def to_clip(src: Path, dst: Path, start: float | None, duration: float | None) -> int:
    """src → 16kHz 모노 wav(잘라서). → 길이(ms)"""
    if not AN.FFMPEG: sys.exit(f"없음: {AN.A / 'ffmpeg'}/**/ffmpeg.exe")
    cut = (["-ss", str(start)] if start else []) + (["-t", str(duration)] if duration else [])
    subprocess.run([str(AN.FFMPEG), "-y", "-loglevel", "error", *cut, "-i", str(src), "-ar", "16000", "-ac", "1", "-c:a", "pcm_s16le", str(dst)], check=True)
    return (dst.stat().st_size - 44) // 2 * 1000 // 16000


def measure(segs: list, words: bool) -> tuple:
    """→ (잰 구간들, 지표). words면 analyze.py처럼 문장 구간으로 묶는다"""
    shown = SP.group_words([dict(s) for s in segs]) if words else segs
    m = Q.metrics(shown)
    m["segments"] = len(shown)
    m["suspect"] = sum(1 for s in shown if s.get("suspect"))
    return shown, m


def run_one(c: "AN.Chosen", wav: Path, words: bool, hints: Path | None = None) -> dict:
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
        t0 = time.time()
        segs = P.run(c.pipe, c.settings, wav, Path(tmp), words=words, tools=AN.A, hints=hints if P.wants_hints(c.pipe, c.settings) else None,
                     run_options=c.run_options or None)
        sec = round(time.time() - t0, 1)
        try:
            stats = json.loads((Path(tmp) / f"{wav.stem}.segments.json").read_text(encoding="utf-8")).get("stats")
        except (OSError, ValueError):
            stats = None
    shown, m = measure(segs, words)
    return {"pipeline": c.pipe.key, "settingsVersion": c.settings_version, "settings": c.settings, "runOptions": c.run_options, "seconds": sec, "metrics": m,
            "stats": stats, "segments": shown}


def _fmt_pct(v) -> str:
    return f"{v:.1f}%" if isinstance(v, (int, float)) else "—"


def table(rows: list) -> str:
    has_eval = any(r.get("eval") for r in rows)
    has_terms = any(r.get("eval") and "termHitRate" in r["eval"] for r in rows)
    cols = ["조각", "파이프라인", "시간(초)", "구간", "글자", "말(초)", "글자/초", "최대 구절 반복", "최대 같은 글자", "압축률", "suspect 구간"]
    if has_eval:
        cols += ["CER", "공백CER", "WER", "비교구간"]
        if has_terms:
            cols.append("용어적중")
    out = ["| " + " | ".join(cols) + " |", "|" + "---|" * len(cols)]
    for r in rows:
        m = r["metrics"]
        run = "".join(f" {k}={v}" for k, v in (r.get("runOptions") or {}).items())
        vals = [r["clip"], f"{r['pipeline']}#{r['settingsVersion']}{run}", r["seconds"], m["segments"], m["chars"],
                m["speechSec"], m["charsPerSec"], m["phraseRepeat"], m["charRun"], m["compression"], m["suspect"]]
        if has_eval:
            ev = r.get("eval") or {}
            vals += [_fmt_pct(ev.get("cer")), _fmt_pct(ev.get("cerSpace")), _fmt_pct(ev.get("wer")),
                     f"{ev.get('matchedSegments', 0)}/{ev.get('refSegments', 0)}" if ev else "—"]
            if has_terms:
                if ev and "termHitRate" in ev:
                    vals.append(f"{_fmt_pct(ev.get('termHitRate'))} ({ev.get('termHits', 0)}/{ev.get('termTotal', 0)})")
                else:
                    vals.append("—")
        out.append("| " + " | ".join(str(x) for x in vals) + " |")
    return "\n".join(out)


def eval_only(inputs: list[str], refs: list[dict] | None, terms: list[str], correction_path: Path | None) -> list[dict]:
    """전사 결과 JSON 파일을 읽어 지표와 오류율을 계산한다."""
    corr = json.loads(correction_path.read_text(encoding="utf-8")) if correction_path else None
    rows: list[dict] = []
    for src in inputs:
        for base in EM.load_eval_rows(Path(src)):
            segs = base["segments"]
            _, m = measure(segs, words=False)
            r = dict(base)
            r["metrics"] = m
            if refs is not None:
                r["eval"] = EM.evaluate(refs, segs, terms=terms or None)
            rows.append(r)
            if corr is not None:
                c_segs, applied = EM.apply_correction_layer(segs, corr)
                _, cm = measure(c_segs, words=False)
                cr = dict(base)
                cr["pipeline"] = f"{base['pipeline']}+교정({applied})"
                cr["segments"] = c_segs
                cr["metrics"] = cm
                if refs is not None:
                    cr["eval"] = EM.evaluate(refs, c_segs, terms=terms or None)
                rows.append(cr)
    return rows


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("inputs", nargs="+", help="녹음 조각(wav·m4a 등) 또는 --eval-only 시 전사 결과 JSON")
    ap.add_argument("--pipeline", action="append", help="<이름>@<버전>[#설정 버전] (여러 번, --eval-only 제외 필수)")
    ap.add_argument("--start", type=float, help="입력의 이 초부터")
    ap.add_argument("--duration", type=float, help="이 초만큼")
    ap.add_argument("--words", action="store_true", help="단어 단위 전사(phone·call·laptop-mic과 같음)")
    ap.add_argument("--show", type=int, default=0, help="파이프라인마다 앞 N 구간을 보인다")
    ap.add_argument("--hints", help="단어장 힌트 파일(hints 파이프라인에만, useHints가 꺼진 설정 버전은 빼고)")
    ap.add_argument("--ref", help="정답 구간 JSON(고친 구간 등). CER·공백CER·WER을 계산한다")
    ap.add_argument("--all-ref", action="store_true", help="--ref에 edited=true가 있어도 전체 구간을 정답으로 쓴다")
    ap.add_argument("--terms", help="용어 적중률을 잴 용어(파일 경로 또는 쉼표 목록). 없으면 --hints에서 추출")
    ap.add_argument("--eval-only", action="store_true", help="오디오 전사 없이 입력 JSON의 지표·오류율만 잰다")
    ap.add_argument("--correction", help="--eval-only에서 원문에 적용할 교정 층 JSON(원문과 교정 후를 나란히 비교)")
    ap.add_argument("--json", help="전체 결과(구간 포함)를 이 파일로")
    a = ap.parse_args()
    try:
        sys.stdout.reconfigure(encoding="utf-8", line_buffering=True)
    except (AttributeError, ValueError):
        pass
    refs = None
    if a.ref:
        refs = EM.load_refs(Path(a.ref), only_edited=not a.all_ref)
        if not a.eval_only:
            refs = EM.shift_and_filter_refs(refs, a.start, a.duration)
    terms = EM.load_terms(a.terms, Path(a.hints) if a.hints else None)
    if a.eval_only:
        rows = eval_only(a.inputs, refs, terms, Path(a.correction) if a.correction else None)
        if a.json:
            Path(a.json).write_text(json.dumps(rows, ensure_ascii=False, indent=1), encoding="utf-8")
        print(table(rows))
        if a.show:
            for r in rows:
                print(f"\n## {r['clip']} × {r['pipeline']}#{r['settingsVersion']}")
                for s in r["segments"][:a.show]:
                    print(f"  {s['startMs'] / 1000:7.1f}–{s['endMs'] / 1000:7.1f}{' [의심]' if s.get('suspect') else ''}  {s['text']}"
                          + (f"  (원래: {s['original']})" if s.get("original") else ""))
        return
    if not a.pipeline:
        ap.error("--eval-only가 아니면 --pipeline이 하나 이상 필요합니다.")
    pipes = P.discover(warn=lambda m: print("  " + m, file=sys.stderr))
    try:
        chosen = []
        for spec in a.pipeline:
            key, n, run = parse_spec_run(spec)
            c = AN.choose_pipeline(key, n, None, pipes, create=False)
            if run:
                unknown = sorted(set(run) - set(c.pipe.run_schema))
                if unknown: raise ValueError(f"{key}에 없는 실행 옵션: {', '.join(unknown)}")
                c.run_options = P.run_values(c.pipe, overrides=run)
                bad = sorted(k for k in run if c.run_options.get(k) != run[k])
                if bad: raise ValueError(f"실행 옵션 형식이 맞지 않음: {', '.join(bad)}")
            chosen.append(c)
    except ValueError as e:
        sys.exit(str(e))
    busy = runlock.acquire(["compare.py"] + sys.argv[1:])
    if busy: sys.exit(f"analyze.py가 돌고 있습니다(PID {busy.get('pid')}). 끝난 뒤 다시 실행하세요.")
    rows = []
    try:
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
            for i, src in enumerate(a.inputs):
                wav = Path(tmp) / f"clip{i}.wav"
                ms = to_clip(Path(src), wav, a.start, a.duration)
                label = Path(src).name + (f" @{a.start:g}s" if a.start else "") + f" ({ms / 1000:.0f}초)"
                for c in chosen:
                    print(f"{label} × {c.label()} …", flush=True)
                    try:
                        r = run_one(c, wav, a.words, Path(a.hints).resolve() if a.hints else None)
                    except RuntimeError as e:   # 한 파이프라인이 실패해도 나머지는 돌고, 이미 돈 결과는 남긴다
                        print("   실패:", str(e)[-300:], flush=True)
                        continue
                    r["clip"] = label
                    if refs is not None:
                        r["eval"] = EM.evaluate(refs, r["segments"], terms=terms or None)
                    rows.append(r)
                    print(f"   {r['seconds']}초" + (" " + json.dumps(r["stats"], ensure_ascii=False) if r["stats"] else ""), flush=True)
                    if a.json: Path(a.json).write_text(json.dumps(rows, ensure_ascii=False, indent=1), encoding="utf-8")
    finally:
        runlock.release()
    print()
    print(table(rows))
    if a.show:
        for r in rows:
            print(f"\n## {r['clip']} × {r['pipeline']}#{r['settingsVersion']}")
            for s in r["segments"][:a.show]:
                print(f"  {s['startMs'] / 1000:7.1f}–{s['endMs'] / 1000:7.1f}{' [의심]' if s.get('suspect') else ''}  {s['text']}"
                      + (f"  (원래: {s['original']})" if s.get("original") else ""))


if __name__ == "__main__":
    main()
