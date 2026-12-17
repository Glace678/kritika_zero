// 【模块职责】识别只有一件确定奖励的分级礼包；每个等级段闭区间、唯一有序且必须连续。
// 【上游入口与下游输出】由 ConsumableUseDao 在写事务内传入原始规则与角色等级；仅返回计划，不自行发奖。
// 【线程模型与不变量】只读不可变值树；拒绝等级重叠、空洞、重复字段、材料门槛、时限和额外修饰。
// 【安全修改指南（供人类与轻量 AI 阅读）】先跑分级礼包原表对照；新规则须独立核对库存、时限与满包回滚。
package org.jfzr.data.dao;

import java.util.List;
import java.util.regex.Pattern;
import org.jfzr.data.dao.QuestRulesDao.Value;

/** 只处理确定性分档，不推测有时限、职业条件或带概率的配置。 */
final class LevelPackage {
  private static final String ROOT = "Apple::Sdb::ItemPackageInfo";
  private static final Pattern BAND = Pattern.compile("\\(([1-9][0-9]{0,8}), *([1-9][0-9]{0,8})\\)");

  record Plan(boolean recognized, String item) {
    static Plan unknown() {
      return new Plan(false, "");
    }
  }

  static Plan resolve(Value rule, String packageId, int level) {
    if (!node(rule, ROOT, "Id", "ItemPackageType", "PackageLists")
        || !scalar(rule, "Id", "wstring", packageId)
        || !scalar(rule, "ItemPackageType", "wstring", "NORMAL")
        || !sequence(rule.child("PackageLists"))) {
      return Plan.unknown();
    }

    String reward = "";
    int previous = 0;
    for (Value branch : rule.child("PackageLists").children()) {
      String item = singleReward(branch);
      Value interval = branch.child("LevelRange");
      var match = BAND.matcher(interval.text());
      if (item.isBlank() || item.equals(packageId)
          || !interval.type().equals("int2") || !interval.children().isEmpty() || !match.matches()) {
        return Plan.unknown();
      }
      int first = Integer.parseInt(match.group(1));
      int last = Integer.parseInt(match.group(2));
      if (last < first || (previous != 0 && previous + 1 != first)) {
        return Plan.unknown();
      }
      if (level >= first && level <= last) {
        reward = item;
      }
      previous = last;
    }
    return new Plan(true, reward);
  }

  private static String singleReward(Value branch) {
    if (!node(branch, ROOT + "::PackageInfo", "RequireItemIds", "LevelRange", "ContainedItems")
        || !emptyList(branch.child("RequireItemIds"))) {
      return "";
    }
    Value options = branch.child("ContainedItems");
    if (!sequence(options) || options.children().size() != 1) {
      return "";
    }
    Value option = options.children().getFirst();
    if (!node(option, ROOT + "::ContainedItemsInfo", "InfoType", "Probability", "ItemIdForClass", "ItemList")
        || !scalar(option, "InfoType", "wstring", "DEFAULT")
        || !scalar(option, "Probability", "double", "1") || !emptyList(option.child("ItemIdForClass"))) {
      return "";
    }
    Value contents = option.child("ItemList");
    if (!sequence(contents) || contents.children().size() != 1) {
      return "";
    }
    Value entry = contents.children().getFirst();
    String id = entry.value("Id");
    if (!node(entry, ROOT + "::ItemListInfo", "Id", "Count") || !scalar(entry, "Count", "int", "1")
        || !id.strip().equals(id) || !scalar(entry, "Id", "wstring", id)) {
      return "";
    }
    return id;
  }

  private static boolean node(Value value, String type, String... fields) {
    return value.name().equals("item") && value.type().equals(type) && value.text().isEmpty()
        && value.children().stream().map(Value::name).toList().equals(List.of(fields));
  }

  private static boolean scalar(Value parent, String key, String type, String expected) {
    Value field = parent.child(key);
    return field.type().equals(type) && field.children().isEmpty() && field.text().equals(expected);
  }

  private static boolean sequence(Value list) {
    return list.type().equals("array") && list.text().isEmpty() && !list.children().isEmpty();
  }

  private static boolean emptyList(Value list) {
    return list.type().equals("array") && list.text().isEmpty() && list.children().isEmpty();
  }
}
