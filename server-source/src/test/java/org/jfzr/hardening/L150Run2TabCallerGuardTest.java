// 【模块职责】回归验证 5 处下游调用方对 InventoryTabIndex.isValidNamedTab 与 ofStrict 的严格守卫行为。
// 【上游入口与下游输出】独立回归测试入口；覆盖 EnchantService、EnchantWireQueries、EnhanceSync、JewelRuleCatalog 与 Phase9MarketActivities。
// 【线程模型与不变量】单线程隔离执行，临时目录与 SQLite 库在 finally 清理；确保 tab=-1/12/13 确定性拦截且 0/11 正常放行。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并执行 org.jfzr.hardening.L150Run2TabCallerGuardTest。
package org.jfzr.hardening;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.EnchantService;
import org.jfzr.feature.JewelRuleCatalog;
import org.jfzr.game.EnhanceSync;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.util.InventoryTabIndex;

public final class L150Run2TabCallerGuardTest {
  private static final int[] INVALID_TABS = {-1, 12, 13};
  private static final int[] VALID_TABS = {0, 11};
  private static int assertions;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l150-run2-tab-guard-");
    try {
      verifyEnchantService(tempDir);
      verifyEnchantWireQueries(tempDir);
      verifyEnhanceSync(tempDir);
      verifyJewelRuleCatalog(tempDir);
      verifyPhase9MarketActivities(tempDir);
    } finally {
      deleteRecursive(tempDir);
    }
    System.out.println("L150Run2TabCallerGuardTest PASSED (" + assertions + " assertions)");
  }

  private static void verifyEnchantService(Path tempDir) throws Exception {
    Path dbFile = tempDir.resolve("enchant-service.db");
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      EnchantService svc = new EnchantService(db);
      Random rng = new Random(1L);
      for (int badTab : INVALID_TABS) {
        assertIllegalArgContaining(
            () -> svc.applyEnchantAtSlot(1L, badTab, 0, false, 1, 1, 0, rng),
            "Invalid enchant inventory tab",
            "EnchantService targetTab=" + badTab);
        assertIllegalArgContaining(
            () -> svc.applyEnchantAtSlot(1L, 0, 0, false, badTab, 1, 0, rng),
            "Invalid enchant inventory tab",
            "EnchantService scrollTab=" + badTab);
      }
      for (int goodTab : VALID_TABS) {
        int otherTab = goodTab == 0 ? 11 : 0;
        assertPassesTabGuard(
            () -> svc.applyEnchantAtSlot(1L, goodTab, 0, false, otherTab, 1, 0, rng),
            "Invalid enchant inventory tab",
            "EnchantService valid tabs " + goodTab + "/" + otherTab);
      }
    }
  }

  private static void verifyEnchantWireQueries(Path tempDir) throws Exception {
    Class<?> wireClass = Class.forName("org.jfzr.economy.EnchantWireQueries");
    Method validateItemState =
        wireClass.getDeclaredMethod(
            "validateItemState", Connection.class, long.class, String.class, int.class, String.class);
    validateItemState.setAccessible(true);

    Path dbFile = tempDir.resolve("enchant-wire.db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      for (int badTab : INVALID_TABS) {
        assertIllegalArgContaining(
            () -> invokeUnwrapped(validateItemState, null, conn, 100L, "", badTab, ""),
            "Invalid inventory tab: " + badTab,
            "EnchantWireQueries tab=" + badTab);
      }
      for (int goodTab : VALID_TABS) {
        invokeUnwrapped(validateItemState, null, conn, 100L, "", goodTab, "");
        assertions++;
      }
    }
  }

  private static void verifyEnhanceSync(Path tempDir) throws Exception {
    Method parseRequest = EnhanceSync.class.getDeclaredMethod("parseRequest", byte[].class);
    parseRequest.setAccessible(true);

    for (int badTab : INVALID_TABS) {
      byte[] badTargetBody = buildEnhancePacket(badTab, 0, 4, 1, 0, EnhanceService.MATERIAL);
      check(
          invokeUnwrapped(parseRequest, null, (Object) badTargetBody) == null,
          "EnhanceSync.parseRequest 应拒绝非法 target tab=" + badTab);
    }
    for (int goodTab : VALID_TABS) {
      byte[] goodTargetBody = buildEnhancePacket(goodTab, 0, 4, 1, 0, EnhanceService.MATERIAL);
      check(
          invokeUnwrapped(parseRequest, null, (Object) goodTargetBody) != null,
          "EnhanceSync.parseRequest 应放行合法 target tab=" + goodTab);
    }

    int[] invalidMaterialTabs = {-2, 12, 13};
    for (int badMat : invalidMaterialTabs) {
      byte[] body = buildEnhancePacket(0, 0, 4, badMat, 0, EnhanceService.MATERIAL);
      check(
          invokeUnwrapped(parseRequest, null, (Object) body) == null,
          "EnhanceSync.parseRequest 应拒绝非法 materialTab=" + badMat);
    }
    int[] validMaterialTabs = {-1, 0, 11};
    for (int goodMat : validMaterialTabs) {
      byte[] body = buildEnhancePacket(0, 0, 4, goodMat, 0, EnhanceService.MATERIAL);
      check(
          invokeUnwrapped(parseRequest, null, (Object) body) != null,
          "EnhanceSync.parseRequest 应放行合法 materialTab=" + goodMat);
    }

    verifyEnhanceSyncApplyWithRunes(tempDir);
  }

  private static void verifyEnhanceSyncApplyWithRunes(Path tempDir) throws Exception {
    Path dbFile = tempDir.resolve("enhance-sync.db");
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      Random rng = new Random(2L);
      for (int badTab : INVALID_TABS) {
        assertIllegalArgContaining(
            () -> EnhanceSync.applyWithRunes(
                db, 1L, badTab, 0, true, 1, 4, EnhanceService.MATERIAL, Map.of(), false, rng, List.of()),
            "Invalid rune enhance parameters",
            "EnhanceSync.applyWithRunes worn tab=" + badTab);
      }
      for (int badMat : new int[] {-2, 12, 13}) {
        assertIllegalArgContaining(
            () -> EnhanceSync.applyWithRunes(
                db, 1L, 0, 0, false, badMat, 4, EnhanceService.MATERIAL, Map.of(), false, rng, List.of()),
            "Invalid rune enhance parameters",
            "EnhanceSync.applyWithRunes materialTab=" + badMat);
      }
    }
  }

  private static void verifyJewelRuleCatalog(Path tempDir) throws Exception {
    Method resolveOutputTab =
        JewelRuleCatalog.class.getDeclaredMethod("resolveOutputTab", String.class);
    resolveOutputTab.setAccessible(true);

    check(
        (int) invokeUnwrapped(resolveOutputTab, null, (Object) null) == 2,
        "resolveOutputTab(null) 应默认返回 JEWEL_TAB(2)");
    check(
        (int) invokeUnwrapped(resolveOutputTab, null, "") == 2,
        "resolveOutputTab('') 应默认返回 JEWEL_TAB(2)");
    for (int goodTab : VALID_TABS) {
      int actual = (int) invokeUnwrapped(resolveOutputTab, null, String.valueOf(goodTab));
      check(actual == goodTab, "resolveOutputTab 应返回合法索引 " + goodTab);
    }
    check(
        (int) invokeUnwrapped(resolveOutputTab, null, "PET_TAB") == 11,
        "resolveOutputTab('PET_TAB') 应返回 11");

    for (String badRaw : new String[] {"-1", "12", "13", "UNKNOWN_TAB", "BOGUS_TAB"}) {
      assertThrowsIllegalArg(
          () -> invokeUnwrapped(resolveOutputTab, null, badRaw),
          "resolveOutputTab 应拒绝非法值 " + badRaw);
    }
    verifyJewelXmlFailClosed(tempDir);
  }

  private static void verifyJewelXmlFailClosed(Path tempDir) throws Exception {
    Path dbDir = tempDir.resolve("jewel-db");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    String xml =
        "<Combines>\n"
            + "  <Recipe RecipeId='R_NEG' InputJewelId='J_NEG' InputCount='1' GoldCost='0' OutputJewelId='O_NEG' OutputCount='1' OutputTab='-1'/>\n"
            + "  <Recipe RecipeId='R_ZERO' InputJewelId='J_ZERO' InputCount='1' GoldCost='0' OutputJewelId='O_ZERO' OutputCount='1' OutputTab='0'/>\n"
            + "  <Recipe RecipeId='R_ELEVEN' InputJewelId='J_ELEVEN' InputCount='1' GoldCost='0' OutputJewelId='O_ELEVEN' OutputCount='1' OutputTab='11'/>\n"
            + "  <Recipe RecipeId='R_TWELVE' InputJewelId='J_TWELVE' InputCount='1' GoldCost='0' OutputJewelId='O_TWELVE' OutputCount='1' OutputTab='12'/>\n"
            + "  <Recipe RecipeId='R_THIRTEEN' InputJewelId='J_THIRTEEN' InputCount='1' GoldCost='0' OutputJewelId='O_THIRTEEN' OutputCount='1' OutputTab='13'/>\n"
            + "  <Recipe RecipeId='R_UNKNOWN' InputJewelId='J_UNKNOWN' InputCount='1' GoldCost='0' OutputJewelId='O_UNKNOWN' OutputCount='1' OutputTab='UNKNOWN_TAB'/>\n"
            + "</Combines>\n";
    Files.writeString(itemDir.resolve("EnchantJewelCombineInfo.xml"), xml, StandardCharsets.UTF_8);

    JewelRuleCatalog.Rules rules = JewelRuleCatalog.loadFromDirectory(dbDir);
    check(rules.findCombineRecipe("J_ZERO") != null && rules.findCombineRecipe("J_ZERO").outputTab() == 0,
        "XML OutputTab=0 应正常加载");
    check(rules.findCombineRecipe("J_ELEVEN") != null && rules.findCombineRecipe("J_ELEVEN").outputTab() == 11,
        "XML OutputTab=11 应正常加载");
    check(rules.findCombineRecipe("J_NEG") == null, "XML OutputTab=-1 应被 fail-closed 忽略");
    check(rules.findCombineRecipe("J_TWELVE") == null, "XML OutputTab=12 应被 fail-closed 忽略");
    check(rules.findCombineRecipe("J_THIRTEEN") == null, "XML OutputTab=13 应被 fail-closed 忽略");
    check(rules.findCombineRecipe("J_UNKNOWN") == null, "XML OutputTab=UNKNOWN_TAB 应被 fail-closed 忽略");
  }

  private static void verifyPhase9MarketActivities(Path tempDir) throws Exception {
    Class<?> marketClass = Class.forName("org.jfzr.feature.Phase9MarketActivities");
    Method readMailItemMeta =
        marketClass.getDeclaredMethod("readMailItemMeta", Connection.class, String.class);
    readMailItemMeta.setAccessible(true);

    Path dbFile = tempDir.resolve("phase9-market.db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      seedMarketMetaSchema(conn);
      check(readMetaTab(readMailItemMeta, conn, "Item_Valid_0") == 0, "有效页签 0 应保持为 0");
      check(readMetaTab(readMailItemMeta, conn, "Item_Valid_11") == 11, "有效页签 11 应保持为 11");
      check(
          readMetaTab(readMailItemMeta, conn, "Material_UnknownTab") == 3,
          "未知页签命中 resolveTabValue=12 时应安全兜底至 MATERIAL_TAB(3)");
      check(
          readMetaTab(readMailItemMeta, conn, "Avatar_Poison12") == 6,
          "受污染 tab_value=12 应安全兜底至 AVATAR_TAB(6)");
      check(
          readMetaTab(readMailItemMeta, conn, "Consumable_PoisonNeg") == 1,
          "受污染 tab_value=-1 应安全兜底至 CONSUME_TAB(1)");
      check(
          readMetaTab(readMailItemMeta, conn, "Consumable_Poison13") == 1,
          "受污染 tab_value=13 应安全兜底至 CONSUME_TAB(1)");
      check(
          readMetaTab(readMailItemMeta, conn, "Missing_FallbackPoison") == 1,
          "缺失 ItemInfo 且默认映射受污染为 12 时仍应返回合法 CONSUME_TAB(1)");
    }
  }

  private static void seedMarketMetaSchema(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE inventory_tab_map (code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE ItemInfo ("
              + "Id TEXT PRIMARY KEY, row_id INTEGER, Grade TEXT, "
              + "EquipInfo_MaxDurability REAL, MaxStackCount INTEGER, InventoryTab TEXT)");
      st.execute(
          "INSERT INTO inventory_tab_map(code, tab_value) VALUES "
              + "('EQUIPMENT_TAB', 0), ('PET_TAB', 11), ('POISON_12', 12), "
              + "('POISON_NEG', -1), ('POISON_13', 13), ('CONSUME_TAB', 12)");
      st.execute(
          "INSERT INTO ItemInfo(Id, row_id, Grade, EquipInfo_MaxDurability, MaxStackCount, InventoryTab) VALUES "
              + "('Item_Valid_0', 1, 'RARE', 100.0, 1, 'EQUIPMENT_TAB'),"
              + "('Item_Valid_11', 2, 'RARE', 0.0, 1, 'PET_TAB'),"
              + "('Material_UnknownTab', 3, 'LOW', 0.0, 99, 'UNMAPPED_GHOST_TAB'),"
              + "('Avatar_Poison12', 4, 'EPIC', 0.0, 1, 'POISON_12'),"
              + "('Consumable_PoisonNeg', 5, 'LOW', 0.0, 99, 'POISON_NEG'),"
              + "('Consumable_Poison13', 6, 'LOW', 0.0, 99, 'POISON_13')");
    }
  }

  private static int readMetaTab(Method readMailItemMeta, Connection conn, String item)
      throws Exception {
    Object meta = invokeUnwrapped(readMailItemMeta, null, conn, item);
    Method tabAccessor = meta.getClass().getDeclaredMethod("tab");
    tabAccessor.setAccessible(true);
    int tab = (int) tabAccessor.invoke(meta);
    check(InventoryTabIndex.isValidNamedTab(tab), "MailItemMeta.tab 必须满足 isValidNamedTab: " + tab);
    return tab;
  }

  private static byte[] buildEnhancePacket(
      int tab, int slot, int stoneSlot, int materialTab, int targetScope, String stoneId) {
    return new PacketWriter()
        .u32(Integer.toUnsignedLong(tab))
        .u32(slot)
        .fieldTag("RuneIndexes")
        .u16(52878)
        .u32(0)
        .u32(stoneSlot)
        .u32(Integer.toUnsignedLong(materialTab))
        .u32(Integer.toUnsignedLong(targetScope))
        .u8(0)
        .bytes(RoleListBuilder.wstr(stoneId))
        .u8(0)
        .toByteArray();
  }

  private static Object invokeUnwrapped(Method method, Object target, Object... args)
      throws Exception {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException ex) {
      if (ex.getCause() instanceof Exception cause) {
        throw cause;
      }
      if (ex.getCause() instanceof Error err) {
        throw err;
      }
      throw ex;
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void assertThrowsIllegalArg(ThrowingRunnable action, String label)
      throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("预期抛出 IllegalArgumentException 但未抛出: " + label);
  }

  private static void assertIllegalArgContaining(
      ThrowingRunnable action, String expectedSubstring, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      String msg = expected.getMessage() == null ? "" : expected.getMessage();
      check(msg.contains(expectedSubstring), label + " 异常信息不匹配: " + msg);
      return;
    }
    throw new AssertionError("预期抛出 IllegalArgumentException(" + expectedSubstring + "): " + label);
  }

  private static void assertPassesTabGuard(
      ThrowingRunnable action, String forbiddenSubstring, String label) {
    try {
      action.run();
      assertions++;
    } catch (IllegalArgumentException ex) {
      String msg = ex.getMessage() == null ? "" : ex.getMessage();
      check(!msg.contains(forbiddenSubstring), label + " 不应被页签守卫拒绝: " + msg);
    } catch (Exception otherDbOrStateFailure) {
      assertions++;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
    assertions++;
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // best-effort temp cleanup
        }
      });
    }
  }
}
