# 【模块职责】验证 L115 32 职业覆盖、双路径伤害/破韧公式精度、5 类畸变 100% 检出与双模式性能。
# 【上游入口与下游输出】由 unittest 执行；调用 l115_class_dps_matrix 与内部模块，零写仓库源码。
# 【线程模型与不变量】所有输出写入临时目录；断言公式相对误差 < 1e-4、检出率 100% 且耗时 <= 6s。
# 【安全修改指南】不得删减断言或放宽误差上限；新增公式路径或畸变类别须同步补充对应测试方法。

"""Automated acceptance test suite for the L115 32-class DPS/toughness balance simulator."""

from __future__ import annotations

import json
import math
from pathlib import Path
import sys
import tempfile
import time
import unittest


SIM_DIR = Path(__file__).resolve().parent
if str(SIM_DIR) not in sys.path:
    sys.path.insert(0, str(SIM_DIR))

from l115_anomaly_detector import ANOMALY_KINDS, run_injection_self_test  # noqa: E402
from l115_class_dps_matrix import DEFAULT_BASELINE, execute_simulator  # noqa: E402
from l115_formulas import (  # noqa: E402
    Actor,
    Attack,
    FormulaTables,
    PHASE4_PROFILE,
    VANILLA_PROFILE,
    roll_damage,
    zenith_growth_at,
)
from l115_toughness import ToughnessState, toughness_native_loss  # noqa: E402
from l115_simulator import SkillSpec, load_baseline_json, simulate_rotation_60s  # noqa: E402


class TestL115ClassDpsMatrix(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.baseline = load_baseline_json(DEFAULT_BASELINE)
        cls.tables = FormulaTables.from_baseline(cls.baseline)

    def test_all_32_classes_and_12_root_classes_covered(self) -> None:
        classes = self.baseline["classes"]
        self.assertEqual(len(classes), 32)
        ids = [c["class_id"] for c in classes]
        self.assertEqual(len(set(ids)), 32)
        roots = {c["root_class"] for c in classes}
        self.assertEqual(len(roots), 12)
        for item in classes:
            self.assertTrue(item["display_name_zh"], f"Missing ZH name for {item['class_id']}")
            self.assertGreaterEqual(len(item["skills"]), 4)

    def test_zenith_growth_anchors_at_30_50_70(self) -> None:
        expected = {30: (971, 12606), 50: (3103, 37843), 70: (14500, 168000)}
        for lv, (exp_atk, exp_hp) in expected.items():
            atk, hp = zenith_growth_at(lv)
            self.assertEqual(atk, exp_atk)
            self.assertEqual(hp, exp_hp)
            anchor = self.baseline["level_anchors"][str(lv)]
            self.assertEqual(anchor["zenith_base_attack"], exp_atk)
            self.assertEqual(anchor["zenith_base_hp"], exp_hp)

    def test_golden_vectors_relative_error_below_1e_4(self) -> None:
        vectors = self.baseline["golden_vectors"]
        self.assertGreaterEqual(len(vectors), 5)
        for vec in vectors:
            formula = vec["formula"]
            if formula == "toughness_native":
                got = toughness_native_loss(
                    vec["values"],
                    vec["skill_rate"],
                    vec["element"],
                    vec["physical"],
                    vec["hit_type"],
                )
                exp = float(vec["expected_loss"])
                rel_err = abs(got - exp) / max(1.0, abs(exp))
                self.assertLess(rel_err, 1e-4, f"Vector {vec['id']} rel_err={rel_err}")
                continue
            actor = Actor(**vec["actor"])
            target = Actor(**vec["target"])
            attack = Attack(**vec["attack"])
            profile = VANILLA_PROFILE if formula == "vanilla" else PHASE4_PROFILE
            use_zenith = formula == "zenith"
            res = roll_damage(
                self.tables, profile, use_zenith, actor, target, attack,
                vec["spread_draw"], vec["critical_draw"],
            )
            exp = float(vec["expected_amount"])
            rel_err = abs(res.amount - exp) / max(1.0, abs(exp))
            self.assertLess(rel_err, 1e-4, f"Vector {vec['id']} got={res.amount} exp={exp}")
            self.assertEqual(res.critical, vec["expected_critical"])

    def test_five_anomaly_injections_100_percent_detected(self) -> None:
        result = run_injection_self_test()
        self.assertEqual(result["total_injected"], len(ANOMALY_KINDS))
        self.assertEqual(result["total_detected"], 5)
        self.assertAlmostEqual(result["detection_rate"], 1.0, places=9)
        self.assertEqual(result["clean_false_positives"], 0)
        for case in result["cases"]:
            self.assertTrue(case["detected"], f"Missed anomaly {case['injected_kind']}")

    def test_edge_cases_nonfinite_negative_armor_zero_cd_and_toughness_window(self) -> None:
        with self.assertRaises(ValueError):
            Attack(power_rate=float("nan"))
        with self.assertRaises(ValueError):
            Attack(power_rate=float("inf"))
        actor = Actor(70, True, "PLAYER", {"AttackPower": 10000.0, "CriticalRating": 500.0})
        neg_target = Actor(70, False, "BOSS", {"Armor": -2000.0})
        zero_target = Actor(70, False, "BOSS", {"Armor": 0.0})
        d_neg = roll_damage(self.tables, PHASE4_PROFILE, True, actor, neg_target, Attack(2.0), 0.5, 0.99)
        d_zero = roll_damage(self.tables, PHASE4_PROFILE, True, actor, zero_target, Attack(2.0), 0.5, 0.99)
        self.assertEqual(d_neg.amount, d_zero.amount)

        zero_cd_skill = [SkillSpec("ZeroCD", 2.0, 0.0, 1, 0.0, 0.0, "Fire", "Slash", "SKILL", False, 1)]
        sim = simulate_rotation_60s(self.tables, PHASE4_PROFILE, True, actor, zero_target, zero_cd_skill, None)
        self.assertEqual(int(sim["total_casts"]), 60_000 // 150)

        tg = ToughnessState(max_gauge=100.0, native_gauge=False, profile=PHASE4_PROFILE)
        self.assertEqual(tg.apply_hit(0, 1.0, 120.0, "SKILL"), 100.0)
        self.assertTrue(tg.broken)
        self.assertEqual(tg.apply_hit(500, 1.0, 50.0, "SKILL"), 0.0)
        self.assertEqual(tg.apply_hit(1600, 1.0, 50.0, "SKILL"), 0.0)
        self.assertGreater(tg.apply_hit(2600, 1.0, 50.0, "SKILL"), 0.0)
        self.assertEqual(tg.apply_hit(2700, float("nan"), 50.0, "SKILL"), 0.0)

    def test_toughness_native_loss_early_return_and_positive_behavior(self) -> None:
        self.assertEqual(
            toughness_native_loss(
                {"TG_ElementalDmgRate_FIRE": -1.0, "TG_SetArmor": 10.0},
                1.0,
                "FIRE",
                "NONE",
                "SKILL",
            ),
            0.0,
        )
        self.assertEqual(
            toughness_native_loss(
                {"TG_ElementalDmgRate_FIRE": 0.0, "TG_SetArmor": 10.0},
                1.0,
                "FIRE",
                "NONE",
                "SKILL",
            ),
            0.0,
        )
        self.assertEqual(
            toughness_native_loss({"TG_SetArmor": 10.0}, 0.0, "FIRE", "NONE", "SKILL"),
            0.0,
        )
        self.assertEqual(
            toughness_native_loss(
                {"TG_ElementalDmgRate_FIRE": float("nan"), "TG_SetArmor": 10.0},
                1.0,
                "FIRE",
                "NONE",
                "SKILL",
            ),
            0.0,
        )
        self.assertEqual(
            toughness_native_loss(
                {"TG_ElementalDmgRate_FIRE": 1e308, "TG_SetArmor": 10.0},
                10.0,
                "FIRE",
                "NONE",
                "SKILL",
            ),
            0.0,
        )
        with self.assertRaises(ValueError):
            toughness_native_loss({"TG_SetArmor": 10.0}, float("nan"), "FIRE", "NONE", "SKILL")
        with self.assertRaises(ValueError):
            toughness_native_loss({"TG_SetArmor": 10.0}, float("inf"), "FIRE", "NONE", "SKILL")

        # Positive rate with 0 < amount <= armor keeps max(0.1, amount - armor) == 0.1
        self.assertAlmostEqual(
            toughness_native_loss(
                {"TG_ElementalDmgRate_FIRE": 1.0, "TG_SetArmor": 10.0},
                0.05,
                "FIRE",
                "NONE",
                "SKILL",
            ),
            0.1,
            places=9,
        )
        # Ignore threshold, max cap, and CRASH multiplier remain unchanged
        self.assertEqual(
            toughness_native_loss(
                {"TG_SetArmor": 10.0, "TG_SetIgnoreLessDmg": 0.1},
                0.05,
                "FIRE",
                "NONE",
                "SKILL",
            ),
            0.0,
        )
        self.assertAlmostEqual(
            toughness_native_loss(
                {"TG_SetArmor": 10.0, "TG_SetMaxDmg": 50.0, "TG_SuperArmorCrashRate": 2.0},
                1.0,
                "FIRE",
                "NONE",
                "CRASH",
            ),
            100.0,
            places=9,
        )

    def test_end_to_end_offline_mode_artifacts_and_runtime_budget(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = Path(tmp)
            t0 = time.perf_counter()
            report = execute_simulator(output_dir=out_dir, formula="zenith", levels=(30, 50, 70))
            elapsed = time.perf_counter() - t0
            self.assertLessEqual(elapsed, 6.0, f"Runtime {elapsed:.3f}s exceeded 6.0s budget")
            self.assertEqual(report["metadata"]["input_mode"], "offline_baseline")
            self.assertFalse(report["metadata"]["private_xml_available"])
            self.assertEqual(report["metadata"]["class_count"], 32)
            self.assertEqual(report["metadata"]["root_class_count"], 12)
            self.assertEqual(report["live_anomaly_count"], 0)
            json_path = out_dir / "l115_class_dps_matrix.json"
            md_path = out_dir / "l115_class_dps_matrix.md"
            self.assertTrue(json_path.is_file())
            self.assertTrue(md_path.is_file())
            parsed = json.loads(json_path.read_text(encoding="utf-8"))
            self.assertEqual(len(parsed["classes"]), 32)
            for lv in ("30", "50", "70"):
                self.assertIn(lv, parsed["summary"]["by_level"])
            md_text = md_path.read_text(encoding="utf-8")
            self.assertIn("L115 全 32 职业 DPS / 破霸体平衡矩阵报告", md_text)
            self.assertIn("DOOMBLADE", md_text)
            self.assertIn("SIDECHARACTER5", md_text)

    def test_resource_root_readonly_xml_mode(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            db = root / "Common" / "Database"
            skill_dir = db / "Skill"
            skill_dir.mkdir(parents=True)
            (db / "SkillList.xml").write_text(
                '<?xml version="1.0" encoding="utf-8"?><Root><SkillList>'
                '<item type="resource" value="/Database/Skill/DoomBlade.xml|DOOMBLADE"/>'
                "</SkillList></Root>",
                encoding="utf-8",
            )
            (skill_dir / "DoomBlade.xml").write_text(
                '<?xml version="1.0" encoding="utf-8"?><Root><Skills><item>'
                '<Id value="DoomDownSlash"/><SkillType value="ACTIVE"/>'
                '<OwnerClassType value="DOOMBLADE"/><ElementalAttribute value="Dark"/>'
                '<PhysicalAttribute value="Slash"/><SkillDetailInfo>'
                '<AttackPowerRate value="4.8"/><AttackPowerRatePerLevel value="0.22"/>'
                '<AttackNum value="4"/><Cooldown value="7.5"/>'
                "</SkillDetailInfo></item></Skills></Root>",
                encoding="utf-8",
            )
            report = execute_simulator(resource_root=root, output_dir=None, levels=(70,))
            self.assertEqual(report["metadata"]["input_mode"], "resource_root_xml")
            self.assertTrue(report["metadata"]["private_xml_available"])
            self.assertEqual(report["metadata"]["parsed_skills"], 1)
            doom = next(c for c in report["classes"] if c["class_id"] == "DOOMBLADE")
            self.assertEqual(doom["levels"]["70"]["skill_source"], "xml")
            self.assertGreater(doom["levels"]["70"]["sustained_60s_dps"], 0.0)


if __name__ == "__main__":
    unittest.main()
