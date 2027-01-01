#!/usr/bin/env python3
# 【模块职责】L110 统一规范静态审计引擎：调用图级检测五类 SQLite 事务竞态反模式（TOCTOU/拆单/手工事务与WAL钉住/DEFERRED写升级/锁序倒置与基线棘轮）。
# 【上游入口与下游输出】CLI 或单元测试传入仓库/靶场路径；输出 tx_atomicity_report.json、风险等级表 Markdown 与门禁退出码。
# 【线程模型与不变量】纯只读静态分析，零第三方依赖，绝不修改业务源码；Astra 红线文件仅输出只读观测计数，不产出修改建议。
# 【安全修改指南（供人类与轻量 AI 阅读）】调整规则或原语后运行 python3 -m unittest discover -s tools/security_auditor -p "test_l110_*.py" -v 核验。

from __future__ import annotations

import argparse
import bisect
from collections import defaultdict
from dataclasses import dataclass, field
import json
from pathlib import Path
import re
import sys
import time
from typing import Any

if str(Path(__file__).resolve().parent) not in sys.path:
    sys.path.insert(0, str(Path(__file__).resolve().parent))

from l110_p3_manual_tx import (  # noqa: E402
    LEASE_BOUNDARY_NOTE,
    P3_SEVERITY_ORDER,
    RULE_CONN_LEAK,
    RULE_EARLY_RETURN,
    RULE_MISSING_ROLLBACK,
    RULE_WAL_PINNING,
    P3Finding,
    audit_paths,
    audit_source,
    format_text_report,
    summarize_findings,
)

# ---------------------------------------------------------------------------
# 常量与配置
# ---------------------------------------------------------------------------

TOOL_VERSION = "2.0.0-L110-UNIFIED"
DEFAULT_PACKAGES = ("economy", "feature", "data", "admin")
SEVERITY_ORDER = {"CRITICAL": 4, "HIGH": 3, "MEDIUM": 2, "LOW": 1, "NONE": 0}

RULE_TOCTOU = "L110-TOCTOU-UNPROTECTED"
RULE_SPLIT_TX = "L110-SPLIT-TX"
RULE_MANUAL_LEAK = "L110-MANUAL-TX-LEAK"
RULE_DEFERRED_UPGRADE = "L110-DEFERRED-WRITE-UPGRADE"
RULE_LOCK_INVERSION = "L110-LOCK-ORDER-INVERSION"

RULE_LABELS = {
    RULE_TOCTOU: "脱离事务保护的跨连接/自动提交多语句 TOCTOU",
    RULE_SPLIT_TX: "跨独立事务拆单写 / 循环自动提交写",
    RULE_MANUAL_LEAK: "手工事务缺失 rollback、提前 return、连接未 close 或 WAL 钉住",
    RULE_DEFERRED_UPGRADE: "setAutoCommit(false)/BEGIN DEFERRED 写升级",
    RULE_LOCK_INVERSION: "跨方法多表写入顺序倒置 (A->B 与 B->A) 与有向环",
}

MITIGATION_NOTE = "当前 SQLite 单库 `BEGIN IMMEDIATE` 串行化缓解，但存在锁序不一致/分库死锁风险"

# Astra 禁区红线：只读扫描，报告中标注 redline: true 且不产出修改源码建议
REDLINE_FILENAMES = frozenset({"Database.java", "MailService.java", "ContractStore.java"})

# 资产域关键字映射
ASSET_DOMAIN_KEYWORDS: dict[str, tuple[str, ...]] = {
    "gold": ("gold", "wallet", "game_character", "currency", "coin"),
    "equipment": (
        "character_inventory",
        "character_equipment",
        "inventory",
        "equipment",
        "backpack",
        "loadout",
        "enhance",
        "forge",
        "item_uid",
        "p3_worn",
    ),
    "mail": ("character_mail", "mail_", "mailservice", "mailescrow", "mailrows", "delivercurrencymail"),
    "trade": ("p9_trades", "trade_session", "trade_escrow", "trade_currency", "trademodels", "tradetransaction"),
    "auction": ("auction_listings", "auction_bids", "auction_fee_ledger", "auction", "phase9auction"),
    "cash_point": ("cash_point", "bound_cash_point", "cashpoint", "diamond", "dia_fee", "account"),
    "escrow": ("escrow", "contractstore", "contract_", "ledger", "journal", "bankledger"),
}

ASSET_DOMAIN_CN = {
    "gold": "金币",
    "equipment": "装备/背包",
    "mail": "邮件",
    "trade": "交易",
    "auction": "拍卖",
    "cash_point": "点券",
    "escrow": "托管/账本",
    "non_asset": "非资产元数据",
}

# 已知跨文件写辅助方法映射（静态语义补充，提升调用图精度）
KNOWN_HELPER_WRITES: dict[str, tuple[str, ...]] = {
    "EconomyTransaction.gold": ("game_character",),
    "TradeModels.adjustCharacterCurrency": ("game_character",),
    "TradeModels.extractItemForEscrow": ("character_inventory",),
    "TradeModels.insertRestoredItem": ("character_inventory",),
    "MailService.deliverCurrencyMail": ("character_mail",),
    "MailService.deliverEscrowedItem": ("character_mail",),
    "P12MarketAudit.logSameAccountBlocked": ("p12_market_audit",),
    "P12MarketAudit.recordAuditEvent": ("p12_market_audit",),
}

# 事务原语本身定义类（自身内部实现不误报为调用方漏回滚）
TX_PRIMITIVE_IMPL_CLASSES = frozenset({
    "WriteTxn",
    "SqliteTx",
    "EconomyTransaction",
    "TransactionRollback",
    "DatabaseLease",
    "ReadLeaseCheck",
})

SQL_NOISE_TABLES = frozenset({"select", "set", "where", "values", "from", "into"})

# ---------------------------------------------------------------------------
# 预编译正则表达式（零逐字符 Python 循环）
# ---------------------------------------------------------------------------

NEWLINE_RE = re.compile(r"\n")

LEX_STRIP_COMMENTS_RE = re.compile(
    r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/'
)

MASK_STRINGS_RE = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'')

BRACE_RE = re.compile(r"[{}]")
PACKAGE_RE = re.compile(r"^\s*package\s+([\w.]+)\s*;", re.MULTILINE)
TYPE_DECL_RE = re.compile(
    r"\b(?:class|interface|enum|record)\s+([A-Za-z_]\w*)\b([^{;]*)\{"
)

CONTROL_KEYWORDS = frozenset({
    "if",
    "for",
    "while",
    "switch",
    "catch",
    "synchronized",
    "try",
    "else",
    "return",
    "new",
    "throw",
    "assert",
    "case",
    "default",
    "do",
})

METHOD_DECL_RE = re.compile(
    r"^[ \t]*"
    r"(?:(?:public|protected|private|static|final|synchronized|abstract|native|default|strictfp)[ \t]+)*"
    r"(?:<[^>\n{};]+>[ \t]+)?"
    r"(?:[A-Za-z_][\w$.<>,\[\]?]*(?:[ \t]*<[^>\n{};]+>)?(?:\[\])?[ \t]+)"
    r"([A-Za-z_]\w*)[ \t]*\(([^()]*)\)\s*"
    r"(?:throws\s+[^{;]+)?\{",
    re.MULTILINE,
)

CONN_PARAM_RE = re.compile(r"\b(?:java\.sql\.)?Connection\s+([A-Za-z_]\w*)\b")

STR_CONCAT_RE = re.compile(r'"\s*\+\s*"')
STRING_LITERAL_RE = re.compile(r'"""([\s\S]*?)"""|"((?:\\.|[^"\\])*)"')

SQL_WRITE_TABLE_RE = re.compile(
    r"\b(?:"
    r"INSERT(?:\s+OR\s+\w+)?\s+INTO|"
    r"REPLACE\s+INTO|"
    r"UPDATE(?:\s+OR\s+\w+)?|"
    r"DELETE\s+FROM"
    r")\s+[`\"'\[]?([A-Za-z_]\w*)[`\"'\]]?",
    re.IGNORECASE,
)

SQL_DDL_WRITE_RE = re.compile(
    r"\b(?:ALTER\s+TABLE|DROP\s+(?:TABLE|VIEW|INDEX)|CREATE\s+(?:TABLE|VIEW|INDEX))\b",
    re.IGNORECASE,
)

SQL_READ_RE = re.compile(r"\bSELECT\b", re.IGNORECASE)
SQL_GUARDED_WHERE_RE = re.compile(r"\bWHERE\b", re.IGNORECASE)
SQL_CONFLICT_RE = re.compile(r"\b(?:ON\s+CONFLICT|OR\s+IGNORE|OR\s+REPLACE)\b", re.IGNORECASE)

IMMEDIATE_TX_PATTERNS: dict[str, re.Pattern[str]] = {
    "SqliteTx.withTransaction": re.compile(r"\bSqliteTx\.withTransaction\s*\("),
    "WriteTxn": re.compile(
        r"\b(?:new\s+(?:org\.jfzr\.feature\.)?WriteTxn|(?:org\.jfzr\.feature\.)?WriteTxn\.withFiveSecondWait)\s*\("
    ),
    "EconomyTransaction.write": re.compile(r"\bEconomyTransaction\.(?:write|begin)\s*\("),
    "TradeModels.runImmediate": re.compile(r"\bTradeModels\.runImmediate\s*\("),
    "SqliteWriteBatchEngine": re.compile(
        r"\bSqliteWriteBatchEngine\b|\b(?:[A-Za-z_]\w*Batch\w*|batch\w*|[A-Za-z_]\w*\.sql\(\))\.(?:submit|write)\s*\("
    ),
    "BEGIN_IMMEDIATE": re.compile(r"\bBEGIN\s+(?:IMMEDIATE|EXCLUSIVE)\b", re.IGNORECASE),
}

IMMEDIATE_TX_HINTS: dict[str, tuple[str, ...]] = {
    "SqliteTx.withTransaction": ("SqliteTx",),
    "WriteTxn": ("WriteTxn",),
    "EconomyTransaction.write": ("EconomyTransaction",),
    "TradeModels.runImmediate": ("runImmediate",),
    "SqliteWriteBatchEngine": ("SqliteWriteBatchEngine", ".write(", ".submit("),
    "BEGIN_IMMEDIATE": ("BEGIN", "begin"),
}


def has_any_hint(text: str, hints: tuple[str, ...]) -> bool:
    for h in hints:
        if h in text:
            return True
    return False


MANUAL_DEFERRED_RE = re.compile(r"\.setAutoCommit\s*\(\s*false\s*\)")
RAW_BEGIN_DEFERRED_SQL_RE = re.compile(
    r"^\s*BEGIN(?:\s+DEFERRED|\s+TRANSACTION)?\s*;?\s*$",
    re.IGNORECASE,
)
RAW_BEGIN_DEFERRED_SCAN_RE = re.compile(
    r'"\s*BEGIN(?:\s+DEFERRED|\s+TRANSACTION)?\s*;?\s*"',
    re.IGNORECASE,
)
RAW_BEGIN_ANY_RE = re.compile(
    r'"\s*BEGIN(?:\s+(?:IMMEDIATE|DEFERRED|EXCLUSIVE|TRANSACTION))?\s*;?\s*"',
    re.IGNORECASE,
)

ROLLBACK_RE = re.compile(
    r"(?:\.\s*)?\brollback\s*\(\s*\)|\bTransactionRollback\.(?:connection|statement)\s*\("
    r"|\brollbackReadOnly\s*\(|\"[^\"]*\bROLLBACK\b[^\"]*\"",
    re.IGNORECASE,
)
COMMIT_RE = re.compile(r"\.commit\s*\(\s*\)|\"[^\"]*\bCOMMIT\b[^\"]*\"", re.IGNORECASE)
RETURN_RE = re.compile(r"\breturn\b")

CONN_OPEN_RE = re.compile(
    r"(?:\b\w+(?:\(\))?\.open\s*\(\s*\)|\bDriverManager\.getConnection\s*\()"
)
TRY_RESOURCE_OPEN_RE = re.compile(
    r"\btry\s*\((?:[^(){}]|\([^()]*\))*?(?:\.open\s*\(\s*\)|DriverManager\.getConnection\s*\()"
)
CONN_CLOSE_RE = re.compile(r"\.close\s*\(\s*\)")

LEASE_PRIMITIVES_RE: dict[str, re.Pattern[str]] = {
    "TransactionRollback": re.compile(r"\bTransactionRollback\b"),
    "DatabaseLease": re.compile(r"\bDatabaseLease\b"),
    "ReadLeaseCheck": re.compile(r"\bReadLeaseCheck\b"),
}

DIRECT_EXEC_WRITE_RE = re.compile(
    r"\.(?:executeUpdate|executeBatch|execute)\s*\(|\bEconomyTransaction\.(?:change|gold)\s*\(|\bexec\s*\("
)
DIRECT_EXEC_READ_RE = re.compile(r"\.executeQuery\s*\(")
JDBC_ACTIVITY_RE = re.compile(
    r"\.(?:prepareStatement|createStatement|executeUpdate|executeBatch|executeQuery|execute|open|setAutoCommit|commit|rollback)\s*\("
    r"|\b(?:EconomyTransaction|TradeModels|SqliteTx|WriteTxn|TransactionRollback|SqliteWriteBatchEngine|DriverManager)\b"
    r"|\b(?:exec|rollback|rollbackReadOnly)\s*\("
)
RETURN_CONN_HEADER_RE = re.compile(r"\b(?:java\.sql\.)?Connection\s+[A-Za-z_]\w*\s*$")
BATCH_CALL_RE = re.compile(
    r"\b(?:[A-Za-z_]\w*Batch\w*|batch\w*|[A-Za-z_]\w*\.sql\(\))\.(?:submit|write)\s*\("
)
CONN_VAR_DECL_RE = re.compile(
    r"\b(?:Connection|var)\s+([A-Za-z_]\w*)\s*=\s*[^;\n]*(?:\.open\s*\(|getConnection\s*\()"
)
LAMBDA_PARAM_RE = re.compile(r"\b([A-Za-z_]\w*)\s*->")
WAL_DB_HELPER_RE = re.compile(
    r"\b(?P<recv>[a-z][A-Za-z0-9_]*(?:Db|Dao|Store|Repository|Database))\s*\.\s*(?P<meth>[a-z][A-Za-z0-9_]*)\s*\("
)
WAL_NET_SEND_RE = re.compile(
    r"(?:\b(?P<recv>[A-Za-z_]\w*)\s*\.\s*)?"
    r"(?P<meth>send[A-Z]\w*|send|writeAndFlush|broadcast\w*|flushPacket\w*)\s*\("
)

CALL_EXPR_RE = re.compile(r"(?:([A-Za-z_]\w*)\s*\.\s*)?([A-Za-z_]\w*)\s*\(")
CATCH_BLOCK_RE = re.compile(r"\bcatch\s*\([^)]*\)\s*\{")


# ---------------------------------------------------------------------------
# 数据模型
# ---------------------------------------------------------------------------


@dataclass
class MethodInfo:
    file_path: str
    rel_path: str
    package: str
    class_name: str
    method_name: str
    params: str
    start_line: int
    end_line: int
    raw_body: str
    masked_body: str
    redline: bool
    takes_connection: bool
    conn_param_name: str
    class_is_autocloseable: bool = False
    # 本地静态特征
    immediate_primitives: list[str] = field(default_factory=list)
    has_set_autocommit_false: bool = False
    has_raw_begin_deferred: bool = False
    has_raw_begin_immediate: bool = False
    has_rollback: bool = False
    has_commit: bool = False
    conn_open_count: int = 0
    has_unclosed_conn: bool = False
    sql_write_tables: list[str] = field(default_factory=list)
    sql_write_count: int = 0
    sql_read_count: int = 0
    has_ddl_write: bool = False
    single_stmt_guarded: bool = False
    # 细粒度区间特征（用于 DEFERRED 写升级、提前 return 与 WAL 钉住检测）
    post_deferred_body: str = ""
    post_deferred_masked: str = ""
    post_deferred_writes: int = 0
    has_early_return_in_manual_tx: bool = False
    wal_pinning_reasons: list[str] = field(default_factory=list)
    # 调用图信息
    direct_calls: list[tuple[str | None, str, bool]] = field(default_factory=list)
    post_deferred_calls: list[tuple[str | None, str, bool]] = field(default_factory=list)
    normal_path_tx_starts: int = 0
    # 调用图传播后的聚合特征
    protected_by_immediate: bool = False
    protected_by_manual: bool = False
    propagated_call_chain: list[str] = field(default_factory=list)
    effective_write_tables: list[str] = field(default_factory=list)
    effective_write_count: int = 0
    effective_read_count: int = 0
    post_deferred_effective_writes: int = 0
    effective_tx_calls: int = 0
    is_thin_wrapper_of: str | None = None

    @property
    def fq_name(self) -> str:
        return f"{self.class_name}.{self.method_name}"

    @property
    def uid(self) -> str:
        return f"{self.rel_path}:{self.class_name}.{self.method_name}:{self.start_line}"


@dataclass
class Finding:
    rule_id: str
    category: str
    severity: str
    asset_domains: list[str]
    file: str
    class_name: str
    method_name: str
    line: int
    redline: bool
    tx_primitive: str
    tables: list[str]
    call_chain: list[str]
    message: str
    peer: dict[str, Any] | None = None
    boundary_note: str = ""
    recommendation: str | None = None
    p4_category: str | None = None

    def to_dict(self) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "rule_id": self.rule_id,
            "category": self.category,
            "severity": self.severity,
            "asset_domains": self.asset_domains,
            "file": self.file,
            "class_name": self.class_name,
            "method_name": self.method_name,
            "line": self.line,
            "redline": self.redline,
            "tx_primitive": self.tx_primitive,
            "tables": self.tables,
            "call_chain": self.call_chain,
            "message": self.message,
            "recommendation": None if self.redline else self.recommendation,
        }
        if self.peer is not None:
            payload["peer"] = self.peer
        if self.boundary_note:
            payload["boundary_note"] = self.boundary_note
        if self.p4_category is not None:
            payload["p4_category"] = self.p4_category
        return payload


# ---------------------------------------------------------------------------
# 词法预处理与快速索引
# ---------------------------------------------------------------------------


def strip_comments_preserve_offsets(source: str) -> str:
    """使用单次预编译正则剥离注释，保留字符串字面量与精确换行偏移。"""

    def _repl(match: re.Match[str]) -> str:
        token = match.group(0)
        if token.startswith(("/",)):
            nl_count = token.count("\n")
            return "\n" * nl_count + " " * (len(token) - nl_count)
        return token

    return LEX_STRIP_COMMENTS_RE.sub(_repl, source)


def mask_strings_preserve_offsets(stripped: str) -> str:
    """将字符串与字符字面量替换为等长空格（保留换行），防止花括号误匹配。"""

    def _repl(match: re.Match[str]) -> str:
        token = match.group(0)
        if "\n" not in token:
            return " " * len(token)
        return "".join("\n" if ch == "\n" else " " for ch in token)

    return MASK_STRINGS_RE.sub(_repl, stripped)


def build_line_index(text: str) -> list[int]:
    """构建换行偏移表，供 bisect O(log N) 查行号。"""
    return [m.start() for m in NEWLINE_RE.finditer(text)]


def offset_to_line(line_starts: list[int], offset: int) -> int:
    return bisect.bisect_right(line_starts, offset) + 1


def build_brace_map(masked: str) -> dict[int, int]:
    """仅遍历花括号 token（C 级正则），构建 '{' -> '}' 配对映射。"""
    stack: list[int] = []
    pairs: dict[int, int] = {}
    for match in BRACE_RE.finditer(masked):
        pos = match.start()
        if match.group(0) == "{":
            stack.append(pos)
        elif stack:
            pairs[stack.pop()] = pos
    return pairs


def is_redline_file(rel_path: str) -> bool:
    norm = rel_path.replace("\\", "/")
    name = Path(norm).name
    if name in REDLINE_FILENAMES:
        return True
    if "/data/" in norm and name.endswith("Migration.java"):
        return True
    return False


def classify_p4_category(rel_path: str, class_name: str, redline: bool) -> str:
    if redline:
        return "redline_migration"
    lower_path = rel_path.replace("\\", "/").lower()
    lower_cls = class_name.lower()
    if (
        "/sdb/" in lower_path
        or "importer" in lower_cls
        or "builder" in lower_cls
        or "export" in lower_cls
        or "topologystore" in lower_cls
    ):
        return "importer"
    return "runtime"


# ---------------------------------------------------------------------------
# SQL 与块体分析辅助
# ---------------------------------------------------------------------------


def extract_sql_literals(raw_body: str) -> list[str]:
    """合并 Java '+' 字符串拼接并提取所有字符串字面量。"""
    joined = STR_CONCAT_RE.sub("", raw_body)
    results: list[str] = []
    for match in STRING_LITERAL_RE.finditer(joined):
        text = match.group(1) if match.group(1) is not None else match.group(2)
        if text:
            results.append(text)
    return results


def analyze_sql_in_slice(raw_slice: str) -> tuple[list[str], int, int, bool, bool]:
    """返回 (ordered_write_tables, write_count, read_count, has_ddl, single_guarded)。"""
    literals = extract_sql_literals(raw_slice)
    write_tables: list[str] = []
    write_count = 0
    read_count = 0
    has_ddl = False
    guarded_writes = 0

    for lit in literals:
        valid_tables = [
            m.group(1).lower()
            for m in SQL_WRITE_TABLE_RE.finditer(lit)
            if m.group(1).lower() not in SQL_NOISE_TABLES
        ]
        if valid_tables:
            write_count += len(valid_tables)
            write_tables.extend(valid_tables)
            if SQL_GUARDED_WHERE_RE.search(lit) or SQL_CONFLICT_RE.search(lit):
                guarded_writes += 1
            continue
        if SQL_DDL_WRITE_RE.search(lit):
            has_ddl = True
            continue
        if SQL_READ_RE.search(lit):
            read_count += 1

    for helper_key, tables in KNOWN_HELPER_WRITES.items():
        if helper_key in raw_slice:
            write_count += 1
            write_tables.extend(tables)

    if write_count == 0 and not has_ddl and DIRECT_EXEC_WRITE_RE.search(raw_slice):
        write_count += len(DIRECT_EXEC_WRITE_RE.findall(raw_slice))
    if read_count == 0 and DIRECT_EXEC_READ_RE.search(raw_slice):
        read_count += len(DIRECT_EXEC_READ_RE.findall(raw_slice))

    single_guarded = write_count == 1 and read_count == 0 and guarded_writes >= 1
    return write_tables, write_count, read_count, has_ddl, single_guarded


def strip_catch_blocks_pair(raw_body: str, masked_body: str) -> tuple[str, str]:
    """剔除 catch (...) { ... } 块，同步返回 (normal_raw, normal_masked)，零逐字符循环。"""
    if "catch" not in masked_body:
        return raw_body, masked_body
    pairs = build_brace_map(masked_body)
    spans: list[tuple[int, int]] = []
    for match in CATCH_BLOCK_RE.finditer(masked_body):
        open_idx = match.end() - 1
        close_idx = pairs.get(open_idx)
        if close_idx is not None:
            spans.append((match.start(), close_idx + 1))
    if not spans:
        return raw_body, masked_body
    raw_parts: list[str] = []
    masked_parts: list[str] = []
    cursor = 0
    for start, end in spans:
        if start >= cursor:
            raw_parts.append(raw_body[cursor:start])
            masked_parts.append(masked_body[cursor:start])
            pad = " " * (end - start)
            raw_parts.append(pad)
            masked_parts.append(pad)
            cursor = end
    raw_parts.append(raw_body[cursor:])
    masked_parts.append(masked_body[cursor:])
    return "".join(raw_parts), "".join(masked_parts)


def count_normal_tx_starts(raw_body: str, masked_body: str) -> int:
    """统计正常执行路径（不含 catch 块）上的独立事务起点数量。"""
    normal_raw, normal_masked = strip_catch_blocks_pair(raw_body, masked_body)
    count = 0
    for key, pat in IMMEDIATE_TX_PATTERNS.items():
        if key == "SqliteWriteBatchEngine":
            if ".write(" in normal_masked or ".submit(" in normal_masked:
                count += len(BATCH_CALL_RE.findall(normal_masked))
        elif key == "BEGIN_IMMEDIATE":
            if has_any_hint(normal_raw, IMMEDIATE_TX_HINTS[key]):
                count += len(pat.findall(normal_raw))
        elif has_any_hint(normal_masked, IMMEDIATE_TX_HINTS[key]):
            count += len(pat.findall(normal_masked))
    if "setAutoCommit" in normal_masked:
        count += len(MANUAL_DEFERRED_RE.findall(normal_masked))
    return count


def extract_calls_in_slice(
    masked_slice: str, own_method: str, conn_vars: set[str]
) -> list[tuple[str | None, str, bool]]:
    """提取切片内的方法调用 (receiver_or_none, callee_name, passes_conn_hint)。"""
    calls: list[tuple[str | None, str, bool]] = []
    conn_vars_re = (
        re.compile(r"\b(?:" + "|".join(re.escape(v) for v in sorted(conn_vars)) + r")\b")
        if conn_vars
        else None
    )
    for match in CALL_EXPR_RE.finditer(masked_slice):
        recv = match.group(1)
        callee = match.group(2)
        if callee in CONTROL_KEYWORDS or callee == own_method:
            continue
        arg_window = masked_slice[match.end() : match.end() + 240]
        passes_conn = "->" in arg_window or (
            conn_vars_re is not None and bool(conn_vars_re.search(arg_window))
        )
        calls.append((recv, callee, passes_conn))
    return calls


def detect_conn_variables(masked_body: str, conn_param_name: str) -> set[str]:
    names: set[str] = set()
    if conn_param_name:
        names.add(conn_param_name)
    for m in CONN_VAR_DECL_RE.finditer(masked_body):
        names.add(m.group(1))
    for m in LAMBDA_PARAM_RE.finditer(masked_body):
        names.add(m.group(1))
    return names


def check_early_return_in_manual_tx(post_masked: str, has_rollback: bool) -> bool:
    """检查手工事务开启后、commit() 前是否存在未回滚的提前 return。"""
    commit_match = COMMIT_RE.search(post_masked)
    search_zone = post_masked[: commit_match.start()] if commit_match else post_masked
    for ret in RETURN_RE.finditer(search_zone):
        pre_window = search_zone[max(0, ret.start() - 120) : ret.start()]
        if COMMIT_RE.search(pre_window) or ROLLBACK_RE.search(pre_window):
            continue
        if not has_rollback:
            return True
        if "finally" not in post_masked:
            return True
    return False


def detect_wal_pinning_reasons(post_masked: str, conn_vars: set[str]) -> list[str]:
    """检测手工事务存活期间的 WAL checkpoint 钉住风险（嵌套连接/独立库辅助调用/网络发包）。"""
    commit_match = COMMIT_RE.search(post_masked)
    window = post_masked[: commit_match.start()] if commit_match else post_masked
    reasons: list[str] = []

    if CONN_OPEN_RE.search(window):
        reasons.append("手工事务内嵌套开启新连接")

    conn_re = (
        re.compile(r"\b(?:" + "|".join(re.escape(v) for v in sorted(conn_vars)) + r")\b")
        if conn_vars
        else None
    )
    for m in WAL_DB_HELPER_RE.finditer(window):
        arg_window = window[m.end() : m.end() + 120]
        if conn_re is None or not conn_re.search(arg_window):
            reasons.append(f"事务内调用独立库辅助方法 {m.group('recv')}.{m.group('meth')}(...)")
            break

    for m in WAL_NET_SEND_RE.finditer(window):
        recv = m.group("recv") or ""
        if recv in {"log", "logger", "LOG", "LOGGER"}:
            continue
        meth = m.group("meth")
        label = f"{recv}.{meth}(...)" if recv else f"{meth}(...)"
        reasons.append(f"事务内执行网络发包/长耗时 I/O {label}")
        break

    return reasons


def check_unclosed_connection(masked_body: str, return_type_is_conn: bool) -> bool:
    if return_type_is_conn:
        return False
    opens = list(CONN_OPEN_RE.finditer(masked_body))
    if not opens:
        return False
    try_res_opens = list(TRY_RESOURCE_OPEN_RE.finditer(masked_body))
    if len(try_res_opens) >= len(opens):
        return False
    if CONN_CLOSE_RE.search(masked_body) and "finally" in masked_body:
        return False
    return True


# ---------------------------------------------------------------------------
# 文件解析与方法提取
# ---------------------------------------------------------------------------


def parse_java_file(
    file_path: Path, repo_root: Path, primitive_counts: dict[str, int]
) -> list[MethodInfo]:
    source = file_path.read_text(encoding="utf-8", errors="replace")
    rel_path = str(file_path.relative_to(repo_root)).replace("\\", "/")
    redline = is_redline_file(rel_path)

    stripped = strip_comments_preserve_offsets(source)
    masked = mask_strings_preserve_offsets(stripped)
    line_starts = build_line_index(stripped)
    brace_map = build_brace_map(masked)

    pkg_match = PACKAGE_RE.search(masked)
    package = pkg_match.group(1) if pkg_match else ""

    for name, pat in IMMEDIATE_TX_PATTERNS.items():
        target = stripped if name == "BEGIN_IMMEDIATE" else masked
        if has_any_hint(target, IMMEDIATE_TX_HINTS[name]):
            hits = pat.findall(target)
            if hits:
                primitive_counts[name] += len(hits)
    for name, pat in LEASE_PRIMITIVES_RE.items():
        if name in masked:
            hits = pat.findall(masked)
            if hits:
                primitive_counts[name] += len(hits)
    if "setAutoCommit" in masked:
        ac_hits = MANUAL_DEFERRED_RE.findall(masked)
        if ac_hits:
            primitive_counts["setAutoCommit(false)"] += len(ac_hits)
    if "BEGIN" in stripped or "begin" in stripped:
        bd_hits = RAW_BEGIN_DEFERRED_SCAN_RE.findall(stripped)
        if bd_hits:
            primitive_counts["BEGIN_DEFERRED"] += len(bd_hits)

    type_spans: list[tuple[int, int, str, bool]] = []
    for match in TYPE_DECL_RE.finditer(masked):
        open_b = match.end() - 1
        close_b = brace_map.get(open_b)
        if close_b is not None:
            is_ac = "AutoCloseable" in (match.group(2) or "")
            type_spans.append((open_b, close_b, match.group(1), is_ac))

    default_class = file_path.stem
    methods: list[MethodInfo] = []

    for match in METHOD_DECL_RE.finditer(masked):
        method_name = match.group(1)
        if method_name in CONTROL_KEYWORDS:
            continue
        open_b = match.end() - 1
        close_b = brace_map.get(open_b)
        if close_b is None:
            continue

        enclosing_class = default_class
        enclosing_is_ac = False
        best_span_len = 10**12
        for t_start, t_end, t_name, t_ac in type_spans:
            if t_start < open_b < t_end and (t_end - t_start) < best_span_len:
                enclosing_class = t_name
                enclosing_is_ac = t_ac
                best_span_len = t_end - t_start

        params = match.group(2).strip()
        header_before_paren = masked[match.start() : match.start(2) - 1]
        return_type_is_conn = bool(RETURN_CONN_HEADER_RE.search(header_before_paren))
        conn_param_m = CONN_PARAM_RE.search(params)
        takes_conn = conn_param_m is not None
        conn_param_name = conn_param_m.group(1) if conn_param_m else ""

        raw_body = stripped[open_b : close_b + 1]
        masked_body = masked[open_b : close_b + 1]
        start_line = offset_to_line(line_starts, match.start(1))
        end_line = offset_to_line(line_starts, close_b)

        info = build_method_info(
            file_path=str(file_path),
            rel_path=rel_path,
            package=package,
            class_name=enclosing_class,
            method_name=method_name,
            params=params,
            start_line=start_line,
            end_line=end_line,
            raw_body=raw_body,
            masked_body=masked_body,
            redline=redline,
            takes_conn=takes_conn,
            conn_param_name=conn_param_name,
            return_type_is_conn=return_type_is_conn,
            class_is_autocloseable=enclosing_is_ac,
        )
        methods.append(info)

    return methods


def build_method_info(
    *,
    file_path: str,
    rel_path: str,
    package: str,
    class_name: str,
    method_name: str,
    params: str,
    start_line: int,
    end_line: int,
    raw_body: str,
    masked_body: str,
    redline: bool,
    takes_conn: bool,
    conn_param_name: str,
    return_type_is_conn: bool,
    class_is_autocloseable: bool = False,
) -> MethodInfo:
    has_jdbc_activity = bool(JDBC_ACTIVITY_RE.search(masked_body))
    if not has_jdbc_activity and not takes_conn:
        direct_calls = extract_calls_in_slice(masked_body, method_name, set())
        return MethodInfo(
            file_path=file_path,
            rel_path=rel_path,
            package=package,
            class_name=class_name,
            method_name=method_name,
            params=params,
            start_line=start_line,
            end_line=end_line,
            raw_body=raw_body,
            masked_body=masked_body,
            redline=redline,
            takes_connection=False,
            conn_param_name="",
            class_is_autocloseable=class_is_autocloseable,
            direct_calls=direct_calls,
        )

    imm_prims: list[str] = []
    for pname, pat in IMMEDIATE_TX_PATTERNS.items():
        target = raw_body if pname == "BEGIN_IMMEDIATE" else masked_body
        if has_any_hint(target, IMMEDIATE_TX_HINTS[pname]) and pat.search(target):
            imm_prims.append(pname)

    has_ac_false = "setAutoCommit" in masked_body and bool(MANUAL_DEFERRED_RE.search(masked_body))
    has_raw_imm = "BEGIN_IMMEDIATE" in imm_prims
    has_raw_def = False
    if "BEGIN" in raw_body or "begin" in raw_body:
        for lit in extract_sql_literals(raw_body):
            if RAW_BEGIN_DEFERRED_SQL_RE.match(lit):
                has_raw_def = True
                break

    has_rollback = bool(ROLLBACK_RE.search(raw_body))
    has_commit = bool(COMMIT_RE.search(raw_body))
    conn_open_count = len(CONN_OPEN_RE.findall(masked_body))
    has_unclosed = check_unclosed_connection(masked_body, return_type_is_conn)

    write_tables, write_count, read_count, has_ddl, single_guarded = analyze_sql_in_slice(raw_body)
    conn_vars = detect_conn_variables(masked_body, conn_param_name)
    _, normal_masked = strip_catch_blocks_pair(raw_body, masked_body)
    direct_calls = extract_calls_in_slice(normal_masked, method_name, conn_vars)

    post_def_raw = ""
    post_def_masked = ""
    post_def_writes = 0
    post_def_calls: list[tuple[str | None, str, bool]] = []
    early_return = False
    wal_reasons: list[str] = []

    manual_start_pos: int | None = None
    m_ac = MANUAL_DEFERRED_RE.search(masked_body)
    if m_ac:
        manual_start_pos = m_ac.end()
    else:
        m_beg = RAW_BEGIN_ANY_RE.search(raw_body)
        if m_beg and not imm_prims:
            manual_start_pos = m_beg.end()

    if manual_start_pos is not None:
        post_def_raw = raw_body[manual_start_pos:]
        post_def_masked = masked_body[manual_start_pos:]
        _, post_def_writes, _, post_ddl, _ = analyze_sql_in_slice(post_def_raw)
        if post_ddl:
            post_def_writes += 1
        post_def_calls = extract_calls_in_slice(post_def_masked, method_name, conn_vars)
        early_return = check_early_return_in_manual_tx(post_def_masked, has_rollback)
        wal_reasons = detect_wal_pinning_reasons(post_def_masked, conn_vars)

    normal_tx_starts = count_normal_tx_starts(raw_body, masked_body)

    return MethodInfo(
        file_path=file_path,
        rel_path=rel_path,
        package=package,
        class_name=class_name,
        method_name=method_name,
        params=params,
        start_line=start_line,
        end_line=end_line,
        raw_body=raw_body,
        masked_body=masked_body,
        redline=redline,
        takes_connection=takes_conn,
        conn_param_name=conn_param_name,
        class_is_autocloseable=class_is_autocloseable,
        immediate_primitives=imm_prims,
        has_set_autocommit_false=has_ac_false,
        has_raw_begin_deferred=has_raw_def,
        has_raw_begin_immediate=has_raw_imm,
        has_rollback=has_rollback,
        has_commit=has_commit,
        conn_open_count=conn_open_count,
        has_unclosed_conn=has_unclosed,
        sql_write_tables=write_tables,
        sql_write_count=write_count,
        sql_read_count=read_count,
        has_ddl_write=has_ddl,
        single_stmt_guarded=single_guarded,
        post_deferred_body=post_def_raw,
        post_deferred_masked=post_def_masked,
        post_deferred_writes=post_def_writes,
        has_early_return_in_manual_tx=early_return,
        wal_pinning_reasons=wal_reasons,
        direct_calls=direct_calls,
        post_deferred_calls=post_def_calls,
        normal_path_tx_starts=normal_tx_starts,
    )


# ---------------------------------------------------------------------------
# 1-2 跳调用图分析与传播
# ---------------------------------------------------------------------------


def resolve_callees(
    caller: MethodInfo,
    call_list: list[tuple[str | None, str, bool]],
    by_class_method: dict[tuple[str, str], list[MethodInfo]],
    by_method_name: dict[str, list[MethodInfo]],
) -> list[tuple[MethodInfo, bool]]:
    resolved: list[tuple[MethodInfo, bool]] = []
    seen_uids: set[str] = set()
    for recv, callee_name, passes_conn in call_list:
        candidates: list[MethodInfo] = []
        if recv is None or recv == "this" or recv == caller.class_name:
            candidates = by_class_method.get((caller.class_name, callee_name), [])
        if not candidates and recv is not None:
            candidates = by_class_method.get((recv, callee_name), [])
        if not candidates and recv is None:
            same_pkg = [
                m
                for m in by_method_name.get(callee_name, [])
                if m.package == caller.package and m.uid != caller.uid
            ]
            candidates = same_pkg[:3]
        for cand in candidates:
            if cand.uid == caller.uid or cand.uid in seen_uids:
                continue
            seen_uids.add(cand.uid)
            resolved.append((cand, passes_conn))
    return resolved


def ordered_unique(items: list[str]) -> list[str]:
    seen: set[str] = set()
    out: list[str] = []
    for item in items:
        if item not in seen:
            seen.add(item)
            out.append(item)
    return out


def propagate_call_graph(methods: list[MethodInfo]) -> None:
    """构建文件内及跨文件 1-2 跳调用图，完成自顶向下事务保护传播与自底向上写表聚合。"""
    by_class_method: dict[tuple[str, str], list[MethodInfo]] = defaultdict(list)
    by_method_name: dict[str, list[MethodInfo]] = defaultdict(list)
    for m in methods:
        by_class_method[(m.class_name, m.method_name)].append(m)
        by_method_name[m.method_name].append(m)

    call_edges: dict[str, list[tuple[MethodInfo, bool]]] = {}
    post_def_edges: dict[str, list[tuple[MethodInfo, bool]]] = {}
    for m in methods:
        call_edges[m.uid] = resolve_callees(m, m.direct_calls, by_class_method, by_method_name)
        if m.post_deferred_calls:
            post_def_edges[m.uid] = resolve_callees(
                m, m.post_deferred_calls, by_class_method, by_method_name
            )
        else:
            post_def_edges[m.uid] = []

    for m in methods:
        if m.immediate_primitives or m.class_name == "SqliteWriteBatchEngine":
            m.protected_by_immediate = True
            m.propagated_call_chain = [m.fq_name]
        if m.has_set_autocommit_false or m.has_raw_begin_deferred:
            m.protected_by_manual = True

    for _hop in range(2):
        for caller in methods:
            if not (caller.protected_by_immediate or caller.protected_by_manual):
                continue
            for callee, passes_conn in call_edges[caller.uid]:
                if not (callee.takes_connection or passes_conn):
                    continue
                if caller.protected_by_immediate and not callee.protected_by_immediate:
                    callee.protected_by_immediate = True
                    callee.propagated_call_chain = caller.propagated_call_chain + [callee.fq_name]
                if caller.protected_by_manual and not callee.protected_by_manual:
                    callee.protected_by_manual = True

    hop1_tables: dict[str, list[str]] = {}
    hop1_writes: dict[str, int] = {}
    hop1_reads: dict[str, int] = {}
    for m in methods:
        tables = list(m.sql_write_tables)
        writes = m.sql_write_count
        reads = m.sql_read_count
        conn_callees_with_tables: list[MethodInfo] = []
        for callee, passes_conn in call_edges[m.uid]:
            if callee.takes_connection and passes_conn:
                if callee.sql_write_tables:
                    tables.extend(callee.sql_write_tables)
                    conn_callees_with_tables.append(callee)
                writes += callee.sql_write_count
                reads += callee.sql_read_count
        hop1_tables[m.uid] = ordered_unique(tables)
        hop1_writes[m.uid] = writes
        hop1_reads[m.uid] = reads
        if not m.sql_write_tables and len(conn_callees_with_tables) == 1:
            m.is_thin_wrapper_of = conn_callees_with_tables[0].uid

    for m in methods:
        tables = list(m.sql_write_tables)
        writes = m.sql_write_count
        reads = m.sql_read_count
        tx_child_count = 0
        for callee, passes_conn in call_edges[m.uid]:
            if callee.takes_connection and passes_conn:
                tables.extend(hop1_tables[callee.uid])
                writes += hop1_writes[callee.uid]
                reads += hop1_reads[callee.uid]
            elif callee.normal_path_tx_starts > 0 and hop1_writes[callee.uid] > 0:
                tx_child_count += 1
        m.effective_write_tables = ordered_unique(tables)
        m.effective_write_count = writes
        m.effective_read_count = reads
        m.effective_tx_calls = tx_child_count

        post_w = m.post_deferred_writes
        for callee, passes_conn in post_def_edges[m.uid]:
            if callee.takes_connection and passes_conn:
                post_w += hop1_writes[callee.uid]
                if callee.has_ddl_write:
                    post_w += 1
        m.post_deferred_effective_writes = post_w


# ---------------------------------------------------------------------------
# 资产域识别与风险定级
# ---------------------------------------------------------------------------


def classify_asset_domains(method: MethodInfo, extra_tables: list[str] | None = None) -> list[str]:
    corpus = " ".join([
        method.rel_path.lower(),
        method.class_name.lower(),
        method.method_name.lower(),
        " ".join(method.effective_write_tables),
        " ".join(extra_tables or []),
    ])
    matched: list[str] = []
    for domain, keywords in ASSET_DOMAIN_KEYWORDS.items():
        if any(kw in corpus for kw in keywords):
            matched.append(domain)
    return matched if matched else ["non_asset"]


def compute_severity(rule_id: str, asset_domains: list[str]) -> str:
    is_asset = any(d != "non_asset" for d in asset_domains)
    if is_asset:
        if rule_id in (RULE_TOCTOU, RULE_SPLIT_TX):
            return "CRITICAL"
        return "HIGH"
    if rule_id == RULE_LOCK_INVERSION:
        return "LOW"
    return "MEDIUM"


def describe_tx_primitive(method: MethodInfo) -> str:
    if method.immediate_primitives:
        return ", ".join(method.immediate_primitives)
    if method.has_set_autocommit_false:
        return "setAutoCommit(false)"
    if method.has_raw_begin_deferred:
        return "BEGIN DEFERRED"
    if method.protected_by_immediate:
        return "inherited(IMMEDIATE)"
    return "none(autocommit)"


# ---------------------------------------------------------------------------
# 五类高危反模式检测器 + P5 有向环与基线棘轮
# ---------------------------------------------------------------------------


def _detect_autocloseable_tx_guard_classes(methods: list[MethodInfo]) -> set[tuple[str, str]]:
    by_cls: dict[tuple[str, str], list[MethodInfo]] = defaultdict(list)
    for m in methods:
        by_cls[(m.rel_path, m.class_name)].append(m)
    guards: set[tuple[str, str]] = set()
    for key, cls_methods in by_cls.items():
        if any(m.class_is_autocloseable for m in cls_methods) and any(
            m.method_name == "close" and m.has_rollback for m in cls_methods
        ):
            guards.add(key)
    return guards


def detect_findings(
    methods: list[MethodInfo],
) -> tuple[list[Finding], dict[tuple[str, str], list[MethodInfo]]]:
    findings: list[Finding] = []
    autocloseable_guards = _detect_autocloseable_tx_guard_classes(methods)

    for m in methods:
        if m.class_name in TX_PRIMITIVE_IMPL_CLASSES:
            continue
        if (m.rel_path, m.class_name) in autocloseable_guards:
            continue

        domains = classify_asset_domains(m)
        tx_prim = describe_tx_primitive(m)
        chain = m.propagated_call_chain if m.propagated_call_chain else [m.fq_name]

        # 检测器 1: 脱离事务保护的跨连接/自动提交多语句 TOCTOU
        if (
            not m.protected_by_immediate
            and not m.protected_by_manual
            and not m.takes_connection
            and m.effective_write_count > 0
        ):
            is_single_safe = (
                m.single_stmt_guarded
                and m.effective_write_count == 1
                and m.effective_read_count == 0
                and m.conn_open_count <= 1
            )
            is_multi_stmt = m.effective_write_count >= 2
            is_read_then_write = m.effective_read_count >= 1 and m.effective_write_count >= 1
            is_cross_conn = m.conn_open_count >= 2

            if not is_single_safe and (is_multi_stmt or is_read_then_write or is_cross_conn):
                reasons = []
                if is_cross_conn:
                    reasons.append(f"跨连接打开 {m.conn_open_count} 次")
                if is_read_then_write:
                    reasons.append(
                        f"自动提交下先读({m.effective_read_count})后写({m.effective_write_count})"
                    )
                elif is_multi_stmt:
                    reasons.append(f"自动提交下连续多语句写入({m.effective_write_count} 条)")
                findings.append(
                    Finding(
                        rule_id=RULE_TOCTOU,
                        category=RULE_LABELS[RULE_TOCTOU],
                        severity=compute_severity(RULE_TOCTOU, domains),
                        asset_domains=domains,
                        file=m.rel_path,
                        class_name=m.class_name,
                        method_name=m.method_name,
                        line=m.start_line,
                        redline=m.redline,
                        tx_primitive=tx_prim,
                        tables=m.effective_write_tables,
                        call_chain=chain,
                        message=f"{m.fq_name} 脱离事务保护：{'，'.join(reasons)}，存在 TOCTOU / 局部提交风险。",
                        recommendation=None
                        if m.redline
                        else "迁入 WriteTxn(BEGIN IMMEDIATE) 事务，或在单条 UPDATE 中使用 WHERE 谓词原子守卫。",
                    )
                )

        # 检测器 2: 跨独立事务拆单写
        total_normal_tx = m.normal_path_tx_starts + m.effective_tx_calls
        if total_normal_tx >= 2 and (m.effective_write_count > 0 or m.effective_tx_calls >= 2):
            findings.append(
                Finding(
                    rule_id=RULE_SPLIT_TX,
                    category=RULE_LABELS[RULE_SPLIT_TX],
                    severity=compute_severity(RULE_SPLIT_TX, domains),
                    asset_domains=domains,
                    file=m.rel_path,
                    class_name=m.class_name,
                    method_name=m.method_name,
                    line=m.start_line,
                    redline=m.redline,
                    tx_primitive=tx_prim,
                    tables=m.effective_write_tables,
                    call_chain=chain,
                    message=(
                        f"{m.fq_name} 在单次业务路径上拆分执行 {total_normal_tx} 个独立事务，"
                        "中间故障或并发读取会导致资产不守恒。"
                    ),
                    recommendation=None
                    if m.redline
                    else "将多步资产变更合并至单次 WriteTxn(BEGIN IMMEDIATE) 事务内原子提交。",
                )
            )

        # 检测器 3: 手工事务缺失 rollback、提前 return、连接未 close 或 WAL 钉住
        is_manual_tx = m.has_set_autocommit_false or (
            (m.has_raw_begin_deferred or m.has_raw_begin_immediate)
            and not any(p != "BEGIN_IMMEDIATE" for p in m.immediate_primitives)
        )
        leak_reasons: list[str] = []
        if is_manual_tx and not m.has_rollback:
            leak_reasons.append("缺失 rollback() / TransactionRollback / rollbackReadOnly 异常回滚")
        if is_manual_tx and m.has_early_return_in_manual_tx:
            leak_reasons.append("存在未提交/未回滚的提前 return 分支")
        if is_manual_tx and m.wal_pinning_reasons:
            leak_reasons.extend(m.wal_pinning_reasons)
        if m.has_unclosed_conn:
            leak_reasons.append("数据库连接未使用 try-with-resources 且缺少 finally close()")
        if leak_reasons:
            findings.append(
                Finding(
                    rule_id=RULE_MANUAL_LEAK,
                    category=RULE_LABELS[RULE_MANUAL_LEAK],
                    severity=compute_severity(RULE_MANUAL_LEAK, domains),
                    asset_domains=domains,
                    file=m.rel_path,
                    class_name=m.class_name,
                    method_name=m.method_name,
                    line=m.start_line,
                    redline=m.redline,
                    tx_primitive=tx_prim,
                    tables=m.effective_write_tables,
                    call_chain=chain,
                    message=f"{m.fq_name} 手工事务/连接管理缺陷：{'；'.join(leak_reasons)}。",
                    boundary_note=LEASE_BOUNDARY_NOTE if is_manual_tx else "",
                    recommendation=None
                    if m.redline
                    else "使用 WriteTxn/SqliteTx 管理事务生命周期，确保 try-with-resources 与 finally 回滚且事务内不执行网络 I/O。",
                )
            )

        # 检测器 4: setAutoCommit(false) / BEGIN DEFERRED 写升级
        if (m.has_set_autocommit_false or m.has_raw_begin_deferred) and not m.has_raw_begin_immediate:
            if m.post_deferred_effective_writes > 0:
                p4_cat = classify_p4_category(m.rel_path, m.class_name, m.redline)
                rec = (
                    None
                    if m.redline
                    else (
                        "离线导入/派生构建路径建议改用 WriteTxn(BEGIN IMMEDIATE) 封装以避免 DEFERRED 写升级。"
                        if p4_cat == "importer"
                        else "运行时写路径禁止在 setAutoCommit(false)/BEGIN DEFERRED 内执行 DML，请改用 WriteTxn 或 BEGIN IMMEDIATE。"
                    )
                )
                findings.append(
                    Finding(
                        rule_id=RULE_DEFERRED_UPGRADE,
                        category=RULE_LABELS[RULE_DEFERRED_UPGRADE],
                        severity=compute_severity(RULE_DEFERRED_UPGRADE, domains),
                        asset_domains=domains,
                        file=m.rel_path,
                        class_name=m.class_name,
                        method_name=m.method_name,
                        line=m.start_line,
                        redline=m.redline,
                        tx_primitive=tx_prim,
                        tables=m.effective_write_tables,
                        call_chain=chain,
                        message=(
                            f"{m.fq_name} 使用 {tx_prim}（DEFERRED 模式）并执行 {m.post_deferred_effective_writes} 处写操作，"
                            "WAL 并发写升级将绕过 busy_timeout 直接抛出 SQLITE_BUSY。"
                        ),
                        recommendation=rec,
                        p4_category=p4_cat,
                    )
                )

    # 检测器 5: 跨方法多表写入顺序倒置 (A->B 与 B->A)
    lock_findings, lock_edges = detect_lock_order_inversions(methods)
    findings.extend(lock_findings)

    findings.sort(
        key=lambda f: (
            -SEVERITY_ORDER.get(f.severity, 0),
            f.redline,
            f.rule_id,
            f.file,
            f.line,
        )
    )
    return findings, lock_edges


def detect_lock_order_inversions(
    methods: list[MethodInfo],
) -> tuple[list[Finding], dict[tuple[str, str], list[MethodInfo]]]:
    """检测跨方法多表写入顺序倒置（A->B 与 B->A），同时返回有向边图供 3+ 环检测与基线棘轮使用。"""
    edges: dict[tuple[str, str], list[MethodInfo]] = defaultdict(list)

    for m in methods:
        if m.class_name in TX_PRIMITIVE_IMPL_CLASSES:
            continue
        if m.is_thin_wrapper_of is not None:
            continue
        tables = m.effective_write_tables
        if len(tables) < 2:
            continue
        for i in range(len(tables)):
            for j in range(i + 1, len(tables)):
                t_a, t_b = tables[i], tables[j]
                if t_a != t_b:
                    edges[(t_a, t_b)].append(m)

    inversions: list[Finding] = []
    seen_pairs: set[tuple[str, str]] = set()

    for (t_a, t_b), forward_methods in sorted(edges.items()):
        if (t_b, t_a) not in edges:
            continue
        canonical = (t_a, t_b) if t_a < t_b else (t_b, t_a)
        if canonical in seen_pairs:
            continue
        seen_pairs.add(canonical)

        reverse_methods = edges[(t_b, t_a)]
        m1 = forward_methods[0]
        m2 = next((x for x in reverse_methods if x.uid != m1.uid), None)
        if m2 is None:
            continue

        domains = classify_asset_domains(m1, extra_tables=[t_a, t_b])
        if domains == ["non_asset"]:
            domains = classify_asset_domains(m2, extra_tables=[t_a, t_b])
        is_red = m1.redline or m2.redline

        inversions.append(
            Finding(
                rule_id=RULE_LOCK_INVERSION,
                category=RULE_LABELS[RULE_LOCK_INVERSION],
                severity=compute_severity(RULE_LOCK_INVERSION, domains),
                asset_domains=domains,
                file=m1.rel_path,
                class_name=m1.class_name,
                method_name=m1.method_name,
                line=m1.start_line,
                redline=is_red,
                tx_primitive=f"{describe_tx_primitive(m1)} vs {describe_tx_primitive(m2)}",
                tables=[t_a, t_b],
                call_chain=[f"{m1.fq_name} ({t_a}->{t_b})", f"{m2.fq_name} ({t_b}->{t_a})"],
                message=(
                    f"多表写序倒置：{m1.fq_name} 按 {t_a} -> {t_b} 写入，"
                    f"而 {m2.fq_name} 按 {t_b} -> {t_a} 写入。"
                ),
                peer={
                    "file": m2.rel_path,
                    "class_name": m2.class_name,
                    "method_name": m2.method_name,
                    "line": m2.start_line,
                    "order": f"{t_b} -> {t_a}",
                },
                boundary_note=MITIGATION_NOTE,
                recommendation=None
                if is_red
                else f"统一 {t_a} 与 {t_b} 的写入顺序以消除潜在跨库/并发锁序倒置风险。",
            )
        )

    return inversions, edges


def tarjan_sccs(adj: dict[str, list[str]]) -> list[list[str]]:
    counter = [0]
    indices: dict[str, int] = {}
    lowlink: dict[str, int] = {}
    stack: list[str] = []
    on_stack: set[str] = set()
    sccs: list[list[str]] = []

    def visit(node: str) -> None:
        indices[node] = lowlink[node] = counter[0]
        counter[0] += 1
        stack.append(node)
        on_stack.add(node)
        for nxt in adj.get(node, ()):
            if nxt not in indices:
                visit(nxt)
                lowlink[node] = min(lowlink[node], lowlink[nxt])
            elif nxt in on_stack:
                lowlink[node] = min(lowlink[node], indices[nxt])
        if lowlink[node] != indices[node]:
            return
        comp = []
        while True:
            popped = stack.pop()
            on_stack.remove(popped)
            comp.append(popped)
            if popped == node:
                break
        if len(comp) >= 3:
            sccs.append(sorted(comp))

    for node in sorted(adj.keys()):
        if node not in indices:
            visit(node)
    return sccs


def find_cycles_3plus(
    edges: dict[tuple[str, str], Any], max_len: int = 4, limit: int = 64
) -> list[list[str]]:
    adj: dict[str, list[str]] = defaultdict(list)
    for tbl_a, tbl_b in sorted(edges.keys()):
        adj[tbl_a].append(tbl_b)
    found: list[list[str]] = []
    seen: set[tuple[str, ...]] = set()
    for comp in tarjan_sccs(adj):
        comp_set = set(comp)
        for start in comp:
            stack: list[tuple[str, list[str]]] = [(start, [start])]
            while stack and len(found) < limit:
                curr, path = stack.pop()
                for nxt in adj.get(curr, ()):
                    if nxt == start and len(path) >= 3 and tuple(path) not in seen:
                        seen.add(tuple(path))
                        found.append(list(path))
                        continue
                    if nxt in comp_set and nxt > start and nxt not in path and len(path) < max_len:
                        stack.append((nxt, path + [nxt]))
    found.sort(key=lambda cyc: (len(cyc), cyc))
    return found


def evaluate_lock_order_baseline(report: dict[str, Any], baseline_path: Path) -> dict[str, Any]:
    baseline = json.loads(baseline_path.read_text(encoding="utf-8"))
    base_pairs = {tuple(sorted(item["pair"])) for item in baseline.get("inversions", [])}
    curr_pairs = {
        tuple(sorted(f["tables"][:2]))
        for f in report["findings"]
        if f["rule_id"] == RULE_LOCK_INVERSION and len(f["tables"]) >= 2
    }
    base_cycles = {tuple(cyc) for cyc in baseline.get("cycles_3plus", [])}
    curr_cycles = {tuple(cyc) for cyc in report.get("lock_order", {}).get("cycles_3plus", [])}
    new_pairs = sorted(curr_pairs - base_pairs)
    resolved_pairs = sorted(base_pairs - curr_pairs)
    new_cycles = sorted(curr_cycles - base_cycles)
    return {
        "baseline_path": baseline_path.as_posix(),
        "baseline_commit": baseline.get("baseline_commit", ""),
        "baseline_inversions": len(base_pairs),
        "current_inversions": len(curr_pairs),
        "new_inversions": [list(p) for p in new_pairs],
        "resolved_inversions": [list(p) for p in resolved_pairs],
        "new_cycles_3plus": [list(c) for c in new_cycles],
        "passed": not new_pairs and not new_cycles,
    }


# ---------------------------------------------------------------------------
# 扫描调度与报告生成
# ---------------------------------------------------------------------------


def collect_java_files(repo_root: Path, scan_dir: Path | None) -> list[Path]:
    if scan_dir is not None:
        return sorted(scan_dir.rglob("*.java"))
    jfzr_root = repo_root / "server-source" / "src" / "main" / "java" / "org" / "jfzr"
    if jfzr_root.is_dir():
        files: list[Path] = []
        for pkg in DEFAULT_PACKAGES:
            pkg_dir = jfzr_root / pkg
            if pkg_dir.is_dir():
                files.extend(pkg_dir.rglob("*.java"))
        return sorted(files)
    return sorted(repo_root.rglob("*.java"))


def run_audit(repo_root: Path, scan_dir: Path | None = None) -> dict[str, Any]:
    started = time.perf_counter()
    java_files = collect_java_files(repo_root, scan_dir)
    primitive_counts: dict[str, int] = defaultdict(int)
    all_methods: list[MethodInfo] = []

    for fpath in java_files:
        all_methods.extend(parse_java_file(fpath, repo_root, primitive_counts))

    propagate_call_graph(all_methods)
    findings, lock_edges = detect_findings(all_methods)
    cycles_3plus = find_cycles_3plus(lock_edges)
    elapsed = round(time.perf_counter() - started, 4)

    asset_write_entries = [
        m
        for m in all_methods
        if m.class_name not in TX_PRIMITIVE_IMPL_CLASSES
        and not m.takes_connection
        and m.effective_write_count > 0
        and any(d != "non_asset" for d in classify_asset_domains(m))
    ]
    immediate_entries = [m for m in asset_write_entries if m.protected_by_immediate]
    coverage_pct = (
        round(100.0 * len(immediate_entries) / len(asset_write_entries), 2)
        if asset_write_entries
        else 100.0
    )

    by_severity = {k: 0 for k in ("CRITICAL", "HIGH", "MEDIUM", "LOW")}
    by_rule: dict[str, int] = defaultdict(int)
    by_domain: dict[str, int] = defaultdict(int)
    redline_count = 0
    for f in findings:
        by_severity[f.severity] = by_severity.get(f.severity, 0) + 1
        by_rule[f.rule_id] += 1
        for d in f.asset_domains:
            by_domain[d] += 1
        if f.redline:
            redline_count += 1

    bare_write_points = [
        {
            "severity": f.severity,
            "rule_id": f.rule_id,
            "asset_domains": f.asset_domains,
            "location": f"{f.file}:{f.line}",
            "symbol": f"{f.class_name}.{f.method_name}",
            "tables": f.tables,
            "redline": f.redline,
            "message": f.message,
        }
        for f in findings
        if any(d != "non_asset" for d in f.asset_domains)
    ]

    return {
        "metadata": {
            "tool": "l110_tx_atomicity_audit",
            "version": TOOL_VERSION,
            "repo_root": str(repo_root),
            "scan_dir": str(scan_dir) if scan_dir else None,
            "scanned_files_count": len(java_files),
            "analyzed_methods_count": len(all_methods),
            "elapsed_seconds": elapsed,
            "primitives_detected": dict(sorted(primitive_counts.items())),
        },
        "summary": {
            "total_findings": len(findings),
            "non_redline_findings": len(findings) - redline_count,
            "redline_findings": redline_count,
            "by_severity": by_severity,
            "by_rule": dict(sorted(by_rule.items())),
            "by_asset_domain": dict(sorted(by_domain.items())),
            "asset_write_entries_total": len(asset_write_entries),
            "immediate_protected_count": len(immediate_entries),
            "immediate_coverage_pct": coverage_pct,
        },
        "lock_order": {
            "mitigation_note": MITIGATION_NOTE,
            "inversion_count": by_rule.get(RULE_LOCK_INVERSION, 0),
            "cycles_3plus_count": len(cycles_3plus),
            "cycles_3plus": cycles_3plus,
        },
        "bare_write_points": bare_write_points,
        "findings": [f.to_dict() for f in findings],
    }


def render_markdown_report(report: dict[str, Any], ratchet: dict[str, Any] | None = None) -> str:
    meta = report["metadata"]
    summary = report["summary"]
    findings = report["findings"]
    bare_points = report["bare_write_points"]
    lock_order = report.get("lock_order", {})

    lines: list[str] = [
        "# L110 SQLite 事务原子性静态审计报告",
        "",
        "## 1. 扫描概览",
        "",
        "| 指标 | 数值 |",
        "| --- | --- |",
        f"| 扫描 Java 文件数 | `{meta['scanned_files_count']}` |",
        f"| 解析方法总数 | `{meta['analyzed_methods_count']}` |",
        f"| 扫描耗时 (秒) | `{meta['elapsed_seconds']}s` |",
        f"| 资产写入口总数 | `{summary['asset_write_entries_total']}` |",
        f"| BEGIN IMMEDIATE 保护入口 | `{summary['immediate_protected_count']}` (`{summary['immediate_coverage_pct']}%`) |",
        f"| 检出问题总数（非红线 / 红线只读观测） | `{summary['total_findings']}` (`{summary['non_redline_findings']}` / `{summary['redline_findings']}`) |",
        "",
        "> **Astra 红线声明**：红线文件（`Database.java`、`MailService.java`、`ContractStore.java` 及 `data/*Migration.java`）仅输出只读观测计数，不产出修改红线源码的建议。",
        "",
        f"> **P5 锁序说明**：{lock_order.get('mitigation_note', MITIGATION_NOTE)}。",
        "",
        "### 风险等级分布",
        "",
        "| 风险等级 | 数量 |",
        "| --- | --- |",
    ]
    for sev in ("CRITICAL", "HIGH", "MEDIUM", "LOW"):
        lines.append(f"| **{sev}** | `{summary['by_severity'].get(sev, 0)}` |")

    lines.extend([
        "",
        "### 五类反模式分布",
        "",
        "| 规则编号 | 反模式类别 | 命中数 |",
        "| --- | --- | --- |",
    ])
    for rule_id, label in RULE_LABELS.items():
        lines.append(f"| `{rule_id}` | {label} | `{summary['by_rule'].get(rule_id, 0)}` |")

    if ratchet is not None:
        status = "PASS" if ratchet["passed"] else "FAIL"
        lines.extend([
            "",
            f"### P5 锁序基线棘轮：{status}",
            "",
            f"- 基线倒置：`{ratchet['baseline_inversions']}` | 当前倒置：`{ratchet['current_inversions']}` | 新增倒置：`{len(ratchet['new_inversions'])}` | 新增 3+ 环：`{len(ratchet['new_cycles_3plus'])}`",
        ])

    lines.extend([
        "",
        "## 2. 资产域风险等级表（金币/装备/邮件/交易/拍卖/点券/托管）",
        "",
        "| 风险等级 | 资产域 | 符号位置 | 规则 | 涉及表 | 红线观测 | 说明 |",
        "| --- | --- | --- | --- | --- | --- | --- |",
    ])
    if bare_points:
        for bp in bare_points:
            dom_str = ", ".join(ASSET_DOMAIN_CN.get(d, d) for d in bp["asset_domains"])
            tbl_str = ", ".join(bp["tables"]) if bp["tables"] else "-"
            red_str = "是 (`redline: true`，仅观测)" if bp["redline"] else "否"
            msg = bp["message"].replace("|", "\\|")
            lines.append(
                f"| **{bp['severity']}** | {dom_str} | `{bp['symbol']}` (`{bp['location']}`) "
                f"| `{bp['rule_id']}` | `{tbl_str}` | {red_str} | {msg} |"
            )
    else:
        lines.append("| - | 无 | - | - | - | - | 未发现资产域事务风险点 |")

    lines.extend([
        "",
        "## 3. 全量检出明细",
        "",
        "| # | 等级 | 规则 | 符号 | 文件行号 | 事务原语 | 红线 | 详情 |",
        "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ])
    for idx, f in enumerate(findings, 1):
        red_str = "红线只读" if f["redline"] else "普通"
        msg = f["message"].replace("|", "\\|")
        lines.append(
            f"| {idx} | **{f['severity']}** | `{f['rule_id']}` "
            f"| `{f['class_name']}.{f['method_name']}` | `{f['file']}:{f['line']}` "
            f"| `{f['tx_primitive']}` | {red_str} | {msg} |"
        )
    lines.append("")
    return "\n".join(lines)


def check_fail_threshold(report: dict[str, Any], fail_on: str) -> int:
    threshold = SEVERITY_ORDER.get(fail_on.upper(), 0)
    if threshold <= 0:
        return 0
    for f in report["findings"]:
        if f["redline"]:
            continue
        if SEVERITY_ORDER.get(f["severity"], 0) >= threshold:
            return 2
    return 0


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="L110 统一调用图级 SQLite 事务原子性静态审计器（零第三方依赖）"
    )
    parser.add_argument("--repo", default=".", help="待扫描仓库根目录（默认当前目录）")
    parser.add_argument("--scan-dir", default=None, help="可选：指定扫描子目录（如靶场目录）")
    parser.add_argument("--json-out", default=None, help="JSON 报告输出路径")
    parser.add_argument("--md-out", default=None, help="Markdown 风险等级表输出路径")
    parser.add_argument(
        "--fail-on",
        default="NONE",
        choices=("NONE", "LOW", "MEDIUM", "HIGH", "CRITICAL"),
        help="CI 门禁阈值：当存在 >= 该等级的非红线问题时返回非零退出码",
    )
    parser.add_argument(
        "--lock-order-baseline",
        default=None,
        help="可选：P5 多表写序基线棘轮 JSON 路径",
    )
    return parser


def _is_legacy_p3_cli(argv: list[str]) -> bool:
    """Detect legacy positional P3 invocation: l110_tx_atomicity_audit.py <path> [--format ...]"""
    if not argv:
        return False
    return not argv[0].startswith("-")


def _run_legacy_p3_cli(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="L110 Java manual transaction & connection leak auditor")
    parser.add_argument("paths", nargs="+", type=Path, help="Java files or directories to audit")
    parser.add_argument("--format", choices=("text", "json"), default="text", dest="output_format")
    parser.add_argument("--fail-on", choices=("none", "low", "medium", "high"), default="none")
    args = parser.parse_args(argv)

    findings = audit_paths(args.paths)
    if args.output_format == "json":
        print(json.dumps(summarize_findings(findings), ensure_ascii=False, indent=2))
    else:
        print(format_text_report(findings))

    if args.fail_on == "none":
        return 0
    threshold = P3_SEVERITY_ORDER[args.fail_on.upper()]
    return 1 if any(P3_SEVERITY_ORDER.get(item.severity, 0) >= threshold for item in findings) else 0


def main(argv: list[str] | None = None) -> int:
    raw_argv = sys.argv[1:] if argv is None else list(argv)
    if _is_legacy_p3_cli(raw_argv):
        return _run_legacy_p3_cli(raw_argv)

    args = build_arg_parser().parse_args(raw_argv)
    repo_root = Path(args.repo).resolve()
    scan_dir = Path(args.scan_dir).resolve() if args.scan_dir else None

    report = run_audit(repo_root, scan_dir=scan_dir)
    ratchet = (
        evaluate_lock_order_baseline(report, Path(args.lock_order_baseline))
        if args.lock_order_baseline
        else None
    )
    if ratchet is not None:
        report["lock_order"]["ratchet"] = ratchet

    if args.json_out:
        out_path = Path(args.json_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")

    if args.md_out:
        md_path = Path(args.md_out)
        md_path.parent.mkdir(parents=True, exist_ok=True)
        md_path.write_text(render_markdown_report(report, ratchet=ratchet), encoding="utf-8")

    meta = report["metadata"]
    summary = report["summary"]
    print(
        f"[L110] scanned={meta['scanned_files_count']} files "
        f"methods={meta['analyzed_methods_count']} "
        f"elapsed={meta['elapsed_seconds']}s "
        f"findings={summary['total_findings']} "
        f"(non_redline={summary['non_redline_findings']}, redline={summary['redline_findings']})"
    )
    if ratchet is not None and not ratchet["passed"]:
        print(
            f"[L110] RATCHET FAILED: new_inversions={ratchet['new_inversions']} "
            f"new_cycles={ratchet['new_cycles_3plus']}"
        )
        return 1
    return check_fail_threshold(report, args.fail_on)


if __name__ == "__main__":
    sys.exit(main())
