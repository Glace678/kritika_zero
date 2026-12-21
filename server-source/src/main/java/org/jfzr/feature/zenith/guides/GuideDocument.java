// 【模块职责】在系统边界把简短攻略 JSON 解析成有类型、不可变的三阶段数据。
// 【上下游】只接本机 SQLite JSON 解析器；同一个规范序列用于收藏、导入和导出。
// 【不变量】不接收 SQL、网址、账号或操作码；数量、类型、ID、文字、阶段层级仅在边界解析一次。
// 【修改指南】拓展字段请更改版本；不要静默忽略未知属性或拿字符串伪装数值。
package org.jfzr.feature.zenith.guides;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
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
    var v = shape(db, source, 4);
    require(v.get(0).integer() == 1, "unrecognized guide version");
    String role = v.get(1).id(), title = v.get(2).text("text");
    require(
        !title.isBlank()
            && title.codePointCount(0, title.length()) <= 48
            && title
                .codePoints()
                .noneMatch(
                    ch -> Character.isISOControl(ch) || Character.getType(ch) == Character.FORMAT),
        "invalid title");
    var items = shape(db, v.get(3).text("array"), 3);
    List<Step> stages = new ArrayList<>();
    for (var i : items) {
      stages.add(step(db, i));
    }
    return new GuideDocument(role, title, List.copyOf(stages));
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
