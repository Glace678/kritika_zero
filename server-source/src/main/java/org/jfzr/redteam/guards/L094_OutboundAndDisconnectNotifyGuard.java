// 【模块职责】提供 L094 出站密流串行批写、交易断线对手即时解冻推送与断线落盘异步卸载防线胶囊。
// 【上游入口与下游输出】供 ChaosTowerPlanFiles、P12SocialService、PvpMatchService 次日 1 行接线，下游委派 WriteBatchScope 与有界单写队列。
// 【线程模型与不变量】所有出站写必须归位至通道归属 EventLoop 并在 WriteBatchScope 内串行执行；断线落盘按 FIFO 单线程保序提交，不阻塞 EventLoop。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 并执行 org.jfzr.redteam.ChaosNetworkPartitionDropTest 验证守恒与时延。

package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.net.WriteBatchScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * L094 弱网韧性防线胶囊：出站密流 EventLoop 串行批写守卫、交易断线对手解冻通知与断线 DB 写卸载。
 */
public final class L094_OutboundAndDisconnectNotifyGuard {
  private static final Logger log =
      LoggerFactory.getLogger(L094_OutboundAndDisconnectNotifyGuard.class);
  private static final int DEFAULT_DISCONNECT_QUEUE_CAPACITY = 1024;
  private static final int MAX_DISCONNECT_QUEUE_CAPACITY = 16_384;
  private static final AtomicInteger DB_WRITER_SEQ = new AtomicInteger(1);

  /** 对手交易取消/解冻协议包发送回调。 */
  @FunctionalInterface
  public interface PeerPacketSender {
    void sendTradeCancelUnfreeze(long peerCharId, long tradeId);
  }

  private L094_OutboundAndDisconnectNotifyGuard() {}

  /**
   * 强制在通道归属 EventLoop 的 {@link WriteBatchScope} 边界内串行执行出站批写。
   *
   * <p>非归属线程调用时自动路由回通道 EventLoop，并捕获 {@link RejectedExecutionException} 防止断线竞态崩溃。
   *
   * @return {@code true} 表示已在归属 EventLoop 执行或成功入队，{@code false} 表示通道无效或被拒绝
   */
  public static boolean writeSerializedOnLoop(Channel ch, Runnable batchWrite) {
    if (ch == null || batchWrite == null || !ch.isActive()) {
      return false;
    }
    EventLoop loop = ch.eventLoop();
    if (loop == null) {
      return false;
    }
    Runnable guardedWrite = () -> executeInsideBatchScope(ch, batchWrite);
    if (loop.inEventLoop()) {
      guardedWrite.run();
      return true;
    }
    try {
      loop.execute(guardedWrite);
      return true;
    } catch (RejectedExecutionException rejected) {
      log.warn(
          "[L094] 出站串行批写被 EventLoop 拒绝 channel={} reason={}",
          ch.remoteAddress(),
          rejected.getMessage());
      return false;
    }
  }

  /**
   * 将单帧已编码字节经由 {@link #writeSerializedOnLoop(Channel, Runnable)} 与 {@link WriteBatchScope} 写出。
   */
  public static boolean writeFrameSerialized(Channel ch, byte[] encodedFrame) {
    if (encodedFrame == null || encodedFrame.length == 0) {
      return false;
    }
    return writeSerializedOnLoop(ch, () -> WriteBatchScope.write(ch, encodedFrame));
  }

  private static void executeInsideBatchScope(Channel ch, Runnable batchWrite) {
    if (!ch.isActive()) {
      return;
    }
    try (WriteBatchScope ignored = WriteBatchScope.open(ch)) {
      batchWrite.run();
    } catch (RuntimeException failure) {
      log.warn(
          "[L094] 出站批写异常，关闭通道防止 S-box 密流错位 channel={} error={}",
          ch.remoteAddress(),
          failure.getMessage());
      if (ch.isActive()) {
        ch.close();
      }
    }
  }

  /**
   * 在面对面交易断线回滚成功后，立即向在线对手推送交易取消/解冻通知包。
   *
   * @return {@code true} 表示成功派发对手通知，{@code false} 表示参数无效或派发异常
   */
  public static boolean notifyTradePeerOnDisconnect(
      long peerCharId, long tradeId, PeerPacketSender sender) {
    if (peerCharId <= 0L || tradeId <= 0L || sender == null) {
      return false;
    }
    try {
      sender.sendTradeCancelUnfreeze(peerCharId, tradeId);
      return true;
    } catch (RuntimeException failure) {
      log.warn(
          "[L094] 交易断线对手解冻推送失败 peerCharId={} tradeId={} error={}",
          peerCharId,
          tradeId,
          failure.getMessage());
      return false;
    }
  }

  /**
   * 根据断线角色与交易双方 ID 解析仍在线的对手角色 ID；若无有效对手返回 {@code 0L}。
   */
  public static long resolvePeerCharacterId(
      long disconnectedCharId, long initiatorId, long partnerId) {
    if (disconnectedCharId <= 0L) {
      return 0L;
    }
    if (disconnectedCharId == initiatorId && partnerId > 0L && partnerId != disconnectedCharId) {
      return partnerId;
    }
    if (disconnectedCharId == partnerId && initiatorId > 0L && initiatorId != disconnectedCharId) {
      return initiatorId;
    }
    return 0L;
  }

  /**
   * 将字符串交易号（如 {@code tr-1-uuid}）稳定映射为正 63 位数值 ID，供协议推送与审计关联使用。
   */
  public static long stableTradeNumericId(String tradeId) {
    if (tradeId == null || tradeId.isBlank()) {
      return 0L;
    }
    long hash = 0xcbf29ce484222325L;
    for (int i = 0; i < tradeId.length(); i++) {
      hash ^= tradeId.charAt(i);
      hash *= 0x100000001b3L;
    }
    long positive = hash & Long.MAX_VALUE;
    return positive == 0L ? 1L : positive;
  }

  /**
   * 将断线 SQLite 落盘任务卸载至异步执行器，捕获并记录执行与拒绝异常，避免阻塞 Netty EventLoop。
   *
   * @return {@code true} 表示任务已提交执行器，{@code false} 表示参数无效或队列拒绝
   */
  public static boolean offloadDisconnectDbWrite(Executor dbWriter, Runnable writeTask) {
    if (dbWriter == null || writeTask == null) {
      return false;
    }
    try {
      dbWriter.execute(() -> runOffloadedTask(writeTask));
      return true;
    } catch (RejectedExecutionException rejected) {
      log.warn("[L094] 断线异步落盘队列已满，任务被拒绝 reason={}", rejected.getMessage());
      return false;
    }
  }

  private static void runOffloadedTask(Runnable writeTask) {
    try {
      writeTask.run();
    } catch (Throwable failure) {
      log.warn("[L094] 断线异步落盘任务执行异常 error={}", failure.getMessage(), failure);
      if (failure instanceof Error fatal) {
        throw fatal;
      }
    }
  }

  /**
   * 创建用于断线 SQLite 卸载的单线程有界 FIFO 执行器，保证同一角色/房间的落盘顺序不乱序覆盖。
   */
  public static ExecutorService newBoundedDisconnectDbExecutor(int queueCapacity) {
    int normalized =
        queueCapacity <= 0
            ? DEFAULT_DISCONNECT_QUEUE_CAPACITY
            : Math.min(queueCapacity, MAX_DISCONNECT_QUEUE_CAPACITY);
    ThreadFactory factory =
        runnable -> {
          Thread thread =
              new Thread(runnable, "jfzr-l094-disconnect-db-" + DB_WRITER_SEQ.getAndIncrement());
          thread.setDaemon(true);
          return thread;
        };
    return new ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        new LinkedBlockingQueue<>(normalized),
        factory,
        new ThreadPoolExecutor.AbortPolicy());
  }
}
