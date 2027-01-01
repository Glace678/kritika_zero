/* 【模块职责】将单份 AllM StageInfo 结构编译为场景图，兼容直接式旧波次与包含多个 Info 的分组式波次。
 * 【上游入口与下游输出】UniversalStageCatalog 传入独立文件；返回 StageGraph，保留门端点、刷怪条件和实体身份。
 * 【线程模型与不变量】逐文件构造，不跨扇区借用字段；重复坐标与 SdbImporter 同样取首项，异常首批坐标仅保留原文。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增触发种类必须显式解码、验证状态机，并重跑 tools/zenith_stages_verify.py。
 */

package org.jfzr.world.stage;

import static org.jfzr.world.stage.StageXml.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.jfzr.world.stage.StageGraph.*;

final class StageGraphReader {
  // Published points and directions are immutable; the text keys preserve exact authored spellings.
  private final Map<String, Vector> directions = new HashMap<>();
  private final Map<String, Point> positions = new HashMap<>();

  static StageGraph read(String source, StageNode stage) {
    return new StageGraphReader().readStage(source, stage);
  }

  private Vector direction(String text) {
    return directions.computeIfAbsent(text, StageXml::vector);
  }

  StageGraph readStage(String source, StageNode stage) {
    if (!"Apple::Sdb::StageInfo".equals(stage.type)) {
      throw new IllegalArgumentException("Unexpected stage type in " + source);
    }
    var sectors = new LinkedHashMap<String, Sector>();
    for (var element : rows(stage, "Sectors")) {
      var sector = readSector(element);
      if (sectors.putIfAbsent(sector.id(), sector) != null) {
        throw new IllegalArgumentException("Duplicate sector in " + source);
      }
    }
    var difficulties = new LinkedHashSet<String>();
    for (var pair : rows(stage, "DifficultyInfos")) {
      difficulties.add(required(pair, "key"));
    }
    var random = child(stage, "RandomSector");
    int limit = flag(random, "Enable") ? number(random, "MaxRandomSectorSize", -1) : 0;
    if (limit < 0 || limit > sectors.size()) {
      throw new IllegalArgumentException("Invalid random route size in " + source);
    }
    var attack = child(stage, "TimeAttack");
    var decrease = field(child(attack, "FailEffect"), "DropCountDecreaseRate");
    var rules = failures(stage);
    String stageId = required(stage, "Id");
    var links = readLinks(stage);
    validateLocalLinkEndpoints(source, stageId, sectors, links);
    return new StageGraph(
        source, stageId, required(stage, "StageType"), field(stage, "StageSelectUIType"),
        number(stage, "Level", 0), required(stage, "StartingSectorId"), limit,
        number(stage, "MaxMonsterCountInSector", -1), number(attack, "Seconds", 0),
        decrease.isEmpty() ? 0 : decimal(decrease), rules.playerDeaths(),
        strings(stage, "StageObjectNpcs"), rules.defended(), rules.deadlines(),
        difficulties, sectors, links);
  }

  private record Failures(int playerDeaths, Map<String, Integer> defended, Map<String, Long> deadlines) {}

  private static Failures failures(StageNode stage) {
    int deaths = 0;
    var defended = new LinkedHashMap<String, Integer>();
    var deadlines = new LinkedHashMap<String, Long>();
    for (var npc : strings(stage, "StageFailObjectNpcs")) {
      defended.put(npc, 1);
    }
    for (var rule : rows(stage, "FailConditions")) {
      String type = required(rule, "Type");
      switch (type) {
        case "NPC_DIE" -> addDefendedNpcs(rule, defended);
        case "PLAYER_DIE" -> deaths = Integer.parseInt(required(rule, "Count"));
        case "SECTOR_TIME" -> readDeadlines(rule, deadlines);
        default -> throw new IllegalArgumentException("Unknown stage failure condition: " + type);
      }
    }
    return new Failures(deaths, defended, deadlines);
  }

  private static void addDefendedNpcs(StageNode rule, Map<String, Integer> defended) {
    for (var pair : rows(rule, "Params")) {
      if ("Npc".equals(field(pair, "key"))) {
        defended.put(required(pair, "value"), Integer.parseInt(required(rule, "Count")));
      }
    }
  }

  private static void readDeadlines(StageNode rule, Map<String, Long> deadlines) {
    for (var pair : rows(rule, "SectorFailDateTime")) {
      var value = child(pair, "value");
      long minutes = Long.parseLong(required(value, "Minute"));
      long seconds = Long.parseLong(required(value, "Second"));
      if (minutes < 0 || seconds < 0 || seconds >= 60) {
        throw new IllegalArgumentException("Invalid sector deadline");
      }
      long duration = Math.addExact(Math.multiplyExact(minutes, 60L), seconds);
      deadlines.put(required(pair, "key"), Math.multiplyExact(duration, 1_000_000_000L));
    }
  }

  private static List<Link> readLinks(StageNode stage) {
    var links = new ArrayList<Link>();
    for (var pair : rows(stage, "WarpGateLinkInfos")) {
      var endpoints = new ArrayList<Endpoint>();
      for (var gate : rows(pair, "Warpgates")) {
        endpoints.add(new Endpoint(
            required(gate, "StageId"), required(gate, "SectorId"), required(gate, "WarpGateId")));
      }
      links.add(new Link(endpoints));
    }
    return links;
  }

  private static void validateLocalLinkEndpoints(
      String source, String stageId, Map<String, Sector> sectors, List<Link> links) {
    if (sectors.isEmpty()) {
      return;
    }
    for (var link : links) {
      for (var endpoint : link.endpoints()) {
        validateLocalEndpoint(source, stageId, sectors, endpoint);
      }
    }
  }

  private static void validateLocalEndpoint(
      String source, String stageId, Map<String, Sector> sectors, Endpoint endpoint) {
    if (!stageId.equals(endpoint.stage())) {
      return;
    }
    var sector = sectors.get(endpoint.sector());
    if (sector == null || !sector.gates().containsKey(endpoint.gate())) {
      throw new IllegalArgumentException(
          "Dangling local warp gate endpoint " + endpoint.sector() + "/" + endpoint.gate()
              + " in stage " + stageId + " (" + source + ")");
    }
  }

  private Sector readSector(StageNode element) {
    if (!"Apple::Sdb::Sector".equals(element.type)) {
      throw new IllegalArgumentException("Unexpected sector type");
    }
    var gates = new LinkedHashMap<String, Gate>();
    for (var gate : rows(element, "WarpGates")) {
      String id = required(gate, "Id");
      String radius = field(gate, "Radius");
      Double size = radius.isEmpty() ? null : decimal(radius);
      var entry = new Gate(id, point(required(gate, "Position")), direction(required(gate, "Direction")), size);
      if ((size != null && size < 0) || gates.putIfAbsent(id, entry) != null) {
        throw new IllegalArgumentException("Invalid or duplicate gate: " + id);
      }
    }
    var center = components(required(element, "SectorCenterPosition"));
    if (center.length != 3 && (center.length != 2 || !gates.isEmpty())) {
      throw new IllegalArgumentException("Invalid sector center");
    }
    var escort = field(element, "SectorEscortPosition");
    var initial = populations(element, true);
    var triggers = readGroups(element);
    var locations = locationEffects(element);
    return new Sector(
        required(element, "Id"), required(element, "SectorPath"), flag(element, "IsBossSector"),
        center.length == 3 ? center[1] : null,
        escort.isEmpty() ? null : direction(escort),
        gates, initial, triggers, locations, WaveDependencies.build(initial, triggers, locations));
  }

  private List<StageGraph.LocationEffect> locationEffects(StageNode sector) {
    var result = new ArrayList<StageGraph.LocationEffect>();
    var ids = new LinkedHashSet<String>();
    for (var row : rows(sector, "SectorSpecificEvents")) {
      String id = required(row, "Id");
      var condition = child(row, "Condition");
      var zones = rows(condition, "LocationConditions");
      var reward = child(row, "Achieve");
      if (!ids.add(id) || !"ENTER_LOCATION".equals(required(condition, "SpecificConditionType"))
          || zones.size() != 1 || !rows(reward, "Buffs").isEmpty()) {
        throw new IllegalArgumentException("Unsupported sector location event: " + id);
      }
      var zone = zones.getFirst();
      var actors = new ArrayList<Population>();
      for (var item : rows(reward, "CreateMonsterInfos")) {
        String position = required(item, "Position");
        String direction = required(item, "Direction");
        actors.add(new Population(actors.size(), required(item, "NpcId"), field(item, "DefaultActionId"),
            "NPC", "", position, direction, point(position), direction(direction), false));
      }
      result.add(new StageGraph.LocationEffect(id,
          point(required(zone, "Position")), point(required(zone, "Range")),
          number(zone, "UserCount", -1), number(condition, "MonsterCount", -1), actors));
    }
    return List.copyOf(result);
  }

  private Map<Key, Trigger> readGroups(StageNode sector) {
    var result = new LinkedHashMap<Key, Trigger>();
    int ordinal = 0;
    for (var group : rows(sector, "AdditionalNpcPopInfos")) {
      String type = group.type;
      boolean direct = "Apple::Sdb::SectorInfo::AdditionalNpcPopInfo".equals(type);
      if (!direct && !"Apple::Sdb::SectorInfo::AdditionalNpcPopInfosType".equals(type)) {
        throw new IllegalArgumentException("Unknown additional spawn structure: " + type);
      }
      List<StageNode> infos = direct ? List.of(group) : rows(group, "Infos");
      if (infos.isEmpty()) {
        throw new IllegalArgumentException("Wave group has no infos");
      }
      int infoIndex = 0;
      for (var info : infos) {
        var key = new Key(ordinal, infoIndex++);
        result.put(key, trigger(key, group, info, direct));
      }
      ordinal++;
    }
    return result;
  }

  private Trigger trigger(Key key, StageNode group, StageNode info, boolean direct) {
    var pools = new ArrayList<Pool>();
    for (var pool : rows(info, "PopGroupInfos")) {
      pools.add(new Pool(decimal(required(pool, "RateValue")), populations(pool, false)));
    }
    String selection = field(child(info, "PopGroupSelect"), "SelectType");
    if (!selection.isEmpty() && !"RANDOM_NOT_DUPLICATION".equals(selection)) {
      throw new IllegalArgumentException("Unknown pool selection: " + selection);
    }
    var repeat = child(info, "Repeat");
    if (!direct) {
      required(repeat, "Interval");
    }
    return new Trigger(
        key, direct ? 1 : Integer.parseInt(required(repeat, "Count")), nanos(repeat, "Interval", false),
        flag(info, "IgnoreMaxMonsterCountInSector"), flag(group, "IgnoreCountSafetyLock"),
        !selection.isEmpty(), condition(info), pools);
  }

  private static Condition condition(StageNode info) {
    var values = child(info, "Condition");
    String event = field(values, "StartEventTypeOfActivateDelay");
    int kills = number(values, "KillCount", 0);
    int limit = Integer.parseInt(required(values, "MaxNpcCount"));
    if (kills < 0 || limit < -1
        || (kills > 0 && !"MULTIPLE".equals(field(values, "KillCountConditionPassType")))) {
      throw new IllegalArgumentException("Unsupported kill or active-count condition");
    }
    return new Condition(
        nanos(values, "ActivateDelay", true), nanos(values, "MinSectorTime", true), limit,
        field(values, "AdditionalNpcPopQuestId"), field(values, "DestroyedNpcId"),
        field(child(info, "EndCondition"), "DestroyedNpcId"), "NONE".equals(event) ? "" : event,
        kills, strings(values, "KillCountTargetNpcIds"),
        flag(values, "NotifyKillCountToUi"), flag(values, "NotifyActivateDelayToUi"));
  }

  private Point spawnPoint(String raw, boolean initial) {
    Point known = positions.get(raw);
    if (known != null) {
      return known;
    }
    var values = components(raw);
    if (values.length == 2) {
      var point = new Point(values[0], values[1]);
      positions.put(raw, point);
      return point;
    }
    if (initial && values.length == 3 && values[1] == 0) {
      return null; // A legacy initial actor keeps its opaque source, never a guessed 2D coordinate.
    }
    throw new IllegalArgumentException("Invalid spawn position: " + raw);
  }

  private List<Population> populations(StageNode group, boolean initial) {
    var population = new ArrayList<Population>();
    for (var row : rows(group, "PopInfos")) {
      if (!"Apple::Sdb::SectorInfo::PopInfo".equals(row.type)) {
        throw new IllegalArgumentException("Unexpected spawn record");
      }
      var fields = StageSpawnFields.read(row);
      String raw = fields.position();
      String facing = fields.direction();
      Point position = spawnPoint(raw, initial);
      population.add(new Population(population.size(), fields.requiredNpc(), fields.action(),
          fields.team().isEmpty() ? "NPC" : fields.team(), fields.location(),
          raw, facing, position, direction(facing), fields.duplicateGeometry()));
    }
    return List.copyOf(population);
  }
}
