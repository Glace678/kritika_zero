/*
 * 【模块职责】把 SQLite 脚本文本按语句切分。
 * 【上游入口与下游输出】Database.splitStatements 使用返回的语句列表，供多个启动迁移依次执行。
 * 【线程模型与不变量】无共享可变状态；括号内并非隔离条件，识别引号、注释与触发器块。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用引号内分号和触发器分号等反例；未闭合片段应报错。
 */
package org.jfzr.data;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Split first-party SQLite migrations without editing text inside quoted SQL literals. */
final class SqlScript {
  private SqlScript() {}

  static List<String> statements(String sql) {
    var result = new ArrayList<String>();
    var current = new StringBuilder();
    var leading = new ArrayList<String>(3);
    boolean trigger = false, boundary = false, complete = false;
    int i = 0;
    while (i < sql.length()) {
      char c = sql.charAt(i), next = i + 1 < sql.length() ? sql.charAt(i + 1) : 0;
      if (c == '-' && next == '-') {
        i = skipLineComment(sql, i);
        current.append(' ');
        continue;
      }
      if (c == '/' && next == '*') {
        i = skipBlockComment(sql, i);
        current.append(' ');
        continue;
      }
      if (c == '\'' || c == '"' || c == '`' || c == '[') {
        int end = quotedEnd(sql, i, c == '[' ? ']' : c, c != '[');
        current.append(sql, i, end);
        i = end;
        boundary = false;
        complete = false;
        continue;
      }
      if (Character.isLetter(c) || c == '_') {
        int start = i;
        i = wordEnd(sql, start);
        String word = sql.substring(start, i).toUpperCase(Locale.ROOT);
        trigger = trackTriggerKeyword(leading, word, trigger);
        complete = trigger && boundary && "END".equals(word);
        boundary = false;
        current.append(sql, start, i);
        continue;
      }
      current.append(c);
      i++;
      if (c == ';') {
        if (!trigger || complete) {
          String statement = current.toString().trim();
          if (!statement.equals(";")) {
            result.add(statement);
          }

          current.setLength(0);
          leading.clear();
          trigger = false;
          boundary = false;
          complete = false;
        } else {
          boundary = true;
        }
      } else if (!Character.isWhitespace(c)) {
        boundary = false;
        complete = false;
      }
    }
    if (trigger && !complete) {
      throw new IllegalArgumentException("Unterminated SQLite trigger");
    }

    if (!current.toString().isBlank()) {
      result.add(current.toString().trim());
    }

    return result;
  }

  private static int skipLineComment(String sql, int i) {
    while (i < sql.length() && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
      i++;
    }
    return i;
  }

  private static int skipBlockComment(String sql, int i) {
    int end = sql.indexOf("*/", i + 2);
    if (end < 0) {
      throw new IllegalArgumentException("Unterminated SQL comment");
    }
    return end + 2;
  }

  private static int wordEnd(String sql, int start) {
    int i = start + 1;
    while (i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) {
      i++;
    }
    return i;
  }

  private static boolean trackTriggerKeyword(List<String> leading, String word, boolean trigger) {
    if (leading.size() >= 3) {
      return trigger;
    }
    leading.add(word);
    return trigger
        || leading.equals(List.of("CREATE", "TRIGGER"))
        || leading.equals(List.of("CREATE", "TEMP", "TRIGGER"))
        || leading.equals(List.of("CREATE", "TEMPORARY", "TRIGGER"));
  }

  private static int quotedEnd(String sql, int start, char end, boolean doubled) {
    for (int i = start + 1; i < sql.length(); i++) {
      if (sql.charAt(i) != end) {
        continue;
      }

      if (doubled && i + 1 < sql.length() && sql.charAt(i + 1) == end) {
        i++;
        continue;
      }
      return i + 1;
    }
    throw new IllegalArgumentException("Unterminated quoted SQL value");
  }
}
