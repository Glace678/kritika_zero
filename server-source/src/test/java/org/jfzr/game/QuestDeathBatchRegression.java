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
    session.dungeonRunId("owned-quest-run");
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

  public static void mixed(GameContext context, Session session, Database db, String mode) throws Exception {
    seed(db);
    seedSummon(db);
    session.dungeonRunId("owned-mixed-quest-run");
    session.currentStage(STAGE);
    session.villageEntry(false);
    session.dungeonDifficulty(1);
    session.questNpc(31303, NPC);
    session.noteQuestDeath(31303);
    var combat = session.stageRoom().combat();
    combat.registerSummonedNpc(31304, STAGE);
    combat.onMonsterDeath(session, 31304);
    String trigger = switch (mode) {
      case "abort" -> "BEFORE UPDATE OF remaining_count ON character_quest_counter WHEN NEW.kind='SUMMON' "
          + "BEGIN SELECT RAISE(ABORT,'ordinary summon storage fault'); END";
      case "ignore" -> "BEFORE UPDATE OF remaining_count ON character_quest_counter WHEN NEW.kind='SUMMON' "
          + "BEGIN SELECT RAISE(IGNORE); END";
      case "rewrite" -> "AFTER UPDATE OF remaining_count ON character_quest_counter WHEN NEW.kind='SUMMON' "
          + "BEGIN UPDATE character_quest_counter SET remaining_count=OLD.remaining_count WHERE rowid=NEW.rowid; END";
      default -> throw new IllegalArgumentException(mode);
    };
    var sync = new QuestSync(context);
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TRIGGER refuse_summon_batch " + trigger);
      boolean failed = false;
      try {
        sync.drainDeaths(session);
      } catch (IllegalStateException failure) {
        Throwable cause = failure;
        while (cause.getCause() != null) cause = cause.getCause();
        need(cause instanceof java.sql.SQLException, "expected a SQLite fault, not " + cause);
        failed = true;
      }
      var after = rows(db);
      int summons = summonRemaining(db);
      System.out.printf("ORDINARY_MIXED mode=%s failed=%s ordinary=%s summon=%d%n", mode, failed, after, summons);
      need(failed && after.equals(List.of(3, 3)) && summons == 2, "mixed failure must retain all three counters");
      sql.execute("DROP TRIGGER refuse_summon_batch");
    }
    sync.drainDeaths(session);
    need(rows(db).equals(List.of(2, 2)) && summonRemaining(db) == 1, "retained deaths retry together");
    sync.drainDeaths(session);
    need(rows(db).equals(List.of(2, 2)) && summonRemaining(db) == 1, "empty retry double-counted a death");
    System.out.println("PASS ordinary mixed deaths rollback/retry/replay " + mode);
  }

  private static int summonRemaining(Database db) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement();
        var row = sql.executeQuery("SELECT remaining_count FROM character_quest_counter"
            + " WHERE character_id=1 AND quest_id='OwnedSummonC' AND kind='SUMMON'")) {
      need(row.next(), "missing owned summon counter");
      return row.getInt(1);
    }
  }

  private static void seedSummon(Database db) throws Exception {
    String xml = """
        <Quest><CompleteCondition><NpcConditions><item type="Apple::StaticDatabase::Quest::Condition::NpcCondition">
        <SummonNpcHuntingCount type="uint32" value="2"/>
        <ApprovedStages type="array"><item type="wstring" value="Ep01Stage01"/></ApprovedStages>
        </item></NpcConditions></CompleteCondition></Quest>
        """;
    try (var connection = db.open(); var sql = connection.createStatement();
        var rule = connection.prepareStatement("INSERT INTO quest_rule_definition"
            + "(quest_id,category,level,definition_xml,source) VALUES('OwnedSummonC','SIDE',1,?,'owned.xml')")) {
      rule.setString(1, xml);
      rule.executeUpdate();
      sql.execute("INSERT INTO Quest(row_id,Id,Category,StageIds,src_file)"
          + " VALUES(3,'OwnedSummonC','SIDE','Ep01Stage01','owned.xml')");
      sql.execute("INSERT INTO character_quest(character_id,quest_id,state,state_num,source)"
          + " VALUES(1,'OwnedSummonC','ACCEPTED',3,'fixture')");
      sql.execute("INSERT INTO character_quest_counter(character_id,quest_id,kind,target,required_count,remaining_count)"
          + " VALUES(1,'OwnedSummonC','SUMMON','Ep01Stage01',2,2)");
    }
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
