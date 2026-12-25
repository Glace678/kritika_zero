/* 【模块职责】逐份验证关卡编译、全体波次与首批帧回读、临时注册表核对、可用入口和传送门几何。
 * 【上游入口与下游输出】tools/zenith_stages_verify.py 提供资源根、静态种子和私有输出目录；保留原始样本。
 * 【线程模型与不变量】每进程冷加载一次；名字冲突不得静默覆盖，依赖缺口与不可进入扇区分别报告。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不得用预录计数替代逐文件摘要或把结构回读写成实服通关。
 */

package org.jfzr.world.stage;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.StageSegmentSynthesizer;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.WarpGateTable;
import org.jfzr.protocol.WaveSpawner;

public final class UniversalStageRegression {
  private final UniversalStageCatalog catalog;
  private final StageInfoDao dao;
  private final Connection connection;
  private final BufferedWriter samples;
  private final Map<String, Long> counts = new TreeMap<>();
  private final double margin;

  private UniversalStageRegression(StageTestDatabase store, BufferedWriter samples) {
    dao = new StageInfoDao(store.database);
    catalog = dao.catalog();
    connection = store.connection;
    this.samples = samples;
    margin = Double.parseDouble(dao.setting("warp_spawn_margin"));
  }

  public static void main(String[] args) throws Exception {
    StageSpawnFieldsRegression.run();
    Path root = Path.of(args[0]);
    Path output = Path.of(args[2]);
    Files.createDirectories(output);
    Files.writeString(output.resolve("pid.txt"), Long.toString(ProcessHandle.current().pid()));
    long begin = System.nanoTime();
    WaveSpawner.bindResourceRoot(root.toString());
    long load = System.nanoTime() - begin;
    try (var store = new StageTestDatabase(Path.of(args[1]), output);
        var samples = Files.newBufferedWriter(output.resolve("samples.tsv"))) {
      var check = new UniversalStageRegression(store, samples);
      check.sample("catalog_and_wave_view", load);
      check.documents(output);
      check.references();
      check.timedMissions();
      check.mazeRoutes();
      check.scriptedObjects();
      StageFailureRegression.run(check.catalog, check::add);
      StageListRegression.run(check.catalog, output, check::add);
      StageGaugeRegression.run(output, check::add);
      StageRegistryRegression.run(check.catalog, check.connection, check::add);
      for (var stage : check.catalog.records()) {
        check.stage(stage);
      }
      check.rejectDrift();
      check.sceneFallback();
      StageWaveRegression.run(check.catalog, check.dao);
      check.report(output);
    }
  }

  private void scriptedObjects() throws Exception {
    long start = System.nanoTime();
    var actions = StageActionCatalog.compile(connection, catalog);
    sample("script_action_compile", System.nanoTime() - start);
    require(actions.size() == 8, "unexpected scripted branches " + actions.size());
    require(actions.nativeRows() == 8 && actions.nativePrograms() == 8 && actions.rejectedPrograms() == 0,
        "script action witness drift");
    add("script_native_programs", actions.nativePrograms());
    add("script_native_rows", actions.nativeRows());
    add("script_native_rejected", actions.rejectedPrograms());
    add("script_native_negative", StageScriptWitnessRegression.run(catalog.references().actionList()));
    var stage = "RgEvent_SideCharacter2Tutorial01";
    var guide = "Tutorial_GuideView";
    var timings = Map.of(
        "TutorialMove_SC2_01", 9_200_000_000L, "TutorialMove_SC2_02", 4_200_000_000L,
        "TutorialSkillCombo_Sc2_01", 3_200_000_000L, "TutorialBossBattle_Sc2_01", 2_200_000_000L);
    for (var item : timings.entrySet()) {
      var program = actions.get(stage, "Sector01", guide, item.getKey());
      require(program != null && program.nanos() == item.getValue() && program.rows().getLast() == 103025L,
          "incorrect guide duration");
      require(actions.get(stage, "Sector02", guide, item.getKey()) == null, "wrong sector");
      add("script_guide_programs", 1);
    }
    for (int level : List.of(15, 30, 45, 65)) {
      var event = actions.get("Event_Destruction_2015_" + level, "Sector01",
          "Anniversary_Object_Order", "Order_Clear");
      require(event != null && event.rows().equals(List.of(108659L, 108665L))
          && event.nanos() == 3_200_000_000L, "invalid event object");
      add("script_event_programs", 1);
    }
    require(StageActionCatalog.resolve(connection, "Action/Object/Region01/Tutorial_NpcCheck.xml",
        "Tutorial_NpcPopUp01", "SelfDestroy") == null, "self-loop accepted");
    require(StageActionCatalog.resolve(connection, "Action/Npc/Tutorial/Tutorial_GuideView.xml",
        guide, "not_declared") == null, "unknown sequence accepted");
    add("script_programs", actions.size());
    rejectScriptDrift();
  }

  private void rejectScriptDrift() throws Exception {
    var cases = List.of(
        "UPDATE temp.ActionInfo SET PlayTime='0' WHERE row_id=103019",
        "UPDATE temp.ActionInfo SET PlayTime='0.0000000001' WHERE row_id=103019",
        "UPDATE temp.ActionInfo SET PlayTime='NaN' WHERE row_id=103019",
        "UPDATE temp.ActionInfo SET PlayTime='-0.2' WHERE row_id=103025",
        "UPDATE temp.ActionInfo SET NextActionId='TutorialMove_SC2_01' WHERE row_id=103019",
        "UPDATE temp.ActionInfo SET SpeedDependency='MOVE_SPEED' WHERE row_id=103019",
        "UPDATE temp.ActionInfo SET ActionType='ALL' WHERE row_id=103025",
        "UPDATE temp.ActionInfo SET src_file='Action/Other.xml' WHERE row_id=103025",
        "INSERT INTO temp.ActionInfo SELECT * FROM temp.ActionInfo WHERE row_id=103025");
    try (var change = connection.createStatement()) {
      for (String intervention : cases) {
        change.execute("SAVEPOINT script_intervention");
        try {
          require(change.executeUpdate(intervention) == 1, "inconclusive action intervention");
          var result = StageActionCatalog.resolve(connection, "Action/Npc/Tutorial/Tutorial_GuideView.xml",
              "Tutorial_GuideView", "TutorialMove_SC2_01");
          require(result == null, "accepted modified script: " + intervention);
          add("script_negative", 1);
        } finally {
          change.execute("ROLLBACK TO script_intervention");
          change.execute("RELEASE script_intervention");
        }
      }
    }
  }

  private void report(Path output) throws Exception {
    try (var file = Files.newBufferedWriter(output.resolve("counts.tsv"))) {
      for (var entry : counts.entrySet()) {
        file.write(entry.getKey() + "\t" + entry.getValue() + "\n");
      }
    }
    System.out.println("STAGE_CORPUS " + counts);
  }

  private void sample(String name, long value) throws IOException {
    require(value > 0, "non-positive clock sample for " + name);
    samples.write(name + "\t" + value + "\n");
  }

  private void add(String key, long n) {
    counts.merge(key, n, Math::addExact);
  }

  static void require(boolean valid, String detail) {
    if (!valid) {
      throw new AssertionError(detail);
    }
  }

  private void documents(Path output) throws Exception {
    try (var manifest = Files.newBufferedWriter(output.resolve("parsed.tsv"))) {
      for (var source : catalog.sources()) {
        String digest = StageCorpusFingerprint.compute(catalog, source);
        manifest.write(String.join("\t", source.path(), source.encoding(), source.sha256(),
            source.family(), Integer.toString(source.records()), digest) + "\n");
        add("xml", 1);
      }
    }
    add("directories", catalog.directoryCount());
    add("ambiguous_ids", catalog.ambiguousIds().size());
    add("auxiliary", catalog.references().auxiliary().size());
    for (String id : catalog.ambiguousIds()) {
      try {
        dao.sectors(id);
        throw new AssertionError("Silently selected ambiguous StageId");
      } catch (IllegalArgumentException expected) {
        require(expected.getMessage().contains(id), "wrong ambiguity");
      }
    }
  }

  private void references() {
    var refs = catalog.references();
    add("binary_ids", refs.binary().size());
    add("difficulty_settings", refs.difficulties().size());
    add("time_refs", refs.times().size());
    add("gold_refs", refs.gold().size());
    var ids = new java.util.HashSet<String>();
    catalog.records().forEach(graph -> ids.add(graph.id()));
    add("unique_ids", ids.size());
    for (var id : refs.binary().keySet()) {
      add(ids.contains(id) ? "binary_linked" : "binary_only", 1);
    }
    for (var entry : refs.times().keySet()) {
      if (catalog.sector(entry.stage(), entry.sector()) == null) {
        add("orphan_time_refs", 1);
      }
    }
    var maze = refs.maze();
    require(maze != null && !maze.branches().isEmpty(), "no maze candidates");
    add("maze_branches", maze.branches().size());
    add("maze_steps", maze.steps().size());
    var rng = new Random(1459);
    for (var step : maze.steps().stream().sorted().toList()) {
      var branch = maze.draw(step, rng);
      require(catalog.sector(branch.sourceStage(), branch.boss()) != null, "missing maze boss");
      require(branch.available().stream().noneMatch(branch.excluded()::contains), "excluded maze sector");
    }
  }

  private void mazeRoutes() throws Exception {
    var maze = catalog.references().maze();
    var rules = maze.rules();
    add("maze_rules", rules.ranks().size());
    add("maze_kinds", rules.kinds().size());
    var points = new java.util.HashSet<String>();
    for (var rank : rules.ranks().values()) {
      require(rank.points() != null && rank.points().value() > 0, "unresolved maze point");
      points.add(rank.points().item());
      if (rank.cost() > 0 && rank.cost() != rank.points().value()) {
        add("maze_cost_differs_from_reward", 1);
      }
    }
    add("maze_point_items", points.size());
    var random = new Random(1459);
    var keys = maze.steps().stream().sorted().toList();
    for (int index = 0; index < maze.branches().size(); index++) {
      int step = keys.get(index % keys.size());
      long start = System.nanoTime();
      var route = dao.verifiedMazeBranch(connection, step, index);
      sample("maze_route_verification", System.nanoTime() - start);
      var branch = maze.branches().get(index);
      require(route.requirements().equals(rules.levels().get(step)), "maze ticket mismatch");
      require(branch.boss().equals(route.next(maze.openingPoints(), random).id()), "maze boss gate");
      require(branch.available().contains(route.next(maze.openingPoints() - 1, random).id()), "early boss");
      require(route.choices().stream().noneMatch(area -> branch.excluded().contains(area.id())), "excluded");
      long limit = maze.seconds() * 1_000_000_000L;
      require(route.rewardRate(limit) == 1 && route.rewardRate(limit + 1) == rules.timeoutRate(), "maze time");
      add("maze_scene_choices", route.choices().size());
      add("maze_excluded", branch.excluded().size());
    }
    mazeRolls(maze, random);
  }

  private void mazeRolls(StageReferences.Maze maze, Random random) throws Exception {
    var rules = maze.rules();
    for (int invalid : new int[] {0, 101, 1000, 1021}) {
      try {
        dao.verifiedMazeBranch(connection, invalid, 0);
        throw new AssertionError("invented maze step");
      } catch (IllegalArgumentException expected) {
        add("maze_rejected_steps", 1);
      }
    }
    for (var key : maze.steps()) {
      require(!rules.levels().get(key).items().isEmpty(), "missing ticket requirement");
      var group = rules.drawGroup(random);
      int spent = 0;
      for (var draw : group) {
        require(draw.rank().cost() > 0 && draw.rank().weight() > 0, "invalid sampled rank");
        require(rules.buffs().containsAll(draw.buffs()), "unregistered maze buff");
        spent = Math.addExact(spent, draw.rank().cost());
      }
      require(rules.budget().contains(spent), "maze budget");
      add("maze_budget_draws", 1);
    }
  }

  private void timedMissions() {
    var missions = catalog.references().missions();
    require(missions.xmlRows() > 0 && missions.binaryRows() == missions.xmlRows(), "mission input coverage");
    add("timed_mission_xml", missions.xmlRows());
    add("timed_mission_sdb", missions.binaryRows());
    for (var rule : missions.rules().values()) {
      var gate = rule.condition();
      long limit = java.util.concurrent.TimeUnit.HOURS.toNanos(gate.hours());
      require(!gate.inWindow(-1) && gate.inWindow(0) && gate.inWindow(limit - 1)
          && !gate.inWindow(limit), "mission deadline");
      require(gate.eligible(gate.minimumLevel()) && gate.eligible(gate.maximumLevel())
          && !gate.eligible(gate.minimumLevel() - 1) && !gate.eligible(gate.maximumLevel() + 1), "mission level");
      add("timed_mission_edges", rule.next().size());
      add("timed_mission_buffs", rule.buffs().size());
      add("timed_mission_items", rule.items().size());
      if (!rule.next().isEmpty()) {
        var next = missions.eligibleNext(rule.id(), gate.minimumLevel());
        require(!next.isEmpty() && next.stream().allMatch(row -> rule.next().contains(row.id())), "mission edge");
      }
      for (String stage : gate.stages()) {
        var graph = catalog.stage(stage);
        require(gate.matchesStage(gate.mission(), graph, null, gate.maximumLevel(), 0), "missing mission stage");
        require(!gate.matchesStage(gate.mission(), graph, null, gate.maximumLevel(), limit), "late mission stage");
        add("timed_exact_stage_refs", 1);
      }
      if (!gate.tabs().isEmpty()) {
        var example = catalog.records().getFirst();
        require(!gate.matchesStage(gate.mission(), example, null, gate.maximumLevel(), 0), "invented tab");
        require(gate.matchesStage(gate.mission(), example, gate.tabs().getFirst(), gate.maximumLevel(), 0),
            "confirmed tab gate");
        add("timed_tab_refs", gate.tabs().size());
      }
    }
  }

  private void stage(StageGraph stage) throws Exception {
    add("stages", 1);
    add("sectors", stage.sectors().size());
    add("links", stage.links().size());
    boolean unique = !catalog.ambiguousIds().contains(stage.id());
    if (unique) {
      require(dao.startingSector(stage.id()).equals(stage.start()), "wrong starting sector");
      require(dao.sectors(stage.id()).equals(List.copyOf(stage.sectors().keySet())), "sector order");
    }
    if (stage.sectors().isEmpty()) {
      add("no_sectors", 1);
    }
    if (stage.timeAttackSeconds() > 0) {
      var clock = new StageWaveEngine(stage, stage.start());
      long end = stage.timeAttackSeconds() * 1_000_000_000L;
      require(clock.overtimeDecrease(end) == 0 && clock.overtimeDecrease(end + 1) == stage.overtimeDropDecrease(),
          "confused map timeout and day-long missions");
      add("timed_maps", 1);
    }
    for (var area : stage.sectors().values()) {
      if (unique) {
        initialTable(stage, area);
        portals(stage, area);
        locationEvents(stage, area);
      }
      for (var pop : area.initial()) {
        initial(pop);
      }
      triggers(stage, area);
    }
  }

  private void locationEvents(StageGraph stage, StageGraph.Sector area) throws Exception {
    for (var event : area.locations()) {
      add("location_events", 1);
      double x = event.center().x();
      double z = event.center().z();
      long start = System.nanoTime();
      var actors = dao.verifiedLocation(connection, stage.id(), area.id(), event, x, z);
      sample("location_verification", System.nanoTime() - start);
      require(actors.size() == event.actors().size() && !actors.isEmpty(), "missing event actors");
      require(!event.contains(Double.NaN, z) && !event.contains(x, Double.POSITIVE_INFINITY), "nonfinite");
      require(dao.verifiedLocation(connection, stage.id(), area.id(), event, x + event.range().x(), z)
          .isEmpty(), "outside location");
      require(dao.verifiedLocation(connection, stage.id(), area.id(), event, x, z - event.range().z())
          .isEmpty(), "outside location Z");
      for (int i = 0; i < actors.size(); i++) {
        var data = WaveSpawner.buildCreateNpc(actors.get(i), i + 1, 77);
        var actor = NpcSpawnCodec.decodeCreateNpc(data).value();
        require(actor.ownerSerial() == 77 && actor.npcId().equals(event.actors().get(i).npc()), "event owner");
        add("location_actor_frames", 1);
      }
    }
  }

  private void initialTable(StageGraph stage, StageGraph.Sector area) throws Exception {
    String id = stage.id();
    long start = System.nanoTime();
    var rows = dao.verifiedInitial(connection, id, area.id());
    sample("initial_registration", System.nanoTime() - start);
    require(dao.bossSector(id, area.id()) == area.boss(), "boss-sector mismatch");
    var npcs = dao.baseNpcs(id, area.id());
    require(npcs.size() == rows.size(), "base actor count mismatch");
    for (int i = 0; i < rows.size(); i++) {
      require(rows.get(i).ordinal() == i && rows.get(i).npcId().equals(npcs.get(i)), "base actor mismatch");
    }
    add("registered_initial", rows.size());
    add("registered_sectors", 1);
    boolean usable = StageSegmentSynthesizer.canSynthesize(connection, dao, id, area.id());
    boolean fallback = StageSegmentSynthesizer.businessScene(catalog, id, area.id());
    require(fallback == (usable && stage.randomLimit() == 0), "unproven common-frame fallback");
    add(fallback ? "verified_scene_fallback" : "blocked_scene_fallback", 1);
    if (usable && stage.randomLimit() > 0) {
      add("waiting_for_random_route", 1);
    }
    if (!rows.isEmpty()) {
      require(usable, "nonempty sector excluded");
    } else {
      add("empty_initial", 1);
      if (usable) {
        add("wave_only_entry", 1);
        var plan = StageSegmentSynthesizer.sectorTransfer(connection, dao, id, area.id());
        require(plan != null && plan.popCount() == 0, "wave-only transfer rejected");
      }
    }
    add(usable ? "usable_registered_sectors" : "unusable_registered_sectors", 1);
  }

  private void sceneFallback() {
    require(StageSegmentSynthesizer.businessScene(catalog, "Ep01Stage01", null), "first-play entry lost");
    require(!StageSegmentSynthesizer.requiresCapturedScene("Ep01Stage01"), "positive scene rejected");
    require(!StageSegmentSynthesizer.businessScene(catalog, "Ep01Stage01", "Missing"), "invented sector");
    require(!StageSegmentSynthesizer.businessScene(catalog, "NotRegistered", "Sector01"), "invented stage");
    require(!StageSegmentSynthesizer.businessScene(catalog, "ParalleMaze_Rank", "Sector01"), "invented maze");
    require(StageSegmentSynthesizer.requiresCapturedScene("NotRegistered"), "unbound legacy entry");
    for (var id : catalog.ambiguousIds()) {
      require(!StageSegmentSynthesizer.businessScene(catalog, id, "Sector01"), "ambiguous fallback");
    }
  }

  private void initial(StageGraph.Population pop) throws Exception {
    int serial = Math.addExact(1, pop.ordinal());
    int owner = Integer.MAX_VALUE;
    long start = System.nanoTime();
    var packet = StageBusinessFrames.buildPopPacket(pop.ordinal(), serial, owner);
    var decoded = NpcSpawnCodec.decodeCreatePopInfoNpc(packet.body()).value();
    sample("initial_encode_decode", System.nanoTime() - start);
    require(packet.opcode() == 0xF704 && decoded.index() == pop.ordinal()
        && decoded.serial() == serial && decoded.stageMasterSerial() == owner, "initial wire mismatch");
    require(Arrays.equals(packet.body(), NpcSpawnCodec.encode(decoded)), "initial bytes mismatch");
    add("initial_frames", 1);
    if (pop.repeatedTransform()) {
      add("repeated_initial_transform", 1);
    }
    if (pop.position() == null) {
      add("nonstandard_initial_position", 1);
    }
  }

  private void portals(StageGraph stage, StageGraph.Sector area) {
    var sector = WarpGateTable.sector(stage.id(), area.id());
    if (area.centerY() == null) {
      require(sector == null && area.gates().isEmpty(), "ungrounded portal");
      return;
    }
    require(sector != null && sector.gates.size() == area.gates().size(), "gate table mismatch");
    for (var gate : area.gates().values()) {
      var actual = WarpGateTable.spawn(stage.id(), area.id(), gate.id());
      var expected = StagePortals.spawn(area, gate.id(), margin);
      require(Arrays.equals(actual, expected), "gate spawn mismatch");
      add("verified_gates", 1);
      var target = dao.destination(stage.id(), area.id(), gate.id());
      if (target != null) {
        var end = new StageGraph.Endpoint(target.stageId(), target.sectorId(), target.gateId());
        require(StagePortals.contains(stage, end), "dangling destination");
        add("unambiguous_transfers", 1);
      }
    }
  }

  private void triggers(StageGraph stage, StageGraph.Sector area) throws Exception {
    var deps = area.dependencies();
    add("blocked_dag_triggers", deps.blocked().size());
    add("orphan_destroyed_ids", deps.missingDestroyedIds().size());
    long confirmed = deps.edges().stream()
        .filter(edge -> edge.source() == WaveDependencies.Source.LOCATION && !edge.killCounter()).count();
    add("location_destroyed_edges", confirmed);
    add("orphans_without_location_graph", deps.missingDestroyedIds().size() + confirmed);
    add("orphan_kill_ids", deps.missingKillIds().size());
    verifySequence(area);
    int scheduled = deps.layers().stream().mapToInt(List::size).sum();
    require(scheduled + deps.blocked().size() == area.triggers().size(), "lost DAG nodes");
    for (var trigger : area.triggers().values()) {
      var key = trigger.key();
      long start = System.nanoTime();
      var group = dao.waveGroup(stage.id(), area.id(), key.group(), key.info());
      sample("wave_lookup", System.nanoTime() - start);
      require(group != null && group.trigger == trigger, "incorrect wave subindex");
      add("triggers", 1);
      if (key.info() == 0) {
        add("groups", 1);
      }
      for (int pool = 0; pool < trigger.pools().size(); pool++) {
        var selected = group.pools.get(pool);
        var original = trigger.pools().get(pool);
        require(selected.size() == original.population().size(), "pool size mismatch");
        add("pools", 1);
        for (int i = 0; i < selected.size(); i++) {
          var npc = selected.get(i);
          require(Double.compare(npc.rate, original.weight()) == 0, "pool weight mismatch");
          wave(stage, npc, original.population().get(i));
        }
      }
    }
  }

  private void verifySequence(StageGraph.Sector area) {
    var deps = area.dependencies();
    var order = new HashMap<StageGraph.Key, Integer>();
    for (int step = 0; step < deps.layers().size(); step++) {
      for (var key : deps.layers().get(step)) {
        require(order.putIfAbsent(key, step) == null && !deps.blocked().contains(key), "duplicate DAG node");
      }
    }
    for (var edge : deps.edges()) {
      if (edge.source() != WaveDependencies.Source.SEQUENCE) {
        continue;
      }
      add("sequence_edges", 1);
      require(edge.producer().group() == edge.consumer().group()
          && edge.producer().info() + 1 == edge.consumer().info(), "invalid subtrigger ordering");
      if (!deps.blocked().contains(edge.consumer())) {
        require(order.containsKey(edge.producer()) && order.get(edge.producer()) < order.get(edge.consumer()),
            "out-of-order subtrigger");
      }
    }
  }

  private void wave(StageGraph stage, WaveSpawner.WaveNpc npc, StageGraph.Population original)
      throws Exception {
    int serial = 1 + original.ordinal();
    int owner = Integer.MAX_VALUE;
    long start = System.nanoTime();
    byte[] body = WaveSpawner.buildCreateNpc(npc, serial, owner);
    var decoded = NpcSpawnCodec.decodeCreateNpc(body).value();
    sample("wave_encode_decode", System.nanoTime() - start);
    require(decoded.npcId().equals(original.npc()) && decoded.defaultActionId().equals(original.action())
        && decoded.teamId().equals(original.team()) && decoded.locationId().equals(original.location())
        && decoded.serial() == serial && decoded.ownerSerial() == owner, "named actor identity mismatch");
    var direction = original.direction();
    require(decoded.direction().equals(new NpcSpawnCodec.Vec3(
        (float) direction.x(), (float) direction.y(), (float) direction.z())), "named actor direction");
    var position = original.position();
    require(decoded.position().equals(new NpcSpawnCodec.Vec2((float) position.x(), (float) position.z())),
        "named actor position");
    require(decoded.flags().stageObject() == stage.stageObjects().contains(npc.npcId)
        && decoded.flags().stageFailObject() == stage.defendedObjects().containsKey(npc.npcId),
        "actor escort flags");
    require(Arrays.equals(body, NpcSpawnCodec.encode(decoded)), "named actor bytes mismatch");
    add("wave_frames", 1);
  }

  private void rejectDrift() throws Exception {
    var example = catalog.records().stream().filter(stage -> !catalog.ambiguousIds().contains(stage.id()))
        .filter(stage -> stage.sectors().values().stream().anyMatch(area -> !area.initial().isEmpty()))
        .findFirst().orElseThrow();
    var sector = example.sectors().values().stream().filter(s -> !s.initial().isEmpty()).findFirst().orElseThrow();
    try (var mutate = connection.createStatement()) {
      var changes = List.of("NpcId='invalid-actor'", "DefaultActionId='wrong-script'", "_ordinal=NULL",
          "Direction='(0,0,0)'", "Position='(unknown)'", "LocationId='wrong-spot'", "TeamId='wrong-team'");
      for (String change : changes) {
        mutate.execute("SAVEPOINT isolated_drift");
        mutate.executeUpdate("UPDATE temp.PopInfo SET " + change + " WHERE _ordinal='0'");
        try {
          dao.verifiedInitial(connection, example.id(), sector.id());
          throw new AssertionError("initial registry drift accepted: " + change);
        } catch (IllegalStateException expected) {
          require(expected.getMessage().contains("actor mismatch"), "wrong registry rejection");
          add("registration_negative", 1);
        } finally {
          mutate.execute("ROLLBACK TO isolated_drift");
          mutate.execute("RELEASE isolated_drift");
        }
      }
      mutate.executeUpdate("UPDATE temp.Sector SET SectorPath='invalid-scene'");
      try {
        dao.verifiedInitial(connection, example.id(), sector.id());
        throw new AssertionError("scene drift accepted");
      } catch (IllegalStateException expected) {
        require(expected.getMessage().contains("Scene mismatch"), "wrong scene rejection");
        add("registration_negative", 1);
      }
    }
  }
}
