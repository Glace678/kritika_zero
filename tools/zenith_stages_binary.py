# 【模块职责】不依赖 Java 或 XML 独立遍历原生 StageList 的扇区、门、对象和触发图，按有序语义生成校验值。
# 【上游入口与下游输出】zenith_stages_verify.py 提供资源根；输出每行源摘要、解码边界、结构语义摘要。
# 【线程模型与不变量】SQLite 只读且不可变；从行首按长度读，不扫描子串补位，不把未解析尾部写作已解析。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增字段需和原始数据及 Java 回读三方对照；测试失败时不得跳过异常行。
from contextlib import closing
from hashlib import sha256
from pathlib import Path
import sqlite3
import struct

from zenith_stages_graph import Trace


class Cursor:
    def __init__(self, blob, trace=None):
        self.trace = trace
        self.blob = memoryview(blob)
        self.position = 0
        self.hash = sha256()

    def take(self, size):
        pos = self.position
        self.position += size
        if size < 0 or self.position > len(self.blob):
            raise ValueError("Short StageList row: %d" % pos)
        return self.blob[pos:self.position]

    def integer(self):
        return struct.unpack("<i", self.take(4))[0]

    def count(self):
        value = self.integer()
        if not 0 <= value <= 65536:
            raise ValueError("Unexpected array length at %d" % (self.position - 4))
        return value

    def text(self):
        units = self.count()
        result = bytes(self.take(2 * units)).decode("utf-16-le")
        if not result.endswith("\0") or "\0" in result[:-1]:
            raise ValueError("Bad UTF-16LE field at %d" % self.position)
        return result[:-1]

    def flag(self):
        value = self.take(1)[0]
        if value > 1:
            raise ValueError("Bad flag at %d" % self.position)
        return value

    def strings(self):
        return [self.text() for _ in range(self.count())]

    def record(self, *columns):
        if self.trace is not None:
            self.trace.record(*columns)
        for field in columns:
            self.hash.update(str(field).encode("utf-8") + b"\0")
        self.hash.update(b"\n")


def fingerprint(blob, key, trace=None):
    head = Cursor(blob, trace)
    kind, name = head.text(), head.text()
    computed = 0
    for part, in struct.iter_unpack("<H", name.encode("utf-16-le")):
        computed = (computed * 65599 + part) & 0xffffffff
    if computed != key & 0xffffffff:
        raise ValueError("Invalid binary StageList hash: " + name)
    for _ in range(4):
        head.text()
    head.take(52)
    start = head.text()
    head.text()
    head.take(12)
    links = head.count()
    head.record("header", key, kind, name, start, links)
    for _ in range(links):
        if head.count() != 2:
            raise ValueError("Unexpected native gate pair")
        for _ in range(2):
            head.record("end", head.text(), head.text(), head.text())
            head.take(8)
    areas = head.count()
    head.record("sectors", areas)
    for _ in range(areas):
        sector(head)
    remaining = len(blob) - head.position
    return name, [sha256(blob).hexdigest(), str(head.position), str(remaining), head.hash.hexdigest()]


def sector(cur):
    name = cur.text()
    cur.text()
    cur.text()
    cur.take(4)
    cur.text()
    path = cur.text()
    cur.take(8 * cur.count())
    for _ in range(cur.count()):
        cur.flag()
        cur.take(12 * cur.count())
    for _ in range(cur.count()):
        cur.text()
        cur.take(12 * cur.count())
    boss = cur.flag()
    cur.take(24)
    doors = cur.count()
    cur.record("sector", name, path, boss, doors)
    for _ in range(doors):
        gate(cur, False)
    starts = cur.count()
    cur.record("starts", starts)
    for _ in range(starts):
        gate(cur, True)
    population(cur)
    descriptors = properties(cur)
    families = cur.count()
    cur.record("groups", families)
    for _ in range(families):
        mark, count = cur.flag(), cur.count()
        cur.record("group", mark, count)
        for _ in range(count):
            trigger(cur)
    cur.record("sections", *descriptors, *events(cur))


def gate(cur, start):
    name = cur.text()
    transform = struct.unpack("<5i", cur.take(20))
    cur.take(8)
    cur.text()
    if not start:
        cur.text()
    cur.take(8 * cur.count())
    cur.text()
    if not start:
        cur.record("gate", name, *transform)
        return
    cur.record("start", name)
    cur.text()
    for _ in range(cur.count()):
        cur.text()
        cur.text()
        cur.take(4)


def population(cur):
    count = cur.count()
    cur.record("population", count)
    for _ in range(count):
        transform = struct.unpack("<5i", cur.take(20))
        cur.record("actor", cur.text(), cur.text(), cur.text(), cur.text(), *transform)
        if cur.integer() != 0:
            raise ValueError("Unknown native actor extension")


def fixed(cur):
    count = cur.count()
    for _ in range(count):
        cur.text()
        cur.take(44)
        cur.text()
    return count


def properties(cur):
    furniture = fixed(cur)
    corpses = cur.count()
    for _ in range(corpses):
        cur.text()
        cur.take(32)
    quests = cur.count()
    for _ in range(quests):
        cur.take(8)
        cur.text()
        cur.text()
        cur.text()
        cur.flag()
        fixed(cur)
    if any(cur.take(12)):
        raise ValueError("Unrecognised native property section")
    fishing = cur.count()
    for _ in range(fishing):
        cur.text()
        cur.text()
        cur.take(29)
        cur.take(8 * cur.count())
    if any(cur.take(21)):
        raise ValueError("Unrecognised native fishing extension")
    return furniture, corpses, quests, fishing


def trigger(cur):
    first = struct.unpack("<iii", cur.take(12))
    event = cur.text()
    mark, alive, minimum = struct.unpack("<Bii", cur.take(9))
    destroyed, kills, targets = cur.text(), cur.integer(), cur.strings()
    comparison, notify, quest, end = cur.text(), cur.flag(), cur.text(), cur.text()
    pools = cur.count()
    cur.record("info", *first, event, mark, alive, minimum, destroyed, kills, len(targets),
               *targets, comparison, notify, quest, end, pools)
    for _ in range(pools):
        cur.record("pool", cur.integer())
        population(cur)
    cur.record("selection", cur.text(), cur.flag())


def events(cur):
    cur.text()
    cur.text()
    cur.take(4)
    cur.text()
    cur.take(4)
    cur.text()
    cur.take(48)
    cur.text()
    cur.text()
    cur.take(4)
    signals = cur.count()
    for _ in range(3 * signals):
        cur.text()
    cur.take(20)
    cur.strings()
    cur.text()
    cur.strings()
    cur.take(16)
    specific = cur.count()
    for _ in range(specific):
        cur.text()
        cur.text()
        cur.take(4)
        cur.take(20 * cur.count())
        if cur.count():
            raise ValueError("Unsupported event buff")
        for _ in range(cur.count()):
            cur.text()
            cur.take(20)
            cur.text()
        cur.take(12)
    cur.strings()
    cur.take(26)
    return signals, specific, cur.text()


def native_manifest(resources: Path, graphs=None):
    relative = Path("Common/Database/Sdb/StageList.db")
    source = resources / relative
    if not source.is_file():
        source = resources.parent / "kritika_test/resource" / relative
    uri = source.resolve(strict=True).as_uri() + "?mode=ro&immutable=1"
    results = {}
    with closing(sqlite3.connect(uri, uri=True)) as connection:
        for key, blob in connection.execute("SELECT Hash,SerializedBinary FROM StageList"):
            trace = Trace() if graphs is not None else None
            name, digest = fingerprint(blob, key, trace)
            if name in results:
                raise ValueError("Duplicate native stage ID: " + name)
            results[name] = digest
            if trace is not None:
                graphs[name] = trace.graph
    if not results:
        raise ValueError("Missing native stage rows")
    return results
