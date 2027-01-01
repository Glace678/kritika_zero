/* 【职责】只读快照连接的 SQL 词法剥离、多语句阻断与 PRAGMA 白名单预检。
 * 【上下游】由同包 DatabaseLease 在只读快照预处理与执行前调用，不直接访问底层连接。
 * 【线程/不变量】纯无状态静态校验；剥离空白与注释后拦截写事务、DDL/DML、多语句及非白名单写 PRAGMA。
 * 【验证】DatabaseLeaseLifecycleRegression 只读快照回归与全量测试编译。
 */
package org.jfzr.data;

import java.util.Locale;
import java.util.Set;

final class ReadOnlySqlGuard {
  static final String READ_ONLY_TXN_ERROR =
      "Read-only snapshot does not allow write transactions";

  private static final Set<String> TXN_KEYWORDS =
      Set.of("BEGIN", "SAVEPOINT", "RELEASE", "COMMIT", "ROLLBACK");
  private static final Set<String> BLOCKED_KEYWORDS =
      Set.of(
          "ATTACH", "DETACH", "VACUUM", "REINDEX", "CREATE", "ALTER", "DROP", "INSERT", "UPDATE",
          "DELETE", "REPLACE");
  private static final Set<String> PRAGMA_ALLOWLIST =
      Set.of(
          "table_info",
          "table_xinfo",
          "index_list",
          "index_info",
          "index_xinfo",
          "foreign_key_list",
          "database_list",
          "compile_options",
          "integrity_check",
          "quick_check");

  private ReadOnlySqlGuard() {}

  static String violationReason(String sql) {
    int start = skipTrivia(sql, 0);
    if (start < 0) {
      return "Read-only snapshot does not allow unclosed SQL comments";
    }
    int end = findStatementEnd(sql, start);
    if (end < 0) {
      return "Read-only snapshot does not allow multi-statement or malformed SQL";
    }
    if (start >= end) {
      return null;
    }
    int keyEnd = scanWordEnd(sql, start, end);
    String keyword = sql.substring(start, keyEnd).toUpperCase(Locale.ROOT);
    if (TXN_KEYWORDS.contains(keyword)) {
      return READ_ONLY_TXN_ERROR;
    }
    if (BLOCKED_KEYWORDS.contains(keyword)) {
      return "Read-only snapshot does not allow " + keyword + " statements";
    }
    if (keyword.equals("PRAGMA") && !isAllowedPragma(sql, keyEnd, end)) {
      return "Read-only snapshot does not allow mutating PRAGMA statements";
    }
    if (keyword.equals("WITH")) {
      return withViolationReason(sql, keyEnd, end);
    }
    return null;
  }

  private static boolean isQuoteStart(char ch) {
    return ch == '\'' || ch == '"' || ch == '`' || ch == '[';
  }

  private static boolean isCommentStart(String sql, int pos, int len) {
    if (pos + 1 >= len) {
      return false;
    }
    char ch = sql.charAt(pos);
    char next = sql.charAt(pos + 1);
    return (ch == '-' && next == '-') || (ch == '/' && next == '*');
  }

  private static int skipTrivia(String sql, int start) {
    int len = sql.length();
    int pos = start;
    while (pos < len) {
      char ch = sql.charAt(pos);
      if (Character.isWhitespace(ch)) {
        pos++;
      } else if (ch == '-' && pos + 1 < len && sql.charAt(pos + 1) == '-') {
        pos += 2;
        while (pos < len && sql.charAt(pos) != '\n' && sql.charAt(pos) != '\r') {
          pos++;
        }
      } else if (ch == '/' && pos + 1 < len && sql.charAt(pos + 1) == '*') {
        int close = sql.indexOf("*/", pos + 2);
        if (close < 0) {
          return -1;
        }
        pos = close + 2;
      } else {
        break;
      }
    }
    return pos;
  }

  private static int skipQuoted(String sql, int start) {
    char open = sql.charAt(start);
    char close = open == '[' ? ']' : open;
    int len = sql.length();
    int pos = start + 1;
    while (pos < len) {
      if (sql.charAt(pos) == close) {
        if (open != '[' && pos + 1 < len && sql.charAt(pos + 1) == close) {
          pos += 2;
          continue;
        }
        return pos + 1;
      }
      pos++;
    }
    return -1;
  }

  private static int findStatementEnd(String sql, int start) {
    int len = sql.length();
    int pos = start;
    while (pos < len) {
      char ch = sql.charAt(pos);
      if (isQuoteStart(ch)) {
        pos = skipQuoted(sql, pos);
        if (pos < 0) {
          return -1;
        }
      } else if (isCommentStart(sql, pos, len)) {
        pos = skipTrivia(sql, pos);
        if (pos < 0) {
          return -1;
        }
      } else if (ch == ';') {
        return skipTrivia(sql, pos + 1) == len ? pos : -1;
      } else {
        pos++;
      }
    }
    return len;
  }

  private static int scanWordEnd(String sql, int start, int end) {
    int pos = start;
    while (pos < end) {
      char ch = sql.charAt(pos);
      if (!Character.isLetterOrDigit(ch) && ch != '_') {
        break;
      }
      pos++;
    }
    return pos;
  }

  private static int scanIdentEnd(String sql, int start, int end) {
    if (start >= end) {
      return -1;
    }
    if (isQuoteStart(sql.charAt(start))) {
      int quotedEnd = skipQuoted(sql, start);
      return quotedEnd > start && quotedEnd <= end ? quotedEnd : -1;
    }
    int wordEnd = scanWordEnd(sql, start, end);
    return wordEnd > start ? wordEnd : -1;
  }

  private static String unquoteIdent(String sql, int start, int end) {
    if (isQuoteStart(sql.charAt(start)) && end - start >= 2) {
      return sql.substring(start + 1, end - 1);
    }
    return sql.substring(start, end);
  }

  private static boolean isAllowedPragma(String sql, int afterKeyword, int end) {
    int pos = skipTrivia(sql, afterKeyword);
    int nameEnd = scanIdentEnd(sql, pos, end);
    if (nameEnd < 0) {
      return false;
    }
    String pragmaName = unquoteIdent(sql, pos, nameEnd);
    pos = skipTrivia(sql, nameEnd);
    if (pos < end && sql.charAt(pos) == '.') {
      pos = skipTrivia(sql, pos + 1);
      nameEnd = scanIdentEnd(sql, pos, end);
      if (nameEnd < 0) {
        return false;
      }
      pragmaName = unquoteIdent(sql, pos, nameEnd);
      pos = skipTrivia(sql, nameEnd);
    }
    if (pos >= end) {
      return true;
    }
    if (sql.charAt(pos) != '('
        || !PRAGMA_ALLOWLIST.contains(pragmaName.toLowerCase(Locale.ROOT))) {
      return false;
    }
    return hasCleanPragmaArgs(sql, pos, end);
  }

  private static boolean hasCleanPragmaArgs(String sql, int openParen, int end) {
    int pos = openParen + 1;
    int depth = 1;
    while (pos < end && depth > 0) {
      char ch = sql.charAt(pos);
      if (isQuoteStart(ch)) {
        pos = skipQuoted(sql, pos);
        if (pos < 0) {
          return false;
        }
      } else if (isCommentStart(sql, pos, end)) {
        pos = skipTrivia(sql, pos);
        if (pos < 0) {
          return false;
        }
      } else if (ch == '(') {
        depth++;
        pos++;
      } else if (ch == ')') {
        depth--;
        pos++;
      } else if (ch == '=') {
        return false;
      } else {
        pos++;
      }
    }
    return depth == 0 && skipTrivia(sql, pos) >= end;
  }

  private static String withViolationReason(String sql, int afterWith, int end) {
    int pos = skipTrivia(sql, afterWith);
    if (pos < 0 || pos >= end) {
      return "Read-only snapshot does not allow malformed WITH statement";
    }
    pos = skipOptionalRecursive(sql, pos, end);
    if (pos < 0 || pos >= end) {
      return "Read-only snapshot does not allow malformed WITH statement";
    }
    pos = skipAllCteDefinitions(sql, pos, end);
    if (pos < 0 || pos >= end) {
      return "Read-only snapshot does not allow malformed WITH statement";
    }
    int mainKeyEnd = scanWordEnd(sql, pos, end);
    if (mainKeyEnd <= pos) {
      return "Read-only snapshot does not allow malformed WITH statement";
    }
    String mainKeyword = sql.substring(pos, mainKeyEnd).toUpperCase(Locale.ROOT);
    if (TXN_KEYWORDS.contains(mainKeyword)) {
      return READ_ONLY_TXN_ERROR;
    }
    if (BLOCKED_KEYWORDS.contains(mainKeyword)) {
      return "Read-only snapshot does not allow " + mainKeyword + " statements";
    }
    if (!mainKeyword.equals("SELECT") && !mainKeyword.equals("VALUES")) {
      return "Read-only snapshot does not allow WITH " + mainKeyword + " statements";
    }
    return null;
  }

  private static int skipOptionalRecursive(String sql, int pos, int end) {
    int wordEnd = scanWordEnd(sql, pos, end);
    if (wordEnd <= pos || !sql.substring(pos, wordEnd).equalsIgnoreCase("RECURSIVE")) {
      return pos;
    }
    int next = skipTrivia(sql, wordEnd);
    if (next < 0 || next >= end || sql.charAt(next) == '(') {
      return pos;
    }
    int nextWordEnd = scanWordEnd(sql, next, end);
    if (nextWordEnd > next && sql.substring(next, nextWordEnd).equalsIgnoreCase("AS")) {
      return pos;
    }
    return next;
  }

  private static int skipAllCteDefinitions(String sql, int start, int end) {
    int pos = start;
    while (true) {
      pos = skipCteDefinition(sql, pos, end);
      if (pos < 0 || pos >= end) {
        return -1;
      }
      if (sql.charAt(pos) != ',') {
        return pos;
      }
      pos = skipTrivia(sql, pos + 1);
      if (pos < 0 || pos >= end) {
        return -1;
      }
    }
  }

  private static int skipCteDefinition(String sql, int start, int end) {
    int nameEnd = scanIdentEnd(sql, start, end);
    if (nameEnd < 0) {
      return -1;
    }
    int pos = skipTrivia(sql, nameEnd);
    if (pos < 0 || pos >= end) {
      return -1;
    }
    if (sql.charAt(pos) == '(') {
      pos = skipBalancedParens(sql, pos, end);
      if (pos < 0) {
        return -1;
      }
      pos = skipTrivia(sql, pos);
      if (pos < 0 || pos >= end) {
        return -1;
      }
    }
    int asEnd = scanWordEnd(sql, pos, end);
    if (asEnd <= pos || !sql.substring(pos, asEnd).equalsIgnoreCase("AS")) {
      return -1;
    }
    pos = skipOptionalMaterialized(sql, skipTrivia(sql, asEnd), end);
    if (pos < 0 || pos >= end || sql.charAt(pos) != '(') {
      return -1;
    }
    pos = skipBalancedParens(sql, pos, end);
    return pos < 0 ? -1 : skipTrivia(sql, pos);
  }

  private static int skipOptionalMaterialized(String sql, int pos, int end) {
    if (pos < 0 || pos >= end || sql.charAt(pos) == '(') {
      return pos;
    }
    int wordEnd = scanWordEnd(sql, pos, end);
    if (wordEnd <= pos) {
      return -1;
    }
    String word = sql.substring(pos, wordEnd);
    if (word.equalsIgnoreCase("MATERIALIZED")) {
      return skipTrivia(sql, wordEnd);
    }
    if (!word.equalsIgnoreCase("NOT")) {
      return -1;
    }
    int next = skipTrivia(sql, wordEnd);
    if (next < 0 || next >= end) {
      return -1;
    }
    int nextEnd = scanWordEnd(sql, next, end);
    if (nextEnd <= next || !sql.substring(next, nextEnd).equalsIgnoreCase("MATERIALIZED")) {
      return -1;
    }
    return skipTrivia(sql, nextEnd);
  }

  private static int skipBalancedParens(String sql, int openParen, int end) {
    if (openParen >= end || sql.charAt(openParen) != '(') {
      return -1;
    }
    int pos = openParen + 1;
    int depth = 1;
    while (pos < end && depth > 0) {
      char ch = sql.charAt(pos);
      if (isQuoteStart(ch)) {
        pos = skipQuoted(sql, pos);
      } else if (isCommentStart(sql, pos, end)) {
        pos = skipTrivia(sql, pos);
      } else if (ch == '(') {
        depth++;
        pos++;
      } else if (ch == ')') {
        depth--;
        pos++;
      } else {
        pos++;
      }
      if (pos < 0 || pos > end) {
        return -1;
      }
    }
    return depth == 0 ? pos : -1;
  }
}
