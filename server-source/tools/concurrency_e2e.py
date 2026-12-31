"""Three independently created accounts on ONE disposable local JVM. Only real gateway + game traffic.
B and C first earn town access by playing through the tutorial. No DB write, skip flag or synthetic kill.
Private server logs stay in a fresh working directory; output contains synthetic aggregates only."""

from collections import Counter
import argparse, concurrent.futures, json, math, sqlite3, struct, threading, time
from pathlib import Path
from gameplay_e2e import build_start_stage, build_hit, op_hash16, parse_spawn_npcs, read_wstr, wstr
from town_qa import normal_buy_sell, earned_enhance, upgrade_owned_skill
from local_qa import LocalServer, fixture_name, new_role, select_role, village


def nonempty(rows):
    assert rows
    return rows[0]


class Runner:
    def __init__(self, s, i):
        self.s = s
        self.acct = "qa_session_" + str(i)
        self.name = fixture_name(i)
        s.register_new_fixture(self.acct)
        self.cid = new_role(s, self.acct, self.name)
        self.g = None
        self.serial = None
        self.attacks = 0
        self.gates = 0
        self.settlements = 0
        self.spawns = set()
        self.closed = False

    def login(self):
        if self.g:
            self.g.close()
        self.serial = None
        self.g, _ = self.s.login(self.acct)
        # Scene identity can precede an unrelated readiness acknowledgement on re-entry.
        self.rx = Counter()

        def received(code, body):
            self.rx[code] += 1
            self.observe([(code, body)])

        self.g.on_frame = received
        f = select_role(self.g, self.name)
        self.observe(f)
        return village(self.g)

    def observe(self, frames):
        for o, b in frames:
            if o == 0x1DD9:
                # Town also announces *other* legitimate players. The second native wide string
                # identifies the actor; never take a neighbour's serial for a self-attribute assertion.
                _, idx = read_wstr(b, 8)
                owner, _ = read_wstr(b, idx)
                if owner == self.name:
                    self.serial = struct.unpack_from("<I", b, 4)[0]
            if o == 0x75A0 and getattr(self, "visible_loot", None) is not None:
                # Only the first item of a positive, actual client-visible ground-drop notification.
                assert len(b) >= 16
                group, arr, n, first, elem, serial = struct.unpack_from("<HHIHHI", b)
                if (
                    n
                    and group == 38690
                    and arr == 14652
                    and elem == 38995
                    and first == op_hash16("item_0")
                ):
                    self.visible_loot.add(serial)

    def go_town(self):
        self.g.send(0xFE97, struct.pack("<I", 92))
        self.g.until(0xDD48)
        self.g.drain()
        self.g.send(0x8D5C, bytes(16))
        self.observe(self.g.drain())

    def hostile(self, npc):
        with sqlite3.connect(self.s.db.as_uri() + "?mode=ro", uri=True) as c:
            row = c.execute(
                "SELECT RaceId,Ignorable,AiScript,HpGaugeLine FROM (SELECT n.RaceId,n.Ignorable,n.AiScript,n.HpGaugeLine,0 AS priority,n.row_id FROM Npc n WHERE n.Id=? UNION ALL SELECT n.RaceId,COALESCE(a.Ignorable,n.Ignorable),n.AiScript,n.HpGaugeLine,1 AS priority,n.row_id FROM NamedNpc a JOIN Npc n ON n.Id=a.BaseNpcId WHERE a.Id=?) ORDER BY priority,row_id LIMIT 1",
                (npc, npc),
            ).fetchone()
        return (
            row
            and row[0] != "Destructibleobject"
            and str(row[1]).lower() not in ("1", "true")
            and (row[2] not in ("AI_Dummy", "AI_Object") or bool(row[3]))
        )

    def popids(self, stage, sector):
        return dict(
            self.s.query(
                "SELECT CAST(p._ordinal AS INTEGER),p.NpcId FROM PopInfo p WHERE p._parent_type='Apple::Sdb::Sector' AND p._parent_row_id=(SELECT s.row_id FROM Sector s JOIN StageInfo t ON s._parent_row_id=t.row_id WHERE t.Id=? AND s.Id=? LIMIT 1)",
                (stage, sector),
            )
        )

    def hits(self, npcs, stage, sector, goal):
        ids = self.popids(stage, sector)
        got = False
        for kind, serial, idx, maxhp, hp, name in npcs:
            npc = name if kind == "wave" else ids.get(idx)
            if not npc or not self.hostile(npc) or hp <= 0 or not self.serial:
                continue
            self.spawns.add((stage, sector, serial))
            # Observe multiple normal, bounded hits and the authoritative remaining HP after every hit.
            damage = max(1, min(280, math.ceil(maxhp / 6)))
            for _ in range(500):
                self.g.send(0xA6B8, build_hit(serial, self.serial, damage))
                reply, fs = self.g.until(0xE776, timeout=7)
                self.observe(fs)
                if struct.unpack_from("<I", reply)[0] != serial:
                    raise AssertionError("HP reply owned by a different actor")
                cur = struct.unpack_from("<Q", reply, 4)[0]
                if cur >= hp:
                    raise AssertionError("normal hit did not reduce HP")
                self.attacks += 1
                hp = cur
                got |= any(o == goal for o, _ in fs)
                if cur == 0:
                    break
            else:
                raise AssertionError("bounded sequence did not defeat actor")
            if got:
                return True
        tail = self.g.drain(0.8, 3)
        self.observe(tail)
        return got or any(o == goal for o, _ in tail)

    def load_sector(self, i, sector):
        if i:
            self.g.send(0xD753, wstr("Warp01" if i == 1 else "Warp02"))
            body, _ = self.g.until(0x9A08)
            assert read_wstr(body)[0] == sector
        self.g.send(0xFE97, struct.pack("<I", 0x4ACF6D32 + i))
        _, load = self.g.until(0x9F65 if i == 0 else 0x7B86)
        load += self.g.drain()
        self.observe(load)
        self.g.send(0x8D5C, bytes(16))
        _, finish = self.g.until(0x15F7)
        finish += self.g.drain()
        self.observe(finish)
        assert self.serial
        self.current_spawns = parse_spawn_npcs(load + finish)
        if getattr(self, "visible_loot", None) is not None:
            self.visible_loot.clear()
        return load, finish

    def try_final_waves(self, stage, sector, goal, before):
        for group in range(5):
            if self.rx[goal] > before:
                return True
            self.g.send(0x59CB, struct.pack("<II", group, 0))
            _, sp = self.g.until(0xF8EC)
            sp += self.g.drain()
            if self.rx[goal] > before or self.hits(parse_spawn_npcs(sp), stage, sector, goal):
                return True
        return False

    def clear_dungeon_sector(self, stage, i, sector, on_sector):
        goal = 0x43D1 if i < 2 else 0xBA2A
        before = self.rx[goal]
        load, finish = self.load_sector(i, sector)
        if on_sector:
            on_sector(i)
        ok = self.hits(parse_spawn_npcs(load + finish), stage, sector, goal)
        ok = ok or self.rx[goal] > before
        if not ok and i == 2:
            ok = self.try_final_waves(stage, sector, goal, before)
        if self.rx[goal] <= before and not ok:
            try:
                self.g.until(goal, timeout=6)
            except (TimeoutError, EOFError):
                pass
        # An actual frame on THIS connection during THIS sector; database state cannot satisfy this.
        ok = self.rx[goal] > before
        if not ok:
            raise AssertionError(stage + "/" + sector + " gate or settlement not observed")
        if getattr(self, "after_sector", None):
            self.after_sector(stage, sector)
        if i < 2:
            self.gates += 1

    def return_after_claim(self):
        self.g.send(6941, struct.pack("<I", 1))
        self.g.until(op_hash16("dfaaf8a1f9b84f14172a64c8eb308760"), timeout=15)
        self.settlements += 1
        if getattr(self, "after_claim", None):
            self.after_claim()
        self.g.send(0x943F)
        body, _ = self.g.until(0x2B67)
        assert read_wstr(body)[0] == "Ep01Village01"
        self.go_town()

    def dungeon(self, stage, first=False, on_sector=None):
        self.g.send(0xD20F, build_start_stage(stage, first_entry=first))
        _, fs = self.g.until(0x8D99)
        self.observe(fs)
        self.observe(self.g.drain())
        sectors = ["Sector01", "Sector02", "Sector03"]
        for index, sector in enumerate(sectors):
            self.clear_dungeon_sector(stage, index, sector, on_sector)
        self.return_after_claim()

    def equip(self, n=4):
        row = nonempty(
            self.s.query(
                "SELECT m.equip_tab,m.slot_index,m.inventory_tab FROM equipment_slot_map m JOIN character_equipment e ON e.slot=m.slot WHERE e.character_id=? AND e.instance_id IS NOT NULL AND m.tab_index=0 AND m.enabled=1 LIMIT 1",
                (self.cid,),
            )
        )
        tab, idx, inv = row
        occupied = {
            r[0]
            for r in self.s.query(
                "SELECT slot_index FROM character_inventory WHERE character_id=? AND equipped=0 AND tab=(SELECT tab_value FROM inventory_tab_map WHERE code=? AND scope='ROLE' LIMIT 1)",
                (self.cid, inv),
            )
        }
        slot = next(k for k in range(10) if k not in occupied)
        wire = wstr(tab) + struct.pack("<H", idx) + wstr(inv) + struct.pack("<H", slot)
        for _ in range(n):
            for op, reply in [(43566, 17932), (50234, 52575)]:
                self.g.send(op, wire)
                b, _ = self.g.until(reply)
                assert struct.unpack_from("<I", b)[0] == 0

    def close(self):
        if self.g:
            self.g.close()


def play_three_roles(tutorial_role, second_stage_role, town_role):
    checkpoints = [threading.Barrier(3, timeout=60) for _ in range(3)]
    town_report = {}

    def town():
        actions = (normal_buy_sell, earned_enhance, upgrade_owned_skill)
        for b, action in zip(checkpoints, actions):
            b.wait()
            town_role.equip(3)
            action(town_role, town_report)
        assert all(
            k in town_report
            for k in ("native_gold_shop", "earned_enhancement", "existing_skill_native_upgrade")
        )

    errors = []

    def guarded(label, action, *args):
        try:
            return action(*args)
        except Exception as exc:
            errors.append((label, exc))
            for b in checkpoints:
                b.abort()
            raise

    with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
        futures = [
            pool.submit(
                guarded,
                "tutorial",
                tutorial_role.dungeon,
                "Ep01Stage01",
                True,
                lambda i: checkpoints[i].wait(),
            ),
            pool.submit(
                guarded,
                "second-stage",
                second_stage_role.dungeon,
                "Ep01Stage02",
                False,
                lambda i: checkpoints[i].wait(),
            ),
            pool.submit(guarded, "town", town),
        ]
        concurrent.futures.wait(futures)
    if errors:
        origin = next(
            (v for v in errors if not isinstance(v[1], threading.BrokenBarrierError)), errors[0]
        )
        raise AssertionError("local ordinary journey failed: " + origin[0]) from origin[1]
    return town_report


def verify_persisted_roles(local_server, roles):
    # Per-character durable, claimed results; never count another character's settlement.
    expected = [{"Ep01Stage01": 1}, {"Ep01Stage01": 1, "Ep01Stage02": 1}, {"Ep01Stage01": 1}]
    for active_role, stages in zip(roles, expected):
        actual = dict(
            local_server.query(
                "SELECT stage_id,COUNT(*) FROM stage_settlement_run WHERE character_id=? AND chosen_index IS NOT NULL GROUP BY stage_id",
                (active_role.cid,),
            )
        )
        assert actual == stages, (actual, stages)
        assert active_role.login() == (False, "Ep01Village01")
        level, quest, state = local_server.query(
            "SELECT ch.level,i.DefaultQuest,q.state FROM game_character ch JOIN ClassInfo i ON CAST(i.ClassType AS INTEGER)=ch.class_id JOIN character_quest q ON q.character_id=ch.id AND q.quest_id=i.DefaultQuest WHERE ch.id=?",
            (active_role.cid,),
        )[0]
        assert level >= 3 and quest and state in ("ACCEPTED", "COMPLETABLE", "COMPLETED")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for k in ("jar", "db", "resource-root", "work-dir"):
        parser.add_argument("--" + k, required=True)
    options = parser.parse_args()
    with LocalServer(options.jar, options.db, options.resource_root, options.work_dir, register_fixtures=True) as local_server:
        roles = []
        try:
            roles = [Runner(local_server, i) for i in range(3)]
            tutorial_role, second_stage_role, town_role = roles
            for active_role in (second_stage_role, town_role):
                assert active_role.login() == (True, "Ep01Stage01")
                active_role.dungeon("Ep01Stage01", True)
                assert active_role.login() == (False, "Ep01Village01")
                active_role.go_town()
            assert tutorial_role.login() == (True, "Ep01Stage01")
            assert len({active_role.cid for active_role in roles}) == 3 and len(
                {active_role.acct for active_role in roles}
            ) == 3
            print(
                "three synthetic roles independently created; B and C naturally cleared tutorial",
                flush=True,
            )
            town_report = play_three_roles(tutorial_role, second_stage_role, town_role)
            verify_persisted_roles(local_server, roles)
            tutorial_serials = {spawn[2] for spawn in tutorial_role.spawns}
            second_serials = {spawn[2] for spawn in second_stage_role.spawns if spawn[0] == "Ep01Stage02"}
            common = tutorial_serials & second_serials
            assert common, "did not test overlapping actor serial numbers"
            local_server.verify_log()
            out = {
                "town_actions_during_two_distinct_dungeons": town_report,
                "starter_quest_accepted_after_legitimate_levelup_all_three": True,
                "accounts": 3,
                "distinct_roles": 3,
                "native_equipment_changes_in_town": 18,
                "observed_overlapping_serials": len(common),
                "normal_hits": [active_role.attacks for active_role in roles],
                "gates": [active_role.gates for active_role in roles],
                "settlements": [active_role.settlements for active_role in roles],
                "zero_server_errors": True,
            }
            print(json.dumps(out))
            (Path(options.work_dir) / "concurrency-result.json").write_text(json.dumps(out, indent=2) + "\n")
        finally:
            for active_role in roles:
                active_role.close()


if __name__ == "__main__":
    main()
