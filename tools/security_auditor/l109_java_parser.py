# 【模块职责】解析 Java 源码为类与方法结构，优先只读复用 readability_ast 的 tree-sitter，缺省自动回退纯 Python 解析器。
# 【上游入口与下游输出】由 l109_rules_auth_combat 调用；输出 ParsedFile、ClassInfo、MethodInfo 供 AC-002/AC-003 规则分析。
# 【线程模型与不变量】纯函数无全局可变状态（仅缓存只读 grammar）；绝不执行 javac 或被审计代码。
# 【安全修改指南】保持与 tools/readability_ast.py 只读兼容，不修改任何存量工具文件；变更后运行 l109_test_auth_combat_rules.py。
from __future__ import annotations

import dataclasses
import functools
import re
import sys
from pathlib import Path
from typing import List, Optional, Tuple


@dataclasses.dataclass(frozen=True)
class MethodInfo:
    class_name: str
    name: str
    modifiers: Tuple[str, ...]
    params_text: str
    param_types: Tuple[str, ...]
    start_line: int
    end_line: int
    body_start_line: int
    body_text: str
    signature_text: str

    @property
    def is_public(self) -> bool:
        return "public" in self.modifiers

    @property
    def is_private(self) -> bool:
        return "private" in self.modifiers

    @property
    def is_protected(self) -> bool:
        return "protected" in self.modifiers

    @property
    def is_package_private(self) -> bool:
        return not (self.is_public or self.is_private or self.is_protected)

    @property
    def is_static(self) -> bool:
        return "static" in self.modifiers


@dataclasses.dataclass(frozen=True)
class ClassInfo:
    name: str
    modifiers: Tuple[str, ...]
    start_line: int
    end_line: int
    methods: Tuple[MethodInfo, ...]


@dataclasses.dataclass(frozen=True)
class ParsedFile:
    path: str
    package: str
    backend: str
    lines: Tuple[str, ...]
    classes: Tuple[ClassInfo, ...]
    methods: Tuple[MethodInfo, ...]


_PACKAGE_RE = re.compile(r"^\s*package\s+([A-Za-z0-9_.]+)\s*;", re.MULTILINE)
_CLASS_RE = re.compile(
    r"\b(?P<mods>(?:(?:public|private|protected|static|final|abstract|sealed|non-sealed)\s+)*)"
    r"(?:class|interface|enum|record)\s+(?P<name>[A-Za-z_][A-Za-z0-9_]*)\b"
)
_METHOD_RE = re.compile(
    r"(?P<mods>(?:(?:public|private|protected|static|final|abstract|synchronized|native|default)\s+)*)"
    r"(?:<[^>{};]+>\s+)?"
    r"(?P<ret>[A-Za-z_][A-Za-z0-9_$.<>, ?\[\]]+?)\s+"
    r"(?P<name>[A-Za-z_][A-Za-z0-9_]*)\s*"
    r"\((?P<params>[^()]*)\)\s*"
    r"(?:throws\s+[A-Za-z0-9_.,\s]+)?\{"
)
_CONTROL_KEYWORDS = frozenset(
    {"if", "for", "while", "switch", "catch", "try", "else", "do", "synchronized", "return", "new"}
)


@functools.lru_cache(maxsize=1)
def _try_load_tree_sitter_java():
    tools_dir = str(Path(__file__).resolve().parent.parent)
    if tools_dir not in sys.path:
        sys.path.insert(0, tools_dir)
    try:
        import readability_ast  # type: ignore

        return readability_ast.grammar("java")
    except Exception:
        return None


def _extract_param_types(params_text: str) -> Tuple[str, ...]:
    if not params_text.strip():
        return ()
    types: List[str] = []
    depth = 0
    current: List[str] = []
    for ch in params_text:
        if ch == "<":
            depth += 1
        elif ch == ">" and depth > 0:
            depth -= 1
        elif ch == "," and depth == 0:
            types.append("".join(current))
            current = []
            continue
        current.append(ch)
    if current:
        types.append("".join(current))
    result: List[str] = []
    for item in types:
        cleaned = re.sub(r"@\w+(?:\([^)]*\))?\s*", "", item).strip()
        cleaned = re.sub(r"\bfinal\s+", "", cleaned).strip()
        parts = cleaned.rsplit(None, 1)
        if len(parts) == 2:
            raw_type = parts[0].replace("...", "").strip()
            simple = raw_type.split("<", 1)[0].rsplit(".", 1)[-1].strip()
            result.append(simple)
    return tuple(result)


_COMMENT_OR_STRING_RE = re.compile(
    r"//[^\n]*|/\*[\s\S]*?\*/|\"(?:\\.|[^\"\\])*\"|'(?:\\.|[^'\\])*'"
)


def _blank_match(match: re.Match[str]) -> str:
    text = match.group(0)
    if text[0] in ('"', "'"):
        inner = re.sub(r"[^\n]", " ", text[1:-1])
        return text[0] + inner + text[-1]
    return re.sub(r"[^\n]", " ", text)


def strip_java_comments_and_strings(text: str) -> str:
    """Replace comments and string/char contents with spaces while preserving newlines and length."""
    return _COMMENT_OR_STRING_RE.sub(_blank_match, text)


def _find_matching_brace(masked: str, open_idx: int) -> int:
    depth = 0
    n = len(masked)
    i = open_idx
    while i < n:
        c = masked[i]
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return n - 1


def _line_of_offset(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


def _parse_with_tree_sitter(path: str, source_text: str, parser) -> ParsedFile:
    data = source_text.encode("utf-8")
    tree = parser.parse(data)
    lines = tuple(source_text.splitlines())
    pkg_match = _PACKAGE_RE.search(source_text)
    package = pkg_match.group(1) if pkg_match else ""
    classes: List[ClassInfo] = []
    all_methods: List[MethodInfo] = []

    def walk_class(node, class_name: str):
        body = node.child_by_field_name("body")
        if body is None:
            return
        class_methods: List[MethodInfo] = []
        for child in body.named_children:
            if child.type in ("class_declaration", "interface_declaration", "enum_declaration", "record_declaration"):
                nested_name_node = child.child_by_field_name("name")
                if nested_name_node is not None:
                    walk_class(child, data[nested_name_node.start_byte:nested_name_node.end_byte].decode("utf-8"))
            elif child.type == "method_declaration":
                method_info = _ts_node_to_method(child, class_name, data)
                if method_info is not None:
                    class_methods.append(method_info)
                    all_methods.append(method_info)
        mods = _ts_modifiers(node, data)
        classes.append(
            ClassInfo(
                name=class_name,
                modifiers=mods,
                start_line=node.start_point.row + 1,
                end_line=node.end_point.row + 1,
                methods=tuple(class_methods),
            )
        )

    for top in tree.root_node.named_children:
        if top.type in ("class_declaration", "interface_declaration", "enum_declaration", "record_declaration"):
            name_node = top.child_by_field_name("name")
            if name_node is not None:
                walk_class(top, data[name_node.start_byte:name_node.end_byte].decode("utf-8"))

    return ParsedFile(
        path=path,
        package=package,
        backend="tree_sitter",
        lines=lines,
        classes=tuple(classes),
        methods=tuple(all_methods),
    )


def _ts_modifiers(node, data: bytes) -> Tuple[str, ...]:
    for child in node.named_children:
        if child.type == "modifiers":
            raw = data[child.start_byte:child.end_byte].decode("utf-8")
            tokens = [t for t in raw.split() if not t.startswith("@")]
            return tuple(tokens)
    return ()


def _ts_node_to_method(node, class_name: str, data: bytes) -> Optional[MethodInfo]:
    name_node = node.child_by_field_name("name")
    body_node = node.child_by_field_name("body")
    params_node = node.child_by_field_name("parameters")
    if name_node is None or body_node is None:
        return None
    name = data[name_node.start_byte:name_node.end_byte].decode("utf-8")
    params_raw = ""
    if params_node is not None:
        params_raw = data[params_node.start_byte:params_node.end_byte].decode("utf-8").strip("()")
    sig = data[node.start_byte:body_node.start_byte].decode("utf-8").strip()
    body_text = data[body_node.start_byte:body_node.end_byte].decode("utf-8")
    return MethodInfo(
        class_name=class_name,
        name=name,
        modifiers=_ts_modifiers(node, data),
        params_text=params_raw,
        param_types=_extract_param_types(params_raw),
        start_line=node.start_point.row + 1,
        end_line=node.end_point.row + 1,
        body_start_line=body_node.start_point.row + 1,
        body_text=body_text,
        signature_text=sig,
    )


def _collect_class_spans(masked: str) -> List[Tuple[str, Tuple[str, ...], int, int, int]]:
    spans: List[Tuple[str, Tuple[str, ...], int, int, int]] = []
    for match in _CLASS_RE.finditer(masked):
        open_brace = masked.find("{", match.end())
        if open_brace == -1:
            continue
        close_brace = _find_matching_brace(masked, open_brace)
        mods = tuple(match.group("mods").split())
        spans.append((match.group("name"), mods, match.start(), open_brace, close_brace))
    return spans


def _enclosing_class(offset: int, spans: List[Tuple[str, Tuple[str, ...], int, int, int]]) -> Optional[str]:
    best_name: Optional[str] = None
    best_len = 1 << 30
    for name, _mods, _start, open_b, close_b in spans:
        if open_b < offset < close_b:
            span_len = close_b - open_b
            if span_len < best_len:
                best_len = span_len
                best_name = name
    return best_name


_BRACE_RE = re.compile(r"[{}]")


def _brace_depth_at_offsets(masked: str, target_offsets: set[int]) -> dict[int, int]:
    """Compute brace depth only at requested offsets by visiting brace tokens only."""
    result: dict[int, int] = {}
    depth = 0
    for match in _BRACE_RE.finditer(masked):
        pos = match.start()
        if pos in target_offsets:
            result[pos] = depth
        if match.group(0) == "{":
            depth += 1
        elif depth > 0:
            depth -= 1
    return result


def _parse_with_fallback(path: str, source_text: str) -> ParsedFile:
    lines = tuple(source_text.splitlines())
    masked = strip_java_comments_and_strings(source_text)
    pkg_match = _PACKAGE_RE.search(masked)
    package = pkg_match.group(1) if pkg_match else ""
    spans = _collect_class_spans(masked)
    method_matches = [m for m in _METHOD_RE.finditer(masked) if m.group("name") not in _CONTROL_KEYWORDS]
    target_offsets = {open_b for _n, _m, _s, open_b, _c in spans} | {m.end() - 1 for m in method_matches}
    depths = _brace_depth_at_offsets(masked, target_offsets)
    class_depth_by_name = {name: depths.get(open_b, 0) + 1 for name, _m, _s, open_b, _c in spans}

    methods_by_class: dict[str, List[MethodInfo]] = {name: [] for name, *_ in spans}
    all_methods: List[MethodInfo] = []

    for match in method_matches:
        cls_name = _enclosing_class(match.start(), spans)
        if cls_name is None:
            continue
        open_brace = match.end() - 1
        if depths.get(open_brace, -2) != class_depth_by_name.get(cls_name, -1):
            continue
        close_brace = _find_matching_brace(masked, open_brace)
        sig = source_text[match.start():open_brace].strip()
        params_raw = source_text[match.start("params"):match.end("params")]
        info = MethodInfo(
            class_name=cls_name,
            name=match.group("name"),
            modifiers=tuple(match.group("mods").split()),
            params_text=params_raw,
            param_types=_extract_param_types(params_raw),
            start_line=_line_of_offset(source_text, match.start()),
            end_line=_line_of_offset(source_text, close_brace),
            body_start_line=_line_of_offset(source_text, open_brace),
            body_text=source_text[open_brace:close_brace + 1],
            signature_text=sig,
        )
        methods_by_class[cls_name].append(info)
        all_methods.append(info)

    classes = tuple(
        ClassInfo(
            name=name,
            modifiers=mods,
            start_line=_line_of_offset(source_text, start),
            end_line=_line_of_offset(source_text, close_b),
            methods=tuple(methods_by_class[name]),
        )
        for name, mods, start, _open_b, close_b in spans
    )
    return ParsedFile(
        path=path,
        package=package,
        backend="python_fallback",
        lines=lines,
        classes=classes,
        methods=tuple(all_methods),
    )


def parse_java_source(path: str, source_text: str, parser_backend: str = "auto") -> ParsedFile:
    """Parse Java source using tree-sitter (read-only via readability_ast) or pure-Python fallback."""
    if parser_backend not in ("auto", "tree_sitter", "fallback"):
        raise ValueError(f"Unsupported parser_backend: {parser_backend}")
    if parser_backend in ("auto", "tree_sitter"):
        ts_parser = _try_load_tree_sitter_java()
        if ts_parser is not None:
            return _parse_with_tree_sitter(path, source_text, ts_parser)
        if parser_backend == "tree_sitter":
            raise RuntimeError("tree_sitter backend requested but unavailable")
    return _parse_with_fallback(path, source_text)
