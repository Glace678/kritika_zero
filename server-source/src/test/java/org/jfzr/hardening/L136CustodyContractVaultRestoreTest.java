/* 【模块职责】验证 7 表托管守恒契约与保险箱先删后恢复事务顺序：0xFA1F 全栈批量出售、商店保险箱并发双赎回与满包回滚重试。
 * 【上游入口与下游输出】创建隔离 SQLite 临时库，驱动 P12TownConvenienceService、TownShopSync、BuyBackService、DisassembleService 与两类恢复保险箱。
 * 【线程模型与不变量】并发赎回使用双线程 CountDownLatch 同刻触发；所有失败路径完整回滚不丢工单，金币、背包与 7 表托管数严格守恒。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 StockIdentity、TownStackSaleJournal、P12TownConvenienceService 或两类保险箱后必须重跑本测试。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.BuyBackService;
import org.jfzr.economy.DisassembleService;
import org.jfzr.economy.MerchantRecoveryVault;
import org.jfzr.economy.SalvageFormulas;
import org.jfzr.economy.SalvageRecoveryVault;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12StockSaveBridge.Outcome;
import org.jfzr.feature.P12StockSaveBridge.SellItemRequest;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.NativeItemCodec;

public final class L136CustodyContractVaultRestoreTest {
  private static final String MERCHANT_VAULT_FLAG = "jfzr.p14.merchantRecoveryVault";
  private static final String SALVAGE_VAULT_FLAG = "jfzr.p14.salvageRecoveryVault";
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final String SHARD = "material_Lapisium_Shard";
  private static final String POTION = "Event_healthpotion_1";
  private static final long START_GOLD = 500_000L;
  private static final long GEAR_SELL_PRICE = 750L;
  private static final long POTION_SELL_PRICE = 50L;
  private static final int BAG_CAPACITY = 24;

  private L136CustodyContractVaultRestoreTest() {}

  public static void main(String[] args) throws Exception {
    Path resource = args.length > 0
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("jfzr-l136-custody-vault-");
    try {
      verifyBatchSellFullAndPartialBuyBack(tempDir.resolve("batch-sell.db"), resource);
      verifyMerchantVaultSellRestoreAndConcurrentDoubleRedeem(tempDir.resolve("merchant-race.db"), resource);
      verifyFullBagCheckDestinationRollbackAndRetry(tempDir.resolve("full-bag-rollback.db"), resource);
      System.out.println(
          "PASS L136CustodyContractVaultRestoreTest batchSell=true "
              + "merchantConcurrentRestore=true fullBagRollbackRetry=true");
    } finally {
      System.clearProperty(MERCHANT_VAULT_FLAG);
      System.clearProperty(SALVAGE_VAULT_FLAG);
      deleteTree(tempDir);
    }
  }

  private static void verifyBatchSellFullAndPartialBuyBack(Path dbFile, Path resource) throws Exception {
    System.clearProperty(MERCHANT_VAULT_FLAG);
    System.clearProperty(SALVAGE_VAULT_FLAG);
    try (Database db = openSeededDb(dbFile, resource)) {
      long gearId = insertItem(db, 0, 1, 300_001L, GEAR, 1, 1, 8);
      long fullPotionId = insertItem(db, 1, 2, 300_002L, POTION, 4, 5, 0);
      long partialPotionId = insertItem(db, 1, 3, 300_003L, POTION, 4, 5, 0);
      long expectedGain = GEAR_SELL_PRICE + 5 * POTION_SELL_PRICE + 2 * POTION_SELL_PRICE;

      var stateDao = new P12WaveStateDao(db);
      var res = P12TownConvenienceService.sellInventoryItemsAtomic(
          stateDao,
          (int) OWNER,
          List.of(
              new SellItemRequest(0, 1, 1),
              new SellItemRequest(1, 2, 5),
              new SellItemRequest(1, 3, 2)),
          VENDOR,
          true);
      require(res.outcome() == Outcome.COMMITTED, "0xFA1F 批量出售含全栈可回购物品必须成功提交");
      require(res.primaryId() == expectedGain && res.secondaryValue() == START_GOLD + expectedGain,
          "0xFA1F 批量出售金币增量与余额不守恒: " + res);
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id IN (?,?)", gearId, fullPotionId) == 0,
          "全栈出售行必须从 character_inventory 删除");
      require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=?", partialPotionId) == 3,
          "部分堆叠出售后剩余数量应为 3");
      try (Connection conn = db.open()) {
        require(StockIdentity.countActiveCustody(conn, 300_001L) == 1L, "全栈装备回购托管数应为 1");
        require(StockIdentity.countActiveCustody(conn, 300_002L) == 1L, "全栈药水回购托管数应为 1");
        require(StockIdentity.countActiveCustody(conn, 300_003L) == 1L, "部分药水库存托管数应为 1");
      }

      var buyBack = new BuyBackService(db);
      var offers = buyBack.list(OWNER, VENDOR);
      require(offers.size() == 3, "应生成 3 条回购记录");
      for (var offer : offers) {
        buyBack.restore(OWNER, VENDOR, offer.ticket());
      }
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == START_GOLD,
          "全部回购后金币应精确回到初始值");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", gearId) == 1,
          "全栈装备回购后应恢复原行");
      require(scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=?",
          OWNER, POTION) == 10, "药水总数回购后应守恒为 10");

      // 同时验证无回购表的聚合真销毁路径（visibleNpcId=null, online=false）仍严格执行 verify(uid, 0)
      long aggGearId = insertItem(db, 0, 4, 300_004L, GEAR, 1, 1, 6);
      var aggRes = P12TownConvenienceService.sellInventoryItemsAtomic(
          stateDao, (int) OWNER, List.of(new SellItemRequest(0, 4, 1)), null, false);
      require(aggRes.outcome() == Outcome.COMMITTED && aggRes.primaryId() == GEAR_SELL_PRICE,
          "聚合路径真销毁出售必须成功提交: " + aggRes);
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", aggGearId) == 0,
          "聚合路径真销毁出售行必须删除");
      try (Connection conn = db.open()) {
        require(StockIdentity.countActiveCustody(conn, 300_004L) == 0L, "未写回购表的真销毁托管数应为 0");
      }
    }
  }

  private static void verifyMerchantVaultSellRestoreAndConcurrentDoubleRedeem(Path dbFile, Path resource)
      throws Exception {
    System.setProperty(MERCHANT_VAULT_FLAG, "true");
    System.clearProperty(SALVAGE_VAULT_FLAG);
    try (Database db = openSeededDb(dbFile, resource)) {
      long gear1Id = insertItem(db, 0, 2, 400_001L, GEAR, 1, 1, 11);
      byte[] wireBefore1 = encodeGearAt(db, 0, 2);
      long afterSell1 = TownShopSync.sell(db, OWNER, VENDOR, 0, 2, 1);
      require(afterSell1 == START_GOLD + GEAR_SELL_PRICE, "商店保险箱出售金币应守恒");
      try (Connection conn = db.open()) {
        require(StockIdentity.countActiveCustody(conn, 400_001L) == 1L,
            "商店保险箱双表并存时活跃托管数必须去重为 1");
      }
      var vault = new MerchantRecoveryVault(db);
      long ticket1 = vault.offers(OWNER).getFirst().ticket();
      var restored1 = vault.restore(OWNER, ticket1);
      require(restored1.instance() == gear1Id && restored1.slot() == 2 && restored1.wallet() == START_GOLD,
          "商店保险箱单次赎回应还原原槽与余额");
      require(Arrays.equals(wireBefore1, encodeGearAt(db, 0, 2)), "商店保险箱赎回字节应 100% 一致");

      // 并发双赎回场景 1：两个线程同时调用 MerchantRecoveryVault.restore 竞争同一工单
      long gear2Id = insertItem(db, 0, 3, 400_002L, GEAR, 1, 1, 12);
      long afterSell2 = TownShopSync.sell(db, OWNER, VENDOR, 0, 3, 1);
      long ticket2 = vault.offers(OWNER).getFirst().ticket();
      int winsSameEntry = runConcurrentPair(
          () -> vault.restore(OWNER, ticket2).instance() == gear2Id,
          () -> vault.restore(OWNER, ticket2).instance() == gear2Id);
      require(winsSameEntry == 1, "并发双调用 MerchantRecoveryVault.restore 必须严格仅 1 次成功，实测=" + winsSameEntry);
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == afterSell2 - GEAR_SELL_PRICE,
          "并发双赎回后金币只能扣除一次");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", gear2Id) == 1,
          "并发双赎回后装备行只能存在 1 条");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery") == 0
          && scalar(db, "SELECT count(*) FROM track2_merchant_sale WHERE owner=?", OWNER) == 0,
          "并发双赎回后保险箱与回购投影均已清空");

      // 并发双赎回场景 2：MerchantRecoveryVault.restore 与 BuyBackService.restore 跨入口并发竞争
      long gear3Id = insertItem(db, 0, 4, 400_003L, GEAR, 1, 1, 13);
      long afterSell3 = TownShopSync.sell(db, OWNER, VENDOR, 0, 4, 1);
      long ticket3 = vault.offers(OWNER).getFirst().ticket();
      long legacySale3 = new BuyBackService(db).list(OWNER, VENDOR).getFirst().ticket();
      var buyBack = new BuyBackService(db);
      int winsCrossEntry = runConcurrentPair(
          () -> vault.restore(OWNER, ticket3).instance() == gear3Id,
          () -> buyBack.restore(OWNER, VENDOR, legacySale3).instance() == gear3Id);
      require(winsCrossEntry == 1, "跨入口并发双赎回必须严格仅 1 次成功，实测=" + winsCrossEntry);
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == afterSell3 - GEAR_SELL_PRICE,
          "跨入口并发双赎回后金币只能扣除一次");
      assertLedgerBalancedAndFkClean(db);
    } finally {
      System.clearProperty(MERCHANT_VAULT_FLAG);
    }
  }

  private static void verifyFullBagCheckDestinationRollbackAndRetry(Path dbFile, Path resource)
      throws Exception {
    System.setProperty(SALVAGE_VAULT_FLAG, "true");
    System.setProperty(MERCHANT_VAULT_FLAG, "true");
    try (Database db = openSeededDb(dbFile, resource)) {
      // 1) 分解保险箱：满包导致 checkDestination 失败 -> 事务完整回滚且工单保留 -> 腾出原槽后重试成功
      long salvageGearId = insertItem(db, 0, 5, 500_001L, GEAR, 1, 1, 9);
      byte[] salvageWire = encodeGearAt(db, 0, 5);
      var disassembler = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));
      disassembler.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
      var salvageVault = new SalvageRecoveryVault(db);
      long salvageTicket = salvageVault.offers(OWNER).getFirst().ticket();
      long goldBeforeSalvageFail = scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER);
      long shardBeforeSalvageFail = scalar(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=?",
          OWNER, SHARD);

      fillAllEquipmentSlots(db, 600_000L);
      expectRejected(() -> salvageVault.restore(OWNER, salvageTicket),
          "Original bag slot or identity is no longer free");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=?", salvageTicket) == 1,
          "满包失败后分解保险箱工单必须完整回滚保留");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_return WHERE ticket=?", salvageTicket) >= 1,
          "满包失败后分解补偿清单必须完整回滚保留");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == goldBeforeSalvageFail,
          "满包失败后金币不得变化");
      require(scalar(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=?",
          OWNER, SHARD) == shardBeforeSalvageFail, "满包失败后分解材料不得被扣除");

      clearEquipmentSlot(db, 5);
      var salvageRecovered = salvageVault.restore(OWNER, salvageTicket);
      require(salvageRecovered.item().id() == salvageGearId && salvageRecovered.item().slot() == 5,
          "释放槽位后分解保险箱重试赎回必须成功");
      require(Arrays.equals(salvageWire, encodeGearAt(db, 0, 5)), "分解保险箱重试赎回字节应 100% 一致");

      // 2) 商店保险箱：满包导致 checkDestination 失败 -> 事务完整回滚且工单与回购投影保留 -> 腾出原槽后重试成功
      clearAllEquipmentSlots(db);
      long merchantGearId = insertItem(db, 0, 6, 500_002L, GEAR, 1, 1, 10);
      byte[] merchantWire = encodeGearAt(db, 0, 6);
      TownShopSync.sell(db, OWNER, VENDOR, 0, 6, 1);
      var merchantVault = new MerchantRecoveryVault(db);
      long merchantTicket = merchantVault.offers(OWNER).getFirst().ticket();
      long goldBeforeMerchantFail = scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER);

      fillAllEquipmentSlots(db, 700_000L);
      expectRejected(() -> merchantVault.restore(OWNER, merchantTicket),
          "Original bag slot or identity is no longer free");
      require(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=?", merchantTicket) == 1,
          "满包失败后商店保险箱主工单必须完整回滚保留");
      require(scalar(db, "SELECT count(*) FROM p14_merchant_recovery WHERE ticket=?", merchantTicket) == 1,
          "满包失败后商店保险箱关联行必须完整回滚保留");
      require(scalar(db, "SELECT count(*) FROM track2_merchant_sale WHERE owner=? AND original_instance=?",
          OWNER, merchantGearId) == 1, "满包失败后关联 track2_merchant_sale 投影必须完整回滚保留");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == goldBeforeMerchantFail,
          "满包失败后商店保险箱赎回不得扣款");

      clearEquipmentSlot(db, 6);
      var merchantRecovered = merchantVault.restore(OWNER, merchantTicket);
      require(merchantRecovered.instance() == merchantGearId && merchantRecovered.slot() == 6,
          "释放槽位后商店保险箱重试赎回必须成功");
      require(Arrays.equals(merchantWire, encodeGearAt(db, 0, 6)), "商店保险箱重试赎回字节应 100% 一致");
      assertLedgerBalancedAndFkClean(db);
    } finally {
      System.clearProperty(SALVAGE_VAULT_FLAG);
      System.clearProperty(MERCHANT_VAULT_FLAG);
    }
  }

  private static int runConcurrentPair(BoolAttempt first, BoolAttempt second) throws Exception {
    var ready = new CountDownLatch(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var f1 = pool.submit(() -> executeRace(first, ready));
      var f2 = pool.submit(() -> executeRace(second, ready));
      return f1.get(10, TimeUnit.SECONDS) + f2.get(10, TimeUnit.SECONDS);
    }
  }

  private static int executeRace(BoolAttempt attempt, CountDownLatch ready) throws Exception {
    ready.countDown();
    require(ready.await(5, TimeUnit.SECONDS), "并发双赎回线程未能同时就绪");
    try {
      return attempt.run() ? 1 : 0;
    } catch (IllegalArgumentException expected) {
      return 0;
    }
  }

  private static void fillAllEquipmentSlots(Database db, long baseSerial) throws SQLException {
    for (int slot = 0; slot < BAG_CAPACITY; slot++) {
      insertItem(db, 0, slot, baseSerial + slot, GEAR, 1, 1, 0);
    }
  }

  private static void clearEquipmentSlot(Database db, int slot) throws SQLException {
    exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=0 AND slot_index=" + slot);
  }

  private static void clearAllEquipmentSlots(Database db) throws SQLException {
    exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=0");
  }

  private static Database openSeededDb(Path dbFile, Path resource) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbFile.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db, resource.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    seedCoreTables(db, resource);
    return db;
  }

  private static void seedCoreTables(Database db, Path resource) throws Exception {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l136-test','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) "
          + "VALUES(1,1,0,'CustodyHero',1,75," + START_GOLD + ",0)");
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
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1," + BAG_CAPACITY + ",0,'GeneralInfo_CN.xml')");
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
             750,'WEAPON','true',1,0,100.0,'Item/Weapon.xml','AttackPower','120'),
            (2,'material_Lapisium_Shard',1,'LOW','MATERIAL_TAB','','false',
             10,'MATERIAL','true',999,0,100.0,'Item/Material.xml',NULL,NULL),
            (3,'Event_Bind_EnhanceStone',1,'LOW','CONSUME_TAB','','false',
             10,'CONSUME','true',999,0,100.0,'Item/Consume.xml',NULL,NULL),
            (4,'Event_healthpotion_1',1,'LOW','CONSUME_TAB','','false',
             50,'CONSUME','true',99,0,100.0,'Item/Consume.xml',NULL,NULL)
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
      sql.execute("UPDATE item_serial_seq SET next_serial=900000 WHERE id=1");
    }
  }

  private static long insertItem(
      Database db, int tab, int slot, long serial, String itemId, long itemRowId, int stackCount, int enhance)
      throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("""
            INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
              item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
            VALUES(1,?,?,?,0,?,?,'RARE',100.0,?,0,?,?)
            """, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, (tab << 16) | slot);
      ps.setInt(2, slot);
      ps.setLong(3, serial);
      ps.setString(4, itemId);
      ps.setLong(5, itemRowId);
      ps.setInt(6, stackCount);
      ps.setInt(7, enhance);
      ps.setInt(8, tab);
      ps.executeUpdate();
      try (var keys = ps.getGeneratedKeys()) {
        require(keys.next(), "未生成背包主键");
        return keys.getLong(1);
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
        require(rs.next(), "缺少目标装备 tab=" + tab + " slot=" + slot);
        var row = new FeatureDb.InvRow(rs.getLong(1), slot, tab, rs.getLong(2), GEAR, 1, false, rs.getString(3));
        return NativeItemCodec.encode(InventoryItemBusiness.inventory(conn, row, 1));
      }
    }
  }

  private static void assertLedgerBalancedAndFkClean(Database db) throws SQLException {
    long broken = scalar(db, """
        SELECT count(*) FROM (
          SELECT tx_id,pair_no FROM economy_double_entry_journal GROUP BY tx_id,pair_no
          HAVING SUM(delta_amount)<>0 OR count(*)<>2)
        """);
    require(broken == 0L, "复式账本借贷不平");
    require(scalar(db, "SELECT count(*) FROM pragma_foreign_key_check") == 0L, "外键一致性校验失败");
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
        require(rs.next(), "标量查询无结果: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void expectRejected(ThrowingRun action, String expectedSubstring) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage() != null && expected.getMessage().contains(expectedSubstring),
          "拒绝原因不符: " + expected.getMessage());
      return;
    }
    throw new AssertionError("预期应抛出包含如下文本的 IllegalArgumentException: " + expectedSubstring);
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception ignored) {
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  @FunctionalInterface
  private interface BoolAttempt {
    boolean run() throws Exception;
  }

  @FunctionalInterface
  private interface ThrowingRun {
    void run() throws Exception;
  }
}
