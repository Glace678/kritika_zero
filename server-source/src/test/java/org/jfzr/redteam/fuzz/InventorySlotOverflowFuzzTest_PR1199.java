/* 【模块职责】L062 背包页签与格位越界模糊回归套件，覆盖极端边界矩阵与确定性伪随机输入。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 L062_InventoryTabCapacityGuard，验证非法页签 100% 拒绝与合法 ROLE/AVATAR 页签兼容。
 * 【线程模型与不变量】固定随机种子单线程可复现运行，测试结束后清理临时库；零静默回退至 PENDING(12)。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类，核对矩阵与模糊用例全绿。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Random;
import java.util.Set;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.redteam.guards.L062_InventoryTabCapacityGuard;

public final class InventorySlotOverflowFuzzTest_PR1199 {
  private static final int[] TAB_MATRIX = {
    Integer.MIN_VALUE, -1, 0, 1, 4, 6, 12, 999, Integer.MAX_VALUE
  };

  private static final int[] SLOT_MATRIX = {
    Integer.MIN_VALUE, -1, 0, 23, 24, 31, 32, Integer.MAX_VALUE - 1, Integer.MAX_VALUE
  };

  private static final Set<Integer> ROLE_TABS = Set.of(0, 1);
  private static final Set<Integer> NON_ROLE_VALID_TABS = Set.of(4, 6);
  private static final long FUZZ_SEED = 0x620062L;
  private static final int FUZZ_ITERATIONS = 2000;

  private static int assertions = 0;

  private InventorySlotOverflowFuzzTest_PR1199() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l062-fuzz-test-");
    Path dbFile = tmpDir.resolve("l062_fuzz.db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      initFixture(conn);
      int matrixCases = runBoundaryMatrix(conn);
      int fuzzCases = runDeterministicFuzz(conn);
      int codeFuzzCases = runTabCodeStringFuzz();
      System.out.println(
          "InventorySlotOverflowFuzzTest PASS: matrix="
              + matrixCases
              + ", intFuzz="
              + fuzzCases
              + ", codeFuzz="
              + codeFuzzCases
              + ", assertions="
              + assertions);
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

      st.execute("INSERT INTO game_character(id, level) VALUES(2001, 1)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 24, 0, 'GeneralInfo_CN.xml')");

      st.execute("INSERT INTO inventory_tab_map VALUES(0, 'EQUIPMENT_TAB', 'ROLE')");
      st.execute("INSERT INTO inventory_tab_map VALUES(1, 'CONSUME_TAB', 'ROLE')");
      st.execute("INSERT INTO inventory_tab_map VALUES(4, 'QUEST_TAB', 'QUEST')");
      st.execute("INSERT INTO inventory_tab_map VALUES(6, 'AVATAR_TAB', 'AVATAR')");
      st.execute("INSERT INTO inventory_tab_map VALUES(12, 'PENDING', 'PENDING')");
    }
  }

  private static int runBoundaryMatrix(Connection conn) throws Exception {
    int executed = 0;
    for (int tab : TAB_MATRIX) {
      int expectedCap = expectedCapacity(tab);
      int actualCap = L062_InventoryTabCapacityGuard.resolveStrictCapacity(conn, 2001L, tab);
      check(
          actualCap == expectedCap,
          "matrix tab=" + tab + " expected cap=" + expectedCap + ", got " + actualCap);
      for (int slot : SLOT_MATRIX) {
        verifySlotDecision(conn, tab, slot, expectedCap);
        executed++;
      }
    }
    return executed;
  }

  private static int runDeterministicFuzz(Connection conn) throws Exception {
    Random rng = new Random(FUZZ_SEED);
    for (int i = 0; i < FUZZ_ITERATIONS; i++) {
      int tab = pickFuzzTab(rng, i);
      int slot = pickFuzzSlot(rng, i);
      int expectedCap = expectedCapacity(tab);
      int actualCap = L062_InventoryTabCapacityGuard.resolveStrictCapacity(conn, 2001L, tab);
      check(
          actualCap == expectedCap,
          "fuzz#" + i + " tab=" + tab + " expected cap=" + expectedCap + ", got " + actualCap);
      verifySlotDecision(conn, tab, slot, expectedCap);
    }
    return FUZZ_ITERATIONS;
  }

  private static int runTabCodeStringFuzz() {
    Random rng = new Random(FUZZ_SEED ^ 0xA5A5A5L);
    String[] hostileSeeds = {
      null,
      "",
      " ",
      "\t\n",
      "PENDING",
      "pending",
      " PENDING ",
      "CONSUME_TAB_EXTRA",
      "EQUIPMENT",
      "AVATAR_TAB\0",
      "12",
      "-1",
      "SELECT * FROM inventory_tab_map"
    };
    int count = 0;
    for (String hostile : hostileSeeds) {
      expectIllegalTabCode(hostile);
      count++;
    }
    for (int i = 0; i < 500; i++) {
      String token = randomToken(rng);
      expectIllegalTabCode(token);
      count++;
    }
    return count;
  }

  private static int expectedCapacity(int tab) {
    if (ROLE_TABS.contains(tab)) {
      return 24;
    }
    if (NON_ROLE_VALID_TABS.contains(tab)) {
      return FeatureConfig.INVENTORY_CAP;
    }
    return 0;
  }

  private static void verifySlotDecision(Connection conn, int tab, int slot, int expectedCap)
      throws Exception {
    boolean shouldAllow = expectedCap > 0 && slot >= 0 && slot < expectedCap;
    if (shouldAllow) {
      int cap = L062_InventoryTabCapacityGuard.requireSlotWithinStrictCapacity(conn, 2001L, tab, slot);
      check(cap == expectedCap, "allowed slot returned unexpected cap=" + cap);
      return;
    }
    try {
      L062_InventoryTabCapacityGuard.requireSlotWithinStrictCapacity(conn, 2001L, tab, slot);
      throw new AssertionError("Expected rejection for tab=" + tab + ", slot=" + slot);
    } catch (IllegalArgumentException expected) {
      assertions++;
    }
  }

  private static int pickFuzzTab(Random rng, int step) {
    int bucket = step % 5;
    if (bucket == 0) {
      return -1 - rng.nextInt(10000);
    }
    if (bucket == 1) {
      return 12 + rng.nextInt(5000);
    }
    if (bucket == 2) {
      return TAB_MATRIX[rng.nextInt(TAB_MATRIX.length)];
    }
    if (bucket == 3) {
      return rng.nextInt(20) - 5;
    }
    return rng.nextInt();
  }

  private static int pickFuzzSlot(Random rng, int step) {
    int bucket = step % 4;
    if (bucket == 0) {
      return SLOT_MATRIX[rng.nextInt(SLOT_MATRIX.length)];
    }
    if (bucket == 1) {
      return rng.nextInt(64) - 16;
    }
    if (bucket == 2) {
      return -1 - rng.nextInt(10000);
    }
    return rng.nextInt();
  }

  private static String randomToken(Random rng) {
    int len = 1 + rng.nextInt(18);
    StringBuilder sb = new StringBuilder(len + 4);
    sb.append("FUZZ_");
    for (int i = 0; i < len; i++) {
      sb.append((char) ('A' + rng.nextInt(26)));
    }
    return sb.toString();
  }

  private static void expectIllegalTabCode(String raw) {
    try {
      int idx = L062_InventoryTabCapacityGuard.parseStrictTabIndex(raw);
      throw new AssertionError("Expected IllegalArgumentException for tab code '" + raw + "', got " + idx);
    } catch (IllegalArgumentException expected) {
      assertions++;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("InventorySlotOverflowFuzzTest FAIL: " + message);
    }
    assertions++;
  }
}
