// 【模块职责】离线回归：验证开启商人恢复保险箱时，满64槽及染色/扩展表装备平滑回退标准回购且异常冲突仍拒绝。
// 【上游入口与下游输出】创建隔离 SQLite 临时库，调用 MerchantRecoveryVault.capture、SalvageVaultSnapshot、BuyBackService 与 TownShopSync 校验。
// 【线程模型与不变量】单进程独占临时库；回退场景 capture 返回 null 且写入 track2_merchant_sale，不写 p14_merchant_recovery，分解上限与冲突拒绝不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 MerchantRecoveryVault.capture 或 SalvageVaultSnapshot 准入条件后须重跑本回归。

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
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;

public final class MerchantRecoveryVaultFallbackRegression {
  private static final String FLAG = "jfzr.p14.merchantRecoveryVault";
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final long START_GOLD = 500_000L;
  private static final long SELL_PRICE = 750L;

  private MerchantRecoveryVaultFallbackRegression() {}

  public static void main(String[] args) throws Exception {
    Path resource = args.length > 0
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("jfzr-merchant-vault-fallback-");
    System.setProperty(FLAG, "true");
    try {
      verifyDyeFallbackAndRestore(tempDir.resolve("dye-fallback.db"), resource);
      verifyWornAndExtensionFallback(tempDir.resolve("ext-fallback.db"), resource);
      verifyFullVaultFallbackAndSalvageCap(tempDir.resolve("cap-fallback.db"), resource);
      verifyCorruptedRefsStillRejected(tempDir.resolve("conflict-reject.db"), resource);
      System.out.println(
          "PASS MerchantRecoveryVaultFallbackRegression dyeFallback=true "
              + "extensionFallback=true cap65Fallback=true conflictRejected=true");
    } finally {
      System.clearProperty(FLAG);
    }
  }

  private static void verifyDyeFallbackAndRestore(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource)) {
      long dyedId = seedGear(db, 101L, 0, 200101L);
      exec(db, "INSERT INTO p3_dye(instance,channel,color) VALUES(" + dyedId + ",0,16711680)");

      long wallet = executeFallbackSaleInTx(db, dyedId, START_GOLD);
      require(wallet == START_GOLD + SELL_PRICE, "染色装备出售后金币应增加售价");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", dyedId) == 0,
          "染色装备出售后应从背包移除");
      require(scalar(db, "SELECT count(*) FROM track2_merchant_sale WHERE owner=? AND original_instance=?",
          OWNER, dyedId) == 1, "染色装备应回退写入 track2_merchant_sale");
      require(scalar(db, "SELECT count(*) FROM track2_merchant_dye") == 1,
          "染色装备回退标准回购应快照 p3_dye");
      require(merchantRecoveryCount(db) == 0, "染色装备回退时不得写入 p14_merchant_recovery");

      var buyBack = new BuyBackService(db);
      long ticket = buyBack.list(OWNER, VENDOR).getFirst().ticket();
      var restored = buyBack.restore(OWNER, VENDOR, ticket);
      require(restored.wallet() == START_GOLD, "染色装备标准回购后金币应守恒");
      require(scalar(db, "SELECT count(*) FROM p3_dye WHERE instance=? AND color=16711680",
          restored.instance()) == 1, "染色装备标准回购后应恢复 p3_dye");
    }
  }

  private static void verifyWornAndExtensionFallback(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource)) {
      long starId = seedGear(db, 201L, 0, 200201L);
      long wornId = seedGear(db, 202L, 1, 200202L);
      long reidId = seedGear(db, 203L, 2, 200203L);
      long normalId = seedGear(db, 204L, 3, 200204L);
      exec(db, "INSERT INTO p12_item_star_engrave(character_id,item_row_id,star_level,updated_at) VALUES(1,"
          + starId + ",3,1700000000)");
      exec(db, "INSERT INTO p3_worn(instance) VALUES(" + wornId + ")");
      exec(db, "INSERT INTO pending_reidentify_options(instance_id) VALUES(" + reidId + ")");

      long wallet = executeFallbackSaleInTx(db, starId, START_GOLD);
      wallet = executeFallbackSaleInTx(db, wornId, wallet);
      wallet = executeFallbackSaleInTx(db, reidId, wallet);
      require(wallet == START_GOLD + 3 * SELL_PRICE, "带扩展表与磨损装备出售后金币应守恒");
      require(scalar(db, "SELECT count(*) FROM track2_merchant_sale WHERE owner=?", OWNER) == 3,
          "三件不可入箱装备均应写入 track2_merchant_sale");
      require(merchantRecoveryCount(db) == 0, "不可入箱装备不得写入 p14_merchant_recovery");

      EconomyTransaction.write(db, conn -> {
        var intent = new MerchantRecoveryVault.SaleIntent(OWNER, VENDOR, normalId, 1, SELL_PRICE);
        var pending = MerchantRecoveryVault.capture(conn, db, intent);
        require(pending != null, "普通单件装备在有容量时应由 MerchantRecoveryVault 捕获");
        return null;
      });
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE id=?", normalId) == 1,
          "普通单件装备快照应写入 p14_salvage_recovery");
    }
  }

  private static void verifyFullVaultFallbackAndSalvageCap(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource)) {
      EconomyTransaction.write(db, conn -> {
        SalvageVaultSnapshot.makeTables(conn);
        for (int i = 0; i < SalvageVaultSnapshot.CAPACITY; i++) {
          long id = 1000L + i;
          long serial = 300000L + i;
          seedGearInConn(conn, id, 0, serial);
          var intent = new MerchantRecoveryVault.SaleIntent(OWNER, VENDOR, id, 1, SELL_PRICE);
          var pending = MerchantRecoveryVault.capture(conn, db, intent);
          require(pending != null, "前64件普通装备应正常捕获入箱: index=" + i);
          EconomyTransaction.change(conn, "DELETE FROM character_inventory WHERE id=?", id);
        }
        require(!SalvageVaultSnapshot.hasCapacity(conn, OWNER, 1), "满64槽时 hasCapacity 应返回 false");
        expectIllegalArg(() -> SalvageVaultSnapshot.ensureCapacity(conn, OWNER, 1),
            "Full salvage recovery vault");
        return null;
      });
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE character_id=?", OWNER) == 64,
          "保险箱应正好达到64槽上限");

      long item65 = seedGear(db, 2065L, 0, 300065L);
      long after65 = executeFallbackSaleInTx(db, item65, START_GOLD);
      require(after65 == START_GOLD + SELL_PRICE, "满64槽时第65件出售应回退并增加金币");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", item65) == 0,
          "第65件装备售出后应从背包移除");
      require(scalar(db, "SELECT count(*) FROM track2_merchant_sale WHERE owner=? AND original_instance=?",
          OWNER, item65) == 1, "第65件装备应回退写入 track2_merchant_sale");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE character_id=?", OWNER) == 64,
          "第65件回退后保险箱仍保持64槽");
      require(merchantRecoveryCount(db) == 0, "第65件回退不得写入 p14_merchant_recovery");
    }
  }

  private static void verifyCorruptedRefsStillRejected(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource)) {
      long equippedConflict = seedGear(db, 301L, 0, 400301L);
      exec(db, "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id) "
          + "VALUES(1,'MAIN_WEAPON',1," + equippedConflict + ")");
      expectIllegalArg(() -> TownShopSync.sell(db, OWNER, VENDOR, 0, 0, 1),
          "Item is not available for a single-owner recovery snapshot");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == START_GOLD,
          "穿戴冲突拒绝时金币不得变化");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", equippedConflict) == 1,
          "穿戴冲突拒绝时背包道具必须保留");

      long escrowSeed = seedGear(db, 303L, 2, 400302L);
      EconomyTransaction.write(db, conn -> {
        BuyBackService.remember(conn, OWNER, VENDOR, escrowSeed, 1, SELL_PRICE);
        EconomyTransaction.change(conn, "DELETE FROM character_inventory WHERE id=?", escrowSeed);
        return null;
      });
      long escrowConflict = seedGear(db, 302L, 1, 400302L);
      expectRejectedOnSell(() -> TownShopSync.sell(db, OWNER, VENDOR, 0, 1, 1));
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == START_GOLD,
          "托管序列冲突拒绝时金币不得变化");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", escrowConflict) == 1,
          "托管序列冲突拒绝时背包道具必须保留");
    }
  }

  private static long executeFallbackSaleInTx(Database db, long instanceId, long openingWallet)
      throws Exception {
    return EconomyTransaction.write(db, conn -> {
      var intent = new MerchantRecoveryVault.SaleIntent(OWNER, VENDOR, instanceId, 1, SELL_PRICE);
      var pending = MerchantRecoveryVault.capture(conn, db, intent);
      require(pending == null, "预期回退标准回购的装备 capture 必须返回 null: id=" + instanceId);
      long sale = BuyBackService.remember(conn, OWNER, VENDOR, instanceId, 1, SELL_PRICE);
      RebuyWire.capture(conn, sale, OWNER, instanceId, 1);
      EconomyTransaction.change(conn,
          "DELETE FROM character_inventory WHERE id=? AND character_id=? AND equipped=0",
          instanceId, OWNER);
      long nextWallet = openingWallet + SELL_PRICE;
      MerchantRecoveryVault.settle(conn, pending, sale, nextWallet);
      EconomyTransaction.change(conn, "UPDATE game_character SET gold=? WHERE id=?", nextWallet, OWNER);
      return nextWallet;
    });
  }

  private static Database openSeededDb(Path dbFile, Path resource) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbFile.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db, resource.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    seedCoreTables(db);
    return db;
  }

  private static void seedCoreTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'vault-fallback-test','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'FallbackHero',1,75," + START_GOLD + ")");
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
      sql.execute("CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER NOT NULL REFERENCES character_inventory(id) ON DELETE CASCADE,channel INTEGER NOT NULL,color INTEGER NOT NULL,PRIMARY KEY(instance,channel))");
      sql.execute("CREATE TABLE IF NOT EXISTS p3_worn(instance INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE)");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p12_item_star_engrave (
            character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,
            star_level INTEGER NOT NULL DEFAULT 0 CHECK(star_level >= 0),
            updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, item_row_id))
          """);
      sql.execute("CREATE TABLE IF NOT EXISTS pending_reidentify_options(instance_id INTEGER PRIMARY KEY)");
      sql.execute("UPDATE item_serial_seq SET next_serial=500000 WHERE id=1");
    }
  }

  private static long seedGear(Database db, long id, int slot, long serial) throws SQLException {
    try (Connection conn = db.open()) {
      seedGearInConn(conn, id, slot, serial);
    }
    return id;
  }

  private static void seedGearInConn(Connection conn, long id, int slot, long serial) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("""
          INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
          VALUES(%d,1,%d,%d,%d,0,'%s',1,'RARE',100.0,1,0,7,0)
          """.formatted(id, slot, slot, serial, GEAR));
    }
  }

  private static long merchantRecoveryCount(Database db) throws SQLException {
    try (Connection conn = db.open()) {
      if (!MerchantRecoveryVault.exists(conn)) {
        return 0L;
      }
      return SalvageVaultSnapshot.count(conn, "SELECT count(*) FROM p14_merchant_recovery");
    }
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

  private static void expectIllegalArg(ThrowingRun action, String expectedMessage) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(expectedMessage.equals(expected.getMessage()),
          "unexpected rejection message: " + expected.getMessage());
      return;
    }
    throw new AssertionError("expected IllegalArgumentException: " + expectedMessage);
  }

  private static void expectRejectedOnSell(ThrowingRun action) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException | BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("expected rejection for escrow UID conflict");
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
