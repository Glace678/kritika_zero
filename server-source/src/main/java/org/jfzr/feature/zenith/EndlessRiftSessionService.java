/*
 * 【模块职责】管理有状态的无尽裂隙闯关会话，集成 WFC+AC-3 连通地牢拓扑与 Fisher 自然梯度首领自适应。
 * 【上游入口与下游输出】直接调用 RiftPreview.generateTopology 与 FisherPolicy，输出房间导航与楼层奖励。
 * 【线程模型与不变量】每个会话按 characterId 独立隔离并加同步锁，楼层拓扑保持全连通且熵不低于下界。
 * 【安全修改指南（供人类与轻量 AI 阅读）】楼层推进须经合法房间连通校验，严禁跳层或无种子随机。
 */
package org.jfzr.feature.zenith;

import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.pvp.arena.FisherPolicy;
import org.jfzr.stage.RiftPreview;

public final class EndlessRiftSessionService {
  private static final int GRID = 6;
  private static final int[] DIR_DR = {-1, 0, 1, 0};
  private static final int[] DIR_DC = {0, 1, 0, -1};

  public record RiftFloorState(
      long characterId,
      long seed,
      int floor,
      int currentCell,
      int bossCell,
      byte[] doorMasks,
      double[] bossPolicy,
      double bossEntropy,
      boolean floorCleared) {}

  private static final class MutableSession {
    final long characterId;
    final long seed;
    final SplittableRandom floorRng;
    final FisherPolicy bossPolicy = new FisherPolicy();
    int floor;
    int currentCell;
    int bossCell;
    byte[] doorMasks;
    double lastEntropy = Math.log(3.0);
    boolean cleared;

    MutableSession(long characterId, long seed) {
      this.characterId = characterId;
      this.seed = seed;
      this.floorRng = new SplittableRandom(seed);
      advanceFloorLocked();
    }

    void advanceFloorLocked() {
      this.floor++;
      this.doorMasks = RiftPreview.generateTopology(floorRng.nextLong());
      this.currentCell = 0;
      this.bossCell = GRID * GRID - 1;
      this.cleared = false;
    }

    RiftFloorState snapshot() {
      return new RiftFloorState(
          characterId, seed, floor, currentCell, bossCell,
          doorMasks.clone(), bossPolicy.current(), lastEntropy, cleared);
    }
  }

  private final Map<Long, MutableSession> sessions = new ConcurrentHashMap<>();

  public RiftFloorState startRun(long characterId, long seed) {
    MutableSession s = new MutableSession(characterId, seed);
    sessions.put(characterId, s);
    return s.snapshot();
  }

  public RiftFloorState moveDirection(long characterId, int dir) {
    MutableSession s = require(characterId);
    synchronized (s) {
      if (dir < 0 || dir > 3 || (s.doorMasks[s.currentCell] & (1 << dir)) == 0) {
        throw new IllegalArgumentException("Door closed in direction " + dir);
      }
      int r = s.currentCell / GRID + DIR_DR[dir];
      int c = s.currentCell % GRID + DIR_DC[dir];
      s.currentCell = r * GRID + c;
      return s.snapshot();
    }
  }

  public RiftFloorState observePlayerDodgeAndAdvance(long characterId, int dodgeLane, boolean bossDefeated) {
    MutableSession s = require(characterId);
    synchronized (s) {
      FisherPolicy.Update u = s.bossPolicy.observe(dodgeLane);
      s.lastEntropy = u.entropy();
      if (bossDefeated) {
        s.cleared = true;
        s.advanceFloorLocked();
      }
      return s.snapshot();
    }
  }

  private MutableSession require(long characterId) {
    MutableSession s = sessions.get(characterId);
    if (s == null) {
      throw new IllegalStateException("No active rift run for character " + characterId);
    }
    return s;
  }
}
