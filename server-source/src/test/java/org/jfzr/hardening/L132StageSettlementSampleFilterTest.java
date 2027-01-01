/* 【模块职责】定向回归验证 StageSettlementDao.sample 主路径在加权前按 DropCondition 预过滤。
 * 【上游入口与下游输出】使用独立 /tmp 临时 SQLite 夹具调用 StageSettlementDao.sample，不触碰真实存档。
 * 【线程模型与不变量】单线程固定随机种子执行，退出前清理临时库及 WAL 伴生文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】校验关卡列表、竖线分隔、等级范围、全过滤回退与无条件条目，修改后直接运行本类 main 验证。 */
package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.StageSettlementDao;

public final class L132StageSettlementSampleFilterTest {
  private static final int SAMPLE_ROUNDS = 100;

  private L132StageSettlementSampleFilterTest() {}

  public static void main(String[] args) throws Exception {
    Path dbPath = Files.createTempFile("l132-stage-settlement-sample-filter-", ".db");
    try (Database database = new Database(dbPath.toString());
        Connection connection = database.open()) {
      initSchema(connection);
      verifyHighWeightMismatchDoesNotDiluteValidDrop(database, connection);
      verifyPipeSeparatedStageIdsMatching(database, connection);
      verifyChildListStageIdsMatching(database, connection);
      verifyAllFilteredWithZeroWeightsReturnsEmpty(database, connection);
      verifyAllFilteredWithPositiveGoldFallsBackToGold(database, connection);
      verifyUnconditionalEntryRemainsCompatible(database, connection);
      System.out.println("PASS L132StageSettlementSampleFilterTest");
    } finally {
      cleanupSqliteFiles(dbPath);
    }
  }

  private static void initSchema(Connection connection) throws Exception {
    List<String> statements = List.of(
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, ItemLevel INT)",
        "INSERT INTO ItemInfo VALUES(1, 'ValidStone', 'Rare', 15)",
        "INSERT INTO ItemInfo VALUES(2, 'MismatchStageStone', 'Rare', 15)",
        "INSERT INTO ItemInfo VALUES(3, 'MismatchLevelStone', 'Rare', 55)",
        "INSERT INTO ItemInfo VALUES(4, 'PipeMatchedStone', 'Rare', 15)",
        "INSERT INTO ItemInfo VALUES(5, 'ListMatchedStone', 'Rare', 15)",
        "INSERT INTO ItemInfo VALUES(6, 'UnconditionalStone', 'Common', 10)");
    try (var st = connection.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void verifyHighWeightMismatchDoesNotDiluteValidDrop(
      Database database, Connection connection) throws Exception {
    StageSettlementDao dao = new StageSettlementDao(database, new Random(2026123101L));
    QuestRulesDao.Value mismatchStage = dropEntry(
        "MismatchStageStone", "100000", "(1,1)",
        condition(field("StageIds", "OtherStage"), field("StageLevelRange", "(10,20)")));
    QuestRulesDao.Value mismatchLevel = dropEntry(
        "MismatchLevelStone", "100000", "(1,1)",
        condition(field("StageIds", "TargetStage"), field("StageLevelRange", "(50,60)")));
    QuestRulesDao.Value valid = dropEntry(
        "ValidStone", "1", "(2,2)",
        condition(field("StageIds", "TargetStage"), field("StageLevelRange", "(10,20)")));
    QuestRulesDao.Value source = rewardSource(
        "0", "0", "", "0", List.of(mismatchStage, mismatchLevel, valid));

    for (int i = 0; i < SAMPLE_ROUNDS; i++) {
      StageSettlementDao.Reward reward = invokeSample(
          dao, connection, source, "TargetStage", 15, "S", "(10,20)", 2, 1L);
      assertTrue("ITEM".equals(reward.kind())
          && "ValidStone".equals(reward.itemId())
          && reward.count() == 2
          && reward.rewardType() == 2,
          "高权重不匹配条目不应稀释合法翻牌奖励，应 100% 命中 ValidStone x2，实际=" + reward);
    }
  }

  private static void verifyPipeSeparatedStageIdsMatching(
      Database database, Connection connection) throws Exception {
    StageSettlementDao dao = new StageSettlementDao(database, new Random(2026123102L));
    QuestRulesDao.Value pipeEntry = dropEntry(
        "PipeMatchedStone", "1", "(1,1)",
        condition(field("StageIds", "StageAlpha|TargetStage|StageBeta"),
            field("StageLevelRange", "(10,20)")));
    QuestRulesDao.Value mismatchPipe = dropEntry(
        "MismatchStageStone", "100000", "(1,1)",
        condition(field("StageIds", "StageAlpha|StageBeta"),
            field("StageLevelRange", "(10,20)")));
    QuestRulesDao.Value source = rewardSource(
        "0", "0", "", "0", List.of(mismatchPipe, pipeEntry));

    for (int i = 0; i < SAMPLE_ROUNDS; i++) {
      StageSettlementDao.Reward matched = invokeSample(
          dao, connection, source, "TargetStage", 15, "S", "(10,20)", 0, 1L);
      assertTrue("ITEM".equals(matched.kind()) && "PipeMatchedStone".equals(matched.itemId()),
          "竖线分隔 StageIds 应命中 TargetStage，实际=" + matched);
    }

    StageSettlementDao.Reward unmatched = invokeSample(
        dao, connection, source, "StageGamma", 15, "S", "(10,20)", 0, 1L);
    assertTrue("NONE".equals(unmatched.kind()) && unmatched.rewardType() == 0,
        "竖线分隔 StageIds 未包含 StageGamma 时应返回空奖，实际=" + unmatched);
  }

  private static void verifyChildListStageIdsMatching(
      Database database, Connection connection) throws Exception {
    StageSettlementDao dao = new StageSettlementDao(database, new Random(2026123103L));
    QuestRulesDao.Value listMatched = dropEntry(
        "ListMatchedStone", "1", "(1,1)",
        condition(node("StageIds", "", field("item", "StageOne"), field("item", "TargetStage")),
            field("StageLevelRange", "(15,15)")));
    QuestRulesDao.Value listMismatch = dropEntry(
        "MismatchStageStone", "100000", "(1,1)",
        condition(node("StageIds", "", field("item", "StageOne"), field("item", "StageTwo")),
            field("StageLevelRange", "(1,50)")));
    QuestRulesDao.Value source = rewardSource(
        "0", "0", "", "0", List.of(listMismatch, listMatched));

    for (int i = 0; i < SAMPLE_ROUNDS; i++) {
      StageSettlementDao.Reward reward = invokeSample(
          dao, connection, source, "TargetStage", 15, "S", "(10,20)", 2, 1L);
      assertTrue("ITEM".equals(reward.kind()) && "ListMatchedStone".equals(reward.itemId()),
          "子节点列表 StageIds 应 100% 命中 ListMatchedStone，实际=" + reward);
    }
  }

  private static void verifyAllFilteredWithZeroWeightsReturnsEmpty(
      Database database, Connection connection) throws Exception {
    StageSettlementDao dao = new StageSettlementDao(database, new Random(2026123104L));
    QuestRulesDao.Value mismatchStage = dropEntry(
        "MismatchStageStone", "10000", "(1,1)",
        condition(field("StageIds", "OtherStage"), field("StageLevelRange", "(10,20)")));
    QuestRulesDao.Value mismatchLevel = dropEntry(
        "MismatchLevelStone", "10000", "(1,1)",
        condition(field("StageIds", "TargetStage"), field("StageLevelRange", "(50,60)")));
    QuestRulesDao.Value source = rewardSource(
        "0", "0", "", "0", List.of(mismatchStage, mismatchLevel));

    StageSettlementDao.Reward reward = invokeSample(
        dao, connection, source, "TargetStage", 15, "S", "(10,20)", 2, 1L);
    assertTrue("NONE".equals(reward.kind()) && reward.rewardType() == 2,
        "全部条目被过滤且基础权重全为 0 时应安全返回空奖，实际=" + reward);
  }

  private static void verifyAllFilteredWithPositiveGoldFallsBackToGold(
      Database database, Connection connection) throws Exception {
    StageSettlementDao dao = new StageSettlementDao(database, new Random(2026123105L));
    QuestRulesDao.Value mismatchStage = dropEntry(
        "MismatchStageStone", "100000", "(1,1)",
        condition(field("StageIds", "OtherStage"), field("StageLevelRange", "(10,20)")));
    QuestRulesDao.Value source = rewardSource(
        "0", "1", "(180,180)", "0", List.of(mismatchStage));

    for (int i = 0; i < SAMPLE_ROUNDS; i++) {
      StageSettlementDao.Reward reward = invokeSample(
          dao, connection, source, "TargetStage", 15, "S", "(10,20)", 2, 1L);
      assertTrue("GOLD".equals(reward.kind()) && reward.gold() == 180L,
          "全部条目被过滤且金币权重为正时应 100% 命中 180 金币，实际=" + reward);
    }
  }

  private static void verifyUnconditionalEntryRemainsCompatible(
      Database database, Connection connection) throws Exception {
    StageSettlementDao dao = new StageSettlementDao(database, new Random(2026123106L));
    QuestRulesDao.Value unconditional = node(
        "item", "",
        field("Id", "UnconditionalStone"),
        field("Probability", "1"),
        field("DropCount", "(3,3)"));
    QuestRulesDao.Value source = rewardSource(
        "0", "0", "", "0", List.of(unconditional));

    StageSettlementDao.Reward reward = invokeSample(
        dao, connection, source, "AnyStage", 1, "A", "(1,10)", 0, 1L);
    assertTrue("ITEM".equals(reward.kind())
        && "UnconditionalStone".equals(reward.itemId())
        && reward.count() == 3,
        "无 DropCondition 的条目应保持兼容并正常命中，实际=" + reward);
  }

  private static QuestRulesDao.Value rewardSource(
      String nothingProb, String goldProb, String goldRange, String equipProb,
      List<QuestRulesDao.Value> dropInfos) {
    QuestRulesDao.Value gold = node("Gold", "",
        field("Probability", goldProb),
        field("AmountRange", goldRange));
    QuestRulesDao.Value equip = node("Equipable", "", field("Probability", equipProb));
    QuestRulesDao.Value drops = new QuestRulesDao.Value("DropInfos", "Array", "", dropInfos);
    QuestRulesDao.Value table = node("RandomDropInfo", "",
        field("DropCount", "1"),
        field("DropNothingProbability", nothingProb),
        gold,
        equip,
        drops);
    return node("Reward", "", table);
  }

  private static QuestRulesDao.Value dropEntry(
      String itemId, String probability, String dropCount, QuestRulesDao.Value condition) {
    return node("item", "",
        field("Id", itemId),
        field("Probability", probability),
        field("DropCount", dropCount),
        condition);
  }

  private static QuestRulesDao.Value condition(QuestRulesDao.Value... children) {
    return node("DropCondition", "", children);
  }

  private static QuestRulesDao.Value node(
      String name, String value, QuestRulesDao.Value... children) {
    return new QuestRulesDao.Value(name, "", value, List.of(children));
  }

  private static QuestRulesDao.Value field(String name, String value) {
    return node(name, value);
  }

  private static StageSettlementDao.Reward invokeSample(
      StageSettlementDao dao, Connection connection, QuestRulesDao.Value source,
      String stageId, int stageLevel, String clearRank, String equipmentLevels,
      int rewardType, long character) throws Exception {
    Method method = StageSettlementDao.class.getDeclaredMethod(
        "sample", Connection.class, QuestRulesDao.Value.class,
        String.class, int.class, String.class, String.class, int.class, long.class);
    method.setAccessible(true);
    return (StageSettlementDao.Reward) method.invoke(
        dao, connection, source, stageId, stageLevel, clearRank, equipmentLevels,
        rewardType, character);
  }

  private static void cleanupSqliteFiles(Path dbPath) {
    for (String suffix : List.of("", "-wal", "-shm")) {
      try {
        Files.deleteIfExists(Path.of(dbPath.toString() + suffix));
      } catch (Exception ignored) {
        System.err.println("警告：未能删除临时文件 " + dbPath + suffix);
      }
    }
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
