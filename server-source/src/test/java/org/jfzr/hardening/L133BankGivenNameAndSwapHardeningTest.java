// 【模块职责】验证银行存取与交换过程中 p12_equipment_given_name 按真实第 14 列 item_serial 保真且无跨装备串扰。
// 【上游入口与下游输出】直接调用 BankService，在独立临时 SQLite 库中校验未绑定/已绑定装备往返、槽位交换、目标槽位合并守卫与老库回退。
// 【线程模型与不变量】每个场景使用独立临时库；存取与交换严格保留各自 given_name 与 is_bound，不得触碰同角色其他 item_serial 命名记录。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行本类，确保全部对抗回归场景通过。
package org.jfzr.hardening;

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
import org.jfzr.protocol.InventoryItemBusiness;

public final class L133BankGivenNameAndSwapHardeningTest {
  private static final long CHAR_ID = 201L;
  private static final long DISTRACTOR_SERIAL = 1L;
  private static final long UNBOUND_SERIAL = 50001L;
  private static final long BOUND_SERIAL = 50002L;
  private static final String DISTRACTOR_NAME = "StolenSerial1Name";
  private static final String UNBOUND_NAME = "UnboundBlade";
  private static final String BOUND_NAME = "BoundRelic";

  private L133BankGivenNameAndSwapHardeningTest() {}

  public static void main(String[] args) throws Exception {
    scenarioUnboundAndBoundRoundTripWithoutCrossTalk();
    scenarioBankSwapPreservesGivenNames();
    scenarioWithdrawMergeRejectsNamedDestinationSlot();
    scenarioLegacySchemaWithoutItemSerialColumn();
    System.out.println("L133_BANK_GIVEN_NAME_AND_SWAP_HARDENING_TEST PASS");
  }

  private static void scenarioUnboundAndBoundRoundTripWithoutCrossTalk() throws Exception {
    withTempDb("l133-given-name-rt-", true, (db, bank) -> {
      seedNamedEquipments(db);
      bank.initialize(CHAR_ID, 0);

      var depUnbound = bank.putItem(CHAR_ID, 0, 0, 1, 0, 0, 0);
      var depBound = bank.putItem(CHAR_ID, 0, 1, 1, 0, 0, 1);

      require(depUnbound.bankAfter().isBound() == 0, "unbound deposit is_bound mismatch");
      require(depBound.bankAfter().isBound() == 1, "bound deposit is_bound mismatch");
      assertBankGivenName(db, depUnbound.bankAfter().id(), UNBOUND_NAME);
      assertBankGivenName(db, depBound.bankAfter().id(), BOUND_NAME);
      require(readGivenName(db, CHAR_ID, UNBOUND_SERIAL) == null, "unbound source given_name not cleaned");
      require(readGivenName(db, CHAR_ID, BOUND_SERIAL) == null, "bound source given_name not cleaned");
      require(DISTRACTOR_NAME.equals(readGivenName(db, CHAR_ID, DISTRACTOR_SERIAL)),
          "distractor serial=1 given_name modified on deposit");

      var wdUnbound = bank.takeItem(CHAR_ID, 0, 0, 0, 1, 0, 10);
      var wdBound = bank.takeItem(CHAR_ID, 0, 0, 1, 1, 0, 11);

      long newUnboundSerial = readItemSerial(db, wdUnbound.bagAfter().id());
      long newBoundSerial = readItemSerial(db, wdBound.bagAfter().id());
      require(newUnboundSerial > 0 && newBoundSerial > 0, "withdrawn serial not allocated");
      require(readIsBound(db, wdUnbound.bagAfter().id()) == 0, "withdrawn unbound is_bound mismatch");
      require(readIsBound(db, wdBound.bagAfter().id()) == 1, "withdrawn bound is_bound mismatch");
      require(UNBOUND_NAME.equals(readGivenName(db, CHAR_ID, newUnboundSerial)),
          "withdrawn unbound given_name lost or corrupted");
      require(BOUND_NAME.equals(readGivenName(db, CHAR_ID, newBoundSerial)),
          "withdrawn bound given_name lost or corrupted");
      require(DISTRACTOR_NAME.equals(readGivenName(db, CHAR_ID, DISTRACTOR_SERIAL)),
          "distractor serial=1 given_name modified on withdraw");
    });
  }

  private static void scenarioBankSwapPreservesGivenNames() throws Exception {
    withTempDb("l133-given-name-swap-", true, (db, bank) -> {
      seedNamedEquipments(db);
      bank.initialize(CHAR_ID, 0);

      bank.putItem(CHAR_ID, 0, 0, 1, 0, 0, 0);
      bank.putItem(CHAR_ID, 0, 1, 1, 0, 0, 1);

      var swapped = bank.moveItem(CHAR_ID, 0, 0, 0, 1, 0, 0, 1);
      require(swapped.fromAfter().isBound() == 1, "swapped slot 0 should hold bound item");
      require(swapped.toAfter().isBound() == 0, "swapped slot 1 should hold unbound item");
      assertBankGivenName(db, swapped.fromAfter().id(), BOUND_NAME);
      assertBankGivenName(db, swapped.toAfter().id(), UNBOUND_NAME);

      var wdFrom0 = bank.takeItem(CHAR_ID, 0, 0, 0, 1, 0, 12);
      var wdFrom1 = bank.takeItem(CHAR_ID, 0, 0, 1, 1, 0, 13);
      require(BOUND_NAME.equals(readGivenName(db, CHAR_ID, readItemSerial(db, wdFrom0.bagAfter().id()))),
          "swapped slot 0 withdrawn given_name mismatch");
      require(UNBOUND_NAME.equals(readGivenName(db, CHAR_ID, readItemSerial(db, wdFrom1.bagAfter().id()))),
          "swapped slot 1 withdrawn given_name mismatch");
      require(DISTRACTOR_NAME.equals(readGivenName(db, CHAR_ID, DISTRACTOR_SERIAL)),
          "distractor serial=1 given_name modified during swap");
    });
  }

  private static void scenarioWithdrawMergeRejectsNamedDestinationSlot() throws Exception {
    withTempDb("l133-given-name-merge-", true, (db, bank) -> {
      exec(
          db,
          """
          INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_serial_hi,
              item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,
              durability,option_choice,expire_time,is_bound) VALUES
            (4101,201,100,60001,0,1,'Mat_Tradable',3,0,2,0,0,'COMMON',0,'',NULL,0),
            (4102,201,101,60002,0,1,'Mat_Tradable',3,1,3,0,0,'COMMON',0,'',NULL,0)
          """);
      exec(
          db,
          "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
              + "VALUES(201,60002,'NamedStackTarget',1700000000)");
      bank.initialize(CHAR_ID, 0);
      bank.putItem(CHAR_ID, 3, 0, 2, 0, 0, 0);

      expectReject(
          () -> bank.takeItem(CHAR_ID, 0, 0, 0, 2, 3, 1),
          "withdraw merged onto unbound bag slot carrying p12_equipment_given_name");
      require("NamedStackTarget".equals(readGivenName(db, CHAR_ID, 60002L)),
          "target slot given_name altered after rejected merge");
    });
  }

  private static void scenarioLegacySchemaWithoutItemSerialColumn() throws Exception {
    withTempDb("l133-given-name-legacy-", false, (db, bank) -> {
      exec(
          db,
          """
          INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time,is_bound) VALUES
            (4201,201,2,'Eq_Boe_Sword',0,0,1,0,0,'EPIC',100.0,'',NULL,1)
          """);
      exec(
          db,
          "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
              + "VALUES(201,1,'StolenSerial1Name',1700000000)");
      bank.initialize(CHAR_ID, 0);

      var dep = bank.putItem(CHAR_ID, 0, 0, 1, 0, 0, 0);
      require(dep.bankAfter().isBound() == 1, "legacy schema bound flag lost");
      require(readBankGivenNamePayload(db, dep.bankAfter().id()) == null,
          "legacy schema without item_serial must not copy serial=1 given_name");
      var wd = bank.takeItem(CHAR_ID, 0, 0, 0, 1, 0, 5);
      require(readIsBound(db, wd.bagAfter().id()) == 1, "legacy schema withdraw bound flag lost");
      require(DISTRACTOR_NAME.equals(readGivenName(db, CHAR_ID, DISTRACTOR_SERIAL)),
          "legacy schema touched distractor serial=1 given_name");
    });
  }

  private static void seedNamedEquipments(Database db) throws SQLException {
    exec(
        db,
        """
        INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_serial_hi,
            item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,
            durability,option_choice,expire_time,is_bound) VALUES
          (4001,201,10,50001,0,2,'Eq_Boe_Sword',0,0,1,0,3,'EPIC',100.0,'',NULL,0),
          (4002,201,11,50002,0,2,'Eq_Boe_Sword',0,1,1,0,5,'EPIC',95.0,'',NULL,1),
          (4003,201,12,1,0,2,'Eq_Boe_Sword',0,2,1,0,0,'EPIC',100.0,'',NULL,1)
        """);
    exec(
        db,
        """
        INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) VALUES
          (201,1,'StolenSerial1Name',1700000001),
          (201,50001,'UnboundBlade',1700000002),
          (201,50002,'BoundRelic',1700000003)
        """);
  }

  @FunctionalInterface
  private interface DbScenario {
    void run(Database db, BankService bank) throws Exception;
  }

  private static void withTempDb(String prefix, boolean withSerialCols, DbScenario scenario)
      throws Exception {
    Path tmpDir = Files.createTempDirectory(prefix);
    Path dbPath = tmpDir.resolve("test.db");
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      db.applySchema();
      setupSchema(db, withSerialCols);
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

  private static void setupSchema(Database db, boolean withSerialCols) throws SQLException {
    setupInventoryTable(db, withSerialCols);
    setupAuxTables(db);
  }

  private static void setupInventoryTable(Database db, boolean withSerialCols) throws SQLException {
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
  }

  private static void setupAuxTables(Database db) throws SQLException {
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS ItemInfo (
            row_id INTEGER NOT NULL,
            Id TEXT NOT NULL,
            Grade TEXT DEFAULT 'LOW',
            BindType TEXT NOT NULL,
            InventoryTab TEXT NOT NULL,
            MaxStackCount INTEGER NOT NULL DEFAULT 1,
            ItemLevel INTEGER DEFAULT 1,
            EquipInfo_EquipPart TEXT DEFAULT 'NONE',
            src_file TEXT DEFAULT '',
            EquipInfo_Status_key TEXT DEFAULT '',
            EquipInfo_Status_value TEXT DEFAULT '',
            EquipInfo_MaxDurability TEXT DEFAULT '100',
            PRIMARY KEY (row_id, Id)
        )
        """);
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
        "CREATE TABLE IF NOT EXISTS p12_equipment_given_name("
            + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
            + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL, "
            + "PRIMARY KEY (character_id, item_serial))");
  }

  private static void seedBaseFixtures(Database db) throws SQLException {
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(20,'l133_given_name','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(201,20,0,'CharA',1,70,50000)");
    exec(
        db,
        """
        INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount) VALUES
          (1,'Mat_Tradable','NONE','MATERIAL_TAB',99),
          (2,'Eq_Boe_Sword','BIND_ON_EQUIP','EQUIPMENT_TAB',1)
        """);
  }

  private static void assertBankGivenName(Database db, long bankItemId, String expectedName)
      throws SQLException {
    String payload = readBankGivenNamePayload(db, bankItemId);
    require(payload != null && payload.contains("\"" + expectedName + "\""),
        "bank_item_id=" + bankItemId + " expected given_name " + expectedName + ", got " + payload);
  }

  private static String readBankGivenNamePayload(Database db, long bankItemId) throws SQLException {
    String sql =
        "SELECT payload_json FROM p8_bank_item_ext_attr "
            + "WHERE bank_item_id=? AND attr_table='p12_equipment_given_name' AND row_seq=0";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, bankItemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static String readGivenName(Database db, long characterId, long itemSerial)
      throws SQLException {
    String sql =
        "SELECT given_name FROM p12_equipment_given_name WHERE character_id=? AND item_serial=?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, itemSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static long readItemSerial(Database db, long invId) throws SQLException {
    String sql = "SELECT item_serial FROM character_inventory WHERE id=?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, invId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "inventory row missing: " + invId);
        return rs.getLong(1);
      }
    }
  }

  private static int readIsBound(Database db, long invId) throws SQLException {
    String sql = "SELECT is_bound FROM character_inventory WHERE id=?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, invId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "inventory row missing: " + invId);
        return rs.getInt(1);
      }
    }
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectReject(ThrowingAction action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
