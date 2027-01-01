// 【模块职责】回归验证 Phase D2 交易事务、跨服邮件附件与全品类拍卖行。
// 【上游入口与下游输出】使用临时 SQLite 库验证 TradeTransactionService、MailService/MailInboxSync 和 Phase9Auction。
// 【线程模型与不变量】覆盖并发结算、伪造 UID、满包回滚、崩溃恢复与手续费精确守恒；不碰真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增经济规则时同步补充对应负例与守恒断言。

import java.nio.charset.StandardCharsets;
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.economy.MailService;
import org.jfzr.economy.MailService.AttachmentSpec;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.economy.zenith.TradeJournal;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.game.GameContext;
import org.jfzr.game.MailInboxSync;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.economy.EscrowGuard;

public final class PhaseDEconomyRegression {
  private static int checks;

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-phase-d-econ-");
    Path dbPath = dir.resolve("test.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      if (args.length == 1 && args[0].startsWith("--listing-")) {
        AuctionExpiryAndPriceRegression.run(db, args[0]);
        return;
      }
      if (args.length == 1 && "--ordinary-trade".equals(args[0])) {
        standaloneTrade(db);
      testSoftDeletedFullWalletBidderAntiDosAndExpiredBidOrphan(db);
      testUnclaimedMailCascadeProtectionAndReturnLiquidation(db);
      testEscrowGuardCoverage(db);
        System.out.println("PASS ordinary bilateral trade checks=" + checks);
        return;
      }
      if (args.length == 1 && "--mail-only".equals(args[0])) {
        standaloneMail(db);
        System.out.println("PASS standalone ordinary mail checks=" + checks);
        return;
      }
      if (args.length == 1 && "--auction-only".equals(args[0])) {
        standaloneAuction(db);
        System.out.println("PASS ordinary SQLite auction escrow checks=" + checks);
        return;
      }
      org.jfzr.feature.TradeCurrencyOfferRegression.run(db);
      testTradeLifecycleAndSecurity(db);
      testTradeAnswerTargetAuthorization();
      testTradeConcurrentAndCrashRecovery(db);
      testCrossPlayerMailAndFullBagRollback(db);
      testAuctionFullCategoriesAndAccounting(db);
      testAuctionExpiryViaMail(db);
      testTradeUidCollisionSelfHealingAndRecoveryIsolation();
      testMixedMailDoubleEntryConservation(db);
      testEscrowEnchantAndPityPreservation(db);
      testFallbackTradeTradabilityAndEscrowDia();
      testFallbackAuthCooldownLockAndDisconnect();
      testFallbackTradeStateMachineHardening();
      testFallbackHardeningAuthVersionCooldownAndConcurrentCommit();
      AuctionExpiryAndPriceRegression.wireStackAndUnifiedLimit();
      testTradeDisconnectAutoCancel(db);
      testTradeConcurrentInviteAntiOverwrite(db);
      testTradeTargetValidationAndPendingTargetCancel(db);
      testTradeTimeoutAutoSweep(db);
      testFullBagPartialStackTradeRefund(db);
      testFullBagEquipmentRefundToMail(db);
      testRecoveryIsolatesSingleCorruptSession(db);
      testCrossChannelUidCollisionSnapshotRekey();
      org.jfzr.economy.TradeFullBagMailUidCollisionRegression.runAll();
      testEscrowExtendedMetadataRoundTrip();
      testWalletCapCurrencyRefundFallback();
      testSoftDeletedTradeRefundMailKindAndGuards();
      testTradeInstanceBoundGuardAndModifiedBoeSwitch();
      testEscrowGuardCoverage(db);
      testMailReturnEscrowRolloverConservation();
      testOrdinaryMailMultiAssetDiaAndItemLedger();
      testCharacterDeleteEscrowGuardMailPurgeAndAuctionSkip();
      testFallbackSnapshotExtendedMetadataAndLockOrder();
    }
    testVanillaMailProtocolLoop();
    System.out.println("PASS PhaseDEconomyRegression checks=" + checks);
  }

  private static void standaloneTrade(Database db) throws Exception {
    org.jfzr.feature.TradeCurrencyOfferRegression.run(db);
    var service = new TradeTransactionService(db, java.time.Clock.systemUTC(), 0L);
    var open = service.beginTrade(1L, "Bob");
    String tradeId = open.tradeId();
    check("OPEN".equals(service.answerTrade(2L, tradeId, true).status()), "ordinary invite accepted");
    service.putItem(1L, tradeId, 0, 0, 1, 1001L);
    service.putItem(2L, tradeId, 0, 0, 1, 2001L);
    service.putCurrency(1L, tradeId, "GOLD", 300L);
    service.putCurrency(1L, tradeId, "DIA", 200L);
    service.putCurrency(2L, tradeId, "GOLD", 100L);
    service.putCurrency(2L, tradeId, "DIA", 40L);
    service.putCurrency(2L, tradeId, "GOLD", 125L);
    check(service.listEscrowedCurrency(tradeId).size() == 4, "editing an offer replaces its amount");
    var confirmed = service.firstConfirm(1L, tradeId, service.getSession(tradeId).version());
    var result = service.secondConfirmAndSettle(2L, tradeId, confirmed.version());
    check(result.itemsMovedToInitiator() == 1 && result.itemsMovedToPartner() == 1, "both items moved");
    check(result.initiatorGoldAfter() == 4825 && result.partnerGoldAfter() == 5175, "cash balances");
    check(result.initiatorDiaAfter() == 838 && result.partnerDiaAfter() == 1150, "diamond balances");
    check(result.diaFee() == 12, "unchanged fee for both directions");
    check(service.listEscrowedCurrency(tradeId).stream().allMatch(row -> "SETTLED".equals(row.state())),
        "all four escrow records settled");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 2,
        "first item arrived at the partner");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001") == 1,
        "second item arrived at the initiator");
    var later = service.beginTrade(1L, "Bob").tradeId();
    service.answerTrade(2L, later, true);
    service.putCurrency(1L, later, "GOLD", 75L);
    service.putCurrency(2L, later, "DIA", 20L);
    var cancellation = service.cancelTrade(2L, later);
    check("ROLLED_BACK".equals(cancellation.status()), "ordinary cancellation");
    check(gold(db, 1L) == 4825, "held gold returned without recrediting the old trade");
    check(scalar(db, "SELECT dia FROM game_character WHERE id=2") == 1150, "diamonds returned");
    check(service.listEscrowedCurrency(later).stream().allMatch(row -> "RETURNED".equals(row.state())),
        "cancelled escrow records marked returned");
    var recovery = TradeTransactionService.recoverPendingEscrows(db);
    check(recovery.sessionsRolledBack() == 0 && recovery.itemsReturned() == 0,
        "completed and cancelled sessions need no second refund");
  }

  /** A self-contained normal sender/recipient ledger: no preceding trade populates the mailbox. */
  private static void standaloneMail(Database db) throws Exception {
    var mail = new MailService(db);
    mail.creditQuartz(1L, 500L);
    var sent = mail.sendMail(1L, "Bob", "Gift", "Original item", 250L, 120L, 80L,
        List.of(new AttachmentSpec(0, 0, 1)));
    check(sent.goldAfter() == 4750 && sent.diaAfter() == 880 && sent.quartzAfter() == 420,
        "sender debited once");
    var inbox = mail.listDetailed(2L);
    check(inbox.size() == 1 && inbox.getFirst().attachments().size() == 1, "one held item");
    check(inbox.getFirst().message().id() == sent.mailId(), "receipt is this mail");
    var grant = mail.claimDetailed(2L, sent.mailId());
    check(grant.gold() == 5250 && grant.dia() == 1120 && grant.quartz() == 80, "recipient credited");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 2,
        "same item delivered");
    check(scalar(db, "SELECT enhance_level FROM character_inventory WHERE item_serial=1001") == 7,
        "original item enhancement retained");
    mail.remove(2L, sent.mailId());
    check(mail.list(2L).isEmpty(), "claimed mail no longer visible");
  }

  private static long gold(Database db, long owner) throws Exception {
    return scalar(db, "SELECT gold FROM game_character WHERE id=" + owner);
  }

  private static void standaloneAuction(Database db) throws Exception {
    var first = Phase9Auction.listItem(db, 1, 0, 0, 1, 5000, 100, 1, 1000);
    long id = first.listingId();
    Phase9Auction.placeBid(db, 3, id, 3000, 1001);
    check(gold(db, 3) == 2000, "first bid reserved");
    Phase9Auction.placeBid(db, 3, id, 4500, 1002);
    check(gold(db, 3) == 500, "own higher bid reserves only the difference");
    var sold = Phase9Auction.buyout(db, 3, id, 1003);
    check(gold(db, 3) == 0 && gold(db, 1) == 9750, "own bid plus cash covers full buyout");
    check(sold.refundedBidderId() == 0 && sold.refundedAmount() == 0,
        "the buyer used their reservation, no one received a refund");
    check(scalar(db, "SELECT count(*) FROM auction_bids WHERE status='WON' AND bid_amount=4500") == 1,
        "the winning reservation was not marked as repaid");
    check(sold.grossPrice() == 5000 && sold.fee() == 250 && sold.netProceeds() == 4750,
        "gross, fee and proceeds unchanged");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 3,
        "buyer receives the same original item");
    check(scalar(db, "SELECT count(*) FROM auction_bids WHERE status='ACTIVE'") == 0,
        "no held bid remains");
    expectFail(() -> Phase9Auction.buyout(db, 3, id, 1004), "completed buyout cannot repeat");
    check(gold(db, 3) == 0 && gold(db, 1) == 9750, "repeat moves no gold");
    thirdPartyAuction(db);
    check(Phase9Auction.calculateFee(Long.MAX_VALUE, 5000) == Long.MAX_VALUE / 2 + 1,
        "fee utility rounds up without overflowing before division");
  }

  private static void thirdPartyAuction(Database db) throws Exception {
    var listed = Phase9Auction.listItem(db, 3, 0, 0, 1, 1000, 100, 1, 1200);
    long id = listed.listingId();
    Phase9Auction.placeBid(db, 1, id, 250, 1201);
    Phase9Auction.placeBid(db, 2, id, 400, 1202);
    check(gold(db, 1) == 9750 && gold(db, 2) == 4600, "other bidder replaces the reservation");
    var sold = Phase9Auction.buyout(db, 1, id, 1203);
    check(sold.refundedBidderId() == 2 && sold.refundedAmount() == 400,
        "different buyer returns prior bidder's payment");
    check(scalar(db, "SELECT count(*) FROM auction_bids WHERE status='REFUNDED' AND bidder_id=2") == 1,
        "the actual returned reservation is marked refunded");
    check(gold(db, 1) == 8750 && gold(db, 2) == 5000 && gold(db, 3) == 950,
        "fee, refund and net price conserve ordinary wallet funds");
    check(scalar(db, "SELECT sum(fee_amount) FROM auction_fee_ledger") == 300,
        "both completed auctions produce the exact fee");
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
    checks++;
  }

  private static void expectFail(ThrowingRunnable task, String label) {
    try {
      task.run();
    } catch (Exception expected) {
      checks++;
      return;
    }
    throw new AssertionError("EXPECTED FAILURE: " + label);
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void initSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      st.execute("CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES (1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60),(3,'Carol',5000,1000,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES "
          + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1),"
          + "(11,'Avatar_Coat_01','NONE','AVATAR_TAB','060103',1,'HIGH',1),"
          + "(12,'Consume_Potion_01','NONE','CONSUME_TAB','041100',1,'MIDDLE',99),"
          + "(13,'Material_Ore_01','NONE','MATERIAL_TAB','040500',1,'LOW',99),"
          + "(14,'Bound_Sword_01','BIND_ON_PICKUP','EQUIPMENT_TAB','010101',60,'RARE',1),"
          + "(15,'AcctBound_Orb_01','ACCOUNT_BIND_ON_PICKUP','MATERIAL_TAB','040500',1,'LOW',99),"
          + "(16,'Quest_Key_01','NONE','QUEST_TAB','041000',1,'LOW',1)");
      st.execute("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES "
          + "(1,1,0,1001,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,7,'CRIT+5'),"
          + "(1,2,1,1002,0,'Bound_Sword_01',14,'RARE',100.0,1,0,0,0,NULL),"
          + "(1,3,0,1003,0,'Material_Ore_01',13,'LOW',0.0,10,0,3,0,NULL),"
          + "(1,4,0,1004,0,'Avatar_Coat_01',11,'HIGH',0.0,1,0,4,0,NULL),"
          + "(1,5,0,1005,0,'Consume_Potion_01',12,'MIDDLE',0.0,5,0,1,0,NULL),"
          + "(1,6,1,1006,0,'AcctBound_Orb_01',15,'LOW',0.0,1,0,3,0,NULL),"
          + "(1,7,0,1007,0,'Quest_Key_01',16,'LOW',0.0,1,0,2,0,NULL),"
          + "(2,1,0,2001,0,'Equip_Blade_01',10,'RARE',88.0,1,0,0,3,'ATK+10'),"
          + "(1,8,2,1008,0,'Equip_Blade_01',10,'RARE',100.0,1,1,0,0,NULL)");
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void testTradeLifecycleAndSecurity(Database db) throws Exception {
    var svc = new TradeTransactionService(db, java.time.Clock.systemUTC(), 0L);
    var s = svc.beginTrade(1L, "Bob");
    s = svc.answerTrade(2L, s.tradeId(), true);
    String tid = s.tradeId();
    check("OPEN".equals(s.status()), "trade open");
    expectFail(() -> svc.putItem(1L, tid, 0, 0, 1, 9999L), "forged UID rejected");
    expectFail(() -> svc.putItem(1L, tid, 0, 1, 1, 0L), "bound sword rejected");
    expectFail(() -> svc.putItem(1L, tid, 3, 1, 1, 0L), "missing slot rejected");
    expectFail(() -> svc.putItem(1L, tid, 2, 0, 1, 0L), "quest item rejected");
    expectFail(() -> svc.putItem(1L, tid, 0, 2, 1, 0L), "equipped item rejected");
    var escA = svc.putItem(1L, tid, 0, 0, 1, 1001L);
    var escB = svc.putItem(2L, tid, 0, 0, 1, 2001L);
    check(escA.itemUid() == 1001L && escB.itemUid() == 2001L, "exact UIDs escrowed");
    expectFail(() -> svc.putItem(1L, tid, 0, 0, 1, 1001L), "duplicate UID rejected");
    svc.putCurrency(1L, tid, "GOLD", 300L);
    svc.putCurrency(1L, tid, "DIA", 200L);
    svc.putCurrency(2L, tid, "GOLD", 100L);
    s = svc.firstConfirm(1L, tid, svc.getSession(tid).version());
    check("FIRST_CONFIRMED".equals(s.status()), "first confirm");
    int confirmedVersion = s.version();
    expectFail(() -> svc.secondConfirmAndSettle(1L, tid, confirmedVersion), "same party double confirm rejected");
    var res = svc.secondConfirmAndSettle(2L, tid, confirmedVersion);
    check("COMMITTED".equals(res.status()) && res.itemsMovedToInitiator() == 1
        && res.itemsMovedToPartner() == 1, "settled");
    check(res.diaFee() == 10L && res.initiatorGoldAfter() == 4800L
        && res.partnerGoldAfter() == 5200L, "gold/dia fee conserved");
    check(res.initiatorDiaAfter() == 800L && res.partnerDiaAfter() == 1190L, "dia after fee");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 2L, "1001 moved to Bob");
    check(scalar(db, "SELECT enhance_level FROM character_inventory WHERE item_serial=1001") == 7L, "enhance preserved");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001") == 1L, "2001 moved to Alice");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE item_serial=1001") == 1L, "1001 unique");
  }

  private static void testTradeAnswerTargetAuthorization() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-target-auth-");
    try (Database db = new Database(dir.resolve("auth.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var svc = new TradeTransactionService(db, java.time.Clock.systemUTC(), 0L);
      long totalGold0 = scalar(db, "SELECT COALESCE(SUM(gold),0) FROM game_character");
      long totalDia0 = scalar(db, "SELECT COALESCE(SUM(dia),0) FROM game_character");
      long totalItems0 = scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory");
      long aliceGold0 = gold(db, 1L);
      long bobGold0 = gold(db, 2L);
      long carolGold0 = gold(db, 3L);
      long aliceDia0 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
      long bobDia0 = scalar(db, "SELECT dia FROM game_character WHERE id=2");
      long carolDia0 = scalar(db, "SELECT dia FROM game_character WHERE id=3");

      var pending = svc.beginTrade(1L, "Bob");
      String tid = pending.tradeId();
      check("PENDING".equals(pending.status()), "target auth invite pending");

      // Third-party Carol (id=3) cannot accept or reject Alice's invite to Bob.
      expectFail(() -> svc.answerTrade(3L, tid, true), "third-party accept rejected");
      expectFail(() -> svc.answerTrade(3L, tid, false), "third-party reject rejected");
      var stillPending = svc.getSession(tid);
      check("PENDING".equals(stillPending.status()) && stillPending.partnerId() == 0L,
          "session stays PENDING after third-party IDOR attempts");
      check(gold(db, 1L) == aliceGold0 && gold(db, 2L) == bobGold0 && gold(db, 3L) == carolGold0,
          "gold unchanged after IDOR attempts");
      check(scalar(db, "SELECT dia FROM game_character WHERE id=1") == aliceDia0
          && scalar(db, "SELECT dia FROM game_character WHERE id=2") == bobDia0
          && scalar(db, "SELECT dia FROM game_character WHERE id=3") == carolDia0,
          "dia unchanged after IDOR attempts");
      check(scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory") == totalItems0,
          "inventory unchanged after IDOR attempts");

      // Blank target_name in legacy dirty row must also be rejected for any responder.
      exec(db, "UPDATE trade_sessions SET target_name='   ' WHERE trade_id='" + tid + "'");
      expectFail(() -> svc.answerTrade(2L, tid, true), "blank target_name accept rejected");
      expectFail(() -> svc.answerTrade(2L, tid, false), "blank target_name reject rejected");
      exec(db, "UPDATE trade_sessions SET target_name='Bob' WHERE trade_id='" + tid + "'");

      // Intended target Bob accepts, trades gold/dia + items, and settles with full conservation.
      var opened = svc.answerTrade(2L, tid, true);
      check("OPEN".equals(opened.status()) && opened.partnerId() == 2L, "intended target Bob accepted");
      svc.putItem(1L, tid, 0, 0, 1, 1001L);
      svc.putItem(2L, tid, 0, 0, 1, 2001L);
      svc.putCurrencyOffer(1L, tid, 200L, 40L);
      svc.putCurrencyOffer(2L, tid, 50L, 20L);
      var confirmed = svc.firstConfirm(1L, tid, svc.getSession(tid).version());
      var res = svc.secondConfirmAndSettle(2L, tid, confirmed.version());
      check("COMMITTED".equals(res.status()) && res.itemsMovedToInitiator() == 1
          && res.itemsMovedToPartner() == 1, "authorized trade settled");
      check(res.diaFee() == 3L, "authorized trade dia fee=3");
      check(res.initiatorGoldAfter() == aliceGold0 - 150L && res.partnerGoldAfter() == bobGold0 + 150L,
          "authorized trade gold conserved");
      check(res.initiatorDiaAfter() == aliceDia0 - 21L && res.partnerDiaAfter() == bobDia0 + 18L,
          "authorized trade dia conserved after fee");
      check(scalar(db, "SELECT COALESCE(SUM(gold),0) FROM game_character") == totalGold0,
          "global gold conserved after authorized trade");
      check(scalar(db, "SELECT COALESCE(SUM(dia),0) FROM game_character") + res.diaFee() == totalDia0,
          "global dia + fee conserved after authorized trade");
      check(scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory") == totalItems0,
          "global items conserved after authorized trade");
      check(gold(db, 3L) == carolGold0 && scalar(db, "SELECT dia FROM game_character WHERE id=3") == carolDia0,
          "third-party Carol untouched");
      check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 2L,
          "1001 moved to Bob");
      check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001") == 1L,
          "2001 moved to Alice");
    }
  }

  private static void testTradeConcurrentAndCrashRecovery(Database db) throws Exception {
    var svc = new TradeTransactionService(db, java.time.Clock.systemUTC(), 0L);
    var s = svc.beginOpenTrade(1L, 2L, "Bob");
    svc.putItem(1L, s.tradeId(), 3, 0, 3, 0L);
    svc.putCurrency(1L, s.tradeId(), "GOLD", 200L);
    var confirmed = svc.firstConfirm(1L, s.tradeId(), svc.getSession(s.tradeId()).version());
    var gate = new CountDownLatch(1);
    var wins = new AtomicInteger();
    var losses = new AtomicInteger();
    try (var pool = Executors.newFixedThreadPool(2)) {
      String tid = s.tradeId();
      int confirmedVer = confirmed.version();
      var f1 = pool.submit(() -> raceSettle(svc, tid, confirmedVer, gate, wins, losses));
      var f2 = pool.submit(() -> raceSettle(svc, tid, confirmedVer, gate, wins, losses));
      gate.countDown();
      f1.get();
      f2.get();
    }
    check(wins.get() == 1 && losses.get() == 1, "concurrent settle exactly-once");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 4600L, "Alice gold after concurrent trade");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 5400L, "Bob gold after concurrent trade");
    long bobGold = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    var crash = svc.beginOpenTrade(2L, 3L, "Carol");
    svc.putItem(2L, crash.tradeId(), 0, 0, 1, 1001L);
    svc.putCurrency(2L, crash.tradeId(), "GOLD", 150L);
    svc.putCurrency(2L, crash.tradeId(), "DIA", 50L);
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE item_serial=1001") == 0L, "in escrow before crash");
    var rec1 = TradeTransactionService.recoverPendingEscrows(db);
    check(rec1.sessionsRolledBack() == 1 && rec1.itemsReturned() == 1
        && rec1.goldReturned() == 150L && rec1.diaReturned() == 50L, "crash recovered");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 2L, "1001 restored to Bob");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == bobGold, "Bob gold restored");
    var rec2 = TradeTransactionService.recoverPendingEscrows(db);
    check(rec2.sessionsRolledBack() == 0 && rec2.itemsReturned() == 0, "recovery idempotent");
  }

  private static void raceSettle(
      TradeTransactionService svc, String tid, int expectedVersion,
      CountDownLatch gate, AtomicInteger wins, AtomicInteger losses) {
    try {
      gate.await();
      svc.secondConfirmAndSettle(2L, tid, expectedVersion);
      wins.incrementAndGet();
    } catch (Exception ex) {
      losses.incrementAndGet();
    }
  }

  private static void testCrossPlayerMailAndFullBagRollback(Database db) throws Exception {
    check(!db.solo().enabled(), "running in non-SOLO mode");
    var mail = new MailService(db);
    mail.creditQuartz(1L, 500L);
    check(mail.getQuartz(1L) == 500L, "Alice quartz funded");
    expectFail(
        () -> mail.sendMail(1L, "Bob", "Bad", "bound", 0, 0, 0, List.of(new AttachmentSpec(0, 1, 1))),
        "bound item mail rejected");
    var sent = mail.sendMail(
        1L, "Bob", "Gift", "Enjoy!", 250L, 120L, 80L, List.of(new AttachmentSpec(0, 0, 1)));
    check(sent.goldAfter() == 4350L && sent.diaAfter() == 680L && sent.quartzAfter() == 420L, "sender escrowed");
    var bobInbox = mail.listDetailed(2L);
    check(bobInbox.size() == 1 && "Alice".equals(bobInbox.getFirst().senderName()), "non-SOLO inbox has mail");
    check(bobInbox.getFirst().dia() == 120L && bobInbox.getFirst().quartz() == 80L, "dia and quartz visible");
    check(bobInbox.getFirst().attachments().size() == 1, "attachment visible");
    byte[] wire = org.jfzr.economy.MailSync.headersDetailed(bobInbox);
    var reader = new PacketReader(wire);
    check(reader.u32() == 0L, "header Result=0");
    check(!MailInboxSync.onPacket(null, null, new Packet(0x1234, new byte[0])), "wrong opcode ignored");
    var mailId = bobInbox.getFirst().message().id();
    expectFail(() -> mail.remove(2L, mailId), "delete unclaimed rejected");
    // Fill Bob's remaining EQUIPMENT_TAB slots (1..31; slot 0 holds 1001) to trigger full-bag rollback.
    for (int slot = 1; slot < 32; slot++) {
      exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
          + "VALUES(2," + (900 + slot) + "," + slot + "," + (9000 + slot)
          + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0)");
    }
    long bobG0 = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    long bobD0 = scalar(db, "SELECT dia FROM game_character WHERE id=2");
    expectFail(() -> mail.claimDetailed(2L, mailId), "full bag rolls back claim");
    check(scalar(db, "SELECT claimed FROM track2_mail WHERE id=" + mailId) == 0L, "mail still unclaimed");
    check(mailLedgerTxCount(db, 2L, mailId) == 1L, "full-bag rollback keeps only send tx");
    check(mailEscrowNet(db, 2L, mailId) == 371L, "full-bag rollback keeps gold+dia+item escrow open");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == bobG0, "Bob gold unchanged after rollback");
    check(scalar(db, "SELECT dia FROM game_character WHERE id=2") == bobD0, "Bob dia unchanged after rollback");
    check(mail.getQuartz(2L) == 0L, "Bob quartz unchanged after rollback");
    exec(db, "DELETE FROM character_inventory WHERE character_id=2 AND item_serial=9031");
    var claimed = mail.claimDetailed(2L, mailId);
    check(mailLedgerTxCount(db, 2L, mailId) == 2L, "retry claim records settlement tx");
    check(mailJournalRowCount(db, 2L, mailId) == 12L, "retry claim completes 12 gold+dia+item journal legs");
    check(mailEscrowNet(db, 2L, mailId) == 0L, "retry claim zeros escrow balance");
    check(claimed.gold() == bobG0 + 250L && claimed.dia() == bobD0 + 120L
        && claimed.quartz() == 80L, "claimed all currencies");
    check(claimed.grants().size() == 1, "claimed 1 item");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001") == 2L, "2001 returned to Bob");
    check(scalar(db, "SELECT enhance_level FROM character_inventory WHERE item_serial=2001") == 3L, "enhance preserved in mail");
    expectFail(() -> mail.claimDetailed(2L, mailId), "double claim rejected");
    mail.remove(2L, mailId);
    check(mail.list(2L).isEmpty(), "claimed mail deleted");
    exec(db, "DELETE FROM character_inventory WHERE character_id=2 AND item_serial>=9000");
  }

  private static void testAuctionFullCategoriesAndAccounting(Database db) throws Exception {
    check(Phase9Auction.isEnabled(), "auction enabled by default");
    System.setProperty(Phase9Auction.AUCTION_ENABLED_PROP, "false");
    check(!Phase9Auction.isEnabled(), "auction disable property respected");
    expectFail(() -> Phase9Auction.listItem(db, 1L, 4, 0, 1, 500L, 0L, 1, 1000L), "disabled rejects list");
    System.clearProperty(Phase9Auction.AUCTION_ENABLED_PROP);
    // Reject bound, account-bound, quest, and equipped items.
    expectFail(() -> Phase9Auction.listItem(db, 1L, 0, 1, 1, 500L, 0L, 1, 1000L), "bound equip rejected");
    expectFail(() -> Phase9Auction.listItem(db, 1L, 3, 1, 1, 500L, 0L, 1, 1000L), "account-bound rejected");
    expectFail(() -> Phase9Auction.listItem(db, 1L, 2, 0, 1, 500L, 0L, 1, 1000L), "quest item rejected");
    expectFail(() -> Phase9Auction.listItem(db, 1L, 0, 2, 1, 500L, 0L, 1, 1000L), "equipped rejected");
    // List across ALL categories: equipment (Bob's enhanced 1001), avatar, consumable, material.
    var equipList = Phase9Auction.listItem(db, 2L, 0, 0, 1, 1000L, 200L, 1, 1000L);
    var avatarList = Phase9Auction.listItem(db, 1L, 4, 0, 1, 800L, 0L, 1, 1000L);
    var consumeList = Phase9Auction.listItem(db, 1L, 1, 0, 2, 400L, 0L, 1, 1000L);
    var matList = Phase9Auction.listItem(db, 1L, 3, 0, 2, 300L, 100L, 1, 1000L);
    check(equipList.enhanceLevel() == 7 && "ACTIVE".equals(equipList.status()), "equipment listed with enhance");
    check("ACTIVE".equals(avatarList.status()) && "ACTIVE".equals(consumeList.status())
        && "ACTIVE".equals(matList.status()), "avatar/consume/material listed");
    check(Phase9Auction.listActive(db, "", 50).size() == 4, "4 active listings");
    // Bidding, outbid refund, buyout fee & refund, cancel guard.
    long b1 = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long b2 = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    long b3 = scalar(db, "SELECT gold FROM game_character WHERE id=3");
    Phase9Auction.placeBid(db, 1L, equipList.listingId(), 300L, 1010L);
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == b1 - 300L, "bidder1 deducted");
    Phase9Auction.placeBid(db, 3L, equipList.listingId(), 500L, 1020L);
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == b1, "bidder1 refunded on outbid");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=3") == b3 - 500L, "bidder3 deducted");
    expectFail(() -> Phase9Auction.cancelListing(db, 2L, equipList.listingId(), 1030L),
        "cannot cancel with active bid");
    var sold = Phase9Auction.buyout(db, 1L, equipList.listingId(), 1040L);
    check("SOLD".equals(sold.status()) && sold.fee() == 50L && sold.netProceeds() == 950L, "fee=5% net=950");
    check(sold.refundedBidderId() == 3L && sold.refundedAmount() == 500L, "bidder3 refunded on buyout");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == b1 - 1000L, "buyer paid gross");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == b2 + 950L, "seller received net");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=3") == b3, "outbid bidder net zero");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 1L, "1001 moved to buyer");
    check(scalar(db, "SELECT enhance_level FROM character_inventory WHERE item_serial=1001") == 7L, "enhance preserved on buyout");
    check(scalar(db, "SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=" + equipList.listingId()) == 50L, "fee ledger recorded");
    var cancelled = Phase9Auction.cancelListing(db, 1L, avatarList.listingId(), 1050L);
    check("CANCELLED".equals(cancelled.status()), "avatar cancel ok");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1004") == 1L, "avatar returned");
  }

  private static void testAuctionExpiryViaMail(Database db) throws Exception {
    long c1 = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long c3 = scalar(db, "SELECT gold FROM game_character WHERE id=3");
    // Bid on Material listing (id=4), leave Consume listing (id=3) unbid.
    var active = Phase9Auction.listActive(db, "", 50);
    long consumeId = active.stream().filter(l -> "Consume_Potion_01".equals(l.itemId()))
        .findFirst().orElseThrow().listingId();
    long matId = active.stream().filter(l -> "Material_Ore_01".equals(l.itemId()))
        .findFirst().orElseThrow().listingId();
    Phase9Auction.placeBid(db, 3L, matId, 200L, 1100L);
    var rep = Phase9Auction.settleExpiredListings(db, 100_000L);
    check(rep.expiredReturned() == 1 && rep.wonSettled() == 1 && rep.totalFees() == 10L, "expiry counts & fee");
    check(Phase9Auction.settleExpiredListings(db, 100_000L).expiredReturned() == 0, "expiry idempotent");
    check("EXPIRED".equals(Phase9Auction.getListing(db, consumeId).status()), "unsold expired");
    check("SOLD".equals(Phase9Auction.getListing(db, matId).status()), "won bid sold");
    var mail = new MailService(db);
    var aliceMails = mail.listDetailed(1L);
    check(aliceMails.size() == 2, "Alice received expire return + proceeds mails");
    for (var message : aliceMails) {
      mail.claimDetailed(1L, message.message().id());
    }
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == c1 + 190L, "Alice received net proceeds via mail");
    var carolMails = mail.listDetailed(3L);
    check(carolMails.size() == 1, "Carol received won item mail");
    mail.claimDetailed(3L, carolMails.getFirst().message().id());
    check(scalar(db, "SELECT gold FROM game_character WHERE id=3") == c3 - 200L, "Carol paid winning bid");
    check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=3 AND item_id='Material_Ore_01'") == 2L, "Carol received won stack");
  }

  private static void testTradeUidCollisionSelfHealingAndRecoveryIsolation() throws Exception {
    testProbe2CollisionSettle();
    testProbe2CollisionCancel();
    testProbe2CollisionCrashRecoveryAndIsolation();
  }

  private static Database openProbe2Db(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB','ROLE'),(1,'CONSUME_TAB','ROLE'),(2,'QUEST_TAB','ROLE'),(3,'MATERIAL_TAB','ROLE'),(4,'AVATAR_TAB','ROLE')");
      st.execute("CREATE TABLE character_inventory_expansion (character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo (src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 32, 0)");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES (1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60),(3,'Carol',5000,1000,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES "
          + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1),"
          + "(14,'Bound_Sword_01','BIND_ON_PICKUP','EQUIPMENT_TAB','010101',60,'RARE',1)");
      // Seed baseline max item_serial=1000 so Alice's RewardInventory.give receives item_serial=1001.
      st.execute("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
          + "VALUES (2,1,0,1000,0,'Bound_Sword_01',14,'RARE',100.0,1,0,0)");
    }
    TradeTransactionService.installSchema(db);
    return db;
  }

  private static String setupProbe2Collision(Database db, TradeTransactionService svc) throws Exception {
    try (Connection conn = db.open()) {
      RewardInventory.give(conn, 1L, "Equip_Blade_01", 1);
    }
    check(scalar(db, "SELECT item_serial FROM character_inventory WHERE character_id=1 AND item_id='Equip_Blade_01'") == 1001L,
        "probe2 Alice reward gets item_serial=1001");
    assertProbe2Conservation(db, 15000L, 3000L, 0L, 2L, "before escrow");

    var open = svc.beginOpenTrade(1L, 2L, "Bob");
    String tradeId = open.tradeId();
    var esc = svc.putItem(1L, tradeId, 0, 0, 1, 1001L);
    check(esc.itemUid() == 1001L && esc.originUid() == 1001L, "probe2 Alice escrows 1001");
    svc.putCurrency(1L, tradeId, "GOLD", 500L);
    assertProbe2Conservation(db, 15000L, 3000L, 0L, 2L, "after escrow");

    try (Connection conn = db.open()) {
      RewardInventory.give(conn, 3L, "Equip_Blade_01", 1);
    }
    check(scalar(db, "SELECT item_serial FROM character_inventory WHERE character_id=3 AND item_id='Equip_Blade_01'") == 1002L,
        "probe2 monotonic allocator assigns Carol fresh item_serial=1002");
    // Simulate a legacy colliding UID=1001 row to verify escrow settle/cancel/recovery self-healing.
    exec(db, "UPDATE character_inventory SET item_serial=1001 WHERE character_id=3 AND item_id='Equip_Blade_01'");
    check(scalar(db, "SELECT item_serial FROM character_inventory WHERE character_id=3 AND item_id='Equip_Blade_01'") == 1001L,
        "probe2 Carol legacy row collides on item_serial=1001");
    assertProbe2Conservation(db, 15000L, 3000L, 0L, 3L, "after Carol collision");
    return tradeId;
  }

  private static void assertProbe2Conservation(
      Database db, long initGold, long initDia, long diaFee, long expectedItems, String stage)
      throws Exception {
    long totalGold = scalar(db, "SELECT COALESCE(SUM(gold),0) FROM game_character")
        + scalar(db, "SELECT COALESCE(SUM(amount),0) FROM trade_escrow_currency WHERE asset='GOLD' AND state='HELD'");
    long totalDia = scalar(db, "SELECT COALESCE(SUM(dia),0) FROM game_character")
        + scalar(db, "SELECT COALESCE(SUM(amount),0) FROM trade_escrow_currency WHERE asset='DIA' AND state='HELD'")
        + diaFee;
    long totalItems = scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory")
        + scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM trade_escrow_items WHERE state='HELD'");
    long rowCount = scalar(db, "SELECT COUNT(*) FROM character_inventory");
    long distinctUid = scalar(db,
        "SELECT COUNT(DISTINCT COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)),0),id)) FROM character_inventory");
    check(totalGold == initGold, "probe2 gold conserved " + stage);
    check(totalDia == initDia, "probe2 dia conserved " + stage);
    check(totalItems == expectedItems, "probe2 items conserved " + stage);
    check(distinctUid == rowCount, "probe2 inventory UIDs strictly unique " + stage);
  }

  private static void testProbe2CollisionSettle() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-probe2-settle-");
    try (Database db = openProbe2Db(dir.resolve("settle.db"))) {
      var svc = new TradeTransactionService(db);
      String tradeId = setupProbe2Collision(db, svc);
      exec(db, "UPDATE trade_sessions SET offer_updated_ms = 0 WHERE trade_id='" + tradeId + "'");
      var confirmed = svc.firstConfirm(1L, tradeId, svc.getSession(tradeId).version());
      var res = svc.secondConfirmAndSettle(2L, tradeId, confirmed.version());
      check("COMMITTED".equals(res.status()) && res.itemsMovedToPartner() == 1, "probe2 collision settle committed");
      check(res.initiatorGoldAfter() == 4500L && res.partnerGoldAfter() == 5500L, "probe2 settle gold moved");
      check(scalar(db, "SELECT item_serial_hi FROM character_inventory WHERE character_id=2 AND item_id='Equip_Blade_01'") == 0x50000000L,
          "probe2 Bob received high-segment UID");
      check(scalar(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=3 AND item_serial=1001 AND item_serial_hi=0") == 1L,
          "probe2 Carol 1001 untouched on settle");
      check(scalar(db, "SELECT origin_uid FROM trade_escrow_items WHERE trade_id='" + tradeId + "'") == 1001L,
          "probe2 settle origin_uid preserved");
      check(scalar(db, "SELECT COUNT(*) FROM trade_escrow_items WHERE state='HELD'") == 0L
          && scalar(db, "SELECT COUNT(*) FROM trade_escrow_currency WHERE state='HELD'") == 0L,
          "probe2 settle held escrow cleared");
      assertProbe2Conservation(db, 15000L, 3000L, res.diaFee(), 3L, "after settle");
    }
  }

  private static void testProbe2CollisionCancel() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-probe2-cancel-");
    try (Database db = openProbe2Db(dir.resolve("cancel.db"))) {
      var svc = new TradeTransactionService(db);
      String tradeId = setupProbe2Collision(db, svc);
      var cancelled = svc.cancelTrade(1L, tradeId);
      check("ROLLED_BACK".equals(cancelled.status()), "probe2 collision cancel rolled back");
      check(gold(db, 1L) == 5000L, "probe2 cancel Alice gold returned");
      check(scalar(db, "SELECT item_serial_hi FROM character_inventory WHERE character_id=1 AND item_id='Equip_Blade_01'") == 0x50000000L,
          "probe2 Alice received reallocated high-segment UID on cancel");
      check(scalar(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=3 AND item_serial=1001 AND item_serial_hi=0") == 1L,
          "probe2 Carol 1001 untouched on cancel");
      check(scalar(db, "SELECT origin_uid FROM trade_escrow_items WHERE trade_id='" + tradeId + "'") == 1001L,
          "probe2 cancel origin_uid preserved");
      check(scalar(db, "SELECT COUNT(*) FROM trade_escrow_items WHERE state='HELD'") == 0L
          && scalar(db, "SELECT COUNT(*) FROM trade_escrow_currency WHERE state='HELD'") == 0L,
          "probe2 cancel held escrow cleared");
      assertProbe2Conservation(db, 15000L, 3000L, 0L, 3L, "after cancel");
    }
  }

  private static void testProbe2CollisionCrashRecoveryAndIsolation() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-probe2-recover-");
    try (Database db = openProbe2Db(dir.resolve("recover.db"))) {
      var svc = new TradeTransactionService(db);
      String tradeId = setupProbe2Collision(db, svc);
      // Inject a separate corrupted pending session to verify per-session isolation during startup recovery.
      exec(db, "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,first_confirmer_id,version,created_at,updated_at) "
          + "VALUES('tr-corrupt-1',999999,2,'Bob','OPEN',0,0,1,1)");
      exec(db, "INSERT INTO trade_escrow_currency(trade_id,owner_id,asset,amount,state) "
          + "VALUES('tr-corrupt-1',999999,'GOLD',100,'HELD')");
      var rec = TradeTransactionService.recoverPendingEscrows(db);
      check(rec.sessionsRolledBack() == 1 && rec.itemsReturned() == 1
          && rec.goldReturned() == 500L && rec.diaReturned() == 0L,
          "probe2 crash recovery isolated corrupted session and recovered valid colliding trade");
      check("ROLLED_BACK".equals(svc.getSession(tradeId).status()), "probe2 recovered trade rolled back");
      check("OPEN".equals(svc.getSession("tr-corrupt-1").status()), "corrupted session skipped without crashing");
      check(gold(db, 1L) == 5000L, "probe2 recovery Alice gold returned");
      check(scalar(db, "SELECT item_serial_hi FROM character_inventory WHERE character_id=1 AND item_id='Equip_Blade_01'") == 0x50000000L,
          "probe2 Alice received reallocated high-segment UID on crash recovery");
      check(scalar(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=3 AND item_serial=1001 AND item_serial_hi=0") == 1L,
          "probe2 Carol 1001 untouched on crash recovery");
      check(scalar(db, "SELECT origin_uid FROM trade_escrow_items WHERE trade_id='" + tradeId + "'") == 1001L,
          "probe2 recovery origin_uid preserved");
      check(scalar(db, "SELECT COUNT(*) FROM trade_escrow_items WHERE trade_id='" + tradeId + "' AND state='HELD'") == 0L
          && scalar(db, "SELECT COUNT(*) FROM trade_escrow_currency WHERE trade_id='" + tradeId + "' AND state='HELD'") == 0L,
          "probe2 recovery held escrow cleared");
      // Remove synthetic corrupted row before verifying Alice/Bob/Carol global conservation.
      exec(db, "DELETE FROM trade_escrow_currency WHERE trade_id='tr-corrupt-1'");
      assertProbe2Conservation(db, 15000L, 3000L, 0L, 3L, "after crash recovery");
    }
  }

  private static void testMixedMailDoubleEntryConservation(Database db) throws Exception {
    var mail = new MailService(db);
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES "
        + "(1,701,10,7001,0,'Consume_Potion_01',12,'MIDDLE',0.0,1,0,1),"
        + "(1,702,11,7002,0,'Consume_Potion_01',12,'MIDDLE',0.0,1,0,1),"
        + "(1,703,12,7003,0,'Consume_Potion_01',12,'MIDDLE',0.0,1,0,1),"
        + "(1,704,13,7004,0,'Consume_Potion_01',12,'MIDDLE',0.0,1,0,1)");
    long totalGold0 = scalar(db, "SELECT sum(gold) FROM game_character WHERE id IN (1,2)");
    long totalDia0 = scalar(db, "SELECT sum(dia) FROM game_character WHERE id IN (1,2)");
    long totalQuartz0 = mail.getQuartz(1L) + mail.getQuartz(2L);
    long totalItems0 = scalar(db, "SELECT count(*) FROM character_inventory WHERE item_serial IN (7001,7002,7003,7004)");
    long pureGoldId = mail.sendMail(1L, "Bob", "PureGold", "400g", 400L, 0L, 0L, List.of()).mailId();
    long goldItemId = mail.sendMail(1L, "Bob", "GoldItem", "400g+1i", 400L, 0L, 0L,
        List.of(new AttachmentSpec(1, 10, 1))).mailId();
    long goldCurrId = mail.sendMail(1L, "Bob", "GoldCurr", "400g+50d+30q", 400L, 50L, 30L, List.of()).mailId();
    long pureItemId = mail.sendMail(1L, "Bob", "PureItem", "0g+1i", 0L, 0L, 0L,
        List.of(new AttachmentSpec(1, 11, 1))).mailId();
    mail.claimDetailed(2L, pureGoldId);
    check(mailLedgerTxCount(db, 2L, pureGoldId) == 2L, "pure gold mail tx count=2");
    check(mailJournalRowCount(db, 2L, pureGoldId) == 4L, "pure gold mail journal rows=4");
    check(mailEscrowNet(db, 2L, pureGoldId) == 0L, "pure gold mail escrow zeroed");
    mail.claimDetailed(2L, goldItemId);
    check(mailLedgerTxCount(db, 2L, goldItemId) == 2L, "gold+item mail tx count=2");
    check(mailJournalRowCount(db, 2L, goldItemId) == 8L, "gold+item mail journal rows=8");
    check(mailEscrowNet(db, 2L, goldItemId) == 0L, "gold+item mail escrow zeroed");
    mail.claimDetailed(2L, goldCurrId);
    check(mailLedgerTxCount(db, 2L, goldCurrId) == 2L, "gold+dia mail tx count=2");
    check(mailJournalRowCount(db, 2L, goldCurrId) == 8L, "gold+dia mail journal rows=8");
    check(mailEscrowNet(db, 2L, goldCurrId) == 0L, "gold+dia mail escrow zeroed");
    mail.claimDetailed(2L, pureItemId);
    check(mailLedgerTxCount(db, 2L, pureItemId) == 2L, "pure-item mail writes send+claim tx");
    check(mailJournalRowCount(db, 2L, pureItemId) == 4L, "pure-item mail writes 4 journal legs");
    check(mailEscrowNet(db, 2L, pureItemId) == 0L, "pure-item mail escrow zeroed");
    testMixedMailLegacyCompatibility(db, mail);
    check(scalar(db, "SELECT sum(gold) FROM game_character WHERE id IN (1,2)") == totalGold0, "gold conserved");
    check(scalar(db, "SELECT sum(dia) FROM game_character WHERE id IN (1,2)") == totalDia0, "dia conserved");
    check(mail.getQuartz(1L) + mail.getQuartz(2L) == totalQuartz0, "quartz conserved");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE item_serial IN (7001,7002,7003,7004)")
        == totalItems0, "items conserved");
  }

  private static void testMixedMailLegacyCompatibility(Database db, MailService mail) throws Exception {
    long unbookedId;
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try {
      unbookedId = mail.sendMail(1L, "Bob", "LegacyMixed", "pre-fix", 150L, 10L, 0L,
          List.of(new AttachmentSpec(1, 12, 1))).mailId();
    } finally {
      System.clearProperty("jfzr.ledger.legacyFallback");
    }
    mail.claimDetailed(2L, unbookedId);
    check(mailLedgerTxCount(db, 2L, unbookedId) == 0L, "legacy unbooked mixed mail claims without ledger");
    long bookedId = mail.sendMail(1L, "Bob", "FallbackSettle", "booked", 150L, 10L, 0L,
        List.of(new AttachmentSpec(1, 13, 1))).mailId();
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try {
      mail.claimDetailed(2L, bookedId);
    } finally {
      System.clearProperty("jfzr.ledger.legacyFallback");
    }
    check(mailLedgerTxCount(db, 2L, bookedId) == 2L, "booked mixed mail settles under legacyFallback");
    check(mailJournalRowCount(db, 2L, bookedId) == 12L, "booked mixed mail has 12 legs under legacyFallback");
    check(mailEscrowNet(db, 2L, bookedId) == 0L, "booked mixed mail escrow zeroed under legacyFallback");
  }

  private static long mailLedgerTxCount(Database db, long recipient, long mailId) throws Exception {
    return scalar(db, "SELECT count(*) FROM economy_ledger_tx WHERE request_key IN ("
        + "'ordinary-mail:send:" + recipient + ":" + mailId + "',"
        + "'ordinary-mail:claim:" + recipient + ":" + mailId + "')");
  }

  private static long mailJournalRowCount(Database db, long recipient, long mailId) throws Exception {
    return scalar(db, "SELECT count(*) FROM economy_double_entry_journal j "
        + "JOIN economy_ledger_tx t ON t.tx_id=j.tx_id WHERE t.request_key IN ("
        + "'ordinary-mail:send:" + recipient + ":" + mailId + "',"
        + "'ordinary-mail:claim:" + recipient + ":" + mailId + "')");
  }

  private static long mailEscrowNet(Database db, long recipient, long mailId) throws Exception {
    String escrow = "escrow:mail:" + recipient + ":" + mailId;
    return scalar(db, "SELECT coalesce(sum(CASE WHEN sink_account='" + escrow + "' AND side=1 THEN delta_amount "
        + "WHEN source_account='" + escrow + "' AND side=-1 THEN delta_amount ELSE 0 END),0) "
        + "FROM economy_double_entry_journal");
  }

  private static void testEscrowEnchantAndPityPreservation(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      EnchantService.ensureSchema(conn);
      st.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing("
          + "instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,"
          + "character_id INTEGER NOT NULL, misses INTEGER NOT NULL CHECK(misses BETWEEN 0 AND 10))");
      st.execute("CREATE TABLE IF NOT EXISTS economy_enhance_pity("
          + "instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,"
          + "item_uid INTEGER NOT NULL UNIQUE, level INTEGER NOT NULL CHECK(level BETWEEN 0 AND 20),"
          + "misses INTEGER NOT NULL CHECK(misses BETWEEN 0 AND 100)) STRICT");
    }
    long uid = 3001L;
    int aliceSlot = freeEquipSlot(db, 1L);
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
        + "VALUES(1," + (300 + aliceSlot) + "," + aliceSlot + "," + uid
        + ",0,'Equip_Blade_01',10,'RARE',92.5,1,0,0,7,'CRIT+5')");
    long origInvId = scalar(db, "SELECT id FROM character_inventory WHERE item_serial=" + uid);
    exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
        + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at) "
        + "VALUES(1," + origInvId + ",0,'ENCH_ATK_7','SCROLL_ATK_7','RARE','ATK','PLUS',42.5,0.125,77,1700000123)");
    exec(db, "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(" + origInvId + ",1,4)");
    exec(db, "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES("
        + origInvId + "," + uid + ",7,4)");

    // 1. Mail channel: send -> snapshot check -> full-bag rollback -> claim -> assert restoration.
    var mail = new MailService(db);
    var sent = mail.sendMail(1L, "Bob", "EnchantedBlade", "With enchant & pity", 0L, 0L, 0L,
        List.of(new AttachmentSpec(0, aliceSlot, 1)));
    assertSnapshotHeld(db, uid, "mail escrow");
    for (int slot = 0; slot < 32; slot++) {
      if (scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2 AND tab=0 AND equipped=0 AND slot_index=" + slot) == 0L) {
        exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
            + "VALUES(2," + (950 + slot) + "," + slot + "," + (9500 + slot)
            + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0)");
      }
    }
    expectFail(() -> mail.claimDetailed(2L, sent.mailId()), "full bag mail claim rolls back with snapshot intact");
    assertSnapshotHeld(db, uid, "mail full-bag rollback");
    exec(db, "DELETE FROM character_inventory WHERE character_id=2 AND item_serial>=9500 AND slot_index="
        + scalar(db, "SELECT max(slot_index) FROM character_inventory WHERE character_id=2 AND item_serial>=9500"));
    mail.claimDetailed(2L, sent.mailId());
    long bobInvId = assertEquipmentPreserved(db, uid, 2L, origInvId, "mail claim");
    exec(db, "DELETE FROM character_inventory WHERE character_id=2 AND item_serial>=9500");

    // 2. Trade channel: cancel return + double-confirm settlement with conservation checks.
    var trade = new TradeTransactionService(db);
    long goldBeforeTrade = totalGold(db);
    int bobSlot = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + bobInvId);
    var cancelSession = trade.beginOpenTrade(2L, 1L, "Alice");
    trade.putItem(2L, cancelSession.tradeId(), 0, bobSlot, 1, uid);
    assertSnapshotHeld(db, uid, "trade cancel escrow");
    trade.cancelTrade(2L, cancelSession.tradeId());
    long bobReturnedId = assertEquipmentPreserved(db, uid, 2L, bobInvId, "trade cancel return");
    check(totalGold(db) == goldBeforeTrade, "trade cancel gold conserved");

    int bobSlot2 = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + bobReturnedId);
    var settleSession = trade.beginOpenTrade(2L, 1L, "Alice");
    trade.putItem(2L, settleSession.tradeId(), 0, bobSlot2, 1, uid);
    trade.putCurrency(2L, settleSession.tradeId(), "GOLD", 100L);
    trade.putCurrency(1L, settleSession.tradeId(), "GOLD", 50L);
    assertSnapshotHeld(db, uid, "trade settle escrow");
    exec(db, "UPDATE trade_sessions SET offer_updated_ms = 0 WHERE trade_id='" + settleSession.tradeId() + "'");
    var confirmed = trade.firstConfirm(2L, settleSession.tradeId(),
        trade.getSession(settleSession.tradeId()).version());
    trade.secondConfirmAndSettle(1L, settleSession.tradeId(), confirmed.version());
    long aliceInvId = assertEquipmentPreserved(db, uid, 1L, bobReturnedId, "trade settle");
    check(totalGold(db) == goldBeforeTrade, "trade settle gold conserved");

    // 3. Auction channel: cancel return + buyout settlement with fee & conservation checks.
    int aliceSlot2 = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + aliceInvId);
    var cancelListing = Phase9Auction.listItem(db, 1L, 0, aliceSlot2, 1, 1000L, 0L, 1, 2000L);
    assertSnapshotHeld(db, uid, "auction cancel escrow");
    Phase9Auction.cancelListing(db, 1L, cancelListing.listingId(), 2010L);
    long aliceReturnedId = assertEquipmentPreserved(db, uid, 1L, aliceInvId, "auction cancel return");

    long goldBeforeAuction = totalGold(db);
    int aliceSlot3 = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + aliceReturnedId);
    var buyListing = Phase9Auction.listItem(db, 1L, 0, aliceSlot3, 1, 1000L, 0L, 1, 2020L);
    assertSnapshotHeld(db, uid, "auction buyout escrow");
    var sold = Phase9Auction.buyout(db, 3L, buyListing.listingId(), 2030L);
    long carolInvId = assertEquipmentPreserved(db, uid, 3L, aliceReturnedId, "auction buyout");
    check(totalGold(db) + sold.fee() == goldBeforeAuction, "auction buyout gold+fee conserved");

    // 4. Guardrails: existing snapshot UID collision rejected; partial stack split creates no snapshot.
    exec(db, "INSERT INTO economy_escrow_pity(item_uid,old_misses,ledger_level,ledger_misses) VALUES("
        + uid + ",1,1,1)");
    int carolSlot = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + carolInvId);
    expectFail(() -> Phase9Auction.listItem(db, 3L, 0, carolSlot, 1, 1000L, 0L, 1, 2040L),
        "duplicate escrow snapshot UID rejected");
    exec(db, "DELETE FROM economy_escrow_pity WHERE item_uid=" + uid);
    check(scalar(db, "SELECT id FROM character_inventory WHERE item_serial=" + uid) == carolInvId,
        "collision rollback keeps original inventory row");
    check(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=" + carolInvId) == 1L,
        "collision rollback keeps enchant");
    check(scalar(db, "SELECT misses FROM solo_enhance_blessing WHERE instance_id=" + carolInvId) == 4L,
        "collision rollback keeps solo pity");
    check(scalar(db, "SELECT misses FROM economy_enhance_pity WHERE instance_id=" + carolInvId) == 4L,
        "collision rollback keeps ledger pity");

    // Partial stack split on Alice's remaining Material_Ore_01 stack (count < held) must not touch snapshots.
    int matSlot = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE character_id=1 AND tab=3 AND item_id='Material_Ore_01'");
    var splitList = Phase9Auction.listItem(db, 1L, 3, matSlot, 1, 200L, 0L, 1, 2050L);
    check(scalar(db, "SELECT count(*) FROM economy_escrow_enchants") == 0L
        && scalar(db, "SELECT count(*) FROM economy_escrow_pity") == 0L,
        "partial stack split leaves escrow metadata snapshots empty");
    Phase9Auction.cancelListing(db, 1L, splitList.listingId(), 2060L);
  }

  private static int freeEquipSlot(Database db, long characterId) throws Exception {
    for (int slot = 0; slot < 32; slot++) {
      if (scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=" + characterId
          + " AND tab=0 AND equipped=0 AND slot_index=" + slot) == 0L) {
        return slot;
      }
    }
    throw new AssertionError("No free equipment slot for character " + characterId);
  }

  private static long totalGold(Database db) throws Exception {
    return scalar(db, "SELECT SUM(gold) FROM game_character");
  }

  private static void assertSnapshotHeld(Database db, long uid, String phase) throws Exception {
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE item_serial=" + uid) == 0L,
        phase + ": item removed from inventory");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_enchants WHERE item_uid=" + uid) == 1L,
        phase + ": enchant snapshot held");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_pity WHERE item_uid=" + uid
        + " AND old_misses=4 AND ledger_level=7 AND ledger_misses=4") == 1L,
        phase + ": pity snapshot held");
    check(scalar(db, "SELECT count(*) FROM character_item_enchants") == 0L,
        phase + ": no orphan enchants in main table");
    check(scalar(db, "SELECT count(*) FROM solo_enhance_blessing") == 0L,
        phase + ": solo pity cascaded on extract");
    check(scalar(db, "SELECT count(*) FROM economy_enhance_pity") == 0L,
        phase + ": ledger pity cascaded on extract");
  }

  private static long assertEquipmentPreserved(
      Database db, long uid, long expectedOwner, long previousInvId, String phase) throws Exception {
    long newInvId = scalar(db, "SELECT id FROM character_inventory WHERE item_serial=" + uid);
    check(newInvId > 0L && newInvId != previousInvId, phase + ": new inventory row id assigned");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE item_serial=" + uid) == 1L,
        phase + ": item UID unique");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE id=" + newInvId) == expectedOwner,
        phase + ": owner updated");
    check(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=" + newInvId
        + " AND character_id=" + expectedOwner
        + " AND slot_index=0 AND enchant_id='ENCH_ATK_7' AND scroll_item_id='SCROLL_ATK_7'"
        + " AND grade='RARE' AND stat_key='ATK' AND increase_type='PLUS'"
        + " AND stat_value=42.5 AND relative_rate=0.125 AND market_product_id=77 AND applied_at=1700000123") == 1L,
        phase + ": enchant restored identically");
    check(scalar(db, "SELECT count(*) FROM character_item_enchants e "
        + "LEFT JOIN character_inventory i ON i.id=e.inventory_id WHERE i.id IS NULL") == 0L,
        phase + ": zero orphaned enchants");
    check(scalar(db, "SELECT count(*) FROM character_item_enchants") == 1L,
        phase + ": total enchant count conserved");
    check(scalar(db, "SELECT count(*) FROM solo_enhance_blessing WHERE instance_id=" + newInvId
        + " AND character_id=" + expectedOwner + " AND misses=4") == 1L,
        phase + ": solo_enhance_blessing restored");
    check(scalar(db, "SELECT count(*) FROM solo_enhance_blessing") == 1L,
        phase + ": total solo_enhance_blessing conserved");
    check(scalar(db, "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=" + newInvId
        + " AND item_uid=" + uid + " AND level=7 AND misses=4") == 1L,
        phase + ": economy_enhance_pity restored");
    check(scalar(db, "SELECT count(*) FROM economy_enhance_pity") == 1L,
        phase + ": total economy_enhance_pity conserved");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_enchants WHERE item_uid=" + uid) == 0L,
        phase + ": enchant snapshot cleared");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_pity WHERE item_uid=" + uid) == 0L,
        phase + ": pity snapshot cleared");
    return newInvId;
  }

  private static void testFallbackTradeTradabilityAndEscrowDia() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-phase-d-fallback-");
    try (Database db = new Database(dir.resolve("fallback.db").toString(), SoloBalance.VANILLA)) {
      try {
        initSchema(db);
        exec(db, "ALTER TABLE game_character ADD COLUMN updated_at TEXT");
        exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,expire_time) "
            + "VALUES (1,20,5,1099,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0,'2027-01-01 00:00:00')");
        Session alice = fallbackSession(1, "Alice");
        Session bob = fallbackSession(2, "Bob");
        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        long gA0 = gold(db, 1L);
        long gB0 = gold(db, 2L);
        long dA0 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
        long dB0 = scalar(db, "SELECT dia FROM game_character WHERE id=2");
        int[][] prohibited = {{0, 1, 1002}, {2, 0, 1007}, {0, 5, 1099}};
        for (int[] item : prohibited) {
          check(P12StockSaveBridge.resolveStockItemUidBySlot(dao, 1, item[0], item[1]) == -1L,
              "findSlotUid rejects prohibited uid=" + item[2]);
          dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
          dispatchFallback(db, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
          dispatchFallback(db, alice, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, item[0], item[1], 1));
          check(P12SocialService.currentTrade(1).itemsA().isEmpty(),
              "fallback router rejects prohibited uid=" + item[2]);
          String blockedTid = P12SocialService.currentTrade(1).tradeId();
          int blockedVer = fallbackOfferVersion(blockedTid);
          dispatchFallback(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(blockedVer));
          int blockedLockedVer = fallbackOfferVersion(blockedTid);
          check(dispatchResult(db, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32s(blockedLockedVer)) != 0,
              "fallback commit rejected after blocked uid=" + item[2]);
          String tid = "phase-d-blocked-" + item[2];
          var before = new P12SocialService.TradeEscrowState(
              tid, 1, 2, "Bob", 100, 40, 50, 20, Set.of((long) item[2]), Set.of(), "LOCKED");
          var after = new P12SocialService.TradeEscrowState(
              tid, 1, 2, "Bob", 50, 20, 100, 40, Set.of(), Set.of((long) item[2]), "COMMITTED");
          dao.upsertTradeEscrow(tid, 1, 2, 100, 50, 40, 20, "" + item[2], "", "LOCKED");
          check(P12StockSaveBridge.commitBilateralTradeAtomic(dao, before, after, "", "" + item[2])
              == P12StockSaveBridge.Outcome.REJECTED, "direct fallback commit rejects uid=" + item[2]);
        }
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1002") == 1L, "Bound_Sword_01 owner=1");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1007") == 1L, "Quest_Key_01 owner=1");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1099") == 1L, "timed Equip_Blade_01 owner=1");
        check(gold(db, 1L) == gA0 && gold(db, 2L) == gB0 && gold(db, 1L) + gold(db, 2L) == gA0 + gB0, "gold conserved");
        long dA1 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
        long dB1 = scalar(db, "SELECT dia FROM game_character WHERE id=2");
        check(dA1 == dA0 && dB1 == dB0 && dA1 + dB1 == dA0 + dB0, "dia conserved");

        // Legal fallback trade with both gold and dia + escrow ledger check
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        check(P12SocialService.currentTrade(1).itemsA().contains(1001L)
            && P12SocialService.currentTrade(1).itemsB().contains(2001L), "legal items escrowed");
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(300, 200));
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_PUT_GOLD, u32s(100, 40));
        String tradeId = P12SocialService.currentTrade(1).tradeId();
        int legalVer = fallbackOfferVersion(tradeId);
        rewindFallbackOfferUpdatedMs(tradeId, 5000L);
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(legalVer));
        int legalLockedVer = fallbackOfferVersion(tradeId);
        check(scalar(db, "SELECT count(*) FROM p12_trade_escrow WHERE trade_id='" + tradeId
            + "' AND state='LOCKED' AND dia_a=200 AND dia_b=40") == 1L, "locked dia persisted");
        check(dispatchResult(db, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32s(legalLockedVer)) == 0,
            "legal fallback commit");
        check(scalar(db, "SELECT count(*) FROM p12_trade_escrow WHERE trade_id='" + tradeId
            + "' AND state='COMMITTED' AND dia_a=40 AND dia_b=200") == 1L, "committed dia persisted");
        long gA2 = gold(db, 1L);
        long gB2 = gold(db, 2L);
        long dA2 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
        long dB2 = scalar(db, "SELECT dia FROM game_character WHERE id=2");
        long diaFee = (200L / 20L) + (40L / 20L);
        check(gA2 + gB2 == gA0 + gB0 && gA2 == gA0 - 200L && gB2 == gB0 + 200L, "legal gold conserved");
        check(dA2 + dB2 + diaFee == dA0 + dB0 && dA2 == dA0 - 200L + 38L && dB2 == dB0 - 40L + 190L, "legal dia conserved");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 2L, "1001 swapped to Bob");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001") == 1L, "2001 swapped to Alice");

        // Tampered dia_a rejection
        String tamperTid = "phase-d-tamper-dia";
        var tBefore = new P12SocialService.TradeEscrowState(tamperTid, 1, 2, "Bob", 50, 60, 20, 40, Set.of(), Set.of(), "LOCKED");
        var tAfter = new P12SocialService.TradeEscrowState(tamperTid, 1, 2, "Bob", 20, 40, 50, 60, Set.of(), Set.of(), "COMMITTED");
        dao.upsertTradeEscrow(tamperTid, 1, 2, 50, 20, 60, 40, "", "", "LOCKED");
        exec(db, "UPDATE p12_trade_escrow SET dia_a=61 WHERE trade_id='" + tamperTid + "'");
        try (Connection conn = db.open()) {
          expectFail(() -> new TradeJournal(conn, tBefore, tAfter, null), "TradeJournal rejects tampered dia_a");
        }
        check(P12StockSaveBridge.commitBilateralTradeAtomic(dao, tBefore, tAfter, "", "")
            == P12StockSaveBridge.Outcome.REJECTED, "tampered dia_a rejected");
        check(scalar(db, "SELECT dia FROM game_character WHERE id=1") == dA2
            && scalar(db, "SELECT dia FROM game_character WHERE id=2") == dB2, "tamper rollback preserves dia");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
    testLegacyEscrowSchemaMigration(dir);
  }

  private static void testFallbackAuthCooldownLockAndDisconnect() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-phase-d-fallback-guard-");
    try (Database db = new Database(dir.resolve("guard.db").toString(), SoloBalance.VANILLA)) {
      try {
        initSchema(db);
        exec(db, "ALTER TABLE game_character ADD COLUMN updated_at TEXT");
        Session alice = fallbackSession(1, "Alice");
        Session bob = fallbackSession(2, "Bob");
        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        long goldA0 = gold(db, 1L);
        long goldB0 = gold(db, 2L);

        // 1. Non-participant OP_TRADE_FIRST_CONFIRM and OP_TRADE_CANCEL must be rejected without mutation.
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(100, 0));
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_PUT_GOLD, u32s(50, 0));
        String tradeId = P12SocialService.currentTrade(1).tradeId();

        Class<?> settlementsClass = Class.forName("org.jfzr.feature.TradeSettlements");
        Method confirmOrCancel = settlementsClass.getDeclaredMethod("handleTradeConfirmOrCancel",
            P12WaveStateDao.class, String.class, String.class, int.class, int.class, boolean.class,
            byte[].class, Map.class);
        confirmOrCancel.setAccessible(true);

        int initVer = fallbackOfferVersion(tradeId);
        Map<String, Object> evilConfirm = new HashMap<>();
        confirmOrCancel.invoke(null, dao, "Carol", tradeId,
            P12SocialService.OP_TRADE_FIRST_CONFIRM, 3, true, u32s(initVer), evilConfirm);
        check(Integer.valueOf(1).equals(evilConfirm.get("Result")),
            "third-party OP_TRADE_FIRST_CONFIRM rejected");
        check("ESCROW".equals(P12SocialService.currentTrade(1).status()),
            "third-party confirm did not lock trade");

        Map<String, Object> evilCancel = new HashMap<>();
        confirmOrCancel.invoke(null, dao, "Carol", tradeId,
            P12SocialService.OP_TRADE_CANCEL, 3, true, new byte[0], evilCancel);
        check(Integer.valueOf(1).equals(evilCancel.get("Result")),
            "third-party OP_TRADE_CANCEL rejected");
        check(P12SocialService.currentTrade(1) != null
            && "ESCROW".equals(P12SocialService.currentTrade(1).status()),
            "third-party cancel did not roll back trade");

        // 2. Offer modification cooldown blocks immediate confirm, then allows confirm after 1000ms floor.
        System.setProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, "150");
        try {
          dispatchFallback(db, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(120, 0));
          int curVer = fallbackOfferVersion(tradeId);
          int earlyConfirm = dispatchResult(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(curVer));
          check(earlyConfirm == 1 && "ESCROW".equals(P12SocialService.currentTrade(1).status()),
              "first confirm blocked during offer cooldown");
          rewindFallbackOfferUpdatedMs(tradeId, 1100L);
          dispatchFallback(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(curVer));
          check("LOCKED".equals(P12SocialService.currentTrade(1).status()),
              "first confirm succeeds after cooldown");
        } finally {
          System.clearProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
        }

        // 3. registerPartnerEscrow must reject LOCKED state and preserve LOCKED invariant.
        check(!P12SocialService.registerPartnerEscrow(dao, 1, 2, 999L, Set.of(2001L)),
            "registerPartnerEscrow rejected on LOCKED trade");
        check("LOCKED".equals(P12SocialService.currentTrade(1).status())
            && P12SocialService.currentTrade(1).partnerGold() == 50L,
            "LOCKED trade state and partnerGold unchanged");
        int lockedVer = fallbackOfferVersion(tradeId);
        rewindFallbackOfferUpdatedMs(tradeId, 5000L);
        check(dispatchResult(db, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32s(lockedVer)) == 0,
            "trade commits after cooldown and lock check");
        check(gold(db, 1L) == goldA0 - 70L && gold(db, 2L) == goldB0 + 70L,
            "fallback trade gold conserved");

        // 4. onCharacterDisconnect releases TradeEscrowBook in-memory locks for both parties.
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(80, 0));
        check(P12SocialService.currentTrade(1) != null && P12SocialService.currentTrade(2) != null,
            "both parties locked in fallback escrow before disconnect");
        P12SocialService.onCharacterDisconnect(db, 1L);
        check(P12SocialService.currentTrade(1) == null && P12SocialService.currentTrade(2) == null,
            "disconnect released TradeEscrowBook lock for both parties");
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Carol"));
        check(P12SocialService.currentTrade(1) != null
            && "Carol".equals(P12SocialService.currentTrade(1).targetName()),
            "reconnected player can immediately start a new fallback trade");
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_CANCEL, new byte[0]);
        check(P12SocialService.currentTrade(1) == null, "cleanup fallback trade cancelled");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static void testFallbackTradeStateMachineHardening() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-phase-d-fallback-harden-");
    try (Database db = new Database(dir.resolve("harden.db").toString(), SoloBalance.VANILLA)) {
      try {
        initSchema(db);
        exec(db, "ALTER TABLE game_character ADD COLUMN updated_at TEXT");
        Session alice = fallbackSession(1, "Alice");
        Session bob = fallbackSession(2, "Bob");
        Session carol = fallbackSession(3, "Carol");
        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        var pendingField = Class.forName("org.jfzr.feature.TradeEscrowBook")
            .getDeclaredField("PENDING_BY_TARGET");
        pendingField.setAccessible(true);
        Map<String, String> pendingByTarget = (Map<String, String>) pendingField.get(null);

        // 1. Self-trade rejected; invite enters PENDING; concurrent invite does not overwrite; disconnect persists ROLLED_BACK.
        Map<String, Object> selfBeginOut = new HashMap<>();
        P12SocialService.handleWave3(dao, 1, alice, "TradeSystem",
            new Packet(P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Alice")), selfBeginOut);
        check(Integer.valueOf(1).equals(selfBeginOut.get("Result")), "回退发起拒绝自交易");
        check(P12SocialService.currentTrade(1) == null, "自交易拒绝后不建单");

        dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Dave"));
        String replacedTradeId = P12SocialService.currentTrade(1).tradeId();
        check("PENDING".equals(P12SocialService.currentTrade(1).status()), "新建回退交易初始状态为 PENDING");

        dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        String aliceTradeId = P12SocialService.currentTrade(1).tradeId();
        check("ROLLED_BACK".equals(dao.loadTradeEscrowState(replacedTradeId)),
            "发起方重发交易时旧单在 p12_trade_escrow 落库 ROLLED_BACK");
        check("PENDING".equals(P12SocialService.currentTrade(1).status())
            && aliceTradeId.equals(pendingByTarget.get("Bob")),
            "Alice 建单为 PENDING 且占用 PENDING_BY_TARGET");

        Map<String, Object> carolBeginOut = new HashMap<>();
        P12SocialService.handleWave3(dao, 3, carol, "TradeSystem",
            new Packet(P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob")), carolBeginOut);
        check(Integer.valueOf(1).equals(carolBeginOut.get("Result")), "Carol 并发邀请 Bob 被拒绝");
        check(aliceTradeId.equals(pendingByTarget.get("Bob")) && P12SocialService.currentTrade(3) == null,
            "Carol 并发邀请未覆盖 Alice 的 PENDING_BY_TARGET");

        P12SocialService.onCharacterDisconnect(db, 1L);
        check(P12SocialService.currentTrade(1) == null && pendingByTarget.get("Bob") == null,
            "断线清空内存交易与 PENDING_BY_TARGET");
        check("ROLLED_BACK".equals(dao.loadTradeEscrowState(aliceTradeId)),
            "断线清理同步将 p12_trade_escrow 落库为 ROLLED_BACK");

        // 2. No solo trade fabrication; PENDING rejects putGold/confirm; ESCROW ignores ANSWER; strict=false forbids solo confirm.
        check(dispatchResult(db, carol, P12SocialService.OP_TRADE_PUT_GOLD, u32s(50, 0)) == 1
            && P12SocialService.currentTrade(3) == null,
            "无活跃会话直接放币返回 Result=1 且不凭空构造单人交易");
        check(dispatchResult(db, carol, P12SocialService.OP_TRADE_FIRST_CONFIRM, new byte[0]) == 1
            && P12SocialService.currentTrade(3) == null,
            "无活跃会话直接一确返回 Result=1 且不凭空构造单人交易");

        check(dispatchResult(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob")) == 0,
            "Alice 再次发起向 Bob 的邀请");
        String pendingTid = P12SocialService.currentTrade(1).tradeId();
        check(dispatchResult(db, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(10, 0)) == 1
            && "PENDING".equals(P12SocialService.currentTrade(1).status()),
            "PENDING 未应答前拒绝放币");
        check(dispatchResult(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, new byte[0]) == 1
            && "PENDING".equals(P12SocialService.currentTrade(1).status()),
            "PENDING 未应答前拒绝一确");
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        check("PENDING".equals(P12SocialService.currentTrade(1).status()),
            "无被邀方绑定时发起方自应答不会打开交易");

        // Non-strict mode (strict=false) must reject solo first confirm when partnerId == 0.
        Class<?> settlementsClass = Class.forName("org.jfzr.feature.TradeSettlements");
        Method confirmOrCancel = settlementsClass.getDeclaredMethod("handleTradeConfirmOrCancel",
            P12WaveStateDao.class, String.class, String.class, int.class, int.class, boolean.class,
            byte[].class, Map.class);
        confirmOrCancel.setAccessible(true);
        Map<String, Object> nonStrictSoloFirst = new HashMap<>();
        confirmOrCancel.invoke(null, dao, "Alice", pendingTid,
            P12SocialService.OP_TRADE_FIRST_CONFIRM, 1, false, u32s(0), nonStrictSoloFirst);
        check(Integer.valueOf(1).equals(nonStrictSoloFirst.get("Result"))
            && "PENDING".equals(P12SocialService.currentTrade(1).status()),
            "非严格模式 partnerId=0 时拒绝单人一确");

        dispatchFallback(db, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        check("OPEN".equals(P12SocialService.currentTrade(1).status()), "Bob 应答后状态转为 OPEN");
        check(dispatchResult(db, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(100, 0)) == 0
            && "ESCROW".equals(P12SocialService.currentTrade(1).status()),
            "Alice 放币后状态转为 ESCROW");
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        check("ESCROW".equals(P12SocialService.currentTrade(1).status()),
            "ESCROW 状态收到 OP_TRADE_ANSWER(0) 不会回退为 OPEN");

        // Non-strict mode (strict=false) must reject same-party second confirm and LOCKED re-begin.
        int preLockVer = fallbackOfferVersion(pendingTid);
        rewindFallbackOfferUpdatedMs(pendingTid, 5000L);
        check(dispatchResult(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(preLockVer)) == 0
            && "LOCKED".equals(P12SocialService.currentTrade(1).status()),
            "Alice 完成一确进入 LOCKED");
        Map<String, Object> lockedRebeginOut = new HashMap<>();
        P12SocialService.handleWave3(dao, 1, alice, "TradeSystem",
            new Packet(P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Carol")), lockedRebeginOut);
        check(Integer.valueOf(1).equals(lockedRebeginOut.get("Result"))
            && "LOCKED".equals(P12SocialService.currentTrade(1).status()),
            "LOCKED 状态下重发 OP_TRADE_BEGIN 被拒绝且原会话保持 LOCKED");
        int lockedPendingVer = fallbackOfferVersion(pendingTid);
        Map<String, Object> nonStrictSoloSecond = new HashMap<>();
        confirmOrCancel.invoke(null, dao, "Alice", pendingTid,
            P12SocialService.OP_TRADE_SECOND_CONFIRM, 1, false, u32s(lockedPendingVer), nonStrictSoloSecond);
        check(Integer.valueOf(1).equals(nonStrictSoloSecond.get("Result"))
            && "LOCKED".equals(P12SocialService.currentTrade(1).status())
            && "LOCKED".equals(dao.loadTradeEscrowState(pendingTid)),
            "非严格模式同一人发二确被拒绝且不写 COMMITTED");
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_CANCEL, new byte[0]);
        check(P12SocialService.currentTrade(1) == null, "清理测试会话完成");

        // 3. Cooldown atomicity under concurrent handleTradePutGold and handleFirstConfirm.
        Class<?> editsClass = Class.forName("org.jfzr.feature.TradeOfferEdits");
        Method putGoldMethod = editsClass.getDeclaredMethod("handleTradePutGold",
            P12WaveStateDao.class, int.class, String.class, byte[].class, Map.class);
        putGoldMethod.setAccessible(true);
        var pool = Executors.newFixedThreadPool(2);
        System.setProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, "5000");
        try {
          for (int round = 0; round < 30; round++) {
            dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
            dispatchFallback(db, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
            String raceTid = P12SocialService.currentTrade(1).tradeId();
            int raceVer = fallbackOfferVersion(raceTid);
            long targetGold = 200L + round;
            byte[] goldBody = u32s((int) targetGold, 0);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            var fPut = pool.submit(() -> {
              ready.countDown();
              go.await();
              putGoldMethod.invoke(null, dao, 1, raceTid, goldBody, new HashMap<>());
              return null;
            });
            var fConfirm = pool.submit(() -> {
              ready.countDown();
              go.await();
              Map<String, Object> out = new HashMap<>();
              confirmOrCancel.invoke(null, dao, "Alice", raceTid,
                  P12SocialService.OP_TRADE_FIRST_CONFIRM, 1, true, u32s(raceVer), out);
              return out;
            });
            ready.await();
            go.countDown();
            fPut.get();
            Map<String, Object> confirmOut = fConfirm.get();
            var cur = P12SocialService.currentTrade(1);
            if ("LOCKED".equals(cur.status())) {
              check(cur.gold() == 0L,
                  "并发锁单仅允许发生在 putGold 改价之前，禁止改价后冷却时间戳未写入间隙锁单");
            } else {
              check(Integer.valueOf(1).equals(confirmOut.get("Result")),
                  "并发改价后一确必须被冷却窗口拒绝");
            }
            dispatchFallback(db, alice, P12SocialService.OP_TRADE_CANCEL, new byte[0]);
          }
        } finally {
          System.clearProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
          pool.shutdownNow();
        }

        // 4. Bilateral diamond tax echo matches StockTradeSettlement (diaA=200, diaB=40 -> DiaFee=12, DiaToGive=228).
        long dA0 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
        long dB0 = scalar(db, "SELECT dia FROM game_character WHERE id=2");
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        check(dispatchResult(db, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(0, 200)) == 0,
            "Alice 放入 200 钻石");
        check(dispatchResult(db, bob, P12SocialService.OP_TRADE_PUT_GOLD, u32s(0, 40)) == 0,
            "Bob 放入 40 钻石");
        String diaTid = P12SocialService.currentTrade(1).tradeId();
        int diaVer = fallbackOfferVersion(diaTid);
        rewindFallbackOfferUpdatedMs(diaTid, 5000L);
        check(dispatchResult(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(diaVer)) == 0,
            "双边放钻后 Alice 一确成功");
        int diaLockedVer = fallbackOfferVersion(diaTid);
        Map<String, Object> commitReply = dispatchFallback(
            db, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32s(diaLockedVer));
        check(((Number) commitReply.get("Result")).intValue() == 0, "双边放钻二确结算成功");
        check(((Number) commitReply.get("DiaFee")).intValue() == 12,
            "双边放钻回显 DiaFee == 12 (200/20 + 40/20)");
        check(((Number) commitReply.get("DiaToGive")).intValue() == 228,
            "双边放钻回显 DiaToGive == 228 (240 - 12)");
        long dA1 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
        long dB1 = scalar(db, "SELECT dia FROM game_character WHERE id=2");
        check(dA1 == dA0 - 200L + 38L && dB1 == dB0 - 40L + 190L
            && (dA0 + dB0) - (dA1 + dB1) == 12L,
            "回显 DiaFee 与 StockTradeSettlement 数据库实际双边扣税完全一致");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static void rewindFallbackOfferUpdatedMs(String tradeId, long ageMs) throws Exception {
    var field = Class.forName("org.jfzr.feature.TradeEscrowBook").getDeclaredField("OFFER_UPDATED_MS");
    field.setAccessible(true);
    ((Map<String, Long>) field.get(null)).put(tradeId, System.currentTimeMillis() - ageMs);
  }

  @SuppressWarnings("unchecked")
  private static int fallbackOfferVersion(String tradeId) throws Exception {
    var field = Class.forName("org.jfzr.feature.TradeEscrowBook").getDeclaredField("OFFER_VERSION");
    field.setAccessible(true);
    return ((Map<String, Integer>) field.get(null)).getOrDefault(tradeId, 0);
  }

  private static void testFallbackHardeningAuthVersionCooldownAndConcurrentCommit() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-phase-d-fallback-sec09-");
    try (Database db = new Database(dir.resolve("sec09.db").toString(), SoloBalance.VANILLA)) {
      try {
        initSchema(db);
        exec(db, "ALTER TABLE game_character ADD COLUMN updated_at TEXT");
        Session alice = fallbackSession(1, "Alice");
        Session bob = fallbackSession(2, "Bob");
        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

        // Group 1 & 2: PENDING OP_TRADE_PUT_ITEM guard + OP_TRADE_ANSWER auth after partnerId binding.
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        String tid1 = P12SocialService.currentTrade(1).tradeId();
        Map<String, Object> pendingPutAlice = new HashMap<>();
        P12SocialService.handleWave3(dao, 1, alice, "TradeSystem",
            new Packet(P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1)), pendingPutAlice);
        check(Integer.valueOf(1).equals(pendingPutAlice.get("Result"))
            && "PENDING".equals(P12SocialService.currentTrade(1).status())
            && P12SocialService.currentTrade(1).itemsA().isEmpty(),
            "PENDING 态发起方 OP_TRADE_PUT_ITEM 返回 Result=1 且不切入 ESCROW");
        Map<String, Object> pendingPutBob = new HashMap<>();
        P12SocialService.handleWave3(dao, 2, bob, "TradeSystem",
            new Packet(P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1)), pendingPutBob);
        check(Integer.valueOf(1).equals(pendingPutBob.get("Result"))
            && "PENDING".equals(P12SocialService.currentTrade(1).status())
            && P12SocialService.currentTrade(1).partnerId() == 2
            && P12SocialService.currentTrade(1).itemsB().isEmpty(),
            "PENDING 态受邀方未应答前 OP_TRADE_PUT_ITEM 返回 Result=1 且不切入 ESCROW");

        // Now partnerId == 2 is bound while status is still PENDING.
        Map<String, Object> aliceAns0 = new HashMap<>();
        P12SocialService.handleWave3(dao, 1, alice, "TradeSystem",
            new Packet(P12SocialService.OP_TRADE_ANSWER, u32s(0)), aliceAns0);
        check(Integer.valueOf(1).equals(aliceAns0.get("Result"))
            && "PENDING".equals(P12SocialService.currentTrade(1).status()),
            "partnerId 绑定后发起方 OP_TRADE_ANSWER(0) 返回 Result=1 且保持 PENDING");
        Map<String, Object> aliceAns1 = new HashMap<>();
        P12SocialService.handleWave3(dao, 1, alice, "TradeSystem",
            new Packet(P12SocialService.OP_TRADE_ANSWER, u32s(1)), aliceAns1);
        check(Integer.valueOf(1).equals(aliceAns1.get("Result"))
            && "PENDING".equals(P12SocialService.currentTrade(1).status()),
            "partnerId 绑定后发起方 OP_TRADE_ANSWER(1) 返回 Result=1 且保持 PENDING");
        Method answerMethod = Class.forName("org.jfzr.feature.TradeOfferEdits").getDeclaredMethod(
            "handleTradeAnswer", P12WaveStateDao.class, int.class, String.class, byte[].class, Map.class);
        answerMethod.setAccessible(true);
        Map<String, Object> carolAnswerOut = new HashMap<>();
        answerMethod.invoke(null, dao, 3, tid1, u32s(0), carolAnswerOut);
        check(Integer.valueOf(1).equals(carolAnswerOut.get("Result"))
            && "PENDING".equals(P12SocialService.currentTrade(1).status()),
            "partnerId 绑定后第三方 OP_TRADE_ANSWER 返回 Result=1 且保持 PENDING");

        // Legitimate invited partner accepts -> OPEN, then test non-participant handleTradePutItem.
        Map<String, Object> bobAns0 = new HashMap<>();
        P12SocialService.handleWave3(dao, 2, bob, "TradeSystem",
            new Packet(P12SocialService.OP_TRADE_ANSWER, u32s(0)), bobAns0);
        check(bobAns0.get("Result") == null
            && "OPEN".equals(P12SocialService.currentTrade(1).status())
            && fallbackOfferVersion(tid1) == 1,
            "受邀方 Bob 应答成功进入 OPEN 且版本递增为 1");
        Method putItemMethod = P12SocialService.class.getDeclaredMethod("handleTradePutItem",
            P12WaveStateDao.class, int.class, String.class, byte[].class, boolean.class, Map.class);
        putItemMethod.setAccessible(true);
        Map<String, Object> carolPutOut = new HashMap<>();
        putItemMethod.invoke(null, dao, 3, tid1, u32s(0, 0, 0, 1), false, carolPutOut);
        check(Integer.valueOf(1).equals(carolPutOut.get("Result"))
            && "OPEN".equals(P12SocialService.currentTrade(1).status())
            && P12SocialService.currentTrade(1).itemsA().isEmpty()
            && P12SocialService.currentTrade(1).itemsB().isEmpty(),
            "非参与者调用 OP_TRADE_PUT_ITEM 返回 Result=1 且不改 itemsA/itemsB");
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_CANCEL, new byte[0]);

        // Group 3: 1000ms cooldown floor, expectedVersion optimistic lock, and legacy 0-byte toggle (3000ms).
        Method resolveCooldown = Class.forName("org.jfzr.feature.TradeSettlements")
            .getDeclaredMethod("resolveConfirmCooldownMs");
        resolveCooldown.setAccessible(true);
        System.setProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, "0");
        try {
          check(((Number) resolveCooldown.invoke(null)).longValue() == 1000L,
              "-Djfzr.trade.confirmCooldownMs=0 下回退冷却下限恒为 1000ms");
          dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
          dispatchFallback(db, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
          dispatchFallback(db, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(100, 0));
          String tid3 = P12SocialService.currentTrade(1).tradeId();
          int ver3 = fallbackOfferVersion(tid3);
          rewindFallbackOfferUpdatedMs(tid3, 500L);
          check(dispatchResult(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(ver3)) == 1
              && "ESCROW".equals(P12SocialService.currentTrade(1).status()),
              "500ms < 1000ms 冷却下限时回退一确被拒绝");
          rewindFallbackOfferUpdatedMs(tid3, 1100L);
          check(dispatchResult(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, new byte[0]) == 1,
              "默认关闭旧 0 字节确认时一确被拒绝");
          check(dispatchResult(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, new byte[2]) == 1,
              "非法长度 2 字节确认包被拒绝");
          check(dispatchResult(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(ver3 - 1)) == 1,
              "错版本号一确被拒绝");
          check(dispatchResult(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(ver3)) == 0
              && "LOCKED".equals(P12SocialService.currentTrade(1).status()),
              "匹配版本号且满 1000ms 后一确成功");
          int lockedVer3 = fallbackOfferVersion(tid3);
          check(lockedVer3 == ver3 + 1, "一确成功后版本号递增");
          check(dispatchResult(db, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, new byte[0]) == 1,
              "默认关闭旧 0 字节确认时二确被拒绝");
          check(dispatchResult(db, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32s(ver3)) == 1,
              "错版本号二确被拒绝");
          check(dispatchResult(db, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32s(lockedVer3)) == 0,
              "匹配版本号二确成功结算");

          // Legacy zero-byte confirm toggle enforces 3000ms cooldown.
          System.setProperty(TradeTransactionService.ALLOW_LEGACY_ZERO_BYTE_CONFIRM_PROP, "true");
          try {
            dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
            dispatchFallback(db, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
            dispatchFallback(db, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(50, 0));
            String legacyTid = P12SocialService.currentTrade(1).tradeId();
            rewindFallbackOfferUpdatedMs(legacyTid, 1500L);
            check(dispatchResult(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, new byte[0]) == 1
                && "ESCROW".equals(P12SocialService.currentTrade(1).status()),
                "开启 allowLegacyZeroByteConfirm=true 时 1500ms < 3000ms 冷却拒绝 0 字节一确");
            rewindFallbackOfferUpdatedMs(legacyTid, 3100L);
            check(dispatchResult(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, new byte[0]) == 0
                && "LOCKED".equals(P12SocialService.currentTrade(1).status()),
                "满 3000ms 后允许 0 字节一确");
            check(dispatchResult(db, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, new byte[0]) == 0,
                "满 3000ms 后允许 0 字节二确结算");
          } finally {
            System.clearProperty(TradeTransactionService.ALLOW_LEGACY_ZERO_BYTE_CONFIRM_PROP);
          }
        } finally {
          System.clearProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
        }

        // Group 4: Concurrent OP_TRADE_FIRST_CONFIRM & OP_TRADE_SECOND_CONFIRM (>= 30 rounds), zero false rollbacks.
        var pool = Executors.newFixedThreadPool(2);
        try {
          for (int round = 0; round < 32; round++) {
            long gA0 = gold(db, 1L);
            long gB0 = gold(db, 2L);
            long dA0 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
            long dB0 = scalar(db, "SELECT dia FROM game_character WHERE id=2");
            long owner1001Before = scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001");
            long owner2001Before = scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001");
            dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
            dispatchFallback(db, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
            dispatchFallback(db, alice, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
            dispatchFallback(db, bob, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
            dispatchFallback(db, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(100, 40));
            dispatchFallback(db, bob, P12SocialService.OP_TRADE_PUT_GOLD, u32s(50, 20));
            String raceTid = P12SocialService.currentTrade(1).tradeId();
            int ver = fallbackOfferVersion(raceTid);
            rewindFallbackOfferUpdatedMs(raceTid, 5000L);

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            var fFirst = pool.submit(() -> {
              ready.countDown();
              go.await();
              return dispatchResult(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(ver));
            });
            var fSecond = pool.submit(() -> {
              ready.countDown();
              go.await();
              return dispatchResult(db, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32s(ver + 1));
            });
            ready.await();
            go.countDown();
            int firstRes = fFirst.get();
            int secondRes = fSecond.get();
            check(firstRes == 0, "并发一确必须成功 round=" + round);
            if (secondRes != 0) {
              // Second confirm arrived before first confirm entered lock; trade must still be LOCKED (not ROLLED_BACK).
              check("LOCKED".equals(dao.loadTradeEscrowState(raceTid)),
                  "先到二确不得触发 Offer not locked or changed 误回滚 round=" + round);
              secondRes = dispatchResult(db, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32s(ver + 1));
            }
            check(secondRes == 0 && "COMMITTED".equals(dao.loadTradeEscrowState(raceTid)),
                "并发二确零误回滚并成功 COMMITTED round=" + round);
            long gA1 = gold(db, 1L);
            long gB1 = gold(db, 2L);
            long dA1 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
            long dB1 = scalar(db, "SELECT dia FROM game_character WHERE id=2");
            long fee = (40L / 20L) + (20L / 20L);
            check(gA1 == gA0 - 50L && gB1 == gB0 + 50L && gA1 + gB1 == gA0 + gB0,
                "并发成交金币守恒 round=" + round);
            check(dA1 == dA0 - 40L + 19L && dB1 == dB0 - 20L + 38L && dA1 + dB1 + fee == dA0 + dB0,
                "并发成交钻石扣 5% 税守恒 round=" + round);
            check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == owner2001Before
                && scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001") == owner1001Before,
                "并发成交物品 UID 守恒互换 round=" + round);
          }
        } finally {
          pool.shutdownNow();
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void testLegacyEscrowSchemaMigration(Path dir) throws Exception {
    try (Database legacy = new Database(dir.resolve("legacy-escrow.db").toString(), SoloBalance.VANILLA)) {
      exec(legacy, "CREATE TABLE p12_trade_escrow (trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL,"
          + " partner_id INTEGER NOT NULL, gold_a INTEGER NOT NULL CHECK(gold_a >= 0),"
          + " gold_b INTEGER NOT NULL CHECK(gold_b >= 0), items_a TEXT NOT NULL DEFAULT '',"
          + " items_b TEXT NOT NULL DEFAULT '', state TEXT NOT NULL, updated_at INTEGER NOT NULL)");
      exec(legacy, "INSERT INTO p12_trade_escrow VALUES ('legacy-1',1,2,15,25,'','','LOCKED',1)");
      var dao = new P12WaveStateDao(legacy);
      check("LOCKED".equals(dao.loadTradeEscrowState("legacy-1")), "legacy table migrated on first access");
      try (Connection conn = legacy.open()) {
        check(TradeModels.columnExists(conn, "p12_trade_escrow", "dia_a")
            && TradeModels.columnExists(conn, "p12_trade_escrow", "dia_b"), "dia columns added");
      }
      check(scalar(legacy, "SELECT count(*) FROM p12_trade_escrow WHERE trade_id='legacy-1' AND dia_a=0 AND dia_b=0") == 1L,
          "legacy defaults to 0");
    }
  }

  private static Session fallbackSession(int id, String name) {
    Session s = new Session("phase-d-" + id, null, null);
    s.account(name);
    s.characterId(id);
    s.playerSerial(id + 100);
    return s;
  }

  private static byte[] u32s(int... values) {
    var writer = new PacketWriter();
    for (int value : values) {
      writer.u32(value);
    }
    return writer.toByteArray();
  }

  private static Map<String, Object> dispatchFallback(Database db, Session session, int opcode, byte[] body) {
    List<Packet> responses = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), responses::add), "fallback route active");
    if (responses.isEmpty()) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), responses.getFirst().body());
  }

  private static int dispatchResult(Database db, Session session, int opcode, byte[] body) {
    Object res = dispatchFallback(db, session, opcode, body).get("Result");
    return res instanceof Number n ? n.intValue() : 0;
  }

  private record AssetTotals(long gold, long dia, long items) {}

  private static AssetTotals snapshotAssets(Database db) throws Exception {
    long totalGold = scalar(db, "SELECT COALESCE(SUM(gold),0) FROM game_character")
        + scalar(db, "SELECT COALESCE(SUM(amount),0) FROM trade_escrow_currency WHERE asset='GOLD' AND state='HELD'");
    long totalDia = scalar(db, "SELECT COALESCE(SUM(dia),0) FROM game_character")
        + scalar(db, "SELECT COALESCE(SUM(amount),0) FROM trade_escrow_currency WHERE asset='DIA' AND state='HELD'");
    long totalItems = scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory")
        + scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM trade_escrow_items WHERE state='HELD'");
    return new AssetTotals(totalGold, totalDia, totalItems);
  }

  private static void assertHeldEscrowEmpty(Database db, String label) throws Exception {
    long heldGold = scalar(db, "SELECT COALESCE(SUM(amount),0) FROM trade_escrow_currency WHERE asset='GOLD' AND state='HELD'");
    long heldDia = scalar(db, "SELECT COALESCE(SUM(amount),0) FROM trade_escrow_currency WHERE asset='DIA' AND state='HELD'");
    long heldItems = scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM trade_escrow_items WHERE state='HELD'");
    check(heldGold == 0L && heldDia == 0L && heldItems == 0L, label + " held escrow empty");
  }

  private static byte[] encodeWideString(String text) {
    return new PacketWriter()
        .u16(text.length() + 1)
        .bytes(text.getBytes(StandardCharsets.UTF_16LE))
        .u16(0)
        .toByteArray();
  }

  private static void testTradeDisconnectAutoCancel(Database db) throws Exception {
    var svc = new TradeTransactionService(db);
    AssetTotals initial = snapshotAssets(db);
    long aliceGold0 = gold(db, 1L);
    long aliceDia0 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
    long bobGold0 = gold(db, 2L);
    long bobDia0 = scalar(db, "SELECT dia FROM game_character WHERE id=2");
    int aliceTab = (int) scalar(db, "SELECT tab FROM character_inventory WHERE character_id=1 AND item_serial=1001");
    int aliceSlot = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE character_id=1 AND item_serial=1001");
    int bobTab = (int) scalar(db, "SELECT tab FROM character_inventory WHERE character_id=2 AND item_serial=2001");
    int bobSlot = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE character_id=2 AND item_serial=2001");

    var open = svc.beginOpenTrade(1L, 2L, "Bob");
    String tid = open.tradeId();
    svc.putCurrency(1L, tid, "GOLD", 200L);
    svc.putCurrency(1L, tid, "DIA", 50L);
    svc.putItem(1L, tid, aliceTab, aliceSlot, 1, 1001L);
    svc.putCurrency(2L, tid, "GOLD", 150L);
    svc.putCurrency(2L, tid, "DIA", 40L);
    svc.putItem(2L, tid, bobTab, bobSlot, 1, 2001L);
    check(initial.equals(snapshotAssets(db)), "disconnect scenario conserved while held");

    P12SocialService.onCharacterDisconnect(db, 1L);
    check("ROLLED_BACK".equals(svc.getSession(tid).status()), "disconnect rolled back trade");
    assertHeldEscrowEmpty(db, "disconnect");
    check(initial.equals(snapshotAssets(db)), "disconnect scenario conserved after rollback");
    check(gold(db, 1L) == aliceGold0 && scalar(db, "SELECT dia FROM game_character WHERE id=1") == aliceDia0,
        "Alice currency restored on disconnect");
    check(gold(db, 2L) == bobGold0 && scalar(db, "SELECT dia FROM game_character WHERE id=2") == bobDia0,
        "Bob currency restored on disconnect");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 1L,
        "Alice item 1001 restored on disconnect");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001") == 2L,
        "Bob item 2001 restored on disconnect");

    P12SocialService.onCharacterDisconnect(db, 1L);
    check(initial.equals(snapshotAssets(db)), "repeated disconnect idempotent");

    var aliceRetry = svc.beginTrade(1L, "Carol");
    svc.cancelTrade(1L, aliceRetry.tradeId());
    var bobRetry = svc.beginTrade(2L, "Carol");
    svc.cancelTrade(2L, bobRetry.tradeId());
    check(svc.getActiveTradeForCharacter(1L) == null && svc.getActiveTradeForCharacter(2L) == null,
        "both parties unblocked for new trade after disconnect");
  }

  private static void testTradeConcurrentInviteAntiOverwrite(Database db) throws Exception {
    var dao = new P12WaveStateDao(db);
    var svc = new TradeTransactionService(db);
    byte[] targetBob = encodeWideString("Bob");

    var aliceRes = new HashMap<String, Object>();
    P12SocialService.delegateLiveTrade(dao, 1, "Alice", P12SocialService.OP_TRADE_BEGIN, targetBob, aliceRes);
    check(!Integer.valueOf(1).equals(aliceRes.get("Result")) && "Bob".equals(aliceRes.get("Target")),
        "Alice invite to Bob accepted");
    var aliceInvite = svc.findPendingInviteForTarget("Bob");
    check(aliceInvite != null && aliceInvite.initiatorId() == 1L && "PENDING".equals(aliceInvite.status()),
        "Alice pending invite stored in DB");

    var carolRes = new HashMap<String, Object>();
    P12SocialService.delegateLiveTrade(dao, 3, "Carol", P12SocialService.OP_TRADE_BEGIN, targetBob, carolRes);
    check(Integer.valueOf(1).equals(carolRes.get("Result")), "Carol concurrent invite to Bob rejected");
    check(scalar(db, "SELECT count(*) FROM trade_sessions WHERE target_name='Bob' AND status='PENDING'") == 1L,
        "no orphaned or duplicate pending invite for Bob");
    check(svc.getActiveTradeForCharacter(3L) == null, "Carol has no orphaned pending session");

    var bobRes = new HashMap<String, Object>();
    byte[] acceptBody = new PacketWriter().u32(0).toByteArray();
    P12SocialService.delegateLiveTrade(dao, 2, "Bob", P12SocialService.OP_TRADE_ANSWER, acceptBody, bobRes);
    check(!Integer.valueOf(1).equals(bobRes.get("Result")), "Bob accepted Alice invite");
    var opened = svc.getSession(aliceInvite.tradeId());
    check("OPEN".equals(opened.status()) && opened.initiatorId() == 1L && opened.partnerId() == 2L,
        "Bob opened exact trade with Alice");
    svc.cancelTrade(2L, opened.tradeId());
  }

  private static void testTradeTargetValidationAndPendingTargetCancel(Database db) throws Exception {
    exec(db, "INSERT OR REPLACE INTO game_character(id,name,gold,dia,level,delete_at) "
        + "VALUES (29,'SoftDeletedChar',5000,1000,60,'2026-01-01')");
    var svc = new TradeTransactionService(db);

    expectIllegalArg(() -> svc.beginTrade(1L, "Alice"), "self trade rejected");
    expectIllegalArg(() -> svc.beginTrade(1L, "NoSuchPlayer_999"), "ghost target rejected");
    expectIllegalArg(() -> svc.beginTrade(1L, "SoftDeletedChar"), "soft-deleted target rejected");
    check(scalar(db, "SELECT count(*) FROM trade_sessions WHERE initiator_id=1 AND status='PENDING'") == 0L,
        "invalid beginTrade writes no pending session");

    var pending = svc.beginTrade(1L, "Bob");
    String tid = pending.tradeId();
    check("PENDING".equals(pending.status()) && "Bob".equals(pending.targetName()),
        "valid invite to active target Bob created");

    // Invited target cannot mutate escrow or confirm before accepting.
    expectIllegalArg(() -> svc.putItem(2L, tid, 0, 0, 1, 2001L), "pending target putItem rejected");
    expectIllegalArg(() -> svc.putCurrency(2L, tid, "GOLD", 10L), "pending target putCurrency rejected");
    expectIllegalArg(() -> svc.putCurrencyOffer(2L, tid, 10L, 0L), "pending target putCurrencyOffer rejected");
    expectIllegalArg(() -> svc.firstConfirm(2L, tid), "pending target firstConfirm rejected");

    // Unrelated third-party Carol cannot cancel Bob's pending invite.
    expectIllegalArg(() -> svc.cancelTrade(3L, tid), "third-party cancel of pending invite rejected");
    check("PENDING".equals(svc.getSession(tid).status()), "pending invite unchanged after third-party cancel");

    // Invited target Bob cancels PENDING invite and immediately unblocks Carol.
    var cancelled = svc.cancelTrade(2L, tid);
    check("ROLLED_BACK".equals(cancelled.status()), "pending target cancel rolls back session");
    var carolInvite = svc.beginTrade(3L, "Bob");
    check("PENDING".equals(carolInvite.status()) && carolInvite.initiatorId() == 3L,
        "third-party Carol immediately unblocked after Bob cancels pending invite");

    // Invited target disconnect clears pending invite and unblocks subsequent invites.
    P12SocialService.onCharacterDisconnect(db, 2L);
    check("ROLLED_BACK".equals(svc.getSession(carolInvite.tradeId()).status()),
        "pending target disconnect rolls back pending invite");
    var aliceRetry = svc.beginTrade(1L, "Bob");
    check("PENDING".equals(aliceRetry.status()), "target unblocked after pending target disconnect");
    svc.cancelTrade(2L, aliceRetry.tradeId());
  }

  private static void expectIllegalArg(ThrowingRunnable action, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      checks++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static void testTradeTimeoutAutoSweep(Database db) throws Exception {
    exec(db, "INSERT INTO game_character(id,name,gold,dia,level) VALUES "
        + "(4,'Dave',5000,1000,60),(5,'Eve',5000,1000,60)");
    var svc = new TradeTransactionService(db);
    AssetTotals initial = snapshotAssets(db);
    long now = Instant.now().getEpochSecond();

    var stalePending = svc.beginTrade(3L, "Dave");
    var staleOpen = svc.beginOpenTrade(1L, 2L, "Bob");
    int aliceTab = (int) scalar(db, "SELECT tab FROM character_inventory WHERE character_id=1 AND item_serial=1001");
    int aliceSlot = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE character_id=1 AND item_serial=1001");
    svc.putCurrency(1L, staleOpen.tradeId(), "GOLD", 300L);
    svc.putCurrency(1L, staleOpen.tradeId(), "DIA", 60L);
    svc.putItem(1L, staleOpen.tradeId(), aliceTab, aliceSlot, 1, 1001L);
    var freshPending = svc.beginTrade(4L, "Eve");

    exec(db, "UPDATE trade_sessions SET updated_at=" + (now - 120L)
        + " WHERE trade_id='" + stalePending.tradeId() + "'");
    exec(db, "UPDATE trade_sessions SET updated_at=" + (now - 400L)
        + " WHERE trade_id='" + staleOpen.tradeId() + "'");
    check(initial.equals(snapshotAssets(db)), "timeout scenario conserved while held");

    var report = TradeTransactionService.expireStaleSessions(db, now, 60L, 300L);
    check(report.sessionsRolledBack() == 2 && report.itemsReturned() == 1
        && report.goldReturned() == 300L && report.diaReturned() == 60L, "expired 2 stale sessions");
    check("ROLLED_BACK".equals(svc.getSession(stalePending.tradeId()).status()), "stale PENDING rolled back");
    check("ROLLED_BACK".equals(svc.getSession(staleOpen.tradeId()).status()), "stale OPEN rolled back");
    check("PENDING".equals(svc.getSession(freshPending.tradeId()).status()), "unexpired session untouched");
    assertHeldEscrowEmpty(db, "timeout sweep");
    check(initial.equals(snapshotAssets(db)), "timeout scenario conserved after sweep");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 1L,
        "item 1001 restored on timeout sweep");

    var second = TradeTransactionService.expireStaleSessions(db, now, 60L, 300L);
    check(second.sessionsRolledBack() == 0, "timeout sweep idempotent");
    svc.cancelTrade(4L, freshPending.tradeId());
  }

  @SuppressWarnings("unchecked")
  private static void testVanillaMailProtocolLoop() throws Exception {
    Method buildRoutes = GameHandler.class.getDeclaredMethod("buildRoutes");
    buildRoutes.setAccessible(true);
    var routes = (UnifiedOpcodeDispatcher<GameHandler>) buildRoutes.invoke(null);
    for (int op : new int[] {0xF150, 0x9CCC, 0x59D4, 0x3096, 0x28F6}) {
      check("character.mail".equals(routes.resolve(op, false, false).name()),
          "VANILLA route registered for 0x" + Integer.toHexString(op));
    }
    check("unregistered".equals(routes.resolve(0xE4E4, false, false).name()),
        "VANILLA keeps CRAFT unregistered");
    check("economy.order".equals(routes.resolve(0xE4E4, true, false).name()),
        "SOLO keeps CRAFT registered");
    Path dir = Files.createTempDirectory("jfzr-vanilla-mail-loop-");
    Path dbPath = dir.resolve("vanilla-mail.db");
    var chA = new EmbeddedChannel();
    var chB = new EmbeddedChannel();
    var chC = new EmbeddedChannel();
    var chAnon = new EmbeddedChannel();
    GameContext ctx = null;
    try (Database mailDb = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      check(!mailDb.solo().enabled(), "mail loop runs in VANILLA mode");
      initRoutedMailSchema(mailDb);
      ctx = constructContext(vanillaConfig(dbPath), mailDb);
      var alice = gameSession(chA, "alice", 1L, 1);
      var bob = gameSession(chB, "bob", 2L, 2);
      var carol = gameSession(chC, "carol", 3L, 3);
      var anon = new Session("anon", chAnon, Stage.GAME);
      runVanillaMailLifecycle(ctx, mailDb, alice, bob, carol, anon, chA, chB, chC, chAnon);
    } finally {
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
      chC.finishAndReleaseAll();
      chAnon.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      }
    }
  }

  private static void runVanillaMailLifecycle(
      GameContext ctx, Database db, Session alice, Session bob, Session carol, Session anon,
      EmbeddedChannel chA, EmbeddedChannel chB, EmbeddedChannel chC, EmbeddedChannel chAnon)
      throws Exception {
    var mail = new MailService(db);
    mail.creditQuartz(1L, 500L);
    long totalGold0 = gold(db, 1L) + gold(db, 2L);
    long totalDia0 = scalar(db, "SELECT dia FROM game_character WHERE id=1")
        + scalar(db, "SELECT dia FROM game_character WHERE id=2");
    long totalQuartz0 = mail.getQuartz(1L) + mail.getQuartz(2L);

    check(!EconomyPacketRouter.tryHandle(ctx, alice, new Packet(0xE4E4, new byte[0])),
        "VANILLA router rejects non-mail CRAFT");
    Packet sendPkt = nativeMailSendPacket("Bob", "VanillaGift", "Hello Bob", 300L, 150L, 90L, "EQUIPMENT_TAB", 0, 1);
    check(EconomyPacketRouter.tryHandle(ctx, anon, sendPkt), "anon 0x59D4 handled");
    var anonOut = drainPackets(chAnon);
    check(anonOut.size() == 1 && anonOut.getFirst().opcode() == 0xE628
        && new PacketReader(anonOut.getFirst().body()).u32() == 1L, "anon 0x59D4 rejected");
    check(EconomyPacketRouter.tryHandle(ctx, anon, nativePacket(0xF150, new byte[0])), "anon 0xF150 handled");
    check(drainPackets(chAnon).isEmpty(), "anon 0xF150 emits no inbox");

    check(EconomyPacketRouter.tryHandle(ctx, alice, sendPkt), "Alice 0x59D4 routed");
    var aliceOut = drainPackets(chA);
    check(hasPacketWithU32Result(aliceOut, 0xE628, 0L), "Alice receives 0xE628 Result=0");
    check(gold(db, 1L) == 4700L && mail.getQuartz(1L) == 410L, "Alice debited");

    check(EconomyPacketRouter.tryHandle(ctx, bob, nativePacket(0xF150, new byte[0])), "Bob 0xF150 routed");
    var listOut = drainPackets(chB);
    check(hasPacketWithU32Result(listOut, 0x95D3, 0L), "Bob receives 0x95D3 inbox");
    long mailId = mail.listDetailed(2L).getFirst().message().id();

    check(EconomyPacketRouter.tryHandle(ctx, bob, nativePacket(0x9CCC, new PacketWriter().u64(mailId).toByteArray())),
        "Bob 0x9CCC routed");
    check(hasPacketWithU32Result(drainPackets(chB), 0xCB66, 0L), "Bob receives 0xCB66 contents");
    check(scalar(db, "SELECT is_read FROM track2_mail WHERE id=" + mailId) == 1L, "mail marked read");

    verifyMailSecurityGuards(ctx, db, bob, carol, anon, chB, chC, chAnon, mailId);

    Packet claimPkt = nativePacket(0x3096, new PacketWriter().u64(mailId).u8(0).toByteArray());
    check(EconomyPacketRouter.tryHandle(ctx, bob, claimPkt), "Bob 0x3096 routed");
    var claimOut = drainPackets(chB);
    check(hasPacketWithU32Result(claimOut, 0x074C, 0L), "Bob receives 0x074C claim ack");
    check(claimOut.stream().anyMatch(p -> p.opcode() == 60812), "Bob receives acquired item packet");
    check(gold(db, 1L) + gold(db, 2L) == totalGold0, "cross-character gold conserved");
    check(scalar(db, "SELECT dia FROM game_character WHERE id=1")
        + scalar(db, "SELECT dia FROM game_character WHERE id=2") == totalDia0, "cross-character dia conserved");
    check(mail.getQuartz(1L) + mail.getQuartz(2L) == totalQuartz0, "cross-character quartz conserved");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 2L,
        "item 1001 delivered to Bob");
    check(scalar(db, "SELECT enhance_level FROM character_inventory WHERE item_serial=1001") == 7L,
        "item 1001 enhance preserved");

    Packet deletePkt = nativePacket(0x28F6, new PacketWriter().u64(mailId).u8(0).toByteArray());
    check(EconomyPacketRouter.tryHandle(ctx, bob, deletePkt), "Bob 0x28F6 routed");
    check(hasPacketWithU32Result(drainPackets(chB), 0xE0D1, 0L), "Bob receives 0xE0D1 delete ack");
    check(mail.list(2L).isEmpty(), "Bob inbox empty after delete");
  }

  private static void verifyMailSecurityGuards(
      GameContext ctx, Database db, Session bob, Session carol, Session anon,
      EmbeddedChannel chB, EmbeddedChannel chC, EmbeddedChannel chAnon, long mailId)
      throws Exception {
    byte[] idBody = new PacketWriter().u64(mailId).toByteArray();
    byte[] selBody = new PacketWriter().u64(mailId).u8(0).toByteArray();
    EconomyPacketRouter.tryHandle(ctx, anon, nativePacket(0x3096, selBody));
    EconomyPacketRouter.tryHandle(ctx, anon, nativePacket(0x28F6, selBody));
    check(drainPackets(chAnon).isEmpty(), "anon claim/delete rejected silently");

    EconomyPacketRouter.tryHandle(ctx, carol, nativePacket(0x9CCC, idBody));
    check(drainPackets(chC).isEmpty(), "Carol IDOR read rejected");
    EconomyPacketRouter.tryHandle(ctx, carol, nativePacket(0x3096, selBody));
    check(drainPackets(chC).stream().anyMatch(p -> p.opcode() == 3695), "Carol IDOR claim rejected");
    EconomyPacketRouter.tryHandle(ctx, carol, nativePacket(0x28F6, selBody));
    check(drainPackets(chC).stream().anyMatch(p -> p.opcode() == 3695), "Carol IDOR delete rejected");
    check(scalar(db, "SELECT claimed FROM track2_mail WHERE id=" + mailId) == 0L, "mail still unclaimed");

    EconomyPacketRouter.tryHandle(ctx, bob, nativePacket(0x28F6, selBody));
    check(drainPackets(chB).stream().anyMatch(p -> p.opcode() == 3695), "unclaimed delete rejected");
    check(scalar(db, "SELECT deleted FROM track2_mail WHERE id=" + mailId) == 0L, "unclaimed mail preserved");
  }

  private static void initRoutedMailSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE)");
      st.execute("INSERT INTO account(id,login) VALUES (1,'alice'),(2,'bob'),(3,'carol')");
      st.execute("CREATE TABLE game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER, slot_index INTEGER DEFAULT 0, name TEXT, "
          + "class_id INTEGER DEFAULT 1, level INTEGER DEFAULT 60, exp INTEGER DEFAULT 0, "
          + "gold INTEGER, dia INTEGER, "
          + "part_head INTEGER DEFAULT 0, part_upper INTEGER DEFAULT 0, part_lower INTEGER DEFAULT 0, "
          + "part_hand INTEGER DEFAULT 0, part_foot INTEGER DEFAULT 0, part_face INTEGER DEFAULT 0, "
          + "part_eye INTEGER DEFAULT 0, color_head INTEGER DEFAULT 0, color_upper INTEGER DEFAULT 0, "
          + "color_lower INTEGER DEFAULT 0, color_hand INTEGER DEFAULT 0, color_foot INTEGER DEFAULT 0, "
          + "color_face INTEGER DEFAULT 0, color_eye INTEGER DEFAULT 0, delete_at TEXT)");
      st.execute("INSERT INTO game_character(id,account_id,name,gold,dia) VALUES "
          + "(1,1,'Alice',5000,1000),(2,2,'Bob',5000,1000),(3,3,'Carol',5000,1000)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100, EquipInfo_EquipPart TEXT, src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT)");
      st.execute("CREATE TABLE item_detail (equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute("CREATE TABLE equipment_instance_status (instance_id INTEGER, kind TEXT, status_key TEXT, value REAL)");
      st.execute("CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      st.execute("CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute("CREATE TABLE character_quest (id INTEGER PRIMARY KEY, on_notice INTEGER DEFAULT 0, notice_order INTEGER)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES "
          + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
      st.execute("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES "
          + "(1,1,0,1001,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,7,'CRIT+5')");
    }
  }

  private static ServerConfig vanillaConfig(Path dbPath) {
    Path resourceRoot = Files.isDirectory(Path.of("resource-minimal"))
        ? Path.of("resource-minimal").toAbsolutePath().normalize()
        : Path.of("..", "resource-minimal").toAbsolutePath().normalize();
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot.toString(), ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Session gameSession(EmbeddedChannel ch, String login, long accountId, int charId) {
    var session = new Session("mail-test-" + login, ch, Stage.GAME);
    session.account(login);
    session.accountId(accountId);
    session.characterId(charId);
    session.villageEntry(true);
    session.combatPlayerHp(100.0);
    return session;
  }

  private static Packet nativeMailSendPacket(
      String receiver, String title, String message, long gold, long dia, long quartz,
      String tab, int slot, int count) {
    byte[] payload = new PacketWriter()
        .u32(0).u32(0)
        .bytes(RoleListBuilder.wstr(title))
        .u64(0L)
        .bytes(RoleListBuilder.wstr(receiver))
        .bytes(RoleListBuilder.wstr(message))
        .u64(gold).u64(dia).u64(quartz)
        .bytes(RoleListBuilder.wstr(""))
        .fieldTag("Items").u16(Phase8EconomyCodec.ARRAY_TAG).u32(1)
        .fieldTag("item_0").fieldTag("Apple::SendingMailItem")
        .bytes(RoleListBuilder.wstr(tab)).u32(slot).u32(count)
        .fieldTag("ExpireDate").u16(Phase8EconomyCodec.DATETIME_TAG).u64(0L)
        .toByteArray();
    return nativePacket(0x59D4, payload);
  }

  private static Packet nativePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = crcStep(crcStep(crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8),
        stream), stream >>> 8), opcode), opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int crcStep(int crc, int b) {
    int v = ((crc >>> 8) ^ (b & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((crc << 8) & 0xFFFF) ^ v;
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    var out = new ArrayList<Packet>();
    for (Object msg = ch.readOutbound(); msg != null; msg = ch.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        byte[] raw = new byte[buf.readableBytes()];
        buf.readBytes(raw);
        for (int off = 0; off + 6 <= raw.length; ) {
          int len = (raw[off] & 0xFF) | ((raw[off + 1] & 0xFF) << 8);
          if (len < 6 || len > raw.length - off) {
            break;
          }
          int op = (raw[off + 4] & 0xFF) | ((raw[off + 5] & 0xFF) << 8);
          byte[] body = new byte[len - 6];
          System.arraycopy(raw, off + 6, body, 0, body.length);
          out.add(new Packet(op, body));
          off += len;
        }
      } finally {
        buf.release();
      }
    }
    return out;
  }

  private static boolean hasPacketWithU32Result(List<Packet> packets, int opcode, long expectedResult) {
    for (var pkt : packets) {
      if (pkt.opcode() == opcode && pkt.bodyLength() >= 4
          && new PacketReader(pkt.body()).u32() == expectedResult) {
        return true;
      }
    }
    return false;
  }

  private record LedgerTotals(long gold, long dia, long items) {}

  private static LedgerTotals snapshotTotals(Database db) throws Exception {
    long totalGold =
        scalar(db, "SELECT COALESCE(SUM(gold),0) FROM game_character")
            + scalar(db, "SELECT COALESCE(SUM(amount),0) FROM trade_escrow_currency WHERE asset='GOLD' AND state='HELD'")
            + scalar(db, "SELECT COALESCE(SUM(gold),0) FROM track2_mail WHERE claimed=0");
    long totalDia =
        scalar(db, "SELECT COALESCE(SUM(dia),0) FROM game_character")
            + scalar(db, "SELECT COALESCE(SUM(amount),0) FROM trade_escrow_currency WHERE asset='DIA' AND state='HELD'")
            + scalar(db, "SELECT COALESCE(SUM(m.dia),0) FROM mail_currency_meta m JOIN track2_mail t ON t.id=m.mail_id WHERE t.claimed=0");
    long totalItems =
        scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory")
            + scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM trade_escrow_items WHERE state='HELD'")
            + scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM mail_attachments WHERE state='HELD'");
    return new LedgerTotals(totalGold, totalDia, totalItems);
  }

  private static void checkConserved(Database db, LedgerTotals expected, String label) throws Exception {
    LedgerTotals now = snapshotTotals(db);
    check(now.gold() == expected.gold(), label + " gold conserved");
    check(now.dia() == expected.dia(), label + " dia conserved");
    check(now.items() == expected.items(), label + " items conserved");
  }

  private static void checkNoHeldEscrow(Database db, String tradeId, String label) throws Exception {
    check(scalar(db, "SELECT COALESCE(SUM(amount),0) FROM trade_escrow_currency WHERE trade_id='" + tradeId + "' AND state='HELD'") == 0L,
        label + " held currency cleared");
    check(scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM trade_escrow_items WHERE trade_id='" + tradeId + "' AND state='HELD'") == 0L,
        label + " held items cleared");
  }

  private static void testFullBagPartialStackTradeRefund(Database db) throws Exception {
    var svc = new TradeTransactionService(db);
    var mail = new MailService(db);
    for (var m : mail.listDetailed(1L)) {
      mail.remove(1L, m.message().id());
    }
    // Prepare Alice's CONSUME_TAB (tab=1) as 32/32 full: slot 0 has 10 potions, slots 1..31 have full 99 stacks.
    exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=1");
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
        + "VALUES(1,100,0,5000,0,'Consume_Potion_01',12,'MIDDLE',0.0,10,0,1,0,NULL)");
    for (int slot = 1; slot < 32; slot++) {
      exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
          + "VALUES(1," + (100 + slot) + "," + slot + "," + (5000 + slot)
          + ",0,'Consume_Potion_01',12,'MIDDLE',0.0,99,0,1,0,NULL)");
    }
    long aliceGold0 = gold(db, 1L);
    long aliceDia0 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
    LedgerTotals baseline = snapshotTotals(db);

    // 1a. Full-bag partial stack escrow + cancelTrade merges back into slot 0 without RewardInventory.Full.
    var s1 = svc.beginOpenTrade(1L, 2L, "Bob");
    svc.putItem(1L, s1.tradeId(), 1, 0, 3, 5000L);
    svc.putCurrencyOffer(1L, s1.tradeId(), 300L, 100L);
    check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0") == 7L,
        "partial stack deducted in slot 0");
    checkConserved(db, baseline, "full-bag partial stack after escrow");
    var cancelled = svc.cancelTrade(1L, s1.tradeId());
    check("ROLLED_BACK".equals(cancelled.status()), "full-bag partial stack cancel ROLLED_BACK");
    check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0") == 10L,
        "partial stack merged back into original slot");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=1") == 32L,
        "no extra slot created on stack merge");
    check(gold(db, 1L) == aliceGold0 && scalar(db, "SELECT dia FROM game_character WHERE id=1") == aliceDia0,
        "currencies returned after full-bag stack cancel");
    checkNoHeldEscrow(db, s1.tradeId(), "full-bag partial stack cancel");
    checkConserved(db, baseline, "full-bag partial stack after cancel");

    // 1b. Same scenario via recoverPendingEscrows (crash recovery path).
    var s2 = svc.beginOpenTrade(1L, 2L, "Bob");
    svc.putItem(1L, s2.tradeId(), 1, 0, 3, 5000L);
    svc.putCurrencyOffer(1L, s2.tradeId(), 300L, 100L);
    checkConserved(db, baseline, "full-bag partial stack before recovery");
    var rec = TradeTransactionService.recoverPendingEscrows(db);
    check(rec.sessionsRolledBack() == 1 && rec.itemsReturned() == 1
        && rec.goldReturned() == 300L && rec.diaReturned() == 100L,
        "full-bag partial stack recovery report");
    check("ROLLED_BACK".equals(svc.getSession(s2.tradeId()).status()), "recovered session ROLLED_BACK");
    check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0") == 10L,
        "partial stack merged back on recovery");
    check(gold(db, 1L) == aliceGold0 && scalar(db, "SELECT dia FROM game_character WHERE id=1") == aliceDia0,
        "currencies returned on recovery");
    checkNoHeldEscrow(db, s2.tradeId(), "full-bag partial stack recovery");
    checkConserved(db, baseline, "full-bag partial stack after recovery");

    // 1c. Partial merge hitting MaxStackCount=99 overflows remainder to system mail.
    exec(db, "UPDATE character_inventory SET stack_count=99 WHERE character_id=1 AND tab=1 AND slot_index=0");
    LedgerTotals overflowBase = snapshotTotals(db);
    var s3 = svc.beginOpenTrade(1L, 2L, "Bob");
    svc.putItem(1L, s3.tradeId(), 1, 0, 3, 5000L);
    // Simulate stack growing to 98 while 3 are escrowed (only 1 space remains in slot 0).
    exec(db, "UPDATE character_inventory SET stack_count=98 WHERE character_id=1 AND tab=1 AND slot_index=0");
    LedgerTotals afterGrow = new LedgerTotals(overflowBase.gold(), overflowBase.dia(), overflowBase.items() + 2);
    svc.cancelTrade(1L, s3.tradeId());
    check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0") == 99L,
        "slot 0 capped at MaxStackCount=99");
    checkConserved(db, afterGrow, "partial merge + mail overflow conserved");
    var overflowInbox = mail.listDetailed(1L);
    check(overflowInbox.size() == 1 && overflowInbox.getFirst().attachments().size() == 1
        && overflowInbox.getFirst().attachments().getFirst().stackCount() == 2,
        "overflow remainder 2 delivered via system mail");
    exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=31");
    mail.claimDetailed(1L, overflowInbox.getFirst().message().id());
    mail.remove(1L, overflowInbox.getFirst().message().id());
    exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index>=1");
  }

  private static void testFullBagEquipmentRefundToMail(Database db) throws Exception {
    var svc = new TradeTransactionService(db);
    var mail = new MailService(db);
    // Clear any leftover Alice mails from earlier tests.
    for (var m : mail.listDetailed(1L)) {
      mail.remove(1L, m.message().id());
    }
    int equipSlot = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE character_id=1 AND item_serial=1001 AND equipped=0");
    long aliceGold0 = gold(db, 1L);
    long aliceDia0 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
    LedgerTotals beforeFill = snapshotTotals(db);

    // 2a. Escrow non-stackable enhanced equipment, then fill all 32 slots in EQUIPMENT_TAB (tab=0).
    var s1 = svc.beginOpenTrade(1L, 2L, "Bob");
    svc.putItem(1L, s1.tradeId(), 0, equipSlot, 1, 1001L);
    svc.putCurrencyOffer(1L, s1.tradeId(), 200L, 50L);
    checkConserved(db, beforeFill, "equip escrow before bag fill");
    int filled = 0;
    for (int slot = 0; slot < 32; slot++) {
      if (scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=0 AND equipped=0 AND slot_index=" + slot) == 0L) {
        exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
            + "VALUES(1," + (700 + slot) + "," + slot + "," + (7000 + slot)
            + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0)");
        filled++;
      }
    }
    LedgerTotals baseline = new LedgerTotals(beforeFill.gold(), beforeFill.dia(), beforeFill.items() + filled);
    var cancelled = svc.cancelTrade(1L, s1.tradeId());
    check("ROLLED_BACK".equals(cancelled.status()), "full-bag equip cancel ROLLED_BACK");
    check(gold(db, 1L) == aliceGold0 && scalar(db, "SELECT dia FROM game_character WHERE id=1") == aliceDia0,
        "currencies returned on full-bag equip cancel");
    checkNoHeldEscrow(db, s1.tradeId(), "full-bag equip cancel");
    checkConserved(db, baseline, "full-bag equip cancel conserved");
    var inbox1 = mail.listDetailed(1L);
    check(inbox1.size() == 1 && inbox1.getFirst().attachments().size() == 1
        && inbox1.getFirst().attachments().getFirst().itemUid() == 1001L,
        "equipment refunded to system mail attachment");
    // Both parties can immediately start a new trade.
    var probe = svc.beginOpenTrade(1L, 2L, "Bob");
    svc.cancelTrade(2L, probe.tradeId());
    // Free 1 slot and claim refunded equipment from mail.
    exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=0 AND item_serial>=7000 AND slot_index=31");
    LedgerTotals afterFree = new LedgerTotals(baseline.gold(), baseline.dia(), baseline.items() - 1);
    mail.claimDetailed(1L, inbox1.getFirst().message().id());
    mail.remove(1L, inbox1.getFirst().message().id());
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 1L,
        "claimed refunded equipment back to Alice");
    check(scalar(db, "SELECT enhance_level FROM character_inventory WHERE item_serial=1001") == 7L,
        "claimed refunded equipment preserved enhance_level");
    checkConserved(db, afterFree, "after claiming refunded equipment");

    // 2b. Same full-bag equipment refund via recoverPendingEscrows + idempotency check.
    int newEquipSlot = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE character_id=1 AND item_serial=1001 AND equipped=0");
    var s2 = svc.beginOpenTrade(1L, 2L, "Bob");
    svc.putItem(1L, s2.tradeId(), 0, newEquipSlot, 1, 1001L);
    svc.putCurrencyOffer(1L, s2.tradeId(), 150L, 25L);
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
        + "VALUES(1,799," + newEquipSlot + ",7999,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0)");
    LedgerTotals recBase = new LedgerTotals(afterFree.gold(), afterFree.dia(), afterFree.items() + 1);
    var rec1 = TradeTransactionService.recoverPendingEscrows(db);
    check(rec1.sessionsRolledBack() == 1 && rec1.itemsReturned() == 1
        && rec1.goldReturned() == 150L && rec1.diaReturned() == 25L,
        "full-bag equip recovery report");
    var rec2 = TradeTransactionService.recoverPendingEscrows(db);
    check(rec2.sessionsRolledBack() == 0 && rec2.itemsReturned() == 0,
        "full-bag equip recovery idempotent");
    var inbox2 = mail.listDetailed(1L);
    check(inbox2.size() == 1 && inbox2.getFirst().attachments().size() == 1,
        "recovery created exactly one mail without duplicates");
    checkConserved(db, recBase, "full-bag equip recovery conserved");
    exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=0 AND item_serial>=7000");
    mail.claimDetailed(1L, inbox2.getFirst().message().id());
    mail.remove(1L, inbox2.getFirst().message().id());
  }

  private static void testRecoveryIsolatesSingleCorruptSession(Database db) throws Exception {
    var svc = new TradeTransactionService(db);
    exec(db, "INSERT OR REPLACE INTO game_character(id,name,gold,dia,level) VALUES (14,'Dave',1000,100,60)");
    long aliceGold0 = gold(db, 1L);
    long aliceDia0 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
    var bad = svc.beginOpenTrade(14L, 3L, "Carol");
    svc.putCurrencyOffer(14L, bad.tradeId(), 100L, 10L);
    var good = svc.beginOpenTrade(1L, 2L, "Bob");
    svc.putCurrencyOffer(1L, good.tradeId(), 250L, 40L);
    // Corrupt the bad session by removing Dave from game_character so refund throws non-full-bag error.
    exec(db, "DELETE FROM game_character WHERE id=14");

    var report = TradeTransactionService.recoverPendingEscrows(db);
    check(report.sessionsRolledBack() == 1 && report.goldReturned() == 250L && report.diaReturned() == 40L,
        "isolated recovery succeeded for healthy session despite corrupt sibling");
    check("ROLLED_BACK".equals(svc.getSession(good.tradeId()).status()), "healthy session rolled back");
    check("OPEN".equals(svc.getSession(bad.tradeId()).status()), "corrupt session left untouched");
    check(gold(db, 1L) == aliceGold0 && scalar(db, "SELECT dia FROM game_character WHERE id=1") == aliceDia0,
        "healthy session currencies restored");
    checkNoHeldEscrow(db, good.tradeId(), "healthy recovered session");
    // Healthy participants can immediately open a new trade.
    var next = svc.beginOpenTrade(1L, 2L, "Bob");
    svc.cancelTrade(1L, next.tradeId());
    // Clean up corrupt test fixture rows.
    exec(db, "DELETE FROM trade_escrow_currency WHERE trade_id='" + bad.tradeId() + "'");
    exec(db, "DELETE FROM trade_sessions WHERE trade_id='" + bad.tradeId() + "'");
  }

  private static void testCrossChannelUidCollisionSnapshotRekey() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-uid-collision-rekey-");
    try (Database db = new Database(dir.resolve("rekey.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        EnchantService.ensureSchema(conn);
        MailService.ensureSchema(conn);
        st.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing("
            + "instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,"
            + "character_id INTEGER NOT NULL, misses INTEGER NOT NULL CHECK(misses BETWEEN 0 AND 10))");
        st.execute("CREATE TABLE IF NOT EXISTS economy_enhance_pity("
            + "instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,"
            + "item_uid INTEGER NOT NULL UNIQUE, level INTEGER NOT NULL CHECK(level BETWEEN 0 AND 20),"
            + "misses INTEGER NOT NULL CHECK(misses BETWEEN 0 AND 100)) STRICT");
      }
      Phase9Auction.installSchema(db);
      TradeTransactionService.installSchema(db);

      var trade = new TradeTransactionService(db, java.time.Clock.systemUTC(), 0L);
      var mail = new MailService(db);

      // 1. Trade commit with UID collision + cross-channel held UID avoidance.
      long uid1 = 41001L;
      int slot1 = seedEnchantedPityEquip(db, 1L, uid1);
      var t1 = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, t1.tradeId(), 0, slot1, 1, uid1);
      injectCollidingThirdPartyItem(db, 3L, uid1, "CAROL_T1");
      // Occupy the next 3 split UIDs in mail_attachments, auction_listings, and economy_escrow_pity
      // to verify escrowHasHeldUid skips all three channels.
      long seqBase = 0x5000000000000001L;
      exec(db, "INSERT INTO track2_mail(id,owner,milestone,title,message,sent_at,gold,item,quantity) "
          + "VALUES(9001,3,-9001,'hold','hold',1,0,'Equip_Blade_01',1)");
      exec(db, "INSERT INTO mail_attachments(mail_id,item_uid,origin_uid,item_id,item_row_id,grade,"
          + "durability,stack_count,enhance_level,option_choice,tab,origin_slot,state) "
          + "VALUES(9001," + seqBase + "," + seqBase + ",'Equip_Blade_01',10,'RARE',100.0,1,0,NULL,0,0,'HELD')");
      exec(db, "INSERT INTO auction_listings(listing_id,seller_id,item_uid,origin_uid,item_id,item_row_id,"
          + "category,grade,durability,item_level,stack_count,enhance_level,option_choice,tab,origin_slot,"
          + "buyout_price,start_bid,current_bid,current_bidder_id,fee_bps,created_at,expires_at,status) "
          + "VALUES(9002,3," + (seqBase + 1L) + "," + (seqBase + 1L)
          + ",'Equip_Blade_01',10,'010101','RARE',100.0,60,1,0,NULL,0,0,500,0,0,0,500,1000,99999,'ACTIVE')");
      exec(db, "INSERT INTO economy_escrow_pity(item_uid,old_misses,ledger_level,ledger_misses) "
          + "VALUES(" + (seqBase + 2L) + ",1,1,1)");
      var confirmed1 = trade.firstConfirm(1L, t1.tradeId(), trade.getSession(t1.tradeId()).version());
      trade.secondConfirmAndSettle(2L, t1.tradeId(), confirmed1.version());
      long newUid1 = assertRekeyedEquipIntact(db, 2L, uid1, 3L, "CAROL_T1", "trade commit collision");
      check(newUid1 == seqBase + 3L, "reallocation skipped held mail/auction/snapshot UIDs");
      exec(db, "DELETE FROM economy_escrow_pity WHERE item_uid=" + (seqBase + 2L));
      exec(db, "DELETE FROM auction_listings WHERE listing_id=9002");
      exec(db, "DELETE FROM mail_attachments WHERE mail_id=9001");
      exec(db, "UPDATE track2_mail SET deleted=1 WHERE id=9001");
      exec(db, "DELETE FROM track2_mail WHERE id=9001");

      // 2. Trade cancel full-bag mail fallback with UID collision, then mail claim.
      long uid2 = 41002L;
      int slot2 = seedEnchantedPityEquip(db, 1L, uid2);
      var t2 = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, t2.tradeId(), 0, slot2, 1, uid2);
      injectCollidingThirdPartyItem(db, 3L, uid2, "CAROL_T2");
      fillEquipTab(db, 1L, 8100);
      trade.cancelTrade(1L, t2.tradeId());
      check(scalar(db, "SELECT count(*) FROM economy_escrow_enchants WHERE item_uid=" + uid2) == 0L
          && scalar(db, "SELECT count(*) FROM economy_escrow_pity WHERE item_uid=" + uid2) == 0L,
          "trade full-bag mail fallback rekeyed old snapshot immediately");
      var refundInbox = mail.listDetailed(1L);
      check(refundInbox.size() == 1 && refundInbox.getFirst().attachments().size() == 1,
          "trade full-bag fallback delivered mail");
      long mailUid2 = refundInbox.getFirst().attachments().getFirst().itemUid();
      check(mailUid2 != uid2, "trade full-bag mail carries reallocated non-colliding UID");
      exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=0 AND item_serial>=8100");
      mail.claimDetailed(1L, refundInbox.getFirst().message().id());
      mail.remove(1L, refundInbox.getFirst().message().id());
      long newUid2 = assertRekeyedEquipIntact(db, 1L, uid2, 3L, "CAROL_T2", "trade full-bag mail claim");
      check(newUid2 == mailUid2, "trade full-bag mail claimed with rekeyed UID");

      // 3. Ordinary mail claim with UID collision.
      long uid3 = 41003L;
      int slot3 = seedEnchantedPityEquip(db, 1L, uid3);
      var sent = mail.sendMail(1L, "Bob", "CollideMail", "enchanted+pity", 0L, 0L, 0L,
          List.of(new AttachmentSpec(0, slot3, 1)));
      injectCollidingThirdPartyItem(db, 3L, uid3, "CAROL_M3");
      mail.claimDetailed(2L, sent.mailId());
      mail.remove(2L, sent.mailId());
      assertRekeyedEquipIntact(db, 2L, uid3, 3L, "CAROL_M3", "ordinary mail claim collision");

      // 4. Auction buyout with UID collision.
      long uid4 = 41004L;
      int slot4 = seedEnchantedPityEquip(db, 1L, uid4);
      var buyListing = Phase9Auction.listItem(db, 1L, 0, slot4, 1, 500L, 0L, 1, 3000L);
      injectCollidingThirdPartyItem(db, 3L, uid4, "CAROL_A4");
      Phase9Auction.buyout(db, 2L, buyListing.listingId(), 3010L);
      long newUid4 = assertRekeyedEquipIntact(db, 2L, uid4, 3L, "CAROL_A4", "auction buyout collision");
      check(scalar(db, "SELECT item_uid FROM auction_listings WHERE listing_id=" + buyListing.listingId()) == newUid4,
          "auction_listings.item_uid updated on buyout collision");

      // 5a. Auction cancel direct restore with UID collision.
      long uid5 = 41005L;
      int slot5 = seedEnchantedPityEquip(db, 1L, uid5);
      var cancelDirect = Phase9Auction.listItem(db, 1L, 0, slot5, 1, 500L, 0L, 1, 3020L);
      injectCollidingThirdPartyItem(db, 3L, uid5, "CAROL_A5");
      Phase9Auction.cancelListing(db, 1L, cancelDirect.listingId(), 3030L);
      long newUid5 = assertRekeyedEquipIntact(db, 1L, uid5, 3L, "CAROL_A5", "auction cancel direct collision");
      check(scalar(db, "SELECT item_uid FROM auction_listings WHERE listing_id=" + cancelDirect.listingId()) == newUid5,
          "auction_listings.item_uid updated on cancel collision");

      // 5b. Auction cancel full-bag mail fallback with UID collision, then claim.
      long uid6 = 41006L;
      int slot6 = seedEnchantedPityEquip(db, 1L, uid6);
      var cancelFull = Phase9Auction.listItem(db, 1L, 0, slot6, 1, 500L, 0L, 1, 3040L);
      injectCollidingThirdPartyItem(db, 3L, uid6, "CAROL_A6");
      fillEquipTab(db, 1L, 8200);
      Phase9Auction.cancelListing(db, 1L, cancelFull.listingId(), 3050L);
      check(scalar(db, "SELECT count(*) FROM economy_escrow_enchants WHERE item_uid=" + uid6) == 0L
          && scalar(db, "SELECT count(*) FROM economy_escrow_pity WHERE item_uid=" + uid6) == 0L,
          "auction cancel full-bag fallback rekeyed old snapshot immediately");
      var auctionInbox = mail.listDetailed(1L);
      check(auctionInbox.size() == 1 && auctionInbox.getFirst().attachments().size() == 1,
          "auction cancel full-bag fallback delivered mail");
      long mailUid6 = auctionInbox.getFirst().attachments().getFirst().itemUid();
      check(mailUid6 != uid6, "auction cancel full-bag mail carries reallocated UID");
      exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=0 AND item_serial>=8200");
      mail.claimDetailed(1L, auctionInbox.getFirst().message().id());
      mail.remove(1L, auctionInbox.getFirst().message().id());
      long newUid6 = assertRekeyedEquipIntact(db, 1L, uid6, 3L, "CAROL_A6", "auction cancel full-bag mail claim");
      check(newUid6 == mailUid6, "auction cancel full-bag mail claimed with rekeyed UID");
    }
  }

  private static int seedEnchantedPityEquip(Database db, long ownerId, long uid) throws Exception {
    int slot = freeEquipSlot(db, ownerId);
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
        + "VALUES(" + ownerId + "," + (400 + slot) + "," + slot + "," + uid
        + ",0,'Equip_Blade_01',10,'RARE',91.0,1,0,0,9,'REKEY_OPT_" + uid + "')");
    long invId = scalar(db, "SELECT id FROM character_inventory WHERE character_id=" + ownerId
        + " AND item_serial=" + uid + " AND item_serial_hi=0");
    exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
        + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at) "
        + "VALUES(" + ownerId + "," + invId + ",0,'ENCH_" + uid + "','SCROLL_" + uid
        + "','RARE','ATK','PLUS',55.5,0.25,88,1700000999)");
    exec(db, "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES("
        + invId + "," + ownerId + ",6)");
    exec(db, "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES("
        + invId + "," + uid + ",9,6)");
    return slot;
  }

  private static void injectCollidingThirdPartyItem(
      Database db, long thirdPartyId, long uid, String marker) throws Exception {
    int slot = freeEquipSlot(db, thirdPartyId);
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
        + "VALUES(" + thirdPartyId + "," + (500 + slot) + "," + slot + "," + uid
        + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,2,'" + marker + "')");
  }

  private static void fillEquipTab(Database db, long ownerId, int serialBase) throws Exception {
    for (int slot = 0; slot < 32; slot++) {
      if (scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=" + ownerId
          + " AND tab=0 AND equipped=0 AND slot_index=" + slot) == 0L) {
        exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
            + "VALUES(" + ownerId + "," + (serialBase + slot) + "," + slot + "," + (serialBase + slot)
            + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0)");
      }
    }
  }

  private static long assertRekeyedEquipIntact(
      Database db, long targetOwner, long oldUid, long thirdPartyOwner, String thirdPartyMarker, String phase)
      throws Exception {
    long invId = scalar(db, "SELECT id FROM character_inventory WHERE character_id=" + targetOwner
        + " AND option_choice='REKEY_OPT_" + oldUid + "'");
    check(invId > 0L, phase + ": target received restored item");
    long newUid = scalar(db,
        "SELECT ((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)) FROM character_inventory WHERE id=" + invId);
    check(newUid != oldUid && (newUid >>> 32) == 0x50000000L, phase + ": item reallocated to non-colliding high-segment UID");
    check(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=" + invId
        + " AND character_id=" + targetOwner + " AND enchant_id='ENCH_" + oldUid + "'"
        + " AND scroll_item_id='SCROLL_" + oldUid + "' AND stat_value=55.5 AND relative_rate=0.25") == 1L,
        phase + ": enchant preserved 100%");
    check(scalar(db, "SELECT count(*) FROM solo_enhance_blessing WHERE instance_id=" + invId
        + " AND character_id=" + targetOwner + " AND misses=6") == 1L,
        phase + ": solo_enhance_blessing preserved 100%");
    check(scalar(db, "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=" + invId
        + " AND item_uid=" + newUid + " AND level=9 AND misses=6") == 1L,
        phase + ": economy_enhance_pity preserved with rekeyed UID");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_enchants WHERE item_uid IN (" + oldUid + "," + newUid + ")") == 0L,
        phase + ": zero residual enchant snapshots");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_pity WHERE item_uid IN (" + oldUid + "," + newUid + ")") == 0L,
        phase + ": zero residual pity snapshots");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=" + thirdPartyOwner
        + " AND item_serial=" + oldUid + " AND item_serial_hi=0 AND enhance_level=2"
        + " AND option_choice='" + thirdPartyMarker + "'") == 1L,
        phase + ": third-party colliding item untouched");
    return newUid;
  }

  private static void testWalletCapCurrencyRefundFallback() throws Exception {
    String[] paths = {"cancel", "disconnect", "expire", "recover"};
    for (String path : paths) {
      runWalletCapRefundScenario(path, true);
      runWalletCapRefundScenario(path, false);
    }
    runWalletCapMixedCurrencyAndBoundsScenario();
  }

  private static void runWalletCapRefundScenario(String path, boolean isGold) throws Exception {
    String label = path + "-" + (isGold ? "gold" : "dia");
    Path dir = Files.createTempDirectory("jfzr-wallet-cap-" + label + "-");
    try (Database db = new Database(dir.resolve("cap.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      exec(db, "UPDATE game_character SET name='Charlie' WHERE id=3");
      exec(db, "UPDATE game_character SET gold=50000, dia=50000 WHERE id=1");
      var svc = new TradeTransactionService(db);
      var mail = new MailService(db);
      mail.listDetailed(1L);
      long escrowAmount = 10_000L;
      long nearCap = (long) Integer.MAX_VALUE - 100L;

      var session = svc.beginOpenTrade(1L, 2L, "Bob");
      String tradeId = session.tradeId();
      svc.putCurrency(1L, tradeId, isGold ? "GOLD" : "DIA", escrowAmount);
      svc.putItem(2L, tradeId, 0, 0, 1, 2001L);

      // Simulate external credit while trade is OPEN pushing Alice's wallet to Integer.MAX_VALUE - 100.
      if (isGold) {
        exec(db, "UPDATE game_character SET gold=" + nearCap + " WHERE id=1");
      } else {
        exec(db, "UPDATE game_character SET dia=" + nearCap + " WHERE id=1");
      }
      LedgerTotals expectedTotals = snapshotTotals(db);

      if ("cancel".equals(path)) {
        var cancelled = svc.cancelTrade(1L, tradeId);
        check("ROLLED_BACK".equals(cancelled.status()), label + " cancelTrade status ROLLED_BACK");
      } else if ("disconnect".equals(path)) {
        P12SocialService.onCharacterDisconnect(db, 1L);
      } else if ("expire".equals(path)) {
        exec(db, "UPDATE trade_sessions SET updated_at=100 WHERE trade_id='" + tradeId + "'");
        var report = TradeTransactionService.expireStaleSessions(db, 1000L, 60L, 60L);
        check(report.sessionsRolledBack() == 1 && report.itemsReturned() == 1
            && report.goldReturned() == (isGold ? escrowAmount : 0L)
            && report.diaReturned() == (isGold ? 0L : escrowAmount),
            label + " expireStaleSessions report");
      } else {
        var report = TradeTransactionService.recoverPendingEscrows(db);
        check(report.sessionsRolledBack() == 1 && report.itemsReturned() == 1
            && report.goldReturned() == (isGold ? escrowAmount : 0L)
            && report.diaReturned() == (isGold ? 0L : escrowAmount),
            label + " recoverPendingEscrows report");
      }

      check("ROLLED_BACK".equals(svc.getSession(tradeId).status()), label + " session ROLLED_BACK");
      checkNoHeldEscrow(db, tradeId, label);
      check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001") == 2L,
          label + " Bob equipment uid=2001 restored to inventory");
      check(scalar(db, "SELECT enhance_level FROM character_inventory WHERE item_serial=2001") == 3L,
          label + " Bob equipment enhance_level preserved");

      // Alice received exactly one system mail carrying the refunded currency; wallet unchanged at nearCap.
      check(gold(db, 1L) == (isGold ? nearCap : 50_000L), label + " Alice gold wallet preserved");
      check(scalar(db, "SELECT dia FROM game_character WHERE id=1") == (isGold ? 50_000L : nearCap),
          label + " Alice dia wallet preserved");
      var inbox = mail.listDetailed(1L);
      check(inbox.size() == 1, label + " exactly one refund mail delivered");
      var detail = inbox.getFirst();
      check("TRADE".equals(detail.mailKind())
          && "冒险者协会".equals(detail.senderName()),
          label + " refund mail sender and kind");
      check(detail.message().gold() == (isGold ? escrowAmount : 0L)
          && detail.dia() == (isGold ? 0L : escrowAmount),
          label + " refund mail currency exact");
      checkConserved(db, expectedTotals, label + " after refund");

      // Repeated crash recovery must be idempotent and never create duplicate mail.
      var repeat = TradeTransactionService.recoverPendingEscrows(db);
      check(repeat.sessionsRolledBack() == 0 && repeat.itemsReturned() == 0
          && repeat.goldReturned() == 0L && repeat.diaReturned() == 0L,
          label + " repeated recovery idempotent");
      check(mail.listDetailed(1L).size() == 1, label + " no duplicate mail after repeated recovery");
      checkConserved(db, expectedTotals, label + " after repeated recovery");

      // Bob can immediately open a new trade with Charlie (no permanent OPEN deadlock).
      var next = svc.beginOpenTrade(2L, 3L, "Charlie");
      check("OPEN".equals(next.status()), label + " Bob immediately opened new trade with Charlie");
      svc.cancelTrade(2L, next.tradeId());
    }
  }

  private static void runWalletCapMixedCurrencyAndBoundsScenario() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-wallet-cap-mixed-");
    try (Database db = new Database(dir.resolve("mixed.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      exec(db, "UPDATE game_character SET gold=50000, dia=50000 WHERE id=1");
      var svc = new TradeTransactionService(db);
      var mail = new MailService(db);
      mail.listDetailed(1L);
      var session = svc.beginOpenTrade(1L, 2L, "Bob");
      String tradeId = session.tradeId();

      // 1. Entry upper-bound validation rejects amounts > Integer.MAX_VALUE.
      long overCap = (long) Integer.MAX_VALUE + 1L;
      boolean rejectedGold = false;
      try {
        svc.putCurrency(1L, tradeId, "GOLD", overCap);
      } catch (IllegalArgumentException expected) {
        rejectedGold = true;
      }
      check(rejectedGold, "putCurrency rejects GOLD > Integer.MAX_VALUE");

      boolean rejectedDia = false;
      try {
        svc.putCurrency(1L, tradeId, "DIA", overCap);
      } catch (IllegalArgumentException expected) {
        rejectedDia = true;
      }
      check(rejectedDia, "putCurrency rejects DIA > Integer.MAX_VALUE");

      boolean rejectedOffer = false;
      try {
        svc.putCurrencyOffer(1L, tradeId, overCap, 10L);
      } catch (IllegalArgumentException expected) {
        rejectedOffer = true;
      }
      check(rejectedOffer, "putCurrencyOffer rejects gold > Integer.MAX_VALUE");

      boolean rejectedOfferDia = false;
      try {
        svc.putCurrencyOffer(1L, tradeId, 10L, overCap);
      } catch (IllegalArgumentException expected) {
        rejectedOfferDia = true;
      }
      check(rejectedOfferDia, "putCurrencyOffer rejects dia > Integer.MAX_VALUE");

      // 2. Simultaneous GOLD + DIA escrow where only GOLD overflows: GOLD -> mail, DIA -> wallet.
      long nearCap = (long) Integer.MAX_VALUE - 100L;
      svc.putCurrencyOffer(1L, tradeId, 10_000L, 500L);
      exec(db, "UPDATE game_character SET gold=" + nearCap + " WHERE id=1");
      LedgerTotals expectedTotals = snapshotTotals(db);

      var cancelled = svc.cancelTrade(1L, tradeId);
      check("ROLLED_BACK".equals(cancelled.status()), "mixed overflow cancel ROLLED_BACK");
      checkNoHeldEscrow(db, tradeId, "mixed overflow");
      check(gold(db, 1L) == nearCap, "mixed overflow Alice gold stayed at nearCap");
      check(scalar(db, "SELECT dia FROM game_character WHERE id=1") == 50_000L,
          "mixed overflow Alice non-overflowing dia credited directly to wallet");
      var inbox = mail.listDetailed(1L);
      check(inbox.size() == 1 && inbox.getFirst().message().gold() == 10_000
          && inbox.getFirst().dia() == 0L,
          "mixed overflow delivered only overflowing gold via system mail");
      checkConserved(db, expectedTotals, "mixed overflow conserved");
    }
  }

  private static void testSoftDeletedTradeRefundMailKindAndGuards() throws Exception {
    String[] paths = {"cancel", "disconnect", "expire", "recover"};
    for (String path : paths) {
      runSoftDeletedFullWalletTradeRefund(path, true);
      runSoftDeletedFullWalletTradeRefund(path, false);
    }
    runSoftDeletedFullBagEquipmentTradeRefund("cancel");
    runSoftDeletedFullBagEquipmentTradeRefund("recover");
    runSoftDeletedFullBagPartialStackTradeRefund();
    runSoftDeletedMailSystemGuardAndPhysicalDeleteIsolation();
  }

  private static void runSoftDeletedFullWalletTradeRefund(String path, boolean isGold)
      throws Exception {
    String label = "softdel-wallet-" + path + "-" + (isGold ? "gold" : "dia");
    Path dir = Files.createTempDirectory("jfzr-" + label + "-");
    try (Database db = new Database(dir.resolve("softdel.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      exec(db, "UPDATE game_character SET gold=5000, dia=1000 WHERE id=1");
      exec(db, "UPDATE game_character SET gold=10000, dia=1000 WHERE id=2");
      var svc = new TradeTransactionService(db);
      new MailService(db).listDetailed(1L);
      long aliceEscrow = isGold ? 1_000L : 100L;
      var session = svc.beginOpenTrade(1L, 2L, "Bob");
      String tradeId = session.tradeId();
      svc.putCurrency(1L, tradeId, isGold ? "GOLD" : "DIA", aliceEscrow);
      svc.putCurrency(2L, tradeId, "GOLD", 4_000L);
      check(gold(db, 2L) == 6_000L, label + " Bob remaining wallet is 6000");

      String walletCol = isGold ? "gold" : "dia";
      exec(db, "UPDATE game_character SET " + walletCol + "=" + Integer.MAX_VALUE
          + ", delete_at='2026-01-01' WHERE id=1");
      LedgerTotals expectedTotals = snapshotTotals(db);
      triggerTradeRefundPath(db, svc, tradeId, path, 2L);

      check("ROLLED_BACK".equals(svc.getSession(tradeId).status()), label + " status ROLLED_BACK");
      checkNoHeldEscrow(db, tradeId, label);
      check(scalar(db, "SELECT count(*) FROM trade_escrow_currency WHERE trade_id='" + tradeId
          + "' AND state='RETURNED'") == 2L, label + " all escrow currency RETURNED");
      check(gold(db, 2L) == 10_000L, label + " Bob wallet restored to 10000");
      check(scalar(db, "SELECT count(*) FROM track2_mail m JOIN mail_currency_meta cm "
          + "ON cm.mail_id=m.id WHERE m.owner=1 AND m.claimed=0 AND m.deleted=0 "
          + "AND cm.mail_kind='TRADE' AND m.gold=" + (isGold ? aliceEscrow : 0L)
          + " AND cm.dia=" + (isGold ? 0L : aliceEscrow)) == 1L,
          label + " Alice received exactly one TRADE refund mail");
      checkConserved(db, expectedTotals, label + " after refund");

      var repeat = TradeTransactionService.recoverPendingEscrows(db);
      check(repeat.sessionsRolledBack() == 0, label + " repeated recovery idempotent");
      check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1 AND deleted=0") == 1L,
          label + " no duplicate mail after repeated recovery");
      var next = svc.beginOpenTrade(2L, 3L, "Carol");
      check("OPEN".equals(next.status()), label + " Bob immediately opened new trade");
      svc.cancelTrade(2L, next.tradeId());
    }
  }

  private static void triggerTradeRefundPath(
      Database db, TradeTransactionService svc, String tradeId, String path, long actorId)
      throws Exception {
    if ("cancel".equals(path)) {
      svc.cancelTrade(actorId, tradeId);
    } else if ("disconnect".equals(path)) {
      P12SocialService.onCharacterDisconnect(db, actorId);
    } else if ("expire".equals(path)) {
      exec(db, "UPDATE trade_sessions SET updated_at=100 WHERE trade_id='" + tradeId + "'");
      var report = TradeTransactionService.expireStaleSessions(db, 1000L, 60L, 60L);
      check(report.sessionsRolledBack() == 1, path + " expireStaleSessions rolled back 1");
    } else {
      var report = TradeTransactionService.recoverPendingEscrows(db);
      check(report.sessionsRolledBack() == 1, path + " recoverPendingEscrows rolled back 1");
    }
  }

  private static void runSoftDeletedFullBagEquipmentTradeRefund(String path) throws Exception {
    String label = "softdel-equip-" + path;
    Path dir = Files.createTempDirectory("jfzr-" + label + "-");
    try (Database db = new Database(dir.resolve("equip.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var svc = new TradeTransactionService(db);
      new MailService(db).listDetailed(1L);
      var session = svc.beginOpenTrade(1L, 2L, "Bob");
      String tradeId = session.tradeId();
      svc.putItem(1L, tradeId, 0, 0, 1, 1001L);
      svc.putItem(2L, tradeId, 0, 0, 1, 2001L);
      svc.putCurrency(2L, tradeId, "GOLD", 1_500L);
      for (int slot = 0; slot < 32; slot++) {
        if (scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 "
            + "AND tab=0 AND equipped=0 AND slot_index=" + slot) == 0L) {
          exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
              + "VALUES(1," + (800 + slot) + "," + slot + "," + (8000 + slot)
              + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0)");
        }
      }
      exec(db, "UPDATE game_character SET delete_at='2026-01-01' WHERE id=1");
      LedgerTotals expectedTotals = snapshotTotals(db);
      triggerTradeRefundPath(db, svc, tradeId, path, 2L);

      check("ROLLED_BACK".equals(svc.getSession(tradeId).status()), label + " status ROLLED_BACK");
      checkNoHeldEscrow(db, tradeId, label);
      check(scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE trade_id='" + tradeId
          + "' AND state='RETURNED'") == 2L, label + " all escrow items RETURNED");
      check(gold(db, 2L) == 5_000L, label + " Bob gold returned");
      check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001") == 2L,
          label + " Bob equipment returned");
      check(scalar(db, "SELECT count(*) FROM track2_mail m JOIN mail_currency_meta cm "
          + "ON cm.mail_id=m.id JOIN mail_attachments ma ON ma.mail_id=m.id "
          + "WHERE m.owner=1 AND m.claimed=0 AND cm.mail_kind='TRADE' AND ma.state='HELD' "
          + "AND ma.item_uid=1001 AND ma.enhance_level=7") == 1L,
          label + " Alice received TRADE attachment mail preserving uid and enhance_level");
      checkConserved(db, expectedTotals, label + " items and currency conserved");
    }
  }

  private static void runSoftDeletedFullBagPartialStackTradeRefund() throws Exception {
    String label = "softdel-stack-cancel";
    Path dir = Files.createTempDirectory("jfzr-" + label + "-");
    try (Database db = new Database(dir.resolve("stack.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var svc = new TradeTransactionService(db);
      new MailService(db).listDetailed(1L);
      exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND tab=1");
      exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
          + "VALUES(1,100,0,5000,0,'Consume_Potion_01',12,'MIDDLE',0.0,99,0,1)");
      for (int slot = 1; slot < 32; slot++) {
        exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
            + "VALUES(1," + (100 + slot) + "," + slot + "," + (5000 + slot)
            + ",0,'Consume_Potion_01',12,'MIDDLE',0.0,99,0,1)");
      }
      var session = svc.beginOpenTrade(1L, 2L, "Bob");
      String tradeId = session.tradeId();
      svc.putItem(1L, tradeId, 1, 0, 3, 5000L);
      svc.putCurrency(2L, tradeId, "GOLD", 1_000L);
      exec(db, "UPDATE character_inventory SET stack_count=98 WHERE character_id=1 AND tab=1 "
          + "AND slot_index=0");
      exec(db, "UPDATE game_character SET delete_at='2026-01-01' WHERE id=1");
      LedgerTotals expectedTotals = snapshotTotals(db);

      svc.cancelTrade(2L, tradeId);
      check("ROLLED_BACK".equals(svc.getSession(tradeId).status()), label + " status ROLLED_BACK");
      checkNoHeldEscrow(db, tradeId, label);
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 "
          + "AND slot_index=0") == 99L, label + " slot 0 merged to 99");
      check(gold(db, 2L) == 5_000L, label + " Bob gold returned");
      check(scalar(db, "SELECT count(*) FROM track2_mail m JOIN mail_currency_meta cm "
          + "ON cm.mail_id=m.id JOIN mail_attachments ma ON ma.mail_id=m.id "
          + "WHERE m.owner=1 AND m.claimed=0 AND cm.mail_kind='TRADE' AND ma.state='HELD' "
          + "AND ma.stack_count=2") == 1L,
          label + " overflow stack remainder delivered as TRADE mail");
      checkConserved(db, expectedTotals, label + " stack totals conserved");
    }
  }

  private static void runSoftDeletedMailSystemGuardAndPhysicalDeleteIsolation() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-softdel-guard-");
    try (Database db = new Database(dir.resolve("guard.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      exec(db, "INSERT OR REPLACE INTO game_character(id,name,gold,dia,level) "
          + "VALUES (14,'Dave',5000,1000,60)");
      exec(db, "UPDATE game_character SET delete_at='2026-01-01' WHERE id=1");
      new MailService(db).listDetailed(2L);

      // 1. Generic SYSTEM mail still rejects soft-deleted recipient.
      boolean rejectedSystem = false;
      try (Connection conn = db.open()) {
        MailService.deliverCurrencyMail(conn, 1L, "guard-system-softdel", "系统通知", "测试",
            100, 0L, 0L, "冒险者协会", "SYSTEM");
      } catch (IllegalArgumentException expected) {
        rejectedSystem = "System mail recipient is not active".equals(expected.getMessage());
      }
      check(rejectedSystem, "generic SYSTEM mail still rejects soft-deleted recipient");

      // 2. Physically deleted participant fails refund and is isolated by recoverPendingEscrows.
      exec(db, "UPDATE game_character SET delete_at=NULL WHERE id=1");
      var svc = new TradeTransactionService(db);
      var bad = svc.beginOpenTrade(14L, 3L, "Carol");
      svc.putCurrency(14L, bad.tradeId(), "GOLD", 500L);
      var good = svc.beginOpenTrade(1L, 2L, "Bob");
      svc.putCurrency(1L, good.tradeId(), "GOLD", 300L);
      exec(db, "DELETE FROM game_character WHERE id=14");

      expectFail(() -> svc.cancelTrade(3L, bad.tradeId()),
          "physically deleted participant still fails cancelTrade");
      var report = TradeTransactionService.recoverPendingEscrows(db);
      check(report.sessionsRolledBack() == 1 && report.goldReturned() == 300L,
          "recoverPendingEscrows isolates physically deleted session and recovers healthy sibling");
      check("ROLLED_BACK".equals(svc.getSession(good.tradeId()).status()),
          "healthy session rolled back");
      check("OPEN".equals(svc.getSession(bad.tradeId()).status()),
          "physically deleted corrupt session left OPEN");
    }
  }

  private static void testEscrowExtendedMetadataRoundTrip() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-escrow-ext-meta-");
    try (Database db = new Database(dir.resolve("ext-meta.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      createExtendedMetadataTables(db);
      // 1. Face-to-face trade: cancel return (Alice -> Alice) & settle (Alice -> Bob).
      long tradeUid = 4001L;
      long tradeRow0 = seedExtendedMetadataItem(db, 1L, tradeUid);
      var trade = new TradeTransactionService(db, java.time.Clock.systemUTC(), 0L);
      int slot0 = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + tradeRow0);
      var cancelSess = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, cancelSess.tradeId(), 0, slot0, 1, tradeUid);
      assertExtendedSnapshotHeld(db, tradeUid, tradeRow0, "trade cancel escrow");
      trade.cancelTrade(1L, cancelSess.tradeId());
      long tradeRow1 = assertExtendedMetadataRestored(db, tradeUid, 1L, tradeRow0, "trade cancel");

      int slot1 = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + tradeRow1);
      var settleSess = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, settleSess.tradeId(), 0, slot1, 1, tradeUid);
      assertExtendedSnapshotHeld(db, tradeUid, tradeRow1, "trade settle escrow");
      var confirmedSettle = trade.firstConfirm(1L, settleSess.tradeId(),
          trade.getSession(settleSess.tradeId()).version());
      trade.secondConfirmAndSettle(2L, settleSess.tradeId(), confirmedSettle.version());
      assertExtendedMetadataRestored(db, tradeUid, 2L, tradeRow1, "trade settle");

      // 2. Ordinary mail: send & claim (Alice -> Bob).
      long mailUid = 4002L;
      long mailRow0 = seedExtendedMetadataItem(db, 1L, mailUid);
      int mailSlot = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + mailRow0);
      var mail = new MailService(db);
      var sent = mail.sendMail(
          1L, "Bob", "ExtMeta", "All 7 tables", 0L, 0L, 0L,
          List.of(new AttachmentSpec(0, mailSlot, 1)));
      assertExtendedSnapshotHeld(db, mailUid, mailRow0, "mail escrow");
      mail.claimDetailed(2L, sent.mailId());
      assertExtendedMetadataRestored(db, mailUid, 2L, mailRow0, "mail claim");

      // 3. Auction: cancel return (Alice -> Alice) & buyout (Alice -> Bob).
      long aucUid = 4003L;
      long aucRow0 = seedExtendedMetadataItem(db, 1L, aucUid);
      int aucSlot0 = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + aucRow0);
      var cancelList = Phase9Auction.listItem(db, 1L, 0, aucSlot0, 1, 1000L, 0L, 1, 3000L);
      assertExtendedSnapshotHeld(db, aucUid, aucRow0, "auction cancel escrow");
      Phase9Auction.cancelListing(db, 1L, cancelList.listingId(), 3010L);
      long aucRow1 = assertExtendedMetadataRestored(db, aucUid, 1L, aucRow0, "auction cancel");

      int aucSlot1 = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + aucRow1);
      var buyList = Phase9Auction.listItem(db, 1L, 0, aucSlot1, 1, 1000L, 0L, 1, 3020L);
      assertExtendedSnapshotHeld(db, aucUid, aucRow1, "auction buyout escrow");
      Phase9Auction.buyout(db, 2L, buyList.listingId(), 3030L);
      assertExtendedMetadataRestored(db, aucUid, 2L, aucRow1, "auction buyout");

      testExtendedMetadataGuardrails(db, mail);
    }
  }

  private static void createExtendedMetadataTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS p3_dye("
          + "instance INTEGER NOT NULL REFERENCES character_inventory(id) ON DELETE CASCADE,"
          + "channel INTEGER NOT NULL CHECK(channel BETWEEN 0 AND 3),"
          + "color INTEGER NOT NULL, PRIMARY KEY(instance,channel))");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
          + "instance_id INTEGER NOT NULL,"
          + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),"
          + "status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL,"
          + "PRIMARY KEY(instance_id,kind,status_key))");
      st.execute("CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets("
          + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,"
          + "socket_count INTEGER NOT NULL DEFAULT 0 CHECK(socket_count BETWEEN 0 AND 2),"
          + "primary_socket_shape_id TEXT NOT NULL DEFAULT '',"
          + "secondary_socket_shape_id TEXT NOT NULL DEFAULT '',"
          + "primary_jewel_id TEXT NOT NULL DEFAULT '',"
          + "secondary_jewel_id TEXT NOT NULL DEFAULT '',"
          + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id,item_row_id))");
      st.execute("CREATE TABLE IF NOT EXISTS p12_item_star_engrave("
          + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,"
          + "star_level INTEGER NOT NULL DEFAULT 0 CHECK(star_level >= 0),"
          + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id,item_row_id))");
      st.execute("CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces("
          + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,"
          + "piece_slot INTEGER NOT NULL CHECK(piece_slot >= 0),"
          + "active INTEGER NOT NULL DEFAULT 0 CHECK(active IN (0,1)),"
          + "attempt_count INTEGER NOT NULL DEFAULT 0 CHECK(attempt_count >= 0),"
          + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id,item_row_id,piece_slot))");
      st.execute("CREATE TABLE IF NOT EXISTS p12_base_status_state("
          + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL,"
          + "base_status_id TEXT NOT NULL, current_value REAL NOT NULL DEFAULT 0,"
          + "increase_steps INTEGER NOT NULL DEFAULT 0, override_count INTEGER NOT NULL DEFAULT 0,"
          + "block_expiration_ms INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY(character_id,instance_id))");
      st.execute("CREATE TABLE IF NOT EXISTS p12_dice_reforge_state("
          + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL,"
          + "option_slot INTEGER NOT NULL, event_option_id TEXT NOT NULL,"
          + "reforge_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY(character_id,instance_id,option_slot))");
      st.execute("CREATE TABLE IF NOT EXISTS p12_equipment_given_name("
          + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY(character_id,item_serial))");
    }
  }

  private static long seedExtendedMetadataItem(Database db, long ownerId, long uid)
      throws Exception {
    int slot = freeEquipSlot(db, ownerId);
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
        + "VALUES(" + ownerId + "," + (400 + slot) + "," + slot + "," + uid
        + ",0,'Equip_Blade_01',10,'RARE',96.0,1,0,0,9,'CRIT+9')");
    long rowId = scalar(db, "SELECT id FROM character_inventory WHERE item_serial=" + uid);
    exec(db, "INSERT INTO p3_dye(instance,channel,color) VALUES(" + rowId + ",0,1122867),(" + rowId + ",2,11189196)");
    exec(db, "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) VALUES"
        + "(" + rowId + ",'BASE','ATK',125.5,'BASE_ROLL'),"
        + "(" + rowId + ",'STATUS','CRIT_RATE',8.25,'IDENTIFY'),"
        + "(" + rowId + ",'ENHANCE','ATK',45.0,'ENHANCE_9')");
    exec(db, "INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,"
        + "primary_socket_shape_id,secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at) "
        + "VALUES(" + ownerId + "," + rowId + ",2,'SHAPE_CIRCLE','SHAPE_STAR','JEWEL_ATK_5','JEWEL_CRIT_4',1700001001)");
    exec(db, "INSERT INTO p12_item_star_engrave(character_id,item_row_id,star_level,updated_at) "
        + "VALUES(" + ownerId + "," + rowId + ",3,1700001002)");
    exec(db, "INSERT INTO p12_item_star_engrave_pieces(character_id,item_row_id,piece_slot,active,attempt_count,updated_at) VALUES"
        + "(" + ownerId + "," + rowId + ",0,1,5,1700001003),"
        + "(" + ownerId + "," + rowId + ",1,0,2,1700001004)");
    exec(db, "INSERT INTO p12_base_status_state(character_id,instance_id,base_status_id,"
        + "current_value,increase_steps,override_count,block_expiration_ms,updated_at) "
        + "VALUES(" + ownerId + "," + rowId + ",'BASE_ATK_TIER1',210.75,4,2,1700099999000,1700001005)");
    exec(db, "INSERT INTO p12_dice_reforge_state(character_id,instance_id,option_slot,"
        + "event_option_id,reforge_count,updated_at) VALUES"
        + "(" + ownerId + "," + rowId + ",0,'EVT_OPT_CRIT_DMG',3,1700001006),"
        + "(" + ownerId + "," + rowId + ",1,'EVT_OPT_ATK_SPEED',5,1700001007)");
    exec(db, "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
        + "VALUES(" + ownerId + "," + uid + ",'Blade_" + uid + "',1700001008)");
    return rowId;
  }

  private static void assertExtendedSnapshotHeld(Database db, long uid, long oldRowId, String phase)
      throws Exception {
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE item_serial=" + uid) == 0L,
        phase + ": item extracted");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_dye WHERE item_uid=" + uid) == 2L,
        phase + ": dye snapshot held");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_instance_status WHERE item_uid=" + uid) == 3L,
        phase + ": instance status snapshot held");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_jewel_sockets WHERE item_uid=" + uid) == 1L,
        phase + ": jewel sockets snapshot held");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_star_engrave WHERE item_uid=" + uid) == 1L,
        phase + ": star engrave snapshot held");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_star_engrave_pieces WHERE item_uid=" + uid) == 2L,
        phase + ": star engrave pieces snapshot held");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_base_status WHERE item_uid=" + uid) == 1L,
        phase + ": base status snapshot held");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_dice_reforge WHERE item_uid=" + uid) == 2L,
        phase + ": dice reforge snapshot held");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=" + uid) == 1L,
        phase + ": given_name snapshot held");
    check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE item_serial=" + uid) == 0L,
        phase + ": zero source given_name rows while escrowed");
    assertZeroSourceRowsForId(db, oldRowId, phase);
  }

  private static long assertExtendedMetadataRestored(
      Database db, long uid, long ownerId, long oldRowId, String phase) throws Exception {
    long newRowId = scalar(db, "SELECT id FROM character_inventory WHERE item_serial=" + uid);
    check(newRowId > 0L && newRowId != oldRowId, phase + ": new row id assigned");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE id=" + newRowId) == ownerId,
        phase + ": final owner updated");
    check(scalar(db, "SELECT count(*) FROM p3_dye WHERE instance=" + newRowId
        + " AND ((channel=0 AND color=1122867) OR (channel=2 AND color=11189196))") == 2L,
        phase + ": p3_dye dual channels restored");
    check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=" + newRowId
        + " AND ((kind='BASE' AND status_key='ATK' AND value=125.5 AND source='BASE_ROLL')"
        + " OR (kind='STATUS' AND status_key='CRIT_RATE' AND value=8.25 AND source='IDENTIFY')"
        + " OR (kind='ENHANCE' AND status_key='ATK' AND value=45.0 AND source='ENHANCE_9'))") == 3L,
        phase + ": equipment_instance_status restored");
    check(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE character_id=" + ownerId
        + " AND item_row_id=" + newRowId
        + " AND socket_count=2 AND primary_socket_shape_id='SHAPE_CIRCLE'"
        + " AND secondary_socket_shape_id='SHAPE_STAR' AND primary_jewel_id='JEWEL_ATK_5'"
        + " AND secondary_jewel_id='JEWEL_CRIT_4' AND updated_at=1700001001") == 1L,
        phase + ": p12_item_jewel_sockets restored");
    check(scalar(db, "SELECT count(*) FROM p12_item_star_engrave WHERE character_id=" + ownerId
        + " AND item_row_id=" + newRowId + " AND star_level=3 AND updated_at=1700001002") == 1L,
        phase + ": p12_item_star_engrave restored");
    check(scalar(db, "SELECT count(*) FROM p12_item_star_engrave_pieces WHERE character_id=" + ownerId
        + " AND item_row_id=" + newRowId
        + " AND ((piece_slot=0 AND active=1 AND attempt_count=5 AND updated_at=1700001003)"
        + " OR (piece_slot=1 AND active=0 AND attempt_count=2 AND updated_at=1700001004))") == 2L,
        phase + ": p12_item_star_engrave_pieces restored");
    check(scalar(db, "SELECT count(*) FROM p12_base_status_state WHERE character_id=" + ownerId
        + " AND instance_id=" + newRowId + " AND base_status_id='BASE_ATK_TIER1'"
        + " AND current_value=210.75 AND increase_steps=4 AND override_count=2"
        + " AND block_expiration_ms=1700099999000 AND updated_at=1700001005") == 1L,
        phase + ": p12_base_status_state restored");
    check(scalar(db, "SELECT count(*) FROM p12_dice_reforge_state WHERE character_id=" + ownerId
        + " AND instance_id=" + newRowId
        + " AND ((option_slot=0 AND event_option_id='EVT_OPT_CRIT_DMG' AND reforge_count=3 AND updated_at=1700001006)"
        + " OR (option_slot=1 AND event_option_id='EVT_OPT_ATK_SPEED' AND reforge_count=5 AND updated_at=1700001007))") == 2L,
        phase + ": p12_dice_reforge_state restored");
    check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=" + ownerId
        + " AND item_serial=" + uid + " AND given_name='Blade_" + uid + "' AND updated_at=1700001008") == 1L,
        phase + ": p12_equipment_given_name restored");
    check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id<>" + ownerId
        + " AND item_serial=" + uid) == 0L,
        phase + ": zero orphan p12_equipment_given_name rows");
    assertZeroSourceRowsForId(db, oldRowId, phase);
    assertZeroExtendedSnapshots(db, uid, phase);
    return newRowId;
  }

  private static void assertZeroSourceRowsForId(Database db, long rowId, String phase)
      throws Exception {
    check(scalar(db, "SELECT count(*) FROM p3_dye WHERE instance=" + rowId) == 0L,
        phase + ": zero old p3_dye rows");
    check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=" + rowId) == 0L,
        phase + ": zero old equipment_instance_status rows");
    check(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=" + rowId) == 0L,
        phase + ": zero old p12_item_jewel_sockets rows");
    check(scalar(db, "SELECT count(*) FROM p12_item_star_engrave WHERE item_row_id=" + rowId) == 0L,
        phase + ": zero old p12_item_star_engrave rows");
    check(scalar(db, "SELECT count(*) FROM p12_item_star_engrave_pieces WHERE item_row_id=" + rowId) == 0L,
        phase + ": zero old p12_item_star_engrave_pieces rows");
    check(scalar(db, "SELECT count(*) FROM p12_base_status_state WHERE instance_id=" + rowId) == 0L,
        phase + ": zero old p12_base_status_state rows");
    check(scalar(db, "SELECT count(*) FROM p12_dice_reforge_state WHERE instance_id=" + rowId) == 0L,
        phase + ": zero old p12_dice_reforge_state rows");
  }

  private static void assertZeroExtendedSnapshots(Database db, long uid, String phase)
      throws Exception {
    check(scalar(db, "SELECT count(*) FROM economy_escrow_dye WHERE item_uid=" + uid) == 0L,
        phase + ": dye snapshot cleared");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_instance_status WHERE item_uid=" + uid) == 0L,
        phase + ": instance status snapshot cleared");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_jewel_sockets WHERE item_uid=" + uid) == 0L,
        phase + ": jewel sockets snapshot cleared");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_star_engrave WHERE item_uid=" + uid) == 0L,
        phase + ": star engrave snapshot cleared");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_star_engrave_pieces WHERE item_uid=" + uid) == 0L,
        phase + ": star engrave pieces snapshot cleared");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_base_status WHERE item_uid=" + uid) == 0L,
        phase + ": base status snapshot cleared");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_dice_reforge WHERE item_uid=" + uid) == 0L,
        phase + ": dice reforge snapshot cleared");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_given_name WHERE item_uid=" + uid) == 0L,
        phase + ": given_name snapshot cleared");
  }

  private static void testExtendedMetadataGuardrails(Database db, MailService mail)
      throws Exception {
    long uid = 4004L;
    long rowId = seedExtendedMetadataItem(db, 1L, uid);
    int slot = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + rowId);
    // A. Duplicate UID in new snapshot table must reject capture and roll back cleanly.
    exec(db, "INSERT INTO economy_escrow_dye(item_uid,channel,color) VALUES(" + uid + ",0,1)");
    expectFail(() -> Phase9Auction.listItem(db, 1L, 0, slot, 1, 500L, 0L, 1, 4000L),
        "duplicate dye snapshot UID rejected");
    exec(db, "DELETE FROM economy_escrow_dye WHERE item_uid=" + uid);
    check(scalar(db, "SELECT count(*) FROM p3_dye WHERE instance=" + rowId) == 2L,
        "snapshot collision rollback preserves p3_dye");

    // B. Mismatched character_id in P12 tables must reject capture instead of silently skipping.
    exec(db, "UPDATE p12_item_jewel_sockets SET character_id=2 WHERE item_row_id=" + rowId);
    expectFail(() -> Phase9Auction.listItem(db, 1L, 0, slot, 1, 500L, 0L, 1, 4010L),
        "mismatched P12 owner rejected on capture");
    exec(db, "UPDATE p12_item_jewel_sockets SET character_id=1 WHERE item_row_id=" + rowId);

    var trade = new TradeTransactionService(db, java.time.Clock.systemUTC(), 0L);
    var badOwnerSess = trade.beginOpenTrade(1L, 2L, "Bob");
    exec(db, "UPDATE p12_dice_reforge_state SET character_id=2 WHERE instance_id=" + rowId + " AND option_slot=1");
    boolean rejectedDiceOwner = false;
    try {
      trade.putItem(1L, badOwnerSess.tradeId(), 0, slot, 1, uid);
    } catch (IllegalStateException expected) {
      rejectedDiceOwner = true;
    }
    check(rejectedDiceOwner, "mismatched p12_dice_reforge_state owner throws IllegalStateException on trade escrow");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=" + rowId) == 1L,
        "mismatched dice reforge owner rollback keeps item in inventory");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_dice_reforge WHERE item_uid=" + uid) == 0L,
        "mismatched dice reforge owner rollback leaves zero snapshot rows");
    exec(db, "UPDATE p12_dice_reforge_state SET character_id=1 WHERE instance_id=" + rowId + " AND option_slot=1");
    trade.cancelTrade(1L, badOwnerSess.tradeId());

    // C. Missing target source table on restore must fail and keep snapshot intact.
    var sent = mail.sendMail(
        1L, "Bob", "MissingTable", "Guardrail", 0L, 0L, 0L,
        List.of(new AttachmentSpec(0, slot, 1)));
    exec(db, "DROP TABLE p12_base_status_state");
    expectFail(() -> mail.claimDetailed(2L, sent.mailId()),
        "missing target table rejects restore without dropping snapshot");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_base_status WHERE item_uid=" + uid) == 1L,
        "failed restore preserves economy_escrow_base_status snapshot");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_dice_reforge WHERE item_uid=" + uid) == 2L,
        "failed restore preserves economy_escrow_dice_reforge snapshot");
    createExtendedMetadataTables(db);
    mail.claimDetailed(2L, sent.mailId());
    assertExtendedMetadataRestored(db, uid, 2L, rowId, "recovered after table recreated");
  }

  private static void testSoftDeletedFullWalletBidderAntiDosAndExpiredBidOrphan(Database db)
      throws Exception {
    Phase9Auction.installSchema(db);
    exec(db, "INSERT OR REPLACE INTO game_character(id,name,gold,dia,level) VALUES "
        + "(21,'Seller21',1000,100,60),(22,'BidderA22',5000,100,60),"
        + "(23,'BidderB23',50000,100,60),(24,'OrphanBid24',5000,100,60)");
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES "
        + "(21,2101,0,21001,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,5),"
        + "(21,2102,1,21002,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,5),"
        + "(21,2103,2,21003,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,5)");

    // 1. Outbid and buyout against a full-wallet soft-deleted bidder.
    var l1 = Phase9Auction.listItem(db, 21L, 0, 0, 1, 10_000L, 100L, 1, 50_000L);
    Phase9Auction.placeBid(db, 22L, l1.listingId(), 500L, 50_010L);
    exec(db, "UPDATE game_character SET gold=" + Integer.MAX_VALUE + ", delete_at='2026-01-01' WHERE id=22");
    long sellerBefore = gold(db, 21L);
    long bidderBBefore = gold(db, 23L);
    var outbid = Phase9Auction.placeBid(db, 23L, l1.listingId(), 1000L, 50_020L);
    check(outbid.currentBid() == 1000L && outbid.currentBidderId() == 23L,
        "outbid succeeded against soft-deleted full-wallet bidder");
    check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=22 AND gold=500 AND claimed=0") == 1L,
        "soft-deleted bidder received 500 gold refund mail on outbid");

    var l2 = Phase9Auction.listItem(db, 21L, 0, 1, 1, 8000L, 200L, 1, 50_030L);
    exec(db, "UPDATE game_character SET gold=5000, delete_at=NULL WHERE id=22");
    Phase9Auction.placeBid(db, 22L, l2.listingId(), 300L, 50_040L);
    exec(db, "UPDATE game_character SET gold=" + Integer.MAX_VALUE + ", delete_at='2026-01-01' WHERE id=22");
    var sold = Phase9Auction.buyout(db, 23L, l2.listingId(), 50_050L);
    check("SOLD".equals(sold.status()) && sold.refundedBidderId() == 22L && sold.refundedAmount() == 300L,
        "buyout succeeded against soft-deleted full-wallet bidder");
    check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=21002") == 23L,
        "bought-out item moved to BidderB");
    long mailGoldA = scalar(db, "SELECT coalesce(sum(gold),0) FROM track2_mail WHERE owner=22 AND claimed=0 AND deleted=0");
    check(mailGoldA == 800L, "BidderA refund mails sum to 500 + 300");
    long sellerDelta = gold(db, 21L) - sellerBefore;
    long bidderBDelta = gold(db, 23L) - bidderBBefore;
    check(bidderBDelta == -9000L && sellerDelta == sold.netProceeds()
        && sellerDelta + sold.fee() == 8000L,
        "buyout + outbid gold strictly conserved");

    // 2. settleBidExpired closes auction_bids to EXPIRED and forfeits physically deleted bidder funds.
    var l3 = Phase9Auction.listItem(db, 21L, 0, 2, 1, 0L, 100L, 1, 50_060L);
    Phase9Auction.placeBid(db, 24L, l3.listingId(), 400L, 50_070L);
    exec(db, "DELETE FROM game_character WHERE id=24");
    long orphanBefore = tableExists(db, "economy_system_account")
        ? scalar(db, "SELECT coalesce(sum(balance),0) FROM economy_system_account WHERE account='system:orphan_escrow' AND asset='GOLD'")
        : 0L;
    Phase9Auction.settleExpiredListings(db, 200_000L);
    check("EXPIRED".equals(Phase9Auction.getListing(db, l3.listingId()).status()),
        "l3 settled EXPIRED");
    check(scalar(db, "SELECT count(*) FROM auction_bids WHERE listing_id=" + l3.listingId()
        + " AND status='EXPIRED'") == 1L, "orphan bid marked EXPIRED");
    check(scalar(db, "SELECT count(*) FROM auction_bids WHERE listing_id=" + l3.listingId()
        + " AND status='ACTIVE'") == 0L, "no ACTIVE bid left after expiry");
    long orphanAfter = scalar(db,
        "SELECT coalesce(sum(balance),0) FROM economy_system_account WHERE account='system:orphan_escrow' AND asset='GOLD'");
    check(orphanAfter - orphanBefore == 400L, "physically deleted bidder funds transferred to system:orphan_escrow");
  }

  private static void testUnclaimedMailCascadeProtectionAndReturnLiquidation(Database db)
      throws Exception {
    try (Connection conn = db.open()) {
      EnchantService.ensureSchema(conn);
    }
    exec(db, "INSERT OR REPLACE INTO game_character(id,name,gold,dia,level) VALUES "
        + "(25,'Sender25',10000,500,60),(26,'Recip26',2000,100,60)");
    var mail = new MailService(db);
    mail.creditQuartz(25L, 80L);
    long uid = 25001L;
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
        + "VALUES(25,2501,0," + uid + ",0,'Equip_Blade_01',10,'RARE',92.5,1,0,0,7,'ATK+9')");
    long origInvId = scalar(db, "SELECT id FROM character_inventory WHERE item_serial=" + uid);
    exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
        + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at) "
        + "VALUES(25," + origInvId + ",0,'ENCH_DEL_1','SCROLL_DEL_1','RARE','ATK','PLUS',55.0,0.15,88,1700000999)");

    var sent = mail.sendMail(25L, "Recip26", "CascadeGuardMail", "gold + enchanted item",
        1500L, 50L, 25L, List.of(new AttachmentSpec(0, 0, 1)));
    // Direct hard delete of recipient must be blocked by tr_track2_mail_protect_unclaimed.
    boolean blocked = false;
    try {
      exec(db, "DELETE FROM game_character WHERE id=26");
    } catch (Exception expected) {
      blocked = expected.getMessage() != null
          && expected.getMessage().contains("UNCLAIMED_ESCROW_MAIL_DELETE_BLOCKED");
    }
    check(blocked, "hard delete blocked by UNCLAIMED_ESCROW_MAIL_DELETE_BLOCKED trigger");
    check(scalar(db, "SELECT count(*) FROM game_character WHERE id=26") == 1L,
        "recipient character rolled back intact");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_enchants WHERE item_uid=" + uid) == 1L,
        "escrow enchant snapshot intact after blocked delete");

    // Explicit liquidation returns assets to sender, rolls over escrow:mail ledger, and allows delete.
    long orphanBefore = tableExists(db, "economy_system_account")
        ? scalar(db, "SELECT coalesce(sum(balance),0) FROM economy_system_account WHERE account='system:orphan_escrow' AND asset='GOLD'")
        : 0L;
    int liquidated = TradeModels.runImmediate(
        db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 26L));
    check(liquidated == 1, "liquidated 1 unclaimed mail for Recip26");
    String escrowAcct = "escrow:mail:26:" + sent.mailId();
    check(ledgerAccountNet(db, escrowAcct) == 0L,
        "escrow:mail ledger balance netted to zero after liquidation");
    long orphanAfter = tableExists(db, "economy_system_account")
        ? scalar(db, "SELECT coalesce(sum(balance),0) FROM economy_system_account WHERE account='system:orphan_escrow' AND asset='GOLD'")
        : 0L;
    check(orphanAfter - orphanBefore == 0L,
        "returned mail liquidation must not forfeit to system:orphan_escrow");

    exec(db, "DELETE FROM game_character WHERE id=26");
    check(scalar(db, "SELECT count(*) FROM game_character WHERE id=26") == 0L,
        "recipient physical delete succeeds after explicit liquidation");

    var returned = mail.listDetailed(25L);
    check(returned.size() == 1 && returned.getFirst().message().gold() == 1500
        && returned.getFirst().dia() == 50L && returned.getFirst().quartz() == 25L
        && returned.getFirst().attachments().size() == 1,
        "sender received returned mail with gold, dia, quartz, and attachment");
    long returnMailId = returned.getFirst().message().id();
    String returnEscrowAcct = "escrow:mail:25:" + returnMailId;
    check(ledgerAccountNet(db, returnEscrowAcct) == 1500L,
        "return mail escrow holds 1500 gold prior to claim");
    mail.claimDetailed(25L, returnMailId);
    check(gold(db, 25L) == 10000L && scalar(db, "SELECT dia FROM game_character WHERE id=25") == 500L
        && mail.getQuartz(25L) == 80L, "sender recovered all currencies");
    check(ledgerAccountNet(db, returnEscrowAcct) == 0L,
        "return mail escrow netted to zero after claim");
    check(ledgerAccountNet(db, "character:25") == 0L,
        "sender ledger net conserved at zero after claim");
    long restoredInvId = scalar(db, "SELECT id FROM character_inventory WHERE character_id=25 AND item_serial=" + uid);
    check(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=" + restoredInvId
        + " AND enchant_id='ENCH_DEL_1'") == 1L, "sender recovered enchant metadata");
    check(scalar(db, "SELECT count(*) FROM economy_escrow_enchants WHERE item_uid=" + uid) == 0L,
        "escrow enchant snapshot cleaned up after sender claim");
  }

  private static void testEscrowGuardCoverage(Database db) throws Exception {
    exec(db, "INSERT OR REPLACE INTO game_character(id,name,gold,dia,level) VALUES "
        + "(27,'Guard27',10000,500,60),(28,'Guard28',10000,500,60)");
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) "
        + "VALUES(27,2701,0,27001,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,5)");
    try (Connection conn = db.open()) {
      check(!EscrowGuard.hasActiveEscrow(conn, 27L), "clean character has no active escrow");
    }

    // 1. Auction listing
    var listing = Phase9Auction.listItem(db, 27L, 0, 0, 1, 5000L, 100L, 1, 60_000L);
    try (Connection conn = db.open()) {
      check(EscrowGuard.hasActiveEscrow(conn, 27L)
          && EscrowGuard.listActiveEscrowSources(conn, 27L).contains("auction_listings"),
          "EscrowGuard detects active auction listing");
    }
    Phase9Auction.cancelListing(db, 27L, listing.listingId(), 60_010L);
    try (Connection conn = db.open()) {
      check(!EscrowGuard.hasActiveEscrow(conn, 27L), "EscrowGuard clears after auction cancel");
    }

    // 2. Cash exchange order & economy_cash_escrow
    var waveDao = new P12WaveStateDao(db);
    long orderId = waveDao.insertCashExchangeOrder(27, 500L, 10.0f, "LISTED");
    exec(db, "INSERT INTO economy_cash_escrow(order_id,seller,gold,dia) VALUES(" + orderId + ",27,500,50)");
    try (Connection conn = db.open()) {
      var sources = EscrowGuard.listActiveEscrowSources(conn, 27L);
      check(EscrowGuard.hasActiveEscrow(conn, 27L)
          && sources.contains("p12_cash_exchange_order") && sources.contains("economy_cash_escrow"),
          "EscrowGuard detects cash exchange order and cash escrow");
    }
    exec(db, "DELETE FROM economy_cash_escrow WHERE order_id=" + orderId);
    exec(db, "UPDATE p12_cash_exchange_order SET status='CANCELLED' WHERE order_id=" + orderId);
    try (Connection conn = db.open()) {
      check(!EscrowGuard.hasActiveEscrow(conn, 27L), "EscrowGuard clears after cash exchange cleanup");
    }

    // 3. Trade session
    var tradeSvc = new TradeTransactionService(db);
    var session = tradeSvc.beginOpenTrade(27L, 28L, "Guard28");
    try (Connection conn = db.open()) {
      check(EscrowGuard.hasActiveEscrow(conn, 27L)
          && EscrowGuard.listActiveEscrowSources(conn, 27L).contains("trade_sessions"),
          "EscrowGuard detects active trade session");
    }
    tradeSvc.cancelTrade(27L, session.tradeId());
    try (Connection conn = db.open()) {
      check(!EscrowGuard.hasActiveEscrow(conn, 27L), "EscrowGuard clears after trade cancel");
    }

    // 3b. PENDING trade invitee detection (partner_id=0, matched by target_name)
    var pendingSession = tradeSvc.beginTrade(27L, "Guard28");
    try (Connection conn = db.open()) {
      check(EscrowGuard.hasActiveEscrow(conn, 27L)
          && EscrowGuard.listActiveEscrowSources(conn, 27L).contains("trade_sessions"),
          "EscrowGuard detects PENDING trade initiator");
      check(EscrowGuard.hasActiveEscrow(conn, 28L)
          && EscrowGuard.listActiveEscrowSources(conn, 28L).contains("trade_sessions"),
          "EscrowGuard detects PENDING trade invitee");
    }
    tradeSvc.cancelTrade(27L, pendingSession.tradeId());
    try (Connection conn = db.open()) {
      check(!EscrowGuard.hasActiveEscrow(conn, 27L)
          && EscrowGuard.listActiveEscrowSources(conn, 27L).isEmpty(),
          "EscrowGuard clears initiator after PENDING trade cancel");
      check(!EscrowGuard.hasActiveEscrow(conn, 28L)
          && EscrowGuard.listActiveEscrowSources(conn, 28L).isEmpty(),
          "EscrowGuard clears invitee after PENDING trade cancel");
    }

    // 3c. Orphaned HELD record in trade_escrow_items under terminal ROLLED_BACK session
    exec(db, "INSERT INTO trade_escrow_items(trade_id,owner_id,item_uid,origin_uid,item_id,"
        + "item_row_id,grade,durability,stack_count,enhance_level,tab,origin_slot,state) VALUES('"
        + pendingSession.tradeId() + "',27,27999,27999,'Equip_Blade_01',10,'RARE',95.0,1,0,0,0,'HELD')");
    try (Connection conn = db.open()) {
      var sources = EscrowGuard.listActiveEscrowSources(conn, 27L);
      check(EscrowGuard.hasActiveEscrow(conn, 27L) && sources.contains("trade_escrow_items"),
          "EscrowGuard detects orphaned HELD trade_escrow_items");
    }
    exec(db, "UPDATE trade_escrow_items SET state='RETURNED' WHERE trade_id='"
        + pendingSession.tradeId() + "' AND owner_id=27");
    try (Connection conn = db.open()) {
      check(!EscrowGuard.hasActiveEscrow(conn, 27L)
          && EscrowGuard.listActiveEscrowSources(conn, 27L).isEmpty(),
          "EscrowGuard clears after trade_escrow_items marked RETURNED");
    }

    // 3d. Orphaned HELD record in trade_escrow_currency under terminal ROLLED_BACK session
    exec(db, "INSERT INTO trade_escrow_currency(trade_id,owner_id,asset,amount,state) VALUES('"
        + pendingSession.tradeId() + "',27,'GOLD',250,'HELD')");
    try (Connection conn = db.open()) {
      var sources = EscrowGuard.listActiveEscrowSources(conn, 27L);
      check(EscrowGuard.hasActiveEscrow(conn, 27L) && sources.contains("trade_escrow_currency"),
          "EscrowGuard detects orphaned HELD trade_escrow_currency");
    }
    exec(db, "UPDATE trade_escrow_currency SET state='RETURNED' WHERE trade_id='"
        + pendingSession.tradeId() + "' AND owner_id=27");
    try (Connection conn = db.open()) {
      check(!EscrowGuard.hasActiveEscrow(conn, 27L)
          && EscrowGuard.listActiveEscrowSources(conn, 27L).isEmpty(),
          "EscrowGuard clears after trade_escrow_currency marked RETURNED");
    }

    // 3e. Bilateral trade escrow table p12_trade_escrow (OPEN/LOCKED active vs terminal states)
    exec(db, "INSERT INTO p12_trade_escrow(trade_id,initiator_id,partner_id,gold_a,gold_b,dia_a,dia_b,"
        + "items_a,items_b,state,updated_at) VALUES('p12-tr-guard-1',27,28,100,0,0,0,'','','OPEN',1000)");
    try (Connection conn = db.open()) {
      check(EscrowGuard.hasActiveNonMailEscrow(conn, 27L)
          && EscrowGuard.listActiveNonMailEscrowSources(conn, 27L).contains("p12_trade_escrow")
          && EscrowGuard.listActiveEscrowSources(conn, 27L).contains("p12_trade_escrow"),
          "EscrowGuard detects OPEN p12_trade_escrow for initiator");
      check(EscrowGuard.hasActiveNonMailEscrow(conn, 28L)
          && EscrowGuard.listActiveNonMailEscrowSources(conn, 28L).contains("p12_trade_escrow"),
          "EscrowGuard detects OPEN p12_trade_escrow for partner");
    }
    exec(db, "UPDATE p12_trade_escrow SET state='LOCKED' WHERE trade_id='p12-tr-guard-1'");
    try (Connection conn = db.open()) {
      check(EscrowGuard.hasActiveNonMailEscrow(conn, 27L)
          && EscrowGuard.listActiveNonMailEscrowSources(conn, 27L).contains("p12_trade_escrow"),
          "EscrowGuard detects LOCKED p12_trade_escrow");
    }
    for (String terminal : List.of("COMMITTED", "ROLLED_BACK", "CONSERVATION_ERROR")) {
      exec(db, "UPDATE p12_trade_escrow SET state='" + terminal + "' WHERE trade_id='p12-tr-guard-1'");
      try (Connection conn = db.open()) {
        check(!EscrowGuard.hasActiveNonMailEscrow(conn, 27L)
            && !EscrowGuard.hasActiveEscrow(conn, 27L)
            && !EscrowGuard.hasActiveEscrow(conn, 28L),
            "EscrowGuard clears p12_trade_escrow in terminal state " + terminal);
      }
    }

    // 4. Unclaimed asset mail
    var mailSvc = new MailService(db);
    mailSvc.sendMail(28L, "Guard27", "GuardMail", "gold", 100L, 0L, 0L, List.of());
    try (Connection conn = db.open()) {
      check(EscrowGuard.hasActiveEscrow(conn, 27L)
          && EscrowGuard.listActiveEscrowSources(conn, 27L).contains("track2_mail"),
          "EscrowGuard detects unclaimed asset mail");
      check(!EscrowGuard.hasActiveNonMailEscrow(conn, 27L)
          && EscrowGuard.listActiveNonMailEscrowSources(conn, 27L).isEmpty(),
          "hasActiveNonMailEscrow ignores unclaimed asset mail");
    }
    TradeModels.runImmediate(db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 27L));
    try (Connection conn = db.open()) {
      check(!EscrowGuard.hasActiveEscrow(conn, 27L), "EscrowGuard clears after mail liquidation");
    }
  }

  private static void testOrdinaryMailMultiAssetDiaAndItemLedger() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-mail-dia-item-ledger-");
    try (Database db = new Database(dir.resolve("mail-ledger.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var mail = new MailService(db);
      exec(db, "DELETE FROM character_inventory");
      exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES "
          + "(1,1,0,51001,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,7,'CRIT+5'),"
          + "(1,2,1,51002,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,5,'ATK+5'),"
          + "(1,3,2,51003,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,6,'STR+5'),"
          + "(1,4,0,51004,0,'Consume_Potion_01',12,'MIDDLE',0.0,3,0,1,0,NULL),"
          + "(3,1,0,51005,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,4,'AGI+5'),"
          + "(1,5,3,51006,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,2,NULL)");

      // Scenario A: pure DIA (500) + 1 enhanced item send & claim (gold=0)
      var sentA = mail.sendMail(1L, "Bob", "PureDiaEquip", "500 dia + blade", 0L, 500L, 0L,
          List.of(new AttachmentSpec(0, 0, 1)));
      String escrowA = "escrow:mail:2:" + sentA.mailId();
      check(accountAssetNet(db, escrowA, "DIA") == 500L, "Scenario A send escrows 500 DIA");
      check(accountAssetNet(db, escrowA, "ITEM:Equip_Blade_01") == 1L, "Scenario A send escrows 1 blade");
      mail.claimDetailed(2L, sentA.mailId());
      check(accountAssetNet(db, "character:1", "DIA") == -500L, "Scenario A sender DIA net=-500");
      check(accountAssetNet(db, "character:2", "DIA") == 500L, "Scenario A recipient DIA net=+500");
      check(accountAssetNet(db, "character:1", "ITEM:Equip_Blade_01") == -1L, "Scenario A sender item net=-1");
      check(accountAssetNet(db, "character:2", "ITEM:Equip_Blade_01") == 1L, "Scenario A recipient item net=+1");
      check(accountAssetNet(db, escrowA, "DIA") == 0L, "Scenario A escrow DIA zeroed");
      check(accountAssetNet(db, escrowA, "ITEM:Equip_Blade_01") == 0L, "Scenario A escrow item zeroed");

      // Scenario A2: UID collision reallocation during claim still zeroes original escrowed UID
      var sentA2 = mail.sendMail(1L, "Bob", "CollideEquip", "100 dia + colliding blade", 0L, 100L, 0L,
          List.of(new AttachmentSpec(0, 1, 1)));
      String escrowA2 = "escrow:mail:2:" + sentA2.mailId();
      exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES "
          + "(3,99,5,51002,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0)");
      mail.claimDetailed(2L, sentA2.mailId());
      check(accountAssetNet(db, escrowA2, "DIA") == 0L, "Scenario A2 escrow DIA zeroed");
      check(accountAssetNet(db, escrowA2, "ITEM:Equip_Blade_01") == 0L, "Scenario A2 escrow item zeroed after UID reallocation");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_id='Equip_Blade_01'") == 2L,
          "Scenario A2 Bob holds both claimed blades");

      // Scenario B: mixed GOLD + DIA + 2 items return liquidation and sender claim
      long orphanGoldBeforeB = accountAssetNet(db, "system:orphan_escrow", "GOLD");
      long orphanDiaBeforeB = accountAssetNet(db, "system:orphan_escrow", "DIA");
      long orphanBladeBeforeB = accountAssetNet(db, "system:orphan_escrow", "ITEM:Equip_Blade_01");
      long orphanPotionBeforeB = accountAssetNet(db, "system:orphan_escrow", "ITEM:Consume_Potion_01");
      var sentB = mail.sendMail(1L, "Bob", "MixedReturn", "gold+dia+2items", 300L, 200L, 0L,
          List.of(new AttachmentSpec(0, 2, 1), new AttachmentSpec(1, 0, 3)));
      String escrowBOrig = "escrow:mail:2:" + sentB.mailId();
      int liquidatedB = TradeModels.runImmediate(
          db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 2L));
      check(liquidatedB == 1, "Scenario B liquidated 1 unclaimed mail");
      var returnedB = mail.listDetailed(1L);
      check(returnedB.size() == 1 && returnedB.getFirst().attachments().size() == 2,
          "Scenario B sender received returned mail with 2 attachments");
      long returnMailId = returnedB.getFirst().message().id();
      String escrowBRet = "escrow:mail:1:" + returnMailId;
      check(accountAssetNet(db, escrowBOrig, "GOLD") == 0L
          && accountAssetNet(db, escrowBOrig, "DIA") == 0L
          && accountAssetNet(db, escrowBOrig, "ITEM:Equip_Blade_01") == 0L
          && accountAssetNet(db, escrowBOrig, "ITEM:Consume_Potion_01") == 0L,
          "Scenario B original escrow netted to zero for all assets");
      check(accountAssetNet(db, escrowBRet, "GOLD") == 300L
          && accountAssetNet(db, escrowBRet, "DIA") == 200L
          && accountAssetNet(db, escrowBRet, "ITEM:Equip_Blade_01") == 1L
          && accountAssetNet(db, escrowBRet, "ITEM:Consume_Potion_01") == 3L,
          "Scenario B return escrow holds all transferred assets");
      mail.claimDetailed(1L, returnMailId);
      check(accountAssetNet(db, escrowBRet, "GOLD") == 0L
          && accountAssetNet(db, escrowBRet, "DIA") == 0L
          && accountAssetNet(db, escrowBRet, "ITEM:Equip_Blade_01") == 0L
          && accountAssetNet(db, escrowBRet, "ITEM:Consume_Potion_01") == 0L,
          "Scenario B return escrow netted to zero after sender claim");
      check(accountAssetNet(db, "system:orphan_escrow", "GOLD") == orphanGoldBeforeB
          && accountAssetNet(db, "system:orphan_escrow", "DIA") == orphanDiaBeforeB
          && accountAssetNet(db, "system:orphan_escrow", "ITEM:Equip_Blade_01") == orphanBladeBeforeB
          && accountAssetNet(db, "system:orphan_escrow", "ITEM:Consume_Potion_01") == orphanPotionBeforeB,
          "Scenario B system:orphan_escrow delta is 0");

      // Scenario C: sender deleted -> orphan forfeiture of GOLD + DIA + ITEM
      var sentC = mail.sendMail(3L, "Bob", "OrphanForfeit", "carol dia+item", 150L, 250L, 0L,
          List.of(new AttachmentSpec(0, 0, 1)));
      String escrowC = "escrow:mail:2:" + sentC.mailId();
      exec(db, "DELETE FROM character_inventory WHERE character_id=3");
      exec(db, "DELETE FROM game_character WHERE id=3");
      int liquidatedC = TradeModels.runImmediate(
          db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 2L));
      check(liquidatedC == 1, "Scenario C liquidated 1 orphan mail");
      check(accountAssetNet(db, escrowC, "GOLD") == 0L
          && accountAssetNet(db, escrowC, "DIA") == 0L
          && accountAssetNet(db, escrowC, "ITEM:Equip_Blade_01") == 0L,
          "Scenario C escrow netted to zero for all assets");
      check(accountAssetNet(db, "system:orphan_escrow", "GOLD") == 150L
          && accountAssetNet(db, "system:orphan_escrow", "DIA") == 250L
          && accountAssetNet(db, "system:orphan_escrow", "ITEM:Equip_Blade_01") == 1L,
          "Scenario C system:orphan_escrow received GOLD, DIA, and ITEM");
      check(scalar(db, "SELECT count(*) FROM economy_double_entry_journal "
          + "WHERE sink_account='system:orphan_escrow' AND asset_type='ITEM:Equip_Blade_01' "
          + "AND item_uid=51005 AND side=1 AND delta_amount=1") == 1L,
          "Scenario C orphan item journal entry preserves non-zero item_uid=51005");

      // Scenario D: legacy gold-only booked mixed mail remains 100% compatible on claim
      MailService.SendResult legacySent;
      System.setProperty("jfzr.ledger.legacyFallback", "true");
      try {
        legacySent = mail.sendMail(1L, "Bob", "LegacyGoldOnly", "gold+dia+item", 100L, 50L, 0L,
            List.of(new AttachmentSpec(0, 3, 1)));
      } finally {
        System.clearProperty("jfzr.ledger.legacyFallback");
      }
      TradeModels.runImmediate(db, conn -> {
        org.jfzr.economy.zenith.OrdinaryMailJournal.sent(
            conn, 1L, 2L, legacySent.mailId(), 100, legacySent.goldAfter());
        return null;
      });
      mail.claimDetailed(2L, legacySent.mailId());
      check(accountAssetNet(db, "escrow:mail:2:" + legacySent.mailId(), "GOLD") == 0L,
          "Scenario D legacy gold-only booked mail settles GOLD cleanly");
      check(scalar(db, "SELECT count(*) FROM (SELECT tx_id,pair_no FROM economy_double_entry_journal "
          + "GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
          "all multi-asset mail journal pairs strictly balanced");
    }
  }

  private static long accountAssetNet(Database db, String account, String asset) throws Exception {
    return scalar(db, "SELECT coalesce(sum(CASE WHEN sink_account='" + account + "' AND side=1 THEN delta_amount "
        + "WHEN source_account='" + account + "' AND side=-1 THEN delta_amount ELSE 0 END),0) "
        + "FROM economy_double_entry_journal WHERE asset_type='" + asset + "'");
  }

  private static boolean tableExists(Database db, String table) throws Exception {
    try (Connection conn = db.open()) {
      return TradeModels.tableExists(conn, table);
    }
  }

  private static void expectIllegalArgMessage(
      ThrowingRunnable task, String expectedMessage, String label) {
    try {
      task.run();
    } catch (IllegalArgumentException ex) {
      check(expectedMessage.equals(ex.getMessage()),
          label + " message=" + ex.getMessage());
      return;
    } catch (Exception other) {
      throw new AssertionError("UNEXPECTED EXCEPTION for " + label + ": " + other, other);
    }
    throw new AssertionError("EXPECTED IllegalArgumentException: " + label);
  }

  private static P12StockSaveBridge.Outcome commitSingleStockTrade(
      P12WaveStateDao dao, String tradeId, long uid, long goldA, long goldB) {
    var before = new P12SocialService.TradeEscrowState(
        tradeId, 1, 2, "Bob", goldA, 0, goldB, 0, Set.of(uid), Set.of(), "LOCKED");
    var after = new P12SocialService.TradeEscrowState(
        tradeId, 1, 2, "Bob", goldB, 0, goldA, 0, Set.of(), Set.of(uid), "COMMITTED");
    dao.upsertTradeEscrow(tradeId, 1, 2, goldA, goldB, 0, 0, String.valueOf(uid), "", "LOCKED");
    return P12StockSaveBridge.commitBilateralTradeAtomic(dao, before, after, "", String.valueOf(uid));
  }

  private static void testTradeInstanceBoundGuardAndModifiedBoeSwitch() throws Exception {
    check(TradeModels.isTradable("BIND_ON_EQUIP", "EQUIPMENT_TAB"),
        "2-arg isTradable preserves BIND_ON_EQUIP compatibility");
    check(!TradeModels.isTradable("BIND_ON_EQUIP", "EQUIPMENT_TAB", true),
        "3-arg isTradable rejects instanceBound=true");
    check(!TradeModels.isTradable("NONE", "EQUIPMENT_TAB", true),
        "3-arg isTradable rejects NONE when instanceBound=true");
    testTradeInstanceBoundColumnGuard();
    testTradeRejectModifiedBoeSwitchWithoutColumn();
  }

  private static void testTradeInstanceBoundColumnGuard() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-instance-bound-");
    try (Database db = new Database(dir.resolve("bound.db").toString(), SoloBalance.VANILLA)) {
      try {
        initSchema(db);
        exec(db, "ALTER TABLE game_character ADD COLUMN updated_at TEXT");
        exec(db, "ALTER TABLE character_inventory ADD COLUMN is_bound INTEGER NOT NULL DEFAULT 0");
        exec(db, "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) "
            + "VALUES (17,'Boe_Blade_01','BIND_ON_EQUIP','EQUIPMENT_TAB','010101',60,'RARE',1)");
        exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,is_bound) VALUES "
            + "(1,301,10,3001,0,'Boe_Blade_01',17,'RARE',100.0,1,0,0,0,0),"
            + "(1,302,11,3002,0,'Boe_Blade_01',17,'RARE',100.0,1,0,0,0,1),"
            + "(1,303,12,3003,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0,1),"
            + "(1,304,13,3004,0,'Boe_Blade_01',17,'RARE',100.0,1,0,0,0,0)");
        var svc = new TradeTransactionService(db, java.time.Clock.systemUTC(), 0L);
        String tid = svc.beginOpenTrade(1L, 2L, "Bob").tradeId();
        expectIllegalArgMessage(
            () -> svc.putItem(1L, tid, 0, 11, 1, 3002L),
            "Bound or non-tradable item",
            "putItem rejects is_bound=1 BOE");
        expectIllegalArgMessage(
            () -> svc.putItem(1L, tid, 0, 12, 1, 3003L),
            "Bound or non-tradable item",
            "putItem rejects is_bound=1 NONE");
        var esc = svc.putItem(1L, tid, 0, 10, 1, 3001L);
        check(esc.itemUid() == 3001L, "putItem allows is_bound=0 BOE");
        var confirmed = svc.firstConfirm(1L, tid, svc.getSession(tid).version());
        var settled = svc.secondConfirmAndSettle(2L, tid, confirmed.version());
        check("COMMITTED".equals(settled.status()) && settled.itemsMovedToPartner() == 1,
            "is_bound=0 BOE settles in TradeTransactionService");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=3001") == 2L,
            "3001 moved to Bob");

        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        long g1 = gold(db, 1L);
        long g2 = gold(db, 2L);
        check(commitSingleStockTrade(dao, "bound-boe-reject", 3002L, 100L, 50L)
            == P12StockSaveBridge.Outcome.REJECTED,
            "StockTradeSettlement rejects is_bound=1 BOE");
        check(commitSingleStockTrade(dao, "bound-none-reject", 3003L, 100L, 50L)
            == P12StockSaveBridge.Outcome.REJECTED,
            "StockTradeSettlement rejects is_bound=1 NONE");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=3002") == 1L
            && scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=3003") == 1L,
            "rejected bound items keep original owner");
        check(gold(db, 1L) == g1 && gold(db, 2L) == g2, "rejected bound trades preserve balances");
        check(commitSingleStockTrade(dao, "unbound-boe-commit", 3004L, 100L, 50L)
            == P12StockSaveBridge.Outcome.COMMITTED,
            "StockTradeSettlement commits is_bound=0 BOE");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=3004") == 2L,
            "3004 moved to Bob in StockTradeSettlement");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void testTradeRejectModifiedBoeSwitchWithoutColumn() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-modified-boe-");
    try (Database db = new Database(dir.resolve("modified-boe.db").toString(), SoloBalance.VANILLA)) {
      try {
        initSchema(db);
        exec(db, "ALTER TABLE game_character ADD COLUMN updated_at TEXT");
        exec(db, "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) "
            + "VALUES (17,'Boe_Blade_01','BIND_ON_EQUIP','EQUIPMENT_TAB','010101',60,'RARE',1)");
        exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES "
            + "(1,401,10,4001,0,'Boe_Blade_01',17,'RARE',100.0,1,0,0,5),"
            + "(1,402,11,4002,0,'Boe_Blade_01',17,'RARE',100.0,1,0,0,0),"
            + "(1,403,12,4003,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,5),"
            + "(1,404,13,4004,0,'Boe_Blade_01',17,'RARE',100.0,1,0,0,5)");
        var svc = new TradeTransactionService(db, java.time.Clock.systemUTC(), 0L);
        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        long g1 = gold(db, 1L);
        long g2 = gold(db, 2L);
        System.setProperty(TradeModels.REJECT_MODIFIED_BOE_PROP, "true");
        try {
          String tid = svc.beginOpenTrade(1L, 2L, "Bob").tradeId();
          expectIllegalArgMessage(
              () -> svc.putItem(1L, tid, 0, 10, 1, 4001L),
              "Bound or non-tradable item",
              "rejectModifiedBoe=true blocks enhanced BOE in putItem");
          check(commitSingleStockTrade(dao, "mod-boe-reject", 4001L, 100L, 50L)
              == P12StockSaveBridge.Outcome.REJECTED,
              "rejectModifiedBoe=true blocks enhanced BOE in StockTradeSettlement");
          check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=4001") == 1L
              && gold(db, 1L) == g1 && gold(db, 2L) == g2,
              "blocked enhanced BOE preserves owner and balances");
          check(svc.putItem(1L, tid, 0, 11, 1, 4002L).itemUid() == 4002L,
              "rejectModifiedBoe=true still allows unenhanced BOE");
          check(svc.putItem(1L, tid, 0, 12, 1, 4003L).itemUid() == 4003L,
              "rejectModifiedBoe=true still allows enhanced NONE");
          svc.cancelTrade(1L, tid);
        } finally {
          System.clearProperty(TradeModels.REJECT_MODIFIED_BOE_PROP);
        }
        String tidAfter = svc.beginOpenTrade(1L, 2L, "Bob").tradeId();
        check(svc.putItem(1L, tidAfter, 0, 10, 1, 4001L).itemUid() == 4001L,
            "clearing rejectModifiedBoe allows enhanced BOE in putItem");
        var confirmedAfter = svc.firstConfirm(1L, tidAfter, svc.getSession(tidAfter).version());
        check("COMMITTED".equals(svc.secondConfirmAndSettle(2L, tidAfter, confirmedAfter.version()).status()),
            "clearing rejectModifiedBoe settles enhanced BOE");
        check(commitSingleStockTrade(dao, "mod-boe-allow", 4004L, 100L, 50L)
            == P12StockSaveBridge.Outcome.COMMITTED,
            "clearing rejectModifiedBoe allows enhanced BOE in StockTradeSettlement");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static long ledgerAccountNet(Database db, String account) throws Exception {
    return scalar(db,
        "SELECT coalesce(sum(CASE WHEN sink_account='" + account + "' AND side=1 THEN delta_amount "
            + "WHEN source_account='" + account + "' AND side=-1 THEN delta_amount ELSE 0 END),0) "
            + "FROM economy_double_entry_journal");
  }

  private static long orphanEscrowGold(Database db) throws Exception {
    return tableExists(db, "economy_system_account")
        ? scalar(db,
            "SELECT coalesce(sum(balance),0) FROM economy_system_account "
                + "WHERE account='system:orphan_escrow' AND asset='GOLD'")
        : 0L;
  }

  private static void testMailReturnEscrowRolloverConservation() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-mail-return-rollover-");
    try (Database db = new Database(dir.resolve("rollover.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      exec(db, "INSERT OR REPLACE INTO game_character(id,name,gold,dia,level) VALUES "
          + "(101,'SenderA',10000,100,60),(102,'RecipB',2000,100,60),"
          + "(103,'DeletedSender',10000,100,60),(104,'RecipC',2000,100,60),"
          + "(105,'SecondLiqA',10000,100,60),(106,'SecondLiqB',2000,100,60),"
          + "(107,'LegacySender',10000,100,60),(108,'LegacyRecip',2000,100,60)");
      var mail = new MailService(db);

      // Scenario A: Active sender -> B liquidated -> A claims returned mail.
      long orphan0 = orphanEscrowGold(db);
      var sentA = mail.sendMail(101L, "RecipB", "ReturnA", "1500g", 1500L, 0L, 0L, List.of());
      int liqA = TradeModels.runImmediate(
          db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 102L));
      check(liqA == 1, "Scenario A liquidated 1 mail");
      var inboxA = mail.listDetailed(101L);
      check(inboxA.size() == 1 && inboxA.getFirst().message().gold() == 1500,
          "Scenario A sender received return mail");
      long returnIdA = inboxA.getFirst().message().id();
      // Idempotency: re-invoking returned() with the same orig mail key must not duplicate or throw.
      TradeModels.runImmediate(db, conn -> {
        org.jfzr.economy.zenith.OrdinaryMailJournal.returned(
            conn, 102L, sentA.mailId(), 101L, returnIdA, 1500);
        return 0;
      });
      check(scalar(db, "SELECT count(*) FROM economy_ledger_tx WHERE request_key='ordinary-mail:return:102:"
          + sentA.mailId() + "'") == 1L, "Scenario A rollover tx is idempotent");
      mail.claimDetailed(101L, returnIdA);
      check(gold(db, 101L) == 10000L, "Scenario A sender wallet restored");
      check(ledgerAccountNet(db, "character:101") == 0L, "Scenario A sender ledger net is 0");
      check(ledgerAccountNet(db, "escrow:mail:102:" + sentA.mailId()) == 0L,
          "Scenario A orig escrow net is 0");
      check(ledgerAccountNet(db, "escrow:mail:101:" + returnIdA) == 0L,
          "Scenario A return escrow net is 0");
      check(orphanEscrowGold(db) - orphan0 == 0L, "Scenario A orphan escrow delta is 0");

      // Scenario B: Deleted sender -> B liquidated -> forfeited to system:orphan_escrow.
      long orphan1 = orphanEscrowGold(db);
      var sentB = mail.sendMail(103L, "RecipC", "OrphanB", "1500g", 1500L, 0L, 0L, List.of());
      exec(db, "DELETE FROM game_character WHERE id=103");
      int liqB = TradeModels.runImmediate(
          db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 104L));
      check(liqB == 1, "Scenario B liquidated 1 mail");
      check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=103") == 0L,
          "Scenario B no return mail generated for deleted sender");
      check(ledgerAccountNet(db, "escrow:mail:104:" + sentB.mailId()) == 0L,
          "Scenario B orig escrow net is 0");
      check(orphanEscrowGold(db) - orphan1 == 1500L, "Scenario B orphan escrow delta is +1500");

      // Scenario C: Secondary liquidation of returned mail before sender claims.
      long orphan2 = orphanEscrowGold(db);
      var sentC = mail.sendMail(105L, "SecondLiqB", "SecondLiq", "1500g", 1500L, 0L, 0L, List.of());
      TradeModels.runImmediate(db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 106L));
      var inboxC = mail.listDetailed(105L);
      check(inboxC.size() == 1, "Scenario C sender received return mail");
      long returnIdC = inboxC.getFirst().message().id();
      check(orphanEscrowGold(db) - orphan2 == 0L, "Scenario C first liquidation orphan delta is 0");
      int liqC2 = TradeModels.runImmediate(
          db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 105L));
      check(liqC2 == 1, "Scenario C secondary liquidation processed return mail");
      check(ledgerAccountNet(db, "escrow:mail:106:" + sentC.mailId()) == 0L,
          "Scenario C orig escrow net is 0");
      check(ledgerAccountNet(db, "escrow:mail:105:" + returnIdC) == 0L,
          "Scenario C return escrow net is 0");
      check(orphanEscrowGold(db) - orphan2 == 1500L,
          "Scenario C secondary liquidation orphan escrow delta is +1500");

      // Scenario D (Guardrail): Booked mail liquidated & claimed under jfzr.ledger.legacyFallback=true.
      long orphan3 = orphanEscrowGold(db);
      var sentD = mail.sendMail(107L, "LegacyRecip", "LegacyRollover", "700g", 700L, 0L, 0L, List.of());
      System.setProperty("jfzr.ledger.legacyFallback", "true");
      try {
        TradeModels.runImmediate(db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 108L));
        long returnIdD = mail.listDetailed(107L).getFirst().message().id();
        mail.claimDetailed(107L, returnIdD);
        check(ledgerAccountNet(db, "escrow:mail:108:" + sentD.mailId()) == 0L,
            "LegacyFallback orig escrow net is 0");
        check(ledgerAccountNet(db, "escrow:mail:107:" + returnIdD) == 0L,
            "LegacyFallback return escrow net is 0");
        check(ledgerAccountNet(db, "character:107") == 0L, "LegacyFallback sender ledger net is 0");
        check(orphanEscrowGold(db) - orphan3 == 0L, "LegacyFallback orphan escrow delta is 0");
      } finally {
        System.clearProperty("jfzr.ledger.legacyFallback");
      }
    }
  }

  private static void testCharacterDeleteEscrowGuardMailPurgeAndAuctionSkip() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-char-delete-escrow-guard-");
    try (Database db = new Database(dir.resolve("char-delete-escrow.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      try (Connection conn = db.open()) {
        EnchantService.ensureSchema(conn);
        MailService.ensureSchema(conn);
      }
      Phase9Auction.installSchema(db);
      TradeTransactionService.installSchema(db);
      new org.jfzr.data.dao.P12WaveStateDao(db);
      var charDao = new org.jfzr.data.dao.CharacterDao(db);
      var mailSvc = new MailService(db);
      var tradeSvc = new TradeTransactionService(db);
      var waveDao = new org.jfzr.data.dao.P12WaveStateDao(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        waveDao.ensureSchema(conn);
        st.execute("CREATE TABLE IF NOT EXISTS account("
            + "id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE, password TEXT NOT NULL DEFAULT '')");
        st.execute("ALTER TABLE game_character ADD COLUMN account_id INTEGER NOT NULL DEFAULT 0");
        st.execute("ALTER TABLE game_character ADD COLUMN slot_index INTEGER NOT NULL DEFAULT 0");
        st.execute("ALTER TABLE game_character ADD COLUMN updated_at TEXT");
        st.execute("ALTER TABLE inventory_tab_map ADD COLUMN scope TEXT NOT NULL DEFAULT 'ACCOUNT'");
        st.execute("CREATE TABLE IF NOT EXISTS p9_trades("
            + "oid INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL,"
            + " item TEXT NOT NULL, qty INTEGER NOT NULL, price INTEGER NOT NULL, expires INTEGER NOT NULL)");
      }

      // Seed accounts and characters for scenarios A, B, C, D
      exec(db, "INSERT OR IGNORE INTO account(id,login,password) VALUES "
          + "(201,'acc_alice',''),(202,'acc_bob',''),(203,'acc_seller',''),"
          + "(204,'acc_bidder',''),(205,'acc_buyer',''),(206,'acc_guard','')");
      exec(db, "INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,gold,dia,level) VALUES "
          + "(201,201,0,'DelAlice',10000,500,60),"
          + "(202,202,0,'DelBob',5000,100,60),"
          + "(203,202,1,'DelBobAlt',5000,100,60),"
          + "(204,203,0,'DelSeller',10000,500,60),"
          + "(205,204,0,'DelBidder',20000,500,60),"
          + "(206,205,0,'DelBuyer',50000,500,60),"
          + "(207,206,0,'DelGuard',10000,500,60)");
      exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES "
          + "(201,20101,0,201001,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,7,'CRIT+5'),"
          + "(204,20401,0,204001,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,5,NULL),"
          + "(204,20402,0,204002,0,'Material_Ore_01',13,'LOW',100.0,6,0,3,0,NULL),"
          + "(207,20701,0,207001,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,3,NULL),"
          + "(207,20702,0,207002,0,'Material_Ore_01',13,'LOW',100.0,4,0,3,0,NULL)");
      long aliceEquipInvId = scalar(db,
          "SELECT id FROM character_inventory WHERE character_id=201 AND item_serial=201001");
      exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
          + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at) "
          + "VALUES(201," + aliceEquipInvId + ",0,'ENCH_DEL_B','SCROLL_DEL_B','RARE','ATK','PLUS',88.0,0.15,88,1700000999)");
      mailSvc.creditQuartz(201L, 300L);

      // Scenario A: markDeleted rejects every active escrow source and leaves delete_at NULL
      var guardListing = Phase9Auction.listItem(db, 207L, 0, 0, 1, 2000L, 100L, 1, 100_000L);
      check(!charDao.markDeleted("acc_guard", "DelGuard")
          && scalar(db, "SELECT count(*) FROM game_character WHERE id=207 AND delete_at IS NULL") == 1L,
          "Scenario A: markDeleted blocks active auction_listings");
      Phase9Auction.placeBid(db, 205L, guardListing.listingId(), 500L, 100_010L);
      check(!charDao.markDeleted("acc_bidder", "DelBidder")
          && scalar(db, "SELECT count(*) FROM game_character WHERE id=205 AND delete_at IS NULL") == 1L,
          "Scenario A: markDeleted blocks active auction_bids");
      Phase9Auction.buyout(db, 206L, guardListing.listingId(), 100_020L);
      TradeModels.runImmediate(db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 205L));
      TradeModels.runImmediate(db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 207L));

      long matRowId = scalar(db,
          "SELECT id FROM character_inventory WHERE character_id=207 AND item_id='Material_Ore_01'");
      TradeModels.runImmediate(db, conn ->
          org.jfzr.economy.zenith.AuctionEscrow.register(conn, 207L, matRowId, 2, 100L, 999_999_999L));
      long matOid = scalar(db, "SELECT oid FROM p9_trades WHERE owner=207 LIMIT 1");
      check(!charDao.markDeleted("acc_guard", "DelGuard")
          && scalar(db, "SELECT count(*) FROM game_character WHERE id=207 AND delete_at IS NULL") == 1L,
          "Scenario A: markDeleted blocks p9_trades/economy_auction_escrow");
      TradeModels.runImmediate(db, conn ->
          org.jfzr.economy.zenith.AuctionEscrow.settle(conn, 207L, matOid, 2, 100_030L, true));

      long cashOrderId = waveDao.insertCashExchangeOrder(207, 500L, 10.0f, "LISTED");
      exec(db, "INSERT INTO economy_cash_escrow(order_id,seller,gold,dia) VALUES(" + cashOrderId + ",207,500,50)");
      check(!charDao.markDeleted("acc_guard", "DelGuard"),
          "Scenario A: markDeleted blocks p12_cash_exchange_order/economy_cash_escrow");
      exec(db, "DELETE FROM economy_cash_escrow WHERE order_id=" + cashOrderId);
      exec(db, "UPDATE p12_cash_exchange_order SET status='CANCELLED' WHERE order_id=" + cashOrderId);

      var trSession = tradeSvc.beginOpenTrade(207L, 206L, "DelBuyer");
      check(!charDao.markDeleted("acc_guard", "DelGuard"),
          "Scenario A: markDeleted blocks active trade_sessions");
      tradeSvc.cancelTrade(207L, trSession.tradeId());

      exec(db, "INSERT INTO p12_trade_escrow(trade_id,initiator_id,partner_id,gold_a,gold_b,dia_a,dia_b,"
          + "items_a,items_b,state,updated_at) VALUES('p12-del-guard',207,206,100,0,0,0,'','','OPEN',1000)");
      check(!charDao.markDeleted("acc_guard", "DelGuard"),
          "Scenario A: markDeleted blocks OPEN p12_trade_escrow");
      exec(db, "UPDATE p12_trade_escrow SET state='LOCKED' WHERE trade_id='p12-del-guard'");
      check(!charDao.markDeleted("acc_guard", "DelGuard"),
          "Scenario A: markDeleted blocks LOCKED p12_trade_escrow");
      exec(db, "UPDATE p12_trade_escrow SET state='ROLLED_BACK' WHERE trade_id='p12-del-guard'");

      mailSvc.sendMail(206L, "DelGuard", "BlockMail", "1g", 1L, 0L, 0L, List.of());
      check(!charDao.markDeleted("acc_guard", "DelGuard"),
          "Scenario A: markDeleted blocks unclaimed track2_mail");
      TradeModels.runImmediate(db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 207L));
      check(charDao.markDeleted("acc_guard", "DelGuard")
          && charDao.isDeletePending("acc_guard", "DelGuard"),
          "Scenario A: markDeleted succeeds once all escrows cleared");

      // Scenario B: 1g + multi-asset enchanted mail to expired Bob -> purgeExpiredByLogin returns 1,
      // BobAlt stays intact, Alice recovers 100% of gold/dia/quartz/enchanted item with zero orphan delta
      long orphanBeforeB = orphanEscrowGold(db);
      var sent1g = mailSvc.sendMail(201L, "DelBob", "OneGold", "1g", 1L, 0L, 0L, List.of());
      var sentMulti = mailSvc.sendMail(
          201L, "DelBob", "MultiAsset", "all", 250L, 40L, 75L,
          List.of(new MailService.AttachmentSpec(0, 0, 1)));
      String past = java.time.LocalDateTime.now().minusHours(2).toString();
      exec(db, "UPDATE game_character SET delete_at='" + past + "' WHERE id=202");
      int purgedB = charDao.purgeExpiredByLogin("acc_bob");
      check(purgedB == 1, "Scenario B: purgeExpiredByLogin deleted expired Bob despite unclaimed mail");
      check(scalar(db, "SELECT count(*) FROM game_character WHERE id=202") == 0L,
          "Scenario B: Bob physically deleted");
      check(scalar(db, "SELECT count(*) FROM game_character WHERE id=203") == 1L,
          "Scenario B: surviving BobAlt retained");
      var aliceInbox = mailSvc.listDetailed(201L);
      check(aliceInbox.size() == 2
          && aliceInbox.stream().allMatch(m -> "MAIL_RETURN".equals(m.mailKind())),
          "Scenario B: Alice received 2 MAIL_RETURN messages");
      check(ledgerAccountNet(db, "escrow:mail:202:" + sent1g.mailId()) == 0L
          && ledgerAccountNet(db, "escrow:mail:202:" + sentMulti.mailId()) == 0L,
          "Scenario B: Bob mail escrow ledger nets zeroed");
      check(orphanEscrowGold(db) - orphanBeforeB == 0L,
          "Scenario B: orphan escrow delta is 0");
      for (var ret : aliceInbox) {
        mailSvc.claimDetailed(201L, ret.message().id());
      }
      check(gold(db, 201L) == 10000L
          && scalar(db, "SELECT dia FROM game_character WHERE id=201") == 500L
          && mailSvc.getQuartz(201L) == 300L,
          "Scenario B: Alice recovered 100% gold/dia/quartz");
      check(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE character_id=201 AND stat_key='ATK' AND stat_value=88") == 1L,
          "Scenario B: Alice recovered enchanted item attachment");

      // Scenario C: Expired seller (204) with 168h (7d) equip listing + bidder (205) + material listing
      // purgeExpiredByLogin skips both, buyer completes buyout & settle cleanly, then purge deletes both
      var equipListing = Phase9Auction.listItem(db, 204L, 0, 0, 1, 3000L, 500L, 7, 200_000L);
      Phase9Auction.placeBid(db, 205L, equipListing.listingId(), 800L, 200_010L);
      long sellerMatRow = scalar(db,
          "SELECT id FROM character_inventory WHERE character_id=204 AND item_id='Material_Ore_01'");
      TradeModels.runImmediate(db, conn ->
          org.jfzr.economy.zenith.AuctionEscrow.register(conn, 204L, sellerMatRow, 3, 200L, 999_999_999L));
      long sellerMatOid = scalar(db, "SELECT oid FROM p9_trades WHERE owner=204 LIMIT 1");
      exec(db, "UPDATE game_character SET delete_at='" + past + "' WHERE id IN (204,205)");

      check(charDao.purgeExpiredByLogin("acc_seller") == 0,
          "Scenario C: purgeExpiredByLogin skips expired seller with active auctions");
      check(charDao.purgeExpiredByLogin("acc_bidder") == 0,
          "Scenario C: purgeExpiredByLogin skips expired active bidder");
      check(scalar(db, "SELECT count(*) FROM game_character WHERE id IN (204,205)") == 2L,
          "Scenario C: seller and bidder retained while auctions active");

      var buyoutRes = Phase9Auction.buyout(db, 206L, equipListing.listingId(), 200_020L);
      check("SOLD".equals(buyoutRes.status()), "Scenario C: buyer buyout succeeds without Unknown character");
      TradeModels.runImmediate(db, conn ->
          org.jfzr.economy.zenith.AuctionEscrow.settle(conn, 206L, sellerMatOid, 3, 200_030L, false));
      check(scalar(db, "SELECT count(*) FROM p9_trades WHERE oid=" + sellerMatOid) == 0L,
          "Scenario C: buyer material settle succeeds without Invalid or expired player listing");

      check(charDao.purgeExpiredByLogin("acc_seller") == 1
          && scalar(db, "SELECT count(*) FROM game_character WHERE id=204") == 0L,
          "Scenario C: seller purged after all auctions settled");
      check(charDao.purgeExpiredByLogin("acc_bidder") == 1
          && scalar(db, "SELECT count(*) FROM game_character WHERE id=205") == 0L,
          "Scenario C: bidder purged after outbid and mail liquidation");

      // Scenario D: Legacy trigger migration adds OLD.quantity > 0 protection
      exec(db, "DROP TRIGGER IF EXISTS tr_track2_mail_protect_unclaimed");
      exec(db, "CREATE TRIGGER tr_track2_mail_protect_unclaimed "
          + "BEFORE DELETE ON track2_mail "
          + "WHEN OLD.claimed = 0 AND OLD.deleted = 0 AND ("
          + "OLD.gold > 0 "
          + "OR EXISTS (SELECT 1 FROM mail_currency_meta m WHERE m.mail_id = OLD.id "
          + "AND (m.dia > 0 OR m.quartz > 0)) "
          + "OR EXISTS (SELECT 1 FROM mail_attachments a WHERE a.mail_id = OLD.id "
          + "AND a.state = 'HELD')) "
          + "BEGIN SELECT RAISE(ABORT, 'UNCLAIMED_ESCROW_MAIL_DELETE_BLOCKED'); END");
      try (Connection conn = db.open()) {
        MailService.ensureSchema(conn);
      }
      exec(db, "INSERT INTO track2_mail(id,owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted) "
          + "VALUES(99001,201,-99001,'LegacyItem','5 potions',1,0,'Potion_01',5,0,0)");
      boolean triggerBlocked = false;
      try {
        exec(db, "DELETE FROM track2_mail WHERE id=99001");
      } catch (java.sql.SQLException expected) {
        triggerBlocked = expected.getMessage() != null
            && expected.getMessage().contains("UNCLAIMED_ESCROW_MAIL_DELETE_BLOCKED");
      }
      check(triggerBlocked,
          "Scenario D: migrated tr_track2_mail_protect_unclaimed blocks OLD.quantity > 0 delete");
      TradeModels.runImmediate(db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 201L));
      exec(db, "DELETE FROM track2_mail WHERE id=99001");
      check(scalar(db, "SELECT count(*) FROM track2_mail WHERE id=99001") == 0L,
          "Scenario D: delete succeeds after returnUnclaimedPlayerMailForCharacter liquidation");
    }
  }

  private static void testFallbackSnapshotExtendedMetadataAndLockOrder() throws Exception {
    // 1. Post-lock tampering on p3_dye, p12_equipment_given_name, economy_enhance_pity, character_item_enchants
    String[][] tamperCases = {
        {"p3_dye delete", "DELETE FROM p3_dye WHERE instance=%d AND channel=1"},
        {"p3_dye color", "UPDATE p3_dye SET color=999 WHERE instance=%d AND channel=0"},
        {"given_name", "UPDATE p12_equipment_given_name SET given_name='TAMPERED' WHERE item_serial=1001 AND character_id=1"},
        {"pity misses", "UPDATE economy_enhance_pity SET misses=0 WHERE instance_id=%d AND item_uid=1001"},
        {"pity level", "UPDATE economy_enhance_pity SET level=1 WHERE instance_id=%d AND item_uid=1001"},
        {"enchant stats", "UPDATE character_item_enchants SET stat_value=1.0, relative_rate=0.01, grade='COMMON' WHERE inventory_id=%d AND character_id=1"},
    };
    for (String[] tc : tamperCases) {
      assertFallbackTamperRejected(tc[0], tc[1]);
    }
    // 2. Normal bilateral trade with full extended metadata
    assertFallbackExtendedMetadataNormalCommit();
    // 3. Legacy schema without equipment_instance_status.source and newer enchant columns
    assertFallbackLegacySchemaWithoutSourceColumn();
    // 4. Snapshot calculation failure on firstConfirm must not tear DB/memory lock state
    assertFallbackSnapshotFailureNoLockTear();
  }

  private static void seedFullExtendedMetadata(Database db, long rowId, long itemUid, int ownerId)
      throws Exception {
    exec(db, "CREATE TABLE IF NOT EXISTS p3_dye("
        + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL, "
        + "PRIMARY KEY(instance, channel))");
    exec(db, "CREATE TABLE IF NOT EXISTS p12_equipment_given_name("
        + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
        + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY(character_id, item_serial))");
    exec(db, "CREATE TABLE IF NOT EXISTS economy_enhance_pity("
        + "instance_id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL UNIQUE, "
        + "level INTEGER NOT NULL, misses INTEGER NOT NULL)");
    exec(db, "CREATE TABLE IF NOT EXISTS character_item_enchants("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
        + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
        + "enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, "
        + "grade TEXT NOT NULL DEFAULT '', stat_key TEXT NOT NULL DEFAULT '', "
        + "increase_type TEXT NOT NULL DEFAULT 'PLUS', stat_value REAL NOT NULL DEFAULT 0.0, "
        + "relative_rate REAL NOT NULL DEFAULT 0.0, market_product_id INTEGER NOT NULL DEFAULT 0, "
        + "applied_at INTEGER NOT NULL, UNIQUE(inventory_id, slot_index))");
    exec(db, "CREATE TABLE IF NOT EXISTS equipment_instance_status("
        + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
        + "value REAL NOT NULL, source TEXT NOT NULL DEFAULT '')");
    exec(db, "INSERT INTO p3_dye(instance,channel,color) VALUES (" + rowId + ",0,16755217),(" + rowId + ",1,1122867)");
    exec(db, "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
        + "VALUES (" + ownerId + "," + itemUid + ",'Excalibur',1000)");
    exec(db, "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) "
        + "VALUES (" + rowId + "," + itemUid + ",12,7)");
    exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
        + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,applied_at) "
        + "VALUES (" + ownerId + "," + rowId + ",0,'ENCH_ATK','Scroll_Atk','LEGEND','ATK','PLUS',120.5,0.15,1000)");
    exec(db, "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) "
        + "VALUES (" + rowId + ",'OPTION','CRIT_RATE',5.5,'REFORGE')");
  }

  private static void initFallbackFullSchema(Database db) throws Exception {
    initSchema(db);
    exec(db, "ALTER TABLE game_character ADD COLUMN updated_at TEXT");
    exec(db, "ALTER TABLE inventory_tab_map ADD COLUMN scope TEXT NOT NULL DEFAULT 'ACCOUNT'");
  }

  private static void assertFallbackTamperRejected(String label, String tamperSqlFmt) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-fallback-tamper-");
    try (Database db = new Database(dir.resolve("tamper.db").toString(), SoloBalance.VANILLA)) {
      try {
        initFallbackFullSchema(db);
        long rowId = scalar(db, "SELECT id FROM character_inventory WHERE character_id=1 AND item_serial=1001");
        seedFullExtendedMetadata(db, rowId, 1001L, 1);
        Session alice = fallbackSession(1, "Alice");
        Session bob = fallbackSession(2, "Bob");
        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        long gA0 = gold(db, 1L);
        long gB0 = gold(db, 2L);
        long dA0 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
        long dB0 = scalar(db, "SELECT dia FROM game_character WHERE id=2");

        dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(0, 200));
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_PUT_GOLD, u32s(300, 40));
        String tradeId = P12SocialService.currentTrade(1).tradeId();
        int ver = fallbackOfferVersion(tradeId);
        rewindFallbackOfferUpdatedMs(tradeId, 5000L);
        check(dispatchResult(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(ver)) == 0,
            "tamper[" + label + "] firstConfirm succeeds");
        check("LOCKED".equals(dao.loadTradeEscrowState(tradeId)),
            "tamper[" + label + "] persisted LOCKED");

        String tamperSql = tamperSqlFmt.contains("%d") ? String.format(tamperSqlFmt, rowId) : tamperSqlFmt;
        exec(db, tamperSql);
        int lockedVer = fallbackOfferVersion(tradeId);
        check(dispatchResult(db, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32s(lockedVer)) == 1,
            "tamper[" + label + "] secondConfirm rejected with Result=1");
        check("ROLLED_BACK".equals(dao.loadTradeEscrowState(tradeId)),
            "tamper[" + label + "] state persisted as ROLLED_BACK");
        check(gold(db, 1L) == gA0 && gold(db, 2L) == gB0 && gold(db, 1L) + gold(db, 2L) == gA0 + gB0,
            "tamper[" + label + "] gold conserved");
        long dA1 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
        long dB1 = scalar(db, "SELECT dia FROM game_character WHERE id=2");
        check(dA1 == dA0 && dB1 == dB0 && dA1 + dB1 == dA0 + dB0,
            "tamper[" + label + "] dia conserved");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 1L,
            "tamper[" + label + "] item 1001 retained by seller");
      } finally {
        P12SocialService.onCharacterDisconnect(db, 1L);
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void assertFallbackExtendedMetadataNormalCommit() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-fallback-ext-ok-");
    try (Database db = new Database(dir.resolve("ext-ok.db").toString(), SoloBalance.VANILLA)) {
      try {
        initFallbackFullSchema(db);
        long rowId = scalar(db, "SELECT id FROM character_inventory WHERE character_id=1 AND item_serial=1001");
        seedFullExtendedMetadata(db, rowId, 1001L, 1);
        Session alice = fallbackSession(1, "Alice");
        Session bob = fallbackSession(2, "Bob");
        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        long gA0 = gold(db, 1L);
        long gB0 = gold(db, 2L);
        long dA0 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
        long dB0 = scalar(db, "SELECT dia FROM game_character WHERE id=2");

        dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(100, 200));
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_PUT_GOLD, u32s(300, 40));
        String tradeId = P12SocialService.currentTrade(1).tradeId();
        int ver = fallbackOfferVersion(tradeId);
        rewindFallbackOfferUpdatedMs(tradeId, 5000L);
        check(dispatchResult(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(ver)) == 0,
            "normal ext-meta firstConfirm succeeds");
        int lockedVer = fallbackOfferVersion(tradeId);
        check(dispatchResult(db, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32s(lockedVer)) == 0,
            "normal ext-meta secondConfirm commits");
        check("COMMITTED".equals(dao.loadTradeEscrowState(tradeId)), "normal ext-meta persisted COMMITTED");

        long diaFee = (200L / 20L) + (40L / 20L);
        check(gold(db, 1L) + gold(db, 2L) == gA0 + gB0 && gold(db, 1L) == gA0 + 200L && gold(db, 2L) == gB0 - 200L,
            "normal ext-meta gold conserved");
        long dA1 = scalar(db, "SELECT dia FROM game_character WHERE id=1");
        long dB1 = scalar(db, "SELECT dia FROM game_character WHERE id=2");
        check(dA1 + dB1 + diaFee == dA0 + dB0, "normal ext-meta dia+fee conserved");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 2L,
            "normal ext-meta 1001 transferred to Bob");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001") == 1L,
            "normal ext-meta 2001 transferred to Alice");
        check(scalar(db, "SELECT count(*) FROM p3_dye WHERE instance=" + rowId
            + " AND ((channel=0 AND color=16755217) OR (channel=1 AND color=1122867))") == 2L,
            "normal ext-meta p3_dye preserved");
        check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=2 "
            + "AND item_serial=1001 AND given_name='Excalibur'") == 1L,
            "normal ext-meta given_name migrated to buyer");
        check(scalar(db, "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=" + rowId
            + " AND item_uid=1001 AND level=12 AND misses=7") == 1L,
            "normal ext-meta enhance pity preserved");
        check(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE character_id=2 "
            + "AND inventory_id=" + rowId + " AND grade='LEGEND' AND stat_key='ATK' "
            + "AND increase_type='PLUS' AND stat_value=120.5 AND relative_rate=0.15") == 1L,
            "normal ext-meta enchant columns migrated to buyer");
      } finally {
        P12SocialService.onCharacterDisconnect(db, 1L);
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void assertFallbackLegacySchemaWithoutSourceColumn() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-fallback-legacy-src-");
    try (Database db = new Database(dir.resolve("legacy-src.db").toString(), SoloBalance.VANILLA)) {
      try {
        initFallbackFullSchema(db);
        long rowId = scalar(db, "SELECT id FROM character_inventory WHERE character_id=1 AND item_serial=1001");
        exec(db, "CREATE TABLE equipment_instance_status("
            + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL)");
        exec(db, "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value) "
            + "VALUES (" + rowId + ",'OPTION','CRIT_RATE',4.25)");
        exec(db, "CREATE TABLE character_item_enchants("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
            + "enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, applied_at INTEGER NOT NULL)");
        exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,"
            + "enchant_id,scroll_item_id,applied_at) VALUES (1," + rowId + ",0,'ENCH_OLD','Scroll_Old',1000)");
        Session alice = fallbackSession(1, "Alice");
        Session bob = fallbackSession(2, "Bob");
        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        long gA0 = gold(db, 1L);
        long gB0 = gold(db, 2L);

        dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_PUT_GOLD, u32s(250, 0));
        String tradeId = P12SocialService.currentTrade(1).tradeId();
        int ver = fallbackOfferVersion(tradeId);
        rewindFallbackOfferUpdatedMs(tradeId, 5000L);
        check(dispatchResult(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(ver)) == 0,
            "legacy schema without source/enchant cols firstConfirm succeeds");
        int lockedVer = fallbackOfferVersion(tradeId);
        check(dispatchResult(db, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32s(lockedVer)) == 0,
            "legacy schema without source/enchant cols secondConfirm succeeds");
        check("COMMITTED".equals(dao.loadTradeEscrowState(tradeId)), "legacy schema trade committed");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 2L,
            "legacy schema item 1001 delivered to Bob");
        check(gold(db, 1L) == gA0 + 250L && gold(db, 2L) == gB0 - 250L,
            "legacy schema gold conserved");
      } finally {
        P12SocialService.onCharacterDisconnect(db, 1L);
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static void assertFallbackSnapshotFailureNoLockTear() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-fallback-lock-tear-");
    try (Database db = new Database(dir.resolve("lock-tear.db").toString(), SoloBalance.VANILLA)) {
      try {
        initFallbackFullSchema(db);
        Session alice = fallbackSession(1, "Alice");
        Session bob = fallbackSession(2, "Bob");
        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

        dispatchFallback(db, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        dispatchFallback(db, alice, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        dispatchFallback(db, bob, P12SocialService.OP_TRADE_PUT_GOLD, u32s(300, 0));
        String tradeId = P12SocialService.currentTrade(1).tradeId();
        String stateBefore = dao.loadTradeEscrowState(tradeId);
        int verBefore = fallbackOfferVersion(tradeId);
        check("ESCROW".equals(stateBefore), "pre-lock escrow state is ESCROW");

        // Remove Alice's offered item row so computeSnapshotHashForLock fails (returns null)
        exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND item_serial=1001");
        rewindFallbackOfferUpdatedMs(tradeId, 5000L);
        check(dispatchResult(db, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(verBefore)) == 1,
            "firstConfirm fails with Result=1 when offered item missing");
        check(stateBefore.equals(dao.loadTradeEscrowState(tradeId)),
            "SQLite p12_trade_escrow.state remains ESCROW (not LOCKED) on snapshot failure");
        check(stateBefore.equals(P12SocialService.currentTrade(1).status()),
            "in-memory trade status remains ESCROW on snapshot failure");
        check(fallbackOfferVersion(tradeId) == verBefore,
            "offer version unchanged on snapshot failure");

        Class<?> bookClass = Class.forName("org.jfzr.feature.TradeEscrowBook");
        var hashField = bookClass.getDeclaredField("LOCKED_SNAPSHOT_HASH");
        hashField.setAccessible(true);
        Map<String, String> hashes = (Map<String, String>) hashField.get(null);
        var approverField = bookClass.getDeclaredField("FIRST_APPROVER");
        approverField.setAccessible(true);
        Map<String, Integer> approvers = (Map<String, Integer>) approverField.get(null);
        check(hashes.get(tradeId) == null && approvers.get(tradeId) == null,
            "LOCKED_SNAPSHOT_HASH and FIRST_APPROVER remain unwritten on snapshot failure");

        dispatchFallback(db, alice, P12SocialService.OP_TRADE_CANCEL, new byte[0]);
      } finally {
        P12SocialService.onCharacterDisconnect(db, 1L);
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }
}
