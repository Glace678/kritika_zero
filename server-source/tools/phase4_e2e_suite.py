"""Phase 4: local encrypted integration, isolated SQLite and same-core A/B timings.

Uses the repository's normal local QA client and allowed synthetic accounts only.
Never targets a remote host or opens the supplied DB in writable mode.
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
import json
import math
import os
from pathlib import Path
import platform
import re
import selectors
import shutil
import struct
import subprocess
import sys
import tempfile
import time

from concurrency_e2e import Runner
from gameplay_e2e import Peer, find_java, narrow, read_wstr, wstr
from local_qa import LocalServer, select_role, village
from p3_skill_and_tower_e2e import gameplay as tower_gameplay

SER = Path(__file__).resolve().parents[2]
KEEPALIVE = 0x7363
REQUESTS = {
    0xE3BC: ("list_players", (0xF512,)),
    0x67EE: ("stage_enter", (0xA425,)),
    0xFE97: ("stage_load_request", (0x9F65, 0xDD48, 0x7B86)),
    0xD753: ("change_sector", (0x9A08,)),
    0xA6B8: ("hit", (0xE776,)),
    0x825B: ("pickup", (0xC8AD,)),
}


def ensure(condition, message):
    if not condition:
        raise AssertionError(message)


def namespace_metrics(log):
    rows = defaultdict(list)
    frames = 0
    flushes = 0
    for op, elapsed in re.findall(r"\[phase4\] handle op=(\w+) ns=(\d+)", log):
        rows["handler_" + op.lower()].append(int(elapsed) / 1e6)
    for first, inserted, elapsed in re.findall(
        r"\[phase4\] quest availability .*? first=(true|false) inserted=(\d+) ns=(\d+)", log
    ):
        millis = int(elapsed) / 1e6
        rows["quest_available"].append(millis)
        rows["quest_available_initial" if first == "true" else "quest_available_next"].append(millis)
        if int(inserted) > 0:
            rows["quest_available_with_inserts"].append(millis)
    for sent, calls in re.findall(r"\[phase4\] transport frames=(\d+) flushes=(\d+)", log):
        frames += int(sent)
        flushes += int(calls)
    return rows, {"frames": frames, "flush_calls": flushes}


def machine_cpu():
    try:
        for line in Path("/proc/cpuinfo").read_text(encoding="utf-8").splitlines():
            key, delim, value = line.partition(":")
            if delim and key.strip() == "model name":
                return value.strip()
    except OSError:
        pass
    return platform.processor() or None


def sample_summary(samples):
    values = sorted(samples)
    if not values:
        return {"n": 0}
    return {
        "n": len(values),
        **{
            name: round(values[math.ceil(q * len(values)) - 1], 3)
            for name, q in [("p50_ms", 0.5), ("p95_ms", 0.95), ("p99_ms", 0.99)]
        },
    }


def silent_while_reading(peer, seconds=35):
    """No application uplink is sent here; existing encrypted downlinks must still decode."""
    start = time.monotonic()
    end = start + seconds
    ticks = []
    with selectors.DefaultSelector() as poller:
        poller.register(peer.sock, selectors.EVENT_READ)
        while (remaining := end - time.monotonic()) > 0:
            if not poller.select(remaining):
                break
            op, payload = peer.read(timeout=5)
            if op == KEEPALIVE:
                ensure(not payload, "keepalive body changed")
                ticks.append(time.monotonic() - start)
    ensure(time.monotonic() - start >= seconds - 0.01, "fixture did not wait full idle interval")
    return ticks


def gateway_dwell(server):
    peer = Peer(server.ports[1], *server.ciphers, stage=1)
    try:
        ticks = silent_while_reading(peer)
        # Normal synthetic login after the idle window, through the unmodified authentication path.
        peer.send(
            0x712B,
            wstr("qa_phase4_gateway") + wstr("") + narrow("") + b"\0\0" + narrow(""),
            with_trailer=False,
        )
        peer.until(0x57B6)
        return ticks
    finally:
        peer.close()


class TimedRunner(Runner):
    def __init__(self, server, index, samples):
        self.samples = samples
        self.village_orders = []
        self.role_list_frame_counts = []
        self.loading_ticks = None
        self.delay_for_heartbeat = False
        self.visible_loot = set()
        self.pickups = 0
        super().__init__(server, index)

    def login(self):
        if self.g:
            self.g.close()
        self.serial = None
        start = time.perf_counter_ns()
        self.g, login_frames = self.s.login(self.acct)
        self.samples["world_gateway_login_and_list"].append((time.perf_counter_ns() - start) / 1e6)
        ensure(any(op == 0xF512 for op, _ in login_frames), "normal login did not complete ListPlayers")
        self.rx = Counter()
        self.pending = {}
        self.on_wire = []
        send = self.g.send

        def track_request(op, *args, **kwargs):
            if op == 0x8D5C and self.delay_for_heartbeat:
                self.delay_for_heartbeat = False
                self.loading_ticks = silent_while_reading(self.g)
            route = REQUESTS.get(op)
            if op in (0x8D5C, 0x9033):
                route = ("stage_loaded", (0x305A, 0x15F7))
            if route:
                name, replies = route
                self.pending[name] = (time.perf_counter_ns(), replies)
            send(op, *args, **kwargs)

        def receive(op, body):
            self.rx[op] += 1
            self.on_wire.append(op)
            self.observe([(op, body)])
            for name, (started, replies) in list(self.pending.items()):
                if op in replies:
                    metric = name if name != "stage_loaded" or op == 0x305A else "dungeon_loaded"
                    self.samples[metric].append((time.perf_counter_ns() - started) / 1e6)
                    del self.pending[name]

        self.g.on_frame = receive
        self.g.send = track_request
        self.g.send(0xE3BC)
        self.g.until(0xF512, timeout=30)
        self.role_list_frame_counts.append(len(self.on_wire))
        start = time.perf_counter_ns()
        self.observe(select_role(self.g, self.name))
        self.samples["select_player"].append((time.perf_counter_ns() - start) / 1e6)
        return village(self.g)

    def go_town(self):
        self.g.send(0xFE97, struct.pack("<I", 92))
        self.g.until(0xDD48)
        self.g.drain()
        self.g.send(0x8D5C, bytes(16))
        marker, frames = self.g.until(0x305A, timeout=20)
        ensure(not marker, "VillageLoadEnd must have the existing empty payload")
        ensure(
            len(frames) > 1 and frames[-2][0] == 0x6D54,
            "VillageLoadEnd was not immediately after the fixed NPC burst",
        )
        ensure(
            not any(op == 0x305A for op, _ in self.g.drain()),
            "duplicate VillageLoadEnd in the same load round",
        )
        self.village_orders.append(sum(op == 0x6D54 for op, _ in frames))

    def pickup_after_clear(self, _stage, _sector):
        for serial in sorted(self.visible_loot):
            self.g.send(0x825B, struct.pack("<I", serial))
            body, _ = self.g.until(0xC8AD)
            ensure(struct.unpack_from("<II", body) == (serial, 0), "visible loot pickup failed")
            self.pickups += 1


def play_lifecycle(server, index, *, dwell=False):
    samples = defaultdict(list)
    with ThreadPoolExecutor(max_workers=1) as workers:
        gateway = workers.submit(gateway_dwell, server) if dwell else None
        runner = TimedRunner(server, index, samples)
        runner.after_sector = runner.pickup_after_clear
        try:
            ensure(runner.login() == (True, "Ep01Stage01"), "fresh role should enter tutorial")
            runner.dungeon("Ep01Stage01", True)
            ensure(
                runner.login() == (False, "Ep01Village01"), "relogin did not restore natural town entry"
            )
            # The game-side idle window is at the actual town load, before StageLoaded.
            runner.delay_for_heartbeat = dwell
            runner.go_town()
            runner.dungeon("Ep01Stage02")
            ensure(
                runner.settlements == 2 and runner.gates >= 4 and runner.pickups > 0,
                "missing gameplay measures/settlements",
            )
            ensure(len(runner.village_orders) == 3, "expected three verified towns")
            report = {
                "settlements": runner.settlements,
                "sectors_changed": runner.gates,
                "normal_hits": runner.attacks,
                "visible_pickups": runner.pickups,
                "village_create_npc_counts": runner.village_orders,
                "role_list_frame_counts": runner.role_list_frame_counts,
            }
            if gateway:
                gw = gateway.result(timeout=45)
                game = runner.loading_ticks or []
                ensure(
                    len(gw) >= 3 and len(game) >= 4, "35s gateway/load window lacked expected keepalives"
                )
                ensure(
                    max(b - a for a, b in zip(gw, gw[1:])) <= 14,
                    "gateway keepalive interval exceeded tolerance",
                )
                ensure(
                    max(b - a for a, b in zip(game, game[1:])) <= 11,
                    "loading keepalive interval exceeded tolerance",
                )
                report.update(
                    gateway_35s_heartbeat_ms=[round(x * 1000, 2) for x in gw],
                    loading_35s_heartbeat_ms=[round(x * 1000, 2) for x in game],
                )
        finally:
            runner.close()
    return samples, report


def compile_regressions(jar, work):
    java = find_java()
    if not java:
        raise RuntimeError("JDK 21+ is required")
    source = SER / "server-source/src/test/java/org/jfzr/net"
    javac = Path(java).with_name("javac.exe" if os.name == "nt" else "javac")
    if not javac.is_file():
        env_jh = os.environ.get("JAVA_HOME")
        if env_jh:
            cand = Path(env_jh) / "bin" / ("javac.exe" if os.name == "nt" else "javac")
            if cand.is_file():
                javac = cand
    if not javac.is_file():
        found = shutil.which("javac")
        if found:
            javac = Path(found)
    if not javac.is_file():
        raise RuntimeError("JDK 21+ javac is required")
    libraries = sorted((SER / "app/lib").glob("*.jar"))
    classpath = os.pathsep.join(map(str, (jar, *libraries)))
    tests = ["Phase4TransportRegression", "Phase4PersistenceRegression"]
    subprocess.run(
        [
            str(javac),
            "--release",
            "21",
            "-encoding",
            "UTF-8",
            "-cp",
            classpath,
            "-d",
            str(work),
            *(str(source / (test + ".java")) for test in tests),
        ],
        check=True,
        timeout=45,
    )
    classpath = os.pathsep.join([str(work), classpath])
    outputs = []
    for test in tests:
        proc = subprocess.run(
            [
                java,
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                classpath,
                "org.jfzr.net." + test,
                str(work),
            ],
            check=True,
            text=True,
            stdout=subprocess.PIPE,
            timeout=45,
        )
        outputs.extend(
            line
            for line in proc.stdout.splitlines()
            if re.match(
                r"^(transport_wire_equal|virtual_keepalive|quest_index_parity|sqlite_wal_shutdown_clean)=",
                line,
            )
        )
    ensure(len(outputs) == 4, "missing transport or SQLite assertions")
    return outputs


@contextmanager
def fix_cpu():
    # The same logical processor is inherited by each benchmark JVM.
    if not hasattr(os, "sched_setaffinity"):
        yield None
        return
    original = os.sched_getaffinity(0)
    cpu = min(original)
    os.sched_setaffinity(0, {cpu})
    try:
        yield cpu
    finally:
        os.sched_setaffinity(0, original)


@contextmanager
def metric_options():
    old = os.environ.pop("JAVA_TOOL_OPTIONS", None)
    value = " ".join(filter(None, (old, "-Djfzr.phase4.metrics=true")))
    os.environ["JAVA_TOOL_OPTIONS"] = value
    try:
        yield
    finally:
        if old is None:
            del os.environ["JAVA_TOOL_OPTIONS"]
        else:
            os.environ["JAVA_TOOL_OPTIONS"] = old


def private_logs(server):
    return (server.logs / "console.log").read_text(encoding="utf-8", errors="replace")


def benchmark_one(args, jar, work, serial, *, dwell=False):
    with metric_options(), LocalServer(jar, args.db, args.resource_root, work) as cold:
        timings, cases = play_lifecycle(cold, serial, dwell=dwell)
        cold_ms = cold.ready_ms
    cold.verify_log()
    log = private_logs(cold)
    if dwell:
        ensure(
            "transport had no inbound or successful outbound progress" not in log,
            "unexpected transport-idle warning under verified keepalive",
        )
        ensure(
            "空闲" not in "\n".join(x for x in log.splitlines() if " WARN " in x),
            "legacy connection-idle warning still present",
        )
        preload = [line for line in log.splitlines() if "[phase4] quest index ready" in line]
        ensure(
            len(preload) == 1 and "[main]" in preload[0],
            "quest snapshot should prewarm once off the event loop",
        )
    server_metrics, counts = namespace_metrics(log)
    timings.update(server_metrics)
    with metric_options(), LocalServer(jar, args.db, args.resource_root, work, clone=False) as warm:
        warm_ms = warm.ready_ms
    warm.verify_log()
    warm_log = private_logs(warm)
    timings["cold_process_ready"].append(cold_ms)
    timings["warm_process_ready"].append(warm_ms)
    for name, text in [("cold_catalog_seed", log), ("warm_catalog_seed", warm_log)]:
        value = re.search(r"catalog seed=\S+ products=\d+ time_ms=(\d+)", text)
        if value:
            timings[name].append(float(value[1]))
    with jar.open("rb") as handle:
        digest = hashlib.file_digest(handle, "sha256").hexdigest()
    return timings, {
        "journey": cases,
        "transport": counts,
        "jar_sha256": digest,
        "warm_seed_skips": "catalog seed=unchanged/skip" in warm_log,
    }


def run_full_extras(args, work):
    with LocalServer(args.jar, args.db, args.resource_root, work / "tower") as tower:
        results = tower_gameplay(tower)
        ensure(
            results["tower_floors_cleared"] == 60
            and results["one_persistent_clear_and_reward_receipt_per_tier"],
            "tower did not finish across the three predefined test tiers",
        )
    tower.verify_log()
    concurrency_dir = work / "concurrent"
    subprocess.run(
        [
            sys.executable,
            str(Path(__file__).with_name("concurrency_e2e.py")),
            "--jar",
            str(args.jar),
            "--db",
            str(args.db),
            "--resource-root",
            str(args.resource_root),
            "--work-dir",
            str(concurrency_dir),
        ],
        check=True,
        timeout=480,
    )
    concurrency = json.loads((concurrency_dir / "concurrency-result.json").read_text())
    ensure(
        concurrency["zero_server_errors"] and concurrency["accounts"] == 3,
        "concurrent SQLite path failed",
    )
    return {
        "tower_tiers": len(results["tiers"]),
        "tower_floors": results["tower_floors_cleared"],
        "concurrent_tcp_accounts": concurrency["accounts"],
        "concurrent_writes_clean": True,
    }


def write_report(root, report):
    json_report = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    with (root / "phase4-perf-measurements.json").open("x", encoding="utf-8") as fp:
        fp.write(json_report)
    lines = [
        "# 四期回环配对实测",
        "",
        "单位为毫秒；样本小的 P99 不外推。",
        "",
        "| 指标 | 基线 n/P50/P95/P99 | 优化 n/P50/P95/P99 |",
        "|---|---:|---:|",
    ]

    def format_values(values):
        return "/".join(str(values.get(k, "—")) for k in ("n", "p50_ms", "p95_ms", "p99_ms"))

    all_names = {name for result in report["timings"].values() for name in result}
    for name in sorted(all_names):
        before = report["timings"].get("before", {}).get(name, {})
        after = report["timings"].get("after", {}).get(name, {})
        lines.append(f"| {name} | {format_values(before)} | {format_values(after)} |")
    with (root / "phase4-perf-measurements.md").open("x", encoding="utf-8") as fp:
        fp.write("\n".join(lines) + "\n")
    print(json_report)


def cleanup_disposable_database(folder):
    # Clean only this run's disposable DB and preserve aggregate evidence.
    for suffix in ("", "-wal", "-shm"):
        target = folder / ("test-only.db" + suffix)
        for _ in range(5):
            try:
                target.unlink(missing_ok=True)
                break
            except PermissionError:
                time.sleep(0.15)


def run_benchmark_pairs(args, work, totals, report):
    for lap in range(args.pairs):
        sides = (
            [("before", args.baseline_jar), ("after", args.jar)]
            if args.baseline_jar
            else [("after", args.jar)]
        )
        if lap % 2:
            sides.reverse()
        for name, jar in sides:
            times, run = benchmark_one(
                args, jar, work / f"{lap}-{name}", 965, dwell=(name == "after" and lap == 0)
            )
            for k, values in times.items():
                totals[name][k].extend(values)
            report["runs"].setdefault(name, []).append(run)
            cleanup_disposable_database(work / f"{lap}-{name}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ("jar", "work-dir"):
        parser.add_argument("--" + option, required=True, type=Path)
    for option in ("db", "resource-root", "baseline-jar"):
        parser.add_argument("--" + option, type=Path)
    parser.add_argument("--mode", choices=("unit", "lifecycle", "full"), default="full")
    parser.add_argument("--pairs", type=int, default=1)
    args = parser.parse_args()
    if args.mode != "unit" and (not args.db or not args.resource_root):
        parser.error("non-unit modes require --db and --resource-root")
    if not 1 <= args.pairs <= 10:
        parser.error("--pairs must be between 1 and 10")
    root = args.work_dir.resolve()
    root.mkdir(parents=True, exist_ok=True)
    if (root / "phase4-perf-measurements.json").exists():
        parser.error("choose a new output directory")
    report = {
        "mode": args.mode,
        "paired_rounds": args.pairs if args.baseline_jar else 0,
        "machine": platform.machine(),
        "cpu_model": machine_cpu(),
        "kernel": platform.release(),
        "runs": {},
        "timings": {},
        "unit_results": [],
    }
    runtime = subprocess.run(
        [find_java(), "-version"], timeout=10, check=True, capture_output=True, text=True
    )
    report["jvm_version"] = next(line for line in runtime.stderr.splitlines() if "version" in line)
    with tempfile.TemporaryDirectory(
        prefix="phase4-local-", dir=root, ignore_cleanup_errors=True
    ) as folder:
        work = Path(folder)
        report["unit_results"] = compile_regressions(args.jar, work)
        if args.mode != "unit":
            totals = {"before": defaultdict(list), "after": defaultdict(list)}
            with fix_cpu() as cpu:
                report["cpu_affinity"] = cpu
                run_benchmark_pairs(args, work, totals, report)
            report["timings"] = {
                name: {k: sample_summary(v) for k, v in values.items()}
                for name, values in totals.items()
                if values
            }
            if args.mode == "full":
                report["extras"] = run_full_extras(args, work)
    report["zero_server_errors"] = True if args.mode != "unit" else None
    write_report(root, report)


if __name__ == "__main__":
    main()
