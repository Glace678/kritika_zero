/* 【模块职责】冷进程遍历原 Stage 语料并验证每个触发器真实进入 WaveSpawner。
 * 【上游入口与下游输出】由 GV79 采集器传入静态资源树、StageList 与新结果目录。
 * 【线程模型与不变量】只读静态资源；不启动服务、不写数据库、不认死亡事件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保留未满足的外部依赖，不擅自开启禁用关卡。
 */

package org.jfzr.world.stage;

import java.io.BufferedWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import org.jfzr.protocol.WaveSpawner;

public final class StageCatalogColdWitness {
  private StageCatalogColdWitness() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 3 && "--original-portals".equals(args[0])) {
      inspectOriginalPortals(UniversalStageCatalog.load(Path.of(args[1]), Path.of(args[2])));
      return;
    }
    if (args.length == 2 && "--registration".equals(args[0])) {
      describeRegistration(Path.of(args[1]));
      return;
    }
    System.setProperty("jfzr.stageListDb", args[1]);
    var allocator = args.length == 4 && args[3].equals("--allocations")
        ? java.lang.management.ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class)
        : null;
    long before = allocator == null ? 0 : allocator.getTotalThreadAllocatedBytes();
    long started = System.nanoTime();
    WaveSpawner.bindResourceRoot(args[0]);
    long catalogNanos = System.nanoTime() - started;
    var view = WaveSpawner.view();
    if (allocator != null) {
      long after = allocator.getTotalThreadAllocatedBytes();
      if (before < 0 || after < before) {
        throw new IllegalStateException("Cannot measure this JVM allocation counter");
      }
      System.out.println("stage_catalog_total_allocated_bytes=" + (after - before));
      System.out.println("stage_catalog_ready_ns=" + catalogNanos);
    }
    var folder = Path.of(args[2]);
    manifests(folder, view.catalog());
    projections(folder, view);
    inspectEmptyWaves(view.catalog());
    System.out.println("Stage catalog projection completed");
  }

  /** Original 1593 Stage corpus: named unpaired markers are not destinations or self-loops. */
  private static void inspectOriginalPortals(UniversalStageCatalog catalog) {
    var markers = new java.util.HashSet<String>();
    int paired = 0;
    for (var stage : catalog.records()) {
      for (var link : stage.links()) {
        if (link.endpoints().size() == 2) {
          paired++;
          continue;
        }
        var gate = link.endpoints().get(0);
        if (StagePortals.destination(stage, gate.sector(), gate.gate()) != null) {
          throw new AssertionError("fabricated destination for " + gate);
        }
        markers.add(gate.stage() + "/" + gate.sector() + "/" + gate.gate());
      }
    }
    var expected = java.util.Set.of("Rg07Stage31/Sector06/Warp02", "Rg07Stage42/Sector21/Warp02",
        "RgRd01_St05/Sector01/Warp01", "RgRd01_St06/Sector01/Warp01",
        "RgRd03_St05/Sector01/Warp01", "RgRd03_St06/Sector01/Warp01");
    if (paired != 1268 || !markers.equals(expected)) {
      throw new AssertionError("original portal declaration drift: pairs=" + paired + " unpaired=" + markers);
    }
    System.out.println("ORIGINAL_PORTALS pairs=" + paired + " named_unpaired=" + markers.size()
        + " stages=" + catalog.records().size() + " fabricated_destinations=0");
  }

  private static void describeRegistration(Path root) {
    var catalog = UniversalStageCatalog.load(root, null);
    String id = "SharedFixture";
    if (catalog.ambiguousIds().contains(id)) {
      try {
        catalog.stage(id);
      } catch (IllegalArgumentException expected) {
        System.out.println("AMBIGUOUS " + catalog.records().size());
        return;
      }
      throw new AssertionError("An unresolved ID returned a stage");
    }
    var selected = catalog.stage(id);
    System.out.println("SELECTED " + selected.source() + " " + selected.level());
  }

  private static void inspectEmptyWaves(UniversalStageCatalog catalog) {
    var dependencies = java.util.Collections.newSetFromMap(
        new java.util.IdentityHashMap<WaveDependencies, Boolean>());
    var rooms = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<StageListWaves, Boolean>());
    int xmlEmpty = 0;
    for (var stage : catalog.records()) {
      for (var area : stage.sectors().values()) {
        if (area.triggers().isEmpty()) {
          verifyEmpty(area.dependencies());
          dependencies.add(area.dependencies());
          xmlEmpty++;
        }
      }
    }
    int nativeEmpty = 0;
    int rawNoGroups = 0;
    int retainedFlags = 0;
    for (var stage : catalog.references().binary().values()) {
      for (var area : stage.graph().sectors().values()) {
        var rows = catalog.references().nativeWaves(stage.id(), area.id());
        var flags = area.groups().stream().map(StageListGraph.Group::flag).toList();
        if (!rows.ignoreSafety().equals(flags)) {
          throw new AssertionError("empty or nonempty wave group lost its flag");
        }
        retainedFlags += flags.size();
        if (rows.infos().isEmpty()) {
          verifyEmpty(rows.dependencies());
          dependencies.add(rows.dependencies());
          nativeEmpty++;
        }
        if (area.groups().isEmpty()) {
          rooms.add(rows);
          rawNoGroups++;
        }
      }
    }
    System.out.printf("EMPTY_WAVE_OBJECTS xml=%d native=%d dependencies=%d no_groups=%d rooms=%d flags=%d%n",
        xmlEmpty, nativeEmpty, dependencies.size(), rawNoGroups, rooms.size(), retainedFlags);
  }

  private static void verifyEmpty(WaveDependencies value) {
    if (!value.layers().isEmpty() || !value.edges().isEmpty() || !value.blocked().isEmpty()
        || !value.missingDestroyedIds().isEmpty() || !value.missingKillIds().isEmpty()) {
      throw new AssertionError("a room without triggers still had wave dependencies");
    }
  }

  private static void manifests(Path directory, UniversalStageCatalog catalog) throws Exception {
    try (var out = Files.newBufferedWriter(directory.resolve("parsed.tsv"))) {
      for (var row : catalog.sources()) {
        out.write(String.join("\t", row.path(), row.encoding(), row.sha256(), row.family(),
            Integer.toString(row.records()), StageCorpusFingerprint.compute(catalog, row)) + "\n");
      }
    }
    try (var out = Files.newBufferedWriter(directory.resolve("native.tsv"))) {
      for (var row : catalog.references().binary().entrySet()) {
        out.write(row.getKey() + "\t" + StageListFingerprint.compute(row.getValue()) + "\n");
      }
    }
  }

  private static void projections(Path directory, WaveSpawner.View view) throws Exception {
    try (var out = Files.newBufferedWriter(directory.resolve("projection.tsv"))) {
      for (var stage : view.catalog().records()) {
        for (var sector : stage.sectors().values()) {
          projection(out, view, stage, sector);
        }
      }
    }
  }

  private static void projection(
      BufferedWriter out, WaveSpawner.View view, StageGraph stage, StageGraph.Sector sector) throws Exception {
    for (var trigger : sector.triggers().values()) {
      var key = trigger.key();
      var actual = view.group(stage.id(), sector.id(), key.group(), key.info());
      verifyActors(trigger, actual);
      out.write(String.join("\t", stage.id(), sector.id(), Integer.toString(key.group()),
          Integer.toString(key.info()), Integer.toString(actual.pools.size())) + "\n");
    }
    for (var edge : sector.dependencies().edges()) {
      if (!edge.killCounter() && edge.source() == WaveDependencies.Source.EXTERNAL) {
        out.write(String.join("\t", "EXTERNAL", stage.id(), sector.id(),
            Integer.toString(edge.consumer().group()), Integer.toString(edge.consumer().info()),
            edge.npc()) + "\n");
      }
    }
  }

  private static void verifyActors(StageGraph.Trigger trigger, WaveSpawner.WaveGroup actual) {
    if (actual == null || actual.trigger != trigger || actual.pools.size() != trigger.pools().size()) {
      throw new IllegalStateException("Runtime projection differs from typed wave");
    }
    for (int index = 0; index < actual.pools.size(); index++) {
      var actors = trigger.pools().get(index).population();
      if (actual.pools.get(index).size() != actors.size()) {
        throw new IllegalStateException("Runtime actor population differs from typed wave");
      }
    }
  }
}
