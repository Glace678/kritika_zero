// 【模块职责】统一防护跨模式结算隔离、权威清场扇区计数、最短通关时长门禁、拒榜短路及先翻牌账本保真。
// 【上游入口与下游输出】供 StageClearRewards 与 StageG12LifecycleBridge 接线调用；纯判定与只读账本查询，不修改协议或表结构。
// 【线程模型与不变量】所有配置集合不可变、方法无状态线程安全；独立模式与 <1000ms 通关永不落榜、不写分级进度、不推游标。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更白名单、时长下限或评分回退口径后运行 build.py 与 L061_G12BridgeIntegrityFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.balance.StageLedger;
import org.jfzr.combat.ChaosTower;
import org.jfzr.feature.StageGradedRewardStore;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.session.Session;

public final class L061_G12BridgeIntegrityGuard {
  public static final long MIN_VALID_CLEAR_TIME_MS = StageRankingStore.MIN_VALID_CLEAR_TIME_MS;
  public static final long MAX_VALID_CLEAR_TIME_MS = StageRankingStore.MAX_CLEAR_TIME_MS;
  public static final int MAX_CLEARED_SECTORS = StageRankingStore.MAX_CLEAR_SECTORS;
  public static final int MAX_SCORE_POINT = StageRankingStore.MAX_SCORE_POINT;

  public enum BridgeMode {
    INDEPENDENT_SETTLEMENT,
    ARENA_GRADED,
    MONSTER_WAVE,
    STANDARD
  }

  public record AuthorityDecision(boolean allowed, String reason, long clearTimeMs) {
    public static AuthorityDecision allow(long clearTimeMs) {
      return new AuthorityDecision(true, "OK", clearTimeMs);
    }

    public static AuthorityDecision deny(String reason, long clearTimeMs) {
      return new AuthorityDecision(false, reason, clearTimeMs);
    }
  }

  public record ScoringBaseline(long exp, long gold, String source) {}

  public record BridgePlan(
      boolean accepted, BridgeMode mode, int clearedSectors, long clearTimeMs,
      ScoringBaseline scoring, int scorePoint, long dps, boolean allowGradedWrite,
      boolean allowCursorAdvance, boolean allowArenaClearCount, String reason) {}

  public record PostRankDecision(
      boolean allowGradedWrite, boolean allowCursorAdvance,
      boolean allowArenaClearCount, String reason) {}

  private static final Set<String> INDEPENDENT_SETTLEMENT_STAGES =
      Set.of(normalizeKey(ChaosTower.ID), "CHAOSTOWER", "CHAOS_TOWER");

  private static final Set<String> DEFAULT_GRADED_STAGES =
      Set.of(
          normalizeKey(StageGradedRewardStore.DEFAULT_GRADED_STAGE),
          "ARENA_STAGE01",
          "ARENA_STAGE02",
          "ARENA_STAGE03");

  private static final Set<String> DEFAULT_MONSTER_WAVE_STAGES =
      Set.of(
          "MONSTERWAVE_STAGE01",
          "MONSTERWAVE_STAGE02",
          "MONSTERWAVE_STAGE03",
          "EVENT_MONSTERWAVE");

  private L061_G12BridgeIntegrityGuard() {}

  public static boolean isIndependentSettlementStage(String stageId) {
    String key = normalizeKey(stageId);
    return !key.isEmpty() && INDEPENDENT_SETTLEMENT_STAGES.contains(key);
  }

  public static boolean isStandardClearEligible(String stageId) {
    String key = normalizeKey(stageId);
    return !key.isEmpty() && !INDEPENDENT_SETTLEMENT_STAGES.contains(key);
  }

  public static BridgeMode classifyMode(String stageId) {
    return classifyMode(stageId, DEFAULT_GRADED_STAGES, DEFAULT_MONSTER_WAVE_STAGES);
  }

  public static BridgeMode classifyMode(
      String stageId, Set<String> gradedAllowlist, Set<String> monsterWaveAllowlist) {
    String key = normalizeKey(stageId);
    if (key.isEmpty()) {
      return BridgeMode.STANDARD;
    }
    if (INDEPENDENT_SETTLEMENT_STAGES.contains(key)) {
      return BridgeMode.INDEPENDENT_SETTLEMENT;
    }
    if (containsNormalized(monsterWaveAllowlist, key)) {
      return BridgeMode.MONSTER_WAVE;
    }
    if (containsNormalized(gradedAllowlist, key)) {
      return BridgeMode.ARENA_GRADED;
    }
    return BridgeMode.STANDARD;
  }

  public static boolean isGradedRewardStage(String stageId) {
    return classifyMode(stageId) == BridgeMode.ARENA_GRADED;
  }

  public static boolean isGradedRewardStage(String stageId, Set<String> gradedAllowlist) {
    return classifyMode(stageId, gradedAllowlist, DEFAULT_MONSTER_WAVE_STAGES)
        == BridgeMode.ARENA_GRADED;
  }

  public static boolean isValidClearTimeMs(long clearTimeMs) {
    return clearTimeMs >= MIN_VALID_CLEAR_TIME_MS && clearTimeMs <= MAX_VALID_CLEAR_TIME_MS;
  }

  public static long toClearTimeMs(double clearTimeSec) {
    if (!Double.isFinite(clearTimeSec) || clearTimeSec <= 0.0) {
      return 0L;
    }
    double millis = clearTimeSec * 1000.0;
    if (millis >= Long.MAX_VALUE) {
      return Long.MAX_VALUE;
    }
    return Math.round(millis);
  }

  public static boolean hasClearAuthority(Session session, String stageId, float clearTimeSec) {
    return evaluateClearAuthority(session, stageId, clearTimeSec).allowed();
  }

  public static AuthorityDecision evaluateClearAuthority(
      Session session, String stageId, float clearTimeSec) {
    long clearTimeMs = toClearTimeMs(clearTimeSec);
    if (session == null || session.stageRoom() == null || session.stageRoom().combat() == null) {
      return AuthorityDecision.deny("MISSING_SESSION_COMBAT", clearTimeMs);
    }
    var combat = session.stageRoom().combat();
    return evaluateClearAuthority(
        combat.isBossSector(session),
        combat.settlementDone(),
        session.dungeonRunId(),
        stageId,
        clearTimeMs);
  }

  public static AuthorityDecision evaluateClearAuthority(
      boolean bossSector, boolean settlementDone, String runId, String stageId, long clearTimeMs) {
    if (!isStandardClearEligible(stageId)) {
      return AuthorityDecision.deny("INDEPENDENT_SETTLEMENT_MODE", clearTimeMs);
    }
    if (!bossSector || !settlementDone || runId == null || runId.isBlank()) {
      return AuthorityDecision.deny("MISSING_CLEAR_AUTHORITY", clearTimeMs);
    }
    if (!isValidClearTimeMs(clearTimeMs)) {
      return AuthorityDecision.deny("INVALID_CLEAR_DURATION", clearTimeMs);
    }
    return AuthorityDecision.allow(clearTimeMs);
  }

  /**
   * Counts unique cleared sectors belonging strictly to {@code stageId} from server room records.
   * Never derives sector counts from difficulty names (e.g. HERO -> 9 is strictly forbidden).
   */
  public static int resolveAuthoritativeClearedSectors(
      Set<String> clearedSectors, String stageId) {
    String stageKey = normalizeKey(stageId);
    if (stageKey.isEmpty() || clearedSectors == null || clearedSectors.isEmpty()) {
      return 0;
    }
    String prefix = stageKey + "/";
    Set<String> uniqueSectors = new HashSet<>();
    for (String entry : clearedSectors) {
      if (entry == null) {
        continue;
      }
      String normalized = normalizeKey(entry);
      if (normalized.startsWith(prefix) && normalized.length() > prefix.length()) {
        uniqueSectors.add(normalized.substring(prefix.length()));
      }
    }
    return Math.min(uniqueSectors.size(), MAX_CLEARED_SECTORS);
  }

  public static int resolveBridgeClearedSectors(Session session, String stageId) {
    if (session != null) {
      return resolveAuthoritativeClearedSectors(session.clearedSectors(), stageId);
    }
    return isStandardClearEligible(stageId) ? 1 : 0;
  }

  public static boolean shouldAcceptRankingOutcome(StageRankingStore.RecordOutcome outcome) {
    return outcome == StageRankingStore.RecordOutcome.RECORDED
        || outcome == StageRankingStore.RecordOutcome.SKIPPED_NOT_BETTER;
  }

  public static boolean shouldWriteGradedProgress(
      String stageId, StageRankingStore.RecordOutcome outcome, long clearTimeMs, int clearedSectors) {
    return isGradedRewardStage(stageId)
        && shouldAcceptRankingOutcome(outcome)
        && isValidClearTimeMs(clearTimeMs)
        && clearedSectors >= 1
        && clearedSectors <= MAX_CLEARED_SECTORS;
  }

  public static PostRankDecision evaluatePostRanking(
      BridgePlan plan, StageRankingStore.RecordOutcome outcome) {
    if (plan == null || !plan.accepted()) {
      return new PostRankDecision(false, false, false, "BRIDGE_PLAN_REJECTED");
    }
    if (!shouldAcceptRankingOutcome(outcome)) {
      String reason = outcome == null ? "RANKING_OUTCOME_NULL" : "RANKING_" + outcome.name();
      return new PostRankDecision(false, false, false, reason);
    }
    boolean writeGraded =
        plan.allowGradedWrite()
            && shouldWriteGradedProgress(
                plan.mode() == BridgeMode.ARENA_GRADED
                    ? StageGradedRewardStore.DEFAULT_GRADED_STAGE
                    : "",
                outcome,
                plan.clearTimeMs(),
                plan.clearedSectors());
    return new PostRankDecision(
        writeGraded, plan.allowCursorAdvance(), plan.allowArenaClearCount(), "OK");
  }

  public static int deriveScorePoint(int clearedSectors, long clearExp, long clearGold) {
    long rewardSum = Math.max(0L, clearExp) + Math.max(0L, clearGold);
    long base = Math.max(1L, clearedSectors) * 1000L;
    return (int) Math.min(MAX_SCORE_POINT, Math.max(base, rewardSum));
  }

  public static ScoringBaseline resolveScoringBaseline(
      Connection conn, long charId, String runId, String stageId,
      String difficulty, long commitExp, long commitGold) throws SQLException {
    long safeExp = Math.max(0L, commitExp);
    long safeGold = Math.max(0L, commitGold);
    if (safeExp > 0L || safeGold > 0L) {
      return new ScoringBaseline(safeExp, safeGold, "COMMIT");
    }
    if (conn == null) {
      return new ScoringBaseline(0L, 0L, "ZERO");
    }
    ScoringBaseline fromLedger = readCardLedgerBaseline(conn, charId, runId);
    if (fromLedger != null) {
      return fromLedger;
    }
    ScoringBaseline fromStageInfo = readStageInfoBaseline(conn, stageId, difficulty);
    if (fromStageInfo != null) {
      return fromStageInfo;
    }
    return new ScoringBaseline(0L, 0L, "ZERO");
  }

  public static BridgePlan evaluateBridgeRow(
      Connection conn, int charId, String runId, String stageId, String difficulty,
      double clearTimeSec, long commitExp, long commitGold, Session session) throws SQLException {
    long clearTimeMs = toClearTimeMs(clearTimeSec);
    BridgeMode mode = classifyMode(stageId);
    if (charId <= 0 || runId == null || runId.isBlank() || stageId == null || stageId.isBlank()) {
      return rejectedPlan(mode, clearTimeMs, "INVALID_ROW_KEYS");
    }
    if (mode == BridgeMode.INDEPENDENT_SETTLEMENT) {
      return rejectedPlan(mode, clearTimeMs, "INDEPENDENT_SETTLEMENT_MODE");
    }
    if (!isValidClearTimeMs(clearTimeMs)) {
      return rejectedPlan(mode, clearTimeMs, "INVALID_CLEAR_DURATION");
    }
    int clearedSectors = resolveBridgeClearedSectors(session, stageId);
    if (clearedSectors <= 0) {
      return rejectedPlan(mode, clearTimeMs, "NO_CLEARED_SECTORS");
    }
    ScoringBaseline scoring =
        resolveScoringBaseline(conn, charId, runId, stageId, difficulty, commitExp, commitGold);
    int scorePoint = deriveScorePoint(clearedSectors, scoring.exp(), scoring.gold());
    long dps = Math.max(1L, (scorePoint * 1000L) / clearTimeMs);
    boolean isArenaGraded = mode == BridgeMode.ARENA_GRADED;
    return new BridgePlan(
        true, mode, clearedSectors, clearTimeMs, scoring, scorePoint, dps,
        isArenaGraded, true, isArenaGraded, "OK");
  }

  public static Set<String> independentSettlementStages() {
    return INDEPENDENT_SETTLEMENT_STAGES;
  }

  public static Set<String> defaultGradedStages() {
    return DEFAULT_GRADED_STAGES;
  }

  public static Set<String> defaultMonsterWaveStages() {
    return DEFAULT_MONSTER_WAVE_STAGES;
  }

  private static BridgePlan rejectedPlan(BridgeMode mode, long clearTimeMs, String reason) {
    return new BridgePlan(
        false, mode, 0, clearTimeMs, new ScoringBaseline(0L, 0L, "NONE"),
        0, 0L, false, false, false, reason);
  }

  private static ScoringBaseline readCardLedgerBaseline(
      Connection conn, long charId, String runId) throws SQLException {
    if (charId <= 0L || runId == null || runId.isBlank() || !tableExists(conn, "p3_stage_ledger")) {
      return null;
    }
    String sql =
        "SELECT asset, stage_base, difficulty_delta, before_value, after_value "
            + "FROM p3_stage_ledger WHERE character_id = ? AND run_id = ? "
            + "AND asset IN ('XP', 'GOLD')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setString(2, runId);
      return parseCardLedgerRows(ps);
    }
  }

  private static ScoringBaseline parseCardLedgerRows(PreparedStatement ps) throws SQLException {
    long exp = 0L;
    long gold = 0L;
    boolean found = false;
    try (ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        found = true;
        String asset = rs.getString(1);
        long netStage = Math.max(0L, rs.getLong(2) + rs.getLong(3));
        long fallbackDelta = Math.max(0L, rs.getLong(5) - rs.getLong(4));
        long resolved = netStage > 0L ? netStage : fallbackDelta;
        if ("XP".equalsIgnoreCase(asset)) {
          exp = resolved;
        } else if ("GOLD".equalsIgnoreCase(asset)) {
          gold = resolved;
        }
      }
    }
    if (!found || (exp <= 0L && gold <= 0L)) {
      return null;
    }
    return new ScoringBaseline(exp, gold, "P3_STAGE_LEDGER");
  }

  private static ScoringBaseline readStageInfoBaseline(
      Connection conn, String stageId, String difficulty) throws SQLException {
    if (stageId == null || stageId.isBlank() || !tableExists(conn, "StageInfo")) {
      return null;
    }
    boolean hasDiff = tableExists(conn, "StageDifficultySettingInfo");
    String sql =
        hasDiff
            ? "SELECT COALESCE(s.ClearExp,0), COALESCE(s.ClearGold,0), "
                + "d.StageClearBonus_ExpBonusRate, d.StageClearBonus_GoldBonusRate "
                + "FROM StageInfo s LEFT JOIN StageDifficultySettingInfo d ON d.Id = ? "
                + "WHERE s.Id = ? ORDER BY CASE s.StageType WHEN 'STAGE' THEN 0 ELSE 1 END, "
                + "s.row_id LIMIT 1"
            : "SELECT COALESCE(ClearExp,0), COALESCE(ClearGold,0), '', '' "
                + "FROM StageInfo WHERE Id = ? ORDER BY row_id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (hasDiff) {
        ps.setString(1, difficulty == null ? "NORMAL" : difficulty);
        ps.setString(2, stageId);
      } else {
        ps.setString(1, stageId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        long exp = StageLedger.net(Math.max(0L, rs.getLong(1)), rs.getString(3));
        long gold = StageLedger.net(Math.max(0L, rs.getLong(2)), rs.getString(4));
        if (exp <= 0L && gold <= 0L) {
          return null;
        }
        return new ScoringBaseline(exp, gold, "STAGE_INFO_FALLBACK");
      }
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String normalizeKey(String raw) {
    if (raw == null) {
      return "";
    }
    return raw.trim().toUpperCase(Locale.ROOT);
  }

  private static boolean containsNormalized(Set<String> allowlist, String targetKey) {
    if (allowlist == null || allowlist.isEmpty()) {
      return false;
    }
    if (allowlist.contains(targetKey)) {
      return true;
    }
    for (String candidate : allowlist) {
      if (targetKey.equals(normalizeKey(candidate))) {
        return true;
      }
    }
    return false;
  }
}
