"""【模块职责】核对 EO-03 冷验的轨迹、地形和错源拒绝。
【上游入口与下游输出】本机合成计数边界与固定测试文件，不提供实测通过凭证。
【线程模型与不变量】每测试独立临时目录；不执行证物进程。
【安全修改指南】仅修改断言需要的字段；实际动态算子的证据来自三份原始记录。
"""
from copy import deepcopy
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest

from zenith_cold_water import INPUT, lake, recompute, window, witness_path


class WaterCold(unittest.TestCase):
    def setUp(self):
        self.lake = dict(steps=10000, dry=1457, peak_each_100_steps=[0.] * 100, peak_flow=0.,
                         min_h=0., wrong_bed_flow=.44, mass_relative_drift=0.)
        self.raw = dict(lake=self.lake, nonbinary=self.lake, seeds=10000, moving_peak_flow=.85,
                        moving_mass_drift=0., wave_l1=[16., 4., 1.], wave_orders=[2., 2.])
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def test_recompute(self):
        p = self.root / "raw"
        p.write_text(json.dumps(self.raw), encoding="utf-8")
        self.assertEqual(recompute(p)["orders"], [2., 2.])
        p.write_text("", encoding="utf-8")
        with self.assertRaises(ValueError):
            recompute(p)

    def test_lake_controls(self):
        for key, value in (("dry", 0), ("dry", 1458), ("steps", 9999), ("min_h", -.001),
                           ("wrong_bed_flow", 0), ("peak_each_100_steps", [0.] * 99)):
            wrong = dict(self.lake, **{key: value})
            with self.subTest(key=key), self.assertRaises(ValueError):
                lake(wrong)
        wrong = deepcopy(self.lake)
        wrong["peak_each_100_steps"][-1] = 1e-4
        wrong["peak_flow"] = 1e-4
        with self.assertRaises(ValueError):
            lake(wrong)

    def test_source_drift(self):
        p = self.root / INPUT
        p.parent.mkdir(parents=True)
        p.write_text("unrelated source", encoding="utf-8")
        with self.assertRaises(ValueError):
            witness_path(SimpleNamespace(roots={"client": self.root}), {"probe_source_sha256": "0" * 64})

    def test_bad_window(self):
        row = dict(pid=99, exit=0, start_ns=11, end_ns=10)
        with self.assertRaises(ValueError):
            window(row, self.root / "missing", 0, set())


if __name__ == "__main__":
    unittest.main()
