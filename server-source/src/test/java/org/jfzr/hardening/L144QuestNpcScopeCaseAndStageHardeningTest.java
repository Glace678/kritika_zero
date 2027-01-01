/* 【模块职责】验证 QuestNpcScope 大小写类型收口、Type="ID" 关卡标量校验、回填整型溢出守卫及原版正例回归。
 * 【上游入口与下游输出】创建隔离临时 SQLite 夹具，调用 QuestNpcScope、QuestCompletionSupport 与 QuestRuntimeDao 核验。
 * 【线程模型与不变量】单 JVM 无状态断言与临时库端到端验收；不触碰真实存档，结束后清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 QuestNpcScope.problem/hasUnsupportedType/parsePositiveInt 后重跑本测试与 build.py。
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
import org.jfzr.world.quest.QuestCompletionSupport;
import org.jfzr.world.quest.QuestNpcScope;

public final class L144QuestNpcScopeCaseAndStageHardeningTest {
  private static final String NPC_TYPE = "Apple::StaticDatabase::Quest::Condition::NpcCondition";
  private static final long OWNER = 1L;

  private L144QuestNpcScopeCaseAndStageHardeningTest() {}

  public static void main(String[] args) throws Exception {
    try (Connection mem = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      verifyMixedCaseIdRejected(mem);
      verifyIdMalformedStagesRejected(mem);
      verifyLowercaseNoneParity(mem);
      verifyBackfillOverflowGuarded();
      verifyPositiveControlsUnit(mem);
    }

    Path tempDir = Files.createTempDirectory("l144-npc-scope-case-stage-");
    Path dbPath = tempDir.resolve("fixture.db");
    try {
      prepareFixtureDb(dbPath);
      try (Database db = new Database(dbPath.toString())) {
        verifyEndToEndRuntimeAcceptAndVerifiedAlias(db, dbPath);
      }
      System.out.println("PASS: L144QuestNpcScopeCaseAndStageHardeningTest");
    } finally {
      cleanup(tempDir);
    }
  }

  private static void verifyMixedCaseIdRejected(Connection db) throws Exception {
    for (String badType : List.of("id", "iD")) {
      Rule noStage = questRule("Q_BAD_" + badType + "_NOSTAGE", List.of("Stage_A"),
          List.of(npcGoal(badType, "MOB_A", "1", null)));
      check(QuestNpcScope.TYPE.equals(QuestNpcScope.problem(db, OWNER, noStage)),
          badType + " 缺关规则 problem() 必须返回 NpcConditionType");
      check(QuestNpcScope.hasUnsupportedType(noStage.complete()),
          badType + " 缺关规则 hasUnsupportedType() 必须返回 true");
      check(!QuestNpcScope.permits(db, OWNER, noStage, "Stage_A", "MOB_A"),
          badType + " 缺关规则 permits() 必须返回 false");

      Rule withStage = questRule("Q_BAD_" + badType + "_STAGE", List.of("Stage_A"),
          List.of(npcGoal(badType, "MOB_A", "1", explicitStages(List.of("Stage_A")))));
      check(QuestNpcScope.TYPE.equals(QuestNpcScope.problem(db, OWNER, withStage)),
          badType + " 有合法关卡规则 problem() 必须返回 NpcConditionType");
      check(QuestNpcScope.hasUnsupportedType(withStage.complete()),
          badType + " 有合法关卡规则 hasUnsupportedType() 必须返回 true");
      check(!QuestNpcScope.permits(db, OWNER, withStage, "Stage_A", "MOB_A"),
          badType + " 有合法关卡规则 permits() 必须返回 false");
    }
  }

  private static void verifyIdMalformedStagesRejected(Connection db) throws Exception {
    List<List<String>> malformed = List.of(
        List.of(),
        List.of("Stage_A|Stage_B"),
        List.of("Stage_A\0"),
        List.of("   "),
        List.of("Stage_A", ""),
        List.of("Stage_A", "Stage_B|Stage_C"));

    int idx = 0;
    for (List<String> stages : malformed) {
      Rule rule = questRule("Q_ID_BAD_" + idx++, List.of("Stage_A"),
          List.of(npcGoal("ID", "MOB_PIPE", "1", explicitStages(stages))));
      check(QuestNpcScope.STAGE.equals(QuestNpcScope.problem(db, OWNER, rule)),
          "Type=ID 非法 ApprovedStages=" + stages + " 必须返回 ApprovedStages");
      check(!QuestNpcScope.permits(db, OWNER, rule, "Stage_A", "MOB_PIPE"),
          "Type=ID 非法 ApprovedStages=" + stages + " 在 Stage_A 必须拒绝");
      check(!QuestNpcScope.permits(db, OWNER, rule, "Stage_B", "MOB_PIPE"),
          "Type=ID 非法 ApprovedStages=" + stages + " 在 Stage_B 必须拒绝");
    }
  }

  private static void verifyLowercaseNoneParity(Connection db) throws Exception {
    for (String noneType : List.of("none", "None", "NONE")) {
      String trivialXml = questXml("Q_TRIVIAL_" + noneType, "",
          "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type value=\"" + noneType + "\"/>"
              + "<Key value=\"\"/><Value value=\"0\"/></item></NpcConditions>");
      Rule trivial = new Rule("Q_TRIVIAL_" + noneType, "GUIDE", 1, QuestRulesDao.parse(trivialXml));
      check(QuestNpcScope.problem(db, OWNER, trivial).isEmpty(),
          noneType + " 平凡占位在 QuestNpcScope.problem() 必须放行");
      check(!QuestNpcScope.hasUnsupportedType(trivial.complete()),
          noneType + " 平凡占位在 hasUnsupportedType() 必须返回 false");
      check(QuestCompletionSupport.unsupportedField(trivial).isEmpty(),
          noneType + " 平凡占位在 QuestCompletionSupport 必须放行");

      String pollutedXml = questXml("Q_POLLUTED_" + noneType, "",
          "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type value=\"" + noneType + "\"/>"
              + "<UnknownField value=\"7\"/></item></NpcConditions>");
      Rule polluted = new Rule("Q_POLLUTED_" + noneType, "GUIDE", 1, QuestRulesDao.parse(pollutedXml));
      check(QuestNpcScope.problem(db, OWNER, polluted).isEmpty(),
          noneType + " 在 QuestNpcScope.problem() 保持口径一致");
      check("NpcConditions".equals(QuestCompletionSupport.unsupportedField(polluted)),
          noneType + " 携带未知非平凡字段必须由 QuestCompletionSupport 拦截");
    }
  }

  private static void verifyBackfillOverflowGuarded() {
    Value overflowGoal = npcGoal("ID", "MOB_OVERFLOW", "2147483648", explicitStages(List.of("Stage_A")));
    Value secondGoal = npcGoal("ID", "MOB_OVERFLOW", "1", explicitStages(List.of("Stage_B")));
    Rule overflowRule = questRule("Q_OVERFLOW_INT", List.of("Stage_A", "Stage_B"),
        List.of(overflowGoal, secondGoal));
    QuestNpcScope.Backfill overflowResult =
        QuestNpcScope.backfillForKill(overflowRule, "Stage_A", "MOB_OVERFLOW");
    check(QuestNpcScope.Backfill.NONE.equals(overflowResult),
        "Value=2147483648 必须安全回退为 Backfill.NONE 而不抛 NumberFormatException");

    Value hugeGoal = npcGoal("ID", "MOB_HUGE", "99999999999999999999", explicitStages(List.of("Stage_A")));
    Value hugeSecond = npcGoal("ID", "MOB_HUGE", "1", explicitStages(List.of("Stage_B")));
    Rule hugeRule = questRule("Q_OVERFLOW_HUGE", List.of("Stage_A", "Stage_B"),
        List.of(hugeGoal, hugeSecond));
    check(QuestNpcScope.Backfill.NONE.equals(QuestNpcScope.backfillForKill(hugeRule, "Stage_A", "MOB_HUGE")),
        "超大整数 Value 必须安全回退为 Backfill.NONE");

    Value maxIntGoal = npcGoal("ID", "MOB_MAX", "2147483647", explicitStages(List.of("Stage_A")));
    Value maxSecond = npcGoal("ID", "MOB_MAX", "1", explicitStages(List.of("Stage_B")));
    Rule maxRule = questRule("Q_MAX_INT", List.of("Stage_A", "Stage_B"),
        List.of(maxIntGoal, maxSecond));
    QuestNpcScope.Backfill maxResult = QuestNpcScope.backfillForKill(maxRule, "Stage_A", "MOB_MAX");
    check("Stage_A".equals(maxResult.stages()) && maxResult.requiredCount() == Integer.MAX_VALUE,
        "Value=2147483647 必须正常解析并返回对应 Backfill");
  }

  private static void verifyPositiveControlsUnit(Connection db) throws Exception {
    Rule multiStageId = questRule("Q_ID_MULTI", List.of("Stage_A", "Stage_B"),
        List.of(npcGoal("ID", "MOB_OK", "2", explicitStages(List.of("Stage_A", "Stage_B")))));
    check(QuestNpcScope.problem(db, OWNER, multiStageId).isEmpty(), "合法多关卡 ID 必须放行");
    check(!QuestNpcScope.hasUnsupportedType(multiStageId.complete()), "合法 ID hasUnsupportedType 应为 false");
    check(QuestNpcScope.permits(db, OWNER, multiStageId, "Stage_A", "MOB_OK"), "合法多关卡 ID 应允许 Stage_A");
    check(QuestNpcScope.permits(db, OWNER, multiStageId, "Stage_B", "MOB_OK"), "合法多关卡 ID 应允许 Stage_B");
    check(!QuestNpcScope.permits(db, OWNER, multiStageId, "Stage_C", "MOB_OK"), "合法多关卡 ID 应拒绝 Stage_C");

    Rule inheritedId = questRule("Q_ID_INHERIT", List.of("Stage_Root"),
        List.of(npcGoal("ID", "MOB_INHERIT", "1", null)));
    check(QuestNpcScope.problem(db, OWNER, inheritedId).isEmpty(), "省略 ApprovedStages 的单根继承 ID 必须放行");
    check(QuestNpcScope.permits(db, OWNER, inheritedId, "Stage_Root", "MOB_INHERIT"), "单根继承 ID 应允许根关卡");

    for (String attr : List.of("RANK", "RACE", "GROUP", "rank")) {
      Rule attrRule = questRule("Q_ATTR_" + attr, List.of("Stage_A"),
          List.of(npcGoal(attr, "BOSS", "1", explicitStages(List.of("Stage_A")))));
      check(QuestNpcScope.problem(db, OWNER, attrRule).isEmpty(), "属性目标 " + attr + " 必须放行");
      check(!QuestNpcScope.hasUnsupportedType(attrRule.complete()),
          "属性目标 " + attr + " hasUnsupportedType 应为 false");
    }
  }

  private static void verifyEndToEndRuntimeAcceptAndVerifiedAlias(Database db, Path dbPath)
      throws Exception {
    QuestRuntimeDao runtime = new QuestRuntimeDao(db);
    QuestDao quests = new QuestDao(db);

    for (String questId : List.of("Q_E2E_LOWER_ID_NOSTAGE", "Q_E2E_LOWER_ID_STAGE", "Q_E2E_MIXED_ID_STAGE")) {
      QuestRuntimeDao.Outcome refused = runtime.accept(OWNER, questId);
      check(!refused.ok() && !refused.changed(), "混写 id/iD 不得被接取: " + questId);
      check("ACCEPT_CONDITION_UNSUPPORTED|NpcConditionType".equals(refused.code()),
          "混写 id/iD 拦截码错误，实际: " + refused.code());
      check("AVAILABLE".equals(quests.stateOf(OWNER, questId)), "被拦截任务状态不得变化: " + questId);
    }

    QuestRuntimeDao.Outcome pipeRefused = runtime.accept(OWNER, "Q_E2E_ID_PIPE");
    check(!pipeRefused.ok() && "ACCEPT_CONDITION_UNSUPPORTED|ApprovedStages".equals(pipeRefused.code()),
        "管线符注入必须被 runtime.accept 拦截为 ApprovedStages，实际: " + pipeRefused.code());

    QuestRuntimeDao.Outcome okId = runtime.accept(OWNER, "Q_E2E_VALID_ID_MULTI");
    check(okId.ok() && okId.changed(), "合法多关卡 ID 应成功接取: " + okId.code());

    QuestRuntimeDao.Outcome okAlias = runtime.accept(OWNER, "Q_E2E_VERIFIED_ALIAS");
    check(okAlias.ok() && okAlias.changed(), "经原表核验的旧 Id 应成功接取: " + okAlias.code());

    try (Connection conn = db.open()) {
      Rule aliasRule = QuestRulesDao.find(conn, "Q_E2E_VERIFIED_ALIAS");
      check(QuestNpcScope.problem(conn, OWNER, aliasRule).isEmpty(), "已核验旧 Id problem() 应放行");
      check(!QuestNpcScope.hasUnsupportedType(aliasRule.complete()), "旧 Id hasUnsupportedType() 应为 false");
      check(QuestNpcScope.permits(conn, OWNER, aliasRule, "Stage_A", "MOB_ALIAS"),
          "已核验旧 Id permits() 应允许 Stage_A");
    }

    try (Connection ro = openReadOnly(dbPath)) {
      check(queryLong(ro, "SELECT COUNT(*) FROM character_quest_objective WHERE character_id=? AND quest_id IN ('Q_E2E_LOWER_ID_NOSTAGE','Q_E2E_LOWER_ID_STAGE','Q_E2E_MIXED_ID_STAGE','Q_E2E_ID_PIPE')",
          OWNER) == 0L, "被拦截任务不得写入任何 character_quest_objective 行");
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
        seedQuests(st);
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
        + " SummonNpcHuntingCount TEXT, src_file TEXT)");
  }

  private static void seedBaseRows(Statement st) throws Exception {
    st.execute("INSERT OR IGNORE INTO quest_category_zh VALUES('GUIDE', '引导')");
    st.execute("INSERT OR IGNORE INTO character_exp_curve(level, required_exp, source) VALUES(1, 1000, 'test')");
    st.execute("INSERT OR IGNORE INTO gameplay_setting(key, value, source)"
        + " VALUES('quest.max_accepted', '30', 'test'), ('progression.max_level', '70', 'test')");
    st.execute("INSERT OR IGNORE INTO quest_reward_by_level(level, exp, gold, source) VALUES(1, 0, 0, 'test')");
    st.execute("INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value, source) VALUES('NORMAL', 1, 'test')");
    st.execute("INSERT INTO ClassInfo VALUES('27', 'WARRIOR', '', '')");
    st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'l144-case-acc', 'x')");
    st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold)"
        + " VALUES(1, 1, 0, 'L144CaseHero', 27, 1, 0, 100)");
  }

  private static void seedQuests(Statement st) throws Exception {
    insertQuestDef(st, "Q_E2E_LOWER_ID_NOSTAGE", "test", questXml("Q_E2E_LOWER_ID_NOSTAGE",
        "<StageIds type=\"array\"><item type=\"wstring\" value=\"Stage_A\"/></StageIds>",
        "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type type=\"NpcConditionType\" value=\"id\"/>"
            + "<Key type=\"wstring\" value=\"MOB_A\"/><Value type=\"uint32\" value=\"1\"/></item></NpcConditions>"));

    insertQuestDef(st, "Q_E2E_LOWER_ID_STAGE", "test", questXml("Q_E2E_LOWER_ID_STAGE",
        "<StageIds type=\"array\"><item type=\"wstring\" value=\"Stage_A\"/></StageIds>",
        "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type type=\"NpcConditionType\" value=\"id\"/>"
            + "<Key type=\"wstring\" value=\"MOB_A\"/><Value type=\"uint32\" value=\"1\"/>"
            + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"Stage_A\"/></ApprovedStages>"
            + "</item></NpcConditions>"));

    insertQuestDef(st, "Q_E2E_MIXED_ID_STAGE", "test", questXml("Q_E2E_MIXED_ID_STAGE",
        "<StageIds type=\"array\"><item type=\"wstring\" value=\"Stage_A\"/></StageIds>",
        "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type type=\"NpcConditionType\" value=\"iD\"/>"
            + "<Key type=\"wstring\" value=\"MOB_A\"/><Value type=\"uint32\" value=\"1\"/>"
            + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"Stage_A\"/></ApprovedStages>"
            + "</item></NpcConditions>"));

    insertQuestDef(st, "Q_E2E_ID_PIPE", "test", questXml("Q_E2E_ID_PIPE",
        "<StageIds type=\"array\"><item type=\"wstring\" value=\"Stage_A\"/></StageIds>",
        "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type type=\"NpcConditionType\" value=\"ID\"/>"
            + "<Key type=\"wstring\" value=\"MOB_PIPE\"/><Value type=\"uint32\" value=\"1\"/>"
            + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"Stage_A|Stage_B\"/></ApprovedStages>"
            + "</item></NpcConditions>"));

    insertQuestDef(st, "Q_E2E_VALID_ID_MULTI", "test", questXml("Q_E2E_VALID_ID_MULTI",
        "<StageIds type=\"array\"><item type=\"wstring\" value=\"Stage_A\"/><item type=\"wstring\" value=\"Stage_B\"/></StageIds>",
        "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type type=\"NpcConditionType\" value=\"ID\"/>"
            + "<Key type=\"wstring\" value=\"MOB_OK\"/><Value type=\"uint32\" value=\"1\"/>"
            + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"Stage_A\"/><item type=\"wstring\" value=\"Stage_B\"/></ApprovedStages>"
            + "</item></NpcConditions>"));

    insertQuestDef(st, "Q_E2E_VERIFIED_ALIAS", "Quest/Quest_CN.xml", questXml("Q_E2E_VERIFIED_ALIAS",
        "<StageIds type=\"array\"><item type=\"wstring\" value=\"Stage_A\"/></StageIds>",
        "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type type=\"NpcConditionType\" value=\"Id\"/>"
            + "<Key type=\"wstring\" value=\"MOB_ALIAS\"/><Value type=\"uint32\" value=\"1\"/>"
            + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"Stage_A\"/></ApprovedStages>"
            + "</item></NpcConditions>"));
    st.execute("INSERT INTO Quest(row_id, Id, Category, Level, StageIds, src_file)"
        + " VALUES(100, 'Q_E2E_VERIFIED_ALIAS', 'GUIDE', '1', 'Stage_A', 'Quest/Quest_CN.xml')");
    st.execute("INSERT INTO NpcCondition(row_id, _parent_table, _parent_row_id, _ordinal, Type, Key, Value, ApprovedStages, src_file)"
        + " VALUES(200, 'Quest', '100', '0', 'Id', 'MOB_ALIAS', '1', 'Stage_A', 'Quest/Quest_CN.xml')");
  }

  private static void insertQuestDef(Statement st, String questId, String source, String xml)
      throws Exception {
    String escaped = xml.replace("'", "''");
    st.execute("INSERT INTO quest_rule_definition(quest_id, category, level, definition_xml, source)"
        + " VALUES('" + questId + "', 'GUIDE', 1, '" + escaped + "', '" + source + "')");
    st.execute("INSERT INTO character_quest(character_id, quest_id, state)"
        + " VALUES(" + OWNER + ", '" + questId + "', 'AVAILABLE')");
  }

  private static String questXml(String questId, String stageIds, String completeBody) {
    return "<Quest><Id value=\"" + questId + "\"/><Category value=\"GUIDE\"/><Level value=\"1\"/>"
        + stageIds
        + "<AcceptCondition><Level value=\"(1, 70)\"/></AcceptCondition>"
        + "<CompleteCondition><MinimumDifficulty value=\"NORMAL\"/>" + completeBody + "</CompleteCondition>"
        + "<AcceptReward/><CompleteReward/></Quest>";
  }

  private static Rule questRule(String id, List<String> rootStages, List<Value> goals) {
    Value stageIds = new Value("StageIds", "array", "",
        rootStages.stream().map(s -> leaf("item", "wstring", s)).toList());
    Value npcs = new Value("NpcConditions", "array", "", goals);
    Value complete = new Value("CompleteCondition", "owned", "", List.of(npcs));
    return new Rule(id, "GUIDE", 1, new Value("Quest", "owned", "", List.of(stageIds, complete)));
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
