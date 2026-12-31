/* 【模块职责】离线对抗回归：验证分解恢复库附魔/宝石孔位快照恢复、未快照扩展表拦截与孤儿行清理。
 * 【上游入口与下游输出】创建隔离 SQLite 库与 resource-minimal 配方，调用 DisassembleService 与 SalvageRecoveryVault。
 * 【线程模型与不变量】单进程独占临时库；恢复前后原生线协议字节、附魔与孔位 100% 一致，且不留僵尸票据或孤儿行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 SalvageVaultSnapshot 或 DisassembleService 清理集合时必须重跑本回归。
 */

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.NativeItemCodec;

public final class SalvageVaultEnchantSocketRegression {
  private static final long OWNER = 1L;
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final String SHARD = "material_Lapisium_Shard";
  private static final String STONE = "Event_Bind_EnhanceStone";
  private static final long START_GOLD = 500_000L;

  private SalvageVaultEnchantSocketRegression() {}

  public static void main(String[] args) throws Exception {
    Path resource = args.length > 0
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("jfzr-salvage-enchant-socket-");
    verifyEnchantAndSocketRestore(tempDir.resolve("enchant-socket.db"), resource);
    verifyUnsupportedExtensionRejection(tempDir.resolve("reject-ext.db"), resource);
    verifyNoOrphansOnDirectDisassemble(tempDir.resolve("direct-clean.db"), resource);
    verifyLegacyMinimalSchemaCompatibility(tempDir.resolve("legacy-minimal.db"), resource);
    verifyRestoreSkipsLeadingExpiredMaterial(tempDir.resolve("expired-material.db"), resource);
    System.out.println(
        "PASS SalvageVaultEnchantSocketRegression enchantSocketRestore=true "
            + "unsupportedRejected=true directCleanup=true legacyCompat=true expiredMaterialSkipped=true");
  }

  private static void verifyEnchantAndSocketRestore(Path dbFile, Path resource) throws Exception {
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    try (Database db = openSeededDb(dbFile, resource, true)) {
      long targetId = itemIdAt(db, 0, 5);
      long siblingId = itemIdAt(db, 0, 6);
      seedEnchantsAndSocket(db, targetId, siblingId);
      byte[] wireBefore = encodeGearAt(db, 0, 5);
      List<String> enchantsBefore = readEnchants(db, targetId);
      String socketBefore = readSocket(db, targetId);
      require(enchantsBefore.size() == 2 && !socketBefore.isEmpty(), "expected seeded enchants and socket");

      var service = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));
      service.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));

      require(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?", targetId) == 0,
          "target enchants should be cleared after disassemble");
      require(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=?", targetId) == 0,
          "target socket should be cleared after disassemble");
      require(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?", siblingId) == 1,
          "sibling enchant must remain untouched");
      require(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=?", siblingId) == 1,
          "sibling socket must remain untouched");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery") == 1, "ticket not persisted");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_enchant") == 2, "enchant snapshot missing");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_socket") == 1, "socket snapshot missing");

      var vault = new SalvageRecoveryVault(db);
      long ticket = vault.offers(OWNER).getFirst().ticket();
      var recovered = vault.restore(OWNER, ticket);
      require(recovered.item().id() == targetId, "restored row id mismatch");
      require(Arrays.equals(wireBefore, encodeGearAt(db, 0, 5)), "wire bytes changed after restore");
      require(enchantsBefore.equals(readEnchants(db, targetId)), "enchants mismatch after restore");
      require(socketBefore.equals(readSocket(db, targetId)), "socket mismatch after restore");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery") == 0, "ticket not deleted");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_enchant") == 0,
          "enchant snapshot not cascade-deleted");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_socket") == 0,
          "socket snapshot not cascade-deleted");
      expectRejected(() -> vault.restore(OWNER, ticket), "No active recovery for this character");
    }
  }

  private static void verifyUnsupportedExtensionRejection(Path dbFile, Path resource) throws Exception {
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    String[] cases = {
      "INSERT INTO p12_item_star_engrave(character_id,item_row_id,star_level,updated_at) VALUES(1,%d,3,1000)",
      "INSERT INTO p12_item_star_engrave_pieces(character_id,item_row_id,piece_slot,active,attempt_count,updated_at) VALUES(1,%d,0,1,2,1000)",
      "INSERT INTO p12_base_status_state(character_id,instance_id,base_status_id,current_value,increase_steps,override_count,block_expiration_ms,updated_at) VALUES(1,%d,'ATK',50.0,1,0,0,1000)",
      "INSERT INTO p12_dice_reforge_state(character_id,instance_id,option_slot,event_option_id,reforge_count,updated_at) VALUES(1,%d,0,'OPT_CRIT',1,1000)"
    };
    String[] cleanups = {
      "DELETE FROM p12_item_star_engrave",
      "DELETE FROM p12_item_star_engrave_pieces",
      "DELETE FROM p12_base_status_state",
      "DELETE FROM p12_dice_reforge_state"
    };
    try (Database db = openSeededDb(dbFile, resource, true)) {
      long targetId = itemIdAt(db, 0, 5);
      var formulas = new SalvageFormulas(resource);
      var vault = new SalvageRecoveryVault(db);
      for (int i = 0; i < cases.length; i++) {
        exec(db, cases[i].formatted(targetId));
        long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
        var service = new DisassembleService(db, formulas, new SplittableRandom(0));
        expectRejected(() -> service.execute(OWNER, List.of(new DisassembleService.Slot(0, 5))),
            "is not recoverable yet");
        require(vault.offers(OWNER).isEmpty(), "zombie ticket created");
        require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", targetId) == 1,
            "equipment lost on rejected vault capture");
        require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
            "gold changed on rejected vault capture");
        exec(db, cleanups[i]);
      }
    }
  }

  private static void verifyNoOrphansOnDirectDisassemble(Path dbFile, Path resource) throws Exception {
    System.setProperty("jfzr.p14.salvageRecoveryVault", "false");
    try (Database db = openSeededDb(dbFile, resource, true)) {
      long targetId = itemIdAt(db, 0, 5);
      long siblingId = itemIdAt(db, 0, 6);
      seedEnchantsAndSocket(db, targetId, siblingId);
      seedAllP12Extensions(db, targetId);
      seedAllP12Extensions(db, siblingId);

      var service = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));
      service.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));

      require(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?", targetId) == 0,
          "orphan enchant left");
      require(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=?", targetId) == 0,
          "orphan socket left");
      require(scalar(db, "SELECT count(*) FROM p12_item_star_engrave WHERE item_row_id=?", targetId) == 0,
          "orphan star engrave left");
      require(scalar(db, "SELECT count(*) FROM p12_item_star_engrave_pieces WHERE item_row_id=?", targetId) == 0,
          "orphan star engrave piece left");
      require(scalar(db, "SELECT count(*) FROM p12_base_status_state WHERE instance_id=?", targetId) == 0,
          "orphan base status left");
      require(scalar(db, "SELECT count(*) FROM p12_dice_reforge_state WHERE instance_id=?", targetId) == 0,
          "orphan dice reforge left");
      require(scalar(db, "SELECT count(*) FROM p12_item_star_engrave WHERE item_row_id=?", siblingId) == 1,
          "sibling star engrave must remain");
      require(scalar(db, "SELECT count(*) FROM p12_dice_reforge_state WHERE instance_id=?", siblingId) == 1,
          "sibling dice reforge must remain");
    }
  }

  private static void verifyLegacyMinimalSchemaCompatibility(Path dbFile, Path resource) throws Exception {
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    try (Database db = openSeededDb(dbFile, resource, false)) {
      long targetId = itemIdAt(db, 0, 5);
      byte[] wireBefore = encodeGearAt(db, 0, 5);
      var service = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));
      service.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
      var vault = new SalvageRecoveryVault(db);
      var recovered = vault.restore(OWNER, vault.offers(OWNER).getFirst().ticket());
      require(recovered.item().id() == targetId, "legacy restore row mismatch");
      require(Arrays.equals(wireBefore, encodeGearAt(db, 0, 5)), "legacy restore wire mismatch");
    }
  }

  private static void verifyRestoreSkipsLeadingExpiredMaterial(Path dbFile, Path resource) throws Exception {
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    try (Database db = openSeededDb(dbFile, resource, true)) {
      long targetId = itemIdAt(db, 0, 5);
      byte[] wireBefore = encodeGearAt(db, 0, 5);
      exec(db, """
          INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab)
          VALUES(1,0,0,200020,0,'material_Lapisium_Shard',2,'LOW',100.0,5,0,0,'2020-01-01 00:00:00',3)
          """);
      var service = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));
      service.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
      require(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=1")
          == 2, "expected granted unexpired shard stack at trailing slot");

      var vault = new SalvageRecoveryVault(db);
      var recovered = vault.restore(OWNER, vault.offers(OWNER).getFirst().ticket());
      require(recovered.item().id() == targetId, "restored gear id mismatch with leading expired shard");
      require(recovered.wallet() == START_GOLD, "gold not restored to start balance");
      require(Arrays.equals(wireBefore, encodeGearAt(db, 0, 5)), "wire bytes changed after expired-skip restore");
      require(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=0")
          == 5, "leading expired shard stack must remain untouched");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=1")
          == 0, "trailing valid shard stack must be consumed");

      service.execute(OWNER, List.of(new DisassembleService.Slot(0, 6)));
      exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=1");
      long ticket = vault.offers(OWNER).getFirst().ticket();
      long goldBeforeFail = scalar(db, "SELECT gold FROM game_character WHERE id=1");
      expectRejected(() -> vault.restore(OWNER, ticket), "Missing granted materials to return");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=?", ticket) == 1,
          "ticket must remain after expired-only rejection");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBeforeFail,
          "gold must roll back after expired-only rejection");
      require(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=0")
          == 5, "expired shard stack must remain intact after rejection");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=0 AND slot_index=6")
          == 0, "gear must not be restored on expired-only rejection");
    }
  }

  private static Database openSeededDb(Path dbFile, Path resource, boolean withExtensions) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbFile.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db, resource.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    seedCoreTables(db, resource);
    if (withExtensions) {
      createExtensionTables(db);
    }
    return db;
  }

  private static void seedCoreTables(Database db, Path resource) throws Exception {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'vault-test','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'VaultHero',0,75," + START_GOLD + ")");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
      sql.execute("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT, ItemLevel INTEGER, Grade TEXT,
            InventoryTab TEXT, EquipInfo_EquipPart TEXT, Disassemblable TEXT,
            MaxStackCount INTEGER, MaxPossessionLimit INTEGER, EquipInfo_MaxDurability REAL,
            src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)
          """);
      sql.execute("""
          INSERT INTO ItemInfo VALUES
            (1,'EQ_BlueSpring_75_01_Sword_00',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',1,0,100.0,'Item/Weapon.xml','AttackPower','120'),
            (2,'material_Lapisium_Shard',1,'LOW','MATERIAL_TAB','','false',999,0,100.0,'Item/Material.xml',NULL,NULL),
            (3,'Event_Bind_EnhanceStone',1,'LOW','CONSUME_TAB','','false',999,0,100.0,'Item/Consume.xml',NULL,NULL)
          """);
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
      sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing(instance_id INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,misses INTEGER NOT NULL DEFAULT 0)");
      sql.execute("""
          INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
          VALUES
            (1,5,5,200001,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',100.0,1,0,9,0),
            (1,6,6,200002,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',100.0,1,0,5,0)
          """);
      sql.execute("UPDATE item_serial_seq SET next_serial=200010 WHERE id=1");
    }
  }

  private static void createExtensionTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      EnchantService.ensureSchema(conn);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets (
            character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,
            socket_count INTEGER NOT NULL DEFAULT 0 CHECK(socket_count BETWEEN 0 AND 2),
            primary_socket_shape_id TEXT NOT NULL DEFAULT '',
            secondary_socket_shape_id TEXT NOT NULL DEFAULT '',
            primary_jewel_id TEXT NOT NULL DEFAULT '',
            secondary_jewel_id TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, item_row_id))
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_item_star_engrave (
            character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,
            star_level INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, item_row_id))
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces (
            character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,
            piece_slot INTEGER NOT NULL, active INTEGER NOT NULL DEFAULT 0,
            attempt_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, item_row_id, piece_slot))
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_base_status_state (
            character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL,
            base_status_id TEXT NOT NULL, current_value REAL NOT NULL DEFAULT 0,
            increase_steps INTEGER NOT NULL DEFAULT 0, override_count INTEGER NOT NULL DEFAULT 0,
            block_expiration_ms INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, instance_id))
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_dice_reforge_state (
            character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL,
            option_slot INTEGER NOT NULL, event_option_id TEXT NOT NULL,
            reforge_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, instance_id, option_slot))
          """);
    }
  }

  private static void seedEnchantsAndSocket(Database db, long targetId, long siblingId) throws SQLException {
    exec(db, """
        INSERT INTO character_item_enchants(
          character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,
          increase_type,stat_value,relative_rate,market_product_id,applied_at)
        VALUES
          (1,%d,0,'ENC_ATK_01','Scroll_Atk_01','RARE','AttackPower','PLUS',42.5,0.0,0,1700000001),
          (1,%d,1,'ENC_CRIT_02','Scroll_Crit_02','LEGENDARY','Critical','RATE',0.0,3.25,77,1700000002),
          (1,%d,0,'ENC_SIB_01','Scroll_Atk_01','RARE','AttackPower','PLUS',10.0,0.0,0,1700000003)
        """.formatted(targetId, targetId, siblingId));
    exec(db, """
        INSERT INTO p12_item_jewel_sockets(
          character_id,item_row_id,socket_count,primary_socket_shape_id,
          secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at)
        VALUES
          (1,%d,2,'SHAPE_RED','SHAPE_BLUE','','',1700000100),
          (1,%d,1,'SHAPE_GREEN','','','',1700000101)
        """.formatted(targetId, siblingId));
  }

  private static void seedAllP12Extensions(Database db, long itemId) throws SQLException {
    exec(db, "INSERT INTO p12_item_star_engrave VALUES(1,%d,4,1700000200)".formatted(itemId));
    exec(db, "INSERT INTO p12_item_star_engrave_pieces VALUES(1,%d,0,1,3,1700000201)".formatted(itemId));
    exec(db, "INSERT INTO p12_base_status_state VALUES(1,%d,'BASE_ATK',88.5,2,1,0,1700000202)".formatted(itemId));
    exec(db, "INSERT INTO p12_dice_reforge_state VALUES(1,%d,0,'DICE_OPT_1',2,1700000203)".formatted(itemId));
  }

  private static List<String> readEnchants(Database db, long inventoryId) throws SQLException {
    var rows = new ArrayList<String>();
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("""
            SELECT slot_index,enchant_id,scroll_item_id,grade,stat_key,increase_type,
              stat_value,relative_rate,market_product_id,applied_at
            FROM character_item_enchants WHERE character_id=1 AND inventory_id=? ORDER BY slot_index
            """)) {
      ps.setLong(1, inventoryId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(rs.getInt(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|"
              + rs.getString(4) + "|" + rs.getString(5) + "|" + rs.getString(6) + "|"
              + rs.getDouble(7) + "|" + rs.getDouble(8) + "|" + rs.getLong(9) + "|" + rs.getLong(10));
        }
      }
    }
    return rows;
  }

  private static String readSocket(Database db, long itemRowId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("""
            SELECT socket_count,primary_socket_shape_id,secondary_socket_shape_id,
              primary_jewel_id,secondary_jewel_id,updated_at
            FROM p12_item_jewel_sockets WHERE character_id=1 AND item_row_id=?
            """)) {
      ps.setLong(1, itemRowId);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          return "";
        }
        return rs.getInt(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|"
            + rs.getString(4) + "|" + rs.getString(5) + "|" + rs.getLong(6);
      }
    }
  }

  private static byte[] encodeGearAt(Database db, int tab, int slot) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT id,item_row_id,option_choice FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=?")) {
      ps.setInt(1, tab);
      ps.setInt(2, slot);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "missing gear at tab=" + tab + " slot=" + slot);
        var row = new FeatureDb.InvRow(rs.getLong(1), slot, tab, rs.getLong(2), GEAR, 1, false, rs.getString(3));
        return NativeItemCodec.encode(InventoryItemBusiness.inventory(conn, row, 1));
      }
    }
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
    try (Connection conn = db.open()) {
      return SalvageVaultSnapshot.count(conn, sql, args);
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
