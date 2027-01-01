# 【模块职责】在缺少 tree-sitter-java 时为 L109 经济规则提供纯 Python 轻量 Java AST 回退解析器。
# 【上游入口与下游输出】由 l109_ast_utils.parse_java_root 在回退模式调用，输出兼容 build_method_contexts 的节点树。
# 【线程模型与不变量】无全局可变状态，纯静态只读词法与递归下降解析，精确保持 UTF-8 字节偏移与 0-based 行号。
# 【安全修改指南】修改后需运行 l109_test_economy_rules.py 验证 15 样本靶场与显式缺失依赖报错契约。

from __future__ import annotations

from dataclasses import dataclass, field
import importlib.util
import sys
from pathlib import Path

AUDITOR_DIR = Path(__file__).resolve().parent


def _load_l109_ir():
    if "l109_ir" in sys.modules:
        return sys.modules["l109_ir"]
    path = AUDITOR_DIR / "l109_ir.py"
    spec = importlib.util.spec_from_file_location("l109_ir", path)
    if spec is None or spec.loader is None:
        raise ImportError(f"Unable to load {path}")
    mod = importlib.util.module_from_spec(spec)
    sys.modules["l109_ir"] = mod
    spec.loader.exec_module(mod)
    return mod


_ir = _load_l109_ir()
_TOK_STR = _ir._TOK_STR
_TOK_IDENT = _ir._TOK_IDENT

_MODIFIERS = frozenset({
    "public", "private", "protected", "static", "final", "abstract",
    "synchronized", "native", "strictfp", "default", "sealed", "non-sealed",
})
_TYPE_KEYWORDS = frozenset({"class", "interface", "enum", "record"})
_PRIMITIVE_TYPES = frozenset({"boolean", "byte", "char", "short", "int", "long", "float", "double"})
_ASSIGN_OPS = frozenset({"=", "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "<<=", ">>=", ">>>="})
_BINARY_PREC = {
    "||": 1, "&&": 2, "|": 3, "^": 4, "&": 5, "==": 6, "!=": 6,
    "<": 7, "<=": 7, ">": 7, ">=": 7, "instanceof": 7,
    "<<": 8, ">>": 8, ">>>": 8, "+": 9, "-": 9, "*": 10, "/": 10, "%": 10,
}
_CAST_FOLLOW_BLOCK = frozenset({";", ")", ",", "]", "}", ".", ":", "?"}) | _ASSIGN_OPS | set(_BINARY_PREC)
_CONTROL_KW = frozenset({"if", "for", "while", "do", "switch", "try", "catch", "finally", "return", "throw", "else"})


@dataclass(frozen=True)
class _Point:
    row: int
    column: int = 0


@dataclass
class _PyNode:
    type: str
    start_byte: int
    end_byte: int
    start_point: _Point
    end_point: _Point
    parent: _PyNode | None = None
    named_children: list[_PyNode] = field(default_factory=list)
    fields: dict[str, _PyNode] = field(default_factory=dict)

    def child_by_field_name(self, name: str) -> _PyNode | None:
        return self.fields.get(name)


def _char_to_byte_map(text: str, raw: bytes) -> list[int] | None:
    if len(text) == len(raw):
        return None
    mapping = [0] * (len(text) + 1)
    byte_pos = 0
    for idx, ch in enumerate(text):
        mapping[idx] = byte_pos
        byte_pos += len(ch.encode("utf-8"))
    mapping[len(text)] = byte_pos
    return mapping


class _JavaFallbackParser:
    def __init__(self, source_bytes: bytes) -> None:
        self.text = source_bytes.decode("utf-8", errors="replace")
        self.offsets = _ir.build_line_offsets(self.text)
        self.c2b = _char_to_byte_map(self.text, source_bytes)
        self.tokens = _ir.tokenize_java(self.text)
        self.n = len(self.tokens)
        self.pos = 0

    def _to_byte(self, char_off: int) -> int:
        return char_off if self.c2b is None else self.c2b[min(char_off, len(self.c2b) - 1)]

    def _to_char(self, b_off: int) -> int:
        if self.c2b is None:
            return b_off
        lo, hi = 0, len(self.c2b) - 1
        while lo < hi:
            mid = (lo + hi) // 2
            if self.c2b[mid] < b_off:
                lo = mid + 1
            else:
                hi = mid
        return lo

    def _point(self, char_off: int) -> _Point:
        line, col = _ir.offset_to_line_col(self.offsets, char_off)
        return _Point(line - 1, col - 1)

    def _tok_end(self, idx: int) -> int:
        tok = self.tokens[max(0, min(idx, self.n - 1))]
        return tok[2] + len(tok[1])

    def _make_node(
        self, ntype: str, s_char: int, e_char: int,
        children: list[_PyNode] | None = None, fields: dict[str, _PyNode] | None = None,
    ) -> _PyNode:
        node = _PyNode(
            type=ntype, start_byte=self._to_byte(s_char), end_byte=self._to_byte(e_char),
            start_point=self._point(s_char), end_point=self._point(max(s_char, e_char - 1)),
            named_children=list(children or []), fields=dict(fields or {}),
        )
        for child in node.named_children:
            child.parent = node
        for child in node.fields.values():
            if child.parent is None:
                child.parent = node
        return node

    def _peek_txt(self, offset: int = 0) -> str:
        idx = self.pos + offset
        return self.tokens[idx][1] if 0 <= idx < self.n else ""

    def _match(self, txt: str) -> bool:
        if self._peek_txt() == txt:
            self.pos += 1
            return True
        return False

    def _skip_balanced(self, open_ch: str, close_ch: str) -> None:
        self.pos = _ir._skip_balanced(self.tokens, self.pos, open_ch, close_ch) + 1

    def parse_program(self) -> _PyNode:
        return self._make_node("program", 0, len(self.text), children=self._scan_container(0, self.n))

    def _scan_container(self, start: int, end: int) -> list[_PyNode]:
        methods: list[_PyNode] = []
        idx, header_start = start, start
        while idx < end:
            txt = self.tokens[idx][1]
            if txt == ";":
                idx += 1
                header_start = idx
                continue
            if txt != "{":
                idx += 1
                continue
            close_idx = _ir._skip_balanced(self.tokens, idx, "{", "}")
            header = self.tokens[header_start:idx]
            if any(t[1] in _TYPE_KEYWORDS for t in header):
                methods.extend(self._scan_container(idx + 1, close_idx))
            else:
                mnode = self._try_build_method(header_start, idx, close_idx)
                if mnode is not None:
                    methods.append(mnode)
            idx = close_idx + 1
            header_start = idx
        return methods

    def _try_build_method(self, h_start: int, open_b: int, close_b: int) -> _PyNode | None:
        header = self.tokens[h_start:open_b]
        paren_rel = _ir._find_method_open_paren(header)
        if paren_rel <= 0:
            return None
        name_tok = header[paren_rel - 1]
        if name_tok[0] != _TOK_IDENT or name_tok[1] in _CONTROL_KW:
            return None
        close_p = _ir._skip_balanced(header, paren_rel, "(", ")")
        mod_toks = [t for t in header[: paren_rel - 1] if t[1] in _MODIFIERS]
        mod_node = self._make_node("modifiers", mod_toks[0][2], mod_toks[-1][2] + len(mod_toks[-1][1])) if mod_toks else None
        name_node = self._make_node("identifier", name_tok[2], name_tok[2] + len(name_tok[1]))
        params_node = self._build_params(header[paren_rel : close_p + 1])
        saved_pos, saved_n = self.pos, self.n
        self.pos, self.n = open_b, close_b + 1
        try:
            body_node = self._parse_block()
        finally:
            self.pos, self.n = saved_pos, saved_n
        children = [c for c in (mod_node, name_node, params_node, body_node) if c is not None]
        fields = {"name": name_node, "parameters": params_node, "body": body_node}
        return self._make_node("method_declaration", self.tokens[h_start][2], self._tok_end(close_b), children, fields)

    def _build_params(self, paren_tokens: list) -> _PyNode:
        children: list[_PyNode] = []
        for grp in _ir._split_param_groups(paren_tokens[1:-1]):
            _, cleaned = _ir._strip_annotations(grp)
            filtered = [t for t in cleaned if t[1] != "final"]
            if len(filtered) < 2 or filtered[-1][0] != _TOK_IDENT:
                continue
            name_tok, type_toks = filtered[-1], filtered[:-1]
            is_spread = len(type_toks) >= 3 and all(t[1] == "." for t in type_toks[-3:])
            if is_spread:
                type_toks = type_toks[:-3]
            if not type_toks:
                continue
            t_node = self._make_node("type", type_toks[0][2], type_toks[-1][2] + len(type_toks[-1][1]))
            n_node = self._make_node("identifier", name_tok[2], name_tok[2] + len(name_tok[1]))
            ptype = "spread_parameter" if is_spread else "formal_parameter"
            children.append(self._make_node(ptype, type_toks[0][2], name_tok[2] + len(name_tok[1]), [t_node, n_node], {"type": t_node, "name": n_node}))
        return self._make_node("formal_parameters", paren_tokens[0][2], paren_tokens[-1][2] + len(paren_tokens[-1][1]), children)

    def _parse_block(self) -> _PyNode:
        s_char = self.tokens[self.pos][2]
        self._match("{")
        stmts: list[_PyNode] = []
        while self.pos < self.n and self._peek_txt() != "}":
            stmt = self._parse_stmt()
            if stmt is not None:
                stmts.append(stmt)
        e_char = self._tok_end(self.pos) if self.pos < self.n else s_char + 1
        self._match("}")
        return self._make_node("block", s_char, e_char, children=stmts)

    def _parse_stmt(self) -> _PyNode | None:
        txt = self._peek_txt()
        if not txt:
            return None
        if txt == ";":
            self.pos += 1
            return None
        if txt == "{":
            return self._parse_block()
        if txt == "if":
            return self._parse_if()
        if txt in ("for", "while", "do"):
            return self._parse_loop(txt)
        if txt == "try":
            return self._parse_try()
        if txt in ("return", "throw"):
            return self._parse_jump(txt)
        if txt in ("switch", "synchronized"):
            return self._parse_ctrl_block()
        if self._looks_like_local_decl():
            return self._parse_local_decl()
        return self._parse_expr_stmt()

    def _parse_paren_cond(self) -> _PyNode | None:
        if self._peek_txt() != "(":
            return None
        s_char = self.tokens[self.pos][2]
        self.pos += 1
        expr = self._parse_expr()
        e_char = self._tok_end(self.pos) if self.pos < self.n else s_char + 1
        self._match(")")
        return self._make_node("parenthesized_expression", s_char, e_char, [expr] if expr else [])

    def _parse_if(self) -> _PyNode:
        s_char = self.tokens[self.pos][2]
        self.pos += 1
        cond, conseq = self._parse_paren_cond(), self._parse_stmt()
        children = [c for c in (cond, conseq) if c is not None]
        fields = {k: v for k, v in (("condition", cond), ("consequence", conseq)) if v is not None}
        if self._match("else"):
            alt = self._parse_stmt()
            if alt is not None:
                children.append(alt)
                fields["alternative"] = alt
        return self._make_node("if_statement", s_char, self._tok_end(self.pos - 1), children, fields)

    def _parse_loop(self, kw: str) -> _PyNode:
        s_char = self.tokens[self.pos][2]
        self.pos += 1
        children: list[_PyNode] = []
        kind = f"{kw}_statement"
        if kw == "for" and self._peek_txt() == "(":
            close_p = _ir._skip_balanced(self.tokens, self.pos, "(", ")")
            if any(t[1] == ":" for t in self.tokens[self.pos + 1 : close_p]):
                kind = "enhanced_for_statement"
            self.pos = close_p + 1
        elif kw == "while":
            cond = self._parse_paren_cond()
            if cond is not None:
                children.append(cond)
        body = self._parse_stmt()
        if body is not None:
            children.append(body)
        if kw == "do" and self._match("while"):
            cond = self._parse_paren_cond()
            if cond is not None:
                children.append(cond)
            self._match(";")
        return self._make_node(kind, s_char, self._tok_end(self.pos - 1), children)

    def _parse_try(self) -> _PyNode:
        s_char = self.tokens[self.pos][2]
        self.pos += 1
        children: list[_PyNode] = []
        if self._peek_txt() == "(":
            close_p = _ir._skip_balanced(self.tokens, self.pos, "(", ")")
            saved_n, self.pos, self.n = self.n, self.pos + 1, close_p
            while self.pos < self.n:
                node = self._parse_stmt()
                if node is not None:
                    children.append(node)
            self.n, self.pos = saved_n, close_p + 1
        if self._peek_txt() == "{":
            children.append(self._parse_block())
        while self._peek_txt() in ("catch", "finally"):
            kw = self._peek_txt()
            self.pos += 1
            if kw == "catch" and self._peek_txt() == "(":
                self._skip_balanced("(", ")")
            if self._peek_txt() == "{":
                children.append(self._parse_block())
        return self._make_node("try_statement", s_char, self._tok_end(self.pos - 1), children)

    def _parse_jump(self, kw: str) -> _PyNode:
        s_char = self.tokens[self.pos][2]
        self.pos += 1
        expr = self._parse_expr() if self._peek_txt() not in (";", "}", "") else None
        self._match(";")
        return self._make_node(f"{kw}_statement", s_char, self._tok_end(self.pos - 1), [expr] if expr else [])

    def _parse_ctrl_block(self) -> _PyNode:
        s_char = self.tokens[self.pos][2]
        self.pos += 1
        if self._peek_txt() == "(":
            self._skip_balanced("(", ")")
        children = [self._parse_block()] if self._peek_txt() == "{" else []
        return self._make_node("control_statement", s_char, self._tok_end(self.pos - 1), children)

    def _scan_type_end(self, idx: int) -> int:
        while idx < self.n and self.tokens[idx][1] == "final":
            idx += 1
        if idx >= self.n or self.tokens[idx][0] != _TOK_IDENT:
            return -1
        if self.tokens[idx][1] in _CONTROL_KW or self.tokens[idx][1] in ("true", "false", "null", "new"):
            return -1
        idx += 1
        while idx + 1 < self.n and self.tokens[idx][1] == "." and self.tokens[idx + 1][0] == _TOK_IDENT:
            idx += 2
        if idx < self.n and self.tokens[idx][1] == "<":
            idx = _ir._skip_balanced(self.tokens, idx, "<", ">") + 1
        while idx + 1 < self.n and self.tokens[idx][1] == "[" and self.tokens[idx + 1][1] == "]":
            idx += 2
        return idx

    def _looks_like_local_decl(self) -> bool:
        end_t = self._scan_type_end(self.pos)
        if end_t < 0 or end_t >= self.n or self.tokens[end_t][0] != _TOK_IDENT:
            return False
        nxt = self.tokens[end_t + 1][1] if end_t + 1 < self.n else ""
        return nxt in ("=", ";", ",")

    def _parse_local_decl(self) -> _PyNode:
        s_char = self.tokens[self.pos][2]
        while self._match("final"):
            pass
        t_start_idx = self.pos
        self.pos = self._scan_type_end(self.pos)
        type_node = self._make_node("type", self.tokens[t_start_idx][2], self._tok_end(self.pos - 1))
        children: list[_PyNode] = [type_node]
        while self.pos < self.n and self._peek_txt() not in (";", "}", ")"):
            if self.tokens[self.pos][0] != _TOK_IDENT:
                self.pos += 1
                continue
            name_tok = self.tokens[self.pos]
            self.pos += 1
            n_node = self._make_node("identifier", name_tok[2], name_tok[2] + len(name_tok[1]))
            d_children, d_fields = [n_node], {"name": n_node}
            if self._match("="):
                val = self._parse_expr()
                if val is not None:
                    d_children.append(val)
                    d_fields["value"] = val
            children.append(self._make_node("variable_declarator", name_tok[2], self._tok_end(self.pos - 1), d_children, d_fields))
            if not self._match(","):
                break
        self._match(";")
        return self._make_node("local_variable_declaration", s_char, self._tok_end(self.pos - 1), children, {"type": type_node})

    def _parse_expr_stmt(self) -> _PyNode:
        s_char = self.tokens[self.pos][2]
        expr = self._parse_expr()
        if expr is None and self.pos < self.n:
            self.pos += 1
        self._match(";")
        return self._make_node("expression_statement", s_char, self._tok_end(self.pos - 1), [expr] if expr else [])

    def _parse_expr(self) -> _PyNode | None:
        left = self._parse_ternary()
        if left is None or self._peek_txt() not in _ASSIGN_OPS:
            return left
        op_tok = self.tokens[self.pos]
        self.pos += 1
        op_node = self._make_node("operator", op_tok[2], op_tok[2] + len(op_tok[1]))
        right = self._parse_expr()
        children = [left, op_node] + ([right] if right else [])
        fields = {"left": left, "operator": op_node, **({"right": right} if right else {})}
        return self._make_node("assignment_expression", self._to_char(left.start_byte), self._tok_end(self.pos - 1), children, fields)

    def _parse_ternary(self) -> _PyNode | None:
        cond = self._parse_binary(1)
        if cond is None or not self._match("?"):
            return cond
        cons = self._parse_expr()
        alt = self._parse_ternary() if self._match(":") else None
        children = [c for c in (cond, cons, alt) if c is not None]
        fields = {k: v for k, v in (("condition", cond), ("consequence", cons), ("alternative", alt)) if v is not None}
        return self._make_node("ternary_expression", self._to_char(cond.start_byte), self._tok_end(self.pos - 1), children, fields)

    def _parse_binary(self, min_prec: int) -> _PyNode | None:
        left = self._parse_unary()
        if left is None:
            return None
        while self.pos < self.n:
            prec = _BINARY_PREC.get(self._peek_txt())
            if prec is None or prec < min_prec:
                break
            op_tok = self.tokens[self.pos]
            self.pos += 1
            op_node = self._make_node("operator", op_tok[2], op_tok[2] + len(op_tok[1]))
            right = self._parse_binary(prec + 1)
            if right is None:
                break
            left = self._make_node(
                "binary_expression", self._to_char(left.start_byte), self._to_char(right.end_byte),
                [left, op_node, right], {"left": left, "operator": op_node, "right": right},
            )
        return left

    def _try_parse_cast(self) -> _PyNode | None:
        close_p = _ir._skip_balanced(self.tokens, self.pos, "(", ")")
        inner = self.tokens[self.pos + 1 : close_p]
        if not inner or close_p + 1 >= self.n:
            return None
        is_prim = inner[0][1] in _PRIMITIVE_TYPES and all(t[1] in ("[", "]") for t in inner[1:])
        is_ref = inner[0][0] == _TOK_IDENT and inner[0][1][0].isupper() and len(inner) == 1
        if not (is_prim or is_ref) or self.tokens[close_p + 1][1] in _CAST_FOLLOW_BLOCK:
            return None
        s_char = self.tokens[self.pos][2]
        t_node = self._make_node("type", inner[0][2], inner[-1][2] + len(inner[-1][1]))
        self.pos = close_p + 1
        val = self._parse_unary()
        if val is None:
            return t_node
        return self._make_node("cast_expression", s_char, self._to_char(val.end_byte), [t_node, val], {"type": t_node, "value": val})

    def _parse_unary(self) -> _PyNode | None:
        txt = self._peek_txt()
        if txt == "(":
            cast_node = self._try_parse_cast()
            if cast_node is not None:
                return cast_node
        if txt in ("!", "-", "+", "~", "++", "--"):
            s_char = self.tokens[self.pos][2]
            self.pos += 1
            operand = self._parse_unary()
            return self._make_node("unary_expression", s_char, self._tok_end(self.pos - 1), [operand] if operand else [])
        return self._parse_postfix()

    def _parse_postfix(self) -> _PyNode | None:
        node = self._parse_primary()
        while node is not None and self.pos < self.n:
            txt = self._peek_txt()
            if txt == "(":
                node = self._wrap_call(None, node)
            elif txt == ".":
                self.pos += 1
                if self.pos >= self.n or self.tokens[self.pos][0] != _TOK_IDENT:
                    break
                m_tok = self.tokens[self.pos]
                self.pos += 1
                m_node = self._make_node("identifier", m_tok[2], m_tok[2] + len(m_tok[1]))
                if self._peek_txt() == "(":
                    node = self._wrap_call(node, m_node)
                else:
                    node = self._make_node("field_access", self._to_char(node.start_byte), m_tok[2] + len(m_tok[1]), [node, m_node], {"object": node, "field": m_node})
            elif txt == "[":
                self._skip_balanced("[", "]")
                node = self._make_node("array_access", self._to_char(node.start_byte), self._tok_end(self.pos - 1), [node])
            elif txt in ("++", "--"):
                self.pos += 1
            else:
                break
        return node

    def _wrap_call(self, obj_node: _PyNode | None, name_node: _PyNode) -> _PyNode:
        arg_start = self.tokens[self.pos][2]
        self._match("(")
        args: list[_PyNode] = []
        while self.pos < self.n and self._peek_txt() != ")":
            arg = self._parse_expr()
            if arg is not None:
                args.append(arg)
            elif not self._match(","):
                self.pos += 1
                continue
            self._match(",")
        arg_end = self._tok_end(self.pos) if self.pos < self.n else arg_start + 1
        self._match(")")
        args_node = self._make_node("argument_list", arg_start, arg_end, args)
        s_char = self._to_char((obj_node or name_node).start_byte)
        children = [c for c in (obj_node, name_node, args_node) if c is not None]
        fields = {"name": name_node, "arguments": args_node, **({"object": obj_node} if obj_node else {})}
        return self._make_node("method_invocation", s_char, arg_end, children, fields)

    def _parse_primary(self) -> _PyNode | None:
        if self.pos >= self.n or self._peek_txt() in (";", "}", ")"):
            return None
        kind, txt, s_char = self.tokens[self.pos]
        e_char = s_char + len(txt)
        if kind == _TOK_STR:
            self.pos += 1
            return self._make_node("text_block" if txt.startswith('"""') else "string_literal", s_char, e_char)
        if txt == "(":
            self.pos += 1
            inner = self._parse_expr()
            e_char = self._tok_end(self.pos) if self.pos < self.n else e_char
            self._match(")")
            return self._make_node("parenthesized_expression", s_char, e_char, [inner] if inner else [])
        if txt == "new":
            return self._parse_new_expr()
        self.pos += 1
        if kind == _TOK_IDENT:
            return self._make_node("identifier", s_char, e_char)
        if txt[0].isdigit():
            if txt.startswith(("0x", "0X")):
                ntype = "hex_integer_literal"
            elif "." in txt or txt.endswith(("f", "F", "d", "D")):
                ntype = "decimal_floating_point_literal"
            else:
                ntype = "decimal_integer_literal"
            return self._make_node(ntype, s_char, e_char)
        return self._make_node("token", s_char, e_char)

    def _parse_new_expr(self) -> _PyNode:
        s_char = self.tokens[self.pos][2]
        self.pos += 1
        end_t = self._scan_type_end(self.pos)
        if end_t > self.pos:
            self.pos = end_t
        children: list[_PyNode] = []
        if self._match("("):
            while self.pos < self.n and self._peek_txt() != ")":
                arg = self._parse_expr()
                if arg is not None:
                    children.append(arg)
                elif not self._match(","):
                    self.pos += 1
                    continue
                self._match(",")
            self._match(")")
        return self._make_node("object_creation_expression", s_char, self._tok_end(self.pos - 1), children)


def parse_java_fallback(source_bytes: bytes) -> _PyNode:
    return _JavaFallbackParser(source_bytes).parse_program()
