// 【模块职责】对抗验证网关与切线路由双源封禁实时复检及账号级即时吊销机制。
// 【上游入口与下游输出】使用隔离临时 SQLite 库、EmbeddedChannel 与真实 GatewayHandler/GameHandler/LoginBusinessFrames 验证。
// 【线程模型与不变量】所有测试在隔离临时目录执行，绝不触碰真实存档，结束时清理全部通道与临时库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改双源封禁复检或账号吊销逻辑后须复跑本用例。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.AccountRegistry;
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
      testScenarioENumericAccountIdBanGuards(ctx, db);
      testNormalUnbannedLoginAndSwitchFlow(ctx);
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
    GatewayHandler gateway = new GatewayHandler(ctx);
    int[] opcodes = {32119, 63239, 4761, 2151, 33002, 63849};
    for (int opcode : opcodes) {
      setAccountBanned(db, "DbBanGateway01", false);
      EmbeddedChannel ch = new EmbeddedChannel();
      Session gw = new Session("probe-3b-gw-" + opcode, ch, Stage.GATEWAY);
      ctx.sessions().add(gw);
      try {
        gateway.onPacket(gw, buildLogonPacket("DbBanGateway01", "StrongPass#2026"));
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

  private static void testScenarioENumericAccountIdBanGuards(GameContext ctx, Database db)
      throws Exception {
    Session gwBefore = new Session("sc-e-gw-before", null, Stage.GATEWAY);
    gwBefore.account("AlicePlayer01");
    gwBefore.accountId(1001L);
    byte[] claimBody =
        extractSwitchClaimBody(ctx.loginFrames().allowSwitchChannel(gwBefore).body());

    long numericBanId = 0L;
    long zeroBanId = 0L;
    EmbeddedChannel gwKickCh = new EmbeddedChannel();
    EmbeddedChannel gameKickCh = new EmbeddedChannel();
    EmbeddedChannel unboundCh = new EmbeddedChannel();
    try {
      try (Connection conn = db.open()) {
        numericBanId = FairPlayBanStore.ban(conn, "ACCOUNT", "1001", 3600L, "numeric_id", "gm");
        zeroBanId = FairPlayBanStore.ban(conn, "ACCOUNT", "0", 3600L, "zero_guard", "gm");
      }
      check(
          ctx.loginFrames().resolveActiveAccount(gwBefore) == null,
          "Scenario E: resolveActiveAccount 拦截数字 accountId 封禁并返回 null");

      Session gameClaim = new Session("sc-e-game-claim", null, Stage.GAME);
      boolean claimed = ctx.loginFrames().claimSwitch(gameClaim, claimBody);
      check(!claimed, "Scenario E: claimSwitch 拦截数字 accountId 封禁并返回 false");
      check(gameClaim.isRevoked(), "Scenario E: claimSwitch 拒绝后吊销会话");

      SessionManager sm = new SessionManager();
      Session gwOnline = new Session("sc-e-gw-online", gwKickCh, Stage.GATEWAY);
      gwOnline.account("AlicePlayer01");
      gwOnline.accountId(1001L);
      Session gameOnline = new Session("sc-e-game-online", gameKickCh, Stage.GAME);
      gameOnline.account("AlicePlayer01");
      gameOnline.accountId(1001L);
      Session unboundZero = new Session("sc-e-unbound-zero", unboundCh, Stage.GATEWAY);
      unboundZero.account("NormalPlayer01");
      unboundZero.accountId(0L);
      sm.add(gwOnline);
      sm.add(gameOnline);
      sm.add(unboundZero);

      check(
          FairPlayBanStore.checkLiveSessionBan(db, gwOnline) != null,
          "Scenario E: checkLiveSessionBan 命中网关数字 accountId 封禁");
      check(
          FairPlayBanStore.checkLiveSessionBan(db, unboundZero) == null,
          "Scenario E: checkLiveSessionBan 不误伤 accountId==0 会话");

      int kicked = FairPlayBanStore.kickMatching(sm, "ACCOUNT", "1001");
      check(kicked == 2, "Scenario E: kickMatching 按数字 accountId 踢出网关与游戏会话");
      check(
          gwOnline.isRevoked() && !gwKickCh.isOpen(),
          "Scenario E: 网关在线会话已被吊销并关闭");
      check(
          gameOnline.isRevoked() && !gameKickCh.isOpen(),
          "Scenario E: 游戏在线会话已被吊销并关闭");

      check(
          FairPlayBanStore.kickMatching(sm, "ACCOUNT", "0") == 0,
          "Scenario E: kickMatching 不对 accountId==0 误匹配 target_value=\"0\"");
      check(
          !unboundZero.isRevoked() && unboundCh.isOpen(),
          "Scenario E: accountId==0 会话未被误踢");

      GatewayHandler gateway = new GatewayHandler(ctx);
      var findPostAuthBan =
          GatewayHandler.class.getDeclaredMethod(
              "findPostAuthBan", String.class, long.class, String.class);
      findPostAuthBan.setAccessible(true);
      check(
          findPostAuthBan.invoke(gateway, "AlicePlayer01", 1001L, "") != null,
          "Scenario E: GatewayHandler.findPostAuthBan 命中数字 accountId 封禁");
      check(
          findPostAuthBan.invoke(gateway, "NormalPlayer01", 0L, "") == null,
          "Scenario E: GatewayHandler.findPostAuthBan 不对 accountId==0 误匹配 target_value=\"0\"");

      FairPlayBanStore.clearSessionRecheck(gwOnline);
      FairPlayBanStore.clearSessionRecheck(unboundZero);
    } finally {
      try (Connection conn = db.open()) {
        if (numericBanId > 0L) {
          FairPlayBanStore.unban(conn, numericBanId, "test_cleanup");
        }
        if (zeroBanId > 0L) {
          FairPlayBanStore.unban(conn, zeroBanId, "test_cleanup");
        }
      }
      gwKickCh.finishAndReleaseAll();
      gameKickCh.finishAndReleaseAll();
      unboundCh.finishAndReleaseAll();
    }
  }

  private static void testNormalUnbannedLoginAndSwitchFlow(GameContext ctx) {
    GatewayHandler gateway = new GatewayHandler(ctx);
    GameHandler game = new GameHandler(ctx);
    EmbeddedChannel gwCh = new EmbeddedChannel();
    EmbeddedChannel gameCh = new EmbeddedChannel();
    Session gwSession = new Session("normal-gw", gwCh, Stage.GATEWAY);
    Session gameSession = new Session("normal-game", gameCh, Stage.GAME);
    ctx.sessions().add(gwSession);
    ctx.sessions().add(gameSession);
    try {
      gateway.onPacket(gwSession, buildLogonPacket("NormalPlayer01", "StrongPass#2026"));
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
