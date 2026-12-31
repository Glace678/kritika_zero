// 【模块职责】提供 L072 公会搜索词裁剪、LIKE 通配符字面量转义与 24556 单帧字节预算截断防线。
// 【上游入口与下游输出】供 GuildHandler.searchGuilds 与 GuildDao.search 次日一行接线调用；输出安全搜索词、ESCAPE 模式串及限幅列表。
// 【线程模型与不变量】纯无状态静态工具类，线程安全；搜索词码点数<=64，出站单帧估算字节永不超 60000B（严守 FrameCodec 65529B 上限）。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改常量或截断规则后执行 server-source/build.py 与 GuildWarBankFuzzTest 回归。
package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.ToIntFunction;

public final class L072_GuildSearchGuard {
  public static final int MAX_SEARCH_TERM_CODE_POINTS = 64;
  public static final int DEFAULT_SEARCH_LIMIT = 50;
  public static final int SAFE_FRAME_BODY_BUDGET = 60000;
  public static final int FRAME_HARD_BODY_LIMIT = 65529;
  public static final char LIKE_ESCAPE_CHAR = '\\';

  private L072_GuildSearchGuard() {}

  public static String sanitizeSearchTerm(String raw) {
    if (raw == null || raw.isEmpty()) {
      return "";
    }
    StringBuilder cleaned = new StringBuilder(Math.min(raw.length(), MAX_SEARCH_TERM_CODE_POINTS));
    int accepted = 0;
    int index = 0;
    int length = raw.length();
    while (index < length && accepted < MAX_SEARCH_TERM_CODE_POINTS) {
      int codePoint = raw.codePointAt(index);
      index += Character.charCount(codePoint);
      if (isIllegalControl(codePoint)) {
        continue;
      }
      cleaned.appendCodePoint(codePoint);
      accepted++;
    }
    return cleaned.toString();
  }

  public static String escapeLikePattern(String sanitized) {
    if (sanitized == null || sanitized.isEmpty()) {
      return "%%";
    }
    StringBuilder pattern = new StringBuilder(sanitized.length() + 8);
    pattern.append('%');
    for (int i = 0; i < sanitized.length(); i++) {
      char ch = sanitized.charAt(i);
      if (ch == LIKE_ESCAPE_CHAR || ch == '%' || ch == '_') {
        pattern.append(LIKE_ESCAPE_CHAR);
      }
      pattern.append(ch);
    }
    pattern.append('%');
    return pattern.toString();
  }

  public static <T> List<T> capGuildRowsForFrame(
      List<T> rows, ToIntFunction<T> byteEstimator, int budgetBytes) {
    Objects.requireNonNull(byteEstimator, "byteEstimator");
    if (rows == null || rows.isEmpty() || budgetBytes <= 0) {
      return List.of();
    }
    int effectiveBudget = Math.min(budgetBytes, SAFE_FRAME_BODY_BUDGET);
    List<T> capped = new ArrayList<>(Math.min(rows.size(), DEFAULT_SEARCH_LIMIT));
    long usedBytes = 0L;
    for (T row : rows) {
      int rowBytes = byteEstimator.applyAsInt(row);
      if (rowBytes < 0) {
        throw new IllegalArgumentException("Estimated row bytes must not be negative: " + rowBytes);
      }
      if (usedBytes + rowBytes > effectiveBudget) {
        break;
      }
      capped.add(row);
      usedBytes += rowBytes;
    }
    return Collections.unmodifiableList(capped);
  }

  private static boolean isIllegalControl(int codePoint) {
    return codePoint == 0 || Character.isISOControl(codePoint);
  }
}
