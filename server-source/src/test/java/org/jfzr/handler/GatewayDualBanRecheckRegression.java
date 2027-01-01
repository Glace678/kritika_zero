// 【模块职责】对抗验证网关与切线路由双源封禁实时复检及账号级即时吊销机制。
// 【上游入口与下游输出】使用隔离临时 SQLite 库、EmbeddedChannel 与真实 GatewayHandler/GameHandler/LoginBusinessFrames 验证。
// 【线程模型与不变量】所有测试在隔离临时目录执行，绝不触碰真实存档，结束时清理全部通道与临时库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改双源封禁复检或账号吊销逻辑后须复跑本用例。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.game.GameContext;
import org.jfzr.launcher.LauncherAccounts;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.AccountRegistry;
import org.jfzr.session.LoginRateLimiter;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class GatewayDualBanRecheckRegression {
  private static int assertions;

  private GatewayDualBanRecheckRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("GatewayDualBanRecheckRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("gateway-dual-ban-recheck-");
    Path dbPath = dir.resolve("dual-ban.db");
    ServerConfig config =
        new ServerConfig(
            "127.0.0.1", 23333, 23332, 23331, dbPath.toString(), dir.toString(),
            ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
            false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", SoloBalance.VANILLA);
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedDatabase(db);
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, db);

      testScenarioAFairPlayBlocksPreBanSwitchTicket(ctx, db);
      testScenarioBDbBanBlocksLiveGatewayConnection(ctx, db);
      testScenarioCAllowSwitchAndSessionGatewayRouterGuards(ctx, db);
      testScenarioDAccountLevelRevocationApis();
      testNormalUnbannedLoginAndSwitchFlow(ctx);
      testSwitchChannelRevokesAndBlocksReissue(ctx);
      testAutoAdvanceRevokesAndSkipsRevokedSession(db, dir);
      testGatewaySingleSessionEvictsPreviousGateway(ctx);
      testCrossStageLogoffTakeoverAndLauncherLogoutRevokeGateway(ctx, dir);
      System.out.println("GATEWAY_DUAL_BAN_RECHECK_REGRESSION PASS assertions=" + assertions);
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
          "CREATE TABLE IF NOT EXISTS account_login_profile("
              + "account_id INTEGER PRIMARY KEY, premium_slots INTEGER NOT NULL DEFAULT 0,"
              + " kirenos_spent_fatigue INTEGER NOT NULL DEFAULT 0,"
              + " is_returnee INTEGER NOT NULL DEFAULT 0, return_expiration TEXT,"
              + " returnee_grade INTEGER NOT NULL DEFAULT 0,"
              + " yesterday_fatigue_used INTEGER NOT NULL DEFAULT 0,"
              + " return_attend_count INTEGER NOT NULL DEFAULT 0,"
              + " returnee_fatigue_seed_grade INTEGER NOT NULL DEFAULT 0,"
              + " leave_days INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_item_package_fever("
              + "account_id INTEGER NOT NULL, package_id INTEGER NOT NULL,"
              + " point INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,package_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_protocol_option("
              + "account_id INTEGER PRIMARY KEY REFERENCES account(id),"
              + " json_value TEXT NOT NULL, input_command_reset INTEGER NOT NULL DEFAULT 0,"
              + " source TEXT NOT NULL, updated_at TEXT NOT NULL DEFAULT (datetime('now')))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_secondary_password_state("
              + "account_id INTEGER PRIMARY KEY, is_configured INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS input_command_default("
              + "ordinal INTEGER PRIMARY KEY, active_state TEXT, key_name TEXT,"
              + " command_name TEXT, key_state TEXT, with_key TEXT, enabled INTEGER DEFAULT 1)");
      st.execute(
          "INSERT OR IGNORE INTO input_command_default VALUES(1,'ALL','W','MOVE_UP','DOWN','',1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ChannelProperty("
              + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT, LevelRanges TEXT,"
              + " RegionIds TEXT, XpFactor TEXT, SwitchingVillageId TEXT, EnterLevel TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO ChannelProperty(Id,LevelRanges,RegionIds,XpFactor,SwitchingVillageId,EnterLevel)"
              + " VALUES('prop','(1,70)','','1.0','','1')");
      st.execute(
          "INSERT OR IGNORE INTO login_channel VALUES("
              + "1,'local-game','LocalGame',1,1000,0,0,'prop',100,800)");
      st.execute(
          "INSERT OR IGNORE INTO login_protocol_config(key,value,evidence) VALUES"
              + "('default.channel.id','local-game','test'),"
              + "('world.id','local-world','test'),"
              + "('payments.url','','test'),"
              + "('portal.id','','test'),"
              + "('gateway.channel.id','local-login','test'),"
              + "('period.event.elapsed.day','0','test')");
      try (PreparedStatement ins =
          conn.prepareStatement(
              "INSERT INTO account(id,login,password_hash,publisher,banned,cash_point)"
                  + " VALUES(?,?,?,'tencent',0,100)")) {
        insertAccount(ins, 1001L, "AlicePlayer01", pwHash);
        insertAccount(ins, 1002L, "DbBanGateway01", pwHash);
        insertAccount(ins, 1003L, "RouterBan01", pwHash);
        insertAccount(ins, 1004L, "NormalPlayer01", pwHash);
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

  private static void testScenarioAFairPlayBlocksPreBanSwitchTicket(GameContext ctx, Database db)
      throws Exception {
    Session gwSession = new Session("probe-3a-gw", null, Stage.GATEWAY);
    gwSession.account("AlicePlayer01");
    byte[] claimBody = extractSwitchClaimBody(ctx.loginFrames().allowSwitchChannel(gwSession).body());

    long banId;
    try (Connection conn = db.open()) {
      banId = FairPlayBanStore.ban(conn, "ACCOUNT", "AlicePlayer01", 3600, "test", "gm");
    }
    try {
      Session gameSession = new Session("probe-3a-game", null, Stage.GAME);
      boolean claimed = ctx.loginFrames().claimSwitch(gameSession, claimBody);
      check(!claimed, "Scenario A: FairPlay ban rejects pre-ban switch ticket in claimSwitch");
      check(gameSession.account().isEmpty(), "Scenario A: gameSession.account remains empty");
      check(gameSession.accountId() == -1L, "Scenario A: gameSession.accountId remains -1");
      check(gameSession.isRevoked(), "Scenario A: gameSession is marked revoked");
    } finally {
      try (Connection conn = db.open()) {
        FairPlayBanStore.unban(conn, banId, "test_cleanup");
      }
    }
  }

  private static void testScenarioBDbBanBlocksLiveGatewayConnection(GameContext ctx, Database db)
      throws Exception {
    GatewayHandler gateway = newSyncGatewayHandler(ctx);
    int[] opcodes = {32119, 63239, 4761, 2151, 33002, 63849};
    for (int opcode : opcodes) {
      setAccountBanned(db, "DbBanGateway01", false);
      EmbeddedChannel ch = new EmbeddedChannel();
      Session gw = new Session("probe-3b-gw-" + opcode, ch, Stage.GATEWAY);
      ctx.sessions().add(gw);
      try {
        logonSync(gateway, gw, ch, "DbBanGateway01", "StrongPass#2026");
        check(!gw.isRevoked() && ch.isOpen(), "Scenario B: logon succeeds before ban op=" + opcode);
        drainOutbound(ch);

        byte[] ticketBody = extractSwitchClaimBody(ctx.loginFrames().allowSwitchChannel(gw).body());
        setAccountBanned(db, "DbBanGateway01", true);

        gateway.onPacket(gw, new Packet(opcode, new byte[0]));
        check(drainOutbound(ch) == 0, "Scenario B: no business reply emitted after DB ban op=" + opcode);
        check(gw.isRevoked(), "Scenario B: gateway session revoked after DB ban op=" + opcode);
        check(!ch.isOpen(), "Scenario B: gateway channel closed after DB ban op=" + opcode);

        Session lateGame = new Session("probe-3b-late-" + opcode, null, Stage.GAME);
        check(!ctx.loginFrames().claimSwitch(lateGame, ticketBody),
            "Scenario B: pre-existing switch ticket invalidated on gateway ban op=" + opcode);
      } finally {
        ctx.sessions().remove(gw);
        ch.finishAndReleaseAll();
        setAccountBanned(db, "DbBanGateway01", false);
      }
    }
  }

  private static void testScenarioCAllowSwitchAndSessionGatewayRouterGuards(
      GameContext ctx, Database db) throws Exception {
    setAccountBanned(db, "RouterBan01", true);
    try {
      Session gwBanned = new Session("sc-c-gw-db", null, Stage.GATEWAY);
      gwBanned.account("RouterBan01");
      boolean threw = false;
      try {
        ctx.loginFrames().allowSwitchChannel(gwBanned);
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      check(threw, "Scenario C: allowSwitchChannel throws on account.banned=1");
      check(gwBanned.isRevoked(), "Scenario C: allowSwitchChannel revokes DB-banned session");
      check(ctx.loginFrames().revokeSwitchTickets("RouterBan01") == 0,
          "Scenario C: allowSwitchChannel writes no ticket on DB ban");
    } finally {
      setAccountBanned(db, "RouterBan01", false);
    }

    long banId;
    try (Connection conn = db.open()) {
      banId = FairPlayBanStore.ban(conn, "ACCOUNT", "RouterBan01", 3600, "fp_router", "gm");
    }
    try {
      Session gwFp = new Session("sc-c-gw-fp", null, Stage.GATEWAY);
      gwFp.account("RouterBan01");
      boolean threw = false;
      try {
        ctx.loginFrames().allowSwitchChannel(gwFp);
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      check(threw, "Scenario C: allowSwitchChannel throws on FairPlay ban");
      check(gwFp.isRevoked(), "Scenario C: allowSwitchChannel revokes FairPlay-banned session");
      check(ctx.loginFrames().revokeSwitchTickets("RouterBan01") == 0,
          "Scenario C: allowSwitchChannel writes no ticket on FairPlay ban");

      GameHandler gameHandler = new GameHandler(ctx);
      verifyRouterRejectsBanned(ctx, gameHandler, "RouterBan01", "onListPlayers",
          (g, s) -> SessionGatewayRouter.onListPlayers(g, s, new Packet(OpcodeCatalog.OP_LIST_PLAYERS, new byte[0])));
      verifyRouterRejectsBanned(ctx, gameHandler, "RouterBan01", "onSwitchChannel",
          (g, s) -> SessionGatewayRouter.onSwitchChannel(g, s, new Packet(OpcodeCatalog.OP_SWITCH_CHANNEL, new byte[0])));
      verifyRouterRejectsBanned(ctx, gameHandler, "RouterBan01", "onSecondPassword",
          (g, s) -> SessionGatewayRouter.onSecondPassword(g, s, new Packet(OpcodeCatalog.OP_SECOND_PASSWORD, new byte[0])));
      verifyRouterRejectsBanned(ctx, gameHandler, "RouterBan01", "onRequestServerTime",
          (g, s) -> SessionGatewayRouter.onRequestServerTime(g, s, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0])));
      verifyRouterRejectsBanned(ctx, gameHandler, "RouterBan01", "requestChannel",
          (g, s) -> SessionGatewayRouter.requestChannel(g, s, new Packet(OpcodeCatalog.OP_REQUEST_SWITCH_CHANNEL, new byte[0])));
    } finally {
      try (Connection conn = db.open()) {
        FairPlayBanStore.unban(conn, banId, "test_cleanup");
      }
    }
  }

  @FunctionalInterface
  private interface RouterCall {
    void invoke(GameHandler game, Session session) throws Exception;
  }

  private static void verifyRouterRejectsBanned(
      GameContext ctx, GameHandler game, String account, String name, RouterCall call)
      throws Exception {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session("sc-c-" + name, ch, Stage.GAME);
    session.account(account);
    session.accountId(1003L);
    ctx.sessions().add(session);
    try {
      call.invoke(game, session);
      check(drainOutbound(ch) == 0, "Scenario C: " + name + " emits no frames when banned");
      check(session.isRevoked(), "Scenario C: " + name + " revokes banned session");
      check(!ch.isOpen(), "Scenario C: " + name + " closes channel when banned");
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testScenarioDAccountLevelRevocationApis() {
    AccountRegistry registry = new AccountRegistry(Duration.ofMinutes(2), 64, System::nanoTime);
    String tokenA = registry.issue("CH_01", "AlicePlayer01");
    String tokenOther = registry.issue("CH_01", "OtherPlayer");
    int revokedTickets = registry.revokeAccount("aliceplayer01");
    check(revokedTickets >= 1, "Scenario D: revokeAccount returns >= 1 for case-insensitive match");
    check(!registry.claim("CH_01", "AlicePlayer01", tokenA),
        "Scenario D: revoked ticket cannot be claimed");
    check(registry.claim("CH_01", "OtherPlayer", tokenOther),
        "Scenario D: unrelated account ticket remains claimable");

    SessionManager manager = new SessionManager();
    EmbeddedChannel chGw = new EmbeddedChannel();
    EmbeddedChannel chGame = new EmbeddedChannel();
    EmbeddedChannel chOther = new EmbeddedChannel();
    try {
      Session sGw = new Session("sc-d-gw", chGw, Stage.GATEWAY);
      sGw.account("AlicePlayer01");
      Session sGame = new Session("sc-d-game", chGame, Stage.GAME);
      sGame.account("aliceplayer01");
      Session sOther = new Session("sc-d-other", chOther, Stage.GAME);
      sOther.account("OtherPlayer");
      manager.add(sGw);
      manager.add(sGame);
      manager.add(sOther);
      manager.claimAccountOwnership(sGame);
      manager.claimAccountOwnership(sOther);

      int revokedCount = manager.revokeAccountSessions("ALICEPLAYER01");
      check(revokedCount == 2, "Scenario D: revokeAccountSessions revokes both gateway and game sessions");
      check(sGw.isRevoked() && !chGw.isOpen(), "Scenario D: gateway session revoked and closed");
      check(sGame.isRevoked() && !chGame.isOpen(), "Scenario D: game session revoked and closed");
      check(manager.activeAccountOwner("AlicePlayer01") == null,
          "Scenario D: activeGameByAccount cleared for AlicePlayer01");
      check(!manager.isActiveAccountOwner(sGame), "Scenario D: game session no longer active owner");
      check(!sOther.isRevoked() && chOther.isOpen() && manager.isActiveAccountOwner(sOther),
          "Scenario D: unrelated account session remains unaffected");
    } finally {
      chGw.finishAndReleaseAll();
      chGame.finishAndReleaseAll();
      chOther.finishAndReleaseAll();
    }
  }

  private static void testNormalUnbannedLoginAndSwitchFlow(GameContext ctx) {
    GatewayHandler gateway = newSyncGatewayHandler(ctx);
    GameHandler game = new GameHandler(ctx);
    EmbeddedChannel gwCh = new EmbeddedChannel();
    EmbeddedChannel gameCh = new EmbeddedChannel();
    Session gwSession = new Session("normal-gw", gwCh, Stage.GATEWAY);
    Session gameSession = new Session("normal-game", gameCh, Stage.GAME);
    ctx.sessions().add(gwSession);
    ctx.sessions().add(gameSession);
    try {
      logonSync(gateway, gwSession, gwCh, "NormalPlayer01", "StrongPass#2026");
      check(!gwSession.isRevoked() && gwCh.isOpen(), "Normal flow: logon succeeds");
      drainOutbound(gwCh);

      gateway.onPacket(gwSession, new Packet(63239, new byte[0]));
      check(drainOutbound(gwCh) > 0 && !gwSession.isRevoked(), "Normal flow: channel list succeeds");

      Packet allowPacket = ctx.loginFrames().allowSwitchChannel(gwSession);
      byte[] claimBody = extractSwitchClaimBody(allowPacket.body());
      game.onPacket(gameSession, new Packet(OpcodeCatalog.OP_SWITCH_CHANNEL, claimBody));
      check(!gameSession.isRevoked() && gameCh.isOpen(), "Normal flow: switch channel succeeds");
      check("NormalPlayer01".equals(gameSession.account()), "Normal flow: game session bound");
      drainOutbound(gameCh);

      game.onPacket(gameSession, new Packet(OpcodeCatalog.OP_LIST_PLAYERS, new byte[0]));
      check(drainOutbound(gameCh) > 0 && !gameSession.isRevoked(), "Normal flow: list players succeeds");

      game.onPacket(gameSession, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]));
      check(drainOutbound(gameCh) > 0 && !gameSession.isRevoked(), "Normal flow: server time succeeds");
    } finally {
      ctx.sessions().remove(gwSession);
      ctx.sessions().remove(gameSession);
      game.onDisconnect(gameSession);
      gwCh.finishAndReleaseAll();
      gameCh.finishAndReleaseAll();
    }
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

  private static Packet buildLogonPacket(String account, String loginKey) {
    PacketWriter w = new PacketWriter();
    byte[] accBytes = account.getBytes(StandardCharsets.UTF_16LE);
    w.u16(account.length() + 1);
    w.bytes(accBytes);
    w.u16(0);
    w.u16(1);
    w.u16(0);
    byte[] keyBytes = loginKey.getBytes(StandardCharsets.ISO_8859_1);
    w.u16(keyBytes.length + 1);
    w.bytes(keyBytes);
    w.u8(0);
    w.u8(0);
    w.u8(0);
    w.u16(4);
    w.bytes("sig".getBytes(StandardCharsets.ISO_8859_1));
    w.u8(0);
    return new Packet(28971, w.toByteArray());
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

  private static void testSwitchChannelRevokesAndBlocksReissue(GameContext ctx) throws Exception {
    GatewayHandler gateway = newSyncGatewayHandler(ctx);
    GameHandler game = new GameHandler(ctx);
    EmbeddedChannel gwCh = new EmbeddedChannel();
    EmbeddedChannel gameCh = new EmbeddedChannel();
    Session gwSession = new Session("sw-revoke-gw", gwCh, Stage.GATEWAY);
    Session gameSession = new Session("sw-revoke-game", gameCh, Stage.GAME);
    ctx.sessions().add(gwSession);
    ctx.sessions().add(gameSession);
    try {
      logonSync(gateway, gwSession, gwCh, "NormalPlayer01", "StrongPass#2026");
      check(!gwSession.isRevoked() && gwCh.isOpen(), "Switch revoke: gateway logon succeeds");
      drainOutbound(gwCh);

      gateway.onPacket(gwSession, new Packet(4761, new byte[0]));
      Packet allowReply = readFirstOutboundPacket(gwCh, ctx.frameCodec());
      check(allowReply != null && allowReply.opcode() == 28780, "Switch revoke: 28780 flushed before close");
      check(gwSession.switchChannelRequested(), "Switch revoke: switchChannelRequested set");
      check(gwSession.isRevoked(), "Switch revoke: gateway session marked revoked after 28780");
      check(!gwCh.isOpen(), "Switch revoke: gateway channel closed after 28780");
      check(ctx.sessions().get(gwSession.id()) == null, "Switch revoke: removed from SessionManager");

      // Normal client can still claim the issued 28780 ticket on the game server.
      byte[] claimBody = extractSwitchClaimBody(allowReply.body());
      game.onPacket(gameSession, new Packet(OpcodeCatalog.OP_SWITCH_CHANNEL, claimBody));
      check(!gameSession.isRevoked() && gameCh.isOpen(), "Switch revoke: normal game switch succeeds");
      drainOutbound(gameCh);

      // Replaying 4761, 32119, or 63849 on the closed/revoked gateway session must be rejected with no ticket.
      gateway.onPacket(gwSession, new Packet(4761, new byte[0]));
      check(drainOutbound(gwCh) == 0, "Switch revoke: second 4761 emits no packet");
      check(
          ctx.loginFrames().revokeSwitchTickets("NormalPlayer01") == 0,
          "Switch revoke: second 4761 issues no new ticket in AccountRegistry");
      gateway.onPacket(gwSession, new Packet(32119, new byte[0]));
      gateway.onPacket(gwSession, new Packet(63849, new byte[0]));
      check(drainOutbound(gwCh) == 0, "Switch revoke: 32119/63849 blocked after switch");
    } finally {
      ctx.sessions().remove(gwSession);
      ctx.sessions().remove(gameSession);
      game.onDisconnect(gameSession);
      gwCh.finishAndReleaseAll();
      gameCh.finishAndReleaseAll();
      gateway.close();
    }
  }

  private static void testAutoAdvanceRevokesAndSkipsRevokedSession(Database db, Path dir)
      throws Exception {
    ServerConfig autoCfg =
        new ServerConfig(
            "127.0.0.1", 23333, 23332, 23331, dir.resolve("dual-ban.db").toString(), dir.toString(),
            ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
            false, 65389, false, false, "13", true, 1, 8, 30, 15, false, "", SoloBalance.VANILLA);
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    GameContext autoCtx = ctor.newInstance(autoCfg, db);
    EmbeddedChannel activeCh = new EmbeddedChannel();
    EmbeddedChannel revokedCh = new EmbeddedChannel();
    Session activeGw = new Session("auto-adv-active", activeCh, Stage.GATEWAY);
    Session revokedGw = new Session("auto-adv-revoked", revokedCh, Stage.GATEWAY);
    try {
      activeGw.account("NormalPlayer01");
      activeGw.accountId(1004L);
      autoCtx.sessions().add(activeGw);
      autoCtx.startAutoAdvance(activeGw);
      activeCh.advanceTimeBy(2, TimeUnit.SECONDS);
      activeCh.runScheduledPendingTasks();
      Packet allowReply = readFirstOutboundPacket(activeCh, autoCtx.frameCodec());
      check(allowReply != null && allowReply.opcode() == 28780, "AutoAdvance: flushes 28780");
      check(activeGw.switchChannelRequested(), "AutoAdvance: sets switchChannelRequested");
      check(activeGw.isRevoked() && !activeCh.isOpen(), "AutoAdvance: revokes and closes gateway");
      check(
          autoCtx.loginFrames().revokeSwitchTickets("NormalPlayer01") == 1,
          "AutoAdvance: exactly one ticket issued");

      revokedGw.account("NormalPlayer01");
      revokedGw.accountId(1004L);
      autoCtx.sessions().add(revokedGw);
      autoCtx.startAutoAdvance(revokedGw);
      revokedGw.revoke();
      revokedCh.advanceTimeBy(2, TimeUnit.SECONDS);
      revokedCh.runScheduledPendingTasks();
      check(drainOutbound(revokedCh) == 0, "AutoAdvance: skips revoked session");
      check(
          autoCtx.loginFrames().revokeSwitchTickets("NormalPlayer01") == 0,
          "AutoAdvance: revoked session issues no ticket");
    } finally {
      autoCtx.sessions().remove(activeGw);
      autoCtx.sessions().remove(revokedGw);
      activeCh.finishAndReleaseAll();
      revokedCh.finishAndReleaseAll();
    }
  }

  private static void testGatewaySingleSessionEvictsPreviousGateway(GameContext ctx) {
    GatewayHandler gateway = newSyncGatewayHandler(ctx);
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    Session gw1 = new Session("single-gw-1", ch1, Stage.GATEWAY);
    Session gw2 = new Session("single-gw-2", ch2, Stage.GATEWAY);
    ctx.sessions().add(gw1);
    ctx.sessions().add(gw2);
    try {
      logonSync(gateway, gw1, ch1, "NormalPlayer01", "StrongPass#2026");
      check(!gw1.isRevoked() && ch1.isOpen(), "Single gateway: first logon active");
      drainOutbound(ch1);

      logonSync(gateway, gw2, ch2, "normalplayer01", "StrongPass#2026");
      check(!gw2.isRevoked() && ch2.isOpen(), "Single gateway: second logon active");
      check(gw1.isRevoked() && !ch1.isOpen(), "Single gateway: first gateway revoked and closed");
      drainOutbound(ch2);

      gateway.onPacket(gw1, new Packet(32119, new byte[0]));
      gateway.onPacket(gw1, new Packet(63849, new byte[0]));
      gateway.onPacket(gw1, new Packet(4761, new byte[0]));
      check(drainOutbound(ch1) == 0, "Single gateway: evicted gateway cannot access 32119/63849/4761");
    } finally {
      ctx.sessions().remove(gw1);
      ctx.sessions().remove(gw2);
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
      gateway.close();
    }
  }

  private static void testCrossStageLogoffTakeoverAndLauncherLogoutRevokeGateway(
      GameContext ctx, Path dir) throws Exception {
    GatewayHandler gateway = newSyncGatewayHandler(ctx);
    GameHandler game = new GameHandler(ctx);

    // 1) OP_LOG_OFF revokes lingering Stage.GATEWAY session and blocks 32119/63849/4761.
    EmbeddedChannel gwLogoffCh = new EmbeddedChannel();
    EmbeddedChannel gameLogoffCh = new EmbeddedChannel();
    Session gwLogoff = new Session("xstage-logoff-gw", gwLogoffCh, Stage.GATEWAY);
    Session gameLogoff = new Session("xstage-logoff-game", gameLogoffCh, Stage.GAME);
    ctx.sessions().add(gwLogoff);
    ctx.sessions().add(gameLogoff);
    try {
      logonSync(gateway, gwLogoff, gwLogoffCh, "NormalPlayer01", "StrongPass#2026");
      drainOutbound(gwLogoffCh);
      byte[] claim = extractSwitchClaimBody(ctx.loginFrames().allowSwitchChannel(gwLogoff).body());
      game.onPacket(gameLogoff, new Packet(OpcodeCatalog.OP_SWITCH_CHANNEL, claim));
      drainOutbound(gameLogoffCh);

      // Re-attach a live gateway session while game session is active, then OP_LOG_OFF.
      EmbeddedChannel gwLiveCh = new EmbeddedChannel();
      Session gwLive = new Session("xstage-logoff-gw2", gwLiveCh, Stage.GATEWAY);
      ctx.sessions().add(gwLive);
      try {
        logonSync(gateway, gwLive, gwLiveCh, "NormalPlayer01", "StrongPass#2026");
        check(!gwLive.isRevoked() && gwLiveCh.isOpen(), "Cross-stage logoff: gateway active");
        drainOutbound(gwLiveCh);

        game.onPacket(gameLogoff, new Packet(OpcodeCatalog.OP_LOGOFF, new byte[0]));
        check(gwLive.isRevoked() && !gwLiveCh.isOpen(), "Cross-stage logoff: gateway revoked & closed");
        gateway.onPacket(gwLive, new Packet(32119, new byte[0]));
        gateway.onPacket(gwLive, new Packet(63849, new byte[0]));
        gateway.onPacket(gwLive, new Packet(4761, new byte[0]));
        check(drainOutbound(gwLiveCh) == 0, "Cross-stage logoff: gateway 32119/63849/4761 blocked");
      } finally {
        ctx.sessions().remove(gwLive);
        gwLiveCh.finishAndReleaseAll();
      }
    } finally {
      ctx.sessions().remove(gwLogoff);
      ctx.sessions().remove(gameLogoff);
      game.onDisconnect(gameLogoff);
      gwLogoffCh.finishAndReleaseAll();
      gameLogoffCh.finishAndReleaseAll();
    }

    // 2) Game takeover revokes lingering Stage.GATEWAY sessions.
    EmbeddedChannel gwTakeoverCh = new EmbeddedChannel();
    EmbeddedChannel gameACh = new EmbeddedChannel();
    EmbeddedChannel gameBCh = new EmbeddedChannel();
    Session gwTakeover = new Session("xstage-takeover-gw", gwTakeoverCh, Stage.GATEWAY);
    Session gameA = new Session("xstage-takeover-a", gameACh, Stage.GAME);
    Session gameB = new Session("xstage-takeover-b", gameBCh, Stage.GAME);
    ctx.sessions().add(gwTakeover);
    ctx.sessions().add(gameA);
    ctx.sessions().add(gameB);
    try {
      Session helperGw = new Session("xstage-helper-a", null, Stage.GATEWAY);
      helperGw.account("NormalPlayer01");
      byte[] claimA = extractSwitchClaimBody(ctx.loginFrames().allowSwitchChannel(helperGw).body());
      game.onPacket(gameA, new Packet(OpcodeCatalog.OP_SWITCH_CHANNEL, claimA));
      drainOutbound(gameACh);

      logonSync(gateway, gwTakeover, gwTakeoverCh, "NormalPlayer01", "StrongPass#2026");
      check(!gwTakeover.isRevoked() && gwTakeoverCh.isOpen(), "Cross-stage takeover: gateway active");
      drainOutbound(gwTakeoverCh);

      byte[] claimB = extractSwitchClaimBody(ctx.loginFrames().allowSwitchChannel(helperGw).body());
      game.onPacket(gameB, new Packet(OpcodeCatalog.OP_SWITCH_CHANNEL, claimB));
      check(gameA.isRevoked() && !gameACh.isOpen(), "Cross-stage takeover: old game session revoked");
      check(gwTakeover.isRevoked() && !gwTakeoverCh.isOpen(), "Cross-stage takeover: gateway revoked & closed");
      check(!gameB.isRevoked() && gameBCh.isOpen(), "Cross-stage takeover: new game session active");
      gateway.onPacket(gwTakeover, new Packet(32119, new byte[0]));
      gateway.onPacket(gwTakeover, new Packet(63849, new byte[0]));
      check(drainOutbound(gwTakeoverCh) == 0, "Cross-stage takeover: gateway 32119/63849 blocked");
    } finally {
      ctx.sessions().remove(gwTakeover);
      ctx.sessions().remove(gameA);
      ctx.sessions().remove(gameB);
      game.onDisconnect(gameB);
      gwTakeoverCh.finishAndReleaseAll();
      gameACh.finishAndReleaseAll();
      gameBCh.finishAndReleaseAll();
    }

    // 3) LauncherApi /api/logout revokes all Stage.GATEWAY and Stage.GAME sessions.
    String launcherAccount = "LauncherLogout01";
    new LauncherAccounts(ctx.database()).register(launcherAccount, "StrongPass1!");
    Path keyFile = dir.resolve("launcher-logout.key");
    String controlSecret = "test-launcher-logout-key-0123456789abcdef0123456789";
    Files.writeString(keyFile, controlSecret, StandardCharsets.UTF_8);
    int port;
    try (ServerSocket socket = new ServerSocket(0)) {
      port = socket.getLocalPort();
    }
    String prevKey = System.getProperty("jfzr.launcher.key");
    String prevPort = System.getProperty("jfzr.launcher.port");
    System.setProperty("jfzr.launcher.key", keyFile.toString());
    System.setProperty("jfzr.launcher.port", Integer.toString(port));
    EmbeddedChannel gwLauncherCh = new EmbeddedChannel();
    EmbeddedChannel gameLauncherCh = new EmbeddedChannel();
    Session gwLauncher = new Session("xstage-launcher-gw", gwLauncherCh, Stage.GATEWAY);
    Session gameLauncher = new Session("xstage-launcher-game", gameLauncherCh, Stage.GAME);
    ctx.sessions().add(gwLauncher);
    ctx.sessions().add(gameLauncher);
    try (LauncherApi ignored = new LauncherApi(ctx)) {
      HttpClient client = HttpClient.newHttpClient();
      HttpRequest loginReq =
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/login"))
              .header("X-JFZR-Control", controlSecret)
              .header("Content-Type", "application/x-www-form-urlencoded")
              .POST(
                  HttpRequest.BodyPublishers.ofString(
                      "account=" + launcherAccount + "&password=StrongPass1!"))
              .build();
      HttpResponse<String> loginRes = client.send(loginReq, HttpResponse.BodyHandlers.ofString());
      check(
          loginRes.statusCode() == 200,
          "Launcher logout: /api/login returns 200 (got " + loginRes.statusCode() + ")");
      String sessionToken = extractJsonString(loginRes.body(), "session");
      check(!sessionToken.isEmpty(), "Launcher logout: session token issued");

      gwLauncher.account(launcherAccount);
      byte[] claim = extractSwitchClaimBody(ctx.loginFrames().allowSwitchChannel(gwLauncher).body());
      game.onPacket(gameLauncher, new Packet(OpcodeCatalog.OP_SWITCH_CHANNEL, claim));
      drainOutbound(gameLauncherCh);

      // Re-add an active gateway session to verify /api/logout cleans both gateway and game sessions.
      EmbeddedChannel gwLauncher2Ch = new EmbeddedChannel();
      Session gwLauncher2 = new Session("xstage-launcher-gw2", gwLauncher2Ch, Stage.GATEWAY);
      gwLauncher2.account(launcherAccount);
      ctx.sessions().add(gwLauncher2);
      try {
        HttpRequest logoutReq =
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/logout"))
                .header("X-JFZR-Control", controlSecret)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("session=" + sessionToken))
                .build();
        HttpResponse<String> logoutRes = client.send(logoutReq, HttpResponse.BodyHandlers.ofString());
        check(logoutRes.statusCode() == 200, "Launcher logout: /api/logout returns 200");
        check(gwLauncher2.isRevoked() && !gwLauncher2Ch.isOpen(),
            "Launcher logout: active gateway session revoked and closed");
        check(gameLauncher.isRevoked() && !gameLauncherCh.isOpen(),
            "Launcher logout: active game session revoked and closed");
        gateway.onPacket(gwLauncher2, new Packet(32119, new byte[0]));
        gateway.onPacket(gwLauncher2, new Packet(63849, new byte[0]));
        gateway.onPacket(gwLauncher2, new Packet(4761, new byte[0]));
        check(drainOutbound(gwLauncher2Ch) == 0, "Launcher logout: gateway 32119/63849/4761 blocked");
      } finally {
        ctx.sessions().remove(gwLauncher2);
        gwLauncher2Ch.finishAndReleaseAll();
      }
    } finally {
      if (prevKey == null) {
        System.clearProperty("jfzr.launcher.key");
      } else {
        System.setProperty("jfzr.launcher.key", prevKey);
      }
      if (prevPort == null) {
        System.clearProperty("jfzr.launcher.port");
      } else {
        System.setProperty("jfzr.launcher.port", prevPort);
      }
      Files.deleteIfExists(keyFile);
      ctx.sessions().remove(gwLauncher);
      ctx.sessions().remove(gameLauncher);
      game.onDisconnect(gameLauncher);
      gwLauncherCh.finishAndReleaseAll();
      gameLauncherCh.finishAndReleaseAll();
      gateway.close();
    }
  }

  private static Packet readFirstOutboundPacket(EmbeddedChannel ch, FrameCodec codec) {
    ch.runPendingTasks();
    Object msg = ch.readOutbound();
    if (!(msg instanceof ByteBuf buf)) {
      return null;
    }
    try {
      byte[] raw = new byte[buf.readableBytes()];
      buf.readBytes(raw);
      Packet inner = FrameCodec.unwrapContainer(raw);
      if (inner != null) {
        return inner;
      }
      FrameCodec.Decoded decoded = codec.tryDecode(raw, raw.length);
      return decoded.frame();
    } finally {
      buf.release();
    }
  }

  private static String extractJsonString(String json, String key) {
    String prefix = "\"" + key + "\":\"";
    int start = json.indexOf(prefix);
    if (start < 0) {
      return "";
    }
    int from = start + prefix.length();
    int end = json.indexOf('"', from);
    return end > from ? json.substring(from, end) : "";
  }

  private static GatewayHandler newSyncGatewayHandler(GameContext ctx) {
    ExecutorService direct =
        new AbstractExecutorService() {
          private volatile boolean shutdown;

          @Override
          public void shutdown() {
            shutdown = true;
          }

          @Override
          public List<Runnable> shutdownNow() {
            shutdown = true;
            return List.of();
          }

          @Override
          public boolean isShutdown() {
            return shutdown;
          }

          @Override
          public boolean isTerminated() {
            return shutdown;
          }

          @Override
          public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
          }

          @Override
          public void execute(Runnable command) {
            command.run();
          }
        };
    return new GatewayHandler(ctx, direct, new LoginRateLimiter());
  }

  private static void logonSync(
      GatewayHandler gateway, Session session, EmbeddedChannel ch, String account, String pass) {
    gateway.onPacket(session, buildLogonPacket(account, pass));
    ch.runPendingTasks();
  }

  private static int drainOutbound(EmbeddedChannel ch) {
    int count = 0;
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
      count++;
    }
    return count;
  }
}
