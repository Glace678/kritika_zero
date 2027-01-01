// 【模块职责】确定性验证 L016 消耗型拾取令牌桶、全三类移动包权威坐标写入门控、主干流同步回滚、拾取零信任与过渡桥接的红队拦截与正向放行逻辑。
// 【上游入口与下游输出】直接驱动 L016LootMotionTokenBucket、L016AuthoritativePositionGate、L016AuthoritativeTransitionBridge 与 VillagePositionStream，断言坐标一致性、风控上报与会话隔离。
// 【线程模型与不变量】单线程确定性合成时钟，全内存无数据库副作用；验证 0ms 连发必拦截、三类移动包统一管控、主干流同步回滚、拾取无基线拒绝与稳定会话键隔离。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整令牌桶速率、拾取半径或门控顺序时同步更新本回归用例的攻防边界断言。

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.expansion.l016.L016AuthoritativePositionGate;
import org.jfzr.expansion.l016.L016AuthoritativePositionGate.CommitVerdict;
import org.jfzr.expansion.l016.L016AuthoritativePositionGate.RiskSummary;
import org.jfzr.expansion.l016.L016AuthoritativeTransitionBridge;
import org.jfzr.expansion.l016.L016LootMotionTokenBucket;
import org.jfzr.expansion.l016.L016LootMotionTokenBucket.BucketSnapshot;
import org.jfzr.expansion.l016.L016LootMotionTokenBucket.StepVerdict;
import org.jfzr.expansion.l016.L016MovementAndLocationGate;
import org.jfzr.expansion.l016.L016SecretRoomBarrierRegistry;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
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
    return makeDungeonSession(sessions, "l016-" + charId, charId, x, y, z);
  }

  private static Session makeDungeonSession(
      SessionManager sessions, String sessionId, int charId, float x, float y, float z) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session(sessionId, channel, Stage.GAME);
    session.account("acc_" + sessionId);
    session.characterId(charId);
    session.playerSerial(1000 + charId);
    session.villageEntry(false);
    session.currentStage("Stg_Secret_01");
    session.combatSector("Sector_01");
    session.dungeonRunId("run-" + sessionId);
    session.identityFrameSent(true);
    session.sceneIdentity(
        new RoleBusinessFrames.Scene(
            1000 + charId, 1, 1, "Stg_Secret_01", x, y, z, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, false));
    session.scenePosition(new float[] {x, y, z});
    sessions.add(session);
    FairPlayReportBridge.clear(session);
    return session;
  }

  private static long countGeometryObservationsFor(long ownerId) {
    long count = 0L;
    for (Map<String, Object> row : SessionObservations.list(null)) {
      if (Long.valueOf(ownerId).equals(row.get("owner"))
          && Signal.Kind.GEOMETRY.equals(row.get("category"))) {
        count++;
      }
    }
    return count;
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
    FairPlayReportBridge.clear(attacker);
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

    // 1. Stream-level rejection (250u exceeds VillagePositionStream burst=150u, within L016 bucket=450u)
    float[] streamOverspeedPos = new float[] {300.0f, 0f, 0f};
    Packet streamHackPkt =
        VillagePositionStream.encodePositionSync(player.playerSerial(), streamOverspeedPos, 101);
    CommitVerdict streamBlocked =
        gate.dispatchAndCommit(player, stream, streamHackPkt, streamOverspeedPos, 101L, ms);
    check(!streamBlocked.committed(), "stream-rejected overspeed must not commit");
    check(
        "MOVEMENT_STREAM_REJECTED".equals(streamBlocked.reason()),
        "expected MOVEMENT_STREAM_REJECTED, got " + streamBlocked.reason());
    check(
        Arrays.equals(player.scenePosition(), legalPos),
        "session.scenePosition must stay at (50,0,0) after stream rejection");

    // 2. Bucket pre-check rejection (2500u exceeds bucket=450u before stream)
    float[] speedHackPos = new float[] {2500.0f, 0f, 0f};
    Packet hackPkt = VillagePositionStream.encodePositionSync(player.playerSerial(), speedHackPos, 102);
    CommitVerdict blocked = gate.dispatchAndCommit(player, stream, hackPkt, speedHackPos, 102L, ms);
    check(!blocked.committed(), "bucket-rejected overspeed must not commit");
    check(
        "HORIZONTAL_BUCKET_EXHAUSTED".equals(blocked.reason()),
        "expected HORIZONTAL_BUCKET_EXHAUSTED, got " + blocked.reason());
    check(
        Arrays.equals(player.scenePosition(), legalPos),
        "session.scenePosition must stay at (50,0,0) after bucket rejection");
    check(
        Arrays.equals(P12CombatReports.stateOf(player).lastPosition, legalPos),
        "P12CombatReports must not overwrite lastPosition with rejected coordinates");
    check(gate.rejectionCount(key) == 2L, "rejection count incremented to 2");

    CommitVerdict explicitReject =
        gate.commitIfAccepted(key, player, new float[] {3000.0f, 0f, 0f}, 103L, ms + 10L, false);
    check(!explicitReject.committed(), "explicit movementAccepted=false must reject");
    check(
        Arrays.equals(player.scenePosition(), legalPos),
        "session.scenePosition preserved on explicit rejection");
    check(gate.rejectionCount(key) == 3L, "rejection count incremented to 3");
    FairPlayReportBridge.clear(player);
  }

  private static void testAllThreeOpcodesStreamSyncAndRepeatedCoordRejection() {
    SessionManager sessions = new SessionManager();
    AtomicLong nanoClock = new AtomicLong(5_000_000_000L);
    VillagePositionStream stream =
        new VillagePositionStream(sessions, (peer, pkt) -> {}, nanoClock::get, 10.0);
    L016LootMotionTokenBucket bucket = new L016LootMotionTokenBucket();
    L016AuthoritativePositionGate gate = new L016AuthoritativePositionGate(bucket);

    Session player = makeDungeonSession(sessions, 304, 0f, 0f, 0f);
    long ms = 40_000L;

    // 1. 0xA8B2 OP_POSITION_SYNC legal
    float[] p1 = new float[] {40f, 0f, 0f};
    Packet pktPos = VillagePositionStream.encodePositionSync(player.playerSerial(), p1, 200);
    check(gate.dispatchAndCommit(null, player, stream, pktPos, ms).committed(),
        "0xA8B2 legal step committed");

    // 2. Repeated coordinate (40,0,0) with regressed timestamp (190 < 200) -> MUST NOT false-accept!
    Packet pktRepeatBadTs = VillagePositionStream.encodePositionSync(player.playerSerial(), p1, 190);
    CommitVerdict repeatBlocked = gate.dispatchAndCommit(null, player, stream, pktRepeatBadTs, ms + 10L);
    check(!repeatBlocked.committed(),
        "repeated coordinate with regressed timestamp must be rejected");
    check("MOVEMENT_STREAM_REJECTED".equals(repeatBlocked.reason()),
        "expected MOVEMENT_STREAM_REJECTED on regressed timestamp, got " + repeatBlocked.reason());

    // 3. 0x66DC OP_ACTION_SYNC legal & overspeed rollback
    nanoClock.addAndGet(500_000_000L);
    ms += 500L;
    float[] p2 = new float[] {80f, 0f, 0f};
    Packet pktActionOk =
        VillagePositionStream.encodeActionSync(
            player.playerSerial(),
            new VillagePositionStream.ActionSync(
                player.playerSerial(), 1, 10, Map.of(), p2[0], p2[1], p2[2],
                (short) 1, (short) 0, (short) 1, (short) 0,
                Float.floatToRawIntBits(1.0f), 0, 0, Float.floatToRawIntBits(0.5f), false));
    check(gate.dispatchAndCommit(null, player, stream, pktActionOk, ms).committed(),
        "0x66DC legal action sync committed");
    check(Arrays.equals(player.scenePosition(), p2), "scenePosition updated by 0x66DC");

    Packet pktActionHack =
        VillagePositionStream.encodeActionSync(
            player.playerSerial(),
            new VillagePositionStream.ActionSync(
                player.playerSerial(), 2, 10, Map.of(), 3000f, 0f, 0f,
                (short) 1, (short) 0, (short) 1, (short) 0,
                Float.floatToRawIntBits(2.0f), 0, 1, Float.floatToRawIntBits(0.5f), false));
    CommitVerdict actionBlocked = gate.dispatchAndCommit(null, player, stream, pktActionHack, ms);
    check(!actionBlocked.committed(), "0x66DC overspeed rejected");
    check(Arrays.equals(player.scenePosition(), p2),
        "0x66DC rejection synced rollback to (80,0,0)");

    // 4. 0x1379 OP_DIRECTION_SYNC legal & overspeed rollback
    nanoClock.addAndGet(500_000_000L);
    ms += 500L;
    float[] p3 = new float[] {120f, 0f, 0f};
    Packet pktDirOk =
        VillagePositionStream.encodeDirectionSync(
            player.playerSerial(), p3, (short) 1, (short) 0, (short) 1, (short) 0);
    check(gate.dispatchAndCommit(null, player, stream, pktDirOk, ms).committed(),
        "0x1379 legal direction sync committed");
    check(Arrays.equals(player.scenePosition(), p3), "scenePosition updated by 0x1379");

    Packet pktDirHack =
        VillagePositionStream.encodeDirectionSync(
            player.playerSerial(), new float[] {4000f, 0f, 0f}, (short) 1, (short) 0, (short) 1, (short) 0);
    CommitVerdict dirBlocked = gate.dispatchAndCommit(null, player, stream, pktDirHack, ms);
    check(!dirBlocked.committed(), "0x1379 overspeed rejected");
    check(Arrays.equals(player.scenePosition(), p3),
        "0x1379 rejection synced rollback to (120,0,0)");

    // Verify VillagePositionStream authoritative position stayed synced at p3 by taking a legal step from p3
    nanoClock.addAndGet(500_000_000L);
    ms += 500L;
    float[] p4 = new float[] {150f, 0f, 0f};
    Packet pktAfterRollback = VillagePositionStream.encodePositionSync(player.playerSerial(), p4, 300);
    check(gate.dispatchAndCommit(null, player, stream, pktAfterRollback, ms).committed(),
        "subsequent legal step from synced rollback anchor (120->150) commits cleanly");
    FairPlayReportBridge.clear(player);
  }

  private static void testZeroTrustUnanchoredPickupAndTransitionBridge() {
    SessionManager sessions = new SessionManager();
    AtomicLong nanoClock = new AtomicLong(10_000_000_000L);
    VillagePositionStream stream =
        new VillagePositionStream(sessions, (peer, pkt) -> {}, nanoClock::get, 10.0);
    L016LootMotionTokenBucket bucket = new L016LootMotionTokenBucket();
    L016AuthoritativePositionGate posGate = new L016AuthoritativePositionGate(bucket);
    L016MovementAndLocationGate moveGate =
        L016MovementAndLocationGate.fromRegistry(L016SecretRoomBarrierRegistry.defaultRegistry());
    L016AuthoritativeTransitionBridge bridge =
        new L016AuthoritativeTransitionBridge(moveGate, posGate);

    Session player = makeDungeonSession(sessions, 305, 80f, 0f, 0f);
    player.currentStage(L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID);
    player.combatSector(L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID);
    long key = L016LootMotionTokenBucket.sessionKeyOf(player);
    long ms = 50_000L;

    // 1. No authoritative baseline -> isPickupAuthorized MUST strictly return false!
    float[] chestPos = new float[] {80f, 0f, 0f};
    boolean unanchoredPickup =
        posGate.isPickupAuthorized(
            null,
            player,
            chestPos,
            chestPos,
            ms,
            L016AuthoritativePositionGate.DEFAULT_PICKUP_RADIUS,
            L016AuthoritativePositionGate.DEFAULT_PICKUP_VERTICAL);
    check(!unanchoredPickup, "pickup without authoritative baseline must strictly fail closed");
    check("PICKUP_NO_AUTHORITATIVE_BASELINE".equals(posGate.riskSummary(key).lastReason()),
        "expected PICKUP_NO_AUTHORITATIVE_BASELINE, got " + posGate.riskSummary(key).lastReason());

    // 2. Use L016AuthoritativeTransitionBridge.onSectorTransition -> seeds both gates & stream!
    bridge.onSectorTransition(
        player,
        stream,
        L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID,
        L016SecretRoomBarrierRegistry.DEFAULT_SECTOR_ID,
        new float[] {70f, 0f, 0f},
        ms);
    check(moveGate.preCheckMovement(null, player, new float[] {80f, 0f, 0f}, ms + 100L),
        "movement passes after transition bridge anchor sync");
    Packet legalMove =
        VillagePositionStream.encodePositionSync(player.playerSerial(), new float[] {80f, 0f, 0f}, 10);
    check(posGate.dispatchAndCommit(null, player, stream, legalMove, ms + 100L).committed(),
        "position gate commits legal step after transition bridge");
    check(
        posGate.isPickupAuthorized(
            null,
            player,
            new float[] {80f, 0f, 0f},
            new float[] {90f, 0f, 0f},
            ms + 120L,
            L016AuthoritativePositionGate.DEFAULT_PICKUP_RADIUS,
            L016AuthoritativePositionGate.DEFAULT_PICKUP_VERTICAL),
        "nearby pickup passes 100% after transition bridge");

    // 3. Disconnect cleanup clears both gates
    bridge.onSessionDisconnect(player, player.dungeonRunId());
    check(bucket.lastAcceptedPosition(key) == null, "transition bridge disconnect cleared position gate");
    check(moveGate.gatekeeper().lastVerifiedAnchor(player, L016SecretRoomBarrierRegistry.DEFAULT_STAGE_ID).isEmpty(),
        "transition bridge disconnect cleared wallclip gate");
    FairPlayReportBridge.clear(player);
  }

  private static void testFairPlayReportingStableKeysAndBoundedEviction() {
    AtomicLong monoNanos = new AtomicLong(20_000_000_000L);
    L016LootMotionTokenBucket bucket =
        new L016LootMotionTokenBucket(450.0, 1280.0, 300.0, 600.0, 2.0, 6, 60_000L, monoNanos::get);
    L016AuthoritativePositionGate gate =
        new L016AuthoritativePositionGate(bucket, monoNanos::get, 1_000L, 6, 60_000L);
    SessionManager sessions = new SessionManager();

    // 1. Rejection triggers FairPlayReportBridge.recordGeometryViolation
    Session attacker = makeDungeonSession(sessions, "sess-fp-306", 306, 0f, 0f, 0f);
    long beforeObs = countGeometryObservationsFor(306L);
    gate.isPickupAuthorized(
        null, attacker, new float[] {0f, 0f, 0f}, new float[] {0f, 0f, 0f}, 60_000L, 450.0, 300.0);
    check(countGeometryObservationsFor(306L) == beforeObs + 1L,
        "rejection triggered FairPlayReportBridge.recordGeometryViolation");
    check(FairPlayReportBridge.lastSignal(attacker).kind() == Signal.Kind.GEOMETRY,
        "FairPlay lastSignal is GEOMETRY");

    // 2. Stable sessionKeyOf before and after characterId assignment (no key split)
    Session preLoad = new Session("sess-stable-conn", new EmbeddedChannel(), Stage.GAME);
    long keyBeforeLoad = L016LootMotionTokenBucket.sessionKeyOf(preLoad);
    preLoad.characterId(777);
    long keyAfterLoad = L016LootMotionTokenBucket.sessionKeyOf(preLoad);
    check(keyBeforeLoad == keyAfterLoad,
        "sessionKeyOf must remain identical before and after characterId load");

    // 3. Reconnect / kick isolation: two connections for same characterId have distinct keys
    Session oldConn = makeDungeonSession(sessions, "sess-conn-old", 888, 0f, 0f, 0f);
    Session newConn = makeDungeonSession(sessions, "sess-conn-new", 888, 100f, 0f, 0f);
    long oldKey = L016LootMotionTokenBucket.sessionKeyOf(oldConn);
    long newKey = L016LootMotionTokenBucket.sessionKeyOf(newConn);
    check(oldKey != newKey, "reconnect connections for same charId must have distinct keys");
    gate.resetAuthoritativePosition(oldConn, new float[] {0f, 0f, 0f}, 60_000L);
    gate.resetAuthoritativePosition(newConn, new float[] {100f, 0f, 0f}, 60_000L);
    gate.clearSession(oldConn);
    check(bucket.lastAcceptedPosition(oldKey) == null, "old connection cleared");
    check(Arrays.equals(bucket.lastAcceptedPosition(newKey), new float[] {100f, 0f, 0f}),
        "clearing old kicked connection must not wipe new connection state");

    // 4. Bounded eviction for buckets & riskStates
    for (int i = 0; i < 15; i++) {
      monoNanos.addAndGet(1_000_000L);
      long k = 9000L + i;
      bucket.resetAuthoritativePosition(k, new float[] {i, 0f, 0f}, 60_000L + i);
      gate.commitIfAccepted(k, null, new float[] {i, 0f, 0f}, i, 60_000L + i, false);
    }
    check(bucket.trackedSessionCount() <= 6 && bucket.trackedSessionCount() > 0,
        "bucket map bounded to <= 6, got " + bucket.trackedSessionCount());
    check(gate.trackedRiskStateCount() <= 6 && gate.trackedRiskStateCount() > 0,
        "riskStates map bounded to <= 6, got " + gate.trackedRiskStateCount());

    FairPlayReportBridge.clear(attacker);
    FairPlayReportBridge.clear(oldConn);
    FairPlayReportBridge.clear(newConn);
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
    FairPlayReportBridge.clear(player);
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
    FairPlayReportBridge.clear(player);
  }

  public static void main(String[] args) {
    testRedTeamZeroMsMicroStepBurstAndRemotePickup();
    testRedTeamZeroMsVerticalBurst();
    testOverspeedRollbackBlocksPositionOverwrite();
    testAllThreeOpcodesStreamSyncAndRepeatedCoordRejection();
    testZeroTrustUnanchoredPickupAndTransitionBridge();
    testFairPlayReportingStableKeysAndBoundedEviction();
    testTimeMonotonicityAndInvalidCoordinates();
    testNormalMovementDashAndPickupPass();
    testAuthoritativeTeleportResetAndSessionCleanup();
    System.out.println("L016LootPickupGuardTest PASS (" + assertions + " assertions)");
  }
}
