/* 【模块职责】验证 QuestCompletionSupport 对召唤形态与空/NONE Type 非平凡子字段的 Fail-Closed 校验及并发交单/跳链不变量。
 * 【上游入口与下游输出】独立创建隔离 SQLite 夹具，调用 QuestCompletionSupport、QuestSummonRequirement、QuestRuntimeDao 与只读连接交叉核验。
 * 【线程模型与不变量】规则单测串行执行，并发交单以 32 线程栅栏竞争校验仅成功一次，只读连接以 PRAGMA query_only=ON 交叉核验落库结果。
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.world.quest.QuestCompletionSupport;
import org.jfzr.world.quest.QuestSummonRequirement;

public final class L144QuestCompletionSupportHardeningTest {
  private static final String NPC_TYPE = "Apple::StaticDatabase::Quest::Condition::NpcCondition";
  private static final String STAGE_A = "Stage_L144_Alpha";
  private static final String STAGE_B = "Stage_L144_Beta";
  private static final String NPC_ID = "Npc_L144_Target";
  private static final long OWNER = 1L;
  private static final long CONCURRENT_GOLD_REWARD = 500L;

  private L144QuestCompletionSupportHardeningTest() {}

  public static void main(String[] args) throws Exception {
    verifyRuleUnitMatrix();
    Path tempDir = Files.createTempDirectory("l144-quest-completion-hardening-");
    Path dbPath = tempDir.resolve("fixture.db");
    try {
      prepareFixtureDb(dbPath);
      try (Database db = new Database(dbPath.toString())) {
        verifyEndToEndFailClosedAndPositiveControls(db, dbPath);
        verifyConcurrentCompletion32Threads(db, dbPath);
        verifyPrerequisiteChainNoSkip(db, dbPath);
      }
      System.out.println("PASS L144QuestCompletionSupportHardeningTest");
    } finally {
      cleanup(tempDir);
    }
  }

  private static void verifyRuleUnitMatrix() throws Exception {
    // 1. 多关卡召唤必须被拦截
    QuestRulesDao.Rule multiStageSummon = parseRule("Q_MULTI_SUMMON", multiStageSummonXml("Q_MULTI_SUMMON"));
    check(QuestSummonRequirement.find(multiStageSummon).isEmpty(), "多关卡召唤不应被 QuestSummonRequirement.find 识别");
    check("NpcConditions".equals(QuestCompletionSupport.unsupportedField(multiStageSummon)),
        "多关卡召唤必须返回 NpcConditions");

    // 2. 混合 Summon + ID（两种顺序）必须被拦截
    QuestRulesDao.Rule mixedFirst = parseRule("Q_MIXED_1", mixedSummonAndIdXml("Q_MIXED_1", true));
    QuestRulesDao.Rule mixedSecond = parseRule("Q_MIXED_2", mixedSummonAndIdXml("Q_MIXED_2", false));
    check("NpcConditions".equals(QuestCompletionSupport.unsupportedField(mixedFirst)),
        "Summon+ID 混合必须返回 NpcConditions");
    check("NpcConditions".equals(QuestCompletionSupport.unsupportedField(mixedSecond)),
        "ID+Summon 混合必须返回 NpcConditions");

    // 3. 空/NONE Type 携带未知非平凡子字段、非平凡 Key 或非平凡 Value 必须被拦截
    verifyEmptyTypeRejections();

    // 4. 合法正例：单关召唤、无多余字段空 Type=NONE 占位、以及标准 ID/RANK/RACE/GROUP
    verifyValidRulePositiveControls();
  }

  private static void verifyEmptyTypeRejections() throws Exception {
    String noneWithUnknown = questXml("Q_NONE_UNKNOWN", "",
        "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type value=\"NONE\"/>"
            + "<UnknownSubRule value=\"5\"/></item></NpcConditions>", "");
    check("NpcConditions".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_NONE_UNKNOWN", noneWithUnknown))),
        "Type=NONE 携带未知非平凡标量字段必须返回 NpcConditions");

    String blankWithNested = questXml("Q_BLANK_NESTED", "",
        "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type value=\"\"/>"
            + "<CustomTargets type=\"array\"><item value=\"BossA\"/></CustomTargets></item></NpcConditions>", "");
    check("NpcConditions".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_BLANK_NESTED", blankWithNested))),
        "空 Type 携带未知非平凡嵌套字段必须返回 NpcConditions");

    String noneWithKey = questXml("Q_NONE_KEY", "",
        "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type value=\"NONE\"/>"
            + "<Key value=\"" + NPC_ID + "\"/><Value value=\"0\"/></item></NpcConditions>", "");
    check("NpcConditions".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_NONE_KEY", noneWithKey))),
        "Type=NONE 携带非平凡 Key 必须返回 NpcConditions");

    String omittedTypeWithValue = questXml("Q_OMIT_VALUE", "",
        "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Key value=\"\"/>"
            + "<Value value=\"3\"/></item></NpcConditions>", "");
    check("NpcConditions".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_OMIT_VALUE", omittedTypeWithValue))),
        "缺失 Type 却携带非平凡 Value 必须返回 NpcConditions");
  }

  private static void verifyValidRulePositiveControls() throws Exception {
    QuestRulesDao.Rule validSummon = parseRule("Q_VALID_SUMMON", singleStageSummonXml("Q_VALID_SUMMON"));
    check(QuestSummonRequirement.find(validSummon).isPresent(), "合法单关召唤应被 QuestSummonRequirement.find 识别");
    check("".equals(QuestCompletionSupport.unsupportedField(validSummon)), "合法单关召唤必须放行");

    String trivialNone = questXml("Q_TRIVIAL_NONE", "",
        "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type value=\"NONE\"/>"
            + "<Key value=\"\"/><Value value=\"0\"/>"
            + "<ApprovedStages type=\"array\"/></item></NpcConditions>", "");
    check("".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_TRIVIAL_NONE", trivialNone))),
        "无多余非平凡字段的 Type=NONE 占位条目必须放行");

    for (String kind : List.of("ID", "RANK", "RACE", "GROUP")) {
      String key = "ID".equals(kind) ? NPC_ID : "BOSS";
      String xml = questXml("Q_OK_" + kind, "",
          "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type value=\"" + kind + "\"/>"
              + "<Key value=\"" + key + "\"/><Value value=\"1\"/>"
              + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"" + STAGE_A + "\"/></ApprovedStages>"
              + "</item></NpcConditions>", "");
      check("".equals(QuestCompletionSupport.unsupportedField(parseRule("Q_OK_" + kind, xml))),
          "标准 NPC 条件类型 " + kind + " 必须放行");
    }
  }

  private static void verifyEndToEndFailClosedAndPositiveControls(Database db, Path dbPath) throws Exception {
    QuestRuntimeDao runtime = new QuestRuntimeDao(db);
    QuestDao quests = new QuestDao(db);

    for (String blockedId : List.of("Q_E2E_MULTI_SUMMON", "Q_E2E_MIXED", "Q_E2E_NONE_UNKNOWN")) {
      QuestRuntimeDao.Outcome refused = runtime.accept(OWNER, blockedId);
      check(!refused.ok() && !refused.changed(), "未支持形态不应被接取: " + blockedId);
      check("ACCEPT_CONDITION_UNSUPPORTED|NpcConditions".equals(refused.code()),
          "拦截码应为 ACCEPT_CONDITION_UNSUPPORTED|NpcConditions，实际: " + refused.code());
      check(!"ACCEPTED".equals(quests.stateOf(OWNER, blockedId))
          && !"COMPLETABLE".equals(quests.stateOf(OWNER, blockedId)),
          "被拦截任务不得进入 ACCEPTED 或 COMPLETABLE: " + blockedId);
    }

    QuestRuntimeDao.Outcome accepted = runtime.accept(OWNER, "Q_E2E_VALID_SUMMON");
    check(accepted.ok() && accepted.changed(), "合法单关召唤应接取成功: " + accepted.code());
    check("ACCEPTED".equals(quests.stateOf(OWNER, "Q_E2E_VALID_SUMMON")), "合法单关召唤应处于 ACCEPTED");

    QuestRuntimeDao.Outcome premature = runtime.complete(OWNER, "Q_E2E_VALID_SUMMON", "", false);
    check(!premature.ok() && "NOT_COMPLETABLE".equals(premature.code()),
        "未击杀召唤目标前不得交单: " + premature.code());

    try (Connection ro = openReadOnly(dbPath)) {
      check(queryLong(ro, "SELECT COUNT(*) FROM character_quest_counter WHERE character_id=? AND quest_id=? AND kind='SUMMON'",
          OWNER, "Q_E2E_VALID_SUMMON") == 1L, "只读校验：合法单关召唤应生成 1 条 SUMMON 计数器");
      check(queryLong(ro, "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND quest_id IN ('Q_E2E_MULTI_SUMMON','Q_E2E_MIXED','Q_E2E_NONE_UNKNOWN') AND state IN ('ACCEPTED','COMPLETABLE')",
          OWNER) == 0L, "只读校验：被拦截任务不得存在活跃状态");
    }
  }

  private static void verifyConcurrentCompletion32Threads(Database db, Path dbPath) throws Exception {
    QuestRuntimeDao runtime = new QuestRuntimeDao(db);
    QuestDao quests = new QuestDao(db);
    String questId = "Q_CONCURRENT_32";

    QuestRuntimeDao.Outcome accepted = runtime.accept(OWNER, questId);
    check(accepted.ok() && accepted.changed(), "并发交单任务接取失败: " + accepted.code());
    check(quests.recordKill(OWNER, questId, STAGE_A, NPC_ID), "击杀推进应命中并发交单任务");
    runtime.refresh(OWNER);
    check("COMPLETABLE".equals(quests.stateOf(OWNER, questId)), "击杀后任务应变为 COMPLETABLE");

    long goldBefore;
    try (Connection ro = openReadOnly(dbPath)) {
      goldBefore = queryLong(ro, "SELECT gold FROM game_character WHERE id=?", OWNER);
    }

    int threads = 32;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<QuestRuntimeDao.Outcome>> futures = submitConcurrentCompletes(pool, runtime, questId, threads, ready, start);
      check(ready.await(10, TimeUnit.SECONDS), "32 线程未在超时内就绪");
      start.countDown();
      int succeeded = countConcurrentSuccesses(futures);
      check(succeeded == 1, "32 线程并发交单必须仅成功 1 次，实际: " + succeeded);
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }

    try (Connection ro = openReadOnly(dbPath)) {
      check(queryLong(ro, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id=?",
          OWNER, questId) == 1L, "只读校验：并发交单历史记录必须恰好 1 条");
      check(queryLong(ro, "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND quest_id=? AND event='COMPLETE'",
          OWNER, questId) == 1L, "只读校验：并发交单奖励事件必须恰好 1 条");
      long goldAfter = queryLong(ro, "SELECT gold FROM game_character WHERE id=?", OWNER);
      check(goldAfter == goldBefore + CONCURRENT_GOLD_REWARD,
          "只读校验：并发交单金币增量必须恰好等于单次奖励，实际 delta=" + (goldAfter - goldBefore));
    }
  }

  private static List<Future<QuestRuntimeDao.Outcome>> submitConcurrentCompletes(
      ExecutorService pool, QuestRuntimeDao runtime, String questId, int threads,
      CountDownLatch ready, CountDownLatch start) {
    List<Future<QuestRuntimeDao.Outcome>> futures = new ArrayList<>(threads);
    for (int i = 0; i < threads; i++) {
      futures.add(pool.submit(() -> {
        ready.countDown();
        start.await();
        return runtime.complete(OWNER, questId, "", false);
      }));
    }
    return futures;
  }

  private static int countConcurrentSuccesses(List<Future<QuestRuntimeDao.Outcome>> futures) throws Exception {
    int succeeded = 0;
    for (Future<QuestRuntimeDao.Outcome> future : futures) {
      QuestRuntimeDao.Outcome outcome = future.get(15, TimeUnit.SECONDS);
      if (outcome.ok() && outcome.changed()) {
        succeeded++;
      } else {
        check(!outcome.ok() && !outcome.changed(), "失败并发调用不得产生变更: " + outcome.code());
      }
    }
    return succeeded;
  }

  private static void verifyPrerequisiteChainNoSkip(Database db, Path dbPath) throws Exception {
    QuestRuntimeDao runtime = new QuestRuntimeDao(db);
    QuestDao quests = new QuestDao(db);
    String step1 = "Q_CHAIN_STEP1";
    String step2 = "Q_CHAIN_STEP2";

    QuestRuntimeDao.Outcome skipped = runtime.accept(OWNER, step2);
    check(!skipped.ok() && !skipped.changed(), "未完成前置任务时不得跳链接取后续任务");
    try (Connection ro = openReadOnly(dbPath)) {
      check(queryLong(ro, "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND quest_id=? AND state IN ('ACCEPTED','COMPLETABLE')",
          OWNER, step2) == 0L, "只读校验：跳链被拒后后续任务不得入库为活跃态");
    }

    QuestRuntimeDao.Outcome acc1 = runtime.accept(OWNER, step1);
    check(acc1.ok() && acc1.changed(), "前置任务接取失败: " + acc1.code());
    check(quests.recordKill(OWNER, step1, STAGE_A, NPC_ID), "前置任务击杀推进失败");
    runtime.refresh(OWNER);
    QuestRuntimeDao.Outcome done1 = runtime.complete(OWNER, step1, "", false);
    check(done1.ok() && done1.changed(), "前置任务交单失败: " + done1.code());

    QuestRuntimeDao.Outcome acc2 = runtime.accept(OWNER, step2);
    check(acc2.ok() && acc2.changed(), "完成前置后应允许接取后续任务: " + acc2.code());
    try (Connection ro = openReadOnly(dbPath)) {
      check(queryLong(ro, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id=?",
          OWNER, step1) == 1L, "只读校验：前置任务历史应落盘");
      check(queryLong(ro, "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND quest_id=? AND state='ACCEPTED'",
          OWNER, step2) == 1L, "只读校验：后续任务应处于 ACCEPTED");
    }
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
    st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'l144-acc', 'x')");
    st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold)"
        + " VALUES(1, 1, 0, 'L144Hero', 27, 1, 0, 100)");
  }

  private static void seedTestQuests(Statement st) throws Exception {
    insertQuestDef(st, "Q_E2E_MULTI_SUMMON", multiStageSummonXml("Q_E2E_MULTI_SUMMON"));
    insertQuestDef(st, "Q_E2E_MIXED", mixedSummonAndIdXml("Q_E2E_MIXED", true));
    insertQuestDef(st, "Q_E2E_NONE_UNKNOWN", questXml("Q_E2E_NONE_UNKNOWN", "",
        "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type value=\"NONE\"/>"
            + "<UnknownSubRule value=\"9\"/></item></NpcConditions>", ""));
    insertQuestDef(st, "Q_E2E_VALID_SUMMON", singleStageSummonXml("Q_E2E_VALID_SUMMON"));
    insertQuestDef(st, "Q_CONCURRENT_32", killQuestXml("Q_CONCURRENT_32", "",
        "<Gold value=\"" + CONCURRENT_GOLD_REWARD + "\"/>"));
    insertQuestDef(st, "Q_CHAIN_STEP1", killQuestXml("Q_CHAIN_STEP1", "", ""));
    insertQuestDef(st, "Q_CHAIN_STEP2", killQuestXml("Q_CHAIN_STEP2",
        "<PrecedingQuests type=\"array\"><item type=\"wstring\" value=\"Q_CHAIN_STEP1\"/></PrecedingQuests>", ""));
  }

  private static void insertQuestDef(Statement st, String questId, String xml) throws Exception {
    String escaped = xml.replace("'", "''");
    st.execute("INSERT INTO quest_rule_definition(quest_id, category, level, definition_xml, source)"
        + " VALUES('" + questId + "', 'GUIDE', 1, '" + escaped + "', 'test')");
    st.execute("INSERT INTO character_quest(character_id, quest_id, state)"
        + " VALUES(" + OWNER + ", '" + questId + "', 'AVAILABLE')");
  }

  private static String singleStageSummonXml(String questId) {
    return questXml(questId, "",
        "<NpcConditions><item type=\"" + NPC_TYPE + "\">"
            + "<SummonNpcHuntingCount type=\"uint32\" value=\"2\"/>"
            + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"" + STAGE_A + "\"/></ApprovedStages>"
            + "</item></NpcConditions>", "");
  }

  private static String multiStageSummonXml(String questId) {
    return questXml(questId, "",
        "<NpcConditions><item type=\"" + NPC_TYPE + "\">"
            + "<SummonNpcHuntingCount type=\"uint32\" value=\"2\"/>"
            + "<ApprovedStages type=\"array\">"
            + "<item type=\"wstring\" value=\"" + STAGE_A + "\"/>"
            + "<item type=\"wstring\" value=\"" + STAGE_B + "\"/>"
            + "</ApprovedStages></item></NpcConditions>", "");
  }

  private static String mixedSummonAndIdXml(String questId, boolean summonFirst) {
    String summonItem = "<item type=\"" + NPC_TYPE + "\">"
        + "<SummonNpcHuntingCount type=\"uint32\" value=\"2\"/>"
        + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"" + STAGE_A + "\"/></ApprovedStages>"
        + "</item>";
    String idItem = "<item type=\"" + NPC_TYPE + "\"><Type value=\"ID\"/>"
        + "<Key value=\"" + NPC_ID + "\"/><Value value=\"1\"/>"
        + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"" + STAGE_A + "\"/></ApprovedStages>"
        + "</item>";
    String body = summonFirst ? summonItem + idItem : idItem + summonItem;
    return questXml(questId, "", "<NpcConditions>" + body + "</NpcConditions>", "");
  }

  private static String killQuestXml(String questId, String extraAccept, String completeReward) {
    String npc = "<NpcConditions><item type=\"" + NPC_TYPE + "\"><Type value=\"ID\"/>"
        + "<Key value=\"" + NPC_ID + "\"/><Value value=\"1\"/>"
        + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"" + STAGE_A + "\"/></ApprovedStages>"
        + "</item></NpcConditions>";
    return questXml(questId, extraAccept, npc, completeReward);
  }

  private static String questXml(String questId, String extraAccept, String completeBody, String completeReward) {
    return "<Quest><Id value=\"" + questId + "\"/><Category value=\"GUIDE\"/><Level value=\"1\"/>"
        + "<AcceptCondition><Level value=\"(1, 70)\"/>" + extraAccept + "</AcceptCondition>"
        + "<CompleteCondition><MinimumDifficulty value=\"NORMAL\"/>" + completeBody + "</CompleteCondition>"
        + "<AcceptReward/><CompleteReward>" + completeReward + "</CompleteReward></Quest>";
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
