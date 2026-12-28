"""【模块职责】执行固定冷编步骤，保存每个进程、返回码、产物、输入与原始标准流，不从回执执行任何命令。
【上游入口与下游输出】接收隔离工作区，写本机独立可查的 JSON 和二进制；只允许新建，不修改基线树。
【线程模型与不变量】串行，以输出创建前后时间为界。前序失败不借用既有输出，后继记录为阻塞。
【安全修改指南（供人类与轻量 AI 阅读）】编译必须用核准的本地源码与工具链。原始日志留在本机。
"""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

from zenith_cold_inputs import confirm, external_inputs, materialize, original, recipe, require, reserve
from zenith_cold_inputs import managed_sources
from zenith_cold_plan import plan


def write(path, data):
    with path.open("x", encoding="utf-8", newline="\n") as output:
        json.dump(data, output, ensure_ascii=False, sort_keys=True, indent=2, allow_nan=False)
        output.write("\n")


def check_receipt(pid, start_ns, end_ns, name, contract, source, build, values, evidence_hashes):
    return {
        "pid": pid, "start_ns": start_ns, "end_ns": end_ns, "exit": 0,
        "name": name, "contract": contract, "source": source, "build": build, "measured": True,
        "values": values, "evidence_hashes": evidence_hashes,
    }


def available(path):
    memory = Path("/proc/meminfo")
    result = {"free_bytes": shutil.disk_usage(path).free}
    require(result["free_bytes"] >= 512 * 1024 ** 2, "less than 512 MiB disk")
    if memory.is_file():
        content = memory.read_text(encoding="ascii")
        free_kib = int(content.split("MemAvailable:", 1)[1].split()[0])
        result["available_kib"] = free_kib
        require(free_kib >= 1536 * 1024, "less than 1536 MiB memory")
    return result


def resolve(command):
    if command == "python":
        return Path(sys.executable).resolve(strict=True)
    path = shutil.which(command)
    if path is None:
        raise FileNotFoundError(command)
    return Path(path).absolute()


def toolchain():
    tools = {step.command[0] for step in plan()} | {"java", "javac", "jar"}
    claims = {}
    for name in sorted(tools):
        claims[name] = original(resolve(name).resolve(strict=True))
    return claims


def environment(temp):
    env = os.environ.copy()
    for var in ("CLASSPATH", "CPATH", "CPLUS_INCLUDE_PATH", "C_INCLUDE_PATH", "LIBRARY_PATH"):
        env.pop(var, None)
    for var in ("PYTHONPATH", "PYTHONHOME", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "JDK_JAVAC_OPTIONS"):
        env.pop(var, None)
    for var in ("TEMP", "TMPDIR", "TMP"):
        env[var] = str(temp)
    env["JAVA_TOOL_OPTIONS"] = '-Xms256m -Xmx768m -XX:-UsePerfData -XX:ActiveProcessorCount=2'
    env["JAVA_TOOL_OPTIONS"] += ' "-Djava.io.tmpdir=' + str(temp) + '"'
    env["JAVA_HOME"] = str(resolve("javac").resolve().parent.parent)
    env["PYTHONDONTWRITEBYTECODE"] = "1"
    env["PYTHONNOUSERSITE"] = "1"
    return env


def invocation(step, roots, work):
    command = [str(resolve(step.command[0]))]
    for arg in step.command[1:]:
        if arg == "@pe-review":
            arg = str(roots["server"] / "tools/test_zenith_windows.py")
        if arg.endswith(".sources") and step.label in {"launcher", "gm"}:
            command.extend(str(path) for path in managed_sources((work / arg).resolve(strict=True)))
        else:
            command.append(arg)
    return command


def launch(step, roots, work, log, temp):
    row = {"command": step.command, **available(work)}
    command = invocation(step, roots, work)
    stdout = log / (step.label + ".out")
    stderr = log / (step.label + ".err")
    if step.output:
        require(not os.path.lexists(work / step.output), "artifact reuse")
    env = environment(temp)
    if step.label == "server":
        # The earliest portable ZIP timestamp fixes JAR packaging; it is not a simulated game time.
        env["SOURCE_DATE_EPOCH"] = "315532800"
        row["source_date_epoch"] = int(env["SOURCE_DATE_EPOCH"])
    with stdout.open("xb") as out, stderr.open("xb") as err:
        row["start_ns"] = time.monotonic_ns()
        with subprocess.Popen(command, cwd=work, stdout=out, stderr=err, env=env) as process:
            row["pid"] = process.pid
            row["exit"] = process.wait()
        row["end_ns"] = time.monotonic_ns()
    row["stdout"] = original(stdout)
    row["stderr"] = original(stderr)
    if step.output and row["exit"] == 0:
        row["product"] = original(work / step.output)
        require(row["product"]["size"] > 0, "empty compiler output")
    return row


def progress(label, row):
    # 标准输出只留给一份机器可读回执。构建进度不能与它混写。
    print(label, row.get("exit", "blocked"), file=sys.stderr, flush=True)


def compile_all(roots, base):
    output = base / "compiled"
    log = base / "logs"
    temp = base / "temp"
    for folder in (output, log, temp):
        reserve(folder)
    rows = {}
    for step in plan():
        failed = [item for item in step.requires if rows[item].get("exit") != 0]
        if failed:
            rows[step.label] = {"blocked": failed}
        else:
            rows[step.label] = launch(step, roots, output, log, temp)
        write(log / (step.label + ".json"), rows[step.label])
        progress(step.label, rows[step.label])
    return rows


def rehearsal(roots, destination):
    require(not any(destination.is_relative_to(p) for p in roots.values()), "no writes under either tree")
    reserve(destination)
    initial = available(destination)
    source = recipe(roots)
    dependencies = external_inputs(roots["server"])
    compilers = toolchain()
    index, files, external = materialize(destination, source, dependencies)
    base = destination / "cold"
    write(destination / "inputs.json", {"code": files, "external": external})
    rows = compile_all(roots, base)
    confirm(base / "input", source, files)
    confirm(base / "input", dependencies, external)
    require(compilers == toolchain(), "compiler changed")
    require(index == original(base / "source-rehearsal.zip"), "input archive changed")
    return {
        "kind": "p14-compile-rehearsal-v1", "formal_acceptance": False,
        "archive": index, "inputs": original(destination / "inputs.json"), "compilers": compilers,
        "capacity": initial, "steps": rows,
        "failed_or_blocked": sorted(k for k in rows if rows[k].get("exit") != 0),
        "unverified": ["native Metal compile", "FXC SM2/SM3", "GPU execution", "Windows 11", "GV", "EO"],
    }
