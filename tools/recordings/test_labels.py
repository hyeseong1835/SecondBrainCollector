"""화자 라벨 반영 시험: python -m unittest test_labels (임시 폴더의 목소리 저장소, 가짜 API·가짜 임베딩. sherpa-onnx·실제 녹음·서버를 쓰지 않음)"""
import json, tempfile, unittest, unittest.mock
from pathlib import Path
import numpy as np
import voices as V
import labels as L

RNG = np.random.default_rng(11)


def vec():
    return V.unit(RNG.standard_normal(V.DIM))


class FakeApi:
    def __init__(self, labels, reverts=None):
        self.labels, self.reverts, self.calls = labels, reverts, []

    def __call__(self, method, path, body=None):
        self.calls.append((method, path, body))
        if method == "GET": return (self.reverts or []) if "reverts=true" in path else self.labels
        if path.endswith("/applied"): return {"applied": len(body["items"])}
        if path.endswith("/reverted"): return {"reverted": len(body["items"])}
        return {"clusters": len(body["groups"])}

    def writes(self):
        return [c for c in self.calls if c[0] != "GET"]


class FakeEmbed:
    def __init__(self, emb=None, sec=12.0):
        self.emb, self.sec, self.seen = emb, sec, []

    def __call__(self, label):
        self.seen.append(label["id"])
        if self.sec < V.MIN_TURN_SEC: return None, self.sec, "짧아 표본 안 만듦"
        return self.emb, self.sec, None


def lb(i, **kw):
    return {"id": i, "target": "speaker", "cluster": None, "device": "phone", "file": "2026-11-14/a.m4a",
            "pipeline": {"name": "whisper-cpp", "version": "2", "settingsVersion": 1}, "speaker": "화자1", "seq": None, "person": "민수",
            "kind": "confirm", "ranges": [{"seq": 0, "startMs": 0, "endMs": 8000}], "members": [], "source": "phone",
            "startedAt": "2026-11-14T13:05:00+09:00", "files": [], **kw}


class Base(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name) / "voices"
        self.store = V.Store(self.dir)
        self.eval = Path(self.tmp.name) / "label-eval.jsonl"
        p = unittest.mock.patch.object(L, "eval_path", lambda: self.eval)
        p.start(); self.addCleanup(p.stop)

    def tearDown(self): self.tmp.cleanup()

    def unknown(self, file, label, cluster, emb=None, sec=20.0, source="phone"):
        return self.store.add(emb if emb is not None else vec(), person=None, source=source, file=file, at="2026-11-14T10:00:00+09:00",
                              sec=sec, label=label, cluster=cluster)

    def run_sync(self, labels, dry_run=False, embed=None, reverts=None):
        api = FakeApi(labels, reverts)
        out = L.sync(api, dry_run=dry_run, log=lambda *_: None, store=self.store, embed=embed or FakeEmbed(vec()), at_exit=False)
        return api, out


class LabelTests(Base):
    def test_cluster_confirm_when_members_overlap(self):
        self.unknown("a.m4a", "화자1", 3); self.unknown("b.m4a", "화자2", 3)
        api, out = self.run_sync([lb(1, target="cluster", cluster=3, members=[{"device": "phone", "file": "a.m4a", "label": "화자1"},
                                                                                 {"device": "phone", "file": "b.m4a", "label": "화자2"}])])
        self.assertEqual([s["person"] for s in V.Store(self.dir).samples], ["민수", "민수"])
        self.assertIn("표본 2개", out[0][1])
        self.assertEqual(api.writes()[0], ("POST", "/api/recordings/speaker-labels/applied", {"items": [{"id": 1, "note": out[0][1]}]}))

    def test_cluster_skipped_when_renumbered(self):
        self.unknown("x.m4a", "화자1", 3); self.unknown("y.m4a", "화자1", 3)
        _, out = self.run_sync([lb(1, target="cluster", cluster=3, members=[{"device": "phone", "file": "a.m4a", "label": "화자1"},
                                                                               {"device": "phone", "file": "b.m4a", "label": "화자2"}])])
        self.assertIn("묶음이 바뀜", out[0][1])
        self.assertTrue(all(s["person"] is None for s in self.store.samples))

    def test_speaker_label_moves_unknown_sample_without_embedding(self):
        e = vec()
        old = self.unknown("2026-11-14/a.m4a", "화자1", 5, emb=e, sec=33.0)
        embed = FakeEmbed(vec())
        _, out = self.run_sync([lb(2)], embed=embed)
        self.assertEqual(embed.seen, [])   # 표본이 있으면 다시 뽑지 않는다
        s = V.Store(self.dir)
        self.assertEqual(len(s.samples), 1)
        self.assertEqual((s.samples[0]["person"], s.samples[0]["confirmed"], s.samples[0]["labelId"], s.samples[0]["sec"]), ("민수", True, 2, 33.0))
        self.assertNotIn("cluster", s.samples[0])
        self.assertAlmostEqual(float(s.emb[0] @ e), 1.0, places=5)
        self.assertIn(f"표본 바꿈 #{old['id']}", out[0][1])

    def test_short_reembed_makes_no_sample(self):
        _, out = self.run_sync([lb(3, target="segment", seq=4, speaker="아빠")], embed=FakeEmbed(None, sec=1.2))
        self.assertEqual(self.store.samples, [])
        self.assertIn("짧아", out[0][1])

    def test_guess_right_and_wrong_write_eval(self):
        dad = vec()
        for _ in range(2): self.store.add(dad, person="아빠", source="call", file="call/x.m4a")
        _, out = self.run_sync([lb(4, speaker="아빠", person=None, kind="guess_right"),
                                lb(5, file="2026-11-14/b.m4a", speaker="아빠", person=None, kind="guess_wrong")], embed=FakeEmbed(dad, sec=9.0))
        rows = [json.loads(x) for x in self.eval.read_text(encoding="utf-8").splitlines()]
        self.assertEqual([(r["labelId"], r["kind"], r["guessed"], r["person"]) for r in rows], [(4, "guess_right", "아빠", "아빠"), (5, "guess_wrong", "아빠", None)])
        self.assertAlmostEqual(rows[0]["sim"], 1.0, places=3)
        self.assertEqual(rows[0]["top"][0][0], "아빠")
        s = V.Store(self.dir)
        self.assertEqual(len(s.rows("아빠")), 3)   # 맞음은 표본 하나 더, 틀림(이름 없음)은 평가만
        self.assertIn("평가 기록만", out[1][1])

    def test_dry_run_writes_nothing(self):
        self.unknown("2026-11-14/a.m4a", "화자1", 5)
        self.unknown("a.m4a", "화자1", 3); self.unknown("b.m4a", "화자2", 3)
        api, out = self.run_sync([lb(6), lb(7, speaker="아빠", person=None, kind="guess_right")], dry_run=True)
        self.assertEqual(api.writes(), [])
        self.assertFalse(self.dir.exists())
        self.assertFalse(self.eval.exists())
        self.assertEqual(len(out), 2)

    def test_push_clusters_has_no_embeddings(self):
        self.unknown("a.m4a", "화자1", 3, sec=7.5); self.unknown("laptop-mic/2026-11-14/b.m4a", "화자2", 3, source="laptop-mic")
        self.unknown("c.m4a", "화자1", 9)   # 녹음 하나뿐인 묶음은 빠진다
        api, _ = self.run_sync([])
        put = [c for c in api.writes() if c[0] == "PUT"]
        self.assertEqual(len(put), 1)
        body = put[0][2]
        self.assertEqual(put[0][1], "/api/recordings/speaker-clusters")
        self.assertEqual([g["cluster"] for g in body["groups"]], [3])
        ms = body["groups"][0]["members"]
        self.assertEqual({(m["device"], m["file"], m["label"]) for m in ms}, {("phone", "a.m4a", "화자1"), ("laptop", "laptop-mic/2026-11-14/b.m4a", "화자2")})
        self.assertEqual(set(ms[0]), {"device", "file", "label", "sec", "source", "at"})
        text = json.dumps(body, ensure_ascii=False)
        self.assertLess(len(text), 600)   # 192차원 벡터가 들어가면 훨씬 길다
        self.assertEqual([c for c in api.writes() if c[0] == "POST"], [])   # 라벨이 없으면 반영 표시 안 함

    def test_server_error_does_not_raise(self):
        def bad(*_): raise OSError("404")
        self.assertEqual(L.sync(bad, log=lambda *_: None, store=self.store, at_exit=False), [])

    def test_pieces_split_by_member_offsets(self):
        x = lb(8, ranges=[{"seq": 0, "startMs": 1000, "endMs": 3000}, {"seq": 1, "startMs": 19000, "endMs": 42000}],
               files=[{"file": "a.m4a", "startedAt": "2026-11-14T12:00:00+09:00", "endedAt": "2026-11-14T12:00:20+09:00", "offsetMs": 0},
                      {"file": "b.m4a", "startedAt": "2026-11-14T12:00:40+09:00", "endedAt": "2026-11-14T12:01:00+09:00", "offsetMs": 40000}])
        self.assertEqual(L.pieces(x), [("a.m4a", 1000, 3000), ("a.m4a", 19000, 20000), ("b.m4a", 0, 2000)])
        self.assertEqual(L.local_path("call", "call/2026-11-14/통화 a.m4a"), L.ROOT / "call" / "2026-11-14/통화 a.m4a")


class AliasTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name) / "voices"
        self.eval = Path(self.tmp.name) / "label-eval.jsonl"
        p = unittest.mock.patch.object(L, "eval_path", lambda: self.eval)
        p.start(); self.addCleanup(p.stop)

    def tearDown(self): self.tmp.cleanup()

    def sync(self, store, labels, emb=None):
        return L.sync(FakeApi(labels), log=lambda *_: None, store=store, embed=FakeEmbed(emb if emb is not None else vec()), at_exit=False)

    def test_canonical_used_for_samples_cluster_and_eval(self):
        s = V.Store(self.dir)
        s.aliases.update({"아버지": "아빠", "민수형": "민수"})   # 진짜 Store의 별칭 표(set_alias가 채우는 곳)
        dad = vec()
        for _ in range(2): s.add(dad, person="아빠", source="call", file="call/x.m4a")
        for f in ("a.m4a", "b.m4a"): s.add(vec(), person=None, source="phone", file=f, label="화자1", cluster=3, sec=9.0)
        with unittest.mock.patch.object(V, "grade", lambda src: {"call": "전화", "discord-output": "디스코드"}.get(src, "대면"), ):
            self.sync(s, [lb(1, target="cluster", cluster=3, person="민수형", members=[{"device": "phone", "file": "a.m4a", "label": "화자1"}]),
                          lb(2, file="c.m4a", speaker="아버지", person=None, kind="guess_right")], emb=dad)
        got = V.Store(self.dir)
        self.assertEqual(len(got.rows("민수")), 2)
        self.assertEqual(len(got.rows("아빠")), 3)
        self.assertEqual(got.rows("아버지") + got.rows("민수형"), [])
        r = json.loads(self.eval.read_text(encoding="utf-8"))
        self.assertEqual((r["guessed"], r["guessedRaw"], r["person"], r["personRaw"], r["grade"]), ("아빠", "아버지", "아빠", "아버지", "대면"))
        self.assertAlmostEqual(r["sim"], 1.0, places=3)

    def test_without_canonical_or_grade_names_stay(self):
        # 별칭·갈래가 없는 옛 voices.py를 흉내: 진짜 voices.py(병합 뒤)에서 canonical·grade를 잠깐 뺀다
        for owner, name in ((V.Store, "canonical"), (V, "grade")):
            saved = owner.__dict__.get(name)
            if saved is not None: delattr(owner, name); self.addCleanup(setattr, owner, name, saved)
        s = V.Store(self.dir)
        self.assertFalse(hasattr(s, "canonical"))
        self.sync(s, [lb(3, file="c.m4a", speaker="아버지", person=None, kind="guess_right")])
        r = json.loads(self.eval.read_text(encoding="utf-8"))
        self.assertEqual((r["guessed"], r["guessedRaw"], r["person"]), ("아버지", "아버지", "아버지"))
        self.assertNotIn("grade", r)
        self.assertEqual(len(V.Store(self.dir).rows("아버지")), 1)

    def test_people_values_with_extra_columns(self):
        m = vec()
        self.assertEqual(L._top({"아빠": (m, 2, 0.9)}, m)[0][0], "아빠")

    def test_device_for_discord_output_and_unknown_source(self):
        s = V.Store(self.dir)
        for f, src in (("d/a.m4a", "discord-output"), ("e/b.m4a", "new-source")):
            s.add(vec(), person=None, source=src, file=f, label="화자1", cluster=4, sec=8.0)
        logs = []
        body = L.cluster_body(s, logs.append)
        self.assertEqual([m["device"] for m in body["groups"][0]["members"]], ["laptop", "laptop"])
        self.assertTrue(any("new-source" in x for x in logs))


class RevertTests(Base):
    """라벨 되돌리기(서버 0085): 반영한 표본을 저장소에서 되돌림, 옛 반영 처리, 옛 서버(reverts 모름) 거르기"""
    def undone(self, x, **kw):
        return {**x, "appliedAt": "2026-11-19T10:00:00+09:00", "undoneAt": "2026-11-19T10:01:00+09:00", "revertedAt": None, **kw}

    def test_cluster_label_reverts_to_same_unknown_cluster(self):
        self.unknown("a.m4a", "화자1", 3); self.unknown("b.m4a", "화자2", 3)
        c = lb(1, target="cluster", cluster=3, members=[{"device": "phone", "file": "a.m4a", "label": "화자1"},
                                                          {"device": "phone", "file": "b.m4a", "label": "화자2"}])
        self.run_sync([c])
        self.assertEqual([(x["person"], x["labelId"]) for x in V.Store(self.dir).samples], [("민수", 1), ("민수", 1)])
        self.store = V.Store(self.dir)
        api, out = self.run_sync([], reverts=[self.undone(c)])
        s = V.Store(self.dir)
        self.assertEqual([(x["person"], x["label"], x["cluster"]) for x in s.samples], [(None, "화자1", 3), (None, "화자2", 3)])
        self.assertTrue(all("confirmed" not in x and "labelId" not in x and "was" not in x for x in s.samples))
        self.assertEqual(out, [])   # 반영한 라벨은 없다
        posts = [c for c in api.writes() if c[0] == "POST"]
        self.assertEqual(posts, [("POST", "/api/recordings/speaker-labels/reverted", {"items": [{"id": 1, "note": "되돌림: 모르는 화자로 2개"}]})])
        self.assertEqual([g["cluster"] for g in L.cluster_body(s)["groups"]], [3])   # "이 사람 누구?"에 다시 나온다

    def test_speaker_label_reverts_moved_unknown_and_deletes_reembedded(self):
        e = vec()
        self.unknown("2026-11-14/a.m4a", "화자1", 5, emb=e, sec=33.0)
        self.run_sync([lb(2), lb(3, target="segment", seq=4, speaker="아빠", person="영희")])
        self.store = V.Store(self.dir)
        self.assertEqual(sorted(x["person"] for x in self.store.samples), ["민수", "영희"])
        _, _ = self.run_sync([], reverts=[self.undone(lb(2)), self.undone(lb(3, target="segment", seq=4, speaker="아빠", person="영희"))])
        s = V.Store(self.dir)
        self.assertEqual([(x["person"], x["label"], x["cluster"], x["sec"]) for x in s.samples], [(None, "화자1", 5, 33.0)])
        self.assertAlmostEqual(float(s.emb[0] @ e), 1.0, places=5)

    def test_cluster_number_taken_by_same_file_gets_new_number(self):
        self.unknown("a.m4a", "화자1", 3); self.unknown("b.m4a", "화자2", 3)
        c = lb(1, target="cluster", cluster=3, members=[{"device": "phone", "file": "a.m4a", "label": "화자1"}, {"device": "phone", "file": "b.m4a", "label": "화자2"}])
        self.run_sync([c])
        self.store = V.Store(self.dir)
        self.store.next_cluster = 4
        self.unknown("a.m4a", "화자2", 3)   # 그 사이 같은 녹음의 다른 화자가 묶음 3을 씀
        self.run_sync([], reverts=[self.undone(c)])
        got = {(x["file"], x["label"]): x["cluster"] for x in V.Store(self.dir).samples}
        self.assertEqual(got[("a.m4a", "화자2")], 3)
        self.assertNotEqual(got[("a.m4a", "화자1")], 3)
        self.assertEqual(got[("b.m4a", "화자2")], 3)

    def test_old_cluster_apply_without_label_id(self):
        a = self.unknown("a.m4a", "화자1", 3); b = self.unknown("b.m4a", "화자2", 3)
        V.confirm_unknown(self.store, 3, "민수")   # 이 기능 전 반영: labelId·was 없음
        self.store.add(vec(), person="민수", source="call", file="call/x.m4a")   # 통화 등록 표본은 그대로
        self.store.save()
        c = lb(1, target="cluster", cluster=3, members=[{"device": "phone", "file": "a.m4a", "label": "화자1"}, {"device": "phone", "file": "b.m4a", "label": "화자2"}])
        _, _ = self.run_sync([], reverts=[self.undone(c)])
        s = V.Store(self.dir)
        self.assertEqual([(x["file"], x["person"], x.get("label")) for x in s.samples],
                         [("a.m4a", None, "화자1"), ("b.m4a", None, "화자2"), ("call/x.m4a", "민수", None)])

    def test_guess_revert_writes_eval_and_ignores_not_undone_from_old_server(self):
        dad = vec()
        for _ in range(2): self.store.add(dad, person="아빠", source="call", file="call/x.m4a")
        g = lb(4, speaker="아빠", person=None, kind="guess_right")
        self.run_sync([g], embed=FakeEmbed(dad, sec=9.0))
        self.store = V.Store(self.dir)
        self.assertEqual(len(self.store.rows("아빠")), 3)
        # 옛 서버: reverts를 몰라 최근 라벨을 다 준다 → undoneAt 없는 것은 건드리지 않는다
        api, _ = self.run_sync([], reverts=[{**g, "appliedAt": "2026-11-19T10:00:00+09:00"}, self.undone(lb(9), revertedAt="2026-11-19T11:00:00+09:00")])
        self.assertEqual(len(V.Store(self.dir).rows("아빠")), 3)
        self.assertFalse(any(c[1].endswith("/reverted") for c in api.writes()))
        self.store = V.Store(self.dir)
        self.run_sync([], reverts=[self.undone(g)])
        self.assertEqual(len(V.Store(self.dir).rows("아빠")), 2)
        rows = [json.loads(x) for x in self.eval.read_text(encoding="utf-8").splitlines()]
        self.assertEqual((rows[-1]["labelId"], rows[-1]["kind"], rows[-1]["undoneKind"]), (4, "undo", "guess_right"))

    def test_revert_dry_run_and_server_without_reverts(self):
        self.unknown("a.m4a", "화자1", 3); self.unknown("b.m4a", "화자2", 3)
        c = lb(1, target="cluster", cluster=3, members=[])
        self.run_sync([c])
        self.store = V.Store(self.dir)
        api, _ = self.run_sync([], dry_run=True, reverts=[self.undone(c)])
        self.assertEqual(api.writes(), [])
        self.assertTrue(all(x["person"] == "민수" for x in V.Store(self.dir).samples))
        # 되돌림 목록을 못 읽어도 반영은 간다
        def api2(method, path, body=None):
            if "reverts" in path: raise OSError("400")
            return [] if method == "GET" else {}
        logs = []
        self.assertEqual(L.sync(api2, log=logs.append, store=V.Store(self.dir), at_exit=False), [])
        self.assertTrue(any("되돌린 화자 라벨 읽기 건너뜀" in x for x in logs))
        self.assertFalse(any("화자 라벨 반영 건너뜀" in x for x in logs))


class ApiHeaderTests(unittest.TestCase):
    def test_api_sets_user_agent_header(self):
        import io, os, urllib.request
        from unittest import mock
        import analyze as A
        seen = {}
        def fake_urlopen(req, timeout=None):
            seen["ua"] = req.get_header("User-agent")
            seen["auth"] = req.get_header("Authorization")
            return io.BytesIO(b'{"status":"ok"}')
        with mock.patch.dict(os.environ, {"SECONDBRAIN_API": "https://api.test", "SECONDBRAIN_API_KEY": "k"}, clear=False), \
             mock.patch.object(urllib.request, "urlopen", side_effect=fake_urlopen):
            res = A.api()("GET", "/health")
        self.assertEqual(res, {"status": "ok"})
        self.assertEqual(seen["ua"], "SecondBrainCollector/1.0")
        self.assertEqual(seen["auth"], "Bearer k")


if __name__ == "__main__":
    unittest.main()
