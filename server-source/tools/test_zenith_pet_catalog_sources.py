# 【模块职责】核对本地国服 XML 导入目录与独立客户端 ItemList 的三项宠物身份，报告已知取得边界。
# 【上游入口与下游输出】固定摘要的只读静态种子、客户端 ItemList 和国服 XML；只输出验证计数。
# 【线程模型与不变量】SQLite mode=ro&immutable，仅查询静态表，不写持有关系或发送游戏请求。
# 【安全修改指南】新资料用独立重建回执固定版本，不能按相似名称映射道具、授奖或开启被动。
import argparse
from contextlib import closing
from hashlib import file_digest
import json
from pathlib import Path
import sqlite3
from xml.etree import ElementTree

SEED_SHA = "8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e"
BINARY_SHA = "50ec2891f53c039549521c271a108b5da7f44b8e6e0f92e3211183c67e02d3e0"
SOURCE = {
    "Item/CN_Pet.xml": "ac7278847a02d9cb557ead64215f926a97387e550effe6b473c06342bb1387db",
    "PetAdoptInfo_CN.xml": "18b379dd41090ab390b5f3a9ac9a24e28089052f8e4c7b0a8fae3aad819c3b4f",
    "SpecificEventInfo.xml": "c4a9690f52ece188a4820825b15c7cd6bd37f718edae7291c6af9186c3b3be06",
}
IDS = {
    "CN_PET_Special_BabyAngel_01_Bind": ("Pet32_BabyAngel", "Pet_Skill_BabyAngel_01"),
    "CN_PET_Special_GuardianAngel_01_Bind": ("Pet33_GuardianAngel", "Pet_Skill_GuardianAngel_01"),
    "CN_PET_Kripet_GuardianAngel": ("Pet33_GuardianAngel", "Pet_Skill_GuardianAngel_01"),
}


def check(value, message):
    if not value:
        raise ValueError(message)


def verify(path, digest, maximum):
    path = path.absolute()
    check(path.resolve(strict=True) == path and path.is_file(), "Expected direct original input")
    check(0 < path.stat().st_size <= maximum, "Unexpected original size")
    with path.open("rb") as stream:
        check(file_digest(stream, "sha256").hexdigest() == digest, "Unexpected original digest")
    return path


def read_only(path):
    return closing(sqlite3.connect(path.as_uri() + "?mode=ro&immutable=1", uri=True))


def signed_key(name):
    value = 0
    for letter in name:
        value = (value * 65599 + ord(letter)) & 0xFFFFFFFF
    return value if value < 2 ** 31 else value - 2 ** 32


def static_items(sql, native):
    counts = {}
    for name, (pet, action) in IDS.items():
        rows = sql.execute("""
          SELECT src_file,InventoryTab,EquipInfo_EquipPart,EquipInfo_EquipCategory,
                 EquipInfo_PetInfoId,EquipInfo_EventOptionList,EquipInfo_LimitLevel,StatusCondition_key
          FROM ItemInfo WHERE Id=? COLLATE BINARY
        """, (name,)).fetchall()
        check(len(rows) == 1, "CN item not unique")
        source, bag, position, category, pet_id, options, levels, restrictions = rows[0]
        check((source, bag, position, category) == ("Item/CN_Pet.xml", "PET_TAB", "PET", "PET"), "slot role")
        check(pet_id == pet and action in options.split("|"), "pet/event SQL mismatch")
        check(levels == "(1, 150)" and not restrictions, "unexpected wear restriction")
        check(sql.execute("SELECT src_file FROM PetInfo WHERE Id=?", (pet,)).fetchall()
              == [("Item/PetInfo.xml",)], "pet identity not unique")
        matches = native.execute("SELECT count(*) FROM ItemList WHERE Hash=?", (signed_key(name),)).fetchone()[0]
        check(matches == 0, "Binary ItemList relation changed; re-verify exact identity")
        counts[name] = dict(sql=1, binary=matches)
    return counts


def namespaces(sql):
    for action in {value[1] for value in IDS.values()}:
        events = sql.execute("SELECT src_file FROM EventOptionInfo WHERE Id=?", (action,)).fetchall()
        skill = sql.execute("SELECT count(*) FROM Skill WHERE Id=?", (action,)).fetchone()[0]
        check(events == [("Item/EventOption_PET.xml",)] and skill == 0, "Pet action namespace drift")


def direct_offers(sql):
    queries = {
        "cash_option": """SELECT count(*) FROM CashOptionTable c
            JOIN ItemInfo i ON i.row_id=c.Item_row_id WHERE i.Id=?""",
        "exchange": """SELECT count(*) FROM ExchangeItem x
            LEFT JOIN ItemInfo i ON i.row_id=x.Item_row_id WHERE i.Id=?1 OR x.ItemId=?1""",
        "quest_drops": "SELECT count(*) FROM QuestItemDropInfo WHERE ItemId=?",
        "npc_shop_or_craft": """SELECT count(*) FROM ShopInfo WHERE
            instr('|'||coalesce(SellItems_Id,'')||'|','|'||?1||'|')>0 OR
            instr('|'||coalesce(CraftItems_value_OutputItemId,'')||'|','|'||?1||'|')>0""",
        "quest_reward_keys": """SELECT count(*) FROM Quest WHERE
            instr('|'||coalesce(AcceptReward_ItemsToGive_key,'')||'|','|'||?1||'|')>0 OR
            instr('|'||coalesce(CompleteReward_ItemsToGive_key,'')||'|','|'||?1||'|')>0 OR
            instr('|'||coalesce(CompleteReward_SelectableItems_key,'')||'|','|'||?1||'|')>0 OR
            instr('|'||coalesce(CompleteReward_ItemsToGiveMail_key,'')||'|','|'||?1||'|')>0""",
    }
    return {label: sum(sql.execute(query, (name,)).fetchone()[0] for name in IDS)
            for label, query in queries.items()}


def matching_values(root, path):
    return [node.get("value") for node in root.findall(path) if node.get("value") in IDS]


def defined_sources(roots):
    original_items = roots["Item/CN_Pet.xml"].findall("Items/item")
    relevant = {item.find("Id").get("value"): item for item in original_items}
    for name, (_, action) in IDS.items():
        options = [row.get("value") for row in relevant[name].findall("EquipInfo/EventOptionList/item")]
        check(action in options, "Original CN XML does not authorize the same equipment action")
    adopter = roots["PetAdoptInfo_CN.xml"]
    adopt = matching_values(adopter, ".//PetAdoptInfos/item/OutputInfos/item/ItemId")
    event = roots["SpecificEventInfo.xml"]
    rewards = matching_values(event, ".//EvolveRewards/item/value/ItemId")
    check(set(adopt) == set(IDS) - {"CN_PET_Kripet_GuardianAngel"}, "adoption source drift")
    check(rewards == ["CN_PET_Kripet_GuardianAngel"], "event source drift")
    return {"native_adoption_output_matches": len(adopt), "native_evolution_output_matches": len(rewards)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for label in ("seed", "binary", "database-root"):
        parser.add_argument("--" + label, type=Path, required=True)
    args = parser.parse_args()
    seed = verify(args.seed, SEED_SHA, 151_207_936)
    check(seed.name == "reviewed-catalog.db" and seed.stat().st_size == 151_207_936, "wrong approved seed")
    binary = verify(args.binary, BINARY_SHA, 64 << 20)
    check(binary.name == "ItemList.db", "wrong static ItemList filename")
    sources = {name: ElementTree.parse(verify(args.database_root / name, sha, 16 << 20)).getroot()
               for name, sha in SOURCE.items()}
    with read_only(seed) as sql, read_only(binary) as native:
        sql.execute("PRAGMA query_only=ON")
        native.execute("PRAGMA query_only=ON")
        items = static_items(sql, native)
        namespaces(sql)
        offers = direct_offers(sql)
    check(not any(offers.values()), "Static normal acquisition source changed; review it")
    print(json.dumps({"exact_item_matches": items, "input_sha256": [SEED_SHA, BINARY_SHA],
                      "direct_static_offers": offers, "authored_routes": defined_sources(sources),
                      "skill_namespace": {"ordinary_skill_definitions": 0, "event_definitions": 2},
                      "equipped_or_acquired": False, "gv81": False}, sort_keys=True))


if __name__ == "__main__":
    main()
