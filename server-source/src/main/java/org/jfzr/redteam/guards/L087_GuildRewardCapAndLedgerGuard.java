// 【模块职责】Loop L087 Boss 满金前置校验防吞奖、公会扣金/扣点券复式账本补记及攻城未占领错误码对齐防线胶囊。
// 【上游入口与下游输出】供 GuildExpeditionService、GuildDao 与 CharacterWalletStore 单行接线调用；读写原钱包/周领奖表并写入 UnifiedGameLedgerRepository。
// 【线程模型与不变量】无状态纯静态工具；在调用方写事务（或内部 WriteTxn）内保证满金前拒绝零消耗额度、扣款与复式账本同事务 100% 守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁先扣减周额度再校验金币上限，修改后运行 L087_GuildRewardCapAndLedgerTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.WriteTxn;

/**
 * Independent Loop L087 defense capsule providing:
 * <ul>
 *   <li>Atomic gold-cap pre-check before consuming Guild Boss weekly reward quota.</li>
 *   <li>Atomic double-entry ledger recording for guild gold debits and account cash deductions.</li>
 *   <li>Unified error-code mapping for Guild Siege reward rejections ({@code NOT_OCCUPIED} and
 *       {@code ZONE_NOT_OCCUPIED} -&gt; {@code Result=5}).</li>
 * </ul>
 */
public final class L087_GuildRewardCapAndLedgerGuard {
  public static final long MAX_WALLET_GOLD = Integer.MAX_VALUE;
  public static final String ERR_GOLD_CAP_EXCEEDED = "GOLD_CAP_EXCEEDED";
  public static final String ERR_CHARACTER_NOT_FOUND = "CHARACTER_NOT_FOUND";
  public static final String ERR_MEMBER_BOSS_REWARD_CONFLICT = "MEMBER_BOSS_REWARD_CONFLICT";

  public static final int RESULT_SIEGE_OK = 0;
  public static final int RESULT_SIEGE_DEFAULT_ERROR = 2;
  public static final int RESULT_SIEGE_NOT_ATTENDED = 3;
  public static final int RESULT_SIEGE_ALREADY_CLAIMED = 4;
  public static final int RESULT_SIEGE_NOT_OCCUPIED = 5;

  public static final int DEFAULT_GUILD_GOLD_DEBIT_OPCODE = 0x1081;
  public static final int DEFAULT_CASH_DEDUCT_OPCODE = 0x1082;
  public static final String DEFAULT_GUILD_GOLD_SINK = "guild_gold_debit";
  public static final String DEFAULT_CASH_DEDUCT_SINK = "cash_point_debit";

  private static final String SQL_ADVANCE_WEEKLY_REWARD =
      "INSERT INTO guild_boss_character_weekly_reward("
          + "character_id,week_key,max_rewarded_level,last_guild_id,updated_at) "
          + "VALUES(?,?,?,?,?) ON CONFLICT(character_id,week_key) DO UPDATE SET "
          + "max_rewarded_level=excluded.max_rewarded_level, "
          + "last_guild_id=excluded.last_guild_id, "
          + "updated_at=excluded.updated_at "
          + "WHERE guild_boss_character_weekly_reward.max_rewarded_level < excluded.max_rewarded_level";

  private static final String SQL_ADVANCE_MEMBER_PROGRESS =
      "UPDATE guild_boss_member_progress "
          + "SET rewarded_level=?, last_reward_reacquisitionable=0, updated_at=? "
          + "WHERE guild_id=? AND character_id=? AND boss_point>0 "
          + "AND rewarded_level<? AND highest_cleared_stage_level>=?";

  private static final String SQL_CREDIT_GOLD_BOUNDED =
      "UPDATE game_character SET gold=gold+? WHERE id=? AND gold+?<=?";

  private static final String SQL_DEBIT_CHARACTER_GOLD =
      "UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?";

  private static final String SQL_DEBIT_ACCOUNT_CASH =
      "UPDATE account SET cash_point=cash_point-? WHERE id=? AND cash_point>=?";

  private L087_GuildRewardCapAndLedgerGuard() {}

  /**
   * Claims a Guild Boss weekly stage reward atomically inside the caller's write transaction.
   * Pre-checks {@code currentGold + rewardGold <= Integer.MAX_VALUE} BEFORE mutating
   * {@code guild_boss_character_weekly_reward} or {@code guild_boss_member_progress},
   * preventing silent 0-row wallet updates from permanently swallowing the weekly reward quota.
   */
  public static boolean claimGuildBossRewardAtomicGuarded(
      Connection conn,
      int guildId,
      int characterId,
      String weekKey,
      int nextLevel,
      long rewardGold,
      long nowMs)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (guildId <= 0 || characterId <= 0 || nextLevel <= 0 || rewardGold < 0L
        || weekKey == null || weekKey.isBlank()) {
      return false;
    }
    boolean hasCharacterTable = hasTable(conn, "game_character");
    if (rewardGold > 0L && hasCharacterTable) {
      verifyGoldCapBeforeConsume(conn, characterId, rewardGold);
    }
    if (!advanceWeeklyBossReward(conn, characterId, weekKey, nextLevel, guildId, nowMs)) {
      return false;
    }
    if (!advanceMemberBossProgress(conn, guildId, characterId, nextLevel, nowMs)) {
      throw new BusinessRejectionException(ERR_MEMBER_BOSS_REWARD_CONFLICT);
    }
    if (rewardGold > 0L && hasCharacterTable) {
      creditGoldStrictly(conn, characterId, rewardGold);
    }
    return true;
  }

  /**
   * Debits {@code game_character.gold} and records a balanced double-entry ledger consumption
   * inside the caller's write transaction using default guild gold debit metadata.
   */
  public static boolean debitCharacterGoldWithLedger(
      Connection conn, long characterId, long cost) throws SQLException {
    return debitCharacterGoldWithLedger(
        conn, characterId, cost, DEFAULT_GUILD_GOLD_DEBIT_OPCODE, DEFAULT_GUILD_GOLD_SINK, null);
  }

  /**
   * Debits {@code game_character.gold} and records a balanced double-entry ledger consumption
   * ({@code GOLD}) inside the caller's write transaction.
   */
  public static boolean debitCharacterGoldWithLedger(
      Connection conn,
      long characterId,
      long cost,
      int reasonOpcode,
      String sinkSuffix,
      String requestKey)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (cost <= 0L) {
      return true;
    }
    if (characterId <= 0L || cost > MAX_WALLET_GOLD
        || !hasTable(conn, "game_character") || !hasColumn(conn, "game_character", "gold")) {
      return false;
    }
    if (executeDebit(conn, SQL_DEBIT_CHARACTER_GOLD, cost, characterId) != 1) {
      return false;
    }
    long balanceAfter = queryRequiredLong(
        conn, "SELECT gold FROM game_character WHERE id=?", characterId, ERR_CHARACTER_NOT_FOUND);
    if (UnifiedGameLedgerRepository.enabled()) {
      String sink = resolveSink(sinkSuffix, DEFAULT_GUILD_GOLD_SINK);
      var ledger = new UnifiedGameLedgerRepository(conn, reasonOpcode, requestKey);
      ledger.consume(characterId, sink, "GOLD", 0L, cost, balanceAfter);
    }
    return true;
  }

  /**
   * Atomically deducts {@code account.cash_point} and records a balanced double-entry ledger
   * consumption ({@code CASH_POINT}) inside a single {@link WriteTxn}.
   */
  public static boolean deductCashWithLedger(Database db, long accountId, int amount) {
    return deductCashWithLedger(
        db, accountId, amount, DEFAULT_CASH_DEDUCT_OPCODE, DEFAULT_CASH_DEDUCT_SINK, null);
  }

  /**
   * Atomically deducts {@code account.cash_point} and records a balanced double-entry ledger
   * consumption ({@code CASH_POINT}) inside a single {@link WriteTxn}.
   */
  public static boolean deductCashWithLedger(
      Database db,
      long accountId,
      int amount,
      int reasonOpcode,
      String sinkSuffix,
      String requestKey) {
    Objects.requireNonNull(db, "db");
    if (amount <= 0 || accountId <= 0L) {
      return false;
    }
    try (Connection conn = db.open();
        WriteTxn txn = new WriteTxn(conn)) {
      boolean ok = deductCashWithLedger(
          conn, accountId, amount, reasonOpcode, sinkSuffix, requestKey);
      if (ok) {
        txn.commit();
      }
      return ok;
    } catch (BusinessRejectionException rejected) {
      throw rejected;
    } catch (SQLException failure) {
      throw new IllegalStateException("扣点券并记账失败: " + accountId, failure);
    }
  }

  /**
   * Deducts {@code account.cash_point} and records a balanced double-entry ledger consumption
   * ({@code CASH_POINT}) inside the caller's existing write transaction.
   */
  public static boolean deductCashWithLedger(
      Connection conn, long accountId, int amount) throws SQLException {
    return deductCashWithLedger(
        conn, accountId, amount, DEFAULT_CASH_DEDUCT_OPCODE, DEFAULT_CASH_DEDUCT_SINK, null);
  }

  /**
   * Deducts {@code account.cash_point} and records a balanced double-entry ledger consumption
   * ({@code CASH_POINT}) inside the caller's existing write transaction.
   */
  public static boolean deductCashWithLedger(
      Connection conn,
      long accountId,
      int amount,
      int reasonOpcode,
      String sinkSuffix,
      String requestKey)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (amount <= 0 || accountId <= 0L
        || !hasTable(conn, "account") || !hasColumn(conn, "account", "cash_point")) {
      return false;
    }
    if (executeDebit(conn, SQL_DEBIT_ACCOUNT_CASH, amount, accountId) != 1) {
      return false;
    }
    long balanceAfter = queryRequiredLong(
        conn, "SELECT cash_point FROM account WHERE id=?", accountId, "ACCOUNT_NOT_FOUND");
    if (UnifiedGameLedgerRepository.enabled()) {
      String sink = resolveSink(sinkSuffix, DEFAULT_CASH_DEDUCT_SINK);
      var ledger = new UnifiedGameLedgerRepository(conn, reasonOpcode, requestKey);
      ledger.consumeAccount(accountId, sink, "CASH_POINT", amount, balanceAfter);
    }
    return true;
  }

  /**
   * Maps {@code handleReceiveSiegeReward} rejection reasons to protocol {@code Result} codes,
   * aligning both {@code NOT_OCCUPIED} and {@code ZONE_NOT_OCCUPIED} to {@code Result=5}.
   */
  public static int mapSiegeRewardErrorResult(String reason) {
    if ("ALREADY_CLAIMED".equals(reason)) {
      return RESULT_SIEGE_ALREADY_CLAIMED;
    }
    if ("NOT_ATTENDED".equals(reason)) {
      return RESULT_SIEGE_NOT_ATTENDED;
    }
    if ("NOT_OCCUPIED".equals(reason) || "ZONE_NOT_OCCUPIED".equals(reason)) {
      return RESULT_SIEGE_NOT_OCCUPIED;
    }
    return RESULT_SIEGE_DEFAULT_ERROR;
  }

  private static void verifyGoldCapBeforeConsume(
      Connection conn, int characterId, long rewardGold) throws SQLException {
    long currentGold = queryRequiredLong(
        conn, "SELECT gold FROM game_character WHERE id=?", characterId, ERR_CHARACTER_NOT_FOUND);
    if (currentGold < 0L || rewardGold > MAX_WALLET_GOLD
        || currentGold > MAX_WALLET_GOLD - rewardGold) {
      throw new BusinessRejectionException(ERR_GOLD_CAP_EXCEEDED);
    }
  }

  private static boolean advanceWeeklyBossReward(
      Connection conn, int characterId, String weekKey, int nextLevel, int guildId, long nowMs)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_ADVANCE_WEEKLY_REWARD)) {
      ps.setInt(1, characterId);
      ps.setString(2, weekKey);
      ps.setInt(3, nextLevel);
      ps.setInt(4, guildId);
      ps.setLong(5, nowMs);
      return ps.executeUpdate() == 1;
    }
  }

  private static boolean advanceMemberBossProgress(
      Connection conn, int guildId, int characterId, int nextLevel, long nowMs)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_ADVANCE_MEMBER_PROGRESS)) {
      ps.setInt(1, nextLevel);
      ps.setLong(2, nowMs);
      ps.setInt(3, guildId);
      ps.setInt(4, characterId);
      ps.setInt(5, nextLevel);
      ps.setInt(6, nextLevel);
      return ps.executeUpdate() == 1;
    }
  }

  private static void creditGoldStrictly(Connection conn, int characterId, long rewardGold)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_CREDIT_GOLD_BOUNDED)) {
      ps.setLong(1, rewardGold);
      ps.setInt(2, characterId);
      ps.setLong(3, rewardGold);
      ps.setLong(4, MAX_WALLET_GOLD);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException(ERR_GOLD_CAP_EXCEEDED);
      }
    }
  }

  private static int executeDebit(Connection conn, String sql, long amount, long id)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, amount);
      ps.setLong(2, id);
      ps.setLong(3, amount);
      return ps.executeUpdate();
    }
  }

  private static long queryRequiredLong(
      Connection conn, String sql, long id, String missingReason) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException(missingReason);
        }
        return rs.getLong(1);
      }
    }
  }

  private static String resolveSink(String sinkSuffix, String fallback) {
    if (sinkSuffix == null || sinkSuffix.isBlank()) {
      return fallback;
    }
    return sinkSuffix;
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

  private static boolean hasColumn(Connection conn, String table, String column)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(" + table + ")");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }
}
