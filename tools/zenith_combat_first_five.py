# 【模块职责】三职业各只选一个实学起手，目标须实际可见；使用较小的首轮说明预算。
# 【上游入口与下游输出】指定同一回归 JAR 和新的工作目录；保留计时数据、未确认结果和运行校验。
# 【线程模型与不变量】仅自建本机合成角色。每角单连接、单在途请求，沿用原三秒和六十秒观察。
# 【安全修改指南（供人类与轻量 AI 阅读）】不给蓝、不补符咒，不据收到响应推断技能脚本、命中或平衡。

import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
from copy import deepcopy
import json
import os
from pathlib import Path
import re
import sys
import time

from zenith_combat_catalog import file_hash, require, static_catalog
from zenith_combat_conditions import constraints, source
from zenith_combat_cues import cue_table
from zenith_combat_loopback import cleanup, clone, headroom, qa, read_log, save
from zenith_combat_verify import load


PICKS = {1: "HandShot", 28: "F_HandShot", 31: "SuppressorCharm"}
NS = 1_000_000_000
DEPENDENCIES = ("catalog", "conditions", "loopback", "journey", "observe", "opening", "cues",
                "clear", "verify", "minute_verify", "contact_verify", "partitions", "first_five")


def provenance(root):
    inputs = {}
    for name in DEPENDENCIES:
        path = root / "server/tools" / ("zenith_combat_" + name + ".py")
        require(path.resolve(strict=True) == path, "foreign QA module")
        inputs[path.name] = file_hash(path)
    for name in ("local_qa.py", "gameplay_e2e.py", "track4_promotion_and_perf_e2e.py"):
        path = root / "server/server-source/tools" / name
        require(path.resolve(strict=True) == path, "foreign baseline harness")
        inputs[name] = file_hash(path)
    return inputs


def fixture(root, catalog, marks):
    policy = constraints(source(root, json.loads(json.dumps(catalog))))
    required = policy["charm_initial"]
    interval = policy["charm_recovery_seconds"] * NS
    require(0 < required <= 5 and 0 < interval < 60 * NS, "source budget outside test assumptions")
    for n, name in PICKS.items():
        group = catalog["classes"][n]
        start = group["candidates"][name]
        require(group["direct"] and start["candidates"] == 1, "needs direct creator and unique start")
        mark = marks[str(n)][name]
        require(mark["status"] == "single_direct_marker" and mark["delay_ns"] > 0, "no clear marker")
    return dict(budget=required, minimum_ns=interval)


def wait_for_sample(now, end, history, policy, earliest, visible, paid):
    if len(history) >= policy["budget"]:
        return end, "bounded_subset_complete"
    if not visible or not paid:
        return end, "balance_or_target"
    if history:
        earliest = max(earliest, history[-1]["ack_ns"] + policy["minimum_ns"])
    if now < earliest:
        return earliest, "cooldown_or_spacing"
    return now, "ready"


def preflight(policy):
    minimum = policy["minimum_ns"]
    available = 100 + minimum
    deadline = available + 1000
    history = [dict(ack_ns=100)]
    cases = {
        "not_visible": (available, 0, False, True, "balance_or_target"),
        "out_of_mana": (available, 0, True, False, "balance_or_target"),
        "early_interval": (available - 1, 0, True, True, "cooldown_or_spacing"),
        "late_cooldown": (available, available + 1, True, True, "cooldown_or_spacing"),
        "exact_interval": (available, 0, True, True, "ready"),
    }
    for now, ready, visible, paid, expected in cases.values():
        require(wait_for_sample(now, deadline, history, policy, ready, visible, paid)[1] == expected,
                "incorrect start policy")
    full = history * policy["budget"]
    require(wait_for_sample(available, deadline, full, policy, 0, True, True)[1] == "bounded_subset_complete",
            "attempt beyond budget")
    return list(cases) + ["initial_charge_limit"]


def guarded_type():
    from zenith_combat_journey import debit
    from zenith_combat_observe import Observation, QUIET

    class OpeningSubset(Observation):
        def choose(self, now):
            policy = self.role.s.practice_policy
            history = self.profile["casts"]
            chosen = PICKS[self.profile["number"]]
            item = self.skills[chosen]
            require(item["source"] == "Skill.initial" and item["level"] == 1, "not an initial skill")
            enough = debit(item, self.maximum) <= self.mana
            allowed = max(self.ready.get(chosen, 0), self.next_input)
            if history:
                allowed = max(allowed, history[-1]["ack_ns"] + policy["minimum_ns"] + QUIET)
            when, reason = wait_for_sample(now, self.end, history, policy, allowed, bool(self.active), enough)
            return (chosen if reason == "ready" else None), when, reason

    return OpeningSubset


def observe(server, catalog, roster, cls, number):
    from zenith_combat_journey import RegisteredJourney, orderly_close
    from zenith_combat_observe import prepare
    path, base, gender, case = roster[number]
    require(path == "create" and base == number, "unregistered identity")
    stats = dict(number=number, base=base, code=catalog["classes"][number]["code"], path=path, casts=[],
                 phase="register", registered_from_ns=time.monotonic_ns())
    role = None
    try:
        role = RegisteredJourney(server, 9200 + number, base, gender, stats)
        peer, frames = prepare(server, role, stats, case)
        require(stats["role_level"] == 1, "not a fresh role")
        observation = cls(role, peer, frames, stats, catalog)
        observation.measure()
        orderly_close(role.g)
    except Exception as error:
        stats["failure"] = type(error).__name__
        if isinstance(error, (AssertionError, ValueError, TimeoutError)):
            stats["reason"] = str(error)[:128]
    finally:
        if role is not None:
            role.close()
        stats["finished_ns"] = time.monotonic_ns()
    return stats


def live(server, catalog, marks, state):
    from zenith_combat_journey import start_catalog
    state["pid"] = server.proc.pid
    roster = start_catalog(server, catalog)
    server.practice_policy = state["policy"]
    server.practice_cues = marks
    subset = guarded_type()
    with (server.work / "synthetic-observer").open("x", encoding="ascii") as marker:
        marker.write("private-empty-roster")
    with ThreadPoolExecutor(max_workers=state["workers"]) as pool:
        jobs = [pool.submit(observe, server, catalog, roster, subset, n) for n in state["keys"]]
        for job in as_completed(jobs):
            role = job.result()
            state["roles"].append(role)
            save(server.work / "combat.json", state)
            print(role["number"], role["phase"], len(role["casts"]), role.get("failure"), flush=True)
    state["roles"].sort(key=lambda actor: actor["number"])
    state["roster_size"] = server.query("SELECT count(*) FROM game_character")[0][0]
    server.verify_log()


def launch(root, work, jar, catalog, marks):
    work.mkdir(mode=0o700)
    launcher = qa(root, work)
    seed = root / "runs/static-only.db"
    private = work / "test-only.db"
    policy = fixture(root, catalog, marks)
    state = dict(jar=file_hash(jar), keys=list(PICKS), roles=[], observe60=True, workers=2, policy=policy,
                 contact_trace=True, dependencies=provenance(root), headroom=headroom(work))
    state["preflight"] = preflight(policy)
    state["actor_source"] = state["dependencies"]["zenith_combat_clear.py"]
    save(work / "catalog.json", catalog)
    save(work / "cues.json", marks)
    state["catalog"] = file_hash(work / "catalog.json")
    state["cue_table"] = file_hash(work / "cues.json")
    state["qa_capped"] = file_hash(work / "qa-capped/local_qa.py")
    os.environ["JAVA_TOOL_OPTIONS"] = (os.environ.get("JAVA_TOOL_OPTIONS", "")
                                       + " -Djfzr.castDiagnostics=true -Djfzr.qa.practiceContacts=true")
    instance = None
    try:
        state["seed"] = clone(seed, private, catalog["seed_sha256"])
        instance = launcher(jar, seed, root / "runtime/Resource", work, clone=False)
        with instance as server:
            live(server, catalog, marks, state)
        state["exit"] = instance.proc.returncode
        state["verified_log"] = True
        journal = work / "practice-contacts.tsv"
        require(journal.is_file() and not journal.is_symlink(), "missing journal")
        state["journal"] = file_hash(journal)
    finally:
        if instance and hasattr(instance, "logs") and (instance.logs / "console.log").is_file():
            state.update(read_log(instance.logs / "console.log"))
        save(work / "combat.json", state)
        if instance is None or not hasattr(instance, "proc") or instance.proc.poll() is not None:
            cleanup(work, private)

def assert_policy(state, policy, marks):
    require(state["keys"] == list(PICKS) and state["roster_size"] == len(PICKS), "wrong roster")
    require(state["policy"] == policy and len(state["roles"]) == len(PICKS), "wrong allowance")
    for row, (number, name) in zip(state["roles"], PICKS.items(), strict=True):
        require(row["number"] == number == row["base"] and row["path"] == "create", "not a direct role")
        require(row["role_level"] == 1 and "fixture" not in row and not row["ambient"], "unknown MP basis")
        require(len(row["casts"]) == policy["budget"], "incomplete or excessive initial sample")
        previous = None
        for shot in row["casts"]:
            require(shot["skill"] == name and shot["level"] == 1 and shot["source"] == "Skill.initial",
                    "different or unlearned ability")
            require("ack_ns" in shot and shot["cost_matches"] and "contact" in shot, "unknown result")
            require(shot["delay_from_ack_ns"] == marks[str(number)][name]["delay_ns"], "missing launch wait")
            require(shot["write_ns"] <= shot["sent_ns"] <= shot["ack_ns"], "request order")
            if previous is not None:
                require(shot["write_ns"] >= previous + policy["minimum_ns"], "insufficient pause")
            previous = shot["ack_ns"]


def controls(state, rules, marks):
    plain = ("roles", 2)
    cast = plain + ("casts", 1)
    previous = state["roles"][2]["casts"][0]["ack_ns"]
    changes = {
        "unverified_budget": (("policy", "budget"), rules["budget"] + 1),
        "extra_cast": (plain + ("casts",), state["roles"][2]["casts"] * 2),
        "wrong_skill": (cast + ("skill",), "FireCharm"),
        "changed_time": (cast + ("delay_from_ack_ns",), 0),
        "premature": (cast + ("write_ns",), previous + rules["minimum_ns"] - 1),
        "level_override": (plain + ("role_level",), 2),
        "unexpected_role": (plain + ("path",), "trial"),
        "other_origin": (cast + ("source",), "not-initial"),
    }
    rejected = []
    for why, (path, value) in changes.items():
        altered = deepcopy(state)
        here = altered
        for item in path[:-1]:
            here = here[item]
        here[path[-1]] = value
        try:
            assert_policy(altered, rules, marks)
        except ValueError:
            rejected.append(why)
        else:
            raise ValueError("incorrect subset accepted: " + why)
    return rejected


def reread(root, work, jar, catalog, marks):
    state = load(work / "combat.json")
    require(state["jar"] == file_hash(jar) and state["dependencies"] == provenance(root), "source mismatch")
    require(state["actor_source"] == state["dependencies"]["zenith_combat_clear.py"], "actor source")
    require(state["qa_capped"] == file_hash(work / "qa-capped/local_qa.py"), "launcher changed")
    require(state["catalog"] == file_hash(work / "catalog.json") and
            load(work / "catalog.json") == json.loads(json.dumps(catalog)), "different catalog")
    require(state["seed"]["source_hash"] == catalog["seed_sha256"], "source not static")
    require(state["cue_table"] == file_hash(work / "cues.json") and load(work / "cues.json") == marks,
            "different cue table")
    require(state["contact_trace"] and state["journal"] == file_hash(work / "practice-contacts.tsv"),
            "wrong contact journal")
    [console] = work.glob("log-*/console.log")
    require(all(state[k] == v for k, v in read_log(console).items()), "different server output")
    before = load(work / "copy-manifest-before-cleanup.json")
    receipt = load(work / "copy-cleanup.json")
    require(before and not list(work.glob("test-only.db*")) and receipt["all_gone"], "private copy retained")
    require(receipt["files"] == [row["name"] for row in before] and
            receipt["reclaimed_bytes"] == sum(row["size"] for row in before), "receipt mismatch")
    return state, receipt


def verify(root, work, jar, catalog, marks):
    from zenith_combat_contact_verify import bind, journal, negative, totals
    from zenith_combat_minute_verify import negative_checks, target_flags, validate, verify_entities
    from zenith_combat_partitions import bind as partition
    from zenith_combat_partitions import controls as binding_checks
    from zenith_combat_partitions import summary
    from zenith_combat_verify import source_rows
    state, receipt = reread(root, work, jar, catalog, marks)
    policy = fixture(root, catalog, marks)
    require(state["preflight"] == preflight(policy), "different policy controls")
    gear = source_rows(root, catalog)
    flags = target_flags(root)
    npcs = verify_entities(root, state)
    measured = validate(state, catalog, gear, flags)
    assert_policy(state, policy, marks)
    observed = journal(work / "practice-contacts.tsv")
    attributed = bind(state, catalog, flags, observed)
    all_samples = []
    for actor in attributed:
        all_samples.extend(actor["samples"])
    amount = totals(all_samples)
    matched = (*observed, [])
    groups = partition(state, catalog, flags, marks, matched)
    parts = summary(groups, measured["totals"])
    require(amount["paired"] == amount["casts"] == policy["budget"] * len(PICKS), "incomplete attribution")
    require(amount["hp_loss"] == measured["totals"]["actual_hp_loss"], "HP totals")
    require(parts["attributed_timing"] == {"at_or_after_marker": amount["paired"]}, "missing source marker")
    tests = dict(minute=negative_checks(state, catalog, gear, flags),
                 object=negative(state, catalog, flags, observed), budget=controls(state, policy, marks),
                 timing=binding_checks(state, catalog, flags, marks, matched))
    return dict(scope="Direct synthetic creators, five spaced targeted inputs each; not a continuous rotation.",
                note="No refill assumed. Script activation, branch and collision are unverified.",
                jar=state["jar"], pid=state["pid"], evidence=file_hash(work / "combat.json"),
                journal=state["journal"], policy=policy, roles=groups, pair=amount, minute=measured,
                alerts=state["alerts"], result=parts, spawns=npcs, rejected=tests, cleanup=receipt,
                preflight=state["preflight"])


def main():
    parser = argparse.ArgumentParser(description="Isolated same-build three-role opening test.")
    parser.add_argument("tag")
    parser.add_argument("--verify-only", action="store_true")
    args = parser.parse_args()
    require(__debug__ and re.fullmatch(r"combat-minute\d{2}", args.tag), "invalid observation")
    root = Path(os.environ["P14_ROOT"]).resolve(strict=True)
    require(root / "server/tools" == Path(__file__).resolve().parent, "invalid source directory")
    base = root / "runs/social"
    work = base / args.tag
    jar = base / "combat-build-13/social.jar"
    reference = root / "checks/gate09/build/server.jar"
    require(jar.resolve(strict=True) == jar and reference.resolve(strict=True) == reference, "foreign build")
    require(file_hash(jar) == file_hash(reference), "not gate09")
    os.umask(0o077)
    catalog = static_catalog(root)
    marks = cue_table(root, catalog)
    if not args.verify_only:
        require(not work.exists() and not work.is_symlink(), "use a fresh observation directory")
        launch(root, work, jar, catalog, marks)
    else:
        sys.path.insert(0, str(root / "server/server-source/tools"))
    require(work.resolve(strict=True) == work, "foreign run")
    report = verify(root, work, jar, catalog, marks)
    if args.verify_only:
        expected = load(work / "bounded-review.json")
        require(json.loads(json.dumps(report)) == expected, "different result")
    else:
        save(work / "bounded-review.json", report)
    print(json.dumps(report["pair"], allow_nan=False))


if __name__ == "__main__":
    main()
