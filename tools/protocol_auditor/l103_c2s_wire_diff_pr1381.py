#!/usr/bin/env python3
"""L103 C2S wire-protocol diff auditor for Kritika Zero.

【模块职责】静态+合成核验 opcodes.csv、P12/Native 线协议 schema 与全仓 Java 解码器/路由器，检出 12 类 C2S 线协议缺陷。
【上游入口与下游输出】CLI 或单元测试传入仓库根目录，输出机器可读 JSON 报告与基于 l103_report_template_pr1381.md 渲染的分级 Markdown 报告。
【线程模型与不变量】纯 Python 3 标准库只读扫描，不修改被扫描仓库；单次全仓扫描耗时 <= 10 秒。
【修改后的验证入口】python3 -m unittest tools/protocol_auditor/test_l103_c2s_wire_diff_pr1381.py
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from dataclasses import asdict, dataclass
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import struct
import sys
import time
import xml.etree.ElementTree as ET


SEVERITY_ORDER = {"P0": 0, "P1": 1, "P2": 2}

DEFECT_CLASSES = (
    "FORMULA_DRIFT",
    "P12_C2S_OPCODE_DRIFT",
    "GHOST_C2S_OPCODE",
    "UNISOLATED_C2S_COLLISION",
    "BIG_ENDIAN_BYTEBUFFER_READ",
    "SIGNED_EXTENSION_LOSS",
    "ARRAY_COUNT_WIDTH_CONFLICT",
    "WIDE_STRING_MISSING_NUL_CHECK",
    "WIDE_STRING_TRUNCATION_SILENT_SWALLOW",
    "UNBOUNDED_READ_INT_AT",
    "UNBOUNDED_U32_OOM_PREALLOC",
    "UNREAD_TAIL_BYTES",
)


@dataclass(frozen=True)
class Finding:
    id: str
    severity: str
    category: str
    defect_class: str
    file: str
    line: int
    opcode: str
    title: str
    detail: str
    minimal_repro_hex: str


def hash16(text: str) -> int:
    """Compute IG5 kernel hash16(s) matching FUN_00413BE0/FUN_004138E0."""
    h = 0
    for ch in text:
        h = (ord(ch) % 31 + h * 31) % 64000000
    return h & 0xFFFF


def compute_opcode(fullname: str) -> int:
    """Compute opcode = hash16(md5_lower_hex(fullname))."""
    digest = hashlib.md5(fullname.encode("utf-8")).hexdigest().lower()
    return hash16(digest)


def fmt_opcode(op: int | None) -> str:
    if op is None:
        return "N/A"
    return f"0x{op & 0xFFFF:04X}"


JAVA_COMMENT_OR_STR_RE = re.compile(
    r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/'
)


def _replace_comment(match: re.Match[str]) -> str:
    token = match.group(0)
    if token[0] in ('"', "'"):
        return token
    if "\n" not in token:
        return " " * len(token)
    return "".join("\n" if ch == "\n" else " " for ch in token)


def strip_java_comments(source: str) -> str:
    """Replace Java line/block comments with spaces while preserving line numbers."""
    return JAVA_COMMENT_OR_STR_RE.sub(_replace_comment, source)


METHOD_SIG_RE = re.compile(
    r"(?:^|\n)[ \t]*"
    r"(?:(?:public|protected|private|static|final|synchronized|native|default|abstract)\s+)*"
    r"(?:<[^>]+>\s+)?"
    r"([A-Za-z0-9_$.<>?,\[\]]+(?:\s+[A-Za-z0-9_$.<>?,\[\]]+)?)\s+"
    r"([A-Za-z_][A-Za-z0-9_]*)\s*"
    r"\(([^()\n]*)\)\s*"
    r"(?:throws\s+[A-Za-z0-9_.,\s]+)?\{",
    re.MULTILINE,
)

NON_METHOD_KEYWORDS = frozenset(
    {"if", "for", "while", "switch", "catch", "try", "synchronized", "else", "do", "new", "return", "class", "interface", "record", "enum"}
)


def extract_java_methods(clean_source: str) -> list[dict]:
    """Extract Java method signatures, bodies, and 1-based line numbers."""
    methods: list[dict] = []
    n = len(clean_source)
    # Build line-start index once for fast line lookups if needed
    for match in METHOD_SIG_RE.finditer(clean_source):
        name = match.group(2)
        if name in NON_METHOD_KEYWORDS:
            continue
        ret_type = match.group(1).strip()
        if any(tok in NON_METHOD_KEYWORDS for tok in ret_type.split()):
            continue
        brace_start = match.end() - 1
        depth = 1
        i = brace_start + 1
        while i < n and depth > 0:
            ch = clean_source[i]
            if ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
            elif ch == '"' or ch == "'":
                quote = ch
                i += 1
                while i < n:
                    c2 = clean_source[i]
                    if c2 == "\\":
                        i += 2
                        continue
                    if c2 == quote:
                        break
                    i += 1
            i += 1
        if depth == 0:
            start_line = clean_source.count("\n", 0, match.start()) + 1
            if clean_source[match.start()] == "\n":
                start_line += 1
            body = clean_source[brace_start + 1 : i - 1]
            methods.append(
                {
                    "name": name,
                    "return_type": ret_type,
                    "params": match.group(3).strip(),
                    "start_line": start_line,
                    "body": body,
                    "body_start_offset": brace_start + 1,
                }
            )
    return methods


def line_at(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


def _find_resource(repo: Path, filename: str) -> Path | None:
    candidates = [
        repo / "server-source" / "src" / "main" / "resources" / filename,
        repo / "src" / "main" / "resources" / filename,
        repo / "resources" / filename,
        repo / filename,
    ]
    for path in candidates:
        if path.is_file():
            return path
    return None


def _relpath(path: Path, repo: Path) -> str:
    try:
        return path.relative_to(repo).as_posix()
    except ValueError:
        return path.as_posix()


class L103C2SWireAuditor:
    """Audits schema files and Java protocol decoders for 12 C2S wire defect classes."""

    def __init__(self, repo_root: Path) -> None:
        self.repo_root = repo_root.resolve()
        self.findings: list[Finding] = []
        self._counter = 0
        self.metrics: dict[str, int] = {
            "opcodes_total": 0,
            "opcodes_c2s_total": 0,
            "opcodes_c2s_distinct": 0,
            "collision_groups_total": 0,
            "collision_groups_c2s": 0,
            "p12_routes_total": 0,
            "native_scalar_opcodes": 0,
            "native_structured_protocols": 0,
            "java_files_scanned": 0,
        }
        self.csv_by_op: dict[int, list[tuple[str, str, int]]] = defaultdict(list)
        self.csv_c2s_ops: set[int] = set()
        self.csv_all_ops: set[int] = set()
        self.csv_path_rel: str = "server-source/src/main/resources/opcodes.csv"
        self.opcode_registry_isolated: bool = False
        self.opcode_registry_path: str = "server-source/src/main/java/org/jfzr/protocol/OpcodeRegistry.java"
        self.opcode_registry_line: int = 1
        self._seen_ghosts: set[tuple[int, str]] = set()
        self._seen_findings: set[tuple[str, str, int, str]] = set()

    def _add(
        self,
        severity: str,
        category: str,
        defect_class: str,
        file: str,
        line: int,
        opcode: int | None,
        title: str,
        detail: str,
        minimal_repro_hex: str,
    ) -> None:
        op_str = fmt_opcode(opcode)
        dedup_key = (defect_class, file, line, op_str)
        if dedup_key in self._seen_findings:
            return
        self._seen_findings.add(dedup_key)
        self._counter += 1
        self.findings.append(
            Finding(
                id=f"L103-{self._counter:04d}",
                severity=severity,
                category=category,
                defect_class=defect_class,
                file=file,
                line=line,
                opcode=op_str,
                title=title,
                detail=detail,
                minimal_repro_hex=minimal_repro_hex,
            )
        )

    def run(self) -> dict:
        t0 = time.perf_counter()
        self._audit_opcodes_csv()
        self._audit_p12_wire_schemas()
        self._audit_native_scalar_schema()
        self._audit_native_structured_schema()
        self._audit_java_sources()
        self._emit_collision_findings()
        elapsed = round(time.perf_counter() - t0, 4)

        self.findings.sort(key=lambda f: (SEVERITY_ORDER.get(f.severity, 9), f.defect_class, f.file, f.line))
        by_sev = Counter(f.severity for f in self.findings)
        by_cls = Counter(f.defect_class for f in self.findings)
        by_cat = Counter(f.category for f in self.findings)

        return {
            "tool": "l103_c2s_wire_diff_pr1381",
            "repo": str(self.repo_root),
            "generated_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "elapsed_seconds": elapsed,
            "summary": {
                "total_findings": len(self.findings),
                "by_severity": {
                    "P0": by_sev.get("P0", 0),
                    "P1": by_sev.get("P1", 0),
                    "P2": by_sev.get("P2", 0),
                },
                "by_defect_class": {cls: by_cls.get(cls, 0) for cls in DEFECT_CLASSES},
                "by_category": dict(sorted(by_cat.items())),
            },
            "metrics": dict(self.metrics),
            "findings": [asdict(f) for f in self.findings],
        }

    # ------------------------------------------------------------------
    # 1. Schema parsers & formula drift checks
    # ------------------------------------------------------------------

    def _audit_opcodes_csv(self) -> None:
        path = _find_resource(self.repo_root, "opcodes.csv")
        if not path:
            return
        self.csv_path_rel = _relpath(path, self.repo_root)
        with path.open("r", encoding="utf-8", errors="replace") as fh:
            for lineno, raw in enumerate(fh, 1):
                line = raw.strip()
                if not line or line.startswith("#"):
                    continue
                parts = [p.strip() for p in line.split(",", 4)]
                if len(parts) < 2 or not parts[1]:
                    continue
                op_text, fullname = parts[0], parts[1]
                direction = parts[2].upper() if len(parts) > 2 else ""
                if not op_text or op_text.upper() == "TBD":
                    continue
                try:
                    op = int(op_text, 0)
                except ValueError:
                    continue
                self.metrics["opcodes_total"] += 1
                self.csv_all_ops.add(op)
                self.csv_by_op[op].append((fullname, direction, lineno))
                if direction in ("C2S", "BOTH"):
                    self.metrics["opcodes_c2s_total"] += 1
                    self.csv_c2s_ops.add(op)
                expected = compute_opcode(fullname)
                if op != expected:
                    self._add(
                        severity="P0",
                        category="ROUTE_AND_OPCODE",
                        defect_class="FORMULA_DRIFT",
                        file=self.csv_path_rel,
                        line=lineno,
                        opcode=op,
                        title=f"opcodes.csv formula drift for {fullname}",
                        detail=(
                            f"Declared {fmt_opcode(op)} ({op}) != hash16(md5({fullname})) "
                            f"{fmt_opcode(expected)} ({expected})."
                        ),
                        minimal_repro_hex=struct.pack("<HH", op & 0xFFFF, expected & 0xFFFF).hex(),
                    )
        self.metrics["opcodes_c2s_distinct"] = len(self.csv_c2s_ops)

    def _audit_p12_wire_schemas(self) -> None:
        path = _find_resource(self.repo_root, "p12_wire_schemas.tsv")
        if not path:
            return
        rel = _relpath(path, self.repo_root)
        with path.open("r", encoding="utf-8", errors="replace") as fh:
            for lineno, raw in enumerate(fh, 1):
                line = raw.strip()
                if not line or line.startswith("#"):
                    continue
                cols = line.split("\t")
                if len(cols) < 10:
                    continue
                try:
                    c2s_op = int(cols[0], 0)
                except ValueError:
                    continue
                system = cols[3].strip()
                c2s_msg = cols[4].strip()
                self.metrics["p12_routes_total"] += 1

                if system != "(Root)":
                    candidates = [
                        f"Apple::Protocol::ToServer::{system}::{c2s_msg}",
                        f"Apple::Protocol::Both::{system}::{c2s_msg}",
                    ]
                    expected_ops = [compute_opcode(c) for c in candidates]
                    if c2s_op not in expected_ops:
                        primary_name = candidates[0]
                        primary_expected = expected_ops[0]
                        self._add(
                            severity="P0",
                            category="ROUTE_AND_OPCODE",
                            defect_class="P12_C2S_OPCODE_DRIFT",
                            file=rel,
                            line=lineno,
                            opcode=c2s_op,
                            title=f"P12 C2S opcode drift: {system}::{c2s_msg}",
                            detail=(
                                f"p12_wire_schemas.tsv maps {primary_name} to {fmt_opcode(c2s_op)} ({c2s_op}), "
                                f"expected {fmt_opcode(primary_expected)} ({primary_expected})."
                            ),
                            minimal_repro_hex=struct.pack("<HH", c2s_op & 0xFFFF, primary_expected & 0xFFFF).hex(),
                        )
                if self.csv_all_ops and c2s_op not in self.csv_c2s_ops:
                    key = (c2s_op, rel)
                    if key not in self._seen_ghosts:
                        self._seen_ghosts.add(key)
                        self._add(
                            severity="P1",
                            category="ROUTE_AND_OPCODE",
                            defect_class="GHOST_C2S_OPCODE",
                            file=rel,
                            line=lineno,
                            opcode=c2s_op,
                            title=f"Ghost P12 C2S opcode: {system}::{c2s_msg}",
                            detail=(
                                f"P12 route {fmt_opcode(c2s_op)} ({c2s_op}) is absent from "
                                f"opcodes.csv C2S catalog."
                            ),
                            minimal_repro_hex=struct.pack("<HH", c2s_op & 0xFFFF, 0).hex(),
                        )

    def _audit_native_scalar_schema(self) -> None:
        path = _find_resource(self.repo_root, "native_scalar_schema.tsv")
        if not path:
            return
        rel = _relpath(path, self.repo_root)
        seen_ops: set[int] = set()
        checked_pairs: set[tuple[int, str]] = set()
        with path.open("r", encoding="utf-8", errors="replace") as fh:
            for lineno, raw in enumerate(fh, 1):
                line = raw.strip()
                if not line or line.startswith("#"):
                    continue
                cols = line.split("\t")
                if len(cols) < 5:
                    continue
                try:
                    op = int(cols[0], 0)
                except ValueError:
                    continue
                cls_name = cols[1].strip()
                seen_ops.add(op)
                if "::ToServer::" in cls_name and (op, cls_name) not in checked_pairs:
                    checked_pairs.add((op, cls_name))
                    expected = compute_opcode(cls_name)
                    if op != expected:
                        self._add(
                            severity="P0",
                            category="ROUTE_AND_OPCODE",
                            defect_class="FORMULA_DRIFT",
                            file=rel,
                            line=lineno,
                            opcode=op,
                            title=f"native_scalar_schema formula drift for {cls_name}",
                            detail=(
                                f"Declared {fmt_opcode(op)} ({op}) != hash16(md5({cls_name})) "
                                f"{fmt_opcode(expected)} ({expected})."
                            ),
                            minimal_repro_hex=struct.pack("<HH", op & 0xFFFF, expected & 0xFFFF).hex(),
                        )
        self.metrics["native_scalar_opcodes"] = len(seen_ops)

    def _audit_native_structured_schema(self) -> None:
        path = _find_resource(self.repo_root, "native_structured_schema.xml")
        if not path:
            return
        rel = _relpath(path, self.repo_root)
        try:
            tree = ET.parse(path)
        except ET.ParseError:
            return
        root = tree.getroot()
        count = 0
        for idx, proto in enumerate(root.findall("protocol"), 1):
            count += 1
            op_attr = proto.attrib.get("opcode", "")
            cls_name = proto.attrib.get("nativeClass", "")
            if not op_attr or not cls_name or "::ToServer::" not in cls_name:
                continue
            try:
                op = int(op_attr, 0)
            except ValueError:
                continue
            expected = compute_opcode(cls_name)
            if op != expected:
                self._add(
                    severity="P0",
                    category="ROUTE_AND_OPCODE",
                    defect_class="FORMULA_DRIFT",
                    file=rel,
                    line=idx + 1,
                    opcode=op,
                    title=f"native_structured_schema formula drift for {cls_name}",
                    detail=(
                        f"Declared {fmt_opcode(op)} ({op}) != hash16(md5({cls_name})) "
                        f"{fmt_opcode(expected)} ({expected})."
                    ),
                    minimal_repro_hex=struct.pack("<HH", op & 0xFFFF, expected & 0xFFFF).hex(),
                )
        self.metrics["native_structured_protocols"] = count

    # ------------------------------------------------------------------
    # 2. Java source scanners
    # ------------------------------------------------------------------

    def _iter_java_files(self) -> list[Path]:
        candidates = [
            self.repo_root / "server-source" / "src" / "main" / "java",
            self.repo_root / "src" / "main" / "java",
        ]
        roots = [c for c in candidates if c.is_dir()]
        if not roots:
            roots = [self.repo_root]
        files: list[Path] = []
        for root in roots:
            for dirpath, dirnames, filenames in os.walk(root):
                dirnames[:] = [d for d in dirnames if d not in (".git", "target", "build", "node_modules")]
                for fn in filenames:
                    if fn.endswith(".java"):
                        files.append(Path(dirpath) / fn)
        files.sort()
        return files

    def _audit_java_sources(self) -> None:
        for java_path in self._iter_java_files():
            self.metrics["java_files_scanned"] += 1
            rel = _relpath(java_path, self.repo_root)
            name = java_path.name
            raw = java_path.read_text(encoding="utf-8", errors="replace")

            is_special = (
                name in ("OpcodeRegistry.java", "ClientUplinkTable.java", "OpcodeCatalog.java", "GameHandler.java")
                or name.endswith("Router.java")
            )
            has_bytebuf = "ByteBuffer." in raw
            has_reader = "PacketReader" in raw or ".u8(" in raw or ".u16(" in raw or ".u32(" in raw
            has_utf16 = "UTF_16LE" in raw
            has_indexed_bytes = "byte[]" in raw and "[" in raw

            if not (is_special or has_bytebuf or has_reader or has_utf16 or has_indexed_bytes):
                continue

            clean = strip_java_comments(raw)

            if name == "OpcodeRegistry.java":
                self._inspect_opcode_registry(rel, clean)
            if name == "ClientUplinkTable.java":
                self._audit_client_uplink_ghosts(rel, clean)
            elif name == "OpcodeCatalog.java" or name.endswith("Router.java") or name == "GameHandler.java":
                self._audit_router_ghosts(rel, clean)

            if not (has_bytebuf or has_reader or has_utf16 or has_indexed_bytes):
                continue

            methods = extract_java_methods(clean)
            if has_bytebuf:
                self._audit_big_endian_bytebuffer(rel, clean, methods)
            if has_reader:
                self._audit_signed_extension_loss(rel, clean, methods)
                self._audit_array_count_width_conflict(rel, clean, methods)
                self._audit_unbounded_oom_prealloc(rel, clean, methods)
                self._audit_unread_tail_bytes(rel, clean, methods)
            if has_utf16:
                self._audit_wide_string_contracts(rel, clean, methods)
            if has_indexed_bytes:
                self._audit_unbounded_read_int_at(rel, clean, methods)

    def _inspect_opcode_registry(self, rel: str, clean: str) -> None:
        self.opcode_registry_path = rel
        m_put = re.search(r"\bbyId\.put\s*\(", clean)
        if m_put:
            self.opcode_registry_line = line_at(clean, m_put.start())
        has_direction_isolation = bool(
            re.search(r"\b(c2sById|s2cById|byDirectionAndId|DirectionKey|ScopedOpcode)\b", clean)
            or re.search(r"Map<\s*(?:Direction|String)\s*,\s*Map<\s*Integer", clean)
        )
        self.opcode_registry_isolated = has_direction_isolation

    def _emit_collision_findings(self) -> None:
        collisions = {op: items for op, items in self.csv_by_op.items() if len(items) > 1}
        self.metrics["collision_groups_total"] = len(collisions)
        c2s_collisions = {
            op: items
            for op, items in collisions.items()
            if sum(1 for _, d, _ in items if d in ("C2S", "BOTH")) >= 2
        }
        self.metrics["collision_groups_c2s"] = len(c2s_collisions)

        for op, items in sorted(collisions.items()):
            c2s_count = sum(1 for _, d, _ in items if d in ("C2S", "BOTH"))
            is_c2s_vs_c2s = c2s_count >= 2
            if not is_c2s_vs_c2s and self.opcode_registry_isolated:
                continue
            names_desc = ", ".join(f"{n}[{d}]" for n, d, _ in items)
            if is_c2s_vs_c2s:
                title = f"Unisolated C2S-vs-C2S 16-bit opcode collision: {fmt_opcode(op)}"
                detail = (
                    f"Multiple C2S messages share 16-bit opcode {fmt_opcode(op)} ({op}): {names_desc}. "
                    f"OpcodeRegistry ({self.opcode_registry_path}) lacks direction/domain isolation."
                )
            else:
                title = f"Unisolated OpcodeRegistry 16-bit collision: {fmt_opcode(op)}"
                detail = (
                    f"Opcode {fmt_opcode(op)} ({op}) collides across directions/messages ({names_desc}) "
                    f"and OpcodeRegistry.byId overwrites earlier entries without direction isolation."
                )
            self._add(
                severity="P1",
                category="COLLISION_ISOLATION",
                defect_class="UNISOLATED_C2S_COLLISION",
                file=self.csv_path_rel,
                line=items[0][2],
                opcode=op,
                title=title,
                detail=detail,
                minimal_repro_hex=struct.pack("<HI", op & 0xFFFF, 0).hex(),
            )

    def _audit_client_uplink_ghosts(self, rel: str, clean: str) -> None:
        if not self.csv_all_ops:
            return
        for match in re.finditer(r'\bput\s*\(\s*(0x[0-9a-fA-F]+|\d+)\s*,\s*\d+\s*,\s*"([^"]*)"', clean):
            op = int(match.group(1), 0)
            label = match.group(2)
            if op not in self.csv_all_ops:
                key = (op, rel)
                if key in self._seen_ghosts:
                    continue
                self._seen_ghosts.add(key)
                self._add(
                    severity="P1",
                    category="ROUTE_AND_OPCODE",
                    defect_class="GHOST_C2S_OPCODE",
                    file=rel,
                    line=line_at(clean, match.start()),
                    opcode=op,
                    title=f"Ghost C2S opcode in ClientUplinkTable: {fmt_opcode(op)}",
                    detail=f"ClientUplinkTable registers {fmt_opcode(op)} ({op}, {label}) which is absent from opcodes.csv.",
                    minimal_repro_hex=struct.pack("<HH", op & 0xFFFF, 0).hex(),
                )

    def _audit_router_ghosts(self, rel: str, clean: str) -> None:
        if not self.csv_all_ops:
            return
        for match in re.finditer(
            r"\bstatic\s+final\s+int\s+(OP_[A-Z0-9_]+)\s*=\s*(0x[0-9a-fA-F]+|\d+)\s*;",
            clean,
        ):
            const_name = match.group(1)
            if "S2C" in const_name or "REPLY" in const_name:
                continue
            op = int(match.group(2), 0)
            if op <= 0 or op > 0xFFFF:
                continue
            if op not in self.csv_all_ops:
                key = (op, rel)
                if key in self._seen_ghosts:
                    continue
                self._seen_ghosts.add(key)
                self._add(
                    severity="P1",
                    category="ROUTE_AND_OPCODE",
                    defect_class="GHOST_C2S_OPCODE",
                    file=rel,
                    line=line_at(clean, match.start()),
                    opcode=op,
                    title=f"Ghost C2S opcode constant {const_name} ({fmt_opcode(op)})",
                    detail=f"{rel} defines {const_name}={fmt_opcode(op)} ({op}), absent from opcodes.csv.",
                    minimal_repro_hex=struct.pack("<HH", op & 0xFFFF, 0).hex(),
                )

    def _audit_big_endian_bytebuffer(self, rel: str, clean: str, methods: list[dict]) -> None:
        chained_re = re.compile(
            r"ByteBuffer\.(?:wrap|allocate)\s*\([^;{}]*?\)\s*"
            r"(?!\.order\s*\(\s*(?:java\.nio\.)?ByteOrder\.LITTLE_ENDIAN\s*\))"
            r"\.get(?:Short|Int|Long|Float|Double|Char)\s*\("
        )
        var_decl_re = re.compile(
            r"(?:(?:java\.nio\.)?ByteBuffer|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*"
            r"ByteBuffer\.(?:wrap|allocate)\s*\([^;]*\)\s*;"
        )
        for m in methods:
            body = m["body"]
            base_off = m["body_start_offset"]
            for hit in chained_re.finditer(body):
                if "LITTLE_ENDIAN" in hit.group(0):
                    continue
                self._add(
                    severity="P1",
                    category="WIRE_CONTRACT",
                    defect_class="BIG_ENDIAN_BYTEBUFFER_READ",
                    file=rel,
                    line=line_at(clean, base_off + hit.start()),
                    opcode=None,
                    title=f"Big-endian ByteBuffer numeric read in {m['name']}()",
                    detail=(
                        f"{m['name']}() reads multi-byte numeric value directly from default BIG_ENDIAN "
                        f"ByteBuffer without .order(ByteOrder.LITTLE_ENDIAN)."
                    ),
                    minimal_repro_hex="01000000",
                )
            for decl in var_decl_re.finditer(body):
                if "LITTLE_ENDIAN" in decl.group(0):
                    continue
                var = decl.group(1)
                rest = body[decl.end() :]
                if re.search(rf"\b{re.escape(var)}\.order\s*\(\s*(?:java\.nio\.)?ByteOrder\.LITTLE_ENDIAN\s*\)", rest):
                    continue
                read_hit = re.search(rf"\b{re.escape(var)}\.get(?:Short|Int|Long|Float|Double|Char)\s*\(", rest)
                if read_hit:
                    self._add(
                        severity="P1",
                        category="WIRE_CONTRACT",
                        defect_class="BIG_ENDIAN_BYTEBUFFER_READ",
                        file=rel,
                        line=line_at(clean, base_off + decl.end() + read_hit.start()),
                        opcode=None,
                        title=f"Big-endian ByteBuffer variable '{var}' read in {m['name']}()",
                        detail=(
                            f"ByteBuffer '{var}' in {m['name']}() invokes multi-byte numeric getter "
                            f"without setting ByteOrder.LITTLE_ENDIAN."
                        ),
                        minimal_repro_hex="01000000",
                    )

    def _audit_signed_extension_loss(self, rel: str, clean: str, methods: list[dict]) -> None:
        case_re = re.compile(
            r'case\s+([^:\->\n]*?"(i8|i16|i32)"[^:\->\n]*?)\s*(?:->|:)\s*([^\n;]+);'
        )
        signed_repro = {"i8": "ff", "i16": "ffff", "i32": "ffffffff"}
        expected_cast = {"i8": "(byte)", "i16": "(short)", "i32": "(int)"}
        unsigned_call = {"i8": "u8()", "i16": "u16()", "i32": "u32()"}

        for m in methods:
            body = m["body"]
            base_off = m["body_start_offset"]
            for hit in case_re.finditer(body):
                wire_type = hit.group(2)
                expr = hit.group(3)
                if unsigned_call[wire_type] in expr and expected_cast[wire_type] not in expr and ">>" not in expr:
                    self._add(
                        severity="P1",
                        category="WIRE_CONTRACT",
                        defect_class="SIGNED_EXTENSION_LOSS",
                        file=rel,
                        line=line_at(clean, base_off + hit.start()),
                        opcode=None,
                        title=f"Signed {wire_type} decoded via unsigned {unsigned_call[wire_type]} in {m['name']}()",
                        detail=(
                            f"Case '{wire_type}' returns/uses unsigned {unsigned_call[wire_type]} without "
                            f"{expected_cast[wire_type]} sign extension, corrupting negative values."
                        ),
                        minimal_repro_hex=signed_repro[wire_type],
                    )
            # Also catch dedicated signed helper methods like readI8/readI16/readI32 returning unsigned directly
            lname = m["name"].lower()
            for wire_type, ucall in unsigned_call.items():
                if wire_type in lname and re.search(rf"return\s+[A-Za-z_][A-Za-z0-9_]*\.{re.escape(ucall)}\s*;", body):
                    if expected_cast[wire_type] not in body and ">>" not in body:
                        self._add(
                            severity="P1",
                            category="WIRE_CONTRACT",
                            defect_class="SIGNED_EXTENSION_LOSS",
                            file=rel,
                            line=m["start_line"],
                            opcode=None,
                            title=f"Signed helper {m['name']}() loses {wire_type} sign extension",
                            detail=(
                                f"Method {m['name']}() returns unsigned {ucall} directly without "
                                f"{expected_cast[wire_type]} sign extension."
                            ),
                            minimal_repro_hex=signed_repro[wire_type],
                        )

    def _audit_array_count_width_conflict(self, rel: str, clean: str, methods: list[dict]) -> None:
        narrow_count_re = re.compile(
            r"\b(?:int|long|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*"
            r"(?:[A-Za-z_][A-Za-z0-9_]*\.(?:u8|u16|getShort|readShort)|readU16)\s*\([^)]*\)\s*;"
        )
        string_var_hints = ("len", "length", "unit", "char", "utf", "str", "text", "name", "byte")
        container_var_hints = ("count", "cnt", "size", "num", "elem", "item", "entry", "entries", "list", "array", "map")

        for m in methods:
            body = m["body"]
            base_off = m["body_start_offset"]
            for hit in narrow_count_re.finditer(body):
                var = hit.group(1)
                lvar = var.lower()
                if any(h in lvar for h in string_var_hints) and not any(h in lvar for h in ("count", "item", "elem", "entry", "array", "list")):
                    continue
                if not any(h in lvar for h in container_var_hints):
                    continue
                after = body[hit.end() :]
                used_in_loop = bool(re.search(rf"for\s*\([^;]*;[^;]*<\s*{re.escape(var)}\b", after))
                used_in_container = bool(
                    re.search(
                        rf"new\s+(?:ArrayList|HashMap|LinkedHashMap|HashSet)\s*(?:<[^>]*>)?\s*\(\s*{re.escape(var)}\s*\)",
                        after,
                    )
                )
                if used_in_loop or used_in_container:
                    self._add(
                        severity="P1",
                        category="WIRE_CONTRACT",
                        defect_class="ARRAY_COUNT_WIDTH_CONFLICT",
                        file=rel,
                        line=line_at(clean, base_off + hit.start()),
                        opcode=None,
                        title=f"Container count '{var}' read with narrow u8/u16 width in {m['name']}()",
                        detail=(
                            f"Native wire containers encode element counts as u32 (4-byte LE), "
                            f"but {m['name']}() reads '{var}' with u8/u16, causing 2-3 byte field misalignment."
                        ),
                        minimal_repro_hex="01000000",
                    )

    def _audit_wide_string_contracts(self, rel: str, clean: str, methods: list[dict]) -> None:
        for m in methods:
            body = m["body"]
            if "UTF_16LE" not in body:
                continue
            # Must be a length-prefixed UTF-16LE decoder (has * 2 or u16/readU16/getShort)
            is_len_prefixed = bool(
                re.search(r"\*\s*2\b", body)
                and re.search(r"\b(?:u16|readU16|getShort|raw\s*\(\s*2)\b", body)
            )
            if not is_len_prefixed:
                continue

            has_nul_check = bool(
                re.search(r"\[[^\]]*-\s*[12]\s*\]\s*(?:!=|==)\s*0", body)
                or re.search(r"readU16\s*\([^)]*\)\s*(?:!=|==)\s*0", body)
                or re.search(r"terminator|nul|NUL|Unterminated", body)
            )
            if not has_nul_check:
                self._add(
                    severity="P1",
                    category="WIRE_CONTRACT",
                    defect_class="WIDE_STRING_MISSING_NUL_CHECK",
                    file=rel,
                    line=m["start_line"],
                    opcode=None,
                    title=f"UTF-16LE decoder {m['name']}() lacks trailing NUL terminator check",
                    detail=(
                        f"{m['name']}() decodes length-prefixed UTF-16LE wstring without verifying "
                        f"the mandatory trailing 0x00 0x00 NUL code unit."
                    ),
                    minimal_repro_hex="0300410042004300",
                )

            trunc_swallow = re.search(
                r"if\s*\([^)]*(?:>\s*[A-Za-z_][A-Za-z0-9_]*\.length|>\s*[A-Za-z_][A-Za-z0-9_]*\.remaining\(\)|<\s*1)[^)]*\)\s*\{\s*return\s*(?:\"\"|null)\s*;",
                body,
                re.DOTALL,
            )
            if trunc_swallow:
                self._add(
                    severity="P1",
                    category="WIRE_CONTRACT",
                    defect_class="WIDE_STRING_TRUNCATION_SILENT_SWALLOW",
                    file=rel,
                    line=line_at(clean, m["body_start_offset"] + trunc_swallow.start()),
                    opcode=None,
                    title=f"UTF-16LE decoder {m['name']}() silently swallows truncated input",
                    detail=(
                        f"{m['name']}() returns empty/null sentinel on truncated UTF-16LE payload "
                        f"instead of failing closed with an exception."
                    ),
                    minimal_repro_hex="080041004200",
                )

    def _audit_unbounded_read_int_at(self, rel: str, clean: str, methods: list[dict]) -> None:
        param_re = re.compile(
            r"byte\s*\[\s*\]\s+([A-Za-z_][A-Za-z0-9_]*)\s*,\s*int\s+([A-Za-z_][A-Za-z0-9_]*)"
        )
        for m in methods:
            pm = param_re.search(m["params"])
            if not pm:
                continue
            buf_var, off_var = pm.group(1), pm.group(2)
            body = m["body"]
            idx_hit = re.search(
                rf"\b{re.escape(buf_var)}\s*\[\s*{re.escape(off_var)}\s*\+\s*([1-7])\s*\]",
                body,
            )
            if not idx_hit:
                continue
            has_bounds = bool(
                re.search(rf"\b{re.escape(buf_var)}\.length\b", body)
                or re.search(r"Objects\.checkFromIndexSize", body)
                or re.search(rf"\b{re.escape(off_var)}\s*<\s*0\b", body)
            )
            if not has_bounds:
                self._add(
                    severity="P0",
                    category="BOUNDS_OOM_TAIL",
                    defect_class="UNBOUNDED_READ_INT_AT",
                    file=rel,
                    line=m["start_line"],
                    opcode=None,
                    title=f"Unbounded indexed read in {m['name']}({buf_var}, {off_var})",
                    detail=(
                        f"{m['name']}() indexes {buf_var}[{off_var} + {idx_hit.group(1)}] without "
                        f"checking null, negative offset, or {buf_var}.length bounds."
                    ),
                    minimal_repro_hex="0102",
                )

    def _audit_unbounded_oom_prealloc(self, rel: str, clean: str, methods: list[dict]) -> None:
        wire_count_re = re.compile(
            r"\b(?:int|long|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*"
            r"(?:\(\s*int\s*\)\s*)?"
            r"(?:[A-Za-z_][A-Za-z0-9_]*\.(?:u32|u16|getInt|raw\s*\(\s*4)|readIntAt)\s*\([^;]*\)\s*;"
        )
        for m in methods:
            body = m["body"]
            base_off = m["body_start_offset"]
            for hit in wire_count_re.finditer(body):
                var = hit.group(1)
                after = body[hit.end() :]
                alloc_re = re.compile(
                    rf"new\s+(?:(?:ArrayList|HashMap|LinkedHashMap|HashSet)\s*(?:<[^>]*>)?\s*\(\s*(?:\(\s*int\s*\)\s*)?{re.escape(var)}\s*\)"
                    rf"|(?:byte|int|long|short|float|double|String|Object)\s*\[\s*(?:\(\s*int\s*\)\s*)?{re.escape(var)}\s*\])"
                )
                alloc_hit = alloc_re.search(after)
                if not alloc_hit:
                    continue
                between = after[: alloc_hit.start()]
                has_guard = bool(
                    re.search(
                        rf"\b{re.escape(var)}\s*(?:>|>=|<|<=)\s*(?:MAX_|[0-9]|remaining|length|[A-Za-z_][A-Za-z0-9_]*\.(?:remaining|length))",
                        between,
                    )
                    or re.search(rf"(?:validateElementCount|Math\.min|require)\s*\([^)]*\b{re.escape(var)}\b", between)
                    or re.search(r"validateElementCount\s*\(", hit.group(0))
                )
                if not has_guard:
                    self._add(
                        severity="P0",
                        category="BOUNDS_OOM_TAIL",
                        defect_class="UNBOUNDED_U32_OOM_PREALLOC",
                        file=rel,
                        line=line_at(clean, base_off + hit.end() + alloc_hit.start()),
                        opcode=None,
                        title=f"Unbounded wire count '{var}' preallocation in {m['name']}()",
                        detail=(
                            f"{m['name']}() passes wire-controlled '{var}' directly into heap allocation "
                            f"without an upper-bound or remaining-bytes check (OOM bomb)."
                        ),
                        minimal_repro_hex="ffffff7f",
                    )

    def _audit_unread_tail_bytes(self, rel: str, clean: str, methods: list[dict]) -> None:
        ctor_re = re.compile(
            r"\b(?:PacketReader|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*new\s+PacketReader\s*\("
        )
        for m in methods:
            body = m["body"]
            base_off = m["body_start_offset"]
            for hit in ctor_re.finditer(body):
                var = hit.group(1)
                after = body[hit.end() :]
                # Must actually read at least one field from this PacketReader
                reads = re.search(rf"\b{re.escape(var)}\.(?:u8|u16|u32|u64|bytes|lenPrefixedUtf8)\s*\(", after)
                if not reads:
                    continue
                # If reader is passed to a helper or returned, tail check may happen there
                passed_out = bool(
                    re.search(rf"return\s+{re.escape(var)}\s*;", after)
                    or re.search(rf"\(\s*(?:[^)]*,\s*)?{re.escape(var)}\s*(?:,|\))", after)
                )
                if passed_out:
                    continue
                checks_tail = bool(
                    re.search(rf"\b{re.escape(var)}\.(?:remaining|rest|position)\s*\(", after)
                )
                if not checks_tail:
                    self._add(
                        severity="P2",
                        category="BOUNDS_OOM_TAIL",
                        defect_class="UNREAD_TAIL_BYTES",
                        file=rel,
                        line=line_at(clean, base_off + hit.start()),
                        opcode=None,
                        title=f"PacketReader '{var}' in {m['name']}() does not verify trailing bytes",
                        detail=(
                            f"{m['name']}() reads fields via PacketReader '{var}' without verifying "
                            f"{var}.remaining() == 0, silently ignoring extra trailing bytes."
                        ),
                        minimal_repro_hex="01000000deadbeef",
                    )


# ----------------------------------------------------------------------
# Markdown rendering & CLI
# ----------------------------------------------------------------------


def _render_findings_section(findings: list[dict], max_rows: int = 120) -> str:
    if not findings:
        return "_No findings in this severity tier._"
    lines = [
        "| ID | Defect Class | Opcode | Location | Title | Minimal Repro Hex |",
        "| --- | --- | --- | --- | --- | --- |",
    ]
    for item in findings[:max_rows]:
        loc = f"`{item['file']}:{item['line']}`"
        title = item["title"].replace("|", "\\|")
        repro = f"`{item['minimal_repro_hex']}`"
        lines.append(
            f"| {item['id']} | `{item['defect_class']}` | `{item['opcode']}` | {loc} | {title} | {repro} |"
        )
    if len(findings) > max_rows:
        lines.append(f"\n_... and {len(findings) - max_rows} additional findings (see JSON report for full list)._")
    return "\n".join(lines)


def _render_defect_class_table(by_class: dict[str, int]) -> str:
    lines = ["| Defect Class | Count |", "| --- | ---: |"]
    for cls in DEFECT_CLASSES:
        lines.append(f"| `{cls}` | {by_class.get(cls, 0)} |")
    return "\n".join(lines)


def evaluate_gate(report: dict, fail_on: str) -> bool:
    """Return True if report fails the requested severity threshold."""
    if fail_on == "NONE":
        return False
    threshold = SEVERITY_ORDER[fail_on]
    by_sev = report["summary"]["by_severity"]
    return any(by_sev.get(sev, 0) > 0 for sev, rank in SEVERITY_ORDER.items() if rank <= threshold)


def render_markdown(report: dict, template_path: Path, fail_on: str = "NONE") -> str:
    template = template_path.read_text(encoding="utf-8")
    summary = report["summary"]
    metrics = report["metrics"]
    findings = report["findings"]
    failed = evaluate_gate(report, fail_on)
    verdict = f"FAIL (exceeds --fail-on {fail_on})" if failed else "PASS"

    replacements = {
        "{{repo}}": str(report["repo"]),
        "{{generated_at}}": str(report["generated_at"]),
        "{{elapsed_seconds}}": f"{report['elapsed_seconds']:.3f}",
        "{{fail_on}}": fail_on,
        "{{gate_verdict}}": verdict,
        "{{p0_count}}": str(summary["by_severity"]["P0"]),
        "{{p1_count}}": str(summary["by_severity"]["P1"]),
        "{{p2_count}}": str(summary["by_severity"]["P2"]),
        "{{total_findings}}": str(summary["total_findings"]),
        "{{opcodes_total}}": str(metrics["opcodes_total"]),
        "{{opcodes_c2s_total}}": str(metrics["opcodes_c2s_total"]),
        "{{opcodes_c2s_distinct}}": str(metrics["opcodes_c2s_distinct"]),
        "{{collision_groups_total}}": str(metrics["collision_groups_total"]),
        "{{collision_groups_c2s}}": str(metrics["collision_groups_c2s"]),
        "{{p12_routes_total}}": str(metrics["p12_routes_total"]),
        "{{native_scalar_opcodes}}": str(metrics["native_scalar_opcodes"]),
        "{{native_structured_protocols}}": str(metrics["native_structured_protocols"]),
        "{{java_files_scanned}}": str(metrics["java_files_scanned"]),
        "{{defect_class_table}}": _render_defect_class_table(summary["by_defect_class"]),
        "{{p0_section}}": _render_findings_section([f for f in findings if f["severity"] == "P0"]),
        "{{p1_section}}": _render_findings_section([f for f in findings if f["severity"] == "P1"]),
        "{{p2_section}}": _render_findings_section([f for f in findings if f["severity"] == "P2"]),
    }
    rendered = template
    for key, val in replacements.items():
        rendered = rendered.replace(key, val)
    return rendered


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    default_template = Path(__file__).resolve().with_name("l103_report_template_pr1381.md")
    parser = argparse.ArgumentParser(
        description="L103 C2S wire-protocol diff auditor for Kritika Zero."
    )
    parser.add_argument("--repo", default=".", help="Path to repository root to audit.")
    parser.add_argument("--json-out", default="", help="Optional output path for JSON report.")
    parser.add_argument("--md-out", default="", help="Optional output path for Markdown report.")
    parser.add_argument(
        "--template",
        default=str(default_template),
        help="Path to Markdown report template.",
    )
    parser.add_argument(
        "--fail-on",
        choices=("NONE", "P0", "P1", "P2"),
        default="NONE",
        help="Exit non-zero if findings at or above this severity exist.",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    auditor = L103C2SWireAuditor(Path(args.repo))
    report = auditor.run()

    if args.json_out:
        out_path = Path(args.json_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    if args.md_out:
        md_text = render_markdown(report, Path(args.template), fail_on=args.fail_on)
        md_path = Path(args.md_out)
        md_path.parent.mkdir(parents=True, exist_ok=True)
        md_path.write_text(md_text, encoding="utf-8")

    sev = report["summary"]["by_severity"]
    print(
        f"[L103] Scanned {report['metrics']['opcodes_c2s_total']} C2S opcodes & "
        f"{report['metrics']['java_files_scanned']} Java files in {report['elapsed_seconds']:.3f}s | "
        f"P0={sev['P0']} P1={sev['P1']} P2={sev['P2']} total={report['summary']['total_findings']}"
    )
    return 1 if evaluate_gate(report, args.fail_on) else 0


if __name__ == "__main__":
    sys.exit(main())
