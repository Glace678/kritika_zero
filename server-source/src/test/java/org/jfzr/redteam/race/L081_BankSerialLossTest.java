/* 【模块职责】复现 L081 存仓 readBagSlot 误读第 13 列导致 p12_equipment_given_name 丢失缺陷并验证防御胶囊与取仓还原。
 * 【上游入口与下游输出】独立运行于临时 SQLite 库，驱动 BankService 与 L081_BankDepositExtAttrGuard 验证基线漏洞、拦截回滚、修复闭环与边界兼容。
 * 【线程模型与不变量】每个用例使用隔离临时库并在结束清理；未迁移必抛 IllegalStateException 回滚，正确迁移后取仓铭刻 100% 还原。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更存仓扩展属性校验逻辑后，编译并运行本类 main 方法复验全部 6 个场景。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.economy.BankService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.redteam.guards.L081_BankDepositExtAttrGuard;

public final class L081_BankSerialLossTest {
  private static final long CHAR_ID = 7001L;
  private static final long TRUE_SERIAL = 987654321L;
  private static final String GIVEN_NAME = "Excalibur+15";
  private static final long UPDATED_AT = 1735689600000L;

  private L081_BankSerialLossTest() {}

  public static void main(String[] args) throws Exception {
    scenario1_baselineReproducesSerialLoss(0);
    scenario1_baselineReproducesSerialLoss(1);
    scenario2_guardBlocksUnmigratedDepositAndRollsBack(0, false);
    scenario2_guardBlocksUnmigratedDepositAndRollsBack(1, false);
    scenario2_guardBlocksUnmigratedDepositAndRollsBack(1, true);
    scenario3_fixedSerialRoundtripPreservesGivenName();
    scenario4_normalItemAndZeroSerialControlPass();
    scenario5_legacySchemaCompatibilityPass();
    System.out.println(
        "PASS L081_BankSerialLossTest: baseline(beforeGiven=1,bankExtRows=0,afterGiven=0)"
            + " guardRollback(isBound=0,isBound=1,decoyCollision=OK)"
            + " fixedRoundtrip(bankExtRows=1,afterGiven=0,restoredName=Excalibur+15)"
            + " controls(normalItem=OK,zeroSerial=OK,legacySchema=OK)");
  }

  private static void scenario1_baselineReproducesSerialLoss(int isBound) throws Exception {
    withTempDb("l081-bank-baseline-" + isBound + "-", true, true, (db, bank) -> {
      seedWeaponWithGivenName(db, 1001L, TRUE_SERIAL, isBound, GIVEN_NAME);
      int beforeGiven = countGivenName(db, CHAR_ID, TRUE_SERIAL);
      check(beforeGiven == 1, "beforeGiven must be 1 for is_bound=" + isBound);

      var result = bank.putItem(CHAR_ID, 0, 0, 1, 0, 0, 0);
      long bankItemId = result.bankAfter().id();
      int bankExtRows = countBankGivenNameRows(db, bankItemId);
      int afterGiven = countGivenName(db, CHAR_ID, TRUE_SERIAL);

      check(
          bankExtRows == 0,
          "Baseline must miss p12_equipment_given_name migration (is_bound=" + isBound + ")");
      check(
          afterGiven == 0,
          "Baseline debitBag must delete original p12_equipment_given_name (is_bound="
              + isBound
              + ")");
    });
  }

  private static void scenario2_guardBlocksUnmigratedDepositAndRollsBack(
      int isBound, boolean withDecoySerialOne) throws Exception {
    withTempDb("l081-bank-guard-" + isBound + "-" + withDecoySerialOne + "-", true, true, (db, bank) -> {
      bank.initialize(CHAR_ID, 0);
      seedWeaponWithGivenName(db, 2001L, TRUE_SERIAL, isBound, GIVEN_NAME);
      if (withDecoySerialOne) {
        insertGivenName(db, CHAR_ID, 1L, "DecoySerialOne", UPDATED_AT);
      }

      boolean blocked = false;
      try (Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        long bankItemId = insertBankWeaponRow(conn, CHAR_ID, 0, 0, 0, isBound);
        if (withDecoySerialOne) {
          insertBankExtGivenName(conn, bankItemId, "DecoySerialOne", UPDATED_AT);
        }
        long resolvedSerial =
            L081_BankDepositExtAttrGuard.resolveTrueItemSerial(conn, CHAR_ID, 2001L);
        check(
            resolvedSerial == TRUE_SERIAL,
            "resolveTrueItemSerial must return 987654321, got " + resolvedSerial);
        L081_BankDepositExtAttrGuard.assertExtAttrsMigrated(
            conn, CHAR_ID, 2001L, resolvedSerial, bankItemId);
        tx.commit();
      } catch (IllegalStateException expected) {
        blocked = true;
      }

      check(
          blocked,
          "Guard must throw IllegalStateException for is_bound="
              + isBound
              + ", decoy="
              + withDecoySerialOne);
      check(
          countGivenName(db, CHAR_ID, TRUE_SERIAL) == 1,
          "Transaction rollback must preserve p12_equipment_given_name");
      check(
          queryInt(db, "SELECT COUNT(*) FROM character_inventory WHERE id=2001") == 1,
          "Transaction rollback must preserve bag item row");
      check(
          queryInt(db, "SELECT COUNT(*) FROM p8_bank_item") == 0,
          "Transaction rollback must leave 0 rows in p8_bank_item");
    });
  }

  private static void scenario3_fixedSerialRoundtripPreservesGivenName() throws Exception {
    withTempDb("l081-bank-fixed-", true, true, (db, bank) -> {
      bank.initialize(CHAR_ID, 0);
      seedWeaponWithGivenName(db, 3001L, TRUE_SERIAL, 0, GIVEN_NAME);

      long bankItemId;
      try (Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        long trueSerial =
            L081_BankDepositExtAttrGuard.resolveTrueItemSerial(conn, CHAR_ID, 3001L);
        check(trueSerial == TRUE_SERIAL, "Expected trueSerial=987654321");

        bankItemId = insertBankWeaponRow(conn, CHAR_ID, 0, 0, 0, 0);
        insertBankExtGivenName(conn, bankItemId, GIVEN_NAME, UPDATED_AT);
        L081_BankDepositExtAttrGuard.assertExtAttrsMigrated(
            conn, CHAR_ID, 3001L, trueSerial, bankItemId);

        execInTx(conn, "DELETE FROM character_inventory WHERE id=3001 AND character_id=" + CHAR_ID);
        execInTx(
            conn,
            "DELETE FROM p12_equipment_given_name WHERE character_id="
                + CHAR_ID
                + " AND item_serial="
                + trueSerial);
        tx.commit();
      }

      check(countBankGivenNameRows(db, bankItemId) == 1, "Fixed deposit must leave bankExtRows=1");
      check(
          countGivenName(db, CHAR_ID, TRUE_SERIAL) == 0,
          "Fixed deposit must clean original bag p12_equipment_given_name (afterGiven=0)");

      // Withdraw via real BankService.takeItem and confirm given_name is restored to the new serial.
      var withdrawn = bank.takeItem(CHAR_ID, 0, 0, 0, 1, 0, 2);
      long newInventoryId = withdrawn.bagAfter().id();
      long newSerial = queryLong(db, "SELECT item_serial FROM character_inventory WHERE id=" + newInventoryId);
      check(newSerial > 0L, "Withdrawn weapon must receive a positive item_serial");
      String restoredName = queryString(
          db,
          "SELECT given_name FROM p12_equipment_given_name WHERE character_id="
              + CHAR_ID
              + " AND item_serial="
              + newSerial);
      check(
          GIVEN_NAME.equals(restoredName),
          "Withdrawn weapon given_name must be restored as Excalibur+15, got: " + restoredName);
    });
  }

  private static void scenario4_normalItemAndZeroSerialControlPass() throws Exception {
    withTempDb("l081-bank-control-", true, true, (db, bank) -> {
      bank.initialize(CHAR_ID, 0);
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_serial_hi,"
              + "slot_index,item_id,item_row_id,grade,durability,stack_count,equipped,"
              + "enhance_level,option_choice,expire_time,tab,is_bound) VALUES"
              + "(4001,7001,0,555555,0,0,'Eq_Boe_Sword',2,'EPIC',100.0,1,0,0,'',NULL,0,0),"
              + "(4002,7001,1,0,0,1,'Mat_Tradable',1,'COMMON',0.0,10,0,0,'',NULL,3,0)");

      try (Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        long eqSerial = L081_BankDepositExtAttrGuard.resolveTrueItemSerial(conn, CHAR_ID, 4001L);
        check(eqSerial == 555555L, "Normal equipment serial mismatch");
        L081_BankDepositExtAttrGuard.assertExtAttrsMigrated(conn, CHAR_ID, 4001L, eqSerial, 99L);

        long matSerial = L081_BankDepositExtAttrGuard.resolveTrueItemSerial(conn, CHAR_ID, 4002L);
        check(matSerial == 0L, "Stackable consumable serial should be 0");
        L081_BankDepositExtAttrGuard.assertExtAttrsMigrated(conn, CHAR_ID, 4002L, matSerial, 100L);
        tx.commit();
      }

      var normalDep = bank.putItem(CHAR_ID, 0, 0, 1, 0, 0, 0);
      var matDep = bank.putItem(CHAR_ID, 3, 1, 5, 0, 0, 1);
      check(normalDep.bankAfter() != null, "Normal equipment deposit should succeed");
      check(matDep.bankAfter() != null && matDep.bankAfter().stackCount() == 5, "Consumable deposit should succeed");
    });
  }

  private static void scenario5_legacySchemaCompatibilityPass() throws Exception {
    withTempDb("l081-bank-legacy-", false, false, (db, bank) -> {
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_index,item_id,item_row_id,"
              + "grade,durability,stack_count,equipped,enhance_level,option_choice,expire_time,"
              + "tab,is_bound) VALUES(5001,7001,0,'Eq_Boe_Sword',2,'EPIC',100.0,1,0,15,'',NULL,0,0)");
      try (Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        long serial = L081_BankDepositExtAttrGuard.resolveTrueItemSerial(conn, CHAR_ID, 5001L);
        check(serial == 0L, "Legacy schema without item_serial must resolve 0L");
        L081_BankDepositExtAttrGuard.assertExtAttrsMigrated(conn, CHAR_ID, 5001L, serial, 0L);
        L081_BankDepositExtAttrGuard.assertExtAttrsMigrated(conn, CHAR_ID, 5001L, TRUE_SERIAL, 0L);
        tx.commit();
      }
    });
  }

  private static void seedWeaponWithGivenName(
      Database db, long invId, long serial, int isBound, String givenName) throws SQLException {
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_serial_hi,"
            + "slot_index,item_id,item_row_id,grade,durability,stack_count,equipped,"
            + "enhance_level,option_choice,expire_time,tab,is_bound) VALUES("
            + invId
            + ","
            + CHAR_ID
            + ",0,"
            + serial
            + ",0,0,'Eq_Boe_Sword',2,'EPIC',100.0,1,0,15,'',NULL,0,"
            + isBound
            + ")");
    insertGivenName(db, CHAR_ID, serial, givenName, UPDATED_AT);
  }

  private static void insertGivenName(
      Database db, long charId, long serial, String name, long updatedAt) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
                    + "VALUES(?,?,?,?)")) {
      ps.setLong(1, charId);
      ps.setLong(2, serial);
      ps.setString(3, name);
      ps.setLong(4, updatedAt);
      ps.executeUpdate();
    }
  }

  private static long insertBankWeaponRow(
      Connection conn, long ownerId, int category, int page, int slot, int isBound)
      throws SQLException {
    String sql =
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice,is_bound) "
            + "VALUES(?,?,?,?,2,'Eq_Boe_Sword',1,15,'EPIC',100.0,'',?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      ps.setInt(3, page);
      ps.setInt(4, slot);
      ps.setInt(5, isBound);
      ps.executeUpdate();
    }
    try (var st = conn.createStatement();
        var rs = st.executeQuery("SELECT last_insert_rowid()")) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void insertBankExtGivenName(
      Connection conn, long bankItemId, String givenName, long updatedAt) throws SQLException {
    String payload = "[\"" + givenName + "\"," + updatedAt + "]";
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO p8_bank_item_ext_attr(bank_item_id,attr_table,row_seq,payload_json) "
                + "VALUES(?,'p12_equipment_given_name',0,?)")) {
      ps.setLong(1, bankItemId);
      ps.setString(2, payload);
      ps.executeUpdate();
    }
  }

  @FunctionalInterface
  private interface DbScenario {
    void run(Database db, BankService bank) throws Exception;
  }

  private static void withTempDb(
      String prefix, boolean withSerialCols, boolean withGivenNameTable, DbScenario scenario)
      throws Exception {
    Path tmpDir = Files.createTempDirectory(prefix);
    Path dbPath = tmpDir.resolve("test.db");
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      db.applySchema();
      setupSchema(db, withSerialCols, withGivenNameTable);
      seedBaseFixtures(db);
      InventoryItemBusiness.bind(db, new EquipmentDao(db));
      scenario.run(db, new BankService(db));
    } finally {
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void setupSchema(Database db, boolean withSerialCols, boolean withGivenNameTable)
      throws SQLException {
    String serialCols =
        withSerialCols
            ? "slot_key INTEGER NOT NULL DEFAULT 0, item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER DEFAULT 0,"
            : "";
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,"
            + serialCols
            + "slot_index INTEGER NOT NULL,"
            + "item_id TEXT NOT NULL,"
            + "item_row_id INTEGER NOT NULL,"
            + "grade TEXT DEFAULT 'LOW',"
            + "durability REAL DEFAULT 100,"
            + "stack_count INTEGER NOT NULL DEFAULT 1,"
            + "equipped INTEGER NOT NULL DEFAULT 0,"
            + "enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "option_choice TEXT DEFAULT '',"
            + "expire_time TEXT,"
            + "tab INTEGER NOT NULL DEFAULT 0,"
            + "is_bound INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo ("
            + "row_id INTEGER NOT NULL, Id TEXT NOT NULL, Grade TEXT DEFAULT 'EPIC', "
            + "BindType TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
            + "MaxStackCount INTEGER NOT NULL DEFAULT 1, ItemLevel INTEGER DEFAULT 70, "
            + "EquipInfo_EquipPart TEXT DEFAULT 'WEAPON', src_file TEXT DEFAULT '', "
            + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, "
            + "EquipInfo_MaxDurability TEXT DEFAULT '100', "
            + "PRIMARY KEY (row_id, Id))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS item_detail("
            + "equip_id INTEGER PRIMARY KEY, item_def_id TEXT, item_level INTEGER, grade TEXT, "
            + "equip_category TEXT, equip_part TEXT, base_status_id TEXT, attack_power REAL, src_file TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
            + "value REAL NOT NULL, source TEXT NOT NULL DEFAULT '', "
            + "PRIMARY KEY(instance_id, kind, status_key))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS equipment_level_status("
            + "level INTEGER NOT NULL, status_key TEXT NOT NULL, factor REAL NOT NULL, "
            + "PRIMARY KEY(level, status_key))");
    if (withGivenNameTable) {
      exec(
          db,
          "CREATE TABLE IF NOT EXISTS p12_equipment_given_name ("
              + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
              + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY (character_id, item_serial))");
    }
  }

  private static void seedBaseFixtures(Database db) throws SQLException {
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(70,'l081_bank_serial','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(7001,70,0,'HeroL081',1,70,50000)");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount) VALUES"
            + "(1,'Mat_Tradable','NONE','MATERIAL_TAB',99),"
            + "(2,'Eq_Boe_Sword','BIND_ON_EQUIP','EQUIPMENT_TAB',1)");
    exec(
        db,
        "INSERT INTO equipment_level_status(level,status_key,factor) VALUES(70,'AttackPower',1.0)");
  }

  private static int countGivenName(Database db, long charId, long serial) throws SQLException {
    return queryInt(
        db,
        "SELECT COUNT(*) FROM p12_equipment_given_name WHERE character_id="
            + charId
            + " AND item_serial="
            + serial);
  }

  private static int countBankGivenNameRows(Database db, long bankItemId) throws SQLException {
    return queryInt(
        db,
        "SELECT COUNT(*) FROM p8_bank_item_ext_attr WHERE bank_item_id="
            + bankItemId
            + " AND attr_table='p12_equipment_given_name'");
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void execInTx(Connection conn, String sql) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int queryInt(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static long queryLong(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static String queryString(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L081_BankSerialLossTest failed: " + message);
    }
  }
}
