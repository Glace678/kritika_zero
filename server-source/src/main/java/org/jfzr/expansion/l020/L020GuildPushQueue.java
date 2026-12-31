// 【模块职责】管理每会话公会推帧短窗口合帧队列、脏位与撤销纪元隔离状态。
// 【上游入口与下游输出】L020GuildPushModule 入队、撤销与出队；对齐 SocialBadgePushDispatcher 短窗口合帧语义。
// 【线程模型与不变量】每会话状态通过独立锁串行化；退会/被踢/解散立增撤销纪元、清脏位并销毁旧队列。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更合帧或撤销规则后运行 L020GuildIsolationPushTest 验证 0 帧泄露。

package org.jfzr.expansion.l020;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.AudienceSubject;
import org.jfzr.protocol.Packet;

final class L020GuildPushQueue {
  static final int DIRTY_INFO = 1;
  static final int DIRTY_MEMBER = 1 << 1;
  static final int DIRTY_CONTRIBUTION = 1 << 2;
  static final int DIRTY_NOTICE = 1 << 3;

  private static final long MAX_U32 = 0xFFFFFFFFL;

  private final long coalesceWindowMs;
  private final ConcurrentHashMap<Long, SessionState> sessions = new ConcurrentHashMap<>();
  private final AtomicLong coalescedContributionCount = new AtomicLong();

  L020GuildPushQueue(long coalesceWindowMs) {
    if (coalesceWindowMs < 0L) {
      throw new IllegalArgumentException("coalesceWindowMs must be >= 0");
    }
    this.coalesceWindowMs = coalesceWindowMs;
  }

  record StampedFrame(
      long guildOid, long revocationEpoch, AudienceSubject audienceSubject, Packet packet) {}

  private record InfoKey(long guildOid, int changeType, int changeName) {}

  private record ContributionKey(long guildOid, String playerId) {}

  private record ContributionEntry(
      long guildOid,
      long epoch,
      AudienceSubject audienceSubject,
      String playerId,
      long deltaPoint) {}

  private record InfoEntry(
      long guildOid,
      long epoch,
      AudienceSubject audienceSubject,
      L020GuildPushCodec.MyGuildInfoChanged payload) {}

  private record NoticeEntry(
      long guildOid,
      long epoch,
      AudienceSubject audienceSubject,
      L020GuildPushCodec.GuildNoticeChanged payload) {}

  private record MemberEntry(
      long guildOid,
      long epoch,
      AudienceSubject audienceSubject,
      L020GuildPushCodec.MemberInfoChanged payload) {}

  private static final class SessionState {
    long revocationEpoch = 1L;
    long boundGuildOid = 0L;
    int dirtyMask = 0;
    long windowOpenedAtMs = -1L;
    final Map<InfoKey, InfoEntry> pendingInfo = new LinkedHashMap<>();
    final Map<ContributionKey, ContributionEntry> pendingContribution = new LinkedHashMap<>();
    final Map<Long, NoticeEntry> pendingNotice = new LinkedHashMap<>();
    final List<MemberEntry> pendingMembers = new ArrayList<>();

    boolean isEmpty() {
      return pendingInfo.isEmpty()
          && pendingContribution.isEmpty()
          && pendingNotice.isEmpty()
          && pendingMembers.isEmpty();
    }

    void openWindowIfNeeded(long nowMs) {
      if (windowOpenedAtMs < 0L) {
        windowOpenedAtMs = nowMs;
      }
    }

    void clearPendingForGuild(long guildOid) {
      if (guildOid <= 0L) {
        pendingInfo.clear();
        pendingContribution.clear();
        pendingNotice.clear();
        pendingMembers.clear();
        dirtyMask = 0;
        windowOpenedAtMs = -1L;
        return;
      }
      pendingInfo.entrySet().removeIf(entry -> entry.getKey().guildOid() == guildOid);
      pendingContribution.entrySet().removeIf(entry -> entry.getKey().guildOid() == guildOid);
      pendingNotice.remove(guildOid);
      pendingMembers.removeIf(entry -> entry.guildOid() == guildOid);
      recomputeDirtyMask();
    }

    void recomputeDirtyMask() {
      int mask = 0;
      if (!pendingInfo.isEmpty()) {
        mask |= DIRTY_INFO;
      }
      if (!pendingMembers.isEmpty()) {
        mask |= DIRTY_MEMBER;
      }
      if (!pendingContribution.isEmpty()) {
        mask |= DIRTY_CONTRIBUTION;
      }
      if (!pendingNotice.isEmpty()) {
        mask |= DIRTY_NOTICE;
      }
      dirtyMask = mask;
      if (mask == 0) {
        windowOpenedAtMs = -1L;
      }
    }
  }

  long currentEpoch(long characterId) {
    SessionState state = sessions.get(characterId);
    if (state == null) {
      return 1L;
    }
    synchronized (state) {
      return state.revocationEpoch;
    }
  }

  int dirtyMask(long characterId) {
    SessionState state = sessions.get(characterId);
    if (state == null) {
      return 0;
    }
    synchronized (state) {
      return state.dirtyMask;
    }
  }

  long coalescedContributionCount() {
    return coalescedContributionCount.get();
  }

  long revoke(long characterId, long guildOid) {
    SessionState state = stateOf(characterId);
    synchronized (state) {
      state.revocationEpoch++;
      if (guildOid <= 0L || state.boundGuildOid == guildOid) {
        state.boundGuildOid = 0L;
      }
      state.clearPendingForGuild(guildOid);
      return state.revocationEpoch;
    }
  }

  void enqueueInfo(
      long characterId,
      long guildOid,
      AudienceSubject audienceSubject,
      L020GuildPushCodec.MyGuildInfoChanged payload,
      long nowMs) {
    SessionState state = stateOf(characterId);
    synchronized (state) {
      state.boundGuildOid = guildOid;
      state.openWindowIfNeeded(nowMs);
      InfoKey key = new InfoKey(guildOid, payload.changeType(), payload.changeName());
      state.pendingInfo.put(
          key, new InfoEntry(guildOid, state.revocationEpoch, audienceSubject, payload));
      state.dirtyMask |= DIRTY_INFO;
    }
  }

  void enqueueContribution(
      long characterId,
      long guildOid,
      AudienceSubject audienceSubject,
      L020GuildPushCodec.NoticeGuildContribution payload,
      long nowMs) {
    SessionState state = stateOf(characterId);
    synchronized (state) {
      state.boundGuildOid = guildOid;
      state.openWindowIfNeeded(nowMs);
      ContributionKey key = new ContributionKey(guildOid, payload.playerId());
      ContributionEntry existing = state.pendingContribution.get(key);
      long mergedDelta = payload.deltaPoint();
      if (existing != null && existing.epoch() == state.revocationEpoch) {
        mergedDelta = Math.min(MAX_U32, existing.deltaPoint() + payload.deltaPoint());
        coalescedContributionCount.incrementAndGet();
      }
      state.pendingContribution.put(
          key,
          new ContributionEntry(
              guildOid, state.revocationEpoch, audienceSubject, payload.playerId(), mergedDelta));
      state.dirtyMask |= DIRTY_CONTRIBUTION;
    }
  }

  void enqueueNotice(
      long characterId,
      long guildOid,
      AudienceSubject audienceSubject,
      L020GuildPushCodec.GuildNoticeChanged payload,
      long nowMs) {
    SessionState state = stateOf(characterId);
    synchronized (state) {
      state.boundGuildOid = guildOid;
      state.openWindowIfNeeded(nowMs);
      state.pendingNotice.put(
          guildOid, new NoticeEntry(guildOid, state.revocationEpoch, audienceSubject, payload));
      state.dirtyMask |= DIRTY_NOTICE;
    }
  }

  void enqueueMember(
      long characterId,
      long guildOid,
      AudienceSubject audienceSubject,
      L020GuildPushCodec.MemberInfoChanged payload,
      long nowMs) {
    SessionState state = stateOf(characterId);
    synchronized (state) {
      state.boundGuildOid = guildOid;
      state.openWindowIfNeeded(nowMs);
      state.pendingMembers.add(
          new MemberEntry(guildOid, state.revocationEpoch, audienceSubject, payload));
      state.dirtyMask |= DIRTY_MEMBER;
    }
  }

  List<Long> trackedCharacters() {
    return List.copyOf(sessions.keySet());
  }

  List<StampedFrame> drain(long characterId, long nowMs, boolean force) {
    SessionState state = sessions.get(characterId);
    if (state == null) {
      return List.of();
    }
    synchronized (state) {
      if (state.isEmpty()) {
        return List.of();
      }
      if (!force && nowMs - state.windowOpenedAtMs < coalesceWindowMs) {
        return List.of();
      }
      return buildAndClearLocked(state);
    }
  }

  private List<StampedFrame> buildAndClearLocked(SessionState state) {
    List<StampedFrame> frames = new ArrayList<>();
    for (InfoEntry info : state.pendingInfo.values()) {
      frames.add(
          new StampedFrame(
              info.guildOid(),
              info.epoch(),
              info.audienceSubject(),
              L020GuildPushCodec.encodeMyGuildInfoChanged(info.payload())));
    }
    for (ContributionEntry contribution : state.pendingContribution.values()) {
      L020GuildPushCodec.NoticeGuildContribution merged =
          new L020GuildPushCodec.NoticeGuildContribution(
              contribution.playerId(), contribution.deltaPoint());
      frames.add(
          new StampedFrame(
              contribution.guildOid(),
              contribution.epoch(),
              contribution.audienceSubject(),
              L020GuildPushCodec.encodeNoticeGuildContribution(merged)));
    }
    for (NoticeEntry notice : state.pendingNotice.values()) {
      frames.add(
          new StampedFrame(
              notice.guildOid(),
              notice.epoch(),
              notice.audienceSubject(),
              L020GuildPushCodec.encodeGuildNoticeChanged(notice.payload())));
    }
    for (MemberEntry member : state.pendingMembers) {
      frames.add(
          new StampedFrame(
              member.guildOid(),
              member.epoch(),
              member.audienceSubject(),
              L020GuildPushCodec.encodeMemberInfoChanged(member.payload())));
    }
    state.pendingInfo.clear();
    state.pendingContribution.clear();
    state.pendingNotice.clear();
    state.pendingMembers.clear();
    state.dirtyMask = 0;
    state.windowOpenedAtMs = -1L;
    return frames;
  }

  private SessionState stateOf(long characterId) {
    return sessions.computeIfAbsent(characterId, ignored -> new SessionState());
  }
}
