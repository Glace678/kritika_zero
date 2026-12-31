/* 【模块职责】验证 InventoryActionDao 全栈丢弃、部分丢弃、批量出售与精简库下的十张附属表清理语义。
 * 【上游入口与下游输出】直接调用 InventoryActionDao.remove、deleteItemAuxRowsInTx 与 P12TownConvenienceService.sellInventoryItemsAtomic。
 * 【线程模型与不变量】每个用例使用独立 /tmp 临时 SQLite 库，验证目标实例清零且同角色其他实例及其他角色记录不受影响。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 InventoryActionDao 附属表清单或清理入口后，务必编译并运行本回归。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.util.SlotKey;

public final class L131InventoryAuxCleanupTest {
  private static final String[][] AUX_COUNT_QUERIES = {
    {"equipment_instance_status", "SELECT count(*) FROM equipment_instance_status WHERE instance_id = ?"},
    {"economy_enhance_pity", "SELECT count(*) FROM economy_enhance_pity WHERE instance_id = ?"},
    {"p3_dye", "SELECT count(*) FROM p3_dye WHERE instance = ?"},
    {"character_item_enchants", "SELECT count(*) FROM character_item_enchants WHERE inventory_id = ?"},
    {"solo_enhance_blessing", "SELECT count(*) FROM solo_enhance_blessing WHERE character_id = ? AND instance_id = ?"},
    {"p12_item_jewel_sockets", "SELECT count(*) FROM p12_item_jewel_sockets WHERE character_id = ? AND item_row_id = ?"},
    {"p12_item_star_engrave", "SELECT count(*) FROM p12_item_star_engrave WHERE character_id = ? AND item_row_id = ?"},
    {"p12_item_star_engrave_pieces", "SELECT count(*) FROM p12_item_star_engrave_pieces WHERE character_id = ? AND item_row_id = ?"},
    {"p12_base_status_state", "SELECT count(*) FROM p12_base_status_state WHERE character_id = ? AND instance_id = ?"},
    {"p12_dice_reforge_state", "SELECT count(*) FROM p12_dice_reforge_state WHERE character_id = ? AND instance_id = ?"}
  };

  private static int checks;

  private L131InventoryAuxCleanupTest() {}

  public static void main(String[] args) throws Exception {
    verifyFullDiscardCleansAllTenAuxTablesAndPreservesOthers();
    verifyPartialDiscardPreservesAllTenAuxTables();
    verifyDeleteItemAuxRowsAndBatchSellCleanAllTenAuxTables();
    verifyMinimalSchemaSkipsMissingAuxTablesSafely();
    verifyStockInventoryTransactionsFullAndPartialAuxCleanup();
    System.out.println("PASS L131InventoryAuxCleanupTest checks=" + checks);
  }

  private static void verifyFullDiscardCleansAllTenAuxTablesAndPreservesOthers() throws Exception {
    Path dir = Files.createTempDirectory("l131-full-discard-");
    try (Database db = openTempDb(dir)) {
      initCoreSchema(db);
      initAllTenAuxTables(db);
      long targetRow = insertItem(db, 1L, 0, 0, 1001L, 1, "TestBlade", 1);
      long siblingRow = insertItem(db, 1L, 0, 1, 1002L, 1, "TestBlade", 1);
      long otherCharRow = insertItem(db, 2L, 0, 0, 2001L, 1, "TestBlade", 1);
      seedAllTenAuxRows(db, 1L, targetRow);
      seedAllTenAuxRows(db, 1L, siblingRow);
      seedAllTenAuxRows(db, 2L, otherCharRow);

      InventoryActionDao dao = new InventoryActionDao(db);
      InventoryActionDao.Removal removal = dao.remove(1L, "EQUIPMENT_TAB", 0, 1);
      check(removal.ok() && removal.remaining() == 0, "全栈丢弃应成功且剩余数量为 0");

      try (Connection conn = db.open()) {
        check(scalar(conn, "SELECT count(*) FROM character_inventory WHERE id = ?", targetRow) == 0L,
            "全栈丢弃后目标主表行应已删除");
        assertAllTenAuxCounts(conn, 1L, targetRow, 0L, "全栈丢弃目标实例");
        assertAllTenAuxCounts(conn, 1L, siblingRow, 1L, "同角色其他装备实例");
        assertAllTenAuxCounts(conn, 2L, otherCharRow, 1L, "其他角色装备实例");
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyPartialDiscardPreservesAllTenAuxTables() throws Exception {
    Path dir = Files.createTempDirectory("l131-partial-discard-");
    try (Database db = openTempDb(dir)) {
      initCoreSchema(db);
      initAllTenAuxTables(db);
      long stackRow = insertItem(db, 1L, 1, 0, 3001L, 2, "TestPotion", 5);
      seedAllTenAuxRows(db, 1L, stackRow);

      InventoryActionDao dao = new InventoryActionDao(db);
      InventoryActionDao.Removal removal = dao.remove(1L, "CONSUME_TAB", 0, 2);
      check(removal.ok() && removal.remaining() == 3, "部分丢弃应成功且剩余数量为 3");

      try (Connection conn = db.open()) {
        check(scalar(conn, "SELECT stack_count FROM character_inventory WHERE id = ?", stackRow) == 3L,
            "部分丢弃后主表堆叠数量应更新为 3");
        assertAllTenAuxCounts(conn, 1L, stackRow, 1L, "部分丢弃保留附属表");
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyDeleteItemAuxRowsAndBatchSellCleanAllTenAuxTables() throws Exception {
    Path dir = Files.createTempDirectory("l131-sell-and-direct-");
    try (Database db = openTempDb(dir)) {
      initCoreSchema(db);
      initAllTenAuxTables(db);
      long directRow = insertItem(db, 1L, 0, 0, 4001L, 1, "TestBlade", 1);
      long batchSellRow = insertItem(db, 1L, 0, 1, 4002L, 1, "TestBlade", 1);
      long keepSameCharRow = insertItem(db, 1L, 0, 2, 4003L, 1, "TestBlade", 1);
      long keepOtherCharRow = insertItem(db, 2L, 0, 0, 4004L, 1, "TestBlade", 1);
      seedAllTenAuxRows(db, 1L, directRow);
      seedAllTenAuxRows(db, 1L, batchSellRow);
      seedAllTenAuxRows(db, 1L, keepSameCharRow);
      seedAllTenAuxRows(db, 2L, keepOtherCharRow);

      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        InventoryActionDao.deleteItemAuxRowsInTx(conn, 1L, directRow);
        tx.commit();
      }
      var stateDao = new P12WaveStateDao(db);
      var sellResult = P12TownConvenienceService.sellInventoryItemsAtomic(
          stateDao, 1, List.of(new P12StockSaveBridge.SellItemRequest(0, 1, 1)), "Gilbert", true);
      check(sellResult.applied() && sellResult.primaryId() == 1200L, "批量出售全栈应成功并结算 1200 金币");

      try (Connection conn = db.open()) {
        assertAllTenAuxCounts(conn, 1L, directRow, 0L, "直接调用 deleteItemAuxRowsInTx");
        check(scalar(conn, "SELECT count(*) FROM character_inventory WHERE id = ?", batchSellRow) == 0L,
            "批量出售全栈后目标主表行应已删除");
        assertAllTenAuxCounts(conn, 1L, batchSellRow, 0L, "批量出售全栈目标实例");
        assertAllTenAuxCounts(conn, 1L, keepSameCharRow, 1L, "批量出售同角色其他实例");
        assertAllTenAuxCounts(conn, 2L, keepOtherCharRow, 1L, "批量出售其他角色实例");
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyMinimalSchemaSkipsMissingAuxTablesSafely() throws Exception {
    Path dir = Files.createTempDirectory("l131-minimal-schema-");
    try (Database db = openTempDb(dir)) {
      initCoreSchema(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE equipment_instance_status("
                + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
        st.execute(
            "CREATE TABLE p12_base_status_state("
                + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
                + "base_status_id TEXT NOT NULL, current_value REAL NOT NULL DEFAULT 0, "
                + "increase_steps INTEGER NOT NULL DEFAULT 0, override_count INTEGER NOT NULL DEFAULT 0, "
                + "block_expiration_ms INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
                + "PRIMARY KEY (character_id, instance_id))");
      }
      long discardRow = insertItem(db, 1L, 0, 0, 5001L, 1, "TestBlade", 1);
      long directRow = insertItem(db, 1L, 0, 1, 5002L, 1, "TestBlade", 1);
      exec(db, "INSERT INTO equipment_instance_status VALUES (?,'OPTION','ATK',50.0,'ROLL')", discardRow);
      exec(db, "INSERT INTO p12_base_status_state VALUES (1,?,'ATK',12.0,1,0,0,1000)", discardRow);
      exec(db, "INSERT INTO equipment_instance_status VALUES (?,'OPTION','ATK',50.0,'ROLL')", directRow);
      exec(db, "INSERT INTO p12_base_status_state VALUES (1,?,'ATK',12.0,1,0,0,1000)", directRow);

      InventoryActionDao.Removal removal = new InventoryActionDao(db).remove(1L, "EQUIPMENT_TAB", 0, 1);
      check(removal.ok() && removal.remaining() == 0, "精简库全栈丢弃应跳过缺失扩展表并成功");
      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        InventoryActionDao.deleteItemAuxRowsInTx(conn, 1L, directRow);
        tx.commit();
      }
      try (Connection conn = db.open()) {
        check(scalar(conn, "SELECT count(*) FROM equipment_instance_status WHERE instance_id IN (?,?)",
            discardRow, directRow) == 0L, "精简库已存在的 equipment_instance_status 行应清零");
        check(scalar(conn, "SELECT count(*) FROM p12_base_status_state WHERE instance_id IN (?,?)",
            discardRow, directRow) == 0L, "精简库已存在的 p12_base_status_state 行应清零");
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyStockInventoryTransactionsFullAndPartialAuxCleanup() throws Exception {
    Path dir = Files.createTempDirectory("l131-stock-tx-cleanup-");
    try (Database db = openTempDb(dir)) {
      initCoreSchema(db);
      initAllTenAuxTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("ALTER TABLE ItemInfo ADD COLUMN Grade TEXT DEFAULT 'COMMON'");
        st.execute("ALTER TABLE ItemInfo ADD COLUMN ItemLevel INTEGER DEFAULT 1");
        st.execute("ALTER TABLE ItemInfo ADD COLUMN BuyPrice INTEGER DEFAULT 0");
        st.execute(
            "CREATE TABLE p12_equipment_given_name("
                + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
                + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL DEFAULT 0, "
                + "PRIMARY KEY(character_id, item_serial))");
        new P12WaveStateDao(db).ensureSchema(conn);
      }
      long fullRow = insertItem(db, 1L, 0, 0, 6001L, 1, "TestBlade", 1);
      long partialRow = insertItem(db, 1L, 1, 0, 6002L, 2, "TestPotion", 5);
      long siblingRow = insertItem(db, 1L, 0, 1, 6003L, 1, "TestBlade", 1);
      seedAllTenAuxRows(db, 1L, fullRow);
      seedAllTenAuxRows(db, 1L, partialRow);
      seedAllTenAuxRows(db, 1L, siblingRow);
      exec(db, "INSERT INTO p12_equipment_given_name VALUES (1,6001,'FullBlade',1000)");
      exec(db, "INSERT INTO p12_equipment_given_name VALUES (1,6002,'PartialPotion',1000)");
      exec(db, "INSERT INTO p12_equipment_given_name VALUES (1,6003,'SiblingBlade',1000)");

      var stateDao = new P12WaveStateDao(db);
      var result = P12StockSaveBridge.sellInventoryItemsAtomic(
          stateDao,
          1,
          List.of(
              new P12StockSaveBridge.SellItemRequest(0, 0, 1),
              new P12StockSaveBridge.SellItemRequest(1, 0, 2)));
      check(result.applied() && result.primaryId() == 1700L,
          "StockInventoryTransactions 全格+部分扣减应成功并结算 1700 金币");

      try (Connection conn = db.open()) {
        check(scalar(conn, "SELECT count(*) FROM character_inventory WHERE id = ?", fullRow) == 0L,
            "StockInventoryTransactions 全格扣减后主表行应已删除");
        check(scalar(conn, "SELECT stack_count FROM character_inventory WHERE id = ?", partialRow) == 3L,
            "StockInventoryTransactions 部分扣减后主表堆叠应为 3");
        assertAllTenAuxCounts(conn, 1L, fullRow, 0L, "StockInventoryTransactions 全格扣减");
        check(scalar(conn, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id = 1 AND item_serial = 6001") == 0L,
            "StockInventoryTransactions 全格扣减应清理第 11 表 p12_equipment_given_name");
        assertAllTenAuxCounts(conn, 1L, partialRow, 1L, "StockInventoryTransactions 部分扣减保留扩展表");
        check(scalar(conn, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id = 1 AND item_serial = 6002") == 1L,
            "StockInventoryTransactions 部分扣减应保留第 11 表 p12_equipment_given_name");
        assertAllTenAuxCounts(conn, 1L, siblingRow, 1L, "StockInventoryTransactions 不影响同角色其他实例");
        check(scalar(conn, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id = 1 AND item_serial = 6003") == 1L,
            "StockInventoryTransactions 不影响同角色其他实例 p12_equipment_given_name");
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static Database openTempDb(Path dir) {
    return new Database(dir.resolve("l131.db").toString(), SoloBalance.from(new Properties()));
  }

  private static void initCoreSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 60, "
              + "gold INTEGER NOT NULL DEFAULT 1000, dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      st.execute("INSERT INTO game_character(id,level,gold,dia) VALUES (1,60,1000,0),(2,60,1000,0)");
      st.execute(
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo(ExpandLevel,SlotSize,CashInventoryNumber,src_file) "
              + "VALUES (1,32,0,'GeneralInfo_CN.xml')");
      st.execute(
          "CREATE TABLE inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL, scope TEXT NOT NULL)");
      st.execute(
          "INSERT INTO inventory_tab_map(tab_value,code,scope) "
              + "VALUES (0,'EQUIPMENT_TAB','ROLE'),(1,'CONSUME_TAB','ROLE')");
      st.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
              + "Discardable TEXT, SellPrice INTEGER, CanSellTotheShop TEXT)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,InventoryTab,Discardable,SellPrice,CanSellTotheShop) "
              + "VALUES (1,'TestBlade','EQUIPMENT_TAB','true',1200,'true'),"
              + "(2,'TestPotion','CONSUME_TAB','true',250,'true')");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "tab INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, stack_count INTEGER NOT NULL, "
              + "equipped INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
    }
  }

  private static void initAllTenAuxTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE equipment_instance_status("
              + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      st.execute(
          "CREATE TABLE economy_enhance_pity("
              + "instance_id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL, "
              + "level INTEGER NOT NULL, misses INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE p3_dye("
              + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL, "
              + "PRIMARY KEY(instance, channel))");
      st.execute(
          "CREATE TABLE character_item_enchants("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, applied_at INTEGER NOT NULL, "
              + "UNIQUE(inventory_id, slot_index))");
      st.execute(
          "CREATE TABLE solo_enhance_blessing("
              + "instance_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "misses INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE p12_item_jewel_sockets("
              + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "socket_count INTEGER NOT NULL DEFAULT 1, primary_socket_shape_id TEXT NOT NULL DEFAULT '', "
              + "secondary_socket_shape_id TEXT NOT NULL DEFAULT '', primary_jewel_id TEXT NOT NULL DEFAULT '', "
              + "secondary_jewel_id TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY(character_id, item_row_id))");
      st.execute(
          "CREATE TABLE p12_item_star_engrave("
              + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "star_level INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY(character_id, item_row_id))");
      st.execute(
          "CREATE TABLE p12_item_star_engrave_pieces("
              + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "piece_slot INTEGER NOT NULL, active INTEGER NOT NULL DEFAULT 1, "
              + "attempt_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY(character_id, item_row_id, piece_slot))");
      st.execute(
          "CREATE TABLE p12_base_status_state("
              + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
              + "base_status_id TEXT NOT NULL, current_value REAL NOT NULL DEFAULT 10.0, "
              + "increase_steps INTEGER NOT NULL DEFAULT 1, override_count INTEGER NOT NULL DEFAULT 0, "
              + "block_expiration_ms INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY(character_id, instance_id))");
      st.execute(
          "CREATE TABLE p12_dice_reforge_state("
              + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
              + "option_slot INTEGER NOT NULL, event_option_id TEXT NOT NULL, "
              + "reforge_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY(character_id, instance_id, option_slot))");
    }
  }

  private static long insertItem(
      Database db, long characterId, int tab, int slot, long serial, int itemRowId,
      String itemId, int stackCount) throws SQLException {
    String sql =
        "INSERT INTO character_inventory("
            + "character_id,tab,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,stack_count,equipped) VALUES (?,?,?,?,?,0,?,?,?,0) RETURNING id";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, tab);
      ps.setInt(3, SlotKey.of(slot));
      ps.setInt(4, slot);
      ps.setLong(5, serial);
      ps.setString(6, itemId);
      ps.setInt(7, itemRowId);
      ps.setInt(8, stackCount);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static void seedAllTenAuxRows(Database db, long characterId, long rowId)
      throws SQLException {
    exec(db, "INSERT INTO equipment_instance_status VALUES (?,'OPTION','ATK',55.0,'ROLL')", rowId);
    exec(db, "INSERT INTO economy_enhance_pity VALUES (?,?,9,3)", rowId, 9000L + rowId);
    exec(db, "INSERT INTO p3_dye VALUES (?,0,1122867)", rowId);
    exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,scroll_item_id,applied_at) "
        + "VALUES (?,?,0,'ENCH_ATK','Scroll_01',1000)", characterId, rowId);
    exec(db, "INSERT INTO solo_enhance_blessing VALUES (?,?,2)", rowId, characterId);
    exec(db, "INSERT INTO p12_item_jewel_sockets VALUES (?,?,1,'CIRCLE','','Jewel_01','',1000)",
        characterId, rowId);
    exec(db, "INSERT INTO p12_item_star_engrave VALUES (?,?,3,1000)", characterId, rowId);
    exec(db, "INSERT INTO p12_item_star_engrave_pieces VALUES (?,?,0,1,2,1000)", characterId, rowId);
    exec(db, "INSERT INTO p12_base_status_state VALUES (?,?,'ATK',24.5,2,0,0,1000)",
        characterId, rowId);
    exec(db, "INSERT INTO p12_dice_reforge_state VALUES (?,?,0,'OPT_CRIT',1,1000)",
        characterId, rowId);
  }

  private static void assertAllTenAuxCounts(
      Connection conn, long characterId, long rowId, long expected, String label)
      throws SQLException {
    for (int i = 0; i < AUX_COUNT_QUERIES.length; i++) {
      String table = AUX_COUNT_QUERIES[i][0];
      String sql = AUX_COUNT_QUERIES[i][1];
      long actual = i < 4 ? scalar(conn, sql, rowId) : scalar(conn, sql, characterId, rowId);
      check(actual == expected, label + " 表 " + table + " 预期=" + expected + " 实际=" + actual);
    }
  }

  private static void exec(Database db, String sql, Object... params) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long scalar(Connection conn, String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
    checks++;
  }

  private static void cleanupDir(Path dir) throws java.io.IOException {
    for (String name : List.of("l131.db", "l131.db-wal", "l131.db-shm")) {
      Files.deleteIfExists(dir.resolve(name));
    }
    Files.deleteIfExists(dir);
  }
}
