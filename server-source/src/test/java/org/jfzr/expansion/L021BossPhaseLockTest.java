/* 【模块职责】验证 L021 Boss 阶段原子锁血状态机与 7 项原版 S2C 推帧的逐字节编解码正确性。
 * 【上游入口与下游输出】独立运行无资产回归测试，校验锁血截断、单包 10 段防重入、无敌门控与破防窗口。
 * 【线程模型与不变量】纯内存单线程测试；断言阶段索引与位图单调不可回退且全 7 项 S2C 严格对表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 BossPhaseStateMachine 或 StageDynamicEventPushCodec 后必须重跑本套件。
 */

package org.jfzr.expansion;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jfzr.expansion.l021.BossPhaseStateMachine;
import org.jfzr.expansion.l021.BossPhaseStateMachine.BossPhaseSnapshot;
import org.jfzr.expansion.l021.BossPhaseStateMachine.BreakWindowDecision;
import org.jfzr.expansion.l021.BossPhaseStateMachine.DamageDecision;
import org.jfzr.expansion.l021.BossPhaseStateMachine.Outcome;
import org.jfzr.expansion.l021.BossPhaseStateMachine.PhaseConfig;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec.EnableWarpGateData;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec.RaidPatternBuffEntry;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec.RaidStageStateData;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec.SectorClearData;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec.StepLevelStageData;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12ConditionalS2cCodec.BuffDurationEntry;
import org.jfzr.protocol.P12ConditionalS2cCodec.ChangeBuffDurationData;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

public final class L021BossPhaseLockTest {
  private static final long SEC = 1_000_000_000L;

  private L021BossPhaseLockTest() {}

  public static void main(String[] args) {
    verifySingleBurstLocksAt70AndEmitsOrderedFrames();
    verifySinglePacketTenHitBurstDoesNotDoubleTrigger();
    verifyInvincibleWindowBlocksDamageAndNeverRegresses();
    verifySequentialPhasesAndHealReplayMonotonicity();
    verifyToughnessBreakWindowEmitsBuffAndStageState();
    verifyToughnessBreakRejectedDuringInvincibleWindow();
    verifyAllSevenS2cCodecsByteForByteAgainstCatalog();
    verifyRoomIsolationAndCustomThresholds();
    System.out.println("L021BossPhaseLockTest: all checks passed");
  }

  private static void verifySingleBurstLocksAt70AndEmitsOrderedFrames() {
    BossPhaseStateMachine machine = new BossPhaseStateMachine(1001L);
    long now = 10L * SEC;
    DamageDecision decision = machine.evaluateIncomingDamage(7001, 10_000.0D, 10_000.0D, 999_999.0D, now);

    assertEquals(Outcome.PHASE_LOCKED, decision.outcome(), "999999 burst must lock at 70% phase");
    assertDoubleEquals(3_000.0D, decision.appliedDamage(), "overflow damage must be truncated to 3000");
    assertDoubleEquals(7_000.0D, decision.resultingHp(), "resulting HP must lock strictly at 70%");
    assertTrue(decision.phaseTriggered(), "phaseTriggered must be true");
    assertTrue(decision.invincible(), "invincible flag must be active immediately");
    assertEquals(0, decision.triggeredPhaseIndex(), "triggered phase index must be 0 (70%)");
    assertEquals(1, decision.currentPhaseIndex(), "currentPhaseIndex must advance to 1");
    assertEquals(0b001, decision.triggeredPhaseMask(), "triggeredPhaseMask must set bit 0");

    List<Packet> frames = decision.frames();
    assertEquals(4, frames.size(), "phase lock must emit 4 ordered S2C frames");
    assertEquals(StageDynamicEventPushCodec.OP_NOTIFY_FAIL_BUFF_IGNORED, frames.get(0).opcode(), "frame[0] = 0x79D9");
    assertEquals(StageDynamicEventPushCodec.OP_ADD_RAID_PATTERN_BUFFS, frames.get(1).opcode(), "frame[1] = 0x7E6B");
    assertEquals(StageDynamicEventPushCodec.OP_UPDATE_RAID_STAGE_STATE, frames.get(2).opcode(), "frame[2] = 0x3105");
    assertEquals(StageDynamicEventPushCodec.OP_ON_SET_STEP_LEVEL_STAGE, frames.get(3).opcode(), "frame[3] = 0x6009");

    StageDynamicEventPushCodec.decodeNotifyFailBuffIgnored(frames.get(0).body());
    List<RaidPatternBuffEntry> buffs = StageDynamicEventPushCodec.decodeAddRaidPatternBuffs(frames.get(1).body());
    assertEquals(1, buffs.size(), "0x7E6B must contain 1 pattern buff");
    assertEquals(7001, buffs.get(0).actorSerial(), "0x7E6B actorSerial must match boss");
    RaidStageStateData stageState = StageDynamicEventPushCodec.decodeUpdateRaidStageState(frames.get(2).body());
    assertEquals(BossPhaseStateMachine.STAGE_STATE_PHASE_INVINCIBLE, stageState.changeStageState(), "0x3105 state");
    assertEquals(now, stageState.stageStateStartTime(), "0x3105 startTime");
    StepLevelStageData step = StageDynamicEventPushCodec.decodeOnSetStepLevelStage(frames.get(3).body());
    assertEquals("BOSS_PHASE_1", step.id(), "0x6009 step level id");
  }

  private static void verifySinglePacketTenHitBurstDoesNotDoubleTrigger() {
    BossPhaseStateMachine machine = new BossPhaseStateMachine(1002L);
    long packetTime = 20L * SEC;
    double hp = 10_000.0D;
    int phaseTriggers = 0;
    int ignoredHits = 0;
    List<Integer> emittedOpcodes = new ArrayList<>();

    for (int hit = 0; hit < 10; hit++) {
      DamageDecision decision = machine.evaluateIncomingDamage(7002, hp, 10_000.0D, 1_200.0D, packetTime);
      hp = decision.resultingHp();
      if (decision.phaseTriggered()) {
        phaseTriggers++;
      }
      if (decision.outcome() == Outcome.IGNORED) {
        ignoredHits++;
      }
      for (Packet frame : decision.frames()) {
        emittedOpcodes.add(frame.opcode());
      }
    }

    assertEquals(1, phaseTriggers, "10-hit single packet must trigger phase exactly once");
    assertEquals(7, ignoredHits, "hits 4..10 after threshold hit 3 must all be IGNORED");
    assertDoubleEquals(7_000.0D, hp, "HP must stay strictly locked at 70% after 10-hit packet");
    long phaseBuffPackets = emittedOpcodes.stream()
        .filter(op -> op == StageDynamicEventPushCodec.OP_ADD_RAID_PATTERN_BUFFS)
        .count();
    assertEquals(1L, phaseBuffPackets, "0x7E6B must be broadcast only once");
    long failIgnoredPackets = emittedOpcodes.stream()
        .filter(op -> op == StageDynamicEventPushCodec.OP_NOTIFY_FAIL_BUFF_IGNORED)
        .count();
    assertEquals(8L, failIgnoredPackets, "1 from phase lock + 7 from ignored hits = 8 x 0x79D9");
  }

  private static void verifyInvincibleWindowBlocksDamageAndNeverRegresses() {
    BossPhaseStateMachine machine = new BossPhaseStateMachine(1003L);
    long t0 = 30L * SEC;
    machine.evaluateIncomingDamage(7003, 10_000.0D, 10_000.0D, 5_000.0D, t0);

    DamageDecision duringInvuln =
        machine.evaluateIncomingDamage(7003, 7_000.0D, 10_000.0D, 50_000.0D, t0 + 2L * SEC);
    assertEquals(Outcome.IGNORED, duringInvuln.outcome(), "hit during invincibility must be IGNORED");
    assertDoubleEquals(0.0D, duringInvuln.appliedDamage(), "invincible boss must take 0 damage");
    assertDoubleEquals(7_000.0D, duringInvuln.resultingHp(), "invincible boss HP must not change");
    assertEquals(1, duringInvuln.currentPhaseIndex(), "phase index must not regress");
    assertEquals(0b001, duringInvuln.triggeredPhaseMask(), "phase mask must not regress");
    assertEquals(1, duringInvuln.frames().size(), "invincible hit must emit 0x79D9");
    assertEquals(
        StageDynamicEventPushCodec.OP_NOTIFY_FAIL_BUFF_IGNORED,
        duringInvuln.frames().get(0).opcode(),
        "invincible hit frame must be 0x79D9");
  }

  private static void verifySequentialPhasesAndHealReplayMonotonicity() {
    BossPhaseStateMachine machine = new BossPhaseStateMachine(1004L);
    long t0 = 40L * SEC;

    DamageDecision p1 = machine.evaluateIncomingDamage(7004, 10_000.0D, 10_000.0D, 4_000.0D, t0);
    assertDoubleEquals(7_000.0D, p1.resultingHp(), "phase 1 locks at 70%");
    assertEquals(0b001, p1.triggeredPhaseMask(), "phase 1 mask");

    long t1 = t0 + BossPhaseStateMachine.DEFAULT_INVINCIBLE_NANOS + 1L;
    DamageDecision healedReplay =
        machine.evaluateIncomingDamage(7004, 9_500.0D, 10_000.0D, 3_000.0D, t1);
    assertEquals(Outcome.APPLIED, healedReplay.outcome(), "healed boss crossing 70% again must not re-lock");
    assertDoubleEquals(6_500.0D, healedReplay.resultingHp(), "damage applies normally after heal");
    assertEquals(1, healedReplay.currentPhaseIndex(), "phase index remains 1");
    assertEquals(0b001, healedReplay.triggeredPhaseMask(), "phase mask remains 0b001");

    DamageDecision p2 = machine.evaluateIncomingDamage(7004, 6_500.0D, 10_000.0D, 99_999.0D, t1 + SEC);
    assertEquals(Outcome.PHASE_LOCKED, p2.outcome(), "phase 2 locks at 40%");
    assertDoubleEquals(4_000.0D, p2.resultingHp(), "phase 2 HP locked at 4000");
    assertEquals(2, p2.currentPhaseIndex(), "phase index advances to 2");
    assertEquals(0b011, p2.triggeredPhaseMask(), "phase mask becomes 0b011");

    long t2 = t1 + SEC + BossPhaseStateMachine.DEFAULT_INVINCIBLE_NANOS + 1L;
    DamageDecision p3 = machine.evaluateIncomingDamage(7004, 4_000.0D, 10_000.0D, 99_999.0D, t2);
    assertEquals(Outcome.PHASE_LOCKED, p3.outcome(), "phase 3 locks at 15%");
    assertDoubleEquals(1_500.0D, p3.resultingHp(), "phase 3 HP locked at 1500");
    assertEquals(3, p3.currentPhaseIndex(), "phase index advances to 3");
    assertEquals(0b111, p3.triggeredPhaseMask(), "phase mask becomes 0b111");

    long t3 = t2 + BossPhaseStateMachine.DEFAULT_INVINCIBLE_NANOS + 1L;
    DamageDecision killShot = machine.evaluateIncomingDamage(7004, 1_500.0D, 10_000.0D, 5_000.0D, t3);
    assertEquals(Outcome.APPLIED, killShot.outcome(), "after all phases triggered, boss can be killed");
    assertDoubleEquals(1_500.0D, killShot.appliedDamage(), "kill shot applies remaining 1500");
    assertDoubleEquals(0.0D, killShot.resultingHp(), "boss reaches 0 HP");
  }

  private static void verifyToughnessBreakWindowEmitsBuffAndStageState() {
    BossPhaseStateMachine machine = new BossPhaseStateMachine(1005L);
    long now = 100L * SEC;
    BreakWindowDecision decision = machine.onToughnessBroken(7005, 4L * SEC, now);

    assertTrue(decision.vulnerable(), "toughness break must mark vulnerable");
    assertEquals(now + 4L * SEC, decision.toughnessBrokenUntilNanos(), "break deadline must match");
    assertEquals(2, decision.frames().size(), "break window must emit 0x7E42 + 0x3105");
    assertEquals(StageDynamicEventPushCodec.OP_CHANGE_BUFF_DURATION, decision.frames().get(0).opcode(), "0x7E42");
    assertEquals(StageDynamicEventPushCodec.OP_UPDATE_RAID_STAGE_STATE, decision.frames().get(1).opcode(), "0x3105");

    ChangeBuffDurationData buffData =
        StageDynamicEventPushCodec.decodeChangeBuffDuration(decision.frames().get(0).body());
    assertEquals(7005, buffData.actorSerial(), "0x7E42 actorSerial");
    assertEquals(1, buffData.entries().size(), "0x7E42 entry count");
    assertDoubleEquals(4.0D, buffData.entries().get(0).durationSec(), "0x7E42 durationSec");

    RaidStageStateData stageData =
        StageDynamicEventPushCodec.decodeUpdateRaidStageState(decision.frames().get(1).body());
    assertEquals(BossPhaseStateMachine.STAGE_STATE_TOUGHNESS_BROKEN, stageData.changeStageState(), "0x3105 break");
    assertEquals(now, stageData.stageStateStartTime(), "0x3105 break start time");

    BossPhaseSnapshot snap = machine.snapshot(7005, now + SEC);
    assertTrue(snap.toughnessBroken(), "snapshot must report toughnessBroken inside window");
  }

  private static void verifyToughnessBreakRejectedDuringInvincibleWindow() {
    BossPhaseStateMachine machine = new BossPhaseStateMachine(1006L);
    long t0 = 200L * SEC;
    DamageDecision phaseLock =
        machine.evaluateIncomingDamage(7006, 10_000.0D, 10_000.0D, 5_000.0D, t0);
    assertEquals(Outcome.PHASE_LOCKED, phaseLock.outcome(), "boss must enter invincible phase lock");

    long duringInvuln = t0 + SEC;
    BreakWindowDecision rejected = machine.onToughnessBroken(7006, 4L * SEC, duringInvuln);
    assertTrue(!rejected.applied(), "onToughnessBroken during invincibility must return applied == false");
    assertTrue(!rejected.vulnerable(), "onToughnessBroken during invincibility must not mark vulnerable");
    assertTrue(rejected.frames().isEmpty(), "onToughnessBroken during invincibility must emit 0 frames");

    BossPhaseSnapshot snap = machine.snapshot(7006, duringInvuln);
    assertTrue(
        snap.invincible() && !snap.toughnessBroken(),
        "snapshot must remain invincible and not toughnessBroken");

    long afterInvuln = t0 + BossPhaseStateMachine.DEFAULT_INVINCIBLE_NANOS + 1L;
    BreakWindowDecision accepted = machine.onToughnessBroken(7006, 4L * SEC, afterInvuln);
    assertTrue(accepted.applied(), "onToughnessBroken after invincibility must succeed");
    assertEquals(2, accepted.frames().size(), "post-invincibility break must emit 2 frames");
  }

  private static void verifyAllSevenS2cCodecsByteForByteAgainstCatalog() {
    verifyCatalogRegistered(StageDynamicEventPushCodec.OP_ADD_RAID_PATTERN_BUFFS, "AddRaidPatternBuffs");
    verifyCatalogRegistered(StageDynamicEventPushCodec.OP_UPDATE_RAID_STAGE_STATE, "UpdateRaidStageState");
    verifyCatalogRegistered(StageDynamicEventPushCodec.OP_NOTIFY_FAIL_BUFF_IGNORED, "NotifyFailBuffIgnored");
    verifyCatalogRegistered(StageDynamicEventPushCodec.OP_SECTOR_CLEAR, "SectorClear");
    verifyCatalogRegistered(StageDynamicEventPushCodec.OP_ENABLE_WARP_GATE, "EnableWarpGate");
    verifyCatalogRegistered(StageDynamicEventPushCodec.OP_ON_SET_STEP_LEVEL_STAGE, "OnSetStepLevelStage");
    verifyCatalogRegistered(StageDynamicEventPushCodec.OP_CHANGE_BUFF_DURATION, "ChangeBuffDuration");

    // 1) 0x7E6B AddRaidPatternBuffs (tag16=44531, arrayType=14652)
    Packet p7e6b = StageDynamicEventPushCodec.encodeAddRaidPatternBuffs(
        List.of(new RaidPatternBuffEntry(7001, 0x1234, 2, 5.5F)));
    PacketReader r7e6b = new PacketReader(p7e6b.body());
    assertEquals(44531, r7e6b.u16(), "0x7E6B field tag16 must be 44531");
    assertEquals(14652, r7e6b.u16(), "0x7E6B array type16 must be 14652");
    assertEquals(1L, r7e6b.u32(), "0x7E6B array count must be 1");
    List<RaidPatternBuffEntry> d7e6b = StageDynamicEventPushCodec.decodeAddRaidPatternBuffs(p7e6b.body());
    assertEquals(1, d7e6b.size(), "0x7E6B decoded count");
    assertEquals(0x1234, d7e6b.get(0).buffIdHash(), "0x7E6B buffIdHash");

    // 2) 0x3105 UpdateRaidStageState (date_time tag16=22719, type16=30425)
    Packet p3105 = StageDynamicEventPushCodec.encodeUpdateRaidStageState("STAGE_RAID_01", 2, 1735545600000L);
    RaidStageStateData d3105 = StageDynamicEventPushCodec.decodeUpdateRaidStageState(p3105.body());
    assertEquals("STAGE_RAID_01", d3105.stageId(), "0x3105 StageId");
    assertEquals(2, d3105.changeStageState(), "0x3105 ChangeStageState");
    assertEquals(1735545600000L, d3105.stageStateStartTime(), "0x3105 StageStateStartTime");

    // 3) 0x79D9 NotifyFailBuffIgnored (EMPTY -> 0 bytes)
    Packet p79d9 = StageDynamicEventPushCodec.encodeNotifyFailBuffIgnored();
    assertEquals(0, p79d9.bodyLength(), "0x79D9 must be 0-byte EMPTY payload");
    StageDynamicEventPushCodec.decodeNotifyFailBuffIgnored(p79d9.body());

    // 4) 0x3D5E SectorClear (must match CombatHandler.buildSectorClear byte-for-byte)
    Packet p3d5e = StageDynamicEventPushCodec.encodeSectorClear(3, "movie/boss.bik", true);
    byte[] legacySectorClear = CombatHandler.buildSectorClear(3, "movie/boss.bik", true);
    assertTrue(Arrays.equals(legacySectorClear, p3d5e.body()), "0x3D5E must match legacy wire bytes");
    SectorClearData d3d5e = StageDynamicEventPushCodec.decodeSectorClear(p3d5e.body());
    assertEquals(3, d3d5e.gotHitCountInSector(), "0x3D5E GotHitCountInSector");
    assertEquals("movie/boss.bik", d3d5e.questMoviePath(), "0x3D5E QuestMoviePath");
    assertTrue(d3d5e.gainFirstClearReward(), "0x3D5E isGainFirstClearReward");

    // 5) 0x43D1 EnableWarpGate (must match CombatHandler.buildEnableWarpGate byte-for-byte)
    Packet p43d1 = StageDynamicEventPushCodec.encodeEnableWarpGate(CombatHandler.WARP_GATE_RESULT);
    byte[] legacyWarpGate = CombatHandler.buildEnableWarpGate(CombatHandler.WARP_GATE_RESULT);
    assertTrue(Arrays.equals(legacyWarpGate, p43d1.body()), "0x43D1 must match legacy wire bytes");
    EnableWarpGateData d43d1 = StageDynamicEventPushCodec.decodeEnableWarpGate(p43d1.body());
    assertEquals(CombatHandler.WARP_GATE_RESULT, d43d1.result(), "0x43D1 Result");

    // 6) 0x6009 OnSetStepLevelStage (Id|wstring)
    Packet p6009 = StageDynamicEventPushCodec.encodeOnSetStepLevelStage("BOSS_PHASE_2");
    StepLevelStageData d6009 = StageDynamicEventPushCodec.decodeOnSetStepLevelStage(p6009.body());
    assertEquals("BOSS_PHASE_2", d6009.id(), "0x6009 Id");

    // 7) 0x7E42 ChangeBuffDuration (ActorSerial|i32; BuffDurationDatas|array|42018|14652)
    Packet p7e42 = StageDynamicEventPushCodec.encodeChangeBuffDuration(
        7001, List.of(new BuffDurationEntry(91, 0xABCD, 3, 4.0F, 6.0F)));
    PacketReader r7e42 = new PacketReader(p7e42.body());
    assertEquals(7001L, r7e42.u32(), "0x7E42 ActorSerial");
    assertEquals(42018, r7e42.u16(), "0x7E42 array tag16 must be 42018");
    assertEquals(14652, r7e42.u16(), "0x7E42 array type16 must be 14652");
    ChangeBuffDurationData d7e42 = StageDynamicEventPushCodec.decodeChangeBuffDuration(p7e42.body());
    assertEquals(7001, d7e42.actorSerial(), "0x7E42 decoded actorSerial");
    assertEquals(3, d7e42.entries().get(0).stacks(), "0x7E42 decoded stacks");
  }

  private static void verifyRoomIsolationAndCustomThresholds() {
    BossPhaseStateMachine machine =
        new BossPhaseStateMachine(1L, PhaseConfig.withThresholds(0.80D, 0.30D));
    long now = 50L * SEC;
    DamageDecision room1 = machine.evaluateIncomingDamage(1L, 9001, 1000.0D, 1000.0D, 500.0D, now);
    DamageDecision room2 = machine.evaluateIncomingDamage(2L, 9001, 1000.0D, 1000.0D, 100.0D, now);
    assertEquals(Outcome.PHASE_LOCKED, room1.outcome(), "room 1 boss triggers 80% lock");
    assertDoubleEquals(800.0D, room1.resultingHp(), "room 1 boss locked at 800");
    assertEquals(Outcome.APPLIED, room2.outcome(), "room 2 same serial is isolated");
    assertDoubleEquals(900.0D, room2.resultingHp(), "room 2 boss unaffected by room 1");
  }

  private static void verifyCatalogRegistered(int opcode, String expectedMessage) {
    P12BinaryWireCodec.S2cSchema schema = P12BinaryWireCodec.s2cSchema(opcode);
    assertTrue(schema != null, "catalog must contain opcode 0x" + Integer.toHexString(opcode));
    assertEquals(expectedMessage, schema.s2cMessage(), "catalog message name mismatch");
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertDoubleEquals(double expected, double actual, String message) {
    if (Math.abs(expected - actual) > 1e-6D) {
      throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
    }
  }
}
