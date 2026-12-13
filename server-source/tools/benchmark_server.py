"""Paired GNU/Linux loopback benchmark. Outputs timing/aggregates only, not game records.
Cold means first process on a fresh seed copy, not a flushed operating-system page cache.
The hot measurement uses the same already-started private DB in a second JVM."""

import argparse, concurrent.futures, hashlib, json, math, statistics, struct, threading, time
from pathlib import Path
from concurrency_e2e import Runner
from local_qa import LocalServer, fixture_name, new_role, rss_kib, select_role, village
from gameplay_e2e import build_start_stage, build_hit, parse_spawn_npcs, wstr


def summary(xs):
    if not xs:
        return {"n": 0}
    ordered = sorted(xs)
    return {
        "n": len(xs),
        **{
            k: round(ordered[max(0, math.ceil(q * len(xs)) - 1)], 3)
            for k, q in [("p50_ms", 0.5), ("p95_ms", 0.95), ("p99_ms", 0.99)]
        },
    }


def measured(f, times):
    t = time.perf_counter_ns()
    result = f()
    times.append((time.perf_counter_ns() - t) * 1e-6)
    return result


def load_targets(peer, stage, burst, permitted, args, samples):
    peer.send(0xD20F, build_start_stage(stage, first_entry=True))
    peer.until(0x8D99)
    tls = time.perf_counter_ns()
    peer.send(0xFE97, struct.pack("<I", 92))
    _, f = peer.until(0x9F65)
    f += peer.drain()
    peer.send(0x8D5C, b"\x00" * 16)
    _, ff = peer.until(0x15F7)
    ff += peer.drain()
    samples["load"].append((time.perf_counter_ns() - tls) * 1e-6)
    own = next(
        struct.unpack_from("<I", b, 4)[0]
        for o, b in reversed(burst + f + ff)
        if o == 0x1DD9
    )
    actors = [
        n
        for n in parse_spawn_npcs(f + ff)
        if n[0] == "pop" and n[2] in permitted and n[3] > args.hits and n[1] > 0
    ]
    assert actors, "stage must produce a live target"
    return own, actors


def measure_ordinary_hits(peer, actors, own, args, samples):
    # Ordinary low-damage hits only: do not clear the room or award forced progress.
    for h in range(args.hits):
        actor = actors[h % len(actors)]

        def hit():
            peer.send(0xA6B8, build_hit(actor[1], own, 1))
            body, _ = peer.until(0xE776, timeout=8)
            assert struct.unpack_from("<I", body)[0] == actor[1]

        measured(hit, samples["hit"])


def journey(serv, i, args, metric_names, permitted):
    ds = {k: [] for k in metric_names}
    peer = None
    try:
        for j in range(args.rounds):
            peer, _ = measured(lambda: serv.login("qa_benchmark_" + str(i)), ds["login"])
            burst = measured(lambda: select_role(peer, fixture_name(i)), ds["select"])
            assert len(burst) > 25
            ds["frames"].append(len(burst))
            first, stage = village(peer)
            assert first and stage == "Ep01Stage01"
            own, actors = load_targets(peer, stage, burst, permitted, args, ds)
            measure_ordinary_hits(peer, actors, own, args, ds)
            peer.close()
            peer = None
    finally:
        if peer:
            peer.close()
    return ds


def measure_parallel_journeys(serv, args, results, permitted, failures):
    t = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.clients) as pool:
        fs = [pool.submit(journey, serv, i, args, results, permitted) for i in range(args.clients)]
        for f in fs:
            try:
                d = f.result()
                for k, v in d.items():
                    results[k] += v
            except Exception as e:
                failures.append(type(e).__name__)
    seconds = time.perf_counter() - t
    return seconds


def measure_town_actions(serv, pickup_times, equip_times, failures):
    # A separate, serially measured real gameplay path makes ground loot and town gear available.
    # Never bootstrap the economy with direct DB writes. Failure is reported, never discarded.
    role = None
    try:
        role = Runner(serv, 770)
        role.visible_loot = set()

        def pick(*_):
            for serial in sorted(role.visible_loot):

                def action():
                    role.g.send(0x825B, struct.pack("<I", serial))
                    b, _ = role.g.until(0xC8AD)
                    assert struct.unpack_from("<II", b) == (serial, 0)

                measured(action, pickup_times)

        role.after_sector = pick
        assert role.login() == (True, "Ep01Stage01")
        role.dungeon("Ep01Stage01", True)
        for j in range(6):
            measured(lambda: role.equip(1), equip_times)
        if not pickup_times:
            raise AssertionError("no client-visible drop pickups")
    except Exception as e:
        failures.append("equipment/loot:" + type(e).__name__)
    finally:
        if role:
            role.close()


def run(label, jar, args):
    work = Path(args.work_dir) / label
    with LocalServer(jar, args.db, args.resource_root, work) as cold:
        cold_ms = cold.ready_ms
        cold.verify_log()
    results = {k: [] for k in ["login", "select", "hit", "frames", "load"]}
    pickup_times = []
    equip_times = []
    load_times = []
    failures = []
    with LocalServer(jar, args.db, args.resource_root, work, clone=False) as serv:
        hot_ms = serv.ready_ms
        for i in range(args.clients):
            new_role(serv, "qa_benchmark_" + str(i), fixture_name(i))
        # Static data local to this measurement's own SQLite copy, never supplied by a client.
        definitions = type("Definitions", (), {"s": serv})()
        ids = Runner.popids(definitions, "Ep01Stage01", "Sector01")
        permitted = {idx for idx, npc in ids.items() if Runner.hostile(definitions, npc)}

        seconds = measure_parallel_journeys(serv, args, results, permitted, failures)
        measure_town_actions(serv, pickup_times, equip_times, failures)
        rss = rss_kib(serv.proc.pid)
        try:
            serv.verify_log()
            errors = False
        except AssertionError:
            errors = True
    return {
        "jar_sha256": hashlib.file_digest(open(jar, "rb"), "sha256").hexdigest(),
        "cold_process_ready_ms": round(cold_ms, 3),
        "hot_process_ready_ms": round(hot_ms, 3),
        "clients": args.clients,
        "rounds_per_client": args.rounds,
        "hit_requests_per_round": args.hits,
        "select_burst_frames": results["frames"],
        "login": summary(results["login"]),
        "select": summary(results["select"]),
        "hit": summary(results["hit"]),
        "hit_ops_per_s_including_full_journeys": round(len(results["hit"]) / seconds, 3),
        "wall_seconds": round(seconds, 3),
        "pickup": summary(pickup_times),
        "town_equip_and_unequip_cycle": summary(equip_times),
        "load_first_sector": summary(results["load"]),
        "jvm_rss_kib": rss,
        "server_errors": errors,
        "failed_journeys": failures,
    }


def main():
    a = argparse.ArgumentParser(description=__doc__)
    for name in ("before", "after", "db", "resource-root", "work-dir"):
        a.add_argument("--" + name, required=True)
    a.add_argument("--clients", type=int, default=2)
    a.add_argument("--rounds", type=int, default=3)
    a.add_argument("--hits", type=int, default=12)
    args = a.parse_args()
    if not (1 <= args.clients <= 12 and 1 <= args.rounds <= 30 and 1 <= args.hits <= 75):
        a.error("bounded fixture workload required")
    root = Path(args.work_dir)
    root.mkdir(parents=True, exist_ok=True)
    table = {}
    for label, jar in [("before", args.before), ("after", args.after)]:
        table[label] = run(label, jar, args)
        (root / "bench.json").write_text(json.dumps(table, indent=2) + "\n")

    def val(row, key):
        for k in key.split("/"):
            row = row.get(k, {})
        return row if row != {} else "not measured"

    keys = [
        "cold_process_ready_ms",
        "hot_process_ready_ms",
        "login/p50_ms",
        "login/p95_ms",
        "select/p50_ms",
        "select/p95_ms",
        "select/p99_ms",
        "hit/p50_ms",
        "hit/p95_ms",
        "hit/p99_ms",
        "hit_ops_per_s_including_full_journeys",
        "load_first_sector/p50_ms",
        "pickup/p50_ms",
        "pickup/p99_ms",
        "town_equip_and_unequip_cycle/p50_ms",
        "town_equip_and_unequip_cycle/p99_ms",
        "jvm_rss_kib",
        "server_errors",
        "failed_journeys",
    ]
    (root / "bench.md").write_text(
        "# Loopback paired measurement\n\n| metric | before | after |\n|---|---:|---:|\n"
        + "\n".join(
            "| " + k + " | " + str(val(table["before"], k)) + " | " + str(val(table["after"], k)) + " |"
            for k in keys
        )
        + "\n"
    )
    print(json.dumps(table))
    if table["after"]["server_errors"] or table["after"]["failed_journeys"]:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
