// 【模块职责】集中保存并校验启动器对应的经验档位。
// 【上游入口与下游输出】本机启动器接口更新有效档位，运行路径按需读取。
// 【线程模型与不变量】共享值更新须通过统一校验，避免旁路产生状态差异。
// 【安全修改指南（供人类与轻量 AI 阅读）】改值域后验证合法档位的设置和读取。
package org.jfzr.launcher;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ExperiencePolicy {
  private ExperiencePolicy() {}

  private static final Logger log = LoggerFactory.getLogger(ExperiencePolicy.class);
  private static final int DEFAULT = 3;
  private static final AtomicBoolean invalidReported = new AtomicBoolean();

  public static int get(Connection connection) throws Exception {
    try (var query =
            connection.prepareStatement(
                "SELECT value FROM gameplay_setting WHERE key='progression.experience_multiplier'");
        var rows = query.executeQuery()) {
      if (!rows.next()) {
        return DEFAULT;
      }

      try {
        int value = Integer.parseInt(rows.getString(1));
        validate(value);
        invalidReported.set(false);
        return value;
      } catch (IllegalArgumentException ex) {
        if (invalidReported.compareAndSet(false, true)) {
          log.warn("Invalid saved experience setting; using the default until corrected");
        }

        return DEFAULT;
      }
    }
  }

  public static void set(Connection connection, int setIndex) throws Exception {
    setMultiplier(connection, setIndex, "local");
  }

  public static int setMultiplier(Connection connection, int newMultiplier, String sourceIp)
      throws Exception {
    validate(newMultiplier);
    int oldMultiplier = get(connection);

    try (PreparedStatement insertGameplaySetting =
        connection.prepareStatement(
            "INSERT INTO gameplay_setting(key,value,source) VALUES('progression.experience_multiplier',?,'ISSUE-081 launcher') ON CONFLICT(key) DO UPDATE SET value=excluded.value")) {
      insertGameplaySetting.setString(1, Integer.toString(newMultiplier));
      insertGameplaySetting.executeUpdate();
    }

    String normalizedSourceIp =
        (sourceIp == null || sourceIp.isBlank()) ? "unknown" : sourceIp.trim();
    log.info(
        "AUDIT experience_multiplier_updated sourceIp={} oldMultiplier={} newMultiplier={} timestamp={}",
        normalizedSourceIp,
        oldMultiplier,
        newMultiplier,
        Instant.now());
    return oldMultiplier;
  }

  private static void validate(int validateIndex) {
    if (validateIndex < 1 || validateIndex > 20) {
      throw new IllegalArgumentException(
          "\u7ecf\u9a8c\u500d\u7387\u5fc5\u987b\u4e3a 1 \u81f3 20 \u7684\u6574\u6570");
    }
  }
}
