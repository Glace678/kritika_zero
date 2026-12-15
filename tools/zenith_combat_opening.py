# 【模块职责】核对 26 号原生入门关唯一引导物的退出条件，只等正常发布，不模拟死亡或奖励。
# 【上游入口与下游输出】由新建空库回环启动器调用；原始职业、关卡、动作和服务端回复组成证据。
# 【线程模型与不变量】单客户端，官方创建、选角和首关，首组条件等待后至多请求一次。
# 【安全修改指南（供人类与轻量 AI 阅读）】不得跳组、攻击引导物、伪造触发、修改等级或跳入未授权训练关。

from contextlib import closing
import os
from pathlib import Path
import struct
import time

from gameplay_e2e import item_hash, parse_spawn_npcs
from track4_promotion_and_perf_e2e import first_sector
from zenith_combat_catalog import Resources, require
from zenith_combat_journey import RegisteredJourney, Signed, candidates, mobs, observe_cast, orderly_close, poll


def definition(server, stage):
    query = """SELECT src_file, StageSelectUIType, MinimumLevelToGetLicense, IsPractice
               FROM StageInfo WHERE Id=?"""
    [(file, select_type, minimum, practice)] = server.query(query, (stage,))
    require(select_type == "NORMAL" and not practice and file.startswith("Stage/"), "not a first stage")
    resources = Resources(Path(os.environ["P14_ROOT"]) / "runtime/Resource/Common/Database")
    stage_data = resources.xml(file).find("Stage/item")
    require(stage_data.find("Id").get("value") == stage, "non-matching stage")
    [sector] = stage_data.findall("Sectors/item")
    [entry] = sector.findall("PopInfos/item")
    npc = entry.find("NpcId").get("value")
    action = entry.find("DefaultActionId").get("value")
    condition = sector.find("AdditionalNpcPopInfos/item/Infos/item/Condition/DestroyedNpcId").get("value")
    require(npc == condition and sector.find("Id").get("value") == "Sector01", "wave prerequisite changed")
    [(race, ignored, script)] = server.query("SELECT RaceId, Ignorable, AiScript FROM Npc WHERE Id=?", (npc,))
    require(race == "Destructibleobject" and ignored == "true" and script == "AI_Object", "not a guide")
    query = "SELECT src_file,row_id,PlayTime,NextActionId FROM ActionInfo WHERE Id=?"
    [(source, row, first, follow)] = server.query(query, (action,))
    require(follow == "SelfDestroy" and source.startswith("Action/Npc/"), "unexpected action chain")
    require(any(path == source for path, _ in resources.listed("Action")), "unverified action source")
    query = "SELECT row_id,PlayTime,NextActionId FROM ActionInfo WHERE src_file=? AND Id=?"
    [(next_row, last, tail)] = server.query(query, (source, follow))
    require(not tail and 0 < float(first) + float(last) <= 30, "unbounded action")
    return dict(stage=stage, source=source, files=resources.files, guide=npc, race=race, ignored=ignored,
                action=action, row=row, action_seconds=float(first), next_action=follow, next_row=next_row,
                next_seconds=float(last), first_wave_condition=condition, minimum_license=minimum)


def snapshot(server, role):
    [(level, code, quest)] = server.query("""SELECT g.level,c.Id,c.DefaultQuest FROM game_character g
        JOIN ClassInfo c ON g.class_id=CAST(c.ClassType AS INTEGER) WHERE g.id=?""", (role.cid,))
    require(code == "SIDECHARACTER2", "wrong class")
    minimum = server.query("SELECT DISTINCT AcceptCondition_Level FROM Quest WHERE Id=?", (quest,))
    state = server.query("SELECT state FROM character_quest WHERE character_id=? AND quest_id=?", (role.cid, quest))
    history = server.query("""SELECT count(*) FROM character_quest_history WHERE character_id=?
                              AND quest_id=?""", (role.cid, quest))
    practice = server.query("""SELECT Id, MinimumLevelToGetLicense FROM StageInfo
                               WHERE StageSelectUIType='TRAIN' AND lower(IsPractice)='true' ORDER BY Id""")
    licenses = server.query("""SELECT DISTINCT s.Id FROM StageInfo s JOIN character_stage_license l
                ON l.stage_id=s.Id WHERE l.character_id=? AND s.StageSelectUIType='TRAIN'
                AND lower(s.IsPractice)='true' ORDER BY s.Id""", (role.cid,))
    return dict(level=level, quest=quest, quest_levels=minimum, state=state, history=history,
                practice=practice, granted_practice=licenses)


def wait_for_front(role, peer, entry, record):
    wall = entry["action_seconds"] + entry["next_seconds"]
    start = time.monotonic_ns()
    arrivals = list(poll(role, time.monotonic() + wall + .25))
    record["observed_ns"] = time.monotonic_ns() - start
    record["pre_wave"] = parse_spawn_npcs(arrivals)
    record["spontaneous_hp"] = [body.hex() for code, body in arrivals if code == 0xE776]
    if not any(code == 0x6D54 for code, _ in arrivals):
        request = struct.pack("<II", 0, 0)
        peer.send(0x59CB, request)
        record["first_request"] = request.hex()
        for code, body in poll(role, time.monotonic() + 6):
            arrivals.append((code, body))
            if code in (0x211C, 0xF8EC):
                require(body[:8] == request and len(body) == (12 if code == 0x211C else 8), "wrong wave receipt")
                record["first_reply"] = dict(opcode=hex(code), payload=body.hex())
                break
        arrivals.extend(poll(role, time.monotonic() + 2.5))
    record["waves"] = parse_spawn_npcs(arrivals)
    record["wave_packets"] = [body.hex() for code, body in arrivals if code == 0x6D54]
    return list(mobs(role, arrivals, entry["stage"]))


def opening(server, catalog, roster, key):
    path, base, gender, _ = roster[key]
    require(key == 26 and path == "create" and key == base, "only direct class 26")
    record = dict(number=key, path=path, phase="initial", casts=[])
    with closing(RegisteredJourney(server, 9200 + key, base, gender, record)) as role:
        record["cid"] = role.cid
        first, stage = role.login()
        require(first, "not an original first entry")
        record["definition"] = entry = definition(server, stage)
        peer = Signed(role.g)
        record["requests"] = peer.trace
        frames, _ = first_sector(peer, stage, first)
        record["serial"] = role.serial
        record["spawns"] = parse_spawn_npcs(frames)
        ids = role.popids(stage, "Sector01")
        require(len(record["spawns"]) == 1 and ids[record["spawns"][0][2]] == entry["guide"],
                "unexpected first actor")
        require(not list(mobs(role, frames, stage)), "unexpected initial target")
        record["before"] = snapshot(server, role)
        targets = wait_for_front(role, peer, entry, record)
        record["targets"] = len(targets)
        if targets:
            choices = candidates(server, role, catalog["classes"][key], catalog)
            require(choices, "no learned skill")
            maximum = role.received_stats[item_hash("maxmp")]
            skill = catalog["skills"][choices[0][0]]
            observe_cast(role, peer, maximum, maximum, choices[0], skill, targets[0], record)
            record["phase"] = "natural_target"
        else:
            require(record.get("first_reply", {}).get("opcode") == "0x211c", "unexplained missing target")
            record["phase"] = "blocked_first_wave"
        record["after"] = snapshot(server, role)
        orderly_close(role.g)
    return record
