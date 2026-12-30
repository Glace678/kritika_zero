// 【模块职责】验证网关全阶段场景归属策略矩阵、10 域 56 条 RequestGroup 与 727 条活跃路由的跨场景走私拦截。
// 【上游入口与下游输出】直接调用 SceneOwnership、UnifiedOpcodeDispatcher、P4FeatureRouter、EconomyPacketRouter 与 GameHandler 真实路由表。
// 【线程模型与不变量】单进程无网络无数据库；5 大阶段与 65536 空间全覆盖，未登记/隔离/未知域名默认 DENY_ALL。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增路由或修改 SceneOwnership 映射后必须重跑本测试与 ZenithDispatchRegression。
package org.jfzr.zenith;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.feature.P4FeatureRouter;
import org.jfzr.gateway.SceneOwnership;
import org.jfzr.gateway.SceneOwnership.Decision;
import org.jfzr.gateway.SceneOwnership.ScenePhase;
import org.jfzr.gateway.SceneOwnership.ScenePolicy;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Scope;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.handler.GameHandler;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L047SceneSmugglingMatrixTest {
  private static final int SPACE = 1 << 16;
  private static final int[] LOADING_ALLOWLIST = {
    65175, 36188, 36915, 2828, 53775, 37951, 43611, 4761,
    0xD102, 0xF707, 46725, 58300, 0x97DB, 0x7B9C
  };
  private static final int[] SECOND_PWD_BINARY_OPS = {
    0x22E7, 0x3B22, 0x6995, 0x85BE, 0x9E2C, 0xD30B
  };
  private static int checks;

  public static void main(String[] args) throws Exception {
    UnifiedOpcodeDispatcher<GameHandler> dispatcher = loadProductionDispatcher();
    Map<ScenePhase, Session> sessions = buildPhaseSessions();

    testResolvePhase(sessions);
    testRequestGroupMatrix(dispatcher, sessions);
    testCoreSmugglingScenarios(dispatcher, sessions);
    testOriginalMechanicsAndLoadingWhitelist(dispatcher, sessions);
    testFull727CoverageAndFailClosed(dispatcher, sessions);
    testExplicitBuilderPolicyOverride(sessions);

    System.out.println("L047SceneSmugglingMatrixTest PASS checks=" + checks);
  }

  private static void check(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  @SuppressWarnings("unchecked")
  private static UnifiedOpcodeDispatcher<GameHandler> loadProductionDispatcher() throws Exception {
    Method buildRoutes = GameHandler.class.getDeclaredMethod("buildRoutes");
    buildRoutes.setAccessible(true);
    return (UnifiedOpcodeDispatcher<GameHandler>) buildRoutes.invoke(null);
  }

  private static Map<ScenePhase, Session> buildPhaseSessions() {
    Map<ScenePhase, Session> map = new LinkedHashMap<>();

    Session preAuth = new Session("s-preauth", null, Stage.GAME);
    map.put(ScenePhase.PRE_AUTH, preAuth);

    Session lobby = new Session("s-lobby", null, Stage.GAME);
    lobby.account("tester");
    map.put(ScenePhase.LOBBY, lobby);

    Session town = new Session("s-town", null, Stage.GAME);
    town.account("tester");
    town.characterId(101);
    town.villageEntry(true);
    town.currentStage("Village_01");
    town.dungeonRunId(null);
    map.put(ScenePhase.TOWN, town);

    Session dungeon = new Session("s-dungeon", null, Stage.GAME);
    dungeon.account("tester");
    dungeon.characterId(101);
    dungeon.villageEntry(false);
    dungeon.currentStage("St_01_01");
    dungeon.dungeonRunId("run-l047-001");
    map.put(ScenePhase.DUNGEON, dungeon);

    Session loading = new Session("s-loading", null, Stage.GAME);
    loading.account("tester");
    loading.characterId(101);
    loading.villageEntry(true);
    loading.gate().open("l047-stage-transition");
    map.put(ScenePhase.LOADING, loading);

    return map;
  }

  private static void testResolvePhase(Map<ScenePhase, Session> sessions) {
    check(SceneOwnership.resolvePhase(null) == ScenePhase.PRE_AUTH, "null 会话必须归属 PRE_AUTH");
    for (Map.Entry<ScenePhase, Session> entry : sessions.entrySet()) {
      ScenePhase resolved = SceneOwnership.resolvePhase(entry.getValue());
      check(
          resolved == entry.getKey(),
          "阶段推导不一致 expected=" + entry.getKey() + " actual=" + resolved);
    }

    Session revoked = new Session("s-revoked", null, Stage.GAME);
    revoked.account("tester");
    revoked.characterId(101);
    revoked.villageEntry(true);
    revoked.revoke();
    check(SceneOwnership.resolvePhase(revoked) == ScenePhase.PRE_AUTH, "已撤销会话必须归属 PRE_AUTH");

    Session selectedNoScene = new Session("s-selected-no-scene", null, Stage.GAME);
    selectedNoScene.account("tester");
    selectedNoScene.characterId(202);
    check(
        SceneOwnership.resolvePhase(selectedNoScene) == ScenePhase.LOBBY,
        "已选角但未入城/未入本必须保持 LOBBY");

    Session stageOnlyDungeon = new Session("s-stage-only", null, Stage.GAME);
    stageOnlyDungeon.account("tester");
    stageOnlyDungeon.characterId(303);
    stageOnlyDungeon.villageEntry(false);
    stageOnlyDungeon.currentStage("St_Tutorial");
    check(
        SceneOwnership.resolvePhase(stageOnlyDungeon) == ScenePhase.DUNGEON,
        "非城镇且存在 currentStage 必须归属 DUNGEON");

    Session staleVillageFlag = new Session("s-stale-village", null, Stage.GAME);
    staleVillageFlag.account("tester");
    staleVillageFlag.characterId(404);
    staleVillageFlag.villageEntry(true);
    staleVillageFlag.dungeonRunId("run-active-override");
    check(
        SceneOwnership.resolvePhase(staleVillageFlag) == ScenePhase.DUNGEON,
        "存在活跃 dungeonRunId 时必须优先判定为 DUNGEON");
  }

  private static void testRequestGroupMatrix(
      UnifiedOpcodeDispatcher<GameHandler> dispatcher, Map<ScenePhase, Session> sessions) {
    Map<String, List<Integer>> groups = new LinkedHashMap<>();
    P4FeatureRouter.register(
        (domain, scope, request, codes) -> recordGroupOpcodes(groups, domain, codes));
    EconomyPacketRouter.register(
        (domain, scope, request, codes) -> recordGroupOpcodes(groups, domain, codes));

    int totalOps = groups.values().stream().mapToInt(List::size).sum();
    check(groups.size() == 10, "RequestGroup 域数量应为 10，实际=" + groups.size());
    check(totalOps == 56, "RequestGroup 总 Opcode 数量应为 56，实际=" + totalOps);

    for (Map.Entry<String, List<Integer>> entry : groups.entrySet()) {
      String domain = entry.getKey();
      for (int op : entry.getValue()) {
        Target<GameHandler> target = dispatcher.resolve(op, true, true);
        check(target != null && domain.equals(target.name()), "路由域不匹配 op=" + op);
        ScenePolicy expected = expectedRequestGroupPolicy(domain, op);
        check(
            target.scenePolicy() == expected,
            "RequestGroup 策略不匹配 domain=" + domain + " op=0x" + Integer.toHexString(op));
        assertAllFivePhases(sessions, target, expected);
      }
    }
  }

  private static void recordGroupOpcodes(
      Map<String, List<Integer>> groups, String domain, int... codes) {
    List<Integer> list = groups.computeIfAbsent(domain, ignored -> new ArrayList<>());
    for (int code : codes) {
      list.add(code);
    }
  }

  private static ScenePolicy expectedRequestGroupPolicy(String domain, int op) {
    if ("character.bank".equals(domain) || "economy.order".equals(domain)) {
      return ScenePolicy.TOWN_ONLY;
    }
    if ("character.mail".equals(domain)) {
      return (op == 0xF150 || op == 0x9CCC) ? ScenePolicy.IN_GAME_ANY : ScenePolicy.TOWN_ONLY;
    }
    if ("gateway.settings".equals(domain)) {
      return op == 0x80EA ? ScenePolicy.ANY_AUTHENTICATED : ScenePolicy.IN_GAME_ANY;
    }
    return ScenePolicy.IN_GAME_ANY;
  }

  private static void assertAllFivePhases(
      Map<ScenePhase, Session> sessions, Target<?> target, ScenePolicy expected) {
    for (ScenePhase phase : ScenePhase.values()) {
      Session session = sessions.get(phase);
      boolean shouldAllow = expected.allows(phase);
      boolean allowed = SceneOwnership.allows(session, target);
      Decision decision = SceneOwnership.evaluate(session, target);
      check(
          allowed == shouldAllow,
          "allows 裁决错误 route=" + target.name() + " phase=" + phase + " policy=" + expected);
      check(
          decision.allowed() == shouldAllow
              && decision.phase() == phase
              && decision.policy() == expected
              && target.name().equals(decision.routeName()),
          "evaluate 审计结果错误 route=" + target.name() + " phase=" + phase);
    }
  }

  private static void testCoreSmugglingScenarios(
      UnifiedOpcodeDispatcher<GameHandler> dispatcher, Map<ScenePhase, Session> sessions) {
    int[] townExclusiveOps = {
      0xE8DF, 0xE4E4, 0x9F50, 0xE61E, 0x2878, 0xE036, 0xEE28, 0xC660, 26606,
      0x59D4, 0x3096, 0x28F6
    };
    for (int op : townExclusiveOps) {
      Target<GameHandler> target = dispatcher.resolve(op, true, true);
      check(target.scenePolicy() == ScenePolicy.TOWN_ONLY, "城镇独占路由策略错误 op=0x" + Integer.toHexString(op));
      assertDenied(sessions, target, ScenePhase.PRE_AUTH, ScenePhase.LOBBY, ScenePhase.DUNGEON, ScenePhase.LOADING);
      check(SceneOwnership.allows(sessions.get(ScenePhase.TOWN), target), "TOWN 阶段应放行 op=0x" + Integer.toHexString(op));
    }

    int[] dungeonExclusiveOps = {
      43422, 42680, 0x04B1, 0xBF61, 2408, 15295, 0x1B1D, 0xD753, 0x825B, 0x8C56, 0x75AA, 0x59CB
    };
    for (int op : dungeonExclusiveOps) {
      Target<GameHandler> target = dispatcher.resolve(op, true, true);
      check(target.scenePolicy() == ScenePolicy.DUNGEON_ONLY, "副本独占路由策略错误 op=0x" + Integer.toHexString(op));
      assertDenied(sessions, target, ScenePhase.PRE_AUTH, ScenePhase.LOBBY, ScenePhase.TOWN, ScenePhase.LOADING);
      check(SceneOwnership.allows(sessions.get(ScenePhase.DUNGEON), target), "DUNGEON 阶段应放行 op=0x" + Integer.toHexString(op));
    }

    int[] lobbyOps = {52247, 36015, 14686, 27262, 48859};
    for (int op : lobbyOps) {
      Target<GameHandler> target = dispatcher.resolve(op, true, true);
      check(
          target.scenePolicy() == ScenePolicy.LOBBY_OR_PRE_AUTH,
          "大厅路由策略错误 op=0x" + Integer.toHexString(op));
      check(SceneOwnership.allows(sessions.get(ScenePhase.LOBBY), target), "LOBBY 应放行大厅路由");
      assertDenied(sessions, target, ScenePhase.TOWN, ScenePhase.DUNGEON, ScenePhase.LOADING);
    }
  }

  private static void testOriginalMechanicsAndLoadingWhitelist(
      UnifiedOpcodeDispatcher<GameHandler> dispatcher, Map<ScenePhase, Session> sessions) {
    for (int op : LOADING_ALLOWLIST) {
      Target<GameHandler> target = dispatcher.resolve(op, true, true);
      check(
          SceneOwnership.allows(sessions.get(ScenePhase.LOADING), target),
          "Loading 白名单不应误杀 op=0x" + Integer.toHexString(op) + " route=" + target.name());
      check(
          !SceneOwnership.allows(sessions.get(ScenePhase.PRE_AUTH), target),
          "PRE_AUTH 不得放行 Loading 白名单 op=0x" + Integer.toHexString(op));
    }

    for (int op : SECOND_PWD_BINARY_OPS) {
      Target<GameHandler> target = dispatcher.resolve(op, true, true);
      check("binary".equals(target.name()), "二次密码应归属 binary 路由");
      check(target.scenePolicy() == ScenePolicy.LOBBY_OR_PRE_AUTH, "选角前二次密码应为 LOBBY_OR_PRE_AUTH");
      check(SceneOwnership.allows(sessions.get(ScenePhase.LOBBY), target), "LOBBY 应放行二次密码");
      assertDenied(sessions, target, ScenePhase.TOWN, ScenePhase.DUNGEON, ScenePhase.LOADING);
    }

    Target<GameHandler> mailList = dispatcher.resolve(0xF150, true, true);
    Target<GameHandler> mailRead = dispatcher.resolve(0x9CCC, true, true);
    check(SceneOwnership.allows(sessions.get(ScenePhase.TOWN), mailList), "TOWN 应放行邮件列表查询");
    check(SceneOwnership.allows(sessions.get(ScenePhase.DUNGEON), mailList), "DUNGEON 应放行邮件列表查询");
    check(SceneOwnership.allows(sessions.get(ScenePhase.DUNGEON), mailRead), "DUNGEON 应放行邮件读取");
    assertDenied(sessions, mailList, ScenePhase.PRE_AUTH, ScenePhase.LOBBY, ScenePhase.LOADING);
  }

  private static void testFull727CoverageAndFailClosed(
      UnifiedOpcodeDispatcher<GameHandler> dispatcher, Map<ScenePhase, Session> sessions) {
    int activeRoutes = 0;
    int coveredActiveRoutes = 0;
    int isolatedCount = 0;
    int unregisteredCount = 0;

    for (int op = 0; op < SPACE; op++) {
      Target<GameHandler> target = dispatcher.resolve(op, true, true);
      check(target != null, "分派表槽位不可为空 op=" + op);
      if (target.preparation() == Preparation.ISOLATED) {
        isolatedCount++;
        check(target.scenePolicy() == ScenePolicy.DENY_ALL, "ISOLATED 必须强制 DENY_ALL op=" + op);
        continue;
      }
      if (target.preparation() == Preparation.UNREGISTERED) {
        unregisteredCount++;
        check(target.scenePolicy() == ScenePolicy.DENY_ALL, "UNREGISTERED 必须强制 DENY_ALL op=" + op);
        continue;
      }
      activeRoutes++;
      if (target.scenePolicy() != ScenePolicy.DENY_ALL) {
        coveredActiveRoutes++;
      } else {
        throw new AssertionError("活跃路由缺失场景策略 op=0x" + Integer.toHexString(op) + " route=" + target.name());
      }
    }

    check(activeRoutes == 727, "活跃路由总数应为 727，实际=" + activeRoutes);
    check(coveredActiveRoutes == 727, "活跃路由场景策略覆盖率应为 100% (727/727)");
    check(isolatedCount == 8, "隔离路由总数应为 8，实际=" + isolatedCount);
    check(unregisteredCount == SPACE - 727 - 8, "未登记路由总数不匹配");

    check(SceneOwnership.defaultPolicyForDomain("unknown.domain", true, false) == ScenePolicy.DENY_ALL, "未知域必须默认 DENY_ALL");
    check(SceneOwnership.defaultPolicyForDomain("", true, false) == ScenePolicy.DENY_ALL, "空域必须默认 DENY_ALL");
    check(SceneOwnership.defaultPolicyForDomain(null, true, false) == ScenePolicy.DENY_ALL, "null 域必须默认 DENY_ALL");
    check(SceneOwnership.defaultPolicyForDomain("gateway.list", false, false) == ScenePolicy.LOBBY_OR_PRE_AUTH, "gateway.list 默认策略应为 LOBBY_OR_PRE_AUTH");

    Target<GameHandler> unknownTarget = new Target<>("rogue.smuggle", Preparation.SESSION, (h, s, p) -> {});
    check(unknownTarget.scenePolicy() == ScenePolicy.DENY_ALL, "未登记域名构造的 Target 必须默认 DENY_ALL");
    assertAllFivePhases(sessions, unknownTarget, ScenePolicy.DENY_ALL);
    check(!SceneOwnership.allows(sessions.get(ScenePhase.TOWN), null), "null target 必须拒绝");
  }

  private static void testExplicitBuilderPolicyOverride(Map<ScenePhase, Session> sessions) {
    var builder = new UnifiedOpcodeDispatcher.Builder<GameHandler>(op -> op == 0x0019);
    UnifiedOpcodeDispatcher.Action<GameHandler> noop = (h, s, p) -> {};
    builder.register(Scope.ALL, "custom.preauth", Preparation.IMMEDIATE, noop, ScenePolicy.PRE_AUTH_ONLY, 0x0100);
    builder.register(Scope.ALL, "custom.town", Preparation.SESSION, noop, ScenePolicy.TOWN_ONLY, 0x0101);
    var wire = new Target<GameHandler>("binary", Preparation.SESSION, noop);
    var unknown = new Target<GameHandler>("unregistered", Preparation.UNREGISTERED, noop);
    var dispatcher = builder.freeze(op -> false, op -> op == 0x0100, op -> false, wire, unknown);

    Target<GameHandler> preAuthTarget = dispatcher.resolve(0x0100, true, true);
    check(preAuthTarget.scenePolicy() == ScenePolicy.PRE_AUTH_ONLY, "显式注册的 PRE_AUTH_ONLY 不得被覆盖");
    assertAllFivePhases(sessions, preAuthTarget, ScenePolicy.PRE_AUTH_ONLY);

    Target<GameHandler> townTarget = dispatcher.resolve(0x0101, true, true);
    check(townTarget.scenePolicy() == ScenePolicy.TOWN_ONLY, "显式注册的 TOWN_ONLY 不得被覆盖");
    assertAllFivePhases(sessions, townTarget, ScenePolicy.TOWN_ONLY);

    Target<GameHandler> isolatedTarget = dispatcher.resolve(0x0019, true, true);
    check(isolatedTarget.scenePolicy() == ScenePolicy.DENY_ALL, "ISOLATED 槽位必须保持 DENY_ALL");
    assertAllFivePhases(sessions, isolatedTarget, ScenePolicy.DENY_ALL);
  }

  private static void assertDenied(
      Map<ScenePhase, Session> sessions, Target<?> target, ScenePhase... deniedPhases) {
    for (ScenePhase phase : deniedPhases) {
      check(
          !SceneOwnership.allows(sessions.get(phase), target),
          "走私拦截失败 route=" + target.name() + " phase=" + phase + " policy=" + target.scenePolicy());
    }
  }
}
