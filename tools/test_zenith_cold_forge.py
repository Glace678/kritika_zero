"""【模块职责】回归强化证物的全部随机流、库存连续性与负向拒绝行为。
【上游入口与下游输出】标准单元测试输入内存小样本，输出拒绝边界，生产证物需独立采集。
【线程模型与不变量】顺序复算，不打开数据库、不写任何共用目录或真实玩家状态。
【安全修改指南】保留长度及错误 UID 负控，不得把合成单测放进正式通过账本。"""
import io
import unittest

from zenith_cold_forge import Random, hazards, read_stock, replay_pair


class ForgeRows(unittest.TestCase):
    def test_success_rejects_gold_fee_drift(self):
        previous = (0, 0, 1_000_000, 99, 0)
        valid = "17179869289 1 1 0 999930 98 1\n"
        self.assertEqual(read_stock(io.StringIO(valid), previous, Random(412)), (1, 0, 999930, 98, 1))
        for wrong in ("999929", "999931"):
            with self.assertRaises(ValueError):
                read_stock(io.StringIO(valid.replace("999930", wrong)), previous, Random(412))

    def test_rejects_different_ownership_or_journal(self):
        previous = (0, 0, 1_000_000, 99, 0)
        for row in ("17179869288 1 1 0 999930 98 1", "17179869289 1 1 0 999930 98 2"):
            with self.assertRaises(ValueError):
                read_stock(io.StringIO(row), previous, Random(412))

    def test_random_stream_and_hard_cap(self):
        replay_pair(Random(5), Random(7), 0, 0, hazards(1, 1.), 1.)
        with self.assertRaises(ValueError):
            replay_pair(Random(5), Random(7), 1, 0, hazards(1, 1.), 1.)
        with self.assertRaises(ValueError):
            replay_pair(Random(5), Random(7), 0, 1, hazards(1, 1.), 1.)
