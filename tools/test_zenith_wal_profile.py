# 【模块职责】校验 WAL 轨迹拒绝遗漏、重复、混进程、可见行数错误、零时延及伪造清空。
# 【上游入口与下游输出】仅生成小型文本对照样本，不测试真实调度耗时。主采集器必须另跑真 JVM。
# 【线程模型与不变量】每个用例只改一个输入字段；两种时延分布的身份不能互相替代。
# 【安全修改指南（供人类与轻量 AI 阅读）】调整真实事务大小后同步核对输入、量纲和页头条件。
import unittest

from zenith_wal_profile import parse


def lines():
    rows = ["meta,37,128,8"]
    for i in range(128):
        rows.append(f"sample,{i},{i + 1},{1000 + i},3200,{(i + 1) * 8}")
    return rows


class CheckpointTests(unittest.TestCase):
    def test_different_distributions(self):
        report = parse("\n".join(lines()), 37)
        self.assertEqual(report["acknowledgement"]["percentiles_ns"]["50"], 64)
        self.assertEqual(report["checkpoint"]["percentiles_ns"]["50"], 1063)
        self.assertEqual(report["checkpoint"]["percentiles_ns"]["100"], 1127)
        self.assertEqual(report["visible_rows"][-1], 1024)

    def test_incomplete_identity(self):
        samples = lines()
        for invalid in (samples[1:], samples[:-1], samples[:1] + samples, samples + samples[1:2]):
            with self.assertRaises(ValueError):
                parse("\n".join(invalid), 37)
        with self.assertRaises(ValueError):
            parse("\n".join(samples), 38)

    def test_mutated_sample(self):
        for index, value in enumerate(("record", "1", "0", "-1", "32", "7")):
            samples = lines()
            fields = samples[1].split(",")
            fields[index] = value
            samples[1] = ",".join(fields)
            with self.assertRaises(ValueError):
                parse("\n".join(samples), 37)


if __name__ == "__main__":
    unittest.main()
