# 【模块职责】提供面向 XML、Lua、TSV/CSV、SQL、S-box 与 SDB 的离线领域语义指纹提取与分级漂移告警引擎。
# 【上游入口与下游输出】供 CLI 与安全审计回归套件调用；输入基线/目标目录，输出结构化 JSON 分级告警（CRITICAL/HIGH/INFO）。
# 【线程模型与不变量】纯离线无状态只读扫描，严禁修改工作区资产；告警级别严格限定为 CRITICAL、HIGH、INFO。
# 【安全修改指南】修改提取器或关键字分级规则后，运行 python3 -m unittest tools/security_auditor/test_l111_asset_integrity_manifest.py。
from __future__ import annotations

import argparse
import base64
import csv
import hashlib
import json
import re
import sqlite3
import struct
import xml.etree.ElementTree as ET
import zlib
from pathlib import Path
from typing import Any, Callable

SEVERITIES = ("CRITICAL", "HIGH", "INFO")
SBOX_SEED, SBOX_MULT, SBOX_XOR, SBOX_BYTES = 20, 73, 21, 65536
SQLITE_MAGIC = b"SQLite format 3\x00"
MAX_RAW_CACHE = 262144

XML_CRITICAL_KEYS = (
    "drop", "rate", "prob", "chance", "enhance", "upgrade", "price", "cost",
    "gold", "cash", "discount", "skill", "damage", "atk", "exp", "xp",
    "reward", "limit", "count", "weight", "mult", "factor", "bonus",
    "item", "shop", "offer", "enable", "npc",
)
SQL_CRITICAL_COLS = (
    "price", "discount", "rate", "reward", "limit", "count", "quantity",
    "gold", "cash", "kpoint", "mileage", "usable", "product", "setting",
    "value", "exp", "damage", "level", "slot", "fee", "prob",
)
SQL_PK_HINTS = {
    "direct_purchase_product": ("oid_product",),
    "direct_purchase_relation": ("parent_oid_product", "ordinal"),
    "direct_purchase_catalog_entry": ("ordinal",),
    "direct_purchase_seed_source": ("source_sha256",),
    "gameplay_setting": ("setting_key", "key"),
}
TSV_CRITICAL_NAMES = ("p12_s2c_catalog.tsv", "native_scalar_schema.tsv", "p12_wire_schemas.tsv")
LUA_TOKEN_RE = re.compile(
    r"(?P<ident>[A-Za-z_][A-Za-z0-9_]*)|(?P<hex>0[xX][0-9A-Fa-f]+)"
    r"|(?P<num>(?:\d+\.\d*|\.\d+|\d+)(?:[eE][+-]?\d+)?)|(?P<op>==|~=|<=|>=|\.\.\.|\.\.|[+\-*/%^#<>])"
)
LUA_OPS = {"+", "-", "*", "/", "%", "^", "==", "~=", "<=", ">=", "<", ">", "and", "or", "not"}
SQL_INSERT_RE = re.compile(
    r"INSERT\s+(?:OR\s+\w+\s+)?INTO\s+[`\"']?(\w+)[`\"']?\s*(?:\(([^)]*)\)\s*)?VALUES\s*\((.*?)\)\s*;",
    re.IGNORECASE | re.DOTALL,
)
SQL_CREATE_TABLE_RE = re.compile(
    r"^CREATE\s+(?:TEMP(?:ORARY)?\s+)?TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?[`\"'\[]?(\w+)[`\"'\]]?\s*\(",
    re.IGNORECASE,
)
SQL_CREATE_INDEX_RE = re.compile(
    r"^CREATE\s+(?:UNIQUE\s+)?INDEX\s+(?:IF\s+NOT\s+EXISTS\s+)?[`\"'\[]?(\w+)[`\"'\]]?\s+ON\s+",
    re.IGNORECASE,
)
SQL_TABLE_CONSTRAINT_KEYWORDS = frozenset({"PRIMARY", "UNIQUE", "CHECK", "FOREIGN", "CONSTRAINT"})
PROPERTIES_CRITICAL_KEYS = (
    "bind", "port", "db", "resource", "rebalance", "cash", "gold", "bound",
    "multiplier", "membership", "enhance", "xp", "loot", "pity",
    "loginbatch", "gateway", "frame", "keepalive",
)
ADDED_CRITICAL_KINDS = frozenset({"xml", "lua", "sbox", "sdb", "csv", "opcodes_csv", "tsv"})
EXCLUDED_DIR_NAMES = frozenset({"admin-console"})
DEFAULT_GLOBS = (
    "resource-minimal/**/*.xml",
    "resource-minimal/**/*.lua",
    "resource-minimal/**/*.tsv",
    "resource-minimal/**/*.sql",
    "resource-minimal/**/*.sdb",
    "server-source/src/main/resources/**/*.csv",
    "server-source/src/main/resources/**/*.tsv",
    "server-source/src/main/resources/**/*.sql",
    "server-source/src/main/resources/**/*.properties",
    "server-source/src/main/resources/**/sbox_*.bin",
    "server-source/src/main/resources/**/*.xml",
)


def make_alert(
    locator: str, old_val: Any, new_val: Any, severity: str, category: str, rel: str, reason: str
) -> dict[str, Any]:
    if severity not in SEVERITIES:
        raise ValueError(f"Unsupported severity: {severity}")
    return {
        "locator": locator,
        "old_value": "" if old_val is None else str(old_val),
        "new_value": "" if new_val is None else str(new_val),
        "severity": severity,
        "category": category,
        "file": rel,
        "reason": reason,
    }


def decode_text(raw: bytes) -> str:
    if raw.startswith((b"\xff\xfe", b"\xfe\xff")):
        return raw.decode("utf-16")
    for enc in ("utf-8-sig", "utf-8", "cp949", "latin-1"):
        try:
            text = raw.decode(enc)
            if "\x00" not in text:
                return text
        except UnicodeDecodeError:
            continue
    return raw.decode("latin-1", errors="replace")


def sha256_hex(raw: bytes) -> str:
    return hashlib.sha256(raw).hexdigest()


def opcode_hash16(name: str) -> int:
    digest = hashlib.md5(name.encode("utf-8")).hexdigest()
    acc = 0
    for byte in digest.encode("ascii"):
        acc = (byte % 31 + acc * 31) % 64000000
    return acc & 0xFFFF


def generate_sbox_tables() -> tuple[bytes, bytes]:
    enc, dec = bytearray(SBOX_BYTES), bytearray(SBOX_BYTES)
    for row_idx in range(256):
        row = ((row_idx * SBOX_MULT) & 0xFF) ^ SBOX_XOR
        row_key = ((row * SBOX_MULT) & 0xFF) ^ SBOX_XOR
        for col_idx in range(256):
            local_val = ((col_idx * SBOX_MULT) & 0xFF) ^ SBOX_XOR
            mapped = ((local_val + row_key) ^ SBOX_SEED) & 0xFF
            enc[row * 256 + col_idx] = mapped
            dec[row * 256 + mapped] = col_idx
    return bytes(enc), bytes(dec)


EXPECTED_SBOX_ENC, EXPECTED_SBOX_DEC = generate_sbox_tables()


def _pack_raw(raw: bytes) -> str | None:
    return None if len(raw) > MAX_RAW_CACHE else base64.b64encode(zlib.compress(raw, 6)).decode("ascii")


def _unpack_raw(encoded: str | None) -> bytes | None:
    return zlib.decompress(base64.b64decode(encoded.encode("ascii"))) if encoded else None


def find_first_byte_diff(old_raw: bytes, new_raw: bytes) -> tuple[int, str, str]:
    limit = min(len(old_raw), len(new_raw))
    for idx in range(limit):
        if old_raw[idx] != new_raw[idx]:
            return idx, f"0x{old_raw[idx]:02x}", f"0x{new_raw[idx]:02x}"
    return limit, f"len={len(old_raw)}", f"len={len(new_raw)}"


def _formatting_alert(rel: str, old: dict[str, Any], new: dict[str, Any], cat: str) -> list[dict[str, Any]]:
    if old["sha256"] == new["sha256"]:
        return []
    return [make_alert(f"{rel}:formatting", old["sha256"][:16], new["sha256"][:16], "INFO", cat, rel, "仅注释或格式空白变化")]


def _diff_row_cols(
    prefix: str, rel: str, cat: str, old_row: dict[str, str], new_row: dict[str, str],
    cols: list[str], sev_fn: Callable[[str], str],
) -> list[dict[str, Any]]:
    alerts: list[dict[str, Any]] = []
    for col in cols:
        ov, nv = old_row.get(col, ""), new_row.get(col, "")
        if ov != nv:
            alerts.append(make_alert(f"{prefix}:col={col}", ov, nv, sev_fn(col), cat, rel, f"字段 {col} 变更"))
    return alerts


def _xml_walk(elem: ET.Element, xpath: str, out: dict[str, str]) -> None:
    out[xpath] = elem.tag
    for attr_k, attr_v in sorted(elem.attrib.items()):
        out[f"{xpath}/@{attr_k}"] = attr_v.strip()
    text = (elem.text or "").strip()
    if text:
        out[f"{xpath}/text()"] = text
    counts: dict[str, int] = {}
    for child in elem:
        counts[child.tag] = counts.get(child.tag, 0) + 1
    seen: dict[str, int] = {}
    for child in elem:
        seen[child.tag] = seen.get(child.tag, 0) + 1
        suffix = f"[{seen[child.tag]}]" if counts[child.tag] > 1 else ""
        _xml_walk(child, f"{xpath}/{child.tag}{suffix}", out)


def extract_xml(raw: bytes) -> dict[str, Any]:
    try:
        root = ET.fromstring(decode_text(raw).lstrip("\ufeff"))
    except ET.ParseError as exc:
        return {"parse_error": str(exc), "nodes": {}}
    nodes: dict[str, str] = {}
    _xml_walk(root, f"/{root.tag}", nodes)
    return {"parse_error": None, "nodes": nodes}


def _xml_sev(xpath: str, val: str = "") -> str:
    low = f"{xpath} {val}".lower()
    return "CRITICAL" if any(key in low for key in XML_CRITICAL_KEYS) else "HIGH"


def diff_xml(rel: str, old: dict[str, Any], new: dict[str, Any]) -> list[dict[str, Any]]:
    if new["data"]["parse_error"]:
        return [make_alert(f"{rel}:xml:parse", "valid", new["data"]["parse_error"], "CRITICAL", "xml", rel, "XML 解析失败")]
    old_n, new_n = old["data"]["nodes"], new["data"]["nodes"]
    alerts: list[dict[str, Any]] = []
    for path in sorted(set(old_n) | set(new_n)):
        ov, nv = old_n.get(path), new_n.get(path)
        if ov is None:
            alerts.append(make_alert(f"{rel}:{path}", "", nv, _xml_sev(path, nv or ""), "xml", rel, "XML 新增未登记节点或属性"))
        elif nv is None:
            alerts.append(make_alert(f"{rel}:{path}", ov, "", _xml_sev(path, ov), "xml", rel, "XML 节点或属性被删除"))
        elif ov != nv:
            alerts.append(make_alert(f"{rel}:{path}", ov, nv, _xml_sev(path, f"{ov} {nv}"), "xml", rel, "XML 语义字段值发生漂移"))
    return alerts or _formatting_alert(rel, old, new, "xml")


def _match_long_bracket(text: str, pos: int) -> int:
    if pos >= len(text) or text[pos] != "[":
        return -1
    idx = pos + 1
    while idx < len(text) and text[idx] == "=":
        idx += 1
    return idx - pos - 1 if idx < len(text) and text[idx] == "[" else -1


def strip_lua_comments_and_strings(text: str) -> str:
    out: list[str] = []
    i, n = 0, len(text)
    while i < n:
        ch = text[i]
        if ch == "-" and i + 1 < n and text[i + 1] == "-":
            eqs = _match_long_bracket(text, i + 2)
            if eqs >= 0:
                end_tok = "]" + "=" * eqs + "]"
                end = text.find(end_tok, i + 4 + eqs)
                stop = n if end < 0 else end + len(end_tok)
                out.append("\n" * text[i:stop].count("\n"))
                i = stop
                continue
            nl = text.find("\n", i)
            i = n if nl < 0 else nl
            continue
        if ch in ("'", '"'):
            j = i + 1
            while j < n and text[j] != ch:
                j += 2 if text[j] == "\\" else 1
            stop = min(n, j + 1)
            out.append(" " + "\n" * text[i:stop].count("\n"))
            i = stop
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def _record_lua_tokens(entry: dict[str, Any], lineno: int, toks: list[re.Match[str]]) -> None:
    for tok in toks:
        kind, val = tok.lastgroup, tok.group(0)
        entry["tokens"].append(val)
        if kind in ("num", "hex"):
            entry["numbers"].append([lineno, val])
        elif val in LUA_OPS:
            entry["ops"].append([lineno, val])


def extract_lua(raw: bytes) -> dict[str, Any]:
    cleaned = strip_lua_comments_and_strings(decode_text(raw))
    funcs: dict[str, dict[str, Any]] = {}
    scope, depth = "<module>", 0
    for lineno, line in enumerate(cleaned.splitlines(), 1):
        m = re.match(r"^\s*(?:local\s+)?function\s+([A-Za-z_][\w.:]*)\s*\(", line)
        if m and depth == 0:
            scope, depth = m.group(1), 1
        elif depth > 0:
            depth += len(re.findall(r"\b(?:function|if|for|while|repeat)\b", line))
            depth -= len(re.findall(r"\b(?:end|until)\b", line))
        toks = list(LUA_TOKEN_RE.finditer(line))
        if scope != "<module>" or toks:
            entry = funcs.setdefault(scope, {"start_line": lineno, "numbers": [], "ops": [], "tokens": []})
            _record_lua_tokens(entry, lineno, toks)
        if depth <= 0:
            scope, depth = "<module>", 0
    for info in funcs.values():
        info["token_hash"] = sha256_hex(" ".join(info.pop("tokens")).encode("utf-8"))[:16]
    return {"functions": funcs}


def _diff_lua_seq(rel: str, fname: str, old_s: list[Any], new_s: list[Any], kind: str) -> list[dict[str, Any]]:
    alerts: list[dict[str, Any]] = []
    for idx in range(max(len(old_s), len(new_s))):
        o = old_s[idx] if idx < len(old_s) else None
        n = new_s[idx] if idx < len(new_s) else None
        if o is None and n is not None:
            return alerts + [make_alert(f"{rel}:{fname}:{n[0]}", "", n[1], "CRITICAL", "lua", rel, f"Lua 函数插入{kind}")]
        if n is None and o is not None:
            return alerts + [make_alert(f"{rel}:{fname}:{o[0]}", o[1], "", "CRITICAL", "lua", rel, f"Lua 函数删除{kind}")]
        if o and n and o[1] != n[1]:
            alerts.append(make_alert(f"{rel}:{fname}:{n[0]}", o[1], n[1], "CRITICAL", "lua", rel, f"Lua 函数{kind}数值漂移"))
    return alerts


def diff_lua(rel: str, old: dict[str, Any], new: dict[str, Any]) -> list[dict[str, Any]]:
    old_f, new_f = old["data"]["functions"], new["data"]["functions"]
    alerts: list[dict[str, Any]] = []
    for fname in sorted(set(old_f) | set(new_f)):
        if fname not in new_f:
            alerts.append(make_alert(f"{rel}:{fname}:{old_f[fname]['start_line']}", fname, "", "CRITICAL", "lua", rel, "Lua 函数被删除"))
            continue
        if fname not in old_f:
            alerts.append(make_alert(f"{rel}:{fname}:{new_f[fname]['start_line']}", "", fname, "CRITICAL", "lua", rel, "Lua 新增未登记函数"))
            continue
        f_alerts = _diff_lua_seq(rel, fname, old_f[fname]["numbers"], new_f[fname]["numbers"], "数值常数")
        f_alerts = f_alerts or _diff_lua_seq(rel, fname, old_f[fname]["ops"], new_f[fname]["ops"], "运算符")
        if not f_alerts and old_f[fname]["token_hash"] != new_f[fname]["token_hash"]:
            alerts.append(make_alert(f"{rel}:{fname}:{new_f[fname]['start_line']}", old_f[fname]["token_hash"], new_f[fname]["token_hash"], "CRITICAL", "lua", rel, "Lua 函数语句结构变更"))
        alerts.extend(f_alerts)
    return alerts or _formatting_alert(rel, old, new, "lua")


def extract_opcodes_csv(raw: bytes) -> dict[str, Any]:
    rows, violations = {}, []
    for lineno, line in enumerate(decode_text(raw).splitlines(), 1):
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        parts = [p.strip() for p in next(csv.reader([stripped]))]
        if len(parts) < 2:
            violations.append({"line": lineno, "name": stripped, "expected": "valid_csv", "actual": stripped})
            continue
        op_raw, name = parts[0], parts[1]
        rows[name] = {
            "opcode": op_raw,
            "direction": parts[2] if len(parts) > 2 else "",
            "status": parts[3] if len(parts) > 3 else "",
            "line": str(lineno),
        }
        expected = opcode_hash16(name)
        try:
            actual = int(op_raw, 0)
        except ValueError:
            actual = -1
        if actual != expected:
            violations.append({"line": lineno, "name": name, "expected": f"0x{expected:04X}", "actual": op_raw})
    return {"rows": rows, "violations": violations}


def diff_opcodes_csv(rel: str, old: dict[str, Any], new: dict[str, Any]) -> list[dict[str, Any]]:
    alerts = [
        make_alert(f"{rel}:opcode:{v['name']}:line={v['line']}", v["expected"], v["actual"], "CRITICAL", "csv", rel, "opcode 与 hash16(md5(name)) 不一致")
        for v in new["data"]["violations"]
    ]
    old_r, new_r = old["data"]["rows"], new["data"]["rows"]
    for name in sorted(set(old_r) | set(new_r)):
        if name not in new_r:
            alerts.append(make_alert(f"{rel}:pk={name}", old_r[name]["opcode"], "", "CRITICAL", "csv", rel, "opcodes.csv 行被删除"))
        elif name not in old_r:
            alerts.append(make_alert(f"{rel}:pk={name}", "", new_r[name]["opcode"], "CRITICAL", "csv", rel, "opcodes.csv 新增未登记协议行"))
        else:
            alerts.extend(_diff_row_cols(f"{rel}:pk={name}", rel, "csv", old_r[name], new_r[name], ["opcode", "direction", "status"], lambda _: "CRITICAL"))
    return alerts or _formatting_alert(rel, old, new, "csv")


def _tsv_pk_indices(rel: str, cols: list[str], raw_rows: list[list[str]]) -> tuple[int, ...]:
    name = Path(rel).name
    if name == "native_scalar_schema.tsv" and len(cols) >= 3:
        return (0, 1, 2)
    if name == "p12_s2c_catalog.tsv" and len(cols) >= 4:
        return (0, 3)
    for k in (1, 2, 3):
        if len(cols) >= k and len({tuple(r[:k]) for r in raw_rows}) == len(raw_rows):
            return tuple(range(k))
    return (0,)


def extract_tsv(rel: str, raw: bytes) -> dict[str, Any]:
    header, raw_rows = [], []
    for line in decode_text(raw).splitlines():
        if not line.strip():
            continue
        if line.startswith("#"):
            if not header and "\t" in line:
                header = [c.strip() for c in line.lstrip("#").strip().split("\t")]
            continue
        parts = line.split("\t")
        if not header:
            header = [c.strip() for c in parts]
        else:
            raw_rows.append(parts)
    pk_idx = _tsv_pk_indices(rel, header, raw_rows)
    rows: dict[str, dict[str, str]] = {}
    for row_num, parts in enumerate(raw_rows, 1):
        pk = "|".join(parts[i] if i < len(parts) else "" for i in pk_idx)
        pk = f"{pk}#{row_num}" if pk in rows else pk
        rows[pk] = {header[i] if i < len(header) else f"col{i}": parts[i] for i in range(len(parts))}
    return {"header": header, "rows": rows}


def diff_tsv(rel: str, old: dict[str, Any], new: dict[str, Any]) -> list[dict[str, Any]]:
    sev = "CRITICAL" if Path(rel).name in TSV_CRITICAL_NAMES else "HIGH"
    old_r, new_r = old["data"]["rows"], new["data"]["rows"]
    alerts: list[dict[str, Any]] = []
    for pk in sorted(set(old_r) | set(new_r)):
        if pk not in new_r:
            alerts.append(make_alert(f"{rel}:pk={pk}", json.dumps(old_r[pk], ensure_ascii=False), "", sev, "tsv", rel, "TSV 行被删除"))
        elif pk not in old_r:
            alerts.append(make_alert(f"{rel}:pk={pk}", "", json.dumps(new_r[pk], ensure_ascii=False), sev, "tsv", rel, "TSV 新增行"))
        else:
            cols = sorted(set(old_r[pk]) | set(new_r[pk]))
            alerts.extend(_diff_row_cols(f"{rel}:pk={pk}", rel, "tsv", old_r[pk], new_r[pk], cols, lambda _: sev))
    return alerts or _formatting_alert(rel, old, new, "tsv")


def _split_sql_values(raw_vals: str) -> list[str]:
    vals, buf, in_quote, i, n = [], [], False, 0, len(raw_vals)
    while i < n:
        ch = raw_vals[i]
        if in_quote:
            if ch == "'" and i + 1 < n and raw_vals[i + 1] == "'":
                buf.append("'")
                i += 2
                continue
            in_quote = ch != "'"
            if in_quote:
                buf.append(ch)
        elif ch == "'":
            in_quote = True
        elif ch == ",":
            vals.append("".join(buf).strip())
            buf = []
        else:
            buf.append(ch)
        i += 1
    vals.append("".join(buf).strip())
    return vals


def _split_sql_statements(cleaned: str) -> list[str]:
    stmts, buf, in_quote, i, n = [], [], False, 0, len(cleaned)
    while i < n:
        ch = cleaned[i]
        if in_quote:
            buf.append(ch)
            if ch == "'" and i + 1 < n and cleaned[i + 1] == "'":
                buf.append("'")
                i += 2
                continue
            if ch == "'":
                in_quote = False
        elif ch == "'":
            in_quote = True
            buf.append(ch)
        elif ch == ";":
            stmt = "".join(buf).strip()
            if stmt:
                stmts.append(stmt)
            buf = []
        else:
            buf.append(ch)
        i += 1
    tail = "".join(buf).strip()
    if tail:
        stmts.append(tail)
    return stmts


def _extract_balanced_parens(text: str, open_idx: int) -> str | None:
    depth, in_quote, i, n = 0, False, open_idx, len(text)
    while i < n:
        ch = text[i]
        if in_quote:
            if ch == "'" and i + 1 < n and text[i + 1] == "'":
                i += 2
                continue
            if ch == "'":
                in_quote = False
        elif ch == "'":
            in_quote = True
        elif ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
            if depth == 0:
                return text[open_idx + 1 : i]
        i += 1
    return None


def _split_top_level_commas(body: str) -> list[str]:
    items, buf, depth, in_quote, i, n = [], [], 0, False, 0, len(body)
    while i < n:
        ch = body[i]
        if in_quote:
            buf.append(ch)
            if ch == "'" and i + 1 < n and body[i + 1] == "'":
                buf.append("'")
                i += 2
                continue
            if ch == "'":
                in_quote = False
        elif ch == "'":
            in_quote = True
            buf.append(ch)
        elif ch == "(":
            depth += 1
            buf.append(ch)
        elif ch == ")":
            depth = max(0, depth - 1)
            buf.append(ch)
        elif ch == "," and depth == 0:
            item = " ".join("".join(buf).split())
            if item:
                items.append(item)
            buf = []
        else:
            buf.append(ch)
        i += 1
    tail = " ".join("".join(buf).split())
    if tail:
        items.append(tail)
    return items


def _parse_create_table_ddl(stmt: str, match: re.Match[str]) -> tuple[str, dict[str, Any]]:
    table = match.group(1)
    body = _extract_balanced_parens(stmt, match.end() - 1) or ""
    columns: dict[str, str] = {}
    constraints: list[str] = []
    for item in _split_top_level_commas(body):
        parts = item.split(None, 1)
        head = parts[0].strip("`\"'[]")
        if head.upper() in SQL_TABLE_CONSTRAINT_KEYWORDS:
            constraints.append(item)
        else:
            columns[head] = parts[1] if len(parts) > 1 else ""
    return f"table={table}", {"columns": columns, "constraints": constraints, "raw": " ".join(stmt.split())}


def _extract_sql_ddl(cleaned: str) -> dict[str, dict[str, Any]]:
    ddl: dict[str, dict[str, Any]] = {}
    for stmt in _split_sql_statements(cleaned):
        if re.match(r"^INSERT\b", stmt, re.IGNORECASE):
            continue
        m_table = SQL_CREATE_TABLE_RE.match(stmt)
        if m_table:
            key, entry = _parse_create_table_ddl(stmt, m_table)
        else:
            m_idx = SQL_CREATE_INDEX_RE.match(stmt)
            norm = " ".join(stmt.split())
            if m_idx:
                key, entry = f"index={m_idx.group(1)}", {"raw": norm}
            else:
                head = norm.split(None, 1)[0].upper() if norm else "STMT"
                key, entry = f"stmt={head}", {"raw": norm}
        if key in ddl:
            key = f"{key}#{len(ddl)}"
        ddl[key] = entry
    return ddl


def extract_sql(raw: bytes) -> dict[str, Any]:
    cleaned = re.sub(r"--[^\n]*", "", re.sub(r"/\*.*?\*/", "", decode_text(raw), flags=re.DOTALL))
    tables: dict[str, dict[str, dict[str, str]]] = {}
    for m in SQL_INSERT_RE.finditer(cleaned):
        table = m.group(1)
        cols = [c.strip().strip("`\"'") for c in m.group(2).split(",")] if m.group(2) else []
        vals = _split_sql_values(m.group(3))
        cols = cols or [f"col{i}" for i in range(len(vals))]
        record = {cols[i] if i < len(cols) else f"col{i}": vals[i] for i in range(len(vals))}
        pk_cols = [c for c in SQL_PK_HINTS.get(table, ()) if c in record]
        if pk_cols:
            pk = "|".join(record[c] for c in pk_cols)
        else:
            pk = vals[0] if vals else ""
        bucket = tables.setdefault(table, {})
        bucket[f"{pk}#{len(bucket)}" if pk in bucket else pk] = record
    return {"tables": tables, "ddl": _extract_sql_ddl(cleaned)}


def _sql_col_sev(col: str) -> str:
    return "CRITICAL" if any(k in col.lower() for k in SQL_CRITICAL_COLS) else "HIGH"


def _diff_sql_table_ddl(rel: str, key: str, old_e: dict[str, Any], new_e: dict[str, Any]) -> list[dict[str, Any]]:
    alerts: list[dict[str, Any]] = []
    old_c, new_c = old_e.get("columns", {}), new_e.get("columns", {})
    for col in sorted(set(old_c) | set(new_c)):
        ov, nv = old_c.get(col), new_c.get(col)
        if ov is None:
            alerts.append(make_alert(f"{rel}:ddl:{key}:col={col}", "", nv, "CRITICAL", "sql", rel, f"SQL 表定义新增列 {col}"))
        elif nv is None:
            alerts.append(make_alert(f"{rel}:ddl:{key}:col={col}", ov, "", "CRITICAL", "sql", rel, f"SQL 表定义删除列 {col}"))
        elif ov != nv:
            alerts.append(make_alert(f"{rel}:ddl:{key}:col={col}", ov, nv, _sql_col_sev(col), "sql", rel, f"SQL 表定义列 {col} 变更"))
    if old_e.get("constraints", []) != new_e.get("constraints", []):
        old_s = "; ".join(old_e.get("constraints", []))
        new_s = "; ".join(new_e.get("constraints", []))
        alerts.append(make_alert(f"{rel}:ddl:{key}:constraints", old_s, new_s, "CRITICAL", "sql", rel, "SQL 表级约束变更"))
    if not alerts and old_e.get("raw", "") != new_e.get("raw", ""):
        alerts.append(make_alert(f"{rel}:ddl:{key}", old_e.get("raw", ""), new_e.get("raw", ""), "CRITICAL", "sql", rel, "SQL 表定义子句变更"))
    return alerts


def _diff_sql_ddl(rel: str, old_ddl: dict[str, Any], new_ddl: dict[str, Any]) -> list[dict[str, Any]]:
    alerts: list[dict[str, Any]] = []
    for key in sorted(set(old_ddl) | set(new_ddl)):
        if key not in new_ddl:
            alerts.append(make_alert(f"{rel}:ddl:{key}", old_ddl[key].get("raw", ""), "", "CRITICAL", "sql", rel, "SQL DDL 定义被删除"))
        elif key not in old_ddl:
            alerts.append(make_alert(f"{rel}:ddl:{key}", "", new_ddl[key].get("raw", ""), "CRITICAL", "sql", rel, "SQL 新增未登记 DDL 定义"))
        elif "columns" in old_ddl[key] and "columns" in new_ddl[key]:
            alerts.extend(_diff_sql_table_ddl(rel, key, old_ddl[key], new_ddl[key]))
        elif old_ddl[key].get("raw", "") != new_ddl[key].get("raw", ""):
            alerts.append(make_alert(f"{rel}:ddl:{key}", old_ddl[key].get("raw", ""), new_ddl[key].get("raw", ""), "CRITICAL", "sql", rel, "SQL DDL 语句变更"))
    return alerts


def diff_sql(rel: str, old: dict[str, Any], new: dict[str, Any]) -> list[dict[str, Any]]:
    old_t, new_t = old["data"]["tables"], new["data"]["tables"]
    alerts: list[dict[str, Any]] = _diff_sql_ddl(rel, old["data"].get("ddl", {}), new["data"].get("ddl", {}))
    for table in sorted(set(old_t) | set(new_t)):
        o_rows, n_rows = old_t.get(table, {}), new_t.get(table, {})
        for pk in sorted(set(o_rows) | set(n_rows)):
            if pk not in n_rows:
                alerts.append(make_alert(f"{rel}:{table}:pk={pk}", json.dumps(o_rows[pk], ensure_ascii=False), "", "CRITICAL", "sql", rel, "SQL 默认值行被删除"))
            elif pk not in o_rows:
                alerts.append(make_alert(f"{rel}:{table}:pk={pk}", "", json.dumps(n_rows[pk], ensure_ascii=False), "CRITICAL", "sql", rel, "SQL 新增未登记默认值行"))
            else:
                cols = sorted(set(o_rows[pk]) | set(n_rows[pk]))
                alerts.extend(_diff_row_cols(f"{rel}:{table}:pk={pk}", rel, "sql", o_rows[pk], n_rows[pk], cols, _sql_col_sev))
    return alerts or _formatting_alert(rel, old, new, "sql")


def extract_properties(raw: bytes) -> dict[str, Any]:
    entries: dict[str, str] = {}
    for line in decode_text(raw).splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith(("#", "!")):
            continue
        sep_match = re.search(r"[=:]", stripped)
        if sep_match:
            idx = sep_match.start()
            key, val = stripped[:idx].strip(), stripped[idx + 1 :].strip()
        else:
            parts = stripped.split(None, 1)
            key, val = parts[0], parts[1].strip() if len(parts) > 1 else ""
        if key:
            entries[key] = val
    return {"entries": entries}


def _properties_sev(key: str) -> str:
    low = key.lower()
    return "CRITICAL" if any(tok in low for tok in PROPERTIES_CRITICAL_KEYS) else "HIGH"


def diff_properties(rel: str, old: dict[str, Any], new: dict[str, Any]) -> list[dict[str, Any]]:
    old_e, new_e = old["data"].get("entries", {}), new["data"].get("entries", {})
    alerts: list[dict[str, Any]] = []
    for key in sorted(set(old_e) | set(new_e)):
        ov, nv = old_e.get(key), new_e.get(key)
        if ov is None:
            alerts.append(make_alert(f"{rel}:key={key}", "", nv, _properties_sev(key), "properties", rel, "properties 新增未登记配置键"))
        elif nv is None:
            alerts.append(make_alert(f"{rel}:key={key}", ov, "", _properties_sev(key), "properties", rel, "properties 配置键被删除"))
        elif ov != nv:
            alerts.append(make_alert(f"{rel}:key={key}", ov, nv, _properties_sev(key), "properties", rel, f"properties 配置键 {key} 变更"))
    return alerts or _formatting_alert(rel, old, new, "properties")


def audit_sbox_bytes(rel: str, raw: bytes) -> list[dict[str, Any]]:
    expected = EXPECTED_SBOX_ENC if "encode" in Path(rel).name else EXPECTED_SBOX_DEC
    if len(raw) != SBOX_BYTES:
        return [make_alert(f"{rel}:length", str(SBOX_BYTES), str(len(raw)), "CRITICAL", "sbox", rel, "S-box 字节长度不等于 65536")]
    alerts: list[dict[str, Any]] = []
    for offset in range(SBOX_BYTES):
        if raw[offset] != expected[offset]:
            row, col = divmod(offset, 256)
            alerts.append(make_alert(f"{rel}:offset=0x{offset:04x}(row={row},col={col})", f"0x{expected[offset]:02x}", f"0x{raw[offset]:02x}", "CRITICAL", "sbox", rel, "S-box 字节与确定性公式不匹配"))
            if len(alerts) >= 16:
                break
    bad_rows = [r for r in range(256) if len(set(raw[r * 256 : (r + 1) * 256])) != 256]
    if bad_rows:
        r0 = bad_rows[0]
        alerts.append(make_alert(f"{rel}:bijection:row={r0}", "256/256", f"{len(set(raw[r0 * 256 : (r0 + 1) * 256]))}/256", "CRITICAL", "sbox", rel, "S-box 破坏 256/256 双射性质"))
    return alerts


def _first_inverse_mismatch(enc: bytes, dec: bytes) -> tuple[int, int, int] | None:
    for row in range(256):
        base = row * 256
        for col in range(256):
            rt = dec[base + enc[base + col]]
            if rt != col:
                return row, col, rt
    return None


def audit_sbox_pair(root: Path, rel_paths: list[str]) -> list[dict[str, Any]]:
    by_dir: dict[str, dict[str, str]] = {}
    for rel in rel_paths:
        if Path(rel).name in ("sbox_encode.bin", "sbox_decode.bin"):
            by_dir.setdefault(str(Path(rel).parent), {})[Path(rel).name] = rel
    alerts: list[dict[str, Any]] = []
    for pair in by_dir.values():
        if "sbox_encode.bin" not in pair or "sbox_decode.bin" not in pair:
            continue
        enc, dec = (root / pair["sbox_encode.bin"]).read_bytes(), (root / pair["sbox_decode.bin"]).read_bytes()
        if len(enc) != SBOX_BYTES or len(dec) != SBOX_BYTES:
            continue
        hit = _first_inverse_mismatch(enc, dec)
        if hit:
            r, c, rt = hit
            rel_enc = pair["sbox_encode.bin"]
            alerts.append(make_alert(f"{rel_enc}:inverse:row={r},col={c}", f"0x{c:02x}", f"0x{rt:02x}", "CRITICAL", "sbox", rel_enc, "S-box 编解码表互逆性质被破坏"))
    return alerts


def extract_sdb(path: Path, raw: bytes) -> dict[str, Any]:
    magic_ok = raw[:16] == SQLITE_MAGIC
    raw_ps = struct.unpack(">H", raw[16:18])[0] if len(raw) >= 18 else 0
    page_size = 65536 if raw_ps == 1 else raw_ps
    tables, tables_hash = [], ""
    if magic_ok:
        try:
            conn = sqlite3.connect(f"file:{path}?mode=ro&immutable=1", uri=True)
            rows = conn.execute("SELECT name, COALESCE(sql,'') FROM sqlite_master WHERE type='table' ORDER BY name").fetchall()
            conn.close()
            tables = [r[0] for r in rows]
            tables_hash = sha256_hex(json.dumps(rows, ensure_ascii=False).encode("utf-8"))[:16]
        except sqlite3.Error as exc:
            tables_hash = f"error:{exc}"
    return {"magic_hex": raw[:16].hex(), "magic_ok": magic_ok, "page_size": page_size, "tables": tables, "tables_hash": tables_hash}


def diff_sdb(rel: str, old: dict[str, Any], new: dict[str, Any]) -> list[dict[str, Any]]:
    od, nd = old["data"], new["data"]
    alerts: list[dict[str, Any]] = []
    if not nd["magic_ok"] or od["magic_hex"] != nd["magic_hex"]:
        alerts.append(make_alert(f"{rel}:header:magic", SQLITE_MAGIC.hex(), nd["magic_hex"], "CRITICAL", "sdb", rel, "SDB/SQLite 16 字节头部魔数异常"))
    if od["page_size"] != nd["page_size"]:
        alerts.append(make_alert(f"{rel}:header:page_size", str(od["page_size"]), str(nd["page_size"]), "CRITICAL", "sdb", rel, "SDB/SQLite 页大小被篡改"))
    if od["tables_hash"] != nd["tables_hash"]:
        alerts.append(make_alert(f"{rel}:schema:tables_hash", od["tables_hash"], nd["tables_hash"], "CRITICAL", "sdb", rel, "SDB/SQLite 表清单或结构哈希变更"))
    return alerts


def classify_file(rel: str) -> str:
    name, suffix = Path(rel).name.lower(), Path(rel).suffix.lower()
    if name in ("sbox_encode.bin", "sbox_decode.bin"):
        return "sbox"
    if name == "opcodes.csv":
        return "opcodes_csv"
    return {
        ".xml": "xml",
        ".lua": "lua",
        ".tsv": "tsv",
        ".csv": "csv",
        ".sql": "sql",
        ".properties": "properties",
        ".db": "sdb",
        ".sdb": "sdb",
    }.get(suffix, "binary")


def extract_file(root: Path, rel: str) -> dict[str, Any]:
    path = root / rel
    raw = path.read_bytes()
    kind = classify_file(rel)
    extractors: dict[str, Callable[[], dict[str, Any]]] = {
        "xml": lambda: extract_xml(raw),
        "lua": lambda: extract_lua(raw),
        "opcodes_csv": lambda: extract_opcodes_csv(raw),
        "tsv": lambda: extract_tsv(rel, raw),
        "sql": lambda: extract_sql(raw),
        "properties": lambda: extract_properties(raw),
        "sdb": lambda: extract_sdb(path, raw),
    }
    data = extractors[kind]() if kind in extractors else {"length": len(raw)}
    return {
        "kind": kind,
        "size": len(raw),
        "sha256": sha256_hex(raw),
        "raw_z": _pack_raw(raw) if kind in ("binary", "sbox", "sdb") else None,
        "data": data,
    }


def _is_excluded_path(rel_path: Path) -> bool:
    return any(part in EXCLUDED_DIR_NAMES for part in rel_path.parts)


def discover_assets(root: Path, globs: tuple[str, ...] = DEFAULT_GLOBS) -> list[str]:
    found: set[str] = set()
    for pat in globs:
        for p in root.glob(pat):
            if not p.is_file():
                continue
            rel_path = p.relative_to(root)
            if not _is_excluded_path(rel_path):
                found.add(rel_path.as_posix())
    return sorted(found)


def build_baseline(
    root: Path,
    rel_paths: list[str] | None = None,
    globs: tuple[str, ...] = DEFAULT_GLOBS,
) -> dict[str, Any]:
    if rel_paths is not None:
        paths = sorted(rel_paths)
        return {
            "version": 1,
            "scope": "explicit",
            "files": {rel: extract_file(root, rel) for rel in paths},
        }
    paths = discover_assets(root, globs)
    return {
        "version": 1,
        "scope": "full",
        "scope_globs": list(globs),
        "files": {rel: extract_file(root, rel) for rel in paths},
    }


def _diff_single_file(root: Path, rel: str, old: dict[str, Any], new: dict[str, Any]) -> list[dict[str, Any]]:
    kind = new["kind"]
    differs: dict[str, Callable[[], list[dict[str, Any]]]] = {
        "sbox": lambda: audit_sbox_bytes(rel, (root / rel).read_bytes()),
        "xml": lambda: diff_xml(rel, old, new),
        "lua": lambda: diff_lua(rel, old, new),
        "opcodes_csv": lambda: diff_opcodes_csv(rel, old, new),
        "tsv": lambda: diff_tsv(rel, old, new),
        "sql": lambda: diff_sql(rel, old, new),
        "properties": lambda: diff_properties(rel, old, new),
        "sdb": lambda: diff_sdb(rel, old, new),
    }
    alerts = differs[kind]() if kind in differs else []
    if alerts or old["sha256"] == new["sha256"]:
        return alerts
    old_raw = _unpack_raw(old.get("raw_z"))
    if old_raw is not None:
        off, ov, nv = find_first_byte_diff(old_raw, (root / rel).read_bytes())
        return [make_alert(f"{rel}:offset=0x{off:04x}", ov, nv, "CRITICAL", kind, rel, "二进制字节发生篡改")]
    return [make_alert(f"{rel}:sha256", old["sha256"][:16], new["sha256"][:16], "CRITICAL", kind, rel, "文件校验和发生变更")]


def _diff_added_files(baseline: dict[str, Any], target_root: Path) -> list[dict[str, Any]]:
    if baseline.get("scope") != "full" and "scope_globs" not in baseline:
        return []
    globs = tuple(baseline.get("scope_globs") or DEFAULT_GLOBS)
    current_files = discover_assets(target_root, globs)
    added = sorted(set(current_files) - set(baseline["files"]))
    alerts: list[dict[str, Any]] = []
    for rel in added:
        raw = (target_root / rel).read_bytes()
        kind = classify_file(rel)
        sev = "CRITICAL" if kind in ADDED_CRITICAL_KINDS else "HIGH"
        cat = "csv" if kind == "opcodes_csv" else kind
        alerts.append(make_alert(f"{rel}:added", "", sha256_hex(raw)[:16], sev, cat, rel, "工作区新增未登记静态资产文件"))
    return alerts


def diff_workspace(baseline: dict[str, Any], target_root: Path) -> list[dict[str, Any]]:
    alerts, present = [], []
    for rel, old_entry in sorted(baseline["files"].items()):
        if not (target_root / rel).is_file():
            alerts.append(make_alert(f"{rel}:missing", old_entry["sha256"][:16], "", "CRITICAL", old_entry["kind"], rel, "受保护资产文件缺失"))
            continue
        present.append(rel)
        alerts.extend(_diff_single_file(target_root, rel, old_entry, extract_file(target_root, rel)))
    alerts.extend(_diff_added_files(baseline, target_root))
    alerts.extend(audit_sbox_pair(target_root, present))
    return alerts


def diff_report(baseline: dict[str, Any], target_root: Path) -> dict[str, Any]:
    alerts = diff_workspace(baseline, target_root)
    counts = {sev: sum(1 for a in alerts if a["severity"] == sev) for sev in SEVERITIES}
    return {"alert_count": len(alerts), "severity_counts": counts, "alerts": alerts}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L111 领域语义指纹与分级漂移告警工具")
    sub = parser.add_subparsers(dest="cmd", required=True)
    p_snap = sub.add_parser("snapshot", help="生成基线语义指纹 JSON")
    p_snap.add_argument("--root", type=Path, default=Path("."))
    p_snap.add_argument("--out", type=Path, required=True)
    p_diff = sub.add_parser("diff", help="比对工作区与基线并输出告警 JSON")
    p_diff.add_argument("--baseline", type=Path, required=True)
    p_diff.add_argument("--root", type=Path, default=Path("."))
    p_audit = sub.add_parser("audit", help="对工作区执行固有不变量自检")
    p_audit.add_argument("--root", type=Path, default=Path("."))
    args = parser.parse_args(argv)
    if args.cmd == "snapshot":
        args.out.write_text(json.dumps(build_baseline(args.root), ensure_ascii=False, indent=2), encoding="utf-8")
        return 0
    base = json.loads(args.baseline.read_text(encoding="utf-8")) if args.cmd == "diff" else build_baseline(args.root)
    report = diff_report(base, args.root)
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 1 if report["severity_counts"]["CRITICAL"] > 0 else 0


if __name__ == "__main__":
    raise SystemExit(main())
