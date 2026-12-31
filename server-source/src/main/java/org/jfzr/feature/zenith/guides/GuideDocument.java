// 【模块职责】在系统边界把简短攻略 JSON 解析成有类型、不可变的三阶段数据。
// 【上下游】只接本机 SQLite JSON 解析器；同一个规范序列用于收藏、导入和导出。
// 【不变量】不接收 SQL、网址、账号或操作码；数量、类型、ID、文字、阶段层级仅在边界解析一次。
// 【修改指南】拓展字段请更改版本；不要静默忽略未知属性或拿字符串伪装数值。
package org.jfzr.feature.zenith.guides;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.regex.Pattern;
import org.jfzr.admin.AdminSupport;

public record GuideDocument(String role, String title, List<Step> stages) {
  public record Skill(String id, int rank) {}

  public record Step(
      int level,
      List<Skill> skills,
      List<String> items,
      List<String> imprints,
      List<String> sets) {}

  private record Cell(String type, Object value) {
    String text(String need) {
      require(type.equals(need), "expected " + need);
      return value.toString();
    }

    int integer() {
      require(type.equals("integer") && value instanceof Number, "expected integer");
      long n = ((Number) value).longValue();
      require(n >= Integer.MIN_VALUE && n <= Integer.MAX_VALUE, "guide integer out of range");
      return (int) n;
    }

    String id() {
      return safeId(text("text"));
    }
  }

  public static void require(boolean ok, String message) {
    if (!ok) {
      throw new IllegalArgumentException(message);
    }
  }

  private static final int MAX_TITLE_CODE_POINTS = 48;
  private static final int MAX_CONSECUTIVE_COMBINING_MARKS = 2;
  private static final int MAX_TOTAL_COMBINING_MARKS = 8;
  private static final Pattern DANGEROUS_PROTOCOL =
      Pattern.compile("(?:javascript|vbscript|asfunction|data)\\s*:", Pattern.CASE_INSENSITIVE);

  public static String safeId(String key) {
    require(key != null && key.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}"), "invalid original ID");
    return key;
  }

  private static List<Cell> array(Connection db, String source, int max) throws SQLException {
    require(AdminSupport.scalar(db, "SELECT json_valid(?)", source) == 1, "invalid JSON");
    require(
        AdminSupport.scalar(db, "SELECT json_type(?)='array'", source) == 1, "expected JSON list");
    var list = new ArrayList<Cell>();
    for (var row :
        AdminSupport.rows(
            db, "SELECT type,value FROM json_each(?) ORDER BY key LIMIT ?", source, max + 1)) {
      list.add(new Cell((String) row.get("type"), row.get("value")));
    }
    require(list.size() <= max, "too many guide entries");
    return list;
  }

  private static List<Cell> shape(Connection db, String source, int n) throws SQLException {
    var result = array(db, source, n);
    require(result.size() == n, "incorrect guide shape");
    return result;
  }

  private static List<String> ids(Connection db, Cell cell) throws SQLException {
    var out = new LinkedHashSet<String>();
    for (var id : array(db, cell.text("array"), 24)) {
      require(out.add(id.id()), "repeated ID in stage");
    }
    return List.copyOf(out);
  }

  private static List<Skill> skills(Connection db, Cell cell) throws SQLException {
    var out = new ArrayList<Skill>();
    Set<String> unique = new HashSet<>();
    for (var pair : array(db, cell.text("array"), 24)) {
      var p = shape(db, pair.text("array"), 2);
      String id = p.get(0).id();
      require(unique.add(id), "repeated skill in stage");
      out.add(new Skill(id, p.get(1).integer()));
    }
    return List.copyOf(out);
  }

  private static Step step(Connection db, Cell cell) throws SQLException {
    var v = shape(db, cell.text("array"), 5);
    return new Step(
        v.get(0).integer(),
        skills(db, v.get(1)),
        ids(db, v.get(2)),
        ids(db, v.get(3)),
        ids(db, v.get(4)));
  }

  public static GuideDocument parse(Connection db, String source) throws SQLException {
    require(source != null && source.length() <= 16000, "guide JSON too long");
    require(
        source.codePoints().noneMatch(cp -> Character.getType(cp) == Character.SURROGATE),
        "invalid title: lone surrogate");
    var v = shape(db, source, 4);
    require(v.get(0).integer() == 1, "unrecognized guide version");
    String role = v.get(1).id(), title = v.get(2).text("text");
    validateTitle(title);
    var items = shape(db, v.get(3).text("array"), 3);
    List<Step> stages = new ArrayList<>();
    for (var i : items) {
      stages.add(step(db, i));
    }
    return new GuideDocument(role, title, List.copyOf(stages));
  }

  private static void validateTitle(String title) {
    require(
        title != null && !title.strip().isEmpty() && title.equals(title.strip()),
        "invalid title: blank or untrimmed");
    require(
        title.codePointCount(0, title.length()) <= MAX_TITLE_CODE_POINTS,
        "invalid title: exceeds 48 code points");
    require(
        !DANGEROUS_PROTOCOL.matcher(title).find(),
        "invalid title: disallowed protocol prefix");
    int consecutiveMarks = 0;
    int totalMarks = 0;
    for (int i = 0; i < title.length(); ) {
      int cp = title.codePointAt(i);
      i += Character.charCount(cp);
      require(!isDisallowedTitleCodePoint(cp), "invalid title: disallowed character");
      if (isCombiningMark(cp)) {
        consecutiveMarks++;
        totalMarks++;
        require(
            consecutiveMarks <= MAX_CONSECUTIVE_COMBINING_MARKS
                && totalMarks <= MAX_TOTAL_COMBINING_MARKS,
            "invalid title: excessive combining marks");
      } else {
        consecutiveMarks = 0;
      }
    }
  }

  private static boolean isDisallowedTitleCodePoint(int cp) {
    if (cp == '<' || cp == '>' || cp == '"' || cp == '\'' || cp == '&'
        || cp == 0x2028 || cp == 0x2029 || cp == 0xFFFD
        || cp == 0x3164 || cp == 0x2800 || cp == 0xFFA0
        || cp == 0x115F || cp == 0x1160 || cp == 0x180E
        || Character.isISOControl(cp)) {
      return true;
    }
    int type = Character.getType(cp);
    return type == Character.FORMAT
        || type == Character.SURROGATE
        || type == Character.PRIVATE_USE
        || type == Character.UNASSIGNED
        || type == Character.LINE_SEPARATOR
        || type == Character.PARAGRAPH_SEPARATOR
        || (type == Character.SPACE_SEPARATOR && cp != ' ');
  }

  private static boolean isCombiningMark(int cp) {
    int type = Character.getType(cp);
    return type == Character.NON_SPACING_MARK
        || type == Character.COMBINING_SPACING_MARK
        || type == Character.ENCLOSING_MARK;
  }

  public String canonical() {
    var out = new ArrayList<Object>();
    for (var s : stages) {
      var skills = s.skills().stream().map(p -> List.of(p.id(), p.rank())).toList();
      out.add(List.of(s.level(), skills, s.items(), s.imprints(), s.sets()));
    }
    return AdminSupport.json(List.of(1, role, title, out));
  }
}
