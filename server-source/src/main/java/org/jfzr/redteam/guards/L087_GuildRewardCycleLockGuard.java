// 【模块职责】Loop L087 独立跨会领奖周期锁与攻城占领校验防线胶囊，阻断同周跳槽双领公会 Boss 奖励与攻城跨周期/未占领白嫖。
// 【上游入口与下游输出】供 GuildExpeditionService.handleRewardGuildBoss / handleReceiveSiegeReward / recordSiegeAttendance 在写事务内调用，复用调用方 Connection。
// 【线程模型与不变量】依赖调用方 SQLite 写事务（BEGIN IMMEDIATE / WAL 单写）保证原子性；通过 CREATE TABLE IF NOT EXISTS 懒建表，不修改存量迁移或 Database.java。
// 【安全修改指南（供人类与轻量 AI 阅读）】周期键必须与 GuildExpeditionService.siegeCycleKey / RaidInstanceService.weekKey 保持一致；修改后运行 L087_GuildBossAndSiegeRewardRaceTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.GuildExpeditionService;

/**
 * Independent defense capsule for Loop L087:
 * <ul>
 *   <li>Cross-guild character-level weekly claim lock for Guild Boss rewards ({@code 0x8C54}).</li>
 *   <li>Cycle-scoped siege attendance tracking and {@code guild_siege_zone} occupation/ownership
 *       verification for Guild Siege rewards ({@code 0x021F}).</li>
 * </ul>
 */
public final class L087_GuildRewardCycleLockGuard {
  public static final String REJECT_ZONE_NOT_OCCUPIED_OR_NOT_ATTENDED =
      "ZONE_NOT_OCCUPIED_OR_NOT_ATTENDED_IN_CYCLE";

  private static final String DDL_BOSS_REWARD_CLAIM_LOCK =
      "CREATE TABLE IF NOT EXISTS guild_boss_reward_claim_lock ("
          + "character_id INTEGER NOT NULL, "
          + "stage_level INTEGER NOT NULL, "
          + "week_key TEXT NOT NULL, "
          + "guild_id INTEGER NOT NULL, "
          + "claimed_at INTEGER NOT NULL, "
          + "PRIMARY KEY (character_id, stage_level, week_key))";

  private static final String DDL_SIEGE_CYCLE_ATTENDANCE =
      "CREATE TABLE IF NOT EXISTS guild_siege_cycle_attendance ("
          + "cycle_key TEXT NOT NULL, "
          + "guild_id INTEGER NOT NULL, "
          + "character_id INTEGER NOT NULL, "
          + "zone_id INTEGER NOT NULL, "
          + "attended_at INTEGER NOT NULL, "
          + "PRIMARY KEY (cycle_key, guild_id, character_id, zone_id))";

  private L087_GuildRewardCycleLockGuard() {}

  /**
   * Computes the canonical UTC ISO week/cycle key consistent with {@link GuildExpeditionService}.
   */
  public static String cycleKey(long nowMs) {
    return GuildExpeditionService.siegeCycleKey(nowMs);
  }

  /**
   * Lazily ensures both L087 guard tables exist on the caller's write connection.
   */
  public static void ensureSchema(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    try (Statement st = conn.createStatement()) {
      st.execute(DDL_BOSS_REWARD_CLAIM_LOCK);
      st.execute(DDL_SIEGE_CYCLE_ATTENDANCE);
    }
  }

  /**
   * Attempts to acquire the cross-guild weekly reward lock for {@code (characterId, stageLevel, weekKey)}.
   *
   * <p>Must be called inside the caller's write transaction BEFORE updating
   * {@code guild_boss_member_progress} or crediting currency so a rejection leaves no partial state.
   *
   * @return {@code true} if the lock was acquired for this cycle; {@code false} if the character
   *         has already claimed this stage reward in any guild during {@code weekKey}.
   */
  public static boolean acquireCrossGuildBossRewardLock(
      Connection conn, int characterId, int stageLevel, String weekKey, int guildId, long nowMs)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (characterId <= 0 || stageLevel <= 0 || guildId <= 0 || weekKey == null || weekKey.isBlank()) {
      return false;
    }
    try (Statement st = conn.createStatement()) {
      st.execute(DDL_BOSS_REWARD_CLAIM_LOCK);
    }
    String sql = "INSERT OR IGNORE INTO guild_boss_reward_claim_lock("
        + "character_id, stage_level, week_key, guild_id, claimed_at) VALUES (?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, stageLevel);
      ps.setString(3, weekKey);
      ps.setInt(4, guildId);
      ps.setLong(5, nowMs);
      return ps.executeUpdate() == 1;
    }
  }

  /**
   * Records cycle-scoped siege attendance for {@code (cycleKey, guildId, characterId, zoneId)}
   * so historical {@code attended_zones} values cannot be reused across cycles.
   */
  public static void recordSiegeCycleAttendance(
      Connection conn, String cycleKey, int guildId, int characterId, int zoneId, long nowSec)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (cycleKey == null || cycleKey.isBlank() || guildId <= 0 || characterId <= 0 || zoneId <= 0) {
      throw new BusinessRejectionException("INVALID_SIEGE_ATTENDANCE");
    }
    try (Statement st = conn.createStatement()) {
      st.execute(DDL_SIEGE_CYCLE_ATTENDANCE);
    }
    String sql = "INSERT OR IGNORE INTO guild_siege_cycle_attendance("
        + "cycle_key, guild_id, character_id, zone_id, attended_at) VALUES (?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, cycleKey);
      ps.setInt(2, guildId);
      ps.setInt(3, characterId);
      ps.setInt(4, zoneId);
      ps.setLong(5, nowSec);
      ps.executeUpdate();
    }
  }

  /**
   * Verifies within the caller's write transaction that:
   * <ol>
   *   <li>{@code guild_siege_zone} has {@code zone_id=? AND owner_guild_id=? AND state='OCCUPIED'}</li>
   *   <li>{@code guild_siege_cycle_attendance} has a record for {@code (cycleKey, guildId, characterId, zoneId)}</li>
   * </ol>
   * Throws {@link BusinessRejectionException} with message
   * {@code ZONE_NOT_OCCUPIED_OR_NOT_ATTENDED_IN_CYCLE} if either condition is not satisfied.
   */
  public static void requireSiegeZoneOccupiedAndCycleAttended(
      Connection conn, int guildId, int characterId, int zoneId, String cycleKey)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (guildId <= 0 || characterId <= 0 || zoneId <= 0 || cycleKey == null || cycleKey.isBlank()) {
      throw new BusinessRejectionException(REJECT_ZONE_NOT_OCCUPIED_OR_NOT_ATTENDED);
    }
    if (!hasTable(conn, "guild_siege_zone")) {
      throw new BusinessRejectionException(REJECT_ZONE_NOT_OCCUPIED_OR_NOT_ATTENDED);
    }
    String zoneSql = "SELECT 1 FROM guild_siege_zone "
        + "WHERE zone_id=? AND owner_guild_id=? AND state='OCCUPIED'";
    try (PreparedStatement ps = conn.prepareStatement(zoneSql)) {
      ps.setInt(1, zoneId);
      ps.setInt(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException(REJECT_ZONE_NOT_OCCUPIED_OR_NOT_ATTENDED);
        }
      }
    }
    if (!hasTable(conn, "guild_siege_cycle_attendance")) {
      throw new BusinessRejectionException(REJECT_ZONE_NOT_OCCUPIED_OR_NOT_ATTENDED);
    }
    String attendSql = "SELECT 1 FROM guild_siege_cycle_attendance "
        + "WHERE cycle_key=? AND guild_id=? AND character_id=? AND zone_id=?";
    try (PreparedStatement ps = conn.prepareStatement(attendSql)) {
      ps.setString(1, cycleKey);
      ps.setInt(2, guildId);
      ps.setInt(3, characterId);
      ps.setInt(4, zoneId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException(REJECT_ZONE_NOT_OCCUPIED_OR_NOT_ATTENDED);
        }
      }
    }
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
