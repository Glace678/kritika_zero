"""【模块职责】检验 EO-13 半边、方向和有向体积的独立实现不接受缺口。
【上游入口与下游输出】unittest 使用原创四面体、删面和反向，不运行任何二进制证物。
【线程模型与不变量】拓扑使用严格索引，有向体积使用二进有理数，不按容差合点。
【安全修改指南】不得放宽边计数或从原生自报体积构造独立期望。
"""
from fractions import Fraction
import unittest

from zenith_cold_slice import edges, serial, volume


class SliceProof(unittest.TestCase):
    def setUp(self):
        self.positions = [[0., 0., 0.], [1., 0., 0.], [0., 1., 0.], [0., 0., 1.]]
        self.faces = [[0, 2, 1], [0, 1, 3], [0, 3, 2], [1, 2, 3]]

    def test_exact_oriented_tetrahedra(self):
        self.assertEqual(edges(self.faces), 12)
        self.assertEqual(volume(self.positions, self.faces), Fraction(1, 6))
        backwards = [f[::-1] for f in self.faces]
        self.assertEqual(edges(backwards), 12)
        self.assertEqual(volume(self.positions, backwards), Fraction(-1, 6))

    def test_missing_and_reversed_single_face(self):
        for broken in (self.faces[:-1], self.faces[:-1] + [self.faces[-1][::-1]]):
            with self.assertRaisesRegex(ValueError, "halfedge"):
                edges(broken)

    def test_serial_forks(self):
        challenge = "01" * 32
        signatures = {serial(challenge, i, j) for i in range(3) for j in range(40)}
        self.assertEqual(len(signatures), 120)


if __name__ == "__main__":
    unittest.main()
