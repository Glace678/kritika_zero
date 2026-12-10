package org.jfzr.data;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Split first-party SQLite migrations without editing text inside quoted SQL literals. */
final class SqlScript {
  private SqlScript() { }

  static List<String> statements(String sql) {
    var result = new ArrayList<String>();
    var current = new StringBuilder();
    var leading = new ArrayList<String>(3);
    boolean trigger = false, boundary = false, complete = false;
    int i = 0;
    while (i < sql.length()) {
      char c = sql.charAt(i), next = i+1 < sql.length() ? sql.charAt(i+1) : 0;
      if (c == '-' && next == '-') {
        while (i < sql.length() && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') i++;
        current.append(' '); continue;
      }
      if (c == '/' && next == '*') {
        int end = sql.indexOf("*/", i+2);
        if (end < 0) throw new IllegalArgumentException("Unterminated SQL comment");
        current.append(' '); i = end+2; continue;
      }
      if (c == '\'' || c == '"' || c == '`' || c == '[') {
        int end = quotedEnd(sql, i, c == '[' ? ']' : c, c != '[');
        current.append(sql, i, end); i = end; boundary = false; complete = false; continue;
      }
      if (Character.isLetter(c) || c == '_') {
        int start = i++;
        while (i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i)=='_')) i++;
        String word=sql.substring(start,i).toUpperCase(Locale.ROOT);
        if (leading.size()<3) {
          leading.add(word);
          trigger = trigger || leading.equals(List.of("CREATE","TRIGGER"))
              || leading.equals(List.of("CREATE","TEMP","TRIGGER")) || leading.equals(List.of("CREATE","TEMPORARY","TRIGGER"));
        }
        complete = trigger && boundary && "END".equals(word);
        boundary = false; current.append(sql,start,i); continue;
      }
      current.append(c); i++;
      if (c == ';') {
        if (!trigger || complete) {
          String statement=current.toString().trim();
          if (!statement.equals(";")) result.add(statement);
          current.setLength(0); leading.clear(); trigger=false; boundary=false; complete=false;
        } else { boundary = true; }
      } else if (!Character.isWhitespace(c)) { boundary=false; complete=false; }
    }
    if (trigger && !complete) throw new IllegalArgumentException("Unterminated SQLite trigger");
    if (!current.toString().isBlank()) result.add(current.toString().trim());
    return result;
  }

  private static int quotedEnd(String sql,int start,char end,boolean doubled) {
    for (int i=start+1;i<sql.length();i++) {
      if (sql.charAt(i)!=end) continue;
      if (doubled && i+1<sql.length() && sql.charAt(i+1)==end) { i++; continue; }
      return i+1;
    }
    throw new IllegalArgumentException("Unterminated quoted SQL value");
  }
}
