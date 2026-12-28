"""【模块职责】补足演练白名单、证据重放与进程顺序的反例；不把合成夹具计为验收。
【上游入口与下游输出】在本地临时目录单独运行；独立的真实冷编仍需 VERIFY_ZENITH_DELIVERY。
【线程模型与不变量】每例使用新目录并自动收回自己的测试数据。只写新路径，不接触游戏。
【安全修改指南（供人类与轻量 AI 阅读）】每次扩展步骤后核对上游依赖、伪造返回值、缺证与输入漂移。
"""
from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
import stat
from pathlib import Path
import tempfile
import unittest
import zipfile

from zenith_cold_audit import claim, observation, same, shader
from zenith_cold_inputs import manifest, original, unpack, write_projection
from zenith_cold_plan import plan
from zenith_cold_run import check_receipt, progress, write


class OutputContract(unittest.TestCase):
    def test_progress_does_not_pollute_result(self):
        out = StringIO()
        err = StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            progress("server", {"exit": 0})
            progress("wave", {"exit": 1})
            progress("assets", {"blocked": ["wave"]})
        self.assertEqual(out.getvalue(), "")
        self.assertEqual(err.getvalue(), "server 0\nwave 1\nassets blocked\n")

    def test_check_receipt_shape_defaults_and_json_equivalence(self):
        source = {"server": "s-hash", "client": "c-hash"}
        values = {"score": 1.25}
        hashes = {"trace.json": "h1"}
        receipt = check_receipt(42, 100, 250, "EO-12", "clause-sha", source, "build-sha", values, hashes)
        expected = {
            "pid": 42, "start_ns": 100, "end_ns": 250, "exit": 0,
            "name": "EO-12", "contract": "clause-sha", "source": source,
            "build": "build-sha", "measured": True, "values": values, "evidence_hashes": hashes,
        }
        self.assertEqual(set(receipt), set(expected))
        self.assertEqual(len(receipt), 11)
        self.assertIs(type(receipt["exit"]), int)
        self.assertEqual(receipt["exit"], 0)
        self.assertIs(receipt["measured"], True)
        self.assertEqual(receipt, expected)
        again = check_receipt(42, 100, 250, "EO-12", "clause-sha", source, "build-sha", values, hashes)
        self.assertIsNot(receipt, again)
        with tempfile.TemporaryDirectory() as folder:
            a = Path(folder) / "receipt.json"
            b = Path(folder) / "expected.json"
            write(a, receipt)
            write(b, expected)
            self.assertEqual(a.read_bytes(), b.read_bytes())


class ProjectionTests(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name).resolve()
        self.zip = self.root / "source.zip"
        self.out = self.root / "restored"
        self.src = self.root / "input.txt"
        self.src.write_bytes(b"owned test input\n")
        self.files = {"app/source.py": self.src}

    def test_owned_projection(self):
        data = manifest(self.files)
        write_projection(self.files, self.zip)
        unpack(self.zip, data, self.out)
        self.assertEqual(original(self.out / "app/source.py"), original(self.src))
        with self.assertRaises(FileExistsError):
            unpack(self.zip, data, self.out)

    def test_unsafe_names(self):
        for bad in ("../file", "/rooted", "nul.txt", "hard./name", "a\\b", "a:b", "a//space", "AUX"):
            with self.subTest(path=bad), self.assertRaises(ValueError):
                manifest({bad: self.src})

    def test_collision(self):
        with self.assertRaises(ValueError):
            manifest({"file": self.src, "FILE": self.src})

    def test_archive_identity(self):
        write_projection(self.files, self.zip)
        with self.assertRaises(ValueError):
            unpack(self.zip, {"unrelated": original(self.src)}, self.out)
        self.assertFalse(self.out.exists())

    def test_refuse_member_link(self):
        name = next(iter(self.files))
        info = zipfile.ZipInfo(name)
        info.external_attr = (stat.S_IFLNK | 0o777) << 16
        info.compress_type = zipfile.ZIP_DEFLATED
        with zipfile.ZipFile(self.zip, "x") as archive:
            archive.writestr(info, self.src.read_bytes())
        with self.assertRaises(ValueError):
            unpack(self.zip, manifest(self.files), self.out)
        self.assertFalse(self.out.exists())

    def test_changed_content(self):
        write_projection(self.files, self.zip)
        self.src.write_bytes(b"altered contents\n")
        with self.assertRaises(ValueError):
            unpack(self.zip, manifest(self.files), self.out)

    def test_nonfinite_and_repeated_keys(self):
        path = self.root / "measurement.json"
        for bad in ('{"n":1,"n":2}', '{"n":NaN}', '{"n":Infinity}'):
            path.write_text(bad, encoding="utf-8")
            with self.assertRaises(ValueError):
                claim(path)
        self.assertFalse(same({"value": 0}, {"value": False}))

    def test_truncated_product(self):
        for stage in ("dxil", "spirv", "msl", "essl", "mobile"):
            with self.subTest(stage=stage), self.assertRaises(ValueError):
                shader(stage + ".Caption", self.src)


class ProcessTests(unittest.TestCase):
    def test_plan_has_no_cycle_or_shared_output(self):
        seen = set()
        outputs = set()
        for step in plan():
            self.assertNotIn(step.label, seen)
            self.assertTrue(set(step.requires) <= seen)
            if step.output:
                self.assertNotIn(step.output, outputs)
                outputs.add(step.output)
            seen.add(step.label)
        self.assertEqual((len(seen), len(outputs)), (80, 47))

    def test_clock_and_identifiers(self):
        step = next(plan())
        row = {
            "pid": 100, "exit": 0, "command": list(step.command), "start_ns": 51, "end_ns": 61,
            "free_bytes": 800 * 1024 ** 2, "available_kib": 3_000_000,
        }
        for key, invalid in [
            ("pid", True), ("pid", 101), ("exit", False), ("exit", -1), ("command", ["foreign"]),
            ("start_ns", 49), ("end_ns", 51), ("available_kib", 1024), ("free_bytes", 123),
        ]:
            with self.subTest(key=key, value=invalid), self.assertRaises(ValueError):
                observation({**row, key: invalid}, step, 50, {101})


if __name__ == "__main__":
    unittest.main()
