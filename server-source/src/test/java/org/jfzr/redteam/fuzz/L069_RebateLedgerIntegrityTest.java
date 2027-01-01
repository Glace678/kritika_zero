// 【模块职责】验证 L069 返点入账 32 位点券上溢守卫与 REVOKED/CLAWBACK 终态作废统计/展示边界。
// 【上游入口与下游输出】直接调用 L069_RebateLedgerIntegrityGuard 并在独立临时 SQLite 库中校验事务回滚与 0x1BAD 待领过滤不变量。
// 【线程模型与不变量】单线程独立临时库执行并在 finally 清理数据库与批处理引擎；覆盖精确 Integer.MAX_VALUE 边界与零漂移回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 java -ea org.jfzr.redteam.fuzz.L069_RebateLedgerIntegrityTest 运行。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L069_RebateLedgerIntegrityGuard;
import org.jfzr.session.Session;

/** L069 返点点券上溢与 REVOKED/CLAWBACK 终态作废边界测试套件。 */
public final class L069_RebateLedgerIntegrityTest {
  private static int assertions;

  private L069_RebateLedgerIntegrityTest() {}

  public static void main(String[] args) throws Exception {
    testCashPointOverflowArithmeticBoundaries();
    testTerminalVoidStatusAndCodeMapping();
    testAtomicRebateCreditOverflowRollbackInSqlite();
    testLedgerSummaryExcludesRevokedClawbackAndClaimStrictPending();
    System.out.println(
        "{\"suite\":\"L069_RebateLedgerIntegrityTest\","
            + "\"assertions\":"
            + assertions
            + ",\"status\":\"PASS\"}");
  }

  private static void testCashPointOverflowArithmeticBoundaries() throws Exception {
    long nearMax = (long) Integer.MAX_VALUE - 10L;

    // 关键漏洞场景：cash_point = Integer.MAX_VALUE - 10 领取 50 返点必须被拒绝
    expectReject(
        () -> L069_RebateLedgerIntegrityGuard.checkCashPointAddNoOverflow(nearMax, 50L),
        "reject Integer.MAX_VALUE - 10 + 50 overflow");

    // 精确边界：恰好等于 Integer.MAX_VALUE 允许，超出 1 点即拒绝
    check(
        L069_RebateLedgerIntegrityGuard.checkCashPointAddNoOverflow(nearMax, 10L)
            == Integer.MAX_VALUE,
        "allow exact Integer.MAX_VALUE boundary");
    expectReject(
        () -> L069_RebateLedgerIntegrityGuard.checkCashPointAddNoOverflow(nearMax, 11L),
        "reject Integer.MAX_VALUE + 1 overflow");
    expectReject(
        () -> L069_RebateLedgerIntegrityGuard.checkCashPointAddNoOverflow(Integer.MAX_VALUE, 1L),
        "reject adding 1 at Integer.MAX_VALUE");

    // 负增量、负余额与超 32 位边界输入必须拒绝
    expectReject(
        () -> L069_RebateLedgerIntegrityGuard.checkCashPointAddNoOverflow(1000L, -1L),
        "reject negative delta -1");
    expectReject(
        () -> L069_RebateLedgerIntegrityGuard.checkCashPointAddNoOverflow(1000L, -50L),
        "reject negative delta -50");
    expectReject(
        () -> L069_RebateLedgerIntegrityGuard.checkCashPointAddNoOverflow(1000L, Long.MIN_VALUE),
        "reject Long.MIN_VALUE delta");
    expectReject(
        () -> L069_RebateLedgerIntegrityGuard.checkCashPointAddNoOverflow(-1L, 50L),
        "reject negative current balance");
    expectReject(
        () -> L069_RebateLedgerIntegrityGuard.checkCashPointAddNoOverflow(100L, Long.MAX_VALUE),
        "reject Long.MAX_VALUE delta");
    expectReject(
        () ->
            L069_RebateLedgerIntegrityGuard.checkCashPointAddNoOverflow(
                (long) Integer.MAX_VALUE + 1L, 0L),
        "reject current balance already exceeding Integer.MAX_VALUE");

    // 正常累加与零增量边界放行
    check(
        L069_RebateLedgerIntegrityGuard.checkCashPointAddNoOverflow(1000L, 50L) == 1050L,
        "normal rebate credit 1000 + 50 = 1050");
    check(
        L069_RebateLedgerIntegrityGuard.checkCashPointAddNoOverflow(Integer.MAX_VALUE, 0L)
            == Integer.MAX_VALUE,
        "zero delta at Integer.MAX_VALUE does not overflow");
  }

  private static void testTerminalVoidStatusAndCodeMapping() {
    String[] voidVariants = {
      "VOIDED", "voided", " Voided ", "REVOKED", "revoked", " Revoked ", "CLAWBACK", "clawback",
      " ClawBack "
    };
    for (String status : voidVariants) {
      check(
          L069_RebateLedgerIntegrityGuard.isTerminalVoidStatus(status),
          "isTerminalVoidStatus should recognize: " + status);
      check(
          L069_RebateLedgerIntegrityGuard.mapPointLedgerStatusCode(status)
              == L069_RebateLedgerIntegrityGuard.STATUS_VOIDED,
          "mapPointLedgerStatusCode should map to STATUS_VOIDED: " + status);
    }

    check(
        !L069_RebateLedgerIntegrityGuard.isTerminalVoidStatus("PENDING"),
        "PENDING is not terminal void");
    check(
        !L069_RebateLedgerIntegrityGuard.isTerminalVoidStatus("CLAIMED"),
        "CLAIMED is not terminal void");
    check(
        !L069_RebateLedgerIntegrityGuard.isTerminalVoidStatus(null),
        "null is not terminal void");
    check(
        !L069_RebateLedgerIntegrityGuard.isTerminalVoidStatus(""),
        "empty string is not terminal void");

    check(
        L069_RebateLedgerIntegrityGuard.mapPointLedgerStatusCode("PENDING")
            == L069_RebateLedgerIntegrityGuard.STATUS_PENDING,
        "PENDING maps to STATUS_PENDING");
    check(
        L069_RebateLedgerIntegrityGuard.mapPointLedgerStatusCode("CLAIMED")
            == L069_RebateLedgerIntegrityGuard.STATUS_CLAIMED,
        "CLAIMED maps to STATUS_CLAIMED");
    check(
        L069_RebateLedgerIntegrityGuard.mapPointLedgerStatusCode("claimed")
            == L069_RebateLedgerIntegrityGuard.STATUS_CLAIMED,
        "lowercase claimed maps to STATUS_CLAIMED");
  }

  private static void testAtomicRebateCreditOverflowRollbackInSqlite() throws Exception {
    Path dbPath = Files.createTempFile("l069-rebate-overflow-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      seedRebateSchema(db);
      long nearMax = (long) Integer.MAX_VALUE - 10L;
      exec(db, "INSERT INTO account(id,login,password_hash,cash_point) VALUES(1,'alice','x'," + nearMax + ")");
      exec(
          db,
          "INSERT INTO p12_cashshop_point_ledger("
              + "ledger_id,purchase_log_id,account_id,character_id,oid_product,spent_points,"
              + "rebate_points,status,created_at,claimed_at)"
              + " VALUES(10,1001,1,101,50001,1000,50,'PENDING',1000,0)");

      // 模拟领取 50 返点触发上溢：整个事务原子回滚，cash_point 与账本状态均零漂移
      expectReject(
          () ->
              inImmediateTx(
                  db,
                  conn -> {
                    execOnConn(
                        conn,
                        "UPDATE p12_cashshop_point_ledger SET status='CLAIMED', claimed_at=2000"
                            + " WHERE ledger_id=10 AND status='PENDING'");
                    return L069_RebateLedgerIntegrityGuard.creditAccountCashPointSafelyInTx(
                        conn, 1L, 50L);
                  }),
          "atomic tx rejects 50-point rebate at Integer.MAX_VALUE - 10");

      check(
          queryLong(db, "SELECT cash_point FROM account WHERE id=1") == nearMax,
          "cash_point unchanged after overflow rollback");
      check(
          "PENDING".equals(queryString(db, "SELECT status FROM p12_cashshop_point_ledger WHERE ledger_id=10")),
          "ledger row reverted to PENDING after overflow rollback");

      // 精确边界：领取 10 点达到 Integer.MAX_VALUE 应成功
      long afterExact =
          inImmediateTx(
              db,
              conn ->
                  L069_RebateLedgerIntegrityGuard.creditAccountCashPointSafelyInTx(conn, 1L, 10L));
      check(afterExact == Integer.MAX_VALUE, "exact Integer.MAX_VALUE credit succeeds");
      check(
          queryLong(db, "SELECT cash_point FROM account WHERE id=1") == Integer.MAX_VALUE,
          "DB cash_point equals Integer.MAX_VALUE");

      // 达到上限后再领 1 点应被原子拒绝
      expectReject(
          () ->
              inImmediateTx(
                  db,
                  conn ->
                      L069_RebateLedgerIntegrityGuard.creditAccountCashPointSafelyInTx(
                          conn, 1L, 1L)),
          "reject +1 rebate once cash_point is Integer.MAX_VALUE");
      check(
          queryLong(db, "SELECT cash_point FROM account WHERE id=1") == Integer.MAX_VALUE,
          "DB cash_point remains Integer.MAX_VALUE after +1 rejection");

      // 非正增量在 DB 入口同样拒绝
      expectReject(
          () ->
              inImmediateTx(
                  db,
                  conn ->
                      L069_RebateLedgerIntegrityGuard.creditAccountCashPointSafelyInTx(
                          conn, 1L, 0L)),
          "DB credit rejects zero delta");
      expectReject(
          () ->
              inImmediateTx(
                  db,
                  conn ->
                      L069_RebateLedgerIntegrityGuard.creditAccountCashPointSafelyInTx(
                          conn, 1L, -5L)),
          "DB credit rejects negative delta");
    } finally {
      deleteTempDb(dbPath);
    }
  }

  private static void testLedgerSummaryExcludesRevokedClawbackAndClaimStrictPending()
      throws Exception {
    Path dbPath = Files.createTempFile("l069-rebate-status-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      seedRebateSchema(db);
      exec(db, "INSERT INTO account(id,login,password_hash,cash_point) VALUES(2,'bob','x',1000)");
      exec(
          db,
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(201,2,0,'Bob',1,60,500)");

      // 注入 5 种状态：PENDING、CLAIMED、VOIDED、REVOKED、CLAWBACK
      insertLedgerRow(db, 1, 2001, 2, 201, 1000, 50, "PENDING", 1000, 0);
      insertLedgerRow(db, 2, 2002, 2, 201, 2000, 100, "CLAIMED", 2000, 2100);
      insertLedgerRow(db, 3, 2003, 2, 201, 4000, 200, "VOIDED", 3000, 3100);
      insertLedgerRow(db, 4, 2004, 2, 201, 8000, 400, "REVOKED", 4000, 4100);
      insertLedgerRow(db, 5, 2005, 2, 201, 16000, 800, "CLAWBACK", 5000, 5100);

      try (Connection conn = db.open()) {
        long[] summary = L069_RebateLedgerIntegrityGuard.readLedgerSummarySafely(conn, 2L);
        check(summary[0] == 2L, "summary count excludes VOIDED/REVOKED/CLAWBACK (expected 2)");
        check(summary[1] == 3000L, "summary totalSpent equals PENDING+CLAIMED (3000)");
        check(summary[2] == 150L, "summary totalRebate equals PENDING+CLAIMED (150)");
        check(summary[3] == 50L, "summary pendingRebate equals 50");
        check(summary[4] == 100L, "summary claimedRebate equals 100");
        check(summary[5] == 2000L, "summary latestCreatedAt ignores VOIDED/REVOKED/CLAWBACK rows");
      }

      // 端到端回归 0x1BAD（action=1）：loadPendingLedgerTargets 严格只领取 PENDING 行
      Session bob = makeSession(201, 2L, "bob");
      List<Packet> replies = new ArrayList<>();
      P12WaveRouter.dispatch(
          db,
          bob,
          new Packet(
              P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
              new PacketWriter().u32(1).toByteArray()),
          replies::add);
      check(!replies.isEmpty(), "0x1BAD claim emitted reply");
      check(
          queryLong(db, "SELECT cash_point FROM account WHERE id=2") == 1050L,
          "0x1BAD credited only PENDING 50 points (1000 -> 1050)");
      check(
          "CLAIMED".equals(queryString(db, "SELECT status FROM p12_cashshop_point_ledger WHERE ledger_id=1")),
          "PENDING row transitioned to CLAIMED");
      check(
          "REVOKED".equals(queryString(db, "SELECT status FROM p12_cashshop_point_ledger WHERE ledger_id=4")),
          "REVOKED row remained untouched by 0x1BAD");
      check(
          "CLAWBACK".equals(queryString(db, "SELECT status FROM p12_cashshop_point_ledger WHERE ledger_id=5")),
          "CLAWBACK row remained untouched by 0x1BAD");
      P12WaveRouter.shutdownBatchEngine(db);
    } finally {
      deleteTempDb(dbPath);
    }
  }

  private static void seedRebateSchema(Database db) throws Exception {
    db.applySchema();
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p12_cashshop_point_ledger("
            + "ledger_id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "purchase_log_id INTEGER NOT NULL UNIQUE,"
            + "account_id INTEGER NOT NULL,"
            + "character_id INTEGER NOT NULL,"
            + "oid_product INTEGER NOT NULL DEFAULT 0,"
            + "spent_points INTEGER NOT NULL,"
            + "rebate_points INTEGER NOT NULL,"
            + "status TEXT NOT NULL DEFAULT 'PENDING',"
            + "created_at INTEGER NOT NULL,"
            + "claimed_at INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p12_cashshop_point_history("
            + "history_id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "account_id INTEGER NOT NULL,"
            + "character_id INTEGER NOT NULL,"
            + "event_type TEXT NOT NULL,"
            + "points INTEGER NOT NULL,"
            + "balance_after INTEGER NOT NULL DEFAULT 0,"
            + "ledger_count INTEGER NOT NULL DEFAULT 0,"
            + "created_at INTEGER NOT NULL)");
  }

  private static void insertLedgerRow(
      Database db,
      long ledgerId,
      long purchaseLogId,
      long accountId,
      int characterId,
      long spentPoints,
      long rebatePoints,
      String status,
      long createdAt,
      long claimedAt)
      throws Exception {
    String sql =
        "INSERT INTO p12_cashshop_point_ledger("
            + "ledger_id,purchase_log_id,account_id,character_id,oid_product,"
            + "spent_points,rebate_points,status,created_at,claimed_at)"
            + " VALUES(?,?,?,?,50001,?,?,?,?,?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ledgerId);
      ps.setLong(2, purchaseLogId);
      ps.setLong(3, accountId);
      ps.setInt(4, characterId);
      ps.setLong(5, spentPoints);
      ps.setLong(6, rebatePoints);
      ps.setString(7, status);
      ps.setLong(8, createdAt);
      ps.setLong(9, claimedAt);
      ps.executeUpdate();
    }
  }

  private static Session makeSession(int charId, long accountId, String account) {
    Session session = new Session("l069-rebate-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(account);
    return session;
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L069_RebateLedgerIntegrityTest failed: " + label);
    }
  }

  private static void expectReject(ThrowingAction action, String label) throws Exception {
    assertions++;
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + label);
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  @FunctionalInterface
  private interface TxAction<T> {
    T run(Connection conn) throws Exception;
  }

  private static <T> T inImmediateTx(Database db, TxAction<T> action) throws Exception {
    try (Connection conn = db.open()) {
      execOnConn(conn, "BEGIN IMMEDIATE");
      try {
        T value = action.run(conn);
        execOnConn(conn, "COMMIT");
        return value;
      } catch (Throwable failure) {
        rollbackQuietly(conn);
        throw failure;
      }
    }
  }

  private static void rollbackQuietly(Connection conn) {
    try (Statement st = conn.createStatement()) {
      st.execute("ROLLBACK");
    } catch (Exception rollbackError) {
      System.err.println("Rollback notice: " + rollbackError.getMessage());
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open()) {
      execOnConn(conn, sql);
    }
  }

  private static void execOnConn(Connection conn, String sql) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static void deleteTempDb(Path dbPath) {
    Path[] files = {dbPath, Path.of(dbPath + "-wal"), Path.of(dbPath + "-shm")};
    for (Path file : files) {
      try {
        Files.deleteIfExists(file);
      } catch (Exception cleanupError) {
        System.err.println("Temp DB cleanup notice: " + cleanupError.getMessage());
      }
    }
  }
}
