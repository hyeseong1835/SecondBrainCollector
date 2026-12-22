import tempfile
import unittest
from pathlib import Path

import backfill_blobs as bb


class BackfillBlobsTests(unittest.TestCase):
    def test_resolve_upload_target_prefers_analyzed_device_key(self):
        analyzed = {
            "20261115-100000.m4a": ("laptop", "2026-11-15/20261115-100000.m4a"),
        }
        self.assertEqual(
            bb.resolve_upload_target("discord-output", "2026-11-15/20261115-100000.m4a", analyzed),
            ("laptop", "2026-11-15/20261115-100000.m4a"),
        )
        self.assertEqual(
            bb.resolve_upload_target("call", "2026-12-01/통화_261201_100000.m4a", {}),
            ("phone", "call/2026-12-01/통화_261201_100000.m4a"),
        )

    def test_scan_skips_tombstone_server_and_trash(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            p_dir = root / "phone" / "2026-12-01"
            p_dir.mkdir(parents=True)
            (p_dir / "keep.m4a").write_bytes(b"1234")
            (p_dir / "gone.m4a").write_bytes(b"1234")
            (p_dir / "already.m4a").write_bytes(b"1234")
            (p_dir / "unana.m4a").write_bytes(b"1234")
            trash_dir = root / "phone" / "_trash"
            trash_dir.mkdir(parents=True)
            (trash_dir / "ignored.m4a").write_bytes(b"1234")

            (root / "phone" / "deleted.tsv").write_text(
                "name\tfile\tdeleted_at\treason\ngone.m4a\t2026-12-01/gone.m4a\t2026-12-02\t직접\n",
                encoding="utf-8",
            )

            analyzed = {
                "keep.m4a": ("phone", "2026-12-01/keep.m4a"),
                "already.m4a": ("phone", "2026-12-01/already.m4a"),
            }
            cands, stats = bb.scan_candidates(
                root=root,
                sources=["phone"],
                server_bases={"phone|already.m4a"},
                server_pairs=set(),
                analyzed_map=analyzed,
                state={},
                only_analyzed=True,
            )
            self.assertEqual([c["file"] for c in cands], ["2026-12-01/keep.m4a"])
            self.assertEqual(stats["phone"]["skipped_tombstone"], 1)
            self.assertEqual(stats["phone"]["skipped_server"], 1)
            self.assertEqual(stats["phone"]["skipped_unanalyzed"], 1)

            cands_all, _ = bb.scan_candidates(
                root=root,
                sources=["phone"],
                server_bases={"phone|already.m4a"},
                server_pairs=set(),
                analyzed_map=analyzed,
                state={},
                only_analyzed=False,
            )
            self.assertEqual(
                sorted(c["file"] for c in cands_all),
                ["2026-12-01/keep.m4a", "2026-12-01/unana.m4a"],
            )


if __name__ == "__main__":
    unittest.main()
