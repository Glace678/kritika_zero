# 【模块职责】执行 L112 双模式强化蒙特卡洛仿真、基线比对并输出带差异摘要的 JSON 报告。
# 【上游入口与下游输出】CLI 或测试调用；消费 l112_enhance_models 输出各模式仿真结果与差异告警。
# 【线程模型与不变量】每次运行使用显式种子隔离随机流；绝不修改服务端源码、Lua 或基线文件。
# 【安全修改指南】保持 CLI 参数与 JSON 键兼容；修改后运行 pytest test_l112_enhance_models.py。
"""Monte Carlo runner and CLI for L112 explicit dual-mode enhancement simulation."""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
import math
from pathlib import Path
import random
import sys

_HERE = Path(__file__).resolve().parent
if str(_HERE) not in sys.path:
    sys.path.insert(0, str(_HERE))

from l112_enhance_models import (
    DEFAULT_MILESTONES,
    SOLO_FEE_FORMULA_ID,
    EnhanceModel,
    MilestoneMoments,
    build_divergence_summary,
    compute_milestone_moments,
    get_enhance_model,
    milestone_key,
    solo_enhance_fee,
    validate_enhance_fee_config,
)

VALID_CLI_MODELS = ("legacy_chain", "zenith_prd", "both")


@dataclass(frozen=True)
class MonteCarloSummary:
    """Monte Carlo sample estimates and convergence metrics for one milestone."""

    samples: int
    seed: int
    mean_attempts: float
    attempts_std_error: float
    attempts_rel_error: float
    mean_gold: float
    gold_std_error: float
    gold_rel_error: float
    mean_binding_stones: float

    def to_dict(self) -> dict[str, object]:
        return {
            "samples": self.samples,
            "seed": self.seed,
            "mean_attempts": self.mean_attempts,
            "attempts_std_error": self.attempts_std_error,
            "attempts_rel_error": self.attempts_rel_error,
            "mean_gold": self.mean_gold,
            "gold_std_error": self.gold_std_error,
            "gold_rel_error": self.gold_rel_error,
            "mean_binding_stones": self.mean_binding_stones,
        }


def simulate_milestone(
    model: EnhanceModel,
    item_level: int,
    target_enh: int,
    samples: int,
    seed: int,
    analytical: MilestoneMoments | None = None,
) -> MonteCarloSummary:
    """Run exact step-by-step Monte Carlo trials for +0 -> +target_enh."""
    if samples < 1:
        raise ValueError("samples must be >= 1")
    exact = analytical or compute_milestone_moments(model, item_level, target_enh)
    level_chances = tuple(model.level_chances(enh) for enh in range(target_enh))
    level_fees = tuple(solo_enhance_fee(item_level, enh) for enh in range(target_enh))
    rand = random.Random(seed).random
    sum_att = 0.0
    sum_att_sq = 0.0
    sum_gold = 0.0
    sum_gold_sq = 0.0
    for _ in range(samples):
        att, gold = _roll_single_gear(level_chances, level_fees, rand)
        sum_att += att
        sum_att_sq += att * att
        sum_gold += gold
        sum_gold_sq += gold * gold
    return _build_mc_summary(samples, seed, sum_att, sum_att_sq, sum_gold, sum_gold_sq, exact)


def _roll_single_gear(
    level_chances: tuple[tuple[float, ...], ...],
    level_fees: tuple[int, ...],
    rand: object,
) -> tuple[int, int]:
    total_att = 0
    total_gold = 0
    for chances, fee in zip(level_chances, level_fees):
        for prob in chances:
            total_att += 1
            total_gold += fee
            if prob >= 1.0 or rand() < prob:
                break
    return total_att, total_gold


def _build_mc_summary(
    samples: int,
    seed: int,
    sum_att: float,
    sum_att_sq: float,
    sum_gold: float,
    sum_gold_sq: float,
    exact: MilestoneMoments,
) -> MonteCarloSummary:
    inv_n = 1.0 / samples
    mean_att = sum_att * inv_n
    mean_gold = sum_gold * inv_n
    var_att = max(0.0, sum_att_sq * inv_n - mean_att * mean_att)
    var_gold = max(0.0, sum_gold_sq * inv_n - mean_gold * mean_gold)
    att_se = math.sqrt(var_att * inv_n)
    gold_se = math.sqrt(var_gold * inv_n)
    att_rel = abs(mean_att - exact.expected_attempts) / exact.expected_attempts
    gold_rel = abs(mean_gold - exact.expected_gold) / exact.expected_gold
    return MonteCarloSummary(
        samples=samples,
        seed=seed,
        mean_attempts=mean_att,
        attempts_std_error=att_se,
        attempts_rel_error=att_rel,
        mean_gold=mean_gold,
        gold_std_error=gold_se,
        gold_rel_error=gold_rel,
        mean_binding_stones=mean_att,
    )


def _load_benchmark_chains(benchmark_path: Path) -> dict[str, dict[str, float]]:
    payload = json.loads(benchmark_path.read_text(encoding="utf-8"))
    results = payload["results"]
    mapping: dict[str, dict[str, float]] = {}
    for band, chain in zip(results["BAND"], results["CHAIN"]):
        key = milestone_key(int(band["level"]), int(band["target"]))
        mapping[key] = {
            "expected_attempts": float(chain["expectedAttempts"]),
            "expected_gold": float(chain["expectedGold"]),
        }
    return mapping


def _simulate_single_mode(
    model_name: str,
    samples: int,
    seed: int,
    milestones: tuple[tuple[int, int], ...],
    benchmark_chains: dict[str, dict[str, float]] | None,
) -> dict[str, object]:
    model = get_enhance_model(model_name)
    entries: dict[str, object] = {}
    for idx, (item_level, target_enh) in enumerate(milestones):
        key = milestone_key(item_level, target_enh)
        exact = compute_milestone_moments(model, item_level, target_enh)
        mc = simulate_milestone(model, item_level, target_enh, samples, seed + idx * 1009, exact)
        record: dict[str, object] = {
            "analytical": exact.to_dict(),
            "monte_carlo": mc.to_dict(),
        }
        if benchmark_chains and model_name == "legacy_chain" and key in benchmark_chains:
            bench = benchmark_chains[key]
            record["benchmark_comparison"] = {
                "benchmark_attempts": bench["expected_attempts"],
                "benchmark_gold": bench["expected_gold"],
                "analytical_attempts_rel_error": (
                    abs(exact.expected_attempts - bench["expected_attempts"])
                    / bench["expected_attempts"]
                ),
                "analytical_gold_rel_error": (
                    abs(exact.expected_gold - bench["expected_gold"]) / bench["expected_gold"]
                ),
                "monte_carlo_gold_rel_error": (
                    abs(mc.mean_gold - bench["expected_gold"]) / bench["expected_gold"]
                ),
            }
        entries[key] = record
    return entries


def run_simulation_report(
    enhance_model: str = "both",
    samples: int = 50_000,
    seed: int = 93_375_703,
    fee_formula: str = SOLO_FEE_FORMULA_ID,
    enhance_lua_path: Path | None = None,
    benchmark_path: Path | None = None,
    milestones: tuple[tuple[int, int], ...] = DEFAULT_MILESTONES,
) -> dict[str, object]:
    """Run L112 dual-mode enhancement simulation and return structured JSON report."""
    if enhance_model not in VALID_CLI_MODELS:
        raise ValueError(
            f"Unsupported enhance_model={enhance_model!r}; expected one of {VALID_CLI_MODELS}"
        )
    fee_config = validate_enhance_fee_config(fee_formula, enhance_lua_path)
    benchmark_chains = _load_benchmark_chains(benchmark_path) if benchmark_path else None
    selected = ("legacy_chain", "zenith_prd") if enhance_model == "both" else (enhance_model,)
    models_out = {
        name: _simulate_single_mode(
            name, samples, seed + offset * 100_003, milestones, benchmark_chains
        )
        for offset, name in enumerate(selected)
    }
    return {
        "enhance_model": enhance_model,
        "fee_config": fee_config,
        "samples": samples,
        "seed": seed,
        "models": models_out,
        "enhance_divergence_summary": build_divergence_summary(milestones),
    }


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="L112 explicit dual-mode enhancement engine (legacy_chain vs zenith_prd)."
    )
    parser.add_argument(
        "--enhance-model",
        choices=VALID_CLI_MODELS,
        default="both",
        help="Enhancement probability model to simulate (default: both).",
    )
    parser.add_argument("--samples", type=int, default=50_000, help="Monte Carlo trials per band.")
    parser.add_argument("--seed", type=int, default=93_375_703, help="Deterministic PRNG seed.")
    parser.add_argument(
        "--fee-formula",
        default=SOLO_FEE_FORMULA_ID,
        help="Enhancement fee formula identifier (must be solo_quadratic).",
    )
    parser.add_argument(
        "--enhance-lua",
        type=Path,
        default=None,
        help="Optional Enhance.lua path to validate against legacy cubic formulas.",
    )
    parser.add_argument(
        "--benchmark",
        type=Path,
        default=None,
        help="Optional economy_benchmark.json path for legacy_chain parity comparison.",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=None,
        help="Optional output JSON report path (prints to stdout if omitted).",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    report = run_simulation_report(
        enhance_model=args.enhance_model,
        samples=args.samples,
        seed=args.seed,
        fee_formula=args.fee_formula,
        enhance_lua_path=args.enhance_lua,
        benchmark_path=args.benchmark,
    )
    rendered = json.dumps(report, indent=2, ensure_ascii=False)
    if args.output is not None:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(rendered + "\n", encoding="utf-8")
    else:
        print(rendered)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
