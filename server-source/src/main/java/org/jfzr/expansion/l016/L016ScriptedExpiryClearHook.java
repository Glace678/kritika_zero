/* 【模块职责】在脚本对象到期解除波次清场阻塞时，按扇区与绑定代次以可重装边沿触发补清场探针。
 * 【上游入口与下游输出】由 StageWaveRuntime 的时间线变更回调调用；向外部投递 sendSectorClearProbe/开门回调。
 * 【线程模型与不变量】无锁原子状态机支持定时线程并发回调；每次阻塞解除（observedBlocked: true -> false）仅 CAS 派发一次，扇区终态（sectorAlreadyCleared）不可逆停发，切区或重置立即失效旧代次。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 L016ScriptedExpiryClearHookTest 验证多波次重装、并发到期、多对象顺序与代次拦截。
 */

package org.jfzr.expansion.l016;

import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

public final class L016ScriptedExpiryClearHook {

  /** 标识一次具体扇区进入周期的不可变上下文键（stageId/sectorId + 绑定代次）。 */
  public record SectorContextKey(String stageId, String sectorId, long generation) {
    public SectorContextKey {
      if (stageId == null || stageId.isBlank()) {
        throw new IllegalArgumentException("stageId 不能为空");
      }
      if (sectorId == null || sectorId.isBlank()) {
        throw new IllegalArgumentException("sectorId 不能为空");
      }
      if (generation < 0) {
        throw new IllegalArgumentException("generation 不能为负数");
      }
    }

    public String sectorKey() {
      return stageId + "/" + sectorId;
    }
  }

  private record BindingSlot(
      SectorContextKey key,
      BooleanSupplier timelineBlocked,
      BooleanSupplier sectorAlreadyCleared,
      Runnable clearProbeCallback,
      AtomicBoolean observedBlocked,
      AtomicBoolean triggered) {}

  private static final BooleanSupplier NEVER_CLEARED = () -> false;

  private final AtomicReference<BindingSlot> activeBinding = new AtomicReference<>();

  public L016ScriptedExpiryClearHook() {}

  public L016ScriptedExpiryClearHook(
      SectorContextKey contextKey,
      BooleanSupplier timelineBlocked,
      Runnable clearProbeCallback) {
    this(contextKey, timelineBlocked, NEVER_CLEARED, clearProbeCallback);
  }

  public L016ScriptedExpiryClearHook(
      SectorContextKey contextKey,
      BooleanSupplier timelineBlocked,
      BooleanSupplier sectorAlreadyCleared,
      Runnable clearProbeCallback) {
    bind(contextKey, timelineBlocked, sectorAlreadyCleared, clearProbeCallback);
  }

  public void bind(
      SectorContextKey contextKey,
      BooleanSupplier timelineBlocked,
      Runnable clearProbeCallback) {
    bind(contextKey, timelineBlocked, NEVER_CLEARED, clearProbeCallback);
  }

  public void bind(
      SectorContextKey contextKey,
      BooleanSupplier timelineBlocked,
      BooleanSupplier sectorAlreadyCleared,
      Runnable clearProbeCallback) {
    Objects.requireNonNull(contextKey, "contextKey 不能为空");
    Objects.requireNonNull(timelineBlocked, "timelineBlocked 不能为空");
    Objects.requireNonNull(sectorAlreadyCleared, "sectorAlreadyCleared 不能为空");
    Objects.requireNonNull(clearProbeCallback, "clearProbeCallback 不能为空");
    boolean initiallyBlocked = timelineBlocked.getAsBoolean();
    var slot = new BindingSlot(
        contextKey,
        timelineBlocked,
        sectorAlreadyCleared,
        clearProbeCallback,
        new AtomicBoolean(initiallyBlocked),
        new AtomicBoolean(false));
    activeBinding.set(slot);
  }

  /** 扇区重置或离场时调用，立即令所有旧代次回调失效。 */
  public void invalidate() {
    activeBinding.set(null);
  }

  /** 使用当前活跃绑定键评估一次时间线状态变化。 */
  public boolean onTimelineChanged() {
    var slot = activeBinding.get();
    if (slot == null) {
      return false;
    }
    return evaluate(slot);
  }

  /** 携带扇区与绑定代次评估时间线变更；代次不匹配时直接拦截。 */
  public boolean onTimelineChanged(String stageId, String sectorId, long generation) {
    return onTimelineChanged(new SectorContextKey(stageId, sectorId, generation));
  }

  /** 携带上下文键评估时间线变更；仅当阻塞态转为解除且扇区未达终态时原子触发一次补探针，后续波次重新阻塞可再次武装。 */
  public boolean onTimelineChanged(SectorContextKey expectedKey) {
    Objects.requireNonNull(expectedKey, "expectedKey 不能为空");
    var slot = activeBinding.get();
    if (slot == null || !slot.key().equals(expectedKey)) {
      return false;
    }
    return evaluate(slot);
  }

  public SectorContextKey activeContext() {
    var slot = activeBinding.get();
    return slot == null ? null : slot.key();
  }

  public boolean isTriggered(SectorContextKey key) {
    Objects.requireNonNull(key, "key 不能为空");
    var slot = activeBinding.get();
    return slot != null && slot.key().equals(key) && slot.triggered().get();
  }

  /** 将实际探针与发包回调包装为向目标事件循环（如 Netty EventLoop）派发的任务。 */
  public static Runnable onExecutor(Executor executor, Runnable task) {
    Objects.requireNonNull(executor, "executor 不能为空");
    Objects.requireNonNull(task, "task 不能为空");
    return () -> executor.execute(task);
  }

  private boolean evaluate(BindingSlot slot) {
    if (slot.sectorAlreadyCleared().getAsBoolean()) {
      slot.observedBlocked().set(false);
      return false;
    }
    if (slot.timelineBlocked().getAsBoolean()) {
      slot.observedBlocked().set(true);
      return false;
    }
    if (!slot.observedBlocked().compareAndSet(true, false)) {
      return false;
    }
    if (activeBinding.get() != slot) {
      return false;
    }
    slot.triggered().set(true);
    slot.clearProbeCallback().run();
    return true;
  }
}
