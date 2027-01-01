// 【模块职责】将怪物 AI 前摇与破招窗口事件按房间精确桥接到 StageCombatCoordinator。
// 【上游入口与下游输出】由 MonsterAiScheduler 事件监听回调驱动，下游幂等调用 StageCombatCoordinator.syncNpcCounterWindow。
// 【线程模型与不变量】无强引用房间对象（WeakReference + 活跃会话查表），按 npcSerial 隔离房间杜绝跨房串扰与内存泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】不修改 MonsterAiBrain 前摇数值；变更后跑 AiCounterWindowAndComboSyncRegression。
package org.jfzr.combat.ai;

import java.lang.ref.WeakReference;
import java.util.Collection;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jfzr.protocol.StageCombatCoordinator;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;

/** Routes {@link MonsterAiBrain.AiEvent} counter-window transitions to owning combat rooms. */
public final class MonsterAiCounterWindowBridge implements Consumer<MonsterAiBrain.AiEvent> {
  private static final long MIN_WINDOW_MS = 300L;
  private static final long TELEGRAPH_PHASE_STEP_MS = 140L;
  private static final long RECOVER_PHASE_STEP_MS = 100L;
  private static final long COUNTER_RECOVER_BONUS_MS = 500L;

  private final Supplier<? extends Collection<Session>> sessionsSupplier;
  private final LongSupplier clockNanos;
  private final ConcurrentHashMap<Integer, WeakReference<StageCombatState>> boundRooms =
      new ConcurrentHashMap<>();

  public MonsterAiCounterWindowBridge(Supplier<? extends Collection<Session>> sessionsSupplier) {
    this(sessionsSupplier, System::nanoTime);
  }

  public MonsterAiCounterWindowBridge(
      Supplier<? extends Collection<Session>> sessionsSupplier, LongSupplier clockNanos) {
    this.sessionsSupplier = sessionsSupplier;
    this.clockNanos = Objects.requireNonNull(clockNanos, "clockNanos");
  }

  public void bindRoom(int npcSerial, StageCombatState room) {
    if (npcSerial <= 0 || room == null) {
      return;
    }
    boundRooms.put(npcSerial, new WeakReference<>(room));
  }

  public void unbindRoom(int npcSerial) {
    if (npcSerial > 0) {
      boundRooms.remove(npcSerial);
    }
  }

  public void unbindRoom(StageCombatState room) {
    if (room == null) {
      return;
    }
    boundRooms.entrySet().removeIf(entry -> {
      StageCombatState target = entry.getValue().get();
      return target == null || target == room;
    });
  }

  public int boundRoomCount() {
    boundRooms.entrySet().removeIf(entry -> entry.getValue().get() == null);
    return boundRooms.size();
  }

  @Override
  public void accept(MonsterAiBrain.AiEvent event) {
    if (event == null || event.serial() <= 0) {
      return;
    }
    int serial = event.serial();
    boolean dead = event.toState() == MonsterAiBrain.State.DEAD;
    boolean active = !dead && isCounterWindowEvent(event);
    long durationNanos = active ? resolveWindowDurationNanos(event) : 0L;
    long nowNanos = clockNanos.getAsLong();
    if (syncBoundRoom(serial, active, dead, nowNanos, durationNanos)) {
      return;
    }
    syncMatchingSessionRooms(serial, active, nowNanos, durationNanos);
  }

  private boolean syncBoundRoom(
      int serial, boolean active, boolean dead, long nowNanos, long durationNanos) {
    WeakReference<StageCombatState> ref = boundRooms.get(serial);
    if (ref == null) {
      return false;
    }
    StageCombatState room = ref.get();
    if (room == null) {
      boundRooms.remove(serial, ref);
      return false;
    }
    StageCombatCoordinator.syncNpcCounterWindow(room, serial, active, nowNanos, durationNanos);
    if (dead) {
      boundRooms.remove(serial, ref);
    }
    return true;
  }

  private void syncMatchingSessionRooms(
      int serial, boolean active, long nowNanos, long durationNanos) {
    if (sessionsSupplier == null) {
      return;
    }
    Collection<Session> sessions = sessionsSupplier.get();
    if (sessions == null || sessions.isEmpty()) {
      return;
    }
    for (Session session : sessions) {
      StageCombatState room = activeCombatRoomOf(session);
      if (room != null && room.hasKnownCombatEntity(serial)) {
        StageCombatCoordinator.syncNpcCounterWindow(room, serial, active, nowNanos, durationNanos);
      }
    }
  }

  private static StageCombatState activeCombatRoomOf(Session session) {
    if (session == null || session.villageEntry() || session.stageRoom() == null) {
      return null;
    }
    return session.stageRoom().combat();
  }

  private static boolean isCounterWindowEvent(MonsterAiBrain.AiEvent event) {
    return event.counterWindow() || event.toState() == MonsterAiBrain.State.TELEGRAPH;
  }

  static long resolveWindowDurationNanos(MonsterAiBrain.AiEvent event) {
    MonsterAiBrain.Tier tier =
        event.tier() == null ? MonsterAiBrain.Tier.NORMAL : event.tier();
    MonsterAiBrain.TierProfile profile = MonsterAiBrain.TierProfile.forTier(tier);
    int phaseOffset = Math.max(0, event.phase() - 1);
    long durationMs;
    if (event.counterWindow() && event.toState() != MonsterAiBrain.State.TELEGRAPH) {
      durationMs =
          Math.max(MIN_WINDOW_MS, profile.recoverMs() - phaseOffset * RECOVER_PHASE_STEP_MS)
              + COUNTER_RECOVER_BONUS_MS;
    } else {
      durationMs =
          Math.max(MIN_WINDOW_MS, profile.telegraphMs() - phaseOffset * TELEGRAPH_PHASE_STEP_MS);
    }
    return TimeUnit.MILLISECONDS.toNanos(durationMs);
  }
}
