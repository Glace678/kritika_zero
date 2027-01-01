// 【模块职责】在怪物状态变化时冻结本次同步信息，并按生成顺序送给玩法监听器和网络。
// 【上游入口与下游输出】MonsterAiScheduler 在相同怪物锁内调用 capture，释放锁后交付。
// 【线程模型与不变量】每个调度器一个 FIFO；回调重入或另一伤害线程只能追加，不能改写上一帧。
// 【安全修改指南】验证追敌通知内立即死亡及另一线程同步死亡；不改 AI 数值、状态机和目标选择。
package org.jfzr.combat.ai;

import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class MonsterAiOutbox {
  private static final Logger log = LoggerFactory.getLogger(MonsterAiOutbox.class);
  private record Delivery(
      MonsterAiBrain.AiEvent event, P12ConditionalS2cCodec.ActionSyncData sync, BooleanSupplier current) {}

  static final int MAX_PENDING = 4096;
  private static final long DROP_WARN_INTERVAL_NS = TimeUnit.SECONDS.toNanos(5L);
  private static final long RELATIVE_TIMESTAMP_THRESHOLD_MS = 1_000_000_000L;

  private final ArrayDeque<Delivery> pending = new ArrayDeque<>();
  private final Consumer<MonsterAiBrain.AiEvent> observer;
  private final Consumer<Packet> sender;
  private boolean draining;
  private int sequence = 1;
  private long baseMs = Long.MIN_VALUE;
  private long droppedCount;
  private long lastDropWarnNanos = Long.MIN_VALUE;

  MonsterAiOutbox(Consumer<MonsterAiBrain.AiEvent> observer, Consumer<Packet> sender) {
    this.observer = observer;
    this.sender = sender;
  }

  synchronized boolean capture(MonsterAiBrain brain, MonsterAiBrain.AiEvent event, long nowMs,
      BooleanSupplier current) {
    if (observer == null && sender == null) {
      return false;
    }
    if (pending.size() >= MAX_PENDING) {
      evictOne();
    }
    var sync = sender == null ? null : brain.toActionSyncData(sequence++, toActionSyncSec(nowMs));
    pending.addLast(new Delivery(event, sync, current));
    if (draining) {
      return false;
    }
    draining = true;
    return true;
  }

  private void evictOne() {
    Delivery evicted = null;
    var iterator = pending.iterator();
    while (iterator.hasNext()) {
      Delivery candidate = iterator.next();
      if (candidate.event().toState() != MonsterAiBrain.State.DEAD) {
        iterator.remove();
        evicted = candidate;
        break;
      }
    }
    if (evicted == null) {
      evicted = pending.pollFirst();
    }
    droppedCount++;
    long nowNanos = System.nanoTime();
    if (lastDropWarnNanos == Long.MIN_VALUE
        || nowNanos - lastDropWarnNanos >= DROP_WARN_INTERVAL_NS) {
      lastDropWarnNanos = nowNanos;
      String evictedState = evicted == null ? "UNKNOWN" : evicted.event().toState().name();
      log.warn(
          "Monster AI outbox full (max={}), evicted oldest {} event; totalDropped={}",
          MAX_PENDING,
          evictedState,
          droppedCount);
    }
  }

  private float toActionSyncSec(long nowMs) {
    if (nowMs < RELATIVE_TIMESTAMP_THRESHOLD_MS) {
      return nowMs / 1000.0F;
    }
    if (baseMs == Long.MIN_VALUE) {
      baseMs = nowMs;
    }
    return (float) Math.max(0L, nowMs - baseMs) / 1000.0F;
  }

  void drain() {
    boolean completed = false;
    try {
      for (Delivery row = next(); row != null; row = next()) {
        if (!row.current().getAsBoolean()) {
          continue;
        }
        notifyObserver(row);
        // The observer can synchronously remove or replace this registration.
        if (row.sync() != null && row.current().getAsBoolean()) {
          send(row);
        }
      }
      completed = true;
    } finally {
      if (!completed) {
        synchronized (this) {
          draining = false;
        }
      }
    }
  }

  private void notifyObserver(Delivery row) {
    if (observer == null) {
      return;
    }
    try {
      observer.accept(row.event());
    } catch (RuntimeException failure) {
      log.warn("Monster AI observer failed for serial {}", row.event().serial(), failure);
    }
  }

  private void send(Delivery row) {
    try {
      var packet = P12ConditionalS2cCodec.encodeActionSync(
          P12ConditionalS2cCodec.OP_ACTION_SYNC, row.sync());
      sender.accept(packet);
    } catch (RuntimeException failure) {
      log.warn("Monster AI synchronization failed for serial {}", row.event().serial(), failure);
    }
  }

  private synchronized Delivery next() {
    var item = pending.pollFirst();
    if (item == null) {
      draining = false;
    }
    return item;
  }

  synchronized void clear() {
    pending.clear();
    draining = false;
  }

  synchronized int pendingSize() {
    return pending.size();
  }

  synchronized long droppedCount() {
    return droppedCount;
  }

  boolean hasObserver() {
    return observer != null;
  }

  static P12ConditionalS2cCodec.ActionSyncData snapshot(
      MonsterAiBrain brain, int actionSerial, float nowSec) {
    Map<String, String> params =
        brain.currentSkillId().isEmpty()
            ? Map.of("AiState", brain.state().name(), "Phase", Integer.toString(brain.phase()))
            : Map.of("AiState", brain.state().name(), "Phase", Integer.toString(brain.phase()),
                "Skill", brain.currentSkillId());
    short dx16 = (short) Math.round(Math.clamp(brain.dirX(), -1.0, 1.0) * 1000.0);
    short dz16 = (short) Math.round(Math.clamp(brain.dirZ(), -1.0, 1.0) * 1000.0);
    return new P12ConditionalS2cCodec.ActionSyncData(
        brain.serial(), actionSerial, brain.state().ordinal() + 1, true, params,
        (float) brain.posX(), 0.0F, (float) brain.posZ(), dx16, dz16, dx16, dz16,
        nowSec, 0, Math.max(0, actionSerial - 1), 0.0F, false, 0, (short) 0, false);
  }
}
