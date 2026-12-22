# 【模块职责】从静态表、登记公式及原始维修设置生成合成市场的私有输入。
# 【上游入口与下游输出】只读库与白名单 Lua；仅输出报价与来源摘要，不复制存档或公式。
# 【线程模型与不变量】市价样本必须是金币单币、明示堆叠、精确匹配的真实商店条目。
# 【安全修改指南】固定取样组和中位数，不得根据最终 CPI 挑商品或更改回收费。
import argparse
import hashlib
import json
import sqlite3
from contextlib import closing
from fractions import Fraction
from pathlib import Path
from xml.etree import ElementTree as ET

import p10_economy_catalog as stock

# 三组的等级/品级由有真实件数、回收价的条目决定；不读取模拟结果。
SHOP_GROUPS = ((5, "MIDDLE"), (6, "HIGH"), (70, "RARE"))
OTHER_PRICES = (
    "FriendPoint",
    "GuildCoin",
    "ImprintingCoin",
    "WarPoint",
    "MemberSiegeCoin",
    "DestinyPoint",
    "MentorPoint",
    "MenteePoint",
    "Mileage",
)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def shop_lot(db, level, grade):
    no_other_currency = " AND ".join(
        f"coalesce(cast(s.Price_{name} AS INTEGER),0)=0" for name in OTHER_PRICES
    )
    sql = """
        SELECT s.row_id,cast(s.Price_Gold AS INTEGER),cast(s.OutputItemStackCount AS INTEGER),
               cast(i.SellPrice AS INTEGER)
        FROM SellItem s JOIN ItemInfo i ON i.row_id=s.OutputItem_row_id AND i.Id=s.OutputItemId
        WHERE i._parent_table IS NULL AND s._parent_table='ShopInfo' AND s.RowKind='GOODS'
        AND cast(i.ItemLevel AS INTEGER)=? AND i.Grade=? AND cast(i.SellPrice AS INTEGER)>0
        AND cast(s.Price_Gold AS INTEGER)>0 AND cast(s.OutputItemStackCount AS INTEGER)>0 AND
    """
    offers = list(db.execute(sql + no_other_currency, (level, grade)))
    offers.sort(key=lambda row: (Fraction(row[1], row[2]), row[0]))
    if not offers:
        raise ValueError(f"无明确的纯金币商店样本：{level}/{grade}")
    _, gold, stack, vendor = offers[(len(offers) - 1) // 2]
    return dict(level=level, grade=grade, offers=len(offers), gold=gold, stack=stack, vendor=vendor)


def weapon(db, row, quote, rate):
    level, target, grade, name, count = row
    stock.assign_salvage(db, level, quote)
    result = db.execute(
        """
        SELECT DISTINCT CAST(EquipInfo_MaxDurability AS REAL) FROM ItemInfo
        WHERE Id=? AND _parent_table IS NULL
    """,
        (name,),
    ).fetchall()
    if len(result) != 1 or not result[0][0] or result[0][0] <= 0:
        raise ValueError("静态武器耐久不唯一")
    clear = db.execute(
        """
        SELECT GoldRange FROM StageRewardGoldElement
        WHERE _parent_table IS NULL AND CAST(StageLevel AS INTEGER)=? AND ClearRank='A'
    """,
        (level,),
    ).fetchall()
    if len(clear) != 1:
        raise ValueError("同级 A 评定金币配置不唯一")
    return dict(
        level=level,
        grade=grade,
        candidates=count,
        target=target,
        max_durability=result[0][0],
        repair_rate=rate,
        equip_price=quote["sellPrice"],
        upgrade_fee=quote["nativeEnhanceFees"][target - 1],
        salvage_fee=quote["salvageGold"],
        recipes=quote["salvageChoices"],
        clear_gold=stock.int_pair(clear[0][0]),
    )


def inputs(args):
    pins = json.loads(args.pins.read_text(encoding="utf-8"))
    actual = {n: digest(args.formulas / n) for n in stock.SCRIPT_NAMES}
    registered = "\n".join(n + " " + pins[n] for n in sorted(actual))
    expected = "10624b6c1fd282fb8d37c6b49e458c7391af89fb9357d5e2298e583d1d0e1e20"
    if hashlib.sha256(registered.encode()).hexdigest() != expected or actual != {
        n: pins[n] for n in actual
    }:
        raise ValueError("原版经济 Lua 哈希不符，不执行")
    # 只接受 SHA 登记的普通任务原件（与旧版经济烘焙器同一输入）。
    quest_sha = digest(args.quest)
    if quest_sha != "d517e5aeceb218a14835cc1dc20c60c5a83c480e14e23421bb09ee5de358ad0a":
        raise ValueError("任务原件哈希不符")
    rewards = [
        int(e.attrib["value"])
        for e in ET.parse(args.quest).findall("./Quests/item/CompleteReward/Gold")
    ]
    settings = ET.parse(args.general)
    rate = float(settings.find(".//RepairFeeRateOfEquipmentPrice").attrib["value"])
    wear = float(settings.find(".//WeaponDurabilityDecreasePerHit").attrib["value"])
    if len(rewards) != 6 or rate < 0 or wear <= 0:
        raise ValueError("任务奖励或武器维修设置缺失")
    with closing(
        sqlite3.connect(args.database.resolve().as_uri() + "?mode=ro&immutable=1", uri=True)
    ) as db:
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("PRAGMA temp_store=MEMORY")
        specs = stock.select_gear(db)
        quotes = stock.read_lua_quotes(args.lua, args.formulas, specs)
        gear = [weapon(db, row, quotes[row[3]], rate) for row in specs]
        lots = [shop_lot(db, level, grade) for level, grade in SHOP_GROUPS]
    return dict(
        format="p20-static-market-v1",
        formula_sha256=actual,
        quest_sha256=quest_sha,
        database_sha256=digest(args.database),
        general_sha256=digest(args.general),
        wear_per_hit=wear,
        quest_rewards=rewards,
        weapons=gear,
        shop_lots=lots,
    )


def main():
    parser = argparse.ArgumentParser(description="真实静态装备报价与商店样本；只写全新私有 JSON")
    for name in ("database", "formulas", "lua", "pins", "general", "quest", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    args = parser.parse_args()
    packet = inputs(args)
    with args.output.open("x", encoding="utf-8") as out:
        json.dump(packet, out, ensure_ascii=False, indent=2)
    print("4 种已登记武器、3 张商店报价、6 笔原件任务金；未读取玩家数据。")


if __name__ == "__main__":
    main()
