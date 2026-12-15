# 【模块职责】在只读回执的深拷贝内改变单一证据，确认配对器会拒绝伪一致。
# 【上游入口与下游输出】由 zenith_quest_pair 调用，返回各反例的实际拒绝原因。
# 【线程模型与不变量】无文件写入、无数据库和网络；修改成功态时连同重试和重读一起变换。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增证据列要加入对应负对照，不能把意外异常算作拒绝通过。

from copy import deepcopy


def rewrite_success(journey, alter):
    states = journey["quest"]
    for row in (states["accepted"]["after"], states["retry"]["before"], states["retry"]["after"],
                journey["persisted"]):
        alter(row)


def set_path(root, path, value):
    target = root
    for key in path[:-1]:
        target = target[key]
    target[path[-1]] = value


def tcp_mutations():
    return [
        ("artifact", ("jar_sha256",), "changed", "TCP used a different artifact"),
        ("serverError", ("zero_server_errors",), False, "Server errors"),
        ("boolAsNumber", ("quest", "accepted", "rejection"), False, "TCP rejection code"),
        ("body", ("quest", "accepted", "request_sha256"), "changed", "TCP body digest mismatch"),
        ("replayBody", ("quest", "retry", "request_sha256"), "changed", "TCP body digest mismatch"),
        ("negativeBody", ("quest", "wrong", "request_sha256"), "changed", "TCP body digest mismatch"),
        ("wrongCode", ("quest", "wrong", "rejection"), 3, "TCP rejection code"),
        ("wrongDelivery", ("quest", "wrong", "changes"), [[1]], "Acquisition during rejection"),
        ("replayCode", ("quest", "retry", "rejection"), 0, "TCP rejection code"),
        ("replayWrite", ("quest", "retry", "after", "state"), [["ACCEPTED"]],
         "Rejected TCP request mutated state"),
        ("reopenDiffers", ("persisted", "history"), [], "Persisted state differs"),
        ("replyMissing", ("quest", "accepted", "frames"), 0, "Empty TCP reply"),
        ("packetUid", ("quest", "accepted", "changes", 0, 0), 0, "Wire does not match authoritative rows"),
        ("packetHash", ("quest", "accepted", "changes", 0, 1), 0, "Wire does not match authoritative rows"),
        ("packetStack", ("quest", "accepted", "changes", 0, 2), 0, "Wire does not match authoritative rows"),
        ("packetDelta", ("quest", "accepted", "changes", 0, 3), 0, "Wire does not match authoritative rows"),
        ("packetSlot", ("quest", "accepted", "changes", 0, 5), -1, "Wire does not match authoritative rows"),
    ]


def service_mutations():
    role = ("completion", "cases", 0)
    return [
        ("classDigest", ("classes", "game/QuestSync"), "changed", "Required business bytecode mismatch"),
        ("unitPid", ("completion", "process", "pid"), 0, "Missing or reused PID"),
        ("unitBody", role + ("requests", "valid", "bodySha256"), "changed", "Unit request digest"),
        ("unitSelection", role + ("requests", "valid", "selected"), "other", "Incorrect choice"),
        ("wrongMutation", role + ("db", "wrong", "summary", "gold"), 9, "Unit wrong-choice mutation"),
        ("extraReward", role + ("db", "repeat", "events"), [], "Unit repeated submission mutation"),
        ("unitFrame", role + ("decoded0xED8C", 0, "serial"), 0, "Wire does not match authoritative rows"),
        ("rollback", ("rollback", "cases", 0, "db", "rollback", "summary", "exp"), 7,
         "Partial reward after transaction failure"),
    ]


def success_mutations():
    return [
        ("gold", ("wallet", 0, 2), -1, "Wallet shape"),
        ("exp", ("wallet", 0, 1), 4294967295, "Measured differential disagrees with static credit"),
        ("walletType", ("wallet", 0, 3), False, "Wallet shape"),
        ("badReward", ("history", 0, 1), "other", "Reward history"),
        ("badSource", ("history", 0, 2), "other", "Reward history"),
        ("missingEvent", ("events",), [], "Reward event"),
        ("stillReady", ("state",), [["COMPLETABLE"]], "Quest stayed active"),
        ("countMismatch", ("inventory", -1, 4), 999, "Wire does not match authoritative rows"),
        ("serialWidth", ("inventory", -1, 2), 1 << 33, "Bad serial words"),
    ]


def expect_rejection(results, label, reason, check, args):
    try:
        check(*args)
    except ValueError as error:
        if str(error) != reason:
            raise ValueError(f"Unexpected failure for {label}: {error}") from error
        results[label] = str(error)
        return
    raise ValueError("Modified evidence accepted: " + label)


def run_controls(check, unit, journey, digest, keys):
    results = {}
    for label, path, value, expected in tcp_mutations():
        altered = deepcopy(journey)
        set_path(altered, path, value)
        expect_rejection(results, label, expected, check, (unit, altered, digest, keys))
    for label, path, value, expected in service_mutations():
        altered = deepcopy(unit)
        set_path(altered, path, value)
        expect_rejection(results, label, expected, check, (altered, journey, digest, keys))
    for label, path, value, expected in success_mutations():
        altered = deepcopy(journey)
        rewrite_success(altered, lambda state: set_path(state, path, value))
        expect_rejection(results, label, expected, check, (unit, altered, digest, keys))
    altered = deepcopy(journey)
    rewrite_success(altered, lambda state: state["inventory"].append(state["inventory"][-1]))
    expect_rejection(results, "duplicateUid", "Repeated inventory identity", check,
                     (unit, altered, digest, keys))
    return results
