"""사람별 단어 힌트 추출기(2026-12-08).
설계: Documents/전사 LLM 교정·사람별 힌트.md 4절(9번·10번 확정).

- 확인된 글(사용자 고친 구간·LLM 교정 중 유지된 구절·단어장 항목)에서만 단어를 센다.
- kiwipiepy로 명사(NNP·NNG)·외국어(SL)·한자(SH)를 뽑고,
- wordfreq 한국어 Zipf 빈도표(오프라인)로 일반 한국어 일상어를 컷/감점(배경 IDF)한다.
- 결합 점수:
    Score(w, p) = log(1 + tf_p(w)) * (0.65 * IDF_bg(w) + 0.35 * IDF_people(w)) * W_type(w) * W_err(w)
  * W_type: NNP/SL/OOV = 1.5, SH = 1.2, NNG = 1.0
  * W_err : 실제 교정 이력(고친 짝·LLM 교정)에 등장한 단어 = 1.8, 그 외 = 1.0
"""
from __future__ import annotations

import json
import math
import re
from collections import Counter
from pathlib import Path

DEFAULT_BG_WEIGHT = 0.65
DEFAULT_PEOPLE_WEIGHT = 0.35
DEFAULT_ZIPF_CUTOFF = 4.5
DEFAULT_MAX_TERMS = 20
DEFAULT_MAX_CHARS = 200

_STOPWORDS = frozenset({
    "그거", "이거", "저거", "여기", "거기", "저기", "진짜", "약간", "그냥",
    "정도", "때문", "가지", "사람", "시간", "오늘", "내일", "어제", "지금",
    "생각", "얘기", "이야기", "문제", "부분", "경우", "내용", "자체", "쪽",
    "일단", "아마", "원래", "사실", "보통", "계속", "전부", "하나", "우리",
    "너희", "니들", "애들", "분들", "마음", "느낌", "상태", "방식", "방법",
})

_TYPE_WEIGHTS = {
    "NNP": 1.5,  # 고유명사
    "SL": 1.5,   # 외국어(영문 등)
    "OOV": 1.5,  # 미등록어
    "SH": 1.2,   # 한자
    "NNG": 1.0,  # 일반명사
}

_FALLBACK_TOKEN_RE = re.compile(r"[A-Za-z][A-Za-z0-9_+#.-]{1,}|[가-힣]{2,}")
_ALPHA_NUM_RE = re.compile(r"^[0-9\W_]+$")

_KIWI = None
_KIWI_TRIED = False
_WORDFREQ_FN = None
_WORDFREQ_TRIED = False


def _get_kiwi():
    global _KIWI, _KIWI_TRIED
    if not _KIWI_TRIED:
        _KIWI_TRIED = True
        try:
            from kiwipiepy import Kiwi
            _KIWI = Kiwi()
        except Exception:
            _KIWI = None
    return _KIWI


def _get_zipf_fn():
    """wordfreq의 한국어/영어 빈도 사전을 직접 읽어 MeCab 없이 Zipf 점수(0~9)를 반환한다."""
    global _WORDFREQ_FN, _WORDFREQ_TRIED
    if not _WORDFREQ_TRIED:
        _WORDFREQ_TRIED = True
        try:
            from wordfreq import get_frequency_dict
            ko_dict = get_frequency_dict("ko")
            en_dict = get_frequency_dict("en")

            def _zipf(word: str, lang: str = "ko") -> float:
                d = ko_dict if lang == "ko" else en_dict
                f = d.get(word) or d.get(word.lower()) or 0.0
                return math.log10(f) + 9.0 if f > 0 else 0.0

            _WORDFREQ_FN = _zipf
        except Exception:
            _WORDFREQ_FN = None
    return _WORDFREQ_FN


def extract_terms(text: str) -> list[tuple[str, str]]:
    """텍스트에서 (단어, 품사태그) 쌍을 뽑는다.
    kiwipiepy가 있으면 형태소 분석(NNP/NNG/SL/SH), 없으면 정규식 폴백.
    """
    if not text or not text.strip():
        return []
    kiwi = _get_kiwi()
    out: list[tuple[str, str]] = []
    if kiwi is not None:
        for tok in kiwi.tokenize(text):
            tag = tok.tag
            if tag not in ("NNP", "NNG", "SL", "SH"):
                continue
            form = tok.form.strip()
            if not form or _ALPHA_NUM_RE.match(form):
                continue
            if tag == "NNG" and len(form) < 2:
                continue
            if tag == "SL" and len(form) < 2:
                continue
            if form.lower() in _STOPWORDS:
                continue
            out.append((form, tag))
        return out

    for m in _FALLBACK_TOKEN_RE.finditer(text):
        w = m.group(0)
        if w.lower() in _STOPWORDS:
            continue
        tag = "SL" if w[0].isascii() else "NNG"
        out.append((w, tag))
    return out


def background_idf(word: str, tag: str = "NNG", *, zipf_fn=None, cutoff: float = DEFAULT_ZIPF_CUTOFF) -> float:
    """외부 한국어 빈도표(wordfreq Zipf) 기반 배경 IDF.
    - zipf >= cutoff(기본 4.5)인 흔한 일상어는 0.0으로 컷.
    - 사전에 없는 고유명사·신조어는 zipf=0 → 최대 6.0.
    """
    fn = zipf_fn if zipf_fn is not None else _get_zipf_fn()
    if fn is None:
        return 3.0
    z = float(fn(word, "ko"))
    if tag == "SL":
        z = max(z, float(fn(word, "en")) * 0.75)
    if z >= cutoff:
        return 0.0
    return max(0.0, 6.0 - z)


def rank_person_words(
    by_person: dict[str, list[str]],
    *,
    error_words: list[str] | None = None,
    vocab_by_person: dict[str, list[str]] | None = None,
    top_k: int = 20,
    zipf_fn=None,
    bg_weight: float = DEFAULT_BG_WEIGHT,
    people_weight: float = DEFAULT_PEOPLE_WEIGHT,
    zipf_cutoff: float = DEFAULT_ZIPF_CUTOFF,
) -> dict[str, list[dict]]:
    """사람별 확인된 글에서 상위 단어 힌트 목록을 계산한다.
    반환: {person: [{word, score, tf, idfBg, idfPeople, tag, isError}, ...]}
    """
    all_people = sorted(set(by_person.keys()) | set((vocab_by_person or {}).keys()))
    if not all_people:
        return {}

    # 교정 이력 단어 토큰 집합
    err_tokens: set[str] = set()
    for phrase in (error_words or []):
        p_clean = (phrase or "").strip()
        if len(p_clean) >= 2:
            err_tokens.add(p_clean.lower())
        for w, _ in extract_terms(p_clean):
            err_tokens.add(w.lower())

    # 사람별 TF·품사 집계
    tf_by_person: dict[str, Counter] = {}
    best_tag: dict[str, str] = {}
    canonical_form: dict[str, str] = {}
    df_counter: Counter = Counter()

    for person in all_people:
        cnt: Counter = Counter()
        for txt in by_person.get(person) or []:
            for w, tag in extract_terms(txt):
                key = w.lower()
                cnt[key] += 1
                canonical_form.setdefault(key, w)
                if _TYPE_WEIGHTS.get(tag, 1.0) > _TYPE_WEIGHTS.get(best_tag.get(key, "NNG"), 1.0):
                    best_tag[key] = tag
        for vtxt in (vocab_by_person or {}).get(person) or []:
            v_clean = (vtxt or "").strip()
            if len(v_clean) >= 2:
                key = v_clean.lower()
                cnt[key] += 2
                canonical_form[key] = v_clean
                best_tag[key] = "NNP"
        tf_by_person[person] = cnt
        for key in cnt:
            df_counter[key] += 1

    n_people = max(1, len(all_people))
    result: dict[str, list[dict]] = {}

    for person in all_people:
        cnt = tf_by_person[person]
        scored = []
        for key, tf in cnt.items():
            word = canonical_form[key]
            tag = best_tag.get(key, "NNG")
            idf_bg = background_idf(word, tag, zipf_fn=zipf_fn, cutoff=zipf_cutoff)
            is_err = key in err_tokens
            # 배경 빈도가 매우 높은 일반 일상어는 교정 이력이 없으면 제외
            if idf_bg <= 0.0 and not is_err:
                continue
            idf_people = math.log((1.0 + n_people) / (1.0 + df_counter[key])) + 1.0
            w_type = _TYPE_WEIGHTS.get(tag, 1.0)
            w_err = 1.8 if is_err else 1.0
            score = math.log1p(tf) * (bg_weight * idf_bg + people_weight * idf_people) * w_type * w_err
            if score > 0:
                scored.append({
                    "word": word,
                    "score": round(score, 3),
                    "tf": tf,
                    "idfBg": round(idf_bg, 2),
                    "idfPeople": round(idf_people, 2),
                    "tag": tag,
                    "isError": is_err,
                })
        scored.sort(key=lambda x: (-x["score"], -x["tf"], x["word"]))
        result[person] = scored[:top_k]
    return result


def merge_prompt_hints(
    base_hints: dict | None,
    *,
    participants: list[str] | None = None,
    person_words: list[str] | None = None,
    max_terms: int = DEFAULT_MAX_TERMS,
    max_chars: int = DEFAULT_MAX_CHARS,
) -> dict:
    """기존 단어장 힌트 + 참가자 이름 + 사람별 상위 단어를 한도(max_terms, max_chars) 안에서 합친다."""
    base = base_hints or {}
    fixes = list(base.get("fixes") or [])
    ids = list(base.get("ids") or [])

    ordered: list[str] = []
    seen: set[str] = set()

    def _add(term: str):
        t = (term or "").strip()
        if not t:
            return
        k = t.lower()
        if k in seen:
            return
        seen.add(k)
        ordered.append(t)

    # 1순위: 참가자 이름(대화에서 서로 부르므로 모든 트랙에 우선 포함)
    for p in (participants or []):
        if p and p != "나":
            _add(p)
    # 2순위: 기존 단어장 힌트
    for part in (base.get("prompt") or "").split(","):
        _add(part)
    # 3순위: 사람별 상위 단어
    for w in (person_words or []):
        _add(w)

    picked: list[str] = []
    used_chars = 0
    for term in ordered:
        if len(picked) >= max_terms:
            break
        add_len = len(term) + (2 if picked else 0)
        if used_chars + add_len > max_chars:
            continue
        picked.append(term)
        used_chars += add_len

    return {
        "prompt": ", ".join(picked),
        "ids": ids,
        "fixes": fixes,
    }


def load_from_api(call, *, top_k: int = 20) -> dict[str, list[str]]:
    """API GET /api/recordings/confirmed-texts로 사람별 상위 단어 목록({person: [word, ...]})을 계산한다.
    구버전 서버(404)거나 실패하면 빈 딕셔너리를 돌려준다.
    """
    try:
        data = call("GET", "/api/recordings/confirmed-texts") or {}
    except Exception:
        return {}
    ranked = rank_person_words(
        data.get("byPerson") or {},
        error_words=data.get("errorWords") or [],
        vocab_by_person=data.get("vocabByPerson") or {},
        top_k=top_k,
    )
    return {p: [x["word"] for x in items] for p, items in ranked.items() if items}
