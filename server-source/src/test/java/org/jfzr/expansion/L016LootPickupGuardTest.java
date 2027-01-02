// 【模块职责】确定性验证 L016 消耗型拾取令牌桶与权威坐标写入门控的红队拦截与正向放行逻辑。
// 【上游入口与下游输出】直接驱动 L016LootMotionTokenBucket、L016AuthoritativePositionGate 与 VillagePositionStream，断言坐标一致性、风控计数与拾取授权。
// 【线程模型与不变量】单线程确定性合成时钟，全内存无数据库副作用；验证 0ms 连发必拦截、超速拒收不覆写、正常移动与合法换区重置 100% 放行。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整令牌桶速率或拾取半径阈值时同步更新本回归用例的攻防边界断言。

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.expansion.l016.L016AuthoritativePositionGate;
import org.jfzr.expansion.l016.L016AuthoritativePositionGate.CommitVerdict;
import org.jfzr.expansion.l016.L016AuthoritativePositionGate.RiskSummary;
import org.jfzr.expansion.l016.L016LootMotionTokenBucket;
import org.jfzr.expansion.l016.L016LootMotionTokenBucket.BucketSnapshot;
import org.jfzr.expansion.l016.L016LootMotionTokenBucket.StepVerdict;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L016LootPickupGuardTest {
  private static int assertions;

  private L016LootPickupGuardTest() {}

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static Session makeDungeonSession(
      SessionManager sessions, int charId, float x, float y, float z) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l016-" + charId, channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(1000 + charId);
    session.villageEntry(false);
    session.currentStage("Stg_Secret_01");
    session.combatSector("Sector_01");
    session.identityFrameSent(true);
    session.sceneIdentity(
        new RoleBusinessFrames.Scene(
            1000 + charId, 1, 1, "Stg_Secret_01", x, y, z, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, false));
    session.scenePosition(new float[] {x, y, z});
    sessions.add(session);
    return session;
  }

  private static void testRedTeamZeroMsMicroStepBurstAndRemotePickup() {
    L016LootMotionTokenBucket bucket = new L016LootMotionTokenBucket();
    L016AuthoritativePositionGate gate = new L016AuthoritativePositionGate(bucket);
    SessionManager sessions = new SessionManager();
    Session attacker = makeDungeonSession(sessions, 101, 0f, 0f, 0f);
    long key = L016LootMotionTokenBucket.sessionKeyOf(attacker);
    long t0 = 10_000L;

    CommitVerdict seed = gate.commitIfAccepted(key, attacker, new float[] {0f, 0f, 0f}, 100L, t0, true);
    check(seed.committed(), "initial seed should commit");

    int acceptedFrames = 0;
    int rejectedFrames = 0;
    for (int frame = 1; frame <= 20; frame++) {
      float targetX = frame * 449.0f;
      CommitVerdict v =
          gate.commitIfAccepted(key, attacker, new float[] {targetX, 0f, 0f}, 100L + frame, t0, true);
      if (v.committed()) {
        acceptedFrames++;
      } else {
        rejectedFrames++;
      }
    }

    check(acceptedFrames == 1, "only frame 1 consumes the 450 horizontal burst, got " + acceptedFrames);
    check(rejectedFrames == 19, "frames 2..20 in 0ms must all be rejected, got " + rejectedFrames);
    check(
        Arrays.equals(attacker.scenePosition(), new float[] {449.0f, 0f, 0f}),
        "session.scenePosition must remain locked at first legal step (449,0,0)");
    check(
        Arrays.equals(bucket.lastAcceptedPosition(key), new float[] {449.0f, 0f, 0f}),
        "bucket lastAcceptedPos must remain at (449,0,0)");

    BucketSnapshot snap = bucket.snapshot(key);
    check(snap != null && snap.horizontalTokens() <= 1.0001, "horizontal burst tokens nearly depleted");
    check(snap.rejectedSteps() == 19L, "bucket recorded 19 rejected steps");

    float[] secretChestPos = new float[] {4000.0f, 0f, 0f};
    boolean pickupFromAuth =
        gate.isPickupAuthorized(
            key,
            attacker.scenePosition(),
            secretChestPos,
            t0,
            L016AuthoritativePositionGate.DEFAULT_PICKUP_RADIUS,
            L016AuthoritativePositionGate.DEFAULT_PICKUP_VERTICAL);
    check(!pickupFromAuth, "0x825B pickup of chest 4000 units away must be rejected");

    boolean pickupSpoofedPos =
        gate.isPickupAuthorized(
            key,
            secretChestPos,
            secretChestPos,
            t0,
            L016AuthoritativePositionGate.DEFAULT_PICKUP_RADIUS,
            L016AuthoritativePositionGate.DEFAULT_PICKUP_VERTICAL);
    check(!pickupSpoofedPos, "0x825B pickup with spoofed chest coordinate must be rejected");

    RiskSummary risk = gate.riskSummary(key);
    check(risk.rejectedCount() == 21L, "risk summary must record 19 move + 2 pickup rejections");
    check(
        "PICKUP_HORIZONTAL_BUCKET_EXHAUSTED".equals(risk.lastReason()),
        "last risk reason should reflect exhausted horizontal bucket, got " + risk.lastReason());
  }

  private static void testRedTeamZeroMsVerticalBurst() {
    L016LootMotionTokenBucket bucket = new L016LootMotionTokenBucket();
    long key = 202L;
    long t0 = 20_000L;

    check(bucket.verifyAndConsumeStep(key, new float[] {0f, 0f, 0f}, t0).accepted(), "seed ok");
    StepVerdict first = bucket.verifyAndConsumeStep(key, new float[] {0f, 299.0f, 0f}, t0);
    check(first.accepted(), "first 299 vertical burst accepted");
    StepVerdict second = bucket.verifyAndConsumeStep(key, new float[] {0f, 598.0f, 0f}, t0);
    check(!second.accepted(), "second 0ms 299 vertical jump must be rejected");
    check(
        "VERTICAL_BUCKET_EXHAUSTED".equals(second.reason()),
        "expected VERTICAL_BUCKET_EXHAUSTED, got " + second.reason());
    check(
        Arrays.equals(bucket.lastAcceptedPosition(key), new float[] {0f, 299.0f, 0f}),
        "vertical position must not advance on rejection");
  }

  private static void testOverspeedRollbackBlocksPositionOverwrite() {
    SessionManager sessions = new SessionManager();
    AtomicLong nanoClock = new AtomicLong(1_000_000_000L);
    VillagePositionStream stream =
        new VillagePositionStream(sessions, (peer, pkt) -> {}, nanoClock::get, 10.0);
    L016LootMotionTokenBucket bucket = new L016LootMotionTokenBucket();
    L016AuthoritativePositionGate gate = new L016AuthoritativePositionGate(bucket);

    Session player = makeDungeonSession(sessions, 303, 0f, 0f, 0f);
    long key = L016LootMotionTokenBucket.sessionKeyOf(player);
    long ms = 30_000L;

    float[] legalPos = new float[] {50.0f, 0f, 0f};
    Packet legalPkt = VillagePositionStream.encodePositionSync(player.playerSerial(), legalPos, 100);
    CommitVerdict ok = gate.dispatchAndCommit(player, stream, legalPkt, legalPos, 100L, ms);
    check(ok.committed(), "legal solo-dungeon movement should commit even when fanout=0");
    check(Arrays.equals(player.scenePosition(), legalPos), "scenePosition updated to (50,0,0)");
    check(
        Arrays.equals(P12CombatReports.stateOf(player).lastPosition, legalPos),
        "P12CombatReports recorded legal position");

    float[] speedHackPos = new float[] {2500.0f, 0f, 0f};
    Packet hackPkt = VillagePositionStream.encodePositionSync(player.playerSerial(), speedHackPos, 101);
    CommitVerdict blocked = gate.dispatchAndCommit(player, stream, hackPkt, speedHackPos, 101L, ms);
    check(!blocked.committed(), "overspeed uplink rejected by VillagePositionStream must not commit");
    check(
        "MOVEMENT_STREAM_REJECTED".equals(blocked.reason()),
        "expected MOVEMENT_STREAM_REJECTED, got " + blocked.reason());
    check(
        Arrays.equals(player.scenePosition(), legalPos),
        "session.scenePosition must stay at (50,0,0) after overspeed rejection");
    check(
        Arrays.equals(P12CombatReports.stateOf(player).lastPosition, legalPos),
        "P12CombatReports must not overwrite lastPosition with rejected coordinates");
    check(gate.rejectionCount(key) == 1L, "rejection count incremented to 1");

    CommitVerdict explicitReject =
        gate.commitIfAccepted(key, player, new float[] {3000.0f, 0f, 0f}, 102L, ms + 10L, false);
    check(!explicitReject.committed(), "explicit movementAccepted=false must reject");
    check(
        Arrays.equals(player.scenePosition(), legalPos),
        "session.scenePosition preserved on explicit rejection");
    check(gate.rejectionCount(key) == 2L, "rejection count incremented to 2");
  }

  private static void testTimeMonotonicityAndInvalidCoordinates() {
    L016LootMotionTokenBucket bucket = new L016LootMotionTokenBucket();
    long key = 404L;
    long t0 = 50_000L;

    bucket.verifyAndConsumeStep(key, new float[] {0f, 0f, 0f}, t0);
    check(bucket.verifyAndConsumeStep(key, new float[] {449f, 0f, 0f}, t0).accepted(), "drain burst");

    StepVerdict clockBack = bucket.verifyAndConsumeStep(key, new float[] {600f, 0f, 0f}, t0 - 5_000L);
    check(!clockBack.accepted(), "clock regression must clamp dtSec to 0 and reject");

    StepVerdict hugeJump =
        bucket.verifyAndConsumeStep(key, new float[] {5000f, 0f, 0f}, t0 + 1_000_000L);
    check(!hugeJump.accepted(), "huge time jump must clamp dtSec to MAX_REFILL_DT=2.0s and reject");

    StepVerdict nanPos =
        bucket.verifyAndConsumeStep(key, new float[] {Float.NaN, 0f, 0f}, t0 + 100L);
    check(!nanPos.accepted(), "NaN coordinate must be rejected");

    StepVerdict oobPos =
        bucket.verifyAndConsumeStep(key, new float[] {200_000f, 0f, 0f}, t0 + 100L);
    check(!oobPos.accepted(), "out-of-bounds coordinate must be rejected");

    check(
        Arrays.equals(bucket.lastAcceptedPosition(key), new float[] {449f, 0f, 0f}),
        "baseline must remain intact after invalid/clock attacks");
  }

  private static void testNormalMovementDashAndPickupPass() {
    L016LootMotionTokenBucket bucket = new L016LootMotionTokenBucket();
    L016AuthoritativePositionGate gate = new L016AuthoritativePositionGate(bucket);
    SessionManager sessions = new SessionManager();
    Session player = makeDungeonSession(sessions, 505, 0f, 0f, 0f);
    long key = L016LootMotionTokenBucket.sessionKeyOf(player);
    long nowMs = 60_000L;

    gate.commitIfAccepted(key, player, new float[] {0f, 0f, 0f}, 1L, nowMs, true);

    float x = 0f;
    for (int i = 1; i <= 10; i++) {
      nowMs += 100L;
      x += 80.0f;
      CommitVerdict run =
          gate.commitIfAccepted(key, player, new float[] {x, 0f, 0f}, 1L + i, nowMs, true);
      check(run.committed(), "normal running step " + i + " must pass");
    }

    nowMs += 50L;
    x += 400.0f;
    CommitVerdict dash =
        gate.commitIfAccepted(key, player, new float[] {x, 0f, 0f}, 20L, nowMs, true);
    check(dash.committed(), "short 400-unit dash in 50ms must pass using burst bucket");

    float[] nearbyDrop = new float[] {x + 200.0f, 40.0f, 0f};
    boolean canPickup =
        gate.isPickupAuthorized(
            key,
            player.scenePosition(),
            nearbyDrop,
            nowMs + 50L,
            L016AuthoritativePositionGate.DEFAULT_PICKUP_RADIUS,
            L016AuthoritativePositionGate.DEFAULT_PICKUP_VERTICAL);
    check(canPickup, "legitimate nearby drop pickup must pass 100%");
    check(gate.rejectionCount(key) == 0L, "normal play must have zero false-positive rejections");
  }

  private static void testAuthoritativeTeleportResetAndSessionCleanup() {
    L016LootMotionTokenBucket bucket = new L016LootMotionTokenBucket();
    L016AuthoritativePositionGate gate = new L016AuthoritativePositionGate(bucket);
    SessionManager sessions = new SessionManager();
    Session player = makeDungeonSession(sessions, 606, 0f, 0f, 0f);
    long key = L016LootMotionTokenBucket.sessionKeyOf(player);
    long nowMs = 80_000L;

    gate.commitIfAccepted(key, player, new float[] {0f, 0f, 0f}, 1L, nowMs, true);
    gate.commitIfAccepted(key, player, new float[] {449f, 0f, 0f}, 2L, nowMs, true);

    float[] portalDest = new float[] {5000.0f, 100.0f, 5000.0f};
    gate.resetAuthoritativePosition(player, portalDest, nowMs + 10L);
    check(Arrays.equals(player.scenePosition(), portalDest), "portal reset updates scenePosition");
    BucketSnapshot afterReset = bucket.snapshot(key);
    check(
        afterReset != null
            && Math.abs(afterReset.horizontalTokens() - L016LootMotionTokenBucket.DEFAULT_MAX_BURST_HORIZONTAL) < 1e-6
            && Math.abs(afterReset.verticalTokens() - L016LootMotionTokenBucket.DEFAULT_MAX_BURST_VERTICAL) < 1e-6,
        "portal reset refills horizontal and vertical burst buckets");

    float[] newSectorStep = new float[] {5120.0f, 100.0f, 5000.0f};
    CommitVerdict stepAfterPortal =
        gate.commitIfAccepted(key, player, newSectorStep, 3L, nowMs + 110L, true);
    check(stepAfterPortal.committed(), "movement after legal portal reset must pass");

    float[] newSectorLoot = new float[] {5220.0f, 120.0f, 5000.0f};
    boolean pickupOk =
        gate.isPickupAuthorized(
            key,
            player.scenePosition(),
            newSectorLoot,
            nowMs + 120L,
            L016AuthoritativePositionGate.DEFAULT_PICKUP_RADIUS,
            L016AuthoritativePositionGate.DEFAULT_PICKUP_VERTICAL);
    check(pickupOk, "pickup in new sector after authoritative reset must pass");

    gate.clearSession(key);
    check(bucket.trackedSessionCount() == 0, "clearSession removes session bucket");
    check(bucket.lastAcceptedPosition(key) == null, "cleared session has no baseline");
    check(gate.rejectionCount(key) == 0L, "cleared session has no lingering risk state");
  }

  private static void testConcurrentStepResetAndClearNoRace() throws Exception {
    L016LootMotionTokenBucket bucket =
        new L016LootMotionTokenBucket(
            L016LootMotionTokenBucket.DEFAULT_MAX_BURST_HORIZONTAL,
            L016LootMotionTokenBucket.DEFAULT_MAX_SPEED_HORIZONTAL,
            L016LootMotionTokenBucket.DEFAULT_MAX_BURST_VERTICAL,
            L016LootMotionTokenBucket.DEFAULT_MAX_SPEED_VERTICAL,
            L016LootMotionTokenBucket.MAX_REFILL_DT,
            64,
            60_000L,
            false);
    long hotKey = 707L;
    ExecutorService pool = Executors.newFixedThreadPool(4);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int t = 0; t < 4; t++) {
        final int tid = t;
        futures.add(
            pool.submit(
                () -> {
                  try {
                    start.await();
                  } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                  for (int i = 0; i < 1_000; i++) {
                    long now = 100_000L + i * 10L;
                    long key = (i % 3 == 0) ? hotKey : (hotKey + (i % 20));
                    if (tid == 0) {
                      bucket.verifyAndConsumeStep(key, new float[] {i % 100, 0f, 0f}, now);
                    } else if (tid == 1) {
                      bucket.resetAuthoritativePosition(key, new float[] {10f, 0f, 0f}, now);
                    } else if (tid == 2) {
                      bucket.clearSession(key);
                    } else {
                      bucket.previewStep(key, new float[] {15f, 0f, 0f}, now);
                    }
                  }
                }));
      }
      start.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    check(
        bucket.trackedSessionCount() <= 64,
        "concurrent workload must keep trackedSessionCount bounded, got " + bucket.trackedSessionCount());
    bucket.clearSession(hotKey);
    check(bucket.lastAcceptedPosition(hotKey) == null, "cleared hotKey must have no stale baseline");
  }

  private static void testBoundedCapacityTtlEvictionAndUnseededPreview() {
    L016LootMotionTokenBucket bucket =
        new L016LootMotionTokenBucket(
            L016LootMotionTokenBucket.DEFAULT_MAX_BURST_HORIZONTAL,
            L016LootMotionTokenBucket.DEFAULT_MAX_SPEED_HORIZONTAL,
            L016LootMotionTokenBucket.DEFAULT_MAX_BURST_VERTICAL,
            L016LootMotionTokenBucket.DEFAULT_MAX_SPEED_VERTICAL,
            L016LootMotionTokenBucket.MAX_REFILL_DT,
            4,
            1_000L,
            false);
    StepVerdict unseeded = bucket.previewStep(9_999L, new float[] {10f, 0f, 0f}, 1_000L);
    check(!unseeded.accepted(), "default previewStep must reject unseeded session");
    check("NO_BASELINE".equals(unseeded.reason()), "unseeded previewStep reason must be NO_BASELINE");

    L016LootMotionTokenBucket permissiveBucket =
        new L016LootMotionTokenBucket(
            L016LootMotionTokenBucket.DEFAULT_MAX_BURST_HORIZONTAL,
            L016LootMotionTokenBucket.DEFAULT_MAX_SPEED_HORIZONTAL,
            L016LootMotionTokenBucket.DEFAULT_MAX_BURST_VERTICAL,
            L016LootMotionTokenBucket.DEFAULT_MAX_SPEED_VERTICAL,
            L016LootMotionTokenBucket.MAX_REFILL_DT,
            4,
            1_000L,
            true);
    StepVerdict permissiveUnseeded =
        permissiveBucket.previewStep(9_999L, new float[] {10f, 0f, 0f}, 1_000L);
    check(
        permissiveUnseeded.accepted() && "NO_BASELINE".equals(permissiveUnseeded.reason()),
        "allowUnseededPreview=true must preserve legacy NO_BASELINE pass");

    long t0 = 50_000L;
    for (long k = 1L; k <= 10L; k++) {
      bucket.verifyAndConsumeStep(k, new float[] {k, 0f, 0f}, t0 + k);
    }
    check(
        bucket.trackedSessionCount() <= 4,
        "trackedSessionCount must not exceed maxTrackedSessions=4, got " + bucket.trackedSessionCount());

    bucket.verifyAndConsumeStep(99L, new float[] {0f, 0f, 0f}, t0 + 5_000L);
    check(
        bucket.trackedSessionCount() == 1,
        "expired buckets must be swept after sessionTtlMs, got " + bucket.trackedSessionCount());

    L016AuthoritativePositionGate gate = new L016AuthoritativePositionGate(bucket, 4, 1_000L);
    for (long k = 1L; k <= 10L; k++) {
      gate.commitIfAccepted(k, null, new float[] {0f, 0f, 0f}, k, t0 + k, false);
    }
    check(
        gate.trackedRiskStateCount() <= 4,
        "trackedRiskStateCount must not exceed maxTrackedRiskStates=4, got " + gate.trackedRiskStateCount());
    gate.commitIfAccepted(99L, null, new float[] {0f, 0f, 0f}, 99L, t0 + 5_000L, false);
    check(
        gate.trackedRiskStateCount() == 1,
        "expired riskStates must be swept after riskStateTtlMs, got " + gate.trackedRiskStateCount());
  }

  public static void main(String[] args) throws Exception {
    testRedTeamZeroMsMicroStepBurstAndRemotePickup();
    testRedTeamZeroMsVerticalBurst();
    testOverspeedRollbackBlocksPositionOverwrite();
    testTimeMonotonicityAndInvalidCoordinates();
    testNormalMovementDashAndPickupPass();
    testAuthoritativeTeleportResetAndSessionCleanup();
    testConcurrentStepResetAndClearNoRace();
    testBoundedCapacityTtlEvictionAndUnseededPreview();
    System.out.println("L016LootPickupGuardTest PASS (" + assertions + " assertions)");
  }
}
