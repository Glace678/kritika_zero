// 【模块职责】复现 WaveMarketOrders.upsertTradeEscrow 基线四项完整性缺陷并验证 L077_WaveEscrowIntegrityGuard 拦截防线。
// 【上游入口与下游输出】在隔离临时 SQLite 上对比基线 P12WaveStateDao 与 L077_WaveEscrowIntegrityGuard 的写入与异常语义。
// 【线程模型与不变量】覆盖单线程基线复现、边界入参校验及多线程劫持竞态；不依赖线上存档或生产资源。
// 【安全修改指南】编译并运行 org.jfzr.redteam.race.L077_WaveEscrowIntegrityTest，确认全部断言通过。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.redteam.guards.L077_WaveEscrowIntegrityGuard;

public final class L077_WaveEscrowIntegrityTest {
  private static int passed = 0;

  private record EscrowRow(int initiatorId, int partnerId, long goldA, long goldB, String state) {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l077-wave-escrow-integrity-");
    Path dbPath = tempDir.resolve("l077-escrow.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyBaselineDefects(db, dao);
      verifyGuardLegitimateLifecycleAndTerminalReject(db, dao);
      verifyGuardSelfTradeAndInvalidParticipantIds(db, dao);
      verifyGuardCounterpartyHijackBlocked(db, dao);
      verifyGuardAdditionalInputValidation(dao);
      verifyConcurrentHijackAndLifecycleRace(db, dao);
    } finally {
      deleteTree(tempDir);
    }
    System.out.println("L077_WaveEscrowIntegrityTest PASSED (" + passed + " checks)");
  }

  private static void verifyBaselineDefects(Database db, P12WaveStateDao dao) throws Exception {
    // 1. Baseline silently swallows 0-row terminal overwrite (threw=false).
    String terminalId = "l077-base-terminal";
    dao.upsertTradeEscrow(terminalId, 10, 20, 500, 300, 10, 5, "101", "202", "COMMITTED");
    boolean threw = false;
    try {
      dao.upsertTradeEscrow(terminalId, 10, 20, 999, 999, 0, 0, "", "", "OPEN");
    } catch (RuntimeException ignored) {
      threw = true;
    }
    check(!threw, "baseline terminal overwrite silently returns without throwing (threw=false)");
    check("COMMITTED".equals(dao.loadTradeEscrowState(terminalId)),
        "baseline terminal state remains COMMITTED despite silent swallow");

    // 2. Baseline accepts (10, 10) self-trade.
    String selfTradeId = "l077-base-self-trade";
    dao.upsertTradeEscrow(selfTradeId, 10, 10, 100, 100, 0, 0, "", "", "OPEN");
    EscrowRow selfRow = queryEscrowRow(db, selfTradeId);
    check(selfRow != null && selfRow.initiatorId() == 10 && selfRow.partnerId() == 10,
        "baseline accepts (10, 10) self-trade");

    // 3. Baseline accepts (-5, 0) invalid character IDs.
    String invalidIdTrade = "l077-base-invalid-ids";
    dao.upsertTradeEscrow(invalidIdTrade, -5, 0, 50, 0, 0, 0, "", "", "OPEN");
    EscrowRow invalidRow = queryEscrowRow(db, invalidIdTrade);
    check(invalidRow != null && invalidRow.initiatorId() == -5 && invalidRow.partnerId() == 0,
        "baseline accepts (-5, 0) invalid participant IDs");

    // 4. Baseline allows foreign initiatorId=999 to hijack partner_id on ON CONFLICT.
    String hijackId = "l077-base-hijack";
    dao.upsertTradeEscrow(hijackId, 10, 20, 500, 300, 0, 0, "101", "202", "OPEN");
    dao.upsertTradeEscrow(hijackId, 999, 777, 1, 2, 0, 0, "", "", "OPEN");
    EscrowRow hijackedRow = queryEscrowRow(db, hijackId);
    check(hijackedRow != null && hijackedRow.initiatorId() == 10 && hijackedRow.partnerId() == 777,
        "baseline allows initiatorId=999 to hijack partner_id to 777");
  }

  private static void verifyGuardLegitimateLifecycleAndTerminalReject(
      Database db, P12WaveStateDao dao) throws Exception {
    String tradeId = "l077-guard-lifecycle";
    L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
        dao, tradeId, 10, 20, 100, 50, 1, 0, "101", "", "OPEN");
    L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
        dao, tradeId, 10, 20, 500, 300, 10, 5, "101", "202", "LOCKED");
    L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
        dao, tradeId, 10, 20, 300, 500, 5, 10, "202", "101", "COMMITTED");

    EscrowRow committedRow = queryEscrowRow(db, tradeId);
    check(committedRow != null
            && committedRow.initiatorId() == 10
            && committedRow.partnerId() == 20
            && committedRow.goldA() == 300L
            && "COMMITTED".equals(committedRow.state()),
        "guard allows legitimate OPEN -> LOCKED -> COMMITTED lifecycle");

    expectIllegalState(
        () -> L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
            dao, tradeId, 10, 20, 999, 999, 0, 0, "", "", "OPEN"),
        "guard throws IllegalStateException on COMMITTED overwrite");
    EscrowRow afterReject = queryEscrowRow(db, tradeId);
    check(afterReject != null && afterReject.goldA() == 300L && "COMMITTED".equals(afterReject.state()),
        "COMMITTED row preserved after rejected overwrite");

    String rollbackId = "l077-guard-rollback";
    L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
        dao, rollbackId, 11, 22, 10, 20, 0, 0, null, null, "ROLLED_BACK");
    expectIllegalState(
        () -> L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
            dao, rollbackId, 11, 22, 77, 88, 0, 0, "", "", "OPEN"),
        "guard throws IllegalStateException on ROLLED_BACK overwrite");

    String errId = "l077-guard-conservation-err";
    L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
        dao, errId, 12, 24, 10, 20, 0, 0, "", "", "CONSERVATION_ERROR");
    expectIllegalState(
        () -> L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
            dao, errId, 12, 24, 0, 0, 0, 0, "", "", "LOCKED"),
        "guard throws IllegalStateException on CONSERVATION_ERROR overwrite");
  }

  private static void verifyGuardSelfTradeAndInvalidParticipantIds(
      Database db, P12WaveStateDao dao) throws Exception {
    expectIllegalArg(
        () -> L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
            dao, "l077-guard-self", 10, 10, 100, 100, 0, 0, "", "", "OPEN"),
        "guard rejects (10, 10) self-trade");
    check(queryEscrowRow(db, "l077-guard-self") == null,
        "self-trade persists zero rows");

    expectIllegalArg(
        () -> L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
            dao, "l077-guard-neg-zero", -5, 0, 50, 0, 0, 0, "", "", "OPEN"),
        "guard rejects (-5, 0) invalid participant IDs");
    check(queryEscrowRow(db, "l077-guard-neg-zero") == null,
        "(-5, 0) invalid IDs persist zero rows");

    expectIllegalArg(
        () -> L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
            dao, "l077-guard-zero-init", 0, 20, 0, 0, 0, 0, "", "", "OPEN"),
        "guard rejects initiatorId=0");
    expectIllegalArg(
        () -> L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
            dao, "l077-guard-zero-partner", 10, 0, 0, 0, 0, 0, "", "", "OPEN"),
        "guard rejects partnerId=0");
    expectIllegalArg(
        () -> L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
            dao, "l077-guard-neg-partner", 10, -2, 0, 0, 0, 0, "", "", "OPEN"),
        "guard rejects negative partnerId");
  }

  private static void verifyGuardCounterpartyHijackBlocked(Database db, P12WaveStateDao dao)
      throws Exception {
    String tradeId = "l077-guard-hijack";
    L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
        dao, tradeId, 10, 20, 500, 300, 0, 0, "101", "202", "OPEN");

    expectIllegalState(
        () -> L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
            dao, tradeId, 999, 777, 1, 2, 0, 0, "", "", "OPEN"),
        "guard blocks initiatorId=999 from hijacking partner_id");

    EscrowRow intactRow = queryEscrowRow(db, tradeId);
    check(intactRow != null
            && intactRow.initiatorId() == 10
            && intactRow.partnerId() == 20
            && intactRow.goldA() == 500L
            && "OPEN".equals(intactRow.state()),
        "active escrow retains original initiatorId=10, partnerId=20, goldA=500 after hijack attempt");
  }

  private static void verifyGuardAdditionalInputValidation(P12WaveStateDao dao) {
    expectIllegalArg(
        () -> L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
            null, "tr-null-dao", 10, 20, 0, 0, 0, 0, "", "", "OPEN"),
        "guard rejects null storage");
    expectIllegalArg(
        () -> L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
            dao, " ", 10, 20, 0, 0, 0, 0, "", "", "OPEN"),
        "guard rejects blank tradeId");
    expectIllegalArg(
        () -> L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
            dao, "tr-blank-state", 10, 20, 0, 0, 0, 0, "", "", " "),
        "guard rejects blank state");
    expectIllegalArg(
        () -> L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
            dao, "tr-neg-gold", 10, 20, -1, 0, 0, 0, "", "", "OPEN"),
        "guard rejects negative goldA");
    expectIllegalArg(
        () -> L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
            dao, "tr-neg-dia", 10, 20, 0, 0, 0, -1, "", "", "OPEN"),
        "guard rejects negative diaB");
  }

  private static void verifyConcurrentHijackAndLifecycleRace(Database db, P12WaveStateDao dao)
      throws Exception {
    String tradeId = "l077-guard-concurrent-hijack";
    L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
        dao, tradeId, 10, 20, 500, 300, 0, 0, "101", "202", "OPEN");

    int attackers = 8;
    ExecutorService pool = Executors.newFixedThreadPool(attackers + 1);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger hijackBlocked = new AtomicInteger();
    AtomicInteger hijackSucceeded = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < attackers; i++) {
        int spoofPartner = 700 + i;
        futures.add(pool.submit(() -> {
          awaitLatch(start);
          try {
            L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
                dao, tradeId, 999, spoofPartner, 1, 1, 0, 0, "", "", "OPEN");
            hijackSucceeded.incrementAndGet();
          } catch (IllegalStateException expected) {
            hijackBlocked.incrementAndGet();
          }
        }));
      }
      futures.add(pool.submit(() -> {
        awaitLatch(start);
        L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
            dao, tradeId, 10, 20, 500, 300, 0, 0, "101", "202", "LOCKED");
        L077_WaveEscrowIntegrityGuard.upsertTradeEscrowStrict(
            dao, tradeId, 10, 20, 300, 500, 0, 0, "202", "101", "COMMITTED");
      }));
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }

    check(hijackSucceeded.get() == 0, "zero concurrent hijack attempts succeed");
    check(hijackBlocked.get() == attackers, "all concurrent hijack attempts throw IllegalStateException");
    EscrowRow finalRow = queryEscrowRow(db, tradeId);
    check(finalRow != null
            && finalRow.initiatorId() == 10
            && finalRow.partnerId() == 20
            && finalRow.goldA() == 300L
            && "COMMITTED".equals(finalRow.state()),
        "legitimate initiator completes LOCKED -> COMMITTED cleanly under concurrent hijack");
  }

  private static EscrowRow queryEscrowRow(Database db, String tradeId) throws Exception {
    String sql =
        "SELECT initiator_id, partner_id, gold_a, gold_b, state "
            + "FROM p12_trade_escrow WHERE trade_id = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tradeId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new EscrowRow(
            rs.getInt(1), rs.getInt(2), rs.getLong(3), rs.getLong(4), rs.getString(5));
      }
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("race latch interrupted", interrupted);
    }
  }

  private static void expectIllegalArg(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      passed++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static void expectIllegalState(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      passed++;
      return;
    }
    throw new AssertionError("Expected IllegalStateException: " + label);
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("Check failed: " + label);
    }
    passed++;
  }

  private static void deleteTree(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(L077_WaveEscrowIntegrityTest::deleteQuietly);
    } catch (Exception cleanupFailure) {
      System.err.println("Temp dir cleanup warning: " + cleanupFailure.getMessage());
    }
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (Exception cleanupFailure) {
      System.err.println("Temp file cleanup warning: " + cleanupFailure.getMessage());
    }
  }
}
