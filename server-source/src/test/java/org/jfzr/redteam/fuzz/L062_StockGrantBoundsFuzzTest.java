/* 【模块职责】L062 StockInventoryTransactions 发奖边界失守实弹复现与 L062_StockGrantBoundsGuard 模糊测试套件。
 * 【上下游】在隔离临时 SQLite 库中反射调用 StockInventoryTransactions 复现现状，并全量验证 L062_StockGrantBoundsGuard 边界拦截、拆堆切片、缺列兼容与资产守恒。
 * 【线程模型与不变量】单线程隔离临时库运行，结束时自动清理临时文件；断言拒绝路径前后背包总数与序列号集合 100% 守恒。
 * 【修改指南】构建 server.jar 后编译并运行本类，确认所有断言全绿且退出码为 0。
 */

package org.jfzr.redteam.fuzz;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.redteam.guards.L062_StockGrantBoundsGuard;

public final class L062_StockGrantBoundsFuzzTest {
  private static final int CHAR_ID = 1001;
  private static final String LIMITED_ITEM = "ITEM_L062_LIMITED";
  private static final String STACK_ONLY_ITEM = "ITEM_L062_STACK5_POSS10";
  private static final String UNLIMITED_ITEM = "ITEM_L062_UNLIMITED";
  private static final int[] BOUNDARY_COUNTS = {
    Integer.MIN_VALUE, -1, 0, 1, 5, 6, 20, Integer.MAX_VALUE - 1, Integer.MAX_VALUE
  };

  private static int passed = 0;

  private L062_StockGrantBoundsFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l062-stock-grant-fuzz-");
    Path fullDb = tmpDir.resolve("full_schema.db");
    Path noItemInfoDb = tmpDir.resolve("no_item_info.db");
    Path partialItemInfoDb = tmpDir.resolve("partial_item_info.db");
    try {
      runBaselineExploitRepro(fullDb);
      runGuardBoundaryMatrix(fullDb);
      runBankAndOverflowChecks(fullDb);
      runStackSlicingChecks(fullDb);
      runMinimalSchemaCompatibility(noItemInfoDb, partialItemInfoDb);
      runRandomizedFuzzOracle(fullDb);
      System.out.println("L062_StockGrantBoundsFuzzTest PASS: assertions=" + passed);
    } finally {
      Files.deleteIfExists(fullDb);
      Files.deleteIfExists(noItemInfoDb);
      Files.deleteIfExists(partialItemInfoDb);
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void runBaselineExploitRepro(Path dbFile) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      initFullSchema(conn);
      Method grantMethod = resolveGrantMethod();

      // Bug 1: MIN_VALUE, -1, 0 are silently coerced to 1 via Math.max(1, stackCount).
      for (int badCount : new int[] {Integer.MIN_VALUE, -1, 0}) {
        grantMethod.invoke(null, conn, CHAR_ID, LIMITED_ITEM, 101L, "RARE", badCount, 1, 0);
      }
      int rowsAfterBad = countRows(conn, CHAR_ID, LIMITED_ITEM);
      long sumAfterBad = sumStack(conn, CHAR_ID, LIMITED_ITEM);
      Set<String> serialsAfterBad = loadSerialSet(conn, CHAR_ID);
      check(
          rowsAfterBad == 3 && sumAfterBad == 3L && serialsAfterBad.size() == 3,
          "baseline expected 3 coerced rows/serials for MIN_VALUE/-1/0, got rows="
              + rowsAfterBad
              + " sum="
              + sumAfterBad
              + " serials="
              + serialsAfterBad.size());

      // Bug 2 & 3: caller passes maxPossessionLimit=0 and stackCount=20 -> single slot 20 > 5.
      grantMethod.invoke(null, conn, CHAR_ID, LIMITED_ITEM, 101L, "RARE", 20, 1, 0);
      int maxSingleStack = queryMaxSingleStack(conn, CHAR_ID, LIMITED_ITEM);
      long totalAfterOversize = sumStack(conn, CHAR_ID, LIMITED_ITEM);
      check(
          maxSingleStack == 20 && totalAfterOversize == 23L,
          "baseline expected single-slot 20 and total 23, got maxSingle="
              + maxSingleStack
              + " total="
              + totalAfterOversize);

      System.out.println(
          "[BASELINE-REPRO] StockInventoryTransactions coerced MIN_VALUE/-1/0 into "
              + rowsAfterBad
              + " unique rows and inserted stack_count="
              + maxSingleStack
              + " (total="
              + totalAfterOversize
              + ") bypassing MaxStackCount=5 and MaxPossessionLimit=5");
    }
  }

  private static void runGuardBoundaryMatrix(Path dbFile) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      resetInventory(conn);
      InventorySnapshot before = snapshot(conn, CHAR_ID);

      // 1. Owned = 0, ItemInfo(MaxPossessionLimit=5, MaxStackCount=5), callerLimit = 0
      for (int count : BOUNDARY_COUNTS) {
        if (count == 1 || count == 5) {
          int validated =
              L062_StockGrantBoundsGuard.validateGrantInTx(conn, CHAR_ID, LIMITED_ITEM, count, 0);
          check(validated == count, "expected allowed count " + count + ", got " + validated);
        } else {
          String expectedFragment =
              count <= 0 ? "Invalid grant stack count" : "Possession limit exceeded";
          expectRejection(
              () ->
                  L062_StockGrantBoundsGuard.validateGrantInTx(
                      conn, CHAR_ID, LIMITED_ITEM, count, 0),
              expectedFragment,
              "owned=0 count=" + count);
        }
      }
      assertSnapshotEqual(before, snapshot(conn, CHAR_ID), "boundary matrix owned=0 conservation");

      // 2. Owned = 3 in inventory -> only 1..2 allowed, >=3 rejected, conservation holds
      insertInventoryRow(conn, CHAR_ID, 0, 10001L, 0L, LIMITED_ITEM, 3);
      InventorySnapshot withThree = snapshot(conn, CHAR_ID);
      check(
          L062_StockGrantBoundsGuard.validateGrantInTx(conn, CHAR_ID, LIMITED_ITEM, 1, 0) == 1,
          "owned=3 grant=1 should pass");
      check(
          L062_StockGrantBoundsGuard.validateGrantInTx(conn, CHAR_ID, LIMITED_ITEM, 2, 0) == 2,
          "owned=3 grant=2 should pass");
      for (int rejected : new int[] {Integer.MIN_VALUE, -1, 0, 3, 5, 6, 20, Integer.MAX_VALUE}) {
        expectRejection(
            () ->
                L062_StockGrantBoundsGuard.validateGrantInTx(
                    conn, CHAR_ID, LIMITED_ITEM, rejected, 0),
            null,
            "owned=3 count=" + rejected);
      }
      assertSnapshotEqual(withThree, snapshot(conn, CHAR_ID), "owned=3 rejection conservation");

      // 3. Explicit callerMaxPossessionLimit > 0 overrides ItemInfo limit
      expectRejection(
          () -> L062_StockGrantBoundsGuard.validateGrantInTx(conn, CHAR_ID, LIMITED_ITEM, 2, 4),
          "Possession limit exceeded",
          "caller limit=4 with owned=3 grant=2");
      check(
          L062_StockGrantBoundsGuard.validateGrantInTx(conn, CHAR_ID, LIMITED_ITEM, 1, 4) == 1,
          "caller limit=4 with owned=3 grant=1 should pass");

      // 4. MaxStackCount=5 < MaxPossessionLimit=10 -> single-slot grant of 6 rejected by MaxStack
      check(
          L062_StockGrantBoundsGuard.validateGrantInTx(conn, CHAR_ID, STACK_ONLY_ITEM, 5, 0) == 5,
          "stack=5 within MaxStackCount=5 and MaxPossession=10 should pass");
      expectRejection(
          () -> L062_StockGrantBoundsGuard.validateGrantInTx(conn, CHAR_ID, STACK_ONLY_ITEM, 6, 0),
          "MaxStackCount",
          "single-slot stack=6 > MaxStackCount=5");
      assertSnapshotEqual(withThree, snapshot(conn, CHAR_ID), "MaxStackCount rejection conservation");

      // 5. Invalid arguments rejected cleanly
      expectRejection(
          () -> L062_StockGrantBoundsGuard.validateGrantInTx(null, CHAR_ID, LIMITED_ITEM, 1, 0),
          "connection",
          "null connection");
      expectRejection(
          () -> L062_StockGrantBoundsGuard.validateGrantInTx(conn, 0, LIMITED_ITEM, 1, 0),
          "character id",
          "characterId=0");
      expectRejection(
          () -> L062_StockGrantBoundsGuard.validateGrantInTx(conn, CHAR_ID, "   ", 1, 0),
          "Item id",
          "blank itemId");
    }
  }

  private static void runBankAndOverflowChecks(Path dbFile) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      resetInventory(conn);
      // Personal bank holds 4 units of LIMITED_ITEM (limit=5) -> grant 1 passes, grant 2 fails
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO p8_bank_item(owner_id, category, item_id, stack_count) VALUES(?, 0, ?, ?)")) {
        ps.setInt(1, CHAR_ID);
        ps.setString(2, LIMITED_ITEM);
        ps.setLong(3, 4L);
        ps.executeUpdate();
      }
      InventorySnapshot before = snapshot(conn, CHAR_ID);
      check(
          L062_StockGrantBoundsGuard.validateGrantInTx(conn, CHAR_ID, LIMITED_ITEM, 1, 0) == 1,
          "bank=4 grant=1 should pass");
      expectRejection(
          () -> L062_StockGrantBoundsGuard.validateGrantInTx(conn, CHAR_ID, LIMITED_ITEM, 2, 0),
          "Possession limit exceeded",
          "bank=4 grant=2 exceeds limit=5");
      assertSnapshotEqual(before, snapshot(conn, CHAR_ID), "bank rejection conservation");

      // Long.MAX_VALUE overflow test via Math.addExact
      resetInventory(conn);
      insertInventoryRow(conn, CHAR_ID, 0, 20001L, 0L, UNLIMITED_ITEM, Long.MAX_VALUE - 2L);
      InventorySnapshot overflowSnap = snapshot(conn, CHAR_ID);
      expectRejection(
          () ->
              L062_StockGrantBoundsGuard.validateGrantInTx(
                  conn, CHAR_ID, UNLIMITED_ITEM, 5, Integer.MAX_VALUE),
          "overflow",
          "Long.MAX_VALUE - 2 + 5 arithmetic overflow");
      assertSnapshotEqual(overflowSnap, snapshot(conn, CHAR_ID), "overflow rejection conservation");
    }
  }

  private static void runStackSlicingChecks(Path dbFile) throws Exception {
    check(
        Arrays.equals(L062_StockGrantBoundsGuard.planGrantStacks(5, 5), new int[] {5}),
        "planGrantStacks(5, 5) == [5]");
    check(
        Arrays.equals(L062_StockGrantBoundsGuard.planGrantStacks(6, 5), new int[] {5, 1}),
        "planGrantStacks(6, 5) == [5, 1]");
    check(
        Arrays.equals(
            L062_StockGrantBoundsGuard.planGrantStacks(20, 5), new int[] {5, 5, 5, 5}),
        "planGrantStacks(20, 5) == [5, 5, 5, 5]");
    check(
        Arrays.equals(L062_StockGrantBoundsGuard.planGrantStacks(7, 0), new int[] {7}),
        "planGrantStacks(7, 0) == [7]");
    expectRejection(
        () -> L062_StockGrantBoundsGuard.planGrantStacks(0, 5),
        "Invalid grant stack count",
        "planGrantStacks(0, 5)");
    expectRejection(
        () -> L062_StockGrantBoundsGuard.planGrantStacks(-3, 5),
        "Invalid grant stack count",
        "planGrantStacks(-3, 5)");
    expectRejection(
        () -> L062_StockGrantBoundsGuard.planGrantStacks(Integer.MAX_VALUE, 1),
        "slot ceiling",
        "planGrantStacks(MAX_VALUE, 1) OOM ceiling");

    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      resetInventory(conn);
      int[] planned =
          L062_StockGrantBoundsGuard.planValidatedGrantStacksInTx(
              conn, CHAR_ID, STACK_ONLY_ITEM, 7, 0);
      check(
          Arrays.equals(planned, new int[] {5, 2}),
          "planValidatedGrantStacksInTx(7, maxStack=5, maxPoss=10) == [5, 2]");
      expectRejection(
          () ->
              L062_StockGrantBoundsGuard.planValidatedGrantStacksInTx(
                  conn, CHAR_ID, STACK_ONLY_ITEM, 11, 0),
          "Possession limit exceeded",
          "planValidatedGrantStacksInTx(11 > maxPoss=10)");
    }
  }

  private static void runMinimalSchemaCompatibility(Path noItemInfoDb, Path partialItemInfoDb)
      throws Exception {
    // Case A: No ItemInfo table at all (e.g., stripped regression DB)
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + noItemInfoDb)) {
      initInventoryOnlySchema(conn);
      InventorySnapshot before = snapshot(conn, CHAR_ID);
      for (int bad : new int[] {Integer.MIN_VALUE, -1, 0}) {
        expectRejection(
            () -> L062_StockGrantBoundsGuard.validateGrantInTx(conn, CHAR_ID, LIMITED_ITEM, bad, 0),
            "Invalid grant stack count",
            "no-ItemInfo bad count=" + bad);
      }
      check(
          L062_StockGrantBoundsGuard.validateGrantInTx(conn, CHAR_ID, LIMITED_ITEM, 20, 0) == 20,
          "no-ItemInfo positive count with callerLimit=0 should pass without SQL error");
      expectRejection(
          () -> L062_StockGrantBoundsGuard.validateGrantInTx(conn, CHAR_ID, LIMITED_ITEM, 20, 10),
          "Possession limit exceeded",
          "no-ItemInfo explicit callerLimit=10 still enforced");
      assertSnapshotEqual(before, snapshot(conn, CHAR_ID), "no-ItemInfo conservation");
    }

    // Case B: ItemInfo exists but lacks MaxPossessionLimit, MaxStackCount, and row_id columns
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + partialItemInfoDb)) {
      initInventoryOnlySchema(conn);
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE ItemInfo(Id TEXT, Grade TEXT)");
        st.execute("INSERT INTO ItemInfo(Id, Grade) VALUES('" + LIMITED_ITEM + "', 'RARE')");
      }
      InventorySnapshot before = snapshot(conn, CHAR_ID);
      for (int bad : new int[] {Integer.MIN_VALUE, -1, 0}) {
        expectRejection(
            () -> L062_StockGrantBoundsGuard.validateGrantInTx(conn, CHAR_ID, LIMITED_ITEM, bad, 0),
            "Invalid grant stack count",
            "partial-ItemInfo bad count=" + bad);
      }
      check(
          L062_StockGrantBoundsGuard.validateGrantInTx(conn, CHAR_ID, LIMITED_ITEM, 15, 0) == 15,
          "partial-ItemInfo missing limit columns should not throw SQLException");
      expectRejection(
          () -> L062_StockGrantBoundsGuard.validateGrantInTx(conn, CHAR_ID, LIMITED_ITEM, 15, 5),
          "Possession limit exceeded",
          "partial-ItemInfo explicit callerLimit=5 enforced");
      assertSnapshotEqual(before, snapshot(conn, CHAR_ID), "partial-ItemInfo conservation");
    }
  }

  private static void runRandomizedFuzzOracle(Path dbFile) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      Random rng = new Random(0x062CAFEBABEL);
      for (int i = 0; i < 400; i++) {
        resetInventory(conn);
        int itemLimit = rng.nextInt(4) == 0 ? 0 : rng.nextInt(25);
        int maxStack = rng.nextInt(4) == 0 ? 0 : (1 + rng.nextInt(15));
        int callerLimit = rng.nextInt(3) == 0 ? 0 : rng.nextInt(25);
        int owned = rng.nextInt(12);
        int stackCount = pickFuzzCount(rng);

        upsertItemInfo(conn, "FUZZ_ITEM", itemLimit, maxStack);
        if (owned > 0) {
          insertInventoryRow(conn, CHAR_ID, 0, 50000L + i, 0L, "FUZZ_ITEM", owned);
        }
        InventorySnapshot before = snapshot(conn, CHAR_ID);

        int effectiveLimit = callerLimit > 0 ? callerLimit : itemLimit;
        boolean shouldPass =
            stackCount > 0
                && (effectiveLimit <= 0 || ((long) owned + (long) stackCount) <= effectiveLimit)
                && (maxStack <= 0 || stackCount <= maxStack);

        if (shouldPass) {
          int result =
              L062_StockGrantBoundsGuard.validateGrantInTx(
                  conn, CHAR_ID, "FUZZ_ITEM", stackCount, callerLimit);
          check(result == stackCount, "fuzz#" + i + " expected pass=" + stackCount);
        } else {
          expectRejection(
              () ->
                  L062_StockGrantBoundsGuard.validateGrantInTx(
                      conn, CHAR_ID, "FUZZ_ITEM", stackCount, callerLimit),
              null,
              "fuzz#" + i + " count=" + stackCount + " owned=" + owned + " lim=" + effectiveLimit
                  + " maxStack=" + maxStack);
        }
        assertSnapshotEqual(before, snapshot(conn, CHAR_ID), "fuzz#" + i + " conservation");
      }
    }
  }

  private static int pickFuzzCount(Random rng) {
    int mode = rng.nextInt(5);
    if (mode == 0) {
      return BOUNDARY_COUNTS[rng.nextInt(BOUNDARY_COUNTS.length)];
    }
    if (mode == 1) {
      return -rng.nextInt(100);
    }
    return 1 + rng.nextInt(30);
  }

  private static Method resolveGrantMethod() throws Exception {
    Class<?> clazz = Class.forName("org.jfzr.feature.StockInventoryTransactions");
    Method method =
        clazz.getDeclaredMethod(
            "grantInventoryItemWithSlotInTx",
            Connection.class,
            int.class,
            String.class,
            long.class,
            String.class,
            int.class,
            int.class,
            int.class);
    method.setAccessible(true);
    return method;
  }

  private static void initFullSchema(Connection conn) throws Exception {
    initInventoryOnlySchema(conn);
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, MaxPossessionLimit INTEGER, MaxStackCount INTEGER)");
      st.execute(
          "CREATE TABLE p8_bank_item("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner_id INTEGER, category INTEGER,"
              + " item_id TEXT, stack_count INTEGER)");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, MaxPossessionLimit, MaxStackCount) VALUES"
              + "(101, '" + LIMITED_ITEM + "', 5, 5),"
              + "(102, '" + STACK_ONLY_ITEM + "', 10, 5),"
              + "(103, '" + UNLIMITED_ITEM + "', 0, 0)");
    }
  }

  private static void initInventoryOnlySchema(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " character_id INTEGER NOT NULL,"
              + " slot_key INTEGER NOT NULL,"
              + " slot_index INTEGER NOT NULL,"
              + " item_serial INTEGER NOT NULL,"
              + " item_serial_hi INTEGER NOT NULL,"
              + " item_id TEXT NOT NULL,"
              + " item_row_id INTEGER NOT NULL,"
              + " grade TEXT NOT NULL,"
              + " durability REAL NOT NULL,"
              + " stack_count INTEGER NOT NULL,"
              + " equipped INTEGER NOT NULL,"
              + " tab INTEGER NOT NULL DEFAULT 0)");
    }
  }

  private static void resetInventory(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("DELETE FROM character_inventory");
      st.execute("DELETE FROM p8_bank_item");
    }
  }

  private static void upsertItemInfo(
      Connection conn, String itemId, int maxPossessionLimit, int maxStackCount) throws Exception {
    try (PreparedStatement del = conn.prepareStatement("DELETE FROM ItemInfo WHERE Id = ?")) {
      del.setString(1, itemId);
      del.executeUpdate();
    }
    try (PreparedStatement ins =
        conn.prepareStatement(
            "INSERT INTO ItemInfo(row_id, Id, MaxPossessionLimit, MaxStackCount) VALUES(999, ?, ?, ?)")) {
      ins.setString(1, itemId);
      ins.setInt(2, maxPossessionLimit);
      ins.setInt(3, maxStackCount);
      ins.executeUpdate();
    }
  }

  private static void insertInventoryRow(
      Connection conn,
      int characterId,
      int slotIndex,
      long serialLo,
      long serialHi,
      String itemId,
      long stackCount)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory("
            + "character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id,"
            + " item_row_id, grade, durability, stack_count, equipped, tab)"
            + " VALUES(?, ?, ?, ?, ?, ?, 101, 'RARE', 100.0, ?, 0, 1)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, 100 + slotIndex);
      ps.setInt(3, slotIndex);
      ps.setLong(4, serialLo);
      ps.setLong(5, serialHi);
      ps.setString(6, itemId);
      ps.setLong(7, stackCount);
      ps.executeUpdate();
    }
  }

  private record InventorySnapshot(int rowCount, long totalStack, Set<String> serials) {}

  private static InventorySnapshot snapshot(Connection conn, int characterId) throws Exception {
    int rows = 0;
    long total = 0L;
    Set<String> serials = new HashSet<>();
    String sql =
        "SELECT item_serial, item_serial_hi, stack_count FROM character_inventory WHERE character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows++;
          total += rs.getLong(3);
          serials.add(rs.getLong(1) + ":" + rs.getLong(2));
        }
      }
    }
    return new InventorySnapshot(rows, total, serials);
  }

  private static void assertSnapshotEqual(
      InventorySnapshot expected, InventorySnapshot actual, String label) {
    check(
        expected.rowCount() == actual.rowCount()
            && expected.totalStack() == actual.totalStack()
            && expected.serials().equals(actual.serials()),
        label + " mismatch: before=" + expected + " after=" + actual);
  }

  private static int countRows(Connection conn, int characterId, String itemId) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT COUNT(*) FROM character_inventory WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long sumStack(Connection conn, int characterId, String itemId) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int queryMaxSingleStack(Connection conn, int characterId, String itemId)
      throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT COALESCE(MAX(stack_count), 0) FROM character_inventory WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static Set<String> loadSerialSet(Connection conn, int characterId) throws Exception {
    return snapshot(conn, characterId).serials();
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L062_StockGrantBoundsFuzzTest FAIL: " + message);
    }
    passed++;
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectRejection(
      ThrowingAction action, String expectedMessageSubstring, String label) throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      if (expectedMessageSubstring != null
          && (expected.getMessage() == null
              || !expected.getMessage().contains(expectedMessageSubstring))) {
        throw new AssertionError(
            "Unexpected rejection message for "
                + label
                + ": expected substring '"
                + expectedMessageSubstring
                + "', got '"
                + expected.getMessage()
                + "'");
      }
      passed++;
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException for: " + label);
  }
}
