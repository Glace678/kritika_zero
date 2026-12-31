/* 【模块职责】离线回归验证 InventoryActionDao 的全栈丢弃、部分丢弃、deleteItemAuxRowsInTx、精简表夹具与删主行回滚契约。
 * 【上游入口与下游输出】直接调用 InventoryActionDao.remove 与 InventoryActionDao.deleteItemAuxRowsInTx，校验 10 张扩展附表与刻名表状态。
 * 【线程模型与不变量】每个用例使用独立临时 SQLite 库，验证目标实例附表同步清空、无关实例不受影响且删主行失败时整事务回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 InventoryActionDao 附表清理清单或并发守卫后，运行 build.py 并执行本类 main 验证。
 */

package org.jfzr.data.dao;

import java.io.IOException;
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
import org.jfzr.feature.WriteTxn;
import org.jfzr.util.SlotKey;

public final class InventoryActionDaoAuxCleanupRegression {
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

  private InventoryActionDaoAuxCleanupRegression() {}

  public static void main(String[] args) throws Exception {
    verifyFullStackRemoveCleansAllAuxTables();
    verifyDeleteItemAuxRowsInTxCleansAllAuxTables();
    verifyPartialRemovePreservesAllAuxTables();
    verifyMinimalFixtureWithoutAuxTablesSucceeds();
    verifyRollbackWhenMainRowDeleteFails();
    System.out.println("PASS InventoryActionDaoAuxCleanupRegression checks=" + checks);
  }

  private static void verifyFullStackRemoveCleansAllAuxTables() throws Exception {
    Path dir = Files.createTempDirectory("inv-aux-full-");
    try (Database db = openTempDb(dir)) {
      initCoreSchema(db);
      initAuxTables(db);
      long target = insertItem(db, 1L, 0, 0, 1001L, 1, "TestBlade", 1);
      long sibling = insertItem(db, 1L, 0, 1, 1002L, 1, "TestBlade", 1);
      long otherChar = insertItem(db, 2L, 0, 0, 2001L, 1, "TestBlade", 1);
      seedAuxRows(db, 1L, target, 1001L);
      seedAuxRows(db, 1L, sibling, 1002L);
      seedAuxRows(db, 2L, otherChar, 2001L);

      InventoryActionDao.Removal removal = new InventoryActionDao(db).remove(1L, "EQUIPMENT_TAB", 0, 1);
      check(removal.ok() && removal.remaining() == 0, "full-stack remove should succeed with remaining=0");

      try (Connection conn = db.open()) {
        check(scalar(conn, "SELECT count(*) FROM character_inventory WHERE id = ?", target) == 0L,
            "target inventory row should be deleted");
        assertAllAuxCounts(conn, 1L, target, 1001L, 0L, "full-stack remove target");
        assertAllAuxCounts(conn, 1L, sibling, 1002L, 1L, "sibling item");
        assertAllAuxCounts(conn, 2L, otherChar, 2001L, 1L, "other character item");
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyDeleteItemAuxRowsInTxCleansAllAuxTables() throws Exception {
    Path dir = Files.createTempDirectory("inv-aux-direct-");
    try (Database db = openTempDb(dir)) {
      initCoreSchema(db);
      initAuxTables(db);
      long target = insertItem(db, 1L, 0, 0, 3001L, 1, "TestBlade", 1);
      long keep = insertItem(db, 1L, 0, 1, 3002L, 1, "TestBlade", 1);
      seedAuxRows(db, 1L, target, 3001L);
      seedAuxRows(db, 1L, keep, 3002L);

      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        InventoryActionDao.deleteItemAuxRowsInTx(conn, 1L, target);
        tx.commit();
      }

      try (Connection conn = db.open()) {
        assertAllAuxCounts(conn, 1L, target, 3001L, 0L, "deleteItemAuxRowsInTx target");
        assertAllAuxCounts(conn, 1L, keep, 3002L, 1L, "deleteItemAuxRowsInTx sibling");
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyPartialRemovePreservesAllAuxTables() throws Exception {
    Path dir = Files.createTempDirectory("inv-aux-partial-");
    try (Database db = openTempDb(dir)) {
      initCoreSchema(db);
      initAuxTables(db);
      long stackRow = insertItem(db, 1L, 1, 0, 4001L, 2, "TestPotion", 5);
      seedAuxRows(db, 1L, stackRow, 4001L);

      InventoryActionDao.Removal removal = new InventoryActionDao(db).remove(1L, "CONSUME_TAB", 0, 2);
      check(removal.ok() && removal.remaining() == 3, "partial remove should leave remaining=3");

      try (Connection conn = db.open()) {
        check(scalar(conn, "SELECT stack_count FROM character_inventory WHERE id = ?", stackRow) == 3L,
            "stack_count should be updated to 3");
        assertAllAuxCounts(conn, 1L, stackRow, 4001L, 1L, "partial remove preserved aux rows");
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyMinimalFixtureWithoutAuxTablesSucceeds() throws Exception {
    Path dir = Files.createTempDirectory("inv-aux-minimal-");
    try (Database db = openTempDb(dir)) {
      initCoreSchema(db);
      long discardRow = insertItem(db, 1L, 0, 0, 5001L, 1, "TestBlade", 1);
      long directRow = insertItem(db, 1L, 0, 1, 5002L, 1, "TestBlade", 1);

      InventoryActionDao.Removal removal = new InventoryActionDao(db).remove(1L, "EQUIPMENT_TAB", 0, 1);
      check(removal.ok() && removal.remaining() == 0, "minimal fixture full-stack remove should succeed");

      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        InventoryActionDao.deleteItemAuxRowsInTx(conn, 1L, directRow);
        tx.commit();
      }
      try (Connection conn = db.open()) {
        check(scalar(conn, "SELECT count(*) FROM character_inventory WHERE id = ?", discardRow) == 0L,
            "minimal fixture discarded row should be removed");
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyRollbackWhenMainRowDeleteFails() throws Exception {
    Path dir = Files.createTempDirectory("inv-aux-rollback-");
    try (Database db = openTempDb(dir)) {
      initCoreSchema(db);
      initAuxTables(db);
      long target = insertItem(db, 1L, 0, 0, 6001L, 1, "TestBlade", 1);
      seedAuxRows(db, 1L, target, 6001L);

      // Simulate concurrent failure on main row DELETE so the transaction must roll back aux deletes too.
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TRIGGER block_inventory_delete BEFORE DELETE ON character_inventory "
                + "BEGIN SELECT RAISE(ABORT, 'simulated concurrent mutation'); END");
      }

      boolean threw = false;
      try {
        new InventoryActionDao(db).remove(1L, "EQUIPMENT_TAB", 0, 1);
      } catch (IllegalStateException expected) {
        threw = true;
      }
      check(threw, "remove should throw IllegalStateException when DELETE fails");

      try (Connection conn = db.open()) {
        check(scalar(conn, "SELECT count(*) FROM character_inventory WHERE id = ?", target) == 1L,
            "rolled-back main row must remain intact");
        assertAllAuxCounts(conn, 1L, target, 6001L, 1L, "rolled-back aux rows");
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static Database openTempDb(Path dir) {
    return new Database(dir.resolve("dao-aux.db").toString(), SoloBalance.from(new Properties()));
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
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, Discardable TEXT)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,InventoryTab,Discardable) "
              + "VALUES (1,'TestBlade','EQUIPMENT_TAB','true'),(2,'TestPotion','CONSUME_TAB','true')");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "tab INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, stack_count INTEGER NOT NULL, "
              + "equipped INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
    }
  }

  private static void initAuxTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE equipment_instance_status("
              + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      st.execute(
          "CREATE TABLE economy_enhance_pity("
              + "instance_id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL, level INTEGER NOT NULL, misses INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE p3_dye("
              + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL, PRIMARY KEY(instance, channel))");
      st.execute(
          "CREATE TABLE character_item_enchants("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, applied_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE solo_enhance_blessing("
              + "instance_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, misses INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE p12_item_jewel_sockets("
              + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "socket_count INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, item_row_id))");
      st.execute(
          "CREATE TABLE p12_item_star_engrave("
              + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "star_level INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, item_row_id))");
      st.execute(
          "CREATE TABLE p12_item_star_engrave_pieces("
              + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "piece_slot INTEGER NOT NULL, active INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, item_row_id, piece_slot))");
      st.execute(
          "CREATE TABLE p12_base_status_state("
              + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
              + "base_status_id TEXT NOT NULL, PRIMARY KEY(character_id, instance_id))");
      st.execute(
          "CREATE TABLE p12_dice_reforge_state("
              + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
              + "option_slot INTEGER NOT NULL, event_option_id TEXT NOT NULL, PRIMARY KEY(character_id, instance_id, option_slot))");
      st.execute(
          "CREATE TABLE p12_equipment_given_name("
              + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
              + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_serial))");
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

  private static void seedAuxRows(Database db, long characterId, long rowId, long serial)
      throws SQLException {
    exec(db, "INSERT INTO equipment_instance_status VALUES (?,'OPTION','ATK',50.0,'ROLL')", rowId);
    exec(db, "INSERT INTO economy_enhance_pity VALUES (?,?,9,2)", rowId, 8000L + rowId);
    exec(db, "INSERT INTO p3_dye VALUES (?,0,1122867)", rowId);
    exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,scroll_item_id,applied_at) "
        + "VALUES (?,?,0,'ENCH_ATK','Scroll_01',1000)", characterId, rowId);
    exec(db, "INSERT INTO solo_enhance_blessing VALUES (?,?,2)", rowId, characterId);
    exec(db, "INSERT INTO p12_item_jewel_sockets VALUES (?,?,1)", characterId, rowId);
    exec(db, "INSERT INTO p12_item_star_engrave VALUES (?,?,3)", characterId, rowId);
    exec(db, "INSERT INTO p12_item_star_engrave_pieces VALUES (?,?,0,1)", characterId, rowId);
    exec(db, "INSERT INTO p12_base_status_state VALUES (?,?,'ATK')", characterId, rowId);
    exec(db, "INSERT INTO p12_dice_reforge_state VALUES (?,?,0,'OPT_CRIT')", characterId, rowId);
    exec(db, "INSERT INTO p12_equipment_given_name VALUES (?,?,'BladeName',1000)", characterId, serial);
  }

  private static void assertAllAuxCounts(
      Connection conn, long characterId, long rowId, long serial, long expected, String label)
      throws SQLException {
    for (int i = 0; i < AUX_COUNT_QUERIES.length; i++) {
      String table = AUX_COUNT_QUERIES[i][0];
      String sql = AUX_COUNT_QUERIES[i][1];
      long actual = i < 4 ? scalar(conn, sql, rowId) : scalar(conn, sql, characterId, rowId);
      check(actual == expected, label + " table=" + table + " expected=" + expected + " actual=" + actual);
    }
    long givenNameCount =
        scalar(conn, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id = ? AND item_serial = ?",
            characterId, serial);
    check(givenNameCount == expected,
        label + " table=p12_equipment_given_name expected=" + expected + " actual=" + givenNameCount);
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

  private static void cleanupDir(Path dir) throws IOException {
    for (String name : List.of("dao-aux.db", "dao-aux.db-wal", "dao-aux.db-shm")) {
      Files.deleteIfExists(dir.resolve(name));
    }
    Files.deleteIfExists(dir);
  }
}
