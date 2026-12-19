/*
 * 【模块职责】将非战斗对象清理许可绑定到唯一房间时间线、序号和不可变原表动作链。
 * 【上游入口与下游输出】StageObjectTimeline 登记；StageCombatState 在当前房间写者线程再次核实身份及到期时刻。
 * 【线程模型与不变量】本房间事件循环单写；仅认可已登记的同一对象，不能从包或 NPC 名自行恢复许可。
 * 【安全修改指南（供人类与轻量 AI 阅读）】必须保留二次时间核验，并测试提前、换局与重放。
 */
package org.jfzr.world.stage;

import org.jfzr.session.Session;

public final class StageObjectPermit {
  private final StageObjectTimeline timeline;
  private final int serial;
  private final StageActionCatalog.Program program;
  private final long started;

  StageObjectPermit(StageObjectTimeline timeline, int serial, StageActionCatalog.Program program, long started) {
    this.timeline = timeline;
    this.serial = serial;
    this.program = program;
    this.started = started;
  }

  public int serial() {
    return serial;
  }

  public String npc() {
    return program.npc();
  }

  long remaining(long now) {
    return program.nanos() - (now - started);
  }

  public boolean authorizes(Session session) {
    return timeline.current(session, this) && remaining(System.nanoTime()) <= 0;
  }
}
