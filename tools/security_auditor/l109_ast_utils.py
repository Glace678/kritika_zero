# 【模块职责】提供 L109 经济安全审计规则共用的 Java AST 加载、单趟方法索引与结构化告警构造能力。
# 【上游入口与下游输出】只读复用 tools/readability_ast.py 的 grammar("java")，供 l109_ac001/005/006 与入口引擎调用。
# 【线程模型与不变量】无全局可变业务状态，仅缓存只读解析器与规则元数据；缺失 tree-sitter 依赖时显式报错不静默跳过。
# 【安全修改指南】不得修改 tools/readability_ast.py 或创建 __init__.py，所有变更保持纯静态只读解析。

from __future__ import annotations

from dataclasses import dataclass, field
import functools
import importlib.util
import json
import re
import sys
from pathlib import Path
from typing import Any

AUDITOR_DIR = Path(__file__).resolve().parent
TOOLS_DIR = AUDITOR_DIR.parent
RULES_JSON_PATH = AUDITOR_DIR / "l109_rules_pr1480.json"
CAMEL_SPLIT_RE = re.compile(r"([a-z0-9])([A-Z])")
CONTAINER_TYPES = {
    "program",
    "class_declaration",
    "class_body",
    "interface_declaration",
    "interface_body",
    "enum_declaration",
    "enum_body",
    "enum_body_declarations",
    "record_declaration",
    "annotation_type_declaration",
    "annotation_type_body",
}


@dataclass
class MethodContext:
    node: Any
    body: Any
    name: str
    visibility: str
    params: list[tuple[str, str]]
    local_types: dict[str, str] = field(default_factory=dict)
    local_inits: dict[str, Any] = field(default_factory=dict)
    binary_exprs: list[Any] = field(default_factory=list)
    assign_exprs: list[Any] = field(default_factory=list)
    if_stmts: list[Any] = field(default_factory=list)
    invocations: list[Any] = field(default_factory=list)
    casts: list[Any] = field(default_factory=list)
    string_exprs: list[Any] = field(default_factory=list)


@functools.cache
def load_rules_metadata() -> dict[str, Any]:
    with RULES_JSON_PATH.open("r", encoding="utf-8") as handle:
        return json.load(handle)


@functools.cache
def rules_by_id() -> dict[str, dict[str, Any]]:
    data = load_rules_metadata()
    return {rule["id"]: rule for rule in data["rules"]}


@functools.cache
def load_java_parser(require_tree_sitter: bool = True):
    tools_str = str(TOOLS_DIR)
    if tools_str not in sys.path:
        sys.path.insert(0, tools_str)
    try:
        import readability_ast
    except ModuleNotFoundError as exc:
        if not require_tree_sitter:
            return None
        raise RuntimeError(
            "Missing tree-sitter dependency required by L109 AST auditor "
            f"({exc}). Install pinned dependencies first: "
            "pip install -r tools/readability-requirements.txt"
        ) from exc
    try:
        return readability_ast.grammar("java")
    except ModuleNotFoundError as exc:
        if not require_tree_sitter:
            return None
        raise RuntimeError(
            "Missing tree-sitter-java grammar required by L109 AST auditor "
            f"({exc}). Install pinned dependencies first: "
            "pip install -r tools/readability-requirements.txt"
        ) from exc


def _load_fallback_parser():
    if "l109_ast_fallback" in sys.modules:
        return sys.modules["l109_ast_fallback"]
    path = AUDITOR_DIR / "l109_ast_fallback.py"
    spec = importlib.util.spec_from_file_location("l109_ast_fallback", path)
    if spec is None or spec.loader is None:
        raise ImportError(f"Unable to load L109 fallback parser: {path}")
    mod = importlib.util.module_from_spec(spec)
    sys.modules["l109_ast_fallback"] = mod
    spec.loader.exec_module(mod)
    return mod


def parse_java_root(source_bytes: bytes, require_tree_sitter: bool = False):
    parser = load_java_parser(require_tree_sitter=require_tree_sitter)
    if parser is not None:
        return parser.parse(source_bytes).root_node
    return _load_fallback_parser().parse_java_fallback(source_bytes)


def to_snake(name: str) -> str:
    return CAMEL_SPLIT_RE.sub(r"\1_\2", name).lower()


def node_text(node, source_bytes: bytes) -> str:
    return source_bytes[node.start_byte : node.end_byte].decode("utf-8", errors="replace")


def line_span(node) -> tuple[int, int]:
    return node.start_point.row + 1, node.end_point.row + 1


def snippet_for_span(source_lines: list[str], start_line: int, end_line: int) -> str:
    lo = max(1, start_line)
    hi = min(len(source_lines), max(start_line, end_line))
    lines = [source_lines[idx - 1].rstrip() for idx in range(lo, min(hi, lo + 4) + 1)]
    return "\n".join(lines).strip()


def walk_named(root):
    stack = [root]
    while stack:
        current = stack.pop()
        yield current
        children = current.named_children
        for idx in range(len(children) - 1, -1, -1):
            stack.append(children[idx])


def extract_methods(root_node) -> list:
    methods: list = []
    stack = [root_node]
    while stack:
        cur = stack.pop()
        ctype = cur.type
        if ctype in {"method_declaration", "constructor_declaration"}:
            methods.append(cur)
            continue
        if ctype in CONTAINER_TYPES:
            children = cur.named_children
            for idx in range(len(children) - 1, -1, -1):
                stack.append(children[idx])
    return methods


def method_name(method_node, source_bytes: bytes) -> str:
    name_node = method_node.child_by_field_name("name")
    return node_text(name_node, source_bytes) if name_node is not None else "<anonymous>"


def _modifier_visibility(mod_node, source_bytes: bytes) -> str | None:
    tokens = set(node_text(mod_node, source_bytes).split())
    for level in ("public", "protected", "private"):
        if level in tokens:
            return level
    return None


def method_visibility(method_node, source_bytes: bytes) -> str:
    for child in method_node.named_children:
        if child.type == "modifiers":
            found = _modifier_visibility(child, source_bytes)
            if found is not None:
                return found
    return "package"


def method_params(method_node, source_bytes: bytes) -> list[tuple[str, str]]:
    params_node = method_node.child_by_field_name("parameters")
    if params_node is None:
        return []
    result: list[tuple[str, str]] = []
    for child in params_node.named_children:
        if child.type not in {"formal_parameter", "spread_parameter"}:
            continue
        type_node = child.child_by_field_name("type")
        name_node = child.child_by_field_name("name")
        if type_node is None or name_node is None:
            continue
        param_type = node_text(type_node, source_bytes).strip()
        if child.type == "spread_parameter":
            param_type = f"{param_type}[]"
        result.append((param_type, node_text(name_node, source_bytes).strip()))
    return result


def build_method_contexts(root_node, source_bytes: bytes) -> list[MethodContext]:
    contexts: list[MethodContext] = []
    for method in extract_methods(root_node):
        body = method.child_by_field_name("body")
        if body is None:
            continue
        params = method_params(method, source_bytes)
        ctx = MethodContext(
            node=method,
            body=body,
            name=method_name(method, source_bytes),
            visibility=method_visibility(method, source_bytes),
            params=params,
            local_types={pname: ptype for ptype, pname in params},
        )
        _index_method_body(ctx, source_bytes)
        contexts.append(ctx)
    return contexts


def _index_local_decl(node, ctx: MethodContext, source_bytes: bytes) -> None:
    type_node = node.child_by_field_name("type")
    if type_node is None:
        return
    declared_type = node_text(type_node, source_bytes).strip()
    for child in node.named_children:
        if child.type != "variable_declarator":
            continue
        name_node = child.child_by_field_name("name")
        if name_node is None:
            continue
        var_name = node_text(name_node, source_bytes).strip()
        ctx.local_types[var_name] = declared_type
        val_node = child.child_by_field_name("value")
        if val_node is not None:
            ctx.local_inits[var_name] = val_node


def _record_body_node(node, ctx: MethodContext, source_bytes: bytes) -> None:
    ntype = node.type
    if ntype == "local_variable_declaration":
        _index_local_decl(node, ctx, source_bytes)
        return
    if ntype == "binary_expression":
        ctx.binary_exprs.append(node)
        if node.parent is None or node.parent.type != "binary_expression":
            ctx.string_exprs.append(node)
        return
    if ntype == "assignment_expression":
        ctx.assign_exprs.append(node)
    elif ntype == "if_statement":
        ctx.if_stmts.append(node)
    elif ntype == "method_invocation":
        ctx.invocations.append(node)
    elif ntype == "cast_expression":
        ctx.casts.append(node)
    elif ntype in {"string_literal", "text_block"} and (
        node.parent is None or node.parent.type != "binary_expression"
    ):
        ctx.string_exprs.append(node)


def _index_method_body(ctx: MethodContext, source_bytes: bytes) -> None:
    for node in walk_named(ctx.body):
        _record_body_node(node, ctx, source_bytes)


def unquote_java_string(raw: str) -> str:
    if raw.startswith('"""') and raw.endswith('"""') and len(raw) >= 6:
        return raw[3:-3]
    if raw.startswith('"') and raw.endswith('"') and len(raw) >= 2:
        return raw[1:-1]
    return raw


def extract_string_expr(node, source_bytes: bytes, local_inits: dict[str, Any] | None = None) -> str | None:
    if node is None:
        return None
    ntype = node.type
    if ntype in {"string_literal", "text_block"}:
        return unquote_java_string(node_text(node, source_bytes))
    if ntype == "parenthesized_expression" and node.named_children:
        return extract_string_expr(node.named_children[0], source_bytes, local_inits)
    if ntype == "identifier" and local_inits is not None:
        init_node = local_inits.get(node_text(node, source_bytes).strip())
        if init_node is not None:
            return extract_string_expr(init_node, source_bytes, None)
        return None
    if ntype == "binary_expression":
        op = node.child_by_field_name("operator")
        if op is None or node_text(op, source_bytes) != "+":
            return None
        left = extract_string_expr(node.child_by_field_name("left"), source_bytes, local_inits)
        right = extract_string_expr(node.child_by_field_name("right"), source_bytes, local_inits)
        if left is None and right is None:
            return None
        return (left or " ") + (right or " ")
    return None


def is_string_expression(node, source_bytes: bytes, local_types: dict[str, str]) -> bool:
    if node is None:
        return False
    ntype = node.type
    if ntype in {"string_literal", "text_block"}:
        return True
    if ntype == "identifier":
        return local_types.get(node_text(node, source_bytes).strip()) == "String"
    if ntype == "parenthesized_expression" and node.named_children:
        return is_string_expression(node.named_children[0], source_bytes, local_types)
    if ntype == "binary_expression":
        op = node.child_by_field_name("operator")
        if op is not None and node_text(op, source_bytes) == "+":
            left = node.child_by_field_name("left")
            right = node.child_by_field_name("right")
            return is_string_expression(left, source_bytes, local_types) or is_string_expression(
                right, source_bytes, local_types
            )
    return False


def has_ancestor_type(node, target_types: set[str], stop_node=None) -> bool:
    cur = node.parent
    while cur is not None and cur != stop_node:
        if cur.type in target_types:
            return True
        cur = cur.parent
    return False


def make_finding(
    *,
    rule_id: str,
    file_path: str,
    start_line: int,
    end_line: int,
    method: str,
    visibility: str,
    snippet: str,
    rationale: str,
    severity_override: str | None = None,
) -> dict[str, Any]:
    meta = rules_by_id()[rule_id]
    vis_map = meta.get("severity_by_visibility", {})
    severity = severity_override or vis_map.get(visibility, meta["default_severity"])
    return {
        "rule_id": rule_id,
        "rule_name": meta["name"],
        "severity": severity,
        "cwe": meta["cwe"],
        "category": meta["category"],
        "file_path": file_path,
        "start_line": start_line,
        "end_line": end_line,
        "method_name": method,
        "visibility": visibility,
        "snippet": snippet,
        "rationale": rationale,
        "remediation": meta["remediation"],
    }
