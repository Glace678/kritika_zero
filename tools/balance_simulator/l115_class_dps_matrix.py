# 【模块职责】作为 L115 双模式全 32 职业 DPS/破霸体平衡矩阵仿真器 CLI 主入口。
# 【上游入口与下游输出】解析命令行参数，调度仿真、畸变自检并导出 JSON 与 Markdown 热力矩阵。
# 【线程模型与不变量】单进程纯标准库执行；零写盘污染仓库源码，仅向 --output-dir 输出报告。
# 【安全修改指南】新增 CLI 标志须保持默认离线零配置可跑，并验证 test_l115_class_dps_matrix.py。

"""CLI entry point for the L115 32-class DPS and toughness balance matrix simulator."""

from __future__ import annotations

import argparse
from pathlib import Path
import sys
import time
from typing import Any, Dict, List, Optional, Sequence


SIM_DIR = Path(__file__).resolve().parent
if str(SIM_DIR) not in sys.path:
    sys.path.insert(0, str(SIM_DIR))

from l115_anomaly_detector import run_injection_self_test  # noqa: E402
from l115_report import write_reports  # noqa: E402
from l115_simulator import DEFAULT_LEVELS, run_full_matrix  # noqa: E402


DEFAULT_BASELINE = SIM_DIR / "l115_class_baselines.json"
REPO_ROOT = SIM_DIR.parent.parent


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="L115 Dual-Mode 32-Class DPS & Toughness Balance Matrix Simulator"
    )
    parser.add_argument(
        "--resource-root",
        type=Path,
        default=None,
        help="Optional local private Resource directory for read-only XML/Lua parsing",
    )
    parser.add_argument(
        "--baseline",
        type=Path,
        default=DEFAULT_BASELINE,
        help="Path to l115_class_baselines.json fixture",
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=Path("/tmp/l115_balance_matrix"),
        help="Directory to write l115_class_dps_matrix.json and .md",
    )
    parser.add_argument(
        "--formula",
        choices=("zenith", "phase4"),
        default="zenith",
        help="Combat damage formula track (default: zenith)",
    )
    parser.add_argument(
        "--levels",
        type=str,
        default="30,50,70",
        help="Comma-separated character levels to simulate (default: 30,50,70)",
    )
    return parser.parse_args(argv)


def execute_simulator(
    baseline_path: Path = DEFAULT_BASELINE,
    resource_root: Optional[Path] = None,
    output_dir: Optional[Path] = None,
    formula: str = "zenith",
    levels: Sequence[int] = DEFAULT_LEVELS,
) -> Dict[str, Any]:
    """Run simulation + 5-anomaly self-test and optionally export JSON/Markdown reports."""
    t0 = time.perf_counter()
    report = run_full_matrix(
        baseline_path=baseline_path,
        resource_root=resource_root,
        repo_root=REPO_ROOT,
        levels=levels,
        use_zenith=(formula == "zenith"),
    )
    report["anomaly_self_test"] = run_injection_self_test()
    report["metadata"]["elapsed_sec"] = round(time.perf_counter() - t0, 4)
    if output_dir is not None:
        paths = write_reports(report, output_dir)
        report["artifacts"] = {k: str(v) for k, v in paths.items()}
    return report


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    levels: List[int] = [int(tok.strip()) for tok in args.levels.split(",") if tok.strip()]
    report = execute_simulator(
        baseline_path=args.baseline,
        resource_root=args.resource_root,
        output_dir=args.output_dir,
        formula=args.formula,
        levels=levels,
    )
    meta = report["metadata"]
    anom = report["anomaly_self_test"]
    print(
        f"[L115] mode={meta['input_mode']} classes={meta['class_count']}/32 "
        f"anomalies={anom['total_detected']}/{anom['total_injected']} "
        f"elapsed={meta['elapsed_sec']:.3f}s"
    )
    if "artifacts" in report:
        print(f"[L115] json={report['artifacts']['json']}")
        print(f"[L115] markdown={report['artifacts']['markdown']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
