# 【模块职责】用全新空存档角色打通前两关，核对真实波次、任务奖励、拒绝和重登恢复。
# 【上游入口与下游输出】启动本仓 LocalServer 本机临时端口；只取合成角色业务哈希和库存投影，不保留登录包。
# 【线程模型与不变量】单进程单角色，只读静态种子，所有写入均在新克隆中。显式拒绝兼容假尾帧。
# 【安全修改指南（供人类与轻量 AI 阅读）】与 QuestCompletionRegression 复用相同任务、等级门槛和选项；不得手写完成状态。

import argparse
from contextlib import closing, contextmanager
import hashlib
import json
import os
from pathlib import Path
import sqlite3
import struct
import subprocess
import time

import gameplay_e2e as wire
from concurrency_e2e import Runner
from local_qa import LocalServer
from p4_feature_completion_e2e import signed
from single_journey_e2e import clear_opening_chapters, journey_observers

DEFAULT = "Ep01Stage01_001"
POTION = "ep_1_healthpotion_1"
ARMOR = "quest_reward_equip_Ep01Stage02_002_WA_UPPER"
QUEST_OK = 59898
QUEST_REFUSED = 46427
WAVE_OK = 0xF8EC
WAVE_REFUSED = 0x211C


def require(value, detail):
    if not value:
        raise AssertionError(detail)


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def verify_seed(path):
    valid = path.is_file() and not path.is_symlink() and path.name == "static-only.db"
    require(valid, "Empty static seed required")
    uri = path.resolve().as_uri() + "?immutable=1&mode=ro"
    with closing(sqlite3.connect(uri, uri=True)) as source:
        tables = ("account", "game_character", "character_inventory", "character_quest", "character_quest_history")
        for name in tables:
            require(source.execute("SELECT 1 FROM " + name + " LIMIT 1").fetchone() is None, "Nonempty seed " + name)


@contextmanager
def local_driver(server):
    original = wire.Peer

    class PrivatePeer(original):
        def __init__(self, port, *args, **kwargs):
            require(port in server.ports and server.proc.poll() is None, "Only this run's local JVM is valid")
            super().__init__(port, *args, **kwargs)
            require(self.sock.getpeername()[0] == "127.0.0.1", "Not loopback")

        def send(self, op, body=b"", with_trailer=True):
            if not with_trailer:
                return super().send(op, body, with_trailer=False)
            signed(self, op, body)

    # 只替换本进程 QA 发包器，登录、发奖及对应回包都来自正式 JVM 路径。
    wire.Peer = PrivatePeer
    try:
        yield
    finally:
        wire.Peer = original


def wait_choice(peer, wanted, timeout=25):
    deadline = time.monotonic() + timeout
    frames = []
    while time.monotonic() < deadline:
        op, body = peer.read(timeout=max(0.1, deadline - time.monotonic()))
        frames.append((op, body))
        if op in wanted:
            frames.extend(peer.drain())
            return op, body, frames
    raise TimeoutError("No local result " + str(wanted))


class Journey(Runner):
    def __init__(self, server):
        super().__init__(server, 417)
        self.visible_loot = set()
        self.waves = []
        self.hp_serials = set()

    def observe(self, frames):
        super().observe(frames)
        for opcode, body in frames:
            if opcode == 0xE776:
                serial, hp = struct.unpack_from("<IQ", body)
                if hp == 0:
                    self.hp_serials.add(serial)

    def try_final_waves(self, stage, sector, goal, before):
        for group in range(5):
            if self.rx[goal] > before:
                return True
            request = struct.pack("<II", group, 0)
            prior = self.rx[0x6D54]
            self.g.send(0x59CB, request)
            reply, body, frames = wait_choice(self.g, {WAVE_OK, WAVE_REFUSED})
            require(reply == WAVE_OK and body == request, (stage, sector, group, reply, body.hex()))
            npcs = [row for row in wire.parse_spawn_npcs(frames) if row[0] == "wave"]
            require(len(npcs) == self.rx[0x6D54] - prior, "Missing native wave record")
            seen = set()
            for _, uid, _, maximum, hp, symbol in npcs:
                require(0 < hp <= maximum and uid > 0 and uid not in seen and symbol, "Invalid spawned identity")
                seen.add(uid)
            record = dict(stage=stage, sector=sector, group=group, request_sha256=sha(request), actors=npcs)
            self.waves.append(record)
            self.hp_serials.clear()
            done = self.rx[goal] > before or self.hits(npcs, stage, sector, goal)
            record["verified_deaths"] = sorted(seen & self.hp_serials)
            if done:
                return True
        return False


def snapshot(active, first):
    query = active.s.query
    pair = active.cid, first
    history = query("SELECT state,reward,source FROM character_quest_history WHERE character_id=? AND quest_id=?", pair)
    events = query("SELECT selected_item FROM character_quest_reward_event WHERE character_id=? AND quest_id=?"
                   " AND event='COMPLETE'", pair)
    state = query("SELECT state FROM character_quest WHERE character_id=? AND quest_id=?", pair)
    wallet = query("SELECT level,exp,gold,dia FROM game_character WHERE id=?", (active.cid,))
    inventory = query("SELECT id,item_serial,item_serial_hi,item_id,stack_count,tab,slot_index"
                      " FROM character_inventory WHERE character_id=? ORDER BY id", (active.cid,))
    serials = {(row[1], row[2]) for row in inventory}
    require(len(serials) == len(inventory), "Duplicate inventory serial")
    return dict(history=history, events=events, state=state, wallet=wallet, inventory=inventory)


def acquired_frames(classes, server, frames):
    rows = [body.hex() for opcode, body in frames if opcode == 0xED8C]
    cp = os.pathsep.join([str(classes), str(server.jar), str(wire.SER / "app/lib/*")])
    result = subprocess.run([wire.find_java(), "-ea", "-cp", cp, "ZenithJourneyItems"],
                            input="".join(value + "\n" for value in rows), text=True,
                            encoding="utf-8", capture_output=True, timeout=15, check=False)
    require(result.returncode == 0, "Inventory frame decoder failed: " + result.stderr[-320:])
    report = [tuple(map(int, line.split())) for line in result.stdout.splitlines()]
    require(len(report) == len(rows), "Missing decoded frame")
    return sorted(report)


def inventory_diff(before, after):
    original = {row[0]: row for row in before}
    current = {row[0]: row for row in after}
    require(set(original) <= set(current), "Acquiring rewards deleted an existing item")
    changes = []
    actual = {}
    for uid, row in current.items():
        if uid in original and row == original[uid]:
            continue
        _, serial, high, name, count, tab, slot = row
        amount = count
        if uid in original:
            prior = original[uid]
            require(prior[1:4] == (serial, high, name) and prior[5:] == (tab, slot), "Changed item identity")
            amount -= prior[4]
        require(uid > 0 and serial > 0 and amount > 0, "Invalid reward")
        actual[name] = actual.get(name, 0) + amount
        changes.append((uid, wire.item_hash(name), count, amount, tab, slot))
    require(actual == {POTION: 3, ARMOR: 1}, actual)
    return sorted(changes)


def submit(active, classes, selected, refusal):
    before = snapshot(active, DEFAULT)
    body = wire.wstr(DEFAULT) + wire.wstr(selected) + bytes([0])
    active.g.send(0x0138, body)
    outcome, result, frames = wait_choice(active.g, {QUEST_REFUSED, QUEST_OK})
    after = snapshot(active, DEFAULT)
    changes = acquired_frames(classes, active.s, frames)
    if refusal:
        require(outcome == QUEST_REFUSED and struct.unpack_from("<I", result)[0] == refusal, (outcome, refusal))
        require(wire.read_wstr(result, 4)[0] == DEFAULT, "Rejection referred to another quest")
        require(not changes and before == after, "Rejected submission mutated persistent state")
    else:
        require(outcome == QUEST_OK and not any(op == QUEST_REFUSED for op, _ in frames), "No completion")
        require(not before["history"] and not before["events"], "Already received the first reward")
        require(before["state"] == [("COMPLETABLE",)], before["state"])
        require(after["history"] == [("COMPLETED", ARMOR, "quest-submit-0x0138")], after["history"])
        require(after["events"] == [(ARMOR,)], after["events"])
        old = before["wallet"][0]
        new = after["wallet"][0]
        require(new == (old[0], old[1] + 480, old[2] + 100, old[3]), "Reward totals drifted")
        require(changes == inventory_diff(before["inventory"], after["inventory"]), changes)
    return dict(request_sha256=sha(body), rejection=refusal, frames=len(frames),
                changes=changes, before=before, after=after)


def play(server, classes):
    active = Journey(server)
    drops = []
    query, state, wallet, pick = journey_observers(server, active, drops)
    active.after_sector = pick
    try:
        starting, firstquest, initial = clear_opening_chapters(active, query, wallet, state, drops)
        require(firstquest == DEFAULT and starting[1] == 1, "Unexpected role")
        require(any(row["verified_deaths"] for row in active.waves), "No TCP wave actor death")
        active.g.drain()
        wrong = submit(active, classes, POTION, 5)
        accepted = submit(active, classes, ARMOR, 0)
        retry = submit(active, classes, ARMOR, 3)
        require(wrong["after"] == accepted["before"], "Initial state drift")
        require(retry["before"] == accepted["after"], "Persistence changed before retry")
        require(accepted["request_sha256"] == retry["request_sha256"], "Retry was not identical")
        require(active.login() == (False, "Ep01Village01"), "Could not restore entry")
        persisted = snapshot(active, DEFAULT)
        require(retry["after"] == persisted, "Reconnect did not preserve the inventory or wallet")
        results = query("SELECT stage_id,chosen_index,clear_rank FROM stage_settlement_run WHERE character_id=?"
                        " AND chosen_index IS NOT NULL ORDER BY stage_id", active.cid)
        require([r[0] for r in results] == ["Ep01Stage01", "Ep01Stage02"], "Missing settlement")
        require(active.gates == 4 and active.settlements == 2 and drops, "Incomplete gameplay")
        quest = dict(wrong=wrong, accepted=accepted, retry=retry)
        return dict(owner=active.cid, initial=initial, stages=results, waves=active.waves, hits=active.attacks,
                    pickups=len(drops), doors=active.gates, quest=quest,
                    persisted=persisted)
    finally:
        active.close()


def main():
    parser = argparse.ArgumentParser()
    for name in ("jar", "db", "resource-root", "work-dir", "classes"):
        parser.add_argument("--" + name, required=True, type=Path)
    args = parser.parse_args()
    require(__debug__, "Python optimization is not supported for QA")
    verify_seed(args.db)
    require(not args.work_dir.exists(), "A fresh output directory is required")
    with LocalServer(args.jar, args.db, args.resource_root, args.work_dir) as server:
        with local_driver(server):
            data = play(server, args.classes.resolve())
        data.update(pid=server.proc.pid, jar_sha256=sha(server.jar.read_bytes()),
                    client_kind="loopback_qa_not_windows")
    server.verify_log()
    log = (server.logs / "server.log").read_text(encoding="utf-8")
    traces = [line for line in log.splitlines() if "ChangeSector completed the pending tail once" in line]
    require(len(traces) == data["doors"] == 4, "Missing or repeated transferred load tail")
    require(sum("round=3)" in line for line in traces) == 2, "Third load of either dungeon was misclassified")
    require(not any(" WARN " in row and "0xFE97" in row for row in log.splitlines()), "False duplicate")
    data["transfer_tails"] = len(traces)
    data.update(zero_server_errors=True)
    (server.work / "journey.json").write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({k: data[k] for k in ("pid", "stages", "hits", "doors", "pickups", "zero_server_errors")}))
    print("wave_groups", len(data["waves"]), "quest_body", data["quest"]["accepted"]["request_sha256"])


if __name__ == "__main__":
    main()
