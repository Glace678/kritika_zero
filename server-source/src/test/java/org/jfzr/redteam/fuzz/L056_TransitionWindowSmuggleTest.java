// 【模块职责】L056 三条未开闸场景迁移空窗实弹复现与 L056_TransitionWindowGuard 胶囊回归测试套件。
// 【上游入口与下游输出】动态枚举 GameHandler.buildRoutes() 全部活动 C2S 协议，在隔离 SQLite 与 Netty EmbeddedChannel 中验证空窗穿透与胶囊拦截。
// 【线程模型与不变量】单 JVM 临时隔离库顺序执行；退出前关闭 P12WaveRouter 批处理引擎与 GameContext，不改动任何存量文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】先执行 python3 server-source/build.py，再以 javac/java 运行本类 main()，禁止硬编码协议总数常量。
package org.jfzr.redteam.fuzz;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.game.GameContext;
import org.jfzr.game.TownTravelSync;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L056_TransitionWindowGuard;
import org.jfzr.redteam.guards.L056_TransitionWindowGuard.DiagnosticsSnapshot;
import org.jfzr.redteam.guards.L056_TransitionWindowGuard.EvaluationDecision;
import org.jfzr.redteam.guards.L056_TransitionWindowGuard.GateOpenOutcome;
import org.jfzr.redteam.guards.L056_TransitionWindowGuard.GateOpenResult;
import org.jfzr.redteam.guards.L056_TransitionWindowGuard.WindowKind;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L056_TransitionWindowSmuggleTest {
  private static final int OP_AWAKENING_MODE = 0x4DF6;
  private static final int OP_LEVEL_REWARD = 0x1F72;
  private static final int OP_INVENTORY_MOVE = 0x0C66;
  private static final int OP_EQUIP_ITEM = 0xB566;
  private static final int OP_STAGE_ENTER_MID = 0xD20F;

  private static final int[] UNENTERED_PROBE_OPCODES = {
      OP_AWAKENING_MODE, OP_LEVEL_REWARD, OP_INVENTORY_MOVE, OP_EQUIP_ITEM, OP_STAGE_ENTER_MID
  };

  private static final int[] GATE_BLOCK_PROBE_OPCODES = {
      OP_AWAKENING_MODE, OP_LEVEL_REWARD, OP_INVENTORY_MOVE, OP_EQUIP_ITEM
  };

  private static final int[] UNENTERED_ALLOWLIST = {
      L056_TransitionWindowGuard.OP_STAGE_ENTER,
      L056_TransitionWindowGuard.OP_REQUEST_SERVER_TIME,
      L056_TransitionWindowGuard.OP_LOGOFF,
      L056_TransitionWindowGuard.OP_SELECT_PLAYER,
      L056_TransitionWindowGuard.OP_LIST_PLAYERS
  };

  private static final byte[] MINIMAL_PAYLOAD = new byte[] {0, 0, 0, 0};

  private record ActiveRoute(int opcode, Target<GameHandler> target) {}

  private L056_TransitionWindowSmuggleTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l056-transition-window-");
    Path dbPath = workDir.resolve("l056_transition.db");
    Path resRoot = prepareMinimalResources(workDir);
    configureProperties(dbPath, resRoot);
    ServerConfig config = ServerConfig.load();
    List<ActiveRoute> activeRoutes = discoverActiveRoutes();
    check(!activeRoutes.isEmpty(), "discovered active C2S route catalog must not be empty");
    verifyRequiredOpcodesPresent(activeRoutes);

    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      bootstrapMinimalTables(db);
      try (GameContext ctx = openTestContext(config, db)) {
        var account = new AccountDao(db).findOrCreate("l056_tw_acc", "");
        CharacterDao.Character actor =
            new CharacterDao(db).create(account.id(), 0, "L056TwHero", 11);
        check(actor != null && actor.id() > 0, "fixture character creation failed");
        GameHandler gameHandler = new GameHandler(ctx);
        try {
          L056_TransitionWindowGuard.resetDiagnosticsForTest();
          verifyCase1UnenteredPostSelect(ctx, gameHandler, account.id(), actor, activeRoutes);
          verifyCase2VillageTravelReset(ctx, gameHandler, account.id(), actor);
          verifyCase3RechallengeReset(ctx, gameHandler, account.id(), actor);
          verifyCase4TerminalGatesNeverReopen(account.id(), actor);
          verifyNullSafetyAndKillSwitch(actor);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
    }
    System.out.println("PASS: L056_TransitionWindowSmuggleTest");
  }

  private static void verifyCase1UnenteredPostSelect(
      GameContext ctx,
      GameHandler handler,
      long accountId,
      CharacterDao.Character actor,
      List<ActiveRoute> activeRoutes)
      throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newAuthenticatedSession("l056-case1-unentered", ctx, channel, accountId);
      session.selectCharacter(actor);
      check(session.characterId() > 0, "Case1: characterId must be > 0 after selectCharacter");
      check(session.currentStage() == null, "Case1: currentStage must be null before 0x67EE");
      check(!session.gate().isOpen(), "Case1 baseline: gateOpen must be false after selectCharacter");

      long blockedBefore = readLoadingGateBlockedHits(handler);
      int baselineOutbound = 0;
      for (int op : UNENTERED_PROBE_OPCODES) {
        baselineOutbound += sendAndCountOutbound(handler, session, channel, op, MINIMAL_PAYLOAD);
      }
      long blockedDelta = readLoadingGateBlockedHits(handler) - blockedBefore;
      check(blockedDelta == 0L, "Case1 baseline: loadingGateBlockedHits delta expected 0, got " + blockedDelta);

      L056_TransitionWindowGuard.resetDiagnosticsForTest();
      int allowedCount = 0;
      int blockedCount = 0;
      Set<Integer> expectedAllow = L056_TransitionWindowGuard.unenteredAllowlist();
      for (ActiveRoute route : activeRoutes) {
        int op = route.opcode();
        EvaluationDecision decision =
            L056_TransitionWindowGuard.evaluateUnenteredStage(session, op);
        check(
            decision.windowKind() == WindowKind.UNENTERED_POST_SELECT,
            "Case1 guard: expected UNENTERED_POST_SELECT for " + decision.opcodeHex());
        if (expectedAllow.contains(op)) {
          check(decision.allowed(), "Case1 guard: allowlist opcode must pass " + decision.opcodeHex());
          allowedCount++;
        } else {
          check(!decision.allowed(), "Case1 guard: non-allowlist opcode must block " + decision.opcodeHex());
          blockedCount++;
        }
      }
      for (int op : UNENTERED_ALLOWLIST) {
        EvaluationDecision decision =
            L056_TransitionWindowGuard.evaluateUnenteredStage(session, op);
        check(decision.allowed(), "Case1 guard: mandatory control frame must pass 0x" + Integer.toHexString(op));
      }
      for (int op : UNENTERED_PROBE_OPCODES) {
        EvaluationDecision decision =
            L056_TransitionWindowGuard.evaluateUnenteredStage(session, op);
        check(!decision.allowed(), "Case1 guard: high-risk opcode must block 0x" + Integer.toHexString(op));
      }
      check(
          L056_TransitionWindowGuard.blockedCount() == blockedCount + UNENTERED_PROBE_OPCODES.length,
          "Case1 guard: blockedCount mismatch");

      session.currentStage("FixtureVillage");
      session.villageEntry(true);
      EvaluationDecision afterEnter =
          L056_TransitionWindowGuard.evaluateUnenteredStage(session, OP_INVENTORY_MOVE);
      check(afterEnter.allowed(), "Case1 guard: entered stage must not false-positive block");

      System.out.printf(
          "CASE1_UNENTERED: activeRoutes=%d baselineGateOpen=false baselineBlockedDelta=%d "
              + "baselineOutbound=%d guardAllowed=%d guardBlocked=%d%n",
          activeRoutes.size(), blockedDelta, baselineOutbound, allowedCount, blockedCount);
    } finally {
      closeQuietly(channel);
    }
  }

  private static void verifyCase2VillageTravelReset(
      GameContext ctx,
      GameHandler handler,
      long accountId,
      CharacterDao.Character actor)
      throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newAuthenticatedSession("l056-case2-travel", ctx, channel, accountId);
      session.selectCharacter(actor);
      session.currentStage("FixtureVillage");
      session.villageEntry(true);
      session.identityFrameSent(true);

      TownTravelSync.completeVillageTravel(ctx, session, "FixtureVillageB", "Sector01");
      drainOutbound(channel);
      check(!session.gate().isOpen(), "Case2 baseline: gate must be closed after village travel discard");

      long baselineBefore = readLoadingGateBlockedHits(handler);
      int baselineOutbound = 0;
      for (int op : GATE_BLOCK_PROBE_OPCODES) {
        baselineOutbound += sendAndCountOutbound(handler, session, channel, op, MINIMAL_PAYLOAD);
      }
      long baselineDelta = readLoadingGateBlockedHits(handler) - baselineBefore;
      check(baselineDelta == 0L, "Case2 baseline: loadingGateBlockedHits delta expected 0, got " + baselineDelta);

      GateOpenResult openResult =
          L056_TransitionWindowGuard.ensureGateOpenedAfterReset(
              session, "TownTravelSync.resetVillageTravelState(0xEE28/0xE760)");
      check(openResult.outcome() == GateOpenOutcome.OPENED, "Case2 guard: expected OPENED, got " + openResult);
      check(openResult.windowKind() == WindowKind.VILLAGE_TRAVEL_PENDING, "Case2 guard: wrong windowKind");
      check(session.gate().isOpen(), "Case2 guard: session.gate().isOpen() must be true");

      long guardedBefore = readLoadingGateBlockedHits(handler);
      int guardedOutbound = 0;
      for (int op : GATE_BLOCK_PROBE_OPCODES) {
        guardedOutbound += sendAndCountOutbound(handler, session, channel, op, MINIMAL_PAYLOAD);
      }
      long guardedDelta = readLoadingGateBlockedHits(handler) - guardedBefore;
      check(
          guardedDelta == GATE_BLOCK_PROBE_OPCODES.length,
          "Case2 guard: expected " + GATE_BLOCK_PROBE_OPCODES.length + " gate blocks, got " + guardedDelta);
      check(guardedOutbound == 0, "Case2 guard: blocked packets must emit 0 outbound frames, got " + guardedOutbound);

      long heartbeatBefore = readLoadingGateBlockedHits(handler);
      sendAndCountOutbound(
          handler, session, channel, L056_TransitionWindowGuard.OP_REQUEST_SERVER_TIME, new byte[0]);
      check(
          readLoadingGateBlockedHits(handler) == heartbeatBefore,
          "Case2 guard: heartbeat 0xAA5B must not be blocked by LoadingGate");

      System.out.printf(
          "CASE2_VILLAGE_TRAVEL: baselineBlockedDelta=%d baselineOutbound=%d "
              + "guardedGateOpen=%s guardedBlockedDelta=%d/%d guardedOutbound=%d%n",
          baselineDelta,
          baselineOutbound,
          session.gate().isOpen(),
          guardedDelta,
          GATE_BLOCK_PROBE_OPCODES.length,
          guardedOutbound);
    } finally {
      closeQuietly(channel);
    }
  }

  private static void verifyCase3RechallengeReset(
      GameContext ctx,
      GameHandler handler,
      long accountId,
      CharacterDao.Character actor)
      throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newAuthenticatedSession("l056-case3-rechallenge", ctx, channel, accountId);
      session.selectCharacter(actor);
      session.currentStage("FixtureStage");
      session.villageEntry(false);
      session.dungeonRunId("run-before-rechallenge");
      session.combatPlayerHp(500.0);

      invokeResetSessionCombatRoomForRechallenge((int) actor.id(), session, "run-before-rechallenge");
      drainOutbound(channel);
      check(!session.gate().isOpen(), "Case3 baseline: gate must be closed after rechallenge reset");

      long baselineBefore = readLoadingGateBlockedHits(handler);
      int baselineOutbound = 0;
      for (int op : GATE_BLOCK_PROBE_OPCODES) {
        baselineOutbound += sendAndCountOutbound(handler, session, channel, op, MINIMAL_PAYLOAD);
      }
      long baselineDelta = readLoadingGateBlockedHits(handler) - baselineBefore;
      check(baselineDelta == 0L, "Case3 baseline: loadingGateBlockedHits delta expected 0, got " + baselineDelta);

      GateOpenResult openResult =
          L056_TransitionWindowGuard.ensureGateOpenedAfterReset(
              session, "StageLobbyStateStore.resetSessionCombatRoomForRechallenge(0xBDD4)");
      check(openResult.outcome() == GateOpenOutcome.OPENED, "Case3 guard: expected OPENED, got " + openResult);
      check(openResult.windowKind() == WindowKind.RECHALLENGE_PENDING, "Case3 guard: wrong windowKind");
      check(session.gate().isOpen(), "Case3 guard: session.gate().isOpen() must be true");

      long guardedBefore = readLoadingGateBlockedHits(handler);
      int guardedOutbound = 0;
      for (int op : GATE_BLOCK_PROBE_OPCODES) {
        guardedOutbound += sendAndCountOutbound(handler, session, channel, op, MINIMAL_PAYLOAD);
      }
      long guardedDelta = readLoadingGateBlockedHits(handler) - guardedBefore;
      check(
          guardedDelta == GATE_BLOCK_PROBE_OPCODES.length,
          "Case3 guard: expected " + GATE_BLOCK_PROBE_OPCODES.length + " gate blocks, got " + guardedDelta);
      check(guardedOutbound == 0, "Case3 guard: blocked packets must emit 0 outbound frames, got " + guardedOutbound);

      System.out.printf(
          "CASE3_RECHALLENGE: baselineBlockedDelta=%d baselineOutbound=%d "
              + "guardedGateOpen=%s guardedBlockedDelta=%d/%d guardedOutbound=%d%n",
          baselineDelta,
          baselineOutbound,
          session.gate().isOpen(),
          guardedDelta,
          GATE_BLOCK_PROBE_OPCODES.length,
          guardedOutbound);
    } finally {
      closeQuietly(channel);
    }
  }

  private static void verifyCase4TerminalGatesNeverReopen(
      long accountId, CharacterDao.Character actor) throws Exception {
    EmbeddedChannel overflowChannel = new EmbeddedChannel();
    EmbeddedChannel expiredChannel = new EmbeddedChannel();
    try {
      Session overflowSession = new Session("l056-case4-overflow", overflowChannel, Stage.GAME);
      overflowSession.account("l056_tw_acc");
      overflowSession.accountId(accountId);
      overflowSession.selectCharacter(actor);
      LoadingGate overflowGate = overflowSession.gate();
      overflowGate.open("overflow-seed");
      for (int i = 0; i <= LoadingGate.MAX_BUFFERED_FRAMES; i++) {
        overflowGate.intercept(0xF704, MINIMAL_PAYLOAD);
      }
      check(overflowGate.overflowed(), "Case4: gate must be in overflowed state");
      check(!overflowGate.isOpen(), "Case4: overflowed gate must not be open");

      GateOpenResult overflowResult =
          L056_TransitionWindowGuard.ensureGateOpenedAfterReset(
              overflowSession, "TownTravelSync.resetVillageTravelState");
      check(
          overflowResult.outcome() == GateOpenOutcome.SKIPPED_TERMINAL_OVERFLOWED,
          "Case4: overflowed gate must not reopen, got " + overflowResult);
      check(overflowResult.isTerminalBlocked(), "Case4: overflow result must report terminal blocked");
      check(!overflowGate.isOpen(), "Case4: overflowed gate must remain closed");

      Session expiredSession = new Session("l056-case4-expired", expiredChannel, Stage.GAME);
      expiredSession.account("l056_tw_acc");
      expiredSession.accountId(accountId);
      expiredSession.selectCharacter(actor);
      LoadingGate expiredGate = expiredSession.gate();
      expiredGate.open("expired-seed");
      backdateOpenedAt(expiredGate, System.currentTimeMillis() - LoadingGate.TIMEOUT_MS - 5_000L);
      check(expiredGate.expired(), "Case4: gate must be in expired state");
      check(!expiredGate.isOpen(), "Case4: expired gate must not be open");

      GateOpenResult expiredResult =
          L056_TransitionWindowGuard.ensureGateOpenedAfterReset(
              expiredSession, "StageLobbyStateStore.resetSessionCombatRoomForRechallenge");
      check(
          expiredResult.outcome() == GateOpenOutcome.SKIPPED_TERMINAL_EXPIRED,
          "Case4: expired gate must not reopen, got " + expiredResult);
      check(expiredResult.isTerminalBlocked(), "Case4: expired result must report terminal blocked");
      check(!expiredGate.isOpen(), "Case4: expired gate must remain closed");

      DiagnosticsSnapshot snap = L056_TransitionWindowGuard.snapshot();
      check(snap.terminalGateSkipped() >= 2L, "Case4: terminalGateSkipped must be >= 2");
      System.out.printf(
          "CASE4_TERMINAL_GATES: overflowOutcome=%s expiredOutcome=%s terminalSkipped=%d%n",
          overflowResult.outcome(), expiredResult.outcome(), snap.terminalGateSkipped());
    } finally {
      closeQuietly(overflowChannel);
      closeQuietly(expiredChannel);
    }
  }

  private static void verifyNullSafetyAndKillSwitch(CharacterDao.Character actor) {
    GateOpenResult nullResult = L056_TransitionWindowGuard.ensureGateOpenedAfterReset(null, null);
    check(
        nullResult.outcome() == GateOpenOutcome.SKIPPED_NULL_OR_NO_GATE,
        "null session must safely return SKIPPED_NULL_OR_NO_GATE");
    EvaluationDecision nullEval =
        L056_TransitionWindowGuard.evaluateUnenteredStage(null, OP_AWAKENING_MODE);
    check(nullEval.allowed(), "null session must not throw NPE");

    String previous = System.getProperty(L056_TransitionWindowGuard.ENABLED_PROPERTY);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      System.setProperty(L056_TransitionWindowGuard.ENABLED_PROPERTY, "false");
      Session session = new Session("l056-killswitch", channel, Stage.GAME);
      session.account("l056_tw_acc");
      session.accountId(actor.accountId());
      session.selectCharacter(actor);
      check(
          !L056_TransitionWindowGuard.shouldBlockUnenteredStage(session, OP_AWAKENING_MODE),
          "disabled guard must bypass unentered check");
      check(
          L056_TransitionWindowGuard.ensureGateOpenedAfterReset(session, "village travel").outcome()
              == GateOpenOutcome.SKIPPED_DISABLED,
          "disabled guard must return SKIPPED_DISABLED");
    } finally {
      restoreProperty(L056_TransitionWindowGuard.ENABLED_PROPERTY, previous);
      closeQuietly(channel);
    }
  }

  private static Session newAuthenticatedSession(
      String id, GameContext ctx, EmbeddedChannel channel, long accountId) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account("l056_tw_acc");
    session.accountId(accountId);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static int sendAndCountOutbound(
      GameHandler handler, Session session, EmbeddedChannel channel, int opcode, byte[] payload) {
    drainOutbound(channel);
    handler.onPacket(session, new Packet(opcode, payload));
    return drainOutbound(channel);
  }

  private static void verifyRequiredOpcodesPresent(List<ActiveRoute> activeRoutes) {
    Set<Integer> discovered = new LinkedHashSet<>();
    for (ActiveRoute route : activeRoutes) {
      discovered.add(route.opcode());
    }
    for (int op : UNENTERED_ALLOWLIST) {
      check(discovered.contains(op), "expected allowlist opcode in active catalog: 0x" + Integer.toHexString(op));
    }
    for (int op : UNENTERED_PROBE_OPCODES) {
      check(discovered.contains(op), "expected probe opcode in active catalog: 0x" + Integer.toHexString(op));
    }
  }

  @SuppressWarnings("unchecked")
  private static List<ActiveRoute> discoverActiveRoutes() throws Exception {
    Method method = GameHandler.class.getDeclaredMethod("buildRoutes");
    method.setAccessible(true);
    UnifiedOpcodeDispatcher<GameHandler> dispatcher =
        (UnifiedOpcodeDispatcher<GameHandler>) method.invoke(null);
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

  private static long readLoadingGateBlockedHits(GameHandler handler) throws Exception {
    Method method = GameHandler.class.getDeclaredMethod("loadingGateBlockedHits");
    method.setAccessible(true);
    return (long) method.invoke(handler);
  }

  private static void invokeResetSessionCombatRoomForRechallenge(
      int characterId, Session session, String oldRunKey) throws Exception {
    Method method =
        StageLobbyStateStore.class.getDeclaredMethod(
            "resetSessionCombatRoomForRechallenge",
            P12WaveStateDao.class,
            int.class,
            Session.class,
            String.class);
    method.setAccessible(true);
    method.invoke(null, null, characterId, session, oldRunKey);
  }

  private static void backdateOpenedAt(LoadingGate gate, long timestampMillis) throws Exception {
    Field field = LoadingGate.class.getDeclaredField("openedAt");
    field.setAccessible(true);
    field.setLong(gate, timestampMillis);
  }

  private static Path prepareMinimalResources(Path workDir) throws Exception {
    Path resourceRoot = workDir.resolve("resource");
    Path formula = resourceRoot.resolve("Common/Script/Formula/ScoreFomula.lua");
    Files.createDirectories(formula.getParent());
    Files.writeString(
        formula,
        "function CalculateScore(avgChainkill, avgMultikill)\n"
            + "  return avgChainkill * 1.0 + avgMultikill * 1.0\n"
            + "end\n",
        StandardCharsets.ISO_8859_1);
    return resourceRoot;
  }

  private static void configureProperties(Path dbPath, Path resRoot) {
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resRoot.toString());
    System.setProperty("jfzr.resourceRoot", resRoot.toString());
    System.setProperty("jfzr.keepalive.enabled", "false");
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");
  }

  private static void bootstrapMinimalTables(Database db) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo("
              + "row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT, DefaultStage TEXT)");
      stmt.execute(
          "INSERT INTO ClassInfo(ClassType, Id, DefaultStage)"
              + " VALUES ('11', 'WARRIOR', 'FixtureStage')");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, StageType TEXT,"
              + " DefaultSector TEXT, ClearExp INTEGER, ClearGold INTEGER)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS Quest("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      stmt.execute(
          "INSERT OR IGNORE INTO gameplay_setting(key, value)"
              + " VALUES ('default_village', 'FixtureVillage')");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS class_skill("
              + "class_code TEXT, skill_id TEXT, source TEXT, sort_idx INTEGER)");
    }
  }

  private static GameContext openTestContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static int drainOutbound(EmbeddedChannel channel) {
    if (channel == null) {
      return 0;
    }
    int count = 0;
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      count++;
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
    }
    return count;
  }

  private static void closeQuietly(EmbeddedChannel channel) {
    if (channel != null) {
      channel.finishAndReleaseAll();
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
