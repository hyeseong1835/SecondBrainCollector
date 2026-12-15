"""llm_correct.py 단위 시험 (가짜 CLI runner 기반)."""
import json
import subprocess
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
import llm_correct as LC


def _fake_runner(stdout: str = "", stderr: str = "", returncode: int = 0):
    calls = []

    def _run(cmd, **kwargs):
        calls.append((cmd, kwargs.get("input", "")))
        return subprocess.CompletedProcess(cmd, returncode, stdout=stdout, stderr=stderr)

    _run.calls = calls
    return _run


class LlmCorrectTests(unittest.TestCase):
    def test_chunk_segments_with_overlap(self):
        segs = [{"seq": i, "startMs": i * 1000, "endMs": (i + 1) * 1000, "text": f"문장 {i}"} for i in range(10)]
        chunks = LC.chunk_segments(segs, max_segs=4, max_chars=9999, ctx_before=2, ctx_after=1)
        self.assertEqual(len(chunks), 3)
        self.assertEqual([s["seq"] for s in chunks[0]["targets"]], [0, 1, 2, 3])
        self.assertEqual([s["seq"] for s in chunks[0]["before"]], [])
        self.assertEqual([s["seq"] for s in chunks[0]["after"]], [4])
        self.assertEqual([s["seq"] for s in chunks[1]["before"]], [2, 3])
        self.assertEqual([s["seq"] for s in chunks[1]["targets"]], [4, 5, 6, 7])
        self.assertEqual([s["seq"] for s in chunks[1]["after"]], [8])
        self.assertEqual([s["seq"] for s in chunks[2]["before"]], [6, 7])
        self.assertEqual([s["seq"] for s in chunks[2]["targets"]], [8, 9])
        self.assertEqual([s["seq"] for s in chunks[2]["after"]], [])

    def test_build_prompt_includes_context_and_hints(self):
        ch = {
            "before": [{"seq": 0, "speaker": "안재겸", "text": "앞 문장"}],
            "targets": [{"seq": 1, "speaker": "나", "text": "노셔 핵생 요금제"}],
            "after": [{"seq": 2, "speaker": "이현우", "text": "뒤 문장"}],
        }
        p = LC.build_prompt(
            ch,
            participants=["안재겸", "이현우"],
            vocab_hints={"prompt": "노션, SecondBrain", "fixes": [{"wrong": "세컨브레인", "right": "SecondBrain"}]},
            person_hints={"안재겸": ["보증금", "터미널"]},
        )
        self.assertIn("참가자 이름: 안재겸, 이현우", p)
        self.assertIn("단어장 힌트: 노션, SecondBrain", p)
        self.assertIn("세컨브레인→SecondBrain", p)
        self.assertIn("사람별 단어(안재겸): 보증금, 터미널", p)
        self.assertIn("[1] 나: 노셔 핵생 요금제", p)

    def test_validate_filters_hallucination_and_punct_only(self):
        targets = [
            {"seq": 3, "startMs": 22190, "text": "집 크기가 훨씬 더 크고 시술도 좋아요."},
            {"seq": 4, "startMs": 30000, "text": "학생요금제 무료"},
        ]
        raw = {
            "edits": [
                {"seq": 99, "pairs": [{"from": "없음", "to": "바뀜"}]},
                {"seq": 3, "pairs": [
                    {"from": "시술도", "to": "시설도"},
                    {"from": "좋아요.", "to": "좋아요!"},  # 문장부호만 변경 -> 차단
                    {"from": "없는구절", "to": "환각"},     # 원문에 없음 -> 차단
                    {"from": "집", "to": "아주 길게 말을 지어내서 덧붙여 버리는 환각 문장 전체를 넣어 버리기 테스트"},  # 과도한 길이 -> 차단
                ]},
                {"seq": 4, "pairs": [
                    {"from": "학생요금제", "to": "학생 요금제"},  # 띄어쓰기 변경 -> 허용
                ]},
            ]
        }
        edits, dropped = LC.validate_chunk_edits(raw, targets)
        self.assertEqual(len(edits), 2)
        self.assertEqual(edits[0]["pairs"], [{"from": "시술도", "to": "시설도"}])
        self.assertEqual(edits[1]["pairs"], [{"from": "학생요금제", "to": "학생 요금제"}])
        self.assertEqual(len(dropped), 4)

    def test_run_provider_claude_wrapper_and_code_fence(self):
        inner = '```json\n{"edits": [{"seq": 0, "pairs": [{"from": "시술도", "to": "시설도"}]}]}\n```'
        stdout = json.dumps({"type": "result", "is_error": False, "result": inner}, ensure_ascii=False)
        runner = _fake_runner(stdout=stdout)
        obj = LC.run_provider("claude", "prompt", runner=runner)
        self.assertEqual(obj["edits"][0]["seq"], 0)
        self.assertIn("-p", runner.calls[0][0])
        self.assertIn("--output-format", runner.calls[0][0])

    def test_run_provider_agy_wrapper(self):
        stdout = json.dumps({"response": '{"edits": []}'}, ensure_ascii=False)
        runner = _fake_runner(stdout=stdout)
        obj = LC.run_provider("agy", "prompt", runner=runner)
        self.assertEqual(obj, {"edits": []})
        self.assertEqual(runner.calls[0][0][1:5], ["--output-format", "json", "-p", "prompt"])
        self.assertIsNone(runner.calls[0][1])

    def test_run_provider_detects_quota_error(self):
        runner = _fake_runner(stderr="Error: rate limit reached for this account", returncode=1)
        with self.assertRaises(LC.ProviderError) as ctx:
            LC.run_provider("claude", "prompt", runner=runner)
        self.assertEqual(ctx.exception.kind, "quota")

        # exit 0이지만 is_error=true인 경우
        stdout = json.dumps({"is_error": True, "result": "You have reached your usage limit."})
        runner2 = _fake_runner(stdout=stdout, returncode=0)
        with self.assertRaises(LC.ProviderError) as ctx2:
            LC.run_provider("claude", "prompt", runner=runner2)
        self.assertEqual(ctx2.exception.kind, "quota")

    def test_correct_segments_end_to_end(self):
        segs = [
            {"seq": 0, "startMs": 1000, "endMs": 4000, "speaker": "안재겸", "text": "집 크기가 크고 시술도 좋아요"},
            {"seq": 1, "startMs": 4000, "endMs": 8000, "speaker": "이현우", "text": "보승금은 얼마야"},
        ]
        stdout = json.dumps({
            "response": json.dumps({
                "edits": [
                    {"seq": 0, "pairs": [{"from": "시술도", "to": "시설도"}]},
                    {"seq": 1, "pairs": [{"from": "보승금은", "to": "보증금은"}]},
                ]
            }, ensure_ascii=False)
        }, ensure_ascii=False)
        runner = _fake_runner(stdout=stdout)
        res = LC.correct_segments(segs, provider="agy", runner=runner)
        self.assertEqual(res["provider"], "agy")
        self.assertEqual(len(res["edits"]), 2)
        self.assertEqual(res["segmentHash"], LC.segment_hash(segs))

    def test_run_provider_via_worker_polls_and_maps_rate_limit(self):
        calls = []
        polls = [
            {"id": 501, "status": "queued"},
            {"id": 501, "status": "done", "outputJson": {"edits": [{"seq": 0, "pairs": [{"from": "시술도", "to": "시설도"}]}]}},
        ]

        def fake_api(method, path, body=None):
            calls.append((method, path, body))
            if method == "POST" and path == "/api/ai/jobs":
                self.assertEqual(body["lane"], "batch")
                self.assertEqual(body["executionMode"], "structured")
                self.assertEqual(body["sessionPolicy"], "stateless")
                return {"id": 501, "status": "queued"}
            if method == "GET" and path == "/api/ai/jobs/501":
                return polls.pop(0)
            raise AssertionError(f"unexpected call: {method} {path}")

        obj = LC.run_provider_via_worker(fake_api, "claude", "prompt", sleep_fn=lambda _: None)
        self.assertEqual(obj["edits"][0]["seq"], 0)
        self.assertEqual(len(calls), 3)

        def rate_limited_api(method, path, body=None):
            if method == "POST":
                return {"id": 502, "status": "queued"}
            return {"id": 502, "status": "rate_limited", "error": "한도 도달"}

        with self.assertRaises(LC.ProviderError) as ctx:
            LC.run_provider_via_worker(rate_limited_api, "claude", "prompt", sleep_fn=lambda _: None)
        self.assertEqual(ctx.exception.kind, "quota")

    def test_fetch_remote_prompt_and_build_prompt(self):
        def fake_api(method, path, body=None):
            return {"body": "커스텀 지시문", "systemContract": '{"edits": []}'}

        body, contract = LC.fetch_remote_prompt(fake_api, "stt_correct")
        self.assertEqual(body, "커스텀 지시문")
        p = LC.build_prompt(
            {"before": [], "targets": [{"seq": 0, "text": "테스트"}], "after": []},
            custom_instructions=body,
            system_contract=contract,
        )
        self.assertIn("커스텀 지시문", p)
        self.assertIn('{"edits": []}', p)


if __name__ == "__main__":
    unittest.main()
