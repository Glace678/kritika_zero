// 【模块职责】固化 L067 探针 C07、C12、并发索引删除竞态与随机模糊测试，验证回退交易状态机守卫胶囊 100% 拦截。
// 【上游入口与下游输出】直接调用 L067_FallbackTradeStateGuard 与隔离临时 SQLite 下的 P12SocialService 离线回退路径。
// 【线程模型与不变量】并发竞态用例使用 CountDownLatch 对齐多线程窗口；测试结束自动清理内存托管索引与临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L067 守卫规则或状态白名单后，编译并运行本类 main 核对全部断言。

package org.jfzr.redteam.fuzz;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L067_FallbackTradeStateGuard;
import org.jfzr.session.Session;

public final class TradeEscrowTamperFuzzTest_PR1145 {
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private TradeEscrowTamperFuzzTest_PR1145() {}

  public static void main(String[] args) throws Exception {
    verifyC07PutItemAndSelfEscrowGuards();
    verifyC12CooldownRevisionAndFailClosedGuards();
    verifySnapshotRemovalAndConcurrentRaceGuard();
    verifyDeterministicFuzzMatrix();
    verifyOfflineLegitimateTradeFlow();
    System.out.println("PASS L067 TradeEscrowTamperFuzzTest checks=" + CHECKS.get());
  }

  private static void verifyC07PutItemAndSelfEscrowGuards() {
    String[] blockedStatuses = {"PENDING", "LOCKED", "COMMITTED", "ROLLED_BACK", "", null, "UNKNOWN"};
    for (String status : blockedStatuses) {
      expectThrows(
          IllegalStateException.class,
          () -> L067_FallbackTradeStateGuard.assertPutItemAllowed(status, true),
          "C07 must block putItem in status=" + status);
      expectThrows(
          SecurityException.class,
          () -> L067_FallbackTradeStateGuard.assertPutItemAllowed(status, false),
          "C07 must block non-participant putItem in status=" + status);
    }
    expectThrows(
        SecurityException.class,
        () -> L067_FallbackTradeStateGuard.assertPutItemAllowed("OPEN", false),
        "C07 must block non-participant in OPEN");
    expectThrows(
        SecurityException.class,
        () -> L067_FallbackTradeStateGuard.assertPutItemAllowed("ESCROW", false),
        "C07 must block non-participant in ESCROW");
    L067_FallbackTradeStateGuard.assertPutItemAllowed("OPEN", true);
    L067_FallbackTradeStateGuard.assertPutItemAllowed("ESCROW", true);
    CHECKS.addAndGet(2);

    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, 101, false),
        "C07 must block self-escrow initiatorId==partnerId");
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, 102, true),
        "C07 must block overwriting partner active trade index");
    expectThrows(
        IllegalArgumentException.class,
        () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(0, 102, false),
        "C07 must reject non-positive initiatorId");
    expectThrows(
        IllegalArgumentException.class,
        () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, -5, false),
        "C07 must reject non-positive partnerId");
    L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(101, 102, false);
    CHECKS.incrementAndGet();
  }

  private static void verifyC12CooldownRevisionAndFailClosedGuards() {
    check(L067_FallbackTradeStateGuard.clampConfirmCooldownMs(0L) == 1000L, "clamp 0 -> 1000");
    check(L067_FallbackTradeStateGuard.clampConfirmCooldownMs(-1L) == 1000L, "clamp -1 -> 1000");
    check(
        L067_FallbackTradeStateGuard.clampConfirmCooldownMs(Long.MIN_VALUE) == 1000L,
        "clamp MIN_VALUE -> 1000");
    check(L067_FallbackTradeStateGuard.clampConfirmCooldownMs(999L) == 1000L, "clamp 999 -> 1000");
    check(L067_FallbackTradeStateGuard.clampConfirmCooldownMs(1000L) == 1000L, "clamp 1000 -> 1000");
    check(L067_FallbackTradeStateGuard.clampConfirmCooldownMs(3000L) == 3000L, "clamp 3000 -> 3000");

    long updatedMs = 10_000L;
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertCooldownAndRevision(updatedMs, 10_500L, 0L, 2, 2),
        "C12 first/second confirm must enforce >=1000ms even when configured=0");
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertCooldownAndRevision(updatedMs, 10_999L, -500L, 2, 2),
        "C12 must reject at 999ms elapsed");
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertCooldownAndRevision(updatedMs, 9_999L, 3000L, 2, 2),
        "C12 must reject clock skew nowMs < updatedMs");
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertCooldownAndRevision(updatedMs, 15_000L, 1000L, 3, 2),
        "C12 must reject stale revision even after cooldown elapsed");
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertCooldownAndRevision(updatedMs, 15_000L, 1000L, -1, -1),
        "C12 must reject negative revisions");

    L067_FallbackTradeStateGuard.assertCooldownAndRevision(updatedMs, 11_000L, 0L, 2, 2);
    L067_FallbackTradeStateGuard.assertCooldownAndRevision(0L, 11_000L, 0L, 0, 0);
    CHECKS.addAndGet(2);

    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertLiveChannelNeverFallback(true, false),
        "C12 must fail-closed when live channel has stockBridge disabled");
    L067_FallbackTradeStateGuard.assertLiveChannelNeverFallback(true, true);
    L067_FallbackTradeStateGuard.assertLiveChannelNeverFallback(false, false);
    L067_FallbackTradeStateGuard.assertLiveChannelNeverFallback(false, true);
    CHECKS.addAndGet(3);
  }

  private static void verifySnapshotRemovalAndConcurrentRaceGuard() throws Exception {
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertRemovalMatchesSnapshot("ESCROW", "LOCKED"),
        "Must block removing concurrently LOCKED trade");
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertRemovalMatchesSnapshot("LOCKED", "LOCKED"),
        "Must block removing LOCKED trade even if snapshot matched");
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertRemovalMatchesSnapshot("OPEN", "COMMITTED"),
        "Must block removing COMMITTED trade");
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertRemovalMatchesSnapshot("PENDING", "OPEN"),
        "Must block removing when snapshot status drifted");
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertRemovalMatchesSnapshot(null, "OPEN"),
        "Must block null expected status");
    expectThrows(
        IllegalStateException.class,
        () -> L067_FallbackTradeStateGuard.assertRemovalMatchesSnapshot("OPEN", null),
        "Must block null current status");

    L067_FallbackTradeStateGuard.assertRemovalMatchesSnapshot("PENDING", "PENDING");
    L067_FallbackTradeStateGuard.assertRemovalMatchesSnapshot("OPEN", "OPEN");
    L067_FallbackTradeStateGuard.assertRemovalMatchesSnapshot("ESCROW", "ESCROW");
    CHECKS.addAndGet(3);

    runConcurrentBeginVsLockRace(40);
  }

  private static void runConcurrentBeginVsLockRace(int rounds) throws Exception {
    var pool = Executors.newFixedThreadPool(2);
    try {
      for (int i = 0; i < rounds; i++) {
        String tradeId = "tr-race-" + i;
        var statusMap = new ConcurrentHashMap<String, String>();
        var charIndex = new ConcurrentHashMap<Integer, String>();
        statusMap.put(tradeId, "ESCROW");
        charIndex.put(201, tradeId);
        charIndex.put(202, tradeId);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<String> observedPostLock = new AtomicReference<>("");

        Future<?> staleBegin = pool.submit(() -> {
          ready.countDown();
          awaitLatch(start);
          statusMap.computeIfPresent(tradeId, (id, current) -> {
            try {
              L067_FallbackTradeStateGuard.assertRemovalMatchesSnapshot("ESCROW", current);
              charIndex.remove(201, id);
              charIndex.remove(202, id);
              return null;
            } catch (IllegalStateException blocked) {
              return current;
            }
          });
        });

        Future<?> lockAndPersist = pool.submit(() -> {
          ready.countDown();
          awaitLatch(start);
          statusMap.computeIfPresent(tradeId, (id, current) -> "LOCKED");
          if ("LOCKED".equals(statusMap.get(tradeId))) {
            observedPostLock.set(charIndex.getOrDefault(201, ""));
          }
        });

        ready.await();
        start.countDown();
        staleBegin.get();
        lockAndPersist.get();

        if ("LOCKED".equals(statusMap.get(tradeId))) {
          check(
              tradeId.equals(charIndex.get(201)) && tradeId.equals(charIndex.get(202)),
              "LOCKED trade index must remain intact until DB persistence commits");
          check(
              tradeId.equals(observedPostLock.get()),
              "LOCKED trade index vanished before persistence window");
        }
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void verifyDeterministicFuzzMatrix() {
    SplittableRandom rng = new SplittableRandom(0x67_2026L);
    String[] statuses = {"PENDING", "OPEN", "ESCROW", "LOCKED", "COMMITTED", "ROLLED_BACK", null};
    for (int i = 0; i < 500; i++) {
      String status = statuses[rng.nextInt(statuses.length)];
      boolean participant = rng.nextBoolean();
      boolean shouldAllowPut = participant && ("OPEN".equals(status) || "ESCROW".equals(status));
      assertOutcome(
          shouldAllowPut,
          () -> L067_FallbackTradeStateGuard.assertPutItemAllowed(status, participant),
          "fuzz putItem iter=" + i);

      long configured = rng.nextLong(-5_000L, 5_000L);
      long clamped = L067_FallbackTradeStateGuard.clampConfirmCooldownMs(configured);
      check(clamped >= 1000L && clamped >= configured, "fuzz clamp iter=" + i);

      long updated = 100_000L;
      long delta = rng.nextLong(-500L, 5_500L);
      int actualRev = rng.nextInt(0, 4);
      int expectedRev = rng.nextInt(0, 4);
      boolean shouldAllowConfirm = actualRev == expectedRev && delta >= clamped;
      assertOutcome(
          shouldAllowConfirm,
          () -> L067_FallbackTradeStateGuard.assertCooldownAndRevision(
              updated, updated + delta, configured, actualRev, expectedRev),
          "fuzz confirm iter=" + i);

      boolean hasChannel = rng.nextBoolean();
      boolean bridgeEnabled = rng.nextBoolean();
      assertOutcome(
          !(hasChannel && !bridgeEnabled),
          () -> L067_FallbackTradeStateGuard.assertLiveChannelNeverFallback(hasChannel, bridgeEnabled),
          "fuzz failClosed iter=" + i);

      int initId = rng.nextInt(-2, 6);
      int partnerId = rng.nextInt(-2, 6);
      boolean partnerBusy = rng.nextBoolean();
      boolean shouldAllowPartner = initId > 0 && partnerId > 0 && initId != partnerId && !partnerBusy;
      assertOutcome(
          shouldAllowPartner,
          () -> L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(initId, partnerId, partnerBusy),
          "fuzz partner iter=" + i);
    }
  }

  private static void verifyOfflineLegitimateTradeFlow() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-offline-");
    int charA = 70671;
    int charB = 70672;
    try (Database db = new Database(dir.resolve("l067.db").toString())) {
      try {
        db.applySchema();
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        Session sessionA = offlineSession(charA, "L067Alice");
        Session sessionB = offlineSession(charB, "L067Bob");

        L067_FallbackTradeStateGuard.assertLiveChannelNeverFallback(sessionA.channel() != null, false);
        dispatch(dao, charA, sessionA, P12SocialService.OP_TRADE_BEGIN, wide("L067Bob"));
        var afterBegin = P12SocialService.currentTrade(charA);
        check(afterBegin != null && "PENDING".equals(afterBegin.status()), "offline begin -> PENDING");

        dispatch(dao, charB, sessionB, P12SocialService.OP_TRADE_ANSWER, new PacketWriter().u32(0).toByteArray());
        var afterAnswer = P12SocialService.currentTrade(charA);
        check(afterAnswer != null && "OPEN".equals(afterAnswer.status()), "offline answer -> OPEN");

        L067_FallbackTradeStateGuard.assertPutItemAllowed(afterAnswer.status(), true);
        dispatch(dao, charA, sessionA, P12SocialService.OP_TRADE_PUT_ITEM, new PacketWriter().u64(9001L).toByteArray());
        var afterPut = P12SocialService.currentTrade(charA);
        check(afterPut != null && "ESCROW".equals(afterPut.status()), "offline putItem -> ESCROW");
        check(afterPut.itemsA().contains(9001L), "offline putItem recorded uid=9001");

        L067_FallbackTradeStateGuard.assertPartnerRegistrationSafe(charA, charB, false);
        boolean partnerAdded = P12SocialService.registerPartnerEscrow(dao, charA, charB, 100L, Set.of(9002L));
        check(partnerAdded, "offline registerPartnerEscrow succeeded");
        CHECKS.incrementAndGet();
      } finally {
        P12SocialService.onCharacterDisconnect(null, charA);
        P12SocialService.onCharacterDisconnect(null, charB);
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static Session offlineSession(int characterId, String account) {
    Session session = new Session("offline-" + characterId, null, null);
    session.characterId(characterId);
    session.account(account);
    return session;
  }

  private static Map<String, Object> dispatch(
      P12WaveStateDao dao, int characterId, Session session, int opcode, byte[] body) {
    Map<String, Object> overrides = new HashMap<>();
    Packet packet = new Packet(opcode, body);
    P12SocialService.handleWave3(dao, characterId, session, "TradeSystem", packet, overrides);
    return overrides;
  }

  private static byte[] wide(String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    return new PacketWriter().u16(text.length() + 1).bytes(utf16).u16(0).toByteArray();
  }

  private static void assertOutcome(boolean shouldPass, Runnable action, String context) {
    if (shouldPass) {
      action.run();
      CHECKS.incrementAndGet();
      return;
    }
    expectThrows(RuntimeException.class, action, context);
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, Runnable action, String context) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expected.isInstance(thrown)) {
        CHECKS.incrementAndGet();
        return;
      }
      throw new AssertionError(context + " threw unexpected " + thrown.getClass().getName(), thrown);
    }
    throw new AssertionError(context + " expected " + expected.getSimpleName() + " but succeeded");
  }

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
    CHECKS.incrementAndGet();
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while synchronizing race test", interrupted);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      var paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
