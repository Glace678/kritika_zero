"""Independent finite-state and change-of-measure checks for the Java review process.

Bit increments are +4/-1 under p0=1/31 versus p1=16/31. A reset at zero defines
a regenerative cycle, which avoids cancellation in ARL0 at the production height.
All time axes are completed observation windows, never packet rate or wall seconds.
"""

import math
from fractions import Fraction
from itertools import product

import numpy as np
from scipy import sparse
from scipy.sparse.linalg import spsolve
from scipy.stats import binom

P0 = 1 / 31
P1 = 16 / 31
PAGE = 52
UPPER = 40
LOWER = -10
STREAMS = 2000
HORIZON = 4096
EXPONENTS = (4, 8, 12, 16, 20, 24, 28, 32, 36, 40, 44, 48, 52)


def one_side_exact(height, probability):
    """Solve e(i)=1+p e(i+4)+(1-p)e(max(0,i-1)) in exact rational arithmetic."""
    if probability == 1:
        return Fraction(math.ceil(height / 4))
    slope = [Fraction(0)] * (height + 4)
    constant = [Fraction(0)] * (height + 4)
    slope[height - 1] = Fraction(1)
    for state in range(height - 1, 0, -1):
        slope[state - 1] = (slope[state] - probability * slope[state + 4]) / (1 - probability)
        constant[state - 1] = (constant[state] - 1 - probability * constant[state + 4]) / (
            1 - probability
        )
    terminal = (1 / probability - constant[0] + constant[4]) / (slope[0] - slope[4])
    return slope[0] * terminal + constant[0]


def transition(pair, signal):
    high, low = pair
    return (
        max(0, high + (4 if signal == 1 else -1)),
        max(0, low + (4 if signal == -1 else -1)),
    )


def paired_arl(height, positive, negative):
    """Expected cycle duration / probability of crossing before return to (0,0)."""
    # Remove the origin from the transient solve. Every cycle then starts with a single step.
    states = list(product(range(height), repeat=2))
    transient = {pair: index for index, pair in enumerate(states[1:])}
    matrix = sparse.eye(len(transient), format="lil")
    success = np.zeros(len(transient))
    steps = ((-1, negative), (1, positive), (0, 1 - positive - negative))
    for pair, index in transient.items():
        for sign, weight in steps:
            outcome = transition(pair, sign)
            if max(outcome) >= height:
                success[index] += weight
            elif outcome in transient:
                matrix[index, transient[outcome]] -= weight
    solution = spsolve(matrix.tocsc(), np.column_stack([np.ones(len(transient)), success]))
    total = 1.0
    crossing = 0.0
    for sign, weight in steps:
        outcome = transition((0, 0), sign)
        if max(outcome) >= height:
            crossing += weight
        elif outcome in transient:
            duration, chance = solution[transient[outcome]]
            total += weight * duration
            crossing += weight * chance
    return total / crossing


def wald(probability):
    """Absorbing chain from the middle; solve both decisions directly, avoiding 1-small."""
    size = UPPER - LOWER - 1
    matrix = np.eye(size)
    targets = np.zeros((size, 3))
    targets[:, 0] = 1
    for index, state in enumerate(range(LOWER + 1, UPPER)):
        for future, weight in ((state + 4, probability), (state - 1, 1 - probability)):
            if future >= UPPER:
                targets[index, 1] += weight
            elif future <= LOWER:
                targets[index, 2] += weight
            else:
                matrix[index, future - LOWER - 1] -= weight
    values = np.linalg.solve(matrix, targets)[-LOWER - 1]
    return dict(zip(("duration", "upper", "lower"), values.tolist()))


def kl_bernoulli(probability, reference):
    if probability == 1:
        return -math.log(reference)
    return probability * math.log(probability / reference) + (1 - probability) * math.log(
        (1 - probability) / (1 - reference)
    )


def information_bound(probability):
    # Applies to the simple i.i.d. Bernoulli test, not to a nonstationary fitted row.
    upper_error = 2.0**-UPPER
    lower_error = 2.0**LOWER
    return kl_bernoulli(1 - lower_error, upper_error) / kl_bernoulli(probability, P0)


def cycle_samples(height, rate, rng, size):
    index = np.arange(size)
    reward = np.zeros(size, dtype=np.int32)
    duration = np.zeros(size, dtype=np.int32)
    while index.size:
        reward[index] += np.where(rng.random(index.size) < rate, 4, -1)
        duration[index] += 1
        active = reward[index]
        index = index[(active > 0) & (active < height)]
    return duration, reward


def estimate_arl(height, rng):
    """Measure rare null cycles under the alternative, correcting each hit by 2^-overshoot_score."""
    size = 60_000
    null_length, _ = cycle_samples(height, P0, rng, size)
    alt_length, score = cycle_samples(height, P1, rng, size)
    hit = score >= height
    probability = np.where(hit, np.exp2(-score.astype(float)), 0)
    # Check two independent, finite calculations. Arithmetic intent, not a claim of exact sampling.
    estimate0 = null_length.mean() / probability.mean()
    estimate1 = alt_length.mean() / hit.mean()
    relative_error = math.hypot(
        null_length.std(ddof=1) / null_length.mean(), probability.std(ddof=1) / probability.mean()
    ) / math.sqrt(size)
    return {
        "importance_arl0": float(estimate0),
        "regeneration_arl1": float(estimate1),
        "null_relative_se": relative_error,
        "cycles_per_measure": size,
    }


def markov_audit():
    rng = np.random.default_rng(864192)
    rows = []
    for height in EXPONENTS:
        null = float(one_side_exact(height, Fraction(1, 31)))
        alternative = float(one_side_exact(height, Fraction(16, 31)))
        estimate = estimate_arl(height, rng)
        assert abs(estimate["importance_arl0"] / null - 1) < 6 * estimate["null_relative_se"]
        assert abs(estimate["regeneration_arl1"] / alternative - 1) < 0.025
        rows.append(
            {
                "height": height,
                "one_arl0": null,
                "one_arl1": alternative,
                "two_arl0": paired_arl(height, P0, P0),
                "two_arl1": paired_arl(height, P1, P0),
                **estimate,
            }
        )
    lanes = 8 * STREAMS
    calibration = 32 * 8 * float(binom.cdf(40, 4095, P0))
    family_error = lanes * (2.0**-UPPER + HORIZON * 2.0**-PAGE)
    assert family_error + calibration <= 1e-6
    null = wald(P0)
    alternative = wald(P1)
    assert null["upper"] <= 2.0**-UPPER and alternative["lower"] <= 2.0**LOWER
    return {
        "wald_h0": null,
        "wald_h1": alternative,
        "wald_information_lower_at_p1": information_bound(P1),
        "conditional_family_alpha_bound": family_error,
        "iid_calibration_risk_union_bound": calibration,
        "iid_family_bound": family_error + calibration,
        "conditional_untruncated_beta_bound": 2.0**LOWER,
        "horizon_log_timeout_chernoff": -HORIZON * kl_bernoulli((HORIZON + UPPER) / (5 * HORIZON), P1),
        "page": rows,
    }
