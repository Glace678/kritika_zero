// 【模块职责】全阶段 × 全 RequestGroup 与核心城镇/副本/大厅/切图路由跨场景走私拒包矩阵回归测试。
// 【上游入口与下游输出】直接调用 SceneOwnership、UnifiedOpcodeDispatcher 与 GameHandler.buildRoutes() 校验策略覆盖与拦截率。
// 【线程模型与不变量】单进程纯内存构造 Session 与 Dispatcher；不依赖数据库或真实网络连接。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 ScenePolicy 或新增路由域后同步运行本套件与 ZenithDispatchRegression。
package org.jfzr.zenith;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L047SceneSmugglingMatrixTest {
  private static final int OPCODE_SPACE = 1 << 16;
  private static final int[] LOADING_WHITELIST = {
    65175, 36188, 36915, 2828, 53775, 37951, 43611, 0x7B9C
  };
  private static final int[] SECOND_PWD_BINARY = {
    0x22E7, 0x3B22, 0x6995, 0x85BE, 0x9E2C, 0xD30B
  };
  private static final Set<String> P12_WAVE2_TOWN_SYSTEMS = Set.of(
      "BankSystem",
      "BettingSystem",
      "CashExchangeSystem",
      "CashShopSystem",
      "ItemTransformSystem",
      "LuckyNumbersSystem",
      "ShopSystem");
  private static int checks;

  private L047SceneSmugglingMatrixTest() {}

  private static void check(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) throws Exception {
    UnifiedOpcodeDispatcher<GameHandler> dispatcher = loadGameDispatcher();
    Map<ScenePhase, Session> sessions = buildPhaseSessions();

    testPhaseResolution(sessions);
    testFullRoutePolicyCoverage(dispatcher, sessions);
    testP12BinaryPolicyMatrix(dispatcher, sessions);
    testRequestGroupSmugglingMatrix(dispatcher, sessions);
    testKeyCrossSceneSmugglingMatrix(dispatcher, sessions);
    testDefaultDenyAndExplicitBuilderPolicy(sessions);
    testIdentityFrameCompatibility();

    System.out.println("L047SceneSmugglingMatrixTest OK checks=" + checks);
  }

  @SuppressWarnings("unchecked")
  private static UnifiedOpcodeDispatcher<GameHandler> loadGameDispatcher() throws Exception {
    Method buildRoutes = GameHandler.class.getDeclaredMethod("buildRoutes");
    buildRoutes.setAccessible(true);
    return (UnifiedOpcodeDispatcher<GameHandler>) buildRoutes.invoke(null);
  }

  private static Map<ScenePhase, Session> buildPhaseSessions() {
    Map<ScenePhase, Session> map = new EnumMap<>(ScenePhase.class);
    map.put(ScenePhase.PRE_AUTH, new Session("s-preauth", null, Stage.GAME));

    Session lobby = new Session("s-lobby", null, Stage.GAME);
    lobby.account("tester");
    map.put(ScenePhase.LOBBY, lobby);

    Session town = new Session("s-town", null, Stage.GAME);
    town.account("tester");
    town.characterId(1001);
    town.villageEntry(true);
    town.currentStage("Village_01");
    map.put(ScenePhase.TOWN, town);

    Session dungeon = new Session("s-dungeon", null, Stage.GAME);
    dungeon.account("tester");
    dungeon.characterId(1001);
    dungeon.villageEntry(false);
    dungeon.currentStage("Stage_01");
    dungeon.dungeonRunId("run-l047-001");
    map.put(ScenePhase.DUNGEON, dungeon);

    Session loading = new Session("s-loading", null, Stage.GAME);
    loading.account("tester");
    loading.characterId(1001);
    loading.villageEntry(true);
    loading.currentStage("Village_01");
    loading.gate().open("l047-matrix-loading");
    map.put(ScenePhase.LOADING, loading);
    return map;
  }

  private static void testPhaseResolution(Map<ScenePhase, Session> sessions) {
    for (var entry : sessions.entrySet()) {
      ScenePhase resolved = SceneOwnership.resolvePhase(entry.getValue());
      check(
          resolved == entry.getKey(),
          "expected phase " + entry.getKey() + " but got " + resolved);
    }
    check(SceneOwnership.resolvePhase(null) == ScenePhase.PRE_AUTH, "null session must be PRE_AUTH");

    Session revoked = new Session("s-revoked", null, Stage.GAME);
    revoked.account("tester");
    revoked.characterId(1001);
    revoked.villageEntry(true);
    revoked.revoke();
    check(SceneOwnership.resolvePhase(revoked) == ScenePhase.PRE_AUTH, "revoked must be PRE_AUTH");

    Session postSelect = new Session("s-post-select", null, Stage.GAME);
    postSelect.account("tester");
    postSelect.characterId(1001);
    check(
        SceneOwnership.resolvePhase(postSelect) == ScenePhase.LOBBY,
        "selected without stage must remain LOBBY");

    Session tutorial = new Session("s-tutorial", null, Stage.GAME);
    tutorial.account("tester");
    tutorial.characterId(1001);
    tutorial.villageEntry(false);
    tutorial.currentStage("TutorialStage_01");
    check(
        SceneOwnership.resolvePhase(tutorial) == ScenePhase.DUNGEON,
        "non-village stage must resolve to DUNGEON");

    Session conflicted = new Session("s-conflicted", null, Stage.GAME);
    conflicted.account("tester");
    conflicted.characterId(1001);
    conflicted.villageEntry(true);
    conflicted.dungeonRunId("run-stale");
    check(
        SceneOwnership.resolvePhase(conflicted) == ScenePhase.DUNGEON,
        "active dungeonRunId must take precedence over villageEntry");
  }

  private static void testFullRoutePolicyCoverage(
      UnifiedOpcodeDispatcher<GameHandler> dispatcher, Map<ScenePhase, Session> sessions) {
    int activeRoutes = 0;
    int coveredRoutes = 0;
    int isolatedCount = 0;
    int unregisteredCount = 0;
    for (int op = 0; op < OPCODE_SPACE; op++) {
      Target<GameHandler> target = dispatcher.resolve(op, true, true);
      check(target != null, "resolved target missing for op=" + op);
      check(target.scenePolicy() != null, "scenePolicy must never be null for op=" + op);
      if (target.preparation() == Preparation.ISOLATED) {
        isolatedCount++;
        check(target.scenePolicy() == ScenePolicy.DENY_ALL, "isolated must be DENY_ALL: " + op);
        assertDeniedInAllPhases(target, sessions);
        continue;
      }
      if (target.preparation() == Preparation.UNREGISTERED) {
        unregisteredCount++;
        check(target.scenePolicy() == ScenePolicy.DENY_ALL, "unregistered must be DENY_ALL: " + op);
        continue;
      }
      activeRoutes++;
      if (target.scenePolicy() != ScenePolicy.DENY_ALL) {
        coveredRoutes++;
      } else {
        throw new AssertionError("active route lacks ScenePolicy: op=0x"
            + Integer.toHexString(op) + " name=" + target.name());
      }
    }
    check(activeRoutes > 0 && activeRoutes == coveredRoutes, "100% active route coverage required");
    check(isolatedCount > 0 && unregisteredCount > 0, "expected isolated and unregistered opcodes");
    System.out.printf(
        "coverage active=%d covered=%d isolated=%d unregistered=%d%n",
        activeRoutes, coveredRoutes, isolatedCount, unregisteredCount);
  }

  private static void testP12BinaryPolicyMatrix(
      UnifiedOpcodeDispatcher<GameHandler> dispatcher, Map<ScenePhase, Session> sessions) {
    int totalBinary = 0;
    int wave1Dungeon = 0;
    int wave2Town = 0;
    int preCharAuth = 0;
    int sharedInGame = 0;
    Set<ScenePhase> dungeonOnly = Set.of(ScenePhase.DUNGEON);
    Set<ScenePhase> townOnly = Set.of(ScenePhase.TOWN);
    Set<ScenePhase> inGameAny = Set.of(ScenePhase.TOWN, ScenePhase.DUNGEON);
    Set<ScenePhase> authNoLoading = Set.of(ScenePhase.LOBBY, ScenePhase.TOWN, ScenePhase.DUNGEON);

    for (int op = 0; op < OPCODE_SPACE; op++) {
      Target<GameHandler> target = dispatcher.resolve(op, true, true);
      if (!"binary".equals(target.name())) {
        continue;
      }
      totalBinary++;
      P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(op);
      check(schema != null, "binary route missing P12 schema: op=0x" + Integer.toHexString(op));
      if (!target.requiresCharacter()) {
        preCharAuth++;
        check(
            target.scenePolicy() == ScenePolicy.ANY_AUTHENTICATED,
            "pre-character binary must stay ANY_AUTHENTICATED: op=0x" + Integer.toHexString(op));
        verifyTargetMatrix(op, target, authNoLoading, sessions);
      } else if (schema.wave() == 1) {
        wave1Dungeon++;
        check(
            target.scenePolicy() == ScenePolicy.DUNGEON_ONLY,
            "Wave-1 binary must be DUNGEON_ONLY: op=0x" + Integer.toHexString(op));
        verifyTargetMatrix(op, target, dungeonOnly, sessions);
      } else if (schema.wave() == 2 && P12_WAVE2_TOWN_SYSTEMS.contains(schema.systemName())) {
        wave2Town++;
        check(
            target.scenePolicy() == ScenePolicy.TOWN_ONLY,
            "Wave-2 town economy binary must be TOWN_ONLY: op=0x"
                + Integer.toHexString(op)
                + " system="
                + schema.systemName());
        verifyTargetMatrix(op, target, townOnly, sessions);
      } else {
        sharedInGame++;
        check(
            target.scenePolicy() == ScenePolicy.IN_GAME_ANY,
            "shared binary must stay IN_GAME_ANY: op=0x" + Integer.toHexString(op));
        verifyTargetMatrix(op, target, inGameAny, sessions);
      }
    }

    check(wave1Dungeon == 39, "expected 39 Wave-1 DUNGEON_ONLY binary routes, got " + wave1Dungeon);
    check(wave2Town == 84, "expected 84 Wave-2 TOWN_ONLY binary routes, got " + wave2Town);
    check(totalBinary == 465, "expected 465 active binary routes, got " + totalBinary);
    check(
        sharedInGame + preCharAuth == 342,
        "expected 342 shared binary routes, got " + (sharedInGame + preCharAuth));
    for (int op : SECOND_PWD_BINARY) {
      Target<GameHandler> target = dispatcher.resolve(op, true, true);
      check(
          target.scenePolicy() == ScenePolicy.ANY_AUTHENTICATED,
          "second-password binary must stay ANY_AUTHENTICATED: op=0x" + Integer.toHexString(op));
    }
    System.out.printf(
        "p12Binary total=%d wave1Dungeon=%d wave2Town=%d preCharAuth=%d sharedInGame=%d%n",
        totalBinary, wave1Dungeon, wave2Town, preCharAuth, sharedInGame);
  }

  private static void testRequestGroupSmugglingMatrix(
      UnifiedOpcodeDispatcher<GameHandler> dispatcher, Map<ScenePhase, Session> sessions) {
    Map<String, List<Integer>> groups = new LinkedHashMap<>();
    Set<Integer> allCodes = new LinkedHashSet<>();
    P4FeatureRouter.register((domain, scope, req, codes) -> recordGroup(groups, allCodes, domain, codes));
    EconomyPacketRouter.register((domain, scope, req, codes) -> recordGroup(groups, allCodes, domain, codes));

    check(groups.size() == 10, "expected 10 RequestGroup domains, got " + groups.size());
    check(allCodes.size() == 53, "expected 53 RequestGroup opcodes, got " + allCodes.size());

    int verifiedCells = 0;
    for (var entry : groups.entrySet()) {
      String domain = entry.getKey();
      for (int op : entry.getValue()) {
        Target<GameHandler> target = dispatcher.resolve(op, true, true);
        check(domain.equals(target.name()), "route name mismatch for op=0x" + Integer.toHexString(op));
        verifiedCells += verifyTargetMatrix(op, target, expectedAllowedPhases(domain, op), sessions);
      }
    }
    check(
        verifiedCells == allCodes.size() * ScenePhase.values().length,
        "expected " + (allCodes.size() * ScenePhase.values().length)
            + " RequestGroup matrix cells, got " + verifiedCells);
  }

  private static void recordGroup(
      Map<String, List<Integer>> groups, Set<Integer> allCodes, String domain, int... codes) {
    List<Integer> list = groups.computeIfAbsent(domain, ignored -> new ArrayList<>());
    for (int code : codes) {
      list.add(code);
      allCodes.add(code);
    }
  }

  private static Set<ScenePhase> expectedAllowedPhases(String domain, int op) {
    if ("character.mail".equals(domain)
        || "character.bank".equals(domain)
        || "economy.order".equals(domain)) {
      return Set.of(ScenePhase.TOWN);
    }
    if ("gateway.settings".equals(domain) && op == 0x80EA) {
      return Set.of(ScenePhase.LOBBY, ScenePhase.TOWN, ScenePhase.DUNGEON);
    }
    return Set.of(ScenePhase.TOWN, ScenePhase.DUNGEON);
  }

  private static void testKeyCrossSceneSmugglingMatrix(
      UnifiedOpcodeDispatcher<GameHandler> dispatcher, Map<ScenePhase, Session> sessions) {
    int[] townOnlyOps = {0xEE28, 0xE760, 0xC660, 0xE61E, 0x2878, 0xBE87, 0xE036, 0x3356, 0x3C1B};
    for (int op : townOnlyOps) {
      verifyTargetMatrix(op, dispatcher.resolve(op, true, true), Set.of(ScenePhase.TOWN), sessions);
    }

    int[] dungeonOnlyOps = {0xA99E, 0xA6B8, 0x04B1, 0xBF61, 0x0968, 0x3BBF, 0x1B1D, 0xD753, 0x825B};
    for (int op : dungeonOnlyOps) {
      verifyTargetMatrix(op, dispatcher.resolve(op, true, true), Set.of(ScenePhase.DUNGEON), sessions);
    }

    int[] lobbyOrPreAuthOps = {52247, 36015, 14686, 27262};
    Set<ScenePhase> lobbyOrPreAuth = Set.of(ScenePhase.PRE_AUTH, ScenePhase.LOBBY);
    for (int op : lobbyOrPreAuthOps) {
      verifyTargetMatrix(op, dispatcher.resolve(op, true, true), lobbyOrPreAuth, sessions);
    }

    Set<ScenePhase> authNoLoading = Set.of(ScenePhase.LOBBY, ScenePhase.TOWN, ScenePhase.DUNGEON);
    for (int op : SECOND_PWD_BINARY) {
      verifyTargetMatrix(op, dispatcher.resolve(op, true, true), authNoLoading, sessions);
    }

    for (int op : LOADING_WHITELIST) {
      Target<GameHandler> target = dispatcher.resolve(op, true, true);
      check(target.allowDuringLoading(), "loading whitelist flag missing for op=" + op);
      check(
          SceneOwnership.allows(sessions.get(ScenePhase.LOADING), target),
          "loading whitelist must allow LOADING for op=" + op);
      check(
          !SceneOwnership.allows(sessions.get(ScenePhase.PRE_AUTH), target),
          "loading whitelist must deny PRE_AUTH for op=" + op);
    }
  }

  private static int verifyTargetMatrix(
      int op,
      Target<GameHandler> target,
      Set<ScenePhase> allowedPhases,
      Map<ScenePhase, Session> sessions) {
    int count = 0;
    for (ScenePhase phase : ScenePhase.values()) {
      boolean expected = allowedPhases.contains(phase);
      Session session = sessions.get(phase);
      boolean actualAllows = SceneOwnership.allows(session, target);
      Decision decision = SceneOwnership.evaluate(session, target);
      check(
          actualAllows == expected && decision.allowed() == expected,
          String.format(
              "matrix mismatch op=0x%04X route=%s phase=%s policy=%s expected=%b actual=%b reason=%s",
              op, target.name(), phase, target.scenePolicy(), expected, actualAllows, decision.reason()));
      count++;
    }
    return count;
  }

  private static void testDefaultDenyAndExplicitBuilderPolicy(Map<ScenePhase, Session> sessions) {
    String[] unknownDomains = {null, "", "   ", "unknown.smuggle", "custom.backdoor", "town", "combat"};
    for (String domain : unknownDomains) {
      check(
          SceneOwnership.defaultPolicyForDomain(domain, true, false) == ScenePolicy.DENY_ALL,
          "unknown domain must default to DENY_ALL: " + domain);
    }

    UnifiedOpcodeDispatcher.Action<GameHandler> noop = (h, s, p) -> {};
    var builder = new UnifiedOpcodeDispatcher.Builder<GameHandler>(op -> op == 0x0019);
    builder.register(Scope.ALL, "unknown.unlisted", Preparation.SESSION, noop, 0x0100);
    builder.register(
        Scope.ALL, "custom.explicitTown", Preparation.SESSION, noop, ScenePolicy.TOWN_ONLY, 0x0101);
    var fallback = new Target<GameHandler>("unregistered", Preparation.UNREGISTERED, noop, true, false, ScenePolicy.IN_GAME_ANY);
    check(fallback.scenePolicy() == ScenePolicy.DENY_ALL, "UNREGISTERED must force DENY_ALL");
    var isolated = new Target<GameHandler>("isolated", Preparation.ISOLATED, null, true, false, ScenePolicy.ANY_AUTHENTICATED);
    check(isolated.scenePolicy() == ScenePolicy.DENY_ALL, "ISOLATED must force DENY_ALL");

    var frozen = builder.freeze(op -> false, op -> false, op -> false, fallback, fallback);
    assertDeniedInAllPhases(frozen.resolve(0x0100, false, false), sessions);
    assertDeniedInAllPhases(frozen.resolve(0x0019, false, false), sessions);
    verifyTargetMatrix(0x0101, frozen.resolve(0x0101, false, false), Set.of(ScenePhase.TOWN), sessions);
  }

  private static void assertDeniedInAllPhases(
      Target<GameHandler> target, Map<ScenePhase, Session> sessions) {
    for (ScenePhase phase : ScenePhase.values()) {
      check(
          !SceneOwnership.allows(sessions.get(phase), target),
          "route=" + target.name() + " must be denied in phase=" + phase);
    }
  }

  private static void testIdentityFrameCompatibility() {
    byte[] valid = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(777).array();
    check(SceneOwnership.matches(777, valid), "matching 0x1DD9 serial must pass");
    check(!SceneOwnership.matches(778, valid), "mismatched 0x1DD9 serial must fail");
    check(!SceneOwnership.matches(0, valid), "zero 0x1DD9 serial must fail");
  }
}
