/* 【模块职责】离线验证缺 expire_time 列的 Legacy DB 与现代库下宠物分解及分解恢复快照行为。
 * 【上游入口与下游输出】创建隔离临时 SQLite 库，直接驱动 DisassembleService.executePet 与 SalvageVaultSnapshot。
 * 【线程模型与不变量】单进程独占临时库；Legacy 库无 SQL 缺列崩溃，现代库限时宠物与限时装备仍被严格拦截。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 DisassembleService.readPet 或 SalvageVaultSnapshot 须重跑本回归。
 */

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.InventoryItemBusiness;

public final class DisassembleAndSalvageLegacyExpireRegression {
  private static final long OWNER = 1L;
  private static final String PET = "CN_PET_Nor_WarriorBaby_01_Bind";
  private static final String PET_COIN = "Token_PetCoin_01_ACBind";
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";

  private DisassembleAndSalvageLegacyExpireRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.p14.nativePetDisassembly", "true");
    Path resource = args.length > 0
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("jfzr-legacy-expire-");
    Path testResource = prepareTestResource(resource, tempDir.resolve("resource"));
    verifyLegacyDatabase(tempDir.resolve("legacy.db"), testResource);
    verifyModernDatabase(tempDir.resolve("modern.db"), testResource);
    System.out.println("PASS DisassembleAndSalvageLegacyExpireRegression legacy=true modern=true");
  }

  private static Path prepareTestResource(Path source, Path target) throws Exception {
    Path formulaDst = target.resolve("Common/Script/Formula");
    Path dbDst = target.resolve("Common/Database");
    Files.createDirectories(formulaDst);
    Files.createDirectories(dbDst);
    for (String script : List.of(
        "PriceTable.lua", "GetPrice.lua", "GetDisassembleFee.lua", "GetDisassembleOutputId.lua")) {
      Files.copy(source.resolve("Common/Script/Formula").resolve(script), formulaDst.resolve(script));
    }
    Files.copy(source.resolve("Common/Database/DBList.xml"), dbDst.resolve("DBList.xml"));
    Files.writeString(dbDst.resolve("ItemDisassemblyInfo_CN.xml"), "<ItemDisassemblyInfo/>\n");
    return target;
  }

  private static void verifyLegacyDatabase(Path dbFile, Path resource) throws Exception {
    var solo = SoloBalance.from(soloProps());
    try (Database db = new Database(dbFile.toString(), solo)) {
      seedDatabase(db, resource, false);
      var service = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));
      var petResult = service.executePet(OWNER, List.of(new DisassembleService.Slot(6, 0)));
      require(petResult.removed().size() == 1, "legacy pet should be disassembled");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE item_id=?", PET) == 0,
          "legacy pet row should be consumed");
      require(scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE item_id=?",
          PET_COIN) == 2, "legacy pet should grant 2 pet coins");

      verifySnapshotRoundTrip(db, true);
      verifyUnknownColumnRejected(db);
    }
  }

  private static void verifyModernDatabase(Path dbFile, Path resource) throws Exception {
    var solo = SoloBalance.from(soloProps());
    try (Database db = new Database(dbFile.toString(), solo)) {
      seedDatabase(db, resource, true);
      InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
      var service = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));

      // Slot 1 has a time-limited pet: must be rejected.
      expectIllegalArgument(
          () -> service.executePet(OWNER, List.of(new DisassembleService.Slot(6, 1))),
          "Not an eligible unequipped native pet");
      // Slot 0 has a permanent pet: must succeed.
      var petResult = service.executePet(OWNER, List.of(new DisassembleService.Slot(6, 0)));
      require(petResult.removed().size() == 1, "modern permanent pet should be disassembled");

      // Gear id=11 has expire_time set: must be rejected by SalvageVaultSnapshot.capture.
      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        SalvageVaultSnapshot.makeTables(conn);
        SalvageVaultSnapshot.verifySchema(conn);
        expectIllegalArgument(
            () -> SalvageVaultSnapshot.capture(conn, OWNER, 11L, 100),
            "Item is not eligible for disassembly recovery");
        tx.commit();
      }
      verifySnapshotRoundTrip(db, false);
    }
  }

  private static void verifySnapshotRoundTrip(Database db, boolean legacy) throws Exception {
    long ticketId;
    try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
      SalvageVaultSnapshot.makeTables(conn);
      SalvageVaultSnapshot.verifySchema(conn);
      ticketId = SalvageVaultSnapshot.capture(conn, OWNER, 10L, 500);
      if (legacy) {
        String savedExpire = stringScalar(conn,
            "SELECT expire_time FROM p14_salvage_recovery WHERE ticket=?", ticketId);
        require("".equals(savedExpire), "legacy snapshot should write '' for expire_time");
      }
      EconomyTransaction.change(conn, "DELETE FROM character_inventory WHERE id=10");
      EconomyTransaction.change(conn, "DELETE FROM equipment_instance_status WHERE instance_id=10");
      EconomyTransaction.change(conn, "DELETE FROM solo_enhance_blessing WHERE instance_id=10");
      tx.commit();
    }
    try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
      SalvageVaultSnapshot.verifySchema(conn);
      var stored = SalvageVaultSnapshot.stored(conn, OWNER, ticketId);
      SalvageVaultSnapshot.checkDestination(conn, stored);
      SalvageVaultSnapshot.restore(conn, stored);
      tx.commit();
    }
    require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=10 AND item_serial=200010") == 1,
        "restored gear row and serial missing");
    require(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=10") == 1,
        "restored equipment status missing");
    require(scalar(db, "SELECT misses FROM solo_enhance_blessing WHERE instance_id=10") == 3,
        "restored enhance blessing missing");
  }

  private static void verifyUnknownColumnRejected(Database db) throws Exception {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("ALTER TABLE character_inventory ADD COLUMN uncertified_extra TEXT");
      expectIllegalArgument(
          () -> SalvageVaultSnapshot.verifySchema(conn),
          "Inventory fields not yet certified for recovery");
    }
  }

  private static void seedDatabase(Database db, Path resource, boolean withExpireTime) throws Exception {
    if (withExpireTime) {
      db.applySchema();
      EquipmentMigration.apply(db, resource.toString());
    }
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      createBaseTables(sql, withExpireTime);
      seedCatalogAndItems(sql, resource, withExpireTime);
    }
  }

  private static void createBaseTables(Statement sql, boolean withExpireTime) throws SQLException {
    String expireDef = withExpireTime ? "expire_time TEXT," : "";
    sql.execute("CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY, login TEXT, password_hash TEXT)");
    sql.execute("""
        CREATE TABLE IF NOT EXISTS game_character(
          id INTEGER PRIMARY KEY, account_id INTEGER, slot_index INTEGER,
          name TEXT, class_id INTEGER, level INTEGER, gold INTEGER
        )
        """);
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
        + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
        + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,"
        + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
        + "grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100,"
        + "stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
        + "enhance_level INTEGER NOT NULL DEFAULT 0,"
        + "created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT,"
        + expireDef + "tab INTEGER NOT NULL DEFAULT 0)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_equipment("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot TEXT,"
        + "equip_id INTEGER, instance_id INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS p3_worn(instance INTEGER PRIMARY KEY REFERENCES character_inventory(id))");
    sql.execute("""
        CREATE TABLE IF NOT EXISTS equipment_instance_status(
          instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL,
          value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key)
        )
        """);
    sql.execute("""
        CREATE TABLE IF NOT EXISTS solo_enhance_blessing(
          instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,
          character_id INTEGER NOT NULL, misses INTEGER NOT NULL DEFAULT 0
        )
        """);
    sql.execute("""
        CREATE TABLE IF NOT EXISTS economy_enhance_pity(
          instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,
          item_uid INTEGER NOT NULL, level INTEGER NOT NULL, misses INTEGER NOT NULL
        )
        """);
    sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
    sql.execute("""
        CREATE TABLE IF NOT EXISTS ItemInfo(
          row_id INTEGER PRIMARY KEY, Id TEXT, ItemLevel INTEGER, Grade TEXT,
          InventoryTab TEXT, EquipInfo_EquipPart TEXT, Disassemblable TEXT,
          MaxStackCount INTEGER, MaxPossessionLimit INTEGER, EquipInfo_MaxDurability REAL,
          src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT
        )
        """);
    sql.execute("CREATE TABLE IF NOT EXISTS ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
    sql.execute("""
        CREATE TABLE IF NOT EXISTS DisassemblyOutput(
          row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,
          _ordinal TEXT, ItemId TEXT, QuantityRange TEXT
        )
        """);
  }

  private static void seedCatalogAndItems(Statement sql, Path resource, boolean withExpireTime) throws Exception {
    sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'legacy-test','')");
    sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
        + "VALUES(1,1,0,'LegacyHero',0,75,500000)");
    sql.execute("""
        INSERT INTO inventory_tab_map(code,tab_value,scope)
        VALUES('EQUIPMENT_TAB',0,'ROLE'),('PET_TAB',6,'PET'),('PET_MATERIAL_TAB',8,'PET')
        """);
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
    sql.execute("""
        INSERT INTO ItemInfo VALUES
          (1,'EQ_BlueSpring_75_01_Sword_00',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',1,0,100.0,'Item/Weapon.xml','AttackPower','120'),
          (2,'CN_PET_Nor_WarriorBaby_01_Bind',1,'RARE','PET_TAB','PET','true',1,0,100.0,'Item/CN_Pet.xml',NULL,NULL),
          (3,'Token_PetCoin_01_ACBind',1,'LOW','PET_MATERIAL_TAB','','false',999,0,100.0,'Item/CN_Material.xml',NULL,NULL)
        """);
    String src = new SalvageFormulas(resource).disassemblySource();
    sql.execute("INSERT INTO ItemDisassemblyInfo VALUES(1,'PetCoin_Base','" + src + "')");
    sql.execute("INSERT INTO DisassemblyOutput VALUES(1,'ItemDisassemblyInfo','1','0','" + PET_COIN + "','(2,2)')");
    insertInventoryRows(sql, withExpireTime);
    sql.execute("INSERT INTO equipment_instance_status VALUES(10,'STATUS','AttackPower',120.0,'p3:SDB-identify')");
    sql.execute("INSERT INTO solo_enhance_blessing VALUES(10,1,3)");
  }

  private static void insertInventoryRows(Statement sql, boolean withExpireTime) throws SQLException {
    if (withExpireTime) {
      sql.execute("""
          INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab)
          VALUES
            (1,1,0,0,100001,0,'CN_PET_Nor_WarriorBaby_01_Bind',2,'RARE',100.0,1,0,0,'',6),
            (2,1,1,1,100002,0,'CN_PET_Nor_WarriorBaby_01_Bind',2,'RARE',100.0,1,0,0,'2099-12-31 23:59:59',6),
            (10,1,5,5,200010,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',88.5,1,0,7,'',0),
            (11,1,6,6,200011,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',88.5,1,0,7,'2099-12-31 23:59:59',0)
          """);
    } else {
      sql.execute("""
          INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
          VALUES
            (1,1,0,0,100001,0,'CN_PET_Nor_WarriorBaby_01_Bind',2,'RARE',100.0,1,0,0,6),
            (10,1,5,5,200010,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',88.5,1,0,7,0)
          """);
    }
  }

  private static Properties soloProps() {
    var props = new Properties();
    props.setProperty("solo.enabled", "true");
    return props;
  }

  private static long scalar(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open()) {
      return SalvageVaultSnapshot.count(conn, sql, args);
    }
  }

  private static String stringScalar(Connection conn, String sql, Object... args) throws SQLException {
    try (var ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "missing string scalar");
        return rs.getString(1);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectIllegalArgument(ThrowingRunnable action, String expectedMessage) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(expectedMessage.equals(expected.getMessage()),
          "expected '" + expectedMessage + "' but got '" + expected.getMessage() + "'");
      return;
    }
    throw new AssertionError("expected IllegalArgumentException: " + expectedMessage);
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
