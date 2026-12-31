/* 【模块职责】对抗回归验证游戏服 0x7B9C 登出与网关 0xE349 关闭即时吊销会话并阻断关后请求。
 * 【上游入口与下游输出】在隔离临时 SQLite 与 Netty EmbeddedChannel 中驱动 ConnectionHandler、GameHandler 与 GatewayHandler。
 * 【线程模型与不变量】测试仅使用临时目录数据库并在 finally 中关闭通道、批处理引擎与上下文，不触碰真实存档库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 SessionGatewayRouter、GatewayBusinessRequests 或 GatewayHandler 后运行本类 main。
 */

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.data.Database;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class Loop03LogoffShutdownRevokeRegression {
  private static final int OP_LOGOFF = 0x7B9C;
  private static final int F_LOGOFF = 0xD925;
  private static final int OP_REQUEST_SERVER_TIME = 0xAA5B;
  private static final int OP_GATEWAY_SHUTDOWN = 0xE349;
  private static final int OP_REQUEST_SWITCH_CHANNEL = 0x1299;
  private static final int OP_REQUEST_CASH_INFO = 0x7D77;
  private static final int OP_UPDATE_ACCOUNT_OPTION = 0xF969;
  private static final int OP_WHO_ARE_YOU = 37981;
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private Loop03LogoffShutdownRevokeRegression() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static ServerConfig testConfig(Path dbPath) {
    Path resDir =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal")
            : Path.of("../resource-minimal");
    ServerConfig base = ServerConfig.load();
    return new ServerConfig(
        base.bindAddress(),
        base.worldStatusPort(),
        base.gatewayPort(),
        base.gamePort(),
        dbPath.toString(),
        resDir.toAbsolutePath().toString(),
        base.frameMode(),
        base.frameDumpLimit(),
        base.worldName(),
        base.worldStatusText(),
        base.advertiseHost(),
        base.logLevel(),
        base.worldStatusReplyEnabled(),
        base.worldStatusReplyOp(),
        base.handshakeReplyEnabled(),
        false,
        base.loginBatchReplyIndices(),
        false,
        base.autoAdvanceSec(),
        base.roleListFrom(),
        base.roleListTo(),
        base.keepAliveSec(),
        false,
        base.worldStatusPushHex(),
        base.soloBalance());
  }

  private static GameContext openContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedChannelTables(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS login_channel("
              + "number INTEGER, id TEXT PRIMARY KEY, title TEXT, enabled INTEGER,"
              + " capacity INTEGER, min_pvp_point INTEGER, max_pvp_point INTEGER,"
              + " property_id TEXT, crowded_low INTEGER, crowded_high INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS login_protocol_config("
              + "key TEXT PRIMARY KEY, value TEXT NOT NULL, evidence TEXT NOT NULL)");
      st.execute(
          "INSERT OR IGNORE INTO login_channel VALUES("
              + "1,'local-game','LocalGame',1,1000,0,0,'prop',100,800)");
      st.execute(
          "INSERT OR IGNORE INTO login_protocol_config VALUES("
              + "'default.channel.id','local-game','test'),"
              + "('gateway.channel.id','local-login','test')");
    }
  }

  private static byte[] encodeClientFrame(ICryptor clientEnc, int opcode, byte[] body) {
    byte[] raw = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    clientEnc.encodeInPlace(raw, 4, raw.length - 4);
    return raw;
  }

  private static Packet readServerPacket(
      EmbeddedChannel channel, FrameCodec codec, ICryptor clientDec) {
    ByteBuf out = channel.readOutbound();
    if (out == null) {
      return null;
    }
    try {
      byte[] raw = new byte[out.readableBytes()];
      out.readBytes(raw);
      if (clientDec != null) {
        clientDec.decodeInPlace(raw, 4, raw.length - 4);
      }
      Packet inner = FrameCodec.unwrapContainer(raw);
      if (inner != null) {
        return inner;
      }
      FrameCodec.Decoded decoded = codec.tryDecode(raw, raw.length);
      check(decoded.frame() != null, "出站帧必须正常解码");
      return decoded.frame();
    } finally {
      out.release();
    }
  }

  private static List<Packet> drainServerPackets(
      EmbeddedChannel channel, FrameCodec codec, ICryptor clientDec) {
    List<Packet> packets = new ArrayList<>();
    Packet next;
    while ((next = readServerPacket(channel, codec, clientDec)) != null) {
      packets.add(next);
    }
    return packets;
  }

  private static void testGameLogoffPipelinedClockBlocked(GameContext ctx) {
    GameHandler gameHandler = new GameHandler(ctx);
    long accId = ctx.accounts().findOrCreate("loop03GameUser", "").id();
    int charId = Math.toIntExact(ctx.characters().create(accId, 0, "Loop03Hero", 1).id());

    ConnectionHandler connHandler = new ConnectionHandler(ctx, Stage.GAME, gameHandler);
    EmbeddedChannel channel = new EmbeddedChannel(connHandler);
    try {
      Packet whoAreYou = readServerPacket(channel, ctx.frameCodec(), null);
      check(whoAreYou != null && whoAreYou.opcode() == OP_WHO_ARE_YOU, "游戏服握手应先下发 WhoAreYou");

      Session session = ctx.sessions().byStage(Stage.GAME).iterator().next();
      ICryptor clientEnc = CryptorFactory.serverDownlink(session.handshakeEncKey());
      ICryptor clientDec = CryptorFactory.clientUplink(session.handshakeDecKey());
      session.account("loop03GameUser");
      session.accountId(accId);
      session.characterId(charId);
      session.secondPasswordAuthenticated(true);
      check(ctx.sessions().claimAccountOwnership(session) == null, "测试会话应取得账号所有权");

      byte[] logoffFrame = encodeClientFrame(clientEnc, OP_LOGOFF, new byte[0]);
      byte[] clockFrame = encodeClientFrame(clientEnc, OP_REQUEST_SERVER_TIME, new byte[0]);
      channel.writeInbound(Unpooled.wrappedBuffer(logoffFrame, clockFrame));
      channel.runPendingTasks();

      check(session.shutdownRequested(), "0x7B9C 必须置位 shutdownRequested=true");
      check(session.isRevoked(), "0x7B9C 必须即时调用 revoke()");
      check(!session.secondPasswordAuthenticated(), "0x7B9C 必须清除二次密码认证态");
      check(!channel.isActive(), "0x7B9C 写出 0xD925 后必须关闭通道");
      check(session.isSharedStateCleaned(), "0x7B9C 必须完成共享状态清理（onDisconnect 幂等执行）");
      check(!ctx.sessions().isActiveAccountOwner(session), "0x7B9C 必须释放账号所有权");

      List<Packet> replies = drainServerPackets(channel, ctx.frameCodec(), clientDec);
      check(replies.size() == 1, "同批次 0x7B9C + 0xAA5B 仅允许 1 条出站报文，实际=" + replies.size());
      check(replies.get(0).opcode() == F_LOGOFF, "唯一出站报文必须是 0xD925");
      Map<String, Object> fields = P12BinaryWireCodec.decodeS2c(F_LOGOFF, replies.get(0).body());
      check(((Number) fields.get("Result")).intValue() == 0, "0xD925 Result 必须为 0");

      gameHandler.onPacket(session, new Packet(OP_LOGOFF, new byte[0]));
      check(channel.readOutbound() == null, "重复 0x7B9C 不得产生额外回包");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testGatewayShutdownRevokesAndBlocksSwitchTicket(GameContext ctx) {
    try (GatewayHandler gatewayHandler = new GatewayHandler(ctx)) {
      long accId = ctx.accounts().findOrCreate("loop03GwUser", "").id();
      ConnectionHandler connHandler = new ConnectionHandler(ctx, Stage.GATEWAY, gatewayHandler);
      EmbeddedChannel channel = new EmbeddedChannel(connHandler);
      try {
        Packet whoAreYou = readServerPacket(channel, ctx.frameCodec(), null);
        check(whoAreYou != null && whoAreYou.opcode() == OP_WHO_ARE_YOU, "网关握手应先下发 WhoAreYou");

        Session gwSession = ctx.sessions().byStage(Stage.GATEWAY).iterator().next();
        ICryptor clientEnc = CryptorFactory.serverDownlink(gwSession.handshakeEncKey());
        gwSession.account("loop03GwUser");
        gwSession.accountId(accId);

        byte[] shutdownFrame = encodeClientFrame(clientEnc, OP_GATEWAY_SHUTDOWN, new byte[0]);
        channel.writeInbound(Unpooled.wrappedBuffer(shutdownFrame));
        channel.runPendingTasks();

        check(gwSession.shutdownRequested(), "0xE349 必须置位 shutdownRequested=true");
        check(gwSession.isRevoked(), "0xE349 必须即时调用 revoke()");
        check(!channel.isActive(), "0xE349 必须主动关闭网关通道");
        check(channel.readOutbound() == null, "0xE349 不应产生额外出站应答");

        gatewayHandler.onPacket(gwSession, new Packet(OP_REQUEST_SWITCH_CHANNEL, new byte[0]));
        channel.runPendingTasks();
        check(channel.readOutbound() == null, "0xE349 后再次投递 0x1299 不得产生任何出站报文");
        check(
            ctx.loginFrames().revokeSwitchTickets("loop03GwUser") == 0,
            "0xE349 后投递 0x1299 不得在 AccountRegistry 中签发切线票据");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void testGatewayShutdownRequestedGuardRevokesAndBlocksAllOps(GameContext ctx) {
    try (GatewayHandler gatewayHandler = new GatewayHandler(ctx)) {
      long accId = ctx.accounts().findOrCreate("loop03GuardUser", "").id();
      int[] blockedOpcodes = {
        OP_REQUEST_SWITCH_CHANNEL, OP_REQUEST_CASH_INFO, OP_UPDATE_ACCOUNT_OPTION
      };
      for (int opcode : blockedOpcodes) {
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
          Session session = new Session("loop03-guard-" + opcode, channel, Stage.GATEWAY);
          session.account("loop03GuardUser");
          session.accountId(accId);
          session.shutdownRequested(true);
          check(!session.isRevoked(), "初始仅置位 shutdownRequested，isRevoked 应为 false");

          gatewayHandler.onPacket(session, new Packet(opcode, new byte[0]));
          channel.runPendingTasks();

          check(session.isRevoked(), "GatewayHandler 命中 shutdownRequested 时必须调用 revoke()");
          check(!channel.isActive(), "GatewayHandler 命中 shutdownRequested 时必须关闭通道");
          check(channel.readOutbound() == null, "GatewayHandler 拦截关后请求不得产生出站报文");
        } finally {
          channel.finishAndReleaseAll();
        }
      }
      check(
          ctx.loginFrames().revokeSwitchTickets("loop03GuardUser") == 0,
          "shutdownRequested 拦截 0x1299 后不得新签发切线票据");
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // 临时目录尽力清理
                }
              });
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("loop03-logoff-shutdown-");
    Path dbPath = dir.resolve("loop03.db");
    ServerConfig config = testConfig(dbPath);
    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      seedChannelTables(db);
      try (GameContext ctx = openContext(config, db)) {
        try {
          testGameLogoffPipelinedClockBlocked(ctx);
          testGatewayShutdownRevokesAndBlocksSwitchTicket(ctx);
          testGatewayShutdownRequestedGuardRevokesAndBlocksAllOps(ctx);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
    } finally {
      deleteTree(dir);
    }
    System.out.println(
        "{\"loop03LogoffShutdownRevokeAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }
}
