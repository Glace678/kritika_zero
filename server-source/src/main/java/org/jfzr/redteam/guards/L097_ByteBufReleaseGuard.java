// 【模块职责】提供 Netty 入站消息的 ByteBuf 类型守卫与确定性引用计数释放防线胶囊。
// 【上游入口与下游输出】供 ConnectionHandler.channelRead 委托入站消息，校验后交给 ByteBuf 消费回调或拒绝并关闭异常通道。
// 【线程模型与不变量】无共享可变状态，线程安全；无论正常返回、非 ByteBuf 早退还是回调抛出 Exception/Error，入站引用计数必在 finally 释放。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L097_NettyByteBufLeakHuntTest（PARANOID 级别）确认 0 泄漏与 0 IllegalReferenceCountException。
package org.jfzr.redteam.guards;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.ReferenceCounted;
import java.util.Objects;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * L097 入站 ByteBuf 强转泄漏防线胶囊。
 *
 * <p>用于隔离 {@code ConnectionHandler.channelRead} 中无保护强转 {@code (ByteBuf) message} 导致的
 * {@link ClassCastException} 绕过 {@code try-finally} 释放问题。所有分支（合法 ByteBuf、非 ByteBuf
 * 的 {@link ReferenceCounted}、普通 POJO、null、已被上游释放的 0 引用对象、以及回调抛出 Exception/Error）
 * 均保证不泄漏且不重复释放。
 */
public final class L097_ByteBufReleaseGuard {
  private static final Logger log = LoggerFactory.getLogger(L097_ByteBufReleaseGuard.class);

  private L097_ByteBufReleaseGuard() {}

  /**
   * 受控接收 Netty 入站消息并在 {@code finally} 中无条件安全释放。
   *
   * <p>调用方不再需要手动释放 {@code message}。若 {@code message} 非 {@link ByteBuf}、为 {@code null}
   * 或引用计数已归零，则记录告警、关闭异常通道（当 {@code ctx != null}）并返回 {@code false}；若为有效
   * {@link ByteBuf}，则交由 {@code handler} 消费并在返回或异常退出后释放。
   *
   * @param ctx Netty 通道上下文，允许为 {@code null}（离线/单元测试场景）
   * @param message 入站原始消息对象
   * @param handler 合法 {@link ByteBuf} 的业务消费回调，不能为空
   * @return {@code true} 表示消息为有效 {@link ByteBuf} 并已进入业务回调；{@code false} 表示已拦截并拒绝
   */
  public static boolean safeAcceptInbound(
      ChannelHandlerContext ctx, Object message, Consumer<ByteBuf> handler) {
    try {
      Objects.requireNonNull(handler, "handler");
      if (!(message instanceof ByteBuf buf)) {
        rejectNonByteBuf(ctx, message);
        return false;
      }
      if (buf.refCnt() <= 0) {
        log.warn("[L097] 入站 ByteBuf 引用计数已归零 (refCnt={}) —— 跳过消费并避免重复释放", buf.refCnt());
        closeIfPresent(ctx);
        return false;
      }
      handler.accept(buf);
      return true;
    } finally {
      releaseSafely(message);
    }
  }

  /**
   * 尝试将入站消息窄化为有效 {@link ByteBuf}；若非 {@link ByteBuf} 或已释放，则立即安全释放并返回 {@code null}。
   *
   * <p>当返回非 {@code null} 时，调用方仍持有该 {@link ByteBuf} 的引用所有权，必须在自身的 {@code try-finally}
   * 块中调用 {@link #releaseSafely(Object)} 或 {@link ReferenceCountUtil#safeRelease(Object)} 释放。
   *
   * @param message 入站原始消息对象
   * @return 有效 {@link ByteBuf}，或 {@code null}（此时非 ByteBuf 的引用已释放）
   */
  public static ByteBuf asByteBufOrRelease(Object message) {
    return asByteBufOrRelease(null, message);
  }

  /**
   * 尝试将入站消息窄化为有效 {@link ByteBuf}；若拒绝则释放引用并关闭异常通道。
   *
   * @param ctx Netty 通道上下文，可为 {@code null}
   * @param message 入站原始消息对象
   * @return 有效 {@link ByteBuf}，或 {@code null}（此时非 ByteBuf 的引用已释放且通道已触发关闭）
   */
  public static ByteBuf asByteBufOrRelease(ChannelHandlerContext ctx, Object message) {
    if (message instanceof ByteBuf buf) {
      if (buf.refCnt() > 0) {
        return buf;
      }
      log.warn("[L097] 入站 ByteBuf 引用计数已归零 (refCnt={}) —— 拒绝传递", buf.refCnt());
      closeIfPresent(ctx);
      return null;
    }
    try {
      rejectNonByteBuf(ctx, message);
      return null;
    } finally {
      releaseSafely(message);
    }
  }

  /**
   * 安全释放一次引用计数：仅当对象为 {@link ReferenceCounted} 且 {@code refCnt() > 0} 时执行释放。
   *
   * <p>对 {@code null}、非 {@link ReferenceCounted} 普通 POJO 以及 {@code refCnt() == 0} 的对象执行安全空操作，
   * 避免触发 {@code IllegalReferenceCountException}。
   *
   * @param message 待释放对象
   * @return {@code true} 表示实际执行了释放且对象引用计数归零；其他情况返回 {@code false}
   */
  public static boolean releaseSafely(Object message) {
    if (message instanceof ReferenceCounted rc && rc.refCnt() > 0) {
      ReferenceCountUtil.safeRelease(rc);
      return rc.refCnt() == 0;
    }
    return false;
  }

  private static void rejectNonByteBuf(ChannelHandlerContext ctx, Object message) {
    String typeName = message == null ? "null" : message.getClass().getName();
    int refCnt = message instanceof ReferenceCounted rc ? rc.refCnt() : -1;
    log.warn(
        "[L097] 入站收到非 ByteBuf 消息 type={} refCnt={} —— 拒绝分发、释放引用并关闭异常通道",
        typeName,
        refCnt);
    closeIfPresent(ctx);
  }

  private static void closeIfPresent(ChannelHandlerContext ctx) {
    if (ctx != null) {
      ctx.close();
    }
  }
}
