# 【模块职责】保留 PR1509 全链路入口向后兼容的薄委托封装，全部执行逻辑转发至统一主入口 l125_snapshot_dr_drill.py。
# 【上游入口与下游输出】旧脚本或命令行触发时默认以 --mode full 委托主入口执行 50 MB 演练与 Java 21 DAO 契约校验。
# 【线程模型与不变量】无独立状态与重复实现；沙箱护栏、并发热备与 RTO/RPO 门槛由主入口统一保证。
# 【安全修改指南（供人类与轻量 AI 阅读）】演练逻辑改动请在 l125_snapshot_dr_drill.py 与 l125_dr_schema.py 中完成。
"""L125 PR1509 50 MB 全链路演练兼容薄委托封装。"""

from __future__ import annotations

from pathlib import Path
import sys

OPS_DR_DIR = Path(__file__).resolve().parent
if str(OPS_DR_DIR) not in sys.path:
    sys.path.insert(0, str(OPS_DR_DIR))

from l125_dr_schema import (
    CONTRACT_TEST_SRC,
    REPO_ROOT,
    SCHEMA_SQL_PATH as SCHEMA_SQL,
    ensure_java_artifacts,
    extract_pitr_baseline,
    invoke_java_contract_test,
    pad_track2_mail,
    sha256_file,
)
from l125_snapshot_dr_drill import main as _unified_main, run_full_drill

__all__ = [
    "CONTRACT_TEST_SRC",
    "REPO_ROOT",
    "SCHEMA_SQL",
    "ensure_java_artifacts",
    "extract_pitr_baseline",
    "invoke_java_contract_test",
    "main",
    "pad_track2_mail",
    "run_full_drill",
    "sha256_file",
]


def main(argv: list[str] | None = None) -> int:
    raw_args = list(sys.argv[1:] if argv is None else argv)
    if "--mode" not in raw_args:
        raw_args = ["--mode", "full", *raw_args]
    return _unified_main(raw_args)


if __name__ == "__main__":
    raise SystemExit(main())
