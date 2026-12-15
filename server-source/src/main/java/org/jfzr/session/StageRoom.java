/*
 * 【模块职责】为一次房间生命期持有战斗、表现指标、波次执行器，杜绝跨人和跨局复用。
 * 【上游入口与下游输出】Session 换房时替换实例；0x59CB 路由和清场检查读取本房间的执行器。
 * 【线程模型与不变量】波次仅事件循环可写；战斗锁内只读波次的不可变快照，禁止反向锁序。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增转场时同步检查旧回调失效，跑 StageWaveRegression。
 */
package org.jfzr.session;

import org.jfzr.protocol.StageCombatState;
import org.jfzr.world.stage.StageTransferHistory;
import org.jfzr.world.stage.StageWaveRuntime;

/**
 * Strong ownership, not a process-wide table keyed by account, channel, or worker thread. Rooms can
 * outlive a single member when party support explicitly shares an instance.
 */
public final class StageRoom {
  private final StageTransferHistory transfers = new StageTransferHistory();

  public StageTransferHistory transfers() {
    return transfers;
  }

  private final StageWaveRuntime waves = new StageWaveRuntime();

  public StageWaveRuntime waves() {
    return waves;
  }

  private final StageCombatState combat = new StageCombatState();
  private final org.jfzr.balance.RunMetrics metrics = new org.jfzr.balance.RunMetrics();

  public org.jfzr.balance.RunMetrics metrics() {
    return metrics;
  }

  public StageCombatState combat() {
    return combat;
  }
}
