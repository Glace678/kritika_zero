# 【模块职责】验证 L115 只读技能护栏审计器的源码契约解析、5 类畸变 100% 检出率与基线零误报。
# 【上游入口与下游输出】通过 unittest 或 pytest 运行；断言源码契约、离线夹具与 XML 扫描输出一致。
# 【线程模型与不变量】所有 XML 夹具均写入临时目录并自动清理，不触碰仓库任何既有源码或资源文件。
# 【安全修改指南】新增风险类别或调整双条件 Z-score 规则时，必须补充对应的正反例断言。

#!/usr/bin/env python3
"""Unit tests for the L115 read-only skill guardrail auditor."""

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import l115_skill_guardrail_audit as audit  # noqa: E402

REPO_ROOT = Path(__file__).resolve().parents[2]
SERVER_SOURCE = REPO_ROOT / "server-source"


def _write_manifest_fixture(root: Path) -> None:
    db = root / "Common/Database"
    (db / "Skill").mkdir(parents=True)
    (db / "Projectile").mkdir(parents=True)
    skill_manifest = (
        "<allm><SkillList type='array'>"
        "<item type='resource' value='/Database/Skill/TestSkills.xml'/>"
        "</SkillList></allm>"
    )
    proj_manifest = (
        "<allm><ProjectileList type='array'>"
        "<item type='resource' value='/Database/Projectile/TestProj.xml'/>"
        "</ProjectileList></allm>"
    )
    skills_xml = """<allm><Skills>
      <item><Id value='Warrior_Normal_1'/><SkillType value='ACTIVE'/>
        <OwnerClassType value='Warrior'/><SkillDetailInfo>
        <AttackNum value='1'/><MaxLevel value='1'/><AttackPowerRate value='120'/>
        <AttackPowerRatePerLevel value='0'/><ConsumeMp value='0'/><Cooldown value='0'/>
      </SkillDetailInfo></item>
      <item><Id value='Warrior_ZeroCdActive'/><SkillType value='ACTIVE'/>
        <OwnerClassType value='Warrior'/><SkillDetailInfo>
        <AttackNum value='1'/><MaxLevel value='5'/><AttackPowerRate value='450'/>
        <AttackPowerRatePerLevel value='45'/><ConsumeMp value='0.1'/><CoolTime value='0'/>
      </SkillDetailInfo></item>
      <item><Id value='Warrior_290Hit'/><SkillType value='ACTIVE'/>
        <OwnerClassType value='Warrior'/><SkillDetailInfo>
        <AttackNum value='290'/><MaxLevel value='5'/><AttackPowerRate value='120'/>
        <AttackPowerRatePerLevel value='10'/><ConsumeMp value='0.15'/><Cooldown value='18'/>
      </SkillDetailInfo></item>
      <item><Id value='Warrior_ProjOverflow'/><SkillType value='ACTIVE'/>
        <OwnerClassType value='Warrior'/><SkillDetailInfo>
        <AttackNum value='1'/><MaxLevel value='5'/><AttackPowerRate value='300'/>
        <AttackPowerRatePerLevel value='20'/><ConsumeMp value='0.1'/><Cooldown value='8'/>
      </SkillDetailInfo></item>
    </Skills></allm>"""
    proj_xml = """<allm><Projectiles>
      <item type='Allm::Projectile'><Id value='P_Overflow'/><Type value='ATTACK'/>
        <SkillIds value='Warrior_ProjOverflow'/><AttackPowerRate value='9000'/>
      </item>
      <item type='Allm::Projectile'><Id value='P_Imprinting_Ignored'/><Type value='ATTACK'/>
        <SkillIds value='Warrior_Normal_1'/><AttackPowerRate value='99000'/>
      </item>
    </Projectiles></allm>"""
    (db / "SkillList.xml").write_text(skill_manifest, encoding="utf-8")
    (db / "ProjectileList.xml").write_text(proj_manifest, encoding="utf-8")
    (db / "Skill/TestSkills.xml").write_bytes(b"\xff\xfe" + skills_xml.encode("utf-16le"))
    (db / "Projectile/TestProj.xml").write_text(proj_xml, encoding="utf-8")


class L115SkillGuardrailAuditTest(unittest.TestCase):
    def test_source_contracts_extract_expected_server_gaps(self) -> None:
        contracts = audit.audit_source_contracts(SERVER_SOURCE)
        self.assertEqual(contracts.max_attack_num, 256)
        self.assertFalse(contracts.has_power_upper_bound)
        self.assertTrue(contracts.allows_zero_cooldown)
        self.assertTrue(contracts.silently_drops_over_cap)
        self.assertEqual(contracts.max_projectile_rate, 100_000.0)
        self.assertEqual(contracts.global_cooldown_nanos, 150_000_000)
        self.assertEqual(contracts.max_global_lock_nanos, 500_000_000)
        self.assertAlmostEqual(contracts.theoretical_zero_cd_cps(), 6.67, places=2)
        self.assertEqual(contracts.fallback_no_projectile_scale, 1.0)
        self.assertTrue(contracts.fallback_mismatch_splits_by_hits)

        gap_ids = {gap["gap_id"] for gap in contracts.gaps}
        self.assertEqual(
            gap_ids,
            {
                "missing_power_rate_upper_bound",
                "allows_zero_cooldown_active",
                "attack_num_cap_truncates_290_hit",
                "excessive_projectile_rate_cap",
                "multihit_fallback_semantic_split",
            },
        )

    def test_synthetic_five_category_injection_has_full_detection_and_zero_fp(self) -> None:
        contracts = audit.audit_source_contracts(SERVER_SOURCE)
        suite = audit.run_synthetic_injection_suite(contracts)
        self.assertEqual(suite["baseline_false_positives"], 0)
        self.assertEqual(suite["injected_cases"], 5)
        self.assertEqual(suite["detected_cases"], 5)
        self.assertEqual(suite["detection_rate"], 1.0)

        by_case = {entry["case"]: entry for entry in suite["cases"]}
        self.assertTrue(by_case["x10_missing_division"]["detected"])
        self.assertTrue(by_case["zero_cooldown_active"]["detected"])
        self.assertTrue(by_case["multihit_count_doubled"]["detected"])
        self.assertTrue(by_case["attack_num_290_over_cap"]["detected"])
        self.assertTrue(by_case["projectile_rate_overflow"]["detected"])

        double_finding = by_case["multihit_count_doubled"]["matched_findings"][0]
        self.assertTrue(double_finding["suspected_doubled_hits"])
        self.assertEqual(double_finding["jump_factor_if_toggled"], 8)

        zero_cd_finding = by_case["zero_cooldown_active"]["matched_findings"][0]
        self.assertAlmostEqual(zero_cd_finding["theoretical_peak_casts_per_sec"], 6.67, places=2)

    def test_dual_threshold_protects_legitimate_ex_and_catches_x10_outlier(self) -> None:
        contracts = audit.audit_source_contracts(SERVER_SOURCE)
        baseline = audit.build_baseline_skills()
        ex_skill = next(s for s in baseline if s.skill_id == "Warrior_EX_Bladestorm")
        self.assertGreater(ex_skill.max_level_base_rate(), 50.0)

        clean_res = audit.audit_skills(baseline, contracts)
        self.assertEqual(clean_res["finding_count"], 0)

        injected = audit.SkillRecord("Warrior_X10_Bug", "Warrior", 1, 10, 12000.0, 1200.0, 0.1, 8.0)
        dirty_res = audit.audit_skills(baseline + [injected], contracts)
        flagged = [f for f in dirty_res["findings"] if f["category"] == "multiplier_overflow"]
        self.assertEqual(len(flagged), 1)
        self.assertEqual(flagged[0]["skill_id"], "Warrior_X10_Bug")
        self.assertGreaterEqual(flagged[0]["class_z_score"], 3.0)

    def test_no_projectile_multihit_reports_hits_fold_jump(self) -> None:
        contracts = audit.audit_source_contracts(SERVER_SOURCE)
        skill = audit.SkillRecord("Rogue_FiveSlash", "Rogue", 5, 5, 200.0, 20.0, 0.1, 6.0)
        res = audit.audit_skills([skill], contracts)
        jumps = [f for f in res["findings"] if f["category"] == "multihit_fallback_jump"]
        self.assertEqual(len(jumps), 1)
        self.assertEqual(jumps[0]["fallback_mode"], "no_projectile_fallback_1x_per_hit")
        self.assertEqual(jumps[0]["jump_factor_if_toggled"], 5)

    def test_xml_resource_root_manifest_utf16le_and_risk_detection(self) -> None:
        contracts = audit.audit_source_contracts(SERVER_SOURCE)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_manifest_fixture(root)
            loaded = audit.load_xml_skills(root, contracts)
            self.assertEqual(len(loaded), 4)
            res = audit.audit_skills(loaded, contracts)
            cats = {(f["skill_id"], f["category"]) for f in res["findings"]}
            self.assertIn(("Warrior_ZeroCdActive", "zero_cooldown_non_basic"), cats)
            self.assertIn(("Warrior_290Hit", "attack_num_over_cap"), cats)
            self.assertIn(("Warrior_290Hit", "multihit_fallback_jump"), cats)
            self.assertIn(("Warrior_ProjOverflow", "projectile_rate_overflow"), cats)
            self.assertNotIn(("Warrior_Normal_1", "zero_cooldown_non_basic"), cats)
            self.assertNotIn(("Warrior_Normal_1", "projectile_rate_overflow"), cats)

    def test_cli_offline_and_online_modes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_offline = Path(tmp) / "offline.json"
            rc = audit.main(["--server-source", str(SERVER_SOURCE), "--output", str(out_offline)])
            self.assertEqual(rc, 0)
            offline_data = json.loads(out_offline.read_text(encoding="utf-8"))
            self.assertEqual(offline_data["mode"], "offline_contract_and_synthetic")
            self.assertIsNone(offline_data["xml_audit"])
            self.assertTrue(offline_data["gate_passed"])

            db = Path(tmp) / "res/Common/Database/Skill"
            db.mkdir(parents=True)
            (db / "Legacy.xml").write_text(
                "<allm><Skills><item><Id value='Mage_Spam'/><SkillType value='ACTIVE'/>"
                "<OwnerClassType value='Mage'/><SkillDetailInfo><AttackNum value='1'/>"
                "<MaxLevel value='1'/><AttackPowerRate value='300'/><AttackPowerRatePerLevel value='0'/>"
                "<ConsumeMp value='0.05'/><Cooldown value='0'/></SkillDetailInfo></item></Skills></allm>",
                encoding="utf-8",
            )
            out_online = Path(tmp) / "online.json"
            rc_fail = audit.main([
                "--server-source",
                str(SERVER_SOURCE),
                "--resource-root",
                str(Path(tmp) / "res"),
                "--output",
                str(out_online),
                "--fail-on-findings",
            ])
            self.assertEqual(rc_fail, 2)
            online_data = json.loads(out_online.read_text(encoding="utf-8"))
            self.assertEqual(online_data["mode"], "source_contract_xml_and_synthetic")
            self.assertEqual(online_data["xml_audit"]["finding_count"], 1)


if __name__ == "__main__":
    unittest.main()
