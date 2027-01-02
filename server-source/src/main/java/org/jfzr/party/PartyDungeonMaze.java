// 【职责】保留一次组队迷宫的路线、已确定积分、扇区与奖励状态。
// 【输入输出】副本同步器持锁更新，向既有 PartyDungeonSync.MazeRunSnapshot 返回原字段。
// 【不变量】首领门槛、候选扇区顺序、加成列表以及原版奖励倍率不变。
// 【复核】重连、过图和结算都读取同一次运行的状态，不跨队伍复用。

package org.jfzr.party;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.party.PartyDungeonSync.MazeRunSnapshot;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageGraph;

final class PartyDungeonMaze {
  final ParallelMazeRules.Route route;
  final long startedAtMs;
  int currentStageIndex;
  String currentSectorId;
  int stageHashByParallelMaze;
  int confirmedPoints;
  final List<String> selectedBuffs = new ArrayList<>();
  boolean bossClearedObserved;
  boolean cleared;
  double rewardRate = 1.0;

  PartyDungeonMaze(
      ParallelMazeRules.Route route,
      int initialStageHash,
      String initialSectorId,
      List<String> initialBuffs,
      long startedAtMs) {
    this.route = route;
    this.stageHashByParallelMaze = initialStageHash;
    this.currentSectorId = initialSectorId;
    this.startedAtMs = startedAtMs;
    if (initialBuffs != null) {
      this.selectedBuffs.addAll(initialBuffs);
    }
  }

  MazeRunSnapshot snapshot(PartyDungeonRun run) {
    boolean bossUnlocked = confirmedPoints >= route.maze().openingPoints();
    List<String> candidates = bossUnlocked
        ? List.of(route.boss().id())
        : route.choices().stream().map(StageGraph.Sector::id).toList();
    return new MazeRunSnapshot(
        run.runId,
        run.partySerial,
        route.maze().id(),
        route.stage(),
        route.step(),
        currentStageIndex,
        currentSectorId,
        stageHashByParallelMaze,
        confirmedPoints,
        route.maze().openingPoints(),
        bossUnlocked,
        List.copyOf(selectedBuffs),
        candidates,
        startedAtMs,
        run.completed,
        cleared,
        rewardRate);
  }
}
