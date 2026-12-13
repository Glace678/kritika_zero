"""Loopback-only P4 feature regression with disposable clones, not a Windows client acceptance."""

import argparse
import base64
import json
import lzma
import os
import shutil
import sqlite3
import struct
import subprocess
import time
from pathlib import Path

from gameplay_e2e import Peer, ROOT, SER, find_java, narrow, op_hash16, read_wstr, wstr
from local_qa import LocalServer, fixture_name, new_role, select_role

FILTERS = [{"id": lzma.FILTER_LZMA1, "dict_size": 16384, "lc": 3, "lp": 0, "pb": 2}]
STONE = "Event_Bind_EnhanceStone"
QUERIES = {
    0xA135: (narrow("zh-CN"), 0xCD04),
    0x2F1A: (b"", 0x8515),
    0x7C2A: (b"\x01", 0xC2CC),
    0xD84B: (b"", 0xC6F4),
    0xA6B6: (b"", 0x07F6),
    0x2427: (b"", 0x5D87),
    0x1803: (b"", 0x54EF),
    0xADD9: (struct.pack("<I", 0), 0x3FD1),
    0xCEA8: (b"", 0x9F7A),
}


def signed(peer, opcode, payload=b"", *, valid=True):
    # This sender is reached only from the locally launched QA sockets.
    frame = struct.pack("<HHH", 9 + len(payload), 0x55E0, opcode) + payload + bytes([peer.seq & 255])
    peer.seq += 1
    residue = 0
    for value in frame:
        residue ^= value << 8
        for _ in range(8):
            residue = ((residue << 1) ^ (0x8005 if residue & 0x8000 else 0)) & 65535
    frame += struct.pack(">H", residue if valid else residue ^ 1)
    peer.sock.sendall(peer.enc.apply(frame))


def request(peer, opcode, reply, payload=b""):
    signed(peer, opcode, payload)
    return peer.until(reply, timeout=25)[0]


def silent(peer, opcode, forbidden, payload=b"", *, valid=True):
    signed(peer, opcode, payload, valid=valid)
    assert forbidden not in {op for op, _ in peer.drain()}


def scalar(server, sql, args=()):
    rows = server.query(sql, args)
    assert len(rows) == 1 and len(rows[0]) == 1, sql
    return rows[0][0]


def setup(server, statements):
    assert server.db.name == "test-only.db" and not server.db.is_symlink()
    with sqlite3.connect(server.db, timeout=20) as c:
        c.execute("BEGIN IMMEDIATE")
        for sql, args in statements:
            c.execute(sql, args)


def list_tag(label, count):
    return struct.pack("<HHI", op_hash16(label), 52878, count)


def wardrobe(label):
    body = list_tag(label, 2)
    for t in (1, 2):
        body += struct.pack("<i", t) + list_tag("item_second_" + str(t - 1), 15)
        for s in range(15):
            body += struct.pack("<iB", s, (s + t) % 2)
    assert len(body) == 182
    return body


def select(server, account, name):
    peer, listed = server.login(account)
    try:
        frames = select_role(peer, name)
        return peer, listed, frames
    except BaseException:
        peer.close()
        raise


def decode_option(data):
    owner, size = struct.unpack_from("<QH", data)
    assert size >= 2 and len(data) == size + 15 and data[9 + size] == 0
    packed, clen, rlen = data[10 : 9 + size].decode("ascii").split("|")
    compressed = base64.b64decode(packed, validate=True)
    assert int(clen) == len(compressed)
    decoder = lzma.LZMADecompressor(format=lzma.FORMAT_RAW, filters=FILTERS)
    raw = decoder.decompress(compressed, max_length=int(rlen))
    assert len(raw) == int(rlen)
    return owner, json.loads(raw.decode("utf-16le"))


def gateway_option(server, account):
    peer = Peer(server.ports[1], *server.ciphers, stage=1)
    try:
        peer.send(
            0x712B, wstr(account) + wstr("") + narrow("") + b"\0\0" + narrow(""), with_trailer=False
        )
        _, batch1 = peer.until(0x57B6)
        peer.send(0xF707)
        _, batch2 = peer.until(0x7E0B)
        return decode_option(next(body for code, body in batch1 + batch2 if code == 0x0867))
    finally:
        peer.close()


def assert_replayed(frames, opcode, signature):
    assert any(code == opcode and signature in data for code, data in frames), hex(opcode)


def expected_mail(server, owner):
    return server.query(
        """SELECT id,gold,quantity FROM track2_mail
                           WHERE owner=? AND milestone=3""",
        (owner,),
    )[0]


def occupy_bag(server, character):
    tab, scope = server.query(
        """SELECT m.tab_value,m.scope FROM ItemInfo i
      JOIN inventory_tab_map m ON i.InventoryTab=m.code WHERE i.Id=? ORDER BY i.row_id LIMIT 1""",
        (STONE,),
    )[0]
    row, iid, grade = server.query(
        """SELECT i.row_id,i.Id,i.Grade FROM ItemInfo i
      JOIN inventory_tab_map m ON i.InventoryTab=m.code WHERE m.tab_value=? AND i.Id<>?
      AND i.Id IS NOT NULL AND i.Id<>'' AND i.Grade IS NOT NULL ORDER BY i.row_id LIMIT 1""",
        (tab, STONE),
    )[0]
    assert scope == "ROLE"
    assert not server.query(
        "SELECT 1 FROM character_inventory WHERE character_id=? AND item_id=?", (character, STONE)
    )
    occupied = {
        slot
        for (slot,) in server.query(
            "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0",
            (character, tab),
        )
    }
    inserted = [i for i in range(56) if i not in occupied]
    setup(
        server,
        [
            (
                """INSERT INTO character_inventory
      (character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab)
      VALUES(?,?,?,(SELECT coalesce(max(item_serial),0)+1 FROM character_inventory),0,?,?,?,0,1,0,?)""",
                (character, op_hash16("item_" + str(slot)), slot, iid, row, grade, tab),
            )
            for slot in inserted
        ],
    )
    return tab, inserted


def compile_helper(server):
    javac = Path(find_java()).parent / ("javac.exe" if os.name == "nt" else "javac")
    if not javac.is_file():
        env_jh = os.environ.get("JAVA_HOME")
        if env_jh:
            cand = Path(env_jh) / "bin" / ("javac.exe" if os.name == "nt" else "javac")
            if cand.is_file():
                javac = cand
    if not javac.is_file():
        found = shutil.which("javac")
        if found:
            javac = Path(found)
    if not javac.is_file():
        raise ValueError("JDK includes javac; set JAVA_HOME")
    classes = server.work / "test-classes"
    classes.mkdir()
    args = [server.jar, *sorted((SER / "app/lib").glob("*.jar"))]
    library = os.pathsep.join(map(str, args))
    subprocess.run(
        [
            str(javac),
            "-J-Xms256m",
            "-J-Xmx768m",
            "--release",
            "21",
            "-encoding",
            "UTF-8",
            "-cp",
            library,
            "-d",
            str(classes),
            str(ROOT / "src/test/java/Phase4LocalChecks.java"),
        ],
        check=True,
        timeout=30,
    )
    return [
        find_java(),
        "-Xms256m",
        "-Xmx768m",
        "--enable-native-access=ALL-UNNAMED",
        "-cp",
        str(classes) + os.pathsep + library,
        "Phase4LocalChecks",
    ]


def level_state(helper, server, character, method, title=""):
    return (
        subprocess.check_output(
            [*helper, method, str(server.db), str(server.root), str(character), title],
            timeout=25,
            text=True,
        )
        .strip()
        .splitlines()[-1]
    )


def verify_title(server, helper, a, ga, b, gb):
    title = "TitleA_1_5"
    setup(
        server,
        [
            (
                """INSERT INTO character_quest_title(character_id,title_id,source_quest)
                      SELECT ?,title_id,'p4-local-fixture' FROM quest_title_definition WHERE title_id=?""",
                (a, title),
            )
        ],
    )
    display = wstr(title) + struct.pack("<I", 0)
    # Native list is tied to owned approved entries, not the whole catalog.
    assert wstr(title) in request(ga, 0x0641, 0x23B5)
    gb.drain()
    silent(gb, 0x746B, 0x1500, display)
    assert not server.query("SELECT slot FROM p4_selected_title WHERE character_id=?", (b,))
    before = float(level_state(helper, server, a, "calc", "DamagePlusRate"))
    code = request(ga, 0x746B, 0x1500, display)
    assert wstr(title) in code
    assert server.query(
        """SELECT s.slot,t.title_id FROM p4_selected_title s JOIN character_quest_title t ON t.oid=s.oid
                           WHERE s.character_id=?""",
        (a,),
    ) == [(0, title)]
    after = float(level_state(helper, server, a, "calc", "DamagePlusRate"))
    assert abs(after - before - 0.008) < 1e-6, (before, after)
    request(ga, 0x746B, 0x1500, wstr("") + struct.pack("<I", 0))
    assert float(level_state(helper, server, a, "calc", "DamagePlusRate")) == before
    request(ga, 0x746B, 0x1500, display)
    return title


def seed_role_pair(server):
    accounts = ("p4_local_fixture_a", "p4_local_fixture_b")
    names = (fixture_name(4901), fixture_name(4902))
    a, b = (new_role(server, login, name) for login, name in zip(accounts, names))
    # Supply one valid inventory command if a starter class has only equipped gear.
    setup(
        server,
        [
            ("UPDATE game_character SET level=3 WHERE id=?", (a,)),
            (
                """INSERT INTO character_inventory
            (character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,
             stack_count,equipped,tab)
            SELECT ?,?,10,(SELECT coalesce(max(item_serial),0)+1 FROM character_inventory),0,
                i.Id,i.row_id,i.Grade,0,1,0,m.tab_value
            FROM ItemInfo i JOIN inventory_tab_map m ON i.InventoryTab=m.code
            WHERE i.Id IS NOT NULL AND i.Id<>'' AND i.Grade IS NOT NULL AND m.tab_value=1
                AND NOT EXISTS(SELECT 1 FROM character_inventory WHERE character_id=? AND equipped=0 AND tab=1)
            ORDER BY i.row_id LIMIT 1""",
                (a, op_hash16("item_10"), a),
            ),
        ],
    )
    account_a, account_b = (
        scalar(server, "SELECT account_id FROM game_character WHERE id=?", (owner,)) for owner in (a, b)
    )
    _, old_option = gateway_option(server, accounts[1])
    return accounts, names, a, b, account_a, account_b, old_option


def apply_wardrobe_choice(server, ga, a, b, avatar):
    reply = request(ga, 0x3F91, 0x3FC6, avatar)
    render = wardrobe("VisibleAvatar")
    assert (
        render in reply
        and scalar(server, "SELECT count(*) FROM p4_avatar_visibility WHERE character_id=?", (a,))
        == 30
    )
    hidden = struct.pack("<HHIiB", op_hash16("HiddenEquipments"), 52878, 1, 16, 1)
    selection = struct.pack("<H", op_hash16("ShownHiddenEquipments")) + hidden[2:]
    assert hidden in request(ga, 0x78A0, 0x3D6C, selection)
    assert server.query(
        "SELECT selector,hidden FROM p4_hidden_equipment WHERE character_id=?", (a,)
    ) == [(16, 1)]
    assert not server.query("SELECT selector FROM p4_hidden_equipment WHERE character_id=?", (b,))
    return render, hidden


def assign_two_role_slots(server, ga, a):
    skill = scalar(
        server,
        """SELECT cs.skill_id FROM character_skill cs JOIN Skill i
            ON i.Id=cs.skill_id AND i.SkillType='ACTIVE' WHERE cs.character_id=? AND cs.level>0 ORDER BY cs.skill_id LIMIT 1""",
        (a,),
    )
    item = scalar(
        server,
        """SELECT item_id FROM character_inventory
            WHERE character_id=? AND equipped=0 AND tab=1 ORDER BY id LIMIT 1""",
        (a,),
    )
    for slot, command, kind, expected in [(7, skill, 1, "SKILL"), (8, item, 0, "ITEM")]:
        payload = struct.pack("<I", slot) + wstr(command) + struct.pack("<Hi", 0, kind)
        signed(ga, 0xFEDA, payload)
        # Moving a skill can publish the vacated slot before the requested destination.
        for _ in range(4):
            reply, _ = ga.until(0x187B, timeout=10)
            if struct.unpack_from("<I", reply)[0] == slot:
                assert wstr(expected) + wstr(command) in reply
                break
        else:
            raise AssertionError("No destination quickslot delta")
    return skill, item


def read_growth_message(ga, server, a):
    mailbox = request(ga, 0xF150, 0x95D3)
    message, coins, items = expected_mail(server, a)
    assert struct.unpack_from("<I", mailbox)[0] == 0 and struct.pack("<Q", message) in mailbox
    letter = request(ga, 0x9CCC, 0xCB66, struct.pack("<Q", message))
    assert struct.unpack_from("<I", letter)[0] == 0 and struct.pack("<Q", message) in letter
    assert scalar(server, "SELECT is_read FROM track2_mail WHERE id=?", (message,)) == 1
    return message, coins, items


def assert_growth_inventory(server, a, coins, before, wallet, items):
    assert wallet() == before + coins
    assert (
        scalar(
            server,
            "SELECT sum(stack_count) FROM character_inventory WHERE character_id=? AND item_id=?",
            (a, STONE),
        )
        == items
    )


def check_replayed_loadout(server, accounts, names, a, title, render, hidden, skill, item):
    after, who_list, role_frames = select(server, accounts[0], names[0])
    try:
        assert_replayed(role_frames, 0x1F42, wstr(title))
        assert_replayed(role_frames, 0x3FC6, render)
        assert_replayed(role_frames, 0x3D6C, hidden)
        # The original role-load quickslot table, not just persistence inspected in SQL.
        assert_replayed(role_frames, 0xE4B9, wstr("SKILL") + wstr(skill))
        assert_replayed(role_frames, 0xE4B9, wstr("ITEM") + wstr(item))
        assert (
            scalar(
                server,
                "SELECT slot_order FROM character_skill WHERE character_id=? AND skill_id=?",
                (a, skill),
            )
            == 7
        )
        assert (
            scalar(
                server,
                "SELECT slot FROM character_item_quick_slot WHERE character_id=? AND item_id=?",
                (a, item),
            )
            == 8
        )
    finally:
        after.close()


def check_daily_progress(server, helper, accounts, names, b):
    # DailyTodo_Once_001 is the original SDB level-65 condition. Level is test fixture
    # setup; all acceptance, an early rejection and the grant traverse native TCP.
    todo = "DailyTodo_Once_001"
    accepted = list_tag("AcceptDailyTodoList", 1)
    accepted = accepted[:2] + struct.pack("<H", 14652) + accepted[4:] + wstr(todo)
    complete = struct.pack("<IHHI", 1, op_hash16("CompleteIds"), 14652, 1) + wstr(todo)
    # A distinct role keeps this isolated from mail and quickslot placement.
    setup(server, [("UPDATE game_character SET level=64 WHERE id=?", (b,))])
    other, _, _ = select(server, accounts[1], names[1])
    try:
        assert wstr(todo) in request(other, 0xFF4C, 0x8F32, accepted)
        assert wstr(todo) not in request(other, 0xD3DA, 0x5584, complete)
        assert server.query(
            "SELECT claimed_at FROM p4_daily_mission WHERE owner=? AND mission=?", (b, todo)
        ) == [(None,)]
        setup(server, [("UPDATE game_character SET level=65 WHERE id=?", (b,))])
        assert wstr(todo) in request(other, 0xD3DA, 0x5584, complete)
        assert (
            scalar(
                server, "SELECT claimed_at FROM p4_daily_mission WHERE owner=? AND mission=?", (b, todo)
            )
            > 0
        )
        saved = server.query("SELECT level,exp FROM game_character WHERE id=?", (b,))
        assert wstr(todo) in request(other, 0xD3DA, 0x5584, complete)
        assert saved == server.query("SELECT level,exp FROM game_character WHERE id=?", (b,))
    finally:
        other.close()
    assert level_state(helper, server, b, "clock") == "06:00 rollover verified"
    assert level_state(helper, server, b, "system-mail") == "idempotent system mail"


def completed_feature_report():
    return {
        "owned_title_selection_replay_and_passive": True,
        "mail_system_delivery_source_idempotency": True,
        "daily_once_accept_complete_and_idempotent": True,
        "daily_0600_rollover_domain": True,
        "visibility_185b_and_hidden_replayed": True,
        "checksum_rejects_invalid_local_fixture": True,
        "skill_and_item_slots_replayed": True,
        "account_option_isolated_and_gateway_replayed": True,
        "mail_list_read_claim_delete": True,
        "mail_full_bag_rollback": True,
        "mail_no_double_credit_or_cross_role_access": True,
        "read_only_response_count": len(QUERIES),
    }


def compatibility(server, helper):
    accounts, names, a, b, account_a, account_b, old_option = seed_role_pair(server)

    ga, _, _ = select(server, accounts[0], names[0])
    gb, _, _ = select(server, accounts[1], names[1])
    try:
        ga.drain()
        gb.drain()
        avatar = wardrobe("VisibleInfos")
        silent(ga, 0x3F91, 0x3FC6, avatar, valid=False)
        assert (
            scalar(server, "SELECT count(*) FROM p4_avatar_visibility WHERE character_id=?", (a,)) == 0
        )
        render, hidden = apply_wardrobe_choice(server, ga, a, b, avatar)

        skill, item = assign_two_role_slots(server, ga, a)

        option = {"IC": {"Commands": []}, "OP": [{"Name": "LocalQaCustom", "Value": "test"}], "Ver": 1}
        packed = subprocess.check_output(
            [*helper, "account-option", str(account_a), json.dumps(option, separators=(",", ":"))],
            timeout=15,
        )
        payload = base64.b64decode(packed, validate=True)
        signed(ga, 0xF969, payload)
        who, current = decode_option(request(ga, 0x80EA, 0x0867, struct.pack("<Q", account_a)))
        assert who == account_a and option["OP"][0] in current["OP"]
        signed(gb, 0xF969, payload)
        who, current_b = decode_option(request(gb, 0x80EA, 0x0867))
        assert who == account_b and current_b == old_option
        ga.drain()
        silent(ga, 0x80EA, 0x0867, struct.pack("<Q", account_b))

        message, coins, items = read_growth_message(ga, server, a)
        gb.drain()
        silent(gb, 0x9CCC, 0xCB66, struct.pack("<Q", message))
        selector = struct.pack("<QB", message, 1)
        request(gb, 0x3096, 0x0E6F, selector)
        request(ga, 0x28F6, 0x0E6F, selector)
        wallet = lambda: scalar(server, "SELECT gold FROM game_character WHERE id=?", (a,))
        before = wallet()
        tab, occupied = occupy_bag(server, a)
        request(ga, 0x3096, 0x0E6F, selector)
        assert (
            wallet() == before
            and scalar(server, "SELECT claimed FROM track2_mail WHERE id=?", (message,)) == 0
        )
        setup(
            server,
            [
                (
                    "DELETE FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0",
                    (a, tab, occupied[0]),
                )
            ],
        )
        assert struct.unpack_from("<IQ", request(ga, 0x3096, 0x074C, selector)) == (0, message)
        assert_growth_inventory(server, a, coins, before, wallet, items)
        request(ga, 0x3096, 0x0E6F, selector)
        assert wallet() == before + coins
        assert struct.unpack_from("<IQ", request(ga, 0x28F6, 0xE0D1, selector)) == (0, message)
        assert struct.pack("<Q", message) not in request(ga, 0xF150, 0x95D3)

        for opcode, (body, reply) in QUERIES.items():
            assert request(ga, opcode, reply, body) is not None
        title = verify_title(server, helper, a, ga, b, gb)
    finally:
        ga.close()
        gb.close()

    check_replayed_loadout(server, accounts, names, a, title, render, hidden, skill, item)
    owner, options = gateway_option(server, accounts[0])
    assert owner == account_a and option["OP"][0] in options["OP"]

    check_daily_progress(server, helper, accounts, names, b)
    return completed_feature_report()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("jar", "db", "resource-root", "work-dir"):
        parser.add_argument("--" + arg, required=True)
    args = parser.parse_args()
    with LocalServer(args.jar, args.db, args.resource_root, args.work_dir) as server:
        tests = compatibility(server, compile_helper(server))
        server.verify_log()
    print(
        json.dumps(
            {**tests, "zero_server_errors": True, "scope": "covered local protocol subset"}, indent=2
        )
    )


if __name__ == "__main__":
    main()
