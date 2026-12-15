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


class SdbGateTest(unittest.TestCase):
    def test_all_internal_controls(self):
        self.assertEqual(len(gate.controls()), 14)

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
