// 【模块职责】复现 L065 Probe 4b 分解回购过期堆叠 DoS，并验证 L065_SalvageVaultGuard 与旧库兼容性。
// 【上游入口与下游输出】独立创建临时 SQLite 库驱动 SalvageRecoveryVault、RewardInventory 与 L065_SalvageVaultGuard。
// 【线程模型与不变量】单进程独占临时目录；验证未接线复现、过期跳过、多堆叠对齐、无 expire_time 旧库及全过期拒绝。
// 【安全修改指南】保持隔离临时库不触碰真实存档；调整 L065_SalvageVaultGuard 或 RewardInventory 过滤语义时重跑本测试。
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.SalvageRecoveryVault;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L065_SalvageVaultGuard;

public final class JewelImprintCraftFuzzTest {
  private static final long OWNER = 1L;
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final String MATERIAL = "material_Lapisium_Shard";
  private static final String PAST_EXPIRE = "2000-01-01 00:00:00";
  private static final String FUTURE_EXPIRE = "2099-12-31 23:59:59";

  private JewelImprintCraftFuzzTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    Path tempDir = Files.createTempDirectory("jfzr-l065-fuzz-");
    verifyProbe4bReproAndGuard(tempDir.resolve("probe4b.db"));
    verifyMixedMultiStackGuard(tempDir.resolve("mixed.db"));
    verifyLegacyNoExpireColumn(tempDir.resolve("legacy.db"));
    verifyAllExpiredAndInvalidRejected(tempDir.resolve("expired.db"));
    System.out.println(
        "PASS JewelImprintCraftFuzzTest probe4b=true mixed=true legacy=true allExpiredRejected=true");
  }

  private static void verifyProbe4bReproAndGuard(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), soloBalance())) {
      seedDatabase(db, true);
      seedRecoveryTicket(db, 1L, 5);
      seedMaterialRow(db, 101L, 0, 300101L, 5, PAST_EXPIRE);
      seedMaterialRow(db, 102L, 1, 300102L, 5, "");

      var vault = new SalvageRecoveryVault(db);
      expectBusinessRejection(
          () -> vault.restore(OWNER, 1L),
          "Non-unique or absent stock identity");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=1") == 1,
          "failed restore must roll back ticket deletion");
      require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=102") == 5,
          "failed restore must roll back material consumption");

      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        Map<Long, Long> bound =
            L065_SalvageVaultGuard.boundNonExpiredMaterialUids(conn, OWNER, MATERIAL, 5);
        require(!bound.containsKey(101L), "guard must skip expired slot 0 row");
        require(Long.valueOf(300102L).equals(bound.get(102L)), "guard must bind valid slot 1 uid");
        verifyRemovedMatchesBound(conn, bound, 5);
        tx.commit();
      }
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=101") == 1,
          "expired slot 0 row should remain untouched");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=102") == 0,
          "valid slot 1 row should be fully consumed");
    }
  }

  private static void verifyMixedMultiStackGuard(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), soloBalance())) {
      seedDatabase(db, true);
      seedMaterialRow(db, 201L, 0, 400201L, 10, PAST_EXPIRE);
      seedMaterialRow(db, 202L, 1, 400202L, 2, FUTURE_EXPIRE);
      seedMaterialRow(db, 203L, 2, 400203L, 2, null);
      seedMaterialRow(db, 204L, 3, 400204L, 3, "");

      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        Map<Long, Long> bound =
            L065_SalvageVaultGuard.boundNonExpiredMaterialUids(conn, OWNER, MATERIAL, 5);
        require(bound.size() == 3 && !bound.containsKey(201L), "must bind only non-expired rows");
        require(Long.valueOf(400202L).equals(bound.get(202L)), "future stack uid mismatch");
        require(Long.valueOf(400203L).equals(bound.get(203L)), "null expire_time stack uid mismatch");
        require(Long.valueOf(400204L).equals(bound.get(204L)), "empty expire_time stack uid mismatch");
        verifyRemovedMatchesBound(conn, bound, 5);
        tx.commit();
      }
      require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=201") == 10,
          "expired stack must remain untouched");
      require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=204") == 2,
          "tail valid stack should retain remaining count 2");
    }
  }

  private static void verifyLegacyNoExpireColumn(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), soloBalance())) {
      seedDatabase(db, false);
      seedLegacyMaterialRow(db, 301L, 0, 500301L, 2);
      seedLegacyMaterialRow(db, 302L, 1, 500302L, 4);

      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        require(!TradeModels.columnExists(conn, "character_inventory", "expire_time"),
            "legacy schema must omit expire_time column");
        Map<Long, Long> bound =
            L065_SalvageVaultGuard.boundNonExpiredMaterialUids(conn, OWNER, MATERIAL, 5);
        require(bound.size() == 2, "legacy guard should bind both stacks");
        require(Long.valueOf(500301L).equals(bound.get(301L)), "legacy slot 0 uid mismatch");
        require(Long.valueOf(500302L).equals(bound.get(302L)), "legacy slot 1 uid mismatch");
        verifyRemovedMatchesBound(conn, bound, 5);
        tx.commit();
      }
      require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=302") == 1,
          "legacy tail stack should retain 1 unit");
    }
  }

  private static void verifyAllExpiredAndInvalidRejected(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), soloBalance())) {
      seedDatabase(db, true);
      seedMaterialRow(db, 401L, 0, 600401L, 10, PAST_EXPIRE);
      try (Connection conn = db.open()) {
        expectIllegalArgument(
            () -> L065_SalvageVaultGuard.boundNonExpiredMaterialUids(conn, OWNER, MATERIAL, 5),
            "Missing granted materials to return");
        expectIllegalArgument(
            () -> L065_SalvageVaultGuard.boundNonExpiredMaterialUids(conn, OWNER, MATERIAL, 0),
            "Invalid requested material quantity");
        expectIllegalArgument(
            () -> L065_SalvageVaultGuard.boundNonExpiredMaterialUids(conn, 0L, MATERIAL, 1),
            "Invalid owner id");
      }
      seedMaterialRow(db, 402L, 1, 600402L, 3, "");
      try (Connection conn = db.open()) {
        expectIllegalArgument(
            () -> L065_SalvageVaultGuard.boundNonExpiredMaterialUids(conn, OWNER, MATERIAL, 5),
            "Missing granted materials to return");
      }
    }
  }

  private static void verifyRemovedMatchesBound(
      Connection conn, Map<Long, Long> bound, int qty) throws Exception {
    long available = RewardInventory.count(conn, OWNER, MATERIAL);
    var removed = RewardInventory.remove(conn, OWNER, MATERIAL, qty);
    int moved = 0;
    for (var change : removed) {
      long uid = bound.getOrDefault(change.before().id(), 0L);
      require(uid != 0L, "bound uid missing for removed row " + change.before().id());
      int afterCount = change.after() == null ? 0 : change.after().count();
      int used = change.before().count() - afterCount;
      StockIdentity.assertStack(conn, OWNER, uid, MATERIAL, afterCount);
      moved = Math.addExact(moved, used);
    }
    require(moved == qty && RewardInventory.count(conn, OWNER, MATERIAL) == available - qty,
        "material consumption conservation failed");
  }

  private static void seedDatabase(Database db, boolean withExpireTime) throws SQLException {
    String expireDef = withExpireTime ? "expire_time TEXT," : "";
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      createCoreTables(sql, expireDef);
      createVaultTables(sql);
      seedCatalog(sql);
    }
  }

  private static void createCoreTables(Statement sql, String expireDef) throws SQLException {
    sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT, password_hash TEXT)");
    sql.execute("CREATE TABLE game_character("
        + "id INTEGER PRIMARY KEY, account_id INTEGER, slot_index INTEGER,"
        + "name TEXT, class_id INTEGER, level INTEGER, gold INTEGER, dia INTEGER DEFAULT 0)");
    sql.execute("CREATE TABLE character_inventory("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
        + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
        + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,"
        + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
        + "grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100,"
        + "stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
        + "enhance_level INTEGER NOT NULL DEFAULT 0,"
        + "created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT,"
        + expireDef + "tab INTEGER NOT NULL DEFAULT 0)");
    sql.execute("CREATE TABLE character_equipment("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot TEXT,"
        + "equip_id INTEGER, instance_id INTEGER)");
    sql.execute("CREATE TABLE economy_auction_escrow(item_uid INTEGER PRIMARY KEY)");
    sql.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
    sql.execute("CREATE TABLE character_inventory_expansion("
        + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)");
    sql.execute("CREATE TABLE InventoryExtendLevelInfo("
        + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
    sql.execute("CREATE TABLE ItemInfo("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, ItemLevel INTEGER, Grade TEXT,"
        + "InventoryTab TEXT, EquipInfo_EquipPart TEXT, Disassemblable TEXT,"
        + "MaxStackCount INTEGER, MaxPossessionLimit INTEGER, EquipInfo_MaxDurability REAL,"
        + "src_file TEXT)");
  }

  private static void createVaultTables(Statement sql) throws SQLException {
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
        CREATE TABLE p14_salvage_recovery_return (
          ticket INTEGER NOT NULL REFERENCES p14_salvage_recovery(ticket) ON DELETE CASCADE,
          item_id TEXT NOT NULL, qty INTEGER NOT NULL CHECK(qty BETWEEN 1 AND 1000000),
          PRIMARY KEY(ticket,item_id)
        ) STRICT, WITHOUT ROWID
        """);
  }

  private static void seedCatalog(Statement sql) throws SQLException {
    sql.execute("INSERT INTO account VALUES(1,'l065-fuzz','')");
    sql.execute("INSERT INTO game_character VALUES(1,1,0,'ProbeHero',0,75,500000,0)");
    sql.execute("INSERT INTO inventory_tab_map VALUES"
        + "('EQUIPMENT_TAB',0,'ROLE'),('MATERIAL_TAB',1,'ROLE')");
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
    sql.execute("INSERT INTO ItemInfo VALUES"
        + "(1,'" + GEAR + "',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',1,0,100.0,'Item/Weapon.xml'),"
        + "(2,'" + MATERIAL + "',1,'LOW','MATERIAL_TAB','','false',999,0,100.0,'Item/Material.xml')");
  }

  private static void seedRecoveryTicket(Database db, long ticket, int qty) throws SQLException {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO p14_salvage_recovery("
          + "ticket,uid,fee,native_bytes,id,character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,"
          + "enhance_level,created_at,option_choice,expire_time,tab) VALUES("
          + ticket + ",200010,500,X'01',10,1,5,5,200010,0,'" + GEAR
          + "',1,'RARE',100.0,1,0,7,'2026-01-01 00:00:00','','',0)");
      sql.execute("INSERT INTO p14_salvage_recovery_return(ticket,item_id,qty) VALUES("
          + ticket + ",'" + MATERIAL + "'," + qty + ")");
    }
  }

  private static void seedMaterialRow(
      Database db, long id, int slot, long serial, int qty, String expireTime) throws SQLException {
    String sql = "INSERT INTO character_inventory("
        + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab)"
        + " VALUES(?,?,?,?,?,0,?,2,'LOW',100.0,?,0,0,?,1)";
    try (Connection conn = db.open(); var ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setLong(2, OWNER);
      ps.setInt(3, slot);
      ps.setInt(4, slot);
      ps.setLong(5, serial);
      ps.setString(6, MATERIAL);
      ps.setInt(7, qty);
      ps.setString(8, expireTime);
      ps.executeUpdate();
    }
  }

  private static void seedLegacyMaterialRow(
      Database db, long id, int slot, long serial, int qty) throws SQLException {
    String sql = "INSERT INTO character_inventory("
        + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)"
        + " VALUES(?,?,?,?,?,0,?,2,'LOW',100.0,?,0,0,1)";
    try (Connection conn = db.open(); var ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setLong(2, OWNER);
      ps.setInt(3, slot);
      ps.setInt(4, slot);
      ps.setLong(5, serial);
      ps.setString(6, MATERIAL);
      ps.setInt(7, qty);
      ps.executeUpdate();
    }
  }

  private static SoloBalance soloBalance() {
    var props = new Properties();
    props.setProperty("solo.enabled", "true");
    return SoloBalance.from(props);
  }

  private static long scalar(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        var rs = stmt.executeQuery(sql)) {
      require(rs.next(), "missing scalar row");
      return rs.getLong(1);
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectBusinessRejection(ThrowingRunnable action, String expectedMessage)
      throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      require(expectedMessage.equals(expected.getMessage()),
          "expected '" + expectedMessage + "' but got '" + expected.getMessage() + "'");
      return;
    }
    throw new AssertionError("expected BusinessRejectionException: " + expectedMessage);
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
