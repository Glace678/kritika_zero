# 【模块职责】定义 L110 事务原子性审计器的数据模型、资产表判定与报告序列化结构。
# 【上游入口与下游输出】供 l110_tx_atomicity_audit_pr1474.py 与回归测试复用，统一 Finding 与 AuditReport 契约。
# 【线程模型与不变量】所有告警与过滤记录均为不可变 dataclass，资产表规则集中维护。
# 【安全修改指南】新增资产表前缀后须同步更新 test_l110_tx_atomicity_audit_pr1474.py 的资产表用例。

"""Data models and asset-table classification for L110 transaction atomicity auditor."""

from __future__ import annotations

from dataclasses import asdict, dataclass, field

from l110_java_parser import SqlStmt


EXACT_ASSET_TABLES = frozenset({
    "character_inventory",
    "game_character",
    "account",
    "track2_mail",
})

PREFIX_ASSET_TABLES = (
    "p8_bank_",
    "auction_",
)


@dataclass(frozen=True)
class Finding:
    """Single L110 transaction atomicity audit finding."""

    file_path: str
    class_name: str
    method_name: str
    line: int
    rule_id: str
    severity: str
    tables: tuple[str, ...]
    is_asset_table: bool
    summary: str
    remediation: str
    downgraded_reason: str = ""


@dataclass(frozen=True)
class GuardFilterRecord:
    """Record of a single-statement atomic guard filtered out from high-risk findings."""

    file_path: str
    class_name: str
    method_name: str
    line: int
    sql_kind: str
    tables: tuple[str, ...]
    guard_reason: str


@dataclass
class MethodSummary:
    """Pooled 1-hop summary for all overloads of a method name in a single file."""

    name: str
    opens_conn: bool = False
    has_txn: bool = False
    select_stmts: list[SqlStmt] = field(default_factory=list)
    dml_stmts: list[SqlStmt] = field(default_factory=list)
    select_tables: set[str] = field(default_factory=set)
    dml_tables: set[str] = field(default_factory=set)


@dataclass
class ConnEvent:
    """Logical connection operation (direct .open() scope or 1-hop connection-opening helper)."""

    pos: int
    line: int
    is_direct: bool
    label: str
    has_txn: bool
    selects: list[SqlStmt]
    dmls: list[SqlStmt]
    unwrapped_selects: list[SqlStmt]
    unwrapped_dmls: list[SqlStmt]
    select_tables: set[str]
    dml_tables: set[str]
    scope_text: str = ""
    scope_start: int = 0


@dataclass
class AuditReport:
    """Aggregated L110 audit report."""

    scanned_files: int = 0
    scanned_methods: int = 0
    findings: list[Finding] = field(default_factory=list)
    filtered_guards: list[GuardFilterRecord] = field(default_factory=list)

    def high_or_critical(self) -> list[Finding]:
        return [f for f in self.findings if f.severity in {"CRITICAL", "HIGH"}]

    def to_dict(self) -> dict[str, object]:
        return {
            "scanned_files": self.scanned_files,
            "scanned_methods": self.scanned_methods,
            "high_or_critical_count": len(self.high_or_critical()),
            "filtered_guard_count": len(self.filtered_guards),
            "findings": [asdict(f) for f in self.findings],
            "filtered_guards": [asdict(g) for g in self.filtered_guards],
        }


def is_asset_table(table: str) -> bool:
    """Return True if table is a core player/economy asset table."""
    lower = table.lower()
    if lower in EXACT_ASSET_TABLES:
        return True
    return any(lower.startswith(prefix) for prefix in PREFIX_ASSET_TABLES)
