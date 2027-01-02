// 【模块职责】专项验证 SoloGuildProgress.attend 账号级公会签到去重与防删号重建刷经验护栏。
// 【上游入口与下游输出】直接调用 SoloGuildProgress.attend；核对 p3_guild_account_attendance、p3_guild_attendance 与 p3_guild_xp。
// 【线程模型与不变量】各场景使用独占临时 SQLite 库并开启外键级联；退出前清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改公会签到去重、软删校验或事务回滚逻辑后必须运行本测试。
package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.SoloGuildProgress;

public final class L146GuildAttendanceAccountGuardTest {
  private static final int LOGIN_XP = 30;
  private static final LocalDate DAY_1 = LocalDate.of(2026, 12, 29);

  private L146GuildAttendanceAccountGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l146-guild-attendance-guard-");
    try {
      verifySameAccountMultiAltSingleGrant(dir);
      verifyPhysicalDeleteRecreateBlocked(dir);
      verifySoftDeletedAndNoviceGuildRejected(dir);
      verifyNextBusinessDayRollover(dir);
      verifyCrossGuildAndCrossAccountIsolation(dir);
      verifyRollbackAndOnDemandSchema(dir);
    } finally {
      deleteTree(dir);
    }
    System.out.println("PASS L146GuildAttendanceAccountGuardTest");
  }

  /** 场景 1：同账号双角色同日同正式公会仅累加 1 次 loginXp。 */
  private static void verifySameAccountMultiAltSingleGrant(Path dir) throws Exception {
    try (Database db = openSoloDb(dir.resolve("scenario1-multi-alt.db"))) {
      seedFullSchema(db, true);
      attachCatalog(db, LOGIN_XP);
      sql(db,
          "INSERT INTO game_guild VALUES(100,0,1)",
          "INSERT INTO game_character(id,account_id,delete_at) VALUES(1001,10,NULL),(1002,10,NULL)",
          "INSERT INTO guild_member VALUES(1001,100),(1002,100)");

      SoloGuildProgress.attend(db, 1001L, DAY_1);
      SoloGuildProgress.attend(db, 1001L, DAY_1);
      SoloGuildProgress.attend(db, 1002L, DAY_1);

      check(guildXp(db, 100L) == LOGIN_XP, "同账号双角色同日同公会仅应累加 1 次 loginXp");
      check(scalar(db, "SELECT COUNT(*) FROM p3_guild_account_attendance WHERE account_id=10 AND guild_id=100") == 1,
          "账号级签到表应仅保留 1 条当日凭证");
      check(scalar(db, "SELECT COUNT(*) FROM p3_guild_attendance WHERE cid=1001") == 1,
          "首个签到角色应写入旧表 p3_guild_attendance 保持兼容");
      check(scalar(db, "SELECT COUNT(*) FROM p3_guild_attendance WHERE cid=1002") == 0,
          "被拦截的同账号次角色不应写入 p3_guild_attendance");
    }
  }

  /** 场景 2：物理删除已签到角色触发 p3_guild_attendance 级联删除后，同账号新角色同日入会仍被拦截。 */
  private static void verifyPhysicalDeleteRecreateBlocked(Path dir) throws Exception {
    try (Database db = openSoloDb(dir.resolve("scenario2-delete-recreate.db"))) {
      seedFullSchema(db, true);
      attachCatalog(db, LOGIN_XP);
      sql(db,
          "INSERT INTO game_guild VALUES(200,0,1)",
          "INSERT INTO game_character(id,account_id,delete_at) VALUES(2001,20,NULL)",
          "INSERT INTO guild_member VALUES(2001,200)");

      SoloGuildProgress.attend(db, 2001L, DAY_1);
      check(guildXp(db, 200L) == LOGIN_XP, "首次签到应正常增加经验");
      check(scalar(db, "SELECT COUNT(*) FROM p3_guild_attendance WHERE cid=2001") == 1,
          "删号前旧表应存在角色级签到记录");

      // 物理删除角色 2001（验证外键级联删除了 p3_guild_attendance 行，但账号级表保留）
      sql(db,
          "DELETE FROM guild_member WHERE character_id=2001",
          "DELETE FROM game_character WHERE id=2001");
      check(scalar(db, "SELECT COUNT(*) FROM p3_guild_attendance WHERE cid=2001") == 0,
          "物理删号应触发 p3_guild_attendance 级联删除");
      check(scalar(db, "SELECT COUNT(*) FROM p3_guild_account_attendance WHERE account_id=20 AND guild_id=200") == 1,
          "物理删号绝不能级联清除 p3_guild_account_attendance");

      // 新建同账号角色 2002 加入同一正式公会并在同日签到
      sql(db,
          "INSERT INTO game_character(id,account_id,delete_at) VALUES(2002,20,NULL)",
          "INSERT INTO guild_member VALUES(2002,200)");
      SoloGuildProgress.attend(db, 2002L, DAY_1);

      check(guildXp(db, 200L) == LOGIN_XP, "删号重建同账号小号同日入会经验必须零增量");
      check(scalar(db, "SELECT COUNT(*) FROM p3_guild_attendance WHERE cid=2002") == 0,
          "重建小号被拦截后不应写入 p3_guild_attendance");
    }
  }

  /** 场景 3：软删除角色（delete_at IS NOT NULL）、非法 account_id 与新手公会（novice=1）均不发放经验。 */
  private static void verifySoftDeletedAndNoviceGuildRejected(Path dir) throws Exception {
    try (Database db = openSoloDb(dir.resolve("scenario3-softdel-novice.db"))) {
      seedFullSchema(db, true);
      attachCatalog(db, LOGIN_XP);
      sql(db,
          "INSERT INTO game_guild VALUES(300,0,1),(301,1,1)",
          "INSERT INTO game_character(id,account_id,delete_at) VALUES"
              + "(3001,30,'2026-12-29 10:00:00'),(3002,31,NULL),(3003,0,NULL)",
          "INSERT INTO guild_member VALUES(3001,300),(3002,301),(3003,300)");

      SoloGuildProgress.attend(db, 3001L, DAY_1);
      SoloGuildProgress.attend(db, 3002L, DAY_1);
      SoloGuildProgress.attend(db, 3003L, DAY_1);

      check(guildXp(db, 300L) == 0, "软删除角色与 account_id<=0 角色不得为正式公会增加经验");
      check(guildXp(db, 301L) == 0, "新手公会成员不得获得签到经验");
      check(scalar(db, "SELECT COUNT(*) FROM p3_guild_account_attendance") == 0,
          "被拒绝的角色不应残留账号级签到凭证");

      // 同账号 30 的正常角色随后仍可正常签到
      sql(db,
          "INSERT INTO game_character(id,account_id,delete_at) VALUES(3004,30,NULL)",
          "INSERT INTO guild_member VALUES(3004,300)");
      SoloGuildProgress.attend(db, 3004L, DAY_1);
      check(guildXp(db, 300L) == LOGIN_XP, "同账号未删除角色应能正常完成当日签到");
    }
  }

  /** 场景 4：跨业务日（businessDay.plusDays(1)）正常发放新一日经验且新一日同样去重。 */
  private static void verifyNextBusinessDayRollover(Path dir) throws Exception {
    try (Database db = openSoloDb(dir.resolve("scenario4-rollover.db"))) {
      seedFullSchema(db, true);
      attachCatalog(db, LOGIN_XP);
      sql(db,
          "INSERT INTO game_guild VALUES(400,0,1)",
          "INSERT INTO game_character(id,account_id,delete_at) VALUES(4001,40,NULL),(4002,40,NULL)",
          "INSERT INTO guild_member VALUES(4001,400),(4002,400)");

      LocalDate day2 = DAY_1.plusDays(1);
      SoloGuildProgress.attend(db, 4001L, DAY_1);
      SoloGuildProgress.attend(db, 4002L, DAY_1);
      check(guildXp(db, 400L) == LOGIN_XP, "首日双角色仅应发放 1 次经验");

      SoloGuildProgress.attend(db, 4002L, day2);
      SoloGuildProgress.attend(db, 4001L, day2);
      check(guildXp(db, 400L) == 2L * LOGIN_XP, "次日应正常发放新一日 1 次经验且拦截同日次角色");
      check(scalar(db, "SELECT COUNT(*) FROM p3_guild_account_attendance WHERE account_id=40 AND guild_id=400") == 2,
          "两个业务日应记录 2 条账号级签到凭证");
    }
  }

  /** 场景 5：同账号不同正式公会与不同账号同正式公会各自独立按日发放 1 次。 */
  private static void verifyCrossGuildAndCrossAccountIsolation(Path dir) throws Exception {
    try (Database db = openSoloDb(dir.resolve("scenario5-isolation.db"))) {
      seedFullSchema(db, true);
      attachCatalog(db, LOGIN_XP);
      sql(db,
          "INSERT INTO game_guild VALUES(501,0,1),(502,0,1)",
          "INSERT INTO game_character(id,account_id,delete_at) VALUES"
              + "(5001,50,NULL),(5002,50,NULL),(5101,51,NULL)",
          "INSERT INTO guild_member VALUES(5001,501),(5002,502),(5101,501)");

      SoloGuildProgress.attend(db, 5001L, DAY_1);
      SoloGuildProgress.attend(db, 5002L, DAY_1);
      SoloGuildProgress.attend(db, 5101L, DAY_1);
      SoloGuildProgress.attend(db, 5101L, DAY_1);

      check(guildXp(db, 501L) == 2L * LOGIN_XP, "不同账号同正式公会应各自独立发放 1 次");
      check(guildXp(db, 502L) == LOGIN_XP, "同账号不同正式公会应独立发放 1 次");
    }
  }

  /** 场景 6：旧库无账号级去重表时按需建表；addAttendanceXp 失败时整事务原子回滚且后续重试成功。 */
  private static void verifyRollbackAndOnDemandSchema(Path dir) throws Exception {
    try (Database db = openSoloDb(dir.resolve("scenario6-rollback-ondemand.db"))) {
      seedFullSchema(db, false);
      attachCatalog(db, LOGIN_XP);
      sql(db,
          "INSERT INTO game_guild VALUES(600,0,1)",
          "INSERT INTO game_character(id,account_id,delete_at) VALUES(6001,60,NULL),(6002,60,NULL)",
          "INSERT INTO guild_member VALUES(6001,600),(6002,600)",
          "CREATE TRIGGER block_xp BEFORE INSERT ON p3_guild_xp WHEN NEW.gid=600"
              + " BEGIN SELECT RAISE(IGNORE); END");

      boolean failed = false;
      try {
        SoloGuildProgress.attend(db, 6001L, DAY_1);
      } catch (IllegalStateException expected) {
        failed = expected.getCause() != null
            && expected.getCause().getMessage().contains("attendance XP was not saved");
      }
      check(failed, "addAttendanceXp 失败时必须抛出异常");
      check(scalar(db, "SELECT COUNT(*) FROM p3_guild_account_attendance") == 0,
          "经验写入失败后账号级去重表必须整体回滚不残留");
      check(scalar(db, "SELECT COUNT(*) FROM p3_guild_attendance") == 0,
          "经验写入失败后旧角色级签到表必须整体回滚不残留");
      check(guildXp(db, 600L) == 0, "失败事务后公会经验必须保持为 0");

      sql(db, "DROP TRIGGER block_xp");
      SoloGuildProgress.attend(db, 6001L, DAY_1);
      SoloGuildProgress.attend(db, 6002L, DAY_1);
      check(guildXp(db, 600L) == LOGIN_XP, "移除故障触发器后重试应精确发放 1 次并拦截同账号次角色");
    }
  }

  private static Database openSoloDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static void seedFullSchema(Database db, boolean includeAccountTable) throws Exception {
    sql(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,delete_at TEXT)",
        "CREATE TABLE game_guild(id INTEGER PRIMARY KEY,novice INTEGER NOT NULL,level INTEGER NOT NULL DEFAULT 1)",
        "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL)",
        "CREATE TABLE p3_guild_xp(gid INTEGER PRIMARY KEY,xp INTEGER NOT NULL)",
        "CREATE TABLE p3_guild_attendance(cid INTEGER NOT NULL REFERENCES game_character(id)"
            + " ON DELETE CASCADE,day TEXT NOT NULL,PRIMARY KEY(cid,day))");
    if (includeAccountTable) {
      sql(db,
          "CREATE TABLE p3_guild_account_attendance(account_id INTEGER NOT NULL,"
              + "guild_id INTEGER NOT NULL,day TEXT NOT NULL,"
              + "PRIMARY KEY(account_id,guild_id,day))");
    }
  }

  @SuppressWarnings("unchecked")
  private static void attachCatalog(Database db, int loginXp) throws Exception {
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
        List.of(0, 100, 200, 300), loginXp, 2, 1, "GUILD_ATK_01");
    catalogs.put(db, catalog);
  }

  private static long guildXp(Database db, long gid) throws Exception {
    return scalar(db, "SELECT COALESCE(SUM(xp),0) FROM p3_guild_xp WHERE gid=" + gid);
  }

  private static long scalar(Database db, String query) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(query)) {
      check(rs.next(), "查询未返回标量结果: " + query);
      return rs.getLong(1);
    }
  }

  private static void sql(Database db, String... statements) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String statement : statements) {
        st.execute(statement);
      }
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("L146GuildAttendanceAccountGuardTest failed: " + msg);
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
