# 【模块职责】L105 PR1452 轻量兼容转发层，保留原有 CLI 与 Python API 并转发至主入口统一引擎。
# 【上游入口与下游输出】读取 native_structured_schema.xml 与 RolePlayerInfoNativeCodec.java，输出 JSON 差异报告与 Markdown X 光卡。
# 【线程模型与不变量】严格只读外部协议资源与 Java 源码，不改现网 30598 标签值，仅做留证告警。
# 【安全修改指南】变更报告字段后同步更新 test_l105_struct_alignment_checker_pr1452.py 并执行 unittest 全量通过。

from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys

_AUDITOR_DIR = Path(__file__).resolve().parent
if str(_AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(_AUDITOR_DIR))

from l105_struct_alignment_checker import (  # noqa: E402
    audit_schema_typetag_and_opaque,
    render_xray_markdown,
)
from l105_xray_layout import (  # noqa: E402
    OPAQUE_UNPROVEN,
    apple_hash16,
    classify_unsupported_reason,
)

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_SCHEMA_PATH = REPO_ROOT / "server-source/src/main/resources/native_structured_schema.xml"
DEFAULT_ROLE_CODEC_PATH = (
    REPO_ROOT / "server-source/src/main/java/org/jfzr/protocol/RolePlayerInfoNativeCodec.java"
)


def audit_schema(
    schema_path: Path = DEFAULT_SCHEMA_PATH,
    role_codec_path: Path | None = DEFAULT_ROLE_CODEC_PATH,
) -> dict[str, object]:
    """兼容转发至主入口统一的 typeTag 复算与盲区审计引擎。"""
    return audit_schema_typetag_and_opaque(
        schema_path=schema_path,
        role_codec_path=role_codec_path,
    )


def _build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="L105 协议结构对齐校验器：复算 hash16(nativeType) 并标注 OPAQUE_UNPROVEN 盲区。",
    )
    parser.add_argument("--schema", type=Path, default=DEFAULT_SCHEMA_PATH, help="结构化协议 XML 路径")
    parser.add_argument(
        "--role-codec",
        type=Path,
        default=DEFAULT_ROLE_CODEC_PATH,
        help="RolePlayerInfoNativeCodec.java 路径",
    )
    parser.add_argument("--json-out", type=Path, default=None, help="JSON 差异报告输出路径")
    parser.add_argument("--xray-out", type=Path, default=None, help="Markdown X 光卡输出路径")
    parser.add_argument("--strict", action="store_true", help="检出漂移或盲区时返回非零退出码")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = _build_arg_parser().parse_args(argv)
    report = audit_schema(schema_path=args.schema, role_codec_path=args.role_codec)
    if args.json_out is not None:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        args.json_out.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    if args.xray_out is not None:
        args.xray_out.parent.mkdir(parents=True, exist_ok=True)
        args.xray_out.write_text(render_xray_markdown(report), encoding="utf-8")
    if args.json_out is None and args.xray_out is None:
        print(json.dumps(report["summary"], ensure_ascii=False, indent=2))
    has_findings = (
        report["summary"]["typetag_drift_count"] > 0
        or report["summary"]["unsupported_slot_count"] > 0
    )
    return 1 if (args.strict and has_findings) else 0


__all__ = [
    "DEFAULT_ROLE_CODEC_PATH",
    "DEFAULT_SCHEMA_PATH",
    "OPAQUE_UNPROVEN",
    "apple_hash16",
    "audit_schema",
    "classify_unsupported_reason",
    "main",
    "render_xray_markdown",
]

if __name__ == "__main__":
    raise SystemExit(main())
