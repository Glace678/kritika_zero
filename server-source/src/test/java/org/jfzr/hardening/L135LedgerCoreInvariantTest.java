/* 【模块职责】验证 L135 统一账本前置入参校验、账户非空约束、空封包防御与五万笔随机流水试算平衡。
 * 【上游入口与下游输出】独立创建临时 SQLite 库调用 UnifiedGameLedgerRepository 与 EconomyEnvelope，核对账实偏差为 0。
 * 【线程模型与不变量】单线程隔离临时库运行；被拒调用不得改写系统账户，50,000 笔随机混合流水借贷与余额恒平。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 javac 与 java -Djfzr.economy.unifiedLedger=true 执行本类 main 方法。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L135LedgerCoreInvariantTest {
  private static final int TRIAL_OPERATIONS = 50_000;
  private static final int BATCH_SIZE = 1_000;
  private static final int PLAYER_COUNT = 20;
  private static final long INITIAL_GOLD = 1_000_000_000L;
  private static final long INITIAL_DIA = 100_000_000L;
  private static final String ITEM_STONE = "ITEM:EnhanceStone";
  private static final String ITEM_MAT = "ITEM:DisassemblyDust";
  private static final String ITEM_POTION = "ITEM:ShopPotion";

  private L135LedgerCoreInvariantTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l135-ledger-invariant-");
    try {
      verifyPreValidationAndSchema(tempDir.resolve("validation.db"));
      verifyEconomyEnvelopeNullPacket();
      long pairs = verifyFiftyThousandTrialBalance(tempDir.resolve("trial_balance.db"));
      System.out.printf("PASS L135LedgerCoreInvariantTest operations=%d pairs=%d discrepancy=0%n",
          TRIAL_OPERATIONS, pairs);
    } finally {
      cleanup(tempDir);
    }
  }

  private static Connection openDb(Path dbPath) throws SQLException {
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
    try (Statement st = conn.createStatement()) {
      st.execute("PRAGMA foreign_keys = ON");
      st.execute("PRAGMA journal_mode = WAL");
      st.execute("PRAGMA synchronous = NORMAL");
    }
    return conn;
  }

  private static void verifyPreValidationAndSchema(Path dbPath) throws SQLException {
    try (Connection conn = openDb(dbPath)) {
      conn.setAutoCommit(false);
      var seed = new UnifiedGameLedgerRepository(conn, 0x1001, "seed-init");
      seed.consume(1L, "shop", "GOLD", 0L, 500L, 9500L);
      seed.fee("escrow:seed", 25L);
      seed.forfeitToOrphanEscrow("escrow:orphan", "GOLD", 10L);
      conn.commit();

      verifySystemRejections(conn);
      verifyAccountSystemRejections(conn);
      verifyTransferRejections(conn);
      verifyDuplicateRequestKey(conn);
      verifyDirectSqlBlankAccountCheck(conn);
    }
  }

  private static void verifyAccountSystemRejections(Connection conn) throws SQLException {
    long journalBefore = scalar(conn, "SELECT COUNT(*) FROM economy_double_entry_journal");
    Map<String, Long> sysBefore = readSystemAccounts(conn);

    var ledger = new UnifiedGameLedgerRepository(conn, 0x1004, "reject-account-batch");
    expectRejection(() -> ledger.consumeAccount(1L, "cash_shop", "CASH_POINT", -500L, 1000L), "consumeAccount(-500)");
    expectRejection(() -> ledger.consumeAccount(1L, "cash_shop", "CASH_POINT", 0L, 1000L), "consumeAccount(0)");
    expectRejection(() -> ledger.consumeAccount(1L, "cash_shop", "CASH_POINT", Long.MIN_VALUE, 1000L), "consumeAccount(MIN_VALUE)");
    expectRejection(() -> ledger.consumeAccount(1L, "cash_shop", "CASH_POINT", Integer.MAX_VALUE + 1L, 1000L), "consumeAccount(overflow)");
    expectRejection(() -> ledger.consumeAccount(0L, "cash_shop", "CASH_POINT", 100L, 1000L), "consumeAccount(accountId=0)");
    expectRejection(() -> ledger.consumeAccount(-1L, "cash_shop", "CASH_POINT", 100L, 1000L), "consumeAccount(accountId=-1)");
    expectRejection(() -> ledger.consumeAccount(1L, null, "CASH_POINT", 100L, 1000L), "consumeAccount(null sink)");
    expectRejection(() -> ledger.consumeAccount(1L, "", "CASH_POINT", 100L, 1000L), "consumeAccount(empty sink)");
    expectRejection(() -> ledger.consumeAccount(1L, "   ", "CASH_POINT", 100L, 1000L), "consumeAccount(blank sink)");
    expectRejection(() -> ledger.consumeAccount(1L, "cash_shop", null, 100L, 1000L), "consumeAccount(null asset)");
    expectRejection(() -> ledger.consumeAccount(1L, "cash_shop", "", 100L, 1000L), "consumeAccount(empty asset)");
    expectRejection(() -> ledger.consumeAccount(1L, "cash_shop", "   ", 100L, 1000L), "consumeAccount(blank asset)");

    expectRejection(() -> ledger.grantAccount(1L, "stage_clear", "CASH_POINT", Long.MIN_VALUE, 1000L), "grantAccount(MIN_VALUE)");
    expectRejection(() -> ledger.grantAccount(1L, "stage_clear", "CASH_POINT", -1L, 1000L), "grantAccount(-1)");
    expectRejection(() -> ledger.grantAccount(1L, "stage_clear", "CASH_POINT", 0L, 1000L), "grantAccount(0)");
    expectRejection(() -> ledger.grantAccount(1L, "stage_clear", "CASH_POINT", Integer.MAX_VALUE + 1L, 1000L), "grantAccount(overflow)");
    expectRejection(() -> ledger.grantAccount(0L, "stage_clear", "CASH_POINT", 50L, 1000L), "grantAccount(accountId=0)");
    expectRejection(() -> ledger.grantAccount(-5L, "stage_clear", "CASH_POINT", 50L, 1000L), "grantAccount(accountId=-5)");
    expectRejection(() -> ledger.grantAccount(1L, null, "CASH_POINT", 50L, 1000L), "grantAccount(null source)");
    expectRejection(() -> ledger.grantAccount(1L, "", "CASH_POINT", 50L, 1000L), "grantAccount(empty source)");
    expectRejection(() -> ledger.grantAccount(1L, "   ", "CASH_POINT", 50L, 1000L), "grantAccount(blank source)");
    expectRejection(() -> ledger.grantAccount(1L, "stage_clear", null, 50L, 1000L), "grantAccount(null asset)");
    expectRejection(() -> ledger.grantAccount(1L, "stage_clear", "", 50L, 1000L), "grantAccount(empty asset)");
    expectRejection(() -> ledger.grantAccount(1L, "stage_clear", "   ", 50L, 1000L), "grantAccount(blank asset)");

    Map<String, Long> sysInTx = readSystemAccounts(conn);
    check(sysBefore.equals(sysInTx), "economy_system_account mutated in-tx on rejected account call: " + sysInTx);
    long journalInTx = scalar(conn, "SELECT COUNT(*) FROM economy_double_entry_journal");
    check(journalBefore == journalInTx, "journal mutated in-tx on rejected account call");
    conn.rollback();

    Map<String, Long> sysAfter = readSystemAccounts(conn);
    check(sysBefore.equals(sysAfter), "economy_system_account mutated after rollback on rejected account call: " + sysAfter);
    long journalAfter = scalar(conn, "SELECT COUNT(*) FROM economy_double_entry_journal");
    check(journalBefore == journalAfter, "journal mutated after rollback on rejected account call");
  }

  private static void verifySystemRejections(Connection conn) throws SQLException {
    long journalBefore = scalar(conn, "SELECT COUNT(*) FROM economy_double_entry_journal");
    Map<String, Long> sysBefore = readSystemAccounts(conn);

    var ledger = new UnifiedGameLedgerRepository(conn, 0x1002, "reject-batch");
    expectRejection(() -> ledger.consume(1L, "shop", "GOLD", 0L, -500L, 1000L), "consume(-500)");
    expectRejection(() -> ledger.consume(1L, "shop", "GOLD", 0L, 0L, 1000L), "consume(0)");
    expectRejection(() -> ledger.consume(1L, "shop", "GOLD", 0L, Integer.MAX_VALUE + 1L, 1000L), "consume(overflow)");
    expectRejection(() -> ledger.consume(0L, "shop", "GOLD", 0L, 100L, 1000L), "consume(owner=0)");
    expectRejection(() -> ledger.consume(1L, "   ", "GOLD", 0L, 100L, 1000L), "consume(blank sink)");
    expectRejection(() -> ledger.grant(1L, "quest", "GOLD", 0L, Long.MIN_VALUE, 1000L), "grant(MIN_VALUE)");
    expectRejection(() -> ledger.grant(1L, "quest", "GOLD", 0L, -1L, 1000L), "grant(-1)");
    expectRejection(() -> ledger.grant(0L, "quest", "GOLD", 0L, 100L, 1000L), "grant(owner=0)");
    expectRejection(() -> ledger.grant(1L, "", "GOLD", 0L, 100L, 1000L), "grant(blank source)");
    expectRejection(() -> ledger.fee("escrow:1", 0L), "fee(0)");
    expectRejection(() -> ledger.fee("escrow:1", -10L), "fee(-10)");
    expectRejection(() -> ledger.fee("", 10L), "fee(empty escrow)");
    expectRejection(() -> ledger.forfeitToOrphanEscrow("escrow:1", "GOLD", 0L), "forfeit(0)");
    expectRejection(() -> ledger.forfeitToOrphanEscrow("escrow:1", "GOLD", -5L), "forfeit(-5)");
    expectRejection(() -> ledger.forfeitToOrphanEscrow("  ", "GOLD", 5L), "forfeit(blank escrow)");
    conn.rollback();

    Map<String, Long> sysAfter = readSystemAccounts(conn);
    check(sysBefore.equals(sysAfter), "economy_system_account mutated on rejected call: " + sysAfter);
    long journalAfter = scalar(conn, "SELECT COUNT(*) FROM economy_double_entry_journal");
    check(journalBefore == journalAfter, "journal mutated on rejected call");
  }

  private static void verifyTransferRejections(Connection conn) throws SQLException {
    var ledger = new UnifiedGameLedgerRepository(conn, 0x1003, "transfer-reject");
    expectRejection(() -> ledger.transfer("", "character:1", "GOLD", 0L, 10L, 0L, 10L), "empty source");
    expectRejection(() -> ledger.transfer("   ", "character:1", "GOLD", 0L, 10L, 0L, 10L), "blank source");
    expectRejection(() -> ledger.transfer("character:1", "", "GOLD", 0L, 10L, 0L, 10L), "empty sink");
    expectRejection(() -> ledger.transfer("character:1", "  ", "GOLD", 0L, 10L, 0L, 10L), "blank sink");
    expectRejection(() -> ledger.transfer(null, "character:1", "GOLD", 0L, 10L, 0L, 10L), "null source");
    expectRejection(() -> ledger.transfer("character:1", null, "GOLD", 0L, 10L, 0L, 10L), "null sink");
    expectRejection(() -> ledger.transfer("character:1", "character:1", "GOLD", 0L, 10L, 0L, 10L), "self transfer");
    expectRejection(() -> ledger.transfer("character:1", "character:2", "GOLD", 0L, 0L, 0L, 0L), "zero units");
    conn.rollback();
  }

  private static void verifyDuplicateRequestKey(Connection conn) throws SQLException {
    expectRejection(() -> new UnifiedGameLedgerRepository(conn, 0x1001, "seed-init"), "duplicate request_key");
    conn.rollback();
  }

  private static void verifyDirectSqlBlankAccountCheck(Connection conn) throws SQLException {
    String insertTx = "INSERT INTO economy_ledger_tx(timestamp_ms,reason_opcode,request_key) VALUES(1,1,'raw-check') RETURNING tx_id";
    long txId = scalar(conn, insertTx);
    String insertJournal = """
        INSERT INTO economy_double_entry_journal
          (tx_id,timestamp_ms,source_account,sink_account,asset_type,item_uid,
           delta_amount,reason_opcode,balance_after,pair_no,side)
        VALUES (?,1,?,?,'GOLD',0,-10,1,0,1,-1),(?,1,?,?,'GOLD',0,10,1,10,1,1)
        """;
    expectSqlFailure(conn, insertJournal, txId, "", "character:1", "empty source_account CHECK");
    expectSqlFailure(conn, insertJournal, txId, "   ", "character:1", "whitespace source_account CHECK");
    expectSqlFailure(conn, insertJournal, txId, "character:1", "", "empty sink_account CHECK");
    expectSqlFailure(conn, insertJournal, txId, "character:1", "   ", "whitespace sink_account CHECK");
    conn.rollback();
  }

  private static void expectSqlFailure(
      Connection conn, String sql, long txId, String source, String sink, String label) {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, txId);
      ps.setString(2, source);
      ps.setString(3, sink);
      ps.setLong(4, txId);
      ps.setString(5, source);
      ps.setString(6, sink);
      ps.executeUpdate();
    } catch (SQLException expected) {
      return;
    }
    throw new AssertionError("Expected SQLite CHECK failure for " + label);
  }

  private static void verifyEconomyEnvelopeNullPacket() {
    Session valid = new Session("l135-test", null, null);
    valid.account("tester");
    valid.characterId(1);
    check(EconomyEnvelope.body(valid, null, 0, 16) == null, "null packet should return null without NPE");
    check(EconomyEnvelope.body(null, null, 0, 16) == null, "null session and packet should return null");
    check(EconomyEnvelope.body(valid, new Packet(0x1000, null), 0, 16) == null, "null body should return null");
  }

  private static long verifyFiftyThousandTrialBalance(Path dbPath) throws SQLException {
    Random rng = new Random(20261230L);
    Map<String, Long> balances = new HashMap<>();
    long nextUid = 10_000L;
    long totalPairs = 0L;

    try (Connection conn = openDb(dbPath)) {
      conn.setAutoCommit(false);
      seedPlayers(conn, balances);
      conn.commit();

      for (int op = 0; op < TRIAL_OPERATIONS; op++) {
        int kind = rng.nextInt(5);
        int actor = 1 + rng.nextInt(PLAYER_COUNT);
        int peer = 1 + ((actor + rng.nextInt(PLAYER_COUNT - 1)) % PLAYER_COUNT);
        var ledger = new UnifiedGameLedgerRepository(conn, 0x2000 + kind, "op-" + op);
        totalPairs += executeMixedOp(ledger, balances, rng, kind, actor, peer, op, ++nextUid);
        if ((op + 1) % BATCH_SIZE == 0) {
          conn.commit();
        }
      }
      conn.commit();
      reconcileTrialBalance(conn, balances, totalPairs);
    }
    return totalPairs;
  }

  private static void seedPlayers(Connection conn, Map<String, Long> balances) throws SQLException {
    var seed = new UnifiedGameLedgerRepository(conn, 0x1FFF, "trial-seed");
    for (int id = 1; id <= PLAYER_COUNT; id++) {
      String player = UnifiedGameLedgerRepository.player(id);
      seed.grant(id, "genesis", "GOLD", 0L, INITIAL_GOLD, INITIAL_GOLD);
      addBalance(balances, player, "GOLD", INITIAL_GOLD);
      addBalance(balances, "system:genesis", "GOLD", -INITIAL_GOLD);

      seed.grant(id, "genesis", "DIA", 0L, INITIAL_DIA, INITIAL_DIA);
      addBalance(balances, player, "DIA", INITIAL_DIA);
      addBalance(balances, "system:genesis", "DIA", -INITIAL_DIA);
    }
  }

  private static long executeMixedOp(
      UnifiedGameLedgerRepository ledger, Map<String, Long> balances, Random rng,
      int kind, int actor, int peer, int op, long uid) throws SQLException {
    String a = UnifiedGameLedgerRepository.player(actor);
    String b = UnifiedGameLedgerRepository.player(peer);
    if (kind == 0) {
      long gold = 1 + rng.nextInt(500);
      long fee = 1 + rng.nextInt(10);
      long aGold = addBalance(balances, a, "GOLD", -gold);
      long bGold = addBalance(balances, b, "GOLD", gold);
      ledger.transfer(a, b, "GOLD", 0L, gold, aGold, bGold);
      long aDia = addBalance(balances, a, "DIA", -fee);
      String escrow = "escrow:trade:" + op;
      ledger.transfer(a, escrow, "DIA", 0L, fee, aDia, fee);
      ledger.fee(escrow, fee);
      addBalance(balances, "system:trade_fee", "DIA", fee);
      return 3L;
    }
    if (kind == 1) {
      long price = 10 + rng.nextInt(1000);
      long fee = Math.max(1L, price / 20L);
      String escrow = "escrow:auction:" + op;
      long bDia = addBalance(balances, b, "DIA", -(price + fee));
      ledger.transfer(b, escrow, "DIA", 0L, price + fee, bDia, price + fee);
      long aDia = addBalance(balances, a, "DIA", price);
      ledger.transfer(escrow, a, "DIA", 0L, price, fee, aDia);
      if (op % 7 == 0) {
        ledger.forfeitToOrphanEscrow(escrow, "DIA", fee);
        addBalance(balances, "system:orphan_escrow", "DIA", fee);
      } else {
        ledger.fee(escrow, fee);
        addBalance(balances, "system:trade_fee", "DIA", fee);
      }
      return 3L;
    }
    if (kind == 2) {
      long cost = 50 + rng.nextInt(500);
      long aGold = addBalance(balances, a, "GOLD", -cost);
      ledger.consume(actor, "enhance", "GOLD", 0L, cost, aGold);
      addBalance(balances, "system:enhance", "GOLD", cost);
      return 1L;
    }
    if (kind == 3) {
      long price = 20 + rng.nextInt(300);
      long qty = 1 + rng.nextInt(5);
      long aGold = addBalance(balances, a, "GOLD", -price);
      ledger.consume(actor, "shop", "GOLD", 0L, price, aGold);
      addBalance(balances, "system:shop", "GOLD", price);
      long aPotion = addBalance(balances, a, ITEM_POTION, qty);
      ledger.grant(actor, "shop", ITEM_POTION, uid, qty, aPotion);
      addBalance(balances, "system:shop", ITEM_POTION, -qty);
      return 2L;
    }
    long qty = 1 + rng.nextInt(3);
    long goldYield = 15 + rng.nextInt(200);
    long aStone = addBalance(balances, a, ITEM_STONE, qty);
    ledger.grant(actor, "drop", ITEM_STONE, uid, qty, aStone);
    addBalance(balances, "system:drop", ITEM_STONE, -qty);
    long aStoneAfter = addBalance(balances, a, ITEM_STONE, -qty);
    ledger.consume(actor, "disassembly", ITEM_STONE, uid, qty, aStoneAfter);
    addBalance(balances, "system:disassembly", ITEM_STONE, qty);
    long aGold = addBalance(balances, a, "GOLD", goldYield);
    ledger.grant(actor, "disassembly", "GOLD", 0L, goldYield, aGold);
    addBalance(balances, "system:disassembly", "GOLD", -goldYield);
    long aMat = addBalance(balances, a, ITEM_MAT, qty);
    ledger.grant(actor, "disassembly", ITEM_MAT, uid + 1_000_000L, qty, aMat);
    addBalance(balances, "system:disassembly", ITEM_MAT, -qty);
    return 4L;
  }

  private static void reconcileTrialBalance(
      Connection conn, Map<String, Long> expected, long totalPairs) throws SQLException {
    long seededPairs = PLAYER_COUNT * 2L;
    long expectedRows = (totalPairs + seededPairs) * 2L;
    check(scalar(conn, "SELECT COUNT(*) FROM economy_double_entry_journal") == expectedRows,
        "journal row count mismatch");
    check(scalar(conn, "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal") == 0L,
        "global trial balance discrepancy != 0");
    check(scalar(conn, """
        SELECT COUNT(*) FROM (
          SELECT asset_type FROM economy_double_entry_journal
          GROUP BY asset_type HAVING SUM(delta_amount) <> 0
        )
        """) == 0L, "per-asset trial balance discrepancy != 0");
    check(scalar(conn, """
        SELECT COUNT(*) FROM (
          SELECT tx_id, pair_no FROM economy_double_entry_journal
          GROUP BY tx_id, pair_no
          HAVING COUNT(*) <> 2 OR SUM(delta_amount) <> 0 OR SUM(side) <> 0
            OR COUNT(DISTINCT asset_type) <> 1 OR COUNT(DISTINCT item_uid) <> 1
            OR COUNT(DISTINCT source_account) <> 1 OR COUNT(DISTINCT sink_account) <> 1
        )
        """) == 0L, "pair-level double-entry invariant violated");
    check(scalar(conn, "SELECT COUNT(*) FROM pragma_foreign_key_check") == 0L, "foreign key check failed");

    Map<String, Long> actual = readJournalBalances(conn);
    for (Map.Entry<String, Long> entry : expected.entrySet()) {
      long diff = actual.getOrDefault(entry.getKey(), 0L) - entry.getValue();
      check(diff == 0L, "account discrepancy for " + entry.getKey() + ": diff=" + diff);
    }
    for (Map.Entry<String, Long> entry : actual.entrySet()) {
      long diff = entry.getValue() - expected.getOrDefault(entry.getKey(), 0L);
      check(diff == 0L, "unexpected account balance for " + entry.getKey() + ": diff=" + diff);
    }

    Map<String, Long> sysTable = readSystemAccounts(conn);
    for (Map.Entry<String, Long> entry : sysTable.entrySet()) {
      long journalVal = actual.getOrDefault(entry.getKey(), 0L);
      check(entry.getValue() == journalVal,
          "system account table vs journal mismatch for " + entry.getKey()
              + ": table=" + entry.getValue() + " journal=" + journalVal);
    }
  }

  private static Map<String, Long> readJournalBalances(Connection conn) throws SQLException {
    Map<String, Long> result = new HashMap<>();
    String sql = """
        SELECT account, asset_type, SUM(delta) FROM (
          SELECT source_account AS account, asset_type, delta_amount AS delta
          FROM economy_double_entry_journal WHERE side = -1
          UNION ALL
          SELECT sink_account AS account, asset_type, delta_amount AS delta
          FROM economy_double_entry_journal WHERE side = 1
        ) GROUP BY account, asset_type
        """;
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        result.put(key(rs.getString(1), rs.getString(2)), rs.getLong(3));
      }
    }
    return result;
  }

  private static Map<String, Long> readSystemAccounts(Connection conn) throws SQLException {
    Map<String, Long> result = new HashMap<>();
    String sql = "SELECT account, asset, balance FROM economy_system_account";
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        result.put(key(rs.getString(1), rs.getString(2)), rs.getLong(3));
      }
    }
    return result;
  }

  private static long addBalance(Map<String, Long> balances, String account, String asset, long delta) {
    long next = balances.getOrDefault(key(account, asset), 0L) + delta;
    balances.put(key(account, asset), next);
    return next;
  }

  private static String key(String account, String asset) {
    return account + "|" + asset;
  }

  private static long scalar(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "expected scalar row");
      return rs.getLong(1);
    }
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws SQLException;
  }

  private static void expectRejection(SqlAction action, String label) throws SQLException {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException for " + label);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void cleanup(Path dir) {
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}
