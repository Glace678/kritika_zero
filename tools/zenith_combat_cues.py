# 【模块职责】把孤立教学场试验的启动技能映射到唯一原始发射时点；不推断命中、骨骼或脚本。
# 【上游入口与下游输出】来自已核签的静态空库和职业目录，仅为本机 QA 计算等待下界。
# 【线程模型与不变量】试验启动前单次只读构造；并行职业仅读字典，不回写数据库或业务服。
# 【安全修改指南（供人类与轻量 AI 阅读）】遇到多义、未知和条件创建，不臆造发射时点或替换伤害配置。
from collections import defaultdict
from contextlib import closing
from decimal import Decimal
import sqlite3

from zenith_combat_catalog import file_hash, require


SECOND = 1_000_000_000


def nanoseconds(value):
    if not value:
        return None
    exact = Decimal(value) * SECOND
    if not exact.is_finite() or exact <= 0 or exact != exact.to_integral_value():
        return None
    return int(exact)


def originals(db):
    starts = {}
    for number, path, key, speed, play in db.execute("""
            SELECT row_id,src_file,Id,SpeedDependency,PlayTime FROM ActionInfo
            WHERE src_file LIKE 'Action/Player/%'"""):
        starts[number] = dict(file=path, key=key, speed=speed, play=play)
    shots = defaultdict(list)
    by_skill = defaultdict(list)
    for row, path, name, skill, rate in db.execute("""
            SELECT row_id,src_file,Id,SkillIds,AttackPowerRate FROM Projectile
            ORDER BY src_file,CAST(_ordinal AS INTEGER),row_id"""):
        item = dict(row=row, file=path, key=name, skill=skill, rate=rate)
        shots[name].append(item)
        if skill and rate is not None:
            by_skill[skill].append(item)
    actions = defaultdict(list)
    for parent, row, path, name, key, value, start in db.execute("""
            SELECT _parent_row_id,row_id,src_file,Id,Params_key,Params_value,StartTime FROM State
            WHERE _parent_table='ActionInfo' AND _parent_type='Apple::Sdb::ActionInfo'
              AND src_file LIKE 'Action/Player/%'
              AND (Id LIKE '%Projectile%' OR Params_key='ProjectileId')
            ORDER BY row_id"""):
        if parent and parent.isdecimal():
            actions[int(parent)].append(dict(row=row, file=path, state=name, key=key,
                                             projectile=value, time=start))
    return starts, actions, shots, by_skill


def reason(states, start):
    if not states:
        return "no_direct_launch"
    if start["speed"] not in ("NONE", "ATTACK_SPEED"):
        return "other_speed_basis"
    if any(row["key"] != "ProjectileId" or row["state"] != "CreateProjectile"
           or row["file"] != start["file"] or not row["projectile"] for row in states):
        return "conditional_or_indirect"
    if any(nanoseconds(row["time"]) is None for row in states):
        return "unresolved_time"
    if len({(nanoseconds(row["time"]), row["projectile"]) for row in states}) != 1:
        return "multiple_launch_pairs"
    return None


def mark(entry, skill, data):
    starts, actions, shots, by_skill = data
    if entry["candidates"] != 1 or "action" not in entry:
        return dict(status="no_unique_start")
    source = entry["action"]
    row = source["row"]
    start = starts.get(row)
    if start is None:
        return dict(status="outside_player_start")
    require((start["key"], start["file"], start["play"]) ==
            (skill["start"], source["file"], source["seconds"]), "action row changed")
    states = actions.get(row, ())
    details = dict(action=row, file=source["file"], start=skill["start"], speed=start["speed"],
                   states=[state["row"] for state in states])
    defect = reason(states, start)
    if defect:
        return dict(status=defect, **details)
    event = states[0]
    matches = shots.get(event["projectile"], ())
    if len(matches) != 1 or not matches[0]["file"].startswith("Projectile/"):
        return dict(status="projectile_ambiguous", **details)
    release = nanoseconds(event["time"])
    duration = int(min(6, max(.8, skill["hits"] * .3 + .5)) * SECOND)
    if release >= (nanoseconds(start["play"]) or 0) or release + SECOND // 8 >= duration:
        return dict(status="outside_guarded_interval", **details)
    shot = matches[0]
    selected = by_skill.get(skill["skill"], ())
    require([item["rate"] for item in selected] == skill["projectile_rates"], "projectile order")
    if not skill["exact_segments"]:
        resolution = "no_complete_sequence"
    elif selected[0]["row"] != shot["row"]:
        resolution = "different_first_rate_row"
    else:
        resolution = "same_first_rate_row"
    return dict(status="single_direct_marker", **details, delay_ns=release, projectile=shot,
                first_rate_row=selected[0] if skill["exact_segments"] else None, sequence=resolution)


def cue_table(root, catalog):
    dbfile = root / "runs/static-only.db"
    require(dbfile.resolve(strict=True) == dbfile and file_hash(dbfile) == catalog["seed_sha256"],
            "static seed changed")
    with closing(sqlite3.connect(dbfile.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        db.execute("PRAGMA query_only=ON")
        data = originals(db)
    return {str(number): {name: mark(entry, catalog["skills"][name], data)
                          for name, entry in cls["candidates"].items()}
            for number, cls in catalog["classes"].items()}


def after_ack(marked, speed):
    if marked["status"] != "single_direct_marker":
        return None
    if marked["speed"] == "ATTACK_SPEED" and speed != 1.0:
        return None
    return marked["delay_ns"]

def await_marker(scene, sample, target):
    import time
    table = getattr(scene.role.s, "practice_cues", None)
    if table is None:
        return
    marker = table[str(scene.profile["number"])][sample["skill"]]
    delay = after_ack(marker, scene.profile["panel"].get("AttackSpeed"))
    if delay is None:
        return
    endpoint = sample["ack_ns"] + delay
    require(endpoint < scene.end, "marker outside observation")
    sample["delay_from_ack_ns"] = delay
    scene.idle(endpoint)
    require(endpoint <= time.monotonic_ns() < scene.end, "missed cue deadline")
    require(not scene.settled and scene.active.get(target["actor"]) is target, "no live encounter after cue")
