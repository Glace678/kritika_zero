"""【职责】用双仓已有的 P10/P20 接口从静态目录产生可审计的长期市场输入。
【上下游】只读 DB/原始资源与只读对照目录 → 全新的市场输入 JSON。
【不变量】先规定样本，不按 CPI 调参；不把有条件报价称为玩家实价。
【复核】另从 365/730 天明细复算每个角色每笔期末余额。
"""

import argparse
from collections import defaultdict
from fractions import Fraction
import hashlib
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import sqlite3
from xml.etree import ElementTree as ET
from p10_economy_catalog import SCRIPT_NAMES, select_gear, int_pair, assign_salvage

LEVELS = (1, 15, 30, 45, 60, 70)


def digest(file):
    with file.open("rb") as inp:
        return hashlib.file_digest(inp, "sha256").hexdigest()


def unique(values, label):
    vals = set(values)
    if len(vals) != 1:
        raise ValueError(f"{label}: expected one distinct source value, got {len(vals)}")
    return vals.pop()


def matching_formula_hashes(formula, comparison):
    hashes, different, shared = {}, [], []
    for name in SCRIPT_NAMES:
        original, runtime = formula / name, comparison / name
        if original.samefile(runtime):
            shared.append(name)
            continue
        hashes[name] = digest(original)
        if digest(runtime) != hashes[name]:
            different.append(name)
    if shared:
        raise ValueError("Original and comparison point to the same physical formula: " + ", ".join(shared))
    if different:
        raise ValueError("Original baseline and runtime formula digests differ: " + ", ".join(different))
    return hashes


def run_quotes(formula, comparison, gear):
    # Refuse differing versions before depending on a Lua interpreter or sampling a price.
    hashes = matching_formula_hashes(formula, comparison)
    from lupa.lua51 import LuaRuntime

    lines = [
        f"{name}\t{level}\t{grade}\t{0.8712 if level == 70 else 0.05}"
        for level, target, grade, name, count in gear
    ]
    lua = LuaRuntime(encoding=None, register_eval=False, register_builtins=False)
    lua.globals()[b"arg"] = lua.table_from([str(formula).encode("utf8")])
    lua.globals()[b"quote_rows"] = lua.table_from([s.encode("ascii") for s in lines])
    lua.execute(b"io.lines=function() local i=0; return function() i=i+1; return quote_rows[i] end end")
    received = []
    lua.globals()[b"print"] = lambda *parts: received.append(parts)
    lua.execute(Path(__file__).with_name("p10_economy_quotes.lua").read_bytes())
    quotes = {name: {"nativeEnhanceFees": [], "recipeTests": []} for _, _, _, name, _ in gear}
    collect_quotes(quotes, received)
    return quotes, hashes


def collect_quotes(quotes, received):
    for kind, name, *raw in received:
        vals = [v.decode("ascii") if isinstance(v, bytes) else v for v in raw]
        q = quotes[name.decode("ascii")]
        if kind == b"ITEM":
            q.update(sellPrice=float(vals[0]), salvageGold=int(vals[1]))
        elif kind == b"FEE":
            if int(vals[0]) != len(q["nativeEnhanceFees"]):
                raise ValueError("Unexpected enhancement tier")
            q["nativeEnhanceFees"].append(float(vals[1]))
        elif kind == b"RECIPE":
            q["recipeTests"].append((float(vals[0]), vals[1], int(vals[2])))


def weapons(db, gear, quotes, repair):
    result = []
    for level, target, grade, name, count in gear:
        q = quotes[name]
        assign_salvage(db, level, q)
        maximum = unique(
            (
                int(r[0])
                for r in db.execute(
                    "SELECT EquipInfo_MaxDurability FROM ItemInfo WHERE Id=? AND _parent_table IS NULL",
                    (name,),
                )
            ),
            name,
        )
        clear = unique(
            (
                int_pair(r[0])
                for r in db.execute(
                    "SELECT GoldRange FROM StageRewardGoldElement WHERE CAST(StageLevel AS INTEGER)=? AND ClearRank='A'",
                    (level,),
                )
            ),
            "A-clear",
        )
        fees = q["nativeEnhanceFees"]
        if len(fees) != 15:
            raise ValueError("All fifteen fixed-tier native fees are required")
        result.append(
            dict(
                item=name,
                level=level,
                grade=grade,
                target_tier=target,
                candidate_count=count,
                clear_gold=clear,
                max_durability=maximum,
                equip_price=q["sellPrice"],
                repair_rate=repair,
                native_fees_0_to_14=fees,
                upgrade_fee=fees[target - 1],
                salvage_fee=q["salvageGold"],
                recipes=q["salvageChoices"],
            )
        )
    return result


def shop_terms(row):
    # Absent and explicitly empty fields differ in the original rows; do not invent defaults.
    return tuple(child.get("value") if child is not None else None
                 for child in (row.find(key) for key in
                               ("Id", "RequiredLevelRange", "Probability", "RequiredTierAttackPowerRange")))


def xml_quotes(file):
    quotes = defaultdict(set)
    for row in ET.parse(file).iter("item"):
        if row.get("type") != "Apple::Sdb::ShopInfo::SellItem":
            continue
        key, stack, price = row.find("OutputItemId"), row.find("OutputItemStackCount"), row.find("Price")
        if key is None or stack is None or price is None or len(price) != 1 or price[0].tag != "Gold":
            continue
        pair = int(price[0].attrib["value"]), int(stack.attrib["value"])
        if min(pair) > 0:
            quotes[key.attrib["value"]].add((*pair, *shop_terms(row)))
    return quotes


def item_binding_types(source):
    """Only explicitly unbound, never-equipped stock is eligible; unknown is not a default."""
    found = defaultdict(set)
    root = ET.parse(source).getroot()
    if root.tag != "allm":
        raise ValueError("unexpected original item catalog root")
    for item in root.findall("./Items/item"):
        if item.get("type") != "Apple::ItemInfo":
            continue
        identity, flag = item.find("Id"), item.find("BindType")
        if identity is not None:
            found[identity.get("value")].add(flag.get("value") if flag is not None else None)
    return found


def verified_binding(db, base, item, cache):
    definitions = db.execute(
        "SELECT DISTINCT src_file,BindType FROM ItemInfo WHERE Id=? AND _parent_table IS NULL",
        (item,),
    ).fetchall()
    if not definitions or any(flag != "NONE" for _, flag in definitions):
        return None
    sources = []
    for relative, _ in definitions:
        source = (base / relative).resolve(strict=True)
        if not source.is_relative_to(base):
            raise ValueError("registered item catalog is outside the input directory")
        if relative not in cache:
            cache[relative] = item_binding_types(source)
        if cache[relative].get(item) != {"NONE"}:
            return None
        sources.append(relative)
    return {"bind_type": "NONE", "item_definition_xml": sorted(sources)}


def shops(db, resource):
    base = (resource / "Common/Database").resolve(strict=True)
    sql = """
        SELECT s.row_id,s.src_file,s.OutputItemId,s.Price_Gold,s.OutputItemStackCount,i.SellPrice,
               s.RequiredLevelRange,s.Probability,s.RequiredTierAttackPowerRange,s.Id
        FROM SellItem s JOIN ItemInfo i ON i.row_id=s.OutputItem_row_id AND i.Id=s.OutputItemId
        WHERE i._parent_table IS NULL AND s.RowKind='GOODS' AND s._parent_table='ShopInfo'
          AND CAST(s.Price_Gold AS INTEGER)>0 AND CAST(s.OutputItemStackCount AS INTEGER)>0
          AND CAST(i.SellPrice AS INTEGER)>0 AND COALESCE(LOWER(i.CanSellTotheShop),'true') NOT IN ('0','false')
    """
    extra = [
        r[1]
        for r in db.execute("PRAGMA table_info(SellItem)")
        if r[1].startswith("Price_") and r[1] != "Price_Gold"
    ]
    sql += "".join(' AND CAST(COALESCE(s."' + col + '",0) AS INTEGER)=0' for col in extra)
    chosen, cache = {}, {}
    for row, rel, key, gold, stack, vendor, level, prob, tier, sale_id in db.execute(
        sql + " ORDER BY s.OutputItemId,s.row_id"
    ):
        f = (base / rel).resolve(strict=True)
        if not f.is_relative_to(base):
            raise ValueError("unexpected registered shop path")
        if rel not in cache:
            cache[rel] = xml_quotes(f)
        pair = int(gold), int(stack)
        if key not in chosen and (*pair, sale_id, level, prob, tier) in cache[rel].get(key, ()):
            chosen[key] = dict(
                item=key,
                gold=pair[0],
                stack=pair[1],
                vendor=int(vendor),
                source_xml=rel,
                sqlite_row=row,
                required_level=level,
                display_probability=prob,
                required_tier=tier,
            )
    # Freeze the eligibility rule before ranking prices. NPC resale and direct player exchange differ.
    eligible = []
    definitions = {}
    for offer in chosen.values():
        binding = verified_binding(db, base, offer["item"], definitions)
        if binding is not None:
            eligible.append({**offer, **binding})
    ordered = sorted(eligible, key=lambda offer: (Fraction(offer["gold"], offer["stack"]), offer["item"]))
    if len(ordered) < 3:
        raise ValueError("less than three explicitly unbound and XML-confirmed pure-gold offers")
    return [ordered[index] for index in (0, len(ordered) // 2, len(ordered) - 1)], len(ordered), len(chosen)


def build(db_path, resource, comparison):
    wal = db_path.with_name(db_path.name + "-wal")
    if wal.is_file() and wal.stat().st_size:
        raise ValueError("Use a checkpointed static database, never an active WAL")
    cfg = resource / "Common/Database/GeneralInfo_CN.xml"
    tree = ET.parse(cfg)
    conn = sqlite3.connect(db_path.resolve().as_uri() + "?mode=ro&immutable=1", uri=True)

    def setting(key):
        return unique((float(node.get("value")) for node in tree.iter(key)), key)

    try:
        conn.execute("PRAGMA query_only=ON")
        gear = select_gear(conn)
        quote, hashes = run_quotes(
            resource / "Common/Script/Formula", comparison / "Common/Script/Formula", gear
        )
        lots, eligible, shop_total = shops(conn, resource)
        rewards = [
            unique(
                (
                    int(r[0])
                    for r in conn.execute("SELECT gold FROM quest_reward_by_level WHERE level=?", (lv,))
                ),
                lv,
            )
            for lv in LEVELS
        ]
        items = weapons(conn, gear, quote, setting("RepairFeeRateOfEquipmentPrice"))
    finally:
        conn.close()
    return dict(
        format="p20-static-market-v2",
        wear_per_hit=setting("WeaponDurabilityDecreasePerHit"),
        weapons=items,
        shop_lots=lots,
        quest_rewards=rewards,
        provenance=dict(
            database_sha256=digest(db_path),
            formulas_sha256=hashes,
            general_sha256=digest(cfg),
            quest_levels=LEVELS,
            eligible_distinct_shop_items=eligible,
            confirmed_npc_resale_before_player_binding_filter=shop_total,
            declined_or_unproven_player_bindings=shop_total - eligible,
            rule=("Only explicit NONE across all SQLite item definitions and originals. "
                  "First/middle/last by exact unit price; first matching shop row per item ID."),
            scope=(
                "Conditioned on shop availability, rank A and selected enhancement attempt. "
                "Not actual player trades or a full drop distribution."
            ),
        ),
    )

def write_new_quotes(output, result):
    """Expose the final name only after a complete write; never replace an existing user's file."""
    with TemporaryDirectory(prefix=".market-quotes-", dir=output.parent) as scratch:
        staged = Path(scratch) / "quotes.json"
        with staged.open("w", encoding="utf8") as out:
            json.dump(result, out, ensure_ascii=False, indent=2)
        if os.name == "nt":
            staged.rename(output)
        else:
            os.link(staged, output)


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    for key in ("database", "resource", "compare-resource", "output"):
        p.add_argument("--" + key, required=True, type=Path)
    a = p.parse_args()
    try:
        result = build(a.database, a.resource, a.compare_resource)
        write_new_quotes(a.output, result)
    except (OSError, ValueError) as failure:
        p.exit(1, f"{failure}\n")
    print(
        json.dumps(
            {
                "sha256": digest(a.output),
                "weapons": len(result["weapons"]),
                "conditional_shop_quotes": len(result["shop_lots"]),
            }
        )
    )
