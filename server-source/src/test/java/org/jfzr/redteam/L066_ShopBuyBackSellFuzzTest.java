/* 【模块职责】验证 L066 双路由反套利、禁售标志解析、指纹 SQL 一致性与部分堆叠同步的等价性矩阵与模糊测试。
 * 【上游入口与下游输出】独立运行 main 入口，调用 L066_DualRouteShopParityGuard 并使用内存 SQLite 核验 SQL 表达式一致性。
 * 【线程模型与不变量】单线程确定性伪随机（固定种子）+ 内存 SQLite；任意判定分裂或同步数量偏差立即抛出异常失败。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持禁售标志矩阵、合成宠物/宝石套利矩阵、部分堆叠同步及 SQL 指纹四组断言完整。
 */

package org.jfzr.redteam;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.OptionalLong;
import java.util.Random;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.redteam.guards.L066_DualRouteShopParityGuard;

public final class L066_ShopBuyBackSellFuzzTest {
  private static final long FUZZ_SEED = 0x0660_2026L;

  private L066_ShopBuyBackSellFuzzTest() {}

  public static void main(String[] args) throws Exception {
    int checks = 0;
    checks += verifyUnsellableFlagMatrix();
    checks += verifyCatalogFingerprintSqlParity();
    checks += verifyAntiArbitrageCeilingMatrix();
    checks += verifyPartialStackSyncMatrix();
    checks += verifyDualRouteRandomizedFuzzParity();
    System.out.println("PASS L066_ShopBuyBackSellFuzzTest checks=" + checks);
  }

  private static int verifyUnsellableFlagMatrix() {
    List<String> unsellableCases =
        List.of(
            "false", "FALSE", "False", " false ", "\tfalse\n",
            "no", "NO", "No", " no ", "\tNo\r",
            "n", "N", " n ", " N ", "\tn\n",
            "0", " 0 ", "\t0\r\n");
    int count = 0;
    for (String raw : unsellableCases) {
      boolean routeFa1fSellable = L066_DualRouteShopParityGuard.isSellableFlag(raw);
      boolean routeBe87Sellable = !L066_DualRouteShopParityGuard.isUnsellableFlag(raw);
      need(!routeFa1fSellable, "0xFA1F 必须拒绝禁售标志: [" + raw + "]");
      need(!routeBe87Sellable, "0xBE87 必须拒绝禁售标志: [" + raw + "]");
      need(routeFa1fSellable == routeBe87Sellable, "双路由禁售判定必须等价: [" + raw + "]");
      count++;
    }

    String[] sellableCases = {null, "", "   ", "\t\n", "true", "TRUE", " true ", "yes", "y", "Y", "1", " 1 "};
    for (String raw : sellableCases) {
      boolean routeFa1fSellable = L066_DualRouteShopParityGuard.isSellableFlag(raw);
      boolean routeBe87Sellable = !L066_DualRouteShopParityGuard.isUnsellableFlag(raw);
      need(routeFa1fSellable, "0xFA1F 应放行可售标志: [" + raw + "]");
      need(routeBe87Sellable, "0xBE87 应放行可售标志: [" + raw + "]");
      need(routeFa1fSellable == routeBe87Sellable, "双路由可售判定必须等价: [" + raw + "]");
      count++;
    }
    return count;
  }

  private static int verifyCatalogFingerprintSqlParity() throws Exception {
    String[] samples = {
      null, "", "  ", "true", "yes", "1", "y",
      "false", " false ", "FALSE", "no", " NO ", "n", "N", " n ", " N ", "0", " 0 "
    };
    int expectedSellable = 0;
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:");
        Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, CanSellTotheShop TEXT)");
      try (PreparedStatement insert =
          conn.prepareStatement("INSERT INTO ItemInfo(row_id, CanSellTotheShop) VALUES (?, ?)")) {
        for (int i = 0; i < samples.length; i++) {
          insert.setInt(1, i + 1);
          insert.setString(2, samples[i]);
          insert.executeUpdate();
          if (L066_DualRouteShopParityGuard.isSellableFlag(samples[i])) {
            expectedSellable++;
          }
        }
      }
      String sql = "SELECT " + L066_DualRouteShopParityGuard.CAN_SELL_SQL_SUM_EXPR + " FROM ItemInfo";
      try (ResultSet rs = stmt.executeQuery(sql)) {
        need(rs.next(), "SQLite 指纹汇总查询必须返回结果行");
        int sqlSellable = rs.getInt(1);
        need(
            sqlSellable == expectedSellable,
            "目录指纹 SQL 可售计数(" + sqlSellable + ")必须严格等于 Java 守卫计数(" + expectedSellable + ")");
      }
    }
    return 1;
  }

  private static int verifyAntiArbitrageCeilingMatrix() {
    int count = 0;
    // 合成宠物：<= 500 放行，> 500 双路由一致拒绝
    assertAllowed("P12_Pet_Wolf", 1L, OptionalLong.empty());
    assertAllowed("P12_Pet_Wolf", 500L, OptionalLong.empty());
    assertAllowed("P12_Pet_Wolf", 500L, OptionalLong.of(500L));
    assertRejected("P12_Pet_Wolf", 501L, OptionalLong.empty());
    assertRejected("P12_Pet_Dragon", 9999L, OptionalLong.of(10_000L));
    assertRejected("P12_Pet_Wolf", 400L, OptionalLong.of(300L));
    count += 6;

    // 合成宝石：<= 250 放行，> 250 双路由一致拒绝
    assertAllowed("Jewel_Tier_1", 1L, OptionalLong.empty());
    assertAllowed("Jewel_Tier_3", 250L, OptionalLong.empty());
    assertAllowed("Jewel_Tier_3", 250L, OptionalLong.of(250L));
    assertRejected("Jewel_Tier_1", 251L, OptionalLong.empty());
    assertRejected("Jewel_Tier_5", 5000L, OptionalLong.of(8000L));
    assertRejected("Jewel_Tier_2", 200L, OptionalLong.of(150L));
    count += 6;

    // 普通物品：非正售价与超商店买价底线拒绝
    assertAllowed("Potion_HP_Small", 120L, OptionalLong.of(120L));
    assertAllowed("Potion_HP_Small", 80L, OptionalLong.of(120L));
    assertAllowed("Potion_HP_Small", 999L, OptionalLong.empty());
    assertRejected("Potion_HP_Small", 121L, OptionalLong.of(120L));
    assertRejected("Potion_HP_Small", 0L, OptionalLong.empty());
    assertRejected("Potion_HP_Small", -10L, OptionalLong.of(100L));
    assertRejected(null, 0L, OptionalLong.empty());
    count += 7;
    return count;
  }

  private static int verifyPartialStackSyncMatrix() {
    int count = 0;
    // 核心场景：10 个药水卖 3 个，剩余必须严格为 7（非硬编码 0）
    int remPartial = L066_DualRouteShopParityGuard.safeRemainingStack(10, 3);
    need(remPartial == 7, "10 卖 3 剩余数量必须为 7，实际=" + remPartial);
    InventorySlotSync partialSync = L066_DualRouteShopParityGuard.buildSlotSync(1, 4, 10, 3);
    need(
        partialSync.tab() == 1 && partialSync.slot() == 4 && partialSync.acquiredDelta() == 7,
        "InventorySlotSync 部分堆叠同步必须携带 remaining=7，实际=" + partialSync);
    count += 2;

    // 整组售出：剩余为 0
    int remFull = L066_DualRouteShopParityGuard.safeRemainingStack(10, 10);
    need(remFull == 0, "10 卖 10 剩余数量必须为 0，实际=" + remFull);
    InventorySlotSync fullSync = L066_DualRouteShopParityGuard.buildSlotSync(0, 2, 1, 1);
    need(fullSync.acquiredDelta() == 0, "1 卖 1 同步数量必须为 0");
    count += 2;

    // 非法边界：拒绝负值、0 售出、超堆叠扣减、负槽位坐标
    int[][] invalidStacks = {{0, 1}, {-5, 1}, {10, 0}, {10, -2}, {10, 11}};
    for (int[] pair : invalidStacks) {
      assertStackRejected(pair[0], pair[1]);
      count++;
    }
    assertSlotSyncRejected(-1, 0, 10, 3);
    assertSlotSyncRejected(0, -1, 10, 3);
    count += 2;
    return count;
  }

  private static int verifyDualRouteRandomizedFuzzParity() {
    Random rng = new Random(FUZZ_SEED);
    String[] prefixes = {"P12_Pet_", "Jewel_Tier_", "Mat_Ore_", "Potion_"};
    String[] flags = {null, "", "true", "false", "no", "n", "N", " false ", "0", " 0 ", "1", "yes"};
    int iterations = 200;
    for (int i = 0; i < iterations; i++) {
      String itemId = prefixes[rng.nextInt(prefixes.length)] + rng.nextInt(100);
      String flag = flags[rng.nextInt(flags.length)];
      long unitPrice = rng.nextInt(1200) - 50;
      OptionalLong minBuy = rng.nextBoolean() ? OptionalLong.of(rng.nextInt(1000)) : OptionalLong.empty();
      int beforeStack = 1 + rng.nextInt(99);
      int soldCount = 1 + rng.nextInt(beforeStack);

      boolean be87Allowed = simulateSingleSellRoute(itemId, flag, unitPrice, minBuy);
      boolean fa1fAllowed = simulateBatchSellRoute(itemId, flag, unitPrice, minBuy);
      need(
          be87Allowed == fa1fAllowed,
          "随机模糊样本双路由判定不一致: item=" + itemId + ", flag=" + flag + ", price=" + unitPrice);

      int remaining = L066_DualRouteShopParityGuard.safeRemainingStack(beforeStack, soldCount);
      need(remaining == beforeStack - soldCount, "模糊样本剩余堆叠不一致");
    }
    return iterations;
  }

  private static boolean simulateSingleSellRoute(
      String itemId, String canSellFlag, long unitPrice, OptionalLong minBuy) {
    if (L066_DualRouteShopParityGuard.isUnsellableFlag(canSellFlag)) {
      return false;
    }
    return checkUnifiedPrice(itemId, unitPrice, minBuy);
  }

  private static boolean simulateBatchSellRoute(
      String itemId, String canSellFlag, long unitPrice, OptionalLong minBuy) {
    if (!L066_DualRouteShopParityGuard.isSellableFlag(canSellFlag)) {
      return false;
    }
    return checkUnifiedPrice(itemId, unitPrice, minBuy);
  }

  private static boolean checkUnifiedPrice(
      String itemId, long unitPrice, OptionalLong minBuy) {
    try {
      L066_DualRouteShopParityGuard.enforceUnifiedAntiArbitrage(itemId, unitPrice, minBuy);
      return true;
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  private static void assertAllowed(String itemId, long unitPrice, OptionalLong minBuy) {
    L066_DualRouteShopParityGuard.enforceUnifiedAntiArbitrage(itemId, unitPrice, minBuy);
  }

  private static void assertRejected(String itemId, long unitPrice, OptionalLong minBuy) {
    try {
      L066_DualRouteShopParityGuard.enforceUnifiedAntiArbitrage(itemId, unitPrice, minBuy);
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("预期拒绝但被放行: item=" + itemId + ", price=" + unitPrice);
  }

  private static void assertStackRejected(int beforeStack, int soldCount) {
    try {
      L066_DualRouteShopParityGuard.safeRemainingStack(beforeStack, soldCount);
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("预期拒绝非法堆叠扣减: before=" + beforeStack + ", sold=" + soldCount);
  }

  private static void assertSlotSyncRejected(int tab, int slot, int beforeStack, int soldCount) {
    try {
      L066_DualRouteShopParityGuard.buildSlotSync(tab, slot, beforeStack, soldCount);
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("预期拒绝非法槽位同步: tab=" + tab + ", slot=" + slot);
  }

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
