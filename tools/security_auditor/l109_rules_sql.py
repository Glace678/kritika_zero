# 【模块职责】基于 tree-sitter-java AST 的 AC-004 SQL 注入检测器，支持常量折叠、占位符与白名单识别。
# 【上游入口与下游输出】提供 scan_java_file/scan_directory/CLI 接口，输出结构化 JSON 与 SARIF 2.1.0 告警。
# 【线程模型与不变量】只读解析 Java 源码字节流，不修改任何业务源码，不加载或执行目标程序与数据库。
# 【安全修改指南】只读复用 tools/readability_ast.py，改动规则或折叠逻辑后须运行 l109_test_sql_rules.py 与全仓回归。
from __future__ import annotations

import argparse
import fnmatch
import json
import re
import sys
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

_THIS_DIR = Path(__file__).resolve().parent
_TOOLS_DIR = _THIS_DIR.parent
_DEFAULT_CONFIG_PATH = _THIS_DIR / "l109_rules_pr1463.json"

if str(_THIS_DIR) not in sys.path:
    sys.path.insert(0, str(_THIS_DIR))

from l109_sql_fallback import scan_java_source_fallback

_PARSER_CACHE: dict[str, Any] = {"initialized": False, "parser": None, "backend": "stdlib_fallback"}
_WARNED_FALLBACK = False

_SQL_KEYWORDS_RE = re.compile(
    r"\b(SELECT|INSERT|UPDATE|DELETE|PRAGMA|ALTER|CREATE|DROP|WITH|SAVEPOINT|RELEASE|ROLLBACK)\b",
    re.IGNORECASE,
)
_FAST_SINK_BYTES_RE = re.compile(
    rb"\b(?:prepareStatement|prepareCall|executeQuery|executeUpdate|execute|addBatch|AdminSupport)\b"
)
_FAST_SQL_BYTES_RE = re.compile(
    rb"\b(?:SELECT|INSERT|UPDATE|DELETE|PRAGMA|ALTER|CREATE|DROP|WITH|SAVEPOINT|RELEASE|ROLLBACK)\b",
    re.IGNORECASE,
)
_STREAM_PLACEHOLDER_RE = re.compile(
    r"\.map\s*\([^)]*->\s*\"\s*[\?,()\s]+\s*\"\s*\)\s*\.collect\s*\(\s*(?:java\.util\.stream\.)?Collectors\.joining\s*\(\s*\"[,\s]*\"\s*\)\s*\)"
)
_PRAGMA_RE = re.compile(r"^\s*PRAGMA\s+table_info\s*\(", re.IGNORECASE)
_SAVEPOINT_RE = re.compile(
    r"^\s*(?:SAVEPOINT|RELEASE\s+SAVEPOINT|ROLLBACK\s+TO\s+SAVEPOINT)\s+",
    re.IGNORECASE,
)
_VALUE_POS_BEFORE_RE = re.compile(
    r"(?:VALUES\s*\([^)]*|IN\s*\([^)]*|"
    r"(?:=|<>|!=|<=|>=|<|>|\+|-)\s*|"
    r"\b(?:LIKE|LIMIT|OFFSET)\s+)$",
    re.IGNORECASE,
)
_IDENT_POS_BEFORE_RE = re.compile(
    r"(?:\b(?:SELECT|FROM|JOIN|INTO|UPDATE|TABLE|WHERE|AND|OR|SET|ORDER\s+BY|GROUP\s+BY|ON|DELETE\s+FROM)\s+|,\s*)$",
    re.IGNORECASE,
)
_IDENT_POS_AFTER_RE = re.compile(
    r"^\s*(?:=|<>|!=|<=|>=|<|>|\b(?:IN|IS|FROM|WHERE|SET|JOIN|AS|ORDER|GROUP|LIMIT|AND|OR|NOT|LIKE)\b)",
    re.IGNORECASE,
)
_ALL_CAPS_RE = re.compile(r"^[A-Z][A-Z0-9_]+$")
_NUMERIC_TYPES = frozenset({"int", "long", "short", "byte", "Integer", "Long", "Short", "Byte"})
_BUILDER_TYPES = frozenset({"StringBuilder", "StringBuffer", "StringJoiner"})


@dataclass
class SqlPart:
    kind: str  # "const" or "dynamic"
    text: str
    root_var: str | None = None
    is_param: bool = False
    is_numeric: bool = False
    is_format_arg: bool = False
    line: int = 0


@dataclass
class SqlExpr:
    parts: list[SqlPart] = field(default_factory=list)
    is_dynamic: bool = False

    @staticmethod
    def const(text: str) -> "SqlExpr":
        return SqlExpr(parts=[SqlPart(kind="const", text=text)], is_dynamic=False)

    @property
    def has_dynamic(self) -> bool:
        return any(p.kind == "dynamic" for p in self.parts)

    @property
    def dynamic_parts(self) -> list[SqlPart]:
        return [p for p in self.parts if p.kind == "dynamic"]

    def concat(self, other: "SqlExpr") -> "SqlExpr":
        if not self.has_dynamic and not other.has_dynamic:
            left_txt = "".join(p.text for p in self.parts)
            right_txt = "".join(p.text for p in other.parts)
            return SqlExpr.const(left_txt + right_txt)
        merged: list[SqlPart] = []
        for part in (*self.parts, *other.parts):
            if part.kind == "const" and merged and merged[-1].kind == "const":
                merged[-1] = SqlPart(kind="const", text=merged[-1].text + part.text)
            else:
                merged.append(part)
        return SqlExpr(parts=merged, is_dynamic=True)

    def template_text(self) -> str:
        out: list[str] = []
        for idx, part in enumerate(self.parts):
            out.append(part.text if part.kind == "const" else f"<<DYN_{idx}>>")
        return "".join(out)


def load_config(config_path: str | Path | None = None) -> dict[str, Any]:
    path = Path(config_path) if config_path else _DEFAULT_CONFIG_PATH
    with path.open("r", encoding="utf-8") as fh:
        return json.load(fh)


def get_java_parser(force_backend: str | None = None) -> tuple[Any, str]:
    """Read-only reuse of tools/readability_ast.py grammar('java') with stdlib fallback."""
    global _WARNED_FALLBACK
    if force_backend == "stdlib_fallback":
        return None, "stdlib_fallback"
    if _PARSER_CACHE["initialized"]:
        return _PARSER_CACHE["parser"], _PARSER_CACHE["backend"]
    try:
        if str(_TOOLS_DIR) not in sys.path:
            sys.path.insert(0, str(_TOOLS_DIR))
        import readability_ast

        parser = readability_ast.grammar("java")
        _PARSER_CACHE.update({"initialized": True, "parser": parser, "backend": "tree_sitter"})
        return parser, "tree_sitter"
    except (ImportError, ModuleNotFoundError) as exc:
        if not _WARNED_FALLBACK:
            print(
                f"[AC-004] tree-sitter-java unavailable ({exc}). "
                "Install via 'pip install -r tools/readability-requirements.txt'. "
                "Using stdlib_fallback.",
                file=sys.stderr,
            )
            _WARNED_FALLBACK = True
        _PARSER_CACHE.update({"initialized": True, "parser": None, "backend": "stdlib_fallback"})
        return None, "stdlib_fallback"


def _node_text(node: Any, source: bytes) -> str:
    return source[node.start_byte : node.end_byte].decode("utf-8", errors="replace")


def _unquote_java_literal(raw: str) -> str:
    if raw.startswith('"""') and raw.endswith('"""') and len(raw) >= 6:
        inner = raw[3:-3]
        if inner.startswith("\r\n"):
            inner = inner[2:]
        elif inner.startswith("\n"):
            inner = inner[1:]
        return inner
    if (raw.startswith('"') and raw.endswith('"')) or (raw.startswith("'") and raw.endswith("'")):
        return raw[1:-1]
    return raw


def _simple_type_name(type_text: str) -> str:
    base = type_text.split("<", 1)[0].strip()
    base = base.replace("[]", "").strip()
    return base.split(".")[-1]


def _normalize_rel_path(path: str | Path) -> str:
    return str(path).replace("\\", "/").lstrip("./")


def _match_scope_policy(file_path: str, config: dict[str, Any]) -> str:
    """Returns 'scan', 'exclude', or 'downgrade'."""
    scope = config.get("scope_policy", {})
    mode = scope.get("mode", "exclude")
    globs = scope.get("excluded_globs", [])
    norm = _normalize_rel_path(file_path)
    matched = False
    for pattern in globs:
        pat = pattern.replace("\\", "/")
        if fnmatch.fnmatch(norm, pat) or fnmatch.fnmatch(norm, f"*/{pat}"):
            matched = True
            break
        if pat.endswith("/**"):
            prefix = pat[:-3]
            if norm.startswith(prefix + "/") or f"/{prefix}/" in norm:
                matched = True
                break
    if not matched:
        return "scan"
    if mode == "audit":
        return "downgrade"
    return "exclude"


class _JavaSqlAnalyzer:
    """Intraprocedural AST analyzer with constant folding and allowlist awareness."""

    def __init__(self, file_path: str, source: bytes, root: Any, config: dict[str, Any], downgrade_severity: str | None) -> None:
        self.file_path = file_path
        self.source = source
        self.root = root
        self.config = config
        self.downgrade_severity = downgrade_severity
        self.findings: list[dict[str, Any]] = []
        self.seen_sinks: set[tuple[int, int, str]] = set()

        self.single_arg_sinks = set(config.get("jdbc_sinks", {}).get("single_arg_sql", []))
        self.wrapper_sinks: dict[str, int] = dict(config.get("jdbc_sinks", {}).get("wrapper_sql_arg_index", {}))
        wrapper_methods = {k.split(".")[-1] for k in self.wrapper_sinks}
        self._sink_name_bytes = frozenset(m.encode("ascii") for m in (self.single_arg_sinks | wrapper_methods))
        self.stmt_types = {_simple_type_name(t) for t in config.get("jdbc_statement_types", [])}
        self.stmt_factories = set(config.get("jdbc_statement_factories", []))
        self.non_sql_types = {_simple_type_name(t) for t in config.get("non_sql_receiver_types", [])}
        self.non_sql_names = set(config.get("non_sql_receiver_names", []))
        self.allowlist_methods = set(config.get("allowlist_patterns", {}).get("method_names", ["contains", "containsKey"]))

    def text(self, node: Any) -> str:
        return _node_text(node, self.source)

    def analyze(self) -> list[dict[str, Any]]:
        self._walk_types(self.root, {}, {}, {})
        return self.findings

    def _walk_types(
        self,
        node: Any,
        outer_consts: dict[str, SqlExpr],
        outer_field_types: dict[str, str],
        outer_helpers: dict[str, Any],
    ) -> None:
        for child in node.named_children:
            if child.type in ("class_declaration", "interface_declaration", "enum_declaration", "record_declaration"):
                self._analyze_type(child, outer_consts, outer_field_types, outer_helpers)

    def _analyze_type(
        self,
        type_node: Any,
        outer_consts: dict[str, SqlExpr],
        outer_field_types: dict[str, str],
        outer_helpers: dict[str, Any],
    ) -> None:
        body = type_node.child_by_field_name("body")
        if body is None:
            return
        if not _FAST_SINK_BYTES_RE.search(self.source, body.start_byte, body.end_byte):
            return
        class_consts = dict(outer_consts)
        field_types = dict(outer_field_types)
        ctor_field_exprs: dict[str, SqlExpr] = {}
        method_nodes: list[Any] = []
        ctor_nodes: list[Any] = []
        nested_types: list[Any] = []

        members: list[Any] = []
        for member in body.named_children:
            if member.type == "enum_body_declarations":
                members.extend(member.named_children)
            else:
                members.append(member)

        for member in members:
            if member.type == "field_declaration":
                self._collect_field(member, class_consts, field_types)
            elif member.type == "constructor_declaration":
                ctor_nodes.append(member)
            elif member.type == "method_declaration":
                method_nodes.append(member)
            elif member.type in ("class_declaration", "interface_declaration", "enum_declaration", "record_declaration"):
                nested_types.append(member)

        helper_methods = dict(outer_helpers)
        for m in method_nodes:
            name_node = m.child_by_field_name("name")
            ret_node = m.child_by_field_name("type")
            if name_node is not None and ret_node is not None and _simple_type_name(self.text(ret_node)) == "String":
                helper_methods[self.text(name_node)] = m

        for ctor in ctor_nodes:
            self._collect_ctor_assignments(ctor, class_consts, field_types, helper_methods, ctor_field_exprs)

        for ctor in ctor_nodes:
            self._analyze_callable(ctor, class_consts, field_types, ctor_field_exprs, helper_methods)
        for method in method_nodes:
            self._analyze_callable(method, class_consts, field_types, ctor_field_exprs, helper_methods)
        for nested in nested_types:
            self._analyze_type(nested, class_consts, field_types, helper_methods)

    def _collect_field(self, field_node: Any, class_consts: dict[str, SqlExpr], field_types: dict[str, str]) -> None:
        mods_text = ""
        for child in field_node.named_children:
            if child.type == "modifiers":
                mods_text = self.text(child)
        type_node = field_node.child_by_field_name("type")
        type_name = _simple_type_name(self.text(type_node)) if type_node is not None else ""
        is_static_final = "static" in mods_text and "final" in mods_text

        for child in field_node.named_children:
            if child.type != "variable_declarator":
                continue
            name_node = child.child_by_field_name("name")
            if name_node is None:
                continue
            var_name = self.text(name_node)
            field_types[var_name] = type_name
            val_node = child.child_by_field_name("value")
            if is_static_final and val_node is not None:
                if type_name in ("String", *_NUMERIC_TYPES):
                    folded = self._fold_const_only(val_node, class_consts)
                    if folded is not None:
                        class_consts[var_name] = folded

    def _fold_const_only(self, node: Any, class_consts: dict[str, SqlExpr]) -> SqlExpr | None:
        if node.type in ("string_literal", "text_block", "character_literal"):
            return SqlExpr.const(_unquote_java_literal(self.text(node)))
        if node.type in ("decimal_integer_literal", "hex_integer_literal", "decimal_floating_point_literal"):
            return SqlExpr.const(self.text(node))
        if node.type == "parenthesized_expression" and node.named_children:
            return self._fold_const_only(node.named_children[0], class_consts)
        if node.type == "identifier":
            return class_consts.get(self.text(node))
        if node.type == "binary_expression":
            op = node.child_by_field_name("operator")
            if op is not None and self.text(op) == "+":
                left = self._fold_const_only(node.child_by_field_name("left"), class_consts)
                right = self._fold_const_only(node.child_by_field_name("right"), class_consts)
                if left is not None and right is not None:
                    return left.concat(right)
        return None

    def _collect_ctor_assignments(
        self,
        ctor_node: Any,
        class_consts: dict[str, SqlExpr],
        field_types: dict[str, str],
        helper_methods: dict[str, Any],
        ctor_field_exprs: dict[str, SqlExpr],
    ) -> None:
        body = ctor_node.child_by_field_name("body")
        if body is None:
            return
        ctx = self._make_method_ctx(ctor_node, class_consts, field_types, {}, helper_methods)
        self._walk_block_state(body, ctx, record_field_assignments=ctor_field_exprs, scan_sinks=False)

    def _make_method_ctx(
        self,
        callable_node: Any,
        class_consts: dict[str, SqlExpr],
        field_types: dict[str, str],
        ctor_field_exprs: dict[str, SqlExpr],
        helper_methods: dict[str, Any],
    ) -> dict[str, Any]:
        params: set[str] = set()
        var_types: dict[str, str] = dict(field_types)
        params_node = callable_node.child_by_field_name("parameters")
        if params_node is not None:
            for p in params_node.named_children:
                if p.type in ("formal_parameter", "spread_parameter"):
                    p_type = p.child_by_field_name("type")
                    p_name = p.child_by_field_name("name")
                    if p_name is None:
                        for sub in p.named_children:
                            if sub.type == "variable_declarator":
                                p_name = sub.child_by_field_name("name")
                    if p_name is not None:
                        pname = self.text(p_name)
                        params.add(pname)
                        if p_type is not None:
                            var_types[pname] = _simple_type_name(self.text(p_type))
        return {
            "params": params,
            "var_types": var_types,
            "local_exprs": {},
            "builder_exprs": {},
            "allowlisted": set(),
            "loop_vars": set(),
            "class_consts": class_consts,
            "ctor_field_exprs": ctor_field_exprs,
            "helper_methods": helper_methods,
            "helper_depth": 0,
        }

    def _analyze_callable(
        self,
        callable_node: Any,
        class_consts: dict[str, SqlExpr],
        field_types: dict[str, str],
        ctor_field_exprs: dict[str, SqlExpr],
        helper_methods: dict[str, Any],
    ) -> None:
        body = callable_node.child_by_field_name("body")
        if body is None:
            return
        if not _FAST_SINK_BYTES_RE.search(self.source, body.start_byte, body.end_byte):
            return
        ctx = self._make_method_ctx(callable_node, class_consts, field_types, ctor_field_exprs, helper_methods)
        self._walk_block_state(body, ctx, record_field_assignments=None, scan_sinks=True)

    def _walk_block_state(
        self,
        node: Any,
        ctx: dict[str, Any],
        record_field_assignments: dict[str, SqlExpr] | None,
        scan_sinks: bool,
    ) -> None:
        ntype = node.type

        if ntype == "local_variable_declaration":
            self._handle_local_decl(node, ctx)
            if scan_sinks:
                self._scan_expr_for_sinks(node, ctx)
            return

        if ntype == "resource":
            self._handle_resource_decl(node, ctx)
            if scan_sinks:
                self._scan_expr_for_sinks(node, ctx)
            return

        if ntype == "expression_statement":
            expr = node.named_children[0] if node.named_children else None
            if expr is not None:
                self._handle_expression_stmt(expr, ctx, record_field_assignments)
                if scan_sinks:
                    self._scan_expr_for_sinks(expr, ctx)
            return

        if ntype == "if_statement":
            self._handle_if_statement(node, ctx, record_field_assignments, scan_sinks)
            return

        if ntype in ("for_statement", "enhanced_for_statement"):
            self._handle_for_statement(node, ctx, record_field_assignments, scan_sinks)
            return

        if ntype == "switch_expression" or ntype == "switch_statement":
            if scan_sinks:
                self._scan_expr_for_sinks(node, ctx)
            return

        if ntype in ("class_declaration", "lambda_expression"):
            # Do not leak inner class/lambda state into outer method; scan sinks inside lambdas.
            if ntype == "lambda_expression" and scan_sinks:
                self._scan_expr_for_sinks(node, ctx)
            return

        for child in node.named_children:
            self._walk_block_state(child, ctx, record_field_assignments, scan_sinks)

    def _handle_local_decl(self, decl_node: Any, ctx: dict[str, Any]) -> None:
        type_node = decl_node.child_by_field_name("type")
        raw_type = _simple_type_name(self.text(type_node)) if type_node is not None else ""
        for child in decl_node.named_children:
            if child.type != "variable_declarator":
                continue
            name_node = child.child_by_field_name("name")
            if name_node is None:
                continue
            var_name = self.text(name_node)
            val_node = child.child_by_field_name("value")
            inferred_type = self._infer_var_type(raw_type, val_node)
            if inferred_type:
                ctx["var_types"][var_name] = inferred_type
            if val_node is not None:
                if inferred_type in _BUILDER_TYPES or self._is_builder_init(val_node):
                    ctx["builder_exprs"][var_name] = self._fold_builder_init(val_node, ctx)
                elif inferred_type in ("String", "var", ""):
                    ctx["local_exprs"][var_name] = self._fold_expr(val_node, ctx)

    def _handle_resource_decl(self, res_node: Any, ctx: dict[str, Any]) -> None:
        type_node = res_node.child_by_field_name("type")
        name_node = res_node.child_by_field_name("name")
        val_node = res_node.child_by_field_name("value")
        if name_node is None:
            return
        var_name = self.text(name_node)
        raw_type = _simple_type_name(self.text(type_node)) if type_node is not None else ""
        inferred = self._infer_var_type(raw_type, val_node)
        if inferred:
            ctx["var_types"][var_name] = inferred

    def _infer_var_type(self, declared: str, val_node: Any) -> str:
        if declared and declared != "var":
            return declared
        if val_node is None:
            return declared
        if val_node.type == "object_creation_expression":
            tnode = val_node.child_by_field_name("type")
            if tnode is not None:
                return _simple_type_name(self.text(tnode))
        if val_node.type == "method_invocation":
            mname = val_node.child_by_field_name("name")
            if mname is not None:
                m = self.text(mname)
                if m in self.stmt_factories:
                    return "Statement" if m == "createStatement" else "PreparedStatement"
                if m in ("append", "add"):
                    obj = val_node.child_by_field_name("object")
                    if obj is not None:
                        return self._infer_var_type("var", obj)
        return declared

    def _is_builder_init(self, node: Any) -> bool:
        if node.type == "object_creation_expression":
            tnode = node.child_by_field_name("type")
            return tnode is not None and _simple_type_name(self.text(tnode)) in _BUILDER_TYPES
        if node.type == "method_invocation":
            obj = node.child_by_field_name("object")
            return obj is not None and self._is_builder_init(obj)
        return False

    def _fold_builder_init(self, node: Any, ctx: dict[str, Any]) -> SqlExpr:
        if node.type == "object_creation_expression":
            tnode = node.child_by_field_name("type")
            tname = _simple_type_name(self.text(tnode)) if tnode is not None else ""
            args = self._call_args(node)
            if tname == "StringJoiner":
                return SqlExpr.const("")
            if args:
                return self._fold_expr(args[0], ctx)
            return SqlExpr.const("")
        if node.type == "method_invocation":
            obj = node.child_by_field_name("object")
            base = self._fold_builder_init(obj, ctx) if obj is not None else SqlExpr.const("")
            mname = node.child_by_field_name("name")
            if mname is not None and self.text(mname) in ("append", "add"):
                args = self._call_args(node)
                if args:
                    return base.concat(self._fold_builder_arg(args[0], ctx))
            return base
        return SqlExpr.const("")

    def _fold_builder_arg(self, arg_node: Any, ctx: dict[str, Any]) -> SqlExpr:
        if arg_node.type == "identifier" and self.text(arg_node) in ctx["loop_vars"]:
            return SqlExpr.const("0")
        if arg_node.type == "binary_expression":
            # Handle "(" + index + ",?)" inside StringJoiner.add / StringBuilder.append in a loop
            if ctx["loop_vars"] and self._contains_only_const_or_loop_var(arg_node, ctx):
                return SqlExpr.const("(0,?)")
        return self._fold_expr(arg_node, ctx)

    def _contains_only_const_or_loop_var(self, node: Any, ctx: dict[str, Any]) -> bool:
        if node.type in ("string_literal", "text_block", "character_literal", "decimal_integer_literal"):
            return True
        if node.type == "identifier":
            name = self.text(node)
            return name in ctx["loop_vars"] or name in ctx["class_consts"]
        if node.type == "parenthesized_expression" and node.named_children:
            return self._contains_only_const_or_loop_var(node.named_children[0], ctx)
        if node.type == "binary_expression":
            op = node.child_by_field_name("operator")
            if op is not None and self.text(op) == "+":
                return (
                    self._contains_only_const_or_loop_var(node.child_by_field_name("left"), ctx)
                    and self._contains_only_const_or_loop_var(node.child_by_field_name("right"), ctx)
                )
        return False

    def _handle_expression_stmt(
        self,
        expr: Any,
        ctx: dict[str, Any],
        record_field_assignments: dict[str, SqlExpr] | None,
    ) -> None:
        if expr.type == "assignment_expression":
            left = expr.child_by_field_name("left")
            right = expr.child_by_field_name("right")
            op = expr.child_by_field_name("operator")
            if left is None or right is None:
                return
            op_text = self.text(op) if op is not None else "="
            folded = self._fold_expr(right, ctx)
            target_name: str | None = None
            is_field = False
            if left.type == "identifier":
                target_name = self.text(left)
                if record_field_assignments is not None and target_name not in ctx["local_exprs"] and target_name not in ctx["params"]:
                    is_field = True
            elif left.type == "field_access":
                fname = left.child_by_field_name("field")
                if fname is not None:
                    target_name = self.text(fname)
                    is_field = True
            if target_name:
                if op_text == "+=":
                    prev = ctx["local_exprs"].get(target_name, SqlExpr.const(""))
                    folded = prev.concat(folded)
                if is_field and record_field_assignments is not None:
                    record_field_assignments[target_name] = folded
                else:
                    ctx["local_exprs"][target_name] = folded
            return

        if expr.type == "method_invocation":
            self._handle_builder_chain(expr, ctx)

    def _handle_builder_chain(self, call_node: Any, ctx: dict[str, Any]) -> None:
        chain: list[Any] = []
        cur = call_node
        while cur is not None and cur.type == "method_invocation":
            mname = cur.child_by_field_name("name")
            if mname is None or self.text(mname) not in ("append", "add"):
                break
            chain.append(cur)
            cur = cur.child_by_field_name("object")
        if cur is not None and cur.type == "identifier" and chain:
            bname = self.text(cur)
            if bname in ctx["builder_exprs"]:
                expr_val = ctx["builder_exprs"][bname]
                for c in reversed(chain):
                    args = self._call_args(c)
                    if args:
                        expr_val = expr_val.concat(self._fold_builder_arg(args[0], ctx))
                ctx["builder_exprs"][bname] = expr_val

    def _handle_if_statement(
        self,
        if_node: Any,
        ctx: dict[str, Any],
        record_field_assignments: dict[str, SqlExpr] | None,
        scan_sinks: bool,
    ) -> None:
        cond = if_node.child_by_field_name("condition")
        cons = if_node.child_by_field_name("consequence")
        alt = if_node.child_by_field_name("alternative")

        if cond is not None and cons is not None:
            guarded_vars = self._extract_negated_allowlist_vars(cond)
            if guarded_vars and self._block_always_exits(cons):
                ctx["allowlisted"].update(guarded_vars)

            pos_guarded = self._extract_positive_allowlist_vars(cond)
            if pos_guarded:
                saved = set(ctx["allowlisted"])
                ctx["allowlisted"].update(pos_guarded)
                self._walk_block_state(cons, ctx, record_field_assignments, scan_sinks)
                ctx["allowlisted"] = saved
            else:
                self._walk_block_state(cons, ctx, record_field_assignments, scan_sinks)

        if alt is not None:
            self._walk_block_state(alt, ctx, record_field_assignments, scan_sinks)

    def _handle_for_statement(
        self,
        for_node: Any,
        ctx: dict[str, Any],
        record_field_assignments: dict[str, SqlExpr] | None,
        scan_sinks: bool,
    ) -> None:
        added_loops: list[str] = []
        if for_node.type == "for_statement":
            init = for_node.child_by_field_name("init")
            if init is not None and init.type == "local_variable_declaration":
                for child in init.named_children:
                    if child.type == "variable_declarator":
                        n = child.child_by_field_name("name")
                        if n is not None:
                            lname = self.text(n)
                            ctx["loop_vars"].add(lname)
                            added_loops.append(lname)
        body = for_node.child_by_field_name("body")
        if body is not None:
            self._walk_block_state(body, ctx, record_field_assignments, scan_sinks)
        for lname in added_loops:
            ctx["loop_vars"].discard(lname)

    def _extract_negated_allowlist_vars(self, cond_node: Any) -> set[str]:
        found: set[str] = set()
        self._find_allowlist_calls(cond_node, negated=False, out_negated=found, out_positive=set())
        return found

    def _extract_positive_allowlist_vars(self, cond_node: Any) -> set[str]:
        found: set[str] = set()
        self._find_allowlist_calls(cond_node, negated=False, out_negated=set(), out_positive=found)
        return found

    def _find_allowlist_calls(
        self,
        node: Any,
        negated: bool,
        out_negated: set[str],
        out_positive: set[str],
    ) -> None:
        if node.type == "unary_expression":
            op = node.child_by_field_name("operator")
            if op is not None and self.text(op) == "!":
                for c in node.named_children:
                    self._find_allowlist_calls(c, not negated, out_negated, out_positive)
                return
        if node.type == "method_invocation":
            mname = node.child_by_field_name("name")
            if mname is not None and self.text(mname) in self.allowlist_methods:
                args = self._call_args(node)
                if len(args) == 1 and args[0].type == "identifier":
                    vname = self.text(args[0])
                    if negated:
                        out_negated.add(vname)
                    else:
                        out_positive.add(vname)
                return
        for c in node.named_children:
            self._find_allowlist_calls(c, negated, out_negated, out_positive)

    def _block_always_exits(self, node: Any) -> bool:
        if node.type in ("return_statement", "throw_statement"):
            return True
        if node.type == "block":
            return any(c.type in ("return_statement", "throw_statement") for c in node.named_children)
        return False

    def _call_args(self, call_node: Any) -> list[Any]:
        args_node = call_node.child_by_field_name("arguments")
        if args_node is None:
            return []
        return list(args_node.named_children)

    def _fold_expr(self, node: Any, ctx: dict[str, Any]) -> SqlExpr:
        if node is None:
            return SqlExpr.const("")
        ntype = node.type

        if ntype in ("string_literal", "text_block", "character_literal"):
            return SqlExpr.const(_unquote_java_literal(self.text(node)))

        if ntype in ("decimal_integer_literal", "hex_integer_literal", "decimal_floating_point_literal"):
            return SqlExpr.const(self.text(node))

        if ntype == "parenthesized_expression" and node.named_children:
            return self._fold_expr(node.named_children[0], ctx)

        if ntype == "binary_expression":
            op = node.child_by_field_name("operator")
            if op is not None and self.text(op) == "+":
                left = self._fold_expr(node.child_by_field_name("left"), ctx)
                right = self._fold_expr(node.child_by_field_name("right"), ctx)
                return left.concat(right)
            return SqlExpr(
                parts=[SqlPart(kind="dynamic", text=self.text(node), is_numeric=True, line=node.start_point.row + 1)],
                is_dynamic=True,
            )

        if ntype == "ternary_expression":
            cons = node.child_by_field_name("consequence")
            alt = node.child_by_field_name("alternative")
            if cons is not None and alt is not None:
                # Numeric literal ternary (e.g. enabled ? 1 : 0) is a runtime value, NOT a safe SQL string constant.
                if self._is_numeric_literal(cons) or self._is_numeric_literal(alt):
                    return SqlExpr(
                        parts=[SqlPart(kind="dynamic", text=self.text(node), is_numeric=True, line=node.start_point.row + 1)],
                        is_dynamic=True,
                    )
                f_cons = self._fold_expr(cons, ctx)
                f_alt = self._fold_expr(alt, ctx)
                if not f_cons.has_dynamic and not f_alt.has_dynamic:
                    return f_cons
                if f_cons.has_dynamic and not f_alt.has_dynamic:
                    return f_cons
                if f_alt.has_dynamic and not f_cons.has_dynamic:
                    return f_alt
                return f_cons.concat(f_alt)

        if ntype == "switch_expression":
            return self._fold_switch_expression(node, ctx)

        if ntype == "identifier":
            name = self.text(node)
            if name in ctx["allowlisted"]:
                return SqlExpr.const(name)
            if name in ctx["builder_exprs"]:
                return ctx["builder_exprs"][name]
            if name in ctx["local_exprs"]:
                return ctx["local_exprs"][name]
            if name in ctx["class_consts"]:
                return ctx["class_consts"][name]
            if name in ctx["ctor_field_exprs"]:
                return ctx["ctor_field_exprs"][name]
            if _ALL_CAPS_RE.match(name):
                return SqlExpr.const(name)
            vtype = ctx["var_types"].get(name, "")
            return SqlExpr(
                parts=[
                    SqlPart(
                        kind="dynamic",
                        text=name,
                        root_var=name,
                        is_param=(name in ctx["params"]),
                        is_numeric=(vtype in _NUMERIC_TYPES),
                        line=node.start_point.row + 1,
                    )
                ],
                is_dynamic=False,
            )

        if ntype == "field_access":
            fname_node = node.child_by_field_name("field")
            obj_node = node.child_by_field_name("object")
            fname = self.text(fname_node) if fname_node is not None else ""
            if obj_node is not None and self.text(obj_node) == "this":
                if fname in ctx["ctor_field_exprs"]:
                    return ctx["ctor_field_exprs"][fname]
                if fname in ctx["class_consts"]:
                    return ctx["class_consts"][fname]
            if _ALL_CAPS_RE.match(fname):
                return SqlExpr.const(fname)
            return SqlExpr(
                parts=[SqlPart(kind="dynamic", text=self.text(node), line=node.start_point.row + 1)],
                is_dynamic=False,
            )

        if ntype == "method_invocation":
            return self._fold_method_invocation(node, ctx)

        return SqlExpr(
            parts=[SqlPart(kind="dynamic", text=self.text(node), line=node.start_point.row + 1)],
            is_dynamic=False,
        )

    def _is_numeric_literal(self, node: Any) -> bool:
        if node.type == "parenthesized_expression" and node.named_children:
            return self._is_numeric_literal(node.named_children[0])
        return node.type in (
            "decimal_integer_literal",
            "hex_integer_literal",
            "decimal_floating_point_literal",
            "unary_expression",
        )

    def _fold_switch_expression(self, sw_node: Any, ctx: dict[str, Any]) -> SqlExpr:
        body = sw_node.child_by_field_name("body")
        if body is None:
            return SqlExpr.const("")
        dynamic_parts: list[SqlPart] = []
        sample_const = ""
        for rule in body.named_children:
            if rule.type != "switch_rule":
                continue
            children = rule.named_children
            if not children:
                continue
            rhs = children[-1]
            if rhs.type == "expression_statement" and rhs.named_children:
                rhs = rhs.named_children[0]
            if rhs.type == "throw_statement":
                continue
            if rhs.type == "block":
                # Check if block only throws
                if all(c.type == "throw_statement" for c in rhs.named_children):
                    continue
            folded = self._fold_expr(rhs, ctx)
            if folded.has_dynamic:
                dynamic_parts.extend(folded.dynamic_parts)
            elif not sample_const:
                sample_const = "".join(p.text for p in folded.parts)
        if not dynamic_parts:
            return SqlExpr.const(sample_const)
        return SqlExpr(parts=dynamic_parts, is_dynamic=True)

    def _fold_method_invocation(self, call_node: Any, ctx: dict[str, Any]) -> SqlExpr:
        mname_node = call_node.child_by_field_name("name")
        obj_node = call_node.child_by_field_name("object")
        mname = self.text(mname_node) if mname_node is not None else ""
        obj_text = self.text(obj_node) if obj_node is not None else ""
        args = self._call_args(call_node)

        # StringBuilder/StringBuffer/StringJoiner .toString()
        if mname == "toString" and obj_node is not None:
            if obj_node.type == "identifier" and obj_text in ctx["builder_exprs"]:
                return ctx["builder_exprs"][obj_text]
            if self._is_builder_init(obj_node):
                return self._fold_builder_init(obj_node, ctx)

        # String.join(",", Collections.nCopies(n, "?"))
        if mname == "join" and obj_text in ("String", "java.lang.String") and len(args) == 2:
            delim = self._fold_expr(args[0], ctx)
            if not delim.has_dynamic and self._is_safe_ncopies(args[1], ctx):
                return SqlExpr.const("?,?")

        # Collections.nCopies(n, "?")
        if self._is_safe_ncopies(call_node, ctx):
            return SqlExpr.const("?,?")

        # Stream placeholder: xs.stream().map(x -> "?").collect(Collectors.joining(","))
        if mname == "collect" and _STREAM_PLACEHOLDER_RE.search(self.text(call_node)):
            return SqlExpr.const("?,?")

        # "...".formatted(args...)
        if mname == "formatted" and obj_node is not None:
            return self._fold_format_call(obj_node, args, ctx)

        # String.format(fmt, args...) or String.format(locale, fmt, args...)
        if mname == "format" and obj_text in ("String", "java.lang.String") and args:
            fmt_idx = 1 if (len(args) >= 2 and "Locale" in self.text(args[0])) else 0
            return self._fold_format_call(args[fmt_idx], args[fmt_idx + 1 :], ctx)

        # Same-class pure String helper method (e.g. buildSnapshotSql, alivePredicate)
        if obj_node is None and mname in ctx["helper_methods"] and ctx["helper_depth"] < 2:
            helper_res = self._try_fold_same_class_helper(ctx["helper_methods"][mname], args, ctx)
            if helper_res is not None:
                return helper_res

        return SqlExpr(
            parts=[SqlPart(kind="dynamic", text=self.text(call_node), line=call_node.start_point.row + 1)],
            is_dynamic=False,
        )

    def _is_safe_ncopies(self, node: Any, ctx: dict[str, Any]) -> bool:
        if node.type != "method_invocation":
            return False
        mname = node.child_by_field_name("name")
        if mname is None or self.text(mname) != "nCopies":
            return False
        args = self._call_args(node)
        if len(args) != 2:
            return False
        elem = self._fold_expr(args[1], ctx)
        if elem.has_dynamic:
            return False
        elem_txt = "".join(p.text for p in elem.parts).strip()
        return set(elem_txt) <= {"?", ",", "(", ")", " "}

    def _fold_format_call(self, fmt_node: Any, fmt_args: list[Any], ctx: dict[str, Any]) -> SqlExpr:
        fmt_expr = self._fold_expr(fmt_node, ctx)
        dyn_parts: list[SqlPart] = list(fmt_expr.parts)
        has_unsafe_arg = fmt_expr.has_dynamic
        for arg in fmt_args:
            folded_arg = self._fold_expr(arg, ctx)
            if folded_arg.has_dynamic:
                has_unsafe_arg = True
                for dp in folded_arg.dynamic_parts:
                    dyn_parts.append(
                        SqlPart(
                            kind="dynamic",
                            text=dp.text,
                            root_var=dp.root_var,
                            is_param=dp.is_param,
                            is_numeric=dp.is_numeric,
                            is_format_arg=True,
                            line=dp.line or (arg.start_point.row + 1),
                        )
                    )
        if not has_unsafe_arg:
            return fmt_expr
        return SqlExpr(parts=dyn_parts, is_dynamic=True)

    def _try_fold_same_class_helper(self, helper_node: Any, call_args: list[Any], outer_ctx: dict[str, Any]) -> SqlExpr | None:
        body = helper_node.child_by_field_name("body")
        if body is None:
            return None
        hctx = self._make_method_ctx(
            helper_node,
            outer_ctx["class_consts"],
            {},
            outer_ctx["ctor_field_exprs"],
            outer_ctx["helper_methods"],
        )
        hctx["helper_depth"] = outer_ctx["helper_depth"] + 1
        # Bind constant arguments passed at call site into helper's local_exprs
        params_node = helper_node.child_by_field_name("parameters")
        if params_node is not None:
            formal_params = [p for p in params_node.named_children if p.type == "formal_parameter"]
            for fparam, carg in zip(formal_params, call_args):
                pname_node = fparam.child_by_field_name("name")
                if pname_node is None:
                    continue
                folded_arg = self._fold_expr(carg, outer_ctx)
                if not folded_arg.has_dynamic:
                    hctx["local_exprs"][self.text(pname_node)] = folded_arg
        self._walk_block_state(body, hctx, record_field_assignments=None, scan_sinks=False)
        returns: list[Any] = []
        self._collect_return_exprs(body, returns)
        if not returns:
            return None
        for ret_expr in returns:
            folded = self._fold_expr(ret_expr, hctx)
            if folded.has_dynamic:
                return None
        return SqlExpr.const("".join(p.text for p in self._fold_expr(returns[0], hctx).parts))

    def _collect_return_exprs(self, node: Any, out: list[Any]) -> None:
        if node.type == "return_statement":
            if node.named_children:
                out.append(node.named_children[0])
            return
        if node.type in ("lambda_expression", "class_declaration"):
            return
        for c in node.named_children:
            self._collect_return_exprs(c, out)

    def _scan_expr_for_sinks(self, node: Any, ctx: dict[str, Any]) -> None:
        if node.type == "method_invocation":
            self._check_method_invocation_sink(node, ctx)
        for child in node.named_children:
            self._scan_expr_for_sinks(child, ctx)

    def _check_method_invocation_sink(self, call_node: Any, ctx: dict[str, Any]) -> None:
        mname_node = call_node.child_by_field_name("name")
        if mname_node is None:
            return
        if self.source[mname_node.start_byte : mname_node.end_byte] not in self._sink_name_bytes:
            return
        mname = self.text(mname_node)
        obj_node = call_node.child_by_field_name("object")
        obj_text = self.text(obj_node) if obj_node is not None else ""
        args = self._call_args(call_node)
        if not args:
            return

        sql_arg_node: Any = None
        sink_label = f"{obj_text}.{mname}" if obj_text else mname

        wrapper_key = f"{obj_text.split('.')[-1]}.{mname}" if obj_text else mname
        if wrapper_key in self.wrapper_sinks:
            idx = self.wrapper_sinks[wrapper_key]
            if len(args) > idx:
                sql_arg_node = args[idx]
        elif mname in self.single_arg_sinks:
            stmt_kind = self._classify_jdbc_receiver(obj_node, obj_text, mname, args[0], ctx)
            if stmt_kind == "reject":
                return
            sql_arg_node = args[0]
        else:
            return

        if sql_arg_node is None:
            return

        folded = self._fold_expr(sql_arg_node, ctx)
        if not folded.is_dynamic or not folded.has_dynamic:
            return

        template = folded.template_text()
        if not _SQL_KEYWORDS_RE.search(template):
            return

        # Allow SQLite SAVEPOINT / RELEASE SAVEPOINT / ROLLBACK TO SAVEPOINT with primitive numeric id
        if _SAVEPOINT_RE.search(template) and all(dp.is_numeric for dp in folded.dynamic_parts):
            return

        self._classify_and_emit(call_node, sink_label, folded, template)

    def _classify_jdbc_receiver(self, obj_node: Any, obj_text: str, mname: str, first_arg: Any, ctx: dict[str, Any]) -> str:
        if mname in ("prepareStatement", "prepareCall"):
            return "accept"
        # Reject lambdas / method references / Runnable / Connection arguments
        if first_arg.type in ("lambda_expression", "method_reference"):
            return "reject"
        if first_arg.type == "identifier":
            arg_type = ctx["var_types"].get(self.text(first_arg), "")
            if arg_type in ("Connection", "Runnable", "Callable", "SqlWriteWork"):
                return "reject"

        # Reject known non-SQL receiver names or types
        if obj_node is not None:
            if obj_node.type == "identifier":
                recv_name = obj_text
                recv_type = ctx["var_types"].get(recv_name, "")
                if recv_type in self.stmt_types:
                    return "accept"
                if recv_type in self.non_sql_types or recv_name in self.non_sql_names:
                    return "reject"
            elif obj_node.type == "field_access":
                fname = obj_node.child_by_field_name("field")
                if fname is not None:
                    fstr = self.text(fname)
                    if ctx["var_types"].get(fstr, "") in self.non_sql_types or fstr in self.non_sql_names:
                        return "reject"
            elif obj_node.type == "method_invocation":
                inner_m = obj_node.child_by_field_name("name")
                if inner_m is not None and self.text(inner_m) in self.stmt_factories:
                    return "accept"
        return "check_sql"

    def _classify_and_emit(self, call_node: Any, sink_label: str, folded: SqlExpr, template: str) -> None:
        start_line = call_node.start_point.row + 1
        end_line = call_node.end_point.row + 1
        key = (start_line, end_line, sink_label)
        if key in self.seen_sinks:
            return
        self.seen_sinks.add(key)

        rule_meta = self.config.get("rules", {}).get("AC-004", {})
        remediations = rule_meta.get("default_remediation", {})
        severity_map = rule_meta.get("severity_map", {})

        if _PRAGMA_RE.search(template):
            pragma_cfg = self.config.get("pragma_policy", {})
            mode = pragma_cfg.get("mode", "note")
            if mode == "suppress":
                return
            tier = "pragma"
            severity = self.downgrade_severity or mode
            sub_rule = pragma_cfg.get("sub_rule_id", "AC-004-PRAGMA")
            msg = f"Unguarded dynamic table name in PRAGMA table_info at {sink_label}."
            rem = remediations.get("pragma", "")
        else:
            tier, reason = self._classify_tier(folded)
            sub_rule = "AC-004"
            severity = self.downgrade_severity or severity_map.get(tier, "error" if tier == "tier1" else "warning")
            if tier == "tier1":
                msg = f"Non-parameterized runtime value interpolated into SQL ({reason}) at {sink_label}."
                rem = remediations.get("tier1", "")
            else:
                msg = f"Unguarded dynamic SQL identifier ({reason}) at {sink_label}."
                rem = remediations.get("tier2", "")

        raw_snippet = self.text(call_node)
        snippet = " ".join(raw_snippet.split())
        if len(snippet) > 260:
            snippet = snippet[:257] + "..."

        self.findings.append(
            {
                "rule_id": "AC-004",
                "sub_rule_id": sub_rule,
                "tier": tier,
                "severity": severity,
                "file": self.file_path,
                "start_line": start_line,
                "end_line": end_line,
                "sink": sink_label,
                "snippet": snippet,
                "message": msg,
                "remediation": rem,
                "parser_backend": "tree_sitter",
            }
        )

    def _classify_tier(self, folded: SqlExpr) -> tuple[str, str]:
        parts = folded.parts
        has_tier2 = False
        tier2_expr = ""
        for idx, part in enumerate(parts):
            if part.kind != "dynamic":
                continue
            before = "".join(p.text for p in parts[:idx] if p.kind == "const")
            after = "".join(p.text for p in parts[idx + 1 :] if p.kind == "const")

            if part.is_format_arg:
                return "tier1", f"formatted argument '{part.text}'"

            # Single-quote interpolation: ' ... " + expr + " ... '
            if (before.count("'") % 2 == 1) and ("'" in after):
                return "tier1", f"single-quoted interpolation of '{part.text}'"

            # Value position: VALUES(..., IN (..., SET col=..., =/+/->/< / LIMIT / OFFSET
            if _VALUE_POS_BEFORE_RE.search(before):
                return "tier1", f"runtime value '{part.text}' in SQL value position"

            # Identifier position: SELECT/FROM/UPDATE/WHERE <col> =
            if _IDENT_POS_BEFORE_RE.search(before) or _IDENT_POS_AFTER_RE.search(after):
                has_tier2 = True
                if not tier2_expr:
                    tier2_expr = part.text
                continue

            if part.is_param:
                has_tier2 = True
                if not tier2_expr:
                    tier2_expr = part.text
            else:
                return "tier1", f"dynamic expression '{part.text}'"

        if has_tier2:
            return "tier2", f"dynamic identifier '{tier2_expr}'"
        return "tier1", "dynamic SQL concatenation"


def scan_java_file(
    path: str | Path,
    source_bytes: bytes,
    config: dict[str, Any] | None = None,
) -> list[dict[str, Any]]:
    """Scan a single Java file's bytes for AC-004 SQL injection findings."""
    cfg = config if config is not None else load_config()
    file_str = _normalize_rel_path(path)
    scope_decision = _match_scope_policy(file_str, cfg)
    if scope_decision == "exclude":
        return []
    downgrade = cfg.get("scope_policy", {}).get("audit_downgrade_severity", "note") if scope_decision == "downgrade" else None

    if not _FAST_SINK_BYTES_RE.search(source_bytes) or not _FAST_SQL_BYTES_RE.search(source_bytes):
        return []

    force_backend = cfg.get("_force_backend")
    parser, backend = get_java_parser(force_backend=force_backend)
    if backend == "tree_sitter" and parser is not None:
        tree = parser.parse(source_bytes)
        analyzer = _JavaSqlAnalyzer(file_str, source_bytes, tree.root_node, cfg, downgrade)
        return analyzer.analyze()

    source_text = source_bytes.decode("utf-8", errors="replace")
    return scan_java_source_fallback(file_str, source_text, cfg, downgrade_severity=downgrade)


def scan_directory(
    root_dir: str | Path,
    config: dict[str, Any] | None = None,
) -> list[dict[str, Any]]:
    """Recursively scan all .java files under root_dir for AC-004 findings."""
    cfg = config if config is not None else load_config()
    root = Path(root_dir)
    cwd = Path.cwd()
    findings: list[dict[str, Any]] = []

    if root.is_file():
        java_files = [root]
    else:
        java_files = sorted(root.rglob("*.java"))

    for java_file in java_files:
        try:
            rel_path = java_file.relative_to(cwd) if java_file.is_absolute() else java_file
        except ValueError:
            rel_path = java_file
        source_bytes = java_file.read_bytes()
        findings.extend(scan_java_file(rel_path, source_bytes, cfg))
    return findings


def to_sarif(
    findings: list[dict[str, Any]],
    config: dict[str, Any],
    parser_backend: str = "tree_sitter",
) -> dict[str, Any]:
    """Serialize AC-004 findings into a SARIF 2.1.0 compliant report."""
    rule_meta = config.get("rules", {}).get("AC-004", {})
    sarif_results = []
    for item in findings:
        sarif_results.append(
            {
                "ruleId": item["rule_id"],
                "level": item["severity"],
                "message": {"text": item["message"]},
                "locations": [
                    {
                        "physicalLocation": {
                            "artifactLocation": {"uri": item["file"]},
                            "region": {
                                "startLine": item["start_line"],
                                "endLine": item["end_line"],
                                "snippet": {"text": item["snippet"]},
                            },
                        }
                    }
                ],
                "properties": {
                    "tier": item["tier"],
                    "sub_rule_id": item.get("sub_rule_id", item["rule_id"]),
                    "sink": item["sink"],
                    "remediation": item["remediation"],
                    "parser_backend": item.get("parser_backend", parser_backend),
                },
            }
        )
    return {
        "$schema": "https://json.schemastore.org/sarif-2.1.0.json",
        "version": "2.1.0",
        "runs": [
            {
                "tool": {
                    "driver": {
                        "name": "l109-ac004-sql-auditor",
                        "informationUri": rule_meta.get("helpUri", "https://owasp.org/Top10/A03_2021-Injection/"),
                        "rules": [
                            {
                                "id": "AC-004",
                                "name": rule_meta.get("name", "SqlInjectionDynamicQuery"),
                                "shortDescription": {"text": rule_meta.get("shortDescription", "")},
                                "fullDescription": {"text": rule_meta.get("fullDescription", "")},
                                "helpUri": rule_meta.get("helpUri", ""),
                            }
                        ],
                    }
                },
                "properties": {"parser_backend": parser_backend},
                "results": sarif_results,
            }
        ],
    }


def _build_cli() -> argparse.ArgumentParser:
    ap = argparse.ArgumentParser(description="AC-004 SQL Injection AST Detector (L109)")
    ap.add_argument("--root", required=True, help="Target Java file or directory to scan")
    ap.add_argument("--config", default=str(_DEFAULT_CONFIG_PATH), help="Path to l109_rules_pr1463.json")
    ap.add_argument("--format", choices=("json", "sarif", "text"), default="json", help="Output format")
    ap.add_argument("--scope-mode", choices=("exclude", "audit"), default=None, help="Override scope_policy.mode")
    ap.add_argument("--pragma-mode", choices=("note", "warning", "error", "suppress"), default=None, help="Override pragma_policy.mode")
    return ap


def main(argv: list[str] | None = None) -> int:
    args = _build_cli().parse_args(argv)
    cfg = load_config(args.config)
    if args.scope_mode:
        cfg.setdefault("scope_policy", {})["mode"] = args.scope_mode
    if args.pragma_mode:
        cfg.setdefault("pragma_policy", {})["mode"] = args.pragma_mode

    t0 = time.perf_counter()
    _, backend = get_java_parser(force_backend=cfg.get("_force_backend"))
    findings = scan_directory(args.root, cfg)
    elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 2)

    if args.format == "sarif":
        print(json.dumps(to_sarif(findings, cfg, parser_backend=backend), ensure_ascii=False, indent=2))
    elif args.format == "json":
        payload = {
            "rule_id": "AC-004",
            "parser_backend": backend,
            "elapsed_ms": elapsed_ms,
            "total_findings": len(findings),
            "summary": {
                "error": sum(1 for f in findings if f["severity"] == "error"),
                "warning": sum(1 for f in findings if f["severity"] == "warning"),
                "note": sum(1 for f in findings if f["severity"] == "note"),
            },
            "findings": findings,
        }
        print(json.dumps(payload, ensure_ascii=False, indent=2))
    else:
        for f in findings:
            print(f"[{f['severity'].upper()}][{f['tier']}] {f['file']}:{f['start_line']}-{f['end_line']} ({f['sink']}) {f['message']}")
        print(f"Total: {len(findings)} findings ({elapsed_ms} ms, backend={backend})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
