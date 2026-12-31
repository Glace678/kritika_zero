// 【模块职责】验证 L014 宠物探险单账本原子结算器在重登、非法 claimMode、满包回滚与极简库回退下均无双写翻倍。
// 【上下游】调用 L014PetExploreRewardSettler、Phase9Offline、RewardInventory 与 StockPetExpeditions。
// 【线程模型与不变量】仅使用临时目录与隔离 SQLite 库；单次事务失败必须完全回滚探险槽位、券与奖励。
// 【修改后的验证入口】编译并运行 org.jfzr.expansion.L014PetExploreNoDoubleGrantTest。
package org.jfzr.expansion;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.expansion.l014.L014PetExploreRewardSettler;
import org.jfzr.expansion.l014.L014PetExploreRewardSettler.LedgerTarget;
import org.jfzr.expansion.l014.L014PetExploreRewardSettler.SettlementOutcome;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9Offline;
import org.jfzr.feature.StockPetExpeditions;

public final class L014PetExploreNoDoubleGrantTest {
  private static final long OWNER = 1L;
  private static final long NOW = 1_730_005_000L;
  private static final String REWARD_MAT = "Item_L014_Probe4_Mat";
  private static final String REWARD_SPECIAL = "Item_L014_Special_Gem";
  private static final String REWARD_LEGACY = "Item_L014_Legacy_Goods";
  private static final String TICKET_ITEM = "Item_Pet_Special_Ticket";
  private static final String FILLER_ITEM = "Item_L014_Bag_Filler";

  private static int assertions;

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private L014PetExploreNoDoubleGrantTest() {}

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("L014 assertion failed: " + label);
    }
    assertions++;
  }

  private static void expectException(Class<? extends Throwable> expected, Action action, String label)
      throws Exception {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expected.isInstance(thrown)) {
        assertions++;
        return;
      }
      throw new AssertionError(
          "Expected " + expected.getSimpleName() + " for " + label + " but got " + thrown, thrown);
    }
    throw new AssertionError("Expected " + expected.getSimpleName() + " for " + label);
  }

  private static StockPetExpeditions.Catalog buildCatalog() {
    var area1 = new StockPetExpeditions.Area(1, 60, 0, "Table_Probe4", "AREA_1");
    var area2 = new StockPetExpeditions.Area(2, 120, 0, "Table_Mixed", "AREA_2");
    var rNormal5 = new StockPetExpeditions.Reward(REWARD_MAT, 5, BigDecimal.ONE, false, true);
    var rSpecial1 = new StockPetExpeditions.Reward(REWARD_SPECIAL, 1, BigDecimal.ONE, true, true);
    return new StockPetExpeditions.Catalog(
        Map.of(1, area1, 2, area2),
        Map.of(
            "Table_Probe4", List.of(rNormal5),
            "Table_Mixed", List.of(rNormal5, rSpecial1)),
        TICKET_ITEM,
        Map.of("HIGH", 3, "N", 2),
        2);
  }

  private static void seedFullDatabase(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'l014_hero','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(1,10,0,'L014Hero',1,60,1000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL,"
              + "name_cn TEXT NOT NULL,evidence TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO inventory_tab_map VALUES"
              + "(2,'ROLE','MATERIAL_TAB','材料背包','test'),"
              + "(6,'PET','PET_TAB','宠物背包','test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "src_file TEXT NOT NULL,ExpandLevel INTEGER NOT NULL,"
              + "SlotSize INTEGER NOT NULL,CashInventoryNumber INTEGER NOT NULL)");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,4,0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY,Id TEXT NOT NULL,InventoryTab TEXT NOT NULL,"
              + "MaxStackCount INTEGER NOT NULL,MaxPossessionLimit INTEGER NOT NULL DEFAULT 0,"
              + "Grade TEXT NOT NULL DEFAULT 'HIGH',EquipInfo_MaxDurability REAL NOT NULL DEFAULT 100)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit,Grade,EquipInfo_MaxDurability) VALUES"
              + "(101,'" + REWARD_MAT + "','MATERIAL_TAB',999,0,'HIGH',100),"
              + "(102,'" + REWARD_SPECIAL + "','MATERIAL_TAB',1,0,'HIGH',100),"
              + "(103,'" + REWARD_LEGACY + "','MATERIAL_TAB',999,0,'HIGH',100),"
              + "(104,'" + FILLER_ITEM + "','MATERIAL_TAB',1,0,'HIGH',100)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
              + "slot_key INTEGER DEFAULT 0,slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER DEFAULT 0,item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
              + "grade TEXT DEFAULT 'HIGH',durability REAL DEFAULT 100,"
              + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
              + "tab INTEGER DEFAULT 0,option_choice TEXT DEFAULT '',"
              + "expire_time TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_explore_pet_binding("
              + "owner INTEGER NOT NULL,slot INTEGER NOT NULL,pet_id TEXT NOT NULL,"
              + "pet_serial INTEGER NOT NULL,repeat_count INTEGER NOT NULL DEFAULT 0,"
              + "PRIMARY KEY(owner,slot))");
    }
  }

  private static long inventoryCount(Database db, String itemId) throws Exception {
    try (Connection conn = db.open()) {
      return RewardInventory.count(conn, OWNER, itemId);
    }
  }

  private static long goodsCount(Database db, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(n),0) FROM p9_goods WHERE owner=? AND item=?")) {
      ps.setLong(1, OWNER);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "scalar query returned row: " + sql);
      return rs.getLong(1);
    }
  }

  private static void insertReadyExplore(Database db, int slot, int tier, String petId)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO p9_explore(owner,slot,tier,ready) VALUES("
              + OWNER + "," + slot + "," + tier + "," + (NOW - 60) + ")");
      if (petId != null) {
        st.execute(
            "INSERT INTO p9_explore_pet_binding(owner,slot,pet_id,pet_serial,repeat_count) VALUES("
                + OWNER + "," + slot + ",'" + petId + "',6001,0)");
      }
    }
  }

  private static void testProbe4NoDoubleGrantOnRelog(
      Database db, Phase9Endgame game, StockPetExpeditions.Catalog catalog) throws Exception {
    insertReadyExplore(db, 0, 1, "Pet_L014");

    SettlementOutcome outcome =
        L014PetExploreRewardSettler.settleSlot(
            db, catalog, OWNER, NOW, 0, L014PetExploreRewardSettler.CLAIM_MODE_NORMAL);

    check(outcome.ledger() == LedgerTarget.CHARACTER_INVENTORY, "settled directly to inventory");
    check(outcome.normalRewards().size() == 1, "1 normal reward granted");
    check(inventoryCount(db, REWARD_MAT) == 5L, "character_inventory == 5 right after claim");
    check(goodsCount(db, REWARD_MAT) == 0L, "p9_goods == 0 right after claim (no double write)");
    check(scalar(db, "SELECT COUNT(*) FROM p9_explore WHERE owner=1") == 0L, "explore slot cleared");

    Phase9Offline.SessionActiveSummary relog = Phase9Offline.touchAndSettleOnSessionActive(game);
    check(relog.redeemedGoodsCount() == 0, "relog redeems 0 goods for single-ledger reward");
    check(inventoryCount(db, REWARD_MAT) == 5L, "character_inventory remains strictly 5 after relog");
    check(goodsCount(db, REWARD_MAT) == 0L, "p9_goods remains 0 after relog");
  }

  private static void testInvalidClaimModeRejected(
      Database db, StockPetExpeditions.Catalog catalog) throws Exception {
    insertReadyExplore(db, 1, 2, "Pet_L014");
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR REPLACE INTO p9_goods(owner,item,n) VALUES(1,'" + TICKET_ITEM + "',3)");
    }

    expectException(
        IllegalArgumentException.class,
        () -> L014PetExploreRewardSettler.settleSlot(db, catalog, OWNER, NOW, 1, -1),
        "claimMode=-1 rejected");
    expectException(
        IllegalArgumentException.class,
        () -> L014PetExploreRewardSettler.settleSlot(db, catalog, OWNER, NOW, 1, 3),
        "claimMode=3 rejected");
    expectException(
        IllegalArgumentException.class,
        () -> L014PetExploreRewardSettler.settleSlot(db, catalog, OWNER, NOW, 1, 99),
        "claimMode=99 rejected");

    check(
        scalar(db, "SELECT COUNT(*) FROM p9_explore WHERE owner=1 AND slot=1") == 1L,
        "invalid claimMode keeps explore slot intact");
    check(goodsCount(db, TICKET_ITEM) == 3L, "invalid claimMode never deducts special ticket");
    check(inventoryCount(db, REWARD_SPECIAL) == 0L, "invalid claimMode grants no special reward");

    // claimMode=1 (CLAIM_MODE_NORMAL_ALT) 走普通领取，绝不扣特殊票、不发特殊奖
    long matBeforeAlt = inventoryCount(db, REWARD_MAT);
    SettlementOutcome altNormal =
        L014PetExploreRewardSettler.settleSlot(
            db, catalog, OWNER, NOW, 1, L014PetExploreRewardSettler.CLAIM_MODE_NORMAL_ALT);
    check(altNormal.normalRewards().size() == 1, "claimMode=1 grants normal reward");
    check(altNormal.specialRewards().isEmpty(), "claimMode=1 grants no special reward");
    check(inventoryCount(db, REWARD_MAT) == matBeforeAlt + 5L, "claimMode=1 adds normal reward");
    check(goodsCount(db, TICKET_ITEM) == 3L, "claimMode=1 never deducts special ticket");
    check(inventoryCount(db, REWARD_SPECIAL) == 0L, "claimMode=1 keeps special reward at 0");
  }

  private static void testInventoryTicketRespectsEquippedAndExpireTime(
      Database db, StockPetExpeditions.Catalog catalog) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      RewardInventory.remove(conn, OWNER, FILLER_ITEM, 1);
      st.execute("DELETE FROM p9_goods WHERE owner=1 AND item='" + TICKET_ITEM + "'");
      // 插入已装备（equipped=1）与已过期（2020-01-01）的特殊票，均不可被扣除
      st.execute(
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,stack_count,equipped,tab,expire_time)"
              + " VALUES(1,100,10,9001,'" + TICKET_ITEM + "',5,1,2,'')");
      st.execute(
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,stack_count,equipped,tab,expire_time)"
              + " VALUES(1,101,11,9002,'" + TICKET_ITEM + "',5,0,2,'2020-01-01 00:00:00')");
    }
    insertReadyExplore(db, 1, 2, "Pet_L014");

    expectException(
        IllegalArgumentException.class,
        () ->
            L014PetExploreRewardSettler.settleSlot(
                db, catalog, OWNER, NOW, 1, L014PetExploreRewardSettler.CLAIM_MODE_SPECIAL),
        "claimMode=2 rejects when only equipped or expired tickets exist");

    // 补充未装备且未过期的合法票（2030-01-01），claimMode=2 成功扣 2 张并发特殊奖
    long specialBefore = inventoryCount(db, REWARD_SPECIAL);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,stack_count,equipped,tab,expire_time)"
              + " VALUES(1,102,12,9003,'" + TICKET_ITEM + "',3,0,2,'2030-01-01 00:00:00')");
    }
    SettlementOutcome specialOk =
        L014PetExploreRewardSettler.settleSlot(
            db, catalog, OWNER, NOW, 1, L014PetExploreRewardSettler.CLAIM_MODE_SPECIAL);
    check(specialOk.specialRewards().size() == 1, "claimMode=2 grants special reward with valid ticket");
    check(
        inventoryCount(db, REWARD_SPECIAL) == specialBefore + 1L,
        "claimMode=2 special reward credited");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_serial=9003")
            == 1L,
        "claimMode=2 deducted 2 from valid unequipped unexpired ticket stack");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_serial=9001")
            == 5L,
        "equipped ticket row untouched");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_serial=9002")
            == 5L,
        "expired ticket row untouched");

    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("DELETE FROM character_inventory WHERE item_serial IN (9001, 9002, 9003)");
    }
  }

  private static void testFullBagAtomicRollbackAndRetry(
      Database db, StockPetExpeditions.Catalog catalog) throws Exception {
    int capacity;
    try (Connection conn = db.open()) {
      capacity = InventoryCapacityDao.capacity(conn, OWNER, 2);
      long used =
          scalar(
              db,
              "SELECT COUNT(*) FROM character_inventory WHERE character_id=1 AND tab=2 AND equipped=0");
      int toFill = (int) (capacity - used);
      for (int i = 0; i < toFill; i++) {
        RewardInventory.give(conn, OWNER, FILLER_ITEM, 1);
      }
    }
    check(capacity >= 4, "resolved material tab capacity >= 4");

    long matBefore = inventoryCount(db, REWARD_MAT);
    long ticketBefore = goodsCount(db, TICKET_ITEM);
    insertReadyExplore(db, 2, 2, "Pet_L014");

    // Area 2 grants REWARD_MAT x5 (can top up existing stack) AND REWARD_SPECIAL x1 (needs 1 new slot).
    // Because the bag is full, REWARD_SPECIAL fails with RewardInventory.Full and MUST roll back
    // REWARD_MAT x5, ticket deduction, explore slot deletion, and binding deletion atomically.
    expectException(
        RewardInventory.Full.class,
        () ->
            L014PetExploreRewardSettler.settleSlot(
                db, catalog, OWNER, NOW, 2, L014PetExploreRewardSettler.CLAIM_MODE_SPECIAL),
        "full bag throws RewardInventory.Full");

    check(
        scalar(db, "SELECT COUNT(*) FROM p9_explore WHERE owner=1 AND slot=2") == 1L,
        "full bag rollback preserves p9_explore slot");
    check(
        scalar(db, "SELECT COUNT(*) FROM p9_explore_pet_binding WHERE owner=1 AND slot=2") == 1L,
        "full bag rollback preserves pet binding");
    check(goodsCount(db, TICKET_ITEM) == ticketBefore, "full bag rollback preserves special ticket");
    check(inventoryCount(db, REWARD_MAT) == matBefore, "full bag rollback reverts partial normal reward");
    check(inventoryCount(db, REWARD_SPECIAL) == 0L, "full bag rollback grants no special reward");

    // Free 1 slot and retry -> succeeds cleanly.
    try (Connection conn = db.open()) {
      RewardInventory.remove(conn, OWNER, FILLER_ITEM, 1);
    }
    SettlementOutcome retry =
        L014PetExploreRewardSettler.settleSlot(
            db, catalog, OWNER, NOW, 2, L014PetExploreRewardSettler.CLAIM_MODE_SPECIAL);
    check(retry.normalRewards().size() == 1 && retry.specialRewards().size() == 1, "retry grants both");
    check(inventoryCount(db, REWARD_MAT) == matBefore + 5L, "retry adds normal reward once");
    check(inventoryCount(db, REWARD_SPECIAL) == 1L, "retry adds special reward once");
    check(goodsCount(db, REWARD_MAT) == 0L && goodsCount(db, REWARD_SPECIAL) == 0L, "no p9_goods write");
    check(goodsCount(db, TICKET_ITEM) == ticketBefore - 2L, "special ticket deducted once on retry");
    check(scalar(db, "SELECT COUNT(*) FROM p9_explore WHERE owner=1 AND slot=2") == 0L, "slot cleared");
  }

  private static void testLegacyGoodsStillRedeemed(Database db, Phase9Endgame game)
      throws Exception {
    long matBefore = inventoryCount(db, REWARD_MAT);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      RewardInventory.remove(conn, OWNER, FILLER_ITEM, 1);
      st.execute(
          "INSERT INTO p9_goods(owner,item,n) VALUES(1,'" + REWARD_LEGACY + "',3)");
    }
    Phase9Offline.SessionActiveSummary summary = Phase9Offline.touchAndSettleOnSessionActive(game);
    check(summary.redeemedGoodsCount() == 3, "legacy p9_goods redeemed normally by Phase9Offline");
    check(inventoryCount(db, REWARD_LEGACY) == 3L, "legacy item arrived in character_inventory");
    check(goodsCount(db, REWARD_LEGACY) == 0L, "legacy p9_goods drained to 0");
    check(inventoryCount(db, REWARD_MAT) == matBefore, "already-settled reward unchanged");
  }

  private static void testMinimalDatabaseFallback(
      Path dir, StockPetExpeditions.Catalog catalog) throws Exception {
    Path minDbFile = dir.resolve("minimal.sqlite");
    var solo = SoloBalance.from(new Properties());
    try (Database minDb = new Database(minDbFile.toString(), solo)) {
      try (Connection conn = minDb.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE p9_explore(owner INTEGER,slot INTEGER,tier INTEGER,ready INTEGER,"
                + "PRIMARY KEY(owner,slot))");
        st.execute(
            "CREATE TABLE p9_goods(owner INTEGER,item TEXT,n INTEGER CHECK(n>=0),"
                + "PRIMARY KEY(owner,item))");
        st.execute("INSERT INTO p9_explore VALUES(1,0,1," + (NOW - 10) + ")");
      }
      SettlementOutcome outcome =
          L014PetExploreRewardSettler.settleSlot(
              minDb, catalog, OWNER, NOW, 0, L014PetExploreRewardSettler.CLAIM_MODE_NORMAL);
      check(outcome.ledger() == LedgerTarget.P9_GOODS, "minimal DB falls back to p9_goods");
      check(goodsCount(minDb, REWARD_MAT) == 5L, "minimal DB writes 5 to p9_goods");
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l014-pet-explore-no-double-grant-");
    Path dbFile = dir.resolve("l014.sqlite");
    var solo = SoloBalance.from(new Properties());
    Clock fixedClock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
    StockPetExpeditions.Catalog catalog = buildCatalog();

    try (Database db = new Database(dbFile.toString(), solo)) {
      seedFullDatabase(db);
      var game = new Phase9Endgame(db, OWNER, dir.toString(), fixedClock);
      testProbe4NoDoubleGrantOnRelog(db, game, catalog);
      testInvalidClaimModeRejected(db, catalog);
      testFullBagAtomicRollbackAndRetry(db, catalog);
      testInventoryTicketRespectsEquippedAndExpireTime(db, catalog);
      testLegacyGoodsStillRedeemed(db, game);
    }
    testMinimalDatabaseFallback(dir, catalog);
    System.out.println("L014PetExploreNoDoubleGrantTest PASS assertions=" + assertions);
  }
}
