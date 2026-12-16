# 【模块职责】逐字段重编码静态动作指令的两组数组，分开核验首字段、记录边界、浮点和补齐。
# 【上游入口与下游输出】静态表工具传入单条 BLOB；返回文本键的后缀、组别计数与有效字节数。
# 【线程模型与不变量】一次一行。不按首个零截断，不接受变长残尾；不把条件和标志解释为可执行指令。
# 【安全修改指南（供人类与轻量 AI 阅读）】先跑命令行夹具与全表复算。新形状须先独立确认，不靠扫描猜边界。

import math
from struct import Struct

COUNT = Struct("<I")
HEADER = Struct("<fffBBB")
PAIR = Struct("<ii")
BIT = Struct("<B")
FLAGS = Struct("<BB")
MAX_RECORD = 4 << 20


def valid(condition, label):
    if not condition:
        raise ValueError(label)


class CommandBody:
    def __init__(self, data):
        valid(type(data) is bytes and 1024 <= len(data) <= MAX_RECORD, "Unexpected command capacity")
        self.data = data
        self.pos = 0
        self.encoded = bytearray()

    def take(self, size):
        begin = self.pos
        self.pos += size
        valid(begin <= self.pos <= len(self.data), "Truncated command field")
        return self.data[begin:self.pos]

    def numbers(self, schema):
        values = schema.unpack(self.take(schema.size))
        self.encoded.extend(schema.pack(*values))
        return values

    def size(self):
        number, = self.numbers(COUNT)
        valid(number <= 65536, "Unrecognized command count")
        return number

    def word(self):
        units = self.size()
        valid(units > 0, "Missing command string terminator")
        value = self.take(units * 2).decode("utf-16le")
        valid(value.endswith("\0") and "\0" not in value[:-1], "Noncanonical command string")
        value = value[:-1]
        self.encoded.extend(value.encode("utf-16le"))
        self.encoded.extend(b"\0\0")
        return value

    def head(self):
        x, y, z, a, b, c = self.numbers(HEADER)
        valid(all(map(math.isfinite, (x, y, z))), "Nonfinite command triple")
        valid(max(a, b, c) <= 1, "Unsupported command head flags")
        for _ in range(self.size()):
            self.word()
            self.word()
            self.word()

    def pairs(self):
        for _ in range(self.size()):
            self.word()
            self.numbers(PAIR)

    def first(self):
        self.head()
        self.pairs()
        self.word()
        self.word()
        valid(max(self.numbers(FLAGS)) <= 1, "Unsupported command flags")

    def second(self):
        self.head()
        self.word()
        valid(self.numbers(BIT)[0] <= 1, "Unsupported command switch")
        self.word()
        self.word()
        for _ in range(self.size()):
            self.word()
        # 当前版本此处全部为长度一的空串；该形状改变时不猜测含义。
        valid(self.word() == "", "Unsupported command metadata")
        self.pairs()

    def group(self):
        first_count = self.size()
        for _ in range(first_count):
            self.first()
        second_count = self.size()
        for _ in range(second_count):
            self.second()
        return first_count, second_count

    def finish(self):
        capacity = 1 << max(10, (self.pos - 1).bit_length())
        valid(capacity == len(self.data), "Noncanonical command capacity")
        valid(self.pos == len(self.encoded), "Command payload length changed")
        self.encoded.extend(bytes(capacity - self.pos))
        valid(self.encoded == self.data, "Command round trip differs")


def read_command(data):
    reader = CommandBody(data)
    suffix = reader.word()
    a, b = reader.group()
    c, d = reader.group()
    reader.finish()
    metrics = dict(rows=1, a_first=a, a_second=b, b_first=c, b_second=d, payload_bytes=reader.pos)
    return suffix, metrics
