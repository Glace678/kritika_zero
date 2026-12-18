"""【模块职责】保护公式验证器的去重、溯源和负对照分类。
【上游入口与下游输出】测试验证器的元数据路径；不是原生公式比对的替代品。
【线程模型与不变量】仅用自制样例，不读游戏资源或真实记录。
【安全修改指南（供人类与轻量 AI 阅读）】新拒绝原因需要单独覆盖，不把进程失败当作数值反例。
"""

import subprocess
import unittest

from phase4_formula_parity import reject_expected, script_ledger


class FormulaLedgerChecks(unittest.TestCase):
    def test_duplicate_inputs_are_not_extra_parity(self):
        samples = ["NATIVE_RATING\tArmor\t15\t40\t0.4", "NATIVE_RATING\tArmor\t15\t40\t0.9"]
        with self.assertRaisesRegex(ValueError, "Repeated comparison inputs"):
            script_ledger(samples, None, {})

    def test_repeated_or_failed_script_is_not_a_second_receipt(self):
        samples = ["SCRIPT\tNpcStatus.lua\tinitialized\t\tNpcStatus"] * 2
        with self.assertRaisesRegex(ValueError, "Repeated/invalid"):
            script_ledger(samples, None, {})

    def test_negative_requires_specific_java_comparison(self):
        args = []
        with self.assertRaisesRegex(ValueError, "expected comparison"):
            reject_expected(subprocess.CompletedProcess(args, 1, "", "NoClassDefFoundError"))
        with self.assertRaisesRegex(ValueError, "expected comparison"):
            reject_expected(subprocess.CompletedProcess(args, 0, "", "NATIVE_RATING:HitRating:65:123 differs"))
        with self.assertRaisesRegex(ValueError, "unrelated reason"):
            reject_expected(subprocess.CompletedProcess(args, 1, "", "NATIVE_RATING:HitRating:65:123 bad record"))
        reject_expected(subprocess.CompletedProcess(
            args, 1, "", "AssertionError: NATIVE_RATING:HitRating:65:123 differs: expected=1.125 observed=1.0"))


if __name__ == "__main__":
    unittest.main()
