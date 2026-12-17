"""【模块职责】EO-09 复核器的独立小端 XXH64 参考；不导入索引构造器或本机加速扩展。
【上游入口与下游输出】给定规范 UTF-8 字节，按条带、8 字节、4 字节和末尾逐字节计算无符号指纹。
【线程模型与不变量】局部状态，所有 64 位溢出显式截断；初始种子为零。
【安全修改指南（供人类与轻量 AI 阅读）】先对短向量与跨条带长度逐项比较，再复算全部原始目录键。
"""
from struct import iter_unpack, unpack_from


MASK = (1 << 64) - 1
FIRST = 0x9E3779B185EBCA87
SECOND = 0xC2B2AE3D27D4EB4F
THIRD = 0x165667B19E3779F9
FOURTH = 0x85EBCA77C2B2AE63
FIFTH = 0x27D4EB2F165667C5


def turn(number, shift):
    word = number & MASK
    return (word << shift | word >> (64 - shift)) & MASK


def mix(word):
    word &= MASK
    word = ((word ^ (word >> 33)) * SECOND) & MASK
    word = ((word ^ (word >> 29)) * THIRD) & MASK
    return word ^ (word >> 32)


def sweep(accumulator, word):
    return (turn(accumulator + word * SECOND, 31) * FIRST) & MASK


def start(rows):
    if not rows:
        return FIFTH
    state = (FIRST + SECOND, SECOND, 0, -FIRST)
    for stripe in iter_unpack("<4Q", rows):
        state = tuple(map(sweep, state, stripe))
    merged = sum(map(turn, state, (1, 7, 12, 18)))
    for part in state:
        merged = ((merged ^ sweep(0, part)) * FIRST + FOURTH) & MASK
    return merged


def reference(data):
    boundary = len(data) - len(data) % 32
    value = start(data[:boundary]) + len(data)
    while len(data) - boundary >= 8:
        word, = unpack_from("<Q", data, boundary)
        value = turn(value ^ sweep(0, word), 27) * FIRST + FOURTH
        boundary += 8
    if len(data) - boundary >= 4:
        word, = unpack_from("<I", data, boundary)
        value = turn(value ^ (word * FIRST), 23) * SECOND + THIRD
        boundary += 4
    for byte in data[boundary:]:
        value = turn(value ^ (byte * FIFTH), 11) * FIRST
    return mix(value)
