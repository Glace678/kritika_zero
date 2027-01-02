/* 【职责】验证 RewardInventory 堆叠筛选对 character_inventory.is_bound 绑定状态的隔离与旧库缺列兼容。
 * 【上下游】调用 RewardInventory.give 与 L068_AuctionWireAuditAndBindGuard.assertMaterialUnbound；读写隔离临时 SQLite 库。
 * 【不变量】非绑定发奖绝不并入 is_bound!=0 残堆，满包仅剩绑定残堆时抛 RewardInventory.Full，旧库缺列安全回退为非绑定。
 * 【修改指南】每项用例使用独立临时目录并自动清理；修改 RewardInventory 堆叠逻辑后运行本回归测试。
 */

package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.redteam.guards.L068_AuctionWireAuditAndBindGuard;
import org.jfzr.util.SlotKey;

public final class RewardInventoryBoundStackRegression {
  private static final long OWNER_ID = 101L;
  private static final String MATERIAL_ITEM = "Item_BoundStack_Mat";
  private static final long MATERIAL_ROW_ID = 7101L;
  private static final int MATERIAL_TAB = 3;

  private RewardInventoryBoundStackRegression() {}

  public static void main(String[] args) throws Exception {
    verifyBoundStackIsolatedAndUnboundRowPassesAuctionGuard();
    verifyUnboundPartialStackMergesNormally();
    verifyFullBagWithOnlyBoundPartialStackThrowsFull();
    verifyLegacySchemaWithoutIsBoundColumnRemainsCompatible();
    System.out.println("PASS RewardInventoryBoundStackRegression: all 4 cases passed");
  }

  private static void verifyBoundStackIsolatedAndUnboundRowPassesAuctionGuard() throws Exception {
    Path tmpDir = Files.createTempDirectory("ri-bound-isolated-");
    try (Database db = openDb(tmpDir); Connection conn = db.open()) {
      seedSchema(conn, 16, true);
      long boundRowId = insertRow(conn, 0, 5, 1);

      var changes = RewardInventory.give(conn, OWNER_ID, MATERIAL_ITEM, 10);
      check(changes.size() == 1, "expected 1 newly allocated stack change");
      var grantedRow = changes.get(0).item();
      check(grantedRow.id() != boundRowId, "new reward must not reuse bound row id");
      check(grantedRow.slot() == 1, "new reward must allocate independent slot 1");
      check(grantedRow.count() == 10, "new reward stack_count must equal 10");

      check(stackCountById(conn, boundRowId) == 5, "bound row stack_count must remain 5");
      check(isBoundById(conn, boundRowId) == 1, "bound row is_bound must remain 1");
      check(stackCountById(conn, grantedRow.id()) == 10, "new row stack_count must equal 10");
      check(isBoundById(conn, grantedRow.id()) == 0, "new row is_bound must equal 0");

      L068_AuctionWireAuditAndBindGuard.assertMaterialUnbound(conn, OWNER_ID, grantedRow.id());
      assertRejectedByAuctionGuard(conn, boundRowId);
      System.out.println("Case 1 (bound stack isolated & new unbound passes L068 guard): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyUnboundPartialStackMergesNormally() throws Exception {
    Path tmpDir = Files.createTempDirectory("ri-unbound-merge-");
    try (Database db = openDb(tmpDir); Connection conn = db.open()) {
      seedSchema(conn, 16, true);
      long boundRowId = insertRow(conn, 0, 5, 1);
      long unboundRowId = insertRow(conn, 1, 7, 0);

      var changes = RewardInventory.give(conn, OWNER_ID, MATERIAL_ITEM, 10);
      check(changes.size() == 1, "expected single merge change into existing unbound stack");
      check(changes.get(0).item().id() == unboundRowId, "reward must merge into unbound row");
      check(stackCountById(conn, boundRowId) == 5, "bound row must remain untouched at 5");
      check(stackCountById(conn, unboundRowId) == 17, "unbound row must merge to 17");
      check(rowCount(conn) == 2, "must not allocate extra slot when unbound stack has room");

      L068_AuctionWireAuditAndBindGuard.assertMaterialUnbound(conn, OWNER_ID, unboundRowId);
      System.out.println("Case 2 (skips bound stack & merges into unbound stack): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyFullBagWithOnlyBoundPartialStackThrowsFull() throws Exception {
    Path tmpDir = Files.createTempDirectory("ri-bound-full-");
    try (Database db = openDb(tmpDir); Connection conn = db.open()) {
      seedSchema(conn, 1, true);
      long boundRowId = insertRow(conn, 0, 5, 1);

      boolean threwFull = false;
      try {
        RewardInventory.give(conn, OWNER_ID, MATERIAL_ITEM, 10);
      } catch (RewardInventory.Full expected) {
        threwFull = true;
      }
      check(threwFull, "full bag with only bound partial stack must throw RewardInventory.Full");
      check(stackCountById(conn, boundRowId) == 5, "bound row must remain 5 after Full exception");
      check(isBoundById(conn, boundRowId) == 1, "bound row is_bound must remain 1");
      check(rowCount(conn) == 1, "no extra inventory row may be created when full");
      System.out.println("Case 3 (full bag with only bound stack throws Full): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyLegacySchemaWithoutIsBoundColumnRemainsCompatible() throws Exception {
    Path tmpDir = Files.createTempDirectory("ri-legacy-no-isbound-");
    try (Database db = openDb(tmpDir); Connection conn = db.open()) {
      seedSchema(conn, 16, false);
      long legacyRowId = insertLegacyRow(conn, 0, 5);

      var changes = RewardInventory.give(conn, OWNER_ID, MATERIAL_ITEM, 10);
      check(changes.size() == 1, "legacy merge must succeed with 1 change");
      check(changes.get(0).item().id() == legacyRowId, "legacy schema must merge into existing stack");
      check(stackCountById(conn, legacyRowId) == 15, "legacy stack_count must be topped up to 15");
      check(rowCount(conn) == 1, "legacy schema must not allocate duplicate slot");
      System.out.println("Case 4 (legacy schema without is_bound column compatible): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void assertRejectedByAuctionGuard(Connection conn, long rowId) throws SQLException {
    boolean rejected = false;
    try {
      L068_AuctionWireAuditAndBindGuard.assertMaterialUnbound(conn, OWNER_ID, rowId);
    } catch (IllegalArgumentException expected) {
      rejected = true;
    }
    check(rejected, "bound row must still be rejected by L068_AuctionWireAuditAndBindGuard");
  }

  private static void seedSchema(Connection conn, int slotSize, boolean withIsBound)
      throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60)");
      st.execute("INSERT INTO game_character VALUES(" + OWNER_ID + ", 1, 'Hero', 60)");
      st.execute("CREATE TABLE character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, " + slotSize
          + ", 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('MATERIAL_TAB', " + MATERIAL_TAB + ", 'ROLE')");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT,"
          + " EquipInfo_MaxDurability REAL)");
      st.execute("INSERT INTO ItemInfo VALUES(" + MATERIAL_ROW_ID + ", '" + MATERIAL_ITEM
          + "', 'MATERIAL_TAB', 99, 0, 'RARE', 0)");
      String boundCol = withIsBound ? ", is_bound INTEGER NOT NULL DEFAULT 0" : "";
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
          + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
          + " option_choice TEXT" + boundCol + ")");
    }
  }

  private static long insertRow(Connection conn, int slot, int count, int isBound)
      throws SQLException {
    String sql = "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,is_bound)"
        + " VALUES(?,?,?,?,0,?,?,?,0,?,0,?,?)";
    try (var ps = conn.prepareStatement(sql); var st = conn.createStatement()) {
      ps.setLong(1, OWNER_ID);
      ps.setInt(2, SlotKey.of(slot));
      ps.setInt(3, slot);
      ps.setLong(4, 100L + slot);
      ps.setString(5, MATERIAL_ITEM);
      ps.setLong(6, MATERIAL_ROW_ID);
      ps.setString(7, "RARE");
      ps.setInt(8, count);
      ps.setInt(9, MATERIAL_TAB);
      ps.setInt(10, isBound);
      ps.executeUpdate();
      try (var rs = st.executeQuery("SELECT last_insert_rowid()")) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static long insertLegacyRow(Connection conn, int slot, int count) throws SQLException {
    String sql = "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab)"
        + " VALUES(?,?,?,?,0,?,?,?,0,?,0,?)";
    try (var ps = conn.prepareStatement(sql); var st = conn.createStatement()) {
      ps.setLong(1, OWNER_ID);
      ps.setInt(2, SlotKey.of(slot));
      ps.setInt(3, slot);
      ps.setLong(4, 200L + slot);
      ps.setString(5, MATERIAL_ITEM);
      ps.setLong(6, MATERIAL_ROW_ID);
      ps.setString(7, "RARE");
      ps.setInt(8, count);
      ps.setInt(9, MATERIAL_TAB);
      ps.executeUpdate();
      try (var rs = st.executeQuery("SELECT last_insert_rowid()")) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static int stackCountById(Connection conn, long rowId) throws SQLException {
    try (var ps = conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id=?")) {
      ps.setLong(1, rowId);
      try (var rs = ps.executeQuery()) {
        check(rs.next(), "missing inventory row id=" + rowId);
        return rs.getInt(1);
      }
    }
  }

  private static int isBoundById(Connection conn, long rowId) throws SQLException {
    try (var ps = conn.prepareStatement("SELECT is_bound FROM character_inventory WHERE id=?")) {
      ps.setLong(1, rowId);
      try (var rs = ps.executeQuery()) {
        check(rs.next(), "missing inventory row id=" + rowId);
        return rs.getInt(1);
      }
    }
  }

  private static int rowCount(Connection conn) throws SQLException {
    try (var ps = conn.prepareStatement(
        "SELECT count(*) FROM character_inventory WHERE character_id=? AND item_id=?")) {
      ps.setLong(1, OWNER_ID);
      ps.setString(2, MATERIAL_ITEM);
      try (var rs = ps.executeQuery()) {
        rs.next();
        return rs.getInt(1);
      }
    }
  }

  private static Database openDb(Path tmpDir) {
    return new Database(tmpDir.resolve("ri.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0));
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
