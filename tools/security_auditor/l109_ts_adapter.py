# 【模块职责】只读延迟复用 tools/readability_ast.grammar("java")，将语法树归一为 FileIR。
# 【上游入口与下游输出】由 l109_java_anticheat_lint 在 auto/tree_sitter 模式下调用；输出 FileIR。
# 【线程模型与不变量】仅函数内延迟导入 tree_sitter，绝不修改 readability_ast.py 或源码文件。
# 【安全修改指南】保持与 l109_ir.parse_java_python 相同的 MethodIR/StatementIR 契约。
"""Lazy read-only Tree-sitter Java adapter normalizing ASTs into unified FileIR."""

from __future__ import annotations

from pathlib import Path
import sys
from typing import Any

from l109_ir import (
    FileIR,
    MethodIR,
    ParamIR,
    StatementIR,
    _extract_statements,
    build_line_offsets,
    tokenize_java,
)


class TreeSitterUnavailableError(RuntimeError):
    """Raised when tree_sitter or tools/readability_ast cannot be imported."""


def load_tree_sitter_java() -> Any:
    tools_dir = str(Path(__file__).resolve().parent.parent)
    if tools_dir not in sys.path:
        sys.path.insert(0, tools_dir)
    try:
        import readability_ast  # type: ignore[import-not-found]
        return readability_ast.grammar("java")
    except (ImportError, ModuleNotFoundError, AttributeError) as exc:
        raise TreeSitterUnavailableError(
            "tree_sitter 引擎不可用：未能加载 tools/readability_ast.grammar('java') "
            f"({exc})。请安装 tools/readability-requirements.txt 或使用 --engine auto。"
        ) from exc


def _node_text(node: Any, source_bytes: bytes) -> str:
    return source_bytes[node.start_byte : node.end_byte].decode("utf-8", errors="replace")


def _collect_modifier_child(
    mod: Any,
    source_bytes: bytes,
    annotations: list[str],
    modifiers: list[str],
) -> None:
    if mod.type in ("marker_annotation", "annotation"):
        name_node = mod.child_by_field_name("name")
        if name_node is not None:
            annotations.append(_node_text(name_node, source_bytes).split(".")[-1])
        return
    if mod.is_named is False:
        modifiers.append(_node_text(mod, source_bytes))


def _extract_annotations_and_modifiers(
    node: Any,
    source_bytes: bytes,
) -> tuple[tuple[str, ...], tuple[str, ...]]:
    annotations: list[str] = []
    modifiers: list[str] = []
    for child in node.children:
        if child.type != "modifiers":
            continue
        for mod in child.children:
            _collect_modifier_child(mod, source_bytes, annotations, modifiers)
    return tuple(annotations), tuple(modifiers)


def _extract_ts_params(node: Any, source_bytes: bytes) -> tuple[ParamIR, ...]:
    params_node = node.child_by_field_name("parameters")
    if params_node is None:
        return ()
    params: list[ParamIR] = []
    for child in params_node.named_children:
        if child.type not in ("formal_parameter", "spread_parameter"):
            continue
        type_node = child.child_by_field_name("type")
        name_node = child.child_by_field_name("name")
        if name_node is None and child.named_children:
            name_node = child.named_children[-1]
        if type_node is None or name_node is None:
            continue
        params.append(
            ParamIR(
                type_name=_node_text(type_node, source_bytes),
                name=_node_text(name_node, source_bytes),
                line=name_node.start_point.row + 1,
                column=name_node.start_point.column + 1,
            )
        )
    return tuple(params)


def _build_ts_statements(
    body_node: Any,
    source_bytes: bytes,
    lines: list[str],
    offsets: list[int],
) -> list[StatementIR]:
    if body_node is None:
        return []
    body_text = _node_text(body_node, source_bytes)
    base_offset = offsets[body_node.start_point.row] + body_node.start_point.column
    tokens = tokenize_java(body_text, base_offset=base_offset)
    if len(tokens) >= 2 and tokens[0][1] == "{" and tokens[-1][1] == "}":
        tokens = tokens[1:-1]
    return _extract_statements(tokens, lines, offsets)


def _walk_ts(
    node: Any,
    class_name: str,
    source_bytes: bytes,
    lines: list[str],
    offsets: list[int],
    methods: list[MethodIR],
) -> None:
    node_type = node.type
    if node_type in (
        "class_declaration",
        "interface_declaration",
        "enum_declaration",
        "record_declaration",
    ):
        name_node = node.child_by_field_name("name")
        next_class = _node_text(name_node, source_bytes) if name_node is not None else class_name
        for child in node.named_children:
            _walk_ts(child, next_class, source_bytes, lines, offsets, methods)
        return
    if node_type in ("method_declaration", "constructor_declaration"):
        name_node = node.child_by_field_name("name")
        body_node = node.child_by_field_name("body")
        if name_node is not None and body_node is not None:
            ret_node = node.child_by_field_name("type")
            ret_type = _node_text(ret_node, source_bytes) if ret_node is not None else class_name
            annotations, modifiers = _extract_annotations_and_modifiers(node, source_bytes)
            params = _extract_ts_params(node, source_bytes)
            stmts = _build_ts_statements(body_node, source_bytes, lines, offsets)
            methods.append(
                MethodIR(
                    class_name=class_name,
                    name=_node_text(name_node, source_bytes),
                    return_type=ret_type,
                    modifiers=modifiers,
                    annotations=annotations,
                    params=params,
                    start_line=name_node.start_point.row + 1,
                    start_column=name_node.start_point.column + 1,
                    end_line=node.end_point.row + 1,
                    statements=stmts,
                )
            )
        return
    for child in node.named_children:
        _walk_ts(child, class_name, source_bytes, lines, offsets, methods)


def parse_java_tree_sitter(source: str, rel_path: str, parser: Any) -> FileIR:
    source_bytes = source.encode("utf-8")
    tree = parser.parse(source_bytes)
    lines = source.splitlines()
    offsets = build_line_offsets(source)
    methods: list[MethodIR] = []
    _walk_ts(tree.root_node, "<top>", source_bytes, lines, offsets, methods)
    return FileIR(
        path=rel_path,
        engine="tree_sitter",
        line_count=len(lines),
        methods=methods,
    )
