// 【模块职责】定向回归验证 PENDING 被邀请人交易互斥、应答自排除、过期自愈与断线循环全量清理。
// 【上游入口与下游输出】独立运行，在隔离 SQLite 库上验证 TradeEscrowStore 与 TradeTransactionService。
// 【线程模型与不变量】覆盖核心互斥、正常接受与异常多会话拦截、空白目标名与过期自愈、脏数据全量清理，不碰真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整交易互斥或断线清理逻辑后运行本类与 PhaseDEconomyRegression。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels.TradeSession;

public final class TradePendingInviteeExclusivityRegression {
  private static int checks;

  private TradePendingInviteeExclusivityRegression() {}

  public static void main(String[] args) throws Exception {
    runAll();
    System.out.println("PASS TradePendingInviteeExclusivityRegression checks=" + checks);
  }

  public static void runAll() throws Exception {
    testPendingInviteeBlockedFromInitiatingNewTrade();
    testPendingInviteeCanAcceptOwnInviteAndRejectsDirtyMultiSession();
    testWhitespaceTargetNameAndExpiredPendingAutoRecovery();
    testDirtyDualSessionDisconnectCleanupAndNoActiveReturnsNull();
  }

  private static void testPendingInviteeBlockedFromInitiatingNewTrade() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-pending-excl-a-");
    try (Database db = new Database(dir.resolve("case-a.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.fixed(Instant.ofEpochSecond(1000L), ZoneOffset.UTC), 0L);

      TradeSession t1 = trade.beginTrade(1L, "Bob");
      check("PENDING".equals(t1.status()) && t1.partnerId() == 0L,
          "caseA: Alice initiated PENDING T1 targeting Bob");

      expectActiveTradeReject(() -> trade.beginTrade(2L, "Charlie"), 2L,
          "caseA: Bob beginTrade(Charlie) rejected while PENDING invitee");
      expectActiveTradeReject(() -> trade.beginOpenTrade(2L, 3L, "Charlie"), 2L,
          "caseA: Bob beginOpenTrade(Charlie) rejected while PENDING invitee");
      expectActiveTradeReject(() -> trade.beginOpenTrade(3L, 2L, "Bob"), 2L,
          "caseA: Charlie beginOpenTrade(Bob) rejected while Bob is PENDING invitee");

      long activePending = scalar(db, "SELECT count(*) FROM trade_sessions WHERE status='PENDING'");
      check(activePending == 1L, "caseA: active PENDING trade count remains 1");
    }
  }

  private static void testPendingInviteeCanAcceptOwnInviteAndRejectsDirtyMultiSession() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-pending-excl-b-");
    try (Database db = new Database(dir.resolve("case-b.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.fixed(Instant.ofEpochSecond(1000L), ZoneOffset.UTC), 0L);

      TradeSession t1 = trade.beginTrade(1L, "Bob");
      TradeSession opened = trade.answerTrade(2L, t1.tradeId(), true);
      check("OPEN".equals(opened.status()) && opened.partnerId() == 2L,
          "caseB: Bob accepted own PENDING T1 into OPEN with partner_id=2");

      // Dirty-data check: Bob has T1(OPEN) and a manually injected T2(PENDING) targeting Bob.
      exec(db,
          "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,"
              + "first_confirmer_id,version,created_at,updated_at) "
              + "VALUES('tr-dirty-b',3,0,'Bob','PENDING',0,0,1000,1000)");
      expectActiveTradeReject(() -> trade.answerTrade(2L, "tr-dirty-b", true), 2L,
          "caseB: Bob accepting T2 while holding another active session is rejected");

      TradeSession declined = trade.answerTrade(2L, "tr-dirty-b", false);
      check("ROLLED_BACK".equals(declined.status()),
          "caseB: Bob can still decline dirty T2 without being blocked");
    }
  }

  private static void testWhitespaceTargetNameAndExpiredPendingAutoRecovery() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-pending-excl-c-");
    try (Database db = new Database(dir.resolve("case-c.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      // Soft-deleted character with same name "Bob" must not interfere with active Bob (id=2).
      exec(db, "INSERT INTO game_character(id,name,gold,dia,level,delete_at) VALUES (99,'Bob',0,0,1,'2026-01-01')");

      var t0Clock = Clock.fixed(Instant.ofEpochSecond(1000L), ZoneOffset.UTC);
      var tradeAtT0 = new TradeTransactionService(db, t0Clock, 0L);

      // Inject PENDING invite with leading/trailing whitespace around target_name.
      exec(db,
          "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,"
              + "first_confirmer_id,version,created_at,updated_at) "
              + "VALUES('tr-ws-1',1,0,'  Bob  ','PENDING',0,0,1000,1000)");
      expectActiveTradeReject(() -> tradeAtT0.beginTrade(2L, "Charlie"), 2L,
          "caseC: whitespace target_name still blocks Bob beginTrade");
      expectActiveTradeReject(() -> tradeAtT0.beginOpenTrade(2L, 3L, "Charlie"), 2L,
          "caseC: whitespace target_name still blocks Bob beginOpenTrade");

      // Advance clock beyond pendingTtlSec (default 60s): beginTrade auto-expires T1 and succeeds.
      var expiredClock = Clock.fixed(Instant.ofEpochSecond(1000L + TradeTransactionService.pendingTtlSec() + 5L), ZoneOffset.UTC);
      var tradeAfterExpiry = new TradeTransactionService(db, expiredClock, 0L);
      TradeSession t2 = tradeAfterExpiry.beginTrade(2L, "Charlie");
      check("PENDING".equals(t2.status()) && t2.initiatorId() == 2L,
          "caseC: beginTrade auto-expired stale T1 and created T2");
      check("ROLLED_BACK".equals(queryString(db, "SELECT status FROM trade_sessions WHERE trade_id='tr-ws-1'")),
          "caseC: stale whitespace T1 rolled back");

      // Advance clock again beyond pendingTtlSec: beginOpenTrade also auto-expires stale PENDING T2.
      var expiredClock2 = Clock.fixed(
          Instant.ofEpochSecond(1000L + (TradeTransactionService.pendingTtlSec() + 5L) * 2L),
          ZoneOffset.UTC);
      var tradeAfterExpiry2 = new TradeTransactionService(db, expiredClock2, 0L);
      TradeSession t3 = tradeAfterExpiry2.beginOpenTrade(3L, 1L, "Alice");
      check("OPEN".equals(t3.status()) && t3.initiatorId() == 3L && t3.partnerId() == 1L,
          "caseC: beginOpenTrade auto-expired stale PENDING T2 targeting Charlie and opened T3");
      check("ROLLED_BACK".equals(queryString(db, "SELECT status FROM trade_sessions WHERE trade_id='" + t2.tradeId() + "'")),
          "caseC: stale T2 rolled back by beginOpenTrade");
    }
  }

  private static void testDirtyDualSessionDisconnectCleanupAndNoActiveReturnsNull() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-pending-excl-d-");
    try (Database db = new Database(dir.resolve("case-d.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.fixed(Instant.ofEpochSecond(1000L), ZoneOffset.UTC), 0L);

      check(trade.cancelActiveTradeForCharacter(2L) == null,
          "caseD: cancelActiveTradeForCharacter returns null when no active trade exists");

      // Manually inject dirty dual-session state:
      // T1: Alice -> " Bob " (PENDING, partner_id=0)
      // T2: Bob -> "Charlie" (PENDING, initiator_id=2)
      exec(db,
          "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,"
              + "first_confirmer_id,version,created_at,updated_at) "
              + "VALUES('tr-dirty-t1',1,0,' Bob ','PENDING',0,0,1000,1000),"
              + "('tr-dirty-t2',2,0,'Charlie','PENDING',0,0,1001,1001)");

      TradeSession firstCancelled = trade.cancelActiveTradeForCharacter(2L);
      check(firstCancelled != null && "ROLLED_BACK".equals(firstCancelled.status()),
          "caseD: cancelActiveTradeForCharacter returned first rolled-back session");
      check("ROLLED_BACK".equals(queryString(db, "SELECT status FROM trade_sessions WHERE trade_id='tr-dirty-t1'")),
          "caseD: dirty T1 (PENDING invitee with spaces) rolled back");
      check("ROLLED_BACK".equals(queryString(db, "SELECT status FROM trade_sessions WHERE trade_id='tr-dirty-t2'")),
          "caseD: dirty T2 (initiator) rolled back");
      check(scalar(db, "SELECT count(*) FROM trade_sessions WHERE status IN ('PENDING','OPEN','FIRST_CONFIRMED')") == 0L,
          "caseD: zero active sessions remain after disconnect cleanup");

      TradeSession aliceNext = trade.beginTrade(1L, "Charlie");
      check("PENDING".equals(aliceNext.status()) && aliceNext.initiatorId() == 1L,
          "caseD: Alice is unblocked and can immediately initiate trade with Charlie");
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectActiveTradeReject(
      ThrowingRunnable action, long expectedCharId, String label) throws Exception {
    try {
      action.run();
      throw new AssertionError("FAIL: expected IllegalArgumentException for " + label);
    } catch (IllegalArgumentException expected) {
      String msg = expected.getMessage() == null ? "" : expected.getMessage();
      check(msg.contains("Character already in active trade: " + expectedCharId),
          label + " (msg=" + msg + ")");
    }
  }

  private static void initSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES (1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60),(3,'Charlie',5000,1000,60)");
    }
    TradeTransactionService.installSchema(db);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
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
