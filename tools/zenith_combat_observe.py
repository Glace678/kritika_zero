# 【模块职责】每个正常入场的合成角色观察足 60 秒，按实际学会技能、冷却与可用蓝量低频操作。
# 【上游入口与下游输出】只接受本次新建的环回角色。输出本人 MP、真实首发/增援实体和 HP 变化。
# 【线程模型与不变量】一角一连接一在途请求；不造敌人、不直接补蓝、不进无许可地图、不代发结算。
# 【安全修改指南（供人类与轻量 AI 阅读）】空放、确认、实际伤害分开。禁止用教学图、秒表或超杀数值宣称 DPS。

from pathlib import Path
import os
from hashlib import sha256
import math
import struct
import time

from gameplay_e2e import build_hit, item_hash, op_hash16, parse_spawn_npcs, read_wstr, wstr
from track4_promotion_and_perf_e2e import first_sector
from zenith_combat_catalog import Resources, require
from zenith_combat_cues import await_marker
from zenith_combat_journey import (RegisteredJourney, Signed, candidates, debit, equipped, fixture, main_slot,
                                   metric, orderly_close, poll, promote)
from zenith_combat_opening import definition, wait_for_front


SECOND = 1_000_000_000
WINDOW = 60 * SECOND
QUIET = 120_000_000


def packet(name):
    return struct.pack("<IHHIHf", item_hash(name), op_hash16("Param"), op_hash16("associative_array"),
                       0, 0, 0.)


def prepare(server, role, profile, case):
    path = profile["path"]
    profile.update(cid=role.cid, created_gear=equipped(server, role), created_main=main_slot(server, role))
    if path != "create":
        key, base = profile["number"], profile["base"]
        fixture(server, role, base, key, path)
        profile["fixture"] = dict(level=15, sp=40, identity=key if path == "synthetic_identity" else base)
    if path == "trial":
        promote(server, role, case, profile)
    profile["phase"] = "role-select"
    profile["selection_ns"] = time.monotonic_ns()
    first, stage = role.login()
    require(first, "not the class opening stage")
    peer = Signed(role.g)
    profile.update(first=first, stage=stage, requests=peer.trace)
    frames, _ = first_sector(peer, stage, first)
    profile["stage_ns"] = time.monotonic_ns()
    row = server.query("SELECT class_id,level FROM game_character WHERE id=?", (role.cid,))
    require(len(row) == 1 and row[0][0] == profile["number"], "wrong selected class")
    self_body = next((body for op, body in frames if op == 0x1DD9 and wstr(role.name) in body
                      and wstr(profile["code"]) in body
                      and struct.unpack_from("<I", body, 4)[0] == role.serial), None)
    require(self_body and role.serial, "self missing from first scene")
    from zenith_combat_clear import player_scalars
    actor = player_scalars(self_body, role, profile["code"])
    require(actor and actor["level"] == row[0][1], "unbound initial actor resource data")
    profile["actor"] = actor
    profile.update(role_level=row[0][1], serial=role.serial, self_digest=sha256(self_body).hexdigest(),
                   selected_main=main_slot(server, role), selected_gear=equipped(server, role))
    return peer, frames


def skills(server, role, profile, catalog):
    cls = catalog["classes"][profile["number"]]
    learned = candidates(server, role, cls, catalog)
    require(learned, "no acceptable learned ability")
    profile["learned"] = learned
    selected = {}
    for name, level, source in learned:
        [(needs_actor,)] = server.query(
            "SELECT NeedTarget FROM Skill WHERE Id=? AND src_file LIKE 'Skill/%'", (name,))
        require(needs_actor in ("true", "false"), "unspecified targeting")
        action = cls["candidates"][name].get("action", {})
        duration = float(action.get("seconds") or 0.)
        spec = catalog["skills"][name]
        # Conservative QA spacing, not an estimate of animation, cancel or contact frames.
        spacing = max(2., duration, min(6., max(.8, spec["hits"] * .3 + .5)))
        selected[name] = dict(level=level, source=source, target_required=needs_actor == "true",
                              play_time=action.get("seconds"), spacing_ns=math.ceil(spacing * SECOND) + QUIET,
                              cd_ns=math.ceil(spec["cooldown"] * SECOND), mana=spec["mana"])
    return selected


def panel(role):
    return {k: role.received_stats.get(item_hash(k.lower()))
            for k in ("MaxMp", "Mp", "AttackPower", "MaxHp", "AttackSpeed")}


def declared_single_groups(stage):
    groups = {}
    for sector in stage.findall("Sectors/item"):
        declarations = sector.findall("AdditionalNpcPopInfos/item")
        if len(declarations) != 1:
            continue
        required = []
        for item in declarations[0].findall("Infos/item"):
            trigger = item.find("Condition/DestroyedNpcId")
            required.append("" if trigger is None else trigger.get("value", ""))
        groups[sector.find("Id").get("value")] = required
    return groups


class Observation:
    def __init__(self, role, peer, frames, profile, catalog):
        self.role = role
        self.peer = peer
        self.profile = profile
        self.stage = profile["stage"]
        self.serial = role.serial
        self.skills = skills(role.s, role, profile, catalog)
        profile.update(panel=panel(role), observed_skills=self.skills, events=[], sectors=[], spawns=[],
                       unconfirmed=[], ambient=[], healing=[], stops=[])
        self.maximum = profile["panel"]["MaxMp"]
        require(self.maximum is not None and self.maximum > 0, "missing MaxMp")
        actor = profile["actor"]
        require(actor["serial"] == role.serial and actor["cap"] == self.maximum, "actor cap differs")
        self.mana = actor["mp"]
        self.basis = "actor_0x1dd9"
        self.ready = {}
        self.next_input = 0
        self.gate = False
        self.settled = False
        self.blocked = False
        self.active = {}
        self.index = 0
        self.sector = "Sector01"
        self.path = self.path_for_stage()
        self.wave_sources = self.wave_limits()
        self.register(frames)

    def path_for_stage(self):
        try:
            route = self.role.route(self.stage)
        except ValueError:
            return []
        require(route and route[0] == (None, self.sector), "invalid first sector")
        return route

    def register(self, frames):
        self.profile["sectors"].append(dict(id=self.sector, at_ns=time.monotonic_ns()))
        self.active.clear()
        self.gate = False
        self.next_wave = 0
        self.stationary_until = time.monotonic_ns()
        self.ids = self.role.popids(self.stage, self.sector)
        for opcode, data in frames:
            if opcode in (0x6D54, 0xF704):
                self.birth(opcode, data)

    def birth(self, opcode, data):
        [(kind, actor, slot, cap, current, name)] = parse_spawn_npcs([(opcode, data)])
        npc = name if kind == "wave" else self.ids.get(slot)
        require(npc and actor > 0 and current <= cap, "invalid spawn")
        hostile = bool(current > 0 and self.role.hostile(npc))
        source = data[:36].hex() if kind == "pop" else data.hex()
        spawn = dict(actor=actor, npc=npc, cap=cap, born=current, slot=slot, kind=kind, raw=source,
                     at_ns=time.monotonic_ns(), sector=self.sector, hostile=hostile)
        self.profile["spawns"].append(spawn)
        if hostile:
            require(actor not in self.active, "duplicate visible actor")
            self.active[actor] = dict(actor=actor, npc=npc, cap=cap, before=current,
                                      sector=self.sector, birth=len(self.profile["spawns"]) - 1)

    def receive(self, until):
        for opcode, data in poll(self.role, until / SECOND):
            if opcode == 0x43D1:
                self.gate = True
                self.profile["events"].append(dict(gate=data.hex(), at_ns=time.monotonic_ns()))
            if opcode == 0xBA2A:
                self.settled = True
                self.profile["events"].append(dict(settled=True, at_ns=time.monotonic_ns()))
            if opcode == 0x6D54:
                self.birth(opcode, data)
            if opcode == 0x221A:
                self.change_panel()
            yield opcode, data

    def change_panel(self):
        fresh = panel(self.role)["MaxMp"]
        if fresh is not None and fresh != self.maximum:
            require(fresh > 0 and math.isfinite(fresh), "invalid MaxMp")
            self.maximum = fresh
            self.mana = min(self.mana, self.maximum)
            self.profile["events"].append(dict(maximum=fresh, at_ns=time.monotonic_ns()))

    def idle(self, until):
        for op, body in self.receive(until):
            if op == 0x221A and (amount := metric(body, self.serial)) is not None:
                self.profile["ambient"].append(dict(at_ns=time.monotonic_ns(), reply=body.hex(), mana=amount))
                self.mana = amount
                self.basis = "ambient_report"

    def initial_entrance(self):
        if self.profile["number"] != 26:
            return
        require(not self.active, "class already has an initial target")
        entry = definition(self.role.s, self.stage)
        proof = self.profile["entrance"] = dict(definition=entry)
        initial = wait_for_front(self.role, self.peer, entry, proof)
        proof["eligible"] = len(initial)
        # Reuse only the real admitted wave receipts, not the static list of possible spawns.
        for text in proof.get("wave_packets", ()):
            self.birth(0x6D54, bytes.fromhex(text))
        require({x["actor"] for x in initial} == set(self.active), "unverified class-26 wave")
        self.next_wave = 1 if initial else 0
        if not initial:
            self.profile["stops"].append("initial_wave_unavailable")
            self.blocked = True

    def choose(self, now):
        costs = {key: debit(value, self.maximum) for key, value in self.skills.items()}
        feasible = [name for name, value in self.skills.items() if costs[name] <= self.mana
                    and (self.active or not value["target_required"])]
        if not feasible:
            return None, self.end, "balance_or_target"
        available = [key for key in feasible if self.ready.get(key, 0) <= now]
        if not available or self.next_input > now:
            earliest = min(self.ready.get(key, 0) for key in feasible)
            return None, max(earliest, self.next_input), "cooldown_or_spacing"
        # Maximise the number of observable legal deductions. Never manufacture a shortage or refill.
        pick = min(available, key=lambda name: (costs[name] == 0, costs[name], self.ready.get(name, 0), name))
        return pick, now, "ready"

    def cast(self, name):
        source = self.skills[name]
        body = packet(name)
        target = max(self.active.values(), key=lambda obj: (obj["before"], -obj["actor"]), default=None)
        sample = dict(skill=name, level=source["level"], source=source["source"], request=body.hex(),
                      baseline=self.basis, before=self.mana, maximum=self.maximum,
                      projected_cost=debit(source, self.maximum), sector=self.sector,
                      target_count=len(self.active), target_requested=target is not None)
        self.profile["casts"].append(sample)
        sample["write_ns"] = time.monotonic_ns()
        self.peer.send(0xA99E, body)
        sample["sent_ns"] = self.peer.trace[-1]["sent_ns"]
        for op, data in self.receive(min(self.end, time.monotonic_ns() + 3 * SECOND)):
            if op == 0x221A and (after := metric(data, self.serial)) is not None:
                received = time.monotonic_ns()
                sample.update(ack_ns=received, reply=data.hex(), after=after,
                              cost_matches=(after == self.mana - sample["projected_cost"]))
                self.mana = after
                self.basis = "prior_ack"
                self.ready[name] = received + source["cd_ns"] + QUIET
                self.next_input = received + source["spacing_ns"]
                break
        if "ack_ns" not in sample or not sample["cost_matches"]:
            self.profile["unconfirmed"].append(dict(skill=name, kind="mp_missing_or_mismatch"))
            self.blocked = True
        elif target is not None:
            await_marker(self, sample, target)
            self.contact(sample, target)

    def contact(self, sample, target):
        require(target["actor"] in self.active and target["before"] > 0, "inactive target")
        hit = sample["contact"] = dict(target)
        body = build_hit(target["actor"], self.serial, 1)
        hit["write_ns"] = time.monotonic_ns()
        self.peer.send(0xA6B8, body)
        hit.update(sent_ns=self.peer.trace[-1]["sent_ns"], request=body.hex())
        for op, data in self.receive(min(self.end, time.monotonic_ns() + 3 * SECOND)):
            if op != 0xE776 or len(data) != 22:
                continue
            victim, hp, updated, _, source, _ = struct.unpack("<IQBBII", data)
            if (victim, updated, source) == (target["actor"], 1, self.serial):
                require(hp <= hit["before"], "unexpected target healing")
                hit.update(after=hp, reply=data.hex(), received_ns=time.monotonic_ns())
                if hp:
                    target["before"] = hp
                else:
                    self.active.pop(victim)
                return
        self.profile["unconfirmed"].append(dict(skill=sample["skill"], kind="hp_missing"))
        self.blocked = True

    def transition(self):
        gate, destination = self.path[self.index + 1]
        self.peer.send(0xD753, wstr(gate))
        record = dict(gate_request=gate, destination=destination, at_ns=time.monotonic_ns())
        self.profile["events"].append(record)
        for code, body in self.receive(min(self.end, time.monotonic_ns() + 3 * SECOND)):
            if code == 0x9A08:
                require(read_wstr(body)[0] == destination, "unbound gate reply")
                record["confirmed"] = True
                break
        if not record.get("confirmed"):
            self.profile["stops"].append("transfer_unconfirmed")
            self.blocked = True
            return
        self.index += 1
        self.sector = destination
        self.peer.send(0xFE97, struct.pack("<I", 0x4ACF6D32 + self.index))
        _, a = self.peer.until(0x7B86, timeout=5)
        self.peer.send(0x8D5C, bytes(16))
        _, b = self.peer.until(0x15F7, timeout=5)
        require(self.serial == self.role.serial, "new actor at sector boundary")
        self.register(a + b)
        self.idle(min(self.end, time.monotonic_ns() + SECOND // 2))

    def extra_wave(self):
        index = self.next_wave
        request = struct.pack("<II", 0, index)
        self.peer.send(0x59CB, request)
        record = dict(wave_request=request.hex(), at_ns=time.monotonic_ns(), sector=self.sector)
        self.profile["events"].append(record)
        for code, data in self.receive(min(self.end, time.monotonic_ns() + 2 * SECOND)):
            if code in (0x211C, 0xF8EC):
                require(data[:8] == request, "mismatched front reply")
                record.update(opcode=hex(code), payload=data.hex())
                break
        if record.get("opcode") == "0xf8ec":
            self.next_wave += 1
            self.stationary_until = time.monotonic_ns() + 5 * SECOND
            self.idle(min(self.end, time.monotonic_ns() + SECOND // 2))
        else:
            self.profile["stops"].append("wave_unavailable")
            self.next_wave = None

    def turn(self):
        now = time.monotonic_ns()
        if self.blocked or self.settled or self.end - now < 2 * SECOND:
            self.idle(self.end)
            return
        if not self.active and self.end - now >= 8 * SECOND:
            if self.gate and self.index + 1 < len(self.path):
                self.transition()
                return
            if self.wave_pending(now):
                self.extra_wave()
                return
        name, when, reason = self.choose(now)
        if name is None:
            if reason == "balance_or_target" and reason not in self.profile["stops"]:
                self.profile["stops"].append(reason)
            self.idle(min(when, self.end, now + SECOND))
            return
        self.cast(name)
        self.idle(min(self.end, time.monotonic_ns() + SECOND // 4))

    def wave_pending(self, now):
        conditions = self.wave_sources.get(self.sector, [])
        if self.next_wave is None or self.next_wave >= len(conditions) or now < self.stationary_until:
            return False
        required = conditions[self.next_wave]
        if not required:
            return True
        defeated = [cast.get("contact", {}) for cast in self.profile["casts"]]
        return any(hit.get("sector") == self.sector and hit.get("npc") == required
                   and hit.get("after") == 0 for hit in defeated)

    def wave_limits(self):
        [(path,)] = self.role.s.query("SELECT src_file FROM StageInfo WHERE Id=?", (self.stage,))
        require(path.startswith("Stage/"), "expected stage XML")
        resources = Resources(Path(os.environ["P14_ROOT"]) / "runtime/Resource/Common/Database")
        stage = resources.xml(path).find("Stage/item")
        require(stage.find("Id").get("value") == self.stage, "wrong stage asset")
        self.profile["stage_source"] = resources.files
        return declared_single_groups(stage)

    def measure(self):
        self.initial_entrance()
        self.profile["phase"] = "observing"
        self.profile["begin_ns"] = time.monotonic_ns()
        self.end = self.profile["begin_ns"] + WINDOW
        while time.monotonic_ns() < self.end:
            self.turn()
        self.profile["end_ns"] = time.monotonic_ns()
        self.profile["all_mp_match"] = bool(self.profile["casts"]) and all(
            entry.get("cost_matches", False) for entry in self.profile["casts"])
        self.profile["phase"] = "observed" if not self.profile["unconfirmed"] else "partial"


def one_minute(server, catalog, roster, key, limiter):
    path, base, gender, case = roster[key]
    role = None
    profile = dict(number=key, code=catalog["classes"][key]["code"], base=base, path=path,
                   phase="register", casts=[], registered_from_ns=time.monotonic_ns())
    try:
        with limiter:
            role = RegisteredJourney(server, 9200 + key, base, gender, profile)
            peer, frames = prepare(server, role, profile, case)
        observation = Observation(role, peer, frames, profile, catalog)
        observation.measure()
        orderly_close(role.g)
    except Exception as exc:
        profile["failure"] = type(exc).__name__
        if isinstance(exc, (AssertionError, ValueError, TimeoutError)):
            profile["detail"] = str(exc)[:136]
        import traceback
        profile["line"] = [(Path(frame.filename).name, frame.lineno)
                           for frame in traceback.extract_tb(exc.__traceback__)]
    finally:
        if role is not None:
            role.close()
        profile["finished_ns"] = time.monotonic_ns()
    return profile
