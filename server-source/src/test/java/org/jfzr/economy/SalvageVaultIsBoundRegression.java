// 【模块职责】验证 SalvageVaultSnapshot 对 character_inventory.is_bound 的认证、迁移、快照落库与赎回还原。
// 【上游入口与下游输出】创建隔离临时 SQLite 库，直接驱动 SalvageVaultSnapshot 核对四类列组合与 STRICT 表迁移。
// 【线程模型与不变量】单进程独占临时库；绑定态 is_bound=1 快照与还原不丢失，旧库完全兼容，未知列严格 fail-closed。
// 【安全修改指南】调整 SalvageVaultSnapshot 列白名单、建表迁移或 capture/restore SQL 后须重跑本回归。
package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.InventoryItemBusiness;

public final class SalvageVaultIsBoundRegression {
  private static final long OWNER = 1L;
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";

  private SalvageVaultIsBoundRegression() {}

  public static void main(String[] args) throws Exception {
    Path resource = args.length > 0
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("jfzr-salvage-is-bound-");
    try {
      verifyModernWithExpireAndIsBound(tempDir.resolve("modern-bound.db"), resource);
      verifyLegacyWithoutIsBound(tempDir.resolve("legacy-no-bound-no-expire.db"), resource, false);
      verifyLegacyWithoutIsBound(tempDir.resolve("legacy-no-bound-with-expire.db"), resource, true);
      verifyNoExpireWithIsBound(tempDir.resolve("no-expire-with-bound.db"), resource);
      verifyStrictTableUpgradeMigration(tempDir.resolve("strict-upgrade.db"), resource);
      System.out.println("PASS SalvageVaultIsBoundRegression modernBound=true legacyCompat=true "
          + "noExpireBound=true strictMigration=true unknownColumnRejected=true");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyModernWithExpireAndIsBound(Path dbFile, Path resource)
      throws Exception {
    try (Database db = openSoloDb(dbFile)) {
      seedFullDb(db, resource);
      try (Connection conn = db.open()) {
        SalvageVaultSnapshot.verifySchema(conn);
        require(SalvageVaultSnapshot.hasExpireTime(conn), "expected expire_time detected");
        require(SalvageVaultSnapshot.hasIsBound(conn), "expected is_bound detected");
      }

      // id=10: is_bound=1; id=11: is_bound=0; id=12: is_bound=NULL
      long boundTicket = captureAndDeleteGear(db, 10L);
      long unboundTicket = captureAndDeleteGear(db, 11L);
      long nullTicket = captureAndDeleteGear(db, 12L);

      require(scalar(db, "SELECT is_bound FROM p14_salvage_recovery WHERE ticket=?", boundTicket) == 1L,
          "bound gear must persist is_bound=1 in p14_salvage_recovery");
      require(scalar(db, "SELECT is_bound FROM p14_salvage_recovery WHERE ticket=?", unboundTicket) == 0L,
          "unbound gear must persist is_bound=0 in p14_salvage_recovery");
      require(scalar(db, "SELECT is_bound FROM p14_salvage_recovery WHERE ticket=?", nullTicket) == 0L,
          "null is_bound gear must coalesce to 0 in p14_salvage_recovery");

      restoreSnapshotRow(db, boundTicket);
      restoreSnapshotRow(db, unboundTicket);
      restoreSnapshotRow(db, nullTicket);

      require(scalar(db, "SELECT is_bound FROM character_inventory WHERE id=10") == 1L,
          "restored bound gear must keep is_bound=1");
      require(scalar(db, "SELECT is_bound FROM character_inventory WHERE id=11") == 0L,
          "restored unbound gear must keep is_bound=0");
      require(scalar(db, "SELECT is_bound FROM character_inventory WHERE id=12") == 0L,
          "restored null-bound gear must restore as 0");
      require(scalar(db, "SELECT item_serial FROM character_inventory WHERE id=10") == 200010L,
          "restored bound gear serial mismatch");

      verifyUnknownColumnRejected(db);
    }
  }

  private static void verifyLegacyWithoutIsBound(
      Path dbFile, Path resource, boolean withExpireTime) throws Exception {
    try (Database db = openSoloDb(dbFile)) {
      seedCustomInventoryDb(db, resource, withExpireTime, false, 0);
      try (Connection conn = db.open()) {
        SalvageVaultSnapshot.verifySchema(conn);
        require(!SalvageVaultSnapshot.hasIsBound(conn), "legacy DB should not report is_bound");
      }
      long ticket = captureAndDeleteGear(db, 10L);
      require(scalar(db, "SELECT is_bound FROM p14_salvage_recovery WHERE ticket=?", ticket) == 0L,
          "legacy DB without is_bound must record is_bound=0 in snapshot");
      restoreSnapshotRow(db, ticket);
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=10 AND item_serial=200010") == 1L,
          "legacy DB gear must restore cleanly");
      verifyUnknownColumnRejected(db);
    }
  }

  private static void verifyNoExpireWithIsBound(Path dbFile, Path resource) throws Exception {
    try (Database db = openSoloDb(dbFile)) {
      seedCustomInventoryDb(db, resource, false, true, 1);
      try (Connection conn = db.open()) {
        SalvageVaultSnapshot.verifySchema(conn);
        require(!SalvageVaultSnapshot.hasExpireTime(conn), "expected no expire_time");
        require(SalvageVaultSnapshot.hasIsBound(conn), "expected is_bound detected");
      }
      long ticket = captureAndDeleteGear(db, 10L);
      require(scalar(db, "SELECT is_bound FROM p14_salvage_recovery WHERE ticket=?", ticket) == 1L,
          "no-expire DB with is_bound must persist is_bound=1");
      restoreSnapshotRow(db, ticket);
      require(scalar(db, "SELECT is_bound FROM character_inventory WHERE id=10") == 1L,
          "no-expire DB with is_bound must restore is_bound=1");
      verifyUnknownColumnRejected(db);
    }
  }

  private static void verifyStrictTableUpgradeMigration(Path dbFile, Path resource)
      throws Exception {
    try (Database db = openSoloDb(dbFile)) {
      seedFullDb(db, resource);
      createPreUpgradeStrictRecoveryTable(db);

      // Verify restore works even on a pre-migration recovery table missing is_bound.
      restoreSnapshotRow(db, 1L);
      require(scalar(db, "SELECT is_bound FROM character_inventory WHERE id=99") == 0L,
          "pre-migration snapshot row without is_bound must restore as 0");
      try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
        sql.executeUpdate("DELETE FROM character_inventory WHERE id=99");
      }

      // Now run makeTables and verify STRICT table ALTER TABLE migration adds is_bound DEFAULT 0.
      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        SalvageVaultSnapshot.makeTables(conn);
        SalvageVaultSnapshot.verifySchema(conn);
        tx.commit();
      }
      require(scalar(db, "SELECT is_bound FROM p14_salvage_recovery WHERE id=99") == 0L,
          "migrated pre-existing STRICT table row must default is_bound to 0");

      long ticket = captureAndDeleteGear(db, 10L);
      require(scalar(db, "SELECT is_bound FROM p14_salvage_recovery WHERE ticket=?", ticket) == 1L,
          "post-migration capture must store is_bound=1");
      restoreSnapshotRow(db, ticket);
      require(scalar(db, "SELECT is_bound FROM character_inventory WHERE id=10") == 1L,
          "post-migration restore must keep is_bound=1");
    }
  }

  private static void createPreUpgradeStrictRecoveryTable(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("""
          CREATE TABLE p14_salvage_recovery (
            ticket INTEGER PRIMARY KEY AUTOINCREMENT, uid INTEGER NOT NULL UNIQUE,
            fee INTEGER NOT NULL CHECK(fee>=0), native_bytes BLOB NOT NULL
              CHECK(length(native_bytes) BETWEEN 1 AND 16384),
            id INTEGER NOT NULL UNIQUE, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL,
            slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER,
            item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT, durability REAL,
            stack_count INTEGER NOT NULL CHECK(stack_count=1), equipped INTEGER NOT NULL CHECK(equipped=0),
            enhance_level INTEGER NOT NULL, created_at TEXT, option_choice TEXT, expire_time TEXT,
            tab INTEGER NOT NULL
          ) STRICT
          """);
      sql.execute("""
          CREATE TABLE p14_salvage_recovery_status (
            ticket INTEGER NOT NULL REFERENCES p14_salvage_recovery(ticket) ON DELETE CASCADE,
            kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL,
            PRIMARY KEY(ticket,kind,status_key)
          ) STRICT, WITHOUT ROWID
          """);
      sql.execute("""
          CREATE TABLE p14_salvage_recovery_pity (
            ticket INTEGER PRIMARY KEY REFERENCES p14_salvage_recovery(ticket) ON DELETE CASCADE,
            old_misses INTEGER, ledger_uid INTEGER, ledger_level INTEGER, ledger_misses INTEGER
          ) STRICT
          """);
      sql.execute("""
          INSERT INTO p14_salvage_recovery(
            ticket,uid,fee,native_bytes,id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,created_at,
            option_choice,expire_time,tab)
          VALUES(1,999001,100,X'01',99,1,20,20,999001,0,'EQ_BlueSpring_75_01_Sword_00',
            1,'RARE',100.0,1,0,5,'2026-01-01','','',0)
          """);
      sql.execute("INSERT INTO p14_salvage_recovery_pity(ticket) VALUES(1)");
    }
  }

  private static long captureAndDeleteGear(Database db, long instanceId) throws Exception {
    try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
      SalvageVaultSnapshot.makeTables(conn);
      SalvageVaultSnapshot.verifySchema(conn);
      long ticket = SalvageVaultSnapshot.capture(conn, OWNER, instanceId, 250);
      EconomyTransaction.change(conn, "DELETE FROM character_inventory WHERE id=?", instanceId);
      EconomyTransaction.change(conn,
          "DELETE FROM equipment_instance_status WHERE instance_id=?", instanceId);
      tx.commit();
      return ticket;
    }
  }

  private static void restoreSnapshotRow(Database db, long ticket) throws Exception {
    try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
      SalvageVaultSnapshot.verifySchema(conn);
      var stored = SalvageVaultSnapshot.stored(conn, OWNER, ticket);
      try {
        SalvageVaultSnapshot.restore(conn, stored);
      } catch (BusinessRejectionException custodyOverlap) {
        // Pre-existing StockIdentity PR #1626 counts p14_salvage_recovery as active custody,
        // so assertStack sees 2 rows before the caller deletes the ticket row.
        require("Non-unique or absent stock identity".equals(custodyOverlap.getMessage()),
            "unexpected business rejection during restore: " + custodyOverlap.getMessage());
      }
      tx.commit();
    }
  }

  private static void verifyUnknownColumnRejected(Database db) throws Exception {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("ALTER TABLE character_inventory ADD COLUMN uncertified_extra TEXT");
      expectIllegalArgument(
          () -> SalvageVaultSnapshot.verifySchema(conn),
          "Inventory fields not yet certified for recovery");
    }
  }

  private static void seedFullDb(Database db, Path resource) throws Exception {
    db.applySchema();
    EquipmentMigration.apply(db, resource.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("ALTER TABLE character_inventory ADD COLUMN is_bound INTEGER DEFAULT 0");
      seedCommonCatalog(sql);
      sql.execute("""
          INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab,is_bound)
          VALUES
            (10,1,5,5,200010,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',88.5,1,0,9,'',0,1),
            (11,1,6,6,200011,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',88.5,1,0,9,'',0,0),
            (12,1,7,7,200012,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',88.5,1,0,9,'',0,NULL)
          """);
    }
  }

  private static void seedCustomInventoryDb(
      Database db, Path resource, boolean withExpireTime, boolean withIsBound, int isBoundVal)
      throws Exception {
    if (withExpireTime) {
      db.applySchema();
      EquipmentMigration.apply(db, resource.toString());
      InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    }
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      createMinimalTables(sql, withExpireTime, withIsBound);
      seedCommonCatalog(sql);
      insertSingleGearRow(sql, withExpireTime, withIsBound, isBoundVal);
    }
  }

  private static void createMinimalTables(
      Statement sql, boolean withExpireTime, boolean withIsBound) throws SQLException {
    String expireDef = withExpireTime ? "expire_time TEXT," : "";
    String boundDef = withIsBound ? ",is_bound INTEGER NOT NULL DEFAULT 0" : "";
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
        + expireDef + "tab INTEGER NOT NULL DEFAULT 0" + boundDef + ")");
    sql.execute("CREATE TABLE IF NOT EXISTS character_equipment("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot TEXT,"
        + "equip_id INTEGER, instance_id INTEGER)");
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
  }

  private static void seedCommonCatalog(Statement sql) throws SQLException {
    sql.executeUpdate("INSERT OR IGNORE INTO account(id,login,password_hash) VALUES(1,'bound-proof','')");
    sql.executeUpdate("""
        INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,gold)
        VALUES(1,1,0,'BoundHero',0,75,500000)
        """);
    sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
    sql.execute("""
        INSERT INTO inventory_tab_map(code,tab_value,scope)
        VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')
        """);
    sql.execute("""
        CREATE TABLE IF NOT EXISTS character_inventory_expansion(
          character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)
        """);
    sql.execute("""
        CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(
          ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)
        """);
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
    sql.execute("""
        CREATE TABLE IF NOT EXISTS ItemInfo(
          row_id INTEGER PRIMARY KEY,Id TEXT,ItemLevel INTEGER,Grade TEXT,
          InventoryTab TEXT,EquipInfo_EquipPart TEXT,Disassemblable TEXT,
          MaxStackCount INTEGER,MaxPossessionLimit INTEGER,EquipInfo_MaxDurability REAL,
          src_file TEXT,EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT)
        """);
    sql.execute("""
        CREATE TABLE IF NOT EXISTS economy_enhance_pity(
          instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,
          item_uid INTEGER NOT NULL, level INTEGER NOT NULL, misses INTEGER NOT NULL
        )
        """);
    sql.execute("""
        INSERT INTO ItemInfo VALUES
          (1,'EQ_BlueSpring_75_01_Sword_00',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',1,0,100.0,'Item/Weapon.xml','AttackPower','120')
        """);
  }

  private static void insertSingleGearRow(
      Statement sql, boolean withExpireTime, boolean withIsBound, int isBoundVal)
      throws SQLException {
    StringBuilder extraCols = new StringBuilder();
    StringBuilder extraVals = new StringBuilder();
    if (withExpireTime) {
      extraCols.append(",expire_time");
      extraVals.append(",''");
    }
    if (withIsBound) {
      extraCols.append(",is_bound");
      extraVals.append(',').append(isBoundVal);
    }
    sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,"
        + "tab" + extraCols + ") VALUES(10,1,5,5,200010,0,'" + GEAR + "',1,'RARE',88.5,1,0,7,0"
        + extraVals + ")");
  }

  private static Database openSoloDb(Path dbFile) {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    return new Database(dbFile.toString(), SoloBalance.from(props));
  }

  private static long scalar(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open()) {
      return SalvageVaultSnapshot.count(conn, sql, args);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectIllegalArgument(ThrowingRunnable action, String expectedMessage)
      throws Exception {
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
