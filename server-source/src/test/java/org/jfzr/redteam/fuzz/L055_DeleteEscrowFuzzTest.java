// 【模块职责】实弹验证 L055_DeleteEscrowGuard 的 10 类托管源阻断、TOCTOU 并发互斥、PENDING 邀请防劫持与正常软删幂等。
// 【上游入口与下游输出】独立 main 或由 CharacterCreateDeleteFuzzTest 汇总调用；使用临时隔离 SQLite 库，不触碰真实存档。
// 【线程模型与不变量】并发竞态测试通过 CountDownLatch 同步起跑，严格断言“已软删”与“存在活跃托管”永不同时成立。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增托管表或修改删角策略时，同步补充矩阵用例并复跑本测试。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.EscrowGuard;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.redteam.guards.L055_DeleteEscrowGuard;
import org.jfzr.redteam.guards.L055_DeleteEscrowGuard.DeleteGuardResult;
import org.jfzr.redteam.guards.L055_DeleteEscrowGuard.Status;

public final class L055_DeleteEscrowFuzzTest {
  private static int checks;

  private L055_DeleteEscrowFuzzTest() {}

  public static void main(String[] args) throws Exception {
    int passed = runAll();
    System.out.println("PASS L055_DeleteEscrowFuzzTest checks=" + passed);
  }

  public static int runAll() throws Exception {
    checks = 0;
    Path dir = Files.createTempDirectory("jfzr-l055-fuzz-");
    Path dbPath = dir.resolve("l055_test.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      initFullSchema(db);
      testBaselineVulnerabilityControl(db);
      testAllTenEscrowSourcesBlocked(db);
      testCheckPurgeEligible(db);
      testToctouConcurrentRace(db);
      testPendingInviteHijackProtection(db);
      testNormalSoftDeleteAndIdempotency(db);
    } finally {
      deleteTreeQuietly(dir);
    }
    return checks;
  }

  private static void testBaselineVulnerabilityControl(Database db) throws Exception {
    long acctId = ensureAccount(db, "base_login");
    long partnerAcctId = ensureAccount(db, "base_partner");
    long victimId = createChar(db, acctId, 0, "BaseVictim", 10000L, 500L);
    long partnerId = createChar(db, partnerAcctId, 0, "BasePartner", 10000L, 500L);
    insertInventoryItem(db, victimId, 9001, 0, 90001L);

    Phase9Auction.listItem(db, victimId, 0, 0, 1, 5000L, 100L, 1, 10_000L);
    new P12WaveStateDao(db).insertCashExchangeOrder((int) victimId, 500L, 10.0f, "LISTED");
    new TradeTransactionService(db, Clock.systemUTC(), 0L).beginOpenTrade(victimId, partnerId, "BasePartner");
    new MailService(db).sendMail(partnerId, "BaseVictim", "Asset", "gold", 100L, 0L, 0L, List.of());

    try (Connection conn = db.open()) {
      List<String> sources = EscrowGuard.listActiveEscrowSources(conn, victimId);
      check(EscrowGuard.hasActiveEscrow(conn, victimId), "baseline victim has active escrow");
      check(sources.contains("auction_listings")
          && sources.contains("p12_cash_exchange_order")
          && sources.contains("trade_sessions")
          && sources.contains("track2_mail"),
          "baseline EscrowGuard detects all 4 active sources: " + sources);
    }
    CharacterDao dao = new CharacterDao(db);
    boolean legacyDeleted = dao.markDeleted("base_login", "BaseVictim");
    check(legacyDeleted, "baseline control: legacy CharacterDao.markDeleted allows force-delete");
    check(readDeleteAt(db, victimId) != null, "baseline control: delete_at written despite escrow");
  }

  private static void testAllTenEscrowSourcesBlocked(Database db) throws Exception {
    long acctId = ensureAccount(db, "matrix_login");
    long peerAcctId = ensureAccount(db, "matrix_peer");
    long charId = createChar(db, acctId, 0, "MatrixHero", 20000L, 1000L);
    long peerId = createChar(db, peerAcctId, 0, "MatrixPeer", 20000L, 1000L);
    LocalDateTime now = LocalDateTime.of(2026, 12, 30, 12, 0, 0);

    // 1. auction_listings
    insertInventoryItem(db, charId, 1001, 0, 100001L);
    var listing = Phase9Auction.listItem(db, charId, 0, 0, 1, 5000L, 100L, 1, 20_000L);
    assertBlockedBySource(db, "matrix_login", "MatrixHero", charId, now, "auction_listings");
    Phase9Auction.cancelListing(db, charId, listing.listingId(), 20_010L);

    // 2. auction_bids
    insertInventoryItem(db, peerId, 1002, 0, 100002L);
    var peerListing = Phase9Auction.listItem(db, peerId, 0, 0, 1, 5000L, 100L, 1, 20_020L);
    Phase9Auction.placeBid(db, charId, peerListing.listingId(), 300L, 20_030L);
    assertBlockedBySource(db, "matrix_login", "MatrixHero", charId, now, "auction_bids");
    exec(db, "UPDATE auction_bids SET status='REFUNDED' WHERE bidder_id=" + charId);
    exec(db, "UPDATE auction_listings SET status='CANCELLED' WHERE listing_id=" + peerListing.listingId());

    // 3. economy_auction_escrow
    exec(db, "INSERT INTO economy_auction_escrow(oid,seller,item_uid,item_id,qty,price,expires,"
        + "item_row_id,grade,durability,origin_uid,tab,origin_slot) "
        + "VALUES(7001," + charId + ",700001,'Equip_Blade_01',1,500,999999,10,'RARE',100.0,700001,0,0)");
    assertBlockedBySource(db, "matrix_login", "MatrixHero", charId, now, "economy_auction_escrow");
    exec(db, "DELETE FROM economy_auction_escrow WHERE oid=7001");

    // 4. p9_trades
    exec(db, "INSERT INTO p9_trades(owner,item,qty,price,expires) VALUES(" + charId + ",'Equip_Blade_01',1,500,999999)");
    assertBlockedBySource(db, "matrix_login", "MatrixHero", charId, now, "p9_trades");
    exec(db, "DELETE FROM p9_trades WHERE owner=" + charId);

    // 5. p12_cash_exchange_order
    long orderId = new P12WaveStateDao(db).insertCashExchangeOrder((int) charId, 500L, 10.0f, "LISTED");
    assertBlockedBySource(db, "matrix_login", "MatrixHero", charId, now, "p12_cash_exchange_order");
    exec(db, "UPDATE p12_cash_exchange_order SET status='CANCELLED' WHERE order_id=" + orderId);

    // 6. economy_cash_escrow
    exec(db, "INSERT INTO economy_cash_escrow(order_id,seller,gold,dia) VALUES(8001," + charId + ",500,50)");
    assertBlockedBySource(db, "matrix_login", "MatrixHero", charId, now, "economy_cash_escrow");
    exec(db, "DELETE FROM economy_cash_escrow WHERE order_id=8001");

    // 7. trade_sessions (initiator + PENDING invitee)
    var tradeSvc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
    var openTrade = tradeSvc.beginOpenTrade(charId, peerId, "MatrixPeer");
    assertBlockedBySource(db, "matrix_login", "MatrixHero", charId, now, "trade_sessions");
    tradeSvc.cancelTrade(charId, openTrade.tradeId());

    var pendingInvite = tradeSvc.beginTrade(peerId, "MatrixHero");
    assertBlockedBySource(db, "matrix_login", "MatrixHero", charId, now, "trade_sessions");
    tradeSvc.cancelTrade(peerId, pendingInvite.tradeId());

    // 8. trade_escrow_items
    exec(db, "INSERT INTO trade_escrow_items(trade_id,owner_id,item_uid,origin_uid,item_id,"
        + "item_row_id,grade,durability,stack_count,enhance_level,tab,origin_slot,state) "
        + "VALUES('" + pendingInvite.tradeId() + "'," + charId
        + ",880001,880001,'Equip_Blade_01',10,'RARE',95.0,1,0,0,0,'HELD')");
    assertBlockedBySource(db, "matrix_login", "MatrixHero", charId, now, "trade_escrow_items");
    exec(db, "UPDATE trade_escrow_items SET state='RETURNED' WHERE owner_id=" + charId);

    // 9. trade_escrow_currency
    exec(db, "INSERT INTO trade_escrow_currency(trade_id,owner_id,asset,amount,state) "
        + "VALUES('" + pendingInvite.tradeId() + "'," + charId + ",'GOLD',300,'HELD')");
    assertBlockedBySource(db, "matrix_login", "MatrixHero", charId, now, "trade_escrow_currency");
    exec(db, "UPDATE trade_escrow_currency SET state='RETURNED' WHERE owner_id=" + charId);

    // 10. track2_mail (gold, mail_currency_meta dia, and mail_attachments HELD)
    var mailSvc = new MailService(db);
    var goldMail = mailSvc.sendMail(peerId, "MatrixHero", "GoldMail", "body", 100L, 0L, 0L, List.of());
    assertBlockedBySource(db, "matrix_login", "MatrixHero", charId, now, "track2_mail");
    mailSvc.claimDetailed(charId, goldMail.mailId());

    var diaMail = mailSvc.sendMail(peerId, "MatrixHero", "DiaMail", "body", 0L, 50L, 0L, List.of());
    assertBlockedBySource(db, "matrix_login", "MatrixHero", charId, now, "track2_mail");
    mailSvc.claimDetailed(charId, diaMail.mailId());

    insertInventoryItem(db, peerId, 1003, 1, 100003L);
    var itemMail = mailSvc.sendMail(
        peerId, "MatrixHero", "ItemMail", "body", 0L, 0L, 0L, List.of(new MailService.AttachmentSpec(0, 1, 1)));
    assertBlockedBySource(db, "matrix_login", "MatrixHero", charId, now, "track2_mail");
    mailSvc.claimDetailed(charId, itemMail.mailId());
  }

  private static void assertBlockedBySource(
      Database db, String login, String name, long charId, LocalDateTime now, String expectedSource)
      throws Exception {
    DeleteGuardResult result = L055_DeleteEscrowGuard.markDeletedAtomically(db, login, name, now);
    check(result.status() == Status.BLOCKED_ESCROW
        && !result.allowed()
        && result.blockedByEscrow()
        && result.blockingSources().contains(expectedSource),
        "blocked by escrow source=" + expectedSource + " got=" + result);
    check(readDeleteAt(db, charId) == null,
        "delete_at remains NULL when blocked by " + expectedSource);
  }

  private static void testCheckPurgeEligible(Database db) throws Exception {
    long acctId = ensureAccount(db, "purge_login");
    long senderAcctId = ensureAccount(db, "purge_sender");
    long charId = createChar(db, acctId, 0, "PurgeHero", 5000L, 100L);
    long senderId = createChar(db, senderAcctId, 0, "PurgeSender", 5000L, 100L);
    LocalDateTime t0 = LocalDateTime.of(2026, 12, 20, 10, 0, 0);

    DeleteGuardResult deleted = L055_DeleteEscrowGuard.markDeletedAtomically(db, "purge_login", "PurgeHero", t0);
    check(deleted.status() == Status.DELETED, "purge target soft-deleted cleanly");

    // Simulate unclaimed mail arriving during cooldown
    exec(db, "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted) "
        + "VALUES(" + charId + ",9901,'Refund','Auction refund',1700000000,250,'',0,0,0)");
    try (Connection conn = db.open()) {
      List<String> blocked = L055_DeleteEscrowGuard.checkPurgeEligible(conn, charId);
      check(blocked.contains("track2_mail"), "checkPurgeEligible blocks purge when unclaimed mail exists");
    }
    exec(db, "UPDATE track2_mail SET claimed=1 WHERE owner=" + charId + " AND milestone=9901");
    try (Connection conn = db.open()) {
      List<String> clear = L055_DeleteEscrowGuard.checkPurgeEligible(conn, charId);
      check(clear.isEmpty(), "checkPurgeEligible clears once mail is claimed");
    }
    check(senderId > 0L, "purge sender valid");
  }

  private static void testToctouConcurrentRace(Database db) throws Exception {
    long peerAcct = ensureAccount(db, "race_peer_acct");
    long peerId = createChar(db, peerAcct, 0, "RacePeer", 10000L, 500L);
    var tradeSvc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      for (int round = 0; round < 18; round++) {
        String login = "race_login_" + round;
        String name = "RaceHero_" + round;
        long acctId = ensureAccount(db, login);
        long charId = createChar(db, acctId, 0, name, 10000L, 500L);
        int mode = round % 3;
        runSingleRaceRound(db, pool, tradeSvc, login, name, charId, peerId, mode, round);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void runSingleRaceRound(
      Database db,
      ExecutorService pool,
      TradeTransactionService tradeSvc,
      String login,
      String name,
      long charId,
      long peerId,
      int mode,
      int round)
      throws Exception {
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    LocalDateTime now = LocalDateTime.of(2026, 12, 30, 14, 0, round);

    Future<DeleteGuardResult> deleteFuture = pool.submit(() -> {
      ready.countDown();
      start.await();
      return L055_DeleteEscrowGuard.markDeletedAtomically(db, login, name, now);
    });

    AtomicReference<Boolean> escrowCreated = new AtomicReference<>(Boolean.FALSE);
    Future<?> escrowFuture = pool.submit(() -> {
      ready.countDown();
      start.await();
      boolean created = tryCreateEscrowAtomically(db, tradeSvc, charId, peerId, mode, round);
      escrowCreated.set(created);
      return null;
    });

    ready.await();
    start.countDown();
    DeleteGuardResult deleteResult = deleteFuture.get();
    escrowFuture.get();

    String deleteAt = readDeleteAt(db, charId);
    boolean isSoftDeleted = deleteAt != null && !deleteAt.isBlank();
    boolean hasActiveEscrow;
    try (Connection conn = db.open()) {
      hasActiveEscrow = EscrowGuard.hasActiveEscrow(conn, charId);
    }
    check(!(isSoftDeleted && hasActiveEscrow),
        "TOCTOU invariant round=" + round + " mode=" + mode
            + " softDeleted=" + isSoftDeleted + " activeEscrow=" + hasActiveEscrow);
    check(deleteResult.allowed() || Boolean.TRUE.equals(escrowCreated.get()),
        "TOCTOU round=" + round + " made progress without deadlock");
    if (hasActiveEscrow && mode == 0) {
      var active = tradeSvc.getActiveTradeForCharacter(charId);
      if (active != null) {
        tradeSvc.cancelTrade(charId, active.tradeId());
      }
    }
  }

  private static boolean tryCreateEscrowAtomically(
      Database db,
      TradeTransactionService tradeSvc,
      long charId,
      long peerId,
      int mode,
      int round) {
    if (mode == 0) {
      try {
        tradeSvc.beginTrade(charId, "RacePeer");
        return true;
      } catch (Exception rejected) {
        return false;
      }
    }
    return tryInsertEscrowIfActive(db, charId, mode, round);
  }

  private static boolean tryInsertEscrowIfActive(Database db, long charId, int mode, int round) {
    for (int attempt = 1; attempt <= 25; attempt++) {
      try (Connection conn = db.open(); Statement tx = conn.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");
        try {
          if (!isActiveCharacter(conn, charId)) {
            tx.execute("ROLLBACK");
            return false;
          }
          if (mode == 1) {
            execOnConn(conn,
                "INSERT INTO auction_listings(seller_id,item_uid,origin_uid,item_id,item_row_id,"
                    + "category,grade,durability,item_level,stack_count,enhance_level,tab,origin_slot,"
                    + "buyout_price,start_bid,current_bid,current_bidder_id,fee_bps,created_at,expires_at,status) "
                    + "VALUES(" + charId + "," + (500000 + round) + "," + (500000 + round)
                    + ",'Equip_Blade_01',10,'010101','RARE',100.0,60,1,0,0,0,1000,100,0,0,500,1000,999999,'ACTIVE')");
          } else {
            execOnConn(conn,
                "INSERT INTO p12_cash_exchange_order(character_id,gold_amount,exchange_rate,status,updated_at) "
                    + "VALUES(" + charId + ",500,10.0,'LISTED',1000)");
          }
          tx.execute("COMMIT");
          return true;
        } catch (Exception | Error failure) {
          try {
            tx.execute("ROLLBACK");
          } catch (SQLException ignored) {
            failure.addSuppressed(ignored);
          }
          throw failure;
        }
      } catch (SQLException busy) {
        if (busy.getErrorCode() != 5 && busy.getErrorCode() != 6) {
          throw new IllegalStateException("Unexpected SQL error in race writer", busy);
        }
        sleepQuietly(15L);
      }
    }
    return false;
  }

  private static void testPendingInviteHijackProtection(Database db) throws Exception {
    long aliceAcct = ensureAccount(db, "hijack_alice");
    long bobAcct = ensureAccount(db, "hijack_bob");
    long attackerAcct = ensureAccount(db, "hijack_attacker");
    long aliceId = createChar(db, aliceAcct, 0, "HijackAlice", 10000L, 500L);
    long bobId = createChar(db, bobAcct, 0, "TargetBob", 10000L, 500L);
    var tradeSvc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
    var charDao = new CharacterDao(db);
    LocalDateTime now = LocalDateTime.of(2026, 12, 30, 15, 0, 0);

    // Part A: Proactive block at character select (characterId == -1, no online session)
    var pendingA = tradeSvc.beginTrade(aliceId, "TargetBob");
    DeleteGuardResult blocked = L055_DeleteEscrowGuard.markDeletedAtomically(db, "hijack_bob", "TargetBob", now);
    check(blocked.status() == Status.BLOCKED_ESCROW && blocked.blockingSources().contains("trade_sessions"),
        "PENDING invitee delete blocked proactively without online session");
    check(readDeleteAt(db, bobId) == null, "TargetBob delete_at stays NULL");
    var duplicate = charDao.create(attackerAcct, 0, "TargetBob", 1);
    check(duplicate == null, "attacker cannot register TargetBob while active");
    tradeSvc.cancelTrade(aliceId, pendingA.tradeId());

    // Part B: Soft-deleted character PENDING invite lookup & cleanup closes hijack window
    long victimAcct = ensureAccount(db, "hijack_victim");
    long victimId = createChar(db, victimAcct, 0, "VictimHijack", 10000L, 500L);
    var pendingB = tradeSvc.beginTrade(aliceId, "VictimHijack");
    check(charDao.markDeleted("hijack_victim", "VictimHijack"), "simulate legacy markDeleted setting delete_at");

    check(tradeSvc.getActiveTradeForCharacter(victimId) == null,
        "baseline bug confirmed: TradeTransactionService misses PENDING invite after delete_at set");
    try (Connection conn = db.open()) {
      Optional<String> found = L055_DeleteEscrowGuard.findPendingInviteIdIncludingSoftDeleted(conn, victimId);
      check(found.isPresent() && pendingB.tradeId().equals(found.get()),
          "findPendingInviteIdIncludingSoftDeleted locates PENDING invite after soft-delete");
    }

    // Idempotent guard call cleans residual PENDING invite without refreshing delete_at
    String beforeDeleteAt = readDeleteAt(db, victimId);
    DeleteGuardResult cleaned =
        L055_DeleteEscrowGuard.markDeletedAtomically(db, "hijack_victim", "VictimHijack", now);
    check(cleaned.status() == Status.ALREADY_PENDING && cleaned.allowed(),
        "idempotent guard call succeeds on already-pending character");
    check(beforeDeleteAt.equals(readDeleteAt(db, victimId)),
        "idempotent guard call does not refresh delete_at");

    // Attacker now registers same name during 72h grace period and tries to hijack via answerTrade
    var attackerChar = charDao.create(attackerAcct, 1, "VictimHijack", 1);
    check(attackerChar != null, "attacker registers same name during 72h grace period");
    expectFail(() -> tradeSvc.answerTrade(attackerChar.id(), pendingB.tradeId(), true),
        "attacker answerTrade fails because PENDING invite was rolled back");
  }

  private static void testNormalSoftDeleteAndIdempotency(Database db) throws Exception {
    long acctId = ensureAccount(db, "normal_login");
    long charId = createChar(db, acctId, 0, "CleanHero", 5000L, 100L);
    LocalDateTime t0 = LocalDateTime.of(2026, 12, 30, 16, 0, 0);

    DeleteGuardResult first = L055_DeleteEscrowGuard.markDeletedAtomically(db, "normal_login", "CleanHero", t0);
    LocalDateTime expectedDeadline = t0.plusHours(CharacterDao.DELETE_GRACE_HOURS);
    check(first.status() == Status.DELETED && first.allowed() && expectedDeadline.equals(first.deleteAt()),
        "clean character enters 72h grace period");
    check(expectedDeadline.toString().equals(readDeleteAt(db, charId)),
        "delete_at persisted accurately");

    DeleteGuardResult repeat =
        L055_DeleteEscrowGuard.markDeletedAtomically(db, "normal_login", "CleanHero", t0.plusHours(2));
    check(repeat.status() == Status.ALREADY_PENDING && repeat.allowed()
        && expectedDeadline.equals(repeat.deleteAt()),
        "repeat soft-delete is idempotent and does not refresh delete_at");
    check(expectedDeadline.toString().equals(readDeleteAt(db, charId)),
        "persisted delete_at unchanged after repeat call");

    DeleteGuardResult expired =
        L055_DeleteEscrowGuard.markDeletedAtomically(db, "normal_login", "CleanHero", t0.plusHours(73));
    check(expired.status() == Status.EXPIRED && !expired.allowed(),
        "expired character rejected with EXPIRED");

    DeleteGuardResult missing =
        L055_DeleteEscrowGuard.markDeletedAtomically(db, "normal_login", "NoSuchHero", t0);
    check(missing.status() == Status.NOT_FOUND && !missing.allowed(),
        "unknown character rejected with NOT_FOUND");
  }

  private static void initFullSchema(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES "
          + "(0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, "
          + "item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, "
          + "grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, "
          + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo ("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, "
          + "ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, "
          + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("INSERT OR IGNORE INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) "
          + "VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
      st.execute("CREATE TABLE IF NOT EXISTS p4_mail_delivery ("
          + "owner INTEGER NOT NULL, source_key TEXT NOT NULL, mail_id INTEGER NOT NULL UNIQUE, "
          + "PRIMARY KEY(owner,source_key))");
      st.execute("CREATE TABLE IF NOT EXISTS economy_auction_escrow ("
          + "oid INTEGER PRIMARY KEY, seller INTEGER NOT NULL, item_uid INTEGER NOT NULL UNIQUE, "
          + "item_id TEXT NOT NULL, qty INTEGER NOT NULL, price INTEGER NOT NULL, expires INTEGER NOT NULL, "
          + "item_row_id INTEGER NOT NULL, grade TEXT NOT NULL, durability REAL NOT NULL, "
          + "origin_uid INTEGER NOT NULL, tab INTEGER NOT NULL, origin_slot INTEGER NOT NULL) STRICT");
      st.execute("CREATE TABLE IF NOT EXISTS economy_cash_escrow ("
          + "order_id INTEGER PRIMARY KEY, seller INTEGER NOT NULL, gold INTEGER NOT NULL, dia INTEGER NOT NULL) STRICT");
      st.execute("CREATE TABLE IF NOT EXISTS p9_trades ("
          + "oid INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER, item TEXT, qty INTEGER, price INTEGER, expires INTEGER)");
      new P12WaveStateDao(db).ensureSchema(conn);
    }
    new TradeTransactionService(db, Clock.systemUTC(), 0L).getActiveTradeForCharacter(1L);
    new MailService(db).list(1L);
  }

  private static long ensureAccount(Database db, String login) {
    return new AccountDao(db).findOrCreate(login, "pass123").id();
  }

  private static long createChar(
      Database db, long accountId, int slot, String name, long gold, long dia) throws Exception {
    var created = new CharacterDao(db).create(accountId, slot, name, 1);
    check(created != null, "created character " + name);
    exec(db, "UPDATE game_character SET gold=" + gold + ", dia=" + dia + " WHERE id=" + created.id());
    return created.id();
  }

  private static void insertInventoryItem(
      Database db, long charId, int slotKey, int slotIndex, long serial) throws Exception {
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) "
        + "VALUES(" + charId + "," + slotKey + "," + slotIndex + "," + serial
        + ",0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,5)");
  }

  private static boolean isActiveCharacter(Connection conn, long charId) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(
        "SELECT 1 FROM game_character WHERE id=? AND (delete_at IS NULL OR trim(delete_at)='')")) {
      stmt.setLong(1, charId);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String readDeleteAt(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement("SELECT delete_at FROM game_character WHERE id=?")) {
      stmt.setLong(1, charId);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void execOnConn(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
    checks++;
  }

  private static void expectFail(ThrowingRunnable action, String label) {
    try {
      action.run();
    } catch (Exception expected) {
      checks++;
      return;
    }
    throw new AssertionError("EXPECTED FAILURE: " + label);
  }

  private static void sleepQuietly(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void deleteTreeQuietly(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // temp directory best-effort cleanup
        }
      });
    } catch (Exception ignored) {
      // temp directory best-effort cleanup
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
