# 【模块职责】区分静态种子真正存储的 _cn 列与二进制里偶然出现的词典键；二者不能直接相加。
# 【上游入口与下游输出】从显式 138 个 SQLite 输入、静态种子和三表语义回执读取，汇总可核对的数量。
# 【线程模型与不变量】逐表只读，不落库，不读角色存档；二进制长度与终止符都匹配仍只能记作字节候选。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 zenith_quest_text_inventory.py；键长、表结构、三表校准变化须复查。

from __future__ import annotations

from collections import Counter
from contextlib import closing
import re
import sqlite3

from zenith_quest_registration import digest, readonly
from zenith_quest_text_xml import HANGUL, resolve, text_marks


PREFIX = re.compile(rb"[\x02-\xff]\0\0\0")
REFERENCE = {"QuestList": "questListSdb", "CinematicDialogInfo": "dialogSdb", "SubMissionInfo": "missionSdb"}


def quoted(name):
    return '"' + name.replace('"', '""') + '"'


def table_names(db):
    sql = "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name"
    return [item[0] for item in db.execute(sql)]


def require_alignment(db, lookup):
    count = 0
    for key, value in db.execute("SELECT key,zh FROM locale_text"):
        if key not in lookup or lookup[key] != value:
            raise ValueError("Static locale_text and dictionary differ")
        count += 1
    if count != len(lookup):
        raise ValueError("Incomplete locale_text")


def column_counts(db, table, column, lookup):
    counts = Counter()
    marks = Counter()
    sql = f"SELECT {quoted(column[:-3])}, {quoted(column)} FROM {quoted(table)}"
    for raw, stored in db.execute(sql):
        counts["cells"] += 1
        if stored:
            marks.update(text_marks(stored))
        if not raw:
            counts["empty"] += 1
            counts["extra"] += int(bool(stored))
            continue
        translation, mode = resolve(str(raw), lookup)
        counts[mode] += 1
        if translation is None:
            counts["extra"] += int(bool(stored))
            continue
        counts["aligned" if translation == stored else "different"] += 1
    if counts["direct"] + counts["piped"] != counts["aligned"] + counts["different"]:
        raise ValueError("Static translation totals disagree")
    return counts, marks


def static_columns(seed, lookup):
    tables = {}
    total = Counter()
    marks = Counter()
    with readonly(seed) as db:
        require_alignment(db, lookup)
        for name in table_names(db):
            columns = [row[1] for row in db.execute("PRAGMA table_info(" + quoted(name) + ")")]
            paired = [n for n in columns if n.endswith("_cn") and n[:-3] in columns]
            if not paired:
                continue
            if "src_file" not in columns and name != "character_template":
                raise ValueError("Refuse unknown source of localized columns")
            table = {}
            for column in paired:
                counts, issues = column_counts(db, name, column, lookup)
                total.update(counts)
                marks.update(issues)
                table[column] = {"counts": counts, "translations": issues}
            tables[name] = table
    size = sum(len(cols) for cols in tables.values())
    if len(tables) != 96 or size != 153:
        raise ValueError("Review static localized-column inventory")
    return {
        "localeTextRows": len(lookup), "tables": len(tables), "columns": size,
        "counts": total, "translations": marks, "byColumn": tables,
    }


def tokens(blob, lexicon):
    for marker in PREFIX.finditer(blob):
        start = marker.end()
        end = start + 2 * blob[marker.start()] - 2
        if blob[end:end + 2] != b"\0\0":
            continue
        key = lexicon.get(blob[start:end])
        if key is not None:
            yield marker.start(), key


class Scanner:
    def __init__(self, lookup, alternate, xml):
        self.lookup = lookup
        self.xml = xml
        self.alternate = alternate
        self.seen = set()
        keys = lookup.keys() | alternate.keys() | xml
        self.lexicon = {key.encode("utf-16-le"): key for key in keys}
        self.long = [key for raw, key in self.lexicon.items() if not 2 <= len(raw) <= 508]
        if any(key in lookup or key in alternate for key in self.long):
            raise ValueError("Dictionary outside scanner bounds")

    def classify(self, offset, key, counts):
        region = "prefix" if offset == 0 else "body"
        if key in self.lookup:
            counts[region + "Zh"] += 1
            counts[region + "ZhValueHangul"] += int(bool(HANGUL.search(self.lookup[key])))
            counts[region + "ZhXmlOverlap"] += int(key in self.xml)
            if offset != 0:
                self.seen.add(key)
        elif key in self.alternate:
            counts[region + "BaseOnly"] += 1
        else:
            counts[region + "XmlOnly"] += 1
        if key in self.xml and key not in self.lookup:
            counts[region + "XmlNotDirectZh"] += 1
            counts[region + "XmlNotDirectHangul"] += int(bool(HANGUL.search(key)))

    def table(self, db, table):
        columns = [row[1] for row in db.execute("PRAGMA table_info(" + quoted(table) + ")")]
        if columns not in (["Hash", "SerializedBinary"], ["Hash", "SerializedBinary", "ClassId"]):
            raise ValueError("Review binary schema")
        counts = Counter()
        for row in db.execute("SELECT * FROM " + quoted(table)):
            if len(row) == 3 and row[2]:
                counts["classIdText"] += 1
                counts["classIdHangul"] += int(bool(HANGUL.search(row[2])))
            counts["rows"] += 1
            counts["bytes"] += len(row[1])
            before = counts["bodyZh"]
            for offset, key in tokens(row[1], self.lexicon):
                self.classify(offset, key, counts)
            counts["rowsWithBodyZh"] += int(before != counts["bodyZh"])
        return counts


def scan_file(file, scanner):
    uri = file.resolve(strict=True).as_uri() + "?mode=ro&immutable=1"
    with closing(sqlite3.connect(uri, uri=True)) as db:
        db.execute("PRAGMA query_only=ON")
        db.execute("PRAGMA trusted_schema=OFF")
        tables = table_names(db)
        expected = {"ClassPreloadingList", "StagePreloadingList", "IdlePreloadingList"}
        if file.name != "Preload.db":
            expected = {file.stem}
        if set(tables) != expected:
            raise ValueError("Unexpected static database layout")
        return {name: scanner.table(db, name) for name in tables}


def scan(files, lookup, alternate, xml, calibrated):
    scanner = Scanner(lookup, alternate, xml)
    totals = Counter()
    results = {}
    matches = {}
    for file in files:
        for name, counts in scan_file(file, scanner).items():
            if name in results:
                raise ValueError("Duplicate binary table")
            totals.update(counts)
            results[name] = counts
            if name in REFERENCE:
                exact = calibrated["bySource"][REFERENCE[name]]["hits"]
                if counts["bodyZh"] != exact:
                    raise ValueError("Binary token count and semantic reference disagree")
                matches[name] = exact
    if len(results) != 140 or set(matches) != set(REFERENCE):
        raise ValueError("Missing binary source")
    return {
        "files": len(files), "tables": len(results), "emptyTables": sorted(k for k, v in results.items() if not v),
        "counts": totals, "typedBenchmarkHits": matches, "uniqueBodyZh": len(scanner.seen),
        "bodyZhDigest": digest(scanner.seen), "xmlOutsideLengthBound": len(scanner.long),
        "byTable": results,
    }
