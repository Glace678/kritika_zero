/* 【模块职责】离线对抗回归：验证商人恢复保险箱在出售带附魔与宝石槽装备时清理主表扩展行并无冲突赎回。
 * 【上游入口与下游输出】创建隔离 SQLite 临时库，经 TownShopSync.sell、BuyBackService.restore 与 MerchantRecoveryVault.restore 校验。
 * 【线程模型与不变量】单进程独占临时库；16 笔窗口内与轮换后赎回字节、附魔、宝石槽 100% 一致，关闭开关与极简库向后兼容。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 SalvageVaultSnapshot 清理逻辑或 MerchantRecoveryVault.settle 时必须重跑本回归。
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
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.NativeItemCodec;

public final class MerchantRecoveryEnchantSocketRegression {
  private static final String FLAG = "jfzr.p14.merchantRecoveryVault";
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final long START_GOLD = 500_000L;
  private static final long SELL_PRICE = 750L;

  private MerchantRecoveryEnchantSocketRegression() {}

  public static void main(String[] args) throws Exception {
    Path resource = args.length > 0
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("jfzr-merchant-enchant-socket-");
    verifyWindowBuyBack(tempDir.resolve("window-buyback.db"), resource);
    verifyRotatedVaultRestore(tempDir.resolve("rotated-vault.db"), resource);
    verifyEnchantOnlyAndSocketOnlyRestore(tempDir.resolve("enchant-or-socket.db"), resource);
    verifyVaultDisabledCleansAllExtensionsNoOrphans(tempDir.resolve("vault-disabled.db"), resource);
    verifyLegacyMinimalSchemaCompatibility(tempDir.resolve("legacy-minimal.db"), resource);
    System.out.println(
        "PASS MerchantRecoveryEnchantSocketRegression windowBuyBack=true "
            + "rotatedRestore=true enchantOrSocketRestore=true vaultDisabledNoOrphans=true "
            + "legacyCompat=true");
  }

  private static void verifyWindowBuyBack(Path dbFile, Path resource) throws Exception {
    System.setProperty(FLAG, "true");
    try (Database db = openSeededDb(dbFile, resource, true)) {
      long targetId = itemIdAt(db, 0, 5);
      long siblingId = itemIdAt(db, 0, 6);
      seedEnchantsAndSocket(db, targetId, siblingId);
      byte[] wireBefore = encodeGearAt(db, 0, 5);
      List<String> enchantsBefore = readEnchants(db, targetId);
      String socketBefore = readSocket(db, targetId);
      require(enchantsBefore.size() == 2 && !socketBefore.isEmpty(), "expected seeded enchants and socket");

      long walletAfterSell = TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);
      require(walletAfterSell == START_GOLD + SELL_PRICE, "unexpected wallet after sell");
      assertTargetPurgedAndSiblingIntact(db, targetId, siblingId);
      require(scalar(db, "SELECT count(*) FROM p14_merchant_recovery") == 1, "merchant ticket missing");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_enchant") == 2, "enchant snapshot missing");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_socket") == 1, "socket snapshot missing");

      var buyBack = new BuyBackService(db);
      long saleTicket = buyBack.list(OWNER, VENDOR).getFirst().ticket();
      var restored = buyBack.restore(OWNER, VENDOR, saleTicket);
      require(restored.instance() == targetId && restored.tab() == 0 && restored.slot() == 5,
          "restored slot or row id mismatch");
      require(restored.wallet() == START_GOLD, "wallet mismatch after buyback");
      assertRestoredExact(db, targetId, wireBefore, enchantsBefore, socketBefore);
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery") == 0, "vault ticket not deleted");
      require(scalar(db, "SELECT count(*) FROM p14_merchant_recovery") == 0, "merchant link not deleted");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_enchant") == 0,
          "enchant snapshot not cascade-deleted");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_socket") == 0,
          "socket snapshot not cascade-deleted");
      expectRejected(() -> buyBack.restore(OWNER, VENDOR, saleTicket), "No such sale");
    } finally {
      System.clearProperty(FLAG);
    }
  }

  private static void verifyRotatedVaultRestore(Path dbFile, Path resource) throws Exception {
    System.setProperty(FLAG, "true");
    try (Database db = openSeededDb(dbFile, resource, true)) {
      long targetId = itemIdAt(db, 0, 5);
      long siblingId = itemIdAt(db, 0, 6);
      seedEnchantsAndSocket(db, targetId, siblingId);
      byte[] wireBefore = encodeGearAt(db, 0, 5);
      List<String> enchantsBefore = readEnchants(db, targetId);
      String socketBefore = readSocket(db, targetId);

      long wallet = TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);
      assertTargetPurgedAndSiblingIntact(db, targetId, siblingId);
      long targetVaultTicket = scalar(db, "SELECT ticket FROM p14_salvage_recovery WHERE id=?", targetId);

      for (int i = 1; i <= 16; i++) {
        int slot = 7 + i;
        seedExtraGear(db, 1000L + i, slot, 300000L + i);
        wallet = TownShopSync.sell(db, OWNER, VENDOR, 0, slot, 1);
      }
      require(scalar(db, "SELECT count(*) FROM track2_merchant_sale WHERE owner=1") == 16,
          "expected 16 visible native sales");
      require(scalar(db, "SELECT count(*) FROM track2_merchant_sale WHERE original_instance=?", targetId) == 0,
          "target sale should be rotated out of 16-entry native window");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE character_id=1") == 17,
          "expected 17 retained vault tickets");

      var vault = new MerchantRecoveryVault(db);
      var restored = vault.restore(OWNER, targetVaultTicket);
      require(restored.instance() == targetId && restored.slot() == 5, "rotated restore identity mismatch");
      require(restored.wallet() == wallet - SELL_PRICE, "rotated restore wallet mismatch");
      assertRestoredExact(db, targetId, wireBefore, enchantsBefore, socketBefore);
      expectRejected(() -> vault.restore(OWNER, targetVaultTicket),
          "No valid merchant recovery for this character");
    } finally {
      System.clearProperty(FLAG);
    }
  }

  private static void verifyLegacyMinimalSchemaCompatibility(Path dbFile, Path resource) throws Exception {
    System.setProperty(FLAG, "true");
    try (Database db = openSeededDb(dbFile, resource, false)) {
      long targetId = itemIdAt(db, 0, 5);
      byte[] wireBefore = encodeGearAt(db, 0, 5);
      TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);
      var buyBack = new BuyBackService(db);
      long saleTicket = buyBack.list(OWNER, VENDOR).getFirst().ticket();
      var restored = buyBack.restore(OWNER, VENDOR, saleTicket);
      require(restored.instance() == targetId, "legacy minimal restore row mismatch");
      require(Arrays.equals(wireBefore, encodeGearAt(db, 0, 5)), "legacy minimal wire mismatch");
    } finally {
      System.clearProperty(FLAG);
    }
  }

  private static void verifyEnchantOnlyAndSocketOnlyRestore(Path dbFile, Path resource)
      throws Exception {
    System.setProperty(FLAG, "true");
    try (Database db = openSeededDb(dbFile, resource, true)) {
      long enchantOnlyId = itemIdAt(db, 0, 5);
      long socketOnlyId = itemIdAt(db, 0, 6);
      seedExtraGear(db, 900L, 7, 200003L);
      seedEnchantsOnly(db, enchantOnlyId);
      seedSocketOnly(db, socketOnlyId);
      seedEnchantsOnly(db, 900L);
      seedSocketOnly(db, 900L);
      byte[] enchantWire = encodeGearAt(db, 0, 5);
      byte[] socketWire = encodeGearAt(db, 0, 6);
      List<String> enchantsBefore = readEnchants(db, enchantOnlyId);
      String socketBefore = readSocket(db, socketOnlyId);

      TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);
      TownShopSync.sell(db, OWNER, VENDOR, 0, 6, 1);
      require(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?", enchantOnlyId) == 0,
          "enchant-only gear enchants must be cleared on sell");
      require(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=?", socketOnlyId) == 0,
          "socket-only gear socket must be cleared on sell");
      require(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=900") == 1,
          "sibling enchant must remain untouched");
      require(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=900") == 1,
          "sibling socket must remain untouched");

      long enchantTicket = scalar(db, "SELECT ticket FROM p14_salvage_recovery WHERE id=?", enchantOnlyId);
      var vaultRestored = new MerchantRecoveryVault(db).restore(OWNER, enchantTicket);
      require(vaultRestored.instance() == enchantOnlyId && vaultRestored.slot() == 5,
          "enchant-only vault restore identity mismatch");
      require(Arrays.equals(enchantWire, encodeGearAt(db, 0, 5)), "enchant-only wire mismatch");
      require(enchantsBefore.equals(readEnchants(db, enchantOnlyId)), "enchant-only rows mismatch");

      var buyBack = new BuyBackService(db);
      long socketSaleTicket = buyBack.list(OWNER, VENDOR).getFirst().ticket();
      var buyBackRestored = buyBack.restore(OWNER, VENDOR, socketSaleTicket);
      require(buyBackRestored.instance() == socketOnlyId && buyBackRestored.slot() == 6,
          "socket-only buyback restore identity mismatch");
      require(Arrays.equals(socketWire, encodeGearAt(db, 0, 6)), "socket-only wire mismatch");
      require(socketBefore.equals(readSocket(db, socketOnlyId)), "socket-only row mismatch");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery") == 0,
          "all recovery tickets must be cleared after restore");
    } finally {
      System.clearProperty(FLAG);
    }
  }

  private static void verifyVaultDisabledCleansAllExtensionsNoOrphans(Path dbFile, Path resource)
      throws Exception {
    System.clearProperty(FLAG);
    try (Database db = openSeededDb(dbFile, resource, true)) {
      long targetId = itemIdAt(db, 0, 5);
      long siblingId = itemIdAt(db, 0, 6);
      seedEnchantsAndSocket(db, targetId, siblingId);
      seedAllP12Extensions(db, targetId);
      seedAllP12Extensions(db, siblingId);

      TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);
      require(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?", targetId) == 0,
          "vault-disabled sell must not leave orphan enchants");
      require(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=?", targetId) == 0,
          "vault-disabled sell must not leave orphan socket");
      require(scalar(db, "SELECT count(*) FROM p12_item_star_engrave WHERE item_row_id=?", targetId) == 0,
          "vault-disabled sell must not leave orphan star engrave");
      require(scalar(db, "SELECT count(*) FROM p12_item_star_engrave_pieces WHERE item_row_id=?", targetId) == 0,
          "vault-disabled sell must not leave orphan star engrave pieces");
      require(scalar(db, "SELECT count(*) FROM p12_base_status_state WHERE instance_id=?", targetId) == 0,
          "vault-disabled sell must not leave orphan base status state");
      require(scalar(db, "SELECT count(*) FROM p12_dice_reforge_state WHERE instance_id=?", targetId) == 0,
          "vault-disabled sell must not leave orphan dice reforge state");
      require(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?", siblingId) == 1,
          "sibling enchant must remain untouched when vault disabled");
      require(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=?", siblingId) == 1,
          "sibling socket must remain untouched when vault disabled");
      require(scalar(db, "SELECT count(*) FROM p12_item_star_engrave WHERE item_row_id=?", siblingId) == 1,
          "sibling star engrave must remain untouched when vault disabled");
      require(scalar(db, "SELECT count(*) FROM p12_dice_reforge_state WHERE instance_id=?", siblingId) == 1,
          "sibling dice reforge must remain untouched when vault disabled");
    }
  }

  private static void assertTargetPurgedAndSiblingIntact(Database db, long targetId, long siblingId)
      throws SQLException {
    require(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?", targetId) == 0,
        "target enchants should be purged after vault-enabled sell");
    require(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=?", targetId) == 0,
        "target socket should be purged after vault-enabled sell");
    require(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?", siblingId) == 1,
        "sibling enchant must remain untouched");
    require(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=?", siblingId) == 1,
        "sibling socket must remain untouched");
  }

  private static void assertRestoredExact(
      Database db, long targetId, byte[] wireBefore, List<String> enchantsBefore, String socketBefore)
      throws Exception {
    require(Arrays.equals(wireBefore, encodeGearAt(db, 0, 5)), "wire bytes changed after restore");
    require(enchantsBefore.equals(readEnchants(db, targetId)), "enchants mismatch after restore");
    require(socketBefore.equals(readSocket(db, targetId)), "socket mismatch after restore");
  }

  private static Database openSeededDb(Path dbFile, Path resource, boolean withExtensions) throws Exception {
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
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'merchant-test','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'MerchantHero',1,75," + START_GOLD + ")");
      sql.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType TEXT)");
      sql.execute("INSERT INTO ClassInfo VALUES(1,'WARRIOR','1')");
      sql.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY,IsCanonical INTEGER)");
      sql.execute("INSERT INTO ShopInfo VALUES(1,1)");
      sql.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Shop_table TEXT,Shop_row_id INTEGER)");
      sql.execute("INSERT INTO FixedNpcInfo VALUES(1,'" + VENDOR + "','ShopInfo',1)");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
      sql.execute("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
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

  private static void seedExtraGear(Database db, long id, int slot, long serial) throws SQLException {
    exec(db, """
        INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
        VALUES(%d,1,%d,%d,%d,0,'EQ_BlueSpring_75_01_Sword_00',1,'RARE',100.0,1,0,7,0)
        """.formatted(id, slot, slot, serial));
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

  private static void seedEnchantsOnly(Database db, long itemId) throws SQLException {
    exec(db, """
        INSERT INTO character_item_enchants(
          character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,
          increase_type,stat_value,relative_rate,market_product_id,applied_at)
        VALUES(1,%d,0,'ENC_ONLY_01','Scroll_Atk_01','RARE','AttackPower','PLUS',33.0,0.0,0,1700000010)
        """.formatted(itemId));
  }

  private static void seedSocketOnly(Database db, long itemId) throws SQLException {
    exec(db, """
        INSERT INTO p12_item_jewel_sockets(
          character_id,item_row_id,socket_count,primary_socket_shape_id,
          secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at)
        VALUES(1,%d,1,'SHAPE_BLUE','','','',1700000110)
        """.formatted(itemId));
  }

  private static void seedAllP12Extensions(Database db, long itemId) throws SQLException {
    exec(db, "INSERT INTO p12_item_star_engrave VALUES(1,%d,4,1700000200)".formatted(itemId));
    exec(db, "INSERT INTO p12_item_star_engrave_pieces VALUES(1,%d,0,1,3,1700000201)".formatted(itemId));
    exec(db, "INSERT INTO p12_base_status_state VALUES(1,%d,'BASE_ATK',88.5,2,1,0,1700000202)".formatted(itemId));
    exec(db, "INSERT INTO p12_dice_reforge_state VALUES(1,%d,0,'DICE_OPT_1',2,1700000203)".formatted(itemId));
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
