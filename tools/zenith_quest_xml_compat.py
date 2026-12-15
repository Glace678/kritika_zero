# 【模块职责】按原始字节做有界 XML 词法对照，与内存 StAX 视图逐元素、逐属性、逐注释验证。
# 【上游入口与下游输出】输入真实 SdbImporter 的十二例冻结回执；只保存计数、分区及规范化事件哈希。
# 【线程模型与不变量】单线程只读；无正文落盘，不按散列预设解析结果，拒绝跳过未识别行。
# 【安全修改指南（供人类与轻量 AI 阅读）】执行 --help；新增例外先检查标记和转义，再复验独立词法器和反证。

from __future__ import annotations

import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import re
import struct
import tempfile

from zenith_quest_deltas import identical
from zenith_quest_receipt import parse_fields
from zenith_quest_text_xml import EXCEPTIONS
import zenith_quest_verify as verify


NAME = r"[A-Za-z_][A-Za-z_0-9.:-]*"
TOKEN = re.compile(
    r"(?P<white>\s+)|(?P<comment><!--.*?-->)|(?P<decl><\?xml\s+[^?]*\?>)"
    + rf"|(?P<end></{NAME}\s*>)|(?P<open><{NAME})", re.DOTALL,
)
ATTRIBUTE = re.compile(rf"""\s+({NAME})\s*=\s*(?:"([^"]*)"|'([^']*)')""")
CLOSE = re.compile(r"\s*(/?)>")
ENTITY = re.compile(r"&(amp|lt|gt|quot|apos|#[0-9]+|#x[0-9A-Fa-f]+);")
ESCAPES = {"amp": "&", "lt": "<", "gt": ">", "quot": '"', "apos": "'"}


def entity(match):
    label = match[1]
    if label.startswith("#x"):
        return chr(int(label[2:], 16))
    if label.startswith("#"):
        return chr(int(label[1:]))
    return ESCAPES[label]


def attr_text(raw, source, issues):
    if "&" in ENTITY.sub("", raw):
        raise ValueError("Unrecognized entity")
    if "<" in raw:
        marker = {"EventInfo.xml": "<br />", "PeriodEventInfo.xml": "<br>"}.get(source)
        if not marker or "<" in raw.replace(marker, ""):
            raise ValueError("Unrecognized raw markup")
        issues["literalBreaks"] += raw.count(marker)
    return ENTITY.sub(entity, raw.replace("\t", " ").replace("\n", " "))


class Lexical:
    def __init__(self, source):
        self.source = source
        self.stack = []
        self.counts = dict.fromkeys(("roots", "elements", "attributes", "comments", "items", "typed"), 0)
        self.issues = Counter()
        self.digest = hashlib.sha256()

    def emit(self, *tokens):
        for token in tokens:
            data = token.encode("utf-8")
            self.digest.update(struct.pack(">I", len(data)))
            self.digest.update(data)

    def end(self, name):
        if not self.stack or name != self.stack.pop():
            raise ValueError("Unbalanced document")
        self.emit("end", name)

    def start(self, name, text, position):
        fields = {}
        while match := ATTRIBUTE.match(text, position):
            if match[1] in fields:
                raise ValueError("Duplicate attribute")
            raw = match[2] if match[2] is not None else match[3]
            fields[match[1]] = attr_text(raw, self.source, self.issues)
            position = match.end()
        close = CLOSE.match(text, position)
        if not close:
            raise ValueError("Unconsumed attribute or malformed delimiter")
        self.counts["roots"] += int(not self.stack)
        self.counts["elements"] += 1
        self.counts["items"] += int(name == "item")
        self.counts["typed"] += int(name == "item" and "::" in fields.get("type", ""))
        self.counts["attributes"] += len(fields)
        self.stack.append(name)
        self.emit("start", name)
        for key, value in sorted(fields.items()):
            self.emit("attr", key, value)
        if close[1]:
            self.end(name)
        return close.end()

    def token(self, match, text):
        if match["white"]:
            return match.end()
        if match["open"]:
            return self.start(match[0][1:], text, match.end())
        if match["comment"]:
            self.counts["comments"] += 1
            self.emit("comment", match[0][4:-3])
        elif match["decl"]:
            if self.stack or self.counts["roots"] or self.issues["declarations"]:
                raise ValueError("Unexpected declaration placement")
            self.issues["declarations"] += 1
            self.issues["leadingComments"] = self.counts["comments"]
        elif match["end"]:
            self.end(match[0][2:-1].strip())
        else:
            raise ValueError("Unknown lexical item")
        return match.end()

    def read(self, original):
        text = original.replace("\r\n", "\n").replace("\r", "\n")
        position = 0
        while position < len(text):
            if self.source == "ReturneeInfo.xml" and text.startswith("<<!--", position):
                self.issues["extraLessThan"] += 1
                position += 1
            match = TOKEN.match(text, position)
            if not match:
                raise ValueError(f"Unconsumed raw token in {self.source} at {position}")
            position = self.token(match, text)
        if position != len(text) or self.stack or not self.counts["roots"]:
            raise ValueError("Truncated token stream")
        return {"semantic": self.source, **self.counts, "sha256": self.digest.hexdigest()}


def segments(name, raw):
    encoding = "utf-16" if raw.startswith(b"\xff\xfe") else "utf-8-sig"
    original = raw.decode(encoding)
    if name != "Item/EnchantInfo.xml":
        return {name: original}
    head, split, tail = original.partition("</allm>")
    if not split or split in tail or not tail.strip():
        raise ValueError("Cannot separate source fragments")
    return {name + "#closedRoot": head + split, name + "#outsideRoot": tail}


def raw_views(root, sources):
    expected = {}
    issues = {}
    for name, checksum in sources.items():
        file = root / name
        if file.resolve(strict=True) != file or file.stat().st_mode & 0o222:
            raise ValueError("Unsafe input")
        data = file.read_bytes()
        if hashlib.sha256(data).hexdigest() != checksum:
            raise ValueError("Source does not match raw import")
        for key, part in segments(name, data).items():
            lexer = Lexical(key)
            expected[key] = lexer.read(part)
            issues[key] = dict(lexer.issues)
    return expected, issues


def options():
    parser = argparse.ArgumentParser(description="Non-writing lexical comparison for the twelve XML inputs.")
    for name in ("resource", "reference", "work"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--reference-sha256", required=True)
    args = parser.parse_args()
    args.resource = args.resource.resolve(strict=True)
    args.reference = args.reference.resolve(strict=True)
    args.work = args.work.resolve()
    if args.reference.name != "quest-xml.json" or verify.sha256(args.reference) != args.reference_sha256:
        parser.error("Select a verified real-import receipt")
    if args.work.is_relative_to(args.resource) or args.work.is_relative_to(verify.ROOT):
        parser.error("Choose isolated work space")
    args.work.mkdir(parents=True, exist_ok=True)
    return args


def controls():
    first = '<item type="T::Test" value="x"/>'
    next_row = '<item value="y"/>'
    complete = "<doc>" + first + next_row + "</doc>"
    valid = Lexical("control").read(complete)
    variants = {
        "attr": complete.replace('value="x"', 'value="z"'),
        "missing": complete.replace(next_row, ""),
        "repeated": complete.replace(first, first + first),
        "order": "<doc>" + next_row + first + "</doc>",
    }
    for name, variant in variants.items():
        if Lexical("control").read(variant)["sha256"] == valid["sha256"]:
            raise ValueError("Mutation not detected: " + name)
    failures = ["<doc>?</doc>", "<doc><a></doc>", '<doc a="a" a="b"/>', '<doc v="&uncertain;"/>']
    for variant in failures:
        try:
            Lexical("control").read(variant)
        except ValueError:
            continue
        raise ValueError("Unrecognized syntax accepted")
    return {"semanticChanges": sorted(variants), "badSyntaxRejected": len(failures)}


def parse(lines, expected):
    seen = {}
    for line in lines:
        if not line.startswith("semantic="):
            continue
        row = parse_fields(line)
        name = row["semantic"]
        if name in seen:
            raise ValueError("Duplicate semantic sample")
        identical(row, expected.get(name), "Semantic change in " + name)
        seen[name] = row
    if set(seen) != set(expected):
        raise ValueError("Missing semantic sample")
    return seen


def rejection_tests(lines, expected):
    parts = [line for line in lines if line.startswith("semantic=")]
    first, *others = parts
    probes = {
        "duplicate": [first, *parts], "missing": others,
        "staleDigest": [first.replace("sha256=", "sha256=fault"), *others],
        "attributeCount": [first.replace("attributes=", "attributes=9"), *others],
    }
    rejected = {}
    for key, values in probes.items():
        try:
            parse(values, expected)
        except ValueError as failure:
            rejected[key] = str(failure)
            continue
        raise ValueError("Accepted altered semantic receipt: " + key)
    return rejected


def experiment(work, root, sources, test):
    classes = work / "classes"
    classes.mkdir()
    build = [
        verify.jdk("javac"), "-J-Xmx512m", "--release", "21", "-encoding", "UTF-8",
        "-proc:none", "-cp", str(classes), "-d", str(classes), str(test),
    ]
    execute = [
        verify.jdk("java"), "-Xmx512m", "-Dfile.encoding=UTF-8", f"-Djava.io.tmpdir={work}",
        "-cp", str(classes), "org.jfzr.world.quest.QuestXmlSemanticRegression", str(root),
        *(name + "=" + value for name, value in sorted(sources.items())),
    ]
    built = verify.run(work, "compile", build)
    checked = verify.run(work, "semantics", execute)
    return {"compile": built, "execute": checked}


def aggregate(rows, cases):
    groups = {}
    for partition in ("productionAccepted", "diagnosticOnly", "closedRoot", "outsideRoot"):
        groups[partition] = Counter()
    for name, row in rows.items():
        if "#" in name:
            partition = name.split("#", 1)[1]
        else:
            ok = cases[name]["ok"]
            partition = "productionAccepted" if ok else "diagnosticOnly"
            if ok and row["typed"] != cases[name]["rows"]:
                raise ValueError("Typed count differs from actual persisted row count")
        groups[partition].update({key: val for key, val in row.items() if type(val) is int})
        groups[partition]["views"] += 1
    if sum(group["views"] for group in groups.values()) != len(cases) + 1:
        raise ValueError("Check fragment separation")
    return groups


def main():
    args = options()
    reference = json.loads(args.reference.read_text(encoding="utf-8"))
    sources = reference["sources"]
    if set(sources) != EXCEPTIONS or set(reference["cases"]) != EXCEPTIONS:
        raise ValueError("Unexpected XML source set")
    work = Path(tempfile.mkdtemp(prefix="quest-compat-", dir=args.work))
    print(f"Evidence: {work}", flush=True)
    root = args.resource / "Common/Database"
    test = verify.TESTS / "QuestXmlSemanticRegression.java"
    result = {
        "scope": "In-memory StAX and raw lexical event equivalence only, not an import or runtime repair.",
        "formalAcceptance": False, "auditFiles": verify.audit(work), "sourceSha256": verify.sha256(test),
        "rawImportSha256": args.reference_sha256, "sourceFiles": sources,
        "method": "SHA-256 over length-prefixed UTF-8 start, sorted attributes, end and comment tokens.",
        "normalization": "XML line endings and attribute whitespace; whitespace-only formatting excluded.",
    }
    expected, issues = raw_views(root, sources)
    result.update(experiment(work, root, sources, test))
    lines = (work / "semantics.log").read_text(encoding="utf-8").splitlines()
    rows = parse(lines, expected)
    result["views"] = rows
    result["partitions"] = aggregate(rows, reference["cases"])
    result["lexicalNotes"] = issues
    result["controls"] = controls()
    result["negativeReceipts"] = rejection_tests(lines, expected)
    if verify.sha256(args.reference) != args.reference_sha256 or verify.sha256(test) != result["sourceSha256"]:
        raise ValueError("Changing source test or baseline")
    if any(verify.sha256(root / name) != checksum for name, checksum in sources.items()):
        raise ValueError("XML source changed during compatibility probe")
    output = work / "quest-compat.json"
    verify.save(output, result)
    print("semanticSha256", verify.sha256(output), "views", len(rows))
    print("diagnosticOnly", result["partitions"]["diagnosticOnly"])


if __name__ == "__main__":
    main()
