// 【模块职责】提供活动本显式白名单规则校验与在线狩猎结算战斗实例 fail-closed 通关举证防线胶囊。
// 【上游入口与下游输出】供 StageEventLimitStore.loadRule (0x81A0) 与 evaluateOnlineHuntingClear (0xEB76) 1 行接线；只读/原子读写 g12_* 与角色金币经验表。
// 【线程模型与不变量】无共享可变状态、线程安全；绝不回退 StageInfo 常规地图，!hasCombatInstance() 或缺通关举证一律 fail-closed 返回 SOFT_REJECT。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更白名单条件或举证判定后运行 org.jfzr.redteam.fuzz.L071_EventHuntingClearFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.StageRoom;

public final class L071_EventHuntingClearGuard {
  public static final long MIN_ONLINE_CLEAR_DURATION_MS =
      StageEventLimitStore.MIN_ONLINE_CLEAR_DURATION_MS;
  public static final long HUNTING_SESSION_TTL_MS = StageEventLimitStore.HUNTING_SESSION_TTL_MS;
  public static final long BASE_HUNTING_CLEAR_EXP = StageEventLimitStore.BASE_HUNTING_CLEAR_EXP;
  public static final long BASE_HUNTING_CLEAR_GOLD = StageEventLimitStore.BASE_HUNTING_CLEAR_GOLD;

  public static final String REASON_ALLOWED = "ALLOWED";
  public static final String REASON_INVALID_ARGS = "INVALID_ARGS";
  public static final String REASON_RULE_TABLE_MISSING = "RULE_TABLE_MISSING";
  public static final String REASON_RULE_NOT_CONFIGURED = "RULE_NOT_CONFIGURED";
  public static final String REASON_RULE_DISABLED = "RULE_DISABLED";

  private static final String STATE_ACTIVE = "ACTIVE";
  private static final String STATE_ENDED = "ENDED";
  private static final String STATE_EXPIRED = "EXPIRED";
  private static final String STATE_FAILED = "FAILED";

  private L071_EventHuntingClearGuard() {}

  public record EventRule(
      String stageKey, int dailyLimit, int weeklyLimit, boolean enabled, int minLevel) {}

  public record ExplicitRuleDecision(boolean allowed, String reason, EventRule rule) {
    public static ExplicitRuleDecision allow(EventRule rule) {
      return new ExplicitRuleDecision(true, REASON_ALLOWED, rule);
    }

    public static ExplicitRuleDecision reject(String reason) {
      return new ExplicitRuleDecision(false, reason, null);
    }
  }

  public enum ClearAuthorization {
    AUTHORIZED,
    SOFT_REJECT,
    HARD_REJECT_FAIL_SESSION
  }

  public record OnlineClearSnapshot(
      boolean online,
      String currentStage,
      boolean inCombatDungeon,
      boolean hasCombatInstance,
      boolean settlementDone,
      boolean hasClearedSector,
      boolean monstersCleared,
      int combatHits) {}

  public record ClearSettlementOutcome(
      ClearAuthorization authorization,
      boolean closed,
      boolean rewardGranted,
      long expGranted,
      long goldGranted) {
    public static ClearSettlementOutcome rejected(ClearAuthorization auth) {
      return new ClearSettlementOutcome(auth, false, false, 0L, 0L);
    }
  }

  private record ActiveSessionRow(String stageKey, long startedAt) {}

  /**
   * 仅允许命中 g12_account_stage_limit_rule 且 enabled = 1 的活动关卡，彻底拒绝 StageInfo 兜底。
   */
  public static ExplicitRuleDecision requireExplicitEventRule(Connection conn, String stageKey)
      throws SQLException {
    if (conn == null || stageKey == null || stageKey.isBlank()) {
      return ExplicitRuleDecision.reject(REASON_INVALID_ARGS);
    }
    if (!tableExists(conn, "g12_account_stage_limit_rule")) {
      return ExplicitRuleDecision.reject(REASON_RULE_TABLE_MISSING);
    }
    String normalizedKey = stageKey.trim();
    String sql =
        "SELECT stage_key, daily_limit, weekly_limit, enabled, min_level "
            + "FROM g12_account_stage_limit_rule "
            + "WHERE LOWER(stage_key) = LOWER(?) "
            + "ORDER BY CASE WHEN stage_key = ? THEN 0 ELSE 1 END, stage_key ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, normalizedKey);
      ps.setString(2, normalizedKey);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return ExplicitRuleDecision.reject(REASON_RULE_NOT_CONFIGURED);
        }
        int enabledFlag = rs.getInt(4);
        if (enabledFlag != 1) {
          return ExplicitRuleDecision.reject(REASON_RULE_DISABLED);
        }
        EventRule rule =
            new EventRule(
                rs.getString(1),
                Math.max(0, rs.getInt(2)),
                Math.max(0, rs.getInt(3)),
                true,
                Math.max(1, rs.getInt(5)));
        return ExplicitRuleDecision.allow(rule);
      }
    }
  }

  /**
   * 从在线 Session 采集战斗实例与通关举证快照，供 authorizeOnlineHuntingClear 判定。
   */
  public static OnlineClearSnapshot captureOnlineClearSnapshot(Session clientSession) {
    if (clientSession == null || clientSession.channel() == null) {
      return new OnlineClearSnapshot(false, "", false, false, false, false, false, 0);
    }
    String rawStage = clientSession.currentStage();
    String currentStage = rawStage == null ? "" : rawStage.trim();
    boolean inCombatDungeon = !currentStage.isEmpty() && !isTownStageName(currentStage);
    StageRoom room = clientSession.stageRoom();
    StageCombatState combat = room == null ? null : room.combat();
    boolean settlementDone = combat != null && combat.settlementDone();
    boolean onOwnerLane =
        clientSession.channel().isRegistered() && clientSession.channel().eventLoop().inEventLoop();
    int aliveCount = 0;
    int pendingAliveCount = 0;
    boolean trackedMonsters = false;
    if (combat != null && onOwnerLane) {
      aliveCount = combat.aliveSerials().length;
      pendingAliveCount = combat.pendingAliveCount();
      trackedMonsters =
          aliveCount > 0
              || pendingAliveCount > 0
              || !combat.monsterSerials().isEmpty()
              || combat.sectorClassified() > 0;
    }
    String runId = clientSession.dungeonRunId();
    boolean hasRunId = runId != null && !runId.isBlank();
    boolean hasCombatInstance = combat != null && (trackedMonsters || hasRunId || settlementDone);
    boolean hasClearedSector = !clientSession.clearedSectors().isEmpty();
    boolean monstersCleared = onOwnerLane && aliveCount == 0 && pendingAliveCount == 0;
    return new OnlineClearSnapshot(
        true,
        currentStage,
        inCombatDungeon,
        hasCombatInstance,
        settlementDone,
        hasClearedSector,
        monstersCleared,
        clientSession.combatHits());
  }

  /**
   * 在线狩猎通关举证（fail-closed）：无战斗实例或既无 settlementDone 又无有效击杀举证时一律返回 SOFT_REJECT。
   */
  public static ClearAuthorization authorizeOnlineHuntingClear(
      OnlineClearSnapshot snapshot, String activeStageKey, long sessionStartedAtMs, long nowMs) {
    if (snapshot == null
        || activeStageKey == null
        || activeStageKey.isBlank()
        || sessionStartedAtMs <= 0L) {
      return ClearAuthorization.SOFT_REJECT;
    }
    if (!snapshot.online()) {
      return ClearAuthorization.AUTHORIZED;
    }
    String expectedStage = activeStageKey.trim();
    String currentStage = snapshot.currentStage() == null ? "" : snapshot.currentStage().trim();
    if (snapshot.inCombatDungeon() && !expectedStage.equals(currentStage)) {
      return ClearAuthorization.HARD_REJECT_FAIL_SESSION;
    }
    if (!snapshot.inCombatDungeon()) {
      return ClearAuthorization.SOFT_REJECT;
    }
    if (nowMs < sessionStartedAtMs || (nowMs - sessionStartedAtMs) < MIN_ONLINE_CLEAR_DURATION_MS) {
      return ClearAuthorization.SOFT_REJECT;
    }
    if (!snapshot.hasCombatInstance()) {
      return ClearAuthorization.SOFT_REJECT;
    }
    boolean hasKillProof =
        snapshot.hasClearedSector() && snapshot.monstersCleared() && snapshot.combatHits() > 0;
    boolean hasClearProof = snapshot.settlementDone() || hasKillProof;
    return hasClearProof ? ClearAuthorization.AUTHORIZED : ClearAuthorization.SOFT_REJECT;
  }

  /** 便捷重载：直接对在线 Session 执行 fail-closed 通关举证。 */
  public static ClearAuthorization authorizeOnlineHuntingClear(
      Session clientSession, String activeStageKey, long sessionStartedAtMs, long nowMs) {
    return authorizeOnlineHuntingClear(
        captureOnlineClearSnapshot(clientSession), activeStageKey, sessionStartedAtMs, nowMs);
  }

  /**
   * 在调用方写事务内执行受保护的在线狩猎结算：严格校验显式规则白名单与战斗实例举证，拒绝时零金币/零经验增长。
   */
  public static ClearSettlementOutcome settleGuardedOnlineHuntingClear(
      Connection conn, int characterId, OnlineClearSnapshot snapshot, long nowMs)
      throws SQLException {
    if (conn == null || characterId <= 0 || snapshot == null) {
      return ClearSettlementOutcome.rejected(ClearAuthorization.SOFT_REJECT);
    }
    ActiveSessionRow active = loadActiveSession(conn, characterId);
    if (active == null) {
      return ClearSettlementOutcome.rejected(ClearAuthorization.SOFT_REJECT);
    }
    if (active.startedAt() <= 0L || (nowMs - active.startedAt()) >= HUNTING_SESSION_TTL_MS) {
      archiveSessionState(conn, characterId, STATE_EXPIRED, nowMs);
      return ClearSettlementOutcome.rejected(ClearAuthorization.HARD_REJECT_FAIL_SESSION);
    }
    ExplicitRuleDecision ruleDecision = requireExplicitEventRule(conn, active.stageKey());
    if (!ruleDecision.allowed()) {
      archiveSessionState(conn, characterId, STATE_FAILED, nowMs);
      return ClearSettlementOutcome.rejected(ClearAuthorization.HARD_REJECT_FAIL_SESSION);
    }
    ClearAuthorization auth =
        authorizeOnlineHuntingClear(snapshot, active.stageKey(), active.startedAt(), nowMs);
    if (auth == ClearAuthorization.HARD_REJECT_FAIL_SESSION) {
      archiveSessionState(conn, characterId, STATE_FAILED, nowMs);
      return ClearSettlementOutcome.rejected(auth);
    }
    if (auth != ClearAuthorization.AUTHORIZED) {
      return ClearSettlementOutcome.rejected(auth);
    }
    return finalizeAuthorizedClear(conn, characterId, active, ruleDecision.rule(), nowMs);
  }

  private static ClearSettlementOutcome finalizeAuthorizedClear(
      Connection conn, int characterId, ActiveSessionRow active, EventRule rule, long nowMs)
      throws SQLException {
    if (!archiveSessionState(conn, characterId, STATE_ENDED, nowMs)) {
      return ClearSettlementOutcome.rejected(ClearAuthorization.SOFT_REJECT);
    }
    int tier = Math.max(1, (rule.minLevel() + 9) / 10);
    long expGranted = BASE_HUNTING_CLEAR_EXP * tier;
    long goldGranted = BASE_HUNTING_CLEAR_GOLD * tier;
    if (!insertRewardLedger(
        conn, characterId, active.stageKey(), active.startedAt(), expGranted, goldGranted, nowMs)) {
      return new ClearSettlementOutcome(ClearAuthorization.AUTHORIZED, true, false, 0L, 0L);
    }
    applyCharacterReward(conn, characterId, expGranted, goldGranted);
    return new ClearSettlementOutcome(
        ClearAuthorization.AUTHORIZED, true, true, expGranted, goldGranted);
  }

  private static ActiveSessionRow loadActiveSession(Connection conn, int characterId)
      throws SQLException {
    if (!tableExists(conn, "g12_npc_hunting_session")) {
      return null;
    }
    String sql =
        "SELECT stage_key, started_at FROM g12_npc_hunting_session "
            + "WHERE character_id = ? AND state = '"
            + STATE_ACTIVE
            + "' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new ActiveSessionRow(rs.getString(1), rs.getLong(2)) : null;
      }
    }
  }

  private static boolean archiveSessionState(
      Connection conn, int characterId, String targetState, long nowMs) throws SQLException {
    String sql =
        "UPDATE g12_npc_hunting_session SET state = ?, ended_at = ? "
            + "WHERE character_id = ? AND state = '"
            + STATE_ACTIVE
            + "'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, targetState);
      ps.setLong(2, nowMs);
      ps.setInt(3, characterId);
      return ps.executeUpdate() == 1;
    }
  }

  private static boolean insertRewardLedger(
      Connection conn,
      int characterId,
      String stageKey,
      long startedAt,
      long expGranted,
      long goldGranted,
      long nowMs)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO g12_npc_hunting_reward_ledger "
            + "(character_id, stage_key, started_at, exp_granted, gold_granted, granted_at) "
            + "VALUES (?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stageKey);
      ps.setLong(3, startedAt);
      ps.setLong(4, expGranted);
      ps.setLong(5, goldGranted);
      ps.setLong(6, nowMs);
      return ps.executeUpdate() == 1;
    }
  }

  private static void applyCharacterReward(
      Connection conn, int characterId, long expDelta, long goldDelta) throws SQLException {
    if (!tableExists(conn, "game_character")) {
      return;
    }
    if (expDelta > 0L && hasTableColumn(conn, "game_character", "exp")) {
      updateCharacterColumn(
          conn,
          "UPDATE game_character SET exp = exp + ? WHERE id = ? AND exp + ? <= 2147483647",
          expDelta,
          characterId);
    }
    if (goldDelta > 0L && hasTableColumn(conn, "game_character", "gold")) {
      updateCharacterColumn(
          conn,
          "UPDATE game_character SET gold = gold + ? WHERE id = ? AND gold + ? <= 2147483647",
          goldDelta,
          characterId);
    }
  }

  private static void updateCharacterColumn(
      Connection conn, String sql, long delta, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, delta);
      ps.setInt(2, characterId);
      ps.setLong(3, delta);
      ps.executeUpdate();
    }
  }

  private static boolean isTownStageName(String stage) {
    String lower = stage.trim().toLowerCase(Locale.ROOT);
    if (lower.contains("stage") || lower.contains("dungeon")) {
      return false;
    }
    return lower.contains("village") || lower.contains("town") || lower.contains("lobby");
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasTableColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString(2))) {
          return true;
        }
      }
      return false;
    }
  }
}
