/* 【模块职责】验证 WaveStateSchema 为 5 张高频 p12_* 事务表创建 8 个幂等二级索引并消除全表扫描。
 * 【上游入口与下游输出】独立 main 入口在隔离临时 SQLite 库中运行，校验新库、存量旧库与 EXPLAIN QUERY PLAN。
 * 【线程模型与不变量】单线程隔离临时库测试；测试结束清理临时目录，不触碰生产存档。
 * 【安全修改指南】增删 WaveStateSchema 二级索引时同步更新 EXPECTED_INDEXES 与代表性查询计划断言。
 */

package org.jfzr.hardening;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;

public final class L132WaveStateSchemaIndexesTest {
  private static final List<String> EXPECTED_INDEXES = List.of(
      "idx_p12_cash_exchange_status_order",
      "idx_p12_cash_exchange_char_status",
      "idx_p12_betting_ticket_round_status",
      "idx_p12_betting_ticket_char_status",
      "idx_p12_lucky_numbers_char_round",
      "idx_p12_trade_escrow_initiator_state",
      "idx_p12_trade_escrow_partner_state",
      "idx_p12_party_roster_leader");

  private static final String VALID_TICKET_STATUS_SQL = "('PLACED','CLAIMED','LOST','REFUNDED')";

  private record PlanCheck(String label, String sql, List<String> requiredTokens, Object... params) {}

  private L132WaveStateSchemaIndexesTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l132-wave-state-indexes-");
    try {
      verifyFreshDatabase(tempDir.resolve("fresh.db"));
      verifyLegacyDatabaseUpgrade(tempDir.resolve("legacy.db"));
      verifyEnsurePathOnFreshDatabase(tempDir.resolve("ensure.db"));
      System.out.println(
          "L132WaveStateSchemaIndexesTest PASSED: all "
              + EXPECTED_INDEXES.size()
              + " indexes & "
              + buildRepresentativePlanChecks().size()
              + " query plans verified.");
    } finally {
      deleteDirectory(tempDir);
    }
  }

  private static void verifyEnsurePathOnFreshDatabase(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      assertEquals(0, dao.countTableRows("p12_cash_exchange_order", 101), "ensure path initial count");
      try (Connection conn = db.open()) {
        assertExpectedIndexesPresent(conn, "ensure-path");
      }
    }
  }

  private static void verifyFreshDatabase(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open()) {
        dao.ensureSchema(conn);
        assertExpectedIndexesPresent(conn, "fresh-first");
        dao.ensureSchema(conn);
        assertExpectedIndexesPresent(conn, "fresh-idempotent-second");
        seedSampleRows(conn);
        assertAllQueryPlansUseIndexes(conn, "fresh");
      }
      assertEquals(2, dao.countTableRows("p12_cash_exchange_order", 101), "fresh cash_exchange count");
      assertEquals(2, dao.countTableRows("p12_betting_ticket", 101), "fresh betting_ticket count");
      assertEquals(2, dao.countTableRows("p12_lucky_numbers", 101), "fresh lucky_numbers count");
      assertEquals(2, dao.countTableRows("p12_trade_escrow", 101), "fresh trade_escrow count");
      assertEquals(2, dao.countTableRows("p12_party_roster", 101), "fresh party_roster count");
    }
  }

  private static void verifyLegacyDatabaseUpgrade(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open()) {
        createLegacyTablesWithoutIndexes(conn);
        seedSampleRows(conn);
        assertNoExpectedIndexesPresent(conn);
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open()) {
        dao.ensureSchema(conn);
        assertExpectedIndexesPresent(conn, "legacy-first");
        dao.ensureSchema(conn);
        assertExpectedIndexesPresent(conn, "legacy-idempotent-second");
        assertAllQueryPlansUseIndexes(conn, "legacy");
      }
      assertEquals(2, dao.countTableRows("p12_cash_exchange_order", 101), "legacy cash_exchange preserved");
      assertEquals(2, dao.countTableRows("p12_betting_ticket", 101), "legacy betting_ticket preserved");
      assertEquals(2, dao.countTableRows("p12_lucky_numbers", 101), "legacy lucky_numbers preserved");
      assertEquals(2, dao.countTableRows("p12_trade_escrow", 101), "legacy trade_escrow preserved");
      assertEquals(2, dao.countTableRows("p12_party_roster", 101), "legacy party_roster preserved");
    }
  }

  private static void createLegacyTablesWithoutIndexes(Connection conn) throws SQLException {
    String[] legacyTables = {
      "CREATE TABLE p12_cash_exchange_order ("
          + "order_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "character_id INTEGER NOT NULL,"
          + "gold_amount INTEGER NOT NULL CHECK(gold_amount >= 0),"
          + "exchange_rate REAL NOT NULL DEFAULT 1.0,"
          + "status TEXT NOT NULL,"
          + "updated_at INTEGER NOT NULL)",
      "CREATE TABLE p12_betting_ticket ("
          + "ticket_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "character_id INTEGER NOT NULL,"
          + "round_id INTEGER NOT NULL,"
          + "option_id INTEGER NOT NULL,"
          + "stake INTEGER NOT NULL CHECK(stake > 0),"
          + "status TEXT NOT NULL,"
          + "updated_at INTEGER NOT NULL)",
      "CREATE TABLE p12_lucky_numbers ("
          + "ticket_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "character_id INTEGER NOT NULL,"
          + "round_id INTEGER NOT NULL,"
          + "numbers_csv TEXT NOT NULL,"
          + "status TEXT NOT NULL,"
          + "updated_at INTEGER NOT NULL)",
      "CREATE TABLE p12_trade_escrow ("
          + "trade_id TEXT PRIMARY KEY,"
          + "initiator_id INTEGER NOT NULL,"
          + "partner_id INTEGER NOT NULL,"
          + "gold_a INTEGER NOT NULL CHECK(gold_a >= 0),"
          + "gold_b INTEGER NOT NULL CHECK(gold_b >= 0),"
          + "items_a TEXT NOT NULL DEFAULT '',"
          + "items_b TEXT NOT NULL DEFAULT '',"
          + "state TEXT NOT NULL,"
          + "updated_at INTEGER NOT NULL)",
      "CREATE TABLE p12_party_roster ("
          + "party_id TEXT PRIMARY KEY,"
          + "leader_id INTEGER NOT NULL,"
          + "members_csv TEXT NOT NULL DEFAULT '',"
          + "mode TEXT NOT NULL DEFAULT 'PARTY',"
          + "minigame_score INTEGER NOT NULL DEFAULT 0,"
          + "state TEXT NOT NULL DEFAULT 'OPEN',"
          + "updated_at INTEGER NOT NULL)"
    };
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : legacyTables) {
        stmt.execute(ddl);
      }
    }
  }

  private static void seedSampleRows(Connection conn) throws SQLException {
    String[] inserts = {
      "INSERT INTO p12_cash_exchange_order (character_id, gold_amount, exchange_rate, status, updated_at) "
          + "VALUES (101, 1000, 1.5, 'LISTED', 1000), (101, 2000, 1.5, 'LISTED', 1001), "
          + "(202, 3000, 2.0, 'SOLD', 1002)",
      "INSERT INTO p12_betting_ticket (character_id, round_id, option_id, stake, status, updated_at) "
          + "VALUES (101, 7, 1, 500, 'PLACED', 1000), (101, 7, 2, 700, 'PLACED', 1001), "
          + "(202, 8, 1, 900, 'CLAIMED', 1002)",
      "INSERT INTO p12_lucky_numbers (character_id, round_id, numbers_csv, status, updated_at) "
          + "VALUES (101, 3, 'DRAW:42', 'PICKED', 1000), (101, 3, 'DRAW:99', 'PICKED', 1001), "
          + "(202, 4, 'DRAW:7', 'PICKED', 1002)",
      "INSERT INTO p12_trade_escrow (trade_id, initiator_id, partner_id, gold_a, gold_b, state, updated_at) "
          + "VALUES ('T-1', 101, 202, 100, 0, 'OPEN', 1000), ('T-2', 303, 101, 0, 200, 'LOCKED', 1001), "
          + "('T-3', 404, 505, 50, 50, 'CLOSED', 1002)",
      "INSERT INTO p12_party_roster (party_id, leader_id, members_csv, state, updated_at) "
          + "VALUES ('P-1', 101, '101,202', 'OPEN', 1000), ('P-2', 101, '101,303', 'CLOSED', 1001), "
          + "('P-3', 202, '202', 'OPEN', 1002)"
    };
    try (Statement stmt = conn.createStatement()) {
      for (String sql : inserts) {
        stmt.execute(sql);
      }
    }
  }

  private static Set<String> loadExistingIndexes(Connection conn) throws SQLException {
    Set<String> indexes = new LinkedHashSet<>();
    String sql = "SELECT name FROM sqlite_master WHERE type = 'index' AND name LIKE 'idx_p12_%'";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        indexes.add(rs.getString(1));
      }
    }
    return indexes;
  }

  private static void assertNoExpectedIndexesPresent(Connection conn) throws SQLException {
    Set<String> actual = loadExistingIndexes(conn);
    for (String expected : EXPECTED_INDEXES) {
      if (actual.contains(expected)) {
        throw new AssertionError("Legacy DB unexpectedly already has index: " + expected);
      }
    }
  }

  private static void assertExpectedIndexesPresent(Connection conn, String phase) throws SQLException {
    Set<String> actual = loadExistingIndexes(conn);
    for (String expected : EXPECTED_INDEXES) {
      if (!actual.contains(expected)) {
        throw new AssertionError("[" + phase + "] Missing expected index: " + expected + ", found=" + actual);
      }
    }
  }

  private static void assertAllQueryPlansUseIndexes(Connection conn, String phase) throws SQLException {
    for (PlanCheck check : buildRepresentativePlanChecks()) {
      List<String> planLines = explainQueryPlan(conn, check.sql(), check.params());
      String joined = String.join(" | ", planLines);
      boolean hasIndex = joined.contains("USING INDEX") || joined.contains("USING COVERING INDEX");
      boolean hasFullScan = planLines.stream().anyMatch(line -> line.startsWith("SCAN ") || line.contains(" SCAN "));
      if (!hasIndex || hasFullScan) {
        throw new AssertionError(
            "[" + phase + "] Query plan failed index check for " + check.label() + ": " + joined);
      }
      for (String token : check.requiredTokens()) {
        if (!joined.contains(token)) {
          throw new AssertionError(
              "[" + phase + "] Query plan for " + check.label()
                  + " missing token '" + token + "': " + joined);
        }
      }
    }
  }

  private static List<PlanCheck> buildRepresentativePlanChecks() {
    List<PlanCheck> checks = new ArrayList<>();
    addMarketAndEscrowChecks(checks);
    addBettingAndLuckyChecks(checks);
    addTradeAndDaoCountChecks(checks);
    return checks;
  }

  private static void addMarketAndEscrowChecks(List<PlanCheck> checks) {
    checks.add(new PlanCheck(
        "WaveMarketOrders.loadCashExchangeSummary(allCharacters=true)",
        "SELECT COUNT(*), COALESCE(SUM(gold_amount), 0), COALESCE(MIN(exchange_rate), 1.0), "
            + "COALESCE(MAX(exchange_rate), 1.0), COALESCE(AVG(exchange_rate), 1.0) "
            + "FROM p12_cash_exchange_order WHERE status = 'LISTED'",
        List.of("idx_p12_cash_exchange_status_order")));
    checks.add(new PlanCheck(
        "WaveMarketOrders.loadCashExchangeSummary(allCharacters=false)",
        "SELECT COUNT(*), COALESCE(SUM(gold_amount), 0), COALESCE(MIN(exchange_rate), 1.0), "
            + "COALESCE(MAX(exchange_rate), 1.0), COALESCE(AVG(exchange_rate), 1.0) "
            + "FROM p12_cash_exchange_order WHERE character_id = ? AND status = 'LISTED'",
        List.of("idx_p12_cash_exchange_char_status"),
        101));
    checks.add(new PlanCheck(
        "EscrowGuard.listActiveEscrowSources(p12_cash_exchange_order)",
        "SELECT 1 FROM p12_cash_exchange_order WHERE character_id = ? AND status = 'LISTED' LIMIT 1",
        List.of("idx_p12_cash_exchange_char_status"),
        101));
  }

  private static void addBettingAndLuckyChecks(List<PlanCheck> checks) {
    checks.add(new PlanCheck(
        "P12EconomyService.countRoundTickets",
        "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = ?",
        List.of("idx_p12_betting_ticket_round_status"),
        7));
    checks.add(new PlanCheck(
        "P12EconomyService.readBettingCaseStats",
        "SELECT option_id, COUNT(*), COALESCE(SUM(stake),0), COUNT(DISTINCT character_id) "
            + "FROM p12_betting_ticket WHERE round_id = ? AND stake > 0 AND status IN "
            + VALID_TICKET_STATUS_SQL + " GROUP BY option_id ORDER BY option_id ASC",
        List.of("idx_p12_betting_ticket_round_status"),
        7));
    checks.add(new PlanCheck(
        "P12EconomyService.readCharacterRoundTotals",
        "SELECT COUNT(*), COALESCE(SUM(stake),0), COALESCE(SUM(CASE WHEN option_id = ? THEN stake ELSE 0 END),0) "
            + "FROM p12_betting_ticket WHERE round_id = ? AND character_id = ? AND stake > 0 AND status IN "
            + VALID_TICKET_STATUS_SQL,
        List.of("idx_p12_betting_ticket_"),
        1, 7, 101));
    checks.add(new PlanCheck(
        "P12EconomyService.readPendingRoundPools",
        "SELECT COALESCE(SUM(stake),0), COALESCE(SUM(CASE WHEN option_id = ? THEN stake ELSE 0 END),0) "
            + "FROM p12_betting_ticket WHERE round_id = ? AND stake > 0 AND status = 'PLACED'",
        List.of("idx_p12_betting_ticket_round_status"),
        1, 7));
    checks.add(new PlanCheck(
        "P12EconomyService.readBettingPoolInTx",
        "SELECT COUNT(*), COALESCE(SUM(stake),0), "
            + "COALESCE(SUM(CASE WHEN character_id = ? THEN 1 ELSE 0 END),0), "
            + "COALESCE(SUM(CASE WHEN character_id = ? THEN stake ELSE 0 END),0) "
            + "FROM p12_betting_ticket WHERE round_id = ? AND stake > 0 AND status IN "
            + VALID_TICKET_STATUS_SQL,
        List.of("idx_p12_betting_ticket_round_status"),
        101, 101, 7));
    checks.add(new PlanCheck(
        "P12EconomyService.hasPendingBettingTickets",
        "SELECT 1 FROM p12_betting_ticket WHERE character_id = ? AND status = 'PLACED' LIMIT 1",
        List.of("idx_p12_betting_ticket_char_status"),
        101));
    checks.add(new PlanCheck(
        "ContractLuckyEngine.loadDrawHistoryInTx",
        "SELECT CAST(SUBSTR(numbers_csv, INSTR(numbers_csv, ':') + 1) AS INTEGER) "
            + "FROM p12_lucky_numbers WHERE character_id = ? AND round_id = ? AND numbers_csv LIKE ? "
            + "ORDER BY ticket_id DESC LIMIT ?",
        List.of("idx_p12_lucky_numbers_char_round"),
        101, 3, "DRAW:%", 10));
    checks.add(new PlanCheck(
        "ContractLuckyEngine.hasLuckyBoardRow(exact)",
        "SELECT 1 FROM p12_lucky_numbers WHERE character_id = ? AND round_id = ? LIMIT 1",
        List.of("idx_p12_lucky_numbers_char_round"),
        101, 3));
    checks.add(new PlanCheck(
        "ContractLuckyEngine.hasLuckyBoardRow(like)",
        "SELECT 1 FROM p12_lucky_numbers WHERE character_id = ? AND round_id = ? AND numbers_csv LIKE ? LIMIT 1",
        List.of("idx_p12_lucky_numbers_char_round"),
        101, 3, "DRAW:%"));
  }

  private static void addTradeAndDaoCountChecks(List<PlanCheck> checks) {
    checks.add(new PlanCheck(
        "PermanentVehicleCollection.ACTIVE_TRADE",
        "SELECT count(*) FROM p12_trade_escrow "
            + "WHERE state IN ('OPEN','LOCKED') AND (initiator_id = ? OR partner_id = ?)",
        List.of("idx_p12_trade_escrow_initiator_state", "idx_p12_trade_escrow_partner_state"),
        101, 101));
    checks.add(new PlanCheck(
        "P12WaveStateDao.countTableRows(p12_cash_exchange_order)",
        "SELECT COUNT(*) FROM p12_cash_exchange_order WHERE character_id = ?",
        List.of("idx_p12_cash_exchange_char_status"),
        101));
    checks.add(new PlanCheck(
        "P12WaveStateDao.countTableRows(p12_betting_ticket)",
        "SELECT COUNT(*) FROM p12_betting_ticket WHERE character_id = ?",
        List.of("idx_p12_betting_ticket_char_status"),
        101));
    checks.add(new PlanCheck(
        "P12WaveStateDao.countTableRows(p12_lucky_numbers)",
        "SELECT COUNT(*) FROM p12_lucky_numbers WHERE character_id = ?",
        List.of("idx_p12_lucky_numbers_char_round"),
        101));
    checks.add(new PlanCheck(
        "P12WaveStateDao.countTableRows(p12_trade_escrow)",
        "SELECT COUNT(*) FROM p12_trade_escrow WHERE initiator_id = ? OR partner_id = ?",
        List.of("idx_p12_trade_escrow_initiator_state", "idx_p12_trade_escrow_partner_state"),
        101, 101));
    checks.add(new PlanCheck(
        "P12WaveStateDao.countTableRows(p12_party_roster)",
        "SELECT COUNT(*) FROM p12_party_roster WHERE leader_id = ?",
        List.of("idx_p12_party_roster_leader"),
        101));
  }

  private static List<String> explainQueryPlan(Connection conn, String sql, Object... params)
      throws SQLException {
    List<String> details = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          details.add(rs.getString("detail"));
        }
      }
    }
    return details;
  }

  private static void assertEquals(int expected, int actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + ": expected=" + expected + ", actual=" + actual);
    }
  }

  private static void deleteDirectory(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
