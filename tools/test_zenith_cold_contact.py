# 【模块职责】以合成证物边界验证真实 EO-01 复算器不会接受残缺或超阈值结果。
# 【上游入口与下游输出】运行 unittest，单元使用独立小目录；正式证物不从这里生成。
# 【线程模型与不变量】测试不共享输出；不会写游戏目录、启动整服或访问玩家存档。
# 【安全修改指南（供人类与轻量 AI 阅读）】合成反例只能证明拒绝，不可提升为原生数值证据。
"""Evidence parser contracts. Real physical results must come from the native cold capture."""
import json
from pathlib import Path
import tempfile
import unittest

from zenith_cold_contact import POSITIVES, recompute


def sample():
    values = {name + "_distances_m": [1.] * 360 for name in POSITIVES}
    values["box_limit_distances_m"] = [1., 1.4] * 180
    values["room_float_distances_m"] = [1., 1.0001] * 180
    values.update(stick=1000, apart=2000, slip=7000, seeds=10000, worst_relative_kkt=1.e-15)
    return values


class ContactEvidence(unittest.TestCase):
    def measure(self, data):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "raw.json"
            path.write_text(json.dumps(data), encoding="ascii")
            return recompute(path)

    def test_independent_directional_variation(self):
        data = sample()
        data["passed"] = False
        self.assertEqual(self.measure(data)["directional_max_relative"]["translation"], 0.)

    def test_zero_truncated_nonfinite_or_excess(self):
        for replacement in ([], [float("inf")] + [1.] * 359, [0.] * 360, [1., 2.] * 180):
            with self.subTest(length=len(replacement)):
                data = sample()
                data["solid_inclined_distances_m"] = replacement
                data["passed"] = True
                with self.assertRaises(ValueError):
                    self.measure(data)

    def test_missing_negative_control_and_branch(self):
        data = sample()
        data["box_limit_distances_m"] = data["bridge_distances_m"]
        with self.assertRaisesRegex(ValueError, "negative controls"):
            self.measure(data)
        data = sample()
        data["stick"] = 0
        with self.assertRaisesRegex(ValueError, "missing cone branches"):
            self.measure(data)


if __name__ == "__main__":
    unittest.main()
