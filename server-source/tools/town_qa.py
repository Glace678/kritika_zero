"""Ordinary, single-owner actions for the local, disposable town QA fixture. No production endpoints."""

import struct
from gameplay_e2e import item_hash, op_hash16, wstr


def owner_wallet(r):
    return tuple(
        r.s.query(
            "SELECT a.cash_point,a.bound_cash_point,ch.gold FROM game_character ch JOIN account a ON a.id=ch.account_id WHERE ch.id=?",
            (r.cid,),
        )[0]
    )


def normal_buy_sell(r, report):
    s = r.s

    def wallet():
        return owner_wallet(r)

    # Standard local starter merchant and stock mana potion. Read the native game's own CN offer.
    vendor = "Ep01VillageMerchant_Tanguri"
    item = "ep_1_manapotion_1"
    offer, unit = s.query(
        "SELECT CAST(si.Id AS INTEGER), CAST(si.Price_Gold AS INTEGER) FROM SellItem si JOIN FixedNpcInfo n ON n.Shop_row_id=si.Shop_row_id WHERE n.Id=? AND si.RowKind='GOODS' AND si.OutputItemId=? ORDER BY si.row_id LIMIT 1",
        (vendor, item),
    )[0]
    qty = lambda: sum(
        k[0]
        for k in s.query(
            "SELECT stack_count FROM character_inventory WHERE character_id=? AND item_id=? AND equipped=0",
            (r.cid, item),
        )
    )
    g0 = wallet()[2]
    q0 = qty()
    r.g.send(0x2878, struct.pack("<IHHI", item_hash(vendor), offer, 1, 0))
    b, _ = r.g.until(0x40DF)
    assert struct.unpack_from("<I", b)[0] == 0 and wallet()[2] == g0 - unit and qty() == q0 + 1
    tab, slot = s.query(
        "SELECT tab,slot_index FROM character_inventory WHERE character_id=? AND item_id=? AND equipped=0 ORDER BY id LIMIT 1",
        (r.cid, item),
    )[0]
    r.g.send(0xBE87, struct.pack("<IIII", item_hash(vendor), tab, slot, 1))
    b, _ = r.g.until(0x8A17)
    assert struct.unpack_from("<I", b)[0] == 0 and qty() == q0 and wallet()[2] == g0 - unit + 3
    report["native_gold_shop"] = {"buy": unit, "sell": 3, "quantity_conserved": True}


def owned_attack_power(active_role, frames):
    key = item_hash("attackpower")
    for op, body in reversed(frames):
        if op != 8730:
            continue
        serial, field, ass, n = struct.unpack_from("<IHHI", body)
        assert len(body) == 12 + 12 * n
        if serial == active_role.serial and (field, ass) == (18230, 52878):
            vals = dict(struct.iter_unpack("<Id", body[12:]))
            if key in vals:
                return vals[key]
    raise AssertionError("owned numeric AttackPower was not published")


def select_ordinary_weapon(active_role, local_server):
    # Unequip the original weapon through the game client, then pay with materials earned above.
    et, es, it, instance = local_server.query(
        "SELECT m.equip_tab,m.slot_index,m.inventory_tab,e.instance_id FROM character_equipment e JOIN equipment_slot_map m ON m.slot=e.slot WHERE e.character_id=? AND e.slot='MAIN_WEAPON' AND m.tab_index=0 AND m.enabled=1 LIMIT 1",
        (active_role.cid,),
    )[0]
    occupied = {
        q[0]
        for q in local_server.query(
            "SELECT slot_index FROM character_inventory WHERE character_id=? AND equipped=0 AND tab=0",
            (active_role.cid,),
        )
    }
    equip_slot = next(i for i in range(25) if i not in occupied)
    loc = wstr(et) + struct.pack("<H", es) + wstr(it) + struct.pack("<H", equip_slot)
    return loc, instance


def cycle_weapon_before_enhance(active_role, loc):
    active_role.g.send(43566, loc)
    b, _ = active_role.g.until(17932)
    assert struct.unpack_from("<I", b)[0] == 0
    active_role.g.send(50234, loc)
    b, original = active_role.g.until(52575)
    assert struct.unpack_from("<I", b)[0] == 0
    old_attack = owned_attack_power(active_role, original)
    active_role.g.send(43566, loc)
    b, _ = active_role.g.until(17932)
    assert struct.unpack_from("<I", b)[0] == 0
    return old_attack


def run_earned_enhance(active_role, local_server, wallet, instance):
    tab, slot, lv, old_e = local_server.query(
        "SELECT v.tab,v.slot_index,CAST(i.ItemLevel AS INTEGER),v.enhance_level FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id WHERE v.character_id=? AND v.id=?",
        (active_role.cid, instance),
    )[0]
    stone = "Event_Bind_EnhanceStone"
    stone_slot, stock = local_server.query(
        "SELECT slot_index,stack_count FROM character_inventory WHERE character_id=? AND item_id=? AND equipped=0",
        (active_role.cid, stone),
    )[0]
    eng = (
        struct.pack("<IIHHIiiiB", tab, slot, op_hash16("RuneIndexes"), 14652, 0, stone_slot, -1, -1, 0)
        + wstr(stone)
        + bytes([0])
    )
    g0 = wallet()[2]
    active_role.g.send(0xE61E, eng)
    b, _ = active_role.g.until(0x18AE)
    assert struct.unpack_from("<I", b)[0] == 0
    e = local_server.query(
        "SELECT enhance_level FROM character_inventory WHERE id=? AND character_id=?", (instance, active_role.cid)
    )[0][0]
    assert e == old_e + 1 and wallet()[2] == g0 - (10 + 2 * lv + 5 * old_e * old_e)
    assert (
        sum(
            q[0]
            for q in local_server.query(
                "SELECT stack_count FROM character_inventory WHERE character_id=? AND item_id=?",
                (active_role.cid, stone),
            )
        )
        == stock - 1
    )
    return old_e, e, g0


def earned_enhance(active_role, report):
    local_server = active_role.s

    def wallet():
        return owner_wallet(active_role)

    loc, instance = select_ordinary_weapon(active_role, local_server)
    old_attack = cycle_weapon_before_enhance(active_role, loc)
    old_e, e, g0 = run_earned_enhance(active_role, local_server, wallet, instance)
    active_role.g.send(50234, loc)
    b, eq = active_role.g.until(52575)
    assert struct.unpack_from("<I", b)[0] == 0
    new_attack = owned_attack_power(active_role, eq)
    assert new_attack > old_attack, (
        "enhancement did not change the real equipped attack",
        old_attack,
        new_attack,
    )
    report["earned_enhancement"] = {
        "same_instance": True,
        "old_level": old_e,
        "new_level": e,
        "gold_fee": g0 - wallet()[2],
        "stone_cost": 1,
        "actor_status_delta": True,
        "equipped_attack_before": old_attack,
        "equipped_attack_after": new_attack,
    }


def upgrade_owned_skill(r, report):
    s = r.s

    def wallet():
        return owner_wallet(r)

    old = s.query(
        "SELECT level FROM character_skill WHERE character_id=? AND skill_id='ImpactSmash'", (r.cid,)
    )[0][0]
    r.g.send(63728, struct.pack("<I", item_hash("ImpactSmash")))
    learn, _ = r.g.until(16799)
    assert struct.unpack_from("<I", learn)[0] == 0 and s.query(
        "SELECT level FROM character_skill WHERE character_id=? AND skill_id='ImpactSmash'", (r.cid,)
    ) == [(old + 1,)]
    report["existing_skill_native_upgrade"] = True
