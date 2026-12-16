# 【模块职责】核验五个语言版本的物品名称索引和空字典，不把文本主键错算成 SDBM。
# 【上游入口与下游输出】接收已与归档核对过的静态文件，返回按语言的行数和规范化行摘要。
# 【线程模型与不变量】只读原件，SQL 只引用核过形状的列与类别；使用内存表逐值、逐类型回装比较。
# 【安全修改指南（供人类与轻量 AI 阅读）】先跑 test_zenith_sdb_archive.py；空字典不等于有检索内容，摘要不输出物品名称。

from contextlib import closing
import hashlib
import sqlite3

from zenith_sdb_gate import LIMIT, U32, decode, compare, need, open_static, receipt_value
from zenith_sdb_gate import select_cols, sha, sql_name


LANGUAGES = ("en-en", "ja-jp", "ko-kr", "zh-hans", "zh-hant")
CATEGORIES = (("Category", "varchar(32)", 1),)
NAMES = (("word", "nvarchar(100)", 1), ("id", "nvarchar(100)", 0),
         ("istemplate", "bit", 0), ("autoComplete", "bit", 0), ("visibleinDictionary", "bit", 0))
DICTIONARY = (("Hash", "INTEGER", 1), ("SerializedBinary", "BLOB", 0), ("Word", "TEXT", 0),
              ("BigClass", "TEXT", 0), ("MiddleClass", "TEXT", 0), ("SmallClass", "TEXT", 0),
              ("Grade", "INTEGER", 0), ("Level", "INTEGER", 0))
FILES = {name + "_" + lang for lang in LANGUAGES for name in ("ItemName", "ItemDictionary")}


def categories(db, tables):
    need("tblCategory" in tables, "Missing category index")
    groups = set()
    for name, in db.execute("SELECT Category FROM tblCategory"):
        need(type(name) is str and 1 <= len(name) <= 32, "Invalid category size")
        need(name.isascii() and name.isdecimal(), "Nondecimal category")
        need(name not in groups and len(groups) < 65536, "Repeated or excessive categories")
        groups.add(name)
    need(groups and tables == groups | {"tblCategory"}, "Category index and word tables disagree")
    definitions = dict.fromkeys(groups, NAMES)
    definitions["tblCategory"] = CATEGORIES
    return definitions


def column_set(db, name):
    query = "SELECT name,type,pk,hidden FROM pragma_table_xinfo(?)"
    observed = list(db.execute(query, (name,)))
    need(all(row[3] == 0 for row in observed), "Unexpected hidden field")
    return tuple(row[:3] for row in observed)


def checked_tables(db, filename):
    query = "SELECT type,name FROM sqlite_schema WHERE type!='index'"
    tables = set()
    for kind, name in db.execute(query):
        need(kind == "table", "Unexpected localized object")
        tables.add(name)
    need(filename in FILES, "Unknown language index")
    if filename.startswith("ItemDictionary_"):
        need(tables == {filename}, "Invalid dictionary schema")
        return {filename: DICTIONARY}
    return categories(db, tables)


def word_record(row, schema):
    if schema == NAMES:
        need(type(row[0]) is str and type(row[1]) is str, "Nontext word or identifier")
        need(all(type(value) is int and value in (0, 1) for value in row[2:5]), "Unexpected word flag")
    if schema == DICTIONARY:
        raise ValueError("Populated dictionary needs its own key and value contract")
    return receipt_value(row, len(schema))


def verify_batch(mem, batch, schema, readback):
    mem.execute("DELETE FROM rt")
    placeholders = ",".join("?" for _ in schema)
    values = (decode(image, len(schema)) for image, _ in batch)
    mem.executemany("INSERT INTO rt VALUES(" + placeholders + ")", values)
    compare(batch, mem.execute(readback), len(schema))


def localized_memory(mem, db, schema):
    # BINARY 比较的是存储编码中的字节，UTF-16le 的次序会与默认 UTF-8 不同。
    encoding = db.execute("PRAGMA encoding").fetchone()[0]
    need(encoding in ("UTF-8", "UTF-16le", "UTF-16be"), "Unrecognized text encoding")
    mem.execute("PRAGMA encoding='" + encoding + "'")
    definitions = []
    for name, kind, primary in schema:
        field = sql_name(name) + " " + kind
        if primary:
            field += " PRIMARY KEY"
        definitions.append(field)
    mem.execute("CREATE TABLE rt(" + ",".join(definitions) + ")")
    need(mem.execute("PRAGMA encoding").fetchone()[0] == encoding, "Encoding not preserved")


def table_digest(db, name, schema, digest):
    need(column_set(db, name) == schema, "Different localized column contract")
    projection = "SELECT " + select_cols(schema) + " FROM "
    ordering = " ORDER BY " + sql_name(schema[0][0]) + " COLLATE BINARY"
    digest.update(name.encode("ascii") + b"\0")
    count = 0
    batch = []
    size = 0
    with closing(sqlite3.connect(":memory:")) as mem:
        localized_memory(mem, db, schema)
        readback = projection + "rt" + ordering
        for row in db.execute(projection + sql_name(name) + ordering):
            pair = word_record(row, schema)
            weight = len(pair[0])
            need(weight <= LIMIT, "Language row size bound")
            if batch and size + weight > LIMIT:
                verify_batch(mem, batch, schema, readback)
                batch, size = [], 0
            batch.append(pair)
            size += weight
            digest.update(U32.pack(weight))
            digest.update(pair[0])
            count += 1
        if batch:
            verify_batch(mem, batch, schema, readback)
    digest.update(U32.pack(count))
    return count


def audit(path, fingerprint):
    need(path.is_file() and not path.is_symlink() and path.name in FILES, "Invalid language file")
    need(sha(path) == fingerprint, "Language input differs from archive")
    digest = hashlib.sha256()
    empty = 0
    count = 0
    with closing(open_static(path)) as db:
        db.execute("PRAGMA temp_store=MEMORY")
        db.setlimit(sqlite3.SQLITE_LIMIT_LENGTH, LIMIT + 256)
        need(list(db.execute("PRAGMA integrity_check")) == [("ok",)], "Damaged language index")
        encoding = db.execute("PRAGMA encoding").fetchone()[0]
        tables = checked_tables(db, path.name)
        for name, schema in sorted(tables.items()):
            records = table_digest(db, name, schema, digest)
            count += records
            empty += records == 0
    need(sha(path) == fingerprint, "Language input changed during scan")
    return dict(encoding=encoding, tables=len(tables), empty=empty, rows=count, roundtrip_rows=count,
                typed_row_sha256=digest.hexdigest(), source_sha256=fingerprint)
