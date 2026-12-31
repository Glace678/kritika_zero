/* 【模块职责】离线回归验证 SalvageRecoveryVault.boundMaterialUids 与 RewardInventory.remove 的过期材料过滤对齐。
 * 【上游入口与下游输出】创建隔离 SQLite 临时库并驱动 DisassembleService 与 SalvageRecoveryVault.restore，验证赎回成功与拒绝边界。
 * 【线程模型与不变量】单进程独占临时库；已过期材料堆叠不被扣减，未过期堆叠与 StockIdentity 1:1 对齐，缺有效料时原子回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 SalvageRecoveryVault.boundMaterialUids 或 RewardInventory.expiryFilter 后必须重跑本回归。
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
import java.util.SplittableRandom;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.economy.DisassembleService;
import org.jfzr.economy.SalvageFormulas;
import org.jfzr.economy.SalvageRecoveryVault;
import org.jfzr.protocol.InventoryItemBusiness;

public final class L134SalvageVaultExpiryTest {
  private static final long OWNER = 1L;
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final String SHARD = "material_Lapisium_Shard";
  private static final String STONE = "Event_Bind_EnhanceStone";
  private static final String EXPIRED_AT = "2020-01-01 00:00:00";
  private static final String FUTURE_AT = "2099-12-31 23:59:59";
  private static final long START_GOLD = 500_000L;

  private L134SalvageVaultExpiryTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    Path resource = args.length > 0
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("jfzr-l134-salvage-expiry-");
    verifyExpiredBeforeValidRestore(tempDir.resolve("expired-before-valid.db"), resource);
    verifyMultiSlotSplitRestore(tempDir.resolve("multi-slot-split.db"), resource);
    verifyExpiredOnlyRejected(tempDir.resolve("expired-only.db"), resource);
    verifyLegacyWithoutExpireColumn(tempDir.resolve("legacy-no-expire.db"), resource);
    System.out.println(
        "PASS L134SalvageVaultExpiryTest expiredBeforeValid=true multiSlotSplit=true "
            + "expiredOnlyRejected=true legacyNoExpireColumn=true");
  }

  private static void verifyExpiredBeforeValidRestore(Path dbFile, Path resource) throws Exception {
    try (Database db = openModernDb(dbFile, resource)) {
      long gearId = itemIdAt(db, 0, 5);
      long ticket = disassembleGear(db, resource);
      replaceStones(db, List.of(
          new StoneStack(0, 5, 300001L, EXPIRED_AT),
          new StoneStack(1, 1, 300002L, "")));

      var vault = new SalvageRecoveryVault(db);
      var recovered = vault.restore(OWNER, ticket);
      require(recovered.item().id() == gearId, "restored gear id mismatch");
      require(stoneCountAt(db, 0) == 5, "expired stack at slot 0 must remain untouched");
      require(stoneRowsAt(db, 1) == 0, "valid stack at slot 1 should be fully consumed");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", gearId) == 1,
          "gear should be restored to inventory");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=?", ticket) == 0,
          "ticket should be deleted after restore");
    }
  }

  private static void verifyMultiSlotSplitRestore(Path dbFile, Path resource) throws Exception {
    try (Database db = openModernDb(dbFile, resource)) {
      long gearId = itemIdAt(db, 0, 5);
      long ticket = disassembleGear(db, resource);
      exec(db, "UPDATE p14_salvage_recovery_return SET qty=2 WHERE ticket=" + ticket
          + " AND item_id='" + STONE + "'");
      replaceStones(db, List.of(
          new StoneStack(0, 5, 300101L, EXPIRED_AT),
          new StoneStack(1, 1, 300102L, ""),
          new StoneStack(2, 2, 300103L, FUTURE_AT)));

      var vault = new SalvageRecoveryVault(db);
      var recovered = vault.restore(OWNER, ticket);
      require(recovered.item().id() == gearId, "multi-slot restored gear id mismatch");
      require(stoneCountAt(db, 0) == 5, "expired stack at slot 0 must remain untouched in multi-slot split");
      require(stoneRowsAt(db, 1) == 0, "valid stack at slot 1 should be fully consumed in multi-slot split");
      require(stoneCountAt(db, 2) == 1, "valid stack at slot 2 should be reduced from 2 to 1");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", gearId) == 1,
          "gear should be restored after multi-slot split");
    }
  }

  private static void verifyExpiredOnlyRejected(Path dbFile, Path resource) throws Exception {
    try (Database db = openModernDb(dbFile, resource)) {
      long gearId = itemIdAt(db, 0, 5);
      long ticket = disassembleGear(db, resource);
      long goldAfterDisassemble = scalar(db, "SELECT gold FROM game_character WHERE id=1");
      replaceStones(db, List.of(new StoneStack(0, 5, 300201L, EXPIRED_AT)));

      var vault = new SalvageRecoveryVault(db);
      expectRejected(() -> vault.restore(OWNER, ticket), "Missing granted materials to return");
      require(stoneCountAt(db, 0) == 5, "expired stack must remain untouched on rejection");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", gearId) == 0,
          "gear must not be restored on rejection");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=?", ticket) == 1,
          "ticket must remain intact on rejection");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldAfterDisassemble,
          "gold must not change on rejection");
    }
  }

  private static void verifyLegacyWithoutExpireColumn(Path dbFile, Path resource) throws Exception {
    try (Database db = openLegacyDb(dbFile, resource)) {
      long gearId = itemIdAt(db, 0, 5);
      long ticket = disassembleGear(db, resource);
      var vault = new SalvageRecoveryVault(db);
      var recovered = vault.restore(OWNER, ticket);
      require(recovered.item().id() == gearId, "legacy restored gear id mismatch");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", gearId) == 1,
          "legacy gear should be restored");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=?", ticket) == 0,
          "legacy ticket should be deleted after restore");
    }
  }

  private static long disassembleGear(Database db, Path resource) throws Exception {
    var service = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));
    service.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
    var offers = new SalvageRecoveryVault(db).offers(OWNER);
    require(offers.size() == 1, "expected exactly 1 salvage recovery offer");
    return offers.getFirst().ticket();
  }

  private static Database openModernDb(Path dbFile, Path resource) throws Exception {
    Database db = new Database(dbFile.toString(), soloBalance());
    db.applySchema();
    EquipmentMigration.apply(db, resource.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    seedCatalogAndGear(db, resource, true);
    return db;
  }

  private static Database openLegacyDb(Path dbFile, Path resource) throws Exception {
    Database db = new Database(dbFile.toString(), soloBalance());
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      createLegacyTables(sql);
    }
    seedCatalogAndGear(db, resource, false);
    return db;
  }

  private static SoloBalance soloBalance() {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    return SoloBalance.from(props);
  }

  private static void createLegacyTables(Statement sql) throws SQLException {
    sql.execute("CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY,login TEXT,password_hash TEXT)");
    sql.execute("""
        CREATE TABLE IF NOT EXISTS game_character(
          id INTEGER PRIMARY KEY,account_id INTEGER,slot_index INTEGER,
          name TEXT,class_id INTEGER,level INTEGER,gold INTEGER,dia INTEGER DEFAULT 0)
        """);
    sql.execute("""
        CREATE TABLE IF NOT EXISTS character_inventory(
          id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,
          slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,
          item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,
          item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,
          grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,
          stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,
          enhance_level INTEGER NOT NULL DEFAULT 0,
          created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,
          tab INTEGER NOT NULL DEFAULT 0)
        """);
    sql.execute("CREATE TABLE IF NOT EXISTS item_serial_seq(id INTEGER PRIMARY KEY,next_serial INTEGER NOT NULL)");
    sql.execute("INSERT OR IGNORE INTO item_serial_seq(id,next_serial) VALUES(1,200010)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_equipment(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL,kind TEXT NOT NULL,status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(instance_id,kind,status_key))");
    sql.execute("CREATE TABLE IF NOT EXISTS economy_enhance_pity(instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,item_uid INTEGER NOT NULL,level INTEGER NOT NULL,misses INTEGER NOT NULL)");
    sql.execute("CREATE TABLE IF NOT EXISTS economy_auction_escrow(id INTEGER PRIMARY KEY AUTOINCREMENT,item_uid INTEGER NOT NULL)");
  }

  private static void seedCatalogAndGear(Database db, Path resource, boolean withExpireTime) throws Exception {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l134-test','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'ExpiryHero',0,75," + START_GOLD + ")");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
      sql.execute("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY,Id TEXT,ItemLevel INTEGER,Grade TEXT,
            InventoryTab TEXT,EquipInfo_EquipPart TEXT,Disassemblable TEXT,
            MaxStackCount INTEGER,MaxPossessionLimit INTEGER,EquipInfo_MaxDurability REAL,
            src_file TEXT,EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT)
          """);
      sql.execute("""
          INSERT INTO ItemInfo VALUES
            (1,'EQ_BlueSpring_75_01_Sword_00',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',1,0,100.0,'Item/Weapon.xml','AttackPower','120'),
            (2,'material_Lapisium_Shard',1,'LOW','MATERIAL_TAB','','false',999,0,100.0,'Item/Material.xml',NULL,NULL),
            (3,'Event_Bind_EnhanceStone',1,'LOW','MATERIAL_TAB','','false',999,0,100.0,'Item/Material.xml',NULL,NULL)
          """);
      seedDisassemblyAndGearRow(conn, sql, resource, withExpireTime);
    }
  }

  private static void seedDisassemblyAndGearRow(
      Connection conn, Statement sql, Path resource, boolean withExpireTime) throws Exception {
    sql.execute("CREATE TABLE IF NOT EXISTS ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS DisassemblyOutput(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,_ordinal TEXT,ItemId TEXT,QuantityRange TEXT)");
    var quote = new SalvageFormulas(resource)
        .quote(GEAR, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", new SplittableRandom(0));
    try (var ps = conn.prepareStatement("INSERT INTO ItemDisassemblyInfo VALUES(1,?,?)")) {
      ps.setString(1, quote.outputKey());
      ps.setString(2, "ItemDisassemblyInfo.xml");
      ps.executeUpdate();
    }
    sql.execute("INSERT INTO DisassemblyOutput VALUES(1,'ItemDisassemblyInfo','1','0','" + SHARD + "','(2,2)')");
    sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing(instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,character_id INTEGER NOT NULL,misses INTEGER NOT NULL DEFAULT 0)");
    String cols = withExpireTime
        ? "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab"
        : "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab";
    String vals = withExpireTime
        ? "(1,5,5,200001,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',100.0,1,0,9,'',0)"
        : "(1,5,5,200001,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',100.0,1,0,9,0)";
    sql.execute("INSERT INTO character_inventory(" + cols + ") VALUES " + vals);
    sql.execute("UPDATE item_serial_seq SET next_serial=200010 WHERE id=1");
  }

  private record StoneStack(int slotIndex, int count, long serial, String expireTime) {}

  private static void replaceStones(Database db, List<StoneStack> stacks) throws SQLException {
    try (Connection conn = db.open()) {
      try (PreparedStatement moveShard = conn.prepareStatement(
          "UPDATE character_inventory SET slot_key=10, slot_index=10 WHERE character_id=1 AND item_id=?")) {
        moveShard.setString(1, SHARD);
        moveShard.executeUpdate();
      }
      try (PreparedStatement del = conn.prepareStatement(
          "DELETE FROM character_inventory WHERE character_id=1 AND item_id=?")) {
        del.setString(1, STONE);
        del.executeUpdate();
      }
      try (PreparedStatement ins = conn.prepareStatement("""
          INSERT INTO character_inventory(
            character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab)
          VALUES(1,?,?,?,0,?,3,'LOW',100.0,?,0,0,?,3)
          """)) {
        for (StoneStack stack : stacks) {
          ins.setInt(1, stack.slotIndex());
          ins.setInt(2, stack.slotIndex());
          ins.setLong(3, stack.serial());
          ins.setString(4, STONE);
          ins.setInt(5, stack.count());
          ins.setString(6, stack.expireTime());
          ins.executeUpdate();
        }
      }
    }
  }

  private static long stoneCountAt(Database db, int slot) throws SQLException {
    return scalar(db,
        "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=? AND item_id=?",
        slot, STONE);
  }

  private static long stoneRowsAt(Database db, int slot) throws SQLException {
    return scalar(db,
        "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=? AND item_id=?",
        slot, STONE);
  }

  private static long itemIdAt(Database db, int tab, int slot) throws SQLException {
    return scalar(db,
        "SELECT id FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=?", tab, slot);
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "scalar query returned no rows: " + sql);
        return rs.getLong(1);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRun {
    void run() throws Exception;
  }

  private static void expectRejected(ThrowingRun action, String expectedSubstring) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage() != null && expected.getMessage().contains(expectedSubstring),
          "unexpected rejection message: " + expected.getMessage());
      return;
    }
    throw new AssertionError("expected IllegalArgumentException containing: " + expectedSubstring);
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
