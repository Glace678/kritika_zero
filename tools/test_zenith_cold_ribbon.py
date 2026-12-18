"""【模块职责】用可计算的边界对照保护 EO-04 只读复算。
【上游入口与下游输出】从 unittest 验证单窗不可能、动作端点、定向丝带和数值证物尺寸。
【线程模型与不变量】不编译或加载动态库，只读求值；文件反例仅在私有临时目录。
【安全修改指南】保留端点正导数、非 Bishop 旋转与截断证物的显式拒绝。
"""
import math
from pathlib import Path
import tempfile
import unittest

import zenith_cold_ribbon as ribbon


class RibbonProof(unittest.TestCase):
    def test_requested_window_can_be_impossible(self):
        self.assertEqual(ribbon.duration((1., -100., .1)), .08)
        self.assertEqual(ribbon.duration((1., -50., .1)), .1)

    def test_endpoint_and_rising_pose_rejected(self):
        coeff = ribbon.coefficients(1., 0., .1, 0.)
        errors = {"terminal": 0., "power_basis": 0.}
        self.assertEqual(ribbon.compare_pose((0., 0., 0., .1), 1., .1, coeff, .1, errors), 0.)
        for row, when in (((0., 0., 1.e-8, .1), .1), ((1.01, 0., 0., .1), .01),
                          ((.5, 1.e-17, 0., .1), .05), ((math.nan, 0., 0., .1), .01)):
            with self.assertRaises(ValueError):
                ribbon.compare_pose(row, 1., .1, coeff, when, errors)

    def test_bishop_rotation_of_axis(self):
        tangent, up, turn = (1., 0., 0.), (0., 0., 1.), (0., 0., 1.)
        expected = (-1., 0., 0.)
        self.assertEqual(ribbon.transport(tangent, up, turn), expected)
        self.assertGreater(ribbon.vector_error(up, expected), .99)

    def test_empty_numerical_witness_rejected(self):
        with tempfile.TemporaryDirectory() as base:
            path = Path(base) / "run.bin"
            path.touch()
            with self.assertRaisesRegex(ValueError, "truncated"):
                ribbon.recompute(path, (), bytes(32), 0)


if __name__ == "__main__":
    unittest.main()
