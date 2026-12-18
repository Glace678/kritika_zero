"""【模块职责】验证三阶声学冷验的缺证与截断防护。
【上游入口与下游输出】仅使用可再生的解析方向和所列矩阵。
【线程模型与不变量】没有游戏音轨、没有宿主调用。
【安全修改指南（供人类与轻量 AI 阅读）】保持极点、对角和余弦负控。
"""
from pathlib import Path
import unittest

import numpy as np

from zenith_cold_audio_basis import controls, gram, grid, harmonics, verify


class ColdAudioBasisTest(unittest.TestCase):
    def test_missing_witness(self):
        with self.assertRaisesRegex(ValueError, "incomplete"):
            verify(Path("."), {})

    def test_octants_and_axes(self):
        points = grid(np)
        basis = harmonics(np, points)
        self.assertEqual(basis.shape, (4102, 16))
        self.assertLess(max(gram(np, basis)), 1e-4)
        self.assertAlmostEqual(basis[-1, 0], 1 / np.sqrt(4 * np.pi))

    def test_reject_fake_direction(self):
        points = grid(np)
        fake = np.zeros((4102, 25))
        side = points[:, 1]
        fake[:, 16] = np.cos((1 - side) * np.pi / 4)
        fake[:, 20] = np.cos((1 + side) * np.pi / 4)
        with self.assertRaisesRegex(ValueError, "cosine control"):
            controls(np, harmonics(np, points), fake, points)
