/*
 * 【模块职责】逐条检查正式关卡的限时、保护对象和死亡次数边界，并验证失败后的清场及重开隔离。
 * 【上游入口与下游输出】读取 UniversalStageCatalog，向原引擎注入合成边界事实；不伪称实机失败回城。
 * 【线程模型与不变量】并发快照保持命中与死亡一致；持有战斗锁的读者不得再等统计锁。
 * 【安全修改指南（供人类与轻量 AI 阅读）】条件变动必须核对原表阈值、临界前后和失败时的退出路径。
 */
package org.jfzr.world.stage;

import static org.jfzr.world.stage.UniversalStageRegression.require;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import org.jfzr.balance.RunMetrics;
import org.jfzr.world.stage.StageWaveEngine.Reason;

final class StageFailureRegression {
  private StageFailureRegression() {}

  static void run(UniversalStageCatalog catalog, BiConsumer<String, Long> add) throws Exception {
    int timed = 0;
    int protectedObjects = 0;
    int players = 0;
    for (var stage : catalog.records()) {
      for (var deadline : stage.sectorDeadlines().entrySet()) {
        var area = deadline.getKey();
        long nanos = deadline.getValue();
        require(stage.sectors().containsKey(area), "deadline references missing area");
        require(failure(stage, area, nanos - 1, 0, Map.of()) == Reason.READY, "early failure");
        require(failure(stage, area, nanos, 0, Map.of()) == Reason.DEADLINE, "accepted at limit");
        require(failure(stage, area, nanos + 1, 0, Map.of()) == Reason.DEADLINE, "accepted overtime");
        timed++;
      }
      var start = stage.start();
      for (var item : stage.defendedObjects().entrySet()) {
        var before = Map.of(item.getKey(), item.getValue() - 1);
        var atLimit = Map.of(item.getKey(), item.getValue());
        require(failure(stage, start, 0, 0, before) == Reason.READY, "early protected failure");
        require(failure(stage, start, 0, 0, atLimit) == Reason.PROTECTED_ACTOR, "ignored protected failure");
        protectedObjects++;
      }
      int limit = stage.fatalPlayerDeaths();
      if (limit > 0) {
        require(failure(stage, start, 0, limit - 1, Map.of()) == Reason.READY, "early player failure");
        require(failure(stage, start, 0, limit, Map.of()) == Reason.PLAYER_DEATHS, "ignored player failure");
        players++;
      }
    }
    require(timed == 27 && protectedObjects == 33 && players == 18, "failure definitions changed");
    add.accept("sector_deadlines", (long) timed);
    add.accept("protected_rules", (long) protectedObjects);
    add.accept("player_death_rules", (long) players);
    guard(catalog);
    snapshots();
  }

  private static Reason failure(
      StageGraph stage, String area, long elapsed, long died, Map<String, Integer> kills) {
    var facts = new StageWaveEngine.Facts(elapsed, 0, died, kills, false, Map.of());
    return new StageWaveEngine(stage, area).failure(facts);
  }

  private static void guard(UniversalStageCatalog catalog) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      var session = StageWaveRegression.session(channel, "Guild02_St03", "Sector01");
      var room = session.stageRoom();
      var waves = room.waves();
      var metrics = room.metrics();
      waves.bind(session, catalog, System.nanoTime());
      require(waves.needsClearCheck(session), "missing fail guard without waves");
      session.clearedSectors().add("Guild02_St03/Sector01");
      require(waves.mayTransfer(session, room.combat(), "Guild02_St03", "Sector01"), "before death");
      metrics.hitTaken(true);
      var reader = new FutureTask<Boolean>(() -> {
        synchronized (room.combat()) {
          return waves.blocksClear(session, Map.of()) && metrics.deathCount() == 1;
        }
      });
      synchronized (metrics) {
        Thread.ofPlatform().daemon().name("stage-death-guard").start(reader);
        require(reader.get(4, TimeUnit.SECONDS), "death count blocked while holding combat lock");
      }
      require(!waves.mayTransfer(session, room.combat(), "Guild02_St03", "Sector01"), "cleared after failure");
      room.transfers().resetRun(session);
      session.dungeonRunId("newly-opened");
      waves.bind(session, catalog, System.nanoTime());
      require(metrics.deathCount() == 0 && session.clearedSectors().isEmpty(), "failed run leaked on restart");
      session.currentStage("Wb01_St04");
      waves.bind(session, catalog, System.nanoTime() - TimeUnit.MINUTES.toNanos(5));
      require(waves.blocksClear(session, Map.of()), "hard timeout not blocking clear");
      require(!waves.mayTransfer(session, room.combat(), "Wb01_St04", "Sector01"), "late transfer");
      session.currentStage("Pop_Weekly_St04a_35");
      waves.bind(session, catalog, System.nanoTime());
      require(waves.blocksClear(session, Map.of("Pop_Trap_WyukiaCheck2", 1)), "lost protected object");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void snapshots() throws Exception {
    var counters = new RunMetrics();
    var weights = new RunMetrics.Weights(0.2, 0.3);
    var left = writer(counters);
    var right = writer(counters);
    for (int i = 0; i < 4000; i++) {
      var result = counters.snapshot(weights);
      require(result.hitsTaken() == result.deaths(), "inconsistent multi-field snapshot");
      require(counters.deathCount() >= result.deaths(), "counter publication reversed");
    }
    require(left.get(4, TimeUnit.SECONDS) + right.get(4, TimeUnit.SECONDS) == 4000, "writers stalled");
    var result = counters.snapshot(weights);
    require(result.hitsTaken() == 4000 && result.deaths() == 4000 && counters.deathCount() == 4000,
        "counter increments lost");
    counters.reset();
    require(counters.deathCount() == 0 && counters.snapshot(weights).hitsTaken() == 0, "reset publication");
    System.out.println("FAILURE_GUARDS thresholds=78 writes=4000 snapshots=4000 blocked_reads=0");
  }

  private static FutureTask<Integer> writer(RunMetrics counters) {
    var task = new FutureTask<Integer>(() -> {
      for (int i = 0; i < 2000; i++) {
        counters.hitTaken(true);
      }
      return 2000;
    });
    Thread.ofPlatform().daemon().name("stage-metrics-proof").start(task);
    return task;
  }
}
