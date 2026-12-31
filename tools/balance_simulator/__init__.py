# 【模块职责】声明平衡仿真与分级断崖检测子包，暴露核心检测器入口。
# 【上游入口与下游输出】供 pytest 回归门禁与 CLI 工具导入 l112_cliff_detector。
# 【线程模型与不变量】无状态包入口，不修改任何服务端源码或原版数值配置。
# 【安全修改指南】仅维护公共导出列表，新增模块须同步补齐四行中文头与单测。
"""Balance simulation and per-level cliff detection tools."""

from .l112_cliff_detector import (
    DEFAULT_CLIFF_THRESHOLD,
    MAX_LEVEL,
    SimulationConfig,
    UnclippedLedger,
    evaluate_deadlock,
    merge_cliff_intervals,
    run_simulation,
)

__all__ = [
    "DEFAULT_CLIFF_THRESHOLD",
    "MAX_LEVEL",
    "SimulationConfig",
    "UnclippedLedger",
    "evaluate_deadlock",
    "merge_cliff_intervals",
    "run_simulation",
]
