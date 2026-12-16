# 【模块职责】独立练习目录验证器的最小反例与数值边界。
# 【上游入口与下游输出】调用证据脚本；只使用本文件的合成行和临时内存表。
# 【线程模型与不变量】每例重新构建样本。错误键、错序、额外关系或截断不能被静默纠正。
# 【安全修改指南（供人类与轻量 AI 阅读）】保留数据库访问白名单的反向断言，不引入任何实际存档。
import copy
import json
import sqlite3
import unittest

import zenith_pad_catalog_evidence as check


def row(name, *, owner="C1", usable=None, kind="ACTIVE", hits="1", rate="2",
        source="Skill/Test.xml", growth="0"):
    return (source, name, kind, owner, usable, "FiRe", None, "2", hits, rate, growth, "0", "0.5")


def small_static():
    skill_rows = [
        row("AB"), row("A"),
        row("Shared", owner="C2", usable="C1|C2"),
        row("Similar", owner="C3", usable="C11|C1 "),
        row("Outside", source="Other.xml"), row("Bad", hits="257"),
        row("BadRate", rate="1e9999"), row("Passive", kind="PASSIVE"),
        row("Ambiguous", rate="10"), row("Ambiguous", rate="12"),
        row("NoRelation"),
    ]
    relations = [(1.0, "C1", r[1], "learnable") for r in skill_rows if r[1] != "NoRelation"]
    relations += [(1.0, "C1", "AB", "default"), (2.0, "C2", "Shared", "learnable")]
    return ([(str(n), f"C{n}") for n in range(1, 33)], skill_rows, relations)


def good_document():
    one = [65, 4264001, check.itemhash("Shared")]
    choices = {1: one, 2: [one[2]]}
    return dict(scope="local-active-skill-catalog-v1", formal_acceptance=False,
                classes=[dict(id=n, keys=choices.get(n, [])) for n in range(1, 33)])


class Evidence(unittest.TestCase):
    def test_static_agreement_and_unusable_negatives(self):
        keys, meta = check.expected(small_static())
        self.assertEqual(check.validate(good_document(), keys), {})
        self.assertEqual(meta["ambiguous_cast_hashes"], 1)
        self.assertEqual(meta["cast_owner_without_reference"], 3)
        self.assertEqual(meta["cast_reference_without_owner"], 1)
        self.assertEqual(keys[1][:2], [65, 4264001])

    def test_bad_numeric_and_shape(self):
        for r in (row("zero", hits="0"), row("space", hits=" 1"), row("under", rate="1_000"),
                  row("negative", growth="-1"), row("overflow", rate="1e300", growth="1e309"),
                  row("inactive", kind="active")):
            self.assertIsNone(check.definition(r))
        self.assertIsNotNone(check.definition(row("hex", rate="0x1.4p2")))

    def test_different_order_truncation_substitution(self):
        keys, _ = check.expected(small_static())
        mutated = good_document()
        first = mutated["classes"][0]["keys"]
        first[0], first[1] = first[1], first[0]
        self.assertTrue(check.validate(mutated, keys)[1]["order_only"])
        first[0] &= 0xffff
        self.assertEqual(check.validate(mutated, keys)[1]["extra"], 1)
        first[0] = check.itemhash("NotReal")
        self.assertEqual(check.validate(mutated, keys)[1]["missing"], 1)

    def test_malformed_classes_and_keys_and_duplicate_json(self):
        keys, _ = check.expected(small_static())
        for corrupt in (True, 0, -1, 1 << 32, float(65), 4264001):
            mutated = good_document()
            mutated["classes"][0]["keys"][0] = corrupt
            with self.assertRaisesRegex(ValueError, "uint32"):
                check.validate(mutated, keys)
        mutated = good_document()
        mutated["classes"][0], mutated["classes"][1] = mutated["classes"][1], mutated["classes"][0]
        with self.assertRaisesRegex(ValueError, "class or order"):
            check.validate(mutated, keys)
        with self.assertRaisesRegex(ValueError, "duplicate JSON"):
            json.loads('{"key":1,"key":2}', object_pairs_hook=check.strict_object)

    def test_sqlite_authorizer_rejects_outside_tables_writes_and_legacy_hash(self):
        with sqlite3.connect(":memory:") as db:
            db.executescript("CREATE TABLE ClassInfo(ClassType,Id); CREATE TABLE forbidden(secret);"
                             "CREATE TABLE class_skill(class_type,class_code,skill_id,source,skill_hash);")
            db.set_authorizer(check.authorizer)
            self.assertEqual(db.execute("SELECT ClassType,Id FROM ClassInfo").fetchall(), [])
            for q in ("SELECT secret FROM forbidden", "SELECT skill_hash FROM class_skill",
                      "DELETE FROM ClassInfo", "PRAGMA user_version"):
                with self.assertRaises(sqlite3.Error):
                    db.execute(q)

    def test_utf16_and_case_sensitive_hash(self):
        self.assertEqual(check.itemhash("AB"), 4264001)
        self.assertEqual(check.itemhash("😀"), (0xd83d * 65599 + 0xde00) & 0xffffffff)
        self.assertNotEqual(check.itemhash("Ab"), check.itemhash("AB"))

    def test_broken_roster_does_not_reassign(self):
        classes, skills, relations = small_static()
        malformed = copy.copy(relations)
        malformed[0] = (1.0, "C2", "AB", "learnable")
        with self.assertRaisesRegex(ValueError, "relation"):
            check.expected((classes, skills, malformed))


if __name__ == "__main__":
    unittest.main()
