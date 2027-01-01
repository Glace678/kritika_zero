// 【模块职责】提供 L016 跨包公开函数式回调桥接器，消除 StageWaveView.Binding 与 CombatActionRouter.sendWarpGateOpen 的 package-private 可见性死锁。
// 【上游入口与下游输出】由 GameHandler 构造器注册开门回调、由 StageWaveRuntime.registerScripts 触发脚本到期清场探针；仅依赖 JDK 函数式接口与 Session。
// 【线程模型与不变量】开门回调使用 AtomicReference 原子发布；派发严格经由 owner.stageRoom().runOnOwner 切回会话所属 Netty EventLoop，异常边界隔离绝不抛出。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁引入任何非 public 类型引用；变更后运行 L016WiringContractTest 与 L016ScriptedExpiryClearHookTest。

package org.jfzr.expansion.l016;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import org.jfzr.expansion.l016.L016ScriptedExpiryClearHook.SectorContextKey;
import org.jfzr.session.Session;
import org.jfzr.session.StageRoom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Public functional-interface bridge decoupling {@code org.jfzr.handler} and {@code
 * org.jfzr.world.stage} without exposing package-private types across packages.
 */
public final class L016WiringCallbacks {
  private static final Logger log = LoggerFactory.getLogger(L016WiringCallbacks.class);
  private static final String DEFAULT_PROBE_REASON = "L016_SCRIPTED_EXPIRY";
  private static final String DEFAULT_GATE_TRIGGER = "L016脚本对象到期";

  private static final AtomicReference<BiConsumer<Session, String>> WARP_GATE_OPENER =
      new AtomicReference<>();

  private L016WiringCallbacks() {}

  /**
   * Registers the warp-gate opener callback from {@code org.jfzr.handler} (e.g., {@code
   * (session, trigger) -> CombatActionRouter.sendWarpGateOpen(this, session, trigger)}).
   */
  public static void registerWarpGateOpener(BiConsumer<Session, String> opener) {
    WARP_GATE_OPENER.set(Objects.requireNonNull(opener, "opener"));
  }

  /** Clears the registered warp-gate opener callback (for rollback or test isolation). */
  public static void clearWarpGateOpener() {
    WARP_GATE_OPENER.set(null);
  }

  public static boolean hasWarpGateOpener() {
    return WARP_GATE_OPENER.get() != null;
  }

  /**
   * Invokes the registered warp-gate opener safely. Degrades to a no-op if unregistered or if
   * {@code session} is null, and isolates runtime exceptions from the EventLoop.
   */
  public static boolean openWarpGate(Session session, String trigger) {
    if (session == null) {
      return false;
    }
    BiConsumer<Session, String> opener = WARP_GATE_OPENER.get();
    if (opener == null) {
      log.debug("[l016] warpGateOpener 未注册，跳过开门回调 trigger={}", trigger);
      return false;
    }
    try {
      opener.accept(session, trigger == null ? DEFAULT_GATE_TRIGGER : trigger);
      return true;
    } catch (RuntimeException failure) {
      log.warn("[l016] warpGateOpener 回调异常 trigger={}: {}", trigger, failure.getMessage());
      return false;
    }
  }

  /**
   * Dispatches a scripted-object expiry clear probe onto the session's owning Netty EventLoop via
   * {@link StageRoom#runOnOwner(Runnable)}, re-verifying sector generation before invoking {@code
   * sendSectorClearProbe} and the registered warp-gate opener.
   */
  public static void dispatchScriptedExpiryClear(
      Session owner, String trigger, BooleanSupplier generationStillValid) {
    if (owner == null || generationStillValid == null) {
      return;
    }
    StageRoom room = owner.stageRoom();
    if (room == null) {
      return;
    }
    String safeTrigger = trigger == null || trigger.isBlank() ? DEFAULT_GATE_TRIGGER : trigger;
    room.runOnOwner(
        () ->
            executeClearProbeAndOpen(
                owner,
                safeTrigger,
                generationStillValid,
                () -> room.combat().sendSectorClearProbe(owner, DEFAULT_PROBE_REASON)));
  }

  /**
   * Injectable overload used by unit tests and custom harnesses where the clear-probe predicate is
   * supplied directly without requiring a live Netty channel.
   */
  public static boolean executeClearProbeAndOpen(
      Session owner,
      String trigger,
      BooleanSupplier generationStillValid,
      BooleanSupplier clearProbe) {
    if (owner == null || generationStillValid == null || clearProbe == null) {
      return false;
    }
    try {
      if (!generationStillValid.getAsBoolean()) {
        return false;
      }
      if (!clearProbe.getAsBoolean()) {
        return false;
      }
      return openWarpGate(owner, trigger);
    } catch (RuntimeException failure) {
      log.warn("[l016] scripted expiry clear 回调异常: {}", failure.getMessage());
      return false;
    }
  }

  /**
   * Builds an {@link L016ScriptedExpiryClearHook} bound to the given sector context and wired to
   * {@link #dispatchScriptedExpiryClear(Session, String, BooleanSupplier)}.
   */
  public static L016ScriptedExpiryClearHook createScriptedExpiryHook(
      String stageId,
      String sectorId,
      long generation,
      Session owner,
      BooleanSupplier timelineBlocked,
      BooleanSupplier sectorAlreadyCleared,
      BooleanSupplier generationStillValid) {
    Objects.requireNonNull(owner, "owner");
    Objects.requireNonNull(generationStillValid, "generationStillValid");
    SectorContextKey key = new SectorContextKey(stageId, sectorId, generation);
    Runnable dispatchTask =
        () -> dispatchScriptedExpiryClear(owner, DEFAULT_GATE_TRIGGER, generationStillValid);
    return new L016ScriptedExpiryClearHook(
        key, timelineBlocked, sectorAlreadyCleared, dispatchTask);
  }
}
