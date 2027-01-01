/* 【模块职责】验证交易托管簿重启孤儿回收、超时 TTL 清理、自动自愈及提交异常 ROLLED_BACK 回写闭环。
 * 【上游入口与下游输出】独立 main 入口；使用隔离临时 SQLite 库验证 p12_trade_escrow 与永久坐骑收藏放行条件。
 * 【线程模型与不变量】每次用例后清理内存注册表与临时目录；终态行（COMMITTED/ROLLED_BACK）绝不被改写。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 TradeEscrowBook 或 TradeSettlements 后编译并运行本回归测试。
 */

package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.TradeEscrowBook;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L145TradeEscrowRecoveryTest {
  private static final String VEHICLE_ACTIVE_TRADE_SQL =
      "SELECT count(*) FROM p12_trade_escrow "
          + "WHERE state IN ('OPEN','LOCKED') AND (initiator_id=? OR partner_id=?)";

  private L145TradeEscrowRecoveryTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l145-trade-escrow-recovery-");
    try {
      verifyRestartOrphanRecoveryAndIdempotency(root.resolve("restart-orphans.db"));
      verifyActiveTradePreservedDuringRecovery(root.resolve("active-preserved.db"));
      verifyExpireStaleTradesByTtl(root.resolve("ttl-expiry.db"));
      verifyAutoRecoveryOnFirstTouchAndTradeActions(root.resolve("auto-heal.db"));
      verifyCommitRuntimeExceptionPersistsRolledBack(root.resolve("commit-exception.db"));
      verifyConcurrentCommitVsOrphanRecoveryStress(root.resolve("concurrent-commit-recovery.db"));
      verifyConcurrentTradeBeginCasStress(root.resolve("concurrent-begin-cas.db"));
      verifyLazyStaleTradeExpiryOnTradeBegin(root.resolve("lazy-stale-expiry.db"));
      System.out.println("L145TradeEscrowRecoveryTest passed");
    } finally {
      clearTradeEscrowBookMemory();
      deleteTree(root);
    }
  }

  private static void verifyRestartOrphanRecoveryAndIdempotency(Path dbFile) throws Exception {
    clearTradeEscrowBookMemory();
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      dao.upsertTradeEscrow("tr-pending-1", 101, 201, 100L, 0L, 0L, 0L, "", "", "PENDING");
      dao.upsertTradeEscrow("tr-open-1", 101, 201, 200L, 50L, 0L, 0L, "", "", "OPEN");
      dao.upsertTradeEscrow("tr-escrow-1", 102, 202, 300L, 60L, 0L, 0L, "", "", "ESCROW");
      dao.upsertTradeEscrow("tr-locked-1", 103, 203, 400L, 70L, 0L, 0L, "", "", "LOCKED");
      dao.upsertTradeEscrow("tr-committed-1", 101, 201, 500L, 80L, 0L, 0L, "", "", "COMMITTED");
      dao.upsertTradeEscrow("tr-rolledback-1", 102, 202, 600L, 90L, 0L, 0L, "", "", "ROLLED_BACK");

      long committedTs = 1_600_000_000_111L;
      long rolledBackTs = 1_600_000_000_222L;
      exec(db, "UPDATE p12_trade_escrow SET updated_at=" + committedTs
          + " WHERE trade_id='tr-committed-1'");
      exec(db, "UPDATE p12_trade_escrow SET updated_at=" + rolledBackTs
          + " WHERE trade_id='tr-rolledback-1'");

      // Simulate JVM crash/restart: in-memory TradeEscrowBook is empty.
      clearTradeEscrowBookMemory();
      check(countBlockingTrades(db, 101) == 1L, "OPEN orphan blocks PermanentVehicleCollection");
      check(countBlockingTrades(db, 103) == 1L, "LOCKED orphan blocks PermanentVehicleCollection");
      check(countBlockingTrades(db, 203) == 1L, "partner LOCKED orphan blocks PermanentVehicleCollection");

      int recovered = TradeEscrowBook.recoverOrphanedEscrows(dao);
      check(recovered == 4, "expected 4 recovered orphan rows, got " + recovered);
      check("ROLLED_BACK".equals(dao.loadTradeEscrowState("tr-pending-1")), "PENDING -> ROLLED_BACK");
      check("ROLLED_BACK".equals(dao.loadTradeEscrowState("tr-open-1")), "OPEN -> ROLLED_BACK");
      check("ROLLED_BACK".equals(dao.loadTradeEscrowState("tr-escrow-1")), "ESCROW -> ROLLED_BACK");
      check("ROLLED_BACK".equals(dao.loadTradeEscrowState("tr-locked-1")), "LOCKED -> ROLLED_BACK");
      check("COMMITTED".equals(dao.loadTradeEscrowState("tr-committed-1")), "COMMITTED untouched");
      check("ROLLED_BACK".equals(dao.loadTradeEscrowState("tr-rolledback-1")), "ROLLED_BACK untouched");
      check(queryUpdatedAt(db, "tr-committed-1") == committedTs, "COMMITTED updated_at unchanged");
      check(queryUpdatedAt(db, "tr-rolledback-1") == rolledBackTs, "ROLLED_BACK updated_at unchanged");

      check(countBlockingTrades(db, 101) == 0L, "initiator 101 unblocked for vehicle collection");
      check(countBlockingTrades(db, 201) == 0L, "partner 201 unblocked for vehicle collection");
      check(countBlockingTrades(db, 103) == 0L, "initiator 103 unblocked for vehicle collection");
      check(countBlockingTrades(db, 203) == 0L, "partner 203 unblocked for vehicle collection");

      // Strict idempotency on repeated invocation.
      int secondRun = TradeEscrowBook.recoverOrphanedEscrows(dao);
      check(secondRun == 0, "second recovery must be strictly idempotent, got " + secondRun);
    }
  }

  private static void verifyActiveTradePreservedDuringRecovery(Path dbFile) throws Exception {
    clearTradeEscrowBookMemory();
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session alice = newSession(11, "Alice");
      Session bob = newSession(12, "Bob");

      sendTrade(dao, alice, P12SocialService.OP_TRADE_BEGIN, beginBody("Bob"));
      sendTrade(dao, bob, P12SocialService.OP_TRADE_ANSWER, answerBody(0));
      var active = P12SocialService.currentTrade(11);
      check(active != null && "OPEN".equals(active.status()), "active trade is OPEN in memory");

      dao.upsertTradeEscrow("tr-orphan-side", 55, 66, 10L, 10L, 0L, 0L, "", "", "LOCKED");
      int recovered = TradeEscrowBook.recoverOrphanedEscrows(dao);
      check(recovered == 1, "only orphan row recovered, got " + recovered);
      check("ROLLED_BACK".equals(dao.loadTradeEscrowState("tr-orphan-side")), "orphan rolled back");
      check("OPEN".equals(dao.loadTradeEscrowState(active.tradeId())), "active DB row preserved");
      check(P12SocialService.currentTrade(11) != null, "active memory trade preserved");
    }
  }

  private static void verifyExpireStaleTradesByTtl(Path dbFile) throws Exception {
    clearTradeEscrowBookMemory();
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session alice = newSession(21, "Alice21");
      Session bob = newSession(22, "Bob22");
      Session carol = newSession(23, "Carol23");
      Session dave = newSession(24, "Dave24");

      sendTrade(dao, alice, P12SocialService.OP_TRADE_BEGIN, beginBody("Bob22"));
      sendTrade(dao, bob, P12SocialService.OP_TRADE_ANSWER, answerBody(0));
      String staleId = P12SocialService.currentTrade(21).tradeId();

      sendTrade(dao, carol, P12SocialService.OP_TRADE_BEGIN, beginBody("Dave24"));
      sendTrade(dao, dave, P12SocialService.OP_TRADE_ANSWER, answerBody(0));
      String freshId = P12SocialService.currentTrade(23).tradeId();

      dao.upsertTradeEscrow("tr-old-committed", 21, 22, 10L, 10L, 0L, 0L, "", "", "COMMITTED");

      long nowMs = 1_800_000_000_000L;
      long ttlMs = 60_000L;
      exec(db, "UPDATE p12_trade_escrow SET updated_at=" + (nowMs - 120_000L)
          + " WHERE trade_id='" + staleId + "'");
      exec(db, "UPDATE p12_trade_escrow SET updated_at=" + (nowMs - 5_000L)
          + " WHERE trade_id='" + freshId + "'");
      exec(db, "UPDATE p12_trade_escrow SET updated_at=" + (nowMs - 300_000L)
          + " WHERE trade_id='tr-old-committed'");

      int expired = TradeEscrowBook.expireStaleTrades(dao, nowMs, ttlMs);
      check(expired == 1, "expected 1 expired trade, got " + expired);
      check("ROLLED_BACK".equals(dao.loadTradeEscrowState(staleId)), "stale trade rolled back in DB");
      check(P12SocialService.currentTrade(21) == null, "stale initiator purged from memory");
      check(P12SocialService.currentTrade(22) == null, "stale partner purged from memory");
      check("OPEN".equals(dao.loadTradeEscrowState(freshId)), "fresh trade untouched in DB");
      check(P12SocialService.currentTrade(23) != null, "fresh trade untouched in memory");
      check("COMMITTED".equals(dao.loadTradeEscrowState("tr-old-committed")),
          "old COMMITTED trade untouched");
      check(queryUpdatedAt(db, "tr-old-committed") == nowMs - 300_000L,
          "old COMMITTED updated_at untouched");
      check(TradeEscrowBook.expireStaleTrades(dao, nowMs, ttlMs) == 0,
          "second expireStaleTrades call must be idempotent");
    }
  }

  private static void verifyAutoRecoveryOnFirstTouchAndTradeActions(Path dbFile) throws Exception {
    clearTradeEscrowBookMemory();
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      P12WaveStateDao seedDao = new P12WaveStateDao(db);
      seedDao.upsertTradeEscrow("tr-boot-orphan", 31, 32, 100L, 0L, 0L, 0L, "", "", "LOCKED");
      clearTradeEscrowBookMemory();

      // Fresh DAO instance simulates server startup; first touch via OP_TRADE_BEGIN auto-heals.
      P12WaveStateDao freshDao = new P12WaveStateDao(db);
      Session alice = newSession(31, "Alice31");
      sendTrade(freshDao, alice, P12SocialService.OP_TRADE_BEGIN, beginBody("Bob32"));
      check("ROLLED_BACK".equals(freshDao.loadTradeEscrowState("tr-boot-orphan")),
          "first-touch DAO must auto-recover boot orphan");
      check(P12SocialService.currentTrade(31) != null, "new trade created after auto-recovery");

      // Cancel active trade, then inject a post-startup orphan for char 31 on the SAME DAO.
      sendTrade(freshDao, alice, P12SocialService.OP_TRADE_CANCEL, new byte[0]);
      freshDao.upsertTradeEscrow("tr-cancel-orphan", 31, 32, 50L, 0L, 0L, 0L, "", "", "OPEN");
      sendTrade(freshDao, alice, P12SocialService.OP_TRADE_CANCEL, new byte[0]);
      check("ROLLED_BACK".equals(freshDao.loadTradeEscrowState("tr-cancel-orphan")),
          "OP_TRADE_CANCEL must heal character orphan even after first-touch");
      check(countBlockingTrades(db, 31) == 0L, "char 31 unblocked after cancel self-heal");

      // Inject another orphan for char 31 and trigger OP_TRADE_BEGIN on the SAME DAO.
      freshDao.upsertTradeEscrow("tr-begin-orphan", 31, 32, 50L, 0L, 0L, 0L, "", "", "LOCKED");
      sendTrade(freshDao, alice, P12SocialService.OP_TRADE_BEGIN, beginBody("Bob32"));
      check("ROLLED_BACK".equals(freshDao.loadTradeEscrowState("tr-begin-orphan")),
          "OP_TRADE_BEGIN must heal character orphan even after first-touch");
    }
  }

  private static void verifyCommitRuntimeExceptionPersistsRolledBack(Path dbFile) throws Exception {
    clearTradeEscrowBookMemory();
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      exec(db, "CREATE TABLE game_character("
          + "id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, "
          + "level INTEGER DEFAULT 60, updated_at TEXT DEFAULT '')");
      exec(db, "INSERT INTO game_character(id,name,gold,dia,level) VALUES "
          + "(1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60)");

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session alice = newSession(1, "Alice");
      Session bob = newSession(2, "Bob");

      sendTrade(dao, alice, P12SocialService.OP_TRADE_BEGIN, beginBody("Bob"));
      sendTrade(dao, bob, P12SocialService.OP_TRADE_ANSWER, answerBody(0));
      sendTrade(dao, alice, P12SocialService.OP_TRADE_PUT_GOLD, goldBody(250, 0));
      String tradeId = P12SocialService.currentTrade(1).tradeId();
      backdateOfferUpdatedMs(tradeId, 4000L);

      Map<String, Object> firstOverrides = sendTrade(
          dao, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, versionBody(offerVersion(tradeId)));
      check(!"1".equals(String.valueOf(firstOverrides.get("Result"))),
          "first confirm should succeed: " + firstOverrides);
      check("LOCKED".equals(dao.loadTradeEscrowState(tradeId)), "trade persisted as LOCKED");
      check(countBlockingTrades(db, 1) == 1L && countBlockingTrades(db, 2) == 1L,
          "LOCKED trade blocks vehicle collection before settlement");

      // Inject transient RuntimeException (SQLITE_BUSY wrapped by runAtomic as IllegalStateException).
      exec(db, "CREATE TRIGGER tr_inject_sqlite_busy BEFORE UPDATE ON game_character "
          + "BEGIN SELECT RAISE(ABORT, 'SQLITE_BUSY simulated'); END");

      Map<String, Object> secondOverrides = sendTrade(
          dao, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, versionBody(offerVersion(tradeId)));
      exec(db, "DROP TRIGGER tr_inject_sqlite_busy");

      check(Integer.valueOf(1).equals(secondOverrides.get("Result")),
          "client must receive Result=1 on transient commit failure, got " + secondOverrides);
      check("ROLLED_BACK".equals(dao.loadTradeEscrowState(tradeId)),
          "escrow row must be persisted as ROLLED_BACK after commit RuntimeException, got "
              + dao.loadTradeEscrowState(tradeId));
      check(countBlockingTrades(db, 1) == 0L && countBlockingTrades(db, 2) == 0L,
          "both parties unblocked for PermanentVehicleCollection after rollback");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 5000L,
          "Alice gold unchanged after failed commit");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=2") == 5000L,
          "Bob gold unchanged after failed commit");
      assertAllTradeMapsEmpty("after commit exception rollback");
    }
  }

  private static void verifyConcurrentCommitVsOrphanRecoveryStress(Path dbFile) throws Exception {
    clearTradeEscrowBookMemory();
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      exec(db, "CREATE TABLE game_character("
          + "id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, "
          + "level INTEGER DEFAULT 60, updated_at TEXT DEFAULT '')");
      exec(db, "INSERT INTO game_character(id,name,gold,dia,level) VALUES "
          + "(1,'Alice',100000,1000,60),(2,'Bob',100000,1000,60)");
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session alice = newSession(1, "Alice");
      Session bob = newSession(2, "Bob");

      ExecutorService pool = Executors.newFixedThreadPool(16);
      try {
        for (int round = 0; round < 100; round++) {
          sendTrade(dao, alice, P12SocialService.OP_TRADE_BEGIN, beginBody("Bob"));
          sendTrade(dao, bob, P12SocialService.OP_TRADE_ANSWER, answerBody(0));
          sendTrade(dao, alice, P12SocialService.OP_TRADE_PUT_GOLD, goldBody(10, 0));
          String tradeId = P12SocialService.currentTrade(1).tradeId();
          backdateOfferUpdatedMs(tradeId, 4000L);
          Map<String, Object> first = sendTrade(
              dao, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, versionBody(offerVersion(tradeId)));
          check("Alice".equals(first.get("Confirmer")), "round " + round + " first confirm failed");

          int confirmVersion = offerVersion(tradeId);
          CountDownLatch start = new CountDownLatch(1);
          List<Future<?>> futures = new ArrayList<>();
          AtomicInteger orphanRecovered = new AtomicInteger(0);
          Future<Map<String, Object>> commitFuture = pool.submit(() -> {
            start.await();
            return sendTrade(
                dao, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, versionBody(confirmVersion));
          });
          for (int t = 0; t < 15; t++) {
            final int worker = t;
            futures.add(pool.submit(() -> {
              start.await();
              int recovered = (worker % 2 == 0)
                  ? TradeEscrowBook.recoverOrphanedEscrows(dao)
                  : invokeRecoverForCharacter(dao, 1);
              orphanRecovered.addAndGet(recovered);
              return null;
            }));
          }
          start.countDown();
          Map<String, Object> second = commitFuture.get();
          for (Future<?> f : futures) {
            f.get();
          }
          check(Integer.valueOf(0).equals(second.get("Result")),
              "round " + round + " commit must succeed, got " + second);
          check(orphanRecovered.get() == 0,
              "round " + round + " in-flight commit must never be misclassified as orphan, got "
                  + orphanRecovered.get());
          check("COMMITTED".equals(dao.loadTradeEscrowState(tradeId)),
              "round " + round + " DB state must remain COMMITTED, got "
                  + dao.loadTradeEscrowState(tradeId));
          assertAllTradeMapsEmpty("concurrent commit round " + round);
        }
      } finally {
        pool.shutdownNow();
      }
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 99000L,
          "Alice gold after 100 concurrent commits must be 99000");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=2") == 101000L,
          "Bob gold after 100 concurrent commits must be 101000");
      check(countBlockingTrades(db, 1) == 0L && countBlockingTrades(db, 2) == 0L,
          "zero orphaned/blocking trades after 100 concurrent commit rounds");
    }
  }

  private static void verifyConcurrentTradeBeginCasStress(Path dbFile) throws Exception {
    clearTradeEscrowBookMemory();
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session alice = newSession(41, "Alice41");
      ExecutorService pool = Executors.newFixedThreadPool(16);
      try {
        for (int round = 0; round < 20; round++) {
          sendTrade(dao, alice, P12SocialService.OP_TRADE_BEGIN, beginBody("InitTarget" + round));
          CountDownLatch start = new CountDownLatch(1);
          List<Future<Map<String, Object>>> futures = new ArrayList<>();
          for (int t = 0; t < 16; t++) {
            final String target = "Target_" + round + "_" + t;
            futures.add(pool.submit(() -> {
              start.await();
              return sendTrade(dao, alice, P12SocialService.OP_TRADE_BEGIN, beginBody(target));
            }));
          }
          start.countDown();
          int successes = 0;
          for (Future<Map<String, Object>> f : futures) {
            if (!Integer.valueOf(1).equals(f.get().get("Result"))) {
              successes++;
            }
          }
          check(successes >= 1, "round " + round + " at least one concurrent handleTradeBegin must succeed");
          var active = P12SocialService.currentTrade(41);
          check(active != null, "round " + round + " winning session must remain active in memory");
          Map<?, ?> tradesById = (Map<?, ?>) tradeBookField("TRADES_BY_ID");
          Map<?, ?> pendingByTarget = (Map<?, ?>) tradeBookField("PENDING_BY_TARGET");
          check(tradesById.size() == 1 && tradesById.containsKey(active.tradeId()),
              "round " + round + " TRADES_BY_ID must have exactly 1 active trade, got " + tradesById.size());
          check(pendingByTarget.size() == 1 && active.tradeId().equals(pendingByTarget.get(active.targetName())),
              "round " + round + " PENDING_BY_TARGET must match winning trade");
          sendTrade(dao, alice, P12SocialService.OP_TRADE_CANCEL, new byte[0]);
          assertAllTradeMapsEmpty("concurrent begin round " + round);
        }
      } finally {
        pool.shutdownNow();
      }
    }
  }

  private static void verifyLazyStaleTradeExpiryOnTradeBegin(Path dbFile) throws Exception {
    clearTradeEscrowBookMemory();
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session alice = newSession(51, "Alice51");
      Session bob = newSession(52, "Bob52");
      Session carol = newSession(53, "Carol53");

      sendTrade(dao, alice, P12SocialService.OP_TRADE_BEGIN, beginBody("Bob52"));
      sendTrade(dao, bob, P12SocialService.OP_TRADE_ANSWER, answerBody(0));
      String staleId = P12SocialService.currentTrade(51).tradeId();

      long oldTs = System.currentTimeMillis() - (TradeTransactionService.openTtlSec() * 1000L + 60_000L);
      exec(db, "UPDATE p12_trade_escrow SET updated_at=" + oldTs + " WHERE trade_id='" + staleId + "'");
      ((AtomicLong) tradeBookField("LAST_LAZY_EXPIRE_MS")).set(0L);

      sendTrade(dao, carol, P12SocialService.OP_TRADE_BEGIN, beginBody("Dave54"));
      check("ROLLED_BACK".equals(dao.loadTradeEscrowState(staleId)),
          "lazy expiry triggered by handleTradeBegin must roll back stale trade in DB");
      check(P12SocialService.currentTrade(51) == null && P12SocialService.currentTrade(52) == null,
          "lazy expiry must purge stale trade from memory");
      check(P12SocialService.currentTrade(53) != null,
          "new trade initiated by Carol must remain active");

      sendTrade(dao, carol, P12SocialService.OP_TRADE_CANCEL, new byte[0]);
      assertAllTradeMapsEmpty("after lazy expiry verification");
    }
  }

  private static Session newSession(int charId, String accountName) {
    Session session = new Session("test-" + charId, null, Stage.GAME);
    session.characterId(charId);
    session.account(accountName);
    return session;
  }

  private static Map<String, Object> sendTrade(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> overrides = new HashMap<>();
    P12SocialService.handleWave3(
        dao, session.characterId(), session, "TradeSystem", new Packet(opcode, body), overrides);
    return overrides;
  }

  private static byte[] beginBody(String targetName) {
    return new PacketWriter()
        .u16(targetName.length() + 1)
        .fixedUtf16(targetName, targetName.length() + 1)
        .toByteArray();
  }

  private static byte[] answerBody(int answerResult) {
    return new PacketWriter().u32(answerResult).toByteArray();
  }

  private static byte[] goldBody(int gold, int dia) {
    return new PacketWriter().u32(gold).u32(dia).toByteArray();
  }

  private static byte[] versionBody(int version) {
    return new PacketWriter().u32(version).toByteArray();
  }

  @SuppressWarnings("unchecked")
  private static int offerVersion(String tradeId) throws Exception {
    return ((Map<String, Integer>) tradeBookField("OFFER_VERSION")).getOrDefault(tradeId, 0);
  }

  @SuppressWarnings("unchecked")
  private static void backdateOfferUpdatedMs(String tradeId, long deltaMs) throws Exception {
    ((Map<String, Long>) tradeBookField("OFFER_UPDATED_MS"))
        .put(tradeId, System.currentTimeMillis() - deltaMs);
  }

  private static int invokeRecoverForCharacter(P12WaveStateDao dao, int characterId)
      throws Exception {
    var m = TradeEscrowBook.class.getDeclaredMethod(
        "recoverOrphanedEscrowsForCharacter", P12WaveStateDao.class, int.class);
    m.setAccessible(true);
    return (Integer) m.invoke(null, dao, characterId);
  }

  private static Object tradeBookField(String fieldName) throws Exception {
    Field field = TradeEscrowBook.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return field.get(null);
  }

  private static void assertAllTradeMapsEmpty(String phase) throws Exception {
    for (String fieldName : new String[] {
        "TRADES_BY_ID", "CHAR_TO_TRADE", "FIRST_APPROVER", "OFFER_VERSION", "LOCKED_SNAPSHOT_HASH"
    }) {
      Map<?, ?> map = (Map<?, ?>) tradeBookField(fieldName);
      check(map.isEmpty(), phase + ": " + fieldName + " must be empty, got " + map);
    }
    Set<?> inFlight = (Set<?>) tradeBookField("IN_FLIGHT_COMMITS");
    check(inFlight.isEmpty(), phase + ": IN_FLIGHT_COMMITS must be empty, got " + inFlight);
  }

  private static long countBlockingTrades(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(VEHICLE_ACTIVE_TRADE_SQL)) {
      stmt.setInt(1, charId);
      stmt.setInt(2, charId);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long queryUpdatedAt(Database db, String tradeId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt =
            conn.prepareStatement("SELECT updated_at FROM p12_trade_escrow WHERE trade_id=?")) {
      stmt.setString(1, tradeId);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void clearTradeEscrowBookMemory() throws Exception {
    for (String fieldName : new String[] {
      "TRADES_BY_ID",
      "CHAR_TO_TRADE",
      "PENDING_BY_TARGET",
      "FIRST_APPROVER",
      "OFFER_UPDATED_MS",
      "OFFER_VERSION",
      "LOCKED_SNAPSHOT_HASH",
      "QUANTITIES",
      "TRADE_DAOS",
      "TRADE_TOUCHED_MS",
      "RECOVERED_DAOS",
      "IN_FLIGHT_COMMITS"
    }) {
      Object obj = tradeBookField(fieldName);
      if (obj instanceof Map<?, ?> map) {
        synchronized (map) {
          map.clear();
        }
      } else if (obj instanceof Collection<?> col) {
        synchronized (col) {
          col.clear();
        }
      }
    }
    ((AtomicLong) tradeBookField("LAST_LAZY_EXPIRE_MS")).set(0L);
  }

  private static void check(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError("FAIL: " + reason);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
