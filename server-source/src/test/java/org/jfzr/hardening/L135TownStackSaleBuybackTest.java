/* 【模块职责】验证 TownStackSaleJournal 对 0xFA1F 批量出售的回查回购闭环与 capture 非法入参严校。
 * 【上游入口与下游输出】创建隔离 SQLite 夹具，驱动 P12TownConvenienceService、TownStackSaleJournal 与 BuyBackService 并核对双录账本。
 * 【线程模型与不变量】单线程隔离库执行；批量出售回购后商店与玩家总账偏差为 0，非法 units/unitGold 立即抛 IllegalArgumentException。
 * 【安全修改指南】编译并运行 org.jfzr.hardening.L135TownStackSaleBuybackTest 与 TownFullStackSaleRegression。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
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
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.TownStackSaleJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12StockSaveBridge.Outcome;
import org.jfzr.feature.P12StockSaveBridge.SellItemRequest;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.util.SlotKey;

public final class L135TownStackSaleBuybackTest {
  private static final String LEGACY_FALLBACK_FLAG = "jfzr.ledger.legacyFallback";
  private static final String VENDOR = "Ep01VillageMerchant_L135";
  private static final long OWNER = 1L;
  private static final long START_GOLD = 100_000L;

  private int checks;

  private L135TownStackSaleBuybackTest() {}

  public static void main(String[] args) throws Exception {
    var runner = new L135TownStackSaleBuybackTest();
    Path dir = Files.createTempDirectory("l135-town-stack-sale-");
    Path res = dir.resolve("res");
    Files.createDirectories(res);
    SoloBalance solo = SoloBalance.from(new Properties());
    try (var db = new Database(dir.resolve("fixture.db").toString(), solo)) {
      runner.setup(db, res);
      try (var obs = db.open()) {
        runner.case1BatchSellMultiItemBuyback(db, obs);
        runner.case2BatchSellPartialStackBuyback(db, obs);
        runner.case3BatchSellInsufficientGoldRejected(db, obs);
        runner.case4CaptureValidationAndFeatureSwitch(db, obs);
        runner.case5LegacyUnjournaledTicketReturnsNull(db, obs);
        runner.case6AssertStackCustodyGuard(obs);
        runner.auditBalancedAndForeignKeys(obs);
        System.out.printf(
            "PASS L135TownStackSaleBuybackTest assertions=%d wallet=%d%n",
            runner.checks,
            scalar(obs, "SELECT gold FROM game_character WHERE id=?", OWNER));
      }
    } finally {
      System.clearProperty(LEGACY_FALLBACK_FLAG);
    }
  }

  private void setup(Database db, Path resourceDir) throws Exception {
    db.applySchema();
    EquipmentMigration.apply(db, resourceDir.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resourceDir.toString()));
    try (var conn = db.open();
        var sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l135-test','')");
      sql.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
              + " VALUES(1,1,0,'BatchSeller',1,70," + START_GOLD + ",0)");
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
          INSERT INTO ItemInfo(row_id,Id,InventoryTab,Grade,MaxStackCount,SellPrice) VALUES
            (1,'Mat_L135_Stack','MATERIAL_TAB','MIDDLE',999,120),
            (2,'Eq_L135_Blade','EQUIPMENT_TAB','LEGENDARY',1,750)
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
      sql.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES(1, 64, 0, 'GeneralInfo_CN.xml')");
    }
  }

  private void case1BatchSellMultiItemBuyback(Database db, Connection obs) throws Exception {
    long matUid = 7101L;
    long eqUid = 7102L;
    insertBag(obs, 301L, 3, 0, matUid, 1, 5);
    insertBag(obs, 302L, 0, 0, eqUid, 2, 1);

    var stateDao = new P12WaveStateDao(db);
    var res = P12TownConvenienceService.sellInventoryItemsAtomic(
        stateDao,
        (int) OWNER,
        List.of(new SellItemRequest(3, 0, 5), new SellItemRequest(0, 0, 1)),
        VENDOR,
        true);
    check(res.outcome() == Outcome.COMMITTED, "case1 0xFA1F batch sell committed");
    check(res.primaryId() == 1350L, "case1 batch sell total gold 600+750=1350");
    check(
        scalar(obs, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=0xFA1F")
            == 2,
        "case1 0xFA1F tracked batch sell recorded 2 per-ticket txs");

    var buyBack = new BuyBackService(db);
    List<BuyBackService.Offer> offers = buyBack.list(OWNER, VENDOR);
    check(offers.size() == 2, "case1 two buyback tickets created");
    BuyBackService.Offer matOffer = offers.stream().filter(o -> "Mat_L135_Stack".equals(o.item())).findFirst().orElseThrow();
    BuyBackService.Offer eqOffer = offers.stream().filter(o -> "Eq_L135_Blade".equals(o.item())).findFirst().orElseThrow();

    var matLot = new TownStackSaleJournal.Lot(OWNER, VENDOR, matOffer.ticket(), matUid, "Mat_L135_Stack", 5, 600L, true);
    var eqLot = new TownStackSaleJournal.Lot(OWNER, VENDOR, eqOffer.ticket(), eqUid, "Eq_L135_Blade", 1, 750L, true);
    check(TownStackSaleJournal.tracked(obs, db, matLot) != null, "case1 tracked finds material batch lot");
    check(TownStackSaleJournal.tracked(obs, db, eqLot) != null, "case1 tracked finds equipment batch lot");

    buyBack.restore(OWNER, VENDOR, matOffer.ticket());
    buyBack.restore(OWNER, VENDOR, eqOffer.ticket());

    check(
        scalar(obs, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=0xBF00") == 2,
        "case1 both buybacks wrote 0xBF00 txs");
    assertShopAndPlayerZeroDeviation(obs, START_GOLD);
  }

  private void case2BatchSellPartialStackBuyback(Database db, Connection obs) throws Exception {
    long matUid = 7201L;
    insertBag(obs, 303L, 3, 1, matUid, 1, 5);

    var stateDao = new P12WaveStateDao(db);
    var res = P12TownConvenienceService.sellInventoryItemsAtomic(
        stateDao, (int) OWNER, List.of(new SellItemRequest(3, 1, 2)), VENDOR, true);
    check(res.outcome() == Outcome.COMMITTED, "case2 partial 0xFA1F sell committed");

    var buyBack = new BuyBackService(db);
    BuyBackService.Offer offer = buyBack.list(OWNER, VENDOR).get(0);
    var lot = new TownStackSaleJournal.Lot(OWNER, VENDOR, offer.ticket(), matUid, "Mat_L135_Stack", 2, 240L, false);
    check(TownStackSaleJournal.tracked(obs, db, lot) != null, "case2 tracked finds partial batch lot");

    var restored = buyBack.restore(OWNER, VENDOR, offer.ticket());
    check(restored.wallet() == START_GOLD, "case2 partial buyback restored wallet");
    long restoredUid = StockIdentity.owned(obs, OWNER, restored.instance());
    check(restoredUid != 0 && restoredUid != matUid, "case2 partial buyback allocated fresh UID");
    check(
        scalar(
                obs,
                "SELECT count(*) FROM economy_ledger_tx WHERE request_key=? AND reason_opcode=0xBF00",
                "town-partial:restore:" + offer.ticket() + ":" + OWNER + ":" + VENDOR)
            == 1,
        "case2 partial buyback wrote town-partial:restore 0xBF00 tx");
    assertShopAndPlayerZeroDeviation(obs, START_GOLD);
  }

  private void case3BatchSellInsufficientGoldRejected(Database db, Connection obs) throws Exception {
    long badUid = 7301L;
    try (var txConn = db.open()) {
      txConn.setAutoCommit(false);
      try {
        var journal = new UnifiedGameLedgerRepository(txConn, 0xFA1F, null);
        journal.consume(OWNER, "shop", UnifiedGameLedgerRepository.item("Mat_L135_Stack"), badUid, 3, 0);
        journal.grant(OWNER, "shop", "GOLD", 0, 100L, START_GOLD + 100L);
        txConn.commit();
      } catch (Exception ex) {
        txConn.rollback();
        throw ex;
      }
    }
    var badLot = new TownStackSaleJournal.Lot(OWNER, VENDOR, 9991L, badUid, "Mat_L135_Stack", 3, 360L, true);
    boolean threw = false;
    try {
      TownStackSaleJournal.tracked(obs, db, badLot);
    } catch (SQLException expected) {
      threw = true;
    }
    check(threw, "case3 insufficient GOLD in 0xFA1F tx rejected with SQLException");
  }

  private void case4CaptureValidationAndFeatureSwitch(Database db, Connection obs) throws Exception {
    insertBag(obs, 404L, 3, 2, 7401L, 1, 5);
    System.clearProperty(LEGACY_FALLBACK_FLAG);

    assertCaptureIllegalArg(obs, db, 404L, 5, 0, 120L, "case4 units=0 throws");
    assertCaptureIllegalArg(obs, db, 404L, 5, -2, 120L, "case4 units<0 throws");
    assertCaptureIllegalArg(obs, db, 404L, 5, 6, 120L, "case4 units>count throws");
    assertCaptureIllegalArg(obs, db, 404L, 5, 2, -1L, "case4 unitGold<0 throws");

    System.setProperty(LEGACY_FALLBACK_FLAG, "true");
    try {
      check(
          TownStackSaleJournal.capture(obs, db, OWNER, 404L, 5, 0, 120L) == null,
          "case4 legacyFallback=true returns null before argument check");
    } finally {
      System.clearProperty(LEGACY_FALLBACK_FLAG);
    }
  }

  private void case5LegacyUnjournaledTicketReturnsNull(Database db, Connection obs) throws Exception {
    var legacyLot = new TownStackSaleJournal.Lot(OWNER, VENDOR, 8888L, 7501L, "Mat_L135_Stack", 2, 240L, true);
    check(TownStackSaleJournal.tracked(obs, db, legacyLot) == null, "case5 unjournaled ticket returns null");
  }

  private void case6AssertStackCustodyGuard(Connection obs) throws Exception {
    long dupUid = 7601L;
    insertBag(obs, 406L, 3, 3, dupUid, 1, 5);
    update(
        obs,
        """
        INSERT INTO track2_merchant_sale(
          owner,vendor,sold_for,original_instance,was_full,original_tab,original_slot,
          item_id,item_row_id,serial_lo,serial_hi,grade,durability,enhance_level,amount,misses)
        VALUES(?,?,600,406,1,3,3,'Mat_L135_Stack',1,?,?,'MIDDLE',100.0,0,5,0)
        """,
        OWNER,
        VENDOR,
        dupUid & 0xffffffffL,
        dupUid >>> 32);
    assertRejected(
        () -> StockIdentity.assertStack(obs, OWNER, dupUid, "Mat_L135_Stack", 0, 1),
        "case6 lingering bag row + was_full=1 ticket (custody=2) must reject assertStack(..., 0, 1)");
    assertRejected(
        () -> StockIdentity.assertStack(obs, OWNER, dupUid, "Mat_L135_Stack", 0, -1),
        "case6 negative expectedCustody must reject");
    assertRejected(
        () -> StockIdentity.assertStack(obs, OWNER, dupUid, "Mat_L135_Stack", 5, 0),
        "case6 remaining>0 with expectedCustody=0 must reject");
    update(obs, "DELETE FROM character_inventory WHERE id=?", 406L);
    StockIdentity.assertStack(obs, OWNER, dupUid, "Mat_L135_Stack", 0, 1);
    checks++;
    assertRejected(
        () -> StockIdentity.assertStack(obs, OWNER, dupUid, "Mat_L135_Stack", 0),
        "case6 default 5-arg assertStack(..., 0) still rejects when was_full=1 ticket exists");
    update(obs, "DELETE FROM track2_merchant_sale WHERE owner=? AND original_instance=?", OWNER, 406L);
  }

  private void assertRejected(SqlAction action, String label) throws SQLException {
    boolean threw = false;
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      threw = true;
    }
    check(threw, label);
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws SQLException;
  }

  private void assertCaptureIllegalArg(
      Connection obs, Database db, long row, int count, int units, long unitGold, String label)
      throws SQLException {
    boolean threw = false;
    try {
      TownStackSaleJournal.capture(obs, db, OWNER, row, count, units, unitGold);
    } catch (IllegalArgumentException expected) {
      threw = true;
    }
    check(threw, label);
  }

  private void assertShopAndPlayerZeroDeviation(Connection obs, long expectedWallet) throws SQLException {
    long actualWallet = scalar(obs, "SELECT gold FROM game_character WHERE id=?", OWNER);
    check(actualWallet == expectedWallet, "player wallet equals expected gold");
    StockIdentity.assertWallet(obs, OWNER, expectedWallet, 0L);

    long shopGoldNet = scalar(
        obs,
        """
        SELECT coalesce(sum(
          CASE
            WHEN sink_account='system:shop' AND side=1 THEN delta_amount
            WHEN source_account='system:shop' AND side=-1 THEN delta_amount
            ELSE 0
          END
        ), 0)
        FROM economy_double_entry_journal
        WHERE asset_type='GOLD'
        """);
    check(shopGoldNet == 0L, "system:shop net GOLD deviation is 0");

    long shopItemNet = scalar(
        obs,
        """
        SELECT coalesce(sum(
          CASE
            WHEN sink_account='system:shop' AND side=1 THEN delta_amount
            WHEN source_account='system:shop' AND side=-1 THEN delta_amount
            ELSE 0
          END
        ), 0)
        FROM economy_double_entry_journal
        WHERE asset_type LIKE 'ITEM:%'
        """);
    check(shopItemNet == 0L, "system:shop net ITEM deviation is 0");
  }

  private void auditBalancedAndForeignKeys(Connection obs) throws SQLException {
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
        "all double-entry journal pairs balanced");
    check(scalar(obs, "SELECT count(*) FROM pragma_foreign_key_check") == 0, "foreign keys clean");
  }

  private void insertBag(Connection obs, long id, int tab, int slot, long uid, int rowId, int qty)
      throws SQLException {
    update(
        obs,
        """
        INSERT INTO character_inventory(
          id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
        SELECT ?,?,?,?,?,?,Id,row_id,Grade,100.0,?,0,0,? FROM ItemInfo WHERE row_id=?
        """,
        id,
        OWNER,
        SlotKey.of(slot),
        slot,
        uid & 0xffffffffL,
        uid >>> 32,
        qty,
        tab,
        rowId);
  }

  private static int update(Connection conn, String sql, Object... params) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        stmt.setObject(i + 1, params[i]);
      }
      return stmt.executeUpdate();
    }
  }

  private static long scalar(Connection conn, String sql, Object... params) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        stmt.setObject(i + 1, params[i]);
      }
      try (var rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Expected scalar result");
        }
        return rows.getLong(1);
      }
    }
  }

  private void check(boolean ok, String detail) {
    if (!ok) {
      throw new AssertionError(detail);
    }
    checks++;
  }
}
