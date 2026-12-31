/* 【模块职责】回归验证 RewardInventory 写入前总可用容量预校验，确保满包溢出对背包与序列号零副作用。
 * 【上游入口与下游输出】直接调用 RewardInventory.give 与 InventorySerialAllocator；读写隔离临时 SQLite 库。
 * 【线程模型与不变量】裸接 RewardInventory.Full 且不回滚事务时，character_inventory 与 item_serial_seq 严格不变。
 * 【安全修改指南（供人类与轻量 AI 阅读）】每项用例使用独立临时目录并自动清理；调整 RewardInventory 预检逻辑后须全量重跑。
 */

package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.util.SlotKey;

public final class RewardInventoryAtomicityRegression {
  private static final long OWNER = 101L;

  private RewardInventoryAtomicityRegression() {}

  public static void main(String[] args) throws Exception {
    verifyMixedTopUpAndNewSlotOverflowHasZeroSideEffects();
    verifyAllowMergeFalseOverflowHasZeroSideEffects();
    verifyMaxStackOneOverflowHasZeroSideEffects();
    verifyOutOfRangeOccupiedSlotsAndZeroCapacity();
    verifyLargeCapacityLongMultiplicationNoOverflow();
    System.out.println("PASS RewardInventoryAtomicityRegression: all 5 cases passed");
  }

  private static void verifyMixedTopUpAndNewSlotOverflowHasZeroSideEffects() throws Exception {
    Path tmpDir = Files.createTempDirectory("ri-atomicity-mixed-");
    try (Database db = openDb(tmpDir)) {
      seedSchema(db, 2);
      seedItem(db, 5001L, "Item_Potion", "CONSUME_TAB", 5, 0, "HIGH");
      try (Connection conn = db.open()) {
        insertRow(conn, 0, 10L, "Item_Potion", 5001L, "HIGH", 3, 1);
        InventorySerialAllocator.ensureSchema(conn);
        long serialBefore = readNextSerial(conn);

        boolean fullThrown = false;
        try {
          RewardInventory.give(conn, OWNER, "Item_Potion", 10);
        } catch (RewardInventory.Full expected) {
          fullThrown = true;
        }
        check(fullThrown, "capacity 2 * maxStack 5 with 3 existing (free 7) must reject 10");
        check(rowCount(conn, "Item_Potion") == 1, "row count must remain 1 without rollback");
        check(totalStack(conn, "Item_Potion") == 3L, "SUM(stack_count) must remain 3 without rollback");
        check(readNextSerial(conn) == serialBefore, "item_serial_seq.next_serial must not advance");

        var granted = RewardInventory.give(conn, OWNER, "Item_Potion", 7);
        check(granted.size() == 2, "exact remaining capacity 7 must top up slot 0 and allocate slot 1");
        check(rowCount(conn, "Item_Potion") == 2, "row count must become 2 after exact grant");
        check(totalStack(conn, "Item_Potion") == 10L, "SUM(stack_count) must become 10 after exact grant");
        check(readNextSerial(conn) == serialBefore + 1L, "next_serial must advance by 1 for 1 new slot");
      }
      System.out.println("Case 1 (mixed top-up + new slot overflow zero side effects): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyAllowMergeFalseOverflowHasZeroSideEffects() throws Exception {
    Path tmpDir = Files.createTempDirectory("ri-atomicity-nomerge-");
    try (Database db = openDb(tmpDir)) {
      seedSchema(db, 2);
      seedItem(db, 5002L, "Item_Potion", "CONSUME_TAB", 5, 0, "HIGH");
      try (Connection conn = db.open()) {
        insertRow(conn, 0, 20L, "Item_Potion", 5002L, "HIGH", 3, 1);
        InventorySerialAllocator.ensureSchema(conn);
        long serialBefore = readNextSerial(conn);

        boolean fullThrown = false;
        try {
          RewardInventory.give(conn, OWNER, "Item_Potion", 6, false);
        } catch (RewardInventory.Full expected) {
          fullThrown = true;
        }
        check(fullThrown, "allowMerge=false with 1 free slot (cap 5) must reject 6");
        check(rowCount(conn, "Item_Potion") == 1, "row count must remain 1 when allowMerge=false fails");
        check(totalStack(conn, "Item_Potion") == 3L, "stack sum must remain 3 when allowMerge=false fails");
        check(readNextSerial(conn) == serialBefore, "next_serial must not advance when allowMerge=false fails");

        var granted = RewardInventory.give(conn, OWNER, "Item_Potion", 5, false);
        check(granted.size() == 1, "allowMerge=false with qty 5 must allocate 1 new slot");
        check(rowCount(conn, "Item_Potion") == 2, "row count must become 2");
        check(totalStack(conn, "Item_Potion") == 8L, "stack sum must become 8");
        check(readNextSerial(conn) == serialBefore + 1L, "next_serial must advance by 1");
      }
      System.out.println("Case 2 (allowMerge=false overflow zero side effects): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyMaxStackOneOverflowHasZeroSideEffects() throws Exception {
    Path tmpDir = Files.createTempDirectory("ri-atomicity-stack1-");
    try (Database db = openDb(tmpDir)) {
      seedSchema(db, 2);
      seedItem(db, 5003L, "Item_Equip", "CONSUME_TAB", 1, 0, "RARE");
      try (Connection conn = db.open()) {
        insertRow(conn, 0, 30L, "Item_Equip", 5003L, "RARE", 1, 1);
        InventorySerialAllocator.ensureSchema(conn);
        long serialBefore = readNextSerial(conn);

        boolean fullThrown = false;
        try {
          RewardInventory.give(conn, OWNER, "Item_Equip", 2);
        } catch (RewardInventory.Full expected) {
          fullThrown = true;
        }
        check(fullThrown, "maxStack=1 with 1 free slot must reject qty 2");
        check(rowCount(conn, "Item_Equip") == 1, "row count must remain 1 for maxStack=1 overflow");
        check(totalStack(conn, "Item_Equip") == 1L, "stack sum must remain 1 for maxStack=1 overflow");
        check(readNextSerial(conn) == serialBefore, "next_serial must not advance for maxStack=1 overflow");

        var granted = RewardInventory.give(conn, OWNER, "Item_Equip", 1);
        check(granted.size() == 1, "maxStack=1 with qty 1 must succeed");
        check(rowCount(conn, "Item_Equip") == 2, "row count must become 2");
        check(totalStack(conn, "Item_Equip") == 2L, "stack sum must become 2");
      }
      System.out.println("Case 3 (maxStack=1 overflow zero side effects): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyOutOfRangeOccupiedSlotsAndZeroCapacity() throws Exception {
    Path tmpDir = Files.createTempDirectory("ri-atomicity-range-");
    try (Database db = openDb(tmpDir)) {
      seedSchema(db, 2);
      seedItem(db, 5004L, "Item_Potion", "CONSUME_TAB", 5, 0, "HIGH");
      try (Connection conn = db.open()) {
        insertRow(conn, -1, 40L, "Legacy_Neg", 9001L, "LOW", 1, 1);
        insertRow(conn, 99, 41L, "Legacy_High", 9002L, "LOW", 1, 1);
        insertRow(conn, 0, 42L, "Item_Potion", 5004L, "HIGH", 2, 1);
        InventorySerialAllocator.ensureSchema(conn);
        long serialBefore = readNextSerial(conn);

        boolean fullThrown = false;
        try {
          RewardInventory.give(conn, OWNER, "Item_Potion", 9);
        } catch (RewardInventory.Full expected) {
          fullThrown = true;
        }
        check(fullThrown, "in-range capacity is 3 top-up + 5 free = 8, so qty 9 must fail");
        check(totalStack(conn, "Item_Potion") == 2L, "stack sum must stay 2 on overflow");
        check(readNextSerial(conn) == serialBefore, "next_serial must stay unchanged");

        var granted = RewardInventory.give(conn, OWNER, "Item_Potion", 8);
        check(granted.size() == 2, "out-of-range occupied rows must not reduce in-range free slots");
        check(totalStack(conn, "Item_Potion") == 10L, "stack sum must become 10");

        var occupied = new java.util.HashSet<Integer>();
        occupied.add(-1);
        occupied.add(0);
        occupied.add(99);
        check(RewardInventory.countFreeSlots(0, occupied) == 0L,
            "capacity=0 must report 0 free slots");
        check(RewardInventory.countFreeSlots(-5, occupied) == 0L,
            "negative capacity must report 0 free slots");
        check(RewardInventory.countFreeSlots(2, occupied) == 1L,
            "only in-range [0,2) occupied slots must be subtracted");
      }
      System.out.println("Case 4 (out-of-range occupied slots & capacity<=0): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyLargeCapacityLongMultiplicationNoOverflow() throws Exception {
    Path tmpDir = Files.createTempDirectory("ri-atomicity-longmul-");
    try (Database db = openDb(tmpDir)) {
      seedSchema(db, 60_000);
      seedItem(db, 5005L, "Item_BigStack", "CONSUME_TAB", 60_000, 0, "HIGH");
      try (Connection conn = db.open()) {
        var granted = RewardInventory.give(conn, OWNER, "Item_BigStack", 10);
        check(granted.size() == 1, "60000 * 60000 must use long arithmetic and not overflow int");
        check(totalStack(conn, "Item_BigStack") == 10L, "stack sum must be 10");
      }
      System.out.println("Case 5 (large capacity * maxStack long multiplication): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static Database openDb(Path tmpDir) {
    return new Database(tmpDir.resolve("ri.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static void seedSchema(Database db, int slotSize) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60)");
      st.execute("INSERT INTO game_character VALUES(" + OWNER + ", 1, 'Hero', 60)");
      st.execute("CREATE TABLE character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, " + slotSize
          + ", 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES"
          + "('CONSUME_TAB', 1, 'ROLE'), ('JEWEL_TAB', 2, 'ROLE'), ('MATERIAL_TAB', 3, 'ROLE')");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT,"
          + " EquipInfo_MaxDurability REAL)");
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
          + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
          + " option_choice TEXT)");
    }
  }

  private static void seedItem(Database db, long rowId, String id, String tabCode,
      int maxStack, int maxPossession, String grade) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("INSERT INTO ItemInfo VALUES(?,?,?,?,?,?,0)")) {
      ps.setLong(1, rowId);
      ps.setString(2, id);
      ps.setString(3, tabCode);
      ps.setInt(4, maxStack);
      ps.setInt(5, maxPossession);
      ps.setString(6, grade);
      ps.executeUpdate();
    }
  }

  private static void insertRow(Connection conn, int slotIndex, long serial, String itemId,
      long itemRowId, String grade, int stackCount, int tab) throws SQLException {
    try (var ps = conn.prepareStatement(
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab)"
            + " VALUES(?,?,?,?,0,?,?,?,0,?,0,?)")) {
      ps.setLong(1, OWNER);
      ps.setInt(2, SlotKey.of(Math.max(0, slotIndex)));
      ps.setInt(3, slotIndex);
      ps.setLong(4, serial);
      ps.setString(5, itemId);
      ps.setLong(6, itemRowId);
      ps.setString(7, grade);
      ps.setInt(8, stackCount);
      ps.setInt(9, tab);
      ps.executeUpdate();
    }
  }

  private static int rowCount(Connection conn, String itemId) throws SQLException {
    try (var ps = conn.prepareStatement(
        "SELECT count(*) FROM character_inventory WHERE character_id=? AND item_id=?")) {
      ps.setLong(1, OWNER);
      ps.setString(2, itemId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long totalStack(Connection conn, String itemId) throws SQLException {
    try (var ps = conn.prepareStatement(
        "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=?")) {
      ps.setLong(1, OWNER);
      ps.setString(2, itemId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long readNextSerial(Connection conn) throws SQLException {
    try (var st = conn.createStatement();
        var rs = st.executeQuery("SELECT next_serial FROM item_serial_seq WHERE id=1")) {
      check(rs.next(), "item_serial_seq row must exist");
      return rs.getLong(1);
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
