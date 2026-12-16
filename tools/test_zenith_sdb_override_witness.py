# 【模块职责】用真实临时 SQLite 和声明文件测试替换表精确匹配、缺项、歧义和坏记录拒绝。
# 【上游入口与下游输出】独立执行，直接调用静态见证工具；不加载游戏运行环境。
# 【线程模型与不变量】每例单独建库，检查工具不能改动静态表。
# 【安全修改指南（供人类与轻量 AI 阅读）】保留同键异字、截断尾和注释排除测试。
from contextlib import closing
from pathlib import Path
from struct import pack
from tempfile import TemporaryDirectory
from unittest import TestCase, main
import sqlite3

from zenith_sdb_override_witness import NAMES, decode, run, sdbm, sha


def word(value):
    encoded = value.encode("utf-16le") + bytes(2)
    return pack("<I", len(encoded) // 2) + encoded


def body(pairs):
    data = word("Turn") + pack("<I", len(pairs))
    for key, target in pairs:
        data += word(key) + word(target)
    return data.ljust(1024, b"\x00")


def marker(owner):
    return '<item type="resource" value="/Database/Action/Unit.xml|' + owner + '" />'


class ActionOverrideWitness(TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.data = self.root / "Sdb"
        self.xml = self.root / "xml"
        self.data.mkdir()
        self.xml.mkdir()
        tags = "".join(f'<{name}FilePath value="/Database/ActionList.xml"/>' for name in NAMES)
        declaration = f"<root><DatabaseList>{tags}</DatabaseList></root>"
        (self.xml / "DBList.xml").write_text(declaration, encoding="utf-8")
        self.declare(marker("Blue") + "<!--" + marker("Comment") + "-->")
        for table in NAMES:
            owner = ", ClassId TEXT" if table != "OverrideCommandList" else ""
            self.write(table, f"CREATE TABLE {table}(Hash INTEGER PRIMARY KEY, SerializedBinary BLOB{owner})")
        blob = body([("Run", "Walk"), ("Dash", "Walk")])
        self.write(NAMES[2], "INSERT INTO OverrideCommandList VALUES(?, ?)", sdbm("BlueTurn"), blob)
        self.entry("Blue", "Run")
        self.entry("Blue", "Dash")

    def declare(self, nodes):
        contents = "<root><ActionList>" + nodes + "</ActionList></root>"
        (self.xml / "ActionList.xml").write_text(contents, encoding="utf-16")

    def write(self, table, sql, *args):
        with closing(sqlite3.connect(self.data / (table + ".db"))) as db:
            db.execute(sql, args)
            db.commit()

    def entry(self, owner, name):
        for table in NAMES[:2]:
            blob = word(name).ljust(1024, b"\x00")
            self.write(table, f"INSERT INTO {table} VALUES(?, ?, ?)", sdbm(owner + name), blob, owner)

    def test_no_comment_or_silent_target_resolution(self):
        actual = run(self.root, self.xml)
        self.assertFalse(actual["formal_acceptance"])
        self.assertEqual(actual["alias_count"], 1)
        row, = actual["records"]
        self.assertEqual(row["originals"]["both"], 2)
        self.assertEqual(row["destinations"], 1)
        self.assertEqual(row["replacements"]["both"], 0)
        self.assertFalse(row["alias_xml_present"])
        for path in self.data.iterdir():
            self.assertEqual(sha(path), actual["source_sha256"][path.name])

    def test_alternative_source_sets_and_shared_target(self):
        self.declare(marker("Blue") + marker("Red"))
        self.entry("Blue", "Walk")
        self.entry("Red", "Run")
        self.entry("Red", "Dash")
        row, = run(self.root, self.xml)["records"]
        self.assertEqual(row["alias_matches"], 1)
        self.assertEqual(row["complete_source_sets"], 2)
        self.assertEqual(row["replacements"]["both"], 1)

    def test_no_alias_recovery_from_substrings(self):
        self.declare(marker("B"))
        row, = run(self.root, self.xml)["records"]
        self.assertEqual(row["alias_matches"], 0)
        self.assertNotIn("originals", row)

    def test_invalid_binding_identity(self):
        self.write(NAMES[0], "UPDATE ActionList SET ClassId='Green'")
        with self.assertRaisesRegex(ValueError, "owner or name"):
            run(self.root, self.xml)

    def test_command_redecode(self):
        data = word("Run").ljust(1023, b"\x00") + b"X"
        self.write(NAMES[1], "UPDATE ActionCommandList SET SerializedBinary=? WHERE Hash=?", data, sdbm("BlueRun"))
        with self.assertRaisesRegex(ValueError, "round trip"):
            run(self.root, self.xml)

    def test_canonical_record(self):
        self.assertEqual(decode(body([("a", "界")]))[1], {"a": "界"})
        good = body([("a", "b")])
        bad = [body([]), body([("", "b")]), body([("a", "")]), body([("a", "b"), ("a", "c")]),
               good[:100], good[:-1] + b"X", good * 2, pack("<I", 0xffffffff) + good[4:]]
        for blob in bad:
            with self.subTest(blob_size=len(blob)), self.assertRaises(ValueError):
                decode(blob)

    def test_ambiguous_or_untrusted_resource(self):
        duplicate = marker("Blue") + marker("Blue")
        for invalid in [duplicate, marker("Blue").replace("Unit", "../../Other")]:
            self.declare(invalid)
            with self.assertRaises(ValueError):
                run(self.root, self.xml)


if __name__ == "__main__":
    main()
