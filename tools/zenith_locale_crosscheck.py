# 【模块职责】复核候选中文覆盖表在真实 XML 与只读 SDB 词条中的解析结果，不读取玩家存档。
# 【上游入口与下游输出】接受规范静态资源、独立生成的中文表和新增回执路径；只输出统计及摘要，不导出原文。
# 【线程模型与不变量】严格区分 XML 诊断视图、字节词条、真实字段和真机字形，不修改服务端数据。
# 【安全修改指南（供人类与轻量 AI 阅读）】地区文件先行；文档损坏沿用原严格失败清单，按哈希锁定输入，未知键不等于显示缺字。

from argparse import ArgumentParser
from collections import Counter
from hashlib import sha256
import json
from pathlib import Path
import re

import zenith_quest_text_inventory as survey
import zenith_quest_text_sdb as sdb
import zenith_quest_text_xml as xml
import zenith_quest_verify as verify


JAMO = re.compile(r"[\u1100-\u11ff\u3130-\u318f\ua960-\ua97f\uac00-\ud7ff\uffa0-\uffdc]")
XML_SHA = "188bb5d669b0255439e358bcf41db0ba826f10a6b9e08280029dd1d9efadac85"
SDB_SHA = "125a03fb582ef7744f06ff427be8caea1e9cd47de3fa1e6d91a479bc7844e060"
ZH_SHA = "9f1dc8c1c6980110180caaf0334969329fd8964a6ca3dd43f439c024f8516a07"
BASE_SHA = "69c87a113450f830e90b937b2172aa68b8d4ad57364b3f1c39991dab5cddb33c"

OVERLAY_SHA = "8d86bd8b5f1bdddaa3c9668c8674b6673e33a9278dc9a6e0c97679f9eb3dc011"

UI_SHA = "de4ec54d82d8e7f7781227961e6082fdd322d45692d76bc0cf36548de79bfe9f"


def check_candidate(path):
    value = verify.sha256(path)
    if value not in (OVERLAY_SHA, UI_SHA):
        raise ValueError("Projected dictionary differs from the reviewed translation set")
    return value


def arguments():
    parser = ArgumentParser(description="Compare projected language keys against the original static corpus only.")
    for argument in ("resource", "database", "overlay", "report"):
        parser.add_argument("--" + argument, type=Path, required=True)
    args = parser.parse_args()
    for name in ("resource", "database", "overlay"):
        setattr(args, name, getattr(args, name).resolve(strict=True))
    if args.overlay.name != "FontConfig_zh-Hans.txt" or args.overlay.stat().st_size > 40 * 1024 * 1024:
        parser.error("Unexpected candidate dictionary")
    for root in (args.resource, args.database, verify.ROOT):
        if args.report.resolve().is_relative_to(root):
            parser.error("Store the aggregate receipt outside the input and source trees")
    if args.report.exists():
        parser.error("Choose a new report")
    return args


def digest(root, files):
    key = sha256()
    for file in sorted(files, key=lambda p: p.relative_to(root).as_posix()):
        relative = file.relative_to(root).as_posix()
        key.update(f"{relative}\t{verify.sha256(file)}\n".encode())
    return key.hexdigest()


def frozen(args):
    root, sources, databases = survey.inputs(args)
    if digest(root, sources) != XML_SHA or digest(args.database, databases) != SDB_SHA:
        raise ValueError("Static corpus identity changed")
    current = verify.sha256(root / "FontConfig_zh-Hans.txt")
    if current != ZH_SHA or verify.sha256(root / "FontConfig.txt") != BASE_SHA:
        raise ValueError("Locale basis changed")
    return root, sources, databases, check_candidate(args.overlay)


def vocabulary(prior, current, overlay):
    added = current.keys() - prior.keys()
    changed = [key for key, value in prior.items() if current.get(key) != value]
    if not prior.keys() <= current.keys() or len(prior) != 292721:
        raise ValueError("Missing original dictionary keys")
    direct = {key for key in added if JAMO.search(key)}
    named = {key for key in added if key.startswith("UiAs.")}
    observed = (len(direct), len(named), len(added))
    expected = {OVERLAY_SHA: (688, 0, 688), UI_SHA: (725, 48, 773)}
    if len(changed) != 120 or observed != expected[overlay]:
        raise ValueError("Review patch scope")
    if any(JAMO.search(text) or "\ufffd" in text or "???" in text for text in current.values()):
        raise ValueError("Unresolved dictionary value")
    return {"added": len(added), "updated": len(changed), "total": len(current)}, added


def primary(file):
    return file.name.endswith("_CN.xml")


def xml_projection(root, files, current, base, aliases, overlay):
    ordered = sorted(files, key=lambda f: (not primary(f), f.as_posix()))
    stats, keys = xml.scan(root, ordered, current, base)
    data_keys = aliases & keys
    if len(data_keys) != 688:
        raise ValueError("Missing XML definitions")
    result, refs = projection_receipt(stats, keys, files, current, data_keys)
    if overlay == UI_SHA:
        result["interfaceOnly"] = len(aliases - keys)
    return result, refs


def projection_receipt(stats, keys, files, current, aliases):
    if not aliases <= keys:
        raise ValueError("Added aliases not present in XML")
    counts = stats["bySource"]["all"]["counts"]
    translated = stats["bySource"]["all"]["translations"]
    unresolved = [key for key in keys if xml.resolve(key, current)[0] is None]
    if counts["unresolvedHangul"] or translated["hangulFields"] or any(JAMO.search(key) for key in unresolved):
        raise ValueError("Korean locale fields not mapped")
    detail = {
        "files": stats["files"], "strict": stats["strictFiles"], "diagnostic": sorted(stats["failures"]),
        "cnFiles": sum(map(primary, files)), "cn": stats["bySource"]["cnFile"],
        "summary": stats["bySource"]["all"], "unmappedDistinct": len(unresolved),
        "unmappedInAlternative": stats["unresolvedInBase"],
        "unmappedDigest": stats["unresolvedDigest"],
    }
    return detail, keys


class Compare(sdb.Scanner):
    def __init__(self, current, base, keys, aliases):
        super().__init__(current, base, keys)
        self.aliases = aliases
        self.long_aliases = set(self.long) & aliases
        self.matched = set()

    def classify(self, offset, key, counts):
        super().classify(offset, key, counts)
        if key in self.aliases:
            region = "prefix" if offset == 0 else "body"
            counts[region + "AddedAlias"] += 1
            if offset != 0:
                self.matched.add(key)


def binary_projection(files, tables):
    totals = Counter()
    by_table = {}
    for path in files:
        for name, counters in sdb.scan_file(path, tables).items():
            if name in by_table:
                raise ValueError("Overlapping table")
            totals.update(counters)
            by_table[name] = counters
    if len(by_table) != 140 or totals["rows"] != 212601 or totals["bytes"] != 473703424:
        raise ValueError("Unexpected record population")
    if totals["bodyXmlNotDirectHangul"] or totals["bodyZhValueHangul"]:
        raise ValueError("Unresolved localized token")
    return {
        "files": len(files), "tables": len(by_table), "counters": totals, "byTable": by_table,
        "aliasesInBody": len(tables.matched), "aliasKeysLongerThanScan": len(tables.long_aliases),
        "meaning": "A terminated length-prefixed match is not proof of client display or field identity.",
    }


def verify_overlay(args):
    snapshot = frozen(args)
    root, files, databases, overlay = snapshot
    current = xml.dictionary(args.overlay)
    prior = xml.dictionary(root / "FontConfig_zh-Hans.txt")
    base = xml.dictionary(root / "FontConfig.txt")
    delta, aliases = vocabulary(prior, current, overlay)
    projection, refs = xml_projection(root, files, current, base, aliases, overlay)
    print("XML", projection["summary"]["counts"], flush=True)
    binary = binary_projection(databases, Compare(current, base, refs, aliases))
    print("SDB", binary["counters"], flush=True)
    if frozen(args) != snapshot:
        raise ValueError("Source changed during read")
    return {
        "sources": {"xml": XML_SHA, "sdb": SDB_SHA, "base": BASE_SHA, "zh": ZH_SHA, "overlay": overlay},
        "fields": projection, "binary": binary, "dictionary": delta,
        "formalAcceptance": False, "visibleGlyphsVerified": False, "strictXmlComplete": False,
        "limits": "Includes diagnostic XML views. Nonlocale fields and some keys remain unresolved.",
    }


def main():
    args = arguments()
    result = verify_overlay(args)
    with args.report.open("x", encoding="utf-8") as output:
        json.dump(result, output, sort_keys=True, indent=2)
        output.write("\n")
    print("projected locale fields only", verify.sha256(args.report))


if __name__ == "__main__":
    main()
