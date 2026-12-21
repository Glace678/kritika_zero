// 【职责】用原创最小角色、升级曲线与无自动技能的普通 SQLite 库验证经验奖励。
// 【入口】调用真实 CharacterProgressionDao.grant；无需游戏密码、资源或原玩家数据。
// 【不变量】同一事件最多入账一次，跨级逐档扣经验和派技能点，满级保持原规则。
// 【复核】可同时对基线与候选 JAR 运行；逐项断言角色、技能点及事件明细。
package org.jfzr.data;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import org.jfzr.data.dao.CharacterProgressionDao;

public final class Phase19ProgressionProof {
  private static void schema(Connection db) throws Exception {
    var sql = List.of(
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id,level,exp,updated_at)",
        "CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,skill_points,updated_at)",
        "CREATE TABLE character_exp_event(character_id,event_key,amount,source,old_level,new_level,"
            + "old_exp,new_exp,old_sp,new_sp,base_amount,multiplier, UNIQUE(character_id,event_key))",
        "CREATE TABLE gameplay_setting(key PRIMARY KEY,value)",
        "CREATE TABLE character_exp_curve(level PRIMARY KEY,required_exp)",
        "CREATE TABLE skill_level_growth_rule(skill_id,enabled)",
        "CREATE TABLE Skill(Id,OwnerClassType,UsableClassTypeList,SkillType,SkillDetailInfo_MinLevelToLearn,"
            + "SkillDetailInfo_LearnInterval,SkillDetailInfo_MaxLevel,SkillDetailInfo_AutoLearnSkillLevel,"
            + "SkillDetailInfo_LimitedLevel,SkillDetailInfo_SpToLearn)",
        "CREATE TABLE ClassInfo(Id,ClassType)",
        "CREATE TABLE SkillPointInfo(row_id,Id)",
        "CREATE TABLE SkillPointPerLevelInfo(row_id,LevelRange,GainSkillPoint,_parent_table,_parent_row_id)",
        "INSERT INTO game_character VALUES(7,1,1,0,NULL)",
        "INSERT INTO gameplay_setting VALUES('progression.max_level','3'),('progression.experience_multiplier','2')",
        "INSERT INTO character_exp_curve VALUES(1,10),(2,20),(3,50)",
        "INSERT INTO ClassInfo VALUES('Fixture',1)",
        "INSERT INTO SkillPointInfo VALUES(1,'Fixture')",
        "INSERT INTO SkillPointPerLevelInfo VALUES(1,'(2,3)',4,'SkillPointInfo','1')");
    try (var statement = db.createStatement()) {
      for (String line : sql) {
        statement.execute(line);
      }
    }
  }

  private static void need(boolean condition, String what) {
    if (!condition) {
      throw new AssertionError(what);
    }
  }

  private static void run(Connection db) throws Exception {
    var first = CharacterProgressionDao.grant(db, 7, "own-quest", 15, "fixture");
    var level3 = new CharacterProgressionDao.State(3, 0, 8);
    need(first.applied() && first.amount() == 30 && first.after().equals(level3), "two level transitions");
    var duplicate = CharacterProgressionDao.grant(db, 7, "own-quest", 15, "fixture");
    need(!duplicate.applied() && duplicate.after().equals(level3), "repeat payout");
    var capped = CharacterProgressionDao.grant(db, 7, "next-quest", 100, "fixture");
    need(capped.after().equals(new CharacterProgressionDao.State(3, 50, 8)), "max-level cap");
    try (var statement = db.createStatement()) {
      statement.execute("DELETE FROM character_exp_curve WHERE level=3");
    }
    try {
      CharacterProgressionDao.grant(db, 7, "missing-curve", 1, "fixture");
      throw new AssertionError("missing curve silently credited");
    } catch (IllegalStateException expected) {
      need(expected.getMessage().contains("Missing experience curve"), "unexpected failure");
    }
    need(CharacterProgressionDao.state(db, 7).equals(capped.after()), "failed grant changed character");
    try (var query = db.createStatement(); var result = query.executeQuery(
        "SELECT COUNT(*),SUM(amount),SUM(base_amount),SUM(multiplier) FROM character_exp_event")) {
      need(result.next() && result.getInt(1) == 2 && result.getInt(2) == 230
          && result.getInt(3) == 115 && result.getInt(4) == 4, "event accounting");
    }
    System.out.println("PASS two levels, exact threshold, 8 SP, idempotent repeat, cap 50, two ledger rows, missing curve unchanged");
  }

  public static void main(String[] args) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      schema(db);
      run(db);
    }
  }
}
