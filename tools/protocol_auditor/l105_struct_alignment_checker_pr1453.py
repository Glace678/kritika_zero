# 【模块职责】L105 协议结构与浮点安全静态校验器入口，生成结构化 JSON 审计报告。
# 【上游入口与下游输出】接收协议源码目录参数，调用浮点风险审计器并输出含 float_hazards 的 JSON。
# 【线程模型与不变量】无状态只读扫描；默认仅输出报告不改动任何仓库文件，可按需返回非零退出码。
# 【安全修改指南】扩展 L105 审计规则时保持 float_hazards 节点与计数键名稳定，并同步更新单测。

from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l105_float_hazard_audit import audit_java_directory

DEFAULT_PROTOCOL_REL = Path("server-source/src/main/java/org/jfzr/protocol")


def default_repo_root() -> Path:
    return SCRIPT_DIR.parent.parent


def run_l105_audit(
    target_dir: Path | None = None, repo_root: Path | None = None
) -> dict[str, object]:
    """执行 L105 静态校验并返回包含 float_hazards 节点的完整报告字典。"""
    resolved_root = (repo_root or default_repo_root()).resolve()
    resolved_target = (
        target_dir.resolve()
        if target_dir is not None
        else (resolved_root / DEFAULT_PROTOCOL_REL).resolve()
    )
    float_report = audit_java_directory(resolved_target, base_dir=resolved_root)
    try:
        target_display = resolved_target.relative_to(resolved_root).as_posix()
    except ValueError:
        target_display = resolved_target.as_posix()

    return {
        "checker": "L105",
        "target_dir": target_display,
        "scanned_files": float_report["scanned_files"],
        "unprotected_float_count": float_report["unprotected_float_count"],
        "write_before_validate_count": float_report["write_before_validate_count"],
        "float_hazards": {
            "total_float_bit_calls": float_report["total_float_bit_calls"],
            "protected_float_count": float_report["protected_float_count"],
            "unprotected_float_count": float_report["unprotected_float_count"],
            "write_before_validate_count": float_report["write_before_validate_count"],
            "by_risk_type": float_report["by_risk_type"],
            "findings": float_report["findings"],
        },
    }


def _parse_args(argv: list[str] | None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="L105 协议层 IEEE-754 浮点非有限透传与先写后验静态校验器"
    )
    parser.add_argument(
        "--root",
        type=Path,
        default=None,
        help="待扫描的 Java 源码目录（默认扫描 server-source/src/main/java/org/jfzr/protocol）",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=None,
        help="可选：将 JSON 审计报告写入指定文件路径",
    )
    parser.add_argument(
        "--fail-on-hazards",
        action="store_true",
        help="若检出任意浮点风险则返回退出码 1",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = _parse_args(argv)
    report = run_l105_audit(target_dir=args.root)
    payload = json.dumps(report, ensure_ascii=False, indent=2)
    if args.output is not None:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(payload + "\n", encoding="utf-8")
    else:
        print(payload)
    total_hazards = int(report["unprotected_float_count"]) + int(
        report["write_before_validate_count"]
    )
    if args.fail_on_hazards and total_hazards > 0:
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
