// 【职责】读取原表的装备鉴定项与费用；只在权重与等级规则已知时选取普通选项。
// 【上下游】交易服务传入装备类别、等级与服务端种子；此类不持有角色库、不扣货币。
// 【不变量】相同原表与种子的抽样顺序、概率、费用完全不变。
// 【修改指南】新增特殊鉴定类别须有其原表和正常用例，不能回退为通用池。
package org.jfzr.economy;

import static org.jfzr.economy.SdbEconomyXml.*;
import java.nio.file.Path;
import java.util.*;
import org.w3c.dom.Element;

public final class NativeEquipmentOptions {
  public record RolledOption(String id, String increaseType, double value) {}

  private record Stat(String id, String increaseType, double lo, double hi, double weight) {}

  private record Pool(Range level, Range slots, List<Stat> stats) {}

  record Cost(Range level, int gold, Map<String, Integer> mats) {}

  private final Map<String, List<Pool>> genericPools = new HashMap<>();
  private final Map<String, List<Pool>> categoryPools = new HashMap<>();
  private final Map<String, List<Pool>> specificPools = new HashMap<>();
  private final Map<String, List<Cost>> costs = new HashMap<>();
  private final Set<Path> optionSourceFiles = new LinkedHashSet<>();

  private NativeEquipmentOptions() {}

  NativeEquipmentOptions(Path root) throws Exception {
    loadOptionPools(root);
    loadIdentifyCosts(root);
  }

  public static NativeEquipmentOptions loadOptionPoolsOnly(Path root) throws Exception {
    var options = new NativeEquipmentOptions();
    options.loadOptionPools(root);
    return options;
  }

  public List<Path> optionSourceFiles() {
    return List.copyOf(optionSourceFiles);
  }

  public List<RolledOption> roll(
      String part,
      String grade,
      int level,
      String equipCategory,
      String specificTableId,
      boolean good,
      long seed) {
    return rollWithLocks(part, grade, level, equipCategory, specificTableId, good, seed, Set.of());
  }

  List<RolledOption> rollWithLocks(
      String part,
      String grade,
      int level,
      String equipCategory,
      String specificTableId,
      boolean good,
      long seed,
      Set<String> lockedKeys) {
    String kind = good ? "GoodOptionDetails" : "OptionDetails";
    Pool pool = selectPool(part, grade, level, equipCategory, specificTableId, kind);
    if (lockedKeys == null || lockedKeys.isEmpty()) {
      return roll(pool, seed);
    }
    return rollUnlocked(pool, seed, lockedKeys);
  }

  private Pool selectPool(
      String part,
      String grade,
      int level,
      String equipCategory,
      String specificTableId,
      String kind) {
    if (specificTableId != null && !specificTableId.isBlank()) {
      var entries = specificPools.getOrDefault(specificTableId.trim() + "|" + kind, List.of());
      return unique(matchingLevel(entries, level));
    }
    if (equipCategory != null && !equipCategory.isBlank()) {
      String cat = equipCategory.trim();
      var byPart = matchingLevel(
          categoryPools.getOrDefault(cat + "|" + part + "|" + grade + "|" + kind, List.of()), level);
      if (!byPart.isEmpty()) {
        return unique(byPart);
      }
      var anyPart = matchingLevel(
          categoryPools.getOrDefault(cat + "||" + grade + "|" + kind, List.of()), level);
      if (!anyPart.isEmpty()) {
        return unique(anyPart);
      }
    }
    var generic = genericPools.getOrDefault(part + "|" + grade + "|" + kind, List.of());
    return unique(matchingLevel(generic, level));
  }

  private static List<Pool> matchingLevel(List<Pool> entries, int level) {
    return entries.stream()
        .filter(candidate -> matchesLevel(candidate.level, level))
        .toList();
  }

  private static boolean matchesLevel(Range range, int level) {
    return (range.lo() == 0 && range.hi() == 0) || range.has(level);
  }

  Cost price(String grade, int level) {
    var entries = costs.getOrDefault(grade, List.of());
    return unique(entries.stream().filter(candidate -> candidate.level.has(level)).toList());
  }

  private void loadOptionPools(Path root) throws Exception {
    Path realRoot = root.toRealPath();
    optionSourceFiles.add(realRoot.resolve("IdentifyOptionList.xml").toRealPath());
    for (var element : kids(only(read(realRoot, "IdentifyOptionList.xml")), "item")) {
      String childFile = file(element);
      for (var part : kids(only(read(realRoot, childFile)), "item")) {
        addOptionFamilies(part);
      }
      optionSourceFiles.add(realRoot.resolve(childFile).normalize().toRealPath());
    }
  }

  private void addOptionFamilies(Element part) {
    String id = value(part, "Id");
    String category = value(part, "EquipCategory");
    String equipPart = value(part, "EquipPart");
    String grade = value(part, "Grade");
    for (String kind : List.of("OptionDetails", "GoodOptionDetails")) {
      Map<String, List<Pool>> target;
      String key;
      if (!id.isBlank()) {
        target = specificPools;
        key = id + "|" + kind;
      } else if (!category.isBlank()) {
        target = categoryPools;
        key = category + "|" + equipPart + "|" + grade + "|" + kind;
      } else {
        target = genericPools;
        key = equipPart + "|" + grade + "|" + kind;
      }
      for (var detail : kids(child(part, kind), "item")) {
        addOptionPool(target, key, detail);
      }
    }
  }

  private void addOptionPool(Map<String, List<Pool>> target, String key, Element detail) {
    var stats = new ArrayList<Stat>();
    var seen = new HashSet<String>();
    for (var currentElement : kids(child(detail, "Statuses"), "item")) {
      String increaseType = value(currentElement, "IncreaseType").toUpperCase(Locale.ROOT);
      String id = value(currentElement, "Id");
      if (increaseType.isBlank() || id.isBlank() || !seen.add(id + "|" + increaseType)) {
        continue;
      }
      var pair = pair(value(currentElement, "ValueRange"));
      double weight = Double.parseDouble(value(currentElement, "Probability"));
      if (weight > 0 && Double.isFinite(weight)) {
        stats.add(new Stat(id, increaseType, pair[0], pair[1], weight));
      } else if (weight != 0) {
        throw new IllegalArgumentException("Invalid option weight");
      }
    }
    String levelText = value(detail, "LevelRange");
    Range levelRange = levelText.isBlank() ? new Range(0, 0) : ints(levelText);
    target
        .computeIfAbsent(key, text -> new ArrayList<>())
        .add(new Pool(levelRange, ints(value(detail, "StatusCountRange")), List.copyOf(stats)));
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
  private static List<RolledOption> roll(Pool inputPool, long seed) {
    long uniqueIds = inputPool.stats.stream().map(Stat::id).distinct().count();
    if (inputPool.stats.isEmpty() || inputPool.slots.hi() <= 0 || inputPool.slots.hi() > uniqueIds) {
      throw new IllegalArgumentException("Empty or insufficient option pool");
    }
    var rng = new SplittableRandom(seed);
    int slots = rng.nextInt(inputPool.slots.lo(), inputPool.slots.hi() + 1);
    if (slots <= 0) {
      throw new IllegalArgumentException("Empty option roll count");
    }
    return drawStats(new ArrayList<>(inputPool.stats), slots, rng);
  }

  private static List<RolledOption> rollUnlocked(
      Pool inputPool, long seed, Set<String> lockedKeys) {
    long uniqueIds = inputPool.stats.stream().map(Stat::id).distinct().count();
    if (inputPool.stats.isEmpty() || inputPool.slots.hi() <= 0 || inputPool.slots.hi() > uniqueIds) {
      throw new IllegalArgumentException("Empty or insufficient option pool");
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
    long unlockedUniqueIds = remaining.stream().map(Stat::id).distinct().count();
    if (needed > unlockedUniqueIds) {
      throw new IllegalArgumentException("Insufficient unlocked options in pool");
    }
    return drawStats(remaining, needed, rng);
  }

  private static List<RolledOption> drawStats(
      List<Stat> remaining, int count, SplittableRandom rng) {
    var roll = new ArrayList<RolledOption>(count);
    for (int slot = 0; slot < count; slot++) {
      var currentStat = drawStat(remaining, rng);
      double value =
          currentStat.lo == currentStat.hi
              ? currentStat.lo
              : rng.nextDouble(currentStat.lo, currentStat.hi);
      roll.add(new RolledOption(currentStat.id, currentStat.increaseType, value));
      remaining.removeIf(candidate -> candidate.id.equals(currentStat.id));
    }
    return List.copyOf(roll);
  }

  private static Stat drawStat(List<Stat> remaining, SplittableRandom rng) {
    double total = 0;
    for (var stat : remaining) {
      total += stat.weight;
    }
    if (!(total > 0) || !Double.isFinite(total)) {
      throw new IllegalArgumentException("Invalid option pool weight");
    }
    double draw = rng.nextDouble(total);
    int pick = remaining.size() - 1;
    for (int index = 0; index < remaining.size(); index++) {
      draw -= remaining.get(index).weight;
      if (draw < 0) {
        pick = index;
        break;
      }
    }
    return remaining.remove(pick);
  }

  private static <T> T unique(List<T> values) {
    if (values.size() != 1) {
      throw new IllegalArgumentException("Absent or ambiguous option rule");
    }
    return values.get(0);
  }

}
