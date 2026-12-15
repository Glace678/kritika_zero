# 【模块职责】核对角色分工、通用技能、动作、召唤对象与静态效果引用；不代替玩法授权。
# 【上游入口与下游输出】只读原始 XML 和隔离白名单数据库，输出可重复验证的声明图与缺失边。
# 【线程模型与不变量】单进程、无脚本执行。猜测的触发、连段与默认状态不得转为已执行。
# 【安全修改指南（供人类与轻量 AI 阅读）】不发送游戏请求，不领物资，不读取角色存档，不碰运行服务器。

from collections import defaultdict
from contextlib import closing
from copy import deepcopy
import json
import os
from pathlib import Path
import sqlite3

from zenith_combat_catalog import Resources, file_hash, require, static_catalog


ROLE = "Rg08_Ed_RolePlay"
COMMON = "Action/CharacterCommon.xml"
NPC_FILE = "NpcList/21_Object/Rg08Object.xml"
FLOORS = "BuffFloorInfo.xml"
BUFFS = "Buff/MonsterPattern.xml"


def field(item, name):
    [node] = item.findall(name)
    return node.get("value", "")


def listed(resources, group):
    return [path for path, _ in resources.listed(group)]


def definitions(db, resources):
    path = "RoleCombatInfo.xml"
    sdb = {}
    for index, name, key, value in db.execute(
            "SELECT row_id,Id,Role_key,Role_value FROM RoleCombatInfo WHERE src_file=?", (path,)):
        require(name not in sdb, "ambiguous role group")
        sdb[name] = (index, key, value)
    profiles = {}
    for item in resources.xml(path).find("RoleCombatInfo"):
        name = field(item, "Id")
        pairs = [(field(row, "key"), field(row, "value")) for row in item.find("Role")]
        row, key, value = sdb.pop(name)
        require(name not in profiles and pairs[0] == (key, value), "profile projection disagrees")
        require(len(pairs) == len(dict(pairs)), "duplicate role key")
        profiles[name] = dict(row=row, roles=dict(pairs), sdb_first_only=True)
    require(not sdb and ROLE in profiles, "incomplete profiles")
    return profiles


def actions(db, source):
    rows = db.execute("""SELECT row_id,Id,PlayTime,NextActionId,SpeedDependency
                         FROM ActionInfo WHERE src_file=? ORDER BY row_id""", (source,))
    values = {}
    by_id = defaultdict(list)
    for row, name, duration, following, speed in rows:
        values[str(row)] = dict(row=row, key=name, play=duration, next=following, speed=speed, states=[])
        by_id[name].append(values[str(row)])
    query = """SELECT row_id,_parent_row_id,Id,Params_key,Params_value,StartTime,EndTime FROM State
               WHERE src_file=? AND _parent_table='ActionInfo' AND _parent_type='Apple::Sdb::ActionInfo'
               ORDER BY row_id"""
    for row, parent, name, key, value, begin, end in db.execute(query, (source,)):
        require(parent in values, "orphan action state")
        values[parent]["states"].append(dict(row=row, kind=name, key=key, value=value, start=begin, end=end))
    unique = {k: v[0] for k, v in by_id.items() if len(v) == 1}
    ambiguous = {k: [x["row"] for x in v] for k, v in by_id.items() if len(v) != 1}
    return unique, ambiguous


def nominal(ability, rows):
    result = []
    current = ability["start"]
    while current:
        require(current not in result and current in rows, "unknown or cyclic nominal chain")
        result.append(current)
        current = rows[current]["next"]
    require(result == ability["actions"], "declared skill chain disagrees")
    return result


def resolve_roles(profile, catalog, common):
    output = {}
    for role, name in profile["roles"].items():
        skill = catalog["skills"][name]
        require(skill["file"] == "Skill/Common.xml" and skill["owner"] == "UNKNOWN", "unexpected skill owner")
        branches = {k: v for k, v in common.items() if k.startswith(name + "_")}
        chain = nominal(skill, branches)
        eligible = [n for n, group in catalog["classes"].items() if name in group["candidates"]]
        codes = {catalog["classes"][n]["code"] for n in eligible}
        require(codes == set(skill["usable"]) and len(codes) == len(eligible), "class eligibility disagrees")
        output[role] = dict(skill=name, start=skill["start"], players=eligible, cooldown=skill["cooldown"],
                            initial_mana_fraction=skill["mana"], nominal=chain, declared=branches,
                            additional=sorted(set(branches).difference(chain)))
    return output


def objects(db, resources, names):
    require(listed(resources, "Npc").count(NPC_FILE) == 1, "missing object list")
    xml = {}
    for item in resources.xml(NPC_FILE).find("Npc"):
        key = field(item, "Id")
        if key in names:
            require(key not in xml, "duplicate object in XML")
            xml[key] = (field(item, "ActionListId"), field(item, "DefaultActionId"), field(item, "AiScript"))
    result = {}
    query = "SELECT row_id,src_file,ActionListId,DefaultActionId,AiScript FROM Npc WHERE Id=?"
    for key in sorted(names):
        [(row, path, origin, start, ai)] = db.execute(query, (key,)).fetchall()
        require(path == NPC_FILE and xml[key] == (origin, start, ai), "object source disagrees")
        result[key] = dict(row=row, action_list=origin, default=start, ai=ai)
    return result


def projectiles(db, files, names):
    result = {}
    query = """SELECT row_id,src_file,AttackPowerRate,SkillIds,DefaultStatus_key,DefaultStatus_value
               FROM Projectile WHERE Id=?"""
    for name in sorted(names):
        [(row, origin, rate, skill, key, value)] = db.execute(query, (name,)).fetchall()
        require(files.count(origin) == 1, "ambiguous projectile source")
        result[name] = dict(row=row, file=origin, rate=rate, skills=skill,
                            first_visible_status=dict(key=key, value=value))
    return result

def related(rows, kind, param):
    results = []
    for name, record in rows.items():
        for state in record["states"]:
            if state["kind"] == kind:
                require(state["key"] == param and state["value"], "unresolved state payload")
                results.append(dict(action=name, state=state["row"], value=state["value"]))
    return results


def links(rows, kind, param):
    return {item["value"] for item in related(rows, kind, param)}


def buff_nodes(db, resources, floors, controls):
    patterns = {}
    for node in resources.xml(BUFFS).find("Buffs"):
        name = field(node, "Id")
        require(name not in patterns, "ambiguous buff XML")
        patterns[name] = node
    floor_list = resources.xml(FLOORS).find("BuffFloorInfos")
    xml_floors = {field(x, "Id"): x for x in floor_list}
    require(len(xml_floors) == len(floor_list), "ambiguous floor identity")
    selected = {}
    ids = set(controls)
    for key in sorted(floors):
        [(row, source)] = db.execute("SELECT row_id,src_file FROM BuffFloorInfo WHERE Id=?", (key,)).fetchall()
        require(source == FLOORS and key in xml_floors, "wrong floor source")
        [target] = xml_floors[key].findall("TargetEffects/item")
        event = {}
        for action in ("AddOnEnter", "RemoveOnEscape"):
            [effect] = target.findall(action + "/item")
            event[action] = (field(effect, "Id"), field(effect, "Level"))
            ids.add(event[action][0])
        selected[key] = dict(row=row, team=field(target, "TargetTeamType"),
                             target=field(target, "TargetObjectType"), mapping=event)
    buffs = {}
    for name in sorted(ids):
        [(index, source, code, state)] = db.execute(
            "SELECT row_id,src_file,BuffType,StateId FROM Buff WHERE Id=?", (name,)).fetchall()
        node = patterns[name]
        require(source == BUFFS and (code, state) == (field(node, "BuffType"), field(node, "StateId")),
                "wrong buff source")
        [level] = node.findall("Levels/item")
        buffs[name] = dict(row=index, category=code, state=state, level=field(level, "Level"),
                           duration=field(level, "Duration"))
    return dict(floors=selected, buffs=buffs)


def build(db, resources, catalog):
    profiles = definitions(db, resources)
    action_files = listed(resources, "Action")
    require(action_files.count(COMMON) == 1, "wrong common declaration")
    common, duplicates = actions(db, COMMON)
    require(not duplicates, "duplicate common action")
    skills = resolve_roles(profiles[ROLE], catalog, common)
    shared = {}
    for route in skills.values():
        shared.update(route["declared"])
    desired = links(shared, "SummonMonster", "Id")
    npc = objects(db, resources, desired)
    [owner] = {row["action_list"] for row in npc.values()}
    [path] = [p for p in action_files if p.endswith("/" + owner + ".xml")]
    object_actions, ambiguous = actions(db, path)
    [start] = {row["default"] for row in npc.values()}
    side = {}
    for key in ("CreateProjectile", "DoBuffFloor_DarkAura", "MoveToTargetPlayerHasBuff", "SummonMonster"):
        side[key] = related(object_actions, key, dict(CreateProjectile="ProjectileId",
                            SummonMonster="Id").get(key, "BuffId"))
    active = related(shared, "CreateProjectileByTeam", "ProjectileId")
    requested = {entry["value"] for entry in active + side["CreateProjectile"]}
    shots = projectiles(db, listed(resources, "Projectile"), requested)
    floors = {item["value"] for item in side["DoBuffFloor_DarkAura"]}
    controls = {item["value"] for item in side["MoveToTargetPlayerHasBuff"]}
    effects = buff_nodes(db, resources, floors, controls)
    return dict(profiles=profiles, common=COMMON, roles=skills, objects=npc, object_file=path,
                default_action=object_actions[start], ambiguous=ambiguous, conditional_only=side,
                direct_projectile=active, projectiles=shots, effects=effects, assets=resources.files)


def invariants(graph):
    table = graph["roles"]
    keyed = graph["profiles"][ROLE]["roles"]
    require(len(table) == len(set(keyed.values())) == 5 and set(table) == set(keyed), "wrong roles")
    base = tuple(next(iter(table.values()))["players"])
    require(len(base) == len(set(base)) == 26, "different class count")
    declared = {}
    for role, entry in table.items():
        require(entry["skill"] == keyed[role] and tuple(entry["players"]) == base, "skill-class mismatch")
        require(nominal(dict(start=entry["start"], actions=entry["nominal"]), entry["declared"]),
                "empty role chain")
        for name, record in entry["declared"].items():
            require(name == record["key"] and name not in declared, "ambiguous action name")
            require(name.startswith(entry["skill"] + "_"), "unrelated skill action")
            shields = [x["value"] for x in record["states"] if x["kind"] == "SetShieldState"]
            require(shields == ["HYPERARMOR"], "unknown shield state")
            declared[name] = record
    npcs = graph["objects"]
    calls = related(declared, "SummonMonster", "Id")
    require({entry["value"] for entry in calls} == set(npcs), "missing summon identity")
    initial = graph["default_action"]
    for npc in npcs.values():
        require(npc["ai"] == "AI_Object" and npc["default"] == initial["key"] == initial["next"],
                "different object initial state")
        require(graph["object_file"].endswith("/" + npc["action_list"] + ".xml"), "different NPC list")
    require({s["kind"] for s in initial["states"]} == {"SetAlpha", "SetStance"},
            "unexpected transition at object start")
    names = {a["value"] for a in graph["direct_projectile"] + graph["conditional_only"]["CreateProjectile"]}
    require(names == set(graph["projectiles"]), "mismatched projectile")
    for zone in graph["effects"]["floors"].values():
        changes = zone["mapping"]
        require(changes["AddOnEnter"] == changes["RemoveOnEscape"], "unmatched floor lifecycle")
        key, level = changes["AddOnEnter"]
        require(key in graph["effects"]["buffs"] and graph["effects"]["buffs"][key]["level"] == level,
                "missing floor effect")
    return dict(players=len(base), skills=len(table), class_links=len(base) * len(table),
                declared_actions=len(declared), ordinary_path_rows=sum(len(r["nominal"]) for r in table.values()),
                player_states=sum(len(x["states"]) for x in declared.values()), summon_specs=len(calls),
                npc_identities=len(npcs), direct_projectiles=len(graph["direct_projectile"]),
                conditional_projectiles=len(graph["conditional_only"]["CreateProjectile"]))

def challenges(graph):
    role = next(iter(graph["roles"]))
    active = ("roles", role)
    start = graph["roles"][role]["start"]
    current = next(iter(graph["objects"]))
    floor = next(iter(graph["effects"]["floors"]))
    cases = {
        "profile_without_roles": (("profiles", ROLE, "roles"), {}),
        "wrong_skill": (active + ("skill",), "unlisted"),
        "extra_class": (active + ("players",), list(range(1, 33))),
        "bad_start": (active + ("start",), ""),
        "cycle": (active + ("declared", start, "next"), start),
        "missing_state": (active + ("declared", start, "states"), []),
        "missing_npc": (("objects",), {}),
        "wrong_owner": (("objects", current, "action_list"), "unrelated"),
        "unknown_ai": (("objects", current, "ai"), ""),
        "nondefault_entrance": (("default_action", "next"), "NearAttack_Shot"),
        "inject_event": (("default_action", "states"), [{"kind": "CreateProjectile"}]),
        "absent_projectile": (("projectiles",), {}),
        "wrong_escape": (("effects", "floors", floor, "mapping", "RemoveOnEscape"), ("unknown", "1")),
        "missing_buff": (("effects", "buffs"), {}),
    }
    rejected = []
    for name, (path, replacement) in cases.items():
        damaged = deepcopy(graph)
        target = damaged
        for key in path[:-1]:
            target = target[key]
        target[path[-1]] = replacement
        try:
            invariants(damaged)
        except ValueError:
            rejected.append(name)
        else:
            raise ValueError("invalid graph accepted: " + name)
    return rejected


def audit(root, catalog):
    path = root / "runs/static-only.db"
    require(path.resolve(strict=True) == path and file_hash(path) == catalog["seed_sha256"], "stock mismatch")
    resources = Resources(root / "runtime/Resource/Common/Database")
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        db.execute("PRAGMA query_only=ON")
        graph = build(db, resources, catalog)
    summary = invariants(graph)
    claims = [
        "The activity map is explicit only in Rg08_Ed_RolePlay. Generic test profiles are not assignments.",
        "Unknown-owner role skills are catalog declarations, not authority to use them in tutorial rooms.",
        "The default object action loops at Stand. Named object effects are not shown reachable from that start.",
        "Repeated summon or branch declarations are not independent guaranteed events or probabilities.",
        "No claim of live assignment, spawn, guard, client animation, combat damage or per-class DPS.",
    ]
    return dict(scope=claims, seed=catalog["seed_sha256"], generator=file_hash(Path(__file__)), counts=summary,
                evidence=graph, rejected=challenges(graph))


def main():
    root = Path(os.environ["P14_ROOT"]).resolve(strict=True)
    require(root / "server/tools" == Path(__file__).resolve().parent, "foreign process path")
    print(json.dumps(audit(root, static_catalog(root)), ensure_ascii=False, indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
