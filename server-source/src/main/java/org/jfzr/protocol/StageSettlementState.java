/* 【模块职责】拥有一次扇区结算的 Boss 身份、终结等待和唯一领用版本。
 * 【上游入口与下游输出】StageCombatState 发布正常击杀/清场，GameHandler 领用并在受理失败后按版本恢复。
 * 【线程模型与不变量】活房仅所属事件循环写入，观察线程读不可变快照；离线调用必须持原战斗监视器。
 * 【安全修改指南】不控制发奖或判死；不接收客户端声明。换室由 StageRoom 校验，换扇区以单调版本失效。
 */

package org.jfzr.protocol;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class StageSettlementState {
  private static final Logger log = LoggerFactory.getLogger(StageSettlementState.class);

  record Snapshot(int bossSerial, boolean bossDead, boolean done, boolean pending, long epoch) {
    boolean limitsCombat() {
      return bossDead || done || pending;
    }
  }

  private final Runnable writer;
  private volatile Snapshot latest = new Snapshot(0, false, false, false, 0);

  StageSettlementState(Runnable writer) {
    this.writer = writer;
  }

  Snapshot read() {
    return latest;
  }

  void requireWriter() {
    writer.run();
  }

  void boss(int serial) {
    requireWriter();
    var before = latest;
    if (serial == 0 || serial == before.bossSerial()) {
      return;
    }
    if (before.bossSerial() != 0 && !before.bossDead()) {
      log.warn(
          "[combat] 拒绝覆盖存活 BOSS serial={}，忽略新注册 serial={}",
          before.bossSerial(),
          serial);
      return;
    }
    latest = new Snapshot(serial, false, before.done(), before.pending(), before.epoch());
  }

  boolean markDead(int serial) {
    requireWriter();
    var before = latest;
    if (serial == 0 || before.bossSerial() != serial) {
      return false;
    }
    latest = new Snapshot(serial, true, before.done(), before.pending(), before.epoch());
    return true;
  }

  void publish() {
    requireWriter();
    var before = latest;
    latest = new Snapshot(before.bossSerial(), before.bossDead(), true, true, before.epoch());
  }

  long reserve(long epoch) {
    requireWriter();
    var before = latest;
    if (epoch != before.epoch() || !before.pending()) {
      return -1;
    }
    long claim = before.epoch() + 1;
    latest = new Snapshot(before.bossSerial(), before.bossDead(), before.done(), false, claim);
    return claim;
  }

  void retry(long claim) {
    requireWriter();
    var before = latest;
    if (claim == before.epoch() && before.done()) {
      latest = new Snapshot(before.bossSerial(), before.bossDead(), true, true, claim);
    }
  }

  void reset() {
    requireWriter();
    latest = new Snapshot(0, false, false, false, latest.epoch() + 1);
  }
}
