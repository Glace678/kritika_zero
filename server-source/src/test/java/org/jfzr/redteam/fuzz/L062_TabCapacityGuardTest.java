/* 【模块职责】L062 页签容量防御胶囊单元测试与 VULN-1 基线复现断言。
 * 【上游入口与下游输出】构造隔离临时 SQLite 数据库，校验 L062_InventoryTabCapacityGuard 与既有 InventoryCapacityDao/InventoryTabIndex 的行为差异。
 * 【线程模型与不变量】单线程隔离临时库运行，结束时自动清理临时目录；断言非法页签 100% fail-closed 且正常 ROLE/AVATAR/QUEST 页签不受误伤。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类，验证所有断言全绿。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.redteam.guards.L062_InventoryTabCapacityGuard;
import org.jfzr.util.InventoryTabIndex;

public final class L062_TabCapacityGuardTest {
  private static int passed = 0;

  private L062_TabCapacityGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l062-guard-test-");
    Path dbFile = tmpDir.resolve("l062_test.db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      initFixture(conn);
      testVuln1BaselineEvidence(conn);
      testStrictRoleTabCapacityAndExpansion(conn);
      testStrictNonRoleRegisteredTabsPreserved(conn);
      testStrictRejectsIllegalAndPendingTabs(conn);
      testParseStrictTabIndex(conn);
      testRequireSlotWithinStrictCapacityAndConservation(conn);
      System.out.println("L062_TabCapacityGuardTest PASS: assertions=" + passed);
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void initFixture(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INTEGER)");
      st.execute(
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER, updated_at TEXT)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("CREATE TABLE inventory_tab_map(tab_value INTEGER, code TEXT, scope TEXT)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER, tab INTEGER,"
              + " slot_index INTEGER, item_id TEXT, stack_count INTEGER)");

      st.execute("INSERT INTO game_character(id, level) VALUES(1001, 1)");
      st.execute("INSERT INTO game_character(id, level) VALUES(1002, 20)");
      st.execute("INSERT INTO character_inventory_expansion VALUES(1002, 1001, '2026-01-01')");

      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 24, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(10, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 40, 1, 'GeneralInfo_CN.xml')");

      st.execute("INSERT INTO inventory_tab_map VALUES(0, 'EQUIPMENT_TAB', 'ROLE')");
      st.execute("INSERT INTO inventory_tab_map VALUES(1, 'CONSUME_TAB', 'ROLE')");
      st.execute("INSERT INTO inventory_tab_map VALUES(2, 'JEWEL_TAB', 'ROLE')");
      st.execute("INSERT INTO inventory_tab_map VALUES(3, 'MATERIAL_TAB', 'ROLE')");
      st.execute("INSERT INTO inventory_tab_map VALUES(4, 'QUEST_TAB', 'QUEST')");
      st.execute("INSERT INTO inventory_tab_map VALUES(6, 'AVATAR_TAB', 'AVATAR')");
      st.execute("INSERT INTO inventory_tab_map VALUES(11, 'PET_TAB', 'PET')");
      st.execute("INSERT INTO inventory_tab_map VALUES(12, 'PENDING', 'PENDING')");
      st.execute("INSERT INTO inventory_tab_map VALUES(-1, 'CORRUPT_NEG', 'ROLE')");
      st.execute("INSERT INTO inventory_tab_map VALUES(77, 'BLANK_SCOPE', '   ')");

      st.execute("INSERT INTO character_inventory VALUES(1, 1001, 1, 0, 'ITEM_POTION', 5)");
    }
  }

  private static void testVuln1BaselineEvidence(Connection conn) throws Exception {
    int legacyValidTab1 = InventoryCapacityDao.capacity(conn, 1001L, 1);
    int legacyNeg = InventoryCapacityDao.capacity(conn, 1001L, -1);
    int legacyPending = InventoryCapacityDao.capacity(conn, 1001L, 12);
    int legacyUnreg = InventoryCapacityDao.capacity(conn, 1001L, 999);

    check(legacyValidTab1 == 24, "baseline validTab1 expected 24, got " + legacyValidTab1);
    check(
        legacyPending == FeatureConfig.INVENTORY_CAP,
        "baseline tab(12) expected fail-open 32, got " + legacyPending);
    check(
        legacyUnreg == FeatureConfig.INVENTORY_CAP,
        "baseline tab(999) expected fail-open 32, got " + legacyUnreg);
    check(
        legacyNeg == 24 || legacyNeg == FeatureConfig.INVENTORY_CAP,
        "baseline tab(-1) fail-open confirmed: " + legacyNeg);
    check(InventoryTabIndex.of(null) == 12, "legacy InventoryTabIndex.of(null) == 12");
    check(InventoryTabIndex.of("UNKNOWN_TAB") == 12, "legacy InventoryTabIndex.of(UNKNOWN) == 12");
  }

  private static void testStrictRoleTabCapacityAndExpansion(Connection conn) throws Exception {
    for (int tab : new int[] {0, 1, 2, 3}) {
      int capBase = L062_InventoryTabCapacityGuard.resolveStrictCapacity(conn, 1001L, tab);
      check(capBase == 24, "ROLE tab " + tab + " base capacity expected 24, got " + capBase);
      int capExpanded = L062_InventoryTabCapacityGuard.resolveStrictCapacity(conn, 1002L, tab);
      check(
          capExpanded == 40,
          "ROLE tab " + tab + " expanded capacity expected 40, got " + capExpanded);
    }
  }

  private static void testStrictNonRoleRegisteredTabsPreserved(Connection conn) throws Exception {
    for (int tab : new int[] {4, 6, 11}) {
      int cap = L062_InventoryTabCapacityGuard.resolveStrictCapacity(conn, 1001L, tab);
      check(
          cap == FeatureConfig.INVENTORY_CAP,
          "registered non-ROLE tab " + tab + " expected " + FeatureConfig.INVENTORY_CAP + ", got " + cap);
      check(
          L062_InventoryTabCapacityGuard.isRegisteredActiveTab(conn, tab),
          "non-ROLE tab " + tab + " should be active");
    }
  }

  private static void testStrictRejectsIllegalAndPendingTabs(Connection conn) throws Exception {
    int[] illegalTabs = {Integer.MIN_VALUE, -1, 5, 12, 13, 77, 999, Integer.MAX_VALUE};
    for (int tab : illegalTabs) {
      int cap = L062_InventoryTabCapacityGuard.resolveStrictCapacity(conn, 1001L, tab);
      check(cap == 0, "illegal tab " + tab + " expected strict capacity 0, got " + cap);
      check(
          !L062_InventoryTabCapacityGuard.isRegisteredActiveTab(conn, tab),
          "illegal tab " + tab + " must not be active");
      expectIllegalArg(
          () -> L062_InventoryTabCapacityGuard.resolveStrictCapacityOrThrow(conn, 1001L, tab),
          "resolveStrictCapacityOrThrow(" + tab + ")");
    }
    expectIllegalArg(
        () -> L062_InventoryTabCapacityGuard.resolveStrictCapacity(conn, 0L, 1),
        "characterId=0");
    expectIllegalArg(
        () -> L062_InventoryTabCapacityGuard.resolveStrictCapacity(null, 1001L, 1),
        "null connection");
  }

  private static void testParseStrictTabIndex(Connection conn) throws Exception {
    String[] validCodes = {
      "EQUIPMENT_TAB",
      "CONSUME_TAB",
      "JEWEL_TAB",
      "MATERIAL_TAB",
      "QUEST_TAB",
      "CRYSTAL_TAB",
      "AVATAR_TAB",
      "PET_EQUIPMENT_TAB",
      "PET_MATERIAL_TAB",
      "PET_CONSUME_TAB",
      "PET_EXTEND_TAB",
      "PET_TAB"
    };
    for (int expected = 0; expected < validCodes.length; expected++) {
      int parsed = L062_InventoryTabCapacityGuard.parseStrictTabIndex(validCodes[expected]);
      check(parsed == expected, validCodes[expected] + " expected " + expected + ", got " + parsed);
    }
    check(
        L062_InventoryTabCapacityGuard.parseStrictTabIndex("  consume_tab ") == 1,
        "trimmed lowercase consume_tab expected 1");
    check(
        L062_InventoryTabCapacityGuard.resolveStrictTabValue(conn, "AVATAR_TAB") == 6,
        "resolveStrictTabValue(AVATAR_TAB) expected 6");

    String[] invalidCodes = {null, "", "   ", "PENDING", "pending", "UNKNOWN_TAB", "-1", "12"};
    for (String bad : invalidCodes) {
      expectIllegalArg(
          () -> L062_InventoryTabCapacityGuard.parseStrictTabIndex(bad),
          "parseStrictTabIndex(" + bad + ")");
    }
  }

  private static void testRequireSlotWithinStrictCapacityAndConservation(Connection conn)
      throws Exception {
    long beforeCount = countInventoryRows(conn);
    check(
        L062_InventoryTabCapacityGuard.requireSlotWithinStrictCapacity(conn, 1001L, 1, 0) == 24,
        "tab=1 slot=0 allowed");
    check(
        L062_InventoryTabCapacityGuard.requireSlotWithinStrictCapacity(conn, 1001L, 1, 23) == 24,
        "tab=1 slot=23 allowed");
    check(
        L062_InventoryTabCapacityGuard.requireSlotWithinStrictCapacity(conn, 1001L, 6, 31) == 32,
        "AVATAR tab=6 slot=31 allowed");

    expectIllegalArg(
        () -> L062_InventoryTabCapacityGuard.requireSlotWithinStrictCapacity(conn, 1001L, 1, -1),
        "tab=1 slot=-1");
    expectIllegalArg(
        () -> L062_InventoryTabCapacityGuard.requireSlotWithinStrictCapacity(conn, 1001L, 1, 24),
        "tab=1 slot=24");
    expectIllegalArg(
        () -> L062_InventoryTabCapacityGuard.requireSlotWithinStrictCapacity(conn, 1001L, 6, 32),
        "tab=6 slot=32");
    expectIllegalArg(
        () -> L062_InventoryTabCapacityGuard.requireSlotWithinStrictCapacity(conn, 1001L, 12, 0),
        "PENDING tab=12 slot=0");
    expectIllegalArg(
        () -> L062_InventoryTabCapacityGuard.requireSlotWithinStrictCapacity(conn, 1001L, 999, 0),
        "unregistered tab=999 slot=0");

    long afterCount = countInventoryRows(conn);
    check(beforeCount == afterCount && afterCount == 1L, "inventory row count conserved");
  }

  private static long countInventoryRows(Connection conn) throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM character_inventory")) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L062_TabCapacityGuardTest FAIL: " + message);
    }
    passed++;
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectIllegalArg(ThrowingAction action, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      passed++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }
}
