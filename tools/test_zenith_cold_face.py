"""【模块职责】验证 EO-07 暴力复算、错误模型、截断和篡改距离的拒绝。
【上游入口与下游输出】unittest 读合成微型证物，不需要商业脸部资源或运行采集器。
【线程模型与不变量】短小私有样例固定；对照直接写已知欧氏答案，不从生产算法复制。
【安全修改指南】保留受损数值即使文件摘要更新仍应被独立真值拒绝的断言。
"""
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import numpy as np

import zenith_cold_face as face


class FaceProof(unittest.TestCase):
    def setUp(self):
        self.slot = 0
        self.pid = 19
        self.challenge = bytes(32)
        self.model = "01" * 32
        self.mask = np.asarray([[False, False, True]], dtype=bool)
        self.target = np.asarray([[-2., -1., 1.]], dtype="<f8")
        self.head = face.HEADER.pack(b"ZFHEDT01", self.challenge, bytes.fromhex(self.model), self.slot, self.pid)
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = Path(temp.name) / "test.bin"
        self.parser = patch.object(face, "fixtures", return_value=[self.mask])
        self.parser.start()
        self.addCleanup(self.parser.stop)

    def valid_bytes(self):
        return self.head + b"\x01\x01" + self.mask.astype("u1").tobytes() + self.target.tobytes()

    def check(self):
        return face.recompute(self.path, self.challenge, self.model, self.slot, self.pid)

    def test_independent_distance_fixture(self):
        self.path.write_bytes(self.valid_bytes())
        result = self.check()
        self.assertEqual(result["max_error_px"], 0.)
        self.assertEqual(result["brute_pairs"], 4)

    def test_unrelated_model(self):
        valid = bytearray(self.valid_bytes())
        valid[40] ^= 1
        self.path.write_bytes(valid)
        with self.assertRaisesRegex(ValueError, "wrong mask model"):
            self.check()

    def test_truncated_raw(self):
        self.path.write_bytes(self.valid_bytes()[:-1])
        with self.assertRaisesRegex(ValueError, "truncated"):
            self.check()

    def test_wrong_distance_with_correct_sign(self):
        self.target[0, 0] = -1.75
        self.path.write_bytes(self.valid_bytes())
        with self.assertRaisesRegex(ValueError, "wrong exact FH pixel"):
            self.check()


if __name__ == "__main__":
    unittest.main()
