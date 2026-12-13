"""Track 4 positive-path local compatibility test. Only the isolated clone is seeded.
A character is created through TCP. The disconnected starting fixture supplies level 15,
SP, and one catalogued reset stone. Trial acceptance, promotion, learning, reset and
reselection MUST come from real loopback traffic; none of their effects is prewritten."""

import argparse, json, sqlite3, statistics, struct, time, xml.etree.ElementTree as ET
import math
from pathlib import Path
from gameplay_e2e import build_start_stage, item_hash, parse_spawn_npcs, read_wstr, wstr
from local_qa import LocalServer, fixture_name, new_role, select_role, village


def branches(s):
    rows = s.query(
        "SELECT quest_id,definition_xml FROM quest_rule_definition WHERE definition_xml LIKE '%<ChangeClass %' ORDER BY quest_id"
    )
    out = []
    for q, x in rows:
        t = ET.fromstring(x)
        to = t.find("CompleteReward/ChangeClass").get("value")
        src = t.find("AcceptCondition/Classes/item").get("value")
        stage = t.find("StageIds/item").get("value")
        npc = t.find("AcceptNpc").get("value")
        assert t.find("CompleteNpc").get("value") == npc
        cls, gender = s.query(
            "SELECT CAST(c.ClassType AS INTEGER),CAST(coalesce(t.gender,2)-1 AS INTEGER) FROM ClassInfo c LEFT JOIN class_template t ON t.class_type=CAST(c.ClassType AS INTEGER) WHERE c.Id=? ORDER BY c.row_id LIMIT 1",
            (src,),
        )[0]
        toid = s.query(
            "SELECT CAST(ClassType AS INTEGER) FROM ClassInfo WHERE Id=? ORDER BY row_id LIMIT 1", (to,)
        )[0][0]
        options = [e.get("value") for e in t.findall("CompleteReward/SelectableItems/item/key")]
        out.append((q, src, cls, gender, to, toid, stage, npc, options[0] if options else ""))
    assert len(set(v[4] for v in out)) == len(out) and len(out) >= 15
    return out


def fixture(s, role):
    assert s.db.name == "test-only.db" and s.db != s.seed
    with sqlite3.connect(s.db, timeout=8) as c:
        c.execute("UPDATE game_character SET level=15,exp=0 WHERE id=?", (role,))
        c.execute(
            "INSERT INTO character_progression(character_id,skill_points) VALUES(?,40) ON CONFLICT(character_id) DO UPDATE SET skill_points=excluded.skill_points",
            (role,),
        )
        row, tab = c.execute(
            "SELECT i.row_id,m.tab_value FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab WHERE i.Id=? AND i.UsableInfo_UseEffect='RESET_SKILLS' ORDER BY row_id LIMIT 1",
            ("Event_ResetSkillsStone_1",),
        ).fetchone()
        occupied = {
            v[0]
            for v in c.execute(
                "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0",
                (role, tab),
            )
        }
        slot = next(i for i in range(12) if i not in occupied)
        c.execute(
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,item_row_id,tab,stack_count) VALUES(?,?,?,?,?,?,?,1)",
            (role, "track4-fixture", slot, 200000000 + role, "Event_ResetSkillsStone_1", row, tab),
        )
        return tab, slot


def first_sector(g, stage, first=False):
    g.send(0xD20F, build_start_stage(stage, first_entry=first))
    _, start = g.until(0x8D99)
    t = time.perf_counter()
    g.send(0xFE97, struct.pack("<I", 92))
    _, a = g.until(0x9F65, timeout=35)
    g.send(0x8D5C, bytes(16))
    _, b = g.until(0x15F7, timeout=35)
    ms = (time.perf_counter() - t) * 1000
    return start + a + b + g.drain(), round(ms, 3)


def state(s, role, skill):
    rows = s.query(
        "SELECT level FROM character_skill WHERE character_id=? AND skill_id=?", (role, skill)
    )
    return rows[0][0] if rows else 0


def eligible(s, cid, target, level):
    # Try only real class-exclusive purchasable skills eligible for this natural tier.
    return s.query(
        """SELECT k.Id FROM Skill k LEFT JOIN character_skill x ON x.character_id=? AND x.skill_id=k.Id
        WHERE k.OwnerClassType=? AND CAST(k.SkillDetailInfo_SpToLearn AS INTEGER)>0
        AND CAST(k.SkillDetailInfo_MinLevelToLearn AS INTEGER)+coalesce(x.level,0)*CAST(coalesce(k.SkillDetailInfo_LearnInterval,'0') AS INTEGER)<=?
        AND CAST(k.SkillDetailInfo_MaxLevel AS INTEGER)>coalesce(x.level,0)
        AND coalesce(k.IsAwakeningSkill,'false')!='true' AND coalesce(k.BeAwakenToLearn,'false')!='true'
        ORDER BY coalesce(x.level,0) DESC,k.row_id""",
        (cid, target, level),
    )


def complete_trial_quest(s, g, cid, q, reward, toid, src, target):
    g.send(1202, wstr(q))
    _, accepted = g.until(59898, timeout=12)
    rows = s.query("SELECT state FROM character_quest WHERE character_id=? AND quest_id=?", (cid, q))
    assert rows and rows[0][0] in ("ACCEPTED", "COMPLETABLE"), (q, "not accepted")
    g.send(312, wstr(q) + wstr(reward) + b"\0")
    _, done = g.until(5389, timeout=25)
    done += g.drain()
    assert s.query("SELECT class_id FROM game_character WHERE id=?", (cid,)) == [(toid,)], (
        q,
        "class not changed",
    )
    assert s.query(
        "SELECT old_class,new_class FROM character_class_change WHERE character_id=?", (cid,)
    ) == [(src, target)]
    grants = s.query(
        "SELECT COUNT(*) FROM character_skill WHERE character_id=? AND source=?",
        (cid, "promotion:" + q),
    )[0][0]
    assert grants > 0
    gid = next((b for op, b in done if op == 9317 and wstr(target) in b), None)
    assert gid is not None, "expected native class-change packet"
    return grants


def learn_and_reset_exclusive_skill(s, g, cid, target, level, tab, slot):
    for (sk,) in eligible(s, cid, target, level):
        old = state(s, cid, sk)
        before = s.query(
            "SELECT skill_points FROM character_progression WHERE character_id=?", (cid,)
        )[0][0]
        g.send(63728, struct.pack("<I", item_hash(sk)))
        reply, traffic = g.until(16799)
        if struct.unpack_from("<I", reply)[0] == 0:
            break
    else:
        raise AssertionError((target, "no eligible class-exclusive paid skill at selected level"))
    assert state(s, cid, sk) == old + 1 and any(op == 6821 for op, b in traffic)
    spent = (
        before
        - s.query("SELECT skill_points FROM character_progression WHERE character_id=?", (cid,))[0][
            0
        ]
    )
    assert spent > 0
    g.send(0xBBC1, struct.pack("<IH", tab, slot))
    msg, post = g.until(14117)
    assert struct.unpack_from("<I", msg)[0] == 0 and any(op == 0xFE35 for op, b in post)
    assert state(s, cid, sk) == old
    assert (
        s.query("SELECT skill_points FROM character_progression WHERE character_id=?", (cid,))[0][0]
        == before
    )
    assert not s.query(
        "SELECT 1 FROM character_inventory WHERE character_id=? AND item_id=? AND slot_index=? AND tab=?",
        (cid, "Event_ResetSkillsStone_1", slot, tab),
    )
    return sk, old, spent


def verify_reselected_class(s, g, listed, name, cid, sk, old, target, toid):
    picked = select_role(g, name)
    assert picked and state(s, cid, sk) == old
    assert any(wstr(name) in b and wstr(target) in b for o, b in listed + picked), (
        "reselected class not on native wire"
    )
    assert s.query("SELECT class_id FROM game_character WHERE id=?", (cid,)) == [(toid,)]
    slots = s.query(
        "SELECT skill_id FROM character_skill WHERE character_id=? AND slot_order>0 ORDER BY slot_order",
        (cid,),
    )
    slot_packet = next(b for o, b in picked if o == 58553)
    assert slots and all(wstr(key) in slot_packet for (key,) in slots), (
        "selection lost promotion quick slots"
    )
    first, reentry = village(g)
    spawned, _ = first_sector(g, reentry, first)
    assert any(op == 0x1DD9 and wstr(target) in b and wstr(name) in b for op, b in spawned), (
        "relogged owned actor did not carry promoted class"
    )


def one(s, i, case):
    q, src, cls, gender, target, toid, stage, trainer, reward = case
    acct = "qa_track4_" + str(i)
    name = fixture_name(4100 + i)
    cid = new_role(s, acct, name, cls, gender)
    tab, slot = fixture(s, cid)
    g, _ = s.login(acct)
    handoff = False
    try:
        select_role(g, name)
        village(g)
        frames, ms = first_sector(g, stage)
        spawns = parse_spawn_npcs(frames)
        trainers = [v for v in spawns if v[5] == trainer]
        if not trainers:
            mentor_rows = s.query(
                "SELECT npc_id FROM promotion_trial_mentor WHERE stage_id=? AND trainer_id=?",
                (stage, trainer),
            )
            assert mentor_rows, (stage, "no scripted mentor")
            mentors = {r[0] for r in mentor_rows}
            ids = dict(
                s.query(
                    """SELECT CAST(p._ordinal AS INTEGER),p.NpcId FROM PopInfo p JOIN Sector sec ON sec.row_id=CAST(p._parent_row_id AS INTEGER)
                                  JOIN StageInfo st ON st.row_id=CAST(sec._parent_row_id AS INTEGER) WHERE st.Id=? AND sec.Id='Sector01' AND p._parent_table='Sector' AND sec._parent_table='StageInfo'""",
                    (stage,),
                )
            )
            master = next(n[1] for n in spawns if (n[5] if n[0] == "wave" else ids.get(n[2])) in mentors)
            body = (
                struct.pack("<II", master, 1)
                + wstr(trainer)
                + struct.pack("<ffffff", 0.0, 0.0, 0.0, 0.0, 0.0, 1.0)
                + wstr("")
                + bytes(5)
                + wstr("")
                + struct.pack("<I", 0)
            )
            g.send(0x3BB9, body)
            p, _ = g.until(27988)
            assert read_wstr(p)[0] == trainer, (stage, "wrong scripted trainer")
        handoff = True
        return complete_promoted_journey(
            s, g, case, cid, acct, name, tab, slot, trainers, ms
        )
    finally:
        if not handoff:
            g.close()


def complete_promoted_journey(s, g, case, cid, acct, name, tab, slot, trainers, ms):
    q, src, cls, gender, target, toid, stage, trainer, reward = case
    try:
        grants = complete_trial_quest(s, g, cid, q, reward, toid, src, target)
        level = s.query("SELECT level FROM game_character WHERE id=?", (cid,))[0][0]
        later_fixture = None
        # Some branches already grant every level-15 candidate. Test the first *legal*
        # further tier rather than permitting early learning or inventing a skill.
        if not eligible(s, cid, target, level):
            later_fixture = next(v for v in range(level + 1, 36) if eligible(s, cid, target, v))
            g.close()
            assert s.db.name == "test-only.db" and s.db != s.seed
            with sqlite3.connect(s.db, timeout=8) as conn:
                conn.execute(
                    "UPDATE game_character SET level=?,exp=0 WHERE id=? AND class_id=?",
                    (later_fixture, cid, toid),
                )
            level = later_fixture
            g, _ = s.login(acct)
            select_role(g, name)
            village(g)
            first_sector(g, stage)
        sk, old, spent = learn_and_reset_exclusive_skill(s, g, cid, target, level, tab, slot)
        g.close()
        g, listed = s.login(acct)
        verify_reselected_class(s, g, listed, name, cid, sk, old, target, toid)
        return {
            "source": src,
            "target": target,
            "level_fixture": 15,
            "later_learning_fixture": later_fixture,
            "granted_skills": grants,
            "learned_exclusive": sk,
            "refunded_sp": spent,
            "trial_mode": "fixed" if trainers else "scripted_summon",
            "reselected": True,
            "reentered_with_promoted_appearance": True,
            "first_sector_handshake_ms": ms,
        }
    finally:
        g.close()


def sample_pickups(args):
    # Additional real pickup samples because the distributed benchmark only runs one drop-producing journey.
    # Each client is fresh and picks only visibly awarded ground drops via the ordinary pickup request.
    from concurrency_e2e import Runner

    samples = []
    journeys = 0
    with LocalServer(args.jar, args.db, args.resource_root, args.work_dir) as srv:
        for i in range(100):
            role = Runner(srv, 4800 + i)
            role.visible_loot = set()
            try:

                def pick(*_):
                    for serial in sorted(role.visible_loot):
                        t = time.perf_counter_ns()
                        role.g.send(0x825B, struct.pack("<I", serial))
                        body, _ = role.g.until(0xC8AD)
                        assert struct.unpack_from("<II", body) == (serial, 0)
                        samples.append((time.perf_counter_ns() - t) * 1e-6)

                role.after_sector = pick
                assert role.login() == (True, "Ep01Stage01")
                role.dungeon("Ep01Stage01", True)
                journeys += 1
            finally:
                role.close()
            srv.verify_log()
            if len(samples) >= args.sample_pickups:
                break
    srv.verify_log()
    samples.sort()
    assert len(samples) >= args.sample_pickups, "did not collect enough genuine pickups"
    q = lambda p: round(samples[math.ceil(p * len(samples)) - 1], 3)
    summary = {
        "n": len(samples),
        "fresh_journeys": journeys,
        "p50_ms": q(0.5),
        "p95_ms": q(0.95),
        "p99_ms": q(0.99),
        "max_ms": round(samples[-1], 3),
        "zero_server_errors": True,
    }
    (Path(args.work_dir) / "pickup-sample.json").write_text(json.dumps(summary, indent=2) + "\n")
    print(json.dumps(summary))


def main():
    p = argparse.ArgumentParser(description=__doc__)
    for k in ("jar", "db", "resource-root", "work-dir"):
        p.add_argument("--" + k, required=True)
    p.add_argument("--only", help="one branch for diagnosis, not the release gate")
    p.add_argument("--max-handshake-ms", type=float, default=1500.0)
    p.add_argument(
        "--sample-pickups",
        type=int,
        default=0,
        help="optional independent real-pickup sample mode; does not run the promotion gate",
    )
    a = p.parse_args()
    if a.sample_pickups:
        if not 10 <= a.sample_pickups <= 250 or a.only:
            p.error("choose 10–250 genuine pickups, without --only")
        return sample_pickups(a)
    results = []
    errors = []
    with LocalServer(a.jar, a.db, a.resource_root, a.work_dir) as s:
        cases = branches(s)
        seen = [v for v in cases if not a.only or a.only == v[4]]
        assert seen
        for i, v in enumerate(seen):
            try:
                results.append(one(s, i, v))
                print(v[4], "passed", flush=True)
            except Exception as exc:
                errors.append({"target": v[4], "error": type(exc).__name__, "detail": str(exc)[:180]})
                print(errors[-1], flush=True)
        s.verify_log()
    s.verify_log()
    times = [r["first_sector_handshake_ms"] for r in results]
    med = statistics.median(times) if times else None
    result = {
        "eligible_branches": len(cases),
        "attempted": len(seen),
        "passed": len(results),
        "cases": results,
        "failures": errors,
        "handshake_p50_ms": med,
        "diagnostic_subset": bool(a.only),
        "zero_server_errors": True,
        "fixture_scope": (
            'Level/SP/stone seeded at trial start; later learning tier seeded only wh'
            'en all level-15 skills already granted. Promotions, paid skills, refunds'
            ', relog and actor appearance through loopback.'
        ),
    }
    (Path(a.work_dir) / "track4-result.json").write_text(json.dumps(result, indent=2) + "\n")
    print(json.dumps(result))
    if errors or med is None or med > a.max_handshake_ms:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
