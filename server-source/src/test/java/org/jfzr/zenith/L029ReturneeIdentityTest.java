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
import org.jfzr.feature.zenith.ReturneeWishlistService;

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
      verifyLegacyClearEnforcesBoundAccountWindow(svc, temp.resolve("legacy_bound_window.db"));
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

  @SuppressWarnings("deprecation")
  private static void verifyLegacyClearEnforcesBoundAccountWindow(
      ReturneeWishlistService svc, Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    long activatedAt = BASE_OFFLINE_MS + 28L * DAY_MS;
    long expiresAt = activatedAt + 14L * DAY_MS;
    try (Connection conn = DriverManager.getConnection(url)) {
      // 1. 已绑定非回归账号的角色经旧入口传 isReturnee=true 仅 +1
      svc.setWishlist(conn, 8101L, "Equip_NonReturnee", 10, activatedAt);
      var bindNonReturnee = svc.recordStageClearForAccount(conn, 7101L, 8101L, activatedAt + 100L);
      check(bindNonReturnee.clears() == 1, "Initial non-returnee clear must be +1");
      var legacyNonReturnee = svc.recordStageClear(conn, 8101L, true, activatedAt + 200L);
      check(legacyNonReturnee.clears() == 2,
          "Bound non-returnee calling legacy recordStageClear(true) must receive +1, got "
              + legacyNonReturnee.clears());

      // 2. 已绑定回归账号在窗口期内经旧入口无论传 true/false 均按服务端窗口 +2
      svc.activateReturneeWindow(conn, 7102L, BASE_OFFLINE_MS, activatedAt);
      svc.setWishlist(conn, 8102L, "Equip_ActiveReturnee", 20, activatedAt);
      var bindActive = svc.recordStageClearForAccount(conn, 7102L, 8102L, activatedAt + 100L);
      check(bindActive.clears() == 2, "Active returnee initial clear must be +2");
      var legacyActiveTrue = svc.recordStageClear(conn, 8102L, true, activatedAt + 200L);
      check(legacyActiveTrue.clears() == 4,
          "Bound active returnee calling legacy recordStageClear(true) must receive +2, got "
              + legacyActiveTrue.clears());
      var legacyActiveFalse = svc.recordStageClear(conn, 8102L, false, expiresAt - 1L);
      check(legacyActiveFalse.clears() == 6,
          "Bound active returnee calling legacy recordStageClear(false) must still follow server window (+2), got "
              + legacyActiveFalse.clears());

      // 3. 同一已绑定回归账号在窗口过期后经旧入口传 isReturnee=true 仅 +1
      var legacyExpired = svc.recordStageClear(conn, 8102L, true, expiresAt);
      check(legacyExpired.clears() == 7,
          "Bound expired returnee calling legacy recordStageClear(true) must fall back to +1, got "
              + legacyExpired.clears());

      // 4. 未绑定账号的遗留角色仍保持旧布尔兼容分支
      svc.setWishlist(conn, 8103L, "Equip_UnboundLegacy", 10, activatedAt);
      var unboundLegacy = svc.recordStageClear(conn, 8103L, true, activatedAt + 100L);
      check(unboundLegacy.clears() == 2,
          "Unbound character calling legacy recordStageClear(true) must keep +2 compatibility, got "
              + unboundLegacy.clears());
    }
    System.out.println("[PASS] Legacy recordStageClear enforces bound account returnee window");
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
