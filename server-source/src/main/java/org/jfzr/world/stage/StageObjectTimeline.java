/* 【模块职责】把已核验动作链绑定到本局实际下发的非战斗对象，按服务端单调时钟到点清理。
 * 【上游入口与下游输出】首批 0xF704 从 0x15F7 发送后计时，增援从 0x6D54 发出后计时；只记录销毁谓词。
 * 【线程模型与不变量】仅事件循环调度和撤销，不持数据库锁；换人、换图、重开及旧序号均不能重放。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不要从客户端销毁包创建许可，不可调用击杀、奖励或结算链。
 */

package org.jfzr.world.stage;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

final class StageObjectTimeline {
  private final Session owner;
  private final StageActionCatalog actions;
  private final BooleanSupplier current;
  private final Runnable changed;
  private final Runnable expired;
  private final Map<Integer, StageActionCatalog.Program> initial = new HashMap<>();
  private final Map<Integer, StageObjectPermit> timers = new HashMap<>();
  private final Map<Integer, ScheduledFuture<?>> pending = new HashMap<>();
  private final Set<String> scripted = new HashSet<>();
  private boolean loaded;

  StageObjectTimeline(Session session, StageActionCatalog actions, BooleanSupplier current, Runnable changed) {
    this(session, actions, current, changed, changed);
  }

  StageObjectTimeline(
      Session session, StageActionCatalog actions, BooleanSupplier current, Runnable changed, Runnable expired) {
    this.owner = session;
    this.actions = actions;
    this.current = current;
    this.changed = changed;
    this.expired = expired;
  }

  Set<String> scripted() {
    return Set.copyOf(scripted);
  }

  boolean waiting(List<StageWaveEngine.Front> fronts) {
    if (initial.isEmpty() && timers.isEmpty()) {
      return false;
    }
    for (var front : fronts) {
      String required = front.condition().destroyed();
      if (scripted.contains(required) || required.isEmpty()) {
        continue;
      }
      if (initial.values().stream().anyMatch(program -> required.equals(program.npc()))
          || timers.values().stream().anyMatch(token -> required.equals(token.npc()))) {
        return true;
      }
    }
    return false;
  }

  private StageActionCatalog.Program find(String npc, String action) {
    return actions.get(owner.currentStage(), owner.combatSector(), npc, action);
  }

  void register(StageGraph.Sector sector, List<Packet> packets) {
    if (packets.size() != sector.initial().size()) {
      throw new IllegalArgumentException("Initial actor order is inconsistent");
    }
    for (var actor : sector.initial()) {
      var script = find(actor.npc(), actor.action());
      if (script != null && packets.get(actor.ordinal()).opcode() == 0xF704) {
        int serial = owner.stageRoom().combat().baseSerial(actor.ordinal());
        initial.put(serial, script);
      }
    }
  }

  void loaded() {
    if (loaded || !current.getAsBoolean()) {
      return;
    }
    var armed = new ArrayList<Integer>(initial.size());
    try {
      for (var entry : initial.entrySet()) {
        arm(entry.getKey(), entry.getValue());
        armed.add(entry.getKey());
      }
    } catch (RuntimeException failure) {
      rollbackArmed(armed);
      throw failure;
    }
    initial.clear();
    loaded = true;
    changed.run();
  }

  private void rollbackArmed(List<Integer> armed) {
    for (int serial : armed) {
      var future = pending.remove(serial);
      if (future != null) {
        future.cancel(false);
      }
      timers.remove(serial);
    }
  }

  void emitted(int serial, String npc, String action) {
    var program = find(npc, action);
    if (program != null && current.getAsBoolean()) {
      arm(serial, program);
      changed.run();
    }
  }

  private void arm(int serial, StageActionCatalog.Program program) {
    if (!program.npc().equals(owner.questNpcId(serial)) || timers.containsKey(serial)) {
      throw new IllegalStateException("Scripted object was not registered uniquely");
    }
    var token = new StageObjectPermit(this, serial, program, System.nanoTime());
    timers.put(serial, token);
    schedule(token, program.nanos());
  }

  private void schedule(StageObjectPermit token, long nanos) {
    try {
      var future = owner.channel().eventLoop().schedule(() -> expire(token), nanos, TimeUnit.NANOSECONDS);
      pending.put(token.serial(), future);
    } catch (RuntimeException failure) {
      timers.remove(token.serial(), token);
      pending.remove(token.serial());
      throw failure;
    }
  }

  boolean current(Session session, StageObjectPermit token) {
    return session == owner && owner.channel().eventLoop().inEventLoop()
        && owner.stageRoom().waves().owns(this) && timers.get(token.serial()) == token
        && current.getAsBoolean() && token.npc().equals(owner.questNpcId(token.serial()));
  }

  private void expire(StageObjectPermit token) {
    if (!current(owner, token)) {
      return;
    }
    long remaining = token.remaining(System.nanoTime());
    if (remaining > 0) {
      schedule(token, remaining);
      return;
    }
    boolean retired = false;
    try {
      retired = owner.stageRoom().combat().retireScriptedActor(owner, token);
    } finally {
      timers.remove(token.serial(), token);
      pending.remove(token.serial());
    }
    if (retired) {
      scripted.add(token.npc());
    }
    expired.run();
  }

  void cancel() {
    pending.values().forEach(task -> task.cancel(false));
    initial.clear();
    timers.clear();
    pending.clear();
    scripted.clear();
  }
}
