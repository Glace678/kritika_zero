# 【模块职责】复核同版 Linux 隔离启动从空库到本地监听、关闭的真实生命周期。
# 【上游入口与下游输出】显式接收门槛构建包及两个新目录，标准输出测试摘要。
# 【线程模型与不变量】串行，只观察自有子进程的监听；不向端口写包，不注册服务。
# 【安全修改指南】验证独立给定的门槛 JAR 摘要、SQLite 只读复核与仅对子进程发送 TERM。

import argparse
import hashlib
import json
import os
from pathlib import Path
from contextlib import closing
import signal
import sqlite3
import subprocess
import sys
import time


READY = "服务端就绪"
CLOSING = "收到退出信号"
SCHEMA_DONE = "--schema-only 完成"


def require(value, reason):
    if not value:
        raise ValueError(reason)


def command(args, mode, root):
    launcher = Path(__file__).with_name("local_service.py")
    cmd = [sys.executable, "-IB", str(launcher), mode, "--bundle", args.bundle,
           "--java-home", args.java_home, "--work-root", str(root), "--jar", args.jar,
           "--jar-sha256", args.jar_sha256, "--seed", args.seed, "--resources", args.resources]
    for key, value in zip(("worldstatus", "gateway", "game"), args.ports, strict=True):
        cmd.extend(("--" + key + "-port", str(value)))
    return cmd


def run_cli(argv):
    return subprocess.run(argv, capture_output=True, text=True,
                          check=False, env=clean_environment())


def clean_environment():
    return {"PATH": "/usr/bin:/bin", "LC_ALL": "C.UTF-8"}


def owned_inodes(pid):
    output = set()
    for path in Path("/proc", str(pid), "fd").iterdir():
        try:
            target = os.readlink(path)
        except FileNotFoundError:
            continue
        if target.startswith("socket:[") and target.endswith("]"):
            output.add(target[8:-1])
    return output


def socket_list(pid):
    owned = owned_inodes(pid)
    output = set()
    for name in ("tcp", "tcp6"):
        path = Path("/proc", str(pid), "net", name)
        if name == "tcp6" and not path.exists():
            continue
        with path.open(encoding="ascii") as handle:
            next(handle)
            for line in handle:
                row = line.split()
                if len(row) > 9 and row[3] == "0A" and row[9] in owned:
                    address, port = row[1].split(":")
                    output.add(normalize_listener(name, address, int(port, 16)))
    return output


def normalize_listener(family, address, port):
    # Linux may store an IPv4 loopback socket as IPv4-mapped TCP6.
    if family == "tcp6" and address == "0000000000000000FFFF00000100007F":
        return "tcp", "0100007F", port
    return family, address, port


def read_log(root):
    path = root / "logs/server.log"
    try:
        with path.open("rb") as stream:
            length = path.stat().st_size
            stream.seek(max(0, length - 1048576))
            return stream.read(1048576).decode("utf-8", errors="replace")
    except FileNotFoundError:
        return ""


def database_status(root):
    path = root / "state/local.sqlite"
    require(path.is_file() and not path.is_symlink(), "generated SQLite file missing")
    for suffix in ("-wal", "-journal"):
        side = path.with_name(path.name + suffix)
        require(not side.exists() or side.stat().st_size == 0, "SQLite changes not fully settled")
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        check = db.execute("PRAGMA integrity_check").fetchall()
        tables = db.execute("SELECT count(*) FROM sqlite_schema WHERE type='table'").fetchone()[0]
        require(db.execute("SELECT count(*) FROM Quest").fetchone()[0] > 0, "no imported quest data")
        for name in ("account", "game_character", "character_inventory", "character_skill"):
            require(db.execute("SELECT 1 FROM " + name + " LIMIT 1").fetchone() is None, "nonempty player table")
    require(check == [("ok",)] and tables > 0, "new SQLite integrity/schema check failed")
    return tables


def wait_ready(proc, root, expected):
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline and proc.poll() is None:
        try:
            seen = socket_list(proc.pid)
        except FileNotFoundError:
            break
        require(not seen - expected, "child opened an unexpected listener")
        if seen == expected and READY in read_log(root):
            return seen
        time.sleep(.1)
    raise ValueError("child did not become ready")


def stop_own_process(proc):
    if proc.poll() is None:
        proc.send_signal(signal.SIGTERM)
    try:
        return proc.wait(timeout=15)
    except subprocess.TimeoutExpired as error:
        raise ValueError("child did not stop after TERM; no forced kill sent") from error


def spawn(argv):
    return subprocess.Popen(argv, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                            stderr=None, env=clean_environment())


def schema_phase(args, root):
    proc = spawn(command(args, "schema", root))
    try:
        code = proc.wait(timeout=30)
    finally:
        stop_own_process(proc)
    require(code == 0 and SCHEMA_DONE in read_log(root), "schema-only did not complete")
    return database_status(root)


def serve_phase(args, root):
    expected = {("tcp", "0100007F", port) for port in args.ports}
    proc = spawn(command(args, "serve", root))
    try:
        ready = wait_ready(proc, root, expected)
    finally:
        code = stop_own_process(proc)
    require(code in (0, 143, -signal.SIGTERM), "unexpected shutdown status")
    require(CLOSING in read_log(root), "graceful shutdown hook not observed")
    return dict(ports=sorted(port for _, _, port in ready), exit_status=code,
                shutdown_hook=True, sqlite_tables=database_status(root))


def assert_rejections(args, schema_root, serve_root):
    attempt = run_cli(command(args, "check", schema_root))
    require(attempt.returncode == 2 and "must be new" in attempt.stderr, "existing root not rejected")
    attempt = run_cli(command(args, "check", serve_root) + ["--alien-config", "fixture"])
    require(attempt.returncode == 2 and "unrecognized arguments" in attempt.stderr,
            "unknown option not rejected")


def run(args):
    schema_root = Path(args.schema_root)
    serve_root = Path(args.serve_root)
    require(schema_root.is_absolute() and serve_root.is_absolute(), "absolute run roots required")
    require(schema_root != serve_root, "schema and service need separate roots")
    with Path(args.jar).open("rb") as stream:
        require(hashlib.file_digest(stream, "sha256").hexdigest() == args.jar_sha256,
                "gate build checksum mismatch")
    for root in (schema_root, serve_root):
        prepared = run_cli(command(args, "check", root))
        require(prepared.returncode == 0 and not root.exists(), "static launch preparation failed")
    rendered = run_cli(command(args, "unit", serve_root))
    require(rendered.returncode == 0 and "[Service]" in rendered.stdout and not serve_root.exists(),
            "unit generation wrote a work root or failed")
    schema = schema_phase(args, schema_root)
    serve = serve_phase(args, serve_root)
    assert_rejections(args, schema_root, serve_root)
    return dict(scope="local lifecycle only", jar_sha256=args.jar_sha256, schema_tables=schema,
                serve=serve, unit_stdout_only=True, rejected=2, protocol_checks=False)


def main():
    parser = argparse.ArgumentParser(allow_abbrev=False, description=__doc__)
    for name in ("bundle", "java-home", "jar", "jar-sha256", "seed", "resources", "schema-root", "serve-root"):
        parser.add_argument("--" + name, required=True)
    parser.add_argument("--ports", required=True, type=int, nargs=3)
    args = parser.parse_args()
    try:
        print(json.dumps(run(args), sort_keys=True))
    except (OSError, ValueError, subprocess.TimeoutExpired) as error:
        parser.exit(1, f"Isolated smoke failed: {error}\n")


if __name__ == "__main__":
    main()
