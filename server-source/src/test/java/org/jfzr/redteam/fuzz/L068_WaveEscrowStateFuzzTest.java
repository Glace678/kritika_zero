// 【模块职责】验证 L068 交易托管状态机与点券订单边界守卫胶囊，覆盖基线漏洞复现、锁后防回退、终态冲突抛错与正常交易流程。
// 【上游入口与下游输出】在隔离临时 SQLite 上直接调用 P12WaveStateDao 基线与 L068_WaveEscrowStateGuard 胶囊并断言数据库行一致性。
// 【线程模型与不变量】单测独占临时目录并在结束后清理，不依赖生产资源或线上存档。
// 【安全修改指南】编译后以 java -ea org.jfzr.redteam.fuzz.L068_WaveEscrowStateFuzzTest 运行。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.redteam.guards.L068_WaveEscrowStateGuard;

public final class L068_WaveEscrowStateFuzzTest {
  private static int assertions = 0;

  private L068_WaveEscrowStateFuzzTest() {}

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private record EscrowRow(
      int initiatorId,
      int partnerId,
      long goldA,
      long goldB,
      long diaA,
      long diaB,
      String itemsA,
      String itemsB,
      String state) {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l068-wave-escrow-state-");
    Path dbPath = tempDir.resolve("escrow_guard.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyBaselineVulnerabilities(db, dao);
      verifyLockedRegressionAndTamperBlocked(db, dao);
      verifyTerminalConflictThrowsExplicitly(db, dao);
      verifyBoundaryAndWhitelistValidation(db, dao);
      verifyNormalLifecycleFlows(db, dao);
      verifyCashExchangeGuards(db, dao);
      verifyDeterministicFuzz(db, dao);
    } finally {
      deleteTree(tempDir);
    }
    System.out.println("PASS L068_WaveEscrowStateFuzzTest (" + assertions + " assertions)");
  }

  private static void verifyBaselineVulnerabilities(Database db, P12WaveStateDao dao)
      throws Exception {
    String tradeId = "baseline-locked-revert";
    dao.upsertTradeEscrow(tradeId, 10, 20, 500, 300, 50, 20, "101", "201", "LOCKED");
    dao.upsertTradeEscrow(tradeId, 10, 20, 1, 999999, 0, 0, "", "", "PENDING");
    EscrowRow reverted = queryEscrowRow(db, tradeId);
    check(reverted != null && "PENDING".equals(reverted.state()), "baseline allows LOCKED -> PENDING");
    check(reverted.goldB() == 999999L, "baseline allows tampering locked gold");

    String terminalId = "baseline-terminal-silent";
    dao.upsertTradeEscrow(terminalId, 10, 20, 100, 200, 0, 0, "", "", "COMMITTED");
    dao.upsertTradeEscrow(terminalId, 10, 20, 999, 999, 0, 0, "", "", "OPEN");
    check("COMMITTED".equals(dao.loadTradeEscrowState(terminalId)), "baseline silently ignores 0-row update");

    long overflowOrderId = dao.insertCashExchangeOrder(10, Long.MAX_VALUE, 1.5f, "BOGUS_STATUS");
    check(overflowOrderId > 0L, "baseline allows Long.MAX_VALUE and bogus cash exchange status");
  }

  private static void verifyLockedRegressionAndTamperBlocked(Database db, P12WaveStateDao dao)
      throws Exception {
    String tradeId = "guard-locked-protect";
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, tradeId, 101, 0, 0, 0, 0, 0, "", "", "PENDING");
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, tradeId, 101, 202, 500, 300, 40, 20, "1001", "2001", "OPEN");
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, tradeId, 101, 202, 500, 300, 40, 20, "1001", "2001", "LOCKED");

    for (String badTarget : new String[] {"PENDING", "OPEN", "ESCROW", "LOCKED"}) {
      expectThrows(
          IllegalStateException.class,
          () ->
              L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                  dao, tradeId, 101, 202, 1, 999999, 0, 0, "", "", badTarget),
          "LOCKED -> " + badTarget + " blocked");
    }

    expectThrows(
        IllegalStateException.class,
        () ->
            L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                dao, tradeId, 101, 303, 500, 300, 40, 20, "1001", "2001", "COMMITTED"),
        "LOCKED -> COMMITTED partner_id tamper blocked");

    expectThrows(
        IllegalStateException.class,
        () ->
            L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                dao, tradeId, 101, 202, 500, 999999, 40, 20, "1001", "2001", "COMMITTED"),
        "LOCKED -> COMMITTED gold tamper blocked");

    expectThrows(
        IllegalStateException.class,
        () ->
            L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                dao, tradeId, 101, 202, 300, 500, 20, 40, "2001", "9999", "COMMITTED"),
        "LOCKED -> COMMITTED items tamper blocked");

    expectThrows(
        IllegalStateException.class,
        () ->
            L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                dao, tradeId, 101, 202, 888, 0, 0, 0, "", "", "ROLLED_BACK"),
        "LOCKED -> ROLLED_BACK arbitrary asset tamper blocked");

    EscrowRow intact = queryEscrowRow(db, tradeId);
    check(intact != null, "locked escrow row remains present");
    check("LOCKED".equals(intact.state()), "locked state unchanged after rejected attacks");
    check(intact.partnerId() == 202, "locked partner_id unchanged");
    check(intact.goldA() == 500L && intact.goldB() == 300L, "locked gold unchanged");
    check(intact.diaA() == 40L && intact.diaB() == 20L, "locked dia unchanged");
    check("1001".equals(intact.itemsA()) && "2001".equals(intact.itemsB()), "locked items unchanged");
  }

  private static void verifyTerminalConflictThrowsExplicitly(Database db, P12WaveStateDao dao)
      throws Exception {
    String committedId = "guard-terminal-committed";
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, committedId, 11, 22, 100, 50, 10, 5, "a1", "b1", "OPEN");
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, committedId, 11, 22, 100, 50, 10, 5, "a1", "b1", "LOCKED");
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, committedId, 11, 22, 50, 100, 5, 10, "b1", "a1", "COMMITTED");

    for (String state : L068_WaveEscrowStateGuard.TRADE_ESCROW_STATES) {
      expectThrows(
          IllegalStateException.class,
          () ->
              L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                  dao, committedId, 11, 22, 50, 100, 5, 10, "b1", "a1", state),
          "COMMITTED -> " + state + " throws IllegalStateException");
    }
    check("COMMITTED".equals(dao.loadTradeEscrowState(committedId)), "COMMITTED preserved");

    String rolledBackId = "guard-terminal-rollback";
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, rolledBackId, 11, 22, 100, 50, 0, 0, "", "", "LOCKED");
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, rolledBackId, 11, 22, 0, 0, 0, 0, "", "", "ROLLED_BACK");
    expectThrows(
        IllegalStateException.class,
        () ->
            L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                dao, rolledBackId, 11, 22, 0, 0, 0, 0, "", "", "LOCKED"),
        "ROLLED_BACK -> LOCKED throws IllegalStateException");

    String errId = "guard-terminal-conservation";
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, errId, 11, 22, 10, 20, 0, 0, "", "", "LOCKED");
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, errId, 11, 22, 0, 0, 0, 0, "", "", "CONSERVATION_ERROR");
    expectThrows(
        IllegalStateException.class,
        () ->
            L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                dao, errId, 11, 22, 0, 0, 0, 0, "", "", "OPEN"),
        "CONSERVATION_ERROR -> OPEN throws IllegalStateException");

    expectThrows(
        IllegalStateException.class,
        () -> L068_WaveEscrowStateGuard.assertRowsUpdated(0, "upsertTradeEscrow"),
        "assertRowsUpdated(0) throws IllegalStateException");
  }

  private static void verifyBoundaryAndWhitelistValidation(Database db, P12WaveStateDao dao)
      throws Exception {
    expectThrows(
        IllegalArgumentException.class,
        () ->
            L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                dao, "bad-max-goldA", 1, 2, Long.MAX_VALUE, 0, 0, 0, "", "", "OPEN"),
        "Long.MAX_VALUE goldA rejected");
    expectThrows(
        IllegalArgumentException.class,
        () ->
            L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                dao, "bad-over-int", 1, 2, 0, (long) Integer.MAX_VALUE + 1L, 0, 0, "", "", "OPEN"),
        "Integer.MAX_VALUE+1 goldB rejected");
    expectThrows(
        IllegalArgumentException.class,
        () ->
            L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                dao, "bad-diaA", 1, 2, 0, 0, Long.MAX_VALUE, 0, "", "", "OPEN"),
        "Long.MAX_VALUE diaA rejected");
    expectThrows(
        IllegalArgumentException.class,
        () ->
            L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                dao, "bad-diaB", 1, 2, 0, 0, 0, -1L, "", "", "OPEN"),
        "negative diaB rejected");
    expectThrows(
        IllegalArgumentException.class,
        () ->
            L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                dao, "bad-self-trade", 77, 77, 10, 10, 0, 0, "", "", "OPEN"),
        "self-trade initiatorId == partnerId rejected");
    expectThrows(
        IllegalArgumentException.class,
        () ->
            L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                dao, "bad-zero-init", 0, 2, 10, 10, 0, 0, "", "", "OPEN"),
        "non-positive initiatorId rejected");
    expectThrows(
        IllegalArgumentException.class,
        () ->
            L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                dao, "bad-unbound-lock", 1, 0, 10, 10, 0, 0, "", "", "LOCKED"),
        "LOCKED with unbound partnerId=0 rejected");
    expectThrows(
        IllegalArgumentException.class,
        () ->
            L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                dao, "bad-state", 1, 2, 10, 10, 0, 0, "", "", "HACKED_STATE"),
        "illegal escrow state rejected");
    expectThrows(
        IllegalStateException.class,
        () ->
            L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                dao, "bad-direct-commit", 1, 2, 10, 10, 0, 0, "", "", "COMMITTED"),
        "direct insert into COMMITTED rejected");

    check(queryEscrowRow(db, "bad-max-goldA") == null, "rejected rows not persisted");
    check(queryEscrowRow(db, "bad-self-trade") == null, "self-trade row not persisted");
    check(queryEscrowRow(db, "bad-state") == null, "illegal state row not persisted");
  }

  private static void verifyNormalLifecycleFlows(Database db, P12WaveStateDao dao)
      throws Exception {
    String normalOpenFlow = "normal-open-lock-commit";
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, normalOpenFlow, 501, 502, 1000, 2000, 50, 25, "u1,u2", "u3", "OPEN");
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, normalOpenFlow, 501, 502, 1000, 2000, 50, 25, "u1,u2", "u3", "LOCKED");
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, normalOpenFlow, 501, 502, 2000, 1000, 25, 50, "u3", "u1,u2", "COMMITTED");
    EscrowRow committed = queryEscrowRow(db, normalOpenFlow);
    check(committed != null && "COMMITTED".equals(committed.state()), "OPEN -> LOCKED -> COMMITTED passes");
    check(committed.goldA() == 2000L && committed.goldB() == 1000L, "swapped gold persisted");

    String draftFlow = "normal-draft-escrow-commit";
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, draftFlow, 601, 0, 0, 0, 0, 0, "", "", "PENDING");
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, draftFlow, 601, 602, 0, 0, 0, 0, "", "", "OPEN");
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, draftFlow, 601, 602, Integer.MAX_VALUE, 0, 0, Integer.MAX_VALUE, "itemA", "", "ESCROW");
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, draftFlow, 601, 602, Integer.MAX_VALUE, 0, 0, Integer.MAX_VALUE, "itemA", "", "LOCKED");
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, draftFlow, 601, 602, Integer.MAX_VALUE, 0, 0, Integer.MAX_VALUE, "itemA", "", "COMMITTED");
    check("COMMITTED".equals(dao.loadTradeEscrowState(draftFlow)), "draft -> OPEN -> ESCROW -> LOCKED -> COMMITTED passes");

    String cancelDraft = "normal-draft-cancel";
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, cancelDraft, 701, 0, 0, 0, 0, 0, "", "", "PENDING");
    L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
        dao, cancelDraft, 701, 0, 0, 0, 0, 0, "", "", "ROLLED_BACK");
    check("ROLLED_BACK".equals(dao.loadTradeEscrowState(cancelDraft)), "unbound draft cancellation passes");
  }

  private static void verifyCashExchangeGuards(Database db, P12WaveStateDao dao) throws Exception {
    expectThrows(
        IllegalArgumentException.class,
        () -> L068_WaveEscrowStateGuard.insertCashExchangeOrderGuarded(dao, 901, Long.MAX_VALUE, 1.0f, "LISTED"),
        "cash exchange Long.MAX_VALUE rejected");
    expectThrows(
        IllegalArgumentException.class,
        () -> L068_WaveEscrowStateGuard.insertCashExchangeOrderGuarded(dao, 901, (long) Integer.MAX_VALUE + 1L, 1.0f, "LISTED"),
        "cash exchange Integer.MAX_VALUE+1 rejected");
    expectThrows(
        IllegalArgumentException.class,
        () -> L068_WaveEscrowStateGuard.insertCashExchangeOrderGuarded(dao, 901, 100L, 1.0f, "INVALID_STATUS"),
        "cash exchange invalid status rejected");

    long orderId =
        L068_WaveEscrowStateGuard.insertCashExchangeOrderGuarded(
            dao, 901, Integer.MAX_VALUE, 2.5f, "LISTED");
    check(orderId > 0L, "valid Integer.MAX_VALUE cash exchange order inserted");
    check(
        !L068_WaveEscrowStateGuard.updateCashExchangeStatusGuarded(dao, orderId, 901, "LISTED"),
        "LISTED -> LISTED no-op returns false");
    expectThrows(
        IllegalArgumentException.class,
        () -> L068_WaveEscrowStateGuard.updateCashExchangeStatusGuarded(dao, orderId, 901, "FAKE"),
        "update to illegal status rejected");
    check(
        L068_WaveEscrowStateGuard.updateCashExchangeStatusGuarded(dao, orderId, 901, "MATCHED"),
        "LISTED -> MATCHED succeeds");
    check(
        !L068_WaveEscrowStateGuard.updateCashExchangeStatusGuarded(dao, orderId, 901, "CANCELLED"),
        "MATCHED -> CANCELLED returns false");
  }

  private static void verifyDeterministicFuzz(Database db, P12WaveStateDao dao) throws Exception {
    Random rng = new Random(0x68_2027L);
    String[] illegalStates = {"", " ", "UNKNOWN", "COMMIT", "UNLOCKED", "ADMIN", "DROP TABLE"};
    String[] preLockStates = {"PENDING", "OPEN", "ESCROW"};
    for (int i = 0; i < 60; i++) {
      String tid = "fuzz-tr-" + i;
      int initId = 1000 + i;
      int partId = 2000 + i;
      long goldA = rng.nextInt(100_000);
      long goldB = rng.nextInt(100_000);
      L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
          dao, tid, initId, partId, goldA, goldB, 0, 0, "", "", "OPEN");
      L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
          dao, tid, initId, partId, goldA, goldB, 0, 0, "", "", "LOCKED");

      String regress = preLockStates[rng.nextInt(preLockStates.length)];
      expectThrows(
          IllegalStateException.class,
          () ->
              L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                  dao, tid, initId, partId, goldA + 1, goldB, 0, 0, "", "", regress),
          "fuzz LOCKED -> " + regress + " blocked");

      String bogus = illegalStates[rng.nextInt(illegalStates.length)];
      expectThrows(
          IllegalArgumentException.class,
          () ->
              L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
                  dao, tid, initId, partId, goldA, goldB, 0, 0, "", "", bogus),
          "fuzz bogus state rejected");

      L068_WaveEscrowStateGuard.upsertTradeEscrowGuarded(
          dao, tid, initId, partId, goldB, goldA, 0, 0, "", "", "COMMITTED");
      check("COMMITTED".equals(dao.loadTradeEscrowState(tid)), "fuzz trade committed cleanly");
    }
  }

  private static EscrowRow queryEscrowRow(Database db, String tradeId) throws Exception {
    String sql =
        "SELECT initiator_id, partner_id, gold_a, gold_b, dia_a, dia_b, items_a, items_b, state "
            + "FROM p12_trade_escrow WHERE trade_id = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tradeId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new EscrowRow(
            rs.getInt(1),
            rs.getInt(2),
            rs.getLong(3),
            rs.getLong(4),
            rs.getLong(5),
            rs.getLong(6),
            rs.getString(7),
            rs.getString(8),
            rs.getString(9));
      }
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L068_WaveEscrowStateFuzzTest failed: " + label);
    }
  }

  private static <T extends Throwable> T expectThrows(
      Class<T> expected, ThrowingRunnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (Throwable caught) {
      if (expected.isInstance(caught)) {
        return expected.cast(caught);
      }
      throw new AssertionError(
          "Expected " + expected.getSimpleName() + " for [" + label + "] but got " + caught,
          caught);
    }
    throw new AssertionError("Expected " + expected.getSimpleName() + " for [" + label + "]");
  }

  private static void deleteTree(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort cleanup for temporary test directory.
                }
              });
    } catch (Exception ignored) {
      // Best-effort cleanup for temporary test directory.
    }
  }
}
