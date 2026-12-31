/* 【模块职责】面向 StageSettlementSync 与 StageClearRewards 提供只读通关权威评级仲裁与线协议兼容映射。
 * 【上游入口与下游输出】读取 L023AuthoritativeStyleTracker 巅峰华丽度与 RunMetrics 快照；输出不可变权威评级裁决。
 * 【线程模型与不变量】按 (characterId, runId) 幂等冻结裁决，拒绝客户端自报评分，城镇或空 runId 保守兜底为 D。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 L023StyleDirectorLifecycleTest；SSS 线协议仍映射为 SS 保兼容。
 */

package org.jfzr.expansion.l023;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.jfzr.balance.RunMetrics;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.RunKey;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker.StyleSnapshot;
import org.jfzr.feature.zenith.StyleDirectorEngine;
import org.jfzr.feature.zenith.StyleDirectorEngine.StyleRank;
import org.jfzr.session.Session;

public final class L023StyleSettlementBridge {
  public static final double NO_HIT_STYLE_BONUS = 15.0;
  public static final double COMBO_STYLE_BONUS_PER_HIT = 0.5;
  public static final double MAX_COMBO_STYLE_BONUS = 10.0;
  public static final double DEATH_STYLE_PENALTY = 15.0;
  private static final int MAX_FROZEN_VERDICTS = 4096;

  private static final L023StyleSettlementBridge SHARED =
      new L023StyleSettlementBridge(L023AuthoritativeStyleTracker.shared());

  public record SettlementVerdict(
      boolean validRun,
      boolean duplicateSettlement,
      StyleRank authoritativeRank,
      String economyTier,
      String wireGrade,
      double peakStyleScore,
      StyleRank peakStyleRank,
      double arbitratedStyleScore,
      int peakCombo,
      boolean noHitBonusApplied,
      long finalScore,
      long kills,
      long hitsTaken,
      long deaths) {
    public static SettlementVerdict fallback() {
      return new SettlementVerdict(
          false,
          false,
          StyleRank.D,
          StyleRank.D.name(),
          StyleRank.D.name(),
          0.0,
          StyleRank.D,
          0.0,
          0,
          false,
          0L,
          0L,
          0L,
          0L);
    }

    SettlementVerdict asDuplicate() {
      return new SettlementVerdict(
          validRun,
          true,
          authoritativeRank,
          economyTier,
          wireGrade,
          peakStyleScore,
          peakStyleRank,
          arbitratedStyleScore,
          peakCombo,
          noHitBonusApplied,
          finalScore,
          kills,
          hitsTaken,
          deaths);
    }
  }

  private final L023AuthoritativeStyleTracker tracker;
  private final Map<RunKey, SettlementVerdict> frozenVerdicts = new LinkedHashMap<>(64, 0.75f, true);

  public L023StyleSettlementBridge(L023AuthoritativeStyleTracker tracker) {
    this.tracker = Objects.requireNonNull(tracker, "tracker");
  }

  public static L023StyleSettlementBridge shared() {
    return SHARED;
  }

  public SettlementVerdict arbitrate(
      Session session, RunMetrics.Snapshot metrics, long nowNanos) {
    if (session == null) {
      return SettlementVerdict.fallback();
    }
    return arbitrate(
        session.characterId(), session.dungeonRunId(), session.villageEntry(), metrics, nowNanos);
  }

  public SettlementVerdict arbitrate(
      long characterId,
      String runId,
      boolean villageEntry,
      RunMetrics.Snapshot metrics,
      long nowNanos) {
    if (!L023AuthoritativeStyleTracker.isEnabled()) {
      return fallbackFromMetrics(metrics);
    }
    if (characterId <= 0L || villageEntry || runId == null || runId.isBlank()) {
      return SettlementVerdict.fallback();
    }
    RunKey key = new RunKey(characterId, runId.trim());
    synchronized (frozenVerdicts) {
      SettlementVerdict existing = frozenVerdicts.get(key);
      if (existing != null) {
        return existing.asDuplicate();
      }
      StyleSnapshot style = tracker.snapshot(characterId, key.runId(), false, nowNanos);
      SettlementVerdict verdict = computeVerdict(style, metrics);
      if (verdict.validRun()) {
        evictOldestIfNeeded();
        frozenVerdicts.put(key, verdict);
      }
      return verdict;
    }
  }

  public SettlementVerdict peek(
      long characterId,
      String runId,
      boolean villageEntry,
      RunMetrics.Snapshot metrics,
      long nowNanos) {
    if (!L023AuthoritativeStyleTracker.isEnabled()) {
      return fallbackFromMetrics(metrics);
    }
    if (characterId <= 0L || villageEntry || runId == null || runId.isBlank()) {
      return SettlementVerdict.fallback();
    }
    RunKey key = new RunKey(characterId, runId.trim());
    synchronized (frozenVerdicts) {
      SettlementVerdict existing = frozenVerdicts.get(key);
      if (existing != null) {
        return existing;
      }
    }
    StyleSnapshot style = tracker.snapshot(characterId, key.runId(), false, nowNanos);
    return computeVerdict(style, metrics);
  }

  public void clearVerdict(long characterId, String runId) {
    if (characterId <= 0L || runId == null || runId.isBlank()) {
      return;
    }
    synchronized (frozenVerdicts) {
      frozenVerdicts.remove(new RunKey(characterId, runId.trim()));
    }
  }

  public void clearCharacterVerdicts(long characterId) {
    if (characterId <= 0L) {
      return;
    }
    synchronized (frozenVerdicts) {
      frozenVerdicts.keySet().removeIf(k -> k.characterId() == characterId);
    }
  }

  public static String toWireGrade(StyleRank rank) {
    if (rank == null) {
      return StyleRank.D.name();
    }
    if (rank == StyleRank.SSS) {
      return StyleRank.SS.name();
    }
    return rank.name();
  }

  private static SettlementVerdict computeVerdict(
      StyleSnapshot style, RunMetrics.Snapshot metrics) {
    long kills = metrics == null ? 0L : Math.max(0L, metrics.kills());
    long hitsTaken = metrics == null ? 0L : Math.max(0L, metrics.hitsTaken());
    long deaths = metrics == null ? 0L : Math.max(0L, metrics.deaths());
    long baseScore = metrics == null ? 0L : Math.max(0L, metrics.score());

    boolean hasActivity = style.validRun() && style.validHits() > 0;
    if (!hasActivity && kills <= 0L) {
      return SettlementVerdict.fallback();
    }

    boolean noHitBonusApplied =
        style.validRun()
            && style.validHits() > 0
            && style.noHitIntact()
            && hitsTaken == 0L
            && deaths == 0L;
    double comboBonus =
        Math.min(MAX_COMBO_STYLE_BONUS, style.peakCombo() * COMBO_STYLE_BONUS_PER_HIT);
    double noHitBonus = noHitBonusApplied ? NO_HIT_STYLE_BONUS : 0.0;
    double deathPenalty = Math.min(60.0, deaths * DEATH_STYLE_PENALTY);

    double arbitratedStyleScore =
        Math.clamp(
            style.peakScore() + comboBonus + noHitBonus - deathPenalty,
            StyleDirectorEngine.MIN_SCORE,
            StyleDirectorEngine.MAX_SCORE);
    StyleRank styleDerivedRank = L023AuthoritativeStyleTracker.rankForScore(arbitratedStyleScore);
    StyleRank finalRank = resolveAuthoritativeRank(styleDerivedRank, metrics, hasActivity);
    long finalScore =
        saturatedAdd(baseScore, Math.round(arbitratedStyleScore) + (noHitBonusApplied ? 25L : 0L));

    return new SettlementVerdict(
        true,
        false,
        finalRank,
        finalRank.name(),
        toWireGrade(finalRank),
        style.peakScore(),
        style.peakRank(),
        arbitratedStyleScore,
        style.peakCombo(),
        noHitBonusApplied,
        finalScore,
        kills,
        hitsTaken,
        deaths);
  }

  private static StyleRank resolveAuthoritativeRank(
      StyleRank styleDerivedRank, RunMetrics.Snapshot metrics, boolean hasStyleActivity) {
    if (hasStyleActivity) {
      return styleDerivedRank;
    }
    return parseMetricsRank(metrics == null ? null : metrics.tier());
  }

  private static SettlementVerdict fallbackFromMetrics(RunMetrics.Snapshot metrics) {
    if (metrics == null) {
      return SettlementVerdict.fallback();
    }
    StyleRank rank = parseMetricsRank(metrics.tier());
    boolean noHit = metrics.kills() > 0L && metrics.hitsTaken() == 0L && metrics.deaths() == 0L;
    return new SettlementVerdict(
        true,
        false,
        rank,
        rank.name(),
        toWireGrade(rank),
        0.0,
        StyleRank.D,
        0.0,
        0,
        noHit,
        Math.max(0L, metrics.score()),
        Math.max(0L, metrics.kills()),
        Math.max(0L, metrics.hitsTaken()),
        Math.max(0L, metrics.deaths()));
  }

  private static StyleRank parseMetricsRank(String tier) {
    if (tier == null || tier.isBlank()) {
      return StyleRank.D;
    }
    return switch (tier.trim().toUpperCase()) {
      case "SSS" -> StyleRank.SSS;
      case "SS" -> StyleRank.SS;
      case "S" -> StyleRank.S;
      case "A" -> StyleRank.A;
      case "B" -> StyleRank.B;
      case "C" -> StyleRank.C;
      default -> StyleRank.D;
    };
  }

  private static long saturatedAdd(long left, long right) {
    if (right > 0L && left > Long.MAX_VALUE - right) {
      return Long.MAX_VALUE;
    }
    return Math.max(0L, left + right);
  }

  private void evictOldestIfNeeded() {
    while (frozenVerdicts.size() >= MAX_FROZEN_VERDICTS) {
      RunKey oldest = frozenVerdicts.keySet().iterator().next();
      frozenVerdicts.remove(oldest);
    }
  }
}
