/* 【模块职责】验证 L056_LoadingGateHardeningGuard 全周期过图门禁、727 全表白名单边界与 20 秒超时 fail-closed 行为。
 * 【上游入口与下游输出】直接反射核对 GameHandler 分派表并驱动胶囊状态机；零网络、零数据库依赖，失败抛 AssertionError。
 * 【线程模型与不变量】单进程确定性虚拟时钟执行；不得修改存量路由器或放宽任何安全断言。
 * 【安全修改指南（供人类与轻量 AI 阅读）】先跑 python3 server-source/build.py，再以 javac/java 执行本类 main()。
 */

package org.jfzr.redteam.fuzz;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L056_LoadingGateHardeningGuard;
import org.jfzr.redteam.guards.L056_LoadingGateHardeningGuard.Decision;
import org.jfzr.redteam.guards.L056_LoadingGateHardeningGuard.TransitionKind;
import org.jfzr.redteam.guards.L056_LoadingGateHardeningGuard.Verdict;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L056_LoadingGateLifecycleTest {
  private static final int OPCODE_SPACE = 65536;
  private static final int EXPECTED_REGISTERED_CATALOG = 727;
  private static final int OP_USE_SKILL = 0xA99E;
  private static final int OP_INVENTORY_MOVE = 0x0C66;
  private static final int OP_STAGE_REWARD = 0x1B1D;
  private static final int OP_AOI_MOVE = 0x66DC;

  public static void main(String[] args) throws Exception {
    testAllFourTransitionLifecycles();
    testFull727CatalogWhitelistBoundary();
    testStageEnterMidSmuggleBlocked();
    testReturnVillageSingleAtomicFallback();
    testSyncProgressMonotonicValidation();
    testTimeout20sFailClosed();
    testUnregisteredAuditPreGateBlocking();
    testRollbackSwitchBypass();
    System.out.println("L056_LoadingGateLifecycleTest PASS: 8/8 assertions verified.");
  }

  private static void testAllFourTransitionLifecycles() {
    AtomicLong clock = new AtomicLong(1_000L);
    L056_LoadingGateHardeningGuard guard =
        new L056_LoadingGateHardeningGuard(clock::get, 20_000L);

    int[] completionOps = {
      L056_LoadingGateHardeningGuard.OP_STAGE_LOAD_REQUEST,
      L056_LoadingGateHardeningGuard.OP_ACTORS_LOADED
    };
    int[] businessOps = {OP_USE_SKILL, OP_INVENTORY_MOVE, OP_STAGE_REWARD, OP_AOI_MOVE};

    for (TransitionKind kind : TransitionKind.values()) {
      for (int completionOp : completionOps) {
        Session session = newSession("lifecycle-" + kind + "-" + Integer.toHexString(completionOp));
        guard.openWindow(session, kind, "test-" + kind.name());
        assertTrue(guard.isWindowActive(session), "开闸后窗口必须处于激活态: " + kind);

        for (int businessOp : businessOps) {
          Verdict blocked = guard.evaluate(session, new Packet(businessOp, new byte[4]));
          assertEquals(
              Decision.BLOCK_LOADING_GATE,
              blocked.decision(),
              "过图窗口内必须拦截业务协议 0x" + Integer.toHexString(businessOp) + " kind=" + kind);
        }

        Verdict heartbeat =
            guard.evaluate(
                session,
                new Packet(L056_LoadingGateHardeningGuard.OP_REQUEST_SERVER_TIME, new byte[0]));
        assertEquals(Decision.ALLOW, heartbeat.decision(), "心跳 0xAA5B 必须在过图期放行");
        assertTrue(guard.isWindowActive(session), "心跳不应关闭过图窗口");

        Verdict unlock = guard.evaluate(session, new Packet(completionOp, new byte[0]));
        assertEquals(Decision.ALLOW_AND_CLOSE, unlock.decision(), "加载完成帧必须触发放行并关闸");
        assertTrue(unlock.shouldCloseGate(), "加载完成帧 Verdict.shouldCloseGate 必须为 true");
        assertFalse(guard.isWindowActive(session), "收到加载完成帧后窗口必须立即关闭");

        Verdict afterUnlock = guard.evaluate(session, new Packet(OP_USE_SKILL, new byte[4]));
        assertEquals(Decision.ALLOW, afterUnlock.decision(), "关闸后正常业务协议必须放行");
      }
    }
  }

  private static void testFull727CatalogWhitelistBoundary() throws Exception {
    UnifiedOpcodeDispatcher<GameHandler> dispatcher = loadGameHandlerDispatcher();
    List<Integer> registeredOps = new ArrayList<>();
    for (int op = 0; op < OPCODE_SPACE; op++) {
      Target<GameHandler> target = dispatcher.resolve(op, true, true);
      if (target != null
          && target.preparation() != Preparation.ISOLATED
          && target.preparation() != Preparation.UNREGISTERED) {
        registeredOps.add(op);
      }
    }
    assertEquals(
        EXPECTED_REGISTERED_CATALOG,
        registeredOps.size(),
        "solo+expansion 全表注册非隔离协议数应为 727");

    AtomicLong clock = new AtomicLong(5_000L);
    L056_LoadingGateHardeningGuard guard =
        new L056_LoadingGateHardeningGuard(clock::get, 20_000L);

    int blockedCount = 0;
    int allowedCoreCount = 0;
    int conditionalProgressAllowed = 0;
    int blockedSmuggleCount = 0;

    for (int op : registeredOps) {
      Session session = newSession("catalog-" + op);
      session.villageEntry(true);
      session.currentStage("Village01");
      guard.openWindow(session, TransitionKind.INITIAL_STAGE_ENTER, "full-catalog-sweep");

      byte[] payload =
          op == L056_LoadingGateHardeningGuard.OP_SYNC_PROGRESS ? uint32Le(50) : new byte[4];
      Verdict verdict = guard.evaluate(session, op, payload);

      if (L056_LoadingGateHardeningGuard.CORE_LOADING_ALLOWLIST.contains(op)) {
        assertTrue(verdict.allowed(), "核心控制帧必须放行: 0x" + Integer.toHexString(op));
        allowedCoreCount++;
      } else if (op == L056_LoadingGateHardeningGuard.OP_SYNC_PROGRESS) {
        assertEquals(Decision.ALLOW, verdict.decision(), "合法单调 0x0B0C 应放行");
        conditionalProgressAllowed++;
      } else {
        assertEquals(
            Decision.BLOCK_LOADING_GATE,
            verdict.decision(),
            "非白名单/高危协议在过图期必须 100% 拦截: 0x" + Integer.toHexString(op));
        blockedCount++;
        if (op == L056_LoadingGateHardeningGuard.OP_STAGE_ENTER_MID
            || op == L056_LoadingGateHardeningGuard.OP_RETURN_VILLAGE) {
          blockedSmuggleCount++;
        }
      }
    }

    assertEquals(11, allowedCoreCount, "无条件核心控制帧应为 11 条");
    assertEquals(1, conditionalProgressAllowed, "条件进度帧 0x0B0C 应为 1 条");
    assertEquals(2, blockedSmuggleCount, "城镇态下 0xD20F 与 0x943F 均应被拦截");
    assertEquals(715, blockedCount, "727 全表中非白名单+走私面应拦截 715 条（高于原基线 713 条）");
  }

  private static void testStageEnterMidSmuggleBlocked() {
    AtomicLong clock = new AtomicLong(10_000L);
    L056_LoadingGateHardeningGuard guard =
        new L056_LoadingGateHardeningGuard(clock::get, 20_000L);

    for (TransitionKind kind : TransitionKind.values()) {
      Session session = newSession("smuggle-d20f-" + kind);
      session.villageEntry(false);
      session.currentStage("Stage01");
      session.dungeonRunId("run-d20f");
      guard.openWindow(session, kind, "d20f-check");

      Verdict verdict =
          guard.evaluate(
              session, L056_LoadingGateHardeningGuard.OP_STAGE_ENTER_MID, new byte[16]);
      assertEquals(Decision.BLOCK_LOADING_GATE, verdict.decision(), "0xD20F 必须在所有过图态被拦截");
      assertEquals("STAGE_ENTER_MID_SMUGGLE_BLOCKED", verdict.reasonCode(), "拒绝原因码应明确标识 0xD20F");
      assertTrue(guard.isWindowActive(session), "拦截 0xD20F 不应提前关闭窗口");
    }
  }

  private static void testReturnVillageSingleAtomicFallback() {
    AtomicLong clock = new AtomicLong(20_000L);
    L056_LoadingGateHardeningGuard guard =
        new L056_LoadingGateHardeningGuard(clock::get, 20_000L);

    // 1. 城镇态下发 0x943F 必须直接拦截
    Session villageSession = newSession("return-village-in-town");
    villageSession.villageEntry(true);
    villageSession.currentStage("Village01");
    guard.openWindow(villageSession, TransitionKind.INITIAL_STAGE_ENTER, "enter-town");
    Verdict blockedInTown =
        guard.evaluate(
            villageSession, L056_LoadingGateHardeningGuard.OP_RETURN_VILLAGE, new byte[0]);
    assertEquals(Decision.BLOCK_LOADING_GATE, blockedInTown.decision(), "城镇态不得放行 0x943F");

    // 2. 合法副本内首次 0x943F 放行一次并同步关闭当前副本上下文
    Session dungeonSession = newSession("return-village-in-dungeon");
    dungeonSession.villageEntry(false);
    dungeonSession.currentStage("Dungeon_A01");
    dungeonSession.dungeonRunId("run-atomic-001");
    dungeonSession.combatPlayerHp(500.0);
    dungeonSession.combatHits(12);
    dungeonSession.pendingSectorName("Sector02");
    dungeonSession.pendingSectorTail(new int[] {1, 2, 3, 4, 1, 0});
    dungeonSession.pendingLoadEndBody(new byte[] {1, 2, 3});
    dungeonSession.clearedSectors().add("Dungeon_A01/Sector01");
    guard.openWindow(dungeonSession, TransitionKind.SECTOR_CHANGE, "sector-to-02");

    Verdict firstReturn =
        guard.evaluate(
            dungeonSession, L056_LoadingGateHardeningGuard.OP_RETURN_VILLAGE, new byte[0]);
    assertEquals(Decision.ALLOW, firstReturn.decision(), "合法副本内首次 0x943F 允许执行原子回退");
    assertEquals(
        TransitionKind.RETURN_VILLAGE,
        firstReturn.transitionKind(),
        "执行 0x943F 后应切入 RETURN_VILLAGE 过图态");
    assertTrue(dungeonSession.villageEntry(), "首次 0x943F 必须同步置 villageEntry=true");
    assertTrue(dungeonSession.dungeonRunId() == null, "首次 0x943F 必须同步清空 dungeonRunId");
    assertTrue(dungeonSession.pendingSectorName() == null, "首次 0x943F 必须清空待发扇区名");
    assertTrue(dungeonSession.clearedSectors().isEmpty(), "首次 0x943F 必须清空已清扇区集合");
    assertTrue(guard.isWindowActive(dungeonSession), "回城完成前门禁仍须保持开启");

    // 3. 同一窗口内二次重放 0x943F 或走私业务包均必须拦截
    Verdict secondReturn =
        guard.evaluate(
            dungeonSession, L056_LoadingGateHardeningGuard.OP_RETURN_VILLAGE, new byte[0]);
    assertEquals(Decision.BLOCK_LOADING_GATE, secondReturn.decision(), "重复 0x943F 走私必须拦截");
    Verdict smuggledReward = guard.evaluate(dungeonSession, OP_STAGE_REWARD, new byte[4]);
    assertEquals(Decision.BLOCK_LOADING_GATE, smuggledReward.decision(), "回城未完成前仍应拦截业务包");
  }

  private static void testSyncProgressMonotonicValidation() {
    AtomicLong clock = new AtomicLong(30_000L);
    L056_LoadingGateHardeningGuard guard =
        new L056_LoadingGateHardeningGuard(clock::get, 20_000L);
    Session session = newSession("sync-progress");
    guard.openWindow(session, TransitionKind.INITIAL_STAGE_ENTER, "progress-check");

    assertEquals(
        Decision.ALLOW,
        guard.evaluate(session, L056_LoadingGateHardeningGuard.OP_SYNC_PROGRESS, uint32Le(0))
            .decision(),
        "进度 0 首次上报应放行");
    assertEquals(
        Decision.ALLOW,
        guard.evaluate(session, L056_LoadingGateHardeningGuard.OP_SYNC_PROGRESS, uint32Le(45))
            .decision(),
        "进度 45 递增应放行");
    assertEquals(
        Decision.BLOCK_LOADING_GATE,
        guard.evaluate(session, L056_LoadingGateHardeningGuard.OP_SYNC_PROGRESS, uint32Le(45))
            .decision(),
        "重复进度 45 必须拦截");
    assertEquals(
        Decision.BLOCK_LOADING_GATE,
        guard.evaluate(session, L056_LoadingGateHardeningGuard.OP_SYNC_PROGRESS, uint32Le(20))
            .decision(),
        "倒退进度 20 必须拦截");
    assertEquals(
        Decision.BLOCK_LOADING_GATE,
        guard.evaluate(session, L056_LoadingGateHardeningGuard.OP_SYNC_PROGRESS, uint32Le(101))
            .decision(),
        "越界进度 101 必须拦截");
    assertEquals(
        Decision.BLOCK_LOADING_GATE,
        guard.evaluate(session, L056_LoadingGateHardeningGuard.OP_SYNC_PROGRESS, new byte[2])
            .decision(),
        "畸形短包体 0x0B0C 必须拦截");
    assertEquals(
        Decision.ALLOW,
        guard.evaluate(session, L056_LoadingGateHardeningGuard.OP_SYNC_PROGRESS, uint32Le(100))
            .decision(),
        "递增至 100 应放行");
  }

  private static void testTimeout20sFailClosed() {
    AtomicLong clock = new AtomicLong(100_000L);
    L056_LoadingGateHardeningGuard guard =
        new L056_LoadingGateHardeningGuard(clock::get, 20_000L);
    Session session = newSession("timeout-fail-closed");
    guard.openWindow(session, TransitionKind.TOWER_FLOOR, "tower-floor-3");

    // 刚好 20,000ms 时仍在窗口内
    clock.set(120_000L);
    Verdict atBoundary = guard.evaluate(session, OP_INVENTORY_MOVE, new byte[4]);
    assertEquals(Decision.BLOCK_LOADING_GATE, atBoundary.decision(), "20000ms 边界仍在常规窗口拦截态");
    assertFalse(guard.isWindowExpired(session), "20000ms 边界不应判定超时");

    // 超过 20,000ms 后必须 fail-closed，绝不静默放行
    clock.set(120_001L);
    Verdict afterTimeout = guard.evaluate(session, OP_INVENTORY_MOVE, new byte[4]);
    assertEquals(
        Decision.EXPIRED_FORCE_RESYNC,
        afterTimeout.decision(),
        "超时 >20s 必须返回 EXPIRED_FORCE_RESYNC 而非放行");
    assertEquals(
        L056_LoadingGateHardeningGuard.TIMEOUT_ACTION_CODE,
        afterTimeout.reasonCode(),
        "超时原因码必须为 TIMEOUT_DISCONNECT_OR_RESYNC");
    assertTrue(afterTimeout.shouldForceDisconnectOrResync(), "超时必须指示强制断连或重同步");
    assertFalse(afterTimeout.allowed(), "超时 fail-closed 绝不能放行任何业务包");
    assertTrue(guard.isWindowExpired(session), "超时状态必须持续保持直至显式清理或重同步");

    // 再次发送业务包仍持续 fail-closed
    Verdict repeatAfterTimeout = guard.evaluate(session, OP_STAGE_REWARD, new byte[4]);
    assertEquals(
        Decision.EXPIRED_FORCE_RESYNC,
        repeatAfterTimeout.decision(),
        "超时后重复发包仍必须维持 EXPIRED_FORCE_RESYNC");

    // 显式重同步清理后才恢复放行
    guard.clearSession(session);
    assertEquals(
        Decision.ALLOW,
        guard.evaluate(session, OP_INVENTORY_MOVE, new byte[4]).decision(),
        "显式 clearSession 后应恢复正常放行");
  }

  private static void testUnregisteredAuditPreGateBlocking() {
    AtomicLong clock = new AtomicLong(200_000L);
    L056_LoadingGateHardeningGuard guard =
        new L056_LoadingGateHardeningGuard(clock::get, 20_000L);
    Session session = newSession("unregistered-audit-gate");

    assertFalse(
        guard.shouldBlockBeforeUnregisteredAudit(session), "未开闸时不应阻止未注册 Opcode 审计");

    guard.openWindow(session, TransitionKind.RETURN_VILLAGE, "return-village");
    assertTrue(
        guard.shouldBlockBeforeUnregisteredAudit(session),
        "过图窗口开启期间必须在 L512 前阻止未注册 Opcode 绕过门禁");

    clock.set(220_500L);
    assertTrue(
        guard.shouldBlockBeforeUnregisteredAudit(session),
        "过图窗口超时后 fail-closed 仍须在 L512 前阻止未注册 Opcode");

    guard.clearSession(session);
    assertFalse(
        guard.shouldBlockBeforeUnregisteredAudit(session), "清理会话后不应再拦截未注册 Opcode");
  }

  private static void testRollbackSwitchBypass() {
    String previous = System.getProperty(L056_LoadingGateHardeningGuard.ENABLED_PROPERTY);
    try {
      System.setProperty(L056_LoadingGateHardeningGuard.ENABLED_PROPERTY, "false");
      L056_LoadingGateHardeningGuard guard =
          new L056_LoadingGateHardeningGuard(() -> 1_000L, 20_000L);
      Session session = newSession("rollback-off");
      guard.openWindow(session, TransitionKind.INITIAL_STAGE_ENTER, "disabled-test");
      assertFalse(guard.isWindowActive(session), "回滚开关关闭时不应激活强化门禁");
      assertFalse(
          guard.shouldBlockBeforeUnregisteredAudit(session), "回滚开关关闭时不应触发前置拦截");
      assertEquals(
          Decision.ALLOW,
          guard.evaluate(session, OP_USE_SKILL, new byte[4]).decision(),
          "回滚开关关闭时应旁路放行");
    } finally {
      if (previous == null) {
        System.clearProperty(L056_LoadingGateHardeningGuard.ENABLED_PROPERTY);
      } else {
        System.setProperty(L056_LoadingGateHardeningGuard.ENABLED_PROPERTY, previous);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static UnifiedOpcodeDispatcher<GameHandler> loadGameHandlerDispatcher() throws Exception {
    Method buildRoutes = GameHandler.class.getDeclaredMethod("buildRoutes");
    buildRoutes.setAccessible(true);
    return (UnifiedOpcodeDispatcher<GameHandler>) buildRoutes.invoke(null);
  }

  private static Session newSession(String id) {
    Session session = new Session(id, null, Stage.GAME);
    session.account("l056-tester");
    session.characterId(1001);
    return session;
  }

  private static byte[] uint32Le(int value) {
    return new byte[] {
      (byte) (value & 0xFF),
      (byte) ((value >>> 8) & 0xFF),
      (byte) ((value >>> 16) & 0xFF),
      (byte) ((value >>> 24) & 0xFF)
    };
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertFalse(boolean condition, String message) {
    if (condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (expected == null ? actual != null : !expected.equals(actual)) {
      throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
    }
  }
}
