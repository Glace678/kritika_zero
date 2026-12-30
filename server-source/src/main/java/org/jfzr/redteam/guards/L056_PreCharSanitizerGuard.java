// 【模块职责】选角前白名单预处理与畸形载荷防线胶囊：阻断无角色会话的位置上报副作用并温和拦截畸形载荷。
// 【上游入口与下游输出】供 GameHandler.dispatchTarget 一行接入；只读校验 Session 与载荷，输出限流 WARN 审计日志。
// 【线程模型与不变量】无会话可变状态，原子计数与时间窗限流线程安全；不抛出未受控异常，不改变合法选角与二级密码路径。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改白名单或长度边界后必须回归 L056_LoadingGateSmuggleFuzzTest。
package org.jfzr.redteam.guards;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L056_PreCharSanitizerGuard {
  private static final Logger log = LoggerFactory.getLogger(L056_PreCharSanitizerGuard.class);

  public static final int OP_REQUEST_SWITCH_CHANNEL = 0x1299;
  public static final int OP_GATEWAY_SELECTION_D102 = 0xD102;
  public static final int OP_GATEWAY_SELECTION_F707 = 0xF707;
  public static final int OP_GATEWAY_COMMAND = 0x97DB;

  private static final int NATIVE_EMPTY_LEN = 0;
  private static final int NATIVE_ENVELOPE_EMPTY_LEN = 3;
  private static final long DEFAULT_LOG_WINDOW_MS = 5000L;

  private static final AtomicLong SKIPPED_POSITION_HITS = new AtomicLong();
  private static final AtomicLong REJECTED_PAYLOAD_HITS = new AtomicLong();
  private static final ConcurrentHashMap<Integer, AtomicLong> LAST_WARN_MS =
      new ConcurrentHashMap<>();

  private L056_PreCharSanitizerGuard() {}

  /**
   * 选角前白名单中 0x1299/0xD102/0xF707 声明了 Preparation.POSITION。
   * 当会话尚未绑定有效角色（characterId <= 0）时，应跳过 TownServiceRouter.notePosition 副作用。
   */
  public static boolean shouldSkipPositionPreparation(Session session, int opcode) {
    if (!isPreCharPositionOpcode(opcode)) {
      return false;
    }
    if (session != null && session.characterId() > 0) {
      return false;
    }
    SKIPPED_POSITION_HITS.incrementAndGet();
    return true;
  }

  /**
   * 在进入业务处理器前校验 0x97DB/0xD102/0xF707 载荷长度。
   * 合法空载荷（null/0B）及 3B 原生空封装 100% 放行；畸形载荷返回 false 并限流记录 WARN，不抛出异常。
   */
  public static boolean validatePreCharPayload(int opcode, byte[] payload) {
    if (!isStrictEmptyPreCharOpcode(opcode)) {
      return true;
    }
    int length = payload == null ? 0 : payload.length;
    if (length == NATIVE_EMPTY_LEN || length == NATIVE_ENVELOPE_EMPTY_LEN) {
      return true;
    }
    long hits = REJECTED_PAYLOAD_HITS.incrementAndGet();
    if (tryAcquireWarnWindow(opcode, System.currentTimeMillis(), logWindowMs())) {
      log.warn(
          "[L056-PreCharGuard] rejected malformed pre-char payload op=0x{} len={} hits={}",
          Integer.toHexString(opcode).toUpperCase(),
          length,
          hits);
    }
    return false;
  }

  /** 便携包装：供路由层直接传入 Packet 校验。 */
  public static boolean validatePreCharPacket(Packet packet) {
    if (packet == null) {
      return false;
    }
    return validatePreCharPayload(packet.opcode(), packet.body());
  }

  public static boolean isPreCharPositionOpcode(int opcode) {
    return opcode == OP_REQUEST_SWITCH_CHANNEL
        || opcode == OP_GATEWAY_SELECTION_D102
        || opcode == OP_GATEWAY_SELECTION_F707;
  }

  public static boolean isStrictEmptyPreCharOpcode(int opcode) {
    return opcode == OP_GATEWAY_COMMAND
        || opcode == OP_GATEWAY_SELECTION_D102
        || opcode == OP_GATEWAY_SELECTION_F707;
  }

  public static long skippedPositionHits() {
    return SKIPPED_POSITION_HITS.get();
  }

  public static long rejectedPayloadHits() {
    return REJECTED_PAYLOAD_HITS.get();
  }

  public static void resetMetrics() {
    SKIPPED_POSITION_HITS.set(0L);
    REJECTED_PAYLOAD_HITS.set(0L);
    LAST_WARN_MS.clear();
  }

  private static long logWindowMs() {
    long configured = Long.getLong("jfzr.l056.prechar.logWindowMs", DEFAULT_LOG_WINDOW_MS);
    return Math.max(0L, configured);
  }

  private static boolean tryAcquireWarnWindow(int opcode, long nowMs, long windowMs) {
    AtomicLong slot = LAST_WARN_MS.computeIfAbsent(opcode, ignored -> new AtomicLong(0L));
    while (true) {
      long previous = slot.get();
      if (previous > 0L && nowMs - previous < windowMs) {
        return false;
      }
      if (slot.compareAndSet(previous, nowMs)) {
        return true;
      }
    }
  }
}
