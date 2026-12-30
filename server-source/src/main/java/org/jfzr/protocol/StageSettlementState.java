/* 【模块职责】拥有一次扇区结算的 Boss 身份、终结等待和唯一领用版本。
 * 【上游入口与下游输出】StageCombatState 发布正常击杀/清场，GameHandler 领用并在受理失败后按版本恢复。
 * 【线程模型与不变量】活房仅所属事件循环写入，观察线程读不可变快照；离线调用必须持原战斗监视器。
 * 【安全修改指南】不控制发奖或判死；不接收客户端声明。换室由 StageRoom 校验，换扇区以单调版本失效。
 */

package org.jfzr.protocol;

import java.util.HashSet;
import java.util.Set;

final class StageSettlementState {
  record Snapshot(
      int bossSerial,
      Set<Integer> bossSerials,
      Set<Integer> deadBossSerials,
      boolean done,
      boolean pending,
      long epoch) {
    Snapshot {
      bossSerials = Set.copyOf(bossSerials);
      deadBossSerials = Set.copyOf(deadBossSerials);
    }

    boolean bossDead() {
      return !bossSerials.isEmpty() && deadBossSerials.containsAll(bossSerials);
    }

    boolean isBoss(int serial) {
      return serial != 0 && bossSerials.contains(serial);
    }

    boolean limitsCombat() {
      return bossDead() || done || pending;
    }
  }

  private final Runnable writer;
  private volatile Snapshot latest = new Snapshot(0, Set.of(), Set.of(), false, false, 0);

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
    if (serial == 0) {
      return;
    }
    var before = latest;
    if (before.bossSerials().contains(serial)) {
      return;
    }
    var nextBosses = new HashSet<>(before.bossSerials());
    nextBosses.add(serial);
    var nextDead = new HashSet<>(before.deadBossSerials());
    nextDead.remove(serial);
    latest = new Snapshot(serial, nextBosses, nextDead, before.done(), before.pending(), before.epoch());
  }

  boolean markDead(int serial) {
    requireWriter();
    var before = latest;
    if (serial == 0 || !before.bossSerials().contains(serial) || before.deadBossSerials().contains(serial)) {
      return false;
    }
    var nextDead = new HashSet<>(before.deadBossSerials());
    nextDead.add(serial);
    int nextBossSerial = nextAliveBoss(before.bossSerial(), serial, before.bossSerials(), nextDead);
    var next = new Snapshot(
        nextBossSerial, before.bossSerials(), nextDead, before.done(), before.pending(), before.epoch());
    latest = next;
    return !before.bossDead() && next.bossDead();
  }

  private static int nextAliveBoss(
      int currentBossSerial, int killedSerial, Set<Integer> bossSerials, Set<Integer> deadBossSerials) {
    if (deadBossSerials.containsAll(bossSerials)) {
      return killedSerial;
    }
    if (currentBossSerial != 0 && bossSerials.contains(currentBossSerial)
        && !deadBossSerials.contains(currentBossSerial)) {
      return currentBossSerial;
    }
    for (int candidate : bossSerials) {
      if (!deadBossSerials.contains(candidate)) {
        return candidate;
      }
    }
    return killedSerial;
  }

  void publish() {
    requireWriter();
    var before = latest;
    latest = new Snapshot(
        before.bossSerial(), before.bossSerials(), before.deadBossSerials(), true, true, before.epoch());
  }

  long reserve(long epoch) {
    requireWriter();
    var before = latest;
    if (epoch != before.epoch() || !before.pending()) {
      return -1;
    }
    long claim = before.epoch() + 1;
    latest = new Snapshot(
        before.bossSerial(), before.bossSerials(), before.deadBossSerials(), before.done(), false, claim);
    return claim;
  }

  void retry(long claim) {
    requireWriter();
    var before = latest;
    if (claim == before.epoch() && before.done()) {
      latest = new Snapshot(
          before.bossSerial(), before.bossSerials(), before.deadBossSerials(), true, true, claim);
    }
  }

  void reset() {
    requireWriter();
    latest = new Snapshot(0, Set.of(), Set.of(), false, false, latest.epoch() + 1);
  }
}
