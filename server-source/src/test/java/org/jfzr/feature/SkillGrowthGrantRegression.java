// 【职责】验证真实 SQLite 中免费被动技能的成长等级与事件一起提交。
// 【上下游】从自有 SkillGrowthDao.synchronize 进入；只使用本用例创建的角色、规则和数据库。
// 【不变量】未写入技能或成长事件就不能算成功；重复同步和其他职业均不记账。
// 【复核】普通首次成长、已有付费来源、拒写、完整回滚以及再次同步。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.jfzr.data.dao.SkillGrowthDao;

public final class SkillGrowthGrantRegression {
  private static void require(boolean ok, String why) {
    if (!ok) {
      throw new AssertionError(why);
    }
  }

  static void schema(Connection db) throws SQLException {
    try (var sql = db.createStatement()) {
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER,exp INTEGER,class_id INTEGER)");
      sql.execute("CREATE TABLE ClassInfo(Id TEXT, ClassType INTEGER)");
      sql.execute("CREATE TABLE skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INTEGER)");
      sql.execute("""
          CREATE TABLE Skill(Id TEXT PRIMARY KEY,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillType TEXT,
            SkillDetailInfo_SpToLearn INTEGER,SkillDetailInfo_MinLevelToLearn INTEGER,
            SkillDetailInfo_LearnInterval INTEGER,SkillDetailInfo_MaxLevel INTEGER,
            SkillDetailInfo_AutoLearnSkillLevel INTEGER,SkillDetailInfo_LimitedLevel INTEGER)
          """);
      sql.execute("""
          CREATE TABLE character_skill(character_id INTEGER,skill_id TEXT,level INTEGER,slot_order INTEGER,
            source TEXT,created_at TEXT,updated_at TEXT,PRIMARY KEY(character_id,skill_id))
          """);
      sql.execute("""
          CREATE TABLE character_skill_growth_event(character_id INTEGER,skill_id TEXT,old_level INTEGER,new_level INTEGER)
          """);
      sql.execute("INSERT INTO game_character VALUES(71,7,0,3),(73,7,0,77)");
      sql.execute("INSERT INTO ClassInfo VALUES('Warrior',3),('Other',77)");
    }
  }

  static int number(Connection db, String select) throws SQLException {
    try (var sql = db.createStatement(); var rows = sql.executeQuery(select)) {
      require(rows.next(), "no numeric result");
      return rows.getInt(1);
    }
  }

  private static void seed(Connection db) throws SQLException {
    try (var sql = db.createStatement()) {
      sql.execute("""
          INSERT INTO Skill VALUES('A','Warrior','','PASSIVE',0,1,2,20,8,4),
            ('B','Guest','Warrior|Guest','PASSIVE',0,1,0,9,2,NULL),
            ('C','Other','','PASSIVE',0,1,0,9,2,NULL),('Active','Warrior','','ACTIVE',0,1,0,9,2,NULL),
            ('Paid','Warrior','','PASSIVE',3,1,0,9,2,NULL),('Off','Warrior','','PASSIVE',0,1,0,9,2,NULL)
          """);
      sql.execute("INSERT INTO skill_level_growth_rule SELECT Id,(Id<>'Off') FROM Skill");
      sql.execute("INSERT INTO character_skill(character_id,skill_id,level,source) VALUES(71,'A',2,'paid')");
    }
  }

  private static void ordinary(Connection db) throws Exception {
    try (var transaction = new WriteTxn(db)) {
      SkillGrowthDao.synchronize(db, 71);
      transaction.commit();
    }
  }

  private static void mustRollback(Connection db, String table, String row) throws Exception {
    String trigger = "CREATE TRIGGER ignored_write BEFORE INSERT ON " + table
        + " WHEN NEW.skill_id='" + row + "' BEGIN SELECT RAISE(IGNORE); END";
    try (var sql = db.createStatement()) {
      sql.execute(trigger);
      boolean rejected = false;
      try {
        ordinary(db);
      } catch (SQLException failure) {
        rejected = true;
      }
      require(rejected, "ignored " + table + " write reported as granted");
      require(number(db, "SELECT count(*) FROM character_skill_growth_event") == 0, "phantom event");
      require(number(db, "SELECT level FROM character_skill WHERE skill_id='A'") == 2, "earlier skill not rolled back");
      sql.execute("DROP TRIGGER ignored_write");
    }
  }

  public static void main(String[] args) throws Exception {
    Path path = Path.of(args[0]).toAbsolutePath();
    require(!Files.exists(path), "fresh owned fixture only");
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + path)) {
      schema(db);
      seed(db);
      mustRollback(db, "character_skill", "B");
      mustRollback(db, "character_skill_growth_event", "B");
      ordinary(db);
      ordinary(db);
      require(number(db, "SELECT count(*) FROM character_skill") == 2, "ineligible rule applied");
      require(number(db, "SELECT count(*) FROM character_skill_growth_event") == 2, "duplicate grant");
      require(number(db, "SELECT count(*) FROM character_skill WHERE skill_id='A' AND level=4 AND source='paid'") == 1,
          "paid source or level changed");
      String newGrant = "SELECT count(*) FROM character_skill_growth_event WHERE skill_id='B'"
          + " AND old_level IS NULL AND new_level=2";
      require(number(db, newGrant) == 1,
          "new skill must not invent an old level");
    }
    System.out.println("PASS actual skill grants with two ignored writes, exact rollback, retry" +
        " and no duplicate event");
  }
}
