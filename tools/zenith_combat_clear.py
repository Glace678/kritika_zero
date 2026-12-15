# 【模块职责】用原生一级直建角色观察教学通关、回村、许可证刷新和下一张有真实敌人的普通图。
# 【上游入口与下游输出】仅接受本地隔离构建号和新的证据目录号，复用合成空库、正常注册与回收清单。
# 【线程模型与不变量】每个角色仅一条会话链，按有线出生、本人面板和后继关卡许可逐步推进。
# 【安全修改指南（供人类与轻量 AI 阅读）】不派发等级、物品、许可、奖励或进度；不访问测试房、无授权房或空靶。

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from hashlib import sha256
import os
from pathlib import Path
import re
import struct
import time

from zenith_combat_catalog import file_hash, require, sdbm, static_catalog
from zenith_combat_loopback import cleanup, clone, headroom, qa, read_log, save


PRACTICE = "RgEvent_Training02"
TARGET = {1: "Ep01Stage02", 22: "Ep02Stage01"}


def player_scalars(data, role, code):
    from gameplay_e2e import op_hash16, read_wstr, wstr
    _, position = read_wstr(data, 8)
    owner, position = read_wstr(data, position)
    if owner != role.name:
        return None
    field = wstr(code)
    require(data.count(field, position) == 1, "ambiguous class")
    offset = data.index(field, position) - 44
    require(offset >= position, "incomplete scalar block")
    values = data[offset:offset + 44]
    level, group = struct.unpack_from("<IH", values)
    require(group == op_hash16("CollisionGroup") and max(values[10], values[27]) <= 1,
            "unexpected actor scalar layout")
    hp = struct.unpack_from("<Q", values, 11)[0]
    mana, cap = struct.unpack_from("<ii", values, 28)
    require(0 <= mana <= cap, "actor MP outside its cap")
    serial = struct.unpack_from("<I", data, 4)[0]
    require(serial == role.serial and serial > 0 and level > 0 and hp > 0, "missing actor identity")
    return dict(serial=serial, scalar=values.hex(), level=level, hp=hp, mp=mana,
                owner_matches=True, cap=cap, sha256=sha256(data).hexdigest(), at_ns=time.monotonic_ns())


def licenses(data):
    from gameplay_e2e import op_hash16, read_wstr
    key, group, count = struct.unpack_from("<HHI", data)
    require((key, group) == (op_hash16("Licenses"), 52878) and count <= len(data) // 20,
            "license header differs")
    observed = []
    offset = 8
    for index in range(count):
        start = offset
        name, offset = read_wstr(data, offset)
        item, kind = struct.unpack_from("<HH", data, offset)
        require(item == op_hash16("item_second_" + str(index)) and kind == 63039, "license type differs")
        difficulty, offset = read_wstr(data, offset + 4)
        oid, mode = struct.unpack_from("<QI", data, offset)
        offset += 12
        if name == PRACTICE or name in TARGET.values():
            observed.append(dict(stage=name, difficulty=difficulty, oid=oid, mode=mode,
                                 index=index, raw=data[start:offset].hex()))
    require(offset == len(data), "unconsumed license bytes")
    return dict(at_ns=time.monotonic_ns(), count=count, sha256=sha256(data).hexdigest(), filtered=observed)


def monitor(role, record, code):
    def read(opcode, data):
        if opcode == 0x1DD9:
            actor = player_scalars(data, role, code)
            if actor:
                record["actors"].append(actor)
        if opcode == 21494:
            record["licenses"].append(licenses(data))
        if opcode == 0x8D99:
            from gameplay_e2e import read_wstr
            _, offset = read_wstr(data, 4)
            stage = struct.unpack_from("<I", data)[0]
            difficulty = struct.unpack_from("<I", data, offset)[0]
            record["starts"].append(dict(stage_hash=stage, difficulty=difficulty, at_ns=time.monotonic_ns(),
                                         sha256=sha256(data).hexdigest()))
        if opcode == 0xBA2A:
            record["settlement"].append(dict(at_ns=time.monotonic_ns(), sha256=sha256(data).hexdigest()))
    return read


def progress(role):
    [(level, cls)] = role.s.query("SELECT level,class_id FROM game_character WHERE id=?", (role.cid,))
    observed = role.s.query("""SELECT stage_id,difficulty,oid,license_type,source
                             FROM character_stage_license WHERE character_id=? AND stage_id IN (?,?,?)
                             ORDER BY stage_id,difficulty""", (role.cid, PRACTICE, TARGET[1], TARGET[22]))
    cleared = role.s.query("""SELECT stage_id,difficulty,next_difficulty FROM character_stage_clear
                            WHERE character_id=? ORDER BY rowid""", (role.cid,))
    return dict(level=level, number=cls, licenses=observed, cleared=cleared, at_ns=time.monotonic_ns())


def finalize_town(role, evidence):
    from gameplay_e2e import read_wstr
    from zenith_combat_journey import Signed
    peer = Signed(role.g)
    evidence["return_requests"] = peer.trace
    peer.send(0x943F, b"")
    data, _ = peer.until(0x2B67)
    town, _ = read_wstr(data)
    require(role.s.query("SELECT 1 FROM StageInfo WHERE StageType='VILLAGE' AND Id=?", (town,)) == [(1,)],
            "unexpected village")
    evidence["return_ack"] = dict(town=town, at_ns=time.monotonic_ns(), sha256=sha256(data).hexdigest())
    peer.send(0xFE97, struct.pack("<I", 92))
    peer.until(0xDD48)
    peer.drain()
    peer.send(0x8D5C, bytes(16))
    peer.drain()
    return progress(role)


def licensed(role, evidence, stage):
    rules = role.s.query("""SELECT s.MinimumLevelToGetLicense,s.EnterLevelRange,s.StageSelectUIType
                 FROM StageInfo s JOIN stage_difficulty_rule r ON s.Id=r.stage_id
                 WHERE s.StageType='STAGE' AND s.Id=? AND r.difficulty='NORMAL'""", (stage,))
    require(len(rules) == 1 and rules[0][1] is None and rules[0][2] == "NORMAL", "unsupported next map")
    entries = [row for row in evidence["town"]["licenses"] if row[:2] == (stage, "NORMAL")]
    if not entries:
        return False
    [(_, _, oid, mode, source)] = entries
    require(source.startswith(("LEVEL:", "DEFAULT:")), "unexpected entitlement")
    if source.startswith("LEVEL:"):
        require(int(rules[0][0]) == int(source[6:]) <= evidence["town"]["level"], "level mismatch")
    if not evidence["licenses"]:
        return False
    return any((x["stage"], x["difficulty"], x["oid"], x["mode"]) == (stage, "NORMAL", oid, mode)
               for x in evidence["licenses"][-1]["filtered"])


def measure(role, peer, frames, profile, catalog, evidence):
    from zenith_combat_observe import Observation
    require(evidence["actors"] and evidence["starts"], "no stage entry or player frame")
    start, actor = evidence["starts"][-1], evidence["actors"][-1]
    require(start["stage_hash"] == sdbm(profile["stage"]) and start["difficulty"] == 1
            and start["at_ns"] < actor["at_ns"] and actor["serial"] == role.serial, "different scene")
    profile.update(actor=actor, serial=role.serial, stage_ns=time.monotonic_ns())
    observation = Observation(role, peer, frames, profile, catalog)
    require(actor["cap"] == observation.maximum and actor["level"] == profile["role_level"],
            "first actor cap/level differs from displayed state")
    if profile is evidence["tutorial"]:
        require(actor["mp"] == actor["cap"], "unexpected initial balance for direct creation")
    else:
        last = evidence["tutorial"]["casts"][-1]
        require(actor["mp"] == min(actor["cap"], last["after"]), "stage transition changed current MP")
    observation.mana = actor["mp"]
    observation.basis = "actor_0x1dd9"
    observation.measure()
    require(profile["phase"] == "observed" and profile["all_mp_match"] and not profile["unconfirmed"],
            "inconsistent MP or damage response")
    return observation


def journey(server, catalog, roster, key, evidence, reselect):
    from track4_promotion_and_perf_e2e import first_sector
    from zenith_combat_journey import RegisteredJourney, Signed, orderly_close
    from zenith_combat_observe import prepare

    class ObservedJourney(RegisteredJourney):
        def observe(self, frames):
            super().observe(frames)
            for op, body in frames:
                self.capture(op, body)

    path, base, gender, case = roster[key]
    require(path == "create" and key == base and case is None, "not a direct creation")
    code = catalog["classes"][key]["code"]
    profile = dict(number=key, base=key, code=code, path=path, phase="create", casts=[],
                   registered_from_ns=time.monotonic_ns())
    evidence.update(number=key, code=code, tutorial=profile, actors=[], starts=[], licenses=[], settlement=[])
    with closing(ObservedJourney(server, 9200 + key, key, gender, profile)) as role:
        role.capture = monitor(role, evidence, code)
        if reselect:
            from zenith_combat_switch import sibling, compare
            identity = sibling(role, roster, evidence)
        try:
            peer, frames = prepare(server, role, profile, case)
            require(profile["role_level"] == 1, "not a native level one")
            evidence["before"] = progress(role)
            first = measure(role, peer, frames, profile, catalog, evidence)
            profile["finished_ns"] = time.monotonic_ns()
            evidence["after"] = progress(role)
            require(first.settled and evidence["settlement"] and [profile["stage"], "NORMAL"] in [
                list(row[:2]) for row in evidence["after"]["cleared"]], "clear not recorded")
            evidence["town"] = finalize_town(role, evidence)
            if reselect:
                compare(role, evidence, catalog, identity)
                return
            stage = TARGET[key]
            if not licensed(role, evidence, stage):
                evidence["stop"] = "no_bound_license"
                return
            peer = Signed(role.g)
            next_map = evidence["next"] = dict(number=key, code=code, stage=stage, phase="entry",
                                                  requests=peer.trace, casts=[], panel_raw=[],
                                                  role_level=evidence["town"]["level"])
            role.record = next_map
            role.received_stats.clear()
            frames, _ = first_sector(peer, stage, False)
            measure(role, peer, frames, next_map, catalog, evidence)
            next_map["finished_ns"] = time.monotonic_ns()
            evidence["final"] = progress(role)
        finally:
            if role.g:
                orderly_close(role.g)


def run_role(server, catalog, roster, key, reselect):
    import traceback
    evidence = {}
    try:
        journey(server, catalog, roster, key, evidence, reselect)
    except Exception as exc:
        evidence["failure"] = type(exc).__name__
        if isinstance(exc, ValueError):
            evidence["detail"] = str(exc)[:128]
        evidence["line"] = [(Path(frame.filename).name, frame.lineno)
                            for frame in traceback.extract_tb(exc.__traceback__)]
    return evidence


def run(root, work, jar, reselect):
    launch = qa(root, work)
    from zenith_combat_journey import start_catalog
    seed = root / "runs/static-only.db"
    private = work / "test-only.db"
    modules = {name: file_hash(Path(__file__).with_name("zenith_combat_" + name + ".py"))
               for name in ("clear", "observe", "catalog", "journey", "loopback")}
    if reselect:
        modules["switch"] = file_hash(Path(__file__).with_name("zenith_combat_switch.py"))
    evidence = dict(headroom=headroom(work), jar=file_hash(jar), modules=modules, roles=[], reselect=reselect)
    instance = None
    try:
        catalog = static_catalog(root)
        save(work / "catalog.json", catalog)
        evidence["catalog"] = file_hash(work / "catalog.json")
        evidence["seed"] = clone(seed, private, catalog["seed_sha256"])
        instance = launch(jar, seed, root / "runtime/Resource", work, clone=False)
        with instance as server:
            evidence["pid"] = server.proc.pid
            roster = start_catalog(server, catalog)
            with ThreadPoolExecutor(max_workers=2) as pool:
                keys = (1,) if reselect else TARGET
                jobs = [pool.submit(run_role, server, catalog, roster, key, reselect) for key in keys]
                for future in jobs:
                    evidence["roles"].append(future.result())
                    save(work / "clear.json", evidence)
            server.verify_log()
        evidence["exit"] = instance.proc.returncode
    finally:
        if instance and hasattr(instance, "logs") and (instance.logs / "console.log").is_file():
            evidence.update(read_log(instance.logs / "console.log"))
        save(work / "clear.json", evidence)
        if instance is None or not hasattr(instance, "proc") or instance.proc.poll() is not None:
            cleanup(work, private)
    require(evidence["exit"] == 0 and not evidence["rejections"], "server refusal or nonzero exit")
    require(not any(count for key, count in evidence["alerts"].items() if key != " WARN "), "server error")
    require(all(not row.get("failure") and "final" in row for row in evidence["roles"]), "progress incomplete")
    if reselect:
        require(evidence["roles"][0]["final"]["both_match"], "reselection MP discrepancy")


def main():
    parser = argparse.ArgumentParser(description="Direct creation, no level edits or reward claims.")
    parser.add_argument("build")
    parser.add_argument("tag")
    parser.add_argument("--reselect", action="store_true", help="same synthetic account, two native roles")
    args = parser.parse_args()
    require(__debug__ and re.fullmatch(r"combat-build-\d{2}", args.build)
            and re.fullmatch(r"combat-clear\d{2}", args.tag), "invalid run")
    root = Path(os.environ["P14_ROOT"]).resolve(strict=True)
    base = root / "runs/social"
    require(root / "server/tools" == Path(__file__).resolve().parent and base.resolve(strict=True) == base,
            "requires the isolated workspace")
    jar = base / args.build / "social.jar"
    manifest = jar.with_name("jar.sha256")
    require(jar.resolve(strict=True) == jar and manifest.resolve(strict=True) == manifest, "foreign jar")
    require(manifest.read_text(encoding="utf-8").strip() == file_hash(jar) + "  social.jar", "build digest")
    work = base / args.tag
    os.umask(0o077)
    work.mkdir(mode=0o700)
    os.environ["JAVA_TOOL_OPTIONS"] = os.environ.get("JAVA_TOOL_OPTIONS", "") + " -Djfzr.castDiagnostics=true"
    run(root, work, jar, args.reselect)


if __name__ == "__main__":
    main()
