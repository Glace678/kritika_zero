// 【模块职责】协调公会 4 条轻量实时推帧、触发器升级差值侦测与双阶段防窃听撤销屏障。
// 【上游入口与下游输出】只读查询 game_guild/guild_member/p3_guild_xp，经短窗口合帧与成员二次断言投递至在线会话。
// 【线程模型与不变量】入队与出队双阶段均校验当前公会成员资格与撤销纪元；前成员在任何竞态下 0 帧泄露。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁写入存量共享表；变更屏障逻辑后运行 L020GuildIsolationPushTest。

package org.jfzr.expansion.l020;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jfzr.data.Database;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.AudienceSubject;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L020GuildPushModule {
  public static final long DEFAULT_COALESCE_WINDOW_MS = 50L;

  private final Database database;
  private final Supplier<Collection<Session>> onlineSessions;
  private final BiConsumer<Session, Packet> packetSink;
  private final LongSupplier clockMs;
  private final L020GuildPushQueue queue;
  private final L020FramePrivacyGuard privacyGuard;
  private final ConcurrentHashMap<Long, GuildProgressSnapshot> progressWatermarks =
      new ConcurrentHashMap<>();

  private final AtomicLong deliveredCount = new AtomicLong();
  private final AtomicLong droppedByEpochCount = new AtomicLong();
  private final AtomicLong droppedByMembershipCount = new AtomicLong();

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
    this(database, onlineSessions, packetSink, clockMs, coalesceWindowMs, null);
  }

  public L020GuildPushModule(
      Database database,
      Supplier<Collection<Session>> onlineSessions,
      BiConsumer<Session, Packet> packetSink,
      LongSupplier clockMs,
      long coalesceWindowMs,
      L020FramePrivacyGuard privacyGuard) {
    this.database = Objects.requireNonNull(database, "database");
    this.onlineSessions = Objects.requireNonNull(onlineSessions, "onlineSessions");
    this.packetSink = Objects.requireNonNull(packetSink, "packetSink");
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    this.queue = new L020GuildPushQueue(coalesceWindowMs);
    this.privacyGuard = privacyGuard;
  }

  public static L020GuildPushModule forGameContext(GameContext context) {
    return forGameContext(context, null);
  }

  public static L020GuildPushModule forGameContext(
      GameContext context, L020FramePrivacyGuard privacyGuard) {
    Objects.requireNonNull(context, "context");
    return new L020GuildPushModule(
        context.database(),
        () -> context.sessions().all(),
        context::sendPacket,
        System::currentTimeMillis,
        DEFAULT_COALESCE_WINDOW_MS,
        privacyGuard);
  }

  public L020FramePrivacyGuard privacyGuard() {
    return privacyGuard;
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
    GuildProgressSnapshot previous = progressWatermarks.put(guildOid, current);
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

  public int publishGuildInfoChanged(
      long guildOid, L020GuildPushCodec.MyGuildInfoChanged payload) {
    Objects.requireNonNull(payload, "payload");
    long now = clockMs.getAsLong();
    Set<Long> members = resolveOnlineEnrolledMembers(guildOid);
    for (long characterId : members) {
      queue.enqueueInfo(characterId, guildOid, captureSubject(characterId), payload, now);
    }
    return members.size();
  }

  public int publishContribution(
      long guildOid, L020GuildPushCodec.NoticeGuildContribution payload) {
    Objects.requireNonNull(payload, "payload");
    long now = clockMs.getAsLong();
    Set<Long> members = resolveOnlineEnrolledMembers(guildOid);
    for (long characterId : members) {
      queue.enqueueContribution(characterId, guildOid, captureSubject(characterId), payload, now);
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
      queue.enqueueNotice(characterId, guildOid, captureSubject(characterId), payload, now);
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
      queue.enqueueMember(characterId, guildOid, captureSubject(characterId), payload, now);
    }
    return members.size();
  }

  public long onSessionUnbind(long characterId) {
    if (characterId <= 0L) {
      return 0L;
    }
    return queue.revoke(characterId, 0L);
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
    long now = clockMs.getAsLong();
    int delivered = 0;
    for (long characterId : queue.trackedCharacters()) {
      delivered += deliverDrained(characterId, queue.drain(characterId, now, false));
    }
    return delivered;
  }

  public int flushAllNow() {
    long now = clockMs.getAsLong();
    int delivered = 0;
    for (long characterId : queue.trackedCharacters()) {
      delivered += deliverDrained(characterId, queue.drain(characterId, now, true));
    }
    return delivered;
  }

  public long sessionRevocationEpoch(long characterId) {
    return queue.currentEpoch(characterId);
  }

  public int sessionDirtyMask(long characterId) {
    return queue.dirtyMask(characterId);
  }

  public BarrierStats stats() {
    return new BarrierStats(
        deliveredCount.get(),
        droppedByEpochCount.get(),
        droppedByMembershipCount.get(),
        queue.coalescedContributionCount());
  }

  public boolean isCurrentMember(long characterId, long guildOid) {
    if (characterId <= 0L || guildOid <= 0L) {
      return false;
    }
    String sql =
        "SELECT 1 FROM guild_member m JOIN game_guild g ON g.id = m.guild_id"
            + " WHERE m.character_id = ? AND m.guild_id = ? LIMIT 1";
    try (Connection connection = database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, characterId);
      statement.setLong(2, guildOid);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read-only guild membership check failed", failure);
    }
  }

  private int deliverDrained(long characterId, List<L020GuildPushQueue.StampedFrame> frames) {
    if (frames.isEmpty()) {
      return 0;
    }
    Session targetSession = findOnlineSession(characterId);
    if (targetSession == null) {
      return 0;
    }
    int delivered = 0;
    for (L020GuildPushQueue.StampedFrame frame : frames) {
      if (verifyAndDeliver(characterId, targetSession, frame)) {
        delivered++;
      }
    }
    return delivered;
  }

  private boolean verifyAndDeliver(
      long characterId, Session targetSession, L020GuildPushQueue.StampedFrame frame) {
    if (queue.currentEpoch(characterId) != frame.revocationEpoch()) {
      droppedByEpochCount.incrementAndGet();
      return false;
    }
    if (!isCurrentMember(characterId, frame.guildOid())) {
      queue.revoke(characterId, frame.guildOid());
      droppedByMembershipCount.incrementAndGet();
      return false;
    }
    if (privacyGuard != null) {
      if (!privacyGuard.guardedSend(
          targetSession, frame.audienceSubject(), frame.packet(), packetSink)) {
        return false;
      }
    } else {
      packetSink.accept(targetSession, frame.packet());
    }
    deliveredCount.incrementAndGet();
    return true;
  }

  private AudienceSubject captureSubject(long characterId) {
    if (privacyGuard == null) {
      return null;
    }
    Session target = findOnlineSession(characterId);
    return target == null ? null : privacyGuard.currentSubject(target);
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
      if (session == null) {
        continue;
      }
      long cid = session.characterId();
      if (cid > 0L && dbMembers.contains(cid)) {
        enrolledOnline.add(cid);
      }
    }
    return enrolledOnline;
  }

  private Session findOnlineSession(long characterId) {
    for (Session session : onlineSessions.get()) {
      if (session != null && session.characterId() == characterId) {
        return session;
      }
    }
    return null;
  }

  private Set<Long> readCurrentMemberIds(long guildOid) {
    String sql =
        "SELECT m.character_id FROM guild_member m JOIN game_guild g ON g.id = m.guild_id"
            + " WHERE m.guild_id = ?";
    Set<Long> memberIds = new HashSet<>();
    try (Connection connection = database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, guildOid);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          memberIds.add(rows.getLong(1));
        }
      }
      return memberIds;
    } catch (SQLException failure) {
      throw new IllegalStateException("Read-only guild member scan failed", failure);
    }
  }

  private GuildProgressSnapshot readGuildProgress(long guildOid) {
    String sql =
        "SELECT g.level, COALESCE(x.xp, 0) FROM game_guild g"
            + " LEFT JOIN p3_guild_xp x ON x.gid = g.id WHERE g.id = ?";
    try (Connection connection = database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, guildOid);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new GuildProgressSnapshot(rows.getInt(1), rows.getInt(2));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read-only guild progress query failed", failure);
    }
  }
}
