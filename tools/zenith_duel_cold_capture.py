"""【模块职责】以同轮 Java JAR 与真 KPU C ABI 采集 9 帧回溯原始证物。
【上游入口与下游输出】只运行冻结树中固定的陪练采集程序和本仓探针；存每帧 DUL1。
【线程模型与不变量】三轮新 JVM 和新本地进程；观测者不写两棵冻结树或已存在的文件。
【安全修改指南】不运行已上传回执的命令；本地双席实验不代替真实线上比赛。
"""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

from zenith_camera_witness_verify import cold_product
import zenith_cold_duel_gv56 as hit_window
import zenith_cold_duel_gv57 as rollback
from zenith_cold_inputs import digest, original, require
from zenith_cold_run import resolve


CONTRACTS = {
    hit_window.CODE: (hit_window, "tools/zenith_duel_window_probe.py", "DuelWindowProbe", "javaPid"),
    rollback.CODE: (rollback, "tools/zenith_duel_rollback_probe.py", "DuelRollbackProbe", "java_pid"),
}


def place(context, proof, source, java_class):
    root = context.base / proof.ROOT
    root.mkdir()
    (root / "classes").mkdir()
    source_pairs = (
        ("server", source, proof.CAPTURE, proof.CAPTURE_PIN),
        ("server", f"server-source/src/test/java/{java_class}.java", proof.JAVA, proof.JAVA_PIN),
    )
    for side, path, target, pinned in source_pairs:
        source = context.roots[side] / path
        require(source.resolve(strict=True) == source and digest(source) == pinned, "untrusted arena probe source")
        copy = context.base / target
        with copy.open("xb") as stream, source.open("rb") as captured:
            shutil.copyfileobj(captured, stream)
        require(original(copy) == original(source), "wrong cold arena source copy")
    return root


def compile_probe(context, proof, folder, javac, environment):
    server = context.bound(proof.SERVER_JAR)
    toolchain = context.read(proof.NATIVE_FILES[0])["compilers"]
    require(original(javac) == toolchain["javac"], "Java compiler not from cold build")
    command = (str(javac), "-J-Xms256m", "-J-Xmx768m", "-J-XX:-UsePerfData", "-encoding", "UTF-8",
               "--release", "21", "-cp", str(server), "-d", str(folder / "classes"),
               str(context.base / proof.JAVA))
    log = folder / "java-probe-compile.log"
    with log.open("xb") as stream:
        job = subprocess.run(command, cwd=folder, env=environment, stdout=stream, stderr=subprocess.STDOUT,
                             timeout=30, check=False)
    require(job.returncode == 0, "cold arena probe did not compile")


def produce(context, proof, folder, java, environment, key, pid_key):
    jar = context.bound(proof.SERVER_JAR)
    lib = context.bound(proof.NATIVE_FILES[-1])
    command = (sys.executable, "-B", str(context.base / proof.CAPTURE), str(java), str(jar), str(lib), key)
    results = []
    for name in proof.RUNS:
        out = context.base / name
        start = time.monotonic_ns()
        with out.open("xb") as stream, subprocess.Popen(command, cwd=folder, env=environment,
                stdout=stream, stderr=subprocess.PIPE) as child:
            _, error = child.communicate(timeout=30)
        require(child.returncode == 0 and not error, "local native/Java duel producer failed")
        report = json.loads(out.read_bytes())
        require(child.pid == report["pid"], "wrong arena process")
        results.append({"pid": child.pid, pid_key: report[pid_key], "start_ns": start, "exit": child.returncode,
                        "end_ns": time.monotonic_ns(), "output": original(out)})
    return results


def collect_duel(context, compiler, code):
    proof, source, java_class, pid_key = CONTRACTS[code]
    require(compiler.is_file(), "missing recorded cold native toolchain")
    native, native_end = cold_product(context)
    jar, java_end = proof.server_product(context)
    require(time.monotonic_ns() >= max(native_end, java_end), "arena run not after cold builds")
    folder = place(context, proof, source, java_class)
    javac, java = (resolve(name).resolve(strict=True) for name in ("javac", "java"))
    cold = context.read(proof.NATIVE_FILES[0])
    require(original(java) == cold["compilers"]["java"], "Java runtime not from cold build")
    env = {"PATH": os.defpath, "LC_ALL": "C", "TMPDIR": str(folder),
           "PYTHONPATH": str(context.roots["client"] / "tools"), "PYTHONDONTWRITEBYTECODE": "1"}
    compile_probe(context, proof, folder, javac, env)
    key = proof.challenge_for(context)
    results = produce(context, proof, folder, java, env, key, pid_key)
    return {"challenge": key, "sources": proof.model(context.roots), "runs": results,
            "products": {"native": native, "server": jar},
            "verifier": original(Path(proof.__file__).resolve()),
            "python": original(context.base / proof.CAPTURE), "java": original(context.base / proof.JAVA)}
