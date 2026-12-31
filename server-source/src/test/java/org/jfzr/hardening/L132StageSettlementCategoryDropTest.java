/* 【模块职责】定向回归验证 StageSettlementDao 分类掉落加权前按关卡与等级条件预过滤及早退守卫。
 * 【上下游】使用独立 /tmp 临时 SQLite 夹具调用 StageSettlementDao.sampleCategoryRewards 与 sample，不触碰真实存档。
 * 【线程模型与不变量】单线程固定随机种子执行，退出前清理临时库及 WAL 伴生文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】校验过滤前后权重分布与早退随机消耗，修改后直接运行本类 main 方法验证。 */
package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Collection;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.StageSettlementDao;

public final class L132StageSettlementCategoryDropTest {
  private static final int SAMPLE_ROUNDS = 50;

  private L132StageSettlementCategoryDropTest() {}

  public static void main(String[] args) throws Exception {
    Path dbPath = Files.createTempFile("l132-stage-settlement-category-", ".db");
    try (Database database = new Database(dbPath.toString());
        Connection connection = database.open()) {
      initSchema(connection);
      verifyHighWeightMismatchDoesNotDiluteValidDrop(database, connection);
      verifyAllFilteredWithZeroGoldReturnsEmptyEarly(database, connection);
      verifyAllFilteredWithPositiveGoldFallsBackToGold(database, connection);
      verifyUnconditionalEntryRemainsCompatible(database, connection);
      System.out.println("PASS L132StageSettlementCategoryDropTest");
    } finally {
      cleanupSqliteFiles(dbPath);
    }
  }

  private static void initSchema(Connection connection) throws Exception {
    executeAll(connection, createTableStatements());
    executeAll(connection, seedCategoryStatements());
  }

  private static List<String> createTableStatements() {
    return List.of(
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, ItemLevel INT)",
        "INSERT INTO ItemInfo VALUES(1, 'ValidStone', 'Rare', 15)",
        "INSERT INTO ItemInfo VALUES(2, 'MismatchStageStone', 'Rare', 15)",
        "INSERT INTO ItemInfo VALUES(3, 'MismatchLevelStone', 'Rare', 55)",
        "INSERT INTO ItemInfo VALUES(4, 'UnconditionalStone', 'Common', 10)",
        "CREATE TABLE StageRewardGoldElement("
            + "row_id INTEGER, StageLevel INTEGER, ClearRank TEXT, GoldRange TEXT)",
        "INSERT INTO StageRewardGoldElement VALUES(1, 15, 'S', '(250,250)')",
        "CREATE TABLE CategoryDropInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, RandomEnhanceInfoId TEXT,"
            + "DropCount TEXT, DropProbability TEXT, Gold_DropCount TEXT,"
            + "Gold_Probability TEXT, Gold_AmountRange TEXT)",
        "CREATE TABLE DropItemInfo("
            + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
            + "_ordinal TEXT, Id TEXT, Probability TEXT, DropCondition_StageIds TEXT,"
            + "DropCondition_StageLevelRange TEXT, DropCount TEXT, RandomEnhanceInfoId TEXT)");
  }

  private static List<String> seedCategoryStatements() {
    return List.of(
        // 分类 1：高权重不匹配关卡/等级条目与低权重合法条目共存
        "INSERT INTO CategoryDropInfo VALUES("
            + "1, 'CatMixed', '', '1', '100', '(0,0)', '0', '')",
        "INSERT INTO DropItemInfo VALUES("
            + "1, 'CategoryDropInfo', '1', '0', 'MismatchStageStone', '10000',"
            + "'OtherStage', '(10,20)', '(1,1)', '')",
        "INSERT INTO DropItemInfo VALUES("
            + "2, 'CategoryDropInfo', '1', '1', 'MismatchLevelStone', '10000',"
            + "'TargetStage', '(50,60)', '(1,1)', '')",
        "INSERT INTO DropItemInfo VALUES("
            + "3, 'CategoryDropInfo', '1', '2', 'ValidStone', '1',"
            + "'TargetStage', '(10,20)', '(2,2)', '')",
        // 分类 2：全部条目不匹配且金币概率为 0（使用小数 DropCount 校验早退不消耗 rollDrawCount）
        "INSERT INTO CategoryDropInfo VALUES("
            + "2, 'CatAllFilteredNoGold', '', '1.5', '100', '(0,0)', '0', '')",
        "INSERT INTO DropItemInfo VALUES("
            + "4, 'CategoryDropInfo', '2', '0', 'MismatchStageStone', '10000',"
            + "'OtherStage', '(10,20)', '(1,1)', '')",
        "INSERT INTO DropItemInfo VALUES("
            + "5, 'CategoryDropInfo', '2', '1', 'MismatchLevelStone', '10000',"
            + "'TargetStage', '(50,60)', '(1,1)', '')",
        // 分类 3：全部条目不匹配但金币概率 > 0（显式配置 AmountRange）
        "INSERT INTO CategoryDropInfo VALUES("
            + "3, 'CatAllFilteredDirectGold', '', '1', '100', '(1,1)', '1', '(120,120)')",
        "INSERT INTO DropItemInfo VALUES("
            + "6, 'CategoryDropInfo', '3', '0', 'MismatchStageStone', '10000',"
            + "'OtherStage', '(10,20)', '(1,1)', '')",
        // 分类 4：全部条目不匹配但金币概率 > 0（空 AmountRange 回退 StageRewardGoldElement）
        "INSERT INTO CategoryDropInfo VALUES("
            + "4, 'CatAllFilteredTableGold', '', '1', '100', '(1,1)', '1', '')",
        "INSERT INTO DropItemInfo VALUES("
            + "7, 'CategoryDropInfo', '4', '0', 'MismatchLevelStone', '10000',"
            + "'TargetStage', '(50,60)', '(1,1)', '')",
        // 分类 5：无条件限制条目兼容验证
        "INSERT INTO CategoryDropInfo VALUES("
            + "5, 'CatUnconditional', '', '1', '100', '(0,0)', '0', '')",
        "INSERT INTO DropItemInfo VALUES("
            + "8, 'CategoryDropInfo', '5', '0', 'UnconditionalStone', '1', '', '', '(3,3)', '')");
  }

  private static void executeAll(Connection connection, List<String> statements) throws Exception {
    try (var st = connection.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void verifyHighWeightMismatchDoesNotDiluteValidDrop(
      Database database, Connection connection) throws Exception {
    StageSettlementDao dao = new StageSettlementDao(database, new Random(20261230L));
    for (int i = 0; i < SAMPLE_ROUNDS; i++) {
      List<StageSettlementDao.Reward> rewards = invokeSampleCategoryRewards(
          dao, connection, List.of("CatMixed"), "TargetStage", 15, "S", 2);
      assertTrue(rewards.size() == 1,
          "高权重不匹配条目不应稀释合法掉落，实际返回数量=" + rewards.size());
      StageSettlementDao.Reward reward = rewards.get(0);
      assertTrue("ITEM".equals(reward.kind()) && "ValidStone".equals(reward.itemId())
          && reward.count() == 2,
          "应稳定命中 ValidStone x2，实际=" + reward);
    }

    QuestRulesDao.Value source = new QuestRulesDao.Value(
        "Reward", "", "", List.of(new QuestRulesDao.Value("CategoryDropInfoIds", "", "CatMixed", List.of())));
    for (int i = 0; i < SAMPLE_ROUNDS; i++) {
      StageSettlementDao.Reward sampled = invokeSample(
          dao, connection, source, "TargetStage", 15, "S", "(10,20)", 2, 1L);
      assertTrue("ITEM".equals(sampled.kind()) && "ValidStone".equals(sampled.itemId()),
          "通过 sample 入口抽样应直接命中 ValidStone，实际=" + sampled);
    }
  }

  private static void verifyAllFilteredWithZeroGoldReturnsEmptyEarly(
      Database database, Connection connection) throws Exception {
    AtomicInteger doubleCalls = new AtomicInteger();
    RandomGenerator countingRandom = new CountingRandom(new Random(20261231L), doubleCalls);
    StageSettlementDao dao = new StageSettlementDao(database, countingRandom);

    List<StageSettlementDao.Reward> rewards = invokeSampleCategoryRewards(
        dao, connection, List.of("CatAllFilteredNoGold"), "TargetStage", 15, "S", 2);
    assertTrue(rewards.isEmpty(),
        "所有 DropInfos 被过滤且金币概率非正时应返回空集合，实际=" + rewards);
    assertTrue(doubleCalls.get() == 1,
        "早退守卫应在 DropProbability 判定后立即返回，不消耗 rollDrawCount 随机数，实际调用次数="
            + doubleCalls.get());
  }

  private static void verifyAllFilteredWithPositiveGoldFallsBackToGold(
      Database database, Connection connection) throws Exception {
    StageSettlementDao dao = new StageSettlementDao(database, new Random(20270101L));
    for (int i = 0; i < SAMPLE_ROUNDS; i++) {
      List<StageSettlementDao.Reward> direct = invokeSampleCategoryRewards(
          dao, connection, List.of("CatAllFilteredDirectGold"), "TargetStage", 15, "S", 2);
      assertTrue(direct.size() == 1 && "GOLD".equals(direct.get(0).kind())
          && direct.get(0).gold() == 120L,
          "全过滤且显式金币概率为正时应稳定回退至 120 金币，实际=" + direct);

      List<StageSettlementDao.Reward> fromTable = invokeSampleCategoryRewards(
          dao, connection, List.of("CatAllFilteredTableGold"), "TargetStage", 15, "S", 2);
      assertTrue(fromTable.size() == 1 && "GOLD".equals(fromTable.get(0).kind())
          && fromTable.get(0).gold() == 250L,
          "全过滤且回退 StageRewardGoldElement 时应稳定返回 250 金币，实际=" + fromTable);
    }
  }

  private static void verifyUnconditionalEntryRemainsCompatible(
      Database database, Connection connection) throws Exception {
    StageSettlementDao dao = new StageSettlementDao(database, new Random(20270102L));
    List<StageSettlementDao.Reward> rewards = invokeSampleCategoryRewards(
        dao, connection, List.of("CatUnconditional"), "AnyStage", 1, "A", 0);
    assertTrue(rewards.size() == 1 && "ITEM".equals(rewards.get(0).kind())
        && "UnconditionalStone".equals(rewards.get(0).itemId())
        && rewards.get(0).count() == 3,
        "无条件限制条目应全部保留并正常抽中，实际=" + rewards);
  }

  @SuppressWarnings("unchecked")
  private static List<StageSettlementDao.Reward> invokeSampleCategoryRewards(
      StageSettlementDao dao, Connection connection, Collection<String> categoryIds,
      String stageId, int stageLevel, String clearRank, int rewardType) throws Exception {
    Method method = StageSettlementDao.class.getDeclaredMethod(
        "sampleCategoryRewards", Connection.class, Collection.class,
        String.class, int.class, String.class, int.class);
    method.setAccessible(true);
    return (List<StageSettlementDao.Reward>) method.invoke(
        dao, connection, categoryIds, stageId, stageLevel, clearRank, rewardType);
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

  private static final class CountingRandom implements RandomGenerator {
    private final Random delegate;
    private final AtomicInteger doubleCalls;

    private CountingRandom(Random delegate, AtomicInteger doubleCalls) {
      this.delegate = delegate;
      this.doubleCalls = doubleCalls;
    }

    @Override
    public long nextLong() {
      return this.delegate.nextLong();
    }

    @Override
    public double nextDouble() {
      this.doubleCalls.incrementAndGet();
      return this.delegate.nextDouble();
    }
  }
}
