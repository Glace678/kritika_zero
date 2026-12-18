# 【模块职责】使用临时空库验证试验报告的种子口径及非空、边车、软链接拒绝规则。
# 【上游入口与下游输出】只读身份模块接受合成种子，输出文件哈希和可观察的行数。
# 【线程模型与不变量】每例使用全新的临时库；不接触原始资源和存档。
# 【安全修改指南（供人类与轻量 AI 阅读）】匿名本身不代表完整；空导入表和库中没有导入表要区分。
from contextlib import closing
import hashlib
from pathlib import Path
import sqlite3
import tempfile
import unittest

import zenith_stages_seed as catalog


class SeedEvidenceTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name).resolve()
        self.path = self.root / "static-only.db"
        with closing(sqlite3.connect(self.path)) as db:
            for name in catalog.EMPTY_TABLES:
                db.execute("CREATE TABLE " + name + "(id INTEGER)")
            db.commit()

    def execute(self, sql):
        with closing(sqlite3.connect(self.path)) as db:
            db.execute(sql)
            db.commit()

    def test_no_source_coverage_claim_from_empty_player_tables(self):
        observed = catalog.inspect_seed(self.path)
        self.assertEqual(observed["sha256"], hashlib.sha256(self.path.read_bytes()).hexdigest())
        self.assertEqual(observed["size_bytes"], self.path.stat().st_size)
        self.assertIsNone(observed["recorded_import_rows"])
        self.assertFalse(observed["matches_historical_seed"])
        self.assertEqual(observed["retail_completeness"], "not_evaluated")

    def test_empty_and_nonempty_import_stamps_not_equivalent(self):
        self.execute("CREATE TABLE sdb_source_import_state (source_file TEXT)")
        self.assertEqual(catalog.inspect_seed(self.path)["recorded_import_rows"], 0)
        self.execute("INSERT INTO sdb_source_import_state VALUES ('one.xml')")
        observed = catalog.inspect_seed(self.path)
        self.assertEqual(observed["recorded_import_rows"], 1)
        self.assertEqual(observed["retail_completeness"], "not_evaluated")

    def test_nonempty_rejected(self):
        self.execute("INSERT INTO game_character VALUES (1)")
        with self.assertRaisesRegex(ValueError, "nonempty"):
            catalog.inspect_seed(self.path)

    def test_detached_seed_required(self):
        for suffix in ("-wal", "-shm", "-journal"):
            other = Path(str(self.path) + suffix)
            other.touch()
            with self.assertRaisesRegex(ValueError, "detached"):
                catalog.inspect_seed(self.path)
            other.unlink()

    def test_noncanonical_seed_rejected(self):
        actual = self.root / "copy.db"
        self.path.rename(actual)
        self.path.symlink_to(actual)
        with self.assertRaisesRegex(ValueError, "canonical"):
            catalog.inspect_seed(self.path)


if __name__ == "__main__":
    unittest.main()
