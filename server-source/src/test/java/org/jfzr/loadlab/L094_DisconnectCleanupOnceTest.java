// 【模块职责】对照复现 c76e293b7 断线清理双闸门重入缺陷，并验证 64 并发断线+顶号竞态与切角边界下的单次执行不变量。
// 【上游入口与下游输出】独立运行于 JDK 21 进程，调用真实 Session 与 L094_DisconnectCleanupOnceGuard 并输出对照指标与断言计数。
// 【线程模型与不变量】通过 CyclicBarrier 同步 64 路并发断线与顶号双线程竞态，验证每连接在线模式清理=1、SQLite 事务=5、觉醒态清理=1。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅做纯内存对照测试，不修改生产库与存量源码；修改 L094_DisconnectCleanupOnceGuard 后须全量复跑。
package org.jfzr.loadlab;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.redteam.guards.L094_DisconnectCleanupOnceGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L094_DisconnectCleanupOnceTest {
  private static final int SQLITE_TX_PER_ONLINE_MODES_CLEANUP = 5;
  private static final int CONCURRENT_CONNECTIONS = 64;
  private static int checks;

  private L094_DisconnectCleanupOnceTest() {}

  public static void main(String[] args) throws Exception {
    testBaselineC76e293b7DualGateReproducesDuplicateCleanup();
    testGuardedDisconnectAndEvictionExecuteStrictlyOnce();
    test64ConcurrentConnectionsDisconnectAndEvictionRace();
    testUnselectedSessionPreservesNoOpAndDoesNotPoisonFutureSelection();
    testCharacterSwitchAllowsFreshCleanupForNewAndReselectedCharacter();
    testInvalidInputsExceptionPropagationAndForget();
    System.out.println("PASS L094_DisconnectCleanupOnceTest checks=" + checks);
  }

  private static void testBaselineC76e293b7DualGateReproducesDuplicateCleanup() {
    Session disconnectSession = newBoundSession("base-disc-1", 10001);
    CleanupCounters disconnectCounters = new CleanupCounters();
    simulateBaselineOnDisconnect(disconnectSession, disconnectCounters);

    assertEquals(2, disconnectCounters.onlineModesCalls.get(), "c76e293b7 正常断线基线应复现 2 次在线模式清理");
    assertEquals(10, disconnectCounters.sqliteTxCalls.get(), "c76e293b7 正常断线基线应复现 10 组 SQLite 写事务");
    assertEquals(3, disconnectCounters.awakeningCalls.get(), "c76e293b7 正常断线基线应复现 3 次觉醒态清理");

    Session evictSession = newBoundSession("base-evict-2", 10002);
    CleanupCounters evictCounters = new CleanupCounters();
    simulateBaselineEviction(evictSession, evictCounters);

    assertEquals(2, evictCounters.onlineModesCalls.get(), "c76e293b7 顶号路径基线应复现 2 次在线模式清理");
    assertEquals(10, evictCounters.sqliteTxCalls.get(), "c76e293b7 顶号路径基线应复现 10 组 SQLite 写事务");
    assertEquals(3, evictCounters.awakeningCalls.get(), "c76e293b7 顶号路径基线应复现 3 次觉醒态清理");
  }

  private static void testGuardedDisconnectAndEvictionExecuteStrictlyOnce() {
    var guard = new L094_DisconnectCleanupOnceGuard();

    Session disconnectSession = newBoundSession("guard-disc-1", 20001);
    CleanupCounters disconnectCounters = new CleanupCounters();
    simulateGuardedOnDisconnect(guard, disconnectSession, true, disconnectCounters);

    assertEquals(1, disconnectCounters.onlineModesCalls.get(), "胶囊封装后正常断线在线模式清理应恒为 1 次");
    assertEquals(5, disconnectCounters.sqliteTxCalls.get(), "胶囊封装后正常断线 SQLite 写事务应恒为 5 组");
    assertEquals(1, disconnectCounters.awakeningCalls.get(), "胶囊封装后正常断线觉醒态清理应恒为 1 次");
    assertTrue(guard.isOnlineModesCleaned(disconnectSession), "断线后应标记在线模式已清理");
    assertTrue(guard.isAwakeningCleared(disconnectSession), "断线后应标记觉醒态已清理");

    Session evictSession = newBoundSession("guard-evict-2", 20002);
    CleanupCounters evictCounters = new CleanupCounters();
    simulateGuardedEviction(guard, evictSession, evictCounters);
    simulateGuardedOnDisconnect(guard, evictSession, true, evictCounters);

    assertEquals(1, evictCounters.onlineModesCalls.get(), "顶号后再触发断线在线模式清理仍恒为 1 次");
    assertEquals(5, evictCounters.sqliteTxCalls.get(), "顶号后再触发断线 SQLite 写事务仍恒为 5 组");
    assertEquals(1, evictCounters.awakeningCalls.get(), "顶号后再触发断线觉醒态清理仍恒为 1 次");

    Session nonPersistSession = newBoundSession("guard-nopersist-3", 20003);
    CleanupCounters nonPersistCounters = new CleanupCounters();
    simulateGuardedOnDisconnect(guard, nonPersistSession, false, nonPersistCounters);
    assertEquals(0, nonPersistCounters.onlineModesCalls.get(), "非共享态持有者不应触发在线模式写库清理");
    assertEquals(1, nonPersistCounters.awakeningCalls.get(), "非共享态持有者仍应执行 1 次觉醒态本地清理");
  }

  private static void test64ConcurrentConnectionsDisconnectAndEvictionRace() throws Exception {
    var guard = new L094_DisconnectCleanupOnceGuard();
    Session[] sessions = new Session[CONCURRENT_CONNECTIONS];
    CleanupCounters[] counters = new CleanupCounters[CONCURRENT_CONNECTIONS];
    for (int i = 0; i < CONCURRENT_CONNECTIONS; i++) {
      sessions[i] = newBoundSession("race-conn-" + i, 30001 + i);
      counters[i] = new CleanupCounters();
    }

    int totalTasks = CONCURRENT_CONNECTIONS * 2;
    CyclicBarrier barrier = new CyclicBarrier(totalTasks);
    ExecutorService pool = Executors.newFixedThreadPool(totalTasks);
    try {
      List<Future<?>> futures = new ArrayList<>(totalTasks);
      for (int i = 0; i < CONCURRENT_CONNECTIONS; i++) {
        final int idx = i;
        futures.add(
            pool.submit(
                () -> {
                  awaitBarrier(barrier);
                  simulateGuardedOnDisconnect(guard, sessions[idx], true, counters[idx]);
                }));
        futures.add(
            pool.submit(
                () -> {
                  awaitBarrier(barrier);
                  simulateGuardedEviction(guard, sessions[idx], counters[idx]);
                }));
      }
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }

    int totalOnlineModes = 0;
    int totalSqliteTx = 0;
    int totalAwakening = 0;
    for (int i = 0; i < CONCURRENT_CONNECTIONS; i++) {
      assertEquals(1, counters[i].onlineModesCalls.get(), "连接 #" + i + " 在线模式清理计数必须恒为 1");
      assertEquals(5, counters[i].sqliteTxCalls.get(), "连接 #" + i + " SQLite 写事务必须恒为 5");
      assertEquals(1, counters[i].awakeningCalls.get(), "连接 #" + i + " 觉醒态清理计数必须恒为 1");
      totalOnlineModes += counters[i].onlineModesCalls.get();
      totalSqliteTx += counters[i].sqliteTxCalls.get();
      totalAwakening += counters[i].awakeningCalls.get();
    }
    assertEquals(CONCURRENT_CONNECTIONS, totalOnlineModes, "64 并发总在线模式清理次数应为 64");
    assertEquals(CONCURRENT_CONNECTIONS * SQLITE_TX_PER_ONLINE_MODES_CLEANUP, totalSqliteTx, "64 并发总 SQLite 事务应为 320");
    assertEquals(CONCURRENT_CONNECTIONS, totalAwakening, "64 并发总觉醒态清理次数应为 64");
  }

  private static void testUnselectedSessionPreservesNoOpAndDoesNotPoisonFutureSelection() {
    var guard = new L094_DisconnectCleanupOnceGuard();
    Session session = new Session("unselected-1", null, Stage.GAME);
    CleanupCounters counters = new CleanupCounters();

    boolean ranOnlineBeforeSelect =
        guard.runOnlineModesCleanupOnce(session, () -> runOnlineModesWithAwakening(guard, session, counters));
    boolean ranAwakeningBeforeSelect =
        guard.clearAwakeningOnce(session, counters.awakeningCalls::incrementAndGet);

    assertTrue(!ranOnlineBeforeSelect, "未选角会话(characterId <= 0)在线模式清理应空操作返回 false");
    assertTrue(!ranAwakeningBeforeSelect, "未选角会话(characterId <= 0)觉醒态清理应空操作返回 false");
    assertEquals(0, counters.onlineModesCalls.get(), "未选角会话不应执行在线模式清理");
    assertEquals(0, counters.awakeningCalls.get(), "未选角会话不应执行觉醒态清理");
    assertEquals(0, guard.trackedSessionCount(), "未选角空操作不应污染弱引用跟踪表");

    session.characterId(40001);
    simulateGuardedOnDisconnect(guard, session, true, counters);
    assertEquals(1, counters.onlineModesCalls.get(), "后续选角后断线应正常执行 1 次在线模式清理");
    assertEquals(1, counters.awakeningCalls.get(), "后续选角后断线应正常执行 1 次觉醒态清理");
  }

  private static void testCharacterSwitchAllowsFreshCleanupForNewAndReselectedCharacter() {
    var guard = new L094_DisconnectCleanupOnceGuard();
    Session session = newBoundSession("switch-sess-1", 50001);
    CleanupCounters counters = new CleanupCounters();

    assertTrue(
        guard.runOnlineModesCleanupOnce(session, () -> runOnlineModesWithAwakening(guard, session, counters)),
        "角色 A 首次清理应执行");
    assertTrue(
        !guard.runOnlineModesCleanupOnce(session, () -> runOnlineModesWithAwakening(guard, session, counters)),
        "角色 A 重复清理应被拦截");

    // 场景 1: 同一 Session 切换到不同角色 B（无需额外钩子即可按 characterId 变化放行）
    session.characterId(50002);
    assertTrue(
        guard.runOnlineModesCleanupOnce(session, () -> runOnlineModesWithAwakening(guard, session, counters)),
        "切换到角色 B 后断线必须能重新执行 1 次清理");
    assertTrue(
        !guard.runOnlineModesCleanupOnce(session, () -> runOnlineModesWithAwakening(guard, session, counters)),
        "角色 B 的第二次重复清理必须被拦截");

    // 场景 2: 同一 Session 退回选角（resetCharacterRuntimeState）后重选同一角色 B（B -> -1 -> B）
    session.characterId(-1);
    guard.resetForCharacterSwitch(session);
    session.characterId(50002);
    assertTrue(
        guard.runOnlineModesCleanupOnce(session, () -> runOnlineModesWithAwakening(guard, session, counters)),
        "resetCharacterRuntimeState 后重选同一角色 B 必须能重新触发 1 次清理");
    assertTrue(
        !guard.clearAwakeningOnce(session, counters.awakeningCalls::incrementAndGet),
        "角色 B 新代次觉醒态已被在线模式清理内部执行过，不应重复执行");

    assertEquals(3, counters.onlineModesCalls.get(), "三次角色生命周期应精确各清理 1 次（共 3 次）");
    assertEquals(3, counters.awakeningCalls.get(), "三次角色生命周期觉醒态应精确各清理 1 次（共 3 次）");
  }

  private static void testInvalidInputsExceptionPropagationAndForget() {
    var guard = new L094_DisconnectCleanupOnceGuard();
    Session session = newBoundSession("edge-sess-1", 60001);

    boolean rejectedNullOnline = false;
    try {
      guard.runOnlineModesCleanupOnce(session, null);
    } catch (NullPointerException expected) {
      rejectedNullOnline = true;
    }
    assertTrue(rejectedNullOnline, "null cleanup 应抛出 NullPointerException");
    assertTrue(!guard.isOnlineModesCleaned(session), "参数校验失败不得提前消耗在线模式清理标记");

    boolean rejectedNullAwakening = false;
    try {
      guard.clearAwakeningOnce(session, null);
    } catch (NullPointerException expected) {
      rejectedNullAwakening = true;
    }
    assertTrue(rejectedNullAwakening, "null clear 应抛出 NullPointerException");
    assertTrue(!guard.isAwakeningCleared(session), "参数校验失败不得提前消耗觉醒态清理标记");

    boolean propagatedError = false;
    try {
      guard.clearAwakeningOnce(
          session,
          () -> {
            throw new AssertionError("simulated fatal error");
          });
    } catch (AssertionError expected) {
      propagatedError = "simulated fatal error".equals(expected.getMessage());
    }
    assertTrue(propagatedError, "Error 级致命异常必须原样透传");

    assertEquals(1, guard.trackedSessionCount(), "活跃会话跟踪计数应为 1");
    assertTrue(guard.forget(session), "forget 应成功移除已跟踪会话");
    assertEquals(0, guard.trackedSessionCount(), "forget 后活跃会话跟踪计数应归零");
  }

  private static Session newBoundSession(String id, int characterId) {
    Session session = new Session(id, null, Stage.GAME);
    session.characterId(characterId);
    return session;
  }

  /** 复现 c76e293b7 GameHandler.onDisconnect(L1304-L1312) + SessionGatewayRouter.detachCharacterRuntime(L455-L486)。 */
  private static void simulateBaselineOnDisconnect(Session session, CleanupCounters counters) {
    boolean shouldCleanSharedState = session.tryMarkSharedStateCleaned();
    if (shouldCleanSharedState) {
      runBaselineOnlineModes(session, counters);
    }
    simulateBaselineDetach(session, shouldCleanSharedState, counters);
  }

  /** 复现 c76e293b7 GameHandler.cleanEvictedSharedState(L566-L580) + unbindActiveCharacter(L510-L514)。 */
  private static void simulateBaselineEviction(Session session, CleanupCounters counters) {
    if (!session.tryMarkSharedStateCleaned()) {
      return;
    }
    runBaselineOnlineModes(session, counters);
    synchronized (session.detachLock()) {
      simulateBaselineDetach(session, true, counters);
      session.characterId(-1);
    }
  }

  private static void simulateBaselineDetach(
      Session session, boolean persistSharedState, CleanupCounters counters) {
    synchronized (session.detachLock()) {
      if (persistSharedState && session.tryClaimCharacterDetach()) {
        runBaselineOnlineModes(session, counters);
      }
      if (session.characterId() > 0) {
        counters.awakeningCalls.incrementAndGet();
      }
    }
  }

  private static void runBaselineOnlineModes(Session session, CleanupCounters counters) {
    if (session.characterId() <= 0) {
      return;
    }
    counters.onlineModesCalls.incrementAndGet();
    counters.sqliteTxCalls.addAndGet(SQLITE_TX_PER_ONLINE_MODES_CLEANUP);
    counters.awakeningCalls.incrementAndGet();
  }

  /** 模拟接入 L094_DisconnectCleanupOnceGuard 后的 GameHandler.onDisconnect + SessionGatewayRouter.detachCharacterRuntime。 */
  private static void simulateGuardedOnDisconnect(
      L094_DisconnectCleanupOnceGuard guard,
      Session session,
      boolean owned,
      CleanupCounters counters) {
    boolean shouldCleanSharedState = owned && session.tryMarkSharedStateCleaned();
    if (shouldCleanSharedState) {
      guard.runOnlineModesCleanupOnce(session, () -> runOnlineModesWithAwakening(guard, session, counters));
    }
    simulateGuardedDetach(guard, session, shouldCleanSharedState, counters);
  }

  /** 模拟接入 L094_DisconnectCleanupOnceGuard 后的 GameHandler.cleanEvictedSharedState + unbindActiveCharacter。 */
  private static void simulateGuardedEviction(
      L094_DisconnectCleanupOnceGuard guard, Session session, CleanupCounters counters) {
    if (!session.tryMarkSharedStateCleaned()) {
      return;
    }
    guard.runOnlineModesCleanupOnce(session, () -> runOnlineModesWithAwakening(guard, session, counters));
    synchronized (session.detachLock()) {
      simulateGuardedDetach(guard, session, true, counters);
      session.characterId(-1);
    }
  }

  private static void simulateGuardedDetach(
      L094_DisconnectCleanupOnceGuard guard,
      Session session,
      boolean persistSharedState,
      CleanupCounters counters) {
    synchronized (session.detachLock()) {
      if (persistSharedState && session.tryClaimCharacterDetach()) {
        guard.runOnlineModesCleanupOnce(session, () -> runOnlineModesWithAwakening(guard, session, counters));
      }
      guard.clearAwakeningOnce(session, counters.awakeningCalls::incrementAndGet);
    }
  }

  private static void runOnlineModesWithAwakening(
      L094_DisconnectCleanupOnceGuard guard, Session session, CleanupCounters counters) {
    counters.onlineModesCalls.incrementAndGet();
    counters.sqliteTxCalls.addAndGet(SQLITE_TX_PER_ONLINE_MODES_CLEANUP);
    guard.clearAwakeningOnce(session, counters.awakeningCalls::incrementAndGet);
  }

  private static void awaitBarrier(CyclicBarrier barrier) {
    try {
      barrier.await();
    } catch (Exception ex) {
      throw new RuntimeException(ex);
    }
  }

  private static void assertTrue(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    checks++;
    if (expected == null ? actual != null : !expected.equals(actual)) {
      throw new AssertionError(
          "Assertion failed: " + message + " expected=" + expected + " actual=" + actual);
    }
  }

  private static final class CleanupCounters {
    private final AtomicInteger onlineModesCalls = new AtomicInteger();
    private final AtomicInteger sqliteTxCalls = new AtomicInteger();
    private final AtomicInteger awakeningCalls = new AtomicInteger();
  }
}
