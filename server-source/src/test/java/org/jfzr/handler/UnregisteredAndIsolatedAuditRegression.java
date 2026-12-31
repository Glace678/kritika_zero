// 【模块职责】验证未注册上行包无会话准备副作用且不写盘，并验证隔离与未注册限流审计。
// 【上游入口与下游输出】使用隔离临时 SQLite、EmbeddedChannel 与真实 GameHandler/Dispatcher 校验。
// 【线程模型与不变量】单 JVM 夹具测试，不触碰真实玩家数据或线上网络。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更分派准备级或限流窗口后重新编译并运行本回归。
package org.jfzr.handler;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class UnregisteredAndIsolatedAuditRegression {
  private static final int ISOLATED_OP = 0x0019;

  private UnregisteredAndIsolatedAuditRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.diagnostics.frames", "true");
    check(Boolean.getBoolean("jfzr.diagnostics.frames"), "diagnostics frames flag not enabled");
    var routes = GameHandler.buildRoutes();
    int unregisteredOp = findUnregisteredOpcode(routes, 0xBEEF);
    var isolatedTarget = routes.resolve(ISOLATED_OP, false, false);
    check(isolatedTarget != null && isolatedTarget.preparation() == Preparation.ISOLATED,
        "isolated opcode route missing");
    check(isolatedTarget.action() == null, "isolated opcode must have null action");

    Path work = Files.createTempDirectory("jfzr-audit-regression-");
    Path dbPath = work.resolve("audit.sqlite");
    Path resourceRoot = prepareMinimalResourceRoot(work);
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resourceRoot.toString());
    System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
    Path uplinkDump = Path.of("docs", "uplink_dump", "uplink.jsonl");
    check(!Files.exists(uplinkDump), "test must run in clean cwd without uplink.jsonl");

    var config = ServerConfig.load();
    try (var game = openContext(config)) {
      exercise(game, routes, unregisteredOp, uplinkDump);
    } finally {
      deleteRecursively(work);
    }
    System.out.println("UNREGISTERED_AND_ISOLATED_AUDIT PASS op="
        + String.format("0x%04X", unregisteredOp));
  }

  private static void exercise(
      GameContext game,
      UnifiedOpcodeDispatcher<GameHandler> routes,
      int unregisteredOp,
      Path uplinkDump) {
    var handler = new GameHandler(game);
    var channel = new EmbeddedChannel();
    Logger logger = (Logger) LoggerFactory.getLogger(GameHandler.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try {
      var session = new Session("audit-session", channel, Stage.GAME);
      session.account("audit_fixture");
      game.sessions().add(session);
      game.sessions().claimAccountOwnership(session);
      verifyUnregistered(handler, session, channel, unregisteredOp, uplinkDump, appender.list);
      verifyIsolated(handler, session, channel, appender.list);
      verifyFloodBounded(handler, routes, session, unregisteredOp, uplinkDump);
    } finally {
      logger.detachAppender(appender);
      appender.stop();
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyUnregistered(
      GameHandler handler,
      Session session,
      EmbeddedChannel channel,
      int opcode,
      Path uplinkDump,
      List<ILoggingEvent> events) {
    byte[] payload = new byte[] {0x01, 0x02, 0x03, 0x04};
    for (int i = 0; i < 10; i++) {
      handler.onPacket(session, new Packet(opcode, payload));
    }
    check(!session.keepAliveStarted(), "unregistered opcode must not start keepAlive");
    check(!Files.exists(uplinkDump), "unregistered opcode must not write uplink.jsonl");
    check(handler.unregisteredOpcodeHits() == 10L,
        "unexpected unregistered hits: " + handler.unregisteredOpcodeHits());
    check(channel.outboundMessages().isEmpty(), "unregistered opcode must not emit packets");
    long warnCount = events.stream()
        .map(ILoggingEvent::getFormattedMessage)
        .filter(m -> m.contains("[Game] rejected unregistered opcode")
            && m.contains("session=audit-session")
            && m.contains("account=audit_fixture")
            && m.contains("hits=1"))
        .count();
    check(warnCount == 1L, "expected exactly 1 rate-limited unregistered warning, got " + warnCount);
  }

  private static void verifyIsolated(
      GameHandler handler,
      Session session,
      EmbeddedChannel channel,
      List<ILoggingEvent> events) {
    for (int i = 0; i < 10; i++) {
      handler.onPacket(session, new Packet(ISOLATED_OP, new byte[] {0x11, 0x22}));
    }
    check(handler.isolatedOpcodeHits() == 10L,
        "unexpected isolated hits: " + handler.isolatedOpcodeHits());
    check(!session.keepAliveStarted(), "isolated opcode must not start keepAlive");
    check(channel.outboundMessages().isEmpty(), "isolated opcode must not emit packets");
    long warnCount = events.stream()
        .map(ILoggingEvent::getFormattedMessage)
        .filter(m -> m.contains("[Game] rejected isolated opcode op=0x0019")
            && m.contains("session=audit-session")
            && m.contains("account=audit_fixture")
            && m.contains("hits=1"))
        .count();
    check(warnCount == 1L, "expected exactly 1 rate-limited isolated warning, got " + warnCount);
  }

  private static void verifyFloodBounded(
      GameHandler handler,
      UnifiedOpcodeDispatcher<GameHandler> routes,
      Session session,
      int firstOp,
      Path uplinkDump) {
    int probed = 0;
    for (int op = 1; op < 65536 && probed < 300; op++) {
      if (op == firstOp) {
        continue;
      }
      var target = routes.resolve(op, false, false);
      if (target != null && target.preparation() == Preparation.UNREGISTERED) {
        handler.onPacket(session, new Packet(op, new byte[0]));
        probed++;
      }
    }
    check(probed == 300, "could not find 300 unregistered opcodes");
    check(handler.unregisteredOpcodeHits() == 310L,
        "unexpected post-flood unregistered hits: " + handler.unregisteredOpcodeHits());
    check(!session.keepAliveStarted(), "flood must not start keepAlive");
    check(!Files.exists(uplinkDump), "flood must not write uplink.jsonl");
  }

  private static int findUnregisteredOpcode(
      UnifiedOpcodeDispatcher<GameHandler> routes, int preferred) {
    var target = routes.resolve(preferred, false, false);
    if (target != null && target.preparation() == Preparation.UNREGISTERED) {
      return preferred;
    }
    for (int op = 1; op < 65536; op++) {
      var candidate = routes.resolve(op, false, false);
      if (candidate != null && candidate.preparation() == Preparation.UNREGISTERED) {
        return op;
      }
    }
    throw new AssertionError("no unregistered opcode found");
  }

  private static Path prepareMinimalResourceRoot(Path work) throws Exception {
    Path resourceRoot = work.resolve("Resource");
    Path formula = resourceRoot.resolve("Common/Script/Formula/ScoreFomula.lua");
    Files.createDirectories(formula.getParent());
    Files.writeString(
        formula,
        "function CalculateScore(avgChainkill, avgMultikill)\n"
            + "  return avgChainkill * 1.0 + avgMultikill * 1.0\n"
            + "end\n");
    return resourceRoot;
  }

  private static GameContext openContext(ServerConfig config) throws Exception {
    var database = new Database(config.databasePath(), config.soloBalance());
    try {
      database.applySchema();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, database);
    } catch (Exception failure) {
      database.close();
      throw failure;
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
