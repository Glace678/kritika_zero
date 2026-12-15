# 【模块职责】独立从 0x0138 测试日志重建逐次库存、历史、一次性事件、经验和 0xED8C 物品收据。
# 【上游入口与下游输出】由 zenith_quest_verify 调用；对照静态奖励规则、编译类和两个 JVM 的内存通道日志。
# 【线程模型与不变量】离线只读；未观测的 TCP、登录和完整战斗不能由本测试推定。
# 【安全修改指南（供人类与轻量 AI 阅读）】改协议或奖励时需复核请求摘要、64 位 UID、高位错开、回放和终点回滚。

from __future__ import annotations

from collections import defaultdict
import hashlib
import json
import struct
from xml.etree import ElementTree

from zenith_quest_provenance import readonly, value


PROOF_CLASSES = (
    "game/QuestSync", "data/dao/QuestRuntimeDao", "data/dao/QuestRulesDao",
    "data/dao/RewardInventory", "protocol/QuestCodec", "protocol/InventoryItemBusiness",
    "world/quest/QuestCompletionRegression",
)
ROW_TYPES = {"snapshot", "inventory", "archive", "event", "license", "credit", "wire"}


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def parse_fields(line):
    row = {}
    for pair in line.split():
        key, raw = pair.split("=", 1)
        if key in row:
            raise ValueError("Duplicate evidence field: " + key)
        if key == "rejection" or raw in ("true", "false", "null"):
            row[key] = json.loads(raw)
        else:
            row[key] = int(raw) if raw.isdecimal() and len(raw) <= 20 else raw
    return row


def append_record(records, line):
    label, _, text = line.partition(" ")
    if line.startswith("owner=") and " phase=" in line:
        label = "request"
        text = line
    elif label not in ROW_TYPES:
        return
    row = parse_fields(text)
    owner = row.pop("owner")
    phase = row.pop("phase")
    records[owner][phase][label].append(row)


def load(path, fault):
    log = path.read_text(encoding="utf-8")
    records = defaultdict(lambda: defaultdict(lambda: defaultdict(list)))
    roles = {}
    starts = []
    for line in log.splitlines():
        if line.startswith("test=QuestSync.complete "):
            starts.append(parse_fields(line))
        elif line.startswith("owner=") and " syntheticGoalInputs=" in line:
            role = parse_fields(line)
            roles[role["owner"]] = role
        else:
            append_record(records, line)
    if len(starts) != 1 or set(records) != set(roles) or len(records) != (1 if fault else 2):
        raise ValueError("Missing or duplicated service receipts")
    if log.count(" ERROR ") != int(fault) or ("quest-regression-after-two-items-and-history" in log) != fault:
        raise ValueError("Unexplained service error or missing forced rollback")
    marker = "questRollbackRegression=passed" if fault else "questCompletionRegression=passed"
    if log.count(marker) != 1:
        raise ValueError("Service test did not complete")
    return starts[0], roles, records


def encoded_string(text):
    payload = text.encode("utf-16-le") + bytes(2)
    return struct.pack("<H", len(payload) // 2) + payload


def request_hash(quest, selected):
    payload = encoded_string(quest) + encoded_string(selected) + bytes(1)
    return hashlib.sha256(payload).hexdigest()


def item_hash(identifier):
    result = 0
    for code, in struct.iter_unpack("<H", identifier.encode("utf-16-le")):
        result = (65599 * result + code) & 0xFFFFFFFF
    return result


def reward_map(root, name):
    return {
        value(row, "key"): int(value(row, "value"))
        for row in root.findall("CompleteReward/" + name + "/item")
    }


def expected_credit(seed, role, selected):
    query = """
        SELECT q.definition_xml, r.exp, r.gold, g.value FROM quest_rule_definition q
        JOIN quest_reward_by_level r ON q.level=r.level
        JOIN gameplay_setting g ON g.key='progression.experience_multiplier'
        WHERE q.quest_id=?
    """
    with readonly(seed) as db:
        raw, base, gold, multiplier = db.execute(query, (role["quest"],)).fetchone()
    rule = ElementTree.fromstring(raw)
    reward = rule.find("CompleteReward")
    if float(value(reward, "ExpRate") or 0) > 0:
        raise ValueError("Rate-based XP requires a different reference")
    base += int(value(reward, "BonusExp") or 0)
    gold += int(value(reward, "Gold") or 0)
    fixed = reward_map(rule, "ItemsToGive")
    fixed[selected] = reward_map(rule, "SelectableItems")[selected]
    credit = {"base": base, "multiplier": int(multiplier), "amount": base * int(multiplier), "count": 1}
    return {"inventory": fixed, "credit": credit, "gold": gold}


def database(phase):
    state, = phase["snapshot"]
    credit, = phase["credit"]
    if state["rows"] != len(phase["inventory"]) or state["history"] != len(phase["archive"]):
        raise ValueError("Inconsistent inventory or history count")
    if state["events"] != len(phase["event"]):
        raise ValueError("Inconsistent reward count")
    return {
        "summary": state, "credit": credit, "inventory": phase["inventory"],
        "history": phase["archive"], "events": phase["event"], "licenses": phase["license"],
    }


def verify_inventory(actual, wire, reference):
    expected_wire = []
    totals = defaultdict(int)
    for item in actual:
        quantity = item["quantity"]
        totals[item["item_id"]] += quantity
        expected_wire.append({
            "serial": item["id"], "hash": item_hash(item["item_id"]),
            "stack": quantity, "delta": quantity, "tab": item["tab"], "slot": item["slot"],
        })
    from operator import itemgetter
    by_uid = itemgetter("serial")
    if totals != reference or sorted(wire, key=by_uid) != sorted(expected_wire, key=by_uid):
        raise ValueError("Inventory and wire data differ")
    if len({row["id"] for row in actual}) != len(actual):
        raise ValueError("Repeated inventory UID")


def verify_owner(seed, role, phases, fault):
    expected_rejections = {"wrong": [5], "valid": [], "repeat": [3]}
    if fault:
        expected_rejections["rollback"] = [3]
    if set(phases) != {"before", *expected_rejections}:
        raise ValueError("Unexpected service phases")
    states = {name: database(phase) for name, phase in phases.items()}
    requests = {}
    for phase, rejection in expected_rejections.items():
        request, = phases[phase]["request"]
        requests[phase] = request
        if request["bodySha256"] != request_hash(role["quest"], request["selected"]):
            raise ValueError("Quest body digest differs")
        if request["rejection"] != rejection or request["acquired"] != len(phases[phase]["wire"]):
            raise ValueError("Unexpected service result")
        if rejection and phases[phase]["wire"]:
            raise ValueError("Unexpected item publication on failure")
    if requests["repeat"]["bodySha256"] != requests["valid"]["bodySha256"]:
        raise ValueError("Replay must use the same submission")
    if requests["wrong"]["bodySha256"] == requests["valid"]["bodySha256"]:
        raise ValueError("Negative control must change the reward choice")
    before = states["before"]
    success = states["valid"]
    if before["inventory"] or before["history"] or before["events"] or before["summary"]["state"] != "COMPLETABLE":
        raise ValueError("Expected a ready and unrewarded fixture")
    if states["wrong"] != before or states["repeat"] != success or (fault and states["rollback"] != before):
        raise ValueError("Negative control changed state")
    selected = requests["valid"]["selected"]
    claim = expected_credit(seed, role, selected)
    gold_delta = success["summary"]["gold"] - before["summary"]["gold"]
    if success["credit"] != claim["credit"] or gold_delta != claim["gold"]:
        raise ValueError("Currency or experience credit differs")
    if success["summary"]["exp"] - before["summary"]["exp"] != claim["credit"]["amount"]:
        raise ValueError("Unexpected experience delta")
    if success["history"] != [{"entry": f"COMPLETED:{selected}:quest-submit-0x0138"}]:
        raise ValueError("Unexpected quest history")
    if success["events"] != [{"selected": selected}]:
        raise ValueError("Unexpected completion event")
    verify_inventory(success["inventory"], phases["valid"]["wire"], claim["inventory"])
    return {
        "role": role, "db": states, "requests": requests, "expectedFromStaticSeed": claim,
        "decoded0xED8C": phases["valid"]["wire"],
    }


def report(work, seed, compiled=None):
    classes = work / "classes/org/jfzr"
    if compiled is None:
        compiled = {name: sha256(classes / (name + ".class")) for name in PROOF_CLASSES}
    result = {
        "scope": "QuestSync.complete business body, isolated SQLite and EmbeddedChannel only. No TCP.",
        "classes": compiled,
    }
    for name, fault in (("completion", False), ("rollback", True)):
        log = work / (name + ".log")
        process, roles, records = load(log, fault)
        cases = [verify_owner(seed, role, records[key], fault) for key, role in roles.items()]
        result[name] = {"process": process, "logSha256": sha256(log), "cases": cases}
    return result
