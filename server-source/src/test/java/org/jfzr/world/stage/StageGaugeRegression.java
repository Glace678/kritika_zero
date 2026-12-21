/* 【模块职责】覆盖新房韧性表复用的换根、换库、改表、禁用、数据损坏与并发隔离。
 * 【上游入口与下游输出】UniversalStageRegression 创建极小合成库与 XML，通过公开注册和快照接口验证。
 * 【线程模型与不变量】每工位独立引擎，刻意复用相同 NPC 名和序列；各房独立读写并验证完整数值。
 * 【安全修改指南（供人类与轻量 AI 阅读）】只写调用者新建的临时目录；不得对运行时资源或共享数据库改表。
 */

package org.jfzr.world.stage;

import static org.jfzr.world.stage.UniversalStageRegression.require;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.data.Database;

final class StageGaugeRegression {
  private static final SoloBalance SOLO = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
  private static final NpcCombatStatsResolver.Stats STATS = new NpcCombatStatsResolver.Stats(
      3000, new DamageFormulaEngine.Actor(1, false, "NORMAL", Map.of()));

  static void run(Path output, BiConsumer<String, Integer> count) throws Exception {
    Path base = Files.createTempDirectory(output, "gauge-");
    Path left = root(base.resolve("left"), 500);
    Path right = root(base.resolve("right"), 600);
    try (var first = new Database(base.resolve("a.db").toString(), SOLO);
        var second = new Database(base.resolve("b.db").toString(), SOLO);
        var off = new Database(base.resolve("c.db").toString())) {
      tables(first, "base");
      tables(second, "other");
      var engine = new ToughnessEngine();
      opening(engine, first, left, false, 500);
      long previous = engine.beginSchedule();
      require(previous >= 0 && engine.sameGeneration(previous), "test generation");
      opening(engine, second, left, false, 700);
      require(!engine.sameGeneration(previous), "reused schedule after switching database");
      opening(engine, first, right, false, 600);
      opening(engine, first, left, true, 1000);
      opening(engine, first, left, false, 500);
      count.accept("gauge_transitions", 5);
      disabled(engine, first, off, base);
      count.accept("gauge_disabled_or_invalid", 3);
      replace(engine, first, left);
      count.accept("gauge_definition_changes", 4);
      parallel(first, second, left, right, count);
      require(first.openLeaseCounts()[0] == 0 && second.openLeaseCounts()[0] == 0, "gauge SQL lease leak");
    }
  }

  private static Path root(Path base, int maximum) throws Exception {
    var folder = Files.createDirectories(base.resolve("Common/Database"));
    Files.writeString(folder.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<rows><item><key value=\"1\"/><value value=\"100\"/></item></rows>");
    Files.writeString(folder.resolve("ArmorGaugeInfo.xml"), "<rows><Id value=\"A\"/></rows>");
    Files.writeString(folder.resolve("ToughnessGaugeInfo.xml"), "<rows><ToughnessGaugeInfo/></rows>");
    definition(folder.resolve("base.xml"), maximum);
    definition(folder.resolve("other.xml"), maximum + 200);
    return base;
  }

  private static void definition(Path path, int maximum) throws Exception {
    Files.writeString(path, """
        <rows><item type="Fixture::Npc"><Id value="Local"/><DefaultStatus>
        <item><key value="UseThoughnessGauge"/><value value="true"/></item>
        <item><key value="MaxToughnessGauge"/><value value="%d"/></item>
        <item><key value="Difficult_HARD_Tg_MaxGaugeRate"/><value value="2"/></item>
        </DefaultStatus></item></rows>
        """.formatted(maximum));
  }

  private static void tables(Database db, String source) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE Npc(Id TEXT, src_file TEXT, _parent_type TEXT)");
      sql.execute("CREATE TABLE NamedNpc(Id TEXT, src_file TEXT, BaseNpcId TEXT)");
      try (var row = connection.prepareStatement("INSERT INTO Npc VALUES ('Local', ?, '')")) {
        row.setString(1, source + ".xml");
        require(row.executeUpdate() == 1, "fixture definition");
      }
    }
  }

  private static void opening(ToughnessEngine engine, Database db, Path root, boolean hard, int expected) {
    engine.configure(db, root, hard ? "HARD" : "NORMAL");
    require(engine.enabled() && engine.snapshot(1, System.nanoTime()) == null, "inherited previous target");
    engine.register(1, "Local", STATS);
    var value = engine.snapshot(1, System.nanoTime());
    require(value != null && value.nativeGauge() && value.maximum() == expected && value.current() == expected,
        "wrong database, root or difficulty");
  }

  private static void disabled(ToughnessEngine engine, Database db, Database off, Path base) {
    engine.configure(off, base, "NORMAL", SingleplayerBalanceProfile.DEFAULT_PHASE4);
    require(!engine.enabled() && engine.snapshot(1, System.nanoTime()) == null,
        "vanilla database inherited gauge");
    engine.configure(db, base, "NORMAL", SingleplayerBalanceProfile.VANILLA);
    require(!engine.enabled(), "vanilla profile inherited gauge");
    opening(engine, db, base.resolve("left"), false, 500);
    try {
      engine.configure(db, base, "NORMAL");
      throw new AssertionError("missing gauge root accepted");
    } catch (IllegalStateException expected) {
      require(!engine.enabled() && engine.snapshot(1, System.nanoTime()) == null, "kept invalidated catalog");
    }
  }

  private static void replace(ToughnessEngine engine, Database db, Path root) throws Exception {
    Path file = root.resolve("Common/Database/base.xml");
    var time = Files.getLastModifiedTime(file);
    var size = Files.size(file);
    definition(file, 510);
    Files.setLastModifiedTime(file, time);
    require(Files.size(file) == size && Files.getLastModifiedTime(file).equals(time), "fixture timestamps");
    opening(engine, db, root, false, 510);
    Files.writeString(file, "<bad>");
    engine.configure(db, root, "NORMAL");
    try {
      engine.register(1, "Local", STATS);
      throw new AssertionError("corrupted XML served previous definition");
    } catch (IllegalStateException expected) {
      require(engine.snapshot(1, System.nanoTime()) == null, "partially registered actor");
    }
    definition(file, 500);
    opening(engine, db, root, false, 500);
    try (var connection = db.open(); var sql = connection.createStatement()) {
      require(sql.executeUpdate("UPDATE Npc SET src_file='other.xml'") == 1, "fixture route");
      opening(engine, db, root, false, 700);
      require(sql.executeUpdate("UPDATE Npc SET src_file='base.xml'") == 1, "fixture restore");
    }
    opening(engine, db, root, false, 500);
  }

  private static void parallel(Database first, Database second, Path left, Path right,
      BiConsumer<String, Integer> count) throws Exception {
    var jobs = new ArrayList<Callable<Integer>>();
    for (int id = 0; id < 8; id++) {
      int worker = id;
      jobs.add(() -> writer(worker, first, second, left, right));
    }
    try (var pool = Executors.newFixedThreadPool(4)) {
      var results = pool.invokeAll(jobs, 45, TimeUnit.SECONDS);
      for (var result : results) {
        count.accept("gauge_concurrent_rooms", result.get());
      }
    }
  }

  private static int writer(int worker, Database first, Database second, Path left, Path right) {
    var engine = new ToughnessEngine();
    int cycles = 12;
    for (int i = 0; i < cycles; i++) {
      int key = (worker + i) % 8;
      boolean other = (key & 1) != 0;
      boolean alternate = (key & 2) != 0;
      boolean hard = (key & 4) != 0;
      int base = alternate ? 600 : 500;
      int maximum = base + (other ? 200 : 0);
      int expected = hard ? 2 * maximum : maximum;
      var target = other ? second : first;
      opening(engine, target, alternate ? right : left, hard, expected);
      var hit = new ToughnessEngine.Hit(1, 0, 1, 10, "", "", ToughnessEngine.HitType.BASIC, false);
      long now = System.nanoTime();
      require(engine.hit(1, hit, now) && !engine.hit(1, hit, now), "fresh room or replay identity");
      require(engine.snapshot(1, now).current() == expected - 100, "shared actor or hit state");
    }
    return cycles;
  }
}
