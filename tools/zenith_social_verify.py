# 【模块职责】离线对账社交、引导与自动战斗的单测和隔离游戏回环回执；不发网络请求，不读角色库。
# 【上游入口与下游输出】读取 ZenithSocialRegression 日志、已脱敏业务回执和两份 XML，打印 JSON 核验结果。
# 【线程模型与不变量】单线程只读；业务体哈希不代表密文哈希，缺字段、缺证或前后状态不符一律失败。
# 【安全修改指南（供人类与轻量 AI 阅读）】先查 --help；新协议须同时更新业务体、对向回包、库态和负例检查。

import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import struct
from xml.etree import ElementTree


def require(test, label):
    if not test:
        raise ValueError(label)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def read_data(path):
    return json.loads(path.read_text(encoding="utf-8"))


def catalog(path, expected):
    data = path.read_bytes()
    require(digest(data) == expected, "resource SHA differs")
    utf16 = data.startswith((b"\xff\xfe", b"\xfe\xff"))
    return ElementTree.fromstring(data.decode("utf-16" if utf16 else "utf-8-sig"))


def unit_log(path):
    entries = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line.startswith("{"):
            continue
        row = json.loads(line)
        for name in ("tutorial", "friend"):
            key = name + "_business_sha256"
            if key in row:
                require(name not in entries, "ambiguous unit receipt")
                entries[name] = (row[key], row["counts"])
        if row.get("result") == "PASS":
            entries["assertions"] = row["assertions"]
    require(entries.get("assertions", 0) > 0, "unit run did not pass")
    return entries


def payloads(run, opcode, direction="C2S"):
    return [bytes.fromhex(row["body"]) for row in run["trace"]
            if row["opcode"] == opcode and row["direction"] == direction]


def only(values):
    require(len(values) == 1, "expected exactly one frame")
    return values[0]


def wide(body):
    units = struct.unpack_from("<H", body)[0]
    end = 2 * units + 2
    require(units > 0 and end <= len(body) and body[end - 2:end] == b"\0\0", "bad wstring")
    value = body[2:end - 2].decode("utf-16le")
    require("\0" not in value, "embedded terminator")
    return value, body[end:]


def ordered(run, expected):
    opcodes = [int(row["opcode"], 16) for row in run["trace"]]
    require([op for op in opcodes if op in expected] == expected, "unexpected causal order")


def tutorial(run, unit, resources):
    ordered(run, [0x136A, 0xD04F, 0xF5F6, 0x136A, 0x23BB, 0x136A, 0x136A])
    report = only(payloads(run, "0xD04F"))
    require(report == only(payloads(run, "0xF5F6", "S2C")), "guide echo mismatch")
    attempts = payloads(run, "0x136A")
    require(len(attempts) == 4 and attempts[:2] == [report, report], "guide attempts")
    require(only(payloads(run, "0x23BB", "S2C")) == report, "unexpected removal echo")
    owner, tail = wide(report)
    marker, extra = wide(tail)
    require(owner and marker and not extra, "guide fields")
    foreign, other_tail = wide(attempts[2])
    other_name, unknown = wide(attempts[3])
    require(owner != foreign and other_tail == tail, "missing foreign-owner control")
    require(other_name == owner and unknown != tail, "missing other-marker control")
    require(wide(unknown) == (run["tutorial"]["other"], b""), "wrong other marker")
    root = catalog(resources / "TutorialInfo.xml", run["tutorial_catalog"])
    allowed = {node.find("Id").get("value") for node in root.findall("./TutorialInfos/item")
               if node.find("StageId").get("value") == "Ep01Stage01"}
    require(marker in allowed and run["tutorial"]["marker"] == marker, "wrong stage marker")
    require(run["tutorial"]["sql_counts"] == [0, 0, 1, 1, 1], "guide state transition")
    for key in ("foreign_count", "other_marker_count", "remove_mutations"):
        require(run["tutorial"][key] == 0, "unverified guide write")
    require(unit["tutorial"] == (digest(report), [0, 0, 1, 1]), "guide unit mismatch")
    return {"business_sha256": digest(report), "marker": marker, "mutating_opcode": "0xD04F"}


def friendship(run, unit):
    ordered(run, [0x72DA, 0xD2A3, 0x7A10, 0x72DA, 0xD2A3, 0x7A10, 0xA682, 0x1910])
    requests = payloads(run, "0xD2A3")
    require(len(requests) == 2 and requests[0] == requests[1], "different applications")
    require(payloads(run, "0x72DA") == [b"\x01", b"\x00"], "option switch not observed")
    replies = payloads(run, "0x7A10", "S2C")
    results = [struct.unpack_from("<i", body)[0] for body in replies]
    require(len(results) == 2 and results[0] != 0 and results[1] == 0, "option ineffective")
    require(replies[1][4:].startswith(requests[1]), "wrong directory response")
    require(run["friends"] == {"initial": 0, "denied": 0, "outgoing": 1, "reciprocal": 1},
            "friend relationship ledger")
    require(unit["friend"] == (digest(requests[0]), [0, 0, 1]), "application unit mismatch")
    response = only(payloads(run, "0x1910", "S2C"))
    require(struct.unpack_from("<ii", response) == (0, 2), "missing reciprocal response")
    return {"business_sha256": digest(requests[0]), "results": results}


def cards(run, resources):
    proof = run["autobattle_catalog"]
    root = catalog(resources / "AutoBattleInfo.xml", proof["sha256"]).find("AutoBattleInfo")
    entries = root.findall("./Cards/item")
    costs = {row.find("key").get("value"): int(row.find("value/BattleCost").get("value"))
             for row in entries}
    require(len(costs) == len(entries) == proof["cards"], "catalog size or duplicate key")
    moves = payloads(run, "0x034B")
    outcomes = payloads(run, "0xB87D", "S2C")
    require(len(moves) == len(outcomes) == 5, "card records missing")
    start = int(root.find("StartingBattleCost").get("value"))
    balances = [start]
    selected = set()
    for index, request in enumerate(moves):
        name, option = wide(request)
        require(option in (b"\0", b"\1"), "invalid selection")
        if index == 4:
            selected.clear()
        require((name in selected) == (option == b"\0"), "duplicate selection or refund")
        selected.symmetric_difference_update((name,))
        remaining = start - sum(costs[key] for key in selected)
        result, balance = struct.unpack("<BI", outcomes[index])
        require(result == 1 and balance == remaining, "card cost divergence")
        if index < 4:
            balances.append(remaining)
    require(run["preparation"]["budget"] == balances, "stored budget divergence")
    return {"cards": len(costs), "owner_budget": balances}


def accounting(run):
    counts = Counter(row["opcode"] for row in run["trace"] if row["direction"] == "C2S")
    audited = Counter(run["audit"]) + Counter(run["guest_audit"])
    require(counts == audited + Counter({"0xD04F": 1}), "missing business audit")
    require(run["native_request_sizes"]["0x136A"] == len(only(payloads(run, "0xD04F"))) + 3,
            "guide request lacked the native envelope")
    require(run["native_request_sizes"]["0xDDCD"] == 3, "end request was not a header-only body")
    unsolicited = sum(counts[key] for key in ("0x72DA", "0x92C8", "0x2EC2"))
    withheld = counts["0x136A"] - 1 + counts["0xDDCD"]
    require(not payloads(run, "0x29F0", "S2C"), "unverified win")
    replies = sum(1 for row in run["trace"] if row["direction"] == "S2C")
    require(replies + unsolicited + withheld == counts.total(), "reply count divergence")
    return {"c2s": counts.total(), "s2c": replies, "no_reply_type": unsolicited, "withheld": withheld}


def validate(run, unit, resources):
    require(run["result"] == "PASS" and run["exit_code"] == 0, "local game failed")
    require(run["heap_mib"] <= 512 and run["pid"] > 0, "missing runtime limits")
    require(run["assets"]["before"] == run["assets"]["after"], "changed items or wallets")
    require(run["assets"]["before"]["wallets"] == 2 and run["assets"]["before"]["stacks"] > 0,
            "missing material baselines")
    require(run["battle"]["clear_count"] == [0, 0] and run["battle"]["room_closed"], "false clear")
    require(run["preparation"]["seat_states"] == ["POSITIONED", "POSITIONED"], "unplaced team")
    profile = only(payloads(run, "0xB78B", "S2C"))
    _, tail = wide(profile[4:])
    level = struct.unpack("<I", tail)[0]
    require(level == run["preparation"]["level_sql"] > 0, "room owner level")
    require(run["attendance"] == {"same_day": [1, 1], "sql_rows": 1}, "duplicate attendance")
    require(run["ability"]["accepted"] is False, "unexpected approval")
    for key in ("before_rows", "after_rows", "granted_points"):
        require(run["ability"][key] == 0, "unearned ability")
    require(struct.unpack_from("<i", only(payloads(run, "0xD03C", "S2C")))[0] != 0, "ability accepted")
    return {"pid": run["pid"], "unit_assertions": unit["assertions"], "frames": accounting(run),
            "tutorial": tutorial(run, unit, resources), "friend": friendship(run, unit),
            "cards": cards(run, resources), "materials_sha256": run["assets"]["before"]["sha256"]}


def main():
    parser = argparse.ArgumentParser(description="离线核对合成回环证据；无需且不读取游戏数据库。")
    parser.add_argument("--unit-log", type=Path, required=True)
    parser.add_argument("--receipt", type=Path, required=True)
    parser.add_argument("--resource-root", type=Path, required=True)
    parser.add_argument("--jar", type=Path, required=True)
    args = parser.parse_args()
    run = read_data(args.receipt)
    require(digest(args.jar.read_bytes()) == run["jar"], "jar SHA differs")
    resources = args.resource_root / "Common" / "Database"
    result = validate(run, unit_log(args.unit_log), resources)
    result.update({"status": "PASS", "scope": "synthetic business receipts, not battle settlement"})
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
