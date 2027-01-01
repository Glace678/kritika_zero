/* 【模块职责】验证 L016ScriptedExpiryClearHook 的先清怪后到期补开门、多对象并发/先后到期、存活怪不误开及代次隔离。
 * 【上游入口与下游输出】独立可运行回归测试，直接调用 L016ScriptedExpiryClearHook 公开契约并校验模拟协议状态。
 * 【线程模型与不变量】并发用例通过 CountDownLatch 对齐 16 线程同时到期竞态，并验证事件循环单线程派发。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅依赖 JDK 21 与 server.jar，不写数据库、不触碰禁区业务文件。
 */

package org.jfzr.expansion;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.expansion.l016.L016ScriptedExpiryClearHook;
import org.jfzr.expansion.l016.L016ScriptedExpiryClearHook.SectorContextKey;

public final class L016ScriptedExpiryClearHookTest {
  private L016ScriptedExpiryClearHookTest() {}

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }

  private static void assertEquals(int expected, int actual, String message) {
    if (expected != actual) {
      throw new AssertionError("断言失败: " + message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static final class SectorDoorHarness {
    final Set<String> clearedSectors = ConcurrentHashMap.newKeySet();
    final AtomicInteger livingHostiles;
    final AtomicInteger remainingScriptedObjects;
    final AtomicInteger probeCalls = new AtomicInteger();
    final AtomicInteger sectorClearPackets = new AtomicInteger();
    final AtomicInteger warpGatePackets = new AtomicInteger();
    final String sectorKey;

    SectorDoorHarness(String stageId, String sectorId, int hostiles, int scriptedObjects) {
      this.sectorKey = stageId + "/" + sectorId;
      this.livingHostiles = new AtomicInteger(hostiles);
      this.remainingScriptedObjects = new AtomicInteger(scriptedObjects);
    }

    boolean isTimelineBlocked() {
      return remainingScriptedObjects.get() > 0;
    }

    boolean isAlreadyCleared() {
      return clearedSectors.contains(sectorKey);
    }

    void runClearProbe() {
      probeCalls.incrementAndGet();
      if (isTimelineBlocked() || livingHostiles.get() > 0) {
        return;
      }
      if (clearedSectors.add(sectorKey)) {
        sectorClearPackets.incrementAndGet();
        warpGatePackets.incrementAndGet();
      }
    }
  }

  private static void testClearedHostilesThenSingleExpiryOpensGateOnce() {
    var key = new SectorContextKey("Stage01", "Sector01", 1L);
    var harness = new SectorDoorHarness("Stage01", "Sector01", 0, 1);
    var hook = new L016ScriptedExpiryClearHook(
        key, harness::isTimelineBlocked, harness::isAlreadyCleared, harness::runClearProbe);

    harness.remainingScriptedObjects.set(0);
    assertTrue(hook.onTimelineChanged(key), "先清怪后脚本对象到期应触发补探针");
    assertEquals(1, harness.probeCalls.get(), "清场探针应执行 1 次");
    assertEquals(1, harness.sectorClearPackets.get(), "应下发单次 0x3D5E SectorClear");
    assertEquals(1, harness.warpGatePackets.get(), "应下发单次 0x43D1 EnableWarpGate");
    assertTrue(harness.clearedSectors.contains("Stage01/Sector01"), "扇区应记入 clearedSectors()");
    assertTrue(hook.isTriggered(key), "当前代次应标记为已触发");

    assertTrue(!hook.onTimelineChanged(key), "同代次重复回调不得再次触发");
    assertEquals(1, harness.sectorClearPackets.get(), "重复回调不得重复下发 0x3D5E");
    assertEquals(1, harness.warpGatePackets.get(), "重复回调不得重复下发 0x43D1");
  }

  private static void testMultipleScriptedObjectsExpireSequentially() {
    var key = new SectorContextKey("Stage02", "Sector02", 3L);
    var harness = new SectorDoorHarness("Stage02", "Sector02", 0, 3);
    var hook = new L016ScriptedExpiryClearHook(
        key, harness::isTimelineBlocked, harness::isAlreadyCleared, harness::runClearProbe);

    harness.remainingScriptedObjects.decrementAndGet();
    assertTrue(!hook.onTimelineChanged(key), "第 1 个脚本对象到期时仍有 2 个阻塞，不得触发");
    assertEquals(0, harness.probeCalls.get(), "阻塞未解除时探针计数应为 0");

    harness.remainingScriptedObjects.decrementAndGet();
    assertTrue(!hook.onTimelineChanged(key), "第 2 个脚本对象到期时仍有 1 个阻塞，不得触发");
    assertEquals(0, harness.probeCalls.get(), "阻塞未解除时探针计数应为 0");

    harness.remainingScriptedObjects.decrementAndGet();
    assertTrue(hook.onTimelineChanged(key), "最后一个脚本对象到期后应触发补探针");
    assertEquals(1, harness.probeCalls.get(), "全部到期后应仅触发 1 次探针");
    assertEquals(1, harness.sectorClearPackets.get(), "应下发单次 0x3D5E");
    assertEquals(1, harness.warpGatePackets.get(), "应下发单次 0x43D1");
    assertTrue(harness.clearedSectors.contains("Stage02/Sector02"), "扇区应记入 clearedSectors()");
  }

  private static void testMultipleScriptedObjectsExpireConcurrently() throws Exception {
    int threads = 16;
    var key = new SectorContextKey("Stage03", "Sector01", 7L);
    var harness = new SectorDoorHarness("Stage03", "Sector01", 0, 2);
    var hook = new L016ScriptedExpiryClearHook(
        key, harness::isTimelineBlocked, harness::isAlreadyCleared, harness::runClearProbe);

    harness.remainingScriptedObjects.set(0);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    var ready = new CountDownLatch(threads);
    var start = new CountDownLatch(1);
    var done = new CountDownLatch(threads);
    var winners = new AtomicInteger();

    try {
      for (int i = 0; i < threads; i++) {
        pool.execute(() -> {
          ready.countDown();
          try {
            start.await();
            if (hook.onTimelineChanged("Stage03", "Sector01", 7L)) {
              winners.incrementAndGet();
            }
          } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("并发测试线程被中断", ex);
          } finally {
            done.countDown();
          }
        });
      }
      assertTrue(ready.await(5, TimeUnit.SECONDS), "并发线程未按时就绪");
      start.countDown();
      assertTrue(done.await(5, TimeUnit.SECONDS), "并发回调未按时完成");
    } finally {
      pool.shutdownNow();
    }

    assertEquals(1, winners.get(), "16 线程并发到期时严格仅允许 1 个线程触发补探针");
    assertEquals(1, harness.probeCalls.get(), "并发到期时补探针应仅执行 1 次");
    assertEquals(1, harness.sectorClearPackets.get(), "并发到期不得重复下发 0x3D5E");
    assertEquals(1, harness.warpGatePackets.get(), "并发到期不得重复下发 0x43D1");
  }

  private static void testLivingHostilesAtExpiryDoNotOpenGate() {
    var key = new SectorContextKey("Stage04", "Sector01", 2L);
    var harness = new SectorDoorHarness("Stage04", "Sector01", 2, 1);
    var hook = new L016ScriptedExpiryClearHook(
        key, harness::isTimelineBlocked, harness::isAlreadyCleared, harness::runClearProbe);

    harness.remainingScriptedObjects.set(0);
    assertTrue(hook.onTimelineChanged(key), "阻塞解除后应执行一次补探针核验");
    assertEquals(1, harness.probeCalls.get(), "补探针应执行 1 次");
    assertEquals(0, harness.sectorClearPackets.get(), "仍有敌对怪存活时不得下发 0x3D5E");
    assertEquals(0, harness.warpGatePackets.get(), "仍有敌对怪存活时不得下发 0x43D1");
    assertTrue(!harness.clearedSectors.contains("Stage04/Sector01"), "仍有怪时不得记入 clearedSectors()");

    harness.livingHostiles.set(0);
    harness.runClearProbe();
    assertEquals(1, harness.sectorClearPackets.get(), "击杀最后一只怪后走既有路径正常下发 0x3D5E");
    assertEquals(1, harness.warpGatePackets.get(), "击杀最后一只怪后走既有路径正常下发 0x43D1");
    assertTrue(!hook.onTimelineChanged(key), "已开门后的残留回调不得重复触发");
    assertEquals(1, harness.warpGatePackets.get(), "不得重复开门");
  }

  private static void testAlreadyClearedSectorNeverFiresProbe() {
    var key = new SectorContextKey("Stage05", "Sector01", 5L);
    var harness = new SectorDoorHarness("Stage05", "Sector01", 0, 1);
    harness.clearedSectors.add("Stage05/Sector01");
    var hook = new L016ScriptedExpiryClearHook(
        key, harness::isTimelineBlocked, harness::isAlreadyCleared, harness::runClearProbe);

    harness.remainingScriptedObjects.set(0);
    assertTrue(!hook.onTimelineChanged(key), "已开门扇区不得触发补探针");
    assertEquals(0, harness.probeCalls.get(), "已开门扇区探针调用次数必须为 0");
    assertEquals(0, harness.sectorClearPackets.get(), "已开门扇区不得重复发 0x3D5E");
    assertEquals(0, harness.warpGatePackets.get(), "已开门扇区不得重复发 0x43D1");
  }

  private static void testSectorSwitchAndInvalidateBlockStaleGeneration() {
    var oldKey = new SectorContextKey("Stage06", "Sector01", 10L);
    var newKey = new SectorContextKey("Stage06", "Sector02", 11L);
    var oldHarness = new SectorDoorHarness("Stage06", "Sector01", 0, 1);
    var newHarness = new SectorDoorHarness("Stage06", "Sector02", 0, 1);

    var hook = new L016ScriptedExpiryClearHook();
    hook.bind(oldKey, oldHarness::isTimelineBlocked, oldHarness::isAlreadyCleared, oldHarness::runClearProbe);

    hook.bind(newKey, newHarness::isTimelineBlocked, newHarness::isAlreadyCleared, newHarness::runClearProbe);
    oldHarness.remainingScriptedObjects.set(0);
    assertTrue(!hook.onTimelineChanged(oldKey), "切区后旧代次定时器回调必须被代次锁拦截");
    assertEquals(0, oldHarness.probeCalls.get(), "旧扇区探针不得执行");
    assertEquals(0, newHarness.probeCalls.get(), "新扇区不得被旧代次回调误开门");

    hook.invalidate();
    newHarness.remainingScriptedObjects.set(0);
    assertTrue(!hook.onTimelineChanged(newKey), "invalidate 后当前代次延迟回调必须被拦截");
    assertTrue(!hook.onTimelineChanged(), "invalidate 后无参回调也必须返回 false");
    assertEquals(0, newHarness.probeCalls.get(), "重置后探针不得执行");
  }

  private static void testTransitionFromUnblockedThenArmedThenExpired() {
    var key = new SectorContextKey("Stage07", "Sector01", 1L);
    var blocked = new AtomicBoolean(false);
    var probes = new AtomicInteger();
    var hook = new L016ScriptedExpiryClearHook(key, blocked::get, probes::incrementAndGet);

    assertTrue(!hook.onTimelineChanged(key), "从未进入阻塞态时不得误触发补探针");
    assertEquals(0, probes.get(), "未经历阻塞态探针次数应为 0");

    blocked.set(true);
    assertTrue(!hook.onTimelineChanged(key), "脚本对象入场进入阻塞态时记录阻塞而不触发");
    assertEquals(0, probes.get(), "仍在阻塞态时探针次数应为 0");

    blocked.set(false);
    assertTrue(hook.onTimelineChanged(key), "由阻塞态转为解除后应触发 1 次补探针");
    assertEquals(1, probes.get(), "解除阻塞后探针次数应为 1");
  }

  private static void testExecutorDispatchRoutesToEventLoopThread() throws Exception {
    var key = new SectorContextKey("Stage08", "Sector01", 9L);
    var blocked = new AtomicBoolean(true);
    var executedThread = new AtomicReference<String>();
    var done = new CountDownLatch(1);
    ExecutorService eventLoop = Executors.newSingleThreadExecutor(r -> new Thread(r, "l016-event-loop"));

    try {
      Runnable routedProbe = L016ScriptedExpiryClearHook.onExecutor(eventLoop, () -> {
        executedThread.set(Thread.currentThread().getName());
        done.countDown();
      });
      var hook = new L016ScriptedExpiryClearHook(key, blocked::get, routedProbe);

      blocked.set(false);
      assertTrue(hook.onTimelineChanged(key), "解除阻塞应成功投递任务至事件循环");
      assertTrue(done.await(5, TimeUnit.SECONDS), "事件循环任务未按时执行");
      assertTrue("l016-event-loop".equals(executedThread.get()), "清场探针必须在目标事件循环线程执行");
    } finally {
      eventLoop.shutdownNow();
    }
  }

  private static void testMultiWaveRearmTriggersSecondWaveExpiryAfterHostilesCleared() {
    var key = new SectorContextKey("Stage09", "Sector01", 12L);
    var harness = new SectorDoorHarness("Stage09", "Sector01", 2, 1);
    var hook = new L016ScriptedExpiryClearHook(
        key, harness::isTimelineBlocked, harness::isAlreadyCleared, harness::runClearProbe);

    // 波次 1 到期时仍有敌对怪存活：派发第 1 次探针但不清场、不开门
    harness.remainingScriptedObjects.set(0);
    assertTrue(hook.onTimelineChanged(key), "波次 1 阻塞解除应派发第 1 次补探针");
    assertEquals(1, harness.probeCalls.get(), "波次 1 探针应执行 1 次");
    assertEquals(0, harness.sectorClearPackets.get(), "仍有敌对怪时不得下发 0x3D5E");
    assertEquals(0, harness.warpGatePackets.get(), "仍有敌对怪时不得下发 0x43D1");
    assertTrue(!harness.clearedSectors.contains("Stage09/Sector01"), "波次 1 未清场不得记入 clearedSectors()");
    assertTrue(!hook.onTimelineChanged(key), "波次 1 解除后的重复回调不得重发探针");
    assertEquals(1, harness.probeCalls.get(), "重复回调不得增加探针次数");

    // 波次 2 引入新脚本对象重新武装边沿检测器，随后清光敌对怪并等待波次 2 到期
    harness.remainingScriptedObjects.set(1);
    assertTrue(!hook.onTimelineChanged(key), "波次 2 脚本对象入场重新武装阻塞态而不触发");
    harness.livingHostiles.set(0);
    harness.remainingScriptedObjects.set(0);
    assertTrue(hook.onTimelineChanged(key), "波次 2 脚本对象到期解除阻塞应重新触发第 2 次补探针");
    assertEquals(2, harness.probeCalls.get(), "两波次解除阻塞应累计触发 2 次探针");
    assertEquals(1, harness.sectorClearPackets.get(), "波次 2 清场后应严格下发单次 0x3D5E");
    assertEquals(1, harness.warpGatePackets.get(), "波次 2 清场后应严格下发单次 0x43D1");
    assertTrue(harness.clearedSectors.contains("Stage09/Sector01"), "波次 2 清场后应记入 clearedSectors()");

    // 终态门禁：即使后续再次出现阻塞/解除波动也必须永久拦截
    harness.remainingScriptedObjects.set(1);
    assertTrue(!hook.onTimelineChanged(key), "已清扇区终态门禁应拦截后续重装尝试");
    harness.remainingScriptedObjects.set(0);
    assertTrue(!hook.onTimelineChanged(key), "已清扇区终态门禁应永久拦截后续回调");
    assertEquals(2, harness.probeCalls.get(), "终态门禁生效后不得再次调用探针");
    assertEquals(1, harness.sectorClearPackets.get(), "终态门禁生效后不得重复下发 0x3D5E");
    assertEquals(1, harness.warpGatePackets.get(), "终态门禁生效后不得重复下发 0x43D1");
  }

  private static int runConcurrentTimelineChanged(
      L016ScriptedExpiryClearHook hook, String stageId, String sectorId, long generation, int threads)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    var ready = new CountDownLatch(threads);
    var start = new CountDownLatch(1);
    var done = new CountDownLatch(threads);
    var winners = new AtomicInteger();

    try {
      for (int i = 0; i < threads; i++) {
        pool.execute(() -> {
          ready.countDown();
          try {
            start.await();
            if (hook.onTimelineChanged(stageId, sectorId, generation)) {
              winners.incrementAndGet();
            }
          } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("并发测试线程被中断", ex);
          } finally {
            done.countDown();
          }
        });
      }
      assertTrue(ready.await(5, TimeUnit.SECONDS), "并发线程未按时就绪");
      start.countDown();
      assertTrue(done.await(5, TimeUnit.SECONDS), "并发回调未按时完成");
    } finally {
      pool.shutdownNow();
    }
    return winners.get();
  }

  private static void testSpuriousNonRetiringCallbackAndSecondWaveConcurrentExpiry() throws Exception {
    var key = new SectorContextKey("Stage10", "Sector01", 15L);
    var harness = new SectorDoorHarness("Stage10", "Sector01", 1, 1);
    var hook = new L016ScriptedExpiryClearHook(
        key, harness::isTimelineBlocked, harness::isAlreadyCleared, harness::runClearProbe);

    // 模拟 R4 PR #1754：retireScriptedActor 返回 false 仍移除计时器并触发 changed.run()
    harness.remainingScriptedObjects.set(0);
    assertTrue(hook.onTimelineChanged(key), "前序非清场边沿消耗应正常派发第 1 次探针");
    assertEquals(1, harness.probeCalls.get(), "前序非清场回调应执行 1 次探针");
    assertEquals(0, harness.sectorClearPackets.get(), "前序非清场回调不得下发 0x3D5E");
    assertEquals(0, harness.warpGatePackets.get(), "前序非清场回调不得下发 0x43D1");
    assertTrue(!hook.onTimelineChanged(key), "非清场边沿消耗后的重复回调不得重发");

    // 后续波次重新引入脚本对象并清光敌对怪，再以 16 线程并发触发到期回调
    harness.remainingScriptedObjects.set(2);
    assertTrue(!hook.onTimelineChanged(key), "后续波次入场应重新武装边沿检测器");
    harness.livingHostiles.set(0);
    harness.remainingScriptedObjects.set(0);

    int winners = runConcurrentTimelineChanged(hook, "Stage10", "Sector01", 15L, 16);
    assertEquals(1, winners, "二次波次 16 线程并发到期时严格仅允许 1 个线程胜出 CAS");
    assertEquals(2, harness.probeCalls.get(), "二次波次并发到期后累计探针次数应为 2");
    assertEquals(1, harness.sectorClearPackets.get(), "二次波次并发到期应仅下发单次 0x3D5E");
    assertEquals(1, harness.warpGatePackets.get(), "二次波次并发到期应仅下发单次 0x43D1");
    assertTrue(harness.clearedSectors.contains("Stage10/Sector01"), "二次波次清场后应记入 clearedSectors()");
    assertTrue(!hook.onTimelineChanged(key), "清场后残留回调必须被终态门禁拦截");
  }

  public static void main(String[] args) throws Exception {
    testClearedHostilesThenSingleExpiryOpensGateOnce();
    testMultipleScriptedObjectsExpireSequentially();
    testMultipleScriptedObjectsExpireConcurrently();
    testLivingHostilesAtExpiryDoNotOpenGate();
    testAlreadyClearedSectorNeverFiresProbe();
    testSectorSwitchAndInvalidateBlockStaleGeneration();
    testTransitionFromUnblockedThenArmedThenExpired();
    testExecutorDispatchRoutesToEventLoopThread();
    testMultiWaveRearmTriggersSecondWaveExpiryAfterHostilesCleared();
    testSpuriousNonRetiringCallbackAndSecondWaveConcurrentExpiry();
    System.out.println("L016_SCRIPTED_EXPIRY_CLEAR_HOOK_TEST passed (10/10 cases)");
  }
}
