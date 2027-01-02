"""【模块职责】从授权静态目录导出原版报价、独立路线和装备经济凭据。
【上游入口与下游输出】命令行输入只读库、资源、配置及 Lua；输出 TSV 和 catalog.json。
【线程模型与不变量】SQLite 不可变且限于显式静态表；不会读取玩家记录、修改数据或货币规则。
【安全修改指南】路线实现集中于 p10_progression_route，原模块名和公共函数继续可用。
"""

from contextlib import closing
from fractions import Fraction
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

from p10_progression_route import (
    TARGET_LEVEL,
    ROUTE_STAGE_ID,
    PAIR,
    GEAR_PLANS,
    Stage,
    Progress,
    int_pair,
    xml_value,
    settings,
    eligible_mob,
    stage_spawns,
    candidate_stages,
    stage_map,
    non_vip_cards,
    gold_model,
    bracket,
    xp_awards,
    apply_route_clear,
    clear_data,
    build_route,
)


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


SCRIPT_NAMES = (
    "PriceTable.lua",
    "GetPrice.lua",
    "GetDisassembleFee.lua",
    "GetDisassembleOutputId.lua",
    "Enhance.lua",
    "HowMuchGold.lua",
)


STONE_ID = "Event_Bind_EnhanceStone"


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


def file_hash(path):
    digest = sha256()
    with path.open("rb") as file:
        for block in iter(lambda: file.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def profile(path):
    config = {}
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        key, separator, value = line.partition("=")
        if separator and key.startswith("singleplayer.rebalance."):
            config[key.removeprefix("singleplayer.rebalance.")] = value.strip()
    if config["enabled"] != "true":
        raise ValueError("This model requires the no-destruction solo enhancement policy")
    return config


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
    # Identical registered definitions describe one recipe, not a second pile of materials.
    by_parent = {}
    rows = connection.execute(
        """
        SELECT i.row_id,o.row_id,o.ItemId,o.QuantityRange
        FROM ItemDisassemblyInfo i LEFT JOIN DisassemblyOutput o
          ON i.row_id=o._parent_row_id AND o._parent_row_id=CAST(i.row_id AS TEXT)
         AND o.src_file=i.src_file AND o._parent_table='ItemDisassemblyInfo'
        WHERE i.Id=? AND i._parent_table IS NULL
        ORDER BY i.row_id,CAST(o._ordinal AS INTEGER),o.row_id
        """, (key,))
    for parent, row, item, quantity in rows:
        outputs = by_parent.setdefault(parent, [])
        if row is not None:
            outputs.append((item, *int_pair(quantity)))
    alternatives = {tuple(values) for values in by_parent.values()}
    if len(alternatives) > 1:
        raise ValueError(f"Conflicting static salvage recipe definitions for {key}")
    if not alternatives or () in alternatives:
        raise ValueError(f"No static salvage recipe mapped for {key}")
    return list(alternatives.pop())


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
