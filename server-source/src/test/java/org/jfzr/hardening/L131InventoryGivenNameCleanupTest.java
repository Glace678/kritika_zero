/* 【模块职责】验证 InventoryActionDao 孤儿冠名清扫排除分解找回与 NPC 回购托管表、同步清理 pending_reidentify_options 与精简表兼容。
 * 【上游入口与下游输出】直接调用 InventoryActionDao.remove、consumeInventoryStackInTx 与 deleteItemAuxRowsInTx，校验 p12_equipment_given_name 与 pending_reidentify_options 状态。
 * 【线程模型与不变量】每个用例使用独立 /tmp 临时 SQLite 库，不触碰真实存档；托管装备冠名绝不误删，真孤儿与直接丢弃装备冠名精准清理。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 InventoryActionDao 冠名清扫或附属表清单后，必须编译并运行本回归与 L131InventoryAuxCleanupTest。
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
import org.jfzr.feature.WriteTxn;
import org.jfzr.util.SlotKey;

public final class L131InventoryGivenNameCleanupTest {
  private static int checks;

  private L131InventoryGivenNameCleanupTest() {}

  public static void main(String[] args) throws Exception {
    verifyEscrowGivenNamesPreservedOnDiscardAndConsume();
    verifyOrphanSweptAndDirectDiscardCleaned();
    verifyPendingReidentifyCleanedOnlyForTargetInstance();
    verifyMinimalAndLegacySchemasDoNotThrow();
    System.out.println("PASS L131InventoryGivenNameCleanupTest checks=" + checks);
  }

  private static void verifyEscrowGivenNamesPreservedOnDiscardAndConsume() throws Exception {
    Path dir = Files.createTempDirectory("l131-given-name-escrow-");
    try (Database db = openTempDb(dir)) {
      initCoreSchema(db, true);
      initGivenNameTable(db);
      initSalvageRecoveryTable(db, true);
      initMerchantSaleTable(db, true);

      long salvageSerialLo = 10001L;
      long salvageSerialHi = 2L;
      long salvageFullSerial = combineSerial(salvageSerialLo, salvageSerialHi);
      long buybackSerialLo = 20002L;
      long buybackSerialHi = 3L;
      long buybackFullSerial = combineSerial(buybackSerialLo, buybackSerialHi);
      long partialSaleSerial = combineSerial(30003L, 0L);

      exec(db, "INSERT INTO p12_equipment_given_name VALUES (1,?,'分解找回之刃',1000)", salvageFullSerial);
      exec(db, "INSERT INTO p12_equipment_given_name VALUES (1,?,'回购托管之刃',1000)", buybackFullSerial);
      exec(db, "INSERT INTO p12_equipment_given_name VALUES (1,?,'部分出售孤儿',1000)", partialSaleSerial);
      exec(db, "INSERT INTO p12_equipment_given_name VALUES (2,?,'他角色冠名',1000)", 99999L);

      exec(db,
          "INSERT INTO p14_salvage_recovery(character_id,item_serial,item_serial_hi) VALUES (1,?,?)",
          salvageSerialLo, salvageSerialHi);
      exec(db,
          "INSERT INTO track2_merchant_sale(owner,was_full,serial_lo,serial_hi) VALUES (1,1,?,?)",
          buybackSerialLo, buybackSerialHi);
      exec(db,
          "INSERT INTO track2_merchant_sale(owner,was_full,serial_lo,serial_hi) VALUES (1,0,?,0)",
          30003L);

      insertItem(db, 1L, 1, 0, 40001L, 0L, 2, "TestPotion", 1);
      insertItem(db, 1L, 1, 1, 40002L, 0L, 2, "TestPotion", 1);

      InventoryActionDao.Removal removal = new InventoryActionDao(db).remove(1L, "CONSUME_TAB", 0, 1);
      check(removal.ok() && removal.remaining() == 0, "丢弃无关消耗品应成功");

      try (Connection conn = db.open()) {
        assertGivenNameCount(conn, 1L, salvageFullSerial, 1L, "remove后分解找回托管冠名应保留");
        assertGivenNameCount(conn, 1L, buybackFullSerial, 1L, "remove后NPC回购托管冠名应保留");
        assertGivenNameCount(conn, 1L, partialSaleSerial, 0L, "was_full=0不应保护孤儿冠名");
        assertGivenNameCount(conn, 2L, 99999L, 1L, "其他角色冠名不受影响");
      }

      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        InventoryActionDao.ConsumedItem consumed =
            InventoryActionDao.consumeInventoryStackInTx(conn, 1, 1, 1, 1);
        check(consumed.remaining() == 0, "consumeInventoryStackInTx耗尽无关消耗品应成功");
        tx.commit();
      }

      try (Connection conn = db.open()) {
        assertGivenNameCount(conn, 1L, salvageFullSerial, 1L, "consume后分解找回托管冠名应保留");
        assertGivenNameCount(conn, 1L, buybackFullSerial, 1L, "consume后NPC回购托管冠名应保留");
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyOrphanSweptAndDirectDiscardCleaned() throws Exception {
    Path dir = Files.createTempDirectory("l131-given-name-orphan-");
    try (Database db = openTempDb(dir)) {
      initCoreSchema(db, true);
      initGivenNameTable(db);
      initSalvageRecoveryTable(db, true);
      initMerchantSaleTable(db, true);

      long discardSerial = combineSerial(50001L, 1L);
      long keepBagSerial = combineSerial(50002L, 1L);
      long orphanSerial = combineSerial(50003L, 0L);

      insertItem(db, 1L, 0, 0, 50001L, 1L, 1, "TestBlade", 1);
      insertItem(db, 1L, 0, 1, 50002L, 1L, 1, "TestBlade", 1);
      exec(db, "INSERT INTO p12_equipment_given_name VALUES (1,?,'待丢弃装备',1000)", discardSerial);
      exec(db, "INSERT INTO p12_equipment_given_name VALUES (1,?,'保留在包装备',1000)", keepBagSerial);
      exec(db, "INSERT INTO p12_equipment_given_name VALUES (1,?,'真孤儿冠名',1000)", orphanSerial);

      InventoryActionDao.Removal removal = new InventoryActionDao(db).remove(1L, "EQUIPMENT_TAB", 0, 1);
      check(removal.ok() && removal.remaining() == 0, "直接丢弃带冠名装备应成功");

      try (Connection conn = db.open()) {
        assertGivenNameCount(conn, 1L, discardSerial, 0L, "被直接丢弃装备的冠名应被精准删除");
        assertGivenNameCount(conn, 1L, keepBagSerial, 1L, "同角色其他在包装备冠名应保留");
        assertGivenNameCount(conn, 1L, orphanSerial, 0L, "不属于背包也不属于托管表的孤儿冠名应被清扫");
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyPendingReidentifyCleanedOnlyForTargetInstance() throws Exception {
    Path dir = Files.createTempDirectory("l131-pending-reidentify-");
    try (Database db = openTempDb(dir)) {
      initCoreSchema(db, true);
      initPendingReidentifyTable(db);

      long discardRow = insertItem(db, 1L, 0, 0, 60001L, 0L, 1, "TestBlade", 1);
      long consumeRow = insertItem(db, 1L, 0, 1, 60002L, 0L, 1, "TestBlade", 1);
      long siblingRow = insertItem(db, 1L, 0, 2, 60003L, 0L, 1, "TestBlade", 1);
      long partialRow = insertItem(db, 1L, 1, 0, 60004L, 0L, 2, "TestPotion", 3);
      long otherCharRow = insertItem(db, 2L, 0, 0, 60005L, 0L, 1, "TestBlade", 1);

      seedPendingReidentify(db, 1L, discardRow);
      seedPendingReidentify(db, 1L, consumeRow);
      seedPendingReidentify(db, 1L, siblingRow);
      seedPendingReidentify(db, 1L, partialRow);
      seedPendingReidentify(db, 2L, otherCharRow);

      InventoryActionDao dao = new InventoryActionDao(db);
      check(dao.remove(1L, "EQUIPMENT_TAB", 0, 1).ok(), "丢弃带待定重鉴定的装备应成功");
      check(dao.remove(1L, "CONSUME_TAB", 0, 1).remaining() == 2, "部分丢弃应保留堆叠");

      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        InventoryActionDao.consumeInventoryStackInTx(conn, 1, 0, 1, 1);
        tx.commit();
      }

      try (Connection conn = db.open()) {
        assertPendingCount(conn, 1L, discardRow, 0L, "remove全栈丢弃应清除pending_reidentify_options");
        assertPendingCount(conn, 1L, consumeRow, 0L, "consume全栈耗尽应清除pending_reidentify_options");
        assertPendingCount(conn, 1L, siblingRow, 1L, "同角色其他实例pending_reidentify_options应保留");
        assertPendingCount(conn, 1L, partialRow, 1L, "部分丢弃应保留pending_reidentify_options");
        assertPendingCount(conn, 2L, otherCharRow, 1L, "其他角色pending_reidentify_options应保留");
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyMinimalAndLegacySchemasDoNotThrow() throws Exception {
    Path minimalDir = Files.createTempDirectory("l131-minimal-given-name-");
    try (Database db = openTempDb(minimalDir)) {
      initCoreSchema(db, false);
      initGivenNameTable(db);
      insertItem(db, 1L, 1, 0, 70001L, 0L, 2, "TestPotion", 1);
      insertItem(db, 1L, 1, 1, 70002L, 0L, 2, "TestPotion", 1);
      exec(db, "INSERT INTO p12_equipment_given_name VALUES (1,?,'无托管表孤儿',1000)", 79999L);

      check(new InventoryActionDao(db).remove(1L, "CONSUME_TAB", 0, 1).ok(),
          "缺少托管表与pending表时remove不应抛SQLException");
      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        InventoryActionDao.consumeInventoryStackInTx(conn, 1, 1, 1, 1);
        tx.commit();
      }
      try (Connection conn = db.open()) {
        assertGivenNameCount(conn, 1L, 79999L, 0L, "无托管表时真孤儿仍应清扫");
      }
    } finally {
      cleanupDir(minimalDir);
    }

    Path legacyDir = Files.createTempDirectory("l131-legacy-hi-cols-");
    try (Database db = openTempDb(legacyDir)) {
      initCoreSchema(db, false);
      initGivenNameTable(db);
      initSalvageRecoveryTable(db, false);
      initMerchantSaleTable(db, false);
      exec(db, "INSERT INTO p14_salvage_recovery(character_id,item_serial) VALUES (1,80001)");
      exec(db, "INSERT INTO track2_merchant_sale(owner,was_full,serial_lo) VALUES (1,1,80002)");
      exec(db, "INSERT INTO p12_equipment_given_name VALUES (1,80001,'旧表分解冠名',1000)");
      exec(db, "INSERT INTO p12_equipment_given_name VALUES (1,80002,'旧表回购冠名',1000)");
      insertItem(db, 1L, 1, 0, 80009L, 0L, 2, "TestPotion", 1);

      check(new InventoryActionDao(db).remove(1L, "CONSUME_TAB", 0, 1).ok(),
          "缺少item_serial_hi/serial_hi列时remove不应抛SQLException");
      try (Connection conn = db.open()) {
        assertGivenNameCount(conn, 1L, 80001L, 1L, "无item_serial_hi列时分解找回冠名应保留");
        assertGivenNameCount(conn, 1L, 80002L, 1L, "无serial_hi列时回购冠名应保留");
      }
    } finally {
      cleanupDir(legacyDir);
    }
  }

  private static long combineSerial(long low, long high) {
    return (low & 0xFFFFFFFFL) | (high << 32);
  }

  private static Database openTempDb(Path dir) {
    return new Database(dir.resolve("l131-given.db").toString(), SoloBalance.from(new Properties()));
  }

  private static void initCoreSchema(Database db, boolean withSerialHi) throws SQLException {
    String serialHiCol = withSerialHi ? "item_serial_hi INTEGER NOT NULL DEFAULT 0, " : "";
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
              + "Discardable TEXT)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,InventoryTab,Discardable) "
              + "VALUES (1,'TestBlade','EQUIPMENT_TAB','true'),(2,'TestPotion','CONSUME_TAB','true')");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "tab INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, "
              + serialHiCol
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, stack_count INTEGER NOT NULL, "
              + "equipped INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
    }
  }

  private static void initGivenNameTable(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE p12_equipment_given_name("
              + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
              + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY(character_id, item_serial))");
    }
  }

  private static void initSalvageRecoveryTable(Database db, boolean withSerialHi)
      throws SQLException {
    String hiCol = withSerialHi ? ", item_serial_hi INTEGER" : "";
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE p14_salvage_recovery("
              + "ticket INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL" + hiCol + ")");
    }
  }

  private static void initMerchantSaleTable(Database db, boolean withSerialHi)
      throws SQLException {
    String hiCol = withSerialHi ? ", serial_hi INTEGER" : "";
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE track2_merchant_sale("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, "
              + "was_full INTEGER NOT NULL, serial_lo INTEGER NOT NULL" + hiCol + ")");
    }
  }

  private static void initPendingReidentifyTable(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE pending_reidentify_options("
              + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
              + "candidate_options_json TEXT NOT NULL, baseline_options_json TEXT NOT NULL DEFAULT '', "
              + "locked_indices_json TEXT NOT NULL, protector_item_id TEXT NOT NULL DEFAULT '', "
              + "evaluation_item_id TEXT NOT NULL DEFAULT '', catalyst_item_id TEXT NOT NULL DEFAULT '', "
              + "created_at_ms INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id))");
    }
  }

  private static long insertItem(
      Database db, long characterId, int tab, int slot, long serialLo, long serialHi,
      int itemRowId, String itemId, int stackCount) throws SQLException {
    try (Connection conn = db.open()) {
      boolean hasHi = org.jfzr.economy.TradeModels.columnExists(
          conn, "character_inventory", "item_serial_hi");
      String sql = hasHi
          ? "INSERT INTO character_inventory(character_id,tab,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,stack_count,equipped) "
              + "VALUES (?,?,?,?,?,?,?,?,?,0) RETURNING id"
          : "INSERT INTO character_inventory(character_id,tab,slot_key,slot_index,item_serial,"
              + "item_id,item_row_id,stack_count,equipped) VALUES (?,?,?,?,?,?,?,?,0) RETURNING id";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        int idx = 1;
        ps.setLong(idx++, characterId);
        ps.setInt(idx++, tab);
        ps.setInt(idx++, SlotKey.of(slot));
        ps.setInt(idx++, slot);
        ps.setLong(idx++, serialLo);
        if (hasHi) {
          ps.setLong(idx++, serialHi);
        }
        ps.setString(idx++, itemId);
        ps.setInt(idx++, itemRowId);
        ps.setInt(idx, stackCount);
        try (ResultSet rs = ps.executeQuery()) {
          rs.next();
          return rs.getLong(1);
        }
      }
    }
  }

  private static void seedPendingReidentify(Database db, long characterId, long instanceId)
      throws SQLException {
    exec(db,
        "INSERT INTO pending_reidentify_options(character_id,instance_id,candidate_options_json,"
            + "locked_indices_json,created_at_ms) VALUES (?,?,'[]','[]',1000)",
        characterId, instanceId);
  }

  private static void assertGivenNameCount(
      Connection conn, long characterId, long serial, long expected, String label)
      throws SQLException {
    long actual = scalar(conn,
        "SELECT count(*) FROM p12_equipment_given_name WHERE character_id = ? AND item_serial = ?",
        characterId, serial);
    check(actual == expected, label + " 预期=" + expected + " 实际=" + actual);
  }

  private static void assertPendingCount(
      Connection conn, long characterId, long instanceId, long expected, String label)
      throws SQLException {
    long actual = scalar(conn,
        "SELECT count(*) FROM pending_reidentify_options WHERE character_id = ? AND instance_id = ?",
        characterId, instanceId);
    check(actual == expected, label + " 预期=" + expected + " 实际=" + actual);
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
    for (String name : List.of("l131-given.db", "l131-given.db-wal", "l131-given.db-shm")) {
      Files.deleteIfExists(dir.resolve(name));
    }
    Files.deleteIfExists(dir);
  }
}
