// 【模块职责】提供公会金库双录对账、分钻单笔/每日限额风控、32位钱包上限守卫及Boss/远征双录补记。
// 【上游入口与下游输出】由 GuildExpeditionService 与 PvpMatchStore 在既有SQLite写事务内调用；写入 UnifiedGameLedgerRepository。
// 【线程模型与不变量】全静态无状态工具，绝不自行开启或提交事务；严格保证双录借贷平衡与32位整型余额不溢出。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整限额或记账格式后运行 build.py、GuildWarBankFuzzTest 及公会既有回归。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.PvpMatchService;

public final class L072_TreasuryLedgerGuard {
  public static final String PROP_SINGLE_DISTRIBUTE_LIMIT =
      "jfzr.guild.treasury.distribute.singleLimit";
  public static final String PROP_DAILY_DISTRIBUTE_LIMIT =
      "jfzr.guild.treasury.distribute.dailyLimit";
  public static final long DEFAULT_SINGLE_DISTRIBUTE_LIMIT = 100_000L;
  public static final long DEFAULT_DAILY_DISTRIBUTE_LIMIT = 500_000L;

  public static final String TREASURY_DEPOSIT_SYSTEM_ACCOUNT = "system:guild_treasury_deposit";
  public static final String BOSS_SUMMON_SINK = "guild_boss_summon";

  private static final String SYSTEM_BALANCE_SQL = """
      INSERT INTO economy_system_account(account,asset,balance) VALUES(?,?,?)
      ON CONFLICT(account,asset) DO UPDATE SET balance=balance+excluded.balance
      RETURNING balance
      """;

  private L072_TreasuryLedgerGuard() {}

  public static void recordTreasuryDepositLedger(
      Connection conn, int guildId, long amount, long treasuryAfter) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (guildId <= 0 || amount <= 0L || amount > Integer.MAX_VALUE || treasuryAfter < 0L) {
      throw new BusinessRejectionException("Invalid treasury deposit ledger entry");
    }
    String requestKey = "guild:dia:deposit:" + guildId + ":" + amount + ":" + UUID.randomUUID();
    var ledger = new UnifiedGameLedgerRepository(
        conn, GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA, requestKey);
    long systemAfter = adjustSystemBalance(conn, TREASURY_DEPOSIT_SYSTEM_ACCOUNT, "DIA", -amount);
    ledger.transfer(
        TREASURY_DEPOSIT_SYSTEM_ACCOUNT,
        "guild:" + guildId,
        "DIA",
        0L,
        amount,
        systemAfter,
        treasuryAfter);
  }

  public static void enforceDistributeDiaQuota(
      Connection conn, int guildId, long amount, long nowMs) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (guildId <= 0 || amount <= 0L || amount > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("INVALID_AMOUNT");
    }
    long singleLimit = resolvePositiveLimit(
        PROP_SINGLE_DISTRIBUTE_LIMIT, DEFAULT_SINGLE_DISTRIBUTE_LIMIT);
    long dailyLimit = resolvePositiveLimit(
        PROP_DAILY_DISTRIBUTE_LIMIT, DEFAULT_DAILY_DISTRIBUTE_LIMIT);
    if (amount > singleLimit) {
      throw new BusinessRejectionException("DAILY_LIMIT_EXCEEDED");
    }
    long todayTotal = queryUtcDayDistributedTotal(conn, guildId, nowMs);
    if (todayTotal > dailyLimit - amount) {
      throw new BusinessRejectionException("DAILY_LIMIT_EXCEEDED");
    }
  }

  public static void assertWalletHeadroom(
      Connection conn, int characterId, long addGold, long addDia) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (addGold <= 0L && addDia <= 0L) {
      return;
    }
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      return;
    }
    if (addGold > 0L) {
      assertCurrencyHeadroom(conn, characterId, "gold", addGold);
    }
    if (addDia > 0L) {
      assertCurrencyHeadroom(conn, characterId, "dia", addDia);
    }
  }

  private static void assertCurrencyHeadroom(
      Connection conn, int characterId, String column, long add) throws SQLException {
    String sql = "SELECT " + column + " FROM game_character WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next() && wouldOverflowInt32(rs.getLong(1), add)) {
          throw new BusinessRejectionException("WALLET_OVERFLOW");
        }
      }
    }
  }

  public static void recordBossSummonGoldSink(
      Connection conn, int characterId, long cost, long goldAfter) throws SQLException {
    String requestKey = "guild:boss:summon:" + characterId + ":" + cost + ":" + UUID.randomUUID();
    recordGuildGoldSink(
        conn,
        GuildExpeditionService.OP_SUMMON_GUILD_BOSS,
        requestKey,
        characterId,
        BOSS_SUMMON_SINK,
        cost,
        goldAfter);
  }

  public static void recordGuildGoldSink(
      Connection conn,
      int opcode,
      String requestKey,
      long characterId,
      String sink,
      long cost,
      long goldAfter) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (cost <= 0L) {
      return;
    }
    if (characterId <= 0L || cost > Integer.MAX_VALUE || goldAfter < 0L) {
      throw new BusinessRejectionException("Invalid guild gold sink ledger entry");
    }
    if (sink == null || sink.isBlank()) {
      throw new BusinessRejectionException("Invalid guild gold sink metadata");
    }
    String effectiveKey = (requestKey != null && !requestKey.isBlank())
        ? requestKey
        : "guild:sink:" + sink + ":" + characterId + ":" + cost + ":" + UUID.randomUUID();
    var ledger = new UnifiedGameLedgerRepository(conn, opcode, effectiveKey);
    ledger.consume(characterId, sink, "GOLD", 0L, cost, goldAfter);
  }

  public static void recordGuildRewardGrant(
      Connection conn,
      int opcode,
      String requestKey,
      int characterId,
      String source,
      String asset,
      long amount,
      long balanceAfter) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (amount <= 0L) {
      return;
    }
    if (characterId <= 0 || amount > Integer.MAX_VALUE || balanceAfter < 0L) {
      throw new BusinessRejectionException("Invalid guild reward ledger entry");
    }
    if (source == null || source.isBlank() || asset == null || asset.isBlank()) {
      throw new BusinessRejectionException("Invalid guild reward ledger metadata");
    }
    String effectiveKey = (requestKey != null && !requestKey.isBlank())
        ? requestKey
        : "guild:reward:" + source + ":" + characterId + ":" + amount + ":" + UUID.randomUUID();
    var ledger = new UnifiedGameLedgerRepository(conn, opcode, effectiveKey);
    ledger.grant(characterId, source, asset, 0L, amount, balanceAfter);
  }

  public static long readCharacterGold(Connection conn, int characterId) throws SQLException {
    return readCharacterCurrency(conn, characterId, "gold");
  }

  public static long readCharacterDia(Connection conn, int characterId) throws SQLException {
    return readCharacterCurrency(conn, characterId, "dia");
  }

  private static long readCharacterCurrency(Connection conn, int characterId, String column)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      return 0L;
    }
    String sql = "SELECT " + column + " FROM game_character WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long queryUtcDayDistributedTotal(Connection conn, int guildId, long nowMs)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_dia_distribution")) {
      return 0L;
    }
    LocalDate utcDate = Instant.ofEpochMilli(nowMs).atZone(ZoneOffset.UTC).toLocalDate();
    long dayStartMs = utcDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
    long dayEndMs = utcDate.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
    String sql = "SELECT COALESCE(SUM(amount), 0) FROM guild_dia_distribution "
        + "WHERE guild_id = ? AND created_at >= ? AND created_at < ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setLong(2, dayStartMs);
      ps.setLong(3, dayEndMs);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long adjustSystemBalance(
      Connection conn, String account, String asset, long delta) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SYSTEM_BALANCE_SQL)) {
      ps.setString(1, account);
      ps.setString(2, asset);
      ps.setLong(3, delta);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Failed to update economy_system_account");
        }
        return rs.getLong(1);
      }
    }
  }

  private static boolean wouldOverflowInt32(long current, long add) {
    if (add <= 0L) {
      return false;
    }
    return add > Integer.MAX_VALUE || current > (long) Integer.MAX_VALUE - add;
  }

  private static long resolvePositiveLimit(String propertyKey, long defaultValue) {
    Long configured = Long.getLong(propertyKey);
    if (configured == null || configured <= 0L) {
      return defaultValue;
    }
    return configured;
  }
}
