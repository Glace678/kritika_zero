# 【模块职责】对正式业务源做语法树审计，定位硬编码、偏好写入和空实现。
# 【上游入口与下游输出】门禁读取服务端及扩展层源文件，输出相对路径、行号及发现原因。
# 【线程模型与不变量】只读；缺语法、缺文件、解析损坏均不算通过。
# 【安全修改指南（供人类与轻量 AI 阅读）】补规则后运行 python tools/test_zenith_gates.py，再人工核对命中处调用链。

from pathlib import Path
import re

from readability_lint import grammar


LANGUAGES = {
    ".java": "java", ".cs": "c_sharp", ".cpp": "cpp", ".hpp": "cpp",
    ".h": "cpp", ".js": "javascript", ".mjs": "javascript",
}
MAGIC = {"BestAlly", "PetFood_Basic", "P12_LUCKY_EVENT"}
MAGIC_KEYS = {"OwnerLevel": "60", "WonTeamType": "1"}
MAGIC_FIELDS = {"MONSTER_MAX_HP": "100", "WAVE_LAST_PLAYER": "494673"}
DEBT = re.compile(
    r"\b(?:TO" r"DO|FIX" r"ME|place" r"holder|st" r"ub|simp" r"lified|mo" r"ck|"
    r"UnsupportedOperation" r"Exception)\b", re.IGNORECASE,
)
PRODUCTION = {
    "server-source/src/main/java", "kritika_client_toolkit", "native_runtime_bridge",
    "engine_physics_next", "gm_app", "model_viewer_upgrade", "vfx_engine_next", "zenith",
    "kritika_test/tools", "cross_platform_runtimes",
}


def walk(node):
    pending = [node]
    while pending:
        node = pending.pop()
        yield node
        pending.extend(reversed(node.named_children))


def content(node):
    if node is None:
        return ""
    return node.text.decode("utf-8", errors="strict")


def field(node, name):
    return content(node.child_by_field_name(name))


def literal(node):
    text = content(node)
    if node.type in {"string_literal", "string", "verbatim_string_literal"}:
        return text.strip('"')
    if node.type in {"decimal_integer_literal", "integer_literal", "number_literal"}:
        return text.replace("_", "").rstrip("Ll")
    if node.type in {"decimal_floating_point_literal", "float_literal"}:
        return text.replace("_", "").rstrip("fFdD").removesuffix(".0")
    return ""


def magic_values(node):
    value = literal(node)
    if value in MAGIC or value == "494673":
        return [value]
    if node.type in {"argument_list", "arguments"}:
        arguments = node.named_children
        if len(arguments) >= 2:
            key = literal(arguments[0])
            if key in MAGIC_KEYS and literal(arguments[1]) == MAGIC_KEYS[key]:
                return [key]
    if node.type == "variable_declarator":
        key = field(node, "name")
        if key in MAGIC_FIELDS:
            children = walk(node.child_by_field_name("value") or node)
            return [key for child in children if literal(child) == MAGIC_FIELDS[key]]
    return []


def position(node):
    return node.start_point.row + 1


def method_name(node):
    parent = node.parent
    while parent is not None:
        if parent.type in {"method_declaration", "constructor_declaration", "function_definition"}:
            return field(parent, "name") or field(parent, "declarator")
        parent = parent.parent
    return "<file>"


def scan_tree(source, language, path):
    root = grammar(language).parse(source).root_node
    issues = []
    if root.has_error:
        issues.append(["syntax", path, 1, "incomplete tree"])
    for node in walk(root):
        for value in magic_values(node):
            issues.append(["magic", path, position(node), value])
        if node.type in {"method_invocation", "invocation_expression"}:
            name = field(node, "name") or field(node, "function")
            if name.endswith("putPreference"):
                issues.append(["preference", path, position(node), method_name(node)])
        if node.type in {"method_declaration", "function_definition", "catch_clause"}:
            body = node.child_by_field_name("body")
            if body is not None and not any("comment" not in c.type for c in body.named_children):
                issues.append(["empty", path, position(node), field(node, "name")])
    return issues


def relevant(path, base):
    if any(part in {".git", "node_modules", "__pycache__"} for part in path.relative_to(base).parts):
        return False
    return path.is_file() and path.suffix in set(LANGUAGES) | {".py", ".md", ".ps1", ".cmd", ".lua"}


def scan_source(root):
    rows = []
    files = 0
    parsed = 0
    for path in sorted(root.rglob("*")):
        if not relevant(path, root):
            continue
        rel = path.relative_to(root).as_posix()
        files += 1
        if path.is_symlink():
            rows.append(["syntax", rel, 1, "symbolic link"])
            continue
        data = path.read_bytes()
        for index, line in enumerate(data.decode("utf-8-sig", errors="replace").splitlines(), 1):
            for hit in DEBT.finditer(line):
                rows.append(["debt", rel, index, hit.group()])
        if path.suffix not in LANGUAGES:
            continue
        if not any(rel.startswith(prefix + "/") for prefix in PRODUCTION):
            continue
        parsed += 1
        rows.extend(scan_tree(data, LANGUAGES[path.suffix], rel))
    return {"files": files, "trees": parsed, "issues": rows}
