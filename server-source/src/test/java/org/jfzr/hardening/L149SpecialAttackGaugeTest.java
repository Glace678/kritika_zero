/* 【模块职责】验证 SpecialAttackStateService 单账本排他扣能（DB 优先、内存兜底）与时间衰减感知觉醒能量读取。
 * 【上游入口与下游输出】独立命令行回归入口，直接驱动 SpecialAttackStateService.handle 与 Phase8GameplayRouter 校验双轨账本与衰减准入。
 * 【线程模型与不变量】单线程临时 SQLite 库隔离执行；单次特殊攻击仅扣减单一账本 100 点，衰减后不足 100 必拒且不改账本。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 SpecialAttackStateService 能量准入、扣减策略或衰减读取后重新运行本测试。
 */

package org.jfzr.hardening;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.feature.SpecialAttackStateService.SessionSnapshot;
import org.jfzr.feature.SpecialAttackStateService.State;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;

public final class L149SpecialAttackGaugeTest {
  private static final int PLAYER_SERIAL = 7101;
  private static final int MONSTER_SERIAL = 42001;
  private static final String INSUFFICIENT_GAUGE = "insufficient special attack gauge";
  private static int assertions;

  private L149SpecialAttackGaugeTest() {}

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("l149-special-attack-gauge-");
    try (Database db = new Database(tmp.resolve("l149_gauge.db").toString())) {
      db.applySchema();
      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      try {
        verifyDualLedgerExclusiveDeduction(stateDao);
        verifyRuntimeOnlyLedgerDeduction(stateDao);
        verifyDecayAwareAdmissionAndRejection(stateDao);
        verifyLedgerBoundaries(stateDao);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
      System.out.println("PASS L149SpecialAttackGaugeTest assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmp)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void verifyDualLedgerExclusiveDeduction(P12WaveStateDao stateDao) {
    int charId = 14901;
    long t0 = 1_750_000_000_000L;
    Phase8GameplayRouter.clearAwakeningState(charId);
    try {
      Session session = boundSession(charId, "run-l149-dual");
      SpecialAttackStateService.setAwakened(stateDao, charId, true);
      SpecialAttackStateService.chargeGauge(stateDao, charId, 200, t0);
      Phase8GameplayRouter.setServerAwakeningGauge(charId, 150L);

      activate(stateDao, charId, session, t0);
      start(stateDao, charId, session, t0 + 500L);

      SessionSnapshot snap = SpecialAttackStateService.loadSnapshot(stateDao, charId, t0 + 500L);
      check(snap.state() == State.STARTED, "dual-ledger START transitions to STARTED");
      check(snap.gaugeValue() == 100, "dual-ledger DB gauge deducted 200 -> 100");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(charId, t0 + 500L) == 150L,
          "dual-ledger runtime gauge untouched at 150");
      check(snap.triggerCount() == 1, "dual-ledger trigger_count incremented once");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(charId);
    }
  }

  private static void verifyRuntimeOnlyLedgerDeduction(P12WaveStateDao stateDao) {
    int charId = 14902;
    long t0 = 1_750_001_000_000L;
    Phase8GameplayRouter.clearAwakeningState(charId);
    try {
      Session session = boundSession(charId, "run-l149-runtime");
      SpecialAttackStateService.setAwakened(stateDao, charId, true);
      SpecialAttackStateService.chargeGauge(stateDao, charId, 0, t0);
      Phase8GameplayRouter.setServerAwakeningGauge(charId, 150L);

      activate(stateDao, charId, session, t0);
      start(stateDao, charId, session, t0 + 500L);

      SessionSnapshot snap = SpecialAttackStateService.loadSnapshot(stateDao, charId, t0 + 500L);
      check(snap.state() == State.STARTED, "runtime-only START transitions to STARTED");
      check(snap.gaugeValue() == 0, "runtime-only DB gauge remains 0");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(charId, t0 + 500L) == 50L,
          "runtime-only gauge deducted 150 -> 50");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(charId);
    }
  }

  private static void verifyDecayAwareAdmissionAndRejection(P12WaveStateDao stateDao) {
    int charId = 14903;
    long t0 = 1_750_002_000_000L;
    Phase8GameplayRouter.clearAwakeningState(charId);
    try {
      Session session = boundSession(charId, "run-l149-decay");
      session.currentStage("Stage_L149");
      SpecialAttackStateService.setAwakened(stateDao, charId, true);
      SpecialAttackStateService.chargeGauge(stateDao, charId, 0, t0);

      // Enter awakening mode at t0 (15s linear decay window from 1000 -> 0).
      Phase8GameplayRouter.setServerAwakeningGauge(charId, 1000L);
      Phase8GameplayRouter.handleDeadlySkillMode(
          null, session, buildDeadlyModePacket(PLAYER_SERIAL, 1, 1000L, 1L, 1000L, 1000L), t0);
      // Set raw gaugePoint=150 while modeActive remains true to prove 1-arg read would bypass decay.
      Phase8GameplayRouter.setServerAwakeningGauge(charId, 150L);

      long tDecayedBelowThreshold = t0 + 14_000L;
      check(
          Phase8GameplayRouter.serverAwakeningGauge(charId) == 150L,
          "raw 1-arg gauge is 150 before decay evaluation");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(charId, tDecayedBelowThreshold) < 100L,
          "2-arg decay-aware gauge at t0+14s drops below 100");
      expectRejected(
          stateDao,
          charId,
          session,
          P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE,
          tDecayedBelowThreshold,
          INSUFFICIENT_GAUGE,
          "ACTIVATE rejected when decayed runtime gauge drops below 100");

      // Also verify standard awakening mode past full 15s decay window (gaugePoint=0).
      Phase8GameplayRouter.clearAwakeningState(charId);
      Phase8GameplayRouter.setServerAwakeningGauge(charId, 1000L);
      Phase8GameplayRouter.handleDeadlySkillMode(
          null, session, buildDeadlyModePacket(PLAYER_SERIAL, 1, 1000L, 1L, 1000L, 1000L), t0);
      long tPastWindow = t0 + Phase8GameplayRouter.AWAKENING_MODE_DURATION_MS + 1_000L;
      check(
          Phase8GameplayRouter.serverAwakeningGauge(charId, tPastWindow) == 0L,
          "2-arg decay-aware gauge after decay window is 0");
      expectRejected(
          stateDao,
          charId,
          session,
          P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE,
          tPastWindow,
          INSUFFICIENT_GAUGE,
          "ACTIVATE rejected after awakening decay window expires");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(charId);
    }
  }

  private static void verifyLedgerBoundaries(P12WaveStateDao stateDao) {
    long t0 = 1_750_003_000_000L;

    // 1) dbGauge=100 (exact threshold), runtimeGauge=150 -> consumes DB only (0, 150)
    int charExactDb = 14904;
    Phase8GameplayRouter.clearAwakeningState(charExactDb);
    try {
      Session session = boundSession(charExactDb, "run-l149-b1");
      SpecialAttackStateService.setAwakened(stateDao, charExactDb, true);
      SpecialAttackStateService.chargeGauge(stateDao, charExactDb, 100, t0);
      Phase8GameplayRouter.setServerAwakeningGauge(charExactDb, 150L);
      activate(stateDao, charExactDb, session, t0);
      start(stateDao, charExactDb, session, t0 + 200L);
      SessionSnapshot snap = SpecialAttackStateService.loadSnapshot(stateDao, charExactDb, t0 + 200L);
      check(snap.gaugeValue() == 0, "exact DB=100 boundary consumes DB to 0");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(charExactDb, t0 + 200L) == 150L,
          "exact DB=100 boundary preserves runtime gauge 150");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(charExactDb);
    }

    // 2) dbGauge=99 (below threshold), runtimeGauge=150 -> preserves DB=99, consumes runtime to 50
    int charSubDb = 14905;
    Phase8GameplayRouter.clearAwakeningState(charSubDb);
    try {
      Session session = boundSession(charSubDb, "run-l149-b2");
      SpecialAttackStateService.setAwakened(stateDao, charSubDb, true);
      SpecialAttackStateService.chargeGauge(stateDao, charSubDb, 99, t0);
      Phase8GameplayRouter.setServerAwakeningGauge(charSubDb, 150L);
      activate(stateDao, charSubDb, session, t0);
      start(stateDao, charSubDb, session, t0 + 200L);
      SessionSnapshot snap = SpecialAttackStateService.loadSnapshot(stateDao, charSubDb, t0 + 200L);
      check(snap.gaugeValue() == 99, "DB=99 fallback preserves DB gauge at 99");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(charSubDb, t0 + 200L) == 50L,
          "DB=99 fallback consumes runtime gauge 150 -> 50");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(charSubDb);
    }

    // 3) dbGauge=0, runtimeGauge=100 (exact threshold) -> consumes runtime to 0
    int charExactRuntime = 14906;
    Phase8GameplayRouter.clearAwakeningState(charExactRuntime);
    try {
      Session session = boundSession(charExactRuntime, "run-l149-b3");
      SpecialAttackStateService.setAwakened(stateDao, charExactRuntime, true);
      SpecialAttackStateService.chargeGauge(stateDao, charExactRuntime, 0, t0);
      Phase8GameplayRouter.setServerAwakeningGauge(charExactRuntime, 100L);
      activate(stateDao, charExactRuntime, session, t0);
      start(stateDao, charExactRuntime, session, t0 + 200L);
      SessionSnapshot snap =
          SpecialAttackStateService.loadSnapshot(stateDao, charExactRuntime, t0 + 200L);
      check(snap.gaugeValue() == 0, "exact runtime=100 keeps DB gauge at 0");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(charExactRuntime, t0 + 200L) == 0L,
          "exact runtime=100 consumes runtime gauge to 0");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(charExactRuntime);
    }

    // 4) dbGauge=99, runtimeGauge=99 -> neither reaches 100, rejected without mutation
    int charBothLow = 14907;
    Phase8GameplayRouter.clearAwakeningState(charBothLow);
    try {
      Session session = boundSession(charBothLow, "run-l149-b4");
      SpecialAttackStateService.setAwakened(stateDao, charBothLow, true);
      SpecialAttackStateService.chargeGauge(stateDao, charBothLow, 99, t0);
      Phase8GameplayRouter.setServerAwakeningGauge(charBothLow, 99L);
      expectRejected(
          stateDao,
          charBothLow,
          session,
          P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE,
          t0,
          INSUFFICIENT_GAUGE,
          "db=99 and runtime=99 rejected on ACTIVATE");
      SessionSnapshot snap = SpecialAttackStateService.loadSnapshot(stateDao, charBothLow, t0);
      check(snap.gaugeValue() == 99, "rejected ACTIVATE preserves DB gauge 99");
      check(
          Phase8GameplayRouter.serverAwakeningGauge(charBothLow, t0) == 99L,
          "rejected ACTIVATE preserves runtime gauge 99");
    } finally {
      Phase8GameplayRouter.clearAwakeningState(charBothLow);
    }
  }

  private static void activate(
      P12WaveStateDao stateDao, int charId, Session session, long nowMs) {
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_ACTIVATE, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        nowMs);
  }

  private static void start(
      P12WaveStateDao stateDao, int charId, Session session, long nowMs) {
    SpecialAttackStateService.handle(
        stateDao,
        charId,
        session,
        new Packet(P12ProgressionMiscService.OP_SPECIAL_ATTACK_START, u32(MONSTER_SERIAL)),
        new LinkedHashMap<>(),
        nowMs);
  }

  private static void expectRejected(
      P12WaveStateDao stateDao,
      int charId,
      Session session,
      int opcode,
      long nowMs,
      String expectedReason,
      String context) {
    try {
      SpecialAttackStateService.handle(
          stateDao,
          charId,
          session,
          new Packet(opcode, u32(MONSTER_SERIAL)),
          new LinkedHashMap<>(),
          nowMs);
      throw new AssertionError("Expected BusinessRejectionException: " + context);
    } catch (BusinessRejectionException expected) {
      check(
          expectedReason.equals(expected.getMessage()),
          context + " (actual=" + expected.getMessage() + ")");
    }
  }

  private static Session boundSession(int characterId, String runId) {
    Session session = new Session("l149-sa-" + characterId, null, null);
    session.characterId(characterId);
    session.account("L149Tester" + characterId);
    session.playerSerial(PLAYER_SERIAL);
    session.villageEntry(false);
    session.dungeonRunId(runId);
    session.combatPlayerHp(1000.0);
    byte[] identityFrame =
        ByteBuffer.allocate(8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0)
            .putInt(PLAYER_SERIAL)
            .array();
    session.stageRoom().combat().noteFrame(session, 0, 0x1DD9, identityFrame);
    WaveSpawner.WaveNpc npc =
        new WaveSpawner.WaveNpc(
            "GoblinFrontier_Soldier", 1, 0, 0, 0, 1, 1, "", 1, 1, 1, 10_000L);
    byte[] spawnFrame = WaveSpawner.buildCreateNpc(npc, MONSTER_SERIAL, PLAYER_SERIAL);
    session.stageRoom().combat().noteFrame(session, 1, 0x6D54, spawnFrame);
    return session;
  }

  private static Packet buildDeadlyModePacket(
      int serial, int activated, long fullGauge, long gaugeIndex, long point, long maxPoint) {
    byte[] payload =
        new PacketWriter()
            .u32(serial)
            .u8(activated)
            .u16(OpcodeHash.hash16("GaugeData"))
            .u16(OpcodeHash.hash16("Apple::GaugeData"))
            .u32(fullGauge)
            .u32(gaugeIndex)
            .u32(point)
            .u32(maxPoint)
            .toByteArray();
    byte[] body = java.util.Arrays.copyOf(payload, payload.length + 3);
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x4DF6, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return new Packet(0x4DF6, body);
  }

  private static byte[] u32(int value) {
    return new PacketWriter().u32(value).toByteArray();
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }
}
