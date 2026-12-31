// 【模块职责】对抗压测 L072_TreasuryLedgerGuard：验证金库双录对账、分钻限额、32位钱包防溢出及Boss/远征双录配对。
// 【上游入口与下游输出】独立临时 SQLite 库调用 L072_TreasuryLedgerGuard 与 UnifiedGameLedgerRepository，零触碰线上数据。
// 【线程模型与不变量】单进程隔离临时目录执行，结束自动清理；所有断言严格校验账实一致与借贷归零。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L072_TreasuryLedgerGuard 后执行 build.py 并运行本测试。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Comparator;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.redteam.guards.L072_TreasuryLedgerGuard;

public final class GuildWarBankFuzzTest_PR1330 {
  private static int checks = 0;

  private GuildWarBankFuzzTest_PR1330() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l072-guild-war-bank-fuzz-");
    Path dbPath = dir.resolve("l072_fuzz.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedMinimalTables(db);
      testTreasuryDepositAndDistributeReconciliation(dao);
      testDistributeDiaSingleAndDailyQuota(dao);
      testWalletHeadroomInt32OverflowGuard(dao);
      testBossSummonRewardAndExpeditionDoubleEntry(dao);
    } finally {
      try (var stream = Files.walk(dir)) {
        stream.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
    System.out.println("PASS GuildWarBankFuzzTest (" + checks + " checks)");
  }

  private static void seedMinimalTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS guild_treasury_dia ("
          + "guild_id INTEGER PRIMARY KEY, "
          + "balance INTEGER NOT NULL DEFAULT 0 CHECK(balance >= 0), "
          + "updated_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_dia_distribution ("
          + "dist_id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "request_key TEXT NOT NULL UNIQUE, "
          + "guild_id INTEGER NOT NULL, actor_character_id INTEGER NOT NULL, "
          + "target_character_id INTEGER NOT NULL, "
          + "amount INTEGER NOT NULL CHECK(amount > 0), "
          + "created_at INTEGER NOT NULL)");
      st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'l072_acc', 'hash')");
      st.execute("INSERT INTO game_character(id, account_id, slot_index, name, gold, dia) "
          + "VALUES(101, 1, 0, 'Leader', 500000, 1000)");
      st.execute("INSERT INTO game_character(id, account_id, slot_index, name, gold, dia) "
          + "VALUES(102, 1, 1, 'Member', 200000, 500)");
      st.execute("INSERT INTO game_character(id, account_id, slot_index, name, gold, dia) "
          + "VALUES(103, 1, 2, 'CapTester', " + (Integer.MAX_VALUE - 10) + ", "
          + (Integer.MAX_VALUE - 10) + ")");
    }
  }

  private static void testTreasuryDepositAndDistributeReconciliation(P12WaveStateDao dao) {
    int guildId = 7201;
    String guildAccount = "guild:" + guildId;
    Random rng = new Random(72L);
    long expectedTreasury = 0L;
    long now = Instant.parse("2026-12-30T10:00:00Z").toEpochMilli();

    for (int round = 1; round <= 25; round++) {
      long deposit = 5_000L + rng.nextInt(15_000);
      expectedTreasury += deposit;
      long stepDeposit = deposit;
      long stepNow = now + round * 1_000L;
      dao.runAtomic(true, conn -> {
        upsertTreasuryBalance(conn, guildId, stepDeposit, stepNow);
        long after = readTreasuryBalance(conn, guildId);
        L072_TreasuryLedgerGuard.recordTreasuryDepositLedger(conn, guildId, stepDeposit, after);
        return null;
      });

      long dist = 1_000L + rng.nextInt(4_000);
      expectedTreasury -= dist;
      long stepDist = dist;
      String reqKey = "fuzz-dist-" + round;
      dao.runAtomic(true, conn -> {
        deductTreasuryBalance(conn, guildId, stepDist, stepNow);
        long treasuryAfter = readTreasuryBalance(conn, guildId);
        long memberDiaAfter = addCharacterDia(conn, 102, stepDist);
        insertDistributionRow(conn, reqKey, guildId, 101, 102, stepDist, stepNow);
        var ledger = new UnifiedGameLedgerRepository(
            conn, GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA, "guild:dia:dist:" + reqKey);
        ledger.transfer(
            guildAccount,
            UnifiedGameLedgerRepository.player(102),
            "DIA",
            0L,
            stepDist,
            treasuryAfter,
            memberDiaAfter);
        return null;
      });
    }

    long finalExpected = expectedTreasury;
    dao.runAtomic(false, conn -> {
      long dbBalance = readTreasuryBalance(conn, guildId);
      long ledgerNet = queryAccountNetDelta(conn, guildAccount);
      long globalSum = queryGlobalJournalSum(conn);
      check(dbBalance == finalExpected,
          "treasury balance matches expected: " + dbBalance + " vs " + finalExpected);
      check(ledgerNet == dbBalance,
          "ledger net SUM(delta_amount) strictly equals guild_treasury_dia.balance: "
              + ledgerNet + " vs " + dbBalance);
      check(globalSum == 0L, "global double-entry journal sum must be 0, got " + globalSum);
      return null;
    });
  }

  private static void testDistributeDiaSingleAndDailyQuota(P12WaveStateDao dao) {
    int guildId = 7202;
    long todayNoon = Instant.parse("2026-12-30T12:00:00Z").toEpochMilli();
    long yesterdayLate = Instant.parse("2026-12-29T23:59:59Z").toEpochMilli();

    dao.runAtomic(true, conn -> {
      // Yesterday's large distribution must not consume today's UTC quota.
      insertDistributionRow(conn, "quota-yesterday-1", guildId, 101, 102, 490_000L, yesterdayLate);
      // Today's prior distributions total 450,000.
      insertDistributionRow(conn, "quota-today-1", guildId, 101, 102, 200_000L, todayNoon - 60_000L);
      insertDistributionRow(conn, "quota-today-2", guildId, 101, 102, 250_000L, todayNoon - 30_000L);

      // Single-tx limit exceeded (> 100,000 default).
      expectRejection("DAILY_LIMIT_EXCEEDED", () ->
          L072_TreasuryLedgerGuard.enforceDistributeDiaQuota(conn, guildId, 100_001L, todayNoon));

      // Exact remaining daily quota (450,000 + 50,000 == 500,000) must pass.
      L072_TreasuryLedgerGuard.enforceDistributeDiaQuota(conn, guildId, 50_000L, todayNoon);
      checks++;

      // Exceeding daily quota by 1 (450,000 + 50,001 > 500,000) must throw DAILY_LIMIT_EXCEEDED.
      expectRejection("DAILY_LIMIT_EXCEEDED", () ->
          L072_TreasuryLedgerGuard.enforceDistributeDiaQuota(conn, guildId, 50_001L, todayNoon));
      return null;
    });

    // Verify dynamic system property override and restore cleanly.
    String prevSingle = System.getProperty(L072_TreasuryLedgerGuard.PROP_SINGLE_DISTRIBUTE_LIMIT);
    String prevDaily = System.getProperty(L072_TreasuryLedgerGuard.PROP_DAILY_DISTRIBUTE_LIMIT);
    try {
      System.setProperty(L072_TreasuryLedgerGuard.PROP_SINGLE_DISTRIBUTE_LIMIT, "200000");
      System.setProperty(L072_TreasuryLedgerGuard.PROP_DAILY_DISTRIBUTE_LIMIT, "600000");
      dao.runAtomic(false, conn -> {
        L072_TreasuryLedgerGuard.enforceDistributeDiaQuota(conn, guildId, 150_000L, todayNoon);
        checks++;
        expectRejection("DAILY_LIMIT_EXCEEDED", () ->
            L072_TreasuryLedgerGuard.enforceDistributeDiaQuota(conn, guildId, 150_001L, todayNoon));
        return null;
      });
    } finally {
      restoreProperty(L072_TreasuryLedgerGuard.PROP_SINGLE_DISTRIBUTE_LIMIT, prevSingle);
      restoreProperty(L072_TreasuryLedgerGuard.PROP_DAILY_DISTRIBUTE_LIMIT, prevDaily);
    }
  }

  private static void testWalletHeadroomInt32OverflowGuard(P12WaveStateDao dao) {
    long nearCap = Integer.MAX_VALUE - 10L;
    dao.runAtomic(true, conn -> {
      // Gold overflow rejected and balance unchanged.
      expectRejection("WALLET_OVERFLOW", () ->
          L072_TreasuryLedgerGuard.assertWalletHeadroom(conn, 103, 100L, 0L));
      check(L072_TreasuryLedgerGuard.readCharacterGold(conn, 103) == nearCap,
          "gold must remain unchanged after WALLET_OVERFLOW");

      // Dia overflow rejected and balance unchanged.
      expectRejection("WALLET_OVERFLOW", () ->
          L072_TreasuryLedgerGuard.assertWalletHeadroom(conn, 103, 0L, 100L));
      check(L072_TreasuryLedgerGuard.readCharacterDia(conn, 103) == nearCap,
          "dia must remain unchanged after WALLET_OVERFLOW");

      // Extreme Long.MAX_VALUE addition must not wrap around 64-bit long.
      expectRejection("WALLET_OVERFLOW", () ->
          L072_TreasuryLedgerGuard.assertWalletHeadroom(conn, 103, Long.MAX_VALUE, 0L));
      expectRejection("WALLET_OVERFLOW", () ->
          L072_TreasuryLedgerGuard.assertWalletHeadroom(conn, 103, 0L, Long.MAX_VALUE));

      // Exact boundary (+10 -> Integer.MAX_VALUE) must pass.
      L072_TreasuryLedgerGuard.assertWalletHeadroom(conn, 103, 10L, 10L);
      checks++;
      return null;
    });
  }

  private static void testBossSummonRewardAndExpeditionDoubleEntry(P12WaveStateDao dao) {
    dao.runAtomic(true, conn -> {
      long summonCost = 50_000L;
      long goldAfterSummon = adjustCharacterGold(conn, 101, -summonCost);
      L072_TreasuryLedgerGuard.recordBossSummonGoldSink(conn, 101, summonCost, goldAfterSummon);

      long bossRewardGold = 120_000L;
      L072_TreasuryLedgerGuard.assertWalletHeadroom(conn, 102, bossRewardGold, 0L);
      long goldAfterReward = adjustCharacterGold(conn, 102, bossRewardGold);
      String bossRewardKey = "guild:boss:reward:7201:102:1";
      L072_TreasuryLedgerGuard.recordGuildRewardGrant(
          conn,
          GuildExpeditionService.OP_REWARD_GUILD_BOSS,
          bossRewardKey,
          102,
          "guild_boss_reward",
          "GOLD",
          bossRewardGold,
          goldAfterReward);

      // Duplicate requestKey must be rejected by ledger idempotency.
      expectRejection("Duplicate settlement", () ->
          L072_TreasuryLedgerGuard.recordGuildRewardGrant(
              conn,
              GuildExpeditionService.OP_REWARD_GUILD_BOSS,
              bossRewardKey,
              102,
              "guild_boss_reward",
              "GOLD",
              bossRewardGold,
              goldAfterReward));

      long expRewardDia = 3_500L;
      L072_TreasuryLedgerGuard.assertWalletHeadroom(conn, 102, 0L, expRewardDia);
      long diaAfterExp = addCharacterDia(conn, 102, expRewardDia);
      L072_TreasuryLedgerGuard.recordGuildRewardGrant(
          conn,
          GuildExpeditionService.OP_CLEAR_INFO,
          "guild:exp:dia:102:1",
          102,
          "guild_expedition_reward",
          "DIA",
          expRewardDia,
          diaAfterExp);

      verifyPairedJournalIntegrity(conn);
      verifySingleTxPair(conn, "system:guild_boss_summon", "GOLD", summonCost);
      verifySingleTxPair(conn, "system:guild_boss_reward", "GOLD", bossRewardGold);
      verifySingleTxPair(conn, "system:guild_expedition_reward", "DIA", expRewardDia);
      return null;
    });
  }

  private static void verifyPairedJournalIntegrity(Connection conn) throws SQLException {
    String sql = "SELECT tx_id, pair_no, COUNT(*) AS cnt, "
        + "SUM(CASE WHEN side = -1 THEN 1 ELSE 0 END) AS debits, "
        + "SUM(CASE WHEN side = 1 THEN 1 ELSE 0 END) AS credits, "
        + "SUM(delta_amount) AS net "
        + "FROM economy_double_entry_journal GROUP BY tx_id, pair_no";
    int pairCount = 0;
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        pairCount++;
        check(rs.getInt("cnt") == 2, "each pair must have 2 rows");
        check(rs.getInt("debits") == 1 && rs.getInt("credits") == 1,
            "each pair must have side=-1 and side=1");
        check(rs.getLong("net") == 0L, "each pair delta_amount sum must be 0");
      }
    }
    check(pairCount >= 3, "expected at least 3 double-entry pairs, got " + pairCount);
    check(queryGlobalJournalSum(conn) == 0L, "global journal delta sum must be 0");
  }

  private static void verifySingleTxPair(
      Connection conn, String systemAccount, String asset, long amount) throws SQLException {
    String sql = "SELECT COUNT(*), SUM(delta_amount) FROM economy_double_entry_journal "
        + "WHERE (source_account = ? OR sink_account = ?) AND asset_type = ? "
        + "AND ABS(delta_amount) = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, systemAccount);
      ps.setString(2, systemAccount);
      ps.setString(3, asset);
      ps.setLong(4, amount);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next() && rs.getInt(1) == 2 && rs.getLong(2) == 0L,
            "paired journal entry missing or unbalanced for " + systemAccount);
      }
    }
  }

  private static void upsertTreasuryBalance(
      Connection conn, int guildId, long amount, long now) throws SQLException {
    String sql = "INSERT INTO guild_treasury_dia(guild_id,balance,updated_at) VALUES(?,?,?) "
        + "ON CONFLICT(guild_id) DO UPDATE SET balance=balance+excluded.balance, "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setLong(2, amount);
      ps.setLong(3, now);
      ps.executeUpdate();
    }
  }

  private static void deductTreasuryBalance(
      Connection conn, int guildId, long amount, long now) throws SQLException {
    String sql = "UPDATE guild_treasury_dia SET balance = balance - ?, updated_at = ? "
        + "WHERE guild_id = ? AND balance >= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, amount);
      ps.setLong(2, now);
      ps.setInt(3, guildId);
      ps.setLong(4, amount);
      check(ps.executeUpdate() == 1, "treasury deduction must succeed");
    }
  }

  private static long readTreasuryBalance(Connection conn, int guildId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT balance FROM guild_treasury_dia WHERE guild_id = ?")) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void insertDistributionRow(
      Connection conn, String reqKey, int guildId, int actorId, int targetId, long amount, long ts)
      throws SQLException {
    String sql = "INSERT INTO guild_dia_distribution("
        + "request_key,guild_id,actor_character_id,target_character_id,amount,created_at) "
        + "VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, reqKey);
      ps.setInt(2, guildId);
      ps.setInt(3, actorId);
      ps.setInt(4, targetId);
      ps.setLong(5, amount);
      ps.setLong(6, ts);
      ps.executeUpdate();
    }
  }

  private static long addCharacterDia(Connection conn, int charId, long delta) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE game_character SET dia = dia + ? WHERE id = ?")) {
      ps.setLong(1, delta);
      ps.setInt(2, charId);
      check(ps.executeUpdate() == 1, "character dia update must affect 1 row");
    }
    return L072_TreasuryLedgerGuard.readCharacterDia(conn, charId);
  }

  private static long adjustCharacterGold(Connection conn, int charId, long delta)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE game_character SET gold = gold + ? WHERE id = ?")) {
      ps.setLong(1, delta);
      ps.setInt(2, charId);
      check(ps.executeUpdate() == 1, "character gold update must affect 1 row");
    }
    return L072_TreasuryLedgerGuard.readCharacterGold(conn, charId);
  }

  private static long queryAccountNetDelta(Connection conn, String account) throws SQLException {
    String sql = "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal "
        + "WHERE (source_account = ? AND side = -1) OR (sink_account = ? AND side = 1)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, account);
      ps.setString(2, account);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long queryGlobalJournalSum(Connection conn) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  @FunctionalInterface
  private interface SqlRunnable {
    void run() throws SQLException;
  }

  private static void expectRejection(String expectedMessage, SqlRunnable action)
      throws SQLException {
    try {
      action.run();
    } catch (BusinessRejectionException rejected) {
      check(expectedMessage.equals(rejected.getMessage()),
          "expected rejection '" + expectedMessage + "', got '" + rejected.getMessage() + "'");
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + expectedMessage);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    checks++;
  }
}
