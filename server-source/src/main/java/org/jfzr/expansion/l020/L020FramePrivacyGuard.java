/* 【模块职责】在所有 L020 出队帧发送前执行会话绑定与受众 OID 校验，防止跨会话或切角错投。
 * 【上游入口与下游输出】SocialBadgePushDispatcher 出队后必经本门禁；通过校验才允许调用既有发送器。
 * 【线程模型与不变量】ConcurrentHashMap 维护活跃绑定；账号/角色 OID 或绑定纪元不匹配一律拒绝并计数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整受众校验条件后运行 L020TitleCollectionPushTest 隐私隔离用例。
 */

package org.jfzr.expansion.l020;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.protocol.Packet;

/**
 * Audience OID privacy gate for all dequeued L020 title and collection S2C frames.
 */
public final class L020FramePrivacyGuard {
  public record SessionAudience(
      String sessionId, long accountOid, int characterOid, long bindingEpoch) {}

  public record OutgoingFrame(
      String sessionId,
      long accountOid,
      int characterOid,
      long bindingEpoch,
      long eventSeq,
      Packet packet) {}

  public static final int DEFAULT_MAX_WATERMARK_ENTRIES = 65_536;

  private final int maxWatermarkEntries;
  private final ConcurrentHashMap<String, SessionAudience> activeBindings =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Long> epochWatermarks = new ConcurrentHashMap<>();
  private final AtomicLong globalEpochFloor = new AtomicLong(0L);
  private final AtomicLong allowedCount = new AtomicLong(0L);
  private final AtomicLong rejectedCount = new AtomicLong(0L);

  public L020FramePrivacyGuard() {
    this(DEFAULT_MAX_WATERMARK_ENTRIES);
  }

  public L020FramePrivacyGuard(int maxWatermarkEntries) {
    if (maxWatermarkEntries < 1) {
      throw new IllegalArgumentException(
          "maxWatermarkEntries must be positive: " + maxWatermarkEntries);
    }
    this.maxWatermarkEntries = maxWatermarkEntries;
  }

  public SessionAudience bind(String sessionId, long accountOid, int characterOid) {
    if (sessionId == null || sessionId.isBlank() || accountOid <= 0L || characterOid <= 0) {
      throw new IllegalArgumentException("Invalid session audience binding parameters");
    }
    SessionAudience bound =
        activeBindings.compute(
            sessionId,
            (key, existing) -> {
              long existingEpoch = existing == null ? 0L : existing.bindingEpoch();
              long lastEpoch = epochWatermarks.getOrDefault(key, 0L);
              long baseEpoch = Math.max(Math.max(existingEpoch, lastEpoch), globalEpochFloor.get());
              long nextEpoch = baseEpoch + 1L;
              epochWatermarks.put(key, nextEpoch);
              return new SessionAudience(key, accountOid, characterOid, nextEpoch);
            });
    pruneWatermarksIfNeeded();
    return bound;
  }

  public void unbind(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return;
    }
    activeBindings.computeIfPresent(
        sessionId,
        (key, existing) -> {
          epochWatermarks.merge(key, existing.bindingEpoch(), Math::max);
          return null;
        });
    pruneWatermarksIfNeeded();
  }

  public int watermarkSize() {
    return epochWatermarks.size();
  }

  private void pruneWatermarksIfNeeded() {
    if (epochWatermarks.size() <= maxWatermarkEntries) {
      return;
    }
    int excess = epochWatermarks.size() - maxWatermarkEntries;
    for (var entry : epochWatermarks.entrySet()) {
      if (excess <= 0) {
        break;
      }
      String sid = entry.getKey();
      if (activeBindings.containsKey(sid)) {
        continue;
      }
      Long evicted = entry.getValue();
      if (evicted != null) {
        globalEpochFloor.accumulateAndGet(evicted, Math::max);
      }
      if (epochWatermarks.remove(sid, evicted)) {
        excess--;
      }
    }
  }

  public SessionAudience currentAudience(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return null;
    }
    return activeBindings.get(sessionId);
  }

  public boolean authorize(OutgoingFrame frame) {
    if (!isValidFrame(frame)) {
      rejectedCount.incrementAndGet();
      return false;
    }
    SessionAudience bound = activeBindings.get(frame.sessionId());
    if (bound == null) {
      rejectedCount.incrementAndGet();
      return false;
    }
    boolean matches =
        bound.accountOid() == frame.accountOid()
            && bound.characterOid() == frame.characterOid()
            && bound.bindingEpoch() == frame.bindingEpoch();
    if (!matches) {
      rejectedCount.incrementAndGet();
      return false;
    }
    allowedCount.incrementAndGet();
    return true;
  }

  public long allowedCount() {
    return allowedCount.get();
  }

  public long rejectedCount() {
    return rejectedCount.get();
  }

  private static boolean isValidFrame(OutgoingFrame frame) {
    if (frame == null || frame.packet() == null) {
      return false;
    }
    if (frame.sessionId() == null || frame.sessionId().isBlank()) {
      return false;
    }
    if (frame.accountOid() <= 0L || frame.characterOid() <= 0) {
      return false;
    }
    return L020TitleCollectionCodec.isL020Opcode(frame.packet().opcode());
  }
}
