# 【模块职责】对十锁审计器施加可独立复现的失败输入。
# 【上游入口与下游输出】unittest 直接调用语法审计和数值回执验证器，向终端输出断言结果。
# 【线程模型与不变量】只读纯内存；输入样本不得被当作真实运行统计。
# 【安全修改指南（供人类与轻量 AI 阅读）】调整验收规则时先给出能被错误实现放过的反例。

import unittest

from zenith_source_audit import scan_tree
from zenith_records import timing, quantiles, invariants, mutation, rollback


class Rules(unittest.TestCase):
    def test_literal_and_preference(self):
        code = b'class A { void send() { put("OwnerLevel", 60L); x.putPreference("a","b"); } }'
        rows = scan_tree(code, "java", "A.java")
        self.assertEqual(["magic", "preference"], [item[0] for item in rows])

    def test_comments_not_values(self):
        code = b'class A { /* BestAlly */ int value = 60; }'
        self.assertEqual([], scan_tree(code, "java", "A.java"))

    def test_timing_distributions(self):
        data = [2, 8, 7, 3]
        runs = [{"pid": i, "samples_ns": data, "percentiles_ns": quantiles(data)} for i in range(1, 4)]
        self.assertTrue(timing(runs)["passed"])
        self.assertFalse(timing(runs[:2])["passed"])
        self.assertFalse(timing(runs + runs)["passed"])
        runs[1]["percentiles_ns"]["99"] = 3
        self.assertFalse(timing(runs)["passed"])

    def test_unique_seeds(self):
        keys = ("nonfinite", "uid_drift", "positive_cycles", "rollback_divergence", "assertions_failed")
        case = {"runs": 10000, "seeds": list(range(10000)), "errors": dict.fromkeys(keys, 0)}
        self.assertTrue(invariants(case)["passed"])
        case["seeds"][0] = 1
        self.assertFalse(invariants(case)["passed"])

    def test_no_mutation(self):
        row = {"before": 30, "after": 30}
        record = {"before": 30, "expected": 30, "negative": row, "unit": row, "tcp": row}
        self.assertFalse(mutation(record))

    def test_empty_rollback(self):
        data = {
            "before": {}, "after": {}, "stock_binaries": [], "player_db": "db",
            "resources": [], "rollback_ns": 1, "installed": {}, "expected_installed": {},
        }
        self.assertFalse(rollback(data)["passed"])


if __name__ == "__main__":
    unittest.main()
