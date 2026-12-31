// 【模块职责】验证仓库存仓与取仓往返中的装备刻名保真、绑定态隔离与 64 位序列号拼接。
// 【上游入口与下游输出】直接调用 BankService，在独立临时 SQLite 库中核对 character_inventory、p8_bank_item_ext_attr 与 p12_equipment_given_name。
// 【线程模型与不变量】每个用例使用独立临时库；原刻名在存仓清理、取仓按新序列号恢复，禁止跨物品串读或污染对照装备。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行本类，确保全部 5 类刻名与序列号场景通过。
package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.protocol.InventoryItemBusiness;

public final class BankGivenNameSerialRegression {
  private static final long CHAR_A = 101L;

  private BankGivenNameSerialRegression() {}

  public static void main(String[] args) throws Exception {
    verifyGivenNameRoundTripAnd64BitSerial();
    verifyGivenNameWithoutSerialHiColumn();
    System.out.println("BANK_GIVEN_NAME_SERIAL_REGRESSION PASS");
  }

  private static void verifyGivenNameRoundTripAnd64BitSerial() throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-given-name-64bit-");
    Path dbPath = tmpDir.resolve("bank-given-name.db");
    try (Database db = openSoloDb(dbPath)) {
      setupSchema(db, true);
      long hiSerial = (3L << 32) | 0x8000002AL;
      seedFixtures(db, hiSerial);
      var bank = new BankService(db);

      // 1. is_bound=0 named equipment round-trip
      assertGivenNameRoundTrip(db, bank, 1, 0, 11, 9001L, "未绑刻名剑", "unbound");

      // 2. is_bound=1 named equipment round-trip with item_serial=1 decoy present
      assertGivenNameRoundTrip(db, bank, 2, 1, 12, 9002L, "已绑刻名剑", "bound");
      require("一号对照装备".equals(readGivenName(db, CHAR_A, 1L)), "decoy serial=1 altered after bound");

      // 3. is_bound=1 unnamed equipment must not cross-read decoy item_serial=1
      bank.putItem(CHAR_A, 0, 3, 1, 0, 0, 2);
      require(countRows(db, "p8_bank_item_ext_attr") == 0, "unnamed bound copied decoy given_name");
      var wdUnnamed = bank.takeItem(CHAR_A, 0, 0, 2, 1, 0, 13);
      long unnamedSerial = readFullSerial(db, CHAR_A, wdUnnamed.bagAfter().id());
      require(readGivenName(db, CHAR_A, unnamedSerial) == null, "unnamed bound got given_name");
      require("一号对照装备".equals(readGivenName(db, CHAR_A, 1L)), "decoy serial=1 altered");

      // 4. Non-zero item_serial_hi + low32 sign bit set (64-bit unsigned assembly)
      assertGivenNameRoundTrip(db, bank, 4, 3, 14, hiSerial, "高位六十四刻名", "hi64");

      // 5. item_serial=0 still skips given_name lookup and deletion
      bank.putItem(CHAR_A, 0, 5, 1, 0, 0, 4);
      require(countRows(db, "p8_bank_item_ext_attr") == 0, "serial=0 should skip given_name snapshot");
      require("零号哨兵".equals(readGivenName(db, CHAR_A, 0L)), "serial=0 sentinel should remain");
      var wdZero = bank.takeItem(CHAR_A, 0, 0, 4, 1, 0, 15);
      long zeroWdSerial = readFullSerial(db, CHAR_A, wdZero.bagAfter().id());
      require(readGivenName(db, CHAR_A, zeroWdSerial) == null, "serial=0 item unexpectedly got given_name");
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void verifyGivenNameWithoutSerialHiColumn() throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-given-name-no-hi-");
    Path dbPath = tmpDir.resolve("bank-no-hi.db");
    try (Database db = openSoloDb(dbPath)) {
      setupSchema(db, false);
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'no_hi_test','')");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
                + "VALUES(101,10,0,'Alpha',1,70,50000)");
        st.execute(
            "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab) "
                + "VALUES(6,'Eq_Boe_Blade','BIND_ON_EQUIP','EQUIPMENT_TAB')");
        st.execute(
            "INSERT INTO character_inventory(id,character_id,item_serial,item_row_id,item_id,tab,"
                + "slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice,"
                + "expire_time,is_bound) VALUES "
                + "(3101,101,-1,6,'Eq_Boe_Blade',0,1,1,0,0,'EPIC',100.0,'',NULL,0)");
        st.execute(
            "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
                + "VALUES(101,4294967295,'无高位列刻名',1700000200)");
      }
      var bank = new BankService(db);
      bank.putItem(CHAR_A, 0, 1, 1, 0, 0, 0);
      require(countRows(db, "p8_bank_item_ext_attr") == 1, "no-hi schema missed unsigned low32 snapshot");
      require(readGivenName(db, CHAR_A, 4294967295L) == null, "no-hi debitBag did not clean old given_name");
      var wd = bank.takeItem(CHAR_A, 0, 0, 0, 1, 0, 2);
      require(wd.bagAfter() != null && wd.bankAfter() == null, "no-hi withdraw failed");
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void assertGivenNameRoundTrip(
      Database db,
      BankService bank,
      int bagSlot,
      int bankSlot,
      int returnSlot,
      long oldSerial,
      String expectedName,
      String label)
      throws Exception {
    bank.putItem(CHAR_A, 0, bagSlot, 1, 0, 0, bankSlot);
    require(countRows(db, "p8_bank_item_ext_attr") == 1, label + ": expected 1 ext attr snapshot");
    require(readGivenName(db, CHAR_A, oldSerial) == null, label + ": old given_name not cleaned");
    var wd = bank.takeItem(CHAR_A, 0, 0, bankSlot, 1, 0, returnSlot);
    long newSerial = readFullSerial(db, CHAR_A, wd.bagAfter().id());
    require(newSerial > 0L && newSerial != oldSerial, label + ": expected fresh serial");
    require(expectedName.equals(readGivenName(db, CHAR_A, newSerial)), label + ": given_name mismatch");
    require(countRows(db, "p8_bank_item_ext_attr") == 0, label + ": bank ext attr not cleared");
  }

  private static Database openSoloDb(Path dbPath) {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    var db = new Database(dbPath.toString(), SoloBalance.from(props));
    InventoryItemBusiness.bind(db, new EquipmentDao(db));
    return db;
  }

  private static void setupSchema(Database db, boolean withSerialHi) throws Exception {
    db.applySchema();
    String serialCols =
        withSerialHi
            ? "slot_key INTEGER NOT NULL DEFAULT 0, item_serial INTEGER NOT NULL DEFAULT 0, "
                + "item_serial_hi INTEGER DEFAULT 0,"
            : "item_serial INTEGER NOT NULL DEFAULT 0,";
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + serialCols
              + "slot_index INTEGER NOT NULL, item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL,"
              + "grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100,"
              + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0, option_choice TEXT DEFAULT '',"
              + "expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0,"
              + "is_bound INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo ("
              + "row_id INTEGER NOT NULL, Id TEXT NOT NULL, BindType TEXT NOT NULL,"
              + "InventoryTab TEXT NOT NULL, ItemLevel INTEGER DEFAULT 1,"
              + "EquipInfo_EquipPart TEXT DEFAULT 'NONE', src_file TEXT DEFAULT '',"
              + "EquipInfo_Status_key TEXT DEFAULT '', EquipInfo_Status_value TEXT DEFAULT '',"
              + "EquipInfo_MaxDurability TEXT DEFAULT '100', PRIMARY KEY (row_id, Id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_detail ("
              + "equip_id INTEGER PRIMARY KEY, item_def_id TEXT, item_level INTEGER, grade TEXT,"
              + "equip_category TEXT, equip_part TEXT, base_status_id TEXT, attack_power REAL,"
              + "src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status ("
              + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL,"
              + "value REAL NOT NULL, source TEXT NOT NULL DEFAULT '',"
              + "PRIMARY KEY(instance_id, kind, status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_equipment_given_name ("
              + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
              + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL,"
              + "PRIMARY KEY (character_id, item_serial))");
    }
  }

  private static void seedFixtures(Database db, long hiSerial) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'given_name_test','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(101,10,0,'Alpha',1,70,50000)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab) "
              + "VALUES(6,'Eq_Boe_Blade','BIND_ON_EQUIP','EQUIPMENT_TAB')");
      st.execute(
          """
          INSERT INTO character_inventory(id,character_id,item_serial,item_serial_hi,item_row_id,
              item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,
              option_choice,expire_time,is_bound) VALUES
            (3000,101,1,0,6,'Eq_Boe_Blade',0,0,1,0,0,'EPIC',100.0,'',NULL,0),
            (3001,101,9001,0,6,'Eq_Boe_Blade',0,1,1,0,0,'EPIC',100.0,'',NULL,0),
            (3002,101,9002,0,6,'Eq_Boe_Blade',0,2,1,0,0,'EPIC',100.0,'',NULL,1),
            (3003,101,9003,0,6,'Eq_Boe_Blade',0,3,1,0,0,'EPIC',100.0,'',NULL,1),
            (3004,101,-2147483606,3,6,'Eq_Boe_Blade',0,4,1,0,0,'EPIC',100.0,'',NULL,0),
            (3005,101,0,0,6,'Eq_Boe_Blade',0,5,1,0,0,'EPIC',100.0,'',NULL,0)
          """);
      st.execute(
          "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) VALUES "
              + "(101,1,'一号对照装备',1700000100),"
              + "(101,9001,'未绑刻名剑',1700000101),"
              + "(101,9002,'已绑刻名剑',1700000102),"
              + "(101," + hiSerial + ",'高位六十四刻名',1700000103),"
              + "(101,0,'零号哨兵',1700000104)");
    }
  }

  private static String readGivenName(Database db, long charId, long serial) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT given_name FROM p12_equipment_given_name WHERE character_id=? AND item_serial=?")) {
      ps.setLong(1, charId);
      ps.setLong(2, serial);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static long readFullSerial(Database db, long charId, long instanceId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT ((COALESCE(item_serial_hi,0) << 32) | (COALESCE(item_serial,0) & 4294967295)) "
                + "FROM character_inventory WHERE id=? AND character_id=?")) {
      ps.setLong(1, instanceId);
      ps.setLong(2, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int countRows(Database db, String table) throws SQLException {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rows = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
      return rows.next() ? rows.getInt(1) : 0;
    }
  }

  private static void deleteTempDb(Path tmpDir, Path dbPath) throws Exception {
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(tmpDir);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
