# 【模块职责】保留 PR1471 入口向后兼容的薄委托封装，全部逻辑委托至真实 schema.sql 驱动的 l125_dr_faults 与主入口。
# 【上游入口与下游输出】旧调用方导入符号或通过 CLI 调用时，转发至统一故障矩阵模块并输出同等结构 JSON 报告。
# 【线程模型与不变量】无独立状态与合成建表 SQL；所有沙箱路径与恢复行为完全由 l125_dr_faults 保障。
# 【安全修改指南（供人类与轻量 AI 阅读）】勿在此重新内联 SCHEMA_SQL；修改请直接作用于 l125_dr_faults.py 并运行单测。
"""L125 PR1471 故障注入矩阵兼容薄委托封装。"""

from __future__ import annotations

from pathlib import Path
import sys

OPS_DR_DIR = Path(__file__).resolve().parent
if str(OPS_DR_DIR) not in sys.path:
    sys.path.insert(0, str(OPS_DR_DIR))

from l125_dr_faults import (
    collect_db_metrics,
    create_pitr_snapshot,
    fault_drop_core_table_pitr_rollback,
    fault_main_db_truncate_and_page_corrupt,
    fault_snapshot_1byte_bitflip_fallback,
    fault_wal_corrupt_silent_loss,
    init_fault_drill_db as init_drill_db,
    restore_with_fallback,
    run_fault_matrix,
    sha256_file,
    validate_db_health,
    verify_snapshot_gate,
)
from l125_dr_schema import CORE_TABLES
from l125_snapshot_dr_drill import main as _unified_main

__all__ = [
    "CORE_TABLES",
    "collect_db_metrics",
    "create_pitr_snapshot",
    "fault_drop_core_table_pitr_rollback",
    "fault_main_db_truncate_and_page_corrupt",
    "fault_snapshot_1byte_bitflip_fallback",
    "fault_wal_corrupt_silent_loss",
    "init_drill_db",
    "main",
    "restore_with_fallback",
    "run_fault_matrix",
    "sha256_file",
    "validate_db_health",
    "verify_snapshot_gate",
]


def main(argv: list[str] | None = None) -> int:
    raw_args = list(sys.argv[1:] if argv is None else argv)
    if "--mode" not in raw_args:
        raw_args = ["--mode", "faults", *raw_args]
    return _unified_main(raw_args)


if __name__ == "__main__":
    raise SystemExit(main())
