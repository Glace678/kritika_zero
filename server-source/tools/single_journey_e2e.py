"""Fresh owner, ordinary actions, real loopback server, read-only database assertions."""

import argparse, json, struct, time
from pathlib import Path
from concurrency_e2e import Runner
from gameplay_e2e import wstr
from local_qa import LocalServer


def first_raid_page(peer, region="RgRd03"):
    peer.send(0xA177, wstr(region) + struct.pack("<I", 1))
    body, _ = peer.until(0x6AC6)
    return body


def verify_first_raid_page(body, empty):
    if not body or body[0] != 1:
        raise AssertionError("a selected character could not open the raid directory")
    if empty and body != struct.pack("<BHHIIi", 1, 37753, 14652, 0, 1, 0):
        raise AssertionError("empty raid directory lost its native page number or container")


def clear_opening_chapters(active_role, query, wallet, state, drops):
    assert active_role.login() == (True, "Ep01Stage01")
    empty = query("SELECT count(*) FROM raid_instance")[0][0] == 0
    verify_first_raid_page(first_raid_page(active_role.g), empty)
    starting = wallet()
    assert starting[1] == 1
    firstquest = query(
        "SELECT i.DefaultQuest FROM ClassInfo i JOIN game_character c ON c.class_id=CAST(i.ClassType AS INTEGER) WHERE c.id=? AND length(i.DefaultQuest)>0 ORDER BY i.row_id LIMIT 1",
        active_role.cid,
    )[0][0]
    pre = state(firstquest)
    active_role.dungeon("Ep01Stage01", True)
    assert wallet()[1] >= 3 and state(firstquest) in ("ACCEPTED", "COMPLETABLE")
    assert active_role.login() == (False, "Ep01Village01")
    active_role.go_town()
    active_role.dungeon("Ep01Stage02")
    assert state(firstquest) == "COMPLETABLE" and drops
    return starting, firstquest, pre


def submit_main_and_reaccept_side(active_role, query, state, firstquest):
    selections = query(
        "SELECT DISTINCT q.CompleteReward_SelectableItems_key FROM Quest q LEFT JOIN ItemInfo it ON it.Id=q.CompleteReward_SelectableItems_key JOIN game_character c ON c.id=? WHERE q.Id=? AND length(q.CompleteReward_SelectableItems_key)>0 AND (COALESCE(it.EquipInfo_EquipCategory,'')='' OR EXISTS(SELECT 1 FROM class_equip_category ce WHERE ce.class_type=c.class_id AND ce.category=it.EquipInfo_EquipCategory)) ORDER BY q.row_id",
        active_role.cid,
        firstquest,
    )
    assert selections
    active_role.g.send(0x0138, wstr(firstquest) + wstr(selections[0][0]) + bytes([0]))
    active_role.g.drain()
    history = query(
        "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id=?",
        active_role.cid,
        firstquest,
    )[0][0]
    assert history == 1
    side = "Information_Mentor_001"
    for phase, op in [("accept", 1202), ("give_up", 141), ("reaccept", 1202)]:
        active_role.g.send(op, wstr(side))
        active_role.g.drain()
        st = state(side)
        if phase == "give_up":
            assert st not in ("ACCEPTED", "COMPLETABLE")
        else:
            assert st in ("ACCEPTED", "COMPLETABLE")
    return side


def journey_observers(local_server, active_role, drops):
    def query(sql, *args):
        return local_server.query(sql, args)

    def state(q):
        rows = query(
            "SELECT state FROM character_quest WHERE character_id=? AND quest_id=?", active_role.cid, q
        )
        return rows[0][0] if rows else None

    def wallet():
        return query("SELECT gold,level,exp FROM game_character WHERE id=?", active_role.cid)[0]

    def pick(stage, sector):
        for ser in sorted(active_role.visible_loot):
            active_role.g.send(0x825B, struct.pack("<I", ser))
            b, _ = active_role.g.until(0xC8AD)
            actual, code = struct.unpack_from("<II", b)
            assert ser == actual and code == 0
            rows = query(
                "SELECT state FROM monster_ground_loot WHERE id=? AND character_id=? AND sector_id=?",
                ser - 0x60000000,
                active_role.cid,
                sector,
            )
            assert rows and rows[0][0] != "GROUND"
            drops.append((stage, sector))
    return query, state, wallet, pick


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("jar", "db", "resource-root", "work-dir"):
        parser.add_argument("--" + name, required=True)
    options = parser.parse_args()
    out = {}
    with LocalServer(options.jar, options.db, options.resource_root, options.work_dir, register_fixtures=True) as local_server:
        active_role = Runner(local_server, 417)
        active_role.visible_loot = set()
        drops = []

        query, state, wallet, pick = journey_observers(local_server, active_role, drops)
        active_role.after_sector = pick
        try:
            starting, firstquest, pre = clear_opening_chapters(active_role, query, wallet, state, drops)
            side = submit_main_and_reaccept_side(active_role, query, state, firstquest)
            summary = lambda: query(
                "SELECT stage_id,chosen_index,clear_rank FROM stage_settlement_run WHERE character_id=? AND chosen_index IS NOT NULL ORDER BY stage_id",
                active_role.cid,
            )
            stages = summary()
            assert [row[0] for row in stages] == ["Ep01Stage01", "Ep01Stage02"] and all(
                row[2] for row in stages
            )
            assert (
                len(
                    query(
                        "SELECT 1 FROM solo_run_performance WHERE character_id=? AND kills>0 AND score>0",
                        active_role.cid,
                    )
                )
                == 2
            )
            before = wallet()
            assert active_role.login() == (False, "Ep01Village01") and wallet() == before and summary() == stages
            assert state(side) in ("ACCEPTED", "COMPLETABLE")
            local_server.verify_log()
            out = {
                "fresh_role_started_level": starting[1],
                "class_default_quest_initial_state": pre,
                "class_default_quest_unlocked_naturally": True,
                "first_main_quest_submitted_once": True,
                "side_quest_accept_abandon_reaccept": True,
                "stages": [row[0] for row in stages],
                "ranks": [row[2] for row in stages],
                "normal_hits": active_role.attacks,
                "doors": active_role.gates,
                "settlements": active_role.settlements,
                "client_visible_pickups": len(drops),
                "end_level": before[1],
                "reconnect_and_own_saves": True,
                "zero_server_errors": True,
            }
        finally:
            active_role.close()
    print(json.dumps(out))
    (Path(options.work_dir) / "e2e-result.json").write_text(json.dumps(out, indent=2) + "\n")


if __name__ == "__main__":
    main()
