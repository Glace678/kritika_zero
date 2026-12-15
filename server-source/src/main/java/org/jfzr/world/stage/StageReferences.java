/*
 * 【模块职责】将关卡与客户端 StageList 二进制身份、标准时间、奖励区间、普通/无尽难度和迷宫候选表关联。
 * 【上游入口与下游输出】UniversalStageCatalog 启动编译；只读外部定义，提供策划对照，不向角色表写奖励。
 * 【线程模型与不变量】本地只读 SQLite 采用 mode=ro 与 immutable，校验两个前导宽串及每条主键；不推测其余字段。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改引用规则后跑 tools/zenith_stages_verify.py，核对实际命中和未解引用。
 */
package org.jfzr.world.stage;

import static org.jfzr.world.stage.StageXml.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.jfzr.protocol.ItemHash;
import org.w3c.dom.Element;

public final class StageReferences {
  public record Identity(int hash, String type, String id) {}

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

  public record Maze(String id, int seconds, int openingPoints, List<Branch> branches, Set<Integer> steps) {
    public Maze {
      branches = List.copyOf(branches);
      steps = Set.copyOf(steps);
    }

    public Branch draw(int step, RandomGenerator random) {
      if (!steps.contains(step) || branches.isEmpty()) {
        throw new IllegalArgumentException("No verified maze route for this step");
      }
      return branches.get(random.nextInt(branches.size()));
    }
  }

  private final Map<String, Identity> binary = new LinkedHashMap<>();
  private final Map<SectorId, Timing> times = new LinkedHashMap<>();
  private final Map<Gold, StageGraph.Point> gold = new LinkedHashMap<>();
  private final Map<String, Map<String, Double>> difficulties = new LinkedHashMap<>();
  private final Map<String, Auxiliary> auxiliary = new LinkedHashMap<>();
  private Maze maze;

  void auxiliary(String source, Element root) {
    var ids = new ArrayList<String>();
    String name = root.getTagName();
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

  private static Map<String, Double> modifiers(Element row) {
    var settings = new LinkedHashMap<String, Double>();
    for (var pair : rows(row, "StatusIncreaseRate")) {
      putUnique(settings, required(pair, "key"), decimal(required(pair, "value")));
    }
    return Map.copyOf(settings);
  }

  void link(Path root, StageXml xml, Map<String, StageGraph> graphs, Path stageList) throws Exception {
    Path database = root.resolve("Common/Database");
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
      maze = readMaze(xml.parse(parallel).root(), graphs);
    }
    if (stageList != null) {
      readBinary(stageList);
    }
  }

  private void readTimes(Element root) {
    for (var stage : rows(root, "StageClearTimes")) {
      String stageId = required(stage, "StageId");
      for (var sector : rows(stage, "SectorClearTimes")) {
        var key = new SectorId(stageId, required(sector, "SectorId"));
        var time = new Timing(decimal(required(sector, "ClearTime")), decimal(required(sector, "AppropriateDPS")));
        putUnique(times, key, time);
      }
    }
  }

  private void readGold(Element root) {
    for (var entry : rows(root, "GoldTable")) {
      var key = new Gold(Integer.parseInt(required(entry, "StageLevel")), required(entry, "ClearRank"));
      var bounds = point(required(entry, "GoldRange"));
      if (bounds.x() < 0 || bounds.x() > bounds.z()) {
        throw new IllegalArgumentException("Invalid native gold range " + key);
      }
      putUnique(gold, key, bounds);
    }
  }

  private static Maze readMaze(Element info, Map<String, StageGraph> graphs) {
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
      if (stage == null || !stage.sectors().containsKey(boss) || excluded.contains(boss)) {
        continue;
      }
      var sectors = stage.sectors().keySet().stream()
          .filter(id -> !excluded.contains(id) && !id.equals(boss)).toList();
      if (!sectors.isEmpty()) {
        options.add(new Branch(stage.id(), boss, sectors, excluded));
      }
    }
    int seconds = Math.multiplyExact(Integer.parseInt(required(info, "StageClearLimitMinutes")), 60);
    return new Maze(required(info, "StageId"), seconds,
        Integer.parseInt(required(info, "BossSectorOpenPoint")), options, levels);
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
        var bytes = ByteBuffer.wrap(rows.getBytes(2)).order(ByteOrder.LITTLE_ENDIAN);
        String type = readString(bytes);
        String id = readString(bytes);
        long key = rows.getLong(1);
        if (key != ItemHash.of(id) || type.isBlank()) {
          throw new IllegalArgumentException("StageList key or type mismatch: " + id);
        }
        putUnique(binary, id, new Identity((int) key, type, id));
      }
    }
  }

  private static String readString(ByteBuffer bytes) throws Exception {
    int units = bytes.getInt();
    if (units <= 1 || units > bytes.remaining() / 2) {
      throw new IllegalArgumentException("Invalid native UTF-16 length");
    }
    int length = (units - 1) * 2;
    String result = StandardCharsets.UTF_16LE.newDecoder()
          .decode(bytes.slice(bytes.position(), length)).toString();
    bytes.position(bytes.position() + length);
    if (bytes.getShort() != 0 || result.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Invalid native UTF-16 terminator");
    }
    return result;
  }

  private static <K, V> void putUnique(Map<K, V> destination, K key, V value) {
    if (destination.putIfAbsent(key, value) != null) {
      throw new IllegalArgumentException("Duplicate stage reference: " + key);
    }
  }

  public Map<String, Identity> binary() {
    return java.util.Collections.unmodifiableMap(binary);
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

  public Maze maze() {
    return maze;
  }
}
