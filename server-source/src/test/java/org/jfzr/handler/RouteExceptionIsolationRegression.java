// 【模块职责】验证分发层非致命运行时异常统一隔离、经济瞬时异常明确回执与 Error 继续上抛。
// 【上游入口与下游输出】独立临时 SQLite + EmbeddedChannel + 真实 GameHandler / EconomyPacketRouter。
// 【线程模型与不变量】单 JVM 隔离夹具，每次运行使用全新临时库；不伪造成功码 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更分发或经济异常策略后须同步回归三类场景。
package org.jfzr.handler;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.feature.P12AttendanceRouletteService;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class RouteExceptionIsolationRegression {
  private static final int OP_DISASSEMBLY = 0x6F6B;
  private static final int OP_REASSIGN = 0xCA0C;
  private static final int OP_REIDENTIFY = 0xDAFF;
  private static final int OP_REPAIR = 0xD1E1;
  private static final int REPLY_DISASSEMBLY = 0x4BD5;
  private static final int REPLY_REASSIGN = 0x6A3B;
  private static final int REPLY_REIDENTIFY = 0x3234;
  private static final int REPLY_REPAIR = 0x176E;
  private static final int REPLY_NOTICE = 3695;
  private static final String REJECT = "本地交易未执行，请检查物品、条件及背包空间。";
  private static final String TRANSIENT_FAILURE = "本地交易暂时失败，请稍后重试。";

  private RouteExceptionIsolationRegression() {}

  public static void main(String[] args) throws Exception {
    Path work =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath().normalize()
            : Files.createTempDirectory("route-exception-isolation-");
    Files.createDirectories(work);
    Path dbPath = work.resolve("fixture.sqlite");
    Files.deleteIfExists(dbPath);
    Path resourceRoot = prepareMinimalResources(work);
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resourceRoot.toString());
    System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");
    ServerConfig config = ServerConfig.load();
    try (GameContext ctx = openContext(config)) {
      CharacterDao.Character actor = seedActor(ctx.database());
      GameHandler handler = new GameHandler(ctx);
      verifyRouteRuntimeIsolation(handler, actor);
      verifyErrorPropagates(handler, actor);
      verifyPreCharacterUnregisteredAndDisabledProtocolGating(ctx, handler, actor);
      verifyUnregisteredOwnerAndLoadingGateGating(ctx, handler, actor);
      verifyNonOwnerUnregisteredAndIsolatedBlocked(ctx, handler, actor);
      verifySlashAndGmCommandStateMachineGuards(ctx, handler, actor);
      verifyLoadingGateDefaultDeny(ctx, handler, actor);
      verifyLoadingGateRollbackOnRouteFailure(ctx, handler, actor);
      verifyConsecutiveExceptionCircuitBreaker(ctx, handler, actor);
      verifyPhase9InternalExceptionPropagatesToGameHandler(ctx, handler, actor);
      verifyLoadingGateTimeoutAndOverflowDisconnect(ctx, handler, actor);
      verifyExpiredGateEscapeBlockedAndNoReopen(ctx, handler, actor);
      verifyLoadingGateGenerationRollbackAndAllowedTransferRoutes(ctx, handler, actor);

      verifyEconomyTransientFailureReplies(ctx, handler, actor);
      verifyP12SyncFailureDoesNotFlushPartialReply(ctx, handler, actor);
    }
    System.out.println("ROUTE_EXCEPTION_ISOLATION PASS scenarios=A,B,C,D,E,F,G,H");
    System.out.println("ROUTE_EXCEPTION_ISOLATION PASS scenarios=A,B,C,D,E");

  }

  private static Path prepareMinimalResources(Path work) throws Exception {
    Path resourceRoot = work.resolve("resource");
    Path formula = resourceRoot.resolve("Common/Script/Formula/ScoreFomula.lua");
    Files.createDirectories(formula.getParent());
    Files.writeString(
        formula,
        "function CalculateScore(avgChainkill, avgMultikill)\n"
            + "  return avgChainkill * 1.0 + avgMultikill * 1.0\n"
            + "end\n",
        java.nio.charset.StandardCharsets.ISO_8859_1);
    return resourceRoot;
  }

  private static GameContext openContext(ServerConfig config) throws Exception {
    require(config.soloBalance().enabled(), "solo balance must be enabled");
    Database db = new Database(config.databasePath(), config.soloBalance());
    try {
      db.applySchema();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } catch (Exception failure) {
      db.close();
      throw failure;
    }
  }

  private static CharacterDao.Character seedActor(Database db) {
    var account = new AccountDao(db).findOrCreate("route_iso_fixture", "");
    var actor = new CharacterDao(db).create(account.id(), 0, "RouteIsoHero", 1);
    require(actor != null && actor.id() > 0, "failed to create fixture character");
    return actor;
  }

  private static Session createSession(
      GameContext ctx, EmbeddedChannel channel, CharacterDao.Character actor) {
    return createSession(ctx, channel, actor, "route-iso-session");
  }

  private static Session createSession(
      GameContext ctx, EmbeddedChannel channel, CharacterDao.Character actor, String sessionId) {
    Session session = new Session(sessionId, channel, Stage.GAME);
    session.account("route_iso_fixture");
    session.selectCharacter(actor);
    session.villageEntry(true);
    session.combatPlayerHp(100.0);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static void verifyRouteRuntimeIsolation(
      GameHandler handler, CharacterDao.Character actor) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createSession(handler.ctx, channel, actor);
      AtomicInteger followUpCalls = new AtomicInteger();
      var positionBoom =
          new Target<GameHandler>(
              "test.position",
              Preparation.POSITION,
              (h, s, p) -> {
                throw new IllegalStateException("simulated position runtime failure");
              });
      var immediateBoom =
          new Target<GameHandler>(
              "test.immediate",
              Preparation.IMMEDIATE,
              (h, s, p) -> {
                throw new RuntimeException("simulated immediate runtime failure");
              });
      var healthy =
          new Target<GameHandler>(
              "test.healthy", Preparation.POSITION, (h, s, p) -> followUpCalls.incrementAndGet());

      handler.dispatchTarget(session, new Packet(0xD1E1, new byte[0]), positionBoom, true);
      require(channel.isOpen() && channel.isActive(), "POSITION RuntimeException closed channel");
      handler.dispatchTarget(session, new Packet(0xD1E1, new byte[0]), healthy, true);
      require(followUpCalls.get() == 1, "subsequent request failed after POSITION exception");

      handler.dispatchTarget(session, new Packet(0x1089, new byte[0]), immediateBoom, true);
      require(channel.isOpen() && channel.isActive(), "IMMEDIATE RuntimeException closed channel");
      handler.dispatchTarget(session, new Packet(0x1089, new byte[0]), healthy, true);
      require(followUpCalls.get() == 2, "subsequent request failed after IMMEDIATE exception");
    } finally {
      channel.finishAndReleaseAll();
    }

    EmbeddedChannel revokedChannel = new EmbeddedChannel();
    try {
      Session revokedSession = createSession(handler.ctx, revokedChannel, actor);
      var revokeAndFail =
          new Target<GameHandler>(
              "test.revoked",
              Preparation.POSITION,
              (h, s, p) -> {
                s.revoke();
                throw new RuntimeException("revoked session failure");
              });
      handler.dispatchTarget(revokedSession, new Packet(0xD1E1, new byte[0]), revokeAndFail, true);
      require(!revokedChannel.isOpen(), "revoked session channel must close on failure");
    } finally {
      revokedChannel.finishAndReleaseAll();
    }
  }

  private static void verifyErrorPropagates(GameHandler handler, CharacterDao.Character actor) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createSession(handler.ctx, channel, actor);
      var fatalError =
          new Target<GameHandler>(
              "test.error",
              Preparation.POSITION,
              (h, s, p) -> {
                throw new AssertionError("simulated fatal error");
              });
      boolean caughtError = false;
      try {
        handler.dispatchTarget(session, new Packet(0xD1E1, new byte[0]), fatalError, true);
      } catch (AssertionError expected) {
        caughtError = "simulated fatal error".equals(expected.getMessage());
      }
      require(caughtError, "java.lang.Error was swallowed by GameHandler");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyPreCharacterUnregisteredAndDisabledProtocolGating(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) {
    verifyPreCharacterUnregisteredOpcode(ctx, handler);
    verifySelectedUnregisteredAndDisabledFlags(ctx, handler, actor);
  }

  private static void verifyPreCharacterUnregisteredOpcode(GameContext ctx, GameHandler handler) {
    EmbeddedChannel preCharChannel = new EmbeddedChannel();
    Session preCharSession = new Session("route-iso-prechar", preCharChannel, Stage.GAME);
    try {
      preCharSession.account("route_iso_fixture");
      ctx.sessions().add(preCharSession);
      ctx.sessions().claimAccountOwnership(preCharSession);
      long hitsBefore = handler.unregisteredOpcodeHits();
      ctx.unhandledOpcodes().clear();

      handler.onPacket(preCharSession, new Packet(0xBEEF, new byte[0]));
      require(
          ctx.unhandledOpcodes().isEmpty(),
          "pre-character unregistered opcode must not pollute unhandledOpcodes");
      require(
          handler.unregisteredOpcodeHits() == hitsBefore + 1,
          "pre-character unregistered opcode must increment unregisteredOpcodeHits");
      require(
          preCharChannel.isOpen() && !preCharSession.isRevoked(),
          "active owner pre-character session must remain open on unregistered opcode");
    } finally {
      ctx.sessions().remove(preCharSession);
      preCharChannel.finishAndReleaseAll();
    }
  }

  private static void verifyUnregisteredOwnerAndLoadingGateGating(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) {
    verifyUnregisteredBlockedDuringLoadingGate(ctx, handler, actor);
    verifyUnregisteredBlockedForStaleOwner(ctx, handler, actor);
    verifyUnregisteredRecordedForActiveSelectedSession(ctx, handler, actor);
  }

  private static void verifyUnregisteredBlockedDuringLoadingGate(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = createSession(ctx, channel, actor);
    try {
      require(session.gate().open("unregistered_loading_gate"), "loading gate must open");
      long gateHitsBefore = handler.loadingGateBlockedHits();
      long unregisteredBefore = handler.unregisteredOpcodeHits();
      ctx.unhandledOpcodes().remove(0xBEEF);

      handler.onPacket(session, new Packet(0xBEEF, new byte[0]));
      require(
          handler.loadingGateBlockedHits() == gateHitsBefore + 1,
          "加载期未注册操作码必须递增 loadingGateBlockedHits");
      require(
          handler.unregisteredOpcodeHits() == unregisteredBefore,
          "加载期未注册操作码不得递增 unregisteredOpcodeHits");
      require(
          !ctx.unhandledOpcodes().contains(0xBEEF),
          "加载期未注册操作码不得写入 unhandledOpcodes");
    } finally {
      ctx.sessions().remove(session);
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyUnregisteredBlockedForStaleOwner(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) {
    EmbeddedChannel oldChannel = new EmbeddedChannel();
    EmbeddedChannel newChannel = new EmbeddedChannel();
    Session oldSession = createSession(ctx, oldChannel, actor);
    Session newSession = new Session("route-iso-takeover", newChannel, Stage.GAME);
    try {
      newSession.account("route_iso_fixture");
      newSession.selectCharacter(actor);
      ctx.sessions().add(newSession);
      ctx.sessions().claimAccountOwnership(newSession);
      require(!ctx.sessions().isActiveAccountOwner(oldSession), "旧连接应失去活跃归属权");

      long unregisteredBefore = handler.unregisteredOpcodeHits();
      ctx.unhandledOpcodes().remove(0xCAFE);
      handler.onPacket(oldSession, new Packet(0xCAFE, new byte[0]));
      require(!oldChannel.isOpen(), "非活跃 owner 发送未注册操作码必须关闭旧连接通道");
      require(
          handler.unregisteredOpcodeHits() == unregisteredBefore,
          "非活跃 owner 发送未注册操作码不得递增 unregisteredOpcodeHits");
      require(
          !ctx.unhandledOpcodes().contains(0xCAFE),
          "非活跃 owner 发送未注册操作码不得写入 unhandledOpcodes");
    } finally {
      ctx.sessions().remove(oldSession);
      ctx.sessions().remove(newSession);
      oldChannel.finishAndReleaseAll();
      newChannel.finishAndReleaseAll();
    }
  }

  private static void verifyUnregisteredRecordedForActiveSelectedSession(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = createSession(ctx, channel, actor);
    try {
      long unregisteredBefore = handler.unregisteredOpcodeHits();
      ctx.unhandledOpcodes().remove(0xCAFE);
      handler.onPacket(session, new Packet(0xCAFE, new byte[0]));
      require(channel.isOpen(), "正常已选角活跃会话发送未注册操作码不应断连");
      require(
          handler.unregisteredOpcodeHits() == unregisteredBefore + 1,
          "正常已选角活跃会话发送未注册操作码必须递增 unregisteredOpcodeHits");
      require(
          ctx.unhandledOpcodes().contains(0xCAFE),
          "正常已选角活跃会话发送未注册操作码必须记录至 unhandledOpcodes");
      ctx.unhandledOpcodes().remove(0xCAFE);
    } finally {
      ctx.sessions().remove(session);
      channel.finishAndReleaseAll();
    }
  }
  private static void verifyNonOwnerUnregisteredAndIsolatedBlocked(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) {
    int[] blockedOpcodes = new int[] {0xBEEF, 0x0019};
    EmbeddedChannel ownerChannel = new EmbeddedChannel();
    Session owner = createSession(ctx, ownerChannel, actor);
    try {
      for (int op : blockedOpcodes) {
        EmbeddedChannel staleChannel = new EmbeddedChannel();
        Session stale = new Session("route-iso-stale-" + op, staleChannel, Stage.GAME);
        try {
          stale.account("route_iso_fixture");
          stale.selectCharacter(actor);
          ctx.sessions().add(stale);
          ctx.unhandledOpcodes().clear();
          long unregBefore = handler.unregisteredOpcodeHits();
          long isoBefore = handler.isolatedOpcodeHits();

          handler.onPacket(stale, new Packet(op, new byte[0]));

          require(stale.isRevoked(), "non-owner must be revoked for op 0x" + Integer.toHexString(op));
          require(!staleChannel.isOpen(), "non-owner channel must close for op 0x" + Integer.toHexString(op));
          require(ctx.unhandledOpcodes().isEmpty(), "non-owner must not pollute unhandledOpcodes");
          require(handler.unregisteredOpcodeHits() == unregBefore, "non-owner must not bump unregistered hits");
          require(handler.isolatedOpcodeHits() == isoBefore, "non-owner must not bump isolated hits");
          require(drain(staleChannel).isEmpty(), "non-owner must receive zero outbound frames");
        } finally {
          ctx.sessions().remove(stale);
          staleChannel.finishAndReleaseAll();
        }
      }
      require(ownerChannel.isOpen() && !owner.isRevoked(), "active owner must remain unaffected");
    } finally {
      ctx.sessions().remove(owner);
      ownerChannel.finishAndReleaseAll();
    }
  }

  private record CommandGuardCase(
      String name,
      boolean claimOwner,
      boolean revokeBefore,
      boolean selectChar,
      boolean openGate,
      boolean expectDisconnect,
      boolean expectAllow) {}

  private static void verifySlashAndGmCommandStateMachineGuards(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) {
    List<CommandGuardCase> cases = List.of(
        new CommandGuardCase("revoked", true, true, true, false, true, false),
        new CommandGuardCase("non-owner", false, false, true, false, true, false),
        new CommandGuardCase("pre-character", true, false, false, false, false, false),
        new CommandGuardCase("loading-gate-open", true, false, true, true, false, false),
        new CommandGuardCase("valid-active-owner", true, false, true, false, false, true));
    for (CommandGuardCase tc : cases) {
      String[] commands = tc.expectAllow() ? new String[] {"/s guard_ok"} : new String[] {"/s guard_deny", "/gm status"};
      for (String cmd : commands) {
        runCommandGuardCase(ctx, handler, actor, tc, cmd);
      }
    }
  }

  private static void runCommandGuardCase(
      GameContext ctx,
      GameHandler handler,
      CharacterDao.Character actor,
      CommandGuardCase tc,
      String command) {
    EmbeddedChannel ownerCh = new EmbeddedChannel();
    Session owner = createSession(ctx, ownerCh, actor);
    EmbeddedChannel testCh = new EmbeddedChannel();
    Session target = new Session("cmd-guard-" + tc.name(), testCh, Stage.GAME);
    try {
      target.account("route_iso_fixture");
      if (tc.selectChar()) {
        target.selectCharacter(actor);
      }
      target.playerSerial(101);
      target.currentStage("RouteIsoTown");
      target.villageEntry(true);
      ctx.sessions().add(target);
      if (tc.claimOwner()) {
        ctx.sessions().claimAccountOwnership(target);
      }
      if (tc.openGate()) {
        require(target.gate().open("cmd_guard_test"), "loading gate must open for " + tc.name());
      }
      if (tc.revokeBefore()) {
        target.revoke();
      }
      handler.handleSlashOrGmCommand(target, command);
      List<Packet> replies = drain(testCh);
      if (tc.expectAllow()) {
        require(!replies.isEmpty(), tc.name() + " must execute slash command " + command);
        require(testCh.isOpen() && !target.isRevoked(), tc.name() + " must stay open");
      } else {
        require(replies.isEmpty(), tc.name() + " must block command " + command);
        if (tc.expectDisconnect()) {
          require(target.isRevoked() && !testCh.isOpen(), tc.name() + " must revoke and close for " + command);
        } else {
          require(!target.isRevoked() && testCh.isOpen(), tc.name() + " must reject without disconnect");
        }
      }
    } finally {
      ctx.sessions().remove(target);
      ctx.sessions().remove(owner);
      testCh.finishAndReleaseAll();
      ownerCh.finishAndReleaseAll();
    }
  }

  private static void verifySelectedUnregisteredAndDisabledFlags(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) {
    EmbeddedChannel selectedChannel = new EmbeddedChannel();
    try {
      Session selected = createSession(ctx, selectedChannel, actor);
      long hitsBefore = handler.unregisteredOpcodeHits();
      handler.onPacket(selected, new Packet(0xBEEF, new byte[0]));
      require(
          ctx.unhandledOpcodes().contains(0xBEEF),
          "selected-character unregistered opcode should still be audited in unhandledOpcodes");
      require(
          handler.unregisteredOpcodeHits() == hitsBefore + 1,
          "selected-character unregistered opcode must increment unregisteredOpcodeHits");
      ctx.unhandledOpcodes().remove(0xBEEF);

      verifyDisabledP12SkipsSessionPrep(ctx, handler, selected);
      verifyP9EndgameFlagDefaults();
    } finally {
      selectedChannel.finishAndReleaseAll();
    }
  }

  private static void verifyDisabledP12SkipsSessionPrep(
      GameContext ctx, GameHandler handler, Session selected) {
    int binaryOp = findBinaryOnlyOpcode();
    String prevP12 = System.getProperty("jfzr.p12.waves");
    try {
      System.setProperty("jfzr.p12.waves", "false");
      long isolatedBefore = handler.isolatedOpcodeHits();
      require(!selected.keepAliveStarted(), "fresh session must not have keepAlive started");
      handler.onPacket(selected, new Packet(binaryOp, new byte[0]));
      require(
          !selected.keepAliveStarted(),
          "disabled jfzr.p12.waves=false must reject before Preparation.SESSION");
      require(
          handler.isolatedOpcodeHits() == isolatedBefore + 1,
          "disabled jfzr.p12.waves=false must increment isolatedOpcodeHits");
      require(
          !ctx.unhandledOpcodes().contains(binaryOp),
          "disabled jfzr.p12.waves=false must not record unhandledOpcodes");
    } finally {
      restoreProperty("jfzr.p12.waves", prevP12);
    }
  }

  private static void verifyP9EndgameFlagDefaults() {
    String prevP9 = System.getProperty("jfzr.p9.endgame");
    try {
      System.clearProperty("jfzr.p9.endgame");
      require(Phase9GameplayRouter.isEnabled(), "unset jfzr.p9.endgame must default to true");
      System.setProperty("jfzr.p9.endgame", "   ");
      require(Phase9GameplayRouter.isEnabled(), "blank jfzr.p9.endgame must default to true");
      System.setProperty("jfzr.p9.endgame", "false");
      require(!Phase9GameplayRouter.isEnabled(), "explicit false jfzr.p9.endgame must disable");
    } finally {
      restoreProperty("jfzr.p9.endgame", prevP9);
    }
  }

  private static int findBinaryOnlyOpcode() {
    var routes = GameHandler.buildRoutes();
    for (int op = 0; op < 65536; op++) {
      if (P12BinaryWireCodec.supportsC2s(op)) {
        var target = routes.resolve(op, true, true);
        if (target != null && "binary".equals(target.name())) {
          return op;
        }
      }
    }
    throw new AssertionError("no binary-only P12 opcode found");
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void verifyLoadingGateDefaultDeny(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Logger logger = (Logger) LoggerFactory.getLogger(GameHandler.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try {
      Session session = createSession(ctx, channel, actor);
      require(session.gate().open("sector_transfer"), "loading gate must open");
      require(session.gate().isOpen(), "loading gate must report open");

      AtomicInteger spyCalls = new AtomicInteger();
      var spyTarget =
          new Target<GameHandler>(
              "test.loadingBlocked",
              Preparation.POSITION,
              (h, s, p) -> spyCalls.incrementAndGet());
      handler.dispatchTarget(session, new Packet(OP_REPAIR, new byte[] {2}), spyTarget, true);
      require(spyCalls.get() == 0, "default-deny must not invoke handler during loading");

      long beforeHits = handler.loadingGateBlockedHits();
      for (int i = 0; i < 5; i++) {
        handler.onPacket(session, new Packet(OP_REPAIR, new byte[] {2}));
      }
      require(
          handler.loadingGateBlockedHits() == beforeHits + 5L,
          "blocked hits must increment for every denied 0xD1E1 packet");
      require(drain(channel).isEmpty(), "0xD1E1 must emit 0 outbound packets while LoadingGate open");
      long warnCount =
          appender.list.stream()
              .map(ILoggingEvent::getFormattedMessage)
              .filter(
                  m ->
                      m.contains("[Game] blocked packet during loading gate")
                          && m.contains("op=0xD1E1"))
              .count();
      require(warnCount == 1L, "expected 1 rate-limited loading-gate warning, got " + warnCount);

      handler.onPacket(session, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]));
      require(
          handler.loadingGateBlockedHits() == beforeHits + 5L,
          "whitelisted clock sync must not be blocked during loading");
      require(
          drain(channel).size() == 1,
          "whitelisted clock sync must emit reply while LoadingGate open");

      session.gate().close(session, null, "verify_close");
      require(!session.gate().isOpen(), "loading gate must be closed");
      handler.onPacket(session, new Packet(OP_REPAIR, new byte[] {2}));
      List<Packet> replies = drain(channel);
      require(
          replies.size() == 2
              && replies.get(0).opcode() == REPLY_REPAIR
              && new PacketReader(replies.get(0).body()).u32() == 1L
              && replies.get(1).opcode() == REPLY_NOTICE,
          "0xD1E1 must execute normally after LoadingGate closes");
      require(
          Arrays.equals(replies.get(1).body(), RoleListBuilder.wstr(REJECT)),
          "expected REJECT message payload after LoadingGate closes");
    } finally {
      logger.detachAppender(appender);
      appender.stop();
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyLoadingGateRollbackOnRouteFailure(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createSession(ctx, channel, actor, "route-iso-gate-rollback");
      require(!session.gate().isOpen(), "fresh session loading gate must start closed");

      var openThenBoom =
          new Target<GameHandler>(
              "test.openGateBoom",
              Preparation.POSITION,
              (h, s, p) -> {
                s.gate().open("half_open_enter");
                throw new IllegalStateException("simulated failure after opening LoadingGate");
              });
      boolean succeeded =
          handler.dispatchTarget(session, new Packet(0xD20F, new byte[0]), openThenBoom, true);
      require(!succeeded, "dispatchTarget must return false when route throws");
      require(
          !session.gate().isOpen(),
          "newly opened LoadingGate must be discarded on route exception");
      require(channel.isOpen(), "single route exception must not close channel");

      AtomicInteger followUpCalls = new AtomicInteger();
      var healthy =
          new Target<GameHandler>(
              "test.postRollbackHealthy",
              Preparation.POSITION,
              (h, s, p) -> followUpCalls.incrementAndGet());
      require(
          handler.dispatchTarget(session, new Packet(OP_REPAIR, new byte[0]), healthy, true),
          "healthy route must succeed after LoadingGate rollback");
      require(followUpCalls.get() == 1, "subsequent packet must not be blocked after rollback");

      // If LoadingGate was already open before dispatch, rollback must NOT close it.
      require(session.gate().open("pre_existing_load"), "pre-existing LoadingGate must open");
      var allowedDuringLoadingBoom =
          new Target<GameHandler>(
              "test.allowedLoadingBoom",
              Preparation.POSITION,
              (h, s, p) -> {
                throw new RuntimeException("simulated failure while gate already open");
              },
              true,
              true);
      boolean allowedSucceeded =
          handler.dispatchTarget(
              session, new Packet(0xD20F, new byte[0]), allowedDuringLoadingBoom, true);
      require(!allowedSucceeded, "failing loading-allowed route must return false");
      require(
          session.gate().isOpen(),
          "rollback hook must not discard a LoadingGate that was already open before dispatch");
      session.gate().discard("test_cleanup");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyConsecutiveExceptionCircuitBreaker(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) {
    int threshold = GameHandler.maxConsecutiveRouteFailures();
    require(threshold == 5, "default consecutive failure threshold must be 5, got " + threshold);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createSession(ctx, channel, actor, "route-iso-circuit");
      var boom =
          new Target<GameHandler>(
              "test.circuitBoom",
              Preparation.POSITION,
              (h, s, p) -> {
                throw new IllegalStateException("simulated consecutive failure");
              });
      var healthy =
          new Target<GameHandler>("test.circuitReset", Preparation.POSITION, (h, s, p) -> {});

      for (int i = 1; i < threshold; i++) {
        require(
            !handler.dispatchTarget(session, new Packet(OP_REPAIR, new byte[0]), boom, true),
            "failing dispatch must return false");
        require(!session.isRevoked() && channel.isOpen(), "session must stay alive below threshold");
        require(
            handler.consecutiveRouteFailures(session) == i,
            "expected consecutive failure count " + i);
      }

      require(
          handler.dispatchTarget(session, new Packet(OP_REPAIR, new byte[0]), healthy, true),
          "healthy route must return true");
      require(
          handler.consecutiveRouteFailures(session) == 0,
          "healthy route must reset consecutive failure counter");

      for (int i = 1; i < threshold; i++) {
        handler.dispatchTarget(session, new Packet(OP_REPAIR, new byte[0]), boom, true);
        require(!session.isRevoked() && channel.isOpen(), "session must stay alive after reset");
      }
      handler.dispatchTarget(session, new Packet(OP_REPAIR, new byte[0]), boom, true);
      require(session.isRevoked(), "reaching threshold consecutive failures must revoke session");
      require(!channel.isOpen(), "reaching threshold consecutive failures must close channel");
      require(
          handler.consecutiveRouteFailures(session) == 0,
          "tripped circuit breaker must clear session failure counter");
    } finally {
      channel.finishAndReleaseAll();
    }

    EmbeddedChannel disconnectChannel = new EmbeddedChannel();
    try {
      Session disconnectSession =
          createSession(ctx, disconnectChannel, actor, "route-iso-circuit-disconnect");
      var boom =
          new Target<GameHandler>(
              "test.disconnectCleanupBoom",
              Preparation.POSITION,
              (h, s, p) -> {
                throw new RuntimeException("simulated failure before disconnect");
              });
      handler.dispatchTarget(disconnectSession, new Packet(OP_REPAIR, new byte[0]), boom, true);
      handler.dispatchTarget(disconnectSession, new Packet(OP_REPAIR, new byte[0]), boom, true);
      require(
          handler.consecutiveRouteFailures(disconnectSession) == 2,
          "expected 2 consecutive failures before disconnect");
      handler.onDisconnect(disconnectSession);
      require(
          handler.consecutiveRouteFailures(disconnectSession) == 0,
          "onDisconnect must clear consecutive failure counter");
    } finally {
      disconnectChannel.finishAndReleaseAll();
    }
  }

  private static void verifyPhase9InternalExceptionPropagatesToGameHandler(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    Logger logger = (Logger) LoggerFactory.getLogger(GameHandler.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try (var conn = ctx.database().open();
        var stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS p9_book(account INTEGER,k TEXT,PRIMARY KEY(account,k))");
      stmt.execute("DROP TRIGGER IF EXISTS fail_p9_book_insert");
      stmt.execute(
          "CREATE TRIGGER fail_p9_book_insert BEFORE INSERT ON p9_book "
              + "BEGIN SELECT RAISE(ABORT, 'simulated p9 internal failure'); END");
    }
    try {
      Session session = createSession(ctx, channel, actor, "route-iso-phase9");
      byte[] payload =
          new PacketWriter().bytes(RoleListBuilder.wstr("TestCollection")).u8(1).toByteArray();
      Packet bookmarkPacket = signedNativePacket(0x12A6, payload);

      handler.onPacket(session, bookmarkPacket);
      require(
          channel.isOpen() && channel.isActive(),
          "Phase9 internal exception must be isolated by GameHandler without closing channel");
      require(
          handler.consecutiveRouteFailures(session) == 1,
          "Phase9 internal exception must increment GameHandler consecutive failure count");
      boolean sawIsolationLog =
          appender.list.stream()
              .anyMatch(
                  event ->
                      event.getFormattedMessage().contains("[Game] route=")
                          && event.getFormattedMessage().contains("op=0x12A6")
                          && event.getThrowableProxy() != null
                          && IllegalStateException.class
                              .getName()
                              .equals(event.getThrowableProxy().getClassName()));
      require(
          sawIsolationLog,
          "Phase9 internal exception must propagate to GameHandler isolation error log");
    } finally {
      try (var conn = ctx.database().open();
          var stmt = conn.createStatement()) {
        stmt.execute("DROP TRIGGER IF EXISTS fail_p9_book_insert");
      }
      logger.detachAppender(appender);
      appender.stop();
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyP12SyncFailureDoesNotFlushPartialReply(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) throws Exception {
    String prevStockSync = System.getProperty("jfzr.p12.stockSync");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      System.setProperty("jfzr.p12.stockSync", "true");
      Session session = createSession(ctx, channel, actor, "route-iso-p12-flush");
      // Recreate minimal game_character(id, gold) after verifyEconomyTransientFailureReplies
      // dropped it: P12AttendanceRouletteService commits and produces a reply + stockWalletDirty,
      // while GoldSender.sendVerbatim -> CharacterDao.findById throws during syncAfterCommit.
      try (var conn = ctx.database().open();
          var stmt = conn.createStatement()) {
        stmt.execute("DROP TABLE IF EXISTS game_character");
        stmt.execute(
            "CREATE TABLE game_character("
                + "id INTEGER PRIMARY KEY, "
                + "gold INTEGER NOT NULL DEFAULT 0, "
                + "dia INTEGER NOT NULL DEFAULT 0, "
                + "updated_at TEXT)");
        stmt.execute("INSERT INTO game_character(id, gold, dia) VALUES(" + actor.id() + ", 0, 0)");
      }
      long now = System.currentTimeMillis();
      P12AttendanceRouletteService.configureEventWindow(
          new P12WaveStateDao(ctx.database()), true, now - 60_000L, now + 60_000L);

      Packet roulettePacket =
          signedNativePacket(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, new byte[0]);
      handler.onPacket(session, roulettePacket);
      require(
          channel.isOpen() && channel.isActive(),
          "P12 sync failure must be isolated by GameHandler without closing channel");
      require(
          handler.consecutiveRouteFailures(session) == 1,
          "P12 sync failure must increment GameHandler consecutive failure count");
      List<Packet> flushed = drain(channel);
      require(
          flushed.isEmpty(),
          "P12 sync failure must not flush half-baked reply packets on WriteBatchScope.close(), got "
              + flushed.size());
    } finally {
      P12WaveRouter.shutdownBatchEngine(ctx.database());
      restoreProperty("jfzr.p12.stockSync", prevStockSync);
      channel.finishAndReleaseAll();
    }
  }

  private static Packet signedNativePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 0; // sequence byte
    int crc = computeNativeChecksum(opcode, body);
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int computeNativeChecksum(int opcode, byte[] body) {
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int value = 0;
    int[] header = {
      total & 0xFF,
      (total >>> 8) & 0xFF,
      stream & 0xFF,
      (stream >>> 8) & 0xFF,
      opcode & 0xFF,
      (opcode >>> 8) & 0xFF
    };
    for (int b : header) {
      value = crcStep(value, b);
    }
    for (int i = 0; i < body.length - 2; i++) {
      value = crcStep(value, body[i] & 0xFF);
    }
    return value;
  }

  private static int crcStep(int value, int input) {
    int v = ((value >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((value << 8) & 0xFFFF) ^ v;
  }

  private static void verifyLoadingGateTimeoutAndOverflowDisconnect(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) throws Exception {
    EmbeddedChannel timeoutChannel = new EmbeddedChannel();
    try {
      Session session = createSession(ctx, timeoutChannel, actor);
      require(session.gate().open("timeout-regression"), "timeout gate must open");
      require(session.gate().intercept(0xF704, new byte[] {1, 2}), "frame must buffer");
      var openedAt = org.jfzr.protocol.LoadingGate.class.getDeclaredField("openedAt");
      openedAt.setAccessible(true);
      openedAt.setLong(
          session.gate(),
          System.currentTimeMillis() - org.jfzr.protocol.LoadingGate.TIMEOUT_MS - 50L);
      handler.onPacket(session, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]));
      require(session.gate().expired(), "timed-out loading gate must mark expired");
      require(session.isRevoked() && !timeoutChannel.isOpen(), "timeout must revoke and disconnect");
    } finally {
      timeoutChannel.finishAndReleaseAll();
    }

    EmbeddedChannel overflowChannel = new EmbeddedChannel();
    try {
      Session session = createSession(ctx, overflowChannel, actor);
      require(session.gate().open("overflow-regression"), "overflow gate must open");
      for (int i = 0; i <= org.jfzr.protocol.LoadingGate.MAX_BUFFERED_FRAMES; i++) {
        session.gate().intercept(0xF704, new byte[] {1});
      }
      require(session.gate().overflowed(), "exceeding MAX_BUFFERED_FRAMES must mark overflowed");
      handler.onPacket(session, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]));
      require(
          session.isRevoked() && !overflowChannel.isOpen(),
          "overflow must revoke and disconnect");
    } finally {
      overflowChannel.finishAndReleaseAll();
    }
  }

  private static void forceExpireGate(org.jfzr.protocol.LoadingGate gate) throws Exception {
    var openedAt = org.jfzr.protocol.LoadingGate.class.getDeclaredField("openedAt");
    openedAt.setAccessible(true);
    openedAt.setLong(
        gate, System.currentTimeMillis() - org.jfzr.protocol.LoadingGate.TIMEOUT_MS - 50L);
  }

  private static void verifyExpiredGateEscapeBlockedAndNoReopen(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) throws Exception {
    // 1) Expired gate rejects open() both after expiration is observed and on unobserved timeout.
    var gate = new org.jfzr.protocol.LoadingGate();
    require(gate.open("expire-reopen-check"), "fresh gate must open");
    long gen1 = gate.generation();
    require(gen1 == 1L, "first open must increment generation to 1, got " + gen1);
    forceExpireGate(gate);
    require(!gate.isOpen(), "expired gate must report closed");
    require(gate.expired() && gate.isViolated(), "expired gate must report violated");
    require(!gate.open("reopen-after-expire"), "expired gate must refuse open()");
    require(gate.generation() == gen1, "refused open() must not increment generation");
    require(!gate.isOpen(), "refused open() must keep gate closed");

    var unobservedGate = new org.jfzr.protocol.LoadingGate();
    require(unobservedGate.open("unobserved-expire"), "unobserved gate must open");
    long unobservedGen = unobservedGate.generation();
    forceExpireGate(unobservedGate);
    require(!unobservedGate.open("reopen-unobserved"), "unobserved expired gate must refuse open()");
    require(unobservedGate.expired() && unobservedGate.isViolated(), "unobserved expired gate must mark violated");
    require(unobservedGate.generation() == unobservedGen, "unobserved refused open() must not increment generation");

    // 2) Expired gate + slash / GM command must revoke and disconnect immediately.
    for (String cmd : new String[] {"/s expired_escape", "/gm status"}) {
      EmbeddedChannel slashChannel = new EmbeddedChannel();
      Session slashSession = createSession(ctx, slashChannel, actor, "route-iso-exp-cmd-" + cmd);
      try {
        require(slashSession.gate().open("expired-cmd"), "gate must open");
        forceExpireGate(slashSession.gate());
        require(!slashSession.gate().isOpen() && slashSession.gate().expired(), "gate must be expired");
        long violationsBefore = handler.loadingGateViolations();
        handler.handleSlashOrGmCommand(slashSession, cmd);
        require(slashSession.isRevoked(), "expired gate must revoke session on command " + cmd);
        require(!slashChannel.isOpen(), "expired gate must close channel on command " + cmd);
        require(drain(slashChannel).isEmpty(), "expired gate command must emit zero replies");
        require(
            handler.loadingGateViolations() == violationsBefore + 1,
            "expired gate command must increment loadingGateViolations");
      } finally {
        ctx.sessions().remove(slashSession);
        slashChannel.finishAndReleaseAll();
      }
    }

    // 3) Expired gate + unregistered opcode must revoke and disconnect immediately.
    EmbeddedChannel unregChannel = new EmbeddedChannel();
    Session unregSession = createSession(ctx, unregChannel, actor, "route-iso-exp-unreg");
    try {
      require(unregSession.gate().open("expired-unreg"), "gate must open");
      forceExpireGate(unregSession.gate());
      require(!unregSession.gate().isOpen() && unregSession.gate().expired(), "gate must be expired");
      ctx.unhandledOpcodes().remove(0xBEEF);
      long violationsBefore = handler.loadingGateViolations();
      long unregBefore = handler.unregisteredOpcodeHits();
      handler.onPacket(unregSession, new Packet(0xBEEF, new byte[0]));
      require(unregSession.isRevoked(), "expired gate must revoke session on unregistered opcode");
      require(!unregChannel.isOpen(), "expired gate must close channel on unregistered opcode");
      require(!ctx.unhandledOpcodes().contains(0xBEEF), "expired gate must not record unhandledOpcodes");
      require(
          handler.unregisteredOpcodeHits() == unregBefore,
          "expired gate must not increment unregisteredOpcodeHits");
      require(
          handler.loadingGateViolations() == violationsBefore + 1,
          "expired gate unregistered opcode must increment loadingGateViolations");
    } finally {
      ctx.sessions().remove(unregSession);
      unregChannel.finishAndReleaseAll();
    }

    // 4) Duplicate OP_SWITCH_CHANNEL on bound session must revoke and close channel.
    EmbeddedChannel dupSwitchCh = new EmbeddedChannel();
    Session dupSwitchSession = createSession(ctx, dupSwitchCh, actor, "route-iso-dup-switch");
    try {
      handler.onPacket(dupSwitchSession, new Packet(OpcodeCatalog.OP_SWITCH_CHANNEL, new byte[0]));
      require(dupSwitchSession.isRevoked(), "duplicate OP_SWITCH_CHANNEL must revoke session");
      require(!dupSwitchCh.isOpen(), "duplicate OP_SWITCH_CHANNEL must close channel");
    } finally {
      ctx.sessions().remove(dupSwitchSession);
      dupSwitchCh.finishAndReleaseAll();
    }
  }

  private static void verifyLoadingGateGenerationRollbackAndAllowedTransferRoutes(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) {
    require(OpcodeCatalog.isAllowedDuringLoading(0xD20F), "0xD20F must stay allowed during loading");
    require(OpcodeCatalog.isAllowedDuringLoading(37951), "37951 (0x943F) must stay allowed during loading");

    for (int op : new int[] {0xD20F, 37951}) {
      EmbeddedChannel channel = new EmbeddedChannel();
      Session session = createSession(ctx, channel, actor, "route-iso-gen-rb-" + op);
      try {
        require(session.gate().open("pre_existing_load"), "initial gate must open");
        long genBefore = session.gate().generation();

        // Healthy loading-allowed route must execute without blocking or disconnecting.
        AtomicInteger healthyCalls = new AtomicInteger();
        var healthyAllowed =
            new Target<GameHandler>(
                "test.loadingAllowedHealthy",
                Preparation.POSITION,
                (h, s, p) -> healthyCalls.incrementAndGet(),
                true,
                true);
        long blockedBefore = handler.loadingGateBlockedHits();
        long violationsBefore = handler.loadingGateViolations();
        require(
            handler.dispatchTarget(session, new Packet(op, new byte[0]), healthyAllowed, true),
            "healthy loading-allowed route must succeed for op 0x" + Integer.toHexString(op));
        require(healthyCalls.get() == 1, "healthy loading-allowed route must run");
        require(
            handler.loadingGateBlockedHits() == blockedBefore
                && handler.loadingGateViolations() == violationsBefore,
            "healthy loading-allowed route must not bump block or violation counters");
        require(
            session.gate().isOpen() && channel.isOpen() && !session.isRevoked(),
            "healthy loading-allowed route must keep open gate and active session");

        // Reopening a new generation during an open loading window and throwing must roll back.
        var reopenAndBoom =
            new Target<GameHandler>(
                "test.loadingReopenBoom",
                Preparation.POSITION,
                (h, s, p) -> {
                  s.gate().discard("switch_to_new_stage");
                  require(s.gate().open("reopened_mid_route"), "new generation gate must open");
                  throw new IllegalStateException("simulated failure after reopening gate");
                },
                true,
                true);
        boolean ok =
            handler.dispatchTarget(session, new Packet(op, new byte[0]), reopenAndBoom, true);
        require(!ok, "reopen-then-throw route must return false");
        require(
            session.gate().generation() == genBefore + 1,
            "reopen must have advanced gate generation");
        require(
            !session.gate().isOpen(),
            "generation change on route exception must roll back the newly opened gate");
        require(
            channel.isOpen() && !session.isRevoked(),
            "single route exception rollback must not disconnect session");
      } finally {
        ctx.sessions().remove(session);
        channel.finishAndReleaseAll();
      }
    }
  }


  private static void verifyEconomyTransientFailureReplies(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createSession(ctx, channel, actor);
      verifyInvalidArgStillSendsReject(ctx, channel, session);

      // Simulate transient SQL/schema failure so EconomySession.owner() fails with DB exception.
      try (var conn = ctx.database().open();
          var stmt = conn.createStatement()) {
        stmt.execute("PRAGMA foreign_keys=OFF");
        stmt.execute("DROP TABLE game_character");
      }

      assertStatusFailure(handler, channel, session, OP_DISASSEMBLY, REPLY_DISASSEMBLY);
      assertStatusFailure(handler, channel, session, OP_REASSIGN, REPLY_REASSIGN);
      assertStatusFailure(handler, channel, session, OP_REIDENTIFY, REPLY_REIDENTIFY);
      assertNoticeFailure(handler, channel, session, OP_REPAIR, TRANSIENT_FAILURE);
      verifyNoReplyWithoutCharacter(ctx, channel);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyInvalidArgStillSendsReject(
      GameContext ctx, EmbeddedChannel channel, Session session) {
    boolean handled = EconomyPacketRouter.tryHandle(ctx, session, new Packet(OP_REPAIR, new byte[] {2}));
    require(handled, "invalid repair packet should be handled");
    List<Packet> replies = drain(channel);
    require(replies.size() == 2, "expected 0x176E failure result and REJECT notice for repair");
    require(replies.get(0).opcode() == REPLY_REPAIR, "expected native repair reply 0x176E");
    require(new PacketReader(replies.get(0).body()).u32() == 1L, "expected repair failure status 1");
    require(replies.get(1).opcode() == REPLY_NOTICE, "expected REJECT notice");
    require(
        Arrays.equals(replies.get(1).body(), RoleListBuilder.wstr(REJECT)),
        "expected REJECT message payload");
  }

  private static void assertStatusFailure(
      GameHandler handler,
      EmbeddedChannel channel,
      Session session,
      int requestOp,
      int expectedReplyOp) {
    handler.onPacket(session, new Packet(requestOp, new byte[0]));
    require(channel.isOpen() && channel.isActive(), "channel closed on transient economy failure");
    List<Packet> replies = drain(channel);
    require(replies.size() == 1, "expected 1 reply for op 0x" + Integer.toHexString(requestOp));
    Packet reply = replies.get(0);
    require(reply.opcode() == expectedReplyOp, "unexpected reply opcode: 0x" + reply.opcodeHex());
    long status = new PacketReader(reply.body()).u32();
    require(status == 1L, "expected failure status 1, got " + status);
  }

  private static void assertNoticeFailure(
      GameHandler handler,
      EmbeddedChannel channel,
      Session session,
      int requestOp,
      String expectedMessage) {
    handler.onPacket(session, new Packet(requestOp, new byte[] {0}));
    require(channel.isOpen() && channel.isActive(), "channel closed on transient repair failure");
    List<Packet> replies = drain(channel);
    require(replies.size() == 2, "expected 0x176E failure result and notice reply for repair");
    require(replies.get(0).opcode() == REPLY_REPAIR, "expected native repair reply 0x176E");
    require(new PacketReader(replies.get(0).body()).u32() == 1L, "expected repair failure status 1");
    Packet reply = replies.get(1);
    require(reply.opcode() == REPLY_NOTICE, "expected notice opcode 3695");
    require(
        Arrays.equals(reply.body(), RoleListBuilder.wstr(expectedMessage)),
        "expected transient failure message");
  }

  private static void verifyNoReplyWithoutCharacter(GameContext ctx, EmbeddedChannel channel) {
    Session guest = new Session("route-iso-guest", channel, Stage.GAME);
    guest.account("route_iso_fixture");
    boolean handled = EconomyPacketRouter.tryHandle(ctx, guest, new Packet(OP_REPAIR, new byte[] {0}));
    require(handled, "guest economy packet should still return handled");
    require(drain(channel).isEmpty(), "must not send economy failure reply without characterId");
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    var result = new ArrayList<Packet>();
    channel.runPendingTasks();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        require(data.readUnsignedShortLE() == FrameCodec.HASH_NETSTREAM, "native frame signature");
        int opcode = data.readUnsignedShortLE();
        require(length == data.readableBytes() + FrameCodec.HEADER_LEN, "native frame length");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
