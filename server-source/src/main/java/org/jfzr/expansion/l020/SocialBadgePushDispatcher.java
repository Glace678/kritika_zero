/* 【模块职责】协调称号与图鉴 6 条 S2C 的事件入队、短窗口合帧出队、隐私校验与既有发送器投递。
 * 【上游入口与下游输出】称号/图鉴业务及会话生命周期钩子调入，经 L020FramePrivacyGuard 后投递至既有发送器。
 * 【线程模型与不变量】委派并发安全的合帧器与隐私门禁；不触碰 L019 全服广播与 L021 副本战斗推送。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动调度或投递逻辑后运行 L020TitleCollectionPushTest 验证零错投。
 */

package org.jfzr.expansion.l020;

import io.netty.channel.Channel;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.OutgoingFrame;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.SessionAudience;
import org.jfzr.feature.P12SocialService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * High-level dispatcher closing the real-time S2C feedback loop for L020 title and collection
 * updates with short-window coalescing and audience OID privacy checks.
 */
public final class SocialBadgePushDispatcher {
  private static final Logger LOG = LoggerFactory.getLogger(SocialBadgePushDispatcher.class);
  private static final int SESSION_LOCK_STRIPES = 64;

  @FunctionalInterface
  public interface FrameTransport {
    void send(OutgoingFrame frame);
  }

  private final L020SessionBadgeCoalescer coalescer;
  private final L020FramePrivacyGuard privacyGuard;
  private final FrameTransport transport;
  private final Object[] sessionLocks = new Object[SESSION_LOCK_STRIPES];
  private final AtomicLong deliveryFailureCount = new AtomicLong(0L);

  public SocialBadgePushDispatcher(FrameTransport transport) {
    this(
        new L020SessionBadgeCoalescer(),
        new L020FramePrivacyGuard(),
        transport);
  }

  public SocialBadgePushDispatcher(
      long windowMillis, LongSupplier clockMillis, FrameTransport transport) {
    this(
        new L020SessionBadgeCoalescer(windowMillis, clockMillis),
        new L020FramePrivacyGuard(),
        transport);
  }

  public SocialBadgePushDispatcher(
      L020SessionBadgeCoalescer coalescer,
      L020FramePrivacyGuard privacyGuard,
      FrameTransport transport) {
    this.coalescer = Objects.requireNonNull(coalescer, "coalescer must not be null");
    this.privacyGuard = Objects.requireNonNull(privacyGuard, "privacyGuard must not be null");
    this.transport = Objects.requireNonNull(transport, "transport must not be null");
    for (int i = 0; i < sessionLocks.length; i++) {
      sessionLocks[i] = new Object();
    }
  }

  /** Creates a transport backed by the existing {@link GameContext#sendPacket} sender. */
  public static FrameTransport gameContextTransport(GameContext gameContext) {
    Objects.requireNonNull(gameContext, "gameContext must not be null");
    return frame -> {
      if (frame == null || frame.packet() == null || frame.sessionId() == null) {
        return;
      }
      Session session = gameContext.sessions().get(frame.sessionId());
      if (!isValidGameSession(session, frame)) {
        return;
      }
      gameContext.sendPacket(session, frame.packet());
    };
  }

  /**
   * Rejected legacy overload: bare {@link P12SocialService.SocialPacketPusher} bypasses session
   * and account verification. Use {@link #socialPusherTransport(P12SocialService.SocialPacketPusher,
   * SessionManager)} or {@link #socialPusherTransport(P12SocialService.SocialPacketPusher,
   * Predicate)}.
   */
  @Deprecated(forRemoval = true)
  public static FrameTransport socialPusherTransport(P12SocialService.SocialPacketPusher pusher) {
    Objects.requireNonNull(pusher, "pusher must not be null");
    throw new UnsupportedOperationException(
        "socialPusherTransport requires SessionManager or audienceVerifier to verify session"
            + " and account ownership");
  }

  /**
   * Creates a verified transport backed by {@link P12SocialService.SocialPacketPusher} that
   * validates active {@link Stage#GAME} session ownership before pushing.
   */
  public static FrameTransport socialPusherTransport(
      P12SocialService.SocialPacketPusher pusher, SessionManager sessions) {
    Objects.requireNonNull(pusher, "pusher must not be null");
    Objects.requireNonNull(sessions, "sessions must not be null");
    return socialPusherTransport(
        pusher, frame -> isValidGameSession(sessions.get(frame.sessionId()), frame));
  }

  /**
   * Creates a verified transport backed by {@link P12SocialService.SocialPacketPusher} guarded by
   * an explicit audience verifier callback.
   */
  public static FrameTransport socialPusherTransport(
      P12SocialService.SocialPacketPusher pusher, Predicate<OutgoingFrame> audienceVerifier) {
    Objects.requireNonNull(pusher, "pusher must not be null");
    Objects.requireNonNull(audienceVerifier, "audienceVerifier must not be null");
    return frame -> {
      if (frame == null || frame.packet() == null || !audienceVerifier.test(frame)) {
        return;
      }
      pusher.pushToCharacter(frame.characterOid(), frame.packet().opcode(), frame.packet().body());
    };
  }

  public SessionAudience bindSession(Session session) {
    Objects.requireNonNull(session, "session must not be null");
    return bindSession(session.id(), session.accountId(), session.characterId());
  }

  public SessionAudience bindSession(String sessionId, long accountOid, int characterOid) {
    if (sessionId == null || sessionId.isBlank()) {
      throw new IllegalArgumentException("Invalid sessionId");
    }
    synchronized (sessionLock(sessionId)) {
      SessionAudience audience = privacyGuard.bind(sessionId, accountOid, characterOid);
      coalescer.bindSession(audience);
      return audience;
    }
  }

  public SessionAudience onCharacterSwitch(
      String sessionId, long newAccountOid, int newCharacterOid) {
    if (sessionId == null || sessionId.isBlank()) {
      throw new IllegalArgumentException("Invalid sessionId");
    }
    synchronized (sessionLock(sessionId)) {
      coalescer.unbindSession(sessionId);
      SessionAudience audience = privacyGuard.bind(sessionId, newAccountOid, newCharacterOid);
      coalescer.bindSession(audience);
      return audience;
    }
  }

  public void onSessionUnbind(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return;
    }
    synchronized (sessionLock(sessionId)) {
      privacyGuard.unbind(sessionId);
      coalescer.unbindSession(sessionId);
    }
  }

  public boolean publishCompleteTitleSubGroup(
      String sessionId, long accountOid, int characterOid, String subGroupId) {
    Packet packet = L020TitleCollectionCodec.encodeCompleteTitleSubGroup(subGroupId);
    return coalescer.enqueueCriticalEvent(sessionId, accountOid, characterOid, packet);
  }

  public boolean publishChangeTitleSubGroupStepReward(
      String sessionId, long accountOid, int characterOid, String subGroupId, long newStep) {
    Packet packet =
        L020TitleCollectionCodec.encodeChangeTitleSubGroupStepReward(subGroupId, newStep);
    return coalescer.enqueueCriticalEvent(sessionId, accountOid, characterOid, packet);
  }

  public boolean markActiveTitlesDirty(
      String sessionId,
      long accountOid,
      int characterOid,
      String accountId,
      String playerId,
      String groupId,
      Map<String, String> titles) {
    return coalescer.markActiveTitlesDirty(
        sessionId, accountOid, characterOid, accountId, playerId, groupId, titles);
  }

  public boolean markItemCollectionDirty(
      String sessionId,
      long accountOid,
      int characterOid,
      String collectionKey,
      long collectionValue) {
    if (collectionKey == null || collectionKey.isBlank()) {
      return coalescer.markItemCollectionDirty(sessionId, accountOid, characterOid, null);
    }
    return markItemCollectionDirty(
        sessionId, accountOid, characterOid, Map.of(collectionKey, collectionValue));
  }

  public boolean markItemCollectionDirty(
      String sessionId,
      long accountOid,
      int characterOid,
      Map<String, Long> deltaEntries) {
    return coalescer.markItemCollectionDirty(sessionId, accountOid, characterOid, deltaEntries);
  }

  public boolean markAppearanceCollectionDirty(
      String sessionId,
      long accountOid,
      int characterOid,
      Collection<String> transformIds,
      Collection<String> vehicleIds) {
    return coalescer.markAppearanceCollectionDirty(
        sessionId, accountOid, characterOid, transformIds, vehicleIds);
  }

  public boolean markSummonNpcCountDirty(
      String sessionId, long accountOid, int characterOid, String npcId, long count) {
    return coalescer.markSummonNpcCountDirty(sessionId, accountOid, characterOid, npcId, count);
  }

  public int flushDue() {
    return deliverGuarded(coalescer.flushDue());
  }

  public int flushDue(long nowMillis) {
    return deliverGuarded(coalescer.flushDue(nowMillis));
  }

  public int flushSession(String sessionId) {
    return deliverGuarded(coalescer.flushSession(sessionId));
  }

  public int deliverGuarded(List<OutgoingFrame> frames) {
    if (frames == null || frames.isEmpty()) {
      return 0;
    }
    int delivered = 0;
    for (OutgoingFrame frame : frames) {
      if (!privacyGuard.authorize(frame)) {
        continue;
      }
      try {
        transport.send(frame);
        delivered++;
      } catch (RuntimeException ex) {
        deliveryFailureCount.incrementAndGet();
        LOG.warn(
            "Isolated L020 delivery failure sessionId={} characterOid={} opcode={}",
            frame.sessionId(),
            frame.characterOid(),
            frame.packet() == null ? -1 : frame.packet().opcode(),
            ex);
      }
    }
    return delivered;
  }

  public long deliveryFailureCount() {
    return deliveryFailureCount.get();
  }

  public L020SessionBadgeCoalescer coalescer() {
    return coalescer;
  }

  public L020FramePrivacyGuard privacyGuard() {
    return privacyGuard;
  }

  private Object sessionLock(String sessionId) {
    return sessionLocks[(sessionId.hashCode() & 0x7FFFFFFF) % SESSION_LOCK_STRIPES];
  }

  private static boolean isValidGameSession(Session session, OutgoingFrame frame) {
    if (session == null || session.isRevoked() || session.stage() != Stage.GAME) {
      return false;
    }
    Channel channel = session.channel();
    if (channel == null || !channel.isActive()) {
      return false;
    }
    return session.accountId() == frame.accountOid()
        && session.characterId() == frame.characterOid();
  }
}
