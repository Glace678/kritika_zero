# 【模块职责】对 opcodes.csv、p12_wire_schemas.tsv 与 Java 常量执行三向 hash16 公式审计与 CI 门禁。
# 【上游入口与下游输出】读取服务端资源表与 Java 路由源码，输出 l103_c2s_wire_diff_report.json 与 Markdown 报告。
# 【线程模型与不变量】纯只读单线程扫描，仅用标准库；Both 精确白名单零误报，任何 P0 漂移返回非零退出码。
# 【安全修改指南（供人类与轻量 AI 阅读）】改动公式或分类规则后运行 python3 -m unittest tools/protocol_auditor/test_l103_c2s_wire_diff.py。

from __future__ import annotations

import argparse
import hashlib
import json
import re
import struct
import sys
import time
from pathlib import Path
from typing import Any

HASH_MULT = 31
HASH_MOD = 64000000
FRAME_HEADER_LEN = 6
NETSTREAM_HASH = 0x55E0
EXIT_OK = 0
EXIT_P0_DRIFT = 2

CONST_DEF_RE = re.compile(
    r"\b(?:static\s+final|final\s+static)\s+int\s+(?P<name>[A-Z0-9_]+)\s*=\s*(?P<val>0[xX][0-9a-fA-F]+|\d+)\b"
)


def hash16_str(text: str) -> int:
    """Native JFZR hash16 over an ASCII string (e.g. lowercase MD5 hex)."""
    h = 0
    for ch in text:
        h = (ord(ch) % HASH_MULT + h * HASH_MULT) % HASH_MOD
    return h & 0xFFFF


def opcode_hash16(fullname: str) -> int:
    """Compute native client opcode = hash16(md5_lower_hex(fullname))."""
    md5_hex = hashlib.md5(fullname.encode("utf-8")).hexdigest().lower()
    return hash16_str(md5_hex)


def format_hex16(value: int) -> str:
    return f"0x{value & 0xFFFF:04X}"


def build_minimal_replay_frame(true_opcode: int, body: bytes = b"") -> dict[str, Any]:
    """Build minimal replay bytes: LE u16 opcode, packet tail, and 6-byte FrameCodec frame."""
    op_le = struct.pack("<H", true_opcode & 0xFFFF)
    tail = op_le + body
    total_len = FRAME_HEADER_LEN + len(body)
    frame = struct.pack("<HHH", total_len, NETSTREAM_HASH, true_opcode & 0xFFFF) + body
    return {
        "true_opcode_hex": format_hex16(true_opcode),
        "opcode_le_hex": op_le.hex(),
        "body_length": len(body),
        "frame_length": total_len,
        "stream_hash_hex": format_hex16(NETSTREAM_HASH),
        "packet_tail_hex": tail.hex(),
        "frame_bytes_hex": frame.hex(),
        "frame_bytes_spaced": " ".join(f"{b:02X}" for b in frame),
    }


def load_opcodes_csv(path: Path) -> list[dict[str, Any]]:
    """Parse server-source/src/main/resources/opcodes.csv."""
    rows: list[dict[str, Any]] = []
    with path.open("r", encoding="utf-8") as fh:
        for lineno, raw in enumerate(fh, 1):
            stripped = raw.strip()
            if not stripped or stripped.startswith("#"):
                continue
            parts = stripped.split(",")
            if len(parts) < 4:
                raise ValueError(f"Malformed opcodes.csv row at line {lineno}: {stripped}")
            rows.append({
                "line": lineno,
                "opcode": int(parts[0].strip(), 16),
                "fullname": parts[1].strip(),
                "direction": parts[2].strip(),
                "status": parts[3].strip(),
                "note": ",".join(parts[4:]).strip(),
            })
    return rows


def audit_opcodes_csv(rows: list[dict[str, Any]]) -> dict[str, Any]:
    """Verify every opcodes.csv entry against hash16(md5_lower_hex(fullname))."""
    mismatches: list[dict[str, Any]] = []
    c2s_count = 0
    s2c_count = 0
    for row in rows:
        if row["direction"] == "C2S":
            c2s_count += 1
        elif row["direction"] == "S2C":
            s2c_count += 1
        expected = opcode_hash16(row["fullname"])
        if row["opcode"] != expected:
            mismatches.append({
                "severity": "P0_OPCODES_CSV_DRIFT",
                "line": row["line"],
                "fullname": row["fullname"],
                "direction": row["direction"],
                "csv_opcode": row["opcode"],
                "csv_opcode_hex": format_hex16(row["opcode"]),
                "formula_opcode": expected,
                "formula_opcode_hex": format_hex16(expected),
            })
    return {
        "total_rows": len(rows),
        "c2s_count": c2s_count,
        "s2c_count": s2c_count,
        "mismatch_count": len(mismatches),
        "mismatches": mismatches,
    }


def load_wire_schemas_tsv(path: Path) -> list[dict[str, Any]]:
    """Parse server-source/src/main/resources/p12_wire_schemas.tsv."""
    rows: list[dict[str, Any]] = []
    with path.open("r", encoding="utf-8") as fh:
        for lineno, raw in enumerate(fh, 1):
            stripped = raw.strip()
            if not stripped or stripped.startswith("#"):
                continue
            parts = raw.rstrip("\r\n").split("\t")
            if len(parts) < 7:
                raise ValueError(f"Malformed p12_wire_schemas.tsv row at line {lineno}")
            rows.append({
                "line": lineno,
                "c2s_op": int(parts[0].strip()),
                "s2c_op": int(parts[1].strip()),
                "wave": parts[2].strip(),
                "system": parts[3].strip(),
                "c2s_msg": parts[4].strip(),
                "s2c_msg": parts[5].strip(),
                "route_mode": parts[6].strip(),
            })
    return rows


def candidate_fullnames(system: str, c2s_msg: str) -> tuple[str, str]:
    """Return (ToServer fullname, Both fullname) for a TSV route."""
    if system == "(Root)":
        return f"Apple::Protocol::ToServer::{c2s_msg}", f"Apple::Protocol::Both::{c2s_msg}"
    return (
        f"Apple::Protocol::ToServer::{system}::{c2s_msg}",
        f"Apple::Protocol::Both::{system}::{c2s_msg}",
    )


def _record_literal_hits(
    rel_path: str,
    lineno: int,
    line: str,
    op_pattern: re.Pattern[str],
    target_ops: set[int],
    bindings: dict[int, list[dict[str, Any]]],
) -> None:
    stripped = line.strip()
    kind = "comment_ref" if stripped.startswith(("//", "/*", "*")) else "literal_ref"
    seen: set[int] = set()
    for match in op_pattern.finditer(line):
        raw_val = match.group("val") or match.group("dec")
        val = int(raw_val, 0)
        if val in target_ops and val not in seen:
            seen.add(val)
            bindings[val].append({
                "file": rel_path, "line": lineno, "kind": kind,
                "symbol": None, "snippet": stripped[:140],
            })


def _record_symbol_routes(
    rel_path: str,
    lines: list[str],
    file_consts: list[tuple[int, str]],
    bindings: dict[int, list[dict[str, Any]]],
) -> None:
    for op_val, const_name in file_consts:
        route_re = re.compile(rf"\b(?:case|==)\s+{re.escape(const_name)}\b")
        for lineno, line in enumerate(lines, 1):
            if route_re.search(line):
                bindings[op_val].append({
                    "file": rel_path, "line": lineno, "kind": "route_ref",
                    "symbol": const_name, "snippet": line.strip()[:140],
                })


def _index_java_file(
    rel_path: str,
    text: str,
    op_pattern: re.Pattern[str],
    target_ops: set[int],
    bindings: dict[int, list[dict[str, Any]]],
) -> None:
    """Extract constant definitions, route references, and comments for target opcodes."""
    lines = text.splitlines()
    file_consts: list[tuple[int, str]] = []
    for lineno, line in enumerate(lines, 1):
        const_match = CONST_DEF_RE.search(line)
        if const_match:
            val = int(const_match.group("val"), 0)
            if val in target_ops:
                const_name = const_match.group("name")
                file_consts.append((val, const_name))
                bindings[val].append({
                    "file": rel_path, "line": lineno, "kind": "constant_def",
                    "symbol": const_name, "snippet": line.strip()[:140],
                })
                continue
        if op_pattern.search(line):
            _record_literal_hits(rel_path, lineno, line, op_pattern, target_ops, bindings)
    _record_symbol_routes(rel_path, lines, file_consts, bindings)


def scan_java_bindings(java_root: Path, drifted_opcodes: set[int]) -> dict[int, list[dict[str, Any]]]:
    """Reverse-lookup drifted opcodes across server-source/src/main/java/org/jfzr/."""
    bindings: dict[int, list[dict[str, Any]]] = {op: [] for op in drifted_opcodes}
    if not drifted_opcodes or not java_root.exists():
        return bindings
    hex_alts = "|".join(f"0[xX]0*{op:X}" for op in sorted(drifted_opcodes))
    dec_alts = "|".join(str(op) for op in sorted(drifted_opcodes))
    hex_fast = re.compile(rf"\b(?:{hex_alts})\b", re.IGNORECASE)
    dec_fast = re.compile(rf"\bcase\s+(?:{dec_alts})\b")
    op_pattern = re.compile(
        rf"\b(?P<val>{hex_alts})\b|\bcase\s+(?P<dec>{dec_alts})\b",
        re.IGNORECASE,
    )
    for java_file in sorted(java_root.rglob("*.java")):
        text = java_file.read_text(encoding="utf-8", errors="replace")
        if not hex_fast.search(text) and ("case " not in text or not dec_fast.search(text)):
            continue
        rel_path = java_file.relative_to(java_root).as_posix()
        _index_java_file(rel_path, text, op_pattern, drifted_opcodes, bindings)
    return bindings


def _find_collisions(
    true_op: int,
    ts_name: str,
    lineno: int,
    csv_by_code: dict[int, list[dict[str, Any]]],
    tsv_true_by_code: dict[int, list[dict[str, Any]]],
) -> list[dict[str, Any]]:
    collisions: list[dict[str, Any]] = []
    for entry in csv_by_code.get(true_op, []):
        if entry["fullname"] != ts_name:
            collisions.append({
                "source": "opcodes.csv", "line": entry["line"],
                "fullname": entry["fullname"], "direction": entry["direction"],
            })
    for other in tsv_true_by_code.get(true_op, []):
        if other["line"] != lineno:
            collisions.append({
                "source": "p12_wire_schemas.tsv", "line": other["line"],
                "fullname": other["toserver_fullname"], "direction": "C2S",
            })
    return collisions


def _classify_tsv_routes(
    tsv_rows: list[dict[str, Any]],
) -> tuple[int, list[dict[str, Any]], list[dict[str, Any]], dict[int, list[dict[str, Any]]]]:
    """Classify TSV routes into exact ToServer, whitelisted Both, and raw drifts."""
    tsv_true_by_code: dict[int, list[dict[str, Any]]] = {}
    exact_toserver = 0
    whitelisted_both: list[dict[str, Any]] = []
    raw_drifts: list[dict[str, Any]] = []
    for row in tsv_rows:
        ts_name, both_name = candidate_fullnames(row["system"], row["c2s_msg"])
        ts_hash = opcode_hash16(ts_name)
        both_hash = opcode_hash16(both_name)
        item = {**row, "toserver_fullname": ts_name, "both_fullname": both_name, "toserver_hash": ts_hash}
        tsv_true_by_code.setdefault(ts_hash, []).append(item)
        if row["c2s_op"] == ts_hash:
            exact_toserver += 1
        elif row["c2s_op"] == both_hash:
            whitelisted_both.append({
                "line": row["line"], "system": row["system"], "c2s_msg": row["c2s_msg"],
                "fullname": both_name, "opcode": row["c2s_op"], "opcode_hex": format_hex16(row["c2s_op"]),
            })
        else:
            raw_drifts.append(item)
    return exact_toserver, whitelisted_both, raw_drifts, tsv_true_by_code


def _build_drift_records(
    raw_drifts: list[dict[str, Any]],
    csv_by_code: dict[int, list[dict[str, Any]]],
    csv_by_name: dict[str, dict[str, Any]],
    tsv_true_by_code: dict[int, list[dict[str, Any]]],
    java_bindings: dict[int, list[dict[str, Any]]],
) -> list[dict[str, Any]]:
    records: list[dict[str, Any]] = []
    for item in raw_drifts:
        ts_name = item["toserver_fullname"]
        true_op = item["toserver_hash"]
        tsv_op = item["c2s_op"]
        collisions = _find_collisions(true_op, ts_name, item["line"], csv_by_code, tsv_true_by_code)
        category = "COLLISION_AVOIDANCE_RENUMBER" if collisions else "NON_COLLISION_DRIFT"
        csv_entry = csv_by_name.get(ts_name)
        records.append({
            "severity": "P0_OPCODE_DRIFT",
            "drift_category": category,
            "line": item["line"],
            "wave": item["wave"],
            "system": item["system"],
            "c2s_msg": item["c2s_msg"],
            "fullname": ts_name,
            "tsv_opcode": tsv_op,
            "tsv_opcode_hex": format_hex16(tsv_op),
            "formula_opcode": true_op,
            "formula_opcode_hex": format_hex16(true_op),
            "opcodes_csv_opcode_hex": format_hex16(csv_entry["opcode"]) if csv_entry else None,
            "collisions_at_formula_opcode": collisions,
            "java_bindings": java_bindings.get(tsv_op, []),
            "minimal_replay_frame": build_minimal_replay_frame(true_op),
        })
    return records


def audit_wire_schemas(
    tsv_rows: list[dict[str, Any]],
    csv_rows: list[dict[str, Any]],
    java_root: Path,
) -> dict[str, Any]:
    """Three-way audit of p12_wire_schemas.tsv against hash16 formula and opcodes.csv."""
    csv_by_code: dict[int, list[dict[str, Any]]] = {}
    csv_by_name: dict[str, dict[str, Any]] = {}
    for row in csv_rows:
        csv_by_code.setdefault(row["opcode"], []).append(row)
        csv_by_name[row["fullname"]] = row

    exact_toserver, whitelisted_both, raw_drifts, tsv_true_by_code = _classify_tsv_routes(tsv_rows)
    java_bindings = scan_java_bindings(java_root, {d["c2s_op"] for d in raw_drifts})
    drifts = _build_drift_records(raw_drifts, csv_by_code, csv_by_name, tsv_true_by_code, java_bindings)
    collision_count = sum(1 for d in drifts if d["drift_category"] == "COLLISION_AVOIDANCE_RENUMBER")
    return {
        "total_routes": len(tsv_rows),
        "exact_toserver_count": exact_toserver,
        "whitelisted_both_count": len(whitelisted_both),
        "whitelisted_both": whitelisted_both,
        "drift_count": len(drifts),
        "collision_avoidance_count": collision_count,
        "non_collision_drift_count": len(drifts) - collision_count,
        "drifts": drifts,
    }


def render_markdown_report(report: dict[str, Any]) -> str:
    """Render tiered Markdown audit report with replay frames and Java binding sites."""
    csv_s = report["opcodes_csv"]
    tsv_s = report["p12_wire_schemas"]
    status = "FAIL (P0 DRIFT DETECTED)" if report["gate_failed"] else "PASS (ZERO DRIFT)"
    lines = [
        "# L103 C2S Wire Diff & Hash16 Audit Report",
        "",
        f"- **Gate Status**: `{status}`",
        f"- **Elapsed**: `{report['elapsed_seconds']:.3f}s`",
        f"- **opcodes.csv**: `{csv_s['total_rows']}` rows (`{csv_s['c2s_count']}` C2S / `{csv_s['s2c_count']}` S2C), `{csv_s['mismatch_count']}` formula drifts",
        f"- **p12_wire_schemas.tsv**: `{tsv_s['total_routes']}` routes (`{tsv_s['exact_toserver_count']}` ToServer exact, `{tsv_s['whitelisted_both_count']}` Both whitelisted, `{tsv_s['drift_count']}` P0 drifts)",
        f"- **P0 Drift Breakdown**: `{tsv_s['collision_avoidance_count']}` collision-avoidance renumber, `{tsv_s['non_collision_drift_count']}` non-collision drift",
        "",
    ]
    if csv_s["mismatches"]:
        lines.extend(["## P0 Formula Drifts (`opcodes.csv`)", ""])
        for m in csv_s["mismatches"]:
            lines.append(
                f"- L{m['line']} `{m['fullname']}` ({m['direction']}): "
                f"csv=`{m['csv_opcode_hex']}` vs formula=`{m['formula_opcode_hex']}`"
            )
        lines.append("")
    lines.extend([
        "## P0 Opcode Drifts (`p12_wire_schemas.tsv`)",
        "",
        "| Line | Route | Category | Formula True | TSV Drifted | Java Bindings | Minimal Replay Frame (LE) |",
        "|---:|---|---|---|---|---|---|",
    ])
    for d in tsv_s["drifts"]:
        java_refs = ", ".join(f"`{b['file']}:{b['line']}`" for b in d["java_bindings"][:3]) or "_dynamic TSV_"
        frame_hex = d["minimal_replay_frame"]["frame_bytes_spaced"]
        lines.append(
            f"| L{d['line']} | `{d['system']}::{d['c2s_msg']}` | `{d['drift_category']}` "
            f"| `{d['formula_opcode_hex']}` ({d['formula_opcode']}) "
            f"| `{d['tsv_opcode_hex']}` ({d['tsv_opcode']}) | {java_refs} | `{frame_hex}` |"
        )
    lines.extend(["", "## Whitelisted `Apple::Protocol::Both::*` Routes", ""])
    for b in tsv_s["whitelisted_both"]:
        lines.append(f"- L{b['line']} `{b['fullname']}` = `{b['opcode_hex']}` ({b['opcode']})")
    lines.append("")
    return "\n".join(lines)


def run_audit(opcodes_csv: Path, wire_schemas_tsv: Path, java_root: Path) -> dict[str, Any]:
    """Execute full three-way hash16 audit and return structured JSON-ready report."""
    started = time.perf_counter()
    csv_rows = load_opcodes_csv(opcodes_csv)
    csv_audit = audit_opcodes_csv(csv_rows)
    tsv_rows = load_wire_schemas_tsv(wire_schemas_tsv)
    tsv_audit = audit_wire_schemas(tsv_rows, csv_rows, java_root)
    elapsed = time.perf_counter() - started
    gate_failed = (csv_audit["mismatch_count"] > 0) or (tsv_audit["drift_count"] > 0)
    return {
        "schema_version": "l103.c2s_wire_diff.v1",
        "gate_failed": gate_failed,
        "elapsed_seconds": round(elapsed, 4),
        "opcodes_csv": csv_audit,
        "p12_wire_schemas": tsv_audit,
    }


def default_repo_root() -> Path:
    return Path(__file__).resolve().parents[2]


def main(argv: list[str] | None = None) -> int:
    repo = default_repo_root()
    parser = argparse.ArgumentParser(description="L103 C2S three-way hash16 wire diff & CI gate.")
    parser.add_argument("--opcodes-csv", type=Path, default=repo / "server-source/src/main/resources/opcodes.csv")
    parser.add_argument("--wire-schemas-tsv", type=Path, default=repo / "server-source/src/main/resources/p12_wire_schemas.tsv")
    parser.add_argument("--java-root", type=Path, default=repo / "server-source/src/main/java/org/jfzr")
    parser.add_argument("--out-dir", type=Path, default=Path.cwd())
    parser.add_argument("--no-fail", action="store_true", help="Return 0 even when P0 drifts are detected.")
    args = parser.parse_args(argv)
    report = run_audit(args.opcodes_csv, args.wire_schemas_tsv, args.java_root)
    args.out_dir.mkdir(parents=True, exist_ok=True)
    json_path = args.out_dir / "l103_c2s_wire_diff_report.json"
    md_path = args.out_dir / "l103_c2s_wire_diff_report.md"
    json_path.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    md_path.write_text(render_markdown_report(report), encoding="utf-8")
    tsv_s, csv_s = report["p12_wire_schemas"], report["opcodes_csv"]
    print(
        f"[L103] opcodes.csv={csv_s['total_rows']} (drifts={csv_s['mismatch_count']}) | "
        f"p12_wire_schemas={tsv_s['total_routes']} (Both={tsv_s['whitelisted_both_count']}, "
        f"P0_drifts={tsv_s['drift_count']} [collision={tsv_s['collision_avoidance_count']}, "
        f"non_collision={tsv_s['non_collision_drift_count']}]) | "
        f"elapsed={report['elapsed_seconds']:.3f}s | json={json_path} | md={md_path}"
    )
    return EXIT_P0_DRIFT if (report["gate_failed"] and not args.no_fail) else EXIT_OK


if __name__ == "__main__":
    sys.exit(main())
