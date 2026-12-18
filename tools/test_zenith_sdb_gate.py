# 【模块职责】验证 SDB 工具不会隐藏字段变化或把碰撞当成同对。
# 【上游入口与下游输出】仅使用合成表与二进制前缀，由 unittest 给出断言。
# 【线程模型与不变量】SQLite 变更仅发生于内存，文件边界用独占临时目录验证。
# 【安全修改指南（供人类与轻量 AI 阅读）】不要引入原件、账号或数据库复制作为夹具。
from contextlib import closing
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

import zenith_sdb_action_witness as action
import zenith_sdb_gate as gate


def prefix(text):
    binary = (text + "\0").encode("utf-16le")
    return gate.U32.pack(len(binary) // 2) + binary


class PrefixedSdbKeys(unittest.TestCase):
    def matched(self, table, text, raw):
        kind = gate.contract(table)
        self.assertEqual(gate.key_proof(kind, gate.sdbm(text), raw, {}), "sdbm_valid")
        self.assertEqual(gate.key_proof(kind, gate.sdbm(text + "X"), raw, {}), "mismatch")

    def test_books_use_the_final_id_not_the_cover(self):
        fields = prefix("SharedTitle") + prefix("SharedContent") + prefix("common.dds")
        first = gate.U32.pack(1) + fields
        second = gate.U32.pack(2) + fields
        single = gate.U32.pack(1) + first
        double = gate.U32.pack(2) + first
        self.matched("ImageBookInfo", "Book1", single + prefix("Book1"))
        self.matched("ImageBookInfo", "Book2", double + second + prefix("Book2") + bytes(6))
        kind = gate.contract("ImageBookInfo")
        wrong = [single, single + prefix("Book1") + b"X", double + first + prefix("Book1")]
        wrong.extend([gate.U32.pack(0), gate.U32.pack(2**31), double + second + prefix("")])
        for invalid in wrong:
            self.assertEqual(gate.key_proof(kind, 0, invalid, {}), "invalid_identity")

    def test_known_direct_fields_only(self):
        raw = prefix("A🜁") + prefix("suffix")
        for table in sorted(gate.FIRST):
            with self.subTest(table=table):
                self.matched(table, "A🜁", raw)
        self.assertEqual(gate.contract("NewItemTable"), "unknown")
        self.assertEqual(gate.key_proof("unknown", gate.sdbm("A🜁"), raw, {}), "unknown")

    def test_prefix_sizes_and_null_termination(self):
        label = "Example"
        binary = prefix(label)
        for table, head in [("ItemList", b"\x15\x00"), ("StaticEventInfoList", gate.U32.pack(7)),
                            ("TutorialInfo", gate.U32.pack(3))]:
            self.matched(table, label, head + binary)
            for cut in range(len(head + binary)):
                self.assertEqual(gate.key_proof(gate.contract(table), gate.sdbm(label),
                                                (head + binary)[:cut], {}), "invalid_identity")

    def test_equipment_grade_precedes_part(self):
        parts = prefix("Boots") + prefix("HIGH")
        for name in ("ItemOptionList", "IdentifyOptionList"):
            self.matched(name, "highboots", parts + prefix(""))
            self.matched(name, "highbootspet_a", parts + prefix("PET_A"))
            self.assertEqual(gate.key_proof(gate.contract(name), 1, parts, {}), "invalid_identity")
            wrong = gate.sdbm("bootshighpet_a")
            actual = gate.key_proof(gate.contract(name), wrong, parts + prefix("PET_A"), {})
            self.assertEqual(actual, "mismatch")

    def test_fishing_fields_and_ambiguous_locale(self):
        head = prefix("Spot") + prefix("LOW") + prefix("POOR")
        self.matched("FishingDropRuleExtraInfos", "spotlowpoor", head)
        self.matched("FishingDropRuleInfos", "spotlowpoorfish", head + prefix("Fish"))
        kind = gate.contract("FishingDropRuleInfos")
        self.assertEqual(gate.key_proof(kind, 0, head + prefix(""), {}), "invalid_identity")
        self.assertEqual(gate.key_proof(kind, 0, head + prefix("İ"), {}), "invalid_identity")

    def test_camera_padding_and_second_identity(self):
        raw = prefix("DOLLY")
        second = prefix("OpeningShot")
        self.matched("CameraMoveInfo", "OpeningShot", raw + b"\0\0" + second)
        kind = gate.contract("CameraMoveInfo")
        self.assertEqual(gate.key_proof(kind, 1234, raw + b"\1\0" + second, {}), "invalid_identity")

    def test_difficulty_uses_decimal_count_not_one_byte(self):
        kind = gate.contract("statusIncreaseRateByPlayerCount")
        label = prefix("ROOM2")
        self.matched("statusIncreaseRateByPlayerCount", "ROOM212", label + gate.U32.pack(12))
        for suffix in (gate.U32.pack(0), gate.U32.pack(2**31), b"\x01"):
            self.assertEqual(gate.key_proof(kind, 1234, label + suffix, {}), "invalid_identity")

    def test_no_false_credit_for_empty_slots_or_candidates(self):
        records = {
            "found": {"sdbm_valid": 2},
            "none": {},
            "integer": {"integer_valid": 24},
            "observed": {"composite_candidate": 5},
            "partial": {"composite_sdbm_valid": 1, "mismatch": 1},
        }
        metrics = {}
        for name, counts in records.items():
            metrics[name] = dict(key_counts=counts, rows=sum(counts.values()), key_contract="fixture")
        result = gate.key_coverage(metrics)
        self.assertEqual(result["sdbm_rows"], 3)
        self.assertEqual(result["integer_slots_range_checked"], 24)
        self.assertEqual(result["unproven_sdbm_rows"], 6)
        self.assertEqual(result["sdbm_complete_nonempty_tables"], 1)
        self.assertEqual(set(result["pending_by_table"]), set(records) - {"found"})
        metrics["integer"]["rows"] += 1
        with self.assertRaises(ValueError):
            gate.key_coverage(metrics)


def command_fixture(suffix, *, numeric=3.2, switch=1, metadata=""):
    from struct import pack
    count = gate.U32.pack
    condition = count(1) + prefix("flag") + prefix("yes") + prefix("EQUAL")
    head = pack("<fffBBB", numeric, -0., 0.50, 0, 0, 1) + condition
    pair = count(1) + prefix("id") + pack("<ii", 42, -1)
    first = head + pair + prefix("name") + prefix("value") + bytes(2)
    names = count(2) + prefix("One") + prefix("Two")
    second = head + prefix("Left") + bytes([switch]) + prefix("who") + prefix("where")
    second += names + prefix(metadata) + pair
    first_layer = count(1) + first + count(1) + second
    second_layer = count(0) + count(1) + second
    payload = prefix(suffix) + first_layer + second_layer
    return payload + bytes(1024 - len(payload))


class CommandGroups(unittest.TestCase):
    def test_owner_body_and_two_layers(self):
        kind = gate.contract("ActionCommandList")
        suffix = "Start🜁"
        blob = command_fixture(suffix)
        info = {}
        key = gate.sdbm("Owner" + suffix)
        result = gate.key_proof(kind, key, blob, {}, ("Owner",), info)
        self.assertEqual(result, "composite_sdbm_valid")
        self.assertEqual([info[k] for k in ("a_first", "a_second", "b_first", "b_second")], [1, 1, 0, 1])
        self.assertEqual(gate.key_proof(kind, key, blob, {}, ("Other",)), "mismatch")
        self.assertEqual(gate.key_proof(kind, key, blob, {}, (None,)), "invalid_identity")
        self.assertEqual(gate.key_proof(kind, key, blob, {}, ()), "invalid_identity")
        self.assertEqual(gate.key_proof(kind, key, blob, {}, ("A\0B",)), "invalid_identity")

    def test_empty_suffix_is_not_an_absent_command(self):
        kind = gate.contract("ActionCommandList")
        key = gate.sdbm("Owner")
        valid = gate.key_proof(kind, key, command_fixture(""), {}, ("Owner",))
        self.assertEqual(valid, "composite_sdbm_empty_suffix_valid")
        self.assertEqual(gate.key_proof(kind, key, prefix(""), {}, ("Owner",)), "invalid_identity")

    def test_matching_prefix_cannot_make_invalid_body_green(self):
        key = gate.sdbm("OwnerGo")
        kind = gate.contract("ActionCommandList")
        ordinary = command_fixture("Go")
        invalid_count = prefix("Go") + bytes.fromhex("ffffffff") + ordinary[len(prefix("Go")) + 4:]
        invalid = [ordinary[:-1], ordinary[:-1] + b"X", ordinary + bytes(1024), invalid_count,
                   command_fixture("Go", numeric=float("inf")), command_fixture("Go", switch=2),
                   command_fixture("Go", metadata="new shape")]
        for candidate in invalid:
            info = {}
            result = gate.key_proof(kind, key, candidate, {}, ("Owner",), info)
            self.assertEqual(result, "invalid_identity")
            self.assertFalse(info)


class SdbGateTest(unittest.TestCase):
    def test_all_internal_controls(self):
        self.assertEqual(len(gate.controls()), 14)

    def test_shared_model_does_not_prove_identity(self):
        slots = {1: "shared", 2: "shared", 3: "unique"}
        blobs = {1: b"shared", 2: b"shared", 3: b"unique"}

        def membership(role, payload, roles, _classes):
            if payload.decode("ascii") != roles[role]:
                raise ValueError("class model not in preload")

        counts = gate.count_role_swaps(blobs, slots, {}, membership)
        self.assertEqual(counts, {"rejected_wrong_role": 4, "ambiguous_model_membership": 2})

    def test_swap_parser_errors_are_not_membership_evidence(self):
        def invalid_body(_role, _payload, _roles, _classes):
            raise ValueError("non-canonical capacity")

        with self.assertRaisesRegex(ValueError, "Unexpected swap refusal"):
            gate.count_role_swaps({1: b"anything"}, {1: None, 2: None}, {}, invalid_body)

    def test_output_never_inside_static(self):
        with TemporaryDirectory() as name:
            root = Path(name)
            with self.assertRaises(ValueError):
                gate.safe_output(root, root / "unexpected.json")

    def test_action_identity_positive_and_missing(self):
        key = gate.sdbm("FictionalOwnerRun")
        row = (key, prefix("Run"), "FictionalOwner")
        self.assertEqual(action.witness(row, row), "exact_pair")
        self.assertEqual(action.witness(row, None), "no_action_exact_pair")

    def test_same_hash_and_suffix_not_same_pair(self):
        key = gate.sdbm("ABCD")
        command = (key, prefix("CD"), "AB")
        sibling = (key, prefix("D"), "ABC")
        self.assertEqual(action.witness(command, sibling), "different_action_same_key")

    def test_bad_command_key(self):
        row = (0, prefix("Run"), "FictionalOwner")
        self.assertEqual(action.witness(row, None), "command_key_mismatch")

    def test_two_in_memory_tables_cross_reference(self):
        with closing(gate.make_mem(gate.THREE)) as actions:
            with closing(gate.make_mem(gate.THREE)) as commands:
                actions.execute("ALTER TABLE rt RENAME TO ActionList")
                commands.execute("ALTER TABLE rt RENAME TO ActionCommandList")
                same = (gate.sdbm("AlphaLeft"), prefix("Left"), "Alpha")
                missing = (gate.sdbm("AlphaRight"), prefix("Right"), "Alpha")
                actions.execute("INSERT INTO ActionList VALUES (?,?,?)", same)
                commands.executemany("INSERT INTO ActionCommandList VALUES (?,?,?)", (same, missing))
                found = action.scan(actions, commands, {"Alpha"})
                self.assertEqual(found["exact_pair_with_xml_owner_alias"], 1)
                self.assertEqual(found["no_action_exact_pair"], 1)

    def test_manifest_origin_and_entity_rejected(self):
        with TemporaryDirectory() as name:
            root = Path(name)
            manifest = root / "DBList.xml"
            manifest.write_text("<!DOCTYPE x><x />", encoding="utf-8")
            with self.assertRaises(ValueError):
                action.shared_manifest(root)
            manifest.write_text("<root><DatabaseList /></root>", encoding="utf-8")
            with self.assertRaises(ValueError):
                action.shared_manifest(root)


if __name__ == "__main__":
    unittest.main()
