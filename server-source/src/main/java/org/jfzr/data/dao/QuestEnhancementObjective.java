// 【模块职责】仅解释已核实的强化教学目标；记录事务内成功强化事实。
// 【上游入口与下游输出】普通强化服务在金币材料扣除并写装备之后调用；输出本次变化的任务。
// 【线程模型与不变量】只使用调用方的 SQLite 写事务及当时的角色和装备，不读客户端级别。
// 【安全修改指南】必须核对原版 XML 品级和强化目标；不从历史装备状态、穿戴或交易推导完成。

package org.jfzr.data.dao;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class QuestEnhancementObjective {
  private static final String KIND = "ENHANCE";
  static final String TARGET = "authored_item_grade";

  record Spec(String minimum, String maximum, int level) {}

  private QuestEnhancementObjective() {}

  static Spec read(QuestRulesDao.Rule rule) {
    var field = rule.complete().child("EnhanceItems");
    if (!"LEARNING".equals(rule.category()) || !field.text().isBlank() || field.children().size() != 1) {
      return null;
    }
    var row = field.children().getFirst();
    if (!"item".equals(row.name()) || !"Apple::Condition::EnhanceItemInfo".equals(row.type())
        || row.children().size() != 4 || !scalar(row.child("ItemId"), "wstring")
        || !scalar(row.child("MinGradeId"), "wstring") || !scalar(row.child("MaxGradeId"), "wstring")
        || !scalar(row.child("EnhanceLevel"), "uint32") || !"ALL".equals(row.value("ItemId"))) {
      return null;
    }
    String minimum = row.value("MinGradeId"), maximum = row.value("MaxGradeId"), level = row.value("EnhanceLevel");
    if (!minimum.matches("[A-Z][A-Z0-9_]{0,23}") || !maximum.matches("[A-Z][A-Z0-9_]{0,23}")
        || !level.matches("[1-9][0-9]?") || Integer.parseInt(level) > 15) {
      return null;
    }
    return new Spec(minimum, maximum, Integer.parseInt(level));
  }

  private static boolean scalar(QuestRulesDao.Value field, String type) {
    return field.type().equals(type) && field.children().isEmpty();
  }

  static Set<String> record(Connection db, long owner, long instance, int previous, int current,
      List<String> grades) throws Exception {
    if (grades.isEmpty() || current != previous + 1) {
      return Set.of();
    }
    int grade = grade(db, owner, instance, current, grades);
    if (grade < 0) {
      return Set.of();
    }
    var changes = new HashSet<String>();
    for (String quest : accepted(db, owner)) {
      var rule = QuestRulesDao.find(db, quest);
      Spec spec = read(rule);
      if (matches(spec, grades, grade, current) && recordCounter(db, owner, quest)) {
        if (QuestRuntimeDao.refresh(db, owner, rule)) {
          changes.add(quest);
        }
      }
    }
    return Set.copyOf(changes);
  }

  private static boolean matches(Spec spec, List<String> grades, int grade, int current) {
    if (spec == null || current != spec.level()) {
      return false;
    }
    int min = grades.indexOf(spec.minimum()), max = grades.indexOf(spec.maximum());
    return min >= 0 && grade >= min && grade <= max;
  }

  private static int grade(Connection db, long owner, long instance, int level, List<String> grades)
      throws Exception {
    String sql = """
        SELECT i.Grade FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id
        WHERE v.id=? AND v.character_id=? AND v.enhance_level=? AND v.stack_count=1
        """;
    try (var find = db.prepareStatement(sql)) {
      find.setLong(1, instance);
      find.setLong(2, owner);
      find.setInt(3, level);
      try (var rows = find.executeQuery()) {
        if (!rows.next()) {
          return -1;
        }
        String grade = rows.getString(1);
        return grade == null || rows.next() ? -1 : grades.indexOf(grade);
      }
    }
  }

  private static List<String> accepted(Connection db, long owner) throws Exception {
    String sql = """
        SELECT q.quest_id FROM character_quest q JOIN quest_rule_definition r ON r.quest_id=q.quest_id
        WHERE q.character_id=? AND q.state='ACCEPTED' AND r.category='LEARNING'
          AND instr(r.definition_xml,'<EnhanceItems')>0
        ORDER BY q.quest_id
        """;
    var result = new ArrayList<String>();
    try (var find = db.prepareStatement(sql)) {
      find.setLong(1, owner);
      try (var rows = find.executeQuery()) {
        while (rows.next()) {
          result.add(rows.getString(1));
        }
      }
    }
    return result;
  }

  static boolean recorded(Connection db, long owner, QuestRulesDao.Rule rule) throws Exception {
    if (read(rule) == null) {
      return false;
    }
    String sql = """
        SELECT 1 FROM character_quest_counter WHERE character_id=? AND quest_id=?
          AND kind=? AND target=? AND required_count=1 AND remaining_count=0
        """;
    try (var find = db.prepareStatement(sql)) {
      find.setLong(1, owner);
      find.setString(2, rule.id());
      find.setString(3, KIND);
      find.setString(4, TARGET);
      try (var rows = find.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean recordCounter(Connection db, long owner, String quest) throws Exception {
    String sql = """
        INSERT INTO character_quest_counter(character_id,quest_id,kind,target,required_count,remaining_count)
        VALUES(?,?,?,?,1,0)
        ON CONFLICT(character_id,quest_id,kind,target) DO UPDATE SET remaining_count=0
        WHERE character_quest_counter.required_count=1 AND character_quest_counter.remaining_count=1
        """;
    try (var write = db.prepareStatement(sql)) {
      write.setLong(1, owner);
      write.setString(2, quest);
      write.setString(3, KIND);
      write.setString(4, TARGET);
      return write.executeUpdate() == 1;
    }
  }
}
