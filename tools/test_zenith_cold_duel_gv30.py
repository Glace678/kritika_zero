"""【模块职责】验证 GV-30 对中间帧消费错位的检测。
【上游入口与下游输出】只用内存生成小端整数，不写入业务进程。
【线程模型与不变量】合成字节不作为正式见证。
【安全修改指南（供人类与轻量 AI 阅读）】保留终帧未变的错位负控。
"""
from struct import pack_into
import unittest

from zenith_cold_duel_gv30 import ACTOR, HEADER, SIZE, input_alignment


class Gv30ConsumptionTest(unittest.TestCase):
    def test_middle_input_cannot_be_skipped(self):
        source = bytes(16 + 3 * 8)
        raw = bytearray(3 * SIZE)
        self.assertEqual(input_alignment(raw, source), 3)
        pack_into("<I", raw, SIZE + HEADER.size + ACTOR.size - 4, 16)
        with self.assertRaisesRegex(ValueError, "frame 2"):
            input_alignment(raw, source)

    def test_missing_frame(self):
        with self.assertRaisesRegex(ValueError, "incomplete"):
            input_alignment(bytes(SIZE), bytes(16 + 2 * 8))
