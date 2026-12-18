"""【模块职责】用无资产夹具测试 EO-10 冷验量的拒绝边界。
【上游入口与下游输出】unittest 执行生成向量，输出通过或明确断言。
【线程模型与不变量】单线程，无真实见证，无 GLSL 或硬件声明。
【安全修改指南（供人类与轻量 AI 阅读）】保留不完整证物、排序错误和非有限值拒绝。
"""
from pathlib import Path
import unittest

import numpy as np

from zenith_cold_oklab import err, sliced, verify


class ColdOklabTest(unittest.TestCase):
    def test_empty_witness(self):
        with self.assertRaisesRegex(ValueError, "incomplete"):
            verify(Path("."), {})

    def test_nonfinite(self):
        with self.assertRaisesRegex(ValueError, "nonfinite"):
            err(np, [np.inf], [0])

    def test_sorting_control(self):
        row = {
            "axis": [1.0, 0.0, 0.0],
            "start": [{"index": 0}, {"index": 1}, {"index": 2}],
            "end": [{"index": 0}, {"index": 1}, {"index": 2}],
        }
        with self.assertRaisesRegex(ValueError, "wrong destination order"):
            sliced(np, np.eye(3)[[1, 2, 0]], np.eye(3), row)
