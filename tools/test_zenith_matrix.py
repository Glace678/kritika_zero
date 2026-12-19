"""【模块职责】验收清单、冻结来源和空目录证明的隔离反例，拒绝靠 161 行自报结果通过。
【上游入口与下游输出】不需要游戏或用户数据，单测覆盖证据边界。不得将合成对照算作交付。
【线程模型与不变量】只写本次测试的临时目录；每条测试独立。
【安全修改指南（供人类与轻量 AI 阅读）】添加判定器时必须补足漏测、错绑、重复和不支持的场景。
"""
from pathlib import Path
import tempfile
import unittest

from zenith_cold_book import ALL, GATES, OPERATORS, authentic, entries
from zenith_cold_inputs import digest
from zenith_cold_matrix import Context, evaluate, measure, trace
from zenith_cold_metrics import tests
from zenith_cold_release import cold_trace
from zenith_cold_run import write
from zenith_records import clean


class RegistryTests(unittest.TestCase):
    def test_legacy_flags_not_observations(self):
        rows = {k: {"exit": 0, "measured": True, "evidence_hashes": ["irrelevant"]} for k in ALL}
        labels = ["server", "native", "bridge", "launcher", "gm", "dxil", "spirv", "msl", "essl"]
        data = dict(checks=rows, empty_before=True, rebuilt=labels)
        self.assertFalse(clean(data)["passed"])

    def test_lost_tail(self):
        self.assertEqual((len(GATES), len(OPERATORS), len(set(ALL))), (146, 15, 161))
        for keys in (GATES[:128] + OPERATORS, GATES, ALL, ALL + ("GV-147",)):
            with self.assertRaises(ValueError):
                authentic(dict.fromkeys(keys, {"sha256": "incorrect"}))

    def test_line_span(self):
        text = [
            "### D.1 \x60GV-04\x60", "- \x60GV-04\x60 test", "", "1. **\x60EO-01\x60**",
            "  row 1", "", "  row 2", "", "---", "trailer",
        ]
        observed = [(k, row["first"], row["last"]) for k, row in entries(text)]
        self.assertEqual(observed, [("GV-04", 2, 2), ("EO-01", 4, 7)])

    def test_skipped_unit(self):
        tail = "\n" + "-" * 70 + "\nRan 8 tests in 0.314s\n\nOK\n"
        self.assertEqual(tests("........" + tail), 8)
        for prefix in ("........s", ".......s", ".......", "..........."):
            with self.assertRaises(ValueError):
                tests(prefix + tail)

    def test_duplicate_or_unmeasured_clock(self):
        timed = {
            "before": [], "after_copy": ["kritika_p14_zenith_replacement_bundle.zip"],
            "pid": 41, "started_ns": 12, "copied_ns": 20, "extracted_ns": 22,
        }
        for key, value in [("before", ["cache"]), ("pid", True), ("started_ns", 20), ("extracted_ns", 30)]:
            with self.assertRaises(ValueError):
                cold_trace({**timed, key: value}, 25)


class RawEvidenceTests(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name).resolve()
        self.file = self.root / "sample"
        self.file.write_bytes(b"not an observation")
        self.source = {"server": "current", "client": "current"}
        self.context = Context(self.root, {}, {"sample": "mismatch"}, self.source, {})
        self.row = {
            "exit": 0, "measured": True, "contract": "current", "source": self.source, "build": "current",
            "pid": 40, "start_ns": 101, "end_ns": 102, "values": {"test": 1},
            "evidence_hashes": {"sample": "mismatch"},
        }

    def test_invalid_proof(self):
        for name in ("sample", "../sample", "/sample"):
            with self.assertRaises(ValueError):
                self.context.bound(name)

    def test_reject_claims_without_experiment(self):
        overrides = [
            {"source": {}}, {"exit": False}, {"measured": 1}, {"pid": True}, {"values": {}},
            {"build": "other"}, {"contract": "other"}, {"end_ns": 101}, {"evidence_hashes": {}},
            {"evidence_hashes": {"clean/checks/GV-01.json": "recursive"}}, {},
        ]
        for patch in overrides:
            with self.subTest(keys=list(patch)), self.assertRaises(ValueError):
                trace(self.row | patch, {"sha256": "current"}, "current", self.context)

    def test_no_unknown_domain(self):
        with self.assertRaises(ValueError):
            evaluate("GV-000", self.context)

    def test_measure_uses_the_shared_trace_for_other_domains(self):
        checks = self.root / "clean/checks"
        checks.mkdir(parents=True)
        name = "GV-01"
        receipt = checks / (name + ".json")
        expected = digest(self.file)
        row = self.row | {"name": name, "evidence_hashes": {"sample": expected}}
        write(receipt, row)
        proof = {receipt.relative_to(self.root).as_posix(): digest(receipt), "sample": expected}
        context = Context(self.root, {}, proof, self.source, {})
        with self.assertRaisesRegex(ValueError, "no independent domain reading"):
            measure(name, {"sha256": "current"}, "current", context)

    def test_linked_lock_not_green(self):
        context = Context(self.root, {}, {}, self.source, {"06": {"passed": 1}, "07": {"passed": True}})
        with self.assertRaises(ValueError):
            evaluate("GV-143", context)


if __name__ == "__main__":
    unittest.main()
