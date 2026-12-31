// 【模块职责】封装公会解散时 11 张无外键级联业务表的同事务清理与金库入账前公会存活校验。
// 【上游入口与下游输出】供 GuildGovernance.dissolveGuild 与 GuildExpeditionService.depositGuildTreasuryDia 在现有 SQLite 写事务内调用。
// 【线程模型与不变量】严格复用外层传入的 Connection，绝不自开新连接；金库入账前必校验 game_guild 存活，解散清理后 11 张域表零残留。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后需通过 server-source/build.py 与 L087_GuildBankDiaDonationRaceTest 32 线程并发回归验证。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 独立事务防线胶囊（L087）：消除公会解散遗漏 11 张业务表导致的孤儿资产与无主钻石黑洞。
 *
 * <p>本类不修改任何存量业务文件，也不接触 Astra 禁区（Database/Migration/MailService），所有方法均复用调用方写事务连接。
 */
public final class L087_GuildDisbandTreasuryGuard {
  private static final Logger log = LoggerFactory.getLogger(L087_GuildDisbandTreasuryGuard.class);

  public static final String ERR_TREASURY_NON_EMPTY = "GUILD_TREASURY_NON_EMPTY";
  public static final String ERR_GUILD_NOT_FOUND_FOR_TREASURY = "GUILD_NOT_FOUND_FOR_TREASURY";

  private static final List<String> GUILD_ID_SCOPED_TABLES = List.of(
      "guild_treasury_dia",
      "guild_management_authority",
      "guild_expedition_run",
      "guild_boss_spawn",
      "guild_boss_member_progress",
      "guild_siege_bid",
      "guild_siege_stats",
      "guild_siege_member_progress",
      "guild_siege_ban_skill");

  private L087_GuildDisbandTreasuryGuard() {}

  /**
   * 在公会解散写事务内原子校验非零金库策略并清理 11 张无外键级联的公会资产与玩法表。
   *
   * @param conn 调用方已开启写事务的 SQLite 连接（不得为空，本方法不关闭连接）
   * @param guildId 目标公会主键 ID（game_guild.id）
   * @param rejectNonZeroTreasury 为 true 且金库余额 > 0 时抛出 BusinessRejectionException 阻断解散；为 false 时记录快照后清理
   * @throws SQLException 底层 SQLite 查询或删除异常
   */
  public static void purgeOrphanedGuildDomainTables(
      Connection conn, long guildId, boolean rejectNonZeroTreasury) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (guildId <= 0L) {
      return;
    }
    enforceTreasuryPolicyBeforePurge(conn, guildId, rejectNonZeroTreasury);
    deleteExpeditionContribByGuild(conn, guildId);
    for (String table : GUILD_ID_SCOPED_TABLES) {
      deleteByColumnIfTableExists(conn, table, "guild_id", guildId);
    }
    deleteByColumnIfTableExists(conn, "guild_siege_zone", "owner_guild_id", guildId);
  }

  /**
   * 在金库钻石入账写事务内、执行 INSERT/ON CONFLICT 前校验目标公会是否仍存活于 game_guild。
   *
   * @param conn 调用方已开启写事务的 SQLite 连接（不得为空，本方法不关闭连接）
   * @param guildId 目标公会主键 ID（game_guild.id）
   * @throws SQLException 底层 SQLite 查询异常
   */
  public static void requireActiveGuildForTreasuryDeposit(Connection conn, int guildId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (guildId <= 0 || !GuildDao.hasTable(conn, "game_guild")) {
      throw new BusinessRejectionException(ERR_GUILD_NOT_FOUND_FOR_TREASURY);
    }
    String sql = "SELECT 1 FROM game_guild WHERE id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException(ERR_GUILD_NOT_FOUND_FOR_TREASURY);
        }
      }
    }
  }

  private static void enforceTreasuryPolicyBeforePurge(
      Connection conn, long guildId, boolean rejectNonZeroTreasury) throws SQLException {
    if (!GuildDao.hasTable(conn, "guild_treasury_dia")) {
      return;
    }
    long balance = readTreasuryBalance(conn, guildId);
    if (balance <= 0L) {
      return;
    }
    if (rejectNonZeroTreasury) {
      throw new BusinessRejectionException(ERR_TREASURY_NON_EMPTY);
    }
    log.info(
        "L087 guild disband treasury snapshot: clearing non-zero balance={} for guildId={}",
        balance,
        guildId);
  }

  private static long readTreasuryBalance(Connection conn, long guildId) throws SQLException {
    String sql = "SELECT balance FROM guild_treasury_dia WHERE guild_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void deleteExpeditionContribByGuild(Connection conn, long guildId)
      throws SQLException {
    if (!GuildDao.hasTable(conn, "guild_expedition_contrib")
        || !GuildDao.hasTable(conn, "guild_expedition_run")) {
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
    if (!GuildDao.hasTable(conn, table)) {
      return;
    }
    String sql = "DELETE FROM " + table + " WHERE " + column + "=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      ps.executeUpdate();
    }
  }
}
