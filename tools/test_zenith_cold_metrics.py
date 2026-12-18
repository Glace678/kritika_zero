"""【模块职责】复测交付可读性验证器只启动安装目录内的受信代码。
【上游入口与下游输出】unittest 使用受信源码的隔离副本与温和内容变更；不复用真验收输出。
【线程模型与不变量】不执行待核验副本。拒绝测试阻断所有子进程；正例固定运行原 8 项。
【安全修改指南】不修改原 8 项测试，不运行证物中的脚本、路径或命令。
"""
from pathlib import Path
from shutil import copyfile
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from zenith_cold_metrics import LINT_PATH, TRUSTED, UNIT_PATH, rerun_units


class TrustedReadabilityUnits(unittest.TestCase):
    def setUp(self):
        work = TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name).resolve(strict=True)
        (self.root / "tools").mkdir()
        for relative in (LINT_PATH, UNIT_PATH):
            copyfile(TRUSTED / Path(relative).name, self.root / relative)

    def test_identical_sources_allow_fixed_local_unit_run(self):
        self.assertEqual(rerun_units(self.root), 8)

    def test_modified_unit_is_rejected_before_subprocess(self):
        candidate = self.root / UNIT_PATH
        candidate.write_bytes(candidate.read_bytes() + b"\n# Changed candidate fixture.\n")
        with patch("zenith_cold_metrics.subprocess.run", side_effect=AssertionError("started child")):
            with self.assertRaisesRegex(ValueError, "different readability unit source"):
                rerun_units(self.root)

    def test_modified_analyzer_is_rejected_before_subprocess(self):
        candidate = self.root / LINT_PATH
        candidate.write_bytes(candidate.read_bytes() + b"\n# Changed analyzer fixture.\n")
        with patch("zenith_cold_metrics.subprocess.run", side_effect=AssertionError("started child")):
            with self.assertRaisesRegex(ValueError, "different analyzer implementation"):
                rerun_units(self.root)


if __name__ == "__main__":
    unittest.main()
