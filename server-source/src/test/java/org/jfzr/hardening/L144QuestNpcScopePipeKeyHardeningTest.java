/* 【模块职责】验证 QuestNpcScope.problem() 与 QuestRuntimeDao.accept() 对管线符多目标 Key 准入与替代目标契约的一致性。
 * 【上游入口与下游输出】独立创建内存/临时 SQLite 夹具，调用 QuestNpcScope、QuestRuntimeDao、QuestDao 与只读连接核验。
 * 【线程模型与不变量】单 JVM 无状态断言与隔离夹具；不触碰真实存档，确保不可推进管线符形态接取前 Fail-Closed 拦截。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变动 QuestNpcScope 替代目标准入或判定逻辑时重跑本测试与 QuestNpcScopeRegression。
 */

package org.jfzr.hardening;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRulesDao.Rule;
import org.jfzr.data.dao.QuestRulesDao.Value;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.world.quest.QuestNpcScope;

public final class L144QuestNpcScopePipeKeyHardeningTest {
  private static final String NPC_TYPE = "Apple::StaticDatabase::Quest::Condition::NpcCondition";
  private static final String STAGE_A = "Stage_Pipe_Alpha";
  private static final String STAGE_B = "Stage_Pipe_Beta";
  private static final long OWNER = 1L;

  private L144QuestNpcScopePipeKeyHardeningTest() {}

  public static void main(String[] args) throws Exception {
    try (Connection mem = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      verifyUnitRejectedPipeKeyShapes(mem);
      verifyUnitAllowedPipeKeyShapes(mem);
    }
    Path tempDir = Files.createTempDirectory("l144-quest-pipe-key-");
    Path dbPath = tempDir.resolve("fixture.db");
    try {
      prepareFixtureDb(dbPath);
      try (Database db = new Database(dbPath.toString())) {
        verifyEndToEndRejectedPipeKeys(db, dbPath);
        verifyEndToEndValidAlternativeLifecycle(db, dbPath);
        verifyEndToEndDisjointMultiAlternatives(db, dbPath);
      }
      System.out.println("PASS: L144QuestNpcScopePipeKeyHardeningTest");
    } finally {
      cleanup(tempDir);
    }
  }

  private static void verifyUnitRejectedPipeKeyShapes(Connection db) throws Exception {
    // 1. Value != "1"
    Rule valueTwo = questRule("Q_PIPE_VAL2", List.of(STAGE_A),
        List.of(npcGoal("ID", "NPC_A|NPC_B", "2", explicitStages(List.of(STAGE_A)))));
    check(QuestNpcScope.TYPE.equals(QuestNpcScope.problem(db, OWNER, valueTwo)),
        "Value=2 的管线符多目标必须返回 NpcConditionType");
    check(!QuestNpcScope.permits(db, OWNER, valueTwo, STAGE_A, "NPC_A"),
        "Value=2 的管线符多目标 permits() 必须返回 false");
    check(!QuestNpcScope.permits(db, OWNER, valueTwo, STAGE_A, "NPC_A|NPC_B"),
        "Value=2 的管线符多目标即使传入原始 Key 亦不得放行");

    // 2. Empty segments
    for (String badKey : List.of("NPC_A|", "|NPC_B", "NPC_A||NPC_B", "|")) {
      Rule rule = questRule("Q_PIPE_EMPTY_SEG", List.of(STAGE_A),
          List.of(npcGoal("ID", badKey, "1", explicitStages(List.of(STAGE_A)))));
      check(QuestNpcScope.TYPE.equals(QuestNpcScope.problem(db, OWNER, rule)),
          "含空分段的管线符 Key=" + badKey + " 必须返回 NpcConditionType");
      check(!QuestNpcScope.permits(db, OWNER, rule, STAGE_A, "NPC_A"),
          "含空分段的管线符 Key=" + badKey + " permits() 必须返回 false");
    }

    // 3. Invalid characters in key segments (non-[A-Za-z0-9_]+)
    for (String badKey : List.of("NPC_A|NPC-B", "NPC_A|NPC B", "NPC.A|NPC_B", "NPC_A|NPC/B")) {
      Rule rule = questRule("Q_PIPE_BAD_CHAR", List.of(STAGE_A),
          List.of(npcGoal("ID", badKey, "1", explicitStages(List.of(STAGE_A)))));
      check(QuestNpcScope.TYPE.equals(QuestNpcScope.problem(db, OWNER, rule)),
          "含非法字符的管线符 Key=" + badKey + " 必须返回 NpcConditionType");
    }

    // 4. Invalid characters in ApprovedStages
    Rule badStage = questRule("Q_PIPE_BAD_STAGE", List.of("Stage-Bad"),
        List.of(npcGoal("ID", "NPC_A|NPC_B", "1", explicitStages(List.of("Stage-Bad")))));
    check(QuestNpcScope.TYPE.equals(QuestNpcScope.problem(db, OWNER, badStage)),
        "ApprovedStages 含非 [A-Za-z0-9_]+ 字符的管线符目标必须返回 NpcConditionType");

    // 5. Omitted or explicit empty ApprovedStages
    Rule omittedStage = questRule("Q_PIPE_OMIT_STAGE", List.of(STAGE_A),
        List.of(npcGoal("ID", "NPC_A|NPC_B", "1", null)));
    check(QuestNpcScope.STAGE.equals(QuestNpcScope.problem(db, OWNER, omittedStage)),
        "省略 ApprovedStages 的管线符目标必须返回 ApprovedStages");

    Rule emptyStage = questRule("Q_PIPE_EMPTY_STAGE", List.of(STAGE_A),
        List.of(npcGoal("ID", "NPC_A|NPC_B", "1", explicitStages(List.of()))));
    check(QuestNpcScope.STAGE.equals(QuestNpcScope.problem(db, OWNER, emptyStage)),
        "显式空 ApprovedStages 的管线符目标必须返回 ApprovedStages");

    // 6. Extra child (children().size() != 4)
    Value extraChildGoal = new Value("item", NPC_TYPE, "", List.of(
        leaf("Type", "NpcConditionType", "ID"),
        leaf("Key", "wstring", "NPC_A|NPC_B"),
        leaf("Value", "uint32", "1"),
        explicitStages(List.of(STAGE_A)),
        leaf("Extra", "wstring", "X")));
    Rule extraChildRule = questRule("Q_PIPE_EXTRA_CHILD", List.of(STAGE_A), List.of(extraChildGoal));
    check(QuestNpcScope.TYPE.equals(QuestNpcScope.problem(db, OWNER, extraChildRule)),
        "子节点数不为 4 的管线符目标必须返回 NpcConditionType");

    // 7. Overlapping alternative goals on same (stage, npcId)
    Value alt1 = npcGoal("ID", "NPC_A|NPC_B", "1", explicitStages(List.of(STAGE_A)));
    Value alt2 = npcGoal("ID", "NPC_B|NPC_C", "1", explicitStages(List.of(STAGE_A)));
    Rule overlap = questRule("Q_PIPE_OVERLAP", List.of(STAGE_A), List.of(alt1, alt2));
    check(QuestNpcScope.TYPE.equals(QuestNpcScope.problem(db, OWNER, overlap)),
        "同关卡同目标重叠替代规则必须返回 NpcConditionType");
    check(!QuestNpcScope.permits(db, OWNER, overlap, STAGE_A, "NPC_A"),
        "重叠替代规则任务 permits() 必须返回 false");

    // 8. Exact duplicate reference in same quest
    Rule duplicateRef = questRule("Q_PIPE_DUP_REF", List.of(STAGE_A), List.of(alt1, alt1));
    check(QuestNpcScope.TYPE.equals(QuestNpcScope.problem(db, OWNER, duplicateRef)),
        "完全重复的替代规则条目必须返回 NpcConditionType");
  }

  private static void verifyUnitAllowedPipeKeyShapes(Connection db) throws Exception {
    // 1. Valid single-kill alternative goal
    Rule valid = questRule("Q_PIPE_VALID", List.of(STAGE_A),
        List.of(npcGoal("ID", "NPC_A|NPC_B", "1", explicitStages(List.of(STAGE_A)))));
    check(QuestNpcScope.problem(db, OWNER, valid).isEmpty(),
        "合法 Value=1 管线符替代目标必须放行");
    check(QuestNpcScope.permits(db, OWNER, valid, STAGE_A, "NPC_A"),
        "合法管线符替代目标应允许 NPC_A");
    check(QuestNpcScope.permits(db, OWNER, valid, STAGE_A, "NPC_B"),
        "合法管线符替代目标应允许 NPC_B");
    check(!QuestNpcScope.permits(db, OWNER, valid, STAGE_A, "NPC_C"),
        "合法管线符替代目标应拒绝未列出 NPC_C");
    check(!QuestNpcScope.permits(db, OWNER, valid, STAGE_B, "NPC_A"),
        "合法管线符替代目标应拒绝非授权关卡");

    // 2. Non-overlapping alternatives: same stage, disjoint NPC keys
    Value g1 = npcGoal("ID", "NPC_A|NPC_B", "1", explicitStages(List.of(STAGE_A)));
    Value g2 = npcGoal("ID", "NPC_C|NPC_D", "1", explicitStages(List.of(STAGE_A)));
    Rule disjointNpcs = questRule("Q_PIPE_DISJOINT_NPC", List.of(STAGE_A), List.of(g1, g2));
    check(QuestNpcScope.problem(db, OWNER, disjointNpcs).isEmpty(),
        "同关卡不同 NPC 集合的无重叠替代规则必须放行");
    check(QuestNpcScope.permits(db, OWNER, disjointNpcs, STAGE_A, "NPC_A"),
        "无重叠替代规则应允许 NPC_A");
    check(QuestNpcScope.permits(db, OWNER, disjointNpcs, STAGE_A, "NPC_D"),
        "无重叠替代规则应允许 NPC_D");

    // 3. Non-overlapping alternatives: different stages, same NPC keys
    Value s1 = npcGoal("ID", "NPC_A|NPC_B", "1", explicitStages(List.of(STAGE_A)));
    Value s2 = npcGoal("ID", "NPC_A|NPC_B", "1", explicitStages(List.of(STAGE_B)));
    Rule disjointStages = questRule("Q_PIPE_DISJOINT_STAGE", List.of(STAGE_A, STAGE_B), List.of(s1, s2));
    check(QuestNpcScope.problem(db, OWNER, disjointStages).isEmpty(),
        "不同关卡相同 NPC 集合的无重叠替代规则必须放行");
    check(QuestNpcScope.permits(db, OWNER, disjointStages, STAGE_A, "NPC_A"),
        "不同关卡无重叠替代规则应允许 STAGE_A");
    check(QuestNpcScope.permits(db, OWNER, disjointStages, STAGE_B, "NPC_B"),
        "不同关卡无重叠替代规则应允许 STAGE_B");

    // 4. Ordinary single-target ID goal with Value="2" unaffected
    Rule ordinaryTwo = questRule("Q_ORDINARY_VAL2", List.of(STAGE_A),
        List.of(npcGoal("ID", "NPC_SOLO", "2", explicitStages(List.of(STAGE_A)))));
    check(QuestNpcScope.problem(db, OWNER, ordinaryTwo).isEmpty(),
        "不含管线符的普通 Type=ID Value=2 目标行为不得受影响");
    check(QuestNpcScope.permits(db, OWNER, ordinaryTwo, STAGE_A, "NPC_SOLO"),
        "普通 Type=ID Value=2 目标应正常允许击杀");
  }

  private static void verifyEndToEndRejectedPipeKeys(Database db, Path dbPath) throws Exception {
    QuestRuntimeDao runtime = new QuestRuntimeDao(db);
    QuestDao quests = new QuestDao(db);

    List<String> typeRejected = List.of(
        "Q_E2E_PIPE_VAL2",
        "Q_E2E_PIPE_EMPTY_SEG",
        "Q_E2E_PIPE_BAD_CHAR",
        "Q_E2E_PIPE_OVERLAP");
    for (String qid : typeRejected) {
      QuestRuntimeDao.Outcome res = runtime.accept(OWNER, qid);
      check(!res.ok() && !res.changed(), "非法管线符任务不得被接取: " + qid);
      check(("ACCEPT_CONDITION_UNSUPPORTED|" + QuestNpcScope.TYPE).equals(res.code()),
          "预期拦截码 ACCEPT_CONDITION_UNSUPPORTED|NpcConditionType，实际: " + res.code() + " (" + qid + ")");
      check("AVAILABLE".equals(quests.stateOf(OWNER, qid)),
          "被拦截任务状态必须维持 AVAILABLE: " + qid);
    }

    QuestRuntimeDao.Outcome omitted = runtime.accept(OWNER, "Q_E2E_PIPE_OMIT_STAGE");
    check(!omitted.ok() && !omitted.changed(), "缺失 ApprovedStages 的管线符任务不得被接取");
    check(("ACCEPT_CONDITION_UNSUPPORTED|" + QuestNpcScope.STAGE).equals(omitted.code()),
        "预期拦截码 ACCEPT_CONDITION_UNSUPPORTED|ApprovedStages，实际: " + omitted.code());

    try (Connection ro = openReadOnly(dbPath)) {
      check(queryLong(ro,
          "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND quest_id IN ("
              + "'Q_E2E_PIPE_VAL2','Q_E2E_PIPE_EMPTY_SEG','Q_E2E_PIPE_BAD_CHAR',"
              + "'Q_E2E_PIPE_OVERLAP','Q_E2E_PIPE_OMIT_STAGE') AND state IN ('ACCEPTED','COMPLETABLE')",
          OWNER) == 0L, "只读校验：被拦截的管线符任务不得进入活跃态");
    }
  }

  private static void verifyEndToEndValidAlternativeLifecycle(Database db, Path dbPath) throws Exception {
    QuestRuntimeDao runtime = new QuestRuntimeDao(db);
    QuestDao quests = new QuestDao(db);
    String qid = "Q_E2E_PIPE_VALID";

    QuestRuntimeDao.Outcome accepted = runtime.accept(OWNER, qid);
    check(accepted.ok() && accepted.changed(), "合法 Value=1 管线符任务应接取成功: " + accepted.code());
    check("ACCEPTED".equals(quests.stateOf(OWNER, qid)), "接取后应处于 ACCEPTED");

    check(!quests.recordKill(OWNER, qid, STAGE_B, "NPC_A"), "错误关卡击杀不得推进");
    check(!quests.recordKill(OWNER, qid, STAGE_A, "NPC_OTHER"), "非目标 NPC 击杀不得推进");
    check(quests.recordKill(OWNER, qid, STAGE_A, "NPC_B"), "授权关卡击杀替代目标 NPC_B 应推进成功");

    runtime.refresh(OWNER);
    check("COMPLETABLE".equals(quests.stateOf(OWNER, qid)), "击杀后任务应转为 COMPLETABLE");

    QuestRuntimeDao.Outcome completed = runtime.complete(OWNER, qid, "", false);
    check(completed.ok() && completed.changed(), "合法管线符任务应正常提交完结: " + completed.code());

    try (Connection ro = openReadOnly(dbPath)) {
      check(queryLong(ro, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id=?",
          OWNER, qid) == 1L, "只读校验：完结历史记录必须恰好 1 条");
    }
  }

  private static void verifyEndToEndDisjointMultiAlternatives(Database db, Path dbPath) throws Exception {
    QuestRuntimeDao runtime = new QuestRuntimeDao(db);
    QuestDao quests = new QuestDao(db);
    String qid = "Q_E2E_PIPE_DISJOINT";

    QuestRuntimeDao.Outcome accepted = runtime.accept(OWNER, qid);
    check(accepted.ok() && accepted.changed(), "无重叠双替代任务应接取成功: " + accepted.code());
    check(quests.recordKill(OWNER, qid, STAGE_A, "NPC_A"), "第一组替代目标击杀应推进成功");
    runtime.refresh(OWNER);
    check("ACCEPTED".equals(quests.stateOf(OWNER, qid)), "仅完成一组替代目标时尚不应变为 COMPLETABLE");

    check(quests.recordKill(OWNER, qid, STAGE_A, "NPC_D"), "第二组替代目标击杀应推进成功");
    runtime.refresh(OWNER);
    check("COMPLETABLE".equals(quests.stateOf(OWNER, qid)), "两组替代目标均完成后应变为 COMPLETABLE");

    QuestRuntimeDao.Outcome completed = runtime.complete(OWNER, qid, "", false);
    check(completed.ok() && completed.changed(), "无重叠双替代任务应正常提交完结: " + completed.code());

    try (Connection ro = openReadOnly(dbPath)) {
      check(queryLong(ro, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id=?",
          OWNER, qid) == 1L, "只读校验：无重叠双替代任务完结历史必须恰好 1 条");
    }
  }

  private static void prepareFixtureDb(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        for (String res : List.of(
            "/gameplay_defaults.sql",
            "/quest_runtime_defaults.sql",
            "/quest_auxiliary_defaults.sql",
            "/progression_defaults.sql",
            "/promotion_defaults.sql")) {
          execResourceSql(st, res);
        }
        createAuxTables(st);
        seedBaseRows(st);
        seedTestQuests(st);
      }
    }
  }

  private static void createAuxTables(Statement st) throws Exception {
    st.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
    st.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
    st.execute("ALTER TABLE character_exp_event ADD COLUMN base_amount INTEGER");
    st.execute("ALTER TABLE character_exp_event ADD COLUMN multiplier REAL");
    st.execute("CREATE TABLE IF NOT EXISTS quest_category_zh(category TEXT PRIMARY KEY, zh TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER,"
        + " item_id TEXT, stack_count INTEGER, tab INTEGER, slot_index INTEGER, equipped INTEGER DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT,"
        + " difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT,"
        + " PRIMARY KEY(character_id, stage_id, difficulty))");
    st.execute("CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY,"
        + " enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS Skill(Id TEXT, SkillDetailInfo_MinLevelToLearn TEXT,"
        + " SkillDetailInfo_LearnInterval TEXT, SkillDetailInfo_MaxLevel TEXT,"
        + " SkillDetailInfo_AutoLearnSkillLevel TEXT, SkillDetailInfo_LimitedLevel TEXT,"
        + " OwnerClassType TEXT, UsableClassTypeList TEXT, SkillType TEXT, SkillDetailInfo_SpToLearn TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(ClassType TEXT, Id TEXT, EquipCategories TEXT, DefaultQuest TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, AcceptNpc TEXT,"
        + " CompleteNpc TEXT, Level TEXT, AcceptCondition_Level TEXT, AcceptCondition_PrecedingQuests TEXT,"
        + " CompleteCondition_MinimumDifficulty TEXT, AcceptCondition_Classes TEXT, StageIds TEXT, src_file TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS NpcCondition(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
        + " _parent_row_id TEXT, _ordinal TEXT, Type TEXT, Key TEXT, Value TEXT, ApprovedStages TEXT,"
        + " SummonNpcHuntingCount TEXT)");
  }

  private static void seedBaseRows(Statement st) throws Exception {
    st.execute("INSERT OR IGNORE INTO quest_category_zh VALUES('GUIDE', '引导')");
    st.execute("INSERT OR IGNORE INTO character_exp_curve(level, required_exp, source) VALUES(1, 1000, 'test')");
    st.execute("INSERT OR IGNORE INTO gameplay_setting(key, value, source)"
        + " VALUES('quest.max_accepted', '30', 'test'), ('progression.max_level', '70', 'test')");
    st.execute("INSERT OR IGNORE INTO quest_reward_by_level(level, exp, gold, source) VALUES(1, 0, 0, 'test')");
    st.execute("INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value, source) VALUES('NORMAL', 1, 'test')");
    st.execute("INSERT INTO ClassInfo VALUES('27', 'WARRIOR', '', '')");
    st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'l144-pipe', 'x')");
    st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold)"
        + " VALUES(1, 1, 0, 'PipeHero', 27, 1, 0, 100)");
  }

  private static void seedTestQuests(Statement st) throws Exception {
    insertQuestDef(st, "Q_E2E_PIPE_VAL2",
        pipeQuestXml("Q_E2E_PIPE_VAL2", npcItemXml("NPC_A|NPC_B", "2", STAGE_A)));
    insertQuestDef(st, "Q_E2E_PIPE_EMPTY_SEG",
        pipeQuestXml("Q_E2E_PIPE_EMPTY_SEG", npcItemXml("NPC_A|", "1", STAGE_A)));
    insertQuestDef(st, "Q_E2E_PIPE_BAD_CHAR",
        pipeQuestXml("Q_E2E_PIPE_BAD_CHAR", npcItemXml("NPC_A|NPC-B", "1", STAGE_A)));
    insertQuestDef(st, "Q_E2E_PIPE_OVERLAP",
        pipeQuestXml("Q_E2E_PIPE_OVERLAP",
            npcItemXml("NPC_A|NPC_B", "1", STAGE_A) + npcItemXml("NPC_B|NPC_C", "1", STAGE_A)));
    insertQuestDef(st, "Q_E2E_PIPE_OMIT_STAGE",
        pipeQuestXml("Q_E2E_PIPE_OMIT_STAGE", npcItemXml("NPC_A|NPC_B", "1", null)));
    insertQuestDef(st, "Q_E2E_PIPE_VALID",
        pipeQuestXml("Q_E2E_PIPE_VALID", npcItemXml("NPC_A|NPC_B", "1", STAGE_A)));
    insertQuestDef(st, "Q_E2E_PIPE_DISJOINT",
        pipeQuestXml("Q_E2E_PIPE_DISJOINT",
            npcItemXml("NPC_A|NPC_B", "1", STAGE_A) + npcItemXml("NPC_C|NPC_D", "1", STAGE_A)));
  }

  private static void insertQuestDef(Statement st, String questId, String xml) throws Exception {
    String escaped = xml.replace("'", "''");
    st.execute("INSERT INTO quest_rule_definition(quest_id, category, level, definition_xml, source)"
        + " VALUES('" + questId + "', 'GUIDE', 1, '" + escaped + "', 'test')");
    st.execute("INSERT INTO character_quest(character_id, quest_id, state)"
        + " VALUES(" + OWNER + ", '" + questId + "', 'AVAILABLE')");
  }

  private static String npcItemXml(String key, String value, String approvedStage) {
    String stagesXml = approvedStage == null ? ""
        : "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"" + approvedStage + "\"/></ApprovedStages>";
    return "<item type=\"" + NPC_TYPE + "\">"
        + "<Type type=\"NpcConditionType\" value=\"ID\"/>"
        + "<Key type=\"wstring\" value=\"" + key + "\"/>"
        + "<Value type=\"uint32\" value=\"" + value + "\"/>"
        + stagesXml + "</item>";
  }

  private static String pipeQuestXml(String questId, String npcItems) {
    return "<Quest><Id value=\"" + questId + "\"/><Category value=\"GUIDE\"/><Level value=\"1\"/>"
        + "<StageIds type=\"array\"><item type=\"wstring\" value=\"" + STAGE_A + "\"/></StageIds>"
        + "<AcceptCondition><Level value=\"(1, 70)\"/></AcceptCondition>"
        + "<CompleteCondition><MinimumDifficulty value=\"NORMAL\"/>"
        + "<NpcConditions type=\"array\">" + npcItems + "</NpcConditions>"
        + "</CompleteCondition><AcceptReward/><CompleteReward/></Quest>";
  }

  private static Rule questRule(String id, List<String> rootStages, List<Value> goals) {
    Value stageIds = new Value("StageIds", "array", "",
        rootStages.stream().map(s -> leaf("item", "wstring", s)).toList());
    Value npcs = new Value("NpcConditions", "array", "", goals);
    Value complete = new Value("CompleteCondition", "owned", "", List.of(npcs));
    return new Rule(id, "SIDE", 1, new Value("Quest", "owned", "", List.of(stageIds, complete)));
  }

  private static Value npcGoal(String type, String key, String value, Value approvedStages) {
    Value typeLeaf = leaf("Type", "NpcConditionType", type);
    Value keyLeaf = leaf("Key", "wstring", key);
    Value valLeaf = leaf("Value", "uint32", value);
    List<Value> children = approvedStages == null
        ? List.of(typeLeaf, keyLeaf, valLeaf)
        : List.of(typeLeaf, keyLeaf, valLeaf, approvedStages);
    return new Value("item", NPC_TYPE, "", children);
  }

  private static Value explicitStages(List<String> stages) {
    return new Value(QuestNpcScope.STAGE, "array", "",
        stages.stream().map(s -> leaf("item", "wstring", s)).toList());
  }

  private static Value leaf(String name, String type, String value) {
    return new Value(name, type, value, List.of());
  }

  private static Connection openReadOnly(Path dbPath) throws Exception {
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
    try (Statement st = conn.createStatement()) {
      st.execute("PRAGMA query_only=ON");
    }
    return conn;
  }

  private static long queryLong(Connection conn, String sql, Object... params) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "查询结果为空: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void execResourceSql(Statement st, String resource) throws Exception {
    try (var in = Database.class.getResourceAsStream(resource)) {
      check(in != null, "缺少 SQL 资源: " + resource);
      String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      StringBuilder clean = new StringBuilder();
      for (String line : raw.split("\n")) {
        if (!line.trim().startsWith("--")) {
          clean.append(line).append('\n');
        }
      }
      for (String stmt : clean.toString().split(";\\s*\\r?\\n")) {
        String trimmed = stmt.trim();
        if (trimmed.endsWith(";")) {
          trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        if (!trimmed.isEmpty()) {
          st.execute(trimmed);
        }
      }
    }
  }

  private static void cleanup(Path dir) throws Exception {
    try (var stream = Files.walk(dir)) {
      for (Path p : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
