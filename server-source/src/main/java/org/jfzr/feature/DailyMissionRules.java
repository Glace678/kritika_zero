// 【模块职责】解析日常任务规则、条件和奖励定义。
// 【上游入口与下游输出】DailyMissionService 读取资源目录，获取可识别规则及未支持计数。
// 【线程模型与不变量】加载产出静态规则；未知条件不得当作满足。
// 【安全修改指南（供人类与轻量 AI 阅读）】增加条件需有等价业务事件，复测有奖和拒绝样本。

package org.jfzr.feature;

import java.io.IOException;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.w3c.dom.Element;

/** Understands only explicit SDB conditions. An unknown requirement never becomes an empty one. */
public final class DailyMissionRules {
  public enum Event {
    STAGE_CLEAR,
    NPC_KILL,
    ATTEMPT_ENHANCE,
    INHERIT_ENHANCE,
    DISASSEMBLE,
    DAY_POINT,
    WEEK_POINT
  }

  public enum Period {
    ONCE,
    DAY,
    WEEK
  }

  public record Reward(int gold, long xp, int points, Map<String, Integer> items) {}

  public record AchievementBox(String id, int requiredPoints, Reward reward) {}

  public record Rule(
      String id,
      Period period,
      int minLevel,
      int maxLevel,
      int completeLevel,
      int completeMaxLevel,
      String prerequisite,
      Set<DayOfWeek> days,
      Event event,
      Map<String, Integer> targets,
      Reward reward) {}

  private final Map<String, Rule> rules;
  private final int unsupported;
  private final List<AchievementBox> dailyBoxes;
  private final List<AchievementBox> weeklyBoxes;
  private final int maxUserResetCount;

  private DailyMissionRules(
      Map<String, Rule> rules,
      int unsupported,
      List<AchievementBox> dailyBoxes,
      List<AchievementBox> weeklyBoxes,
      int maxUserResetCount) {
    this.rules = Collections.unmodifiableMap(new TreeMap<>(rules));
    this.unsupported = unsupported;
    this.dailyBoxes = List.copyOf(dailyBoxes);
    this.weeklyBoxes = List.copyOf(weeklyBoxes);
    this.maxUserResetCount = maxUserResetCount;
  }

  public static DailyMissionRules load(Path resource) throws IOException {
    var byId = new HashMap<String, Element>();
    for (String name : List.of("DailyTodo/DailyTodoInfo.xml", "DailyTodo/DailyTodoInfo_CN.xml")) {
      for (Element row : P4Sdb.elements(P4Sdb.load(resource, name))) {
        String id = P4Sdb.value(row, "Id");
        if (!id.isEmpty()) {
          byId.put(id, row);
        }
      }
    }
    var rules = new HashMap<String, Rule>();
    int unsupported = 0;
    for (var entry : byId.entrySet()) {
      try {
        var rule = read(entry.getKey(), entry.getValue());
        if (rule == null) {
          unsupported++;
        } else {
          rules.put(rule.id(), rule);
        }
      } catch (IllegalArgumentException invalidOrOnlineOnly) {
        unsupported++;
      }
    }
    Element support = P4Sdb.load(resource, "DailyTodo/DailyTodoSupportInfo.xml");
    var dailyBoxes = parseBoxes(support, "DailyRewards", "DailyReward");
    var weeklyBoxes = parseBoxes(support, "WeeklyRewards", "WeeklyReward");
    int maxReset = parseMaxReset(support);
    return new DailyMissionRules(rules, unsupported, dailyBoxes, weeklyBoxes, maxReset);
  }

  public Map<String, Rule> rules() {
    return rules;
  }

  public int unsupported() {
    return unsupported;
  }

  public List<AchievementBox> dailyBoxes() {
    return dailyBoxes;
  }

  public List<AchievementBox> weeklyBoxes() {
    return weeklyBoxes;
  }

  public int maxDailyBoxPoints() {
    return dailyBoxes.stream().mapToInt(AchievementBox::requiredPoints).max().orElse(0);
  }

  public int maxWeeklyBoxPoints() {
    return weeklyBoxes.stream().mapToInt(AchievementBox::requiredPoints).max().orElse(0);
  }

  public static Reward mergeRewards(List<AchievementBox> boxes) {
    int gold = 0;
    long xp = 0;
    var items = new TreeMap<String, Integer>();
    for (var box : boxes) {
      gold = Math.addExact(gold, box.reward().gold());
      xp = Math.addExact(xp, box.reward().xp());
      for (var entry : box.reward().items().entrySet()) {
        items.merge(entry.getKey(), entry.getValue(), Math::addExact);
      }
    }
    return new Reward(gold, xp, 0, Collections.unmodifiableMap(items));
  }

  public int maxUserResetCount() {
    return maxUserResetCount;
  }

  private static Rule parseCompleteCondition(
      String id,
      Period period,
      int min,
      String previous,
      Set<DayOfWeek> days,
      Reward reward,
      Element complete) {
    var conditions =
        P4Sdb.elements(complete).stream()
            .map(Element::getTagName)
            .collect(java.util.stream.Collectors.toSet());
    if (conditions.equals(Set.of("Level"))) {
      int[] range = P4Sdb.range(P4Sdb.value(complete, "Level"));
      return new Rule(
          P4Sdb.id(id),
          period,
          min,
          150,
          range[0],
          range[1],
          previous,
          days,
          null,
          Map.of(),
          reward);
    }
    if (conditions.equals(
            Set.of("DetailConditionCompleteType", "StageClearCount", "StageConditions"))
        && "OR".equals(P4Sdb.value(complete, "DetailConditionCompleteType"))) {
      return new Rule(
          P4Sdb.id(id),
          period,
          min,
          150,
          0,
          0,
          previous,
          days,
          Event.STAGE_CLEAR,
          stages(complete),
          reward);
    }
    if (conditions.equals(Set.of("InheritEnhanceCount"))
        || conditions.equals(Set.of("AttemptEnhanceCount"))) {
      String condition = conditions.iterator().next();
      Event event = condition.startsWith("Inherit") ? Event.INHERIT_ENHANCE : Event.ATTEMPT_ENHANCE;
      return new Rule(
          P4Sdb.id(id),
          period,
          min,
          150,
          0,
          0,
          previous,
          days,
          event,
          Map.of("*", count(P4Sdb.integer(complete, condition, 0))),
          reward);
    }
    if (conditions.equals(Set.of("DayPoint"))
        || conditions.equals(Set.of("WeekPoint"))
        || conditions.equals(Set.of("DailyTodoAchievementPoint"))) {
      String condition = conditions.iterator().next();
      Event event =
          "WeekPoint".equals(condition) || period == Period.WEEK
              ? Event.WEEK_POINT
              : Event.DAY_POINT;
      return new Rule(
          P4Sdb.id(id),
          period,
          min,
          150,
          0,
          0,
          previous,
          days,
          event,
          Map.of("*", count(P4Sdb.integer(complete, condition, 0))),
          reward);
    }
    return null;
  }

  private static Rule read(String id, Element row) {
    var accept = P4Sdb.child(row, "AcceptCondition");
    var exclude = P4Sdb.child(row, "ExcludeCondition");
    var complete = P4Sdb.child(row, "CompleteCondition");
    if (!"true".equalsIgnoreCase(P4Sdb.value(accept, "Enable"))
        || !"false".equalsIgnoreCase(P4Sdb.value(exclude, "Enable"))
        || P4Sdb.elements(accept).stream()
            .anyMatch(
                element ->
                    !Set.of("Enable", "Level", "DayOfWeeks", "CompletedDailyTodo")
                        .contains(element.getTagName()))
        || !P4Sdb.value(row, "SystemType").isEmpty()
        || "true".equalsIgnoreCase(P4Sdb.value(row, "IsAccount"))) {
      return null;
    }

    String type = P4Sdb.value(row, "MissionType");
    String reset = P4Sdb.value(row, "ResetType");
    if (!reset.isEmpty() && !"DAILY".equals(reset) && !"WEEKLY".equals(reset)) {
      return null;
    }

    Period period = resolvePeriod(type, reset);
    int min = P4Sdb.integer(accept, "Level", P4Sdb.integer(row, "ShowLevel", 1));
    var days =
        P4Sdb.values(accept, "DayOfWeeks").stream()
            .map(readKey -> DayOfWeek.valueOf(readKey.toUpperCase(Locale.ROOT)))
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    String previous = P4Sdb.value(accept, "CompletedDailyTodo");
    if (min < 1 || min > 150) {
      return null;
    }

    var reward = reward(P4Sdb.child(row, "CompleteReward"));
    if (complete == null) {
      return null;
    }

    return parseCompleteCondition(id, period, min, previous, days, reward, complete);
  }

  private static Map<String, Integer> stages(Element complete) {
    int required = count(P4Sdb.integer(complete, "StageClearCount", 0));
    var targets = new TreeMap<String, Integer>();
    for (Element entry : P4Sdb.elements(P4Sdb.child(complete, "StageConditions"))) {
      var condition = P4Sdb.child(entry, "value");
      if (P4Sdb.elements(condition).stream()
          .anyMatch(element -> !element.getTagName().equals("ClearCount"))) {
        throw new IllegalArgumentException("Unverified stage qualifier");
      }
      int visits = count(P4Sdb.integer(condition, "ClearCount", required));
      if (visits != required) {
        throw new IllegalArgumentException("Unverified combination of clear conditions");
      }

      if (targets.put(P4Sdb.id(P4Sdb.value(entry, "key")), visits) != null) {
        throw new IllegalArgumentException("Duplicate mission condition");
      }
    }
    if (targets.isEmpty()) {
      throw new IllegalArgumentException("Missing stage targets");
    }

    return Map.copyOf(targets);
  }

  private static int count(int value) {
    if (value < 1 || value > 10_000) {
      throw new IllegalArgumentException("Invalid mission count");
    }

    return value;
  }

  private static Reward reward(Element definition) {
    if (P4Sdb.elements(definition).stream()
        .anyMatch(
            element ->
                !Set.of("Gold", "BonusExp", "ItemsToGive", "DailyTodoAchievementPoint")
                    .contains(element.getTagName()))) {
      throw new IllegalArgumentException("Unverified reward");
    }
    int gold = P4Sdb.integer(definition, "Gold", 0);
    String xpValue = P4Sdb.value(definition, "BonusExp");
    long xp = xpValue.isEmpty() ? 0 : Long.parseLong(xpValue);
    int points = P4Sdb.integer(definition, "DailyTodoAchievementPoint", 0);
    if (gold < 0 || xp < 0 || points < 0 || points > 100) {
      throw new IllegalArgumentException("Invalid mission reward");
    }

    var items = new TreeMap<String, Integer>();
    for (Element entry : P4Sdb.elements(P4Sdb.child(definition, "ItemsToGive"))) {
      items.merge(
          P4Sdb.id(P4Sdb.value(entry, "key")),
          count(P4Sdb.integer(entry, "value", 0)),
          Math::addExact);
    }
    if (gold == 0 && xp == 0 && items.isEmpty() && points == 0) {
      throw new IllegalArgumentException("Missing mission reward");
    }

    return new Reward(gold, xp, points, Collections.unmodifiableMap(items));
  }

  private static Period resolvePeriod(String type, String reset) {
    if ("ONCE".equals(type) && reset.isEmpty()) {
      return Period.ONCE;
    }
    if ("WEEKLY".equals(reset) && ("GROUP".equals(type) || "REPEAT".equals(type) || "WEEKLY".equals(type))) {
      return Period.WEEK;
    }
    if ("WEEKLY".equals(type) && reset.isEmpty()) {
      return Period.WEEK;
    }
    if ("GROUP".equals(type) || "REPEAT".equals(type)) {
      return Period.DAY;
    }
    throw new IllegalArgumentException("Unrecognized mission period");
  }

  private static List<AchievementBox> parseBoxes(Element support, String groupTag, String itemTag) {
    if (support == null) {
      return List.of();
    }
    var boxes = new ArrayList<AchievementBox>();
    var seen = new java.util.HashSet<String>();
    var container = P4Sdb.child(support, groupTag);
    List<Element> entries = container != null ? P4Sdb.elements(container) : P4Sdb.elements(support);
    for (Element entry : entries) {
      if (container == null && !itemTag.equals(entry.getTagName())) {
        continue;
      }
      var box = readBox(entry);
      if (box != null && seen.add(box.id())) {
        boxes.add(box);
      }
    }
    boxes.sort(Comparator.comparingInt(AchievementBox::requiredPoints).thenComparing(AchievementBox::id));
    return List.copyOf(boxes);
  }

  private static AchievementBox readBox(Element entry) {
    try {
      String id = P4Sdb.id(P4Sdb.value(entry, "Id"));
      int required = boxThreshold(entry);
      Element rewardNode = P4Sdb.child(entry, "CompleteReward");
      if (rewardNode == null) {
        rewardNode = P4Sdb.child(entry, "Reward");
      }
      if (rewardNode == null) {
        return null;
      }
      Reward reward = reward(rewardNode);
      if (reward.points() != 0) {
        return null;
      }
      return new AchievementBox(id, required, reward);
    } catch (IllegalArgumentException ignored) {
      return null;
    }
  }

  private static int boxThreshold(Element entry) {
    for (String tag : List.of("RequiredPoint", "Point", "WeekPoint", "DayPoint")) {
      int value = P4Sdb.integer(entry, tag, 0);
      if (value > 0) {
        return count(value);
      }
    }
    throw new IllegalArgumentException("Missing box threshold");
  }

  private static int parseMaxReset(Element support) {
    if (support == null) {
      return 0;
    }
    int limit = P4Sdb.integer(support, "MaxUserResetCount", 0);
    return (limit >= 0 && limit <= 10) ? limit : 0;
  }
}
