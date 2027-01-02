// 【模块职责】回归验证网关实时封禁分支复用 revokeBannedGatewaySession 同步吊销切线票据与同账号并存会话。
// 【上游入口与下游输出】在隔离临时 SQLite 库与 Netty EmbeddedChannel 上驱动真实 GatewayHandler、GameContext 与 FairPlayBanStore。
// 【线程模型与不变量】所有会话与通道均在隔离测试环境内创建并在 finally 中释放，不触碰生产数据文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改网关实时封禁收口或票据/会话吊销路径后须复跑本测试。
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
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GatewayLiveBanRevocationTest {
  private static final int OP_CHANNEL_LIST = 63239;
  private static final int BANNED_CHAR_ID = 7001;
  private static int assertions;

  private GatewayLiveBanRevocationTest() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("GatewayLiveBanRevocationTest failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("gateway-live-ban-revocation-");
    Path dbPath = dir.resolve("live-ban.db");
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    GameContext ctx = null;
    GatewayHandler gateway = null;
    try {
      seedDatabase(db);
      ctx = newGameContext(createConfig(dir, dbPath), db);
      gateway = new GatewayHandler(ctx);
      verifyCharacterLiveBanRevokesAllAndIsolatesOtherAccount(ctx, db, gateway);
      System.out.println("GATEWAY_LIVE_BAN_REVOCATION_TEST PASS assertions=" + assertions);
    } finally {
      closeQuietly(gateway);
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      cleanupTempFiles(dir, dbPath);
    }
  }

  private static ServerConfig createConfig(Path dir, Path dbPath) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331, dbPath.toString(), dir.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", SoloBalance.VANILLA);
  }

  private static GameContext newGameContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    String pwHash = GatewayHandler.hashSaltedPassword("StrongPass#2026");
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      createMinimalLoginTables(st);
      seedMinimalLoginConfig(st);
      try (PreparedStatement ins =
          conn.prepareStatement(
              "INSERT INTO account(id,login,password_hash,publisher,banned,cash_point)"
                  + " VALUES(?,?,?,'tencent',0,100)")) {
        insertAccount(ins, 2001L, "MixedCaseUser01", pwHash);
        insertAccount(ins, 2002L, "SafePlayer02", pwHash);
      }
    }
  }

  private static void createMinimalLoginTables(Statement st) throws Exception {
    st.execute(
        "CREATE TABLE IF NOT EXISTS login_channel("
            + "number INTEGER, id TEXT PRIMARY KEY, title TEXT, enabled INTEGER,"
            + " capacity INTEGER, min_pvp_point INTEGER, max_pvp_point INTEGER,"
            + " property_id TEXT, crowded_low INTEGER, crowded_high INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS login_protocol_config("
            + "key TEXT PRIMARY KEY, value TEXT NOT NULL, evidence TEXT NOT NULL DEFAULT 'test')");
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
        "CREATE TABLE IF NOT EXISTS ChannelProperty("
            + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT, LevelRanges TEXT,"
            + " RegionIds TEXT, XpFactor TEXT, SwitchingVillageId TEXT, EnterLevel TEXT)");
  }

  private static void seedMinimalLoginConfig(Statement st) throws Exception {
    st.execute(
        "INSERT OR IGNORE INTO input_command_default VALUES(1,'ALL','W','MOVE_UP','DOWN','',1)");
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
  }

  private static void insertAccount(PreparedStatement ins, long id, String login, String pwHash)
      throws Exception {
    ins.setLong(1, id);
    ins.setString(2, login);
    ins.setString(3, pwHash);
    ins.executeUpdate();
  }

  private static void verifyCharacterLiveBanRevokesAllAndIsolatesOtherAccount(
      GameContext ctx, Database db, GatewayHandler gateway) throws Exception {
    EmbeddedChannel bannedGwCh = new EmbeddedChannel();
    EmbeddedChannel bannedGameCh = new EmbeddedChannel();
    EmbeddedChannel safeGwCh = new EmbeddedChannel();
    EmbeddedChannel safeGameCh = new EmbeddedChannel();
    Session bannedGw = createBoundSession("live-ban-gw", bannedGwCh, Stage.GATEWAY, "MixedCaseUser01", 2001L, BANNED_CHAR_ID);
    Session bannedGame = createBoundSession("live-ban-game", bannedGameCh, Stage.GAME, "mixedcaseuser01", 2001L, BANNED_CHAR_ID);
    Session safeGw = createBoundSession("safe-gw", safeGwCh, Stage.GATEWAY, "SafePlayer02", 2002L, 7002);
    Session safeGame = createBoundSession("safe-game", safeGameCh, Stage.GAME, "SafePlayer02", 2002L, 7002);
    ctx.sessions().add(bannedGw);
    ctx.sessions().add(bannedGame);
    ctx.sessions().add(safeGw);
    ctx.sessions().add(safeGame);
    ctx.sessions().claimAccountOwnership(bannedGame);
    ctx.sessions().claimAccountOwnership(safeGame);

    long banId = -1L;
    try {
      byte[] bannedTicketBody = extractSwitchClaimBody(ctx.loginFrames().allowSwitchChannel(bannedGw).body());
      byte[] safeTicketBody = extractSwitchClaimBody(ctx.loginFrames().allowSwitchChannel(safeGw).body());
      banId = banCharacter(db, BANNED_CHAR_ID);

      gateway.onPacket(bannedGw, new Packet(OP_CHANNEL_LIST, new byte[0]));
      assertBannedAccountFullyRevoked(ctx, bannedGw, bannedGwCh, bannedGame, bannedGameCh, bannedTicketBody);
      assertSafeAccountUnaffected(ctx, gateway, safeGw, safeGwCh, safeGame, safeGameCh, safeTicketBody);
    } finally {
      unbanQuietly(db, banId);
      releaseSessions(ctx, bannedGw, bannedGame, safeGw, safeGame);
      releaseChannels(bannedGwCh, bannedGameCh, safeGwCh, safeGameCh);
    }
  }

  private static Session createBoundSession(
      String id, EmbeddedChannel ch, Stage stage, String account, long accountId, int charId) {
    Session session = new Session(id, ch, stage);
    session.account(account);
    session.accountId(accountId);
    session.characterId(charId);
    return session;
  }

  private static long banCharacter(Database db, int characterId) throws Exception {
    try (Connection conn = db.open()) {
      return FairPlayBanStore.ban(
          conn, "CHARACTER", Integer.toString(characterId), 3600, "live_char_ban_test", "gm");
    }
  }

  private static void assertBannedAccountFullyRevoked(
      GameContext ctx,
      Session bannedGw,
      EmbeddedChannel bannedGwCh,
      Session bannedGame,
      EmbeddedChannel bannedGameCh,
      byte[] bannedTicketBody) {
    check(drainOutbound(bannedGwCh) == 0, "被封禁网关会话命中角色实时封禁后不应下发任何业务回包");
    check(bannedGw.isRevoked(), "被封禁网关会话应标记为已撤销");
    check(!bannedGwCh.isOpen(), "被封禁网关通道应立即关闭");
    check(
        ctx.loginFrames().revokeSwitchTickets("MixedCaseUser01") == 0,
        "被封禁账号未核销切线票据应在网关收口时已被清零");
    Session lateGame = new Session("late-game-claim", null, Stage.GAME);
    check(
        !ctx.loginFrames().claimSwitch(lateGame, bannedTicketBody),
        "被封禁账号既有切线票据应无法通过 claimSwitch 核销");
    check(bannedGame.isRevoked(), "同账号并存游戏会话（大小写不同）应同步标记为已撤销");
    check(!bannedGameCh.isOpen(), "同账号并存游戏会话通道应同步关闭");
    check(
        ctx.sessions().activeAccountOwner("MixedCaseUser01") == null,
        "被封禁账号的 activeAccountOwner 应已清空");
    check(
        !ctx.sessions().isActiveAccountOwner(bannedGame),
        "被封禁账号原游戏会话不应再持有账号归属");
  }

  private static void assertSafeAccountUnaffected(
      GameContext ctx,
      GatewayHandler gateway,
      Session safeGw,
      EmbeddedChannel safeGwCh,
      Session safeGame,
      EmbeddedChannel safeGameCh,
      byte[] safeTicketBody) {
    check(!safeGw.isRevoked() && safeGwCh.isOpen(), "未封禁账号网关会话应保持存活与打开");
    check(!safeGame.isRevoked() && safeGameCh.isOpen(), "未封禁账号游戏会话应保持存活与打开");
    check(
        ctx.sessions().activeAccountOwner("SafePlayer02") == safeGame,
        "未封禁账号的 activeAccountOwner 应保持不变");

    gateway.onPacket(safeGw, new Packet(OP_CHANNEL_LIST, new byte[0]));
    check(drainOutbound(safeGwCh) > 0, "未封禁账号在网关发送非 OP_LOGON 业务包应正常收到回包");
    check(!safeGw.isRevoked() && safeGwCh.isOpen(), "未封禁账号正常请求后网关会话仍应保持存活");

    Session claimedGame = new Session("safe-claimed-game", null, Stage.GAME);
    check(
        ctx.loginFrames().claimSwitch(claimedGame, safeTicketBody),
        "未封禁账号未消费切线票据应仍可正常核销");
    check("SafePlayer02".equals(claimedGame.account()), "未封禁账号核销票据后应绑定正确账号");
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

  private static void unbanQuietly(Database db, long banId) {
    if (banId <= 0L) {
      return;
    }
    try (Connection conn = db.open()) {
      FairPlayBanStore.unban(conn, banId, "test_cleanup");
    } catch (Exception ignored) {
      System.err.println("Failed to clean up ban " + banId + ": " + ignored.getMessage());
    }
  }

  private static void releaseSessions(GameContext ctx, Session... sessions) {
    for (Session session : sessions) {
      ctx.sessions().remove(session);
    }
  }

  private static void releaseChannels(EmbeddedChannel... channels) {
    for (EmbeddedChannel ch : channels) {
      ch.finishAndReleaseAll();
    }
  }

  private static void closeQuietly(GatewayHandler gateway) {
    if (gateway != null) {
      gateway.close();
    }
  }

  private static void cleanupTempFiles(Path dir, Path dbPath) {
    try {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    } catch (Exception failure) {
      System.err.println("Failed to delete temp test files: " + failure.getMessage());
    }
  }
}
