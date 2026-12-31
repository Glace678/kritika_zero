/* 【模块职责】验证 ReturneeWishlistService 的许愿池白名单校验、物品 ID 语法约束与同目标保底阈值不可降级。
 * 【上游入口与下游输出】独立运行 main()，仅读写临时目录 SQLite 与测试 ReturneeInfo.xml，不触碰线上存档。
 * 【线程模型与不变量】单线程顺序验证池外拒绝、非法字符/NUL 拒绝、职业/等级拒绝、防降级及跨重启持久化一致。
 * 【验证入口】编译后运行 org.jfzr.zenith.L029WishlistPoolAndThresholdTest。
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

public final class L029WishlistPoolAndThresholdTest {
  private L029WishlistPoolAndThresholdTest() {}

  public static void main(String[] args) throws Exception {
    Path temp = Files.createTempDirectory("l029-wishlist-pool-");
    ReturneeWishlistService baseSvc = loadTestService(temp.resolve("res"));
    ReturneeWishlistService poolSvc = baseSvc.withAllowedPool(List.of(
        new WishlistPoolEntry("Pool_Sword_Lv60", Set.of(1), 60, 70, 6),
        new WishlistPoolEntry("Pool_Staff_Lv65", Set.of(2), 65, 70, 8),
        new WishlistPoolEntry("Pool_Ring_All", Set.of(), 50, 70, 4)));

    verifyItemIdSyntaxRejection(baseSvc, poolSvc, temp.resolve("syntax.db"));
    verifyPoolMembershipAndClassLevelChecks(poolSvc, temp.resolve("pool.db"));
    verifyThresholdDowngradeRejectionAndSwitch(baseSvc, poolSvc, temp.resolve("threshold.db"));
    verifyPersistenceAcrossReopen(poolSvc, temp.resolve("reopen.db"));
    System.out.println("L029_WISHLIST_POOL_AND_THRESHOLD_TEST_PASSED");
  }

  private static ReturneeWishlistService loadTestService(Path resRoot) throws Exception {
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

  private static void verifyItemIdSyntaxRejection(
      ReturneeWishlistService baseSvc, ReturneeWishlistService poolSvc, Path dbFile)
      throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    List<String> invalidIds = List.of(
        "",
        "   ",
        " Pool_Sword_Lv60 ",
        "Pool_Sword\0_Nul",
        "Pool_Sword\nInject",
        "Pool_Sword'; DROP TABLE p14_returnee_wishlist;--",
        "Pool-Sword-Dash",
        "A".repeat(161));
    try (Connection conn = DriverManager.getConnection(url)) {
      for (String badId : invalidIds) {
        checkThrows(IllegalArgumentException.class,
            () -> baseSvc.setWishlist(conn, 101L, badId, 10, 100L),
            "Base service must reject malformed itemId");
        checkThrows(IllegalArgumentException.class,
            () -> poolSvc.setWishlist(conn, 101L, badId, 10, 100L),
            "Pool service setWishlist must reject malformed itemId");
        checkThrows(IllegalArgumentException.class,
            () -> poolSvc.setWishlistForCharacter(conn, 101L, 1, 65, badId, 100L),
            "Pool service setWishlistForCharacter must reject malformed itemId");
      }
      checkThrows(IllegalArgumentException.class,
          () -> baseSvc.setWishlist(conn, 101L, null, 10, 100L),
          "Null itemId must be rejected");
      checkThrows(IllegalArgumentException.class,
          () -> new WishlistPoolEntry("Bad\0Id", Set.of(1), 1, 70, 5),
          "Pool entry must reject NUL byte in itemId");
    }
  }

  private static void verifyPoolMembershipAndClassLevelChecks(
      ReturneeWishlistService poolSvc, Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      checkThrows(IllegalArgumentException.class,
          () -> poolSvc.setWishlist(conn, 201L, "GM_Unlisted_Sword", 1, 100L),
          "Out-of-pool item must be rejected by setWishlist");
      checkThrows(IllegalArgumentException.class,
          () -> poolSvc.setWishlistForCharacter(conn, 201L, 1, 65, "GM_Unlisted_Sword", 100L),
          "Out-of-pool item must be rejected by setWishlistForCharacter");

      checkThrows(IllegalArgumentException.class,
          () -> poolSvc.setWishlistForCharacter(conn, 201L, 2, 65, "Pool_Sword_Lv60", 100L),
          "Cross-class selection must be rejected");
      checkThrows(IllegalArgumentException.class,
          () -> poolSvc.setWishlistForCharacter(conn, 201L, 1, 59, "Pool_Sword_Lv60", 100L),
          "Below-minLevel selection must be rejected");
      checkThrows(IllegalArgumentException.class,
          () -> poolSvc.setWishlistForCharacter(conn, 201L, 1, 71, "Pool_Sword_Lv60", 100L),
          "Above-maxLevel selection must be rejected");

      var viaLegacy = poolSvc.setWishlist(conn, 202L, "Pool_Sword_Lv60", 1, 100L);
      check(viaLegacy.threshold() == 6 && viaLegacy.clears() == 0 && !viaLegacy.guaranteedReady(),
          "Configured pool must enforce server pityThreshold=6 over client arg=1");

      var viaChar = poolSvc.setWishlistForCharacter(conn, 201L, 1, 65, "Pool_Sword_Lv60", 100L);
      check("Pool_Sword_Lv60".equals(viaChar.targetItemId()) && viaChar.threshold() == 6,
          "Eligible character must persist pool item with authoritative threshold=6");
    }
  }

  private static void verifyThresholdDowngradeRejectionAndSwitch(
      ReturneeWishlistService baseSvc, ReturneeWishlistService poolSvc, Path dbFile)
      throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      baseSvc.setWishlist(conn, 301L, "Equip_Base_01", 6, 100L);
      baseSvc.recordStageClear(conn, 301L, false, 150L);

      checkThrows(IllegalArgumentException.class,
          () -> baseSvc.setWishlist(conn, 301L, "Equip_Base_01", 1, 200L),
          "Same-target threshold downgrade (6 -> 1) must throw IllegalArgumentException");
      var unchanged = baseSvc.readStatus(conn, 301L);
      check(unchanged.clears() == 1 && unchanged.threshold() == 6 && !unchanged.guaranteedReady(),
          "Rejected downgrade must keep original clears=1 and threshold=6");

      var kept = baseSvc.setWishlist(conn, 301L, "Equip_Base_01", 6, 250L);
      check(kept.clears() == 1 && kept.threshold() == 6,
          "Re-saving same target with same threshold must preserve clears");

      poolSvc.setWishlistForCharacter(conn, 302L, 1, 65, "Pool_Sword_Lv60", 100L);
      poolSvc.recordStageClear(conn, 302L, true, 150L);
      var samePoolTarget = poolSvc.setWishlistForCharacter(conn, 302L, 1, 65, "Pool_Sword_Lv60", 200L);
      check(samePoolTarget.clears() == 2 && samePoolTarget.threshold() == 6,
          "Re-saving same in-pool target must preserve clears=2 and threshold=6");

      var switched = poolSvc.setWishlistForCharacter(conn, 302L, 1, 65, "Pool_Ring_All", 300L);
      check("Pool_Ring_All".equals(switched.targetItemId())
          && switched.clears() == 0 && switched.threshold() == 4 && !switched.guaranteedReady(),
          "Switching to another valid in-pool target must reset clears=0 and apply new threshold=4");
    }
  }

  private static void verifyPersistenceAcrossReopen(
      ReturneeWishlistService poolSvc, Path dbFile) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      poolSvc.setWishlistForCharacter(conn, 401L, 2, 68, "Pool_Staff_Lv65", 100L);
      poolSvc.recordStageClear(conn, 401L, true, 200L);
      poolSvc.recordStageClear(conn, 401L, false, 300L);
    }
    try (Connection reopened = DriverManager.getConnection(url)) {
      var st = poolSvc.readStatus(reopened, 401L);
      check("Pool_Staff_Lv65".equals(st.targetItemId())
          && st.clears() == 3 && st.threshold() == 8 && !st.guaranteedReady(),
          "Reopened SQLite must preserve targetItemId, clears=3, and threshold=8");
      var sameAfterReopen =
          poolSvc.setWishlistForCharacter(reopened, 401L, 2, 68, "Pool_Staff_Lv65", 400L);
      check(sameAfterReopen.clears() == 3 && sameAfterReopen.threshold() == 8,
          "Same-target update after reopen must preserve clears=3 and threshold=8");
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
