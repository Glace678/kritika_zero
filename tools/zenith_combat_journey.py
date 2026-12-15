# 【模块职责】正常回环注册、角色选择、试炼转职、技能使用和可辨认的 MP / HP 回执。
# 【上游入口与下游输出】仅从刚创建的空白 LocalServer 合成副本调用，使用已有官方 QA 辅助函数。
# 【线程模型与不变量】每个角色仅一名调用方，同一会话最多一个待回执技能，错属回复不计。
# 【安全修改指南（供人类与轻量 AI 阅读）】不能连外部服务器、改原协议、冒充 Boss 或把 MP 当命中。
from contextlib import closing
from hashlib import sha256
import math
import os
from pathlib import Path
import select
import socket
import sqlite3
import struct
import time

from gameplay_e2e import build_create_player, build_hit, item_hash, op_hash16, parse_spawn_npcs, read_wstr, wstr
from local_qa import fixture_name, select_role, village
from p4_feature_completion_e2e import signed
from track1_combat_e2e import Journey
from track4_promotion_and_perf_e2e import first_sector, complete_trial_quest, branches
from zenith_combat_catalog import require


def start_catalog(server, catalog):
    root = Path(os.environ["P14_ROOT"]).resolve(strict=True)
    base = root / "runs/social"
    require(base.resolve(strict=True) == base and server.work.parent == base, "foreign workspace")
    require(server.work.name.startswith("combat-") and server.work.resolve(strict=True) == server.work,
            "unrecognized run")
    require(server.seed == root / "runs/static-only.db" and server.db == server.work / "test-only.db"
            and server.db.resolve(strict=True) == server.db and server.db.stat().st_nlink == 1,
            "requires a private new clone")
    require(server.query("SELECT count(*) FROM game_character") == [(0,)], "nonempty test roster")
    require(server.query("SELECT count(*) FROM account") == [(0,)], "nonempty test accounts")
    cases = {row[5]: row for row in branches(server)}
    gender = dict(server.query("SELECT class_type, CAST(gender AS INTEGER)-1 FROM class_template"))
    by_code = {value["code"]: key for key, value in catalog["classes"].items()}
    roster = {}
    for key, cls in catalog["classes"].items():
        base_key = by_code[cls["root"]]
        if cls["direct"]:
            roster[key] = ("create", key, gender[base_key], None)
        elif key in cases:
            case = cases[key]
            require(case[2] == base_key and case[4] == cls["code"], "bad ChangeClass target")
            roster[key] = ("trial", case[2], case[3], case)
        else:
            require(key == 15 and base_key == 13 and cls["code"] == "F_SCYTHE_02",
                    "missing ChangeClass rule")
            roster[key] = ("synthetic_identity", base_key, gender[base_key], None)
    return roster


def fixture(server, role, base, key, path):
    # Disconnected and just created by this role; do not grant abilities or insert trial evidence.
    require(role.g is None and server.db.name == "test-only.db" and not server.db.is_symlink()
            and server.db.parent == server.work and server.db != server.seed, "not a fresh fixture")
    require(path == "trial" or (path == "synthetic_identity" and key == 15 and base == 13), "fixture type")
    with closing(sqlite3.connect(server.db, timeout=8)) as db, db:
        klass = 15 if path == "synthetic_identity" else base
        changed = db.execute("""UPDATE game_character SET level=15,exp=0,class_id=?
            WHERE id=? AND class_id=? AND name=? AND level=1""", (klass, role.cid, base, role.name))
        require(changed.rowcount == 1, "unexpected original class or level")
        db.execute("""INSERT INTO character_progression(character_id, skill_points) VALUES(?,40)
                      ON CONFLICT(character_id) DO UPDATE SET skill_points=excluded.skill_points""",
                   (role.cid,))


class Signed:
    def __init__(self, peer):
        require(peer.sock.getpeername()[0] == "127.0.0.1", "not loopback")
        self.peer = peer
        self.trace = []
        self.changes = []
        self.trial = None

    def send(self, opcode, body=b""):
        signed(self.peer, opcode, body)
        self.trace.append(dict(opcode=hex(opcode), payload_sha256=sha256(body).hexdigest(),
                               sent_ns=time.monotonic_ns()))

    def until(self, opcode, timeout=20):
        if self.trial is not None and opcode in (59898, 5389):
            return self.await_quest(opcode, timeout)
        body, frames = self.peer.until(opcode, timeout=timeout)
        self.inspect(frames)
        return body, frames

    def await_quest(self, opcode, timeout):
        # A delayed full snapshot can belong to the previous command. Bind the quest, not just the opcode.
        expected = wstr(self.trial["quest"])
        frames = []
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            code, body = self.peer.read(timeout=max(.1, deadline - time.monotonic()))
            frames.append((code, body))
            if code in (59898, 5389, 46427):
                bound = expected in body
                self.trial["receipts"].append(dict(opcode=hex(code), bound=bound,
                                                   digest=sha256(body).hexdigest(), ns=time.monotonic_ns()))
                if code == 46427 and bound:
                    self.trial["refusal"] = struct.unpack_from("<I", body)[0]
                    raise ValueError("explicit trial refusal")
                if code == opcode and bound:
                    self.inspect(frames)
                    return body, frames
        raise TimeoutError("no matching trial receipt")

    def drain(self):
        frames = self.peer.drain()
        self.inspect(frames)
        return frames

    def inspect(self, frames):
        for op, body in frames:
            if op == 0x2465:
                self.changes.append(body)


def mentor(server, role, peer, frames, stage, trainer):
    spawns = parse_spawn_npcs(frames)
    if any(entry[5] == trainer for entry in spawns):
        return "spawned"
    mentors = server.query("SELECT npc_id FROM promotion_trial_mentor WHERE stage_id=? AND trainer_id=?",
                           (stage, trainer))
    require(mentors, "no scripted trainer")
    ids = role.popids(stage, "Sector01")
    origin = next((n[1] for n in spawns if (n[5] if n[0] == "wave" else ids.get(n[2]),) in mentors), None)
    require(origin, "missing trainer origin")
    body = (struct.pack("<II", origin, 1) + wstr(trainer)
            + struct.pack("<ffffff", 0., 0., 0., 0., 0., 1.) + wstr("") + bytes(5)
            + wstr("") + struct.pack("<I", 0))
    peer.send(0x3BB9, body)
    packet, _ = peer.until(27988)
    require(read_wstr(packet)[0] == trainer, "wrong scripted trainer")
    return "scripted"


def orderly_close(peer):
    if peer is None or peer.sock.fileno() < 0:
        return
    peer.sock.shutdown(socket.SHUT_WR)
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        try:
            peer.read(timeout=1)
        except EOFError:
            return
        except TimeoutError:
            continue
    raise TimeoutError("loopback did not drain")


class RegisteredJourney(Journey):
    """Standard QA login, signed game actions, and half-close after each separate connection."""

    def __init__(self, server, index, base, gender, record):
        self.s = server
        self.name = fixture_name(index)
        self.acct = "qa_track1_" + str(index)
        self.g = None
        self.serial = None
        self.received_stats = {}
        self.record = record
        self.record["select"] = []
        self.record["panel_raw"] = []
        raw, _ = self.s.login(self.acct)
        with closing(raw):
            peer = Signed(raw)
            peer.send(0xCC17, build_create_player(self.name, gender, base))
            reply, _ = peer.until(0x04CE, timeout=20)
            self.record["create"] = dict(request=peer.trace[0], reply_sha256=sha256(reply).hexdigest())
            rows = self.s.query("""SELECT ch.id,ch.class_id FROM game_character AS ch
                                 JOIN account AS a ON a.id=ch.account_id WHERE a.login=? AND ch.name=?""",
                                (self.acct, self.name))
            require(len(rows) == 1 and rows[0][1] == base, "unexpected creator or starting class")
            self.cid = rows[0][0]
            orderly_close(raw)

    def observe(self, frames):
        super().observe(frames)
        fields = {item_hash(name) for name in ("maxmp", "maxhp", "attackpower", "attackspeed")}
        for op, body in frames:
            if op != 0x221A or len(body) < 12:
                continue
            owner, field, array, count = struct.unpack_from("<IHHI", body)
            if ((owner, field, array) != (self.serial, 18230, 52878)
                    or len(body) != 12 + 12 * count):
                continue
            values = dict(struct.iter_unpack("<Id", body[12:]))
            if fields.intersection(values) and body.hex() not in self.record["panel_raw"]:
                self.record["panel_raw"].append(body.hex())

    def login(self):
        self.record["panel_raw"].clear()
        require(self.g is None, "overlapping character logins")
        self.g, _ = self.s.login(self.acct)
        self.g.on_frame = lambda opcode, data: self.observe([(opcode, data)])
        peer = Signed(self.g)
        self.record["select"].append(peer.trace)
        select_role(peer, self.name)
        return village(peer)


def promote(server, role, case, record):
    quest, source, _, _, target, to_id, stage, trainer, reward = case
    record["phase"] = "trial-select"
    record["trial"] = trial = dict(quest=quest, source=source, target=target, stage=stage, trainer=trainer)
    role.login()
    peer = Signed(role.g)
    trial["requests"] = peer.trace
    record["phase"] = "trial-stage"
    frames, _ = first_sector(peer, stage)
    trial["mentor"] = mentor(server, role, peer, frames, stage, trainer)
    record["phase"] = "trial-reward"
    trial["receipts"] = []
    peer.trial = trial
    trial["grants"] = complete_trial_quest(server, peer, role.cid, quest, reward, to_id, source, target)
    trial["transition"] = server.query(
        "SELECT old_class,new_class FROM character_class_change WHERE character_id=?", (role.cid,))
    matching = [body for body in peer.changes if wstr(target) in body]
    require(len(matching) == 1, "ambiguous class change receipt")
    trial["native_class_confirmation"] = "0x2465"
    trial["confirmation"] = matching[0].hex()
    orderly_close(role.g)
    role.close()
    role.g = None
    role.serial = None
    role.received_stats.clear()


def candidates(server, role, cls, catalog):
    query = """SELECT skill_id, level, source FROM character_skill
               WHERE character_id=? AND level>0 ORDER BY skill_id"""
    found = []
    for name, level, source in server.query(query, (role.cid,)):
        if name not in cls["candidates"]:
            continue
        info = catalog["skills"][name]
        if info["owner"] != "UNKNOWN" and 0 < level <= info["maximum"]:
            found.append((name, level, source))
    def order(entry):
        skill = catalog["skills"][entry[0]]
        return (skill["mana"] == 0, skill["owner"] != cls["code"],
                cls["candidates"][entry[0]]["candidates"] != 1, skill["cooldown"], entry[0])
    return sorted(found, key=order)


def metric(body, serial):
    if len(body) != 24:
        return None
    owner, field, array, count, key, mana = struct.unpack("<IHHIId", body)
    if (owner, field, array, count, key) != (serial, 18230, 52878, 1, item_hash("mp")):
        return None
    require(math.isfinite(mana) and mana >= 0, "bad MP")
    return mana


def mobs(role, frames, stage):
    ids = role.popids(stage, "Sector01")
    for kind, serial, slot, maximum, current, name in parse_spawn_npcs(frames):
        npc = name if kind == "wave" else ids.get(slot)
        if npc and current > 0 and role.hostile(npc):
            yield dict(actor=serial, slot=slot, kind=kind, npc=npc, cap=maximum, before=current)


def poll(role, deadline):
    while time.monotonic() < deadline:
        remaining = max(0., deadline - time.monotonic())
        if not select.select([role.g.sock], [], [], remaining)[0]:
            break
        yield role.g.read(timeout=5)


def debit(skill, maximum):
    return math.ceil(skill["mana"] * maximum if skill["mana"] <= 1 else skill["mana"])


def plan_pair(learned, catalog, maximum):
    for first in learned:
        remaining = maximum - debit(catalog["skills"][first[0]], maximum)
        alternatives = [entry for entry in learned if entry != first]
        for second in alternatives + [first]:
            if debit(catalog["skills"][second[0]], maximum) <= remaining:
                return first, second
    raise ValueError("no two affordable learned abilities")


def observe_cast(role, peer, mana, maximum, learned, skill, target, record):
    name, level, source = learned
    body = struct.pack("<IHHIHf", item_hash(name), op_hash16("Param"), op_hash16("associative_array"),
                       0, 0, 0.)
    cost = debit(skill, maximum)
    require(cost <= mana, "not enough observed MP")
    sample = dict(skill=name, level=level, source=source, request=body.hex(), projected_cost=cost,
                  projected_after=mana - cost, before=mana,
                  baseline="prior_ack" if record["casts"] else "max_mp_reference")
    record["casts"].append(sample)
    record["phase"] = "skill-ack"
    peer.send(0xA99E, body)
    sample["sent_ns"] = peer.trace[-1]["sent_ns"]
    for opcode, data in poll(role, time.monotonic() + 4):
        if opcode == 0x221A and (after := metric(data, role.serial)) is not None:
            sample.update(ack_ns=time.monotonic_ns(), reply=data.hex(), after=after,
                          cost_matches=(after == mana - cost))
            break
    require("after" in sample, "no single MP acknowledgement")
    if target is not None:
        record["phase"] = "npc-hp"
        sample["contact"] = target
        payload = build_hit(target["actor"], role.serial, 1)
        peer.send(0xA6B8, payload)
        target.update(sent_ns=peer.trace[-1]["sent_ns"], request=payload.hex())
        for opcode, data in poll(role, time.monotonic() + 4):
            if opcode != 0xE776 or len(data) != 22:
                continue
            who, hp = struct.unpack_from("<IQ", data)
            source_serial = struct.unpack_from("<I", data, 14)[0]
            if who == target["actor"] and source_serial == role.serial:
                target.update(reply=data.hex(), received_ns=time.monotonic_ns(), after=hp)
                break
    return sample["after"]


def battle(server, role, number, cls, catalog, record):
    record["selection_ns"] = time.monotonic_ns()
    record["phase"] = "role-select"
    first, stage = role.login()
    record.update(stage=stage, first=first)
    peer = Signed(role.g)
    record["requests"] = peer.trace
    record["phase"] = "role-stage"
    frames, _ = first_sector(peer, stage, first)
    role.observe(frames)
    record["stage_ns"] = time.monotonic_ns()
    rows = server.query("SELECT class_id, level FROM game_character WHERE id=?", (role.cid,))
    require(len(rows) == 1 and rows[0][0] == number, "wrong persisted class")
    record["role_level"] = rows[0][1]
    actor = next((body for op, body in frames if op == 0x1DD9 and wstr(role.name) in body
                  and wstr(cls["code"]) in body and struct.unpack_from("<I", body, 4)[0] == role.serial), None)
    require(actor and role.serial, "missing named self class on stage")
    record["serial"] = role.serial
    record["self_digest"] = sha256(actor).hexdigest()
    record["panel"] = {key: role.received_stats.get(item_hash(key.lower()))
                       for key in ("MaxMp", "Mp", "MaxHp", "AttackSpeed", "AttackPower")}
    maximum = record["panel"]["MaxMp"]
    require(maximum and maximum > 0, "missing MaxMp")
    learned = candidates(server, role, cls, catalog)
    record["learned"] = learned
    record["phase"] = "earned-skill"
    require(learned, "no learned usable active")
    targets = list(mobs(role, frames, stage))
    record["eligible_targets"] = len(targets)
    record["pop_headers"] = [body[:36].hex() for op, body in frames if op == 0xF704 and len(body) >= 36]
    if not targets:
        record["no_target_spawns"] = parse_spawn_npcs(frames)
    preferred = [item for item in targets if item["npc"] == "Troll_Ba"]
    first_target = next(iter(preferred or targets), None)
    initial, second = plan_pair(learned, catalog, maximum)
    skill = catalog["skills"][initial[0]]
    mana = observe_cast(role, peer, maximum, maximum, initial, skill, first_target, record)
    next_skill = catalog["skills"][second[0]]
    choice = cls["candidates"][initial[0]]
    duration = float(choice.get("action", {}).get("seconds") or 0.)
    interval = max(1., duration, skill["cooldown"] if second == initial else 0.)
    end = record["casts"][0]["ack_ns"] / 1e9 + interval + .1
    for opcode, data in poll(role, end):
        require(opcode != 0x221A or metric(data, role.serial) is None, "unexpected MP between skills")
    observe_cast(role, peer, mana, maximum, second, next_skill, None, record)
    record["phase"] = "verified"
    record["all_mp_match"] = all(item["cost_matches"] for item in record["casts"])


def equipped(server, role):
    rows = server.query("""SELECT item_row_id,item_id,enhance_level FROM character_inventory
                           WHERE character_id=? AND equipped=1 ORDER BY slot_index, item_id""", (role.cid,))
    return [dict(row=row, id=name, enhance=level) for row, name, level in rows]


def main_slot(server, role):
    result = server.query("""SELECT e.equip_id,e.source,i.Id,i.ItemLevel,i.EquipInfo_LimitLevel
                             FROM character_equipment e JOIN ItemInfo i ON e.equip_id=i.row_id
                             WHERE e.character_id=? AND e.slot='MAIN_WEAPON'""", (role.cid,))
    return [dict(row=row, source=source, id=item, level=level, allowed=allowed)
            for row, source, item, level, allowed in result]


def one(server, catalog, roster, key):
    path, base, gender, case = roster[key]
    cls = catalog["classes"][key]
    record = dict(number=key, code=cls["code"], base=base, path=path, phase="register", casts=[])
    record["registered_from_ns"] = time.monotonic_ns()
    try:
        with closing(RegisteredJourney(server, 9200 + key, base, gender, record)) as role:
            record["cid"] = role.cid
            record["created_gear"] = equipped(server, role)
            record["created_main"] = main_slot(server, role)
            if path != "create":
                record["phase"] = "disconnected-fixture"
                fixture(server, role, base, key, path)
                record["fixture"] = dict(level=15, sp=40, identity=key if path == "synthetic_identity" else base)
            if path == "trial":
                promote(server, role, case, record)
            record["selected_gear"] = equipped(server, role)
            battle(server, role, key, cls, catalog, record)
            record["selected_main"] = main_slot(server, role)
            orderly_close(role.g)
    except Exception as exc:
        record["failure"] = type(exc).__name__
        if isinstance(exc, (AssertionError, ValueError, TimeoutError)):
            record["detail"] = str(exc)[:140]
        import traceback
        record["line"] = [(Path(e.filename).name, e.lineno) for e in traceback.extract_tb(exc.__traceback__)]
    record["finished_ns"] = time.monotonic_ns()
    return record
