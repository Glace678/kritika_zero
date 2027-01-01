/* 【模块职责】统一托管主城 5 类天象同步入口与定时跃迁广播，结合窗口缓存与防风暴限流向主城会话下发帧。
 * 【上游入口与下游输出】供进城/回城/传送/切线/定时任务调用；向注入的 Consumer<byte[]> 输出共享预编码帧。
 * 【线程模型与不变量】线程安全，单会话异常隔离不阻断批量广播，副本会话永不误推天象增量帧。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增入口或修改广播上限后须运行 L022TownWeatherSyncTest 全量验证。
 */

package org.jfzr.expansion.l022;

import java.time.Clock;
import java.util.Collection;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.jfzr.expansion.l022.L022StormGuard.Decision;
import org.jfzr.expansion.l022.L022WeatherSnapshotCache.CachedWindowSnapshot;
import org.jfzr.feature.zenith.TownWeatherClockService;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L022TownWeatherSyncHub {
  public static final int DEFAULT_MAX_RECIPIENTS_PER_TICK = 1_000;
  public static final long DEFAULT_EVICT_INTERVAL_MS = 60_000L;

  private static final Logger log = LoggerFactory.getLogger(L022TownWeatherSyncHub.class);

  public enum EntryTrigger {
    TOWN_ENTER,
    VILLAGE_RETURN,
    TOWN_TRAVEL,
    CHANNEL_HANDOFF,
    TRANSITION_BROADCAST
  }

  public enum SuppressReason {
    NONE,
    NOT_IN_TOWN,
    COOLDOWN_SUPPRESSED,
    RATE_LIMIT_SUPPRESSED,
    VERSION_UP_TO_DATE,
    BATCH_CAP_REACHED,
    SEND_FAILED
  }

  public record TownRecipient(
      long sessionKey, String zoneId, boolean inTown, Consumer<byte[]> sender) {
    public TownRecipient {
      if (zoneId == null || zoneId.isBlank()) {
        throw new IllegalArgumentException("zoneId must be non-blank");
      }
    }
  }

  public record SyncDispatchResult(
      EntryTrigger trigger,
      boolean dispatched,
      SuppressReason suppressReason,
      CachedWindowSnapshot snapshot,
      String zoneId) {}

  public record BroadcastReport(
      CachedWindowSnapshot snapshot,
      int sentCount,
      int skippedNonTown,
      int skippedUpToDate,
      int suppressedByGuard,
      int deferredByCap,
      int failedCount) {}

  private final Clock clock;
  private final L022WeatherSnapshotCache snapshotCache;
  private final L022StormGuard stormGuard;
  private final Consumer<byte[]> defaultSender;
  private final int maxRecipientsPerTick;
  private final long evictIntervalMs;
  private final AtomicLong lastEvictMs = new AtomicLong(Long.MIN_VALUE);

  public L022TownWeatherSyncHub(TownWeatherClockService clockService) {
    this(
        Clock.systemUTC(),
        new L022WeatherSnapshotCache(clockService),
        new L022StormGuard(),
        null,
        DEFAULT_MAX_RECIPIENTS_PER_TICK,
        DEFAULT_EVICT_INTERVAL_MS);
  }

  public L022TownWeatherSyncHub(
      Clock clock,
      L022WeatherSnapshotCache snapshotCache,
      L022StormGuard stormGuard,
      Consumer<byte[]> defaultSender,
      int maxRecipientsPerTick,
      long evictIntervalMs) {
    this.clock = Objects.requireNonNull(clock, "clock required");
    this.snapshotCache = Objects.requireNonNull(snapshotCache, "snapshotCache required");
    this.stormGuard = Objects.requireNonNull(stormGuard, "stormGuard required");
    this.defaultSender = defaultSender;
    if (maxRecipientsPerTick <= 0 || evictIntervalMs <= 0L) {
      throw new IllegalArgumentException("maxRecipientsPerTick and evictIntervalMs must be positive");
    }
    this.maxRecipientsPerTick = maxRecipientsPerTick;
    this.evictIntervalMs = evictIntervalMs;
  }

  public SyncDispatchResult onTownEnter(Session session, String zoneId) {
    return onTownEnter(session, zoneId, defaultSender);
  }

  public SyncDispatchResult onTownEnter(
      Session session, String zoneId, Consumer<byte[]> sender) {
    return dispatchEntry(
        EntryTrigger.TOWN_ENTER, toRecipient(session, zoneId, true, sender), clock.millis(), false);
  }

  public SyncDispatchResult onTownEnter(TownRecipient recipient, long nowEpochMs) {
    return dispatchEntry(EntryTrigger.TOWN_ENTER, recipient, nowEpochMs, false);
  }

  public SyncDispatchResult onVillageReturn(Session session, String zoneId) {
    return onVillageReturn(session, zoneId, defaultSender);
  }

  public SyncDispatchResult onVillageReturn(
      Session session, String zoneId, Consumer<byte[]> sender) {
    return dispatchEntry(
        EntryTrigger.VILLAGE_RETURN,
        toRecipient(session, zoneId, true, sender),
        clock.millis(),
        false);
  }

  public SyncDispatchResult onVillageReturn(TownRecipient recipient, long nowEpochMs) {
    return dispatchEntry(EntryTrigger.VILLAGE_RETURN, recipient, nowEpochMs, false);
  }

  public SyncDispatchResult onTownTravel(Session session, String zoneId) {
    return onTownTravel(session, zoneId, defaultSender);
  }

  public SyncDispatchResult onTownTravel(
      Session session, String zoneId, Consumer<byte[]> sender) {
    return dispatchEntry(
        EntryTrigger.TOWN_TRAVEL, toRecipient(session, zoneId, true, sender), clock.millis(), false);
  }

  public SyncDispatchResult onTownTravel(TownRecipient recipient, long nowEpochMs) {
    return dispatchEntry(EntryTrigger.TOWN_TRAVEL, recipient, nowEpochMs, false);
  }

  public SyncDispatchResult onChannelHandoff(Session session, String zoneId) {
    return onChannelHandoff(session, zoneId, defaultSender);
  }

  public SyncDispatchResult onChannelHandoff(
      Session session, String zoneId, Consumer<byte[]> sender) {
    Objects.requireNonNull(session, "session required");
    return dispatchEntry(
        EntryTrigger.CHANNEL_HANDOFF,
        toRecipient(session, zoneId, session.villageEntry(), sender),
        clock.millis(),
        true);
  }

  public SyncDispatchResult onChannelHandoff(
      TownRecipient recipient, long nowEpochMs, boolean forceReconnect) {
    return dispatchEntry(EntryTrigger.CHANNEL_HANDOFF, recipient, nowEpochMs, forceReconnect);
  }

  public BroadcastReport tickTransitionBroadcast(
      long nowEpochMs, Collection<TownRecipient> recipients) {
    maybeEvictStale(nowEpochMs);
    CachedWindowSnapshot snapshot = snapshotCache.getOrRefresh(nowEpochMs);
    if (recipients == null || recipients.isEmpty()) {
      return new BroadcastReport(snapshot, 0, 0, 0, 0, 0, 0);
    }
    byte[] sharedPayload = snapshot.sharedEncodedPayload();
    int sent = 0;
    int skippedNonTown = 0;
    int skippedUpToDate = 0;
    int suppressed = 0;
    int deferred = 0;
    int failed = 0;

    for (TownRecipient recipient : recipients) {
      if (recipient == null || !recipient.inTown()) {
        skippedNonTown++;
        continue;
      }
      if (stormGuard.lastDeliveredVersion(recipient.sessionKey()) == snapshot.snapshotVersion()) {
        skippedUpToDate++;
        continue;
      }
      if (sent >= maxRecipientsPerTick) {
        deferred++;
        continue;
      }
      if (deliverSafely(recipient, sharedPayload)) {
        stormGuard.recordServerBroadcastDelivery(
            recipient.sessionKey(), snapshot.snapshotVersion(), nowEpochMs);
        sent++;
      } else {
        failed++;
      }
    }
    return new BroadcastReport(snapshot, sent, skippedNonTown, skippedUpToDate, suppressed, deferred, failed);
  }

  public L022WeatherSnapshotCache snapshotCache() {
    return snapshotCache;
  }

  public L022StormGuard stormGuard() {
    return stormGuard;
  }

  public static long resolveSessionKey(Session session) {
    Objects.requireNonNull(session, "session required");
    if (session.accountId() > 0L) {
      return session.accountId();
    }
    if (session.characterId() > 0) {
      return session.characterId();
    }
    return fnv1a64(session.toString());
  }

  private SyncDispatchResult dispatchEntry(
      EntryTrigger trigger,
      TownRecipient recipient,
      long nowEpochMs,
      boolean forceReconnect) {
    Objects.requireNonNull(recipient, "recipient required");
    CachedWindowSnapshot snapshot = snapshotCache.getOrRefresh(nowEpochMs);
    if (!recipient.inTown()) {
      return new SyncDispatchResult(
          trigger, false, SuppressReason.NOT_IN_TOWN, snapshot, recipient.zoneId());
    }
    Decision decision =
        stormGuard.checkEntryPush(
            recipient.sessionKey(), snapshot.snapshotVersion(), nowEpochMs, forceReconnect);
    if (decision == Decision.SUPPRESSED_COOLDOWN) {
      return new SyncDispatchResult(
          trigger, false, SuppressReason.COOLDOWN_SUPPRESSED, snapshot, recipient.zoneId());
    }
    if (decision == Decision.SUPPRESSED_RATE_LIMIT) {
      return new SyncDispatchResult(
          trigger, false, SuppressReason.RATE_LIMIT_SUPPRESSED, snapshot, recipient.zoneId());
    }
    boolean ok = deliverSafely(recipient, snapshot.sharedEncodedPayload());
    if (ok) {
      stormGuard.commitDeliveredVersion(
          recipient.sessionKey(), snapshot.snapshotVersion(), nowEpochMs);
    }
    SuppressReason reason = ok ? SuppressReason.NONE : SuppressReason.SEND_FAILED;
    return new SyncDispatchResult(trigger, ok, reason, snapshot, recipient.zoneId());
  }

  private boolean deliverSafely(TownRecipient recipient, byte[] sharedPayload) {
    Consumer<byte[]> targetSender = recipient.sender() != null ? recipient.sender() : defaultSender;
    if (targetSender == null) {
      return true;
    }
    try {
      targetSender.accept(sharedPayload);
      return true;
    } catch (RuntimeException ex) {
      log.warn(
          "[L022] town weather push failed sessionKey={} zone={} err={}",
          recipient.sessionKey(),
          recipient.zoneId(),
          ex.getMessage());
      return false;
    }
  }

  private void maybeEvictStale(long nowEpochMs) {
    long prev = lastEvictMs.get();
    if (prev != Long.MIN_VALUE && nowEpochMs - prev < evictIntervalMs) {
      return;
    }
    if (lastEvictMs.compareAndSet(prev, nowEpochMs)) {
      stormGuard.evictStale(nowEpochMs);
    }
  }

  private static TownRecipient toRecipient(
      Session session, String zoneId, boolean inTown, Consumer<byte[]> sender) {
    long sessionKey = resolveSessionKey(session);
    String resolvedZone =
        (zoneId != null && !zoneId.isBlank()) ? zoneId : fallbackZone(session);
    return new TownRecipient(sessionKey, resolvedZone, inTown, sender);
  }

  private static String fallbackZone(Session session) {
    String stage = session.currentStage();
    return (stage != null && !stage.isBlank()) ? stage : "town_default";
  }

  private static long fnv1a64(String value) {
    long hash = 0xCBF29CE484222325L;
    for (int i = 0; i < value.length(); i++) {
      hash ^= value.charAt(i);
      hash *= 0x100000001B3L;
    }
    return hash == 0L ? 1L : hash;
  }
}
