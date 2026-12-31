// 【模块职责】验证开启商人恢复保险库时，7 张扩展表及镶嵌宝石在 MerchantRecoveryVault.capture 阶段预检降级返回 null 而非抛异常回滚。
// 【上游入口与下游输出】构造启用 SoloBalance 与 jfzr.p14.merchantRecoveryVault 的隔离 SQLite 库，直接驱动 MerchantRecoveryVault.capture 与 L066_RebuyPreviewAndVaultGuard。
// 【线程模型与不变量】单进程独占临时库；可快照装备成功捕获入库、不可快照装备返回 null 平滑回退、满 64 槽仍按原契约拒绝、极简库不报缺表错。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L066_RebuyPreviewAndVaultGuard 或 MerchantRecoveryVault.capture 预检条件后重跑本回归。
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
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.redteam.guards.L066_RebuyPreviewAndVaultGuard;

public final class MerchantRecoveryVaultPrecheckRegression {
  private static final String FLAG = "jfzr.p14.merchantRecoveryVault";
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final long START_GOLD = 500_000L;
  private static final long SELL_PRICE = 750L;

  private MerchantRecoveryVaultPrecheckRegression() {}

  public static void main(String[] args) throws Exception {
    Path resource = args.length > 0
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("jfzr-vault-precheck-");
    String prevFlag = System.getProperty(FLAG);
    System.setProperty(FLAG, "true");
    try {
      verifyEligibleAndAllUnsupportedFallbacks(tempDir.resolve("full.db"), resource);
      verifyMinimalSchemaWithoutExtensionTables(tempDir.resolve("minimal.db"), resource);
      verifyFullVaultStillRefuses(tempDir.resolve("cap64.db"), resource);
      System.out.println(
          "PASS MerchantRecoveryVaultPrecheckRegression eligibleVault=true "
              + "unsupportedFallbacks=9 minimalSchema=true fullVaultRefused=true");
    } finally {
      if (prevFlag == null) {
        System.clearProperty(FLAG);
      } else {
        System.setProperty(FLAG, prevFlag);
      }
      deleteTree(tempDir);
    }
  }

  private static void verifyEligibleAndAllUnsupportedFallbacks(Path dbFile, Path resource)
      throws Exception {
    try (Database db = openSeededDb(dbFile, resource, true)) {
      verifyVaultCapture(db, 101L, 1, 10001L, false);
      verifyVaultCapture(db, 102L, 2, 10002L, true);

      verifyFallbackCase(db, 201L, 3, 20001L, "p3_worn",
          "INSERT INTO p3_worn(instance) VALUES(201)");
      verifyFallbackCase(db, 202L, 4, 20002L, "p3_dye",
          "INSERT INTO p3_dye(instance,channel,color) VALUES(202,0,112233)");
      verifyFallbackCase(db, 203L, 5, 20003L, "p12_item_star_engrave",
          "INSERT INTO p12_item_star_engrave(character_id,item_row_id,star_level,updated_at) "
              + "VALUES(1,203,1,1700000001)");
      verifyFallbackCase(db, 204L, 6, 20004L, "p12_item_star_engrave_pieces",
          "INSERT INTO p12_item_star_engrave_pieces(character_id,item_row_id,piece_slot,active,"
              + "attempt_count,updated_at) VALUES(1,204,0,1,1,1700000001)");
      verifyFallbackCase(db, 205L, 7, 20005L, "p12_base_status_state",
          "INSERT INTO p12_base_status_state(instance_id) VALUES(205)");
      verifyFallbackCase(db, 206L, 8, 20006L, "p12_dice_reforge_state",
          "INSERT INTO p12_dice_reforge_state(instance_id) VALUES(206)");
      verifyFallbackCase(db, 207L, 9, 20007L, "pending_reidentify_options",
          "INSERT INTO pending_reidentify_options(character_id,instance_id) VALUES(1,207)");
      verifyFallbackCase(db, 208L, 10, 20008L, "socketed_primary_jewel",
          "INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,"
              + "primary_jewel_id,secondary_jewel_id,updated_at) "
              + "VALUES(1,208,2,'Jewel_Atk_01','',1700000001)");
      verifyFallbackCase(db, 209L, 11, 20009L, "socketed_secondary_jewel",
          "INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,"
              + "primary_jewel_id,secondary_jewel_id,updated_at) "
              + "VALUES(1,209,2,'','Jewel_Crit_02',1700000001)");
    }
  }

  private static void verifyVaultCapture(
      Database db, long id, int slot, long serial, boolean withEmptySocket) throws Exception {
    seedGear(db, id, slot, serial);
    if (withEmptySocket) {
      exec(db, "INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,"
          + "primary_socket_shape_id,secondary_socket_shape_id,primary_jewel_id,"
          + "secondary_jewel_id,updated_at) VALUES(1," + id + ",2,'RED','BLUE','','',1700000001)");
    }
    long before = scalar(db, "SELECT count(*) FROM p14_salvage_recovery");
    var intent = new MerchantRecoveryVault.SaleIntent(OWNER, VENDOR, id, 1, SELL_PRICE);
    MerchantRecoveryVault.Pending pending = EconomyTransaction.write(db, conn -> {
      require(!L066_RebuyPreviewAndVaultGuard.hasUnsupportedSnapshotState(conn, OWNER, id),
          "eligible item must pass snapshot precheck: id=" + id);
      require(L066_RebuyPreviewAndVaultGuard.canCaptureIntoVault(conn, OWNER, id),
          "eligible item must pass canCaptureIntoVault: id=" + id);
      return MerchantRecoveryVault.capture(conn, db, intent);
    });
    require(pending != null, "eligible gear must be captured into recovery vault: id=" + id);
    require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery") == before + 1,
        "eligible gear must insert snapshot row: id=" + id);
  }

  private static void verifyFallbackCase(
      Database db, long id, int slot, long serial, String label, String seedExtensionSql)
      throws Exception {
    seedGear(db, id, slot, serial);
    exec(db, seedExtensionSql);
    long before = scalar(db, "SELECT count(*) FROM p14_salvage_recovery");
    var intent = new MerchantRecoveryVault.SaleIntent(OWNER, VENDOR, id, 1, SELL_PRICE);
    MerchantRecoveryVault.Pending pending = EconomyTransaction.write(db, conn -> {
      require(L066_RebuyPreviewAndVaultGuard.hasUnsupportedSnapshotState(conn, OWNER, id),
          "expected hasUnsupportedSnapshotState=true for " + label);
      require(!L066_RebuyPreviewAndVaultGuard.canCaptureIntoVault(conn, OWNER, id),
          "expected canCaptureIntoVault=false for " + label);
      return MerchantRecoveryVault.capture(conn, db, intent);
    });
    require(pending == null,
        "unsupported gear must return null from MerchantRecoveryVault.capture for " + label);
    require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery") == before,
        "fallback must not write p14_salvage_recovery row for " + label);
  }

  private static void verifyMinimalSchemaWithoutExtensionTables(Path dbFile, Path resource)
      throws Exception {
    try (Database db = openSeededDb(dbFile, resource, false)) {
      seedGear(db, 301L, 1, 30001L);
      var intent = new MerchantRecoveryVault.SaleIntent(OWNER, VENDOR, 301L, 1, SELL_PRICE);
      MerchantRecoveryVault.Pending pending = EconomyTransaction.write(db, conn -> {
        require(!L066_RebuyPreviewAndVaultGuard.hasUnsupportedSnapshotState(conn, OWNER, 301L),
            "minimal schema without extension tables must not fail precheck");
        return MerchantRecoveryVault.capture(conn, db, intent);
      });
      require(pending != null, "minimal schema clean gear must still enter vault");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery") == 1,
          "minimal schema clean gear must insert snapshot row");
    }
  }

  private static void verifyFullVaultStillRefuses(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource, true)) {
      for (int i = 1; i <= SalvageVaultSnapshot.CAPACITY; i++) {
        exec(db, "INSERT INTO p14_salvage_recovery(ticket,uid,fee,native_bytes,id,character_id,"
            + "slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,"
            + "durability,stack_count,equipped,enhance_level,tab) VALUES("
            + i + "," + (80000 + i) + ",0,X'01'," + (7000 + i) + ",1,0,0," + (80000 + i)
            + ",0,'" + GEAR + "',1,'RARE',100.0,1,0,0,0)");
      }
      seedGear(db, 401L, 1, 40001L);
      var intent = new MerchantRecoveryVault.SaleIntent(OWNER, VENDOR, 401L, 1, SELL_PRICE);
      try {
        EconomyTransaction.write(db, conn -> MerchantRecoveryVault.capture(conn, db, intent));
        throw new AssertionError("full 64-slot vault must still reject clean singleton capture");
      } catch (IllegalArgumentException expected) {
        require("Full salvage recovery vault".equals(expected.getMessage()),
            "unexpected full-vault rejection: " + expected.getMessage());
      }
    }
  }

  private static Database openSeededDb(Path dbFile, Path resource, boolean withExtensions)
      throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbFile.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db, resource.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    seedCoreTables(db);
    if (withExtensions) {
      createExtensionTables(db);
    }
    return db;
  }

  private static void seedCoreTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'vault-precheck','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'VaultHero',1,75," + START_GOLD + ")");
      sql.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType TEXT)");
      sql.execute("INSERT INTO ClassInfo VALUES(1,'WARRIOR','1')");
      sql.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY,IsCanonical INTEGER)");
      sql.execute("INSERT INTO ShopInfo VALUES(1,1)");
      sql.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Shop_table TEXT,Shop_row_id INTEGER)");
      sql.execute("INSERT INTO FixedNpcInfo VALUES(1,'" + VENDOR + "','ShopInfo',1)");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
      sql.execute("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE')");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,36,0,'GeneralInfo_CN.xml')");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT, ItemLevel INTEGER, Grade TEXT,
            InventoryTab TEXT, EquipInfo_EquipPart TEXT, Disassemblable TEXT,
            SellPrice INTEGER, PriceCategory TEXT, CanSellTotheShop TEXT,
            MaxStackCount INTEGER, MaxPossessionLimit INTEGER, EquipInfo_MaxDurability REAL,
            src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)
          """);
      sql.execute("""
          INSERT INTO ItemInfo VALUES
            (1,'EQ_BlueSpring_75_01_Sword_00',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',
             750,'WEAPON','true',1,0,100.0,'Item/Weapon.xml','AttackPower','120')
          """);
      sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing(instance_id INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,misses INTEGER NOT NULL DEFAULT 0)");
      sql.execute("UPDATE item_serial_seq SET next_serial=500000 WHERE id=1");
    }
  }

  private static void createExtensionTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("CREATE TABLE IF NOT EXISTS p3_worn(instance INTEGER PRIMARY KEY)");
      sql.execute("CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER NOT NULL,channel INTEGER NOT NULL,color INTEGER NOT NULL,PRIMARY KEY(instance,channel))");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_item_star_engrave (
            character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,
            star_level INTEGER NOT NULL DEFAULT 0 CHECK(star_level >= 0),
            updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, item_row_id))
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces (
            character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,
            piece_slot INTEGER NOT NULL CHECK(piece_slot >= 0),
            active INTEGER NOT NULL DEFAULT 0 CHECK(active IN (0, 1)),
            attempt_count INTEGER NOT NULL DEFAULT 0 CHECK(attempt_count >= 0),
            updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, item_row_id, piece_slot))
          """);
      sql.execute("CREATE TABLE IF NOT EXISTS p12_base_status_state(instance_id INTEGER PRIMARY KEY)");
      sql.execute("CREATE TABLE IF NOT EXISTS p12_dice_reforge_state(instance_id INTEGER PRIMARY KEY)");
      sql.execute("CREATE TABLE IF NOT EXISTS pending_reidentify_options(character_id INTEGER NOT NULL,instance_id INTEGER NOT NULL PRIMARY KEY)");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets (
            character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,
            socket_count INTEGER NOT NULL DEFAULT 0,
            primary_socket_shape_id TEXT NOT NULL DEFAULT '',
            secondary_socket_shape_id TEXT NOT NULL DEFAULT '',
            primary_jewel_id TEXT NOT NULL DEFAULT '',
            secondary_jewel_id TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, item_row_id))
          """);
      SalvageVaultSnapshot.makeTables(conn);
    }
  }

  private static void seedGear(Database db, long id, int slot, long serial) throws SQLException {
    exec(db, """
        INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
        VALUES(%d,1,%d,%d,%d,0,'%s',1,'RARE',100.0,1,0,7,0)
        """.formatted(id, slot, slot, serial, GEAR));
  }

  private static long scalar(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open()) {
      return SalvageVaultSnapshot.count(conn, sql, args);
    }
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception ignored) {
      // Best-effort temp directory cleanup.
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
