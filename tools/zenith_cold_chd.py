"""【模块职责】独立验证 EO-09 二进制 CHD 位移目录、低位种子、溢出秩和所有 32 字节槽记录。
【上游入口与下游输出】输入只读索引字节与来自目录的逻辑行，输出实际触达的地址和值域摘要。
【线程模型与不变量】不执行外部文件、不修改原始资源；遇到索引漂移、重复槽、非法编码立即拒绝。
【安全修改指南（供人类与轻量 AI 阅读）】核对写入端但不要导入它；更改格式先扩充独立测试向量。
"""
from dataclasses import dataclass
from hashlib import sha256
from struct import Struct

from zenith_cold_inputs import require
from zenith_cold_xxh import mix, reference


HEAD = Struct("<8s6I32s")
CELL = Struct("<QQIIHBBI")
WORD = Struct("<I")
PAIR = Struct("<II")


@dataclass(frozen=True)
class Layout:
    total: int
    buckets: int
    overflow: int
    salt: int
    start: int
    archives: int

    def labels(self, data):
        position = HEAD.size + self.buckets
        skips = (self.buckets + 63) // 64
        end = position + skips * WORD.size
        require(end + WORD.size <= self.start, "short skip directory")
        labels = data[HEAD.size:position]
        ranks = [n for n, in WORD.iter_unpack(data[position:end])]
        count, = WORD.unpack_from(data, end)
        require(count <= self.overflow, "extended label count")
        first = end + WORD.size
        rest = first + self.overflow
        stop = rest + count * PAIR.size
        require(self.start == ((stop + 63) // 64) * 64, "label block alignment")
        require(not any(data[stop:self.start]), "nonzero reserved bytes")
        special = PAIR.iter_unpack(data[rest:stop])
        return expand(labels, ranks, data[first:rest], special)

    def locate(self, labels, fingerprint):
        word = fingerprint
        if self.salt:
            word = mix(fingerprint ^ self.salt)
        bucket = ((word & 0xffffffff) * self.buckets) // (1 << 32)
        step = (word ^ (word >> 17)) & 0xffffff
        quotient, factor = divmod(labels[bucket], 256)
        return ((word >> 32) + step * factor + quotient) % self.total


def expand(labels, ranks, high, special):
    used = 0
    output = []
    for i, low in enumerate(labels):
        if i % 64 == 0:
            require(ranks[i // 64] == used, "wrong skip count")
        if low < 224:
            output.append(low)
            continue
        require(used < len(high), "missing upper displacement")
        head = high[used]
        used += 1
        if head < 255:
            output.append((head << 5) + low)
            continue
        bucket, value = next(special, (-1, -1))
        require(bucket == i and value >= 224 + (255 << 5), "invalid escaped displacement")
        require((value & 31) == (low & 31), "upper and lower displacements disagree")
        output.append(value)
    require(used == len(high) and next(special, None) is None, "unused displacement")
    return output


def parse(data):
    require(HEAD.size <= len(data) <= 160 << 20, "index length")
    magic, *fields, expected = HEAD.unpack_from(data)
    require(magic == b"ZCHD14\x00\x02", "unknown CHD version")
    state = sha256(data[:32])
    state.update(memoryview(data)[HEAD.size:])
    require(state.digest() == expected, "index digest")
    item = Layout(*fields)
    require(1 <= item.archives <= 65535 and 1 <= item.total <= 4000000, "unbounded index")
    require(item.buckets == (item.total + 3) // 4, "wrong first-level domain")
    require(item.overflow <= item.buckets and item.salt < 64, "invalid directory")
    require(item.start + CELL.size * item.total == len(data), "incorrect slot count")
    return item


def bijection(data, records, archives):
    layout = parse(data)
    require(layout.total == len(records) and archives == layout.archives, "incomplete domain")
    labels = layout.labels(data)
    visited = bytearray(layout.total)
    order = sha256()
    for name in sorted(records):
        key = reference(name.encode("utf-8"))
        index = layout.locate(labels, key)
        require(not visited[index], "reused CHD slot")
        observed = CELL.unpack_from(data, layout.start + index * CELL.size)
        require(observed == (key, *records[name]), "row, archive or length differs")
        visited[index] = 1
        order.update(WORD.pack(index))
    image = sum(visited)
    require(image == layout.total, "address image has holes")
    return {
        "unique_keys": len(records), "table_slots": layout.total, "image_size": image,
        "bits_per_key": (layout.start - HEAD.size) * 8 / layout.total,
        "exceptional_seeds": layout.overflow, "salt": layout.salt, "collisions": layout.total - image,
        "permutation_sha256": order.hexdigest(),
    }


def assert_nonmembers(data, records):
    layout = parse(data)
    labels = layout.labels(data)
    count = 0
    for ordinal, key in enumerate(sorted(records)):
        # Keep the actual parent path and change only the last component. An address
        # always exists; the stored full fingerprint must still reject a nonmember.
        parent = key.rpartition("/")[0]
        probe = f"{parent}/p14-miss-{ordinal:08x}"
        if not parent:
            probe = f"p14-miss-{ordinal:08x}"
        while probe in records:
            probe += "x"
        finger = reference(probe.encode("utf-8"))
        index = layout.locate(labels, finger)
        observed = CELL.unpack_from(data, layout.start + index * CELL.size)[0]
        require(observed != finger, "lookup accepts a nonmember")
        count += 1
    require(count == layout.total, "incomplete nonmember controls")
    return count
