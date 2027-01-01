// 【模块职责】将原始属性强化规则映射为同一持久 R1 键。
// 【上游入口与下游输出】Phase9Endgame、Phase9Expansion 读取 XML 容量、绝对值和概率分支。
// 【线程模型与不变量】原生 ID 与早期本地数值别名归一，配置记录供只读比较。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更键或概率先验证重复 ID 和上限，不用近似名称合并。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.OpcodeHash;
import org.w3c.dom.Element;

import static org.jfzr.feature.Phase9Endgame.*;

/**
 * 力量方块静态目录（严格区分原版 XML 与本地兜底规则）。
 * - CLEAN_ROOM_XML：来自 ForceInfo.xml、ForceOptionInfo.xml、PowerOfChaosInfo.xml 的方块链、
 *   解锁金币、词条上限、小数缩放（POINT2）、洗练概率分布与最大魔方槽位数（MaxCubeCount=5）。
 * - CUSTOM：无三张 XML 的最小开发夹具回退（7 个空属性方块 + 21 个空选项）以及未配置解锁等级时的
 *   stage*5 阶梯等级兜底。
 */
final class Phase9ForceCatalog {
  /** CLEAN_ROOM_XML：PowerOfChaosInfo.xml 固定最大魔方槽位数。 */
  static final int MAX_CUBE_COUNT = 5;

  record Stat(String name, int cap, double scale) {}

  record Step(double weight, int lo, int hi) {}

  record Pick(Stat stat, double weight, List<Step> branches) {}

  record Option(
      String id,
      int count,
      List<Pick> choices,
      long goldCost,
      String materialItem,
      int materialCount) {
    Option(String id, int count, List<Pick> choices) {
      this(id, count, choices, 0L, "", 0);
    }
  }

  record Force(
      String id,
      int stage,
      long cost,
      int requiredLevel,
      String unlockMaterial,
      int unlockMaterialCount,
      Map<String, Stat> stats) {
    Force(String id, int stage, long cost, Map<String, Stat> stats) {
      this(id, stage, cost, stage * 5, "", 0, stats);
    }

    int key() {
      return (int) OpcodeHash.hash(id);
    }
  }

  record Band(String key, float floor, float ceiling) {}

  private final Map<Integer, Force> forces = new HashMap<>();
  private final Map<Integer, Option> options = new HashMap<>();
  private final Map<Integer, List<Band>> cubes = new HashMap<>();
  private final boolean xmlBacked;
  private static final Map<Path, Phase9ForceCatalog> CACHE = new ConcurrentHashMap<>();

  static Phase9ForceCatalog from(String root) {
    Path path = Path.of(root).toAbsolutePath().normalize().resolve("Common/Database");
    return CACHE.computeIfAbsent(
        path,
        dir -> {
          try {
            return new Phase9ForceCatalog(dir);
          } catch (Exception bad) {
            throw new IllegalArgumentException("Malformed P9 force definitions", bad);
          }
        });
  }

  private static List<Element> children(Element element, String key) {
    var rows = new ArrayList<Element>();
    for (var node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element currentElement && currentElement.getTagName().equals(key)) {
        rows.add(currentElement);
      }
    }

    return rows;
  }

  private static Element child(Element element, String key) {
    var rows = children(element, key);
    require(rows.size() == 1);
    return rows.getFirst();
  }

  private static List<Element> items(Element element, String key) {
    return children(child(element, key), "item");
  }

  private static String field(Element element, String key) {
    return child(element, key).getAttribute("value");
  }

  private static String optionalField(Element element, String key, String fallback) {
    var rows = children(element, key);
    if (rows.isEmpty()) {
      return fallback;
    }
    require(rows.size() == 1);
    return rows.getFirst().getAttribute("value");
  }

  private static int number(Element element, String key) {
    return Integer.parseInt(field(element, key));
  }

  private static int optionalNumber(Element element, String key, int fallback) {
    String raw = optionalField(element, key, "");
    return raw.isEmpty() ? fallback : Integer.parseInt(raw);
  }

  private static Element file(Path dir, String name) throws Exception {
    Path path = dir.resolve(name + ".xml");
    require(Files.isRegularFile(path) && Files.size(path) < 8_000_000);
    return child(QuestRulesDao.document(path).getDocumentElement(), name);
  }

  private static String[] range(String value) {
    require(value.startsWith("(") && value.endsWith(")"));
    var fields = value.substring(1, value.length() - 1).strip().split("\\s*,\\s*");
    require(fields.length == 2);
    return fields;
  }

  private static <T> void add(Map<Integer, T> map, String key, T entry) {
    require(map.putIfAbsent((int) OpcodeHash.hash(key), entry) == null);
    require(map.putIfAbsent(ItemHash.of(key), entry) == null);
  }

  private Phase9ForceCatalog(Path dir) throws Exception {
    if (!Files.exists(dir.resolve("ForceInfo.xml"))
        && !Files.exists(dir.resolve("ForceOptionInfo.xml"))
        && !Files.exists(dir.resolve("PowerOfChaosInfo.xml"))) {
      // CUSTOM：无原版三张 XML 的最小开发夹具回退，不伪造任何静态属性加成。
      loadMinimalFixture();
      this.xmlBacked = false;
      return;
    }
    loadForces(dir);
    for (var row : children(file(dir, "ForceOptionInfo"), "item")) {
      addOption(row);
    }
    require(options.size() == 42);
    var table = file(dir, "PowerOfChaosInfo");
    require(number(table, "MaxCubeCount") == MAX_CUBE_COUNT);
    for (var group : items(table, "RandomCubeStatus")) {
      addCube(group);
    }
    require(cubes.size() == MAX_CUBE_COUNT);
    this.xmlBacked = true;
  }

  private void loadMinimalFixture() {
    for (int i = 1; i <= 7; i++) {
      String id = "Force0" + i;
      add(forces, id, new Force(id, i, 0L, Map.of()));
      for (String suffix : List.of("_LOW", "_MIDDLE", "_HIGH")) {
        add(options, id + suffix, new Option(id + suffix, 0, List.of()));
      }
    }
  }

  private void loadForces(Path dir) throws Exception {
    int stage = 0;
    String expected = "Force01";
    for (var row : children(file(dir, "ForceInfo"), "item")) {
      String id = field(row, "Id");
      require(id.equals(expected) && id.equals("Force0" + (++stage)));
      expected = field(row, "NextForceId");
      Map<String, Stat> stats = parseForceStats(row);
      int cost = number(row, "UnlockGold");
      // CLEAN_ROOM_XML 优先读取 UnlockLevel，缺失时按 CUSTOM 约定回退至 stage * 5。
      int reqLevel = optionalNumber(row, "UnlockLevel", stage * 5);
      String matItem = optionalField(row, "UnlockItemId", "");
      int matCount = optionalNumber(row, "UnlockItemCount", 0);
      require(cost >= 0 && reqLevel >= 1 && matCount >= 0 && !stats.isEmpty());
      require(matCount == 0 || !matItem.isBlank());
      add(forces, id, new Force(id, stage, cost, reqLevel, matItem, matCount, stats));
    }
    require(stage == 7 && expected.isEmpty());
  }

  private static Map<String, Stat> parseForceStats(Element row) {
    var stats = new HashMap<String, Stat>();
    for (var item : items(row, "ForceStatuses")) {
      String key = field(item, "key");
      var meta = child(item, "value");
      int cap = number(meta, "MaxValue");
      String point = optionalField(meta, "NumberPointType", "");
      double scale =
          switch (point) {
            case "" -> 1.0;
            case "POINT2" -> 0.01;
            default -> throw new IllegalArgumentException(point);
          };
      require(cap > 0 && cap < 1_000_000 && stats.put(key, new Stat(key, cap, scale)) == null);
    }
    return Map.copyOf(stats);
  }

  private void addCube(Element group) {
    int index = number(group, "key") - 1;
    require(index >= 0 && index < MAX_CUBE_COUNT);
    var bands = new ArrayList<Band>();
    for (var row : items(group, "value")) {
      var first =
          items(row, "Range").stream()
              .filter(element -> field(element, "key").equals("MIDDLE"))
              .findFirst()
              .orElseThrow();
      String[] limits = range(field(first, "value"));
      float lo = Float.parseFloat(limits[0]), hi = Float.parseFloat(limits[1]);
      require(lo <= hi && Float.isFinite(lo + hi));
      bands.add(new Band(field(row, "Id"), lo, hi));
    }
    require(!bands.isEmpty() && cubes.put(index, List.copyOf(bands)) == null);
  }

  private void addOption(Element row) {
    String id = field(row, "Id");
    int count = number(row, "MaxSelectStatusCount");
    String parent = id.substring(0, id.indexOf('_'));
    var force = resolve(ItemHash.of(parent));
    require(force.id.equals(parent));
    var choices = new ArrayList<Pick>();
    for (var entry : items(row, "StatusInfos")) {
      choices.add(parsePick(force, entry));
    }
    long goldCost = optionalNumber(row, "ChangeGold", 0);
    String matItem = optionalField(row, "ChangeItemId", "");
    int matCount = optionalNumber(row, "ChangeItemCount", 0);
    require(goldCost >= 0 && matCount >= 0 && (matCount == 0 || !matItem.isBlank()));
    require(
        count > 0
            && count <= choices.size()
            && Math.abs(choices.stream().mapToDouble(Pick::weight).sum() - 1) < 1e-5);
    add(options, id, new Option(id, count, List.copyOf(choices), goldCost, matItem, matCount));
  }

  private static Pick parsePick(Force force, Element entry) {
    var stat = force.stats.get(field(entry, "StatusId"));
    require(stat != null);
    double weight = Double.parseDouble(field(entry, "Probability"));
    require(weight > 0 && weight <= 1);
    var details = items(entry, "DetailStatusInfos");
    require(details.size() == 1);
    var bounds = range(field(details.getFirst(), "Range"));
    require(bounds[0].equals("0") && bounds[1].equals("100"));
    var steps = new ArrayList<Step>();
    for (var chance : items(details.getFirst(), "FluctuationProbabilities")) {
      var values = range(field(chance, "Value"));
      int lo = Integer.parseInt(values[0]), hi = Integer.parseInt(values[1]);
      double probability = Double.parseDouble(field(chance, "Probability"));
      require(
          lo <= hi && lo >= -1_000_000 && hi < 1_000_000 && probability > 0 && probability <= 1);
      steps.add(new Step(probability, lo, hi));
    }
    require(Math.abs(steps.stream().mapToDouble(Step::weight).sum() - 1) < 1e-5);
    return new Pick(stat, weight, List.copyOf(steps));
  }

  int maxCubeCount() {
    return MAX_CUBE_COUNT;
  }

  boolean isXmlBacked() {
    return xmlBacked;
  }

  Force findByKey(int key) {
    return forces.get(key);
  }

  Stat findStat(int forceKey, String statName) {
    Force force = forces.get(forceKey);
    return force == null ? null : force.stats().get(statName);
  }

  Force resolve(int hash) {
    var force = forces.get(hash);
    require(force != null);
    return force;
  }

  Option resolve(Force force, int hash) {
    var option = options.get(hash);
    require(option != null && option.id.startsWith(force.id + "_"));
    return option;
  }

  private static <T> T draw(List<T> list, java.util.function.ToDoubleFunction<T> weight) {
    double target = ThreadLocalRandom.current().nextDouble(list.stream().mapToDouble(weight).sum());
    for (var item : list) {
      if ((target -= weight.applyAsDouble(item)) < 0) {
        return item;
      }
    }

    return list.getLast();
  }

  void roll(Connection connection, long owner, Force force, Option option, Phase9ResponseData out)
      throws Exception {
    // Reroll replaces the unsaved selection. Never leak a discarded zero-valued option into the
    // saved set.
    exec(
        connection,
        "DELETE FROM p9_force_stats WHERE owner=? AND k=? AND applied=0",
        owner,
        force.key());
    var prior = new TreeMap<String, Integer>();
    try (var findP =
        connection.prepareStatement(
            "SELECT name,applied FROM p9_force_stats WHERE owner=? AND k=?")) {
      findP.setLong(1, owner);
      findP.setInt(2, force.key());
      try (var currentRows = findP.executeQuery()) {
        while (currentRows.next()) {
          prior.put(currentRows.getString(1), currentRows.getInt(2));
        }
      }
    }
    for (var entry : prior.entrySet()) {
      var stat = force.stats.get(entry.getKey());
      require(stat != null);
      require(entry.getValue() >= 0 && entry.getValue() <= stat.cap);
      out.currentForce.put(stat.name, (float) (entry.getValue() * stat.scale));
    }
    var next = new TreeMap<>(prior);
    var pool = new ArrayList<>(option.choices);
    for (int i = 0; i < option.count; i++) {
      var picked = draw(pool, Pick::weight);
      pool.remove(picked);
      var stat = picked.stat;
      var step = draw(picked.branches, Step::weight);
      int delta = ThreadLocalRandom.current().nextInt(step.lo, step.hi + 1);
      next.put(stat.name, Math.clamp(prior.getOrDefault(stat.name, 0) + delta, 0, stat.cap));
    }
    for (var entry : next.entrySet()) {
      var stat = force.stats.get(entry.getKey());
      exec(
          connection,
          "INSERT INTO p9_force_stats(owner,k,name,applied,pending) VALUES(?,?,?,0,?)"
              + " ON CONFLICT(owner,k,name) DO UPDATE SET pending=excluded.pending",
          owner,
          force.key(),
          stat.name,
          entry.getValue());
      out.forceOptions.put(stat.name, (float) (entry.getValue() * stat.scale));
    }
  }

  void activate(Connection connection, long owner, int index, boolean locked) throws Exception {
    var bands = cubes.get(index);
    if (bands == null) {
      return;
    }

    if (locked
        && one(
                connection,
                "SELECT COUNT(*) FROM p9_cube_roll WHERE owner=? AND slot=?",
                owner,
                index)
            > 0) {
      return;
    }

    var rng = ThreadLocalRandom.current();
    var band = bands.get(rng.nextInt(bands.size()));
    float value = band.floor + (band.ceiling - band.floor) * rng.nextFloat();
    if (band.ceiling >= 1 && (int) band.floor == band.floor && (int) band.ceiling == band.ceiling) {
      value = rng.nextInt((int) band.floor, (int) band.ceiling + 1);
    }

    String upsertSql =
        locked
            ? "INSERT OR IGNORE INTO p9_cube_roll(owner,slot,name,value) VALUES(?,?,?,?)"
            : "INSERT INTO p9_cube_roll(owner,slot,name,value) VALUES(?,?,?,?)"
                + " ON CONFLICT(owner,slot) DO UPDATE SET"
                + " name=excluded.name,value=excluded.value";
    exec(connection, upsertSql, owner, index, band.key, value);
  }
}
