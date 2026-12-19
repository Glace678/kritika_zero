// 【模块职责】读取 DBList 声明的原版强化任务品级顺序，不用售价等级近似。
// 【上游入口与下游输出】普通强化的 Quest 附加计数使用不可变的品级次序。
// 【线程模型与不变量】仅读本地小型 XML；缺失或格式异常不影响普通强化，也不解锁任务。
// 【安全修改指南】不要用推测的枚举或含重复的品级列表替代原始资源。
package org.jfzr.game;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;

final class QuestGradeOrder {
  private static final Map<GameContext, List<String>> CACHE = new WeakHashMap<>();

  private QuestGradeOrder() {}

  static synchronized List<String> forContext(GameContext context) {
    return CACHE.computeIfAbsent(context, game -> read(Path.of(game.config().effectiveResourceRoot())));
  }

  private static List<String> read(Path resourceRoot) {
    try {
      var root = resourceRoot.resolve("Common/Database").toRealPath();
      var manifest = QuestRulesDao.document(root.resolve("DBList.xml")).getElementsByTagName("ItemGradeInfoPath");
      if (manifest.getLength() != 1
          || !"/Database/Item/ItemGrade.xml".equals(((Element) manifest.item(0)).getAttribute("value"))) {
        return List.of();
      }
      var gradeFile = root.resolve("Item/ItemGrade.xml").toRealPath();
      if (!gradeFile.startsWith(root) || Files.size(gradeFile) > 65536) {
        return List.of();
      }
      var xml = QuestRulesDao.read(QuestRulesDao.document(gradeFile).getDocumentElement());
      return order(xml.child("ItemInfosByGrade"));
    } catch (Exception unverified) {
      return List.of();
    }
  }

  private static List<String> order(QuestRulesDao.Value values) {
    if (!"array".equals(values.type()) || values.children().size() < 2 || values.children().size() > 64) {
      return List.of();
    }
    var order = new LinkedHashSet<String>();
    for (var row : values.children()) {
      var grade = row.child("Id");
      if (!"item".equals(row.name()) || !"Apple::Sdb::ItemGrade".equals(row.type())
          || !"wstring".equals(grade.type()) || !grade.text().matches("[A-Z][A-Z0-9_]{0,23}")
          || !order.add(grade.text())) {
        return List.of();
      }
    }
    return List.copyOf(order);
  }
}
