#!/usr/bin/env python3
# 【模块职责】L110 过渡期薄转发层：将原 _pr1469 入口无损转发至唯一规范引擎 l110_tx_atomicity_audit.py。
# 【上游入口与下游输出】供既有脚本或 test_l110_tx_atomicity_audit_pr1469.py 兼容导入与 CLI 调用。
# 【线程模型与不变量】无独立解析器与规则副本，所有扫描与报告逻辑完全委托至 l110_tx_atomicity_audit。
# 【安全修改指南（供人类与轻量 AI 阅读）】请直接修改规范入口 l110_tx_atomicity_audit.py，勿在此文件复制实现。
from __future__ import annotations

from pathlib import Path
import sys

if str(Path(__file__).resolve().parent) not in sys.path:
    sys.path.insert(0, str(Path(__file__).resolve().parent))

from l110_tx_atomicity_audit import *  # noqa: F401,F403,E402
from l110_tx_atomicity_audit import main  # noqa: E402

if __name__ == "__main__":
    sys.exit(main())
