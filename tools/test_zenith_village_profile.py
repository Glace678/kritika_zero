# 【模块职责】检查 AOI 位置回执的几何反证、帧字节、并发席位和时间顺序。
# 【上游入口与下游输出】此文件仅为小型字段单测，不会生成计时回执或运行真实网络。
# 【线程模型与不变量】台架只负责拒绝改坏的结果，实测数据必须来自独立进程和原生编码。
# 【安全修改指南（供人类与轻量 AI 阅读）】不得接受稀疏场景替代稠密场景，或只看分包前的节省率。
import unittest

from zenith_village_profile import audience, dispatch, emission, recipients


def packed_samples():
    return [[k, 100 + k, 100, 9900, 100 * (15 + 99 * 30)] for k in range(1, 25)]


def contender_samples():
    trials = []
    for tick in range(1, 25):
        for slot in range(200):
            trials.append([tick, slot, 10, 15, 50])
    return trials


class Replay(unittest.TestCase):
    def test_rings(self):
        counts = audience(100, 10, 24.)
        self.assertEqual(recipients(counts, 1), (0, 0))
        self.assertEqual(recipients(counts, 3), (100, 684))
        self.assertGreater(recipients(counts, 12)[1], 684)

    def test_merged_baseline(self):
        counters = emission("crowded", 1, packed_samples(), [100, 45, 75, 2985])
        self.assertEqual(counters["vs_full"], {"packets": 0., "bytes": 0.})
        self.assertGreater(counters["vs_unicast"]["packets"], .98)
        self.assertEqual(counters["member_reduction"], 0.)

    def test_omissions(self):
        for field in range(5):
            values = packed_samples()
            values[1][field] = 0
            with self.assertRaises(ValueError):
                emission("crowded", 1, values, [100, 45, 75, 2985])

    def test_join(self):
        visits = contender_samples()
        self.assertEqual(dispatch(14, visits)["with_enqueue"]["percentiles_ns"]["99"], 15)
        for field, change in enumerate((2, 5, -1, 51, 9)):
            data = contender_samples()
            data[0][field] = change
            with self.assertRaises(ValueError):
                dispatch(14, data)


if __name__ == "__main__":
    unittest.main()
