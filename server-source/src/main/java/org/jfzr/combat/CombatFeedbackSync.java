// 【模块职责】把怪物破韧状态快照编码为面板与状态标志。
// 【上游入口与下游输出】GameHandler 启动和冲刷；从 ToughnessEngine 取快照，发 S2C 0x221A 与 0x6AAD。
// 【线程模型与不变量】发布回 Netty 会话事件循环；旧房引擎和城镇会话不得发送更新。
// 【安全修改指南（供人类与轻量 AI 阅读）】改状态字段先核对 NativeStructuredCodec 字段，再跑 ToughnessRegression。

package org.jfzr.combat;

import java.util.*;
import java.util.concurrent.TimeUnit;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Uses only existing typed status messages, serialized on the owning channel event loop. */
public final class CombatFeedbackSync {
  private CombatFeedbackSync() {}

  public static List<Packet> frames(ToughnessEngine.Snapshot state) {
    Map<Long, Double> values = new LinkedHashMap<>();
    values.put(key("MaxToughnessGauge"), state.maximum());
    values.put(key("CurrentToughnessGauge"), state.current());
    Map<Long, String> flags = new LinkedHashMap<>();
    flags.put(key("UseThoughnessGauge"), "true");
    flags.put(key("IsOnToughnessGauge"), Boolean.toString(state.armored()));
    flags.put(key("SuperArmor"), Boolean.toString(state.armored()));
    flags.put(key("AiAttackedBySuperArmorCrash"), Boolean.toString(state.broken()));
    return List.of(
        new Packet(
            8730,
            NativeStructuredCodec.encode(
                8730,
                Map.of(
                    "ActorSerial",
                    Integer.toUnsignedLong(state.serial()),
                    "StatusBundle",
                    entries(values)))),
        new Packet(
            27309,
            NativeStructuredCodec.encode(
                27309,
                Map.of(
                    "ActorSerial",
                    Integer.toUnsignedLong(state.serial()),
                    "StatusBundle",
                    entries(flags),
                    "IsRevive",
                    0L))));
  }

  private static List<Map<String, Object>> entries(Map<Long, ?> values) {
    List<Map<String, Object>> entries = new ArrayList<>();
    for (var value : values.entrySet()) {
      entries.add(Map.of("Key", value.getKey(), "Value", value.getValue()));
    }

    return entries;
  }

  private static long key(String name) {
    return Integer.toUnsignedLong(ItemHash.of(name));
  }

  public static void flush(GameContext context, Session session) {
    var engine = session.stageRoom().combat().toughness();
    if (!engine.enabled() || session.villageEntry()) {
      return;
    }

    if (!session.channel().eventLoop().inEventLoop()) {
      session
          .channel()
          .eventLoop()
          .execute(
              () -> {
                if (session.stageRoom().combat().toughness() == engine && !session.villageEntry()) {
                  flush(context, session);
                }
              });
      return;
    }
    var changes = engine.drain(System.nanoTime());
    if (changes.isEmpty()) {
      return;
    }

    try (var batch = context.writeBatch(session)) {
      for (var value : changes) {
        for (Packet packet : frames(value)) {
          context.sendPacket(session, packet);
        }
      }
    }
  }

  public static void start(GameContext context, Session session) {
    var engine = session.stageRoom().combat().toughness();
    if (!engine.enabled() || session.villageEntry()) {
      return;
    }

    long epoch = engine.beginSchedule();
    if (epoch < 0) {
      return;
    }

    var loop = session.channel().eventLoop();
    try {
      schedule(
          loop,
          () ->
              engine.sameGeneration(epoch)
                  && session.channel().isActive()
                  && !session.shutdownRequested()
                  && !session.villageEntry()
                  && session.stageRoom().combat().toughness() == engine,
          () -> {
            flush(context, session);
          },
          () -> engine.scheduleStopped(epoch),
          engine.publishMillis());
    } catch (java.util.concurrent.RejectedExecutionException ex) {
      engine.scheduleStopped(epoch);
    }
  }

  static void schedule(
      io.netty.util.concurrent.EventExecutor loop,
      java.util.function.BooleanSupplier active,
      Runnable publish,
      Runnable stopped) {
    schedule(loop, active, publish, stopped, 100, 1);
  }

  private static final int MAX_CONSECUTIVE_FAILURES = 5;

  static void schedule(
      io.netty.util.concurrent.EventExecutor loop,
      java.util.function.BooleanSupplier active,
      Runnable publish,
      Runnable stopped,
      int millis) {
    schedule(loop, active, publish, stopped, millis, MAX_CONSECUTIVE_FAILURES);
  }

  private static void schedule(
      io.netty.util.concurrent.EventExecutor loop,
      java.util.function.BooleanSupplier active,
      Runnable publish,
      Runnable stopped,
      int millis,
      int maxConsecutiveFailures) {
    int failureLimit = Math.max(1, maxConsecutiveFailures);
    var holder =
        new java.util.concurrent.atomic.AtomicReference<
            io.netty.util.concurrent.ScheduledFuture<?>>();
    var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
    var consecutiveFailures = new java.util.concurrent.atomic.AtomicInteger();
    var task =
        loop.scheduleAtFixedRate(
            () -> {
              if (!active.getAsBoolean()) {
                cancelScheduled(holder, cancelled);
                return;
              }
              runScheduledPublish(
                  active, publish, holder, cancelled, consecutiveFailures, failureLimit);
            },
            0,
            millis,
            TimeUnit.MILLISECONDS);
    holder.set(task);
    task.addListener(
        result -> {
          stopped.run();
          if (!result.isCancelled() && !result.isSuccess()) {
            org.slf4j.LoggerFactory.getLogger(CombatFeedbackSync.class)
                .warn("Combat feedback paused", result.cause());
          }
        });
    if (cancelled.get()) {
      task.cancel(false);
    }
  }

  private static void runScheduledPublish(
      java.util.function.BooleanSupplier active,
      Runnable publish,
      java.util.concurrent.atomic.AtomicReference<io.netty.util.concurrent.ScheduledFuture<?>>
          holder,
      java.util.concurrent.atomic.AtomicBoolean cancelled,
      java.util.concurrent.atomic.AtomicInteger consecutiveFailures,
      int failureLimit) {
    try {
      publish.run();
      consecutiveFailures.set(0);
    } catch (VirtualMachineError fatal) {
      org.slf4j.LoggerFactory.getLogger(CombatFeedbackSync.class)
          .error("Combat feedback fatal VM error", fatal);
      throw fatal;
    } catch (RuntimeException failure) {
      int failures = consecutiveFailures.incrementAndGet();
      org.slf4j.LoggerFactory.getLogger(CombatFeedbackSync.class)
          .warn("Combat feedback flush failed (consecutive={})", failures, failure);
      if (!active.getAsBoolean() || failures >= failureLimit) {
        cancelScheduled(holder, cancelled);
      }
    }
  }

  private static void cancelScheduled(
      java.util.concurrent.atomic.AtomicReference<io.netty.util.concurrent.ScheduledFuture<?>>
          holder,
      java.util.concurrent.atomic.AtomicBoolean cancelled) {
    cancelled.set(true);
    var future = holder.get();
    if (future != null) {
      future.cancel(false);
    }
  }
}
