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
import org.jfzr.expansion.l020.L020TitleCollectionCodec.ItemCollectionEntry;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.TitleEntry;
import org.jfzr.protocol.Packet;

/**
 * Per-session short-window dirty-bit coalescer for L020 title and collection S2C pushes.
 */
public final class L020SessionBadgeCoalescer {
  public static final long DEFAULT_WINDOW_MILLIS = 150L;

  private record CriticalEvent(long eventSeq, Packet packet) {}

  private record ActiveTitlesSnapshot(
      String accountId, String playerId, String groupId, Map<String, TitleEntry> titles) {
    private ActiveTitlesSnapshot {
      titles = L020TitleCollectionCodec.copyTitleMap(titles);
    }
  }

  private static final class SessionBuffer {
    private SessionAudience audience;
    private long windowDeadlineMillis = Long.MAX_VALUE;
    private final List<CriticalEvent> criticalEvents = new ArrayList<>();
    private final LinkedHashMap<String, ActiveTitlesSnapshot> dirtyTitleGroups =
        new LinkedHashMap<>();
    private boolean itemCollectionDirty;
    private final LinkedHashMap<String, ItemCollectionEntry> itemCollectionEntries =
        new LinkedHashMap<>();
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

    boolean matchesAudience(long accountOid, int characterOid) {
      return audience != null
          && audience.accountOid() == accountOid
          && audience.characterOid() == characterOid;
    }
  }

  private final long windowMillis;
  private final LongSupplier clockMillis;
  private final ConcurrentHashMap<String, SessionBuffer> buffers = new ConcurrentHashMap<>();
  private final AtomicLong eventSeqGenerator = new AtomicLong(0L);

  public L020SessionBadgeCoalescer() {
    this(DEFAULT_WINDOW_MILLIS, System::currentTimeMillis);
  }

  public L020SessionBadgeCoalescer(long windowMillis, LongSupplier clockMillis) {
    if (windowMillis < 0L) {
      throw new IllegalArgumentException("windowMillis must be non-negative: " + windowMillis);
    }
    this.windowMillis = windowMillis;
    this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis must not be null");
  }

  public long windowMillis() {
    return windowMillis;
  }

  public void bindSession(SessionAudience audience) {
    Objects.requireNonNull(audience, "audience must not be null");
    buffers.compute(
        audience.sessionId(),
        (key, existing) -> {
          if (existing == null) {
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
    SessionBuffer buffer = buffers.get(sessionId);
    if (buffer == null || packet == null) {
      return false;
    }
    long now = clockMillis.getAsLong();
    synchronized (buffer) {
      if (!buffer.matchesAudience(accountOid, characterOid)) {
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
      Map<String, TitleEntry> titles) {
    SessionBuffer buffer = buffers.get(sessionId);
    if (buffer == null) {
      return false;
    }
    String safeGroup = groupId == null ? "" : groupId;
    Map<String, TitleEntry> safeTitles = L020TitleCollectionCodec.copyTitleMap(titles);
    long now = clockMillis.getAsLong();
    synchronized (buffer) {
      if (!buffer.matchesAudience(accountOid, characterOid)) {
        return false;
      }
      buffer.dirtyTitleGroups.put(
          safeGroup, new ActiveTitlesSnapshot(accountId, playerId, safeGroup, safeTitles));
      buffer.touchWindow(now, windowMillis);
      return true;
    }
  }

  public boolean markItemCollectionDirty(
      String sessionId, long accountOid, int characterOid, ItemCollectionEntry entry) {
    if (entry == null) {
      throw new IllegalArgumentException("ItemCollectionEntry must not be null");
    }
    return markItemCollectionDirty(sessionId, accountOid, characterOid, List.of(entry));
  }

  public boolean markItemCollectionDirty(
      String sessionId,
      long accountOid,
      int characterOid,
      Collection<ItemCollectionEntry> deltaEntries) {
    SessionBuffer buffer = buffers.get(sessionId);
    if (buffer == null) {
      return false;
    }
    List<ItemCollectionEntry> safeDelta = copyDeltaEntries(deltaEntries);
    long now = clockMillis.getAsLong();
    synchronized (buffer) {
      if (!buffer.matchesAudience(accountOid, characterOid)) {
        return false;
      }
      buffer.itemCollectionDirty = true;
      for (ItemCollectionEntry entry : safeDelta) {
        buffer.itemCollectionEntries.put(entry.storageKey(), entry);
      }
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
    SessionBuffer buffer = buffers.get(sessionId);
    if (buffer == null) {
      return false;
    }
    long now = clockMillis.getAsLong();
    synchronized (buffer) {
      if (!buffer.matchesAudience(accountOid, characterOid)) {
        return false;
      }
      buffer.appearanceCollectionDirty = true;
      if (transformIds != null) {
        buffer.transformCollection.addAll(transformIds);
      }
      if (vehicleIds != null) {
        buffer.vehicleCollection.addAll(vehicleIds);
      }
      buffer.touchWindow(now, windowMillis);
      return true;
    }
  }

  public boolean markSummonNpcCountDirty(
      String sessionId, long accountOid, int characterOid, String npcId, long count) {
    SessionBuffer buffer = buffers.get(sessionId);
    if (buffer == null) {
      return false;
    }
    String safeNpcId = npcId == null ? "" : npcId;
    long now = clockMillis.getAsLong();
    synchronized (buffer) {
      if (!buffer.matchesAudience(accountOid, characterOid)) {
        return false;
      }
      buffer.summonNpcCounts.put(safeNpcId, count);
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
      synchronized (buffer) {
        if (buffer.audience != null
            && buffer.isDirty()
            && nowMillis >= buffer.windowDeadlineMillis) {
          drainLocked(buffer, drained);
        }
      }
    }
    return List.copyOf(drained);
  }

  public List<OutgoingFrame> flushSession(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return List.of();
    }
    SessionBuffer buffer = buffers.get(sessionId);
    if (buffer == null) {
      return List.of();
    }
    List<OutgoingFrame> drained = new ArrayList<>();
    synchronized (buffer) {
      if (buffer.audience != null && buffer.isDirty()) {
        drainLocked(buffer, drained);
      }
    }
    return List.copyOf(drained);
  }

  public boolean hasPending(String sessionId) {
    SessionBuffer buffer = buffers.get(sessionId);
    if (buffer == null) {
      return false;
    }
    synchronized (buffer) {
      return buffer.isDirty();
    }
  }

  private void drainLocked(SessionBuffer buffer, List<OutgoingFrame> out) {
    SessionAudience target = buffer.audience;
    for (CriticalEvent event : buffer.criticalEvents) {
      out.add(toFrame(target, event.eventSeq(), event.packet()));
    }
    for (ActiveTitlesSnapshot snap : buffer.dirtyTitleGroups.values()) {
      Packet packet =
          L020TitleCollectionCodec.encodePartialListPlayersActiveTitles(
              snap.accountId(), snap.playerId(), snap.groupId(), snap.titles());
      out.add(toFrame(target, eventSeqGenerator.incrementAndGet(), packet));
    }
    if (buffer.itemCollectionDirty) {
      List<Packet> chunks =
          L020TitleCollectionCodec.encodeSyncItemCollectionInfoChunked(
              List.copyOf(buffer.itemCollectionEntries.values()));
      for (Packet chunk : chunks) {
        out.add(toFrame(target, eventSeqGenerator.incrementAndGet(), chunk));
      }
    }
    if (buffer.appearanceCollectionDirty) {
      Packet packet =
          L020TitleCollectionCodec.encodeSyncAppearanceChangeCollectionInfo(
              new ArrayList<>(buffer.transformCollection),
              new ArrayList<>(buffer.vehicleCollection));
      out.add(toFrame(target, eventSeqGenerator.incrementAndGet(), packet));
    }
    for (Map.Entry<String, Long> entry : buffer.summonNpcCounts.entrySet()) {
      Packet packet =
          L020TitleCollectionCodec.encodeSummonNpcCollectCountsChanged(
              entry.getKey(), entry.getValue());
      out.add(toFrame(target, eventSeqGenerator.incrementAndGet(), packet));
    }
    buffer.clearPending();
  }

  private static List<ItemCollectionEntry> copyDeltaEntries(
      Collection<ItemCollectionEntry> deltaEntries) {
    if (deltaEntries == null || deltaEntries.isEmpty()) {
      return List.of();
    }
    List<ItemCollectionEntry> copy = new ArrayList<>(deltaEntries.size());
    for (ItemCollectionEntry entry : deltaEntries) {
      if (entry == null) {
        throw new IllegalArgumentException("ItemCollectionEntry must not be null");
      }
      copy.add(entry);
    }
    return List.copyOf(copy);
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
