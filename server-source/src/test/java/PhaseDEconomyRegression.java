// 【模块职责】回归验证 Phase D2 交易事务、跨服邮件附件与全品类拍卖行。
// 【上游入口与下游输出】使用临时 SQLite 库验证 TradeTransactionService、MailService/MailInboxSync 和 Phase9Auction。
// 【线程模型与不变量】覆盖并发结算、伪造 UID、满包回滚、崩溃恢复与手续费精确守恒；不碰真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增经济规则时同步补充对应负例与守恒断言。

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.economy.MailService;
import org.jfzr.economy.MailService.AttachmentSpec;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.game.GameContext;
import org.jfzr.game.MailInboxSync;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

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
      testTradeConcurrentAndCrashRecovery(db);
      testCrossPlayerMailAndFullBagRollback(db);
      testAuctionFullCategoriesAndAccounting(db);
      testAuctionExpiryViaMail(db);
    }
    testVanillaMailProtocolLoop();
    System.out.println("PASS PhaseDEconomyRegression checks=" + checks);
  }

  private static void standaloneTrade(Database db) throws Exception {
    org.jfzr.feature.TradeCurrencyOfferRegression.run(db);
    var service = new TradeTransactionService(db);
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
    service.firstConfirm(1L, tradeId);
    var result = service.secondConfirmAndSettle(2L, tradeId);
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
    check(Phase9Auction.calculateFee(Long.MAX_VALUE, 5000) == Long.MAX_VALUE / 2,
        "fee utility rounds down without overflowing before division");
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
    var svc = new TradeTransactionService(db);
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
    s = svc.firstConfirm(1L, tid);
    check("FIRST_CONFIRMED".equals(s.status()), "first confirm");
    expectFail(() -> svc.secondConfirmAndSettle(1L, tid), "same party double confirm rejected");
    var res = svc.secondConfirmAndSettle(2L, tid);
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

  private static void testTradeConcurrentAndCrashRecovery(Database db) throws Exception {
    var svc = new TradeTransactionService(db);
    var s = svc.beginOpenTrade(1L, 2L, "Bob");
    svc.putItem(1L, s.tradeId(), 3, 0, 3, 0L);
    svc.putCurrency(1L, s.tradeId(), "GOLD", 200L);
    svc.firstConfirm(1L, s.tradeId());
    var gate = new CountDownLatch(1);
    var wins = new AtomicInteger();
    var losses = new AtomicInteger();
    try (var pool = Executors.newFixedThreadPool(2)) {
      String tid = s.tradeId();
      var f1 = pool.submit(() -> raceSettle(svc, tid, gate, wins, losses));
      var f2 = pool.submit(() -> raceSettle(svc, tid, gate, wins, losses));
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
      TradeTransactionService svc, String tid, CountDownLatch gate, AtomicInteger wins, AtomicInteger losses) {
    try {
      gate.await();
      svc.secondConfirmAndSettle(2L, tid);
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
    check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == bobG0, "Bob gold unchanged after rollback");
    check(scalar(db, "SELECT dia FROM game_character WHERE id=2") == bobD0, "Bob dia unchanged after rollback");
    check(mail.getQuartz(2L) == 0L, "Bob quartz unchanged after rollback");
    exec(db, "DELETE FROM character_inventory WHERE character_id=2 AND item_serial=9031");
    var claimed = mail.claimDetailed(2L, mailId);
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
}
