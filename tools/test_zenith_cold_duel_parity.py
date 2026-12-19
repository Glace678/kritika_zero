"""【模块职责】验证 EO-15 拒绝中间帧差异和轨迹截断。
【上游入口与下游输出】只使用生成的内存数组，无二进制游戏输入。
【线程模型与不变量】单线程；不执行任何运行时或外部回放。
【安全修改指南（供人类与轻量 AI 阅读）】保留中间帧负控，不能仅检查终帧。
"""
import unittest

from zenith_cold_duel_parity import SIZE, frame_parity, scan_frames


class DuelParityColdTest(unittest.TestCase):
    def test_same_final_frame_but_middle_changed(self):
        original = bytes(1000 * SIZE)
        changed = bytearray(original)
        changed[499 * SIZE + 56] = 1
        self.assertEqual(original[-SIZE:], changed[-SIZE:])
        with self.assertRaisesRegex(ValueError, "mismatch at 500"):
            frame_parity(original, changed)

    def test_truncated_frame_set(self):
        with self.assertRaisesRegex(ValueError, "incomplete"):
            scan_frames(bytes(999 * SIZE), (1, 2))
