// 【模块职责】集中定义公会成员备注、头衔与入会申请留言的 UTF-16 码元上限、写端校验与读出安全截断。
// 【上游入口与下游输出】GuildGovernance、GuildMembership 写库前调用校验；GuildDirectory 读出时按同策略清洗截断。
// 【线程模型与不变量】纯无状态工具方法；缺失或非法 guild_rule 键回退默认值并钳位至硬上限，不劈裂 UTF-16 代理对。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整上限或字符策略后运行 ZenithGuildStageRegression 验证写拒与存量自愈。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

final class GuildTextPolicy {
  static final String RULE_MAX_MEMBER_MEMO = "MaxMemberMemo";
  static final String RULE_MAX_MEMBER_TITLE = "MaxMemberTitle";
  static final String RULE_MAX_APPLICATION_MEMO = "MaxApplicationMemo";

  static final int DEFAULT_MEMBER_MEMO = 100;
  static final int HARD_MAX_MEMBER_MEMO = 120;
  static final int DEFAULT_MEMBER_TITLE = 32;
  static final int HARD_MAX_MEMBER_TITLE = 64;
  static final int DEFAULT_APPLICATION_MEMO = 100;
  static final int HARD_MAX_APPLICATION_MEMO = 120;

  private GuildTextPolicy() {}

  static int maxMemberMemo(Connection connection) throws SQLException {
    return configuredLimit(
        connection, RULE_MAX_MEMBER_MEMO, DEFAULT_MEMBER_MEMO, HARD_MAX_MEMBER_MEMO);
  }

  static int maxMemberTitle(Connection connection) throws SQLException {
    return configuredLimit(
        connection, RULE_MAX_MEMBER_TITLE, DEFAULT_MEMBER_TITLE, HARD_MAX_MEMBER_TITLE);
  }

  static int maxApplicationMemo(Connection connection) throws SQLException {
    return configuredLimit(
        connection,
        RULE_MAX_APPLICATION_MEMO,
        DEFAULT_APPLICATION_MEMO,
        HARD_MAX_APPLICATION_MEMO);
  }

  static boolean isValid(String value, int maxUnits) {
    if (value == null || maxUnits < 0 || value.length() > maxUnits) {
      return false;
    }
    int i = 0;
    while (i < value.length()) {
      char ch = value.charAt(i);
      if (Character.isHighSurrogate(ch)) {
        if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
          return false;
        }
        if (isForbidden(Character.toCodePoint(ch, value.charAt(i + 1)))) {
          return false;
        }
        i += 2;
        continue;
      }
      if (Character.isLowSurrogate(ch) || isForbidden(ch)) {
        return false;
      }
      i += 1;
    }
    return true;
  }

  static String clampForWire(String raw, int maxUnits) {
    if (raw == null || raw.isEmpty() || maxUnits <= 0) {
      return "";
    }
    if (isValid(raw, maxUnits)) {
      return raw;
    }
    StringBuilder out = new StringBuilder(Math.min(raw.length(), maxUnits));
    int i = 0;
    while (i < raw.length()) {
      char ch = raw.charAt(i);
      if (Character.isHighSurrogate(ch)) {
        if (i + 1 >= raw.length() || !Character.isLowSurrogate(raw.charAt(i + 1))) {
          i += 1;
          continue;
        }
        char low = raw.charAt(i + 1);
        i += 2;
        if (isForbidden(Character.toCodePoint(ch, low))) {
          continue;
        }
        if (out.length() + 2 > maxUnits) {
          break;
        }
        out.append(ch).append(low);
        continue;
      }
      i += 1;
      if (Character.isLowSurrogate(ch) || isForbidden(ch)) {
        continue;
      }
      if (out.length() + 1 > maxUnits) {
        break;
      }
      out.append(ch);
    }
    return out.toString();
  }

  private static boolean isForbidden(int codePoint) {
    return Character.isISOControl(codePoint)
        || Character.getType(codePoint) == Character.FORMAT
        || codePoint == 0x2028
        || codePoint == 0x2029
        || codePoint == '<'
        || codePoint == '>';
  }

  private static int configuredLimit(
      Connection connection, String key, int defaultLimit, int hardLimit) throws SQLException {
    String raw = null;
    try (PreparedStatement query =
        connection.prepareStatement("SELECT value FROM guild_rule WHERE key=?")) {
      query.setString(1, key);
      try (ResultSet rows = query.executeQuery()) {
        if (rows.next()) {
          raw = rows.getString(1);
        }
      }
    }
    if (raw == null || raw.isBlank()) {
      return defaultLimit;
    }
    try {
      int parsed = Integer.parseInt(raw.strip());
      if (parsed <= 0) {
        return defaultLimit;
      }
      return Math.min(parsed, hardLimit);
    } catch (NumberFormatException invalid) {
      return defaultLimit;
    }
  }
}
