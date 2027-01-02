// 【模块职责】验证非 ID 击杀（RANK/RACE/GROUP）、广义 EnhanceItems 推进与完成条件支持度单一真源。
// 【上游入口与下游输出】在隔离 SQLite 正式 schema 夹具上调用 QuestRuntimeDao、QuestDao 与 QuestDeadlockDoctor。
// 【线程模型与不变量】单线程隔离库运行，不触碰真实存档；核对状态转换、计数、拒绝码与只读诊断。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整完成条件白名单、非 ID 击杀或强化推进后重跑本回归。
package org.jfzr.data.dao;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.RunMetrics;
import org.jfzr.data.Database;
import org.jfzr.world.quest.QuestDeadlockDoctor;

public final class QuestSubObjectivesRegression {
  private static final long ACCOUNT = 1L;
  private static final long OWNER = 101L;
  private static final String STAGE = "Ep01Stage02";
  private static final String OTHER_STAGE = "Ep01Stage03";
  private static final List<String> GRADES = List.of("NORMAL", "MAGIC", "RARE", "EPIC", "LEGEND");

  private QuestSubObjectivesRegression() {}

  public static void main(String[] args) throws Exception {
    Path file = args.length > 0
        ? Path.of(args[0]).toAbsolutePath()
        : Files.createTempDirectory("quest-subobjectives-").resolve("regression.db");
    if (Files.exists(file)) {
      throw new IllegalArgumentException("Expected fresh isolated db path: " + file);
    }
    try (var db = new Database(file.toString())) {
      seedSchema(db);
      verifyNonIdKills(db);
      verifyMixedCaseAttributeObjectives(db);
      verifyNonePlaceholderObjectives(db);
      verifyLegacyMixedCaseGhostRepairAndReadOnlyInspect(db, file);
      verifyGeneralizedEnhance(db);
      verifyUnsupportedGatingAndDoctor(db, file);
    }
    System.out.println("PASS QuestSubObjectivesRegression");
  }

  private static void verifyNonIdKills(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db);
    var questDao = new QuestDao(db);

    check(runtime.accept(OWNER, "Q_KILL_RANK").ok(), "RANK quest accept failed");
    check(!questDao.recordKill(OWNER, "Q_KILL_RANK", STAGE, "NPC_NORMAL_1"), "NORMAL must not match ELITE");
    check(!questDao.recordKill(OWNER, "Q_KILL_RANK", OTHER_STAGE, "NPC_ELITE_1"), "Wrong stage must not match");
    check(remainingObjective(db, "Q_KILL_RANK", "RANK", "ELITE") == 1, "RANK count changed on negative control");
    check("NOT_COMPLETABLE".equals(runtime.complete(OWNER, "Q_KILL_RANK", "", false).code()), "RANK premature complete");
    check(questDao.recordKill(OWNER, "Q_KILL_RANK", STAGE, "NPC_ELITE_1"), "ELITE kill must match RANK");
    check(remainingObjective(db, "Q_KILL_RANK", "RANK", "ELITE") == 0, "RANK remaining_count must be 0");
    check("COMPLETABLE".equals(questDao.stateOf(OWNER, "Q_KILL_RANK")), "RANK must transition to COMPLETABLE");
    check(runtime.complete(OWNER, "Q_KILL_RANK", "", false).ok(), "RANK complete failed");

    check(runtime.accept(OWNER, "Q_KILL_RACE").ok(), "RACE quest accept failed");
    check(!questDao.recordKill(OWNER, "Q_KILL_RACE", STAGE, "NPC_ELITE_1"), "Undead must not match Goblin");
    check(questDao.recordKill(OWNER, "Q_KILL_RACE", STAGE, "NAMED_GOBLIN_CHIEF"), "NamedNpc inherited RACE must match");
    check(remainingObjective(db, "Q_KILL_RACE", "RACE", "Goblin") == 0, "RACE remaining_count must be 0");
    check(runtime.complete(OWNER, "Q_KILL_RACE", "", false).ok(), "RACE complete failed");

    check(runtime.accept(OWNER, "Q_KILL_GROUP").ok(), "GROUP quest accept failed");
    check(!questDao.recordKill(OWNER, "Q_KILL_GROUP", STAGE, "NPC_NORMAL_1"), "Wrong GroupId must not match");
    check(questDao.recordKill(OWNER, "Q_KILL_GROUP", OTHER_STAGE, "NPC_GROUP_1"), "Matching GroupId must match");
    check(remainingObjective(db, "Q_KILL_GROUP", "GROUP", "BanditSquad") == 0, "GROUP remaining_count must be 0");
    check(runtime.complete(OWNER, "Q_KILL_GROUP", "", false).ok(), "GROUP complete failed");

    check(runtime.accept(OWNER, "Q_KILL_ID").ok(), "ID quest accept failed");
    check(questDao.recordKill(OWNER, "Q_KILL_ID", STAGE, "NPC_NORMAL_1"), "ID kill parity failed");
    check(runtime.complete(OWNER, "Q_KILL_ID", "", false).ok(), "ID complete failed");
  }

  private static void verifyMixedCaseAttributeObjectives(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db);
    var questDao = new QuestDao(db);

    check(runtime.accept(OWNER, "Q_MIXED_RANK").ok(), "Mixed-case Rank accept failed");
    questDao.initializeObjectives(OWNER, "Q_MIXED_RANK");
    questDao.initializeObjectives(OWNER, "Q_MIXED_RANK");
    check(objectiveRowCount(db, OWNER, "Q_MIXED_RANK") == 1,
        "Mixed-case Rank must keep strictly 1 objective row after repeated initializeObjectives");
    check(remainingObjective(db, "Q_MIXED_RANK", "RANK", "BOSS") == 1,
        "Mixed-case Rank must be stored with uppercase RANK");
    check(questDao.recordKill(OWNER, "Q_MIXED_RANK", STAGE, "NPC_BOSS_1"), "BOSS kill must match Rank");
    check(remainingObjective(db, "Q_MIXED_RANK", "RANK", "BOSS") == 0, "RANK remaining_count must be 0");
    check("COMPLETABLE".equals(questDao.stateOf(OWNER, "Q_MIXED_RANK")),
        "Mixed-case Rank must transition to COMPLETABLE");
    check(runtime.complete(OWNER, "Q_MIXED_RANK", "", false).ok(), "Mixed-case Rank complete failed");

    check(runtime.accept(OWNER, "Q_MIXED_GROUP").ok(), "Mixed-case Group accept failed");
    questDao.initializeObjectives(OWNER, "Q_MIXED_GROUP");
    check(objectiveRowCount(db, OWNER, "Q_MIXED_GROUP") == 1,
        "Mixed-case Group must keep strictly 1 row");
    check(remainingObjective(db, "Q_MIXED_GROUP", "GROUP", "BanditSquad") == 1,
        "Mixed-case Group must be stored with uppercase GROUP");
    check(questDao.recordKill(OWNER, "Q_MIXED_GROUP", OTHER_STAGE, "NPC_GROUP_1"),
        "Mixed-case Group kill must match");
    check("COMPLETABLE".equals(questDao.stateOf(OWNER, "Q_MIXED_GROUP")),
        "Mixed-case Group must transition to COMPLETABLE");
    check(runtime.complete(OWNER, "Q_MIXED_GROUP", "", false).ok(), "Mixed-case Group complete failed");
  }

  private static void verifyNonePlaceholderObjectives(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db);
    var questDao = new QuestDao(db);

    var noneDef = questDao.definition("Q_NONE_ONLY");
    check(noneDef != null, "Missing Q_NONE_ONLY definition");
    check(questDao.killConditions(noneDef).isEmpty(), "Trivial NONE placeholder must be skipped");
    check(runtime.accept(OWNER, "Q_NONE_ONLY").ok(), "Trivial NONE quest accept failed");
    questDao.initializeObjectives(OWNER, "Q_NONE_ONLY");
    check(objectiveRowCount(db, OWNER, "Q_NONE_ONLY") == 0,
        "Trivial NONE placeholder must not write character_quest_objective");

    var mixedDef = questDao.definition("Q_NONE_AND_ID");
    check(mixedDef != null, "Missing Q_NONE_AND_ID definition");
    check(questDao.killConditions(mixedDef).size() == 1,
        "Mixed NONE+ID must yield only the valid ID objective");
    check(runtime.accept(OWNER, "Q_NONE_AND_ID").ok(), "Mixed NONE+ID accept failed");
    questDao.initializeObjectives(OWNER, "Q_NONE_AND_ID");
    check(objectiveRowCount(db, OWNER, "Q_NONE_AND_ID") == 1,
        "Mixed NONE+ID must persist only 1 ID row");
    check(questDao.recordKill(OWNER, "Q_NONE_AND_ID", STAGE, "NPC_NORMAL_1"),
        "Mixed NONE+ID kill must decrement ID objective");
    check("COMPLETABLE".equals(questDao.stateOf(OWNER, "Q_NONE_AND_ID")),
        "Mixed NONE+ID must become COMPLETABLE");
    check(runtime.complete(OWNER, "Q_NONE_AND_ID", "", false).ok(), "Mixed NONE+ID complete failed");

    for (String badQuest : List.of("Q_NONE_BAD_VAL", "Q_NONE_BAD_KEY", "Q_LOWER_ID")) {
      var badDef = questDao.definition(badQuest);
      check(badDef != null, "Missing negative control definition: " + badQuest);
      check(!questDao.accept(OWNER, badDef), "Legacy QuestDao.accept must fail-closed for " + badQuest);
      questDao.initializeObjectives(OWNER, badQuest);
      check(objectiveRowCount(db, OWNER, badQuest) == 0,
          "Fail-closed quest must not write objectives: " + badQuest);
    }
  }

  private static void verifyLegacyMixedCaseGhostRepairAndReadOnlyInspect(Database db, Path file)
      throws Exception {
    long dualGhostChar = 102L;
    long singleMixedChar = 103L;
    long conflictChar = 104L;
    long historyChar = 105L;
    try (var conn = db.open(); var sql = conn.createStatement()) {
      for (long cid : List.of(dualGhostChar, singleMixedChar, conflictChar, historyChar)) {
        sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,gold)"
            + " VALUES(" + cid + ",1," + (cid - 100) + ",'Legacy" + cid + "',20,1,0)");
        sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(" + cid + ",0)");
      }
      // 1) Dual-row ghost: canonical RANK (remaining=0) + untouched Rank (remaining=1)
      sql.execute("INSERT INTO character_quest(character_id,quest_id,state,state_num,source,on_notice,quest_type)"
          + " VALUES(102,'Q_MIXED_RANK','ACCEPTED',3,'legacy',0,'支线')");
      sql.execute("INSERT INTO character_quest_objective VALUES"
          + "(102,'Q_MIXED_RANK','RANK','BOSS',1,0,'" + STAGE + "'),"
          + "(102,'Q_MIXED_RANK','Rank','BOSS',1,1,'" + STAGE + "')");

      // 2) Single-row legacy mixed-case: Race (required=2, remaining=1)
      sql.execute("INSERT INTO character_quest(character_id,quest_id,state,state_num,source,on_notice,quest_type)"
          + " VALUES(103,'Q_MIXED_RACE_2','ACCEPTED',3,'legacy',0,'支线')");
      sql.execute("INSERT INTO character_quest_objective VALUES"
          + "(103,'Q_MIXED_RACE_2','Race','Goblin',2,1,'" + STAGE + "')");

      // 3) Conflict negative control: both RANK (remaining=0) and Rank (remaining=0) progressed
      sql.execute("INSERT INTO character_quest(character_id,quest_id,state,state_num,source,on_notice,quest_type)"
          + " VALUES(104,'Q_MIXED_RANK','ACCEPTED',3,'legacy',0,'支线')");
      sql.execute("INSERT INTO character_quest_objective VALUES"
          + "(104,'Q_MIXED_RANK','RANK','BOSS',1,0,'" + STAGE + "'),"
          + "(104,'Q_MIXED_RANK','Rank','BOSS',1,0,'" + STAGE + "')");

      // 4) Completed-history negative control: COMPLETED state + history exists
      sql.execute("INSERT INTO character_quest(character_id,quest_id,state,state_num,source,on_notice,quest_type)"
          + " VALUES(105,'Q_MIXED_RANK','COMPLETED',4,'legacy',0,'支线')");
      sql.execute("INSERT INTO character_quest_history(character_id,quest_id,state,source,quest_type)"
          + " VALUES(105,'Q_MIXED_RANK','COMPLETED','legacy','支线')");
      sql.execute("INSERT INTO character_quest_objective VALUES"
          + "(105,'Q_MIXED_RANK','Rank','BOSS',1,1,'" + STAGE + "')");
    }

    try (var watcher = db.open()) {
      long versionBefore = pragmaDataVersion(watcher);
      var report102 = QuestDeadlockDoctor.inspect(file, ACCOUNT, dualGhostChar);
      var report103 = QuestDeadlockDoctor.inspect(file, ACCOUNT, singleMixedChar);
      long versionAfter = pragmaDataVersion(watcher);
      check(versionBefore == versionAfter, "QuestDeadlockDoctor.inspect must be strictly read-only");
      check(report102.findings().stream().anyMatch(f ->
          f.code() == QuestDeadlockDoctor.Code.UNVERIFIED_NPC_TYPE && "Q_MIXED_RANK".equals(f.quest())),
          "Doctor must diagnose dual-row mixed-case ghost");
      check(report103.findings().stream().anyMatch(f ->
          f.code() == QuestDeadlockDoctor.Code.UNVERIFIED_NPC_TYPE && "Q_MIXED_RACE_2".equals(f.quest())),
          "Doctor must diagnose single-row mixed-case objective");
    }

    var runtime = new QuestRuntimeDao(db);
    var questDao = new QuestDao(db);
    runtime.refresh(dualGhostChar);
    check(objectiveRowCount(db, dualGhostChar, "Q_MIXED_RANK") == 1,
        "Dual-row ghost must be deleted on refresh");
    check(remainingObjective(db, dualGhostChar, "Q_MIXED_RANK", "RANK", "BOSS") == 0,
        "Canonical RANK row must remain with remaining=0");
    check("COMPLETABLE".equals(questDao.stateOf(dualGhostChar, "Q_MIXED_RANK")),
        "Dual-row ghost role must become COMPLETABLE after refresh");

    runtime.refresh(singleMixedChar);
    check(objectiveRowCount(db, singleMixedChar, "Q_MIXED_RACE_2") == 1,
        "Single-row mixed-case must stay 1 row after refresh");
    check(remainingObjective(db, singleMixedChar, "Q_MIXED_RACE_2", "RACE", "Goblin") == 1,
        "Single-row mixed-case must normalize to RACE preserving remaining=1");
    check("ACCEPTED".equals(questDao.stateOf(singleMixedChar, "Q_MIXED_RACE_2")),
        "Single-row mixed-case with remaining=1 must stay ACCEPTED");

    runtime.refresh(conflictChar);
    check(objectiveRowCount(db, conflictChar, "Q_MIXED_RANK") == 2,
        "Dual-progressed conflict rows must be preserved untouched");

    runtime.refresh(historyChar);
    check(objectiveRowCount(db, historyChar, "Q_MIXED_RANK") == 1,
        "History negative control row count must not change");
    check(remainingObjective(db, historyChar, "Q_MIXED_RANK", "Rank", "BOSS") == 1,
        "History negative control mixed-case row must not be mutated");

    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("UPDATE character_quest SET state='ACCEPTED',state_num=3 WHERE character_id=105 AND quest_id='Q_MIXED_RANK'");
      var rule = QuestRulesDao.find(conn, "Q_MIXED_RANK");
      check(QuestDeadlockDoctor.repairVerifiedObjectiveType(conn, historyChar, rule) == 0,
          "Repair guard must skip rows when character_quest_history exists");
      check(remainingObjective(db, historyChar, "Q_MIXED_RANK", "Rank", "BOSS") == 1,
          "History guard must preserve original mixed-case row");
    }
  }

  private static void verifyGeneralizedEnhance(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db);
    var questDao = new QuestDao(db);

    check(runtime.accept(OWNER, "Q_ENH_MAIN_ID").ok(), "MAIN specific ItemId enhance accept failed");
    check(triggerEnhance(db, 2002L, 2, 3).isEmpty(), "Wrong ItemId must not advance specific enhance quest");
    check(triggerEnhance(db, 2001L, 1, 2).isEmpty(), "Below target level must not advance");
    check(triggerEnhance(db, 2001L, 3, 3).isEmpty(), "Non-incrementing enhance must not advance");
    check("NOT_COMPLETABLE".equals(runtime.complete(OWNER, "Q_ENH_MAIN_ID", "", false).code()), "Premature enhance complete");
    check(Set.of("Q_ENH_MAIN_ID").equals(triggerEnhance(db, 2001L, 2, 3)), "Matching ItemId enhance must advance");
    check(remainingCounter(db, "Q_ENH_MAIN_ID", "ENHANCE", "authored_item_grade") == 0, "ENHANCE counter must be 0");
    check("COMPLETABLE".equals(questDao.stateOf(OWNER, "Q_ENH_MAIN_ID")), "MAIN enhance must be COMPLETABLE");
    check(runtime.complete(OWNER, "Q_ENH_MAIN_ID", "", false).ok(), "MAIN enhance complete failed");

    check(runtime.accept(OWNER, "Q_ENH_SUB_ALL").ok(), "SUB ALL enhance accept failed");
    check(triggerEnhance(db, 2004L, 15, 16).isEmpty(), "NORMAL grade must not satisfy MAGIC..LEGEND");
    check(Set.of("Q_ENH_SUB_ALL").equals(triggerEnhance(db, 2003L, 16, 17)), "current >= level above 15 must advance");
    check(runtime.complete(OWNER, "Q_ENH_SUB_ALL", "", false).ok(), "SUB ALL enhance complete failed");

    check(runtime.accept(OWNER, "Q_ENH_MULTI").ok(), "Multi-spec enhance accept failed");
    check(triggerEnhance(db, 2001L, 1, 2).isEmpty(), "First of two specs must not complete quest yet");
    check("ACCEPTED".equals(questDao.stateOf(OWNER, "Q_ENH_MULTI")), "Multi-spec must stay ACCEPTED after 1/2");
    check(Set.of("Q_ENH_MULTI").equals(triggerEnhance(db, 2005L, 1, 2)), "Second spec must complete multi-spec quest");
    check(runtime.complete(OWNER, "Q_ENH_MULTI", "", false).ok(), "Multi-spec enhance complete failed");
  }

  private static void verifyUnsupportedGatingAndDoctor(Database db, Path file) throws Exception {
    var runtime = new QuestRuntimeDao(db);
    var questDao = new QuestDao(db);

    var specificHit = runtime.accept(OWNER, "Q_HIT_SPECIFIC");
    check(!specificHit.ok() && "ACCEPT_CONDITION_UNSUPPORTED|GotHitBySpecificNpcs".equals(specificHit.code()),
        "Specific GotHitBySpecificNpcs must be rejected on accept: " + specificHit.code());
    check(questDao.stateOf(OWNER, "Q_HIT_SPECIFIC") == null, "Rejected quest must not write character_quest");

    var unknownNpc = runtime.accept(OWNER, "Q_NPC_UNKNOWN");
    check(!unknownNpc.ok() && "ACCEPT_CONDITION_UNSUPPORTED|NpcConditionType".equals(unknownNpc.code()),
        "Unknown NpcConditions.Type must be rejected: " + unknownNpc.code());
    check(questDao.stateOf(OWNER, "Q_NPC_UNKNOWN") == null, "Unknown NPC quest must not persist");

    var badEnhance = runtime.accept(OWNER, "Q_ENH_INVALID");
    check(!badEnhance.ok() && "ACCEPT_CONDITION_UNSUPPORTED|EnhanceItems".equals(badEnhance.code()),
        "Malformed EnhanceItems must be rejected: " + badEnhance.code());

    var unknownField = runtime.accept(OWNER, "Q_FIELD_UNKNOWN");
    check(!unknownField.ok() && "ACCEPT_CONDITION_UNSUPPORTED|UnknownFutureGoal".equals(unknownField.code()),
        "Unknown CompleteCondition field must be rejected: " + unknownField.code());

    check(runtime.accept(OWNER, "Q_HIT_GLOBAL").ok(), "Global GotHitBySpecificNpcs must be accepted");
    runtime.stageEvent(OWNER, STAGE, 1, true, "run-global-fail", new RunMetrics.QuestEvidence(5, Map.of(), Map.of()));
    check("ACCEPTED".equals(questDao.stateOf(OWNER, "Q_HIT_GLOBAL")), "hits >= cap must stay ACCEPTED");
    runtime.stageEvent(OWNER, STAGE, 1, true, "run-global-pass", new RunMetrics.QuestEvidence(2, Map.of(), Map.of()));
    check("COMPLETABLE".equals(questDao.stateOf(OWNER, "Q_HIT_GLOBAL")), "hits < cap must transition to COMPLETABLE");
    check(runtime.complete(OWNER, "Q_HIT_GLOBAL", "", false).ok(), "Global GotHitBySpecificNpcs complete failed");

    insertLegacyAccepted(db, "Q_HIT_SPECIFIC");
    var report = QuestDeadlockDoctor.inspect(file, ACCOUNT, OWNER);
    boolean diagnosed = report.findings().stream().anyMatch(f ->
        f.code() == QuestDeadlockDoctor.Code.UNSUPPORTED_COMPLETION_CONDITION
            && "Q_HIT_SPECIFIC".equals(f.quest())
            && "GotHitBySpecificNpcs".equals(f.requirement()));
    check(diagnosed, "QuestDeadlockDoctor must diagnose legacy unsupported completion condition");
  }

  private static Set<String> triggerEnhance(Database db, long itemId, int previous, int current) throws Exception {
    try (var conn = db.open(); var tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try (var update = conn.prepareStatement(
          "UPDATE character_inventory SET enhance_level=? WHERE id=? AND character_id=?")) {
        update.setInt(1, current);
        update.setLong(2, itemId);
        update.setLong(3, OWNER);
        check(update.executeUpdate() == 1, "Inventory item missing: " + itemId);
      }
      var changed = QuestRuntimeDao.recordSuccessfulEnhancement(conn, OWNER, itemId, previous, current, GRADES);
      tx.execute("COMMIT");
      return changed;
    }
  }

  private static int remainingObjective(Database db, String quest, String type, String key) throws Exception {
    return remainingObjective(db, OWNER, quest, type, key);
  }

  private static int remainingObjective(
      Database db, long characterId, String quest, String type, String key) throws Exception {
    String sql = "SELECT remaining_count FROM character_quest_objective "
        + "WHERE character_id=? AND quest_id=? AND condition_type=? AND condition_key=?";
    try (var conn = db.open(); var query = conn.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setString(2, quest);
      query.setString(3, type);
      query.setString(4, key);
      try (var rows = query.executeQuery()) {
        check(rows.next(), "Missing objective row: " + characterId + "/" + quest + "/" + type + "/" + key);
        return rows.getInt(1);
      }
    }
  }

  private static int objectiveRowCount(Database db, long characterId, String quest) throws Exception {
    String sql = "SELECT COUNT(*) FROM character_quest_objective WHERE character_id=? AND quest_id=?";
    try (var conn = db.open(); var query = conn.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setString(2, quest);
      try (var rows = query.executeQuery()) {
        check(rows.next(), "Missing count row");
        return rows.getInt(1);
      }
    }
  }

  private static long pragmaDataVersion(Connection conn) throws Exception {
    try (var st = conn.createStatement(); var rows = st.executeQuery("PRAGMA data_version")) {
      check(rows.next(), "Missing PRAGMA data_version");
      return rows.getLong(1);
    }
  }

  private static int remainingCounter(Database db, String quest, String kind, String target) throws Exception {
    String sql = "SELECT remaining_count FROM character_quest_counter "
        + "WHERE character_id=? AND quest_id=? AND kind=? AND target=?";
    try (var conn = db.open(); var query = conn.prepareStatement(sql)) {
      query.setLong(1, OWNER);
      query.setString(2, quest);
      query.setString(3, kind);
      query.setString(4, target);
      try (var rows = query.executeQuery()) {
        check(rows.next(), "Missing counter row: " + quest + "/" + kind + "/" + target);
        return rows.getInt(1);
      }
    }
  }

  private static void insertLegacyAccepted(Database db, String questId) throws Exception {
    try (var conn = db.open(); var stmt = conn.prepareStatement(
        "INSERT INTO character_quest(character_id,quest_id,state,state_num,source,on_notice,quest_type)"
            + " VALUES(?,?,'ACCEPTED',3,'legacy-fixture',0,'支线')")) {
      stmt.setLong(1, OWNER);
      stmt.setString(2, questId);
      stmt.executeUpdate();
    }
  }

  private static void seedSchema(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var sql = conn.createStatement()) {
      for (String resource : List.of("/gameplay_defaults.sql", "/quest_runtime_defaults.sql",
          "/progression_defaults.sql")) {
        try (var in = QuestSubObjectivesRegression.class.getResourceAsStream(resource)) {
          String schema = new String(in.readAllBytes(), StandardCharsets.UTF_8)
              .replaceAll("(?m)^\\s*--.*$", "");
          for (String statement : schema.split(";")) {
            String trimmed = statement.trim();
            if (!trimmed.isEmpty()) {
              sql.execute(trimmed);
            }
          }
        }
      }
      sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
      sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
      sql.execute("ALTER TABLE character_exp_event ADD COLUMN base_amount INTEGER");
      sql.execute("ALTER TABLE character_exp_event ADD COLUMN multiplier INTEGER NOT NULL DEFAULT 1");
      createStaticTables(sql);
      seedData(conn, sql);
    }
  }

  private static void createStaticTables(Statement sql) throws Exception {
    sql.execute("CREATE TABLE ClassInfo(ClassType TEXT,Id TEXT,EquipCategories TEXT)");
    sql.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY,Id TEXT,AcceptNpc TEXT,"
        + "CompleteNpc TEXT,Category TEXT,StageIds TEXT,CompleteCondition_MinimumDifficulty TEXT,"
        + "AcceptCondition_Classes TEXT,src_file TEXT)");
    sql.execute("CREATE TABLE NpcCondition(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,"
        + "_ordinal TEXT,Type TEXT,Key TEXT,Value TEXT,ApprovedStages TEXT,SummonNpcHuntingCount TEXT,src_file TEXT)");
    sql.execute("CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id TEXT,Rank TEXT,RaceId TEXT,GroupId TEXT)");
    sql.execute("CREATE TABLE NamedNpc(row_id INTEGER PRIMARY KEY,Id TEXT,BaseNpcId TEXT,Rank TEXT)");
    sql.execute("CREATE TABLE quest_category_zh(category TEXT PRIMARY KEY,zh TEXT)");
    sql.execute("CREATE TABLE skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INTEGER,source TEXT)");
    sql.execute("CREATE TABLE Skill(Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillType TEXT,"
        + "SkillDetailInfo_SpToLearn TEXT,SkillDetailInfo_MinLevelToLearn INTEGER,"
        + "SkillDetailInfo_LearnInterval INTEGER,SkillDetailInfo_MaxLevel INTEGER,"
        + "SkillDetailInfo_AutoLearnSkillLevel INTEGER,SkillDetailInfo_LimitedLevel INTEGER)");
    sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,"
        + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,"
        + "EquipInfo_MaxDurability REAL,EquipInfo_EquipCategory TEXT)");
    sql.execute("CREATE TABLE inventory_tab_map(code TEXT PRIMARY KEY,tab_value INTEGER,scope TEXT)");
    sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER,SlotSize INTEGER,"
        + "CashInventoryNumber INTEGER,src_file TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
        + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
        + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,"
        + "item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'NORMAL',durability REAL DEFAULT 100,"
        + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
        + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,"
        + "tab INTEGER NOT NULL DEFAULT 0)");
  }

  private static void seedData(Connection conn, Statement sql) throws Exception {
    sql.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(20,1000,'test'),(21,2000,'test')");
    sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('progression.max_level','75','test'),"
        + "('quest.max_accepted','20','test'),('quest.batch_main_level_gap','1','test')");
    sql.execute("INSERT INTO ClassInfo VALUES('1','WARRIOR','SWORD')");
    sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'subobj-login','fixture')");
    sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,gold)"
        + " VALUES(101,1,0,'Hero',20,1,0)");
    sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(101,0)");
    sql.execute("INSERT INTO quest_category_zh VALUES('MAIN','主线'),('SUB','支线'),('SIDE','支线'),('LEARNING','教学')");
    sql.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test')");
    sql.execute("INSERT OR REPLACE INTO quest_reward_by_level VALUES(10,0,0,'test')");
    sql.execute("INSERT INTO inventory_tab_map VALUES('EQUIP_TAB',0,'ROLE')");
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,16,0,'GeneralInfo_CN.xml')");

    sql.execute("INSERT INTO Npc VALUES(1,'NPC_NORMAL_1','NORMAL','Human','TownGuard'),"
        + "(2,'NPC_ELITE_1','ELITE','Undead','CryptGuard'),"
        + "(3,'NPC_GOBLIN_BASE','NORMAL','Goblin','GoblinClan'),"
        + "(4,'NPC_GROUP_1','NORMAL','Human','BanditSquad'),"
        + "(5,'NPC_BOSS_1','BOSS','Demon','BossSquad')");
    sql.execute("INSERT INTO NamedNpc VALUES(1,'NAMED_GOBLIN_CHIEF','NPC_GOBLIN_BASE','NAMED')");

    sql.execute("INSERT INTO ItemInfo VALUES(1,'EQUIP_SWORD_01','EQUIP_TAB',1,0,'RARE',100,'SWORD'),"
        + "(2,'EQUIP_SWORD_02','EQUIP_TAB',1,0,'RARE',100,'SWORD'),"
        + "(3,'EQUIP_EPIC_01','EQUIP_TAB',1,0,'EPIC',100,'SWORD'),"
        + "(4,'EQUIP_NORMAL_01','EQUIP_TAB',1,0,'NORMAL',100,'SWORD'),"
        + "(5,'EQUIP_ARMOR_01','EQUIP_TAB',1,0,'RARE',100,'SWORD')");
    sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,grade,stack_count,enhance_level)"
        + " VALUES(2001,101,0,0,10001,'EQUIP_SWORD_01',1,'RARE',1,0),"
        + "(2002,101,0,1,10002,'EQUIP_SWORD_02',2,'RARE',1,0),"
        + "(2003,101,0,2,10003,'EQUIP_EPIC_01',3,'EPIC',1,16),"
        + "(2004,101,0,3,10004,'EQUIP_NORMAL_01',4,'NORMAL',1,15),"
        + "(2005,101,0,4,10005,'EQUIP_ARMOR_01',5,'RARE',1,0)");

    insertRules(conn);
  }

  private static void insertRules(Connection conn) throws Exception {
    insertRule(conn, "Q_KILL_RANK", "SUB", npcXml("RANK", "ELITE", 1, STAGE));
    insertRule(conn, "Q_KILL_RACE", "SUB", npcXml("RACE", "Goblin", 1, STAGE));
    insertRule(conn, "Q_KILL_GROUP", "SUB", npcXml("GROUP", "BanditSquad", 1, ""));
    insertRule(conn, "Q_KILL_ID", "SUB", npcXml("ID", "NPC_NORMAL_1", 1, STAGE));
    insertRuleWithNpcRows(conn, "Q_MIXED_RANK", "SUB", npcXml("Rank", "BOSS", 1, STAGE),
        List.<String[]>of(new String[] {"Rank", "BOSS", "1", STAGE}));
    insertRuleWithNpcRows(conn, "Q_MIXED_RACE_2", "SUB", npcXml("Race", "Goblin", 2, STAGE),
        List.<String[]>of(new String[] {"Race", "Goblin", "2", STAGE}));
    insertRuleWithNpcRows(conn, "Q_MIXED_GROUP", "SUB", npcXml("Group", "BanditSquad", 1, ""),
        List.<String[]>of(new String[] {"Group", "BanditSquad", "1", null}));
    insertRuleWithNpcRows(conn, "Q_NONE_ONLY", "SUB",
        "<Quest><AcceptCondition/><CompleteCondition><NpcConditions type=\"array\">"
            + "<item type=\"Apple::StaticDatabase::Quest::Condition::NpcCondition\">"
            + "<Type type=\"NpcConditionType\" value=\"NONE\"/></item>"
            + "</NpcConditions></CompleteCondition></Quest>",
        List.of(new String[] {"NONE", null, null, null}, new String[] {null, null, null, null}));
    insertRuleWithNpcRows(conn, "Q_NONE_AND_ID", "SUB",
        "<Quest><AcceptCondition/><CompleteCondition><NpcConditions type=\"array\">"
            + "<item type=\"Apple::StaticDatabase::Quest::Condition::NpcCondition\">"
            + "<Type type=\"NpcConditionType\" value=\"NONE\"/></item>"
            + "<item type=\"Apple::StaticDatabase::Quest::Condition::NpcCondition\">"
            + "<Type type=\"NpcConditionType\" value=\"ID\"/><Key type=\"wstring\" value=\"NPC_NORMAL_1\"/>"
            + "<Value type=\"uint32\" value=\"1\"/><ApprovedStages type=\"array\">"
            + "<item type=\"wstring\" value=\"" + STAGE + "\"/></ApprovedStages></item>"
            + "</NpcConditions></CompleteCondition></Quest>",
        List.of(new String[] {"NONE", null, null, null}, new String[] {"ID", "NPC_NORMAL_1", "1", STAGE}));
    insertRuleWithNpcRows(conn, "Q_NONE_BAD_VAL", "SUB", npcXml("NONE", "", 2, ""),
        List.<String[]>of(new String[] {"NONE", null, "2", null}));
    insertRuleWithNpcRows(conn, "Q_NONE_BAD_KEY", "SUB",
        "<Quest><AcceptCondition/><CompleteCondition><NpcConditions type=\"array\">"
            + "<item type=\"Apple::StaticDatabase::Quest::Condition::NpcCondition\">"
            + "<Type type=\"NpcConditionType\" value=\"NONE\"/>"
            + "<Key type=\"wstring\" value=\"NPC_NORMAL_1\"/></item>"
            + "</NpcConditions></CompleteCondition></Quest>",
        List.<String[]>of(new String[] {"NONE", "NPC_NORMAL_1", null, null}));
    insertRuleWithNpcRows(conn, "Q_LOWER_ID", "SUB", npcXml("id", "NPC_NORMAL_1", 1, STAGE),
        List.<String[]>of(new String[] {"id", "NPC_NORMAL_1", "1", STAGE}));
    insertRule(conn, "Q_ENH_MAIN_ID", "MAIN", enhanceXml(
        enhanceItem("EQUIP_SWORD_01", "RARE", "EPIC", 3)));
    insertRule(conn, "Q_ENH_SUB_ALL", "SUB", enhanceXml(
        enhanceItem("ALL", "MAGIC", "LEGEND", 16)));
    insertRule(conn, "Q_ENH_MULTI", "SUB", enhanceXml(
        enhanceItem("EQUIP_SWORD_01", "RARE", "RARE", 2)
            + enhanceItem("EQUIP_ARMOR_01", "RARE", "RARE", 2)));
    insertRule(conn, "Q_HIT_SPECIFIC", "SUB", hitXml(STAGE, "ID", "NPC_ELITE_1", 3));
    insertRule(conn, "Q_HIT_GLOBAL", "SUB", hitXml(STAGE, "NONE", "", 5));
    insertRule(conn, "Q_NPC_UNKNOWN", "SUB", npcXml("FACTION", "RED", 1, STAGE));
    insertRule(conn, "Q_ENH_INVALID", "SUB", enhanceXml(
        enhanceItem("ALL", "RARE", "EPIC", 0)));
    insertRule(conn, "Q_FIELD_UNKNOWN", "SUB",
        "<Quest><AcceptCondition/><CompleteCondition><UnknownFutureGoal value=\"1\"/></CompleteCondition></Quest>");
  }

  private static void insertRule(Connection conn, String id, String category, String xml) throws Exception {
    String header = "<Quest><Id value=\"" + id + "\"/><Category value=\"" + category + "\"/><Level value=\"10\"/>";
    String fullXml = xml.startsWith("<Quest>") ? header + xml.substring("<Quest>".length()) : xml;
    try (var rule = conn.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,?,10,?,'test')");
        var listed = conn.prepareStatement("INSERT INTO Quest(Id,src_file,StageIds) VALUES(?,'test','')")) {
      rule.setString(1, id);
      rule.setString(2, category);
      rule.setString(3, fullXml);
      rule.executeUpdate();
      listed.setString(1, id);
      listed.executeUpdate();
    }
  }

  private static void insertRuleWithNpcRows(
      Connection conn, String id, String category, String xml, List<String[]> npcRows) throws Exception {
    insertRule(conn, id, category, xml);
    long questRowId;
    try (var query = conn.prepareStatement("SELECT row_id FROM Quest WHERE Id=? ORDER BY row_id DESC LIMIT 1")) {
      query.setString(1, id);
      try (var rows = query.executeQuery()) {
        check(rows.next(), "Missing inserted Quest row for " + id);
        questRowId = rows.getLong(1);
      }
    }
    try (var insert = conn.prepareStatement(
        "INSERT INTO NpcCondition(_parent_table,_parent_row_id,_ordinal,Type,Key,Value,ApprovedStages,src_file)"
            + " VALUES('Quest',?,?,?,?,?,?,'test')")) {
      for (int i = 0; i < npcRows.size(); i++) {
        String[] row = npcRows.get(i);
        insert.setString(1, Long.toString(questRowId));
        insert.setString(2, Integer.toString(i));
        insert.setString(3, row[0]);
        insert.setString(4, row[1]);
        insert.setString(5, row[2]);
        insert.setString(6, row[3]);
        insert.executeUpdate();
      }
    }
  }

  private static String npcXml(String type, String key, int value, String stage) {
    String stages = stage.isEmpty() ? "" : "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"" + stage + "\"/></ApprovedStages>";
    return "<Quest><AcceptCondition/><CompleteCondition><NpcConditions type=\"array\">"
        + "<item type=\"Apple::StaticDatabase::Quest::Condition::NpcCondition\">"
        + "<Type type=\"NpcConditionType\" value=\"" + type + "\"/>"
        + "<Key type=\"wstring\" value=\"" + key + "\"/>"
        + "<Value type=\"uint32\" value=\"" + value + "\"/>"
        + stages + "</item></NpcConditions></CompleteCondition></Quest>";
  }

  private static String enhanceItem(String itemId, String min, String max, int level) {
    return "<item type=\"Apple::Condition::EnhanceItemInfo\">"
        + "<ItemId type=\"wstring\" value=\"" + itemId + "\"/>"
        + "<MinGradeId type=\"wstring\" value=\"" + min + "\"/>"
        + "<MaxGradeId type=\"wstring\" value=\"" + max + "\"/>"
        + "<EnhanceLevel type=\"uint32\" value=\"" + level + "\"/>"
        + "</item>";
  }

  private static String enhanceXml(String items) {
    return "<Quest><AcceptCondition/><CompleteCondition><EnhanceItems type=\"array\">"
        + items + "</EnhanceItems></CompleteCondition></Quest>";
  }

  private static String hitXml(String stage, String type, String key, int maxHits) {
    return "<Quest><AcceptCondition/><CompleteCondition><StageConditions type=\"map\">"
        + "<item type=\"pair\"><key value=\"" + stage + "\"/><value>"
        + "<GotHitBySpecificNpcs type=\"array\"><item>"
        + "<Type value=\"" + type + "\"/><Key value=\"" + key + "\"/>"
        + "<GotHitCount value=\"" + maxHits + "\"/>"
        + "</item></GotHitBySpecificNpcs></value></item>"
        + "</StageConditions></CompleteCondition></Quest>";
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
