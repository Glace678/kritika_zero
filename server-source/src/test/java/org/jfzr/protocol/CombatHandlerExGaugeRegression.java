/* 【模块职责】回归验证 CombatHandler.onHitReport 仅按玩家打怪有效非 EX 命中单次充能 EX 与服务端觉醒槽。
 * 【上游入口与下游输出】直接调用 CombatHandler.onHitReport，校验 0xE776 下发、SkillCast.exGauge 与 Phase8GameplayRouter.serverAwakeningGauge 增量。
 * 【线程模型与不变量】使用单内嵌频道与临时最小公式夹具，不依赖外部静态资源或数据库；结束后清理临时目录。
 * 【安全修改指南】验证命令：在 server-source 目录构建后运行 org.jfzr.protocol.CombatHandlerExGaugeRegression。
 */

package org.jfzr.protocol;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.SkillCast;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class CombatHandlerExGaugeRegression {
  private static final int CHARACTER_ID = 101;
  private static final int PLAYER_SERIAL = 1001;
  private static final int MONSTER_SERIAL = 2001;
  private static final int UNSETTLED_MONSTER_SERIAL = 2002;
  private static final double PLAYER_MAX_HP = 10000.0;
  private static final double MONSTER_MAX_HP = 50000.0;
  private static final int OPCODE_CHANGE_HP = 59254;
  private static final long AWAKENING_PER_HIT = 10L;
  private static final double EPS = 1e-9;

  public static void main(String[] args) throws Exception {
    Path resourceRoot = createMinimalFormulaRoot();
    try {
      FormulaTables tables = FormulaTables.load(resourceRoot);
      verifyMonsterHitsPlayerDoesNotChargeEx(tables);
      verifyPlayerHitsMonsterChargesEx(tables);
      verifyMixedPacketChargesOnlyPlayerHits(tables);
      verifyUnsettledExContactClampsNonExHitsSafely(tables);
      verifyCorrectiveHpFrameAndNullEmitGuards(tables);
      System.out.println(
          "COMBAT_HANDLER_EX_GAUGE_REGRESSION passed=true scenarios=5");
    } finally {
      deleteRecursively(resourceRoot);
    }
  }

  private static void verifyMonsterHitsPlayerDoesNotChargeEx(FormulaTables tables) {
    Fixture fixture = createFixture(tables);
    try {
      long wakeBefore = Phase8GameplayRouter.serverAwakeningGauge(CHARACTER_ID);
      List<Integer> opcodes = new ArrayList<>();
      byte[] payload = buildHitReportPayload(new int[][] {{PLAYER_SERIAL, MONSTER_SERIAL}});
      int applied =
          CombatHandler.onHitReport(
              fixture.session, payload, (opcode, body) -> opcodes.add(opcode));
      long wakeDelta = Phase8GameplayRouter.serverAwakeningGauge(CHARACTER_ID) - wakeBefore;

      require(applied == 1, "纯怪物打玩家应结算 1 次命中，实际=" + applied);
      require(
          fixture.session.combatPlayerHp() < PLAYER_MAX_HP,
          "纯怪物打玩家应正常扣减玩家血量，当前=" + fixture.session.combatPlayerHp());
      require(
          Math.abs(fixture.room.casts.exGauge(CHARACTER_ID)) < EPS,
          "纯怪物打玩家不得增加 EX 能量，实际=" + fixture.room.casts.exGauge(CHARACTER_ID));
      require(wakeDelta == 0L, "纯怪物打玩家不得增加觉醒槽，实际=" + wakeDelta);
      require(opcodes.contains(OPCODE_CHANGE_HP), "应正常转发 0xE776 扣血帧");
    } finally {
      fixture.close();
    }
  }

  private static void verifyPlayerHitsMonsterChargesEx(FormulaTables tables) {
    Fixture fixture = createFixture(tables);
    try {
      long wakeBefore = Phase8GameplayRouter.serverAwakeningGauge(CHARACTER_ID);
      List<Integer> opcodes = new ArrayList<>();
      byte[] payload = buildHitReportPayload(new int[][] {{MONSTER_SERIAL, PLAYER_SERIAL}});
      int applied =
          CombatHandler.onHitReport(
              fixture.session, payload, (opcode, body) -> opcodes.add(opcode));
      long wakeDelta = Phase8GameplayRouter.serverAwakeningGauge(CHARACTER_ID) - wakeBefore;

      require(applied == 1, "纯玩家打怪应结算 1 次命中，实际=" + applied);
      require(
          fixture.room.monsterHp(MONSTER_SERIAL) < MONSTER_MAX_HP,
          "纯玩家打怪应正常扣减怪物血量，当前=" + fixture.room.monsterHp(MONSTER_SERIAL));
      require(
          Math.abs(fixture.room.casts.exGauge(CHARACTER_ID) - SkillCast.EX_GAUGE_PER_HIT) < EPS,
          "纯玩家非 EX 打怪应严格单次充能 +10.0，实际=" + fixture.room.casts.exGauge(CHARACTER_ID));
      require(wakeDelta == AWAKENING_PER_HIT, "纯玩家非 EX 打怪应严格单次充能觉醒槽 +10，实际=" + wakeDelta);
      require(opcodes.contains(OPCODE_CHANGE_HP), "应正常转发 0xE776 扣血帧");
    } finally {
      fixture.close();
    }
  }

  private static void verifyMixedPacketChargesOnlyPlayerHits(FormulaTables tables) {
    Fixture fixture = createFixture(tables);
    try {
      long wakeBefore = Phase8GameplayRouter.serverAwakeningGauge(CHARACTER_ID);
      List<Integer> changeHpTargets = new ArrayList<>();
      byte[] payload =
          buildHitReportPayload(
              new int[][] {
                {MONSTER_SERIAL, PLAYER_SERIAL},
                {PLAYER_SERIAL, MONSTER_SERIAL}
              });
      int applied =
          CombatHandler.onHitReport(
              fixture.session,
              payload,
              (opcode, body) -> {
                if (opcode == OPCODE_CHANGE_HP) {
                  changeHpTargets.add(StageCombatWire.readU32(body, 0));
                }
              });
      long wakeDelta = Phase8GameplayRouter.serverAwakeningGauge(CHARACTER_ID) - wakeBefore;

      require(applied == 2, "同包混合双方向命中应结算 2 次，实际=" + applied);
      require(
          fixture.room.monsterHp(MONSTER_SERIAL) < MONSTER_MAX_HP
              && fixture.session.combatPlayerHp() < PLAYER_MAX_HP,
          "同包混合双方向命中应同时结算怪物与玩家扣血");
      require(
          Math.abs(fixture.room.casts.exGauge(CHARACTER_ID) - SkillCast.EX_GAUGE_PER_HIT) < EPS,
          "同包混合仅玩家打怪 1 次应充能 +10.0，实际=" + fixture.room.casts.exGauge(CHARACTER_ID));
      require(wakeDelta == AWAKENING_PER_HIT, "同包混合仅玩家打怪 1 次应充能觉醒槽 +10，实际=" + wakeDelta);
      require(
          changeHpTargets.equals(List.of(MONSTER_SERIAL, PLAYER_SERIAL)),
          "包装回调必须保持原有下发帧顺序，实际=" + changeHpTargets);
    } finally {
      fixture.close();
    }
  }

  private static void verifyUnsettledExContactClampsNonExHitsSafely(FormulaTables tables)
      throws Exception {
    Fixture fixture = createFixture(tables);
    try {
      fixture.room.casts.chargeExGauge(CHARACTER_ID, 30.0);
      armExCastWindow(fixture.room.casts, 2);

      // 场景 4a：EX 接触被消费但目标血量未初始化导致 appliedHits == 0，不抛异常且不倒扣能量。
      long exBeforeZero = fixture.room.casts.exContactsTaken();
      long wakeBeforeZero = Phase8GameplayRouter.serverAwakeningGauge(CHARACTER_ID);
      byte[] unsettledOnly =
          buildHitReportPayload(new int[][] {{UNSETTLED_MONSTER_SERIAL, PLAYER_SERIAL}});
      int appliedZero = CombatHandler.onHitReport(fixture.session, unsettledOnly, null);
      long wakeDeltaZero = Phase8GameplayRouter.serverAwakeningGauge(CHARACTER_ID) - wakeBeforeZero;
      require(appliedZero == 0, "未结算目标应返回 appliedHits == 0，实际=" + appliedZero);
      require(
          fixture.room.casts.exContactsTaken() == exBeforeZero + 1,
          "上游应在校验/结算前消费 1 次 EX 接触");
      require(
          Math.abs(fixture.room.casts.exGauge(CHARACTER_ID) - 30.0) < EPS,
          "appliedHits == 0 时已有 EX 能量不得倒扣，实际="
              + fixture.room.casts.exGauge(CHARACTER_ID));
      require(wakeDeltaZero == 0L, "未结算 EX 接触不得增加觉醒槽，实际=" + wakeDeltaZero);

      // 场景 4b：同包内 1 次未结算 EX 接触 + 1 次怪物打玩家（appliedHits == 1, settledPlayerHits == 0 < exHits == 1）。
      long exBeforeMixed = fixture.room.casts.exContactsTaken();
      long wakeBeforeMixed = Phase8GameplayRouter.serverAwakeningGauge(CHARACTER_ID);
      byte[] unsettledPlusMonsterHit =
          buildHitReportPayload(
              new int[][] {
                {UNSETTLED_MONSTER_SERIAL, PLAYER_SERIAL},
                {PLAYER_SERIAL, MONSTER_SERIAL}
              });
      int appliedMixed = CombatHandler.onHitReport(fixture.session, unsettledPlusMonsterHit, null);
      long wakeDeltaMixed =
          Phase8GameplayRouter.serverAwakeningGauge(CHARACTER_ID) - wakeBeforeMixed;
      require(appliedMixed == 1, "同包怪物受击应结算 1 次，实际=" + appliedMixed);
      require(
          fixture.room.casts.exContactsTaken() == exBeforeMixed + 1,
          "同包内应再消费 1 次 EX 接触");
      require(
          Math.abs(fixture.room.casts.exGauge(CHARACTER_ID) - 30.0) < EPS,
          "settledPlayerHits < exHits 时 nonExHits 必须归零且不倒扣能量，实际="
              + fixture.room.casts.exGauge(CHARACTER_ID));
      require(wakeDeltaMixed == 0L, "同包未结算 EX 接触加怪物受击不得增加觉醒槽，实际=" + wakeDeltaMixed);
    } finally {
      fixture.close();
    }
  }

  private static void verifyCorrectiveHpFrameAndNullEmitGuards(FormulaTables tables)
      throws Exception {
    verifyGeometryRejectEmitsCorrectiveFrameWithoutCharge(tables);
    verifyNullEmitChargesOnceSafely(tables);
    verifyExSkillHitDoesNotChargeGauges(tables);
  }

  private static void verifyGeometryRejectEmitsCorrectiveFrameWithoutCharge(FormulaTables tables) {
    Fixture fixture = createFixture(tables, false);
    try {
      long wakeBefore = Phase8GameplayRouter.serverAwakeningGauge(CHARACTER_ID);
      List<byte[]> correctiveBodies = new ArrayList<>();
      byte[] payload = buildHitReportPayload(new int[][] {{MONSTER_SERIAL, PLAYER_SERIAL}});
      int applied =
          CombatHandler.onHitReport(
              fixture.session,
              payload,
              (opcode, body) -> {
                if (opcode == OPCODE_CHANGE_HP) {
                  correctiveBodies.add(body);
                }
              });
      long wakeDelta = Phase8GameplayRouter.serverAwakeningGauge(CHARACTER_ID) - wakeBefore;

      require(applied == 0, "缺位置几何拒绝应返回 applied == 0，实际=" + applied);
      require(correctiveBodies.size() == 1, "几何拒绝应下发 1 条纠偏 0xE776 帧，实际=" + correctiveBodies.size());
      require(correctiveBodies.get(0)[13] == 0, "纠偏 0xE776 帧必须设置 showUi=false");
      require(
          Math.abs(fixture.room.casts.exGauge(CHARACTER_ID)) < EPS,
          "几何拒绝不得增加 EX 能量，实际=" + fixture.room.casts.exGauge(CHARACTER_ID));
      require(wakeDelta == 0L, "几何拒绝不得增加觉醒槽，实际=" + wakeDelta);
    } finally {
      fixture.close();
    }
  }

  private static void verifyNullEmitChargesOnceSafely(FormulaTables tables) {
    Fixture fixture = createFixture(tables);
    try {
      long wakeBefore = Phase8GameplayRouter.serverAwakeningGauge(CHARACTER_ID);
      byte[] payload = buildHitReportPayload(new int[][] {{MONSTER_SERIAL, PLAYER_SERIAL}});
      int applied = CombatHandler.onHitReport(fixture.session, payload, null);
      long wakeDelta = Phase8GameplayRouter.serverAwakeningGauge(CHARACTER_ID) - wakeBefore;

      require(applied == 1, "emit == null 合法玩家打怪应结算 1 次，实际=" + applied);
      require(
          Math.abs(fixture.room.casts.exGauge(CHARACTER_ID) - SkillCast.EX_GAUGE_PER_HIT) < EPS,
          "emit == null 合法玩家打怪应严格充能 +10.0，实际=" + fixture.room.casts.exGauge(CHARACTER_ID));
      require(wakeDelta == AWAKENING_PER_HIT, "emit == null 合法玩家打怪应严格充能觉醒槽 +10，实际=" + wakeDelta);
    } finally {
      fixture.close();
    }
  }

  private static void verifyExSkillHitDoesNotChargeGauges(FormulaTables tables) throws Exception {
    Fixture fixture = createFixture(tables);
    try {
      armExCastWindow(fixture.room.casts, 1);
      long exContactsBefore = fixture.room.casts.exContactsTaken();
      long wakeBefore = Phase8GameplayRouter.serverAwakeningGauge(CHARACTER_ID);
      List<Integer> opcodes = new ArrayList<>();
      byte[] payload = buildHitReportPayload(new int[][] {{MONSTER_SERIAL, PLAYER_SERIAL}});
      int applied =
          CombatHandler.onHitReport(
              fixture.session, payload, (opcode, body) -> opcodes.add(opcode));
      long wakeDelta = Phase8GameplayRouter.serverAwakeningGauge(CHARACTER_ID) - wakeBefore;

      require(applied == 1, "EX 技能合法打怪应结算 1 次，实际=" + applied);
      require(
          fixture.room.casts.exContactsTaken() == exContactsBefore + 1,
          "EX 技能合法打怪应消费 1 次 EX 接触");
      require(
          Math.abs(fixture.room.casts.exGauge(CHARACTER_ID)) < EPS,
          "EX 技能命中不得增加 EX 能量，实际=" + fixture.room.casts.exGauge(CHARACTER_ID));
      require(wakeDelta == 0L, "EX 技能命中不得增加觉醒槽，实际=" + wakeDelta);
      require(opcodes.contains(OPCODE_CHANGE_HP), "EX 技能命中应正常转发 0xE776 扣血帧");
    } finally {
      fixture.close();
    }
  }

  private static Fixture createFixture(FormulaTables tables) {
    return createFixture(tables, true);
  }

  private static Fixture createFixture(FormulaTables tables, boolean observePosition) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("combat-ex-gauge-regression", channel, Stage.GAME);
    float[] playerPos = new float[] {10.0f, 0.0f, 0.0f};
    session.characterId(CHARACTER_ID);
    session.playerSerial(PLAYER_SERIAL);
    session.villageEntry(false);
    session.identityFrameSent(true);
    session.scenePosition(playerPos);
    session.sceneDirection(new float[] {1.0f, 0.0f, 0.0f});
    session.lootPosition(MONSTER_SERIAL, new float[] {100.0f, 0.0f, 0.0f});
    session.lootPosition(UNSETTLED_MONSTER_SERIAL, new float[] {100.0f, 0.0f, 0.0f});
    session.actorStatusValues(
        Map.of(
            "MaxHp", PLAYER_MAX_HP,
            "AttackPower", 1000.0,
            "HitRating", 1000.0,
            "CriticalRating", 0.0,
            "Armor", 0.0));
    session.combatPlayerHp(PLAYER_MAX_HP);

    StageCombatState room = session.stageRoom().combat();
    room.roleLevel = 1;
    room.damageEngine = new DamageFormulaEngine(tables);
    if (observePosition) {
      long now = System.nanoTime();
      Packet p1 =
          new Packet(
              P12CombatReports.OP_POSITION_SYNC, positionSyncBody(PLAYER_SERIAL, playerPos, 1000));
      Packet p2 =
          new Packet(
              P12CombatReports.OP_POSITION_SYNC, positionSyncBody(PLAYER_SERIAL, playerPos, 1050));
      room.geometry.observe(session, p1, now - 50_000_000L);
      room.geometry.observe(session, p2, now);
    }

    DamageFormulaEngine.Actor monsterActor =
        new DamageFormulaEngine.Actor(
            1,
            false,
            "NORMAL",
            Map.of(
                "MaxHp", MONSTER_MAX_HP,
                "AttackPower", 500.0,
                "HitRating", 1000.0,
                "Armor", 0.0));
    NpcCombatStatsResolver.Stats monsterStats =
        new NpcCombatStatsResolver.Stats((long) MONSTER_MAX_HP, monsterActor);
    room.roster.opponents.put(
        MONSTER_SERIAL, new StageMonsterRoster.Opponent("RegressionMob", monsterStats));
    room.monsterHp(MONSTER_SERIAL, MONSTER_MAX_HP);

    // 未设置血量上限与当前血量：用于触发 casts.take(now) 已消费 EX 接触但 damageTarget 返回 -1 的边界。
    room.roster.opponents.put(
        UNSETTLED_MONSTER_SERIAL,
        new StageMonsterRoster.Opponent("UnsettledMob", monsterStats));
    return new Fixture(channel, session, room);
  }

  private static byte[] positionSyncBody(int serial, float[] pos, int ts) {
    ByteBuffer buf = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(serial);
    buf.putFloat(pos[0]);
    buf.putFloat(pos[1]);
    buf.putFloat(pos[2]);
    buf.putInt(ts);
    return buf.array();
  }

  private static void armExCastWindow(SkillCast casts, int contactCount) throws Exception {
    List<SkillCast.Contact> contacts = new ArrayList<>();
    for (int i = 0; i < contactCount; i++) {
      contacts.add(new SkillCast.Contact(1.0, "", "", "EX_TEST_SKILL", 1L, i));
    }
    setField(casts, "activeCastConsumedEx", true);
    setField(casts, "contacts", List.copyOf(contacts));
    setField(casts, "next", 0);
    setField(casts, "until", System.nanoTime() + 60_000_000_000L);
    setField(casts, "nextEligible", 0L);
    setField(casts, "pulse", 0L);
  }

  private static void setField(Object target, String name, Object value) throws Exception {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }

  private static byte[] buildHitReportPayload(int[][] targetAndAttackerPairs) {
    int count = targetAndAttackerPairs.length;
    byte[] payload = new byte[8 + count * 109 + 3];
    writeU32(payload, 0, StageCombatState.HIT_MAGIC);
    writeU32(payload, 4, count);
    for (int i = 0; i < count; i++) {
      int hitOffset = 8 + i * 109;
      writeU32(payload, hitOffset + 8, targetAndAttackerPairs[i][0]);
      writeU32(payload, hitOffset + 12, targetAndAttackerPairs[i][1]);
    }
    return payload;
  }

  private static void writeU32(byte[] buf, int offset, int value) {
    buf[offset] = (byte) (value & 0xFF);
    buf[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    buf[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    buf[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  private static Path createMinimalFormulaRoot() throws IOException {
    Path root = Files.createTempDirectory("combat-ex-gauge-formula-");
    Path formulaDir = Files.createDirectories(root.resolve("Common/Script/Formula"));
    Path stageDir = Files.createDirectories(root.resolve("Common/Database/Stage"));
    Files.writeString(
        formulaDir.resolve("NpcStatus.lua"),
        "NpcStatus[\"MaxHp\"][1].Basis = 100.0;\n",
        StandardCharsets.ISO_8859_1);
    StringBuilder requiredTable = new StringBuilder();
    for (String kind :
        new String[] {
          "Armor", "HitRating", "EvadeRating", "CriticalRating", "EvadeCriticalRating"
        }) {
      requiredTable
          .append("Required").append(kind).append("List[1] = 100.0;\n")
          .append(kind).append("_BaseProbability = ").append("HitRating".equals(kind) ? "1.0" : "0.0").append(";\n")
          .append(kind).append("_DeltaPerValueDiff = 0.0;\n")
          .append(kind).append("_Min = 0.0;\n")
          .append(kind).append("_Max = 1.0;\n");
    }
    Files.writeString(
        formulaDir.resolve("RequiredValueTable.lua"),
        requiredTable.toString(),
        StandardCharsets.ISO_8859_1);
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<Root><StageDifficultySettings><item>"
            + "<Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate>"
            + "<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate>"
            + "</item></StageDifficultySettings></Root>\n",
        StandardCharsets.UTF_8);
    return root;
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  // 临时目录清理尽力而为，不遮蔽主测试结果。
                }
              });
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private record Fixture(EmbeddedChannel channel, Session session, StageCombatState room) {
    void close() {
      channel.finishAndReleaseAll();
    }
  }
}
