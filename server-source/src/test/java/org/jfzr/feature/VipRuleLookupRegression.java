// 【职责】验证 VIP 规则查询在命中高档位、低积分未命中与缺表故障三种路径上的行为契约。
// 【上下游】使用隔离的合成临时 SQLite 库，通过 FeatureDb.vipRuleFor 调用 ProgressionRewardStore.vipRuleFor。
// 【不变量】仅在表存在且无匹配行时返回默认 BRONZE 1；数据库异常必须保留原始 cause 并抛出 IllegalStateException。
// 【复核】JDK 21 + server.jar 与项目 SQLite JDBC，直接运行本类 main 并在退出前清理临时库。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import org.jfzr.data.Database;

public final class VipRuleLookupRegression {
  private static void expect(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  private static void seedRules(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE vip_level_rule("
              + "level INTEGER PRIMARY KEY, tier TEXT NOT NULL, sub INTEGER NOT NULL, min_point INTEGER NOT NULL)");
      statement.execute(
          "INSERT INTO vip_level_rule(level, tier, sub, min_point) VALUES"
              + " (1, 'BRONZE', 1, 100),"
              + " (4, 'SILVER', 1, 500),"
              + " (10, 'PLATINUM', 2, 3000)");
    }
  }

  private static void verifyHighTierAndFallback(FeatureDb featureDb) {
    String[] platinum = featureDb.vipRuleFor(3500L);
    expect(
        Arrays.equals(platinum, new String[] {"10", "PLATINUM", "2"}),
        "expected PLATINUM rule for 3500 points, got " + Arrays.toString(platinum));

    String[] fallback = featureDb.vipRuleFor(50L);
    expect(
        Arrays.equals(fallback, new String[] {"1", "BRONZE", "1"}),
        "expected default BRONZE 1 when no rule matches 50 points, got " + Arrays.toString(fallback));
  }

  private static void verifyMissingTablePropagatesFailure(Connection connection, FeatureDb featureDb)
      throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute("DROP TABLE vip_level_rule");
    }
    try {
      featureDb.vipRuleFor(3500L);
      throw new AssertionError("expected IllegalStateException when vip_level_rule table is missing");
    } catch (IllegalStateException failure) {
      expect(
          failure.getMessage() != null && failure.getMessage().contains("3500"),
          "missing point context in exception message: " + failure.getMessage());
      expect(
          failure.getCause() instanceof SQLException,
          "expected SQLException cause, got " + failure.getCause());
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDb = args.length > 0 ? Path.of(args[0]) : Files.createTempFile("vip-rule-lookup-", ".db");
    boolean ownTempFile = args.length == 0;
    try (var database = new Database(tempDb.toString()); var connection = database.open()) {
      seedRules(connection);
      var featureDb = new FeatureDb(database);
      verifyHighTierAndFallback(featureDb);
      verifyMissingTablePropagatesFailure(connection, featureDb);
    } finally {
      if (ownTempFile) {
        Files.deleteIfExists(tempDb);
      }
    }
    System.out.println("PASS vipRuleFor high-tier lookup, below-threshold BRONZE fallback, and SQL failure propagation");
  }
}
