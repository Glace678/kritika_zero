# 【模块职责】区分本地化字段、资源路径、二进制键前缀和正文词条，任何一种均不可替代实际界面检查。
# 【上游入口与下游输出】在独立临时目录生成小型 XML 和只读 SQLite 输入，不需要现成资源和玩家档。
# 【线程模型与不变量】不使用并发或全局数据库；重复词条只增频次，空别名和假字长不放行。
# 【安全修改指南（供人类与轻量 AI 阅读）】同步运行本组负控和标准资源复核；拒绝用仅计数一致的词表替代校验。

from collections import Counter
from contextlib import closing
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest

import zenith_locale_crosscheck as check


ALIAS = "\uac00\ub098"
SAMPLE = {ALIAS: "示例文本"}


def encode(key):
    raw = key.encode("utf-16-le")
    return (len(raw) // 2 + 1).to_bytes(4, "little") + raw + b"\0\0"


def create_database(path, rows):
    with closing(sqlite3.connect(path)) as db:
        db.execute("CREATE TABLE Proof(Hash INTEGER,SerializedBinary BLOB)")
        db.executemany("INSERT INTO Proof VALUES(?,?)", enumerate(rows))
        db.commit()


class CrossCheck(unittest.TestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)

    def project(self, key, aliases):
        doc = self.root / "Scope_CN.xml"
        first = '<Data><title type="locale" value="' + key + '"/>'
        other = '<path type="resource" value="' + ALIAS + '"/></Data>'
        doc.write_text(first + other, encoding="utf-8")
        refs = Counter()
        receiver = check.xml.Receiver(SAMPLE, refs)
        check.xml.parse(doc.read_bytes(), receiver)
        row = receiver.summary()
        row["counts"] = Counter(row["counts"])
        row["translations"] = Counter(row["translations"])
        stats = {
            "bySource": {"cnFile": row, "all": row},
            "files": 1, "strictFiles": 1, "failures": {},
            "unresolvedInBase": 0, "unresolvedDigest": check.sdb.digest(set(refs) - SAMPLE.keys()),
        }
        return check.projection_receipt(stats, set(refs), [doc], SAMPLE, aliases)

    def test_partial_catalog_rejected(self):
        doc = self.root / "Scope_CN.xml"
        doc.write_text("<Data/>", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "changed XML catalog"):
            check.xml_projection(self.root, [doc], SAMPLE, {}, set(), check.OVERLAY_SHA)

    def test_resources_are_not_references(self):
        result, keys = self.project(ALIAS, {ALIAS})
        self.assertEqual(keys, {ALIAS})
        self.assertEqual(result["cnFiles"], 1)
        counts = result["summary"]["counts"]
        self.assertEqual(counts["resourceHangul"], 1)
        self.assertEqual(counts["direct"], 1)
        self.assertEqual(counts["fields"], 1)

    def test_unreferenced_alias(self):
        with self.assertRaisesRegex(ValueError, "not present in XML"):
            self.project("Widget.Caption", {ALIAS})

    def test_unmapped_initial_consonant(self):
        with self.assertRaisesRegex(ValueError, "not mapped"):
            self.project("\u1101", set())

    def test_non_locale_unmapped_kept(self):
        result, keys = self.project("Widget.Caption", set())
        self.assertEqual(result["unmappedDistinct"], 1)
        self.assertEqual(keys, {"Widget.Caption"})

    def test_reject_non_reviewed_projection(self):
        example = self.root / "FontConfig_zh-Hans.txt"
        example.write_bytes(b"\xef\xbb\xbfabc")
        with self.assertRaisesRegex(ValueError, "reviewed"):
            check.check_candidate(example)

    def test_empty_corpus(self):
        scan = check.Compare(SAMPLE, {}, {ALIAS}, {ALIAS})
        with self.assertRaisesRegex(ValueError, "population"):
            check.binary_projection([], scan)

    def test_repeated_prefix_versus_body(self):
        database = self.root / "Proof.db"
        token = encode(ALIAS)
        create_database(database, [token, b"*" + token + token, token[:-1], b"*" + token[:-2] + b"!!"])
        before = check.verify.sha256(database)
        scan = check.Compare(SAMPLE, {}, {ALIAS}, {ALIAS})
        stats = check.sdb.scan_file(database, scan)["Proof"]
        self.assertEqual(before, check.verify.sha256(database))
        self.assertEqual(stats["rows"], 4)
        self.assertEqual(stats["bodyAddedAlias"], 2)
        self.assertEqual(stats["prefixAddedAlias"], 1)
        self.assertEqual(stats["rowsWithBodyZh"], 1)
        self.assertEqual(scan.matched, {ALIAS})
        self.assertEqual(list(self.root.iterdir()), [database])

    def test_table_names_cannot_overlap(self):
        database = self.root / "Proof.db"
        create_database(database, [encode(ALIAS)])
        scan = check.Compare(SAMPLE, {}, {ALIAS}, {ALIAS})
        with self.assertRaisesRegex(ValueError, "Overlapping"):
            check.binary_projection([database, database], scan)

    def test_bad_term_lengths_do_not_match(self):
        raw = encode(ALIAS)
        scanner = check.Compare(SAMPLE, {}, {ALIAS}, {ALIAS})
        for wrong in [0, 1, 2, 4, 255]:
            with self.subTest(wrong=wrong):
                malformed = bytes([wrong]) + raw[1:]
                self.assertEqual(list(check.sdb.tokens(malformed, scanner.lexicon)), [])


if __name__ == "__main__":
    unittest.main()
