// 【模块职责】提供公会文本转义后定长净化、防二次转义幂等归一及公告/宣传等值短路判定。
// 【上游入口与下游输出】供 GuildGovernance 文本净化与 0x63DD/0x6F91 编辑路径委托；不修改协议与表结构。
// 【线程模型与不变量】纯无状态工具类，线程安全；合法返回值必满足转义后码点数 <= maxCodePoints 且幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更实体规则或控制符边界后运行 L005GuildTextGuardTest 验证。
package org.jfzr.expansion.l005;

import java.util.Objects;
import org.jfzr.data.dao.GuildDao;

public final class L005GuildTextGuard {
  public static final int OPCODE_EDIT_PROMOTION = 0x63DD;
  public static final int OPCODE_EDIT_NOTICE = 0x6F91;

  private L005GuildTextGuard() {}

  public static String sanitizeBounded(String raw, int maxCodePoints, boolean allowNewline) {
    String text = raw == null ? "" : raw;
    if (maxCodePoints < 0 || text.length() > (long) maxCodePoints * 2L) {
      return null;
    }
    if (allowNewline) {
      text = text.replace("\r\n", "\n").replace('\r', '\n');
    }
    if (text.codePointCount(0, text.length()) > maxCodePoints
        || hasInvalidCodePoint(text, allowNewline)) {
      return null;
    }
    String normalized = normalizeEntities(text);
    String escaped = escapeHtml(normalized);
    if (escaped.codePointCount(0, escaped.length()) > maxCodePoints) {
      return null;
    }
    return escaped;
  }

  public static boolean isNoticeChanged(
      GuildDao.Guild currentGuild, String sanitizedTitle, String sanitizedContent) {
    if (currentGuild == null) {
      return true;
    }
    return isNoticeChanged(
        currentGuild.noticeTitle(), currentGuild.noticeContent(), sanitizedTitle, sanitizedContent);
  }

  public static boolean isNoticeChanged(
      String persistedTitle,
      String persistedContent,
      String sanitizedTitle,
      String sanitizedContent) {
    boolean sameTitle =
        Objects.toString(persistedTitle, "").equals(Objects.toString(sanitizedTitle, ""));
    boolean sameContent =
        Objects.toString(persistedContent, "").equals(Objects.toString(sanitizedContent, ""));
    return !sameTitle || !sameContent;
  }

  public static boolean isPromotionChanged(GuildDao.Guild currentGuild, String sanitizedPromotion) {
    if (currentGuild == null) {
      return true;
    }
    return isPromotionChanged(currentGuild.promotion(), sanitizedPromotion);
  }

  public static boolean isPromotionChanged(String persistedPromotion, String sanitizedPromotion) {
    return !Objects.toString(persistedPromotion, "")
        .equals(Objects.toString(sanitizedPromotion, ""));
  }

  private static String normalizeEntities(String value) {
    return value.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
  }

  private static String escapeHtml(String value) {
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  private static boolean hasInvalidCodePoint(String value, boolean allowNewline) {
    return value.codePoints().anyMatch(codePoint -> isInvalidCodePoint(codePoint, allowNewline));
  }

  private static boolean isInvalidCodePoint(int codePoint, boolean allowNewline) {
    if (allowNewline && codePoint == '\n') {
      return false;
    }
    return Character.isISOControl(codePoint)
        || Character.getType(codePoint) == Character.FORMAT
        || Character.getType(codePoint) == Character.SURROGATE
        || codePoint == 0x2028
        || codePoint == 0x2029;
  }
}
