# 【模块职责】定位任务嵌套目标的读写语句、筛选条件与匹配语义；将本地源码重新编译并核对冻结包。
# 【上游入口与下游输出】zenith_quest_predicates.py 提供同包 JAR，输出关键方法行号及双向类摘要。
# 【线程模型与不变量】串行测试；重编目录不加入测试运行类路径；不访问角色或业务数据库。
# 【安全修改指南（供人类与轻量 AI 阅读）】条件读法、SQL 或写入路径变化时，重新审查误判风险，不删除断言。

from __future__ import annotations

import hashlib
import os
from pathlib import Path

from zenith_source_audit import content, field, grammar, position, walk
from zenith_quest_deltas import require
import zenith_quest_verify as verify


RUNTIME = "data/dao/QuestRuntimeDao"
DAO = "data/dao/QuestDao"
RULES = "data/dao/QuestRulesDao"
INVENTORY = "data/dao/RewardInventory"
PACKETS = "protocol/QuestBusinessPackets"
SERVICE = "game/QuestSync"
SESSION = "session/Session"
FAMILIES = {
    RUNTIME, DAO, RULES, INVENTORY, PACKETS, SERVICE, SESSION,
    "world/quest/QuestXmlCorpus", "world/quest/UniversalQuestUniverse",
}


def sources():
    package = verify.PRODUCTION / "org/jfzr"
    return {name: package / (name + ".java") for name in sorted(FAMILIES)}


def method(tree, name):
    nodes = [n for n in walk(tree) if n.type == "method_declaration" and field(n, "name") == name]
    require(len(nodes) == 1, "Missing or ambiguous method " + name)
    return nodes[0]


def compact(node):
    raw = content(node)
    for child in walk(node):
        if child.type in {"line_comment", "block_comment"}:
            raw = raw.replace(content(child), "")
    return "".join(raw.split())


def probe(tree, name, present, absent=()):
    node = method(tree, name)
    tokens = compact(node)
    for phrase in present:
        require(phrase in tokens, "Missing operation in " + name + ": " + phrase)
    for phrase in absent:
        require(phrase not in tokens, "Revised guard in " + name + ": " + phrase)
    return {
        "line": position(node), "end": node.end_point.row + 1,
        "methodSha256": hashlib.sha256(node.text).hexdigest(),
    }


def check_initialization(tree):
    target = method(tree, "initialize")
    selects = [x for x in walk(target) if x.type == "if_statement" and "isBlank" in field(x, "condition")]
    require(len(selects) == 1, "Review active NPC counter filter")
    branch = selects[0]
    condition = compact(branch.child_by_field_name("condition"))
    require(condition == '(!localValue.isBlank()&&!localValue.equals("NONE"))', "NPC filter changed")
    body = compact(branch.child_by_field_name("consequence"))
    require('insertCharacterQuestObjective.setString(4,currentValue.value("Key"))' in body, "NPC ID changed")
    require('currentValue.number("Value",0L)' in body and "insertCharacterQuestObjective.addBatch()" in body,
            "NPC counter assignment changed")
    require(not branch.child_by_field_name("alternative"), "Review new alternative handling")
    return position(branch)


def consumer_report():
    trees = {name: grammar("java").parse(path.read_bytes()).root_node for name, path in sources().items()}
    require(not any(t.has_error for t in trees.values()), "Invalid Java AST")
    runtime = trees[RUNTIME]
    absent = ("SummonNpcHuntingCount",)
    initialize = probe(runtime, "initialize", (
        'child("NpcConditions").children()', 'localValue=currentValue.value("Type")',
        'currentValue.child("ApprovedStages").strings()', 'localValue.toUpperCase(Locale.ROOT)',
    ), absent)
    initialize["filter"] = check_initialization(runtime)
    ready = probe(runtime, "ready", (
        '"NpcConditions"', '"IsAllowExpirableItems"', "RewardInventory.count(",
        "remaining_count>0", 'child("Items").pairs()',
    ), (*absent, 'value("IsAllowExpirableItems")', 'child("IsAllowExpirableItems")'))
    return {
        "initialize": initialize, "ready": ready,
        "indexedGate": probe(runtime, "from", ('accept.child("InacceptableWhenCompleted").strings()',)),
        "normalGate": probe(runtime, "questHistoryFailure",
                            ('currentValue.child("InacceptableWhenCompleted").strings()',)),
        "strings": probe(trees[RULES], "strings", ("this.children.stream()", "QuestRulesDao.Value::text")),
        "itemCounter": probe(trees[INVENTORY], "count", ("SUM(stack_count)", "equipped=0", "slot_index>=0"),
                             ("expire_time",)),
        "queue": probe(trees[SESSION], "noteQuestDeath", ("questDeaths.add(npcId)",)),
        "dispatch": probe(trees[SERVICE], "drainDeaths", ("takeQuestDeaths()", "currentStage(),text)")),
        "recordKill": probe(trees[DAO], "recordKill", ("condition_type='ID'ANDcondition_key=?",
                                                       "setString(3,localRecordKillKey)")),
        "collectible": probe(runtime, "appendRuleCollectibles",
                             ("!needed.containsKey(id)", "npc.equals(key)", "rank.equalsIgnoreCase(key)")),
        "wireCounter": probe(trees[PACKETS], "remainingKillObjectives", (
            '"SummonNpcHuntingCount"', "currentOrderedLookup.put(currentText,Long.valueOf(0L))",
        )),
    }


def compile_inputs(work, label, jar, libs, inputs):
    output = work / label
    output.mkdir()
    empty = output / "no-implicit-sources"
    empty.mkdir()
    command = [
        verify.jdk("javac"), "-J-Xmx512m", "-J-XX:ActiveProcessorCount=1", "-J-Dfile.encoding=UTF-8",
        "--release", "21", "-encoding", "UTF-8", "-proc:none", "-implicit:none", "-sourcepath", str(empty),
        "-d", str(output), "-cp", os.pathsep.join(map(str, (jar, *libs))), *map(str, inputs),
    ]
    log = verify.run(work, "compile-" + label, command)
    prefix = output / "org/jfzr"
    classes = {p.relative_to(prefix).as_posix()[:-6]: verify.sha256(p) for p in output.rglob("*.class")}
    return {"compile": log, "classes": classes}


def rebuild(work, jar, libs, application):
    before = {name: verify.sha256(path) for name, path in sources().items()}
    result = compile_inputs(work, "recompiled", jar, libs, sources().values())
    expected = {name: digest for name, digest in application.items() if name.split("$")[0] in FAMILIES}
    require({name.split("$")[0] for name in expected} == FAMILIES, "Missing source family in JAR")
    require(result["classes"] == expected, "Frozen source and class families differ")
    result["sourceSha256"] = {name: verify.sha256(path) for name, path in sources().items()}
    require(before == result["sourceSha256"], "Production source changed during compilation")
    result["compilerSha256"] = verify.sha256(Path(verify.jdk("javac")).resolve())
    result["methods"] = consumer_report()
    return result
