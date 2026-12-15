"""【模块职责】只在 127.0.0.1 的自有测试进程上核对经济封包、交易后主表及双录。
【上游入口与下游输出】读只含静态表的脱敏种子和独立编译类目录；输出测试 PID、受限业务包和主表查询证据。
【线程模型与不变量】两个合成角色依次发包；只记录选角后的经济请求，绝不记录登录或会话密钥。
【安全修改指南（供人类与轻量 AI 阅读）】限制 471xx 端口与空库白名单；不允许接受存档、现有运行实例或外部服务器。
"""

import argparse
from contextlib import closing, contextmanager, ExitStack
import json
import os
from pathlib import Path
import shutil
import socket
import sqlite3
import struct
import subprocess
import time
import zipfile

import gameplay_e2e as wire
from gameplay_e2e import op_hash16, read_wstr, wstr
from local_qa import LocalServer, fixture_name, select_role, village
from concurrency_e2e import Runner
from p4_feature_completion_e2e import signed
from zenith_ledger_verify import digest, write_json, LIBRARIES, ROOT

LOOPBACK = "127.0.0.1"
STONE = "Event_Bind_EnhanceStone"
SHOP_ITEM = "Material_Accessory_01"
REQUESTS = {0xFDC8, 0xA631, 0x7FAB, 0x410E, 0xD57C, 0x5005, 0xFA1F, 0xBB33, 0xCB21, 0x057A,
            0x7373, 0x3356, 0x9E6C, 0xC452, 0xE61E, 0x6F6B}
RESPONSES = {21893, 29341, 30206, 45829, 9317, 31493, 23559, 2286, 0x2887, 0x5380, 0xE8AD,
             0xE215, 0x18AE, 0x4BD5, 0xBDF0}
HEADER_COUNT = "SELECT count(*) FROM economy_ledger_tx"
JOURNAL_COUNT = "SELECT count(*) FROM economy_double_entry_journal"


def require(valid, detail):
    if not valid:
        raise AssertionError(detail)


class LocalPeer(wire.Peer):
    def __init__(self, port, *args, **kwargs):
        require(47100 <= port <= 47199, "Port outside private QA range")
        super().__init__(port, *args, **kwargs)

    def send(self, op, body=b"", with_trailer=True):
        require(self.sock.getpeername()[0] == LOOPBACK, "Unexpected peer")
        if not with_trailer:
            return super().send(op, body, with_trailer=False)
        signed(self, op, body)


class FrameReceipt:
    def __init__(self, delegate, owner, uplink, trail):
        self.delegate = delegate
        self.owner = owner
        self.uplink = uplink
        self.trail = trail

    def apply(self, data):
        result = self.delegate.apply(data)
        plain, encrypted = (data, result) if self.uplink else (result, data)
        opcode = struct.unpack_from("<H", plain, 4)[0]
        allowed = REQUESTS if self.uplink else RESPONSES
        if opcode in allowed:
            self.trail.append({"direction": "c2s" if self.uplink else "s2c", "role": self.owner,
                               "op": f"{opcode:04X}", "atNs": time.monotonic_ns(),
                               "plain": plain.hex(), "wire": encrypted.hex()})
        return result


class LedgerServer(LocalServer):
    def configure_loopback(self):
        self.ports = (47161, 47162, 47163)
        with ExitStack() as cleanup:
            for port in self.ports:
                listener = cleanup.enter_context(socket.socket())
                listener.bind((LOOPBACK, port))
        settings = dict(zip(("port.worldstatus", "port.gateway", "port.game"), map(str, self.ports)))
        settings.update({"bind.address": LOOPBACK, "gateway.advertise.host": LOOPBACK, "frame.mode": "framed",
                         "db.path": self.db.as_posix(), "resource.root": self.root.as_posix(),
                         "loginbatch.replay.enabled": "true", "singleplayer.rebalance.enabled": "true"})
        config = self.work / "private.properties"
        config.write_text("".join(k + "=" + v + "\n" for k, v in settings.items()), encoding="utf-8")
        return config

    def start_jvm(self, config):
        with zipfile.ZipFile(self.jar) as jar:
            self.ciphers = (jar.read("sbox_encode.bin"), jar.read("sbox_decode.bin"))
        self.console = self.logs / "console.log"
        self.t0 = time.perf_counter()
        self.out = self.console.open("xb")
        classpath = os.pathsep.join(map(str, (self.jar, LIBRARIES / "*")))
        command = ["java", "-Xms64m", "-Xmx512m", "-Dfile.encoding=UTF-8", "--enable-native-access=ALL-UNNAMED",
                   "-Djfzr.p9.endgame=true", "-Djfzr.config=" + str(config), "-Djfzr.log.dir=" + str(self.logs),
                   "-Djava.io.tmpdir=" + str(self.logs), "-cp", classpath, "org.jfzr.Bootstrap"]
        self.proc = subprocess.Popen(command, cwd=self.work, stdout=self.out, stderr=subprocess.STDOUT)

    def await_ready(self):
        try:
            while "服务端就绪" not in self.console.read_text(encoding="utf-8", errors="replace"):
                require(self.proc.poll() is None, "Private JVM exited during startup")
                require(time.perf_counter() - self.t0 < 120, "Private JVM startup timeout")
                time.sleep(.08)
            self.ready_ms = (time.perf_counter() - self.t0) * 1000
            return self
        except BaseException:
            self.__exit__(None, None, None)
            raise

    def __exit__(self, typ, value, traceback):
        try:
            if self.proc.poll() is None:
                self.proc.terminate()
                self.proc.wait(timeout=30)
        finally:
            self.out.close()

    def query(self, sql, args=()):
        with closing(sqlite3.connect(self.db.as_uri() + "?mode=ro", uri=True, timeout=10)) as conn:
            return conn.execute(sql, args).fetchall()

    def scalar(self, sql, *parameters):
        values = self.query(sql, parameters)
        require(len(values) == 1 and len(values[0]) == 1, "Non-unique query")
        return values[0][0]

    def poll(self, sql, expected, *parameters):
        start = time.monotonic()
        while self.scalar(sql, *parameters) != expected:
            require(time.monotonic() - start < 8, "Missing state transition: " + sql[:84])
            time.sleep(.01)


@contextmanager
def private_seed(source, work):
    require(source.name == "static-only.db" and source.is_file() and not source.is_symlink(),
            "Use a sanitized static-only.db")
    db = work / "test-only.db"
    require(not db.exists() and not db.is_symlink(), "Refusing to reuse an existing fixture")
    require(shutil.disk_usage(work).free > source.stat().st_size + 1024**3, "Not enough disk space")
    uri = source.resolve().as_uri() + "?mode=ro&immutable=1"
    try:
        with closing(sqlite3.connect(uri, uri=True)) as read:
            for table in ("account", "game_character", "character_inventory", "character_skill"):
                require(read.execute("SELECT count(*) FROM " + table).fetchone()[0] == 0, "Not an empty seed")
            with closing(sqlite3.connect(db)) as clone:
                read.backup(clone)
        yield db
    finally:
        for name in ("test-only.db-wal", "test-only.db-shm", "test-only.db-journal", "test-only.db"):
            target = work / name
            if target.exists() and target.is_file() and not target.is_symlink() and target.parent == work:
                target.unlink()


def insert(conn, owner, tab, slot, row, qty, serial):
    sql = """
        INSERT INTO character_inventory(character_id,tab,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped)
        SELECT ?,?,?,?,?,?,i.Id,i.row_id,i.Grade,coalesce(i.EquipInfo_MaxDurability,0),?,0
        FROM ItemInfo i JOIN inventory_tab_map m ON i.InventoryTab=m.code AND m.tab_value=?
        WHERE i.row_id=? AND CAST(i.MaxStackCount AS INTEGER)>=?
        """
    params = (owner, tab, op_hash16("item_" + str(slot)), slot, serial, 1400 + owner, qty, tab, row, qty)
    require(conn.execute(sql, params).rowcount == 1, "Missing static item row " + str(row))


def fill_tabs(db, owner):
    for tab, row in ((1, 49701), (3, 63432)):
        used = db.execute("SELECT slot_index FROM character_inventory "
                          "WHERE character_id=? AND tab=? AND equipped=0", (owner, tab))
        occupied = {entry[0] for entry in used}
        require(31 not in occupied and 30 not in occupied and 29 not in occupied, "Occupied fixture slot")
        for slot in range(32):
            if slot not in occupied:
                item = 11015 if tab == 1 and slot == 29 else row
                insert(db, owner, tab, slot, item, 8, 10000 + tab * 100 + slot)


def stock(server, ids):
    require(server.db.name == "test-only.db" and not server.db.is_symlink(), "Unexpected wallet destination")
    with closing(sqlite3.connect(server.db, timeout=10)) as db:
        db.execute("BEGIN IMMEDIATE")
        for index, owner in enumerate(ids):
            db.execute("UPDATE game_character SET gold=1000000,dia=10000 WHERE id=?", (owner,))
            fill_tabs(db, owner)
            if index == 0:
                insert(db, owner, 0, 28, 90632, 1, 20028)
                insert(db, owner, 0, 29, 90632, 1, 20029)
                insert(db, owner, 9, 25, 64663, 1, 30025)
        db.commit()


def connect_role(server, index, log, cleanup):
    peer, _ = server.login("qa_session_" + str(index))
    cleanup.callback(peer.close)
    select_role(peer, fixture_name(index))
    require(village(peer) == (False, "Ep01Village01"), "Missing earned town")
    peer.send(0xFE97, struct.pack("<I", 92))
    peer.until(0xDD48)
    peer.drain()
    peer.send(0x8D5C, bytes(16))
    peer.until(0x305A)
    peer.drain()
    peer.enc = FrameReceipt(peer.enc, index, True, log)
    peer.dec = FrameReceipt(peer.dec, index, False, log)
    return peer


def request(peer, opcode, payload, response):
    peer.send(opcode, payload)
    return peer.until(response, timeout=12)[0]


def code(body, skip_name=False):
    offset = read_wstr(body)[1] if skip_name else 0
    return struct.unpack_from("<i", body, offset)[0]


def wallet(server):
    return server.query("SELECT id,gold,dia FROM game_character ORDER BY id")


PROJECTIONS = {
    "trade": """
        SELECT character_id,tab,slot_index,item_serial_hi,item_serial,stack_count
        FROM character_inventory WHERE tab IN (1,3) AND slot_index=31 AND equipped=0 ORDER BY character_id,tab
        """,
    "exchange": "SELECT order_id,seller,gold,dia FROM economy_cash_escrow ORDER BY order_id",
    "sale": """
        SELECT character_id,item_serial_hi,item_serial,stack_count
        FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=30 AND equipped=0
        """,
    "auction": """
        SELECT 0,oid,seller,item_uid,qty FROM economy_auction_escrow
        UNION ALL SELECT 1,0,character_id,(item_serial_hi<<32) | (item_serial & 4294967295),stack_count
        FROM character_inventory WHERE item_serial_hi=1401 AND item_serial=10330
        """,
}


def snapshot(server, data, action, phase):
    observed = wallet(server) + server.query(PROJECTIONS[action])
    entry = data.setdefault("causality", {}).setdefault(action, {})
    require(phase not in entry, "Duplicate snapshot")
    entry[phase] = observed
    if phase == "rejected":
        require(observed == entry["before"], "Rejected " + action + " changed state")
    if phase == "after":
        require(observed != entry["before"], "Successful " + action + " did not change state")


def trade(server, alice, bob, ids, data):
    require(server.scalar("SELECT count(*) FROM character_inventory "
                          "WHERE tab IN (1,3) AND equipped=0 AND slot_index BETWEEN 0 AND 31") == 128,
            "Two full 32-slot tabs per owner")
    sql = "SELECT count(*) FROM p12_trade_escrow WHERE initiator_id=? AND partner_id=? AND state='OPEN'"
    request(alice, 0xFDC8, wstr(fixture_name(72)), 21893)
    bob.send(0xA631, struct.pack("<I", 0))
    server.poll(sql, 1, *ids)
    for peer, gold, dia in ((alice, 90, 100), (bob, 40, 20)):
        peer.send(0x7FAB, struct.pack("<IIII", 0, 1, 31, 8))
        peer.send(0x7FAB, struct.pack("<IIII", 1, 3, 31, 8))
        reply = request(peer, 0x410E, struct.pack("<II", gold, dia), 29341)
        require(code(reply) == 0, "Trade offer refused")
    require(code(request(alice, 0xD57C, b"", 30206), True) == 0, "Trade lock")
    snapshot(server, data, "trade", "before")
    data["beforeTrade"] = wallet(server)
    require(code(request(alice, 0x5005, b"", 45829), True) != 0, "Same actor confirmed twice")
    snapshot(server, data, "trade", "rejected")
    require(wallet(server) == data["beforeTrade"], "Failed confirmation debited a wallet")
    require(code(request(bob, 0x5005, b"", 45829), True) == 0, "Trade settlement")
    snapshot(server, data, "trade", "after")
    data["afterTrade"] = wallet(server)
    require(data["afterTrade"] == [(ids[0], 999950, 9919), (ids[1], 1000050, 10075)], "Trade wallets")
    data["transfers"] = server.query("""
        SELECT character_id,tab,slot_index,item_serial_hi,item_serial,stack_count
        FROM character_inventory WHERE tab IN (1,3) AND slot_index=31 AND equipped=0 ORDER BY character_id,tab
        """)
    expected = []
    for owner, other in (ids, ids[::-1]):
        for tab in (1, 3):
            expected.append((owner, tab, 31, 1400 + other, 10031 + tab * 100, 8))
    require(data["transfers"] == expected, "Full-bag trade changed slots or UIDs")
    require(server.scalar(JOURNAL_COUNT + " WHERE reason_opcode=0x5005") == 26, "Trade journal")


def exchange(server, alice, bob, ids, data):
    response = request(alice, 0xBB33, struct.pack("<III", 10, 3, 24), 31493)
    require(code(response) == 0, "Quote registration")
    order = struct.unpack_from("<q", response, 8)[0]
    require(server.scalar("SELECT dia FROM economy_cash_escrow WHERE order_id=?", order) == 3, "Wrong quote")
    before = wallet(server)
    snapshot(server, data, "exchange", "before")
    wrong = struct.pack("<qII", order, 10, 4)
    require(code(request(bob, 0xCB21, wrong, 23559)) != 0 and wallet(server) == before, "Wrong quote applied")
    snapshot(server, data, "exchange", "rejected")
    exact = struct.pack("<qII", order, 10, 3)
    require(code(request(bob, 0xCB21, exact, 23559)) == 0, "Exact integer quote")
    snapshot(server, data, "exchange", "after")
    require(code(request(bob, 0xCB21, exact, 23559)) != 0, "Duplicate quote")
    data["afterExchange"] = wallet(server)
    require(data["afterExchange"] == [(ids[0], 999940, 9922), (ids[1], 1000060, 10072)], "Cash wallets")
    refund = request(alice, 0xBB33, struct.pack("<III", 500, 7, 24), 31493)
    order = struct.unpack_from("<q", refund, 8)[0]
    require(code(request(alice, 0x057A, struct.pack("<q", order), 2286)) == 0, "Cash cancellation")
    require(wallet(server) == data["afterExchange"], "Cancellation drift")


def sale(server, alice, bob, ids, data):
    label = "Apple::Protocol::ToServer::ShopSystem::SellItems::Item"
    payload = struct.pack("<IHHIHHIII", 0, op_hash16("Items"), 14652, 1, op_hash16("item_0"),
                          op_hash16(label), 3, 30, 2)
    alice.drain()
    before = wallet(server)
    snapshot(server, data, "sale", "before")
    alice.send(0xFA1F, payload[:-4] + struct.pack("<I", 9))
    require(code(request(alice, 0xC452, wstr("Pet_Consume_Food"), 0xE215)) == 0, "Owned pet food")
    snapshot(server, data, "sale", "rejected")
    require(wallet(server) == before, "Overdrawn sale")
    require(server.scalar(JOURNAL_COUNT + " WHERE reason_opcode=0xFA1F") == 0, "Overdrawn sale posted")
    notification = request(alice, 0xFA1F, payload, 9317)
    offset = read_wstr(notification)[1] + 4
    require(read_wstr(notification, offset)[0] == "999942", "Wrong sale notification")
    sql = "SELECT stack_count FROM character_inventory WHERE character_id=? AND tab=3 AND slot_index=30"
    server.poll(sql, 6, ids[0])
    snapshot(server, data, "sale", "after")
    data["afterSale"] = wallet(server)
    require(data["afterSale"][0] == (ids[0], 999942, 9922), "Shop credit")
    require(server.scalar(JOURNAL_COUNT + " WHERE reason_opcode=0xFA1F") == 4, "Sale journal")
    require(code(request(bob, 0xC452, wstr("Pet_Consume_Food"), 0xE215)) != 0, "Foreign pet food")


def auction(server, alice, bob, ids, data):
    name = SHOP_ITEM.encode("utf-8")
    listing = struct.pack("<H", len(name)) + name + struct.pack("<IIqII", 3, 30, 75, 0, 6)
    require(request(alice, 0x7373, listing, 0x2887)[0] == 0, "Auction escrow")
    order = server.scalar("SELECT oid FROM economy_auction_escrow WHERE qty=6 AND seller=?", ids[0])
    payload = struct.pack("<qH", -order, 6)
    snapshot(server, data, "auction", "before")
    require(request(alice, 0x3356, payload, 0x5380)[0] != 0, "Auction self-purchase")
    snapshot(server, data, "auction", "rejected")
    require(request(bob, 0x3356, payload, 0x5380)[0] == 0, "Auction settlement")
    snapshot(server, data, "auction", "after")
    data["afterAuction"] = wallet(server)
    require(data["afterAuction"] == [(ids[0], 1000392, 9922), (ids[1], 999610, 10072)], "Auction credit")
    require(server.scalar("SELECT count(*) FROM economy_auction_escrow") == 0, "Unreleased lot")
    require(server.scalar("SELECT count(*) FROM character_inventory WHERE character_id=? AND item_serial_hi=? "
                          "AND item_serial=10330 AND stack_count=6", ids[1], 1400 + ids[0]) == 1, "Auction UID")


def gear(server, alice, ids, data):
    enhance = struct.pack("<IIHHIiiiB", 0, 28, op_hash16("RuneIndexes"), 52878, 0, 29, -1, -1, 0)
    require(code(request(alice, 0xE61E, enhance + wstr(STONE) + b"\0", 0x18AE)) == 0, "Upgrade")
    require(server.scalar("SELECT enhance_level FROM character_inventory "
                          "WHERE character_id=? AND item_serial=20028", ids[0]) == 1, "Missing level")
    payload = struct.pack("<HHIHHIIII", op_hash16("ItemDisassembleInfos"), 14652, 1,
                          op_hash16("item_0"), 0x6F6B, 0, 29, 1, 0)
    require(code(request(alice, 0x6F6B, payload, 0x4BD5)) == 0, "Salvage")
    alice.until(0xBDF0, timeout=12)
    require(server.scalar("SELECT count(*) FROM character_inventory "
                          "WHERE character_id=? AND item_serial=20029", ids[0]) == 0, "Missing removal")
    data["afterGear"] = wallet(server)


def audit(server, data):
    data["journal"] = server.query("""
        SELECT tx_id,reason_opcode,pair_no,side,source_account,sink_account,asset_type,item_uid,
               delta_amount,balance_after FROM economy_double_entry_journal ORDER BY tx_id,pair_no,side
        """)
    data["transactionCount"] = server.scalar(HEADER_COUNT)
    data["fkErrors"] = server.scalar("SELECT count(*) FROM pragma_foreign_key_check")
    data["unbalanced"] = server.scalar("""
        SELECT count(*) FROM (
          SELECT tx_id,pair_no FROM economy_double_entry_journal GROUP BY tx_id,pair_no
          HAVING count(*)<>2 OR sum(delta_amount)<>0 OR sum(side)<>0 OR count(DISTINCT item_uid)<>1)
        """)
    data["uidDuplicates"] = server.scalar("""
        SELECT count(*) FROM (
          SELECT coalesce(nullif((item_serial_hi<<32) | (item_serial & 4294967295),0),id) uid
          FROM character_inventory GROUP BY uid HAVING count(*)<>1)
        """)
    require(data["fkErrors"] == data["unbalanced"] == data["uidDuplicates"] == 0, "Audit failure")


def play(server, index, data):
    role = Runner(server, index)
    try:
        require(role.login() == (True, "Ep01Stage01"), "Expected first entry")
        role.dungeon("Ep01Stage01", True)
        require(role.gates == 2 and role.settlements == 1, "No tutorial settlement")
        data.setdefault("tutorial", []).append({"role": index, "gates": role.gates, "hits": role.attacks,
                                                "settlements": role.settlements})
        print("tutorial settled", index, flush=True)
        return role.cid
    finally:
        role.close()


def exercise(server, data, receipts):
    data.update({"pid": server.proc.pid, "ports": server.ports, "startupMs": server.ready_ms})
    ids = [play(server, index, data) for index in (71, 72)]
    print("created two synthetic characters", flush=True)
    stock(server, ids)
    with ExitStack() as cleanup:
        alice = connect_role(server, 71, receipts, cleanup)
        bob = connect_role(server, 72, receipts, cleanup)
        print("two villages ready", flush=True)
        trade(server, alice, bob, ids, data)
        print("trade passed", flush=True)
        exchange(server, alice, bob, ids, data)
        print("exchange passed", flush=True)
        sale(server, alice, bob, ids, data)
        print("sale passed", flush=True)
        auction(server, alice, bob, ids, data)
        print("auction passed", flush=True)
        audit(server, data)
        gear(server, alice, ids, data)
        print("gear passed", flush=True)
        audit(server, data)


def main():
    parser = argparse.ArgumentParser()
    for key in ("jar", "seed", "resources", "output"):
        parser.add_argument("--" + key, type=Path, required=True)
    args = parser.parse_args()
    work = args.output.resolve()
    work.mkdir(parents=True)
    trace = []
    evidence = {"scope": "Private local server, empty static seed and synthetic characters",
                "jarSha256": digest(args.jar), "completed": False, "runnerSha256": digest(Path(__file__))}
    wire.Peer = LocalPeer
    with private_seed(args.seed, work):
        server = LedgerServer(args.jar, args.seed, args.resources, work, clone=False)
        try:
            with server:
                exercise(server, evidence, trace)
            server.verify_log()
            evidence["completed"] = True
        finally:
            write_json(work / "frames.json", trace)
            evidence["framesSha256"] = digest(work / "frames.json")
            write_json(work / "evidence.json", evidence)
    print(json.dumps({"completed": True, "frames": len(trace), "journal": len(evidence["journal"]),
                      "pid": evidence["pid"], "headers": evidence["transactionCount"]}))


if __name__ == "__main__":
    main()
