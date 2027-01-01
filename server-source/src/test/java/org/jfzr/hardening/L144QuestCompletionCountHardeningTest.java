/* 【模块职责】验证 QuestCompletionSupport 对计数 32 位边界、typed NpcCondition 未知子字段及召唤计数溢出的 Fail-Closed 校验。
 * 【上游入口与下游输出】独立创建隔离 SQLite 夹具，调用 QuestCompletionSupport、QuestSummonRequirement、QuestRuntimeDao 与只读连接交叉核验。
 * 【线程模型与不变量】串行规则矩阵与隔离端到端接取/交单验证；不依赖真实存档或外部 SDB，只读连接以 PRAGMA query_only=ON 核验落库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改计数校验或召唤解析后重跑本测试与 server-source/build.py，严禁放宽边界断言。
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
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.world.quest.QuestCompletionSupport;
import org.jfzr.world.quest.QuestSummonRequirement;

public final class L144QuestCompletionCountHardeningTest {
  private static final String NPC_TYPE = "Apple::StaticDatabase::Quest::Condition::NpcCondition";
  private static final String STAGE_A = "Stage_L144_Count_Alpha";
  private static final String NPC_ID = "Npc_L144_Count_Target";
  private static final long OWNER = 1L;
  private static final List<String> BAD_NON_NEGATIVE = List.of(
      "-3", "-1", "-0", "+1", "2147483648", "4294967296", "99999999999999999999", "abc", "1.5", " 1");
  private static final List<String> BAD_POSITIVE = List.of(
      "", "0", "-1", "+1", "2147483648", "4294967296", "99999999999999999999", "bad", "2.0");

  private L144QuestCompletionCountHardeningTest() {}

  public static void main(String[] args) throws Exception {
    verifyStageCountBounds();
    verifyNpcValueAndUnknownChildMatrix();
    verifySummonOverflowAndMalformedGuards();
    verifyEndToEndFailClosedAndPositiveControls();
    System.out.println("PASS L144QuestCompletionCountHardeningTest");
  }

  private static void verifyStageCountBounds() throws Exception {
    for (String bad : BAD_NON_NEGATIVE) {
      String stageEnter = questXml("Q_SE_" + bad.hashCode(),
          "<StageEnterCount value=\"" + bad + "\"/>");
      check("StageEnterCount".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_SE", stageEnter))),
          "非法 StageEnterCount 必须返回 StageEnterCount: " + bad);

      String enterCount = questXml("Q_EC_" + bad.hashCode(),
          stageConditionXml("<EnterCount value=\"" + bad + "\"/>"));
      check("EnterCount".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_EC", enterCount))),
          "非法 EnterCount 必须返回 EnterCount: " + bad);

      String clearCount = questXml("Q_CC_" + bad.hashCode(),
          stageConditionXml("<ClearCount value=\"" + bad + "\"/>"));
      check("ClearCount".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_CC", clearCount))),
          "非法 ClearCount 必须返回 ClearCount: " + bad);
    }

    for (String ok : List.of("", "0", "1", "2147483647")) {
      String xml = questXml("Q_OK_CNT",
          "<StageEnterCount value=\"" + ok + "\"/>"
              + stageConditionXml("<EnterCount value=\"" + ok + "\"/><ClearCount value=\"" + ok + "\"/>"));
      check("".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_OK_CNT", xml))),
          "合法非负 int32 计数必须放行: " + ok);
    }

    String clearAllWithEmpty = questXml("Q_CLEAR_ALL",
        "<StageEnterCount/>"
            + stageConditionXml("<ClearAllSector value=\"true\"/><ClearCount/>"));
    check("".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_CLEAR_ALL", clearAllWithEmpty))),
        "空 StageEnterCount 与 ClearAllSector+空 ClearCount 必须放行");
  }

  private static void verifyNpcValueAndUnknownChildMatrix() throws Exception {
    for (String kind : List.of("ID", "RANK", "RACE", "GROUP")) {
      String key = "ID".equals(kind) ? NPC_ID : "BOSS";
      verifyNpcKindValueRejections(kind, key);
      verifyNpcKindUnknownChildren(kind, key);
      String valid = questXml("Q_NPC_OK_" + kind,
          npcConditionXml(kind, key, "2147483647", "<TrivialZero value=\"0\"/><TrivialEmpty value=\"\"/>"));
      check("".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_NPC_OK_" + kind, valid))),
          "合法 " + kind + " 节点（含平凡占位字段）必须放行");
    }
  }

  private static void verifyNpcKindValueRejections(String kind, String key) throws Exception {
    String missingValue = questXml("Q_VAL_MISS_" + kind,
        "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type value=\"" + kind + "\"/>"
            + "<Key value=\"" + key + "\"/>"
            + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"" + STAGE_A + "\"/></ApprovedStages>"
            + "</item></NpcConditions>");
    check("NpcConditions".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_VAL_MISS", missingValue))),
        kind + " 缺失 Value 必须返回 NpcConditions");

    for (String bad : BAD_POSITIVE) {
      String xml = questXml("Q_VAL_BAD_" + kind, npcConditionXml(kind, key, bad, ""));
      check("NpcConditions".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_VAL_BAD", xml))),
          kind + " 非法 Value=" + bad + " 必须返回 NpcConditions");
    }
  }

  private static void verifyNpcKindUnknownChildren(String kind, String key) throws Exception {
    String scalarUnknown = questXml("Q_UNK_SCALAR_" + kind,
        npcConditionXml(kind, key, "1", "<ExtraRule value=\"5\"/>"));
    check("NpcConditions".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_UNK_SCALAR", scalarUnknown))),
        kind + " 携带未知非平凡标量字段必须返回 NpcConditions");

    String nestedUnknown = questXml("Q_UNK_NESTED_" + kind,
        npcConditionXml(kind, key, "1", "<ExtraList type=\"array\"><item value=\"X\"/></ExtraList>"));
    check("NpcConditions".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_UNK_NESTED", nestedUnknown))),
        kind + " 携带未知非平凡嵌套字段必须返回 NpcConditions");

    String mixedSummon = questXml("Q_UNK_SUMMON_" + kind,
        npcConditionXml(kind, key, "1", "<SummonNpcHuntingCount type=\"uint32\" value=\"2\"/>"));
    check("NpcConditions".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_UNK_SUMMON", mixedSummon))),
        kind + " 混入 SummonNpcHuntingCount 必须返回 NpcConditions");
  }

  private static void verifySummonOverflowAndMalformedGuards() throws Exception {
    for (String bad : List.of("bad", "-1", "0", "2147483648", "4294967295", "4294967296", "99999999999999999999")) {
      check(QuestSummonRequirement.read(bad, STAGE_A).isEmpty(),
          "QuestSummonRequirement.read 必须无异常拒绝: " + bad);
      QuestRulesDao.Rule rule = parseRule("Q_SUMMON_BAD", summonXml("Q_SUMMON_BAD", bad));
      check(QuestSummonRequirement.find(rule).isEmpty(),
          "QuestSummonRequirement.find 必须无异常拒绝: " + bad);
      if (!"0".equals(bad)) {
        check("NpcConditions".equals(QuestCompletionSupport.unsupportedField(rule)),
            "非法召唤计数必须无异常返回 NpcConditions: " + bad);
      }
    }

    for (String ok : List.of("1", "2147483647")) {
      var parsed = QuestSummonRequirement.read(ok, STAGE_A);
      check(parsed.isPresent() && parsed.get().count() == Integer.parseInt(ok),
          "合法召唤计数必须正常解析: " + ok);
      QuestRulesDao.Rule rule = parseRule("Q_SUMMON_OK", summonXml("Q_SUMMON_OK", ok));
      check(QuestSummonRequirement.find(rule).isPresent(), "合法单关召唤应被 find 识别: " + ok);
      check("".equals(QuestCompletionSupport.unsupportedField(rule)), "合法单关召唤必须放行: " + ok);
    }
  }

  private static void verifyEndToEndFailClosedAndPositiveControls() throws Exception {
    Path tempDir = Files.createTempDirectory("l144-quest-count-hardening-");
    Path dbPath = tempDir.resolve("fixture.db");
    try {
      prepareFixtureDb(dbPath);
      try (Database db = new Database(dbPath.toString())) {
        verifyEndToEndRejections(db, dbPath);
        verifyEndToEndValidControl(db, dbPath);
      }
    } finally {
      cleanup(tempDir);
    }
  }

  private static void verifyEndToEndRejections(Database db, Path dbPath) throws Exception {
    QuestRuntimeDao runtime = new QuestRuntimeDao(db);
    QuestDao quests = new QuestDao(db);
    List<String[]> cases = List.of(
        new String[]{"Q_E2E_STAGE_NEG", "ACCEPT_CONDITION_UNSUPPORTED|StageEnterCount"},
        new String[]{"Q_E2E_ENTER_OVERFLOW", "ACCEPT_CONDITION_UNSUPPORTED|EnterCount"},
        new String[]{"Q_E2E_CLEAR_BAD", "ACCEPT_CONDITION_UNSUPPORTED|ClearCount"},
        new String[]{"Q_E2E_VAL_ZERO", "ACCEPT_CONDITION_UNSUPPORTED|NpcConditions"},
        new String[]{"Q_E2E_VAL_OVERFLOW", "ACCEPT_CONDITION_UNSUPPORTED|NpcConditions"},
        new String[]{"Q_E2E_ID_UNKNOWN", "ACCEPT_CONDITION_UNSUPPORTED|NpcConditions"},
        new String[]{"Q_E2E_SUMMON_BAD", "ACCEPT_CONDITION_UNSUPPORTED|NpcConditions"},
        new String[]{"Q_E2E_SUMMON_OVERFLOW", "ACCEPT_CONDITION_UNSUPPORTED|NpcConditions"}
    );

    for (String[] entry : cases) {
      String questId = entry[0];
      String expectedCode = entry[1];
      QuestRuntimeDao.Outcome accept = runtime.accept(OWNER, questId);
      check(!accept.ok() && !accept.changed(), "非法任务不得接取成功: " + questId);
      check(expectedCode.equals(accept.code()),
          "任务 " + questId + " 拒绝码应为 " + expectedCode + "，实际: " + accept.code());
      QuestRuntimeDao.Outcome complete = runtime.complete(OWNER, questId, "", false);
      check(!complete.ok() && !complete.changed(), "被拒任务零进图不得交单成功: " + questId);
      check(!"ACCEPTED".equals(quests.stateOf(OWNER, questId))
          && !"COMPLETABLE".equals(quests.stateOf(OWNER, questId)),
          "被拒任务不得进入活跃状态: " + questId);
    }

    try (Connection ro = openReadOnly(dbPath)) {
      check(queryLong(ro, "SELECT COUNT(*) FROM character_quest WHERE character_id=?"
          + " AND quest_id LIKE 'Q_E2E_%' AND quest_id <> 'Q_E2E_VALID_ENTER'"
          + " AND state IN ('ACCEPTED','COMPLETABLE')", OWNER) == 0L,
          "只读校验：被拒任务不得存在活跃记录");
      check(queryLong(ro, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=?", OWNER) == 0L,
          "只读校验：被拒任务不得产生完成历史");
    }
  }

  private static void verifyEndToEndValidControl(Database db, Path dbPath) throws Exception {
    QuestRuntimeDao runtime = new QuestRuntimeDao(db);
    QuestDao quests = new QuestDao(db);
    String validId = "Q_E2E_VALID_ENTER";

    QuestRuntimeDao.Outcome accept = runtime.accept(OWNER, validId);
    check(accept.ok() && accept.changed(), "合法对照任务应接取成功: " + accept.code());
    check("ACCEPTED".equals(quests.stateOf(OWNER, validId)), "合法对照任务应处于 ACCEPTED");

    QuestRuntimeDao.Outcome premature = runtime.complete(OWNER, validId, "", false);
    check(!premature.ok() && "NOT_COMPLETABLE".equals(premature.code()),
        "合法对照任务零进图不得交单: " + premature.code());

    try (Connection ro = openReadOnly(dbPath)) {
      check(queryLong(ro, "SELECT COUNT(*) FROM character_quest_counter"
          + " WHERE character_id=? AND quest_id=? AND kind='ENTER' AND required_count=2",
          OWNER, validId) == 1L, "只读校验：合法对照任务应写入 required_count=2 的 ENTER 计数器");
    }
  }

  private static QuestRulesDao.Rule parseRule(String questId, String xml) throws Exception {
    return new QuestRulesDao.Rule(questId, "GUIDE", 1, QuestRulesDao.parse(xml));
  }

  private static String stageConditionXml(String inner) {
    return "<StageConditions><item type=\"pair\"><key value=\"" + STAGE_A + "\"/>"
        + "<value>" + inner + "</value></item></StageConditions>";
  }

  private static String npcConditionXml(String kind, String key, String value, String extra) {
    return "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type value=\"" + kind + "\"/>"
        + "<Key value=\"" + key + "\"/><Value value=\"" + value + "\"/>"
        + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"" + STAGE_A + "\"/></ApprovedStages>"
        + extra + "</item></NpcConditions>";
  }

  private static String summonXml(String questId, String count) {
    return questXml(questId,
        "<NpcConditions><item type=\"" + NPC_TYPE + "\">"
            + "<SummonNpcHuntingCount type=\"uint32\" value=\"" + count + "\"/>"
            + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"" + STAGE_A + "\"/></ApprovedStages>"
            + "</item></NpcConditions>");
  }

  private static String questXml(String questId, String completeBody) {
    return "<Quest><Id value=\"" + questId + "\"/><Category value=\"GUIDE\"/><Level value=\"1\"/>"
        + "<AcceptCondition><Level value=\"(1, 70)\"/></AcceptCondition>"
        + "<CompleteCondition><MinimumDifficulty value=\"NORMAL\"/>" + completeBody + "</CompleteCondition>"
        + "<AcceptReward/><CompleteReward><Gold value=\"500\"/></CompleteReward></Quest>";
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
    st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'l144-count', 'x')");
    st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold)"
        + " VALUES(1, 1, 0, 'L144CountHero', 27, 1, 0, 100)");
  }

  private static void seedTestQuests(Statement st) throws Exception {
    insertQuestDef(st, "Q_E2E_STAGE_NEG", questXml("Q_E2E_STAGE_NEG", "<StageEnterCount value=\"-3\"/>"));
    insertQuestDef(st, "Q_E2E_ENTER_OVERFLOW", questXml("Q_E2E_ENTER_OVERFLOW",
        stageConditionXml("<EnterCount value=\"4294967296\"/>")));
    insertQuestDef(st, "Q_E2E_CLEAR_BAD", questXml("Q_E2E_CLEAR_BAD",
        stageConditionXml("<ClearCount value=\"abc\"/>")));
    insertQuestDef(st, "Q_E2E_VAL_ZERO", questXml("Q_E2E_VAL_ZERO",
        npcConditionXml("ID", NPC_ID, "0", "")));
    insertQuestDef(st, "Q_E2E_VAL_OVERFLOW", questXml("Q_E2E_VAL_OVERFLOW",
        npcConditionXml("ID", NPC_ID, "4294967296", "")));
    insertQuestDef(st, "Q_E2E_ID_UNKNOWN", questXml("Q_E2E_ID_UNKNOWN",
        npcConditionXml("ID", NPC_ID, "1", "<UnknownField value=\"9\"/>")));
    insertQuestDef(st, "Q_E2E_SUMMON_BAD", summonXml("Q_E2E_SUMMON_BAD", "bad"));
    insertQuestDef(st, "Q_E2E_SUMMON_OVERFLOW", summonXml("Q_E2E_SUMMON_OVERFLOW", "2147483648"));
    insertQuestDef(st, "Q_E2E_VALID_ENTER", questXml("Q_E2E_VALID_ENTER",
        stageConditionXml("<EnterCount value=\"2\"/>")));
  }

  private static void insertQuestDef(Statement st, String questId, String xml) throws Exception {
    String escaped = xml.replace("'", "''");
    st.execute("INSERT INTO quest_rule_definition(quest_id, category, level, definition_xml, source)"
        + " VALUES('" + questId + "', 'GUIDE', 1, '" + escaped + "', 'test')");
    st.execute("INSERT INTO character_quest(character_id, quest_id, state)"
        + " VALUES(" + OWNER + ", '" + questId + "', 'AVAILABLE')");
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
