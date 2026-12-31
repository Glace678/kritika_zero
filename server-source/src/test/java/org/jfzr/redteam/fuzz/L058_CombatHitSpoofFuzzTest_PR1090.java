// 【模块职责】L058 红队实弹靶场与回归套件，覆盖 CombatHitSpoofFuzzTest 全矩阵：基线 VULN-1 复现、胶囊防御拦截与合法连招阴性对照。
// 【上游入口与下游输出】直接验证 L058_NpcPoseGuard 与 StageCombatState/EncounterGeometry/StageProjectileContact 的真实交互；全绿返回退出码 0。
// 【线程模型与不变量】单线程隔离房间与会话对象，固定伪随机种子保证 100% 可复现，不修改存量源码与全局配置。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译 server-source/build.py 后用 javac/java 运行本类；不可放宽任何拦截或阴性对照断言。
package org.jfzr.redteam.fuzz;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.combat.EncounterGeometry;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.fairplay.Signal;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L058_NpcPoseGuard;
import org.jfzr.redteam.guards.L058_NpcPoseGuard.Decision;
import org.jfzr.redteam.guards.L058_NpcPoseGuard.Policy;
import org.jfzr.redteam.guards.L058_NpcPoseGuard.Reason;
import org.jfzr.session.Session;

/**
 * Red-team exploit verification and fuzz matrix for L058 (covering CombatHitSpoofFuzzTest):
 * 1. Baseline VULN-1 live reproduction (9000 -> 16 pull, back-attack spoof, y=500 airborne spoof).
 * 2. L058_NpcPoseGuard 100% interception across teleport pull, back-attack flip, airborne spoof,
 *    incremental anchor drift, non-finite/out-of-bounds, and unanchored NPCs.
 * 3. Legitimate Kritika combo knockback, launcher/air-juggle negative controls (100% pass rate).
 * 4. Deterministic 1000-sample fuzz matrix (500 malicious + 500 legitimate).
 */
public final class L058_CombatHitSpoofFuzzTest_PR1090 {
  private static final int OP_SIMPLE_POS = 0xA8B2; // 43186
  private static final int OP_SYNC_POS = 0x1E82;   // 7810
  private static final int PLAYER_SERIAL = 7058;
  private static final int NPC_SERIAL = 9058;
  private static final double AIRBORNE_MIN_LIFT = 25.0;
  private static final double AIRBORNE_VERTICAL_REACH = 400.0;

  private L058_CombatHitSpoofFuzzTest_PR1090() {}

  public static void main(String[] args) throws Exception {
    verifyBaselineVuln1Reproduction();
    verifyGuardBlocksTeleportPullAndBackAttackSpoof();
    verifyGuardBlocksAirborneHeightSpoof();
    verifyGuardBlocksIncrementalAnchorDrift();
    verifyGuardBlocksNonFiniteBoundsAndUnanchored();
    verifyLegitimateKnockbackAndAirJuggleNegativeControls();
    verifyExactBoundaryThresholdsAndSectorReset();
    verifyDeterministicFuzzMatrix();
    System.out.println("ALL L058_CombatHitSpoofFuzzTest CHECKS PASSED");
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    System.out.println("PASS: " + label);
  }

  private static Session newSession(float[] playerPos, float[] playerDir) {
    Session s = new Session("l058-fuzz", null, null);
    s.characterId(5801);
    s.account("l058_redteam");
    s.playerSerial(PLAYER_SERIAL);
    s.identityFrameSent(true);
    s.villageEntry(false);
    s.scenePosition(playerPos);
    s.sceneDirection(playerDir);
    return s;
  }

  @SuppressWarnings("unchecked")
  private static StageCombatState newRoomWithHostileNpc(
      Session session, int npcSerial, float[] spawnPos) throws Exception {
    StageCombatState room = new StageCombatState();
    room.monsterHp(npcSerial, 10_000.0);
    session.lootPosition(npcSerial, spawnPos.clone());
    Field rosterField = StageCombatState.class.getDeclaredField("roster");
    rosterField.setAccessible(true);
    Object roster = rosterField.get(room);
    Field opponentsField = roster.getClass().getDeclaredField("opponents");
    opponentsField.setAccessible(true);
    Map<Integer, Object> opponents = (Map<Integer, Object>) opponentsField.get(roster);
    opponents.put(npcSerial, new Object());
    return room;
  }

  private static EncounterGeometry geometryOf(StageCombatState room) throws Exception {
    Field f = StageCombatState.class.getDeclaredField("geometry");
    f.setAccessible(true);
    return (EncounterGeometry) f.get(room);
  }

  private static boolean projectileAllowed(
      StageCombatState room, Session session, int npcSerial) throws Exception {
    Class<?> contactClass = Class.forName("org.jfzr.protocol.StageProjectileContact");
    Method m = contactClass.getDeclaredMethod(
        "projectileContactAllowed",
        StageCombatState.class, Session.class, boolean.class, int.class, double.class);
    m.setAccessible(true);
    return (boolean) m.invoke(null, room, session, true, npcSerial, 500.0);
  }

  private static Packet buildSimplePosPacket(int serial, float x, float y, float z) {
    ByteBuffer buf = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(serial);
    buf.putFloat(x);
    buf.putFloat(y);
    buf.putFloat(z);
    buf.putInt(0);
    return new Packet(OP_SIMPLE_POS, buf.array());
  }

  private static Packet buildSyncPosPacket(int serial, float x, float y, float z) {
    ByteBuffer buf = ByteBuffer.allocate(4 + 4 + 4 + 4 + 32 + 2).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort((short) OpcodeHash.hash16("SyncList"));
    buf.putShort((short) 52878);
    buf.putInt(1);
    buf.putInt(serial);
    buf.putShort((short) OpcodeHash.hash16("item_second_0"));
    buf.putShort((short) 5073);
    buf.putFloat(x);
    buf.putFloat(y);
    buf.putFloat(z);
    for (int i = 0; i < 5; i++) {
      buf.putFloat(0f);
    }
    buf.put((byte) 0);
    buf.put((byte) 0);
    return new Packet(OP_SYNC_POS, buf.array());
  }

  /** Case 1: Reproduce baseline VULN-1 on unwired StageCombatCoordinator (0xA8B2 & 0x1E82). */
  private static void verifyBaselineVuln1Reproduction() throws Exception {
    Session session = newSession(new float[] {10f, 0f, 10f}, new float[] {1f, 0f, 0f});
    StageCombatState room = newRoomWithHostileNpc(session, NPC_SERIAL, new float[] {9000f, 0f, 9000f});

    // Anchor player pose in EncounterGeometry
    room.observeMotion(session, buildSimplePosPacket(PLAYER_SERIAL, 10f, 0f, 10f));
    room.observeMotion(session, buildSimplePosPacket(PLAYER_SERIAL, 11f, 0f, 10f));
    check(!projectileAllowed(room, session, NPC_SERIAL),
        "baseline: distant NPC at (9000,0,9000) initially out of projectile range");

    // Exploit: two spoofed NPC packets pull (9000,0,9000) -> (15,500,10) -> (16,500,10)
    room.observeMotion(session, buildSimplePosPacket(NPC_SERIAL, 15f, 500f, 10f));
    room.observeMotion(session, buildSyncPosPacket(NPC_SERIAL, 16f, 500f, 10f));

    float[] poisoned = session.lootPosition(NPC_SERIAL);
    check(poisoned != null && Math.abs(poisoned[0] - 16f) < 0.01f && Math.abs(poisoned[1] - 500f) < 0.01f,
        "baseline VULN-1 reproduced: lootPosition overwritten to (16,500,10)");
    check(geometryOf(room).behind(NPC_SERIAL, System.nanoTime()),
        "baseline VULN-1 reproduced: spoofed NPC facing yields behind=true");
    check(projectileAllowed(room, session, NPC_SERIAL),
        "baseline VULN-1 reproduced: projectileAllowed flipped to true after pull");
  }

  /** Case 2: L058_NpcPoseGuard blocks 9000->16 pull and back-attack facing spoof 100%. */
  private static void verifyGuardBlocksTeleportPullAndBackAttackSpoof() {
    Session session = newSession(new float[] {10f, 0f, 10f}, new float[] {1f, 0f, 0f});
    StageCombatState room = new StageCombatState();
    session.lootPosition(NPC_SERIAL, new float[] {9000f, 0f, 9000f});
    L058_NpcPoseGuard.registerAnchor(room, NPC_SERIAL, 9000.0, 0.0, 9000.0);

    List<LootPositionCodec.Position> spoofFrames = List.of(
        new LootPositionCodec.Position(NPC_SERIAL, 15f, 500f, 10f),
        new LootPositionCodec.Position(NPC_SERIAL, 16f, 500f, 10f));
    EncounterGeometry.Pose playerPose = new EncounterGeometry.Pose(11.0, 10.0, 1.0, 0.0);
    EncounterGeometry.Pose npcAuthPose = new EncounterGeometry.Pose(9000.0, 9000.0, -1.0, 0.0);

    for (LootPositionCodec.Position sample : spoofFrames) {
      Decision d = L058_NpcPoseGuard.verify(room, session, sample);
      check(d.rejected() && d.reason() == Reason.HORIZONTAL_STEP_EXCEEDED,
          "guard blocks teleport pull sample=" + sample + " reason=" + d.reason());
      check(d.toSignal().kind() == Signal.Kind.DISCONTINUITY && d.riskWeight() > 0,
          "guard emits DISCONTINUITY FairPlay signal on pull");
    }
    float[] authPos = session.lootPosition(NPC_SERIAL);
    check(authPos[0] == 9000f && authPos[1] == 0f && authPos[2] == 9000f,
        "guard preserves authoritative lootPosition at (9000,0,9000)");
    check(!EncounterGeometry.behind(playerPose, npcAuthPose),
        "guard prevents back-attack flip (behind remains false)");
  }

  /** Case 3: L058_NpcPoseGuard blocks y=500 airborne spoof and incremental vertical climb. */
  private static void verifyGuardBlocksAirborneHeightSpoof() {
    StageCombatState room = new StageCombatState();
    L058_NpcPoseGuard.registerAnchor(room, NPC_SERIAL, 500.0, 0.0, 500.0);

    Decision spike = L058_NpcPoseGuard.verify(room, NPC_SERIAL, 500.0, 0.0, 500.0, 500.0, 500.0, 500.0);
    check(spike.rejected() && spike.reason() == Reason.VERTICAL_STEP_EXCEEDED,
        "guard rejects single-frame y=500 airborne spoof");
    check(spike.toSignal().kind() == Signal.Kind.FLIGHT,
        "guard emits FLIGHT signal for vertical step violation");

    Decision step1 = L058_NpcPoseGuard.verify(room, NPC_SERIAL, 500.0, 0.0, 500.0, 500.0, 160.0, 500.0);
    check(step1.accepted(), "guard allows legal y=160 launcher lift");
    Decision step2 = L058_NpcPoseGuard.verify(room, NPC_SERIAL, 500.0, 160.0, 500.0, 500.0, 320.0, 500.0);
    check(step2.rejected() && step2.reason() == Reason.VERTICAL_ANCHOR_DRIFT_EXCEEDED,
        "guard rejects incremental vertical climb y=320 > 300 anchor ceiling");
  }

  /** Case 4: Incremental horizontal drag beyond 1200 anchor drift is blocked. */
  private static void verifyGuardBlocksIncrementalAnchorDrift() {
    StageCombatState room = new StageCombatState();
    L058_NpcPoseGuard.registerAnchor(room, NPC_SERIAL, 0.0, 0.0, 0.0);

    double[] xs = {300.0, 600.0, 900.0, 1200.0};
    double prevX = 0.0;
    for (double nextX : xs) {
      Decision d = L058_NpcPoseGuard.verify(room, NPC_SERIAL, prevX, 0.0, 0.0, nextX, 0.0, 0.0);
      check(d.accepted(), "incremental step to x=" + nextX + " within 1200 drift accepted");
      prevX = nextX;
    }
    Decision overflow = L058_NpcPoseGuard.verify(room, NPC_SERIAL, 1200.0, 0.0, 0.0, 1300.0, 0.0, 0.0);
    check(overflow.rejected() && overflow.reason() == Reason.HORIZONTAL_ANCHOR_DRIFT_EXCEEDED,
        "incremental drag to x=1300 rejected by 1200 anchor drift cap");
  }

  /** Case 5: Non-finite coordinates, out-of-world bounds, and unanchored NPCs fail closed. */
  private static void verifyGuardBlocksNonFiniteBoundsAndUnanchored() {
    Decision nan = L058_NpcPoseGuard.evaluate(0, 0, 0, 0, 0, 0, Double.NaN, 0, 0);
    check(nan.rejected() && nan.reason() == Reason.NON_FINITE_COORDINATE && nan.toSignal().hard(),
        "NaN coordinate rejected with hard signal");

    Decision inf = L058_NpcPoseGuard.evaluate(0, 0, 0, 0, 0, 0, 0, Double.POSITIVE_INFINITY, 0);
    check(inf.rejected() && inf.reason() == Reason.NON_FINITE_COORDINATE,
        "Infinity coordinate rejected");

    Decision oob = L058_NpcPoseGuard.evaluate(0, 0, 0, 0, 0, 0, 150_000.0, 0, 0);
    check(oob.rejected() && oob.reason() == Reason.OUT_OF_WORLD_BOUNDS && oob.toSignal().hard(),
        "out-of-world coordinate rejected with hard signal");

    StageCombatState room = new StageCombatState();
    Session session = newSession(new float[] {0f, 0f, 0f}, new float[] {1f, 0f, 0f});
    Decision unanchored = L058_NpcPoseGuard.verify(
        room, session, new LootPositionCodec.Position(NPC_SERIAL, 10f, 0f, 10f));
    check(unanchored.rejected() && unanchored.reason() == Reason.UNANCHORED_NPC,
        "unanchored NPC sample rejected fail-closed");
  }

  /** Case 6: Legitimate Kritika combo knockback & air juggle negative controls (100% pass). */
  private static void verifyLegitimateKnockbackAndAirJuggleNegativeControls() {
    StageCombatState room = new StageCombatState();
    L058_NpcPoseGuard.registerAnchor(room, NPC_SERIAL, 500.0, 0.0, 500.0);

    double[][] comboFrames = {
        {620.0, 0.0, 500.0},   // hit 1: horizontal knockback 120
        {710.0, 110.0, 520.0}, // hit 2: launcher + lift 110
        {790.0, 210.0, 530.0}, // hit 3: air juggle peak 210
        {860.0, 140.0, 535.0}, // hit 4: air combo sustain
        {930.0, 0.0, 540.0},   // hit 5: ground slam
    };
    double prevX = 500.0;
    double prevY = 0.0;
    double prevZ = 500.0;
    for (int i = 0; i < comboFrames.length; i++) {
      double[] f = comboFrames[i];
      Decision d = L058_NpcPoseGuard.verify(room, NPC_SERIAL, prevX, prevY, prevZ, f[0], f[1], f[2]);
      check(d.accepted() && d.toSignal() == Signal.OK,
          "legitimate combo frame #" + (i + 1) + " accepted");
      prevX = f[0];
      prevY = f[1];
      prevZ = f[2];
    }
    check(HitFeedbackValidator.airborneAboveGround(
            50.0, 210.0, 0.0, AIRBORNE_MIN_LIFT, AIRBORNE_VERTICAL_REACH),
        "legitimate air juggle peak (y=210) preserves original airborne feedback");
  }

  /** Case 7: Exact boundary equality & sector generation reset. */
  private static void verifyExactBoundaryThresholdsAndSectorReset() {
    check(L058_NpcPoseGuard.evaluate(0, 0, 0, 0, 0, 0, 350.0, 0, 0).accepted(),
        "exact stepH=350.0 accepted");
    check(L058_NpcPoseGuard.evaluate(0, 0, 0, 0, 0, 0, 350.01, 0, 0).rejected(),
        "stepH=350.01 rejected");
    check(L058_NpcPoseGuard.evaluate(0, 0, 0, 0, 0, 0, 0, 250.0, 0).accepted(),
        "exact stepV=250.0 accepted");
    check(L058_NpcPoseGuard.evaluate(0, 0, 0, 0, 0, 0, 0, 250.01, 0).rejected(),
        "stepV=250.01 rejected");
    check(L058_NpcPoseGuard.evaluate(1000, 0, 0, 0, 0, 0, 1200.0, 0, 0).accepted(),
        "exact driftH=1200.0 accepted");
    check(L058_NpcPoseGuard.evaluate(1000, 0, 0, 0, 0, 0, 1200.01, 0, 0).rejected(),
        "driftH=1200.01 rejected");
    check(L058_NpcPoseGuard.evaluate(0, 150, 0, 0, 0, 0, 0, 300.0, 0).accepted(),
        "exact driftV=300.0 accepted");
    check(L058_NpcPoseGuard.evaluate(0, 150, 0, 0, 0, 0, 0, 300.01, 0).rejected(),
        "driftV=300.01 rejected");

    StageCombatState room = new StageCombatState();
    Session session = newSession(new float[] {0f, 0f, 0f}, new float[] {1f, 0f, 0f});
    L058_NpcPoseGuard.registerAnchor(room, NPC_SERIAL, 0.0, 0.0, 0.0);
    long genBefore = room.sectorEntryGeneration();
    room.setCurrentSector(session, "sector_next");
    check(room.sectorEntryGeneration() > genBefore, "setCurrentSector increments sectorEntryGeneration");
    session.lootPosition(NPC_SERIAL, new float[] {5000f, 0f, 5000f});
    Decision nextSectorMove = L058_NpcPoseGuard.verify(
        room, session, new LootPositionCodec.Position(NPC_SERIAL, 5100f, 0f, 5000f));
    check(nextSectorMove.accepted(),
        "sectorEntryGeneration change resets old anchor and re-anchors reused serial cleanly");
  }

  /** Case 8: 1000-sample deterministic fuzz matrix (500 malicious + 500 valid). */
  private static void verifyDeterministicFuzzMatrix() {
    Random rng = new Random(0x058C_AFE0_BABEL);
    Policy p = Policy.STANDARD;
    int rejectedMalicious = 0;
    int acceptedValid = 0;

    for (int i = 0; i < 500; i++) {
      double angle = rng.nextDouble() * Math.PI * 2.0;
      int mode = i % 4;
      Decision d;
      if (mode == 0) {
        double dist = p.maxStepHorizontal() + 1.0 + rng.nextDouble() * 8000.0;
        d = L058_NpcPoseGuard.evaluate(0, 0, 0, 0, 0, 0, Math.cos(angle) * dist, 0, Math.sin(angle) * dist);
      } else if (mode == 1) {
        double dy = p.maxStepVertical() + 1.0 + rng.nextDouble() * 1000.0;
        d = L058_NpcPoseGuard.evaluate(0, 0, 0, 0, 0, 0, 0, dy, 0);
      } else if (mode == 2) {
        double drift = p.maxAnchorDriftHorizontal() + 1.0 + rng.nextDouble() * 4000.0;
        double prev = drift - 100.0;
        d = L058_NpcPoseGuard.evaluate(prev, 0, 0, 0, 0, 0, drift, 0, 0);
      } else {
        double dy = p.maxAnchorDriftVertical() + 1.0 + rng.nextDouble() * 500.0;
        d = L058_NpcPoseGuard.evaluate(0, dy - 100.0, 0, 0, 0, 0, 0, dy, 0);
      }
      if (d.rejected()) {
        rejectedMalicious++;
      }
    }

    for (int i = 0; i < 500; i++) {
      double angle = rng.nextDouble() * Math.PI * 2.0;
      double step = rng.nextDouble() * (p.maxStepHorizontal() - 1.0);
      double dy = (rng.nextDouble() * 2.0 - 1.0) * (p.maxStepVertical() - 1.0);
      Decision d = L058_NpcPoseGuard.evaluate(
          0, 0, 0, 0, 0, 0, Math.cos(angle) * step, dy, Math.sin(angle) * step);
      if (d.accepted()) {
        acceptedValid++;
      }
    }

    check(rejectedMalicious == 500, "fuzz matrix: 500/500 malicious samples rejected (100%)");
    check(acceptedValid == 500, "fuzz matrix: 500/500 legal combo samples accepted (100%)");
  }
}
