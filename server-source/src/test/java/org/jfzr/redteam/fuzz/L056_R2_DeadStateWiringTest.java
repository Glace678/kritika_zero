// 【模块职责】动态枚举 GameHandler.buildRoutes() 全量活动 C2S 协议（下界>=727，实时覆盖 730 条），验收 L056_R2_DeadStateWiringGuard 矩阵与 730×3 实弹载荷注入。
// 【上游入口与下游输出】独立 main 入口运行；校验死亡态 HP=0.0/-1.0/NaN 拦截率 100%、存活/城镇/选角前零误杀、高危定点拦截、并发线程安全、紧急开关回退与三层载荷零异常。
// 【线程模型与不变量】矩阵与并发校验无外部依赖；三层实弹注入使用隔离临时 SQLite 与 EmbeddedChannel，退出前释放 P12WaveRouter 后台引擎与临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止硬编码 727 上界或放宽非白名单默认拒绝断言，保持零修改存量生产与测试文件。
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L056_R2_DeadStateWiringGuard;
import org.jfzr.redteam.guards.L056_R2_DeadStateWiringGuard.Decision;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

/** Dynamic 730-opcode dead-state wiring & 3-layer live payload verification suite (L056-R2). */
public final class L056_R2_DeadStateWiringTest {
  private static final int MIN_ACTIVE_OPCODES = 727;
  private static final int EXPECTED_WHITELIST_SIZE = 11;

  private static final byte[] PAYLOAD_EMPTY = new byte[0];
  private static final byte[] PAYLOAD_MINIMAL = new byte[] {0, 0, 0, 0};
  private static final byte[] PAYLOAD_MALFORMED =
      new byte[] {
        (byte) 0xFF, (byte) 0xFF, 0x7F, (byte) 0xFF,
        (byte) 0xDE, (byte) 0xAD, (byte) 0xBE, (byte) 0xEF,
        (byte) 0x80, 0x00, 0x00, 0x01,
        0x41, 0x42, 0x43, 0x44
      };
  private static final byte[][] PAYLOAD_LAYERS = {
    PAYLOAD_EMPTY, PAYLOAD_MINIMAL, PAYLOAD_MALFORMED
  };

  private static final int[] CRITICAL_EXPLOIT_OPCODES = {
    0x4DF6, // Phase8 DeadlySkillModeChangePacket (awakening while dead)
    0x1F72, // Phase8 LevelRewardActions
    0x60ED, // Phase8 LevelRewardActions
    0x31BA, // Phase8 LevelRewardActions
    0xD20F, // StageLifecycleRouter onStageEnterMid (stage re-enter while dead)
    0x0C66, // InventoryMove (bag move while dead)
    0xB566, // CharacterEquipment (equip swap while dead)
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
    0xF077, // Phase9 Plant::Revive (must NOT be confused with combat revive)
    0xFE79, // social.megaphone (item-consuming megaphone rejected when dead)
    0x0968  // P12CombatReports RebirthPos (must not teleport before revive restores HP)
  };

  private record ActiveRoute(int opcode, Target<GameHandler> target) {}

  private L056_R2_DeadStateWiringTest() {}

  public static void main(String[] args) throws Exception {
    List<ActiveRoute> activeRoutes = enumerateActiveRoutes();
    verifyDynamicRouteInventory(activeRoutes);
    verifyWhitelistAndScenePolicyInvariants(activeRoutes);
    verifyDeadStateFullMatrix(activeRoutes, 0.0, "HP=0.0");
    verifyDeadStateFullMatrix(activeRoutes, -1.0, "HP=-1.0");
    verifyDeadStateFullMatrix(activeRoutes, Double.NaN, "HP=NaN");
    verifyCriticalExploitsBlocked(activeRoutes);
    verifyPositionPreparationExplicitlyForbidden(activeRoutes);
    verifyAliveStateZeroFalsePositives(activeRoutes);
    verifyVillageStateZeroFalsePositives(activeRoutes);
    verifyPreCharacterAndNullZeroFalsePositives(activeRoutes);
    verifyRecoveryTransitions(activeRoutes);
    verifyEmergencyKillSwitchRollback(activeRoutes);
    verifyConcurrentThreadSafetyAndAuditRateLimit(activeRoutes);
    int liveInjections = verifyLiveThreeLayerPayloadInjection(activeRoutes);

    int wlSize = L056_R2_DeadStateWiringGuard.whitelistedOpcodes().size();
    System.out.printf(
        "PASS: L056_R2_DeadStateWiringTest verified %d active C2S opcodes (whitelist=%d, "
            + "blocked=%d, liveInjections=%d, uncaught=0, alive=100%%, village=100%%, "
            + "killSwitch=OK, concurrent=OK)%n",
        activeRoutes.size(), wlSize, activeRoutes.size() - wlSize, liveInjections);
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

  private static void verifyDynamicRouteInventory(List<ActiveRoute> routes) {
    assertTrue(
        routes.size() >= MIN_ACTIVE_OPCODES,
        "dynamic route count must be >= " + MIN_ACTIVE_OPCODES + ", got " + routes.size());
    assertEq(
        EXPECTED_WHITELIST_SIZE,
        L056_R2_DeadStateWiringGuard.whitelistedOpcodes().size(),
        "dead-state whitelist size");
  }

  private static void verifyWhitelistAndScenePolicyInvariants(List<ActiveRoute> routes)
      throws Exception {
    Map<Integer, ActiveRoute> byOp = indexByOpcode(routes);
    Class<?> catalogClass = Class.forName("org.jfzr.handler.OpcodeCatalog");
    Method scenePolicyFor =
        catalogClass.getDeclaredMethod("scenePolicyFor", int.class, String.class);
    scenePolicyFor.setAccessible(true);

    for (int op : L056_R2_DeadStateWiringGuard.whitelistedOpcodes()) {
      ActiveRoute route = byOp.get(op);
      assertTrue(route != null, "whitelisted opcode missing from active routes: " + hex(op));
      assertTrue(
          route.target().preparation() != Preparation.POSITION,
          "whitelisted opcode must not require Preparation.POSITION: " + hex(op));
      assertTrue(
          !LootPositionCodec.supports(op),
          "whitelisted opcode must not carry position sync payload: " + hex(op));
      Object policy = scenePolicyFor.invoke(null, op, route.target().name());
      Method allows = policy.getClass().getDeclaredMethod("allows", boolean.class);
      allows.setAccessible(true);
      boolean allowedInDungeon = (boolean) allows.invoke(policy, false);
      assertTrue(
          allowedInDungeon,
          "whitelisted opcode must be permitted by ScenePolicy in dungeon: " + hex(op));
    }
  }

  private static void verifyDeadStateFullMatrix(
      List<ActiveRoute> routes, double hp, String label) {
    Session dead = newSession(1001, false, hp);
    assertTrue(L056_R2_DeadStateWiringGuard.isDeadState(dead), label + " must be dead state");
    Set<Integer> whitelist = L056_R2_DeadStateWiringGuard.whitelistedOpcodes();
    int allowedCount = 0;
    int deniedCount = 0;
    for (ActiveRoute route : routes) {
      Decision d =
          L056_R2_DeadStateWiringGuard.evaluate(
              dead, route.opcode(), route.target().name(), route.target().preparation());
      assertTrue(d.deadStateActive(), label + " must report deadStateActive=true");
      assertTrue(!d.positionPreparationAllowed(), label + " must forbid position preparation");
      if (whitelist.contains(route.opcode())) {
        assertTrue(d.allowed(), label + " whitelist must allow: " + hex(route.opcode()));
        assertEq(L056_R2_DeadStateWiringGuard.REASON_DEAD_WHITELIST_ALLOW, d.reasonCode(), "wl");
        allowedCount++;
      } else {
        assertTrue(!d.allowed(), label + " non-whitelist must deny: " + hex(route.opcode()));
        deniedCount++;
      }
    }
    assertEq(whitelist.size(), allowedCount, label + " whitelist count");
    assertEq(routes.size() - whitelist.size(), deniedCount, label + " denied count");
  }

  private static void verifyCriticalExploitsBlocked(List<ActiveRoute> routes) {
    Map<Integer, ActiveRoute> byOp = indexByOpcode(routes);
    Session dead = newSession(2002, false, 0.0);
    for (int op : CRITICAL_EXPLOIT_OPCODES) {
      ActiveRoute route = byOp.get(op);
      assertTrue(route != null, "critical exploit opcode missing: " + hex(op));
      Decision d3 = L056_R2_DeadStateWiringGuard.evaluate(dead, op, route.target().name());
      assertTrue(!d3.allowed(), "3-arg evaluate must deny exploit: " + hex(op));
      Decision d4 =
          L056_R2_DeadStateWiringGuard.evaluate(
              dead, op, route.target().name(), route.target().preparation());
      assertTrue(!d4.allowed(), "4-arg evaluate must deny exploit: " + hex(op));
      boolean blocked =
          L056_R2_DeadStateWiringGuard.shouldBlockAndAudit(
              dead, new Packet(op, PAYLOAD_MINIMAL), route.target());
      assertTrue(blocked, "Packet/Target overload must block exploit: " + hex(op));
    }
  }

  private static void verifyPositionPreparationExplicitlyForbidden(List<ActiveRoute> routes) {
    Session dead = newSession(3003, false, 0.0);
    int positionRoutes = 0;
    for (ActiveRoute route : routes) {
      if (route.target().preparation() == Preparation.POSITION) {
        positionRoutes++;
        Decision d =
            L056_R2_DeadStateWiringGuard.evaluate(
                dead, route.opcode(), route.target().name(), Preparation.POSITION);
        assertTrue(!d.allowed(), "POSITION route must be denied: " + hex(route.opcode()));
        assertEq(
            L056_R2_DeadStateWiringGuard.REASON_DEAD_POSITION_FORBIDDEN,
            d.reasonCode(),
            "POSITION deny reason");
      }
    }
    assertTrue(positionRoutes > 0, "expected non-zero Preparation.POSITION routes");
    Decision forced =
        L056_R2_DeadStateWiringGuard.evaluate(
            dead,
            L056_R2_DeadStateWiringGuard.OP_COMBAT_REVIVE,
            "combat.revive",
            Preparation.POSITION);
    assertTrue(!forced.allowed(), "forced POSITION must be denied even on whitelisted opcode");
    assertEq(
        L056_R2_DeadStateWiringGuard.REASON_DEAD_POSITION_FORBIDDEN,
        forced.reasonCode(),
        "forced POSITION reason");
  }

  private static void verifyAliveStateZeroFalsePositives(List<ActiveRoute> routes) {
    Session alive = newSession(4004, false, 1500.0);
    assertTrue(!L056_R2_DeadStateWiringGuard.isDeadState(alive), "alive must not be dead");
    for (ActiveRoute route : routes) {
      Decision d =
          L056_R2_DeadStateWiringGuard.evaluate(
              alive, route.opcode(), route.target().name(), route.target().preparation());
      assertTrue(d.allowed(), "alive state must allow: " + hex(route.opcode()));
      assertTrue(!d.deadStateActive(), "alive deadStateActive=false");
      assertTrue(d.positionPreparationAllowed(), "alive positionPreparationAllowed=true");
      assertEq(L056_R2_DeadStateWiringGuard.REASON_ALIVE, d.reasonCode(), "alive reason");
    }
  }

  private static void verifyVillageStateZeroFalsePositives(List<ActiveRoute> routes) {
    for (double hp : new double[] {0.0, -1.0, Double.NaN, 100.0}) {
      Session village = newSession(5005, true, hp);
      assertTrue(!L056_R2_DeadStateWiringGuard.isDeadState(village), "village must not be dead");
      for (ActiveRoute route : routes) {
        Decision d =
            L056_R2_DeadStateWiringGuard.evaluate(
                village, route.opcode(), route.target().name(), route.target().preparation());
        assertTrue(d.allowed(), "village state must allow: " + hex(route.opcode()));
        assertTrue(!d.deadStateActive(), "village deadStateActive=false");
        assertEq(
            L056_R2_DeadStateWiringGuard.REASON_VILLAGE_STATE, d.reasonCode(), "village reason");
      }
    }
  }

  private static void verifyPreCharacterAndNullZeroFalsePositives(List<ActiveRoute> routes) {
    Session preChar = newSession(0, false, 0.0);
    assertTrue(!L056_R2_DeadStateWiringGuard.isDeadState(preChar), "pre-char not dead");
    assertTrue(!L056_R2_DeadStateWiringGuard.isDeadState(null), "null session not dead");
    for (ActiveRoute route : routes) {
      Decision dPre =
          L056_R2_DeadStateWiringGuard.evaluate(preChar, route.opcode(), route.target().name());
      assertTrue(dPre.allowed(), "pre-char must allow: " + hex(route.opcode()));
      assertEq(L056_R2_DeadStateWiringGuard.REASON_PRE_CHARACTER, dPre.reasonCode(), "pre-char");
      Decision dNull =
          L056_R2_DeadStateWiringGuard.evaluate(null, route.opcode(), route.target().name());
      assertTrue(dNull.allowed(), "null session must allow: " + hex(route.opcode()));
      assertEq(L056_R2_DeadStateWiringGuard.REASON_NO_SESSION, dNull.reasonCode(), "null session");
    }
    assertTrue(
        !L056_R2_DeadStateWiringGuard.shouldBlockAndAudit(preChar, null, null),
        "null packet must not block");
  }

  private static void verifyRecoveryTransitions(List<ActiveRoute> routes) {
    Session s = newSession(5500, false, 0.0);
    ActiveRoute awaken = indexByOpcode(routes).get(0x4DF6);
    assertTrue(
        L056_R2_DeadStateWiringGuard.shouldBlockAndAudit(
            s, awaken.opcode(), awaken.target().name(), awaken.target().preparation()),
        "0x4DF6 must block while dead");
    s.combatPlayerHp(1200.0);
    assertTrue(
        !L056_R2_DeadStateWiringGuard.shouldBlockAndAudit(
            s, awaken.opcode(), awaken.target().name(), awaken.target().preparation()),
        "0x4DF6 must pass after revive restores HP > 0");
    s.combatPlayerHp(0.0);
    s.villageEntry(true);
    assertTrue(
        !L056_R2_DeadStateWiringGuard.shouldBlockAndAudit(
            s, awaken.opcode(), awaken.target().name(), awaken.target().preparation()),
        "returning to village must lift dead-state gate");
  }

  private static void verifyEmergencyKillSwitchRollback(List<ActiveRoute> routes) {
    String previous = System.getProperty(L056_R2_DeadStateWiringGuard.ENABLED_PROPERTY);
    try {
      System.setProperty(L056_R2_DeadStateWiringGuard.ENABLED_PROPERTY, "false");
      assertTrue(!L056_R2_DeadStateWiringGuard.isEnabled(), "kill switch must disable guard");
      Session dead = newSession(6006, false, 0.0);
      for (ActiveRoute route : routes) {
        Decision d =
            L056_R2_DeadStateWiringGuard.evaluate(
                dead, route.opcode(), route.target().name(), route.target().preparation());
        assertTrue(d.allowed(), "disabled kill-switch must allow: " + hex(route.opcode()));
        assertEq(
            L056_R2_DeadStateWiringGuard.REASON_GUARD_DISABLED, d.reasonCode(), "disabled reason");
      }
    } finally {
      restoreProperty(L056_R2_DeadStateWiringGuard.ENABLED_PROPERTY, previous);
    }
    assertTrue(L056_R2_DeadStateWiringGuard.isEnabled(), "guard must re-enable after restore");
  }

  private static void verifyConcurrentThreadSafetyAndAuditRateLimit(List<ActiveRoute> routes)
      throws Exception {
    L056_R2_DeadStateWiringGuard.resetAuditStateForTest();
    Logger guardLogger = (Logger) LoggerFactory.getLogger(L056_R2_DeadStateWiringGuard.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    guardLogger.addAppender(appender);
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      int workers = 8;
      List<Callable<Integer>> tasks = buildConcurrentTasks(routes, workers);
      int expectedPerWorker =
          routes.size() - L056_R2_DeadStateWiringGuard.whitelistedOpcodes().size();
      for (Future<Integer> future : pool.invokeAll(tasks)) {
        assertEq(expectedPerWorker, future.get(), "concurrent worker blocked count");
      }
      assertEq(
          expectedPerWorker * (long) workers,
          L056_R2_DeadStateWiringGuard.blockedHits(),
          "total concurrent blocked hits");
      long warnLogs = appender.list.stream().filter(e -> e.getLevel() == Level.WARN).count();
      long errorLogs = appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).count();
      assertTrue(warnLogs > 0 && warnLogs <= 256, "audit WARN logs must be bounded: " + warnLogs);
      assertEq(0L, errorLogs, "audit must emit 0 ERROR logs");
    } finally {
      guardLogger.detachAppender(appender);
      pool.shutdownNow();
    }
  }

  private static List<Callable<Integer>> buildConcurrentTasks(
      List<ActiveRoute> routes, int workers) {
    List<Callable<Integer>> tasks = new ArrayList<>(workers);
    for (int w = 0; w < workers; w++) {
      final int charId = 7000 + w;
      tasks.add(
          () -> {
            Session dead = newSession(charId, false, 0.0);
            int blocked = 0;
            for (ActiveRoute route : routes) {
              if (L056_R2_DeadStateWiringGuard.shouldBlockAndAudit(
                  dead, route.opcode(), route.target().name(), route.target().preparation())) {
                blocked++;
              }
            }
            return blocked;
          });
    }
    return tasks;
  }

  private static int verifyLiveThreeLayerPayloadInjection(List<ActiveRoute> routes)
      throws Exception {
    Path workDir = Files.createTempDirectory("l056-r2-wiring-");
    Path dbPath = workDir.resolve("l056_r2_fixture.db");
    Path resRoot = prepareMinimalResources(workDir);
    configureProperties(dbPath, resRoot);
    ServerConfig config = ServerConfig.load();
    int totalInjections = 0;
    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      bootstrapMinimalTables(db);
      try (GameContext ctx = openTestContext(config, db)) {
        var account = new AccountDao(db).findOrCreate("l056_r2_acc", "");
        CharacterDao.Character actor =
            new CharacterDao(db).create(account.id(), 0, "L056R2Hero", 11);
        assertTrue(actor != null && actor.id() > 0, "fixture character creation failed");
        GameHandler handler = new GameHandler(ctx);
        try {
          totalInjections = runWiredDeadStateLiveInjections(ctx, handler, account.id(), actor, routes);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
    } finally {
      deleteRecursivelyQuietly(workDir);
    }
    return totalInjections;
  }

  private static int runWiredDeadStateLiveInjections(
      GameContext ctx,
      GameHandler handler,
      long accountId,
      CharacterDao.Character actor,
      List<ActiveRoute> routes) {
    Set<Integer> whitelist = L056_R2_DeadStateWiringGuard.whitelistedOpcodes();
    int totalInjections = 0;
    int nonWhitelistBlocked = 0;
    int whitelistDispatched = 0;
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = buildLiveDeadSession(ctx, channel, accountId, actor);
      for (ActiveRoute route : routes) {
        for (byte[] payload : PAYLOAD_LAYERS) {
          if (!channel.isOpen() || session.isRevoked() || session.shutdownRequested()) {
            channel.finishAndReleaseAll();
            channel = new EmbeddedChannel();
            session = buildLiveDeadSession(ctx, channel, accountId, actor);
          }
          session.villageEntry(false);
          session.combatPlayerHp(0.0);
          Packet packet = new Packet(route.opcode(), payload);
          totalInjections++;
          boolean blocked =
              L056_R2_DeadStateWiringGuard.shouldBlockAndAudit(session, packet, route.target());
          if (blocked) {
            assertTrue(
                !whitelist.contains(route.opcode()),
                "whitelisted opcode must not be blocked in live wiring: " + hex(route.opcode()));
            assertEq(0L, drainOutboundCount(channel), "blocked packet must emit 0 outbound frames");
            nonWhitelistBlocked++;
            continue;
          }
          assertTrue(
              whitelist.contains(route.opcode()),
              "non-whitelisted opcode penetrated live wiring: " + hex(route.opcode()));
          handler.onPacket(session, packet);
          drainOutboundCount(channel);
          whitelistDispatched++;
        }
      }
    } finally {
      channel.finishAndReleaseAll();
    }
    int expectedBlocked = (routes.size() - whitelist.size()) * PAYLOAD_LAYERS.length;
    int expectedDispatched = whitelist.size() * PAYLOAD_LAYERS.length;
    assertEq(routes.size() * PAYLOAD_LAYERS.length, totalInjections, "total 730x3 injections");
    assertEq(expectedBlocked, nonWhitelistBlocked, "non-whitelist 100% blocked");
    assertEq(expectedDispatched, whitelistDispatched, "whitelist 100% dispatched");
    return totalInjections;
  }

  private static Session buildLiveDeadSession(
      GameContext ctx, EmbeddedChannel channel, long accountId, CharacterDao.Character actor) {
    Session session = new Session("l056-r2-dead", channel, Stage.GAME);
    session.account("l056_r2_acc");
    session.accountId(accountId);
    session.selectCharacter(actor);
    session.currentStage("FixtureStage");
    session.villageEntry(false);
    session.combatPlayerHp(0.0);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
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
    try (var conn = db.open();
        var stmt = conn.createStatement()) {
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
    int count = 0;
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
      count++;
    }
    return count;
  }

  private static void deleteRecursivelyQuietly(Path dir) {
    try (var walk = Files.walk(dir)) {
      List<Path> paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    } catch (Exception ignored) {
      // Best-effort temp cleanup in test teardown.
    }
  }

  private static Map<Integer, ActiveRoute> indexByOpcode(List<ActiveRoute> routes) {
    Map<Integer, ActiveRoute> byOp = new LinkedHashMap<>(routes.size());
    for (ActiveRoute route : routes) {
      byOp.put(route.opcode(), route);
    }
    return byOp;
  }

  private static Session newSession(int characterId, boolean villageEntry, double hp) {
    Session session = new Session("l056-r2-test-" + characterId, null, Stage.GAME);
    session.characterId(characterId);
    session.villageEntry(villageEntry);
    session.combatPlayerHp(hp);
    return session;
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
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
