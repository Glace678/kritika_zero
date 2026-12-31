/* 【模块职责】真实 SQLite 转职事务失败与正常重试回归。
 * 【上下游】PromotionOptionalActionRegression 的独立合成库与生产 CharacterPromotionDao。
 * 【不变量】所有快照、技能、SP、历史与任务删减同事务提交；零写不得冒充成功。
 * 【修改指南】覆盖局部被忽略写、正常重复默认技、未变角色及关闭重开落盘。
 */
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.QuestRulesDao;

final class PromotionGrantReceiptCases {
  private PromotionGrantReceiptCases() {}

  private static String trigger(String mode) {
    return switch (mode) {
      case "skill-backup" -> "INSERT ON character_promotion_skill_backup WHEN new.skill_id='BarB'";
      case "sp-backup" -> "INSERT ON character_promotion_sp_backup";
      case "skill-remove" -> "DELETE ON character_skill WHEN old.character_id=7 AND old.skill_id='BarB'";
      case "skill-grant" -> "INSERT ON character_skill WHEN new.skill_id='FixtureLearnA'";
      case "slot" -> "UPDATE OF slot_order ON character_skill WHEN old.skill_id='FixtureLearnB'";
      case "sp" -> "UPDATE ON character_progression WHEN old.character_id=7";
      case "history" -> "INSERT ON character_class_change";
      case "old-offer" -> "DELETE ON character_quest WHEN old.character_id=7 AND old.quest_id='OldOffer'";
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static void seed(Connection connection, Statement sql) throws Exception {
    PromotionOptionalActionRegression.abilitySchema(sql);
    PromotionOptionalActionRegression.promotionSchema(sql);
    PromotionOptionalActionRegression.promotionRule(connection, "Promotion", List.of("FixtureBase"));
    PromotionOptionalActionRegression.promotionRule(connection, "OldOffer", List.of("FixtureBase"));
    PromotionOptionalActionRegression.promotionRule(connection, "BothOffer",
        List.of("FixtureBase", "FixtureAdvanced"));
    sql.execute("INSERT INTO character_skill(character_id,skill_id,level,source,slot_order)"
        + " VALUES(7,'RoleSkill_Fixture',2,'base',4)");
    sql.execute("INSERT INTO character_quest VALUES"
        + "(7,'OldOffer','AVAILABLE'),(7,'BothOffer','AVAILABLE'),(8,'OldOffer','AVAILABLE')");
  }

  private static String snapshot(Statement sql) throws Exception {
    var result = new StringBuilder();
    for (String query : List.of(
        "SELECT id,level,class_id FROM game_character ORDER BY id",
        "SELECT character_id,skill_points FROM character_progression ORDER BY character_id",
        "SELECT character_id,skill_id,level,source,slot_order FROM character_skill ORDER BY character_id,skill_id",
        "SELECT * FROM character_promotion_skill_backup ORDER BY character_id,quest_id,skill_id",
        "SELECT * FROM character_promotion_sp_backup ORDER BY character_id,quest_id",
        "SELECT * FROM character_class_change ORDER BY character_id,quest_id",
        "SELECT * FROM character_quest ORDER BY character_id,quest_id,state",
        "SELECT * FROM character_protocol_skill ORDER BY character_id,skill_id",
        "SELECT * FROM character_skill_event ORDER BY character_id,skill_id,event_id")) {
      appendRows(sql, query, result);
    }
    return result.toString();
  }

  private static void appendRows(Statement sql, String query, StringBuilder result) throws SQLException {
    result.append(query).append(':');
    try (var rows = sql.executeQuery(query)) {
      int columns = rows.getMetaData().getColumnCount();
      while (rows.next()) {
        for (int column = 1; column <= columns; column++) {
          result.append(rows.getString(column)).append('|');
        }
        result.append(';');
      }
    }
  }

  private static CharacterPromotionDao.Change grant(Connection connection) throws Exception {
    connection.setAutoCommit(false);
    try {
      var change = CharacterPromotionDao.grant(connection, 7, QuestRulesDao.find(connection, "Promotion"));
      connection.commit();
      return change;
    } catch (Exception failure) {
      connection.rollback();
      throw failure;
    } finally {
      connection.setAutoCommit(true);
    }
  }

  private static void count(Statement sql, String query, int expected) throws Exception {
    PromotionOptionalActionRegression.check(
        PromotionOptionalActionRegression.count(sql, query) == expected, query);
  }

  private static void verify(Statement sql) throws Exception {
    count(sql, "SELECT count(*) FROM game_character WHERE (id=7 AND class_id=2) OR (id=8 AND class_id=1)", 2);
    count(sql, "SELECT count(*) FROM character_promotion_skill_backup WHERE character_id=7 AND quest_id='Promotion'", 3);
    count(sql, "SELECT count(*) FROM character_promotion_sp_backup WHERE character_id=7 AND quest_id='Promotion'", 1);
    count(sql, "SELECT count(*) FROM character_class_change WHERE character_id=7 AND new_class='FixtureAdvanced'", 1);
    count(sql, "SELECT count(*) FROM character_skill WHERE character_id=7 AND skill_id='FixtureLearnB' AND slot_order=6", 1);
    count(sql, "SELECT count(*) FROM character_skill WHERE character_id=7 AND skill_id LIKE 'Bar%'", 0);
    count(sql, "SELECT count(*) FROM character_skill WHERE character_id=7 AND skill_id='RoleSkill_Fixture' AND level=2", 1);
    count(sql, "SELECT count(*) FROM character_skill WHERE character_id=8 AND skill_id='Other' AND slot_order=1", 1);
    count(sql, "SELECT count(*) FROM character_quest WHERE character_id=7 AND quest_id='OldOffer'", 0);
    count(sql, "SELECT count(*) FROM character_quest WHERE quest_id='BothOffer' OR character_id=8", 2);
  }

  private static void rejectUnwritten(Connection connection, Statement sql, String mode) throws Exception {
    if (mode.equals("normal")) {
      return;
    }
    sql.execute("CREATE TRIGGER ignored_write BEFORE " + trigger(mode) + " BEGIN SELECT RAISE(IGNORE); END");
    try {
      grant(connection);
      throw new AssertionError("unwritten promotion operation committed: " + mode);
    } catch (SQLException expected) {
      System.out.println("Primary receipt failure: " + expected.getMessage());
    }
  }

  private static String setup(Path file, String mode) throws Exception {
    try (var db = new Database(file.toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      seed(connection, sql);
      String initial = snapshot(sql);
      rejectUnwritten(connection, sql, mode);
      return initial;
    }
  }

  private static void rejectRepeat(Connection connection, Statement sql) throws Exception {
    String finished = snapshot(sql);
    try {
      grant(connection);
      throw new AssertionError("ordinary repeated class transition committed");
    } catch (IllegalArgumentException expected) {
      PromotionOptionalActionRegression.check(finished.equals(snapshot(sql)),
          "repeated promotion mutated state");
    }
  }

  private static void retry(Path file, String mode, String initial) throws Exception {
    try (var db = new Database(file.toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      PromotionOptionalActionRegression.check(initial.equals(snapshot(sql)),
          "partial promotion persisted: " + mode);
      if (!mode.equals("normal")) {
        sql.execute("DROP TRIGGER ignored_write");
      }
      var change = grant(connection);
      PromotionOptionalActionRegression.check(
          change.grantedSkills().equals(List.of("FixtureLearnB", "FixtureLearnA"))
              && change.removedSkills().size() == 2, "normal promotion receipts");
      verify(sql);
      rejectRepeat(connection, sql);
    }
  }

  static void run(Path root, String mode) throws Exception {
    Path file = root.resolve("grant-" + mode + ".sqlite");
    String initial = setup(file, mode);
    retry(file, mode, initial);
    try (var db = new Database(file.toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      verify(sql);
    }
    System.out.println("PASS full promotion transaction receipt rollback/retry/reopen " + mode);
  }
}
