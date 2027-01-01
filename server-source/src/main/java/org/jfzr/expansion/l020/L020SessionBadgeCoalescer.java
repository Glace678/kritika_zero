/* 【模块职责】按在线会话维护短窗口脏位合帧缓冲与关键解锁有序队列，断线或切角时清空残留。
 * 【上游入口与下游输出】SocialBadgePushDispatcher 写入脏位或关键事件，按窗口到期出队交给隐私门禁。
 * 【线程模型与不变量】会话映射并发安全，单会话槽位细粒度加锁；永不丢弃关键解锁帧，不乱序。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更合并策略或窗口边界后运行 L020TitleCollectionPushTest。
 */

package org.jfzr.expansion.l020;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.OutgoingFrame;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.SessionAudience;
import org.jfzr.protocol.Packet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-session short-window dirty-bit coalescer for L020 title and collection S2C pushes.
 */
public final class L020SessionBadgeCoalescer {
  private static final Logger LOG = LoggerFactory.getLogger(L020SessionBadgeCoalescer.class);

  public static final long DEFAULT_WINDOW_MILLIS = 150L;
  public static final int DEFAULT_MAX_SESSIONS = 16_384;
  public static final int DEFAULT_MAX_CRITICAL_EVENTS_PER_SESSION = 256;
  public static final int DEFAULT_MAX_COLLECTION_ENTRIES_PER_SESSION = 4_096;

  private record CriticalEvent(long eventSeq, Packet packet) {}

  private record ActiveTitlesSnapshot(
      String accountId, String playerId, String groupId, Map<String, String> titles) {}

  private record PendingSnapshot(
      SessionAudience target,
      List<CriticalEvent> criticalEvents,
      List<ActiveTitlesSnapshot> dirtyTitleGroups,
      boolean itemCollectionDirty,
      Map<String, Long> itemCollectionEntries,
      boolean appearanceCollectionDirty,
      List<String> transformCollection,
      List<String> vehicleCollection,
      Map<String, Long> summonNpcCounts) {}

  private static final class SessionBuffer {
    private SessionAudience audience;
    private long windowDeadlineMillis = Long.MAX_VALUE;
    private final List<CriticalEvent> criticalEvents = new ArrayList<>();
    private final LinkedHashMap<String, ActiveTitlesSnapshot> dirtyTitleGroups =
        new LinkedHashMap<>();
    private boolean itemCollectionDirty;
    private final LinkedHashMap<String, Long> itemCollectionEntries = new LinkedHashMap<>();
    private boolean appearanceCollectionDirty;
    private final LinkedHashSet<String> transformCollection = new LinkedHashSet<>();
    private final LinkedHashSet<String> vehicleCollection = new LinkedHashSet<>();
    private final LinkedHashMap<String, Long> summonNpcCounts = new LinkedHashMap<>();

    SessionBuffer(SessionAudience initialAudience) {
      this.audience = initialAudience;
    }

    boolean isDirty() {
      return !criticalEvents.isEmpty()
          || !dirtyTitleGroups.isEmpty()
          || itemCollectionDirty
          || appearanceCollectionDirty
          || !summonNpcCounts.isEmpty();
    }

    void touchWindow(long nowMillis, long windowMillis) {
      if (windowDeadlineMillis == Long.MAX_VALUE) {
        windowDeadlineMillis = nowMillis + windowMillis;
      }
    }

    void clearPending() {
      windowDeadlineMillis = Long.MAX_VALUE;
      criticalEvents.clear();
      dirtyTitleGroups.clear();
      itemCollectionDirty = false;
      itemCollectionEntries.clear();
      appearanceCollectionDirty = false;
      transformCollection.clear();
      vehicleCollection.clear();
      summonNpcCounts.clear();
    }

    PendingSnapshot snapshotAndClear() {
      PendingSnapshot snapshot =
          new PendingSnapshot(
              audience,
              List.copyOf(criticalEvents),
              List.copyOf(dirtyTitleGroups.values()),
              itemCollectionDirty,
              new LinkedHashMap<>(itemCollectionEntries),
              appearanceCollectionDirty,
              List.copyOf(transformCollection),
              List.copyOf(vehicleCollection),
              new LinkedHashMap<>(summonNpcCounts));
      clearPending();
      return snapshot;
    }

    boolean matchesAudience(long accountOid, int characterOid) {
      return audience != null
          && audience.accountOid() == accountOid
          && audience.characterOid() == characterOid;
    }
  }

  private final long windowMillis;
  private final LongSupplier clockMillis;
  private final int maxSessions;
  private final int maxCriticalEventsPerSession;
  private final int maxCollectionEntriesPerSession;
  private final ConcurrentHashMap<String, SessionBuffer> buffers = new ConcurrentHashMap<>();
  private final AtomicLong eventSeqGenerator = new AtomicLong(0L);
  private final AtomicLong encodeFailureCount = new AtomicLong(0L);
  private final AtomicLong rejectedInputCount = new AtomicLong(0L);
  private final AtomicLong capacityRejectedCount = new AtomicLong(0L);

  public L020SessionBadgeCoalescer() {
    this(DEFAULT_WINDOW_MILLIS, System::currentTimeMillis);
  }

  public L020SessionBadgeCoalescer(long windowMillis, LongSupplier clockMillis) {
    this(
        windowMillis,
        clockMillis,
        DEFAULT_MAX_SESSIONS,
        DEFAULT_MAX_CRITICAL_EVENTS_PER_SESSION,
        DEFAULT_MAX_COLLECTION_ENTRIES_PER_SESSION);
  }

  public L020SessionBadgeCoalescer(
      long windowMillis,
      LongSupplier clockMillis,
      int maxSessions,
      int maxCriticalEventsPerSession,
      int maxCollectionEntriesPerSession) {
    if (windowMillis < 0L) {
      throw new IllegalArgumentException("windowMillis must be non-negative: " + windowMillis);
    }
    if (maxSessions < 1 || maxCriticalEventsPerSession < 1 || maxCollectionEntriesPerSession < 1) {
      throw new IllegalArgumentException("Capacity limits must be positive");
    }
    this.windowMillis = windowMillis;
    this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis must not be null");
    this.maxSessions = maxSessions;
    this.maxCriticalEventsPerSession = maxCriticalEventsPerSession;
    this.maxCollectionEntriesPerSession = maxCollectionEntriesPerSession;
  }

  public long windowMillis() {
    return windowMillis;
  }

  public int sessionCount() {
    return buffers.size();
  }

  public long encodeFailureCount() {
    return encodeFailureCount.get();
  }

  public long rejectedInputCount() {
    return rejectedInputCount.get();
  }

  public long capacityRejectedCount() {
    return capacityRejectedCount.get();
  }

  public void bindSession(SessionAudience audience) {
    Objects.requireNonNull(audience, "audience must not be null");
    buffers.compute(
        audience.sessionId(),
        (key, existing) -> {
          if (existing == null) {
            if (buffers.size() >= maxSessions) {
              capacityRejectedCount.incrementAndGet();
              return null;
            }
            return new SessionBuffer(audience);
          }
          synchronized (existing) {
            existing.clearPending();
            existing.audience = audience;
          }
          return existing;
        });
  }

  public void unbindSession(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return;
    }
    SessionBuffer removed = buffers.remove(sessionId);
    if (removed != null) {
      synchronized (removed) {
        removed.clearPending();
        removed.audience = null;
      }
    }
  }

  public boolean enqueueCriticalEvent(
      String sessionId, long accountOid, int characterOid, Packet packet) {
    if (sessionId == null || sessionId.isBlank() || packet == null) {
      rejectedInputCount.incrementAndGet();
      return false;
    }
    SessionBuffer buffer = buffers.get(sessionId);
    if (buffer == null) {
      return false;
    }
    long now = clockMillis.getAsLong();
    synchronized (buffer) {
      if (!buffer.matchesAudience(accountOid, characterOid)) {
        return false;
      }
      if (buffer.criticalEvents.size() >= maxCriticalEventsPerSession) {
        capacityRejectedCount.incrementAndGet();
        return false;
      }
      long seq = eventSeqGenerator.incrementAndGet();
      buffer.criticalEvents.add(new CriticalEvent(seq, packet));
      buffer.touchWindow(now, windowMillis);
      return true;
    }
  }

  public boolean markActiveTitlesDirty(
      String sessionId,
      long accountOid,
      int characterOid,
      String accountId,
      String playerId,
      String groupId,
      Map<String, String> titles) {
    if (L020BadgeInputSanitizer.isBlank(sessionId)
        || L020BadgeInputSanitizer.isBlank(groupId)
        || titles == null) {
      rejectedInputCount.incrementAndGet();
      return false;
    }
    Map<String, String> copiedTitles =
        L020BadgeInputSanitizer.copyValidatedStringMap(
            titles, maxCollectionEntriesPerSession, rejectedInputCount, capacityRejectedCount);
    if (copiedTitles == null) {
      return false;
    }
    SessionBuffer buffer = buffers.get(sessionId);
    if (buffer == null) {
      return false;
    }
    long now = clockMillis.getAsLong();
    synchronized (buffer) {
      if (!buffer.matchesAudience(accountOid, characterOid)) {
        return false;
      }
      if (!buffer.dirtyTitleGroups.containsKey(groupId)
          && buffer.dirtyTitleGroups.size() >= maxCollectionEntriesPerSession) {
        capacityRejectedCount.incrementAndGet();
        return false;
      }
      buffer.dirtyTitleGroups.put(
          groupId,
          new ActiveTitlesSnapshot(
              L020BadgeInputSanitizer.nonNull(accountId),
              L020BadgeInputSanitizer.nonNull(playerId),
              groupId,
              copiedTitles));
      buffer.touchWindow(now, windowMillis);
      return true;
    }
  }

  public boolean markItemCollectionDirty(
      String sessionId,
      long accountOid,
      int characterOid,
      Map<String, Long> deltaEntries) {
    if (L020BadgeInputSanitizer.isBlank(sessionId) || deltaEntries == null) {
      rejectedInputCount.incrementAndGet();
      return false;
    }
    Map<String, Long> validated =
        L020BadgeInputSanitizer.copyValidatedU32Map(
            deltaEntries,
            maxCollectionEntriesPerSession,
            rejectedInputCount,
            capacityRejectedCount);
    if (validated == null) {
      return false;
    }
    SessionBuffer buffer = buffers.get(sessionId);
    if (buffer == null) {
      return false;
    }
    long now = clockMillis.getAsLong();
    synchronized (buffer) {
      if (!buffer.matchesAudience(accountOid, characterOid)) {
        return false;
      }
      if (L020BadgeInputSanitizer.exceedsMapCap(
          buffer.itemCollectionEntries, validated, maxCollectionEntriesPerSession)) {
        capacityRejectedCount.incrementAndGet();
        return false;
      }
      buffer.itemCollectionDirty = true;
      buffer.itemCollectionEntries.putAll(validated);
      buffer.touchWindow(now, windowMillis);
      return true;
    }
  }

  public boolean markAppearanceCollectionDirty(
      String sessionId,
      long accountOid,
      int characterOid,
      Collection<String> transformIds,
      Collection<String> vehicleIds) {
    if (L020BadgeInputSanitizer.isBlank(sessionId)
        || (transformIds == null && vehicleIds == null)) {
      rejectedInputCount.incrementAndGet();
      return false;
    }
    List<String> safeTransforms =
        L020BadgeInputSanitizer.copyValidatedIdList(
            transformIds,
            maxCollectionEntriesPerSession,
            rejectedInputCount,
            capacityRejectedCount);
    List<String> safeVehicles =
        L020BadgeInputSanitizer.copyValidatedIdList(
            vehicleIds, maxCollectionEntriesPerSession, rejectedInputCount, capacityRejectedCount);
    if (safeTransforms == null || safeVehicles == null) {
      return false;
    }
    SessionBuffer buffer = buffers.get(sessionId);
    if (buffer == null) {
      return false;
    }
    long now = clockMillis.getAsLong();
    synchronized (buffer) {
      if (!buffer.matchesAudience(accountOid, characterOid)) {
        return false;
      }
      if (L020BadgeInputSanitizer.exceedsSetCap(
              buffer.transformCollection, safeTransforms, maxCollectionEntriesPerSession)
          || L020BadgeInputSanitizer.exceedsSetCap(
              buffer.vehicleCollection, safeVehicles, maxCollectionEntriesPerSession)) {
        capacityRejectedCount.incrementAndGet();
        return false;
      }
      buffer.appearanceCollectionDirty = true;
      buffer.transformCollection.addAll(safeTransforms);
      buffer.vehicleCollection.addAll(safeVehicles);
      buffer.touchWindow(now, windowMillis);
      return true;
    }
  }

  public boolean markSummonNpcCountDirty(
      String sessionId, long accountOid, int characterOid, String npcId, long count) {
    if (L020BadgeInputSanitizer.isBlank(sessionId)
        || L020BadgeInputSanitizer.isBlank(npcId)
        || !L020BadgeInputSanitizer.isValidU32(count)) {
      rejectedInputCount.incrementAndGet();
      return false;
    }
    SessionBuffer buffer = buffers.get(sessionId);
    if (buffer == null) {
      return false;
    }
    long now = clockMillis.getAsLong();
    synchronized (buffer) {
      if (!buffer.matchesAudience(accountOid, characterOid)) {
        return false;
      }
      if (!buffer.summonNpcCounts.containsKey(npcId)
          && buffer.summonNpcCounts.size() >= maxCollectionEntriesPerSession) {
        capacityRejectedCount.incrementAndGet();
        return false;
      }
      buffer.summonNpcCounts.put(npcId, count);
      buffer.touchWindow(now, windowMillis);
      return true;
    }
  }

  public List<OutgoingFrame> flushDue() {
    return flushDue(clockMillis.getAsLong());
  }

  public List<OutgoingFrame> flushDue(long nowMillis) {
    List<OutgoingFrame> drained = new ArrayList<>();
    for (SessionBuffer buffer : buffers.values()) {
      drainSessionIsolated(buffer, nowMillis, true, drained);
    }
    return List.copyOf(drained);
  }

  public List<OutgoingFrame> flushSession(String sessionId) {
    if (L020BadgeInputSanitizer.isBlank(sessionId)) {
      return List.of();
    }
    SessionBuffer buffer = buffers.get(sessionId);
    if (buffer == null) {
      return List.of();
    }
    List<OutgoingFrame> drained = new ArrayList<>();
    drainSessionIsolated(buffer, Long.MAX_VALUE, false, drained);
    return List.copyOf(drained);
  }

  public boolean hasPending(String sessionId) {
    if (L020BadgeInputSanitizer.isBlank(sessionId)) {
      return false;
    }
    SessionBuffer buffer = buffers.get(sessionId);
    if (buffer == null) {
      return false;
    }
    synchronized (buffer) {
      return buffer.isDirty();
    }
  }

  private void drainSessionIsolated(
      SessionBuffer buffer, long nowMillis, boolean checkDeadline, List<OutgoingFrame> out) {
    PendingSnapshot snapshot = null;
    try {
      synchronized (buffer) {
        boolean due = !checkDeadline || nowMillis >= buffer.windowDeadlineMillis;
        if (buffer.audience != null && buffer.isDirty() && due) {
          snapshot = buffer.snapshotAndClear();
        }
      }
      if (snapshot == null) {
        return;
      }
      List<OutgoingFrame> sessionFrames = new ArrayList<>();
      encodeSnapshot(snapshot, sessionFrames);
      out.addAll(sessionFrames);
    } catch (RuntimeException ex) {
      encodeFailureCount.incrementAndGet();
      String sid = snapshot == null ? "unknown" : snapshot.target().sessionId();
      LOG.warn("Isolated L020 coalescer encode failure for sessionId={}", sid, ex);
    }
  }

  private void encodeSnapshot(PendingSnapshot snapshot, List<OutgoingFrame> out) {
    SessionAudience target = snapshot.target();
    for (CriticalEvent event : snapshot.criticalEvents()) {
      out.add(toFrame(target, event.eventSeq(), event.packet()));
    }
    for (ActiveTitlesSnapshot snap : snapshot.dirtyTitleGroups()) {
      Packet packet =
          L020TitleCollectionCodec.encodePartialListPlayersActiveTitles(
              snap.accountId(), snap.playerId(), snap.groupId(), snap.titles());
      out.add(toFrame(target, eventSeqGenerator.incrementAndGet(), packet));
    }
    if (snapshot.itemCollectionDirty()) {
      Packet packet =
          L020TitleCollectionCodec.encodeSyncItemCollectionInfo(snapshot.itemCollectionEntries());
      out.add(toFrame(target, eventSeqGenerator.incrementAndGet(), packet));
    }
    if (snapshot.appearanceCollectionDirty()) {
      Packet packet =
          L020TitleCollectionCodec.encodeSyncAppearanceChangeCollectionInfo(
              snapshot.transformCollection(), snapshot.vehicleCollection());
      out.add(toFrame(target, eventSeqGenerator.incrementAndGet(), packet));
    }
    for (Map.Entry<String, Long> entry : snapshot.summonNpcCounts().entrySet()) {
      Packet packet =
          L020TitleCollectionCodec.encodeSummonNpcCollectCountsChanged(
              entry.getKey(), entry.getValue());
      out.add(toFrame(target, eventSeqGenerator.incrementAndGet(), packet));
    }
  }

  private static OutgoingFrame toFrame(SessionAudience target, long seq, Packet packet) {
    return new OutgoingFrame(
        target.sessionId(),
        target.accountOid(),
        target.characterOid(),
        target.bindingEpoch(),
        seq,
        packet);
  }
}
