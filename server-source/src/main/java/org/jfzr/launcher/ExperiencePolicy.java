// 【模块职责】集中保存并校验启动器对应的经验档位。
// 【上游入口与下游输出】本机启动器接口更新有效档位，运行路径按需读取。
// 【线程模型与不变量】共享值更新须通过统一校验，避免旁路产生状态差异。
// 【安全修改指南（供人类与轻量 AI 阅读）】改值域后验证合法档位的设置和读取。
package org.jfzr.launcher;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.jfzr.feature.WriteTxn;

public final class ExperiencePolicy {
  private ExperiencePolicy() {}

  private static final Logger log = LoggerFactory.getLogger(ExperiencePolicy.class);
  private static final int DEFAULT = 3;
  private static final String READ =
      "SELECT value FROM gameplay_setting WHERE key='progression.experience_multiplier'";
  private static final AtomicBoolean invalidReported = new AtomicBoolean();

  public static int get(Connection connection) throws SQLException {
    try (var query = connection.prepareStatement(READ); var rows = query.executeQuery()) {
      return rows.next() ? parseSaved(rows.getString(1)) : DEFAULT;
    }
  }

  private static int parseSaved(String raw) {
    try {
      int value = Integer.parseInt(raw);
      validate(value);
      invalidReported.set(false);
      return value;
    } catch (IllegalArgumentException problem) {
      if (invalidReported.compareAndSet(false, true)) {
        log.warn("Invalid saved experience setting; using the default until corrected");
      }
      return DEFAULT;
    }
  }

  public static void set(Connection connection, int multiplier) throws SQLException {
    setMultiplier(connection, multiplier, "local");
  }

  public static int setMultiplier(Connection connection, int multiplier, String sourceIp)
      throws SQLException {
    validate(multiplier);
    String value = Integer.toString(multiplier);
    int previous;
    try (var transaction = new WriteTxn(connection)) {
      previous = get(connection);
      store(connection, value);
      requireStored(connection, value);
      transaction.commit();
    }
    String origin = sourceIp == null || sourceIp.isBlank() ? "unknown" : sourceIp.trim();
    log.info("AUDIT experience_multiplier_updated sourceIp={} oldMultiplier={} newMultiplier={} timestamp={}",
        origin, previous, multiplier, Instant.now());
    return previous;
  }

  private static void store(Connection connection, String value) throws SQLException {
    String sql = """
        INSERT INTO gameplay_setting(key,value,source)
        VALUES('progression.experience_multiplier',?,'ISSUE-081 launcher')
        ON CONFLICT(key) DO UPDATE SET value=excluded.value
        """;
    try (var statement = connection.prepareStatement(sql)) {
      statement.setString(1, value);
      if (statement.executeUpdate() != 1) {
        throw new SQLException("Experience setting write was not stored");
      }
    }
  }

  private static void requireStored(Connection connection, String value) throws SQLException {
    try (var query = connection.prepareStatement(READ); var row = query.executeQuery()) {
      if (!row.next() || !value.equals(row.getString(1))) {
        throw new SQLException("Experience setting differs from its committed value");
      }
    }
  }

  private static void validate(int multiplier) {
    if (multiplier < 1 || multiplier > 20) {
      throw new IllegalArgumentException(
          "\u7ecf\u9a8c\u500d\u7387\u5fc5\u987b\u4e3a 1 \u81f3 20 \u7684\u6574\u6570");
    }
  }
}
