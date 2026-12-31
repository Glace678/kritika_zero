/* 【模块职责】离线对抗回归：验证商人恢复保险箱在出售带附魔与宝石槽装备时清理主表扩展行并无冲突赎回。
 * 【上游入口与下游输出】创建隔离 SQLite 临时库，经 TownShopSync.sell、BuyBackService.restore 与 MerchantRecoveryVault.restore 校验。
 * 【线程模型与不变量】单进程独占临时库；16 笔窗口内与轮换后赎回字节、附魔、宝石槽 100% 一致，关闭开关与极简库向后兼容。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 SalvageVaultSnapshot 清理逻辑或 MerchantRecoveryVault.settle 时必须重跑本回归。
 */

package org.jfzr.economy;

import static org.jfzr.economy.GearRecoveryFixture.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;

public final class MerchantRecoveryEnchantSocketRegression {
  private static final String FLAG = "jfzr.p14.merchantRecoveryVault";
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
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
    verifyLegacyMinimalSchemaCompatibility(tempDir.resolve("legacy-minimal.db"), resource);
    verifyDefaultModeRetainsAttributes(tempDir.resolve("default-mode.db"), resource);
    System.out.println(
        "PASS MerchantRecoveryEnchantSocketRegression windowBuyBack=true "
            + "rotatedRestore=true legacyCompat=true defaultModeRetained=true");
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
      requireRestoreRollback(db, targetId, () -> buyBack.restore(OWNER, VENDOR, saleTicket));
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

  private static void verifyDefaultModeRetainsAttributes(Path dbFile, Path resource) throws Exception {
    System.clearProperty(FLAG);
    try (Database db = openSeededDb(dbFile, resource, true)) {
      long targetId = itemIdAt(db, 0, 5);
      long siblingId = itemIdAt(db, 0, 6);
      seedEnchantsAndSocket(db, targetId, siblingId);
      byte[] wireBefore = encodeGearAt(db, 0, 5);
      List<String> enchantsBefore = readEnchants(db, targetId);
      String socketBefore = readSocket(db, targetId);

      TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);
      require(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?", targetId) == 2,
          "default mode must not purge enchants");
      require(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=?", targetId) == 1,
          "default mode must not purge socket");

      var buyBack = new BuyBackService(db);
      long saleTicket = buyBack.list(OWNER, VENDOR).getFirst().ticket();
      var restored = buyBack.restore(OWNER, VENDOR, saleTicket);
      require(restored.instance() == targetId, "default mode buyback must reuse original id");
      assertRestoredExact(db, targetId, wireBefore, enchantsBefore, socketBefore);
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
    }
  }

}
