/* 【模块职责】提供跨 EventLoop 顶号驱逐清理协调胶囊，确保房间退出与波次定时回收在归属事件循环串行执行。
 * 【上游入口与下游输出】供 GameHandler 顶号驱逐与 StageRoom 离房清理接入；不改动任何存量核心业务文件。
 * 【线程模型与不变量】严禁在 EventLoop 线程阻塞等待另一 EventLoop；同线程直调、跨线程异步投递、失活降级一次性兜底且幂等防重入。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更回调或降级顺序后须运行 L094_CrossLoopEvictionTest 全量实弹回归。
 */

package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L094_CrossLoopEvictionGuard {
  private static final Logger log = LoggerFactory.getLogger(L094_CrossLoopEvictionGuard.class);
  private static final WeakHashMap<Session, AtomicBoolean> SESSION_CLAIMS = new WeakHashMap<>();

  public enum DispatchMode {
    SAME_LOOP_DIRECT,
    CROSS_LOOP_DISPATCHED,
    DEGRADED_FALLBACK,
    SKIPPED_DUPLICATE
  }

  public record EvictionOutcome(
      DispatchMode mode,
      boolean cleanupExecuted,
      boolean afterEvictedExecuted,
      String executionThreadName,
      Throwable failure) {}

  private final AtomicBoolean instanceClaimed = new AtomicBoolean(false);

  public boolean isClaimed() {
    return instanceClaimed.get();
  }

  public CompletableFuture<EvictionOutcome> evict(
      EventLoop ownerLoop, Runnable cleanupAction, Runnable afterEvicted) {
    return evictOnOwnerLoop(ownerLoop, instanceClaimed, cleanupAction, null, afterEvicted);
  }

  public CompletableFuture<EvictionOutcome> evict(
      EventLoop ownerLoop,
      Runnable cleanupAction,
      EventLoop callbackLoop,
      Runnable afterEvicted) {
    return evictOnOwnerLoop(ownerLoop, instanceClaimed, cleanupAction, callbackLoop, afterEvicted);
  }

  public static CompletableFuture<EvictionOutcome> evictOnOwnerLoop(
      EventLoop ownerLoop, Runnable cleanupAction, Runnable afterEvicted) {
    return evictOnOwnerLoop(ownerLoop, new AtomicBoolean(false), cleanupAction, null, afterEvicted);
  }

  public static CompletableFuture<EvictionOutcome> evictOnOwnerLoop(
      EventLoop ownerLoop,
      AtomicBoolean claimed,
      Runnable cleanupAction,
      Runnable afterEvicted) {
    return evictOnOwnerLoop(ownerLoop, claimed, cleanupAction, null, afterEvicted);
  }

  public static CompletableFuture<EvictionOutcome> evictOnOwnerLoop(
      EventLoop ownerLoop,
      AtomicBoolean claimed,
      Runnable cleanupAction,
      EventLoop callbackLoop,
      Runnable afterEvicted) {
    AtomicBoolean gate = claimed != null ? claimed : new AtomicBoolean(false);
    if (!gate.compareAndSet(false, true)) {
      return CompletableFuture.completedFuture(
          new EvictionOutcome(
              DispatchMode.SKIPPED_DUPLICATE, false, false, Thread.currentThread().getName(), null));
    }
    CompletableFuture<EvictionOutcome> completion = new CompletableFuture<>();
    AtomicBoolean executedOnce = new AtomicBoolean(false);
    dispatch(ownerLoop, executedOnce, cleanupAction, callbackLoop, afterEvicted, completion);
    return completion;
  }

  public static CompletableFuture<EvictionOutcome> evictSessionOnOwnerLoop(
      Session oldSession, Runnable cleanupAction, Runnable afterEvicted) {
    if (oldSession == null) {
      return CompletableFuture.completedFuture(
          new EvictionOutcome(
              DispatchMode.SKIPPED_DUPLICATE, false, false, Thread.currentThread().getName(), null));
    }
    AtomicBoolean sessionClaim = claimForSession(oldSession);
    EventLoop ownerLoop = resolveOwnerLoop(oldSession);
    return evictOnOwnerLoop(ownerLoop, sessionClaim, cleanupAction, null, afterEvicted);
  }

  public static EventLoop resolveOwnerLoop(Session session) {
    if (session == null) {
      return null;
    }
    Channel channel = session.channel();
    if (channel == null || !channel.isRegistered()) {
      return null;
    }
    return channel.eventLoop();
  }

  private static AtomicBoolean claimForSession(Session session) {
    synchronized (SESSION_CLAIMS) {
      return SESSION_CLAIMS.computeIfAbsent(session, ignored -> new AtomicBoolean(false));
    }
  }

  private static boolean isLoopUnavailable(EventLoop loop) {
    return loop == null || loop.isShuttingDown() || loop.isShutdown() || loop.isTerminated();
  }

  private static void dispatch(
      EventLoop ownerLoop,
      AtomicBoolean executedOnce,
      Runnable cleanupAction,
      EventLoop callbackLoop,
      Runnable afterEvicted,
      CompletableFuture<EvictionOutcome> completion) {
    if (ownerLoop != null && ownerLoop.inEventLoop()) {
      executeOnce(
          DispatchMode.SAME_LOOP_DIRECT,
          executedOnce,
          cleanupAction,
          callbackLoop,
          afterEvicted,
          completion);
      return;
    }
    if (isLoopUnavailable(ownerLoop)) {
      executeOnce(
          DispatchMode.DEGRADED_FALLBACK,
          executedOnce,
          cleanupAction,
          callbackLoop,
          afterEvicted,
          completion);
      return;
    }
    try {
      ownerLoop.execute(
          () ->
              executeOnce(
                  DispatchMode.CROSS_LOOP_DISPATCHED,
                  executedOnce,
                  cleanupAction,
                  callbackLoop,
                  afterEvicted,
                  completion));
    } catch (RejectedExecutionException rejected) {
      log.warn("[L094] 旧连接 EventLoop 已拒绝任务，降级当前线程执行一次性清理", rejected);
      executeOnce(
          DispatchMode.DEGRADED_FALLBACK,
          executedOnce,
          cleanupAction,
          callbackLoop,
          afterEvicted,
          completion);
    }
  }

  private static void executeOnce(
      DispatchMode mode,
      AtomicBoolean executedOnce,
      Runnable cleanupAction,
      EventLoop callbackLoop,
      Runnable afterEvicted,
      CompletableFuture<EvictionOutcome> completion) {
    if (!executedOnce.compareAndSet(false, true)) {
      return;
    }
    String cleanupThread = Thread.currentThread().getName();
    boolean cleanupRan = false;
    Throwable failure = null;
    try {
      if (cleanupAction != null) {
        cleanupAction.run();
        cleanupRan = true;
      }
    } catch (Throwable error) {
      failure = error;
      log.error("[L094] 跨线程顶号清理动作执行异常 mode={} thread={}", mode, cleanupThread, error);
    }
    finishWithCallback(mode, cleanupRan, cleanupThread, failure, callbackLoop, afterEvicted, completion);
  }

  private static void finishWithCallback(
      DispatchMode mode,
      boolean cleanupRan,
      String cleanupThread,
      Throwable cleanupFailure,
      EventLoop callbackLoop,
      Runnable afterEvicted,
      CompletableFuture<EvictionOutcome> completion) {
    if (afterEvicted == null) {
      completion.complete(new EvictionOutcome(mode, cleanupRan, false, cleanupThread, cleanupFailure));
      return;
    }
    if (isLoopUnavailable(callbackLoop) || callbackLoop.inEventLoop()) {
      runAfterAndComplete(mode, cleanupRan, cleanupThread, cleanupFailure, afterEvicted, completion);
      return;
    }
    try {
      callbackLoop.execute(
          () ->
              runAfterAndComplete(
                  mode, cleanupRan, cleanupThread, cleanupFailure, afterEvicted, completion));
    } catch (RejectedExecutionException rejected) {
      log.warn("[L094] 回调 EventLoop 已关闭，降级当前线程执行 afterEvicted", rejected);
      runAfterAndComplete(mode, cleanupRan, cleanupThread, cleanupFailure, afterEvicted, completion);
    }
  }

  private static void runAfterAndComplete(
      DispatchMode mode,
      boolean cleanupRan,
      String cleanupThread,
      Throwable cleanupFailure,
      Runnable afterEvicted,
      CompletableFuture<EvictionOutcome> completion) {
    boolean afterRan = false;
    Throwable finalFailure = cleanupFailure;
    try {
      afterEvicted.run();
      afterRan = true;
    } catch (Throwable callbackError) {
      log.error("[L094] 顶号驱逐后置回调 afterEvicted 执行异常 mode={}", mode, callbackError);
      if (finalFailure == null) {
        finalFailure = callbackError;
      } else {
        finalFailure.addSuppressed(callbackError);
      }
    }
    completion.complete(new EvictionOutcome(mode, cleanupRan, afterRan, cleanupThread, finalFailure));
  }
}
