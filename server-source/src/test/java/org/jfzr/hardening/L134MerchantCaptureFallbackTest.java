/* 【模块职责】回归验证 MerchantRecoveryVault.capture 在 64 槽满仓与不支持扩展态时返回 null 并安全回退普通回购。
 * 【上游入口与下游输出】构造隔离 SQLite 库，在开启 jfzr.p14.merchantRecoveryVault=true 时直接校验 MerchantRecoveryVault.capture。
 * 【线程模型与不变量】单进程独占临时库；预检只读无建表副作用，回退返回 null 不抛异常，真实数据冲突仍抛异常绝不吞错。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 MerchantRecoveryVault.capture 或 SalvageVaultSnapshot 预检后重跑本测试。
 */

package org.jfzr.hardening;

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
import org.jfzr.economy.MerchantRecoveryVault;
import org.jfzr.protocol.InventoryItemBusiness;

public final class L134MerchantCaptureFallbackTest {
  private static final String FLAG = "jfzr.p14.merchantRecoveryVault";
  private static final long OWNER = 1L;
  private static final long OTHER_OWNER = 2L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final long START_GOLD = 200_000L;
  private static final long SELL_PRICE = 1_250L;

  private L134MerchantCaptureFallbackTest() {}

  public static void main(String[] args) throws Exception {
    Path resource = args.length > 0
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("jfzr-l134-merchant-capture-fallback-");
    System.setProperty(FLAG, "true");
    try {
      verifyDyeAndWearFallback(tempDir.resolve("dye-wear.db"), resource);
      verifyExtensionTablesFallback(tempDir.resolve("extension-state.db"), resource);
      verifyFull64SlotVaultFallback(tempDir.resolve("full-64-slots.db"), resource);
      verifyRealConflictStillThrows(tempDir.resolve("real-conflict.db"), resource);
      verifyMinimalSchemaStillCaptures(tempDir.resolve("minimal-schema.db"), resource);
    } finally {
      System.clearProperty(FLAG);
    }
    System.out.println(
        "PASS L134MerchantCaptureFallbackTest dyeWearFallback=true "
            + "extensionFallback=true fullVaultFallback=true "
            + "realConflictThrows=true minimalSchemaCapture=true");
  }

  private static void verifyDyeAndWearFallback(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource, true)) {
      long dyeId = seedGear(db, OWNER, 1, 200101);
      long wornId = seedGear(db, OWNER, 2, 200102);
      exec(db, "INSERT INTO p3_dye(instance,channel,color) VALUES(" + dyeId + ",0,16711680)");
      exec(db, "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(1,0,2," + wornId + ",1)");

      assertCaptureReturnsNull(db, OWNER, dyeId);
      assertCaptureReturnsNull(db, OWNER, wornId);
      require(scalar(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p14_salvage_recovery'") == 0,
          "预检回退为纯只读，不得提前创建 p14_salvage_recovery 表");
    }
  }

  private static void verifyExtensionTablesFallback(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource, true)) {
      long engraveId = seedGear(db, OWNER, 1, 200201);
      long piecesId = seedGear(db, OWNER, 2, 200202);
      long baseStatusId = seedGear(db, OWNER, 3, 200203);
      long diceReforgeId = seedGear(db, OWNER, 4, 200204);
      long reidentifyId = seedGear(db, OWNER, 5, 200205);

      exec(db, "INSERT INTO p12_item_star_engrave(character_id,item_row_id,star_level,updated_at) "
          + "VALUES(1," + engraveId + ",3,1700000001)");
      exec(db, "INSERT INTO p12_item_star_engrave_pieces(character_id,item_row_id,piece_slot,active,attempt_count,updated_at) "
          + "VALUES(1," + piecesId + ",0,1,1,1700000002)");
      exec(db, "INSERT INTO p12_base_status_state(instance_id,payload) VALUES(" + baseStatusId + ",'{}')");
      exec(db, "INSERT INTO p12_dice_reforge_state(instance_id,payload) VALUES(" + diceReforgeId + ",'{}')");
      exec(db, "INSERT INTO pending_reidentify_options("
          + "character_id,instance_id,candidate_options_json,baseline_options_json,"
          + "locked_indices_json,created_at_ms) "
          + "VALUES(1," + reidentifyId + ",'[]','[]','[]',1700000003)");

      assertCaptureReturnsNull(db, OWNER, engraveId);
      assertCaptureReturnsNull(db, OWNER, piecesId);
      assertCaptureReturnsNull(db, OWNER, baseStatusId);
      assertCaptureReturnsNull(db, OWNER, diceReforgeId);
      assertCaptureReturnsNull(db, OWNER, reidentifyId);
    }
  }

  private static void verifyFull64SlotVaultFallback(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource, false)) {
      for (int i = 0; i < 64; i++) {
        long itemId = seedGear(db, OWNER, 1, 300001 + i);
        captureAndRemoveInventory(db, OWNER, itemId);
      }
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE character_id=?", OWNER) == 64,
          "前 64 件装备必须占满恢复金库 64 槽");

      long sixtyFifthId = seedGear(db, OWNER, 1, 300065);
      assertCaptureReturnsNull(db, OWNER, sixtyFifthId);
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE character_id=?", OWNER) == 64,
          "第 65 件装备回退后恢复金库仍保持 64 槽上限");

      long otherOwnerItem = seedGear(db, OTHER_OWNER, 1, 300066);
      captureAndRemoveInventory(db, OTHER_OWNER, otherOwnerItem);
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE character_id=?", OTHER_OWNER) == 1,
          "容量预检按 character_id 隔离，不得误拦其他角色");
    }
  }

  private static void verifyRealConflictStillThrows(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource, false)) {
      long conflictId = seedGear(db, OWNER, 1, 200401);
      exec(db, "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id) "
          + "VALUES(1,'MAIN_WEAPON',1," + conflictId + ")");
      try (Connection conn = db.open()) {
        var intent = new MerchantRecoveryVault.SaleIntent(OWNER, VENDOR, conflictId, 1, SELL_PRICE);
        try {
          MerchantRecoveryVault.capture(conn, db, intent);
          throw new AssertionError("character_equipment 真实数据冲突必须继续抛异常，不得静默回退");
        } catch (IllegalArgumentException expected) {
          require(expected.getMessage() != null
                  && expected.getMessage().contains("Item is not available for a single-owner recovery snapshot"),
              "异常信息不符: " + expected.getMessage());
        }
      }
    }
  }

  private static void verifyMinimalSchemaStillCaptures(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource, false)) {
      long itemId = seedGear(db, OWNER, 1, 200501);
      captureAndRemoveInventory(db, OWNER, itemId);
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE character_id=?", OWNER) == 1,
          "精简库无扩展表且首次运行无 p14_salvage_recovery 时应正常捕获进金库");
    }
  }

  private static void captureAndRemoveInventory(Database db, long owner, long instanceId)
      throws SQLException {
    try (Connection conn = db.open(); Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        var intent = new MerchantRecoveryVault.SaleIntent(owner, VENDOR, instanceId, 1, SELL_PRICE);
        MerchantRecoveryVault.Pending pending = MerchantRecoveryVault.capture(conn, db, intent);
        require(pending != null, "预期符合条件的单件装备正常进入恢复金库: instance=" + instanceId);
        try (var del = conn.prepareStatement("DELETE FROM character_inventory WHERE id=? AND character_id=?")) {
          del.setLong(1, instanceId);
          del.setLong(2, owner);
          require(del.executeUpdate() == 1, "应删除已捕获测试装备行");
        }
        tx.execute("COMMIT");
      } catch (Exception failure) {
        tx.execute("ROLLBACK");
        throw failure;
      }
    }
  }

  private static void assertCaptureReturnsNull(Database db, long owner, long instanceId)
      throws SQLException {
    try (Connection conn = db.open()) {
      var intent = new MerchantRecoveryVault.SaleIntent(owner, VENDOR, instanceId, 1, SELL_PRICE);
      MerchantRecoveryVault.Pending pending = MerchantRecoveryVault.capture(conn, db, intent);
      require(pending == null, "预期 MerchantRecoveryVault.capture 返回 null，实际为非空: instance=" + instanceId);
    }
  }

  private static Database openSeededDb(Path dbFile, Path resource, boolean withExtensionTables)
      throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbFile.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db, resource.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    seedCoreTables(db);
    if (withExtensionTables) {
      createUnsupportedExtensionTables(db);
    }
    return db;
  }

  private static void seedCoreTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l134-fallback','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'L134Fallback',0,75," + START_GOLD + "),"
          + "(2,1,1,'L134Other',0,75," + START_GOLD + ")");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
      sql.execute("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE')");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion"
          + "(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo"
          + "(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT, ItemLevel INTEGER, Grade TEXT,
            InventoryTab TEXT, EquipInfo_EquipPart TEXT, Disassemblable TEXT,
            MaxStackCount INTEGER, MaxPossessionLimit INTEGER, EquipInfo_MaxDurability REAL,
            SellPrice INTEGER, PriceCategory TEXT, CanSellTotheShop TEXT,
            src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)
          """);
      sql.execute("""
          INSERT INTO ItemInfo VALUES
            (1,'EQ_BlueSpring_75_01_Sword_00',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',
             1,0,100.0,%d,'WEAPON','true','Item/Weapon.xml','AttackPower','120')
          """.formatted(SELL_PRICE));
      sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing"
          + "(instance_id INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,misses INTEGER NOT NULL DEFAULT 0)");
      sql.execute("UPDATE item_serial_seq SET next_serial=400000 WHERE id=1");
    }
  }

  private static void createUnsupportedExtensionTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p3_worn(
            character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
            tab INTEGER NOT NULL,
            slot INTEGER NOT NULL,
            instance INTEGER NOT NULL UNIQUE REFERENCES character_inventory(id) ON DELETE CASCADE,
            visible INTEGER NOT NULL DEFAULT 1 CHECK(visible IN(0,1)),
            PRIMARY KEY(character_id,tab,slot))
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p3_dye(
            instance INTEGER NOT NULL REFERENCES character_inventory(id) ON DELETE CASCADE,
            channel INTEGER NOT NULL CHECK(channel BETWEEN 0 AND 3),
            color INTEGER NOT NULL,
            PRIMARY KEY(instance,channel))
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_item_star_engrave(
            character_id INTEGER NOT NULL,
            item_row_id INTEGER NOT NULL,
            star_level INTEGER NOT NULL DEFAULT 0 CHECK(star_level >= 0),
            updated_at INTEGER NOT NULL,
            PRIMARY KEY(character_id,item_row_id))
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces(
            character_id INTEGER NOT NULL,
            item_row_id INTEGER NOT NULL,
            piece_slot INTEGER NOT NULL CHECK(piece_slot >= 0),
            active INTEGER NOT NULL DEFAULT 0 CHECK(active IN (0, 1)),
            attempt_count INTEGER NOT NULL DEFAULT 0 CHECK(attempt_count >= 0),
            updated_at INTEGER NOT NULL,
            PRIMARY KEY(character_id,item_row_id,piece_slot))
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_base_status_state(
            instance_id INTEGER PRIMARY KEY,
            payload TEXT NOT NULL)
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_dice_reforge_state(
            instance_id INTEGER PRIMARY KEY,
            payload TEXT NOT NULL)
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS pending_reidentify_options(
            character_id INTEGER NOT NULL,
            instance_id INTEGER NOT NULL,
            candidate_options_json TEXT NOT NULL,
            baseline_options_json TEXT NOT NULL DEFAULT '',
            locked_indices_json TEXT NOT NULL,
            protector_item_id TEXT NOT NULL DEFAULT '',
            evaluation_item_id TEXT NOT NULL DEFAULT '',
            catalyst_item_id TEXT NOT NULL DEFAULT '',
            created_at_ms INTEGER NOT NULL,
            PRIMARY KEY(character_id,instance_id))
          """);
    }
  }

  private static long seedGear(Database db, long owner, int slot, long serial) throws SQLException {
    exec(db, """
        INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
        VALUES (%d,%d,%d,%d,0,'%s',1,'RARE',100.0,1,0,7,0)
        """.formatted(owner, slot, slot, serial, GEAR));
    return scalar(db,
        "SELECT id FROM character_inventory WHERE character_id=? AND tab=0 AND slot_index=?",
        owner, slot);
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open(); var ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "查询未返回标量结果");
        return rs.getLong(1);
      }
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
