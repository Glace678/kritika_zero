/* 【模块职责】动态覆盖全部活动 C2S 协议（当前 730 条），验证 L056_R2_LoadingGateTightGuard 最小 7 条过图白名单、载荷边界与主线 LoadingGate 协同。
 * 【上游入口与下游输出】反射枚举 GameHandler.buildRoutes() 与 OpcodeCatalog.isAllowedDuringLoading()，驱动胶囊并断言 0 失败、0 未捕获异常。
 * 【线程模型与不变量】单进程确定性执行，零网络、零数据库依赖；不修改任何存量生产或测试文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】先跑 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py，再编译并运行本类 main()。
 */

package org.jfzr.redteam.fuzz;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L056_R2_LoadingGateTightGuard;
import org.jfzr.redteam.guards.L056_R2_LoadingGateTightGuard.Decision;
import org.jfzr.redteam.guards.L056_R2_LoadingGateTightGuard.Verdict;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L056_R2_LoadingGateTightTest {
  private static final int OPCODE_SPACE = 65536;
  private static final int EXPECTED_MIN_ACTIVE_ROUTES = 730;
  private static final int MALFORMED_NEGATIVE_PROGRESS = -8388609;
  private static final int OP_GATED_BUFFER_FRAME = 0xF704;
  private static final byte[] PAYLOAD_MALFORMED_16B = {
    (byte) 0xFF, (byte) 0xFF, 0x7F, (byte) 0xFF,
    (byte) 0xDE, (byte) 0xAD, (byte) 0xBE, (byte) 0xEF,
    (byte) 0x80, 0x00, 0x00, 0x01,
    0x41, 0x42, 0x43, 0x44
  };

  public static void main(String[] args) throws Exception {
    int activeCount = testDynamicFullCatalogAndStrictSubset();
    testStageEnterMidBlocked();
    testLegacyGatewayAndSwitchChannelExcluded();
    testSyncProgressBoundsAndMonotonicity();
    testReturnVillageIntegrityAndSingleAtomicFallback();
    testNativeLoadingGateTimeoutAndOverflowCooperation();
    testRollbackPropertySwitch();
    System.out.println(
        "L056_R2_LoadingGateTightTest PASS: activeRoutes=" + activeCount + ", 7/7 suites verified.");
  }

  private static int testDynamicFullCatalogAndStrictSubset() throws Exception {
    UnifiedOpcodeDispatcher<GameHandler> dispatcher = loadGameHandlerDispatcher();
    List<Integer> activeOps = new ArrayList<>();
    for (int op = 0; op < OPCODE_SPACE; op++) {
      Target<GameHandler> target = dispatcher.resolve(op, true, true);
      if (target != null
          && target.preparation() != Preparation.ISOLATED
          && target.preparation() != Preparation.UNREGISTERED) {
        activeOps.add(op);
      }
    }
    assertTrue(
        activeOps.size() >= EXPECTED_MIN_ACTIVE_ROUTES,
        "动态枚举活动协议数应 >= 730，实际=" + activeOps.size());

    Set<Integer> mainlineAllowlist = loadMainlineLoadingAllowlist();
    assertEquals(8, mainlineAllowlist.size(), "主线 OpcodeCatalog.isAllowedDuringLoading 应为 8 条");
    assertTrue(
        mainlineAllowlist.contains(L056_R2_LoadingGateTightGuard.OP_STAGE_ENTER_MID),
        "主线当前 8 条集合应仍包含 0xD20F");

    Set<Integer> expectedTight = new LinkedHashSet<>(mainlineAllowlist);
    expectedTight.remove(L056_R2_LoadingGateTightGuard.OP_STAGE_ENTER_MID);
    assertEquals(
        expectedTight,
        L056_R2_LoadingGateTightGuard.TIGHT_ALLOWLIST,
        "R2 胶囊白名单必须精确等于主线 8 条减去 0xD20F 的 7 条真子集");
    assertEquals(5, L056_R2_LoadingGateTightGuard.CORE_ALLOWLIST.size(), "无条件核心白名单必须为 5 条");
    assertEquals(
        2, L056_R2_LoadingGateTightGuard.CONDITIONAL_ALLOWLIST.size(), "条件白名单必须为 2 条");

    L056_R2_LoadingGateTightGuard guard = new L056_R2_LoadingGateTightGuard();
    int allowedCore = 0;
    int allowedProgress = 0;
    int blockedTotal = 0;

    for (int op : activeOps) {
      Session session = newSession("sweep-" + op);
      session.villageEntry(true);
      session.currentStage("Village01");
      assertTrue(session.gate().open("sweep-" + op), "应成功开启原生 LoadingGate");

      byte[] payload =
          op == L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS ? int32Le(50) : new byte[4];
      Verdict verdict = guard.evaluate(session, op, payload);
      if (L056_R2_LoadingGateTightGuard.CORE_ALLOWLIST.contains(op)) {
        assertTrue(verdict.allowed(), "5 条核心控制帧必须放行: 0x" + Integer.toHexString(op));
        allowedCore++;
      } else if (op == L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS) {
        assertTrue(verdict.allowed(), "合法 0x0B0C(50) 应放行");
        allowedProgress++;
      } else {
        assertEquals(
            Decision.BLOCK,
            verdict.decision(),
            "非白名单或城镇态 0x943F / 0xD20F 必须 100% 拦截: 0x" + Integer.toHexString(op));
        blockedTotal++;
      }
    }

    assertEquals(5, allowedCore, "全表扫射中 5 条核心控制帧应全部放行");
    assertEquals(1, allowedProgress, "全表扫射中 0x0B0C 应放行 1 条");
    assertEquals(activeOps.size() - 6, blockedTotal, "其余全部活动协议（含 0xD20F 与城镇态 0x943F）应 100% 拦截");
    return activeOps.size();
  }

  private static void testStageEnterMidBlocked() {
    L056_R2_LoadingGateTightGuard guard = new L056_R2_LoadingGateTightGuard();
    byte[][] payloads = {new byte[0], int32Le(0), PAYLOAD_MALFORMED_16B};
    for (boolean inTown : new boolean[] {true, false}) {
      for (byte[] payload : payloads) {
        Session session = newSession("d20f-" + inTown + "-" + payload.length);
        session.villageEntry(inTown);
        session.currentStage(inTown ? "Village01" : "Stage01");
        if (!inTown) {
          session.dungeonRunId("run-d20f");
        }
        session.gate().open("d20f-window");
        Verdict verdict =
            guard.evaluate(
                session, new Packet(L056_R2_LoadingGateTightGuard.OP_STAGE_ENTER_MID, payload));
        assertEquals(Decision.BLOCK, verdict.decision(), "0xD20F 在过图期必须 100% 拦截");
        assertEquals("STAGE_ENTER_MID_BLOCKED", verdict.reasonCode(), "拒绝原因码应标识 0xD20F");
        assertTrue(session.gate().isOpen(), "拦截 0xD20F 不得关闭原生 LoadingGate");
      }
    }
  }

  private static void testLegacyGatewayAndSwitchChannelExcluded() {
    int[] legacyOps = {
      L056_R2_LoadingGateTightGuard.OP_REQUEST_SWITCH_CHANNEL,
      L056_R2_LoadingGateTightGuard.OP_GATEWAY_SELECTION_D102,
      L056_R2_LoadingGateTightGuard.OP_GATEWAY_SELECTION_F707,
      L056_R2_LoadingGateTightGuard.OP_SWITCH_CHANNEL,
      L056_R2_LoadingGateTightGuard.OP_LIST_PLAYERS,
      L056_R2_LoadingGateTightGuard.OP_GATEWAY_COMMAND
    };
    L056_R2_LoadingGateTightGuard guard = new L056_R2_LoadingGateTightGuard();
    Session session = newSession("legacy-excluded");
    session.gate().open("legacy-check");

    assertFalse(
        L056_R2_LoadingGateTightGuard.isInTightAllowlist(
            L056_R2_LoadingGateTightGuard.OP_SWITCH_CHANNEL),
        "0xB685 永不得出现在过图白名单中");

    for (int op : legacyOps) {
      assertFalse(
          L056_R2_LoadingGateTightGuard.TIGHT_ALLOWLIST.contains(op),
          "旧胶囊残留网关协议不得出现在 R2 白名单: 0x" + Integer.toHexString(op));
      Verdict verdict = guard.evaluate(session, op, new byte[4]);
      assertEquals(
          Decision.BLOCK,
          verdict.decision(),
          "旧胶囊残留网关协议在过图期必须被拦截: 0x" + Integer.toHexString(op));
    }
  }

  private static void testSyncProgressBoundsAndMonotonicity() {
    L056_R2_LoadingGateTightGuard guard = new L056_R2_LoadingGateTightGuard();
    Session session = newSession("sync-progress");
    session.gate().open("progress-window-1");

    // 畸形与越界值全部拦截（含实弹复现的 -8388609）
    assertBlocked(guard, session, L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS, null, "null 载荷");
    assertBlocked(
        guard, session, L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS, new byte[0], "空载荷");
    assertBlocked(
        guard, session, L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS, new byte[2], "短载荷 2B");
    assertBlocked(
        guard,
        session,
        L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS,
        PAYLOAD_MALFORMED_16B,
        "超长畸形载荷 16B");
    assertBlocked(
        guard,
        session,
        L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS,
        int32Le(MALFORMED_NEGATIVE_PROGRESS),
        "负值 -8388609");
    assertBlocked(
        guard, session, L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS, int32Le(-1), "负值 -1");
    assertBlocked(
        guard,
        session,
        L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS,
        int32Le(Integer.MIN_VALUE),
        "Integer.MIN_VALUE");
    assertBlocked(
        guard, session, L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS, int32Le(101), "越界 101");
    assertBlocked(
        guard,
        session,
        L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS,
        int32Le(Integer.MAX_VALUE),
        "Integer.MAX_VALUE");

    // 合法 [0, 100] 单调不减序列放行，倒退拦截
    assertAllowed(guard, session, L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS, int32Le(0), "0");
    assertAllowed(
        guard, session, L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS, int32Le(0), "重复 0 单调不减");
    assertAllowed(
        guard, session, L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS, int32Le(45), "递增至 45");
    assertAllowed(
        guard, session, L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS, int32Le(45), "重复 45 单调不减");
    assertBlocked(
        guard, session, L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS, int32Le(20), "倒退至 20");
    assertAllowed(
        guard, session, L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS, int32Le(100), "递增至 100");
    assertBlocked(
        guard, session, L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS, int32Le(99), "倒退至 99");

    // 关闸后开启新过图窗口，进度基线自动重置
    session.gate().close(session, null, "load-end-1");
    assertAllowed(
        guard, session, L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS, int32Le(0), "关闸后复位状态");
    session.gate().open("progress-window-2");
    assertAllowed(
        guard, session, L056_R2_LoadingGateTightGuard.OP_SYNC_PROGRESS, int32Le(10), "新窗口从 10 起步");
  }

  private static void testReturnVillageIntegrityAndSingleAtomicFallback() {
    L056_R2_LoadingGateTightGuard guard = new L056_R2_LoadingGateTightGuard();

    // 1. 城镇态下合法载荷也必须拦截
    Session townSession = newSession("return-town");
    townSession.villageEntry(true);
    townSession.currentStage("Village01");
    townSession.gate().open("enter-town");
    assertBlocked(
        guard,
        townSession,
        L056_R2_LoadingGateTightGuard.OP_RETURN_VILLAGE,
        int32Le(0),
        "城镇态 0x943F");

    // 2. 副本态下空载荷、短载荷、超长畸形载荷、负数/非法码全部 100% 拦截且不破坏副本上下文
    Session dungeonSession = newDungeonSession("return-dungeon");
    dungeonSession.gate().open("sector-change");
    assertBlocked(
        guard, dungeonSession, L056_R2_LoadingGateTightGuard.OP_RETURN_VILLAGE, null, "null 载荷");
    assertBlocked(
        guard,
        dungeonSession,
        L056_R2_LoadingGateTightGuard.OP_RETURN_VILLAGE,
        new byte[0],
        "空载荷 0B");
    assertBlocked(
        guard,
        dungeonSession,
        L056_R2_LoadingGateTightGuard.OP_RETURN_VILLAGE,
        new byte[2],
        "短载荷 2B");
    assertBlocked(
        guard,
        dungeonSession,
        L056_R2_LoadingGateTightGuard.OP_RETURN_VILLAGE,
        PAYLOAD_MALFORMED_16B,
        "畸形载荷 16B");
    assertBlocked(
        guard,
        dungeonSession,
        L056_R2_LoadingGateTightGuard.OP_RETURN_VILLAGE,
        int32Le(MALFORMED_NEGATIVE_PROGRESS),
        "非法负码 -8388609");
    assertBlocked(
        guard,
        dungeonSession,
        L056_R2_LoadingGateTightGuard.OP_RETURN_VILLAGE,
        int32Le(99),
        "非法越界码 99");
    assertFalse(dungeonSession.villageEntry(), "非法 0x943F 被拦截后不得提前改写 villageEntry");
    assertEquals("run-atomic-r2", dungeonSession.dungeonRunId(), "非法 0x943F 不得清空 dungeonRunId");

    // 3. 合法 4B 载荷在副本过图期内仅放行一次并原子清理副本上下文
    Verdict first =
        guard.evaluate(
            dungeonSession, L056_R2_LoadingGateTightGuard.OP_RETURN_VILLAGE, int32Le(1));
    assertEquals(Decision.ALLOW, first.decision(), "合法副本内首次 0x943F 必须放行");
    assertEquals("RETURN_VILLAGE_ATOMIC_FALLBACK", first.reasonCode(), "原因码应标识原子回城回退");
    assertTrue(dungeonSession.villageEntry(), "首次合法 0x943F 必须置 villageEntry=true");
    assertTrue(dungeonSession.dungeonRunId() == null, "首次合法 0x943F 必须清空 dungeonRunId");
    assertTrue(dungeonSession.pendingSectorName() == null, "首次合法 0x943F 必须清空待发扇区名");
    assertTrue(dungeonSession.clearedSectors().isEmpty(), "首次合法 0x943F 必须清空已清扇区集合");
    assertTrue(dungeonSession.gate().isOpen(), "胶囊不得擅自关闭原生 LoadingGate");

    // 4. 同一过图窗口内二次重放 0x943F 必须 100% 拦截
    Verdict replay =
        guard.evaluate(
            dungeonSession, L056_R2_LoadingGateTightGuard.OP_RETURN_VILLAGE, int32Le(1));
    assertEquals(Decision.BLOCK, replay.decision(), "同窗口二次重放 0x943F 必须拦截");
    assertEquals("RETURN_VILLAGE_REPLAY_BLOCKED", replay.reasonCode(), "二次重放原因码应准确");
  }

  private static void testNativeLoadingGateTimeoutAndOverflowCooperation() throws Exception {
    L056_R2_LoadingGateTightGuard guard = new L056_R2_LoadingGateTightGuard();

    // 1. 原生 LoadingGate.expired() 协同：返回 DEFER_NATIVE_TIMEOUT 且不清除 expired 标志
    Session timeoutSession = newSession("native-timeout");
    LoadingGate timeoutGate = timeoutSession.gate();
    assertTrue(timeoutGate.open("timeout-test"), "应打开原生 LoadingGate");
    Field openedAtField = LoadingGate.class.getDeclaredField("openedAt");
    openedAtField.setAccessible(true);
    openedAtField.setLong(
        timeoutGate, System.currentTimeMillis() - LoadingGate.TIMEOUT_MS - 1_000L);

    Verdict timeoutVerdict =
        guard.evaluate(
            timeoutSession, L056_R2_LoadingGateTightGuard.OP_REQUEST_SERVER_TIME, new byte[0]);
    assertEquals(
        Decision.DEFER_NATIVE_TIMEOUT,
        timeoutVerdict.decision(),
        "原生超时必须返回 DEFER_NATIVE_TIMEOUT 交由主线断连");
    assertFalse(timeoutVerdict.allowed(), "原生超时态绝不可放行");
    assertTrue(timeoutVerdict.nativeGateViolation(), "应标记为原生 LoadingGate 违规");
    assertTrue(timeoutGate.expired(), "胶囊绝不可清除原生 LoadingGate.expired() 状态");

    // 2. 原生 LoadingGate.overflowed() 协同：返回 DEFER_NATIVE_OVERFLOW 且不清除 overflowed 标志
    Session overflowSession = newSession("native-overflow");
    LoadingGate overflowGate = overflowSession.gate();
    assertTrue(overflowGate.open("overflow-test"), "应打开原生 LoadingGate");
    byte[] oneMb = new byte[1024 * 1024];
    overflowGate.intercept(OP_GATED_BUFFER_FRAME, oneMb);
    overflowGate.intercept(OP_GATED_BUFFER_FRAME, oneMb);
    overflowGate.intercept(OP_GATED_BUFFER_FRAME, oneMb);
    assertTrue(overflowGate.overflowed(), "3MB 挂起应触发原生 LoadingGate.overflowed()");

    Verdict overflowVerdict =
        guard.evaluate(
            overflowSession, L056_R2_LoadingGateTightGuard.OP_REQUEST_SERVER_TIME, new byte[0]);
    assertEquals(
        Decision.DEFER_NATIVE_OVERFLOW,
        overflowVerdict.decision(),
        "原生缓冲溢出必须返回 DEFER_NATIVE_OVERFLOW 交由主线断连");
    assertFalse(overflowVerdict.allowed(), "原生溢出态绝不可放行");
    assertTrue(overflowVerdict.nativeGateViolation(), "应标记为原生 LoadingGate 违规");
    assertTrue(overflowGate.overflowed(), "胶囊绝不可清除原生 LoadingGate.overflowed() 状态");
  }

  private static void testRollbackPropertySwitch() {
    String previous = System.getProperty(L056_R2_LoadingGateTightGuard.ENABLED_PROPERTY);
    try {
      System.setProperty(L056_R2_LoadingGateTightGuard.ENABLED_PROPERTY, "false");
      L056_R2_LoadingGateTightGuard guard = new L056_R2_LoadingGateTightGuard();
      Session session = newSession("rollback-switch");
      session.gate().open("rollback-window");
      Verdict verdict =
          guard.evaluate(
              session, L056_R2_LoadingGateTightGuard.OP_STAGE_ENTER_MID, new byte[4]);
      assertEquals(Decision.ALLOW, verdict.decision(), "关闭系统属性开关后必须一键回退放行");
      assertEquals("GUARD_BYPASSED", verdict.reasonCode(), "回退原因码应为 GUARD_BYPASSED");
      assertFalse(
          guard.shouldBlock(
              session, new Packet(L056_R2_LoadingGateTightGuard.OP_STAGE_ENTER_MID, new byte[4])),
          "shouldBlock 在开关关闭时必须返回 false");
    } finally {
      if (previous == null) {
        System.clearProperty(L056_R2_LoadingGateTightGuard.ENABLED_PROPERTY);
      } else {
        System.setProperty(L056_R2_LoadingGateTightGuard.ENABLED_PROPERTY, previous);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static UnifiedOpcodeDispatcher<GameHandler> loadGameHandlerDispatcher() throws Exception {
    Method buildRoutes = GameHandler.class.getDeclaredMethod("buildRoutes");
    buildRoutes.setAccessible(true);
    return (UnifiedOpcodeDispatcher<GameHandler>) buildRoutes.invoke(null);
  }

  private static Set<Integer> loadMainlineLoadingAllowlist() throws Exception {
    Class<?> catalogClass = Class.forName("org.jfzr.handler.OpcodeCatalog");
    Method method = catalogClass.getDeclaredMethod("isAllowedDuringLoading", int.class);
    method.setAccessible(true);
    Set<Integer> allowed = new LinkedHashSet<>();
    for (int op = 0; op < OPCODE_SPACE; op++) {
      if (Boolean.TRUE.equals(method.invoke(null, op))) {
        allowed.add(op);
      }
    }
    return allowed;
  }

  private static Session newSession(String id) {
    Session session = new Session(id, null, Stage.GAME);
    session.account("l056-r2-tester");
    session.characterId(2001);
    return session;
  }

  private static Session newDungeonSession(String id) {
    Session session = newSession(id);
    session.villageEntry(false);
    session.currentStage("Dungeon_R2");
    session.dungeonRunId("run-atomic-r2");
    session.combatPlayerHp(500.0);
    session.combatHits(7);
    session.pendingSectorName("Sector02");
    session.pendingSectorTail(new int[] {1, 2, 3, 4, 1, 0});
    session.pendingLoadEndBody(new byte[] {1, 2, 3});
    session.clearedSectors().add("Dungeon_R2/Sector01");
    return session;
  }

  private static byte[] int32Le(int value) {
    return new byte[] {
      (byte) (value & 0xFF),
      (byte) ((value >>> 8) & 0xFF),
      (byte) ((value >>> 16) & 0xFF),
      (byte) ((value >>> 24) & 0xFF)
    };
  }

  private static void assertAllowed(
      L056_R2_LoadingGateTightGuard guard,
      Session session,
      int opcode,
      byte[] body,
      String label) {
    Verdict verdict = guard.evaluate(session, opcode, body);
    assertEquals(Decision.ALLOW, verdict.decision(), label + " 应放行，实际=" + verdict);
  }

  private static void assertBlocked(
      L056_R2_LoadingGateTightGuard guard,
      Session session,
      int opcode,
      byte[] body,
      String label) {
    Verdict verdict = guard.evaluate(session, opcode, body);
    assertEquals(Decision.BLOCK, verdict.decision(), label + " 必须拦截，实际=" + verdict);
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
