package org.jfzr.redteam.fuzz;

import java.lang.reflect.Field;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.redteam.guards.L060_ChangeFloorGuard;
import org.jfzr.redteam.guards.L060_ChangeFloorGuard.Decision;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/**
 * Unit and adversarial regression suite for {@link L060_ChangeFloorGuard}.
 *
 * <p>Covers all 5 required gate categories: town rejection, dead-state rejection, missing stage
 * room rejection, extreme/non-finite coordinate rejection, and legitimate combat floor updates.
 */
public final class L060_ChangeFloorGuardTest {
  private L060_ChangeFloorGuardTest() {}

  public static void main(String[] args) throws Exception {
    testVillageSessionRejected();
    testDeadAndNullStateRejected();
    testMissingStageRoomAndNullSessionRejected();
    testExtremeAndNonFiniteCoordinatesRejected();
    testLegitimateCombatFloorAllowed();
    testOwnerMismatchAndKillSwitch();
    System.out.println("[L060_ChangeFloorGuardTest] ALL 6 SUITES PASSED");
  }

  private static void testVillageSessionRejected() {
    SessionManager sessionManager = new SessionManager();
    Session villageSession = createCombatSession("l060-cf-village", 60101L, 6101, sessionManager);
    villageSession.villageEntry(true);
    P12CombatReports.ActorReportState state = new P12CombatReports.ActorReportState();
    int owner = villageSession.playerSerial();

    boolean allowed =
        L060_ChangeFloorGuard.allowChangeFloor(
            villageSession, state, owner, 100.0F, 0.0F, 200.0F, 1.0F, 0.0F, 0.0F);
    Decision decision =
        L060_ChangeFloorGuard.evaluateChangeFloor(
            villageSession, state, owner, 100.0F, 0.0F, 200.0F, 1.0F, 0.0F, 0.0F);
    check(!allowed, "Village session must be rejected");
    check(
        decision == Decision.REJECTED_VILLAGE_SESSION,
        "Expected REJECTED_VILLAGE_SESSION, got " + decision);

    boolean extremeVillage =
        L060_ChangeFloorGuard.allowChangeFloor(
            villageSession, state, owner, Float.MAX_VALUE, 0.0F, 0.0F, 1.0F, 0.0F, 0.0F);
    check(!extremeVillage, "Village session with Float.MAX_VALUE must be rejected");
    System.out.println("[L060][PASS] 1/5 Village session rejected");
  }

  private static void testDeadAndNullStateRejected() {
    SessionManager sessionManager = new SessionManager();
    Session combatSession = createCombatSession("l060-cf-dead", 60102L, 6102, sessionManager);
    int owner = combatSession.playerSerial();

    P12CombatReports.ActorReportState deadState = new P12CombatReports.ActorReportState();
    deadState.dead = true;
    boolean deadAllowed =
        L060_ChangeFloorGuard.allowChangeFloor(
            combatSession, deadState, owner, 50.0F, 10.0F, -20.0F, 0.0F, 0.0F, 1.0F);
    Decision deadDecision =
        L060_ChangeFloorGuard.evaluateChangeFloor(
            combatSession, deadState, owner, 50.0F, 10.0F, -20.0F, 0.0F, 0.0F, 1.0F);
    check(!deadAllowed, "Dead actor state must be rejected");
    check(
        deadDecision == Decision.REJECTED_DEAD_OR_NULL_STATE,
        "Expected REJECTED_DEAD_OR_NULL_STATE, got " + deadDecision);

    boolean nullStateAllowed =
        L060_ChangeFloorGuard.allowChangeFloor(
            combatSession, null, owner, 50.0F, 10.0F, -20.0F, 0.0F, 0.0F, 1.0F);
    check(!nullStateAllowed, "Null ActorReportState must be rejected");
    System.out.println("[L060][PASS] 2/5 Dead and null state rejected");
  }

  private static void testMissingStageRoomAndNullSessionRejected() throws Exception {
    SessionManager sessionManager = new SessionManager();
    Session noRoomSession = createCombatSession("l060-cf-noroom", 60103L, 6103, sessionManager);
    clearStageRoomForTest(noRoomSession);
    check(noRoomSession.stageRoom() == null, "Test fixture failed to null stageRoom");

    P12CombatReports.ActorReportState state = new P12CombatReports.ActorReportState();
    int owner = noRoomSession.playerSerial();

    boolean noRoomAllowed =
        L060_ChangeFloorGuard.allowChangeFloor(
            noRoomSession, state, owner, 10.0F, 0.0F, 10.0F, 1.0F, 0.0F, 0.0F);
    Decision noRoomDecision =
        L060_ChangeFloorGuard.evaluateChangeFloor(
            noRoomSession, state, owner, 10.0F, 0.0F, 10.0F, 1.0F, 0.0F, 0.0F);
    check(!noRoomAllowed, "Session without active stageRoom must be rejected");
    check(
        noRoomDecision == Decision.REJECTED_NO_STAGE_ROOM,
        "Expected REJECTED_NO_STAGE_ROOM, got " + noRoomDecision);

    boolean nullSessionAllowed =
        L060_ChangeFloorGuard.allowChangeFloor(
            null, state, owner, 10.0F, 0.0F, 10.0F, 1.0F, 0.0F, 0.0F);
    check(!nullSessionAllowed, "Null session must be rejected");
    System.out.println("[L060][PASS] 3/5 Missing stageRoom and null session rejected");
  }

  private static void testExtremeAndNonFiniteCoordinatesRejected() {
    SessionManager sessionManager = new SessionManager();
    Session combatSession = createCombatSession("l060-cf-bounds", 60104L, 6104, sessionManager);
    P12CombatReports.ActorReportState state = new P12CombatReports.ActorReportState();
    int owner = combatSession.playerSerial();

    float[][] outOfBoundsCoords = {
      {Float.MAX_VALUE, 0.0F, 0.0F},
      {-Float.MAX_VALUE, 0.0F, 0.0F},
      {0.0F, Float.MAX_VALUE, 0.0F},
      {0.0F, 0.0F, -Float.MAX_VALUE},
      {100_001.0F, 0.0F, 0.0F},
      {-100_001.0F, 0.0F, 0.0F},
      {0.0F, 10_001.0F, 0.0F},
      {0.0F, -10_001.0F, 0.0F},
      {0.0F, 0.0F, 100_001.0F}
    };
    for (float[] pos : outOfBoundsCoords) {
      boolean allowed =
          L060_ChangeFloorGuard.allowChangeFloor(
              combatSession, state, owner, pos[0], pos[1], pos[2], 1.0F, 0.0F, 0.0F);
      Decision decision =
          L060_ChangeFloorGuard.evaluateChangeFloor(
              combatSession, state, owner, pos[0], pos[1], pos[2], 1.0F, 0.0F, 0.0F);
      check(!allowed, "Out-of-bounds pos must be rejected: " + pos[0] + "," + pos[1] + "," + pos[2]);
      check(
          decision == Decision.REJECTED_OUT_OF_BOUNDS,
          "Expected REJECTED_OUT_OF_BOUNDS, got " + decision);
    }

    float[][] nonFiniteVectors = {
      {Float.NaN, 0.0F, 0.0F, 1.0F, 0.0F, 0.0F},
      {0.0F, Float.POSITIVE_INFINITY, 0.0F, 1.0F, 0.0F, 0.0F},
      {0.0F, 0.0F, Float.NEGATIVE_INFINITY, 1.0F, 0.0F, 0.0F},
      {10.0F, 0.0F, 10.0F, Float.NaN, 0.0F, 0.0F},
      {10.0F, 0.0F, 10.0F, 0.0F, Float.POSITIVE_INFINITY, 0.0F},
      {10.0F, 0.0F, 10.0F, 0.0F, 0.0F, Float.NEGATIVE_INFINITY}
    };
    for (float[] vec : nonFiniteVectors) {
      boolean allowed =
          L060_ChangeFloorGuard.allowChangeFloor(
              combatSession, state, owner, vec[0], vec[1], vec[2], vec[3], vec[4], vec[5]);
      Decision decision =
          L060_ChangeFloorGuard.evaluateChangeFloor(
              combatSession, state, owner, vec[0], vec[1], vec[2], vec[3], vec[4], vec[5]);
      check(!allowed, "Non-finite vector must be rejected");
      check(
          decision == Decision.REJECTED_NON_FINITE_VECTOR,
          "Expected REJECTED_NON_FINITE_VECTOR, got " + decision);
    }
    System.out.println("[L060][PASS] 4/5 ±Float.MAX_VALUE / NaN / Infinity / OOB rejected");
  }

  private static void testLegitimateCombatFloorAllowed() {
    SessionManager sessionManager = new SessionManager();
    Session combatSession = createCombatSession("l060-cf-legit", 60105L, 6105, sessionManager);
    P12CombatReports.ActorReportState state = new P12CombatReports.ActorReportState();
    int owner = combatSession.playerSerial();

    float[][] validSamples = {
      {0.0F, 0.0F, 0.0F, 1.0F, 0.0F, 0.0F},
      {1250.5F, 120.25F, -840.75F, 0.7071F, 0.0F, 0.7071F},
      {-99_999.0F, -9_999.0F, 99_999.0F, 0.0F, 1.0F, 0.0F},
      {100_000.0F, 10_000.0F, -100_000.0F, 0.0F, 0.0F, 0.0F}
    };
    for (float[] sample : validSamples) {
      boolean allowed =
          L060_ChangeFloorGuard.allowChangeFloor(
              combatSession,
              state,
              owner,
              sample[0],
              sample[1],
              sample[2],
              sample[3],
              sample[4],
              sample[5]);
      Decision decision =
          L060_ChangeFloorGuard.evaluateChangeFloor(
              combatSession,
              state,
              owner,
              sample[0],
              sample[1],
              sample[2],
              sample[3],
              sample[4],
              sample[5]);
      check(allowed, "Legitimate combat floor update must be allowed");
      check(decision == Decision.ALLOWED, "Expected ALLOWED, got " + decision);
    }
    System.out.println("[L060][PASS] 5/5 Legitimate combat floor updates allowed");
  }

  private static void testOwnerMismatchAndKillSwitch() {
    SessionManager sessionManager = new SessionManager();
    Session combatSession = createCombatSession("l060-cf-owner", 60106L, 6106, sessionManager);
    P12CombatReports.ActorReportState state = new P12CombatReports.ActorReportState();
    int owner = combatSession.playerSerial();

    Decision mismatch =
        L060_ChangeFloorGuard.evaluateChangeFloor(
            combatSession, state, owner + 1, 10.0F, 0.0F, 10.0F, 1.0F, 0.0F, 0.0F);
    check(
        mismatch == Decision.REJECTED_OWNER_MISMATCH,
        "Expected REJECTED_OWNER_MISMATCH, got " + mismatch);

    Session uninitialized = new Session("l060-cf-uninit", null, Stage.GAME);
    uninitialized.villageEntry(false);
    Decision zeroSerial =
        L060_ChangeFloorGuard.evaluateChangeFloor(
            uninitialized, state, 0, 10.0F, 0.0F, 10.0F, 1.0F, 0.0F, 0.0F);
    check(
        zeroSerial == Decision.REJECTED_OWNER_MISMATCH,
        "Expected REJECTED_OWNER_MISMATCH for uninitialized playerSerial=0, got " + zeroSerial);

    String previous = System.getProperty(L060_ChangeFloorGuard.GUARD_ENABLED_PROP);
    try {
      System.setProperty(L060_ChangeFloorGuard.GUARD_ENABLED_PROP, "false");
      combatSession.villageEntry(true);
      Decision bypassed =
          L060_ChangeFloorGuard.evaluateChangeFloor(
              combatSession, state, owner, Float.MAX_VALUE, 0.0F, 0.0F, 1.0F, 0.0F, 0.0F);
      check(
          bypassed == Decision.ALLOWED_BYPASS_DISABLED,
          "Expected ALLOWED_BYPASS_DISABLED when kill switch is false, got " + bypassed);
    } finally {
      if (previous == null) {
        System.clearProperty(L060_ChangeFloorGuard.GUARD_ENABLED_PROP);
      } else {
        System.setProperty(L060_ChangeFloorGuard.GUARD_ENABLED_PROP, previous);
      }
    }
    System.out.println("[L060][PASS] 6/6 Owner mismatch and rollback switch verified");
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

  private static void clearStageRoomForTest(Session session) throws Exception {
    Field actorsField = Session.class.getDeclaredField("actors");
    actorsField.setAccessible(true);
    Object actors = actorsField.get(session);
    Field stageRoomField = actors.getClass().getDeclaredField("stageRoom");
    stageRoomField.setAccessible(true);
    stageRoomField.set(actors, null);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
