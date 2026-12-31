// 【模块职责】为看装 0xC7FE -> 0x2F5A 提供有界 LRU+TTL 字节快照缓存、Single-Flight 并发合并、单连接冷却与有界异步卸载。
// 【上游入口与下游输出】供 P12WaveRouter 接入调用；底层委托只读加载器生成 0x2F5A 字节，并切回连接所属 Netty EventLoop 执行加密回包。
// 【线程模型与不变量】调用线程绝不阻塞；缓存与回调均返回防御性字节副本；所有回包回调严格在目标 EventLoop 线程执行以保护 SboxCryptor。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更缓存、合并或背压策略后运行 L095_GearInspectGuardTest 与全量 build.py 校验。

package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoop;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L095_GearInspectGuard implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(L095_GearInspectGuard.class);

  public static final int DEFAULT_MAX_CACHE_ENTRIES = 2_048;
  public static final long DEFAULT_CACHE_TTL_MS = 10_000L;
  public static final long DEFAULT_COOLDOWN_MS = 300L;
  public static final int DEFAULT_WORKER_THREADS = 2;
  public static final int DEFAULT_QUEUE_CAPACITY = 512;
  public static final int DEFAULT_MAX_COOLDOWN_ENTRIES = 8_192;

  public enum DispatchStatus {
    CACHE_HIT,
    ASYNC_DISPATCHED,
    SINGLE_FLIGHT_JOINED,
    REJECTED_COOLDOWN,
    REJECTED_OVERLOAD,
    REJECTED_SHUTDOWN,
    REJECTED_INVALID
  }

  public record MetricsSnapshot(
      long cacheHits,
      long cacheMisses,
      long cacheExpired,
      long singleFlightCoalesced,
      long cooldownRejected,
      long queueRejected,
      long loadFailures,
      long invalidations,
      int cacheSize,
      int inFlightCount) {
    public double hitRate() {
      long total = cacheHits + cacheMisses;
      return total == 0L ? 0.0 : (double) cacheHits / (double) total;
    }
  }

  private record CacheEntry(byte[] payload, long expiresAtNanos) {}

  private final int maxCacheEntries;
  private final long cacheTtlNanos;
  private final long cooldownNanos;
  private final LongSupplier nanoClock;
  private final ThreadPoolExecutor readExecutor;

  private final Object cacheLock = new Object();
  private final LinkedHashMap<Long, CacheEntry> snapshotCache;
  private final LinkedHashMap<Long, Long> characterEpochs;
  private final AtomicLong epochSequence = new AtomicLong();

  private final Object cooldownLock = new Object();
  private final LinkedHashMap<String, Long> connectionCooldowns;

  private final ConcurrentHashMap<Long, CompletableFuture<byte[]>> inFlight =
      new ConcurrentHashMap<>();
  private final AtomicBoolean closed = new AtomicBoolean(false);

  private final AtomicLong cacheHits = new AtomicLong();
  private final AtomicLong cacheMisses = new AtomicLong();
  private final AtomicLong cacheExpired = new AtomicLong();
  private final AtomicLong singleFlightCoalesced = new AtomicLong();
  private final AtomicLong cooldownRejected = new AtomicLong();
  private final AtomicLong queueRejected = new AtomicLong();
  private final AtomicLong loadFailures = new AtomicLong();
  private final AtomicLong invalidations = new AtomicLong();

  public L095_GearInspectGuard() {
    this(
        DEFAULT_MAX_CACHE_ENTRIES,
        DEFAULT_CACHE_TTL_MS,
        DEFAULT_COOLDOWN_MS,
        DEFAULT_WORKER_THREADS,
        DEFAULT_QUEUE_CAPACITY,
        DEFAULT_MAX_COOLDOWN_ENTRIES,
        System::nanoTime);
  }

  public L095_GearInspectGuard(
      int maxCacheEntries,
      long cacheTtlMs,
      long cooldownMs,
      int workerThreads,
      int queueCapacity) {
    this(
        maxCacheEntries,
        cacheTtlMs,
        cooldownMs,
        workerThreads,
        queueCapacity,
        DEFAULT_MAX_COOLDOWN_ENTRIES,
        System::nanoTime);
  }

  public L095_GearInspectGuard(
      int maxCacheEntries,
      long cacheTtlMs,
      long cooldownMs,
      int workerThreads,
      int queueCapacity,
      int maxCooldownEntries,
      LongSupplier nanoClock) {
    validateConfig(maxCacheEntries, cacheTtlMs, cooldownMs, workerThreads, queueCapacity, maxCooldownEntries);
    this.maxCacheEntries = maxCacheEntries;
    this.cacheTtlNanos = TimeUnit.MILLISECONDS.toNanos(cacheTtlMs);
    this.cooldownNanos = TimeUnit.MILLISECONDS.toNanos(cooldownMs);
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    this.snapshotCache = createLruMap(maxCacheEntries);
    this.characterEpochs = createLruMap(Math.max(maxCacheEntries * 2, 256));
    this.connectionCooldowns = createLruMap(maxCooldownEntries);
    this.readExecutor = createBoundedExecutor(workerThreads, queueCapacity);
  }

  public DispatchStatus inspectAsync(
      ChannelHandlerContext ctx,
      long characterId,
      Supplier<byte[]> loader,
      Consumer<byte[]> onPayload,
      Consumer<Throwable> onError) {
    if (ctx == null || ctx.channel() == null || !ctx.channel().isActive()) {
      return DispatchStatus.REJECTED_INVALID;
    }
    Channel channel = ctx.channel();
    String connectionKey = channel.id().asShortText();
    Consumer<byte[]> activePayloadHandler =
        payload -> {
          if (channel.isActive()) {
            onPayload.accept(payload);
          }
        };
    Consumer<Throwable> activeErrorHandler =
        onError == null
            ? null
            : error -> {
              if (channel.isActive()) {
                onError.accept(error);
              }
            };
    return inspectAsync(
        connectionKey, characterId, loader, channel.eventLoop(), activePayloadHandler, activeErrorHandler);
  }

  public DispatchStatus inspectAsync(
      String connectionKey,
      long characterId,
      Supplier<byte[]> loader,
      Executor callbackExecutor,
      Consumer<byte[]> onPayload,
      Consumer<Throwable> onError) {
    if (characterId <= 0L || loader == null || callbackExecutor == null || onPayload == null) {
      return DispatchStatus.REJECTED_INVALID;
    }
    if (closed.get()) {
      return DispatchStatus.REJECTED_SHUTDOWN;
    }
    long nowNanos = nanoClock.getAsLong();
    if (!allowConnectionRequest(connectionKey, nowNanos)) {
      return DispatchStatus.REJECTED_COOLDOWN;
    }
    byte[] cached = readCachedSnapshot(characterId, nowNanos);
    if (cached != null) {
      dispatchSuccess(callbackExecutor, onPayload, cached);
      return DispatchStatus.CACHE_HIT;
    }
    cacheMisses.incrementAndGet();
    return joinOrStartSingleFlight(characterId, loader, callbackExecutor, onPayload, onError);
  }

  public void invalidateCharacter(long characterId) {
    if (characterId <= 0L) {
      return;
    }
    synchronized (cacheLock) {
      snapshotCache.remove(characterId);
      characterEpochs.put(characterId, epochSequence.incrementAndGet());
    }
    inFlight.remove(characterId);
    invalidations.incrementAndGet();
  }

  public void clearConnection(String connectionKey) {
    if (connectionKey == null || connectionKey.isEmpty()) {
      return;
    }
    synchronized (cooldownLock) {
      connectionCooldowns.remove(connectionKey);
    }
  }

  public MetricsSnapshot metrics() {
    int size;
    synchronized (cacheLock) {
      size = snapshotCache.size();
    }
    return new MetricsSnapshot(
        cacheHits.get(),
        cacheMisses.get(),
        cacheExpired.get(),
        singleFlightCoalesced.get(),
        cooldownRejected.get(),
        queueRejected.get(),
        loadFailures.get(),
        invalidations.get(),
        size,
        inFlight.size());
  }

  public boolean isShutdown() {
    return closed.get() || readExecutor.isShutdown();
  }

  public void shutdown() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    readExecutor.shutdown();
    try {
      if (!readExecutor.awaitTermination(3L, TimeUnit.SECONDS)) {
        readExecutor.shutdownNow();
      }
    } catch (InterruptedException interrupted) {
      readExecutor.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public void close() {
    shutdown();
  }

  private DispatchStatus joinOrStartSingleFlight(
      long characterId,
      Supplier<byte[]> loader,
      Executor callbackExecutor,
      Consumer<byte[]> onPayload,
      Consumer<Throwable> onError) {
    CompletableFuture<byte[]> created = new CompletableFuture<>();
    CompletableFuture<byte[]> existing = inFlight.putIfAbsent(characterId, created);
    if (existing != null) {
      singleFlightCoalesced.incrementAndGet();
      attachCompletion(existing, callbackExecutor, onPayload, onError);
      return DispatchStatus.SINGLE_FLIGHT_JOINED;
    }
    long startEpoch = currentEpoch(characterId);
    try {
      readExecutor.execute(() -> executeLoaderTask(characterId, startEpoch, loader, created));
    } catch (RejectedExecutionException rejected) {
      inFlight.remove(characterId, created);
      queueRejected.incrementAndGet();
      created.completeExceptionally(rejected);
      return closed.get() ? DispatchStatus.REJECTED_SHUTDOWN : DispatchStatus.REJECTED_OVERLOAD;
    }
    attachCompletion(created, callbackExecutor, onPayload, onError);
    return DispatchStatus.ASYNC_DISPATCHED;
  }

  private void executeLoaderTask(
      long characterId,
      long startEpoch,
      Supplier<byte[]> loader,
      CompletableFuture<byte[]> promise) {
    try {
      byte[] loaded = loader.get();
      if (loaded == null) {
        throw new IllegalStateException("看装快照加载器返回空字节数组: characterId=" + characterId);
      }
      byte[] safeCopy = loaded.clone();
      writeCachedSnapshot(characterId, startEpoch, safeCopy);
      inFlight.remove(characterId, promise);
      promise.complete(safeCopy);
    } catch (Throwable failure) {
      loadFailures.incrementAndGet();
      inFlight.remove(characterId, promise);
      promise.completeExceptionally(failure);
    } finally {
      inFlight.remove(characterId, promise);
    }
  }

  private void attachCompletion(
      CompletableFuture<byte[]> future,
      Executor callbackExecutor,
      Consumer<byte[]> onPayload,
      Consumer<Throwable> onError) {
    future.whenComplete(
        (payload, error) -> {
          if (error != null) {
            dispatchError(callbackExecutor, onError, error);
            return;
          }
          dispatchSuccess(callbackExecutor, onPayload, payload.clone());
        });
  }

  private void dispatchSuccess(
      Executor callbackExecutor, Consumer<byte[]> onPayload, byte[] payload) {
    if (callbackExecutor instanceof EventLoop loop && loop.inEventLoop()) {
      onPayload.accept(payload);
      return;
    }
    try {
      callbackExecutor.execute(() -> onPayload.accept(payload));
    } catch (RejectedExecutionException rejected) {
      log.debug("L095 回调执行器已停止，丢弃看装回包: {}", rejected.getMessage());
    }
  }

  private void dispatchError(
      Executor callbackExecutor, Consumer<Throwable> onError, Throwable error) {
    if (onError == null) {
      return;
    }
    if (callbackExecutor instanceof EventLoop loop && loop.inEventLoop()) {
      onError.accept(error);
      return;
    }
    try {
      callbackExecutor.execute(() -> onError.accept(error));
    } catch (RejectedExecutionException rejected) {
      log.debug("L095 回调执行器已停止，丢弃看装错误回调: {}", rejected.getMessage());
    }
  }

  private boolean allowConnectionRequest(String connectionKey, long nowNanos) {
    if (cooldownNanos <= 0L || connectionKey == null || connectionKey.isEmpty()) {
      return true;
    }
    synchronized (cooldownLock) {
      Long lastAccepted = connectionCooldowns.get(connectionKey);
      if (lastAccepted != null && (nowNanos - lastAccepted) < cooldownNanos) {
        cooldownRejected.incrementAndGet();
        return false;
      }
      connectionCooldowns.put(connectionKey, nowNanos);
      return true;
    }
  }

  private byte[] readCachedSnapshot(long characterId, long nowNanos) {
    synchronized (cacheLock) {
      CacheEntry entry = snapshotCache.get(characterId);
      if (entry == null) {
        return null;
      }
      if (nowNanos >= entry.expiresAtNanos()) {
        snapshotCache.remove(characterId);
        cacheExpired.incrementAndGet();
        return null;
      }
      cacheHits.incrementAndGet();
      return entry.payload().clone();
    }
  }

  private void writeCachedSnapshot(long characterId, long startEpoch, byte[] safeCopy) {
    long expiresAtNanos = nanoClock.getAsLong() + cacheTtlNanos;
    synchronized (cacheLock) {
      if (currentEpochLocked(characterId) != startEpoch) {
        return;
      }
      snapshotCache.put(characterId, new CacheEntry(safeCopy.clone(), expiresAtNanos));
    }
  }

  private long currentEpoch(long characterId) {
    synchronized (cacheLock) {
      return currentEpochLocked(characterId);
    }
  }

  private long currentEpochLocked(long characterId) {
    Long epoch = characterEpochs.get(characterId);
    return epoch == null ? 0L : epoch;
  }

  private static <K, V> LinkedHashMap<K, V> createLruMap(int maxEntries) {
    int initialCapacity = Math.min(maxEntries, 256);
    return new LinkedHashMap<>(initialCapacity, 0.75f, true) {
      @Override
      protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
        return size() > maxEntries;
      }
    };
  }

  private static ThreadPoolExecutor createBoundedExecutor(int workerThreads, int queueCapacity) {
    AtomicInteger threadSeq = new AtomicInteger(1);
    ThreadFactory factory =
        runnable -> {
          Thread worker = new Thread(runnable, "l095-gear-inspect-" + threadSeq.getAndIncrement());
          worker.setDaemon(true);
          return worker;
        };
    return new ThreadPoolExecutor(
        workerThreads,
        workerThreads,
        0L,
        TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(queueCapacity),
        factory,
        new ThreadPoolExecutor.AbortPolicy());
  }

  private static void validateConfig(
      int maxCacheEntries,
      long cacheTtlMs,
      long cooldownMs,
      int workerThreads,
      int queueCapacity,
      int maxCooldownEntries) {
    if (maxCacheEntries <= 0 || cacheTtlMs <= 0L || cooldownMs < 0L) {
      throw new IllegalArgumentException("缓存容量、TTL 必须为正数，冷却时间不可为负");
    }
    if (workerThreads <= 0 || queueCapacity <= 0 || maxCooldownEntries <= 0) {
      throw new IllegalArgumentException("异步线程数、队列容量与频控表容量必须为正数");
    }
  }
}
