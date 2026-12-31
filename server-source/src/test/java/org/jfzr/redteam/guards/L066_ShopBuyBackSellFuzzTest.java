// 【模块职责】验证 L066 NPC 出售资格守卫的强卖攻击矩阵与合法装备/消耗品/材料正常买卖及回购闭环。
// 【上游入口与下游输出】创建隔离 SQLite 夹具，遍历锁定/穿戴/任务页签/负价/零价/过期/零数量/负数量攻击并校验状态零变化。
// 【线程模型与不变量】单线程独立临时库，不触碰生产库；强卖用例 100% 抛出 BusinessRejectionException，正常买卖与回购全绿。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增或调整 L066 守卫规则时同步扩充本测试矩阵并复跑 6 项既有商店回归。

package org.jfzr.redteam.guards;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.balance.SoloEconomy;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.BuyBackService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;

/** Attack-matrix fuzz test and positive regression for L066_NpcSellEligibilityGuard. */
public final class L066_ShopBuyBackSellFuzzTest {
  private static final long CHAR_ID = 1L;
  private static final long INITIAL_GOLD = 50_000L;
  private static final String VENDOR = "Ep01VillageMerchant_L066";

  private int assertions;

  private L066_ShopBuyBackSellFuzzTest() {}

  public static void main(String[] args) throws Exception {
    var runner = new L066_ShopBuyBackSellFuzzTest();
    Path work = Files.createTempDirectory("l066-sell-guard-fuzz-");
    Path res = work.resolve("res");
    Files.createDirectories(res);
    SoloBalance solo = SoloBalance.from(new Properties());
    try (var db = new Database(work.resolve("fixture.db").toString(), solo)) {
      runner.seedDatabase(db, res);
      try (Connection conn = db.open()) {
        runner.verifyQuestAndPendingTabRejections(conn);
        runner.verifyEquippedLockedExpiredRejections(conn);
        runner.verifyExplicitNonPositivePriceAndUnsellableRejections(conn);
        runner.verifyQuantityAndBoundaryRejections(conn);
        runner.verifyNormalSellAndSoloFallbackAllowed(conn);
      }
      runner.verifyNormalTownSellAndBuyBackFlow(db);
      runner.verifyWiredTownShopSyncRoute(db);
      runner.verifyWiredBatchSellRoute(db);
      runner.verifyUnmappedQuestTab4Fallback(work, solo);
    } finally {
      deleteTree(work);
    }
    System.out.println("PASS L066_ShopBuyBackSellFuzzTest assertions=" + runner.assertions);
  }

  private void seedDatabase(Database db, Path resourceDir) throws Exception {
    db.applySchema();
    EquipmentMigration.apply(db, resourceDir.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resourceDir.toString()));
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      seedSchemaAndCatalog(sql);
      seedItems(sql);
      seedInventory(sql);
    }
  }

  private void seedSchemaAndCatalog(Statement sql) throws Exception {
    sql.execute("ALTER TABLE character_inventory ADD COLUMN is_locked INTEGER NOT NULL DEFAULT 0");
    sql.execute("ALTER TABLE character_inventory ADD COLUMN lock_state TEXT NOT NULL DEFAULT ''");
    sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l066-fuzz','')");
    sql.execute(
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
            + " VALUES(1,1,0,'L066Tester',1,60," + INITIAL_GOLD + ",0)");
    sql.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT)");
    sql.execute("INSERT INTO ClassInfo(row_id,ClassType,Id) VALUES(1,'1','F_WARRIOR')");
    sql.execute("CREATE TABLE ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
    sql.execute("INSERT INTO ShopInfo(row_id,IsCanonical) VALUES(1,1)");
    sql.execute(
        "CREATE TABLE FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
    sql.execute(
        "INSERT INTO FixedNpcInfo(row_id,Id,Shop_table,Shop_row_id)"
            + " VALUES(1,'" + VENDOR + "','ShopInfo',1)");
    sql.execute(
        "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, scope TEXT, code TEXT)");
    sql.execute(
        "INSERT INTO inventory_tab_map(tab_value,scope,code) VALUES"
            + "(0,'ROLE','EQUIPMENT_TAB'),(1,'ROLE','CONSUME_TAB'),"
            + "(2,'ROLE','QUEST_TAB'),(3,'ROLE','MATERIAL_TAB'),"
            + "(4,'ROLE','QUEST_TAB'),(9,'ROLE','PENDING')");
    sql.execute(
        """
        CREATE TABLE ItemInfo(
          row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT,
          Grade TEXT DEFAULT 'RARE', ItemLevel INTEGER DEFAULT 50,
          MaxStackCount INTEGER DEFAULT 99, MaxPossessionLimit INTEGER DEFAULT 999,
          SellPrice INTEGER, PriceCategory TEXT, CanSellTotheShop TEXT DEFAULT 'true',
          EquipInfo_MaxDurability REAL DEFAULT 100.0, EquipInfo_EquipPart TEXT DEFAULT 'NONE',
          src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT '',
          EquipInfo_Status_value TEXT DEFAULT ''
        )
        """);
    sql.execute(
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)");
    sql.execute(
        "CREATE TABLE InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 64, 0, 'GeneralInfo_CN.xml')");
  }

  private void seedItems(Statement sql) throws Exception {
    sql.execute(
        """
        INSERT INTO ItemInfo(row_id,Id,InventoryTab,Grade,ItemLevel,SellPrice,PriceCategory,CanSellTotheShop) VALUES
          (101,'Normal_Sword','EQUIPMENT_TAB','RARE',50,1200,'EQUIPMENT','true'),
          (102,'Normal_Potion','CONSUME_TAB','MIDDLE',30,250,'CONSUME','true'),
          (103,'Normal_Ore','MATERIAL_TAB','COMMON',20,80,'MATERIAL','true'),
          (104,'Solo_NullPrice_Sword','EQUIPMENT_TAB','RARE',40,NULL,'EQUIPMENT','true'),
          (105,'Solo_NullPrice_Potion','CONSUME_TAB','HIGH',25,NULL,'CONSUME','true'),
          (201,'Quest_Key_Tab4','QUEST_TAB','COMMON',50,NULL,'COMMON','true'),
          (202,'Quest_Key_WithPrice','QUEST_TAB','COMMON',50,500,'COMMON','true'),
          (203,'Pending_Token','PENDING','RARE',50,500,'MATERIAL','true'),
          (204,'NegPrice_Special','MATERIAL_TAB','RARE',50,-1,'MATERIAL','true'),
          (205,'ZeroPrice_Special','EQUIPMENT_TAB','LEGENDARY',60,0,'EQUIPMENT','true'),
          (206,'Flagged_Unsellable','EQUIPMENT_TAB','RARE',50,900,'EQUIPMENT','false'),
          (207,'Flagged_Unsellable_Zero','MATERIAL_TAB','COMMON',20,NULL,'MATERIAL','0')
        """);
  }

  private void seedInventory(Statement sql) throws Exception {
    sql.execute(
        """
        INSERT INTO character_inventory(
          id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,expire_time,tab,is_locked,lock_state
        ) VALUES
          (1, 1, 1,  0, 9001, 0, 'Normal_Sword',           101, 'RARE',      100, 1, 0, NULL,                  0, 0, ''),
          (2, 1, 2,  1, 9002, 0, 'Normal_Potion',          102, 'MIDDLE',    100, 5, 0, '2099-12-31 23:59:59', 1, 0, ''),
          (3, 1, 3,  2, 9003, 0, 'Normal_Ore',             103, 'COMMON',    100, 9, 0, NULL,                  3, 0, ''),
          (4, 1, 4,  3, 9004, 0, 'Solo_NullPrice_Sword',   104, 'RARE',      100, 1, 0, NULL,                  0, 0, ''),
          (5, 1, 5,  4, 9005, 0, 'Solo_NullPrice_Potion',  105, 'HIGH',      100, 3, 0, NULL,                  1, 0, ''),
          (6, 1, 6, 10, 9006, 0, 'Quest_Key_Tab4',         201, 'COMMON',    100, 1, 0, NULL,                  4, 0, ''),
          (7, 1, 7, 11, 9007, 0, 'Quest_Key_WithPrice',    202, 'COMMON',    100, 1, 0, NULL,                  2, 0, ''),
          (8, 1, 8, 12, 9008, 0, 'Pending_Token',          203, 'RARE',      100, 1, 0, NULL,                  9, 0, ''),
          (9, 1, 9, 13, 9009, 0, 'Quest_Key_WithPrice',    202, 'COMMON',    100, 1, 0, NULL,                  3, 0, ''),
          (10,1,10, 14, 9010, 0, 'Pending_Token',          203, 'RARE',      100, 1, 0, NULL,                  3, 0, ''),
          (11,1,11, 15, 9011, 0, 'Normal_Sword',           101, 'RARE',      100, 1, 1, NULL,                  0, 0, ''),
          (12,1,12, 16, 9012, 0, 'Normal_Sword',           101, 'RARE',      100, 1, 0, NULL,                  0, 1, ''),
          (13,1,13, 17, 9013, 0, 'Normal_Potion',          102, 'MIDDLE',    100, 2, 0, '2020-01-01 00:00:00', 1, 0, ''),
          (14,1,14, 18, 9014, 0, 'Normal_Potion',          102, 'MIDDLE',    100, 2, 0, 'not-a-timestamp',     1, 0, ''),
          (15,1,15, 19, 9015, 0, 'NegPrice_Special',       204, 'RARE',      100, 2, 0, NULL,                  3, 0, ''),
          (16,1,16, 20, 9016, 0, 'ZeroPrice_Special',      205, 'LEGENDARY', 100, 1, 0, NULL,                  0, 0, ''),
          (17,1,17, 21, 9017, 0, 'Flagged_Unsellable',     206, 'RARE',      100, 1, 0, NULL,                  0, 0, ''),
          (18,1,18, 22, 9018, 0, 'Flagged_Unsellable_Zero',207, 'COMMON',    100, 2, 0, NULL,                  3, 0, ''),
          (19,1,19, 23, 9019, 0, 'Normal_Ore',             103, 'COMMON',    100, 0, 0, NULL,                  3, 0, ''),
          (20,1,20, 24, 9020, 0, 'Normal_Sword',           101, 'RARE',      100, 1, 0, NULL,                  0, 0, 'LOCKED')
        """);
  }

  private void verifyQuestAndPendingTabRejections(Connection conn) throws Exception {
    String before = snapshot(conn);
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 4, 10, 201, true),
        "QUEST_TAB(tab=4) with NULL SellPrice must reject even in solo mode");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 4, 10, 201, false),
        "QUEST_TAB(tab=4) must reject in non-solo mode");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 2, 11, 202, true),
        "QUEST_TAB(tab=2) with positive SellPrice must reject");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 9, 12, 203, true),
        "PENDING(tab=9) must reject");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 3, 13, 202, true),
        "Spoofed MATERIAL_TAB slot holding QUEST_TAB ItemInfo must reject");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 3, 14, 203, true),
        "Spoofed MATERIAL_TAB slot holding PENDING ItemInfo must reject");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, -1, 10, 0, true),
        "Batch-sell wildcard tab=-1 resolving to QUEST_TAB(tab=4) must reject");
    check(before.equals(snapshot(conn)), "quest/pending rejections must not mutate DB");
  }

  private void verifyEquippedLockedExpiredRejections(Connection conn) throws Exception {
    String before = snapshot(conn);
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 0, 15, 101, true),
        "equipped=1 item must reject");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 0, 16, 101, true),
        "is_locked=1 item must reject");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 0, 24, 101, true),
        "lock_state=LOCKED item must reject even when is_locked=0");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 1, 17, 102, true),
        "expired item must reject");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 1, 18, 102, true),
        "malformed expire_time must fail closed");
    check(before.equals(snapshot(conn)), "equipped/locked/expired rejections must not mutate DB");
  }

  private void verifyExplicitNonPositivePriceAndUnsellableRejections(Connection conn)
      throws Exception {
    String before = snapshot(conn);
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 3, 19, 204, true),
        "SellPrice=-1 must reject in solo mode without SoloEconomy fallback");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 3, 19, 204, false),
        "SellPrice=-1 must reject in non-solo mode");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 0, 20, 205, true),
        "SellPrice=0 must reject in solo mode without SoloEconomy fallback");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 0, 20, 205, false),
        "SellPrice=0 must reject in non-solo mode");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 0, 21, 206, true),
        "CanSellTotheShop=false must reject");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 3, 22, 207, true),
        "CanSellTotheShop=0 with NULL SellPrice must reject in solo mode");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 0, 3, 104, false),
        "NULL SellPrice must reject when soloEnabled=false");
    check(before.equals(snapshot(conn)), "price/flag rejections must not mutate DB");
  }

  private void verifyQuantityAndBoundaryRejections(Connection conn) throws Exception {
    String before = snapshot(conn);
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 3, 2, 103, 0, true),
        "zero sell quantity must reject");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 3, 2, 103, -1, true),
        "negative sell quantity (-1) must reject");
    expectRejected(
        () ->
            L066_NpcSellEligibilityGuard.assertSellableSlotInTx(
                conn, CHAR_ID, 3, 2, 103, Integer.MIN_VALUE, true),
        "negative sell quantity (MIN_VALUE) must reject");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 3, 2, 103, 10, true),
        "sell quantity exceeding stack_count must reject");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 3, 23, 103, true),
        "DB stack_count=0 must reject");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 3, 2, 101, true),
        "mismatched itemRowId must reject");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, -2, 0, 101, true),
        "invalid tab < -1 must reject");
    expectRejected(
        () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 0, -1, 101, true),
        "negative slotIndex must reject");
    check(before.equals(snapshot(conn)), "quantity/boundary rejections must not mutate DB");
  }

  private void verifyNormalSellAndSoloFallbackAllowed(Connection conn) throws Exception {
    long swordPrice =
        L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 0, 0, 101, 1, false);
    check(swordPrice == 1200L, "normal equipment explicit price=1200");

    long potionPrice =
        L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 1, 1, 102, 5, false);
    check(potionPrice == 250L, "normal non-expired consumable explicit price=250");

    long orePrice =
        L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, -1, 2, 0, 4, true);
    check(orePrice == 80L, "wildcard tab=-1 normal material explicit price=80");

    long soloSwordPrice =
        L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 0, 3, 104, true);
    check(
        soloSwordPrice == SoloEconomy.sell(40, "RARE", "EQUIPMENT"),
        "solo NULL SellPrice legal equipment uses SoloEconomy.sell()");

    long soloPotionPrice =
        L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 1, 4, 105, true);
    check(
        soloPotionPrice == SoloEconomy.sell(25, "HIGH", "CONSUME"),
        "solo NULL SellPrice legal consumable uses SoloEconomy.sell()");
  }

  private void verifyNormalTownSellAndBuyBackFlow(Database db) throws Exception {
    try (Connection conn = db.open()) {
      long price =
          L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 3, 2, 103, 5, true);
      check(price == 80L, "pre-checked normal ore price=80");
    }
    long afterSell = TownShopSync.sell(db, CHAR_ID, VENDOR, 3, 2, 5);
    check(afterSell == INITIAL_GOLD + 400L, "TownShopSync normal sell credited 400 gold");
    var buyBack = new BuyBackService(db);
    var offers = buyBack.list(CHAR_ID, VENDOR);
    check(offers.size() == 1, "buyback list has 1 offer after normal sale");
    var restored = buyBack.restore(CHAR_ID, VENDOR, offers.getFirst().ticket());
    check(restored.wallet() == INITIAL_GOLD, "buyback restored exact initial gold");
  }

  private void verifyWiredTownShopSyncRoute(Database db) throws Exception {
    String before;
    try (Connection conn = db.open()) {
      before = snapshot(conn);
    }
    int[][] forbiddenSlots = {
      {4, 10, 1}, // QUEST_TAB tab=4 NULL SellPrice
      {2, 11, 1}, // QUEST_TAB tab=2 positive SellPrice
      {9, 12, 1}, // PENDING tab=9
      {3, 13, 1}, // spoofed MATERIAL_TAB holding QUEST_TAB ItemInfo
      {3, 14, 1}, // spoofed MATERIAL_TAB holding PENDING ItemInfo
      {0, 16, 1}, // is_locked=1
      {0, 24, 1}, // is_locked=0, lock_state='LOCKED'
      {3, 19, 1}, // explicit SellPrice=-1 in solo mode
      {0, 20, 1}, // explicit SellPrice=0 in solo mode
    };
    for (int[] target : forbiddenSlots) {
      expectRejected(
          () -> TownShopSync.sell(db, CHAR_ID, VENDOR, target[0], target[1], target[2]),
          "TownShopSync.sell must reject tab=" + target[0] + " slot=" + target[1]);
    }
    try (Connection conn = db.open()) {
      check(before.equals(snapshot(conn)), "wired TownShopSync rejections must not mutate DB");
    }
    long expectedSolo = SoloEconomy.sell(25, "HIGH", "CONSUME");
    long afterSolo = TownShopSync.sell(db, CHAR_ID, VENDOR, 1, 4, 1);
    check(
        afterSolo == INITIAL_GOLD + expectedSolo,
        "TownShopSync.sell allows solo NULL SellPrice legal consumable");
  }

  private void verifyWiredBatchSellRoute(Database db) throws Exception {
    var dao = new P12WaveStateDao(db);
    String before;
    try (Connection conn = db.open()) {
      before = snapshot(conn);
    }
    List<P12StockSaveBridge.SellItemRequest> forbiddenRequests =
        List.of(
            new P12StockSaveBridge.SellItemRequest(4, 10, 1),
            new P12StockSaveBridge.SellItemRequest(-1, 10, 1),
            new P12StockSaveBridge.SellItemRequest(2, 11, 1),
            new P12StockSaveBridge.SellItemRequest(9, 12, 1),
            new P12StockSaveBridge.SellItemRequest(3, 13, 1),
            new P12StockSaveBridge.SellItemRequest(3, 14, 1),
            new P12StockSaveBridge.SellItemRequest(0, 16, 1),
            new P12StockSaveBridge.SellItemRequest(0, 24, 1),
            new P12StockSaveBridge.SellItemRequest(3, 19, 1),
            new P12StockSaveBridge.SellItemRequest(0, 20, 1),
            new P12StockSaveBridge.SellItemRequest(0, 3, 1),
            new P12StockSaveBridge.SellItemRequest(0, 21, 1));
    for (var req : forbiddenRequests) {
      var res =
          P12TownConvenienceService.sellInventoryItemsAtomic(
              dao, (int) CHAR_ID, List.of(req), VENDOR, true);
      check(
          res.outcome() == P12StockSaveBridge.Outcome.REJECTED && res.primaryId() == 0L,
          "batch sell must reject tab=" + req.tabCategory() + " slot=" + req.slotIndex());
    }
    var mixed =
        P12TownConvenienceService.sellInventoryItemsAtomic(
            dao,
            (int) CHAR_ID,
            List.of(
                new P12StockSaveBridge.SellItemRequest(1, 1, 1),
                new P12StockSaveBridge.SellItemRequest(0, 16, 1)),
            VENDOR,
            true);
    check(
        mixed.outcome() == P12StockSaveBridge.Outcome.REJECTED && mixed.primaryId() == 0L,
        "mixed batch with locked item must atomically roll back");
    try (Connection conn = db.open()) {
      check(before.equals(snapshot(conn)), "wired batch sell rejections must not mutate DB");
    }
    var ok =
        P12TownConvenienceService.sellInventoryItemsAtomic(
            dao,
            (int) CHAR_ID,
            List.of(new P12StockSaveBridge.SellItemRequest(1, 1, 2)),
            VENDOR,
            true);
    check(
        ok.outcome() == P12StockSaveBridge.Outcome.COMMITTED && ok.primaryId() == 500L,
        "batch sell of normal consumable must commit +500 gold");
  }

  private void verifyUnmappedQuestTab4Fallback(Path work, SoloBalance solo) throws Exception {
    try (var db = new Database(work.resolve("unmapped-tab4.db").toString(), solo)) {
      db.applySchema();
      try (Connection conn = db.open();
          Statement sql = conn.createStatement()) {
        sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER)");
        sql.execute(
            "CREATE TABLE character_inventory("
                + "id INTEGER PRIMARY KEY, character_id INTEGER, slot_key INTEGER,"
                + " slot_index INTEGER, item_serial INTEGER, item_id TEXT,"
                + " item_row_id INTEGER, stack_count INTEGER, equipped INTEGER, tab INTEGER)");
        sql.execute("INSERT INTO ItemInfo VALUES(1, 'Mystery_Quest_Item', 100)");
        sql.execute(
            "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
                + "item_id,item_row_id,stack_count,equipped,tab)"
                + " VALUES(1,1,1,0,7001,'Mystery_Quest_Item',1,1,0,4)");
        expectRejected(
            () -> L066_NpcSellEligibilityGuard.assertSellableSlotInTx(conn, CHAR_ID, 4, 0, 1, true),
            "unmapped tab=4 must fail closed as default QUEST_TAB");
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingCall {
    void run() throws Exception;
  }

  private void expectRejected(ThrowingCall call, String message) throws Exception {
    try {
      call.run();
    } catch (BusinessRejectionException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + message);
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }

  private static String snapshot(Connection conn) throws Exception {
    var out = new StringBuilder();
    try (PreparedStatement q =
            conn.prepareStatement("SELECT gold, dia FROM game_character WHERE id = ?")) {
      q.setLong(1, CHAR_ID);
      try (ResultSet rs = q.executeQuery()) {
        if (rs.next()) {
          out.append("gold=").append(rs.getLong(1)).append(",dia=").append(rs.getLong(2));
        }
      }
    }
    try (PreparedStatement q =
            conn.prepareStatement(
                "SELECT id, tab, slot_index, stack_count, equipped, is_locked"
                    + " FROM character_inventory WHERE character_id = ? ORDER BY id")) {
      q.setLong(1, CHAR_ID);
      try (ResultSet rs = q.executeQuery()) {
        while (rs.next()) {
          out.append('|')
              .append(rs.getLong(1))
              .append(':')
              .append(rs.getInt(2))
              .append(':')
              .append(rs.getInt(3))
              .append(':')
              .append(rs.getInt(4))
              .append(':')
              .append(rs.getInt(5))
              .append(':')
              .append(rs.getInt(6));
        }
      }
    }
    return out.toString();
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
