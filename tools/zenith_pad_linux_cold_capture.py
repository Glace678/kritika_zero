"""【模块职责】为不可变冷构建收集 Linux 练习真实 SDL 弦按和原生状态的三次进程见证。
【上游入口与下游输出】只调用指定冷构建、固定采集器和现有受信任 SDL2；写新私有观察。
【线程模型与不变量】进程串行；CRC 之外以原始状态摘要核验，捕获程序不得替代原生动作。
【安全修改指南（供人类与轻量 AI 阅读）】不接管其他进程；真实设备、Steam Deck 和 Wine 不在此范围。
"""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
from time import monotonic_ns

from zenith_anti_shortcut_gatekeeper import fingerprint
from zenith_camera_cold_capture import bind
from zenith_cold_book import authentic
from zenith_cold_contact import COLD_FILES
from zenith_cold_inputs import original, require
from zenith_cold_matrix import Context, measure
import zenith_cold_pad_linux as pad
from zenith_cold_run import write


BUILD = COLD_FILES[0]
SDL = Path("/usr/lib/x86_64-linux-gnu/libSDL2-2.0.so.0.3200.4")
SOURCE = "tools/zenith_pad_linux_witness.py"
CHECK = "clean/checks/" + pad.CODE + ".json"


def repeat(base, target, lib, nonce, env):
    path = base / target
    cli = [sys.executable, "-B", base / pad.PROBE, lib, nonce]
    started = monotonic_ns()
    with path.open("xb") as out, path.with_suffix(".stderr").open("xb") as err:
        with subprocess.Popen(cli, stdout=out, stderr=err, env=env) as process:
            try:
                exit_code = process.wait(timeout=35)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=10)
                raise
    require(exit_code == 0 and not path.with_suffix(".stderr").stat().st_size, "actual SDL process failed")
    return dict(pid=process.pid, start_ns=started, end_ns=monotonic_ns(), exit=exit_code, output=original(path))


def capture(context):
    base, client = context.base, context.roots["client"]
    inputs = context.read(BUILD)
    require(inputs["source"] == context.source, "different source epoch")
    require(not (base / CHECK).exists(), "do not overwrite prior SDL observation")
    probe = client / SOURCE
    require(original(probe)["sha256"] == pad.PROBE_SHA, "unverified SDL capture source")
    require(original(SDL)["sha256"] == pad.SDL_LIBRARY, "unverified source of actual SDL events")
    (base / pad.ROOT).mkdir(mode=0o700)
    shutil.copyfile(probe, base / pad.PROBE)
    lib = context.bound(COLD_FILES[-1])
    nonce = pad.challenge_for(context)
    env = dict(os.environ, SDL_VIDEODRIVER="dummy", PYTHONPATH=str(client / "tools"))
    rows = [repeat(base, name, lib, nonce, env) for name in pad.RUNS]
    trace = dict(challenge=nonce, native=original(lib), probe=original(base / pad.PROBE), runs=rows,
                 verifier=original(Path(pad.__file__).resolve()), sdl_sha256=pad.SDL_LIBRARY,
                 sources={path: original(client / path) for path in pad.SOURCES})
    write(base / pad.TRACE, trace)
    context.proof.update(bind(base, pad.RAW_EVIDENCE))
    return rows


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ("server", "client", "evidence"):
        cli.add_argument("--" + name, required=True, type=Path)
    args = cli.parse_args()
    roots = {side: getattr(args, side).resolve(strict=True) for side in ("server", "client")}
    base = args.evidence.resolve(strict=True)
    require(all(not base.is_relative_to(root) for root in roots.values()), "expected an isolated proof directory")
    source = {side: fingerprint(root) for side, root in roots.items()}
    context = Context(base, roots, bind(base, (*COLD_FILES, pad.INDEX)), source, {})
    rows = capture(context)
    clause = authentic(context.read(pad.INDEX))[pad.CODE]
    row = dict(name=pad.CODE, contract=clause["sha256"], source=source, build=context.proof[BUILD],
               measured=True, exit=0, pid=rows[0]["pid"], start_ns=rows[0]["start_ns"], end_ns=rows[-1]["end_ns"],
               values=pad.evaluate(context), evidence_hashes={key: context.proof[key] for key in pad.EVIDENCE})
    write(base / CHECK, row)
    context.proof.update(bind(base, (CHECK,)))
    verified = {side: fingerprint(root) for side, root in roots.items()}
    require(source == verified, "source changed during SDL replay")
    print(measure(pad.CODE, clause, context.proof[BUILD], context))


if __name__ == "__main__":
    main()
