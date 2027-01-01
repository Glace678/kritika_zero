/* 【模块职责】端到端回归验证 L074_SocialEnforcementGuard 6 处外围社交与交易入口接线后的禁言/黑名单阻断与正常放行。
 * 【上游入口与下游输出】独立 main 入口在隔离临时 SQLite 库中驱动 MailSync、P12FriendMentorService、PartyRuntimeService、TradeTransactionService、GuildApplications 与 RaidInstanceService。
 * 【线程模型与不变量】主线程同步驱动 EmbeddedChannel 与 SQLite，退出前释放 GameContext、NpcClassifier 绑定与临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更任一外围社交入口接线后运行 python3 server-source/build.py 并执行本类 main 方法确认全绿。
 */
package org.jfzr.redteam.fuzz;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.admin.AdminSupport;
import org.jfzr.config.ServerConfig;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.MailService;
import org.jfzr.economy.MailSync;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.game.GameContext;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L074_SocialEnforcementWiringRegression {
  private static int assertions;

  private L074_SocialEnforcementWiringRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l074_wiring_reg_");
    try {
      verifyMailSyncWiring(tempDir);
      verifyMentorBoardWiring(tempDir);
      verifyPartyRuntimeWiring(tempDir);
      verifyTradeWiring(tempDir);
      verifyGuildInviteWiring(tempDir);
      verifyRaidInviteWiring(tempDir);
      System.out.println(
          "PASS: L074_SocialEnforcementWiringRegression (assertions=" + assertions + ")");
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursively(tempDir);
    }
  }

  private static void verifyMailSyncWiring(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("mail_wiring.db");
    GameContext ctx = null;
    List<Session> sessions = new ArrayList<>();
    try (Database db = new Database(dbPath.toString())) {
      initFullSchema(db);
      seedActors(db);
      ctx = constructContext(dbPath, db);
      Session mutedMain = makeSession(ctx, sessions, 301, 30L, "muted_acc");
      Session mutedAlt = makeSession(ctx, sessions, 302, 30L, "muted_acc");
      Session blockedMain = makeSession(ctx, sessions, 401, 40L, "blocked_acc");
      Session blockedAlt = makeSession(ctx, sessions, 402, 40L, "blocked_acc");
      Session normal = makeSession(ctx, sessions, 201, 20L, "normal_acc");
      Session expired = makeSession(ctx, sessions, 501, 50L, "expired_acc");

      check(sendMailResult(ctx, mutedMain, "VictimMain") == 1L, "VULN-C01-MUTE-BYPASS-MAIL DEFENDED (main)");
      check(sendMailResult(ctx, mutedAlt, "VictimMain") == 1L, "VULN-C01-MUTE-BYPASS-MAIL DEFENDED (alt)");
      check(sendMailResult(ctx, blockedMain, "VictimMain") == 1L, "VULN-C02-BLACKLIST-BYPASS-MAIL DEFENDED (main)");
      check(sendMailResult(ctx, blockedAlt, "VictimAlt") == 1L, "VULN-C02-BLACKLIST-BYPASS-MAIL DEFENDED (alt)");
      MailService mailSvc = new MailService(db);
      check(mailSvc.listDetailed(101L).isEmpty() && mailSvc.listDetailed(102L).isEmpty(), "被拦截邮件不得落库");

      check(sendMailResult(ctx, normal, "VictimMain") == 0L, "正常玩家发邮件 ALLOW");
      check(sendMailResult(ctx, expired, "VictimMain") == 0L, "已过期禁言玩家发邮件 ALLOW");
      check(mailSvc.listDetailed(101L).size() == 2, "放行邮件正常落库");
    } finally {
      closeAll(ctx, sessions);
    }
  }

  private static void verifyMentorBoardWiring(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("mentor_wiring.db");
    List<Session> sessions = new ArrayList<>();
    try (Database db = new Database(dbPath.toString())) {
      initFullSchema(db);
      seedActors(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session victim = makeStandaloneSession(sessions, 101, 10L, "victim_acc");
      Session normal = makeStandaloneSession(sessions, 201, 20L, "normal_acc");
      Session mutedMain = makeStandaloneSession(sessions, 301, 30L, "muted_acc");
      Session mutedAlt = makeStandaloneSession(sessions, 302, 30L, "muted_acc");
      Session blockedMain = makeStandaloneSession(sessions, 401, 40L, "blocked_acc");
      Session expired = makeStandaloneSession(sessions, 501, 50L, "expired_acc");

      check(dispatchMentorPost(dao, victim, "Recruit", "Normal post") == 0, "受害者正常发帖 ALLOW");
      long victimPostId = scalar(db, "SELECT id FROM p12_mentor_board WHERE author_id=101 LIMIT 1");
      check(dispatchMentorPost(dao, mutedMain, "Spam", "Muted post") != 0, "VULN-C01 禁言主号发帖 DEFENDED");
      check(dispatchMentorPost(dao, mutedAlt, "SpamAlt", "Muted alt") != 0, "VULN-C01 禁言小号发帖 DEFENDED");
      check(dispatchMentorReply(dao, mutedAlt, victimPostId, "Muted reply") != 0, "VULN-C01 禁言小号回复 DEFENDED");
      check(dispatchMentorReply(dao, blockedMain, victimPostId, "Blocked reply") != 0, "VULN-C02 拉黑回复 DEFENDED");
      check(dispatchMentorPost(dao, blockedMain, "Public", "Blocked public") == 0, "仅拉黑未禁言公共发帖 ALLOW");
      check(dispatchMentorPost(dao, normal, "Normal", "Normal body") == 0, "正常玩家发帖 ALLOW");
      check(dispatchMentorReply(dao, normal, victimPostId, "Normal reply") == 0, "正常玩家回复 ALLOW");
      check(dispatchMentorReply(dao, expired, victimPostId, "Expired reply") == 0, "已过期禁言玩家回复 ALLOW");
    } finally {
      closeAll(null, sessions);
    }
  }

  private static void verifyPartyRuntimeWiring(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("party_wiring.db");
    GameContext ctx = null;
    List<Session> sessions = new ArrayList<>();
    try (Database db = new Database(dbPath.toString())) {
      initFullSchema(db);
      seedActors(db);
      ctx = constructContext(dbPath, db);
      PartyRuntimeService party = new PartyRuntimeService(ctx);
      Session victim = makeSession(ctx, sessions, 101, 10L, "VictimMain");
      Session normal = makeSession(ctx, sessions, 201, 20L, "NormalSender");
      Session mutedMain = makeSession(ctx, sessions, 301, 30L, "MutedMain");
      Session blockedMain = makeSession(ctx, sessions, 401, 40L, "BlockedMain");
      Session expired = makeSession(ctx, sessions, 501, 50L, "ExpiredMute");

      var mutedCreate = party.createParty(mutedMain, "SpamTitle", "TownA", 101, "TownA", 1, 4, "", false);
      check(mutedCreate.status() == PartyModels.Status.INVALID_STATE
          && "SOCIAL_ENFORCEMENT_DENIED".equals(mutedCreate.message()), "VULN-C01 禁言建队标题 DEFENDED");

      var blockedCreate = party.createParty(blockedMain, "BlockedRoom", "TownA", 101, "TownA", 1, 4, "", false);
      check(blockedCreate.status() == PartyModels.Status.OK, "仅拉黑未禁言建队 ALLOW");
      drainChannel(victim);
      var blockedInvite = party.invite(blockedMain, "VictimMain");
      check(blockedInvite.status() == PartyModels.Status.INVALID_STATE
          && "SOCIAL_ENFORCEMENT_DENIED".equals(blockedInvite.message()), "VULN-C02 拉黑组队邀请 DEFENDED");
      check(drainChannel(victim).isEmpty(), "被拉黑组队邀请不得向受害者推送任何帧");

      var normalCreate = party.createParty(normal, "NormalRoom", "TownA", 101, "TownA", 1, 4, "", false);
      check(normalCreate.status() == PartyModels.Status.OK, "正常玩家建队 ALLOW");
      var normalInvite = party.invite(normal, "VictimMain");
      check(normalInvite.status() == PartyModels.Status.OK, "正常玩家组队邀请 ALLOW");

      var expiredCreate = party.createParty(expired, "ExpiredRoom", "TownA", 101, "TownA", 1, 4, "", false);
      check(expiredCreate.status() == PartyModels.Status.OK, "已过期禁言玩家建队 ALLOW");
      party.close();
    } finally {
      closeAll(ctx, sessions);
    }
  }

  private static void verifyTradeWiring(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("trade_wiring.db");
    try (Database db = new Database(dbPath.toString())) {
      initFullSchema(db);
      seedActors(db);
      TradeTransactionService trade = new TradeTransactionService(db);

      check(isTradeBlocked(trade, 301L, "VictimMain"), "VULN-C01 禁言主号交易请求 DEFENDED");
      check(isTradeBlocked(trade, 302L, "VictimMain"), "VULN-C01 禁言小号交易请求 DEFENDED");
      check(isTradeBlocked(trade, 401L, "VictimMain"), "VULN-C02 拉黑主号交易请求 DEFENDED");
      check(isTradeBlocked(trade, 402L, "VictimAlt"), "VULN-C02 拉黑小号交易请求 DEFENDED");

      var normalSession = trade.beginTrade(201L, "VictimMain");
      check(normalSession != null && "PENDING".equals(normalSession.status()), "正常玩家发起交易 ALLOW");
      var expiredSession = trade.beginTrade(501L, "VictimAlt");
      check(expiredSession != null && "PENDING".equals(expiredSession.status()), "已过期禁言玩家发起交易 ALLOW");
    }
  }

  private static void verifyGuildInviteWiring(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("guild_wiring.db");
    GameContext ctx = null;
    List<Session> sessions = new ArrayList<>();
    try (Database db = new Database(dbPath.toString())) {
      initFullSchema(db);
      seedActors(db);
      ctx = constructContext(dbPath, db);
      GuildDao guildDao = new GuildDao(db);
      check(guildDao.create(301L, "MutedGuild", "MutedMain").changed(), "禁言公会前置创建");
      check(guildDao.create(401L, "BlockedGuild", "BlockedMain").changed(), "拉黑公会前置创建");
      check(guildDao.create(201L, "NormalGuild", "NormalSender").changed(), "正常公会前置创建");

      Session victim = makeSession(ctx, sessions, 101, 10L, "victim_acc");
      Session mutedMain = makeSession(ctx, sessions, 301, 30L, "muted_acc");
      Session blockedMain = makeSession(ctx, sessions, 401, 40L, "blocked_acc");
      Session normal = makeSession(ctx, sessions, 201, 20L, "normal_acc");

      invokeGuildInvite(ctx, guildDao, mutedMain, 301L, "MutedGuild", "MutedMain", "VictimMain");
      invokeGuildInvite(ctx, guildDao, blockedMain, 401L, "BlockedGuild", "BlockedMain", "VictimMain");
      check(scalar(db, "SELECT COUNT(*) FROM guild_invitation") == 0L, "VULN-C01/C02 公会邀请 DEFENDED 零落库");
      check(drainChannel(victim).isEmpty(), "被拦截公会邀请不得推送受害者");

      invokeGuildInvite(ctx, guildDao, normal, 201L, "NormalGuild", "NormalSender", "VictimMain");
      check(scalar(db, "SELECT COUNT(*) FROM guild_invitation") == 1L, "正常玩家公会邀请 ALLOW 正常落库");
    } finally {
      closeAll(ctx, sessions);
    }
  }

  private static void verifyRaidInviteWiring(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("raid_wiring.db");
    try (Database db = new Database(dbPath.toString())) {
      initFullSchema(db);
      seedActors(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      check(RaidInstanceService.createRaid(dao, 301, 30L, "MutedMain", "MutedRaid", "RgRd01", 3) > 0, "禁言团本前置");
      check(RaidInstanceService.createRaid(dao, 401, 40L, "BlockedMain", "BlockedRaid", "RgRd01", 3) > 0, "拉黑团本前置");
      check(RaidInstanceService.createRaid(dao, 201, 20L, "NormalSender", "NormalRaid", "RgRd01", 3) > 0, "正常团本前置");

      check(sendRaidInvite(dao, 301, 101L) == 1, "VULN-C01 禁言团本邀请 DEFENDED");
      check(sendRaidInvite(dao, 401, 101L) == 1, "VULN-C02 拉黑团本邀请 DEFENDED");
      check(sendRaidInvite(dao, 201, 101L) == 0, "正常玩家团本邀请 ALLOW");
    }
  }

  private static long sendMailResult(GameContext ctx, Session sender, String receiverName) {
    drainChannel(sender);
    byte[] payload =
        new PacketWriter()
            .u32(0)
            .u32(0)
            .bytes(RoleListBuilder.wstr("TestTitle"))
            .u64(0L)
            .bytes(RoleListBuilder.wstr(receiverName))
            .bytes(RoleListBuilder.wstr("TestBody"))
            .u64(0L)
            .u64(0L)
            .u64(0L)
            .bytes(RoleListBuilder.wstr(""))
            .fieldTag("Items")
            .u16(Phase8EconomyCodec.ARRAY_TAG)
            .u32(0)
            .fieldTag("ExpireDate")
            .u16(Phase8EconomyCodec.DATETIME_TAG)
            .u64(0L)
            .toByteArray();
    check(MailSync.handle(ctx, sender, nativePacket(0x59D4, payload)), "MailSync.handle 0x59D4");
    List<Packet> out = drainChannel(sender);
    check(!out.isEmpty(), "邮件回执包存在");
    Packet last = out.getLast();
    check(last.opcode() == 0xE628, "邮件回执操作码 0xE628");
    return new PacketReader(last.body()).u32();
  }

  private static int dispatchMentorPost(
      P12WaveStateDao dao, Session actor, String title, String content) {
    byte[] body =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(title))
            .bytes(RoleListBuilder.wstr(content))
            .toByteArray();
    Map<String, Object> ov = new LinkedHashMap<>();
    P12FriendMentorService.handleFriendSystem(
        dao, actor.characterId(), actor, nativePacket(P12FriendMentorService.OP_MENTOR_BOARD_POST, body), ov);
    return ((Number) ov.getOrDefault("Result", 0)).intValue();
  }

  private static int dispatchMentorReply(
      P12WaveStateDao dao, Session actor, long parentId, String content) {
    byte[] body =
        new PacketWriter().u64(parentId).bytes(RoleListBuilder.wstr(content)).toByteArray();
    Map<String, Object> ov = new LinkedHashMap<>();
    P12FriendMentorService.handleFriendSystem(
        dao, actor.characterId(), actor, nativePacket(P12FriendMentorService.OP_MENTOR_BOARD_REPLY, body), ov);
    return ((Number) ov.getOrDefault("Result", 0)).intValue();
  }

  private static boolean isTradeBlocked(
      TradeTransactionService trade, long initiatorId, String targetName) throws Exception {
    try {
      trade.beginTrade(initiatorId, targetName);
      return false;
    } catch (IllegalArgumentException ex) {
      return ex.getMessage() != null && ex.getMessage().contains("social enforcement");
    }
  }

  private static void invokeGuildInvite(
      GameContext ctx,
      GuildDao dao,
      Session actor,
      long actorCharId,
      String guildId,
      String inviterName,
      String inviteeName)
      throws Exception {
    Class<?> appCls = Class.forName("org.jfzr.game.GuildApplications");
    Constructor<?> ctor = appCls.getDeclaredConstructor(GameContext.class, GuildDao.class);
    ctor.setAccessible(true);
    Object apps = ctor.newInstance(ctx, dao);
    Method m = appCls.getDeclaredMethod("inviteGuildMember", Session.class, long.class, Map.class);
    m.setAccessible(true);
    m.invoke(apps, actor, actorCharId, Map.of("GuildId", guildId, "InviterId", inviterName, "InviteeId", inviteeName));
  }

  private static int sendRaidInvite(P12WaveStateDao dao, int inviterCharId, long targetCharId) {
    Map<String, Object> ov = new LinkedHashMap<>();
    byte[] body = new PacketWriter().u64(targetCharId).toByteArray();
    RaidInstanceService.handlePacket(
        dao, inviterCharId, null, new Packet(RaidInstanceService.OP_INVITE_REQUESTER, body), ov);
    return ((Number) ov.getOrDefault("Result", 1)).intValue();
  }

  private static void seedActors(Database db) throws Exception {
    insertAccount(db, 10L, "victim_acc");
    insertAccount(db, 20L, "normal_acc");
    insertAccount(db, 30L, "muted_acc");
    insertAccount(db, 40L, "blocked_acc");
    insertAccount(db, 50L, "expired_acc");
    insertCharacter(db, 101, 10L, 0, "VictimMain");
    insertCharacter(db, 102, 10L, 1, "VictimAlt");
    insertCharacter(db, 201, 20L, 0, "NormalSender");
    insertCharacter(db, 301, 30L, 0, "MutedMain");
    insertCharacter(db, 302, 30L, 1, "MutedAlt");
    insertCharacter(db, 401, 40L, 0, "BlockedMain");
    insertCharacter(db, 402, 40L, 1, "BlockedAlt");
    insertCharacter(db, 501, 50L, 0, "ExpiredMute");
    insertMute(db, 301L, AdminSupport.now() + 7200L);
    insertMute(db, 501L, AdminSupport.now() - 120L);
    insertBlock(db, 101L, "BlockedMain");
  }

  private static GameContext constructContext(Path dbPath, Database db) throws Exception {
    Path resourceRoot = Files.isDirectory(Path.of("resource-minimal"))
        ? Path.of("resource-minimal").toAbsolutePath().normalize()
        : Path.of("..", "resource-minimal").toAbsolutePath().normalize();
    ServerConfig cfg = new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot.toString(), ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(cfg, db);
  }

  private static Session makeSession(
      GameContext ctx, List<Session> tracker, int charId, long accountId, String login) {
    Session s = makeStandaloneSession(tracker, charId, accountId, login);
    ctx.sessions().add(s);
    return s;
  }

  private static Session makeStandaloneSession(
      List<Session> tracker, int charId, long accountId, String login) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session s = new Session("l074-w-" + charId, ch, Stage.GAME);
    s.account(login);
    s.accountId(accountId);
    s.characterId(charId);
    s.playerSerial(6000 + charId);
    s.villageEntry(true);
    s.combatPlayerHp(100.0);
    s.currentStage("TownA");
    s.sceneIdentity(
        new RoleBusinessFrames.Scene(
            6000 + charId, 1, 1, "TownA", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    tracker.add(s);
    return s;
  }

  private static List<Packet> drainChannel(Session s) {
    EmbeddedChannel ch = (EmbeddedChannel) s.channel();
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    for (Object msg = ch.readOutbound(); msg != null; msg = ch.readOutbound()) {
      if (msg instanceof Packet p) {
        out.add(p);
      } else if (msg instanceof ByteBuf buf) {
        try {
          decodeFramed(buf, out);
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static void decodeFramed(ByteBuf buf, List<Packet> out) {
    byte[] raw = new byte[buf.readableBytes()];
    buf.readBytes(raw);
    for (int off = 0; off + 6 <= raw.length; ) {
      int len = (raw[off] & 0xFF) | ((raw[off + 1] & 0xFF) << 8);
      if (len < 6 || len > raw.length - off) {
        break;
      }
      int op = (raw[off + 4] & 0xFF) | ((raw[off + 5] & 0xFF) << 8);
      byte[] body = new byte[len - 6];
      System.arraycopy(raw, off + 6, body, 0, body.length);
      out.add(new Packet(op, body));
      off += len;
    }
  }

  private static Packet nativePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    for (int b : new int[] {total, total >>> 8, stream, stream >>> 8, opcode, opcode >>> 8}) {
      crc = crcStep(crc, b);
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int crcStep(int crc, int val) {
    int v = ((crc >>> 8) ^ (val & 0xFF)) << 8;
    for (int i = 0; i < 8; i++) {
      v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((crc << 8) & 0xFFFF) ^ v;
  }

  private static void initFullSchema(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_character_mutes("
              + "character_id INTEGER PRIMARY KEY, mute_until INTEGER NOT NULL, "
              + "updated_at INTEGER NOT NULL, updated_by TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_friend_relation("
              + "character_id INTEGER NOT NULL, target_name TEXT NOT NULL, "
              + "relation_type TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', "
              + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, target_name))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_guild("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id TEXT UNIQUE NOT NULL, "
              + "promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER NOT NULL DEFAULT 0, "
              + "level INTEGER NOT NULL DEFAULT 1, capacity INTEGER NOT NULL DEFAULT 20, "
              + "novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0, "
              + "notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '', "
              + "notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_member("
              + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, grade TEXT NOT NULL, "
              + "title TEXT NOT NULL DEFAULT '', memo TEXT NOT NULL DEFAULT '', "
              + "joined_at INTEGER NOT NULL DEFAULT 0, contribution INTEGER NOT NULL DEFAULT 0, "
              + "coin INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_application("
              + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
              + "memo TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL DEFAULT 0, "
              + "PRIMARY KEY(guild_id, character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_invitation("
              + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
              + "inviter_id INTEGER NOT NULL, created_at INTEGER NOT NULL DEFAULT 0, "
              + "PRIMARY KEY(guild_id, character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_novice_guild("
              + "character_id INTEGER PRIMARY KEY, state TEXT, updated_at INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT, source TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_identity("
              + "character_id INTEGER, player_serial INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(ClassType INTEGER, Id TEXT)");
      st.execute("INSERT OR REPLACE INTO ClassInfo(ClassType, Id) VALUES(1, 'WARRIOR')");
      st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Sector("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, _parent_table TEXT, _parent_row_id TEXT, _ordinal INTEGER)");
      st.execute("INSERT OR REPLACE INTO StageInfo(row_id, Id) VALUES(1, 'TownA')");
      st.execute(
          "INSERT OR REPLACE INTO Sector(row_id, Id, _parent_table, _parent_row_id, _ordinal)"
              + " VALUES(1, 'S1', 'StageInfo', '1', 0)");
      st.execute(
          "INSERT OR REPLACE INTO guild_rule(key,value,source) VALUES"
              + "('novice_leave_level','20','t'),('novice_join_level','1','t'),"
              + "('novice_master','NPC','t'),('novice_name','Novice','t'),"
              + "('MaxApplicantCount','5','t'),('DefaultMaxGuildMember','20','t'),"
              + "('GuildCreatableLevel','15','t'),('CostToCreateGuild','100','t'),"
              + "('MaxGuildIdLength','24','t'),('MaxPromotion','64','t')");
    }
  }

  private static void insertAccount(Database db, long id, String login) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement("INSERT INTO account(id,login,password_hash,publisher) VALUES(?,?,'h','t')")) {
      ps.setLong(1, id);
      ps.setString(2, login);
      ps.executeUpdate();
    }
  }

  private static void insertCharacter(Database db, int id, long accId, int slot, String name)
      throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
                    + " VALUES(?,?,?,?,1,60,100000,1000)")) {
      ps.setInt(1, id);
      ps.setLong(2, accId);
      ps.setInt(3, slot);
      ps.setString(4, name);
      ps.executeUpdate();
    }
  }

  private static void insertMute(Database db, long charId, long until) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT OR REPLACE INTO p9_character_mutes(character_id,mute_until,updated_at,updated_by)"
                    + " VALUES(?,?,?,'gm')")) {
      ps.setLong(1, charId);
      ps.setLong(2, until);
      ps.setLong(3, AdminSupport.now());
      ps.executeUpdate();
    }
  }

  private static void insertBlock(Database db, long blockerId, String targetName) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT OR REPLACE INTO p12_friend_relation"
                    + "(character_id,target_name,relation_type,memo,updated_at) VALUES(?,?,'BLOCKED','',?)")) {
      ps.setLong(1, blockerId);
      ps.setString(2, targetName);
      ps.setLong(3, AdminSupport.now());
      ps.executeUpdate();
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps = c.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void closeAll(GameContext ctx, List<Session> sessions) {
    for (Session s : sessions) {
      ((EmbeddedChannel) s.channel()).finishAndReleaseAll();
    }
    if (ctx != null) {
      ctx.close();
    }
  }

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("L074 接线回归断言失败: " + label);
    }
    assertions++;
  }

  private static void deleteRecursively(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // 临时目录清理尽力而为
        }
      });
    } catch (Exception ignored) {
      // 临时目录清理尽力而为
    }
  }
}
