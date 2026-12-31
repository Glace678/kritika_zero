// 【模块职责】自动化复现中段 SQLITE_IOERR 吞错孤儿资产缺陷并验证 L093_RecoveryAndExpiryGuard 守卫检出与重试归零。
// 【上游入口与下游输出】独立运行 main 入口，在隔离 SQLite 夹具上覆盖 ReproD1、ReproD2、冷启动、批次追踪与断线清理。
// 【线程模型与不变量】所有测试均使用临时目录 SQLite 文件，不触碰真实存档；验证失败必显式报错且解除故障后 100% 归还资产。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L093_RecoveryAndExpiryGuard 后编译并运行本类确认所有断言通过。

package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels.RecoveryReport;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Auction.ExpiryReport;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.redteam.guards.L093_RecoveryAndExpiryGuard;
import org.jfzr.redteam.guards.L093_RecoveryAndExpiryGuard.AuditedExpiryResult;
import org.jfzr.redteam.guards.L093_RecoveryAndExpiryGuard.AuditedRecoveryResult;
import org.jfzr.redteam.guards.L093_RecoveryAndExpiryGuard.BatchExecutionResult;
import org.jfzr.redteam.guards.L093_RecoveryAndExpiryGuard.DisconnectCleanupResult;

public final class L093_ChaosMidTxCrashRecoveryTest_PR1425 {
  private static final long BASE_SEC = 1_800_000_000L;
  private static int checks;

  private L093_ChaosMidTxCrashRecoveryTest_PR1425() {}

  public static void main(String[] args) throws Exception {
    runReproD1TradeRecoveryGuard();
    runReproD2AuctionExpiryGuard();
    runColdStartNoFalsePositives();
    runBatchFailureTrackingIsolation();
    runDisconnectCancelTracking();
    System.out.println("PASS L093_ChaosMidTxCrashRecoveryTest checks=" + checks);
  }

  private static void runReproD1TradeRecoveryGuard() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l093-repro-d1-");
    try (Database db = openFixture(dir, "repro_d1.db")) {
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      seedEquip(db, 1L, 0, 9101L);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, session.tradeId(), 0, 0, 1, 9101L);

      exec(db,
          "CREATE TRIGGER tr_l093_d1_ioerr BEFORE UPDATE ON trade_sessions "
              + "WHEN OLD.trade_id='" + session.tradeId() + "' "
              + "BEGIN SELECT RAISE(ABORT, 'SQLITE_IOERR: simulated mid-tx disk I/O error'); END");

      // 1. Baseline: legacy recoverPendingEscrows swallows SQLITE_IOERR and returns all-zero report.
      Exception baselineEx = null;
      RecoveryReport baselineReport = null;
      try {
        baselineReport = TradeTransactionService.recoverPendingEscrows(db);
      } catch (Exception ex) {
        baselineEx = ex;
      }
      check(baselineEx == null, "ReproD1 baseline must reproduce ex=null swallow");
      check(new RecoveryReport(0, 0, 0L, 0L).equals(baselineReport),
          "ReproD1 baseline must reproduce all-zero report, got=" + baselineReport);
      check("OPEN".equals(queryString(db,
              "SELECT status FROM trade_sessions WHERE trade_id='" + session.tradeId() + "'")),
          "ReproD1 baseline leaves trade_sessions status=OPEN");
      check(scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE state='HELD'") == 1L,
          "ReproD1 baseline leaves 1 HELD item");

      // 2. Guard audited mode detects remaining orphan session and HELD item with failedCount > 0.
      AuditedRecoveryResult audited = L093_RecoveryAndExpiryGuard.recoverPendingEscrowsAudited(db);
      check(!audited.isClean() && audited.hasOrphans(), "ReproD1 guard audited must flag orphans");
      check(audited.remainingOrphanSessions() == 1L,
          "ReproD1 guard must detect remainingOrphanSessions=1, got=" + audited.remainingOrphanSessions());
      check(audited.remainingHeldItems() == 1L,
          "ReproD1 guard must detect remainingHeldItems=1, got=" + audited.remainingHeldItems());
      check(audited.failedCount() > 0, "ReproD1 guard must report failedCount > 0");

      // 3. Guard strict mode must throw IllegalStateException instead of silent success.
      IllegalStateException strictFailure = null;
      try {
        L093_RecoveryAndExpiryGuard.recoverPendingEscrowsStrict(db);
      } catch (IllegalStateException ex) {
        strictFailure = ex;
      }
      check(strictFailure != null, "ReproD1 strict guard must throw IllegalStateException on orphan");

      // 4. Remove injected I/O fault and retry via strict guard -> 100% asset return, 0 orphans.
      exec(db, "DROP TRIGGER tr_l093_d1_ioerr");
      AuditedRecoveryResult recovered = L093_RecoveryAndExpiryGuard.recoverPendingEscrowsStrict(db);
      check(recovered.isClean(), "ReproD1 retry after fault cleared must be clean");
      check(recovered.report().sessionsRolledBack() == 1 && recovered.report().itemsReturned() == 1,
          "ReproD1 retry must roll back 1 session and return 1 item: " + recovered.report());
      check(recovered.remainingOrphanSessions() == 0L && recovered.remainingHeldItems() == 0L,
          "ReproD1 retry must leave 0 orphans");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_serial=9101") == 1L,
          "ReproD1 item 9101 must be restored to Alice inventory");

      // 5. Idempotent healthy call has 0 failures and no false positives.
      AuditedRecoveryResult cleanReplay = L093_RecoveryAndExpiryGuard.recoverPendingEscrowsStrict(db);
      check(cleanReplay.isClean() && cleanReplay.failedCount() == 0,
          "ReproD1 clean replay must report 0 failures");
    }
  }

  private static void runReproD2AuctionExpiryGuard() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l093-repro-d2-");
    try (Database db = openFixture(dir, "repro_d2.db")) {
      seedEquip(db, 1L, 0, 9201L);
      var listing = Phase9Auction.listItem(db, 1L, 0, 0, 1, 1000L, 0L, 1, BASE_SEC);
      long expiredNow = listing.expiresAt() + 10L;

      exec(db,
          "CREATE TRIGGER tr_l093_d2_ioerr BEFORE UPDATE ON auction_listings "
              + "WHEN OLD.listing_id=" + listing.listingId() + " "
              + "BEGIN SELECT RAISE(ABORT, 'SQLITE_IOERR: simulated auction expiry disk I/O error'); END");

      // 1. Baseline: legacy settleExpiredListings swallows SQLITE_IOERR and returns all-zero report.
      Exception baselineEx = null;
      ExpiryReport baselineReport = null;
      try {
        baselineReport = Phase9Auction.settleExpiredListings(db, expiredNow);
      } catch (Exception ex) {
        baselineEx = ex;
      }
      check(baselineEx == null, "ReproD2 baseline must reproduce ex=null swallow");
      check(new ExpiryReport(0, 0, 0L).equals(baselineReport),
          "ReproD2 baseline must reproduce all-zero ExpiryReport, got=" + baselineReport);
      check("ACTIVE".equals(queryString(db,
              "SELECT status FROM auction_listings WHERE listing_id=" + listing.listingId())),
          "ReproD2 baseline leaves expired listing ACTIVE");

      // 2. Guard audited mode detects remaining expired ACTIVE listing with failedCount > 0.
      AuditedExpiryResult audited =
          L093_RecoveryAndExpiryGuard.settleExpiredListingsAudited(db, expiredNow);
      check(!audited.isClean() && audited.hasOrphans(), "ReproD2 guard audited must flag orphans");
      check(audited.remainingExpiredListings() == 1L,
          "ReproD2 guard must detect remainingExpiredListings=1, got=" + audited.remainingExpiredListings());
      check(audited.failedCount() > 0, "ReproD2 guard must report failedCount > 0");

      // 3. Guard strict mode must throw IllegalStateException.
      IllegalStateException strictFailure = null;
      try {
        L093_RecoveryAndExpiryGuard.settleExpiredListingsStrict(db, expiredNow);
      } catch (IllegalStateException ex) {
        strictFailure = ex;
      }
      check(strictFailure != null, "ReproD2 strict guard must throw IllegalStateException on orphan");

      // 4. Remove injected I/O fault and retry via strict guard -> listing returned, 0 orphans.
      exec(db, "DROP TRIGGER tr_l093_d2_ioerr");
      AuditedExpiryResult settled =
          L093_RecoveryAndExpiryGuard.settleExpiredListingsStrict(db, expiredNow);
      check(settled.isClean(), "ReproD2 retry after fault cleared must be clean");
      check(settled.report().expiredReturned() == 1,
          "ReproD2 retry must return 1 expired listing: " + settled.report());
      check(settled.remainingExpiredListings() == 0L,
          "ReproD2 retry must leave 0 expired ACTIVE listings");
      check("EXPIRED".equals(queryString(db,
              "SELECT status FROM auction_listings WHERE listing_id=" + listing.listingId())),
          "ReproD2 listing status must transition to EXPIRED");
      check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=1") == 1L,
          "ReproD2 seller must receive return mail");

      // 5. Healthy replay produces 0 failures and no false positives.
      AuditedExpiryResult cleanReplay =
          L093_RecoveryAndExpiryGuard.settleExpiredListingsStrict(db, expiredNow);
      check(cleanReplay.isClean() && cleanReplay.failedCount() == 0,
          "ReproD2 clean replay must report 0 failures");
    }
  }

  private static void runColdStartNoFalsePositives() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l093-cold-start-");
    try (Database db = new Database(dir.resolve("empty.db").toString(), SoloBalance.VANILLA)) {
      AuditedRecoveryResult tradeAudit =
          L093_RecoveryAndExpiryGuard.inspectTradeRecoveryOrphans(db, new RecoveryReport(0, 0, 0L, 0L));
      check(tradeAudit.isClean() && tradeAudit.failedCount() == 0,
          "Cold-start trade orphan inspection must return clean 0 when tables do not exist");

      AuditedExpiryResult auctionAudit =
          L093_RecoveryAndExpiryGuard.inspectExpiredAuctionOrphans(db, BASE_SEC, new ExpiryReport(0, 0, 0L));
      check(auctionAudit.isClean() && auctionAudit.failedCount() == 0,
          "Cold-start auction orphan inspection must return clean 0 when tables do not exist");
    }
  }

  private static void runBatchFailureTrackingIsolation() {
    BatchExecutionResult<String> result = L093_RecoveryAndExpiryGuard.runBatchWithFailureTracking(
        "test-batch",
        List.of("ok-1", "fail-ioerr", "ok-2"),
        key -> {
          if ("fail-ioerr".equals(key)) {
            throw new SQLException("SQLITE_IOERR simulated failure");
          }
          return "done:" + key;
        });
    check(result.attemptedCount() == 3, "Batch must attempt all 3 items despite mid-batch failure");
    check(result.succeededCount() == 2, "Batch must allow 2 healthy siblings to succeed");
    check(result.failedCount() == 1 && result.hasFailures(), "Batch must track 1 failure");
    check(result.failures().size() == 1 && "fail-ioerr".equals(result.failures().getFirst().key()),
        "Batch must record failing key");

    IllegalStateException escalated = null;
    try {
      result.throwIfFailed("test-batch");
    } catch (IllegalStateException ex) {
      escalated = ex;
    }
    check(escalated != null && escalated.getCause() instanceof SQLException,
        "throwIfFailed must escalate with root SQLException cause");
  }

  private static void runDisconnectCancelTracking() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l093-disconnect-");
    try (Database db = openFixture(dir, "disconnect.db")) {
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      seedEquip(db, 1L, 0, 9301L);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, session.tradeId(), 0, 0, 1, 9301L);

      exec(db,
          "CREATE TRIGGER tr_l093_disc_ioerr BEFORE UPDATE ON trade_sessions "
              + "WHEN OLD.trade_id='" + session.tradeId() + "' "
              + "BEGIN SELECT RAISE(ABORT, 'SQLITE_IOERR: disconnect cancel I/O fault'); END");

      DisconnectCleanupResult tracked =
          L093_RecoveryAndExpiryGuard.cancelActiveTradeOnDisconnectTracked(db, 1L);
      check(tracked.failed() && tracked.failure() != null,
          "Disconnect guard must record failure context instead of swallowing");
      check("char:1".equals(tracked.failure().key()),
          "Disconnect failure key must identify character 1");

      exec(db, "DROP TRIGGER tr_l093_disc_ioerr");
      var cancelled = L093_RecoveryAndExpiryGuard.cancelActiveTradeOnDisconnectStrict(db, 1L);
      check(cancelled != null && "ROLLED_BACK".equals(cancelled.status()),
          "Disconnect strict retry must roll back trade after fault clears");
    }
  }

  private static Database openFixture(Path dir, String name) throws Exception {
    Database db = new Database(dir.resolve(name).toString(), SoloBalance.VANILLA);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, "
          + "dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES "
          + "(0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, "
          + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, "
          + "durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, "
          + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, "
          + "InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, "
          + "Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, "
          + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, "
          + "milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, "
          + "sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, "
          + "quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, "
          + "claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, "
          + "UNIQUE(owner,milestone))");
      st.execute("CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, "
          + "mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES "
          + "(1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,"
          + "Grade,MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
      MailService.ensureSchema(conn);
    }
    TradeTransactionService.installSchema(db);
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    return db;
  }

  private static void seedEquip(Database db, long ownerId, int slot, long uid) throws Exception {
    exec(db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) "
            + "VALUES(" + ownerId + "," + (400 + slot) + "," + slot + "," + uid
            + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0)");
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
    checks++;
  }
}
