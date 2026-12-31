/* 【模块职责】验证 L080WireSnapshotGuard 的每会话串行锁、瞬时 SQLITE_BUSY 分类及事务内元数据快照不变量。
 * 【上游入口与下游输出】独立临时 SQLite 库与 32 线程屏障直接驱动 L080WireSnapshotGuard 各公开方法。
 * 【线程模型与不变量】同会话并发 0xBF00 严格互斥无视图交错；不同会话互不阻塞；瞬时锁忙分类无误判、无环死循环。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 L080WireSnapshotGuard 后重跑本单测。
 */

package org.jfzr.redteam.guards;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.DisassembleService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L080WireSnapshotGuardTest {
  private static final int THREADS = 32;

  private L080WireSnapshotGuardTest() {}

  public static void main(String[] args) throws Exception {
    verifySameSessionRebuySerialization();
    verifyDistinctSessionsRunInParallel();
    verifyLockReleasedOnException();
    verifyTransientBusyClassification();
    verifyInTransactionSnapshots();
    System.out.println("PASS L080WireSnapshotGuardTest (all 5 checks passed)");
  }

  private static void verifySameSessionRebuySerialization() throws Exception {
    Session session = new Session("l080-same-session", null, Stage.GAME);
    AtomicInteger active = new AtomicInteger();
    AtomicInteger maxActive = new AtomicInteger();
    AtomicInteger viewVersion = new AtomicInteger();
    List<Integer> observed = new ArrayList<>();

    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < THREADS; i++) {
        futures.add(
            pool.submit(
                () -> {
                  try {
                    barrier.await(10, TimeUnit.SECONDS);
                    L080WireSnapshotGuard.withSessionRebuyLock(
                        session,
                        () -> {
                          int now = active.incrementAndGet();
                          maxActive.accumulateAndGet(now, Math::max);
                          try {
                            int before = viewVersion.get();
                            Thread.sleep(1);
                            int next = before + 1;
                            viewVersion.set(next);
                            observed.add(next);
                          } finally {
                            active.decrementAndGet();
                          }
                        });
                  } catch (Exception e) {
                    throw new RuntimeException(e);
                  }
                }));
      }
      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    need(maxActive.get() == 1, "same-session rebuy lock must strictly serialize, maxActive=" + maxActive.get());
    need(viewVersion.get() == THREADS, "view version lost updates: " + viewVersion.get());
    need(observed.size() == THREADS, "observed list size mismatch: " + observed.size());
    for (int i = 0; i < THREADS; i++) {
      need(observed.get(i) == i + 1, "view publish order interleaved at index " + i);
    }
  }

  private static void verifyDistinctSessionsRunInParallel() throws Exception {
    Session s1 = new Session("l080-s1", null, Stage.GAME);
    Session s2 = new Session("l080-s2", null, Stage.GAME);
    CountDownLatch bothEntered = new CountDownLatch(2);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<String> f1 =
          pool.submit(
              () ->
                  L080WireSnapshotGuard.withSessionRebuyLock(
                      s1,
                      () -> {
                        bothEntered.countDown();
                        need(bothEntered.await(5, TimeUnit.SECONDS), "distinct sessions blocked each other");
                        return "s1-ok";
                      }));
      Future<String> f2 =
          pool.submit(
              () ->
                  L080WireSnapshotGuard.withSessionRebuyLock(
                      s2,
                      () -> {
                        bothEntered.countDown();
                        need(bothEntered.await(5, TimeUnit.SECONDS), "distinct sessions blocked each other");
                        return "s2-ok";
                      }));
      need("s1-ok".equals(f1.get(10, TimeUnit.SECONDS)), "s1 return mismatch");
      need("s2-ok".equals(f2.get(10, TimeUnit.SECONDS)), "s2 return mismatch");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void verifyLockReleasedOnException() throws Exception {
    Session session = new Session("l080-ex-session", null, Stage.GAME);
    boolean threw = false;
    try {
      L080WireSnapshotGuard.withSessionRebuyLock(
          session,
          () -> {
            throw new IllegalArgumentException("simulated rebuy failure");
          });
    } catch (IllegalArgumentException expected) {
      threw = true;
    }
    need(threw, "expected IllegalArgumentException to propagate");

    String after = L080WireSnapshotGuard.withSessionRebuyLock(session, () -> "recovered");
    need("recovered".equals(after), "lock must be released after exception");
  }

  private static void verifyTransientBusyClassification() {
    need(!L080WireSnapshotGuard.isTransientBusy(null), "null must not be busy");
    need(
        L080WireSnapshotGuard.isTransientBusy(new SQLException("busy", "HY000", 5)),
        "SQLITE_BUSY code 5 must match");
    need(
        L080WireSnapshotGuard.isTransientBusy(new SQLException("locked", "HY000", 6)),
        "SQLITE_LOCKED code 6 must match");
    need(
        L080WireSnapshotGuard.isTransientBusy(new SQLException("snapshot", "HY000", 517)),
        "SQLITE_BUSY_SNAPSHOT (517) must match");
    need(
        L080WireSnapshotGuard.isTransientBusy(
            new IllegalStateException(
                "NPC trade transaction failed",
                new SQLException("[SQLITE_BUSY] The database file is locked (database is locked)"))),
        "wrapped IllegalStateException -> SQLException busy must match");

    RuntimeException outer = new RuntimeException("outer");
    outer.addSuppressed(new SQLException("database table is locked"));
    need(L080WireSnapshotGuard.isTransientBusy(outer), "suppressed busy exception must match");

    // Non-busy errors must return false
    need(
        !L080WireSnapshotGuard.isTransientBusy(new IllegalArgumentException("Item cannot be sold")),
        "IllegalArgumentException must not be classified as busy");
    need(
        !L080WireSnapshotGuard.isTransientBusy(new BusinessRejectionException("Arbitrage guard")),
        "BusinessRejectionException must not be classified as busy");
    need(
        !L080WireSnapshotGuard.isTransientBusy(new SQLException("UNIQUE constraint failed", "23000", 19)),
        "SQLITE_CONSTRAINT (19) must not be classified as busy");

    // Cycle protection in cause/suppressed graph
    RuntimeException cycleA = new RuntimeException("a");
    RuntimeException cycleB = new RuntimeException("b", cycleA);
    cycleA.addSuppressed(cycleB);
    need(!L080WireSnapshotGuard.isTransientBusy(cycleA), "cyclic non-busy graph must terminate cleanly");
    need(!L080WireSnapshotGuard.transientBusyPrompt().isBlank(), "prompt must be non-blank");
  }

  private static void verifyInTransactionSnapshots() throws Exception {
    Path dir = Files.createTempDirectory("l080-guard-snap-");
    try (Database db = new Database(dir.resolve("snap.db").toString(), SoloBalance.VANILLA)) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            """
            CREATE TABLE character_inventory(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              character_id INTEGER NOT NULL,
              tab INTEGER NOT NULL,
              slot_index INTEGER NOT NULL,
              item_row_id INTEGER NOT NULL,
              item_id TEXT NOT NULL,
              grade TEXT,
              stack_count INTEGER NOT NULL,
              equipped INTEGER NOT NULL DEFAULT 0,
              option_choice TEXT
            )
            """);
        st.execute(
            """
            INSERT INTO character_inventory(id,character_id,tab,slot_index,item_row_id,item_id,grade,stack_count,equipped,option_choice)
            VALUES
              (101, 1, 0, 2, 10, 'EQ_Test_Sword_01', 'LEGENDARY', 1, 0, 'optA'),
              (102, 1, 1, 4, 20, 'Consumable_Potion_01', 'RARE', 5, 0, '')
            """);
      }

      try (Connection conn = db.open(); Statement tx = conn.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");
        try {
          DisassembleService.Slot s0 = new DisassembleService.Slot(0, 2);
          DisassembleService.Slot empty = new DisassembleService.Slot(0, 9);
          Map<DisassembleService.Slot, L080WireSnapshotGuard.DisassembleSlotMeta> meta =
              L080WireSnapshotGuard.captureDisassembleMetadataInTx(conn, 1L, List.of(s0, empty));
          need(meta.size() == 1, "expected 1 populated slot in metadata snapshot");
          L080WireSnapshotGuard.DisassembleSlotMeta sword = meta.get(s0);
          need(sword != null && sword.instanceId() == 101L, "instanceId mismatch");
          need("EQ_Test_Sword_01".equals(sword.itemId()), "itemId mismatch");
          need("LEGENDARY".equals(sword.grade()), "grade mismatch");
          need(sword.stackCount() == 1, "stackCount mismatch");

          // Simulate partial sale deduction in the same transaction
          tx.execute("UPDATE character_inventory SET stack_count = 3 WHERE id = 102");
          L080WireSnapshotGuard.SoldSlotSnapshot partial =
              L080WireSnapshotGuard.captureSoldSlotInTx(conn, 1L, 1, 4);
          need(!partial.isEmpty(), "partial sale should retain remaining row");
          need(partial.remainingOrNull().count() == 3, "partial remaining stack should be 3");

          // Simulate full sale deletion in the same transaction
          tx.execute("DELETE FROM character_inventory WHERE id = 101");
          L080WireSnapshotGuard.SoldSlotSnapshot depleted =
              L080WireSnapshotGuard.captureSoldSlotInTx(conn, 1L, 0, 2);
          need(depleted.isEmpty(), "depleted sale slot should be empty");
          tx.execute("COMMIT");
        } catch (Exception e) {
          tx.execute("ROLLBACK");
          throw e;
        }
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception ignored) {
      // Best-effort temp directory cleanup
    }
  }

  private static void need(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
