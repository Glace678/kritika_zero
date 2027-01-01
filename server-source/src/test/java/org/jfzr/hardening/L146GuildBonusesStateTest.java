// 【模块职责】专项验证 SoloGuildProgress.bonuses 按 guild_skill_state 实时过滤生效技能与旧存档回退。
// 【上游入口与下游输出】直接调用 SoloGuildProgress.bonuses/learnSkill/expireGuildSkills/resetGuildSkills。
// 【线程模型与不变量】各场景使用独占临时 SQLite 库；不依赖系统时钟抖动，退出前清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改公会技能属性计算或状态过滤逻辑后必须运行本测试。
package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.feature.SoloGuildProgress;

public final class L146GuildBonusesStateTest {
  private static final long BASE_NOW_MS = 1_750_000_000_000L;

  private L146GuildBonusesStateTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l146-guild-bonuses-state-");
    try {
      verifyExpiredAndDeactivatedSkillsStopApplying(dir);
      verifyResetSkillsNeverFallbackToStaticSoloPassive(dir);
      verifyMultiSkillNonSoloAndLegacySoloFallback(dir);
      verifyNoviceGuildAndNonPositiveExpirationRejected(dir);
    } finally {
      deleteTree(dir);
    }
    System.out.println("PASS L146GuildBonusesStateTest");
  }

  /** 场景 1：有效期内生效；时间到达/超过过期时间或被 expireGuildSkills 置失活后立即归零。 */
  private static void verifyExpiredAndDeactivatedSkillsStopApplying(Path dir) throws Exception {
    try (Database db = openSoloDb(dir.resolve("scenario1-expire.db"))) {
      seedBaseSchema(db, 5);
      attachCatalog(db, "GUILD_ATK_01");
      long expirationMs;
      try (Connection conn = db.open()) {
        GuildDao.ensureLifecycleSchema(conn);
        var learned = SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
        check(learned.result() == 0, "学习 GUILD_ATK_01 应成功");
        expirationMs = learned.expirationTimeMs();
        check(expirationMs > BASE_NOW_MS, "学习后截止时间应大于当前时间");
      }

      // 有效期内返回 Lv1 对应加成
      Map<String, Double> active = SoloGuildProgress.bonuses(db, 101L, BASE_NOW_MS + 1_000L);
      checkDouble(active.get("AttackPower"), 100.0, "有效期内应返回 AttackPower=100");
      check(active.size() == 1, "有效期内不应混入非 ADD 或异常范围项");

      // 推进时间至 expirationMs（含边界相等）立即失效
      Map<String, Double> atBoundary = SoloGuildProgress.bonuses(db, 101L, expirationMs);
      check(atBoundary.isEmpty(), "到达过期时间边界时应立即返回空映射");
      Map<String, Double> past = SoloGuildProgress.bonuses(db, 101L, expirationMs + 60_000L);
      check(past.isEmpty(), "超过过期时间后应返回空映射");

      // 执行 expireGuildSkills 将 buff_active 置 0 后，即使时间回调到过期前也不生效
      try (Connection conn = db.open()) {
        var expired = SoloGuildProgress.expireGuildSkills(
            conn, 101L, "AlphaGuild", "GUILD_ATK_01", expirationMs + 1_000L);
        check(expired.result() == 0, "expireGuildSkills 应成功");
      }
      Map<String, Double> deactivated = SoloGuildProgress.bonuses(db, 101L, BASE_NOW_MS + 1_000L);
      check(deactivated.isEmpty(), "buff_active=0 后应返回空映射");
    }
  }

  /** 场景 2：resetGuildSkills 清零后即使处于高阶单机公会也绝不回退到静态默认被动。 */
  private static void verifyResetSkillsNeverFallbackToStaticSoloPassive(Path dir) throws Exception {
    try (Database db = openSoloDb(dir.resolve("scenario2-reset.db"))) {
      seedBaseSchema(db, 10);
      attachCatalog(db, "GUILD_ATK_01");
      try (Connection conn = db.open()) {
        GuildDao.ensureLifecycleSchema(conn);
        var l1 = SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
        var l2 = SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
        check(l1.result() == 0 && l2.result() == 0, "学习至 Lv2 应成功");
      }

      Map<String, Double> beforeReset = SoloGuildProgress.bonuses(db, 101L, BASE_NOW_MS + 1_000L);
      checkDouble(beforeReset.get("AttackPower"), 250.0, "重置前 Lv2 应返回 AttackPower=250");

      try (Connection conn = db.open()) {
        var reset = SoloGuildProgress.resetGuildSkills(conn, 101L, "AlphaGuild", BASE_NOW_MS + 2_000L);
        check(reset.result() == 0, "resetGuildSkills 应成功");
      }

      check(db.solo().enabled() && SoloGuildProgress.catalog(db) != null, "确认处于单机且已挂载目录");
      check(SoloGuildProgress.get(db, 10L).rank() > 0, "静态默认被动等级应大于 0 以验证不误回退");
      Map<String, Double> afterReset = SoloGuildProgress.bonuses(db, 101L, BASE_NOW_MS + 3_000L);
      check(afterReset.isEmpty(), "重置清零后 bonuses 必须严格返回空映射且绝不回退");
    }
  }

  /** 场景 3：非单机模式聚合多技能 ADD 属性；无 guild_skill_state 表时单机旧存档保留回退。 */
  private static void verifyMultiSkillNonSoloAndLegacySoloFallback(Path dir) throws Exception {
    // 3A：非单机模式（solo().enabled() == false）学习 2 个不同公会技能并聚合属性
    try (Database db = new Database(dir.resolve("scenario3a-nonsolo.db").toString())) {
      check(!db.solo().enabled(), "默认 Database 应为非单机模式");
      seedBaseSchema(db, 6);
      try (Connection conn = db.open()) {
        GuildDao.ensureLifecycleSchema(conn);
        var s1 = SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
        var s2 = SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_DEF_01", BASE_NOW_MS);
        check(s1.result() == 0 && s2.result() == 0, "非单机模式学习两个不同公会技能应成功");
      }
      Map<String, Double> combined = SoloGuildProgress.bonuses(db, 101L, BASE_NOW_MS + 1_000L);
      checkDouble(combined.get("AttackPower"), 120.0, "应聚合两技能的 AttackPower (100 + 20)");
      checkDouble(combined.get("Defense"), 80.0, "应包含第二技能的 Defense=80");
      check(combined.size() == 2, "仅应包含有效 ADD 属性");

      // 新手公会成员不得获得属性，非法 cid 返回空映射
      check(SoloGuildProgress.bonuses(db, 104L, BASE_NOW_MS + 1_000L).isEmpty(), "新手公会不应返回属性");
      check(SoloGuildProgress.bonuses(db, 0L, BASE_NOW_MS + 1_000L).isEmpty(), "cid<=0 应返回空映射");
    }

    // 3B：无 guild_skill_state 表时，单机旧存档保持静态被动回退，非单机返回空映射
    try (Database soloLegacyDb = openSoloDb(dir.resolve("scenario3b-solo-legacy.db"))) {
      seedBaseSchema(soloLegacyDb, 4);
      attachCatalog(soloLegacyDb, "GUILD_ATK_01");
      try (Connection conn = soloLegacyDb.open()) {
        check(!GuildDao.hasTable(conn, "guild_skill_state"), "旧存档不应存在 guild_skill_state 表");
      }
      Map<String, Double> fallback = SoloGuildProgress.bonuses(soloLegacyDb, 101L, BASE_NOW_MS);
      checkDouble(fallback.get("AttackPower"), 250.0, "单机旧存档无状态表时应回退到默认被动 Lv2");
      check(SoloGuildProgress.bonuses(soloLegacyDb, 104L, BASE_NOW_MS).isEmpty(), "新手公会不触发单机回退");
    }

    try (Database nonSoloLegacyDb = new Database(dir.resolve("scenario3c-nonsolo-legacy.db").toString())) {
      seedBaseSchema(nonSoloLegacyDb, 4);
      Map<String, Double> empty = SoloGuildProgress.bonuses(nonSoloLegacyDb, 101L, BASE_NOW_MS);
      check(empty.isEmpty(), "非单机模式且无状态表时应返回空映射");
    }
  }

  /** 场景 4：新手公会持有效技能行及正式公会零/负到期时间行均不得返回属性加成。 */
  private static void verifyNoviceGuildAndNonPositiveExpirationRejected(Path dir) throws Exception {
    try (Database db = openSoloDb(dir.resolve("scenario4-novice-and-nonpositive-expiry.db"))) {
      seedBaseSchema(db, 6);
      attachCatalog(db, "GUILD_ATK_01");
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        GuildDao.ensureLifecycleSchema(conn);
        // 新手公会（guild_id=20, novice=1）写入未过期激活技能行
        st.execute("INSERT INTO guild_skill_state"
            + "(guild_id,skill_id,level,sp_cost,expiration_time_ms,buff_active,updated_at) VALUES"
            + "(20,'GUILD_ATK_01',1,1," + (BASE_NOW_MS + 60_000L) + ",1," + BASE_NOW_MS + ")");
        // 正式公会（guild_id=10, novice=0）写入零值与负值到期时间且 buff_active=1 的技能行
        st.execute("INSERT INTO guild_skill_state"
            + "(guild_id,skill_id,level,sp_cost,expiration_time_ms,buff_active,updated_at) VALUES"
            + "(10,'GUILD_ATK_01',1,1,0,1," + BASE_NOW_MS + "),"
            + "(10,'GUILD_DEF_01',1,1,-1000,1," + BASE_NOW_MS + ")");
      }

      check(SoloGuildProgress.bonuses(db, 104L, BASE_NOW_MS).isEmpty(),
          "新手公会即使存在未过期激活技能行也不得返回属性加成");
      check(SoloGuildProgress.bonuses(db, 101L, BASE_NOW_MS).isEmpty(),
          "正式公会 expiration_time_ms<=0 的技能行在正常时间下不得返回属性加成");
      check(SoloGuildProgress.bonuses(db, 101L, 0L).isEmpty(),
          "正式公会 expiration_time_ms<=0 的技能行在 nowMs=0 时不得返回属性加成");
      check(SoloGuildProgress.bonuses(db, 101L, -5_000L).isEmpty(),
          "正式公会 expiration_time_ms<=0 的技能行在 nowMs=-5000 时不得返回属性加成");
    }
  }

  private static Database openSoloDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  @SuppressWarnings("unchecked")
  private static void attachCatalog(Database db, String soloPassive) throws Exception {
    Field catalogsField = SoloGuildProgress.class.getDeclaredField("CATALOGS");
    catalogsField.setAccessible(true);
    Map<Database, Object> catalogs = (Map<Database, Object>) catalogsField.get(null);
    Class<?> catalogClass = Class.forName("org.jfzr.feature.AppearanceCatalog");
    var ctor = catalogClass.getDeclaredConstructor(
        Map.class, Set.class, Set.class, Set.class, List.class,
        int.class, int.class, int.class, String.class);
    ctor.setAccessible(true);
    Object catalog = ctor.newInstance(
        Map.of(0, List.of(1.0f, 1.0f, 1.0f, 1.0f)), Set.of(), Set.of(), Set.of(),
        List.of(0, 100, 200, 300), 10, 2, 1, soloPassive);
    catalogs.put(db, catalog);
  }

  private static void seedBaseSchema(Database db, int alphaGuildLevel) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL, level INTEGER NOT NULL)");
      st.execute("INSERT INTO game_character VALUES(101,'MasterChar',70),(104,'NoviceChar',10)");
      st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE, "
          + "promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 1, "
          + "capacity INTEGER NOT NULL DEFAULT 30, novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0, "
          + "notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '', "
          + "notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,novice) "
          + "VALUES(10,'AlphaGuild',101," + alphaGuildLevel + ",0),(20,'NoviceGuild',0,5,1)");
      st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', "
          + "contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) VALUES(101,10,'MASTER'),(104,20,'NORMAL')");
      st.execute("CREATE TABLE p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1), fatigue INTEGER NOT NULL, "
          + "sp INTEGER NOT NULL, skill TEXT NOT NULL)");
      st.execute("INSERT INTO p3_guild_rule VALUES(1,2,1,'GUILD_ATK_01')");
      st.execute("CREATE TABLE p3_guild_xp(gid INTEGER PRIMARY KEY, xp INTEGER NOT NULL)");
      st.execute("INSERT INTO p3_guild_xp VALUES(10,500)");
      st.execute("CREATE TABLE Skill(row_id INTEGER PRIMARY KEY, src_file TEXT, Id TEXT, "
          + "SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_SpToLearn INTEGER, "
          + "SkillDetailInfo_MinLevelToLearn INTEGER, SkillDetailInfo_LearnInterval INTEGER)");
      st.execute("INSERT INTO Skill VALUES(1,'Skill/Guild.xml','GUILD_ATK_01',2,1,2,1),"
          + "(2,'Skill/Guild.xml','GUILD_DEF_01',3,1,2,1)");
      st.execute("CREATE TABLE IncreaseStatusInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
          + "_parent_row_id TEXT, SkillLevelRange TEXT)");
      st.execute("INSERT INTO IncreaseStatusInfo VALUES"
          + "(10,'Skill','1','(1,1)'),"
          + "(11,'Skill','1','(2,2)'),"
          + "(12,'Skill','1','bad-range'),"
          + "(20,'Skill','2','(1,3)')");
      st.execute("CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
          + "_parent_row_id TEXT, Id TEXT, IncreaseType TEXT, Value REAL)");
      st.execute("INSERT INTO IncreaseStatus VALUES"
          + "(100,'IncreaseStatusInfo','10','AttackPower','ADD',100.0),"
          + "(101,'IncreaseStatusInfo','10','AttackPower','MUL',999.0),"
          + "(102,'IncreaseStatusInfo','11','AttackPower','ADD',250.0),"
          + "(103,'IncreaseStatusInfo','12','AttackPower','ADD',777.0),"
          + "(200,'IncreaseStatusInfo','20','Defense','ADD',80.0),"
          + "(201,'IncreaseStatusInfo','20','AttackPower','ADD',20.0)");
    }
  }

  private static void checkDouble(Double actual, double expected, String msg) {
    check(actual != null && Math.abs(actual - expected) < 1e-6,
        msg + " (actual=" + actual + ", expected=" + expected + ")");
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("L146GuildBonusesStateTest failed: " + msg);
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
