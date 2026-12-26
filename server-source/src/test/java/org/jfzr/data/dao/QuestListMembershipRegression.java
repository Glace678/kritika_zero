// 【职责】通过现役 QuestDao 验证地图和前置任务的精确成员匹配、历史大小写与稳定顺序。
// 【上下游】W03 用新建角色空库和合成任务，读取正常 DAO，不连接客户端。
// 【不变量】前缀、下划线和百分号不得把另一张图或另一项任务混入；前置历史行保留重复。
// 【复核】普通单项、多项、标点、空输入、大小写与 NPC 精确查询。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import org.jfzr.data.Database;

public final class QuestListMembershipRegression {
  private static void same(List<String> actual, String... expected) {
    if (!actual.equals(List.of(expected))) {
      throw new AssertionError("wrong authored membership: " + actual);
    }
  }

  private static void seed(Connection db) throws Exception {
    try (var sql = db.createStatement()) {
      sql.execute("""
          CREATE TABLE Quest(row_id INTEGER PRIMARY KEY,Id TEXT,AcceptNpc TEXT,
                             StageIds TEXT,AcceptCondition_PrecedingQuests TEXT)
          """);
      sql.execute("""
          INSERT INTO Quest VALUES(1,'QuestB','NPC_1','Ep01|Map_A|Percent%|Bang!','Q10|NEED_A'),
            (2,'QuestC','Other','Ep010|MapXA|PercentX|BangX','Q100|NEEDXA'),
            (3,'QuestA','NPC_1','ep01','q10'),(4,'QuestB','NPC_1','Ep01','Q10'),
            (5,'   ','NPC_1',NULL,NULL)
          """);
    }
  }

  private static void indexPaths(Connection db, String sql, String index) throws Exception {
    int branches;
    try (var plan = db.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
      plan.setString(1, "Ep01");
      plan.setString(2, "%|Ep01|%");
      try (var rows = plan.executeQuery()) {
        branches = countIndexSearches(rows, index);
      }
    }
    if (branches != 2) {
      throw new AssertionError("single and list branches must both seek " + index + ": " + branches);
    }
  }

  private static int countIndexSearches(java.sql.ResultSet rows, String index) throws Exception {
    int count = 0;
    while (rows.next()) {
      String detail = rows.getString("detail");
      if (detail.contains("SEARCH Quest") && detail.contains(index)) {
        count++;
      }
    }
    return count;
  }

  public static void main(String[] args) throws Exception {
    Path file = Path.of(args[0]).toAbsolutePath();
    if (Files.exists(file)) {
      throw new IllegalArgumentException("new private fixture only");
    }
    try (var db = new Database(file.toString())) {
      try (var connection = db.open(); var setup = connection.createStatement()) {
        setup.execute("CREATE VIEW Quest AS SELECT 'x' AS Id,'y' AS StageIds,'z' AS AcceptCondition_PrecedingQuests");
      }
      db.applySchema();
      try (var connection = db.open(); var setup = connection.createStatement()) {
        setup.execute("DROP VIEW Quest");
        seed(connection);
      }
      db.applySchema();
      try (var connection = db.open()) {
        indexPaths(connection, QuestDefinitionStore.STAGE_MEMBERS, "idx_quest_stage_members");
        indexPaths(connection, QuestDefinitionStore.PREREQUISITE_MEMBERS, "idx_quest_prerequisite_members");
      }
      var quest = new QuestDao(db);
      same(quest.questsOfStage("Ep01"), "QuestA", "QuestB");
      same(quest.questsOfStage("Map_A"), "QuestB");
      same(quest.questsOfStage("Percent%"), "QuestB");
      same(quest.questsOfStage("Bang!"), "QuestB");
      same(quest.questsOfStage("Ep01|Map_A"));
      same(quest.questsOfStage(null));
      same(quest.questsPrecedingOf("Q10"), "QuestB", "QuestA", "QuestB");
      same(quest.questsPrecedingOf("NEED_A"), "QuestB");
      same(quest.questsPrecedingOf("  "));
      same(quest.acceptQuestsOfNpc("NPC_1"), "QuestA", "QuestB");
    }
    System.out.println("PASS literal quest and stage membership, order, duplicates and NPC selectors");
  }
}
