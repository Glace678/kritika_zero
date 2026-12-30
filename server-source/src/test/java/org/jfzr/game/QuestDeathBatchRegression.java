// 【模块职责】通过正式房间任务同步复现多任务死亡批次的原子回滚和一次性重试。
// 【上游入口与下游输出】仅使用 PhaseB 新库、合成任务和自有 EmbeddedChannel。
// 【线程模型与不变量】同一房间事件循环串行；失败后保持原死亡，不重新登记即可重试。
// 【安全修改指南】不得用实际玩家记录或外部游戏客户端作为合成用例。
package org.jfzr.game;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.session.Session;

public final class QuestDeathBatchRegression {
  private static final String STAGE = "Ep01Stage01";
  private static final String NPC = "OwnedBatchNpc";
  private static final List<String> QUESTS = List.of("OwnedBatchA", "OwnedBatchB");

  private QuestDeathBatchRegression() {}

  public static void run(GameContext context, Session session, Database db) throws Exception {
    seed(db);
    var sync = new QuestSync(context);
    session.currentStage(STAGE);
    session.villageEntry(false);
    session.dungeonDifficulty(1);
    session.questNpc(31301, NPC);
    session.noteQuestDeath(31301);
    var before = rows(db);
    need(before.equals(List.of(3, 3)), "initial ordinary objectives");
    forceSecondQuestFailure(db, sync, session);
    var failed = rows(db);
    sync.drainDeaths(session);
    var retry = rows(db);
    sync.drainDeaths(session);
    var repeated = rows(db);
    System.out.printf("ORDINARY_DEATH_BATCH before=%s failure=%s retry=%s repeat=%s%n",
        before, failed, retry, repeated);
    need(failed.equals(before), "failure must not partially commit earlier quest");
    need(retry.equals(List.of(2, 2)), "same queued death must commit both tasks after fault lifted");
    need(repeated.equals(retry), "empty retry must not decrement");
    secondDeath(sync, session, db);
    System.out.println("PASS ordinary queued multi-quest deaths rollback and exactly-once retry");
  }

  private static void seed(Database db) throws Exception {
    String xml = """
        <item><StageIds type="array"><item type="wstring" value="Ep01Stage01"/></StageIds>
          <CompleteCondition><NpcConditions type="array">
            <item type="Apple::StaticDatabase::Quest::Condition::NpcCondition">
              <Type type="NpcConditionType" value="ID"/><Key type="wstring" value="OwnedBatchNpc"/>
              <Value type="uint32" value="3"/>
              <ApprovedStages type="array"><item type="wstring" value="Ep01Stage01"/></ApprovedStages>
            </item>
          </NpcConditions></CompleteCondition></item>
        """;
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("INSERT INTO Quest(row_id,Id,Category,StageIds,src_file) VALUES"
          + "(1,'OwnedBatchA','SIDE','Ep01Stage01','owned.xml'),"
          + "(2,'OwnedBatchB','SIDE','Ep01Stage01','owned.xml')");
      sql.execute("INSERT INTO NpcCondition(row_id,Type,Key,Value,ApprovedStages,_parent_table,_parent_row_id,_ordinal)"
          + " VALUES(1,'ID','OwnedBatchNpc','3','Ep01Stage01','Quest','1','0'),"
          + "(2,'ID','OwnedBatchNpc','3','Ep01Stage01','Quest','2','0')");
      for (String quest : QUESTS) {
        insertQuest(connection, quest, xml);
      }
    }
  }

  private static void insertQuest(java.sql.Connection db, String quest, String xml) throws Exception {
    try (var rule = db.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,'SIDE',1,?,'owned.xml')");
        var state = db.prepareStatement("INSERT INTO character_quest(character_id,quest_id,state,state_num,source)"
            + " VALUES(1,?,'ACCEPTED',3,'fixture')");
        var objective = db.prepareStatement("INSERT INTO character_quest_objective VALUES(1,?,'ID',?,3,3,?)")) {
      rule.setString(1, quest);
      rule.setString(2, xml);
      rule.executeUpdate();
      state.setString(1, quest);
      state.executeUpdate();
      objective.setString(1, quest);
      objective.setString(2, NPC);
      objective.setString(3, STAGE);
      objective.executeUpdate();
    }
  }

  private static void forceSecondQuestFailure(Database db, QuestSync sync, Session session) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TRIGGER refuse_death_batch BEFORE UPDATE OF remaining_count ON character_quest_objective"
          + " WHEN NEW.character_id=1 AND NEW.quest_id='OwnedBatchB'"
          + " BEGIN SELECT RAISE(ABORT,'ordinary-second-quest-fault'); END");
      try {
        sync.drainDeaths(session);
        throw new AssertionError("second quest storage failure was swallowed");
      } catch (IllegalStateException error) {
        var cause = (Throwable) error;
        while (cause.getCause() != null) {
          cause = cause.getCause();
        }
        need(cause.getMessage().contains("ordinary-second-quest-fault"), "unexpected storage failure: " + cause);
      } finally {
        sql.execute("DROP TRIGGER refuse_death_batch");
      }
    }
  }

  private static List<Integer> rows(Database db) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement();
        var results = sql.executeQuery("SELECT remaining_count FROM character_quest_objective"
            + " WHERE character_id=1 AND quest_id IN ('OwnedBatchA','OwnedBatchB') ORDER BY quest_id")) {
      var values = new ArrayList<Integer>();
      while (results.next()) {
        values.add(results.getInt(1));
      }
      return values;
    }
  }

  private static void secondDeath(QuestSync sync, Session session, Database db) throws Exception {
    session.questNpc(31302, NPC);
    session.noteQuestDeath(31302);
    sync.drainDeaths(session);
    need(rows(db).equals(List.of(1, 1)), "second real queue entry must decrement once");
    session.noteQuestDeath(31302);
    sync.drainDeaths(session);
    need(rows(db).equals(List.of(1, 1)), "same room serial does not duplicate death");
  }

  private static void need(boolean accepted, String message) {
    if (!accepted) {
      throw new AssertionError(message);
    }
  }
}
