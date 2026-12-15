# 【模块职责】逐次重算 0x0138 的服务器状态差分，不把两个独立角色的初始等级和物品实例强行配平。
# 【上游入口与下游输出】由 zenith_quest_pair 传入内存通道与回环 TCP 的查询快照，返回差分、实例和回包对账。
# 【线程模型与不变量】只操作冻结记录；拒绝旧 UID 变更、库存消失、错误奖励、重放二发或非整数数值。
# 【安全修改指南（供人类与轻量 AI 阅读）】变更测试任务或协议后运行 zenith_quest_pair.py 的正反例矩阵。

from __future__ import annotations

import hashlib
import json
import struct


QUEST = "Ep01Stage01_001"
ARMOR = "quest_reward_equip_Ep01Stage02_002_WA_UPPER"
POTION = "ep_1_healthpotion_1"
WALLET = ("level", "exp", "gold", "dia")
INVENTORY = ("id", "item_serial", "item_serial_hi", "item_id", "quantity", "tab", "slot")
WIRE = ("serial", "hash", "stack", "delta", "tab", "slot")


def require(check, label):
    if not check:
        raise ValueError(label)


def identical(left, right, label):
    require(json.dumps(left, sort_keys=True) == json.dumps(right, sort_keys=True), label)


def positive(value):
    return type(value) is int and value > 0


def wide(text):
    data = (text + chr(0)).encode("utf-16-le")
    return struct.pack("<H", len(data) // 2) + data


def body_sha(selected):
    body = wide(QUEST) + wide(selected) + bytes(1)
    return hashlib.sha256(body).hexdigest()


def item_hash(name):
    number = 0
    for unit, in struct.iter_unpack("<H", name.encode("utf-16-le")):
        number = (number * 65599 + unit) % (1 << 32)
    return number


def inventory(rows):
    by_id = {}
    serials = set()
    occupied = set()
    for raw in rows:
        require(type(raw) is list and len(raw) == len(INVENTORY), "Inventory row width")
        uid, low, high, name, quantity, tab, slot = raw
        require(positive(uid) and positive(low) and positive(quantity), "Bad inventory identity")
        require(type(high) is int and 0 <= high < 1 << 32 and low < 1 << 32, "Bad serial words")
        require(type(name) is str and name and chr(0) not in name, "Bad item ID")
        require(type(tab) is int and type(slot) is int, "Bad inventory position")
        require(uid not in by_id and (low, high) not in serials, "Repeated inventory identity")
        if slot >= 0:
            require((tab, slot) not in occupied, "Duplicate bag position")
            occupied.add((tab, slot))
        by_id[uid] = raw
        serials.add((low, high))
    return by_id


def wallet(state):
    row, = state["wallet"]
    require(len(row) == 4 and all(type(entry) is int and entry >= 0 for entry in row), "Wallet shape")
    return dict(zip(WALLET, row, strict=True))


def columns(entries, keys):
    result = []
    for entry in entries:
        result.append([entry[name] for name in keys])
    return result


def unit_state(state):
    meta = state["summary"]
    raw = columns(state["inventory"], INVENTORY)
    return {
        "inventory": raw,
        "history": [row["entry"].split(":", 2) for row in state["history"]],
        "events": [[row["selected"]] for row in state["events"]],
        "state": [] if meta["state"] is None else [[meta["state"]]],
        "wallet": [[meta[key] for key in WALLET]],
    }


def changes(old, new):
    prior = inventory(old["inventory"])
    current = inventory(new["inventory"])
    require(set(prior) <= set(current), "Existing inventory item removed")
    totals = {ARMOR: 0, POTION: 0}
    affected = []
    packets = []
    for uid, item in sorted(current.items()):
        previous = prior.get(uid)
        if previous == item:
            continue
        _, serial, high, name, count, tab, slot = item
        require(name in totals and tab >= 0 and slot >= 0, "Unexpected item movement")
        delta = count
        if previous is not None:
            identical(previous[:4] + previous[5:], item[:4] + item[5:], "Inventory identity drift")
            delta -= previous[4]
        require(delta > 0, "Non-positive acquisition")
        totals[name] += delta
        packets.append([uid, item_hash(name), count, delta, tab, slot])
        affected.append({
            "id": uid, "item_serial": serial, "item_serial_hi": high, "item_id": name,
            "quantity": count, "added": delta, "tab": tab, "slot": slot, "newUid": previous is None,
        })
    return totals, affected, packets


def projection(old, new):
    prior = wallet(old)
    current = wallet(new)
    totals, affected, packets = changes(old, new)
    delta = {key: current[key] - prior[key] for key in WALLET}
    delta["inventory"] = totals
    for field in ("history", "events"):
        delta[field] = len(new[field]) - len(old[field])
    return delta, affected, packets


def transition(before, after, frames):
    identical(before["state"], [["COMPLETABLE"]], "Not ready")
    identical(before["history"], [], "Pre-existing history")
    identical(before["events"], [], "Pre-existing completion event")
    identical(after["state"], [], "Quest stayed active")
    identical(after["history"], [["COMPLETED", ARMOR, "quest-submit-0x0138"]], "Reward history")
    identical(after["events"], [[ARMOR]], "Reward event")
    observed, rows, expected_frames = projection(before, after)
    identical(sorted(frames), expected_frames, "Wire does not match authoritative rows")
    return {
        "before": projection(before, before)[0],
        "after": observed,
        "initialWallet": wallet(before),
        "finalWallet": wallet(after),
        "initialRows": len(before["inventory"]),
        "affected": rows,
        "decoded0xED8C": frames,
    }


def expected(claim):
    credit = claim["credit"]
    require(positive(credit["base"]) and positive(credit["multiplier"]), "Invalid configured credit")
    identical(credit["amount"], credit["base"] * credit["multiplier"], "Experience multiplier")
    identical(credit["count"], 1, "Experience count")
    identical(claim["inventory"], {ARMOR: 1, POTION: 3}, "Unexpected configured rewards")
    require(positive(claim["gold"]), "Unexpected configured gold")
    return {
        "level": 0, "exp": credit["amount"], "gold": claim["gold"], "dia": 0,
        "history": 1, "events": 1, "inventory": claim["inventory"],
    }


def verify_request(request, selected, error):
    identical(request["selected"], selected, "Incorrect choice")
    identical(request["bodySha256"], body_sha(selected), "Unit request digest")
    identical(request["rejection"], [error] if error else [], "Unit rejection")
    identical(request["acquired"], 0 if error else 2, "Unit delivery count")
    require(positive(request["frames"]), "Missing unit response")


def unit_case(case, rollback, high_control):
    role = case["role"]
    require(positive(role["owner"]) and positive(role["level"]), "Missing synthetic owner")
    identical(role["quest"], QUEST, "Wrong unit quest")
    identical(role["class"], 27, "Wrong unit class")
    requests = case["requests"]
    db = case["db"]
    verify_request(requests["wrong"], POTION, 5)
    verify_request(requests["valid"], ARMOR, 0)
    verify_request(requests["repeat"], ARMOR, 3)
    identical(db["wrong"], db["before"], "Unit wrong-choice mutation")
    identical(db["repeat"], db["valid"], "Unit repeated submission mutation")
    if rollback:
        verify_request(requests["rollback"], ARMOR, 3)
        identical(db["rollback"], db["before"], "Partial reward after transaction failure")
    wire = columns(case["decoded0xED8C"], WIRE)
    state = transition(unit_state(db["before"]), unit_state(db["valid"]), wire)
    identical(db["valid"]["credit"], case["expectedFromStaticSeed"]["credit"], "Credit ledger")
    identical(state["after"], expected(case["expectedFromStaticSeed"]), "Unit differential")
    if high_control:
        for item in state["affected"]:
            require(item["id"] > 1 << 32 and item["id"] != item["item_serial"], "Missing UID offset")
    state["request_sha256"] = requests["valid"]["bodySha256"]
    return state


def tcp_case(journey):
    require(positive(journey["owner"]) and positive(journey["pid"]), "Missing TCP owner or PID")
    identical(journey["zero_server_errors"], True, "Server errors")
    identical(journey["client_kind"], "loopback_qa_not_windows", "Not loopback QA")
    records = journey["quest"]
    wrong, valid, retry = records["wrong"], records["accepted"], records["retry"]
    for row, selected, code in [(wrong, POTION, 5), (valid, ARMOR, 0), (retry, ARMOR, 3)]:
        identical(row["request_sha256"], body_sha(selected), "TCP body digest mismatch")
        identical(row["rejection"], code, "TCP rejection code")
        require(positive(row["frames"]), "Empty TCP reply")
        if code:
            identical(row["changes"], [], "Acquisition during rejection")
            identical(row["before"], row["after"], "Rejected TCP request mutated state")
    identical(wrong["after"], valid["before"], "Pre-submit TCP discontinuity")
    identical(valid["after"], retry["before"], "Post-submit TCP discontinuity")
    identical(retry["after"], journey["persisted"], "Persisted state differs")
    state = transition(valid["before"], valid["after"], valid["changes"])
    state["request_sha256"] = valid["request_sha256"]
    negative = {
        "request_sha256": wrong["request_sha256"],
        "before": projection(wrong["before"], wrong["before"])[0],
        "after": projection(wrong["before"], wrong["after"])[0],
    }
    return state, negative
