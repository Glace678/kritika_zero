# 【模块职责】检查只读静态压缩包成员约束与语言索引回装。
# 【上游入口与下游输出】构造内存 tar 和临时 SQLite；结果仅为单元测试断言。
# 【线程模型与不变量】测试只用临时目录；不打开原件和任何存档。
# 【安全修改指南（供人类与轻量 AI 阅读）】不可删除同名、链接、尾随文件或隐藏类别的反例。

from contextlib import closing
import hashlib
from io import BytesIO
from pathlib import Path
import sqlite3
import tarfile
from tempfile import TemporaryDirectory
import unittest

from zenith_sdb_archive import LimitedStream, members
from zenith_sdb_gate import sha
from zenith_sdb_language import audit


def synthetic(items):
    image = BytesIO()
    with tarfile.open(fileobj=image, mode="w") as writer:
        for path, body in items:
            info = tarfile.TarInfo(path)
            if body is None:
                info.type = tarfile.SYMTYPE
                info.linkname = "other"
                writer.addfile(info)
            else:
                info.size = len(body)
                writer.addfile(info, BytesIO(body))
    image.seek(0)
    return LimitedStream(image, 40960)


def create_category(path, flag=0, extra=False, wide=False):
    with closing(sqlite3.connect(path)) as db:
        if wide:
            db.execute("PRAGMA encoding='UTF-16le'")
        db.execute("CREATE TABLE tblCategory(Category varchar(32) PRIMARY KEY)")
        db.execute("INSERT INTO tblCategory VALUES('010101')")
        query = ("CREATE TABLE '010101'(word nvarchar(100) PRIMARY KEY, id nvarchar(100), "
                 "istemplate bit, autoComplete bit, visibleinDictionary bit)")
        db.execute(query)
        db.execute("INSERT INTO '010101' VALUES(?, ?, ?, ?, ?)", ("月🜁", "M", flag, 1, 1))
        if wide:
            values = [("A", "one"), ("Ā", "two")]
            db.executemany("INSERT INTO '010101' VALUES(?, ?, 0, 1, 0)", values)
        if extra:
            db.execute("CREATE TABLE hidden(s INTEGER)")
        db.commit()


class ArchiveContracts(unittest.TestCase):
    def test_known_members(self):
        data = [("x", b"abc"), ("y", b"xyz")]
        expected = {key: (len(value), hashlib.sha256(value).hexdigest()) for key, value in data}
        self.assertEqual(members(synthetic(data), {"x", "y"}), expected)

    def test_no_duplicate_missing_unexpected_or_symlink(self):
        wrong = [[("x", b"abc"), ("x", b"abc")], [("y", b"abc")], [("x", None)],
                 [("../x", b"abc")], [("x", b"")], [("x", b"abc"), ("z", b"x")]]
        for items in wrong:
            with self.assertRaises(ValueError):
                members(synthetic(items), {"x"})

    def test_expansion_limit(self):
        bounded = LimitedStream(BytesIO(b"abcdef"), 4)
        self.assertEqual(bounded.read(3), b"abc")
        with self.assertRaises(ValueError):
            bounded.read(2)

    def test_roundtrip_and_index_drift(self):
        with TemporaryDirectory() as folder:
            path = Path(folder) / "ItemName_zh-hans"
            create_category(path)
            state = audit(path, sha(path))
            self.assertEqual((state["tables"], state["rows"], state["roundtrip_rows"]), (2, 2, 2))
            with self.assertRaises(ValueError):
                audit(path, "0" * 64)

    def test_utf16_storage_order_is_not_utf8_order(self):
        self.assertLess("A".encode(), "Ā".encode())
        self.assertGreater("A".encode("utf-16le"), "Ā".encode("utf-16le"))
        with TemporaryDirectory() as folder:
            path = Path(folder) / "ItemName_zh-hans"
            create_category(path, wide=True)
            state = audit(path, sha(path))
            self.assertEqual(state["encoding"], "UTF-16le")
            self.assertEqual(state["roundtrip_rows"], 4)

    def test_reject_invalid_flags_and_undeclared_categories(self):
        for flag, extra in ((2, False), (0, True)):
            with TemporaryDirectory() as folder:
                path = Path(folder) / "ItemName_zh-hant"
                create_category(path, flag, extra)
                with self.assertRaises(ValueError):
                    audit(path, sha(path))


if __name__ == "__main__":
    unittest.main()
