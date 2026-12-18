# 【模块职责】检查旋转验收器会拒绝残缺非有限读数与中途状态漂移。
# 【上游入口与下游输出】单元测试生成自有小数据；正式的十万步旋转由专用冷编采集器运行。
# 【线程模型与不变量】单进程确定性校验；合成夹具不可作为生产算子通过的凭据。
# 【安全修改指南】保留解析雅可比的零角边界和动态守恒拒绝用例。

"""Parser, analytic-map and state-transition falsifiers; not a native capture."""
from io import BytesIO
import unittest
from unittest.mock import patch

import zenith_cold_rotation as rotation


class RotationReceipt(unittest.TestCase):
    def test_nonfinite_or_short_row(self):
        invalid = rotation.ROW.pack(1., 0., 0., 0., 1., float("nan"), 0.)
        for payload in (invalid, invalid[:10]):
            with self.assertRaises(ValueError):
                rotation.finite_row(BytesIO(payload), rotation.ROW)

    def test_reject_momentum_change_at_intermediate_state(self):
        starting = rotation.ROW.pack(*rotation.INITIAL)
        false = rotation.ROW.pack(1., 0., 0., 0., .75, -.625, 1.126)
        with patch.object(rotation, "STEPS", 3):
            with self.assertRaisesRegex(ValueError, "rotation invariants"):
                rotation.conservation(BytesIO(starting + false + starting))

    def test_threshold_jacobian_at_zero(self):
        rows = rotation.jacobian_truth()
        self.assertEqual(rows[0], (1., .5, 0., 0., 0., 1.25, 0., 0., 0., 1.75, 0., 0., 0., 2.25))
        self.assertEqual(len(rows), len(rotation.POINTS))


if __name__ == "__main__":
    unittest.main()
