"""【模块职责】实走隔离服强化请求和失败提示，从同一件装备的 +0 验证到 +15。
【上游入口与下游输出】使用 zenith_ledger_loopback 的临时种子和登录流程，核对 Lua 5.1 生成的显示表。
【线程模型与不变量】本机环回单角色；每次收到回执后再读库。中途退出重登一次检查充能持久性。
【安全修改指南（供人类与轻量 AI 阅读）】只能用无角色静态种子。不得记录登录、重连报文或接入运行中的服务。
"""
import argparse
import csv
import json
import math
import sqlite3
import struct
from contextlib import closing, ExitStack
from pathlib import Path

from gameplay_e2e import op_hash16, read_wstr, wstr
from zenith_ledger_loopback import (
    LedgerServer, LocalPeer, STONE, connect_role, digest, insert, play,
    private_seed, request, require, wire, write_json,
)

GEAR = 20028
STONES = 10129
OPCODE = 0xE61E
REPLY = 0x18AE
NOTICE = 3695
ROLE = 71
QUERY = """
    SELECT gear.enhance_level, gear.stack_count, gear.item_serial_hi, gear.item_serial,
           stone.stack_count, ch.gold, IFNULL(recorded.misses,0), IFNULL(old.misses,0)
    FROM character_inventory gear
    JOIN game_character ch ON ch.id=gear.character_id
    JOIN character_inventory stone ON stone.character_id=gear.character_id AND stone.item_serial=?
    LEFT JOIN economy_enhance_pity recorded ON recorded.instance_id=gear.id AND recorded.level=gear.enhance_level
    LEFT JOIN solo_enhance_blessing old ON old.character_id=gear.character_id AND old.instance_id=gear.id
    WHERE gear.character_id=? AND gear.item_serial=? AND gear.item_row_id=90632
    """


def stock(server, owner):
    require(server.db.name == "test-only.db" and not server.db.is_symlink(), "Not a private test copy")
    with closing(sqlite3.connect(server.db, timeout=10)) as db:
        db.execute("BEGIN IMMEDIATE")
        db.execute("UPDATE game_character SET gold=1000000 WHERE id=?", (owner,))
        insert(db, owner, 0, 28, 90632, 1, GEAR)
        insert(db, owner, 1, 29, 11015, 99, STONES)
        db.commit()
    return int(server.scalar("SELECT ItemLevel FROM ItemInfo WHERE row_id=90632"))


def display(path):
    with path.open(encoding="utf-8") as stream:
        rows = list(csv.reader(stream, delimiter="\t"))
    require(len(rows) == 15 * 19, "Missing Lua rows")
    for index, row in enumerate(rows):
        require(len(row) == 7 and tuple(map(int, row[:2])) == divmod(index, 19), "Lua row drift")
    return rows


def percent(value):
    return f"{value // 100}.{value % 100:02d}%"


def expected_notice(losses, quote):
    charge = math.floor(10000 * float(quote[3]) + 0.5)
    text = f"强化未升级，装备和原等级保留。祝福次数：{losses}。匠神充能：{percent(charge)}，"
    if float(quote[2]) == 1:
        return text + "下一次必定成功。"
    return text + "下次成功率：" + percent(int(quote[4])) + "。"


def snapshot(server, owner, state):
    rows = server.query(QUERY, (STONES, owner, GEAR))
    expected = (state["level"], 1, 1400 + owner, GEAR, state["stones"], state["gold"],
                state["misses"], min(10, state["misses"]))
    require(rows == [expected], f"Resource or identity mismatch: {rows!r}, expected {expected!r}")


def forward(peer, state, prices, item_level):
    payload = struct.pack("<IIHHIiiiB", 0, 28, op_hash16("RuneIndexes"), 52878, 0, 29, -1, -1, 0)
    body = request(peer, OPCODE, payload + wstr(STONE) + b"\0", REPLY)
    require(len(body) == 32, "Unexpected result length")
    decoded = struct.unpack("<IHHIHHQII", body)
    require(decoded[1:7] == (op_hash16("RewardItems"), 14652, 0, op_hash16("BlockExpiration"), 30425, 0),
            "Unexpected reply tag or payload")
    level, misses = state["level"], state["misses"]
    require(decoded[0] in (0, 1), "Unexpected outcome")
    success = decoded[0] == 0
    prior = prices[19 * level + misses]
    require(success or float(prior[2]) < 1, "Lost a guaranteed promotion")
    after, losses = (level + 1, 0) if success else (level, misses + 1)
    require(decoded[-2:] == (losses, after), "Drifted level or consecutive failures")
    state.update(level=after, misses=losses, stones=state["stones"] - 1)
    state["gold"] -= 10 + 2 * min(150, max(1, item_level)) + 5 * level * level
    receipt = dict(state, result=decoded[0], guaranteed=float(prior[2]) == 1)
    if success:
        return receipt
    require(losses < 18, "Escaped hard pity")
    raw = peer.until(NOTICE, timeout=12)[0]
    text, used = read_wstr(raw)
    require(used == len(raw) and text == expected_notice(losses, prices[19 * after + losses]), "Incorrect notice")
    receipt["notice"] = text
    return receipt


def exercise(server, prices, evidence):
    owner = play(server, ROLE, evidence)
    item_level = stock(server, owner)
    state = dict(level=0, misses=0, stones=99, gold=1_000_000)
    trace = []
    changes = []
    resumed = False
    while state["level"] < 15:
        with ExitStack() as cleanup:
            peer = connect_role(server, ROLE, trace, cleanup)
            if resumed:
                snapshot(server, owner, state)
            while state["level"] < 15:
                require(state["stones"] > 1, "Ran out of test materials")
                row = forward(peer, state, prices, item_level)
                snapshot(server, owner, state)
                changes.append(row)
                if state["level"] >= 10 and state["misses"] and not resumed:
                    resumed = True
                    evidence["resumed_after"] = len(changes)
                    break
    require(resumed, "No high-tier failure was sampled to test reconnection")
    for direction, opcode in (("c2s", OPCODE), ("s2c", REPLY)):
        packets = [r for r in trace if r["direction"] == direction and r["op"] == f"{opcode:04X}"]
        require(len(packets) == len(changes), f"Missing {direction} receipt")
    ledger = server.scalar("SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=0xE61E")
    require(ledger == 4 * len(changes), "Unexpected upgrade journal count")
    require(not server.query("PRAGMA foreign_key_check"), "Foreign key violation")
    evidence.update(changes=changes, pid=server.proc.pid, tutorial_login=True, entries=ledger,
                    notices=sum("notice" in row for row in changes),
                    guaranteed=sum(row["guaranteed"] for row in changes))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("jar", "seed", "resources", "display", "output"):
        parser.add_argument("--" + key, type=Path, required=True)
    args = parser.parse_args()
    work = args.output.resolve()
    work.mkdir(parents=True, exist_ok=False)
    prices = display(args.display)
    evidence = dict(jar=digest(args.jar), display=digest(args.display), completed=False, native_client=False)
    old_peer = wire.Peer
    try:
        wire.Peer = LocalPeer
        with private_seed(args.seed, work):
            server = LedgerServer(args.jar, args.seed, args.resources, work, clone=False)
            with server:
                exercise(server, prices, evidence)
            server.verify_log()
            evidence["completed"] = True
    finally:
        wire.Peer = old_peer
        write_json(work / "receipt.json", evidence)
    print(json.dumps({k: v for k, v in evidence.items() if k != "changes"}))


if __name__ == "__main__":
    main()
