"""【模块职责】以独立小网格验证 EO-05 复算负控及数组边界。
【上游入口与下游输出】unittest 处理原创面片和手写矩阵，不启动 Blender 或任何证物。
【线程模型与不变量】几何读入为隔离纯内存，压缩证物只读且限制实际可展开尺寸。
【安全修改指南】保留退化、钝角、非空 Taubin 轨迹和未登记归档成员拒绝。
"""
from pathlib import Path
import tempfile
import unittest

import numpy as np

from zenith_cold_cotangent import geometry, load_npz, steps


class CotangentTest(unittest.TestCase):
    def test_obtuse_floor_and_bad_index(self):
        points = np.asarray([[0., 0., 0.], [4., 0., 0.], [.2, .1, 0.]])
        matrix, mass, edges = geometry(points, np.asarray([[0, 1, 2]]))
        self.assertEqual(matrix[0, 1], 1.e-4)
        self.assertEqual(len(edges), 3)
        np.testing.assert_allclose(mass, np.full(3, .4 / 6), rtol=0, atol=1.e-15)
        with self.assertRaisesRegex(ValueError, "degenerate"):
            geometry(points, np.asarray([[0, 1, 1]]))
        with self.assertRaisesRegex(ValueError, "indices"):
            geometry(points, np.asarray([[0, 1, 3]]))

    def test_nonzero_high_frequency_and_preserved_low_mode(self):
        matrix = np.diag([.075, 1., 0.])
        trajectory = steps(np.asarray([[1.], [1.], [1.]]), matrix, .5, .075)
        self.assertEqual(trajectory.shape, (21, 3, 1))
        np.testing.assert_allclose(trajectory[:, (0, 2), :], 1., rtol=0, atol=1.e-14)
        self.assertLess(float(trajectory[-1, 1, 0]), .01)

    def test_unexpected_or_excess_member(self):
        with tempfile.TemporaryDirectory() as path:
            file = Path(path) / "arrays.npz"
            np.savez_compressed(file, a=np.ones(3))
            self.assertEqual(len(load_npz(file, ("a",), 2)["a"]), 3)
            with self.assertRaisesRegex(ValueError, "unexpected"):
                load_npz(file, ("other",), 2)
            np.savez_compressed(file, a=np.zeros(512))
            with self.assertRaisesRegex(ValueError, "oversized"):
                load_npz(file, ("a",), 2)


if __name__ == "__main__":
    unittest.main()
