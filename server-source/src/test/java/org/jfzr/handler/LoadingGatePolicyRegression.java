// 【模块职责】表驱动回归验证 LoadingGate 有界缓冲、超时/溢出状态机与 GameHandler 断连收口。
// 【上游入口与下游输出】独立临时 SQLite + EmbeddedChannel + 真实 LoadingGate / GameHandler / SessionPreparation。
// 【线程模型与不变量】单 JVM 隔离夹具，校验正常回放、超帧/超字节断连、超时断连、合法白名单放行与主动 discard 不误标。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 LoadingGate 上限或 GameHandler 断连策略后须同步更新本表驱动回归。
package org.jfzr.handler;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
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
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class LoadingGatePolicyRegression {
  private record ReplayCase(String label, int[] opcodes, byte[][] payloads) {}

  private record DiscardCase(String reason) {}

  private record AllowedOpcodeCase(String label, int opcode) {}

  private LoadingGatePolicyRegression() {}

  public static void main(String[] args) throws Exception {
    Path work =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath().normalize()
            : Files.createTempDirectory("loading-gate-policy-");
    Files.createDirectories(work);
    Path dbPath = work.resolve("fixture.sqlite");
    Files.deleteIfExists(dbPath);
    Path resourceRoot = prepareMinimalResources(work);
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resourceRoot.toString());
    System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("singleplayer.rebalance.enabled", "true");

    verifyUnitReplayBoundsAndDiscard();
    ServerConfig config = ServerConfig.load();
    try (GameContext ctx = openContext(config)) {
      CharacterDao.Character actor = seedActor(ctx.database());
      GameHandler handler = new GameHandler(ctx);
      verifyAllowedLoadingOpcodesPass(ctx, handler, actor);
      verifyFrameOverflowDisconnects(ctx, handler, actor);
      verifyByteOverflowDisconnects(ctx, handler, actor);
      verifyTimeoutDisconnectsAndSkipsKeepAlive(ctx, handler, actor);
    }
    System.out.println("LOADING_GATE_POLICY_REGRESSION PASS");
  }

  private static void verifyUnitReplayBoundsAndDiscard() throws Exception {
    require(LoadingGate.MODE == LoadingGate.Mode.SUSPEND, "expected default SUSPEND mode");
    require(LoadingGate.MAX_BUFFERED_FRAMES == 512, "default MAX_BUFFERED_FRAMES must be 512");
    require(
        LoadingGate.MAX_BUFFERED_BYTES == 2L * 1024L * 1024L,
        "default MAX_BUFFERED_BYTES must be 2MiB");

    ReplayCase[] replayCases =
        new ReplayCase[] {
          new ReplayCase(
              "ordered-three-frames",
              new int[] {0xF704, 0x4BE3, 0x1A66},
              new byte[][] {{1, 2}, {3, 4, 5}, {6}}),
          new ReplayCase(
              "null-and-nonnull-payload",
              new int[] {0xAB0B, 0x221A},
              new byte[][] {null, {9, 8, 7}})
        };
    for (ReplayCase testCase : replayCases) {
      verifyOrderedReplayCase(testCase);
    }

    DiscardCase[] discardCases =
        new DiscardCase[] {
          new DiscardCase("character switch"),
          new DiscardCase("return village")
        };
    for (DiscardCase discardCase : discardCases) {
      verifyActiveDiscardNotFault(discardCase);
    }

    verifyCustomFrameAndByteLimits();
  }

  private static void verifyOrderedReplayCase(ReplayCase testCase) {
    LoadingGate gate = new LoadingGate(20000L, 16, 4096L);
    Session dummy = new Session("unit-" + testCase.label(), null, Stage.GAME);
    require(gate.open(testCase.label()), testCase.label() + ": open failed");
    long expectedBytes = 0L;
    for (int i = 0; i < testCase.opcodes().length; i++) {
      byte[] payload = testCase.payloads()[i];
      require(gate.intercept(testCase.opcodes()[i], payload), testCase.label() + ": intercept");
      expectedBytes += payload == null ? 0 : payload.length;
    }
    require(gate.bufferedFrames() == testCase.opcodes().length, testCase.label() + ": frame count");
    require(gate.bufferedBytes() == expectedBytes, testCase.label() + ": byte count");

    List<Integer> replayedOps = new ArrayList<>();
    List<byte[]> replayedBodies = new ArrayList<>();
    int flushed =
        gate.close(
            dummy,
            (s, op, body) -> {
              replayedOps.add(op);
              replayedBodies.add(body);
            },
            "ready");
    require(flushed == testCase.opcodes().length, testCase.label() + ": flushed count mismatch");
    require(!gate.isOpen() && !gate.expired() && !gate.overflowed(), testCase.label() + ": clean");
    require(gate.bufferedFrames() == 0 && gate.bufferedBytes() == 0L, testCase.label() + ": empty");
    for (int i = 0; i < testCase.opcodes().length; i++) {
      require(replayedOps.get(i) == testCase.opcodes()[i], testCase.label() + ": op order");
      require(
          Arrays.equals(replayedBodies.get(i), testCase.payloads()[i]),
          testCase.label() + ": payload order");
    }
  }

  private static void verifyActiveDiscardNotFault(DiscardCase discardCase) {
    LoadingGate gate = new LoadingGate(20000L, 16, 4096L);
    require(gate.open("before-" + discardCase.reason()), "open before discard");
    require(gate.intercept(0xF704, new byte[] {1, 2, 3}), "intercept before discard");
    gate.discard(discardCase.reason());
    require(!gate.isOpen(), discardCase.reason() + ": gate must close");
    require(!gate.expired(), discardCase.reason() + ": discard must not set expired");
    require(!gate.overflowed(), discardCase.reason() + ": discard must not set overflowed");
    require(gate.bufferedFrames() == 0 && gate.bufferedBytes() == 0L, "discard must clear buffer");
    require(gate.open("after-" + discardCase.reason()), "gate must reopen cleanly after discard");
    gate.discard("cleanup");
  }

  private static void verifyCustomFrameAndByteLimits() {
    LoadingGate frameGate = new LoadingGate(20000L, 3, 4096L);
    require(frameGate.open("frame-limit"), "frameGate open");
    for (int i = 0; i < 3; i++) {
      require(frameGate.intercept(0xF704, new byte[] {1}), "within frame limit");
    }
    require(!frameGate.overflowed() && frameGate.bufferedFrames() == 3, "exact frame boundary ok");
    require(frameGate.intercept(0xF704, new byte[] {1}), "overflow frame returns true");
    require(frameGate.overflowed() && !frameGate.isOpen(), "frame overflow must latch");
    require(frameGate.bufferedFrames() == 0 && frameGate.bufferedBytes() == 0L, "overflow clears");

    LoadingGate byteGate = new LoadingGate(20000L, 100, 10L);
    require(byteGate.open("byte-limit"), "byteGate open");
    require(byteGate.intercept(0xF704, new byte[6]), "6B within 10B");
    require(byteGate.intercept(0xF704, new byte[4]), "10B exact boundary ok");
    require(!byteGate.overflowed() && byteGate.bufferedBytes() == 10L, "exact byte boundary ok");
    require(byteGate.intercept(0xF704, new byte[1]), "11B triggers overflow");
    require(byteGate.overflowed() && !byteGate.isOpen(), "byte overflow must latch");
    require(byteGate.bufferedFrames() == 0 && byteGate.bufferedBytes() == 0L, "byte overflow clears");
  }

  private static void verifyAllowedLoadingOpcodesPass(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) {
    AllowedOpcodeCase[] allowedCases =
        new AllowedOpcodeCase[] {
          new AllowedOpcodeCase("0xFE97-StageLoadRequest", OpcodeCatalog.OP_STAGE_LOAD_REQUEST),
          new AllowedOpcodeCase("0x9033-ActorsLoaded", OpcodeCatalog.OP_ACTORS_LOADED),
          new AllowedOpcodeCase("0xD20F-StageEnterMid", OpcodeCatalog.OP_STAGE_ENTER_MID),
          new AllowedOpcodeCase("37951-ReturnVillage", OpcodeCatalog.OP_RETURN_VILLAGE)
        };
    var routes = GameHandler.buildRoutes();
    for (AllowedOpcodeCase item : allowedCases) {
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = createSession(ctx, channel, actor, "allowed-" + item.label());
        require(session.gate().open("active-load-" + item.label()), item.label() + ": open");
        var resolved = routes.resolve(item.opcode(), true, true);
        require(
            resolved != null && resolved.allowDuringLoading(),
            item.label() + ": must be allowed during loading");
        AtomicInteger invoked = new AtomicInteger();
        Target<GameHandler> spy =
            new Target<>(
                "test." + item.label(),
                Preparation.POSITION,
                (h, s, p) -> invoked.incrementAndGet(),
                true,
                true);
        handler.dispatchTarget(session, new Packet(item.opcode(), new byte[0]), spy, true);
        require(invoked.get() == 1, item.label() + ": must not be blocked during valid loading");
        require(!session.isRevoked() && channel.isOpen(), item.label() + ": must stay connected");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void verifyFrameOverflowDisconnects(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Logger logger = (Logger) LoggerFactory.getLogger(GameHandler.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try {
      Session session = createSession(ctx, channel, actor, "frame-overflow");
      require(session.gate().open("overflow-frames"), "open gate");
      for (int i = 0; i < LoadingGate.MAX_BUFFERED_FRAMES; i++) {
        require(session.gate().intercept(0xF704, new byte[] {1}), "within 512 frames");
      }
      require(!session.gate().overflowed(), "512 frames must not overflow");
      require(session.gate().intercept(0xF704, new byte[] {2}), "513th frame overflows");
      require(session.gate().overflowed(), "513th frame must set overflowed");
      require(session.gate().bufferedFrames() == 0, "overflow must clear frames");

      long beforeViolations = handler.loadingGateViolations();
      handler.onPacket(session, new Packet(OpcodeCatalog.OP_STAGE_LOAD_REQUEST, new byte[0]));
      require(session.isRevoked(), "overflow must revoke session");
      require(!channel.isOpen(), "overflow must close channel");
      require(
          handler.loadingGateViolations() == beforeViolations + 1L,
          "overflow must increment loadingGateViolations");
      long warnCount =
          appender.list.stream()
              .map(ILoggingEvent::getFormattedMessage)
              .filter(m -> m.contains("loading gate overflow"))
              .count();
      require(warnCount >= 1L, "expected loading gate overflow audit log");
    } finally {
      logger.detachAppender(appender);
      appender.stop();
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyByteOverflowDisconnects(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createSession(ctx, channel, actor, "byte-overflow");
      require(session.gate().open("overflow-bytes"), "open gate");
      byte[] chunk = new byte[512 * 1024];
      for (int i = 0; i < 4; i++) {
        require(session.gate().intercept(0xF704, chunk), "within 2MiB");
      }
      require(!session.gate().overflowed(), "exact 2MiB must not overflow");
      require(session.gate().intercept(0xF704, new byte[] {1}), "2MiB+1B overflows");
      require(session.gate().overflowed(), "2MiB+1B must set overflowed");
      require(session.gate().bufferedBytes() == 0L, "byte overflow must clear bytes");

      handler.onPacket(session, new Packet(OpcodeCatalog.OP_ACTORS_LOADED, new byte[0]));
      require(session.isRevoked(), "byte overflow must revoke session");
      require(!channel.isOpen(), "byte overflow must close channel");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyTimeoutDisconnectsAndSkipsKeepAlive(
      GameContext ctx, GameHandler handler, CharacterDao.Character actor) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createSession(ctx, channel, actor, "timeout-disconnect");
      require(session.gate().open("stalled-load"), "open gate");
      require(session.gate().intercept(0xF704, new byte[] {7, 8, 9}), "buffer frame");
      backdateOpenedAt(session.gate(), System.currentTimeMillis() - LoadingGate.TIMEOUT_MS - 100L);

      long beforeViolations = handler.loadingGateViolations();
      handler.onPacket(session, new Packet(OpcodeCatalog.OP_STAGE_LOAD_REQUEST, new byte[0]));
      require(session.gate().expired(), "timeout must set expired flag");
      require(session.gate().bufferedFrames() == 0, "timeout must clear buffered frames");
      require(session.isRevoked(), "timeout must revoke session");
      require(!channel.isOpen(), "timeout must close channel");
      require(
          handler.loadingGateViolations() == beforeViolations + 1L,
          "timeout must increment loadingGateViolations");

      SessionPreparation.prepareSession(
          handler, session, new Packet(OpcodeCatalog.OP_STAGE_LOAD_REQUEST, new byte[0]));
      require(
          !session.keepAliveStarted(),
          "timed-out revoked session must not start keepalive");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void backdateOpenedAt(LoadingGate gate, long timestampMs) throws Exception {
    Field openedAt = LoadingGate.class.getDeclaredField("openedAt");
    openedAt.setAccessible(true);
    openedAt.setLong(gate, timestampMs);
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
        StandardCharsets.ISO_8859_1);
    return resourceRoot;
  }

  private static GameContext openContext(ServerConfig config) throws Exception {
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
    var account = new AccountDao(db).findOrCreate("loading_gate_fixture", "");
    var actor = new CharacterDao(db).create(account.id(), 0, "GateHero", 1);
    require(actor != null && actor.id() > 0, "failed to create fixture character");
    return actor;
  }

  private static Session createSession(
      GameContext ctx, EmbeddedChannel channel, CharacterDao.Character actor, String id) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account("loading_gate_fixture");
    session.selectCharacter(actor);
    session.villageEntry(true);
    session.combatPlayerHp(100.0);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
