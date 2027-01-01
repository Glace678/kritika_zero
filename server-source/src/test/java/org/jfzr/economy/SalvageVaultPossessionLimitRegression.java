/* 【模块职责】离线回归测试：验证双保险箱与 checkDestination 经 RewardInventory.totalCount 统一跨个人仓持有上限校验。
 * 【上游入口与下游输出】创建隔离 SQLite 临时库，直接校验 SalvageVaultSnapshot.checkDestination 及三路保险箱赎回原子回滚。
 * 【线程模型与不变量】单进程独占临时库；个人仓 category=0 计入上限，共享仓 category>=1 不计入，缺 p8_bank_item 表兼容。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 SalvageVaultSnapshot.checkDestination 或 RewardInventory.totalCount 后重跑本回归。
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
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;

public final class SalvageVaultPossessionLimitRegression {
  private static final String MERCHANT_FLAG = "jfzr.p14.merchantRecoveryVault";
  private static final String SALVAGE_FLAG = "jfzr.p14.salvageRecoveryVault";
  private static final String LIMIT_EXACT_MSG = "Original item definition is no longer exact";
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String LIMITED_GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final String LIMITED_TWO_GEAR = "EQ_BlueSpring_75_01_Sword_Two";
  private static final String UNLIMITED_GEAR = "EQ_BlueSpring_75_01_Sword_Unlim";
  private static final String SHARD = "material_Lapisium_Shard";
  private static final long START_GOLD = 500_000L;
  private static final long SELL_PRICE = 750L;

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private SalvageVaultPossessionLimitRegression() {}

  public static void main(String[] args) throws Exception {
    boolean checkOnly = args.length > 0 && "--check-destination-only".equals(args[0]);
    boolean e2eOnly = args.length > 0 && "--e2e".equals(args[0]);
    Path resource = resolveResource(args, checkOnly || e2eOnly ? 1 : 0);
    Path tempDir = Files.createTempDirectory("jfzr-vault-possession-limit-");
    if (!e2eOnly) {
      verifyCheckDestinationWithBank(tempDir.resolve("check-bank.db"), resource);
      verifyCheckDestinationWithoutBankTable(tempDir.resolve("check-no-bank.db"), resource);
    }
    if (!checkOnly) {
      verifyMerchantRestoreAdvertised(tempDir.resolve("merchant-advertised.db"), resource);
      verifyMerchantDirectRestore(tempDir.resolve("merchant-direct.db"), resource);
      verifySalvageVaultRestore(tempDir.resolve("salvage-vault.db"), resource);
    }
    System.out.println("PASS SalvageVaultPossessionLimitRegression checkDestination=" + !e2eOnly
        + " e2eVaults=" + !checkOnly);
  }

  private static Path resolveResource(String[] args, int index) {
    String raw = args.length > index ? args[index] : "resource-minimal";
    return Path.of(raw).toAbsolutePath().normalize();
  }

  private static void verifyCheckDestinationWithBank(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource, true)) {
      exec(db, "DELETE FROM character_inventory WHERE character_id=1");
      var ticketOne = syntheticTicket(10L, 1L, LIMITED_GEAR, 5, 900001L);
      var ticketTwo = syntheticTicket(11L, 4L, LIMITED_TWO_GEAR, 5, 900002L);
      var ticketUnlimited = syntheticTicket(12L, 5L, UNLIMITED_GEAR, 5, 900003L);
      var ticketMissing = syntheticTicket(13L, 999L, LIMITED_GEAR, 5, 900004L);

      try (Connection conn = db.open()) {
        insertBankItem(conn, OWNER, 0, 0, 0, 1L, LIMITED_GEAR, 1);
        expectIllegalArgument(() -> SalvageVaultSnapshot.checkDestination(conn, ticketOne), LIMIT_EXACT_MSG);

        deletePersonalBank(conn, OWNER, LIMITED_GEAR);
        insertBankItem(conn, OWNER, 1, 0, 0, 1L, LIMITED_GEAR, 1);
        SalvageVaultSnapshot.checkDestination(conn, ticketOne);

        seedBagGear(conn, 20L, 6, 910001L, 1L, LIMITED_GEAR);
        expectIllegalArgument(() -> SalvageVaultSnapshot.checkDestination(conn, ticketOne), LIMIT_EXACT_MSG);

        insertBankItem(conn, OWNER, 0, 0, 1, 4L, LIMITED_TWO_GEAR, 1);
        SalvageVaultSnapshot.checkDestination(conn, ticketTwo);
        seedBagGear(conn, 21L, 7, 910002L, 4L, LIMITED_TWO_GEAR);
        expectIllegalArgument(() -> SalvageVaultSnapshot.checkDestination(conn, ticketTwo), LIMIT_EXACT_MSG);

        insertBankItem(conn, OWNER, 0, 0, 2, 5L, UNLIMITED_GEAR, 1);
        SalvageVaultSnapshot.checkDestination(conn, ticketUnlimited);

        expectIllegalArgument(() -> SalvageVaultSnapshot.checkDestination(conn, ticketMissing), LIMIT_EXACT_MSG);
      }
    }
  }

  private static void verifyCheckDestinationWithoutBankTable(Path dbFile, Path resource) throws Exception {
    try (Database db = openSeededDb(dbFile, resource, false)) {
      exec(db, "DELETE FROM character_inventory WHERE character_id=1");
      var ticketOne = syntheticTicket(10L, 1L, LIMITED_GEAR, 5, 900011L);
      try (Connection conn = db.open()) {
        require(!TradeModels.tableExists(conn, "p8_bank_item"), "p8_bank_item should not exist");
        SalvageVaultSnapshot.checkDestination(conn, ticketOne);
        seedBagGear(conn, 30L, 6, 910011L, 1L, LIMITED_GEAR);
        expectIllegalArgument(() -> SalvageVaultSnapshot.checkDestination(conn, ticketOne), LIMIT_EXACT_MSG);
      }
    }
  }

  private static void verifyMerchantRestoreAdvertised(Path dbFile, Path resource) throws Exception {
    System.setProperty(MERCHANT_FLAG, "true");
    try (Database db = openSeededDb(dbFile, resource, true)) {
      long targetId = scalar(db, "SELECT id FROM character_inventory WHERE tab=0 AND slot_index=5");
      long walletAfterSell = TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);
      var buyBack = new BuyBackService(db);
      long saleTicket = buyBack.list(OWNER, VENDOR).getFirst().ticket();

      try (Connection conn = db.open()) {
        insertBankItem(conn, OWNER, 0, 0, 0, 1L, LIMITED_GEAR, 1);
      }
      expectIllegalArgument(() -> buyBack.restore(OWNER, VENDOR, saleTicket), LIMIT_EXACT_MSG);
      assertMerchantRollbackConserved(db, walletAfterSell, targetId, 1L);

      try (Connection conn = db.open()) {
        deletePersonalBank(conn, OWNER, LIMITED_GEAR);
      }
      var restored = buyBack.restore(OWNER, VENDOR, saleTicket);
      require(restored.instance() == targetId && restored.wallet() == START_GOLD,
          "advertised restore failed after clearing personal bank");
    } finally {
      System.clearProperty(MERCHANT_FLAG);
    }
  }

  private static void verifyMerchantDirectRestore(Path dbFile, Path resource) throws Exception {
    System.setProperty(MERCHANT_FLAG, "true");
    try (Database db = openSeededDb(dbFile, resource, true)) {
      long targetId = scalar(db, "SELECT id FROM character_inventory WHERE tab=0 AND slot_index=5");
      long walletAfterSell = TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);
      var vault = new MerchantRecoveryVault(db);
      long vaultTicket = vault.offers(OWNER).getFirst().ticket();

      try (Connection conn = db.open()) {
        insertBankItem(conn, OWNER, 0, 0, 0, 1L, LIMITED_GEAR, 1);
      }
      expectIllegalArgument(() -> vault.restore(OWNER, vaultTicket), LIMIT_EXACT_MSG);
      assertMerchantRollbackConserved(db, walletAfterSell, targetId, 1L);

      try (Connection conn = db.open()) {
        deletePersonalBank(conn, OWNER, LIMITED_GEAR);
      }
      var restored = vault.restore(OWNER, vaultTicket);
      require(restored.instance() == targetId && restored.wallet() == START_GOLD,
          "direct merchant vault restore failed after clearing personal bank");
    } finally {
      System.clearProperty(MERCHANT_FLAG);
    }
  }

  private static void verifySalvageVaultRestore(Path dbFile, Path resource) throws Exception {
    System.setProperty(SALVAGE_FLAG, "true");
    try (Database db = openSeededDb(dbFile, resource, true)) {
      long targetId = scalar(db, "SELECT id FROM character_inventory WHERE tab=0 AND slot_index=5");
      var disassembler = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));
      var disResult = disassembler.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
      var vault = new SalvageRecoveryVault(db);
      long vaultTicket = vault.offers(OWNER).getFirst().ticket();
      long shardsAfterSalvage = scalar(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id=?",
          SHARD);

      try (Connection conn = db.open()) {
        insertBankItem(conn, OWNER, 0, 0, 0, 1L, LIMITED_GEAR, 1);
      }
      expectIllegalArgument(() -> vault.restore(OWNER, vaultTicket), LIMIT_EXACT_MSG);
      require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == disResult.wallet(),
          "salvage rollback changed gold");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=?", vaultTicket) == 1,
          "salvage rollback lost ticket");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", targetId) == 0,
          "salvage rollback leaked bag item");
      require(scalar(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id=?",
          SHARD) == shardsAfterSalvage, "salvage rollback changed materials");
      require(scalar(db, "SELECT count(*) FROM p8_bank_item WHERE owner_id=1 AND category=0") == 1,
          "salvage rollback changed bank");

      try (Connection conn = db.open()) {
        deletePersonalBank(conn, OWNER, LIMITED_GEAR);
      }
      var recovered = vault.restore(OWNER, vaultTicket);
      require(recovered.item().id() == targetId && recovered.wallet() == START_GOLD,
          "salvage vault restore failed after clearing personal bank");
    } finally {
      System.clearProperty(SALVAGE_FLAG);
    }
  }

  private static void assertMerchantRollbackConserved(
      Database db, long expectedGold, long targetId, long expectedSales) throws SQLException {
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == expectedGold,
        "merchant rollback changed gold");
    require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE id=?", targetId) == 1,
        "merchant rollback lost vault ticket");
    require(scalar(db, "SELECT count(*) FROM track2_merchant_sale WHERE owner=1") == expectedSales,
        "merchant rollback changed sale projection");
    require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", targetId) == 0,
        "merchant rollback leaked bag item");
    require(scalar(db, "SELECT count(*) FROM p8_bank_item WHERE owner_id=1 AND category=0") == 1,
        "merchant rollback changed bank");
  }

  private static SalvageVaultSnapshot.Ticket syntheticTicket(
      long instanceId, long itemRowId, String itemId, int slot, long uid) {
    var row = new FeatureDb.InvRow(instanceId, slot, 0, itemRowId, itemId, 1, false, "");
    return new SalvageVaultSnapshot.Ticket(1L, OWNER, uid, 0, row, new byte[] {1});
  }

  private static Database openSeededDb(Path dbFile, Path resource, boolean withBankTable) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbFile.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db, resource.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    seedBaseTables(db, resource, withBankTable);
    return db;
  }

  private static void seedBaseTables(Database db, Path resource, boolean withBankTable) throws Exception {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'limit-test','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'LimitHero',1,75," + START_GOLD + ")");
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
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
      seedItemCatalogAndSalvage(conn, sql, resource);
      sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing(instance_id INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,misses INTEGER NOT NULL DEFAULT 0)");
      seedBagGear(conn, 1L, 5, 200001L, 1L, LIMITED_GEAR);
      sql.execute("UPDATE item_serial_seq SET next_serial=300100 WHERE id=1");
      if (withBankTable) {
        BankLedgerRows.ensureSchema(conn);
      }
    }
  }

  private static void seedItemCatalogAndSalvage(Connection conn, Statement sql, Path resource) throws Exception {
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
           750,'WEAPON','true',1,1,100.0,'Item/Weapon.xml','AttackPower','120'),
          (2,'material_Lapisium_Shard',1,'LOW','MATERIAL_TAB','','false',
           10,'MATERIAL','true',999,0,100.0,'Item/Material.xml',NULL,NULL),
          (4,'EQ_BlueSpring_75_01_Sword_Two',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',
           750,'WEAPON','true',1,2,100.0,'Item/Weapon.xml','AttackPower','120'),
          (5,'EQ_BlueSpring_75_01_Sword_Unlim',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',
           750,'WEAPON','true',1,0,100.0,'Item/Weapon.xml','AttackPower','120')
        """);
    sql.execute("CREATE TABLE IF NOT EXISTS ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT)");
    sql.execute("""
        CREATE TABLE IF NOT EXISTS DisassemblyOutput(
          row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,
          _ordinal TEXT,ItemId TEXT,QuantityRange TEXT)
        """);
    var quote = new SalvageFormulas(resource)
        .quote(LIMITED_GEAR, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", new SplittableRandom(0));
    try (var ps = conn.prepareStatement("INSERT INTO ItemDisassemblyInfo VALUES(1,?,?)")) {
      ps.setString(1, quote.outputKey());
      ps.setString(2, "ItemDisassemblyInfo.xml");
      ps.executeUpdate();
    }
    sql.execute("INSERT INTO DisassemblyOutput VALUES(1,'ItemDisassemblyInfo','1','0','" + SHARD + "','(2,2)')");
  }

  private static void seedBagGear(
      Connection conn, long id, int slot, long serial, long itemRowId, String itemId) throws SQLException {
    try (var ps = conn.prepareStatement("""
        INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab)
        VALUES(?,1,?,?,?,0,?,?,'RARE',100.0,1,0,9,'',0)
        """)) {
      ps.setLong(1, id);
      ps.setInt(2, slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setString(5, itemId);
      ps.setLong(6, itemRowId);
      ps.executeUpdate();
    }
  }

  private static void insertBankItem(
      Connection conn, long owner, int category, int page, int slot, long itemRowId, String itemId, int qty)
      throws SQLException {
    try (var ps = conn.prepareStatement("""
        INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,
          enhance_level,grade,durability,option_choice,is_bound)
        VALUES(?,?,?,?,?,?,?,0,'RARE',100.0,'',0)
        """)) {
      ps.setLong(1, owner);
      ps.setInt(2, category);
      ps.setInt(3, page);
      ps.setInt(4, slot);
      ps.setLong(5, itemRowId);
      ps.setString(6, itemId);
      ps.setInt(7, qty);
      ps.executeUpdate();
    }
  }

  private static void deletePersonalBank(Connection conn, long owner, String itemId) throws SQLException {
    try (var ps = conn.prepareStatement(
        "DELETE FROM p8_bank_item WHERE owner_id=? AND category=0 AND item_id=?")) {
      ps.setLong(1, owner);
      ps.setString(2, itemId);
      ps.executeUpdate();
    }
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
        require(rs.next(), "missing scalar row");
        return rs.getLong(1);
      }
    }
  }

  private static void expectIllegalArgument(ThrowingAction action, String expectedMsg) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(expectedMsg.equals(expected.getMessage()),
          "unexpected message: expected=" + expectedMsg + " actual=" + expected.getMessage());
      return;
    }
    throw new AssertionError("expected IllegalArgumentException: " + expectedMsg);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
