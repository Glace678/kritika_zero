"""【模块职责】铁锁七拒绝负对照。绝不生成用于通过总闸的模拟回执。
【上游入口与下游输出】调用生产核验器的只读入口；每个被篡改向量都必须明确失败。
【线程模型与不变量】仅在新建的测试目录操作，执行后不复用任何夹具。
【安全修改指南（供人类与轻量 AI 阅读）】先证明单点合法，再改变一个观测；不降低三个进程或一万次门槛。
"""
from pathlib import Path
import tempfile
import unittest

from zenith_property_data import Evidence, decode, freeze, independent, property_set
from zenith_property_finance import linked_orders, tail
from zenith_property_physics import final_frame, stream_seeds
from zenith_property_proofs import assess
from zenith_property_strikes import strike


class ProofControls(unittest.TestCase):
    def test_invalid_json(self):
        for document in ('{"count":4,"count":3}', "[NaN]", "[1e999]", "[Infinity]"):
            with self.assertRaises(ValueError):
                decode(document)

    def test_pid_reuse(self):
        runs = [{"pid": pid} for pid in (2, 3, 4)]
        independent(runs, "pid")
        runs[2]["pid"] = 2
        with self.assertRaises(ValueError):
            independent(runs, "pid")

    def test_duplicate_seed(self):
        with self.assertRaises(ValueError):
            property_set([23] * 10000, "invalid", dict(assertions_failed=0))

    def test_arithmetic(self):
        actor = [0] * 36
        row = ["1", "32", "2", "1", "1", "1", "1", "0", "1.5", "0", "64"]
        self.assertEqual(32, strike(row, actor, 1)[0])
        row[-1] = "65"
        with self.assertRaises(ValueError):
            strike(row, actor, 1)

    def test_cancelled_order(self):
        stage = []
        linked_orders(stage, 0, "auction", 26, "auction_list")
        linked_orders(stage, 1, "auction", 26, "auction_buy")
        with self.assertRaises(ValueError):
            linked_orders(stage, 0, "auction", 27, "auction_refund")

    def test_false_tail(self):
        fake = "24,0,1," + ",".join(["1", "1"] * 15)
        with self.assertRaisesRegex(ValueError, "path maximum"):
            tail(["seed", fake], {})

    def test_missing_trace(self):
        with self.assertRaises(ValueError):
            stream_seeds(bytes(23), dict(streams=1))

    def test_rewind_marker(self):
        with self.assertRaisesRegex(ValueError, "duel frame"):
            final_frame(bytes(304304), 1, (1, 2), False)

    def test_unbound_index(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            evidence = Evidence(root)
            (root / "invariants").mkdir()
            (root / "outside").write_bytes(b"unrelated")
            with self.assertRaises(ValueError):
                evidence.raw("../outside")
            document = dict(source={}, proof={"outside": "fake"}, data={})
            (root / "properties.json").write_text(freeze(document), encoding="utf-8")
            self.assertFalse(assess(root, {})["passed"])

    def test_evidence_drift(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "invariants").mkdir()
            record = root / "invariants/raw"
            record.write_bytes(b"first")
            evidence = Evidence(root)
            self.assertEqual(b"first", evidence.raw("raw"))
            record.write_bytes(b"other")
            with self.assertRaises(ValueError):
                evidence.raw("raw")


if __name__ == "__main__":
    unittest.main()
