"""【模块职责】用可信的同轮冷编物理库采集三份高速三维刀光原始证物。
【上游入口与下游输出】调用验收工具的原生观测入口，文件仅写进空白的证物目录。
【线程模型与不变量】每次由正规 C++20 编译和三个独立进程执行；流式压缩不改变原始内容。
【安全修改指南】只运行自己的冷编产物和固定工具，不可改成执行外部目录的未知命令。
"""
import gzip
import os
from pathlib import Path
import subprocess
import time
from threading import Timer

from zenith_camera_witness_verify import BUILD, cold_product
from zenith_cold_book import authentic
from zenith_cold_inputs import original, require
from zenith_cold_ribbon_sweep import COMPILE_FLAGS, EXE, INDEX, LIB, LOG, OUTPUT, PROBE, ROOT, STDERR, SUMMARY
from zenith_cold_ribbon_sweep import challenge, seeds
from zenith_cold_ribbon_sweep_math import TRIALS, WIDTH


def environment(scratch):
    return {"PATH": os.defpath, "LC_ALL": "C", "TMPDIR": str(scratch), "HOME": str(scratch),
            "OPENBLAS_NUM_THREADS": "1"}


def compile_probe(context, env, compiler):
    base = context.base
    client = context.roots["client"]
    src = client / PROBE
    native = context.bound(LIB).parent
    program = base / EXE
    argv = [str(compiler), *COMPILE_FLAGS, "-I", str(client / "engine_physics_next"), str(src),
            "-L", str(native), "-Wl,-rpath," + str(native), "-lkritika_physics_next", "-o", str(program)]
    start = time.monotonic_ns()
    with (base / LOG).open("xb") as log:
        response = subprocess.run(argv, cwd=program.parent, env=env, stdout=log, stderr=subprocess.STDOUT,
                                  timeout=60, check=False)
        log.write(b"original trusted C++20 compile command returned\n")
    end = time.monotonic_ns()
    require(response.returncode == 0, "raw sweep probe did not compile")
    math = Path(__file__).resolve().with_name("zenith_cold_ribbon_sweep_math.py")
    return dict(probe=original(src), reference=original(math), binary=original(program),
                compile_log=original(base / LOG), compile_begin_ns=start, compile_end_ns=end,
                compile_flags=list(COMPILE_FLAGS))


def run(context, env, slot, seed):
    root = context.base
    program = root / EXE
    data, log, table = (root / entries[slot] for entries in (OUTPUT, STDERR, SUMMARY))
    read_fd, write_fd = os.pipe()
    # stdout 提供 C++ 逐条报告；第二个管道只接收同进程写出的原始数组。
    argv = [str(program), str(seed), "/proc/self/fd/" + str(write_fd)]
    start = time.monotonic_ns()
    try:
        with table.open("xb") as result, log.open("xb") as err, os.fdopen(read_fd, "rb") as source:
            with subprocess.Popen(argv, cwd=program.parent, env=env, stdout=result, stderr=err,
                                  pass_fds=(write_fd,), stdin=subprocess.DEVNULL) as job:
                os.close(write_fd)
                write_fd = -1
                watchdog = Timer(50., stop_if_running, args=(job,))
                watchdog.start()
                try:
                    copy_trace(source, data)
                    verify_exit(job)
                except (OSError, ValueError):
                    stop_if_running(job)
                    raise
                finally:
                    watchdog.cancel()
    finally:
        if write_fd >= 0:
            os.close(write_fd)
    return dict(pid=job.pid, start_ns=start, end_ns=time.monotonic_ns(), exit=0, seed=seed,
                output=original(data), stderr=original(log), table=original(table))


def stop_if_running(job):
    if job.poll() is None:
        job.kill()


def copy_trace(source, filename):
    remaining = TRIALS * WIDTH * 8
    with filename.open("xb") as raw:
        with gzip.GzipFile(filename="", mode="wb", fileobj=raw, mtime=0, compresslevel=1) as output:
            while remaining:
                chunk = source.read(min(1 << 20, remaining))
                require(bool(chunk), "truncated production sweep output")
                output.write(chunk)
                remaining -= len(chunk)
    require(source.read(1) == b"", "unexpected native output after the final fixture")


def verify_exit(job):
    try:
        code = job.wait(timeout=45)
    except subprocess.TimeoutExpired:
        job.kill()
        job.wait()
        raise
    require(code == 0, "actual native geometry failed")


def collect(context, compiler):
    lib, time_ready = cold_product(context)
    require(time.monotonic_ns() >= time_ready, "unknown cold monotonic clock")
    gate = authentic(context.read(INDEX))
    ask = challenge(context, gate)
    (context.base / ROOT).mkdir()
    env = environment(context.base / ROOT)
    record = compile_probe(context, env, compiler)
    runs = [run(context, env, i, seed) for i, seed in enumerate(seeds(ask))]
    return dict(record, cold_receipt=context.proof[BUILD], challenge=ask, library=lib, runs=runs)
