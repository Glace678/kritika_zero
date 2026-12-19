"""【模块职责】用等价、故意不等价和只占一个槽的资料构造 EO-09 冷验收边界。
【上游入口与下游输出】只使用临时合成目录和通用散列向量；不需要原版游戏资料。
【线程模型与不变量】每项测试独立创建输入。负例重算内部摘要，避免只测外层字节损坏。
【安全修改指南（供人类与轻量 AI 阅读）】扩展新编码须保留旧版控制、真实双射反例和冲突禁止读取的检查。
"""
from hashlib import sha256
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from zenith_cold_chd import CELL, HEAD, bijection, expand
from zenith_cold_catalog import AMBIGUOUS, ARCHIVES, CATALOG, INDEX, NAMES, PROOF, contents, relative_key, verify
from zenith_cold_catalog import EVIDENCE
from zenith_cold_matrix import Context, measure
from zenith_cold_xxh import reference


class BijectionTest(unittest.TestCase):
    def test_fingerprints(self):
        self.assertEqual(reference(b""), 0xef46db3751d8e999)
        self.assertEqual(reference(b"abc"), 0x44bc2cf5ad770999)
        self.assertEqual(reference(b"123456789"), 0x8cb841db40e6ae83)

    def test_displacements(self):
        labels = bytes([0, 223, 224, 255, 225])
        very_large = 224 + (255 << 5) + 1
        actual = expand(labels, [0], bytes([1, 3, 255]), iter([(4, very_large)]))
        self.assertEqual(actual, [0, 223, 256, 351, very_large])

    def test_bad_displacement(self):
        for high, special in ((b"", []), (b"\xff", [(0, 32)]), (b"\xff", [(0, 8385)]), (b"\xff", [(1, 8384)])):
            with self.assertRaises(ValueError):
                expand([224], [0], high, iter(special))

    def test_out_of_order_rank(self):
        self.assertRaises(ValueError, expand, [224] + [0] * 64, [0, 0], b"\x01", iter(()))

    def test_invalid_paths(self):
        self.assertEqual(relative_key("V\\测验.DDS"), "v/测验.dds")
        for name in ("", ".", "/root", "a//b", "a.b/ .", "x:y", "a/ b", "a\0", 0):
            self.assertRaises(ValueError, relative_key, name)

    def test_duplicate(self):
        line = json.dumps(dict(pair="ab", path="Ab/x", zsize=10, offset=5, size=20))
        rows, archives, counts = contents([line, line])
        self.assertEqual(rows, {"ab/x": AMBIGUOUS})
        self.assertEqual(archives, {"ab": 0})
        self.assertEqual(counts["ab/x"], 2)

    def test_mistyped_or_external(self):
        row = dict(pair="d", path="d/e", zsize=5, offset=8, size=23)
        for field, value in (("path", "else/e"), ("zsize", -1), ("size", True), ("offset", 1 << 63)):
            self.assertRaises(ValueError, contents, [json.dumps({**row, field: value})])

    @staticmethod
    def image(records, mark=0):
        header = HEAD.pack(b"ZCHD14\0\2", len(records), 1, 0, 0, 128, 1, bytes(32))
        rows = b"".join(CELL.pack(reference(key.encode()), *record) for key, record in records.items())
        data = bytes(63) + bytes([mark]) + rows
        return header[:32] + sha256(header[:32] + data).digest() + data

    def test_collision_is_not_a_permutation(self):
        groups = ([], [])
        for name in ("a/x", "a/y", "a/z"):
            group = groups[(reference(name.encode()) >> 32) % 2]
            group.append(name)
        names = max(groups, key=len)
        records = dict.fromkeys(names[:2], AMBIGUOUS)
        with self.assertRaisesRegex(ValueError, "reused CHD slot|row, archive"):
            bijection(self.image(records), records, 1)

    def test_padding(self):
        record = {"x/y": AMBIGUOUS}
        with self.assertRaisesRegex(ValueError, "nonzero reserved"):
            bijection(self.image(record, 1), record, 1)

    def test_incomplete_input(self):
        image = self.image({"x/y": AMBIGUOUS})
        self.assertRaises(ValueError, bijection, image, {}, 1)
        self.assertRaises(ValueError, bijection, image, {"x/y": AMBIGUOUS}, 2)

    def test_unknown_metadata(self):
        row = {"d/y": (0, 5, 8, 0, 254, 0, 0)}
        self.assertRaises(ValueError, bijection, self.image(row), {"d/y": AMBIGUOUS}, 1)

    def test_catalogue(self):
        with TemporaryDirectory() as folder:
            paths = {key: Path(folder, key.split("/")[-1]) for key in (CATALOG, ARCHIVES, NAMES, INDEX, PROOF)}
            line = json.dumps(dict(pair="p", path="p/Q", offset=17, zsize=9, size=11))
            paths[CATALOG].write_bytes(line.encode())
            ident = sha256(line.encode()).hexdigest()
            paths[ARCHIVES].write_bytes(b'{"p":0}')
            paths[NAMES].write_bytes(b"p/q\n")
            raw = self.image({"p/q": (17, 9, 11, 0, 254, 0, 0)})
            paths[INDEX].write_bytes(raw)
            facts = dict(unique_keys=1, table_slots=1, image_size=1, bits_per_key=512.0, exceptional_seeds=0)
            facts.update(salt=0, collisions=0, catalog_sha256=ident, bytes=160, rows=1, archives=1)
            facts.update(sha256=sha256(raw).hexdigest(), conflicts={}, lookup_only=True)
            paths[PROOF].write_bytes(json.dumps(facts).encode())
            self.assertEqual(verify(paths, ident)["image_size"], 1)
            self.assertEqual(verify(paths, ident)["nonmembers_rejected"], 1)
            self.assertRaises(ValueError, verify, paths, "0" * 64)
            paths[NAMES].write_bytes(b"p/q\np/q\n")
            self.assertRaises(ValueError, verify, paths, ident)

    @staticmethod
    def observe(directory, keys, wrong):
        data = {"server": "s", "client": "c"}
        witnesses = {}
        for number, name in enumerate(keys):
            path = directory / name
            path.parent.mkdir(parents=True, exist_ok=True)
            marker = str(number).encode()
            path.write_bytes(marker)
            witnesses[name] = sha256(marker).hexdigest()
        row = dict(name="EO-09", contract="rule", source=data, build="original", exit=0, measured=True)
        row.update(pid=100, start_ns=1, end_ns=2, values=dict(collisions=0), evidence_hashes=witnesses)
        row.update(wrong)
        name = "clean/checks/EO-09.json"
        check = directory / name
        check.parent.mkdir(parents=True)
        raw = json.dumps(row).encode()
        check.write_bytes(raw)
        proof = dict(witnesses)
        proof[name] = sha256(raw).hexdigest()
        return Context(directory, {}, proof, data, {})

    def assert_rejected(self, reason, keys=EVIDENCE, **overrides):
        with TemporaryDirectory() as folder:
            context = self.observe(Path(folder).resolve(), keys, overrides)
            with self.assertRaisesRegex(ValueError, reason):
                measure("EO-09", {"sha256": "rule"}, "original", context)

    def test_incomplete_and_untrusted_proof(self):
        for omitted in EVIDENCE:
            keys = [key for key in EVIDENCE if key != omitted]
            self.assert_rejected("incomplete CHD witness", keys)
        self.assert_rejected("different archive inventory")

    def test_stale_claim(self):
        self.assert_rejected("wrong observation origin", build="previous")
        self.assert_rejected("wrong observation origin", source={"server": "s", "client": "old"})
        self.assert_rejected("wrong normative clause", contract="different")
        self.assert_rejected("unmeasured process", pid=True)
        self.assert_rejected("nonzero or not measured", measured=1)


if __name__ == "__main__":
    unittest.main()
