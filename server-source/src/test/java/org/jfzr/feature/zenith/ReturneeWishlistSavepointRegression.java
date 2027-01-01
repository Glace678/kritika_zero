/* 【模块职责】验证 ReturneeWishlistService 在外部 JDBC 事务（autoCommit=false）下的 SAVEPOINT 局部回滚、正常提交与外层回滚语义。
 * 【上游入口与下游输出】独立 main() 入口，仅读写临时隔离 SQLite 库与临时 XML 配置，退出码 0 代表全部断言通过。
 * 【线程模型与不变量】单进程隔离执行；外部事务中回执写入失败必须回滚 clears 至原值且不破坏外层事务，外层 rollback 必须完整撤销。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁指向线上 jfzr.db；编译服务端后运行本类 main() 验证。
 */

package org.jfzr.feature.zenith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.stream.Stream;

public final class ReturneeWishlistSavepointRegression {
  private ReturneeWishlistSavepointRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("returnee-wishlist-sp-reg-");
    try {
      verifyAll(tempDir);
      System.out.println("RETURNEE_WISHLIST_SAVEPOINT_REGRESSION_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  public static void verifyAll(Path dir) throws Exception {
    ReturneeWishlistService svc = loadValidService(dir.resolve("res"));
    verifyExternalTxnClaimInsertFailureRollsBackSavepoint(svc, dir.resolve("sp_fail.db"));
    verifyExternalTxnNormalCommitPersistsClaim(svc, dir.resolve("sp_commit.db"));
    verifyExternalTxnDirectClaimThenOuterRollback(svc, dir.resolve("sp_outer_rb.db"));
    System.out.println("[PASS] ReturneeWishlist external JDBC txn SAVEPOINT rollback, commit & outer rollback");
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

  private static void verifyExternalTxnClaimInsertFailureRollsBackSavepoint(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    long charId = 901L;
    prepareReadyWishlist(svc, url, charId, "Equip_SP_Fail");
    try (Connection conn = DriverManager.getConnection(url)) {
      installAbortTriggerOnClaim(conn);
      createOuterAuditTable(conn);

      conn.setAutoCommit(false);
      insertOuterAuditRow(conn, 1);
      checkThrows(SQLException.class,
          () -> svc.claimGuaranteedItemIdempotent(conn, charId, "tok-sp-fail-1", 300L),
          "BEFORE INSERT trigger must abort p14_returnee_wishlist_claim insert");

      var status = svc.readStatus(conn, charId);
      check(status.clears() == 1 && status.guaranteedReady(),
          "SAVEPOINT rollback must preserve clears=1 after claim insert failure, got " + status.clears());
      check(svc.listClaimReceipts(conn, charId).isEmpty(),
          "Failed claim must leave no receipt in p14_returnee_wishlist_claim");
      check(countOuterAuditRows(conn) == 1,
          "Outer transaction writes prior to SAVEPOINT must remain intact");

      conn.commit();
      conn.setAutoCommit(true);
    }
    try (Connection verify = DriverManager.getConnection(url)) {
      check(svc.readStatus(verify, charId).clears() == 1,
          "Committed DB must still retain clears=1");
      check(svc.listClaimReceipts(verify, charId).isEmpty(),
          "Committed DB must have no failed claim receipt");
      check(countOuterAuditRows(verify) == 1,
          "Outer transaction row must be committed");
    }
  }

  private static void verifyExternalTxnNormalCommitPersistsClaim(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    long charId = 902L;
    prepareReadyWishlist(svc, url, charId, "Equip_SP_Commit");
    try (Connection conn = DriverManager.getConnection(url)) {
      conn.setAutoCommit(false);
      var receipt = svc.claimGuaranteedItemIdempotent(conn, charId, "tok-sp-commit-1", 300L);
      check(receipt.freshlyGranted() && "Equip_SP_Commit".equals(receipt.itemId()),
          "Normal external txn claim must freshly grant target item");
      check(svc.readStatus(conn, charId).clears() == 0,
          "In-txn clears must reset to 0 after successful claim");
      conn.commit();
      conn.setAutoCommit(true);
    }
    try (Connection verify = DriverManager.getConnection(url)) {
      var status = svc.readStatus(verify, charId);
      check(status.clears() == 0 && !status.guaranteedReady(),
          "Persisted clears must be 0 after external txn commit");
      var receipts = svc.listClaimReceipts(verify, charId);
      check(receipts.size() == 1 && "tok-sp-commit-1".equals(receipts.get(0).claimToken()),
          "Persisted receipt must exist after external txn commit");
    }
  }

  private static void verifyExternalTxnDirectClaimThenOuterRollback(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    long charId = 903L;
    prepareReadyWishlist(svc, url, charId, "Equip_SP_OuterRollback");
    try (Connection conn = DriverManager.getConnection(url)) {
      // 无任何前置 SQL 语句，直接关闭 autoCommit 后发起领取，验证 sqlite-jdbc 不会因延迟 BEGIN 提前提交
      conn.setAutoCommit(false);
      var receipt = svc.claimGuaranteedItemIdempotent(conn, charId, "tok-sp-outer-rb-1", 300L);
      check(receipt.freshlyGranted() && !conn.getAutoCommit(),
          "Direct claim in external txn must succeed while keeping autoCommit=false");
      check(svc.readStatus(conn, charId).clears() == 0,
          "In-txn clears should be 0 before outer rollback");
      conn.rollback();
      conn.setAutoCommit(true);
    }
    try (Connection verify = DriverManager.getConnection(url)) {
      var status = svc.readStatus(verify, charId);
      check(status.clears() == 1 && status.guaranteedReady(),
          "Outer rollback must restore clears=1 without premature commit, got " + status.clears());
      check(svc.listClaimReceipts(verify, charId).isEmpty(),
          "Outer rollback must revert claim receipt");
    }
  }

  private static void prepareReadyWishlist(
      ReturneeWishlistService svc, String url, long charId, String itemId) throws SQLException {
    try (Connection setup = DriverManager.getConnection(url)) {
      svc.setWishlist(setup, charId, itemId, 1, 100L);
      var ready = svc.recordStageClear(setup, charId, false, 200L);
      check(ready.clears() == 1 && ready.guaranteedReady(),
          "Setup wishlist must reach clears=1 and guaranteedReady=true");
    }
  }

  private static void installAbortTriggerOnClaim(Connection conn) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute("CREATE TRIGGER trg_abort_wishlist_claim "
          + "BEFORE INSERT ON p14_returnee_wishlist_claim "
          + "BEGIN SELECT RAISE(ABORT, 'simulated_claim_insert_failure'); END");
    }
  }

  private static void createOuterAuditTable(Connection conn) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute("CREATE TABLE outer_txn_audit(id INTEGER PRIMARY KEY)");
    }
  }

  private static void insertOuterAuditRow(Connection conn, int id) throws SQLException {
    try (var ps = conn.prepareStatement("INSERT INTO outer_txn_audit(id) VALUES(?)")) {
      ps.setInt(1, id);
      ps.executeUpdate();
    }
  }

  private static int countOuterAuditRows(Connection conn) throws SQLException {
    try (var st = conn.createStatement();
        var rs = st.executeQuery("SELECT COUNT(*) FROM outer_txn_audit")) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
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
