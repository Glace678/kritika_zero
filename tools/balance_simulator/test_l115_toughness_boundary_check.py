# 【模块职责】L115 破霸体公式、状态机环绕/换阶段与四项边界审计的单元测试。
# 【上游入口与下游输出】验证 l115_toughness_boundary_check 与 l115_toughness_model 对齐服务端契约。
# 【线程模型与不变量】所有测试使用独立内存夹具与临时目录，不修改仓库存量文件。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 -m unittest tools/balance_simulator/test_l115_toughness_boundary_check.py -v。

from __future__ import annotations

import math
from pathlib import Path
import sys
import tempfile
import unittest

SIM_DIR = Path(__file__).resolve().parent
if str(SIM_DIR) not in sys.path:
    sys.path.insert(0, str(SIM_DIR))

from l115_toughness_boundary_check import (  # noqa: E402
    BASIC_MIN_INTERVAL_NANOS,
    INT64_MAX,
    INT64_MIN,
    FeedbackTuning,
    HitFeedbackValidatorModel,
    HitType,
    ToughnessEngineModel,
    ToughnessHit,
    ToughnessPolicy,
    audit_back_attack_basic_dedup,
    audit_negative_rate_inversion,
    audit_non_finite_injection,
    audit_spawn_reset_duration,
    audit_xml_file,
    fallback_loss,
    i64_add,
    i64_sub,
    load_npc_statuses_from_xml,
    main,
    native_loss,
    run_boundary_audit,
)


def _reference_java_native_loss(
    rate: float,
    armor: float,
    ignored: float,
    cap: float,
    element: float,
    physical: float,
    crash: float,
) -> float:
    """独立对照 ToughnessDamageFormula.nativeLoss 运算顺序。"""
    amount = rate * 100.0 * element * physical
    if armor > 0.0:
        amount = max(0.1, amount - armor)
    if ignored > 0.0 and amount <= ignored:
        amount = 0.0
    if cap > 0.0:
        amount = min(amount, cap)
    return amount * crash


class TestL115ToughnessBoundaryCheck(unittest.TestCase):
    def _assert_rel_close(
        self,
        actual: float,
        expected: float,
        rel_tol: float = 1e-6,
        abs_tol: float = 1e-12,
    ) -> None:
        self.assertTrue(
            math.isclose(actual, expected, rel_tol=rel_tol, abs_tol=abs_tol),
            f"{actual!r} != {expected!r} (rel_tol={rel_tol}, abs_tol={abs_tol})",
        )

    def _assert_non_finite_detected(
        self,
        bad_values: dict[str, str],
        bad_hits: tuple[ToughnessHit, ...],
    ) -> None:
        issues = audit_non_finite_injection(bad_values, bad_hits)
        self.assertTrue(any(item.code == "TOUGHNESS_NON_FINITE" for item in issues))
        report = run_boundary_audit(bad_values, hits=bad_hits)
        self.assertFalse(report.ok)
        self.assertTrue(any(item.code == "TOUGHNESS_NON_FINITE" for item in report.issues))

    def _assert_spawn_reset_out_of_range(self, values: dict[str, str], difficulty: str) -> None:
        issues = audit_spawn_reset_duration(values, difficulty=difficulty)
        self.assertTrue(any(item.code == "RESET_DURATION_OUT_OF_RANGE" for item in issues))

        # 同时验证复刻状态机 register() 会抛出 ValueError（对应 Java IllegalArgumentException）
        engine = ToughnessEngineModel()
        with self.assertRaises(ValueError):
            engine.register(
                101,
                5000.0,
                "BOSS",
                {"UseThoughnessGauge": "true", "MaxToughnessGauge": "1000", **values},
                difficulty,
            )

    def test_native_loss_240_vectors_match_server_formula(self) -> None:
        """复刻 ToughnessRegression.vectors 的 240 组原生向量，相对误差 < 1e-4。"""
        for i in range(240):
            rate = (i % 12 + 1) * 0.25
            armor = float((i % 4) * 20)
            ignored = float((i % 5) * 15)
            cap = 0.0 if i % 3 == 0 else 125.0
            element = 1.2 if i % 2 == 0 else 0.8
            physical = 1.3 if i % 3 == 0 else 1.0
            crash = 2.0 if i % 7 == 0 else 1.0
            values = {
                "TG_SetArmor": str(armor),
                "TG_SetIgnoreLessDmg": str(ignored),
                "TG_SetMaxDmg": str(cap),
                "TG_ElementalDmgRate_FIRE": str(element),
                "TG_PhysicalDmgRate_SMASH": str(physical),
                "TG_SuperArmorCrashRate": str(crash),
            }
            hit = ToughnessHit(i + 1, 0, rate, 5.0, "Fire", "Smash", HitType.CRASH, False)
            actual = native_loss(values, hit)
            expected = _reference_java_native_loss(rate, armor, ignored, cap, element, physical, crash)
            if expected == 0.0:
                self.assertEqual(actual, 0.0)
            else:
                self.assertLess(abs(actual - expected) / abs(expected), 1e-4)

    def test_native_multi_element_and_fallback_vectors(self) -> None:
        """覆盖空属性、多元素免疫及非原生回退倍率向量。"""
        blank_hit = ToughnessHit(1, 0, 1.0, 50.0, "   ", "", HitType.BASIC)
        self._assert_rel_close(native_loss({}, blank_hit), 100.0, rel_tol=1e-4)

        fire_immune = {"TG_ElementalDmgRate_FIRE": "0.0"}
        self.assertEqual(
            native_loss(fire_immune, ToughnessHit(2, 0, 1.0, 50.0, "FIRE ICE", "NONE", HitType.SKILL)),
            0.0,
        )
        self.assertEqual(
            native_loss(fire_immune, ToughnessHit(3, 0, 1.0, 50.0, "ICE FIRE", "NONE", HitType.SKILL)),
            0.0,
        )

        tuning = FeedbackTuning(crash=3.25, grab=1.5, ex=4.5)
        self._assert_rel_close(
            fallback_loss(tuning, ToughnessHit(4, 0, 0.1, 12.0, hit_type=HitType.CRASH)),
            39.0,
            rel_tol=1e-4,
        )
        self._assert_rel_close(
            fallback_loss(tuning, ToughnessHit(5, 0, 0.1, 12.0, hit_type=HitType.GRAB)),
            18.0,
            rel_tol=1e-4,
        )
        self._assert_rel_close(
            fallback_loss(tuning, ToughnessHit(6, 0, 0.1, 12.0, hit_type=HitType.EX)),
            54.0,
            rel_tol=1e-4,
        )
        self._assert_rel_close(
            fallback_loss(tuning, ToughnessHit(7, 0, 0.1, 12.0, hit_type=HitType.SKILL)),
            12.0,
            rel_tol=1e-4,
        )

    def test_audit_non_finite_injection_max_toughness_nan(self) -> None:
        """边界审计 1：MaxToughnessGauge 为 NaN 必须 100% 检出。"""
        self._assert_non_finite_detected({"MaxToughnessGauge": "NaN"}, ())

    def test_audit_non_finite_injection_armor_infinity(self) -> None:
        """边界审计 1：TG_SetArmor 为 Infinity 必须 100% 检出。"""
        self._assert_non_finite_detected({"TG_SetArmor": "Infinity"}, ())

    def test_audit_non_finite_injection_elemental_neg_infinity(self) -> None:
        """边界审计 1：TG_ElementalDmgRate_FIRE 为 -Infinity 必须 100% 检出。"""
        self._assert_non_finite_detected({"TG_ElementalDmgRate_FIRE": "-Infinity"}, ())

    def test_audit_non_finite_injection_reset_rate_nan(self) -> None:
        """边界审计 1：Difficult_HELL_TgOff_ResetTimeRate 为 NaN 必须 100% 检出。"""
        self._assert_non_finite_detected({"Difficult_HELL_TgOff_ResetTimeRate": "NaN"}, ())

    def test_audit_non_finite_injection_hit_rate_nan(self) -> None:
        """边界审计 1：命中倍率 NaN 必须 100% 检出。"""
        self._assert_non_finite_detected({}, (ToughnessHit(1, 0, float("nan"), 100.0),))

    def test_audit_non_finite_injection_hit_damage_inf(self) -> None:
        """边界审计 1：命中伤害 Inf 必须 100% 检出。"""
        self._assert_non_finite_detected({}, (ToughnessHit(1, 0, 1.0, float("inf")),))

    def test_audit_non_finite_injection_multiply_overflow(self) -> None:
        """边界审计 1：乘法溢出必须 100% 检出。"""
        self._assert_non_finite_detected(
            {"TG_ElementalDmgRate_FIRE": "1e308"},
            (ToughnessHit(1, 0, 10.0, 100.0, element="FIRE"),),
        )

    def test_audit_negative_rate_armor_inversion_100_percent_detection(self) -> None:
        """边界审计 2：负元素/物理倍率在 TG_SetArmor > 0 时反转为 +0.1 必须 100% 检出。"""
        values = {
            "TG_SetArmor": "20",
            "TG_ElementalDmgRate_FIRE": "-1.5",
            "TG_PhysicalDmgRate_SMASH": "-2.0",
        }
        fire_hit = ToughnessHit(1, 0, 1.0, 100.0, element="FIRE", physical="NONE", hit_type=HitType.SKILL)
        # 复现服务端原生漏洞：-150 - 20 = -170，经 max(0.1, -170) 反转为 +0.1
        self._assert_rel_close(native_loss(values, fire_hit), 0.1, rel_tol=1e-9)

        issues = audit_negative_rate_inversion(values, [fire_hit])
        codes = {item.code for item in issues}
        self.assertIn("NEGATIVE_RATE_CONFIG", codes)
        self.assertIn("NEGATIVE_RATE_ARMOR_INVERSION", codes)
        inv = [item for item in issues if item.code == "NEGATIVE_RATE_ARMOR_INVERSION"]
        for item in inv:
            self._assert_rel_close(item.details["inverted_loss"], 0.1)

        # 正常正倍率应零告警
        clean_values = {"TG_SetArmor": "20", "TG_ElementalDmgRate_FIRE": "1.2", "TG_PhysicalDmgRate_SMASH": "0.8"}
        self.assertEqual(audit_negative_rate_inversion(clean_values, [fire_hit]), [])

    def test_audit_spawn_reset_duration_out_of_range_hell_over_120(self) -> None:
        """边界审计 3：HELL 难度缩放重置时长超过 120s 必须 100% 检出。"""
        self._assert_spawn_reset_out_of_range(
            {"TG_Off_ResetTime": "80", "Difficult_HELL_TgOff_ResetTimeRate": "1.6"},
            "HELL",
        )

    def test_audit_spawn_reset_duration_out_of_range_hero_zero(self) -> None:
        """边界审计 3：HERO 难度缩放重置时长为 0 必须 100% 检出。"""
        self._assert_spawn_reset_out_of_range(
            {"TG_Off_ResetTime": "15", "Difficult_HERO_TgOff_ResetTimeRate": "0"},
            "HERO",
        )

    def test_audit_spawn_reset_duration_out_of_range_master_negative(self) -> None:
        """边界审计 3：MASTER 难度缩放重置时长为负必须 100% 检出。"""
        self._assert_spawn_reset_out_of_range(
            {"TG_Off_ResetTime": "15", "Difficult_MASTER_TgOff_ResetTimeRate": "-0.5"},
            "MASTER",
        )

    def test_audit_spawn_reset_duration_out_of_range_unhitable_over_120(self) -> None:
        """边界审计 3：免疫时长超过 120s 必须 100% 检出。"""
        self._assert_spawn_reset_out_of_range(
            {"TG_Off_ResetTime": "15", "TG_UnhitableTime": "120.5"},
            "NORMAL",
        )

    def test_audit_spawn_reset_duration_out_of_range_unhitable_negative(self) -> None:
        """边界审计 3：免疫时长为负必须 100% 检出。"""
        self._assert_spawn_reset_out_of_range(
            {"TG_Off_ResetTime": "15", "TG_UnhitableTime": "-0.1"},
            "NORMAL",
        )

    def test_audit_spawn_reset_duration_valid_boundaries(self) -> None:
        """合法边界值（120.0s 重置、0.0s 与 120.0s 免疫）应通过校验。"""
        valid = {
            "TG_Off_ResetTime": "60",
            "Difficult_HELL_TgOff_ResetTimeRate": "2.0",
            "TG_UnhitableTime": "0",
        }
        self.assertEqual(audit_spawn_reset_duration(valid, difficulty="HELL"), [])
        valid_max_imm = {"TG_Off_ResetTime": "15", "TG_UnhitableTime": "120"}
        self.assertEqual(audit_spawn_reset_duration(valid_max_imm, difficulty="NORMAL"), [])

    def test_audit_back_attack_basic_dedup_window_consumption(self) -> None:
        """边界审计 4：背击忽略普攻与零扣韧普攻误耗 100ms 去重窗必须 100% 检出（含环绕）。"""
        values = {"TG_IgnoreBackAtkDmg": "true", "TG_Off_ResetTime": "5", "TG_UnhitableTime": "1"}
        t0 = 5_000_000_000
        back_basic = ToughnessHit(0, 0, 1.0, 100.0, hit_type=HitType.BASIC, server_back_attack=True, issued_as_basic=True)
        front_basic = ToughnessHit(0, 0, 1.0, 100.0, hit_type=HitType.BASIC, server_back_attack=False, issued_as_basic=True)

        # 50ms 后正面合法普攻被服务端提前占位误拒
        issues = audit_back_attack_basic_dedup(values, [(t0, back_basic), (t0 + 50_000_000, front_basic)])
        self.assertEqual(len(issues), 1)
        self.assertEqual(issues[0].code, "BACK_ATK_CONSUMES_BASIC_WINDOW")
        self._assert_rel_close(issues[0].details["gap_ms"], 50.0)

        # 恰好 100ms 边界后不再误拒
        self.assertEqual(
            audit_back_attack_basic_dedup(values, [(t0, back_basic), (t0 + BASIC_MIN_INTERVAL_NANOS, front_basic)]),
            [],
        )

        # 零扣韧普攻（被 TG_SetIgnoreLessDmg 过滤）后 30ms 的有效普攻同样应被检出
        zero_values = {"TG_SetIgnoreLessDmg": "150", "TG_Off_ResetTime": "5", "TG_UnhitableTime": "1"}
        weak_basic = ToughnessHit(0, 0, 1.0, 100.0, hit_type=HitType.BASIC, issued_as_basic=True)
        strong_basic = ToughnessHit(0, 0, 2.0, 200.0, hit_type=HitType.BASIC, issued_as_basic=True)
        zero_issues = audit_back_attack_basic_dedup(zero_values, [(t0, weak_basic), (t0 + 30_000_000, strong_basic)])
        self.assertEqual(len(zero_issues), 1)
        self.assertEqual(zero_issues[0].code, "BACK_ATK_CONSUMES_BASIC_WINDOW")

        # 64 位整数环绕跨界测试
        wrap_t0 = INT64_MAX - 20_000_000
        wrap_t1 = i64_add(wrap_t0, 50_000_000)
        self.assertLess(wrap_t1, 0)
        wrap_issues = audit_back_attack_basic_dedup(values, [(wrap_t0, back_basic), (wrap_t1, front_basic)])
        self.assertEqual(len(wrap_issues), 1)
        self._assert_rel_close(wrap_issues[0].details["gap_ms"], 50.0)

    def test_state_machine_int64_wraparound_and_phase_reset(self) -> None:
        """复刻 ToughnessRegression.wraparound，验证 INT64_MAX 跨界与 Boss 换阶段 phase() 重置。"""
        policy = ToughnessPolicy(
            vulnerable_multiplier=1.15,
            fallback_break_nanos=1500,
            immunity_nanos=1000,
        )
        engine = ToughnessEngineModel(policy)
        engine.add(12, 200.0, True, {}, 0)
        t0 = INT64_MAX - 500
        self.assertTrue(engine.hit(12, ToughnessHit(1, 0, 1.0, 5.0, "Fire", "Smash", HitType.BASIC), t0 - 10))
        self.assertTrue(engine.hit(12, ToughnessHit(2, 0, 1.0, 5.0, "Fire", "Smash", HitType.CRASH), t0))

        break_until = i64_add(t0, 1500)
        immune_until = i64_add(break_until, 1000)
        self.assertLess(break_until, 0)
        self.assertTrue(engine.snapshot(12, i64_sub(break_until, 1)).broken)
        snap_rec = engine.snapshot(12, break_until)
        self.assertFalse(snap_rec.broken)
        self.assertEqual(snap_rec.current, 200.0)
        self.assertEqual(snap_rec.damage_multiplier, 1.0)
        self.assertFalse(engine.hit(12, ToughnessHit(3, 0, 1.0, 5.0, "Fire", "Smash", HitType.BASIC), i64_sub(immune_until, 1)))
        self.assertTrue(engine.hit(12, ToughnessHit(3, 0, 1.0, 5.0, "Fire", "Smash", HitType.BASIC), immune_until))

        # Boss 换阶段 phase() 跨环绕重置韧性与免疫窗口
        phase_ts = INT64_MAX - 100
        engine.phase(12, phase_ts)
        self.assertEqual(engine.snapshot(12, phase_ts).current, 200.0)
        self.assertFalse(engine.hit(12, ToughnessHit(4, 0, 1.0, 5.0, "Fire", "Smash", HitType.BASIC), i64_add(phase_ts, 999)))
        self.assertTrue(engine.hit(12, ToughnessHit(4, 0, 1.0, 5.0, "Fire", "Smash", HitType.BASIC), i64_add(phase_ts, 1000)))

        # 验证普攻验证器跨环绕
        validator = HitFeedbackValidatorModel()
        w0 = INT64_MAX - 20_000_000
        self.assertTrue(validator.claim_basic(9, w0))
        self.assertFalse(validator.claim_basic(9, i64_add(w0, BASIC_MIN_INTERVAL_NANOS - 1)))
        self.assertTrue(validator.claim_basic(9, i64_add(w0, BASIC_MIN_INTERVAL_NANOS)))

    def test_60s_cycle_window_accounting_with_wraparound_and_phase(self) -> None:
        """验证 60 秒循环中破韧、免疫窗口及 Boss 换阶段统计，且在常规时钟与 INT64 环绕下完全一致。"""
        sec = 1_000_000_000
        duration = 60 * sec
        values = {"TG_Off_ResetTime": "5", "TG_UnhitableTime": "2"}
        # 每 10 秒一击瞬破（maximum=100, skill_rate=1.0 -> loss=100），并在 t=22s（破防期第 2 秒）触发换阶段
        offsets = [0, 10 * sec, 20 * sec, 30 * sec, 40 * sec, 50 * sec]
        phase_offsets = [22 * sec]

        def _run_from(start_ts: int) -> dict:
            engine = ToughnessEngineModel()
            engine.add(1, 100.0, True, values, start_ts)
            hits = [
                (i64_add(start_ts, off), ToughnessHit(idx + 1, 0, 1.0, 50.0, hit_type=HitType.SKILL))
                for idx, off in enumerate(offsets)
            ]
            phases = [i64_add(start_ts, off) for off in phase_offsets]
            return engine.simulate_cycle(1, start_ts, duration, hits, phases)

        normal_stats = _run_from(100 * sec)
        wrap_stats = _run_from(INT64_MAX - 15 * sec)

        # 预期：
        # t=0,10,30,40,50 -> 各 5s 破防 + 2s 免疫 = 25s 破防 + 10s 免疫
        # t=20 破防，t=22 换阶段提前结束破防 -> 2s 破防 + 2s 免疫（22..24）
        # 总计：6 次破防，broken_nanos = 27s，immune_nanos = 12s，armored_nanos = 33s
        self.assertEqual(normal_stats["breaks"], 6)
        self.assertEqual(normal_stats["broken_nanos"], 27 * sec)
        self.assertEqual(normal_stats["immune_nanos"], 12 * sec)
        self.assertEqual(normal_stats["armored_nanos"], 33 * sec)
        self.assertTrue(math.isclose(normal_stats["broken_ratio"], 27 / 60, rel_tol=1e-9))
        self.assertEqual(wrap_stats, normal_stats)

    def test_live_xml_parsing_and_cli(self) -> None:
        """验证实时 XML 解析与 CLI 批量审计。"""
        xml_content = """<?xml version="1.0" encoding="UTF-8"?>
<Root>
  <item type="AllM::Npc">
    <Id value="Boss_Clean"/>
    <DefaultStatus>
      <item><key value="UseThoughnessGauge"/><value value="true"/></item>
      <item><key value="MaxToughnessGauge"/><value value="3000"/></item>
      <item><key value="TG_Off_ResetTime"/><value value="15"/></item>
      <item><key value="TG_UnhitableTime"/><value value="2"/></item>
      <item><key value="TG_SetArmor"/><value value="10"/></item>
      <item><key value="TG_ElementalDmgRate_FIRE"/><value value="1.2"/></item>
    </DefaultStatus>
  </item>
  <item type="AllM::NamedNpc">
    <Id value="Boss_Broken"/>
    <DefaultStatus>
      <item><key value="TG_SetArmor"/><value value="20"/></item>
      <item><key value="TG_ElementalDmgRate_ICE"/><value value="-0.5"/></item>
      <item><key value="TG_Off_ResetTime"/><value value="90"/></item>
      <item><key value="Difficult_HELL_TgOff_ResetTimeRate"/><value value="1.5"/></item>
    </DefaultStatus>
  </item>
</Root>
"""
        with tempfile.TemporaryDirectory() as tmp_dir:
            xml_file = Path(tmp_dir) / "npc_sample.xml"
            xml_file.write_text(xml_content, encoding="utf-8")

            parsed = load_npc_statuses_from_xml(xml_file)
            self.assertEqual(set(parsed.keys()), {"Boss_Clean", "Boss_Broken"})

            reports = audit_xml_file(xml_file, difficulty="HELL")
            self.assertTrue(reports["Boss_Clean"].ok)
            self.assertFalse(reports["Boss_Broken"].ok)
            broken_codes = {item.code for item in reports["Boss_Broken"].issues}
            self.assertIn("NEGATIVE_RATE_ARMOR_INVERSION", broken_codes)
            self.assertIn("RESET_DURATION_OUT_OF_RANGE", broken_codes)

            self.assertEqual(main(["--xml", str(xml_file), "--difficulty", "HELL"]), 1)


if __name__ == "__main__":
    unittest.main()
