// 【模块职责】为 Netty 通道出站批处理作用域提供嵌套乱序关闭自愈防线与成对开闭守卫。
// 【上游入口与下游输出】上游由网络或业务发包路径调用 runBatched/open/write，下游委托 WriteBatchScope 执行批量写入与冲刷。
// 【线程模型与不变量】严格要求在通道所属 eventLoop 线程执行；任意乱序关闭或回调异常后通道挂起深度必安全回落并按需冲刷，永不永久卡死。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后需编译全量服务端并运行 L097_NettyByteBufLeakHuntTest 与 Phase4TransportRegression 验证。
package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.util.AttributeKey;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import org.jfzr.net.WriteBatchScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 独立防线胶囊：防止嵌套 {@link WriteBatchScope} 乱序关闭或异常早退导致通道 depth 卡死与出站帧永久滞留。
 */
public final class L097_WriteBatchDepthGuard {
  private static final Logger log = LoggerFactory.getLogger(L097_WriteBatchDepthGuard.class);
  private static final AttributeKey<GuardState> STATE_KEY =
      AttributeKey.valueOf(L097_WriteBatchDepthGuard.class, "guardState");
  private static final String OWNER_ERROR = "Outbound batch must run on the channel event loop";
  private static final String ORDER_ERROR = "Outbound batch scopes must close in reverse order";

  private L097_WriteBatchDepthGuard() {}

  /** 在通道所属 eventLoop 上以 try-finally 成对开闭批处理作用域，异常时确定性归零并冲刷。 */
  public static void runBatched(Channel channel, Runnable body) {
    Objects.requireNonNull(channel, "channel");
    Objects.requireNonNull(body, "body");
    checkOwner(channel);
    try (GuardedScope ignored = open(channel)) {
      body.run();
    }
  }

  /** 打开一个受 L097 自愈防线保护的嵌套批处理作用域。 */
  public static GuardedScope open(Channel channel) {
    Objects.requireNonNull(channel, "channel");
    checkOwner(channel);
    WriteBatchScope underlying = WriteBatchScope.open(channel);
    GuardState state = state(channel);
    GuardedScope scope = new GuardedScope(channel, state, underlying, state.stack.size() + 1);
    state.stack.push(scope);
    return scope;
  }

  /** 委托 {@link WriteBatchScope#write(Channel, byte[])} 执行写入，保持 32 帧 / 64 KiB 批处理语义不变。 */
  public static void write(Channel channel, byte[] bytes) {
    Objects.requireNonNull(channel, "channel");
    Objects.requireNonNull(bytes, "bytes");
    WriteBatchScope.write(channel, bytes);
  }

  /** 查询当前通道在防线中登记的活跃嵌套深度（只读诊断）。 */
  public static int activeDepth(Channel channel) {
    Objects.requireNonNull(channel, "channel");
    checkOwner(channel);
    GuardState state = channel.attr(STATE_KEY).get();
    return state == null ? 0 : state.stack.size();
  }

  /** 查询当前通道触发乱序关闭自愈的累计次数（只读诊断）。 */
  public static long outOfOrderRecoveries(Channel channel) {
    Objects.requireNonNull(channel, "channel");
    checkOwner(channel);
    GuardState state = channel.attr(STATE_KEY).get();
    return state == null ? 0L : state.outOfOrderRecoveries;
  }

  private static GuardState state(Channel channel) {
    GuardState state = channel.attr(STATE_KEY).get();
    if (state == null) {
      state = new GuardState();
      channel.attr(STATE_KEY).set(state);
    }
    return state;
  }

  private static void checkOwner(Channel channel) {
    if (channel.eventLoop() == null || !channel.eventLoop().inEventLoop()) {
      throw new IllegalStateException(OWNER_ERROR);
    }
  }

  private static boolean hasPendingOutboundBytes(Channel channel) {
    Channel.Unsafe unsafe = channel.unsafe();
    ChannelOutboundBuffer outbound = unsafe == null ? null : unsafe.outboundBuffer();
    return outbound != null && outbound.totalPendingWriteBytes() > 0L;
  }

  /** 受保护的嵌套批处理作用域句柄，支持幂等关闭与乱序关闭自愈。 */
  public static final class GuardedScope implements AutoCloseable {
    private final Channel channel;
    private final GuardState state;
    private final WriteBatchScope underlying;
    private final int depth;
    private boolean closed;

    private GuardedScope(
        Channel channel, GuardState state, WriteBatchScope underlying, int depth) {
      this.channel = channel;
      this.state = state;
      this.underlying = underlying;
      this.depth = depth;
    }

    @Override
    public void close() {
      checkOwner(this.channel);
      if (this.closed) {
        return;
      }

      if (this.state.stack.peek() == this && this.state.stack.size() == this.depth) {
        this.state.stack.pop();
        this.closed = true;
        this.underlying.close();
        return;
      }

      recoverOutOfOrderClose();
      throw new IllegalStateException(ORDER_ERROR);
    }

    private void recoverOutOfOrderClose() {
      int observedDepth = this.state.stack.size();
      int targetDepth = Math.max(0, Math.min(this.depth - 1, observedDepth));
      while (this.state.stack.size() > targetDepth) {
        GuardedScope top = this.state.stack.pop();
        top.closed = true;
        top.underlying.close();
      }
      this.closed = true;
      if (this.channel.isActive() && hasPendingOutboundBytes(this.channel)) {
        this.channel.flush();
      }
      this.state.outOfOrderRecoveries++;
      log.warn(
          "[net][L097] 检测到批处理作用域乱序关闭并已自愈回落 channel={} scopeDepth={} observedDepth={} targetDepth={} active={}",
          this.channel.remoteAddress(),
          this.depth,
          observedDepth,
          targetDepth,
          this.channel.isActive());
    }
  }

  private static final class GuardState {
    private final Deque<GuardedScope> stack = new ArrayDeque<>();
    private long outOfOrderRecoveries;
  }
}
