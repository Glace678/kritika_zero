// 【模块职责】离线专项验证公会技能重置会长专属权限与 32 位饱和算术及经验触发器非负守卫。
// 【上游入口与下游输出】直接调用 SoloGuildProgress 与 P12WaveRouter，覆盖 SQLite 持久化与触发器升级。
// 【线程模型与不变量】每次运行使用独占临时目录与临时库；退出前关闭 P12 批引擎并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 SoloGuildProgress 权限、SP 预算或经验触发器后运行本测试。
package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.feature.AppearanceCatalog;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L146GuildSkillResetAndArithmeticTest {
  private L146GuildSkillResetAndArithmeticTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l146-guild-hardening-");
    try {
      verifyResetMasterOnly(dir);
      verifyPromotedNormalResetDeniedAndNoGoldDebit(dir);
      verifyLearnAndBudgetArithmeticGuards(dir);
      verifyProgressGetSaturation(dir);
      verifyFatigueTriggerAndAttendanceGuards(dir);
    } finally {
      deleteTree(dir);
    }
    System.out.println(
        "PASS L146GuildSkillResetAndArithmeticTest: master-only reset, saturating arithmetic, trigger & attendance guards");
  }

  private static void verifyResetMasterOnly(Path dir) throws Exception {
    Path dbPath = dir.resolve("reset-master-only.db");
    try (Database db = new Database(dbPath.toString())) {
      seedGuildDb(db);
      Session master = session(101, "MasterAcct");
      Session manager = session(102, "ManagerAcct");
      Session fakeMaster = session(106, "FakeMasterAcct");

      // 会长与副会长均可正常学习技能，确保收紧重置不影响副会长学习技能
      dispatchP12(db, master, 0x3C2D, wstr("GUILD_ATK_01"));
      dispatchP12(db, manager, 0x3C2D, wstr("GUILD_ATK_01"));
      check(queryInt(db, "SELECT level FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 2,
          "master and manager can learn skill to lv2");
      long expBefore = queryLong(db,
          "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");

      // 副会长通过协议 0x78E9 与直接调用重置均被拒绝，且已学技能与有效期不变
      Packet mgrReset = dispatchP12(db, manager, 0x78E9, new byte[0]);
      Map<String, Object> mgrDec = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0x78E9), mgrReset.body());
      check(Long.valueOf(1L).equals(mgrDec.get("Result")), "manager 0x78E9 reset must fail with Result=1");
      try (Connection conn = db.open()) {
        GuildDao.SkillLifecycleResult directMgr = SoloGuildProgress.resetGuildSkills(conn, 102L, "AlphaGuild", 1000L);
        check(directMgr.result() == 1 && "AlphaGuild".equals(directMgr.guildId())
            && "ManagerChar".equals(directMgr.playerId()),
            "direct manager reset must fail with failLifecycle(actor)");
      }
      assertSkillIntact(db, expBefore, "after manager reset attempt");

      // 脏库场景 1：成员 grade='MASTER' 但并非 game_guild.master_character_id，拒绝重置
      Packet fakeReset = dispatchP12(db, fakeMaster, 0x78E9, new byte[0]);
      Map<String, Object> fakeDec = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0x78E9), fakeReset.body());
      check(Long.valueOf(1L).equals(fakeDec.get("Result")), "mismatched master_character_id must fail");
      assertSkillIntact(db, expBefore, "after fake master reset attempt");

      // 脏库场景 2：master_character_id 匹配但 grade 被篡改为 MANAGER，拒绝重置
      exec(db, "UPDATE guild_member SET grade='MANAGER' WHERE character_id=101");
      try (Connection conn = db.open()) {
        GuildDao.SkillLifecycleResult degraded = SoloGuildProgress.resetGuildSkills(conn, 101L, "AlphaGuild", 1000L);
        check(degraded.result() == 1, "master with non-MASTER grade must fail");
      }
      assertSkillIntact(db, expBefore, "after degraded master reset attempt");

      // 恢复会长 grade='MASTER' 后可正常重置并返还 SP
      exec(db, "UPDATE guild_member SET grade='MASTER' WHERE character_id=101");
      Packet okReset = dispatchP12(db, master, 0x78E9, new byte[0]);
      Map<String, Object> okDec = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0x78E9), okReset.body());
      check(Long.valueOf(0L).equals(okDec.get("Result")), "true master reset succeeds");
      check(queryInt(db, "SELECT level FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 0,
          "master reset clears skill level");
      P12WaveRouter.shutdownBatchEngine(db);
    }
  }

  private static void verifyPromotedNormalResetDeniedAndNoGoldDebit(Path dir) throws Exception {
    Path dbPath = dir.resolve("reset-promoted-normal-gold.db");
    try (Database db = new Database(dbPath.toString())) {
      seedGuildDb(db);
      exec(db, "ALTER TABLE game_character ADD COLUMN gold INTEGER NOT NULL DEFAULT 1000");
      exec(db, "INSERT INTO guild_rule VALUES('GuildSkillResetGoldCost','500','test')");
      exec(db, "CREATE TABLE guild_management_authority(guild_id INTEGER NOT NULL,"
          + " authority_key TEXT NOT NULL, granted_mask INTEGER NOT NULL,"
          + " PRIMARY KEY(guild_id, authority_key))");
      exec(db, "INSERT INTO guild_management_authority VALUES(10,'PROMOTION',"
          + GuildDao.AUTH_MASK_ALL + ")");

      Session master = session(101, "MasterAcct");
      Session normal = session(103, "NormalAcct");
      dispatchP12(db, master, 0x3C2D, wstr("GUILD_ATK_01"));
      dispatchP12(db, master, 0x3C2D, wstr("GUILD_ATK_01"));
      long expBefore = queryLong(db,
          "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");

      // 获授 PROMOTION 权限的普通成员通过协议 0x78E9 与直接调用重置均被拒绝，不扣金币且不清空技能
      Packet normalReset = dispatchP12(db, normal, 0x78E9, new byte[0]);
      Map<String, Object> normalDec = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(0x78E9), normalReset.body());
      check(Long.valueOf(1L).equals(normalDec.get("Result")),
          "promoted NORMAL 0x78E9 reset must fail with Result=1");
      try (Connection conn = db.open()) {
        GuildDao.SkillLifecycleResult directNormal =
            SoloGuildProgress.resetGuildSkills(conn, 103L, "AlphaGuild", 1000L);
        check(directNormal.result() == 1 && "AlphaGuild".equals(directNormal.guildId())
            && "NormalChar".equals(directNormal.playerId()),
            "direct promoted NORMAL reset must fail with failLifecycle(actor)");
      }
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=103") == 1000L,
          "rejected promoted NORMAL member must not be charged reset gold");
      assertSkillIntact(db, expBefore, "after promoted NORMAL reset attempt");

      // 真会长调用重置正常扣费并清空技能
      try (Connection conn = db.open()) {
        GuildDao.SkillLifecycleResult masterOk =
            SoloGuildProgress.resetGuildSkills(conn, 101L, "AlphaGuild", 1000L);
        check(masterOk.result() == 0, "true master reset with sufficient gold succeeds");
      }
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 500L,
          "true master reset charges configured reset gold cost");
      check(queryInt(db, "SELECT level FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 0,
          "true master reset clears skill level after gold debit");
      P12WaveRouter.shutdownBatchEngine(db);
    }
  }

  private static void verifyLearnAndBudgetArithmeticGuards(Path dir) throws Exception {
    Path dbPath = dir.resolve("learn-arithmetic.db");
    try (Database db = new Database(dbPath.toString())) {
      seedGuildDb(db);
      createSkillStateTable(db);
      long now = 1_700_000_000_000L;

      try (Connection conn = db.open()) {
        // 1. nextLevel 防回绕：脏库 level=Integer.MAX_VALUE 不得绕过 maxLevel=5
        exec(conn, "INSERT INTO guild_skill_state VALUES(10,'GUILD_OVER_LV',2147483647,1,0,1,1)");
        var overLv = SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_OVER_LV", now);
        check(overLv.result() == 3, "MAX_VALUE level must not wrap past maxLevel");
        check(queryInt(db, "SELECT level FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_OVER_LV'")
            == Integer.MAX_VALUE, "MAX_VALUE level row unchanged");
        exec(conn, "DELETE FROM guild_skill_state WHERE guild_id=10");

        // 2. reqGuildLv 防回绕：learnInterval=Integer.MAX_VALUE 时 lv1->lv2 不得回绕为负绕过公会等级校验
        exec(conn, "UPDATE game_guild SET level=10 WHERE id=10");
        exec(conn, "INSERT INTO guild_skill_state VALUES(10,'GUILD_HUGE_INTERVAL',1,1,0,1,1)");
        var overReq = SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_HUGE_INTERVAL", now);
        check(overReq.result() == 3, "huge learnInterval must not wrap reqGuildLv");
        exec(conn, "DELETE FROM guild_skill_state WHERE guild_id=10");

        // 3. sumUsedSp / buildSkillSnapshot 饱和与 usedSp + stepCost 防回绕
        exec(conn, "INSERT INTO guild_skill_state VALUES(10,'S_BIG_1',1,1500000000,0,1,1),"
            + "(10,'S_BIG_2',1,1500000000,0,1,1),(10,'S_NEG',1,-500,0,1,1)");
        var snap = SoloGuildProgress.skillSnapshot(db, 10L, now);
        check(snap.usedSp() == Integer.MAX_VALUE, "buildSkillSnapshot saturates usedSp to MAX_VALUE");
        var overBudget = SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_ATK_01", now);
        check(overBudget.result() == 4, "saturated usedSp + stepCost must fail SP budget check");

        // 4. totalGuildSp 饱和不抛 ArithmeticException：guildLevel=MAX_VALUE, sp=100
        exec(conn, "UPDATE game_guild SET level=2147483647 WHERE id=10");
        exec(conn, "UPDATE p3_guild_rule SET sp=100 WHERE id=1");
        var stillOver = SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_ATK_01", now);
        check(stillOver.result() == 4, "MAX_VALUE usedSp + 1 exceeds MAX_VALUE totalGuildSp");

        // 5. 清空脏行后，超大 guildLevel*sp 不抛异常且 nextSpCost 在脏 sp_cost 下饱和到 MAX_VALUE
        exec(conn, "DELETE FROM guild_skill_state WHERE guild_id=10");
        exec(conn, "INSERT INTO guild_skill_state VALUES(10,'GUILD_COST_5',0,2147483646,0,0,1)");
        var satCost = SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_COST_5", now);
        check(satCost.result() == 0, "huge guildLevel*sp saturates totalGuildSp without ArithmeticException");
        check(queryInt(db, "SELECT sp_cost FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_COST_5'")
            == Integer.MAX_VALUE, "nextSpCost saturates to MAX_VALUE without negative wrap");
      }
    }
  }

  private static void verifyProgressGetSaturation(Path dir) throws Exception {
    Path dbPath = dir.resolve("progress-get.db");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      seedGuildDb(db);
      attachDummyCatalog(db);
      exec(db, "CREATE TABLE p3_guild_xp(gid INTEGER PRIMARY KEY, xp INTEGER NOT NULL)");
      exec(db, "INSERT INTO p3_guild_xp VALUES(10, 2147483647)");
      exec(db, "UPDATE game_guild SET level=2147483647 WHERE id=10");
      exec(db, "UPDATE p3_guild_rule SET sp=100, skill='GUILD_GET_SAT' WHERE id=1");

      // rank * cost 不溢出场景：totalSp 饱和但不抛 ArithmeticException
      var p1 = SoloGuildProgress.get(db, 10L);
      check(p1.rank() == 10 && p1.spent() == 50 && p1.xp() == Integer.MAX_VALUE,
          "get() saturates totalSp without ArithmeticException: " + p1);

      // rank * cost 溢出场景：spent 饱和到 Integer.MAX_VALUE
      exec(db, "UPDATE Skill SET SkillDetailInfo_MaxLevel=2147483647, SkillDetailInfo_SpToLearn=3"
          + " WHERE Id='GUILD_GET_SAT'");
      var p2 = SoloGuildProgress.get(db, 10L);
      check(p2.rank() == Integer.MAX_VALUE / 3 && p2.spent() > 0 && p2.spent() <= Integer.MAX_VALUE,
          "get() keeps rank*cost non-negative and bounded: " + p2);
    }
  }

  private static void verifyFatigueTriggerAndAttendanceGuards(Path dir) throws Exception {
    Path dbPath = dir.resolve("trigger-attendance.db");
    try (Database db = new Database(dbPath.toString())) {
      seedGuildDb(db);
      exec(db, "CREATE TABLE character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL,"
          + " base_spent INTEGER NOT NULL, membership_spent INTEGER NOT NULL)");
      // 模拟旧库已有无饱和、无 r.fatigue>0 守卫的旧触发器
      exec(db, "CREATE TABLE p3_guild_xp(gid INTEGER PRIMARY KEY REFERENCES game_guild(id) ON DELETE CASCADE,"
          + " xp INTEGER NOT NULL CHECK(xp BETWEEN 0 AND 2147483647))");
      exec(db, "CREATE TRIGGER p3_guild_fatigue_i AFTER INSERT ON character_fatigue BEGIN"
          + " INSERT INTO p3_guild_xp(gid,xp) SELECT g.id, (NEW.base_spent+NEW.membership_spent)*r.fatigue"
          + " FROM guild_member m JOIN game_guild g ON g.id=m.guild_id CROSS JOIN p3_guild_rule r"
          + " WHERE m.character_id=NEW.character_id AND g.novice=0 AND (NEW.base_spent+NEW.membership_spent)>0"
          + " ON CONFLICT(gid) DO UPDATE SET xp=min(2147483647,xp+excluded.xp); END");
      exec(db, "CREATE TRIGGER p3_guild_fatigue_u AFTER UPDATE OF business_day,base_spent,membership_spent"
          + " ON character_fatigue BEGIN SELECT 1; END");

      Method schemaMethod = SoloGuildProgress.class.getDeclaredMethod("schema", Connection.class);
      schemaMethod.setAccessible(true);
      Method addXpMethod =
          SoloGuildProgress.class.getDeclaredMethod("addAttendanceXp", Connection.class, long.class, int.class);
      addXpMethod.setAccessible(true);

      try (Connection conn = db.open()) {
        // 调用 schema 同步升级触发器
        schemaMethod.invoke(null, conn);

        // 首次插入超大疲劳增量：必须饱和到 2147483647 而非触发 CHECK 异常
        exec(conn, "UPDATE p3_guild_rule SET fatigue=3 WHERE id=1");
        exec(conn, "INSERT INTO character_fatigue VALUES(101,'2026-01-01',2000000000,0)");
        check(queryInt(db, "SELECT xp FROM p3_guild_xp WHERE gid=10") == Integer.MAX_VALUE,
            "fatigue insert trigger saturates first insert to MAX_VALUE");

        // 更新触发器继续超大增量：保持 2147483647
        exec(conn, "UPDATE character_fatigue SET business_day='2026-01-02', base_spent=2000000000 WHERE character_id=101");
        check(queryInt(db, "SELECT xp FROM p3_guild_xp WHERE gid=10") == Integer.MAX_VALUE,
            "fatigue update trigger stays saturated at MAX_VALUE");

        // r.fatigue <= 0 时触发器安全跳过，不触发 CHECK 约束异常
        exec(conn, "UPDATE p3_guild_rule SET fatigue=0 WHERE id=1");
        exec(conn, "INSERT INTO character_fatigue VALUES(105,'2026-01-01',100,0)");
        exec(conn, "UPDATE p3_guild_rule SET fatigue=-5 WHERE id=1");
        exec(conn, "UPDATE character_fatigue SET base_spent=200 WHERE character_id=105");
        check(queryInt(db, "SELECT count(*) FROM p3_guild_xp WHERE gid=30") == 0,
            "non-positive fatigue rule safely skipped by triggers");

        // addAttendanceXp(xp <= 0) 守卫与超大值饱和
        addXpMethod.invoke(null, conn, 105L, 0);
        addXpMethod.invoke(null, conn, 105L, -100);
        check(queryInt(db, "SELECT count(*) FROM p3_guild_xp WHERE gid=30") == 0,
            "addAttendanceXp ignores xp <= 0");
        addXpMethod.invoke(null, conn, 105L, Integer.MAX_VALUE);
        check(queryInt(db, "SELECT xp FROM p3_guild_xp WHERE gid=30") == Integer.MAX_VALUE,
            "addAttendanceXp writes MAX_VALUE safely");
        addXpMethod.invoke(null, conn, 105L, 100);
        check(queryInt(db, "SELECT xp FROM p3_guild_xp WHERE gid=30") == Integer.MAX_VALUE,
            "addAttendanceXp saturates on conflict update");
      }
    }
  }

  private static void assertSkillIntact(Database db, long expectedExp, String stage) throws Exception {
    check(queryInt(db, "SELECT level FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 2,
        "skill level intact " + stage);
    check(queryInt(db, "SELECT sp_cost FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 2,
        "skill sp_cost intact " + stage);
    check(queryInt(db, "SELECT buff_active FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 1,
        "skill buff_active intact " + stage);
    check(queryLong(db, "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'")
        == expectedExp, "skill expiration intact " + stage);
  }

  private static void createSkillStateTable(Database db) throws Exception {
    exec(db, "CREATE TABLE IF NOT EXISTS guild_skill_state("
        + "guild_id INTEGER NOT NULL, skill_id TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 0,"
        + " sp_cost INTEGER NOT NULL DEFAULT 0, expiration_time_ms INTEGER NOT NULL DEFAULT 0,"
        + " buff_active INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0,"
        + " PRIMARY KEY(guild_id, skill_id))");
  }

  private static void seedGuildDb(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE guild_rule(key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute("INSERT INTO guild_rule VALUES('MaxGuildIdLength','12','test')");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL, level INTEGER NOT NULL)");
      st.execute("INSERT INTO game_character VALUES(101,'MasterChar',70),(102,'ManagerChar',70),"
          + "(103,'NormalChar',70),(105,'BetaMaster',70),(106,'FakeMaster',70)");
      st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE,"
          + " promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 1,"
          + " capacity INTEGER NOT NULL DEFAULT 30, novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0,"
          + " notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '',"
          + " notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,novice)"
          + " VALUES(10,'AlphaGuild',101,3,0),(30,'BetaGuild',105,3,0)");
      st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL,"
          + " grade TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '',"
          + " contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade)"
          + " VALUES(101,10,'MASTER'),(102,10,'MANAGER'),(103,10,'NORMAL'),(105,30,'MASTER'),(106,10,'MASTER')");
      st.execute("CREATE TABLE p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1), fatigue INTEGER NOT NULL,"
          + " sp INTEGER NOT NULL, skill TEXT NOT NULL)");
      st.execute("INSERT INTO p3_guild_rule VALUES(1,2,1,'GUILD_ATK_01')");
      st.execute("CREATE TABLE Skill(src_file TEXT, Id TEXT, SkillDetailInfo_MaxLevel INTEGER,"
          + " SkillDetailInfo_SpToLearn INTEGER, SkillDetailInfo_MinLevelToLearn INTEGER,"
          + " SkillDetailInfo_LearnInterval INTEGER)");
      st.execute("INSERT INTO Skill VALUES"
          + "('Skill/Guild.xml','GUILD_ATK_01',2,1,2,1),"
          + "('Skill/Guild.xml','GUILD_OVER_LV',5,1,1,0),"
          + "('Skill/Guild.xml','GUILD_HUGE_INTERVAL',5,1,10,2147483647),"
          + "('Skill/Guild.xml','GUILD_COST_5',5,5,1,0),"
          + "('Skill/Guild.xml','GUILD_GET_SAT',10,5,1,0)");
    }
  }

  @SuppressWarnings("unchecked")
  private static void attachDummyCatalog(Database db) throws Exception {
    Field catalogsField = SoloGuildProgress.class.getDeclaredField("CATALOGS");
    catalogsField.setAccessible(true);
    Map<Database, Object> catalogs = (Map<Database, Object>) catalogsField.get(null);
    Constructor<AppearanceCatalog> ctor = AppearanceCatalog.class.getDeclaredConstructor(
        Map.class, Set.class, Set.class, Set.class, List.class,
        int.class, int.class, int.class, String.class);
    ctor.setAccessible(true);
    AppearanceCatalog dummy = ctor.newInstance(
        Map.of(), Set.of(), Set.of(), Set.of(), List.of(0), 0, 2, 1, "GUILD_GET_SAT");
    catalogs.put(db, dummy);
  }

  private static Session session(int charId, String account) {
    Session s = new Session("l146-test-" + charId, null, Stage.GAME);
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
    try (Connection conn = db.open()) {
      exec(conn, sql);
    }
  }

  private static void exec(Connection conn, String sql) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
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
      throw new AssertionError("L146GuildSkillResetAndArithmeticTest failed: " + msg);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
