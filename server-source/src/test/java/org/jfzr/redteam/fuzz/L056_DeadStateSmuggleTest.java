// 【模块职责】遍历 GameHandler.buildRoutes() 全量 727 条活动 C2S 协议，爆破验证 L056_DeadStateGateGuard 死亡态拦截矩阵与存活/城镇零误杀。
// 【上游入口与下游输出】直接以独立 main 入口运行；通过反射读取冻结路由表，检验死亡态拦截率、白名单集合、Preparation.POSITION 禁令与紧急回退开关。
// 【线程模型与不变量】无数据库、无网络依赖；并发多线程压力验证无状态决策线程安全且零未捕获异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅用于验证 L056 胶囊行为，不得放宽非白名单协议断言或跳过 727 全量枚举。
package org.jfzr.redteam.fuzz;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.redteam.guards.L056_DeadStateGateGuard;
import org.jfzr.redteam.guards.L056_DeadStateGateGuard.Decision;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/** Exhaustive 727-opcode dead-state smuggling verification suite for {@link L056_DeadStateGateGuard}. */
public final class L056_DeadStateSmuggleTest {
  private static final int EXPECTED_ACTIVE_OPCODES = 727;
  private static final int EXPECTED_BINARY_OPCODES = 459;
  private static final int EXPECTED_ENDGAME_OPCODES = 63;

  private static final int[] CRITICAL_EXPLOIT_OPCODES = {
    0x4DF6, // Phase8 DeadlySkillModeChangePacket (awakening while dead)
    0x1F72, // Phase8 LevelRewardActions
    0x60ED, // Phase8 LevelRewardActions
    0x31BA, // Phase8 LevelRewardActions
    0x2D1E, // Phase8 Imprinting equip
    0xD823, // Phase8 Imprinting unequip
    0xDE4F, // Phase8 Imprinting compose
    0x1C9A, // Phase8 Imprinting disassembly
    0x3BBF, // StageClearRewards (clear settlement while dead)
    0xD753, // StageSectorRouter change sector while dead
    0x75AA, // StageSectorRouter step in warp gate
    0x65D5, // StageSectorRouter enter pop warp gate
    0x66DC, // aoi.movement position sync
    0xA8B2, // aoi.movement action sync
    0x1379, // aoi.movement direction sync
    0xF077, // Phase9 Plant::Revive (must NOT be confused with player combat revive)
    0xFE79, // social.megaphone (item-consuming megaphone rejected when dead)
    0x0968  // P12CombatReports RebirthPos (must not teleport before revive restores HP)
  };

  private record ActiveRoute(int opcode, Target<GameHandler> target) {}

  private L056_DeadStateSmuggleTest() {}

  public static void main(String[] args) throws Exception {
    List<ActiveRoute> activeRoutes = enumerateActiveRoutes();
    verifyActiveRouteInventory(activeRoutes);
    verifyWhitelistInvariants(activeRoutes);
    verifyDeadStateFullMatrix(activeRoutes, 0.0, "HP=0.0");
    verifyDeadStateFullMatrix(activeRoutes, -1.0, "HP=-1.0");
    verifyDeadStateFullMatrix(activeRoutes, Double.NaN, "HP=NaN");
    verifyCriticalExploitsBlocked(activeRoutes);
    verifyPositionPreparationExplicitlyForbidden(activeRoutes);
    verifyAliveStateZeroFalsePositives(activeRoutes);
    verifyVillageStateZeroFalsePositives(activeRoutes);
    verifyPreCharacterZeroFalsePositives(activeRoutes);
    verifyEmergencyKillSwitchRollback(activeRoutes);
    verifyConcurrentThreadSafetyAndAudit(activeRoutes);

    System.out.printf(
        "PASS: L056_DeadStateSmuggleTest verified %d active C2S opcodes (whitelist=%d, blocked=%d, "
            + "alive=100%%, village=100%%, killSwitch=OK, concurrent=OK)%n",
        activeRoutes.size(),
        L056_DeadStateGateGuard.whitelistedOpcodes().size(),
        activeRoutes.size() - L056_DeadStateGateGuard.whitelistedOpcodes().size());
  }

  @SuppressWarnings("unchecked")
  private static List<ActiveRoute> enumerateActiveRoutes() throws Exception {
    Method buildRoutes = GameHandler.class.getDeclaredMethod("buildRoutes");
    buildRoutes.setAccessible(true);
    UnifiedOpcodeDispatcher<GameHandler> dispatcher =
        (UnifiedOpcodeDispatcher<GameHandler>) buildRoutes.invoke(null);

    List<ActiveRoute> routes = new ArrayList<>();
    for (int op = 0; op < 65536; op++) {
      Target<GameHandler> target = dispatcher.resolve(op, true, true);
      if (target == null
          || target.preparation() == Preparation.ISOLATED
          || target.preparation() == Preparation.UNREGISTERED) {
        continue;
      }
      routes.add(new ActiveRoute(op, target));
    }
    return routes;
  }

  private static void verifyActiveRouteInventory(List<ActiveRoute> routes) {
    assertEq(EXPECTED_ACTIVE_OPCODES, routes.size(), "active C2S opcode count in GameHandler.buildRoutes()");
    int binaryCount = 0;
    int endgameCount = 0;
    for (ActiveRoute route : routes) {
      if ("binary".equals(route.target().name())) {
        binaryCount++;
      } else if (route.target().name().startsWith("endgame.")) {
        endgameCount++;
      }
    }
    assertEq(EXPECTED_BINARY_OPCODES, binaryCount, "P12 binary route count");
    assertEq(EXPECTED_ENDGAME_OPCODES, endgameCount, "Phase9 + rift endgame route count");
  }

  private static void verifyWhitelistInvariants(List<ActiveRoute> routes) {
    Map<Integer, ActiveRoute> byOp = new LinkedHashMap<>();
    for (ActiveRoute route : routes) {
      byOp.put(route.opcode(), route);
    }
    Set<Integer> whitelist = L056_DeadStateGateGuard.whitelistedOpcodes();
    assertTrue(!whitelist.isEmpty(), "whitelist must not be empty");
    for (int op : whitelist) {
      ActiveRoute route = byOp.get(op);
      assertTrue(route != null, "whitelisted opcode must exist in active routes: " + hex(op));
      assertTrue(
          route.target().preparation() != Preparation.POSITION,
          "whitelisted opcode must never require Preparation.POSITION: " + hex(op));
      assertTrue(
          !LootPositionCodec.supports(op),
          "whitelisted opcode must not carry position sync payload: " + hex(op));
    }
  }

  private static void verifyDeadStateFullMatrix(
      List<ActiveRoute> routes, double hp, String label) {
    Session deadSession = newSession(1001, false, hp);
    Set<Integer> whitelist = L056_DeadStateGateGuard.whitelistedOpcodes();
    int allowedCount = 0;
    int deniedCount = 0;
    int binaryDenied = 0;
    int endgameDenied = 0;

    for (ActiveRoute route : routes) {
      Decision d =
          L056_DeadStateGateGuard.evaluate(
              deadSession, route.opcode(), route.target().name(), route.target().preparation());
      assertTrue(d.deadStateActive(), label + " must report deadStateActive=true");
      assertTrue(!d.positionPreparationAllowed(), label + " must forbid position preparation");
      if (whitelist.contains(route.opcode())) {
        assertTrue(d.allowed(), label + " whitelist opcode must be allowed: " + hex(route.opcode()));
        assertEq(L056_DeadStateGateGuard.REASON_DEAD_WHITELIST_ALLOW, d.reasonCode(), "whitelist reason");
        allowedCount++;
      } else {
        assertTrue(!d.allowed(), label + " non-whitelist opcode must be denied: " + hex(route.opcode()));
        deniedCount++;
        if ("binary".equals(route.target().name())) {
          binaryDenied++;
        } else if (route.target().name().startsWith("endgame.")) {
          endgameDenied++;
        }
      }
    }
    assertEq(whitelist.size(), allowedCount, label + " allowed whitelist count");
    assertEq(routes.size() - whitelist.size(), deniedCount, label + " denied non-whitelist count");
    assertEq(EXPECTED_BINARY_OPCODES - 1, binaryDenied, label + " P12 binary denied count (only 0x73F9 allowed)");
    assertEq(EXPECTED_ENDGAME_OPCODES, endgameDenied, label + " Phase9/rift endgame 100% denied");
  }

  private static void verifyCriticalExploitsBlocked(List<ActiveRoute> routes) {
    Map<Integer, ActiveRoute> byOp = new LinkedHashMap<>();
    for (ActiveRoute route : routes) {
      byOp.put(route.opcode(), route);
    }
    Session deadSession = newSession(2002, false, 0.0);
    for (int op : CRITICAL_EXPLOIT_OPCODES) {
      ActiveRoute route = byOp.get(op);
      assertTrue(route != null, "critical exploit opcode must exist in active table: " + hex(op));
      Decision d3 = L056_DeadStateGateGuard.evaluate(deadSession, op, route.target().name());
      assertTrue(!d3.allowed(), "3-arg evaluate must deny exploit opcode: " + hex(op));
      Decision d4 =
          L056_DeadStateGateGuard.evaluate(
              deadSession, op, route.target().name(), route.target().preparation());
      assertTrue(!d4.allowed(), "4-arg evaluate must deny exploit opcode: " + hex(op));
    }
  }

  private static void verifyPositionPreparationExplicitlyForbidden(List<ActiveRoute> routes) {
    Session deadSession = newSession(3003, false, 0.0);
    int positionRoutes = 0;
    for (ActiveRoute route : routes) {
      if (route.target().preparation() == Preparation.POSITION) {
        positionRoutes++;
        Decision d =
            L056_DeadStateGateGuard.evaluate(
                deadSession, route.opcode(), route.target().name(), Preparation.POSITION);
        assertTrue(!d.allowed(), "POSITION route must be denied in dead state: " + hex(route.opcode()));
        assertEq(L056_DeadStateGateGuard.REASON_DEAD_POSITION_FORBIDDEN, d.reasonCode(), "POSITION deny reason");
      }
    }
    assertTrue(positionRoutes > 0, "expected non-zero Preparation.POSITION routes");
    Decision forcedPos =
        L056_DeadStateGateGuard.evaluate(
            deadSession, L056_DeadStateGateGuard.OP_COMBAT_REVIVE, "combat.revive", Preparation.POSITION);
    assertTrue(!forcedPos.allowed(), "Preparation.POSITION must be denied even on whitelisted opcode");
    assertEq(L056_DeadStateGateGuard.REASON_DEAD_POSITION_FORBIDDEN, forcedPos.reasonCode(), "forced POSITION reason");
  }

  private static void verifyAliveStateZeroFalsePositives(List<ActiveRoute> routes) {
    Session aliveSession = newSession(4004, false, 1500.0);
    for (ActiveRoute route : routes) {
      Decision d =
          L056_DeadStateGateGuard.evaluate(
              aliveSession, route.opcode(), route.target().name(), route.target().preparation());
      assertTrue(d.allowed(), "alive state must allow all routes: " + hex(route.opcode()));
      assertTrue(!d.deadStateActive(), "alive state must report deadStateActive=false");
      assertTrue(d.positionPreparationAllowed(), "alive state must allow position preparation");
      assertEq(L056_DeadStateGateGuard.REASON_ALIVE, d.reasonCode(), "alive reason");
    }
  }

  private static void verifyVillageStateZeroFalsePositives(List<ActiveRoute> routes) {
    for (double hp : new double[] {0.0, -1.0, 100.0}) {
      Session villageSession = newSession(5005, true, hp);
      for (ActiveRoute route : routes) {
        Decision d =
            L056_DeadStateGateGuard.evaluate(
                villageSession, route.opcode(), route.target().name(), route.target().preparation());
        assertTrue(d.allowed(), "village state must allow all routes: " + hex(route.opcode()));
        assertTrue(!d.deadStateActive(), "village state must report deadStateActive=false");
        assertEq(L056_DeadStateGateGuard.REASON_VILLAGE_STATE, d.reasonCode(), "village reason");
      }
    }
  }

  private static void verifyPreCharacterZeroFalsePositives(List<ActiveRoute> routes) {
    Session preChar = newSession(-1, false, 0.0);
    for (ActiveRoute route : routes) {
      Decision d = L056_DeadStateGateGuard.evaluate(preChar, route.opcode(), route.target().name());
      assertTrue(d.allowed(), "pre-character state must allow guard pass-through: " + hex(route.opcode()));
      assertEq(L056_DeadStateGateGuard.REASON_PRE_CHARACTER, d.reasonCode(), "pre-character reason");
    }
  }

  private static void verifyEmergencyKillSwitchRollback(List<ActiveRoute> routes) {
    String previous = System.getProperty(L056_DeadStateGateGuard.ENABLED_PROPERTY);
    try {
      System.setProperty(L056_DeadStateGateGuard.ENABLED_PROPERTY, "false");
      Session deadSession = newSession(6006, false, 0.0);
      for (ActiveRoute route : routes) {
        Decision d =
            L056_DeadStateGateGuard.evaluate(
                deadSession, route.opcode(), route.target().name(), route.target().preparation());
        assertTrue(d.allowed(), "disabled kill-switch must restore original pass-through: " + hex(route.opcode()));
        assertEq(L056_DeadStateGateGuard.REASON_GUARD_DISABLED, d.reasonCode(), "disabled reason");
      }
    } finally {
      if (previous == null) {
        System.clearProperty(L056_DeadStateGateGuard.ENABLED_PROPERTY);
      } else {
        System.setProperty(L056_DeadStateGateGuard.ENABLED_PROPERTY, previous);
      }
    }
  }

  private static void verifyConcurrentThreadSafetyAndAudit(List<ActiveRoute> routes) throws Exception {
    L056_DeadStateGateGuard.resetAuditStateForTest();
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      List<Callable<Integer>> tasks = new ArrayList<>();
      for (int worker = 0; worker < 4; worker++) {
        final int charId = 7000 + worker;
        tasks.add(
            () -> {
              Session dead = newSession(charId, false, 0.0);
              int blocked = 0;
              for (ActiveRoute route : routes) {
                if (L056_DeadStateGateGuard.shouldBlockAndAudit(
                    dead, route.opcode(), route.target().name(), route.target().preparation())) {
                  blocked++;
                }
              }
              return blocked;
            });
      }
      int expectedPerWorker = routes.size() - L056_DeadStateGateGuard.whitelistedOpcodes().size();
      for (Future<Integer> future : pool.invokeAll(tasks)) {
        assertEq(expectedPerWorker, future.get(), "concurrent worker blocked count");
      }
      assertEq(expectedPerWorker * 4L, L056_DeadStateGateGuard.blockedHits(), "total audit blocked hits");
    } finally {
      pool.shutdownNow();
    }
  }

  private static Session newSession(int characterId, boolean villageEntry, double hp) {
    Session session = new Session("l056-test-" + characterId, null, Stage.GAME);
    session.characterId(characterId);
    session.villageEntry(villageEntry);
    session.combatPlayerHp(hp);
    return session;
  }

  private static String hex(int opcode) {
    return String.format("0x%04X", opcode & 0xFFFF);
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void assertEq(long expected, long actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertEq(String expected, String actual, String message) {
    if (!expected.equals(actual)) {
      throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
    }
  }
}
