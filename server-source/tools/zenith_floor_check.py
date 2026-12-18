# 【模块职责】真实调用已编译的服务端维护入口与客户端静态对账器，检验三轮字段摘要而不进入玩家数据库。
# 【上游入口与下游输出】输入本轮 server.jar、两个源树、已封存的静态表；新目录中分别保存原始回执和判定。
# 【线程模型与不变量】三个独立 JVM 和三个独立 Python 进程，任一摘要、退出码或拒绝条件异常均失败。
# 【安全修改指南（供人类与轻量 AI 阅读）】不修改归档；三轮一致与正式 GV-81、XML 全量同版本是不同结论。
"""Check native floor observation through the production entry point."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys


def require(value, reason):
    if not value:
        raise ValueError("floor observation: " + reason)


def capture(command, cwd):
    streams = dict(stdout=subprocess.PIPE, stderr=subprocess.PIPE, stdin=subprocess.DEVNULL)
    proc = subprocess.Popen(command, cwd=cwd, **streams)
    try:
        out, err = proc.communicate(timeout=120)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.communicate()
        raise
    return proc.returncode, proc.pid, out, err


def jvm(args):
    library = args.server / "app/lib/*"
    fields = [str(args.jar), str(library)]
    require(all(os.pathsep not in value for value in fields), "ambiguous classpath")
    return ["java", "-ea", "-Xms256m", "-Xmx768m", "-cp", os.pathsep.join(fields), "org.jfzr.ServerEntry"]


def server_receipt(data):
    raw = [line.split("=", 1) for line in data.decode("ascii").splitlines()]
    values = dict(raw)
    require(len(raw) == 5 and values.keys() == {"floors", "targets", "bytes", "used", "sha256"}, "server receipt")
    return {key: value if key == "sha256" else int(value) for key, value in raw}


def crosscheck(args, out, trial):
    rc, java_pid, server, err = capture([*jvm(args), "--inspect-floors", str(args.folder)], out)
    (out / f"server-{trial}.txt").write_bytes(server)
    (out / f"server-{trial}.stderr").write_bytes(err)
    require(rc == 0, "server preflight failed")
    expected = server_receipt(server)
    cmd = [sys.executable, "-I", "-B", str(args.client / "tools/zenith_floor_audit.py")]
    opts = ["--folder", str(args.folder), "--xml", str(args.xml), "--require-xml-parity"]
    rc, client_pid, client, err = capture([*cmd, *opts], out)
    (out / f"client-{trial}.json").write_bytes(client)
    (out / f"client-{trial}.stderr").write_bytes(err)
    require(rc in (0, 3), "client preflight failed")
    observed = json.loads(client)
    require(expected == observed["native"], "independent typed fields differ")
    require(not observed["gameplay_verified"] and not observed["complete_gv81"], "wrong scope")
    xml = observed["xml"]
    aligned = not xml["native_only"] and xml["counts"].get("equal_observed_fields") == xml["rows"]
    require((rc == 0) == aligned, "hidden XML discrepancies")
    return observed, {"trial": trial, "java_pid": java_pid, "python_pid": client_pid, "xml_strict_exit": rc}


def check_refusals(args, out):
    empty = out / "empty"
    empty.mkdir()
    for flags in (["--inspect-floors", str(empty)], ["--inspect-floors", str(empty), "--import-sdb"]):
        rc, _, text, err = capture([*jvm(args), *flags], out)
        require(rc != 0 and not text and err and not list(empty.iterdir()), "preflight did not refuse closed")


def main():
    app = argparse.ArgumentParser(description=__doc__)
    for key in ("server", "client", "jar", "folder", "xml", "output"):
        app.add_argument("--" + key, type=Path, required=True)
    args = app.parse_args()
    for key, path in vars(args).items():
        setattr(args, key, path.resolve(strict=key != "output"))
    args.output.mkdir(mode=0o700, parents=True, exist_ok=False)
    observations = []
    results = []
    for trial in range(1, 4):
        report, meta = crosscheck(args, args.output, trial)
        observations.append(report)
        results.append(meta)
    require(all(item == observations[0] for item in observations), "rounds differ")
    check_refusals(args, args.output)
    summary = {"observation": observations[0], "processes": results, "refusal_controls": 2}
    text = json.dumps(summary, indent=2, sort_keys=True) + "\n"
    (args.output / "receipt.json").write_text(text, encoding="utf-8")
    print("3 independent floor preflights agree; GV-81 not certified")


if __name__ == "__main__":
    main()
