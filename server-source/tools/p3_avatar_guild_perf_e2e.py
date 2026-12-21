"""Phase 3, Track 4: read-only seed, unique loopback ports, fresh test-only WAL per run."""

import argparse
import json
import sqlite3
import struct
import time
from pathlib import Path
from benchmark_server import summary
from concurrency_e2e import Runner
from gameplay_e2e import build_hit, parse_spawn_npcs, item_hash
from local_qa import LocalServer, fixture_name, new_role, rss_kib, select_role, village
from track4_promotion_and_perf_e2e import first_sector


def benchmark(s, rounds=40, hits=5):
    """First-sector handshake ends at the matching 0x15F7: no quiet/drain time included."""
    assert rounds >= 30 and rounds * hits >= 200
    catalog = type("Catalog", (), {"s": s})()
    permitted = {
        idx
        for idx, npc in Runner.popids(catalog, "Ep01Stage01", "Sector01").items()
        if Runner.hostile(catalog, npc)
    }
    timing, loading, rss = [], [], []
    for n in range(rounds):
        account, name = "qa_p3_t4_benchmark_" + str(n), fixture_name(4011 + n)
        new_role(s, account, name)
        g, _ = s.login(account)
        try:
            burst = select_role(g, name)
            first, stage = village(g)
            assert first and stage == "Ep01Stage01", (first, stage)
            frames, ms = first_sector(g, stage, True)
            loading.append(ms)
            owner = next(
                struct.unpack_from("<I", body, 4)[0]
                for op, body in reversed(burst + frames)
                if op == 0x1DD9
            )
            live = [
                x
                for x in parse_spawn_npcs(frames)
                if x[0] == "pop" and x[2] in permitted and x[3] > hits and x[1] > 0
            ]
            assert len(live) >= hits, ("Not enough distinct live hostiles", len(live))
            for i in range(hits):
                victim = live[i][1]
                start = time.perf_counter_ns()
                g.send(0xA6B8, build_hit(victim, owner, 1))
                b, _ = g.until(0xE776, timeout=10)
                elapsed = (time.perf_counter_ns() - start) / 1e6
                assert struct.unpack_from("<I", b)[0] == victim
                timing.append(elapsed)
            rss.append(rss_kib(s.proc.pid))
        finally:
            g.close()
    return {
        "handshake": summary(loading),
        "hit": summary(timing),
        "jvm_rss_kib_last": rss[-1],
        "jvm_rss_kib_peak_sample": max(rss),
        "clients": 1,
        "rounds": rounds,
    }


def purchase_initial_avatar(local_server, active_role, cid, scalar, answer, wear, set_visible, wstr):
    assert active_role.login() == (True, "Ep01Stage01")
    active_role.dungeon("Ep01Stage01", True)
    earned = local_server.query("SELECT cash,bound,gold FROM solo_clear_income WHERE character_id=?", (cid,))
    assert len(earned) == 1 and earned[0][0] > 0
    active_role.login()
    acct = scalar("SELECT account_id FROM game_character WHERE id=?", (cid,))
    before = scalar("SELECT cash_point+bound_cash_point FROM account WHERE id=?", (acct,))
    rows = local_server.query(
        """SELECT c.oid_product,c.product_type,c.product_id,i.Id,c.price_point,i.EquipInfo_EquipPart,i.Grade,i.EquipInfo_MaxDurability
          FROM solo_track3_catalog_v1 c JOIN ItemInfo i ON i.row_id=c.item_row_id JOIN ClassInfo cl ON cl.ClassType='27'
          WHERE c.on_shelf=1 AND c.is_cash_usable=1 AND c.usable_class=0 AND c.product_type=1 AND c.item_count=1 AND i.Dyeable='true'
          AND i.Grade<>'RARE' AND i.EquipInfo_EquipPart IN ('UPPER','LOWER','HAND','FOOT','HEAD') AND i.EquipInfo_Status_key IS NOT NULL
          AND instr('|'||cl.EquipCategories||'|','|'||i.EquipInfo_EquipCategory||'|')>0 AND c.price_point>0 AND c.price_point<=?
          ORDER BY c.price_point,c.oid_product LIMIT 1""",
        (before,),
    )
    assert rows, ("No affordable class-compatible dyeable product", before)
    oid, ptype, product, item, price, part, grade, dur = rows[0]
    slot = {"UPPER": 4, "LOWER": 7, "HAND": 3, "FOOT": 6, "HEAD": 1}[part]
    answer(0xC30D, struct.pack("<I", oid) + wstr("") + struct.pack("<IQI", ptype, 0, price), 0x0591)
    assert (
        scalar("SELECT cash_point+bound_cash_point FROM account WHERE id=?", (acct,))
        == before - price
    )
    order = scalar(
        "SELECT id FROM character_cash_storage WHERE character_id=? AND product_id=? AND status='STORED'",
        (cid, product),
    )
    answer(0xB9DC, struct.pack("<QI", order, 1), 35415)
    inv, bs, actualgrade, actualdur = local_server.query(
        "SELECT id,slot_index,grade,durability FROM character_inventory WHERE character_id=? AND item_id=? AND tab=4 AND equipped=0",
        (cid, item),
    )[0]
    assert actualgrade == grade and float(actualdur) == float(dur)
    wear("AVATAR", slot, "AVATAR_TAB", bs)
    assert local_server.query(
        "SELECT instance,visible FROM p3_worn WHERE character_id=? AND tab=1 AND slot=?", (cid, slot)
    ) == [(inv, 1)]
    set_visible(1, slot, 0)
    assert scalar("SELECT visible FROM p3_worn WHERE instance=?", (inv,)) == 0
    return earned, acct, price, item, slot, inv, bs


def pay_for_palette(scalar, setup, tint, set_visible, acct, slot, inv):
    # Purchased dye points are covered by the existing service; isolate exactly one basic palette purchase here.
    price_d = int(
        scalar("SELECT RequiredDyePoint FROM AvatarDyePaletteInfo WHERE IsNormal='true' LIMIT 1")
    )
    setup(
        "INSERT INTO account_dye_point VALUES(?,?) ON CONFLICT(account_id) DO UPDATE SET points=excluded.points",
        (acct, price_d),
    )
    tint(1, slot, 0, 1)
    assert scalar("SELECT color FROM p3_dye WHERE instance=? AND channel=0", (inv,)) == 1
    tint(1, slot, 0, 1)
    assert scalar("SELECT points FROM account_dye_point WHERE account_id=?", (acct,)) == 0
    set_visible(1, slot, 1)


def open_and_equip_pet(local_server, cid, scalar, setup, answer, wear, listtag, wstr):
    # Seed the real deterministic input box only. Opening and receipt of its catalog-defined pet are native.
    box = "CN_Growth_PetPresentBox_01_Bind"
    row, grade, dur = local_server.query(
        "SELECT row_id,Grade,EquipInfo_MaxDurability FROM ItemInfo WHERE Id=? AND UsableInfo_UseEffect='OPEN_ITEMPACKAGE' ORDER BY row_id LIMIT 1",
        (box,),
    )[0]
    used = {
        x[0]
        for x in local_server.query(
            "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=1 AND equipped=0",
            (cid,),
        )
    }
    bag = next(i for i in range(12) if i not in used)
    setup(
        """INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab)
             VALUES(?,?,?,?,0,?,?,?,coalesce(?,100),1,0,1)""",
        (
            cid,
            bag + 1,
            bag,
            scalar("SELECT max(item_serial)+1 FROM character_inventory"),
            box,
            row,
            grade,
            dur,
        ),
    )
    answer(
        45342,
        wstr(box)
        + wstr("")
        + listtag("SelectItemIds", 52878, 0)
        + struct.pack("<IIHB", 1, 1, bag, 0),
        59175,
    )
    pets = local_server.query(
        "SELECT ci.item_id,ci.slot_index FROM character_inventory ci JOIN ItemInfo i ON i.row_id=ci.item_row_id WHERE ci.character_id=? AND ci.tab=6 AND ci.equipped=0 AND i.EquipInfo_EquipPart='PET'",
        (cid,),
    )
    assert len(pets) == 1 and not local_server.query(
        "SELECT id FROM character_inventory WHERE character_id=? AND item_id=?", (cid, box)
    )
    pid, petbag = pets[0]
    wear("PET", 0, "PET_TAB", petbag)
    assert scalar("SELECT count(*) FROM p3_worn WHERE character_id=? AND tab=3", (cid,)) == 1
    return pid, petbag


def create_guild_and_verify_attendance(local_server, active_role, cid, scalar, setup, answer, wstr):
    # Start at a real admissible guild level with the catalog creation fee. Do not simulate a guild packet.
    active_role.close()
    minlv = int(scalar("SELECT value FROM guild_rule WHERE key='GuildCreatableLevel'"))
    fee = int(scalar("SELECT value FROM guild_rule WHERE key='CostToCreateGuild'"))
    setup(
        "UPDATE game_character SET level=max(level,?), gold=max(gold,?) WHERE id=?",
        (minlv, fee, cid),
    )
    active_role.g = None
    active_role.login()
    novice = local_server.query(
        "SELECT g.guild_id FROM guild_member m JOIN game_guild g ON g.id=m.guild_id AND g.novice=1 WHERE m.character_id=?",
        (cid,),
    )
    if novice:
        from gameplay_e2e import read_wstr

        active_role.g.send(58391, wstr(novice[0][0]))
        b, _ = active_role.g.until(10664)
        _, off = read_wstr(b)
        assert struct.unpack_from("<I", b, off)[0] == 0, "Native novice guild leave failed"
    guild = "本地公会" + str(cid)
    answer(4224, wstr(guild) + wstr(""), 10184)
    answer(42501, b"", 21060)
    gid = scalar("SELECT id FROM game_guild WHERE guild_id=? AND novice=0", (guild,))
    active_role.g.drain()  # isolate the explicit query from the create/info broadcasts
    active_role.g.send(0x2AC8, wstr(active_role.name) + bytes([0]))
    floating, _ = active_role.g.until(32185)
    assert wstr(guild) in floating and wstr(active_role.name) in floating
    # Close to a real threshold, then earn the remainder through once-per-day login credit on a new connection.
    target = scalar("SELECT threshold FROM p3_guild_level WHERE level=2")
    setup(
        "INSERT INTO p3_guild_xp(gid,xp) VALUES(?,?) ON CONFLICT(gid) DO UPDATE SET xp=excluded.xp",
        (gid, target - 1),
    )
    setup("DELETE FROM p3_guild_attendance WHERE cid=?", (cid,))
    active_role.login()
    assert scalar("SELECT level FROM game_guild WHERE id=?", (gid,)) >= 2
    xp = scalar("SELECT xp FROM p3_guild_xp WHERE gid=?", (gid,))
    active_role.login()
    assert scalar("SELECT xp FROM p3_guild_xp WHERE gid=?", (gid,)) == xp
    assert scalar("SELECT COUNT(*) FROM guild_member WHERE guild_id=?", (gid,)) == 1


def capture_rendered_appearance(
    local_server, active_role, scalar, item, pid, slot, wstr, ET, os, subprocess, find_java, SER,
):
    # Login select-role sends actual equipment groups and scene rendering, not the old BASIC-only template.
    active_role.close()
    active_role.g, listed = local_server.login(active_role.acct)
    selected = listed + select_role(active_role.g, active_role.name)
    first, stage = village(active_role.g)
    rendered, _ = first_sector(active_role.g, "Ep01Stage01", False)
    selected += rendered
    assert any(
        op == 48117 and wstr(item) not in b and struct.pack("<I", item_hash(item)) in b
        for op, b in selected
    )
    assert any(op == 7641 and wstr(item) in b and wstr(pid) in b for op, b in selected)
    evidence = local_server.work / "p3-captured"
    evidence.mkdir(exist_ok=True)
    for op, file in [(48117, "groups.bin"), (7641, "scene.bin"), (21060, "guild.bin")]:
        raw = next(b for code, b in reversed(selected) if code == op)
        (evidence / file).write_bytes(raw)
    petinfo = scalar(
        "SELECT EquipInfo_PetInfoId FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1", (pid,)
    )
    passive = scalar("SELECT skill FROM p3_guild_rule WHERE id=1")
    colors = ET.parse(local_server.root / "Common/Database/Item/AvatarDyeColorInfo.xml").findall(
        ".//ColorInfoList/item"
    )
    rgba = next(
        v.find("value").get("value").strip("()").split(",")
        for v in colors
        if v.find("key").get("value") == "1"
    )
    cp = os.pathsep.join(map(str, [local_server.jar, *sorted((SER / "app/lib").glob("*.jar"))]))
    subprocess.run(
        [
            find_java(),
            "-cp",
            cp,
            "org.jfzr.feature.AppearanceWireCheck",
            str(evidence),
            str(slot),
            item,
            pid,
            petinfo,
            passive,
            *[x.strip() for x in rgba],
        ],
        check=True,
        timeout=25,
    )
    return selected


def verify_catalog_stat_deltas(local_server, cid, selected, wear, pid, petbag, item, slot, bs):
    def panel(frames):
        rows = {}
        for op, b in frames:
            if op != 8730 or len(b) < 12:
                continue
            _, field, tag, n = struct.unpack_from("<IHHI", b)
            if field != 18230 or tag != 52878 or len(b) != 12 + 12 * n:
                continue
            for k, v in struct.iter_unpack("<Id", b[12:]):
                rows[k] = v
        return rows

    def key(stat):
        n = 0
        for ch in stat.lower():
            n = (n * 65599 + ord(ch)) & 0xFFFFFFFF
        return n

    b0 = panel(selected)
    petrows = wear("PET", 0, "PET_TAB", petbag, False)
    avatarrows = wear("AVATAR", slot, "AVATAR_TAB", bs, False)
    p1 = panel(petrows)
    p2 = panel(avatarrows)
    for iid, left, right in ((pid, b0, p1), (item, p1, p2)):
        k, v = local_server.query(
            "SELECT EquipInfo_Status_key,EquipInfo_Status_value FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1",
            (iid,),
        )[0]
        for field, expected in zip(k.split("|"), v.split("|")):
            assert abs((left[key(field)] - right[key(field)]) - float(expected)) < 1e-5, (
                iid,
                field,
                left.get(key(field)),
                right.get(key(field)),
                expected,
            )
    assert not local_server.query("SELECT instance FROM p3_worn WHERE character_id=?", (cid,))


def features(local_server):
    from gameplay_e2e import wstr, op_hash16, find_java, SER
    import subprocess, os, xml.etree.ElementTree as ET

    active_role = Runner(local_server, 4220)
    cid = active_role.cid
    assert local_server.seed != local_server.db and local_server.db.name == "test-only.db"

    def setup(sql, args=()):
        # Test fixture only. Real network operations below never write via a test backdoor.
        with sqlite3.connect(local_server.db, timeout=20) as c:
            c.execute("BEGIN IMMEDIATE")
            c.execute(sql, args)

    def scalar(sql, args=()):
        return local_server.query(sql, args)[0][0]

    def answer(op, body, reply):
        active_role.g.send(op, body)
        b, frames = active_role.g.until(reply, timeout=45)
        assert struct.unpack_from("<I", b)[0] == 0, (hex(op), b[:8].hex())
        return frames

    def wear(tab, slot, bag, bag_slot, equip=True):
        body = wstr(tab) + struct.pack("<H", slot) + wstr(bag) + struct.pack("<H", bag_slot)
        return answer(
            50234 if equip else 43566,
            body,
            52575 if equip else 17932,
        )

    def listtag(key, tag, count):
        return struct.pack("<HHI", op_hash16(key), tag, count)

    def set_visible(tab, slot, value):
        body = (
            listtag("VisibleInfos", 52878, 1)
            + struct.pack("<i", tab)
            + listtag("item_second_0", 52878, 1)
            + struct.pack("<iB", slot, value)
        )
        active_role.g.send(0x3F91, body)
        active_role.g.until(16326)

    def tint(tab, slot, channel, color):
        body = (
            listtag("DyeAvatarInfos", 14652, 1)
            + struct.pack(
                "<HHIi", op_hash16("item_0"), op_hash16("7ce804c3ad055c82c36ff80e34bab0c5"), tab, slot
            )
            + listtag("DyeChannelInfos", 52878, 1)
            + struct.pack("<ii", channel, color)
        )
        return answer(0xB566, body, 0xE237)

    try:
        earned, acct, price, item, slot, inv, bs = purchase_initial_avatar(
            local_server, active_role, cid, scalar, answer, wear, set_visible, wstr
        )
        pay_for_palette(scalar, setup, tint, set_visible, acct, slot, inv)
        pid, petbag = open_and_equip_pet(local_server, cid, scalar, setup, answer, wear, listtag, wstr)
        create_guild_and_verify_attendance(local_server, active_role, cid, scalar, setup, answer, wstr)
        selected = capture_rendered_appearance(
            local_server, active_role, scalar, item, pid, slot, wstr, ET, os, subprocess, find_java, SER
        )
        verify_catalog_stat_deltas(local_server, cid, selected, wear, pid, petbag, item, slot, bs)
        return {
            "earned_cash": earned[0][0],
            "checkout_cost": price,
            "avatar_instance_persisted": True,
            "visibility_dye_replay": True,
            "native_pet_box_open_equip_recall": True,
            "guild_members": 1,
            "guild_level": 2,
            "relogin_rendered_inventory_and_scene": True,
            "guild_queries_A605_2AC8": True,
            "avatar_pet_panel_delta_matches_catalog": True,
        }
    finally:
        active_role.close()


def main():
    p = argparse.ArgumentParser(description=__doc__)
    for k in ("jar", "db", "resource-root", "work-dir"):
        p.add_argument("--" + k, required=True)
    p.add_argument(
        "--benchmark-only",
        action="store_true",
        help="Identical measurement path for baseline and candidate",
    )
    p.add_argument(
        "--features-only", action="store_true", help="Diagnostic functional mode, excluding timing"
    )
    p.add_argument(
        "--baseline-report",
        type=Path,
        help="Paired output using identical sample counts and measurement path",
    )
    p.add_argument(
        "--require-targets",
        action="store_true",
        help="Require >60%% P50 handshake improvement and no hit P99 regression against --baseline-report",
    )
    a = p.parse_args()
    if a.require_targets and (a.baseline_report is None or a.features_only):
        p.error("--require-targets needs paired timing input")
    with LocalServer(a.jar, a.db, a.resource_root, a.work_dir) as s:
        report = {} if a.features_only else benchmark(s)
        if not a.features_only and a.baseline_report:
            base = json.loads(a.baseline_report.read_text())
            assert (
                base["handshake"]["n"] == report["handshake"]["n"]
                and base["hit"]["n"] == report["hit"]["n"]
            )
            pct = 100 * (1 - report["handshake"]["p50_ms"] / base["handshake"]["p50_ms"])
            report["comparison"] = {
                "handshake_p50_improvement_percent": round(pct, 3),
                "target_60pct": pct > 60,
                "no_hit_p99_regression": report["hit"]["p99_ms"] <= base["hit"]["p99_ms"],
            }
        if not a.features_only:
            (Path(a.work_dir) / "timings.json").write_text(json.dumps(report, indent=2) + "\n")
        if not a.benchmark_only:
            report["features"] = features(s)
            import subprocess, os
            from gameplay_e2e import find_java, SER

            cp = os.pathsep.join(
                map(str, [Path(a.jar).resolve(), *sorted((SER / "app/lib").glob("*.jar"))])
            )
            subprocess.run(
                [
                    find_java(),
                    "-cp",
                    cp,
                    "org.jfzr.feature.ReadLeaseCheck",
                    str(Path(a.work_dir) / "p3-lease-check.db"),
                ],
                check=True,
                timeout=35,
            )
            report["closed_statements_connections"] = True
        s.verify_log()
        print(json.dumps({**report, "zero_server_errors": True}, indent=2), flush=True)
        if a.require_targets:
            assert (
                report["comparison"]["target_60pct"] and report["comparison"]["no_hit_p99_regression"]
            ), "Paired performance target missed"


if __name__ == "__main__":
    main()
