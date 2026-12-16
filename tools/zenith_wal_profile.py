# 【模块职责】在隔离库核实真实批写器返回与 WAL 显式检查点时延，分别保留原始计时，不等同于断电验证。
# 【上游入口与下游输出】输入同版 JAR 与源码快照；每个冷 JVM 独立创建空白库，成品由只读连接再核行数。
# 【线程模型与不变量】串行三进程，各 128 个事务，每次 8 行；不读取现有存档或复用已有库。
# 【安全修改指南（供人类与轻量 AI 阅读）】仅传入刚在同一构建中校验的 JAR，改变行数或同步模式要改对照。
import csv
import os
import sqlite3
import subprocess

from zenith_anti_shortcut_gatekeeper import digest
from zenith_checkpoint import require
from zenith_hot_profiles import row, table


def parse(raw, pid):
    markers = []
    samples = []
    for line in csv.reader(raw.splitlines()):
        if not line:
            continue
        if line[0] == "meta":
            markers.append(tuple(map(int, line[1:])))
        if line[0] == "sample":
            require(len(markers) == 1, "sample outside declared run")
            ordinal, ack, checkpoint, pending, count = map(int, line[1:])
            require(ordinal == len(samples) and count == (ordinal + 1) * 8, "commit visibility or sequence")
            require(pending > 32, "empty WAL")
            samples.append((ack, checkpoint, pending, count))
    require(markers == [(pid, 128, 8)] and len(samples) == 128, "process or transaction count")
    ack, checkpoint, pending, count = zip(*samples, strict=True)
    return dict(acknowledgement=row(pid, list(ack), 8), checkpoint=row(pid, list(checkpoint), 8),
                pending_bytes=list(pending), visible_rows=list(count))


def independent_read(folder):
    path = folder / "synthetic.sqlite"
    require(not path.is_symlink() and path.is_file(), "missing generated SQLite")
    require(not (folder / "synthetic.sqlite-wal").exists(), "writer still open")
    connection = sqlite3.connect(path.resolve().as_uri() + "?mode=ro&immutable=1", uri=True)
    try:
        connection.execute("PRAGMA query_only=ON")
        require(connection.execute("PRAGMA quick_check").fetchall() == [("ok",)], "SQLite consistency")
        sql = "SELECT COUNT(*),MIN(id),MAX(id),SUM(payload=zeroblob(3072)) FROM synthetic_wal"
        require(connection.execute(sql).fetchone() == (1024, 0, 1023, 1024), "post-close content mismatch")
    finally:
        connection.close()
    return digest(path)


def measure(output, number, classpath):
    root = output / ("restart-" + str(number))
    database = root / "isolated"
    database.mkdir(mode=0o700, parents=True)
    args = ["java", "-ea", "-Djava.io.tmpdir=" + str(root), "-cp", classpath, "WalColdReceipt", database]
    with subprocess.Popen(args, cwd=root, stdout=subprocess.PIPE, stderr=subprocess.PIPE) as process:
        raw, errors = process.communicate(timeout=240)
    with (root / "stdout.log").open("xb") as target:
        target.write(raw)
    with (root / "stderr.log").open("xb") as target:
        target.write(errors)
    require(process.returncode == 0, "writer did not complete")
    report = parse(raw.decode("utf-8"), process.pid)
    report["stdout_sha256"] = digest(root / "stdout.log")
    report["closed_sha256"] = independent_read(database)
    return report


def build_test(server, output, jar, replay):
    jar_hash = digest(jar)
    runs = replay["gv01"]["runs"]
    require(len(runs) == 3 and {r["jar_sha256"] for r in runs} == {jar_hash}, "different server.jar")
    classes = output / "classes"
    classes.mkdir()
    source = server / "server-source/src/test/java/WalColdReceipt.java"
    libraries = server / "app/lib/*"
    cp = os.pathsep.join((str(jar), str(libraries)))
    args = ["javac", "-encoding", "UTF-8", "--release", "21", "-cp", cp, "-d", classes, source]
    subprocess.run(args, cwd=output, timeout=120, check=True)
    meta = dict(jar=jar_hash, source=digest(source), compiled=digest(classes / "WalColdReceipt.class"))
    return os.pathsep.join((str(classes), cp)), meta


def profile(server, output, jar, replay):
    output.mkdir(mode=0o700)
    classpath, hashes = build_test(server, output, jar, replay)
    cases = [measure(output, n, classpath) for n in range(1, 4)]
    require(hashes["jar"] == digest(jar), "JAR changed during test")
    ack = [case["acknowledgement"] for case in cases]
    flushed = [case["checkpoint"] for case in cases]
    proof = dict(scope="SQLite NORMAL: COMMIT acknowledgement versus separate TRUNCATE checkpoint, no power loss.",
                 input_sha256=hashes, checks=cases, ack_ns=table(ack), checkpoint_ns=table(flushed))
    return {"wal": flushed}, {"durability.json": proof}
