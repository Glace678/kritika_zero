// 【模块职责】提供零冲突创角宽字符串严格解包、命名白名单与敏感词校验、日志控制符转义及大小写不敏感查重防御胶囊。
// 【上游入口与下游输出】供次日接线窗口由 PlayerManagement、CharacterLifecycle 与 CharacterDao 调用；仅依赖 JDK 21 与标准 JDBC Connection。
// 【线程模型与不变量】纯无状态静态方法与不可变 DecodedName 记录；不吞 SQL 异常，不修改协议失败码与既有字符白名单契约。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更规则后运行 python3 server-source/build.py 与 L055_CreateNameFuzzTest 核验全量毒名拦截与合法名零误杀。

package org.jfzr.redteam.guards;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Set;

/**
 * 创角命名与宽字符串解包防御胶囊（L055）。
 *
 * <p>独立交付、无可变全局状态，用于彻底拦截毒化角色名、内嵌 NUL 线缆失步、日志注入与大小写碰撞。
 */
public final class L055_CreateNameGuard {
  public static final int MIN_NAME_LENGTH = 2;
  public static final int MAX_NAME_LENGTH = 16;
  public static final int MIN_WIRE_UNITS = 1;
  public static final int MAX_WIRE_UNITS = 64;

  private static final Set<String> BAD_WORDS =
      Set.of("gm", "admin", "administrator", "system", "官方", "客服", "管理员", "系统");

  private static final String EXISTS_ACTIVE_NAME_IGNORE_CASE_SQL =
      "SELECT 1 FROM game_character WHERE LOWER(name) = LOWER(?) AND delete_at IS NULL LIMIT 1";

  /** 严格解包后的不可变角色名与精确线缆跨度（单位：字节）。 */
  public record DecodedName(String value, int wireSpan) {}

  private L055_CreateNameGuard() {}

  /**
   * 严格解析创角报文开头的 UTF-16LE 宽字符串，消除内嵌 NUL 导致的偏移失步。
   *
   * @param payload 原始报文体
   * @return 合法时返回包含解码值与真实跨度 {@code 2 + units * 2} 的不可变记录；畸形或空串返回 {@code null}
   */
  public static DecodedName decodeStrictLeadingWString(byte[] payload) {
    if (payload == null || payload.length < 4) {
      return null;
    }
    int units = (payload[0] & 0xFF) | ((payload[1] & 0xFF) << 8);
    if (units < MIN_WIRE_UNITS || units > MAX_WIRE_UNITS) {
      return null;
    }
    int wireSpan = 2 + units * 2;
    if (wireSpan > payload.length) {
      return null;
    }
    if (payload[wireSpan - 2] != 0 || payload[wireSpan - 1] != 0) {
      return null;
    }
    if (units == 1) {
      return null;
    }
    String value = new String(payload, 2, (units - 1) * 2, StandardCharsets.UTF_16LE);
    if (value.indexOf('\u0000') >= 0) {
      return null;
    }
    return new DecodedName(value, wireSpan);
  }

  /**
   * 校验创角名称，严格对齐 {@code P12TownRenameGivenNameService.isValidName}（2-16 字符白名单与敏感词）。
   *
   * @param name 待校验角色名
   * @return 合法返回 {@code true}，否则返回 {@code false}
   */
  public static boolean validateCreateName(String name) {
    return validateCreateName(name, Set.of());
  }

  /**
   * 校验创角名称，并附加可扩展 NPC 黑名单校验（忽略大小写）。
   *
   * @param name 待校验角色名
   * @param npcBlacklist 可选 NPC 名称黑名单集合
   * @return 合法返回 {@code true}，否则返回 {@code false}
   */
  public static boolean validateCreateName(String name, Set<String> npcBlacklist) {
    if (name == null || name.length() < MIN_NAME_LENGTH || name.length() > MAX_NAME_LENGTH) {
      return false;
    }
    if (!allAllowedChars(name)) {
      return false;
    }
    if (containsBadWord(name)) {
      return false;
    }
    return !matchesBlacklist(name, npcBlacklist);
  }

  /**
   * 转义日志中的控制字符、ANSI 序列与双向/零宽格式字符，防止单行日志注入伪造。
   *
   * @param raw 原始输入字符串
   * @return 可安全输出至单行日志的转义结果
   */
  public static String sanitizeForLog(String raw) {
    if (raw == null) {
      return "<null>";
    }
    StringBuilder escaped = new StringBuilder(raw.length());
    for (int i = 0; i < raw.length(); i++) {
      appendEscapedChar(escaped, raw.charAt(i));
    }
    return escaped.toString();
  }

  /**
   * 按大小写不敏感语义检查是否存在同名活跃角色，与排行榜 {@code COLLATE NOCASE} 对齐。
   *
   * <p>数据库异常按 {@code CharacterDao.nameExists} 契约向上抛出 {@link IllegalStateException}，禁止静默吞错。
   *
   * @param conn SQLite 数据库连接
   * @param name 待查重角色名
   * @return 存在同名活跃角色返回 {@code true}，否则返回 {@code false}
   */
  public static boolean existsActiveNameIgnoreCase(Connection conn, String name) {
    if (conn == null) {
      throw new IllegalArgumentException("数据库连接不能为空");
    }
    if (name == null || name.isBlank()) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(EXISTS_ACTIVE_NAME_IGNORE_CASE_SQL)) {
      ps.setString(1, name);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("按名查重角色失败(忽略大小写): " + sanitizeForLog(name), failure);
    }
  }

  private static boolean allAllowedChars(String name) {
    for (int i = 0; i < name.length(); i++) {
      if (!isAllowedNameChar(name.charAt(i))) {
        return false;
      }
    }
    return true;
  }

  private static boolean isAllowedNameChar(char ch) {
    boolean digit = ch >= '0' && ch <= '9';
    boolean latin = (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z');
    boolean cjk = ch >= '\u4E00' && ch <= '\u9FFF';
    return digit || latin || cjk;
  }

  private static boolean containsBadWord(String name) {
    String lower = name.toLowerCase(Locale.ROOT);
    for (String bad : BAD_WORDS) {
      if (lower.contains(bad)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesBlacklist(String name, Set<String> blacklist) {
    if (blacklist == null || blacklist.isEmpty()) {
      return false;
    }
    for (String blocked : blacklist) {
      if (blocked != null && blocked.equalsIgnoreCase(name)) {
        return true;
      }
    }
    return false;
  }

  private static void appendEscapedChar(StringBuilder out, char ch) {
    if (ch == '\r') {
      out.append("\\r");
      return;
    }
    if (ch == '\n') {
      out.append("\\n");
      return;
    }
    if (ch == '\t') {
      out.append("\\t");
      return;
    }
    if (ch == '\u001B') {
      out.append("\\u001B");
      return;
    }
    if (Character.isISOControl(ch) || isBidiOrFormatControl(ch)) {
      out.append(String.format(Locale.ROOT, "\\u%04X", (int) ch));
      return;
    }
    out.append(ch);
  }

  private static boolean isBidiOrFormatControl(char ch) {
    if (Character.getType(ch) == Character.FORMAT) {
      return true;
    }
    return ch == '\u202A'
        || ch == '\u202B'
        || ch == '\u202C'
        || ch == '\u202D'
        || ch == '\u202E'
        || ch == '\u2066'
        || ch == '\u2067'
        || ch == '\u2068'
        || ch == '\u2069';
  }
}
