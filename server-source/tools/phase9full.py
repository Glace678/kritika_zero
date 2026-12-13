"""Owner's local build only: 100 synthetic player profiles, normal account creation, selection and catalog queries.
There is deliberately no host/port input. Never connect to a live profile database or external server.
"""

from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import argparse
import json
import os
import re
from threading import Barrier
import time

from concurrency_e2e import Runner
from local_qa import LocalServer, rss_kib
from roundtwo_tcp import my_products


def elapsed(start):
    return 1000 * (time.monotonic() - start)


def percentiles(samples):
    a = sorted(samples)
    return {
        key: round(a[(n * len(a) - 1) // 100], 3)
        for n, key in ((50, "p50ms"), (95, "p95ms"), (99, "p99ms"))
    }


def admit_players(server, args, join, players, login_times, sampled_rss):
    # Stagger logins. Keep all accepted sessions alive, then issue low-rate in-game reads.
    with ThreadPoolExecutor(3) as admissions:
        for i in range(0, args.players, 5):
            batch = [admissions.submit(join, j) for j in range(i, min(i + 5, args.players))]
            for future in batch:
                actor, cost = future.result()
                players.append(actor)
                login_times.append(cost)
            sampled_rss.append(rss_kib(server.proc.pid))
            print(
                "Independent encrypted profiles:",
                len(players),
                "RSS KiB:",
                sampled_rss[-1],
                flush=True,
            )


def measure_catalog_reads(args, players, read, sampled_rss, server, rounds, calls):
    with ThreadPoolExecutor(12) as pool:
        for _ in range(rounds):
            calls.extend(pool.map(read, players))
            sampled_rss.append(rss_kib(server.proc.pid))
            time.sleep(0.4)
    barrier = Barrier(args.players)

    def together(player):
        barrier.wait(timeout=20)
        return read(player)

    # Five synchronized, ordinary MyProducts reads per player. Only on this process's disposable server.
    burst = []
    with ThreadPoolExecutor(args.players) as pool:
        for _ in range(rounds):
            burst.extend(pool.map(together, players))
            sampled_rss.append(rss_kib(server.proc.pid))
            time.sleep(0.4)
    return burst


def summarize_dispatch(server, result, calls):
    # Choose exactly one complete sink, never concatenate duplicate console/file logs.
    timings = []
    for output in ("server.log", "console.log"):
        file = server.logs / output
        if not file.is_file():
            continue
        timings = [
            int(t) * 1e-6
            for t in re.findall(r"P9_DISPATCH op=14484 nanos=(\d+)", file.read_text(errors="replace"))
        ]
        if len(timings) == result["requests"]:
            break
    assert len(timings) == result["requests"], (len(timings), result["requests"])
    result["serverDispatch"] = {
        "samples": len(timings),
        "unit": "ms",
        "scope": "typed decode, business, statistics WAL commit and encode; excludes network and socket queues",
        "ordinary": percentiles(timings[: len(calls)]),
        "simultaneous": percentiles(timings[len(calls) :]),
        "combined": percentiles(timings),
    }


def run(args):
    os.environ["JAVA_TOOL_OPTIONS"] = (
        os.environ.get("JAVA_TOOL_OPTIONS", "")
        + " -Djfzr.p9.endgame=true -Djfzr.p9.aoi=true -Djfzr.p9.dispatchTiming=true"
    )
    with LocalServer(args.jar, args.db, args.resource_root, args.work_dir) as server:
        assert server.query("SELECT count(*) FROM account")[0][0] == 0, "static catalog only"
        players = []
        login_times = []
        sampled_rss = []
        calls = []

        def join(i):
            start = time.monotonic()
            actor = Runner(server, 300 + i)
            try:
                assert actor.login() == (True, "Ep01Stage01")
                assert actor.g.enc and actor.g.dec
                return actor, elapsed(start)
            except BaseException:
                actor.close()
                raise

        def read(player):
            start = time.monotonic()
            my_products(player.g)
            return elapsed(start)

        try:
            admit_players(server, args, join, players, login_times, sampled_rss)
            assert len({p.cid for p in players}) == args.players
            assert server.query("SELECT count(*) FROM game_character")[0][0] == args.players
            rounds = 5
            burst = measure_catalog_reads(args, players, read, sampled_rss, server, rounds, calls)
            rows = server.query(
                "SELECT owner,accepted,denied FROM p9_wire_statistics WHERE op=?", (0x3894,)
            )
            assert len(rows) == args.players and all(
                yes == 2 * rounds and no == 0 for _, yes, no in rows
            )
            assert {who for who, _, _ in rows} == {p.cid for p in players}
            result = dict(
                clients=len(players),
                stagedAdmissions=3,
                readWorkers=12,
                allPeersOpen=True,
                setup="normal login + native creation + selection + tutorial entry",
                transport="encrypted loopback; not a populated village simulation",
                login=percentiles(login_times),
                ordinaryReadRTT=percentiles(calls),
                requests=len(calls) + len(burst),
                simultaneousReadRTT=percentiles(burst),
                simultaneousWorkers=args.players,
                acknowledgedRows=len(rows),
                rssSamplePeakKiB=max(sampled_rss),
            )
        finally:
            for actor in players:
                actor.close()
    server.verify_log()
    summarize_dispatch(server, result, calls)
    result["zero_server_errors"] = True
    print(json.dumps(result))
    (args.work_dir / "report.json").write_text(json.dumps(result, indent=2) + "\n")


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    for key in ("jar", "db", "resource-root", "work-dir"):
        p.add_argument("--" + key, required=True, type=Path)
    p.add_argument("--players", type=int, default=100, choices=(5, 100))
    run(p.parse_args())
