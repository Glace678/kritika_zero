"""Read pricing and route data without touching a player table or mutating a source.

Only named static tables may be read, with SQLite open in immutable/query-only mode.
All money is game gold. Runtime XML/Lua and catalog rows are provenance, not player telemetry.
"""

from collections import Counter
from contextlib import closing
from dataclasses import dataclass
from fractions import Fraction
from functools import lru_cache
from hashlib import sha256
from pathlib import Path
import argparse
import csv
import json
import math
import re
import sqlite3
import subprocess
import xml.etree.ElementTree as ET

TARGET_LEVEL = 70
STATIC_TABLES = {
    "gameplay_setting",
    "character_exp_curve",
    "monster_exp_curve",
    "StageInfo",
    "Npc",
    "NamedNpc",
    "PopInfo",
    "StageRewardGoldElement",
    "stage_settlement_rule",
    "stage_settlement_policy",
    "EnhanceInfo",
    "ItemInfo",
    "ItemDisassemblyInfo",
    "DisassemblyOutput",
}
ROUTE_STAGE_ID = re.compile(r"Ep\d\dStage[0-9A-F]{2}|Rg07(?:Stage\d\d|_St\d\d)|Rg08_St\d\d")
PAIR = re.compile(r"\(\s*(\d+)\s*,\s*(\d+)\s*\)")
GEAR_PLANS = (
    (15, 3, "RARE", 420),
    (35, 6, "LEGENDARY", 570),
    (55, 9, "LEGENDARY", 710),
    (70, 15, "LEGENDARY", 850),
)
SCRIPT_NAMES = (
    "PriceTable.lua",
    "GetPrice.lua",
    "GetDisassembleFee.lua",
    "GetDisassembleOutputId.lua",
    "Enhance.lua",
    "HowMuchGold.lua",
)
STONE_ID = "Event_Bind_EnhanceStone"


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


def readonly_authorizer(action, table, _field, _database, _caller):
    if action == sqlite3.SQLITE_READ and table not in STATIC_TABLES:
        return sqlite3.SQLITE_DENY
    if action in (sqlite3.SQLITE_SELECT, sqlite3.SQLITE_READ, sqlite3.SQLITE_FUNCTION):
        return sqlite3.SQLITE_OK
    return sqlite3.SQLITE_DENY


def open_catalog(database):
    connection = sqlite3.connect(database.resolve().as_uri() + "?mode=ro&immutable=1", uri=True)
    connection.execute("PRAGMA query_only=ON")
    connection.execute("PRAGMA temp_store=MEMORY")
    connection.set_authorizer(readonly_authorizer)
    return connection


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


def file_hash(path):
    digest = sha256()
    with path.open("rb") as file:
        for block in iter(lambda: file.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def settings(connection):
    rows = connection.execute("""
        SELECT key,value FROM gameplay_setting
        WHERE key IN ('progression.max_level','progression.experience_multiplier')
    """)
    return {key: int(value) for key, value in rows}


def profile(path):
    config = {}
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        key, separator, value = line.partition("=")
        if separator and key.startswith("singleplayer.rebalance."):
            config[key.removeprefix("singleplayer.rebalance.")] = value.strip()
    if config["enabled"] != "true":
        raise ValueError("This model requires the no-destruction solo enhancement policy")
    return config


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


def gear_candidates(connection, level, grade):
    return connection.execute(
        """
        SELECT DISTINCT Id FROM ItemInfo
        WHERE CAST(ItemLevel AS INTEGER)=? AND Grade=? AND InventoryTab='EQUIPMENT_TAB'
          AND EquipInfo_EquipPart='MAIN_WEAPON' AND Disassemblable='true'
          AND IFNULL(LOWER(EnhanceInfo_Enable),'') NOT IN ('0','false') AND LENGTH(Id)>0
        ORDER BY Id
    """,
        (level, grade),
    ).fetchall()


def select_gear(connection):
    selected = []
    for level, target, grade, _seconds in GEAR_PLANS:
        names = [name for name, in gear_candidates(connection, level, grade)]
        if level == 70:
            names = [name for name in names if name.startswith("Unique_Rg08_St_70_4_")]
        else:
            names = [
                name for name in names if name.startswith(("Random_Weapon_", "RandomEquip_"))
            ] or names
        if not names or not re.fullmatch(r"[A-Za-z0-9_]+", names[0]):
            raise ValueError(f"No reproducible ordinary weapon prototype at level {level}")
        selected.append((level, target, grade, names[0], len(names)))
    return selected


def read_lua_quotes(executable, root, gear):
    quote_script = Path(__file__).with_name("p10_economy_quotes.lua")
    inputs = ""
    for level, _target, grade, name, _count in gear:
        cutoff = "0.8712" if level == 70 else "0.05"
        inputs += f"{name}\t{level}\t{grade}\t{cutoff}\n"
    report = subprocess.run(
        [str(executable), str(quote_script), str(root)],
        input=inputs,
        text=True,
        capture_output=True,
        check=True,
        timeout=10,
    )
    quotes = {}
    for line in report.stdout.splitlines():
        kind, name, *values = line.split("\t")
        quote = quotes.setdefault(name, {"nativeEnhanceFees": [], "recipeTests": []})
        if kind == "ITEM":
            quote["sellPrice"] = float(values[0])
            quote["salvageGold"] = int(values[1])
        elif kind == "FEE":
            quote["nativeEnhanceFees"].append(float(values[1]))
        elif kind == "RECIPE":
            quote["recipeTests"].append((float(values[0]), values[1], int(values[2])))
    return quotes


def recipe_outputs(connection, key):
    rows = connection.execute(
        """
        SELECT o.ItemId,o.QuantityRange FROM ItemDisassemblyInfo i JOIN DisassemblyOutput o
          ON CAST(o._parent_row_id AS INTEGER)=i.row_id AND o._parent_table='ItemDisassemblyInfo'
        WHERE i.Id=? ORDER BY CAST(o._ordinal AS INTEGER),o.row_id
    """,
        (key,),
    ).fetchall()
    if not rows:
        raise ValueError(f"No static salvage recipe mapped for {key}")
    return [(name, *int_pair(quantity)) for name, quantity in rows]


def assign_salvage(connection, level, quote):
    tests = quote["recipeTests"]
    first, middle, last = tests[0][1], tests[1][1], tests[-1][1]
    if first != middle or tests[-2][1] != last or not first or not last:
        raise ValueError("Salvage Lua changed: reviewed two-interval model no longer supported")
    random_call_counts = {row[2] for row in tests}
    if first == last and random_call_counts == {0}:
        choices = ((first, Fraction(1)),)
    elif first != last and random_call_counts == {1}:
        cutoff = Fraction(8712 if level == 70 else 500, 10_000)
        choices = ((first, cutoff), (last, 1 - cutoff))
    else:
        raise ValueError("Salvage rule is neither the reviewed two-interval case nor deterministic")
    quote["salvageChoices"] = [
        {"key": key, "probability": float(chance), "outputs": recipe_outputs(connection, key)}
        for key, chance in choices
    ]
    base_stones = 1
    for choice in quote["salvageChoices"]:
        if any(name == STONE_ID for name, _low, _high in choice["outputs"]):
            raise ValueError(
                "Recipe already returns enhancement stone; extend the analytic reward model"
            )
    quote["guaranteedSoloStones"] = base_stones


def repair_rate(resource):
    root = ET.parse(resource / "Common/Database/GeneralInfo_CN.xml").getroot()
    entries = root.findall(".//RepairFeeRateOfEquipmentPrice")
    if len(entries) != 1:
        raise ValueError("Missing or ambiguous repair fee rate")
    return float(entries[0].attrib["value"])


def write_tsv(path, heading, rows):
    with path.open("x", newline="", encoding="utf-8") as report:
        writer = csv.writer(report, delimiter="\t", lineterminator="\n")
        writer.writerow(heading)
        writer.writerows(rows)


def verify_xp_inputs(resource, needs):
    xml = ET.parse(resource / "Common/Database/ExpTable.xml").getroot()
    xml_xp = [int(entry.attrib["value"]) for entry in xml.findall(".//ExpTable/item")]
    if any(needs[level] != xml_xp[level - 1] for level in range(1, TARGET_LEVEL)):
        raise ValueError("Database player XP curve does not match installed ExpTable.xml")


def differential_metadata(connection, catalog_path):
    file = catalog_path / "Common/Database/Item/EnhanceTableInfo.xml"
    fingerprint = file_hash(file)
    snapshot = connection.execute("""
        SELECT COUNT(*), SUM(CASE WHEN CAST(DestroyRate AS REAL)>0 THEN 1 ELSE 0 END),
          SUM(CASE WHEN CAST(EnhanceLevelWhenFailed AS INTEGER)<CAST(TargetEquipmentEnhanceLevel AS INTEGER)
              THEN 1 ELSE 0 END)
        FROM EnhanceInfo WHERE src_file='Item/EnhanceTableInfo.xml'
    """).fetchone()
    return {
        "nativeEnhanceTableSha256": fingerprint,
        "rows": snapshot[0],
        "rowsWithDestruction": snapshot[1],
        "rowsWithDowngrade": snapshot[2],
    }


def check_output_path(directory, database, resource):
    resolved = directory.resolve()
    protected = (database.resolve().parent, resource.resolve().parent)
    if any(resolved.is_relative_to(root) for root in protected):
        raise ValueError("Outputs may not be written into the runtime input tree")


def write_gear_evidence(output, gear, quotes, rate):
    gear_rows = []
    for level, target, grade, name, count in gear:
        quote = quotes[name]
        repair = math.ceil(quote["sellPrice"] * rate * 0.06)
        gear_rows.append((level, target, grade, name, count, quote["salvageGold"], repair, 1))
    write_tsv(
        output / "gear.tsv",
        (
            "itemLevel",
            "target",
            "grade",
            "item",
            "samples",
            "salvageGold",
            "repairFixtureGold",
            "salvageStones",
        ),
        gear_rows,
    )
    quote_rows = []
    for level, _target, grade, item, _count in gear:
        quote = quotes[item]
        for uniform, recipe, _random_count in quote["recipeTests"]:
            quote_rows.append(
                (level, grade, item, uniform, quote["sellPrice"], quote["salvageGold"], recipe)
            )
    write_tsv(
        output / "lua_quotes.tsv",
        (
            "itemLevel",
            "grade",
            "item",
            "uniform",
            "sellPrice",
            "salvageGold",
            "recipe",
        ),
        quote_rows,
    )


def export_catalog(args):
    check_output_path(args.output, args.database, args.resource)
    config = profile(args.config)
    formula_root = args.resource / "Common/Script/Formula"
    with closing(open_catalog(args.database)) as connection:
        route, native_cap, xp_multiplier, needs = build_route(connection, config)
        verify_xp_inputs(args.resource, needs)
        gear = select_gear(connection)
        quotes = read_lua_quotes(args.lua, formula_root, gear)
        rate = repair_rate(args.resource)
        for level, _target, _grade, name, _count in gear:
            assign_salvage(connection, level, quotes[name])
        metadata = differential_metadata(connection, args.resource)
    args.output.mkdir(parents=True, exist_ok=True)
    seconds = sum(clear[-1] for clear in route)
    if not 12 * 3600 <= seconds <= 15 * 3600:
        raise ValueError(f"Modeled solo completion is outside 12–15h: {seconds} seconds")
    write_tsv(
        args.output / "route.tsv",
        (
            "level",
            "achieved",
            "stage",
            "stageLevel",
            "xp",
            "low",
            "high",
            "probability",
            "draws",
            "bonus",
            "stones",
            "seconds",
        ),
        route,
    )
    write_gear_evidence(args.output, gear, quotes, rate)
    provenance = {
        "maximumNativeLevel": native_cap,
        "modeledTerminalLevel": TARGET_LEVEL,
        "xpMultiplier": xp_multiplier,
        "runtimeFiles": {name: file_hash(formula_root / name) for name in SCRIPT_NAMES},
        "nativeEnhancement": metadata,
        "repairPriceRate": rate,
        "repairAssumedMissingDurability": 0.06,
        "itemEntries": quotes,
        "goldUnit": int(config["clear.gold"]),
        "lootPityBaseline": int(config["loot.pity-limit"]),
        "smartBiasPercent": int(config["loot.smart-percent"]),
        "xpCurve": {level: needs[level] for level in range(1, TARGET_LEVEL)},
        "nativeSettlementDrawsPerChosenCard": route[0][8],
    }
    with (args.output / "catalog.json").open("x", encoding="utf-8") as report:
        json.dump(provenance, report, indent=2, allow_nan=False)
        report.write("\n")


def arguments():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--database", type=Path, required=True)
    parser.add_argument("--resource", type=Path, required=True)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--lua", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    return parser.parse_args()


if __name__ == "__main__":
    export_catalog(arguments())
