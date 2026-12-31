// 【模块职责】提供活动本限次幂等预占与进本事务统一核验胶囊，防止主城并发烧次数与 0 额度直连绕过。
// 【上游入口与下游输出】供 StageEventLimitStore.handleStartEventStage 与 DungeonEntry/StageEntryResourceTxn 挂载；读写 g12 限次与狩猎会话表。
// 【线程模型与不变量】所有读写在单一 SQLite BEGIN IMMEDIATE 写事务内完成；同角色同副本未过期 ACTIVE 票据幂等复用，0 额度时进本事务必须回滚拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 org.jfzr.redteam.race.StageEntryClearLootRaceTest 与 LoopG12StageRankingEventRegression。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Locale;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.session.Session;
import org.jfzr.world.stage.StageEntryResourceTxn;

public final class L084_EventLimitTxnGuard {
  private static final long UNRESOLVED_ACCOUNT_ID = 0L;
  private static final String STATE_ACTIVE = "ACTIVE";
  private static final String STATE_EXPIRED = "EXPIRED";
  private static final String PERIOD_DAILY = "DAILY";
  private static final String PERIOD_WEEKLY = "WEEKLY";

  private L084_EventLimitTxnGuard() {}

  public enum ReserveStatus {
    RESERVED,
    REUSED_ACTIVE_TICKET,
    REJECTED_INVALID_INPUT,
    REJECTED_RULE_MISSING_OR_DISABLED,
    REJECTED_LEVEL,
    REJECTED_OTHER_ACTIVE_SESSION,
    REJECTED_DAILY_LIMIT,
    REJECTED_WEEKLY_LIMIT
  }

  public record ReserveOutcome(
      boolean allowed,
      ReserveStatus status,
      boolean reusedTicket,
      int dailyUsed,
      int dailyLimit,
      int weeklyUsed,
      int weeklyLimit,
      long ticketStartedAt) {}

  public enum EntryVerifyStatus {
    BYPASS_NO_RULE,
    AUTHORIZED_ACTIVE_TICKET,
    AUTHORIZED_CONSUMED_QUOTA,
    REJECTED_INVALID_INPUT,
    REJECTED_RULE_DISABLED,
    REJECTED_LEVEL,
    REJECTED_UNRESOLVED_ACCOUNT,
    REJECTED_QUOTA_EXHAUSTED
  }

  public record EntryVerifyOutcome(
      boolean allowed,
      EntryVerifyStatus status,
      boolean usedActiveTicket,
      int dailyUsed,
      int dailyLimit,
      int weeklyUsed,
      int weeklyLimit) {}

  private record LimitRule(int dailyLimit, int weeklyLimit, boolean enabled, int minLevel) {}

  private record ActiveTicket(String stageKey, long startedAt) {}

  /**
   * Reserves an event-stage quota inside a single SQLite write transaction, idempotently reusing an
   * unexpired same-day ACTIVE ticket for the same character and stage.
   */
  public static ReserveOutcome checkAndReserveEventQuota(
      P12WaveStateDao dao, int characterId, Session clientSession, String stageKey, Instant now) {
    if (dao == null || characterId <= 0 || stageKey == null || stageKey.isBlank()) {
      return rejectedReserve(ReserveStatus.REJECTED_INVALID_INPUT, 0, 0, 0, 0);
    }
    String safeStage = stageKey.trim();
    Instant moment = resolveMoment(now);
    return dao.runAtomic(
        true,
        conn -> {
          StageEventLimitStore.ensureSchema(conn);
          long accountId = resolveAccountId(conn, clientSession, characterId);
          return checkAndReserveEventQuotaInTxn(conn, accountId, characterId, safeStage, moment);
        });
  }

  public static ReserveOutcome checkAndReserveEventQuotaInTxn(
      Connection conn, long accountId, int characterId, String stageKey, Instant now)
      throws SQLException {
    if (conn == null || accountId == UNRESOLVED_ACCOUNT_ID || characterId <= 0
        || stageKey == null || stageKey.isBlank()) {
      return rejectedReserve(ReserveStatus.REJECTED_INVALID_INPUT, 0, 0, 0, 0);
    }
    String safeStage = stageKey.trim();
    Instant moment = resolveMoment(now);
    LimitRule rule = loadRuleWithStageInfoFallback(conn, safeStage);
    if (rule == null || !rule.enabled()) {
      return rejectedReserve(ReserveStatus.REJECTED_RULE_MISSING_OR_DISABLED, 0, 0, 0, 0);
    }
    if (!meetsCharacterLevel(conn, characterId, rule.minLevel())) {
      return rejectedReserve(
          ReserveStatus.REJECTED_LEVEL, 0, rule.dailyLimit(), 0, rule.weeklyLimit());
    }
    return reserveWithIdempotentTicket(conn, accountId, characterId, safeStage, rule, moment);
  }

  /**
   * Verifies event-stage quota inside an active entry write transaction. Stages without an explicit
   * row in {@code g12_account_stage_limit_rule} fast-path bypass immediately.
   */
  public static EntryVerifyOutcome verifyEventQuotaInEntryTxn(
      Connection conn, long accountId, long characterId, String stageKey, Instant now)
      throws SQLException {
    if (conn == null || characterId <= 0L || stageKey == null || stageKey.isBlank()) {
      return rejectedEntry(EntryVerifyStatus.REJECTED_INVALID_INPUT, 0, 0, 0, 0);
    }
    if (!TradeModels.tableExists(conn, "g12_account_stage_limit_rule")) {
      return new EntryVerifyOutcome(true, EntryVerifyStatus.BYPASS_NO_RULE, false, 0, 0, 0, 0);
    }
    String safeStage = stageKey.trim();
    LimitRule rule = loadExplicitRule(conn, safeStage);
    if (rule == null) {
      return new EntryVerifyOutcome(true, EntryVerifyStatus.BYPASS_NO_RULE, false, 0, 0, 0, 0);
    }
    if (!rule.enabled()) {
      return rejectedEntry(
          EntryVerifyStatus.REJECTED_RULE_DISABLED, 0, rule.dailyLimit(), 0, rule.weeklyLimit());
    }
    return verifyConfiguredEventEntry(conn, accountId, (int) characterId, safeStage, rule, now);
  }

  /**
   * Guard helper for {@link StageEntryResourceTxn.BeforeCommitHook}: throws {@link SQLException} on
   * rejection so the surrounding {@code WriteTxn} rolls back atomically.
   */
  public static EntryVerifyOutcome verifyOrThrow(
      Connection conn, long accountId, long characterId, String stageKey, Instant now)
      throws SQLException {
    EntryVerifyOutcome outcome =
        verifyEventQuotaInEntryTxn(conn, accountId, characterId, stageKey, now);
    if (!outcome.allowed()) {
      throw new SQLException(
          "Event stage quota rejected: stage=" + stageKey + " status=" + outcome.status());
    }
    return outcome;
  }

  /** Wraps an optional BeforeCommitHook for 1-line mounting inside DungeonEntry.consumeResources. */
  public static StageEntryResourceTxn.BeforeCommitHook wrapBeforeCommit(
      long accountId,
      long characterId,
      String stageKey,
      StageEntryResourceTxn.BeforeCommitHook delegate) {
    return (conn, entryRecorded) -> {
      verifyOrThrow(conn, accountId, characterId, stageKey, Instant.now());
      if (delegate != null) {
        delegate.run(conn, entryRecorded);
      }
    };
  }

  private static ReserveOutcome reserveWithIdempotentTicket(
      Connection conn, long accountId, int characterId, String stageKey, LimitRule rule, Instant moment)
      throws SQLException {
    String today = StageEventLimitStore.dayKey(moment);
    String thisWeek = StageEventLimitStore.weekKey(moment);
    long nowMs = moment.toEpochMilli();
    int dailyUsed = loadUsageCount(conn, accountId, stageKey, PERIOD_DAILY, today);
    int weeklyUsed = loadUsageCount(conn, accountId, stageKey, PERIOD_WEEKLY, thisWeek);
    ActiveTicket active = loadActiveTicket(conn, characterId);
    if (active != null && !expireIfStaleOrCrossDay(conn, characterId, active, today, nowMs)) {
      return resolveActiveTicketOnReserve(active, stageKey, dailyUsed, weeklyUsed, rule);
    }
    if (rule.dailyLimit() > 0 && dailyUsed >= rule.dailyLimit()) {
      return rejectedReserve(
          ReserveStatus.REJECTED_DAILY_LIMIT, dailyUsed, rule.dailyLimit(), weeklyUsed, rule.weeklyLimit());
    }
    if (rule.weeklyLimit() > 0 && weeklyUsed >= rule.weeklyLimit()) {
      return rejectedReserve(
          ReserveStatus.REJECTED_WEEKLY_LIMIT, dailyUsed, rule.dailyLimit(), weeklyUsed, rule.weeklyLimit());
    }
    incrementUsage(conn, accountId, stageKey, PERIOD_DAILY, today, nowMs);
    incrementUsage(conn, accountId, stageKey, PERIOD_WEEKLY, thisWeek, nowMs);
    openHuntingSession(conn, characterId, stageKey, nowMs);
    return new ReserveOutcome(
        true, ReserveStatus.RESERVED, false,
        dailyUsed + 1, rule.dailyLimit(), weeklyUsed + 1, rule.weeklyLimit(), nowMs);
  }

  private static ReserveOutcome resolveActiveTicketOnReserve(
      ActiveTicket active, String stageKey, int dailyUsed, int weeklyUsed, LimitRule rule) {
    if (active.stageKey().equals(stageKey)) {
      return new ReserveOutcome(
          true, ReserveStatus.REUSED_ACTIVE_TICKET, true,
          dailyUsed, rule.dailyLimit(), weeklyUsed, rule.weeklyLimit(), active.startedAt());
    }
    return rejectedReserve(
        ReserveStatus.REJECTED_OTHER_ACTIVE_SESSION,
        dailyUsed, rule.dailyLimit(), weeklyUsed, rule.weeklyLimit());
  }

  private static EntryVerifyOutcome verifyConfiguredEventEntry(
      Connection conn, long accountId, int characterId, String stageKey, LimitRule rule, Instant now)
      throws SQLException {
    StageEventLimitStore.ensureSchema(conn);
    long resolvedAccountId = accountId > 0L ? accountId : resolveAccountId(conn, null, characterId);
    if (resolvedAccountId == UNRESOLVED_ACCOUNT_ID) {
      return rejectedEntry(
          EntryVerifyStatus.REJECTED_UNRESOLVED_ACCOUNT, 0, rule.dailyLimit(), 0, rule.weeklyLimit());
    }
    if (!meetsCharacterLevel(conn, characterId, rule.minLevel())) {
      return rejectedEntry(
          EntryVerifyStatus.REJECTED_LEVEL, 0, rule.dailyLimit(), 0, rule.weeklyLimit());
    }
    Instant moment = resolveMoment(now);
    String today = StageEventLimitStore.dayKey(moment);
    String thisWeek = StageEventLimitStore.weekKey(moment);
    long nowMs = moment.toEpochMilli();
    int dailyUsed = loadUsageCount(conn, resolvedAccountId, stageKey, PERIOD_DAILY, today);
    int weeklyUsed = loadUsageCount(conn, resolvedAccountId, stageKey, PERIOD_WEEKLY, thisWeek);
    ActiveTicket active = loadActiveTicket(conn, characterId);
    if (active != null
        && !expireIfStaleOrCrossDay(conn, characterId, active, today, nowMs)
        && active.stageKey().equals(stageKey)) {
      return new EntryVerifyOutcome(
          true, EntryVerifyStatus.AUTHORIZED_ACTIVE_TICKET, true,
          dailyUsed, rule.dailyLimit(), weeklyUsed, rule.weeklyLimit());
    }
    return consumeDirectEntryQuota(
        conn, resolvedAccountId, characterId, stageKey, rule, today, thisWeek, nowMs, dailyUsed, weeklyUsed);
  }

  private static EntryVerifyOutcome consumeDirectEntryQuota(
      Connection conn, long accountId, int characterId, String stageKey, LimitRule rule,
      String today, String thisWeek, long nowMs, int dailyUsed, int weeklyUsed)
      throws SQLException {
    boolean dailyExhausted = rule.dailyLimit() > 0 && dailyUsed >= rule.dailyLimit();
    boolean weeklyExhausted = rule.weeklyLimit() > 0 && weeklyUsed >= rule.weeklyLimit();
    if (dailyExhausted || weeklyExhausted) {
      return rejectedEntry(
          EntryVerifyStatus.REJECTED_QUOTA_EXHAUSTED,
          dailyUsed, rule.dailyLimit(), weeklyUsed, rule.weeklyLimit());
    }
    incrementUsage(conn, accountId, stageKey, PERIOD_DAILY, today, nowMs);
    incrementUsage(conn, accountId, stageKey, PERIOD_WEEKLY, thisWeek, nowMs);
    openHuntingSession(conn, characterId, stageKey, nowMs);
    return new EntryVerifyOutcome(
        true, EntryVerifyStatus.AUTHORIZED_CONSUMED_QUOTA, false,
        dailyUsed + 1, rule.dailyLimit(), weeklyUsed + 1, rule.weeklyLimit());
  }

  private static boolean expireIfStaleOrCrossDay(
      Connection conn, int characterId, ActiveTicket active, String today, long nowMs)
      throws SQLException {
    boolean expiredByTtl =
        active.startedAt() <= 0L
            || (nowMs - active.startedAt()) >= StageEventLimitStore.HUNTING_SESSION_TTL_MS;
    boolean crossedDay =
        active.startedAt() > 0L
            && !today.equals(StageEventLimitStore.dayKey(Instant.ofEpochMilli(active.startedAt())));
    if (!expiredByTtl && !crossedDay) {
      return false;
    }
    archiveHuntingSessionState(conn, characterId, STATE_EXPIRED, nowMs);
    return true;
  }

  private static LimitRule loadExplicitRule(Connection conn, String stageKey) throws SQLException {
    String sql =
        "SELECT daily_limit, weekly_limit, enabled, min_level "
            + "FROM g12_account_stage_limit_rule WHERE stage_key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? new LimitRule(rs.getInt(1), rs.getInt(2), rs.getInt(3) != 0, rs.getInt(4))
            : null;
      }
    }
  }

  private static LimitRule loadRuleWithStageInfoFallback(Connection conn, String stageKey)
      throws SQLException {
    LimitRule explicit = loadExplicitRule(conn, stageKey);
    if (explicit != null) {
      return explicit;
    }
    if (isRegisteredStageInStageInfo(conn, stageKey)) {
      return new LimitRule(
          StageEventLimitStore.DEFAULT_EVENT_DAILY_LIMIT,
          StageEventLimitStore.DEFAULT_EVENT_WEEKLY_LIMIT,
          true,
          1);
    }
    return null;
  }

  private static boolean isRegisteredStageInStageInfo(Connection conn, String stageKey)
      throws SQLException {
    if (isTownStageName(stageKey) || !TradeModels.tableExists(conn, "StageInfo")) {
      return false;
    }
    boolean hasStageType = hasTableColumn(conn, "StageInfo", "StageType");
    String sql =
        hasStageType
            ? "SELECT 1 FROM StageInfo WHERE Id = ? AND (StageType IS NULL OR UPPER(StageType) != 'VILLAGE') LIMIT 1"
            : "SELECT 1 FROM StageInfo WHERE Id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isTownStageName(String stage) {
    if (stage == null || stage.isBlank()) {
      return false;
    }
    String lower = stage.trim().toLowerCase(Locale.ROOT);
    if (lower.contains("stage") || lower.contains("dungeon")) {
      return false;
    }
    return lower.contains("village") || lower.contains("town") || lower.contains("lobby");
  }

  private static boolean meetsCharacterLevel(Connection conn, int characterId, int minLevel)
      throws SQLException {
    if (minLevel <= 1 || !TradeModels.tableExists(conn, "game_character")) {
      return true;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT level FROM game_character WHERE id = ? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) >= minLevel;
      }
    }
  }

  private static int loadUsageCount(
      Connection conn, long accountId, String stageKey, String periodType, String periodKey)
      throws SQLException {
    String sql =
        "SELECT used_count FROM g12_account_stage_limit_usage "
            + "WHERE account_id = ? AND stage_key = ? AND period_type = ? AND period_key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, stageKey);
      ps.setString(3, periodType);
      ps.setString(4, periodKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void incrementUsage(
      Connection conn, long accountId, String stageKey, String periodType, String periodKey, long nowMs)
      throws SQLException {
    String sql =
        "INSERT INTO g12_account_stage_limit_usage "
            + "(account_id, stage_key, period_type, period_key, used_count, updated_at) "
            + "VALUES (?, ?, ?, ?, 1, ?) "
            + "ON CONFLICT(account_id, stage_key, period_type, period_key) DO UPDATE SET "
            + "used_count = used_count + 1, updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, stageKey);
      ps.setString(3, periodType);
      ps.setString(4, periodKey);
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }

  private static ActiveTicket loadActiveTicket(Connection conn, int characterId)
      throws SQLException {
    String sql =
        "SELECT stage_key, started_at FROM g12_npc_hunting_session "
            + "WHERE character_id = ? AND state = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, STATE_ACTIVE);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new ActiveTicket(rs.getString(1), rs.getLong(2)) : null;
      }
    }
  }

  private static void archiveHuntingSessionState(
      Connection conn, int characterId, String targetState, long nowMs) throws SQLException {
    String sql =
        "UPDATE g12_npc_hunting_session SET state = ?, ended_at = ? "
            + "WHERE character_id = ? AND state = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, targetState);
      ps.setLong(2, nowMs);
      ps.setInt(3, characterId);
      ps.setString(4, STATE_ACTIVE);
      ps.executeUpdate();
    }
  }

  private static void openHuntingSession(
      Connection conn, int characterId, String stageKey, long nowMs) throws SQLException {
    String sql =
        "INSERT INTO g12_npc_hunting_session (character_id, stage_key, state, started_at, ended_at) "
            + "VALUES (?, ?, 'ACTIVE', ?, 0) "
            + "ON CONFLICT(character_id) DO UPDATE SET stage_key = excluded.stage_key, "
            + "state = 'ACTIVE', started_at = excluded.started_at, ended_at = 0 "
            + "WHERE g12_npc_hunting_session.state != 'ACTIVE'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stageKey);
      ps.setLong(3, nowMs);
      ps.executeUpdate();
    }
  }

  private static long resolveAccountId(Connection conn, Session session, int characterId)
      throws SQLException {
    if (session != null && session.accountId() > 0L) {
      return session.accountId();
    }
    if (characterId <= 0) {
      return UNRESOLVED_ACCOUNT_ID;
    }
    if (!TradeModels.tableExists(conn, "game_character")) {
      return -Math.abs((long) characterId);
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT account_id FROM game_character WHERE id = ? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          long accountId = rs.getLong(1);
          return accountId > 0L ? accountId : UNRESOLVED_ACCOUNT_ID;
        }
      }
    }
    return UNRESOLVED_ACCOUNT_ID;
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

  private static Instant resolveMoment(Instant now) {
    return now == null ? Instant.now() : now;
  }

  private static ReserveOutcome rejectedReserve(
      ReserveStatus status, int dailyUsed, int dailyLimit, int weeklyUsed, int weeklyLimit) {
    return new ReserveOutcome(
        false, status, false, dailyUsed, dailyLimit, weeklyUsed, weeklyLimit, 0L);
  }

  private static EntryVerifyOutcome rejectedEntry(
      EntryVerifyStatus status, int dailyUsed, int dailyLimit, int weeklyUsed, int weeklyLimit) {
    return new EntryVerifyOutcome(false, status, false, dailyUsed, dailyLimit, weeklyUsed, weeklyLimit);
  }
}
