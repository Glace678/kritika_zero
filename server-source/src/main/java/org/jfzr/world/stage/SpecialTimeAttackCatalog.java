/* 【模块职责】核对 PreventLeave 限时任务的 XML、SDBM 主键、原生二进制字段及五级后继图。
 * 【上游入口与下游输出】StageReferences 编译；给已核实的角色等级、任务起点与实际关卡事件返回候选，不发奖。
 * 【线程模型与不变量】装载后只读；任务的小时窗口和扇区秒表分离，不把 UI 分类推断成已证实的 StageTab。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增任务种类先对照原始双源，禁止用客户端自报任务、时限或领奖状态。
 */

package org.jfzr.world.stage;

import static org.jfzr.world.stage.StageXml.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.jfzr.protocol.ItemHash;

public final class SpecialTimeAttackCatalog {
  public enum Mission { START_STAGE, CLEAR_STAGE, FATIGUE, ENHANCE, MARKET, FISHING, AUTOHUNTING }

  public enum LoadStatus { MISSING_SOURCES, XML_ONLY, BINARY_ONLY, VERIFIED_BOTH }

  public record Award(String id, int count) {
    public Award {
      if (id == null || id.isBlank() || count < 1) {
        throw new IllegalArgumentException("Invalid special time-attack award");
      }
    }
  }

  public record Condition(
      Mission mission, List<String> stages, List<String> tabs, int spentFatigue, int hours,
      int tier, int minimumLevel, int maximumLevel) {
    public Condition {
      if (mission == null || hasBlank(stages) || hasBlank(tabs)) {
        throw new IllegalArgumentException("Invalid special time-attack condition");
      }
      stages = List.copyOf(stages);
      tabs = List.copyOf(tabs);
      if (hours <= 0 || tier <= 0 || minimumLevel < 1 || maximumLevel < minimumLevel || spentFatigue < 0) {
        throw new IllegalArgumentException("Invalid special time-attack window or range");
      }
      if ((mission == Mission.START_STAGE || mission == Mission.CLEAR_STAGE)
          && stages.isEmpty() && tabs.isEmpty()) {
        throw new IllegalArgumentException("Stage mission requires at least one stage or tab");
      }
      if (mission == Mission.FATIGUE && spentFatigue <= 0) {
        throw new IllegalArgumentException("Fatigue mission requires positive spentFatigue");
      }
    }

    public boolean eligible(int roleLevel) {
      return roleLevel >= minimumLevel && roleLevel <= maximumLevel;
    }

    public boolean inWindow(long elapsedNanos) {
      return elapsedNanos >= 0 && elapsedNanos < TimeUnit.HOURS.toNanos(hours);
    }

    public boolean matchesStage(
        Mission action, StageGraph stage, String confirmedTab, int roleLevel, long elapsedNanos) {
      if (action != mission || stage == null || !eligible(roleLevel) || !inWindow(elapsedNanos)) {
        return false;
      }
      if (action != Mission.START_STAGE && action != Mission.CLEAR_STAGE) {
        return false;
      }
      if (stages.isEmpty() && tabs.isEmpty()) {
        return false;
      }
      if (!stages.isEmpty() && !stages.contains(stage.id())) {
        return false;
      }
      return tabs.isEmpty() || confirmedTab != null && tabs.contains(confirmedTab);
    }

    public boolean matchesActivity(
        Mission action, int spentFatigueAmount, int roleLevel, long elapsedNanos) {
      if (action == null || action != mission
          || action == Mission.START_STAGE || action == Mission.CLEAR_STAGE) {
        return false;
      }
      if (spentFatigueAmount < 0 || !eligible(roleLevel) || !inWindow(elapsedNanos)) {
        return false;
      }
      if (mission == Mission.FATIGUE) {
        return spentFatigue > 0 && spentFatigueAmount >= spentFatigue;
      }
      return spentFatigue == 0 || spentFatigueAmount >= spentFatigue;
    }
  }

  public record Rule(
      String id, String name, String description, String group, List<String> next, Condition condition,
      List<Award> buffs, List<Award> items) {
    public Rule {
      if (id == null || id.isBlank() || group == null || group.isBlank()
          || condition == null || name == null || description == null
          || hasBlank(next) || buffs == null || items == null) {
        throw new IllegalArgumentException("Invalid special time-attack rule");
      }
      next = List.copyOf(next);
      if (new HashSet<>(next).size() != next.size()) {
        throw new IllegalArgumentException("Duplicate next rule ID in special time-attack rule");
      }
      buffs = List.copyOf(buffs);
      items = List.copyOf(items);
    }
  }

  private final Map<String, Rule> rules;
  private final int binaryRows;
  private final int xmlRows;
  private final LoadStatus loadStatus;

  private SpecialTimeAttackCatalog(Map<String, Rule> source, int xml, int binary, LoadStatus status) {
    rules = StageGraph.ordered(source);
    binaryRows = binary;
    xmlRows = xml;
    loadStatus = status;
    for (var rule : rules.values()) {
      for (var successor : rule.next()) {
        var next = rules.get(successor);
        if (next == null || next.condition().tier() != rule.condition().tier() + 1) {
          throw new IllegalArgumentException("Broken time-attack successor: " + successor);
        }
      }
    }
  }

  public Map<String, Rule> rules() {
    return rules;
  }

  public int binaryRows() {
    return binaryRows;
  }

  public int xmlRows() {
    return xmlRows;
  }

  public boolean hasLoadedSources() {
    return loaded();
  }

  public void requireLoadedSources() {
    if (!loaded()) {
      throw new IllegalStateException(
          "SpecialTimeAttackInfo sources missing: neither XML nor binary database loaded");
    }
  }

  public LoadStatus loadStatus() {
    return loadStatus;
  }

  public boolean loaded() {
    return loadStatus != LoadStatus.MISSING_SOURCES;
  }

  public List<Rule> eligibleNext(String currentRule, int level) {
    var rule = rules.get(currentRule);
    if (rule == null) {
      throw new IllegalArgumentException("Unregistered time-attack rule");
    }
    return rule.next().stream().map(rules::get).filter(row -> row.condition().eligible(level)).toList();
  }

  public static SpecialTimeAttackCatalog load(Path root, Path stageList) throws Exception {
    return load(root, stageList, StageXml.newReader(), false);
  }

  public static SpecialTimeAttackCatalog loadStrict(Path root, Path stageList) throws Exception {
    return load(root, stageList, StageXml.newReader(), true);
  }

  static SpecialTimeAttackCatalog load(Path root, Path stageList, StageXml parser) throws Exception {
    return load(root, stageList, parser, false);
  }

  static SpecialTimeAttackCatalog loadStrict(Path root, Path stageList, StageXml parser) throws Exception {
    return load(root, stageList, parser, true);
  }

  static SpecialTimeAttackCatalog load(Path root, Path stageList, StageXml parser, boolean strict)
      throws Exception {
    if (root == null) {
      throw new IllegalArgumentException("SpecialTimeAttackInfo root path must not be null");
    }
    Path source = root.resolve("PreventLeave/SpecialTimeAttackInfo.xml");
    Path packed = stageList == null ? root.resolve("Sdb/SpecialTimeAttackInfo.db")
        : stageList.resolveSibling("SpecialTimeAttackInfo.db");
    var xml = new LinkedHashMap<String, Rule>();
    var binary = new LinkedHashMap<String, Rule>();
    if (Files.isRegularFile(source)) {
      for (var row : children(parser.parse(source).root(), "item")) {
        insert(xml, rule(row));
      }
      if (xml.isEmpty()) {
        throw new IllegalArgumentException("Empty SpecialTimeAttackInfo XML");
      }
    }
    if (Files.isRegularFile(packed)) {
      binary(packed, binary);
      if (binary.isEmpty() || !xml.isEmpty() && !xml.equals(binary)) {
        throw new IllegalArgumentException("SpecialTimeAttackInfo sources disagree");
      }
    }
    if (strict && xml.isEmpty() && binary.isEmpty()) {
      throw new IllegalStateException(
          "Missing SpecialTimeAttackInfo sources: neither " + source + " nor " + packed + " exists");
    }
    LoadStatus status = resolveStatus(xml.size(), binary.size());
    return new SpecialTimeAttackCatalog(xml.isEmpty() ? binary : xml, xml.size(), binary.size(), status);
  }

  private static LoadStatus resolveStatus(int xmlCount, int binaryCount) {
    if (xmlCount > 0 && binaryCount > 0) {
      return LoadStatus.VERIFIED_BOTH;
    }
    if (xmlCount > 0) {
      return LoadStatus.XML_ONLY;
    }
    if (binaryCount > 0) {
      return LoadStatus.BINARY_ONLY;
    }
    return LoadStatus.MISSING_SOURCES;
  }

  private static boolean hasBlank(List<String> values) {
    if (values == null) {
      return true;
    }
    for (String value : values) {
      if (value == null || value.isBlank()) {
        return true;
      }
    }
    return false;
  }

  private static void insert(Map<String, Rule> table, Rule row) {
    if (table.putIfAbsent(row.id(), row) != null) {
      throw new IllegalArgumentException("Duplicate special time-attack ID: " + row.id());
    }
  }

  private static Rule rule(StageNode row) {
    var condition = child(row, "Condition");
    var levels = StageXml.intPair(condition, "LevelRange", "Invalid mission level range");
    String cost = field(condition, "SpentFatigue");
    var gate = new Condition(Mission.valueOf(required(condition, "MissionType")), values(condition, "StageIds"),
        values(condition, "StageTabTypes"), cost.isBlank() ? 0 : Integer.parseInt(cost),
        Integer.parseInt(required(condition, "LimitHour")),
        Integer.parseInt(required(condition, "TimeAttackLevel")),
        levels[0], levels[1]);
    var reward = child(row, "Reward");
    return new Rule(required(row, "Id"), required(row, "Name"), required(row, "Desc"),
        required(row, "TimeAttackGroup"), values(row, "NextTimeAttackList"), gate,
        awards(reward, "RewardBuffs", "BuffId", "BuffLevel"),
        awards(reward, "RewardItems", "ItemId", "ItemCount"));
  }

  private static List<String> values(StageNode row, String tag) {
    return rows(row, tag).stream().map(item -> item.value.strip()).toList();
  }

  private static List<Award> awards(StageNode row, String table, String id, String count) {
    return rows(row, table).stream()
        .map(item -> new Award(required(item, id), Integer.parseInt(required(item, count)))).toList();
  }

  private static void binary(Path file, Map<String, Rule> result) throws Exception {
    String uri = file.toAbsolutePath().normalize().toUri().toASCIIString();
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + uri + "?mode=ro&immutable=1");
        var query = db.prepareStatement("SELECT Hash, SerializedBinary FROM SpecialTimeAttackInfo ORDER BY Hash");
        var rows = query.executeQuery()) {
      while (rows.next()) {
        var input = new StageListInput(rows.getBytes(2));
        var id = input.key();
        input.require(ItemHash.of(id) == rows.getLong(1), "Timed mission hash mismatch");
        var rule = new Rule(id, input.key(), input.key(), input.key(), input.array(4096, input::key),
            readCondition(input), readAwards(input), readAwards(input));
        input.zero(input.remaining());
        insert(result, rule);
      }
    }
  }

  private static Condition readCondition(StageListInput input) {
    return new Condition(Mission.valueOf(input.key()), input.array(4096, input::key),
        input.array(4096, input::key), input.integer(), input.integer(), input.integer(),
        input.integer(), input.integer());
  }

  private static List<Award> readAwards(StageListInput input) {
    return input.array(4096, () -> new Award(input.key(), input.integer()));
  }
}
