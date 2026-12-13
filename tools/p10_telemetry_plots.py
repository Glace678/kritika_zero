"""High-resolution validation plates. Curves use only measured anonymous cohorts or solved chains.
Evidence is display-scaled in bits. Synthetic fault detection is not real-world detection accuracy.
"""

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np
from scipy.stats import chi2

INK = "#173553"
MUTED = "#4e6783"
SEA = "#007f83"
ORANGE = "#b84621"
GRID = "#dce5eb"


def frame(label, title, subtitle):
    fig, ax = plt.subplots(figsize=(11.2, 6.5), facecolor="white")
    fig.subplots_adjust(left=0.117, right=0.955, top=0.729, bottom=0.17)
    fig.text(
        0.065,
        0.932,
        "KRITIKA    /    QUANTITATIVE VERIFICATION     •     04." + label,
        color=SEA,
        fontsize=10,
        weight="bold",
    )
    fig.text(0.065, 0.846, title, fontsize=21, color=INK, weight="bold")
    fig.text(0.065, 0.788, subtitle, fontsize=11, color=MUTED)
    ax.grid(True, color=GRID, lw=0.65)
    ax.set_axisbelow(True)
    ax.spines[["top", "right"]].set_visible(False)
    ax.spines[["bottom", "left"]].set_color(GRID)
    ax.tick_params(colors=MUTED, labelsize=10)
    return fig, ax


def save(fig, out, name, footnote):
    fig.text(0.065, 0.05, footnote, fontsize=9.5, color=MUTED)
    fig.savefig(out / (name + ".png"), dpi=260, metadata={"Software": "Phase 10 numeric audit"})
    plt.close(fig)


def qq(out, distances):
    fig, axis = frame(
        "01",
        "Innovation energy under a known Gaussian model",
        "100,000 received observations  /  independent process noise  /  three measured axes",
    )
    levels = np.r_[np.linspace(0.001, 0.98, 110), 1 - np.geomspace(0.02, 0.0001, 80)]
    ideal = chi2.ppf(levels, 3)
    observed = np.quantile(distances, levels)
    limit = max(observed.max(), ideal.max()) * 1.03
    axis.plot([0, limit], [0, limit], lw=1.4, ls="--", color=ORANGE, label="Theoretical diagonal")
    axis.scatter(ideal, observed, s=13, color=SEA, label="Java EKF quantiles")
    axis.set(
        xlim=(0, limit),
        ylim=(0, limit),
        xlabel="Theoretical quantile  •  χ²(3)",
        ylabel="Measured squared Mahalanobis distance",
    )
    axis.legend(frameon=False, loc="upper left")
    save(
        fig,
        out,
        "innovation_qq",
        "This diagnostic uses zero drag. Nonlinear, non-Gaussian player runs are evaluated separately.",
    )


def arl(out, rows):
    fig, axis = frame(
        "02",
        "Long-run delay versus threshold",
        "Exact rational renewal  /  two-sided paired Markov states  /  rare-event simulation",
    )
    levels = [row["height"] for row in rows]
    for key, label, color in (
        ("one_arl0", "Null, one tail", SEA),
        ("one_arl1", "Shift, one tail", ORANGE),
    ):
        axis.semilogy(levels, [row[key] for row in rows], color=color, lw=2.1, label=label)
    axis.semilogy(
        levels, [row["two_arl0"] for row in rows], color=INK, ls="--", label="Null, competing tails"
    )
    for key, label, color in (
        ("importance_arl0", "Null, importance sampled", SEA),
        ("regeneration_arl1", "Shift, sampled", ORANGE),
    ):
        axis.scatter(
            levels,
            [row[key] for row in rows],
            color=color,
            facecolor="white",
            s=36,
            label=label,
            zorder=5,
        )
    axis.set(xlabel="Page height  •  bits", ylabel="Expected windows to crossing  •  log scale")
    axis.set_xticks(levels)
    axis.legend(loc="upper left", frameon=False, ncols=2, fontsize=9)
    save(
        fig,
        out,
        "arl_renewal",
        "Independent Bernoulli tail model only. No finite-epoch lifetime guarantee is inferred from ARL.",
    )


def roc_plate(out, curves):
    fig, axis = frame(
        "03",
        "Discrimination in a controlled replay",
        "2,000 reference streams  /  1,920 synthetic faults  /  monotone evidence at two checkpoints",
    )
    axis.plot([0, 1], [0, 1], lw=1, ls="--", color=MUTED, label="Chance reference")
    for key, how, color in (
        ("bits_final", "End of replay", SEA),
        ("bits_at_12", "12 observations after change", ORANGE),
    ):
        false, true, area = curves[key]
        axis.step(false, true, where="post", color=color, lw=2.3, label=f"{how}   AUC {area:.5f}")
    axis.set(
        xlim=(-0.018, 1.01),
        ylim=(-0.03, 1.04),
        xlabel="False-positive fraction",
        ylabel="Detected fraction",
    )
    axis.legend(frameon=False, loc="lower right")
    save(
        fig,
        out,
        "synthetic_roc",
        "Fault magnitudes are deliberately large. No estimate of live prevalence or generalization follows.",
    )


def delays(out, values):
    fig, axis = frame(
        "04",
        "Observed time to a statistical review",
        "Each point averages 192 synthetic streams. Whiskers show the observed range, not a confidence band.",
    )
    fig.subplots_adjust(left=0.285)
    for row, (name, sample) in enumerate(
        sorted(values.items(), key=lambda entry: entry[1]["mean_delay"])
    ):
        axis.hlines(row, sample["min"], sample["max"], color=GRID, lw=4)
        color = ORANGE if sample["change_after_observations"] else SEA
        axis.scatter(sample["mean_delay"], row, color=color, s=50)
        axis.text(
            sample["max"] + 0.6, row, f"{sample['mean_delay']:.2f}", va="center", fontsize=9, color=MUTED
        )
    order = sorted(values, key=lambda key: values[key]["mean_delay"])
    axis.set_yticks(np.arange(len(order)), [label.replace("_", " ").title() for label in order])
    axis.set_xlim(0, max(sample["max"] for sample in values.values()) + 5)
    axis.set_xlabel("Completed windows after onset")
    save(
        fig,
        out,
        "detection_delay",
        "Orange marks delayed changes. Review is an aggregate statistic; no account action is connected.",
    )


def plot_all(out, distribution, curves, rows, faults):
    qq(out, distribution)
    arl(out, rows)
    roc_plate(out, curves)
    delays(out, faults)
