/* 【模块职责】验证 L062_SafeInventoryPutGuard 的跨页签防误删、已穿戴装备保护、边界拒绝与事务原子回滚。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中执行确定性回归与模糊用例，不触碰真实存档。
 * 【线程模型与不变量】单线程串行执行；任何非法写入必须零改库，合法写入保持跨页签与已穿戴隔离且使用 SlotKey.of。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类 main 方法，确认输出 PASS InventorySlotOverflowFuzzTest。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.redteam.guards.L062_SafeInventoryPutGuard;
import org.jfzr.util.SlotKey;

public final class InventorySlotOverflowFuzzTest_PR1195 {
  private static final long CHAR_ID = 1001L;
  private static final int ROLE_CAPACITY = 24;

  private InventorySlotOverflowFuzzTest_PR1195() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l062-inventory-guard-");
    Path dbFile = dir.resolve("fixture.db");
    try (Database db = new Database(dbFile.toString())) {
      seedFixture(db);
      verifyCrossTabAndEquippedPreserved(db);
      verifyInvalidStacksRejectedAtomically(db);
      verifyOutOfBoundsSlotsRejectedAtomically(db);
      verifyInvalidTabsRejectedAtomically(db);
      verifyItemInfoMaxStackOverload(db);
      verifyRollbackOnInsertFailure(db);
      verifyDeterministicBoundaryFuzz(db);
      System.out.println("PASS InventorySlotOverflowFuzzTest");
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(dir.resolve("fixture.db-wal"));
      Files.deleteIfExists(dir.resolve("fixture.db-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void seedFixture(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute(
          "CREATE TABLE inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL, "
              + "name_cn TEXT NOT NULL, evidence TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, MaxStackCount INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
              + "grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, "
              + "stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, "
              + "tab INTEGER NOT NULL DEFAULT 0)");

      st.execute("INSERT INTO game_character VALUES(1001, 10)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 24, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT INTO inventory_tab_map VALUES(0, 'ROLE', 'EQUIPMENT_TAB', '装备', 'test')");
      st.execute("INSERT INTO inventory_tab_map VALUES(1, 'ROLE', 'CONSUME_TAB', '消耗', 'test')");
      st.execute("INSERT INTO inventory_tab_map VALUES(12, 'ROLE', 'PENDING', '待定', 'test')");
      st.execute("INSERT INTO ItemInfo VALUES(501, 'POTION_HP', 99)");
      st.execute("INSERT INTO ItemInfo VALUES(502, 'SWORD_EPIC', 1)");
      st.execute("INSERT INTO ItemInfo VALUES(503, 'BROKEN_ZERO_CAP', 0)");
    }
  }

  private static void verifyCrossTabAndEquippedPreserved(Database db) throws Exception {
    resetInventory(db);
    try (Connection conn = db.open()) {
      insertRawRow(conn, CHAR_ID, 0, 0, 101L, "TAB0_WEAPON", 1, 0);
      insertRawRow(conn, CHAR_ID, 1, 0, 102L, "TAB1_OLD_POTION", 5, 0);
      insertRawRow(conn, CHAR_ID, 0, -1, 103L, "EQUIPPED_ARMOR", 1, 1);
      insertRawRow(conn, CHAR_ID, 1, 0, 104L, "EQUIPPED_SLOT0_EDGE", 1, 1);

      L062_SafeInventoryPutGuard.putCheckedInTx(
          conn, CHAR_ID, 1, 0, 201L, 0L, "TAB1_NEW_POTION", 501L, "RARE", 100.0, 25, 99);

      List<String> rows = snapshot(conn);
      assertEquals(4, rows.size(), "跨页签写入不应误删 tab=0 或已穿戴装备");
      assertContains(rows, "tab=0|slot=0|key=" + SlotKey.of(0) + "|item=TAB0_WEAPON|stack=1|eq=0");
      assertContains(rows, "tab=0|slot=-1|key=0|item=EQUIPPED_ARMOR|stack=1|eq=1");
      assertContains(
          rows, "tab=1|slot=0|key=" + SlotKey.of(0) + "|item=EQUIPPED_SLOT0_EDGE|stack=1|eq=1");
      assertContains(
          rows, "tab=1|slot=0|key=" + SlotKey.of(0) + "|item=TAB1_NEW_POTION|stack=25|eq=0");
    }
  }

  private static void verifyInvalidStacksRejectedAtomically(Database db) throws Exception {
    resetInventory(db);
    try (Connection conn = db.open()) {
      insertRawRow(conn, CHAR_ID, 1, 0, 301L, "KEEP_ME", 10, 0);
      List<String> before = snapshot(conn);
      int[] badStacks = {-999, -1, 0, 100, Integer.MIN_VALUE, Integer.MAX_VALUE};
      for (int badStack : badStacks) {
        expectIllegalArgument(
            () ->
                L062_SafeInventoryPutGuard.putCheckedInTx(
                    conn, CHAR_ID, 1, 0, 302L, 0L, "BAD_STACK", 501L, "LOW", 100.0, badStack, 99),
            "非法堆叠应被拒绝: " + badStack);
      }
      assertEquals(before, snapshot(conn), "非法堆叠被拒绝后数据库快照必须完全不变");
    }
  }

  private static void verifyOutOfBoundsSlotsRejectedAtomically(Database db) throws Exception {
    resetInventory(db);
    try (Connection conn = db.open()) {
      insertRawRow(conn, CHAR_ID, 1, 0, 401L, "KEEP_TAB1", 3, 0);
      List<String> before = snapshot(conn);
      int[] badSlots = {-100, -1, ROLE_CAPACITY, ROLE_CAPACITY + 1, Integer.MAX_VALUE};
      for (int badSlot : badSlots) {
        expectIllegalArgument(
            () ->
                L062_SafeInventoryPutGuard.putCheckedInTx(
                    conn, CHAR_ID, 1, badSlot, 402L, 0L, "BAD_SLOT", 501L, "LOW", 100.0, 1, 99),
            "越界槽位应被拒绝: " + badSlot);
      }
      assertEquals(before, snapshot(conn), "越界槽位被拒绝后数据库快照必须完全不变");
    }
  }

  private static void verifyInvalidTabsRejectedAtomically(Database db) throws Exception {
    resetInventory(db);
    try (Connection conn = db.open()) {
      insertRawRow(conn, CHAR_ID, 0, 0, 501L, "KEEP_TAB0", 1, 0);
      List<String> before = snapshot(conn);
      int[] badTabs = {-1, 12, 99};
      for (int badTab : badTabs) {
        expectIllegalArgument(
            () ->
                L062_SafeInventoryPutGuard.putCheckedInTx(
                    conn, CHAR_ID, badTab, 0, 502L, 0L, "BAD_TAB", 501L, "LOW", 100.0, 1, 99),
            "非法或 PENDING 页签应被拒绝: " + badTab);
      }
      assertEquals(before, snapshot(conn), "非法页签被拒绝后数据库快照必须完全不变");
    }
  }

  private static void verifyItemInfoMaxStackOverload(Database db) throws Exception {
    resetInventory(db);
    try (Connection conn = db.open()) {
      L062_SafeInventoryPutGuard.putCheckedInTx(
          conn, CHAR_ID, 1, 2, 601L, 0L, "POTION_HP", 501L, "COMMON", 100.0, 99);
      List<String> afterValid = snapshot(conn);
      assertContains(
          afterValid, "tab=1|slot=2|key=" + SlotKey.of(2) + "|item=POTION_HP|stack=99|eq=0");

      expectIllegalArgument(
          () ->
              L062_SafeInventoryPutGuard.putCheckedInTx(
                  conn, CHAR_ID, 1, 2, 602L, 0L, "POTION_HP", 501L, "COMMON", 100.0, 100),
          "超过 ItemInfo.MaxStackCount 应被拒绝");
      expectIllegalArgument(
          () ->
              L062_SafeInventoryPutGuard.putCheckedInTx(
                  conn, CHAR_ID, 0, 0, 603L, 0L, "SWORD_EPIC", 502L, "EPIC", 100.0, 2),
          "不可堆叠装备写入 2 个应被拒绝");
      expectIllegalArgument(
          () ->
              L062_SafeInventoryPutGuard.putCheckedInTx(
                  conn, CHAR_ID, 1, 3, 604L, 0L, "BROKEN_ZERO_CAP", 503L, "LOW", 100.0, 1),
          "MaxStackCount<=0 的异常配置应被拒绝");
      assertEquals(afterValid, snapshot(conn), "查表校验拒绝后数据库必须不变");
    }
  }

  private static void verifyRollbackOnInsertFailure(Database db) throws Exception {
    resetInventory(db);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      insertRawRow(conn, CHAR_ID, 1, 0, 701L, "ORIGINAL_ITEM", 7, 0);
      List<String> before = snapshot(conn);
      st.execute(
          "CREATE TRIGGER block_poison_insert BEFORE INSERT ON character_inventory "
              + "WHEN NEW.item_id = 'TRIGGER_FAIL' "
              + "BEGIN SELECT RAISE(ABORT, 'forced insert abort'); END");
      try {
        expectSqlException(
            () ->
                L062_SafeInventoryPutGuard.putCheckedInTx(
                    conn, CHAR_ID, 1, 0, 702L, 0L, "TRIGGER_FAIL", 501L, "LOW", 100.0, 1, 99),
            "触发器中止 INSERT 时应抛出 SQLException");
        assertEquals(before, snapshot(conn), "INSERT 失败时同事务内的 DELETE 必须完整回滚");
      } finally {
        st.execute("DROP TRIGGER IF EXISTS block_poison_insert");
      }
    }
  }

  private static void verifyDeterministicBoundaryFuzz(Database db) throws Exception {
    resetInventory(db);
    try (Connection conn = db.open()) {
      insertRawRow(conn, CHAR_ID, 0, 0, 800L, "ANCHOR_TAB0", 1, 0);
      insertRawRow(conn, CHAR_ID, 0, -1, 801L, "ANCHOR_EQUIPPED", 1, 1);
      runBoundaryFuzzMatrix(conn);
      List<String> finalRows = snapshot(conn);
      assertContains(finalRows, "tab=0|slot=0|key=" + SlotKey.of(0) + "|item=ANCHOR_TAB0|stack=1|eq=0");
      assertContains(finalRows, "tab=0|slot=-1|key=0|item=ANCHOR_EQUIPPED|stack=1|eq=1");
      verifyNoNegativeStacks(conn);
    }
  }

  private static void runBoundaryFuzzMatrix(Connection conn) throws Exception {
    int[] tabs = {-2, 0, 1, 12, 77};
    int[] slots = {-5, 0, 1, ROLE_CAPACITY - 1, ROLE_CAPACITY, 99};
    int[] stacks = {-999, 0, 1, 50, 99, 100};
    long serial = 900L;
    for (int tab : tabs) {
      for (int slot : slots) {
        serial = fuzzStacksForSlot(conn, tab, slot, stacks, serial);
      }
    }
  }

  private static long fuzzStacksForSlot(
      Connection conn, int tab, int slot, int[] stacks, long nextSerial) throws Exception {
    long serial = nextSerial;
    for (int stack : stacks) {
      boolean expectOk = (tab == 0 || tab == 1)
          && slot >= 0 && slot < ROLE_CAPACITY
          && stack >= 1 && stack <= 99;
      if (tab == 0 && slot == 0 && expectOk) {
        continue;
      }
      checkFuzzCase(conn, tab, slot, stack, serial++, expectOk);
    }
    return serial;
  }

  private static void checkFuzzCase(
      Connection conn, int tab, int slot, int stack, long serial, boolean expectOk)
      throws Exception {
    List<String> before = snapshot(conn);
    if (expectOk) {
      L062_SafeInventoryPutGuard.putCheckedInTx(
          conn, CHAR_ID, tab, slot, serial, 0L, "FUZZ_" + serial, 501L, "LOW", 100.0, stack, 99);
      return;
    }
    expectIllegalArgument(
        () ->
            L062_SafeInventoryPutGuard.putCheckedInTx(
                conn, CHAR_ID, tab, slot, serial, 0L, "FUZZ_BAD", 501L, "LOW", 100.0, stack, 99),
        "模糊非法组合必须拒绝: tab=" + tab + ", slot=" + slot + ", stack=" + stack);
    assertEquals(before, snapshot(conn), "模糊非法组合拒绝后快照必须不变");
  }

  private static void verifyNoNegativeStacks(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery("SELECT COUNT(*) FROM character_inventory WHERE stack_count <= 0")) {
      rs.next();
      assertEquals(0, rs.getInt(1), "库中绝不允许出现 stack_count <= 0 的行");
    }
  }

  private static void resetInventory(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM character_inventory");
    }
  }

  private static void insertRawRow(
      Connection conn,
      long charId,
      int tab,
      int slotIndex,
      long serial,
      String itemId,
      int stackCount,
      int equipped)
      throws SQLException {
    int slotKey = slotIndex < 0 ? 0 : SlotKey.of(slotIndex);
    String sql =
        "INSERT INTO character_inventory ("
            + "character_id, slot_key, slot_index, item_serial, item_serial_hi, "
            + "item_id, item_row_id, grade, durability, stack_count, equipped, tab"
            + ") VALUES (?, ?, ?, ?, 0, ?, 501, 'LOW', 100.0, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setInt(2, slotKey);
      ps.setInt(3, slotIndex);
      ps.setLong(4, serial);
      ps.setString(5, itemId);
      ps.setInt(6, stackCount);
      ps.setInt(7, equipped);
      ps.setInt(8, tab);
      ps.executeUpdate();
    }
  }

  private static List<String> snapshot(Connection conn) throws SQLException {
    List<String> rows = new ArrayList<>();
    String sql =
        "SELECT tab, slot_index, slot_key, item_id, stack_count, equipped "
            + "FROM character_inventory ORDER BY tab, slot_index, equipped, id";
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        rows.add(
            "tab=" + rs.getInt(1)
                + "|slot=" + rs.getInt(2)
                + "|key=" + rs.getInt(3)
                + "|item=" + rs.getString(4)
                + "|stack=" + rs.getInt(5)
                + "|eq=" + rs.getInt(6));
      }
    }
    return rows;
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectIllegalArgument(ThrowingAction action, String message)
      throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void expectSqlException(ThrowingAction action, String message)
      throws Exception {
    try {
      action.run();
    } catch (SQLException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(message + " | expected=" + expected + " | actual=" + actual);
    }
  }

  private static void assertContains(List<String> rows, String expected) {
    if (!rows.contains(expected)) {
      throw new AssertionError("未找到预期记录: " + expected + " | actual=" + rows);
    }
  }
}
