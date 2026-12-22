"""과거 로컬 전용 녹음 파일을 서버 블롭(/api/blobs)으로 백필한다.

사용 예:
  python tools/recordings/backfill_blobs.py --dry-run
  python tools/recordings/backfill_blobs.py --source phone --limit 50
  python tools/recordings/backfill_blobs.py --all --workers 4

특징:
  - _trash 폴더 및 각 출처 deleted.tsv 묘비 파일 자동 제외
  - 과거 device='laptop' 으로 분석된 파일은 정확한 (device, file) 키로 매핑 업로드
  - 이미 location='server' 로 등록된 파일은 건너뜀
  - 상태 파일(~/.secondbrain/collector/win_blob_backfill.json) 기록으로 중단 후 재개 가능
  - 기본 모드는 이미 분석된(전사 완료) 녹음 우선(--only-analyzed), --all 시 미전사 로컬 파일까지 포함
"""
from __future__ import annotations

import argparse
import concurrent.futures
import hashlib
import json
import os
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Set, Tuple

SOURCES = ("phone", "call", "discord-output", "laptop-mic", "discord-bot")
AUDIO_EXTS = {".m4a", ".wav", ".ogg", ".opus", ".flac", ".mp3"}
DEFAULT_DEVICE_FOR_SOURCE = {
    "phone": "phone",
    "call": "phone",
    "discord-output": "discord-output",
    "laptop-mic": "laptop-mic",
    "discord-bot": "discord-bot",
}
CONTENT_TYPES = {
    ".m4a": "audio/mp4",
    ".mp3": "audio/mpeg",
    ".wav": "audio/wav",
    ".ogg": "audio/ogg",
    ".opus": "audio/ogg",
    ".flac": "audio/flac",
}


def load_api_config() -> Tuple[str, str]:
    env_url = os.environ.get("SECONDBRAIN_API", "").strip()
    env_key = os.environ.get("SECONDBRAIN_API_KEY", "").strip()
    if env_url and env_key:
        return env_url.rstrip("/"), env_key

    candidates = [
        Path.home() / ".secondbrain" / "api.json",
        Path(os.environ.get("LOCALAPPDATA", "")) / "SecondBrain" / "api.json",
    ]
    for p in candidates:
        if p.is_file():
            data = json.loads(p.read_text(encoding="utf-8-sig"))
            url = (env_url or data.get("url") or "").strip().rstrip("/")
            key = (env_key or data.get("key") or "").strip()
            if url and key:
                return url, key
    raise RuntimeError("API 설정(SECONDBRAIN_API / SECONDBRAIN_API_KEY 또는 ~/.secondbrain/api.json)을 찾지 못했습니다.")


def default_recordings_root() -> Path:
    return Path.home() / "SecondBrainRecordings"


def default_state_path() -> Path:
    return Path.home() / ".secondbrain" / "collector" / "win_blob_backfill.json"


def load_tombstones(source_dir: Path) -> Set[str]:
    tsv = source_dir / "deleted.tsv"
    if not tsv.is_file():
        return set()
    names: Set[str] = set()
    try:
        lines = tsv.read_text(encoding="utf-8-sig", errors="replace").splitlines()
        if not lines:
            return names
        header = lines[0].split("\t")
        name_idx = header.index("name") if "name" in header else 0
        for line in lines[1:]:
            if not line.strip():
                continue
            cols = line.split("\t")
            if name_idx < len(cols) and cols[name_idx].strip():
                names.add(cols[name_idx].strip().lower())
    except Exception:
        return names
    return names


def rel_for_source(source: str, rel_posix: str) -> str:
    clean = rel_posix.replace("\\", "/").lstrip("/")
    if source == "call" and not clean.lower().startswith("call/"):
        return f"call/{clean}"
    return clean


def resolve_upload_target(
    source: str,
    rel_posix: str,
    analyzed_map: Dict[str, Tuple[str, str]],
) -> Tuple[str, str]:
    """로컬 (source, rel_posix) 를 서버 (device, file) 키로 매핑한다.
    과거 분석이 device='laptop' 또는 다른 device로 저장된 경우 정확한 키를 재사용한다.
    """
    base = Path(rel_posix).name.lower()
    if base in analyzed_map:
        return analyzed_map[base]
    return DEFAULT_DEVICE_FOR_SOURCE.get(source, source), rel_for_source(source, rel_posix)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest().lower()


def api_headers(api_key: str, extra: Optional[Dict[str, str]] = None) -> Dict[str, str]:
    h = {
        "Authorization": f"Bearer {api_key}",
        "User-Agent": "SecondBrainCollector/1.0",
    }
    if extra:
        h.update(extra)
    return h


def http_json(url: str, api_key: str, timeout: int = 30):
    req = urllib.request.Request(url, headers=api_headers(api_key))
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def fetch_server_keys(api_url: str, api_key: str) -> Tuple[Set[str], Set[Tuple[str, str]]]:
    """이미 location='server' 로 올라온 파일(basename, (device, file)) 집합을 조회한다."""
    by_pair: Set[Tuple[str, str]] = set()
    by_base: Set[str] = set()
    queries = [None, "phone", "laptop", "discord-output", "laptop-mic", "discord-bot"]
    for dev_filter in queries:
        try:
            q = "location=server&limit=5000" + (f"&device={urllib.parse.quote(dev_filter)}" if dev_filter else "")
            rows = http_json(f"{api_url}/api/recordings/files?{q}", api_key)
            for r in rows or []:
                dev = (r.get("device") or "").strip()
                f = (r.get("file") or "").strip().replace("\\", "/")
                if dev and f:
                    by_pair.add((dev, f))
                    by_base.add(f"{dev}|{Path(f).name.lower()}")
        except Exception as exc:
            if dev_filter is None:
                print(f"[경고] 서버 파일 목록 조회 실패: {exc}", file=sys.stderr)
    return by_base, by_pair


def fetch_analyzed_map(api_url: str, api_key: str) -> Dict[str, Tuple[str, str]]:
    """기존 분석된 (device, file) 목록을 basename -> (device, file) 맵으로 만든다."""
    devices = ("phone", "laptop", "discord-output", "laptop-mic", "discord-bot")
    mapping: Dict[str, Tuple[str, str]] = {}
    for dev in devices:
        try:
            files = http_json(
                f"{api_url}/api/recordings/analyzed?device={urllib.parse.quote(dev)}",
                api_key,
            )
            for f in files or []:
                norm = str(f).strip().replace("\\", "/")
                if not norm:
                    continue
                base = Path(norm).name.lower()
                mapping.setdefault(base, (dev, norm))
        except Exception:
            continue
    return mapping


def load_state(state_path: Path) -> Dict[str, dict]:
    if not state_path.is_file():
        return {}
    try:
        return json.loads(state_path.read_text(encoding="utf-8"))
    except Exception:
        return {}


def save_state(state_path: Path, state: Dict[str, dict]) -> None:
    state_path.parent.mkdir(parents=True, exist_ok=True)
    tmp = state_path.with_suffix(".tmp")
    tmp.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")
    tmp.replace(state_path)


def scan_candidates(
    root: Path,
    sources: Iterable[str],
    server_bases: Set[str],
    server_pairs: Set[Tuple[str, str]],
    analyzed_map: Dict[str, Tuple[str, str]],
    state: Dict[str, dict],
    only_analyzed: bool = True,
) -> Tuple[List[dict], Dict[str, dict]]:
    candidates: List[dict] = []
    stats: Dict[str, dict] = {}

    for src in sources:
        s_dir = root / src
        st = {"scanned": 0, "skipped_tombstone": 0, "skipped_server": 0, "skipped_unanalyzed": 0, "todo": 0, "todo_bytes": 0}
        stats[src] = st
        if not s_dir.is_dir():
            continue
        tombstones = load_tombstones(s_dir)

        for p in sorted(s_dir.rglob("*")):
            if not p.is_file() or p.suffix.lower() not in AUDIO_EXTS:
                continue
            rel = p.relative_to(s_dir).as_posix()
            if rel.startswith("_trash/") or "/_trash/" in rel:
                continue
            st["scanned"] += 1
            base = p.name.lower()
            if base in tombstones:
                st["skipped_tombstone"] += 1
                continue

            dev, api_file = resolve_upload_target(src, rel, analyzed_map)
            state_key = f"{dev}|{api_file}"
            if (dev, api_file) in server_pairs or f"{dev}|{base}" in server_bases or state_key in state:
                st["skipped_server"] += 1
                continue

            if only_analyzed and base not in analyzed_map:
                st["skipped_unanalyzed"] += 1
                continue

            size = p.stat().st_size
            st["todo"] += 1
            st["todo_bytes"] += size
            candidates.append({
                "source": src,
                "path": p,
                "device": dev,
                "file": api_file,
                "bytes": size,
                "state_key": state_key,
            })

    return candidates, stats


def upload_one(api_url: str, api_key: str, item: dict, timeout: int = 120) -> Tuple[bool, str, Optional[str]]:
    path: Path = item["path"]
    sha = sha256_file(path)
    q = urllib.parse.urlencode({
        "kind": "recording",
        "device": item["device"],
        "file": item["file"],
        "name": path.name,
        "sha256": sha,
    })
    url = f"{api_url}/api/blobs?{q}"
    ctype = CONTENT_TYPES.get(path.suffix.lower(), "application/octet-stream")
    data = path.read_bytes()
    req = urllib.request.Request(
        url,
        data=data,
        method="PUT",
        headers=api_headers(api_key, {
            "Content-Type": ctype,
            "Content-Length": str(len(data)),
        }),
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status not in (200, 201):
                return False, f"HTTP {resp.status}", None
        return True, "ok", sha
    except urllib.error.HTTPError as exc:
        body = exc.read().decode("utf-8", errors="replace")[:200]
        return False, f"HTTP {exc.code}: {body}", None
    except Exception as exc:
        return False, str(exc), None


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="과거 로컬 녹음 파일 서버 블롭 백필")
    parser.add_argument("--root", type=Path, default=default_recordings_root(), help="로컬 녹음 루트")
    parser.add_argument("--source", choices=SOURCES, action="append", help="특정 출처만 (복수 지정 가능)")
    parser.add_argument("--all", action="store_true", help="미전사 파일까지 포함해 전체 업로드")
    parser.add_argument("--dry-run", action="store_true", help="실제 업로드 없이 통계만 출력")
    parser.add_argument("--limit", type=int, default=0, help="최대 업로드 개수 (0=제한 없음)")
    parser.add_argument("--workers", type=int, default=4, help="병렬 업로드 스레드 수")
    parser.add_argument("--state", type=Path, default=default_state_path(), help="재개 상태 파일 경로")
    args = parser.parse_args(argv)

    api_url, api_key = load_api_config()
    sources = args.source if args.source else list(SOURCES)
    only_analyzed = not args.all

    print(f"API: {api_url} | 루트: {args.root} | 모드: {'전체(--all)' if args.all else '전사 완료 우선(--only-analyzed)'}")
    server_bases, server_pairs = fetch_server_keys(api_url, api_key)
    analyzed_map = fetch_analyzed_map(api_url, api_key)
    state = load_state(args.state)

    candidates, stats = scan_candidates(
        args.root, sources, server_bases, server_pairs, analyzed_map, state, only_analyzed=only_analyzed,
    )

    print(f"{'출처':<16} {'스캔':>7} {'묘비스킵':>8} {'서버있음':>8} {'미전사스킵':>10} {'대상':>7} {'용량(MB)':>10}")
    total_todo = 0
    total_bytes = 0
    for src in sources:
        st = stats[src]
        total_todo += st["todo"]
        total_bytes += st["todo_bytes"]
        print(
            f"{src:<16} {st['scanned']:>7} {st['skipped_tombstone']:>8} {st['skipped_server']:>8} "
            f"{st['skipped_unanalyzed']:>10} {st['todo']:>7} {st['todo_bytes'] / (1024 * 1024):>10.1f}"
        )
    print(f"합계 대상: {total_todo}개 ({total_bytes / (1024 * 1024):.1f} MB)")

    if args.dry_run:
        print("[dry-run] 업로드 없이 종료.")
        return 0

    if args.limit > 0:
        candidates = candidates[: args.limit]
    if not candidates:
        print("업로드할 대상 없음.")
        return 0

    lock = threading.Lock()
    done_ok = 0
    done_fail = 0
    t0 = time.time()

    def worker(item: dict):
        nonlocal done_ok, done_fail
        ok, msg, sha = upload_one(api_url, api_key, item)
        with lock:
            if ok and sha:
                done_ok += 1
                state[item["state_key"]] = {"sha256": sha, "bytes": item["bytes"], "uploadedAt": time.strftime("%Y-%m-%dT%H:%M:%S")}
                if done_ok % 25 == 0:
                    save_state(args.state, state)
                    elapsed = time.time() - t0
                    print(f"진행: {done_ok + done_fail}/{len(candidates)} (성공 {done_ok}, 실패 {done_fail}, {elapsed:.1f}s)")
            else:
                done_fail += 1
                print(f"[실패] {item['device']}/{item['file']}: {msg}", file=sys.stderr)

    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, args.workers)) as pool:
        list(pool.map(worker, candidates))

    save_state(args.state, state)
    print(f"완료: 성공 {done_ok}, 실패 {done_fail}, 소요 {time.time() - t0:.1f}s")
    return 0 if done_fail == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
