"""【模块职责】调用两条公开本机 CLI 捕获自然终局、完整剪辑和对照。
【上游入口与下游输出】固定授权冷编库与合成合法控制；真实 JSON、DLR1、Java/KPU 快照写入独立目录。
【线程模型与不变量】每次调用为新进程，捕获而不改变正式算法，不读个人存档。
【安全修改指南】保留随机挑战输入绑定；不将本地终局、CRC 或回放解释为实服或安全凭据。
"""
import base64
from hashlib import sha256
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
from time import monotonic_ns

from zenith_physics import bind
from zenith_physics_duel import controls
from zenith_physics_replay import play, setup


OWNERS = (101, 102)
PRELUDE = 420
MIDWAY = 500


def save(path, data):
    with path.open('xb') as handle:
        handle.write(data)


def write_json(path, data):
    save(path, (json.dumps(data, separators=(',', ':'), sort_keys=True) + '\n').encode())


def meta(path):
    raw = path.read_bytes()
    return {"sha256": sha256(raw).hexdigest(), "size": len(raw)}


def call(argv, output):
    start = monotonic_ns()
    with subprocess.Popen(argv, stdout=subprocess.PIPE, stderr=subprocess.PIPE) as child:
        stdout, stderr = child.communicate(timeout=20)
        if child.returncode != 0 or stderr:
            raise RuntimeError(stderr.decode().strip())
    end = monotonic_ns()
    return stdout, dict(pid=child.pid, start_ns=start, end_ns=end, exit=child.returncode, output=meta(output))


def native_cli(folder, client, library, mode, name, payload):
    source, target = (folder / f"{name}.{suffix}.json" for suffix in ("in", "out"))
    write_json(source, payload)
    argv = [sys.executable, "-B", str(client / "tools/zenith_physics.py"), mode,
            "--library", str(library), "--input", str(source), "--output", str(target)]
    stdout, process = call(argv, target)
    assert not stdout
    return json.loads(target.read_bytes()), process


def short():
    rows = []
    for tick in range(1, 601):
        pressed = any(0 <= tick - start < 60 and (tick - start) % 11 == 0 for start in (9, 115, 221))
        rows.append([controls(0, 0, int(pressed), 220, 80), controls(0, 0, 0, 180, 40)])
    return rows


def capture(folder, client, library, java, jar, challenge):
    frames = [[0, 0] for _ in range(PRELUDE)] + short()
    params = dict(uids=list(OWNERS), record=300, capture_challenge=challenge)
    stable, producer = native_cli(folder, client, library, "duel", "duel", dict(params, frames=frames))
    archive = stable["archive"]["decision"]
    assert archive["ticks"] == 300
    raw = base64.b64decode(archive["payload"], validate=True)
    save(folder / "decision.dlr", raw)
    replay, reader = native_cli(folder, client, library, "replay", "replay",
                                dict(payload=archive["payload"], backend="scalar", capture_challenge=challenge))
    lib_case = bind(library).library
    setup(lib_case)
    _, decoded = play(lib_case, raw, 0)
    save(folder / "native.clip.frames", decoded)
    source = folder / "tape.bin"
    save(source, struct.pack("<2Q", *OWNERS) + b"".join(struct.pack("<2I", *words) for words in frames))
    target = folder / "java.full.frames"
    classpath = os.pathsep.join([str(Path("classes").resolve()), str(jar)])
    command = [java, "-Xms256m", "-Xmx768m", "-XX:-UsePerfData", "-cp", classpath,
               "DuelDecisionProbe", str(source), str(target)]
    stdout, referee = call(command, target)
    assert int(stdout.split()[0]) == referee["pid"] and int(stdout.split()[1]) == archive["last"]
    prefix, aborted = native_cli(folder, client, library, "duel", "midway", dict(params, frames=frames[:MIDWAY]))
    assert prefix["archive"]["decision"] is None
    early, early_process = native_cli(folder, client, library, "duel", "early", dict(params, frames=short()))
    assert 0 < early["archive"]["decision"]["ticks"] < 300
    report = dict(challenge=challenge, pid=os.getpid(), processes=dict(duel=producer, replay=reader,
                  java=referee, midway=aborted, early=early_process), library=meta(library), jar=meta(jar))
    write_json(folder / "capture.json", report)


if __name__ == "__main__":
    capture(Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3]), sys.argv[4], Path(sys.argv[5]), sys.argv[6])
