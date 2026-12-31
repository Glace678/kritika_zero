#!/usr/bin/env python3
# 【模块职责】发布门禁：强制校验双端经济公式零偏差、严格买高于卖套利红线、32 位防溢出与原版分解 RARE 例外。
# 【上游入口与下游输出】供 CI/发布流程与 test_l197_formula_parity_gate.py 调用，只读加载 Lua 公式与服务端 jar 输出 JSON 报告。
# 【线程模型与不变量】无共享可变状态，不修改任何存量源码/脚本/数据库；所有价格非负且 <= INT32_MAX，强化费 > 0，分解费 >= 1。
# 【安全修改指南（供人类与轻量 AI 阅读）】调整采样或边界规则须同步验证 test_l197_formula_parity_gate.py，严禁放宽 sellPrice < buyPrice。
"""L197 release gate for dual-end economy formula parity, arbitrage redline, and RARE salvage rules."""

from __future__ import annotations

import argparse
import ctypes
from dataclasses import asdict, dataclass
import json
import math
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from typing import Any, Callable

INT32_MAX = 2_147_483_647
PRICE_GRADES = ("LOW", "MIDDLE", "HIGH", "RARE", "RARE1", "RARE2", "RARE3", "LEGENDARY", "MYTH", "HEAVEN", "UNKNOWN")
PRICE_CATEGORIES = ("COMMON", "CONSUME", "MATERIAL", "EQUIPMENT", "WEAPON", "ARMOR", "ACCESSORY", "UNKNOWN", "")
DISASSEMBLE_GRADES = ("LOW", "MIDDLE", "HIGH", "RARE", "RARE1", "RARE2", "RARE3", "LEGENDARY", "MYTH", "HEAVEN")
DISASSEMBLE_MONOTONIC_GRADES = tuple(g for g in DISASSEMBLE_GRADES if g != "RARE")
NON_INTEGER_BOUNDARY_LEVELS = (0.5, 64.5, 65.5, 70.25)

_SOLO_GRADES = {"MIDDLE": 2, "HIGH": 3, "RARE": 4, "RARE1": 4, "RARE2": 4, "RARE3": 4, "LEGENDARY": 5, "MYTH": 6, "HEAVEN": 7}
_SOLO_CATEGORIES = {"COMMON": 1, "CONSUME": 1, "MATERIAL": 1, "EQUIPMENT": 2, "WEAPON": 2, "ARMOR": 2, "ACCESSORY": 2}
_GRADE_RATE_RE = re.compile(r'ItemPriceRateByGrade\s*\[\s*"([^"]+)"\s*\]\s*=\s*([0-9]+(?:\.[0-9]+)?)')
_EQUIP_PRICE_RE = re.compile(r"EquipmentPrice\s*\[\s*(\d+)\s*\]\s*=\s*([0-9]+(?:\.[0-9]+)?)")
_COMMON_PRICE_RE = re.compile(r"CommonItemPrice\s*\[\s*(\d+)\s*\]\s*=\s*([0-9]+(?:\.[0-9]+)?)")

_JAVA_PROBE_SOURCE = r"""
import java.io.*; import java.nio.file.*; import java.util.*;
import org.jfzr.balance.SoloEconomy; import org.jfzr.economy.SalvageFormulas;
public final class L197EconomyProbe {
  public static void main(String[] args) throws Exception {
    SalvageFormulas sf = new SalvageFormulas(Path.of(args[0]));
    var rng = new SplittableRandom(1L);
    try (var br = new BufferedReader(new InputStreamReader(System.in));
         var out = new PrintWriter(new BufferedWriter(new OutputStreamWriter(System.out)))) {
      for (String line; (line = br.readLine()) != null; ) {
        String[] p = line.split("\t", -1);
        if ("SELL".equals(p[0])) out.println("SELL\t" + SoloEconomy.sell(Integer.parseInt(p[1]), p[2], p[3]));
        else if ("ENH".equals(p[0])) out.println("ENH\t" + SoloEconomy.enhanceFee(Integer.parseInt(p[1]), Integer.parseInt(p[2])));
        else if ("DIS".equals(p[0])) out.println("DIS\t" + sf.quote(p[1], Integer.parseInt(p[2]), p[3], "EQUIPMENT_TAB", "MAIN_WEAPON", rng).fee());
      }
      out.flush();
    }
  }
}
"""


@dataclass(frozen=True)
class PriceTable:
    grade_rates: dict[str, float]
    equipment_prices: dict[int, float]
    common_item_prices: dict[int, float]


@dataclass(frozen=True)
class ShopItem:
    item_id: str
    level: int
    grade: str
    category: str
    buy_price: int | float
    sell_price: int | float | None = None


@dataclass(frozen=True)
class Violation:
    check: str
    kind: str
    item_id: str
    level: int | float
    grade: str
    detail: str
    values: dict[str, Any]

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


def load_price_table(formula_dir: Path) -> PriceTable:
    """读取 PriceTable.lua 中的品质倍率与装备/普通物品基价表。"""
    raw = (formula_dir / "PriceTable.lua").read_bytes().lstrip(b"\xef\xbb\xbf")
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError:
        text = raw.decode("cp949", errors="replace")
    rates = {m.group(1): float(m.group(2)) for m in _GRADE_RATE_RE.finditer(text)}
    equips = {int(m.group(1)): float(m.group(2)) for m in _EQUIP_PRICE_RE.finditer(text)}
    commons = {int(m.group(1)): float(m.group(2)) for m in _COMMON_PRICE_RE.finditer(text)}
    if not rates or not equips or not commons:
        raise ValueError(f"PriceTable.lua 缺少必要价格表定义: {formula_dir}")
    return PriceTable(rates, equips, commons)


def mirror_solo_sell_price(level: int | float, grade: str, category: str) -> int:
    """精确镜像 GetPrice.lua 与 SoloEconomy.sell。"""
    raw = float(level)
    if not math.isfinite(raw):
        raw = 1.0
    lv = math.floor(max(1.0, min(150.0, raw)))
    return int(lv * _SOLO_GRADES.get((grade or "").upper(), 1) * _SOLO_CATEGORIES.get((category or "").upper(), 0))


def mirror_enhance_fee(level: int | float, enhance: int | float) -> int:
    """精确镜像 Enhance.lua 与 SoloEconomy.enhanceFee。"""
    lv_raw = float(level) if math.isfinite(float(level)) else 0.0
    enh_raw = float(enhance) if math.isfinite(float(enhance)) else 0.0
    lv = math.floor(max(1.0, min(150.0, lv_raw)))
    enh = math.floor(max(0.0, min(20.0, enh_raw)))
    return int(10 + 2 * lv + 5 * enh * enh)


def mirror_disassemble_fee(item_id: str, level: int | float, grade: str, table: PriceTable) -> int:
    """精确镜像原版 GetDisassembleFee.lua（含 validLevel 非整数回退与 RARE 例外）。"""
    if isinstance(level, bool) or not isinstance(level, (int, float)):
        return 1
    lv_f = float(level)
    if not math.isfinite(lv_f) or math.floor(lv_f) != lv_f:
        return 1
    lv = int(lv_f)
    grade_rate = table.grade_rates.get(grade)
    legend_rate = table.grade_rates.get("LEGENDARY")
    if not grade_rate or not legend_rate:
        return 1
    base = 1.0
    if lv >= 65 and grade != "RARE":
        equip_price = table.equipment_prices.get(lv)
        if equip_price is None:
            return 1
        base = float(math.floor(equip_price * legend_rate * 1.2))
    return max(1, int(math.floor(base / 1.2 * grade_rate / legend_rate * 0.3)))


class Lua54FormulaEvaluator:
    """通过 ctypes 调用本机 liblua5.4.so.0 执行客户端 Lua 经济公式脚本。"""

    def __init__(self, lib_path: Path, price_table_lua: Path, client_dir: Path) -> None:
        self._lib = ctypes.CDLL(str(lib_path))
        self._bind_signatures()
        self._state = self._lib.luaL_newstate()
        if not self._state:
            raise RuntimeError("luaL_newstate 返回空指针")
        self._lib.luaL_openlibs(self._state)
        self._exec_chunk(price_table_lua.read_bytes().lstrip(b"\xef\xbb\xbf"))
        for name in ("GetPrice.lua", "GetDisassembleFee.lua", "Enhance.lua"):
            self._exec_chunk((client_dir / name).read_bytes().lstrip(b"\xef\xbb\xbf"))
        helper = (
            "function __l197_enhance(lv, enh) return GetEnhanceFee("
            "{GetLevel=function() return lv end, GetEnhanceLevel=function() return enh end}) end"
        )
        self._exec_chunk(helper.encode("utf-8"))

    def _bind_signatures(self) -> None:
        vp, ci, cp, cd = ctypes.c_void_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_double
        specs = (
            ("luaL_newstate", [], vp), ("luaL_openlibs", [vp], None),
            ("luaL_loadstring", [vp, cp], ci), ("lua_pcallk", [vp, ci, ci, ci, ctypes.c_ssize_t, vp], ci),
            ("lua_getglobal", [vp, cp], None), ("lua_pushstring", [vp, cp], None),
            ("lua_pushnumber", [vp, cd], None), ("lua_tonumberx", [vp, ci, ctypes.POINTER(ci)], cd),
            ("lua_tolstring", [vp, ci, ctypes.POINTER(ctypes.c_size_t)], cp),
            ("lua_settop", [vp, ci], None), ("lua_close", [vp], None),
        )
        for name, argtypes, restype in specs:
            fn = getattr(self._lib, name)
            fn.argtypes = argtypes
            if restype is not None:
                fn.restype = restype

    def _exec_chunk(self, payload: bytes) -> None:
        if self._lib.luaL_loadstring(self._state, payload) != 0:
            raise RuntimeError(f"Lua 加载失败: {self._lib.lua_tolstring(self._state, -1, None)!r}")
        if self._lib.lua_pcallk(self._state, 0, 0, 0, 0, None) != 0:
            raise RuntimeError(f"Lua 执行失败: {self._lib.lua_tolstring(self._state, -1, None)!r}")

    def _call_number(self, fn_name: str, args: tuple[Any, ...]) -> float:
        self._lib.lua_getglobal(self._state, fn_name.encode("utf-8"))
        for arg in args:
            if isinstance(arg, str):
                self._lib.lua_pushstring(self._state, arg.encode("utf-8"))
            else:
                self._lib.lua_pushnumber(self._state, float(arg))
        if self._lib.lua_pcallk(self._state, len(args), 1, 0, 0, None) != 0:
            err = self._lib.lua_tolstring(self._state, -1, None)
            self._lib.lua_settop(self._state, 0)
            raise RuntimeError(f"Lua 调用 {fn_name} 失败: {err!r}")
        isnum = ctypes.c_int(0)
        result = self._lib.lua_tonumberx(self._state, -1, ctypes.byref(isnum))
        self._lib.lua_settop(self._state, 0)
        if not isnum.value:
            raise ValueError(f"Lua 函数 {fn_name} 未返回数值")
        return float(result)

    def sell_price(self, level: int | float, grade: str, category: str) -> float:
        return self._call_number("GetSellPrice", (level, grade, category))

    def enhance_fee(self, level: int | float, enhance: int | float) -> float:
        return self._call_number("__l197_enhance", (level, enhance))

    def disassemble_fee(self, item_id: str, level: int | float, grade: str) -> float:
        return self._call_number("GetDisassembleFee", (item_id, level, grade))

    def close(self) -> None:
        if self._state:
            self._lib.lua_close(self._state)
            self._state = None


def detect_liblua54() -> Path | None:
    """探测本机可用的 liblua5.4 共享库路径。"""
    candidates = (
        Path("/usr/lib/x86_64-linux-gnu/liblua5.4.so.0"),
        Path("/usr/lib/aarch64-linux-gnu/liblua5.4.so.0"),
        Path("/usr/lib/liblua5.4.so.0"),
    )
    return next((p for p in candidates if p.is_file()), None)


def _stage_java_formula_root(tmp: Path, server_repo: Path, client_dir: Path | None) -> Path:
    res = tmp / "res"
    dst = res / "Common" / "Script" / "Formula"
    dst.mkdir(parents=True)
    src_min = server_repo / "resource-minimal" / "Common" / "Script" / "Formula"
    for name in ("PriceTable.lua", "GetPrice.lua", "GetDisassembleFee.lua", "GetDisassembleOutputId.lua"):
        shutil.copy2(src_min / name, dst / name)
    if client_dir and (client_dir / "GetDisassembleFee.lua").is_file():
        shutil.copy2(client_dir / "GetDisassembleFee.lua", dst / "GetDisassembleFee.lua")
    return res


def run_java_economy_probe(
    server_repo: Path, client_dir: Path | None,
    price_samples: list[tuple[int, str, str]], enhance_samples: list[tuple[int, int]],
    disassemble_samples: list[tuple[str, int, str]],
) -> tuple[list[int], list[int], list[int]] | None:
    """编译并运行一次性 Java 探针，批量调用真实 SoloEconomy 与 SalvageFormulas。"""
    server_jar = server_repo / "app" / "server.jar"
    if not (shutil.which("javac") and shutil.which("java") and server_jar.is_file()):
        return None
    cp = f"{server_jar}:{server_repo / 'app' / 'lib' / '*'}"
    with tempfile.TemporaryDirectory() as tmpdir:
        tmp = Path(tmpdir)
        res_dir = _stage_java_formula_root(tmp, server_repo, client_dir)
        probe_java = tmp / "L197EconomyProbe.java"
        probe_java.write_text(_JAVA_PROBE_SOURCE, encoding="utf-8")
        subprocess.run(["javac", "--release", "21", "-cp", cp, "-d", str(tmp), str(probe_java)], check=True, capture_output=True, text=True)
        lines = [f"SELL\t{lv}\t{g}\t{c}" for lv, g, c in price_samples]
        lines.extend(f"ENH\t{lv}\t{enh}" for lv, enh in enhance_samples)
        lines.extend(f"DIS\t{iid}\t{lv}\t{g}" for iid, lv, g in disassemble_samples)
        proc = subprocess.run(
            ["java", "-Xmx256m", "-cp", f"{tmp}:{cp}", "L197EconomyProbe", str(res_dir)],
            input="\n".join(lines) + "\n", check=True, capture_output=True, text=True,
        )
    buckets: dict[str, list[int]] = {"SELL": [], "ENH": [], "DIS": []}
    for row in proc.stdout.splitlines():
        tag, raw_val = row.split("\t", 1)
        buckets[tag].append(int(raw_val))
    return buckets["SELL"], buckets["ENH"], buckets["DIS"]


def build_price_samples() -> list[tuple[int, str, str]]:
    """构造 1,287+ 组 GetPrice.lua 样本（覆盖 -10、0、1..150、151、INT32_MAX 与全品质/全分类）。"""
    levels = [-10, 0, *range(1, 151), 151, INT32_MAX]
    core_pairs = (
        ("LOW", "COMMON"), ("MIDDLE", "CONSUME"), ("HIGH", "MATERIAL"), ("RARE", "EQUIPMENT"),
        ("RARE1", "WEAPON"), ("LEGENDARY", "ARMOR"), ("MYTH", "ACCESSORY"), ("HEAVEN", "EQUIPMENT"),
    )
    samples = [(lv, grade, cat) for lv in levels for grade, cat in core_pairs]
    seen = set(samples)
    for grade in PRICE_GRADES:
        for cat in PRICE_CATEGORIES:
            key = (70, grade, cat)
            if key not in seen:
                samples.append(key)
                seen.add(key)
    return samples


def build_enhance_samples() -> list[tuple[int, int]]:
    """构造强化费边界样本矩阵。"""
    levels = (-10, 0, 1, 64, 65, 70, 150, 151, INT32_MAX)
    enhances = (-1, 0, 1, 5, 10, 15, 20, 21, INT32_MAX)
    return [(lv, enh) for lv in levels for enh in enhances]


def build_disassemble_samples(include_oob_levels: bool = True) -> list[tuple[str, int, str]]:
    """构造分解手续费样本（全量 1..150 整数等级 × 10 品质，含 86 处 lv>=65 RARE 例外）。"""
    levels = [-10, 0, *range(1, 151), 151, INT32_MAX] if include_oob_levels else list(range(1, 151))
    return [(f"Equip_Lv{lv}_{grade}", lv, grade) for lv in levels for grade in DISASSEMBLE_GRADES]


def default_shop_catalog() -> list[ShopItem]:
    """构造默认城镇商店基线清单（买价严格高于回收售价）。"""
    return [
        ShopItem("Shop_Potion_Lv1", 1, "LOW", "CONSUME", 10),
        ShopItem("Shop_Mat_Lv30", 30, "MIDDLE", "MATERIAL", 180),
        ShopItem("Shop_Sword_Lv64", 64, "HIGH", "WEAPON", 900),
        ShopItem("Shop_Armor_Lv65_Rare", 65, "RARE", "ARMOR", 1200),
        ShopItem("Shop_Blade_Lv70_Leg", 70, "LEGENDARY", "WEAPON", 2500),
        ShopItem("Shop_Ring_Lv150_Heaven", 150, "HEAVEN", "ACCESSORY", 10000),
    ]


def _check_dual_int32(
    check: str, item_id: str, level: int | float, grade: str,
    client_val: int | float, server_val: int | float, min_value: int,
) -> list[Violation]:
    """校验双端数值有限、在 [min_value, INT32_MAX] 内、无 32 位负值回绕且 0 误差。"""
    vals = {"client": client_val, "server": server_val, "min": min_value, "max": INT32_MAX}
    if not (math.isfinite(client_val) and math.isfinite(server_val)):
        return [Violation(check, "non_finite", item_id, level, grade, "非有限数值", vals)]
    violations: list[Violation] = []
    if client_val < 0 or server_val < 0 or client_val > INT32_MAX or server_val > INT32_MAX:
        violations.append(Violation(check, "int32_overflow", item_id, level, grade, "超出 32 位非负整型边界或发生负值回绕", vals))
    elif client_val < min_value or server_val < min_value:
        violations.append(Violation(check, "below_minimum", item_id, level, grade, f"费用低于下限 {min_value}", vals))
    if client_val != server_val:
        violations.append(Violation(check, "parity_mismatch", item_id, level, grade, "客户端与服务端计算结果存在偏差", vals))
    return violations


def validate_price_parity(
    samples: list[tuple[int, str, str]],
    client_fn: Callable[[int, str, str], int | float],
    server_fn: Callable[[int, str, str], int | float],
) -> list[Violation]:
    """校验 GetPrice.lua 与 SoloEconomy.sell 全样本 0 误差、非负及 32 位边界。"""
    violations: list[Violation] = []
    for lv, grade, cat in samples:
        violations.extend(_check_dual_int32("price_parity", f"Price_{cat or 'EMPTY'}_{grade}_{lv}", lv, grade, client_fn(lv, grade, cat), server_fn(lv, grade, cat), 0))
    return violations


def validate_enhance_parity(
    samples: list[tuple[int, int]],
    client_fn: Callable[[int, int], int | float],
    server_fn: Callable[[int, int], int | float],
) -> list[Violation]:
    """校验强化手续费双端 0 误差、严格正数且不溢出 32 位整型。"""
    violations: list[Violation] = []
    for lv, enh in samples:
        violations.extend(_check_dual_int32("enhance_parity", f"Enhance_Lv{lv}_E{enh}", lv, f"+{enh}", client_fn(lv, enh), server_fn(lv, enh), 1))
    return violations


def validate_shop_arbitrage(
    shop_items: list[ShopItem],
    sell_fn: Callable[[int, str, str], int | float] = mirror_solo_sell_price,
) -> list[Violation]:
    """强制校验每项商店商品严格满足 sellPrice < buyPrice，并防 32 位溢出。"""
    violations: list[Violation] = []
    for item in shop_items:
        sell_p = item.sell_price if item.sell_price is not None else sell_fn(item.level, item.grade, item.category)
        buy_p = item.buy_price
        payload = {"category": item.category, "sell_price": sell_p, "buy_price": buy_p, "delta": sell_p - buy_p}
        if not (math.isfinite(sell_p) and math.isfinite(buy_p)):
            violations.append(Violation("shop_arbitrage", "non_finite", item.item_id, item.level, item.grade, "买卖价非有限数", payload))
            continue
        if sell_p < 0 or sell_p > INT32_MAX or buy_p <= 0 or buy_p > INT32_MAX:
            violations.append(Violation("shop_arbitrage", "int32_overflow", item.item_id, item.level, item.grade, "买卖价越界或负值回绕", payload))
            continue
        if sell_p >= buy_p:
            kind = "arbitrage_equal_price" if sell_p == buy_p else "arbitrage_sell_exceeds_buy"
            msg = f"套利红线触发: {item.item_id} (Lv{item.level} {item.grade}) sellPrice={sell_p} >= buyPrice={buy_p}"
            violations.append(Violation("shop_arbitrage", kind, item.item_id, item.level, item.grade, msg, payload))
    return violations


def _check_monotonic_chain(kind: str, label: str, entries: list[tuple[int, str, int | float]]) -> list[Violation]:
    violations: list[Violation] = []
    prev: tuple[int, str, int | float] | None = None
    for lv, grade, fee in entries:
        if prev is not None and fee < prev[2]:
            detail = f"非 RARE {label}分解费非法降价: ({prev[0]},{prev[1]})={prev[2]} -> ({lv},{grade})={fee}"
            violations.append(Violation("disassemble_monotonicity", kind, f"Equip_Lv{lv}_{grade}", lv, grade, detail, {"prev_fee": prev[2], "fee": fee}))
        prev = (lv, grade, fee)
    return violations


def _check_disassemble_monotonicity(fee_grid: dict[tuple[int, str], int | float]) -> tuple[list[Violation], int]:
    """校验分解费品质/等级单调性，显式建模 lv>=65 RARE=1 原版例外。"""
    violations: list[Violation] = []
    rare_exceptions = 0
    for lv in range(1, 65):
        for grade in DISASSEMBLE_GRADES:
            fee = fee_grid.get((lv, grade))
            if fee is not None and fee != 1:
                violations.append(Violation("disassemble_monotonicity", "low_level_fee_violation", f"Equip_Lv{lv}_{grade}", lv, grade, "lv < 65 分解费应恒为 1", {"fee": fee}))
    for lv in range(65, 151):
        rare_fee = fee_grid.get((lv, "RARE"))
        if rare_fee == 1:
            rare_exceptions += 1
        elif rare_fee is not None:
            violations.append(Violation("disassemble_monotonicity", "rare_exception_drift", f"Equip_Lv{lv}_RARE", lv, "RARE", "lv >= 65 RARE 例外偏离原版 1 金币", {"fee": rare_fee}))
        grade_entries = [(lv, g, fee_grid[(lv, g)]) for g in DISASSEMBLE_MONOTONIC_GRADES if (lv, g) in fee_grid]
        violations.extend(_check_monotonic_chain("grade_monotonicity_drop", "品质", grade_entries))
    for grade in DISASSEMBLE_MONOTONIC_GRADES:
        level_entries = [(lv, grade, fee_grid[(lv, grade)]) for lv in range(65, 151) if (lv, grade) in fee_grid]
        violations.extend(_check_monotonic_chain("level_monotonicity_drop", "等级", level_entries))
    return violations, rare_exceptions


def validate_disassemble_parity_and_monotonicity(
    samples: list[tuple[str, int, str]], non_int_levels: tuple[float, ...],
    client_fn: Callable[[str, int | float, str], int | float],
    server_fn: Callable[[str, int, str], int | float],
) -> tuple[list[Violation], dict[str, int]]:
    """校验分解费双端 0 偏差、>= 1、非整数等级回退为 1 与原版 RARE 单调合规。"""
    violations: list[Violation] = []
    fee_grid: dict[tuple[int, str], int | float] = {}
    for item_id, lv, grade in samples:
        c_val, s_val = client_fn(item_id, lv, grade), server_fn(item_id, lv, grade)
        violations.extend(_check_dual_int32("disassemble_parity", item_id, lv, grade, c_val, s_val, 1))
        if 1 <= lv <= 150 and c_val == s_val:
            fee_grid[(lv, grade)] = s_val
    non_int_checked = 0
    for lv_float in non_int_levels:
        for grade in ("HIGH", "RARE", "LEGENDARY"):
            fee = client_fn(f"Equip_Float_{lv_float}_{grade}", lv_float, grade)
            non_int_checked += 1
            if fee != 1:
                violations.append(Violation("disassemble_non_integer", "non_integer_fallback_violation", f"Equip_Float_{lv_float}_{grade}", lv_float, grade, f"非整数等级 {lv_float} 未按 validLevel 语义回退为 1（实际={fee}）", {"fee": fee, "expected": 1}))
    mono_violations, rare_count = _check_disassemble_monotonicity(fee_grid)
    violations.extend(mono_violations)
    return violations, {"disassemble_samples": len(samples), "rare_exceptions_verified": rare_count, "non_integer_fallbacks_verified": non_int_checked}


def _resolve_client_formula_dir(server_repo: Path, explicit: Path | None) -> Path | None:
    if explicit and explicit.is_dir():
        return explicit
    sibling = server_repo.parent / "kritika123" / "Resource" / "Common" / "Script" / "Formula"
    return sibling if sibling.is_dir() else None


def _build_server_evaluators(
    price_table: PriceTable, java_out: tuple[list[int], list[int], list[int]] | None,
    price_samples: list[tuple[int, str, str]], enhance_samples: list[tuple[int, int]],
    dis_samples: list[tuple[str, int, str]],
) -> tuple[Callable[..., int], Callable[..., int], Callable[..., int], str]:
    if java_out is None:
        return mirror_solo_sell_price, mirror_enhance_fee, (lambda iid, lv, g: mirror_disassemble_fee(iid, lv, g, price_table)), "python_mirror"
    s_sell = dict(zip(price_samples, java_out[0], strict=True))
    s_enh = dict(zip(enhance_samples, java_out[1], strict=True))
    s_dis = dict(zip(dis_samples, java_out[2], strict=True))
    return (lambda lv, g, c: s_sell[(lv, g, c)]), (lambda lv, e: s_enh[(lv, e)]), (lambda iid, lv, g: s_dis[(iid, lv, g)]), "java_runtime"


def run_release_gate(
    server_repo: Path, client_formula_dir: Path | None = None,
    shop_items: list[ShopItem] | None = None, use_external_runtimes: bool = True,
) -> dict[str, Any]:
    """执行完整 L197 经济公式发布门禁并返回结构化报告。"""
    min_dir = server_repo / "resource-minimal" / "Common" / "Script" / "Formula"
    price_table = load_price_table(min_dir)
    resolved_client = _resolve_client_formula_dir(server_repo, client_formula_dir)
    price_samples, enhance_samples = build_price_samples(), build_enhance_samples()
    has_client_dis = bool(resolved_client and (resolved_client / "GetDisassembleFee.lua").is_file())
    dis_samples = build_disassemble_samples(include_oob_levels=has_client_dis)
    liblua = detect_liblua54() if (use_external_runtimes and resolved_client) else None
    lua_eval = Lua54FormulaEvaluator(liblua, min_dir / "PriceTable.lua", resolved_client) if (liblua and resolved_client) else None
    client_backend = "liblua5.4" if lua_eval is not None else "python_mirror"
    try:
        java_out = run_java_economy_probe(server_repo, resolved_client, price_samples, enhance_samples, dis_samples) if use_external_runtimes else None
        s_price, s_enh, s_dis, server_backend = _build_server_evaluators(price_table, java_out, price_samples, enhance_samples, dis_samples)
        c_price = lua_eval.sell_price if lua_eval else mirror_solo_sell_price
        c_enh = lua_eval.enhance_fee if lua_eval else mirror_enhance_fee
        c_dis = lua_eval.disassemble_fee if lua_eval else (lambda iid, lv, g: mirror_disassemble_fee(iid, lv, g, price_table))
        catalog = shop_items if shop_items is not None else default_shop_catalog()
        violations = validate_price_parity(price_samples, c_price, s_price)
        violations.extend(validate_enhance_parity(enhance_samples, c_enh, s_enh))
        violations.extend(validate_shop_arbitrage(catalog, c_price))
        dis_violations, dis_stats = validate_disassemble_parity_and_monotonicity(dis_samples, NON_INTEGER_BOUNDARY_LEVELS, c_dis, s_dis)
        violations.extend(dis_violations)
    finally:
        if lua_eval is not None:
            lua_eval.close()
    return {
        "gate": "l197_formula_parity_gate", "passed": len(violations) == 0,
        "violation_count": len(violations), "client_backend": client_backend, "server_backend": server_backend,
        "metrics": {"price_samples": len(price_samples), "enhance_samples": len(enhance_samples), "shop_items_checked": len(catalog), **dis_stats},
        "violations": [v.to_dict() for v in violations],
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server-repo", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--client-formula-dir", type=Path, default=None)
    parser.add_argument("--output", type=Path, default=None)
    parser.add_argument("--mirror-only", action="store_true")
    args = parser.parse_args(argv)
    report = run_release_gate(
        server_repo=args.server_repo.resolve(),
        client_formula_dir=args.client_formula_dir.resolve() if args.client_formula_dir else None,
        use_external_runtimes=not args.mirror_only,
    )
    rendered = json.dumps(report, indent=2, ensure_ascii=False)
    if args.output:
        args.output.write_text(rendered + "\n", encoding="utf-8")
    print(rendered)
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
