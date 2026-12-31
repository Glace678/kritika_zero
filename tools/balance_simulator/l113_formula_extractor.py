# 【模块职责】离线复刻原版 Lua 与单机 Java 双轨定价、分解费及强化费求值公式。
# 【上游入口与下游输出】供 l113_arbitrage_cycle_finder 与平衡审计测试调用，只读解析 resource-minimal 配方脚本。
# 【线程模型与不变量】纯内存只读计算，不修改任何存量脚本或数据库；严格保持原版取整、钳位与分支短路顺序。
# 【安全修改指南（供人类与轻量 AI 阅读）】调整公式须先核对 GetPrice/GetDisassembleFee/Enhance.lua 及对应 Java 实现，再跑 pytest。

from __future__ import annotations

from dataclasses import dataclass
import math
from pathlib import Path
import re
from typing import Literal

PricingMode = Literal["vanilla", "solo"]

_GRADE_RATE_RE = re.compile(
    r'ItemPriceRateByGrade\s*\[\s*"([^"]+)"\s*\]\s*=\s*([0-9]+(?:\.[0-9]+)?)'
)
_EQUIP_PRICE_RE = re.compile(
    r"EquipmentPrice\s*\[\s*(\d+)\s*\]\s*=\s*([0-9]+(?:\.[0-9]+)?)"
)
_COMMON_PRICE_RE = re.compile(
    r"CommonItemPrice\s*\[\s*(\d+)\s*\]\s*=\s*([0-9]+(?:\.[0-9]+)?)"
)

_HALLOWEEN_MULTIPLIERS: tuple[tuple[str, int], ...] = (
    ("15_1", 290),
    ("15_2", 414),
    ("15_3", 592),
    ("15_4", 846),
    ("15_5", 1208),
    ("30_1", 580),
    ("30_2", 828),
    ("30_3", 1182),
    ("30_4", 1690),
    ("30_5", 2414),
    ("40_1", 772),
    ("40_2", 1104),
    ("40_3", 1576),
    ("40_4", 2252),
    ("40_5", 3218),
    ("50_1", 966),
    ("50_2", 1380),
    ("50_3", 1970),
    ("50_4", 2816),
    ("50_5", 4022),
    ("60_1", 2318),
    ("60_2", 3312),
    ("60_3", 4730),
    ("60_4", 6756),
    ("60_5", 9652),
)

_ARTIFACT_ENHANCE_TABLE: dict[int, float] = {
    1: 1.2,
    2: 1.4,
    3: 1.5,
    4: 1.7,
    5: 1.9,
    6: 2.0,
    7: 2.1,
    8: 2.2,
    9: 2.4,
    10: 2.6,
    11: 2.7,
    12: 3.7,
    13: 4.9,
    14: 6.1,
    15: 7.3,
    16: 9.5,
    17: 11.7,
    18: 13.9,
    19: 16.1,
    20: 18.3,
    21: 20.5,
    22: 22.7,
    23: 24.9,
    24: 27.0,
}

_ENHANCE_GRADE_PARAMS: dict[str, tuple[float, float, int]] = {
    "LOW": (1.0, 1.0, 1),
    "MIDDLE": (1.2, 1.0, 1),
    "HIGH": (1.5, 1.5, 1),
    "RARE": (2.0, 2.0, 2),
    "RARE1": (2.1, 1.0, 1),
    "RARE2": (2.3, 1.0, 1),
    "RARE3": (2.5, 1.0, 1),
    "LEGENDARY": (2.5, 2.5, 4),
}

_VANILLA_JAVA_GRADE_RATES: dict[str, float] = {
    "LOW": 1.0,
    "MIDDLE": 1.2,
    "HIGH": 1.5,
    "RARE": 2.0,
    "RARE1": 2.1,
    "RARE2": 2.3,
}

_SOLO_GRADE_MULTIPLIERS: dict[str, int] = {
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

_SOLO_COMMON_CATEGORIES = frozenset({"COMMON", "CONSUME", "MATERIAL"})
_SOLO_EQUIPMENT_CATEGORIES = frozenset({"EQUIPMENT", "WEAPON", "ARMOR", "ACCESSORY"})
_ARTIFACT_PARTS = frozenset({15, 17, 21})
_PET_PARTS = frozenset({27, 28, 29, 30, 31, 32})


@dataclass(frozen=True)
class PriceTable:
    """从 PriceTable.lua 提取的价格基础表。"""

    grade_rates: dict[str, float]
    equipment_prices: dict[int, float]
    common_item_prices: dict[int, float]


@dataclass(frozen=True)
class DisassembleFeeQuote:
    """分解手续费双侧求值结果（保留钳位前原始浮点、Lua 结果与 Java 截断值）。"""

    raw_fee: float
    lua_fee: float
    java_fee: int
    matched_branch: str


@dataclass(frozen=True)
class EnhanceFeeQuote:
    """强化手续费双轨求值结果。"""

    raw_lua_fee: float
    vanilla_java_fee: int
    solo_fee: int
    branch: str


def default_formula_dir() -> Path:
    """返回仓库内默认 Lua 公式脚本目录。"""
    repo_root = Path(__file__).resolve().parents[2]
    return repo_root / "resource-minimal" / "Common" / "Script" / "Formula"


def read_lua_text(path: Path) -> str:
    """按 UTF-8 优先、失败回退 cp949(errors='replace') 解码含韩文注释的 Lua 文件。"""
    raw = path.read_bytes()
    if raw.startswith(b"\xef\xbb\xbf"):
        raw = raw[3:]
    try:
        return raw.decode("utf-8")
    except UnicodeDecodeError:
        return raw.decode("cp949", errors="replace")


def load_price_table(formula_dir: Path | None = None) -> PriceTable:
    """解析 PriceTable.lua 中的品质倍率、装备基价与普通物品基价表。"""
    base_dir = formula_dir if formula_dir is not None else default_formula_dir()
    source = read_lua_text(base_dir / "PriceTable.lua")
    grade_rates = {m.group(1): float(m.group(2)) for m in _GRADE_RATE_RE.finditer(source)}
    equipment_prices = {
        int(m.group(1)): float(m.group(2)) for m in _EQUIP_PRICE_RE.finditer(source)
    }
    common_item_prices = {
        int(m.group(1)): float(m.group(2)) for m in _COMMON_PRICE_RE.finditer(source)
    }
    if not grade_rates or not equipment_prices or not common_item_prices:
        raise ValueError(f"PriceTable.lua 缺少必要价格表定义: {base_dir / 'PriceTable.lua'}")
    return PriceTable(
        grade_rates=grade_rates,
        equipment_prices=equipment_prices,
        common_item_prices=common_item_prices,
    )


def solo_grade_multiplier(grade: str | None) -> int:
    """复刻 SoloEconomy.java:L12-L22 品质乘数。"""
    key = (grade or "").strip().upper()
    return _SOLO_GRADE_MULTIPLIERS.get(key, 1)


def solo_sell_price(level: int, grade: str | None, category: str | None) -> int:
    """复刻 SoloEconomy.java:L24-L32 线性回收卖价。"""
    cat = (category or "").strip().upper()
    if cat in _SOLO_COMMON_CATEGORIES:
        factor = 1
    elif cat in _SOLO_EQUIPMENT_CATEGORIES:
        factor = 2
    else:
        factor = 0
    clamped_level = max(1, min(150, int(level)))
    return factor * clamped_level * solo_grade_multiplier(grade)


def solo_enhance_fee(level: int, enhance_level: int) -> int:
    """复刻 SoloEconomy.java:L34-L37 单机强化费。"""
    clamped_enhance = max(0, min(20, int(enhance_level)))
    clamped_level = max(1, min(150, int(level)))
    return 10 + 2 * clamped_level + 5 * clamped_enhance * clamped_enhance


def vanilla_java_enhance_fee(item_level: int, grade: str | None, enhance_level: int) -> int:
    """复刻 EnhanceService.java:L60-L84 的 Java 侧原版强化费计算。"""
    lv = max(1, min(150, int(item_level)))
    enh = max(0, min(20, int(enhance_level)))
    grade_key = (grade or "").strip().upper()
    grade_rate = _VANILLA_JAVA_GRADE_RATES.get(grade_key, 2.5)
    sell_price = 1.0
    if lv >= 65 and grade_key != "RARE":
        sell_price = float(math.floor((19.0 * lv) * 2.5 * 1.2))
    poly = (enh * enh * enh) / 5.0 + 10.0
    result = sell_price / 1.2 * grade_rate / 2.5 * poly * 0.8 * 0.95 * 0.8 * 0.5
    return max(1, int(math.floor(result)))


class DualTrackFormulaEvaluator:
    """原版(vanilla)与单机(solo)双轨定价及手续费离线求值器。"""

    def __init__(self, price_table: PriceTable) -> None:
        self._table = price_table

    @classmethod
    def from_formula_dir(cls, formula_dir: Path | None = None) -> DualTrackFormulaEvaluator:
        return cls(load_price_table(formula_dir))

    @property
    def price_table(self) -> PriceTable:
        return self._table

    def get_sell_price_vanilla(
        self, item_level: int, item_grade: str, price_category: str
    ) -> int:
        """复刻 GetPrice.lua:L1-L29 的原版卖价（含 lv<65 或 RARE 强制 1 金币）。"""
        if price_category == "EQUIPMENT":
            if item_level not in self._table.equipment_prices:
                raise KeyError(f"EquipmentPrice 缺少等级键: {item_level}")
            base = self._table.equipment_prices[item_level]
            price = base * self._table.grade_rates["LEGENDARY"] * 1.2
            if item_level < 65 or item_grade == "RARE":
                price = 1.0
        else:
            if item_level not in self._table.common_item_prices:
                raise KeyError(f"CommonItemPrice 缺少等级键: {item_level}")
            price = self._table.common_item_prices[item_level]
        return int(math.floor(price))

    def get_sell_price(
        self,
        item_level: int,
        item_grade: str,
        price_category: str,
        mode: PricingMode = "vanilla",
    ) -> int:
        """按 vanilla/solo 模式求值公式卖价。"""
        if mode == "solo":
            return solo_sell_price(item_level, item_grade, price_category)
        if mode == "vanilla":
            return self.get_sell_price_vanilla(item_level, item_grade, price_category)
        raise ValueError(f"不支持的定价模式: {mode}")

    def resolve_town_shop_sell_price(
        self,
        explicit_sell_price: int | None,
        item_level: int,
        item_grade: str | None,
        price_category: str | None,
        mode: PricingMode = "vanilla",
        min_unit_buy_gold: int | None = None,
    ) -> int:
        """忠实复刻 TownShopSync.java:L294-L320 的双轨卖价解析与买入下限校验。"""
        price = explicit_sell_price
        if price is None or price < 0:
            if mode != "solo":
                raise ValueError("No supported canonical selling price")
            price = solo_sell_price(item_level, item_grade, price_category)
        if price <= 0:
            raise ValueError("Unsellable item")
        if min_unit_buy_gold is not None and price > min_unit_buy_gold:
            raise ValueError("Sell price exceeds shop buy price")
        return int(price)

    def _match_special_disassemble_fee(
        self, item_id: str, item_level: int, grade: str
    ) -> tuple[float, str] | None:
        if "Event_Halloween_TreasureBox_" in item_id:
            for suffix, mult in _HALLOWEEN_MULTIPLIERS:
                if suffix in item_id:
                    fee = float(self.get_sell_price_vanilla(1, "LOW", "COMMON") * mult)
                    return fee, f"halloween_{suffix}"
            return None
        if "Treasure_Rg07" in item_id:
            return 6000.0, "treasure_rg07"
        if "TreasureBox" in item_id:
            return float(self.get_sell_price_vanilla(item_level, grade, "COMMON") * 10), "treasure_box"
        if "StageBox_RgEx_St07" in item_id:
            return float(self.get_sell_price_vanilla(item_level, grade, "COMMON") * 10), "stage_box_rgex_st07"
        if "CraftGamble" in item_id:
            return float(self.get_sell_price_vanilla(item_level, grade, "COMMON")), "craft_gamble_l65"
        if "GoldGamble" in item_id:
            return 10.0, "gold_gamble"
        if "LottoGamble" in item_id:
            return 10.0, "lotto_gamble"
        if "MedalGamble" in item_id:
            return 10.0, "medal_gamble"
        return None

    def get_disassemble_fee(
        self, input_item_id: str, input_item_level: int, grade: str
    ) -> DisassembleFeeQuote:
        """复刻 GetDisassembleFee.lua:L1-L87 与 SalvageFormulas.java:L115-L132。"""
        special = self._match_special_disassemble_fee(input_item_id, input_item_level, grade)
        if special is not None:
            raw_fee, branch = special
            lua_fee = raw_fee
        else:
            if grade not in self._table.grade_rates:
                raise KeyError(f"ItemPriceRateByGrade 缺少品质键: {grade}")
            sell_price = self.get_sell_price_vanilla(input_item_level, grade, "EQUIPMENT")
            grade_rate = self._table.grade_rates[grade]
            legendary_rate = self._table.grade_rates["LEGENDARY"]
            raw_fee = sell_price / 1.2 * grade_rate / legendary_rate * 0.3
            lua_fee = max(1.0, raw_fee)
            branch = "equipment_default"
        java_fee = max(1, int(math.floor(lua_fee)))
        return DisassembleFeeQuote(
            raw_fee=raw_fee,
            lua_fee=lua_fee,
            java_fee=java_fee,
            matched_branch=branch,
        )

    def get_enhance_fee(
        self,
        item_level: int,
        grade: str,
        enhance_level: int,
        equip_part: int = 1,
    ) -> EnhanceFeeQuote:
        """复刻 Enhance.lua:L7-L95、EnhanceService.java:L60-L84 与 SoloEconomy.enhanceFee。"""
        _, artifact_grade, pet_grade = _ENHANCE_GRADE_PARAMS.get(grade, (2.5, 5.0, 8))
        if equip_part in _ARTIFACT_PARTS and item_level > 69:
            mult = _ARTIFACT_ENHANCE_TABLE.get(enhance_level, 1.0)
            raw_lua = 16000.0 * artifact_grade * mult
            branch = "artifact_new"
        elif equip_part in _PET_PARTS:
            raw_lua = float((8000 + 2000 * (enhance_level + 1)) * pet_grade)
            branch = "pet"
        else:
            if grade not in self._table.grade_rates:
                raise KeyError(f"ItemPriceRateByGrade 缺少品质键: {grade}")
            sell_price = self.get_sell_price_vanilla(item_level, grade, "EQUIPMENT")
            grade_rate = self._table.grade_rates[grade]
            legendary_rate = self._table.grade_rates["LEGENDARY"]
            poly = (enhance_level * enhance_level * enhance_level) / 5.0 + 10.0
            raw_lua = (
                sell_price / 1.2 * grade_rate / legendary_rate * poly * 0.8 * 0.95 * 0.8 * 0.5
            )
            branch = "equipment_default"
        return EnhanceFeeQuote(
            raw_lua_fee=raw_lua,
            vanilla_java_fee=vanilla_java_enhance_fee(item_level, grade, enhance_level),
            solo_fee=solo_enhance_fee(item_level, enhance_level),
            branch=branch,
        )

    @staticmethod
    def get_light_enhance_fee() -> int:
        """复刻 Enhance.lua:L97-L100 的光属性强化固定费用。"""
        return 400
