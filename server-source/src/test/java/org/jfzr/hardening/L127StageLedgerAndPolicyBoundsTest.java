// 【模块职责】回归验证 StageLedger 精确减法防回绕与异常契约、SoloLootPolicy 大小写与阈值防溢出及 SoloProgressionPolicy.kill 边界。
// 【上游入口与下游输出】独立运行于内存 SQLite；不依赖外部私有资源或线上数据库。
// 【线程模型与不变量】单线程顺序执行；溢出路径必须抛 ArithmeticException 且不得落库任何账本或分录行。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 StageLedger、SoloLootPolicy 或 SoloProgressionPolicy 边界后需同步运行本测试。

package org.jfzr.hardening;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.random.RandomGenerator;
import org.jfzr.balance.SoloLootPolicy;
import org.jfzr.balance.SoloProgressionPolicy;
import org.jfzr.balance.StageLedger;
import org.jfzr.balance.WorldTuning;

/** 针对 L127 审计中 StageLedger、SoloLootPolicy 与 SoloProgressionPolicy 边界缺陷的回归测试。 */
public final class L127StageLedgerAndPolicyBoundsTest {
  private L127StageLedgerAndPolicyBoundsTest() {}

  public static void main(String[] args) throws Exception {
    verifyStageLedgerSubtractionOverflowDoesNotPersist();
    verifyStageLedgerCapDeltaBoundary();
    verifyStageLedgerNetInvalidRateExceptionContract();
    verifySoloLootPolicyCaseNormalization();
    verifySoloLootPolicyTicketRareThresholdNoOverflow();
    verifySoloProgressionPolicyKillNeededBounds();
    System.out.println("PASS: L127 StageLedger, SoloLootPolicy, SoloProgressionPolicy bounds");
  }

  private static void verifyStageLedgerSubtractionOverflowDoesNotPersist() throws Exception {
    try (var db = openLedgerDb(200L)) {
      var before = new StageLedger.Wallet(100L, 0L, 0L, 10L);
      var afterGoldOverflow = new StageLedger.Wallet(100L + (Long.MIN_VALUE + 1L), 0L, 0L, 10L);
      var goldOverflowNative = new StageLedger.Native(0L, 20L, 0L, Long.MIN_VALUE + 1L);
      expectThrows(
          ArithmeticException.class,
          () -> StageLedger.write(db, 7L, "run-gold-ovf", before, afterGoldOverflow, goldOverflowNative, 0L, 0L, 0L, 0L, 0L),
          "极值金币差额必须抛出 ArithmeticException");
      assertLedgerCounts(db, "run-gold-ovf", 0L, 0L);

      var xpOverflowNative = new StageLedger.Native(20L, 0L, Long.MIN_VALUE + 1L, 0L);
      var afterXpOverflow = new StageLedger.Wallet(100L, 0L, 0L, 10L);
      expectThrows(
          ArithmeticException.class,
          () -> StageLedger.write(db, 7L, "run-xp-ovf", before, afterXpOverflow, xpOverflowNative, 0L, 0L, 0L, 0L, 0L),
          "极值经验差额必须抛出 ArithmeticException");
      assertLedgerCounts(db, "run-xp-ovf", 0L, 0L);
    }
  }

  private static void verifyStageLedgerCapDeltaBoundary() throws Exception {
    try (var db = openLedgerDb(Long.MAX_VALUE)) {
      var before = new StageLedger.Wallet(100L, 0L, 0L, 10L);
      var after = new StageLedger.Wallet(110L, 0L, 0L, 30L);
      var nativeValue = new StageLedger.Native(10L, 10L, 20L, 10L);
      StageLedger.write(db, 7L, "run-large-ceiling", before, after, nativeValue, 0L, 0L, 0L, 0L, 0L);
      assertLedgerCounts(db, "run-large-ceiling", 4L, 8L);
      require(
          scalar(db, "SELECT cap_delta FROM p3_stage_ledger WHERE run_id='run-large-ceiling' AND asset='XP'") == 0L,
          "full <= ceiling 且 ceiling 极大时 cap_delta 应为 0");
    }

    try (var db = openLedgerDb(Long.MIN_VALUE + 5L)) {
      var before = new StageLedger.Wallet(100L, 0L, 0L, 10L);
      var after = new StageLedger.Wallet(100L, 0L, 0L, 10L);
      var nativeValue = new StageLedger.Native(0L, 0L, 0L, 0L);
      expectThrows(
          ArithmeticException.class,
          () -> StageLedger.write(db, 7L, "run-cap-ovf", before, after, nativeValue, 0L, 0L, 0L, 0L, 0L),
          "full > ceiling 差值溢出时必须抛出 ArithmeticException");
      assertLedgerCounts(db, "run-cap-ovf", 0L, 0L);
    }
  }

  private static void verifyStageLedgerNetInvalidRateExceptionContract() {
    for (String badRate : new String[] {"abc", "NaN", "1.2.3", "inf"}) {
      try {
        StageLedger.net(1000L, badRate);
        throw new AssertionError("非法倍率未抛出异常: " + badRate);
      } catch (IllegalArgumentException ex) {
        require(
            ex.getClass() == IllegalArgumentException.class,
            "非数字倍率应抛出统一 IllegalArgumentException 而非 " + ex.getClass().getName());
        require(
            ex.getCause() instanceof NumberFormatException,
            "包装异常应保留 NumberFormatException cause");
        require(
            ex.getMessage() != null && ex.getMessage().contains("Invalid clear bonus rate"),
            "异常消息应包含 Invalid clear bonus rate");
      }
    }
  }

  private static void verifySoloLootPolicyCaseNormalization() {
    require(SoloLootPolicy.difficulty("infinite_1") == 3, "小写 infinite_1 应返回难度 3");
    require(SoloLootPolicy.difficulty("  Infinite_42  ") == 3, "带空白混合大小写 Infinite_42 应返回难度 3");
    require(SoloLootPolicy.difficulty("  hard ") == 1, "带空白小写 hard 应返回难度 1");
    require(SoloLootPolicy.difficulty(null) == 0, "null 难度应安全返回 0");

    require(SoloLootPolicy.premium("legendary"), "小写 legendary 应识别为高品质");
    require(SoloLootPolicy.premium("  Myth  "), "带空白混合大小写 Myth 应识别为高品质");
    require(SoloLootPolicy.premium("heaven"), "小写 heaven 应识别为高品质");
    require(!SoloLootPolicy.premium(null), "null 品质应安全返回 false");
    require(!SoloLootPolicy.premium("rare"), "rare 不应识别为高品质");
    require(!SoloLootPolicy.premium("   "), "空白品质应安全返回 false");
  }

  private static void verifySoloLootPolicyTicketRareThresholdNoOverflow() {
    var fixed9000 = new FixedSequenceRandom(9000, 50);
    var extremeHigh =
        SoloLootPolicy.ticket(fixed9000, WorldTuning.DEFAULT, Integer.MAX_VALUE, Integer.MAX_VALUE, 0, false);
    require(
        "RARE".equals(extremeHigh.grade()),
        "极大 d/score 下 roll=9000 应命中被 clamp 到 9600 的 RARE，实际=" + extremeHigh.grade());

    var fixed9700 = new FixedSequenceRandom(9700, 50);
    var aboveCap =
        SoloLootPolicy.ticket(fixed9700, WorldTuning.DEFAULT, Integer.MAX_VALUE, Integer.MAX_VALUE, 0, true);
    require(
        "HIGH".equals(aboveCap.grade()),
        "极大 d/score 下 roll=9700 高于 9600 上限应落到 HIGH，实际=" + aboveCap.grade());

    var fixed100 = new FixedSequenceRandom(100, 50);
    var extremeLow =
        SoloLootPolicy.ticket(fixed100, WorldTuning.DEFAULT, Integer.MIN_VALUE, Integer.MIN_VALUE, 0, false);
    require(
        "HIGH".equals(extremeLow.grade()),
        "极小 d/score 下 rare 应被 clamp 到 0 并落到 HIGH，实际=" + extremeLow.grade());
  }

  private static void verifySoloProgressionPolicyKillNeededBounds() {
    expectThrows(
        IllegalArgumentException.class,
        () -> SoloProgressionPolicy.kill(5000L, 0L, 10, 10, 70, 1, WorldTuning.DEFAULT),
        "needed=0 必须抛出 IllegalArgumentException 而不是静默截断为 1");
    expectThrows(
        IllegalArgumentException.class,
        () -> SoloProgressionPolicy.kill(5000L, -100L, 10, 10, 70, 1, WorldTuning.DEFAULT),
        "needed<0 必须抛出 IllegalArgumentException");

    long valid = SoloProgressionPolicy.kill(5000L, 100_000L, 10, 10, 70, 1, WorldTuning.DEFAULT);
    require(valid == 5000L, "合法正数 needed 下原生经验 5000 应保留，实际=" + valid);
  }

  private static Connection openLedgerDb(long ceiling) throws SQLException {
    var db = DriverManager.getConnection("jdbc:sqlite::memory:");
    try (var sql = db.createStatement()) {
      sql.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      sql.execute("INSERT INTO gameplay_setting VALUES('progression.max_level','1'),('progression.experience_multiplier','1')");
      sql.execute("CREATE TABLE character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER)");
      sql.execute("INSERT INTO character_exp_curve VALUES(1," + ceiling + ")");
    }
    return db;
  }

  private static void assertLedgerCounts(Connection db, String runId, long expectedLedger, long expectedPosting)
      throws SQLException {
    long ledgerRows = scalar(db, "SELECT count(*) FROM p3_stage_ledger WHERE run_id='" + runId + "'");
    long postingRows = scalar(db, "SELECT count(*) FROM p3_stage_posting WHERE run_id='" + runId + "'");
    require(
        ledgerRows == expectedLedger && postingRows == expectedPosting,
        "账本/分录行数不符 run=" + runId + " ledger=" + ledgerRows + " posting=" + postingRows);
  }

  private static long scalar(Connection db, String query) throws SQLException {
    try (var st = db.createStatement(); var rs = st.executeQuery(query)) {
      require(rs.next(), "查询未返回标量结果: " + query);
      return rs.getLong(1);
    }
  }

  private static final class FixedSequenceRandom implements RandomGenerator {
    private final int[] values;
    private int index;

    private FixedSequenceRandom(int... values) {
      this.values = values;
    }

    @Override
    public long nextLong() {
      return nextInt(Integer.MAX_VALUE);
    }

    @Override
    public int nextInt(int bound) {
      int value = values[Math.min(index++, values.length - 1)];
      return Math.floorMod(value, bound);
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (Throwable ex) {
      if (expected.isInstance(ex)) {
        return;
      }
      throw new AssertionError(message + " (实际抛出 " + ex + ")", ex);
    }
    throw new AssertionError(message + " (未抛出异常)");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
