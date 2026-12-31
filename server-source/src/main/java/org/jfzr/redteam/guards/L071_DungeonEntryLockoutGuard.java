// 【模块职责】在单 SQLite 写事务内统一校验团本双表周锁、开团成员资格、门票扣减与活动本账号级日/周限次。
// 【上游入口与下游输出】供 StageEntryResourceTxn.execute 事务内直接挂载；复用连接读写团本锁、背包与 g12 限次表。
// 【线程模型与不变量】无状态守卫；调用方已持有 BEGIN IMMEDIATE 写事务，本类不提交/回滚，任一拒绝均不遗留半扣减。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动校验顺序、表名或 SQL 条件后运行 org.jfzr.redteam.PartyRaidDungeonFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.pvp.RaidInstanceService;

public final class L071_DungeonEntryLockoutGuard {
  private static final String PERIOD_DAILY = "DAILY";
  private static final String PERIOD_WEEKLY = "WEEKLY";

  public static final String REASON_ALLOWED = "ALLOWED";
  public static final String REASON_NO_EVENT_RULE = "NO_EVENT_RULE";
  public static final String REASON_INVALID_ARGS = "INVALID_ARGS";
  public static final String REASON_INVALID_WEEK_KEY = "INVALID_WEEK_KEY";
  public static final String REASON_WEEKLY_LOCKED_MULTI = "WEEKLY_LOCKED_MULTI";
  public static final String REASON_WEEKLY_LOCKED_SOLO = "WEEKLY_LOCKED_SOLO";
  public static final String REASON_RAID_NOT_IN_PROGRESS = "RAID_INSTANCE_NOT_IN_PROGRESS";
  public static final String REASON_INSUFFICIENT_TICKET = "INSUFFICIENT_TICKET";
  public static final String REASON_TICKET_CONFLICT = "TICKET_DEDUCT_CONFLICT";
  public static final String REASON_EVENT_RULE_DISABLED = "EVENT_RULE_DISABLED";
  public static final String REASON_LEVEL_TOO_LOW = "LEVEL_TOO_LOW";
  public static final String REASON_USAGE_TABLE_MISSING = "USAGE_TABLE_MISSING";
  public static final String REASON_DAILY_LIMIT_REACHED = "EVENT_DAILY_LIMIT_REACHED";
  public static final String REASON_WEEKLY_LIMIT_REACHED = "EVENT_WEEKLY_LIMIT_REACHED";

  private L071_DungeonEntryLockoutGuard() {}

  public record Decision(
      boolean allowed,
      String reason,
      int consumedTickets,
      int dailyUsed,
      int weeklyUsed) {
    public static Decision allowRaid(int consumedTickets) {
      return new Decision(true, REASON_ALLOWED, consumedTickets, 0, 0);
    }

    public static Decision allowEvent(int dailyUsed, int weeklyUsed) {
      return new Decision(true, REASON_ALLOWED, 0, dailyUsed, weeklyUsed);
    }

    public static Decision allowNoEventRule() {
      return new Decision(true, REASON_NO_EVENT_RULE, 0, 0, 0);
    }

    public static Decision reject(String reason) {
      return new Decision(false, reason, 0, 0, 0);
    }

    public static Decision rejectEvent(String reason, int dailyUsed, int weeklyUsed) {
      return new Decision(false, reason, 0, dailyUsed, weeklyUsed);
    }
  }

  private record EventRule(int dailyLimit, int weeklyLimit, boolean enabled, int minLevel) {}

  public static Decision authorizeRaidStageEntry(
      Connection conn,
      int charId,
      long accountId,
      String stageId,
      String regionId,
      boolean soloMode,
      int requiredTicketItemId,
      int requiredTicketCount)
      throws SQLException {
    String weekKey = RaidInstanceService.weekKey(Instant.now());
    return authorizeRaidStageEntry(
        conn,
        charId,
        accountId,
        stageId,
        regionId,
        soloMode,
        requiredTicketItemId,
        requiredTicketCount,
        weekKey);
  }

  public static Decision authorizeRaidStageEntry(
      Connection conn,
      int charId,
      long accountId,
      String stageId,
      String regionId,
      boolean soloMode,
      int requiredTicketItemId,
      int requiredTicketCount,
      String weekKey)
      throws SQLException {
    if (conn == null
        || charId <= 0
        || accountId <= 0L
        || isBlank(stageId)
        || isBlank(regionId)
        || requiredTicketCount < 0
        || (requiredTicketCount > 0 && requiredTicketItemId <= 0)) {
      return Decision.reject(REASON_INVALID_ARGS);
    }
    String normalizedRegion = regionId.trim();
    String normalizedWeek = SoloRaidDirector.normalizeWeekKey(weekKey);
    if (normalizedWeek == null) {
      return Decision.reject(REASON_INVALID_WEEK_KEY);
    }
    if (hasMultiWeeklyLock(conn, charId, normalizedRegion, normalizedWeek)) {
      return Decision.reject(REASON_WEEKLY_LOCKED_MULTI);
    }
    if (hasSoloWeeklyLock(conn, charId, normalizedRegion, normalizedWeek)) {
      return Decision.reject(REASON_WEEKLY_LOCKED_SOLO);
    }
    if (!soloMode && !isMemberOfInProgressRaid(conn, charId, accountId, normalizedRegion)) {
      return Decision.reject(REASON_RAID_NOT_IN_PROGRESS);
    }
    if (requiredTicketCount == 0) {
      return Decision.allowRaid(0);
    }
    return consumeRaidTickets(conn, charId, requiredTicketItemId, requiredTicketCount);
  }

  public static Decision authorizeAndConsumeEventStageLimit(
      Connection conn, long accountId, int charLevel, String stageId, long nowMillis)
      throws SQLException {
    if (conn == null || accountId <= 0L || charLevel < 1 || isBlank(stageId) || nowMillis <= 0L) {
      return Decision.reject(REASON_INVALID_ARGS);
    }
    String stageKey = stageId.trim();
    if (!TradeModels.tableExists(conn, "g12_account_stage_limit_rule")) {
      return Decision.allowNoEventRule();
    }
    EventRule rule = loadEventRule(conn, stageKey);
    if (rule == null) {
      return Decision.allowNoEventRule();
    }
    if (!rule.enabled()) {
      return Decision.reject(REASON_EVENT_RULE_DISABLED);
    }
    if (charLevel < rule.minLevel()) {
      return Decision.reject(REASON_LEVEL_TOO_LOW);
    }
    if (!TradeModels.tableExists(conn, "g12_account_stage_limit_usage")) {
      return Decision.reject(REASON_USAGE_TABLE_MISSING);
    }
    return consumeEventLimitQuota(conn, accountId, stageKey, rule, nowMillis);
  }

  private static Decision consumeEventLimitQuota(
      Connection conn, long accountId, String stageKey, EventRule rule, long nowMillis)
      throws SQLException {
    Instant now = Instant.ofEpochMilli(nowMillis);
    String dayKey = StageEventLimitStore.dayKey(now);
    String weekKey = StageEventLimitStore.weekKey(now);
    int dailyUsed = queryEventUsage(conn, accountId, stageKey, PERIOD_DAILY, dayKey);
    int weeklyUsed = queryEventUsage(conn, accountId, stageKey, PERIOD_WEEKLY, weekKey);
    if (rule.dailyLimit() > 0 && dailyUsed >= rule.dailyLimit()) {
      return Decision.rejectEvent(REASON_DAILY_LIMIT_REACHED, dailyUsed, weeklyUsed);
    }
    if (rule.weeklyLimit() > 0 && weeklyUsed >= rule.weeklyLimit()) {
      return Decision.rejectEvent(REASON_WEEKLY_LIMIT_REACHED, dailyUsed, weeklyUsed);
    }
    if (!incrementEventUsageAtomic(
        conn, accountId, stageKey, PERIOD_DAILY, dayKey, rule.dailyLimit(), nowMillis)) {
      return Decision.rejectEvent(REASON_DAILY_LIMIT_REACHED, dailyUsed, weeklyUsed);
    }
    if (!incrementEventUsageAtomic(
        conn, accountId, stageKey, PERIOD_WEEKLY, weekKey, rule.weeklyLimit(), nowMillis)) {
      return Decision.rejectEvent(REASON_WEEKLY_LIMIT_REACHED, dailyUsed, weeklyUsed);
    }
    return Decision.allowEvent(dailyUsed + 1, weeklyUsed + 1);
  }

  private static boolean hasMultiWeeklyLock(
      Connection conn, int charId, String regionId, String weekKey) throws SQLException {
    if (!TradeModels.tableExists(conn, "raid_weekly_lockout")) {
      return false;
    }
    String sql =
        "SELECT clear_count FROM raid_weekly_lockout "
            + "WHERE character_id=? AND region_id=? AND week_key=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  private static boolean hasSoloWeeklyLock(
      Connection conn, int charId, String regionId, String weekKey) throws SQLException {
    if (!TradeModels.tableExists(conn, "p9_solo_raid_weekly_lock")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM p9_solo_raid_weekly_lock "
            + "WHERE character_id=? AND region_id=? AND week_key=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isMemberOfInProgressRaid(
      Connection conn, int charId, long accountId, String regionId) throws SQLException {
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
      ps.setInt(2, charId);
      ps.setLong(3, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Decision consumeRaidTickets(
      Connection conn, int charId, int ticketItemId, int requiredCount) throws SQLException {
    if (!TradeModels.tableExists(conn, "character_inventory")) {
      return Decision.reject(REASON_INSUFFICIENT_TICKET);
    }
    List<long[]> slots = queryTicketSlots(conn, charId, ticketItemId);
    long available = 0L;
    for (long[] slot : slots) {
      available += slot[1];
    }
    if (available < requiredCount) {
      return Decision.reject(REASON_INSUFFICIENT_TICKET);
    }
    if (!deductTicketSlots(conn, charId, slots, requiredCount)) {
      return Decision.reject(REASON_TICKET_CONFLICT);
    }
    return Decision.allowRaid(requiredCount);
  }

  private static List<long[]> queryTicketSlots(Connection conn, int charId, int ticketItemId)
      throws SQLException {
    boolean hasRowId = TradeModels.columnExists(conn, "character_inventory", "item_row_id");
    String sql =
        hasRowId
            ? "SELECT id, stack_count FROM character_inventory "
                + "WHERE character_id=? AND (item_id=? OR item_row_id=?) "
                + "AND equipped=0 AND stack_count>0 ORDER BY id ASC"
            : "SELECT id, stack_count FROM character_inventory "
                + "WHERE character_id=? AND item_id=? "
                + "AND equipped=0 AND stack_count>0 ORDER BY id ASC";
    List<long[]> slots = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, String.valueOf(ticketItemId));
      if (hasRowId) {
        ps.setInt(3, ticketItemId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          slots.add(new long[] {rs.getLong(1), rs.getLong(2)});
        }
      }
    }
    return slots;
  }

  private static boolean deductTicketSlots(
      Connection conn, int charId, List<long[]> slots, int requiredCount) throws SQLException {
    int remaining = requiredCount;
    for (long[] slot : slots) {
      if (remaining <= 0) {
        break;
      }
      int take = (int) Math.min(slot[1], remaining);
      boolean updated =
          take == slot[1]
              ? deleteInventorySlot(conn, slot[0], charId, take)
              : decrementInventorySlot(conn, slot[0], charId, take);
      if (!updated) {
        return false;
      }
      remaining -= take;
    }
    return remaining == 0;
  }

  private static boolean deleteInventorySlot(
      Connection conn, long slotId, int charId, int expectedStack) throws SQLException {
    String sql =
        "DELETE FROM character_inventory "
            + "WHERE id=? AND character_id=? AND equipped=0 AND stack_count=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, slotId);
      ps.setInt(2, charId);
      ps.setInt(3, expectedStack);
      return ps.executeUpdate() == 1;
    }
  }

  private static boolean decrementInventorySlot(
      Connection conn, long slotId, int charId, int take) throws SQLException {
    String sql =
        "UPDATE character_inventory SET stack_count=stack_count-? "
            + "WHERE id=? AND character_id=? AND equipped=0 AND stack_count>=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, take);
      ps.setLong(2, slotId);
      ps.setInt(3, charId);
      ps.setInt(4, take);
      return ps.executeUpdate() == 1;
    }
  }

  private static EventRule loadEventRule(Connection conn, String stageKey) throws SQLException {
    String sql =
        "SELECT daily_limit, weekly_limit, enabled, min_level "
            + "FROM g12_account_stage_limit_rule WHERE stage_key=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageKey);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new EventRule(rs.getInt(1), rs.getInt(2), rs.getInt(3) != 0, rs.getInt(4));
      }
    }
  }

  private static int queryEventUsage(
      Connection conn, long accountId, String stageKey, String periodType, String periodKey)
      throws SQLException {
    String sql =
        "SELECT used_count FROM g12_account_stage_limit_usage "
            + "WHERE account_id=? AND stage_key=? AND period_type=? AND period_key=? LIMIT 1";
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

  private static boolean incrementEventUsageAtomic(
      Connection conn,
      long accountId,
      String stageKey,
      String periodType,
      String periodKey,
      int limit,
      long nowMillis)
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
      ps.setLong(5, nowMillis);
      if (limit > 0) {
        ps.setInt(6, limit);
      }
      return ps.executeUpdate() == 1;
    }
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
