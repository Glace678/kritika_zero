# 【模块职责】只读加载经济路线、基线基准与 PlayerStatus.lua 职业成长，构建强化链与疲劳日历基线。
# 【上游入口与下游输出】由 l112_career_sim 调用；向 l112_career_worker 提供不可变场景快照与基线参考值。
# 【线程模型与不变量】启动时单次只读解析仓库静态文件，不写任何存量数据；忠实保留 SoloEconomy 原版公式。
# 【安全修改指南】调整数据源字段或战力权重前须先核对 economy_benchmark.json 与 PlayerStatus.lua 原文。

from __future__ import annotations

from dataclasses import dataclass
import json
import math
from pathlib import Path
import re
import sys
from typing import Any

_SIM_DIR = Path(__file__).resolve().parent
if str(_SIM_DIR) not in sys.path:
    sys.path.insert(0, str(_SIM_DIR))

from l112_enhance_models import LegacyChainEnhanceModel, get_enhance_model  # noqa: E402

BASIS_POINTS = 10_000
UNFORCED_PITY = 11
TERMINAL_LEVEL = 70
MILESTONES = (15, 35, 55, TERMINAL_LEVEL)
ESSENTIAL_SHOP_SHARE = 0.15
ROUTE_HEADER = (
    "level\tachieved\tstage\tstageLevel\txp\tlow\thigh\tprobability"
    "\tdraws\tbonus\tstones\tseconds"
)
PLAYER_STAT_PATTERN = re.compile(
    r'PlayerStatus\["([^"]+)"\]\["([^"]+)"\]\.Basis\s*=\s*([0-9.\-]+);'
    r'\s*PlayerStatus\["\1"\]\["\2"\]\.Increment\s*=\s*([0-9.\-]+)'
)


@dataclass(frozen=True)
class ClearStep:
    start: int
    end: int
    stage: str
    stage_level: int
    xp: int
    low: int
    high: int
    probability: float
    draws: int
    bonus: int
    stones: int
    seconds: int
    band: int

    def expected_gold(self) -> float:
        low_gold = self.bonus + self.draws * self.probability * self.low
        high_gold = self.bonus + self.draws * self.probability * self.high
        return 0.5 * (low_gold + high_gold)


@dataclass(frozen=True)
class BandPolicy:
    band: int
    item_level: int
    target_enhance: int
    clears_count: int
    stones_in: int
    seconds: int
    baseline_gold: float
    optimized_inflow: float
    shop: float
    enhancement: float
    repair: float
    salvage_gold: float
    salvage_stones: int
    drop_chance: float
    loot_pity: int
    loot_cutoff: int
    inflow_multiplier: float
    enhance_fee_multiplier: float
    enhance_fees: tuple[int, ...]
    enhance_rates: tuple[tuple[int, ...], ...]


@dataclass(frozen=True)
class ClassProfile:
    name: str
    stats: dict[str, tuple[float, float]]

    def stat_at(self, stat_name: str, level: int) -> float:
        basis, inc = self.stats.get(stat_name, (0.0, 0.0))
        return basis + inc * max(0, level - 1)


@dataclass(frozen=True)
class BenchmarkReference:
    careers: int
    seed: int
    mean_inflow: float
    mean_sink: float
    net_share: float
    remaining_stones: float
    seconds: int
    band_actuals: tuple[dict[str, Any], ...]


@dataclass(frozen=True)
class SimulationScenario:
    config: dict[str, Any]
    bands: tuple[BandPolicy, ...]
    band_clears: tuple[tuple[ClearStep, ...], ...]
    xp_curve: dict[int, int]
    classes: dict[str, ClassProfile]
    class_order: tuple[str, ...]
    benchmark: BenchmarkReference
    enhance_model: str = "legacy_chain"
    route_path: Path | None = None


def band_of(level: int) -> int:
    for idx, milestone in enumerate(MILESTONES):
        if level <= milestone:
            return idx
    raise ValueError(f"Level outside modeled route: {level}")


def enhance_fee(item_level: int, enhance_level: int) -> int:
    """Faithful port of SoloEconomy.enhanceFee(level, enhance)."""
    clamped_level = min(150, max(1, item_level))
    clamped_enh = min(20, max(0, enhance_level))
    return 10 + 2 * clamped_level + 5 * clamped_enh * clamped_enh


def enhance_chance(enhance_level: int, misses: int) -> int:
    """Faithful port of SoloEconomy.enhanceChance(level, misses) in basis points."""
    clamped_level = min(20, max(0, enhance_level))
    clamped_misses = min(10, max(0, misses))
    raw = BASIS_POINTS - 420 * clamped_level + 1000 * clamped_misses
    return min(BASIS_POINTS, max(1800, raw))


def build_enhancement_tables(
    item_level: int,
    target: int,
    pity: int = UNFORCED_PITY,
    enhance_model: str = "legacy_chain",
) -> tuple[tuple[int, ...], tuple[tuple[int, ...], ...]]:
    """Build per-level fee and basis-point hazard tables via l112_enhance_models."""
    if enhance_model == "legacy_chain" and pity != UNFORCED_PITY:
        model = LegacyChainEnhanceModel(pity)
    else:
        model = get_enhance_model(enhance_model)
    fees: list[int] = []
    rates_by_level: list[tuple[int, ...]] = []
    for level in range(target):
        fees.append(enhance_fee(item_level, level))
        chances = model.level_chances(level)
        bp_rates = tuple(
            BASIS_POINTS if prob >= 1.0 else max(1, min(BASIS_POINTS, int(round(prob * BASIS_POINTS))))
            for prob in chances
        )
        rates_by_level.append(bp_rates)
    return tuple(fees), tuple(rates_by_level)


def load_route(route_path: Path) -> tuple[tuple[ClearStep, ...], ...]:
    lines = route_path.read_text(encoding="utf-8").splitlines()
    if not lines or lines[0] != ROUTE_HEADER:
        raise ValueError(f"Unrecognized route TSV header in {route_path}")
    by_band: list[list[ClearStep]] = [[], [], [], []]
    current_level = 1
    for raw in lines[1:]:
        if not raw.strip():
            continue
        cols = raw.split("\t")
        if len(cols) != 12:
            raise ValueError(f"Malformed route row: {raw}")
        start = int(cols[0])
        end = int(cols[1])
        if start != current_level or end < start or end > TERMINAL_LEVEL:
            raise ValueError(f"Broken progression route at stage {cols[2]}")
        step = ClearStep(
            start=start,
            end=end,
            stage=cols[2],
            stage_level=int(cols[3]),
            xp=int(cols[4]),
            low=int(cols[5]),
            high=int(cols[6]),
            probability=float(cols[7]),
            draws=int(cols[8]),
            bonus=int(cols[9]),
            stones=int(cols[10]),
            seconds=int(cols[11]),
            band=band_of(start),
        )
        by_band[step.band].append(step)
        current_level = end
    if current_level != TERMINAL_LEVEL:
        raise ValueError("Route does not reach terminal level 70")
    return tuple(tuple(group) for group in by_band)


def load_player_classes(
    lua_path: Path, expected_classes: list[str]
) -> dict[str, ClassProfile]:
    raw_text = lua_path.read_bytes().decode("utf-8-sig", errors="replace")
    parsed: dict[str, dict[str, tuple[float, float]]] = {}
    for cls_name, stat_name, basis_str, inc_str in PLAYER_STAT_PATTERN.findall(raw_text):
        parsed.setdefault(cls_name, {})[stat_name] = (float(basis_str), float(inc_str))
    profiles: dict[str, ClassProfile] = {}
    for cls_name in expected_classes:
        if cls_name not in parsed:
            raise ValueError(f"Missing class definition in PlayerStatus.lua: {cls_name}")
        profiles[cls_name] = ClassProfile(name=cls_name, stats=parsed[cls_name])
    return profiles


def _parse_band_policies(
    benchmark_data: dict[str, Any], enhance_model: str = "legacy_chain"
) -> tuple[BandPolicy, ...]:
    band_rows = benchmark_data["results"]["BAND"]
    item_entries = benchmark_data["inputs"]["itemEntries"]
    salvage_stones_list = [
        int(entry["guaranteedSoloStones"]) for entry in item_entries.values()
    ]
    policies: list[BandPolicy] = []
    for idx, row in enumerate(band_rows):
        item_level = int(row["level"])
        target = int(row["target"])
        fees, rates = build_enhancement_tables(
            item_level, target, UNFORCED_PITY, enhance_model=enhance_model
        )
        salvage_stones = salvage_stones_list[idx] if idx < len(salvage_stones_list) else 1
        drop_chance = float(row["dropChance"])
        policies.append(
            BandPolicy(
                band=int(row["band"]),
                item_level=item_level,
                target_enhance=target,
                clears_count=int(row["clears"]),
                stones_in=int(row["stonesIn"]),
                seconds=int(row["seconds"]),
                baseline_gold=float(row["baselineGold"]),
                optimized_inflow=float(row["optimizedInflow"]),
                shop=float(row["shop"]),
                enhancement=float(row["enhancement"]),
                repair=float(row["repair"]),
                salvage_gold=float(row["salvage"]),
                salvage_stones=salvage_stones,
                drop_chance=drop_chance,
                loot_pity=int(row["lootPity"]),
                loot_cutoff=int(math.ceil(BASIS_POINTS * drop_chance)),
                inflow_multiplier=float(row["inflowMultiplier"]),
                enhance_fee_multiplier=float(row["enhanceFeeMultiplier"]),
                enhance_fees=fees,
                enhance_rates=rates,
            )
        )
    return tuple(policies)


def load_scenario(
    repo_root: Path,
    config_path: Path | None = None,
    enhance_model: str = "legacy_chain",
) -> SimulationScenario:
    get_enhance_model(enhance_model)
    cfg_file = config_path or (Path(__file__).resolve().parent / "l112_career_config.json")
    config = json.loads(cfg_file.read_text(encoding="utf-8"))
    sources = config["sources"]
    route_path = repo_root / sources["routeTsv"]
    bench_path = repo_root / sources["benchmarkJson"]
    lua_path = repo_root / sources["playerStatusLua"]
    benchmark_data = json.loads(bench_path.read_text(encoding="utf-8"))
    summary = benchmark_data["results"]["SUMMARY"][0]
    reference = BenchmarkReference(
        careers=int(summary["careers"]),
        seed=int(summary["seed"]),
        mean_inflow=float(summary["meanInflow"]),
        mean_sink=float(summary["meanSink"]),
        net_share=float(summary["netShare"]),
        remaining_stones=float(summary["remainingStones"]),
        seconds=int(summary["seconds"]),
        band_actuals=tuple(benchmark_data["results"]["ACTUAL"]),
    )
    xp_curve = {int(k): int(v) for k, v in benchmark_data["inputs"]["xpCurve"].items()}
    class_list = list(config["classes"])
    return SimulationScenario(
        config=config,
        bands=_parse_band_policies(benchmark_data, enhance_model=enhance_model),
        band_clears=load_route(route_path),
        xp_curve=xp_curve,
        classes=load_player_classes(lua_path, class_list),
        class_order=tuple(class_list),
        benchmark=reference,
        enhance_model=enhance_model,
        route_path=route_path,
    )


def compute_class_combat_power(
    profile: ClassProfile, level: int, enhance_level: int, cp_config: dict[str, Any]
) -> float:
    """Compute class combat power from PlayerStatus.lua growth and current weapon tier."""
    atk = profile.stat_at("AttackPower", level)
    hp = profile.stat_at("MaxHp", level)
    mp = profile.stat_at("MaxMp", level)
    armor = profile.stat_at("Armor", level)
    hit = profile.stat_at("HitRating", level)
    evade = profile.stat_at("EvadeRating", level)
    max_ap = profile.stat_at("MaxAp", level)
    base_power = (
        atk * float(cp_config["attackPowerWeight"])
        + hp * float(cp_config["maxHpWeight"])
        + mp * float(cp_config["maxMpWeight"])
        + armor * float(cp_config["armorWeight"])
        + hit * float(cp_config["hitRatingWeight"])
        + evade * float(cp_config["evadeRatingWeight"])
        + max_ap * float(cp_config["maxApBonusScale"])
    )
    return base_power + enhance_level * float(cp_config["enhancePowerPerLevel"])


def compute_reference_cap_days(
    band_clears: tuple[tuple[ClearStep, ...], ...],
    base_max: int,
    vip_bonus: int,
    band_costs: list[int],
) -> int:
    """Deterministic business-day count to complete the Lv1->70 route under fatigue rules."""
    daily_cap = max(0, base_max) + max(0, vip_bonus)
    day = 1
    spent = 0
    for band_idx, clears in enumerate(band_clears):
        cost = band_costs[band_idx]
        if cost > daily_cap:
            return 0
        for _ in clears:
            if spent + cost > daily_cap:
                day += 1
                spent = 0
            spent += cost
    return day
