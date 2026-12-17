#!/usr/bin/env python3
"""【模块职责】在全新证据目录串行实跑十类属性检查，保留逐种子和失败回执；不负责发布。
【上游入口与下游输出】输入用户自有静态资源、已冻结双仓和同轮构建；输出 properties.json 供十锁独立重算。
【线程模型与不变量】每阶段只运行一次，阶段间可续；不允许旧输出覆写或换包。不访问正式游戏或玩家存档。
【安全修改指南（供人类与轻量 AI 阅读）】运行前核对本地制品来源，目录必须私有。速度失败即使几何正确也返回 1。
"""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys

from zenith_anti_shortcut_gatekeeper import digest, fingerprint
from zenith_property_data import decode, freeze, require, sha
from zenith_property_proofs import assess, reconstruct

SERVER = Path(__file__).resolve().parents[1]
PHASES = ("prepare", "impact", "prices", "arena", "touch", "slice", "finance", "seal")
FILES = ("jar", "catalogue", "library", "selection", "android", "legacy", "lua")


def save(path, data):
    with path.open("x", encoding="utf-8", newline="\n") as stream:
        stream.write(freeze(data) + "\n")
        stream.flush()
        os.fsync(stream.fileno())


def identities(args):
    inputs = {key: digest(getattr(args, key)) for key in FILES}
    require(inputs["catalogue"] == args.sha256, "the static catalogue is not the intended source")
    require(args.jar.name == "server.jar", "expected the clean build named server.jar")
    source = dict(server=fingerprint(SERVER), client=fingerprint(args.client))
    return dict(source=source, inputs=inputs)


def commands(args):
    tests = args.client / "tools/zenith_physics_tests"
    tools = SERVER / "server-source/tools"
    return dict(
        impact=[args.client / "tools/verify-overlay-parity.py", "--zenith-impact",
                "--server-repo", SERVER, "--server-jar", args.jar,
                "--resource-root", args.resources, "--lua", args.lua],
        prices=[tools / "zenith_shop_network.py", "--catalogue", args.catalogue, "--sha256", args.sha256,
                "--jar", args.jar, "--lib", SERVER / "app/lib"],
        arena=[tests / "arena_check.py", "--server", SERVER],
        touch=[tests / "touch_verify.py", "--server", SERVER, "--library", args.library,
               "--selection", args.selection, "--android", args.android],
        slice=[tests / "slice_check.py", "--legacy", args.legacy, "--parser", args.parser],
        finance=[tools / "zenith_ledger_verify.py", "--resources", args.resources, "--rounds", "10000",
                 "--seeds", "1436011", "1436013", "1436027"],
    )


def isolated_env(args, destination):
    tmp = destination / "tmp"
    tmp.mkdir()
    env = dict(os.environ)
    for key in ("TMPDIR", "TMP", "TEMP"):
        env[key] = os.fspath(tmp)
    client = args.client
    paths = [client, client / "tools", client / "tools/zenith_physics_tests"]
    if env.get("PYTHONPATH"):
        paths.append(env["PYTHONPATH"])
    env["PYTHONPATH"] = os.pathsep.join(map(os.fspath, paths))
    env["PYTHONDONTWRITEBYTECODE"] = "1"
    # 并行容器内相同 PID 会争用共享 JVM 统计文件；不能忽略任何混入输出的诊断。
    prior = env.get("JAVA_TOOL_OPTIONS", "")
    env["JAVA_TOOL_OPTIONS"] = (prior + ' -XX:-UsePerfData "-Djava.io.tmpdir=' + os.fspath(tmp) + '"').strip()
    return env


def available(path):
    free = shutil.disk_usage(path).free
    require(free >= 1024 ** 3, "insufficient isolated disk")
    info = Path("/proc/meminfo")
    if not info.exists():
        return dict(disk=free, available=None)
    lines = info.read_text(encoding="ascii").splitlines()
    memory = next(int(row.split()[1]) * 1024 for row in lines if row.startswith("MemAvailable:"))
    require(memory >= 2 * 1024 ** 3, "insufficient host memory")
    return dict(disk=free, available=memory)


def invoke(args, folder, stage, plan):
    require(not (folder / stage).exists(), "isolated run already exists: " + stage)
    current = folder / "process" / stage
    current.mkdir()
    environment = isolated_env(args, current)
    command = [sys.executable, "-B", *commands(args)[stage], "--output", folder / stage]
    resources = available(current)
    with (current / "stdout.log").open("xb") as out, (current / "stderr.log").open("xb") as err:
        proc = subprocess.Popen(command, cwd=current, env=environment, stdout=out, stderr=err)
        status = proc.wait()
    reports = {"impact": "result.json", "finance": "verified.json"}
    result = folder / stage / reports.get(stage, "receipt.json")
    receipt = dict(phase=stage, pid=proc.pid, code=status, **resources)
    receipt["plan_sha256"] = sha(freeze(plan).encode("utf-8"))
    if result.is_file():
        receipt["report_sha256"] = digest(result)
    save(current / "status.json", receipt)
    if stage == "slice" and status == 1:
        report = decode((folder / stage / "receipt.json").read_bytes())
        require(report["unchanged"] and report["under_500us_all"] is False, "slice crash")
        require(report["exit"] == status, "unexpected slice return")
        print("slice geometry available, strict latency FAILED", flush=True)
    else:
        require(status == 0, "failed suite: " + stage)
    return status


def seal(args, source):
    index = reconstruct(args.evidence, source)
    save(args.evidence / "properties.json", index)
    report = assess(args.evidence, source)
    require(report["passed"], "property readback failed")
    for key, result in report["categories"].items():
        print(key, result["seeds"], result["errors"], flush=True)
    failed = report["slice_latency_separately"]
    print("property checks passed; independent slice timing exit", failed, flush=True)
    return failed


def execute(args):
    folder = args.evidence / "invariants"
    plan = identities(args)
    selected = list(PHASES) if args.phase == "all" else [args.phase]
    status = 0
    for stage in selected:
        print("starting", stage, flush=True)
        if stage == "prepare":
            require(not (args.evidence / "properties.json").exists(), "index exists")
            folder.mkdir(mode=0o700)
            (folder / "process").mkdir()
            save(folder / "inputs.json", plan)
            continue
        stored = decode((folder / "inputs.json").read_bytes())
        require(plan == stored and folder.resolve() == folder, "changed plan")
        if stage == "seal":
            status |= seal(args, plan["source"])
        else:
            status |= invoke(args, folder, stage, plan)
        require(plan == identities(args), "source or external input changed")
    return status


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("client", "resources", "evidence", "parser", *FILES):
        parser.add_argument("--" + name, required=True, type=Path)
    parser.add_argument("--sha256", required=True, help="SHA256 of the read-only, static-only SQLite catalogue")
    parser.add_argument("--phase", choices=("all", *PHASES), default="all")
    args = parser.parse_args()
    for key, value in vars(args).items():
        if isinstance(value, Path):
            require(not value.is_symlink(), "ambiguous input path: " + key)
            setattr(args, key, value.resolve(strict=True))
    for root in (SERVER, args.client, args.resources, args.parser):
        require(root.is_dir() and not args.evidence.is_relative_to(root), "use private external evidence")
    require(args.evidence.is_dir(), "create the evidence root first")
    return execute(args)


if __name__ == "__main__":
    raise SystemExit(main())
