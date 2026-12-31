/* 【模块职责】通过已有转职迁移回归入口核对实际本地考官与试炼导师写入收据。
 * 【上下游】自有合成静态 XML、零玩家 SQLite；不读取安装目录或任何用户存档。
 * 【不变量】遗留已有合法记录可补标记，局部失败必须回滚并允许下一次正常重试。
 * 【修改指南】旧失败触发器必须保留，分别验证首次导入、部分写、来源改写和重启。
 */
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.PromotionMigration;

final class PromotionMentorReceiptCases {
  private PromotionMentorReceiptCases() {}

  private static void apply(PromotionOptionalActionRegression.Fixture fixture) throws Exception {
    try (var db = fixture.open()) {
      PromotionMigration.apply(db, fixture.resource().toString());
    }
  }

  private static void tables(Statement sql) throws Exception {
    sql.execute("CREATE TABLE promotion_local_npc(quest_id TEXT,stage_id TEXT,npc_id TEXT,source TEXT NOT NULL,"
        + "PRIMARY KEY(quest_id,stage_id,npc_id))");
    sql.execute("CREATE TABLE promotion_trial_mentor(stage_id TEXT,npc_id TEXT,trainer_id TEXT,source TEXT NOT NULL,"
        + "PRIMARY KEY(stage_id,npc_id,trainer_id))");
  }

  private static void seedSecond(Statement sql, java.sql.Connection connection) throws Exception {
    sql.execute("INSERT INTO StageInfo VALUES(3,'FixtureSecondTrial','TRAIN')");
    sql.execute("INSERT INTO Sector VALUES(13,'3')");
    sql.execute("INSERT INTO PopInfo VALUES('FixtureMentor','13','Apple::Sdb::Sector')");
    String rule = PromotionOptionalActionRegression.RULE.replace("<item value=\"FixtureOrdinary\"/>",
        "<item value=\"FixtureSecondTrial\"/><item value=\"FixtureOrdinary\"/>");
    try (var edit = connection.prepareStatement("UPDATE quest_rule_definition SET definition_xml=?")) {
      edit.setString(1, rule);
      if (edit.executeUpdate() != 1) {
        throw new SQLException("missing test quest");
      }
    }
  }

  private static void checkCount(Statement sql, String query, int expected, String label) throws Exception {
    PromotionOptionalActionRegression.check(
        PromotionOptionalActionRegression.count(sql, query) == expected, label);
  }

  private static void assertReceipts(PromotionOptionalActionRegression.Fixture fixture, int expected)
      throws Exception {
    try (var db = fixture.open();
        var connection = db.open();
        var sql = connection.createStatement()) {
      checkCount(sql, PromotionOptionalActionRegression.MARKER, expected == 0 ? 0 : 1, "local marker");
      checkCount(sql, "SELECT count(*) FROM promotion_local_npc", expected, "local rows");
      checkCount(sql, "SELECT count(*) FROM promotion_trial_mentor", expected, "trial rows");
      checkCount(sql, "SELECT count(*) FROM promotion_local_npc WHERE stage_id='FixtureOrdinary'", 0,
          "normal map local grants");
      checkCount(sql, "SELECT count(*) FROM promotion_trial_mentor WHERE stage_id='FixtureOrdinary'", 0,
          "normal map mentor grants");
      checkCount(sql, "SELECT count(*) FROM game_character", 0, "only static test rows");
      checkCount(sql, "SELECT count(*) FROM promotion_local_npc WHERE quest_id='FixturePromotion' AND "
          + "npc_id='FixtureTrainer' AND replace(source,char(92),'/')='Action/QuestNpc/FixtureMentorActions.xml'",
          expected, "exact known authored local source");
      checkCount(sql, "SELECT count(*) FROM promotion_trial_mentor WHERE npc_id='FixtureMentor' AND "
          + "trainer_id='FixtureTrainer'", expected, "correct runtime mentor identity");
    }
  }

  private static String trigger(String mode) {
    return switch (mode) {
      case "local-ignore" -> "BEFORE INSERT ON promotion_local_npc WHEN new.stage_id='FixtureSecondTrial'"
          + " BEGIN SELECT RAISE(IGNORE); END";
      case "local-rewrite" -> "AFTER INSERT ON promotion_local_npc WHEN new.stage_id='FixtureSecondTrial'"
          + " BEGIN UPDATE promotion_local_npc SET source='Action/QuestNpc/Other.xml'"
          + " WHERE stage_id=new.stage_id; END";
      case "trial-ignore" -> "BEFORE INSERT ON promotion_trial_mentor WHEN new.stage_id='FixtureSecondTrial'"
          + " BEGIN SELECT RAISE(IGNORE); END";
      case "trial-delete" -> "AFTER INSERT ON promotion_trial_mentor WHEN new.stage_id='FixtureSecondTrial'"
          + " BEGIN DELETE FROM promotion_trial_mentor WHERE stage_id=new.stage_id; END";
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static void rejectInterrupted(PromotionOptionalActionRegression.Fixture fixture, String mode)
      throws Exception {
    try {
      apply(fixture);
      throw new AssertionError("unwritten promotion mentor reported success: " + mode);
    } catch (IllegalStateException failure) {
      if (!(failure.getCause() instanceof SQLException sql)
          || !sql.getMessage().startsWith("Promotion ")) {
        throw failure;
      }
    }
    assertReceipts(fixture, 0);
    try (var db = fixture.open();
        var connection = db.open();
        var sql = connection.createStatement()) {
      checkCount(sql, "SELECT count(*) FROM gameplay_setting", 0, "rolled back defaults");
      sql.execute("DROP TRIGGER interrupted_mentor");
    }
  }

  static void run(PromotionOptionalActionRegression.Fixture fixture, String mode) throws Exception {
    PromotionOptionalActionRegression.putAction(fixture, PromotionOptionalActionRegression.ACTION);
    boolean existing = mode.equals("existing");
    try (var db = fixture.open();
        var connection = db.open();
        var sql = connection.createStatement()) {
      tables(sql);
      if (existing) {
        sql.execute("INSERT INTO promotion_local_npc VALUES('FixturePromotion','FixtureTrial','FixtureTrainer',"
            + "'Action/QuestNpc/FixtureMentorActions.xml')");
      } else {
        seedSecond(sql, connection);
        sql.execute("CREATE TRIGGER interrupted_mentor " + trigger(mode));
      }
    }
    if (!existing) {
      rejectInterrupted(fixture, mode);
    }
    int expected = existing ? 1 : 2;
    apply(fixture);
    assertReceipts(fixture, expected);
    apply(fixture);
    assertReceipts(fixture, expected);
    System.out.println("PROMOTION_MENTOR " + mode + " durable state/retry PASS");
  }
}
