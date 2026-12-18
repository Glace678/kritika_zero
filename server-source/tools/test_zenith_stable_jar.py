"""【模块职责】验证实际 JAR 发布函数在显式固定时基时可复现，传统构建模式不变。
【上游入口与下游输出】直接运行此文件；检查 ZIP 字节、目录、主类、非英文资源和原子替换。
【线程模型与不变量】只在本测试的新目录中改变资源时间及创建顺序，不修改任一游戏或源码原件。
【安全修改指南（供人类与轻量 AI 阅读）】同一已编译载荷不等于不同编译器也产出同样字节；必须另跑真实冷编。
"""
import importlib.util
from pathlib import Path
import os
import tempfile
import unittest
import zipfile

SPEC = importlib.util.spec_from_file_location("jfzr_build", Path(__file__).resolve().parents[1] / "build.py")
BUILD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(BUILD)


def inputs(folder, reverse, mtime):
    names = ["b-config", "a-config", "子目录/文本.txt"]
    if reverse:
        names.reverse()
    classes = folder / "classes"
    resources = folder / "resources"
    (classes / "a").mkdir(parents=True)
    (resources / "空夹").mkdir(parents=True)
    (classes / "a/Foo.class").write_bytes(b"fixture, not valid bytecode")
    for name in names:
        file = resources / name
        file.parent.mkdir(exist_ok=True)
        file.write_bytes(("value for " + name).encode("utf-8"))
        os.utime(file, (mtime, mtime))
    return classes, resources


class StableJar(unittest.TestCase):
    def test_portable_epoch(self):
        self.assertIsNone(BUILD.release_stamp(None))
        self.assertEqual(BUILD.release_stamp("0"), (1980, 1, 1, 0, 0, 0))
        self.assertEqual(BUILD.release_stamp("315532801"), BUILD.release_stamp("315532800"))
        self.assertEqual(BUILD.release_stamp("4354819199"), (2107, 12, 31, 23, 59, 58))
        for text in ("", "-1", "123.0", "１２", " 315532800", "4354819200"):
            with self.subTest(text=text), self.assertRaises(ValueError):
                BUILD.release_stamp(text)

    def test_equal_bytes_and_source_change(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            stamp = BUILD.release_stamp("1010123457")
            paths = []
            for reverse, label, mtime in [(False, "one", 1234567890), (True, "two", 1700000300)]:
                folder = root / label
                classes, resources = inputs(folder, reverse, mtime)
                target = folder / "output.jar"
                BUILD.publish_jar(classes, resources, target, None, stamp)
                paths.append(target)
            self.assertEqual(paths[0].read_bytes(), paths[1].read_bytes())
            with zipfile.ZipFile(paths[0]) as archive:
                self.assertIsNone(archive.testzip())
                self.assertEqual(archive.read("子目录/文本.txt"), "value for 子目录/文本.txt".encode("utf-8"))
                self.assertIn("空夹/", archive.namelist())
                self.assertIn(b"Main-Class: org.jfzr.ServerEntry\r\n", archive.read("META-INF/MANIFEST.MF"))
                self.assertTrue(all(info.date_time == stamp for info in archive.infolist()))
            (resources / "a-config").write_bytes(b"changed")
            BUILD.publish_jar(classes, resources, paths[1], None, stamp)
            self.assertNotEqual(paths[0].read_bytes(), paths[1].read_bytes())

    def test_refused_publication_leaves_last_jar(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            classes, resources = inputs(folder, False, 1700000300)
            target = folder / "output.jar"
            stamp = BUILD.release_stamp("0")
            BUILD.publish_jar(classes, resources, target, None, stamp)
            expected = target.read_bytes()
            (resources / "a").write_bytes(b"regular file collides with class directory")
            with self.assertRaises(OSError):
                BUILD.publish_jar(classes, resources, target, None, stamp)
            self.assertEqual(target.read_bytes(), expected)


if __name__ == "__main__":
    unittest.main()
