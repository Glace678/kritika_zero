# 【模块职责】读取村庄位置广播冷测记录，逐次复算三档发送数、两种真实帧对照和并发写入时延。
# 【上游入口与下游输出】本轮服务端 JAR、空白临时目录，输出带完整试验几何、PID、数组和独立只读库回查的结果。
# 【线程模型与不变量】串行三个冷 JVM，各有 200 路同时出发的任务；按角色号和时钟拒收漏测、串轮和重复。
# 【安全修改指南（供人类与轻量 AI 阅读）】合成村庄不代表真实 TCP。不得只报稀疏广场或将异步入队当作写入返回。
import csv
import math
import os
import sqlite3
import subprocess

from zenith_anti_shortcut_gatekeeper import digest
from zenith_checkpoint import require
from zenith_hot_profiles import row, table

TRIALS = {"spaced": (100, 10, 24, 120), "crowded": (100, 10, 1, 24), "concurrent": (200, 20, 24, 24)}
RECORDS = ("meta", "layout", "emit", "dispatch", "writer")


def audience(n, columns, metres):
    peers = []
    for actor in range(n):
        x, z = divmod(actor, columns)
        one = [0, 0, 0]
        for peer in range(n):
            if actor == peer:
                continue
            u, v = divmod(peer, columns)
            distance = math.hypot(x - u, z - v) * metres
            if distance <= 90:
                band = int(distance > 18) + int(distance > 45)
                one[band] += 1
        peers.append(one)
    return peers


def recipients(groups, tick):
    values = []
    for near, middle, far in groups:
        count = near
        if tick % 3 == 0:
            count += middle
        if tick % 12 == 0:
            count += far
        values.append(count)
    return sum(n > 0 for n in values), sum(values)


def emission(tag, pid, events, frame):
    n, columns, gap, steps = TRIALS[tag]
    count, single, pair, full = frame
    stride = pair - single
    require(n == count and 6 < single < pair < full, "missing width reference")
    require(full == single + (n - 2) * stride, "nonlinear frame")
    require(len(events) == steps, "missing frames")
    groups = audience(n, columns, gap)
    for t, (tick, elapsed, packets, actors, size) in enumerate(events, start=1):
        require(t == tick and elapsed > 0, "bad interval")
        require((packets, actors) == recipients(groups, t), "cadence or audience")
        require(size == (single - stride) * packets + actors * stride, "wrong delivered byte count")
    _, times, packets, actors, sizes = zip(*events, strict=True)
    fragmented = n * (n - 1) * steps
    batched = n * steps
    geometry = dict(count=n, columns=columns, gap_metres=gap, frames=steps)
    return dict(timer=row(pid, list(times), n), input=geometry,
                packed=list(packets), members=list(actors), wire_bytes=list(sizes), sizes=frame,
                vs_unicast=dict(packets=1 - sum(packets) / fragmented,
                                bytes=1 - sum(sizes) / (fragmented * single)),
                vs_full=dict(packets=1 - sum(packets) / batched, bytes=1 - sum(sizes) / (batched * full)),
                member_reduction=1 - sum(actors) / fragmented)


def dispatch(pid, entries):
    n, _, _, steps = TRIALS["concurrent"]
    require(len(entries) == n * steps, "missing concurrent samples")
    for index, (step, seat, moved, queued, returned) in enumerate(entries):
        require((step - 1, seat) == divmod(index, n), "incorrect contender or interval")
        require(0 < moved <= queued <= returned, "completion precedes dispatch")
    _, _, moves, queues, writes = zip(*entries, strict=True)
    return dict(move=row(pid, list(moves), 1), with_enqueue=row(pid, list(queues), 1),
                with_commit=row(pid, list(writes), 1))


def parse(lines, pid):
    layout = {}
    events = {tag: [] for tag in TRIALS}
    samples = []
    results = {}
    for line in csv.reader(lines.splitlines()):
        if not line or line[0] not in RECORDS:
            continue
        kind = line[0]
        if kind == "emit":
            require(line[1] in events, "unknown series")
            events[line[1]].append([int(x) for x in line[2:]])
        elif kind == "dispatch":
            samples.append([int(x) for x in line[1:]])
        elif kind == "layout":
            require(line[1] in events and line[1] not in layout, "repeated or unknown scene")
            layout[line[1]] = [int(x) for x in line[2:]]
        else:
            require(kind not in results, "duplicated marker")
            results[kind] = [int(x) for x in line[1:]]
    require(results["meta"] == [pid] and layout.keys() == events.keys(), "missing scene or PID")
    commits, failures = results["writer"]
    require(0 < commits <= len(samples) and failures == 0, "writer errors")
    series = {tag: emission(tag, pid, events[tag], layout[tag]) for tag in TRIALS}
    return dict(pid=pid, data=series, dispatch=dispatch(pid, samples), commits=commits, errors=failures)


def reread(folder):
    path = folder / "pressure.sqlite"
    require(path.is_file() and not path.is_symlink(), "missing isolated observation")
    require(not (folder / "pressure.sqlite-wal").exists(), "database still in use")
    db = sqlite3.connect(path.resolve().as_uri() + "?immutable=1&mode=ro", uri=True)
    try:
        db.execute("PRAGMA query_only=ON")
        require(db.execute("PRAGMA quick_check").fetchall() == [("ok",)], "SQLite consistency")
        actual = db.execute("SELECT actor,clock FROM ticks ORDER BY clock,actor")
        count, _, _, steps = TRIALS["concurrent"]
        expected = ((i, step) for step in range(1, steps + 1) for i in range(count))
        require(all(a == b for a, b in zip(expected, actual, strict=True)), "missing or duplicate row")
    finally:
        db.close()
    return digest(path)


def collect(folder, classpath):
    private = folder / "isolated"
    private.mkdir(parents=True, mode=0o700)
    args = ["java", "-ea", "-Djava.io.tmpdir=" + str(folder), "-cp", classpath,
            "org.jfzr.net.aoi.VillageColdLoad", private]
    with (folder / "events.log").open("xb") as log:
        with subprocess.Popen(args, cwd=folder, stdout=log, stderr=subprocess.STDOUT) as process:
            require(process.wait(timeout=300) == 0, "AOI cold process did not finish")
    raw = (folder / "events.log").read_text(encoding="utf-8")
    require("SQLITE_BUSY" not in raw and "SQLITE_LOCKED" not in raw, "database lock reported")
    data = parse(raw, process.pid)
    data["closed_sha256"] = reread(private)
    data["log_sha256"] = digest(folder / "events.log")
    return data


def compile_load(server, output, jar, replay):
    jar_hash = digest(jar)
    runs = replay["gv01"]["runs"]
    require(len(runs) == 3 and {item["jar_sha256"] for item in runs} == {jar_hash}, "different service")
    classes = output / "classes"
    classes.mkdir()
    base = server / "server-source/src/test/java/org/jfzr/net/aoi"
    sources = sorted(base.glob("*.java"))
    require((base / "VillageColdLoad.java") in sources, "missing test")
    cp = os.pathsep.join((str(jar), str(server / "app/lib/*")))
    args = ["javac", "-encoding", "UTF-8", "--release", "21", "-cp", cp, "-d", classes, *sources]
    subprocess.run(args, cwd=output, check=True, timeout=120)
    return os.pathsep.join((str(classes), cp)), dict(jar=jar_hash, tests={p.name: digest(p) for p in sources})


def summarize(samples):
    timers = {k: table([s["data"][k]["timer"] for s in samples]) for k in TRIALS}
    delays = {k: table([s["dispatch"][k] for s in samples]) for k in samples[0]["dispatch"]}
    limits = []
    for item in samples:
        by_density = {}
        for tag, trial in item["data"].items():
            benefit = trial["vs_full"]
            by_density[tag] = benefit["packets"] >= .885 and benefit["bytes"] >= .885
        fast = item["dispatch"]["with_enqueue"]["percentiles_ns"]["99"] < 2_000_000
        limits.append(dict(reductions=by_density, enqueue_under_2ms=fast))
    return dict(runs=samples, per_tick_ns=timers, dispatch_ns=delays, limits=limits,
                scope="Synthetic village: serial event-loop drains and native encoding, not TCP.")


def profile(server, output, jar, replay):
    output.mkdir(mode=0o700)
    cp, pinned = compile_load(server, output, jar, replay)
    runs = [collect(output / f"cold-{i}", cp) for i in range(1, 4)]
    require(digest(jar) == pinned["jar"], "replaced server artifact")
    proof = summarize(runs)
    proof["source"] = pinned
    return {"aoi": [r["data"]["spaced"]["timer"] for r in runs]}, {"village.json": proof}
