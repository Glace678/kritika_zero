"""【模块职责】从仓库原版 Lua 公式、Java 经济服务与可选外部 SQLite/XML 自动抽取 11 类经济规则源。
【上游入口与下游输出】供 l113_arbitrage_cycle_finder_pr1503 与单测调用；输出忠实定价求值器、抽取报告与基线经济图。
【线程模型与不变量】纯只读离线解析，零第三方依赖；不修改仓库文件、不写数据库、100% 忠于原版公式。
【安全修改指南】修改后运行 python3 -m unittest discover -s tools/balance_simulator -p "test_l113_*.py" -v。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from pathlib import Path
import math
import re
import sqlite3
import sys
import xml.etree.ElementTree as ET

_THIS_DIR = str(Path(__file__).resolve().parent)
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

from l113_enhance_markov import (
    BASIS_POINTS,
    HIGH_TIER_LIMITS,
    HIGH_TIER_MIN_LEVEL,
    HIGH_TIER_TARGETS,
    MAX_ENHANCE_LEVEL,
    VANILLA_CHANCE_BPS,
    VANILLA_DOWNGRADE_MIN_LEVEL,
    high_tier_prd_profile,
    solo_enhance_chance_bps,
    solo_level_expected_attempts,
)


REQUIRED_SOURCE_SPECS = (
    ("GetPrice.lua", "resource-minimal/Common/Script/Formula/GetPrice.lua"),
    ("PriceTable.lua", "resource-minimal/Common/Script/Formula/PriceTable.lua"),
    ("GetDisassembleFee.lua", "resource-minimal/Common/Script/Formula/GetDisassembleFee.lua"),
    ("GetDisassembleOutputId.lua", "resource-minimal/Common/Script/Formula/GetDisassembleOutputId.lua"),
    ("Enhance.lua", "resource-minimal/Common/Script/Formula/Enhance.lua"),
    ("RecipeCodex.java", "server-source/src/main/java/org/jfzr/economy/RecipeCodex.java"),
    ("CraftingService.java", "server-source/src/main/java/org/jfzr/economy/CraftingService.java"),
    ("DisassembleService.java", "server-source/src/main/java/org/jfzr/economy/DisassembleService.java"),
    ("SalvageFormulas.java", "server-source/src/main/java/org/jfzr/economy/SalvageFormulas.java"),
    ("BuyBackService.java", "server-source/src/main/java/org/jfzr/economy/BuyBackService.java"),
    ("DirectPurchaseDao.java", "server-source/src/main/java/org/jfzr/data/dao/DirectPurchaseDao.java"),
)

AUXILIARY_SOURCE_SPECS = (
    ("P12CashExchange.java", "server-source/src/main/java/org/jfzr/feature/P12CashExchange.java"),
    ("SoloEconomy.java", "server-source/src/main/java/org/jfzr/balance/SoloEconomy.java"),
    ("EnhancementChain.java", "server-source/src/main/java/org/jfzr/balance/equilibrium/EnhancementChain.java"),
    ("p10_economy_catalog.py", "tools/p10_economy_catalog.py"),
)

DEFAULT_GRADE_RATES = {
    "LOW": 1.0,
    "MIDDLE": 1.2,
    "HIGH": 1.5,
    "RARE": 2.0,
    "RARE1": 2.1,
    "RARE2": 2.3,
    "RARE3": 2.5,
    "LEGENDARY": 2.5,
    "MYTH": 2.5,
    "HEAVEN": 2.5,
}

SOLO_GRADE_INDEX = {
    "MIDDLE": 2,
    "HIGH": 3,
    "RARE": 4,
    "RARE1": 4,
    "RARE2": 4,
    "RARE3": 4,
    "LEGENDARY": 5,
    "MYTH": 6,
    "HEAVEN": 7,
}


@dataclass(frozen=True)
class SourceExtractionRecord:
    name: str
    relative_path: str
    exists: bool
    encoding: str
    extracted: bool
    highlights: dict[str, object] = field(default_factory=dict)


@dataclass
class ExtractedEconomyRules:
    grade_rates: dict[str, float]
    equipment_prices: dict[int, float]
    common_prices: dict[int, float]
    artifact_enhance_factors: dict[int, float]
    halloween_fee_multipliers: dict[str, float]
    disassemble_jackpot_rate: float
    solo_guaranteed_stone_id: str
    solo_guaranteed_stone_qty: int
    pet_coin_id: str
    pet_coin_qty: int
    buyback_limit: int
    buyback_price_ratio: float
    light_enhance_fee: float
    light_enhance_rate_bonus: float
    sources: list[SourceExtractionRecord]
    auxiliary_sources: list[SourceExtractionRecord]
    solo_high_tier_targets: tuple[float, ...] = HIGH_TIER_TARGETS
    solo_high_tier_limits: tuple[int, ...] = HIGH_TIER_LIMITS

    def get_sell_price(self, item_level: int, item_grade: str, price_category: str) -> int:
        if price_category == "EQUIPMENT":
            base = self.equipment_prices.get(item_level, float(item_level * 6))
            legendary_rate = self.grade_rates.get("LEGENDARY", 2.5)
            price = base * legendary_rate * 1.2
            if item_level < 65 or item_grade == "RARE":
                price = 1.0
        else:
            price = self.common_prices.get(item_level, float(item_level * 5))
        return math.floor(price)

    def get_disassemble_fee(self, item_id: str, item_level: int, grade: str) -> int:
        raw = self._raw_disassemble_fee(item_id, item_level, grade)
        return max(1, math.floor(raw))

    def _raw_disassemble_fee(self, item_id: str, item_level: int, grade: str) -> float:
        if "Event_Halloween_TreasureBox_" in item_id:
            for suffix, mult in self.halloween_fee_multipliers.items():
                if suffix in item_id:
                    return self.get_sell_price(1, "LOW", "COMMON") * mult
        if "Treasure_Rg07" in item_id:
            return 6000.0
        if "TreasureBox" in item_id or "StageBox_RgEx_St07" in item_id:
            return self.get_sell_price(item_level, grade, "COMMON") * 10.0
        if "CraftGamble" in item_id:
            return float(self.get_sell_price(item_level, grade, "COMMON"))
        if any(tag in item_id for tag in ("GoldGamble", "LottoGamble", "MedalGamble")):
            return 10.0
        sell = self.get_sell_price(item_level, grade, "EQUIPMENT")
        g_rate = self.grade_rates.get(grade, 1.0)
        leg_rate = self.grade_rates.get("LEGENDARY", 2.5)
        fee = sell / 1.2 * g_rate / leg_rate * 0.3
        return max(1.0, fee)

    def get_enhance_fee(
        self, item_level: int, enhance_level: int, grade: str, equip_part: int = 0
    ) -> float:
        if equip_part in (15, 17, 21) and item_level > 69:
            art_grade = _artifact_grade_factor(grade)
            art_enh = self.artifact_enhance_factors.get(enhance_level, 1.0)
            return 16000.0 * art_grade * art_enh
        if equip_part in (27, 28, 29, 30, 31, 32):
            return (8000.0 + 2000.0 * (enhance_level + 1)) * _pet_grade_factor(grade)
        sell = self.get_sell_price(item_level, grade, "EQUIPMENT")
        g_rate = self.grade_rates.get(grade, 1.0)
        leg_rate = self.grade_rates.get("LEGENDARY", 2.5)
        poly = (enhance_level ** 3) / 5.0 + 10.0
        return sell / 1.2 * g_rate / leg_rate * poly * 0.8 * 0.95 * 0.8 * 0.5

    def disassemble_output_distribution(
        self, item_id: str, item_level: int, grade: str, equip_part: str = ""
    ) -> list[tuple[str, float]]:
        prefix = "Rg09_BlueSpring" if item_level >= 72 else "Break"
        base = _grade_output_key(prefix, item_id, item_level, grade, equip_part)
        if base in ("RgRd01_MYTH_70", "RgRd01_MYTH_70_Armor"):
            return [(base, 1.0)]
        bracket = _level_bracket_suffix(item_level)
        key = f"{base}{bracket}"
        if not grade:
            return [(key, 1.0)]
        p_jackpot = self.disassemble_jackpot_rate
        return [(key, 1.0 - p_jackpot), (f"{key}_Jackpot", p_jackpot)]

    @staticmethod
    def solo_sell_price(level: int, grade: str, category: str) -> int:
        cat = (category or "").upper()
        if cat in ("COMMON", "CONSUME", "MATERIAL"):
            k = 1
        elif cat in ("EQUIPMENT", "WEAPON", "ARMOR", "ACCESSORY"):
            k = 2
        else:
            k = 0
        clamped = max(1, min(150, level))
        g_val = SOLO_GRADE_INDEX.get((grade or "").upper(), 1)
        return k * clamped * g_val

    @staticmethod
    def solo_enhance_fee(item_level: int, enhance_level: int) -> int:
        lv = max(1, min(150, item_level))
        e = max(0, min(20, enhance_level))
        return 10 + 2 * lv + 5 * e * e

    @staticmethod
    def solo_enhance_chance_bp(enhance_level: int, misses: int) -> int:
        return solo_enhance_chance_bps(enhance_level, misses)

    @classmethod
    def solo_enhance_expected_cost(
        cls, item_level: int, target_level: int, pity: int = 11
    ) -> tuple[float, float]:
        """Exact absorbing Markov chain expected attempts and gold matching SoloEconomy/EnhancementChain."""
        if item_level < 1 or item_level > 150:
            raise ValueError(f"Unsupported item_level: {item_level}")
        if target_level < 1 or target_level > MAX_ENHANCE_LEVEL:
            raise ValueError(f"Unsupported target_level: {target_level}")
        total_attempts = 0.0
        total_gold = 0.0
        for level in range(target_level):
            fee = cls.solo_enhance_fee(item_level, level)
            expected_attempts = solo_level_expected_attempts(level, pity=pity)
            total_attempts += expected_attempts
            total_gold += expected_attempts * fee
        return total_attempts, total_gold

    def _vanilla_enhance_steps(
        self,
        item_level: int,
        max_level: int,
        grade: str,
        has_protection: bool,
    ) -> list[tuple[float, float]]:
        steps: list[tuple[float, float]] = []
        prev_att = 0.0
        prev_gold = 0.0
        for level in range(max_level):
            fee = max(1, math.floor(self.get_enhance_fee(item_level, level, grade)))
            prob = VANILLA_CHANCE_BPS[level] / float(BASIS_POINTS)
            if prob <= 0.0:
                raise ValueError(f"Non-positive enhance probability at level {level}: {prob}")
            if not has_protection and level >= VANILLA_DOWNGRADE_MIN_LEVEL:
                fail = 1.0 - prob
                att = (1.0 + fail * prev_att) / prob
                gold = (float(fee) + fail * prev_gold) / prob
            else:
                att = 1.0 / prob
                gold = float(fee) / prob
            steps.append((att, gold))
            prev_att, prev_gold = att, gold
        return steps

    def vanilla_enhance_step_cost(
        self,
        item_level: int,
        from_level: int,
        grade: str = "HIGH",
        has_protection: bool = False,
    ) -> tuple[float, float]:
        """Exact vanilla +k -> +(k+1) expected (attempts, gold) with curEnh >= 10 downgrade chain."""
        if item_level < 1 or item_level > 150:
            raise ValueError(f"Unsupported item_level: {item_level}")
        if from_level < 0 or from_level >= MAX_ENHANCE_LEVEL:
            raise ValueError(f"Unsupported enhancement level: {from_level}")
        return self._vanilla_enhance_steps(item_level, from_level + 1, grade, has_protection)[-1]

    def vanilla_enhance_expected_cost(
        self,
        item_level: int,
        target_level: int,
        grade: str = "HIGH",
        has_protection: bool = False,
    ) -> tuple[float, float]:
        """Exact cumulative vanilla +0 -> +target expected (attempts, gold) with curEnh >= 10 downgrade."""
        if item_level < 1 or item_level > 150:
            raise ValueError(f"Unsupported item_level: {item_level}")
        if target_level < 1 or target_level > MAX_ENHANCE_LEVEL:
            raise ValueError(f"Unsupported target_level: {target_level}")
        steps = self._vanilla_enhance_steps(item_level, target_level, grade, has_protection)
        return sum(a for a, _ in steps), sum(g for _, g in steps)


def read_text_auto(path: Path) -> tuple[str, str]:
    raw = path.read_bytes()
    if raw.startswith(b"\xef\xbb\xbf"):
        return raw[3:].decode("utf-8"), "utf-8-sig"
    try:
        return raw.decode("utf-8"), "utf-8"
    except UnicodeDecodeError:
        return raw.decode("cp949", errors="replace"), "cp949"


def _artifact_grade_factor(grade: str) -> float:
    return {
        "LOW": 1.0,
        "MIDDLE": 1.0,
        "HIGH": 1.5,
        "RARE": 2.0,
        "LEGENDARY": 2.5,
    }.get(grade, 5.0)


def _pet_grade_factor(grade: str) -> float:
    return {"LOW": 1.0, "MIDDLE": 1.0, "HIGH": 1.0, "RARE": 2.0, "LEGENDARY": 4.0}.get(grade, 8.0)


def _grade_output_key(
    prefix: str, item_id: str, item_level: int, grade: str, equip_part: str
) -> str:
    if grade == "HEAVEN":
        if "75_05" in item_id:
            return f"{prefix}_Mystery02"
        if "75_04" in item_id:
            part_tag = _heaven_part_tag(equip_part)
            return f"{prefix}_Mystery{part_tag}"
        return f"{prefix}_Heaven"
    if grade == "MYTH":
        if item_level >= 75:
            return f"{prefix}_Myth"
        return "RgRd01_MYTH_70" if ("WP" in item_id or "ACC" in item_id) else "RgRd01_MYTH_70_Armor"
    mapping = {
        "MIDDLE": "_Middle",
        "HIGH": "_High",
        "RARE": "_Rare",
        "RARE1": "_Rare",
        "RARE2": "_Rare",
        "RARE3": "_Rare",
        "LEGENDARY": "_Legendary",
    }
    return f"{prefix}{mapping.get(grade, '_Low')}"


def _heaven_part_tag(equip_part: str) -> str:
    if equip_part == "MAIN_WEAPON":
        return "_Weapon"
    if equip_part in ("HEAD", "UPPER", "LOWER", "HAND", "FOOT"):
        return "_Armor"
    if equip_part in ("EAR", "NECK", "FINGER"):
        return "_ACC"
    return ""


def _level_bracket_suffix(item_level: int) -> str:
    if 1 <= item_level <= 4:
        return "_1"
    if 5 <= item_level <= 69:
        return f"_{(item_level // 5) * 5}"
    if item_level == 70:
        return "_70"
    return ""


def _parse_price_table(text: str) -> tuple[dict[str, float], dict[int, float], dict[int, float]]:
    rates: dict[str, float] = {}
    equip: dict[int, float] = {}
    common: dict[int, float] = {}
    for grade, val in re.findall(r'ItemPriceRateByGrade\["([^"]+)"\]\s*=\s*([0-9.]+)', text):
        rates[grade] = float(val)
    for lv, val in re.findall(r"EquipmentPrice\[(\d+)\]\s*=\s*([0-9.]+)", text):
        equip[int(lv)] = float(val)
    for lv, val in re.findall(r"CommonItemPrice\[(\d+)\]\s*=\s*([0-9.]+)", text):
        common[int(lv)] = float(val)
    return rates, equip, common


def _parse_enhance_lua(text: str) -> tuple[dict[int, float], float, float]:
    factors: dict[int, float] = {}
    for lv, val in re.findall(r"enhanceLevel\s*==\s*(\d+)\s+then\s+artifact_enhance\s*=\s*([0-9.]+)", text):
        factors[int(lv)] = float(val)
    light_fee_m = re.search(r"function\s+GetLightEnhanceFee.*?return\s+([0-9.]+)", text, re.S)
    light_rate_m = re.search(r"function\s+GetIncreaseLightEnhanceSuccessRate.*?return\s+([0-9.]+)", text, re.S)
    light_fee = float(light_fee_m.group(1)) if light_fee_m else 400.0
    light_rate = float(light_rate_m.group(1)) if light_rate_m else 0.2
    return factors, light_fee, light_rate


def _parse_disassemble_fee_lua(text: str) -> dict[str, float]:
    pattern = r'string\.find\(inputItemId,\s*"(\d+_\d+)"\).*?return\s+GetSellPrice\(1,\s*"LOW",\s*"COMMON"\)\s*\*\s*([0-9.]+)'
    return {k: float(v) for k, v in re.findall(pattern, text, re.S)}


def _parse_solo_high_tier_prd(text: str) -> tuple[tuple[float, ...], tuple[int, ...]]:
    targets_m = re.search(r"HIGH_TIER_TARGETS\s*=\s*\{([^}]+)\}", text)
    limits_m = re.search(r"HIGH_TIER_LIMITS\s*=\s*\{([^}]+)\}", text)
    if not targets_m or not limits_m:
        return HIGH_TIER_TARGETS, HIGH_TIER_LIMITS
    targets = tuple(float(tok.strip()) for tok in targets_m.group(1).split(",") if tok.strip())
    limits = tuple(int(tok.strip()) for tok in limits_m.group(1).split(",") if tok.strip())
    if len(targets) != len(limits) or not targets:
        return HIGH_TIER_TARGETS, HIGH_TIER_LIMITS
    return targets, limits


def _extract_source_record(repo_root: Path, name: str, rel_path: str) -> tuple[SourceExtractionRecord, str]:
    full_path = repo_root / rel_path
    if not full_path.is_file():
        return SourceExtractionRecord(name, rel_path, False, "missing", False, {}), ""
    text, enc = read_text_auto(full_path)
    highlights = _summarize_source(name, text)
    return SourceExtractionRecord(name, rel_path, True, enc, bool(highlights), highlights), text


def _summarize_source(name: str, text: str) -> dict[str, object]:
    if name == "GetPrice.lua":
        return {
            "has_low_level_floor": "itemLevel < 65" in text and 'itemGrade == "RARE"' in text,
            "uses_math_floor": "math.floor" in text,
        }
    if name == "PriceTable.lua":
        r, e, c = _parse_price_table(text)
        return {"grades": len(r), "equipment_levels": len(e), "common_levels": len(c)}
    if name == "GetDisassembleFee.lua":
        return {"has_min_fee_1": "math.max( 1, disassembleFee )" in text, "factor": 0.3}
    if name == "GetDisassembleOutputId.lua":
        m = re.search(r"rand\s*<\s*([0-9.]+)", text)
        return {"jackpot_threshold": float(m.group(1)) if m else 0.05, "lines": len(text.splitlines())}
    if name == "Enhance.lua":
        factors, light_fee, light_rate = _parse_enhance_lua(text)
        return {"artifact_levels": len(factors), "light_enhance_fee": light_fee, "light_rate": light_rate}
    if name == "RecipeCodex.java":
        return {"max_depth": _int_const(text, "MAX_DEPTH", 12), "max_edges": _int_const(text, "MAX_EDGES", 10000)}
    if name == "CraftingService.java":
        return {"shop_manifest": "ShopInfoList.xml" in text, "craft_tag": "CraftItems" in text}
    if name == "DisassembleService.java":
        return {"solo_stone": "Event_Bind_EnhanceStone" in text, "pet_coin": "Token_PetCoin_01_ACBind" in text}
    if name == "SalvageFormulas.java":
        return {"fee_floor_1": "Math.max(1, (int) Math.floor(fee))" in text}
    if name == "BuyBackService.java":
        return {"limit": _int_const(text, "LIMIT", 16), "exact_sale_price": "-sale.price()" in text}
    if name == "DirectPurchaseDao.java":
        return {"has_package_table": "direct_purchase_package" in text, "has_gold_flag": "is_gold_usable" in text}
    if name == "P12CashExchange.java":
        return {"default_hours": _int_const(text, "DEFAULT_ORDER_HOURS", 24), "has_exchange_rate": "exchange_rate" in text}
    if name == "SoloEconomy.java":
        targets, limits = _parse_solo_high_tier_prd(text)
        return {
            "has_sell": "sell(" in text,
            "has_enhance_chance": "enhanceChance(" in text,
            "high_tier_targets": list(targets),
            "high_tier_limits": list(limits),
            "high_tier_plus15_first_bps": high_tier_prd_profile(HIGH_TIER_MIN_LEVEL).chance_bps(0),
        }
    if name == "EnhancementChain.java":
        return {"basis_points": _int_const(text, "BASIS_POINTS", 10000), "pity": _int_const(text, "UNFORCED_PITY", 11)}
    return {"stone_id": "Event_Bind_EnhanceStone" in text}


def _int_const(text: str, name: str, default: int) -> int:
    match = re.search(rf"\b{name}\s*=\s*([0-9_]+)", text)
    return int(match.group(1).replace("_", "")) if match else default


def extract_economy_rules(repo_root: str | Path) -> ExtractedEconomyRules:
    root = Path(repo_root)
    records: list[SourceExtractionRecord] = []
    texts: dict[str, str] = {}
    for name, rel in REQUIRED_SOURCE_SPECS:
        rec, txt = _extract_source_record(root, name, rel)
        records.append(rec)
        texts[name] = txt
    aux_records: list[SourceExtractionRecord] = []
    for name, rel in AUXILIARY_SOURCE_SPECS:
        rec, txt = _extract_source_record(root, name, rel)
        aux_records.append(rec)
        texts[name] = txt

    rates, equip_prices, common_prices = _parse_price_table(texts.get("PriceTable.lua", ""))
    artifact_factors, light_fee, light_rate = _parse_enhance_lua(texts.get("Enhance.lua", ""))
    halloween_mults = _parse_disassemble_fee_lua(texts.get("GetDisassembleFee.lua", ""))
    jackpot_m = re.search(r"rand\s*<\s*([0-9.]+)", texts.get("GetDisassembleOutputId.lua", ""))
    jackpot_rate = float(jackpot_m.group(1)) if jackpot_m else 0.05
    buyback_limit = _int_const(texts.get("BuyBackService.java", ""), "LIMIT", 16)
    solo_targets, solo_limits = _parse_solo_high_tier_prd(texts.get("SoloEconomy.java", ""))

    return ExtractedEconomyRules(
        grade_rates=rates or dict(DEFAULT_GRADE_RATES),
        equipment_prices=equip_prices,
        common_prices=common_prices,
        artifact_enhance_factors=artifact_factors,
        halloween_fee_multipliers=halloween_mults,
        disassemble_jackpot_rate=jackpot_rate,
        solo_guaranteed_stone_id="Event_Bind_EnhanceStone",
        solo_guaranteed_stone_qty=1,
        pet_coin_id="Token_PetCoin_01_ACBind",
        pet_coin_qty=2,
        buyback_limit=buyback_limit,
        buyback_price_ratio=1.0,
        light_enhance_fee=light_fee,
        light_enhance_rate_bonus=light_rate,
        sources=records,
        auxiliary_sources=aux_records,
        solo_high_tier_targets=solo_targets,
        solo_high_tier_limits=solo_limits,
    )


def load_optional_sqlite(db_path: str | Path) -> dict[str, list[dict[str, object]]]:
    """Read-only loader for optional external SDB SQLite tables (ItemInfo, Disassembly, DirectPurchase)."""
    path = Path(db_path)
    if not path.is_file():
        return {"items": [], "disassembly": [], "direct_purchase": []}
    uri = path.resolve().as_uri() + "?mode=ro"
    conn = sqlite3.connect(uri, uri=True)
    conn.row_factory = sqlite3.Row
    try:
        tables = {r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        items = _query_rows(conn, "SELECT Id, ItemLevel, Grade, InventoryTab, BuyPrice, SellPrice FROM ItemInfo") if "ItemInfo" in tables else []
        disassembly = _query_disassembly_rows(conn) if {"ItemDisassemblyInfo", "DisassemblyOutput"} <= tables else []
        direct_purchase = _query_direct_purchase_rows(conn) if "direct_purchase_product" in tables else []
        return {"items": items, "disassembly": disassembly, "direct_purchase": direct_purchase}
    finally:
        conn.close()


def _query_rows(conn: sqlite3.Connection, sql: str) -> list[dict[str, object]]:
    try:
        return [dict(row) for row in conn.execute(sql).fetchall()]
    except sqlite3.OperationalError:
        return []


def _query_disassembly_rows(conn: sqlite3.Connection) -> list[dict[str, object]]:
    sql = (
        "SELECT i.Id AS recipe_key, o.ItemId AS output_item, o.QuantityRange AS qty_range "
        "FROM ItemDisassemblyInfo i JOIN DisassemblyOutput o "
        "ON CAST(o._parent_row_id AS INTEGER)=i.row_id AND o._parent_table='ItemDisassemblyInfo'"
    )
    return _query_rows(conn, sql)


def _query_direct_purchase_rows(conn: sqlite3.Connection) -> list[dict[str, object]]:
    sql = (
        "SELECT oid_product, product_id, item_count, price, discount_price, "
        "is_cash_usable, is_gold_usable FROM direct_purchase_product WHERE enabled=1"
    )
    return _query_rows(conn, sql)


def load_optional_xml_dir(xml_dir: str | Path) -> list[dict[str, object]]:
    """Parse optional CraftingService ShopInfoList.xml / CraftItems XML directory."""
    root_dir = Path(xml_dir)
    manifest = root_dir / "ShopInfoList.xml"
    if not manifest.is_file():
        return []
    recipes: list[dict[str, object]] = []
    manifest_root = ET.parse(manifest).getroot()
    for ref in manifest_root.findall(".//item"):
        rel = (ref.text or ref.attrib.get("value", "")).strip().lstrip("/")
        shop_file = root_dir / rel
        if not shop_file.is_file():
            continue
        _parse_shop_xml(shop_file, recipes)
    return recipes


def _parse_shop_xml(shop_file: Path, out: list[dict[str, object]]) -> None:
    tree_root = ET.parse(shop_file).getroot()
    for shop in tree_root.findall(".//item"):
        shop_id = _xml_child_text(shop, "Id")
        craft_node = shop.find("CraftItems")
        if not shop_id or craft_node is None:
            continue
        for entry in craft_node.findall("item"):
            recipe = _parse_craft_entry(shop_id, entry)
            if recipe is not None:
                out.append(recipe)


def _parse_craft_entry(shop_id: str, entry: ET.Element) -> dict[str, object] | None:
    val = entry.find("value")
    if val is None:
        return None
    output_id = _xml_child_text(val, "OutputItemId")
    if not output_id:
        return None
    mats: dict[str, int] = {}
    req_node = val.find("RequiredItems")
    if req_node is not None:
        for pair in req_node.findall("item"):
            k = _xml_child_text(pair, "key")
            v = _xml_child_text(pair, "value")
            if k and v.isdigit():
                mats[k] = int(v)
    return {
        "shop": shop_id,
        "recipe_id": _xml_child_text(entry, "key"),
        "output_item": output_id,
        "output_count": int(_xml_child_text(val, "OutputItemStackCount") or "1"),
        "required_gold": int(_xml_child_text(val, "RequiredGold") or "0"),
        "materials": mats,
    }


def _xml_child_text(parent: ET.Element, tag: str) -> str:
    node = parent.find(tag)
    if node is None:
        return ""
    return (node.text or node.attrib.get("value", "")).strip()
