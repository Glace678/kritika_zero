/* 【模块职责】实弹复现主聊天 6 频道安全对照、外围社交通道禁言/黑名单绕过（VULN-C01/VULN-C02），并验证 L074_SocialEnforcementGuard 全场景阻断、正常放行与 Fail-Closed 语义。
 * 【上游入口与下游输出】独立 main 入口在隔离临时 SQLite 库中驱动 ChatSync、MailService、P12FriendMentorService、PartyRuntimeService、TradeTransactionService、GuildDao、RaidInstanceService 与 L074_SocialEnforcementGuard。
 * 【线程模型与不变量】主线程同步推进 EmbeddedChannel 与数据库断言，测试结束清理临时目录与全局 PartyMemberResolver，绝不触碰真实数据库或存量代码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后直接执行本类 main 方法，确认全部断言通过且零残留临时文件。
 */
package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.ChatSync;
import org.jfzr.economy.ChatSync.Channel;
import org.jfzr.economy.ChatSync.ChatRequest;
import org.jfzr.economy.ChatSync.Status;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.redteam.guards.L074_SocialEnforcementGuard;
import org.jfzr.redteam.guards.L074_SocialEnforcementGuard.Decision;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L074_ChatWhisperChannelFuzzTest_PR1343 {
  private static int assertions;

  private L074_ChatWhisperChannelFuzzTest_PR1343() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l074_social_guard_fuzz_");
    try {
      testMainChatSixChannelsControl(tempDir);
      testMutedBypassReproductionAndGuard(tempDir);
      testBlockedBypassReproductionAndGuard(tempDir);
      testNormalAllowAndFailClosedEdges(tempDir);
      System.out.println(
          "PASS: L074_ChatWhisperChannelFuzzTest (assertions=" + assertions + ")");
    } finally {
      ChatSync.setPartyResolver(null);
      deleteRecursively(tempDir);
    }
  }

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("L074 断言失败: " + label);
    }
    assertions++;
  }

  private static void initFullSchema(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_character_mutes("
              + "character_id INTEGER PRIMARY KEY, "
              + "mute_until INTEGER NOT NULL, "
              + "updated_at INTEGER NOT NULL, "
              + "updated_by TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_friend_relation("
              + "character_id INTEGER NOT NULL, "
              + "target_name TEXT NOT NULL, "
              + "relation_type TEXT NOT NULL, "
              + "memo TEXT NOT NULL DEFAULT '', "
              + "updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY (character_id, target_name))");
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
              + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
              + "grade TEXT NOT NULL, title TEXT NOT NULL DEFAULT '', "
              + "memo TEXT NOT NULL DEFAULT '', joined_at INTEGER NOT NULL DEFAULT 0, "
              + "contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0)");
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
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT, source TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_identity("
              + "character_id INTEGER, player_serial INTEGER)");
      st.execute(
          "INSERT OR REPLACE INTO guild_rule(key,value,source) VALUES"
              + "('novice_leave_level','20','test'),"
              + "('novice_join_level','1','test'),"
              + "('novice_master','NoviceMasterNPC','test'),"
              + "('novice_name','NoviceGuildDisplay','test'),"
              + "('MaxApplicantCount','5','test'),"
              + "('DefaultMaxGuildMember','20','test'),"
              + "('GuildCreatableLevel','15','test'),"
              + "('CostToCreateGuild','100','test'),"
              + "('MaxGuildIdLength','24','test'),"
              + "('MaxPromotion','64','test')");
    }
  }

  private static void insertAccount(Database db, long accountId, String login) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO account(id,login,password_hash,publisher) VALUES(?,?,'h','t')")) {
      ps.setLong(1, accountId);
      ps.setString(2, login);
      ps.executeUpdate();
    }
  }

  private static void insertCharacter(
      Database db, int charId, long accountId, int slot, String name) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
                    + " VALUES(?,?,?,?,1,60,100000,1000)")) {
      ps.setInt(1, charId);
      ps.setLong(2, accountId);
      ps.setInt(3, slot);
      ps.setString(4, name);
      ps.executeUpdate();
    }
  }

  private static void insertMute(Database db, long charId, long muteUntilSec) throws Exception {
    long now = AdminSupport.now();
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT OR REPLACE INTO p9_character_mutes"
                    + "(character_id,mute_until,updated_at,updated_by) VALUES(?,?,?,'gm')")) {
      ps.setLong(1, charId);
      ps.setLong(2, muteUntilSec);
      ps.setLong(3, now);
      ps.executeUpdate();
    }
  }

  private static void insertBlock(Database db, long blockerCharId, String targetName)
      throws Exception {
    long now = AdminSupport.now();
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT OR REPLACE INTO p12_friend_relation"
                    + "(character_id,target_name,relation_type,memo,updated_at)"
                    + " VALUES(?,?,'BLOCKED','',?)")) {
      ps.setLong(1, blockerCharId);
      ps.setString(2, targetName);
      ps.setLong(3, now);
      ps.executeUpdate();
    }
  }

  private static void insertGuildMemberRow(Database db, long guildId, long charId, String grade)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT OR REPLACE INTO guild_member(character_id,guild_id,grade) VALUES(?,?,?)")) {
      ps.setLong(1, charId);
      ps.setLong(2, guildId);
      ps.setString(3, grade);
      ps.executeUpdate();
    }
  }

  private static Session makeSession(
      SessionManager sm, int charId, long accountId, String accountLogin) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session s = new Session("l074-" + charId, ch, Stage.GAME);
    s.account(accountLogin);
    s.accountId(accountId);
    s.characterId(charId);
    s.playerSerial(5000 + charId);
    s.villageEntry(true);
    s.currentStage("TownA");
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(
        new RoleBusinessFrames.Scene(
            5000 + charId, 1, 1, "TownA", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static void drain(Session... sessions) {
    for (Session s : sessions) {
      ((EmbeddedChannel) s.channel()).runPendingTasks();
    }
  }

  private static void closeSessions(Session... sessions) {
    for (Session s : sessions) {
      ((EmbeddedChannel) s.channel()).finishAndReleaseAll();
    }
  }

  private static void testMainChatSixChannelsControl(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l074_chat_control.db");
    try (Database db = new Database(dbPath.toString())) {
      initFullSchema(db);
      insertAccount(db, 10L, "victim_acc");
      insertAccount(db, 20L, "normal_acc");
      insertAccount(db, 30L, "muted_acc");
      insertAccount(db, 40L, "blocked_acc");
      insertCharacter(db, 101, 10L, 0, "VictimMain");
      insertCharacter(db, 201, 20L, 0, "NormalSender");
      insertCharacter(db, 301, 30L, 0, "MutedMain");
      insertCharacter(db, 302, 30L, 1, "MutedAlt");
      insertCharacter(db, 401, 40L, 0, "BlockedSender");

      insertGuildMemberRow(db, 1L, 101L, "MEMBER");
      insertGuildMemberRow(db, 1L, 201L, "MEMBER");
      insertGuildMemberRow(db, 1L, 301L, "MEMBER");
      insertGuildMemberRow(db, 1L, 302L, "MEMBER");
      insertGuildMemberRow(db, 1L, 401L, "MEMBER");
      insertMute(db, 301L, AdminSupport.now() + 3600L);
      insertBlock(db, 101L, "BlockedSender");

      ChatSync.setPartyResolver(owner -> Set.of(101, 201, 301, 302, 401));
      SessionManager sm = new SessionManager();
      Session victim = makeSession(sm, 101, 10L, "victim_acc");
      Session normal = makeSession(sm, 201, 20L, "normal_acc");
      Session mutedMain = makeSession(sm, 301, 30L, "muted_acc");
      Session mutedAlt = makeSession(sm, 302, 30L, "muted_acc");
      Session blocked = makeSession(sm, 401, 40L, "blocked_acc");
      try {
        assertAllSixChatChannelsAllow(db, sm, normal, victim);
        assertAllSixChatChannelsMuted(db, sm, mutedMain, victim);
        assertAllSixChatChannelsMuted(db, sm, mutedAlt, victim);
        assertAllSixChatChannelsBlocked(db, sm, blocked, victim);
      } finally {
        closeSessions(victim, normal, mutedMain, mutedAlt, blocked);
        ChatSync.setPartyResolver(null);
      }
    }
  }

  private static void assertAllSixChatChannelsAllow(
      Database db, SessionManager sm, Session sender, Session victim) {
    AtomicInteger victimHits = new AtomicInteger();
    ChatSync.ChannelDelivery sink =
        (peer, ch, name, text, design) -> {
          if (peer.characterId() == victim.characterId()) {
            victimHits.incrementAndGet();
          }
        };
    for (Channel ch : List.of(Channel.GLOBAL, Channel.VILLAGE, Channel.PARTY, Channel.GUILD)) {
      var res = ChatSync.sendChat(db, sm, sender, new ChatRequest(ch, "", "hello-" + ch, ""), sink);
      drain(sender, victim);
      check(res.status() == Status.OK, "正常玩家 " + ch + " 应放行");
    }
    var wRes =
        ChatSync.sendChat(
            db, sm, sender, new ChatRequest(Channel.WHISPER, "VictimMain", "hi-whisper", ""), sink);
    drain(sender, victim);
    check(wRes.status() == Status.OK, "正常玩家 WHISPER 应放行");
    check(victimHits.get() == 5, "正常玩家前 5 频道均应送达目标");

    AtomicInteger megaVictimHits = new AtomicInteger();
    Packet megaPkt = ChatSync.encodeUseMegaphone(0, 0, "hello-mega", "");
    var mRes =
        ChatSync.handleUseMegaphone(
            db,
            sm,
            sender,
            megaPkt,
            (s, tab, slot) -> true,
            (peer, pkt) -> {
              if (peer.characterId() == victim.characterId()) {
                megaVictimHits.incrementAndGet();
              }
            });
    drain(sender, victim);
    check(mRes.status() == Status.OK && megaVictimHits.get() == 1, "正常玩家 MEGAPHONE 应放行");
  }

  private static void assertAllSixChatChannelsMuted(
      Database db, SessionManager sm, Session mutedSender, Session victim) {
    AtomicInteger victimHits = new AtomicInteger();
    ChatSync.ChannelDelivery sink =
        (peer, ch, name, text, design) -> {
          if (peer.characterId() == victim.characterId()) {
            victimHits.incrementAndGet();
          }
        };
    for (Channel ch : List.of(Channel.GLOBAL, Channel.VILLAGE, Channel.PARTY, Channel.GUILD)) {
      var res =
          ChatSync.sendChat(db, sm, mutedSender, new ChatRequest(ch, "", "muted-" + ch, ""), sink);
      check(res.status() == Status.MUTED, "禁言账号 " + ch + " 应返回 MUTED");
    }
    var wRes =
        ChatSync.sendChat(
            db,
            sm,
            mutedSender,
            new ChatRequest(Channel.WHISPER, "VictimMain", "muted-whisper", ""),
            sink);
    check(wRes.status() == Status.MUTED, "禁言账号 WHISPER 应返回 MUTED");

    Packet megaPkt = ChatSync.encodeUseMegaphone(0, 0, "muted-mega", "");
    var mRes =
        ChatSync.handleUseMegaphone(
            db,
            sm,
            mutedSender,
            megaPkt,
            (s, tab, slot) -> true,
            (peer, pkt) -> victimHits.incrementAndGet());
    drain(mutedSender, victim);
    check(mRes.status() == Status.MUTED && victimHits.get() == 0, "禁言账号 MEGAPHONE 应返回 MUTED 且零投递");
  }

  private static void assertAllSixChatChannelsBlocked(
      Database db, SessionManager sm, Session blockedSender, Session victim) {
    AtomicInteger victimHits = new AtomicInteger();
    ChatSync.ChannelDelivery sink =
        (peer, ch, name, text, design) -> {
          if (peer.characterId() == victim.characterId()) {
            victimHits.incrementAndGet();
          }
        };
    for (Channel ch : List.of(Channel.GLOBAL, Channel.VILLAGE, Channel.PARTY, Channel.GUILD)) {
      ChatSync.sendChat(db, sm, blockedSender, new ChatRequest(ch, "", "blk-" + ch, ""), sink);
    }
    var wRes =
        ChatSync.sendChat(
            db,
            sm,
            blockedSender,
            new ChatRequest(Channel.WHISPER, "VictimMain", "blk-whisper", ""),
            sink);
    check(wRes.status() == Status.BLOCKED, "拉黑账号 WHISPER 应返回 BLOCKED");

    Packet megaPkt = ChatSync.encodeUseMegaphone(0, 0, "blk-mega", "");
    ChatSync.handleUseMegaphone(
        db,
        sm,
        blockedSender,
        megaPkt,
        (s, tab, slot) -> true,
        (peer, pkt) -> {
          if (peer.characterId() == victim.characterId()) {
            victimHits.incrementAndGet();
          }
        });
    drain(blockedSender, victim);
    check(victimHits.get() == 0, "拉黑账号在 6 频道中均不得向受害者投递消息");
  }

  private static void testMutedBypassReproductionAndGuard(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l074_vuln_c01_mute_bypass.db");
    try (Database db = new Database(dbPath.toString())) {
      initFullSchema(db);
      insertAccount(db, 10L, "victim_acc");
      insertAccount(db, 30L, "muted_acc");
      insertCharacter(db, 101, 10L, 0, "VictimMain");
      insertCharacter(db, 301, 30L, 0, "MutedMain");
      insertCharacter(db, 302, 30L, 1, "MutedAlt");
      insertMute(db, 301L, AdminSupport.now() + 7200L);

      // 1) VULN-C01-MUTE-BYPASS-MAIL: 存量邮件链路无禁言校验，主号与小号均可发送成功
      MailService mailService = new MailService(db);
      var sentMain =
          mailService.sendMailByTabName(
              301L, "VictimMain", "BypassMail", "muted payload", 0, 0, 0, List.of());
      var sentAlt =
          mailService.sendMailByTabName(
              302L, "VictimMain", "BypassAltMail", "muted alt payload", 0, 0, 0, List.of());
      check(sentMain.mailId() > 0L && sentAlt.mailId() > 0L, "复现 VULN-C01: 被禁言主号/小号绕过邮件发送成功");

      check(
          L074_SocialEnforcementGuard.checkCanSendSocialText(db, 301L) == Decision.DENY_MUTED,
          "守卫应拦截被禁言主号文本发送");
      check(
          L074_SocialEnforcementGuard.checkCanSendSocialText(db, 302L) == Decision.DENY_MUTED,
          "守卫应账号级联查拦截被禁言同账号小号文本发送");
      check(
          L074_SocialEnforcementGuard.checkCanInteract(db, 301L, 101L) == Decision.DENY_MUTED,
          "守卫应拦截被禁言主号向受害者交互");
      check(
          L074_SocialEnforcementGuard.checkCanInteract(db, 302L, 101L) == Decision.DENY_MUTED,
          "守卫应拦截被禁言同账号小号向受害者交互");

      // 2) VULN-C01-MUTE-BYPASS-MENTOR-BOARD: 存量师徒公告板发帖与回复均无禁言校验
      P12WaveStateDao waveDao = new P12WaveStateDao(db);
      long victimPost =
          P12FriendMentorService.postBoard(waveDao, 101L, 0L, "Recruit", "normal post");
      long mutedPost =
          P12FriendMentorService.postBoard(waveDao, 301L, 0L, "SpamTitle", "muted spam post");
      long mutedReply =
          P12FriendMentorService.postBoard(waveDao, 302L, victimPost, "", "muted alt reply");
      check(mutedPost > 0L && mutedReply > 0L, "复现 VULN-C01: 被禁言账号绕过师徒公告板发帖/回复成功");
      check(
          L074_SocialEnforcementGuard.checkCanSendSocialText(db, 301L) == Decision.DENY_MUTED,
          "守卫应阻断师徒公告板发帖禁言绕过");
      check(
          L074_SocialEnforcementGuard.checkCanInteract(db, 302L, 101L) == Decision.DENY_MUTED,
          "守卫应阻断师徒公告板回复禁言绕过");

      // 3) VULN-C01-MUTE-BYPASS-PARTY-TITLE: 存量建队标题无禁言校验
      SessionManager sm = new SessionManager();
      Session mutedLeader = makeSession(sm, 301, 30L, "muted_acc");
      try {
        PartyRuntimeService partyService =
            new PartyRuntimeService(
                sm, new RoomInviteLobbyService(), st -> true, (p, pkt) -> {});
        var created =
            partyService.createParty(
                mutedLeader, "MutedAdTitle", "TownA", 101, "TownA", 1, 4, "", false);
        check(created.status() == PartyModels.Status.OK, "复现 VULN-C01: 被禁言账号绕过组队标题发布成功");
        check(
            L074_SocialEnforcementGuard.checkCanSendSocialText(db, 301L) == Decision.DENY_MUTED,
            "守卫应阻断被禁言账号通过组队标题发布文本");
      } finally {
        closeSessions(mutedLeader);
      }
    }
  }

  private static void testBlockedBypassReproductionAndGuard(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l074_vuln_c02_block_bypass.db");
    try (Database db = new Database(dbPath.toString())) {
      initFullSchema(db);
      insertAccount(db, 10L, "victim_acc");
      insertAccount(db, 40L, "blocked_acc");
      insertCharacter(db, 101, 10L, 0, "VictimMain");
      insertCharacter(db, 102, 10L, 1, "VictimAlt");
      insertCharacter(db, 401, 40L, 0, "BlockedMain");
      insertCharacter(db, 402, 40L, 1, "BlockedAlt");
      insertBlock(db, 101L, "BlockedMain");

      // 1) 邮件绕过黑名单
      MailService mailService = new MailService(db);
      var sentMail =
          mailService.sendMailByTabName(
              401L, "VictimMain", "HarassMail", "blocked payload", 0, 0, 0, List.of());
      check(sentMail.mailId() > 0L, "复现 VULN-C02: 被拉黑账号绕过邮件发送成功");
      check(
          L074_SocialEnforcementGuard.checkCanInteract(db, 401L, 101L) == Decision.DENY_BLOCKED,
          "守卫应阻断被拉黑账号发送邮件");

      // 2) 组队邀请绕过黑名单
      SessionManager sm = new SessionManager();
      Map<Integer, List<Integer>> rxOps = new HashMap<>();
      PartyRuntimeService partyService =
          new PartyRuntimeService(
              sm,
              new RoomInviteLobbyService(),
              st -> true,
              (peer, pkt) ->
                  rxOps.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode()));
      Session blockedLeader = makeSession(sm, 401, 40L, "BlockedMain");
      Session victimSession = makeSession(sm, 101, 10L, "VictimMain");
      try {
        var created =
            partyService.createParty(
                blockedLeader, "PartyRoom", "TownA", 101, "TownA", 1, 4, "", false);
        check(created.status() == PartyModels.Status.OK, "拉黑方创建队伍前置成功");
        var invited = partyService.invite(blockedLeader, "VictimMain");
        check(
            invited.status() == PartyModels.Status.OK
                && !rxOps.getOrDefault(101, List.of()).isEmpty(),
            "复现 VULN-C02: 被拉黑账号绕过组队邀请成功且受害者收到邀请包");
        check(
            L074_SocialEnforcementGuard.checkCanInteract(db, 401L, 101L) == Decision.DENY_BLOCKED,
            "守卫应阻断被拉黑账号发起组队邀请");
      } finally {
        closeSessions(blockedLeader, victimSession);
      }

      // 3) 交易请求黑名单执法（接线后已转为 DEFENDED）
      TradeTransactionService tradeService = new TradeTransactionService(db);
      boolean tradeBlocked = false;
      try {
        tradeService.beginTrade(401L, "VictimMain");
      } catch (IllegalArgumentException ex) {
        tradeBlocked = ex.getMessage() != null && ex.getMessage().contains("social enforcement");
      }
      check(tradeBlocked, "DEFENDED VULN-C02: 被拉黑账号发起交易请求已被守卫拦截");
      check(
          L074_SocialEnforcementGuard.checkCanInteract(db, 401L, 101L) == Decision.DENY_BLOCKED,
          "守卫应阻断被拉黑账号发起交易请求");

      // 4) 公会邀请绕过黑名单
      GuildDao guildDao = new GuildDao(db);
      var guildCreated = guildDao.create(401L, "BlockedGuild", "BlockedMain");
      check(guildCreated.changed(), "拉黑方创建公会前置成功");
      var guildInvite = guildDao.invite(401L, "BlockedGuild", "BlockedMain", "VictimMain");
      check(guildInvite.changed(), "复现 VULN-C02: 被拉黑账号绕过公会邀请成功");
      check(
          L074_SocialEnforcementGuard.checkCanInteract(db, 401L, 101L) == Decision.DENY_BLOCKED,
          "守卫应阻断被拉黑账号发起公会邀请");

      // 5) 团本邀请绕过黑名单
      P12WaveStateDao waveDao = new P12WaveStateDao(db);
      int raidSerial =
          RaidInstanceService.createRaid(waveDao, 401, 40L, "BlockedMain", "RaidRoom", "RgRd01", 3);
      check(raidSerial > 0, "拉黑方创建团本前置成功");
      Map<String, Object> raidInviteOv = new LinkedHashMap<>();
      byte[] inviteBody = new PacketWriter().u64(101L).toByteArray();
      RaidInstanceService.handlePacket(
          waveDao,
          401,
          null,
          new Packet(RaidInstanceService.OP_INVITE_REQUESTER, inviteBody),
          raidInviteOv);
      check(
          Integer.valueOf(1).equals(raidInviteOv.get("Result")),
          "DEFENDED VULN-C02: 被拉黑账号发起团本邀请已被守卫拦截");
      check(
          L074_SocialEnforcementGuard.checkCanInteract(db, 401L, 101L) == Decision.DENY_BLOCKED,
          "守卫应阻断被拉黑账号发起团本邀请");

      // 6) 跨小号账号级黑名单联查
      check(
          L074_SocialEnforcementGuard.checkCanInteract(db, 402L, 102L) == Decision.DENY_BLOCKED,
          "守卫应账号级联查阻断被拉黑小号向受害者小号交互");
      check(
          L074_SocialEnforcementGuard.checkCanSendSocialText(db, 401L) == Decision.ALLOW,
          "仅被拉黑但未禁言账号仍可发表公共社交文本");
    }
  }

  private static void testNormalAllowAndFailClosedEdges(Path tempDir) throws Exception {
    // A) 正常放行、过期禁言、自交互、无效角色 ID 与纯只读不变量
    Path dbPath = tempDir.resolve("l074_normal_and_edges.db");
    try (Database db = new Database(dbPath.toString())) {
      initFullSchema(db);
      insertAccount(db, 10L, "alice_acc");
      insertAccount(db, 20L, "bob_acc");
      insertAccount(db, 30L, "expired_acc");
      insertAccount(db, 40L, "muted_self_acc");
      insertCharacter(db, 101, 10L, 0, "Alice");
      insertCharacter(db, 201, 20L, 0, "Bob");
      insertCharacter(db, 301, 30L, 0, "ExpiredMute");
      insertCharacter(db, 401, 40L, 0, "MutedSelf");
      insertMute(db, 301L, AdminSupport.now() - 60L);
      insertMute(db, 401L, AdminSupport.now() + 3600L);

      long tablesBefore = scalarLong(db, "SELECT COUNT(*) FROM sqlite_master");
      long dataVerBefore = scalarLong(db, "PRAGMA data_version");

      check(
          L074_SocialEnforcementGuard.checkCanSendSocialText(db, 101L) == Decision.ALLOW,
          "正常玩家文本发送应返回 ALLOW");
      check(
          L074_SocialEnforcementGuard.checkCanInteract(db, 101L, 201L) == Decision.ALLOW,
          "正常未禁言/未拉黑玩家跨通道交互应返回 ALLOW");
      check(
          L074_SocialEnforcementGuard.checkCanSendSocialText(db, 301L) == Decision.ALLOW,
          "已过期禁言玩家文本发送应返回 ALLOW");
      check(
          L074_SocialEnforcementGuard.checkCanInteract(db, 301L, 101L) == Decision.ALLOW,
          "已过期禁言玩家交互应返回 ALLOW");

      // 自交互边界
      check(
          L074_SocialEnforcementGuard.checkCanInteract(db, 101L, 101L) == Decision.ALLOW,
          "未禁言玩家自交互应返回 ALLOW");
      check(
          L074_SocialEnforcementGuard.checkCanInteract(db, 401L, 401L) == Decision.DENY_MUTED,
          "被禁言玩家自交互仍应返回 DENY_MUTED");

      // 无效入参与不存在的角色 ID -> Fail-Closed
      check(
          L074_SocialEnforcementGuard.checkCanSendSocialText(null, 101L) == Decision.DENY_DB_ERROR,
          "db==null 应 Fail-Closed 返回 DENY_DB_ERROR");
      check(
          L074_SocialEnforcementGuard.checkCanInteract(null, 101L, 201L) == Decision.DENY_DB_ERROR,
          "交互校验 db==null 应返回 DENY_DB_ERROR");
      check(
          L074_SocialEnforcementGuard.checkCanSendSocialText(db, 0L) == Decision.DENY_DB_ERROR,
          "senderCharId<=0 应返回 DENY_DB_ERROR");
      check(
          L074_SocialEnforcementGuard.checkCanInteract(db, 101L, -5L) == Decision.DENY_DB_ERROR,
          "targetCharId<=0 应返回 DENY_DB_ERROR");
      check(
          L074_SocialEnforcementGuard.checkCanSendSocialText(db, 999999L) == Decision.DENY_DB_ERROR,
          "不存在的 senderCharId 应 Fail-Closed 返回 DENY_DB_ERROR");
      check(
          L074_SocialEnforcementGuard.checkCanInteract(db, 101L, 999999L) == Decision.DENY_DB_ERROR,
          "不存在的 targetCharId 应 Fail-Closed 返回 DENY_DB_ERROR");

      long tablesAfter = scalarLong(db, "SELECT COUNT(*) FROM sqlite_master");
      long dataVerAfter = scalarLong(db, "PRAGMA data_version");
      check(
          tablesBefore == tablesAfter && dataVerBefore == dataVerAfter,
          "守卫全过程必须纯只读，不得创建表或修改数据库");
    }

    // B) 表未初始化 -> Fail-Closed
    Path uninitPath = tempDir.resolve("l074_uninit.db");
    try (Database uninitDb = new Database(uninitPath.toString())) {
      check(
          L074_SocialEnforcementGuard.checkCanSendSocialText(uninitDb, 101L)
              == Decision.DENY_DB_ERROR,
          "空库未初始化表时文本校验应 Fail-Closed 返回 DENY_DB_ERROR");
      check(
          L074_SocialEnforcementGuard.checkCanInteract(uninitDb, 101L, 201L)
              == Decision.DENY_DB_ERROR,
          "空库未初始化表时交互校验应 Fail-Closed 返回 DENY_DB_ERROR");
    }

    // C) Database 已关闭异常 -> Fail-Closed
    Path closedPath = tempDir.resolve("l074_closed.db");
    Database closedDb = new Database(closedPath.toString());
    initFullSchema(closedDb);
    closedDb.close();
    check(
        L074_SocialEnforcementGuard.checkCanSendSocialText(closedDb, 101L)
            == Decision.DENY_DB_ERROR,
        "Database 已关闭时文本校验应 Fail-Closed 返回 DENY_DB_ERROR");
    check(
        L074_SocialEnforcementGuard.checkCanInteract(closedDb, 101L, 201L)
            == Decision.DENY_DB_ERROR,
        "Database 已关闭时交互校验应 Fail-Closed 返回 DENY_DB_ERROR");

    // D) SQLite 锁超时（BEGIN EXCLUSIVE 持有排他锁导致 SQLITE_BUSY）-> Fail-Closed
    Path lockPath = tempDir.resolve("l074_lock_timeout.db");
    try (Database lockDb = new Database(lockPath.toString())) {
      initFullSchema(lockDb);
      insertAccount(lockDb, 10L, "lock_a");
      insertCharacter(lockDb, 101, 10L, 0, "LockA");
      try (Connection rawConn = DriverManager.getConnection("jdbc:sqlite:" + lockPath);
          Statement st = rawConn.createStatement()) {
        st.execute("PRAGMA journal_mode=DELETE");
        st.execute("BEGIN EXCLUSIVE");
        try {
          check(
              L074_SocialEnforcementGuard.checkCanSendSocialText(lockDb, 101L)
                  == Decision.DENY_DB_ERROR,
              "SQLite 排他锁超时时应 Fail-Closed 返回 DENY_DB_ERROR");
        } finally {
          st.execute("ROLLBACK");
        }
      }
    }
  }

  private static long scalarLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "标量查询无结果: " + sql);
      return rs.getLong(1);
    }
  }

  private static void deleteRecursively(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream
          .sorted(java.util.Comparator.reverseOrder())
          .forEach(
              p -> {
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
