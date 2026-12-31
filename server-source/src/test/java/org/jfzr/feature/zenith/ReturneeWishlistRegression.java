/* 【模块职责】验证 ReturneeWishlistService 的 WriteTxn 并发幂等、同目标保底保留、旧领取回执、只读零 DDL 与 XML 根节点校验。
 * 【上游入口与下游输出】可独立运行或由 LoopG14ZenithPillarsRegression 调用，仅读写临时目录中的 SQLite 与 XML。
 * 【线程模型与不变量】并发用例通过双连接与 CountDownLatch 在 WAL 模式下竞争同一 claimToken，零报错且单次发放。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁指向线上数据库；运行 main 或 LoopG14ZenithPillarsRegression 验证。
 */

package org.jfzr.feature.zenith;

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

public final class ReturneeWishlistRegression {
  private ReturneeWishlistRegression() {}

  public static void main(String[] args) throws Exception {
    Path temp = Files.createTempDirectory("returnee-wishlist-reg-");
    verifyAll(temp);
    System.out.println("RETURNEE_WISHLIST_REGRESSION_PASSED");
  }

  public static void verifyAll(Path dir) throws Exception {
    ReturneeWishlistService svc = loadValidService(dir.resolve("valid_res"));
    verifyConcurrentSameTokenIdempotency(svc, dir.resolve("race_wal.db"));
    verifySameTargetPreservesPityAndLegacyReceipt(svc, dir.resolve("pity_legacy.db"));
    verifyReadOnlyEmptyDbZeroDdl(svc, dir.resolve("ro_empty.db"));
    verifyMissingRootThrowsIllegalArgument(dir.resolve("bad_xml_res"));
    verifyExternalTransactionReuse(svc, dir.resolve("ext_tx.db"));
    System.out.println("[PASS] ReturneeWishlist WriteTxn concurrency, pity retention, legacy receipts, RO & XML checks");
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

  private static void verifyConcurrentSameTokenIdempotency(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection setup = DriverManager.getConnection(url)) {
      try (var st = setup.createStatement()) {
        st.execute("PRAGMA journal_mode=WAL");
      }
      svc.setWishlist(setup, 701L, "Equip_Race_Edge", 4, 100L);
    }
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      for (int round = 0; round < 10; round++) {
        runSingleRaceRound(svc, url, pool, round);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void runSingleRaceRound(
      ReturneeWishlistService svc, String url, ExecutorService pool, int round) throws Exception {
    long nowMs = 1000L + round * 10L;
    String token = "tok-race-" + round;
    try (Connection setup = DriverManager.getConnection(url)) {
      svc.recordStageClear(setup, 701L, true, nowMs - 2);
      var readyStatus = svc.recordStageClear(setup, 701L, true, nowMs - 1);
      check(readyStatus.clears() == 4 && readyStatus.guaranteedReady(),
          "Round " + round + " must reach 4/4 before race");
    }
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<ReturneeWishlistService.ClaimReceipt>> futures = new ArrayList<>();
    for (int i = 0; i < 2; i++) {
      futures.add(pool.submit(() -> {
        try (Connection c = DriverManager.getConnection(url)) {
          ready.countDown();
          start.await();
          return svc.claimGuaranteedItemIdempotent(c, 701L, token, nowMs);
        }
      }));
    }
    ready.await();
    start.countDown();
    var r1 = futures.get(0).get();
    var r2 = futures.get(1).get();
    check(r1.freshlyGranted() != r2.freshlyGranted(),
        "Round " + round + " must have exactly one fresh grant and one idempotent replay");
    check(r1.itemId().equals(r2.itemId()) && r1.claimedAtMs() == r2.claimedAtMs(),
        "Round " + round + " receipts must match itemId and claimedAtMs");
    try (Connection verify = DriverManager.getConnection(url)) {
      check(svc.readStatus(verify, 701L).clears() == 0, "Pity must reset to 0 after race");
      check(svc.listClaimReceipts(verify, 701L).size() == round + 1,
          "Exactly one receipt persisted per round");
    }
  }

  private static void verifySameTargetPreservesPityAndLegacyReceipt(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      var init = svc.setWishlist(conn, 701L, "Equip_A", 4, 100L);
      check(init.clears() == 0 && !init.guaranteedReady(), "Initial wishlist starts at 0");
      svc.recordStageClear(conn, 701L, true, 150L);

      var sameTarget = svc.setWishlist(conn, 701L, "Equip_A", 4, 200L);
      check(sameTarget.clears() == 2 && !sameTarget.guaranteedReady(),
          "Saving same targetItemId must preserve clears=2");
      check(svc.readStatus(conn, 701L).clears() == 2,
          "Persisted clears must remain 2 for same target");

      checkThrows(IllegalArgumentException.class,
          () -> svc.setWishlist(conn, 701L, "Equip_A", 2, 250L),
          "Lowering threshold on same target must be rejected");
      var afterReject = svc.readStatus(conn, 701L);
      check(afterReject.clears() == 2 && afterReject.threshold() == 4 && !afterReject.guaranteedReady(),
          "Rejected threshold downgrade must preserve clears=2 and threshold=4");

      var switched = svc.setWishlist(conn, 701L, "Equip_B", 4, 300L);
      check(switched.clears() == 0 && !switched.guaranteedReady(),
          "Switching targetItemId must reset clears to 0");
      check(svc.readStatus(conn, 701L).clears() == 0,
          "Persisted clears must be 0 after target switch");

      svc.recordStageClear(conn, 701L, true, 350L);
      svc.recordStageClear(conn, 701L, true, 400L);
      int receiptsBefore = svc.listClaimReceipts(conn, 701L).size();
      String granted = svc.claimGuaranteedItem(conn, 701L, 500L);
      check("Equip_B".equals(granted), "Legacy claim must grant Equip_B");
      check(svc.readStatus(conn, 701L).clears() == 0, "Legacy claim must reset clears to 0");
      var receiptsAfter = svc.listClaimReceipts(conn, 701L);
      check(receiptsAfter.size() == receiptsBefore + 1, "Legacy claim must persist audit receipt");
      var last = receiptsAfter.get(receiptsAfter.size() - 1);
      check("Equip_B".equals(last.itemId()) && last.claimedAtMs() == 500L
          && last.claimToken().startsWith("legacy-701-500-"),
          "Legacy receipt must record itemId, timestamp, and legacy token prefix");
    }
  }

  private static void verifyReadOnlyEmptyDbZeroDdl(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    try (Connection init = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath())) {
      check(init != null, "Empty SQLite file initialized");
    }
    String roUrl = "jdbc:sqlite:file:" + dbFile.toAbsolutePath() + "?mode=ro";
    try (Connection roConn = DriverManager.getConnection(roUrl)) {
      checkThrows(SQLException.class, () -> {
        try (var st = roConn.createStatement()) {
          st.execute("CREATE TABLE ro_probe(id INTEGER)");
        }
      }, "Read-only connection must reject DDL");
      check(svc.listClaimReceipts(roConn, 701L).isEmpty(),
          "listClaimReceipts on empty RO DB must return empty list without DDL");
      checkThrows(IllegalStateException.class,
          () -> svc.readStatus(roConn, 701L),
          "readStatus on empty RO DB must throw IllegalStateException, not SQLITE_READONLY");
      checkThrows(IllegalArgumentException.class,
          () -> svc.readStatus(roConn, 0L),
          "readStatus must reject non-positive characterId");
    }
  }

  private static void verifyMissingRootThrowsIllegalArgument(Path badResRoot) throws Exception {
    Path dbDir = Files.createDirectories(badResRoot.resolve("Common/Database"));
    Files.writeString(dbDir.resolve("ReturneeInfo.xml"),
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><OtherRoot/>");
    checkThrows(IllegalArgumentException.class,
        () -> ReturneeWishlistService.loadFromResourceRoot(badResRoot),
        "Missing <ReturneeInfo> root must throw IllegalArgumentException");
  }

  private static void verifyExternalTransactionReuse(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      svc.ensureSchema(conn);
      conn.setAutoCommit(false);
      svc.setWishlist(conn, 801L, "Equip_Ext", 2, 100L);
      svc.recordStageClear(conn, 801L, true, 200L);
      var receipt = svc.claimGuaranteedItemIdempotent(conn, 801L, "tok-ext-1", 300L);
      check(receipt.freshlyGranted() && !conn.getAutoCommit(),
          "External transaction must remain uncommitted and controlled by caller");
      conn.rollback();
      conn.setAutoCommit(true);
      check(svc.listClaimReceipts(conn, 801L).isEmpty(),
          "Rolling back external transaction must revert receipt");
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
