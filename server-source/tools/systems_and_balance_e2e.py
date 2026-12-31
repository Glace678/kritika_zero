"""Real local-wire systems smoke; all changes occur in a fresh clone. No direct DB mutation."""

import argparse, json, math, sqlite3, struct
from pathlib import Path
from concurrency_e2e import Runner
from gameplay_e2e import build_hit, item_hash, wstr, op_hash16
from local_qa import LocalServer
from p4_feature_completion_e2e import signed
from town_qa import normal_buy_sell, earned_enhance, upgrade_owned_skill
from check_client_formulas import verify


def assert_revived_bundle(body, owner, restored_hp):
    serial, field, container, count = struct.unpack_from("<IHHI", body)
    assert (serial, field, container) == (owner, 18230, 52878) and len(body) == 12 + 12 * count
    statuses = dict(struct.iter_unpack("<Id", body[12:]))
    assert len(statuses) == count
    hp, mp = statuses[item_hash("hp")], statuses[item_hash("mp")]
    assert math.isfinite(hp) and hp > 0 and int(hp) == restored_hp
    assert math.isfinite(mp) and mp >= 0
    return hp, mp


def check_death_revive(active_role, local_server, report, sector_index):
    if sector_index != 0:
        return
    targets = [
        npc
        for npc in active_role.current_spawns
        if npc[1] > 0
        and active_role.hostile(npc[5] or active_role.popids("Ep01Stage01", "Sector01").get(npc[2], ""))
    ]
    assert targets
    hostile = targets[0][1]
    death = False
    prev = None
    # Normal, modest NPC hits. No direct assignment of HP or a forced death notification.
    for j in range(300):
        active_role.g.send(0xA6B8, build_hit(active_role.serial, hostile, 35))
        body, frames = active_role.g.until(0xE776)
        serial, hp = struct.unpack_from("<IQ", body)
        assert serial == active_role.serial and (prev is None or hp < prev)
        prev = hp
        if hp == 0:
            if not any(o == 0xA00E for o, _ in frames):
                active_role.g.until(0xA00E)
            death = True
            break
    assert death
    b = wstr(active_role.name) + bytes([1, 0, 0])
    active_role.g.send(0xBF61, b)
    reply, _ = active_role.g.until(0x4B14)
    assert struct.unpack_from("<I", reply)[0] == 0
    hpbody, _ = active_role.g.until(0xE776)
    owner, restored_hp = struct.unpack_from("<IQ", hpbody)
    assert owner == active_role.serial and restored_hp > 0
    bundle, _ = active_role.g.until(8730)
    hp, mp = assert_revived_bundle(bundle, owner, restored_hp)
    report["published_revive_status"] = {"owner_matched": True, "hp": hp, "mp": mp}
    # An already living character's follow-up normal click must not consume an extra stone.
    active_role.g.send(0xBF61, b)
    active_role.g.drain()
    count = local_server.query(
        "SELECT COUNT(*) FROM solo_revive_history WHERE character_id=? AND source='RUN_ALLOWANCE'",
        (active_role.cid,),
    )[0][0]
    assert count == 1
    report["native_death_hp_mp_revive"] = True


def check_reward_replay(active_role, wallet, report):
    now = wallet()
    active_role.g.send(6941, struct.pack("<I", 1))
    active_role.g.until(op_hash16("dfaaf8a1f9b84f14172a64c8eb308760"))
    assert wallet() == now
    report["settlement_replay_did_not_double_credit"] = True


def check_tutorial_income(active_role, local_server, before, wallet, report):
    cash, bound, gold = wallet()
    earned = local_server.query(
        "SELECT cash,bound,gold FROM solo_clear_income WHERE character_id=?", (active_role.cid,)
    )
    assert len(earned) == 1
    ec, eb, eg = earned[0]
    assert cash - before[0] == ec and bound - before[1] == eb and eg > 0
    m = local_server.query(
        "SELECT kills,deaths,score,tier FROM solo_run_performance WHERE character_id=?", (active_role.cid,)
    )[0]
    assert m[0] > 0 and m[1] == 1 and m[2] > 0
    report["earned_wallet"] = {
        "cash": ec,
        "bound": eb,
        "gold": eg,
        "kills": m[0],
        "deaths": m[1],
        "score": m[2],
        "tier": m[3],
    }


def buy_earned_product(active_role, local_server, wallet, report):
    # Native self-purchase: the server must debit earned CASH and deposit one exact item into this role's storage.
    product, oid, price, ptype = local_server.query(
        "SELECT product_id,oid_product,price_point,product_type FROM cash_product WHERE on_shelf=1 AND is_cash_usable=1 AND product_type=1 AND usable_class=0 AND item_row_id>0 AND price_point>0 AND price_point<=? ORDER BY oid_product LIMIT 1",
        (wallet()[0],),
    )[0]
    cb = wallet()
    active_role.g.send(0xC30D, struct.pack("<I", oid) + wstr("") + struct.pack("<IQI", ptype, 0, price))
    b, _ = active_role.g.until(0x0591)
    assert struct.unpack_from("<I", b)[0] == 0
    assert (
        wallet()[0] == cb[0] - price
        and wallet()[1] == cb[1]
        and local_server.query(
            "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=? AND product_id=? AND status='STORED'",
            (active_role.cid, product),
        )[0][0]
        == 1
    )
    report["earned_cash_checkout"] = {
        "cost": price,
        "debited_once": True,
        "delivered_to_own_storage": True,
    }
    return cb, price


def rebind_native_skill(active_role, local_server, wallet, cb, price, report):
    # Normal native action: bind an actually learned skill (not a made-up skill hash) and observe its own acknowledgment.
    skill = local_server.query(
        "SELECT cs.skill_id FROM character_skill cs JOIN Skill i ON i.Id=cs.skill_id AND i.SkillType='ACTIVE' WHERE cs.character_id=? AND cs.level>0 ORDER BY cs.skill_id LIMIT 1",
        (active_role.cid,),
    )[0][0]
    signed(active_role.g, 0xFEDA, struct.pack("<I", 5) + wstr(skill) + struct.pack("<Hi", 0, 1))
    for _ in range(4):
        delta, _ = active_role.g.until(6267)
        if struct.unpack_from("<I", delta)[0] == 5:
            break
    else:
        raise AssertionError("no destination delta for the learned skill")
    upgrade_owned_skill(active_role, report)
    expected = local_server.query(
        "SELECT slot_order FROM character_skill WHERE character_id=? AND skill_id=?",
        (active_role.cid, skill),
    )
    assert expected == [(5,)]
    active_role.login()
    assert wallet()[0:2] == (cb[0] - price, cb[1]) and local_server.query(
        "SELECT slot_order FROM character_skill WHERE character_id=? AND skill_id=?",
        (active_role.cid, skill),
    ) == [(5,)]
    report["learned_skill_rebind_persists_on_reconnect"] = True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for k in ("jar", "db", "resource-root", "work-dir", "client-overlay"):
        parser.add_argument("--" + k, required=True)
    options = parser.parse_args()
    report = {"matching_actual_client_formulas": verify(Path(options.jar).resolve(), options.client_overlay)}
    with LocalServer(options.jar, options.db, options.resource_root, options.work_dir, register_fixtures=True) as local_server:
        active_role = Runner(local_server, 12)

        def wallet():
            return tuple(
                local_server.query(
                    "SELECT a.cash_point,a.bound_cash_point,ch.gold FROM game_character ch JOIN account a ON a.id=ch.account_id WHERE ch.id=?",
                    (active_role.cid,),
                )[0]
            )

        try:
            assert active_role.login() == (True, "Ep01Stage01")
            before = wallet()

            death_revive = lambda sector: check_death_revive(active_role, local_server, report, sector)

            replay_reward = lambda: check_reward_replay(active_role, wallet, report)

            active_role.after_claim = replay_reward
            active_role.dungeon("Ep01Stage01", True, death_revive)
            check_tutorial_income(active_role, local_server, before, wallet, report)
            active_role.equip(2)
            report["native_unequip_reequip"] = True
            normal_buy_sell(active_role, report)
            earned_enhance(active_role, report)
            cb, price = buy_earned_product(active_role, local_server, wallet, report)
            rebind_native_skill(active_role, local_server, wallet, cb, price, report)
            local_server.verify_log()
            report["zero_server_errors"] = True
        finally:
            active_role.close()
    print(json.dumps(report))
    (Path(options.work_dir) / "systems-result.json").write_text(json.dumps(report, indent=2) + "\n")


if __name__ == "__main__":
    main()
