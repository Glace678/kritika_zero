// 【模块职责】对抗回归公会文本净化、备注职级上界、无变更短路与申请广播冷却限流。
// 【上游入口与下游输出】使用临时 SQLite 与 EmbeddedChannel 驱动 GuildDao、GuildHandler 与 GuildApplications；验证落库值与 38447/20878/32185/48053/59755 回包。
// 【线程模型与不变量】主线程顺序驱动虚拟会话并排空出站帧；不触碰真实存档或线上配置。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更公会文本长度上限、职级边界或广播冷却窗口时同步更新本回归。
package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildTextAndHierarchyAdversarialRegression {
  private static final String HTML_PAYLOAD = "<script>alert(1)</script><font color='#f00'>";
  private static final String HTML_ESCAPED =
      "&lt;script&gt;alert(1)&lt;/script&gt;&lt;font color='#f00'&gt;";

  private GuildTextAndHierarchyAdversarialRegression() {}

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static Session onlineSession(GameContext ctx, String id, int charId) {
    var session = new Session(id, new EmbeddedChannel(), Stage.GAME);
    session.characterId(charId);
    ctx.sessions().add(session);
    return session;
  }

  private static List<Packet> drainFrames(Session session) {
    var channel = (EmbeddedChannel) session.channel();
    channel.runPendingTasks();
    var packets = new ArrayList<Packet>();
    for (Object out = channel.readOutbound(); out != null; out = channel.readOutbound()) {
      var buf = (ByteBuf) out;
      try {
        byte[] frame = new byte[buf.readableBytes()];
        buf.readBytes(frame);
        int opcode = (frame[4] & 255) | ((frame[5] & 255) << 8);
        packets.add(new Packet(opcode, Arrays.copyOfRange(frame, 6, frame.length)));
      } finally {
        buf.release();
      }
    }
    return packets;
  }

  private static void sendGuild(GuildHandler handler, Session session, int opcode,
      Map<String, Object> fields) {
    byte[] encoded = GuildCodec.encode(opcode, fields);
    boolean handled = handler.handle(session, opcode, Arrays.copyOf(encoded, encoded.length + 3));
    require(handled, "guild opcode " + opcode + " not handled");
  }

  private static Map<String, Object> firstDecoded(List<Packet> packets, int opcode) {
    Packet pkt = packets.stream().filter(p -> p.opcode() == opcode).findFirst().orElseThrow(
        () -> new AssertionError("missing packet opcode " + opcode));
    return GuildCodec.decode(opcode, pkt.body()).values();
  }

  private static long countOpcode(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).count();
  }

  private static GuildDao.Member findMember(GuildDao dao, long guildOid, long charId) {
    return dao.members(guildOid).stream()
        .filter(m -> m.character() == charId)
        .findFirst()
        .orElseThrow();
  }

  private static void seedFixture(Path dir, Database db) throws Exception {
    var formula = dir.resolve("Common/Script/Formula");
    Files.createDirectories(formula);
    Files.writeString(formula.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\n"
            + "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 10;\n");
    Files.writeString(formula.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\" }\n"
            + "function CommonStatusInit(actor)\nactor:SetFloat(\"AttackPower\", 100);\nend\n"
            + "function CalculatePlayerStatus(actor)\nactor:SetFloat(\"AttackPower\", 100);\nend\n");
    db.applySchema();
    for (String sql : List.of(
        "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY,guild_id,promotion,"
            + "master_character_id,level,capacity,novice,hidden,notice_title,notice_content,"
            + "notice_writer,notice_time)",
        "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER,"
            + "grade TEXT,title TEXT NOT NULL DEFAULT '',memo TEXT NOT NULL DEFAULT '',"
            + "joined_at INTEGER NOT NULL DEFAULT 0,contribution INTEGER NOT NULL DEFAULT 0,"
            + "coin INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER,character_id INTEGER,"
            + "memo TEXT,created_at INTEGER,PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER,character_id INTEGER,"
            + "inviter_id INTEGER,created_at INTEGER,PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY,"
            + "state TEXT,updated_at INTEGER)",
        "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT,source TEXT)",
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,"
            + "Id TEXT,BaseStatusId TEXT)",
        "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER,"
            + "player_serial INTEGER)",
        "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER,slot TEXT,"
            + "equip_id INTEGER,instance_id INTEGER)",
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,"
            + "character_id INTEGER,equipped INTEGER,item_row_id INTEGER,item_serial INTEGER,"
            + "item_serial_hi INTEGER,grade INTEGER,durability INTEGER,stack_count INTEGER,"
            + "enhance_level INTEGER)",
        "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER,item_def_id TEXT,"
            + "item_level INTEGER,grade INTEGER,attack_power INTEGER,src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER,"
            + "panel_attack_power INTEGER)",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,"
            + "EquipInfo_BaseStatusId TEXT,EquipInfo_MaxDurability TEXT)",
        "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,"
            + "StatusType TEXT,Range TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT,value TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER,"
            + "required_rating REAL)",
        "CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT,status_value REAL,"
            + "vip_step TEXT,step_level INTEGER)",
        "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER,min_point INTEGER,tier TEXT,"
            + "sub INTEGER)",
        "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER,membership_expire INTEGER,"
            + "vip_point INTEGER)",
        "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER,"
            + "status_key TEXT,value INTEGER)",
        "CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY,fatigue INTEGER,"
            + "sp INTEGER,skill TEXT)",
        "CREATE TABLE IF NOT EXISTS p3_guild_level(level INTEGER PRIMARY KEY,threshold INTEGER)",
        "CREATE TABLE IF NOT EXISTS p3_guild_xp(gid INTEGER PRIMARY KEY,xp INTEGER)",
        "INSERT INTO ClassInfo VALUES(1,1,'WARRIOR','')",
        "INSERT INTO stage_combat_power_critical_requirement VALUES(99,100.0)",
        "INSERT INTO stage_combat_power_setting VALUES('percent','100'),('attack_factor','1'),"
            + "('primary_step','1'),('primary_step_bonus','0'),('primary_linear','0'),"
            + "('critical_BaseProbability','0'),('critical_DeltaPerValueDiff','0'),"
            + "('critical_Min','0'),('critical_Max','1')",
        "INSERT INTO account(id,login,password_hash) VALUES(1,'adv-guild','x')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES"
            + "(10,1,0,'MasterChar',1,99,0,500000),"
            + "(11,1,1,'ManagerOne',1,99,0,500000),"
            + "(12,1,2,'ManagerTwo',1,99,0,500000),"
            + "(13,1,3,'NormalChar',1,99,0,500000),"
            + "(14,1,4,'ApplicantA',1,99,0,500000),"
            + "(15,1,5,'ApplicantB',1,99,0,500000),"
            + "(16,1,6,'FounderChar',1,99,0,500000)",
        "INSERT INTO guild_rule VALUES"
            + "('novice_leave_level','20','test'),"
            + "('novice_join_level','1','test'),"
            + "('MaxGuildIdLength','16','test'),"
            + "('MaxPromotion','80','test'),"
            + "('MaxNoticeTitle','60','test'),"
            + "('MaxNoticeContent','200','test'),"
            + "('GuildCreatableLevel','10','test'),"
            + "('CostToCreateGuild','1000','test'),"
            + "('DefaultMaxGuildMember','20','test'),"
            + "('MaxApplicantCount','10','test')",
        "INSERT INTO game_guild VALUES(801,'GuardGuild','InitialPromo',10,1,20,0,0,"
            + "'InitTitle','InitContent','MasterChar',0)",
        "INSERT INTO guild_member VALUES"
            + "(10,801,'MASTER','','master-init',0,0,0),"
            + "(11,801,'MANAGER','','mgr1-init',0,0,0),"
            + "(12,801,'MANAGER','','mgr2-init',0,0,0),"
            + "(13,801,'NORMAL','','normal-init',0,0,0)")) {
      execSql(db, sql);
    }
  }

  private static void verifyCaseAMemoHierarchy(GuildHandler handler, GuildDao dao,
      Session master, Session mgr1, Session mgr2, Session normal) {
    // MANAGER cannot edit MASTER or peer MANAGER memo.
    sendGuild(handler, mgr1, 16180,
        GuildSync.m("GuildId", "GuardGuild", "TargetPlayerID", "MasterChar", "Memo", "pwned"));
    var mgrMasterReply = firstDecoded(drainFrames(mgr1), 38447);
    require(((Number) mgrMasterReply.get("Result")).longValue() == 3L,
        "MANAGER editing MASTER memo must return 3");
    require("".equals(mgrMasterReply.get("Memo")), "rejected 38447 must not echo raw memo");
    require(drainFrames(master).isEmpty(), "rejected memo edit must not broadcast refresh");
    require("master-init".equals(findMember(dao, 801, 10).memo()), "MASTER memo must stay intact");

    sendGuild(handler, mgr1, 16180,
        GuildSync.m("GuildId", "GuardGuild", "TargetPlayerID", "ManagerTwo", "Memo", "pwned"));
    var mgrPeerReply = firstDecoded(drainFrames(mgr1), 38447);
    require(((Number) mgrPeerReply.get("Result")).longValue() == 3L,
        "MANAGER editing peer MANAGER memo must return 3");
    require(drainFrames(mgr2).isEmpty(), "rejected peer edit must not broadcast");
    require("mgr2-init".equals(findMember(dao, 801, 12).memo()), "peer MANAGER memo unchanged");

    // NORMAL cannot edit others, but can edit self.
    var normalOther = dao.edit(13, "GuardGuild", "ManagerOne", "memo", "nope", "");
    require(normalOther.result() == 3 && !normalOther.changed(), "NORMAL cannot edit others");
    var normalSelf = dao.edit(13, "GuardGuild", "NormalChar", "memo", "self-ok", "");
    require(normalSelf.result() == 0 && normalSelf.changed(), "NORMAL can edit self");

    // MASTER can edit MANAGER and NORMAL; MANAGER can edit NORMAL and self.
    require(dao.edit(10, "GuardGuild", "ManagerOne", "memo", "by-master", "").result() == 0,
        "MASTER can edit MANAGER");
    require(dao.edit(10, "GuardGuild", "NormalChar", "memo", "by-master-n", "").result() == 0,
        "MASTER can edit NORMAL");
    require(dao.edit(11, "GuardGuild", "NormalChar", "memo", "by-mgr", "").result() == 0,
        "MANAGER can edit NORMAL");
    require(dao.edit(11, "GuardGuild", "ManagerOne", "memo", "mgr-self", "").result() == 0,
        "MANAGER can edit self");
    drainFrames(master);
    drainFrames(mgr1);
    drainFrames(mgr2);
    drainFrames(normal);

    // Repeating identical memo short-circuits with Result=0, changed=false, no refresh broadcast.
    sendGuild(handler, mgr1, 16180,
        GuildSync.m("GuildId", "GuardGuild", "TargetPlayerID", "NormalChar", "Memo", "by-mgr"));
    var noopReply = firstDecoded(drainFrames(mgr1), 38447);
    require(((Number) noopReply.get("Result")).longValue() == 0L
        && "by-mgr".equals(noopReply.get("Memo")), "no-op memo returns 0 and persisted memo");
    require(drainFrames(master).isEmpty() && drainFrames(normal).isEmpty(),
        "no-op memo must not trigger GuildSync.refreshGuild");
    System.out.println("PASS Case A: memo rank hierarchy and no-op short-circuit");
  }

  private static void verifyCaseBInvalidTextRejection(GuildHandler handler, GuildDao dao,
      Session master, Session mgr1, Session applicant) {
    String huge = "A".repeat(2145);
    String bidi = "safe\u202Ertl";
    String nul = "safe\u0000nul";
    String newline = "line1\nline2";

    for (String bad : List.of(huge, bidi, newline)) {
      sendGuild(handler, master, 16180,
          GuildSync.m("GuildId", "GuardGuild", "TargetPlayerID", "NormalChar", "Memo", bad));
      var memoReply = firstDecoded(drainFrames(master), 38447);
      require(((Number) memoReply.get("Result")).longValue() == 3L
          && "".equals(memoReply.get("Memo")), "bad member memo rejected");
      require(drainFrames(mgr1).isEmpty(), "bad member memo must not broadcast");

      sendGuild(handler, applicant, 38596,
          GuildSync.m("TargetGuildID", "GuardGuild", "Memo", bad, "OidGuild", 801L));
      var appReply = firstDecoded(drainFrames(applicant), 59755);
      require(((Number) appReply.get("Result")).longValue() == 1L, "bad apply memo returns 1");
      require(drainFrames(master).isEmpty() && drainFrames(mgr1).isEmpty(),
          "bad apply memo must not trigger 48053");
    }

    for (String bad : List.of(huge, bidi, nul, newline)) {
      var memoChange = dao.edit(10, "GuardGuild", "NormalChar", "memo", bad, "");
      require(memoChange.result() == 3 && !memoChange.changed(), "bad memo rejected in DAO");

      var titleChange = dao.edit(10, "GuardGuild", "NormalChar", "grade", "NORMAL", bad);
      require(titleChange.result() == 3 && !titleChange.changed(), "bad title rejected");

      var applyChange = dao.apply(14, 801L, "GuardGuild", bad);
      require(applyChange.result() == 1 && !applyChange.changed(), "bad apply memo rejected in DAO");

      var noticeTitle = dao.edit(10, "GuardGuild", "", "notice", bad, "valid body");
      require(noticeTitle.result() == 3 && !noticeTitle.changed(), "bad notice title rejected");

      var promoEdit = dao.edit(10, "GuardGuild", "", "promotion", bad, "");
      require(promoEdit.result() == 3 && !promoEdit.changed(), "bad promotion edit rejected");

      var createRes = dao.create(16, "NewSafeGuild", bad);
      require(createRes.result() == 11 && !createRes.changed(), "bad create promotion returns 11");
    }

    // Notice content rejects huge, bidi, and NUL, but accepts CRLF normalized to LF.
    for (String badContent : List.of(huge, bidi, nul)) {
      var res = dao.edit(10, "GuardGuild", "", "notice", "GoodTitle", badContent);
      require(res.result() == 3 && !res.changed(), "bad notice content rejected");
    }
    var crlfNotice = dao.edit(10, "GuardGuild", "", "notice", "GoodTitle", "Line1\r\nLine2\rLine3");
    require(crlfNotice.result() == 0 && crlfNotice.changed()
        && "Line1\nLine2\nLine3".equals(crlfNotice.guild().noticeContent()),
        "notice_content must normalize CRLF/CR to LF");
    require(dao.applicants(801).isEmpty(), "no invalid application persisted");
    System.out.println("PASS Case B: oversized, bidi, control, and newline text rejection");
  }

  private static void verifyCaseCHtmlEscaping(GuildHandler handler, GuildDao dao,
      Session master, Session mgr1, Session applicant) {
    // Member memo: 16180 -> 38447 and 20947 -> 20878.
    sendGuild(handler, master, 16180,
        GuildSync.m("GuildId", "GuardGuild", "TargetPlayerID", "NormalChar", "Memo", HTML_PAYLOAD));
    var memo38447 = firstDecoded(drainFrames(master), 38447);
    require(((Number) memo38447.get("Result")).longValue() == 0L
        && HTML_ESCAPED.equals(memo38447.get("Memo")),
        "38447 must return escaped member memo");
    require(HTML_ESCAPED.equals(findMember(dao, 801, 13).memo()), "DB member memo escaped");
    drainFrames(mgr1);

    sendGuild(handler, master, 20947, GuildSync.m());
    var memoPackets = drainFrames(master).stream().filter(p -> p.opcode() == 20878).toList();
    boolean foundEscapedMemo = false;
    for (Packet pkt : memoPackets) {
      var list = (List<?>) GuildCodec.decode(20878, pkt.body()).values().get("MemoList");
      for (Object item : list) {
        @SuppressWarnings("unchecked")
        var entry = (Map<String, Object>) item;
        String value = String.valueOf(entry.get("Value"));
        require(!value.contains("<") && !value.contains(">"), "20878 must not contain raw tags");
        if (HTML_ESCAPED.equals(value)) {
          foundEscapedMemo = true;
        }
      }
    }
    require(foundEscapedMemo, "20878 must carry escaped memo");

    // Member title (<= 16 code points): 17947 -> 32185 floating label.
    String rawTitle = "<b>A&B</b>";
    String escapedTitle = "&lt;b&gt;A&amp;B&lt;/b&gt;";
    sendGuild(handler, master, 17947,
        GuildSync.m("GuildId", "GuardGuild", "TargetPlayerId", "NormalChar",
            "Grade", 3L, "Title", rawTitle));
    drainFrames(master);
    drainFrames(mgr1);
    require(escapedTitle.equals(findMember(dao, 801, 13).title()), "DB member title escaped");

    sendGuild(handler, master, 10952,
        GuildSync.m("PlayerId", "NormalChar", "IsNeedOtherPlayerInfo", 0L));
    var floating = firstDecoded(drainFrames(master), 32185);
    @SuppressWarnings("unchecked")
    var playerList = (List<Map<String, Object>>) floating.get("PlayerList");
    @SuppressWarnings("unchecked")
    var labelVal = (Map<String, Object>) playerList.getFirst().get("Value");
    require(escapedTitle.equals(labelVal.get("MemberNickName")),
        "32185 MemberNickName must be escaped");

    // Notice: post-escape length check rejects HTML_PAYLOAD (62 > MaxNoticeTitle=60),
    // accepts shorter HTML title within bound, and keeps repeat edits idempotent.
    var overflowNoticeTitle = dao.edit(10, "GuardGuild", "", "notice", HTML_PAYLOAD, HTML_PAYLOAD);
    require(overflowNoticeTitle.result() == 3 && !overflowNoticeTitle.changed(),
        "notice title exceeding MaxNoticeTitle after HTML escaping must be rejected");
    String rawNoticeTitle = "<script>alert(1)</script>";
    String escapedNoticeTitle = "&lt;script&gt;alert(1)&lt;/script&gt;";
    var noticeRes = dao.edit(10, "GuardGuild", "", "notice", rawNoticeTitle, HTML_PAYLOAD);
    require(noticeRes.result() == 0 && escapedNoticeTitle.equals(noticeRes.guild().noticeTitle())
        && HTML_ESCAPED.equals(noticeRes.guild().noticeContent()), "notice HTML escaped");
    var repeatNotice = dao.edit(
        10, "GuardGuild", "", "notice",
        noticeRes.guild().noticeTitle(), noticeRes.guild().noticeContent());
    require(repeatNotice.result() == 0
        && escapedNoticeTitle.equals(repeatNotice.guild().noticeTitle())
        && HTML_ESCAPED.equals(repeatNotice.guild().noticeContent())
        && repeatNotice.guild().noticeTitle().length() == noticeRes.guild().noticeTitle().length()
        && repeatNotice.guild().noticeContent().length()
            == noticeRes.guild().noticeContent().length(),
        "repeat notice edit must be idempotent without double escaping");

    // 5x '&' expansion rejected on promotion (MaxPromotion=80), while exact bound & valid CJK pass.
    var ampOverflow = dao.edit(10, "GuardGuild", "", "promotion", "&".repeat(17), "");
    require(ampOverflow.result() == 3 && !ampOverflow.changed(),
        "17x '&' expands to 85 > MaxPromotion=80 and must be rejected");
    var ampBoundary = dao.edit(10, "GuardGuild", "", "promotion", "&".repeat(16), "");
    require(ampBoundary.result() == 0 && "&amp;".repeat(16).equals(ampBoundary.guild().promotion()),
        "16x '&' expands to 80 == MaxPromotion and fits");
    var cjkNotice = dao.edit(10, "GuardGuild", "", "notice", "公会公告-2026", "欢迎加入疾风公会，请遵守规则！");
    require(cjkNotice.result() == 0 && "公会公告-2026".equals(cjkNotice.guild().noticeTitle())
        && "欢迎加入疾风公会，请遵守规则！".equals(cjkNotice.guild().noticeContent()),
        "valid Chinese/ASCII/punctuation notice must succeed");

    // NativeWireCodec strict UTF-16LE decoding rejects lone high surrogate instead of U+FFFD.
    byte[] wireWithSurrogate = GuildCodec.encode(16180,
        GuildSync.m("GuildId", "GuardGuild", "TargetPlayerID", "NormalChar", "Memo", "X"));
    wireWithSurrogate[wireWithSurrogate.length - 4] = 0x00;
    wireWithSurrogate[wireWithSurrogate.length - 3] = (byte) 0xD8;
    boolean loneSurrogateRejected = false;
    try {
      GuildCodec.decode(16180, wireWithSurrogate);
    } catch (IllegalArgumentException expected) {
      loneSurrogateRejected = true;
    }
    require(loneSurrogateRejected, "NativeWireCodec must reject lone UTF-16LE surrogate");

    var promoRes = dao.edit(10, "GuardGuild", "", "promotion", HTML_PAYLOAD, "");
    require(promoRes.result() == 0 && HTML_ESCAPED.equals(promoRes.guild().promotion()),
        "promotion edit HTML escaped");
    var created = dao.create(16, "HtmlGuild", HTML_PAYLOAD);
    require(created.result() == 0 && HTML_ESCAPED.equals(created.guild().promotion()),
        "guild create promotion HTML escaped");

    // Application memo: 38596 -> 48053.
    sendGuild(handler, applicant, 38596,
        GuildSync.m("TargetGuildID", "GuardGuild", "Memo", HTML_PAYLOAD, "OidGuild", 801L));
    var app59755 = firstDecoded(drainFrames(applicant), 59755);
    require(((Number) app59755.get("Result")).longValue() == 0L, "HTML apply must succeed");
    var app48053 = firstDecoded(drainFrames(master), 48053);
    @SuppressWarnings("unchecked")
    var appList = (List<Map<String, Object>>) app48053.get("ApplicantList");
    @SuppressWarnings("unchecked")
    var appVal = (Map<String, Object>) appList.getFirst().get("Value");
    require(HTML_ESCAPED.equals(appVal.get("Message")), "48053 Message must be escaped");
    drainFrames(mgr1);
    System.out.println("PASS Case C: HTML escaping verified across DB and 38447/20878/32185/48053");
  }

  private static void verifyCaseDApplicationThrottle(Database db, GameContext ctx,
      GuildHandler handler, GuildDao dao, Session master, Session mgr1, Session normal,
      Session applicantA, Session applicantB) throws Exception {
    drainFrames(master);
    drainFrames(mgr1);
    drainFrames(normal);
    // Cancel previous application from Case C and verify cancel bypasses cooldown.
    sendGuild(handler, applicantA, 54617, GuildSync.m("GuildId", "GuardGuild", "OidGuild", 801L));
    require(((Number) firstDecoded(drainFrames(applicantA), 30280).get("Result")).longValue() == 0L,
        "cancel must succeed");
    require(countOpcode(drainFrames(master), 48053) == 1L
        && countOpcode(drainFrames(mgr1), 48053) == 1L,
        "cancel must immediately notify online MASTER and MANAGER");
    require(drainFrames(normal).isEmpty(), "NORMAL must not receive 48053");

    // Fresh handler so cooldown state starts clean for Case D.
    var freshHandler = new GuildHandler(ctx);
    sendGuild(freshHandler, applicantA, 38596,
        GuildSync.m("TargetGuildID", "GuardGuild", "Memo", "SameMsg", "OidGuild", 801L));
    require(((Number) firstDecoded(drainFrames(applicantA), 59755).get("Result")).longValue() == 0L,
        "first apply succeeds");
    require(countOpcode(drainFrames(master), 48053) == 1L
        && countOpcode(drainFrames(mgr1), 48053) == 1L,
        "first apply notifies MASTER and MANAGER once");
    require(drainFrames(normal).isEmpty(), "NORMAL receives no 48053");

    // Duplicate identical memo -> DAO returns changed=false and 0 new 48053 packets.
    var dupDao = dao.apply(14, 801L, "GuardGuild", "SameMsg");
    require(dupDao.result() == 0 && !dupDao.changed(), "identical apply memo must short-circuit");
    sendGuild(freshHandler, applicantA, 38596,
        GuildSync.m("TargetGuildID", "GuardGuild", "Memo", "SameMsg", "OidGuild", 801L));
    require(((Number) firstDecoded(drainFrames(applicantA), 59755).get("Result")).longValue() == 0L,
        "duplicate same memo returns Result=0");
    require(drainFrames(master).isEmpty() && drainFrames(mgr1).isEmpty(),
        "duplicate same memo must emit 0 new 48053");

    // Alternating memos within cooldown window: DB updates, 59755=0, 0 extra 48053.
    for (String alt : List.of("Alt1", "Alt2", "Alt3")) {
      sendGuild(freshHandler, applicantA, 38596,
          GuildSync.m("TargetGuildID", "GuardGuild", "Memo", alt, "OidGuild", 801L));
      require(((Number) firstDecoded(drainFrames(applicantA), 59755).get("Result")).longValue() == 0L,
          "alternating apply returns Result=0");
    }
    require(drainFrames(master).isEmpty() && drainFrames(mgr1).isEmpty(),
        "alternating memos inside cooldown must emit 0 extra 48053");
    require("Alt3".equals(dao.applicants(801).getFirst().memo()),
        "alternating memos must still persist latest value");

    // Full queue (MaxApplicantCount=1): existing applicant can still update own memo, new one blocked.
    execSql(db, "UPDATE guild_rule SET value='1' WHERE key='MaxApplicantCount'");
    var selfUpdateFull = dao.apply(14, 801L, "GuardGuild", "Alt4");
    require(selfUpdateFull.result() == 0 && selfUpdateFull.changed()
        && "Alt4".equals(dao.applicants(801).getFirst().memo()),
        "existing applicant can update memo even when queue is full");
    var blockedNew = dao.apply(15, 801L, "GuardGuild", "NewComer");
    require(blockedNew.result() == 4 && !blockedNew.changed(),
        "new applicant must be blocked with Result=4 when queue is full");

    // Cooldown expiry and bounded LRU check.
    var apps = new GuildApplications(ctx, dao);
    long t0 = 1_000_000_000L;
    require(apps.allowApplyNotify(801L, 14L, t0), "first notify allowed");
    require(!apps.allowApplyNotify(801L, 14L, t0 + 1_000_000L), "within cooldown throttled");
    require(apps.allowApplyNotify(801L, 14L, t0 + GuildApplications.APPLY_NOTIFY_COOLDOWN_NANOS),
        "after cooldown allowed again");
    for (int i = 0; i < GuildApplications.MAX_NOTIFY_TRACKED + 128; i++) {
      require(apps.allowApplyNotify(900L, i, t0), "bounded LRU accepts new keys without error");
    }
    drainFrames(applicantB);
    System.out.println("PASS Case D: application no-op short-circuit, cooldown throttle, full-queue self-update and bounded LRU");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-text-hierarchy-adv-");
    var cfg = new ServerConfig("127.0.0.1", 39138, 39136, 39135,
        dir.resolve("adv.db").toString(), dir.toString(), ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "OK", "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15,
        false, "", SoloBalance.VANILLA);
    try (var db = new Database(cfg.databasePath())) {
      seedFixture(dir, db);
      try (var ctx = new GameContext(cfg, db, WaveSpawner.prepareResourceRoot(dir.toString()))) {
        var handler = new GuildHandler(ctx);
        var dao = new GuildDao(db);
        Session master = onlineSession(ctx, "master", 10);
        Session mgr1 = onlineSession(ctx, "mgr1", 11);
        Session mgr2 = onlineSession(ctx, "mgr2", 12);
        Session normal = onlineSession(ctx, "normal", 13);
        Session applicantA = onlineSession(ctx, "applicantA", 14);
        Session applicantB = onlineSession(ctx, "applicantB", 15);

        verifyCaseAMemoHierarchy(handler, dao, master, mgr1, mgr2, normal);
        verifyCaseBInvalidTextRejection(handler, dao, master, mgr1, applicantA);
        verifyCaseCHtmlEscaping(handler, dao, master, mgr1, applicantA);
        verifyCaseDApplicationThrottle(db, ctx, handler, dao, master, mgr1, normal,
            applicantA, applicantB);
        System.out.println("PASS: GuildTextAndHierarchyAdversarialRegression");
      }
    }
  }
}
