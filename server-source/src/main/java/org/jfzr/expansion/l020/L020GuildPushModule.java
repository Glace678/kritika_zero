// 【模块职责】协调公会 4 条轻量实时推帧、触发器升级差值侦测与双阶段防窃听撤销屏障。
// 【上游入口与下游输出】只读查询 game_guild/guild_member/p3_guild_xp，经短窗口合帧与成员二次断言投递至在线会话。
// 【线程模型与不变量】入队与出队双阶段均校验当前公会成员资格与撤销纪元；前成员在任何竞态下 0 帧泄露。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁写入存量共享表；变更屏障逻辑后运行 L020GuildIsolationPushTest。

package org.jfzr.expansion.l020;

import io.netty.channel.Channel;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L020GuildPushModule {
  public static final long DEFAULT_COALESCE_WINDOW_MS = 50L;
  public static final int DEFAULT_MAX_PENDING_MEMBERS =
      L020GuildPushQueue.DEFAULT_MAX_PENDING_MEMBERS;

  private static final Logger log = LoggerFactory.getLogger(L020GuildPushModule.class);

  private final Database database;
  private final Supplier<Collection<Session>> onlineSessions;
  private final BiConsumer<Session, Packet> packetSink;
  private final LongSupplier clockMs;
  private final L020GuildPushQueue queue;
  private final L020FramePrivacyGuard_PR872 privacyGuard;
  private final BiPredicate<Long, Long> membershipVerifier;
  private final ConcurrentHashMap<Long, GuildProgressSnapshot> progressWatermarks =
      new ConcurrentHashMap<>();

  private final AtomicLong deliveredCount = new AtomicLong();
  private final AtomicLong droppedByEpochCount = new AtomicLong();
  private final AtomicLong droppedByMembershipCount = new AtomicLong();
  private final AtomicLong droppedBySessionGuardCount = new AtomicLong();
  private final AtomicLong flushFailureCount = new AtomicLong();

  public record GuildProgressSnapshot(int level, int xp) {}

  public record BarrierStats(
      long delivered,
      long droppedByEpoch,
      long droppedByMembership,
      long coalescedContributions) {}

  public L020GuildPushModule(
      Database database,
      Supplier<Collection<Session>> onlineSessions,
      BiConsumer<Session, Packet> packetSink,
      LongSupplier clockMs,
      long coalesceWindowMs) {
    this(
        database,
        onlineSessions,
        packetSink,
        clockMs,
        coalesceWindowMs,
        new L020FramePrivacyGuard_PR872(),
        DEFAULT_MAX_PENDING_MEMBERS,
        null);
  }

  public L020GuildPushModule(
      Database database,
      Supplier<Collection<Session>> onlineSessions,
      BiConsumer<Session, Packet> packetSink,
      LongSupplier clockMs,
      long coalesceWindowMs,
      L020FramePrivacyGuard_PR872 privacyGuard) {
    this(
        database,
        onlineSessions,
        packetSink,
        clockMs,
        coalesceWindowMs,
        privacyGuard,
        DEFAULT_MAX_PENDING_MEMBERS,
        null);
  }

  public L020GuildPushModule(
      Database database,
      Supplier<Collection<Session>> onlineSessions,
      BiConsumer<Session, Packet> packetSink,
      LongSupplier clockMs,
      long coalesceWindowMs,
      L020FramePrivacyGuard_PR872 privacyGuard,
      int maxPendingMembers,
      BiPredicate<Long, Long> membershipVerifier) {
    this.database = Objects.requireNonNull(database, "database");
    this.onlineSessions = Objects.requireNonNull(onlineSessions, "onlineSessions");
    this.packetSink = Objects.requireNonNull(packetSink, "packetSink");
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    this.privacyGuard = Objects.requireNonNull(privacyGuard, "privacyGuard");
    this.queue = new L020GuildPushQueue(coalesceWindowMs, maxPendingMembers);
    this.membershipVerifier =
        membershipVerifier != null ? membershipVerifier : this::isCurrentMember;
  }

  public static L020GuildPushModule forGameContext(GameContext context) {
    Objects.requireNonNull(context, "context");
    return new L020GuildPushModule(
        context.database(),
        () -> context.sessions().all(),
        context::sendPacket,
        System::currentTimeMillis,
        DEFAULT_COALESCE_WINDOW_MS);
  }

  public L020FramePrivacyGuard_PR872 privacyGuard() {
    return privacyGuard;
  }

  public Optional<L020FramePrivacyGuard_PR872.AudienceSubject> onSessionBind(Session session) {
    if (!isEligibleGuildSession(session)) {
      return Optional.empty();
    }
    return privacyGuard.tryBindSession(session);
  }

  public void onSessionDisconnect(Session session) {
    if (session == null) {
      return;
    }
    privacyGuard.unbindSession(session);
    int characterId = session.characterId();
    if (characterId > 0) {
      queue.onSessionDisconnect(characterId);
    }
  }

  public void onSessionDisconnect(long characterId) {
    if (characterId <= 0L) {
      return;
    }
    queue.onSessionDisconnect(characterId);
    for (Session session : onlineSessions.get()) {
      if (session != null && session.characterId() == characterId) {
        privacyGuard.unbindSession(session);
      }
    }
  }

  public GuildProgressSnapshot primeGuildProgress(long guildOid) {
    if (guildOid <= 0L) {
      return null;
    }
    GuildProgressSnapshot snapshot = readGuildProgress(guildOid);
    if (snapshot != null) {
      progressWatermarks.put(guildOid, snapshot);
    }
    return snapshot;
  }

  public int observeGuildProgress(long guildOid, long actorCharacterId, String actorPlayerId) {
    if (guildOid <= 0L) {
      return 0;
    }
    GuildProgressSnapshot current = readGuildProgress(guildOid);
    if (current == null) {
      progressWatermarks.remove(guildOid);
      return 0;
    }
    GuildProgressSnapshot previous = advanceProgressWatermark(guildOid, current);
    if (previous == null) {
      return 0;
    }
    int enqueued = 0;
    int xpDelta = current.xp() - previous.xp();
    if (xpDelta > 0 && actorPlayerId != null && !actorPlayerId.isEmpty()) {
      enqueued +=
          publishContribution(
              guildOid, new L020GuildPushCodec.NoticeGuildContribution(actorPlayerId, xpDelta));
    }
    if (current.level() > previous.level()) {
      L020GuildPushCodec.MyGuildInfoChanged levelUp =
          new L020GuildPushCodec.MyGuildInfoChanged(
              L020GuildPushCodec.CHANGE_TYPE_INT,
              L020GuildPushCodec.GUILD_CHANGE_LEVEL,
              "",
              false,
              current.level());
      enqueued += publishGuildInfoChanged(guildOid, levelUp);
    }
    return enqueued;
  }

  private GuildProgressSnapshot advanceProgressWatermark(
      long guildOid, GuildProgressSnapshot current) {
    GuildProgressSnapshot[] previousHolder = new GuildProgressSnapshot[1];
    progressWatermarks.compute(
        guildOid,
        (ignored, prev) -> {
          if (prev == null) {
            return current;
          }
          if (isProgressAdvance(prev, current)) {
            previousHolder[0] = prev;
            return current;
          }
          return prev;
        });
    return previousHolder[0];
  }

  private static boolean isProgressAdvance(
      GuildProgressSnapshot prev, GuildProgressSnapshot current) {
    return current.level() > prev.level()
        || (current.level() == prev.level() && current.xp() > prev.xp());
  }

  public int publishGuildInfoChanged(
      long guildOid, L020GuildPushCodec.MyGuildInfoChanged payload) {
    Objects.requireNonNull(payload, "payload");
    long now = clockMs.getAsLong();
    Set<Long> members = resolveOnlineEnrolledMembers(guildOid);
    for (long characterId : members) {
      queue.enqueueInfo(characterId, guildOid, payload, now);
    }
    return members.size();
  }

  public int publishContribution(
      long guildOid, L020GuildPushCodec.NoticeGuildContribution payload) {
    Objects.requireNonNull(payload, "payload");
    long now = clockMs.getAsLong();
    Set<Long> members = resolveOnlineEnrolledMembers(guildOid);
    for (long characterId : members) {
      queue.enqueueContribution(characterId, guildOid, payload, now);
    }
    return members.size();
  }

  public int publishGuildNoticeChanged(
      long guildOid, String guildId, String writerPlayerId, String title, String content) {
    L020GuildPushCodec.GuildNoticeChanged payload =
        new L020GuildPushCodec.GuildNoticeChanged(guildId, writerPlayerId, title, content);
    long now = clockMs.getAsLong();
    Set<Long> members = resolveOnlineEnrolledMembers(guildOid);
    for (long characterId : members) {
      queue.enqueueNotice(characterId, guildOid, payload, now);
    }
    return members.size();
  }

  public int publishMemberInfoChanged(
      long guildOid,
      String guildId,
      String playerId,
      int changeName,
      String changeValue,
      long causeEnum) {
    L020GuildPushCodec.MemberInfoChanged payload =
        new L020GuildPushCodec.MemberInfoChanged(
            guildId, playerId, changeName, changeValue, causeEnum);
    long now = clockMs.getAsLong();
    Set<Long> members = resolveOnlineEnrolledMembers(guildOid);
    for (long characterId : members) {
      queue.enqueueMember(characterId, guildOid, payload, now);
    }
    return members.size();
  }

  public long onMemberLeft(long guildOid, long characterId) {
    if (characterId <= 0L) {
      return 0L;
    }
    return queue.revoke(characterId, guildOid);
  }

  public long onMemberKicked(long guildOid, long characterId) {
    if (characterId <= 0L) {
      return 0L;
    }
    return queue.revoke(characterId, guildOid);
  }

  public void onGuildDisbanded(long guildOid, Collection<Long> formerMemberCharacterIds) {
    if (guildOid > 0L) {
      progressWatermarks.remove(guildOid);
    }
    if (formerMemberCharacterIds != null) {
      for (Long characterId : formerMemberCharacterIds) {
        if (characterId != null && characterId > 0L) {
          queue.revoke(characterId, guildOid);
        }
      }
    }
    for (long trackedCharacterId : queue.trackedCharacters()) {
      queue.revoke(trackedCharacterId, guildOid);
    }
  }

  public int dispatchCoalescedBatch(long characterId, long nowMs) {
    return deliverDrained(characterId, queue.drain(characterId, nowMs, false));
  }

  public int flushSession(long characterId) {
    return deliverDrained(characterId, queue.drain(characterId, clockMs.getAsLong(), true));
  }

  public int flushDue() {
    return flushTrackedCharacters(false);
  }

  public int flushAllNow() {
    return flushTrackedCharacters(true);
  }

  private int flushTrackedCharacters(boolean force) {
    long now = clockMs.getAsLong();
    int delivered = 0;
    for (long characterId : queue.trackedCharacters()) {
      try {
        delivered += deliverDrained(characterId, queue.drain(characterId, now, force));
      } catch (RuntimeException failure) {
        flushFailureCount.incrementAndGet();
        log.warn(
            "L020 guild push flush failed for characterId={}: {}",
            characterId,
            failure.getMessage(),
            failure);
      }
    }
    return delivered;
  }

  public long sessionRevocationEpoch(long characterId) {
    return queue.currentEpoch(characterId);
  }

  public int sessionDirtyMask(long characterId) {
    return queue.dirtyMask(characterId);
  }

  public boolean isCharacterTracked(long characterId) {
    return queue.isTracked(characterId);
  }

  public int pendingMemberCount(long characterId) {
    return queue.pendingMemberCount(characterId);
  }

  public long droppedBySessionGuardCount() {
    return droppedBySessionGuardCount.get();
  }

  public long droppedPendingMemberCount() {
    return queue.droppedPendingMemberCount();
  }

  public long flushFailureCount() {
    return flushFailureCount.get();
  }

  public BarrierStats stats() {
    return new BarrierStats(
        deliveredCount.get(),
        droppedByEpochCount.get(),
        droppedByMembershipCount.get(),
        queue.coalescedContributionCount());
  }

  public boolean isCurrentMember(long characterId, long guildOid) {
    return L020GuildReadQueries.isCurrentMember(database, characterId, guildOid);
  }

  static boolean isEligibleGuildSession(Session session) {
    if (session == null || session.isRevoked() || session.stage() != Stage.GAME) {
      return false;
    }
    Channel channel = session.channel();
    return channel != null
        && channel.isActive()
        && session.accountId() > 0L
        && session.characterId() > 0;
  }

  private int deliverDrained(long characterId, List<L020GuildPushQueue.StampedFrame> frames) {
    if (frames.isEmpty()) {
      return 0;
    }
    Session targetSession = findOnlineSession(characterId);
    L020FramePrivacyGuard_PR872.AudienceSubject expectedSubject =
        resolveExpectedSubject(targetSession, characterId);
    if (expectedSubject == null) {
      droppedBySessionGuardCount.addAndGet(frames.size());
      return 0;
    }
    int delivered = 0;
    for (L020GuildPushQueue.StampedFrame frame : frames) {
      if (verifyAndDeliver(characterId, targetSession, expectedSubject, frame)) {
        delivered++;
      }
    }
    return delivered;
  }

  private L020FramePrivacyGuard_PR872.AudienceSubject resolveExpectedSubject(
      Session targetSession, long characterId) {
    if (!isEligibleGuildSession(targetSession) || targetSession.characterId() != characterId) {
      return null;
    }
    long boundEpoch = privacyGuard.currentEpoch(targetSession);
    if (boundEpoch > 0L) {
      return new L020FramePrivacyGuard_PR872.AudienceSubject(
          targetSession.accountId(), targetSession.characterId(), boundEpoch);
    }
    return privacyGuard.tryBindSession(targetSession).orElse(null);
  }

  private boolean verifyAndDeliver(
      long characterId,
      Session targetSession,
      L020FramePrivacyGuard_PR872.AudienceSubject expectedSubject,
      L020GuildPushQueue.StampedFrame frame) {
    if (queue.currentEpoch(characterId) != frame.revocationEpoch()) {
      droppedByEpochCount.incrementAndGet();
      return false;
    }
    if (!membershipVerifier.test(characterId, frame.guildOid())) {
      queue.revoke(characterId, frame.guildOid());
      droppedByMembershipCount.incrementAndGet();
      return false;
    }
    if (queue.currentEpoch(characterId) != frame.revocationEpoch()) {
      droppedByEpochCount.incrementAndGet();
      return false;
    }
    if (!isEligibleGuildSession(targetSession) || targetSession.characterId() != characterId) {
      droppedBySessionGuardCount.incrementAndGet();
      return false;
    }
    if (!privacyGuard.guardedSend(targetSession, expectedSubject, frame.packet(), packetSink)) {
      droppedBySessionGuardCount.incrementAndGet();
      return false;
    }
    deliveredCount.incrementAndGet();
    return true;
  }

  private Set<Long> resolveOnlineEnrolledMembers(long guildOid) {
    if (guildOid <= 0L) {
      return Set.of();
    }
    Set<Long> dbMembers = readCurrentMemberIds(guildOid);
    if (dbMembers.isEmpty()) {
      return Set.of();
    }
    Set<Long> enrolledOnline = new HashSet<>();
    for (Session session : onlineSessions.get()) {
      if (!isEligibleGuildSession(session)) {
        continue;
      }
      long cid = session.characterId();
      if (dbMembers.contains(cid)) {
        enrolledOnline.add(cid);
      }
    }
    return enrolledOnline;
  }

  private Session findOnlineSession(long characterId) {
    for (Session session : onlineSessions.get()) {
      if (isEligibleGuildSession(session) && session.characterId() == characterId) {
        return session;
      }
    }
    return null;
  }

  private Set<Long> readCurrentMemberIds(long guildOid) {
    return L020GuildReadQueries.readCurrentMemberIds(database, guildOid);
  }

  private GuildProgressSnapshot readGuildProgress(long guildOid) {
    return L020GuildReadQueries.readGuildProgress(database, guildOid);
  }
}
