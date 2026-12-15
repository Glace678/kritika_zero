# 【模块职责】对照现有任务 DAO 的真实条件白名单，分开统计直接不支持和仅因前置不可达的规则。
# 【上游入口与下游输出】从只读静态种子读 quest_rule_definition，从 Java AST 提取 Set.of，返回脱敏诊断。
# 【线程模型与不变量】单进程、不发送游戏请求、不修改任务或角色；字段识别和图可达都不是可玩性证明。
# 【安全修改指南（供人类与轻量 AI 阅读）】随 zenith_quest_verify.py 运行，变更 DAO 结构后先重审来源与锚点。

from __future__ import annotations

from collections import Counter, defaultdict
from contextlib import closing
from dataclasses import dataclass
import hashlib
import json
from pathlib import Path
import sqlite3
from xml.etree import ElementTree

from readability_lint import grammar
from zenith_source_audit import content, field, method_name, walk


@dataclass(frozen=True)
class GuardedRule:
    category: str
    required: frozenset[str]
    alternatives: frozenset[str]
    conditions: frozenset[str]
    rewards: frozenset[str]
    accept_classes: frozenset[str] = frozenset()
    complete_classes: frozenset[str] = frozenset()

    def permits_fixed_class(self, profession):
        accepts = not self.accept_classes or profession in self.accept_classes
        completes = not self.complete_classes or profession in self.complete_classes
        return accepts and completes


def label(node, values):
    if node.parent.type == "variable_declarator" and field(node.parent, "name") == "KNOWN_ACCEPT_FIELDS":
        return "indexedAccept"
    if field(node.parent, "name") != "contains":
        return None
    method = method_name(node)
    if method == "ready":
        return "complete" if "StageConditions" in values else "stage"
    return {
        "questRequirementsFailure": "accept",
        "meaningful": "empty",
        "verifyKnownQuestRewards": "rewards",
    }.get(method)


def read_guards(source):
    code = source.read_bytes()
    tree = grammar("java").parse(code)
    if tree.root_node.has_error:
        raise ValueError("Quest runtime source failed to parse")
    guards = {}
    for node in walk(tree.root_node):
        if node.type != "method_invocation" or field(node, "name") != "of" or field(node, "object") != "Set":
            continue
        arguments = node.child_by_field_name("arguments").named_children
        literals = [content(value) for value in arguments if value.type == "string_literal"]
        values = sorted(json.loads(value) for value in literals)
        name = label(node, values)
        if not name:
            continue
        if not values or len(literals) != len(arguments) or name in guards:
            raise ValueError("Review ambiguous guard: " + name)
        guards[name] = {"fields": values, "line": node.start_point.row + 1, "method": method_name(node)}
    if guards["indexedAccept"]["fields"] != guards["accept"]["fields"]:
        raise ValueError("Acceptance guards disagree")
    for key in ("complete", "stage", "empty", "rewards"):
        if not guards[key]["fields"]:
            raise ValueError("Missing quest guard: " + key)
    return guards, hashlib.sha256(code).hexdigest()


def unsupported(root, allowed, path, name):
    result = set()
    for entry in root.findall(path):
        meaningful = len(entry) > 0 or entry.get("value", "") not in allowed["empty"]
        if entry.tag not in allowed[name] and meaningful:
            result.add(name + "." + entry.tag)
    return frozenset(result)


def condition_strings(root, key, phase="AcceptCondition"):
    values = (entry.get("value", "") for entry in root.findall(phase + "/" + key + "/*"))
    return frozenset(value for value in values if value.strip())


def guarded_rule(category, definition, allowed):
    root = ElementTree.fromstring(definition)
    conditions = unsupported(root, allowed, "AcceptCondition/*", "accept")
    conditions |= unsupported(root, allowed, "CompleteCondition/*", "complete")
    conditions |= unsupported(root, allowed, "CompleteCondition/StageConditions/*/value/*", "stage")
    rewards = unsupported(root, allowed, "AcceptReward/*", "rewards")
    rewards |= unsupported(root, allowed, "CompleteReward/*", "rewards")
    required = condition_strings(root, "PrecedingQuests")
    alternatives = condition_strings(root, "PrecedingQuestsTypeOr")
    accept = condition_strings(root, "Classes")
    complete = condition_strings(root, "Classes", "CompleteCondition")
    return GuardedRule(category, required, alternatives, conditions, rewards, accept, complete)


def read_rules(seed, guards):
    if seed.name != "static-only.db" or not seed.is_file():
        raise ValueError("Use only a static-only.db seed")
    allowed = {name: frozenset(value["fields"]) for name, value in guards.items()}
    sql = "SELECT quest_id, category, definition_xml FROM quest_rule_definition ORDER BY quest_id"
    rules = {}
    with closing(sqlite3.connect(seed.resolve().as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        db.execute("PRAGMA query_only=ON")
        for identifier, category, definition in db.execute(sql):
            if identifier in rules:
                raise ValueError("Duplicate rule: " + identifier)
            rules[identifier] = guarded_rule(category, definition, allowed)
    return rules


def reached(rules, omitted):
    current = set()
    pending = set(rules) - omitted
    while pending:
        accepted = set()
        for key in pending:
            rule = rules[key]
            if not rule.required <= current:
                continue
            if not rule.alternatives or not rule.alternatives.isdisjoint(current):
                accepted.add(key)
        if not accepted:
            break
        current.update(accepted)
        pending.difference_update(accepted)
    return current


def negative_controls():
    empty = frozenset()
    rules = {}
    for key, required, options in [
        ("A", "", ""), ("B", "C", ""), ("C", "B", ""), ("D", "A", "BE"), ("E", "", "AZ"), ("F", "Z", "A"),
    ]:
        rules[key] = GuardedRule("TEST", frozenset(required), frozenset(options), empty, empty)
    if reached(rules, set()) != {"A", "D", "E"} or reached(rules, {"E"}) != {"A"}:
        raise ValueError("AND/OR fixed-point self-test failed")
    restricted = GuardedRule("TEST", empty, empty, empty, empty, frozenset("AB"), frozenset("BC"))
    for profession in ("A", "B", "C", "D"):
        if restricted.permits_fixed_class(profession) != (profession == "B"):
            raise ValueError("Acceptance and completion must both allow this fixed class")


def fixed_class_view(seed, rules, omitted, unfiltered):
    with closing(sqlite3.connect(seed.resolve().as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        db.execute("PRAGMA query_only=ON")
        professions = tuple(db.execute("SELECT CAST(ClassType AS INTEGER), Id FROM ClassInfo ORDER BY 1"))
    if [number for number, _ in professions] != list(range(1, 33)):
        raise ValueError("Review ClassInfo identities")
    union = set()
    counts = {}
    for number, profession in professions:
        excluded = {key for key, entry in rules.items() if not entry.permits_fixed_class(profession)}
        eligible = reached(rules, omitted | excluded)
        if not eligible <= unfiltered:
            raise ValueError("Fixed-class result exceeded its base population")
        union.update(eligible)
        counts[number] = {"class": profession, "count": len(eligible)}
    return {
        "scope": "Fixed class filter at accept and complete, without promotion, level or actual play.",
        "byClassType": counts,
        "union": len(union),
        "excludedForEveryFixedClass": sorted(unfiltered - union),
    }


def categories(rules, direct, reachable):
    counts = defaultdict(Counter)
    for key, rule in rules.items():
        counts[rule.category]["enabled"] += 1
        if key in direct:
            counts[rule.category]["unsupported"] += 1
        elif key in reachable:
            counts[rule.category]["reachable"] += 1
        else:
            counts[rule.category]["blocked"] += 1
    names = ("enabled", "unsupported", "blocked", "reachable")
    return {category: {name: data[name] for name in names} for category, data in counts.items()}


def projections(rules, why, original):
    rows = {}
    for tag in sorted(set().union(*why.values())):
        affected = {key for key, reasons in why.items() if tag in reasons}
        still_blocked = {key for key, reasons in why.items() if reasons != {tag}}
        extra = reached(rules, still_blocked) - original
        rows[tag] = {
            "direct": len(affected),
            "additionalGraphCandidatesIfRecognisedAlone": len(extra),
            "additionalByCategory": dict(Counter(rules[key].category for key in extra)),
        }
    return rows


def report(seed: Path, source: Path):
    negative_controls()
    guards, digest = read_guards(source)
    rules = read_rules(seed, guards)
    pure = reached(rules, set())
    why = {key: rule.conditions for key, rule in rules.items() if rule.conditions}
    rewards = {key: rule.rewards for key, rule in rules.items() if rule.rewards}
    possible = reached(rules, set(why))
    both = reached(rules, set(why) | set(rewards))
    counts = (len(rules), len(pure), len(why), len(possible))
    if counts != (2067, 2065, 400, 1516):
        raise ValueError(f"Guard snapshot changed, review static sources and DAO before updating: {counts}")
    return {
        "scope": "Field guards and prerequisite shape only. No player, class, stage, award or playthrough proof.",
        "source": {"file": source.name, "sha256": digest, "guards": guards},
        "enabled": len(rules),
        "reachedBeforeFilters": len(pure),
        "unsupportedConditions": len(why),
        "conditionShapeRecognised": len(rules) - len(why),
        "prerequisiteBlockedAfterConditionFilter": len(rules) - len(why) - len(possible),
        "reachedAfterConditionFilter": len(possible),
        "unsupportedRewards": len(rewards),
        "reachedAfterBothFilters": len(both),
        "fixedClassProjection": fixed_class_view(seed, rules, set(why) | set(rewards), both),
        "byCategoryConditions": categories(rules, set(why), possible),
        "conditionFields": projections(rules, why, possible),
        "rewardFieldCounts": dict(Counter(tag for tags in rewards.values() for tag in tags)),
        "unsupportedById": {key: sorted(value) for key, value in why.items()},
        "rewardUnsupportedById": {key: sorted(value) for key, value in rewards.items()},
        "prerequisiteBlockedIds": sorted(set(rules) - set(why) - possible),
    }
