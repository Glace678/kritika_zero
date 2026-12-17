"""【模块职责】独立验证回滚证据合约，覆盖精确阈值、文件完整性、耗时、输入来源和重复项。
【上游入口与下游输出】unittest 在自身的临时小样本上验证拒绝分支，不访问游戏或玩家状态。
【线程模型与不变量】每条用例独立构造临时文件；小样本不是正式原件，也不能触发正式验收通过。
【安全修改指南（供人类与轻量 AI 阅读）】保持原始二十二项外部锚点；不能为了通过临时样本而替换它。
"""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

import zenith_stock_rollback as contract
from zenith_records import rollback
from zenith_anti_shortcut_gatekeeper import digest, inspect_receipt


def info(content):
    return {"size": len(content), "sha256": hashlib.sha256(content).hexdigest()}


def manifest(entries):
    return "".join(f"{row['sha256']}\t{row['size']}\t{key}\n" for key, row in sorted(entries.items())).encode()


class Contract(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        self.client = self.root / "client"
        (self.client / "tools").mkdir(parents=True)
        self.proof = {}
        self.ctx = self.root, self.client, self.proof, digest
        (self.root / "rollback").mkdir()
        self.baseline = {"Resource/test.txt": info(b"base"), contract.PLAYER: info(b"marker")}
        self.plan = {"ZenithTools/tools/read.py": info(b"print(1)")}
        self.changed = self.baseline | self.plan
        self.observed = dict(install_pid=1, rollback_pid=2, start_ns=10, verified_ns=1000000009)

    def save(self, name, value):
        relative = "rollback/" + name
        path = self.root / relative
        with path.open("xb") as stream:
            stream.write(value)
        self.proof[relative] = digest(path)
        return path

    def test_set_equality_and_byte_changes(self):
        verify = contract.unchanged
        verify(self.baseline, self.changed, dict(self.baseline), self.plan)
        for content in (b"X", b"markeR"):
            drift = self.baseline | {contract.PLAYER: info(content)}
            with self.assertRaises(ValueError):
                verify(self.baseline, self.changed, drift, self.plan)
        with self.assertRaises(ValueError):
            verify(self.baseline, self.changed, self.changed, self.plan)
        with self.assertRaises(ValueError):
            verify(self.baseline, self.baseline, self.baseline, self.plan)

    def test_root_scope(self):
        for path in ("Resource/test.txt", "bin32/a.txt", contract.PLAYER, "zenithtools/foo"):
            plan = {path: info(b"other")}
            with self.assertRaises(ValueError):
                contract.unchanged(self.baseline, self.baseline | plan, self.baseline, plan)
        present = self.baseline | {"ZENITHTOOLS/earlier": info(b"old")}
        with self.assertRaises(ValueError):
            contract.unchanged(present, present | self.plan, present, self.plan)

    def test_duplicate_and_alias(self):
        data = manifest(self.plan)
        bad = [data * 2, data + data.replace(b"read.py", b"READ.PY"), data[:-1], b""]
        for wrong in ("", "com1.txt", "aux", "FILE.", "Dir ", "ex:tra", "bad~1", "a//b"):
            bad.append(data.replace(b"read.py", wrong.encode()))
        for index, body in enumerate(bad):
            with self.assertRaises(ValueError):
                contract.load_manifest(self.save(str(index), body))

    def test_exact_latency_boundary(self):
        seen = set()
        self.assertEqual(contract.clock(self.observed, seen), contract.MAX_NS - 1)
        with self.assertRaises(ValueError):
            contract.clock(self.observed, seen)
        invalid = (("verified_ns", 1000000010), ("verified_ns", 9), ("install_pid", 2), ("start_ns", True))
        for field, bad in invalid:
            with self.assertRaises(ValueError):
                contract.clock(self.observed | {field: bad}, set())

    def test_reject_synthetic_anchors(self):
        binaries = {f"bin32/virtual-{i}": info(bytes([i])) for i in range(22)}
        with self.assertRaises(ValueError):
            contract.actual_stock(self.baseline | binaries)
        self.assertFalse(rollback({"before": self.baseline, "after": self.baseline})["passed"])
        self.assertFalse(rollback({"scripts": {}, "clock": "none"}, self.ctx)["passed"])

    def test_complete_raw_trial(self):
        self.save("1-before.tsv", manifest(self.baseline))
        installed = self.save("1-installed.tsv", manifest(self.changed))
        self.save("1-after.tsv", manifest(self.baseline))
        self.save("1-clock.json", json.dumps(self.observed).encode("utf-8"))
        args = self.ctx, "1", self.baseline, self.plan
        self.assertEqual(contract.check_trial(*args, set()), 999999999)
        with installed.open("ab") as stream:
            stream.write(b"\n")
        with self.assertRaises(ValueError):
            contract.check_trial(*args, set())

    def test_matching_script_budget(self):
        verify = contract.approval_limits
        full = {f"ZenithTools/config/z{i}.json": {"size": 65536} for i in range(256)}
        verify(full)
        largest_name = "ZenithTools/tools/" + "x" * 91 + ".py"
        verify({largest_name: {"size": 16 * 1024 * 1024}})
        too_many = full | {"ZenithTools/config/last.json": {"size": 1}}
        too_large = full | {"ZenithTools/config/z3.json": {"size": 65537}}
        for invalid in ({}, too_many, too_large, {largest_name + "x": {"size": 1}}):
            with self.assertRaises(ValueError):
                verify(invalid)
        for size in (0, -1, True, 1.5):
            with self.assertRaises(ValueError):
                verify({"ZenithTools/config/a.json": {"size": size}})

    def test_approved_source_bytes(self):
        script = self.client / "tools" / "read.py"
        script.write_bytes(b"print(1)")
        contract.approved_members(self.ctx, self.plan)
        unexpected = {"ZenithTools/tools/read.py": info(b"print(2)")}
        with self.assertRaises(ValueError):
            contract.approved_members(self.ctx, unexpected)

    def test_proof_bundle(self):
        self.save("owner-before.tsv", manifest(self.baseline))
        record = {"source": {}, "proof": self.proof, "data": {"one": 1}}
        path = self.root / "rollback.json"
        path.write_text(json.dumps(record), encoding="utf-8")
        actual = inspect_receipt(self.root, path.name, {}, lambda pair: pair, keep_proof=True)
        self.assertEqual(actual, (record["data"], self.proof))
        with self.assertRaises(ValueError):
            contract.unique([("a", 1), ("a", 2)])


if __name__ == "__main__":
    unittest.main()
