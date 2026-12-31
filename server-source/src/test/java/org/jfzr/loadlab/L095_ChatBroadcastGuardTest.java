// 【模块职责】验证 L095_ChatBroadcastGuard 500 人扇出一次编码、独立 Sbox 加密、令牌桶频控、短 TTL 缓存与异步审计落盘。
// 【上游入口与下游输出】直接驱动 L095_ChatBroadcastGuard 与 ChatSync/SboxCryptor，核对编帧次数、耗时与背压边界。
// 【线程模型与不变量】使用可控单调时钟避免时序抖动；独立 SboxCryptor 验证共享明文载荷零篡改。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 build.py 后编译并执行本类，确保 500 人扇出耗时 < 2ms 且全部断言通过。

package org.jfzr.loadlab;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.economy.ChatSync;
import org.jfzr.economy.ChatSync.Channel;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L095_ChatBroadcastGuard;
import org.jfzr.redteam.guards.L095_ChatBroadcastGuard.AsyncAuditQueue;
import org.jfzr.redteam.guards.L095_ChatBroadcastGuard.AuditRecord;
import org.jfzr.redteam.guards.L095_ChatBroadcastGuard.BucketProfile;
import org.jfzr.redteam.guards.L095_ChatBroadcastGuard.DispatchResult;
import org.jfzr.redteam.guards.L095_ChatBroadcastGuard.SenderSnapshot;
import org.jfzr.redteam.guards.L095_ChatBroadcastGuard.SenderStateCache;
import org.jfzr.redteam.guards.L095_ChatBroadcastGuard.TokenBucketLimiter;

public final class L095_ChatBroadcastGuardTest {
  private static final int BOT_COUNT = 500;
  private static final long MICROBENCH_LIMIT_NANOS = 2_000_000L;

  private L095_ChatBroadcastGuardTest() {}

  public static void main(String[] args) throws Exception {
    verifyFanoutEncodeOnceAndByteExactness();
    verifyIndependentSboxEncryptionIntegrity();
    verifySingleThreadFanoutMicrobenchmark();
    verifyEmptyAndFilteredAudienceSkipsEncoding();
    verifyTokenBucketRateLimitAndCrowdedMode();
    verifySenderCacheTtlAndExplicitInvalidation();
    verifyAsyncAuditBackpressureAndGracefulFlush();
    verifyAsyncAuditSurvivesSinkFailure();
    System.out.println("L095_CHAT_BROADCAST_GUARD_TEST PASS");
  }

  private static void verifyFanoutEncodeOnceAndByteExactness() {
    List<Integer> recipients = buildBotIds(BOT_COUNT);
    Packet expected = ChatSync.encodeBroadcastToWorld("VILLAGE", "Alice", "Hello town 500!", "", 0);
    AtomicInteger encodeCalls = new AtomicInteger(0);
    List<byte[]> receivedBodies = new ArrayList<>(BOT_COUNT);

    DispatchResult result =
        L095_ChatBroadcastGuard.encodeOnceAndDispatch(
            recipients,
            id -> true,
            () -> {
              encodeCalls.incrementAndGet();
              return ChatSync.encodeBroadcastToWorld("VILLAGE", "Alice", "Hello town 500!", "", 0);
            },
            (botId, pkt) -> {
              require(pkt.opcode() == ChatSync.OP_BROADCAST_TO_WORLD, "opcode must remain 0x4E4A");
              receivedBodies.add(pkt.body());
            });

    require(encodeCalls.get() == 1, "expected exactly 1 encode call, got " + encodeCalls.get());
    require(result.encodedCount() == 1, "DispatchResult.encodedCount must be 1");
    require(result.dispatchedCount() == BOT_COUNT, "expected 500 dispatched recipients");
    require(result.filteredCount() == 0, "expected 0 filtered recipients");
    require(receivedBodies.size() == BOT_COUNT, "expected 500 received payloads");
    for (int i = 0; i < BOT_COUNT; i++) {
      require(
          Arrays.equals(expected.body(), receivedBodies.get(i)),
          "recipient " + i + " payload diverged from native 0x4E4A");
    }
  }

  private static void verifyIndependentSboxEncryptionIntegrity() {
    List<Integer> recipients = buildBotIds(BOT_COUNT);
    Packet expected = ChatSync.encodeBroadcastToWorld("VILLAGE", "Hero", "Sbox isolation check", "standard", 2);
    byte[] expectedFrame = FrameCodec.packetBuffer(21984, expected.opcode(), expected.body());
    AtomicInteger encodeCalls = new AtomicInteger(0);

    L095_ChatBroadcastGuard.encodeOnceAndDispatch(
        recipients,
        null,
        () -> {
          encodeCalls.incrementAndGet();
          return ChatSync.encodeBroadcastToWorld("VILLAGE", "Hero", "Sbox isolation check", "standard", 2);
        },
        (botId, pkt) -> {
          int seed = 10_000 + botId * 31;
          SboxCryptor serverEnc = SboxCryptor.forServerDownlink(seed);
          SboxCryptor clientDec = SboxCryptor.forClientUplink(seed);
          byte[] wire = FrameCodec.packetBuffer(21984, pkt.opcode(), pkt.body());
          serverEnc.encodeInPlace(wire, 4, wire.length - 4);
          clientDec.decodeInPlace(wire, 4, wire.length - 4);
          require(Arrays.equals(expectedFrame, wire), "Sbox round-trip mismatch for bot " + botId);
        });

    require(encodeCalls.get() == 1, "Sbox fanout must encode strictly once");
  }

  private static void verifySingleThreadFanoutMicrobenchmark() {
    List<Integer> recipients = buildBotIds(BOT_COUNT);
    AtomicLong sinkChecksum = new AtomicLong(0);
    for (int warm = 0; warm < 200; warm++) {
      L095_ChatBroadcastGuard.encodeOnceAndDispatchWorld(
          recipients, null, "VILLAGE", "BenchBot", "Warmup message payload", "", 0,
          (id, pkt) -> sinkChecksum.addAndGet(pkt.body().length));
    }

    AtomicInteger encodeCalls = new AtomicInteger(0);
    DispatchResult measured =
        L095_ChatBroadcastGuard.encodeOnceAndDispatch(
            recipients,
            null,
            () -> {
              encodeCalls.incrementAndGet();
              return ChatSync.encodeBroadcastToWorld("VILLAGE", "BenchBot", "Hot town broadcast!", "", 0);
            },
            (id, pkt) -> sinkChecksum.addAndGet(pkt.body()[0]));

    require(encodeCalls.get() == 1, "microbenchmark must encode strictly once");
    require(measured.dispatchedCount() == BOT_COUNT, "microbenchmark must dispatch to 500 bots");
    require(
        measured.elapsedNanos() < MICROBENCH_LIMIT_NANOS,
        "500-recipient fanout exceeded 2ms budget: " + (measured.elapsedNanos() / 1_000_000.0) + "ms");
    require(sinkChecksum.get() != 0L, "checksum guard");
    System.out.printf(
        "  [bench] 500-recipient encode-once fanout: %.3f ms (encoded=%d, payload=%dB)%n",
        measured.elapsedNanos() / 1_000_000.0, measured.encodedCount(), measured.payloadBytes());
  }

  private static void verifyEmptyAndFilteredAudienceSkipsEncoding() {
    AtomicInteger encodeCalls = new AtomicInteger(0);
    DispatchResult empty =
        L095_ChatBroadcastGuard.encodeOnceAndDispatch(
            List.of(), null, () -> { encodeCalls.incrementAndGet(); return null; }, (r, p) -> {});
    require(empty.encodedCount() == 0 && encodeCalls.get() == 0, "empty audience must not encode");

    List<Integer> blocked = buildBotIds(10);
    DispatchResult allBlocked =
        L095_ChatBroadcastGuard.encodeOnceAndDispatch(
            blocked, id -> false, () -> { encodeCalls.incrementAndGet(); return null; }, (r, p) -> {});
    require(allBlocked.encodedCount() == 0 && allBlocked.filteredCount() == 10, "filtered audience must skip encode");
  }

  private static void verifyTokenBucketRateLimitAndCrowdedMode() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    TokenBucketLimiter limiter =
        new TokenBucketLimiter(
            new BucketProfile(3.0, 1.0), new BucketProfile(1.0, 0.5), 64, clock::get);

    require(limiter.tryAcquire("conn-1", Channel.VILLAGE, false), "token 1 should pass");
    require(limiter.tryAcquire("conn-1", Channel.VILLAGE, false), "token 2 should pass");
    require(limiter.tryAcquire("conn-1", Channel.VILLAGE, false), "token 3 should pass");
    require(!limiter.tryAcquire("conn-1", Channel.VILLAGE, false), "4th burst should be rate-limited");

    require(limiter.tryAcquire("conn-1", Channel.GUILD, false), "different channel must be isolated");
    require(limiter.tryAcquire("conn-2", Channel.VILLAGE, false), "different connection must be isolated");

    clock.addAndGet(Duration.ofSeconds(1).toNanos());
    require(limiter.tryAcquire("conn-1", Channel.VILLAGE, false), "refill after 1s should allow 1 msg");
    require(!limiter.tryAcquire("conn-1", Channel.VILLAGE, false), "bucket should be empty again");

    require(limiter.tryAcquire("conn-crowded", Channel.VILLAGE, true), "crowded bucket allows 1");
    require(!limiter.tryAcquire("conn-crowded", Channel.VILLAGE, true), "crowded bucket blocks 2nd immediately");
    clock.addAndGet(Duration.ofSeconds(1).toNanos());
    require(!limiter.tryAcquire("conn-crowded", Channel.VILLAGE, true), "0.5/s refill needs 2s in crowded mode");
    clock.addAndGet(Duration.ofSeconds(1).toNanos());
    require(limiter.tryAcquire("conn-crowded", Channel.VILLAGE, true), "2s elapsed restores 1 crowded token");
  }

  private static void verifySenderCacheTtlAndExplicitInvalidation() {
    AtomicLong clock = new AtomicLong(5_000_000_000L);
    SenderStateCache cache = new SenderStateCache(Duration.ofSeconds(5), 128, clock::get);
    AtomicInteger loads = new AtomicInteger(0);
    AtomicBoolean muted = new AtomicBoolean(false);

    SenderSnapshot first =
        cache.getOrLoad(42L, id -> new SenderSnapshot(id, "RoleA-" + loads.incrementAndGet(), muted.get()));
    SenderSnapshot hit =
        cache.getOrLoad(42L, id -> new SenderSnapshot(id, "RoleA-" + loads.incrementAndGet(), muted.get()));
    require(loads.get() == 1, "within TTL must hit cache without reloading");
    require(first.equals(hit) && !hit.muted(), "cached snapshot must match initial load");

    clock.addAndGet(Duration.ofSeconds(5).toNanos());
    SenderSnapshot refreshed =
        cache.getOrLoad(42L, id -> new SenderSnapshot(id, "RoleA-" + loads.incrementAndGet(), muted.get()));
    require(loads.get() == 2 && "RoleA-2".equals(refreshed.senderName()), "expired TTL must reload");

    muted.set(true);
    cache.invalidateAccount(42L);
    SenderSnapshot invalidated =
        cache.getOrLoad(42L, id -> new SenderSnapshot(id, "RoleA-" + loads.incrementAndGet(), muted.get()));
    require(loads.get() == 3 && invalidated.muted(), "invalidateAccount must immediately reflect mute change");
  }

  private static void verifyAsyncAuditBackpressureAndGracefulFlush() throws Exception {
    CountDownLatch sinkStarted = new CountDownLatch(1);
    CountDownLatch releaseSink = new CountDownLatch(1);
    List<Integer> persistedIds = new ArrayList<>();

    AsyncAuditQueue queue =
        new AsyncAuditQueue(
            4,
            rec -> {
              sinkStarted.countDown();
              try {
                releaseSink.await(3, TimeUnit.SECONDS);
              } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
              }
              synchronized (persistedIds) {
                persistedIds.add(rec.senderCharId());
              }
            });

    require(queue.enqueue(sampleAudit(1)), "record 1 should enqueue");
    require(sinkStarted.await(2, TimeUnit.SECONDS), "worker should pick up first record");

    long t0 = System.nanoTime();
    int accepted = 1;
    for (int i = 2; i <= 12; i++) {
      if (queue.enqueue(sampleAudit(i))) {
        accepted++;
      }
    }
    long enqueueElapsedMs = (System.nanoTime() - t0) / 1_000_000L;
    require(enqueueElapsedMs < 50L, "backpressure enqueue must not block caller thread: " + enqueueElapsedMs + "ms");
    require(queue.droppedCount() > 0L, "queue overflow must increment droppedCount");
    require(accepted + queue.droppedCount() == 12L, "accepted + dropped must equal total offered");

    releaseSink.countDown();
    boolean clean = queue.shutdownAndFlush(Duration.ofSeconds(3));
    require(clean, "graceful shutdown must drain all accepted records");
    require(!queue.enqueue(sampleAudit(99)), "closed queue must reject new records");
    require(queue.persistedCount() == queue.enqueuedCount(), "zero loss on graceful flush");
    require(persistedIds.size() == accepted, "persisted count must equal accepted count");
  }

  private static void verifyAsyncAuditSurvivesSinkFailure() {
    AtomicInteger okWrites = new AtomicInteger(0);
    AsyncAuditQueue queue =
        new AsyncAuditQueue(
            16,
            rec -> {
              if (rec.senderCharId() == 2) {
                throw new IllegalStateException("simulated sqlite busy");
              }
              okWrites.incrementAndGet();
            });

    require(queue.enqueue(sampleAudit(1)), "enqueue 1");
    require(queue.enqueue(sampleAudit(2)), "enqueue 2 (will fail in sink)");
    require(queue.enqueue(sampleAudit(3)), "enqueue 3");
    require(queue.shutdownAndFlush(Duration.ofSeconds(3)), "flush after sink failure");
    require(queue.failedCount() == 1L, "expected 1 failed write");
    require(queue.persistedCount() == 2L && okWrites.get() == 2, "worker must continue after sink failure");
  }

  private static AuditRecord sampleAudit(int charId) {
    return new AuditRecord(
        Channel.VILLAGE, charId, "Bot" + charId, "", "hello", "", BOT_COUNT, System.currentTimeMillis());
  }

  private static List<Integer> buildBotIds(int count) {
    List<Integer> ids = new ArrayList<>(count);
    for (int i = 1; i <= count; i++) {
      ids.add(i);
    }
    return ids;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L095 assertion failed: " + message);
    }
  }
}
