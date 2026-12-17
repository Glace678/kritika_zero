"""【模块职责】维护手册、目录引用、中文四段式与测试记录的边界回归。
【上游入口与下游输出】test_zenith_guide.py 对照当前文档与小型隔离样例，要求缺项或陈旧链接拒绝。
【线程模型与不变量】只读项目文件，写入限当次临时目录。不创建正式验收数据。
【安全修改指南（供人类与轻量 AI 阅读）】在 tools 下运行 python3 -B -m unittest test_zenith_guide。
"""
import json
from pathlib import Path
import tempfile
import unittest

from zenith_cold_guide import DOMAINS, GUIDE, client_entry, header, java_entry, navigation
from zenith_cold_metrics import tests, unit_text
from zenith_interlock_inputs import HEADER


class IntroTests(unittest.TestCase):
    def setUp(self):
        self.lines = ["# 【" + key + "】明确入口与输出序号：" + str(i) for i, key in enumerate(HEADER)]

    def test_valid_intro(self):
        header([""] * 21 + self.lines, HEADER)

    def test_missing_or_late(self):
        for lines in (self.lines[:-1], self.lines[::-1], [""] * 22 + self.lines, self.lines * 2):
            with self.assertRaises(ValueError):
                header(lines, HEADER)

    def test_tag_only(self):
        for text in ["", "enough letters but no content", "测试"]:
            with self.assertRaises(ValueError):
                header(["# 【模块职责】" + text] + self.lines[1:], HEADER)

    def test_repeated_note(self):
        with self.assertRaises(ValueError):
            header([line[:-1] for line in self.lines], HEADER)


class ManualTests(unittest.TestCase):
    def setUp(self):
        path = Path(__file__).resolve().parents[1] / GUIDE
        self.content = path.read_text(encoding="utf-8")

    def test_all_areas(self):
        domains, panels = navigation(self.content)
        self.assertEqual((len(domains), len(panels)), (12, 10))

    def test_incomplete_or_repeated_rows(self):
        for key in DOMAINS:
            with self.assertRaises(ValueError):
                navigation(self.content.replace("`" + key + "`", "`other`"))
        with self.assertRaises(ValueError):
            navigation(self.content + self.content)

    def test_unusable_client_procedure(self):
        for marker in ("| 光学：", "### 操作如何到达玩家", "### 排障速查表"):
            with self.assertRaises(ValueError):
                navigation(self.content.replace(marker, ""))


class ProofTests(unittest.TestCase):
    def setUp(self):
        context = tempfile.TemporaryDirectory()
        self.addCleanup(context.cleanup)
        self.root = Path(context.name).resolve()
        self.path = self.root / "Stage.java"
        self.path.write_text("final class Stage { void begin() {} }", encoding="utf-8")
        self.lookup = {"Stage.java": [self.path]}

    def test_ambiguous_entry(self):
        java_entry(self.root, self.lookup, "Stage.begin")
        for name in ("other/Stage", "Stage.absent"):
            with self.assertRaises(ValueError):
                java_entry(self.root, self.lookup, name)
        with self.assertRaises(ValueError):
            client_entry(self.root, {"Stage.java": [self.path, self.path]}, "Stage.java")

    def test_outside(self):
        for name in ("../Stage.java", "other/../Stage.java"):
            with self.assertRaises(ValueError):
                client_entry(self.root, self.lookup, name)

    def test_raw_and_encoded_units(self):
        log = "........\n" + "-" * 70 + "\nRan 8 tests in 0.543s\n\nOK\n"
        for text in (log, json.dumps(log) + "\n"):
            self.path.write_text(text, encoding="utf-8")
            self.assertEqual(tests(unit_text(self.path)), 8)
        for other in (json.dumps(json.dumps(log)), json.dumps(log.replace("OK", "FAILED"))):
            self.path.write_text(other, encoding="utf-8")
            with self.assertRaises(ValueError):
                tests(unit_text(self.path))


if __name__ == "__main__":
    unittest.main()
