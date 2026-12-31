// 【模块职责】逐条核对职业可用性、技能前置／等级、装备槽、刻印归属和套装有效件数。
// 【上下游】只看已解析攻略和原始注册表的只读投影；不给玩家穿装、花钱或学习技能。
// 【不变量】每个引用要有唯一原定义；同名多义、未知等级或与角色不合的引用拒绝进入收藏。
// 【修改指南】前置按原技能等级和先后顺序；已穿装备按不同部位，不能用同一部位重复凑套。
package org.jfzr.feature.zenith.guides;

import static org.jfzr.feature.zenith.guides.GuideDocument.require;

import java.sql.*;
import java.util.*;
import org.jfzr.admin.AdminSupport;

final class NativeGuideVerifier {
  private record WornItem(String id, int minLevel, int maxLevel) {}

  private final Connection db;
  private final String role;
  private final Map<String, Integer> learned = new HashMap<>();
  private final Map<String, WornItem> equipped = new HashMap<>();

  NativeGuideVerifier(Connection db, String role) {
    this.db = db;
    this.role = role;
  }

  void verify(List<GuideDocument.Step> stages) throws SQLException {
    int previous = 0;
    for (var s : stages) {
      require(s.level() > previous && s.level() <= 150, "stage levels must increase");
      require(
          !s.skills().isEmpty()
              || !s.items().isEmpty()
              || !s.imprints().isEmpty()
              || !s.sets().isEmpty(),
          "empty guide stage");
      for (var p : s.skills()) {
        skill(p, s.level());
      }
      Set<String> slots = new HashSet<>();
      for (String item : s.items()) {
        equip(item, s.level(), slots);
      }
      for (String m : s.imprints()) {
        imprint(m);
      }
      for (String name : s.sets()) {
        verifySet(name, s.level());
      }
      previous = s.level();
    }
  }

  private Map<String, Object> unique(String q, String id) throws SQLException {
    var r = AdminSupport.rows(db, q, id);
    require(r.size() == 1, "unknown or ambiguous original definition: " + id);
    return r.get(0);
  }

  private static int n(Map<String, Object> row, String k) {
    require(row.get(k) instanceof Number, "missing original numeric field: " + k);
    return ((Number) row.get(k)).intValue();
  }

  private long count(String q, Object... args) throws SQLException {
    return AdminSupport.scalar(db, q, args);
  }

  private void skill(GuideDocument.Skill p, int level) throws SQLException {
    var r = unique("SELECT src,min_level,max_rank,learn_interval FROM skill WHERE id=?", p.id());
    var src = r.get("src");
    require(
        count("SELECT count(*) FROM usable WHERE id=? AND src=? AND class_id=?", p.id(), src, role)
            > 0,
        "skill not registered for selected class: " + p.id());
    int rank = p.rank();
    require(
        rank > learned.getOrDefault(p.id(), 0) && rank <= n(r, "max_rank"), "invalid skill rank");
    int minimum = n(r, "min_level");
    if (rank > 1) {
      minimum += (rank - 1) * n(r, "learn_interval");
    }
    require(level >= minimum, "skill rank exceeds stage level");
    for (var prior :
        AdminSupport.rows(
            db, "SELECT prior,rank FROM prerequisite WHERE id=? AND src=?", p.id(), src)) {
      require(
          learned.getOrDefault(prior.get("prior"), 0) >= n(prior, "rank"),
          "required earlier skill rank is absent");
    }
    learned.put(p.id(), rank);
  }

  private void equip(String id, int level, Set<String> slots) throws SQLException {
    var i = unique("SELECT part,category,min_level,max_level FROM item WHERE id=?", id);
    String part = (String) i.get("part");
    require(
        part != null && slots.add(part), "not equipped or repeated stage equipment slot: " + id);
    int minLevel = n(i, "min_level");
    int maxLevel = n(i, "max_level");
    require(
        minLevel <= level && level <= maxLevel,
        "equipped item level is not available");
    require(
        count(
                "SELECT count(*) FROM class_link WHERE class_id=? AND kind='category' AND target=?",
                role,
                i.get("category"))
            > 0,
        "equipment category not registered for class");
    equipped.put(part, new WornItem(id, minLevel, maxLevel));
  }

  private void imprint(String id) throws SQLException {
    var m = unique("SELECT target_class,target_skill FROM imprint WHERE id=?", id);
    require(role.equals(m.get("target_class")), "imprint belongs to different class");
    require(
        learned.containsKey(m.get("target_skill")),
        "imprint lacks an established target skill in this route");
  }

  private void verifySet(String name, int stageLevel) throws SQLException {
    var s = unique("SELECT src FROM native_set WHERE id=?", name);
    var src = s.get("src");
    long pieces = 0;
    for (WornItem worn : equipped.values()) {
      if (worn.minLevel() > stageLevel || stageLevel > worn.maxLevel()) {
        continue;
      }
      if (count(
              "SELECT count(*) FROM set_member WHERE set_id=? AND src=? AND item_id=?",
              name,
              src,
              worn.id())
          > 0) {
        pieces++;
      }
    }
    require(
        count(
                "SELECT count(*) FROM set_threshold WHERE set_id=? AND src=? AND pieces>0 AND"
                    + " pieces<=?",
                name,
                src,
                pieces)
            > 0,
        "no original set threshold reached by distinct worn parts");
  }
}
