// 【模块职责】回归验证公会邀请、接受邀请复核、申请列表查询与 48053 推送统一收口至 RECRUIT 细粒度权限。
// 【上游入口与下游输出】驱动 GuildDao 与 GuildHandler/GuildApplications，在独立临时 SQLite 与 EmbeddedChannel 上校验落库状态与出站帧。
// 【线程模型与不变量】单线程隔离临时库运行，不触碰真实存档；覆盖默认缺省、副会长撤销(0)与普通成员授权(4)三组对照矩阵。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 GuildInvitations、GuildDao 权限桥接或 GuildApplications 后必须复跑本回归。
package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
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

public final class GuildRecruitAuthorityUnificationRegression {
  private static final long GUILD_OID = 901L;
  private static final String GUILD_ID = "RecruitGuild";

  private GuildRecruitAuthorityUnificationRegression() {}

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static int invitationCount(Database db, long guildId, long characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement query = conn.prepareStatement(
            "SELECT count(*) FROM guild_invitation WHERE guild_id=? AND character_id=?")) {
      query.setLong(1, guildId);
      query.setLong(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        require(rows.next(), "missing invitation count");
        return rows.getInt(1);
      }
    }
  }

  private static void setRecruitMask(Database db, int mask) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO guild_management_authority(guild_id,authority_key,granted_mask,updated_at)"
                + " VALUES(?,?,?,1)"
                + " ON CONFLICT(guild_id,authority_key) DO UPDATE SET granted_mask=excluded.granted_mask")) {
      ps.setLong(1, GUILD_OID);
      ps.setString(2, GuildDao.AUTH_KEY_RECRUIT);
      ps.setInt(3, mask);
      ps.executeUpdate();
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

  private static void sendGuild(
      GuildHandler handler, Session session, int opcode, Map<String, Object> fields) {
    byte[] encoded = GuildCodec.encode(opcode, fields);
    boolean handled = handler.handle(session, opcode, Arrays.copyOf(encoded, encoded.length + 3));
    require(handled, "guild opcode " + opcode + " not handled");
  }

  private static Map<String, Object> firstDecoded(List<Packet> packets, int opcode) {
    Packet pkt = packets.stream().filter(p -> p.opcode() == opcode).findFirst()
        .orElseThrow(() -> new AssertionError("missing packet opcode " + opcode));
    return GuildCodec.decode(opcode, pkt.body()).values();
  }

  private static long countOpcode(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).count();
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
        "INSERT INTO ClassInfo VALUES(1,1,'WARRIOR','')",
        "INSERT INTO account(id,login,password_hash) VALUES(1,'recruit-reg','x')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES"
            + "(10,1,0,'MasterChar',1,99,0,500000),"
            + "(11,1,1,'ManagerChar',1,99,0,500000),"
            + "(12,1,2,'NormalChar',1,99,0,500000),"
            + "(20,1,3,'ApplicantA',1,99,0,500000),"
            + "(21,1,4,'ApplicantB',1,99,0,500000),"
            + "(22,1,5,'ApplicantC',1,99,0,500000),"
            + "(30,1,6,'TargetA',1,99,0,500000),"
            + "(31,1,7,'TargetB',1,99,0,500000),"
            + "(32,1,8,'TargetC',1,99,0,500000)",
        "INSERT INTO guild_rule VALUES"
            + "('novice_leave_level','20','test'),"
            + "('novice_join_level','1','test'),"
            + "('MaxGuildIdLength','24','test'),"
            + "('MaxPromotion','80','test'),"
            + "('DefaultMaxGuildMember','20','test'),"
            + "('MaxApplicantCount','10','test')",
        "INSERT INTO game_guild VALUES(901,'RecruitGuild','Promo',10,1,20,0,0,'','','MasterChar',0)",
        "INSERT INTO guild_member VALUES"
            + "(10,901,'MASTER','','',0,0,0),"
            + "(11,901,'MANAGER','','',0,0,0),"
            + "(12,901,'NORMAL','','',0,0,0)")) {
      execSql(db, sql);
    }
  }

  private static void verifyDefaultWithoutAuthorityRow(
      Database db, GuildHandler handler, GuildDao dao,
      Session master, Session manager, Session normal, Session applicantA) throws Exception {
    // 1. Table absent: MASTER/MANAGER allowed, NORMAL denied.
    sendGuild(handler, applicantA, 38596,
        GuildSync.m("TargetGuildID", GUILD_ID, "Memo", "HelloDefault", "OidGuild", GUILD_OID));
    require(((Number) firstDecoded(drainFrames(applicantA), 59755).get("Result")).longValue() == 0L,
        "default: applicantA apply must succeed");
    require(countOpcode(drainFrames(master), 48053) == 1L, "default: MASTER receives 48053");
    require(countOpcode(drainFrames(manager), 48053) == 1L, "default: MANAGER receives 48053");
    require(drainFrames(normal).isEmpty(), "default: NORMAL must not receive 48053");

    verifyApplicantsQuery(handler, master, 0L, 1);
    verifyApplicantsQuery(handler, manager, 0L, 1);
    verifyApplicantsQuery(handler, normal, 1L, 0);

    var masterInvite = dao.invite(10, GUILD_ID, "MasterChar", "TargetC");
    require(masterInvite.result() == 0 && masterInvite.changed(), "default: MASTER invite succeeds");
    var managerInvite = dao.invite(11, GUILD_ID, "ManagerChar", "TargetA");
    require(managerInvite.result() == 0 && managerInvite.changed(), "default: MANAGER invite succeeds");
    var normalInvite = dao.invite(12, GUILD_ID, "NormalChar", "TargetB");
    require(normalInvite.result() == 5 && !normalInvite.changed(), "default: NORMAL invite returns 5");

    // 2. Table present but no RECRUIT row: same default semantics.
    execSql(db, "CREATE TABLE IF NOT EXISTS guild_management_authority("
        + "guild_id INTEGER NOT NULL, authority_key TEXT NOT NULL,"
        + "granted_mask INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
        + "PRIMARY KEY(guild_id, authority_key))");
    require(dao.hasAuthority(GUILD_OID, 10, GuildDao.AUTH_KEY_RECRUIT, true),
        "no-row: MASTER has RECRUIT");
    require(dao.hasAuthority(GUILD_OID, 11, GuildDao.AUTH_KEY_RECRUIT, true),
        "no-row: MANAGER has RECRUIT");
    require(!dao.hasAuthority(GUILD_OID, 12, GuildDao.AUTH_KEY_RECRUIT, true),
        "no-row: NORMAL lacks RECRUIT");
    System.out.println("PASS Case 1: default RECRUIT behavior (missing table & missing row)");
  }

  private static void verifyManagerRevoked(
      Database db, GuildHandler handler, GuildDao dao,
      Session master, Session manager, Session normal, Session applicantB) throws Exception {
    require(invitationCount(db, GUILD_OID, 30) == 1,
        "precondition: pending invitation from MANAGER to TargetA exists");
    setRecruitMask(db, 0);

    // Revoked MANAGER invite returns 5.
    var revokedInvite = dao.invite(11, GUILD_ID, "ManagerChar", "TargetB");
    require(revokedInvite.result() == 5 && !revokedInvite.changed(),
        "revoked MANAGER invite must return 5");

    // TargetA accepting legacy invitation from revoked MANAGER returns 5 and deletes invitation.
    var acceptStale = dao.acceptInvite(
        30, GUILD_ID, GUILD_OID, "ManagerChar", 11, "TargetA", true);
    require(acceptStale.result() == 5 && !acceptStale.changed(),
        "acceptInvite after inviter RECRUIT revocation must return 5");
    require(invitationCount(db, GUILD_OID, 30) == 0,
        "stale guild_invitation row must be deleted on acceptInvite denial");
    require(dao.current(30) == null, "TargetA must not join guild on revoked invitation");

    // Revoked MANAGER applicants query returns Result=1 and empty list.
    verifyApplicantsQuery(handler, manager, 1L, 0);
    verifyApplicantsQuery(handler, master, 0L, 1);

    // New application pushes 48053 to MASTER only, not to revoked MANAGER or NORMAL.
    drainFrames(master);
    drainFrames(manager);
    drainFrames(normal);
    sendGuild(handler, applicantB, 38596,
        GuildSync.m("TargetGuildID", GUILD_ID, "Memo", "HelloRevoked", "OidGuild", GUILD_OID));
    require(((Number) firstDecoded(drainFrames(applicantB), 59755).get("Result")).longValue() == 0L,
        "applicantB apply must succeed");
    require(countOpcode(drainFrames(master), 48053) == 1L, "revoked: MASTER still receives 48053");
    require(drainFrames(manager).isEmpty(), "revoked MANAGER must not receive 48053");
    require(drainFrames(normal).isEmpty(), "ungranted NORMAL must not receive 48053");
    System.out.println("PASS Case 2: MANAGER RECRUIT revoked (granted_mask=0)");
  }

  private static void verifyNormalGranted(
      Database db, GuildHandler handler, GuildDao dao,
      Session master, Session manager, Session normal, Session applicantC) throws Exception {
    setRecruitMask(db, GuildDao.AUTH_MASK_NORMAL);

    // Granted NORMAL can invite and target can acceptInvite.
    var normalInvite = dao.invite(12, GUILD_ID, "NormalChar", "TargetB");
    require(normalInvite.result() == 0 && normalInvite.changed(),
        "granted NORMAL invite must return 0");
    var acceptNormal = dao.acceptInvite(
        31, GUILD_ID, GUILD_OID, "NormalChar", 12, "TargetB", true);
    require(acceptNormal.result() == 0 && acceptNormal.changed(),
        "acceptInvite from granted NORMAL must return 0");
    require(dao.current(31) != null && dao.current(31).oid() == GUILD_OID,
        "TargetB must join guild after accepting granted NORMAL invite");

    // Granted NORMAL can query applicants (Result=0, full list of 2); MANAGER denied.
    verifyApplicantsQuery(handler, normal, 0L, 2);
    verifyApplicantsQuery(handler, manager, 1L, 0);

    // New application pushes 48053 to MASTER and granted NORMAL, not MANAGER.
    drainFrames(master);
    drainFrames(manager);
    drainFrames(normal);
    sendGuild(handler, applicantC, 38596,
        GuildSync.m("TargetGuildID", GUILD_ID, "Memo", "HelloGranted", "OidGuild", GUILD_OID));
    require(((Number) firstDecoded(drainFrames(applicantC), 59755).get("Result")).longValue() == 0L,
        "applicantC apply must succeed");
    require(countOpcode(drainFrames(master), 48053) == 1L, "granted: MASTER receives 48053");
    require(countOpcode(drainFrames(normal), 48053) == 1L, "granted: NORMAL receives 48053");
    require(drainFrames(manager).isEmpty(), "granted=4: MANAGER must not receive 48053");
    System.out.println("PASS Case 3: NORMAL RECRUIT granted (granted_mask=4)");
  }

  private static void verifyApplicantsQuery(
      GuildHandler handler, Session viewer, long expectedResult, int expectedSize) {
    drainFrames(viewer);
    sendGuild(handler, viewer, 41007, GuildSync.m("GuildId", GUILD_ID));
    Map<String, Object> reply = firstDecoded(drainFrames(viewer), 48053);
    long actualResult = ((Number) reply.get("Result")).longValue();
    require(actualResult == expectedResult,
        "applicants query Result expected " + expectedResult + " got " + actualResult);
    List<?> rows = (List<?>) reply.get("ApplicantList");
    require(rows != null && rows.size() == expectedSize,
        "applicants query size expected " + expectedSize + " got " + (rows == null ? -1 : rows.size()));
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-recruit-auth-reg-");
    var cfg = new ServerConfig("127.0.0.1", 39148, 39146, 39145,
        dir.resolve("recruit.db").toString(), dir.toString(), ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "OK", "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15,
        false, "", SoloBalance.VANILLA);
    try (var db = new Database(cfg.databasePath())) {
      seedFixture(dir, db);
      try (var ctx = new GameContext(cfg, db, WaveSpawner.prepareResourceRoot(dir.toString()))) {
        var handler = new GuildHandler(ctx);
        var dao = new GuildDao(db);
        Session master = onlineSession(ctx, "master", 10);
        Session manager = onlineSession(ctx, "manager", 11);
        Session normal = onlineSession(ctx, "normal", 12);
        Session applicantA = onlineSession(ctx, "applicantA", 20);
        Session applicantB = onlineSession(ctx, "applicantB", 21);
        Session applicantC = onlineSession(ctx, "applicantC", 22);

        verifyDefaultWithoutAuthorityRow(db, handler, dao, master, manager, normal, applicantA);
        verifyManagerRevoked(db, handler, dao, master, manager, normal, applicantB);
        verifyNormalGranted(db, handler, dao, master, manager, normal, applicantC);
        System.out.println("PASS: GuildRecruitAuthorityUnificationRegression");
      }
    } finally {
      Files.walk(dir).sorted(java.util.Comparator.reverseOrder())
          .forEach(p -> p.toFile().delete());
    }
  }
}
