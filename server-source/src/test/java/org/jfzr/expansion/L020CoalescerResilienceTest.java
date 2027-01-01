/* 【模块职责】确定性验证 L020 合帧器、隐私门禁与调度器的异常隔离、原子纪元、容量上限与适配器加固。
 * 【上游入口与下游输出】覆盖 L020SessionBadgeCoalescer、L020FramePrivacyGuard 与 SocialBadgePushDispatcher。
 * 【线程模型与不变量】固定时钟 + 16 线程并发压测 + 反射毒丸注入，零外部网络依赖，全绿打印 PASS 摘要。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 执行 org.jfzr.expansion.L020CoalescerResilienceTest。
 */

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.expansion.l020.L020FramePrivacyGuard;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.OutgoingFrame;
import org.jfzr.expansion.l020.L020FramePrivacyGuard.SessionAudience;
import org.jfzr.expansion.l020.L020SessionBadgeCoalescer;
import org.jfzr.expansion.l020.L020TitleCollectionCodec;
import org.jfzr.expansion.l020.L020TitleCollectionCodec.PartialListPlayersActiveTitlesMsg;
import org.jfzr.expansion.l020.SocialBadgePushDispatcher;
import org.jfzr.feature.P12SocialService;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L020CoalescerResilienceTest {
  private static int assertions;

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static void checkEquals(Object expected, Object actual, String message) {
    if (!Objects.equals(expected, actual)) {
      throw new AssertionError(
          "FAIL: " + message + " expected=" + expected + " actual=" + actual);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    testPoisonPillValidationAndImmutableTitleCopy();
    testPerSessionEncodeFailureIsolation();
    testPerFrameTransportFailureIsolation();
    testConcurrent16ThreadBindAndSwitchEpochParity();
    testUnbindRebindStrictlyMonotonicEpochNoWrapAround();
    testBoundedCapacitiesRejectWithoutOom();
    testTransportAdapterHardening();
    System.out.println(
        "PASS L020CoalescerResilienceTest: all 7 suites passed (" + assertions + " assertions)");
  }

  private static void testPoisonPillValidationAndImmutableTitleCopy() {
    AtomicLong clock = new AtomicLong(1000L);
    List<OutgoingFrame> sent = new ArrayList<>();
    SocialBadgePushDispatcher dispatcher =
        new SocialBadgePushDispatcher(150L, clock::get, sent::add);

    dispatcher.bindSession("sess-A", 101L, 5001);
    dispatcher.bindSession("sess-B", 102L, 5002);

    // Invalid counts and null/blank keys on sess-B are rejected at enqueue
    check(
        !dispatcher.markSummonNpcCountDirty("sess-B", 102L, 5002, "NPC_BAD", -1L),
        "negative u32 count rejected");
    check(
        !dispatcher.markSummonNpcCountDirty("sess-B", 102L, 5002, "NPC_OVER", 0x1_0000_0000L),
        "overflow u32 count rejected");
    check(
        !dispatcher.markSummonNpcCountDirty("sess-B", 102L, 5002, "   ", 1L),
        "blank npcId rejected");
    check(
        !dispatcher.markItemCollectionDirty("sess-B", 102L, 5002, null, 1L),
        "null collectionKey rejected without NPE");
    check(
        !dispatcher.markItemCollectionDirty("sess-B", 102L, 5002, Map.of("ITEM_NEG", -5L)),
        "negative item collection value rejected");
    check(
        !dispatcher.markActiveTitlesDirty("sess-B", 102L, 5002, "acc", "p", "", Map.of("T1", "1")),
        "blank groupId rejected");
    check(
        !dispatcher.markAppearanceCollectionDirty("sess-B", 102L, 5002, List.of(" "), List.of()),
        "blank appearance id rejected");
    check(
        dispatcher.coalescer().rejectedInputCount() >= 7L,
        "rejectedInputCount tracks all invalid inputs");
    check(!dispatcher.coalescer().hasPending("sess-B"), "sess-B remains clean after bad inputs");

    // Mutating caller's titles map after enqueue does not affect stored snapshot
    HashMap<String, String> mutableTitles = new HashMap<>();
    mutableTitles.put("TITLE_SAFE", "ACTIVE");
    check(
        dispatcher.markActiveTitlesDirty(
            "sess-A", 101L, 5001, "accA", "PlayerA", "GRP_1", mutableTitles),
        "valid titles accepted for sess-A");
    mutableTitles.put("POISON_AFTER_ENQUEUE", null);
    mutableTitles.remove("TITLE_SAFE");

    clock.set(1200L);
    int delivered = dispatcher.flushDue();
    checkEquals(1, delivered, "sess-A frame delivered cleanly");
    PartialListPlayersActiveTitlesMsg decoded =
        L020TitleCollectionCodec.decodePartialListPlayersActiveTitles(sent.get(0).packet().body());
    checkEquals(Map.of("TITLE_SAFE", "ACTIVE"), decoded.titles(), "immutable copy preserved");
  }

  @SuppressWarnings("unchecked")
  private static void testPerSessionEncodeFailureIsolation() throws Exception {
    AtomicLong clock = new AtomicLong(2000L);
    List<OutgoingFrame> sent = new ArrayList<>();
    SocialBadgePushDispatcher dispatcher =
        new SocialBadgePushDispatcher(150L, clock::get, sent::add);

    dispatcher.bindSession("sess-A", 201L, 6001);
    dispatcher.bindSession("sess-B", 202L, 6002);

    check(
        dispatcher.markSummonNpcCountDirty("sess-A", 201L, 6001, "NPC_OK", 7L),
        "sess-A valid enqueue");
    check(
        dispatcher.markSummonNpcCountDirty("sess-B", 202L, 6002, "NPC_POISON", 1L),
        "sess-B initial enqueue");

    // Inject an out-of-range u32 directly into sess-B buffer to trigger codec failure in flushDue()
    Field buffersField = L020SessionBadgeCoalescer.class.getDeclaredField("buffers");
    buffersField.setAccessible(true);
    Map<String, Object> buffers = (Map<String, Object>) buffersField.get(dispatcher.coalescer());
    Object bufferB = buffers.get("sess-B");
    Field countsField = bufferB.getClass().getDeclaredField("summonNpcCounts");
    countsField.setAccessible(true);
    ((Map<String, Long>) countsField.get(bufferB)).put("NPC_POISON", -99L);

    clock.set(2200L);
    int delivered = dispatcher.flushDue();
    checkEquals(1, delivered, "sess-A delivered despite sess-B encode failure");
    checkEquals("sess-A", sent.get(0).sessionId(), "delivered frame belongs to sess-A");
    checkEquals(
        1L, dispatcher.coalescer().encodeFailureCount(), "encodeFailureCount incremented to 1");
    check(!dispatcher.coalescer().hasPending("sess-B"), "sess-B poisoned snapshot cleared");

    // Scheduler remains healthy on subsequent ticks
    check(
        dispatcher.markSummonNpcCountDirty("sess-B", 202L, 6002, "NPC_RECOVERED", 3L),
        "sess-B recovers on next tick");
    clock.set(2400L);
    int nextDelivered = dispatcher.flushDue();
    checkEquals(1, nextDelivered, "sess-B delivers cleanly after recovery");
  }

  private static void testPerFrameTransportFailureIsolation() {
    AtomicLong clock = new AtomicLong(3000L);
    List<OutgoingFrame> sent = new ArrayList<>();
    SocialBadgePushDispatcher dispatcher =
        new SocialBadgePushDispatcher(
            150L,
            clock::get,
            frame -> {
              if ("sess-bad-transport".equals(frame.sessionId())) {
                throw new IllegalStateException("simulated socket reset");
              }
              sent.add(frame);
            });

    dispatcher.bindSession("sess-bad-transport", 301L, 7001);
    dispatcher.bindSession("sess-good", 302L, 7002);
    check(
        dispatcher.publishCompleteTitleSubGroup("sess-bad-transport", 301L, 7001, "SUB_FAIL"),
        "enqueue bad-transport frame");
    check(
        dispatcher.publishCompleteTitleSubGroup("sess-good", 302L, 7002, "SUB_OK"),
        "enqueue good-transport frame");

    clock.set(3200L);
    int delivered = dispatcher.flushDue();
    checkEquals(1, delivered, "good frame delivered despite transport exception on sibling frame");
    checkEquals(1L, dispatcher.deliveryFailureCount(), "deliveryFailureCount == 1");
    checkEquals("sess-good", sent.get(0).sessionId(), "only good session received frame");
  }

  private static void testConcurrent16ThreadBindAndSwitchEpochParity() throws Exception {
    AtomicLong clock = new AtomicLong(4000L);
    List<OutgoingFrame> sent = new ArrayList<>();
    SocialBadgePushDispatcher dispatcher =
        new SocialBadgePushDispatcher(150L, clock::get, sent::add);

    int threads = 16;
    int iterations = 200;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();

    for (int t = 0; t < threads; t++) {
      final int workerId = t;
      pool.submit(
          () -> {
            ready.countDown();
            try {
              start.await();
              for (int i = 0; i < iterations; i++) {
                long acc = 1000L + workerId;
                int ch = 2000 + workerId * 100 + (i % 5);
                if ((i & 1) == 0) {
                  dispatcher.bindSession("sess-race", acc, ch);
                } else {
                  dispatcher.onCharacterSwitch("sess-race", acc, ch);
                }
              }
            } catch (Throwable ex) {
              failure.compareAndSet(null, ex);
            }
          });
    }

    check(ready.await(5, TimeUnit.SECONDS), "all 16 threads ready");
    start.countDown();
    pool.shutdown();
    check(pool.awaitTermination(15, TimeUnit.SECONDS), "16-thread stress completed");
    check(failure.get() == null, "no exception in 16-thread concurrent bind/switch");

    SessionAudience current = dispatcher.privacyGuard().currentAudience("sess-race");
    check(current != null, "sess-race has active audience");
    checkEquals(
        (long) threads * iterations,
        current.bindingEpoch(),
        "every bind/switch incremented epoch monotonically");

    check(
        dispatcher.markSummonNpcCountDirty(
            "sess-race", current.accountOid(), current.characterOid(), "NPC_FINAL", 9L),
        "coalescer accepts frame for current audience");
    List<OutgoingFrame> frames = dispatcher.coalescer().flushSession("sess-race");
    checkEquals(1, frames.size(), "1 frame produced for sess-race");
    checkEquals(
        current.bindingEpoch(),
        frames.get(0).bindingEpoch(),
        "privacyGuard and coalescer bindingEpoch 100% consistent");
    check(dispatcher.privacyGuard().authorize(frames.get(0)), "frame authorized by privacyGuard");
  }

  private static void testUnbindRebindStrictlyMonotonicEpochNoWrapAround() {
    AtomicLong clock = new AtomicLong(5000L);
    List<OutgoingFrame> sent = new ArrayList<>();
    SocialBadgePushDispatcher dispatcher =
        new SocialBadgePushDispatcher(150L, clock::get, sent::add);

    SessionAudience first = dispatcher.bindSession("sess-mono", 501L, 8001);
    checkEquals(1L, first.bindingEpoch(), "first bind epoch == 1L");
    Packet pkt = L020TitleCollectionCodec.encodeCompleteTitleSubGroup("SUB_MONO");
    OutgoingFrame staleFrame =
        new OutgoingFrame("sess-mono", 501L, 8001, first.bindingEpoch(), 1L, pkt);

    dispatcher.onSessionUnbind("sess-mono");
    check(
        dispatcher.privacyGuard().currentAudience("sess-mono") == null,
        "audience cleared on unbind");
    check(!dispatcher.privacyGuard().authorize(staleFrame), "stale frame rejected while unbound");

    SessionAudience rebound = dispatcher.bindSession("sess-mono", 501L, 8001);
    check(
        rebound.bindingEpoch() > first.bindingEpoch(),
        "rebound epoch strictly greater than old epoch (no wrap to 1L)");
    check(!dispatcher.privacyGuard().authorize(staleFrame), "old frame rejected 100% after rebind");

    OutgoingFrame freshFrame =
        new OutgoingFrame("sess-mono", 501L, 8001, rebound.bindingEpoch(), 2L, pkt);
    check(dispatcher.privacyGuard().authorize(freshFrame), "fresh frame authorized after rebind");

    // Bounded watermark eviction still preserves monotonic epoch via global floor
    L020FramePrivacyGuard boundedGuard = new L020FramePrivacyGuard(4);
    SessionAudience evictedFirst = boundedGuard.bind("sess-evict-0", 900L, 9000);
    boundedGuard.unbind("sess-evict-0");
    for (int i = 1; i <= 12; i++) {
      String sid = "sess-evict-" + i;
      boundedGuard.bind(sid, 900L + i, 9000 + i);
      boundedGuard.unbind(sid);
    }
    check(boundedGuard.watermarkSize() <= 4, "watermark map stays bounded");
    SessionAudience evictedRebound = boundedGuard.bind("sess-evict-0", 900L, 9000);
    check(
        evictedRebound.bindingEpoch() > evictedFirst.bindingEpoch(),
        "evicted session rebind epoch remains strictly monotonic");
  }

  private static void testBoundedCapacitiesRejectWithoutOom() {
    AtomicLong clock = new AtomicLong(6000L);
    L020SessionBadgeCoalescer coalescer = new L020SessionBadgeCoalescer(150L, clock::get, 3, 2, 3);

    for (int i = 1; i <= 5; i++) {
      coalescer.bindSession(new SessionAudience("s-" + i, 100L + i, 1000 + i, 1L));
    }
    checkEquals(3, coalescer.sessionCount(), "global session cap enforced at 3");
    checkEquals(2L, coalescer.capacityRejectedCount(), "2 excess sessions rejected");

    Packet pkt = L020TitleCollectionCodec.encodeCompleteTitleSubGroup("SUB_CAP");
    check(coalescer.enqueueCriticalEvent("s-1", 101L, 1001, pkt), "critical #1 accepted");
    check(coalescer.enqueueCriticalEvent("s-1", 101L, 1001, pkt), "critical #2 accepted");
    check(!coalescer.enqueueCriticalEvent("s-1", 101L, 1001, pkt), "critical #3 rejected at cap");

    check(
        coalescer.markItemCollectionDirty("s-1", 101L, 1001, Map.of("I1", 1L, "I2", 2L, "I3", 3L)),
        "3 item entries accepted at cap");
    check(
        coalescer.markItemCollectionDirty("s-1", 101L, 1001, Map.of("I2", 20L)),
        "in-place update of existing key allowed at cap");
    check(
        !coalescer.markItemCollectionDirty("s-1", 101L, 1001, Map.of("I4", 4L)),
        "4th distinct item key rejected at cap");

    check(
        coalescer.markSummonNpcCountDirty("s-1", 101L, 1001, "N1", 1L)
            && coalescer.markSummonNpcCountDirty("s-1", 101L, 1001, "N2", 2L)
            && coalescer.markSummonNpcCountDirty("s-1", 101L, 1001, "N3", 3L),
        "3 NPC counts accepted");
    check(
        !coalescer.markSummonNpcCountDirty("s-1", 101L, 1001, "N4", 4L),
        "4th distinct NPC rejected at cap");
    check(coalescer.capacityRejectedCount() >= 5L, "capacityRejectedCount tracks all cap hits");
  }

  @SuppressWarnings("removal")
  private static void testTransportAdapterHardening() {
    AtomicInteger pushCalls = new AtomicInteger();
    P12SocialService.SocialPacketPusher pusher =
        new P12SocialService.SocialPacketPusher() {
          @Override
          public void pushToCharacter(int characterId, int opcode, byte[] payload) {
            pushCalls.incrementAndGet();
          }

          @Override
          public void pushToAccount(long accountId, int opcode, byte[] payload) {
            pushCalls.incrementAndGet();
          }
        };

    boolean bareRejected = false;
    try {
      SocialBadgePushDispatcher.socialPusherTransport(pusher);
    } catch (UnsupportedOperationException expected) {
      bareRejected = true;
    }
    check(bareRejected, "bare 1-arg socialPusherTransport throws UnsupportedOperationException");

    SessionManager sessions = new SessionManager();
    EmbeddedChannel activeChannel = new EmbeddedChannel();
    EmbeddedChannel closedChannel = new EmbeddedChannel();
    closedChannel.close().syncUninterruptibly();

    Session gameSession = new Session("s-game", activeChannel, Stage.GAME);
    gameSession.accountId(777L);
    gameSession.characterId(888);
    sessions.add(gameSession);

    Session gatewaySession = new Session("s-gw", activeChannel, Stage.GATEWAY);
    gatewaySession.accountId(777L);
    gatewaySession.characterId(888);
    sessions.add(gatewaySession);

    Session closedSession = new Session("s-closed", closedChannel, Stage.GAME);
    closedSession.accountId(777L);
    closedSession.characterId(888);
    sessions.add(closedSession);

    Session nullChanSession = new Session("s-null", null, Stage.GAME);
    nullChanSession.accountId(777L);
    nullChanSession.characterId(888);
    sessions.add(nullChanSession);

    SocialBadgePushDispatcher.FrameTransport verifiedTransport =
        SocialBadgePushDispatcher.socialPusherTransport(pusher, sessions);
    Packet pkt = L020TitleCollectionCodec.encodeCompleteTitleSubGroup("SUB_NET");

    // Non-GAME, closed channel, null channel, mismatched OIDs all rejected
    verifiedTransport.send(new OutgoingFrame("s-gw", 777L, 888, 1L, 1L, pkt));
    verifiedTransport.send(new OutgoingFrame("s-closed", 777L, 888, 1L, 2L, pkt));
    verifiedTransport.send(new OutgoingFrame("s-null", 777L, 888, 1L, 3L, pkt));
    verifiedTransport.send(new OutgoingFrame("s-game", 999L, 888, 1L, 4L, pkt));
    verifiedTransport.send(new OutgoingFrame("s-game", 777L, 999, 1L, 5L, pkt));
    checkEquals(0, pushCalls.get(), "all invalid session frames blocked by transport adapter");

    // Valid active GAME session succeeds
    verifiedTransport.send(new OutgoingFrame("s-game", 777L, 888, 1L, 6L, pkt));
    checkEquals(1, pushCalls.get(), "valid active GAME session delivered");

    // Revoked session blocked
    gameSession.revoke();
    verifiedTransport.send(new OutgoingFrame("s-game", 777L, 888, 1L, 7L, pkt));
    checkEquals(1, pushCalls.get(), "revoked session blocked");

    // Predicate verifier overload
    SocialBadgePushDispatcher.FrameTransport predicateTransport =
        SocialBadgePushDispatcher.socialPusherTransport(
            pusher, frame -> frame.accountOid() == 777L);
    predicateTransport.send(new OutgoingFrame("s-any", 111L, 888, 1L, 8L, pkt));
    predicateTransport.send(new OutgoingFrame("s-any", 777L, 888, 1L, 9L, pkt));
    checkEquals(2, pushCalls.get(), "predicate verifier allows only matching frame");

    activeChannel.close().syncUninterruptibly();
  }
}
