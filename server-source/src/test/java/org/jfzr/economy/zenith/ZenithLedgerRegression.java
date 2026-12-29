/* 【模块职责】验证真实交易、拍卖、点券和出售入口能提交且能在末端失败时完整还原。
 * 【上游入口与下游输出】从 LedgerFixture 新库发 P12/P9 二进制请求，独立读取主角色、库存、托管与复式账。
 * 【线程模型与不变量】并发买家只有一人获胜；负对照故意拒绝最后一条写入，不以回包成功代替业务核对。
 * 【安全修改指南（供人类与轻量 AI 阅读）】使用 tools/zenith_ledger_verify.py；只允许临时合成库存。
 */

package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.LedgerFixture.ints;
import static org.jfzr.economy.zenith.LedgerFixture.sale;

import java.nio.file.Files;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.MailService;
import org.jfzr.economy.MailService.AttachmentSpec;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

public final class ZenithLedgerRegression {
  private static final String JOURNAL = "SELECT count(*) FROM economy_double_entry_journal";

  private ZenithLedgerRegression() {}

  public static void main(String[] args) throws Exception {
    try (var fx = new LedgerFixture()) {
      if (args.length == 2 && "--ordinary-stock-grants".equals(args[0])) {
        inventoryGrant(fx, args[1]);
        System.out.println("PASS stock-grant " + args[1] + " checks=" + fx.checks());
        return;
      }
      if (args.length == 1 && "--ordinary-auction".equals(args[0])) {
        ordinarySingleListing(fx);
        System.out.println("PASS ordinary market router and SQLite checks=" + fx.checks());
        return;
      }
      fx.check(P12StockSaveBridge.isEnabled(), "stock bridge disabled by default");
      firstRollback(fx);
      trade(fx);
      fallbackTradabilityAndDiaLedger(fx);
      cash(fx);
      concurrentBuy(fx);
      saleAndFood(fx);
      auctions(fx);
      enhancement(fx);
      ordinaryMail(fx);
      immutable(fx);
      fx.audit();
      int exchangeChecks = cashExchangePartialExpiryAndAtomicity();
      int hardeningChecks = P12ShopHardeningRegression.verifyAll();
      System.out.printf("{\"assertions\":%d,\"journalRows\":%d,\"source\":\"isolated_p9_p12\"}%n",
          fx.checks() + exchangeChecks + hardeningChecks, fx.value(JOURNAL));
    }
  }

  private static void inventoryGrant(LedgerFixture fx, String scenario) throws Exception {
    var owner = new P12WaveStateDao(fx.db);
    if ("default-router".equals(scenario)) {
      fx.dispatch(fx.alice, org.jfzr.feature.P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, new byte[0]);
      fx.wallet(1, 999_750, 10_000);
      fx.dispatch(fx.alice, org.jfzr.feature.P12InventoryTransformService.OP_SHOP_ADOPT_PET, ints(47));
      fx.wallet(1, 999_250, 10_000);
      fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE character_id=1 AND equipped=0 AND tab=0 "
          + "AND item_id IN ('Jewel_Tier_1','P12_Pet_47')") == 2, "response did not match real inventory");
      fx.check(fx.value(JOURNAL + " WHERE reason_opcode=0xAFE6") == 4, "adopt pet double-entry ledger missing");
      fx.audit();
    } else if ("literal-separators".equals(scenario)) {
      long unrelated = fx.insert(1, 0, 9, 6041, 3, 1);
      fx.exec("UPDATE character_inventory SET item_id='JewelXTierYBadge' WHERE id=?", unrelated);
      var first = P12StockSaveBridge.upgradeJewelItemAtomic(owner, 1);
      fx.check(first.applied() && first.primaryId() != 6041, "non-jewel was overwritten by LIKE wildcards");
      var next = P12StockSaveBridge.upgradeJewelItemAtomic(owner, 1);
      fx.check(next.applied() && first.primaryId() == next.primaryId() && next.secondaryValue() == 2,
        "wrong real UID");
      fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE id=? AND item_id='JewelXTierYBadge' "
          + "AND enhance_level=0", unrelated) == 1, "unrelated record changed");
      fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE item_id='Jewel_Tier_2' AND tab=0 "
          + "AND enhance_level=1") == 1, "original grade progression changed");
      fx.wallet(1, 999_500, 10_000);
    } else if ("required-tab".equals(scenario)) {
      var item = P12StockSaveBridge.upgradeJewelItemAtomic(owner, 1);
      fx.check(item.applied() && fx.value("SELECT tab FROM character_inventory WHERE item_id='Jewel_Tier_1'") == 0,
          "primary tab without a schema default was not written");
      fx.wallet(1, 999_750, 10_000);
    } else if ("ignored-writes".equals(scenario)) {
      ignoredInventoryWrites(fx, owner);
    } else if ("disabled".equals(scenario)) {
      var item = P12StockSaveBridge.upgradeJewelItemAtomic(owner, 1);
      fx.check(item.outcome() == P12StockSaveBridge.Outcome.NOT_APPLICABLE, "explicit opt-out ignored");
      fx.wallet(1, 1_000_000, 10_000);
    } else {
      throw new IllegalArgumentException("Unknown stock-grant scenario " + scenario);
    }
    fx.wallet(2, 1_000_000, 10_000);
  }

  private static void ignoredInventoryWrites(LedgerFixture fx, P12WaveStateDao owner) throws Exception {
    long jewel = fx.insert(1, 0, 9, 6041, 3, 1);
    fx.exec("UPDATE character_inventory SET item_id='Jewel_Tier_1' WHERE id=?", jewel);
    fx.exec("CREATE TRIGGER hold_item BEFORE UPDATE OF enhance_level ON character_inventory "
        + "BEGIN SELECT RAISE(IGNORE); END");
    fx.check(P12StockSaveBridge.upgradeJewelItemAtomic(owner, 1).rejected(), "unapplied upgrade reported success");
    fx.wallet(1, 1_000_000, 10_000);
    fx.exec("DROP TRIGGER hold_item");
    fx.exec("CREATE TRIGGER hold_pet BEFORE INSERT ON character_inventory BEGIN SELECT RAISE(IGNORE); END");
    fx.check(P12StockSaveBridge.adoptPetFromShopAtomic(owner, 1, 47).rejected(),
        "unapplied grant reported success");
    fx.wallet(1, 1_000_000, 10_000);
    fx.exec("DROP TRIGGER hold_pet");
    fx.exec("CREATE TRIGGER hold_progress BEFORE INSERT ON p12_progression_state BEGIN SELECT RAISE(IGNORE); END");
    fx.check(P12StockSaveBridge.upgradeJewelItemAtomic(owner, 1).rejected(),
        "unapplied progression reported success");
    fx.wallet(1, 1_000_000, 10_000);
    fx.exec("DROP TRIGGER hold_progress");
    fx.check(P12StockSaveBridge.upgradeJewelItemAtomic(owner, 1).primaryId() == 6041,
        "retry did not preserve UID");
    fx.check(fx.value("SELECT level_value FROM p12_progression_state WHERE state_key='jewel_upgrade_count'") == 1,
        "rejected action changed the upgrade counter");
    fx.wallet(1, 999_750, 10_000);
  }

  private static void ordinarySingleListing(LedgerFixture fx) throws Exception {
    fx.insert(1, 0, 9, 6041, 3, 1);
    fx.check(fx.market(fx.marketA, 0x7373, "item", 0, 9, 1000L, 0, 1) == 0, "gear listed");
    long id = fx.value("SELECT listing_id FROM auction_listings WHERE item_uid=6041 AND status='ACTIVE'");
    long visible = -1_000_000_000L - id;
    fx.check(fx.market(fx.marketB, 0x3356, visible, 1) == 0, "visible single item bought");
    fx.wallet(1, 1_000_950, 10_000);
    fx.wallet(2, 999_000, 10_000);
    fx.check(fx.value("SELECT character_id FROM character_inventory WHERE item_serial=6041") == 2,
        "original gear moved exactly once");
    fx.check(fx.value("SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=?", id) == 50,
        "normal shop price and fee preserved");

    fx.check(fx.market(fx.marketB, 0x3356, visible, 1) != 0, "ordinary duplicate buy stays sold");
    fx.wallet(1, 1_000_950, 10_000);
    fx.wallet(2, 999_000, 10_000);

    fx.insert(1, 0, 10, 6042, 3, 1);
    fx.check(fx.market(fx.marketA, 0x7373, "item", 0, 10, 800L, 0, 1) == 0, "second gear listed");
    long second = fx.value("SELECT listing_id FROM auction_listings WHERE item_uid=6042");
    fx.check(fx.market(fx.marketA, 0x9E6C, -1_000_000_000L - second) == 0, "visible gear withdrawn");
    fx.check(fx.value("SELECT character_id FROM character_inventory WHERE item_serial=6042") == 1,
        "withdrawn gear restored");
    fx.insert(1, 3, 8, 6043, 1, 4);
    fx.check(fx.market(fx.marketA, 0x7373, "material", 3, 8, 75L, 0, 3) == 0,
        "old material listing remains active");
    long legacy = fx.value("SELECT oid FROM p9_trades WHERE qty=3");
    fx.check(fx.market(fx.marketB, 0x3356, -legacy, 2) == 0, "old partial material purchase");
    fx.check(fx.value("SELECT qty FROM p9_trades WHERE oid=?", legacy) == 1, "one unit stays listed");
    fx.check(fx.market(fx.marketA, 0x9E6C, -legacy) == 0, "final material unit withdrawn");
    fx.check(fx.value("SELECT count(*) FROM pragma_foreign_key_check") == 0, "clean foreign keys");
  }

  private static void firstRollback(LedgerFixture fx) throws Exception {
    try (var tx = new WriteTxn(fx.observer)) {
      var ledger = new UnifiedGameLedgerRepository(fx.observer, 0xFA1F, "rollback");
      ledger.grant(1, "shop", "GOLD", 0L, 100, 100);
      tx.rollback();
    }
    fx.check(!StockIdentity.table(fx.observer, "economy_double_entry_journal"), "first DDL rollback");
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try {
      fx.check(!P12StockSaveBridge.isEnabled(), "legacy switch");
      fx.check(!UnifiedGameLedgerRepository.enabled(), "ledger switch");
    } finally {
      System.clearProperty("jfzr.ledger.legacyFallback");
    }
  }

  private static void trade(LedgerFixture fx) throws Exception {
    for (int slot = 0; slot < 32; slot++) {
      fx.insert(1, 0, slot, (1L << 32) + slot + 1, 3, 1);
      fx.insert(2, 0, slot, (2L << 32) + slot + 1, 3, 1);
    }
    fx.insert(1, 1, 0, 901, 2, 5);
    fx.insert(2, 1, 0, 902, 2, 2);
    fx.dispatch(fx.alice, 0xFDC8, RoleListBuilder.wstr("LedgerBob"));
    fx.dispatch(fx.bob, 0xA631, ints(0));
    fx.dispatch(fx.alice, 0x7FAB, ints(0, 0, 31, 1));
    fx.dispatch(fx.bob, 0x7FAB, ints(0, 0, 31, 1));
    fx.dispatch(fx.alice, 0x7FAB, ints(1, 1, 0, 5));
    fx.dispatch(fx.bob, 0x7FAB, ints(1, 1, 0, 2));
    fx.dispatch(fx.alice, 0x410E, ints(90, 100));
    fx.dispatch(fx.bob, 0x410E, ints(40, 20));
    fx.dispatch(fx.alice, 0xD57C, ints());
    var before = P12SocialService.currentTrade(1);
    fx.check(fx.value("SELECT count(*) FROM p12_trade_escrow WHERE trade_id=? AND state='LOCKED' "
        + "AND dia_a=100 AND dia_b=20", before.tradeId()) == 1, "locked dia persisted");
    fx.check(fx.result(fx.alice, 0x5005, ints()) != 0, "same-party approval");
    fx.check(fx.result(fx.bob, 0x5005, ints()) == 0, "valid second approval");
    fx.check(fx.value("SELECT count(*) FROM p12_trade_escrow WHERE trade_id=? AND state='COMMITTED' "
        + "AND dia_a=20 AND dia_b=100", before.tradeId()) == 1, "committed dia persisted");
    fx.wallet(1, 999950, 9919);
    fx.wallet(2, 1000050, 10075);
    fx.check(fx.value("SELECT count(*) FROM character_inventory") == 66, "full inventories preserved");
    fx.check(fx.value("""
        SELECT count(*) FROM character_inventory
        WHERE tab=0 AND slot_index=31 AND character_id+item_serial_hi=3 AND item_serial=32
        """) == 2, "slot swap retained both high words");
    StockIdentity.assertStack(fx.observer, 2, 901, "Potion", 5);
    StockIdentity.assertStack(fx.observer, 1, 902, "Potion", 2);
    fx.check(fx.value("SELECT balance FROM economy_system_account WHERE account='system:trade_fee'") == 6,
        "both fee legs");
    fx.check(fx.value(JOURNAL + " WHERE reason_opcode=0x5005") == 26, "two wallets and four stacks");
    replay(fx, before);
  }

  private static void replay(LedgerFixture fx, P12SocialService.TradeEscrowState before) throws Exception {
    var dao = new P12WaveStateDao(fx.db, P12WaveRouter.batchEngineFor(fx.db));
    var after = new P12SocialService.TradeEscrowState(
        before.tradeId(), 1, 2, before.targetName(), 40, 20, 90, 100,
        before.itemsB(), before.itemsA(), "COMMITTED");
    var outcome = P12StockSaveBridge.commitBilateralTradeAtomic(dao, before, after,
        TradeJournal.ids(after.itemsA()), TradeJournal.ids(after.itemsB()));
    fx.check(outcome == P12StockSaveBridge.Outcome.REJECTED, "replay must reject");
    fx.wallet(1, 999950, 9919);
    fx.wallet(2, 1000050, 10075);
    fx.check(fx.value(JOURNAL) == 26, "no ledger drift");
  }

  private static void fallbackTradabilityAndDiaLedger(LedgerFixture fx) throws Exception {
    fx.exec("""
        INSERT INTO ItemInfo(row_id,Id,InventoryTab,BindType) VALUES
          (14,'Bound_Sword_01','EQUIPMENT_TAB','BIND_ON_PICKUP'),
          (16,'Quest_Key_01','QUEST_TAB','NONE')
        """);
    fx.insert(1, 5, 0, 9101, 14, 1);
    fx.insert(1, 2, 0, 9102, 16, 1);
    long timedRow = fx.insert(1, 5, 1, 9103, 3, 1);
    fx.exec("UPDATE character_inventory SET expire_time='2027-01-01 00:00:00' WHERE id=?", timedRow);

    long goldA0 = fx.value("SELECT gold FROM game_character WHERE id=1");
    long goldB0 = fx.value("SELECT gold FROM game_character WHERE id=2");
    long diaA0 = fx.value("SELECT dia FROM game_character WHERE id=1");
    long diaB0 = fx.value("SELECT dia FROM game_character WHERE id=2");
    var dao = new P12WaveStateDao(fx.db, P12WaveRouter.batchEngineFor(fx.db));
    int[][] blocked = {{5, 0, 9101}, {2, 0, 9102}, {5, 1, 9103}};
    for (int[] spec : blocked) {
      fx.check(P12StockSaveBridge.resolveStockItemUidBySlot(dao, 1, spec[0], spec[1]) == -1L,
          "findSlotUid rejects prohibited uid=" + spec[2]);
      fx.dispatch(fx.alice, 0xFDC8, RoleListBuilder.wstr("LedgerBob"));
      fx.dispatch(fx.bob, 0xA631, ints(0));
      fx.dispatch(fx.alice, 0x7FAB, ints(0, spec[0], spec[1], 1));
      fx.check(P12SocialService.currentTrade(1).itemsA().isEmpty(),
          "fallback putItem did not escrow prohibited uid=" + spec[2]);
      fx.dispatch(fx.alice, 0xD57C, ints());
      fx.check(fx.result(fx.bob, 0x5005, ints()) != 0,
          "fallback commit rejected empty trade after blocked uid=" + spec[2]);
      String directId = "direct-blocked-" + spec[2];
      var before = new P12SocialService.TradeEscrowState(directId, 1, 2, "LedgerBob",
          50, 20, 10, 0, Set.of((long) spec[2]), Set.of(), "LOCKED");
      var after = new P12SocialService.TradeEscrowState(directId, 1, 2, "LedgerBob",
          10, 0, 50, 20, Set.of(), Set.of((long) spec[2]), "COMMITTED");
      dao.upsertTradeEscrow(directId, 1, 2, 50, 10, 20, 0, "" + spec[2], "", "LOCKED");
      fx.check(P12StockSaveBridge.commitBilateralTradeAtomic(dao, before, after, "", "" + spec[2])
          == P12StockSaveBridge.Outcome.REJECTED, "direct commit rejects prohibited uid=" + spec[2]);
    }
    fx.check(fx.value("SELECT character_id FROM character_inventory WHERE item_serial=9101") == 1, "bound stays with 1");
    fx.check(fx.value("SELECT character_id FROM character_inventory WHERE item_serial=9102") == 1, "quest stays with 1");
    fx.check(fx.value("SELECT character_id FROM character_inventory WHERE item_serial=9103") == 1, "timed stays with 1");
    fx.wallet(1, goldA0, diaA0);
    fx.wallet(2, goldB0, diaB0);

    String tamperId = "tamper-dia-check";
    var lockedBefore = new P12SocialService.TradeEscrowState(tamperId, 1, 2, "LedgerBob",
        100, 80, 40, 20, Set.of(), Set.of(), "LOCKED");
    var lockedAfter = new P12SocialService.TradeEscrowState(tamperId, 1, 2, "LedgerBob",
        40, 20, 100, 80, Set.of(), Set.of(), "COMMITTED");
    dao.upsertTradeEscrow(tamperId, 1, 2, 100, 40, 80, 20, "", "", "LOCKED");
    fx.exec("UPDATE p12_trade_escrow SET dia_a=999 WHERE trade_id=?", tamperId);
    try {
      new TradeJournal(fx.observer, lockedBefore, lockedAfter, null);
      throw new AssertionError("TradeJournal must reject tampered dia_a");
    } catch (BusinessRejectionException expected) {
      fx.check("Offer not locked or changed".equals(expected.getMessage()), "tampered dia message");
    }
    fx.check(P12StockSaveBridge.commitBilateralTradeAtomic(dao, lockedBefore, lockedAfter, "", "")
        == P12StockSaveBridge.Outcome.REJECTED, "tampered dia commit rejected");
    fx.wallet(1, goldA0, diaA0);
    fx.wallet(2, goldB0, diaB0);
    verifyLegacyEscrowMigration(fx);
  }

  private static void verifyLegacyEscrowMigration(LedgerFixture fx) throws Exception {
    var legacyPath = Files.createTempDirectory("zenith-legacy-escrow-").resolve("legacy.db");
    try (var legacyDb = new Database(legacyPath.toString(), SoloBalance.VANILLA)) {
      try (var conn = legacyDb.open(); var st = conn.createStatement()) {
        st.execute("""
            CREATE TABLE p12_trade_escrow (
              trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL,
              gold_a INTEGER NOT NULL CHECK(gold_a >= 0), gold_b INTEGER NOT NULL CHECK(gold_b >= 0),
              items_a TEXT NOT NULL DEFAULT '', items_b TEXT NOT NULL DEFAULT '',
              state TEXT NOT NULL, updated_at INTEGER NOT NULL)
            """);
        st.execute("INSERT INTO p12_trade_escrow VALUES ('old-1',1,2,10,20,'','','LOCKED',1)");
      }
      var legacyDao = new P12WaveStateDao(legacyDb);
      fx.check("LOCKED".equals(legacyDao.loadTradeEscrowState("old-1")), "legacy row readable");
      legacyDao.upsertTradeEscrow("new-1", 1, 2, 30, 40, 50, 60, "", "", "LOCKED");
      try (var conn = legacyDb.open()) {
        legacyDao.ensureSchema(conn);
        fx.check(TradeModels.columnExists(conn, "p12_trade_escrow", "dia_a"), "dia_a migrated");
        fx.check(TradeModels.columnExists(conn, "p12_trade_escrow", "dia_b"), "dia_b migrated");
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM p12_trade_escrow WHERE trade_id='old-1' AND dia_a=0 AND dia_b=0") == 1,
            "legacy row defaults to zero dia");
        fx.check(UnifiedGameLedgerRepository.scalar(conn,
            "SELECT count(*) FROM p12_trade_escrow WHERE trade_id='new-1' AND dia_a=50 AND dia_b=60") == 1,
            "new row stores dia");
      }
    }
  }

  private static long register(LedgerFixture fx, int gold, int dia) {
    var reply = fx.dispatch(fx.alice, 0xBB33, ints(gold, dia, 24));
    return ((Number) reply.get("CashExchangeSerial")).longValue();
  }

  private static byte[] bid(long order, int gold, int dia) {
    return new PacketWriter().u64(order).u32(gold).u32(dia).toByteArray();
  }

  private static void cash(LedgerFixture fx) throws Exception {
    long order = register(fx, 10, 3);
    fx.check(order > 0, "integer order");
    fx.wallet(1, 999940, 9919);
    fx.check(fx.value("SELECT dia FROM economy_cash_escrow WHERE order_id=?", order) == 3,
        "float rounding must not raise 3 to 4");
    fx.check(fx.result(fx.bob, 0xCB21, bid(order, 9, 3)) == 1, "wrong gold amount");
    fx.check(fx.result(fx.bob, 0xCB21, bid(order, 10, 2)) == 1, "underpayment");
    fx.check(fx.result(fx.bob, 0xCB21, bid(order, 10, 4)) == 1, "overpayment");
    fx.check(fx.result(fx.alice, 0xCB21, bid(order, 10, 3)) == 1, "self-buy");
    fx.check(fx.result(fx.bob, 0xCB21, bid(order, 10, 3)) == 0, "matched quote");
    fx.check(fx.result(fx.bob, 0xCB21, bid(order, 10, 3)) == 1, "replay");
    fx.wallet(1, 999940, 9922);
    fx.wallet(2, 1000060, 10072);
    long other = register(fx, 500, 7);
    byte[] withdraw = new PacketWriter().u64(other).toByteArray();
    fx.check(fx.result(fx.bob, 0x057A, withdraw) == 1, "wrong seller");
    fx.check(fx.result(fx.alice, 0x057A, withdraw) == 0, "refund");
    fx.check(fx.result(fx.alice, 0x057A, withdraw) == 1, "no duplicate refund");
    fx.check(fx.result(fx.alice, 0x057A, new byte[0]) == 1, "cannot default to order one");
    fx.check(fx.result(fx.alice, 0xBB33, ints(-3, 5, 24)) == 1, "negative registration");
    fx.check(fx.result(fx.alice, 0xBB33, ints(3, 0, 24)) == 1, "invalid zero quote");
    fx.wallet(1, 999940, 9922);
  }

  private static void concurrentBuy(LedgerFixture fx) throws Exception {
    long order = register(fx, 75, 5);
    var dao = new P12WaveStateDao(fx.db);
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(4)) {
      var requests = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
      for (int i = 0; i < 4; i++) {
        String key = "buyer:" + i;
        requests.add(pool.submit(() -> {
          start.await();
          return P12StockSaveBridge.buyCashExchangeGoldAtomic(dao, 2, order, key, 5).applied();
        }));
      }
      start.countDown();
      int completed = 0;
      for (var request : requests) {
        if (request.get()) {
          completed++;
        }
      }
      fx.check(completed == 1, "concurrent buyers");
    }
    fx.wallet(1, 999865, 9927);
    fx.wallet(2, 1000135, 10067);
  }

  private static void saleAndFood(LedgerFixture fx) throws Exception {
    long entries = fx.value(JOURNAL);
    byte[] valid = sale(1, 0, 2, 1);
    fx.dispatch(fx.bob, 0xFA1F, Arrays.copyOf(valid, valid.length + 1));
    fx.dispatch(fx.bob, 0xFA1F, Arrays.copyOf(valid, 9));
    fx.dispatch(fx.bob, 0xFA1F, sale(1, 0, 1, 2));
    fx.dispatch(fx.bob, 0xFA1F, ints(0));
    fx.dispatch(fx.bob, 0xFA1F, sale(1, 0, -1, 1));
    fx.check(fx.value(JOURNAL) == entries, "malformed and ambiguous sales");
    fx.dispatch(fx.bob, 0xFA1F, valid);
    fx.wallet(2, 1000635, 10067);
    StockIdentity.assertStack(fx.observer, 2, 901, "Potion", 3);
    fx.check(fx.value(JOURNAL) == entries + 4, "sale legs");
    fx.insert(3, 0, 0, 901, 3, 1);
    fx.dispatch(fx.bob, 0xFA1F, valid);
    fx.check(fx.value(JOURNAL) == entries + 4, "conflicting uid owned by third character");
    fx.exec("DELETE FROM character_inventory WHERE character_id=3");
    fx.insert(1, 9, 2, 903, 5, 1);
    fx.check(fx.result(fx.alice, 0xC452, ints()) == 1, "absent food");
    fx.check(fx.result(fx.bob, 0xC452, RoleListBuilder.wstr(LedgerFixture.FOOD)) == 1, "wrong owner");
    fx.check(fx.result(fx.alice, 0xC452, RoleListBuilder.wstr("Blade")) == 1, "wrong class");
    fx.check(fx.result(fx.alice, 0xC452, RoleListBuilder.wstr(LedgerFixture.FOOD)) == 0, "owned food");
    fx.check(fx.value("""
        SELECT count(*) FROM p12_progression_state
        WHERE state_key='auto_pet_food' AND character_id=1 AND state_value=?
        """, LedgerFixture.FOOD) == 1, "food identity");
  }

  private static void auctions(LedgerFixture fx) throws Exception {
    fx.insert(1, 3, 8, 1042, 1, 8);
    fx.check(fx.market(fx.marketA, 0x7373, "ignore", 3, 8, 90L, 0, 5) == 0, "register stack slice");
    long order = fx.value("SELECT oid FROM p9_trades");
    long escrow = fx.value("SELECT item_uid FROM economy_auction_escrow WHERE oid=?", order);
    fx.check(escrow != 1042, "split has own identity");
    fx.check(fx.market(fx.marketA, 0x3356, -order, 1) == 1, "self purchase");
    fx.check(fx.market(fx.marketB, 0x9E6C, -order) == 1, "wrong owner cancellation");
    fx.check(fx.market(fx.marketB, 0x3356, -order, 2) == 0, "material purchase");
    fx.wallet(1, 1000045, 9927);
    fx.wallet(2, 1000455, 10067);
    fx.check(fx.value("SELECT qty FROM p9_trades WHERE oid=?", order) == 3, "remaining order");
    fx.check(fx.value("SELECT sum(stack_count) FROM character_inventory WHERE character_id=2 AND tab=3") == 2,
        "buyer receives stock");
    fx.check(fx.value("SELECT count(*) FROM p9_goods") == 0, "no shadow credits");
    fx.check(fx.market(fx.marketA, 0x9E6C, -order) == 0, "return remainder");
    fx.check(fx.market(fx.marketA, 0x9E6C, -order) == 1, "repeat withdrawal");
    StockIdentity.assertStack(fx.observer, 1, escrow, LedgerFixture.MATERIAL, 3);
    fx.check(fx.value("SELECT count(*) FROM economy_uid_split") == 2, "lineage for both splits");
    fx.check(fx.market(fx.marketA, 0x7373, "ignored", 3, 8, 75L, 0, 3) == 0, "whole listing");
    long entire = fx.value("SELECT oid FROM p9_trades");
    fx.check(fx.market(fx.marketB, 0x3356, -entire, 3) == 0, "whole sale");
    StockIdentity.assertStack(fx.observer, 2, 1042, LedgerFixture.MATERIAL, 3);
    fx.check(fx.value("SELECT sum(stack_count) FROM character_inventory WHERE item_row_id=1") == 8,
        "conserved units");
    fx.check(fx.value("SELECT count(*) FROM economy_auction_escrow") == 0, "no escrow after sale");
    fx.check(fx.value("SELECT count(*) FROM economy_uid_split") == 2, "whole UID unchanged");
  }

  private static void enhancement(LedgerFixture fx) throws Exception {
    long row = fx.value("SELECT id FROM character_inventory WHERE character_id=1 AND tab=0 AND slot_index=0");
    fx.exec("UPDATE character_inventory SET enhance_level=14 WHERE id=?", row);
    fx.insert(1, 1, 20, 8005, 4, 19);
    var alwaysMiss = new java.util.Random(0) {
      @Override
      public double nextDouble() {
        return Math.nextDown(1.0);
      }
    };
    long prior = fx.value("SELECT gold FROM game_character WHERE id=1");
    var service = new EnhanceService(fx.db, alwaysMiss);
    for (int i = 1; i <= 18; i++) {
      var result = service.apply(1, 0, 0, 20, EnhanceService.MATERIAL);
      fx.check(result.level() == (i == 18 ? 15 : 14), "bounded level");
      fx.check(result.losses() == (i == 18 ? 0 : i), "full pity count");
      fx.check(result.item() == row && result.improved() == (i == 18), "same equipment");
      prior -= result.fee();
      fx.check(result.gold() == prior, "fee applied");
    }
    fx.check(fx.value("SELECT misses FROM economy_enhance_pity WHERE instance_id=?", row) == 0, "reset pity");
    fx.exec("INSERT INTO ItemInfo(row_id,Id,InventoryTab) VALUES (6,'Event_Bind_ProtectScroll','CONSUME_TAB')");
    fx.exec("UPDATE character_inventory SET enhance_level=11 WHERE id=?", row);
    fx.exec("UPDATE solo_enhance_blessing SET misses=0 WHERE instance_id=?", row);
    fx.exec("UPDATE economy_enhance_pity SET level=11, misses=0 WHERE instance_id=?", row);
    fx.insert(1, 1, 40, 8006, 6, 2);
    fx.exec("UPDATE character_inventory SET stack_count=4 WHERE id=(SELECT id FROM character_inventory WHERE item_serial=8005)");
    var normalMiss = service.apply(1, 0, 0, 20, EnhanceService.MATERIAL);
    prior -= normalMiss.fee();
    var runeMiss = org.jfzr.game.EnhanceSync.applyWithRunes(
        fx.db, 1, 0, 0, 20, EnhanceService.MATERIAL, java.util.Map.of(40, 1), true, alwaysMiss, java.util.List.of());
    prior -= runeMiss.attempt().fee();
    fx.check(!runeMiss.attempt().improved() && runeMiss.attempt().losses() == 2
        && runeMiss.attempt().forecast() != null, "alternating rune protected fail keeps pity in sync");
    var followNormal = service.apply(1, 0, 0, 20, EnhanceService.MATERIAL);
    prior -= followNormal.fee();
    fx.check(!followNormal.improved() && followNormal.losses() == 3, "normal enhance continues without lock");
    StockIdentity.assertStack(fx.observer, 1, 8006, "Event_Bind_ProtectScroll", 1);
    fx.exec("""
        CREATE TRIGGER late_failure BEFORE INSERT ON economy_double_entry_journal
        WHEN NEW.reason_opcode=0xE61E AND NEW.pair_no=2 AND NEW.side=1
        BEGIN SELECT RAISE(ABORT,'expected late failure'); END
        """);
    long rows = fx.value(JOURNAL);
    try {
      service.apply(1, 0, 0, 20, EnhanceService.MATERIAL);
      throw new AssertionError("late failure did not abort");
    } catch (SQLException expected) {
      fx.check(expected.getMessage().contains("expected late failure"), "expected trigger");
    }
    fx.exec("DROP TRIGGER late_failure");
    fx.check(fx.value(JOURNAL) == rows && fx.value("SELECT gold FROM game_character WHERE id=1") == prior,
        "failed enhancement restored funds and journal");
    StockIdentity.assertStack(fx.observer, 1, 8005, EnhanceService.MATERIAL, 1);
  }

  private static void ordinaryMail(LedgerFixture fx) throws Exception {
    fx.exec("ALTER TABLE game_character ADD COLUMN delete_at TEXT");
    fx.exec("""
        CREATE TABLE IF NOT EXISTS track2_mail (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
          milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,
          sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),
          item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),
          is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,
          deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone)
        )
        """);
    var mail = new MailService(fx.db);
    mail.creditQuartz(1L, 100L);
    fx.insert(1, 1, 10, 7101, 2, 1);
    fx.insert(1, 1, 11, 7102, 2, 1);
    long totalGold0 = fx.value("SELECT sum(gold) FROM game_character WHERE id IN (1,2)");
    long totalDia0 = fx.value("SELECT sum(dia) FROM game_character WHERE id IN (1,2)");
    long totalQuartz0 = mail.getQuartz(1L) + mail.getQuartz(2L);
    long totalItems0 = fx.value("SELECT count(*) FROM character_inventory WHERE item_serial IN (7101,7102)");
    long pureGold = mail.sendMail(1L, "LedgerBob", "PureGold", "400g", 400L, 0L, 0L, List.of()).mailId();
    long goldItem = mail.sendMail(1L, "LedgerBob", "GoldItem", "400g+1i", 400L, 0L, 0L,
        List.of(new AttachmentSpec(1, 10, 1))).mailId();
    long goldCurr = mail.sendMail(1L, "LedgerBob", "GoldCurr", "400g+50d+30q", 400L, 50L, 30L, List.of()).mailId();
    long pureItem = mail.sendMail(1L, "LedgerBob", "PureItem", "0g+1i", 0L, 0L, 0L,
        List.of(new AttachmentSpec(1, 11, 1))).mailId();
    for (long id : new long[] {pureGold, goldItem, goldCurr}) {
      mail.claimDetailed(2L, id);
      assertMailLedger(fx, 2L, id, 2L, 4L, 0L);
    }
    mail.claimDetailed(2L, pureItem);
    assertMailLedger(fx, 2L, pureItem, 0L, 0L, 0L);
    ordinaryMailLegacyEdgeCases(fx, mail);
    fx.check(fx.value("SELECT sum(gold) FROM game_character WHERE id IN (1,2)") == totalGold0, "mail gold conserved");
    fx.check(fx.value("SELECT sum(dia) FROM game_character WHERE id IN (1,2)") == totalDia0, "mail dia conserved");
    fx.check(mail.getQuartz(1L) + mail.getQuartz(2L) == totalQuartz0, "mail quartz conserved");
    fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE item_serial IN (7101,7102)")
        == totalItems0, "mail items conserved");
  }

  private static void ordinaryMailLegacyEdgeCases(LedgerFixture fx, MailService mail) throws Exception {
    fx.insert(1, 1, 12, 7103, 2, 1);
    fx.insert(1, 1, 13, 7104, 2, 1);
    long unbooked;
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try {
      unbooked = mail.sendMail(1L, "LedgerBob", "LegacyMixed", "unbooked", 120L, 10L, 0L,
          List.of(new AttachmentSpec(1, 12, 1))).mailId();
    } finally {
      System.clearProperty("jfzr.ledger.legacyFallback");
    }
    mail.claimDetailed(2L, unbooked);
    assertMailLedger(fx, 2L, unbooked, 0L, 0L, 0L);
    long booked = mail.sendMail(1L, "LedgerBob", "FallbackMixed", "booked", 120L, 10L, 0L,
        List.of(new AttachmentSpec(1, 13, 1))).mailId();
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try {
      mail.claimDetailed(2L, booked);
    } finally {
      System.clearProperty("jfzr.ledger.legacyFallback");
    }
    assertMailLedger(fx, 2L, booked, 2L, 4L, 0L);
  }

  private static void assertMailLedger(
      LedgerFixture fx, long recipient, long mailId, long txCount, long journalRows, long escrowNet)
      throws SQLException {
    String sendKey = "ordinary-mail:send:" + recipient + ":" + mailId;
    String claimKey = "ordinary-mail:claim:" + recipient + ":" + mailId;
    String escrow = "escrow:mail:" + recipient + ":" + mailId;
    fx.check(fx.value("SELECT count(*) FROM economy_ledger_tx WHERE request_key IN (?,?)", sendKey, claimKey)
        == txCount, "mail tx count for " + mailId);
    fx.check(fx.value("""
        SELECT count(*) FROM economy_double_entry_journal j
        JOIN economy_ledger_tx t ON t.tx_id=j.tx_id WHERE t.request_key IN (?,?)
        """, sendKey, claimKey) == journalRows, "mail journal rows for " + mailId);
    fx.check(fx.value("""
        SELECT coalesce(sum(CASE WHEN sink_account=? AND side=1 THEN delta_amount
          WHEN source_account=? AND side=-1 THEN delta_amount ELSE 0 END),0)
        FROM economy_double_entry_journal
        """, escrow, escrow) == escrowNet, "mail escrow balance for " + mailId);
  }

  private static void immutable(LedgerFixture fx) throws Exception {
    String[] rejected = {
        "DELETE FROM economy_double_entry_journal",
        "UPDATE economy_double_entry_journal SET balance_after=0",
        """
        INSERT OR REPLACE INTO economy_double_entry_journal
        SELECT tx_id,timestamp_ms,source_account,sink_account,asset_type,item_uid,delta_amount,
               reason_opcode,balance_after+1,pair_no,side FROM economy_double_entry_journal LIMIT 1
        """,
        "UPDATE economy_ledger_tx SET timestamp_ms=0",
        "DELETE FROM economy_uid_split"
    };
    for (String sql : rejected) {
      try {
        fx.exec(sql);
        throw new AssertionError("mutable system records");
      } catch (SQLException expected) {
        fx.check(expected.getMessage().contains("Immutable economy record"),
            "immutability trigger: " + expected.getMessage());
      }
    }
    try (var tx = new WriteTxn(fx.observer)) {
      fx.exec("""
          INSERT INTO economy_double_entry_journal
          SELECT tx_id,timestamp_ms,source_account,sink_account,asset_type,item_uid,delta_amount,
                 reason_opcode,balance_after,9999,side
          FROM economy_double_entry_journal WHERE side=-1 LIMIT 1
          """);
      tx.commit();
      throw new AssertionError("orphan entry committed");
    } catch (SQLException expected) {
      fx.check(expected.getMessage().contains("FOREIGN KEY"), "deferred credit/debit constraint");
    }
  }

  private static int cashExchangePartialExpiryAndAtomicity() throws Exception {
    try (var iso = new LedgerFixture()) {
      var dao = new P12WaveStateDao(iso.db);
      verifySequentialPartialBuys(iso);
      verifyFullWalletExpiryAndExpiredBuyGuard(iso, dao);
      verifySingleTxRegisterAtomicity(iso, dao);
      iso.audit();
      return iso.checks();
    }
  }

  private static void verifySequentialPartialBuys(LedgerFixture iso) throws Exception {
    iso.exec("UPDATE game_character SET gold=5000, dia=1000 WHERE id=3");
    iso.exec("INSERT INTO game_character(id,name,account_id,gold,dia) VALUES(4,'BuyerFour',104,5000,1000)");
    var buyer2 = new org.jfzr.session.Session("ledger-3", null, null);
    buyer2.account("Other");
    buyer2.characterId(3);
    buyer2.playerSerial(503);
    var buyer3 = new org.jfzr.session.Session("ledger-4", null, null);
    buyer3.account("BuyerFour");
    buyer3.characterId(4);
    buyer3.playerSerial(504);

    long initGold = iso.value("SELECT sum(gold) FROM game_character");
    long initDia = iso.value("SELECT sum(dia) FROM game_character");

    long order = register(iso, 1000, 100);
    iso.check(order > 0L, "partial sequence order registered");
    assertExchangeConservation(iso, initGold, initDia, 1000L);

    iso.check(iso.result(iso.bob, 0xCB21, bid(order, 200, 20)) == 0, "first partial buy committed");
    assertExchangeConservation(iso, initGold, initDia, 800L);
    iso.check(iso.value("SELECT dia FROM economy_cash_escrow WHERE order_id=?", order) == 80L,
        "escrow dia after first partial");

    iso.check(iso.result(buyer2, 0xCB21, bid(order, 300, 30)) == 0, "second partial buy committed");
    assertExchangeConservation(iso, initGold, initDia, 500L);
    iso.check(iso.value("SELECT dia FROM economy_cash_escrow WHERE order_id=?", order) == 50L,
        "escrow dia after second partial");

    iso.check(iso.result(buyer3, 0xCB21, bid(order, 500, 50)) == 0, "final buyout committed");
    assertExchangeConservation(iso, initGold, initDia, 0L);
    iso.check(iso.value("SELECT count(*) FROM economy_cash_escrow WHERE order_id=?", order) == 0L,
        "escrow cleared after final buyout");
    iso.check(iso.value("SELECT count(*) FROM p12_cash_exchange_order WHERE order_id=? AND status='MATCHED'", order) == 1L,
        "order marked MATCHED");
    iso.check(iso.value("SELECT count(*) FROM p12_cash_exchange_meta WHERE order_id=? AND status='MATCHED'", order) == 1L,
        "meta marked MATCHED");
    iso.check(iso.value("SELECT coalesce(sum(delta_amount), 0) FROM economy_double_entry_journal") == 0L,
        "double-entry journal net zero");
  }

  private static void assertExchangeConservation(
      LedgerFixture iso, long expectedGold, long expectedDia, long expectedEscrowGold) throws SQLException {
    long walletGold = iso.value("SELECT sum(gold) FROM game_character");
    long escrowGold = iso.value("SELECT coalesce(sum(gold), 0) FROM economy_cash_escrow");
    long walletDia = iso.value("SELECT sum(dia) FROM game_character");
    iso.check(escrowGold == expectedEscrowGold, "escrow gold expected=" + expectedEscrowGold + " got=" + escrowGold);
    iso.check(walletGold + escrowGold == expectedGold, "global gold conservation");
    iso.check(walletDia == expectedDia, "global dia conservation");
  }

  private static void verifyFullWalletExpiryAndExpiredBuyGuard(
      LedgerFixture iso, P12WaveStateDao dao) throws Exception {
    iso.exec("ALTER TABLE game_character ADD COLUMN delete_at TEXT");
    iso.exec("""
        CREATE TABLE IF NOT EXISTS track2_mail (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
          milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,
          sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),
          item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),
          is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,
          deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone)
        )
        """);
    iso.exec("""
        CREATE TABLE IF NOT EXISTS p4_mail_delivery (
          owner INTEGER NOT NULL, source_key TEXT NOT NULL,
          mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key)
        )
        """);
    long nearCap = 2_147_483_147L;
    iso.exec("UPDATE game_character SET gold=? WHERE id=1", nearCap);
    long expiresAt = System.currentTimeMillis() + 60_000L;
    var listed = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 1, 1000L, 100L, expiresAt);
    iso.check(listed.applied(), "near-cap seller registered order");
    long orderId = listed.primaryId();
    // Refill seller wallet to near-cap so 1000 Gold refund exceeds Integer.MAX_VALUE.
    iso.exec("UPDATE game_character SET gold=? WHERE id=1", nearCap);

    int expired = P12EconomyService.expireCashExchangeOrders(dao, expiresAt + 1L);
    iso.check(expired == 1, "expireStaleOrders expired 1 full-wallet order");
    iso.check(iso.value("SELECT count(*) FROM p12_cash_exchange_order WHERE order_id=? AND status='EXPIRED'", orderId) == 1L,
        "full-wallet order marked EXPIRED");
    iso.check(iso.value("SELECT count(*) FROM p12_cash_exchange_meta WHERE order_id=? AND status='EXPIRED'", orderId) == 1L,
        "full-wallet meta marked EXPIRED");
    iso.check(iso.value("SELECT count(*) FROM economy_cash_escrow WHERE order_id=?", orderId) == 0L,
        "full-wallet escrow cleared");
    iso.check(iso.value("SELECT gold FROM game_character WHERE id=1") == nearCap,
        "seller wallet remained capped");
    iso.check(iso.value("SELECT count(*) FROM track2_mail WHERE owner=1 AND gold=1000 AND claimed=0") == 1L,
        "seller received unclaimed 1000 Gold system mail");
    iso.check(iso.value("SELECT coalesce(sum(delta_amount), 0) FROM economy_double_entry_journal") == 0L,
        "journal net zero after mail fallback");

    // Unswept expired order must reject both full buyout and partial buy.
    iso.exec("UPDATE game_character SET gold=100000 WHERE id=1");
    long pastExpiry = System.currentTimeMillis() - 10_000L;
    var stale = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 1, 1000L, 100L, pastExpiry);
    iso.check(stale.applied(), "stale order created for guard test");
    long staleId = stale.primaryId();
    long buyerGoldBefore = iso.value("SELECT gold FROM game_character WHERE id=2");
    long buyerDiaBefore = iso.value("SELECT dia FROM game_character WHERE id=2");

    var fullBuy = P12StockSaveBridge.buyCashExchangeGoldAtomic(dao, 2, staleId, "expired-full:" + staleId, 100L);
    iso.check(fullBuy.rejected(), "full buyout rejected for expired unswept order");

    var partialMethod = Class.forName("org.jfzr.feature.P12CashExchange")
        .getDeclaredMethod("tryPartialBuyAtomic", P12WaveStateDao.class, int.class, long.class, long.class, long.class, long.class);
    partialMethod.setAccessible(true);
    var partialOutcome = partialMethod.invoke(null, dao, 2, staleId, 200L, 20L, System.currentTimeMillis());
    iso.check(partialOutcome == P12StockSaveBridge.Outcome.REJECTED, "partial buy rejected for expired unswept order");

    iso.check(iso.value("SELECT gold FROM game_character WHERE id=2") == buyerGoldBefore, "buyer gold unchanged");
    iso.check(iso.value("SELECT dia FROM game_character WHERE id=2") == buyerDiaBefore, "buyer dia unchanged");
    iso.check(iso.value("SELECT gold FROM economy_cash_escrow WHERE order_id=?", staleId) == 1000L,
        "stale escrow untouched");
    iso.check(P12EconomyService.expireCashExchangeOrders(dao, System.currentTimeMillis()) == 1,
        "stale order cleaned up via expiry");
  }

  private static void verifySingleTxRegisterAtomicity(
      LedgerFixture iso, P12WaveStateDao dao) throws Exception {
    long goldBefore = iso.value("SELECT gold FROM game_character WHERE id=1");
    long ordersBefore = iso.value("SELECT count(*) FROM p12_cash_exchange_order");
    long escrowBefore = iso.value("SELECT count(*) FROM economy_cash_escrow");
    long metaBefore = iso.value("SELECT count(*) FROM p12_cash_exchange_meta");

    iso.exec("""
        CREATE TRIGGER fail_cash_meta_insert BEFORE INSERT ON p12_cash_exchange_meta
        BEGIN SELECT RAISE(ABORT, 'simulated meta insert failure'); END
        """);
    boolean failed = false;
    try {
      P12StockSaveBridge.registerQuotedGoldAtomic(dao, 1, 500L, 50L, System.currentTimeMillis() + 60_000L);
    } catch (RuntimeException expected) {
      failed = true;
    } finally {
      iso.exec("DROP TRIGGER IF EXISTS fail_cash_meta_insert");
    }
    iso.check(failed, "simulated meta failure aborted registration");
    iso.check(iso.value("SELECT gold FROM game_character WHERE id=1") == goldBefore,
        "seller gold rolled back on meta failure");
    iso.check(iso.value("SELECT count(*) FROM p12_cash_exchange_order") == ordersBefore,
        "exchange order rolled back on meta failure");
    iso.check(iso.value("SELECT count(*) FROM economy_cash_escrow") == escrowBefore,
        "cash escrow rolled back on meta failure");
    iso.check(iso.value("SELECT count(*) FROM p12_cash_exchange_meta") == metaBefore,
        "exchange meta rolled back on meta failure");
  }
}
