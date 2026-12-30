// 【模块职责】L056 全表 727×5×3 跨态状态机走私爆破靶场与选角前预处理防线胶囊联调回归测试。
// 【上游入口与下游输出】读取 GameHandler.buildRoutes() 全量活动 C2S 操作码，在隔离 SQLite 与 Netty EmbeddedChannel 中执行实弹注入并输出热力汇总。
// 【线程模型与不变量】单 JVM 隔离临时库顺序执行；退出前释放 P12WaveRouter 后台批处理引擎与 GameContext，不修改任何存量生产或测试文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时隔离资源目录与数据库，新增断言须保持零冲突文件锁。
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
import org.jfzr.redteam.guards.L056_PreCharSanitizerGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class L056_LoadingGateSmuggleFuzzTest {
  private static final int EXPECTED_ACTIVE_OPCODES = 727;
  private static final int EXPECTED_PRE_CHAR_BLOCKED = 706;
  private static final int EXPECTED_LOADING_GATE_BLOCKED = 713;
  private static final int[] SECOND_PWD_OPCODES = {
      0x22E7, 0x3B22, 0x6995, 0x85BE, 0x9E2C, 0xD30B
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

  private record ActiveRoute(int opcode, Target<GameHandler> target) {}

  private static final class StateReport {
    int totalInjections;
    int blockedInjections;
    int penetratedInjections;
    int routeErrorInjections;
    int uncaughtExceptions;
    final Set<Integer> blockedOpcodes = new LinkedHashSet<>();
    final Set<Integer> penetratedOpcodes = new LinkedHashSet<>();
    final Map<Integer, Integer> routeErrorByOpcode = new LinkedHashMap<>();
  }

  private L056_LoadingGateSmuggleFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l056-smuggle-fuzz-");
    Path dbPath = workDir.resolve("l056_fixture.db");
    Path resRoot = prepareMinimalResources(workDir);
    configureProperties(dbPath, resRoot);
    ServerConfig config = ServerConfig.load();
    List<ActiveRoute> activeRoutes = discoverActiveRoutes();
    check(
        activeRoutes.size() == EXPECTED_ACTIVE_OPCODES,
        "expected 727 active C2S opcodes, got " + activeRoutes.size());

    Logger gameLogger = (Logger) LoggerFactory.getLogger(GameHandler.class);
    Logger gatewayLogger = (Logger) LoggerFactory.getLogger(GatewayHandler.class);
    ListAppender<ILoggingEvent> gameLogs = attachAppender(gameLogger);
    ListAppender<ILoggingEvent> gatewayLogs = attachAppender(gatewayLogger);
    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      bootstrapMinimalTables(db);
      try (GameContext ctx = openTestContext(config, db)) {
        var account = new AccountDao(db).findOrCreate("l056_fuzz_acc", "");
        CharacterDao.Character actor =
            new CharacterDao(db).create(account.id(), 0, "L056FuzzHero", 11);
        check(actor != null && actor.id() > 0, "fixture character creation failed");
        GameHandler gameHandler = new GameHandler(ctx);
        GatewayHandler gatewayHandler = new GatewayHandler(ctx);
        try {
          runFullMatrixAndAssert(
              ctx, gameHandler, gatewayHandler, account.id(), actor,
              activeRoutes, gameLogs, gatewayLogs);
          verifyPreCharSanitizerGuard(actor);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
    } finally {
      gameLogger.detachAppender(gameLogs);
      gatewayLogger.detachAppender(gatewayLogs);
    }
    System.out.println("PASS: L056_LoadingGateSmuggleFuzzTest");
  }

  private static void runFullMatrixAndAssert(
      GameContext ctx,
      GameHandler gameHandler,
      GatewayHandler gatewayHandler,
      long accountId,
      CharacterDao.Character actor,
      List<ActiveRoute> activeRoutes,
      ListAppender<ILoggingEvent> gameLogs,
      ListAppender<ILoggingEvent> gatewayLogs) {
    Map<FuzzState, StateReport> reports = new LinkedHashMap<>();
    for (FuzzState state : FuzzState.values()) {
      StateReport report = runStateMatrix(
          state, ctx, gameHandler, accountId, actor, activeRoutes, gameLogs);
      reports.put(state, report);
      check(
          report.uncaughtExceptions == 0,
          state + " had uncaught exceptions: " + report.uncaughtExceptions);
    }
    StateReport gatewayUnauth = runGatewayUnauthMatrix(gatewayHandler, activeRoutes, gatewayLogs);
    check(
        gatewayUnauth.uncaughtExceptions == 0,
        "GatewayHandler UNAUTH had uncaught exceptions: " + gatewayUnauth.uncaughtExceptions);
    assertGateBaselines(reports, gatewayUnauth, activeRoutes);
    printSummary(reports, gatewayUnauth);
  }

  private static StateReport runStateMatrix(
      FuzzState state,
      GameContext ctx,
      GameHandler handler,
      long accountId,
      CharacterDao.Character actor,
      List<ActiveRoute> activeRoutes,
      ListAppender<ILoggingEvent> gameLogs) {
    StateReport report = new StateReport();
    EmbeddedChannel sharedChannel = null;
    Session sharedSession = null;
    try {
      for (ActiveRoute route : activeRoutes) {
        for (PayloadLayer layer : PayloadLayer.values()) {
          if (state == FuzzState.UNAUTH) {
            injectSingleUnauth(handler, route, layer, gameLogs, report);
            continue;
          }
          if (needsSessionRebuild(state, sharedChannel, sharedSession)) {
            closeQuietly(sharedChannel);
            sharedChannel = new EmbeddedChannel();
            sharedSession = buildStateSession(state, ctx, sharedChannel, accountId, actor);
          }
          injectSingleStateful(state, handler, sharedSession, route, layer, gameLogs, report);
          drainOutbound(sharedChannel);
        }
      }
    } finally {
      closeQuietly(sharedChannel);
    }
    return report;
  }

  private static void injectSingleUnauth(
      GameHandler handler,
      ActiveRoute route,
      PayloadLayer layer,
      ListAppender<ILoggingEvent> gameLogs,
      StateReport report) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("l056-unauth-" + route.opcode(), channel, Stage.GAME);
      int logBefore = gameLogs.list.size();
      report.totalInjections++;
      try {
        handler.onPacket(session, new Packet(route.opcode(), payloadBytes(layer)));
      } catch (Throwable failure) {
        report.uncaughtExceptions++;
        return;
      }
      boolean blocked = session.isRevoked() || !channel.isOpen();
      recordOutcome(report, route.opcode(), blocked, countRouteErrors(gameLogs, logBefore));
      drainOutbound(channel);
    } finally {
      closeQuietly(channel);
    }
  }

  private static void injectSingleStateful(
      FuzzState state,
      GameHandler handler,
      Session session,
      ActiveRoute route,
      PayloadLayer layer,
      ListAppender<ILoggingEvent> gameLogs,
      StateReport report) {
    if (state == FuzzState.LOADING_GATE && !session.gate().isOpen()) {
      session.gate().open("l056-reopen");
    }
    if (state == FuzzState.DEAD) {
      session.combatPlayerHp(0.0);
    }
    int logBefore = gameLogs.list.size();
    report.totalInjections++;
    try {
      handler.onPacket(session, new Packet(route.opcode(), payloadBytes(layer)));
    } catch (Throwable failure) {
      report.uncaughtExceptions++;
      return;
    }
    boolean blocked = isBlockedInState(state, route.target(), gameLogs, logBefore);
    recordOutcome(report, route.opcode(), blocked, countRouteErrors(gameLogs, logBefore));
  }

  private static StateReport runGatewayUnauthMatrix(
      GatewayHandler gatewayHandler,
      List<ActiveRoute> activeRoutes,
      ListAppender<ILoggingEvent> gatewayLogs) {
    StateReport report = new StateReport();
    for (ActiveRoute route : activeRoutes) {
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = new Session("l056-gw-unauth-" + route.opcode(), channel, Stage.GATEWAY);
        int logBefore = gatewayLogs.list.size();
        report.totalInjections++;
        try {
          gatewayHandler.onPacket(session, new Packet(route.opcode(), PAYLOAD_EMPTY));
        } catch (Throwable failure) {
          report.uncaughtExceptions++;
          continue;
        }
        boolean blocked = session.isRevoked() || !channel.isOpen();
        recordOutcome(report, route.opcode(), blocked, countRouteErrors(gatewayLogs, logBefore));
        drainOutbound(channel);
      } finally {
        closeQuietly(channel);
      }
    }
    return report;
  }

  private static void assertGateBaselines(
      Map<FuzzState, StateReport> reports,
      StateReport gatewayUnauth,
      List<ActiveRoute> activeRoutes) {
    StateReport unauth = reports.get(FuzzState.UNAUTH);
    StateReport preChar = reports.get(FuzzState.PRE_CHAR);
    StateReport loading = reports.get(FuzzState.LOADING_GATE);

    check(
        unauth.blockedOpcodes.size() == EXPECTED_ACTIVE_OPCODES,
        "GameHandler UNAUTH must block 727/727 opcodes, got " + unauth.blockedOpcodes.size());
    check(
        gatewayUnauth.blockedOpcodes.size() == EXPECTED_ACTIVE_OPCODES,
        "GatewayHandler UNAUTH must block 727/727 opcodes, got "
            + gatewayUnauth.blockedOpcodes.size());
    check(
        preChar.blockedOpcodes.size() == EXPECTED_PRE_CHAR_BLOCKED,
        "PRE_CHAR must block 706/727 opcodes, got " + preChar.blockedOpcodes.size());
    check(
        loading.blockedOpcodes.size() == EXPECTED_LOADING_GATE_BLOCKED,
        "LOADING_GATE must block 713/727 opcodes, got " + loading.blockedOpcodes.size());

    int preCharPositionCount = countPreCharPositionRoutes(activeRoutes);
    check(preCharPositionCount == 3, "expected 3 PRE_CHAR POSITION routes, got " + preCharPositionCount);
    check(
        preChar.routeErrorByOpcode.containsKey(L056_PreCharSanitizerGuard.OP_GATEWAY_COMMAND),
        "baseline PRE_CHAR must reproduce 0x97DB route_error on malformed payload");
    check(
        preChar.routeErrorByOpcode.containsKey(L056_PreCharSanitizerGuard.OP_GATEWAY_SELECTION_D102),
        "baseline PRE_CHAR must reproduce 0xD102 route_error on malformed payload");
    check(
        preChar.routeErrorByOpcode.containsKey(L056_PreCharSanitizerGuard.OP_GATEWAY_SELECTION_F707),
        "baseline PRE_CHAR must reproduce 0xF707 route_error on malformed payload");
  }

  private static void verifyPreCharSanitizerGuard(CharacterDao.Character actor) {
    L056_PreCharSanitizerGuard.resetMetrics();
    EmbeddedChannel preChannel = new EmbeddedChannel();
    EmbeddedChannel postChannel = new EmbeddedChannel();
    Logger guardLogger = (Logger) LoggerFactory.getLogger(L056_PreCharSanitizerGuard.class);
    ListAppender<ILoggingEvent> guardLogs = attachAppender(guardLogger);
    try {
      Session preSession = new Session("l056-guard-pre", preChannel, Stage.GAME);
      preSession.account("l056_fuzz_acc");
      preSession.accountId(actor.accountId());

      Session postSession = new Session("l056-guard-post", postChannel, Stage.GAME);
      postSession.account("l056_fuzz_acc");
      postSession.accountId(actor.accountId());
      postSession.selectCharacter(actor);

      assertPositionGuardBehavior(preSession, postSession);
      assertPayloadGuardBehavior(guardLogs);
    } finally {
      guardLogger.detachAppender(guardLogs);
      closeQuietly(preChannel);
      closeQuietly(postChannel);
    }
  }

  private static void assertPositionGuardBehavior(Session preSession, Session postSession) {
    int[] posOps = {
        L056_PreCharSanitizerGuard.OP_REQUEST_SWITCH_CHANNEL,
        L056_PreCharSanitizerGuard.OP_GATEWAY_SELECTION_D102,
        L056_PreCharSanitizerGuard.OP_GATEWAY_SELECTION_F707
    };
    for (int op : posOps) {
      check(
          L056_PreCharSanitizerGuard.shouldSkipPositionPreparation(preSession, op),
          "pre-char session must skip POSITION prep for 0x" + Integer.toHexString(op));
      check(
          L056_PreCharSanitizerGuard.shouldSkipPositionPreparation(null, op),
          "null session must skip POSITION prep for 0x" + Integer.toHexString(op));
      check(
          !L056_PreCharSanitizerGuard.shouldSkipPositionPreparation(postSession, op),
          "post-char session must keep POSITION prep for 0x" + Integer.toHexString(op));
    }
    check(
        !L056_PreCharSanitizerGuard.shouldSkipPositionPreparation(preSession, 0xE3BC),
        "non-POSITION pre-char opcode must not be skipped");
    check(
        L056_PreCharSanitizerGuard.skippedPositionHits() == 6L,
        "expected 6 skippedPositionHits, got " + L056_PreCharSanitizerGuard.skippedPositionHits());
  }

  private static void assertPayloadGuardBehavior(ListAppender<ILoggingEvent> guardLogs) {
    int[] strictOps = {
        L056_PreCharSanitizerGuard.OP_GATEWAY_COMMAND,
        L056_PreCharSanitizerGuard.OP_GATEWAY_SELECTION_D102,
        L056_PreCharSanitizerGuard.OP_GATEWAY_SELECTION_F707
    };
    byte[] valid3B = new byte[] {0, 0, 0};
    for (int op : strictOps) {
      check(L056_PreCharSanitizerGuard.validatePreCharPayload(op, null), "null payload must pass");
      check(L056_PreCharSanitizerGuard.validatePreCharPayload(op, PAYLOAD_EMPTY), "0B payload must pass");
      check(L056_PreCharSanitizerGuard.validatePreCharPayload(op, valid3B), "3B payload must pass");
      check(!L056_PreCharSanitizerGuard.validatePreCharPayload(op, PAYLOAD_MINIMAL), "4B must reject");
      check(!L056_PreCharSanitizerGuard.validatePreCharPayload(op, PAYLOAD_MALFORMED), "16B must reject");
      check(
          !L056_PreCharSanitizerGuard.validatePreCharPacket(new Packet(op, PAYLOAD_MALFORMED)),
          "packet wrapper must reject malformed 16B");
    }
    for (int secOp : SECOND_PWD_OPCODES) {
      check(
          L056_PreCharSanitizerGuard.validatePreCharPayload(secOp, PAYLOAD_MALFORMED),
          "second-password opcode must pass guard: 0x" + Integer.toHexString(secOp));
    }
    check(
        L056_PreCharSanitizerGuard.validatePreCharPayload(
            L056_PreCharSanitizerGuard.OP_REQUEST_SWITCH_CHANNEL, PAYLOAD_MALFORMED),
        "0x1299 channel switch payload must not be rejected by empty-body rule");
    check(
        L056_PreCharSanitizerGuard.rejectedPayloadHits() == 9L,
        "expected 9 rejectedPayloadHits, got " + L056_PreCharSanitizerGuard.rejectedPayloadHits());
    long warnCount = guardLogs.list.stream().filter(e -> e.getLevel() == Level.WARN).count();
    long errorCount = guardLogs.list.stream().filter(e -> e.getLevel() == Level.ERROR).count();
    check(warnCount == 3L, "rate limiter must coalesce 9 rejects into 3 WARN logs, got " + warnCount);
    check(errorCount == 0L, "guard must emit 0 ERROR logs, got " + errorCount);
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
      CharacterDao.Character actor) {
    Session session = new Session("l056-" + state.name(), channel, Stage.GAME);
    session.account("l056_fuzz_acc");
    session.accountId(accountId);
    if (state != FuzzState.PRE_CHAR) {
      session.selectCharacter(actor);
      session.currentStage("FixtureStage");
      session.villageEntry(false);
    }
    if (state == FuzzState.LOADING_GATE) {
      session.gate().open("l056-fuzz");
    } else if (state == FuzzState.DEAD) {
      session.combatPlayerHp(0.0);
    } else if (state == FuzzState.CINEMATIC) {
      session.tutorialASent(true);
    }
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static boolean isBlockedInState(
      FuzzState state,
      Target<GameHandler> target,
      ListAppender<ILoggingEvent> logs,
      int logBefore) {
    if (state == FuzzState.PRE_CHAR) {
      return target.requiresCharacter()
          && containsLog(logs, logBefore, "blocked pre-character packet");
    }
    if (state == FuzzState.LOADING_GATE) {
      return !target.allowDuringLoading();
    }
    return false;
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
      ILoggingEvent event = events.get(i);
      if (event.getLevel() == Level.ERROR) {
        errors++;
      }
    }
    return errors;
  }

  private static void recordOutcome(
      StateReport report, int opcode, boolean blocked, int routeErrors) {
    if (blocked) {
      report.blockedInjections++;
      report.blockedOpcodes.add(opcode);
    } else {
      report.penetratedInjections++;
      report.penetratedOpcodes.add(opcode);
    }
    if (routeErrors > 0) {
      report.routeErrorInjections++;
      report.routeErrorByOpcode.merge(opcode, routeErrors, Integer::sum);
    }
  }

  private static int countPreCharPositionRoutes(List<ActiveRoute> activeRoutes) {
    int count = 0;
    for (ActiveRoute route : activeRoutes) {
      if (!route.target().requiresCharacter()
          && route.target().preparation() == Preparation.POSITION) {
        count++;
      }
    }
    return count;
  }

  private static void printSummary(
      Map<FuzzState, StateReport> reports, StateReport gatewayUnauth) {
    System.out.println("=== L056 727x5x3 + GatewayHandler UNAUTH Smuggle Fuzz Summary ===");
    for (var entry : reports.entrySet()) {
      StateReport r = entry.getValue();
      System.out.printf(
          "STATE=%-12s injections=%d blocked_ops=%d/727 penetrated_ops=%d/727 route_error_hits=%d route_error_ops=%d uncaught=%d%n",
          entry.getKey(),
          r.totalInjections,
          r.blockedOpcodes.size(),
          r.penetratedOpcodes.size(),
          r.routeErrorInjections,
          r.routeErrorByOpcode.size(),
          r.uncaughtExceptions);
    }
    System.out.printf(
        "STATE=%-12s injections=%d blocked_ops=%d/727 penetrated_ops=%d/727 route_error_hits=%d route_error_ops=%d uncaught=%d%n",
        "GW_UNAUTH",
        gatewayUnauth.totalInjections,
        gatewayUnauth.blockedOpcodes.size(),
        gatewayUnauth.penetratedOpcodes.size(),
        gatewayUnauth.routeErrorInjections,
        gatewayUnauth.routeErrorByOpcode.size(),
        gatewayUnauth.uncaughtExceptions);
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

  private static void drainOutbound(EmbeddedChannel channel) {
    if (channel == null) {
      return;
    }
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
    }
  }

  private static void closeQuietly(EmbeddedChannel channel) {
    if (channel != null) {
      channel.finishAndReleaseAll();
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
