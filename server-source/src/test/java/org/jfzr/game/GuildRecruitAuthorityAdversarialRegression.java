// 【模块职责】对抗回归公会 RECRUIT 权限矩阵在邀请、接受邀请、申请列表查询与推送全链路的收口行为。
// 【上游入口与下游输出】使用临时 SQLite 与 EmbeddedChannel 驱动 GuildDao 与 GuildHandler；校验 14307/2091/48053/59755/30280/63803 回包与落库状态。
// 【线程模型与不变量】主线程顺序驱动虚拟会话并排空出站帧；不触碰真实存档，只读权限校验绝不建表。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 RECRUIT 权限矩阵、邀请复核或申请推送规则时同步更新本回归。
package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildRecruitAuthorityAdversarialRegression {
  private static final long GUILD_OID = 901L;
  private static final String GUILD_ID = "RecruitGuild";

  private GuildRecruitAuthorityAdversarialRegression() {}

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

  private static int queryInt(Database db, String sql) throws Exception {
    try (var conn = db.open();
        var stmt = conn.createStatement();
        var rs = stmt.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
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
    Packet pkt = packets.stream().filter(p -> p.opcode() == opcode).findFirst().orElseThrow(
        () -> new AssertionError("missing packet opcode " + opcode));
    return GuildCodec.decode(opcode, pkt.body()).values();
  }

  private static long countOpcode(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).count();
  }

  private static long num(Map<String, Object> fields, String key) {
    return ((Number) fields.get(key)).longValue();
  }

  private static int listSize(Map<String, Object> fields, String key) {
    Object value = fields.get(key);
    return value instanceof List<?> list ? list.size() : 0;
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
        "INSERT INTO account(id,login,password_hash) VALUES(1,'recruit-auth','x')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES"
            + "(10,1,0,'MasterChar',1,99,0,500000),"
            + "(11,1,1,'ManagerChar',1,99,0,500000),"
            + "(12,1,2,'NormalChar',1,99,0,500000),"
            + "(13,1,3,'InviteeHist',1,99,0,500000),"
            + "(14,1,4,'InviteeDao',1,99,0,500000),"
            + "(15,1,5,'InviteeWire',1,99,0,500000),"
            + "(16,1,6,'ApplicantOne',1,99,0,500000),"
            + "(17,1,7,'ApplicantTwo',1,99,0,500000)",
        "INSERT INTO guild_rule VALUES"
            + "('novice_leave_level','20','test'),('novice_join_level','1','test'),"
            + "('MaxGuildIdLength','16','test'),('MaxPromotion','80','test'),"
            + "('MaxNoticeTitle','60','test'),('MaxNoticeContent','200','test'),"
            + "('GuildCreatableLevel','10','test'),('CostToCreateGuild','1000','test'),"
            + "('DefaultMaxGuildMember','20','test'),('MaxApplicantCount','10','test')",
        "INSERT INTO game_guild VALUES(901,'RecruitGuild','Promo',10,1,20,0,0,"
            + "'NoticeTitle','NoticeBody','MasterChar',0)",
        "INSERT INTO guild_member VALUES"
            + "(10,901,'MASTER','','',0,0,0),"
            + "(11,901,'MANAGER','','',0,0,0),"
            + "(12,901,'NORMAL','','',0,0,0)")) {
      execSql(db, sql);
    }
  }

  private static void verifyCaseADefaultFallback(
      Database db, GuildHandler handler, GuildDao dao,
      Session master, Session manager, Session normal, Session applicantOne) throws Exception {
    require(dao.hasAuthority(GUILD_OID, "MASTER", GuildDao.AUTH_KEY_RECRUIT, true),
        "fallback allows MASTER");
    require(dao.hasAuthority(GUILD_OID, "MANAGER", GuildDao.AUTH_KEY_RECRUIT, true),
        "fallback allows MANAGER");
    require(!dao.hasAuthority(GUILD_OID, "NORMAL", GuildDao.AUTH_KEY_RECRUIT, true),
        "fallback denies NORMAL");
    require(Set.of(10L, 11L).equals(
        dao.authorizedCharacters(GUILD_OID, GuildDao.AUTH_KEY_RECRUIT, true)),
        "fallback authorizedCharacters matches MASTER and MANAGER");
    require(queryInt(db,
        "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='guild_management_authority'")
        == 0, "read-only fallback must not create guild_management_authority table");

    var normalInvite = dao.invite(12L, GUILD_ID, "NormalChar", "InviteeDao");
    require(normalInvite.result() == 5 && !normalInvite.changed(),
        "fallback blocks NORMAL dao.invite");

    sendGuild(handler, applicantOne, 38596,
        GuildSync.m("TargetGuildID", GUILD_ID, "Memo", "HiFallback", "OidGuild", GUILD_OID));
    require(num(firstDecoded(drainFrames(applicantOne), 59755), "Result") == 0L,
        "fallback apply succeeds");
    require(countOpcode(drainFrames(master), 48053) == 1L
        && countOpcode(drainFrames(manager), 48053) == 1L,
        "fallback notifies MASTER and MANAGER");
    require(drainFrames(normal).isEmpty(), "fallback does not notify NORMAL");

    sendGuild(handler, manager, 41007, GuildSync.m("GuildId", GUILD_ID));
    var mgrList = firstDecoded(drainFrames(manager), 48053);
    require(num(mgrList, "Result") == 0L && listSize(mgrList, "ApplicantList") == 1,
        "fallback allows MANAGER 41007");

    sendGuild(handler, normal, 41007, GuildSync.m("GuildId", GUILD_ID));
    var normalList = firstDecoded(drainFrames(normal), 48053);
    require(num(normalList, "Result") == 1L && listSize(normalList, "ApplicantList") == 0,
        "fallback denies NORMAL 41007");

    // Clean application before Case B.
    sendGuild(handler, applicantOne, 54617,
        GuildSync.m("GuildId", GUILD_ID, "OidGuild", GUILD_OID));
    drainFrames(applicantOne);
    drainFrames(master);
    drainFrames(manager);
    drainFrames(normal);
    System.out.println("PASS Case A: missing authority table fallback");
  }

  private static void verifyCaseBRevokeManagerRecruit(
      Database db, GameContext ctx, GuildDao dao,
      Session master, Session manager, Session normal, Session applicantOne) throws Exception {
    // Manager issues historical invite before RECRUIT is revoked.
    var preInvite = dao.invite(11L, GUILD_ID, "ManagerChar", "InviteeHist");
    require(preInvite.result() == 0 && preInvite.changed(),
        "MANAGER invite succeeds before revocation");

    execSql(db, "CREATE TABLE IF NOT EXISTS guild_management_authority("
        + "guild_id INTEGER NOT NULL, authority_key TEXT NOT NULL, "
        + "granted_mask INTEGER NOT NULL, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY(guild_id, authority_key))");
    // Missing RECRUIT row with table present must still fallback to MASTER+MANAGER.
    require(Set.of(10L, 11L).equals(
        dao.authorizedCharacters(GUILD_OID, GuildDao.AUTH_KEY_RECRUIT, true)),
        "missing RECRUIT row keeps default fallback");

    // Revoke MANAGER RECRUIT (granted_mask=1: MASTER only).
    execSql(db, "INSERT INTO guild_management_authority VALUES(901,'RECRUIT',1,100)");

    var blockedInvite = dao.invite(11L, GUILD_ID, "ManagerChar", "InviteeDao");
    require(blockedInvite.result() == 5 && !blockedInvite.changed(),
        "revoked MANAGER dao.invite must return result=5, changed=false");

    var handler = new GuildHandler(ctx);
    sendGuild(handler, manager, 5767, GuildSync.m(
        "GuildId", GUILD_ID, "InviterId", "ManagerChar", "InviteeId", "InviteeDao"));
    require(num(firstDecoded(drainFrames(manager), 14307), "Result") == 5L,
        "revoked MANAGER 5767 must return 14307 Result=5");

    // Historical invite must be rejected on acceptInvite and deleted from guild_invitation.
    var histAccept = dao.acceptInvite(
        13L, GUILD_ID, GUILD_OID, "ManagerChar", 11L, "InviteeHist", true);
    require(histAccept.result() == 5 && !histAccept.changed(),
        "acceptInvite for revoked MANAGER must return result=5, changed=false");
    require(dao.current(13L) == null, "invitee must not join guild after revocation");
    require(queryInt(db,
        "SELECT count(*) FROM guild_invitation WHERE guild_id=901 AND character_id=13") == 0,
        "stale guild_invitation row must be deleted");

    // Revoked MANAGER querying applicants via 41007 gets Result=1 and empty list.
    sendGuild(handler, manager, 41007, GuildSync.m("GuildId", GUILD_ID));
    var mgrList = firstDecoded(drainFrames(manager), 48053);
    require(num(mgrList, "Result") == 1L && listSize(mgrList, "ApplicantList") == 0,
        "revoked MANAGER 41007 must return Result=1 and empty ApplicantList");

    // New apply (38596) and cancel (54617) notify MASTER only, never revoked MANAGER.
    sendGuild(handler, applicantOne, 38596,
        GuildSync.m("TargetGuildID", GUILD_ID, "Memo", "AfterRevoke", "OidGuild", GUILD_OID));
    require(num(firstDecoded(drainFrames(applicantOne), 59755), "Result") == 0L,
        "apply after revoke succeeds");
    require(countOpcode(drainFrames(master), 48053) == 1L, "MASTER receives apply 48053");
    require(drainFrames(manager).isEmpty(), "revoked MANAGER must not receive apply 48053");
    require(drainFrames(normal).isEmpty(), "NORMAL must not receive apply 48053");

    sendGuild(handler, applicantOne, 54617,
        GuildSync.m("GuildId", GUILD_ID, "OidGuild", GUILD_OID));
    require(num(firstDecoded(drainFrames(applicantOne), 30280), "Result") == 0L,
        "cancel after revoke succeeds");
    require(countOpcode(drainFrames(master), 48053) == 1L, "MASTER receives cancel 48053");
    require(drainFrames(manager).isEmpty(), "revoked MANAGER must not receive cancel 48053");

    // MASTER retains RECRUIT even when granted_mask=0.
    execSql(db, "UPDATE guild_management_authority SET granted_mask=0 "
        + "WHERE guild_id=901 AND authority_key='RECRUIT'");
    require(dao.hasAuthority(GUILD_OID, "MASTER", GuildDao.AUTH_KEY_RECRUIT, true)
        && Set.of(10L).equals(dao.authorizedCharacters(GUILD_OID, GuildDao.AUTH_KEY_RECRUIT, true)),
        "MASTER must retain RECRUIT even when granted_mask=0");
    System.out.println("PASS Case B: revoked MANAGER blocked on invite/accept/query/push");
  }

  private static void verifyCaseCGrantNormalRecruit(
      Database db, GameContext ctx, GuildDao dao, Session master, Session manager,
      Session normal, Session inviteeWire, Session applicantTwo) throws Exception {
    // Grant RECRUIT to NORMAL (granted_mask=5: MASTER + NORMAL, MANAGER still revoked).
    execSql(db, "UPDATE guild_management_authority SET granted_mask=5 "
        + "WHERE guild_id=901 AND authority_key='RECRUIT'");

    // Direct DAO invite + acceptInvite by NORMAL.
    var daoInvite = dao.invite(12L, GUILD_ID, "NormalChar", "InviteeDao");
    require(daoInvite.result() == 0 && daoInvite.changed(),
        "granted NORMAL dao.invite must succeed");
    var daoAccept = dao.acceptInvite(
        14L, GUILD_ID, GUILD_OID, "NormalChar", 12L, "InviteeDao", true);
    require(daoAccept.result() == 0 && daoAccept.changed() && dao.current(14L) != null,
        "acceptInvite for granted NORMAL must join guild");

    // Wire-level invite (5767) + accept (30322) by NORMAL.
    var handler = new GuildHandler(ctx);
    sendGuild(handler, normal, 5767, GuildSync.m(
        "GuildId", GUILD_ID, "InviterId", "NormalChar", "InviteeId", "InviteeWire"));
    require(num(firstDecoded(drainFrames(normal), 14307), "Result") == 0L,
        "granted NORMAL 5767 returns Result=0");
    require(num(firstDecoded(drainFrames(inviteeWire), 14307), "Result") == 0L,
        "invitee receives 14307");

    sendGuild(handler, inviteeWire, 30322, GuildSync.m(
        "GuildId", GUILD_ID, "OidGuild", GUILD_OID, "InviterId", "NormalChar",
        "OidInviter", 12L, "InviteeId", "InviteeWire", "Result", 7L));
    require(num(firstDecoded(drainFrames(inviteeWire), 2091), "Result") == 0L
        && dao.current(15L) != null, "wire acceptInvite for granted NORMAL joins guild");
    drainFrames(master);
    drainFrames(manager);
    drainFrames(normal);

    // New applicant triggers 48053 push to MASTER and NORMAL (not revoked MANAGER).
    sendGuild(handler, applicantTwo, 38596,
        GuildSync.m("TargetGuildID", GUILD_ID, "Memo", "ForNormal", "OidGuild", GUILD_OID));
    require(num(firstDecoded(drainFrames(applicantTwo), 59755), "Result") == 0L,
        "applicantTwo apply succeeds");
    require(countOpcode(drainFrames(master), 48053) == 1L
        && countOpcode(drainFrames(normal), 48053) == 1L,
        "MASTER and granted NORMAL receive 48053 push");
    require(drainFrames(manager).isEmpty(), "revoked MANAGER still receives no 48053");

    // Granted NORMAL queries 41007 and approves 33255.
    sendGuild(handler, normal, 41007, GuildSync.m("GuildId", GUILD_ID));
    var normalList = firstDecoded(drainFrames(normal), 48053);
    require(num(normalList, "Result") == 0L && listSize(normalList, "ApplicantList") == 1,
        "granted NORMAL 41007 returns Result=0 with non-empty ApplicantList");

    sendGuild(handler, normal, 33255,
        GuildSync.m("GuildId", GUILD_ID, "OidTargetPlayer", 17L));
    require(num(firstDecoded(drainFrames(normal), 63803), "Result") == 0L
        && dao.current(17L) != null, "granted NORMAL approves applicant into guild");

    // granted_mask=7 authorizes MASTER, MANAGER, and all NORMAL members.
    execSql(db, "UPDATE guild_management_authority SET granted_mask=7 "
        + "WHERE guild_id=901 AND authority_key='RECRUIT'");
    var allAuthorized = dao.authorizedCharacters(GUILD_OID, GuildDao.AUTH_KEY_RECRUIT, true);
    require(allAuthorized.containsAll(Set.of(10L, 11L, 12L)),
        "granted_mask=7 authorizes MASTER, MANAGER, and NORMAL");
    System.out.println("PASS Case C: granted NORMAL full recruit flow");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-recruit-auth-adv-");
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
        Session inviteeWire = onlineSession(ctx, "inviteeWire", 15);
        Session applicantOne = onlineSession(ctx, "applicantOne", 16);
        Session applicantTwo = onlineSession(ctx, "applicantTwo", 17);

        verifyCaseADefaultFallback(db, handler, dao, master, manager, normal, applicantOne);
        verifyCaseBRevokeManagerRecruit(db, ctx, dao, master, manager, normal, applicantOne);
        verifyCaseCGrantNormalRecruit(
            db, ctx, dao, master, manager, normal, inviteeWire, applicantTwo);
        System.out.println("PASS: GuildRecruitAuthorityAdversarialRegression");
      }
    }
  }
}
