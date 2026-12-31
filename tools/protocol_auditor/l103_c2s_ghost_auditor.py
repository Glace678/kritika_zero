# 【模块职责】全仓 C2S 路由引用图构建与三级幽灵指令分类审计器（L103）。
# 【上游入口与下游输出】读取 opcodes.csv、p12_wire_schemas.tsv、Phase9Wire.java 与 org/jfzr/**/*.java，输出 JSON 与三级 Markdown 审计报告。
# 【线程模型与不变量】只读静态扫描，不修改任何服务端源码或资源；严格剔除 OpcodeCatalog/OpcodeRegistry/ClientUplinkTable 三个纯元数据表作为直接消费方。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改扫描或分类规则后运行 pytest -v tools/protocol_auditor/l103_test_c2s_ghost_auditor.py。

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Set, Tuple

try:
    from l103_report_renderer import render_markdown_report
except ImportError:
    _THIS_DIR = str(Path(__file__).resolve().parent)
    if _THIS_DIR not in sys.path:
        sys.path.insert(0, _THIS_DIR)
    from l103_report_renderer import render_markdown_report

EXCLUDED_METADATA_FILES: Set[str] = {
    "OpcodeCatalog.java",
    "OpcodeRegistry.java",
    "ClientUplinkTable.java",
}

HASH_NETSTREAM: int = 0x55E0  # 21984 (FrameCodec.HASH_NETSTREAM)
HEADER_LEN: int = 6  # FrameCodec.HEADER_LEN

_COMMENT_OR_STRING_RE = re.compile(r'"(?:\\.|[^"\\])*"|//[^\n]*|/\*.*?\*/', re.S)
_CONST_DEF_RE = re.compile(
    r"\b(?:(?:public|private|protected)\s+)?(?:static\s+final|final\s+static)"
    r"\s+int\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(0[xX][0-9A-Fa-f_]+|\d[\d_]*)\s*;"
)
_HEX_LITERAL_RE = re.compile(r"\b0[xX]([0-9A-Fa-f]{1,4})\b")
_CASE_DEC_RE = re.compile(r"\bcase\s+(\d{1,5})\s*(?:->|:)")
_CMP_DEC_RE = re.compile(r"(?:==|!=)\s*(\d{1,5})\b|\b(\d{1,5})\s*(?:==|!=)")
_REGISTER_DEC_RE = re.compile(r"\bregister\s*\(\s*(\d{1,5})\b")
_ID_OF_RE = re.compile(r'\bidOf\s*\(\s*"([^"]+)"\s*\)')
_HASH_OF1_RE = re.compile(r'\bOpcodeHash\.of\s*\(\s*"([^"]+)"\s*\)')
_HASH_OF3_RE = re.compile(
    r'\bOpcodeHash\.of\s*\(\s*"([^"]+)"\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"\s*\)'
)
_HASH16_RE = re.compile(r'\bOpcodeHash\.hash16\s*\(\s*"([^"]+)"\s*\)')
_PHASE9_ADD_RE = re.compile(
    r'\badd\s*\(\s*(0[xX][0-9A-Fa-f]+|\d+)\s*,\s*"([^"]+)"\s*,\s*"([^"]+)"'
)
_STATIC_IMPORT_RE = re.compile(r"\bimport\s+static\s+[\w.]+\.([A-Za-z_]\w*)\.(?:\*|([A-Za-z_]\w*))\s*;")


@dataclass(frozen=True)
class OpcodeEntry:
    opcode: int
    name: str
    direction: str
    status: str

    @property
    def opcode_hex(self) -> str:
        return f"0x{self.opcode:04X}"

    @property
    def system(self) -> str:
        parts = self.name.split("::")
        return parts[-2] if len(parts) >= 2 else "(Root)"

    @property
    def short_name(self) -> str:
        return self.name.split("::")[-1]


@dataclass(frozen=True)
class GhostEntry:
    tier: str
    opcode: int
    opcode_hex: str
    system: str
    short_name: str
    full_name: str
    status: str
    minimal_frame_hex: str
    mismatched_registrations: List[Dict[str, object]]


def opcode_hash16(text: str) -> int:
    """Replicate org.jfzr.protocol.OpcodeHash.hash16."""
    acc = 0
    for ch in text:
        acc = (ord(ch) % 31 + acc * 31) % 64000000
    return acc & 0xFFFF


def opcode_of(fullname: str) -> int:
    """Replicate org.jfzr.protocol.OpcodeHash.of(fullname)."""
    digest = hashlib.md5(fullname.encode("utf-8")).hexdigest().lower()
    return opcode_hash16(digest)


def build_minimal_frame_hex(opcode: int, stream_hash: int = HASH_NETSTREAM) -> str:
    """Build a minimal 6-byte JFZR wire frame header (u16 LE: len=6, streamHash, opcode)."""
    raw = (
        HEADER_LEN.to_bytes(2, "little")
        + (stream_hash & 0xFFFF).to_bytes(2, "little")
        + (opcode & 0xFFFF).to_bytes(2, "little")
    )
    return " ".join(f"{b:02X}" for b in raw)


def strip_java_comments(source: str) -> str:
    """Remove // and /* */ comments while preserving double-quoted string literals."""
    return _COMMENT_OR_STRING_RE.sub(
        lambda m: m.group(0) if m.group(0).startswith('"') else " ",
        source,
    )


def _parse_java_int(token: str) -> int:
    return int(token.replace("_", ""), 0)


def _build_baseline_meta(
    csv_path: Path,
    all_entries: Sequence[OpcodeEntry],
    c2s_entries: Sequence[OpcodeEntry],
    c2s_by_op: Dict[int, List[str]],
    header_notes: List[str],
) -> Dict[str, object]:
    collisions = [
        {"opcode": op, "opcode_hex": f"0x{op:04X}", "names": names}
        for op, names in sorted(c2s_by_op.items())
        if len(names) > 1
    ]
    unique_total = len({e.opcode for e in all_entries})
    return {
        "csv_path": str(csv_path),
        "total_entries": len(all_entries),
        "unique_opcodes": unique_total,
        "c2s_total": len(c2s_entries),
        "c2s_unique_opcodes": len(c2s_by_op),
        "c2s_hash_collisions": collisions,
        "header_discrepancy_note": (
            "opcodes.csv 头部历史注释记载 1624 条独立验证，"
            f"实际随包清单共 {len(all_entries)} 条（{unique_total} 个唯一 16 位编号），"
            f"其中 direction=C2S 共 {len(c2s_entries)} 条（{len(c2s_by_op)} 个唯一编号，含 {len(collisions)} 组 16 位哈希碰撞）。"
        ),
        "csv_header_comments": header_notes,
    }


def load_opcodes_csv(
    csv_path: Path,
) -> Tuple[List[OpcodeEntry], List[OpcodeEntry], Dict[str, int], Dict[str, object]]:
    """Parse opcodes.csv and return (all_entries, c2s_entries, name_to_op, baseline_meta)."""
    all_entries: List[OpcodeEntry] = []
    c2s_entries: List[OpcodeEntry] = []
    name_to_op: Dict[str, int] = {}
    c2s_by_op: Dict[int, List[str]] = {}
    header_notes: List[str] = []

    with csv_path.open("r", encoding="utf-8") as handle:
        for raw_line in handle:
            line = raw_line.strip()
            if not line:
                continue
            if line.startswith("#"):
                header_notes.append(line.lstrip("# ").strip())
                continue
            parts = [p.strip() for p in line.split(",", 4)]
            if len(parts) < 3 or not parts[0] or parts[0].upper() == "TBD":
                continue
            op = int(parts[0], 0)
            entry = OpcodeEntry(
                opcode=op,
                name=parts[1],
                direction=parts[2].upper(),
                status=parts[3] if len(parts) > 3 else "",
            )
            all_entries.append(entry)
            name_to_op[entry.name] = op
            if entry.direction == "C2S":
                c2s_entries.append(entry)
                c2s_by_op.setdefault(op, []).append(entry.name)

    baseline = _build_baseline_meta(csv_path, all_entries, c2s_entries, c2s_by_op, header_notes)
    return all_entries, c2s_entries, name_to_op, baseline


def load_p12_schemas(
    tsv_path: Path,
) -> Tuple[Dict[int, List[Dict[str, object]]], Dict[str, List[Dict[str, object]]]]:
    """Parse p12_wire_schemas.tsv into opcode-indexed and short-name-indexed tables."""
    by_op: Dict[int, List[Dict[str, object]]] = {}
    by_short: Dict[str, List[Dict[str, object]]] = {}
    if not tsv_path.exists():
        return by_op, by_short

    with tsv_path.open("r", encoding="utf-8") as handle:
        for line_no, raw_line in enumerate(handle, start=1):
            line = raw_line.strip()
            if not line or line.startswith("#"):
                continue
            cols = line.split("\t")
            if len(cols) < 5:
                continue
            c2s_op = int(cols[0])
            rec: Dict[str, object] = {
                "source": "p12_wire_schemas.tsv",
                "line": line_no,
                "registered_opcode": c2s_op,
                "registered_opcode_hex": f"0x{c2s_op:04X}",
                "system": cols[3],
                "short_name": cols[4],
            }
            by_op.setdefault(c2s_op, []).append(rec)
            by_short.setdefault(cols[4], []).append(rec)
    return by_op, by_short


def load_phase9_wire(
    java_path: Path,
) -> Tuple[Dict[int, List[Dict[str, object]]], Dict[str, List[Dict[str, object]]]]:
    """Parse Phase9Wire.java add(op, system, name, ...) registrations."""
    by_op: Dict[int, List[Dict[str, object]]] = {}
    by_short: Dict[str, List[Dict[str, object]]] = {}
    if not java_path.exists():
        return by_op, by_short

    for line_no, raw_line in enumerate(java_path.read_text(encoding="utf-8", errors="replace").splitlines(), start=1):
        match = _PHASE9_ADD_RE.search(raw_line)
        if not match:
            continue
        op = _parse_java_int(match.group(1))
        rec: Dict[str, object] = {
            "source": "Phase9Wire.java",
            "line": line_no,
            "registered_opcode": op,
            "registered_opcode_hex": f"0x{op:04X}",
            "system": match.group(2),
            "short_name": match.group(3),
        }
        by_op.setdefault(op, []).append(rec)
        by_short.setdefault(match.group(3), []).append(rec)
    return by_op, by_short


def collect_java_constants(java_root: Path) -> Dict[Tuple[str, str], int]:
    """Collect static final int constants across all Java files (including metadata tables) for constant folding."""
    constants: Dict[Tuple[str, str], int] = {}
    for java_file in sorted(java_root.rglob("*.java")):
        text = strip_java_comments(java_file.read_text(encoding="utf-8", errors="replace"))
        cls_name = java_file.stem
        for match in _CONST_DEF_RE.finditer(text):
            val = _parse_java_int(match.group(2))
            if 0 <= val <= 0xFFFF:
                constants[(cls_name, match.group(1))] = val
    return constants


def _add_ref(ref_graph: Dict[int, Set[str]], op: int, tag: str) -> None:
    if 0 <= op <= 0xFFFF:
        ref_graph.setdefault(op, set()).add(tag)


def _scan_java_file(
    java_file: Path,
    java_root: Path,
    constants: Dict[Tuple[str, str], int],
    name_to_op: Dict[str, int],
    ref_graph: Dict[int, Set[str]],
) -> None:
    rel = java_file.relative_to(java_root).as_posix()
    text = strip_java_comments(java_file.read_text(encoding="utf-8", errors="replace"))

    for m in _HEX_LITERAL_RE.finditer(text):
        _add_ref(ref_graph, int(m.group(1), 16), f"{rel}:hex")
    for m in _CASE_DEC_RE.finditer(text):
        _add_ref(ref_graph, int(m.group(1)), f"{rel}:case")
    for m in _CMP_DEC_RE.finditer(text):
        _add_ref(ref_graph, int(m.group(1) or m.group(2)), f"{rel}:cmp")
    for m in _REGISTER_DEC_RE.finditer(text):
        _add_ref(ref_graph, int(m.group(1)), f"{rel}:register")
    for m in _CONST_DEF_RE.finditer(text):
        _add_ref(ref_graph, _parse_java_int(m.group(2)), f"{rel}:const_def:{m.group(1)}")
    for m in _ID_OF_RE.finditer(text):
        if m.group(1) in name_to_op:
            _add_ref(ref_graph, name_to_op[m.group(1)], f"{rel}:idOf")
    for m in _HASH_OF1_RE.finditer(text):
        _add_ref(ref_graph, opcode_of(m.group(1)), f"{rel}:OpcodeHash.of")
    for m in _HASH_OF3_RE.finditer(text):
        full = f"Apple::Protocol::{m.group(1)}::{m.group(2)}::{m.group(3)}"
        _add_ref(ref_graph, opcode_of(full), f"{rel}:OpcodeHash.of3")
    for m in _HASH16_RE.finditer(text):
        _add_ref(ref_graph, opcode_hash16(m.group(1)), f"{rel}:OpcodeHash.hash16")

    _scan_folded_constants(java_file, rel, text, constants, ref_graph)


def _scan_folded_constants(
    java_file: Path,
    rel: str,
    text: str,
    constants: Dict[Tuple[str, str], int],
    ref_graph: Dict[int, Set[str]],
) -> None:
    static_imports: Set[Tuple[str, Optional[str]]] = set()
    for m in _STATIC_IMPORT_RE.finditer(text):
        static_imports.add((m.group(1), m.group(2)))

    in_handler_pkg = java_file.parent.name == "handler"
    tokens = set(re.findall(r"\b[A-Za-z_][A-Za-z0-9_]*\b", text))

    for (cls_name, const_name), val in constants.items():
        if const_name not in tokens:
            continue
        if f"{cls_name}.{const_name}" in text:
            _add_ref(ref_graph, val, f"{rel}:const_ref:{cls_name}.{const_name}")
        elif cls_name == "OpcodeCatalog" and in_handler_pkg:
            _add_ref(ref_graph, val, f"{rel}:const_ref:{const_name}")
        elif (cls_name, None) in static_imports or (cls_name, const_name) in static_imports:
            _add_ref(ref_graph, val, f"{rel}:static_import:{cls_name}.{const_name}")


def _system_matches(csv_system: str, reg_system: str) -> bool:
    norm_csv = csv_system.lower().removesuffix("system")
    norm_reg = reg_system.lower().removesuffix("system")
    return norm_csv == norm_reg or norm_reg in norm_csv or norm_csv in norm_reg


def _collect_registration_mismatches(
    c2s_entries: Sequence[OpcodeEntry],
    p12_by_short: Dict[str, List[Dict[str, object]]],
    p9_by_short: Dict[str, List[Dict[str, object]]],
) -> List[Dict[str, object]]:
    """Find all C2S entries whose short name is registered in p12/Phase9Wire under a different opcode."""
    mismatches: List[Dict[str, object]] = []
    for entry in c2s_entries:
        candidates = p12_by_short.get(entry.short_name, []) + p9_by_short.get(entry.short_name, [])
        diffs = [
            rec
            for rec in candidates
            if rec["registered_opcode"] != entry.opcode
            and _system_matches(entry.system, str(rec["system"]))
        ]
        if diffs:
            mismatches.append(
                {
                    "official_opcode": entry.opcode,
                    "official_opcode_hex": entry.opcode_hex,
                    "system": entry.system,
                    "short_name": entry.short_name,
                    "full_name": entry.name,
                    "minimal_frame_hex": build_minimal_frame_hex(entry.opcode),
                    "registrations": diffs,
                }
            )
    return mismatches


def _classify_ghosts(
    c2s_entries: Sequence[OpcodeEntry],
    ref_graph: Dict[int, Set[str]],
    p12_by_short: Dict[str, List[Dict[str, object]]],
    p9_by_short: Dict[str, List[Dict[str, object]]],
) -> Tuple[List[GhostEntry], Dict[str, List[GhostEntry]]]:
    ghosts: List[GhostEntry] = []
    tiers: Dict[str, List[GhostEntry]] = {
        "zero_ref_business": [],
        "mismatched_opcode": [],
        "devenv_debug": [],
    }

    for entry in c2s_entries:
        if entry.opcode in ref_graph:
            continue
        reg_hits = [
            rec
            for rec in (p12_by_short.get(entry.short_name, []) + p9_by_short.get(entry.short_name, []))
            if rec["registered_opcode"] != entry.opcode
            and _system_matches(entry.system, str(rec["system"]))
        ]
        if entry.system == "DevEnvSystem":
            tier = "devenv_debug"
        elif reg_hits:
            tier = "mismatched_opcode"
        else:
            tier = "zero_ref_business"

        ghost = GhostEntry(
            tier=tier,
            opcode=entry.opcode,
            opcode_hex=entry.opcode_hex,
            system=entry.system,
            short_name=entry.short_name,
            full_name=entry.name,
            status=entry.status,
            minimal_frame_hex=build_minimal_frame_hex(entry.opcode),
            mismatched_registrations=reg_hits,
        )
        ghosts.append(ghost)
        tiers[tier].append(ghost)

    return ghosts, tiers


def run_audit(repo_root: Path) -> Dict[str, object]:
    """Run full C2S routing reference graph build and 3-tier ghost opcode audit."""
    main_dir = repo_root / "server-source" / "src" / "main"
    csv_path = main_dir / "resources" / "opcodes.csv"
    p12_path = main_dir / "resources" / "p12_wire_schemas.tsv"
    java_root = main_dir / "java" / "org" / "jfzr"
    phase9_path = java_root / "protocol" / "Phase9Wire.java"

    _, c2s_entries, name_to_op, baseline = load_opcodes_csv(csv_path)
    p12_by_op, p12_by_short = load_p12_schemas(p12_path)
    _, p9_by_short = load_phase9_wire(phase9_path)

    constants = collect_java_constants(java_root)
    ref_graph: Dict[int, Set[str]] = {}
    for op in p12_by_op:
        _add_ref(ref_graph, op, "p12_wire_schemas.tsv")

    scanned_java_files = 0
    excluded_seen: List[str] = []
    for java_file in sorted(java_root.rglob("*.java")):
        if java_file.name in EXCLUDED_METADATA_FILES:
            excluded_seen.append(java_file.relative_to(java_root).as_posix())
            continue
        scanned_java_files += 1
        _scan_java_file(java_file, java_root, constants, name_to_op, ref_graph)

    ghosts, tiers = _classify_ghosts(c2s_entries, ref_graph, p12_by_short, p9_by_short)
    reg_mismatches = _collect_registration_mismatches(c2s_entries, p12_by_short, p9_by_short)
    routed_count = len(c2s_entries) - len(ghosts)

    return {
        "baseline": baseline,
        "scan_scope": {
            "scanned_java_files": scanned_java_files,
            "excluded_metadata_files": sorted(excluded_seen),
            "p12_unique_c2s_opcodes": len(p12_by_op),
            "total_consumed_16bit_ids": len(ref_graph),
        },
        "summary": {
            "c2s_total": len(c2s_entries),
            "routed_c2s": routed_count,
            "ghost_total": len(ghosts),
            "coverage_pct": round(routed_count * 100.0 / len(c2s_entries), 2) if c2s_entries else 0.0,
            "tier_counts": {k: len(v) for k, v in tiers.items()},
            "registration_mismatch_total": len(reg_mismatches),
        },
        "tiers": {k: [asdict(g) for g in v] for k, v in tiers.items()},
        "ghosts": [asdict(g) for g in ghosts],
        "registration_mismatches": reg_mismatches,
    }


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    default_root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(
        description="L103 全仓 C2S 路由引用图与三级幽灵指令分类审计器"
    )
    parser.add_argument("--repo-root", type=Path, default=default_root, help="仓库根目录路径")
    parser.add_argument("--json-out", type=Path, default=None, help="输出 JSON 审计结果路径")
    parser.add_argument("--md-out", type=Path, default=None, help="输出 Markdown 审计报告路径")
    parser.add_argument("--template", type=Path, default=None, help="自定义 Markdown 报告模板路径")
    parser.add_argument(
        "--fail-on-ghosts",
        action="store_true",
        help="若检出任何幽灵 C2S 指令则返回非零退出码（用于 CI 门禁）",
    )
    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    result = run_audit(args.repo_root)

    if args.json_out is not None:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        args.json_out.write_text(
            json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )

    if args.md_out is not None:
        args.md_out.parent.mkdir(parents=True, exist_ok=True)
        args.md_out.write_text(
            render_markdown_report(result, args.template), encoding="utf-8"
        )

    summary = result["summary"]
    print(
        f"[L103] C2S={summary['c2s_total']} routed={summary['routed_c2s']} "
        f"ghosts={summary['ghost_total']} "
        f"(zero_ref={summary['tier_counts']['zero_ref_business']}, "
        f"mismatched={summary['tier_counts']['mismatched_opcode']}, "
        f"devenv={summary['tier_counts']['devenv_debug']}) "
        f"coverage={summary['coverage_pct']:.2f}%"
    )
    if args.fail_on_ghosts and summary["ghost_total"] > 0:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
