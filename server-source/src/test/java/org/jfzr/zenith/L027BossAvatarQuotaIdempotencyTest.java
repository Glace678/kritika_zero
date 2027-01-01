/* 【模块职责】验证 BossAvatarEncounterService 开局入口的先加锁判重再扣配额幂等性与并发一致性。
 * 【上游入口与下游输出】独立 main 入口执行重复 sessionId 重试、内存/SQLite 并发重放与配额上限回归，退出码 0 表示全部通过。
 * 【线程模型与不变量】仅使用内存定义与隔离临时 SQLite 库，验证重复 sessionId 永不消耗每日配额且合法上限仍为 3 次。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 startEncounter/startTrackedEncounter 判重或加锁逻辑后须复跑本测试。
 */

package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.zenith.BossAvatarEncounterService;
import org.jfzr.feature.zenith.BossAvatarEncounterService.RoleCombatDefinition;

public final class L027BossAvatarQuotaIdempotencyTest {
  private static final String ENCOUNTER_ID = "Rg08_Ed_RolePlay";
  private static final String CYCLE_KEY = "2027-01-01";

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static BossAvatarEncounterService newService() {
    var def = new RoleCombatDefinition(ENCOUNTER_ID, Map.of("ROLE_ATTACKER_NEAR", "BossSlash"));
    return BossAvatarEncounterService.fromDefinitions(Map.of(ENCOUNTER_ID, def));
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l027-quota-idempotency-");
    try {
      testStartEncounterDuplicateRetryPreservesQuota();
      testTrackedMemoryConcurrentDuplicateReplay();
      testTrackedDbConcurrentDuplicateReplay(tempDir);
      testCrossPlayerConcurrentDuplicateReplay(tempDir);
      testSamePlayerDistinctSessionsCapAtThree(tempDir);
      System.out.println("PASS L027BossAvatarQuotaIdempotencyTest (5/5)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void testStartEncounterDuplicateRetryPreservesQuota() {
    var svc = newService();
    long playerId = 1001L;

    var first = svc.startEncounter("dup-start-1", ENCOUNTER_ID, playerId, 1, 100_000.0);
    check(first.active() && svc.isSessionActive("dup-start-1"), "首次 startEncounter 应成功");

    // 连续重放相同 sessionId 5 次，均必须因重复被拒且不得烧光剩余配额
    for (int i = 0; i < 5; i++) {
      boolean dupRejected = false;
      try {
        svc.startEncounter("dup-start-1", ENCOUNTER_ID, playerId, 1, 100_000.0);
      } catch (IllegalStateException expected) {
        dupRejected = expected.getMessage() != null
            && expected.getMessage().contains("Duplicate boss avatar sessionId");
      }
      check(dupRejected, "第 " + (i + 1) + " 次重复 startEncounter 必须因重复 sessionId 被拒");
    }

    // 剩余 2 次合法配额必须仍可正常开局，第 4 次合法开局被每日上限拒绝
    var second = svc.startEncounter("dup-start-2", ENCOUNTER_ID, playerId, 1, 100_000.0);
    var third = svc.startEncounter("dup-start-3", ENCOUNTER_ID, playerId, 1, 100_000.0);
    check(second.active() && third.active(), "重复重试后剩余 2 次合法 startEncounter 应成功");

    boolean fourthBlocked = false;
    try {
      svc.startEncounter("dup-start-4", ENCOUNTER_ID, playerId, 1, 100_000.0);
    } catch (IllegalStateException expected) {
      fourthBlocked = expected.getMessage() != null
          && expected.getMessage().contains("Daily boss avatar challenge limit reached");
    }
    check(fourthBlocked, "耗尽 3 次配额后第 4 次合法 startEncounter 必须被拒");
  }

  private static void testTrackedMemoryConcurrentDuplicateReplay() throws Exception {
    var svc = newService();
    long playerId = 2001L;
    int[] counts = runConcurrentTrackedReplay(null, svc, playerId, "mem-dup-sid", 8);
    check(counts[0] == 1 && counts[1] == 7 && counts[2] == 0,
        "内存模式并发重放同一 sessionId 应仅成功 1 次且其余 7 次均为重复拒绝，实际="
            + counts[0] + "/" + counts[1] + "/" + counts[2]);
    check(svc.remainingAttempts(playerId, ENCOUNTER_ID, CYCLE_KEY) == 2,
        "内存模式并发重放后剩余配额必须为 2");

    svc.startTrackedEncounter("mem-ok-2", ENCOUNTER_ID, playerId, 1, 100_000.0, CYCLE_KEY);
    svc.startTrackedEncounter("mem-ok-3", ENCOUNTER_ID, playerId, 1, 100_000.0, CYCLE_KEY);
    check(svc.remainingAttempts(playerId, ENCOUNTER_ID, CYCLE_KEY) == 0,
        "第 3 次合法开局后内存配额应归零");
    assertQuotaExhausted(null, svc, playerId, "mem-ok-4");
  }

  private static void testTrackedDbConcurrentDuplicateReplay(Path tempDir) throws Exception {
    var svc = newService();
    long playerId = 3001L;
    String dbPath = tempDir.resolve("l027_idem.db").toString();
    try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      int[] counts = runConcurrentTrackedReplay(db, svc, playerId, "db-dup-sid", 8);
      check(counts[0] == 1 && counts[1] == 7 && counts[2] == 0,
          "SQLite 模式并发重放同一 sessionId 应仅成功 1 次且其余 7 次均为重复拒绝，实际="
              + counts[0] + "/" + counts[1] + "/" + counts[2]);
      check(svc.remainingAttempts(db, playerId, ENCOUNTER_ID, CYCLE_KEY) == 2,
          "SQLite 模式并发重放后 DB 剩余配额必须为 2");

      svc.startTrackedEncounter(db, "db-ok-2", ENCOUNTER_ID, playerId, 1, 100_000.0, CYCLE_KEY);
      svc.startTrackedEncounter(db, "db-ok-3", ENCOUNTER_ID, playerId, 1, 100_000.0, CYCLE_KEY);
      check(svc.remainingAttempts(db, playerId, ENCOUNTER_ID, CYCLE_KEY) == 0,
          "第 3 次合法开局后 DB 配额应归零");
      assertQuotaExhausted(db, svc, playerId, "db-ok-4");
    }
  }

  private static void testCrossPlayerConcurrentDuplicateReplay(Path tempDir) throws Exception {
    var svc = newService();
    int workers = 6;
    String dbPath = tempDir.resolve("l027_cross_player.db").toString();
    try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      ExecutorService pool = Executors.newFixedThreadPool(workers);
      CountDownLatch ready = new CountDownLatch(workers);
      CountDownLatch go = new CountDownLatch(1);
      AtomicInteger ok = new AtomicInteger();
      AtomicInteger dup = new AtomicInteger();
      List<Future<?>> futures = new ArrayList<>();
      try {
        for (int i = 0; i < workers; i++) {
          long pid = 4001L + i;
          futures.add(pool.submit(() -> {
            ready.countDown();
            try {
              go.await();
              svc.startTrackedEncounter(db, "cross-shared-sid", ENCOUNTER_ID, pid, 1, 50_000.0, CYCLE_KEY);
              ok.incrementAndGet();
            } catch (IllegalStateException expected) {
              if (expected.getMessage() != null
                  && expected.getMessage().contains("Duplicate boss avatar sessionId")) {
                dup.incrementAndGet();
              }
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            }
          }));
        }
        ready.await();
        go.countDown();
        for (Future<?> f : futures) {
          f.get();
        }
      } finally {
        pool.shutdownNow();
      }
      check(ok.get() == 1 && dup.get() == workers - 1,
          "跨玩家并发撞车同一 sessionId 应仅 1 人成功其余重复被拒，实际=" + ok.get() + "/" + dup.get());
      int totalConsumed = 0;
      for (int i = 0; i < workers; i++) {
        int rem = svc.remainingAttempts(db, 4001L + i, ENCOUNTER_ID, CYCLE_KEY);
        check(rem == 2 || rem == 3, "每个玩家剩余配额只能是 2 或 3，实际=" + rem);
        totalConsumed += (BossAvatarEncounterService.MAX_DAILY_ATTEMPTS - rem);
      }
      check(totalConsumed == 1, "跨玩家并发重放全局总计仅可扣减 1 次配额，实际=" + totalConsumed);
    }
  }

  private static void testSamePlayerDistinctSessionsCapAtThree(Path tempDir) throws Exception {
    var svc = newService();
    long playerId = 5001L;
    int workers = 8;
    String dbPath = tempDir.resolve("l027_distinct_cap.db").toString();
    try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      ExecutorService pool = Executors.newFixedThreadPool(workers);
      CountDownLatch ready = new CountDownLatch(workers);
      CountDownLatch go = new CountDownLatch(1);
      AtomicInteger ok = new AtomicInteger();
      AtomicInteger blocked = new AtomicInteger();
      List<Future<?>> futures = new ArrayList<>();
      try {
        for (int i = 0; i < workers; i++) {
          String sid = "distinct-sid-" + i;
          futures.add(pool.submit(() -> {
            ready.countDown();
            try {
              go.await();
              svc.startTrackedEncounter(db, sid, ENCOUNTER_ID, playerId, 1, 50_000.0, CYCLE_KEY);
              ok.incrementAndGet();
            } catch (IllegalStateException expected) {
              blocked.incrementAndGet();
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            }
          }));
        }
        ready.await();
        go.countDown();
        for (Future<?> f : futures) {
          f.get();
        }
      } finally {
        pool.shutdownNow();
      }
      check(ok.get() == BossAvatarEncounterService.MAX_DAILY_ATTEMPTS
          && blocked.get() == workers - BossAvatarEncounterService.MAX_DAILY_ATTEMPTS,
          "同玩家并发开启 8 个不同 sessionId 必须恰好放行 3 次，实际=" + ok.get() + "/" + blocked.get());
      check(svc.remainingAttempts(db, playerId, ENCOUNTER_ID, CYCLE_KEY) == 0,
          "3 次成功后 DB 剩余配额应为 0");
    }
  }

  private static int[] runConcurrentTrackedReplay(
      Database db, BossAvatarEncounterService svc, long playerId, String sessionId, int workers)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    CountDownLatch ready = new CountDownLatch(workers);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger ok = new AtomicInteger();
    AtomicInteger dup = new AtomicInteger();
    AtomicInteger other = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < workers; i++) {
        futures.add(pool.submit(() -> {
          ready.countDown();
          try {
            go.await();
            svc.startTrackedEncounter(db, sessionId, ENCOUNTER_ID, playerId, 1, 50_000.0, CYCLE_KEY);
            ok.incrementAndGet();
          } catch (IllegalStateException expected) {
            if (expected.getMessage() != null
                && expected.getMessage().contains("Duplicate boss avatar sessionId")) {
              dup.incrementAndGet();
            } else {
              other.incrementAndGet();
            }
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
        }));
      }
      ready.await();
      go.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    return new int[] {ok.get(), dup.get(), other.get()};
  }

  private static void assertQuotaExhausted(
      Database db, BossAvatarEncounterService svc, long playerId, String sessionId) {
    boolean rejected = false;
    try {
      svc.startTrackedEncounter(db, sessionId, ENCOUNTER_ID, playerId, 1, 100_000.0, CYCLE_KEY);
    } catch (IllegalStateException expected) {
      rejected = expected.getMessage() != null
          && expected.getMessage().contains("Daily boss avatar challenge limit reached");
    }
    check(rejected, "配额耗尽后第 4 次合法开局必须被拒: " + sessionId);
  }

  private static void deleteRecursively(Path path) throws Exception {
    if (!Files.exists(path)) {
      return;
    }
    try (var stream = Files.walk(path)) {
      for (Path p : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
