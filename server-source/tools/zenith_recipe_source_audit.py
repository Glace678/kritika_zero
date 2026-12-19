# 【模块职责】从六份固定原表独立核对所有正常制作系统配方，不消费工具自报的覆盖率。
# 【上游入口与下游输出】输入获授权的 Resource 与本机只读导出，输出字段逐条一致的计数。
# 【线程模型与不变量】只读白名单路径；原表与导出均不接触帐号、服务器写库或游戏协议。
# 【安全修改指南】跟踪缺物品、缺栏位；不能把原表签名或配方存在解释成可制作或掉落。
import argparse
from collections import Counter
from decimal import Decimal
from hashlib import sha256
import json
from pathlib import Path
import re
from xml.etree import ElementTree as XML

SHOPS = "NpcList/22_FixedNpc/"
ROOT = "ShopInfoList.xml"
PINNED_SOURCES = {
    ROOT: "554055d57123141215d3306b4a895976f517c88a665a38829c675d02e6deedd6",
    SHOPS + "ShopInfo_Cont_CN.xml": "ce9f24cf5c2ec28198f74af5e24cccd3c57b8b4a1e0b823dbf64edaa51d98970",
    SHOPS + "ShopInfo_CN.xml": "aad82f74056cc9c3c064078dd1c87fc77d7f62a55e82db26b68a2b0f3378e4bb",
    SHOPS + "ShopInfo_Jewel.xml": "ae376e48ba8e71b14f0d20da9b31ec6d78456b0958318be72f7ae3b7eb631794",
    SHOPS + "ShopInfo_EventBanner_CN.xml": "443f84392a519e8bb7b606715f45532e7a5eaa59331369a8c5119a65655438d6",
    SHOPS + "ShopInfo_CN_Intrusion.xml": "b2c8ba26a012918b998709af3b8b244a5029bfe13e3502d85190b19e42c352b1",
}
RANGE = re.compile(r"\s*\(\s*([+-]?[0-9]+(?:\.[0-9]+)?)\s*,\s*([+-]?[0-9]+(?:\.[0-9]+)?)\s*\)\s*")


def need(valid, message):
    if not valid:
        raise ValueError(message)


def original(base, relative):
    need(relative in PINNED_SOURCES, "not an approved original recipe file")
    wanted = base / relative
    need(wanted.resolve(strict=True) == wanted and wanted.stat().st_size <= (16 << 20),
         "original recipe file was replaced")
    precisely = wanted.read_bytes()
    need(sha256(precisely).hexdigest() == PINNED_SOURCES[relative], "different edition")
    house = XML.fromstring(precisely)
    need(house.tag == "allm" and len(house) == 1, "unrecognized root")
    return list(house)[0]


def value(node, key):
    found = node.findall(key)
    need(len(found) <= 1, "duplicated authoritative field")
    if not found:
        return ""
    return found[0].attrib["value"].strip()


def valid_range(value_text):
    result = RANGE.fullmatch(value_text)
    need(result is not None, "unknown native range form")
    numbers = [Decimal(item) for item in result.groups()]
    need(0 <= numbers[0] <= numbers[1], "outside valid native range")
    need(all(item == item.to_integral_value() for item in numbers), "range was not integral")
    return tuple(map(int, numbers))


def raw_recipe(file_name, shop_id, entry):
    item = entry.find("value")
    need(item is not None and item.attrib.get("type") == "Apple::Sdb::ShopInfo::CraftItem", "wrong table")
    materials = [(value(pair, "key"), int(value(pair, "value"))) for pair in item.findall("RequiredItems/item")]
    need(len({name for name, _ in materials}) == len(materials), "duplicate material row")
    coordinate = (shop_id, int(value(entry, "key")))
    native = (value(item, "OutputItemId"), int(value(item, "OutputItemStackCount")),
              int(value(item, "RequiredGold") or "0"), valid_range(value(item, "RequiredLevelRange")),
              valid_range(value(item, "RequiredTierAttackPowerRange")), tuple(sorted(materials)), file_name)
    return coordinate, native


def originals(base):
    book = original(base, ROOT)
    prefix = "/Database/"
    names = [entry.attrib["value"] for entry in book.findall("item")]
    need(all(name.startswith(prefix) for name in names), "not a Database path")
    leaves = [name.removeprefix(prefix) for name in names]
    need(set(leaves) == PINNED_SOURCES.keys() - {ROOT} and len(leaves) == 5, "incomplete origin book")
    by_recipe = {}
    for leaf in leaves:
        for shop in original(base, leaf).findall("item"):
            for entry in shop.findall("CraftItems/item"):
                key, record = raw_recipe(leaf, value(shop, "Id"), entry)
                need(key not in by_recipe, "duplicate authoritative recipe")
                by_recipe[key] = record
    return by_recipe


def reconcile(base, target):
    need(target.is_file() and 0 < target.stat().st_size <= 8 << 20, "unbounded local preview")
    data = target.read_bytes()
    observed = json.loads(data)
    need(observed["schema"] == "zenith.recipe-codex.v1" and observed["dropSourcesVerified"] is False,
         "invalid reading scope")
    need(observed["sources"] == PINNED_SOURCES, "not provenance-matched")
    reference = originals(base)
    by_recipe = {}
    unresolved = Counter()
    product_status = Counter()
    inputs = 0
    for item in observed["recipes"]:
        key = (item["shop"], item["recipeId"])
        expected = PINNED_SOURCES[item["source"]]
        need(key not in by_recipe and expected == item["sourceSha256"], "unrelated row provenance")
        mats = collect_materials(item, unresolved)
        product_status[item["productStatus"]] += 1
        inputs += len(mats)
        by_recipe[key] = (item["product"], item["quantity"], item["gold"], tuple(item["level"]),
                          tuple(item["tier"]), mats, item["source"])
    need(by_recipe == reference and len(reference) == observed["recipeCount"] == 1626, "field-level mismatch")
    outputs = {row[0] for row in reference.values()}
    need(len(outputs) == 744 and inputs == 5224, "material or distinct output coverage changed")
    return {"source_files": len(PINNED_SOURCES), "recipes": len(reference), "products": len(outputs),
            "materials": inputs,
            "product_status": dict(product_status), "material_status": dict(unresolved),
            "exact_recipe_fields": True, "json_sha256": sha256(data).hexdigest(), "formal_acceptance": False}


def collect_materials(item, notes):
    pairs = []
    for row in item["inputs"]:
        notes[row["status"]] += 1
        pairs.append((row["code"], row["qty"]))
    return tuple(sorted(pairs))


def main():
    parser = argparse.ArgumentParser(description="Independent original recipe export reconciliation")
    parser.add_argument("resource", type=Path)
    parser.add_argument("export", type=Path, metavar="LOCAL_EXPORT")
    args = parser.parse_args()
    base = args.resource.resolve(strict=True) / "Common/Database"
    print(json.dumps(reconcile(base, args.export), sort_keys=True))


if __name__ == "__main__":
    main()
