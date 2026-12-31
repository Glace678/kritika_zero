package org.jfzr.redteam.fuzz;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.BuffTickScheduler.BuffSnapshot;
import org.jfzr.combat.BuffTickScheduler.BuffSpec;
import org.jfzr.combat.BuffTickScheduler.FloorEffect;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12CombatReports.ActorReportState;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L058_P12CombatUplinkGuard;
import org.jfzr.redteam.guards.L058_P12CombatUplinkGuard.AuditMetrics;
import org.jfzr.redteam.guards.L058_P12CombatUplinkGuard.BroadcastScope;
import org.jfzr.redteam.guards.L058_P12CombatUplinkGuard.DetachGuardResult;
import org.jfzr.redteam.guards.L058_P12CombatUplinkGuard.FloorGuardResult;
import org.jfzr.redteam.guards.L058_P12CombatUplinkGuard.ProjectileTrackResult;
import org.jfzr.redteam.guards.L058_P12CombatUplinkGuard.RejectReason;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/**
 * Live-fire exploit reproduction, guard verification, boundary fuzzing, and negative-control suite
 * for {@link L058_P12CombatUplinkGuard}.
 */
public final class L058_P12CombatUplinkAbuseTest {
  private static final AtomicInteger ASSERTIONS = new AtomicInteger();

  private L058_P12CombatUplinkAbuseTest() {}

  public static void main(String[] args) throws Exception {
    reproduceBaselineVulnerabilities();
    testDetachAuthorityScopeAndRateLimit();
    testProjectileBoundedLruAndTtl();
    testFloorQuotaSpatialInfoIdAndIsolation();
    testBoundaryFuzzAndConcurrency();
    testLegitimateCombatNegativeControls();
    System.out.println(
        "[L058_P12CombatUplinkAbuseTest] ALL SUITES PASSED (" + ASSERTIONS.get() + " assertions)");
  }

  private static void reproduceBaselineVulnerabilities() {
    long nowMs = System.currentTimeMillis();
    List<Packet> emitted = new ArrayList<>();
    BuffTickScheduler scheduler = new BuffTickScheduler(emitted::add, null);
    Session attacker = createGameSession("l058-base-1", 1001, "run-A", 0.0F, 0.0F, 0.0F);
    ActorReportState state = P12CombatReports.stateOf(attacker);
    state.dead = true;

    BuffSpec bossDebuff = new BuffSpec(
        "BOSS_BLEED", "BOSS_DEBUFF", 1, 5, 30_000L, 1_000L, 250.0, 0.0, Map.of(), true, false);
    BuffSpec globalAura = new BuffSpec(
        "WORLD_CURSE", "GLOBAL", 1, 1, 60_000L, 0L, 0.0, 0.0, Map.of("atk", -50.0), false, true);
    scheduler.applyBuff(1001, 9999, bossDebuff, nowMs);
    scheduler.applyBuff(1001, 9999, globalAura, nowMs);
    emitted.clear();

    // Baseline Vuln 1: dead client sends OP_DETACH_ALL(detachGlobal=true) -> strips debuff+global
    ByteBuffer detachBody = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN);
    detachBody.putInt(1001);
    detachBody.put((byte) 1);
    P12CombatReports.handle(
        attacker, new Packet(P12CombatReports.OP_DETACH_ALL, detachBody.array()), scheduler, null);
    check(scheduler.activeBuffs(1001, nowMs).isEmpty(),
        "Baseline Vuln 1: unguarded OP_DETACH_ALL strips debuff and global buff while dead");
    check(!emitted.isEmpty(), "Baseline Vuln 1: unguarded detach emits 0x7E42 broadcast");

    // Baseline Vuln 2: OP_PROJ_BOUND unbounded heap growth
    for (int p = 0; p < 20; p++) {
      byte[] projBody = encodeProjBoundPacket(p * 256 + 1, 256);
      P12CombatReports.handle(
          attacker, new Packet(P12CombatReports.OP_PROJ_BOUND, projBody), scheduler, null);
    }
    check(state.activeProjectiles.size() == 5120,
        "Baseline Vuln 2: unguarded OP_PROJ_BOUND grew to " + state.activeProjectiles.size());

    // Baseline Vuln 3: OP_ADD_FLOOR ignores MAX_ACTIVE_FLOORS_PER_PLAYER=8 (allows 64)
    for (int i = 1; i <= 16; i++) {
      byte[] addFloorBody = encodeAddFloorPacket(1001, i, "SPAM_FLOOR_" + i, 50000.0F, 0.0F, 0.0F, 600.0F);
      P12CombatReports.handle(
          attacker, new Packet(P12CombatReports.OP_ADD_FLOOR, addFloorBody), scheduler, null);
    }
    check(scheduler.activeFloors(nowMs).size() > P12CombatReports.MAX_ACTIVE_FLOORS_PER_PLAYER,
        "Baseline Vuln 3: unguarded OP_ADD_FLOOR exceeded quota 8, got "
            + scheduler.activeFloors(nowMs).size());

    P12CombatReports.clearState(attacker);
    System.out.println("[L058][PASS] Baseline 3 vulnerabilities reproduced on c76e293b7");
  }

  private static void testDetachAuthorityScopeAndRateLimit() {
    L058_P12CombatUplinkGuard.resetForTests();
    long nowMs = System.currentTimeMillis();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    SessionManager sm = new SessionManager();

    Session player = createGameSession("l058-p1", 2001, "dungeon-run-1", 10.0F, 0.0F, 10.0F);
    Session roomPeer = createGameSession("l058-p2", 2002, "dungeon-run-1", 15.0F, 0.0F, 12.0F);
    Session otherRoom = createGameSession("l058-p3", 2003, "dungeon-run-2", 10.0F, 0.0F, 10.0F);
    sm.add(player);
    sm.add(roomPeer);
    sm.add(otherRoom);

    ActorReportState state = P12CombatReports.stateOf(player);
    BuffSpec debuff = new BuffSpec(
        "BOSS_POISON", "DEBUFF", 1, 3, 20_000L, 1_000L, 100.0, 0.0, Map.of(), true, false);
    BuffSpec globalBuff = new BuffSpec(
        "RAID_GLOBAL_MARK", "SERVER_MARK", 1, 1, 60_000L, 0L, 0.0, 0.0, Map.of(), false, true);
    BuffSpec lockedBuff = new BuffSpec(
        "ARENA_LOCK", "SERVER_INTERNAL", 1, 1, 60_000L, 0L, 0.0, 0.0, Map.of("spd", 10.0), false, false);
    BuffSpec selfBuff = new BuffSpec(
        "BERSERK_TOGGLE", "BUFF_SELF_TOGGLE", 1, 1, 30_000L, 0L, 0.0, 0.0, Map.of("atk", 50.0), false, false);

    L058_P12CombatUplinkGuard.registerBuffSpec(debuff);
    L058_P12CombatUplinkGuard.registerBuffSpec(globalBuff);
    L058_P12CombatUplinkGuard.registerBuffSpec(lockedBuff, false);
    L058_P12CombatUplinkGuard.registerBuffSpec(selfBuff, true);

    BuffSnapshot debuffSnap = scheduler.applyBuff(2001, 9001, debuff, nowMs);
    BuffSnapshot globalSnap = scheduler.applyBuff(2001, 9001, globalBuff, nowMs);
    BuffSnapshot lockedSnap = scheduler.applyBuff(2001, 9001, lockedBuff, nowMs);
    scheduler.applyBuff(2001, 2001, selfBuff, nowMs);

    // 1. Dead state rejects all detach operations
    state.dead = true;
    DetachGuardResult deadAll = L058_P12CombatUplinkGuard.guardedDetachAll(
        player, state, scheduler, 2001, true, nowMs);
    check(!deadAll.allowed() && deadAll.reason() == RejectReason.ACTOR_DEAD,
        "Dead OP_DETACH_ALL must be rejected with ACTOR_DEAD");
    check(deadAll.broadcastScope() == BroadcastScope.NONE, "Rejected detach must not broadcast");
    state.dead = false;

    // 2. Ownership mismatch rejected
    DetachGuardResult wrongOwner = L058_P12CombatUplinkGuard.guardedDetachAll(
        player, state, scheduler, 2002, false, nowMs);
    check(!wrongOwner.allowed() && wrongOwner.reason() == RejectReason.OWNERSHIP_MISMATCH,
        "Cross-actor OP_DETACH_ALL must be rejected");

    // 3. Individual debuff, global, non-cancelable attempts rejected via BY_ID, BY_SERIAL, BY_CAT
    DetachGuardResult byIdDebuff = L058_P12CombatUplinkGuard.guardedDetachById(
        player, state, scheduler, 2001, "BOSS_POISON", 1, nowMs);
    check(!byIdDebuff.allowed() && byIdDebuff.reason() == RejectReason.DEBUFF_PROTECTED,
        "OP_DETACH_BY_ID on debuff must be blocked");

    DetachGuardResult bySerialGlobal = L058_P12CombatUplinkGuard.guardedDetachBySerial(
        player, state, scheduler, 2001, globalSnap.buffSerial(), nowMs);
    check(!bySerialGlobal.allowed() && bySerialGlobal.reason() == RejectReason.GLOBAL_BUFF_PROTECTED,
        "OP_DETACH on global=true must be blocked");

    DetachGuardResult bySerialLocked = L058_P12CombatUplinkGuard.guardedDetachBySerial(
        player, state, scheduler, 2001, lockedSnap.buffSerial(), nowMs);
    check(!bySerialLocked.allowed() && bySerialLocked.reason() == RejectReason.NON_CANCELABLE_BUFF,
        "OP_DETACH on non-cancelable buff must be blocked");

    DetachGuardResult byCatDebuff = L058_P12CombatUplinkGuard.guardedDetachByCategory(
        player, state, scheduler, 2001, "DEBUFF", nowMs);
    check(!byCatDebuff.allowed() && byCatDebuff.reason() == RejectReason.DEBUFF_PROTECTED,
        "OP_DETACH_BY_CAT on DEBUFF must be blocked");

    // 4. OP_DETACH_ALL(detachGlobal=true) strips ONLY selfBuff, preserves debuff/global/locked
    DetachGuardResult mixedAll = L058_P12CombatUplinkGuard.guardedDetachAll(
        player, state, scheduler, 2001, true, nowMs);
    check(mixedAll.allowed() && mixedAll.removedCount() == 1 && mixedAll.blockedCount() == 3,
        "OP_DETACH_ALL must remove 1 legal buff and block 3 protected buffs");
    check(mixedAll.broadcastScope() == BroadcastScope.ROOM_AOI,
        "Legal detach must return ROOM_AOI broadcast scope");
    check(scheduler.activeBuffs(2001, nowMs).size() == 3,
        "All 3 protected buffs must remain active in scheduler");

    // 5. Repeat OP_DETACH_ALL(detachGlobal=true) with only protected buffs left -> rejected
    DetachGuardResult onlyProtected = L058_P12CombatUplinkGuard.guardedDetachAll(
        player, state, scheduler, 2001, true, nowMs);
    check(!onlyProtected.allowed() && onlyProtected.removedCount() == 0,
        "OP_DETACH_ALL with only protected buffs must be rejected");
    check(scheduler.activeBuffs(2001, nowMs).size() == 3,
        "Protected buffs must still remain after repeat OP_DETACH_ALL");

    // 6. Broadcast scope strictly restricted to room peers, never other Stage.GAME rooms
    List<Session> recipients = L058_P12CombatUplinkGuard.resolveRoomBroadcastTargets(player, sm);
    check(recipients.size() == 2 && recipients.contains(player) && recipients.contains(roomPeer)
        && !recipients.contains(otherRoom),
        "Broadcast scope must include only same-room sessions and exclude other Stage.GAME rooms");

    // 7. Rate limit blocks flood within 1s window
    long rateNow = nowMs + 2_000L;
    int rateLimitedCount = 0;
    for (int i = 0; i < L058_P12CombatUplinkGuard.MAX_DETACH_OPS_PER_WINDOW + 5; i++) {
      DetachGuardResult r = L058_P12CombatUplinkGuard.guardedDetachBySerial(
          player, state, scheduler, 2001, debuffSnap.buffSerial(), rateNow);
      if (r.reason() == RejectReason.RATE_LIMITED) {
        rateLimitedCount++;
      }
    }
    check(rateLimitedCount == 5,
        "Detach rate limit should block 5 excess requests, got " + rateLimitedCount);

    L058_P12CombatUplinkGuard.clearSession(player);
    P12CombatReports.clearState(player);
    System.out.println("[L058][PASS] OP_DETACH_* authority, room scope & rate limit verified");
  }

  private static void testProjectileBoundedLruAndTtl() {
    L058_P12CombatUplinkGuard.resetForTests();
    Session attacker = createGameSession("l058-proj-1", 3001, "run-P", 0.0F, 0.0F, 0.0F);
    ActorReportState state = P12CombatReports.stateOf(attacker);
    String key = attacker.id();
    long nowMs = System.currentTimeMillis();

    // 1. Reject illegal serials (<= 0)
    ProjectileTrackResult invalidRes = L058_P12CombatUplinkGuard.trackProjectileBatch(
        key, new int[] {0, -1, Integer.MIN_VALUE, 42}, true, nowMs,
        L058_P12CombatUplinkGuard.MAX_ACTIVE_PROJECTILES_PER_SESSION,
        L058_P12CombatUplinkGuard.DEFAULT_PROJECTILE_TTL_MS);
    check(invalidRes.acceptedCount() == 1 && invalidRes.rejectedCount() == 3
        && invalidRes.activeCount() == 1,
        "Illegal projectile serials <= 0 must be rejected");

    // 2. 10,000 malicious OP_PROJ_BOUND packets (256 serials each = 2,560,000 attempted inserts)
    int nextSerial = 100;
    long t = nowMs;
    for (int pkt = 0; pkt < 10_000; pkt++) {
      // Advance 5ms per packet to exercise both rate window and continuous LRU/TTL eviction
      t += 5L;
      byte[] body = encodeProjBoundPacket(nextSerial, 256);
      nextSerial += 256;
      ProjectileTrackResult res =
          L058_P12CombatUplinkGuard.trackProjectileSerials(key, body, state, true, t);
      check(res.activeCount() <= L058_P12CombatUplinkGuard.MAX_ACTIVE_PROJECTILES_PER_SESSION,
          "Tracked projectile count must never exceed 256, got " + res.activeCount());
      check(state.activeProjectiles.size()
          <= L058_P12CombatUplinkGuard.MAX_ACTIVE_PROJECTILES_PER_SESSION,
          "ActorReportState.activeProjectiles must never exceed 256");
    }
    int countAfterFlood = L058_P12CombatUplinkGuard.activeProjectileCount(
        key, t, L058_P12CombatUplinkGuard.DEFAULT_PROJECTILE_TTL_MS);
    check(countAfterFlood <= 256 && countAfterFlood > 0,
        "After 10,000 OP_PROJ_BOUND packets, active count must be bounded in (0, 256], got "
            + countAfterFlood);

    // 3. TTL expiration lazily cleans all stale entries after 30s
    long afterTtl = t + L058_P12CombatUplinkGuard.DEFAULT_PROJECTILE_TTL_MS + 1L;
    int countAfterTtl = L058_P12CombatUplinkGuard.activeProjectileCount(
        key, afterTtl, L058_P12CombatUplinkGuard.DEFAULT_PROJECTILE_TTL_MS);
    check(countAfterTtl == 0, "All stale projectiles must expire after TTL, got " + countAfterTtl);

    // 4. clearSession removes session tracker cleanly
    L058_P12CombatUplinkGuard.trackProjectileBatch(
        key, new int[] {777, 778}, true, afterTtl, 256, 30_000L);
    check(L058_P12CombatUplinkGuard.activeProjectileCount(key, afterTtl, 30_000L) == 2,
        "Expected 2 active projectiles before clearSession");
    L058_P12CombatUplinkGuard.clearSession(key);
    check(L058_P12CombatUplinkGuard.activeProjectileCount(key, afterTtl, 30_000L) == 0,
        "clearSession must release session projectile tracker");

    P12CombatReports.clearState(attacker);
    System.out.println("[L058][PASS] OP_PROJ_BOUND 10,000-packet flood bounded <=256 & TTL verified");
  }

  private static void testFloorQuotaSpatialInfoIdAndIsolation() {
    L058_P12CombatUplinkGuard.resetForTests();
    long nowMs = System.currentTimeMillis();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);

    Session victim = createGameSession("l058-v", 4001, "run-F", 100.0F, 0.0F, 100.0F);
    Session attacker = createGameSession("l058-a", 4002, "run-F", 100.0F, 0.0F, 100.0F);
    ActorReportState victimState = P12CombatReports.stateOf(victim);
    ActorReportState attackerState = P12CombatReports.stateOf(attacker);
    float[] validPos = new float[] {120.0F, 5.0F, 110.0F};
    float[] validDir = new float[] {0.0F, 0.0F, 1.0F};

    // Victim places 8 legal floors
    for (int i = 1; i <= 8; i++) {
      FloorGuardResult r = L058_P12CombatUplinkGuard.guardedAddFloor(
          victim, victimState, scheduler, 4001, i, "SKILL_FIRE_ZONE_" + i,
          validPos, validDir, 30.0F, nowMs);
      check(r.allowed() && r.ownerFloorCount() == i, "Victim floor " + i + " must succeed");
    }

    // Attacker places 8 legal floors -> 9th must be rejected (quota = 8)
    for (int i = 1; i <= 8; i++) {
      FloorGuardResult r = L058_P12CombatUplinkGuard.guardedAddFloor(
          attacker, attackerState, scheduler, 4002, i, "ATK_FLOOR_" + i,
          validPos, validDir, 30.0F, nowMs);
      check(r.allowed(), "Attacker floor " + i + " within quota 8 should be accepted");
    }
    FloorGuardResult ninth = L058_P12CombatUplinkGuard.guardedAddFloor(
        attacker, attackerState, scheduler, 4002, 9, "ATK_FLOOR_9",
        validPos, validDir, 30.0F, nowMs);
    check(!ninth.allowed() && ninth.reason() == RejectReason.FLOOR_QUOTA_EXCEEDED,
        "9th floor for same player must be rejected with FLOOR_QUOTA_EXCEEDED");

    // Victim's 8 floors must remain completely intact (zero cross-player eviction)
    long victimFloors = scheduler.activeFloors(nowMs).stream()
        .filter(f -> f.ownerSerial() == 4001).count();
    check(victimFloors == 8L, "Victim's 8 floors must not be evicted, got " + victimFloors);

    // Dead state, out-of-range, NaN/Infinity, bad duration, bad infoId all rejected
    attackerState.dead = true;
    FloorGuardResult deadFloor = L058_P12CombatUplinkGuard.guardedAddFloor(
        attacker, attackerState, scheduler, 4002, 1, "ATK_FLOOR_1",
        validPos, validDir, 10.0F, nowMs);
    check(!deadFloor.allowed() && deadFloor.reason() == RejectReason.ACTOR_DEAD,
        "Dead player floor add must be rejected");
    FloorGuardResult deadChange = L058_P12CombatUplinkGuard.guardedChangeFloor(
        attacker, attackerState, scheduler, 4002, 1, validPos, validDir, nowMs);
    check(!deadChange.allowed() && deadChange.reason() == RejectReason.ACTOR_DEAD,
        "Dead player floor change must be rejected");
    attackerState.dead = false;

    FloorGuardResult outOfRange = L058_P12CombatUplinkGuard.guardedChangeFloor(
        attacker, attackerState, scheduler, 4002, 1,
        new float[] {2000.0F, 0.0F, 100.0F}, validDir, nowMs);
    check(!outOfRange.allowed() && outOfRange.reason() == RejectReason.FLOOR_OUT_OF_RANGE,
        "Out-of-range OP_CHANGE_FLOOR must be rejected");

    FloorGuardResult nanCoord = L058_P12CombatUplinkGuard.guardedAddFloor(
        attacker, attackerState, scheduler, 4002, 1, "ATK_FLOOR_1",
        new float[] {Float.NaN, 0.0F, 100.0F}, validDir, 10.0F, nowMs);
    check(!nanCoord.allowed() && nanCoord.reason() == RejectReason.INVALID_FLOOR_COORDS,
        "NaN floor coords must be rejected");

    FloorGuardResult infCoord = L058_P12CombatUplinkGuard.guardedAddFloor(
        attacker, attackerState, scheduler, 4002, 1, "ATK_FLOOR_1",
        new float[] {100.0F, Float.POSITIVE_INFINITY, 100.0F}, validDir, 10.0F, nowMs);
    check(!infCoord.allowed() && infCoord.reason() == RejectReason.INVALID_FLOOR_COORDS,
        "Infinity floor coords must be rejected");

    FloorGuardResult longId = L058_P12CombatUplinkGuard.guardedAddFloor(
        attacker, attackerState, scheduler, 4002, 1, "A".repeat(129),
        validPos, validDir, 10.0F, nowMs);
    check(!longId.allowed() && longId.reason() == RejectReason.INVALID_FLOOR_INFO_ID,
        "129-char infoId must be rejected");

    FloorGuardResult ctrlId = L058_P12CombatUplinkGuard.guardedAddFloor(
        attacker, attackerState, scheduler, 4002, 1, "FLOOR\0INJECT",
        validPos, validDir, 10.0F, nowMs);
    check(!ctrlId.allowed() && ctrlId.reason() == RejectReason.INVALID_FLOOR_INFO_ID,
        "Control-char infoId must be rejected");

    FloorGuardResult badDur = L058_P12CombatUplinkGuard.guardedAddFloor(
        attacker, attackerState, scheduler, 4002, 1, "ATK_FLOOR_1",
        validPos, validDir, 601.0F, nowMs);
    check(!badDur.allowed() && badDur.reason() == RejectReason.INVALID_FLOOR_DURATION,
        "Duration > 600s must be rejected");

    // Global 4096 cap protection: filling 4096 floors across dummy owners must not evict victim
    BuffTickScheduler fullSched = new BuffTickScheduler(null, null);
    L058_P12CombatUplinkGuard.guardedAddFloor(
        victim, victimState, fullSched, 4001, 1, "VICTIM_PROTECTED",
        validPos, validDir, 60.0F, nowMs);
    for (int owner = 10_000; owner < 10_512; owner++) {
      for (int s = 1; s <= 8; s++) {
        if (fullSched.activeFloors(nowMs).size() >= L058_P12CombatUplinkGuard.GLOBAL_FLOOR_HARD_CAP) {
          break;
        }
        fullSched.tryAddFloor(new FloorEffect(
            owner, s, "FILL_" + owner + "_" + s, 0, 0, 0, 0, 0, 1, nowMs + 60_000L, true));
      }
    }
    FloorGuardResult atCap = L058_P12CombatUplinkGuard.guardedAddFloor(
        attacker, attackerState, fullSched, 4002, 1, "ATK_CAP_PROBE",
        validPos, validDir, 60.0F, nowMs);
    check(!atCap.allowed() && atCap.reason() == RejectReason.GLOBAL_FLOOR_CAP_REACHED,
        "At global cap 4096, guard must reject without cross-player eviction");
    boolean victimStillPresent = fullSched.activeFloors(nowMs).stream()
        .anyMatch(f -> f.ownerSerial() == 4001 && f.floorSerial() == 1);
    check(victimStillPresent, "Victim's floor must remain intact at global cap 4096");

    P12CombatReports.clearState(victim);
    P12CombatReports.clearState(attacker);
    System.out.println("[L058][PASS] OP_ADD_FLOOR/OP_CHANGE_FLOOR quota, bounds & isolation verified");
  }

  private static void testBoundaryFuzzAndConcurrency() throws Exception {
    L058_P12CombatUplinkGuard.resetForTests();
    Random rng = new Random(2026058L);
    long nowMs = System.currentTimeMillis();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    Session fuzzSession = createGameSession("l058-fuzz", 5001, "run-Z", 0.0F, 0.0F, 0.0F);
    ActorReportState state = P12CombatReports.stateOf(fuzzSession);

    float[] nastyFloats = new float[] {
        Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -1e9F, 1e9F, 0.0F, 900.0F};
    String[] nastyIds = new String[] {
        null, "", "   ", "X".repeat(200), "BAD\0ID", "BAD\nID", "BAD ID", "VALID_FLOOR_1"};

    for (int i = 0; i < 300; i++) {
      state.dead = rng.nextBoolean();
      float[] pos = new float[] {
          nastyFloats[rng.nextInt(nastyFloats.length)],
          nastyFloats[rng.nextInt(nastyFloats.length)],
          nastyFloats[rng.nextInt(nastyFloats.length)]};
      float[] dir = new float[] {0.0F, 0.0F, 1.0F};
      String id = nastyIds[rng.nextInt(nastyIds.length)];
      float dur = nastyFloats[rng.nextInt(nastyFloats.length)];
      FloorGuardResult r = L058_P12CombatUplinkGuard.guardedAddFloor(
          fuzzSession, state, scheduler, 5001, i + 1, id, pos, dir, dur, nowMs + i);
      if (state.dead || !L058_P12CombatUplinkGuard.isValidFloorInfoId(id)) {
        check(!r.allowed(), "Fuzz iteration " + i + " must reject invalid floor input");
      }
      int[] batch = new int[] {rng.nextInt(200) - 100, rng.nextInt(200) - 100, i + 1};
      ProjectileTrackResult pr = L058_P12CombatUplinkGuard.trackProjectileBatch(
          fuzzSession.id(), batch, true, nowMs + i * 20L, 256, 30_000L);
      check(pr.activeCount() <= 256, "Fuzz projectile count must remain <= 256");
    }

    // Multi-threaded concurrency safety check
    ExecutorService pool = Executors.newFixedThreadPool(4);
    CountDownLatch done = new CountDownLatch(4);
    AtomicInteger errors = new AtomicInteger();
    for (int t = 0; t < 4; t++) {
      final int tid = t;
      pool.submit(() -> {
        try {
          String sk = "l058-conc-" + tid;
          for (int k = 0; k < 250; k++) {
            int[] arr = new int[] {k * 4 + 1, k * 4 + 2, -k};
            ProjectileTrackResult r = L058_P12CombatUplinkGuard.trackProjectileBatch(
                sk, arr, true, nowMs + k * 25L, 64, 5_000L);
            if (r.activeCount() > 64) {
              errors.incrementAndGet();
            }
          }
          L058_P12CombatUplinkGuard.clearSession(sk);
        } catch (Throwable ex) {
          errors.incrementAndGet();
        } finally {
          done.countDown();
        }
      });
    }
    check(done.await(10, TimeUnit.SECONDS), "Concurrency tasks must finish in time");
    pool.shutdownNow();
    check(errors.get() == 0, "Concurrency stress must have 0 errors, got " + errors.get());

    L058_P12CombatUplinkGuard.clearSession(fuzzSession);
    P12CombatReports.clearState(fuzzSession);
    System.out.println("[L058][PASS] Deterministic boundary fuzz (300 rounds) & 4-thread concurrency verified");
  }

  private static void testLegitimateCombatNegativeControls() {
    L058_P12CombatUplinkGuard.resetForTests();
    long nowMs = System.currentTimeMillis();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    Session legit = createGameSession("l058-legit", 6001, "run-L", 50.0F, 10.0F, 50.0F);
    legit.combatPlayerHp(5000.0);
    ActorReportState state = P12CombatReports.stateOf(legit);
    state.dead = false;

    // 1. Legitimate self-buff cancel via BY_ID, BY_SERIAL, BY_CAT, ALL
    BuffSpec aura1 = new BuffSpec("AURA_HASTE", "AURA_TOGGLE", 1, 1, 60_000L, 0, 0, 0, Map.of(), false, false);
    BuffSpec aura2 = new BuffSpec("AURA_FOCUS", "BUFF_SELF_TOGGLE", 1, 1, 60_000L, 0, 0, 0, Map.of(), false, false);
    L058_P12CombatUplinkGuard.registerBuffSpec(aura1, true);
    L058_P12CombatUplinkGuard.registerBuffSpec(aura2, true);

    BuffSnapshot s1 = scheduler.applyBuff(6001, 6001, aura1, nowMs);
    scheduler.applyBuff(6001, 6001, aura2, nowMs);

    DetachGuardResult r1 = L058_P12CombatUplinkGuard.guardedDetachBySerial(
        legit, state, scheduler, 6001, s1.buffSerial(), nowMs);
    check(r1.allowed() && r1.removedCount() == 1 && r1.broadcastScope() == BroadcastScope.ROOM_AOI,
        "Legit OP_DETACH on self-buff must be allowed");

    DetachGuardResult r2 = L058_P12CombatUplinkGuard.guardedDetachById(
        legit, state, scheduler, 6001, "AURA_FOCUS", 1, nowMs);
    check(r2.allowed() && r2.removedCount() == 1, "Legit OP_DETACH_BY_ID must be allowed");

    // 2. Legitimate projectiles add & destroy
    ProjectileTrackResult pAdd = L058_P12CombatUplinkGuard.trackProjectileBatch(
        legit.id(), new int[] {101, 102, 103}, true, nowMs, 256, 30_000L);
    check(pAdd.acceptedCount() == 3 && pAdd.activeCount() == 3, "Legit projectiles must be tracked");
    ProjectileTrackResult pDel = L058_P12CombatUplinkGuard.trackProjectileBatch(
        legit.id(), new int[] {102}, false, nowMs + 100L, 256, 30_000L);
    check(pDel.activeCount() == 2, "Legit projectile destroy must decrement active count");

    // 3. Legitimate 8 floors add & OP_CHANGE_FLOOR update
    float[] dir = new float[] {0.0F, 0.0F, 1.0F};
    for (int i = 1; i <= 8; i++) {
      FloorGuardResult add = L058_P12CombatUplinkGuard.guardedAddFloor(
          legit, state, scheduler, 6001, i, "ICE_FIELD_" + i,
          new float[] {50.0F + i * 10.0F, 10.0F, 50.0F}, dir, 15.0F, nowMs);
      check(add.allowed(), "Legit floor " + i + " must be allowed");
    }
    FloorGuardResult move = L058_P12CombatUplinkGuard.guardedChangeFloor(
        legit, state, scheduler, 6001, 1, new float[] {75.0F, 12.0F, 60.0F}, dir, nowMs + 500L);
    check(move.allowed() && move.ownerFloorCount() == 8, "Legit OP_CHANGE_FLOOR must be allowed");

    AuditMetrics metrics = L058_P12CombatUplinkGuard.metricsSnapshot();
    check(metrics.detachRejected() == 0 && metrics.floorRejected() == 0
        && metrics.projSerialRejected() == 0,
        "Legitimate combat negative control must record 0 rejections");

    L058_P12CombatUplinkGuard.clearSession(legit);
    P12CombatReports.clearState(legit);
    System.out.println("[L058][PASS] Legitimate combat negative controls 100% allowed");
  }

  private static Session createGameSession(
      String id, int playerSerial, String dungeonRunId, float x, float y, float z) {
    Session s = new Session(id, null, Stage.GAME);
    s.playerSerial(playerSerial);
    s.dungeonRunId(dungeonRunId);
    s.scenePosition(new float[] {x, y, z});
    s.combatPlayerHp(10_000.0);
    return s;
  }

  private static byte[] encodeProjBoundPacket(int startSerial, int count) {
    ByteBuffer buf = ByteBuffer.allocate(8 + count * 4).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(1); // tag + type header
    buf.putInt(count);
    for (int i = 0; i < count; i++) {
      buf.putInt(startSerial + i);
    }
    return buf.array();
  }

  private static byte[] encodeAddFloorPacket(
      int creator, int serial, String infoId, float x, float y, float z, float durSec) {
    byte[] utf16 = infoId.getBytes(StandardCharsets.UTF_16LE);
    int units = utf16.length / 2;
    ByteBuffer buf = ByteBuffer.allocate(18 + utf16.length + 77).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(0);
    buf.putInt(creator);
    buf.putInt(serial);
    buf.putInt(0);
    buf.putShort((short) units);
    buf.put(utf16);
    buf.putInt(0);
    buf.putInt(0);
    buf.putInt(0); // floorPointCount = 0
    buf.put(new byte[24]);
    buf.putFloat(x);
    buf.putFloat(y);
    buf.putFloat(z);
    buf.putFloat(0.0F);
    buf.putFloat(0.0F);
    buf.putFloat(1.0F);
    buf.put(new byte[13]);
    buf.putFloat(durSec);
    return buf.array();
  }

  private static void check(boolean condition, String message) {
    ASSERTIONS.incrementAndGet();
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }
}
