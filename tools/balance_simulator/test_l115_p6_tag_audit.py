# 【模块职责】验证 L115 P6 技能标签只读覆盖率审计器与 EX/GRAB 缺口清单生成器。
# 【上游入口与下游输出】直接调用 l115_p6_tag_audit.py，对真实仓库资源与隔离临时夹具断言覆盖率及边界行为。
# 【线程模型与不变量】所有测试在临时目录运行，绝不修改 server-source/src/main/resources 下的存量文件。
# 【安全修改指南】增补标签覆盖率或过滤规则时，保留对 0 GRAB、外传零覆盖、光音天零 CRASH 与 17 EX 缺口的基线断言。

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

MODULE_DIR = Path(__file__).resolve().parent
if str(MODULE_DIR) not in sys.path:
    sys.path.insert(0, str(MODULE_DIR))

import l115_p6_tag_audit as audit  # noqa: E402

EXPECTED_MISSING_EX_IDS = {
    "EventFirstGear",
    "EventSecondGear",
    "EventThirdGear",
    "EventDetachShadow",
    "EventIcePick",
    "EventIceStrike",
    "EventScratchUpper",
    "EventSpaceTransition",
    "Meteor",
    "EventCatSpecial",
    "EventJupiter",
    "EventStormShadow",
    "EventTriple_Claw_Double",
    "EventCryingFury",
    "EventFireShock",
    "EventHorizon",
    "EventShoveStrike",
}


class TestL115P6TagAudit(unittest.TestCase):
    def test_production_audit_detects_known_gaps(self) -> None:
        root = audit.default_repo_root()
        tsv_path = root / "server-source/src/main/resources/p6-verified-skill-tags.tsv"
        locale_path = root / "server-source/src/main/resources/locale_zh.json"
        report = audit.audit_p6_tags(tsv_path, locale_path)

        summary = report["summary"]
        self.assertEqual(summary["total_verified_tags"], 99)
        self.assertEqual(summary["tag_counts"], {"CRASH": 42, "EX": 57, "GRAB": 0})
        self.assertEqual(summary["branch_count"], 32)
        self.assertAlmostEqual(summary["coverage_ratio_vs_baseline"], 0.202, places=3)

        zero_cov = set(report["zero_coverage_branches"])
        for side_branch in ("SIDECHARACTER1", "SIDECHARACTER2", "SIDECHARACTER3", "SIDECHARACTER4"):
            self.assertIn(side_branch, zero_cov)

        branches_by_id = {row["branch_id"]: row for row in report["class_branches"]}
        self.assertEqual(branches_by_id["GALAXYLORD"]["tag_counts"]["CRASH"], 0)
        self.assertEqual(branches_by_id["GALAXYLORD"]["tag_counts"]["EX"], 3)
        self.assertIn("GALAXYLORD", report["zero_crash_branches"])

        missing_ex = report["missing_ex_skills"]
        self.assertEqual(summary["missing_ex_skill_count"], 17)
        self.assertEqual({item["skill_id"] for item in missing_ex}, EXPECTED_MISSING_EX_IDS)
        for item in missing_ex:
            self.assertEqual(item["draft_notice"], audit.DRAFT_NOTICE)
            self.assertTrue(item["requires_xml_verification"])

        grab_candidates = report["grab_candidates"]
        self.assertGreater(len(grab_candidates), 0)
        for item in grab_candidates:
            self.assertNotEqual(item["locale_namespace"], "TransformationMonster")
            self.assertEqual(item["draft_notice"], audit.DRAFT_NOTICE)
            self.assertTrue(item["requires_xml_verification"])

        collisions = report["interference_diagnostics"]["duplicate_ex_name_collisions"]
        self.assertTrue(
            any(c["skill_id"] == "Meteor" and "EventMeteor" in c["already_tagged_ex_ids"] for c in collisions)
        )

    def test_passive_and_subsegment_interference_filtered(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            tsv_path = tmp_dir / "tags.tsv"
            tsv_path.write_text("# comment\nEventMeteor\tEX\n", encoding="utf-8")
            locale_path = tmp_dir / "locale.json"
            locale_payload = {
                "Skill.MagicGunner.EventMeteor.Name": "EX·S·星际陨石",
                "Skill.MagicGunner.Meteor.Name": "EX·S·星际陨石",
                "Skill.MagicGunner.Meteor_Awaken.Name": "EX·S·星际陨石[觉醒]",
                "Skill.MagicGunner.GrabMastery.Name": "抓取精通",
                "Skill.MagicGunner.GrabMastery.Desc": "提升抓取伤害",
                "Skill.Warrior.RealGrab.Name": "炎龙冲撞",
                "Skill.Warrior.RealGrab.Desc": "向前突进并抓取敌人",
                "Skill.Warrior.ImmuneOnly.Name": "铁壁",
                "Skill.Warrior.ImmuneOnly.Desc": "施放期间无法抓取",
                "Skill.TransformationMonster.BossGrab.Name": "超级背摔",
                "Skill.TransformationMonster.BossGrab.Desc": "抓取目标并摔向地面",
            }
            locale_path.write_text(json.dumps(locale_payload, ensure_ascii=False), encoding="utf-8")

            report = audit.audit_p6_tags(tsv_path, locale_path)
            missing_ids = [item["skill_id"] for item in report["missing_ex_skills"]]
            grab_ids = [item["skill_id"] for item in report["grab_candidates"]]
            self.assertEqual(missing_ids, ["Meteor"])
            self.assertEqual(grab_ids, ["RealGrab"])
            diag = report["interference_diagnostics"]
            self.assertIn("TransformationMonster", diag["excluded_non_playable_namespaces"])
            self.assertEqual(diag["filtered_passive_or_subsegment_count"], 2)

    def test_optional_resource_root_xml_parsing(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            tsv_path = tmp_dir / "tags.tsv"
            tsv_path.write_text("ActiveCrash\tCRASH\n", encoding="utf-8")
            locale_path = tmp_dir / "locale.json"
            locale_payload = {
                "Skill.Warrior.ActiveCrash.Name": "破甲斩",
                "Skill.Warrior.MissingExSkill.Name": "EX·测试斩",
                "Skill.Warrior.PassiveExLike.Name": "EX·被动强化",
            }
            locale_path.write_text(json.dumps(locale_payload, ensure_ascii=False), encoding="utf-8")

            db_dir = tmp_dir / "Resource/Common/Database"
            (db_dir / "Skill").mkdir(parents=True)
            (db_dir / "SkillList.xml").write_text(
                '<Root><SkillList type="array">'
                '<item type="resource" value="/Database/Skill/Warrior.xml"/>'
                "</SkillList></Root>",
                encoding="utf-8",
            )
            (db_dir / "Skill/Warrior.xml").write_text(
                "<Root><Skills>"
                '<item><Id value="ActiveCrash"/><SkillType value="ACTIVE"/>'
                '<OwnerClassType value="GLADIBERSERKER"/>'
                '<SkillDetailInfo><ConsumeDeadlyGauge value="0"/></SkillDetailInfo></item>'
                '<item><Id value="MissingExSkill"/><SkillType value="ACTIVE"/>'
                '<OwnerClassType value="GLADIBERSERKER"/>'
                '<SkillDetailInfo><ConsumeDeadlyGauge value="0"/></SkillDetailInfo></item>'
                '<item><Id value="PassiveExLike"/><SkillType value="PASSIVE"/>'
                '<OwnerClassType value="GLADIBERSERKER"/>'
                '<SkillDetailInfo><ConsumeDeadlyGauge value="0"/></SkillDetailInfo></item>'
                "</Skills></Root>",
                encoding="utf-8",
            )

            report = audit.audit_p6_tags(tsv_path, locale_path, tmp_dir / "Resource")
            self.assertTrue(report["summary"]["xml_loaded"])
            self.assertEqual(report["summary"]["xml_active_skill_count"], 2)
            missing_ex = report["missing_ex_skills"]
            self.assertEqual(len(missing_ex), 1)
            self.assertEqual(missing_ex[0]["skill_id"], "MissingExSkill")
            self.assertEqual(missing_ex[0]["owner_class_type"], "GLADIBERSERKER")
            self.assertEqual(missing_ex[0]["xml_consume_deadly_gauge"], 0.0)
            by_id = {row["branch_id"]: row for row in report["class_branches"]}
            self.assertEqual(by_id["GLADIBERSERKER"]["resolution"], "xml_owner_class")
            self.assertEqual(by_id["GLADIBERSERKER"]["tag_counts"]["CRASH"], 1)
            self.assertEqual(by_id["DOOMBLADE"]["tagged_skills"], 0)

    def test_refuses_writing_to_production_resources(self) -> None:
        root = audit.default_repo_root()
        forbidden = root / "server-source/src/main/resources/p6-verified-skill-tags.tsv"
        with self.assertRaises(ValueError):
            audit.refuse_production_resource_write(forbidden)

    def test_cli_json_and_draft_outputs(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            out_json = tmp_dir / "report.json"
            out_draft = tmp_dir / "draft.tsv"
            exit_code = audit.main([
                "--output-json",
                str(out_json),
                "--output-draft",
                str(out_draft),
            ])
            self.assertEqual(exit_code, 0)
            loaded = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertEqual(loaded["summary"]["missing_ex_skill_count"], 17)
            draft_text = out_draft.read_text(encoding="utf-8")
            self.assertIn(audit.DRAFT_NOTICE, draft_text)
            self.assertIn("# DRAFT_EX\tEventFireShock\tEX", draft_text)


if __name__ == "__main__":
    unittest.main()
