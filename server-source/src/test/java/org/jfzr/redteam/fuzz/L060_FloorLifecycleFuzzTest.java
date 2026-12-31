package org.jfzr.redteam.fuzz;

import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L060_FloorLifecycleGuard;
import org.jfzr.redteam.guards.L060_FloorLifecycleGuard.Decision;
import org.jfzr.redteam.guards.L060_FloorLifecycleGuard.FloorValidationResult;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/**
 * Live-fire regression and fuzz suite for L060 floor lifecycle and wide-string amplification guard.
 */
public final class L060_FloorLifecycleFuzzTest {
  private static final int RECONNECT_ROUNDS = 64;
  private static final int FLOORS_PER_ROUND = 64;
  private static final long MAX_DURATION_MS = 600_000L;

  private L060_FloorLifecycleFuzzTest() {}

  public static void main(String[] args) {
    testC2OrphanFloorDosBlocked();
    testC3WideStringAmplificationBlocked();
    testConcurrentMultiSessionAccountQuota();
    testNegativeControlsPreserved();
    testP12HandleWireEndToEndFloorGuard();
    System.out.println("[L060] ALL 5 ASSERTION SUITES PASSED");
  }

  private static void testC2OrphanFloorDosBlocked() {
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    SessionManager sessionManager = new SessionManager();
    long nowMs = System.currentTimeMillis();
    long endMs = nowMs + MAX_DURATION_MS;

    for (int round = 0; round < RECONNECT_ROUNDS; round++) {
      Session attacker = createCombatSession("l060-c2-r" + round, 60001L, 6001, sessionManager);
      int ownerSerial = attacker.playerSerial();
      for (int i = 0; i < FLOORS_PER_ROUND; i++) {
        BuffTickScheduler.FloorEffect floor =
            newFloor(ownerSerial, i + 1, "C2_ORPHAN_FLOOR_" + round + "_" + i, endMs);
        FloorValidationResult res =
            L060_FloorLifecycleGuard.validateAndRegisterFloor(attacker, scheduler, floor, nowMs);
        check(res.decision() == Decision.ACCEPTED,
            "C2 round " + round + " floor " + i + " expected ACCEPTED, got " + res.decision());
      }
      int cleanedFirst = L060_FloorLifecycleGuard.onSessionDetach(attacker, scheduler);
      int cleanedSecond = L060_FloorLifecycleGuard.onSessionDetach(attacker, scheduler);
      check(cleanedFirst == 1, "C2 first detach should return 1, got " + cleanedFirst);
      check(cleanedSecond == 0, "C2 second detach should be idempotent (0), got " + cleanedSecond);
    }

    int retainedOrphans = scheduler.activeFloors(nowMs).size();
    check(retainedOrphans == 0,
        "C2 expected 0 orphan floors after 64 reconnect rounds, got " + retainedOrphans);

    Session legitPlayer = createCombatSession("l060-c2-legit-65", 60065L, 6065, sessionManager);
    BuffTickScheduler.FloorEffect legitFloor =
        newFloor(legitPlayer.playerSerial(), 1, "LEGIT_SKILL_FLOOR", endMs);
    FloorValidationResult legitRes =
        L060_FloorLifecycleGuard.validateAndRegisterFloor(legitPlayer, scheduler, legitFloor, nowMs);
    check(legitRes.decision() == Decision.ACCEPTED,
        "C2 65th legit player expected ACCEPTED, got " + legitRes.decision());
    check(scheduler.activeFloors(nowMs).size() == 1,
        "C2 expected 1 active floor for 65th legit player");
    check("LEGIT_SKILL_FLOOR".equals(scheduler.activeFloors(nowMs).get(0).floorId()),
        "C2 stored floorId mismatch");

    L060_FloorLifecycleGuard.onSessionDetach(legitPlayer, scheduler);
    System.out.println(
        "[L060][PASS] C2 orphan floor DoS blocked: rounds=64, retained="
            + retainedOrphans
            + ", 65th_victim=ACCEPTED");
  }

  private static void testC3WideStringAmplificationBlocked() {
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    SessionManager sessionManager = new SessionManager();
    long nowMs = System.currentTimeMillis();
    long endMs = nowMs + MAX_DURATION_MS;
    Session attacker = createCombatSession("l060-c3", 60002L, 6002, sessionManager);
    int ownerSerial = attacker.playerSerial();

    String wide30k = "A".repeat(30_000);
    check(!L060_FloorLifecycleGuard.isValidFloorId(wide30k),
        "C3 30,000-char floorId must fail isValidFloorId");
    FloorValidationResult res30k =
        L060_FloorLifecycleGuard.validateAndRegisterFloor(
            attacker, scheduler, newFloor(ownerSerial, 1, wide30k, endMs), nowMs);
    check(res30k.decision() == Decision.REJECTED_FLOOR_ID_TOO_LONG,
        "C3 30,000-char infoId expected REJECTED_FLOOR_ID_TOO_LONG, got " + res30k.decision());
    check(scheduler.activeFloors(nowMs).isEmpty(),
        "C3 activeFloors must remain empty after 30,000-char rejection");

    String boundary129 = "B".repeat(129);
    FloorValidationResult res129 =
        L060_FloorLifecycleGuard.validateAndRegisterFloor(
            attacker, scheduler, newFloor(ownerSerial, 2, boundary129, endMs), nowMs);
    check(res129.decision() == Decision.REJECTED_FLOOR_ID_TOO_LONG,
        "C3 129-char infoId expected REJECTED_FLOOR_ID_TOO_LONG, got " + res129.decision());
    check(scheduler.activeFloors(nowMs).isEmpty(),
        "C3 activeFloors must remain empty after 129-char rejection");

    String controlId = "LEGIT\0FLOOR";
    check(!L060_FloorLifecycleGuard.isValidFloorId(controlId),
        "C3 control char floorId must fail isValidFloorId");
    FloorValidationResult resCtrl =
        L060_FloorLifecycleGuard.validateAndRegisterFloor(
            attacker, scheduler, newFloor(ownerSerial, 3, controlId, endMs), nowMs);
    check(resCtrl.decision() == Decision.REJECTED_INVALID_PAYLOAD,
        "C3 control-char infoId expected REJECTED_INVALID_PAYLOAD, got " + resCtrl.decision());

    String boundary128 = "C".repeat(128);
    check(L060_FloorLifecycleGuard.isValidFloorId(boundary128),
        "C3 128-char floorId must pass isValidFloorId");
    FloorValidationResult res128 =
        L060_FloorLifecycleGuard.validateAndRegisterFloor(
            attacker, scheduler, newFloor(ownerSerial, 4, boundary128, endMs), nowMs);
    check(res128.decision() == Decision.ACCEPTED,
        "C3 128-char infoId expected ACCEPTED, got " + res128.decision());
    check(scheduler.activeFloors(nowMs).size() == 1,
        "C3 128-char valid floor must be registered");

    L060_FloorLifecycleGuard.onSessionDetach(attacker, scheduler);
    System.out.println(
        "[L060][PASS] C3 wide-string blocked: 30000_chars=REJECTED_FLOOR_ID_TOO_LONG, "
            + "129_chars=REJECTED_FLOOR_ID_TOO_LONG, 128_chars=ACCEPTED");
  }

  private static void testConcurrentMultiSessionAccountQuota() {
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    SessionManager sessionManager = new SessionManager();
    long nowMs = System.currentTimeMillis();
    long endMs = nowMs + MAX_DURATION_MS;

    Session conn1 = createCombatSession("l060-multi-1", 70001L, 7001, sessionManager);
    Session conn2 = createCombatSession("l060-multi-2", 70001L, 7002, sessionManager);
    check(conn1.playerSerial() != conn2.playerSerial(), "Multi-session serials must differ");

    for (int i = 0; i < 40; i++) {
      FloorValidationResult r =
          L060_FloorLifecycleGuard.validateAndRegisterFloor(
              conn1, scheduler, newFloor(conn1.playerSerial(), i + 1, "S1_FLOOR_" + i, endMs), nowMs);
      check(r.decision() == Decision.ACCEPTED, "Conn1 floor " + i + " expected ACCEPTED");
    }
    for (int i = 0; i < 24; i++) {
      FloorValidationResult r =
          L060_FloorLifecycleGuard.validateAndRegisterFloor(
              conn2, scheduler, newFloor(conn2.playerSerial(), i + 1, "S2_FLOOR_" + i, endMs), nowMs);
      check(r.decision() == Decision.ACCEPTED, "Conn2 floor " + i + " expected ACCEPTED");
    }

    FloorValidationResult overflow =
        L060_FloorLifecycleGuard.validateAndRegisterFloor(
            conn2, scheduler, newFloor(conn2.playerSerial(), 99, "OVERFLOW_FLOOR", endMs), nowMs);
    check(overflow.decision() == Decision.REJECTED_ACCOUNT_QUOTA,
        "65th same-account floor expected REJECTED_ACCOUNT_QUOTA, got " + overflow.decision());
    check(overflow.currentAccountFloors() == L060_FloorLifecycleGuard.MAX_FLOORS_PER_ACCOUNT,
        "Expected currentAccountFloors=64, got " + overflow.currentAccountFloors());

    L060_FloorLifecycleGuard.onSessionDetach(conn1, scheduler);
    FloorValidationResult afterDetach =
        L060_FloorLifecycleGuard.validateAndRegisterFloor(
            conn2, scheduler, newFloor(conn2.playerSerial(), 100, "RECOVERED_FLOOR", endMs), nowMs);
    check(afterDetach.decision() == Decision.ACCEPTED,
        "After detaching conn1, conn2 floor should be ACCEPTED, got " + afterDetach.decision());

    L060_FloorLifecycleGuard.onSessionDetach(conn2, scheduler);
    System.out.println(
        "[L060][PASS] Multi-session same-account quota enforced: 65th=REJECTED_ACCOUNT_QUOTA, "
            + "post_detach=ACCEPTED");
  }

  private static void testNegativeControlsPreserved() {
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    SessionManager sessionManager = new SessionManager();
    long nowMs = System.currentTimeMillis();
    long endMs = nowMs + MAX_DURATION_MS;

    Session villageSession = createCombatSession("l060-village", 80001L, 8001, sessionManager);
    villageSession.villageEntry(true);
    FloorValidationResult nonCombatRes =
        L060_FloorLifecycleGuard.validateAndRegisterFloor(
            villageSession,
            scheduler,
            newFloor(villageSession.playerSerial(), 1, "VILLAGE_FLOOR", endMs),
            nowMs);
    check(nonCombatRes.decision() == Decision.REJECTED_NON_COMBAT,
        "Village session expected REJECTED_NON_COMBAT, got " + nonCombatRes.decision());

    Session combatSession = createCombatSession("l060-c8", 80002L, 8002, sessionManager);
    int ownerSerial = combatSession.playerSerial();
    FloorValidationResult mismatchRes =
        L060_FloorLifecycleGuard.validateAndRegisterFloor(
            combatSession, scheduler, newFloor(ownerSerial + 999, 1, "FORGED_OWNER", endMs), nowMs);
    check(mismatchRes.decision() == Decision.REJECTED_OWNER_MISMATCH,
        "Owner mismatch expected REJECTED_OWNER_MISMATCH, got " + mismatchRes.decision());

    BuffTickScheduler.FloorEffect maxLongFloor =
        newFloor(ownerSerial, 2, "C8_MAX_LONG", Long.MAX_VALUE);
    FloorValidationResult maxLongRes =
        L060_FloorLifecycleGuard.validateAndRegisterFloor(combatSession, scheduler, maxLongFloor, nowMs);
    check(maxLongRes.decision() == Decision.REJECTED_INVALID_PAYLOAD,
        "C8 Long.MAX_VALUE expected REJECTED_INVALID_PAYLOAD, got " + maxLongRes.decision());
    scheduler.addFloor(maxLongFloor);
    check(scheduler.activeFloors(nowMs).isEmpty(),
        "C8 BuffTickScheduler.addFloor must still reject Long.MAX_VALUE");

    BuffTickScheduler.FloorEffect nanFloor =
        new BuffTickScheduler.FloorEffect(
            ownerSerial, 3, "C8_NAN_POS", Float.NaN, 0.0F, 0.0F, 1.0F, 0.0F, 0.0F, endMs, true);
    FloorValidationResult nanRes =
        L060_FloorLifecycleGuard.validateAndRegisterFloor(combatSession, scheduler, nanFloor, nowMs);
    check(nanRes.decision() == Decision.REJECTED_INVALID_PAYLOAD,
        "C8 NaN coordinate expected REJECTED_INVALID_PAYLOAD, got " + nanRes.decision());
    scheduler.addFloor(nanFloor);
    check(scheduler.activeFloors(nowMs).isEmpty(),
        "C8 BuffTickScheduler.addFloor must still reject NaN coordinates");

    L060_FloorLifecycleGuard.onSessionDetach(combatSession, scheduler);
    System.out.println(
        "[L060][PASS] Negative controls preserved: village=REJECTED_NON_COMBAT, "
            + "C8_LongMax=REJECTED, C8_NaN=REJECTED");
  }

  private static void testP12HandleWireEndToEndFloorGuard() {
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    SessionManager sessionManager = new SessionManager();
    Session attacker = createCombatSession("l060-p12-e2e-1", 90001L, 9001, sessionManager);
    Session reconnect = createCombatSession("l060-p12-e2e-2", 90001L, 9001, sessionManager);
    Session villageSession = createCombatSession("l060-p12-village", 90002L, 9002, sessionManager);
    villageSession.villageEntry(true);
    P12CombatReports.bindDefaultBuffScheduler(scheduler);
    try {
      int ownerSerial = attacker.playerSerial();
      Packet wide30kPkt =
          new Packet(
              P12CombatReports.OP_ADD_FLOOR,
              buildAddFloorBody(ownerSerial, 1, "A".repeat(30_000), 600.0F));
      P12CombatReports.handle(attacker, wide30kPkt, scheduler, null);
      long nowMs = System.currentTimeMillis();
      check(
          scheduler.activeFloors(nowMs).isEmpty(),
          "P12 handle C3 30,000-char OP_ADD_FLOOR must not enter BuffTickScheduler");
      check(
          P12CombatReports.stateOf(attacker).floorOpCount == 0,
          "P12 handle C3 30,000-char OP_ADD_FLOOR must not increment floorOpCount");

      Packet boundary129Pkt =
          new Packet(
              P12CombatReports.OP_ADD_FLOOR,
              buildAddFloorBody(ownerSerial, 2, "B".repeat(129), 600.0F));
      P12CombatReports.handle(attacker, boundary129Pkt, scheduler, null);
      check(
          scheduler.activeFloors(nowMs).isEmpty()
              && P12CombatReports.stateOf(attacker).floorOpCount == 0,
          "P12 handle 129-char OP_ADD_FLOOR must be rejected");

      Packet villagePkt =
          new Packet(
              P12CombatReports.OP_ADD_FLOOR,
              buildAddFloorBody(villageSession.playerSerial(), 1, "VILLAGE_WIRE_FLOOR", 30.0F));
      P12CombatReports.handle(villageSession, villagePkt, scheduler, null);
      check(
          scheduler.activeFloors(nowMs).isEmpty()
              && P12CombatReports.stateOf(villageSession).floorOpCount == 0,
          "P12 handle village OP_ADD_FLOOR must be rejected");

      Packet valid128Pkt =
          new Packet(
              P12CombatReports.OP_ADD_FLOOR,
              buildAddFloorBody(ownerSerial, 3, "C".repeat(128), 30.0F));
      P12CombatReports.handle(attacker, valid128Pkt, scheduler, null);
      nowMs = System.currentTimeMillis();
      check(
          scheduler.activeFloors(nowMs).size() == 1
              && P12CombatReports.stateOf(attacker).floorOpCount == 1,
          "P12 handle 128-char combat OP_ADD_FLOOR must be accepted");

      // clearState must clear both BuffTickScheduler floors and L060 account quota tracking
      P12CombatReports.clearState(attacker);
      check(
          scheduler.activeFloors(System.currentTimeMillis()).isEmpty(),
          "P12 clearState must remove owner floors from defaultBuffScheduler");

      Packet reconnectPkt =
          new Packet(
              P12CombatReports.OP_ADD_FLOOR,
              buildAddFloorBody(reconnect.playerSerial(), 1, "RECONNECT_FLOOR", 30.0F));
      P12CombatReports.handle(reconnect, reconnectPkt, scheduler, null);
      check(
          scheduler.activeFloors(System.currentTimeMillis()).size() == 1
              && P12CombatReports.stateOf(reconnect).floorOpCount == 1,
          "P12 handle after clearState must allow reconnect session floor");
      System.out.println(
          "[L060][PASS] P12CombatReports.handle E2E: 30000_chars=REJECTED(stored=0), "
              + "129_chars=REJECTED, village=REJECTED, 128_chars=ACCEPTED, clearState=CLEAN");
    } finally {
      P12CombatReports.clearState(attacker);
      P12CombatReports.clearState(reconnect);
      P12CombatReports.clearState(villageSession);
      P12CombatReports.bindDefaultBuffScheduler(null);
      scheduler.close();
    }
  }

  private static byte[] buildAddFloorBody(
      int creatorSerial, int floorSerial, String infoId, float durationSec) {
    return new PacketWriter()
        .u16(12769).u16(54659)
        .u32(creatorSerial).u32(floorSerial)
        .u16(54126).u16(28574)
        .bytes(RoleListBuilder.wstr(infoId))
        .u32(0)
        .u16(29266).u16(14652).u32(0)
        .f32(0.0F).f32(10.0F)
        .f32(10.0F).f32(20.0F)
        .f32(5.0F)
        .u16(17938).u16(7199)
        .f32(10.0F).f32(0.0F).f32(20.0F)
        .f32(1.0F).f32(0.0F).f32(0.0F)
        .f32(1.0F).f32(1.0F).f32(1.0F)
        .u8(0)
        .f32(durationSec)
        .toByteArray();
  }

  private static Session createCombatSession(
      String id, long accountId, int characterId, SessionManager sessionManager) {
    Session session = new Session(id, null, Stage.GAME);
    session.accountId(accountId);
    session.characterId(characterId);
    session.villageEntry(false);
    sessionManager.sceneSerial(session);
    return session;
  }

  private static BuffTickScheduler.FloorEffect newFloor(
      int ownerSerial, int floorSerial, String floorId, long endTimeMs) {
    return new BuffTickScheduler.FloorEffect(
        ownerSerial, floorSerial, floorId, 10.0F, 0.0F, 20.0F, 1.0F, 0.0F, 0.0F, endTimeMs, true);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
