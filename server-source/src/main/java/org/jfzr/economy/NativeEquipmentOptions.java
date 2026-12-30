// 【职责】读取原表的装备鉴定项与费用；只在权重与等级规则已知时选取普通选项。
// 【上下游】交易服务传入装备类别、等级与服务端种子；此类不持有角色库、不扣货币。
// 【不变量】相同原表与种子的抽样顺序、概率、费用完全不变。
// 【修改指南】新增特殊鉴定类别须有其原表和正常用例，不能回退为通用池。
package org.jfzr.economy;

import static org.jfzr.economy.SdbEconomyXml.*;
import java.nio.file.Path;
import java.util.*;
import org.w3c.dom.Element;

final class NativeEquipmentOptions {
  private record Stat(String id, double lo, double hi, double weight) {}

  private record Pool(Range level, Range slots, List<Stat> stats, boolean extraTypes) {}

  record Cost(Range level, int gold, Map<String, Integer> mats) {}

  private final Map<String, List<Pool>> pools = new HashMap<>();
  private final Map<String, List<Cost>> costs = new HashMap<>();

  NativeEquipmentOptions(Path root) throws Exception {
    loadOptionPools(root);
    loadIdentifyCosts(root);
  }

  Map<String, Double> roll(String part, String grade, int level, boolean good, long seed) {
    return rollWithLocks(part, grade, level, good, seed, Set.of());
  }

  Map<String, Double> rollWithLocks(
      String part, String grade, int level, boolean good, long seed, Set<String> lockedKeys) {
    String kind = good ? "GoodOptionDetails" : "OptionDetails";
    var entries = pools.getOrDefault(part + "|" + grade + "|" + kind, List.of());
    var pool = unique(entries.stream().filter(candidate -> candidate.level.has(level)).toList());
    if (lockedKeys == null || lockedKeys.isEmpty()) {
      return roll(pool, seed);
    }
    return rollUnlocked(pool, seed, lockedKeys);
  }

  Cost price(String grade, int level) {
    var entries = costs.getOrDefault(grade, List.of());
    return unique(entries.stream().filter(candidate -> candidate.level.has(level)).toList());
  }

  private void loadOptionPools(Path root) throws Exception {
    for (var element : kids(only(read(root, "IdentifyOptionList.xml")), "item")) {
      for (var part : kids(only(read(root, file(element))), "item")) {
        addOptionFamilies(part);
      }
    }
  }

  private void addOptionFamilies(Element part) {
    for (String kind : List.of("OptionDetails", "GoodOptionDetails")) {
      String key = value(part, "EquipPart") + "|" + value(part, "Grade") + "|" + kind;
      // Specialized equipment/categories must never accidentally select the generic pool.
      if (!value(part, "EquipCategory").isBlank() || !value(part, "Id").isBlank()) {
        continue;
      }

      for (var detail : kids(child(part, kind), "item")) {
        addOptionPool(key, detail);
      }
    }
  }

  private void addOptionPool(String key, Element detail) {
    var stats = new ArrayList<Stat>();
    boolean special = false;
    var keys = new HashSet<String>();
    for (var currentElement : kids(child(detail, "Statuses"), "item")) {
      if (!"ADD".equals(value(currentElement, "IncreaseType"))) {
        special = true;
        continue;
      }
      String id = value(currentElement, "Id");
      if (id.isBlank() || !keys.add(id)) {
        special = true;
        continue;
      }
      var pair = pair(value(currentElement, "ValueRange"));
      double weight = Double.parseDouble(value(currentElement, "Probability"));
      if (weight > 0 && Double.isFinite(weight)) {
        stats.add(new Stat(id, pair[0], pair[1], weight));
      } else if (weight != 0) {
        throw new IllegalArgumentException("Invalid option weight");
      }
    }
    for (String field : List.of("EventOptionCountRange", "MasteryStatusCountRange")) {
      String currentValue = value(detail, field);
      if (!currentValue.isBlank() && ints(currentValue).hi() > 0) {
        special = true;
      }
    }
    pools
        .computeIfAbsent(key, text -> new ArrayList<>())
        .add(
            new Pool(
                ints(value(detail, "LevelRange")),
                ints(value(detail, "StatusCountRange")),
                List.copyOf(stats),
                special));
  }

  private void loadIdentifyCosts(Path root) throws Exception {
    var identify = child(only(read(root, "Item/IdentifyUnsealCostInfo.xml")), "IdentifyCost");
    for (var fee : kids(identify, "item")) {
      if (!"IDENTIFY".equals(value(fee, "CostType"))) {
        continue;
      }

      var mats = new LinkedHashMap<String, Integer>();
      for (var material : kids(child(fee, "Materials"), "item")) {
        mats.merge(value(material, "key"), positive(value(material, "value")), Math::addExact);
      }

      int gold = Integer.parseInt(value(fee, "Gold"));
      if (gold < 0) {
        throw new IllegalArgumentException("Negative cost");
      }

      costs
          .computeIfAbsent(value(fee, "Grade"), inputText -> new ArrayList<>())
          .add(new Cost(ints(value(fee, "LevelRange")), gold, Map.copyOf(mats)));
    }
  }

  /**
   * Only the server selects the seed. Stable list order and SplittableRandom make a saved seed
   * reproducible.
   */
  private static Map<String, Double> roll(Pool inputPool, long seed) {
    if (inputPool.extraTypes || inputPool.slots.hi() > inputPool.stats.size()) {
      throw new IllegalArgumentException("Unverified non-status option family");
    }
    var rng = new SplittableRandom(seed);
    int slots = rng.nextInt(inputPool.slots.lo(), inputPool.slots.hi() + 1);
    return drawStats(new ArrayList<>(inputPool.stats), slots, rng);
  }

  private static Map<String, Double> rollUnlocked(
      Pool inputPool, long seed, Set<String> lockedKeys) {
    if (inputPool.extraTypes || inputPool.slots.hi() > inputPool.stats.size()) {
      throw new IllegalArgumentException("Unverified non-status option family");
    }
    if (lockedKeys.size() >= inputPool.slots.hi()) {
      throw new IllegalArgumentException("Cannot lock all option slots");
    }
    var rng = new SplittableRandom(seed);
    int minSlots = Math.max(inputPool.slots.lo(), lockedKeys.size() + 1);
    int slots = rng.nextInt(minSlots, inputPool.slots.hi() + 1);
    int needed = slots - lockedKeys.size();
    var remaining = new ArrayList<Stat>();
    for (var stat : inputPool.stats) {
      if (!lockedKeys.contains(stat.id)) {
        remaining.add(stat);
      }
    }
    if (needed > remaining.size()) {
      throw new IllegalArgumentException("Insufficient unlocked options in pool");
    }
    return drawStats(remaining, needed, rng);
  }

  private static Map<String, Double> drawStats(
      List<Stat> remaining, int count, SplittableRandom rng) {
    var roll = new LinkedHashMap<String, Double>();
    for (int slot = 0; slot < count; slot++) {
      var currentStat = remaining.remove(pickWeighted(remaining, rng));
      double value =
          currentStat.lo == currentStat.hi
              ? currentStat.lo
              : rng.nextDouble(currentStat.lo, currentStat.hi);
      roll.put(currentStat.id, value);
    }
    return Collections.unmodifiableMap(roll);
  }

  private static int pickWeighted(List<Stat> remaining, SplittableRandom rng) {
    double total = 0;
    for (var stat : remaining) {
      total += stat.weight;
    }
    double draw = rng.nextDouble(total);
    for (int index = 0; index < remaining.size(); index++) {
      draw -= remaining.get(index).weight;
      if (draw < 0) {
        return index;
      }
    }
    return remaining.size() - 1;
  }

  private static <T> T unique(List<T> values) {
    if (values.size() != 1) {
      throw new IllegalArgumentException("Absent or ambiguous option rule");
    }
    return values.get(0);
  }

}
