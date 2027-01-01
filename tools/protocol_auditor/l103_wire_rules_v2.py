# 【模块职责】提供 L103 高精度线协议静态审计规则（v2），修复写入/BOM/HMAC 误报并实现 C2S/S2C 方向隔离幽灵检测。
# 【上游入口与下游输出】读取 server-source/src/main 下的 Java 源码、opcodes.csv 与 p12_wire_schemas.tsv，输出结构化告警与 JSON 报告。
# 【线程模型与不变量】无状态只读静态扫描，不修改任何仓库文件；排除 guards 目录、纯元数据表与显式 S2C 常量，避免跨方向哈希碰撞遮蔽。
# 【修改后的验证入口】python3 -m unittest -v tools/protocol_auditor/test_l103_wire_rules_v2.py

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
import hashlib
import json
from pathlib import Path
import re
import struct
from typing import Dict, List, Optional, Sequence, Set, Tuple

RULE_UNBOUNDED_READ = "UNBOUNDED_READ_INT_AT"
RULE_BIG_ENDIAN_BB = "BIG_ENDIAN_BYTEBUFFER_READ"
RULE_GHOST_C2S = "GHOST_C2S_OPCODE"

EXCLUDED_METADATA_FILES = frozenset({"ClientUplinkTable.java", "OpcodeCatalog.java", "OpcodeRegistry.java"})
EXCLUDED_GUARD_DIR_MARKER = "redteam/guards/"
WIRE_PACKAGE_MARKERS = ("/protocol/", "/handler/", "/net/")
WIRE_FILE_SUFFIXES = ("Router.java", "Codec.java", "Decoder.java", "Wire.java", "Handler.java")
NON_METHOD_KEYWORDS = frozenset({
    "if", "for", "while", "switch", "catch", "else", "try", "do",
    "synchronized", "return", "new", "throw", "class", "interface", "enum", "record",
})

_COMMENT_OR_STR_RE = re.compile(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/')
_METHOD_SIG_RE = re.compile(
    r"^\s*(?:(?:public|private|protected|static|final|synchronized|default|abstract|native)\s+)*"
    r"(?:<[^>]+>\s+)?[\w<>\[\], ?.$]+\s+([A-Za-z_]\w*)\s*\(([^)]*)\)\s*(?:throws\s+[\w.,\s]+)?\{"
)
_BYTE_OFF_PARAM_RE = re.compile(
    r"(?:final\s+)?byte\s*\[\s*\]\s+([A-Za-z_]\w*)\s*,\s*(?:final\s+)?int\s+([A-Za-z_]\w*)"
)
_WRITE_OR_FORMAT_NAME_RE = re.compile(r"^(?:write|encode|format)", re.IGNORECASE)
_BOUNDS_HELPER_RE = re.compile(
    r"\b(?:Objects\.checkFromIndexSize|requireBytes|validateFixedRead|checkBounds|ensureReadable)\s*\("
)
_CHAINED_BB_RE = re.compile(
    r"ByteBuffer\.(?:wrap|allocate)\s*\([^;{}]*?\)\s*"
    r"(?!\.order\s*\(\s*(?:java\.nio\.)?ByteOrder\.LITTLE_ENDIAN\s*\))"
    r"\.get(?:Short|Int|Long|Float|Double|Char)\s*\("
)
_BB_DECL_RE = re.compile(
    r"(?:(?:java\.nio\.)?ByteBuffer|var)\s+([A-Za-z_]\w*)\s*=\s*ByteBuffer\.(?:wrap|allocate)\s*\([^;]*\)\s*;"
)
_NON_WIRE_BB_HINT_RE = re.compile(
    r"\b(?:StandardCharsets|Charset\.forName|MessageDigest|SecretKeySpec|"
    r"SplittableRandom|SecureRandom|Mac\.getInstance|sha256)\b|0x(?:feff|fffe|3c00|003c)\b",
    re.IGNORECASE,
)
_WIRE_DECODE_HINT_RE = re.compile(r"\bPacketReader\b|\bPacket\b|\bbyte\s*\[\s*\]\s+(?:body|payload|frame|data|buf)\b")
_CONST_DEF_RE = re.compile(
    r"\b(?:(?:public|private|protected)\s+)?(?:static\s+final|final\s+static)"
    r"\s+int\s+([A-Za-z_]\w*)\s*=\s*(0[xX][0-9A-Fa-f_]+|\d[\d_]*)\s*;"
)
_S2C_CONST_NAME_RE = re.compile(r"^(?:OP_)?S2C_|_S2C(?:_|$)", re.IGNORECASE)
_HEX_LITERAL_RE = re.compile(r"\b0[xX]([0-9A-Fa-f]{1,4})\b")
_CASE_NUM_RE = re.compile(r"\bcase\s+(0[xX][0-9A-Fa-f]{1,4}|\d{1,5})\b")
_CMP_DEC_RE = re.compile(r"(?:==|!=)\s*(\d{1,5})\b|\b(\d{1,5})\s*(?:==|!=)")
_REG_C2S_RE = re.compile(r"\b(?:registerC2S|register)\s*\(\s*(0[xX][0-9A-Fa-f]{1,4}|\d{1,5})\b")
_ID_OF_RE = re.compile(r'\bidOf\s*\(\s*"([^"]+)"\s*\)')
_HASH_OF1_RE = re.compile(r'\bOpcodeHash\.of\s*\(\s*"([^"]+)"\s*\)')
_HASH_OF3_RE = re.compile(r'\bOpcodeHash\.of\s*\(\s*"([^"]+)"\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"\s*\)')
_HASH16_RE = re.compile(r'\bOpcodeHash\.hash16\s*\(\s*"([^"]+)"\s*\)')
_PHASE9_ADD_RE = re.compile(r'\badd\s*\(\s*(0[xX][0-9A-Fa-f]+|\d+)\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"')
_STATIC_IMPORT_RE = re.compile(r"\bimport\s+static\s+[\w.]+\.([A-Za-z_]\w*)\.(?:\*|([A-Za-z_]\w*))\s*;")


@dataclass(frozen=True)
class WireFinding:
    defect_class: str
    severity: str
    file: str
    line: int
    symbol: str
    opcode: Optional[int]
    title: str
    detail: str
    minimal_repro_hex: str

    def to_dict(self) -> Dict[str, object]:
        return asdict(self)


@dataclass(frozen=True)
class JavaMethod:
    name: str
    params: str
    return_header: str
    start_line: int
    end_line: int
    body: str
    body_start_offset: int


@dataclass(frozen=True)
class OpcodeRecord:
    opcode: int
    name: str
    direction: str
    status: str
    line: int

    @property
    def opcode_hex(self) -> str:
        return f"0x{self.opcode:04X}"


def opcode_hash16(text: str) -> int:
    acc = 0
    for ch in text:
        acc = (ord(ch) % 31 + acc * 31) % 64000000
    return acc & 0xFFFF


def compute_opcode(fullname: str) -> int:
    digest = hashlib.md5(fullname.encode("utf-8")).hexdigest().lower()
    return opcode_hash16(digest)


def strip_java_comments(source: str) -> str:
    def _repl(match: re.Match[str]) -> str:
        token = match.group(0)
        return re.sub(r"[^\n]", " ", token) if token.startswith(("//", "/*")) else token

    return _COMMENT_OR_STR_RE.sub(_repl, source)


def _line_at(text: str, offset: int) -> int:
    return text.count("\n", 0, max(0, offset)) + 1


def _strip_strings(line: str) -> str:
    return re.sub(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'', '""', line)


def _match_method_header(lines: Sequence[str], start: int) -> Tuple[Optional[re.Match[str]], int, str]:
    joined = ""
    for pos in range(start, min(len(lines), start + 6)):
        piece = lines[pos].strip()
        if not piece or piece.startswith("@"):
            return None, start, ""
        joined = f"{joined} {piece}".strip()
        if ";" in piece and "{" not in joined:
            return None, start, ""
        if "{" not in piece:
            continue
        match = _METHOD_SIG_RE.match(joined)
        if match and match.group(1) not in NON_METHOD_KEYWORDS:
            return match, pos, joined
        return None, start, ""
    return None, start, ""


def _find_block_end(lines: Sequence[str], start: int) -> int:
    depth = 0
    started = False
    for pos in range(start, len(lines)):
        scrubbed = _strip_strings(lines[pos])
        opens, closes = scrubbed.count("{"), scrubbed.count("}")
        if opens > 0:
            started = True
        depth += opens - closes
        if started and depth <= 0:
            return pos
    return start


def extract_java_methods(clean: str) -> List[JavaMethod]:
    lines = clean.splitlines(keepends=True)
    raw_lines = [line.rstrip("\r\n") for line in lines]
    offsets: List[int] = []
    cursor = 0
    for line in lines:
        offsets.append(cursor)
        cursor += len(line)

    methods: List[JavaMethod] = []
    idx = 0
    while idx < len(raw_lines):
        sig, sig_end, header = _match_method_header(raw_lines, idx)
        if sig is None:
            idx += 1
            continue
        end_idx = _find_block_end(raw_lines, idx)
        if end_idx < sig_end:
            idx += 1
            continue
        body_start = offsets[idx]
        body_end = offsets[end_idx] + len(lines[end_idx])
        methods.append(
            JavaMethod(
                sig.group(1), sig.group(2).strip(), header.split("(", 1)[0].strip(),
                idx + 1, end_idx + 1, clean[body_start:body_end], body_start,
            )
        )
        idx = end_idx + 1
    return methods


def _is_write_lhs(body: str, match_end: int) -> bool:
    tail = body[match_end:].lstrip()
    return not tail.startswith(("==", "!=")) and bool(re.match(r"^(?:=|(?:\+|-|\*|/|%|&|\||\^|<<|>>|>>>)=)", tail))


def _find_max_read_delta(body: str, buf_var: str, off_var: str) -> int:
    pattern = re.compile(rf"\b{re.escape(buf_var)}\s*\[\s*{re.escape(off_var)}\s*\+\s*([1-7])\s*\]")
    max_delta = 0
    for hit in pattern.finditer(body):
        if _is_write_lhs(body, hit.end()):
            continue
        max_delta = max(max_delta, int(hit.group(1)))
    return max_delta


def _has_read_bounds_check(body: str, buf_var: str, off_var: str) -> bool:
    if _BOUNDS_HELPER_RE.search(body) or re.search(rf"\b{re.escape(buf_var)}\.length\b", body):
        return True
    return bool(re.search(rf"\b{re.escape(off_var)}\s*<\s*0\b", body) and ".length" in body)


def scan_unbounded_read_int_at(rel_path: str, text: str) -> List[WireFinding]:
    """Detect unbounded byte[off + k] reads while excluding writes, formatters, and guarded reads."""
    clean = strip_java_comments(text)
    findings: List[WireFinding] = []
    for method in extract_java_methods(clean):
        if _WRITE_OR_FORMAT_NAME_RE.match(method.name):
            continue
        pm = _BYTE_OFF_PARAM_RE.search(method.params)
        if not pm:
            continue
        buf_var, off_var = pm.group(1), pm.group(2)
        max_delta = _find_max_read_delta(method.body, buf_var, off_var)
        if max_delta == 0 or _has_read_bounds_check(method.body, buf_var, off_var):
            continue
        findings.append(WireFinding(
            RULE_UNBOUNDED_READ, "P0", rel_path, method.start_line, method.name, None,
            f"Unbounded indexed read in {method.name}({buf_var}, {off_var})",
            f"{method.name}() reads {buf_var}[{off_var} + {max_delta}] without {off_var} + {max_delta + 1} > {buf_var}.length guard.",
            "0102",
        ))
    return findings


def _is_wire_decode_scope(rel_path: str, method: JavaMethod) -> bool:
    norm = rel_path.replace("\\", "/")
    in_wire = any(m in norm for m in WIRE_PACKAGE_MARKERS) or any(norm.endswith(s) for s in WIRE_FILE_SUFFIXES)
    return in_wire or bool(_WIRE_DECODE_HINT_RE.search(method.params) or _WIRE_DECODE_HINT_RE.search(method.body))


def _is_non_wire_bytebuffer_method(method: JavaMethod) -> bool:
    lname = method.name.lower()
    is_charset = any(k in lname for k in ("encoding", "bom", "charset")) or "Charset" in method.return_header
    return is_charset or bool(_NON_WIRE_BB_HINT_RE.search(method.body))


def _make_bb_finding(rel_path: str, line: int, method_name: str, title: str, detail: str) -> WireFinding:
    return WireFinding(RULE_BIG_ENDIAN_BB, "P1", rel_path, line, method_name, None, title, detail, "01000000")


def _scan_method_bytebuffer(rel_path: str, clean: str, method: JavaMethod) -> List[WireFinding]:
    findings: List[WireFinding] = []
    body, base_off = method.body, method.body_start_offset
    for hit in _CHAINED_BB_RE.finditer(body):
        if "LITTLE_ENDIAN" in hit.group(0):
            continue
        findings.append(_make_bb_finding(
            rel_path, _line_at(clean, base_off + hit.start()), method.name,
            f"Big-endian ByteBuffer numeric read in {method.name}()",
            f"{method.name}() reads wire payload from default BIG_ENDIAN ByteBuffer without ByteOrder.LITTLE_ENDIAN.",
        ))
    for decl in _BB_DECL_RE.finditer(body):
        if "LITTLE_ENDIAN" in decl.group(0):
            continue
        var, rest = decl.group(1), body[decl.end():]
        if re.search(rf"\b{re.escape(var)}\.order\s*\(\s*(?:java\.nio\.)?ByteOrder\.LITTLE_ENDIAN\s*\)", rest):
            continue
        read_hit = re.search(rf"\b{re.escape(var)}\.get(?:Short|Int|Long|Float|Double|Char)\s*\(", rest)
        if read_hit:
            findings.append(_make_bb_finding(
                rel_path, _line_at(clean, base_off + decl.end() + read_hit.start()), method.name,
                f"Big-endian ByteBuffer variable '{var}' read in {method.name}()",
                f"ByteBuffer '{var}' in {method.name}() reads multi-byte wire value without ByteOrder.LITTLE_ENDIAN.",
            ))
    return findings


def scan_big_endian_bytebuffer(rel_path: str, text: str) -> List[WireFinding]:
    """Detect big-endian ByteBuffer reads on wire decode paths, excluding BOM/HMAC/RNG."""
    if "ByteBuffer." not in text:
        return []
    clean = strip_java_comments(text)
    findings: List[WireFinding] = []
    for method in extract_java_methods(clean):
        if "ByteBuffer." not in method.body or not _is_wire_decode_scope(rel_path, method):
            continue
        if _is_non_wire_bytebuffer_method(method):
            continue
        findings.extend(_scan_method_bytebuffer(rel_path, clean, method))
    return findings


def load_opcodes_csv(csv_path: Path) -> Tuple[List[OpcodeRecord], Dict[str, int]]:
    c2s_entries: List[OpcodeRecord] = []
    c2s_name_to_op: Dict[str, int] = {}
    if not csv_path.is_file():
        return c2s_entries, c2s_name_to_op
    for line_no, raw in enumerate(csv_path.read_text(encoding="utf-8").splitlines(), start=1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = [p.strip() for p in line.split(",", 4)]
        if len(parts) < 3 or not parts[0] or parts[0].upper() == "TBD" or parts[2].upper() != "C2S":
            continue
        op = int(parts[0], 0)
        rec = OpcodeRecord(op, parts[1], "C2S", parts[3] if len(parts) > 3 else "", line_no)
        c2s_entries.append(rec)
        c2s_name_to_op[rec.name] = op
    return c2s_entries, c2s_name_to_op


def load_p12_c2s_opcodes(tsv_path: Path) -> Set[int]:
    """Read ONLY column 0 (c2s_op) from p12_wire_schemas.tsv; ignore column 1 (s2c_op)."""
    c2s_ops: Set[int] = set()
    if not tsv_path.is_file():
        return c2s_ops
    for raw in tsv_path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        cols = line.split("\t")
        if len(cols) >= 5:
            c2s_op = int(cols[0], 0)
            if 0 <= c2s_op <= 0xFFFF:
                c2s_ops.add(c2s_op)
    return c2s_ops


def _collect_c2s_java_constants(java_root: Path) -> Dict[Tuple[str, str], int]:
    constants: Dict[Tuple[str, str], int] = {}
    for java_file in sorted(java_root.rglob("*.java")):
        if EXCLUDED_GUARD_DIR_MARKER in java_file.relative_to(java_root).as_posix():
            continue
        text = strip_java_comments(java_file.read_text(encoding="utf-8", errors="replace"))
        cls_name = java_file.stem
        for match in _CONST_DEF_RE.finditer(text):
            if _S2C_CONST_NAME_RE.search(match.group(1)):
                continue
            val = int(match.group(2).replace("_", ""), 0)
            if 0 <= val <= 0xFFFF:
                constants[(cls_name, match.group(1))] = val
    return constants


def _add_c2s_ref(ref_graph: Dict[int, Set[str]], op: int, tag: str) -> None:
    if 0 <= op <= 0xFFFF:
        ref_graph.setdefault(op, set()).add(tag)


def _strip_s2c_const_decls(text: str) -> str:
    return _CONST_DEF_RE.sub(
        lambda m: " " * len(m.group(0)) if _S2C_CONST_NAME_RE.search(m.group(1)) else m.group(0),
        text,
    )


def _match_folded_tag(
    rel: str, cls_name: str, const_name: str, text: str, in_handler_pkg: bool,
    static_imports: Set[Tuple[str, Optional[str]]],
) -> Optional[str]:
    if f"{cls_name}.{const_name}" in text:
        return f"{rel}:const_ref:{cls_name}.{const_name}"
    if cls_name == "OpcodeCatalog" and in_handler_pkg:
        return f"{rel}:const_ref:{const_name}"
    if (cls_name, None) in static_imports or (cls_name, const_name) in static_imports:
        return f"{rel}:static_import:{cls_name}.{const_name}"
    return None


def _scan_folded_c2s_constants(
    java_file: Path, rel: str, text: str,
    constants: Dict[Tuple[str, str], int], ref_graph: Dict[int, Set[str]],
) -> None:
    static_imports = {(m.group(1), m.group(2)) for m in _STATIC_IMPORT_RE.finditer(text)}
    in_handler_pkg = java_file.parent.name == "handler"
    tokens = set(re.findall(r"\b[A-Za-z_]\w*\b", text))
    for (cls_name, const_name), val in constants.items():
        if const_name not in tokens:
            continue
        tag = _match_folded_tag(rel, cls_name, const_name, text, in_handler_pkg, static_imports)
        if tag:
            _add_c2s_ref(ref_graph, val, tag)


def _scan_hash_c2s_refs(
    rel: str, text: str, c2s_name_to_op: Dict[str, int], ref_graph: Dict[int, Set[str]],
) -> None:
    for match in _ID_OF_RE.finditer(text):
        name = match.group(1)
        if name in c2s_name_to_op and "FromServer" not in name:
            _add_c2s_ref(ref_graph, c2s_name_to_op[name], f"{rel}:idOf")
    for match in _HASH_OF1_RE.finditer(text):
        if "FromServer" not in match.group(1):
            _add_c2s_ref(ref_graph, compute_opcode(match.group(1)), f"{rel}:OpcodeHash.of")
    for match in _HASH_OF3_RE.finditer(text):
        if match.group(1) != "FromServer":
            full = f"Apple::Protocol::{match.group(1)}::{match.group(2)}::{match.group(3)}"
            _add_c2s_ref(ref_graph, compute_opcode(full), f"{rel}:OpcodeHash.of3")
    for match in _HASH16_RE.finditer(text):
        _add_c2s_ref(ref_graph, opcode_hash16(match.group(1)), f"{rel}:OpcodeHash.hash16")


def _scan_java_file_c2s_refs(
    java_file: Path, java_root: Path, constants: Dict[Tuple[str, str], int],
    c2s_name_to_op: Dict[str, int], ref_graph: Dict[int, Set[str]],
) -> None:
    rel = java_file.relative_to(java_root).as_posix()
    text = _strip_s2c_const_decls(strip_java_comments(java_file.read_text(encoding="utf-8", errors="replace")))
    patterns = (
        (_CASE_NUM_RE, 0, "case"),
        (_REG_C2S_RE, 0, "register"),
        (_HEX_LITERAL_RE, 16, "hex"),
    )
    for regex, base, label in patterns:
        for match in regex.finditer(text):
            _add_c2s_ref(ref_graph, int(match.group(1), base), f"{rel}:{label}")
    for match in _CMP_DEC_RE.finditer(text):
        _add_c2s_ref(ref_graph, int(match.group(1) or match.group(2)), f"{rel}:cmp")
    for match in _CONST_DEF_RE.finditer(text):
        _add_c2s_ref(ref_graph, int(match.group(2).replace("_", ""), 0), f"{rel}:const_def")
    if java_file.name == "Phase9Wire.java":
        for match in _PHASE9_ADD_RE.finditer(text):
            _add_c2s_ref(ref_graph, int(match.group(1), 0), f"{rel}:phase9_add")
    _scan_hash_c2s_refs(rel, text, c2s_name_to_op, ref_graph)
    _scan_folded_c2s_constants(java_file, rel, text, constants, ref_graph)


def build_c2s_ref_graph(repo_root: Path, c2s_name_to_op: Dict[str, int]) -> Dict[int, Set[str]]:
    """Build direction-isolated C2S routing reference graph."""
    main_dir = repo_root / "server-source" / "src" / "main"
    java_root = main_dir / "java" / "org" / "jfzr"
    ref_graph: Dict[int, Set[str]] = {}
    for op in load_p12_c2s_opcodes(main_dir / "resources" / "p12_wire_schemas.tsv"):
        _add_c2s_ref(ref_graph, op, "p12_wire_schemas.tsv:c2s_op")
    if not java_root.is_dir():
        return ref_graph
    constants = _collect_c2s_java_constants(java_root)
    for java_file in sorted(java_root.rglob("*.java")):
        rel = java_file.relative_to(java_root).as_posix()
        if java_file.name in EXCLUDED_METADATA_FILES or EXCLUDED_GUARD_DIR_MARKER in rel:
            continue
        _scan_java_file_c2s_refs(java_file, java_root, constants, c2s_name_to_op, ref_graph)
    return ref_graph


def scan_ghost_c2s_opcodes(repo_root: Path) -> List[WireFinding]:
    """Find C2S opcodes in opcodes.csv lacking direction-isolated C2S routing/decode refs."""
    csv_rel = "server-source/src/main/resources/opcodes.csv"
    c2s_entries, c2s_name_to_op = load_opcodes_csv(repo_root / csv_rel)
    if not c2s_entries:
        return []
    ref_graph = build_c2s_ref_graph(repo_root, c2s_name_to_op)
    findings: List[WireFinding] = []
    for entry in c2s_entries:
        if entry.opcode in ref_graph:
            continue
        findings.append(WireFinding(
            RULE_GHOST_C2S, "P1", csv_rel, entry.line, entry.name, entry.opcode,
            f"Ghost C2S opcode {entry.opcode_hex} ({entry.name})",
            f"C2S opcode {entry.opcode_hex} ({entry.opcode}, {entry.name}) lacks direction-isolated C2S route/decoder.",
            struct.pack("<HHH", 6, 0x55E0, entry.opcode & 0xFFFF).hex(),
        ))
    return findings


def audit_repository(repo_root: Path) -> Dict[str, object]:
    """Run all three v2 high-precision L103 rules across server-source/src/main."""
    java_root = repo_root / "server-source" / "src" / "main" / "java"
    findings: List[WireFinding] = []
    java_files_scanned = 0
    if java_root.is_dir():
        for java_file in sorted(java_root.rglob("*.java")):
            java_files_scanned += 1
            rel = java_file.relative_to(repo_root).as_posix()
            text = java_file.read_text(encoding="utf-8", errors="replace")
            if "byte[]" in text and "[" in text:
                findings.extend(scan_unbounded_read_int_at(rel, text))
            if "ByteBuffer." in text:
                findings.extend(scan_big_endian_bytebuffer(rel, text))
    ghost_findings = scan_ghost_c2s_opcodes(repo_root)
    findings.extend(ghost_findings)
    by_class = {
        RULE_UNBOUNDED_READ: sum(1 for f in findings if f.defect_class == RULE_UNBOUNDED_READ),
        RULE_BIG_ENDIAN_BB: sum(1 for f in findings if f.defect_class == RULE_BIG_ENDIAN_BB),
        RULE_GHOST_C2S: len(ghost_findings),
    }
    return {
        "repo": str(repo_root),
        "java_files_scanned": java_files_scanned,
        "summary": {"total_findings": len(findings), "by_defect_class": by_class},
        "ghost_c2s_opcodes": [f"0x{f.opcode:04X}" for f in ghost_findings if f.opcode is not None],
        "findings": [f.to_dict() for f in findings],
    }


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="L103 high-precision wire rules v2 auditor.")
    parser.add_argument("--repo", default=".", help="Repository root path.")
    parser.add_argument("--json-out", default="", help="Optional JSON report output path.")
    args = parser.parse_args(argv)
    report = audit_repository(Path(args.repo).resolve())
    if args.json_out:
        out_path = Path(args.json_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    summary = report["summary"]
    print(f"[L103-v2] scanned={report['java_files_scanned']} total={summary['total_findings']} by_class={summary['by_defect_class']} ghosts={report['ghost_c2s_opcodes']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
