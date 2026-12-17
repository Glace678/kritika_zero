// 【模块职责】交叉核对纹章名录、分组与效果表，得到账户级组合的准确归属和属性。
// 【上游入口与下游输出】CollectionPassiveService 加载目录；CrestRegistration 使用成员集合，而非背包物品名。
// 【线程模型与不变量】配置按资源根缓存。全表先验证再公布；命名冲突、半个组合或缺失效果均不计奖。
// 【安全修改指南（供人类与轻量 AI 阅读）】原表组名可能有拼写差异，不自动更名；新增形态须补不一致反例。
package org.jfzr.feature;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.feature.CollectionPassiveService.Category;
import org.jfzr.feature.CollectionPassiveService.Entry;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

final class CrestCatalogue {
  private CrestCatalogue() {}

  private static void check(boolean valid) {
    if (!valid) {
      throw new IllegalArgumentException("Invalid crest collection definition");
    }
  }

  private static List<Element> children(Element parent, String tag) {
    List<Element> found = new ArrayList<>();
    for (var child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (child instanceof Element item && item.getTagName().equals(tag)) {
        found.add(item);
      }
    }
    return found;
  }

  private static List<Element> items(Element container) {
    for (var child = container.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (child instanceof Element record) {
        check(record.getTagName().equals("item"));
      }
    }
    return children(container, "item");
  }

  private static Element field(Element row, String key) {
    var found = children(row, key);
    check(found.size() == 1);
    return found.getFirst();
  }

  private static String value(Element item) {
    String value = item.getAttribute("value");
    check(!value.isBlank() && value.equals(value.strip()) && value.length() <= 256);
    return value;
  }

  private static Set<String> members(Element item, Set<String> known) {
    Set<String> ids = new LinkedHashSet<>();
    for (Element id : items(field(item, "Crests"))) {
      String key = value(id);
      check(known.contains(key) && ids.add(key));
    }
    check(!ids.isEmpty());
    return Set.copyOf(ids);
  }

  private static Set<String> catalogue(Element record) {
    Set<String> known = new LinkedHashSet<>();
    for (Element row : items(field(record, "Crests"))) {
      check(known.add(value(field(row, "key"))));
      field(row, "value");
    }
    check(!known.isEmpty());
    return known;
  }

  private static Map<String, Double> reward(Element effect) {
    Map<String, Double> bonuses = new LinkedHashMap<>();
    for (Element row : items(field(effect, "Status"))) {
      String key = value(field(row, "key"));
      double delta = Double.parseDouble(value(field(row, "value")));
      check(Double.isFinite(delta) && bonuses.putIfAbsent(key, delta) == null);
    }
    check(!bonuses.isEmpty());
    return Map.copyOf(bonuses);
  }

  private static Map<String, Set<String>> groups(Element record, Set<String> known) {
    Map<String, Set<String>> result = new LinkedHashMap<>();
    for (Element page : items(field(record, "CollectionGroups"))) {
      for (Element group : items(field(page, "Collections"))) {
        String id = value(field(group, "Id"));
        check(!known.contains(id));
        check(result.putIfAbsent(id, members(group, known)) == null);
      }
    }
    check(!result.isEmpty());
    return result;
  }

  static Map<String, Entry> parse(Document data) {
    Element record = field(data.getDocumentElement(), "CrestCollectionInfo");
    Set<String> known = catalogue(record);
    Map<String, Set<String>> groups = groups(record, known);
    Map<String, Entry> result = new LinkedHashMap<>();
    for (Element effect : items(field(record, "CollectionEffects"))) {
      String id = value(field(effect, "Id"));
      Set<String> ids = members(effect, known);
      check(ids.equals(groups.remove(id)));
      // A crest is a permanent registration; it is not an inventory item accepted by 0xE990.
      Entry entry = new Entry(Category.CREST, id, Set.of(), reward(effect), ids);
      result.put("CREST:" + id, entry);
    }
    check(groups.isEmpty());
    return Collections.unmodifiableMap(result);
  }
}
