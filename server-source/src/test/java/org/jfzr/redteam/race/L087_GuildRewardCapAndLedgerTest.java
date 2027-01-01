// 【模块职责】Loop L087 Boss 满金防吞奖、公会扣金/扣点券复式账本守恒与攻城未占领错误码对齐实弹回归测试。
// 【上游入口与下游输出】使用 java.io.tmpdir 隔离 SQLite 库，复现 c76e293b7 基线缺陷并验证 L087_GuildRewardCapAndLedgerGuard 防线胶囊。
// 【线程模型与不变量】严格验证满金前拒领周额度为 0、恰好满金与零奖边界放行、钱包扣减与复式账本 100% 守恒、攻城未占领返回 Result=5。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅测试独立防线胶囊与现网基线行为，不修改任何存量业务源码或存档库。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.redteam.guards.L087_GuildRewardCapAndLedgerGuard;

public final class L087_GuildRewardCapAndLedgerTest {
  private static final long STAGE1_REWARD_GOLD = 20_000L;

  private L087_GuildRewardCapAndLedgerTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l087-reward-cap-ledger-");
    Path dbPath = tempDir.resolve("l087_cap_ledger.db");
    try (Database db = new Database(dbPath.toString())) {
      seedBaseTables(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      verifyBaselineGoldCapSwallowAndSiegeMismatch(dao);
      verifyGuardedBossRewardCapAndBoundaries(dao);
      verifyGuardedGoldAndCashLedgerConservation(dao);
      verifySiegeRewardErrorCodeAlignment();

      System.out.println(
          "PASS: L087_GuildRewardCapAndLedgerTest (baseline + cap guard + ledger + siege result=5 passed)");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  /**
   * Section 1: Reproduce baseline c76e293b7 defects:
   * (1a) SCENARIO_7 gold-cap swallowing: capRewardResult=0, capConsumedLevel=1, capGoldDelta=0.
   * (1b) Siege unoccupied error mismatch: stock handleReceiveSiegeReward returns Result=2 instead of 5.
   */
  private static void verifyBaselineGoldCapSwallowAndSiegeMismatch(P12WaveStateDao dao)
      throws Exception {
    int guildId = 501;
    int masterId = 5001;
    int capCharId = 5002;
    long initGold = (long) Integer.MAX_VALUE - 5_000L;
    long nowMs = Instant.parse("2026-12-31T10:00:00Z").toEpochMilli();
    String weekKey = GuildExpeditionService.siegeCycleKey(nowMs);

    seedGuild(dao.database(), guildId, "CapGuildBase", 5, 0);
    seedCharacter(dao.database(), masterId, "CapMasterBase", 1_000_000L);
    seedCharacter(dao.database(), capCharId, "CapCharBase", initGold);
    setGuildMembership(dao.database(), guildId, masterId, "MASTER");
    setGuildMembership(dao.database(), guildId, capCharId, "NORMAL");

    Map<String, Object> summon = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, masterId, null,
        new Packet(GuildExpeditionService.OP_SUMMON_GUILD_BOSS, encodeU32(1)), summon);
    check(Integer.valueOf(0).equals(summon.get("Result")), "baseline summon failed: " + summon);

    var battle = GuildExpeditionService.recordGuildBossBattleResult(
        dao, guildId, capCharId, 1_000_000L, nowMs);
    check(battle.defeated(), "baseline boss should be defeated");

    Map<String, Object> claim = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, capCharId, null,
        new Packet(GuildExpeditionService.OP_REWARD_GUILD_BOSS, encodeU32(1)), claim);

    int capRewardResult = ((Number) claim.get("Result")).intValue();
    long goldAfter = readCharacterGold(dao.database(), capCharId);
    long capGoldDelta = goldAfter - initGold;
    int weeklyConsumed = readWeeklyBossRewardedLevel(dao.database(), capCharId, weekKey);
    int memberConsumed = readMemberBossRewardedLevel(dao.database(), guildId, capCharId);

    check(capRewardResult == 0, "baseline expected capRewardResult=0, got " + capRewardResult);
    check(capGoldDelta == 0L, "baseline expected capGoldDelta=0, got " + capGoldDelta);
    check(weeklyConsumed == 1 && memberConsumed == 1,
        "baseline expected capConsumedLevel=1, got weekly=" + weeklyConsumed
            + " member=" + memberConsumed);

    // Baseline 1b: unoccupied siege zone returns Result=2 due to NOT_OCCUPIED vs ZONE_NOT_OCCUPIED mismatch
    Map<String, Object> siegeReply = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, capCharId, null,
        new Packet(GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD, encodeU32(77)), siegeReply);
    int baselineSiegeResult = ((Number) siegeReply.get("Result")).intValue();
    check(baselineSiegeResult == 2,
        "baseline expected unoccupied siege Result=2 (mismatch), got " + baselineSiegeResult);

    System.out.printf(
        "[BASELINE c76e293b7] capRewardResult=%d capConsumedLevel=%d capGoldDelta=%d | baselineUnoccupiedSiegeResult=%d%n",
        capRewardResult, weeklyConsumed, capGoldDelta, baselineSiegeResult);
  }

  /**
   * Section 2: Verify L087_GuildRewardCapAndLedgerGuard.claimGuildBossRewardAtomicGuarded:
   * (2a) Overflow rejected before consuming weekly or member reward quota (levels remain 0).
   * (2b) Exact boundary (Integer.MAX_VALUE - rewardGold) succeeds and lands at Integer.MAX_VALUE.
   * (2c) Zero-gold reward stage at Integer.MAX_VALUE succeeds without false overflow rejection.
   */
  private static void verifyGuardedBossRewardCapAndBoundaries(P12WaveStateDao dao)
      throws Exception {
    int guildId = 601;
    int overflowChar = 6001;
    int exactCapChar = 6002;
    long nowMs = Instant.parse("2026-12-31T10:05:00Z").toEpochMilli();
    String weekKey = GuildExpeditionService.siegeCycleKey(nowMs);

    seedGuild(dao.database(), guildId, "CapGuildGuard", 5, 0);
    seedCharacter(dao.database(), overflowChar, "OverflowChar", (long) Integer.MAX_VALUE - 5_000L);
    seedCharacter(dao.database(), exactCapChar, "ExactCapChar",
        (long) Integer.MAX_VALUE - STAGE1_REWARD_GOLD);
    seedBossMemberProgress(dao.database(), guildId, overflowChar, 2, 0, nowMs);
    seedBossMemberProgress(dao.database(), guildId, exactCapChar, 2, 0, nowMs);

    // 2a. Overflow must reject and keep both weekly and member quotas at 0
    String rejectedReason = null;
    try {
      dao.runAtomic(true, conn -> L087_GuildRewardCapAndLedgerGuard.claimGuildBossRewardAtomicGuarded(
          conn, guildId, overflowChar, weekKey, 1, STAGE1_REWARD_GOLD, nowMs));
    } catch (BusinessRejectionException rejected) {
      rejectedReason = rejected.getMessage();
    }
    check(L087_GuildRewardCapAndLedgerGuard.ERR_GOLD_CAP_EXCEEDED.equals(rejectedReason),
        "expected GOLD_CAP_EXCEEDED, got " + rejectedReason);
    check(readWeeklyBossRewardedLevel(dao.database(), overflowChar, weekKey) == 0,
        "weekly quota must remain 0 after gold cap rejection");
    check(readMemberBossRewardedLevel(dao.database(), guildId, overflowChar) == 0,
        "member rewarded_level must remain 0 after gold cap rejection");
    check(readCharacterGold(dao.database(), overflowChar) == (long) Integer.MAX_VALUE - 5_000L,
        "character gold must remain unchanged after rejection");

    // 2b. Exact boundary: gold == Integer.MAX_VALUE - rewardGold must succeed
    boolean exactOk = dao.runAtomic(true,
        conn -> L087_GuildRewardCapAndLedgerGuard.claimGuildBossRewardAtomicGuarded(
            conn, guildId, exactCapChar, weekKey, 1, STAGE1_REWARD_GOLD, nowMs));
    check(exactOk, "exact boundary claim (MAX_VALUE - rewardGold) must succeed");
    check(readCharacterGold(dao.database(), exactCapChar) == Integer.MAX_VALUE,
        "exact boundary gold must equal Integer.MAX_VALUE");
    check(readWeeklyBossRewardedLevel(dao.database(), exactCapChar, weekKey) == 1,
        "exact boundary weekly quota must advance to 1");
    check(readMemberBossRewardedLevel(dao.database(), guildId, exactCapChar) == 1,
        "exact boundary member rewarded_level must advance to 1");

    // 2c. Zero-gold stage at Integer.MAX_VALUE must NOT false-positive as overflow
    boolean zeroRewardOk = dao.runAtomic(true,
        conn -> L087_GuildRewardCapAndLedgerGuard.claimGuildBossRewardAtomicGuarded(
            conn, guildId, exactCapChar, weekKey, 2, 0L, nowMs + 1000L));
    check(zeroRewardOk, "zero-reward stage at Integer.MAX_VALUE must succeed");
    check(readCharacterGold(dao.database(), exactCapChar) == Integer.MAX_VALUE,
        "gold must remain Integer.MAX_VALUE after 0-gold stage");
    check(readWeeklyBossRewardedLevel(dao.database(), exactCapChar, weekKey) == 2,
        "weekly quota must advance to 2 after 0-gold stage");
    check(readMemberBossRewardedLevel(dao.database(), guildId, exactCapChar) == 2,
        "member rewarded_level must advance to 2 after 0-gold stage");

    System.out.println(
        "[GUARDED BOSS CAP] overflowRejected=GOLD_CAP_EXCEEDED weeklyLevel=0 memberLevel=0 | exactCap=OK(2147483647) | zeroRewardAtCap=OK(level=2)");
  }

  /**
   * Section 3: Verify debitCharacterGoldWithLedger and deductCashWithLedger double-entry ledger conservation.
   */
  private static void verifyGuardedGoldAndCashLedgerConservation(P12WaveStateDao dao)
      throws Exception {
    int charId = 7001;
    long accountId = 8001L;
    seedCharacter(dao.database(), charId, "LedgerChar", 500_000L);
    seedAccount(dao.database(), accountId, 1_000);

    // 3a. Valid guild gold debit -> 100% double-entry conservation
    boolean goldDebited = dao.runAtomic(true,
        conn -> L087_GuildRewardCapAndLedgerGuard.debitCharacterGoldWithLedger(
            conn, charId, 120_000L, 0x1081, "guild_rename", "l087:gold:rename:1"));
    check(goldDebited, "valid guild gold debit must succeed");
    check(readCharacterGold(dao.database(), charId) == 380_000L, "gold after debit must be 380000");

    // 3b. Insufficient gold & overflow cost -> rejected with 0 extra ledger rows
    boolean goldShort = dao.runAtomic(true,
        conn -> L087_GuildRewardCapAndLedgerGuard.debitCharacterGoldWithLedger(
            conn, charId, 999_999L, 0x1081, "guild_rename", "l087:gold:short:1"));
    boolean goldOverflow = dao.runAtomic(true,
        conn -> L087_GuildRewardCapAndLedgerGuard.debitCharacterGoldWithLedger(
            conn, charId, (long) Integer.MAX_VALUE + 1L, 0x1081, "guild_rename", "l087:gold:ovf:1"));
    check(!goldShort && !goldOverflow, "insufficient or overflow gold debit must return false");
    check(readCharacterGold(dao.database(), charId) == 380_000L, "gold unchanged after failed debits");

    // 3c. Duplicate request_key rolls back gold debit atomically
    boolean dupGoldRejected = false;
    try {
      dao.runAtomic(true,
          conn -> L087_GuildRewardCapAndLedgerGuard.debitCharacterGoldWithLedger(
              conn, charId, 10_000L, 0x1081, "guild_rename", "l087:gold:rename:1"));
    } catch (BusinessRejectionException expected) {
      dupGoldRejected = true;
    }
    check(dupGoldRejected, "duplicate gold request_key must throw BusinessRejectionException");
    check(readCharacterGold(dao.database(), charId) == 380_000L,
        "gold must roll back on duplicate request_key");

    // Verify GOLD double-entry ledger balance & conservation
    verifyLedgerConservation(dao.database(), "character:" + charId, "system:guild_rename",
        "GOLD", 120_000L, 380_000L);

    // 3d. Valid cash deduction via Database WriteTxn overload + Connection overload
    boolean cashOk1 = L087_GuildRewardCapAndLedgerGuard.deductCashWithLedger(
        dao.database(), accountId, 300, 0x1082, "cash_shop_debit", "l087:cash:1");
    check(cashOk1, "valid cash deduction via Database overload must succeed");
    check(readAccountCash(dao.database(), accountId) == 700, "cash_point must be 700");

    boolean cashOk2 = dao.runAtomic(true,
        conn -> L087_GuildRewardCapAndLedgerGuard.deductCashWithLedger(
            conn, accountId, 200, 0x1082, "cash_shop_debit", "l087:cash:2"));
    check(cashOk2, "valid cash deduction via Connection overload must succeed");
    check(readAccountCash(dao.database(), accountId) == 500, "cash_point must be 500");

    // 3e. Insufficient cash & non-positive cash -> rejected with 0 extra ledger rows
    check(!L087_GuildRewardCapAndLedgerGuard.deductCashWithLedger(dao.database(), accountId, 501),
        "insufficient cash deduction must return false");
    check(!L087_GuildRewardCapAndLedgerGuard.deductCashWithLedger(dao.database(), accountId, 0),
        "zero cash deduction must return false");
    check(readAccountCash(dao.database(), accountId) == 500, "cash_point unchanged after failed debits");

    // 3f. Duplicate cash request_key rolls back account.cash_point atomically
    boolean dupCashRejected = false;
    try {
      L087_GuildRewardCapAndLedgerGuard.deductCashWithLedger(
          dao.database(), accountId, 50, 0x1082, "cash_shop_debit", "l087:cash:1");
    } catch (BusinessRejectionException expected) {
      dupCashRejected = true;
    }
    check(dupCashRejected, "duplicate cash request_key must throw BusinessRejectionException");
    check(readAccountCash(dao.database(), accountId) == 500,
        "cash_point must roll back on duplicate request_key");

    // Verify CASH_POINT double-entry ledger balance & conservation
    verifyLedgerConservation(dao.database(), "account:" + accountId, "system:cash_shop_debit",
        "CASH_POINT", 500L, 500L);

    System.out.println(
        "[GUARDED LEDGER] goldDebit=120000 balanceAfter=380000 sumDelta=0 | cashDebit=500 balanceAfter=500 sumDelta=0 | dupKeyRollback=OK");
  }

  /**
   * Section 4: Verify mapSiegeRewardErrorResult maps both NOT_OCCUPIED and ZONE_NOT_OCCUPIED to 5.
   */
  private static void verifySiegeRewardErrorCodeAlignment() {
    check(L087_GuildRewardCapAndLedgerGuard.mapSiegeRewardErrorResult("NOT_OCCUPIED") == 5,
        "NOT_OCCUPIED must map to Result=5");
    check(L087_GuildRewardCapAndLedgerGuard.mapSiegeRewardErrorResult("ZONE_NOT_OCCUPIED") == 5,
        "ZONE_NOT_OCCUPIED must map to Result=5");
    check(L087_GuildRewardCapAndLedgerGuard.mapSiegeRewardErrorResult("ALREADY_CLAIMED") == 4,
        "ALREADY_CLAIMED must map to Result=4");
    check(L087_GuildRewardCapAndLedgerGuard.mapSiegeRewardErrorResult("NOT_ATTENDED") == 3,
        "NOT_ATTENDED must map to Result=3");
    check(L087_GuildRewardCapAndLedgerGuard.mapSiegeRewardErrorResult("UNKNOWN") == 2,
        "UNKNOWN must map to Result=2");
    check(L087_GuildRewardCapAndLedgerGuard.mapSiegeRewardErrorResult(null) == 2,
        "null must map to Result=2");

    System.out.println(
        "[GUARDED SIEGE ERROR MAP] NOT_OCCUPIED=5 ZONE_NOT_OCCUPIED=5 ALREADY_CLAIMED=4 NOT_ATTENDED=3 DEFAULT=2");
  }

  private static void verifyLedgerConservation(
      Database db,
      String sourceAccount,
      String sinkAccount,
      String assetType,
      long expectedTotalDebited,
      long expectedFinalBalance)
      throws SQLException {
    try (Connection conn = db.open()) {
      String sumSql = "SELECT COALESCE(SUM(delta_amount), 0), COUNT(*) "
          + "FROM economy_double_entry_journal WHERE source_account=? AND asset_type=?";
      try (PreparedStatement ps = conn.prepareStatement(sumSql)) {
        ps.setString(1, sourceAccount);
        ps.setString(2, assetType);
        try (ResultSet rs = ps.executeQuery()) {
          check(rs.next(), "ledger rows missing for " + sourceAccount);
          long netDelta = rs.getLong(1);
          int rowCount = rs.getInt(2);
          check(netDelta == 0L, "double-entry sum must be 0, got " + netDelta);
          check(rowCount >= 2 && rowCount % 2 == 0, "double-entry rows must be even, got " + rowCount);
        }
      }

      String debitSql = "SELECT COALESCE(SUM(-delta_amount), 0) "
          + "FROM economy_double_entry_journal WHERE source_account=? AND asset_type=? AND side=-1";
      try (PreparedStatement ps = conn.prepareStatement(debitSql)) {
        ps.setString(1, sourceAccount);
        ps.setString(2, assetType);
        try (ResultSet rs = ps.executeQuery()) {
          check(rs.next() && rs.getLong(1) == expectedTotalDebited,
              "ledger total debited mismatch for " + sourceAccount);
        }
      }

      String lastBalSql = "SELECT balance_after FROM economy_double_entry_journal "
          + "WHERE source_account=? AND asset_type=? AND side=-1 ORDER BY tx_id DESC, pair_no DESC LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(lastBalSql)) {
        ps.setString(1, sourceAccount);
        ps.setString(2, assetType);
        try (ResultSet rs = ps.executeQuery()) {
          check(rs.next() && rs.getLong(1) == expectedFinalBalance,
              "ledger balance_after mismatch for " + sourceAccount);
        }
      }

      String sysSql = "SELECT balance FROM economy_system_account WHERE account=? AND asset=?";
      try (PreparedStatement ps = conn.prepareStatement(sysSql)) {
        ps.setString(1, sinkAccount);
        ps.setString(2, assetType);
        try (ResultSet rs = ps.executeQuery()) {
          check(rs.next() && rs.getLong(1) == expectedTotalDebited,
              "system sink account balance mismatch for " + sinkAccount);
        }
      }
    }
  }

  private static void seedBaseTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS account ("
          + "id INTEGER PRIMARY KEY, cash_point INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS game_character ("
          + "id INTEGER PRIMARY KEY, name TEXT NOT NULL DEFAULT '', "
          + "level INTEGER NOT NULL DEFAULT 70, gold INTEGER NOT NULL DEFAULT 0, "
          + "dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS game_guild ("
          + "id INTEGER PRIMARY KEY, name TEXT NOT NULL DEFAULT '', "
          + "level INTEGER NOT NULL DEFAULT 5, novice INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member ("
          + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL DEFAULT 'NORMAL', PRIMARY KEY (guild_id, character_id))");
    }
  }

  private static void seedAccount(Database db, long accountId, int cashPoint) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO account(id, cash_point) VALUES(?, ?)")) {
      ps.setLong(1, accountId);
      ps.setInt(2, cashPoint);
      ps.executeUpdate();
    }
  }

  private static void seedGuild(Database db, int guildId, String name, int level, int novice)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO game_guild(id, name, level, novice) VALUES(?, ?, ?, ?)")) {
      ps.setInt(1, guildId);
      ps.setString(2, name);
      ps.setInt(3, level);
      ps.setInt(4, novice);
      ps.executeUpdate();
    }
  }

  private static void seedCharacter(Database db, int charId, String name, long gold)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO game_character(id, name, level, gold, dia) VALUES(?, ?, 70, ?, 0)")) {
      ps.setInt(1, charId);
      ps.setString(2, name);
      ps.setLong(3, gold);
      ps.executeUpdate();
    }
  }

  private static void setGuildMembership(Database db, int guildId, int charId, String grade)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO guild_member(guild_id, character_id, grade) VALUES(?, ?, ?)")) {
      ps.setInt(1, guildId);
      ps.setInt(2, charId);
      ps.setString(3, grade);
      ps.executeUpdate();
    }
  }

  private static void seedBossMemberProgress(
      Database db, int guildId, int charId, int highestCleared, int rewardedLevel, long nowMs)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO guild_boss_member_progress("
                + "guild_id, character_id, boss_point, rewarded_level, highest_cleared_stage_level, "
                + "last_reward_reacquisitionable, updated_at) VALUES(?, ?, 100, ?, ?, 0, ?)")) {
      ps.setInt(1, guildId);
      ps.setInt(2, charId);
      ps.setInt(3, rewardedLevel);
      ps.setInt(4, highestCleared);
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }

  private static long readCharacterGold(Database db, int charId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character not found: " + charId);
        return rs.getLong(1);
      }
    }
  }

  private static int readAccountCash(Database db, long accountId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT cash_point FROM account WHERE id=?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "account not found: " + accountId);
        return rs.getInt(1);
      }
    }
  }

  private static int readWeeklyBossRewardedLevel(Database db, int charId, String weekKey)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT max_rewarded_level FROM guild_boss_character_weekly_reward "
                + "WHERE character_id=? AND week_key=?")) {
      ps.setInt(1, charId);
      ps.setString(2, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readMemberBossRewardedLevel(Database db, int guildId, int charId)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT rewarded_level FROM guild_boss_member_progress "
                + "WHERE guild_id=? AND character_id=?")) {
      ps.setInt(1, guildId);
      ps.setInt(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static byte[] encodeU32(int value) {
    return new PacketWriter().u32(Integer.toUnsignedLong(value)).toByteArray();
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void deleteRecursive(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup
    }
  }
}
