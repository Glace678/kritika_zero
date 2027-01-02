// 【模块职责】对抗回归验证 gateway.selection（0xD102/0xF707）与 gateway.command（0x97DB）的双源封禁门控。
// 【上游入口与下游输出】在隔离临时 SQLite 库与 EmbeddedChannel 上经由 GameHandler.onPacket 驱动 SessionGatewayRouter。
// 【线程模型与不变量】所有测试在隔离临时目录运行，绝不触碰真实存档，结束后关闭全部通道并清理临时库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 SessionGatewayRouter 选角/指令门控或 rejectIfBanned 后必须复跑本测试。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GatewaySelectionCommandBanGuardRegression {
  private static final String BANNED_ACC = "SelCmdBan01";
  private static final String NORMAL_ACC = "SelCmdNormal01";
  private static final String OTHER_ACC = "SelCmdOther01";
  private static final int F_SELECTION_ACK = 9558;
  private static int assertions;

  private GatewaySelectionCommandBanGuardRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("gateway-sel-cmd-ban-guard-");
    Path dbPath = dir.resolve("sel-cmd-ban.db");
    ServerConfig config =
        new ServerConfig(
            "127.0.0.1", 23343, 23342, 23341, dbPath.toString(), dir.toString(),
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

      CharacterDao.Character bannedChar =
          ctx.characters().create(BANNED_ACC, 0, "BannedHero", 1, 20, null, null);
      CharacterDao.Character normalChar =
          ctx.characters().create(NORMAL_ACC, 0, "NormalHero", 1, 20, null, null);
      check(bannedChar != null && normalChar != null, "seed characters");

      GameHandler game = new GameHandler(ctx);
      verifyDualBanBlocksAllThreeRoutes(ctx, db, game, bannedChar);
      verifyUnboundAndRevokedEdgeCases(ctx, game);
      verifyNormalUnbannedBehavior(ctx, db, game, normalChar);
      System.out.println("GATEWAY_SELECTION_COMMAND_BAN_GUARD_PASS assertions=" + assertions);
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

  private static void verifyDualBanBlocksAllThreeRoutes(
      GameContext ctx, Database db, GameHandler game, CharacterDao.Character hero) throws Exception {
    int[] opcodes = {
      OpcodeCatalog.OP_GATEWAY_SELECTION_D102,
      OpcodeCatalog.OP_GATEWAY_SELECTION_F707,
      OpcodeCatalog.OP_GATEWAY_COMMAND
    };
    for (int opcode : opcodes) {
      // DB account.banned=1 经 GameHandler.onPacket 命中 SessionGatewayRouter.rejectIfBanned
      runBannedRouteCase(ctx, db, game, hero, opcode, new byte[0], true, false);
      // FairPlay 封禁直调 SessionGatewayRouter 入口验证 rejectIfBanned 双源联动吊销
      runBannedRouteCase(ctx, db, game, hero, opcode, new byte[0], false, true);
      // FairPlay 封禁经 GameHandler.onPacket 同样无回包、断连且不落盘
      runBannedRouteCase(ctx, db, game, hero, opcode, new byte[0], false, false);
    }
    // 畸形 0x97DB 包体在封禁态仍必须先由 rejectIfBanned 完成全账号兄弟网关会话与票据联动吊销
    runBannedRouteCase(
        ctx, db, game, hero, OpcodeCatalog.OP_GATEWAY_COMMAND, new byte[] {1, 2}, true, false);
    runBannedRouteCase(
        ctx, db, game, hero, OpcodeCatalog.OP_GATEWAY_COMMAND, new byte[] {1, 2}, false, true);
  }

  private static void runBannedRouteCase(
      GameContext ctx,
      Database db,
      GameHandler game,
      CharacterDao.Character hero,
      int opcode,
      byte[] body,
      boolean dbBan,
      boolean directRouter)
      throws Exception {
    String mode = directRouter ? "direct" : "dispatch";
    String tag =
        (dbBan ? "dbBan" : "fpBan") + "-" + mode + "-op0x" + Integer.toHexString(opcode) + "-len" + body.length;
    setAccountBanned(db, BANNED_ACC, false);
    seedVillageAndResetFlag(db, 2001L, hero.id(), "Village_Orig", 1);

    EmbeddedChannel gameCh = new EmbeddedChannel();
    EmbeddedChannel siblingGwCh = new EmbeddedChannel();
    EmbeddedChannel otherCh = new EmbeddedChannel();
    Session gameSession = new Session("ban-game-" + tag, gameCh, Stage.GAME);
    Session siblingGw = new Session("ban-gw-" + tag, siblingGwCh, Stage.GATEWAY);
    Session otherSession = new Session("other-game-" + tag, otherCh, Stage.GAME);
    long fpBanId = -1L;
    try {
      bindGameSession(ctx, gameSession, BANNED_ACC, 2001L, hero, "Village_Dirty");
      siblingGw.account(BANNED_ACC);
      siblingGw.accountId(2001L);
      ctx.sessions().add(siblingGw);
      otherSession.account(OTHER_ACC);
      otherSession.accountId(2003L);
      ctx.sessions().add(otherSession);
      ctx.sessions().claimAccountOwnership(otherSession);

      byte[] preBanTicket = extractSwitchClaimBody(ctx.loginFrames().allowSwitchChannel(siblingGw).body());
      fpBanId = applyBan(db, BANNED_ACC, dbBan);
      Packet packet = new Packet(opcode, body);
      if (directRouter) {
        invokeRouterHandler(game, gameSession, packet);
      } else {
        game.onPacket(gameSession, packet);
      }
      assertBannedOutcome(ctx, db, hero.id(), tag, dbBan || directRouter,
          gameCh, gameSession, siblingGwCh, siblingGw, otherCh, otherSession, preBanTicket);
    } finally {
      clearBan(db, BANNED_ACC, dbBan, fpBanId);
      ctx.sessions().remove(gameSession);
      ctx.sessions().remove(siblingGw);
      ctx.sessions().remove(otherSession);
      gameCh.finishAndReleaseAll();
      siblingGwCh.finishAndReleaseAll();
      otherCh.finishAndReleaseAll();
    }
  }

  private static void assertBannedOutcome(
      GameContext ctx, Database db, long charId, String tag, boolean expectAccountRevoke,
      EmbeddedChannel gameCh, Session gameSession, EmbeddedChannel siblingGwCh, Session siblingGw,
      EmbeddedChannel otherCh, Session otherSession, byte[] preBanTicket) throws Exception {
    check(drainPackets(gameCh).isEmpty(), tag + ": no business reply emitted");
    check(gameSession.isRevoked() && !gameCh.isOpen(), tag + ": game session revoked and closed");
    check(!otherSession.isRevoked() && otherCh.isOpen(), tag + ": unrelated account session unaffected");
    if (expectAccountRevoke) {
      check(siblingGw.isRevoked() && !siblingGwCh.isOpen(), tag + ": sibling gateway session revoked and closed");
      check(!ctx.loginFrames().claimSwitch(new Session("late-" + tag, null, Stage.GAME), preBanTicket),
          tag + ": switch ticket revoked");
    }
    check("Village_Orig".equals(readCurrentVillage(db, charId)),
        tag + ": must not persist village with persistSharedState=true");
    check(readInputCommandReset(db, 2001L) == 1,
        tag + ": must not clear input_command_reset while banned");
  }

  private static void invokeRouterHandler(GameHandler game, Session session, Packet packet) {
    if (packet.opcode() == OpcodeCatalog.OP_GATEWAY_COMMAND) {
      SessionGatewayRouter.handleGatewayCommand(game, session, packet);
      return;
    }
    SessionGatewayRouter.handleGatewaySelection(game, session, packet);
  }

  private static void verifyUnboundAndRevokedEdgeCases(GameContext ctx, GameHandler game) {
    EmbeddedChannel otherCh = new EmbeddedChannel();
    Session other = new Session("edge-other", otherCh, Stage.GAME);
    other.account(OTHER_ACC);
    other.accountId(2003L);
    ctx.sessions().add(other);
    int[] opcodes = {
      OpcodeCatalog.OP_GATEWAY_SELECTION_D102,
      OpcodeCatalog.OP_GATEWAY_SELECTION_F707,
      OpcodeCatalog.OP_GATEWAY_COMMAND
    };
    try {
      for (int opcode : opcodes) {
        EmbeddedChannel ch = new EmbeddedChannel();
        Session unbound = new Session("edge-unbound-" + opcode, ch, Stage.GAME);
        ctx.sessions().add(unbound);
        try {
          game.onPacket(unbound, new Packet(opcode, new byte[0]));
          check(drainPackets(ch).isEmpty(), "unbound op=" + opcode + " emits no reply");
          check(unbound.isRevoked() && !ch.isOpen(), "unbound op=" + opcode + " revoked and closed");
          check(!other.isRevoked() && otherCh.isOpen(), "unbound op=" + opcode + " keeps other account alive");
        } finally {
          ctx.sessions().remove(unbound);
          ch.finishAndReleaseAll();
        }
      }
    } finally {
      ctx.sessions().remove(other);
      otherCh.finishAndReleaseAll();
    }
  }

  private static void verifyNormalUnbannedBehavior(
      GameContext ctx, Database db, GameHandler game, CharacterDao.Character hero) throws Exception {
    seedVillageAndResetFlag(db, 2002L, hero.id(), "Village_Before", 1);
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session("normal-sel-cmd", ch, Stage.GAME);
    try {
      bindGameSession(ctx, session, NORMAL_ACC, 2002L, hero, "Village_After");

      // 1. 0xF707 正常返回频道列表且保持会话存活
      game.onPacket(session, new Packet(OpcodeCatalog.OP_GATEWAY_SELECTION_F707, new byte[0]));
      List<Packet> channelReplies = drainPackets(ch);
      check(!channelReplies.isEmpty(), "normal 0xF707 returns channel list");
      check(!session.isRevoked() && ch.isOpen(), "normal 0xF707 keeps session alive");

      // 2. 0x97DB 正常清除 input_command_reset 且保持会话存活
      game.onPacket(session, new Packet(OpcodeCatalog.OP_GATEWAY_COMMAND, new byte[0]));
      check(readInputCommandReset(db, 2002L) == 0, "normal 0x97DB clears input_command_reset");
      check(!session.isRevoked() && ch.isOpen(), "normal 0x97DB keeps session alive");

      // 3. 0xD102 正常以 persistSharedState=true 持久化城镇、解绑角色并回发 9558
      game.onPacket(session, new Packet(OpcodeCatalog.OP_GATEWAY_SELECTION_D102, new byte[0]));
      List<Packet> selReplies = drainPackets(ch);
      check(
          selReplies.stream().anyMatch(p -> p.opcode() == F_SELECTION_ACK),
          "normal 0xD102 emits 9558 ack");
      check(session.characterId() == -1, "normal 0xD102 resets characterId");
      check(
          "Village_After".equals(readCurrentVillage(db, hero.id())),
          "normal 0xD102 persists village with persistSharedState=true");
      check(!session.isRevoked() && ch.isOpen(), "normal 0xD102 keeps session alive");
    } finally {
      ctx.sessions().remove(session);
      game.onDisconnect(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void bindGameSession(
      GameContext ctx,
      Session session,
      String account,
      long accountId,
      CharacterDao.Character hero,
      String stageName) {
    session.account(account);
    session.accountId(accountId);
    session.selectCharacter(hero);
    session.currentStage(stageName);
    session.villageEntry(true);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
  }

  private static long applyBan(Database db, String login, boolean dbBan) throws Exception {
    if (dbBan) {
      setAccountBanned(db, login, true);
      return -1L;
    }
    try (Connection conn = db.open()) {
      return FairPlayBanStore.ban(conn, "ACCOUNT", login, 3600, "sel_cmd_fp_ban", "gm");
    }
  }

  private static void clearBan(Database db, String login, boolean dbBan, long fpBanId)
      throws Exception {
    if (dbBan) {
      setAccountBanned(db, login, false);
      return;
    }
    if (fpBanId > 0L) {
      try (Connection conn = db.open()) {
        FairPlayBanStore.unban(conn, fpBanId, "test_cleanup");
      }
    }
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    String pwHash = GatewayHandler.hashSaltedPassword("StrongPass#2026");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS login_channel(number INTEGER, id TEXT PRIMARY KEY, title TEXT,"
          + " enabled INTEGER, capacity INTEGER, min_pvp_point INTEGER, max_pvp_point INTEGER,"
          + " property_id TEXT, crowded_low INTEGER, crowded_high INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS login_protocol_config("
          + "key TEXT PRIMARY KEY, value TEXT NOT NULL, evidence TEXT NOT NULL DEFAULT 'test')");
      st.execute("CREATE TABLE IF NOT EXISTS account_protocol_option("
          + "account_id INTEGER PRIMARY KEY REFERENCES account(id), json_value TEXT NOT NULL,"
          + " input_command_reset INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL,"
          + " updated_at TEXT NOT NULL DEFAULT (datetime('now')))");
      st.execute("CREATE TABLE IF NOT EXISTS ChannelProperty(row_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + " Id TEXT, LevelRanges TEXT, RegionIds TEXT, XpFactor TEXT, SwitchingVillageId TEXT, EnterLevel TEXT)");
      st.execute("INSERT OR IGNORE INTO ChannelProperty(Id,LevelRanges,RegionIds,XpFactor,SwitchingVillageId,EnterLevel)"
          + " VALUES('prop','(1,70)','','1.0','','1')");
      st.execute("INSERT OR IGNORE INTO login_channel VALUES(1,'local-game','LocalGame',1,1000,0,0,'prop',100,800)");
      st.execute("INSERT OR IGNORE INTO login_protocol_config(key,value,evidence) VALUES"
          + "('default.channel.id','local-game','test'),('world.id','local-world','test'),('gateway.channel.id','local-login','test')");
      try (PreparedStatement ins = conn.prepareStatement(
          "INSERT INTO account(id,login,password_hash,publisher,banned,cash_point) VALUES(?,?,?,'tencent',0,100)")) {
        insertAccount(ins, 2001L, BANNED_ACC, pwHash);
        insertAccount(ins, 2002L, NORMAL_ACC, pwHash);
        insertAccount(ins, 2003L, OTHER_ACC, pwHash);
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

  private static void seedVillageAndResetFlag(
      Database db, long accountId, long characterId, String village, int resetFlag) throws Exception {
    try (Connection conn = db.open()) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO character_progress(character_id, enter_count, current_village, last_enter_at, tutorial_done)"
                  + " VALUES(?, 1, ?, datetime('now'), 1)"
                  + " ON CONFLICT(character_id) DO UPDATE SET current_village=excluded.current_village")) {
        ps.setLong(1, characterId);
        ps.setString(2, village);
        ps.executeUpdate();
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO account_protocol_option(account_id, json_value, input_command_reset, source)"
                  + " VALUES(?, '{}', ?, 'test')"
                  + " ON CONFLICT(account_id) DO UPDATE SET input_command_reset=excluded.input_command_reset")) {
        ps.setLong(1, accountId);
        ps.setInt(2, resetFlag);
        ps.executeUpdate();
      }
    }
  }

  private static String readCurrentVillage(Database db, long characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT current_village FROM character_progress WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static int readInputCommandReset(Database db, long accountId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT input_command_reset FROM account_protocol_option WHERE account_id=?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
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

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    channel.runPendingTasks();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= FrameCodec.HEADER_LEN) {
            int totalLen = buf.readUnsignedShortLE();
            buf.readUnsignedShortLE();
            int opcode = buf.readUnsignedShortLE();
            int bodyLen = Math.min(Math.max(0, totalLen - FrameCodec.HEADER_LEN), buf.readableBytes());
            byte[] body = new byte[bodyLen];
            buf.readBytes(body);
            packets.add(new Packet(opcode, body));
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("GatewaySelectionCommandBanGuardRegression failed: " + label);
    }
  }
}
