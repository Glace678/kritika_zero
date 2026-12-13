"""Independently verify Java outputs with integer PMFs, Fraction, and Decimal.

PGF coefficients use exact basis-point arithmetic; a common denominator makes the full gold
lattice tractable. Decimal recomputes the entire primal/dual certificate from exported vectors.
No LP library is used and this module never accesses a save or original resource.
"""

from collections import defaultdict
import csv
from decimal import Decimal, localcontext
from fractions import Fraction
import math

BASIS = 10_000
LIMIT_INVERSE = 1e-12
LIMIT_KKT = 1e-10
LIMIT_MC = 0.0015
QUANTILES = (Fraction(95, 100), Fraction(99, 100), Fraction(999, 1_000))
FIELDS = {
    "SUMMARY": (
        "careers",
        "seed",
        "completed",
        "insolvencies",
        "independentCompleted",
        "meanInflow",
        "meanSink",
        "netShare",
        "remainingStones",
        "seconds",
        "planningNs",
        "simulationNs",
    ),
    "KKT": (
        "status",
        "objective",
        "primal",
        "dual",
        "complementarity",
        "gap",
        "maxResidual",
        "phaseOnePivots",
        "phaseTwoPivots",
        "tailRiskCuts",
    ),
    "BAND": (
        "band",
        "level",
        "target",
        "clears",
        "stonesIn",
        "seconds",
        "baselineGold",
        "optimizedInflow",
        "shop",
        "enhancement",
        "repair",
        "salvage",
        "dropChance",
        "lootPity",
        "plannedSink",
        "guaranteedMandatoryReserve",
        "upperExpectedNetShare",
        "inflowMultiplier",
        "enhanceFeeMultiplier",
        "perClearMinimumGoldRatio",
        "bandMinimumGoldRatio",
    ),
    "CHAIN": (
        "band",
        "expectedAttempts",
        "attemptVariance",
        "expectedGold",
        "goldVariance",
        "inverseResidual",
        "conditionInfinity",
        "absorptionResidual",
        "worstAttempts",
        "worstGold",
    ),
    "ACTUAL": (
        "band",
        "averageLootWait",
        "exactLootWait",
        "maximumLootWait",
        "meanInflow",
        "meanSink",
        "netShare",
        "meanWallet",
        "electiveShopClipping",
        "meanStones",
        "exactMeanStones",
    ),
    "MC": (
        "band",
        "quantity",
        "exact",
        "independentEstimate",
        "varianceReducedEstimate",
        "relativeError",
        "independentStandardError",
        "varianceReducedStandardError",
        "combinedVarianceReduction",
        "antitheticOnlyVarianceReduction",
    ),
    "TAIL": (
        "band",
        "quantity",
        "rank",
        "exact",
        "independent",
        "varianceReduced",
        "varianceReducedCdfAtExact",
        "relativeError",
    ),
}
NON_NUMERIC_FIELDS = {"status", "quantity"}
INTEGER_FIELDS = {
    "band",
    "level",
    "target",
    "clears",
    "stonesIn",
    "seconds",
    "lootPity",
    "worstAttempts",
    "worstGold",
    "maximumLootWait",
    "careers",
    "seed",
    "completed",
    "insolvencies",
    "independentCompleted",
    "phaseOnePivots",
    "phaseTwoPivots",
    "tailRiskCuts",
    "planningNs",
    "simulationNs",
}


def read_results(path):
    result = defaultdict(list)
    with path.open(encoding="utf-8", newline="") as file:
        for kind, *values in csv.reader(file, delimiter="\t"):
            keys = FIELDS[kind]
            if len(values) != len(keys):
                raise ValueError(f"Malformed result row {kind}")
            result[kind].append(parse_row(kind, keys, values))
    return dict(result)


def parse_row(kind, keys, values):
    row = {}
    for key, value in zip(keys, values, strict=True):
        if key in NON_NUMERIC_FIELDS:
            row[key] = value
        elif key in INTEGER_FIELDS or (
            kind == "TAIL" and key in {"exact", "independent", "varianceReduced"}
        ):
            row[key] = int(value)
        else:
            parsed = float(value)
            if not math.isfinite(parsed):
                raise ArithmeticError(f"Non-finite {kind} evidence: {key}")
            row[key] = parsed
    return row


def tsv_dicts(path):
    with path.open(encoding="utf-8", newline="") as file:
        return list(csv.DictReader(file, delimiter="\t"))


def expected_states(item_level, target):
    states = []
    for tier in range(target):
        gold = 10 + 2 * item_level + 5 * tier * tier
        for misses in range(11):
            chance = max(1800, min(BASIS, BASIS - 420 * tier + 1000 * misses))
            states.append({"level": tier, "misses": misses, "bps": chance, "gold": gold})
            if chance == BASIS:
                break
    return states


def exact_inverse(states):
    size = len(states)
    first = {row["level"]: index for index, row in enumerate(states) if row["misses"] == 0}
    exact = []
    for _ in range(size):
        exact.append([Fraction(0)] * size)
    transitions = []
    for index, state in enumerate(states):
        success = Fraction(state["bps"], BASIS)
        successor = first.get(state["level"] + 1, size)
        arcs = [(successor, success)]
        if success < 1:
            arcs.append((index + 1, 1 - success))
        transitions.append(arcs)
    for index in reversed(range(size)):
        exact[index][index] = Fraction(1)
        for successor, probability in transitions[index]:
            if successor != size:
                add_weighted(exact[index], exact[successor], probability)
    matrix_norm = Fraction(0)
    largest_residual = Fraction(0)
    for index, row in enumerate(exact):
        matrix_norm = max(
            matrix_norm, 1 + sum(p for successor, p in transitions[index] if successor != size)
        )
        error = row.copy()
        error[index] -= 1
        for successor, probability in transitions[index]:
            if successor != size:
                add_weighted(error, exact[successor], -probability)
        largest_residual = max(largest_residual, sum(abs(value) for value in error))
    if largest_residual != 0:
        raise ArithmeticError("Independent Fraction inverse violated (I-Q)N=I")
    condition = matrix_norm * max(sum(row) for row in exact)
    return exact[0], condition, largest_residual


def add_weighted(destination, other_row, weight):
    for index, coordinate in enumerate(other_row):
        destination[index] += weight * coordinate


def integer_law(states, cost_kind):
    tiers = defaultdict(list)
    for state in states:
        tiers[state["level"]].append(state)
    law = {0: 1}
    denominator = 1
    for row in tiers.values():
        weights = level_integer_weights(row)
        cost_per_attempt = 1 if cost_kind == "attempts" else row[0]["gold"]
        law = combine_integer_laws(law, weights, cost_per_attempt)
        denominator *= BASIS ** len(row)
    if sum(law.values()) != denominator:
        raise ArithmeticError("Integer convolution lost probability mass")
    return law, denominator


def level_integer_weights(states):
    raw_failure_product = 1
    weights = []
    for index, row in enumerate(states):
        remaining_power = len(states) - index - 1
        weight = raw_failure_product * row["bps"] * BASIS**remaining_power
        weights.append(weight)
        raw_failure_product *= BASIS - row["bps"]
    return weights


def combine_integer_laws(previous, weights, cost_per_attempt):
    combined = defaultdict(int)
    for past_cost, past_mass in previous.items():
        for attempts, next_mass in enumerate(weights, 1):
            combined[past_cost + cost_per_attempt * attempts] += past_mass * next_mass
    return combined


def compare_pmf(path, exact, denominator):
    java = tsv_dicts(path)
    if {int(row["cost"]) for row in java} != exact.keys():
        raise ArithmeticError("PMF support differs from independent exact integer model")
    errors = []
    prefix = 0
    largest_cdf_error = 0
    for row in java:
        exact_weight = exact[int(row["cost"])]
        prefix += exact_weight
        pmf_error = abs(Fraction(row["pmf"]) - Fraction(exact_weight, denominator))
        errors.append(float(pmf_error))
        cdf_error = abs(Fraction(row["cdf"]) - Fraction(prefix, denominator))
        largest_cdf_error = max(largest_cdf_error, float(cdf_error))
    mean = Fraction(sum(cost * weight for cost, weight in exact.items()), denominator)
    second = Fraction(sum(cost * cost * weight for cost, weight in exact.items()), denominator)
    return {
        "pmfMaxAbsError": max(errors),
        "pmfTotalVariationError": 0.5 * sum(errors),
        "cdfMaxAbsError": largest_cdf_error,
        "expectationRational": str(mean),
        "varianceRational": str(second - mean * mean),
        "costQuantiles": [integer_quantile(exact, denominator, rank) for rank in QUANTILES],
        "supportSize": len(exact),
    }


def integer_quantile(exact, denominator, rank):
    prefix = 0
    for cost, weight in sorted(exact.items()):
        prefix += weight
        if prefix * rank.denominator >= rank.numerator * denominator:
            return cost
    raise ArithmeticError("Empty exact probability tail")


def near(actual, expected, relative=1e-12):
    converted = float(expected)
    if abs(actual - converted) > relative * max(1, abs(converted)):
        raise ArithmeticError(f"Numeric cross-check failed: {actual!r} is not {converted!r}")


def verify_band(directory, band, chain, quantiles):
    index = band["band"]
    exported = tsv_dicts(directory / f"states_{index}.tsv")
    exported = [{key: int(value) for key, value in row.items()} for row in exported]
    states = expected_states(band["level"], band["target"])
    if exported != states:
        raise ArithmeticError("Java and independent authoritative basis-point states differ")
    fundamental_row, condition, residual = exact_inverse(states)
    near(chain["conditionInfinity"], condition)
    exact_attempts = sum(fundamental_row)
    gold_fees = [state["gold"] for state in states]
    exact_gold = dot(fundamental_row, gold_fees)
    near(chain["expectedAttempts"], exact_attempts)
    near(chain["expectedGold"], exact_gold)
    if chain["inverseResidual"] >= LIMIT_INVERSE or chain["absorptionResidual"] >= LIMIT_INVERSE:
        raise ArithmeticError("Java matrix residual exceeds the written budget")
    report = {
        "band": index,
        "conditionRational": str(condition),
        "exactInverseResidual": str(residual),
    }
    check_distributions(directory, chain, quantiles, states, report)
    return report


def check_distributions(directory, chain, quantiles, states, report):
    for label, mean, variance in (
        ("attempts", "expectedAttempts", "attemptVariance"),
        ("gold", "expectedGold", "goldVariance"),
    ):
        exact, denominator = integer_law(states, label)
        audited = compare_pmf(directory / f"{label}_{report['band']}.tsv", exact, denominator)
        near(chain[mean], Fraction(audited["expectationRational"]))
        near(chain[variance], Fraction(audited["varianceRational"]))
        metric_name = "attempts_or_stones" if label == "attempts" else label
        actual = [row["exact"] for row in quantiles if row["quantity"] == metric_name]
        if actual != audited["costQuantiles"] or audited["cdfMaxAbsError"] >= LIMIT_INVERSE:
            raise ArithmeticError("Exact quantile or CDF failed cross-check")
        report[label] = audited


def dot(left, right):
    return sum(a * b for a, b in zip(left, right, strict=True))


def verify_lp(path):
    with path.open(encoding="utf-8", newline="") as file:
        rows = list(csv.reader(file, delimiter="\t"))
    with localcontext() as context:
        context.prec = 70
        data = []
        for row in rows:
            data.append([Decimal.from_float(float(value)) for value in row[1:]])
        objective, primal, dual, bounds = data[:4]
        constraints = data[4:]
        if len(constraints) != len(bounds) or len(dual) != len(bounds):
            raise ValueError("LP evidence dimension mismatch")
        slack = [bound - dot(row, primal) for bound, row in zip(bounds, constraints, strict=True)]
        transpose = zip(*constraints, strict=True)
        dual_slack = [
            dot(column, dual) - coefficient
            for column, coefficient in zip(transpose, objective, strict=True)
        ]
        components = certificate_errors(primal, dual, slack, dual_slack, objective, bounds)
        if max(components.values()) >= LIMIT_KKT:
            raise ArithmeticError(
                f"Binary-exact input LP certificate exceeds required tolerance: {components!r}"
            )
    evidence = {"rows": len(bounds), "columns": len(objective), "decimalPrecision": 70}
    return evidence | {name: float(residual) for name, residual in components.items()}


def certificate_errors(primal, dual, slack, dual_slack, objective, bounds):
    complementary_rows = (abs(x * y) for x, y in zip(slack, dual, strict=True))
    complementary_columns = (abs(x * y) for x, y in zip(primal, dual_slack, strict=True))
    return {
        "primalViolation": max(Decimal(0), -min(primal), -min(slack)),
        "dualViolation": max(Decimal(0), -min(dual), -min(dual_slack)),
        "complementarity": max(max(complementary_rows), max(complementary_columns)),
        "gap": abs(dot(primal, objective) - dot(dual, bounds)),
    }


def verify_gate(results):
    summary = results["SUMMARY"][0]
    cases = summary["careers"]
    if (
        cases != 100_000
        or summary["completed"] != cases
        or summary["independentCompleted"] != cases
    ):
        raise ArithmeticError("Missing complete paired and independent full careers")
    if summary["insolvencies"] or abs(summary["netShare"]) > 0.05:
        raise ArithmeticError("Modeled portfolio did not pass gold solvency and inflation gates")
    for band in results["BAND"]:
        if band["upperExpectedNetShare"] > 0.05 + 1e-11:
            raise ArithmeticError("Advisory budget tail certificate exceeds 5%")
    for metric in results["MC"]:
        if metric["relativeError"] >= LIMIT_MC or metric["combinedVarianceReduction"] < 4:
            raise ArithmeticError("MC hard gate missed")
    for quantile in results["TAIL"]:
        if quantile["relativeError"] >= LIMIT_MC:
            raise ArithmeticError("Quantile hard gate missed")


def crosscheck(directory, results):
    verify_gate(results)
    exact = []
    for band, chain in zip(results["BAND"], results["CHAIN"], strict=True):
        quantiles = [row for row in results["TAIL"] if row["band"] == band["band"]]
        exact.append(verify_band(directory, band, chain, quantiles))
    return {
        "markovIntegerAndRational": exact,
        "simplexKktDecimal": verify_lp(directory / "linear.tsv"),
    }
