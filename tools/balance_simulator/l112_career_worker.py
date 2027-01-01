# 【模块职责】执行单分片 1->70 级镜像对偶蒙特卡洛仿真，忠实模拟经济、强化、疲劳与职业战力门槛。
# 【上游入口与下游输出】由 l112_career_sim 多进程分发调用；向主进程返回紧凑的 ShardAggregate。
# 【线程模型与不变量】无共享可变状态，内联 SplitMix64 步进；不保留单条轨迹数组，内存恒定 O(1)。
# 【安全修改指南】保持与 CareerMonteCarlo.java 相同的抽样与扣费顺序，改动后对比 1% 基线门禁。

from __future__ import annotations

from dataclasses import dataclass
from functools import lru_cache
from pathlib import Path
import random
import resource
import sys
from typing import Any

from l112_career_sources import (
    BASIS_POINTS,
    ESSENTIAL_SHOP_SHARE,
    TERMINAL_LEVEL,
    SimulationScenario,
    compute_class_combat_power,
)
from l112_career_stats import ShardAggregate, create_empty_aggregate
from l112_cliff_detector import (
    SimulationConfig as CliffConfig,
    load_route_profiles,
    simulate_trajectory,
)
from l112_splitmix64 import GOLDEN_GAMMA, MASK64, MIX_MUL_1, MIX_MUL_2

EPSILON = 1e-7
BP_MAX = BASIS_POINTS - 1
CLIFF_SEED_SALT = 0x517CC1B727220A95


@dataclass(frozen=True)
class PreparedBand:
    band: int
    clears: tuple[tuple[int, int, int, int, float, float, int, float, int], ...]
    loot_cutoff: int
    loot_pity: int
    salvage_gold: float
    salvage_stones: int
    fee_multiplier: float
    desired_elective: float
    enhance_steps: tuple[tuple[int, tuple[int, ...]], ...]
    power_passed: bool


@dataclass(frozen=True)
class ShardTask:
    shard_id: int
    class_name: str
    careers: int
    seed: int
    base_max: int
    vip_bonus: int
    max_days: int
    prepared_bands: tuple[PreparedBand, ...]
    hist_cfg: dict[str, Any]
    cliff_samples: int = 0
    gold_mult_by_level: tuple[tuple[int, float], ...] = ()
    route_tsv: str = ""


def prepare_bands_for_class(
    scenario: SimulationScenario,
    class_name: str,
    band_costs: list[int],
    power_thresholds: list[float] | None = None,
    gold_mult_by_level: dict[int, float] | None = None,
) -> tuple[PreparedBand, ...]:
    """Pre-unpack band route & class combat power checks into flat tuples for speed."""
    profile = scenario.classes[class_name]
    cp_cfg = scenario.config["combatPower"]
    thresholds = power_thresholds or list(cp_cfg["bandThresholds"])
    mult_map = gold_mult_by_level or {}
    prepared: list[PreparedBand] = []
    for idx, policy in enumerate(scenario.bands):
        essential = ESSENTIAL_SHOP_SHARE * policy.shop
        fixed_pool = essential + policy.repair
        stage_cost = band_costs[idx]
        clear_tuples = []
        for step in scenario.band_clears[idx]:
            weight = step.expected_gold() / policy.baseline_gold
            g_mult = mult_map.get(step.start, 1.0)
            base_gold = step.bonus * policy.inflow_multiplier * g_mult
            card_scale = step.draws * step.probability * policy.inflow_multiplier * g_mult
            span = step.high - step.low + 1
            debit = weight * fixed_pool
            clear_tuples.append(
                (step.start, step.end, step.low, span, base_gold, card_scale,
                 step.stones, debit, stage_cost)
            )
        class_cp = compute_class_combat_power(
            profile, policy.item_level, policy.target_enhance, cp_cfg
        )
        enhance_steps = tuple(zip(policy.enhance_fees, policy.enhance_rates))
        prepared.append(
            PreparedBand(
                band=idx,
                clears=tuple(clear_tuples),
                loot_cutoff=policy.loot_cutoff,
                loot_pity=policy.loot_pity,
                salvage_gold=policy.salvage_gold,
                salvage_stones=policy.salvage_stones,
                fee_multiplier=policy.enhance_fee_multiplier,
                desired_elective=(1.0 - ESSENTIAL_SHOP_SHARE) * policy.shop,
                enhance_steps=enhance_steps,
                power_passed=class_cp >= float(thresholds[idx]),
            )
        )
    return tuple(prepared)


def _simulate_enhance_pair(
    enhance_steps: tuple[tuple[int, tuple[int, ...]], ...],
    state: int,
) -> tuple[int, int, int, int, int]:
    """Simulate antithetic pair through enhancement chain; returns (att1, g1, att2, g2, state)."""
    att1 = 0
    g1 = 0
    att2 = 0
    g2 = 0
    gamma = GOLDEN_GAMMA
    mask64 = MASK64
    mul1 = MIX_MUL_1
    mul2 = MIX_MUL_2
    bp = BASIS_POINTS
    bp_max = BP_MAX
    for fee, rates in enhance_steps:
        a1 = 0
        a2 = 0
        attempt = 0
        for rate in rates:
            attempt += 1
            state = (state + gamma) & mask64
            z = ((state ^ (state >> 30)) * mul1) & mask64
            z = ((z ^ (z >> 27)) * mul2) & mask64
            draw = ((z ^ (z >> 31)) >> 32) % bp
            if a1 == 0 and draw < rate:
                a1 = attempt
            if a2 == 0 and (bp_max - draw) < rate:
                a2 = attempt
            if a1 and a2:
                break
        att1 += a1
        g1 += a1 * fee
        att2 += a2
        g2 += a2 * fee
    return att1, g1, att2, g2, state


def advance_fatigue(
    day: int,
    base_spent: int,
    member_spent: int,
    base_max: int,
    vip_bonus: int,
    cost: int,
    current_level: int,
    daily_counts: list[list[int]],
    max_days: int,
) -> tuple[int, int, int, bool]:
    """Consume fatigue per SessionValuesDao; reset counters on business-day rollover."""
    if cost <= 0:
        return day, base_spent, member_spent, True
    daily_cap = base_max + vip_bonus
    if cost > daily_cap:
        return day, base_spent, member_spent, False
    base_avail = max(0, base_max - base_spent)
    member_avail = max(0, vip_bonus - member_spent)
    if base_avail + member_avail < cost:
        if day <= max_days:
            daily_counts[day][current_level] += 2
        day += 1
        if day > max_days:
            return day, base_spent, member_spent, False
        base_spent = 0
        member_spent = 0
        base_avail = base_max
    base_delta = cost if cost <= base_avail else base_avail
    member_delta = cost - base_delta
    return day, base_spent + base_delta, member_spent + member_delta, True


def _run_band_clears(
    band: PreparedBand, state: int, bal1: float, bal2: float, stones1: int, stones2: int,
    level: int, day: int, base_spent: int, member_spent: int,
    task: ShardTask, daily_counts: list[list[int]],
) -> tuple[Any, ...]:
    """Replay all route clears in a band for an antithetic career pair."""
    in1 = in2 = sk1 = sk2 = 0.0
    min_b1, min_b2, wait1, wait2 = bal1, bal2, 0, 0
    sol1 = sol2 = True
    loot1 = loot2 = deadlock = stalled = False
    cutoff, pity, bp, bp_max = band.loot_cutoff, band.loot_pity, BASIS_POINTS, BP_MAX
    base_max, vip_bonus, max_days = task.base_max, task.vip_bonus, task.max_days
    gamma, mask64, mul1, mul2 = GOLDEN_GAMMA, MASK64, MIX_MUL_1, MIX_MUL_2
    for start, end, low, span, base_g, scale, stn, debit, f_cost in band.clears:
        if level != start:
            stalled = True
            break
        if f_cost > 0 and base_spent + f_cost <= base_max:
            base_spent += f_cost
        else:
            day, base_spent, member_spent, ok = advance_fatigue(
                day, base_spent, member_spent, base_max, vip_bonus, f_cost, level, daily_counts, max_days,
            )
            if not ok:
                deadlock = True
                break
        state = (state + gamma) & mask64
        z = (((state ^ (state >> 30)) * mul1) & mask64)
        z = (((z ^ (z >> 27)) * mul2) & mask64)
        offset = ((z ^ (z >> 31)) >> 32) % span
        g1, g2 = base_g + scale * (low + offset), base_g + scale * (low + span - 1 - offset)
        bal1, bal2 = bal1 + g1 - debit, bal2 + g2 - debit
        if bal1 < min_b1:
            min_b1 = bal1
        if bal2 < min_b2:
            min_b2 = bal2
        in1, in2, sk1, sk2 = in1 + g1, in2 + g2, sk1 + debit, sk2 + debit
        stones1, stones2 = stones1 + stn, stones2 + stn
        sol1, sol2 = sol1 and (bal1 >= -EPSILON), sol2 and (bal2 >= -EPSILON)
        state = (state + gamma) & mask64
        z = (((state ^ (state >> 30)) * mul1) & mask64)
        z = (((z ^ (z >> 27)) * mul2) & mask64)
        l_draw = ((z ^ (z >> 31)) >> 32) % bp
        if not loot1:
            wait1, loot1 = wait1 + 1, (l_draw < cutoff) or (wait1 + 1 == pity)
        if not loot2:
            wait2, loot2 = wait2 + 1, ((bp_max - l_draw) < cutoff) or (wait2 + 1 == pity)
        level = end
    return (state, bal1, bal2, min_b1, min_b2, in1, in2, sk1, sk2, stones1, stones2, sol1, sol2,
            wait1, wait2, loot1, loot2, level, day, base_spent, member_spent, deadlock, stalled)


def _settle_band_one(
    band: PreparedBand,
    bal: float,
    sink: float,
    stones: int,
    has_loot: bool,
    solvent: bool,
    attempts: int,
    enh_gold: int,
) -> tuple[float, float, int, bool, float]:
    """Apply salvage, enhancement cost, solvency check, and clipped elective shop."""
    fee_cost = band.salvage_gold + enh_gold * band.fee_multiplier
    bal -= fee_cost
    sink += fee_cost
    stones += band.salvage_stones - attempts
    if bal < -EPSILON or stones < 0 or not has_loot:
        solvent = False
    avail = bal if bal > 0.0 else 0.0
    payable = band.desired_elective if band.desired_elective < avail else avail
    bal -= payable
    sink += payable
    if bal < -EPSILON:
        solvent = False
    return bal, sink, stones, solvent, band.desired_elective - payable


def _record_career_summary(
    agg: ShardAggregate,
    tot_in: float,
    tot_sink: float,
    bal: float,
    ubal: float,
    min_ubal: float,
    ubankrupt: bool,
    has_gap: bool,
    stones: int,
    day: int,
    completed: bool,
    insolvent: bool,
    deadlock: bool,
    stalled: bool,
    cp_stalled: bool,
) -> None:
    agg.careers += 1
    agg.completed += 1 if completed else 0
    agg.insolvencies += 1 if insolvent else 0
    agg.fatigue_deadlocks += 1 if deadlock else 0
    agg.level_stalls += 1 if stalled else 0
    agg.combat_power_stalls += 1 if cp_stalled else 0
    agg.unclipped_bankruptcies += 1 if ubankrupt else 0
    agg.elective_gap_careers += 1 if has_gap else 0
    agg.inflow_stats.add(tot_in)
    agg.sink_stats.add(tot_sink)
    agg.net_balance_stats.add(bal)
    agg.unclipped_balance_stats.add(ubal)
    agg.unclipped_min_balance_stats.add(min_ubal)
    agg.stones_stats.add(float(stones))
    agg.inflow_hist.add(tot_in)
    agg.sink_hist.add(tot_sink)
    agg.net_balance_hist.add(bal)
    agg.unclipped_balance_hist.add(ubal)
    if completed:
        clamped_day = min(day, len(agg.cap_day_counts) - 1)
        agg.cap_day_counts[clamped_day] += 1
        agg.cap_days_stats.add(float(clamped_day))


def _record_band_pair(
    agg: ShardAggregate,
    b_idx: int,
    in1: float,
    in2: float,
    sk1: float,
    sk2: float,
    bal1: float,
    bal2: float,
    ubal1: float,
    ubal2: float,
    gap1: float,
    gap2: float,
    st1: int,
    st2: int,
    w1: int,
    w2: int,
) -> None:
    agg.band_inflow[b_idx].add(in1)
    agg.band_inflow[b_idx].add(in2)
    agg.band_sink[b_idx].add(sk1)
    agg.band_sink[b_idx].add(sk2)
    agg.band_net_balance[b_idx].add(in1 - sk1)
    agg.band_net_balance[b_idx].add(in2 - sk2)
    agg.band_wallet[b_idx].add(bal1)
    agg.band_wallet[b_idx].add(bal2)
    agg.band_unclipped_balance[b_idx].add(ubal1)
    agg.band_unclipped_balance[b_idx].add(ubal2)
    agg.band_unclipped_bankrupt_count[b_idx] += int(ubal1 < -EPSILON) + int(ubal2 < -EPSILON)
    agg.band_elective_gap[b_idx].add(gap1)
    agg.band_elective_gap[b_idx].add(gap2)
    agg.band_elective_gap_count[b_idx] += int(gap1 > EPSILON) + int(gap2 > EPSILON)
    agg.band_stones[b_idx].add(float(st1))
    agg.band_stones[b_idx].add(float(st2))
    agg.band_loot_wait[b_idx].add(float(w1))
    agg.band_loot_wait[b_idx].add(float(w2))


def _update_unclipped(
    bal: float, cum_gap: float, gap: float, min_ubal: float, ubank: bool, hgap: bool
) -> tuple[float, float, float, bool, bool]:
    cum_gap += gap
    ubal = bal - cum_gap
    return cum_gap, ubal, min(min_ubal, ubal), ubank or (ubal < -EPSILON), hgap or (gap > EPSILON)


def _simulate_pair(task: ShardTask, agg: ShardAggregate, state: int) -> int:
    bal1 = bal2 = tot_in1 = tot_in2 = tot_sk1 = tot_sk2 = 0.0
    cum_gap1 = cum_gap2 = min_ubal1 = min_ubal2 = 0.0
    st1 = st2 = base_sp = mem_sp = 0
    sol1 = sol2 = True
    ubank1 = ubank2 = hgap1 = hgap2 = False
    lvl = day = 1
    deadlock = stalled = cp_stalled = False
    for b_idx, band in enumerate(task.prepared_bands):
        res = _run_band_clears(
            band, state, bal1, bal2, st1, st2, lvl, day, base_sp, mem_sp,
            task, agg.daily_level_counts,
        )
        (state, bal1, bal2, min_b1, min_b2, in1, in2, sk1, sk2, st1, st2,
         bs1, bs2, w1, w2, l1, l2, lvl, day, base_sp, mem_sp, dl, st_flag) = res
        sol1, sol2 = sol1 and bs1, sol2 and bs2
        min_ubal1, min_ubal2 = min(min_ubal1, min_b1 - cum_gap1), min(min_ubal2, min_b2 - cum_gap2)
        if dl or st_flag:
            deadlock, stalled = deadlock or dl, stalled or st_flag
            break
        att1, eg1, att2, eg2, state = _simulate_enhance_pair(band.enhance_steps, state)
        bal1, sk1, st1, sol1, gap1 = _settle_band_one(band, bal1, sk1, st1, l1, sol1, att1, eg1)
        bal2, sk2, st2, sol2, gap2 = _settle_band_one(band, bal2, sk2, st2, l2, sol2, att2, eg2)
        cum_gap1, ubal1, min_ubal1, ubank1, hgap1 = _update_unclipped(bal1, cum_gap1, gap1, min_ubal1, ubank1, hgap1)
        cum_gap2, ubal2, min_ubal2, ubank2, hgap2 = _update_unclipped(bal2, cum_gap2, gap2, min_ubal2, ubank2, hgap2)
        cp_stalled = cp_stalled or (not band.power_passed)
        tot_in1, tot_in2, tot_sk1, tot_sk2 = tot_in1 + in1, tot_in2 + in2, tot_sk1 + sk1, tot_sk2 + sk2
        _record_band_pair(
            agg, b_idx, in1, in2, sk1, sk2, bal1, bal2, ubal1, ubal2, gap1, gap2, st1, st2, w1, w2
        )
    if day <= task.max_days:
        agg.daily_level_counts[day][lvl] += 2
        agg.max_observed_day = max(agg.max_observed_day, day)
    ok_route = (lvl == TERMINAL_LEVEL) and not deadlock and not stalled and not cp_stalled
    _record_career_summary(
        agg, tot_in1, tot_sk1, bal1, bal1 - cum_gap1, min_ubal1, ubank1, hgap1, st1, day,
        sol1 and ok_route, not sol1, deadlock, stalled, cp_stalled,
    )
    _record_career_summary(
        agg, tot_in2, tot_sk2, bal2, bal2 - cum_gap2, min_ubal2, ubank2, hgap2, st2, day,
        sol2 and ok_route, not sol2, deadlock, stalled, cp_stalled,
    )
    return state


@lru_cache(maxsize=4)
def _cached_route_profiles(route_tsv: str) -> dict[int, Any]:
    return load_route_profiles(Path(route_tsv))


def _run_shard_cliff_probes(task: ShardTask, agg: ShardAggregate) -> None:
    """Run deterministic O(1)-memory per-level cliff probes via l112_cliff_detector."""
    if task.cliff_samples <= 0 or not task.route_tsv:
        return
    route_path = Path(task.route_tsv)
    profiles = _cached_route_profiles(task.route_tsv)
    cfg = CliffConfig(
        iterations=task.cliff_samples,
        seed=(task.seed ^ CLIFF_SEED_SALT) & MASK64,
        gold_multiplier_by_level=dict(task.gold_mult_by_level),
        route_tsv=route_path,
    )
    rng = random.Random(cfg.seed)
    for _ in range(task.cliff_samples):
        records, ledger = simulate_trajectory(rng, profiles, cfg)
        agg.cliff_samples += 1
        if ledger.min_balance < agg.cliff_global_min_balance:
            agg.cliff_global_min_balance = ledger.min_balance
        if ledger.bankruptcy_events > 0:
            agg.cliff_bankrupt_runs += 1
        hit_dl = False
        for idx, (_bal, is_bankrupt, is_dl, g_def, c_def) in enumerate(records):
            if is_bankrupt:
                agg.level_bankrupt_counts[idx] += 1
            if is_dl:
                hit_dl = True
                agg.level_deadlock_counts[idx] += 1
                agg.level_gold_deficit_sum[idx] += g_def
                agg.level_cp_deficit_sum[idx] += c_def
        if hit_dl:
            agg.cliff_deadlock_runs += 1


def current_rss_mb() -> float:
    """Return peak resident set size in MiB for the current process."""
    usage = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
    divisor = 1024.0 * 1024.0 if sys.platform == "darwin" else 1024.0
    return float(usage) / divisor


def execute_shard(task: ShardTask) -> ShardAggregate:
    """Worker entry point: runs assigned antithetic pairs and returns ShardAggregate."""
    if task.careers < 2 or task.careers % 2 != 0:
        raise ValueError("Shard careers must be an even integer >= 2")
    agg = create_empty_aggregate(task.shard_id, task.class_name, task.hist_cfg, task.max_days)
    state = task.seed & MASK64
    pairs = task.careers // 2
    for _ in range(pairs):
        state = _simulate_pair(task, agg, state)
    _run_shard_cliff_probes(task, agg)
    agg.worker_rss_mb = current_rss_mb()
    return agg
