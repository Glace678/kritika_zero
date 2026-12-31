// 【模块职责】提供攻城当期参战与领地占领归属校验、公会 Boss 出刀门槛与跨公会周锁幂等守卫。
// 【上游入口与下游输出】供 GuildExpeditionService 写事务内调用；读写 guild_siege_zone、guild_boss_member_progress 与 guild_boss_reward_claim_lock。
// 【线程模型与不变量】无状态静态工具，完全复用调用方 SQLite 写事务 Connection；拒绝时抛 BusinessRejectionException 触发原子回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整周期键或锁表结构后执行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.GuildWarBankFuzzTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.RaidInstanceService;

/**
 * Zero-conflict L072 reward replay guard capsule for Guild Siege and Guild Boss payouts.
 *
 * <p>All methods are stateless and operate directly on the caller's active SQLite write
 * transaction {@link Connection}. Rejections throw {@link BusinessRejectionException} so
 * {@code P12WaveStateDao.runAtomic} rolls back the surrounding transaction cleanly.
 */
public final class L072_RewardReplayGuard {
  private static final String BOSS_CLAIM_LOCK_DDL =
      "CREATE TABLE IF NOT EXISTS guild_boss_reward_claim_lock ("
          + "character_id INTEGER NOT NULL, "
          + "stage_level INTEGER NOT NULL, "
          + "week_key TEXT NOT NULL, "
          + "guild_id INTEGER NOT NULL, "
          + "claimed_at INTEGER NOT NULL, "
          + "PRIMARY KEY(character_id, stage_level, week_key))";

  private L072_RewardReplayGuard() {}

  /**
   * Verifies that the player attended {@code zoneId} during {@code currentCycleKey} and that
   * {@code guildId} currently owns and occupies {@code zoneId} in {@code guild_siege_zone}.
   */
  public static void verifySiegeRewardEligibility(
      Connection conn,
      int guildId,
      int zoneId,
      String attendedZones,
      String currentCycleKey,
      long nowSec)
      throws SQLException {
    if (conn == null
        || guildId <= 0
        || zoneId <= 0
        || nowSec <= 0L
        || currentCycleKey == null
        || currentCycleKey.isBlank()) {
      throw new BusinessRejectionException("NOT_ATTENDED");
    }
    if (!hasCurrentCycleAttendance(attendedZones, zoneId, currentCycleKey)) {
      throw new BusinessRejectionException("NOT_ATTENDED");
    }
    verifyZoneOwnership(conn, guildId, zoneId);
  }

  /**
   * Enforces {@code boss_point > 0} participation in {@code guildId} and acquires the
   * cross-guild weekly claim lock for {@code (characterId, stageLevel, weekKey)}.
   */
  public static void acquireCrossGuildBossClaimLock(
      Connection conn, int guildId, int characterId, int stageLevel, long nowMs)
      throws SQLException {
    acquireCrossGuildBossClaimLock(conn, guildId, characterId, stageLevel, nowMs, true);
  }

  /**
   * Acquires the cross-guild weekly claim lock for {@code (characterId, stageLevel, weekKey)},
   * optionally enforcing {@code boss_point > 0} participation when {@code requireParticipation}
   * is enabled.
   */
  public static void acquireCrossGuildBossClaimLock(
      Connection conn,
      int guildId,
      int characterId,
      int stageLevel,
      long nowMs,
      boolean requireParticipation)
      throws SQLException {
    if (conn == null || guildId <= 0 || characterId <= 0 || stageLevel <= 0 || nowMs <= 0L) {
      throw new BusinessRejectionException("INVALID_BOSS_CLAIM_REQUEST");
    }
    if (requireParticipation) {
      verifyBossParticipation(conn, guildId, characterId);
    }
    ensureBossClaimLockTable(conn);
    String weekKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(nowMs));
    String lockSql =
        "INSERT OR IGNORE INTO guild_boss_reward_claim_lock("
            + "character_id, stage_level, week_key, guild_id, claimed_at) VALUES(?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(lockSql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, stageLevel);
      ps.setString(3, weekKey);
      ps.setInt(4, guildId);
      ps.setLong(5, nowMs);
      if (ps.executeUpdate() == 0) {
        throw new BusinessRejectionException("ALREADY_CLAIMED_THIS_WEEK");
      }
    }
  }

  private static boolean hasCurrentCycleAttendance(
      String attendedZones, int targetZoneId, String currentCycleKey) {
    if (attendedZones == null || attendedZones.isBlank()) {
      return false;
    }
    for (String token : attendedZones.split(",")) {
      if (matchesCurrentCycleToken(token.trim(), targetZoneId, currentCycleKey)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesCurrentCycleToken(
      String trimmed, int targetZoneId, String currentCycleKey) {
    int colon = trimmed.indexOf(':');
    if (colon <= 0 || colon >= trimmed.length() - 1 || trimmed.indexOf(':', colon + 1) >= 0) {
      return false;
    }
    long parsedZoneId = parsePositiveLong(trimmed.substring(0, colon).trim());
    long attendedSec = parsePositiveLong(trimmed.substring(colon + 1).trim());
    if (parsedZoneId != targetZoneId || attendedSec <= 0L) {
      return false;
    }
    String attendedCycle = RaidInstanceService.weekKey(Instant.ofEpochSecond(attendedSec));
    return currentCycleKey.equals(attendedCycle);
  }

  private static long parsePositiveLong(String raw) {
    if (raw.isEmpty()) {
      return -1L;
    }
    for (int i = 0; i < raw.length(); i++) {
      if (!Character.isDigit(raw.charAt(i))) {
        return -1L;
      }
    }
    try {
      long value = Long.parseLong(raw);
      return value > 0L ? value : -1L;
    } catch (NumberFormatException overflow) {
      return -1L;
    }
  }

  private static void verifyZoneOwnership(Connection conn, int guildId, int zoneId)
      throws SQLException {
    if (!hasTable(conn, "guild_siege_zone")) {
      throw new BusinessRejectionException("NOT_ATTENDED");
    }
    String sql = "SELECT owner_guild_id, state FROM guild_siege_zone WHERE zone_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, zoneId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("NOT_ATTENDED");
        }
        int ownerGuildId = rs.getInt(1);
        String state = rs.getString(2);
        if (ownerGuildId != guildId || !"OCCUPIED".equals(state)) {
          throw new BusinessRejectionException("NOT_ATTENDED");
        }
      }
    }
  }

  private static void verifyBossParticipation(Connection conn, int guildId, int characterId)
      throws SQLException {
    if (!hasTable(conn, "guild_boss_member_progress")) {
      throw new BusinessRejectionException("NO_BOSS_PARTICIPATION");
    }
    String sql =
        "SELECT boss_point FROM guild_boss_member_progress WHERE guild_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || rs.getLong(1) <= 0L) {
          throw new BusinessRejectionException("NO_BOSS_PARTICIPATION");
        }
      }
    }
  }

  private static void ensureBossClaimLockTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(BOSS_CLAIM_LOCK_DDL);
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
