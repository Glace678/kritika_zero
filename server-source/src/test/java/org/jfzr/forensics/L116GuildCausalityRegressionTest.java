/* 【模块职责】验证 L116EscrowHopFolder 公会金库存取时间因果过滤与投影边时间戳修正，覆盖先取后存、先存后取与交错存取三类边界。
 * 【上游入口与下游输出】在临时只读 SQLite 账本中构造公会存取流水，串联 L116LedgerReadOnlyAdapter 与 L116RmtFlowGraphEngine 断言零误报与正常召回。
 * 【线程模型与不变量】单线程隔离临时只读库测试，不触碰生产数据库，所有断言保持确定性零副作用。
 * 【安全修改指南】运行 python3 server-source/build.py 后使用 javac+java 执行 org.jfzr.forensics.L116GuildCausalityRegressionTest。
 */

package org.jfzr.forensics;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.jfzr.forensics.L116ForensicsModels.ForensicsReport;
import org.jfzr.forensics.L116ForensicsModels.TransferEvent;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.AccountTransferEdge;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.Channel;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.GuildRelayAlert;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.LedgerSnapshot;

public final class L116GuildCausalityRegressionTest {
  private static final long BASE_MS = 1_800_000_000_000L;
  private static final long ONE_HOUR_MS = 3_600_000L;
  private static final long TEN_MIN_MS = 600_000L;
  private static int checks;

  private L116GuildCausalityRegressionTest() {}

  public static void main(String[] args) throws Exception {
    testWithdrawBeforeDepositZeroFalsePositive();
    testDepositBeforeWithdrawDetectsRelayAndStarHub();
    testInterleavedDepositsAndWithdrawalsCausality();
    testUnorderedTransfersStillEnforceCausality();
    System.out.printf("PASS L116GuildCausalityRegressionTest checks=%d%n", checks);
  }

  private static void testWithdrawBeforeDepositZeroFalsePositive() throws Exception {
    long withdrawTs = BASE_MS + 1_000L;
    Path dbFile = createSeededDb(conn -> {
      insertChar(conn, 100, "Innocent", 100);
      long txW = insertTx(conn, withdrawTs, 0x7002, "guild:withdraw:100");
      insertPair(conn, txW, withdrawTs, "guild:77", "character:100", "GOLD", 0, 150_000L, 0x7002, 1);
      for (int i = 1; i <= 15; i++) {
        long accId = 200L + i;
        long depTs = withdrawTs + ONE_HOUR_MS + i * 1_000L;
        insertChar(conn, accId, "Donor" + i, accId);
        long txD = insertTx(conn, depTs, 0x7001, "guild:deposit:" + accId);
        insertPair(conn, txD, depTs, "character:" + accId, "guild:77", "GOLD", 0, 10_000L, 0x7001, 1);
      }
    });
    try (Connection ro = openReadOnly(dbFile)) {
      LedgerSnapshot snap = L116LedgerReadOnlyAdapter.readWindow(ro, BASE_MS, BASE_MS + 2 * ONE_HOUR_MS);
      List<AccountTransferEdge> projected = snap.accountLevelEdges();
      long backwardProjectedEdges = projected.stream()
          .filter(e -> e.toNode().equals("account:100") && e.fromNode().startsWith("account:"))
          .count();
      ForensicsReport report = L116RmtFlowGraphEngine.analyze(toTransferEvents(projected));
      check(backwardProjectedEdges == 0L,
          "Withdraw-before-deposit must emit 0 backward projected edges, got " + backwardProjectedEdges);
      check(snap.guildRelays().isEmpty(),
          "Withdraw-before-deposit must emit 0 guildRelays, got " + snap.guildRelays().size());
      check(report.starHubs().isEmpty(),
          "Withdraw-before-deposit must emit 0 starHubs, got " + report.starHubs().size());
      boolean preservedRawOutflow = projected.stream().anyMatch(e ->
          e.fromNode().equals("guild:77") && e.toNode().equals("account:100")
              && e.amount() == 150_000L && e.timestampMs() == withdrawTs);
      check(preservedRawOutflow, "Original guild->account:100 edge preserved with outflow timestamp");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testDepositBeforeWithdrawDetectsRelayAndStarHub() throws Exception {
    long withdrawTs = BASE_MS + TEN_MIN_MS + 1_000L;
    Path dbFile = createSeededDb(conn -> {
      for (int i = 1; i <= 15; i++) {
        long accId = 300L + i;
        long depTs = BASE_MS + i * 1_000L;
        insertChar(conn, accId, "Farmer" + i, accId);
        long txD = insertTx(conn, depTs, 0x7001, "guild:farm:dep:" + accId);
        insertPair(conn, txD, depTs, "character:" + accId, "guild:88", "GOLD", 0, 10_000L, 0x7001, 1);
      }
      insertChar(conn, 900, "Warehouse", 900);
      long txW = insertTx(conn, withdrawTs, 0x7002, "guild:farm:out:900");
      insertPair(conn, txW, withdrawTs, "guild:88", "character:900", "GOLD", 0, 150_000L, 0x7002, 1);
    });
    try (Connection ro = openReadOnly(dbFile)) {
      LedgerSnapshot snap = L116LedgerReadOnlyAdapter.readWindow(ro, BASE_MS, BASE_MS + ONE_HOUR_MS);
      check(snap.guildRelays().size() == 1,
          "Deposit-before-withdraw must detect 1 guildRelay, got " + snap.guildRelays().size());
      GuildRelayAlert alert = snap.guildRelays().get(0);
      check("guild:88".equals(alert.guildNode()) && "account:900".equals(alert.targetAccount())
          && alert.contributorAccounts().size() == 15
          && alert.totalInflow() == 150_000L && alert.targetOutflow() == 150_000L,
          "GuildRelayAlert captures all 15 prior farmers and exact totals");
      List<AccountTransferEdge> projected = snap.accountLevelEdges();
      long matchingEdges = projected.stream().filter(e ->
          e.fromNode().startsWith("account:3") && e.toNode().equals("account:900")
              && e.channel() == Channel.GUILD && e.amount() == 10_000L
              && e.timestampMs() == withdrawTs).count();
      check(matchingEdges == 15L,
          "All 15 farmers project 10,000 GOLD to account:900 with timestamp=outflowTs");
      ForensicsReport report = L116RmtFlowGraphEngine.analyze(toTransferEvents(projected));
      check(report.starHubs().size() == 1 && "account:900".equals(report.starHubs().get(0).hubAccount()),
          "L116RmtFlowGraphEngine detects account:900 as STAR_HUB");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testInterleavedDepositsAndWithdrawalsCausality() throws Exception {
    long t1 = BASE_MS + 1_000L;
    long t2 = BASE_MS + 2_000L;
    long t3 = BASE_MS + 3_000L;
    long t4 = BASE_MS + 3_500L;
    long t5 = BASE_MS + 4_000L;
    long t6 = BASE_MS + 5_000L;
    Path dbFile = createSeededDb(conn -> {
      insertChar(conn, 400, "EarlyMember", 400);
      insertChar(conn, 401, "PriorA", 401);
      insertChar(conn, 402, "PriorB", 402);
      insertChar(conn, 403, "MidTarget", 403);
      insertChar(conn, 404, "LateDonor", 404);
      long tx1 = insertTx(conn, t1, 0x7002, "guild:int:out:400");
      insertPair(conn, tx1, t1, "guild:99", "character:400", "GOLD", 0, 50_000L, 0x7002, 1);
      long tx2 = insertTx(conn, t2, 0x7001, "guild:int:in:401");
      insertPair(conn, tx2, t2, "character:401", "guild:99", "GOLD", 0, 20_000L, 0x7001, 1);
      long tx3 = insertTx(conn, t3, 0x7001, "guild:int:in:402");
      insertPair(conn, tx3, t3, "character:402", "guild:99", "GOLD", 0, 60_000L, 0x7001, 1);
      long tx4 = insertTx(conn, t4, 0x7001, "guild:int:in:403");
      insertPair(conn, tx4, t4, "character:403", "guild:99", "GOLD", 0, 40_000L, 0x7001, 1);
      long tx5 = insertTx(conn, t5, 0x7002, "guild:int:out:403");
      insertPair(conn, tx5, t5, "guild:99", "character:403", "GOLD", 0, 80_000L, 0x7002, 1);
      long tx6 = insertTx(conn, t6, 0x7001, "guild:int:in:404");
      insertPair(conn, tx6, t6, "character:404", "guild:99", "GOLD", 0, 100_000L, 0x7001, 1);
    });
    try (Connection ro = openReadOnly(dbFile)) {
      LedgerSnapshot snap = L116LedgerReadOnlyAdapter.readWindow(ro, BASE_MS, BASE_MS + 60_000L);
      List<AccountTransferEdge> projected = snap.accountLevelEdges();
      long earlyProjected = projected.stream()
          .filter(e -> e.toNode().equals("account:400") && e.fromNode().startsWith("account:"))
          .count();
      check(earlyProjected == 0L, "Early withdrawer receives 0 projected account edges");
      long lateProjected = projected.stream()
          .filter(e -> e.fromNode().equals("account:404"))
          .count();
      check(lateProjected == 0L, "Late depositor after withdrawal produces 0 projected edges");
      long selfProjected = projected.stream()
          .filter(e -> e.fromNode().equals("account:403") && e.toNode().equals("account:403"))
          .count();
      check(selfProjected == 0L, "Self deposit never projects self-loop edge");
      check(hasEdge(projected, "account:401", "account:403", 20_000L, t5),
          "PriorA share uses eligibleTotalIn=80,000 (excluding self and late deposits) and ts=t5");
      check(hasEdge(projected, "account:402", "account:403", 60_000L, t5),
          "PriorB share uses eligibleTotalIn=80,000 (excluding self and late deposits) and ts=t5");
      check(snap.guildRelays().size() == 1, "Only mid-window causal withdrawer triggers GuildRelayAlert");
      GuildRelayAlert alert = snap.guildRelays().get(0);
      check("account:403".equals(alert.targetAccount())
          && alert.contributorAccounts().equals(Set.of("account:401", "account:402"))
          && alert.totalInflow() == 80_000L && alert.targetOutflow() == 80_000L,
          "GuildRelayAlert excludes early withdrawer, self-deposit, and late depositor");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testUnorderedTransfersStillEnforceCausality() {
    long tEarly = BASE_MS + 1_000L;
    long tLate = BASE_MS + 9_000L;
    List<AccountTransferEdge> unordered = List.of(
        new AccountTransferEdge("account:501", "guild:55", Channel.GUILD, "GOLD", 0L, 50_000L, tLate, 2L, false, null),
        new AccountTransferEdge("guild:55", "account:500", Channel.GUILD, "GOLD", 0L, 50_000L, tEarly, 1L, false, null));
    List<AccountTransferEdge> projected = L116EscrowHopFolder.projectGuildToAccountEdges(unordered);
    long backward = projected.stream()
        .filter(e -> e.fromNode().equals("account:501") && e.toNode().equals("account:500"))
        .count();
    check(backward == 0L, "Unordered transfer input still rejects future deposit attribution");
  }

  private static List<TransferEvent> toTransferEvents(List<AccountTransferEdge> edges) {
    var events = new ArrayList<TransferEvent>(edges.size());
    long seq = 1L;
    for (AccountTransferEdge e : edges) {
      if (e.fromNode().equals(e.toNode()) || e.amount() <= 0L) {
        continue;
      }
      long txId = e.txId() > 0L ? e.txId() * 1000L + seq++ : seq++;
      events.add(new TransferEvent(txId, e.timestampMs(), e.fromNode(), e.toNode(),
          e.assetType(), e.itemUid(), "", e.amount(), L116ForensicsModels.REASON_TRADE));
    }
    return events;
  }

  private static boolean hasEdge(
      List<AccountTransferEdge> edges, String from, String to, long amount, long tsMs) {
    for (AccountTransferEdge e : edges) {
      if (e.fromNode().equals(from) && e.toNode().equals(to) && e.channel() == Channel.GUILD
          && e.amount() == amount && e.timestampMs() == tsMs) {
        return true;
      }
    }
    return false;
  }

  private interface Seeder {
    void seed(Connection conn) throws SQLException;
  }

  private static Path createSeededDb(Seeder seeder) throws Exception {
    Path dbFile = Files.createTempFile("l116-causality-", ".db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      installSchemas(conn);
      seeder.seed(conn);
    }
    return dbFile;
  }

  private static Connection openReadOnly(Path dbFile) throws SQLException {
    return DriverManager.getConnection("jdbc:sqlite:file:" + dbFile + "?mode=ro");
  }

  private static void installSchemas(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("PRAGMA foreign_keys = ON");
      st.execute("""
          CREATE TABLE IF NOT EXISTS game_character (
            id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL,
            gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0
          )
          """);
      st.execute("""
          CREATE TABLE IF NOT EXISTS economy_ledger_tx (
            tx_id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp_ms INTEGER NOT NULL,
            reason_opcode INTEGER NOT NULL CHECK(reason_opcode BETWEEN 1 AND 65535),
            request_key TEXT UNIQUE, UNIQUE(tx_id, timestamp_ms, reason_opcode)
          ) STRICT
          """);
      st.execute("""
          CREATE TABLE IF NOT EXISTS economy_double_entry_journal (
            tx_id INTEGER NOT NULL, timestamp_ms INTEGER NOT NULL,
            source_account TEXT NOT NULL, sink_account TEXT NOT NULL,
            asset_type TEXT NOT NULL, item_uid INTEGER NOT NULL,
            delta_amount INTEGER NOT NULL, reason_opcode INTEGER NOT NULL,
            balance_after INTEGER NOT NULL, pair_no INTEGER NOT NULL,
            side INTEGER NOT NULL CHECK(side IN (-1,1) AND side * delta_amount > 0),
            PRIMARY KEY(tx_id, pair_no, side),
            FOREIGN KEY(tx_id, timestamp_ms, reason_opcode)
              REFERENCES economy_ledger_tx(tx_id, timestamp_ms, reason_opcode)
          ) STRICT, WITHOUT ROWID
          """);
      st.execute("""
          CREATE TABLE IF NOT EXISTS p12_market_deal_history (
            deal_id INTEGER PRIMARY KEY AUTOINCREMENT,
            channel TEXT NOT NULL, ref_id INTEGER NOT NULL, item_id TEXT NOT NULL,
            unit_price INTEGER NOT NULL, quantity INTEGER NOT NULL,
            seller_id INTEGER NOT NULL, buyer_id INTEGER NOT NULL, settled_at INTEGER NOT NULL
          )
          """);
    }
  }

  private static void insertChar(Connection conn, long id, String name, long accountId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO game_character(id, name, account_id) VALUES(?,?,?)")) {
      ps.setLong(1, id);
      ps.setString(2, name);
      ps.setLong(3, accountId);
      ps.executeUpdate();
    }
  }

  private static long insertTx(Connection conn, long tsMs, int opcode, String key) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO economy_ledger_tx(timestamp_ms, reason_opcode, request_key) VALUES(?,?,?) RETURNING tx_id")) {
      ps.setLong(1, tsMs);
      ps.setInt(2, opcode);
      ps.setString(3, key);
      try (var rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static void insertPair(
      Connection conn, long txId, long tsMs, String source, String sink, String asset,
      long itemUid, long amount, int opcode, int pairNo) throws SQLException {
    String sql = "INSERT INTO economy_double_entry_journal"
        + "(tx_id,timestamp_ms,source_account,sink_account,asset_type,item_uid,"
        + "delta_amount,reason_opcode,balance_after,pair_no,side) VALUES(?,?,?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int side : new int[] {-1, 1}) {
        ps.setLong(1, txId);
        ps.setLong(2, tsMs);
        ps.setString(3, source);
        ps.setString(4, sink);
        ps.setString(5, asset);
        ps.setLong(6, itemUid);
        ps.setLong(7, side * amount);
        ps.setInt(8, opcode);
        ps.setLong(9, Math.max(0L, side * amount));
        ps.setInt(10, pairNo);
        ps.setInt(11, side);
        ps.executeUpdate();
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    checks++;
  }
}
