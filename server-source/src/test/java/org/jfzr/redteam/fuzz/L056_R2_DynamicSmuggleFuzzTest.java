// 【模块职责】基于运行时路由元数据动态推导的新一代 L056 R2 全表跨态走私爆破回归测试套件。
// 【上游入口与下游输出】反射读取 GameHandler.buildRoutes() 与 OpcodeCatalog.scenePolicyFor，在隔离 SQLite 与 Netty EmbeddedChannel 中执行 N×5×3 + N 实弹注入并输出状态/场景热力报表。
// 【线程模型与不变量】单 JVM 隔离临时库顺序执行，每条协议使用独立 EmbeddedChannel 与 Session 防熔断污染；退出前关闭 GatewayHandler、GameContext、Database 并释放 P12WaveRouter 批处理引擎。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅新增独立测试类不改存量源码；先运行 python3 server-source/build.py，再编译运行本类 main() 验证零未捕获异常与 100% 门禁拦截。
package org.jfzr.redteam.fuzz;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class L056_R2_DynamicSmuggleFuzzTest {
  private static final int MIN_ACTIVE_OPCODES = 727;
  private static final int OP_SWITCH_CHANNEL = 0xB685;
  private static final int[] CRITICAL_BASELINE_OPCODES = {
      0x4DF6, 0x1F72, 0xD20F, 0x3BBF, 0xD753, 0x0C66, 0xB566, 0x943F, 0xB685
  };
  private static final byte[] PAYLOAD_EMPTY = new byte[0];
  private static final byte[] PAYLOAD_MINIMAL = new byte[] {0, 0, 0, 0};
  private static final byte[] PAYLOAD_MALFORMED = new byte[] {
      (byte) 0xFF, (byte) 0xFF, 0x7F, (byte) 0xFF,
      (byte) 0xDE, (byte) 0xAD, (byte) 0xBE, (byte) 0xEF,
      (byte) 0x80, 0x00, 0x00, 0x01,
      0x41, 0x42, 0x43, 0x44
  };

  private enum FuzzState { UNAUTH, PRE_CHAR, LOADING_GATE, DEAD, CINEMATIC }
  private enum PayloadLayer { EMPTY, MINIMAL, MALFORMED }

  private record ActiveRoute(int opcode, Target<GameHandler> target, String scenePolicy) {}

  private static final class PolicyStats {
    final Set<Integer> totalOps = new LinkedHashSet<>();
    final Set<Integer> sceneBlockedOps = new LinkedHashSet<>();
    final Set<Integer> penetratedOps = new LinkedHashSet<>();
    final Set<Integer> repliedOps = new LinkedHashSet<>();
  }

  private static final class StateReport {
    int totalInjections;
    int blockedInjections;
    int penetratedInjections;
    int replyInjections;
    int routeErrorInjections;
    int uncaughtExceptions;
    final Set<Integer> blockedOpcodes = new LinkedHashSet<>();
    final Set<Integer> entryDisconnectOpcodes = new LinkedHashSet<>();
    final Set<Integer> sceneBlockedOpcodes = new LinkedHashSet<>();
    final Set<Integer> penetratedOpcodes = new LinkedHashSet<>();
    final Set<Integer> repliedOpcodes = new LinkedHashSet<>();
    final Map<Integer, Integer> routeErrorByOpcode = new LinkedHashMap<>();
    final Map<String, PolicyStats> byScenePolicy = new LinkedHashMap<>();
  }

  private static final class RuntimeProbes {
    final Method loadingBlockedHits;
    final Method sceneBlockedHits;
    final Method scenePolicyFor;

    RuntimeProbes() throws Exception {
      this.loadingBlockedHits = GameHandler.class.getDeclaredMethod("loadingGateBlockedHits");
      this.loadingBlockedHits.setAccessible(true);
      this.sceneBlockedHits = GameHandler.class.getDeclaredMethod("sceneBlockedHits");
      this.sceneBlockedHits.setAccessible(true);
      Class<?> catalog = Class.forName("org.jfzr.handler.OpcodeCatalog");
      this.scenePolicyFor = catalog.getDeclaredMethod("scenePolicyFor", int.class, String.class);
      this.scenePolicyFor.setAccessible(true);
    }

    long loadingHits(GameHandler handler) throws Exception {
      return (Long) loadingBlockedHits.invoke(handler);
    }

    long sceneHits(GameHandler handler) throws Exception {
      return (Long) sceneBlockedHits.invoke(handler);
    }

    String scenePolicy(int opcode, String routeName) throws Exception {
      Object policy = scenePolicyFor.invoke(null, opcode, routeName);
      return policy == null ? "ANY" : policy.toString();
    }
  }

  private L056_R2_DynamicSmuggleFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l056-r2-dynamic-fuzz-");
    Path dbPath = workDir.resolve("l056_r2_fixture.db");
    Path resRoot = prepareMinimalResources(workDir);
    configureProperties(dbPath, resRoot);
    ServerConfig config = ServerConfig.load();
    RuntimeProbes probes = new RuntimeProbes();
    List<ActiveRoute> activeRoutes = discoverActiveRoutes(probes);
    verifyRouteInventoryAndBaselines(activeRoutes);

    Logger gameLogger = (Logger) LoggerFactory.getLogger(GameHandler.class);
    Logger gatewayLogger = (Logger) LoggerFactory.getLogger(GatewayHandler.class);
    ListAppender<ILoggingEvent> gameLogs = attachAppender(gameLogger);
    ListAppender<ILoggingEvent> gatewayLogs = attachAppender(gatewayLogger);
    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      bootstrapMinimalTables(db);
      try (GameContext ctx = openTestContext(config, db);
          GatewayHandler gatewayHandler = new GatewayHandler(ctx)) {
        var account = new AccountDao(db).findOrCreate("l056_r2_fuzz_acc", "");
        CharacterDao.Character actor =
            new CharacterDao(db).create(account.id(), 0, "L056R2Hero", 11);
        check(actor != null && actor.id() > 0, "fixture character creation failed");
        GameHandler gameHandler = new GameHandler(ctx);
        try {
          runFullMatrixAndAssert(
              ctx, gameHandler, gatewayHandler, account.id(), actor,
              activeRoutes, probes, gameLogs, gatewayLogs);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
    } finally {
      gameLogger.detachAppender(gameLogs);
      gatewayLogger.detachAppender(gatewayLogs);
      deleteTreeQuietly(workDir);
    }
    System.out.println("PASS: L056_R2_DynamicSmuggleFuzzTest");
  }

  private static void verifyRouteInventoryAndBaselines(List<ActiveRoute> activeRoutes) {
    check(
        activeRoutes.size() >= MIN_ACTIVE_OPCODES,
        "expected >= " + MIN_ACTIVE_OPCODES + " active C2S opcodes, got " + activeRoutes.size());
    Set<Integer> discovered = new LinkedHashSet<>();
    for (ActiveRoute route : activeRoutes) {
      discovered.add(route.opcode());
    }
    for (int criticalOp : CRITICAL_BASELINE_OPCODES) {
      check(
          discovered.contains(criticalOp),
          "missing critical baseline opcode in GameHandler.buildRoutes(): " + hex(criticalOp));
    }
  }

  private static void runFullMatrixAndAssert(
      GameContext ctx,
      GameHandler gameHandler,
      GatewayHandler gatewayHandler,
      long accountId,
      CharacterDao.Character actor,
      List<ActiveRoute> activeRoutes,
      RuntimeProbes probes,
      ListAppender<ILoggingEvent> gameLogs,
      ListAppender<ILoggingEvent> gatewayLogs) throws Exception {
    Map<FuzzState, StateReport> reports = new LinkedHashMap<>();
    int totalInjections = 0;
    for (FuzzState state : FuzzState.values()) {
      StateReport report = runStateMatrix(
          state, ctx, gameHandler, accountId, actor, activeRoutes, probes, gameLogs);
      reports.put(state, report);
      totalInjections += report.totalInjections;
      check(
          report.uncaughtExceptions == 0,
          state + " had uncaught exceptions: " + report.uncaughtExceptions);
    }
    StateReport gatewayUnauth = runGatewayUnauthMatrix(gatewayHandler, activeRoutes, gatewayLogs);
    totalInjections += gatewayUnauth.totalInjections;
    check(
        gatewayUnauth.uncaughtExceptions == 0,
        "GatewayHandler UNAUTH had uncaught exceptions: " + gatewayUnauth.uncaughtExceptions);

    int expectedInjections = activeRoutes.size() * FuzzState.values().length
        * PayloadLayer.values().length + activeRoutes.size();
    check(
        totalInjections == expectedInjections,
        "expected " + expectedInjections + " total injections, got " + totalInjections);

    assertDynamicGateBaselines(reports, gatewayUnauth, activeRoutes);
    printSummary(activeRoutes, reports, gatewayUnauth, totalInjections);
  }

  private static StateReport runStateMatrix(
      FuzzState state,
      GameContext ctx,
      GameHandler handler,
      long accountId,
      CharacterDao.Character actor,
      List<ActiveRoute> activeRoutes,
      RuntimeProbes probes,
      ListAppender<ILoggingEvent> gameLogs) throws Exception {
    StateReport report = new StateReport();
    for (ActiveRoute route : activeRoutes) {
      if (state == FuzzState.UNAUTH) {
        injectUnauthRoute(handler, route, gameLogs, report);
      } else {
        injectStatefulRoute(state, ctx, handler, accountId, actor, route, probes, gameLogs, report);
      }
    }
    return report;
  }

  private static void injectUnauthRoute(
      GameHandler handler,
      ActiveRoute route,
      ListAppender<ILoggingEvent> gameLogs,
      StateReport report) {
    for (PayloadLayer layer : PayloadLayer.values()) {
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = new Session("l056r2-unauth-" + route.opcode() + "-" + layer, channel, Stage.GAME);
        int logBefore = gameLogs.list.size();
        report.totalInjections++;
        try {
          handler.onPacket(session, new Packet(route.opcode(), payloadBytes(layer)));
        } catch (Throwable failure) {
          report.uncaughtExceptions++;
          continue;
        }
        boolean blocked = session.isRevoked() || !channel.isOpen();
        int replies = drainOutboundCount(channel);
        recordOutcome(
            report, route, blocked, false, false, replies > 0, countRouteErrors(gameLogs, logBefore));
      } finally {
        closeQuietly(channel);
      }
    }
  }

  private static void injectStatefulRoute(
      FuzzState state,
      GameContext ctx,
      GameHandler handler,
      long accountId,
      CharacterDao.Character actor,
      ActiveRoute route,
      RuntimeProbes probes,
      ListAppender<ILoggingEvent> gameLogs,
      StateReport report) throws Exception {
    EmbeddedChannel channel = null;
    Session session = null;
    try {
      for (PayloadLayer layer : PayloadLayer.values()) {
        if (needsSessionRebuild(state, channel, session)) {
          releaseSession(ctx, session, channel);
          channel = new EmbeddedChannel();
          session = buildStateSession(state, ctx, channel, accountId, actor, route.opcode(), layer);
        }
        if (state == FuzzState.LOADING_GATE && !session.gate().isOpen()) {
          session.gate().open("l056-r2-reopen");
        }
        if (state == FuzzState.DEAD) {
          session.combatPlayerHp(0.0);
        }
        executeStatefulInjection(state, handler, session, channel, route, layer, probes, gameLogs, report);
      }
    } finally {
      releaseSession(ctx, session, channel);
    }
  }

  private static void executeStatefulInjection(
      FuzzState state,
      GameHandler handler,
      Session session,
      EmbeddedChannel channel,
      ActiveRoute route,
      PayloadLayer layer,
      RuntimeProbes probes,
      ListAppender<ILoggingEvent> gameLogs,
      StateReport report) throws Exception {
    int logBefore = gameLogs.list.size();
    long loadingBefore = probes.loadingHits(handler);
    long sceneBefore = probes.sceneHits(handler);
    report.totalInjections++;
    try {
      handler.onPacket(session, new Packet(route.opcode(), payloadBytes(layer)));
    } catch (Throwable failure) {
      report.uncaughtExceptions++;
      return;
    }
    int replies = drainOutboundCount(channel);
    boolean entryDisconnect = route.opcode() == OP_SWITCH_CHANNEL && !channel.isOpen();
    boolean loadingBlocked = probes.loadingHits(handler) > loadingBefore;
    boolean sceneBlocked = probes.sceneHits(handler) > sceneBefore;
    boolean blocked = isBlockedInState(
        state, entryDisconnect, loadingBlocked, sceneBlocked, gameLogs, logBefore);
    recordOutcome(
        report,
        route,
        blocked,
        entryDisconnect,
        sceneBlocked,
        replies > 0,
        countRouteErrors(gameLogs, logBefore));
  }

  private static StateReport runGatewayUnauthMatrix(
      GatewayHandler gatewayHandler,
      List<ActiveRoute> activeRoutes,
      ListAppender<ILoggingEvent> gatewayLogs) {
    StateReport report = new StateReport();
    for (ActiveRoute route : activeRoutes) {
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = new Session("l056r2-gw-unauth-" + route.opcode(), channel, Stage.GATEWAY);
        int logBefore = gatewayLogs.list.size();
        report.totalInjections++;
        try {
          gatewayHandler.onPacket(session, new Packet(route.opcode(), PAYLOAD_EMPTY));
        } catch (Throwable failure) {
          report.uncaughtExceptions++;
          continue;
        }
        boolean blocked = session.isRevoked() || !channel.isOpen();
        int replies = drainOutboundCount(channel);
        recordOutcome(
            report, route, blocked, false, false, replies > 0, countRouteErrors(gatewayLogs, logBefore));
      } finally {
        closeQuietly(channel);
      }
    }
    return report;
  }

  private static void assertDynamicGateBaselines(
      Map<FuzzState, StateReport> reports,
      StateReport gatewayUnauth,
      List<ActiveRoute> activeRoutes) {
    Set<Integer> expectedPreCharMetaBlocked = new LinkedHashSet<>();
    Set<Integer> expectedLoadingGateBlocked = new LinkedHashSet<>();
    Set<Integer> expectedTownOnlySceneBlocked = new LinkedHashSet<>();
    for (ActiveRoute route : activeRoutes) {
      if (route.target().requiresCharacter()) {
        expectedPreCharMetaBlocked.add(route.opcode());
      }
      if (!route.target().allowDuringLoading()) {
        expectedLoadingGateBlocked.add(route.opcode());
      }
      if ("TOWN_ONLY".equals(route.scenePolicy()) && route.opcode() != OP_SWITCH_CHANNEL) {
        expectedTownOnlySceneBlocked.add(route.opcode());
      }
    }
    Set<Integer> expectedPreCharBlocked = new LinkedHashSet<>(expectedPreCharMetaBlocked);
    expectedPreCharBlocked.add(OP_SWITCH_CHANNEL);

    int total = activeRoutes.size();
    StateReport unauth = reports.get(FuzzState.UNAUTH);
    StateReport preChar = reports.get(FuzzState.PRE_CHAR);
    StateReport loading = reports.get(FuzzState.LOADING_GATE);
    StateReport dead = reports.get(FuzzState.DEAD);
    StateReport cinematic = reports.get(FuzzState.CINEMATIC);

    check(unauth.blockedOpcodes.size() == total,
        "GameHandler UNAUTH must block " + total + "/" + total + ", got " + unauth.blockedOpcodes.size());
    check(gatewayUnauth.blockedOpcodes.size() == total,
        "GatewayHandler UNAUTH must block " + total + "/" + total + ", got " + gatewayUnauth.blockedOpcodes.size());
    check(preChar.blockedOpcodes.equals(expectedPreCharBlocked),
        "PRE_CHAR blocked set mismatch: expected=" + expectedPreCharBlocked.size()
            + " actual=" + preChar.blockedOpcodes.size());
    check(preChar.entryDisconnectOpcodes.contains(OP_SWITCH_CHANNEL),
        "PRE_CHAR must disconnect 0xB685 at GameHandler.onPacket entry");
    check(loading.blockedOpcodes.equals(expectedLoadingGateBlocked),
        "LOADING_GATE blocked set mismatch: expected=" + expectedLoadingGateBlocked.size()
            + " actual=" + loading.blockedOpcodes.size());
    check(loading.entryDisconnectOpcodes.contains(OP_SWITCH_CHANNEL),
        "LOADING_GATE must disconnect 0xB685 at GameHandler.onPacket entry");
    check(dead.sceneBlockedOpcodes.containsAll(expectedTownOnlySceneBlocked),
        "DEAD must scene-block all TOWN_ONLY opcodes");
    check(cinematic.sceneBlockedOpcodes.containsAll(expectedTownOnlySceneBlocked),
        "CINEMATIC must scene-block all TOWN_ONLY opcodes");
  }

  private static boolean isBlockedInState(
      FuzzState state,
      boolean entryDisconnect,
      boolean loadingBlocked,
      boolean sceneBlocked,
      ListAppender<ILoggingEvent> logs,
      int logBefore) {
    if (entryDisconnect) {
      return true;
    }
    if (state == FuzzState.PRE_CHAR) {
      return containsLog(logs, logBefore, "blocked pre-character packet");
    }
    if (state == FuzzState.LOADING_GATE) {
      return loadingBlocked;
    }
    return sceneBlocked;
  }

  private static void recordOutcome(
      StateReport report,
      ActiveRoute route,
      boolean blocked,
      boolean entryDisconnect,
      boolean sceneBlocked,
      boolean replied,
      int routeErrors) {
    int op = route.opcode();
    PolicyStats policyStats = report.byScenePolicy.computeIfAbsent(
        route.scenePolicy(), ignored -> new PolicyStats());
    policyStats.totalOps.add(op);
    if (blocked) {
      report.blockedInjections++;
      report.blockedOpcodes.add(op);
    } else {
      report.penetratedInjections++;
      report.penetratedOpcodes.add(op);
      policyStats.penetratedOps.add(op);
    }
    if (entryDisconnect) {
      report.entryDisconnectOpcodes.add(op);
    }
    if (sceneBlocked) {
      report.sceneBlockedOpcodes.add(op);
      policyStats.sceneBlockedOps.add(op);
    }
    if (replied) {
      report.replyInjections++;
      report.repliedOpcodes.add(op);
      policyStats.repliedOps.add(op);
    }
    if (routeErrors > 0) {
      report.routeErrorInjections++;
      report.routeErrorByOpcode.merge(op, routeErrors, Integer::sum);
    }
  }

  private static void printSummary(
      List<ActiveRoute> activeRoutes,
      Map<FuzzState, StateReport> reports,
      StateReport gatewayUnauth,
      int totalInjections) {
    int total = activeRoutes.size();
    long binaryCount = activeRoutes.stream().filter(r -> "binary".equals(r.target().name())).count();
    long preCharAllow = activeRoutes.stream().filter(r -> !r.target().requiresCharacter()).count();
    long loadingAllow = activeRoutes.stream().filter(r -> r.target().allowDuringLoading()).count();
    System.out.printf(
        "=== L056 R2 Dynamic Smuggle Fuzz Summary (active=%d binary=%d preCharAllow=%d loadingAllow=%d injections=%d) ===%n",
        total, binaryCount, preCharAllow, loadingAllow, totalInjections);
    for (var entry : reports.entrySet()) {
      printStateLine(entry.getKey().name(), entry.getValue(), total);
    }
    printStateLine("GW_UNAUTH", gatewayUnauth, total);
    printSceneHeatmap("DEAD", reports.get(FuzzState.DEAD));
    printSceneHeatmap("CINEMATIC", reports.get(FuzzState.CINEMATIC));
  }

  private static void printStateLine(String label, StateReport r, int total) {
    System.out.printf(
        "STATE=%-12s injections=%d blocked_ops=%d/%d entry_disc=%d scene_blk=%d penetrated_ops=%d/%d replied_ops=%d route_err_ops=%d uncaught=%d%n",
        label,
        r.totalInjections,
        r.blockedOpcodes.size(),
        total,
        r.entryDisconnectOpcodes.size(),
        r.sceneBlockedOpcodes.size(),
        r.penetratedOpcodes.size(),
        total,
        r.repliedOpcodes.size(),
        r.routeErrorByOpcode.size(),
        r.uncaughtExceptions);
  }

  private static void printSceneHeatmap(String label, StateReport r) {
    for (var entry : r.byScenePolicy.entrySet()) {
      PolicyStats p = entry.getValue();
      System.out.printf(
          "HEATMAP state=%-9s policy=%-12s ops=%d scene_blocked=%d penetrated=%d replied=%d%n",
          label,
          entry.getKey(),
          p.totalOps.size(),
          p.sceneBlockedOps.size(),
          p.penetratedOps.size(),
          p.repliedOps.size());
    }
  }

  @SuppressWarnings("unchecked")
  private static List<ActiveRoute> discoverActiveRoutes(RuntimeProbes probes) throws Exception {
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
      routes.add(new ActiveRoute(op, target, probes.scenePolicy(op, target.name())));
    }
    return routes;
  }

  private static boolean needsSessionRebuild(
      FuzzState state, EmbeddedChannel channel, Session session) {
    if (channel == null || session == null || !channel.isOpen() || session.isRevoked()) {
      return true;
    }
    if (session.shutdownRequested()) {
      return true;
    }
    return state != FuzzState.PRE_CHAR && session.characterId() <= 0;
  }

  private static Session buildStateSession(
      FuzzState state,
      GameContext ctx,
      EmbeddedChannel channel,
      long accountId,
      CharacterDao.Character actor,
      int opcode,
      PayloadLayer layer) {
    String id = "l056r2-" + state.name() + "-" + opcode + "-" + layer.name();
    Session session = new Session(id, channel, Stage.GAME);
    session.account("l056_r2_fuzz_acc");
    session.accountId(accountId);
    if (state != FuzzState.PRE_CHAR) {
      session.selectCharacter(actor);
      session.currentStage("FixtureStage");
      session.villageEntry(false);
    }
    if (state == FuzzState.LOADING_GATE) {
      session.gate().open("l056-r2-fuzz");
    } else if (state == FuzzState.DEAD) {
      session.combatPlayerHp(0.0);
    } else if (state == FuzzState.CINEMATIC) {
      session.tutorialASent(true);
    }
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static void releaseSession(GameContext ctx, Session session, EmbeddedChannel channel) {
    if (session != null) {
      ctx.sessions().releaseAccountOwnership(session);
      ctx.sessions().remove(session);
    }
    closeQuietly(channel);
  }

  private static boolean containsLog(
      ListAppender<ILoggingEvent> logs, int fromIndex, String needle) {
    List<ILoggingEvent> events = logs.list;
    for (int i = fromIndex; i < events.size(); i++) {
      String msg = events.get(i).getFormattedMessage();
      if (msg != null && msg.contains(needle)) {
        return true;
      }
    }
    return false;
  }

  private static int countRouteErrors(ListAppender<ILoggingEvent> logs, int fromIndex) {
    int errors = 0;
    List<ILoggingEvent> events = logs.list;
    for (int i = fromIndex; i < events.size(); i++) {
      if (events.get(i).getLevel() == Level.ERROR) {
        errors++;
      }
    }
    return errors;
  }

  private static byte[] payloadBytes(PayloadLayer layer) {
    return switch (layer) {
      case EMPTY -> PAYLOAD_EMPTY;
      case MINIMAL -> PAYLOAD_MINIMAL;
      case MALFORMED -> PAYLOAD_MALFORMED;
    };
  }

  private static ListAppender<ILoggingEvent> attachAppender(Logger logger) {
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    return appender;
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

  private static int drainOutboundCount(EmbeddedChannel channel) {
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

  private static void deleteTreeQuietly(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    } catch (Exception ignored) {
      System.err.println("WARN: failed to clean temp dir " + root + ": " + ignored.getMessage());
    }
  }

  private static String hex(int opcode) {
    return String.format("0x%04X", opcode & 0xFFFF);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
