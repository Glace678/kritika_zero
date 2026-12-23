"""【模块职责】从只读静态目录计算原有 P10 关卡路线、经验和通关金币，不产生玩家记录。
【上游入口与下游输出】p10_economy_catalog.build_route → 原路线行、原等级上限、经验倍率与等级曲线。
【线程模型与不变量】连接由调用方提供；不写库、不改职业、经验、掉落或奖励公式。
【安全修改指南】核对原始静态表与完整路线逐行结果，不用缩短流程调整难度。
"""

from collections import Counter
from dataclasses import dataclass
from fractions import Fraction
from functools import lru_cache
import math
import re
import xml.etree.ElementTree as ET


TARGET_LEVEL = 70


ROUTE_STAGE_ID = re.compile(r"Ep\d\dStage[0-9A-F]{2}|Rg07(?:Stage\d\d|_St\d\d)|Rg08_St\d\d")


PAIR = re.compile(r"\(\s*(\d+)\s*,\s*(\d+)\s*\)")


GEAR_PLANS = (
    (15, 3, "RARE", 420),
    (35, 6, "LEGENDARY", 570),
    (55, 9, "LEGENDARY", 710),
    (70, 15, "LEGENDARY", 850),
)


@dataclass(frozen=True)
class Stage:
    identifier: str
    level: int
    low: int
    high: int
    spawn_count: int
    rule: str


@dataclass
class Progress:
    level: int = 1
    experience: int = 0

    def grant(self, amount, requirements):
        self.experience += amount
        while self.level < TARGET_LEVEL and self.experience >= requirements[self.level]:
            self.experience -= requirements[self.level]
            self.level += 1


def int_pair(text):
    match = PAIR.fullmatch(text or "")
    if not match:
        raise ValueError(f"Missing or invalid catalog interval: {text!r}")
    lower, upper = map(int, match.groups())
    if lower > upper:
        raise ValueError(f"Reversed interval: {text!r}")
    return lower, upper


def xml_value(node, name, default=None):
    element = node.find(name)
    if element is None:
        return default
    return element.attrib["value"]


def settings(connection):
    rows = connection.execute("""
        SELECT key,value FROM gameplay_setting
        WHERE key IN ('progression.max_level','progression.experience_multiplier')
    """)
    return {key: int(value) for key, value in rows}


def eligible_mob(row):
    identifier, race, ignorable, ai_script, hp_gauge, give_exp = row
    grants_xp = str(give_exp).lower() != "false"
    is_combat = race != "Destructibleobject" and ai_script != "AI_Object"
    is_damaging = ai_script != "AI_Dummy" or bool(hp_gauge)
    return identifier, grants_xp and is_combat and is_damaging and str(ignorable).lower() not in (
        "true",
        "1",
    )


def stage_spawns(connection):
    query = (
        "SELECT Id,RaceId,Ignorable,AiScript,HpGaugeLine,GiveExpWhenDie FROM Npc ORDER BY row_id"
    )
    ordinary = {}
    for row in connection.execute(query):
        identifier, eligible = eligible_mob(row)
        ordinary.setdefault(identifier, eligible)
    named = {}
    for alias, base in connection.execute("SELECT Id,BaseNpcId FROM NamedNpc ORDER BY row_id"):
        named.setdefault(alias, ordinary.get(base, False))
    spawns = Counter()
    for source, mob in connection.execute("""
        SELECT src_file,NpcId FROM PopInfo WHERE NpcId IS NOT NULL AND _parent_type='Apple::Sdb::Sector'
    """):
        if ordinary.get(mob, named.get(mob, False)):
            spawns[source] += 1
    return spawns


def candidate_stages(connection):
    spawns = stage_spawns(connection)
    stages = {}
    for identifier, level, span, source, rule in connection.execute("""
        SELECT Id,CAST(Level AS INTEGER),RecommandLevel,src_file,StageClearRewardRule_Id
        FROM StageInfo WHERE StageType='STAGE' ORDER BY row_id
    """):
        if identifier is None or not ROUTE_STAGE_ID.fullmatch(identifier) or not level or not span:
            continue
        lower, upper = int_pair(span)
        if spawns[source] and lower <= TARGET_LEVEL and rule:
            stages.setdefault(
                identifier, Stage(identifier, level, lower, upper, spawns[source], rule)
            )
    return sorted(stages.values(), key=lambda stage: (stage.low, stage.level, stage.identifier))


def stage_map(connection):
    gold = {}
    for level, value in connection.execute("""
        SELECT CAST(StageLevel AS INTEGER), GoldRange
        FROM StageRewardGoldElement WHERE ClearRank='S' ORDER BY row_id
    """):
        gold.setdefault(level, int_pair(value))
    rules = {}
    for name, definition in connection.execute("""
        SELECT rule_id,definition_xml FROM stage_settlement_rule
        WHERE difficulty='NORMAL' AND clear_rank='S' ORDER BY rule_id
    """):
        rules[name] = ET.fromstring(definition)
    return gold, rules


def non_vip_cards(connection):
    row = connection.execute("""
        SELECT value FROM stage_settlement_policy WHERE key='normal_reward_count'
    """).fetchone()
    if row is None:
        raise ValueError("Missing number of settlement draws for a normal player")
    return int(row[0])


def gold_model(stage, gold, rules):
    rule = rules[stage.rule]
    if rule.findall("CategoryDropInfoIds/item"):
        raise ValueError(f"Unrecognized native category drop in {stage.identifier}")
    info = rule.find("RandomDropInfo")
    if info is None or float(xml_value(info, "DropCount").rstrip("f")) <= 0:
        return 0, 0, Fraction(0)
    gold_weight = Fraction(xml_value(info, "Gold/Probability", "0"))
    parts = [
        Fraction(xml_value(info, "DropNothingProbability", "0")),
        Fraction(xml_value(info, "Equipable/Probability", "0")),
        gold_weight,
    ]
    for other in info.findall("DropInfos/item"):
        parts.append(Fraction(xml_value(other, "Probability", "0")))
    if min(parts) < 0 or (gold_weight > 0 and sum(parts) <= 0):
        raise ValueError(f"Invalid gold weights in {stage.identifier}")
    if not gold_weight:
        return 0, 0, Fraction(0)
    explicit = xml_value(info, "Gold/AmountRange")
    lower, upper = int_pair(explicit) if explicit else gold[stage.level]
    return lower, upper, gold_weight / sum(parts)


def bracket(level):
    for index, band in enumerate(GEAR_PLANS):
        if level <= band[0]:
            return index
    raise ValueError(f"Level {level} is outside the model")


def xp_awards(connection, config, global_multiplier, native_cap):
    needs = dict(
        connection.execute("SELECT level,required_exp FROM character_exp_curve ORDER BY level")
    )
    npc_xp = dict(connection.execute("SELECT level,base_exp FROM monster_exp_curve ORDER BY level"))
    tuning = tuple(
        int(config["xp.kills." + label]) for label in ("1-15", "16-35", "36-55", "56-cap")
    )

    @lru_cache(maxsize=None)
    def kill_award(level, npc_level):
        npc_level = max(1, min(native_cap, npc_level))
        base = npc_xp[npc_level]
        delta = npc_level - level
        if base <= 0 or level < 4 or level >= native_cap or delta < -4:
            return base * global_multiplier
        normal = max(1, needs[level] // global_multiplier // tuning[bracket(level)])
        factor = min(Fraction(5, 4), max(Fraction(1, 5), Fraction(delta + 5, 5)))
        floor = max(1, math.floor(normal * factor + Fraction(1, 2)))
        ceiling = max(1, needs[level] // global_multiplier // 8)
        return max(1, min(ceiling, max(base, floor))) * global_multiplier

    return needs, kill_award


def apply_route_clear(stage, progression, visit, needs, award, global_multiplier):
    start = progression.level
    earned = 0
    for _ in range(stage.spawn_count):
        if progression.level >= TARGET_LEVEL:
            break
        delta = max(-5, min(3, stage.level - progression.level))
        grant = award(progression.level, progression.level + delta)
        earned += grant
        progression.grant(grant, needs)
    level = progression.level
    upper = min(TARGET_LEVEL, stage.high, stage.low + 2)
    if stage.level >= 4 and level >= stage.level - 1 and stage.low - 1 <= level < upper:
        remaining = needs[level] - progression.experience
        if visit == 1:
            remaining = (remaining + 1) // 2
        bridge = (remaining + global_multiplier - 1) // global_multiplier * global_multiplier
        progression.grant(bridge, needs)
        earned += bridge
    return start, earned


def clear_data(stage, start, achieved, credit, first, gold, rules, config, draws):
    low, high, probability = gold_model(stage, gold, rules)
    multiplier = int(config["first-clear.multiplier"]) if first else 1
    bonus = int(config["clear.gold"]) * 3 * (1 + (stage.level - 1) // 12) * multiplier
    seconds = GEAR_PLANS[bracket(start)][3]
    return (
        start,
        achieved,
        stage.identifier,
        stage.level,
        credit,
        low,
        high,
        float(probability),
        draws,
        bonus,
        2,
        seconds,
    )


def build_route(connection, config):
    global_settings = settings(connection)
    native_cap = global_settings["progression.max_level"]
    global_multiplier = global_settings["progression.experience_multiplier"]
    needs, award = xp_awards(connection, config, global_multiplier, native_cap)
    gold, rules = stage_map(connection)
    draws = non_vip_cards(connection)
    progression = Progress()
    route = []
    stages = candidate_stages(connection)
    for stage in stages:
        if (
            stage.rule not in rules
            or progression.level < stage.low
            or progression.level > stage.high + 1
        ):
            continue
        for visit in (1, 2):
            first = visit == 1
            start, earned = apply_route_clear(
                stage, progression, visit, needs, award, global_multiplier
            )
            route.append(
                clear_data(
                    stage, start, progression.level, earned, first, gold, rules, config, draws
                )
            )
            if progression.level >= TARGET_LEVEL or progression.level >= stage.high:
                break
        if progression.level == TARGET_LEVEL:
            break
    if progression.level < TARGET_LEVEL:
        raise ValueError(
            f"Ordinary route runs out at level {progression.level}; do not invent unlocks"
        )
    farms = [
        stage for stage in stages if stage.low <= TARGET_LEVEL <= stage.high and stage.rule in rules
    ]
    if not farms:
        raise ValueError("No ordinary Lv70 milestone farm")
    # The post-level gear budget models a bounded, separately identified repeat segment.
    farm = max(farms, key=lambda stage: (stage.level, stage.identifier))
    used_stages = {clear[2] for clear in route}
    for repeat in range(8):
        first = repeat == 0 and farm.identifier not in used_stages
        route.append(
            clear_data(farm, TARGET_LEVEL, TARGET_LEVEL, 0, first, gold, rules, config, draws)
        )
    return route, native_cap, global_multiplier, needs
