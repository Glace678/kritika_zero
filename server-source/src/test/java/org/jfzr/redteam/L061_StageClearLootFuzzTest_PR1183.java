// 【模块职责】复现 L061 0ms 单包 0x1E82 瞬移吸物与单槽违规洗白漏洞，并验证 L061_LootMotionGuard 胶囊拦截与正常跑图阴性对照。
// 【上游入口与下游输出】独立 main 入口驱动 LootPositionCodec、MonsterLootSync、FairPlayReportBridge 与 L061_LootMotionGuard；全部断言通过后退出码为 0。
// 【线程模型与不变量】单线程确定性单调时钟与固定随机种子驱动；每次场景结束均清理会话状态，不依赖外部数据库或网络。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持红队基线复现与胶囊断言分离；严禁放宽正常跑图与瞬移拦截阈值。

package org.jfzr.redteam;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L061_LootMotionGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L061_StageClearLootFuzzTest_PR1183 {
  private static final int OPCODE_POSITION_SYNC = 0x1E82;
  private static final int PLAYER_SERIAL = 1001;
  private static final long BASE_NANOS = 1_000_000_000_000L;
  private static int checks;

  private L061_StageClearLootFuzzTest_PR1183() {}

  private static void check(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("L061 assertion failed: " + message);
    }
  }

  private static Session newCombatSession(String id, int characterId, float[] startPos) {
    Session session = new Session(id, new EmbeddedChannel(), Stage.GAME);
    session.account("l061_tester_" + characterId);
    session.characterId(characterId);
    session.playerSerial(PLAYER_SERIAL);
    session.villageEntry(false);
    session.currentStage("Stg_L061");
    session.dungeonRunId("run-l061-" + characterId);
    session.combatSector("S1");
    session.scenePosition(startPos.clone());
    return session;
  }

  private static byte[] buildPositionSyncPacketBody(List<LootPositionCodec.Position> positions) {
    PacketWriter writer = new PacketWriter();
    writer.u16(OpcodeHash.hash16("SyncList"));
    writer.u16(52878);
    writer.u32(positions.size());
    for (int i = 0; i < positions.size(); i++) {
      LootPositionCodec.Position pos = positions.get(i);
      writer.u32(pos.serial());
      writer.u16(OpcodeHash.hash16("item_second_" + i));
      writer.u16(5073);
      writer.u32(Float.floatToRawIntBits(pos.x()));
      writer.u32(Float.floatToRawIntBits(pos.y()));
      writer.u32(Float.floatToRawIntBits(pos.z()));
      for (int c = 0; c < 5; c++) {
        writer.u32(Float.floatToRawIntBits(0.0f));
      }
      writer.u8(0);
      writer.u8(0);
    }
    return writer.toByteArray();
  }

  private static List<LootPositionCodec.Position> buildTenStepTeleportSamples() {
    List<LootPositionCodec.Position> steps = new ArrayList<>(10);
    for (int i = 1; i <= 10; i++) {
      steps.add(new LootPositionCodec.Position(PLAYER_SERIAL, i * 400.0f, 0.0f, 0.0f));
    }
    return steps;
  }

  @SuppressWarnings("unchecked")
  private static float[] readBaselineGuardLastPlayerPos(Session session) throws Exception {
    Field guardsField = MonsterLootSync.class.getDeclaredField("GUARDS");
    guardsField.setAccessible(true);
    Map<Session, Object> guards = (Map<Session, Object>) guardsField.get(null);
    Object guard = guards.get(session);
    check(guard != null, "baseline MonsterLootSync guard should exist");
    Field posField = guard.getClass().getDeclaredField("lastPlayerPos");
    posField.setAccessible(true);
    return (float[]) posField.get(guard);
  }

  private static void verifyBaselineExploitRepro() throws Exception {
    Session session = newCombatSession("l061-baseline", 101, new float[] {0.0f, 0.0f, 0.0f});
    try {
      check(!FairPlayReportBridge.enforceReportsEnabled(), "default enforceReports should be false");
      byte[] body = buildPositionSyncPacketBody(buildTenStepTeleportSamples());
      List<LootPositionCodec.Position> decoded = LootPositionCodec.read(OPCODE_POSITION_SYNC, body);
      check(decoded.size() == 10, "0x1E82 should decode 10 stacked player samples");

      MonsterLootSync.notePosition(session, new Packet(OPCODE_POSITION_SYNC, body));
      float[] advanced = readBaselineGuardLastPlayerPos(session);
      check(advanced != null && Math.abs(advanced[0] - 4000.0f) < 1e-3f,
          "baseline MonsterLootSync advances lastPlayerPos to 4000 in 0ms");

      FairPlayReportBridge.checkPosition(null, session, new float[] {0.0f, 0.0f, 0.0f}, 100L);
      Signal moveViolation =
          FairPlayReportBridge.checkPosition(null, session, new float[] {4000.0f, 0.0f, 0.0f}, 100L);
      check(!moveViolation.allowedEvent(), "baseline FairPlay should emit movement violation");
      check(FairPlayReportBridge.lastSignal(session).kind() == moveViolation.kind(),
          "lastSignal reflects movement violation before skill cast");

      Signal skillSignal = FairPlayReportBridge.checkSkillCast(null, session, 0x1001, 0L, 10L);
      check(skillSignal.allowedEvent(), "legitimate skill cast should return OK");
      check(FairPlayReportBridge.lastSignal(session).allowedEvent(),
          "baseline single-slot lastSignal is washed out to OK by legitimate skill packet");
    } finally {
      FairPlayReportBridge.clear(session);
    }
  }

  private static void verifySinglePacketDedupAndTokenBucketBlock() {
    Session session = newCombatSession("l061-guard-block", 102, new float[] {0.0f, 0.0f, 0.0f});
    try {
      List<LootPositionCodec.Position> mixed = new ArrayList<>(buildTenStepTeleportSamples());
      mixed.add(new LootPositionCodec.Position(2001, 10.0f, 0.0f, 10.0f));
      mixed.add(new LootPositionCodec.Position(2001, 900.0f, 0.0f, 900.0f));
      mixed.add(new LootPositionCodec.Position(2002, 25.0f, 0.0f, -15.0f));

      List<LootPositionCodec.Position> filtered =
          L061_LootMotionGuard.filterSingleSamplePerActor(mixed);
      check(filtered.size() == 3, "only 1 sample per distinct actorSerial should survive");
      check(filtered.get(0).serial() == PLAYER_SERIAL && filtered.get(0).x() == 400.0f,
          "first player sample should be retained");

      int acceptedCount = 0;
      for (LootPositionCodec.Position step : buildTenStepTeleportSamples()) {
        if (L061_LootMotionGuard.tryAdvancePlayerTokenBucket(session, step.vector(), BASE_NANOS)) {
          acceptedCount++;
        }
      }
      check(acceptedCount == 1, "at dt=0, 10x400 steps must only allow first burst step, got " + acceptedCount);
      float[] pos = L061_LootMotionGuard.lastAcceptedPosition(session);
      check(pos != null && Math.abs(pos[0] - 400.0f) < 1e-3f,
          "token bucket must stop at 400 and block 800..4000");
      check(L061_LootMotionGuard.hasActiveMovementViolation(session, BASE_NANOS + 1_000_000L),
          "rejected teleport burst must activate movement violation cooldown");
    } finally {
      L061_LootMotionGuard.clear(session);
    }
  }

  private static void verifyViolationCooldownResistsSkillWashout() {
    Session session = newCombatSession("l061-washout", 103, new float[] {0.0f, 0.0f, 0.0f});
    try {
      FairPlayReportBridge.checkPosition(null, session, new float[] {0.0f, 0.0f, 0.0f}, 100L);
      Signal moveViolation =
          FairPlayReportBridge.checkPosition(null, session, new float[] {4000.0f, 0.0f, 0.0f}, 100L);
      L061_LootMotionGuard.recordMovementViolation(session, moveViolation.kind(), BASE_NANOS);

      Signal skillOk = FairPlayReportBridge.checkSkillCast(null, session, 0x2002, 0L, 10L);
      check(skillOk.allowedEvent(), "skill cast is legal");
      check(FairPlayReportBridge.lastSignal(session).allowedEvent(),
          "FairPlay single-slot lastSignal was overwritten to OK");
      check(L061_LootMotionGuard.hasActiveMovementViolation(session, BASE_NANOS + 100_000_000L),
          "capsule movement violation must remain active despite skill packet");

      L061_LootMotionGuard.recordMovementViolation(session, Signal.Kind.OK, BASE_NANOS + 200_000_000L);
      L061_LootMotionGuard.recordMovementViolation(
          session, Signal.Kind.COOLDOWN, BASE_NANOS + 200_000_000L);
      check(L061_LootMotionGuard.hasActiveMovementViolation(session, BASE_NANOS + 500_000_000L),
          "non-movement signals must not clear active movement violation");

      boolean blockedDuringCooldown =
          L061_LootMotionGuard.tryAdvancePlayerTokenBucket(
              session, new float[] {50.0f, 0.0f, 0.0f}, BASE_NANOS + 1_000_000_000L);
      check(!blockedDuringCooldown, "movement must remain blocked during violation cooldown");

      long afterCooldown = BASE_NANOS + L061_LootMotionGuard.DEFAULT_VIOLATION_COOLDOWN_NANOS;
      check(!L061_LootMotionGuard.hasActiveMovementViolation(session, afterCooldown),
          "movement violation must expire after cooldown window");
      boolean allowedAfterCooldown =
          L061_LootMotionGuard.tryAdvancePlayerTokenBucket(
              session, new float[] {50.0f, 0.0f, 0.0f}, afterCooldown + 10_000_000L);
      check(allowedAfterCooldown, "legitimate movement should resume after cooldown expiry");
    } finally {
      FairPlayReportBridge.clear(session);
      L061_LootMotionGuard.clear(session);
    }
  }

  private static void verifyLegitimateDashAndRunNegativeControl() {
    Session session = newCombatSession("l061-legit", 104, new float[] {0.0f, 0.0f, 0.0f});
    try {
      long now = BASE_NANOS;
      float x = 350.0f;
      float y = 0.0f;
      check(L061_LootMotionGuard.tryAdvancePlayerTokenBucket(session, new float[] {x, y, 0.0f}, now),
          "legitimate opening dash burst of 350 units must pass");

      for (int frame = 1; frame <= 50; frame++) {
        now += 50_000_000L;
        x += 55.0f;
        y = (frame % 4 == 0) ? 20.0f : 0.0f;
        boolean ok =
            L061_LootMotionGuard.tryAdvancePlayerTokenBucket(session, new float[] {x, y, 0.0f}, now);
        check(ok, "legitimate run frame " + frame + " should pass");
      }

      check(!L061_LootMotionGuard.hasActiveMovementViolation(session, now),
          "normal player must have no movement violation");
      float[] finalPos = L061_LootMotionGuard.lastAcceptedPosition(session);
      check(finalPos != null && Math.abs(finalPos[0] - x) < 1e-3f,
          "final accepted position should match legitimate trajectory");
    } finally {
      L061_LootMotionGuard.clear(session);
    }
  }

  private static void verifyRandomizedFuzzSuite() {
    Random rng = new Random(0x4C303631L);
    for (int trial = 0; trial < 100; trial++) {
      Session attacker = newCombatSession("l061-fuzz-atk-" + trial, 200 + trial, new float[] {0, 0, 0});
      try {
        int steps = 2 + rng.nextInt(30);
        float x = 0.0f;
        for (int s = 0; s < steps; s++) {
          x += 120.0f + rng.nextFloat() * 320.0f;
          L061_LootMotionGuard.tryAdvancePlayerTokenBucket(
              attacker, new float[] {x, 0.0f, 0.0f}, BASE_NANOS);
        }
        float[] pos = L061_LootMotionGuard.lastAcceptedPosition(attacker);
        check(pos != null && pos[0] <= L061_LootMotionGuard.MAX_PLAYER_BURST_HORIZONTAL + 1e-3,
            "0ms fuzz burst must never exceed single horizontal burst cap");
      } finally {
        L061_LootMotionGuard.clear(attacker);
      }
    }

    for (int trial = 0; trial < 100; trial++) {
      Session player = newCombatSession("l061-fuzz-ok-" + trial, 400 + trial, new float[] {0, 0, 0});
      try {
        long now = BASE_NANOS;
        float x = 0.0f;
        float z = 0.0f;
        for (int frame = 0; frame < 30; frame++) {
          long dtMs = 16L + rng.nextInt(185);
          now += dtMs * 1_000_000L;
          double maxStep = (dtMs / 1000.0) * 1150.0;
          double angle = rng.nextDouble() * Math.PI * 2.0;
          double dist = rng.nextDouble() * maxStep;
          x += (float) (Math.cos(angle) * dist);
          z += (float) (Math.sin(angle) * dist);
          boolean ok =
              L061_LootMotionGuard.tryAdvancePlayerTokenBucket(player, new float[] {x, 0.0f, z}, now);
          check(ok, "legitimate fuzz trajectory trial=" + trial + " frame=" + frame + " must pass");
        }
      } finally {
        L061_LootMotionGuard.clear(player);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    verifyBaselineExploitRepro();
    verifySinglePacketDedupAndTokenBucketBlock();
    verifyViolationCooldownResistsSkillWashout();
    verifyLegitimateDashAndRunNegativeControl();
    verifyRandomizedFuzzSuite();
    System.out.println("L061_StageClearLootFuzzTest PASS (" + checks + " checks)");
  }
}
