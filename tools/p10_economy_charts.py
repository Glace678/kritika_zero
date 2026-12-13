"""Generate reproducible charts for the audited Phase 10 economy scenario.

Curves use exact modeled distributions or exported simulation results, not telemetry
from a live MMORPG account. Charts annotate stage levels and the cumulative route ledger.
"""

from collections import defaultdict
import csv

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib.ticker import FuncFormatter

from p10_economy_verify import tsv_dicts

COLORS = ("#168582", "#455DC9", "#B8506C", "#8C5D18")
BAND_LABELS = ("Lv1-15", "Lv16-35", "Lv36-55", "Lv56-70")


def look_and_feel():
    plt.rcParams.update(
        {
            "font.family": "DejaVu Sans",
            "font.size": 11,
            "axes.spines.right": False,
            "axes.spines.top": False,
            "axes.titleweight": "bold",
            "axes.labelcolor": "#1E3148",
            "axes.edgecolor": "#AAB6C3",
            "axes.grid": True,
            "grid.alpha": 0.25,
            "figure.facecolor": "#FFFFFF",
            "legend.frameon": False,
            "savefig.dpi": 180,
        }
    )


def survival(path):
    rows = tsv_dicts(path)
    tail = 0.0
    coordinates = []
    for row in reversed(rows):
        cost = int(row["cost"])
        tail += float(row["pmf"])
        if tail >= 1e-6:
            coordinates.append((cost, tail))
    return list(reversed(coordinates))


def title(figure, text, subtitle):
    figure.text(0.075, 0.95, text, fontsize=21, color="#13314B", weight="bold")
    figure.text(0.075, 0.905, subtitle, fontsize=10.5, color="#4B6179")


def tails_plot(results_dir, results, destination):
    figure, (stones, gold) = plt.subplots(1, 2, figsize=(12, 6.4))
    figure.subplots_adjust(left=0.075, right=0.97, bottom=0.14, top=0.825, wspace=0.25)
    title(
        figure,
        "Enhancement: the right tail matters",
        "Analytical Solo blessing model, before salvage. Each tier uses one stone per attempt.",
    )
    for band in results["BAND"]:
        index = band["band"]
        label = f"Lv{band['level']} to +{band['target']}"
        for axis, kind in ((stones, "attempts"), (gold, "gold")):
            support, probabilities = zip(
                *survival(results_dir / f"{kind}_{index}.tsv"), strict=True
            )
            axis.step(support, probabilities, where="pre", color=COLORS[index], lw=2, label=label)
    for axis, label in ((stones, "Attempts / bound stones"), (gold, "Gold paid")):
        axis.set_xlabel(label)
        axis.set_ylabel("Probability cost is at least x")
        axis.set_yscale("log")
        axis.set_ylim(5e-6, 1.2)
        axis.set_title(label, loc="left", fontsize=13)
        axis.legend(loc="upper right", fontsize=8.5)
    for row in results["TAIL"]:
        if row["band"] == 3 and row["quantity"] == "gold":
            value = row["exact"]
            gold.axvline(value, color=COLORS[3], linewidth=0.7, alpha=0.45)
            gold.annotate(
                f"P{row['rank'] * 100:g}  {value:,}",
                (value, 1 - row["rank"]),
                xytext=(4, -7),
                textcoords="offset points",
                fontsize=8,
                color="#694711",
            )
    figure.text(
        0.075,
        0.035,
        "Tail lines come from full finite-support PMFs, not percentile interpolation.",
        fontsize=9,
        color="#4B6179",
    )
    figure.savefig(destination)
    plt.close(figure)


def bracket_for(level):
    return sum(level > upper for upper in (15, 35, 55))


def per_level_gold(catalog_path, results):
    inflow = defaultdict(float)
    outflow = defaultdict(float)
    source = defaultdict(float)
    with catalog_path.open(newline="", encoding="utf-8") as file:
        for row in csv.DictReader(file, delimiter="\t"):
            level = int(row["level"])
            band = results["BAND"][bracket_for(level)]
            center = (int(row["low"]) + int(row["high"])) / 2
            expected = int(row["bonus"]) + int(row["draws"]) * float(row["probability"]) * center
            fraction = expected / band["baselineGold"]
            source[level] += expected
            inflow[level] += fraction * band["optimizedInflow"]
            outflow[level] += fraction * (band["shop"] + band["repair"])
    for band in results["BAND"]:
        milestone = band["level"]
        outflow[milestone] += band["enhancement"] + band["salvage"]
    return source, inflow, outflow


def prefix(levels, changes):
    total = 0
    result = []
    for level in levels:
        total += changes[level]
        result.append(total)
    return result


def budget_plot(catalog_path, results, destination):
    levels = range(1, 71)
    source, inflow, outflow = per_level_gold(catalog_path, results)
    changes = [inflow[level] - outflow[level] for level in levels]
    figure, (cumulative, balance) = plt.subplots(2, 1, sharex=True, figsize=(12, 7.5))
    figure.subplots_adjust(left=0.09, right=0.965, bottom=0.114, top=0.82, hspace=0.32)
    with catalog_path.open(newline="", encoding="utf-8") as file:
        clears = list(csv.DictReader(file, delimiter="\t"))
    farm_runs = sum(row["level"] == "70" and row["xp"] == "0" for row in clears)
    subtitle = f"Offline solo scenario · Level at clear entry · {len(clears)} clears, {farm_runs} after Lv70"
    title(figure, "Lv1-70: gold sources and sinks", subtitle)
    cumulative.plot(
        levels,
        prefix(levels, source),
        color="#9DABC0",
        linestyle="--",
        linewidth=1.5,
        label="Baseline: expected S-card value + Solo bonus",
    )
    cumulative.plot(
        levels,
        prefix(levels, inflow),
        color=COLORS[1],
        linewidth=2.3,
        label="Proposed expected inflow",
    )
    cumulative.plot(
        levels, prefix(levels, outflow), color=COLORS[0], linewidth=2.3, label="Planned sinks"
    )
    cumulative.set_ylabel("Cumulative gold")
    cumulative.yaxis.set_major_formatter(
        FuncFormatter(lambda value, _index: f"{value / 1000:.0f}k")
    )
    cumulative.legend(loc="upper left", fontsize=9)
    colors = [COLORS[0] if change >= 0 else COLORS[2] for change in changes]
    balance.bar(levels, changes, color=colors)
    balance.axhline(0, linewidth=0.7, color="#526477")
    balance.set_ylabel("Local net gold")
    balance.set_xlabel("Character level when starting the modeled clear")
    balance.set_xticks((1, 10, 15, 20, 30, 35, 40, 50, 55, 60, 70))
    for boundary in (15, 35, 55):
        for axis in (cumulative, balance):
            axis.axvline(boundary + 0.5, color="#91A4BA", linewidth=0.7, alpha=0.55)
    figure.text(
        0.09,
        0.028,
        "Milestone enhancement and salvage are posted at the band end. "
        "A flat segment can mean an XP level was passed mid-clear.",
        fontsize=9,
        color="#4B6179",
    )
    figure.savefig(destination)
    plt.close(figure)


def mc_plot(results, destination):
    figure, (error, reduction) = plt.subplots(1, 2, figsize=(12, 6.4))
    figure.subplots_adjust(left=0.075, right=0.975, bottom=0.18, top=0.82, wspace=0.22)
    title(
        figure,
        "Monte Carlo: same number of careers, less noise",
        "100,000 independent baseline careers vs 50,000 antithetic pairs with a proxy control",
    )
    for index, label in enumerate(BAND_LABELS):
        rows = [row for row in results["MC"] if row["band"] == index]
        positions = [group + (index - 1.5) * 0.18 for group in range(len(rows))]
        relative_errors = [100 * row["relativeError"] for row in rows]
        factors = [row["combinedVarianceReduction"] for row in rows]
        error.bar(positions, relative_errors, width=0.16, label=label, color=COLORS[index])
        reduction.bar(positions, factors, width=0.16, label=label, color=COLORS[index])
    error.axhline(0.15, linewidth=1.1, color="#B53D46", linestyle="--", label="0.15% gate")
    reduction.axhline(4, linewidth=1.1, color="#B53D46", linestyle="--", label="4x gate")
    reduction.set_yscale("log")
    error.set_ylabel("Relative deviation from exact (%)")
    reduction.set_ylabel("Estimation variance reduction (x)")
    for axis in (error, reduction):
        axis.set_xticks(range(4), ("Stones", "Gold", "Stone var.", "Gold var."))
        axis.legend(fontsize=8.4, ncol=2)
    figure.text(
        0.075,
        0.045,
        "Variance-estimator standard errors use the empirical influence-function "
        "covariance within independent sampling units.",
        fontsize=9,
        color="#4B6179",
    )
    figure.savefig(destination)
    plt.close(figure)


def build_charts(results_dir, catalog_dir, results, output):
    look_and_feel()
    tails_plot(results_dir, results, output / "economy_enhancement_cost_tails.png")
    budget_plot(catalog_dir / "route.tsv", results, output / "economy_lv1_70_gold_budget.png")
    mc_plot(results, output / "economy_monte_carlo_variance.png")
