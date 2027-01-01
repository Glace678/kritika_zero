# 【模块职责】提供破韧伤害公式、韧性破防/免疫窗口状态机与 P6 技能标签只读加载器。
# 【上游入口与下游输出】由 l115_simulator 与测试调用；对照 ToughnessDamageFormula、ToughnessEngine 与 P6SkillTags。
# 【线程模型与不变量】ToughnessState 单实例单调推进时间；拒绝非有限值；破韧与免疫窗口严格按毫秒推进。
# 【安全修改指南】调整韧性系数或窗口逻辑后须运行 test_l115_class_dps_matrix.py 验证破韧回归。

"""Read-only Python port of ToughnessDamageFormula, ToughnessEngine, and P6SkillTags."""

from __future__ import annotations

import math
from pathlib import Path
from typing import Dict, Mapping, Optional

from l115_formulas import BalanceProfile, FeedbackTuning, PHASE4_PROFILE, require_finite


def toughness_type_factor(tuning: FeedbackTuning, hit_type: str) -> float:
    if hit_type == "CRASH":
        return tuning.crash
    if hit_type == "GRAB":
        return tuning.grab
    if hit_type == "EX":
        return tuning.ex
    return 1.0


def toughness_native_loss(
    values: Mapping[str, float],
    skill_rate: float,
    element: str,
    physical: str,
    hit_type: str,
) -> float:
    """Exact port of ToughnessDamageFormula.nativeLoss."""
    require_finite(skill_rate, "skill_rate")
    amount = skill_rate * 100.0
    for token in (element or "").strip().split():
        if token and token.upper() != "NONE":
            amount *= float(values.get(f"TG_ElementalDmgRate_{token.upper()}", 1.0))
    for token in (physical or "").strip().split():
        if token and token.upper() != "NONE":
            amount *= float(values.get(f"TG_PhysicalDmgRate_{token.upper()}", 1.0))
    if not math.isfinite(amount) or amount <= 0.0:
        return 0.0
    armor = float(values.get("TG_SetArmor", 0.0))
    if armor > 0.0:
        amount = max(0.1, amount - armor)
    ignored = float(values.get("TG_SetIgnoreLessDmg", 0.0))
    if ignored > 0.0 and amount <= ignored:
        amount = 0.0
    cap = float(values.get("TG_SetMaxDmg", 0.0))
    if cap > 0.0:
        amount = min(amount, cap)
    if hit_type == "CRASH":
        amount *= float(values.get("TG_SuperArmorCrashRate", 1.0))
    return amount


class ToughnessState:
    """Monotonic single-target port of ToughnessEngine state transitions."""

    def __init__(
        self,
        max_gauge: float,
        native_gauge: bool = False,
        profile: BalanceProfile = PHASE4_PROFILE,
        values: Optional[Mapping[str, float]] = None,
    ) -> None:
        if not math.isfinite(max_gauge) or max_gauge <= 0.0:
            raise ValueError("max_gauge must be finite and positive")
        self.maximum = max_gauge
        self.current = max_gauge
        self.native_gauge = native_gauge
        self.profile = profile
        self.values = dict(values or {})
        self.reset_ms = int(self.values.get("TG_Off_ResetTime", profile.feedback.reset_ms / 1000.0) * 1000)
        self.immunity_ms = int(
            self.values.get("TG_UnhitableTime", profile.feedback.immunity_ms / 1000.0) * 1000
        )
        self.broken = False
        self.break_until_ms = 0
        self.has_immune = False
        self.immune_until_ms = 0
        self.total_depleted = 0.0
        self.break_count = 0

    def advance(self, now_ms: int) -> None:
        if self.broken and now_ms >= self.break_until_ms:
            self.current = self.maximum
            self.broken = False
            self.immune_until_ms = self.break_until_ms + self.immunity_ms
            self.has_immune = self.immunity_ms > 0
            self.break_until_ms = 0
        if self.has_immune and now_ms >= self.immune_until_ms:
            self.has_immune = False

    def damage_multiplier(self, now_ms: int) -> float:
        self.advance(now_ms)
        return self.profile.toughness_vulnerable_multiplier if self.broken else 1.0

    def apply_hit(
        self,
        now_ms: int,
        skill_rate: float,
        applied_damage: float,
        hit_type: str,
        element: str = "",
        physical: str = "",
    ) -> float:
        self.advance(now_ms)
        if self.broken or (self.has_immune and now_ms < self.immune_until_ms):
            return 0.0
        if not math.isfinite(skill_rate) or not math.isfinite(applied_damage):
            return 0.0
        if skill_rate <= 0.0 or applied_damage <= 0.0:
            return 0.0
        if self.native_gauge:
            loss = toughness_native_loss(self.values, skill_rate, element, physical, hit_type)
        else:
            loss = applied_damage * toughness_type_factor(self.profile.feedback, hit_type)
        if not math.isfinite(loss) or loss <= 0.0:
            return 0.0
        before = self.current
        self.current = max(0.0, self.current - loss)
        depleted = before - self.current
        self.total_depleted += depleted
        if self.current == 0.0:
            self.broken = True
            self.break_until_ms = now_ms + self.reset_ms
            self.break_count += 1
        return depleted


def load_p6_skill_tags(repo_root: Optional[Path]) -> Dict[str, str]:
    """Read-only loader matching P6SkillTags.java."""
    if repo_root is None:
        return {}
    tsv = repo_root / "server-source" / "src" / "main" / "resources" / "p6-verified-skill-tags.tsv"
    if not tsv.is_file():
        return {}
    tags: Dict[str, str] = {}
    for line in tsv.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        parts = stripped.split("\t")
        if len(parts) == 2 and parts[1] in ("EX", "GRAB", "CRASH"):
            tags[parts[0]] = parts[1]
    return tags
