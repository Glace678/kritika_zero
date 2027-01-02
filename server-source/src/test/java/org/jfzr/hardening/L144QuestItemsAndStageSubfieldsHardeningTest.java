/* 【模块职责】验证 QuestCompletionSupport 对 Items、Multikills、Chains 与 GotHitBySpecificNpcs 结构与值域的 Fail-Closed 校验。
 * 【上游入口与下游输出】独立创建隔离 SQLite 夹具，调用 QuestCompletionSupport、QuestRuntimeDao、QuestDao 与只读连接交叉核验。
 * 【线程模型与不变量】串行单测与端到端夹具执行；所有非法规则在接取前被拒，不引发零物品秒交、零受击死锁或 stageEvent 事务回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 QuestCompletionSupport 后重跑本测试与 server-source/build.py，严禁放宽断言。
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
import java.util.Map;
import org.jfzr.balance.RunMetrics;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.world.quest.QuestCompletionSupport;

public final class L144QuestItemsAndStageSubfieldsHardeningTest {
  private static final String STAGE_A = "Stage_L144_Perf";
  private static final String ITEM_GEM = "Item_L144_Gem";
  private static final long OWNER = 1L;

  private L144QuestItemsAndStageSubfieldsHardeningTest() {}

  public static void main(String[] args) throws Exception {
    verifyItemsUnitMatrix();
    verifyStagePairUnitMatrix("Multikills");
    verifyStagePairUnitMatrix("Chains");
    verifyGotHitUnitMatrix();

    Path tempDir = Files.createTempDirectory("l144-items-stage-subfields-");
    Path dbPath = tempDir.resolve("fixture.db");
    try {
      prepareFixtureDb(dbPath);
      try (Database db = new Database(dbPath.toString())) {
        verifyEndToEndRejections(db, dbPath);
        verifyEndToEndPositiveControls(db, dbPath);
      }
      System.out.println("PASS L144QuestItemsAndStageSubfieldsHardeningTest");
    } finally {
      cleanup(tempDir);
    }
  }

  private static void verifyItemsUnitMatrix() throws Exception {
    assertUnsupported("Items", "Q_ITEM_NEG", itemsXml("Q_ITEM_NEG", pairXml(ITEM_GEM, "-1")));
    assertUnsupported("Items", "Q_ITEM_ZERO", itemsXml("Q_ITEM_ZERO", pairXml(ITEM_GEM, "0")));
    assertUnsupported("Items", "Q_ITEM_NAN", itemsXml("Q_ITEM_NAN", pairXml(ITEM_GEM, "abc")));
    assertUnsupported("Items", "Q_ITEM_OVF", itemsXml("Q_ITEM_OVF", pairXml(ITEM_GEM, "2147483648")));
    assertUnsupported("Items", "Q_ITEM_SPACE", itemsXml("Q_ITEM_SPACE", pairXml(ITEM_GEM, " 2 ")));
    assertUnsupported("Items", "Q_ITEM_NONPAIR",
        itemsXml("Q_ITEM_NONPAIR", "<item type=\"wstring\" value=\"" + ITEM_GEM + "\"/>"));
    assertUnsupported("Items", "Q_ITEM_BLANK_KEY", itemsXml("Q_ITEM_BLANK_KEY", pairXml("   ", "2")));

    QuestRulesDao.Value nulPair = new QuestRulesDao.Value("item", "pair", "", List.of(
        new QuestRulesDao.Value("key", "wstring", "Item\0Bad", List.of()),
        new QuestRulesDao.Value("value", "uint32", "2", List.of())));
    QuestRulesDao.Rule nulRule = new QuestRulesDao.Rule("Q_ITEM_NUL", "GUIDE", 1,
        new QuestRulesDao.Value("Quest", "", "", List.of(
            new QuestRulesDao.Value("CompleteCondition", "", "", List.of(
                new QuestRulesDao.Value("Items", "map", "", List.of(nulPair)))))));
    check("Items".equals(QuestCompletionSupport.unsupportedField(nulRule)),
        "含 NUL 字节的 Items key 必须返回 Items");

    assertSupported("Q_ITEM_OK", itemsXml("Q_ITEM_OK", pairXml(ITEM_GEM, "3")));
    assertSupported("Q_ITEM_MAX", itemsXml("Q_ITEM_MAX", pairXml(ITEM_GEM, "2147483647")));
    assertSupported("Q_ITEM_EMPTY", questXml("Q_ITEM_EMPTY", "<Items type=\"map\"/>"));
  }

  private static void verifyStagePairUnitMatrix(String field) throws Exception {
    assertUnsupported(field, "Q_" + field + "_NONPAIR",
        stageFieldXml("Q_" + field + "_NONPAIR", field, "<item type=\"wstring\" value=\"3\"/>"));
    assertUnsupported(field, "Q_" + field + "_NAN_K",
        stageFieldXml("Q_" + field + "_NAN_K", field, pairXml("abc", "1")));
    assertUnsupported(field, "Q_" + field + "_NAN_V",
        stageFieldXml("Q_" + field + "_NAN_V", field, pairXml("3", "xyz")));
    assertUnsupported(field, "Q_" + field + "_ZERO_K",
        stageFieldXml("Q_" + field + "_ZERO_K", field, pairXml("0", "1")));
    assertUnsupported(field, "Q_" + field + "_ZERO_V",
        stageFieldXml("Q_" + field + "_ZERO_V", field, pairXml("3", "0")));
    assertUnsupported(field, "Q_" + field + "_NEG_K",
        stageFieldXml("Q_" + field + "_NEG_K", field, pairXml("-3", "1")));
    assertUnsupported(field, "Q_" + field + "_NEG_V",
        stageFieldXml("Q_" + field + "_NEG_V", field, pairXml("3", "-1")));
    assertUnsupported(field, "Q_" + field + "_OVF",
        stageFieldXml("Q_" + field + "_OVF", field, pairXml("3", "2147483648")));

    assertSupported("Q_" + field + "_OK",
        stageFieldXml("Q_" + field + "_OK", field, pairXml("3", "2")));
    assertSupported("Q_" + field + "_EMPTY",
        stageFieldXml("Q_" + field + "_EMPTY", field, ""));
  }

  private static void verifyGotHitUnitMatrix() throws Exception {
    String field = "GotHitBySpecificNpcs";
    assertUnsupported(field, "Q_HIT_ZERO", hitXml("Q_HIT_ZERO", "NONE", "", "0", ""));
    assertUnsupported(field, "Q_HIT_NEG", hitXml("Q_HIT_NEG", "NONE", "", "-1", ""));
    assertUnsupported(field, "Q_HIT_NAN", hitXml("Q_HIT_NAN", "NONE", "", "abc", ""));
    assertUnsupported(field, "Q_HIT_OVF", hitXml("Q_HIT_OVF", "NONE", "", "2147483648", ""));
    assertUnsupported(field, "Q_HIT_MISSING",
        stageFieldXml("Q_HIT_MISSING", field, "<item><Type value=\"NONE\"/><Key value=\"\"/></item>"));
    assertUnsupported(field, "Q_HIT_UNKNOWN",
        hitXml("Q_HIT_UNKNOWN", "NONE", "", "3", "<UnknownSubRule value=\"1\"/>"));
    assertUnsupported(field, "Q_HIT_NON_NONE", hitXml("Q_HIT_NON_NONE", "ID", "NpcA", "3", ""));
    assertUnsupported(field, "Q_HIT_KEY", hitXml("Q_HIT_KEY", "NONE", "NpcA", "3", ""));

    assertSupported("Q_HIT_OK_1", hitXml("Q_HIT_OK_1", "NONE", "", "1", ""));
    assertSupported("Q_HIT_OK_TRIVIAL",
        hitXml("Q_HIT_OK_TRIVIAL", "NONE", "", "5", "<UnusedFlag value=\"0\"/>"));
    assertSupported("Q_HIT_EMPTY", stageFieldXml("Q_HIT_EMPTY", field, ""));
  }

  private static void verifyEndToEndRejections(Database db, Path dbPath) throws Exception {
    QuestRuntimeDao runtime = new QuestRuntimeDao(db);
    QuestDao quests = new QuestDao(db);
    Map<String, String> blocked = Map.of(
        "Q_E2E_ITEM_NEG", "Items",
        "Q_E2E_ITEM_NONPAIR", "Items",
        "Q_E2E_MK_NONPAIR", "Multikills",
        "Q_E2E_CHAINS_NAN", "Chains",
        "Q_E2E_HIT_ZERO", "GotHitBySpecificNpcs",
        "Q_E2E_HIT_UNKNOWN", "GotHitBySpecificNpcs");

    for (var entry : blocked.entrySet()) {
      String questId = entry.getKey();
      String expectedCode = "ACCEPT_CONDITION_UNSUPPORTED|" + entry.getValue();
      QuestRuntimeDao.Outcome refused = runtime.accept(OWNER, questId);
      check(!refused.ok() && !refused.changed(), "畸形规则不应被接取: " + questId);
      check(expectedCode.equals(refused.code()),
          "拦截码不匹配: quest=" + questId + " expected=" + expectedCode + " actual=" + refused.code());
      check(!"ACCEPTED".equals(quests.stateOf(OWNER, questId))
          && !"COMPLETABLE".equals(quests.stateOf(OWNER, questId)),
          "被拒任务不得进入活跃态: " + questId);
    }

    try (Connection ro = openReadOnly(dbPath)) {
      check(queryLong(ro, "SELECT COUNT(*) FROM character_quest WHERE character_id=?"
          + " AND quest_id IN ('Q_E2E_ITEM_NEG','Q_E2E_ITEM_NONPAIR','Q_E2E_MK_NONPAIR',"
          + "'Q_E2E_CHAINS_NAN','Q_E2E_HIT_ZERO','Q_E2E_HIT_UNKNOWN')"
          + " AND state IN ('ACCEPTED','COMPLETABLE')", OWNER) == 0L,
          "只读校验：被拦截畸形任务不得存在活跃状态");
    }
  }

  private static void verifyEndToEndPositiveControls(Database db, Path dbPath) throws Exception {
    QuestRuntimeDao runtime = new QuestRuntimeDao(db);
    QuestDao quests = new QuestDao(db);

    verifyPositiveItemQuest(db, runtime, quests);
    verifyPositiveStagePerformanceAndHealthyQuest(dbPath, runtime, quests);

    QuestRuntimeDao.Outcome emptyOk = runtime.accept(OWNER, "Q_E2E_EMPTY_PLACEHOLDERS");
    check(emptyOk.ok() && emptyOk.changed(), "空占位节点任务必须允许接取: " + emptyOk.code());
  }

  private static void verifyPositiveItemQuest(
      Database db, QuestRuntimeDao runtime, QuestDao quests) throws Exception {
    String questId = "Q_E2E_ITEM_OK";
    QuestRuntimeDao.Outcome accepted = runtime.accept(OWNER, questId);
    check(accepted.ok() && accepted.changed(), "合法 Items 任务应允许接取: " + accepted.code());

    QuestRuntimeDao.Outcome premature = runtime.complete(OWNER, questId, "", false);
    check(!premature.ok() && "NOT_COMPLETABLE".equals(premature.code()),
        "零物品时不得秒交合法 Items 任务: " + premature.code());

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO character_inventory(id, character_id, item_id, stack_count, tab, slot_index, equipped)"
          + " VALUES(101, " + OWNER + ", '" + ITEM_GEM + "', 2, 1, 0, 0)");
    }
    runtime.refresh(OWNER);
    check("COMPLETABLE".equals(quests.stateOf(OWNER, questId)), "收集齐物品后应变为 COMPLETABLE");

    QuestRuntimeDao.Outcome completed = runtime.complete(OWNER, questId, "", false);
    check(completed.ok() && completed.changed(), "合法 Items 任务交单失败: " + completed.code());
  }

  private static void verifyPositiveStagePerformanceAndHealthyQuest(
      Path dbPath, QuestRuntimeDao runtime, QuestDao quests) throws Exception {
    String perfQuest = "Q_E2E_STAGE_OK";
    String healthyQuest = "Q_E2E_HEALTHY_CLEAR";
    check(runtime.accept(OWNER, perfQuest).ok(), "合法关卡表现任务应允许接取");
    check(runtime.accept(OWNER, healthyQuest).ok(), "健康通关任务应允许接取");

    runtime.stageEvent(OWNER, STAGE_A, 1, true, "run-insufficient",
        new RunMetrics.QuestEvidence(5, Map.of(3L, 1L), Map.of(5L, 0L)));
    check("ACCEPTED".equals(quests.stateOf(OWNER, perfQuest)), "未达标关卡表现不应完成");
    check("COMPLETABLE".equals(quests.stateOf(OWNER, healthyQuest)), "同角色健康任务必须正常推进且不回滚");

    runtime.stageEvent(OWNER, STAGE_A, 1, true, "run-pass",
        new RunMetrics.QuestEvidence(1, Map.of(3L, 2L), Map.of(5L, 1L)));
    check("COMPLETABLE".equals(quests.stateOf(OWNER, perfQuest)), "达标后合法关卡表现任务应变为 COMPLETABLE");
    check(runtime.complete(OWNER, perfQuest, "", false).ok(), "合法关卡表现任务交单失败");
    check(runtime.complete(OWNER, healthyQuest, "", false).ok(), "健康通关任务交单失败");

    try (Connection ro = openReadOnly(dbPath)) {
      check(queryLong(ro, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=?"
          + " AND quest_id IN ('Q_E2E_ITEM_OK','Q_E2E_STAGE_OK','Q_E2E_HEALTHY_CLEAR')", OWNER) == 3L,
          "只读校验：3 个正向对照任务均应落盘完成历史");
    }
  }

  private static void assertUnsupported(String expectedField, String questId, String xml) throws Exception {
    String actual = QuestCompletionSupport.unsupportedField(parseRule(questId, xml));
    check(expectedField.equals(actual),
        "规则 " + questId + " 预期返回 " + expectedField + "，实际: " + actual);
  }

  private static void assertSupported(String questId, String xml) throws Exception {
    String actual = QuestCompletionSupport.unsupportedField(parseRule(questId, xml));
    check("".equals(actual), "合法规则 " + questId + " 不应被拦截，实际: " + actual);
  }

  private static QuestRulesDao.Rule parseRule(String questId, String xml) throws Exception {
    return new QuestRulesDao.Rule(questId, "GUIDE", 1, QuestRulesDao.parse(xml));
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
    st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'l144-sub-acc', 'x')");
    st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold)"
        + " VALUES(1, 1, 0, 'L144SubHero', 27, 1, 0, 100)");
  }

  private static void seedTestQuests(Statement st) throws Exception {
    insertQuestDef(st, "Q_E2E_ITEM_NEG", itemsXml("Q_E2E_ITEM_NEG", pairXml(ITEM_GEM, "-1")));
    insertQuestDef(st, "Q_E2E_ITEM_NONPAIR",
        itemsXml("Q_E2E_ITEM_NONPAIR", "<item type=\"wstring\" value=\"" + ITEM_GEM + "\"/>"));
    insertQuestDef(st, "Q_E2E_MK_NONPAIR",
        stageFieldXml("Q_E2E_MK_NONPAIR", "Multikills", "<item type=\"wstring\" value=\"3\"/>"));
    insertQuestDef(st, "Q_E2E_CHAINS_NAN",
        stageFieldXml("Q_E2E_CHAINS_NAN", "Chains", pairXml("abc", "1")));
    insertQuestDef(st, "Q_E2E_HIT_ZERO", hitXml("Q_E2E_HIT_ZERO", "NONE", "", "0", ""));
    insertQuestDef(st, "Q_E2E_HIT_UNKNOWN",
        hitXml("Q_E2E_HIT_UNKNOWN", "NONE", "", "3", "<UnknownSubRule value=\"9\"/>"));

    insertQuestDef(st, "Q_E2E_ITEM_OK", itemsXml("Q_E2E_ITEM_OK", pairXml(ITEM_GEM, "2")));
    insertQuestDef(st, "Q_E2E_STAGE_OK", questXml("Q_E2E_STAGE_OK",
        "<StageConditions type=\"map\"><item type=\"pair\"><key value=\"" + STAGE_A + "\"/><value>"
            + "<Multikills type=\"map\">" + pairXml("3", "2") + "</Multikills>"
            + "<Chains type=\"map\">" + pairXml("5", "1") + "</Chains>"
            + "<GotHitBySpecificNpcs type=\"array\"><item>"
            + "<Type value=\"NONE\"/><Key value=\"\"/><GotHitCount value=\"3\"/>"
            + "</item></GotHitBySpecificNpcs></value></item></StageConditions>"));
    insertQuestDef(st, "Q_E2E_HEALTHY_CLEAR", questXml("Q_E2E_HEALTHY_CLEAR",
        "<StageConditions type=\"map\"><item type=\"pair\"><key value=\"" + STAGE_A + "\"/><value>"
            + "<ClearCount value=\"1\"/></value></item></StageConditions>"));
    insertQuestDef(st, "Q_E2E_EMPTY_PLACEHOLDERS", questXml("Q_E2E_EMPTY_PLACEHOLDERS",
        "<Items type=\"map\"/><StageConditions type=\"map\"><item type=\"pair\"><key value=\"" + STAGE_A + "\"/><value>"
            + "<ClearCount value=\"1\"/><Multikills type=\"map\"/><Chains type=\"map\"/>"
            + "<GotHitBySpecificNpcs type=\"array\"/></value></item></StageConditions>"));
  }

  private static void insertQuestDef(Statement st, String questId, String xml) throws Exception {
    String escaped = xml.replace("'", "''");
    st.execute("INSERT INTO quest_rule_definition(quest_id, category, level, definition_xml, source)"
        + " VALUES('" + questId + "', 'GUIDE', 1, '" + escaped + "', 'test')");
    st.execute("INSERT INTO character_quest(character_id, quest_id, state)"
        + " VALUES(" + OWNER + ", '" + questId + "', 'AVAILABLE')");
  }

  private static String pairXml(String key, String value) {
    return "<item type=\"pair\"><key value=\"" + key + "\"/><value value=\"" + value + "\"/></item>";
  }

  private static String itemsXml(String questId, String body) {
    return questXml(questId, "<Items type=\"map\">" + body + "</Items>");
  }

  private static String stageFieldXml(String questId, String field, String body) {
    return questXml(questId, "<StageConditions type=\"map\"><item type=\"pair\">"
        + "<key value=\"" + STAGE_A + "\"/><value><" + field + ">" + body + "</" + field + ">"
        + "</value></item></StageConditions>");
  }

  private static String hitXml(String questId, String type, String key, String count, String extra) {
    String item = "<item><Type value=\"" + type + "\"/><Key value=\"" + key + "\"/>"
        + "<GotHitCount value=\"" + count + "\"/>" + extra + "</item>";
    return stageFieldXml(questId, "GotHitBySpecificNpcs", item);
  }

  private static String questXml(String questId, String completeBody) {
    return "<Quest><Id value=\"" + questId + "\"/><Category value=\"GUIDE\"/><Level value=\"1\"/>"
        + "<AcceptCondition><Level value=\"(1, 70)\"/></AcceptCondition>"
        + "<CompleteCondition><MinimumDifficulty value=\"NORMAL\"/>" + completeBody + "</CompleteCondition>"
        + "<AcceptReward/><CompleteReward/></Quest>";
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
