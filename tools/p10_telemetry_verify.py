"""Independent dense-matrix, distribution and sequential audits of numeric replay data.
Usage: python3 tools/p10_telemetry_verify.py <work-directory> <empty-report-directory>.
No session identifiers or game files are read by this phase. Units and assumptions: TELEMETRY_PROOF.md.
"""

import argparse
import csv
import hashlib
import json
import math
from collections import defaultdict
from fractions import Fraction
from pathlib import Path

import numpy as np
from scipy.stats import chi2, kstest, rankdata

from p10_telemetry_arl import information_bound, markov_audit, one_side_exact, wald
from p10_telemetry_plots import plot_all


def dense_step(state, covariance, dt, measurement, variance):
    # Full 6x6 Joseph equation, independent of the Java scalar Schur implementation.
    eye = np.eye(3)
    zero = np.zeros((3, 3))
    transition = np.block([[eye, dt * eye], [zero, eye]])
    process = np.kron(np.array([[dt**3 / 3, dt**2 / 2], [dt**2 / 2, dt]]), eye)
    sensor = np.hstack([eye, zero])
    prediction = transition @ state
    posterior = transition @ covariance @ transition.T + process
    residual = measurement - sensor @ prediction
    innovation = sensor @ posterior @ sensor.T + variance * eye
    gain = np.linalg.solve(innovation, sensor @ posterior).T
    left = np.eye(6) - gain @ sensor
    joseph = left @ posterior @ left.T + variance * (gain @ gain.T)
    updated = prediction + gain @ residual
    distance = residual @ np.linalg.solve(innovation, residual)
    return updated, joseph, distance


def check_trajectory(output):
    raw = np.loadtxt(output / "linear.tsv", skiprows=1)
    assert raw.shape == (100_000, 13) and np.isfinite(raw).all() and np.min(raw[:, 12]) > 0
    state = np.zeros(6)
    covariance = 1e-12 * np.eye(6)
    clock = 0
    state_gap = distance_gap = 0.0
    smallest = math.inf
    for row in raw[:4096]:
        dt = (row[0] - clock) * 1e-9
        clock = row[0]
        state, covariance, distance = dense_step(state, covariance, dt, row[1:4], row[4])
        distance_gap = max(distance_gap, abs(distance - row[5]))
        state_gap = max(state_gap, float(np.max(abs(state - row[6:12]))))
        smallest = min(smallest, float(np.linalg.eigvalsh(covariance).min()))
    assert state_gap < 1e-8 and distance_gap < 1e-7 and smallest > 0
    values = np.sort(raw[:, 5])
    fit = kstest(values, chi2(df=3).cdf)
    assert fit.statistic < 0.01 and abs(values.mean() - 3) < 0.06
    return values, {
        "n": len(raw),
        "dense_rows": 4096,
        "min_schur_pivot": float(np.min(raw[:, 12])),
        "dense_min_eigenvalue": smallest,
        "max_abs_distance_error": float(distance_gap),
        "max_abs_state_error": state_gap,
        "mean": float(values.mean()),
        "ks_d": float(fit.statistic),
        "ks_p": float(fit.pvalue),
    }


def load_table(path):
    with path.open(encoding="utf-8") as source:
        return list(csv.DictReader(source, delimiter="\t"))


def roc(negative, positive):
    scores = np.concatenate([negative, positive])
    labels = np.r_[np.zeros(len(negative), dtype=int), np.ones(len(positive), dtype=int)]
    order = np.argsort(-scores, kind="stable")
    ending = np.r_[np.nonzero(np.diff(scores[order]))[0], len(scores) - 1]
    false = np.r_[0, np.cumsum(1 - labels[order])[ending]] / len(negative)
    true = np.r_[0, np.cumsum(labels[order])[ending]] / len(positive)
    ranks = rankdata(scores)
    numerator = ranks[len(negative) :].sum() - len(positive) * (len(positive) + 1) / 2
    return false, true, float(numerator / (len(positive) * len(negative)))


def summarize_faults(rows):
    groups = defaultdict(list)
    for row in rows:
        groups[row["scenario"]].append(row)
    assert len(groups) == 10
    result = {}
    for name, samples in groups.items():
        observed = np.array([int(row["delay"]) for row in samples])
        assert len(samples) == 192 and observed.min() > 0
        rate = float(np.mean([float(row["tail_fraction"]) for row in samples]))
        mixture = float(samples[0]["mixture"])
        onset = int(samples[0]["steady"])
        # Independent indicator comparator. Real synthetic observations may have serial correlation.
        forecast = wald(rate)
        comparator = float(one_side_exact(52, Fraction(str(rate))))
        assert not onset or observed.min() >= 1
        result[name] = {
            "replications": len(samples),
            "detected": int(np.count_nonzero(observed > 0)),
            "change_after_observations": onset,
            "synthetic_mixture": mixture,
            "empirical_signed_tail_rate": rate,
            "mean_delay": float(observed.mean()),
            "mean_se": float(observed.std(ddof=1) / math.sqrt(len(samples))),
            "min": int(observed.min()),
            "max": int(observed.max()),
            "iid_wald_information_floor_at_estimated_rate": information_bound(rate),
            "iid_wald_duration_at_estimated_rate": forecast["duration"],
            "iid_zero_state_page_delay_at_estimated_rate": comparator,
        }
    return result


def populations(work):
    legal = load_table(work / "legal.tsv")
    faults = load_table(work / "faults.tsv")
    assert len(legal) == 2000 and len(faults) == 1920
    assert all(sample["review"] == "false" for sample in legal)
    assert len({sample["profile"] for sample in legal}) == 32
    curves = {}
    for key in ("bits_at_12", "bits_final"):
        first = [float(row[key]) for row in legal]
        second = [float(row[key]) for row in faults]
        curves[key] = roc(first, second)
    stats = json.loads((work / "population.json").read_text())
    assert stats["first_passages"] == stats["bh"] == stats["by"] == stats["ban_row_change"] == 0
    return stats, summarize_faults(faults), curves


def verify(work, out):
    out.mkdir(parents=True, exist_ok=True)
    distribution, diagnostic = check_trajectory(work)
    healthy, faults, curves = populations(work)
    sequential = markov_audit()
    plot_all(out, distribution, curves, sequential["page"], faults)
    files = (
        "legal.tsv",
        "faults.tsv",
        "linear.tsv",
        "profiles.json",
        "population.json",
        "fault_family.txt",
    )
    digests = {name: hashlib.sha256((work / name).read_bytes()).hexdigest() for name in files}
    report = {
        "source": "Synthetic analytic controls and user-provided class/skill tables. Not a live player dataset.",
        "profiles": json.loads((work / "profiles.json").read_text()),
        "legal": healthy,
        "faults": faults,
        "fault_family": (work / "fault_family.txt").read_text().strip(),
        "gaussian_maintenance_check": diagnostic,
        "renewal": sequential,
        "auc": {label: result[2] for label, result in curves.items()},
        "generated_sha256": digests,
    }
    content = json.dumps(report, sort_keys=True, allow_nan=False, indent=2) + "\n"
    (out / "telemetry.json").write_text(content, encoding="utf-8")
    for name in ("legal.tsv", "faults.tsv"):
        (out / name).write_bytes((work / name).read_bytes())
    print(json.dumps(diagnostic))
    print("PASS: EKF, rank/BH, 16,000 null lanes, 1,920 faults, sequential renewal")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    verify(args.work, args.output)
