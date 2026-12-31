/* 【模块职责】验证 ReturneeWishlistService 在外层 WriteTxn 组合事务中通过 SAVEPOINT 原子提交、回滚、异常隔离与 WAL 并发不退化。
 * 【上游入口与下游输出】独立 main() 运行，仅在临时目录创建 SQLite 与 XML，调用 ReturneeWishlistService 与 WriteTxn。
 * 【线程模型与不变量】外层 WriteTxn 保持 JDBC autoCommit=true，内部通过唯一 SAVEPOINT 参与外层事务边界；双连接 WAL 并发单次发放。
 * 【验证入口】编译 server-source 后运行 org.jfzr.zenith.L029NestedWriteTxnTest。
 */

package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.feature.WriteTxn;
import org.jfzr.feature.zenith.ReturneeWishlistService;

public final class L029NestedWriteTxnTest {
  private L029NestedWriteTxnTest() {}

  public static void main(String[] args) throws Exception {
    Path temp = Files.createTempDirectory("l029-nested-writetxn-");
    ReturneeWishlistService svc = loadValidService(temp.resolve("res"));
    verifyOuterWriteTxnCommit(svc, temp.resolve("outer_commit.db"));
    verifyOuterWriteTxnRollback(svc, temp.resolve("outer_rollback.db"));
    verifyInnerExceptionOnlyRollsBackSavepoint(svc, temp.resolve("inner_exception.db"));
    verifyNonNestedSqlExceptionPropagates(svc, temp.resolve("readonly_err.db"));
    verifyWalDualConnectionConcurrency(svc, temp.resolve("wal_race.db"));
    System.out.println("L029_NESTED_WRITETXN_TEST_PASSED");
  }

  private static ReturneeWishlistService loadValidService(Path resRoot) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Files.writeString(dbDir.resolve("ReturneeInfo.xml"), """
        <?xml version="1.0" encoding="UTF-8"?>
        <ReturneeInfo>
          <IsEnableReturneeSystem value="true"/>
          <ExpBonusRateForReturnee value="1.5"/>
          <RewardItemCountForReturnee value="2"/>
          <ReturneeGradeInfos>
            <item>
              <value>
                <Id value="1"/>
                <ReturneePeriod value="14"/>
                <ReturneePreferentialDate value="30"/>
                <ReturneeGift value="Gift_Returnee_Box"/>
                <ReturneeGiftValue value="1"/>
              </value>
            </item>
          </ReturneeGradeInfos>
        </ReturneeInfo>
        """);
    return ReturneeWishlistService.loadFromResourceRoot(resRoot);
  }

  private static void verifyOuterWriteTxnCommit(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      createGrantLedgerTable(conn);
      try (WriteTxn outer = WriteTxn.withFiveSecondWait(conn)) {
        check(conn.getAutoCommit(), "WriteTxn must keep JDBC autoCommit=true");
        svc.setWishlist(conn, 1001L, "Equip_Commit_Blade", 2, 100L);
        var cleared = svc.recordStageClear(conn, 1001L, true, 200L);
        check(cleared.clears() == 2 && cleared.guaranteedReady(), "Expected 2/2 ready");
        var receipt = svc.claimGuaranteedItemIdempotent(conn, 1001L, "tok-outer-commit", 300L);
        check(receipt.freshlyGranted() && "Equip_Commit_Blade".equals(receipt.itemId()),
            "Claim inside outer WriteTxn must succeed");
        insertGrantLedger(conn, 1001L, receipt.itemId(), receipt.claimToken());
        outer.commit();
      }
    }
    try (Connection verify = DriverManager.getConnection(url)) {
      var status = svc.readStatus(verify, 1001L);
      check(status.clears() == 0 && "Equip_Commit_Blade".equals(status.targetItemId()),
          "Committed wishlist state must persist");
      var receipts = svc.listClaimReceipts(verify, 1001L);
      check(receipts.size() == 1 && "tok-outer-commit".equals(receipts.get(0).claimToken()),
          "Committed claim receipt must persist");
      check(countGrantLedger(verify, "tok-outer-commit") == 1,
          "Companion item grant ledger row must commit atomically");
    }
  }

  private static void verifyOuterWriteTxnRollback(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      svc.ensureSchema(conn);
      createGrantLedgerTable(conn);
      try (WriteTxn outer = WriteTxn.withFiveSecondWait(conn)) {
        svc.setWishlist(conn, 2001L, "Equip_Rollback_Blade", 2, 100L);
        svc.recordStageClear(conn, 2001L, true, 200L);
        var receipt = svc.claimGuaranteedItemIdempotent(conn, 2001L, "tok-outer-rb", 300L);
        check(receipt.freshlyGranted(), "Claim inside outer WriteTxn must produce receipt before rollback");
        insertGrantLedger(conn, 2001L, receipt.itemId(), receipt.claimToken());
        outer.rollback();
      }
    }
    try (Connection verify = DriverManager.getConnection(url)) {
      checkThrows(IllegalStateException.class, () -> svc.readStatus(verify, 2001L),
          "Outer WriteTxn rollback must revert setWishlist");
      check(svc.listClaimReceipts(verify, 2001L).isEmpty(),
          "Outer WriteTxn rollback must revert claim receipt");
      check(countGrantLedger(verify, "tok-outer-rb") == 0,
          "Outer WriteTxn rollback must revert companion grant row");
    }
  }

  private static void verifyInnerExceptionOnlyRollsBackSavepoint(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      svc.ensureSchema(conn);
      createGrantLedgerTable(conn);
      try (WriteTxn outer = WriteTxn.withFiveSecondWait(conn)) {
        svc.setWishlist(conn, 3001L, "Equip_Safe_Edge", 4, 100L);
        svc.recordStageClear(conn, 3001L, true, 200L);
        insertGrantLedger(conn, 3001L, "PreExisting_Outer_Item", "tok-outer-pre");

        checkThrows(IllegalStateException.class,
            () -> svc.claimGuaranteedItemIdempotent(conn, 3001L, "tok-too-early", 250L),
            "Claiming before threshold must fail without breaking outer WriteTxn");
        checkThrows(IllegalStateException.class,
            () -> svc.recordStageClear(conn, 9999L, false, 260L),
            "Clearing missing wishlist must fail without breaking outer WriteTxn");

        var ready = svc.recordStageClear(conn, 3001L, true, 300L);
        check(ready.clears() == 4 && ready.guaranteedReady(),
            "Outer WriteTxn must stay healthy after inner savepoint rollbacks");
        var receipt = svc.claimGuaranteedItemIdempotent(conn, 3001L, "tok-after-err", 400L);
        check(receipt.freshlyGranted(), "Subsequent claim in same outer WriteTxn must succeed");
        outer.commit();
      }
    }
    try (Connection verify = DriverManager.getConnection(url)) {
      check(svc.readStatus(verify, 3001L).clears() == 0, "Final committed clears must be 0");
      var receipts = svc.listClaimReceipts(verify, 3001L);
      check(receipts.size() == 1 && "tok-after-err".equals(receipts.get(0).claimToken()),
          "Only successful claim receipt should be persisted");
      check(countGrantLedger(verify, "tok-outer-pre") == 1,
          "Outer WriteTxn pre-error write must remain intact and committed");
    }
  }

  private static void verifyNonNestedSqlExceptionPropagates(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    try (Connection init = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath())) {
      svc.ensureSchema(init);
    }
    String roUrl = "jdbc:sqlite:file:" + dbFile.toAbsolutePath() + "?mode=ro";
    try (Connection roConn = DriverManager.getConnection(roUrl)) {
      checkThrows(SQLException.class,
          () -> svc.setWishlist(roConn, 4001L, "Equip_RO", 2, 100L),
          "Read-only SQLITE_READONLY error must propagate directly instead of falling back");
    }
  }

  private static void verifyWalDualConnectionConcurrency(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection setup = DriverManager.getConnection(url)) {
      try (var st = setup.createStatement()) {
        st.execute("PRAGMA journal_mode=WAL");
      }
      svc.setWishlist(setup, 5001L, "Equip_Wal_Race", 4, 100L);
    }
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      for (int round = 0; round < 6; round++) {
        runSingleWalRaceRound(svc, url, pool, round);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void runSingleWalRaceRound(
      ReturneeWishlistService svc, String url, ExecutorService pool, int round) throws Exception {
    long nowMs = 2000L + round * 10L;
    String token = "tok-l029-wal-" + round;
    try (Connection setup = DriverManager.getConnection(url)) {
      svc.recordStageClear(setup, 5001L, true, nowMs - 2);
      svc.recordStageClear(setup, 5001L, true, nowMs - 1);
    }
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<ReturneeWishlistService.ClaimReceipt>> futures = new ArrayList<>();
    for (int i = 0; i < 2; i++) {
      futures.add(pool.submit(() -> {
        try (Connection c = DriverManager.getConnection(url)) {
          ready.countDown();
          start.await();
          return svc.claimGuaranteedItemIdempotent(c, 5001L, token, nowMs);
        }
      }));
    }
    ready.await();
    start.countDown();
    var r1 = futures.get(0).get();
    var r2 = futures.get(1).get();
    check(r1.freshlyGranted() != r2.freshlyGranted(),
        "WAL race round " + round + " must grant once and replay once");
    check(r1.itemId().equals(r2.itemId()), "WAL race receipts must match itemId");
  }

  private static void createGrantLedgerTable(Connection conn) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS test_grant_ledger ("
              + "token TEXT PRIMARY KEY, character_id INTEGER NOT NULL, item_id TEXT NOT NULL)");
    }
  }

  private static void insertGrantLedger(
      Connection conn, long characterId, String itemId, String token) throws SQLException {
    try (var ps = conn.prepareStatement(
        "INSERT INTO test_grant_ledger(token, character_id, item_id) VALUES(?,?,?)")) {
      ps.setString(1, token);
      ps.setLong(2, characterId);
      ps.setString(3, itemId);
      ps.executeUpdate();
    }
  }

  private static int countGrantLedger(Connection conn, String token) throws SQLException {
    try (var ps = conn.prepareStatement("SELECT COUNT(*) FROM test_grant_ledger WHERE token = ?")) {
      ps.setString(1, token);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private static void checkThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError(
          "FAILED: " + message + " (got " + t.getClass().getName() + ": " + t.getMessage() + ")", t);
    }
    throw new AssertionError("FAILED: " + message + " (no exception thrown)");
  }
}
