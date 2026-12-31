/* 【模块职责】在所有 L020 出队帧发送前执行会话绑定与受众 OID 校验，防止跨会话或切角错投。
 * 【上游入口与下游输出】SocialBadgePushDispatcher 出队后必经本门禁；通过校验才允许调用既有发送器。
 * 【线程模型与不变量】ConcurrentHashMap 维护活跃绑定；账号/角色 OID 或绑定纪元不匹配一律拒绝并计数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整受众校验条件后运行 L020TitleCollectionPushTest 隐私隔离用例。
 */

package org.jfzr.expansion.l020;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * Audience OID privacy gate for all dequeued L020 title, collection, daily todo, and battle-pass
 * S2C frames.
 */
public final class L020FramePrivacyGuard {
  public static final Set<Integer> DAILY_BATTLE_PASS_OPCODES =
      Set.of(0x8F32, 0x0E58, 0x5584, 0xF95E);

  public record SessionAudience(
      String sessionId, long accountOid, int characterOid, long bindingEpoch) {}

  public record OutgoingFrame(
      String sessionId,
      long accountOid,
      int characterOid,
      long bindingEpoch,
      long eventSeq,
      Packet packet) {}

  private final ConcurrentHashMap<String, SessionAudience> activeBindings =
      new ConcurrentHashMap<>();
  private final AtomicLong allowedCount = new AtomicLong(0L);
  private final AtomicLong rejectedCount = new AtomicLong(0L);

  public static boolean isDailyBattlePassOpcode(int opcode) {
    return DAILY_BATTLE_PASS_OPCODES.contains(opcode);
  }

  public SessionAudience bind(String sessionId, long accountOid, int characterOid) {
    if (sessionId == null || sessionId.isBlank() || accountOid <= 0L || characterOid <= 0) {
      throw new IllegalArgumentException("Invalid session audience binding parameters");
    }
    return activeBindings.compute(
        sessionId,
        (key, existing) -> {
          long nextEpoch = existing == null ? 1L : existing.bindingEpoch() + 1L;
          return new SessionAudience(key, accountOid, characterOid, nextEpoch);
        });
  }

  public void unbind(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return;
    }
    activeBindings.remove(sessionId);
  }

  public SessionAudience currentAudience(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return null;
    }
    return activeBindings.get(sessionId);
  }

  /** Authorizes an outgoing frame against both live session state and active binding epoch. */
  public boolean authorize(Session session, OutgoingFrame frame) {
    if (!isLiveSessionMatch(session, frame)) {
      rejectedCount.incrementAndGet();
      return false;
    }
    return authorize(frame);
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

  void recordRejected() {
    rejectedCount.incrementAndGet();
  }

  public long allowedCount() {
    return allowedCount.get();
  }

  public long rejectedCount() {
    return rejectedCount.get();
  }

  private static boolean isLiveSessionMatch(Session session, OutgoingFrame frame) {
    if (session == null || frame == null || session.isRevoked()) {
      return false;
    }
    return session.id() != null
        && session.id().equals(frame.sessionId())
        && session.accountId() == frame.accountOid()
        && session.characterId() == frame.characterOid();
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
    int opcode = frame.packet().opcode();
    return L020TitleCollectionCodec.isL020Opcode(opcode) || isDailyBattlePassOpcode(opcode);
  }
}
