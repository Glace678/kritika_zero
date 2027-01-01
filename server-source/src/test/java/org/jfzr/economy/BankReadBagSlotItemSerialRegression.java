// 【模块职责】验证 BankItemTransfers.readBagSlot 正确读取第 14 列 item_serial 与第 13 列 is_bound。
// 【上游入口与下游输出】直接调用 BankService.putItem/takeItem，在独立临时 SQLite 库中核对刻名快照与防合堆拦截。
// 【线程模型与不变量】每场景使用独立临时库并绑定 InventoryItemBusiness；刻名随装备存取保真且不跨序列号串用。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 build.py 后编译并执行本类，确保 4 组回归场景全部通过。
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

public final class BankReadBagSlotItemSerialRegression {
  private static final long CHAR_ID = 101L;
  private static final int PERSONAL_BANK = 0;

  private BankReadBagSlotItemSerialRegression() {}

  public static void main(String[] args) throws Exception {
    verifyGivenNameRoundTripAndIsBoundPreserved();
    verifyBoundItemDoesNotMatchSerialOneGivenName();
    verifyWithdrawRejectsMergeOntoGivenNamedBagSlot();
    verifyLegacyDbWithoutSerialAndIsBoundColumns();
    System.out.println("BANK_READ_BAG_SLOT_ITEM_SERIAL_REGRESSION PASS");
  }

  private static void verifyGivenNameRoundTripAndIsBoundPreserved() throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-serial-roundtrip-");
    Path dbPath = tmpDir.resolve("roundtrip.db");
    try (Database db = openDb(dbPath)) {
      setupFullSchema(db);
      seedBaseAccountAndItems(db);
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_row_id,item_id,tab,stack_count,equipped,enhance_level,"
              + "grade,durability,option_choice,expire_time,is_bound) VALUES "
              + "(2001,101,1,1,9001,0,6,'Eq_Sword_Named',0,1,0,0,'EPIC',95.0,'',NULL,0),"
              + "(2002,101,2,2,9002,0,6,'Eq_Sword_Named',0,1,0,0,'EPIC',90.0,'',NULL,1)");
      exec(
          db,
          "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
              + "VALUES(101,9001,'Excalibur',1700000001),(101,9002,'BoundBlade',1700000002)");
      var bank = new BankService(db);

      assertGivenNameRoundTrip(db, bank, 1, 9001L, 0, 0, 10, "Excalibur");
      assertGivenNameRoundTrip(db, bank, 2, 9002L, 1, 1, 11, "BoundBlade");
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void assertGivenNameRoundTrip(
      Database db,
      BankService bank,
      int bagSlot,
      long oldSerial,
      int expectedBound,
      int bankSlot,
      int withdrawSlot,
      String expectedName)
      throws Exception {
    var dep = bank.putItem(CHAR_ID, 0, bagSlot, 1, PERSONAL_BANK, 0, bankSlot);
    require(dep.bankAfter().isBound() == expectedBound, "存入后 is_bound 状态丢失");
    require(
        countExtAttrs(db, dep.bankAfter().id(), "p12_equipment_given_name") == 1,
        "存入后 p8_bank_item_ext_attr 缺少刻名快照");
    require(
        readGivenName(db, CHAR_ID, oldSerial) == null,
        "存入后原背包 item_serial 的刻名记录未清理");

    var wd = bank.takeItem(CHAR_ID, PERSONAL_BANK, 0, bankSlot, 1, 0, withdrawSlot);
    long newSerial = readInventorySerial(db, wd.bagAfter().id());
    require(newSerial > 0L && newSerial != oldSerial, "取回后应分配新的正 item_serial");
    require(readInventoryIsBound(db, wd.bagAfter().id()) == expectedBound, "取回后 is_bound 不一致");
    require(
        expectedName.equals(readGivenName(db, CHAR_ID, newSerial)),
        "取回后未按新 item_serial 完整恢复原刻名");
    require(
        countExtAttrs(db, dep.bankAfter().id(), "p12_equipment_given_name") == 0,
        "取回后仓库刻名快照未随行级联删除");
  }

  private static void verifyBoundItemDoesNotMatchSerialOneGivenName() throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-serial-bound-isolation-");
    Path dbPath = tmpDir.resolve("bound-isolation.db");
    try (Database db = openDb(dbPath)) {
      setupFullSchema(db);
      seedBaseAccountAndItems(db);
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_row_id,item_id,tab,stack_count,equipped,enhance_level,"
              + "grade,durability,option_choice,expire_time,is_bound) VALUES "
              + "(3001,101,1,1,1,0,6,'Eq_Sword_Named',0,1,0,0,'EPIC',100.0,'',NULL,0),"
              + "(3002,101,2,2,9020,0,6,'Eq_Sword_Named',0,1,0,0,'EPIC',100.0,'',NULL,1)");
      exec(
          db,
          "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
              + "VALUES(101,1,'OtherWeaponSerialOne',1700000010)");
      var bank = new BankService(db);

      var dep = bank.putItem(CHAR_ID, 0, 2, 1, PERSONAL_BANK, 0, 0);
      require(dep.bankAfter().isBound() == 1, "is_bound=1 装备存入后应保留绑定标记");
      require(
          countRows(db, "p8_bank_item_ext_attr") == 0,
          "is_bound=1 无刻名装备误匹配了 item_serial=1 的刻名");
      require(
          "OtherWeaponSerialOne".equals(readGivenName(db, CHAR_ID, 1L)),
          "item_serial=1 的原刻名记录不应受到影响");

      var wd = bank.takeItem(CHAR_ID, PERSONAL_BANK, 0, 0, 1, 0, 5);
      long newSerial = readInventorySerial(db, wd.bagAfter().id());
      require(readInventoryIsBound(db, wd.bagAfter().id()) == 1, "取回后应保留 is_bound=1");
      require(readGivenName(db, CHAR_ID, newSerial) == null, "无刻名装备取回后不应凭空出现刻名");
      require(
          "OtherWeaponSerialOne".equals(readGivenName(db, CHAR_ID, 1L)),
          "取回后 item_serial=1 的他人刻名仍应完整保留");
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void verifyWithdrawRejectsMergeOntoGivenNamedBagSlot() throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-serial-merge-guard-");
    Path dbPath = tmpDir.resolve("merge-guard.db");
    try (Database db = openDb(dbPath)) {
      setupFullSchema(db);
      seedBaseAccountAndItems(db);
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_row_id,item_id,tab,stack_count,equipped,enhance_level,"
              + "grade,durability,option_choice,expire_time,is_bound) VALUES "
              + "(4001,101,1,1,9030,0,7,'Mat_Stackable',3,5,0,0,'COMMON',0,'',NULL,0),"
              + "(4002,101,2,2,9031,0,7,'Mat_Stackable',3,3,0,0,'COMMON',0,'',NULL,0)");
      exec(
          db,
          "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
              + "VALUES(101,9030,'NamedStack',1700000020)");
      var bank = new BankService(db);

      bank.putItem(CHAR_ID, 3, 2, 3, PERSONAL_BANK, 0, 0);
      expectReject(
          () -> bank.takeItem(CHAR_ID, PERSONAL_BANK, 0, 0, 3, 3, 1),
          "仓库普通堆叠物向带刻名背包槽位合堆必须被拒绝");
      require(readStackCount(db, 4001L) == 5, "合堆被拒后目标背包堆叠数量不应变化");
      require(countRows(db, "p8_bank_item") == 1, "合堆被拒后仓库物品不应被扣除");
      require(
          "NamedStack".equals(readGivenName(db, CHAR_ID, 9030L)),
          "合堆被拒后目标槽刻名应完整保留");
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void verifyLegacyDbWithoutSerialAndIsBoundColumns() throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-serial-legacy-");
    Path dbPath = tmpDir.resolve("legacy.db");
    try (Database db = openDb(dbPath)) {
      setupLegacySchemaWithoutSerialAndIsBound(db);
      seedBaseAccountAndItems(db);
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_index,item_row_id,item_id,tab,"
              + "stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time) "
              + "VALUES(5001,101,1,6,'Eq_Sword_Named',0,1,0,0,'EPIC',100.0,'',NULL)");
      var bank = new BankService(db);

      var dep = bank.putItem(CHAR_ID, 0, 1, 1, PERSONAL_BANK, 0, 0);
      require(dep.bagAfter() == null && dep.bankAfter() != null, "Legacy DB 存入失败");
      require(dep.bankAfter().isBound() == 0, "Legacy DB 缺 is_bound 列时默认应为 0");

      var wd = bank.takeItem(CHAR_ID, PERSONAL_BANK, 0, 0, 1, 0, 2);
      require(wd.bankAfter() == null && wd.bagAfter() != null, "Legacy DB 取回失败");
      require(wd.bagAfter().slot() == 2 && wd.bagAfter().count() == 1, "Legacy DB 取回槽位或数量错误");
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static Database openDb(Path dbPath) {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    InventoryItemBusiness.bind(db, new EquipmentDao(db));
    return db;
  }

  private static void setupFullSchema(Database db) throws Exception {
    db.applySchema();
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS character_inventory (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL DEFAULT 0,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL DEFAULT 0,
            item_serial_hi INTEGER DEFAULT 0,
            item_id TEXT NOT NULL,
            item_row_id INTEGER NOT NULL,
            grade TEXT DEFAULT 'LOW',
            durability REAL DEFAULT 100,
            stack_count INTEGER NOT NULL DEFAULT 1,
            equipped INTEGER NOT NULL DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            option_choice TEXT DEFAULT '',
            expire_time TEXT,
            tab INTEGER NOT NULL DEFAULT 0,
            is_bound INTEGER NOT NULL DEFAULT 0
        )
        """);
    setupCommonTables(db);
  }

  private static void setupLegacySchemaWithoutSerialAndIsBound(Database db) throws Exception {
    db.applySchema();
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS character_inventory (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_index INTEGER NOT NULL,
            item_id TEXT NOT NULL,
            item_row_id INTEGER NOT NULL,
            grade TEXT DEFAULT 'LOW',
            durability REAL DEFAULT 100,
            stack_count INTEGER NOT NULL DEFAULT 1,
            equipped INTEGER NOT NULL DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            option_choice TEXT DEFAULT '',
            expire_time TEXT,
            tab INTEGER NOT NULL DEFAULT 0
        )
        """);
    setupCommonTables(db);
  }

  private static void setupCommonTables(Database db) throws Exception {
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS ItemInfo (
            row_id INTEGER NOT NULL,
            Id TEXT NOT NULL,
            Grade TEXT DEFAULT 'EPIC',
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
        """
        CREATE TABLE IF NOT EXISTS item_detail (
            equip_id INTEGER PRIMARY KEY,
            item_def_id TEXT,
            item_level INTEGER,
            grade TEXT,
            equip_category TEXT,
            equip_part TEXT,
            base_status_id TEXT,
            attack_power REAL,
            src_file TEXT
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS equipment_instance_status (
            instance_id INTEGER NOT NULL,
            kind TEXT NOT NULL,
            status_key TEXT NOT NULL,
            value REAL NOT NULL,
            source TEXT NOT NULL DEFAULT '',
            PRIMARY KEY (instance_id, kind, status_key)
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS p12_equipment_given_name (
            character_id INTEGER NOT NULL,
            item_serial INTEGER NOT NULL,
            given_name TEXT NOT NULL,
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, item_serial)
        )
        """);
  }

  private static void seedBaseAccountAndItems(Database db) throws Exception {
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(10,'bank_serial_test','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(101,10,0,'Alpha',1,70,50000)");
    exec(
        db,
        """
        INSERT INTO ItemInfo(row_id,Id,Grade,BindType,InventoryTab,MaxStackCount,EquipInfo_MaxDurability) VALUES
          (6,'Eq_Sword_Named','EPIC','BIND_ON_EQUIP','EQUIPMENT_TAB',1,'100'),
          (7,'Mat_Stackable','COMMON','NONE','MATERIAL_TAB',99,'0')
        """);
  }

  private static int countExtAttrs(Database db, long bankItemId, String table) throws SQLException {
    try (Connection conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM p8_bank_item_ext_attr WHERE bank_item_id=? AND attr_table=?")) {
      ps.setLong(1, bankItemId);
      ps.setString(2, table);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String readGivenName(Database db, long charId, long itemSerial)
      throws SQLException {
    try (Connection conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT given_name FROM p12_equipment_given_name WHERE character_id=? AND item_serial=?")) {
      ps.setLong(1, charId);
      ps.setLong(2, itemSerial);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static long readInventorySerial(Database db, long invId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT item_serial FROM character_inventory WHERE id=?")) {
      ps.setLong(1, invId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "缺少背包物品行: " + invId);
        return rs.getLong(1);
      }
    }
  }

  private static int readInventoryIsBound(Database db, long invId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT is_bound FROM character_inventory WHERE id=?")) {
      ps.setLong(1, invId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "缺少背包物品行: " + invId);
        return rs.getInt(1);
      }
    }
  }

  private static int readStackCount(Database db, long invId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id=?")) {
      ps.setLong(1, invId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "缺少背包物品行: " + invId);
        return rs.getInt(1);
      }
    }
  }

  private static int countRows(Database db, String table) throws SQLException {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void deleteTempDb(Path tmpDir, Path dbPath) throws Exception {
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(tmpDir);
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
