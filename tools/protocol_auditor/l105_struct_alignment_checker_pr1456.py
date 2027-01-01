# 【模块职责】L105 协议结构与基础原语契约校验器入口，生成机器可读 JSON 差异报告。
# 【上游入口与下游输出】支持 CLI 与 Python API 调用；读取 org/jfzr/protocol/*.java 并输出 JSON 报告。
# 【线程模型与不变量】无状态只读审计，绝不修改存量 Java 协议源码；退出码受 --fail-on-divergence 控制。
# 【安全修改指南】扩展校验章节时保持 primitive_contract_matrix 字段稳定，变更后运行 test_l105_struct_alignment_checker_pr1456.py。
"""L105 protocol struct alignment and cross-codec primitive contract checker."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l105_struct_alignment_checker import run_primitive_contract_audit

DEFAULT_REPO_ROOT = SCRIPT_DIR.parent.parent
DEFAULT_PROTOCOL_REL = Path("server-source/src/main/java/org/jfzr/protocol")


def run_audit(protocol_dir: Path, repo_root: Path | None = None) -> dict:
    """兼容转发至主入口统一的基础原语契约矩阵子引擎并返回结构化 JSON 报告。"""
    return run_primitive_contract_audit(
        protocol_dir=protocol_dir,
        repo_root=repo_root,
        checker_name="l105_struct_alignment_checker_pr1456",
    )


def _parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="L105 协议基础原语跨编解码器契约矩阵校验器"
    )
    parser.add_argument(
        "--protocol-dir",
        type=Path,
        default=DEFAULT_REPO_ROOT / DEFAULT_PROTOCOL_REL,
        help="协议 Java 源码目录（默认指向 server-source/src/main/java/org/jfzr/protocol）",
    )
    parser.add_argument(
        "--repo-root",
        type=Path,
        default=DEFAULT_REPO_ROOT,
        help="仓库根目录，用于输出相对路径",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=None,
        help="可选 JSON 报告输出路径；省略时输出到标准输出",
    )
    parser.add_argument(
        "--fail-on-divergence",
        action="store_true",
        help="检测到跨编解码器契约分歧时返回非零退出码",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    """CLI entry point for the L105 checker."""
    args = _parse_args(argv)
    report = run_audit(args.protocol_dir, args.repo_root)
    serialized = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    if args.output is not None:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(serialized, encoding="utf-8")
    else:
        sys.stdout.write(serialized)
    if args.fail_on_divergence and report["divergence_count"] > 0:
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
