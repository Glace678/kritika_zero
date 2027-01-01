/* 【模块职责】验证 L029 账号级回归窗口持久化、原版 28 天/14 天资格判定、多角色共享窗口不重置与时间戳单调校验。
 * 【上游入口与下游输出】独立 main() 入口，仅读写临时目录中的 SQLite 与原版规则 ReturneeInfo.xml，退出码 0 代表通过。
 * 【线程模型与不变量】单进程隔离测试，严禁触碰线上 jfzr.db；只读查询零 DDL 且重开连接后窗口状态不丢失。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持原版 28 天离线、14 天优惠参数；运行 main 验证 L029 全部契约。
 */

package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.Set;
import org.jfzr.feature.zenith.ReturneeWishlistService;
import org.jfzr.feature.zenith.ReturneeWishlistService.WishlistPoolEntry;

public final class L029ReturneeIdentityTest {
  private static final long DAY_MS = ReturneeWishlistService.MILLIS_PER_DAY;
  private static final long BASE_OFFLINE_MS = 1_700_000_000_000L;

  private L029ReturneeIdentityTest() {}

  public static void main(String[] args) throws Exception {
    Path temp = Files.createTempDirectory("l029-returnee-identity-");
    try {
      ReturneeWishlistService svc = loadStockRuleService(temp.resolve("stock_res"));
      verifyEligibilityAndNegativeDelta(svc, temp.resolve("eligibility.db"));
      verifySharedAccountWindowExpiryAndReopen(svc, temp.resolve("shared_window.db"));
      verifyTimestampRollbackAndAccountBinding(svc, temp.resolve("rollback_binding.db"));
      verifyAllWritePathsRejectTimestampRollbackAfterExpiry(svc, temp.resolve("write_rollback.db"));
      verifyReadOnlyZeroDdlAndLegacyMigration(svc, temp);
      System.out.println("L029_RETURNEE_IDENTITY_TEST_PASSED");
    } finally {
      deleteTree(temp);
    }
  }

  private static ReturneeWishlistService loadStockRuleService(Path resRoot) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Files.writeString(dbDir.resolve("ReturneeInfo.xml"), """
        <?xml version="1.0" encoding="UTF-8"?>
        <ReturneeInfo>
          <IsEnableReturneeSystem value="true"/>
          <ExpBonusRateForReturnee value="0.2"/>
          <RewardItemCountForReturnee value="2"/>
          <ReturneeGradeInfos>
            <item>
              <value>
                <Id value="1"/>
                <ReturneePeriod value="28"/>
                <ReturneePreferentialDate value="14"/>
                <ReturneeGift value="Returnee_Welcome_Box"/>
                <ReturneeGiftValue value="1"/>
              </value>
            </item>
          </ReturneeGradeInfos>
        </ReturneeInfo>
        """);
    return ReturneeWishlistService.loadFromResourceRoot(resRoot);
  }

  private static void verifyEligibilityAndNegativeDelta(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      checkThrows(IllegalArgumentException.class,
          () -> svc.activateReturneeWindow(conn, 1001L, BASE_OFFLINE_MS, BASE_OFFLINE_MS - 1L),
          "Negative time delta must throw IllegalArgumentException");
      checkThrows(IllegalStateException.class,
          () -> svc.activateReturneeWindow(conn, 1001L, BASE_OFFLINE_MS, BASE_OFFLINE_MS + 7L * DAY_MS),
          "7 days offline must be rejected under stock 28-day rule");
      checkThrows(IllegalStateException.class,
          () -> svc.activateReturneeWindow(conn, 1001L, BASE_OFFLINE_MS, BASE_OFFLINE_MS + 27L * DAY_MS),
          "27 days offline must be rejected under stock 28-day rule");
      checkThrows(IllegalStateException.class,
          () -> svc.activateReturneeWindow(
              conn, 1001L, BASE_OFFLINE_MS, BASE_OFFLINE_MS + 28L * DAY_MS - 1L),
          "28 days minus 1ms must be rejected");
      check(svc.readAccountWindow(conn, 1001L) == null,
          "Rejected activation must not persist any window row");

      // Non-returnee account gets +1 even without activating any window
      long nowMs = BASE_OFFLINE_MS + 10L * DAY_MS;
      svc.setWishlist(conn, 2001L, "Equip_Stock_Sword", 10, nowMs);
      var nonReturneeClear = svc.recordStageClearForAccount(conn, 1001L, 2001L, nowMs + 1000L);
      check(nonReturneeClear.clears() == 1,
          "Non-returnee account without active window must receive +1, got " + nonReturneeClear.clears());
    }
    System.out.println("[PASS] Stock 28-day eligibility, negative delta rejection & non-returnee +1");
  }

  private static void verifySharedAccountWindowExpiryAndReopen(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    long activatedAt = BASE_OFFLINE_MS + 28L * DAY_MS;
    long expectedExpiresAt = activatedAt + 14L * DAY_MS;

    try (Connection conn = DriverManager.getConnection(url)) {
      var win = svc.activateReturneeWindow(conn, 5001L, BASE_OFFLINE_MS, activatedAt);
      check(win.accountId() == 5001L && win.gradeId() == 1
          && win.lastOfflineAtMs() == BASE_OFFLINE_MS
          && win.activatedAtMs() == activatedAt
          && win.expiresAtMs() == expectedExpiresAt,
          "28-day returnee must activate exact 14-day window: " + win);

      // Re-activating same offline cycle or while active (e.g. via alt login) must be rejected
      checkThrows(IllegalStateException.class,
          () -> svc.activateReturneeWindow(conn, 5001L, BASE_OFFLINE_MS, activatedAt + DAY_MS),
          "Duplicate activation for same offline cycle must be rejected");
      checkThrows(IllegalStateException.class,
          () -> svc.activateReturneeWindow(
              conn, 5001L, activatedAt + DAY_MS, activatedAt + 29L * DAY_MS - 16L * DAY_MS),
          "Inconsistent/short re-activation during active window must be rejected");

      // Character A and Character B under account 5001 share the exact same window
      svc.setWishlist(conn, 6001L, "Equip_Main", 10, activatedAt);
      svc.setWishlist(conn, 6002L, "Equip_Alt", 10, activatedAt);
      var mainClear = svc.recordStageClearForAccount(conn, 5001L, 6001L, activatedAt);
      var altClear = svc.recordStageClearForAccount(conn, 5001L, 6002L, expectedExpiresAt - 1L);
      check(mainClear.clears() == 2 && altClear.clears() == 2,
          "Both characters on same account receive +2 inside active window");
      var persisted = svc.readAccountWindow(conn, 5001L);
      check(persisted != null && persisted.expiresAtMs() == expectedExpiresAt,
          "Alt character clears must not reset or extend account window expiry");
    }

    // Close and reopen SQLite connection to verify persistence
    try (Connection reopened = DriverManager.getConnection(url)) {
      var persisted = svc.readAccountWindow(reopened, 5001L);
      check(persisted != null
          && persisted.accountId() == 5001L
          && persisted.activatedAtMs() == activatedAt
          && persisted.expiresAtMs() == expectedExpiresAt,
          "Account window must persist across connection reopen");
      check(svc.isReturneeWindowActive(reopened, 5001L, expectedExpiresAt - 1L),
          "Window must be active at expiresAtMs - 1");
      check(!svc.isReturneeWindowActive(reopened, 5001L, expectedExpiresAt),
          "Window must be inactive at exact expiresAtMs");

      // After expiry, both characters fall back to +1
      var mainAfter = svc.recordStageClearForAccount(reopened, 5001L, 6001L, expectedExpiresAt);
      var altAfter = svc.recordStageClearForAccount(reopened, 5001L, 6002L, expectedExpiresAt + 5000L);
      check(mainAfter.clears() == 3 && altAfter.clears() == 3,
          "After window expiry, both characters must automatically fall back to +1");
    }
    System.out.println("[PASS] 14-day window persistence across reopen, alt sharing & expiry fallback");
  }

  @SuppressWarnings("deprecation")
  private static void verifyTimestampRollbackAndAccountBinding(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    long t0 = BASE_OFFLINE_MS + 30L * DAY_MS;
    try (Connection conn = DriverManager.getConnection(url)) {
      svc.activateReturneeWindow(conn, 7001L, BASE_OFFLINE_MS, t0);
      svc.setWishlist(conn, 8001L, "Equip_Bound", 10, t0);
      svc.recordStageClearForAccount(conn, 7001L, 8001L, t0 + 1000L);

      checkThrows(IllegalArgumentException.class,
          () -> svc.recordStageClearForAccount(conn, 7001L, 8001L, t0 + 999L),
          "Timestamp rollback in recordStageClearForAccount must throw IllegalArgumentException");
      checkThrows(IllegalArgumentException.class,
          () -> svc.recordStageClear(conn, 8001L, true, t0 + 500L),
          "Timestamp rollback in deprecated recordStageClear must throw IllegalArgumentException");
      checkThrows(IllegalArgumentException.class,
          () -> svc.recordStageClearForAccount(conn, 7002L, 8001L, t0 + 2000L),
          "Another account must not hijack an already-bound character wishlist");

      // Equal timestamp (nowMs == updated_at_ms) is monotonic and allowed
      var sameTs = svc.recordStageClearForAccount(conn, 7001L, 8001L, t0 + 1000L);
      check(sameTs.clears() == 4, "Monotonic equal timestamp must succeed");
    }
    System.out.println("[PASS] Timestamp rollback rejection & optional account binding enforcement");
  }

  private static void verifyAllWritePathsRejectTimestampRollbackAfterExpiry(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    ReturneeWishlistService poolSvc = svc.withAllowedPool(List.of(
        new WishlistPoolEntry("Pool_Edge_A", Set.of(1), 60, 70, 3),
        new WishlistPoolEntry("Pool_Edge_B", Set.of(1), 60, 70, 3)));
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    long activatedAt = BASE_OFFLINE_MS + 28L * DAY_MS;
    long expiresAt = activatedAt + 14L * DAY_MS;
    long inWindowOldMs = expiresAt - DAY_MS;
    long afterExpiryMs = expiresAt + 5000L;

    try (Connection conn = DriverManager.getConnection(url)) {
      svc.activateReturneeWindow(conn, 8101L, BASE_OFFLINE_MS, activatedAt);
      poolSvc.setWishlistForCharacter(conn, 9101L, 1, 65, "Pool_Edge_A", activatedAt);
      check(poolSvc.recordStageClearForAccount(conn, 8101L, 9101L, activatedAt + 1000L).clears() == 2,
          "In-window clear must grant +2");
      var postExpiry = poolSvc.recordStageClearForAccount(conn, 8101L, 9101L, afterExpiryMs);
      check(postExpiry.clears() == 3 && postExpiry.guaranteedReady(),
          "Post-expiry clear must grant +1 and reach 3/3 ready");
      assertAllWritePathsRejectRollback(svc, poolSvc, conn, 9101L, inWindowOldMs);
      check(readWishlistUpdatedAtMs(conn, 9101L) == afterExpiryMs,
          "Rejected rollback attempts must not lower updated_at_ms");
      var unchanged = svc.readStatus(conn, 9101L);
      check("Pool_Edge_A".equals(unchanged.targetItemId()) && unchanged.clears() == 3,
          "Rejected rollback attempts must preserve target_item_id and clears");
      check(svc.listClaimReceipts(conn, 9101L).isEmpty(),
          "Rejected rollback claims must not persist any receipt");
      long eqTs = afterExpiryMs + 1000L;
      check(poolSvc.recordStageClearForAccount(conn, 8101L, 9101L, eqTs).clears() == 4,
          "Post-expiry clear after rejected rollbacks must still grant only +1");
      verifySameMsWritesAndIdempotentReplay(svc, poolSvc, conn, 9101L, eqTs, inWindowOldMs);
    }
    verifyReopenedRollbackAndSameMsClaim(svc, poolSvc, url, 8101L, 9101L, afterExpiryMs + 1000L, inWindowOldMs);
    System.out.println("[PASS] All write paths reject timestamp rollback across reopen; same-ms & replay intact");
  }

  private static void assertAllWritePathsRejectRollback(
      ReturneeWishlistService svc,
      ReturneeWishlistService poolSvc,
      Connection conn,
      long characterId,
      long oldMs) {
    checkThrows(IllegalArgumentException.class,
        () -> svc.setWishlist(conn, characterId, "Pool_Edge_A", 3, oldMs),
        "setWishlist (same target) must reject timestamp rollback");
    checkThrows(IllegalArgumentException.class,
        () -> svc.setWishlist(conn, characterId, "Pool_Edge_B", 3, oldMs),
        "setWishlist (target switch) must reject timestamp rollback");
    checkThrows(IllegalArgumentException.class,
        () -> poolSvc.setWishlistForCharacter(conn, characterId, 1, 65, "Pool_Edge_B", oldMs),
        "setWishlistForCharacter must reject timestamp rollback");
    checkThrows(IllegalArgumentException.class,
        () -> svc.claimGuaranteedItem(conn, characterId, oldMs),
        "claimGuaranteedItem must reject timestamp rollback");
    checkThrows(IllegalArgumentException.class,
        () -> svc.claimGuaranteedItemIdempotent(conn, characterId, "tok-rollback-" + oldMs, oldMs),
        "claimGuaranteedItemIdempotent must reject timestamp rollback");
  }

  private static void verifySameMsWritesAndIdempotentReplay(
      ReturneeWishlistService svc,
      ReturneeWishlistService poolSvc,
      Connection conn,
      long characterId,
      long eqTs,
      long oldMs)
      throws Exception {
    check(svc.setWishlist(conn, characterId, "Pool_Edge_A", 3, eqTs).clears() == 4,
        "Same-millisecond setWishlist must succeed and preserve clears");
    check(poolSvc.setWishlistForCharacter(conn, characterId, 1, 65, "Pool_Edge_A", eqTs).clears() == 4,
        "Same-millisecond setWishlistForCharacter must succeed");
    var eqClaim = svc.claimGuaranteedItemIdempotent(conn, characterId, "tok-eq-claim", eqTs);
    check(eqClaim.freshlyGranted() && eqClaim.claimedAtMs() == eqTs,
        "Same-millisecond claimGuaranteedItemIdempotent must succeed");
    check(svc.readStatus(conn, characterId).clears() == 0, "Claim must reset clears to 0");
    var replay = svc.claimGuaranteedItemIdempotent(conn, characterId, "tok-eq-claim", oldMs);
    check(!replay.freshlyGranted() && "Pool_Edge_A".equals(replay.itemId()) && replay.claimedAtMs() == eqTs,
        "Idempotent replay with older nowMs must return original receipt without error");
    check(readWishlistUpdatedAtMs(conn, characterId) == eqTs,
        "Idempotent replay must not alter updated_at_ms");
  }

  private static void verifyReopenedRollbackAndSameMsClaim(
      ReturneeWishlistService svc,
      ReturneeWishlistService poolSvc,
      String url,
      long accountId,
      long characterId,
      long expectedPersistedTs,
      long inWindowOldMs)
      throws Exception {
    try (Connection reopened = DriverManager.getConnection(url)) {
      long persistedTs = readWishlistUpdatedAtMs(reopened, characterId);
      check(persistedTs == expectedPersistedTs, "Persisted updated_at_ms must survive reopen");
      assertAllWritePathsRejectRollback(svc, poolSvc, reopened, characterId, inWindowOldMs);
      long t1 = persistedTs + 1000L;
      poolSvc.recordStageClearForAccount(reopened, accountId, characterId, t1);
      poolSvc.recordStageClearForAccount(reopened, accountId, characterId, t1 + 1000L);
      var readyAgain = poolSvc.recordStageClearForAccount(reopened, accountId, characterId, t1 + 2000L);
      check(readyAgain.clears() == 3 && readyAgain.guaranteedReady(),
          "Three post-expiry clears must grant +1 each");
      String legacyGranted = svc.claimGuaranteedItem(reopened, characterId, t1 + 2000L);
      check("Pool_Edge_A".equals(legacyGranted), "Same-millisecond legacy claimGuaranteedItem must succeed");
    }
  }

  private static long readWishlistUpdatedAtMs(Connection conn, long characterId) throws Exception {
    try (var ps = conn.prepareStatement(
        "SELECT updated_at_ms FROM p14_returnee_wishlist WHERE character_id = ?")) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        check(rs.next(), "Expected wishlist row for character " + characterId);
        return rs.getLong(1);
      }
    }
  }

  private static void verifyReadOnlyZeroDdlAndLegacyMigration(
      ReturneeWishlistService svc, Path dir) throws Exception {
    Path roDb = dir.resolve("empty_ro.db");
    try (Connection init = DriverManager.getConnection("jdbc:sqlite:" + roDb.toAbsolutePath())) {
      check(!init.isClosed(), "Empty DB created");
    }
    String roUrl = "jdbc:sqlite:file:" + roDb.toAbsolutePath() + "?mode=ro";
    try (Connection roConn = DriverManager.getConnection(roUrl)) {
      check(svc.readAccountWindow(roConn, 9001L) == null,
          "readAccountWindow on empty RO DB must return null without DDL");
      check(!svc.isReturneeWindowActive(roConn, 9001L, BASE_OFFLINE_MS),
          "isReturneeWindowActive on empty RO DB must return false without DDL");
    }

    // Legacy DB created without account_id column in p14_returnee_wishlist
    Path legacyDb = dir.resolve("legacy_wishlist.db");
    String legacyUrl = "jdbc:sqlite:" + legacyDb.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(legacyUrl);
        var st = conn.createStatement()) {
      st.execute("CREATE TABLE p14_returnee_wishlist ("
          + "character_id INTEGER PRIMARY KEY, "
          + "target_item_id TEXT NOT NULL, "
          + "clears INTEGER NOT NULL DEFAULT 0, "
          + "threshold INTEGER NOT NULL DEFAULT 10, "
          + "updated_at_ms INTEGER NOT NULL)");
      st.execute("INSERT INTO p14_returnee_wishlist VALUES (9901, 'Legacy_Blade', 1, 10, 1000)");
      var updated = svc.recordStageClearForAccount(conn, 9001L, 9901L, 2000L);
      check(updated.clears() == 2 && "Legacy_Blade".equals(updated.targetItemId()),
          "Legacy wishlist table must migrate compatibly and preserve prior clears");
    }
    System.out.println("[PASS] Read-only zero-DDL & legacy p14_returnee_wishlist migration");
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

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
