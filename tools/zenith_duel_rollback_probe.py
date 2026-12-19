"""【模块职责】经已验证的 Java JAR 与 C ABI 捕获双席练习的普通输入与回滚。
【上游入口与下游输出】固定离线样例，输出完整 DUL1 字节和两次校正原始窗口。
【线程模型与不变量】每场两独立房间，无网络或存档，真实入口状态只经公开动作和历史 API。
【安全修改指南】不得将独立练习视作线上活动或网络验收。
"""
import ctypes as ct
import json
import os
from pathlib import Path
import subprocess
import sys

from zenith_physics import bind
from zenith_physics_duel import SIZE, configure

TICKS = 88
MODES = ("cap", "early", "escape")


def tape(attacker, mode):
    victim = 1 - attacker
    lost_seat = victim if mode == "escape" else attacker
    lost_tick = 50 if mode == "escape" else 37
    source = []
    for tick in range(1, TICKS + 1):
        words = [0, 0]
        if tick % 12 == 1:
            words[attacker] = 16
        if (mode == "early" and tick == 38) or (mode == "escape" and tick == 50):
            words[victim] = 128
        source.append(words)
    return dict(attacker=attacker, mode=mode, lost_seat=lost_seat, lost_tick=lost_tick,
                arrival=lost_tick + 9, inputs=source)


def raw(api, room, tick):
    data = (ct.c_uint8 * SIZE)()
    assert api.kpu_duel_history(room, tick, data, SIZE) == SIZE
    return bytes(data).hex()


def ring(api, room, tick):
    return [raw(api, room, t) for t in range(max(0, tick - 31), tick + 1)]


def capture_case(api, tape):
    exact = api.kpu_duel_create(101, 102, 0)
    late = api.kpu_duel_create(101, 102, 0)
    assert exact and late
    output = dict(exact=[], late=[], predicted=[], restored=[], repeated=[])
    delayed = None
    seat = tape["lost_seat"]
    lost = tape["lost_tick"]
    try:
        for tick, words in enumerate(tape["inputs"], 1):
            later = words.copy()
            if tick == lost:
                delayed, later[seat] = later[seat], 0
            assert api.kpu_duel_step(exact, *words) and api.kpu_duel_step(late, *later)
            output["exact"].append(raw(api, exact, tick))
            output["late"].append(raw(api, late, tick))
            if tick == tape["arrival"]:
                output["predicted"] = ring(api, late, tick)
                for key in ("restored", "repeated"):
                    assert delayed and api.kpu_duel_correct(late, lost, 101 + seat, delayed)
                    output[key] = ring(api, late, tick)
    finally:
        api.kpu_duel_release(exact)
        api.kpu_duel_release(late)
    return output


def read_rings(rows, output, tick):
    for key in ("predicted", "restored", "repeated"):
        assert next(rows).lower() == key
        output[key] = [next(rows) for _ in range(min(tick + 1, 32))]


def read_java(rows, case):
    out = dict(exact=[], late=[], predicted=[], restored=[], repeated=[])
    for tick in range(1, TICKS + 1):
        assert next(rows) == "TICK"
        out["exact"].append(next(rows))
        out["late"].append(next(rows))
        if tick == case["arrival"]:
            read_rings(rows, out, tick)
    return out


def corpus():
    cases = []
    for attacker in (0, 1):
        for mode in MODES:
            cases.append(tape(attacker, mode))
    return cases


def call_java(java, jar, cases):
    words = [str(len(cases))]
    for row in cases:
        words.append(f"{TICKS} {row['lost_tick']} {row['arrival']} {row['lost_seat']}")
        words.extend(f'{a} {b}' for a, b in row['inputs'])
    work = Path(__file__).resolve().parent
    compiled = os.pathsep.join((str(work / "classes"), str(jar)))
    caps = ("-Xms256m", "-Xmx768m", "-XX:-UsePerfData", "-XX:ActiveProcessorCount=2")
    cmd = [java, *caps, f"-Djava.io.tmpdir={work}", "-cp", compiled, "DuelRollbackProbe"]
    result = subprocess.run(cmd, input='\n'.join(words) + '\n', encoding='utf8',
                            capture_output=True, timeout=15, check=True)
    assert not result.stderr
    rows = iter(result.stdout.splitlines())
    outputs = [read_java(rows, case) for case in cases]
    line = next(rows)
    assert line.startswith('PID ') and next(rows, None) is None
    return outputs, int(line[4:])


def main(java, jar, native, nonce):
    api = bind(Path(native)).library
    configure(api)
    cases = corpus()
    java_outputs, pid = call_java(java, jar, cases)
    for case, written in zip(cases, java_outputs, strict=True):
        case['kpu'] = capture_case(api, case)
        case['java'] = written
        assert written == case['kpu']
    print(json.dumps(dict(cases=cases, pid=os.getpid(), java_pid=pid, challenge=nonce), sort_keys=True))


if __name__ == "__main__":
    main(*sys.argv[1:])
