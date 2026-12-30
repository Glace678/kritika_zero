// 【模块职责】提供 0x4E4A 一次编码多端扇出、连接/频道令牌桶频控、5s 发送者/禁言短缓存与有界异步审计落盘胶囊。
// 【上游入口与下游输出】供 ChatAudience/ChatSync/ChatHistory 即插即用接入；输出只读 0x4E4A 载荷并异步刷写审计回调。
// 【线程模型与不变量】共享载荷只读不改写，接收者仍各自独立加密；限频与缓存并发安全，审计队列满载降级计数永不阻塞 EventLoop。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 build.py 与 org.jfzr.loadlab.L095_ChatBroadcastGuardTest，勿改 0x4E4A 协议字段。

package org.jfzr.redteam.guards;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Collection;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.jfzr.economy.ChatSync;
import org.jfzr.economy.ChatSync.Channel;
import org.jfzr.protocol.Packet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L095_ChatBroadcastGuard implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(L095_ChatBroadcastGuard.class);

  public static final Duration DEFAULT_CACHE_TTL = Duration.ofSeconds(5);
  public static final Duration MIN_CACHE_TTL = Duration.ofSeconds(1);
  public static final Duration MAX_CACHE_TTL = Duration.ofSeconds(60);
  public static final int DEFAULT_MAX_BUCKETS = 8192;
  public static final int DEFAULT_MAX_CACHE_ENTRIES = 8192;
  public static final int DEFAULT_AUDIT_QUEUE_CAPACITY = 4096;

  private final TokenBucketLimiter rateLimiter;
  private final SenderStateCache senderCache;
  private final AsyncAuditQueue auditQueue;

  public L095_ChatBroadcastGuard(Consumer<AuditRecord> auditSink) {
    this(
        TokenBucketLimiter.defaultLimiter(),
        new SenderStateCache(DEFAULT_CACHE_TTL, DEFAULT_MAX_CACHE_ENTRIES, System::nanoTime),
        new AsyncAuditQueue(DEFAULT_AUDIT_QUEUE_CAPACITY, auditSink));
  }

  public L095_ChatBroadcastGuard(
      TokenBucketLimiter rateLimiter,
      SenderStateCache senderCache,
      AsyncAuditQueue auditQueue) {
    this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter");
    this.senderCache = Objects.requireNonNull(senderCache, "senderCache");
    this.auditQueue = Objects.requireNonNull(auditQueue, "auditQueue");
  }

  public static <R> DispatchResult encodeOnceAndDispatch(
      Collection<R> recipients,
      Predicate<R> recipientFilter,
      Supplier<Packet> packetEncoder,
      BiConsumer<R, Packet> dispatcher) {
    Objects.requireNonNull(packetEncoder, "packetEncoder");
    Objects.requireNonNull(dispatcher, "dispatcher");
    long startNanos = System.nanoTime();
    if (recipients == null || recipients.isEmpty()) {
      return new DispatchResult(0, 0, 0, 0, System.nanoTime() - startNanos);
    }
    EncodedBroadcast shared = null;
    int dispatched = 0;
    int filtered = 0;
    for (R recipient : recipients) {
      if (recipient == null || (recipientFilter != null && !recipientFilter.test(recipient))) {
        filtered++;
        continue;
      }
      if (shared == null) {
        shared = EncodedBroadcast.fromPacket(packetEncoder.get());
      }
      dispatcher.accept(recipient, shared.toPacket());
      dispatched++;
    }
    int encodedCount = shared == null ? 0 : 1;
    int payloadBytes = shared == null ? 0 : shared.payloadLength();
    return new DispatchResult(
        encodedCount, dispatched, filtered, payloadBytes, System.nanoTime() - startNanos);
  }

  public static <R> DispatchResult encodeOnceAndDispatchWorld(
      Collection<R> recipients,
      Predicate<R> recipientFilter,
      String channelName,
      String senderName,
      String message,
      String designType,
      int vipStepType,
      BiConsumer<R, Packet> dispatcher) {
    return encodeOnceAndDispatch(
        recipients,
        recipientFilter,
        () -> ChatSync.encodeBroadcastToWorld(channelName, senderName, message, designType, vipStepType),
        dispatcher);
  }

  public boolean tryAcquireRateLimit(String connectionKey, Channel channel, boolean crowded) {
    return rateLimiter.tryAcquire(connectionKey, channel, crowded);
  }

  public SenderSnapshot getOrLoadSender(long accountId, LongFunction<SenderSnapshot> loader) {
    return senderCache.getOrLoad(accountId, loader);
  }

  public void invalidateAccount(long accountId) {
    senderCache.invalidateAccount(accountId);
  }

  public boolean enqueueAudit(AuditRecord record) {
    return auditQueue.enqueue(record);
  }

  public TokenBucketLimiter rateLimiter() { return rateLimiter; }
  public SenderStateCache senderCache() { return senderCache; }
  public AsyncAuditQueue auditQueue() { return auditQueue; }

  @Override
  public void close() {
    auditQueue.shutdownAndFlush(Duration.ofSeconds(5));
  }

  public static final class EncodedBroadcast {
    private final int opcode;
    private final byte[] sharedBody;

    private EncodedBroadcast(int opcode, byte[] sharedBody) {
      this.opcode = opcode;
      this.sharedBody = sharedBody;
    }

    public static EncodedBroadcast fromPacket(Packet packet) {
      Objects.requireNonNull(packet, "encoded packet");
      byte[] raw = packet.body();
      byte[] immutableCopy = raw == null ? new byte[0] : raw.clone();
      return new EncodedBroadcast(packet.opcode(), immutableCopy);
    }

    public int opcode() { return opcode; }
    public int payloadLength() { return sharedBody.length; }
    public ByteBuffer readOnlyView() { return ByteBuffer.wrap(sharedBody).asReadOnlyBuffer(); }
    public byte[] copyBytes() { return sharedBody.clone(); }
    public Packet toPacket() { return new Packet(opcode, sharedBody); }
  }

  public record DispatchResult(
      int encodedCount, int dispatchedCount, int filteredCount, int payloadBytes, long elapsedNanos) {}

  public record BucketProfile(double capacity, double refillPerSecond) {
    public BucketProfile {
      if (capacity <= 0.0 || refillPerSecond <= 0.0) {
        throw new IllegalArgumentException("Bucket capacity and refillPerSecond must be > 0");
      }
    }
  }

  public record SenderSnapshot(long accountId, String senderName, boolean muted) {}

  public record AuditRecord(
      Channel channel,
      int senderCharId,
      String senderName,
      String targetName,
      String message,
      String designType,
      int deliveredCount,
      long createdAtMs) {}

  public static final class TokenBucketLimiter {
    private static final long STALE_NANOS = Duration.ofMinutes(5).toNanos();
    private final BucketProfile normalProfile;
    private final BucketProfile crowdedProfile;
    private final int maxBuckets;
    private final LongSupplier nanoClock;
    private final ConcurrentHashMap<String, BucketState> buckets = new ConcurrentHashMap<>();

    public TokenBucketLimiter(
        BucketProfile normalProfile,
        BucketProfile crowdedProfile,
        int maxBuckets,
        LongSupplier nanoClock) {
      this.normalProfile = Objects.requireNonNull(normalProfile, "normalProfile");
      this.crowdedProfile = Objects.requireNonNull(crowdedProfile, "crowdedProfile");
      if (maxBuckets <= 0) {
        throw new IllegalArgumentException("maxBuckets must be > 0");
      }
      this.maxBuckets = maxBuckets;
      this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    }

    public static TokenBucketLimiter defaultLimiter() {
      return new TokenBucketLimiter(
          new BucketProfile(4.0, 0.8),
          new BucketProfile(2.0, 0.4),
          DEFAULT_MAX_BUCKETS,
          System::nanoTime);
    }

    public boolean tryAcquire(String connectionKey, Channel channel) {
      return tryAcquire(connectionKey, channel, false);
    }

    public boolean tryAcquire(String connectionKey, Channel channel, boolean crowded) {
      if (connectionKey == null || connectionKey.isBlank() || channel == null) {
        return false;
      }
      long now = nanoClock.getAsLong();
      BucketProfile profile = crowded ? crowdedProfile : normalProfile;
      String key = connectionKey.strip() + "|" + channel.name();
      evictIfNeeded(now);
      BucketState state = buckets.computeIfAbsent(key, ignored -> new BucketState(profile.capacity(), now));
      return state.tryConsume(now, profile);
    }

    public int trackedBuckets() {
      return buckets.size();
    }

    private void evictIfNeeded(long now) {
      if (buckets.size() < maxBuckets) {
        return;
      }
      buckets.entrySet().removeIf(entry -> now - entry.getValue().lastAccessNanos() >= STALE_NANOS);
      if (buckets.size() >= maxBuckets) {
        var iter = buckets.keySet().iterator();
        if (iter.hasNext()) {
          buckets.remove(iter.next());
        }
      }
    }

    private static final class BucketState {
      private double tokens;
      private long lastRefillNanos;
      private volatile long lastAccessNanos;

      BucketState(double initialTokens, long nowNanos) {
        this.tokens = initialTokens;
        this.lastRefillNanos = nowNanos;
        this.lastAccessNanos = nowNanos;
      }

      synchronized boolean tryConsume(long nowNanos, BucketProfile profile) {
        long elapsed = Math.max(0L, nowNanos - lastRefillNanos);
        double added = (elapsed / 1_000_000_000.0) * profile.refillPerSecond();
        tokens = Math.min(profile.capacity(), tokens + added);
        lastRefillNanos = nowNanos;
        lastAccessNanos = nowNanos;
        if (tokens < 1.0) {
          return false;
        }
        tokens -= 1.0;
        return true;
      }

      long lastAccessNanos() {
        return lastAccessNanos;
      }
    }
  }

  public static final class SenderStateCache {
    private final long ttlNanos;
    private final int maxEntries;
    private final LongSupplier nanoClock;
    private final ConcurrentHashMap<Long, CacheEntry> entries = new ConcurrentHashMap<>();

    public SenderStateCache(Duration ttl, int maxEntries, LongSupplier nanoClock) {
      Objects.requireNonNull(ttl, "ttl");
      if (ttl.compareTo(MIN_CACHE_TTL) < 0 || ttl.compareTo(MAX_CACHE_TTL) > 0) {
        throw new IllegalArgumentException("Cache TTL must be within [1s, 60s]");
      }
      if (maxEntries <= 0) {
        throw new IllegalArgumentException("maxEntries must be > 0");
      }
      this.ttlNanos = ttl.toNanos();
      this.maxEntries = maxEntries;
      this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    }

    public SenderSnapshot getOrLoad(long accountId, LongFunction<SenderSnapshot> loader) {
      if (accountId <= 0L) {
        throw new IllegalArgumentException("accountId must be > 0");
      }
      Objects.requireNonNull(loader, "loader");
      long now = nanoClock.getAsLong();
      CacheEntry cached = entries.get(accountId);
      if (cached != null && now < cached.expiresAtNanos()) {
        return cached.snapshot();
      }
      SenderSnapshot fresh = loader.apply(accountId);
      if (fresh == null) {
        entries.remove(accountId);
        return null;
      }
      evictIfNeeded(now);
      entries.put(accountId, new CacheEntry(fresh, now + ttlNanos));
      return fresh;
    }

    public void invalidateAccount(long accountId) {
      entries.remove(accountId);
    }

    public int size() {
      return entries.size();
    }

    private void evictIfNeeded(long now) {
      if (entries.size() < maxEntries) {
        return;
      }
      entries.entrySet().removeIf(entry -> now >= entry.getValue().expiresAtNanos());
      if (entries.size() >= maxEntries) {
        var iter = entries.keySet().iterator();
        if (iter.hasNext()) {
          entries.remove(iter.next());
        }
      }
    }

    private record CacheEntry(SenderSnapshot snapshot, long expiresAtNanos) {}
  }

  public static final class AsyncAuditQueue implements AutoCloseable {
    private final ArrayBlockingQueue<AuditRecord> queue;
    private final Consumer<AuditRecord> sink;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicLong enqueuedCount = new AtomicLong(0);
    private final AtomicLong persistedCount = new AtomicLong(0);
    private final AtomicLong droppedCount = new AtomicLong(0);
    private final AtomicLong failedCount = new AtomicLong(0);
    private final Thread worker;

    public AsyncAuditQueue(int capacity, Consumer<AuditRecord> sink) {
      if (capacity <= 0) {
        throw new IllegalArgumentException("capacity must be > 0");
      }
      this.queue = new ArrayBlockingQueue<>(capacity);
      this.sink = Objects.requireNonNull(sink, "sink");
      this.worker =
          Thread.ofPlatform()
              .name("l095-chat-audit-writer")
              .daemon(true)
              .start(this::drainLoop);
    }

    public boolean enqueue(AuditRecord record) {
      if (record == null) {
        return false;
      }
      if (closed.get() || !queue.offer(record)) {
        droppedCount.incrementAndGet();
        return false;
      }
      enqueuedCount.incrementAndGet();
      return true;
    }

    public boolean shutdownAndFlush(Duration timeout) {
      Objects.requireNonNull(timeout, "timeout");
      closed.set(true);
      try {
        worker.join(Math.max(1L, timeout.toMillis()));
        return !worker.isAlive() && queue.isEmpty();
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        log.warn("[L095] Interrupted while awaiting chat audit flush");
        return false;
      }
    }

    @Override
    public void close() {
      shutdownAndFlush(Duration.ofSeconds(5));
    }

    public long enqueuedCount() { return enqueuedCount.get(); }
    public long persistedCount() { return persistedCount.get(); }
    public long droppedCount() { return droppedCount.get(); }
    public long failedCount() { return failedCount.get(); }
    public int pendingSize() { return queue.size(); }

    private void drainLoop() {
      while (!closed.get() || !queue.isEmpty()) {
        AuditRecord record = pollNext();
        if (record != null) {
          persistSafely(record);
        }
      }
    }

    private AuditRecord pollNext() {
      try {
        return queue.poll(5L, TimeUnit.MILLISECONDS);
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        return queue.poll();
      }
    }

    private void persistSafely(AuditRecord record) {
      try {
        sink.accept(record);
        persistedCount.incrementAndGet();
      } catch (RuntimeException ex) {
        failedCount.incrementAndGet();
        log.warn("[L095] Async chat audit write failed for char={}: {}", record.senderCharId(), ex.getMessage());
      }
    }
  }
}
