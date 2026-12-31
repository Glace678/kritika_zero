# 【模块职责】提供 L105 协议端序、跳字节常量与右移位运算审计编排与 CLI 入口。
# 【上游入口与下游输出】接收目录或 Java 文件路径，聚合三类规则并输出 text/json 结构化报告。
# 【线程模型与不变量】只读扫描 Java 源码，不修改任何存量协议文件；输出确定性排序结果。
# 【安全修改指南】修改后运行 python3 -m unittest discover -s tools/protocol_auditor -p "test_l105_*.py" -v。

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
import json
from pathlib import Path
import sys
from typing import Any

_AUDITOR_DIR = str(Path(__file__).resolve().parent)
if _AUDITOR_DIR not in sys.path:
    sys.path.insert(0, _AUDITOR_DIR)

from l105_endian_rules import EndianFinding, audit_bytebuffer_endian
from l105_skip_shift_rules import (
    ShiftFinding,
    SkipFinding,
    audit_magic_skips,
    audit_signed_shifts,
)


@dataclass(frozen=True)
class AuditReport:
    """L105 协议静态审计汇总报告。"""

    files_scanned: int
    bb_numeric_be_count: int
    magic_skips_count: int
    signed_shift_byte_extract_count: int
    unaligned_skips_count: int
    bb_numeric_be: list[EndianFinding]
    magic_skips: list[SkipFinding]
    signed_shift_byte_extract: list[ShiftFinding]

    def to_dict(self) -> dict[str, Any]:
        """序列化为 JSON 兼容字典。"""
        return {
            "files_scanned": self.files_scanned,
            "bb_numeric_be_count": self.bb_numeric_be_count,
            "magic_skips_count": self.magic_skips_count,
            "signed_shift_byte_extract_count": self.signed_shift_byte_extract_count,
            "unaligned_skips_count": self.unaligned_skips_count,
            "bb_numeric_be": [asdict(item) for item in self.bb_numeric_be],
            "magic_skips": [asdict(item) for item in self.magic_skips],
            "signed_shift_byte_extract": [asdict(item) for item in self.signed_shift_byte_extract],
        }


def audit_source(source: str, file_path: str = "<memory>") -> AuditReport:
    """对单段 Java 源码执行全部 L105 审计规则。"""
    endian_hits = audit_bytebuffer_endian(source, file_path)
    skip_hits = audit_magic_skips(source, file_path)
    shift_hits = audit_signed_shifts(source, file_path)
    unaligned = sum(1 for item in skip_hits if item.alignment_tier == "unaligned")
    return AuditReport(
        files_scanned=1,
        bb_numeric_be_count=len(endian_hits),
        magic_skips_count=len(skip_hits),
        signed_shift_byte_extract_count=len(shift_hits),
        unaligned_skips_count=unaligned,
        bb_numeric_be=endian_hits,
        magic_skips=skip_hits,
        signed_shift_byte_extract=shift_hits,
    )


def _collect_java_files(target: Path) -> list[Path]:
    if target.is_file():
        return [target]
    return sorted(target.rglob("*.java"))


def _display_path(file_path: Path, base_dir: Path) -> str:
    try:
        return file_path.relative_to(base_dir).as_posix()
    except ValueError:
        return file_path.name


def audit_path(target: str | Path) -> AuditReport:
    """扫描单个 Java 文件或目录下的全部 Java 文件并汇总 L105 报告。"""
    target_path = Path(target)
    base_dir = target_path.parent if target_path.is_file() else target_path
    java_files = _collect_java_files(target_path)

    all_endian: list[EndianFinding] = []
    all_skips: list[SkipFinding] = []
    all_shifts: list[ShiftFinding] = []

    for java_file in java_files:
        rel_name = _display_path(java_file, base_dir)
        content = java_file.read_text(encoding="utf-8")
        all_endian.extend(audit_bytebuffer_endian(content, rel_name))
        all_skips.extend(audit_magic_skips(content, rel_name))
        all_shifts.extend(audit_signed_shifts(content, rel_name))

    unaligned = sum(1 for item in all_skips if item.alignment_tier == "unaligned")
    return AuditReport(
        files_scanned=len(java_files),
        bb_numeric_be_count=len(all_endian),
        magic_skips_count=len(all_skips),
        signed_shift_byte_extract_count=len(all_shifts),
        unaligned_skips_count=unaligned,
        bb_numeric_be=all_endian,
        magic_skips=all_skips,
        signed_shift_byte_extract=all_shifts,
    )


def format_text_report(report: AuditReport) -> str:
    """格式化 L105 审计结果为人类可读文本。"""
    lines = [
        f"L105 协议静态审计报告（扫描文件: {report.files_scanned}）",
        f"- bb_numeric_be_count: {report.bb_numeric_be_count}",
        f"- magic_skips_count: {report.magic_skips_count} (unaligned: {report.unaligned_skips_count})",
        f"- signed_shift_byte_extract_count: {report.signed_shift_byte_extract_count}",
    ]
    for item in report.bb_numeric_be:
        lines.append(f"[{item.rule_id}] {item.file}:{item.line} | {item.message}")
    for item in report.magic_skips:
        lines.append(
            f"[{item.rule_id}] {item.file}:{item.line} | bytes={item.skip_bytes} "
            f"aligned_4={item.aligned_4} aligned_8={item.aligned_8} "
            f"tier={item.alignment_tier} | {item.message}"
        )
    for item in report.signed_shift_byte_extract:
        lines.append(f"[{item.rule_id}] {item.file}:{item.line} | {item.message}")
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    """L105 CLI 入口。"""
    parser = argparse.ArgumentParser(
        description="L105 语境感知协议端序、跳字节常量与右移位运算审计器"
    )
    parser.add_argument(
        "target",
        nargs="?",
        default="server-source/src/main/java/org/jfzr/protocol",
        help="目标 Java 文件或协议源码目录",
    )
    parser.add_argument(
        "--format",
        choices=("text", "json"),
        default="text",
        help="输出格式（默认 text）",
    )
    args = parser.parse_args(argv)
    report = audit_path(args.target)
    if args.format == "json":
        print(json.dumps(report.to_dict(), ensure_ascii=False, indent=2))
    else:
        print(format_text_report(report))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
