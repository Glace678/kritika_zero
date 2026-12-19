"""【模块职责】检验正交矩阵与行列式的独立负对照。
【上游入口与下游输出】unittest 检查单位矩阵、反射及中途失效。
【线程模型与不变量】固定合成输入与临时文件，不运行待核实程序。
【安全修改指南】不得用末帧替代完整轨迹检查。
"""
from pathlib import Path
import tempfile
import unittest

import zenith_cold_rotation as rotation
from zenith_cold_orthogonality import errors, trajectory


class OrthogonalityProof(unittest.TestCase):
    def test_reflection_is_not_rotation(self):
        self.assertEqual(errors(((1, 0, 0), (0, 1, 0), (0, 0, 1))), (0., 0.))
        with self.assertRaisesRegex(ValueError, "SO"):
            errors(((1, 0, 0), (0, 1, 0), (0, 0, -1)))

    def test_intermediate_failure(self):
        with tempfile.TemporaryDirectory() as base:
            path = Path(base) / "trace"
            good = rotation.ROW.pack(1, 0, 0, 0, 0, 0, 0)
            bad = rotation.ROW.pack(1, .1, 0, 0, 0, 0, 0)
            path.write_bytes(bytes(rotation.HEADER.size) + good + bad + good)
            with self.assertRaisesRegex(ValueError, "SO"):
                trajectory(path, 3)
