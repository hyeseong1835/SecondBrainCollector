"""evalmetrics.py 및 compare.py --ref / --eval-only 단위 시험."""
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
import compare as C
import evalmetrics as EM


class EvalMetricsTests(unittest.TestCase):
    def test_normalize_and_edit_distance(self):
        self.assertEqual(EM.normalize_text("SecondBrain, 열어 줘!", keep_space=False), "secondbrain열어줘")
        self.assertEqual(EM.normalize_text("SecondBrain,  열어 줘!", keep_space=True), "secondbrain 열어 줘")
        self.assertEqual(EM.edit_distance("abc", "abc"), 0)
        self.assertEqual(EM.edit_distance("abc", "axc"), 1)
        self.assertEqual(EM.edit_distance("세컨브레인", "secondbrain"), 11)
        self.assertEqual(EM.edit_distance(["집", "크기가", "크고"], ["집", "크기가", "좋고"]), 1)

    def test_cer_vs_cer_space_and_wer(self):
        refs = [{"startMs": 0, "endMs": 3000, "text": "학생 요금제면 무료예요."}]
        # 띄어쓰기만 틀린 경우: 공백 제외 CER은 0%, 공백 포함 CER과 WER은 > 0%
        hyps = [{"startMs": 0, "endMs": 3000, "text": "학생요금제면 무료예요"}]
        ev = EM.evaluate(refs, hyps)
        self.assertEqual(ev["cer"], 0.0)
        self.assertGreater(ev["cerSpace"], 0.0)
        self.assertGreater(ev["wer"], 0.0)
        self.assertEqual(ev["matchedSegments"], 1)
        self.assertEqual(ev["refSegments"], 1)

    def test_discord_overlapping_speakers_aligned_separately(self):
        refs = [
            {"startMs": 1000, "endMs": 10000, "speaker": "안재겸", "text": "시설도 좋아요"},
            {"startMs": 2000, "endMs": 9000, "speaker": "나", "text": "노션 학생 요금제"},
        ]
        hyps = [
            {"startMs": 1200, "endMs": 9500, "speaker": "안재겸", "text": "시술도 좋아요"},
            {"startMs": 2100, "endMs": 8800, "speaker": "나", "text": "노션 학생 요금제"},
        ]
        ev = EM.evaluate(refs, hyps, terms=["노션", "학생 요금제"])
        self.assertEqual(ev["matchedSegments"], 2)
        # 안재겸 6자 중 1자 오인식(술→설), 나 7자 완전 일치 -> 1/13 = 7.7%
        self.assertEqual(ev["cer"], 7.7)
        self.assertEqual(ev["termTotal"], 2)
        self.assertEqual(ev["termHits"], 2)
        self.assertEqual(ev["termHitRate"], 100.0)

    def test_hyp_assigned_only_to_best_overlap_ref(self):
        refs = [
            {"startMs": 0, "endMs": 5000, "text": "첫번째 문장"},
            {"startMs": 5000, "endMs": 10000, "text": "두번째 문장"},
        ]
        # 4800~9500은 두 번째 구간과 훨씬 많이 겹치므로 두 번째에만 배정
        hyps = [{"startMs": 4800, "endMs": 9500, "text": "두번째 문장"}]
        aligned = EM.align_segments(refs, hyps)
        self.assertEqual(len(aligned[0][1]), 0)
        self.assertEqual(len(aligned[1][1]), 1)

    def test_shift_and_filter_refs(self):
        refs = [
            {"startMs": 10000, "endMs": 15000, "text": "앞"},
            {"startMs": 20000, "endMs": 25000, "text": "안쪽"},
            {"startMs": 40000, "endMs": 45000, "text": "뒤"},
        ]
        shifted = EM.shift_and_filter_refs(refs, start_sec=20.0, duration_sec=15.0)
        self.assertEqual(len(shifted), 1)
        self.assertEqual(shifted[0]["text"], "안쪽")
        self.assertEqual(shifted[0]["startMs"], 0)
        self.assertEqual(shifted[0]["endMs"], 5000)

    def test_apply_correction_layer(self):
        segs = [
            {"seq": 0, "startMs": 0, "endMs": 3000, "text": "집 크기가 크고 시술도 좋아요"},
            {"seq": 1, "startMs": 3000, "endMs": 6000, "text": "핵생 요금제랑 보승금"},
        ]
        corr = {
            "edits": [
                {"seq": 0, "pairs": [{"from": "시술도", "to": "시설도"}]},
                {"seq": 1, "pairs": [
                    {"from": "핵생", "to": "학생"},
                    {"from": "보승금", "to": "보증금", "reverted": True},
                ]},
            ]
        }
        updated, applied = EM.apply_correction_layer(segs, corr)
        self.assertEqual(applied, 2)
        self.assertEqual(updated[0]["text"], "집 크기가 크고 시설도 좋아요")
        self.assertEqual(updated[1]["text"], "학생 요금제랑 보승금")
        # 원본 불변 확인
        self.assertEqual(segs[0]["text"], "집 크기가 크고 시술도 좋아요")

    def test_load_refs_and_compare_eval_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp)
            api_detail = [{
                "device": "laptop",
                "file": "2026-12-07/meeting.m4a",
                "pipeline": {"name": "whisper-cpp", "version": "2", "settingsVersion": 1},
                "segments": [
                    {"seq": 0, "startMs": 0, "endMs": 5000, "speaker": "안재겸", "text": "시설도 좋아요", "edited": True},
                    {"seq": 1, "startMs": 5000, "endMs": 9000, "speaker": "나", "text": "그냥 미편집", "edited": False},
                ],
            }]
            ref_path = p / "ref.json"
            ref_path.write_text(json.dumps(api_detail, ensure_ascii=False), encoding="utf-8")
            refs = EM.load_refs(ref_path, only_edited=True)
            self.assertEqual(len(refs), 1)
            self.assertEqual(refs[0]["text"], "시설도 좋아요")

            hyp_path = p / "hyp.json"
            hyp_path.write_text(json.dumps({
                "pipeline": {"name": "whisper-cpp", "version": "2", "settingsVersion": 1},
                "segments": [
                    {"seq": 0, "startMs": 0, "endMs": 5000, "speaker": "안재겸", "text": "시술도 좋아요"},
                ],
            }, ensure_ascii=False), encoding="utf-8")

            corr_path = p / "corr.json"
            corr_path.write_text(json.dumps({
                "edits": [{"seq": 0, "pairs": [{"from": "시술도", "to": "시설도"}]}]
            }, ensure_ascii=False), encoding="utf-8")

            rows = C.eval_only([str(hyp_path)], refs, ["시설"], corr_path)
            self.assertEqual(len(rows), 2)
            self.assertGreater(rows[0]["eval"]["cer"], 0.0)
            self.assertEqual(rows[1]["eval"]["cer"], 0.0)
            self.assertEqual(rows[0]["eval"]["termHitRate"], 0.0)
            self.assertEqual(rows[1]["eval"]["termHitRate"], 100.0)

            tbl = C.table(rows)
            self.assertIn("CER", tbl)
            self.assertIn("용어적중", tbl)
            self.assertIn("+교정(1)", tbl)


if __name__ == "__main__":
    unittest.main()
