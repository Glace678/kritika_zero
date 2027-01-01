// 【模块职责】离线验证公会技能学习/续期/过期/重置与公会改名冷却、快照同步及解散清理。
// 【上游入口与下游输出】通过 P12WaveRouter 与 GuildSync 走真实协议编解码和 SQLite 持久化。
// 【线程模型与不变量】每次运行使用独占临时库；关闭前先关闭 P12 批引擎并校验无孤儿记录。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动公会技能或改名逻辑后运行本测试及既有公会回归。
package org.jfzr.game;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildSkillAndRenameRegression {
  private GuildSkillAndRenameRegression() {}

  public static void main(String[] args) throws Exception {
    verifyOpcodeRegistration();
    Path dir = Files.createTempDirectory("guild-skill-rename-");
    try {
      verifySkillLifecycleAndSnapshot(dir);
      verifyRenameCooldownAndBreakup(dir);
      verifyReadOnlyFallbackWithoutLifecycleTables(dir);
    } finally {
      deleteTree(dir);
    }
    System.out.println("PASS GuildSkillAndRenameRegression: 5 routes, lifecycle, rename cooldown, snapshot, breakup");
  }

  private static void verifyOpcodeRegistration() {
    check(GuildExpeditionService.SUPPORTED_OPCODES.size() == 6, "SUPPORTED_OPCODES must stay 6");
    int[] ops = {
      GuildExpeditionService.OP_LEARN_GUILD_SKILL,
      GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION,
      GuildExpeditionService.OP_EXPIRE_GUILD_SKILL,
      GuildExpeditionService.OP_RESET_GUILD_SKILL,
      GuildExpeditionService.OP_CHANGE_GUILD_ID
    };
    for (int op : ops) {
      check(GuildExpeditionService.ADVANCED_GUILD_OPCODES.contains(op),
          "ADVANCED_GUILD_OPCODES must contain op: " + op);
      check(!GuildExpeditionService.SUPPORTED_OPCODES.contains(op), "not in SUPPORTED_OPCODES: " + op);
      check(GuildExpeditionService.supports(op), "supports(op) must be true: " + op);
    }
  }

  private static void verifySkillLifecycleAndSnapshot(Path dir) throws Exception {
    Path dbPath = dir.resolve("skill-lifecycle.db");
    try (Database db = new Database(dbPath.toString())) {
      seedGuildDb(db);
      Session master = session(101, "MasterAcct");
      Session manager = session(102, "ManagerAcct");
      Session normal = session(103, "NormalAcct");
      Session novice = session(104, "NoviceAcct");

      // 非法权限/新手公会/未知技能被拒绝
      dispatchP12(db, normal, 0x3C2D, wstr("GUILD_ATK_01"));
      check(count(db, "SELECT count(*) FROM guild_skill_state WHERE guild_id=10") == 0, "normal cannot learn");
      dispatchP12(db, novice, 0x3C2D, wstr("GUILD_ATK_01"));
      check(count(db, "SELECT count(*) FROM guild_skill_state WHERE guild_id=20") == 0, "novice cannot learn");
      dispatchP12(db, master, 0x3C2D, wstr("UNKNOWN_SKILL"));
      check(count(db, "SELECT count(*) FROM guild_skill_state WHERE guild_id=10") == 0, "unknown skill rejected");

      // 正常学习 Lv1 -> Lv2 (Guild level=3, spPerLevel=1 => totalSp=2, cost=1/lv, maxLevel=2)
      dispatchP12(db, master, 0x3C2D, wstr("GUILD_ATK_01"));
      check(queryInt(db, "SELECT level FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 1,
          "learned level 1");
      dispatchP12(db, manager, 0x3C2D, wstr("GUILD_ATK_01"));
      check(queryInt(db, "SELECT level FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 2,
          "manager learned level 2");
      // 超出 MaxLevel 与 SP 预算被拒绝
      dispatchP12(db, master, 0x3C2D, wstr("GUILD_ATK_01"));
      check(queryInt(db, "SELECT level FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 2,
          "cannot exceed max level");
      dispatchP12(db, master, 0x3C2D, wstr("GUILD_DEF_01"));
      check(count(db, "SELECT count(*) FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_DEF_01'") == 0,
          "cannot exceed SP budget");

      // 验证快照同步与原生 21060 编解码往返
      long expAfterLearn = queryLong(db,
          "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
      check(expAfterLearn > System.currentTimeMillis(), "skill has future expiration");
      verifySnapshotSync(db, 10L, 2, 2, true);

      // 未过期续期：基于当前截止时间累加
      Packet extReply = dispatchP12(db, master, 0x3D31, wstr("GUILD_ATK_01"));
      check(extReply != null && extReply.opcode() == 0xFA99, "0x3D31 emits 0xFA99");
      Map<String, Object> extDecoded = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0x3D31), extReply.body());
      check(Long.valueOf(0L).equals(extDecoded.get("Result")), "extend result=0");
      check("AlphaGuild".equals(extDecoded.get("GuildId")), "extend GuildId");
      check("MasterChar".equals(extDecoded.get("PlayerId")), "extend PlayerId");
      long expAfterExtend = queryLong(db,
          "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
      check(expAfterExtend == expAfterLearn + GuildDao.DEFAULT_SKILL_DURATION_MS,
          "unexpired extend adds on top of existing expiration");
      check(Long.valueOf(SoloGuildProgress.toAppleMicros(expAfterExtend)).equals(extDecoded.get("ExpirationTime")),
          "extend ExpirationTime matches Apple micros");

      // 普通成员续期被拒且返回有效 GuildId/PlayerId
      Packet normalExt = dispatchP12(db, normal, 0x3D31, wstr("GUILD_ATK_01"));
      Map<String, Object> normalExtDec = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0x3D31), normalExt.body());
      check(!Long.valueOf(0L).equals(normalExtDec.get("Result")), "normal extend rejected");
      check("AlphaGuild".equals(normalExtDec.get("GuildId")), "rejected extend keeps GuildId");

      // 未到期时调用 0x5CBC 不误清有效增益
      Packet prematureExpire = dispatchP12(db, master, 0x5CBC, wstr("GUILD_ATK_01"));
      check(prematureExpire != null && prematureExpire.opcode() == 0xBED2 && prematureExpire.bodyLength() == 0,
          "0x5CBC emits empty 0xBED2");
      check(queryInt(db, "SELECT buff_active FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 1,
          "unexpired skill must remain buff_active=1");

      // 模拟已过期：0x5CBC 仅清理已到期技能
      long pastMs = System.currentTimeMillis() - 60_000L;
      exec(db, "UPDATE guild_skill_state SET expiration_time_ms=" + pastMs + " WHERE guild_id=10");
      dispatchP12(db, master, 0x5CBC, wstr("GUILD_ATK_01"));
      check(queryInt(db, "SELECT buff_active FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 0,
          "expired skill cleared to buff_active=0");
      verifySnapshotSync(db, 10L, 2, 2, false);

      // 已过期时调用 0x3D31 从当前时间重新起算并恢复 buff_active=1
      long beforeReExtend = System.currentTimeMillis();
      Packet reExtReply = dispatchP12(db, master, 0x3D31, wstr("GUILD_ATK_01"));
      Map<String, Object> reExtDec = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0x3D31), reExtReply.body());
      check(Long.valueOf(0L).equals(reExtDec.get("Result")), "re-extend result=0");
      long expAfterReExtend = queryLong(db,
          "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
      check(expAfterReExtend >= beforeReExtend + GuildDao.DEFAULT_SKILL_DURATION_MS,
          "expired skill re-extend starts from nowMs");
      check(queryInt(db, "SELECT buff_active FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 1,
          "re-extend reactivates buff_active=1");

      // 技能重置 0x78E9 -> 0x502E：清零并返还 UsedSp，可重新学习
      Packet resetReply = dispatchP12(db, master, 0x78E9, new byte[0]);
      check(resetReply != null && resetReply.opcode() == 0x502E, "0x78E9 emits 0x502E");
      Map<String, Object> resetDec = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0x78E9), resetReply.body());
      check(Long.valueOf(0L).equals(resetDec.get("Result")), "reset result=0");
      var snapAfterReset = SoloGuildProgress.skillSnapshot(db, 10L, System.currentTimeMillis());
      check(snapAfterReset.skills().isEmpty() && snapAfterReset.usedSp() == 0
          && snapAfterReset.skillExpirationTimeMs() == 0L && snapAfterReset.buffs().isEmpty(),
          "reset clears snapshot skills, sp, expiration, buffs");
      dispatchP12(db, master, 0x3C2D, wstr("GUILD_DEF_01"));
      check(queryInt(db, "SELECT level FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_DEF_01'") == 1,
          "re-learn after reset uses refunded SP");
      P12WaveRouter.shutdownBatchEngine(db);
    }
  }

  private static void verifyRenameCooldownAndBreakup(Path dir) throws Exception {
    Path dbPath = dir.resolve("rename-cooldown.db");
    try (Database db = new Database(dbPath.toString())) {
      seedGuildDb(db);
      Session master = session(101, "MasterAcct");
      Session manager = session(102, "ManagerAcct");
      Session novice = session(104, "NoviceAcct");

      // MANAGER 与新手公会禁止改名
      Packet mgrReply = dispatchP12(db, manager, 0xD288, wstr("NewAlpha"));
      Map<String, Object> mgrDec = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0xD288), mgrReply.body());
      check(!Long.valueOf(0L).equals(mgrDec.get("Result")), "manager rename rejected");
      check("AlphaGuild".equals(mgrDec.get("GuildId")), "manager rejection returns current GuildId");

      Packet novReply = dispatchP12(db, novice, 0xD288, wstr("NewNovice"));
      Map<String, Object> novDec = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0xD288), novReply.body());
      check(!Long.valueOf(0L).equals(novDec.get("Result")), "novice rename rejected");
      check("NoviceGuild".equals(novDec.get("GuildId")), "novice rejection returns current GuildId");

      // 超长名称 (> MaxGuildIdLength=12) 与重名拒绝
      Packet longReply = dispatchP12(db, master, 0xD288, wstr("TooLongGuildName123"));
      Map<String, Object> longDec = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0xD288), longReply.body());
      check(!Long.valueOf(0L).equals(longDec.get("Result")), "too long name rejected");
      check("AlphaGuild".equals(longDec.get("GuildId")), "too long keeps current GuildId");

      Packet dupReply = dispatchP12(db, master, 0xD288, wstr("BetaGuild"));
      Map<String, Object> dupDec = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0xD288), dupReply.body());
      check(!Long.valueOf(0L).equals(dupDec.get("Result")), "duplicate name rejected");
      check("AlphaGuild".equals(dupDec.get("GuildId")), "duplicate keeps current GuildId");

      // 孤立代理码元与内嵌 \u0000 必须在解码层 100% 拒绝（覆盖改名与技能 opcode）
      byte[] loneSurrogateWide = new byte[] {0x02, 0x00, 0x00, (byte) 0xD8, 0x00, 0x00};
      byte[] embeddedNulWide = new byte[] {0x04, 0x00, 0x41, 0x00, 0x00, 0x00, 0x42, 0x00, 0x00, 0x00};
      Packet surrRename = dispatchP12(db, master, 0xD288, loneSurrogateWide);
      Map<String, Object> surrDec = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0xD288), surrRename.body());
      check(!Long.valueOf(0L).equals(surrDec.get("Result")), "lone surrogate rename rejected");
      check("AlphaGuild".equals(new GuildDao(db).find(10L, "").id()), "lone surrogate did not mutate guild");

      Packet nulRename = dispatchP12(db, master, 0xD288, embeddedNulWide);
      Map<String, Object> nulDec = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0xD288), nulRename.body());
      check(!Long.valueOf(0L).equals(nulDec.get("Result")), "embedded NUL rename rejected");
      check("AlphaGuild".equals(new GuildDao(db).find(10L, "").id()), "embedded NUL did not mutate guild");

      dispatchP12(db, master, 0x3C2D, loneSurrogateWide);
      dispatchP12(db, master, 0x3C2D, embeddedNulWide);
      check(count(db, "SELECT count(*) FROM guild_skill_state WHERE guild_id=10") == 0,
          "lone surrogate and embedded NUL skill payloads rejected");

      // 合法改名成功
      Packet okReply = dispatchP12(db, master, 0xD288, wstr("RenamedAlpha"));
      check(okReply != null && okReply.opcode() == 0x186C, "0xD288 emits 0x186C");
      Map<String, Object> okDec = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0xD288), okReply.body());
      check(Long.valueOf(0L).equals(okDec.get("Result")), "rename result=0");
      check("RenamedAlpha".equals(okDec.get("GuildId")), "rename returns new GuildId");
      long blockMicros = ((Number) okDec.get("BlockExpiration")).longValue();
      check(blockMicros > 0L, "rename returns positive BlockExpiration");
      check("RenamedAlpha".equals(new GuildDao(db).find(10L, "").id()), "game_guild updated");

      // 冷却期内再次改名被拒绝并回传当前名称与 BlockExpiration
      Packet cdReply = dispatchP12(db, master, 0xD288, wstr("AnotherName"));
      Map<String, Object> cdDec = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0xD288), cdReply.body());
      check(!Long.valueOf(0L).equals(cdDec.get("Result")), "cooldown rename rejected");
      check("RenamedAlpha".equals(cdDec.get("GuildId")), "cooldown returns current GuildId");
      check(Long.valueOf(blockMicros).equals(cdDec.get("BlockExpiration")), "cooldown returns existing BlockExpiration");
      check("RenamedAlpha".equals(new GuildDao(db).find(10L, "").id()), "cooldown did not mutate game_guild");

      // 冷却过期后允许再次改名
      exec(db, "UPDATE guild_rename_cooldown SET block_expiration_ms=" + (System.currentTimeMillis() - 1000L)
          + " WHERE guild_id=10");
      Packet ok2Reply = dispatchP12(db, master, 0xD288, wstr("FinalAlpha"));
      Map<String, Object> ok2Dec = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0xD288), ok2Reply.body());
      check(Long.valueOf(0L).equals(ok2Dec.get("Result")), "post-cooldown rename succeeds");
      check("FinalAlpha".equals(ok2Dec.get("GuildId")), "post-cooldown GuildId updated");

      // 先学习技能再解散公会，验证 guild_skill_state 与 guild_rename_cooldown 同步清理无孤儿
      dispatchP12(db, master, 0x3C2D, wstr("GUILD_ATK_01"));
      check(count(db, "SELECT count(*) FROM guild_skill_state WHERE guild_id=10") == 1, "skill row exists pre-breakup");
      check(count(db, "SELECT count(*) FROM guild_rename_cooldown WHERE guild_id=10") == 1, "cooldown row exists pre-breakup");
      P12WaveRouter.shutdownBatchEngine(db);

      GuildDao.Dissolution broken = new GuildDao(db).breakup(101L, "FinalAlpha");
      check(broken.result() == 0 && broken.changed(), "guild breakup succeeds");
      check(count(db, "SELECT count(*) FROM guild_skill_state WHERE guild_id=10") == 0,
          "breakup cleans guild_skill_state");
      check(count(db, "SELECT count(*) FROM guild_rename_cooldown WHERE guild_id=10") == 0,
          "breakup cleans guild_rename_cooldown");
    }
  }

  private static void verifyReadOnlyFallbackWithoutLifecycleTables(Path dir) throws Exception {
    Path dbPath = dir.resolve("readonly-fallback.db");
    try (Database db = new Database(dbPath.toString())) {
      seedGuildDb(db);
      var snap = SoloGuildProgress.skillSnapshot(db, 10L, System.currentTimeMillis());
      check(snap.skills().isEmpty() && snap.usedSp() == 0 && snap.skillExpirationTimeMs() == 0L && snap.buffs().isEmpty(),
          "fallback without manual rows");
      try (Connection conn = db.open()) {
        check(!GuildDao.hasTable(conn, "guild_skill_state"), "read-only snapshot must not create guild_skill_state");
        check(!GuildDao.hasTable(conn, "guild_rename_cooldown"), "read-only snapshot must not create guild_rename_cooldown");
      }
    }
  }

  private static void verifySnapshotSync(
      Database db, long oid, int expectedLevel, int expectedSp, boolean expectActiveBuff) {
    var snap = SoloGuildProgress.skillSnapshot(db, oid, System.currentTimeMillis());
    check(snap.skills().size() == 1, "snapshot has 1 skill");
    check(snap.usedSp() == expectedSp, "snapshot UsedSp=" + expectedSp);
    if (expectActiveBuff) {
      check(snap.skillExpirationTimeMs() > 0L, "snapshot SkillExpirationTime > 0");
      check(snap.buffs().size() == 1, "snapshot Buffs has 1 active buff");
    } else {
      check(snap.skillExpirationTimeMs() == 0L, "expired snapshot SkillExpirationTime == 0");
      check(snap.buffs().isEmpty(), "expired snapshot Buffs is empty");
    }
    // 验证通过 GuildCodec 21060 编码/解码往返无异常
    Map<String, Object> myGuild = GuildSync.m(
        "PublicData", GuildSync.m(
            "OidGuild", oid, "GuildId", "AlphaGuild", "Promotion", "",
            "GuildMasterId", "MasterChar", "NumberOfGuildMember", 3L,
            "MaxNumberOfGuildMember", 30L, "Level", 3L),
        "TitleOfNotice", "", "ContentOfNotice", "", "ModifiedDateTimeOfNotice", 0L,
        "NoticeWriterId", "", "MemberList", List.of(), "StageClearRecords", List.of(),
        "Skills", snap.skills(), "UsedSp", snap.usedSp(), "Xp", snap.xp(), "Dia", 0L,
        "SkillExpirationTime", SoloGuildProgress.toAppleMicros(snap.skillExpirationTimeMs()),
        "IsNoviceGuild", 0L,
        "GuildCompetition", GuildSync.m("RatingPoint", 0L, "WarPoint", 0L),
        "Siege", GuildSync.m("Point", 0L, "AttackWinCount", 0L, "DefenceWinCount", 0L,
            "WeeklyDonateWarPoint", 0L, "WeeklyDonateWarPointTime", 0L),
        "GuildManagementAuthorityList", List.of(),
        "Buffs", snap.buffs(), "HasSiegeZones", List.of());
    byte[] encoded = GuildCodec.encode(21060, GuildSync.m("Result", 0L, "MyGuild", myGuild));
    var decoded = GuildCodec.decode(21060, encoded);
    @SuppressWarnings("unchecked")
    Map<String, Object> decodedGuild = (Map<String, Object>) decoded.values().get("MyGuild");
    check(((Number) decodedGuild.get("UsedSp")).intValue() == expectedSp, "wire UsedSp matches");
    long wireExp = ((Number) decodedGuild.get("SkillExpirationTime")).longValue();
    check(expectActiveBuff ? wireExp > 0L : wireExp == 0L, "wire SkillExpirationTime matches");
    @SuppressWarnings("unchecked")
    List<?> wireBuffs = (List<?>) decodedGuild.get("Buffs");
    check(wireBuffs.size() == (expectActiveBuff ? 1 : 0), "wire Buffs count matches");
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> wireSkills = (List<Map<String, Object>>) decodedGuild.get("Skills");
    @SuppressWarnings("unchecked")
    Map<String, Object> firstVal = (Map<String, Object>) wireSkills.get(0).get("Value");
    check(((Number) firstVal.get("Level")).intValue() == expectedLevel, "wire skill level matches");
  }

  private static void seedGuildDb(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE guild_rule(key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute("INSERT INTO guild_rule VALUES('MaxGuildIdLength','12','test')");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL, level INTEGER NOT NULL)");
      st.execute("INSERT INTO game_character VALUES(101,'MasterChar',70),(102,'ManagerChar',70),"
          + "(103,'NormalChar',70),(104,'NoviceChar',10),(105,'BetaMaster',70)");
      st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE, "
          + "promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 1, "
          + "capacity INTEGER NOT NULL DEFAULT 30, novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0, "
          + "notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '', "
          + "notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,novice) "
          + "VALUES(10,'AlphaGuild',101,3,0),(20,'NoviceGuild',0,1,1),(30,'BetaGuild',105,3,0)");
      st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', "
          + "contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) "
          + "VALUES(101,10,'MASTER'),(102,10,'MANAGER'),(103,10,'NORMAL'),(104,20,'NORMAL'),(105,30,'MASTER')");
      st.execute("CREATE TABLE guild_application(guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
          + "memo TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL, PRIMARY KEY(guild_id,character_id))");
      st.execute("CREATE TABLE guild_invitation(guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
          + "inviter_id INTEGER NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(guild_id,character_id))");
      st.execute("CREATE TABLE p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1), fatigue INTEGER NOT NULL, "
          + "sp INTEGER NOT NULL, skill TEXT NOT NULL)");
      st.execute("INSERT INTO p3_guild_rule VALUES(1,2,1,'GUILD_ATK_01')");
      st.execute("CREATE TABLE Skill(src_file TEXT, Id TEXT, SkillDetailInfo_MaxLevel INTEGER, "
          + "SkillDetailInfo_SpToLearn INTEGER, SkillDetailInfo_MinLevelToLearn INTEGER, "
          + "SkillDetailInfo_LearnInterval INTEGER)");
      st.execute("INSERT INTO Skill VALUES('Skill/Guild.xml','GUILD_ATK_01',2,1,2,1),"
          + "('Skill/Guild.xml','GUILD_DEF_01',3,1,2,1)");
    }
  }

  private static Session session(int charId, String account) {
    Session s = new Session("guild-test-" + charId, null, Stage.GAME);
    s.characterId(charId);
    s.account(account);
    return s;
  }

  private static byte[] wstr(String... values) {
    PacketWriter w = new PacketWriter();
    for (String v : values) {
      w.bytes(RoleListBuilder.wstr(v));
    }
    return w.toByteArray();
  }

  private static Packet dispatchP12(Database db, Session session, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add);
    check(handled, "P12WaveRouter handled op=0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    return replies.isEmpty() ? null : replies.get(0);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int count(Database db, String sql) throws Exception {
    return (int) queryLong(db, sql);
  }

  private static int queryInt(Database db, String sql) throws Exception {
    return (int) queryLong(db, sql);
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("GuildSkillAndRenameRegression failed: " + msg);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
