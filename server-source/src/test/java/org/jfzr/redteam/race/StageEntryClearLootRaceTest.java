// 【模块职责】L084 单局结算首次发布与服务 NPC 注册 32 线程并发回归测试，覆盖 [CONTROL-2]、[CONTROL-3] 与 [VULN-4]。
// 【上游入口与下游输出】直接验证 L084_SettlementPublishGuard 与真实 Session（SessionEncounterActors.questNpcs）在 32 线程并发下的单飞不变量。
// 【线程模型与不变量】32 线程栅栏齐发，严格断言首次结算发布 <= 1、questNpcsRegistered <= 1、异常回退可重试且有界缓存不泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅操作内存会话与隔离闸门实例，不依赖或修改正式数据库与存量业务源码。

package org.jfzr.redteam.race;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.redteam.guards.L084_SettlementPublishGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageEntryClearLootRaceTest {
  private static final int CONCURRENCY = 32;
  private static int checks;

  private StageEntryClearLootRaceTest() {}

  public static void main(String[] args) throws Exception {
    verifyControl2FirstPublishSingleFlight();
    verifyControl3RollbackAndBoundedEviction();
    verifyVuln4ServiceNpcUniquenessUnder32Threads();
    System.out.println("PASS StageEntryClearLootRaceTest checks=" + checks
        + " [CONTROL-2][CONTROL-3][VULN-4]");
  }

  private static void check(boolean condition, String label) {
    checks++;
    if (!condition) {
      throw new AssertionError("FAIL: " + label);
    }
  }

  /**
   * [CONTROL-2] 32 线程并发争抢同一 (characterId, runId) 首次发布与回执落库，仅 1 线程胜出，其余安全回放。
   */
  private static void verifyControl2FirstPublishSingleFlight() throws Exception {
    var guard = new L084_SettlementPublishGuard();
    long characterId = 10001L;
    String runId = "run-l084-control2-001";
    AtomicInteger receiptSaves = new AtomicInteger();
    AtomicInteger replaySkips = new AtomicInteger();
    List<Throwable> errors = new CopyOnWriteArrayList<>();

    runBarrierRace(CONCURRENCY, () -> {
      boolean won = guard.runFirstPublish(characterId, runId, receiptSaves::incrementAndGet);
      if (!won) {
        replaySkips.incrementAndGet();
      }
    }, errors);

    check(errors.isEmpty(), "[CONTROL-2] 32 线程并发首次发布不得抛出任何异常");
    check(receiptSaves.get() == 1, "[CONTROL-2] 同一 (characterId, runId) 回执持久化严格执行 1 次");
    check(replaySkips.get() == CONCURRENCY - 1, "[CONTROL-2] 其余 31 个并发线程走安全回放/跳过路径");
    check(guard.claimFirstPublish(characterId, "run-l084-control2-002"),
        "[CONTROL-2] 不同 runId 不得被前一次结算闸门阻塞");
    check(guard.claimFirstPublish(characterId + 1L, runId),
        "[CONTROL-2] 不同 characterId 不得被其他角色闸门阻塞");
  }

  /**
   * [CONTROL-3] 首次发布保存回执前抛异常时必须回退单飞标志允许重试，且有界缓存满时按 LRU/TTL 淘汰旧 runId。
   */
  private static void verifyControl3RollbackAndBoundedEviction() {
    verifyExceptionRollbackAllowsRetry();
    verifyLruAndTtlBoundedEviction();
    verifyFailClosedInvalidKeys();
  }

  private static void verifyExceptionRollbackAllowsRetry() {
    var guard = new L084_SettlementPublishGuard();
    long characterId = 20002L;
    String runId = "run-l084-control3-retry";
    AtomicInteger savedReceipts = new AtomicInteger();

    boolean threw = false;
    try {
      guard.runFirstPublish(characterId, runId, () -> {
        throw new IllegalStateException("simulated receipt persistence failure");
      });
    } catch (IllegalStateException expected) {
      threw = true;
    }
    check(threw, "[CONTROL-3] 首个线程保存回执前异常应向上抛出");

    boolean retryWon = guard.runFirstPublish(characterId, runId, savedReceipts::incrementAndGet);
    check(retryWon && savedReceipts.get() == 1,
        "[CONTROL-3] 异常回退后重试线程必须胜出并成功保存回执 1 次");
    check(!guard.claimFirstPublish(characterId, runId),
        "[CONTROL-3] 重试落库完成后再次重复发布必须被闸门拦截");

    boolean npcThrew = false;
    try {
      guard.runServiceNpcOnce(characterId, runId, "Sector03", () -> {
        throw new IllegalStateException("simulated npc spawn failure");
      });
    } catch (IllegalStateException expected) {
      npcThrew = true;
    }
    check(npcThrew, "[CONTROL-3] 服务 NPC 注册失败异常应向上抛出");
    check(guard.claimServiceNpcOnce(characterId, runId, "Sector03"),
        "[CONTROL-3] 服务 NPC 异常回退后重试必须成功抢占");
  }

  private static void verifyLruAndTtlBoundedEviction() {
    AtomicLong fakeClockNanos = new AtomicLong(1_000_000_000L);
    long ttlNanos = TimeUnit.SECONDS.toNanos(10);
    var guard = new L084_SettlementPublishGuard(8, ttlNanos, fakeClockNanos::get);

    for (int i = 0; i < 32; i++) {
      fakeClockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(50));
      String runId = "run-lru-" + i;
      check(guard.claimFirstPublish(30003L, runId), "[CONTROL-3] 新 runId 首次发布应胜出: " + runId);
      check(guard.claimServiceNpcOnce(30003L, runId, "Sector03"),
          "[CONTROL-3] 新 runId 服务 NPC 首次注册应胜出: " + runId);
    }
    check(guard.publishCacheSize() <= 8,
        "[CONTROL-3] 首次发布有界缓存必须受限于 maxEntries=8，实际=" + guard.publishCacheSize());
    check(guard.serviceNpcCacheSize() <= 8,
        "[CONTROL-3] 服务 NPC 有界缓存必须受限于 maxEntries=8，实际=" + guard.serviceNpcCacheSize());
    check(!guard.claimFirstPublish(30003L, "run-lru-31"),
        "[CONTROL-3] 最近访问的 run-lru-31 应保留在 LRU 缓存中");
    check(guard.claimFirstPublish(30003L, "run-lru-0"),
        "[CONTROL-3] 最旧的 run-lru-0 已被 LRU 淘汰防止 OOM");

    fakeClockNanos.addAndGet(ttlNanos + TimeUnit.SECONDS.toNanos(1));
    check(guard.claimFirstPublish(30003L, "run-lru-31"),
        "[CONTROL-3] 超过 TTL 后旧 runId 应自然失效允许清理");
  }

  private static void verifyFailClosedInvalidKeys() {
    var guard = new L084_SettlementPublishGuard();
    check(!guard.claimFirstPublish(0L, "run-valid"), "[CONTROL-3] characterId<=0 必须 fail-closed");
    check(!guard.claimFirstPublish(1L, null), "[CONTROL-3] null runId 必须 fail-closed");
    check(!guard.claimFirstPublish(1L, "   "), "[CONTROL-3] blank runId 必须 fail-closed");
    check(!guard.claimServiceNpcOnce(1L, "run-valid", ""), "[CONTROL-3] blank sectorId 必须 fail-closed");
    check(guard.publishCacheSize() == 0 && guard.serviceNpcCacheSize() == 0,
        "[CONTROL-3] 非法键不得污染有界缓存");
  }

  /**
   * [VULN-4] 32 线程并发穿透 StageServiceNpcSync.publish 路径，验证对非线程安全 SessionEncounterActors.questNpcs 的注册严格 <= 1。
   */
  private static void verifyVuln4ServiceNpcUniquenessUnder32Threads() throws Exception {
    var guard = new L084_SettlementPublishGuard();
    long characterId = 40004L;
    String sectorId = "Sector03";
    String quickServiceNpc = "NPC_QuickService_L084";

    for (int round = 0; round < 20; round++) {
      String runId = "run-l084-vuln4-" + round;
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = new Session("l084-session-" + round, channel, Stage.GAME);
        session.dungeonRunId(runId);
        session.combatSector(sectorId);

        AtomicInteger questNpcsRegistered = new AtomicInteger();
        AtomicInteger skipped = new AtomicInteger();
        List<Throwable> errors = new CopyOnWriteArrayList<>();

        runBarrierRace(CONCURRENCY, () -> {
          boolean won = guard.runServiceNpcOnce(characterId, runId, sectorId, () -> {
            int serial = session.stageRoom().combat().nextWaveSerial();
            session.questNpc(serial, quickServiceNpc);
            session.lastServiceNpcKey(characterId + ":" + runId + ":" + sectorId);
            questNpcsRegistered.incrementAndGet();
          });
          if (!won) {
            skipped.incrementAndGet();
          }
        }, errors);

        check(errors.isEmpty(),
            "[VULN-4] round=" + round + " 32 线程并发注册服务 NPC 不得产生并发异常: " + errors);
        check(questNpcsRegistered.get() <= 1 && questNpcsRegistered.get() == 1,
            "[VULN-4] round=" + round + " questNpcsRegistered 必须严格 <= 1，实际="
                + questNpcsRegistered.get());
        check(skipped.get() == CONCURRENCY - 1,
            "[VULN-4] round=" + round + " 其余 31 个并发线程应被单飞闸门拦截");
        check(session.hasQuestNpc(quickServiceNpc),
            "[VULN-4] round=" + round + " 胜出线程应成功向 SessionEncounterActors.questNpcs 注册服务 NPC");
        check((characterId + ":" + runId + ":" + sectorId).equals(session.lastServiceNpcKey()),
            "[VULN-4] round=" + round + " lastServiceNpcKey 应与当前局一致");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void runBarrierRace(int threads, Runnable task, List<Throwable> errors)
      throws InterruptedException {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(threads);
    try {
      for (int i = 0; i < threads; i++) {
        pool.execute(() -> {
          ready.countDown();
          try {
            if (!start.await(5, TimeUnit.SECONDS)) {
              errors.add(new IllegalStateException("race start barrier timeout"));
              return;
            }
            task.run();
          } catch (Throwable failure) {
            errors.add(failure);
          } finally {
            done.countDown();
          }
        });
      }
      check(ready.await(5, TimeUnit.SECONDS), "32 并发工作线程就绪超时");
      start.countDown();
      check(done.await(10, TimeUnit.SECONDS), "32 并发工作线程执行超时");
    } finally {
      pool.shutdownNow();
    }
  }
}
