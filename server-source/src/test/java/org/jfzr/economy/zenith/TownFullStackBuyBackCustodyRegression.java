/* 【模块职责】验证 0xBE87 与 0xFA1F 整格出售（单件装备、非限时整堆、未过期限时整堆）、部分出售、回购恢复及跨表重复 UID 托管拦截。
 * 【上游入口与下游输出】在隔离 SQLite 库中驱动 TownShopSync、P12TownConvenienceService 与 BuyBackService，核对跨表托管计数与复式账本守恒。
 * 【线程模型与不变量】单线程隔离库顺序执行；整格出售后背包为 0 且跨表托管唯一归属本次回购票据，冲突必拒并完整回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 StockIdentity 或 TownStackSaleJournal 后必须复跑本回归。
 */

package org.jfzr.economy.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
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
import org.jfzr.util.SlotKey;

public final class TownFullStackBuyBackCustodyRegression {
  private static final String VENDOR = "Ep01VillageMerchant_CustodyTest";
  private static final long OWNER = 1L;
  private static final long START_GOLD = 200_000L;
  private static final String FUTURE_EXPIRE = "2099-01-01 00:00:00";
  private static final String TX_COUNT = "SELECT count(*) FROM economy_ledger_tx";
  private static final String JOURNAL_COUNT = "SELECT count(*) FROM economy_double_entry_journal";

  private int checks;

  private TownFullStackBuyBackCustodyRegression() {}

  public static void main(String[] args) throws Exception {
    var runner = new TownFullStackBuyBackCustodyRegression();
    Path dir = Files.createTempDirectory("town-buyback-custody-");
    Path res = dir.resolve("res");
    Files.createDirectories(res);
    String prevStockSync = System.getProperty("jfzr.p12.stockSync");
    System.setProperty("jfzr.p12.stockSync", "true");
    try (var db = new Database(dir.resolve("fixture.db").toString(), SoloBalance.from(new Properties()))) {
      runner.setup(db, res);
      try (var obs = db.open()) {
        long wallet = START_GOLD;
        wallet = runner.case1SingleEquipment0xBE87(db, obs, wallet);
        wallet = runner.case2NonTimedFullStack0xBE87(db, obs, wallet);
        wallet = runner.case3TimedFullStack0xBE87(db, obs, wallet);
        wallet = runner.case4PartialStack0xBE87(db, obs, wallet);
        wallet = runner.case5BatchFullAndPartial0xFA1F(db, obs, wallet);
        runner.case6DuplicateCustodyRejectedAndRolledBack(db, obs, wallet);
        runner.audit(obs, wallet);
        System.out.printf(
            "PASS TownFullStackBuyBackCustodyRegression checks=%d txRows=%d journalRows=%d wallet=%d%n",
            runner.checks,
            scalar(obs, TX_COUNT),
            scalar(obs, JOURNAL_COUNT),
            wallet);
      }
    } finally {
      if (prevStockSync == null) {
        System.clearProperty("jfzr.p12.stockSync");
      } else {
        System.setProperty("jfzr.p12.stockSync", prevStockSync);
      }
    }
  }

  private void setup(Database db, Path resourceDir) throws Exception {
    db.applySchema();
    EquipmentMigration.apply(db, resourceDir.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resourceDir.toString()));
    try (var conn = db.open();
        var sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'custody-test','')");
      sql.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
              + " VALUES(1,1,0,'CustodySeller',1,70," + START_GOLD + ",0)");
      sql.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT)");
      sql.execute("INSERT INTO ClassInfo(row_id,ClassType,Id) VALUES(1,'1','F_WARRIOR')");
      sql.execute("CREATE TABLE ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
      sql.execute("INSERT INTO ShopInfo(row_id,IsCanonical) VALUES(1,1)");
      sql.execute(
          "CREATE TABLE FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
      sql.execute(
          "INSERT INTO FixedNpcInfo(row_id,Id,Shop_table,Shop_row_id) VALUES(1,'"
              + VENDOR + "','ShopInfo',1)");
      sql.execute(
          """
          CREATE TABLE ItemInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT,
            Grade TEXT DEFAULT 'MIDDLE', ItemLevel INTEGER DEFAULT 50,
            MaxStackCount INTEGER DEFAULT 999, MaxPossessionLimit INTEGER DEFAULT 9999,
            SellPrice INTEGER, PriceCategory TEXT, CanSellTotheShop TEXT DEFAULT 'true',
            EquipInfo_MaxDurability REAL DEFAULT 100.0, EquipInfo_EquipPart TEXT,
            src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT,
            EquipInfo_BaseStatusId TEXT
          )
          """);
      sql.execute(
          """
          INSERT INTO ItemInfo(row_id,Id,InventoryTab,Grade,MaxStackCount,MaxPossessionLimit,SellPrice) VALUES
            (1,'Mat_NonTimed_01','MATERIAL_TAB','MIDDLE',999,9999,120),
            (2,'Eq_SingleBlade_01','EQUIPMENT_TAB','LEGENDARY',1,9999,750),
            (3,'Mat_Timed_01','MATERIAL_TAB','RARE',999,9999,150)
          """);
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
      sql.execute(
          """
          INSERT INTO inventory_tab_map(code,tab_value,scope) VALUES
            ('EQUIPMENT_TAB',0,'ROLE'),('MATERIAL_TAB',3,'ROLE')
          """);
      sql.execute(
          """
          CREATE TABLE IF NOT EXISTS character_inventory_expansion(
            character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)
          """);
      sql.execute(
          """
          CREATE TABLE InventoryExtendLevelInfo(
            ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)
          """);
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 64, 0, 'GeneralInfo_CN.xml')");

      // External active custody tables for conflict tests.
      sql.execute("CREATE TABLE IF NOT EXISTS economy_auction_escrow(oid INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL)");
      sql.execute("CREATE TABLE IF NOT EXISTS auction_listings(listing_id INTEGER PRIMARY KEY, status TEXT NOT NULL, item_uid INTEGER NOT NULL)");
      sql.execute("CREATE TABLE IF NOT EXISTS mail_attachments(attach_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
      sql.execute("CREATE TABLE IF NOT EXISTS trade_escrow_items(escrow_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
      sql.execute("CREATE TABLE IF NOT EXISTS p14_salvage_recovery(ticket INTEGER PRIMARY KEY, item_serial INTEGER NOT NULL, item_serial_hi INTEGER)");
    }
  }

  private long case1SingleEquipment0xBE87(Database db, Connection obs, long wallet) throws Exception {
    long uid = 0x00000002_00001001L;
    insertBag(obs, 101L, 0, 0, uid, 2, 1, null);
    long afterSell = TownShopSync.sell(db, OWNER, VENDOR, 0, 0, 1);
    check(afterSell == wallet + 750L, "case1 0xBE87 single equip wallet");
    long ticket = latestTicket(obs);
    check(scalar(obs, "SELECT count(*) FROM character_inventory WHERE id=101") == 0, "case1 bag cleared");
    check(StockIdentity.countActiveCustody(obs, uid) == 1, "case1 active custody == 1 in buyback");
    StockIdentity.assertSoldToBuyBack(obs, OWNER, uid, "Eq_SingleBlade_01", ticket);
    checks++;
    check(txId(obs, "town-full:sell:" + ticket + ":" + OWNER + ":" + VENDOR, 0xBE87) > 0, "case1 sell tx");

    var restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
    check(restored.wallet() == wallet, "case1 restore wallet");
    check(StockIdentity.owned(obs, OWNER, restored.instance()) == uid, "case1 restore preserved UID");
    check(StockIdentity.countActiveCustody(obs, uid) == 1, "case1 active custody == 1 in bag");
    return restored.wallet();
  }

  private long case2NonTimedFullStack0xBE87(Database db, Connection obs, long wallet) throws Exception {
    long uid = 0x00000002_00001002L;
    insertBag(obs, 102L, 3, 1, uid, 1, 5, null);
    long afterSell = TownShopSync.sell(db, OWNER, VENDOR, 3, 1, 5);
    check(afterSell == wallet + 600L, "case2 0xBE87 full material wallet");
    long ticket = latestTicket(obs);
    check(scalar(obs, "SELECT count(*) FROM character_inventory WHERE id=102") == 0, "case2 bag cleared");
    check(StockIdentity.countActiveCustody(obs, uid) == 1, "case2 active custody == 1");
    StockIdentity.assertSoldToBuyBack(obs, OWNER, uid, "Mat_NonTimed_01", ticket);
    checks++;
    check(txId(obs, "town-full:sell:" + ticket + ":" + OWNER + ":" + VENDOR, 0xBE87) > 0, "case2 sell tx");

    var restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
    check(restored.wallet() == wallet, "case2 restore wallet");
    check(StockIdentity.owned(obs, OWNER, restored.instance()) == uid, "case2 restore preserved UID");
    check(
        scalar(obs, "SELECT stack_count FROM character_inventory WHERE id=?", restored.instance()) == 5,
        "case2 restore stack_count == 5");
    return restored.wallet();
  }

  private long case3TimedFullStack0xBE87(Database db, Connection obs, long wallet) throws Exception {
    long uid = 0x00000002_00001003L;
    insertBag(obs, 103L, 3, 2, uid, 3, 4, FUTURE_EXPIRE);
    long afterSell = TownShopSync.sell(db, OWNER, VENDOR, 3, 2, 4);
    check(afterSell == wallet + 600L, "case3 0xBE87 timed full stack wallet");
    long ticket = latestTicket(obs);
    check(scalar(obs, "SELECT count(*) FROM character_inventory WHERE id=103") == 0, "case3 bag cleared");
    check(StockIdentity.countActiveCustody(obs, uid) == 1, "case3 active custody == 1");
    StockIdentity.assertSoldToBuyBack(obs, OWNER, uid, "Mat_Timed_01", ticket);
    checks++;

    var restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
    check(restored.wallet() == wallet, "case3 restore wallet");
    check(StockIdentity.owned(obs, OWNER, restored.instance()) == uid, "case3 restore preserved UID");
    check(
        scalar(obs, "SELECT stack_count FROM character_inventory WHERE id=?", restored.instance()) == 4,
        "case3 restore stack_count == 4");
    return restored.wallet();
  }

  private long case4PartialStack0xBE87(Database db, Connection obs, long wallet) throws Exception {
    long uid = 0x00000002_00001004L;
    insertBag(obs, 104L, 3, 3, uid, 1, 5, null);
    long afterSell = TownShopSync.sell(db, OWNER, VENDOR, 3, 3, 2);
    check(afterSell == wallet + 240L, "case4 0xBE87 partial stack wallet");
    long ticket = latestTicket(obs);
    check(scalar(obs, "SELECT stack_count FROM character_inventory WHERE id=104") == 3, "case4 remaining == 3");
    check(scalar(obs, "SELECT was_full FROM track2_merchant_sale WHERE id=?", ticket) == 0, "case4 was_full == 0");
    check(StockIdentity.countActiveCustody(obs, uid) == 1, "case4 active custody == 1 in bag");
    check(txId(obs, "town-partial:sell:" + ticket + ":" + OWNER + ":" + VENDOR, 0xBE87) > 0, "case4 partial tx");

    var restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
    check(restored.wallet() == wallet, "case4 restore wallet");
    long restoredUid = StockIdentity.owned(obs, OWNER, restored.instance());
    check(restoredUid != 0 && restoredUid != uid, "case4 partial restore allocated new UID");
    return restored.wallet();
  }

  private long case5BatchFullAndPartial0xFA1F(Database db, Connection obs, long wallet) throws Exception {
    check(P12StockSaveBridge.isEnabled(), "case5 stockSync enabled");
    long eqUid = 0x00000003_00002001L;
    long matUid = 0x00000003_00002002L;
    long timedUid = 0x00000003_00002003L;
    long partialUid = 0x00000003_00002004L;
    insertBag(obs, 201L, 0, 10, eqUid, 2, 1, null);
    insertBag(obs, 202L, 3, 11, matUid, 1, 5, null);
    insertBag(obs, 203L, 3, 12, timedUid, 3, 3, FUTURE_EXPIRE);
    insertBag(obs, 204L, 3, 13, partialUid, 1, 5, null);

    var stateDao = new P12WaveStateDao(db);
    var reqs =
        List.of(
            new P12StockSaveBridge.SellItemRequest(0, 10, 1),
            new P12StockSaveBridge.SellItemRequest(3, 11, 5),
            new P12StockSaveBridge.SellItemRequest(3, 12, 3),
            new P12StockSaveBridge.SellItemRequest(3, 13, 2));
    var result =
        P12TownConvenienceService.sellInventoryItemsAtomic(stateDao, (int) OWNER, reqs, VENDOR, true);
    long expectedGold = 750L + 600L + 450L + 240L;
    check(result.outcome() == P12StockSaveBridge.Outcome.COMMITTED, "case5 0xFA1F committed");
    check(result.primaryId() == expectedGold, "case5 0xFA1F goldDelta");
    check(result.secondaryValue() == wallet + expectedGold, "case5 0xFA1F goldAfter");
    check(scalar(obs, "SELECT count(*) FROM character_inventory WHERE id IN (201,202,203)") == 0,
        "case5 0xFA1F full slots removed");
    check(scalar(obs, "SELECT stack_count FROM character_inventory WHERE id=204") == 3,
        "case5 0xFA1F partial slot remaining == 3");
    check(StockIdentity.countActiveCustody(obs, eqUid) == 1, "case5 eqUid custody == 1");
    check(StockIdentity.countActiveCustody(obs, matUid) == 1, "case5 matUid custody == 1");
    check(StockIdentity.countActiveCustody(obs, timedUid) == 1, "case5 timedUid custody == 1");
    check(StockIdentity.countActiveCustody(obs, partialUid) == 1, "case5 partialUid custody == 1");
    check(
        scalar(obs, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=0xFA1F AND request_key LIKE 'town-full:sell:%'")
            == 3,
        "case5 3 full 0xFA1F sell txs");
    check(
        scalar(obs, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=0xFA1F AND request_key LIKE 'town-partial:sell:%'")
            == 1,
        "case5 1 partial 0xFA1F sell tx");

    var buyBack = new BuyBackService(db);
    var offers = buyBack.list(OWNER, VENDOR);
    check(offers.size() == 4, "case5 4 buyback offers");
    long currentWallet = result.secondaryValue();
    for (var offer : offers) {
      var restored = buyBack.restore(OWNER, VENDOR, offer.ticket());
      currentWallet = restored.wallet();
    }
    check(currentWallet == wallet, "case5 wallet restored to baseline after 4 buybacks");
    check(buyBack.list(OWNER, VENDOR).isEmpty(), "case5 buyback list empty after restore");
    return currentWallet;
  }

  private void case6DuplicateCustodyRejectedAndRolledBack(Database db, Connection obs, long wallet)
      throws Exception {
    long mailDupUid = 0x00000004_00003001L;
    long auctionDupUid = 0x00000004_00003002L;
    long buybackDupUid = 0x00000004_00003003L;
    insertBag(obs, 301L, 0, 20, mailDupUid, 2, 1, null);
    insertBag(obs, 302L, 3, 21, auctionDupUid, 1, 5, null);
    insertBag(obs, 303L, 0, 22, buybackDupUid, 2, 1, null);

    UnifiedGameLedgerRepository.update(
        obs, "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES(1, 'HELD', ?)", mailDupUid);
    UnifiedGameLedgerRepository.update(
        obs, "INSERT INTO auction_listings(listing_id, status, item_uid) VALUES(1, 'ACTIVE', ?)", auctionDupUid);
    UnifiedGameLedgerRepository.update(
        obs,
        """
        INSERT INTO track2_merchant_sale(
          owner,vendor,sold_for,original_instance,was_full,original_tab,original_slot,
          item_id,item_row_id,serial_lo,serial_hi,grade,durability,enhance_level,amount,misses)
        VALUES(?,?,750,999,1,0,22,'Eq_SingleBlade_01',2,?,?,'LEGENDARY',100.0,0,1,0)
        """,
        OWNER,
        VENDOR,
        buybackDupUid & 0xffffffffL,
        buybackDupUid >>> 32);

    long txBefore = scalar(obs, TX_COUNT);
    long journalBefore = scalar(obs, JOURNAL_COUNT);
    long salesBefore = scalar(obs, "SELECT count(*) FROM track2_merchant_sale");

    // 0xBE87 must reject all 3 duplicate custody items and roll back completely.
    expectRejected(() -> TownShopSync.sell(db, OWNER, VENDOR, 0, 20, 1), "0xBE87 mail dup rejected");
    expectRejected(() -> TownShopSync.sell(db, OWNER, VENDOR, 3, 21, 5), "0xBE87 auction dup rejected");
    expectRejected(() -> TownShopSync.sell(db, OWNER, VENDOR, 0, 22, 1), "0xBE87 buyback dup rejected");

    // 0xFA1F must reject all 3 duplicate custody items and roll back completely.
    var stateDao = new P12WaveStateDao(db);
    var rMail =
        P12TownConvenienceService.sellInventoryItemsAtomic(
            stateDao, (int) OWNER, List.of(new P12StockSaveBridge.SellItemRequest(0, 20, 1)), VENDOR, true);
    check(rMail.outcome() == P12StockSaveBridge.Outcome.REJECTED, "0xFA1F mail dup rejected");
    var rAuction =
        P12TownConvenienceService.sellInventoryItemsAtomic(
            stateDao, (int) OWNER, List.of(new P12StockSaveBridge.SellItemRequest(3, 21, 5)), VENDOR, true);
    check(rAuction.outcome() == P12StockSaveBridge.Outcome.REJECTED, "0xFA1F auction dup rejected");
    var rBuyback =
        P12TownConvenienceService.sellInventoryItemsAtomic(
            stateDao, (int) OWNER, List.of(new P12StockSaveBridge.SellItemRequest(0, 22, 1)), VENDOR, true);
    check(rBuyback.outcome() == P12StockSaveBridge.Outcome.REJECTED, "0xFA1F buyback dup rejected");

    check(scalar(obs, "SELECT gold FROM game_character WHERE id=?", OWNER) == wallet, "dup reject kept wallet");
    check(scalar(obs, "SELECT count(*) FROM character_inventory WHERE id IN (301,302,303)") == 3,
        "dup reject kept all 3 bag rows");
    check(scalar(obs, "SELECT count(*) FROM track2_merchant_sale") == salesBefore,
        "dup reject wrote no new buyback rows");
    check(scalar(obs, TX_COUNT) == txBefore && scalar(obs, JOURNAL_COUNT) == journalBefore,
        "dup reject wrote no ledger rows");
  }

  private void audit(Connection obs, long wallet) throws SQLException {
    check(
        scalar(
                obs,
                """
                SELECT count(*) FROM (
                  SELECT tx_id,pair_no FROM economy_double_entry_journal GROUP BY tx_id,pair_no
                  HAVING count(*)<>2 OR sum(delta_amount)<>0 OR count(DISTINCT asset_type)<>1
                    OR count(DISTINCT item_uid)<>1 OR count(DISTINCT source_account)<>1
                    OR count(DISTINCT sink_account)<>1 OR sum(side)<>0
                )
                """)
            == 0,
        "all journal pairs balanced");
    check(scalar(obs, "SELECT count(*) FROM pragma_foreign_key_check") == 0, "foreign keys clean");
    StockIdentity.assertWallet(obs, OWNER, wallet, 0L);
  }

  private void insertBag(
      Connection obs, long id, int tab, int slot, long uid, int rowId, int qty, String expireTime)
      throws SQLException {
    UnifiedGameLedgerRepository.update(
        obs,
        """
        INSERT INTO character_inventory(
          id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab,expire_time)
        SELECT ?,?,?,?,?,?,Id,row_id,Grade,100.0,?,0,0,?,? FROM ItemInfo WHERE row_id=?
        """,
        id,
        OWNER,
        SlotKey.of(slot),
        slot,
        uid & 0xffffffffL,
        uid >>> 32,
        qty,
        tab,
        expireTime,
        rowId);
  }

  private static long latestTicket(Connection obs) throws SQLException {
    return scalar(obs, "SELECT max(id) FROM track2_merchant_sale WHERE owner=?", OWNER);
  }

  private static long txId(Connection obs, String key, int opcode) throws SQLException {
    return scalar(
        obs,
        "SELECT coalesce((SELECT tx_id FROM economy_ledger_tx WHERE request_key=? AND reason_opcode=?),0)",
        key,
        opcode);
  }

  private static long scalar(Connection obs, String sql, Object... params) throws SQLException {
    return UnifiedGameLedgerRepository.scalar(obs, sql, params);
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private void expectRejected(ThrowingAction action, String detail) throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      checks++;
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + detail);
  }

  private void check(boolean ok, String detail) {
    if (!ok) {
      throw new AssertionError(detail);
    }
    checks++;
  }
}
