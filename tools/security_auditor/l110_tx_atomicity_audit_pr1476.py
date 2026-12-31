# 【模块职责】L110 事务原子性审计器入口，编排第 ② 类拆单写与第 ④ 类 DEFERRED 写升级扫描并产出报告。
# 【上游入口与下游输出】支持单文件/目录 CLI 扫描与 Python API 调用，输出分层 JSON 或 Markdown 审计报告。
# 【线程模型与不变量】纯只读遍历 .java 源码，不修改任何业务文件；红线迁移仅输出计数不输出改造建议。
# 【安全修改指南】调整输出结构后须同步更新 test_l110_tx_atomicity_audit_pr1476.py 断言并执行全仓扫描核对。
from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
from pathlib import Path
import sys

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l110_java_parser_pr1476 import parse_java_file, parse_java_source
from l110_rules import AuditFinding, check_p2_split_transactions, check_p4_deferred_writes


@dataclass(frozen=True)
class AuditReport:
    root: str
    files_scanned: int
    findings: tuple[AuditFinding, ...]

    @property
    def alerts(self) -> tuple[AuditFinding, ...]:
        return tuple(item for item in self.findings if item.is_alert)

    @property
    def p2_alerts(self) -> tuple[AuditFinding, ...]:
        return tuple(item for item in self.findings if item.rule_class == "P2" and item.is_alert)

    @property
    def p4_runtime(self) -> tuple[AuditFinding, ...]:
        return tuple(
            item for item in self.findings
            if item.rule_class == "P4" and item.category == "runtime"
        )

    @property
    def p4_importer(self) -> tuple[AuditFinding, ...]:
        return tuple(
            item for item in self.findings
            if item.rule_class == "P4" and item.category == "importer"
        )

    @property
    def p4_redline_migrations(self) -> tuple[AuditFinding, ...]:
        return tuple(
            item for item in self.findings
            if item.rule_class == "P4" and item.category == "redline_migration"
        )

    @property
    def exemptions(self) -> tuple[AuditFinding, ...]:
        return tuple(
            item for item in self.findings
            if not item.is_alert and item.category != "redline_migration"
        )

    def to_dict(self) -> dict[str, object]:
        return {
            "root": self.root,
            "files_scanned": self.files_scanned,
            "summary": {
                "total_alerts": len(self.alerts),
                "p2_alerts": len(self.p2_alerts),
                "p4_runtime_alerts": len(self.p4_runtime),
                "p4_importer_alerts": len(self.p4_importer),
                "p4_redline_migration_observations": len(self.p4_redline_migrations),
                "exemptions": len(self.exemptions),
            },
            "p2_alerts": [item.to_dict() for item in self.p2_alerts],
            "p4_runtime": [item.to_dict() for item in self.p4_runtime],
            "p4_importer": [item.to_dict() for item in self.p4_importer],
            "p4_redline_migration_count": len(self.p4_redline_migrations),
            "exemptions": [item.to_dict() for item in self.exemptions],
        }


def audit_source(source: str, path_str: str = "<memory>.java") -> list[AuditFinding]:
    java_file = parse_java_source(source, path_str)
    findings = check_p4_deferred_writes(java_file)
    findings.extend(check_p2_split_transactions(java_file))
    return findings


def audit_file(path: Path, display_root: Path | None = None) -> list[AuditFinding]:
    display_path = (
        path.relative_to(display_root).as_posix()
        if display_root is not None
        else path.as_posix()
    )
    source = path.read_text(encoding="utf-8", errors="replace")
    java_file = parse_java_source(source, display_path)
    findings = check_p4_deferred_writes(java_file)
    findings.extend(check_p2_split_transactions(java_file))
    return findings


def audit_directory(root: Path) -> AuditReport:
    resolved = root.resolve()
    java_files = sorted(resolved.rglob("*.java"))
    all_findings: list[AuditFinding] = []
    for path in java_files:
        all_findings.extend(audit_file(path, display_root=resolved))
    return AuditReport(
        root=resolved.as_posix(),
        files_scanned=len(java_files),
        findings=tuple(all_findings),
    )


def _format_finding_lines(items: tuple[AuditFinding, ...], include_rec: bool = True) -> list[str]:
    if not items:
        return ["- （无）"]
    lines: list[str] = []
    for item in items:
        rec = f" | 建议: {item.recommendation}" if include_rec and item.recommendation else ""
        lines.append(
            f"- `[{item.severity}]` `{item.rule_id}` "
            f"`{item.file_path}:{item.line}` `{item.class_name}.{item.method_name}` — "
            f"{item.summary}（证据: `{item.evidence}`）{rec}"
        )
    return lines


def format_markdown_report(report: AuditReport) -> str:
    sections = [
        "# L110 事务原子性审计报告（第 ② 类拆单写 & 第 ④ 类 DEFERRED 写升级）",
        "",
        f"- 扫描根目录: `{report.root}`",
        f"- 扫描 Java 文件数: `{report.files_scanned}`",
        f"- 第 ② 类跨事务/循环拆单告警: `{len(report.p2_alerts)}`",
        f"- 第 ④ 类非红线运行时 DEFERRED 写升级: `{len(report.p4_runtime)}`",
        f"- 第 ④ 类非红线离线导入/派生 DEFERRED 写升级: `{len(report.p4_importer)}`",
        f"- 第 ④ 类红线迁移观测计数（Astra 红线仅计数，不产出修改建议）: `{len(report.p4_redline_migrations)}`",
        f"- 结构化放行/豁免观测（逐单隔离恢复 + 纯只读快照）: `{len(report.exemptions)}`",
        "",
        "## 1. 第 ② 类告警：跨事务拆单与循环自动提交写",
        *_format_finding_lines(report.p2_alerts),
        "",
        "## 2. 第 ④ 类告警（非红线运行时路径 `runtime`）",
        *_format_finding_lines(report.p4_runtime),
        "",
        "## 3. 第 ④ 类告警（非红线离线导入/派生路径 `importer`）",
        *_format_finding_lines(report.p4_importer),
        "",
        "## 4. 第 ④ 类红线迁移观测（`redline_migration`，仅记录计数）",
        f"- 观测总数: `{len(report.p4_redline_migrations)}` 处（依据 Astra 红线不产出修改迁移脚本的建议）。",
        "",
        "## 5. 结构化豁免观测（`INFO` / 放行）",
        *_format_finding_lines(report.exemptions, include_rec=False),
    ]
    return "\n".join(sections) + "\n"


def format_json_report(report: AuditReport) -> str:
    return json.dumps(report.to_dict(), ensure_ascii=False, indent=2)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L110 DEFERRED 写升级与跨事务拆单审计器")
    parser.add_argument(
        "--root",
        default="server-source/src/main/java",
        help="待扫描的 Java 源码目录（默认 server-source/src/main/java）",
    )
    parser.add_argument(
        "--format",
        choices=("markdown", "json"),
        default="markdown",
        help="报告输出格式",
    )
    parser.add_argument("--output", default="", help="可选：写入报告的文件路径")
    args = parser.parse_args(argv)
    report = audit_directory(Path(args.root))
    rendered = (
        format_json_report(report)
        if args.format == "json"
        else format_markdown_report(report)
    )
    if args.output:
        Path(args.output).write_text(rendered, encoding="utf-8")
    else:
        print(rendered, end="")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
