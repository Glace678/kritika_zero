"""【模块职责】从固定本机练习 Java/KPU 入口采集原始 DUL1 窗口。
【上游入口与下游输出】使用已核实冷编产物、合法练习操作字和固定双席；输出全帧读回。
【线程模型与不变量】一场一房间，顺序调用，Java 不读取任何私有玩家数据。
【安全修改指南】仅本机自建练习，不连接游戏协议，不运行不可信证据。
"""
import ctypes as ct
from hashlib import sha256
import json
import os
from pathlib import Path
import subprocess
import sys

from zenith_physics import bind
from zenith_physics_duel import SIZE, configure, controls


def words(case, attacker):
    at, latency, dodge = {'now': (21, 0, False), 'short': (21, 299, False),
         'window9': (21, 300, False), 'dodge9': (21, 300, True), 'window10': (22, 334, False)}[case]
    trace = []
    for tick in range(1, at + 1):
        defender = controls(-1 if attacker else 1, 0, 0, 0, 0)
        if tick == 16:
            defender = controls(0, 0, 2 if dodge else 0, 0, 0)
        strike = controls(0, 0, 1, latency, 0) if tick == at else 0
        trace.append([defender, strike] if attacker else [strike, defender])
    return trace


def native_frames(native, trace):
    room = native.kpu_duel_create(101, 102, 0)
    assert room
    states = []
    try:
        for tick in range(len(trace) + 1):
            if tick:
                assert native.kpu_duel_step(room, *trace[tick - 1])
            buffer = (ct.c_uint8 * SIZE)()
            assert native.kpu_duel_history(room, tick, buffer, SIZE) == SIZE
            states.append(bytes(buffer).hex())
    finally:
        native.kpu_duel_release(room)
    return states


def capture(java, jar, native_path):
    native = bind(native_path).library
    configure(native)
    cases = []
    for seat in (0, 1):
        for kind in ('now', 'short', 'window9', 'dodge9', 'window10'):
            trace = words(kind, seat)
            cases.append({'seat': seat, 'case': kind, 'trace': trace, 'native': native_frames(native, trace)})
    text = [str(len(cases))]
    for case in cases:
        text.append(str(len(case['trace'])))
        text.extend(f'{a} {b}' for a, b in case['trace'])
    work = Path(__file__).resolve().parent
    compiled = os.pathsep.join((str(work / "classes"), str(jar)))
    caps = ("-Xms256m", "-Xmx768m", "-XX:-UsePerfData", "-XX:ActiveProcessorCount=2")
    cmd = [java, *caps, f"-Djava.io.tmpdir={work}", "-cp", compiled, "DuelWindowProbe"]
    result = subprocess.run(cmd, input='\n'.join(text) + '\n', check=True, encoding='utf8',
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)
    assert not result.stderr
    rows = iter(result.stdout.splitlines())
    for case in cases:
        case['java'] = [next(rows) for _ in case['native']]
        assert case['java'] == case['native'], (case['case'], case['seat'])
    tail = next(rows)
    assert tail.startswith('PID ') and next(rows, None) is None
    return {'pid': os.getpid(), 'javaPid': int(tail[4:]), 'cases': cases,
            'jarSha': sha256(jar.read_bytes()).hexdigest(),
            'nativeSha': sha256(native_path.read_bytes()).hexdigest()}


if __name__ == '__main__':
    payload = capture(sys.argv[1], Path(sys.argv[2]), Path(sys.argv[3]))
    payload['challenge'] = sys.argv[4]
    print(json.dumps(payload, sort_keys=True))
