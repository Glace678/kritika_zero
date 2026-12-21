#!/usr/bin/env python3
# 【模块职责】保留 p10_geometry_bench_report 原有路径，不重复维护其实现。
# 【上游入口与下游输出】既有脚本和 Python 导入转到 archive_legacy 内同名模块。
# 【线程模型与不变量】只加载这一份已核实、只处理数值的旧工具，不派发别的脚本。
# 【安全修改指南】保留直接执行、包式导入、原导出值与主程序参数。
from importlib import import_module as _load
_impl = _load((__package__ + "." if __package__ else "") + "archive_legacy.p10_geometry_bench_report")
globals().update({key: val for key, val in vars(_impl).items() if not key.startswith("_")})
if __name__ == "__main__":
    _impl.main()
