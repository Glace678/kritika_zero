# 【模块职责】实现加权多项、无放回翻牌、强化 PRD 保底、Boss 保底与确定性转盘的差异化统计抽样模型。
# 【上游入口与下游输出】供 l114_drop_pity_audit 与测试套件调用；输入权重/保底配置，输出单池统计裁决字典。
# 【线程模型与不变量】单次调用持有独立随机源与流式游程状态，不修改全局或仓库配置，严格核验保底硬上限。
# 【安全修改指南】调整抽样模型或裁决规则后运行 python3 -m unittest tools/balance_simulator/l114_test_drop_pity_audit.py。
"""Differentiated Monte Carlo and deterministic pool models for L114."""

from __future__ import annotations

from bisect import bisect_right
import random
from typing import Any, Callable, Dict, List, Optional, Sequence, Tuple

from l114_stats_engine import (
    ks_test_discrete,
    pearson_chi2_test,
    prd_absorption_pmf,
    runs_and_autocorr_from_stats,
    runs_and_autocorr_test,
)

MAX_PITY_RUNS_SEQ = 50_000


def pick_split_index(probs: Sequence[float]) -> float:
    """Choose a binarization threshold near median cumulative probability."""
    if len(probs) <= 2:
        return 0.5
    total = sum(probs)
    acc = 0.0
    for idx, p in enumerate(probs):
        acc += p / total
        if acc >= 0.5:
            return idx + 0.5
    return len(probs) - 0.5


def evaluate_pool_verdict(
    chi2_res: Dict[str, Any],
    runs_res: Dict[str, float],
    ks_res: Optional[Dict[str, float]],
    pity_check: Optional[Dict[str, Any]],
    alpha: float,
    q_value: Optional[float] = None,
) -> Tuple[str, List[str]]:
    """Assign PASS/WARN/FAIL verdict and structured reasons for a statistical pool audit."""
    reasons: List[str] = []
    p_check = q_value if q_value is not None else float(chi2_res["p_value"])
    if chi2_res["zero_prob_hits"]:
        reasons.append(f"ZERO_PROB_OUTCOME_HIT:{chi2_res['zero_prob_hits']}")
    if chi2_res["unreachable_positive_bins"]:
        reasons.append(f"UNREACHABLE_POSITIVE_BIN:{chi2_res['unreachable_positive_bins']}")
    if float(chi2_res["p_value"]) < alpha or p_check < alpha:
        reasons.append(f"CHI2_REJECT:p={chi2_res['p_value']:.3e},q={p_check:.3e}")
    if ks_res is not None and ks_res["ks_p_value"] < alpha:
        reasons.append(f"KS_REJECT:p={ks_res['ks_p_value']:.3e}")
    if runs_res["runs_p_value"] < alpha:
        z_val = runs_res["runs_z_score"]
        reasons.append(f"RUNS_REJECT:z={z_val:.2f},p={runs_res['runs_p_value']:.3e}")
    if runs_res["lag1_p_value"] < alpha:
        reasons.append(f"LAG1_AUTOCORR_REJECT:r1={runs_res['lag1_autocorr']:.4f}")
    if pity_check is not None and not pity_check.get("within_cap", True):
        reasons.append("PITY_HARD_CAP_EXCEEDED")
    return ("FAIL" if reasons else "PASS"), reasons


def build_pool_record(
    pool_id: str,
    source_id: str,
    model_type: str,
    samples: int,
    categories: Sequence[str],
    expected_probs: Sequence[float],
    observed: Sequence[int],
    chi2_res: Dict[str, Any],
    runs_res: Dict[str, float],
    alpha: float,
    ks_res: Optional[Dict[str, float]] = None,
    pity_check: Optional[Dict[str, Any]] = None,
) -> Dict[str, Any]:
    """Assemble standardized JSON-serializable audit record for one pool."""
    total_obs = max(1, sum(observed))
    prob_sum = sum(expected_probs)
    norm_probs = [round(p / prob_sum, 8) for p in expected_probs]
    obs_freqs = [round(c / total_obs, 8) for c in observed]
    verdict, reasons = evaluate_pool_verdict(chi2_res, runs_res, ks_res, pity_check, alpha)
    chi2_val = chi2_res["chi2"]
    return {
        "pool_id": pool_id,
        "source_id": source_id,
        "model_type": model_type,
        "samples": samples,
        "categories": list(categories),
        "expected_probs": norm_probs,
        "observed_counts": list(observed),
        "observed_freqs": obs_freqs,
        "chi2": round(float(chi2_val), 6) if chi2_val != float("inf") else "inf",
        "df": int(chi2_res["df"]),
        "p_value": float(chi2_res["p_value"]),
        "bh_fdr_q_value": float(chi2_res["p_value"]),
        "ks_statistic": round(ks_res["ks_statistic"], 6) if ks_res else None,
        "ks_p_value": ks_res["ks_p_value"] if ks_res else None,
        "runs_z_score": round(runs_res["runs_z_score"], 6),
        "runs_p_value": runs_res["runs_p_value"],
        "lag1_autocorr": round(runs_res["lag1_autocorr"], 6),
        "lag1_p_value": runs_res["lag1_p_value"],
        "pity_cap_check": pity_check,
        "verdict": verdict,
        "reasons": reasons,
    }


def _stream_sample_indices(
    samples: int,
    k: int,
    split: float,
    draw_fn: Callable[[], int],
) -> Tuple[List[int], Dict[str, float]]:
    """Draw indices in a streaming pass, returning bin counts and runs/autocorr stats."""
    observed = [0] * k
    n_ones = 0
    runs = 0
    prev_bit = -1
    prev_x = 0.0
    first_x = 0.0
    sum_x = 0.0
    sum_x2 = 0.0
    sum_xy = 0.0
    for i in range(samples):
        idx = draw_fn()
        if idx >= k:
            idx = k - 1
        observed[idx] += 1
        bit = 1 if idx >= split else 0
        n_ones += bit
        if i == 0:
            runs = 1
            first_x = float(idx)
        elif bit != prev_bit:
            runs += 1
        prev_bit = bit
        xf = float(idx)
        sum_x += xf
        sum_x2 += xf * xf
        if i > 0:
            sum_xy += prev_x * xf
        prev_x = xf
    runs_res = runs_and_autocorr_from_stats(
        samples, n_ones, runs, sum_x, sum_x2, sum_xy, first_x, prev_x
    )
    return observed, runs_res


def audit_weighted_pool(
    pool_id: str,
    source_id: str,
    categories: Sequence[str],
    weights: Sequence[float],
    samples: int,
    rng: random.Random,
    alpha: float = 0.001,
    custom_sampler: Optional[Callable[[], int]] = None,
) -> Dict[str, Any]:
    """Run streaming Monte Carlo chi2 + runs/autocorr audit on a weighted multinomial pool."""
    total_w = sum(weights)
    probs = [w / total_w for w in weights]
    cum: List[float] = []
    acc = 0.0
    for w in weights:
        acc += w
        cum.append(acc)
    rng_random = rng.random
    draw_fn = custom_sampler if custom_sampler is not None else (
        lambda: bisect_right(cum, rng_random() * total_w)
    )
    observed, runs_res = _stream_sample_indices(
        samples, len(weights), pick_split_index(probs), draw_fn
    )
    chi2_res = pearson_chi2_test(observed, probs)
    return build_pool_record(
        pool_id, source_id, "weighted_multinomial", samples,
        categories, probs, observed, chi2_res, runs_res, alpha,
    )


def audit_gacha_board_pools(
    tiers: Sequence[Dict[str, Any]],
    samples: int,
    rng: random.Random,
    alpha: float = 0.001,
) -> List[Dict[str, Any]]:
    """Audit Gacha board tier probabilities and without-replacement grand-prize pity interval."""
    categories = [f"T{t['reward_level']}_{t['item_id']}" for t in tiers]
    weights = [float(t["cell_count"]) for t in tiers]
    tier_audit = audit_weighted_pool(
        "p12_gacha_board_tier_draw", "p12_gacha_board_codec",
        categories, weights, samples, rng, alpha,
    )
    tier_audit["model_type"] = "shuffle_without_replacement"

    board_size = int(sum(weights))
    template = [0] + [1] * (board_size - 1)
    boards = max(12500, samples // board_size)
    shuffle_fn = rng.shuffle

    def _draw_grand_pos() -> int:
        board = template.copy()
        shuffle_fn(board)
        return board.index(0)

    pos_counts, runs_res = _stream_sample_indices(
        boards, board_size, board_size / 2.0, _draw_grand_pos
    )
    probs = [1.0 / board_size] * board_size
    chi2_res = pearson_chi2_test(pos_counts, probs)
    ks_res = ks_test_discrete(pos_counts, probs)
    max_obs = max((idx + 1 for idx, c in enumerate(pos_counts) if c > 0), default=0)
    mean_obs = sum((idx + 1) * c for idx, c in enumerate(pos_counts)) / boards
    pity_check = {
        "expected_cap": board_size,
        "max_observed_interval": max_obs,
        "within_cap": max_obs <= board_size,
        "mean_expected": round((board_size + 1) / 2.0, 4),
        "mean_observed": round(mean_obs, 4),
    }
    pity_audit = build_pool_record(
        "p12_gacha_board_grand_prize_pity", "p12_gacha_board_service",
        "shuffle_without_replacement", boards * board_size,
        [f"draw_{i + 1}" for i in range(board_size)], probs, pos_counts,
        chi2_res, runs_res, alpha, ks_res=ks_res, pity_check=pity_check,
    )
    return [tier_audit, pity_audit]


def _intervals_to_counts(intervals: Sequence[int], cap: int) -> Tuple[List[int], int]:
    counts = [0] * cap
    max_obs = 0
    for iv in intervals:
        if iv > max_obs:
            max_obs = iv
        bucket = min(cap, max(1, iv)) - 1
        counts[bucket] += 1
    return counts, max_obs


def _simulate_prd_intervals(
    slope: float, cap: int, samples: int, rng: random.Random, leak_pity: bool
) -> Tuple[List[int], int, List[int]]:
    counts = [0] * cap
    intervals: List[int] = []
    misses = 0
    attempts_since_hit = 0
    max_obs = 0
    rng_random = rng.random
    for _ in range(samples):
        attempts_since_hit += 1
        chance = 1.0 if misses >= cap - 1 else min(1.0, (misses + 1.0) * slope)
        if rng_random() < chance:
            counts[min(cap, attempts_since_hit) - 1] += 1
            if attempts_since_hit > max_obs:
                max_obs = attempts_since_hit
            if len(intervals) < MAX_PITY_RUNS_SEQ:
                intervals.append(attempts_since_hit)
            attempts_since_hit = 0
            if not leak_pity:
                misses = 0
        else:
            misses += 1
    return counts, max_obs, intervals


def audit_enhancement_prd_pool(
    target: float,
    cap: int,
    pool_id: str,
    samples: int,
    rng: random.Random,
    alpha: float = 0.001,
    leak_pity: bool = False,
    custom_intervals: Optional[Sequence[int]] = None,
) -> Dict[str, Any]:
    """Audit EnhancementPrd absorption distribution against exact PRD PMF via chi2 + KS + runs."""
    slope, pmf, exact_exp = prd_absorption_pmf(target, cap)
    if custom_intervals is not None:
        intervals = list(custom_intervals[:MAX_PITY_RUNS_SEQ])
        interval_counts, max_obs = _intervals_to_counts(custom_intervals, cap)
    else:
        interval_counts, max_obs, intervals = _simulate_prd_intervals(
            slope, cap, samples, rng, leak_pity
        )
    chi2_res = pearson_chi2_test(interval_counts, pmf)
    ks_res = ks_test_discrete(interval_counts, pmf)
    runs_res = runs_and_autocorr_test(intervals, pick_split_index(pmf) + 1.0)
    completed = max(1, sum(interval_counts))
    mean_obs = sum((idx + 1) * c for idx, c in enumerate(interval_counts)) / completed
    pity_check = {
        "expected_cap": cap,
        "max_observed_interval": max_obs,
        "within_cap": max_obs <= cap,
        "mean_expected": round(exact_exp, 4),
        "mean_observed": round(mean_obs, 4),
    }
    return build_pool_record(
        pool_id, "enhancement_prd", "prd_pity", samples,
        [f"attempt_{k + 1}" for k in range(cap)], pmf, interval_counts,
        chi2_res, runs_res, alpha, ks_res=ks_res, pity_check=pity_check,
    )


def _solo_boss_pity_pmf(pity_limit: int, d: int, score: int) -> Tuple[List[float], float]:
    pmf: List[float] = []
    surv = 1.0
    for misses in range(pity_limit):
        if misses >= pity_limit - 1:
            p_hit = 1.0
        else:
            delta = max(0, misses - pity_limit // 3)
            high = min(7500, 550 + 210 * d + 85 * score + min(delta, 100) * 450)
            p_hit = high / 10000.0
        pmf.append(surv * p_hit)
        surv *= 1.0 - p_hit
    return pmf, sum((idx + 1) * p for idx, p in enumerate(pmf))


def _simulate_solo_boss_intervals(
    pity_limit: int, d: int, score: int, samples: int, rng: random.Random
) -> Tuple[List[int], int, List[int]]:
    counts = [0] * pity_limit
    intervals: List[int] = []
    misses = 0
    max_obs = 0
    rng_randrange = rng.randrange
    for _ in range(samples):
        if misses >= pity_limit - 1:
            hit = True
        else:
            delta = max(0, misses - pity_limit // 3)
            high = min(7500, 550 + 210 * d + 85 * score + min(delta, 100) * 450)
            hit = rng_randrange(10000) < high
        if hit:
            interval = misses + 1
            counts[min(pity_limit, interval) - 1] += 1
            if interval > max_obs:
                max_obs = interval
            if len(intervals) < MAX_PITY_RUNS_SEQ:
                intervals.append(interval)
            misses = 0
        else:
            misses += 1
    return counts, max_obs, intervals


def audit_solo_loot_pools(
    pity_limit: int,
    samples: int,
    rng: random.Random,
    alpha: float = 0.001,
    custom_boss_intervals: Optional[Sequence[int]] = None,
) -> List[Dict[str, Any]]:
    """Audit SoloLootPolicy non-boss grade distribution and boss hard-pity interval."""
    d, score = 2, 2
    high_bp = min(7500, 140 + 90 * d + 45 * score)
    rare_cut = min(9600, 4300 + 600 * d + 300 * score)
    myth_pct = (6 + d * 3 + score) / 100.0
    p_high = high_bp / 10000.0
    probs = [
        p_high * myth_pct, p_high * (1.0 - myth_pct),
        (rare_cut - high_bp) / 10000.0, (10000 - rare_cut) / 10000.0,
    ]
    grade_audit = audit_weighted_pool(
        "solo_loot_non_boss_grades", "solo_loot_policy",
        ["MYTH", "LEGENDARY", "RARE", "HIGH"], probs, samples, rng, alpha,
    )
    pmf, exact_exp = _solo_boss_pity_pmf(pity_limit, d, score)
    if custom_boss_intervals is not None:
        intervals = list(custom_boss_intervals[:MAX_PITY_RUNS_SEQ])
        counts, max_obs = _intervals_to_counts(custom_boss_intervals, pity_limit)
    else:
        counts, max_obs, intervals = _simulate_solo_boss_intervals(
            pity_limit, d, score, samples, rng
        )
    chi2_res = pearson_chi2_test(counts, pmf)
    ks_res = ks_test_discrete(counts, pmf)
    runs_res = runs_and_autocorr_test(intervals, pick_split_index(pmf) + 1.0)
    completed = max(1, sum(counts))
    mean_obs = sum((idx + 1) * c for idx, c in enumerate(counts)) / completed
    pity_check = {
        "expected_cap": pity_limit,
        "max_observed_interval": max_obs,
        "within_cap": max_obs <= pity_limit,
        "mean_expected": round(exact_exp, 4),
        "mean_observed": round(mean_obs, 4),
    }
    boss_audit = build_pool_record(
        "solo_loot_boss_pity", "solo_loot_policy", "weighted_pity", samples,
        [f"boss_kill_{k + 1}" for k in range(pity_limit)], pmf, counts,
        chi2_res, runs_res, alpha, ks_res=ks_res, pity_check=pity_check,
    )
    return [grade_audit, boss_audit]


def audit_deterministic_roulette(config: Dict[str, Any]) -> Dict[str, Any]:
    """Verify P12AttendanceRouletteService 12-slot deterministic cycle closure and reward mapping."""
    slots = int(config.get("roulette_slots", 12))
    first_pos = int(config.get("first_attend_position", 1))
    rewards = config.get("slot_rewards", [])
    pos = None
    visited: List[int] = []
    for _ in range(slots * 2):
        pos = first_pos if pos is None else (pos + 1) % slots
        visited.append(pos)
    first_cycle = visited[:slots]
    second_cycle = visited[slots:]
    closed = (first_cycle == second_cycle) and (len(set(first_cycle)) == slots)
    rewards_ok = len(rewards) == slots and all(
        r["count"] > 0 and r["gold"] >= 0 for r in rewards
    )
    return {
        "source_id": "p12_attendance_roulette",
        "model_type": "deterministic_cycle",
        "roulette_slots": slots,
        "first_attend_position": first_pos,
        "first_cycle_order": first_cycle,
        "cycle_closed": closed,
        "all_slots_covered": len(set(first_cycle)) == slots,
        "rewards_valid": rewards_ok,
        "verdict": "PASS" if (closed and rewards_ok) else "FAIL",
    }
