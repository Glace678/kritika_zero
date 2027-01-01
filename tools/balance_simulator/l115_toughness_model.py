# 【模块职责】精确复刻服务端破霸体公式、普攻/技能去重验证器与破韧-恢复-免疫状态机。
# 【上游入口与下游输出】供 l115_toughness_boundary_check 调用，提供扣韧计算、快照与周期统计。
# 【线程模型与不变量】无全局可变状态，所有时间差运算严格采用 Java 64 位有符号环绕语义。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改公式或状态机后运行 pytest tools/balance_simulator/test_l115_toughness_boundary_check.py。

from __future__ import annotations

from collections import OrderedDict
from dataclasses import dataclass, field
from enum import Enum
import math
from typing import Any, Mapping, Sequence

INT64_MASK = (1 << 64) - 1
INT64_SIGN = 1 << 63
INT64_MAX = INT64_SIGN - 1
INT64_MIN = -INT64_SIGN
BASIC_MIN_INTERVAL_NANOS = 100_000_000
RETENTION_NANOS = 8_000_000_000
VALIDATOR_LIMIT = 8192
MAX_TG_DURATION_SEC = 120.0


def to_i64(value: int) -> int:
    """将任意整数截断为 Java 64 位有符号长整型。"""
    masked = value & INT64_MASK
    return masked - (1 << 64) if masked >= INT64_SIGN else masked


def i64_add(left: int, right: int) -> int:
    return to_i64(left + right)


def i64_sub(left: int, right: int) -> int:
    return to_i64(left - right)


class HitType(str, Enum):
    BASIC = "BASIC"
    SKILL = "SKILL"
    CRASH = "CRASH"
    GRAB = "GRAB"
    EX = "EX"


@dataclass(frozen=True)
class FeedbackTuning:
    enabled: bool = True
    reset_ms: int = 1500
    immunity_ms: int = 1000
    publish_ms: int = 50
    crash: float = 2.0
    grab: float = 1.4
    ex: float = 2.5


@dataclass(frozen=True)
class ToughnessPolicy:
    enabled: bool = True
    vulnerable_multiplier: float = 1.15
    normal_hp_share: float = 0.45
    named_hp_share: float = 0.30
    boss_hp_share: float = 0.20
    fallback_break_nanos: int = 1_500_000_000
    immunity_nanos: int = 1_000_000_000
    feedback: FeedbackTuning = field(default_factory=FeedbackTuning)


@dataclass(frozen=True)
class ToughnessHit:
    cast_id: int
    segment: int
    skill_rate: float
    applied_damage: float
    element: str = ""
    physical: str = ""
    hit_type: HitType = HitType.BASIC
    server_back_attack: bool = False
    issued_as_basic: bool = False


@dataclass(frozen=True)
class ToughnessSnapshot:
    serial: int
    maximum: float
    current: float
    armored: bool
    broken: bool
    break_until_nanos: int
    immune_until_nanos: int
    damage_multiplier: float
    native_gauge: bool


@dataclass
class _TargetState:
    serial: int
    maximum: float
    current: float
    native_gauge: bool
    values: dict[str, str]
    reset_nanos: int
    immunity_nanos: int
    broken: bool = False
    has_immune_until: bool = False
    break_until: int = 0
    immune_until: int = 0


def parse_catalog_number(values: Mapping[str, str], key: str, fallback: float) -> float:
    """精确复刻 ToughnessCatalog.number(values, key, fallback)。"""
    raw = values.get(key)
    if raw is None or not raw.strip():
        return fallback
    val = float(raw)
    if not math.isfinite(val):
        raise ValueError(f"Non-finite NPC value {key}: {raw}")
    return val


def type_factor(feedback: FeedbackTuning, hit_type: HitType) -> float:
    """精确复刻 ToughnessDamageFormula.typeFactor。"""
    if hit_type == HitType.CRASH:
        return feedback.crash
    if hit_type == HitType.GRAB:
        return feedback.grab
    if hit_type == HitType.EX:
        return feedback.ex
    return 1.0


def attribute_rate(values: Mapping[str, str], prefix: str, names: str | None) -> float:
    """精确复刻 ToughnessDamageFormula.attributeRate。"""
    if names is None or not names.strip():
        return 1.0
    rate = 1.0
    for token in names.strip().split():
        upper = token.upper()
        if upper == "NONE":
            continue
        rate *= parse_catalog_number(values, prefix + upper, 1.0)
    return rate


def native_loss(values: Mapping[str, str], hit: ToughnessHit) -> float:
    """精确复刻 ToughnessDamageFormula.nativeLoss 的完整运算顺序。"""
    amount = hit.skill_rate * 100.0
    amount *= attribute_rate(values, "TG_ElementalDmgRate_", hit.element)
    amount *= attribute_rate(values, "TG_PhysicalDmgRate_", hit.physical)
    if not math.isfinite(amount) or amount <= 0.0:
        return 0.0
    armor = parse_catalog_number(values, "TG_SetArmor", 0.0)
    if armor > 0.0:
        amount = max(0.1, amount - armor)
    ignored = parse_catalog_number(values, "TG_SetIgnoreLessDmg", 0.0)
    if ignored > 0.0 and amount <= ignored:
        amount = 0.0
    cap = parse_catalog_number(values, "TG_SetMaxDmg", 0.0)
    if cap > 0.0:
        amount = min(amount, cap)
    if hit.hit_type == HitType.CRASH:
        amount *= parse_catalog_number(values, "TG_SuperArmorCrashRate", 1.0)
    return amount


def fallback_loss(feedback: FeedbackTuning, hit: ToughnessHit) -> float:
    """精确复刻 ToughnessEngine 非原生韧性条的回退扣韧公式。"""
    return hit.applied_damage * type_factor(feedback, hit.hit_type)


class HitFeedbackValidatorModel:
    """精确复刻 HitFeedbackValidator 的普攻 100ms 去重窗与技能段去重。"""

    def __init__(self) -> None:
        self._seen: OrderedDict[tuple[int, int, int, bool], int] = OrderedDict()
        self._last_basic: OrderedDict[int, int] = OrderedDict()
        self._retired = [0, 0]

    def reset(self) -> None:
        self._seen.clear()
        self._last_basic.clear()
        self._retired = [0, 0]

    def claim_basic(
        self, target: int, now: int, window_nanos: int = BASIC_MIN_INTERVAL_NANOS
    ) -> bool:
        if target <= 0 or window_nanos <= 0:
            return False
        now_i64 = to_i64(now)
        last = self._last_basic.get(target)
        if last is not None and i64_sub(now_i64, last) < window_nanos:
            return False
        self._evict_basic(now_i64, window_nanos)
        if len(self._last_basic) >= VALIDATOR_LIMIT and target not in self._last_basic:
            oldest_key, oldest_ts = next(iter(self._last_basic.items()))
            if i64_sub(now_i64, oldest_ts) < window_nanos:
                return False
            del self._last_basic[oldest_key]
        self._last_basic.pop(target, None)
        self._last_basic[target] = now_i64
        return True

    def _evict_basic(self, now_i64: int, window_nanos: int) -> None:
        retention = max(RETENTION_NANOS, window_nanos)
        while self._last_basic:
            oldest_key, oldest_ts = next(iter(self._last_basic.items()))
            if i64_sub(now_i64, oldest_ts) < retention:
                break
            del self._last_basic[oldest_key]

    def claim(
        self, cast_id: int, segment: int, target: int, now: int, basic: bool = False
    ) -> bool:
        stream = 1 if basic else 0
        if cast_id <= self._retired[stream] or segment < 0 or target <= 0:
            return False
        now_i64 = to_i64(now)
        self._evict_seen(now_i64)
        key = (cast_id, segment, target, basic)
        if cast_id <= self._retired[stream] or key in self._seen:
            return False
        if len(self._seen) >= VALIDATOR_LIMIT:
            oldest = next(iter(self._seen))
            if oldest[3] == basic and oldest[0] >= cast_id:
                return False
            self._retire(oldest)
            del self._seen[oldest]
        self._seen[key] = now_i64
        return True

    def _evict_seen(self, now_i64: int) -> None:
        while self._seen:
            oldest_key, oldest_ts = next(iter(self._seen.items()))
            if i64_sub(now_i64, oldest_ts) < RETENTION_NANOS:
                break
            self._retire(oldest_key)
            del self._seen[oldest_key]

    def _retire(self, key: tuple[int, int, int, bool]) -> None:
        stream = 1 if key[3] else 0
        self._retired[stream] = max(self._retired[stream], key[0])


class ToughnessEngineModel:
    """精确复刻 ToughnessEngine 破韧-恢复-免疫状态机，支持可选延迟占位对照模式。"""

    def __init__(
        self, policy: ToughnessPolicy | None = None, *, defer_claim_until_valid: bool = False
    ) -> None:
        self.policy = policy or ToughnessPolicy()
        self.defer_claim_until_valid = defer_claim_until_valid
        self._targets: dict[int, _TargetState] = {}
        self._validator = HitFeedbackValidatorModel()

    def add(
        self,
        serial: int,
        maximum: float,
        native_gauge: bool,
        values: Mapping[str, str],
        now: int = 0,
    ) -> None:
        if serial <= 0 or not math.isfinite(maximum) or maximum <= 0.0:
            raise ValueError("Invalid target gauge")
        seconds = parse_catalog_number(
            values, "TG_Off_ResetTime", self.policy.fallback_break_nanos / 1e9
        )
        immunity = parse_catalog_number(
            values, "TG_UnhitableTime", self.policy.immunity_nanos / 1e9
        )
        if seconds <= 0.0 or seconds > MAX_TG_DURATION_SEC:
            raise ValueError(f"Invalid native TG reset duration: {seconds}")
        if immunity < 0.0 or immunity > MAX_TG_DURATION_SEC:
            raise ValueError(f"Invalid native TG immunity duration: {immunity}")
        self._targets[serial] = _TargetState(
            serial=serial,
            maximum=maximum,
            current=maximum,
            native_gauge=native_gauge,
            values=dict(values),
            reset_nanos=int(seconds * 1e9),
            immunity_nanos=int(immunity * 1e9),
        )

    def register(
        self,
        serial: int,
        max_hp: float,
        rank: str,
        values: Mapping[str, str],
        difficulty: str = "NORMAL",
        now: int = 0,
    ) -> bool:
        """复刻 ToughnessEngine.register：按难度缩放最大韧性与重置时长后调用 add。"""
        if serial <= 0 or serial in self._targets:
            return False
        use_tg = values.get("UseThoughnessGauge", "")
        if use_tg.lower() == "false":
            return False
        native_gauge = use_tg.lower() == "true"
        maximum = parse_catalog_number(values, "MaxToughnessGauge", 0.0)
        if not native_gauge or maximum <= 0.0:
            maximum = max_hp * self._rank_share(rank)
            native_gauge = False
        factor = parse_catalog_number(values, f"Difficult_{difficulty}_Tg_MaxGaugeRate", 1.0)
        if not math.isfinite(maximum) or maximum <= 0.0 or factor <= 0.0:
            return False
        adjusted = dict(values)
        reset_sec = parse_catalog_number(
            values, "TG_Off_ResetTime", self.policy.fallback_break_nanos / 1e9
        )
        reset_sec *= parse_catalog_number(
            values, f"Difficult_{difficulty}_TgOff_ResetTimeRate", 1.0
        )
        adjusted["TG_Off_ResetTime"] = str(reset_sec)
        self.add(serial, maximum * factor, native_gauge, adjusted, now)
        return True

    def _rank_share(self, rank: str) -> float:
        if rank == "BOSS":
            return self.policy.boss_hp_share
        if rank == "NORMAL":
            return self.policy.normal_hp_share
        return self.policy.named_hp_share

    def advance(self, now: int) -> None:
        now_i64 = to_i64(now)
        for target in self._targets.values():
            if target.broken and i64_sub(now_i64, target.break_until) >= 0:
                self._restore(target, target.break_until)
            if target.has_immune_until and i64_sub(now_i64, target.immune_until) >= 0:
                target.has_immune_until = False

    def phase(self, serial: int, now: int) -> None:
        target = self._targets.get(serial)
        if target is not None:
            self._restore(target, to_i64(now))

    def snapshot(self, serial: int, now: int) -> ToughnessSnapshot | None:
        self.advance(now)
        target = self._targets.get(serial)
        if target is None:
            return None
        return ToughnessSnapshot(
            serial=target.serial,
            maximum=target.maximum,
            current=target.current,
            armored=not target.broken,
            broken=target.broken,
            break_until_nanos=target.break_until,
            immune_until_nanos=target.immune_until,
            damage_multiplier=self.policy.vulnerable_multiplier if target.broken else 1.0,
            native_gauge=target.native_gauge,
        )

    def hit(self, serial: int, hit: ToughnessHit, now: int) -> bool:
        now_i64 = to_i64(now)
        self.advance(now_i64)
        target = self._targets.get(serial)
        if not self._can_accept_hit(target, hit, now_i64):
            return False
        if not self.defer_claim_until_valid and not self._claim_hit(serial, hit, now_i64):
            return False
        if self._is_ignored_back_attack(target, hit):
            return False
        amount = self._compute_loss(target, hit)
        if not math.isfinite(amount) or amount <= 0.0:
            return False
        if self.defer_claim_until_valid and not self._claim_hit(serial, hit, now_i64):
            return False
        target.current = max(0.0, target.current - amount)
        if target.current == 0.0:
            target.broken = True
            target.break_until = i64_add(now_i64, target.reset_nanos)
        return True

    def _can_accept_hit(
        self, target: _TargetState | None, hit: ToughnessHit, now_i64: int
    ) -> bool:
        if target is None or target.broken:
            return False
        if target.has_immune_until and i64_sub(now_i64, target.immune_until) < 0:
            return False
        if not math.isfinite(hit.applied_damage + hit.skill_rate):
            return False
        return hit.applied_damage > 0.0 and hit.skill_rate > 0.0

    def _claim_hit(self, serial: int, hit: ToughnessHit, now_i64: int) -> bool:
        if hit.issued_as_basic:
            return self._validator.claim_basic(serial, now_i64)
        return self._validator.claim(hit.cast_id, hit.segment, serial, now_i64, False)

    @staticmethod
    def _is_ignored_back_attack(target: _TargetState, hit: ToughnessHit) -> bool:
        return (
            hit.server_back_attack
            and target.values.get("TG_IgnoreBackAtkDmg", "").lower() == "true"
        )

    def _compute_loss(self, target: _TargetState, hit: ToughnessHit) -> float:
        if target.native_gauge:
            return native_loss(target.values, hit)
        return fallback_loss(self.policy.feedback, hit)

    @staticmethod
    def _restore(target: _TargetState, immunity_base: int) -> None:
        target.current = target.maximum
        target.broken = False
        target.break_until = 0
        target.immune_until = i64_add(immunity_base, target.immunity_nanos)
        target.has_immune_until = target.immunity_nanos > 0

    def simulate_cycle(
        self,
        serial: int,
        start_nanos: int,
        duration_nanos: int,
        hit_events: Sequence[tuple[int, ToughnessHit]],
        phase_events: Sequence[int] = (),
    ) -> dict[str, Any]:
        """在指定周期（如 60 秒）内统计破韧次数、破防时长、免疫时长与霸体时长。"""
        timeline = _build_cycle_timeline(start_nanos, duration_nanos, hit_events, phase_events)
        cursor = to_i64(start_nanos)
        end_ts = i64_add(cursor, duration_nanos)
        broken_ns = 0
        immune_ns = 0
        breaks = 0
        accepted_hits = 0
        for ev_ts, kind, payload in timeline:
            b_add, i_add = self._accumulate_interval(serial, cursor, ev_ts)
            broken_ns += b_add
            immune_ns += i_add
            cursor = ev_ts
            hit_inc, break_inc = self._apply_cycle_event(serial, ev_ts, kind, payload)
            accepted_hits += hit_inc
            breaks += break_inc
        b_tail, i_tail = self._accumulate_interval(serial, cursor, end_ts)
        broken_ns += b_tail
        immune_ns += i_tail
        armored_ns = max(0, duration_nanos - broken_ns)
        return {
            "duration_nanos": duration_nanos,
            "breaks": breaks,
            "accepted_hits": accepted_hits,
            "broken_nanos": broken_ns,
            "immune_nanos": immune_ns,
            "armored_nanos": armored_ns,
            "broken_ratio": broken_ns / duration_nanos if duration_nanos > 0 else 0.0,
            "immune_ratio": immune_ns / duration_nanos if duration_nanos > 0 else 0.0,
        }

    def _apply_cycle_event(
        self, serial: int, ev_ts: int, kind: str, payload: ToughnessHit | None
    ) -> tuple[int, int]:
        if kind == "phase":
            self.phase(serial, ev_ts)
            return 0, 0
        if kind != "hit" or payload is None:
            return 0, 0
        before = self.snapshot(serial, ev_ts)
        if not self.hit(serial, payload, ev_ts):
            return 0, 0
        after = self.snapshot(serial, ev_ts)
        broke = before is not None and not before.broken and after is not None and after.broken
        return 1, (1 if broke else 0)

    def _accumulate_interval(self, serial: int, t0: int, t1: int) -> tuple[int, int]:
        target = self._targets.get(serial)
        if target is None or i64_sub(t1, t0) <= 0:
            return 0, 0
        broken_ns = 0
        immune_ns = 0
        cursor = t0
        for _ in range(3):
            if i64_sub(t1, cursor) <= 0:
                break
            self.advance(cursor)
            if target.broken:
                step_end = t1 if i64_sub(target.break_until, t1) > 0 else target.break_until
                broken_ns += i64_sub(step_end, cursor)
                cursor = step_end
            elif target.has_immune_until:
                step_end = t1 if i64_sub(target.immune_until, t1) > 0 else target.immune_until
                immune_ns += i64_sub(step_end, cursor)
                cursor = step_end
            else:
                break
        self.advance(t1)
        return broken_ns, immune_ns


def _build_cycle_timeline(
    start_nanos: int,
    duration_nanos: int,
    hit_events: Sequence[tuple[int, ToughnessHit]],
    phase_events: Sequence[int],
) -> list[tuple[int, str, ToughnessHit | None]]:
    start_i64 = to_i64(start_nanos)
    items: list[tuple[int, int, int, str, ToughnessHit | None]] = []
    for idx, ts in enumerate(phase_events):
        offset = i64_sub(to_i64(ts), start_i64)
        if 0 <= offset <= duration_nanos:
            items.append((offset, 0, idx, "phase", None))
    for idx, (ts, hit) in enumerate(hit_events):
        offset = i64_sub(to_i64(ts), start_i64)
        if 0 <= offset <= duration_nanos:
            items.append((offset, 1, idx, "hit", hit))
    items.sort(key=lambda row: (row[0], row[1], row[2]))
    return [(i64_add(start_i64, row[0]), row[3], row[4]) for row in items]
