"""person_hints.py 단위 시험."""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
import person_hints as PH


class PersonHintsTests(unittest.TestCase):
    def test_background_idf_cuts_common_words_and_keeps_domain_terms(self):
        # 실제 wordfreq 기반: 일상어는 컷(0.0), 고유명사/전문용어는 높은 점수
        self.assertEqual(PH.background_idf("사람", "NNG"), 0.0)
        self.assertEqual(PH.background_idf("시간", "NNG"), 0.0)
        self.assertGreater(PH.background_idf("SecondBrain", "SL"), 4.5)
        self.assertGreater(PH.background_idf("보증금", "NNG"), 1.0)

    def test_rank_person_words_solves_both_tfidf_pitfalls(self):
        # 1) 표본이 적을 때 일반어("점심", "지하철" 등)가 흔하면 컷/감점
        # 2) 여러 사람이 공통으로 쓰는 고유명사("SecondBrain")도 배경 IDF로 살아남음
        # 3) 특정인만 쓰는 전문어 + 교정 이력 단어("노션", "보증금", "스케줄")가 최상위
        by_person = {
            "안재겸": [
                "SecondBrain 배포랑 보증금 문제랑 스케줄을 맞춰야 해요. 시간 있으면 오늘 사람 만나서 얘기해요.",
                "보증금은 천만원이고 스케줄은 이번 주에 잡을게요.",
            ],
            "이현우": [
                "SecondBrain 노션 학생 요금제로 쓰고 있어요. 시간 날 때 확인해 볼게요.",
                "노션 권한이 안 뜨는데 학생 요금제 다시 볼게요.",
            ],
        }
        ranked = PH.rank_person_words(
            by_person,
            error_words=["보증금", "스케줄", "노션"],
            top_k=10,
        )
        ajg = [x["word"] for x in ranked["안재겸"]]
        lhw = [x["word"] for x in ranked["이현우"]]

        # 일반 일상어("시간", "오늘", "사람", "얘기")는 탈락
        for common in ("시간", "오늘", "사람", "얘기"):
            self.assertNotIn(common, ajg)
            self.assertNotIn(common, lhw)

        # 두 사람 모두에게 등장하는 공통 고유명사 SecondBrain도 살아남음
        self.assertIn("SecondBrain", ajg)
        self.assertIn("SecondBrain", lhw)

        # 사람별 특화 + 교정 이력 단어가 상위
        self.assertIn("보증금", ajg[:4])
        self.assertIn("스케줄", ajg[:4])
        self.assertIn("노션", lhw[:4])

    def test_merge_prompt_hints_respects_order_and_limits(self):
        base = {"prompt": "SecondBrain, 청강대", "ids": [1, 2], "fixes": [{"id": 3, "wrong": "노셔", "right": "노션"}]}
        merged = PH.merge_prompt_hints(
            base,
            participants=["안재겸", "이현우", "나"],
            person_words=["보증금", "SecondBrain", "스케줄", "노션"],
            max_terms=5,
            max_chars=40,
        )
        # "나" 제외, 참가자 이름 우선, 중복("SecondBrain") 제거, 한도 준수
        self.assertTrue(merged["prompt"].startswith("안재겸, 이현우, SecondBrain"))
        self.assertNotIn("나", merged["prompt"].split(", "))
        self.assertLessEqual(len(merged["prompt"]), 40)
        self.assertEqual(merged["ids"], [1, 2])
        self.assertEqual(len(merged["fixes"]), 1)

    def test_analyze_discord_bundle_item_hints_separates_tracks(self):
        import json
        import tempfile
        from types import SimpleNamespace
        import analyze as AN

        orig_chosen, orig_ph, orig_off, orig_picks = AN.CHOSEN, AN.PERSON_HINTS, AN.VOCAB_OFF, dict(AN.PICKS)
        try:
            AN.CHOSEN = SimpleNamespace(
                pipe=SimpleNamespace(hints=True),
                settings={"useHints": True, "hintMax": 20, "hintChars": 200},
            )
            AN.PERSON_HINTS = {
                "안재겸": ["보증금", "터미널"],
                "이현우": ["노션", "요금제"],
            }
            AN.VOCAB_OFF = False
            AN.PICKS.clear()
            fake_call = lambda m, p, body=None: {"prompt": "SecondBrain", "hints": [{"id": 1, "text": "SecondBrain"}], "fixes": []}
            bundle = SimpleNamespace(
                source="discord-bot",
                items=[
                    SimpleNamespace(speaker="안재겸", track="111", path=Path("a.m4a")),
                    SimpleNamespace(speaker="이현우", track="222", path=Path("b.m4a")),
                ],
            )
            with tempfile.TemporaryDirectory() as td:
                _, per_item = AN.bundle_item_hints(fake_call, bundle, Path(td))
                self.assertEqual(len(per_item), 2)
                h0 = json.loads(per_item[0].read_text(encoding="utf-8"))["prompt"]
                h1 = json.loads(per_item[1].read_text(encoding="utf-8"))["prompt"]
                # 참가자 전원 이름은 양쪽 트랙 모두에 포함
                for name in ("안재겸", "이현우"):
                    self.assertIn(name, h0)
                    self.assertIn(name, h1)
                # 사람별 단어는 각자 트랙에만 포함
                self.assertIn("보증금", h0)
                self.assertNotIn("노션", h0)
                self.assertIn("노션", h1)
                self.assertNotIn("보증금", h1)
        finally:
            AN.CHOSEN, AN.PERSON_HINTS, AN.VOCAB_OFF = orig_chosen, orig_ph, orig_off
            AN.PICKS.clear()
            AN.PICKS.update(orig_picks)


if __name__ == "__main__":
    unittest.main()
