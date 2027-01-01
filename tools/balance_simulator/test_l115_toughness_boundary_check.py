# 【模块职责】L115 破霸体公式、状态机环绕/换阶段与四项边界审计的单元测试。
# 【上游入口与下游输出】验证 l115_toughness_boundary_check 与 l115_toughness_model 对齐服务端契约。
# 【线程模型与不变量】所有测试使用独立内存夹具与临时目录，不修改仓库存量文件。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 pytest -v tools/balance_simulator/test_l115_toughness_boundary_check.py。

from __future__ import annotations

import math
from pathlib import Path
import sys

import pytest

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
    if not math.isfinite(amount) or amount <= 0.0:
        return 0.0
    if armor > 0.0:
        amount = max(0.1, amount - armor)
    if ignored > 0.0 and amount <= ignored:
        amount = 0.0
    if cap > 0.0:
        amount = min(amount, cap)
    return amount * crash


def test_native_loss_240_vectors_match_server_formula() -> None:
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
            assert actual == 0.0
        else:
            assert abs(actual - expected) / abs(expected) < 1e-4


def test_native_multi_element_and_fallback_vectors() -> None:
    """覆盖空属性、多元素免疫及非原生回退倍率向量。"""
    blank_hit = ToughnessHit(1, 0, 1.0, 50.0, "   ", "", HitType.BASIC)
    assert native_loss({}, blank_hit) == pytest.approx(100.0, rel=1e-4)

    fire_immune = {"TG_ElementalDmgRate_FIRE": "0.0"}
    assert native_loss(fire_immune, ToughnessHit(2, 0, 1.0, 50.0, "FIRE ICE", "NONE", HitType.SKILL)) == 0.0
    assert native_loss(fire_immune, ToughnessHit(3, 0, 1.0, 50.0, "ICE FIRE", "NONE", HitType.SKILL)) == 0.0

    tuning = FeedbackTuning(crash=3.25, grab=1.5, ex=4.5)
    assert fallback_loss(tuning, ToughnessHit(4, 0, 0.1, 12.0, hit_type=HitType.CRASH)) == pytest.approx(39.0, rel=1e-4)
    assert fallback_loss(tuning, ToughnessHit(5, 0, 0.1, 12.0, hit_type=HitType.GRAB)) == pytest.approx(18.0, rel=1e-4)
    assert fallback_loss(tuning, ToughnessHit(6, 0, 0.1, 12.0, hit_type=HitType.EX)) == pytest.approx(54.0, rel=1e-4)
    assert fallback_loss(tuning, ToughnessHit(7, 0, 0.1, 12.0, hit_type=HitType.SKILL)) == pytest.approx(12.0, rel=1e-4)


@pytest.mark.parametrize(
    "bad_values,bad_hits",
    [
        ({"MaxToughnessGauge": "NaN"}, ()),
        ({"TG_SetArmor": "Infinity"}, ()),
        ({"TG_ElementalDmgRate_FIRE": "-Infinity"}, ()),
        ({"Difficult_HELL_TgOff_ResetTimeRate": "NaN"}, ()),
        ({}, (ToughnessHit(1, 0, float("nan"), 100.0),)),
        ({}, (ToughnessHit(1, 0, 1.0, float("inf")),)),
        ({"TG_ElementalDmgRate_FIRE": "1e308"}, (ToughnessHit(1, 0, 10.0, 100.0, element="FIRE"),)),
    ],
)
def test_audit_non_finite_injection_100_percent_detection(bad_values, bad_hits) -> None:
    """境界审计 1：NaN/Inf 注入与乘法溢出必须 100% 检出。"""
    issues = audit_non_finite_injection(bad_values, bad_hits)
    assert any(item.code == "TOUGHNESS_NON_FINITE" for item in issues)
    report = run_boundary_audit(bad_values, hits=bad_hits)
    assert not report.ok
    assert any(item.code == "TOUGHNESS_NON_FINITE" for item in report.issues)


def test_audit_negative_rate_armor_inversion_100_percent_detection() -> None:
    """边界审计 2：PR #788 早退后负倍率扣韧为 0.0，仍检出配置告警并标注旧版护甲反演风险。"""
    values = {
        "TG_SetArmor": "20",
        "TG_ElementalDmgRate_FIRE": "-1.5",
        "TG_PhysicalDmgRate_SMASH": "-2.0",
    }
    fire_hit = ToughnessHit(1, 0, 1.0, 100.0, element="FIRE", physical="NONE", hit_type=HitType.SKILL)
    # 对齐 PR #788 ToughnessDamageFormula.nativeLoss：负倍率在护甲扣减前早退返回 0.0
    assert native_loss(values, fire_hit) == 0.0

    issues = audit_negative_rate_inversion(values, [fire_hit])
    codes = {item.code for item in issues}
    assert "NEGATIVE_RATE_CONFIG" in codes
    assert "NEGATIVE_RATE_ARMOR_INVERSION" in codes
    cfg = [item for item in issues if item.code == "NEGATIVE_RATE_CONFIG"]
    assert all(item.severity == "ERROR" for item in cfg)
    inv = [item for item in issues if item.code == "NEGATIVE_RATE_ARMOR_INVERSION"]
    assert len(inv) == 3
    assert all(item.severity == "WARNING" for item in inv)
    assert all(item.details["actual_loss"] == 0.0 for item in inv)
    assert all(item.details["legacy_inverted_loss"] == pytest.approx(0.1) for item in inv)
    assert all(item.details["server_guarded"] is True for item in inv)

    # 正常正倍率应零告警
    clean_values = {"TG_SetArmor": "20", "TG_ElementalDmgRate_FIRE": "1.2", "TG_PhysicalDmgRate_SMASH": "0.8"}
    assert audit_negative_rate_inversion(clean_values, [fire_hit]) == []


def test_native_loss_early_return_and_positive_armor_floor() -> None:
    """验证 PR #788 非正/非有限早退以及正倍率下的护甲保底 0.1、忽略阈值、上限与 CRASH 乘区。"""
    neg_values = {"TG_ElementalDmgRate_FIRE": "-1.0", "TG_SetArmor": "10.0"}
    fire_hit = ToughnessHit(1, 0, 1.0, 100.0, element="FIRE", physical="NONE", hit_type=HitType.SKILL)
    assert native_loss(neg_values, fire_hit) == 0.0

    zero_rate_values = {"TG_ElementalDmgRate_FIRE": "0.0", "TG_SetArmor": "10.0"}
    assert native_loss(zero_rate_values, fire_hit) == 0.0

    armor_only = {"TG_SetArmor": "10.0"}
    assert native_loss(armor_only, ToughnessHit(2, 0, 0.0, 100.0, element="FIRE")) == 0.0
    assert native_loss(armor_only, ToughnessHit(3, 0, -0.5, 100.0, element="FIRE")) == 0.0
    assert native_loss(armor_only, ToughnessHit(4, 0, float("nan"), 100.0, element="FIRE")) == 0.0
    assert native_loss(armor_only, ToughnessHit(5, 0, float("inf"), 100.0, element="FIRE")) == 0.0
    assert native_loss({"TG_ElementalDmgRate_FIRE": "1e308", "TG_SetArmor": "10.0"}, ToughnessHit(6, 0, 10.0, 100.0, element="FIRE")) == 0.0

    # 正倍率下 0 < amount <= armor 仍走 max(0.1, amount - armor) 返回 0.1
    small_positive = ToughnessHit(7, 0, 0.05, 100.0, element="FIRE", hit_type=HitType.SKILL)
    assert native_loss({"TG_ElementalDmgRate_FIRE": "1.0", "TG_SetArmor": "10.0"}, small_positive) == pytest.approx(0.1)

    # 忽略阈值、上限与 CRASH 乘区保持不变
    assert native_loss({"TG_SetArmor": "10.0", "TG_SetIgnoreLessDmg": "0.1"}, small_positive) == 0.0
    crash_hit = ToughnessHit(8, 0, 1.0, 100.0, element="FIRE", hit_type=HitType.CRASH)
    crash_values = {"TG_SetArmor": "10.0", "TG_SetMaxDmg": "50.0", "TG_SuperArmorCrashRate": "2.0"}
    assert native_loss(crash_values, crash_hit) == pytest.approx(100.0)


@pytest.mark.parametrize(
    "values,difficulty",
    [
        ({"TG_Off_ResetTime": "80", "Difficult_HELL_TgOff_ResetTimeRate": "1.6"}, "HELL"),
        ({"TG_Off_ResetTime": "15", "Difficult_HERO_TgOff_ResetTimeRate": "0"}, "HERO"),
        ({"TG_Off_ResetTime": "15", "Difficult_MASTER_TgOff_ResetTimeRate": "-0.5"}, "MASTER"),
        ({"TG_Off_ResetTime": "15", "TG_UnhitableTime": "120.5"}, "NORMAL"),
        ({"TG_Off_ResetTime": "15", "TG_UnhitableTime": "-0.1"}, "NORMAL"),
    ],
)
def test_audit_spawn_reset_duration_out_of_range(values, difficulty) -> None:
    """边界审计 3：刷怪期难度缩放重置时长越出 (0, 120] 或免疫时长越出 [0, 120] 必须 100% 检出。"""
    issues = audit_spawn_reset_duration(values, difficulty=difficulty)
    assert any(item.code == "RESET_DURATION_OUT_OF_RANGE" for item in issues)

    # 同时验证复刻状态机 register() 会抛出 ValueError（对应 Java IllegalArgumentException）
    engine = ToughnessEngineModel()
    with pytest.raises(ValueError):
        engine.register(101, 5000.0, "BOSS", {"UseThoughnessGauge": "true", "MaxToughnessGauge": "1000", **values}, difficulty)


def test_audit_spawn_reset_duration_valid_boundaries() -> None:
    """合法边界值（120.0s 重置、0.0s 与 120.0s 免疫）应通过校验。"""
    valid = {
        "TG_Off_ResetTime": "60",
        "Difficult_HELL_TgOff_ResetTimeRate": "2.0",
        "TG_UnhitableTime": "0",
    }
    assert audit_spawn_reset_duration(valid, difficulty="HELL") == []
    valid_max_imm = {"TG_Off_ResetTime": "15", "TG_UnhitableTime": "120"}
    assert audit_spawn_reset_duration(valid_max_imm, difficulty="NORMAL") == []


def test_audit_back_attack_basic_dedup_window_consumption() -> None:
    """边界审计 4：背击忽略普攻与零扣韧普攻误耗 100ms 去重窗必须 100% 检出（含环绕）。"""
    values = {"TG_IgnoreBackAtkDmg": "true", "TG_Off_ResetTime": "5", "TG_UnhitableTime": "1"}
    t0 = 5_000_000_000
    back_basic = ToughnessHit(0, 0, 1.0, 100.0, hit_type=HitType.BASIC, server_back_attack=True, issued_as_basic=True)
    front_basic = ToughnessHit(0, 0, 1.0, 100.0, hit_type=HitType.BASIC, server_back_attack=False, issued_as_basic=True)

    # 50ms 后正面合法普攻被服务端提前占位误拒
    issues = audit_back_attack_basic_dedup(values, [(t0, back_basic), (t0 + 50_000_000, front_basic)])
    assert len(issues) == 1
    assert issues[0].code == "BACK_ATK_CONSUMES_BASIC_WINDOW"
    assert issues[0].details["gap_ms"] == pytest.approx(50.0)

    # 恰好 100ms 边界后不再误拒
    assert audit_back_attack_basic_dedup(values, [(t0, back_basic), (t0 + BASIC_MIN_INTERVAL_NANOS, front_basic)]) == []

    # 零扣韧普攻（被 TG_SetIgnoreLessDmg 过滤）后 30ms 的有效普攻同样应被检出
    zero_values = {"TG_SetIgnoreLessDmg": "150", "TG_Off_ResetTime": "5", "TG_UnhitableTime": "1"}
    weak_basic = ToughnessHit(0, 0, 1.0, 100.0, hit_type=HitType.BASIC, issued_as_basic=True)
    strong_basic = ToughnessHit(0, 0, 2.0, 200.0, hit_type=HitType.BASIC, issued_as_basic=True)
    zero_issues = audit_back_attack_basic_dedup(zero_values, [(t0, weak_basic), (t0 + 30_000_000, strong_basic)])
    assert len(zero_issues) == 1
    assert zero_issues[0].code == "BACK_ATK_CONSUMES_BASIC_WINDOW"

    # 64 位整数环绕跨界测试
    wrap_t0 = INT64_MAX - 20_000_000
    wrap_t1 = i64_add(wrap_t0, 50_000_000)
    assert wrap_t1 < 0
    wrap_issues = audit_back_attack_basic_dedup(values, [(wrap_t0, back_basic), (wrap_t1, front_basic)])
    assert len(wrap_issues) == 1
    assert wrap_issues[0].details["gap_ms"] == pytest.approx(50.0)


def test_state_machine_int64_wraparound_and_phase_reset() -> None:
    """复刻 ToughnessRegression.wraparound，验证 INT64_MAX 跨界与 Boss 换阶段 phase() 重置。"""
    policy = ToughnessPolicy(
        vulnerable_multiplier=1.15,
        fallback_break_nanos=1500,
        immunity_nanos=1000,
    )
    engine = ToughnessEngineModel(policy)
    engine.add(12, 200.0, True, {}, 0)
    t0 = INT64_MAX - 500
    assert engine.hit(12, ToughnessHit(1, 0, 1.0, 5.0, "Fire", "Smash", HitType.BASIC), t0 - 10)
    assert engine.hit(12, ToughnessHit(2, 0, 1.0, 5.0, "Fire", "Smash", HitType.CRASH), t0)

    break_until = i64_add(t0, 1500)
    immune_until = i64_add(break_until, 1000)
    assert break_until < 0
    assert engine.snapshot(12, i64_sub(break_until, 1)).broken
    snap_rec = engine.snapshot(12, break_until)
    assert not snap_rec.broken and snap_rec.current == 200.0 and snap_rec.damage_multiplier == 1.0
    assert not engine.hit(12, ToughnessHit(3, 0, 1.0, 5.0, "Fire", "Smash", HitType.BASIC), i64_sub(immune_until, 1))
    assert engine.hit(12, ToughnessHit(3, 0, 1.0, 5.0, "Fire", "Smash", HitType.BASIC), immune_until)

    # Boss 换阶段 phase() 跨环绕重置韧性与免疫窗口
    phase_ts = INT64_MAX - 100
    engine.phase(12, phase_ts)
    assert engine.snapshot(12, phase_ts).current == 200.0
    assert not engine.hit(12, ToughnessHit(4, 0, 1.0, 5.0, "Fire", "Smash", HitType.BASIC), i64_add(phase_ts, 999))
    assert engine.hit(12, ToughnessHit(4, 0, 1.0, 5.0, "Fire", "Smash", HitType.BASIC), i64_add(phase_ts, 1000))

    # 验证普攻验证器跨环绕
    validator = HitFeedbackValidatorModel()
    w0 = INT64_MAX - 20_000_000
    assert validator.claim_basic(9, w0)
    assert not validator.claim_basic(9, i64_add(w0, BASIC_MIN_INTERVAL_NANOS - 1))
    assert validator.claim_basic(9, i64_add(w0, BASIC_MIN_INTERVAL_NANOS))


def test_60s_cycle_window_accounting_with_wraparound_and_phase() -> None:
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
    assert normal_stats["breaks"] == 6
    assert normal_stats["broken_nanos"] == 27 * sec
    assert normal_stats["immune_nanos"] == 12 * sec
    assert normal_stats["armored_nanos"] == 33 * sec
    assert math.isclose(normal_stats["broken_ratio"], 27 / 60, rel_tol=1e-9)
    assert wrap_stats == normal_stats


def test_live_xml_parsing_and_cli(tmp_path: Path) -> None:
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
    xml_file = tmp_path / "npc_sample.xml"
    xml_file.write_text(xml_content, encoding="utf-8")

    parsed = load_npc_statuses_from_xml(xml_file)
    assert set(parsed.keys()) == {"Boss_Clean", "Boss_Broken"}

    reports = audit_xml_file(xml_file, difficulty="HELL")
    assert reports["Boss_Clean"].ok
    assert not reports["Boss_Broken"].ok
    broken_codes = {item.code for item in reports["Boss_Broken"].issues}
    assert "NEGATIVE_RATE_ARMOR_INVERSION" in broken_codes
    assert "RESET_DURATION_OUT_OF_RANGE" in broken_codes

    assert main(["--xml", str(xml_file), "--difficulty", "HELL"]) == 1
