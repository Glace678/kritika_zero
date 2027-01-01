/* 【模块职责】将关卡与客户端 StageList 二进制身份、标准时间、奖励区间、普通/无尽难度和迷宫候选表关联。
 * 【上游入口与下游输出】UniversalStageCatalog 启动编译；只读外部定义，提供策划对照，不向角色表写奖励。
 * 【线程模型与不变量】本地只读 SQLite 采用 mode=ro 与 immutable，核对主键与全部扇区结构；不替换在线定义。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改引用规则后跑 tools/zenith_stages_verify.py，核对实际命中和未解引用。
 */

package org.jfzr.world.stage;

import static org.jfzr.world.stage.StageXml.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.random.RandomGenerator;

public final class StageReferences {
  public record Identity(int hash, String type, String id, StageListGraph graph) {}

  public record SectorId(String stage, String sector) {}

  public record Timing(double seconds, double dps) {}

  public record Gold(int level, String rank) {}

  public record Auxiliary(String family, List<String> ids) {
    public Auxiliary {
      ids = List.copyOf(ids);
    }
  }

  public record Branch(String sourceStage, String boss, List<String> available, Set<String> excluded) {
    public Branch {
      available = List.copyOf(available);
      excluded = Set.copyOf(excluded);
    }
  }

  public record Maze(
      String id, int seconds, int openingPoints, List<Branch> branches,
      Set<Integer> steps, ParallelMazeRules rules) {
    public Maze {
      branches = List.copyOf(branches);
      steps = Set.copyOf(steps);
      if (seconds <= 0 || openingPoints <= 0 || branches.isEmpty() || !steps.equals(rules.levels().keySet())) {
        throw new IllegalArgumentException("Invalid maze step or branch configuration");
      }
    }

    public Branch draw(int step, RandomGenerator random) {
      if (!steps.contains(step)) {
        throw new IllegalArgumentException("No verified maze route for this step");
      }
      return branches.get(random.nextInt(branches.size()));
    }
  }

  private final Map<String, Identity> binary = new LinkedHashMap<>();
  private final Map<SectorId, StageListWaves> binaryWaves = new LinkedHashMap<>();
  private final Map<SectorId, Timing> times = new LinkedHashMap<>();
  private final Map<Gold, StageGraph.Point> gold = new LinkedHashMap<>();
  private final Map<String, Map<String, Double>> difficulties = new LinkedHashMap<>();
  private final Map<String, Auxiliary> auxiliary = new LinkedHashMap<>();
  private Maze maze;
  private Path actionList;
  private SpecialTimeAttackCatalog missions;

  void auxiliary(String source, StageNode root) {
    var ids = new ArrayList<String>();
    String name = root.tag;
    switch (name) {
      case "StageDifficultySettings" -> {
        for (var entry : children(root, "item")) {
          String difficulty = required(entry, "Id");
          ids.add(difficulty);
          putUnique(difficulties, difficulty, modifiers(entry));
        }
      }
      case "ActionStageActivityInfo" -> {
        for (var entry : rows(root, "ActionStageActivities")) {
          ids.add(required(entry, "StageId"));
        }
      }
      case "NpcSummonStageInfo", "PracticeStageInfo" -> {
        for (var entry : rows(root, "NpcInfos")) {
          ids.add(field(entry, "NpcId"));
        }
      }
      default -> throw new IllegalArgumentException("Unsupported stage auxiliary: " + source);
    }
    putUnique(auxiliary, source, new Auxiliary(name, ids));
  }

  private static Map<String, Double> modifiers(StageNode row) {
    var settings = new LinkedHashMap<String, Double>();
    for (var pair : rows(row, "StatusIncreaseRate")) {
      putUnique(settings, required(pair, "key"), decimal(required(pair, "value")));
    }
    return Map.copyOf(settings);
  }

  void link(Path root, StageXml xml, Map<String, StageGraph> graphs, Path stageList) throws Exception {
    link(root, xml, graphs, stageList, false);
  }

  void link(Path root, StageXml xml, Map<String, StageGraph> graphs, Path stageList, boolean strict)
      throws Exception {
    Path database = root.resolve("Common/Database");
    missions = SpecialTimeAttackCatalog.load(database, stageList, xml, strict);
    actionList = stageList == null
        ? database.resolve("Sdb/ActionList.db") : stageList.resolveSibling("ActionList.db");
    Path clear = database.resolve("StageClearTimeInfo.xml");
    Path rewards = database.resolve("StageRewardGoldInfo.xml");
    Path parallel = database.resolve("ParallelMazeInfo.xml");
    if (Files.isRegularFile(clear)) {
      readTimes(xml.parse(clear).root());
    }
    if (Files.isRegularFile(rewards)) {
      readGold(xml.parse(rewards).root());
    }
    if (Files.isRegularFile(parallel)) {
      var info = xml.parse(parallel).root();
      maze = readMaze(info, graphs, ParallelMazeReader.read(info, database, xml, strict));
    }
    if (stageList != null) {
      readBinary(stageList);
    }
  }

  private void readTimes(StageNode root) {
    for (var stage : rows(root, "StageClearTimes")) {
      String stageId = required(stage, "StageId");
      for (var sector : rows(stage, "SectorClearTimes")) {
        var key = new SectorId(stageId, required(sector, "SectorId"));
        var time = new Timing(decimal(required(sector, "ClearTime")), decimal(required(sector, "AppropriateDPS")));
        putUnique(times, key, time);
      }
    }
  }

  private void readGold(StageNode root) {
    for (var entry : rows(root, "GoldTable")) {
      var key = new Gold(Integer.parseInt(required(entry, "StageLevel")), required(entry, "ClearRank"));
      var bounds = point(required(entry, "GoldRange"));
      if (bounds.x() < 0 || bounds.x() > bounds.z()) {
        throw new IllegalArgumentException("Invalid native gold range " + key);
      }
      putUnique(gold, key, bounds);
    }
  }

  private static Maze readMaze(
      StageNode info, Map<String, StageGraph> graphs, ParallelMazeRules rules) {
    var options = new ArrayList<Branch>();
    var levels = new java.util.LinkedHashSet<Integer>();
    for (var row : rows(info, "StepInfos")) {
      int step = Integer.parseInt(required(row, "key"));
      if (!levels.add(step) || step < 1) {
        throw new IllegalArgumentException("Invalid maze step: " + step);
      }
    }
    for (var row : rows(info, "CandidateStageInfos")) {
      var stage = graphs.get(required(row, "StageId"));
      String boss = required(row, "BossSectorId");
      var excluded = strings(row, "ExceptedSectorIds");
      if (stage == null || !stage.sectors().containsKey(boss) || excluded.contains(boss)
          || !stage.sectors().keySet().containsAll(excluded)) {
        throw new IllegalArgumentException("Unresolved maze candidate: " + required(row, "StageId"));
      }
      var sectors = stage.sectors().keySet().stream()
          .filter(id -> !excluded.contains(id) && !id.equals(boss)).toList();
      if (sectors.isEmpty()) {
        throw new IllegalArgumentException("Maze candidate has no ordinary room: " + stage.id());
      }
      options.add(new Branch(stage.id(), boss, sectors, excluded));
    }
    int seconds = Math.multiplyExact(Integer.parseInt(required(info, "StageClearLimitMinutes")), 60);
    return new Maze(required(info, "StageId"), seconds,
        Integer.parseInt(required(info, "BossSectorOpenPoint")), options, levels, rules);
  }

  private void readBinary(Path source) throws Exception {
    if (!Files.isRegularFile(source)) {
      throw new IllegalArgumentException("Missing StageList: " + source);
    }
    String uri = source.toAbsolutePath().normalize().toUri().toASCIIString();
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + uri + "?mode=ro&immutable=1");
        var query = connection.prepareStatement("SELECT Hash, SerializedBinary FROM StageList ORDER BY Hash");
        var rows = query.executeQuery()) {
      while (rows.next()) {
        var item = StageListReader.read(rows.getLong(1), rows.getBytes(2));
        putUnique(binary, item.id(), item);
        for (var area : item.graph().sectors().values()) {
          var key = new SectorId(item.id(), area.id());
          putUnique(binaryWaves, key, StageListWaves.compile(area));
        }
      }
    }
  }

  private static <K, V> void putUnique(Map<K, V> destination, K key, V value) {
    if (destination.putIfAbsent(key, value) != null) {
      throw new IllegalArgumentException("Duplicate stage reference: " + key);
    }
  }

  Path actionList() {
    return actionList;
  }

  public Map<String, Identity> binary() {
    return java.util.Collections.unmodifiableMap(binary);
  }

  public StageListWaves nativeWaves(String stage, String sector) {
    return binaryWaves.get(new SectorId(stage, sector));
  }

  public Map<SectorId, Timing> times() {
    return java.util.Collections.unmodifiableMap(times);
  }

  public Map<Gold, StageGraph.Point> gold() {
    return java.util.Collections.unmodifiableMap(gold);
  }

  public Map<String, Map<String, Double>> difficulties() {
    return java.util.Collections.unmodifiableMap(difficulties);
  }

  public Map<String, Auxiliary> auxiliary() {
    return java.util.Collections.unmodifiableMap(auxiliary);
  }

  public SpecialTimeAttackCatalog missions() {
    return missions;
  }

  public Maze maze() {
    return maze;
  }
}
