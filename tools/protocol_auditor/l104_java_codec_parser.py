# 模块职责：静态抽取 Java *NativeCodec.java 中的容器头、结构头与方法委托，供三源交叉校验使用。
# 上游入口：由 tools/protocol_auditor/l104_s2c_wire_diff_pr1430.py 调用，只读扫描 Java 源码目录。
# 线程模型：纯函数无状态解析，逐文件提取字节序列声明与精确行号区间。
# 修改指南：扩展新编解码器语法支持后运行 pytest tools/protocol_auditor/test_l104_s2c_wire_diff_pr1430.py 验证。

"""Static extractor for Java *NativeCodec.java wire container and struct headers."""

from dataclasses import dataclass
from pathlib import Path
import re

from l104_s2c_sources import ARRAY_TYPE_TAG, MAP_TYPE_TAG, hash16


@dataclass(frozen=True)
class JavaFieldSpec:
    name: str
    kind: str
    type_tag: int
    nesting_depth: int
    inner_type_tags: tuple[int, ...]
    source_path: str
    line_start: int
    line_end: int
    callee_path: str = ""
    callee_line_start: int = 0
    callee_line_end: int = 0


@dataclass(frozen=True)
class JavaMethodBody:
    class_name: str
    method_name: str
    source_path: str
    line_start: int
    line_end: int
    body: str


@dataclass(frozen=True)
class JavaOpcodeCodec:
    opcode: int
    source_path: str
    line_start: int
    line_end: int
    fields: tuple[JavaFieldSpec, ...]


METHOD_DECL_RE = re.compile(
    r"(?:(?:public|private|protected)\s+)?static\s+void\s+(\w+)\s*\([^)]*\)\s*\{"
)
EMPTY_ENTRY_RE = re.compile(r"Map\.entry\(\s*(\d+)\s*,\s*List\.of\(([^)]*)\)\s*\)", re.S)
WIRE_LIST_RE = re.compile(r"\b\w+\.list\(\s*\"([^\"]+)\"\s*,\s*(\d+)\s*,")
WIRE_LIST_VAR_RE = re.compile(r"\b\w+\.list\(\s*([a-zA-Z_]\w*)\s*,\s*(\d+)\s*,")
WIRE_LIST_NAMED_RE = re.compile(r"\b\w+\.list\(\s*\"([^\"]+)\"\s*,\s*[^,]+,\s*(\d+)\s*,")
WIRE_OBJECT_RE = re.compile(
    r"\b\w+\.object\(\s*\"([^\"]+)\"\s*,\s*\"[^\"]+\"\s*,\s*(?:hash\(\s*\"([^\"]+)\"\s*\)|(\d+))"
)
WIRE_OBJECTS_RE = re.compile(r"\b\w+\.objects\(\s*\"([^\"]+)\"\s*,")
WIRE_STRINGS_RE = re.compile(r"\b\w+\.strings\(\s*\"([^\"]+)\"\s*\)")
EMPTY_CALL_RE = re.compile(r"(?:NativeItemCodec\.)?empty\(\s*\w+\s*,\s*\"([^\"]+)\"\s*,\s*(\d+)\s*\)")
WRITE_ARRAY_RE = re.compile(r"\bwriteArrayHeader\([^,]+,\s*\"([^\"]+)\"(?:\s*,\s*(\d+))?")
WRITE_MAP_RE = re.compile(r"\bwriteMapHeader\([^,]+,\s*\"([^\"]+)\"(?:\s*,\s*(\d+))?")
WRITE_STRUCT_RE = re.compile(r"\bwriteStructHeader\([^,]+,\s*\"([^\"]+)\"\s*,\s*(\d+)")
DELEGATE_CALL_RE = re.compile(r"\b([A-Z]\w+)\.(\w+)\(\s*wire(?:\s*,\s*\"([^\"]+)\")?\s*\)")


def _line_of_offset(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


def _find_matching_brace(text: str, open_idx: int) -> int:
    depth = 0
    for idx in range(open_idx, len(text)):
        ch = text[idx]
        if ch == "{":
            depth += 1
            continue
        if ch == "}":
            depth -= 1
        if depth == 0:
            return idx
    return len(text) - 1


def _extract_methods(text: str, class_name: str, source_path: str) -> dict[tuple[str, str], JavaMethodBody]:
    methods: dict[tuple[str, str], JavaMethodBody] = {}
    for match in METHOD_DECL_RE.finditer(text):
        method_name = match.group(1)
        brace_idx = match.end() - 1
        end_idx = _find_matching_brace(text, brace_idx)
        methods[(class_name, method_name)] = JavaMethodBody(
            class_name=class_name,
            method_name=method_name,
            source_path=source_path,
            line_start=_line_of_offset(text, match.start()),
            line_end=_line_of_offset(text, end_idx),
            body=text[brace_idx + 1 : end_idx],
        )
    return methods


def _tag_to_kind(type_tag: int) -> str:
    if type_tag == ARRAY_TYPE_TAG:
        return "array"
    if type_tag == MAP_TYPE_TAG:
        return "map"
    return "struct_hdr"


def _extract_nested_list_tags(snippet: str) -> tuple[int, tuple[int, ...]]:
    inner: list[int] = []
    for match in WIRE_LIST_NAMED_RE.finditer(snippet):
        inner.append(int(match.group(2)))
    for match in WIRE_LIST_RE.finditer(snippet):
        tag = int(match.group(2))
        if tag not in inner:
            inner.append(tag)
    return 1 + len(inner), tuple(inner)


def _append_field_spec(
    specs: list[JavaFieldSpec],
    seen: set[str],
    name: str,
    kind: str,
    tag: int,
    depth: int,
    inner: tuple[int, ...],
    body: str,
    base_line: int,
    pos: int,
    source_path: str,
    override_field: str,
) -> None:
    field_name = override_field or name
    if field_name in ("Value", "Key") or field_name in seen:
        return
    seen.add(field_name)
    line_no = base_line + body.count("\n", 0, pos)
    specs.append(JavaFieldSpec(field_name, kind, tag, depth, inner, source_path, line_no, line_no))


def _collect_list_calls(
    body: str,
    base_line: int,
    source_path: str,
    override_field: str,
    specs: list[JavaFieldSpec],
    seen: set[str],
) -> None:
    for match in WIRE_LIST_RE.finditer(body):
        tag = int(match.group(2))
        depth, inner = _extract_nested_list_tags(body[match.end() : match.end() + 400])
        _append_field_spec(
            specs, seen, match.group(1), _tag_to_kind(tag), tag, depth, inner,
            body, base_line, match.start(), source_path, override_field,
        )
    if override_field:
        for match in WIRE_LIST_VAR_RE.finditer(body):
            tag = int(match.group(2))
            depth, inner = _extract_nested_list_tags(body[match.end() : match.end() + 400])
            _append_field_spec(
                specs, seen, override_field, _tag_to_kind(tag), tag, depth, inner,
                body, base_line, match.start(), source_path, override_field,
            )


def _extract_direct_fields(
    body: str,
    base_line: int,
    source_path: str,
    override_field: str = "",
) -> list[JavaFieldSpec]:
    specs: list[JavaFieldSpec] = []
    seen: set[str] = set()
    _collect_list_calls(body, base_line, source_path, override_field, specs, seen)

    simple_patterns = [
        (EMPTY_CALL_RE, lambda m: (m.group(1), _tag_to_kind(int(m.group(2))), int(m.group(2)), 1)),
        (WIRE_OBJECTS_RE, lambda m: (m.group(1), "array", ARRAY_TYPE_TAG, 1)),
        (WIRE_STRINGS_RE, lambda m: (m.group(1), "array", ARRAY_TYPE_TAG, 1)),
        (
            WIRE_OBJECT_RE,
            lambda m: (m.group(1), "struct_hdr", hash16(m.group(2)) if m.group(2) else int(m.group(3)), 0),
        ),
        (
            WRITE_ARRAY_RE,
            lambda m: (m.group(1), "array", int(m.group(2)) if m.group(2) else ARRAY_TYPE_TAG, 1),
        ),
        (
            WRITE_MAP_RE,
            lambda m: (m.group(1), "map", int(m.group(2)) if m.group(2) else MAP_TYPE_TAG, 1),
        ),
        (WRITE_STRUCT_RE, lambda m: (m.group(1), "struct_hdr", int(m.group(2)), 0)),
    ]
    for pattern, extractor in simple_patterns:
        for match in pattern.finditer(body):
            name, kind, tag, depth = extractor(match)
            _append_field_spec(
                specs, seen, name, kind, tag, depth, (),
                body, base_line, match.start(), source_path, override_field,
            )
    return specs


def _resolve_delegated_fields(
    branch_body: str,
    branch_start: int,
    branch_end: int,
    source_path: str,
    methods: dict[tuple[str, str], JavaMethodBody],
) -> list[JavaFieldSpec]:
    resolved: list[JavaFieldSpec] = []
    for match in DELEGATE_CALL_RE.finditer(branch_body):
        callee = methods.get((match.group(1), match.group(2)))
        if callee is None:
            continue
        arg_name = match.group(3) or ""
        callee_fields = _extract_direct_fields(
            callee.body, callee.line_start, callee.source_path, override_field=arg_name
        )
        for cf in callee_fields:
            resolved.append(
                JavaFieldSpec(
                    name=cf.name,
                    kind=cf.kind,
                    type_tag=cf.type_tag,
                    nesting_depth=cf.nesting_depth,
                    inner_type_tags=cf.inner_type_tags,
                    source_path=source_path,
                    line_start=branch_start,
                    line_end=branch_end,
                    callee_path=callee.source_path,
                    callee_line_start=callee.line_start,
                    callee_line_end=callee.line_end,
                )
            )
    return resolved


def _extract_empty_fields_map(text: str, source_path: str) -> dict[int, JavaOpcodeCodec]:
    codecs: dict[int, JavaOpcodeCodec] = {}
    for match in EMPTY_ENTRY_RE.finditer(text):
        opcode = int(match.group(1))
        line_start = _line_of_offset(text, match.start())
        line_end = _line_of_offset(text, match.end())
        specs: list[JavaFieldSpec] = []
        for token in re.findall(r"\"([^\"]+:[^\"]+)\"", match.group(2)):
            fname, container = token.split(":", 1)
            tag = hash16(container)
            specs.append(
                JavaFieldSpec(
                    name=fname,
                    kind=_tag_to_kind(tag),
                    type_tag=tag,
                    nesting_depth=1,
                    inner_type_tags=(),
                    source_path=source_path,
                    line_start=line_start,
                    line_end=line_end,
                )
            )
        codecs[opcode] = JavaOpcodeCodec(opcode, source_path, line_start, line_end, tuple(specs))
    return codecs


def _extract_if_branches(
    text: str,
    source_path: str,
    methods: dict[tuple[str, str], JavaMethodBody],
) -> dict[int, JavaOpcodeCodec]:
    codecs: dict[int, JavaOpcodeCodec] = {}
    pattern = re.compile(r"(?:else\s+)?if\s*\(\s*\w+\s*==\s*(\d+)\s*\)\s*\{")
    for match in pattern.finditer(text):
        opcode = int(match.group(1))
        open_idx = match.end() - 1
        close_idx = _find_matching_brace(text, open_idx)
        body = text[open_idx + 1 : close_idx]
        trimmed_end = open_idx + 1 + len(body.rstrip())
        line_start = _line_of_offset(text, match.start())
        line_end = _line_of_offset(text, max(open_idx + 1, trimmed_end - 1))
        fields = _extract_direct_fields(body, line_start, source_path)
        fields.extend(_resolve_delegated_fields(body, line_start, line_end, source_path, methods))
        codecs[opcode] = JavaOpcodeCodec(opcode, source_path, line_start, line_end, tuple(fields))
    return codecs


def _extract_case_branches(
    text: str,
    source_path: str,
    methods: dict[tuple[str, str], JavaMethodBody],
) -> dict[int, JavaOpcodeCodec]:
    codecs: dict[int, JavaOpcodeCodec] = {}
    pattern = re.compile(r"case\s+(\d+)\s*:(.*?)(?=\bcase\s+\d+\s*:|\bdefault\s*:|\Z)", re.S)
    for match in pattern.finditer(text):
        opcode = int(match.group(1))
        line_start = _line_of_offset(text, match.start())
        line_end = _line_of_offset(text, match.end())
        body = match.group(2)
        fields = _extract_direct_fields(body, line_start, source_path)
        fields.extend(_resolve_delegated_fields(body, line_start, line_end, source_path, methods))
        if fields:
            codecs[opcode] = JavaOpcodeCodec(opcode, source_path, line_start, line_end, tuple(fields))
    return codecs


def _extract_single_opcode_class(
    text: str,
    source_path: str,
    methods: dict[tuple[str, str], JavaMethodBody],
) -> dict[int, JavaOpcodeCodec]:
    match = re.search(r"public\s+static\s+final\s+int\s+OPCODE\s*=\s*(\d+)\s*;", text)
    if not match:
        return {}
    opcode = int(match.group(1))
    line_start = 1
    line_end = len(text.splitlines())
    fields = _extract_direct_fields(text, 1, source_path)
    fields.extend(_resolve_delegated_fields(text, line_start, line_end, source_path, methods))
    return {opcode: JavaOpcodeCodec(opcode, source_path, line_start, line_end, tuple(fields))}


def parse_java_codecs(protocol_dir: Path, repo_root: Path | None = None) -> dict[int, JavaOpcodeCodec]:
    """Scan *NativeCodec.java files and return opcode-indexed container/struct specs."""
    files = sorted(protocol_dir.glob("*NativeCodec.java"))
    helper_file = protocol_dir / "NativeItemCodec.java"
    if helper_file.exists():
        files.append(helper_file)

    all_methods: dict[tuple[str, str], JavaMethodBody] = {}
    file_texts: list[tuple[Path, str, str]] = []
    for path in files:
        text = path.read_text(encoding="utf-8")
        display = str(path.relative_to(repo_root)) if repo_root else str(path)
        file_texts.append((path, display, text))
        all_methods.update(_extract_methods(text, path.stem, display))

    codecs: dict[int, JavaOpcodeCodec] = {}
    for path, display, text in file_texts:
        if path.name == "NativeItemCodec.java":
            continue
        codecs.update(_extract_empty_fields_map(text, display))
        codecs.update(_extract_case_branches(text, display, all_methods))
        codecs.update(_extract_if_branches(text, display, all_methods))
        codecs.update(_extract_single_opcode_class(text, display, all_methods))
    return codecs
