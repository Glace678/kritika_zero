"""【模块职责】检验 EO-06 冷验会拒绝截断、错源及假角误差。
【上游入口与下游输出】仅用生成向量及 tempfile，不读取私有证物。
【线程模型与不变量】单进程同样本代码保持稳定，不运行 GLSL。
【安全修改指南（供人类与轻量 AI 阅读）】夹具用点不代表软件或真机着色器。
"""
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import numpy as np

from zenith_cold_oct16 import PINNED, SHA, angles, check_sources, codes, reference, verify


class Oct16ColdTest(unittest.TestCase):
    def test_domain_and_octants(self):
        points = reference(np, 34855)
        self.assertEqual(points.shape, (100102, 3))
        self.assertEqual((points[:100000, 2] < 0).sum(), 50000)
        signs = set(map(tuple, np.sign(points[:100000]).astype(int)))
        self.assertEqual(len(signs), 8)
        pairs = codes(np, points)
        self.assertEqual(tuple(pairs[100005]), (32767, 32767))

    def test_angles_and_bad_readback(self):
        axes = np.eye(3)
        self.assertEqual(angles(np, axes, axes).max(), 0)
        self.assertEqual(angles(np, axes, -axes).min(), 180)
        with self.assertRaisesRegex(ValueError, "non-unit"):
            angles(np, axes, axes * 2)
        with self.assertRaisesRegex(ValueError, "nonfinite"):
            angles(np, axes, axes * np.nan)

    def test_missing_and_truncated_witness(self):
        with self.assertRaisesRegex(ValueError, "incomplete"):
            verify(Path("."), {})
        with TemporaryDirectory() as directory:
            truncated = Path(directory) / "cut.npz"
            truncated.write_bytes(b"PK")
            with self.assertRaisesRegex(ValueError, "wrong Oct16 evidence"):
                verify(Path(directory), dict.fromkeys(PINNED, truncated))

    def test_wrong_frozen_source(self):
        with TemporaryDirectory() as directory:
            freeze = Path(directory) / "commit.txt"
            freeze.write_text("changed", encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "wrong captured"):
                check_sources(Path(directory), {"client-sha.txt": freeze})
            freeze.write_text(SHA, encoding="utf-8")
            with patch("zenith_cold_oct16.digest", return_value="changed"):
                with self.assertRaisesRegex(ValueError, "source changed"):
                    check_sources(Path(directory), {"client-sha.txt": freeze})
