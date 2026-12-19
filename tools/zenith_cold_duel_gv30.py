"""【模块职责】按 GV-30 冷证确认共享练习物理核的完整关键帧和逐帧输入。
【上游入口与下游输出】在 EO-15 同一原始证物上增加双席已消费输入核对，不执行文件。
【线程模型与不变量】单线程，只读；从两套实现完整快照取末字段，对照固定生产回放输入。
【安全修改指南（供人类与轻量 AI 阅读）】不能借此把未接线的其他物理算子或线上 PvP 算为通过。
"""
from zenith_cold_duel_parity import ACTOR, EVIDENCE, HEADER, INPUT, MODES, PINNED, ROOT, SIZE, scan_inputs, verify
from zenith_cold_inputs import require


def input_alignment(raw, source):
    expected = list(INPUT.iter_unpack(source[16:]))
    require(len(raw) == len(expected) * SIZE, "incomplete physics timeline")
    for index, words in enumerate(expected):
        offset = index * SIZE + HEADER.size
        left = ACTOR.unpack_from(raw, offset)
        right = ACTOR.unpack_from(raw, offset + ACTOR.size)
        require((left[-1], right[-1]) == words, f"physics input not consumed at frame {index + 1}")
    return len(expected)


def measure(roots, files):
    result = verify(roots, files)
    source = files["trace-input.bin"].read_bytes()
    scan_inputs(source)
    for mode in MODES:
        for index in range(1, 4):
            raw = files[f"{mode}-{index}.frames"].read_bytes()
            require(input_alignment(raw, source) == 1000, "not a 1000-frame physics witness")
    result["input_words_verified"] = 2 * 1000 * 12
    result["snapshot_bytes"] = SIZE
    result["scope"] = "64-bit Linux offline shared duel physics; not full Ultra or game PvP"
    return result


def recheck(context):
    files = {name: context.bound(ROOT + name) for name in PINNED}
    result = measure(context.roots, files)
    for name, path in files.items():
        require(context.bound(ROOT + name) == path, "changed during GV-30 proof")
    return result
