# 【模块职责】区分中文词典键、XML 明示的 locale 字段、资源名和普通字符串，避免把注释或路径当成 UI 漏译。
# 【上游入口与下游输出】供 zenith_quest_text_inventory.py 扫描原始文件，只输出来源、计数与摘要。
# 【线程模型与不变量】单线程只读；损坏文档的内存诊断严格分栏，不回写、不视为实际导入成功。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改 XML 容错规则时核对原始错误位置、分段身份及独立 DAO 对照。

from __future__ import annotations

from collections import Counter, defaultdict
import re
from xml.parsers import expat
from xml.etree import ElementTree

from zenith_quest_registration import digest


HANGUL = re.compile("[\uac00-\ud7a3]")
DECLARATIONS = {
    "EmeGeneralInfo.xml", "GuidePopupInfo.xml", "ItemCollectionInfo_CN.xml", "ParallelMazeInfo.xml",
    "PartyMiniGameInfo.xml", "Title/TitleInfo_CN.xml", "TransformCollectionInfo.xml",
}
EXCEPTIONS = DECLARATIONS | {
    "ItemDisassemblyInfo_CN.xml", "Item/EnchantInfo.xml", "ReturneeInfo.xml",
    "EventInfo.xml", "PeriodEventInfo.xml",
}


def translation(line):
    if not line.startswith("tr ") or len(line) < 8:
        return None
    start = line.find('"')
    end = line.find('"', start + 1)
    equals = line.find("=", end)
    first = line.find('"', equals)
    last = line.rfind('"')
    if min(start, end, equals, first, last) < 0 or start + 1 >= end or first >= last:
        return None
    value = line[first + 1:last].replace("\\n", "\n").replace('\\"', '"').replace("\\\\", "\\")
    return line[start + 1:end], value


def dictionary(path):
    lookup = {}
    with path.open(encoding="utf-8") as stream:
        for line in stream:
            pair = translation(line)
            if not pair:
                continue
            key, value = pair
            if key in lookup:
                raise ValueError("Review repeated translation key")
            lookup[key] = value
    return lookup


def resolve(key, lookup):
    if key in lookup:
        return lookup[key], "direct"
    if not key or "|" not in key:
        return None, "unresolved"
    values = [lookup.get(part) if part else "" for part in key.split("|")]
    if None in values:
        return None, "unresolved"
    return "|".join(values), "piped"


def text_marks(value):
    points = len(HANGUL.findall(value))
    return {
        "hangulFields": int(points > 0), "hangulPoints": points, "blank": int(not value.strip()),
        "replacement": value.count("\ufffd"), "squareReview": int("\u25a1" in value),
        "tripleQuestionReview": int("???" in value), "placeholderReview": int("UI_STRING_KEY_" in value),
    }


def vocabulary(lookup):
    marks = Counter()
    for value in lookup.values():
        marks.update(text_marks(value))
    return {"entries": len(lookup), "keyDigest": digest(lookup), **marks}


def no_doctype(*_):
    raise ValueError("DTD not allowed")


def parse(source, receiver=None):
    parser = expat.ParserCreate()
    parser.StartDoctypeDeclHandler = no_doctype
    if receiver:
        parser.StartElementHandler = receiver.element
        parser.CharacterDataHandler = receiver.data
    parser.Parse(source, True)


def split_enchant(text):
    main, tail = text.split("</allm>")
    main += "</allm>"
    extra = "<extra>" + tail + "</extra>"
    first = ElementTree.fromstring(main)[0]
    last = ElementTree.fromstring(extra)
    head = {row.find("Id").get("value") for row in first}
    suffix = {row.find("Id").get("value") for row in last}
    sizes = len(head), len(suffix)
    if sizes != (len(first), len(last)) or head & suffix or sizes != (440, 45):
        raise ValueError("Unexpected trailing item structure")
    return [("closedRoot", main), ("outsideRootFragment", extra)]


def repair_view(name, raw):
    encoding = "utf-16" if raw.startswith(b"\xff\xfe") else "utf-8-sig"
    text = raw.decode(encoding)
    if name in DECLARATIONS:
        return [("bomOverridesDeclaration", text)]
    if name == "Item/EnchantInfo.xml":
        return split_enchant(text)
    if name == "ItemDisassemblyInfo_CN.xml":
        prefix, header, data = text.partition("<?xml")
        if not header or re.sub(r"<!--.*?-->", "", prefix, flags=re.DOTALL).strip():
            raise ValueError("Expected only comments before the declaration")
        return [("commentsBeforeDeclaration", prefix + data.split("?>", 1)[1])]
    if name == "ReturneeInfo.xml" and text.count("<<!--") == 1:
        return [("extraLessThanBeforeComment", text.replace("<<!--", "<!--"))]
    if name in {"EventInfo.xml", "PeriodEventInfo.xml"}:
        marker = re.compile(r'\bvalue="[^"]*<[^"]*"')
        matches = marker.findall(text)
        if len(matches) != 1 or matches[0].count("<") != matches[0].count("<br"):
            raise ValueError("Expected literal break tags in one attribute")
        escaped = marker.sub(lambda m: m[0].replace("<", "&lt;"), text)
        return [("literalBreakInAttribute", escaped)]
    raise ValueError("Unknown XML parse error")


class Receiver:
    def __init__(self, lookup, refs):
        self.lookup = lookup
        self.refs = refs
        self.counts = Counter()
        self.marks = Counter()
        self.missing = Counter()

    def element(self, name, attributes):
        kind = attributes.get("type")
        value = attributes.get("value", "")
        if kind != "locale":
            if value and HANGUL.search(value):
                self.counts["resourceHangul" if kind == "resource" else "otherRawHangul"] += 1
            if value and value in self.lookup:
                self.counts["nonLocaleExactCoincidence"] += 1
            return
        self.counts["fields"] += 1
        if not value:
            self.counts["empty"] += 1
            return
        self.refs[value] += 1
        self.counts["keyContainsHangul"] += int(bool(HANGUL.search(value)))
        resolved, mode = resolve(value, self.lookup)
        self.counts[mode] += 1
        if resolved is None:
            self.missing[name] += 1
            self.counts["unresolvedHangul"] += int(bool(HANGUL.search(value)))
        else:
            self.marks.update(text_marks(resolved))

    def data(self, text):
        if text.strip():
            self.counts["characterDataPoints"] += len(text)
            self.counts["characterDataHangul"] += len(HANGUL.findall(text))

    def summary(self):
        count = sum(self.counts[name] for name in ("empty", "direct", "piped", "unresolved"))
        if count != self.counts["fields"] or self.counts["unresolved"] != self.missing.total():
            raise ValueError("Inconsistent locale field count")
        return {
            "counts": dict(self.counts), "translations": dict(self.marks),
            "unresolvedByTag": dict(self.missing),
        }


def sections(name, raw, failures):
    try:
        parse(raw)
        return [("strict", raw)]
    except expat.ExpatError as error:
        failures[name] = {"line": error.lineno, "column": error.offset, "error": expat.ErrorString(error.code)}
        return repair_view(name, raw)


def collect(target, row):
    for key, counts in row.items():
        target[key].update(counts)


def scan(root, files, lookup, alternate):
    groups = defaultdict(lambda: defaultdict(Counter))
    refs = Counter()
    failures = {}
    documents = {}
    for file in files:
        name = file.relative_to(root).as_posix()
        category = name.split("/")[0] if "/" in name else "root"
        catalog = "cnFile" if file.name.endswith("_CN.xml") else "otherFile"
        documents[name] = {}
        for label, source in sections(name, file.read_bytes(), failures):
            receiver = Receiver(lookup, refs)
            parse(source, receiver)
            row = receiver.summary()
            documents[name][label] = row
            for group in ("all", catalog, label, "directory/" + category):
                collect(groups[group], row)
    if set(failures) != EXCEPTIONS or len(files) != 1370:
        raise ValueError("Review changed XML catalog or parse exceptions")
    missing = {key for key in refs if resolve(key, lookup)[0] is None}
    subset = {key: lookup[key] for key in refs if key in lookup}
    detail = {
        "files": len(files), "strictFiles": len(files) - len(failures), "failures": failures,
        "bySource": groups, "documents": documents, "uniqueNonempty": len(refs),
        "distinctDirect": vocabulary(subset), "uniqueUnresolved": len(missing),
        "unresolvedDigest": digest(missing), "unresolvedInBase": len(missing & alternate.keys()),
        "unresolvedWithHangul": sum(bool(HANGUL.search(key)) for key in missing),
    }
    return detail, set(refs)
