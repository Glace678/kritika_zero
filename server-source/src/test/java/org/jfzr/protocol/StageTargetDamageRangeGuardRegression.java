/* 【模块职责】验证 StageTargetDamage.damageMonster 默认强制服务端距离门控与权威位姿优先级。
 * 【上游入口与下游输出】通过 CombatHandler.onHitReport、StageCombatState.observeMotion 与 StageTargetDamage.damageTarget 验证扣血、发包与 EX 充能。
 * 【线程模型与不变量】单内嵌频道离线验证，使用 resource-minimal 公式脚本与临时难度配置，不依赖私有资产或实时端口。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 StageTargetDamage 距离门控后执行本回归，核对默认配置超距拦截、伪造坐标对抗、非有限坐标拒绝与合法距离兼容。
 */

package org.jfzr.protocol;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageTargetDamageRangeGuardRegression {
  private static final int CHAR_ID = 4201;
  private static final int PLAYER_SERIAL = 5828;
  private static final int BOSS_SERIAL = 900101;
  private static final double BOSS_MAX_HP = 10_000.0;
  private static final int OP_SIMPLE_ACTOR_POS = 43186;
  private static final String DIFFICULTY_XML =
      """
      <Root>
        <StageDifficultySettings>
          <item>
            <Id value="NORMAL"/>
            <StatusIncreaseRate>
              <item><key value="MaxHp"/><value value="1.0"/></item>
            </StatusIncreaseRate>
          </item>
        </StageDifficultySettings>
      </Root>
      """;

  private static int checks;

  public static void main(String[] args) throws Exception {
    Path resourceRoot = prepareFormulaRoot(args.length > 0 ? Path.of(args[0]) : Path.of("../resource-minimal"));
    DamageFormulaEngine engine = new DamageFormulaEngine(FormulaTables.load(resourceRoot));
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    try {
      System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      require(!FairPlayReportBridge.enforceReportsEnabled(), "enforceReports must default to false");
      verifyDefaultOutOfRangeBlocked(engine);
      verifySpoofedScenePositionDefeatedByGeometry(engine);
      verifyNonFiniteCoordinatesRejected(engine);
      verifyValidRangeAndUncollectedCoordsAllowed(engine);
    } finally {
      if (prevEnforce == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      }
      deleteRecursively(resourceRoot);
    }
    System.out.println("STAGE_TARGET_DAMAGE_RANGE_GUARD passed=true checks=" + checks);
  }

  private static void verifyDefaultOutOfRangeBlocked(DamageFormulaEngine engine) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newCombatSession(channel, engine, "inv02-default-range");
      StageCombatState room = session.stageRoom().combat();
      seedAuthoritativePlayerPose(session, room, 10f, 0f, 10f);
      session.lootPosition(BOSS_SERIAL, new float[] {99999f, 0f, 99999f});

      List<Packet> emitted = new ArrayList<>();
      byte[] payload = hitReportPayload(BOSS_SERIAL, PLAYER_SERIAL);
      int applied =
          CombatHandler.onHitReport(session, payload, (op, body) -> emitted.add(new Packet(op, body)));

      require(applied == 0, "INV-02 out-of-range hit must be rejected under default config");
      require(room.roster.monsterHp(BOSS_SERIAL) == BOSS_MAX_HP, "Boss HP must remain unchanged");
      assertOnlyCorrectiveHpEmitted(emitted, BOSS_SERIAL, BOSS_MAX_HP, PLAYER_SERIAL);
      require(room.casts.exGauge(CHAR_ID) == 0.0, "EX gauge must not charge on rejected hit");
      require(
          !StageTargetDamage.canDamageMonster(room, session, BOSS_SERIAL, PLAYER_SERIAL, 50.0),
          "canDamageMonster must return false when out of range");
      require(
          StageTargetDamage.damageTarget(room, session, BOSS_SERIAL, PLAYER_SERIAL, 50.0) == -1.0,
          "Direct damageTarget must return -1.0 when out of range");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifySpoofedScenePositionDefeatedByGeometry(DamageFormulaEngine engine) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newCombatSession(channel, engine, "spoofed-scene-pos");
      StageCombatState room = session.stageRoom().combat();
      seedAuthoritativePlayerPose(session, room, 10f, 0f, 10f);
      require(
          room.geometry.latestAcceptedPosition(System.nanoTime(), 30_000_000_000L) != null,
          "room.geometry must hold accepted authoritative player pose");

      // Client spoofs scenePosition close to Boss while authoritative geometry stays at (10, 0, 10).
      session.scenePosition(new float[] {99990f, 0f, 99990f});
      session.lootPosition(BOSS_SERIAL, new float[] {99999f, 0f, 99999f});

      List<Packet> emitted = new ArrayList<>();
      byte[] payload = hitReportPayload(BOSS_SERIAL, PLAYER_SERIAL);
      int applied =
          CombatHandler.onHitReport(session, payload, (op, body) -> emitted.add(new Packet(op, body)));

      require(applied == 0, "Spoofed scenePosition must not bypass authoritative geometry range");
      require(room.roster.monsterHp(BOSS_SERIAL) == BOSS_MAX_HP, "Boss HP must remain unchanged on spoof");
      assertOnlyCorrectiveHpEmitted(emitted, BOSS_SERIAL, BOSS_MAX_HP, PLAYER_SERIAL);
      require(room.casts.exGauge(CHAR_ID) == 0.0, "EX gauge must remain 0 on spoofed hit");
      require(
          !StageTargetDamage.canDamageMonster(room, session, BOSS_SERIAL, PLAYER_SERIAL, 50.0),
          "canDamageMonster must reject spoofed scenePosition");
      require(
          StageTargetDamage.damageTarget(room, session, BOSS_SERIAL, PLAYER_SERIAL, 50.0) == -1.0,
          "damageTarget must reject spoofed scenePosition");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyNonFiniteCoordinatesRejected(DamageFormulaEngine engine) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newCombatSession(channel, engine, "non-finite-coords");
      StageCombatState room = session.stageRoom().combat();
      seedAuthoritativePlayerPose(session, room, 10f, 0f, 10f);
      byte[] payload = hitReportPayload(BOSS_SERIAL, PLAYER_SERIAL);

      session.lootPosition(BOSS_SERIAL, new float[] {Float.NaN, 0f, 10f});
      require(
          !StageTargetDamage.canDamageMonster(room, session, BOSS_SERIAL, PLAYER_SERIAL, 50.0),
          "canDamageMonster must reject NaN target coordinate");
      require(
          StageTargetDamage.damageTarget(room, session, BOSS_SERIAL, PLAYER_SERIAL, 50.0) == -1.0,
          "NaN target coordinate must fail-closed with -1.0");
      require(
          CombatHandler.onHitReport(session, payload, (op, body) -> {}) == 0,
          "NaN target coordinate must reject onHitReport");
      require(room.roster.monsterHp(BOSS_SERIAL) == BOSS_MAX_HP, "Boss HP unchanged on NaN");

      session.lootPosition(BOSS_SERIAL, new float[] {Float.POSITIVE_INFINITY, 0f, 10f});
      require(
          !StageTargetDamage.canDamageMonster(room, session, BOSS_SERIAL, PLAYER_SERIAL, 50.0),
          "canDamageMonster must reject Infinity target coordinate");
      require(
          StageTargetDamage.damageTarget(room, session, BOSS_SERIAL, PLAYER_SERIAL, 50.0) == -1.0,
          "Infinity target coordinate must fail-closed with -1.0");
      require(
          CombatHandler.onHitReport(session, payload, (op, body) -> {}) == 0,
          "Infinity target coordinate must reject onHitReport");
      require(room.roster.monsterHp(BOSS_SERIAL) == BOSS_MAX_HP, "Boss HP unchanged on Infinity");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyValidRangeAndUncollectedCoordsAllowed(DamageFormulaEngine engine) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      // Valid close-range combat succeeds when authoritative player pose and target position exist.
      Session closeSession = newCombatSession(channel, engine, "valid-close-range");
      StageCombatState closeRoom = closeSession.stageRoom().combat();
      seedAuthoritativePlayerPose(closeSession, closeRoom, 10f, 0f, 10f);
      closeSession.lootPosition(BOSS_SERIAL, new float[] {100f, 0f, 10f});
      require(
          StageTargetDamage.canDamageMonster(closeRoom, closeSession, BOSS_SERIAL, PLAYER_SERIAL, 50.0),
          "canDamageMonster must allow valid close-range hit without consuming guard");

      List<Integer> emitted = new ArrayList<>();
      int applied =
          CombatHandler.onHitReport(
              closeSession, hitReportPayload(BOSS_SERIAL, PLAYER_SERIAL), (op, body) -> emitted.add(op));
      require(applied == 1, "Valid close-range hit must be applied");
      require(closeRoom.roster.monsterHp(BOSS_SERIAL) < BOSS_MAX_HP, "Boss HP must decrease on valid hit");
      require(emitted.contains(59254), "ChangeHpResult (59254) must be emitted on valid hit");
      require(closeRoom.casts.exGauge(CHAR_ID) > 0.0, "EX gauge must charge on valid hit");

      // Direct StageTargetDamage without initialized coordinates remains compatible.
      Session uncollectedSession = newCombatSession(channel, engine, "uncollected-coords");
      StageCombatState uncollectedRoom = uncollectedSession.stageRoom().combat();
      require(
          StageTargetDamage.canDamageMonster(
              uncollectedRoom, uncollectedSession, BOSS_SERIAL, PLAYER_SERIAL, 100.0),
          "canDamageMonster must remain compatible with uncollected null coordinates");
      double remaining =
          StageTargetDamage.damageTarget(uncollectedRoom, uncollectedSession, BOSS_SERIAL, PLAYER_SERIAL, 100.0);
      require(remaining == BOSS_MAX_HP - 100.0, "Uncollected null coordinates must remain compatible");

      // StageProjectileContact.onHitReport is fail-closed when authoritative geometry is missing.
      Session missingGeometrySession = newCombatSession(channel, engine, "missing-geometry");
      int missingGeometryApplied =
          CombatHandler.onHitReport(
              missingGeometrySession, hitReportPayload(BOSS_SERIAL, PLAYER_SERIAL), (op, body) -> {});
      require(
          missingGeometryApplied == 0,
          "onHitReport without authoritative player geometry must fail-closed");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void seedAuthoritativePlayerPose(
      Session session, StageCombatState room, float x, float y, float z) {
    session.identityFrameSent(true);
    session.scenePosition(new float[] {x, y, z});
    session.sceneDirection(new float[] {1f, 0f, 0f});
    Packet movePacket = new Packet(OP_SIMPLE_ACTOR_POS, simpleActorPosBody(PLAYER_SERIAL, x, y, z));
    room.observeMotion(session, movePacket);
    room.observeMotion(session, movePacket);
  }

  private static void assertOnlyCorrectiveHpEmitted(
      List<Packet> emitted, int targetSerial, double expectedHp, int attackerSerial) {
    byte[] expectedCorrective =
        StageCombatWire.buildChangeHpResult(targetSerial, expectedHp, true, false, attackerSerial);
    for (Packet packet : emitted) {
      require(
          packet.opcode() == 59254 && Arrays.equals(packet.body(), expectedCorrective),
          "Only unchanged corrective HP packet may be emitted on rejection");
    }
  }

  private static Session newCombatSession(
      EmbeddedChannel channel, DamageFormulaEngine engine, String sessionId) {
    Session session = new Session(sessionId, channel, Stage.GAME);
    session.characterId(CHAR_ID);
    session.playerSerial(PLAYER_SERIAL);
    session.actorStatusValues(
        Map.of(
            "MaxHp", 5000.0,
            "AttackPower", 1000.0,
            "HitRating", 1000.0,
            "CriticalRating", 100.0));
    session.combatPlayerHp(5000.0);

    StageCombatState room = session.stageRoom().combat();
    room.setCurrentSector(session, "Sector01");
    room.roleLevel = 10;
    room.damageEngine = engine;
    DamageFormulaEngine.Actor bossActor =
        new DamageFormulaEngine.Actor(
            10,
            false,
            "BOSS",
            Map.of("MaxHp", BOSS_MAX_HP, "AttackPower", 50.0, "Armor", 10.0));
    room.roster.opponents.put(
        BOSS_SERIAL,
        new StageMonsterRoster.Opponent("TestBoss", new NpcCombatStatsResolver.Stats((long) BOSS_MAX_HP, bossActor)));
    room.roster.namesBySerial.put(BOSS_SERIAL, "TestBoss");
    room.monsterHealth.setMaximum(BOSS_SERIAL, BOSS_MAX_HP);
    room.roster.monsterHp(BOSS_SERIAL, BOSS_MAX_HP);
    return session;
  }

  private static byte[] hitReportPayload(int targetSerial, int attackerSerial) {
    byte[] payload = new byte[8 + 109 + 3];
    ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(0, StageCombatState.HIT_MAGIC);
    buf.putInt(4, 1);
    buf.putInt(8 + 8, targetSerial);
    buf.putInt(8 + 12, attackerSerial);
    return payload;
  }

  private static byte[] simpleActorPosBody(int serial, float x, float y, float z) {
    byte[] body = new byte[20];
    ByteBuffer buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(0, serial);
    buf.putFloat(4, x);
    buf.putFloat(8, y);
    buf.putFloat(12, z);
    buf.putInt(16, 0);
    return body;
  }

  private static Path prepareFormulaRoot(Path minimalResourceRoot) throws IOException {
    Path tempRoot = Files.createTempDirectory("stage-range-guard-res-");
    Path srcFormula = minimalResourceRoot.resolve("Common/Script/Formula");
    Path dstFormula = tempRoot.resolve("Common/Script/Formula");
    Files.createDirectories(dstFormula);
    Files.copy(srcFormula.resolve("NpcStatus.lua"), dstFormula.resolve("NpcStatus.lua"));
    Files.copy(
        srcFormula.resolve("RequiredValueTable.lua"), dstFormula.resolve("RequiredValueTable.lua"));
    Path stageDir = tempRoot.resolve("Common/Database/Stage");
    Files.createDirectories(stageDir);
    Files.writeString(stageDir.resolve("StageDifficultySettings.xml"), DIFFICULTY_XML);
    return tempRoot;
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  // best-effort temp cleanup
                }
              });
    }
  }

  private static void require(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
