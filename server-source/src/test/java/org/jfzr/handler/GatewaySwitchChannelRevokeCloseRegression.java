// 【模块职责】验证网关切频签票后即时单会话吊销、优雅关连与粘包拦截，以及 startAutoAdvance 定时守卫。
// 【上游入口与下游输出】在隔离临时 SQLite 库与 EmbeddedChannel 上构造真实 ConnectionHandler、GatewayHandler 与 GameContext。
// 【线程模型与不变量】所有用例在临时目录与内存通道中执行，绝不触碰真实存档，结束时释放上下文与临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 GatewayBusinessRequests.onRequestSwitchChannel 或 GameContext.startAutoAdvance 后须复跑本用例。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GatewaySwitchChannelRevokeCloseRegression {
  private static int assertions;

  private GatewaySwitchChannelRevokeCloseRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("GatewaySwitchChannelRevokeCloseRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("gateway-switch-revoke-close-");
    Path dbPath = dir.resolve("switch-revoke.db");
    ServerConfig config = buildConfig(dbPath, dir, true, 1);
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedDatabase(db);
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, db);

      testCase1SwitchChannelPipelinedRevokeCloseAndTicketValid(ctx);
      testCase1bReentryGuardBlocksAlreadySwitchedSession(ctx);
      testCase2aAutoAdvancePreGuardAndAsyncRevokeSilentExit(ctx);
      testCase2bAutoAdvanceNormalTerminalHandoff(ctx);
      testCase2cAutoAdvanceDbBanSafeCatch(ctx, db);
      System.out.println(
          "GATEWAY_SWITCH_CHANNEL_REVOKE_CLOSE_REGRESSION PASS assertions=" + assertions);
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static ServerConfig buildConfig(
      Path dbPath, Path dir, boolean autoAdvanceEnabled, int autoAdvanceSec) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331, dbPath.toString(), dir.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", autoAdvanceEnabled, autoAdvanceSec, 8, 30, 15,
        false, "", SoloBalance.VANILLA);
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    String pwHash = GatewayHandler.hashSaltedPassword("StrongPass#2026");
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS login_channel("
              + "number INTEGER, id TEXT PRIMARY KEY, title TEXT, enabled INTEGER,"
              + " capacity INTEGER, min_pvp_point INTEGER, max_pvp_point INTEGER,"
              + " property_id TEXT, crowded_low INTEGER, crowded_high INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS login_protocol_config("
              + "key TEXT PRIMARY KEY, value TEXT NOT NULL, evidence TEXT NOT NULL DEFAULT 'test')");
      st.execute(
          "INSERT OR IGNORE INTO login_channel VALUES("
              + "1,'local-game','LocalGame',1,1000,0,0,'prop',100,800)");
      st.execute(
          "INSERT OR IGNORE INTO login_protocol_config(key,value,evidence) VALUES"
              + "('default.channel.id','local-game','test'),"
              + "('gateway.channel.id','local-login','test')");
      try (PreparedStatement ins =
          conn.prepareStatement(
              "INSERT INTO account(id,login,password_hash,publisher,banned,cash_point)"
                  + " VALUES(?,?,?,'tencent',0,100)")) {
        insertAccount(ins, 2001L, "SwitchPipeUser", pwHash);
        insertAccount(ins, 2002L, "AutoRevokeUser", pwHash);
        insertAccount(ins, 2003L, "AutoNormalUser", pwHash);
        insertAccount(ins, 2004L, "AutoBanUser", pwHash);
      }
    }
  }

  private static void insertAccount(PreparedStatement ins, long id, String login, String pwHash)
      throws Exception {
    ins.setLong(1, id);
    ins.setString(2, login);
    ins.setString(3, pwHash);
    ins.executeUpdate();
  }

  private static void testCase1SwitchChannelPipelinedRevokeCloseAndTicketValid(GameContext ctx) {
    GatewayHandler gatewayHandler = new GatewayHandler(ctx);
    EmbeddedChannel existingGameCh = new EmbeddedChannel();
    Session existingGameSession = new Session("case1-active-game", existingGameCh, Stage.GAME);
    existingGameSession.account("SwitchPipeUser");
    existingGameSession.accountId(2001L);
    ctx.sessions().add(existingGameSession);
    ctx.sessions().claimAccountOwnership(existingGameSession);

    ConnectionHandler gwConn = new ConnectionHandler(ctx, Stage.GATEWAY, gatewayHandler);
    EmbeddedChannel gwCh = new EmbeddedChannel(gwConn);
    try {
      Packet whoAreYou = readNextServerPacket(gwCh, ctx.frameCodec(), null);
      check(whoAreYou.opcode() == 37981, "Case1: gateway handshake emits WhoAreYou");
      Session gwSession = findGatewaySession(ctx, gwCh);
      ICryptor clientEnc = CryptorFactory.serverDownlink(gwSession.handshakeEncKey());
      ICryptor clientDec = CryptorFactory.clientUplink(gwSession.handshakeDecKey());
      gwSession.account("SwitchPipeUser");
      gwSession.accountId(2001L);

      byte[] req1 = encodeClientFrame(clientEnc, 4761, new byte[0]);
      byte[] req2 = encodeClientFrame(clientEnc, 4761, new byte[0]);
      byte[] trailingList = encodeClientFrame(clientEnc, 63239, new byte[0]);
      gwCh.writeInbound(Unpooled.wrappedBuffer(req1, req2, trailingList));
      gwCh.runPendingTasks();

      Packet allow = readNextServerPacket(gwCh, ctx.frameCodec(), clientDec);
      check(allow.opcode() == 28780, "Case1: outbound frame is AllowSwitchChannel(28780)");
      check(gwCh.readOutbound() == null, "Case1: pipelined 4761 and 63239 emit zero extra frames");
      check(gwSession.switchChannelRequested(), "Case1: switchChannelRequested set to true");
      check(gwSession.isRevoked(), "Case1: gwSession revoked immediately");
      check(!gwCh.isOpen(), "Case1: gateway channel closed after flushing AllowSwitchChannel");
      check(!ctx.sessions().byStage(Stage.GATEWAY).contains(gwSession),
          "Case1: closed gateway session removed from SessionManager");
      check(ctx.sessions().isActiveAccountOwner(existingGameSession),
          "Case1: gateway revoke does not disturb Stage.GAME active account ownership");

      Session claimGame = new Session("case1-claim-game", null, Stage.GAME);
      byte[] claimBody = extractSwitchClaimBody(allow.body());
      check(ctx.loginFrames().claimSwitch(claimGame, claimBody),
          "Case1: switch ticket from AllowSwitchChannel is claimable on Stage.GAME");
      check(ctx.loginFrames().revokeSwitchTickets("SwitchPipeUser") == 0,
          "Case1: no second switch ticket issued from pipelined 4761");
    } finally {
      ctx.sessions().remove(existingGameSession);
      existingGameCh.finishAndReleaseAll();
      gwCh.finishAndReleaseAll();
    }
  }

  private static void testCase1bReentryGuardBlocksAlreadySwitchedSession(GameContext ctx) {
    GatewayHandler gatewayHandler = new GatewayHandler(ctx);
    EmbeddedChannel gwCh = new EmbeddedChannel();
    Session gwSession = new Session("case1b-reentry", gwCh, Stage.GATEWAY);
    gwSession.account("SwitchPipeUser");
    gwSession.accountId(2001L);
    gwSession.switchChannelRequested(true);
    try {
      gatewayHandler.onPacket(gwSession, new Packet(4761, new byte[0]));
      gwCh.runPendingTasks();
      check(gwCh.readOutbound() == null, "Case1b: re-entry 4761 emits zero frames");
      check(!gwCh.isOpen(), "Case1b: re-entry 4761 closes channel");
      check(ctx.loginFrames().revokeSwitchTickets("SwitchPipeUser") == 0,
          "Case1b: re-entry 4761 issues no ticket");
    } finally {
      gwCh.finishAndReleaseAll();
    }
  }

  private static void testCase2aAutoAdvancePreGuardAndAsyncRevokeSilentExit(GameContext ctx) {
    EmbeddedChannel preRevokedCh = new EmbeddedChannel();
    Session preRevoked = new Session("case2a-pre-revoked", preRevokedCh, Stage.GATEWAY);
    preRevoked.account("AutoRevokeUser");
    preRevoked.revoke();
    try {
      ctx.startAutoAdvance(preRevoked);
      preRevokedCh.advanceTimeBy(2, TimeUnit.SECONDS);
      preRevokedCh.runScheduledPendingTasks();
      preRevokedCh.runPendingTasks();
      preRevokedCh.checkException();
      check(preRevokedCh.readOutbound() == null, "Case2a: pre-revoked session schedules no frame");
    } finally {
      preRevokedCh.finishAndReleaseAll();
    }

    EmbeddedChannel asyncCh = new EmbeddedChannel();
    Session asyncSession = new Session("case2a-async-revoke", asyncCh, Stage.GATEWAY);
    asyncSession.account("AutoRevokeUser");
    asyncSession.accountId(2002L);
    try {
      ctx.startAutoAdvance(asyncSession);
      asyncSession.revoke();
      asyncCh.advanceTimeBy(2, TimeUnit.SECONDS);
      asyncCh.runScheduledPendingTasks();
      asyncCh.runPendingTasks();
      asyncCh.checkException();
      check(asyncCh.readOutbound() == null,
          "Case2a: async revoke before expiry emits zero outbound frames");
    } finally {
      asyncCh.finishAndReleaseAll();
    }
  }

  private static void testCase2bAutoAdvanceNormalTerminalHandoff(GameContext ctx) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session("case2b-auto-normal", ch, Stage.GATEWAY);
    session.account("AutoNormalUser");
    session.accountId(2003L);
    try {
      ctx.startAutoAdvance(session);
      ch.advanceTimeBy(2, TimeUnit.SECONDS);
      ch.runScheduledPendingTasks();
      ch.runPendingTasks();
      ch.checkException();

      Packet allow = readNextServerPacket(ch, ctx.frameCodec(), null);
      check(allow.opcode() == 28780, "Case2b: auto-advance emits AllowSwitchChannel(28780)");
      check(ch.readOutbound() == null, "Case2b: auto-advance emits only 1 frame");
      check(session.switchChannelRequested(), "Case2b: switchChannelRequested set to true");
      check(session.isRevoked(), "Case2b: session revoked after auto-advance");
      check(!ch.isOpen(), "Case2b: channel closed after auto-advance");

      Session gameSession = new Session("case2b-game", null, Stage.GAME);
      check(ctx.loginFrames().claimSwitch(gameSession, extractSwitchClaimBody(allow.body())),
          "Case2b: auto-advance switch ticket is valid and claimable");

      ch.advanceTimeBy(2, TimeUnit.SECONDS);
      ch.runScheduledPendingTasks();
      ch.runPendingTasks();
      check(ch.readOutbound() == null, "Case2b: subsequent time advance emits no duplicate frame");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testCase2cAutoAdvanceDbBanSafeCatch(GameContext ctx, Database db)
      throws Exception {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session("case2c-auto-ban", ch, Stage.GATEWAY);
    session.account("AutoBanUser");
    session.accountId(2004L);
    try {
      ctx.startAutoAdvance(session);
      setAccountBanned(db, "AutoBanUser", true);
      ch.advanceTimeBy(2, TimeUnit.SECONDS);
      ch.runScheduledPendingTasks();
      ch.runPendingTasks();
      ch.checkException();

      check(ch.readOutbound() == null, "Case2c: DB-banned auto-advance emits zero outbound frames");
      check(session.isRevoked(), "Case2c: DB-banned auto-advance revokes session");
      check(!ch.isOpen(), "Case2c: DB-banned auto-advance closes channel");
      check(ctx.loginFrames().revokeSwitchTickets("AutoBanUser") == 0,
          "Case2c: DB-banned auto-advance leaves no valid ticket");
    } finally {
      setAccountBanned(db, "AutoBanUser", false);
      ch.finishAndReleaseAll();
    }
  }

  private static Session findGatewaySession(GameContext ctx, EmbeddedChannel ch) {
    for (Session session : ctx.sessions().byStage(Stage.GATEWAY)) {
      if (session.channel() == ch) {
        return session;
      }
    }
    throw new AssertionError("Gateway session not found for EmbeddedChannel");
  }

  private static void setAccountBanned(Database db, String login, boolean banned) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("UPDATE account SET banned=? WHERE LOWER(login)=LOWER(?)")) {
      ps.setInt(1, banned ? 1 : 0);
      ps.setString(2, login);
      ps.executeUpdate();
    }
  }

  private static byte[] encodeClientFrame(ICryptor clientEnc, int opcode, byte[] body) {
    byte[] raw = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    clientEnc.encodeInPlace(raw, 4, raw.length - 4);
    return raw;
  }

  private static Packet readNextServerPacket(
      EmbeddedChannel channel, FrameCodec codec, ICryptor clientDec) {
    ByteBuf out = channel.readOutbound();
    check(out != null, "expected outbound frame on EmbeddedChannel");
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
      check(decoded.frame() != null, "outbound frame must decode cleanly");
      return decoded.frame();
    } finally {
      out.release();
    }
  }

  private static byte[] extractSwitchClaimBody(byte[] allowBody) {
    PacketReader reader = new PacketReader(allowBody);
    reader.u32();
    String channelId = readWide(reader);
    String accountId = readWide(reader);
    String sessionKey = readWide(reader);
    PacketWriter writer = new PacketWriter();
    writeWide(writer, channelId);
    writeWide(writer, accountId);
    writeWide(writer, sessionKey);
    return writer.toByteArray();
  }

  private static String readWide(PacketReader reader) {
    int count = reader.u16();
    byte[] raw = reader.bytes(count * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void writeWide(PacketWriter writer, String text) {
    byte[] raw = text.getBytes(StandardCharsets.UTF_16LE);
    writer.u16(text.length() + 1);
    writer.bytes(raw);
    writer.u16(0);
  }
}
