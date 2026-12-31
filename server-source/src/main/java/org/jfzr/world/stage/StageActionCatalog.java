/* 【模块职责】从关卡动作、NPC 身份、ActionList 目录和 ActionInfo 条目证明非战斗对象的自销毁时间。
 * 【上游入口与下游输出】StageInfoDao 读取静态表；StageWaveRuntime 仅为本扇区明确依赖的对象登记倒计时。
 * 【线程模型与不变量】一次编译后不可变，不使用动作名猜时长，不把脚本销毁当作击杀或奖励事件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】别名冲突、循环、缺行、变速或非被动终点必须拒绝并跑反例。
 */

package org.jfzr.world.stage;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class StageActionCatalog {
  public record Program(String npc, String action, String source, List<Long> rows, long nanos) {
    public Program {
      rows = List.copyOf(rows);
    }
  }

  private record Key(String stage, String sector, String npc, String action) {}
  private record Step(long row, String type, String speed, String seconds, String next) {}

  private final Map<Key, Program> programs;

  private final StageActionWitness.Results witness;

  private StageActionCatalog(Map<Key, Program> programs, StageActionWitness.Results witness) {
    this.witness = witness;
    this.programs = Map.copyOf(programs);
  }

  public Program get(String stage, String sector, String npc, String action) {
    return programs.get(new Key(stage, sector, npc, action));
  }

  public int nativePrograms() {
    return witness.verified();
  }

  public int nativeRows() {
    return witness.rows();
  }

  public int rejectedPrograms() {
    return witness.rejected();
  }

  public int size() {
    return programs.size();
  }

  public static StageActionCatalog compile(Connection db, UniversalStageCatalog stages) throws Exception {
    Path manifest = stages.root().resolve("Common/Database/ActionList.xml");
    if (!Files.isRegularFile(manifest)) {
      return empty();
    }
    var owners = owners(db, sources(manifest));
    var programs = new HashMap<Key, Program>();
    for (var stage : stages.activeStages()) {
      for (var area : stage.sectors().values()) {
        var targets = declaredObjects(stage, area, owners.keySet());
        if (!targets.isEmpty()) {
          compileArea(db, stage, area, targets, owners, programs);
        }
      }
    }
    var witness = StageActionWitness.check(db, stages.references().actionList(), programs);
    return new StageActionCatalog(programs, witness);
  }

  public static StageActionCatalog compileSector(
      Connection db, UniversalStageCatalog stages, String stageId, String sectorId) throws Exception {
    var stage = stages.stage(stageId);
    var area = stage == null ? null : stage.sectors().get(sectorId);
    if (area == null || area.triggers().isEmpty()) {
      return empty();
    }
    var targets = new LinkedHashSet<String>();
    collectDestroyedObjects(area, stage.defendedObjects().keySet(), targets);
    if (targets.isEmpty()) {
      return empty();
    }
    var owners = sectorOwners(db, stages, targets);
    return verifySector(db, stages, stage, area, owners);
  }

  private static StageActionCatalog empty() {
    return new StageActionCatalog(Map.of(), new StageActionWitness.Results(0, 0, 0));
  }

  private static Map<String, String> sectorOwners(
      Connection db, UniversalStageCatalog stages, Set<String> targets) throws Exception {
    var owners = new HashMap<String, String>();
    String sql = "SELECT ActionListId,RaceId,Ignorable,AiScript FROM Npc WHERE Id=?";
    try (var query = db.prepareStatement(sql)) {
      for (String target : targets) {
        String actionList = eligibleOwner(query, target);
        if (actionList != null) {
          owners.put(target, actionList);
        }
      }
    }
    Path manifest = stages.root().resolve("Common/Database/ActionList.xml");
    if (owners.isEmpty() || !Files.isRegularFile(manifest)) {
      return Map.of();
    }
    var sources = sources(manifest);
    owners.replaceAll((npc, actionList) -> sources.get(actionList));
    owners.values().removeIf(source -> source == null || source.isEmpty());
    return owners;
  }

  private static String eligibleOwner(PreparedStatement query, String target) throws SQLException {
    query.setString(1, target);
    try (var rows = query.executeQuery()) {
      if (!rows.next() || !isDestructibleAiOwner(rows.getString(2), rows.getString(3), rows.getString(4))) {
        return null;
      }
      String actionList = rows.getString(1);
      return rows.next() ? null : actionList;
    }
  }

  private static boolean isDestructibleAiOwner(String raceId, String ignorable, String aiScript) {
    return "Destructibleobject".equals(raceId)
        && "true".equalsIgnoreCase(ignorable)
        && "AI_Object".equals(aiScript);
  }

  private static StageActionCatalog verifySector(
      Connection db, UniversalStageCatalog stages, StageGraph stage, StageGraph.Sector area,
      Map<String, String> owners) throws SQLException {
    if (owners.isEmpty()) {
      return empty();
    }
    var programs = new HashMap<Key, Program>();
    compileArea(db, stage, area, owners.keySet(), owners, programs);
    Path nativeActions = stages.references().actionList();
    if (programs.isEmpty() || nativeActions == null || !Files.isRegularFile(nativeActions)) {
      return empty();
    }
    var witness = StageActionWitness.check(db, nativeActions, programs);
    return new StageActionCatalog(programs, witness);
  }

  private static Map<String, String> sources(Path manifest) throws Exception {
    var root = new StageXml().parse(manifest).root();
    if (!root.tag.equals("ActionList")) {
      throw new IllegalArgumentException("Unknown action manifest");
    }
    var sources = new HashMap<String, String>();
    for (var entry : StageXml.children(root, "item")) {
      String value = entry.value;
      if (!value.startsWith("/Database/Action/") || !value.endsWith(".xml")
          || !entry.type.equals("resource") || value.contains("..") || value.contains("|")) {
        continue;
      }
      String id = value.substring(value.lastIndexOf('/') + 1, value.length() - 4);
      sources.merge(id, value.substring("/Database/".length()), (prior, next) -> "");
    }
    return sources;
  }

  private static Map<String, String> owners(Connection db, Map<String, String> sources) throws SQLException {
    var eligible = new HashMap<String, String>();
    String sql = "SELECT Id,ActionListId,RaceId,Ignorable,AiScript FROM Npc GROUP BY Id HAVING COUNT(*)=1";
    try (var statement = db.createStatement(); var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        String file = sources.get(rows.getString(2));
        if (file != null && !file.isEmpty()
            && isDestructibleAiOwner(rows.getString(3), rows.getString(4), rows.getString(5))) {
          eligible.put(rows.getString(1), file);
        }
      }
    }
    return eligible;
  }

  private static Set<String> declaredObjects(StageGraph stage, StageGraph.Sector area, Set<String> owners) {
    var targets = new LinkedHashSet<String>();
    collectDestroyedObjects(area, stage.defendedObjects().keySet(), targets);
    targets.retainAll(owners);
    return targets;
  }

  private static void collectDestroyedObjects(
      StageGraph.Sector sector, Set<String> defended, Set<String> out) {
    for (var trigger : sector.triggers().values()) {
      addTargetObject(trigger.condition().destroyed(), defended, out);
      addTargetObject(trigger.condition().endDestroyed(), defended, out);
    }
  }

  private static void addTargetObject(String name, Set<String> defended, Set<String> out) {
    if (name != null && !name.isBlank() && !defended.contains(name)) {
      out.add(name);
    }
  }

  private static void compileArea(
      Connection db, StageGraph stage, StageGraph.Sector area, Set<String> targets,
      Map<String, String> owners, Map<Key, Program> programs) throws SQLException {
    var actors = new ArrayList<>(area.initial());
    for (var trigger : area.triggers().values()) {
      trigger.pools().forEach(pool -> actors.addAll(pool.population()));
    }
    for (var location : area.locations()) {
      actors.addAll(location.actors());
    }
    for (var actor : actors) {
      if (!targets.contains(actor.npc()) || actor.action().isBlank()) {
        continue;
      }
      Key key = new Key(stage.id(), area.id(), actor.npc(), actor.action());
      var result = resolve(db, owners.get(actor.npc()), actor.npc(), actor.action());
      if (result != null) {
        programs.put(key, result);
      }
    }
  }

  static Program resolve(Connection db, String source, String npc, String action) throws SQLException {
    var visited = new HashSet<String>();
    var rows = new ArrayList<Long>();
    long nanos = 0;
    String key = action;
    while (key != null && !key.isBlank() && visited.add(key)) {
      var step = step(db, source, key);
      if (step == null || !"NONE".equals(step.speed()) || step.seconds() == null) {
        return null;
      }
      try {
        long length = new BigDecimal(step.seconds()).movePointRight(9).longValueExact();
        if (length <= 0) {
          return null;
        }
        nanos = Math.addExact(nanos, length);
      } catch (ArithmeticException | NumberFormatException invalidTime) {
        return null;
      }
      rows.add(step.row());
      if ("SelfDestroy".equals(key)) {
        if ("PASSIVE".equals(step.type()) && "".equals(step.next())) {
          return new Program(npc, action, source, rows, nanos);
        }
        return null;
      }
      if (!"ALL".equals(step.type())) {
        return null;
      }
      key = step.next();
    }
    return null;
  }

  private static Step step(Connection db, String source, String key) throws SQLException {
    String sql = "SELECT row_id,ActionType,SpeedDependency,PlayTime,NextActionId FROM ActionInfo "
        + "WHERE Id=? AND src_file=?";
    try (var statement = db.prepareStatement(sql)) {
      statement.setString(1, key);
      statement.setString(2, source);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        Step step = new Step(rows.getLong(1), rows.getString(2), rows.getString(3),
            rows.getString(4), rows.getString(5));
        return rows.next() ? null : step;
      }
    }
  }
}
