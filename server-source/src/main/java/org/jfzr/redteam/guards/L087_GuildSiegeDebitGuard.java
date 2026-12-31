// 【模块职责】封装公会攻城捐献货币与攻城据点竞价差额的单条条件原子扣款防线胶囊。
// 【上游入口与下游输出】供 GuildExpeditionService 在现有 runAtomic 写事务内复用 Connection 调用，失败抛 BusinessRejectionException 回滚。
// 【线程模型与不变量】无状态纯静态工具；严禁先查后改，仅执行 WHERE balance >= ? 单条条件 UPDATE，保证零负余额与经济守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改扣款 SQL 或货币账本后运行 L087_GuildSiegeDebitRaceTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

/**
 * Atomic SQLite debit guard capsule for guild siege point donations and siege zone bids.
 *
 * <p>Callers must invoke these methods inside an active write transaction (e.g. {@code
 * P12WaveStateDao.runAtomic(true, conn -> ...)}). Each method issues a single conditional {@code
 * UPDATE ... WHERE balance >= ?} statement and immediately throws {@link
 * BusinessRejectionException} if {@code executeUpdate() != 1}, rolling back the enclosing
 * transaction without leaving partial ledger writes.
 */
public final class L087_GuildSiegeDebitGuard {
  public static final String ERR_INSUFFICIENT_DONATE_CURRENCY = "INSUFFICIENT_DONATE_CURRENCY";
  public static final String ERR_INSUFFICIENT_SIEGE_POINT = "INSUFFICIENT_SIEGE_POINT";
  public static final String ERR_BID_TOO_LOW = "BID_TOO_LOW";

  private static final String SQL_DEBIT_GOLD =
      "UPDATE game_character SET gold = gold - ? WHERE id = ? AND gold >= ?";
  private static final String SQL_DEBIT_DIA =
      "UPDATE game_character SET dia = dia - ? WHERE id = ? AND dia >= ?";
  private static final String SQL_DEBIT_SIEGE_COIN =
      "UPDATE guild_siege_member_progress SET siege_coin = siege_coin - ? "
          + "WHERE character_id = ? AND siege_coin >= ?";
  private static final String SQL_DEBIT_GUILD_SIEGE_POINT =
      "UPDATE guild_siege_stats SET point = point - ? WHERE guild_id = ? AND point >= ?";

  /** Currency ledger selected for {@code OP_GUILD_DONATE_SIEGE_POINT} (0xC7BD). */
  public enum DonateCurrency {
    GOLD,
    DIA,
    SIEGE_COIN
  }

  private L087_GuildSiegeDebitGuard() {}

  /**
   * Atomically debits the player's configured currency ledger inside the caller's write
   * transaction before crediting guild siege points and weekly contribution.
   *
   * @throws BusinessRejectionException with {@value #ERR_INSUFFICIENT_DONATE_CURRENCY} when {@code
   *     amount <= 0}, {@code characterId <= 0}, the ledger row is missing, or balance is
   *     insufficient.
   */
  public static void debitPlayerCurrencyForSiegeDonate(
      Connection conn, int characterId, long amount, DonateCurrency currency) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    Objects.requireNonNull(currency, "currency");
    if (characterId <= 0 || amount <= 0L) {
      throw new BusinessRejectionException(ERR_INSUFFICIENT_DONATE_CURRENCY);
    }
    String sql = switch (currency) {
      case GOLD -> SQL_DEBIT_GOLD;
      case DIA -> SQL_DEBIT_DIA;
      case SIEGE_COIN -> SQL_DEBIT_SIEGE_COIN;
    };
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, amount);
      ps.setInt(2, characterId);
      ps.setLong(3, amount);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException(ERR_INSUFFICIENT_DONATE_CURRENCY);
      }
    }
  }

  /**
   * Atomically debits the incremental bid delta ({@code newBid - prevBid}) from {@code
   * guild_siege_stats.point} inside the caller's write transaction before persisting {@code
   * guild_siege_bid}.
   *
   * @throws BusinessRejectionException with {@value #ERR_BID_TOO_LOW} if {@code prevBid < 0} or
   *     {@code newBid <= prevBid}, or {@value #ERR_INSUFFICIENT_SIEGE_POINT} if {@code guildId <=
   *     0}, the guild stats row is missing, or {@code guild_siege_stats.point < delta}.
   */
  public static void debitGuildSiegePointForBidDelta(
      Connection conn, int guildId, long prevBid, long newBid) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (prevBid < 0L || newBid <= prevBid) {
      throw new BusinessRejectionException(ERR_BID_TOO_LOW);
    }
    if (guildId <= 0) {
      throw new BusinessRejectionException(ERR_INSUFFICIENT_SIEGE_POINT);
    }
    long delta = newBid - prevBid;
    try (PreparedStatement ps = conn.prepareStatement(SQL_DEBIT_GUILD_SIEGE_POINT)) {
      ps.setLong(1, delta);
      ps.setInt(2, guildId);
      ps.setLong(3, delta);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException(ERR_INSUFFICIENT_SIEGE_POINT);
      }
    }
  }
}
