// 【职责】实弹验证 L079_CashStorageMergeGuard 的绑定隔离、强化/词条/时效排除、满包回滚与旧版精简 Schema 兼容契约。
// 【上下游】独立临时 SQLite 夹具 -> FeatureDb 基线复现与 L079_CashStorageMergeGuard；不触碰真实存档或网络。
// 【不变量】未绑定保存箱道具绝不可并入 is_bound=1、enhance_level>0、非空 option_choice/expire_time 槽位；无空位时必须拒绝并回滚。
// 【复核】运行 python3 server-source/build.py 后编译并执行本测试。

package org.jfzr.redteam.race;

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
import org.jfzr.feature.FeatureDb;
import org.jfzr.redteam.guards.L079_CashStorageMergeGuard;
import org.jfzr.redteam.guards.L079_CashStorageMergeGuard.PartialStack;
import org.jfzr.util.SlotKey;

public final class L079_CashStorageMergeGuardTest {
  private static final long CHAR_ID = 1001L;
  private static final long ORDER_ID = 9001L;
  private static final long ITEM_ROW_ID = 5001L;
  private static final String ITEM_ID = "MAT_Potion_Red";
  private static final int TAB_MATERIAL = 1;
  private static final int STACK_CAP = 99;

  private record BagSnapshot(int slot, int count, int bound, int enhance) {}

  private L079_CashStorageMergeGuardTest() {}

  public static void main(String[] args) throws Exception {
    verifyBaselineVulnerabilityReproduced();
    verifyScenarioABoundSkippedAndNewUnboundSlotOpened();
    verifyScenarioA2FullBagWithOnlyBoundStackReturnsInventoryFull();
    verifyScenarioBBoundAndUnboundCoexistMergesOnlyUnbound();
    verifyScenarioCEnhancedOptionExpireExcluded();
    verifyScenarioDLegacySchemaWithoutBoundOrEnhanceColumns();
    System.out.println(
        "PASS L079_CashStorageMergeGuardTest (baselineProbe + 4 suites + fullBagRollback verified)");
  }

  /** 基线实弹探针：复现未接线 FeatureDb.claimToInventory(1001, 9001, 1) 将未绑定道具静默并入绑定堆叠。 */
  private static void verifyBaselineVulnerabilityReproduced() throws Exception {
    Path tempDir = Files.createTempDirectory("l079-cash-merge-probe-");
    Path dbPath = tempDir.resolve("probe.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, 4);
      insertInventoryRow(db, 0, 5, 1, 0, "", "", 101L);
      insertCashStorageRow(db, ORDER_ID, 10, "PURCHASE", "STORED");

      FeatureDb featureDb = new FeatureDb(db);
      FeatureDb.ClaimTransfer transfer = featureDb.claimToInventory(CHAR_ID, ORDER_ID, 1);
      assertEquals("OK", transfer.code(), "baseline claimToInventory should return OK");

      List<BagSnapshot> rows = readBagRows(db);
      assertEquals(1, rows.size(), "baseline unwired merge collapses into 1 row");
      assertEquals(0, rows.get(0).slot(), "baseline merged into slot 0");
      assertEquals(15, rows.get(0).count(), "baseline silently merged 5+10=15");
      assertEquals(1, rows.get(0).bound(), "baseline tainted unbound cash item to is_bound=1");
      System.out.println(
          "PASS [Probe]: baseline reproduced CASH_STORAGE_BOUND_MERGE code=OK rows=[slot=0,count=15,is_bound=1]");
    } finally {
      cleanupTempDb(tempDir, dbPath);
    }
  }

  /** 场景 (a)：背包 0 号槽为 is_bound=1 未满堆叠时，防线跳过该槽位并新开 1 号 is_bound=0 槽位。 */
  private static void verifyScenarioABoundSkippedAndNewUnboundSlotOpened() throws Exception {
    Path tempDir = Files.createTempDirectory("l079-cash-merge-a-");
    Path dbPath = tempDir.resolve("scenario_a.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, 4);
      insertInventoryRow(db, 0, 5, 1, 0, "", "", 101L);
      insertCashStorageRow(db, ORDER_ID, 10, "PURCHASE", "STORED");

      try (Connection conn = db.open()) {
        List<PartialStack> safe =
            L079_CashStorageMergeGuard.findSafePartialStacks(
                conn, CHAR_ID, TAB_MATERIAL, ITEM_ROW_ID, ITEM_ID, 4, STACK_CAP);
        assertEquals(0, safe.size(), "scenario (a): bound partial stack must be skipped");
      }

      String code = executeGuardedClaim(db, ORDER_ID, 4, 10);
      assertEquals("OK", code, "scenario (a): guarded claim should open new unbound slot");

      List<BagSnapshot> rows = readBagRows(db);
      assertEquals(2, rows.size(), "scenario (a): must keep bound slot 0 and open unbound slot 1");
      assertEquals(new BagSnapshot(0, 5, 1, 0), rows.get(0), "scenario (a): slot 0 untouched");
      assertEquals(new BagSnapshot(1, 10, 0, 0), rows.get(1), "scenario (a): slot 1 unbound count=10");
      assertEquals("CLAIMED", readStorageStatus(db, ORDER_ID), "scenario (a): storage marked CLAIMED");
      System.out.println(
          "PASS [1/4]: scenario (a) bound slot skipped, new unbound slot 1 opened (count=10, is_bound=0)");
    } finally {
      cleanupTempDb(tempDir, dbPath);
    }
  }

  /** 边界 (a2)：背包无空位且唯一同 item_id 未满槽位为 is_bound=1 时，必须返回 INVENTORY_FULL 并完整回滚。 */
  private static void verifyScenarioA2FullBagWithOnlyBoundStackReturnsInventoryFull()
      throws Exception {
    Path tempDir = Files.createTempDirectory("l079-cash-merge-full-");
    Path dbPath = tempDir.resolve("scenario_a2.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, 1);
      insertInventoryRow(db, 0, 5, 1, 0, "", "", 101L);
      insertCashStorageRow(db, ORDER_ID, 10, "PURCHASE", "STORED");

      String code = executeGuardedClaim(db, ORDER_ID, 1, 10);
      assertEquals("INVENTORY_FULL", code, "edge (a2): full bag with only bound slot must reject");

      List<BagSnapshot> rows = readBagRows(db);
      assertEquals(1, rows.size(), "edge (a2): bag row count unchanged");
      assertEquals(new BagSnapshot(0, 5, 1, 0), rows.get(0), "edge (a2): bound slot unchanged");
      assertEquals("STORED", readStorageStatus(db, ORDER_ID), "edge (a2): storage status rolled back");
      System.out.println(
          "PASS [Edge]: full bag with only bound stack rejected with INVENTORY_FULL and rolled back");
    } finally {
      cleanupTempDb(tempDir, dbPath);
    }
  }

  /** 场景 (b)：背包同时存在 is_bound=1（0 号槽）与 is_bound=0（1 号槽）未满堆叠时，精准合并入 1 号槽。 */
  private static void verifyScenarioBBoundAndUnboundCoexistMergesOnlyUnbound() throws Exception {
    Path tempDir = Files.createTempDirectory("l079-cash-merge-b-");
    Path dbPath = tempDir.resolve("scenario_b.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, 4);
      insertInventoryRow(db, 0, 5, 1, 0, "", "", 101L);
      insertInventoryRow(db, 1, 3, 0, 0, "", "", 102L);
      insertCashStorageRow(db, ORDER_ID, 10, "PURCHASE", "STORED");

      try (Connection conn = db.open()) {
        List<PartialStack> safe =
            L079_CashStorageMergeGuard.findSafePartialStacks(
                conn, CHAR_ID, TAB_MATERIAL, ITEM_ROW_ID, ITEM_ID, 4, STACK_CAP);
        assertEquals(1, safe.size(), "scenario (b): exactly 1 safe partial stack");
        assertEquals(1, safe.get(0).slot(), "scenario (b): must select unbound slot 1");
        assertEquals(3, safe.get(0).count(), "scenario (b): slot 1 initial count is 3");
      }

      String code = executeGuardedClaim(db, ORDER_ID, 4, 10);
      assertEquals("OK", code, "scenario (b): guarded claim should merge into slot 1");

      List<BagSnapshot> rows = readBagRows(db);
      assertEquals(2, rows.size(), "scenario (b): still 2 slots");
      assertEquals(new BagSnapshot(0, 5, 1, 0), rows.get(0), "scenario (b): bound slot 0 untouched");
      assertEquals(new BagSnapshot(1, 13, 0, 0), rows.get(1), "scenario (b): unbound slot 1 merged to 13");
      System.out.println(
          "PASS [2/4]: scenario (b) merged strictly into unbound slot 1 (count=13), bound slot 0 untouched");
    } finally {
      cleanupTempDb(tempDir, dbPath);
    }
  }

  /** 场景 (c)：背包存在 enhance_level>0、非空 option_choice 或非空 expire_time 槽位时一律排除。 */
  private static void verifyScenarioCEnhancedOptionExpireExcluded() throws Exception {
    Path tempDir = Files.createTempDirectory("l079-cash-merge-c-");
    Path dbPath = tempDir.resolve("scenario_c.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, 8);
      insertInventoryRow(db, 0, 5, 0, 3, "", "", 201L);
      insertInventoryRow(db, 1, 5, 0, 0, "ATK+5", "", 202L);
      insertInventoryRow(db, 2, 5, 0, 0, "", "2027-12-31 00:00:00", 203L);
      insertInventoryRow(db, 3, 5, 0, 0, "", "", 204L);

      try (Connection conn = db.open()) {
        String filterSql = L079_CashStorageMergeGuard.buildSafeMergeFilterSql(conn);
        assertTrue(filterSql.contains("COALESCE(is_bound,0)=0"), "filter must include is_bound");
        assertTrue(
            filterSql.contains("COALESCE(enhance_level,0)=0"),
            "filter must include enhance_level");
        assertTrue(
            filterSql.contains("COALESCE(expire_time,'')=''"),
            "filter must include expire_time");

        List<PartialStack> safe =
            L079_CashStorageMergeGuard.findSafePartialStacks(
                conn, CHAR_ID, TAB_MATERIAL, ITEM_ROW_ID, ITEM_ID, 8, STACK_CAP);
        assertEquals(1, safe.size(), "scenario (c): only clean slot 3 may pass");
        assertEquals(3, safe.get(0).slot(), "scenario (c): returned slot must be 3");
        assertEquals(204L, safe.get(0).serial(), "scenario (c): serial preserved");
      }
      System.out.println(
          "PASS [3/4]: scenario (c) excluded enhance_level>0, option_choice, expire_time; selected clean slot 3");
    } finally {
      cleanupTempDb(tempDir, dbPath);
    }
  }

  /** 场景 (d)：缺 is_bound（及同时缺 enhance_level/expire_time）的旧版精简 Schema 正常执行不崩溃。 */
  private static void verifyScenarioDLegacySchemaWithoutBoundOrEnhanceColumns() throws Exception {
    Path tempDir = Files.createTempDirectory("l079-cash-merge-d-");
    Path dbPath = tempDir.resolve("scenario_d.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open();
          Statement stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE character_inventory ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER NOT NULL,"
                + "slot_index INTEGER NOT NULL,"
                + "item_serial INTEGER DEFAULT 0,"
                + "item_serial_hi INTEGER DEFAULT 0,"
                + "item_id TEXT NOT NULL,"
                + "item_row_id INTEGER NOT NULL,"
                + "stack_count INTEGER NOT NULL,"
                + "equipped INTEGER NOT NULL DEFAULT 0,"
                + "option_choice TEXT DEFAULT '',"
                + "tab INTEGER NOT NULL DEFAULT 0)");
        stmt.execute(
            "INSERT INTO character_inventory("
                + "character_id,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
                + "stack_count,equipped,option_choice,tab) "
                + "VALUES(" + CHAR_ID + ",0,301,0,'" + ITEM_ID + "'," + ITEM_ROW_ID + ",7,0,'',"
                + TAB_MATERIAL + ")");

        assertTrue(
            !L079_CashStorageMergeGuard.hasInventoryColumn(conn, "is_bound"),
            "legacy schema must report is_bound absent");
        String filterSql = L079_CashStorageMergeGuard.buildSafeMergeFilterSql(conn);
        assertEquals("", filterSql, "legacy schema without optional cols produces empty filter");

        List<PartialStack> safe =
            L079_CashStorageMergeGuard.findSafePartialStacks(
                conn, CHAR_ID, TAB_MATERIAL, ITEM_ROW_ID, ITEM_ID, 4, STACK_CAP);
        assertEquals(1, safe.size(), "scenario (d): legacy schema still finds eligible stack");
        assertEquals(0, safe.get(0).slot(), "scenario (d): legacy slot 0 returned");
        assertEquals(7, safe.get(0).count(), "scenario (d): legacy stack count=7");
      }
      System.out.println(
          "PASS [4/4]: scenario (d) legacy stripped schema (no is_bound/enhance_level/expire_time) executed cleanly");
    } finally {
      cleanupTempDb(tempDir, dbPath);
    }
  }

  private static String executeGuardedClaim(
      Database db, long orderId, int capacity, int quantity) throws Exception {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try {
        int remaining = mergeWithGuard(conn, capacity, quantity);
        if (remaining > 0 && !insertIntoEmptySlots(conn, capacity, remaining)) {
          conn.rollback();
          return "INVENTORY_FULL";
        }
        try (PreparedStatement mark =
            conn.prepareStatement(
                "UPDATE character_cash_storage SET status='CLAIMED' "
                    + "WHERE id=? AND character_id=? AND status='STORED'")) {
          mark.setLong(1, orderId);
          mark.setLong(2, CHAR_ID);
          if (mark.executeUpdate() != 1) {
            conn.rollback();
            return "ALREADY_RECEIVE";
          }
        }
        conn.commit();
        return "OK";
      } catch (Exception ex) {
        conn.rollback();
        throw ex;
      }
    }
  }

  private static int mergeWithGuard(Connection conn, int capacity, int remaining)
      throws SQLException {
    List<PartialStack> targets =
        L079_CashStorageMergeGuard.findSafePartialStacks(
            conn, CHAR_ID, TAB_MATERIAL, ITEM_ROW_ID, ITEM_ID, capacity, STACK_CAP);
    String sql =
        "UPDATE character_inventory SET stack_count=? "
            + "WHERE id=? AND character_id=? AND tab=? AND equipped=0 AND stack_count=?";
    try (PreparedStatement update = conn.prepareStatement(sql)) {
      for (PartialStack stack : targets) {
        if (remaining <= 0) {
          break;
        }
        int added = Math.min(remaining, STACK_CAP - stack.count());
        update.setInt(1, stack.count() + added);
        update.setLong(2, stack.id());
        update.setLong(3, CHAR_ID);
        update.setInt(4, TAB_MATERIAL);
        update.setInt(5, stack.count());
        assertEquals(1, update.executeUpdate(), "guarded merge update must affect 1 row");
        remaining -= added;
      }
    }
    return remaining;
  }

  private static boolean insertIntoEmptySlots(Connection conn, int capacity, int remaining)
      throws SQLException {
    long serial = 9000L;
    while (remaining > 0) {
      int emptySlot = findFirstEmptySlot(conn, capacity);
      if (emptySlot < 0) {
        return false;
      }
      int added = Math.min(remaining, STACK_CAP);
      String sql =
          "INSERT INTO character_inventory("
              + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
              + "grade,durability,stack_count,equipped,tab,is_bound,enhance_level,option_choice,expire_time) "
              + "VALUES(?,?,?,?,0,?,?,'LOW',100,?,0,?,0,0,'','')";
      try (PreparedStatement insert = conn.prepareStatement(sql)) {
        insert.setLong(1, CHAR_ID);
        insert.setInt(2, SlotKey.of(emptySlot));
        insert.setInt(3, emptySlot);
        insert.setLong(4, serial++);
        insert.setString(5, ITEM_ID);
        insert.setLong(6, ITEM_ROW_ID);
        insert.setInt(7, added);
        insert.setInt(8, TAB_MATERIAL);
        assertEquals(1, insert.executeUpdate(), "guarded insert must affect 1 row");
      }
      remaining -= added;
    }
    return true;
  }

  private static int findFirstEmptySlot(Connection conn, int capacity) throws SQLException {
    String sql =
        "SELECT 1 FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      for (int slot = 0; slot < capacity; slot++) {
        stmt.setLong(1, CHAR_ID);
        stmt.setInt(2, TAB_MATERIAL);
        stmt.setInt(3, slot);
        try (ResultSet rs = stmt.executeQuery()) {
          if (!rs.next()) {
            return slot;
          }
        }
      }
    }
    return -1;
  }

  private static void seedFullSchema(Database db, int slotCapacity) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE game_character (id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 1)");
      stmt.execute("INSERT INTO game_character(id, level) VALUES(" + CHAR_ID + ", 1)");
      stmt.execute(
          "CREATE TABLE inventory_tab_map ("
              + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      stmt.execute(
          "INSERT INTO inventory_tab_map(code, tab_value, scope) VALUES('MATERIAL',"
              + TAB_MATERIAL
              + ",'ROLE')");
      stmt.execute(
          "CREATE TABLE InventoryExtendLevelInfo ("
              + "src_file TEXT NOT NULL, ExpandLevel INTEGER NOT NULL, "
              + "SlotSize INTEGER NOT NULL, CashInventoryNumber INTEGER NOT NULL)");
      stmt.execute(
          "INSERT INTO InventoryExtendLevelInfo(src_file, ExpandLevel, SlotSize, CashInventoryNumber) "
              + "VALUES('GeneralInfo_CN.xml', 1, " + slotCapacity + ", 0)");
      stmt.execute(
          "CREATE TABLE character_inventory_expansion ("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      stmt.execute(
          "CREATE TABLE ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
              + "MaxStackCount INTEGER NOT NULL, Grade TEXT, EquipInfo_MaxDurability TEXT)");
      stmt.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, MaxStackCount, Grade, EquipInfo_MaxDurability) "
              + "VALUES(" + ITEM_ROW_ID + ",'" + ITEM_ID + "','MATERIAL'," + STACK_CAP + ",'LOW','100')");
      stmt.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL DEFAULT 0,"
              + "slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL DEFAULT 0,"
              + "item_serial_hi INTEGER NOT NULL DEFAULT 0,"
              + "item_id TEXT NOT NULL,"
              + "item_row_id INTEGER NOT NULL,"
              + "grade TEXT DEFAULT 'LOW',"
              + "durability REAL DEFAULT 100,"
              + "stack_count INTEGER NOT NULL,"
              + "equipped INTEGER NOT NULL DEFAULT 0,"
              + "tab INTEGER NOT NULL DEFAULT 0,"
              + "option_choice TEXT DEFAULT '',"
              + "enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "is_bound INTEGER NOT NULL DEFAULT 0,"
              + "expire_time TEXT DEFAULT '')");
      stmt.execute(
          "CREATE TABLE character_cash_storage ("
              + "id INTEGER PRIMARY KEY,"
              + "character_id INTEGER NOT NULL,"
              + "item_row_id INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL,"
              + "stack_count INTEGER NOT NULL,"
              + "status TEXT NOT NULL,"
              + "tab TEXT NOT NULL,"
              + "claimed_at TEXT)");
    }
  }

  private static void insertInventoryRow(
      Database db,
      int slot,
      int count,
      int bound,
      int enhance,
      String optionChoice,
      String expireTime,
      long serial)
      throws SQLException {
    String sql =
        "INSERT INTO character_inventory("
            + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
            + "grade,durability,stack_count,equipped,tab,option_choice,enhance_level,is_bound,expire_time) "
            + "VALUES(?,?,?,?,0,?,?,'LOW',100,?,0,?,?,?,?,?)";
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, CHAR_ID);
      stmt.setInt(2, SlotKey.of(slot));
      stmt.setInt(3, slot);
      stmt.setLong(4, serial);
      stmt.setString(5, ITEM_ID);
      stmt.setLong(6, ITEM_ROW_ID);
      stmt.setInt(7, count);
      stmt.setInt(8, TAB_MATERIAL);
      stmt.setString(9, optionChoice);
      stmt.setInt(10, enhance);
      stmt.setInt(11, bound);
      stmt.setString(12, expireTime);
      stmt.executeUpdate();
    }
  }

  private static void insertCashStorageRow(
      Database db, long orderId, int count, String tab, String status) throws SQLException {
    String sql =
        "INSERT INTO character_cash_storage(id,character_id,item_row_id,item_id,stack_count,status,tab) "
            + "VALUES(?,?,?,?,?,?,?)";
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, orderId);
      stmt.setLong(2, CHAR_ID);
      stmt.setLong(3, ITEM_ROW_ID);
      stmt.setString(4, ITEM_ID);
      stmt.setInt(5, count);
      stmt.setString(6, status);
      stmt.setString(7, tab);
      stmt.executeUpdate();
    }
  }

  private static List<BagSnapshot> readBagRows(Database db) throws SQLException {
    List<BagSnapshot> rows = new ArrayList<>();
    String sql =
        "SELECT slot_index,stack_count,COALESCE(is_bound,0),COALESCE(enhance_level,0) "
            + "FROM character_inventory WHERE character_id=? AND tab=? ORDER BY slot_index";
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, CHAR_ID);
      stmt.setInt(2, TAB_MATERIAL);
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          rows.add(new BagSnapshot(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)));
        }
      }
    }
    return rows;
  }

  private static String readStorageStatus(Database db, long orderId) throws SQLException {
    String sql = "SELECT status FROM character_cash_storage WHERE id=? AND character_id=?";
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, orderId);
      stmt.setLong(2, CHAR_ID);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void cleanupTempDb(Path tempDir, Path dbPath) throws Exception {
    Files.deleteIfExists(Path.of(dbPath.toString() + "-wal"));
    Files.deleteIfExists(Path.of(dbPath.toString() + "-shm"));
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(tempDir);
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
