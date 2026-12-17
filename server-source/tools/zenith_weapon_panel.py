"""【模块职责】从洁净静态数据建立角色，复核 +13 到 +15 主武器的属性包、重登及模板层强化事务。
【上游入口与下游输出】命令行分模板和本机环回两路；记录逐级攻击与计算误差，不记录登录载荷。
【线程模型与不变量】单进程单副本，从不复用角色；网络用游戏已支持的卸下→背包强化→穿回，不猜穿戴位编码。
【安全修改指南（供人类与轻量 AI 阅读）】禁止以模板测试代替真实的职业解锁或客户端画面；保留整数取整的全部越界样本。
"""
import argparse
import csv
import json
import itertools
import math
import os
import sqlite3
import struct
import subprocess
from contextlib import closing
from pathlib import Path

from concurrency_e2e import Runner
from gameplay_e2e import item_hash, wstr
from town_qa import owned_attack_power
from zenith_forge_loopback import ROLE, STONES, display, forward
from zenith_ledger_loopback import LedgerServer, LocalPeer, digest, insert, private_seed, require, wire, write_json


def inspect_band(attacks, rates=None):
    require(len(attacks) == 16 and min(attacks) > 0, "missing enhancement band")
    if rates is None:
        rates = [0.0] * len(attacks)
    require(len(rates) == len(attacks), "missing fractional status")
    result = []
    for index, before in enumerate(attacks[12:15], 12):
        after = attacks[index + 1]
        require(before == int(before) and after == int(after), "noninteger panel")
        delta = after - before
        lo = math.ceil(22 * before / 1000)
        hi = math.floor(28 * before / 1000)
        old = before * (1 + rates[index])
        current = after * (1 + rates[index + 1])
        require(math.isfinite(current) and current > 0 and old > 0, "invalid effective power")
        ratio = current / old
        result.append(dict(before=before, after=after, pct=100 * delta / before,
                           representable=lo <= hi, inside=lo <= delta <= hi, effective_pct=100 * (ratio - 1),
                           total_inside=1.022 - 1e-14 <= ratio <= 1.028 + 1e-14))
    return result


def table_receipt(table):
    templates = {}
    with table.open(encoding="utf-8", newline="") as stream:
        for values in csv.reader(stream, delimiter="\t"):
            kind, code, rank, old, power, effective, town, rate_before, rate_after = values
            template = templates.setdefault(kind, dict(code=code, legacy=[], current=[], rates=[]))
            require(template["code"] == code and int(rank) == len(template["legacy"]), "template order")
            require(float(effective) > 0 and float(town) > 0, "unusable combat projection")
            template["legacy"].append(int(old))
            template["current"].append(int(power))
            require(float(rate_after) >= float(rate_before), "negative remainder")
            template["rates"].append(float(rate_after))
    require(len(templates) == 32, "class coverage")
    for template in templates.values():
        current, old = template["current"], template["legacy"]
        require(old[:13] == current[:13], "low rank drift")
        template["honor"] = inspect_band(current, template["rates"])
        template["untuned"] = inspect_band(old)
        require(all(row["total_inside"] for row in template["honor"]), "outside effective target")
    return templates


def catalog(args, work):
    source = Path(__file__).resolve().parents[1] / "src/test/java/org/jfzr/game/ZenithWeaponCurveWitness.java"
    libraries = args.libraries.resolve() / "*"
    classes = work / "classes"
    classes.mkdir()
    cp = os.pathsep.join(map(str, (args.jar.resolve(), libraries)))
    table = work / "panel.tsv"
    compile_cmd = ["javac", "-encoding", "UTF-8", "--release", "21", "-cp", cp, "-d", str(classes), str(source)]
    jvm = ["java", "-Xms64m", "-Xmx512m", "-ea", "-Djava.io.tmpdir=" + str(work),
           "-cp", str(classes) + os.pathsep + cp, "org.jfzr.game.ZenithWeaponCurveWitness",
           str(args.seed.resolve()), str(args.resources.resolve()), str(table), str(args.trial)]
    with (work / "witness.log").open("xb") as output:
        for command in (compile_cmd, jvm):
            subprocess.run(command, cwd=work, stdout=output, stderr=subprocess.STDOUT, check=True)
    templates = table_receipt(table)
    grouped = (role["honor"] for role in templates.values())
    cases = list(itertools.chain.from_iterable(grouped))
    return dict(source=digest(source), table=digest(table), seed=args.trial, templates=templates,
                inside=sum(row["inside"] for row in cases), total_inside=sum(row["total_inside"] for row in cases),
                unrepresentable=sum(not row["representable"] for row in cases))


def reserve(server, role):
    query = """
        SELECT m.equip_tab,m.slot_index,m.inventory_tab,e.instance_id,v.item_serial_hi,v.item_serial,
               CAST(i.ItemLevel AS INTEGER),v.enhance_level
        FROM character_equipment e JOIN equipment_slot_map m ON e.slot=m.slot
        JOIN character_inventory v ON v.id=e.instance_id AND v.character_id=e.character_id
        JOIN ItemInfo i ON i.row_id=v.item_row_id
        WHERE e.character_id=? AND e.slot='MAIN_WEAPON' AND m.enabled=1 AND m.tab_index=0 AND v.equipped=1
        """
    row, = server.query(query, (role.cid,))
    equip, index, inventory, instance, high, low, level, rank = row
    require(rank == 0 and level > 0, "unexpected starter weapon")
    with closing(sqlite3.connect(server.db, timeout=10)) as db:
        db.execute("BEGIN IMMEDIATE")
        count = db.execute("SELECT count(*) FROM character_inventory WHERE character_id=?"
                           " AND equipped=0 AND slot_index IN (28,29)", (role.cid,)).fetchone()[0]
        require(count == 0, "test slots occupied")
        db.execute("UPDATE game_character SET gold=1000000 WHERE id=?", (role.cid,))
        insert(db, role.cid, 1, 29, 11015, 99, STONES)
        db.commit()
    location = wstr(equip) + struct.pack("<H", index) + wstr(inventory) + struct.pack("<H", 28)
    return location, (instance, high, low), level


def read_rate(role, messages):
    rate = item_hash("damageplusrate")
    for opcode, body in reversed(messages):
        if opcode != 8730:
            continue
        serial, field, kind, count = struct.unpack_from("<IHHI", body)
        if serial != role.serial:
            continue
        require((field, kind) == (18230, 52878) and len(body) == 12 + count * 12, "invalid status envelope")
        values = dict(struct.iter_unpack("<Id", body[12:]))
        require(len(values) == count and rate in values, "missing or repeated status")
        return values[rate]
    raise ValueError("no player status on wear")


def swap(role, location, wear):
    send, receive = (50234, 52575) if wear else (43566, 17932)
    role.g.send(send, location)
    body, messages = role.g.until(receive, timeout=12)
    require(struct.unpack_from("<I", body)[0] == 0, "swap refused")
    if wear:
        return owned_attack_power(role, messages), read_rate(role, messages)
    return None


def validate_item(server, role, identity, state, worn):
    sql = """
        SELECT v.id,v.item_serial_hi,v.item_serial,v.enhance_level,v.equipped,v.stack_count,
               s.stack_count,c.gold
        FROM character_inventory v JOIN game_character c ON v.character_id=c.id
        JOIN character_inventory s ON s.character_id=c.id AND s.item_serial=?
        WHERE v.id=? AND c.id=?
        """
    rows = server.query(sql, (STONES, identity[0], role.cid))
    expected = identity + (state["level"], int(worn), 1, state["stones"], state["gold"])
    require(rows == [expected], "item identity or costs diverged")
    # The production ledger installs its schema inside the first successful request transaction.
    if state["stones"] == 99:
        require(state["level"] == 0 and state["misses"] == 0, "unexpected initial equipment")
        present = server.scalar("SELECT count(*) FROM sqlite_schema WHERE name='economy_enhance_pity'")
        if not present:
            return
    recorded = server.query("SELECT level,misses FROM economy_enhance_pity WHERE instance_id=?", (identity[0],))
    if state["stones"] == 99:
        require(not recorded, "unexpected earlier record")
    else:
        require(recorded == [(state["level"], state["misses"])], "post-transaction pity mismatch")


def journey(server, role, prices):
    require(role.login() == (True, "Ep01Stage01"), "unexpected first scene")
    role.dungeon("Ep01Stage01", True)
    require(role.gates == 2 and role.settlements == 1, "tutorial settlement")
    location, identity, level = reserve(server, role)
    state = dict(level=0, misses=0, stones=99, gold=1_000_000)
    require(role.login() == (False, "Ep01Village01"), "town entry")
    role.go_town()
    require(role.serial, "player creation not yet observed")
    swap(role, location, False)
    powers = [swap(role, location, True)]
    validate_item(server, role, identity, state, True)
    attempts = []
    while state["level"] < 15:
        swap(role, location, False)
        validate_item(server, role, identity, state, False)
        current = state["level"]
        while state["level"] == current:
            require(state["stones"] > 1, "ran out of stones")
            attempts.append(forward(role.g, state, prices, level))
            validate_item(server, role, identity, state, False)
        powers.append(swap(role, location, True))
        validate_item(server, role, identity, state, True)
    require(role.login() == (False, "Ep01Village01"), "relogin")
    role.go_town()
    require(role.serial, "reconnect creation not yet observed")
    swap(role, location, False)
    same = swap(role, location, True)
    require(same == powers[-1], "stale +15 after relogin")
    validate_item(server, role, identity, state, True)
    entries = server.scalar("SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=0xE61E")
    require(entries == 4 * len(attempts), "unbalanced enhancement count")
    require(not server.query("PRAGMA foreign_key_check"), "foreign key violation")
    attacks, rates = zip(*powers, strict=True)
    return dict(attack=attacks, rates=rates, attempts=attempts, reconnect=same,
                band=inspect_band(attacks, rates), ledger=entries)


def loopback(args, work):
    prices = display(args.display)
    before = wire.Peer
    old = os.environ.get("JAVA_TOOL_OPTIONS")
    flag = "false" if args.legacy else "true"
    os.environ["JAVA_TOOL_OPTIONS"] = (old or "") + " -Djfzr.p14.zenithDamage=" + flag
    wire.Peer = LocalPeer
    try:
        server = LedgerServer(args.jar, args.seed, args.resources, work, clone=False)
        with server:
            role = Runner(server, ROLE)
            try:
                result = journey(server, role, prices)
            finally:
                role.close()
        server.verify_log()
        if not args.legacy:
            require(all(row["total_inside"] for row in result["band"]), "native panel outside the target")
        result.update(pid=server.proc.pid, display=digest(args.display), zero_server_errors=True, option=flag)
        return result
    finally:
        wire.Peer = before
        if old is None:
            os.environ.pop("JAVA_TOOL_OPTIONS", None)
        else:
            os.environ["JAVA_TOOL_OPTIONS"] = old


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("jar", "seed", "resources", "output"):
        parser.add_argument("--" + key, type=Path, required=True)
    parser.add_argument("--libraries", type=Path, default=Path(__file__).resolve().parents[2] / "app/lib")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--trial", type=int, help="isolated JVM template seed")
    mode.add_argument("--display", type=Path, help="Lua display.tsv for local TCP")
    parser.add_argument("--legacy", action="store_true", help="contrast the old TCP panel")
    args = parser.parse_args()
    require(not args.legacy or args.display is not None, "legacy uses the loopback mode")
    work = args.output.resolve()
    work.mkdir(parents=True, exist_ok=False)
    evidence = dict(jar=digest(args.jar), seed_sha256=digest(args.seed), native_client=False, completed=False)
    try:
        if args.trial is not None:
            empty = args.seed.name == "static-only.db" and not args.seed.is_symlink()
            require(empty, "requires empty static seed")
            require(args.libraries.is_dir(), "missing classpath")
            evidence["catalog"] = catalog(args, work)
        else:
            with private_seed(args.seed, work):
                evidence["network"] = loopback(args, work)
        require(evidence["seed_sha256"] == digest(args.seed), "seed changed")
        evidence["completed"] = True
    finally:
        write_json(work / "receipt.json", evidence)
    print(json.dumps({"completed": True, "catalog": args.trial is not None}))


if __name__ == "__main__":
    main()
