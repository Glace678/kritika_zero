# 【模块职责】纯标准库数理统计引擎，提供卡方检验、BH-FDR、KS 检验、游程/自相关检验及 PRD 理论分布求解。
# 【上游入口与下游输出】供 l114_drop_pity_audit 与测试套件调用；输入观测频数/序列与理论分布，输出精确统计量。
# 【线程模型与不变量】纯无状态确定性数值函数，零第三方依赖；所有概率值与 p-value 严格截断在 [0.0, 1.0]。
# 【安全修改指南】改动数值展开或误差容限后运行 python3 -m unittest tools/balance_simulator/l114_test_drop_pity_audit.py。
"""Pure-stdlib statistical engine for L114 drop & pity auditing."""

from __future__ import annotations

import math
from typing import Dict, List, Sequence, Tuple

_GAMMA_EPS = 1e-15
_GAMMA_TINY = 1e-300
_GAMMA_MAX_ITER = 500


def _gamma_p_series(a: float, x: float) -> float:
    """Lower regularized incomplete gamma P(a, x) via power series (x < a + 1)."""
    ap = a
    term = 1.0 / a
    total = term
    for _ in range(_GAMMA_MAX_ITER):
        ap += 1.0
        term *= x / ap
        total += term
        if abs(term) <= abs(total) * _GAMMA_EPS:
            break
    log_pref = -x + a * math.log(x) - math.lgamma(a)
    return min(1.0, max(0.0, total * math.exp(log_pref)))


def _gamma_q_cf(a: float, x: float) -> float:
    """Upper regularized incomplete gamma Q(a, x) via modified Lentz continued fraction."""
    b = x + 1.0 - a
    c = 1.0 / _GAMMA_TINY
    d = 1.0 / (b if abs(b) > _GAMMA_TINY else _GAMMA_TINY)
    h = d
    for i in range(1, _GAMMA_MAX_ITER + 1):
        an = -i * (i - a)
        b += 2.0
        d = an * d + b
        if abs(d) < _GAMMA_TINY:
            d = _GAMMA_TINY
        c = b + an / c
        if abs(c) < _GAMMA_TINY:
            c = _GAMMA_TINY
        d = 1.0 / d
        delta = d * c
        h *= delta
        if abs(delta - 1.0) <= _GAMMA_EPS:
            break
    log_pref = -x + a * math.log(x) - math.lgamma(a)
    return min(1.0, max(0.0, math.exp(log_pref) * h))


def chi2_cdf(x: float, df: int) -> float:
    """Exact CDF P(chi2 <= x) for chi-squared distribution with df > 0."""
    if df <= 0:
        raise ValueError(f"Degrees of freedom must be positive, got {df}")
    if x <= 0.0:
        return 0.0
    if math.isinf(x):
        return 1.0
    a = 0.5 * df
    half_x = 0.5 * x
    if half_x < a + 1.0:
        return _gamma_p_series(a, half_x)
    return 1.0 - _gamma_q_cf(a, half_x)


def chi2_sf(x: float, df: int) -> float:
    """Exact survival function P(chi2 >= x) for chi-squared distribution with df > 0."""
    if df <= 0:
        raise ValueError(f"Degrees of freedom must be positive, got {df}")
    if x <= 0.0:
        return 1.0
    if math.isinf(x):
        return 0.0
    a = 0.5 * df
    half_x = 0.5 * x
    if half_x < a + 1.0:
        return max(0.0, 1.0 - _gamma_p_series(a, half_x))
    return _gamma_q_cf(a, half_x)


def pearson_chi2_test(
    observed: Sequence[int],
    expected_probs: Sequence[float],
) -> Dict[str, object]:
    """Compute Pearson chi-squared statistic, df, p-value, and reachability flags."""
    if len(observed) != len(expected_probs) or not observed:
        raise ValueError("observed and expected_probs must be non-empty and equal length")
    total_n = sum(observed)
    if total_n <= 0:
        raise ValueError("Total sample count must be positive")
    prob_sum = sum(expected_probs)
    if prob_sum <= 0.0:
        raise ValueError("Sum of expected probabilities must be positive")

    chi2_val = 0.0
    active_bins = 0
    zero_prob_hits: List[int] = []
    unreachable_positive_bins: List[int] = []
    for idx, (obs, raw_p) in enumerate(zip(observed, expected_probs)):
        p = raw_p / prob_sum
        if p <= 0.0:
            if obs > 0:
                zero_prob_hits.append(idx)
            continue
        active_bins += 1
        exp_cnt = total_n * p
        if obs == 0 and exp_cnt >= 10.0:
            unreachable_positive_bins.append(idx)
        diff = obs - exp_cnt
        chi2_val += (diff * diff) / exp_cnt

    df = max(1, active_bins - 1)
    if zero_prob_hits:
        return {
            "chi2": float("inf"),
            "df": df,
            "p_value": 0.0,
            "zero_prob_hits": zero_prob_hits,
            "unreachable_positive_bins": unreachable_positive_bins,
        }
    p_val = chi2_sf(chi2_val, df)
    return {
        "chi2": chi2_val,
        "df": df,
        "p_value": p_val,
        "zero_prob_hits": zero_prob_hits,
        "unreachable_positive_bins": unreachable_positive_bins,
    }


def benjamini_hochberg(p_values: Sequence[float]) -> List[float]:
    """Apply Benjamini-Hochberg FDR correction preserving original order."""
    m = len(p_values)
    if m == 0:
        return []
    indexed = sorted(enumerate(p_values), key=lambda pair: pair[1])
    q_values = [1.0] * m
    running_min = 1.0
    for rank in range(m, 0, -1):
        orig_idx, p_val = indexed[rank - 1]
        adj = min(1.0, (p_val * m) / rank)
        running_min = min(running_min, adj)
        q_values[orig_idx] = max(0.0, running_min)
    return q_values


def _kolmogorov_sf(lam: float) -> float:
    """Asymptotic Kolmogorov survival probability P(sqrt(n) D_n >= lam)."""
    if lam <= 0.0:
        return 1.0
    if lam >= 6.0:
        return 0.0
    total = 0.0
    lam2 = lam * lam
    for k in range(1, 100):
        term = math.exp(-2.0 * k * k * lam2)
        total += term if (k % 2 == 1) else -term
        if term < 1e-16:
            break
    return min(1.0, max(0.0, 2.0 * total))


def ks_test_discrete(
    observed_counts: Sequence[int],
    theoretical_pmf: Sequence[float],
) -> Dict[str, float]:
    """One-sample KS test comparing observed discrete interval counts to theoretical PMF."""
    if len(observed_counts) != len(theoretical_pmf) or not observed_counts:
        raise ValueError("observed_counts and theoretical_pmf must match in length")
    total_n = sum(observed_counts)
    if total_n <= 0:
        raise ValueError("Total count must be positive")
    pmf_sum = sum(theoretical_pmf)
    emp_cdf = 0.0
    theo_cdf = 0.0
    d_stat = 0.0
    for obs, prob in zip(observed_counts, theoretical_pmf):
        emp_cdf += obs / total_n
        theo_cdf += prob / pmf_sum
        diff = abs(emp_cdf - theo_cdf)
        if diff > d_stat:
            d_stat = diff
    sqrt_n = math.sqrt(total_n)
    lam = (sqrt_n + 0.12 + 0.11 / sqrt_n) * d_stat
    return {"ks_statistic": d_stat, "ks_p_value": _kolmogorov_sf(lam)}


def runs_and_autocorr_from_stats(
    n_total: int,
    n_ones: int,
    runs: int,
    sum_x: float,
    sum_x2: float,
    sum_xy: float,
    first_x: float,
    last_x: float,
) -> Dict[str, float]:
    """Compute Wald-Wolfowitz runs z-score/p-value and lag-1 autocorrelation from stream stats."""
    n_zeros = n_total - n_ones
    if n_total < 4 or n_ones == 0 or n_zeros == 0:
        return {
            "runs_z_score": 0.0,
            "runs_p_value": 1.0,
            "lag1_autocorr": 0.0,
            "lag1_p_value": 1.0,
        }
    two_n1_n2 = 2.0 * n_ones * n_zeros
    mu_r = 1.0 + two_n1_n2 / n_total
    var_r = (two_n1_n2 * (two_n1_n2 - n_total)) / (n_total * n_total * (n_total - 1.0))
    runs_z = (runs - mu_r) / math.sqrt(var_r) if var_r > 0.0 else 0.0
    runs_p = math.erfc(abs(runs_z) / math.sqrt(2.0))

    mean_x = sum_x / n_total
    denom = sum_x2 - n_total * mean_x * mean_x
    if denom <= 1e-15:
        return {
            "runs_z_score": runs_z,
            "runs_p_value": runs_p,
            "lag1_autocorr": 0.0,
            "lag1_p_value": 1.0,
        }
    sum_prev = sum_x - last_x
    sum_next = sum_x - first_x
    numer = sum_xy - mean_x * (sum_prev + sum_next) + (n_total - 1) * mean_x * mean_x
    r1 = numer / denom
    z_r1 = r1 * math.sqrt(n_total)
    p_r1 = math.erfc(abs(z_r1) / math.sqrt(2.0))
    return {
        "runs_z_score": runs_z,
        "runs_p_value": runs_p,
        "lag1_autocorr": r1,
        "lag1_p_value": p_r1,
    }


def runs_and_autocorr_test(sequence: Sequence[int], split_value: float = 0.5) -> Dict[str, float]:
    """Compute Wald-Wolfowitz runs test and lag-1 autocorrelation on an integer sequence."""
    n = len(sequence)
    if n < 4:
        return {
            "runs_z_score": 0.0,
            "runs_p_value": 1.0,
            "lag1_autocorr": 0.0,
            "lag1_p_value": 1.0,
        }
    prev_bit = 1 if sequence[0] >= split_value else 0
    n_ones = prev_bit
    runs = 1
    prev_x = float(sequence[0])
    sum_x = prev_x
    sum_x2 = prev_x * prev_x
    sum_xy = 0.0
    for val in sequence[1:]:
        bit = 1 if val >= split_value else 0
        n_ones += bit
        if bit != prev_bit:
            runs += 1
            prev_bit = bit
        xf = float(val)
        sum_x += xf
        sum_x2 += xf * xf
        sum_xy += prev_x * xf
        prev_x = xf
    return runs_and_autocorr_from_stats(
        n, n_ones, runs, sum_x, sum_x2, sum_xy, float(sequence[0]), prev_x
    )


def _eval_prd_expectation(slope: float, cap: int) -> Tuple[float, float]:
    """Evaluate exact PRD expected attempts E(slope) and derivative dE/d(slope)."""
    if slope <= 0.0:
        deriv = -float(cap) * (cap - 1) * (cap + 1) / 6.0
        return float(cap), deriv
    mean = 1.0
    deriv = 0.0
    start = min(cap - 1, int(1.0 / slope))
    for n in range(start, 0, -1):
        q = 1.0 - n * slope
        if q <= 0.0:
            continue
        deriv = q * deriv - n * mean
        mean = 1.0 + q * mean
    return mean, deriv


def solve_prd_slope(target: float, cap: int) -> float:
    """Solve EnhancementPrd slope C such that E[attempts] == 1 / target."""
    if cap < 1 or not (0.0 < target <= 1.0) or target * cap < 1.0 - 1e-15:
        raise ValueError(f"Infeasible PRD target={target}, cap={cap}")
    if target >= 1.0:
        return 1.0
    if abs(target * cap - 1.0) <= 1e-15:
        return 0.0
    left = 0.0
    right = 1.0
    slope = min(0.99, 0.5 * math.pi * target * target)
    best = slope
    best_err = float("inf")
    for _ in range(96):
        mean, deriv = _eval_prd_expectation(slope, cap)
        err = mean - 1.0 / target
        if abs(err) < best_err:
            best_err = abs(err)
            best = slope
        if abs(err) <= 1e-14:
            return slope
        if err > 0.0:
            left = slope
        else:
            right = slope
        cand = slope - err / deriv if deriv != 0.0 else 0.5 * (left + right)
        slope = cand if (left < cand < right) else 0.5 * (left + right)
    return best


def prd_absorption_pmf(target: float, cap: int) -> Tuple[float, List[float], float]:
    """Return (slope, pmf[0..cap-1] for k=1..cap, exact_expectation)."""
    slope = solve_prd_slope(target, cap)
    pmf: List[float] = []
    surv = 1.0
    for attempt in range(1, cap + 1):
        chance = 1.0 if attempt == cap else min(1.0, attempt * slope)
        prob = surv * chance
        pmf.append(prob)
        surv *= 1.0 - chance
    expectation = sum((idx + 1) * p for idx, p in enumerate(pmf))
    return slope, pmf, expectation


def legacy_linear_enhance_expectation(max_level: int = 15) -> float:
    """Compute exact expected attempts for legacy balance_simulator.py +0 -> +15 formula."""
    total_exp = 0.0
    for enh in range(max_level):
        surv = 1.0
        level_exp = 0.0
        for misses in range(500):
            bp = max(1800, min(10000, 10000 - 420 * enh + 1000 * min(10, misses)))
            p = bp / 10000.0
            level_exp += (misses + 1) * surv * p
            surv *= 1.0 - p
            if surv < 1e-15:
                break
        total_exp += level_exp
    return total_exp
