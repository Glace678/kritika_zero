// 【模块职责】封装公会解散全量 25 表幂等级联清理与 4 处金库/攻城入账前 game_guild 存活断言防线胶囊。
// 【上游入口与下游输出】供 GuildGovernance.dissolveGuild 与 GuildExpeditionService 入账/攻城退点在单一写事务内调用。
// 【线程模型与不变量】严格复用外层 Connection 或单次 runAtomic 写事务，写前必查 game_guild 存活，解散后 25 张表零残留。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 与 L087_GuildDisbandTreasuryV2RaceTest 验证。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.GuildExpeditionService.CombatSettlementReceipt;
import org.jfzr.pvp.GuildRankStore;
import org.jfzr.pvp.RaidInstanceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 独立事务防线胶囊（L087 V2）：覆盖 25 张公会关联表幂等级联解散与金库/攻城存活校验。
 */
public final class L087_GuildDisbandCascadeV2Guard {
  private static final Logger log = LoggerFactory.getLogger(L087_GuildDisbandCascadeV2Guard.class);

  public static final String ERR_GUILD_DISSOLVED = "GUILD_DISSOLVED";
  public static final String ERR_TREASURY_NON_EMPTY = "GUILD_TREASURY_NON_EMPTY";

  public static final List<String> DOMAIN_GUILD_ID_TABLES = List.of(
      "guild_treasury_dia",
      "guild_dia_distribution",
      "guild_expedition_run",
      "guild_management_authority",
      "guild_siege_bid",
      "guild_siege_stats",
      "guild_siege_member_progress",
      "guild_siege_ban_skill",
      "guild_boss_spawn",
      "guild_boss_member_progress",
      "guild_comp_entry",
      "guild_comp_round",
      "guild_stage_clear_record",
      "guild_member_weekly_war",
      "guild_settlement_idempotency",
      "pvp_guild_siege_entry",
      "pvp_guild_siege_result");

  public static final List<String> BASE_GUILD_ID_TABLES = List.of(
      "guild_member",
      "guild_application",
      "guild_invitation",
      "guild_skill_state",
      "guild_rename_cooldown");

  public static final List<String> ALL_25_GUILD_TABLES = List.of(
      "guild_expedition_contrib",
      "guild_treasury_dia",
      "guild_dia_distribution",
      "guild_expedition_run",
      "guild_management_authority",
      "guild_siege_zone",
      "guild_siege_bid",
      "guild_siege_stats",
      "guild_siege_member_progress",
      "guild_siege_ban_skill",
      "guild_boss_spawn",
      "guild_boss_member_progress",
      "guild_comp_entry",
      "guild_comp_round",
      "guild_stage_clear_record",
      "guild_member_weekly_war",
      "guild_settlement_idempotency",
      "pvp_guild_siege_entry",
      "pvp_guild_siege_result",
      "guild_member",
      "guild_application",
      "guild_invitation",
      "guild_skill_state",
      "guild_rename_cooldown",
      "game_guild");

  private L087_GuildDisbandCascadeV2Guard() {}

  /**
   * 仅清理 GuildGovernance.dissolveGuild 遗漏的 19 张业务表（含非零金库可选拦截），供 1 行接线调用。
   */
  public static long purgeOrphanedGuildTablesCascade(
      Connection conn, long guildId, boolean rejectNonZeroTreasury) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (guildId <= 0L) {
      return 0L;
    }
    long snapshotDia = enforceTreasuryPolicy(conn, guildId, rejectNonZeroTreasury);
    deleteExpeditionContribByGuild(conn, guildId);
    for (String table : DOMAIN_GUILD_ID_TABLES) {
      deleteByColumnIfTableExists(conn, table, "guild_id", guildId);
    }
    deleteByColumnIfTableExists(conn, "guild_siege_zone", "owner_guild_id", guildId);
    deleteByColumnIfTableExists(conn, "p3_guild_xp", "gid", guildId);
    return snapshotDia;
  }

  /**
   * 在单连接单一写事务内幂等级联清理全部 25 张公会关联表（含 6 张基础表与 game_guild）。
   */
  public static long dissolveGuildCascadeAll25(
      Connection conn, long guildId, boolean rejectNonZeroTreasury) throws SQLException {
    long snapshotDia = purgeOrphanedGuildTablesCascade(conn, guildId, rejectNonZeroTreasury);
    for (String table : BASE_GUILD_ID_TABLES) {
      deleteByColumnIfTableExists(conn, table, "guild_id", guildId);
    }
    deleteByColumnIfTableExists(conn, "game_guild", "id", guildId);
    return snapshotDia;
  }

  /**
   * 写前强制校验 game_guild 存活，缺失即抛出 BusinessRejectionException("GUILD_DISSOLVED")。
   */
  public static void requireGuildAlive(Connection conn, long guildId) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (guildId <= 0L || !hasTable(conn, "game_guild")) {
      throw new BusinessRejectionException(ERR_GUILD_DISSOLVED);
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM game_guild WHERE id=? LIMIT 1")) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException(ERR_GUILD_DISSOLVED);
        }
      }
    }
  }

  /**
   * 防线入口 1（连接复用版）：同事务校验公会存活并原子入账 guild_treasury_dia。
   */
  public static long depositGuildTreasuryDiaGuarded(
      Connection conn, int guildId, long amount, long nowMs) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (amount <= 0L) {
      throw new BusinessRejectionException("Invalid treasury deposit");
    }
    requireGuildAlive(conn, guildId);
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    String sql = "INSERT INTO guild_treasury_dia(guild_id,balance,updated_at) VALUES(?,?,?) "
        + "ON CONFLICT(guild_id) DO UPDATE SET balance=balance+excluded.balance, "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setLong(2, amount);
      ps.setLong(3, ts);
      ps.executeUpdate();
    }
    return readTreasuryBalance(conn, guildId);
  }

  /**
   * 防线入口 1（单事务版）：开启单次写事务校验公会存活并入账 guild_treasury_dia。
   */
  public static long depositGuildTreasuryDiaGuarded(
      P12WaveStateDao dao, int guildId, long amount, long nowMs) {
    if (dao == null || amount <= 0L) {
      throw new BusinessRejectionException("Invalid treasury deposit");
    }
    return dao.runAtomic(true, conn -> depositGuildTreasuryDiaGuarded(conn, guildId, amount, nowMs));
  }

  /**
   * 防线入口 2：单事务幂等金库入账，先校验 game_guild 存活再占位 guild_settlement_idempotency。
   */
  public static CombatSettlementReceipt depositTreasuryDiaIdempotentGuarded(
      P12WaveStateDao dao, String settlementId, int guildId, long amount, long nowMs) {
    if (dao == null || settlementId == null || settlementId.isBlank() || amount <= 0L) {
      throw new BusinessRejectionException("Invalid treasury deposit parameters");
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    String scopedId = "TREASURY:" + settlementId.trim();
    return dao.runAtomic(true, conn -> {
      requireGuildAlive(conn, guildId);
      if (!tryClaimSettlementId(conn, scopedId, "GUILD_TREASURY", guildId, 0, ts)) {
        long currentBalance = readTreasuryBalance(conn, guildId);
        return new CombatSettlementReceipt(
            true, true, settlementId, "GUILD_TREASURY", guildId, 0, currentBalance, "DUPLICATE");
      }
      long nextBalance = depositGuildTreasuryDiaGuarded(conn, guildId, amount, ts);
      return new CombatSettlementReceipt(
          true, false, settlementId, "GUILD_TREASURY", guildId, 0, nextBalance, "DEPOSITED");
    });
  }

  /**
   * 防线入口 3：单事务攻城据点结算，写前校验 game_guild 存活，防止幽灵据点占领与钻石黑洞。
   */
  public static CombatSettlementReceipt settleSiegeZoneBattleGuarded(
      P12WaveStateDao dao, String battleId, int guildId, int zoneId, boolean isAttackWin,
      List<Integer> attendeeCharacterIds, long treasuryDiaReward, long memberWarPointDelta,
      long nowMs) {
    if (dao == null || battleId == null || battleId.isBlank() || zoneId <= 0) {
      throw new BusinessRejectionException("Invalid siege settlement parameters");
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    String scopedId = "SIEGE:" + battleId.trim();
    List<Integer> safeAttendees = attendeeCharacterIds == null ? List.of() : attendeeCharacterIds;
    return dao.runAtomic(true, conn -> settleSiegeZoneInTx(
        conn, battleId, scopedId, guildId, zoneId, isAttackWin,
        safeAttendees, treasuryDiaReward, memberWarPointDelta, ts));
  }

  /**
   * 防线入口 4（连接复用版）：同事务校验公会存活后再累加 guild_siege_stats.point。
   */
  public static void creditGuildSiegePointGuarded(Connection conn, int guildId, long delta)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (delta <= 0L) {
      return;
    }
    requireGuildAlive(conn, guildId);
    String sql = "INSERT INTO guild_siege_stats(guild_id,point) VALUES(?,?) "
        + "ON CONFLICT(guild_id) DO UPDATE SET point=point+excluded.point";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setLong(2, delta);
      ps.executeUpdate();
    }
  }

  /**
   * 防线入口 4（单事务版）：单次写事务校验公会存活并累加 guild_siege_stats.point。
   */
  public static void creditGuildSiegePointGuarded(P12WaveStateDao dao, int guildId, long delta) {
    Objects.requireNonNull(dao, "dao");
    if (delta <= 0L) {
      return;
    }
    dao.runAtomic(true, conn -> {
      creditGuildSiegePointGuarded(conn, guildId, delta);
      return null;
    });
  }

  public static boolean hasTable(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static CombatSettlementReceipt settleSiegeZoneInTx(
      Connection conn, String battleId, String scopedId, int guildId, int zoneId,
      boolean isAttackWin, List<Integer> attendees, long treasuryDiaReward,
      long memberWarPointDelta, long ts) throws SQLException {
    requireGuildAlive(conn, guildId);
    if (!tryClaimSettlementId(conn, scopedId, "GUILD_SIEGE", guildId, 0, ts)) {
      return new CombatSettlementReceipt(
          true, true, battleId, "GUILD_SIEGE", guildId, 0, 0L, "DUPLICATE");
    }
    long nowSec = ts / 1000L;
    occupySiegeZoneInTx(conn, guildId, zoneId, isAttackWin, nowSec);
    long recorded = recordAttendeesInTx(conn, guildId, zoneId, attendees, memberWarPointDelta, ts);
    if (treasuryDiaReward > 0L) {
      depositGuildTreasuryDiaGuarded(conn, guildId, treasuryDiaReward, ts);
    }
    return new CombatSettlementReceipt(
        true, false, battleId, "GUILD_SIEGE", guildId, 0, recorded, "OCCUPIED");
  }

  private static long recordAttendeesInTx(
      Connection conn, int guildId, int zoneId, List<Integer> attendees,
      long memberWarPointDelta, long ts) throws SQLException {
    String weekKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(ts));
    long nowSec = ts / 1000L;
    long recorded = 0L;
    for (Integer charId : attendees) {
      if (charId == null || charId <= 0) {
        continue;
      }
      recordSiegeAttendanceInTx(conn, guildId, charId, zoneId, nowSec);
      if (memberWarPointDelta > 0L) {
        GuildRankStore.addMemberWeeklyWarPointAtomic(
            conn, weekKey, guildId, charId, memberWarPointDelta, ts);
      }
      recorded++;
    }
    return recorded;
  }

  private static void occupySiegeZoneInTx(
      Connection conn, int guildId, int zoneId, boolean isAttackWin, long nowSec)
      throws SQLException {
    String zoneSql = "INSERT INTO guild_siege_zone(zone_id,owner_guild_id,occupied_at,state) "
        + "VALUES(?,?,?,'OCCUPIED') ON CONFLICT(zone_id) DO UPDATE SET "
        + "owner_guild_id=excluded.owner_guild_id, occupied_at=excluded.occupied_at, state='OCCUPIED'";
    try (PreparedStatement ps = conn.prepareStatement(zoneSql)) {
      ps.setInt(1, zoneId);
      ps.setInt(2, guildId);
      ps.setLong(3, nowSec);
      ps.executeUpdate();
    }
    String winCol = isAttackWin ? "attack_win_count" : "defence_win_count";
    String statsSql = "INSERT INTO guild_siege_stats(guild_id," + winCol + ") VALUES(?,1) "
        + "ON CONFLICT(guild_id) DO UPDATE SET " + winCol + "=" + winCol + "+1";
    try (PreparedStatement ps = conn.prepareStatement(statsSql)) {
      ps.setInt(1, guildId);
      ps.executeUpdate();
    }
  }

  private static void recordSiegeAttendanceInTx(
      Connection conn, int guildId, int characterId, int zoneId, long nowSec) throws SQLException {
    String entry = zoneId + ":" + nowSec;
    String sql = "INSERT INTO guild_siege_member_progress(guild_id,character_id,attended_zones) "
        + "VALUES(?,?,?) ON CONFLICT(guild_id,character_id) DO UPDATE SET "
        + "attended_zones=CASE WHEN attended_zones='' THEN excluded.attended_zones "
        + "ELSE attended_zones || ',' || excluded.attended_zones END";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      ps.setString(3, entry);
      ps.executeUpdate();
    }
  }

  private static boolean tryClaimSettlementId(
      Connection conn, String scopedId, String type, int guildId, int characterId, long nowMs)
      throws SQLException {
    String sql = "INSERT OR IGNORE INTO guild_settlement_idempotency("
        + "settlement_id,settlement_type,guild_id,character_id,result_json,created_at) "
        + "VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, scopedId);
      ps.setString(2, type);
      ps.setInt(3, guildId);
      ps.setInt(4, characterId);
      ps.setString(5, "OK");
      ps.setLong(6, nowMs);
      return ps.executeUpdate() == 1;
    }
  }

  private static long enforceTreasuryPolicy(
      Connection conn, long guildId, boolean rejectNonZeroTreasury) throws SQLException {
    if (!hasTable(conn, "guild_treasury_dia")) {
      return 0L;
    }
    long balance = readTreasuryBalance(conn, guildId);
    if (balance <= 0L) {
      return 0L;
    }
    if (rejectNonZeroTreasury) {
      throw new BusinessRejectionException(ERR_TREASURY_NON_EMPTY);
    }
    log.info(
        "L087 V2 guild disband treasury snapshot: clearing non-zero balance={} for guildId={}",
        balance,
        guildId);
    return balance;
  }

  private static long readTreasuryBalance(Connection conn, long guildId) throws SQLException {
    if (!hasTable(conn, "guild_treasury_dia")) {
      return 0L;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT balance FROM guild_treasury_dia WHERE guild_id=? LIMIT 1")) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void deleteExpeditionContribByGuild(Connection conn, long guildId)
      throws SQLException {
    if (!hasTable(conn, "guild_expedition_contrib") || !hasTable(conn, "guild_expedition_run")) {
      return;
    }
    String sql = "DELETE FROM guild_expedition_contrib "
        + "WHERE run_id IN (SELECT run_id FROM guild_expedition_run WHERE guild_id=?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      ps.executeUpdate();
    }
  }

  private static void deleteByColumnIfTableExists(
      Connection conn, String table, String column, long guildId) throws SQLException {
    if (!hasTable(conn, table)) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM " + table + " WHERE " + column + "=?")) {
      ps.setLong(1, guildId);
      ps.executeUpdate();
    }
  }
}
