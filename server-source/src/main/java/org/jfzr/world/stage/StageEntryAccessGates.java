// 【模块职责】在副本准入写事务内统一校验团本双表周锁、活跃团本成员资格与账号级活动限次。
// 【上游入口与下游输出】供 StageEntryResourceTxn 与 DungeonEntry 调用；复用 SoloRaidDirector、RaidInstanceService 与 StageEventLimitStore 表契约。
// 【线程模型与不变量】无状态工具类；事务方法仅在调用方 BEGIN IMMEDIATE 写事务内执行，不主动提交或回滚，也不在热路径执行 DDL。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整门禁规则或 SQL 后运行 DungeonEntryEventAndRaidGateRegression 与 PartyRaidDungeonFuzzTest。

package org.jfzr.world.stage;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.pvp.RaidInstanceService;

public final class StageEntryAccessGates {
  private static final String PERIOD_DAILY = "DAILY";
  private static final String PERIOD_WEEKLY = "WEEKLY";
  private static final String TABLE_EVENT_RULE = "g12_account_stage_limit_rule";
  private static final String TABLE_EVENT_USAGE = "g12_account_stage_limit_usage";
  private static final String TABLE_HUNTING_SESSION = "g12_npc_hunting_session";

  private record EventRule(
      String stageKey, int dailyLimit, int weeklyLimit, boolean enabled, int minLevel) {}

  private record ActiveSession(String stageKey, long startedAt) {}

  private StageEntryAccessGates() {}

  public static String resolveRaidRegion(String resourceRoot, String stageId) {
    if (resourceRoot == null || resourceRoot.isBlank() || stageId == null || stageId.isBlank()) {
      return null;
    }
    SoloRaidDirector.Rule rule =
        SoloRaidDirector.catalog(Path.of(resourceRoot)).get(stageId.trim());
    if (rule == null) {
      return null;
    }
    return SoloRaidDirector.normalizeRegionId(rule.region());
  }

  public static boolean hasEventLimitRuleTable(Database db) throws SQLException {
    if (db == null) {
      return false;
    }
    try (Connection conn = db.open()) {
      return TradeModels.tableExists(conn, TABLE_EVENT_RULE);
    }
  }

  static boolean verifyRaidEntry(
      Connection conn, long characterId, long accountId, String raidRegionId, boolean soloMode)
      throws SQLException {
    if (raidRegionId == null || raidRegionId.isBlank()) {
      return true;
    }
    String region = SoloRaidDirector.normalizeRegionId(raidRegionId);
    if (region == null || characterId <= 0L) {
      return false;
    }
    String weekKey = RaidInstanceService.weekKey(Instant.now());
    if (hasMultiWeeklyLock(conn, characterId, region, weekKey)) {
      return false;
    }
    if (hasSoloWeeklyLock(conn, characterId, region, weekKey)) {
      return false;
    }
    if (soloMode) {
      return true;
    }
    long resolvedAccountId = accountId > 0L ? accountId : resolveAccountId(conn, characterId);
    if (resolvedAccountId <= 0L) {
      return false;
    }
    return isMemberOfInProgressRaid(conn, characterId, resolvedAccountId, region);
  }

  static boolean verifyAndConsumeEventLimit(
      Connection conn, long characterId, long accountId, int characterLevel, String stageId)
      throws SQLException {
    if (characterId <= 0L || stageId == null || stageId.isBlank()) {
      return false;
    }
    if (!TradeModels.tableExists(conn, TABLE_EVENT_RULE)) {
      return true;
    }
    EventRule rule = loadEventRule(conn, stageId.trim());
    if (rule == null) {
      return true;
    }
    if (!rule.enabled()) {
      return false;
    }
    long resolvedAccountId = accountId > 0L ? accountId : resolveAccountId(conn, characterId);
    int resolvedLevel =
        characterLevel > 0 ? characterLevel : resolveCharacterLevel(conn, characterId);
    if (resolvedAccountId <= 0L || resolvedLevel < rule.minLevel()) {
      return false;
    }
    return verifyTicketOrConsumeQuota(conn, characterId, resolvedAccountId, rule);
  }

  static long resolveAccountId(Connection conn, long characterId) throws SQLException {
    if (characterId <= 0L || !TradeModels.tableExists(conn, "game_character")) {
      return 0L;
    }
    String sql = "SELECT account_id FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int resolveCharacterLevel(Connection conn, long characterId) throws SQLException {
    if (characterId <= 0L || !TradeModels.tableExists(conn, "game_character")) {
      return 0;
    }
    String sql = "SELECT level FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static boolean verifyTicketOrConsumeQuota(
      Connection conn, long characterId, long accountId, EventRule rule) throws SQLException {
    Instant now = Instant.now();
    long nowMs = now.toEpochMilli();
    String today = StageEventLimitStore.dayKey(now);
    String thisWeek = StageEventLimitStore.weekKey(now);
    boolean hasSessionTable = TradeModels.tableExists(conn, TABLE_HUNTING_SESSION);
    if (hasSessionTable && reuseActiveTicketIfValid(conn, characterId, rule.stageKey(), today, nowMs)) {
      return true;
    }
    if (!TradeModels.tableExists(conn, TABLE_EVENT_USAGE)) {
      return false;
    }
    if (!incrementUsageAtomic(
        conn, accountId, rule.stageKey(), PERIOD_DAILY, today, rule.dailyLimit(), nowMs)) {
      return false;
    }
    if (!incrementUsageAtomic(
        conn, accountId, rule.stageKey(), PERIOD_WEEKLY, thisWeek, rule.weeklyLimit(), nowMs)) {
      return false;
    }
    if (hasSessionTable) {
      openHuntingSession(conn, characterId, rule.stageKey(), nowMs);
    }
    return true;
  }

  private static boolean reuseActiveTicketIfValid(
      Connection conn, long characterId, String canonicalStageKey, String today, long nowMs)
      throws SQLException {
    ActiveSession active = loadActiveSession(conn, characterId);
    if (active == null) {
      return false;
    }
    boolean expired =
        active.startedAt() <= 0L
            || (nowMs - active.startedAt()) >= StageEventLimitStore.HUNTING_SESSION_TTL_MS;
    boolean crossDay =
        active.startedAt() > 0L
            && !today.equals(StageEventLimitStore.dayKey(Instant.ofEpochMilli(active.startedAt())));
    if (expired || crossDay) {
      expireActiveSession(conn, characterId, nowMs);
      return false;
    }
    return canonicalStageKey.equals(active.stageKey());
  }

  private static boolean hasMultiWeeklyLock(
      Connection conn, long characterId, String regionId, String weekKey) throws SQLException {
    if (!TradeModels.tableExists(conn, "raid_weekly_lockout")) {
      return false;
    }
    String sql =
        "SELECT clear_count FROM raid_weekly_lockout "
            + "WHERE character_id = ? AND region_id = ? AND week_key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  private static boolean hasSoloWeeklyLock(
      Connection conn, long characterId, String regionId, String weekKey) throws SQLException {
    if (!TradeModels.tableExists(conn, "p9_solo_raid_weekly_lock")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM p9_solo_raid_weekly_lock "
            + "WHERE character_id = ? AND region_id = ? AND week_key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isMemberOfInProgressRaid(
      Connection conn, long characterId, long accountId, String regionId) throws SQLException {
    if (!TradeModels.tableExists(conn, "raid_instance")
        || !TradeModels.tableExists(conn, "raid_member")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM raid_instance r "
            + "JOIN raid_member m ON m.raid_serial = r.raid_serial "
            + "WHERE r.state = 'IN_PROGRESS' AND r.region_id = ? "
            + "AND m.character_id = ? AND m.account_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, regionId);
      ps.setLong(2, characterId);
      ps.setLong(3, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static EventRule loadEventRule(Connection conn, String stageKey) throws SQLException {
    String sql =
        "SELECT stage_key, daily_limit, weekly_limit, enabled, min_level "
            + "FROM g12_account_stage_limit_rule "
            + "WHERE LOWER(stage_key) = LOWER(?) "
            + "ORDER BY CASE WHEN stage_key = ? THEN 0 ELSE 1 END, stage_key ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageKey);
      ps.setString(2, stageKey);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new EventRule(
            rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4) != 0, rs.getInt(5));
      }
    }
  }

  private static ActiveSession loadActiveSession(Connection conn, long characterId)
      throws SQLException {
    String sql =
        "SELECT stage_key, started_at FROM g12_npc_hunting_session "
            + "WHERE character_id = ? AND state = 'ACTIVE' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new ActiveSession(rs.getString(1), rs.getLong(2)) : null;
      }
    }
  }

  private static void expireActiveSession(Connection conn, long characterId, long nowMs)
      throws SQLException {
    String sql =
        "UPDATE g12_npc_hunting_session SET state = 'EXPIRED', ended_at = ? "
            + "WHERE character_id = ? AND state = 'ACTIVE'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setLong(2, characterId);
      ps.executeUpdate();
    }
  }

  private static boolean incrementUsageAtomic(
      Connection conn,
      long accountId,
      String stageKey,
      String periodType,
      String periodKey,
      int limit,
      long nowMs)
      throws SQLException {
    String sql =
        limit > 0
            ? "INSERT INTO g12_account_stage_limit_usage "
                + "(account_id, stage_key, period_type, period_key, used_count, updated_at) "
                + "VALUES (?, ?, ?, ?, 1, ?) "
                + "ON CONFLICT(account_id, stage_key, period_type, period_key) DO UPDATE SET "
                + "used_count = used_count + 1, updated_at = excluded.updated_at "
                + "WHERE g12_account_stage_limit_usage.used_count < ?"
            : "INSERT INTO g12_account_stage_limit_usage "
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
      if (limit > 0) {
        ps.setInt(6, limit);
      }
      return ps.executeUpdate() == 1;
    }
  }

  private static void openHuntingSession(
      Connection conn, long characterId, String stageKey, long nowMs) throws SQLException {
    String sql =
        "INSERT INTO g12_npc_hunting_session (character_id, stage_key, state, started_at, ended_at) "
            + "VALUES (?, ?, 'ACTIVE', ?, 0) "
            + "ON CONFLICT(character_id) DO UPDATE SET stage_key = excluded.stage_key, "
            + "state = 'ACTIVE', started_at = excluded.started_at, ended_at = 0 "
            + "WHERE g12_npc_hunting_session.state != 'ACTIVE'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, stageKey);
      ps.setLong(3, nowMs);
      ps.executeUpdate();
    }
  }
}
