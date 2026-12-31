/* 【模块职责】验证 L021 单一权威编解码器覆盖全部 18 项 S2C、实时与重连 0x7E6B/Apple::DateTime 逐字节一致及静态守卫。
 * 【上游入口与下游输出】独立无头回归，联合校验 StageDynamicEventPushCodec、BossPhaseStateMachine、AuthoritativeTimeAttackController 与 RoomReconnectSnapshot。
 * 【线程模型与不变量】纯内存单线程确定性测试；断言实时帧与重连帧 0x7E6B/0x3105/0x2EB7/0x08F3 逐字节一致且无伪造哈希或绕过编解码器。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L021 编解码或重连快照后必须先跑 build.py 再运行本回归。
 */

package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.expansion.l021.AuthoritativeTimeAttackController;
import org.jfzr.expansion.l021.BossPhaseStateMachine;
import org.jfzr.expansion.l021.BossPhaseStateMachine.BreakWindowDecision;
import org.jfzr.expansion.l021.BossPhaseStateMachine.DamageDecision;
import org.jfzr.expansion.l021.BossPhaseStateMachine.PhaseConfig;
import org.jfzr.expansion.l021.RoomReconnectSnapshot;
import org.jfzr.expansion.l021.RoomReconnectSnapshot.BossPhaseView;
import org.jfzr.expansion.l021.RoomReconnectSnapshot.HiddenWaveWarningView;
import org.jfzr.expansion.l021.RoomReconnectSnapshot.TimeAttackView;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec.MonsterWaveInfo;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec.RaidPatternBuffEntry;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec.RaidStageStateData;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec.SpecialTimeAttackChange;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR858;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;

public final class L021CodecWireParityTest {
  private static final long SEC = 1_000_000_000L;
  private static int checks;

  private L021CodecWireParityTest() {}

  public static void main(String[] args) throws Exception {
    verifyLiveVsReconnectBossPhaseAndPatternBuffParity();
    verifyLiveVsReconnectToughnessBreakDateTimeParity();
    verifyLiveVsReconnectTimeAttackDateTimeParity();
    verifyLiveVsReconnectHiddenWaveDateTimeParity();
    verifyAllEighteenOpcodesUnifiedInSingleCodec();
    verifyDeprecatedProxiesDelegateByteForByte();
    verifyStaticSourceGuardOnRoomReconnectSnapshot();
    System.out.println("L021CodecWireParityTest PASSED (" + checks + " checks)");
  }

  private static void verifyLiveVsReconnectBossPhaseAndPatternBuffParity() {
    long wallMs = 1_760_000_123_456L;
    long nowNanos = 50L * SEC;
    BossPhaseStateMachine machine =
        new BossPhaseStateMachine(42L, PhaseConfig.defaults(), () -> wallMs);

    DamageDecision decision =
        machine.evaluateIncomingDamage(7001, 10_000.0D, 10_000.0D, 5_000.0D, nowNanos);
    Packet live0x7e6b = findFrame(decision.frames(), StageDynamicEventPushCodec.OP_ADD_RAID_PATTERN_BUFFS);
    Packet live0x3105 = findFrame(decision.frames(), StageDynamicEventPushCodec.OP_UPDATE_RAID_STAGE_STATE);

    List<RaidPatternBuffEntry> liveBuffs =
        StageDynamicEventPushCodec.decodeAddRaidPatternBuffs(live0x7e6b.body());
    check(liveBuffs.size() == 1, "live 0x7E6B must decode to 1 RaidPatternBuffEntry");

    RoomReconnectSnapshot snapshot =
        new RoomReconnectSnapshot(
            "room-42",
            new BossPhaseView(
                PhaseConfig.defaults().stageId(),
                BossPhaseStateMachine.STAGE_STATE_PHASE_INVINCIBLE,
                wallMs,
                true,
                false,
                liveBuffs),
            null,
            List.of(),
            null);
    List<Packet> reconnectFrames = snapshot.encodeOrderedFrames();
    Packet reconnect0x3105 =
        findFrame(reconnectFrames, StageDynamicEventPushCodec.OP_UPDATE_RAID_STAGE_STATE);
    Packet reconnect0x7e6b =
        findFrame(reconnectFrames, StageDynamicEventPushCodec.OP_ADD_RAID_PATTERN_BUFFS);

    check(
        Arrays.equals(live0x7e6b.body(), reconnect0x7e6b.body()),
        "live and reconnect 0x7E6B wire bytes must be identical");
    check(
        liveBuffs.equals(StageDynamicEventPushCodec.decodeAddRaidPatternBuffs(reconnect0x7e6b.body())),
        "reconnect 0x7E6B must round-trip identically via decodeAddRaidPatternBuffs");

    check(
        Arrays.equals(live0x3105.body(), reconnect0x3105.body()),
        "live and reconnect 0x3105 wire bytes must be identical");
    long expectedMicros = StageDynamicEventPushCodec.toAppleDateTimeMicros(wallMs);
    RaidStageStateData liveStage =
        StageDynamicEventPushCodec.decodeUpdateRaidStageState(live0x3105.body());
    RaidStageStateData reconnectStage =
        StageDynamicEventPushCodec.decodeUpdateRaidStageState(reconnect0x3105.body());
    check(
        liveStage.stageStateStartTime() == expectedMicros,
        "live 0x3105 StageStateStartTime must equal toAppleDateTimeMicros(wallMs)");
    check(
        reconnectStage.stageStateStartTime() == expectedMicros,
        "reconnect 0x3105 StageStateStartTime must equal toAppleDateTimeMicros(wallMs)");
  }

  private static void verifyLiveVsReconnectToughnessBreakDateTimeParity() {
    long wallMs = 1_760_000_222_333L;
    long nowNanos = 80L * SEC;
    BossPhaseStateMachine machine =
        new BossPhaseStateMachine(43L, PhaseConfig.defaults(), () -> wallMs);

    BreakWindowDecision decision = machine.onToughnessBroken(7002, 4L * SEC, nowNanos);
    Packet live0x3105 =
        findFrame(decision.frames(), StageDynamicEventPushCodec.OP_UPDATE_RAID_STAGE_STATE);

    RoomReconnectSnapshot snapshot =
        new RoomReconnectSnapshot(
            "room-43",
            new BossPhaseView(
                PhaseConfig.defaults().stageId(),
                BossPhaseStateMachine.STAGE_STATE_TOUGHNESS_BROKEN,
                wallMs,
                false,
                true,
                List.of()),
            null,
            List.of(),
            null);
    Packet reconnect0x3105 =
        findFrame(snapshot.encodeOrderedFrames(), StageDynamicEventPushCodec.OP_UPDATE_RAID_STAGE_STATE);

    check(
        Arrays.equals(live0x3105.body(), reconnect0x3105.body()),
        "toughness-break live and reconnect 0x3105 wire bytes must match");
    check(
        StageDynamicEventPushCodec.decodeUpdateRaidStageState(live0x3105.body()).stageStateStartTime()
            == StageDynamicEventPushCodec.toAppleDateTimeMicros(wallMs),
        "toughness-break 0x3105 StageStateStartTime must be Apple::DateTime micros");
  }

  private static void verifyLiveVsReconnectTimeAttackDateTimeParity() {
    AtomicLong nano = new AtomicLong(100L * SEC);
    long startWallMs = 1_760_000_500_000L;
    long durationSec = 90L;
    long endWallMs = startWallMs + durationSec * 1_000L;
    AtomicLong wall = new AtomicLong(startWallMs);
    List<Packet> sent = new ArrayList<>();

    AuthoritativeTimeAttackController controller =
        new AuthoritativeTimeAttackController(
            "Stage_TA_Parity",
            "TA_PARITY_01",
            durationSec,
            AuthoritativeTimeAttackController.DEFAULT_MILESTONES_SECONDS,
            nano::get,
            wall::get,
            sent::add);

    List<Packet> started = controller.start(nano.get(), 12L);
    Packet liveStart2eb7 =
        findFrame(started, StageDynamicEventPushCodec.OP_ON_SPECIAL_TIME_ATTACK_CHANGE);

    // Incomplete snapshot must force CompletedTime = 0L even if a non-zero completedTimeMs is passed.
    TimeAttackView inProgressView =
        new TimeAttackView(
            "TA_PARITY_01",
            AuthoritativeTimeAttackController.CHANGE_TYPE_START,
            12L,
            endWallMs,
            999_999L,
            false,
            false);
    check(inProgressView.completedTimeMs() == 0L, "incomplete TimeAttackView must zero completedTimeMs");
    RoomReconnectSnapshot inProgressSnap =
        new RoomReconnectSnapshot("room-ta", null, inProgressView, List.of(), null);
    Packet reconnectStart2eb7 =
        findFrame(
            inProgressSnap.encodeOrderedFrames(),
            StageDynamicEventPushCodec.OP_ON_SPECIAL_TIME_ATTACK_CHANGE);

    check(
        Arrays.equals(liveStart2eb7.body(), reconnectStart2eb7.body()),
        "in-progress live and reconnect 0x2EB7 wire bytes must be identical");
    SpecialTimeAttackChange decodedInProgress =
        StageDynamicEventPushCodec.decodeSpecialTimeAttackChange(reconnectStart2eb7.body());
    check(
        decodedInProgress.endTimeMicros()
            == StageDynamicEventPushCodec.toAppleDateTimeMicros(endWallMs),
        "in-progress 0x2EB7 EndTime must equal toAppleDateTimeMicros(endWallMs)");
    check(
        decodedInProgress.completedTimeMicros() == 0L,
        "in-progress 0x2EB7 CompletedTime must be 0L");

    // Completed snapshot must match live completeClear 0x2EB7 byte-for-byte.
    long clearWallMs = startWallMs + 35_000L;
    nano.addAndGet(35L * SEC);
    wall.set(clearWallMs);
    List<Packet> cleared = controller.completeClear();
    Packet liveComplete2eb7 =
        findFrame(cleared, StageDynamicEventPushCodec.OP_ON_SPECIAL_TIME_ATTACK_CHANGE);

    TimeAttackView completedView =
        new TimeAttackView(
            "TA_PARITY_01",
            AuthoritativeTimeAttackController.CHANGE_TYPE_COMPLETE,
            12L,
            endWallMs,
            clearWallMs,
            true,
            false);
    RoomReconnectSnapshot completedSnap =
        new RoomReconnectSnapshot("room-ta", null, completedView, List.of(), null);
    Packet reconnectComplete2eb7 =
        findFrame(
            completedSnap.encodeOrderedFrames(),
            StageDynamicEventPushCodec.OP_ON_SPECIAL_TIME_ATTACK_CHANGE);

    check(
        Arrays.equals(liveComplete2eb7.body(), reconnectComplete2eb7.body()),
        "completed live and reconnect 0x2EB7 wire bytes must be identical");
    SpecialTimeAttackChange decodedCompleted =
        StageDynamicEventPushCodec.decodeSpecialTimeAttackChange(reconnectComplete2eb7.body());
    check(
        decodedCompleted.completedTimeMicros()
            == StageDynamicEventPushCodec.toAppleDateTimeMicros(clearWallMs),
        "completed 0x2EB7 CompletedTime must equal toAppleDateTimeMicros(clearWallMs)");
  }

  private static void verifyLiveVsReconnectHiddenWaveDateTimeParity() {
    long lastPlayedMs = 1_760_000_900_123L;
    long expectedMicros = StageDynamicEventPushCodec.toAppleDateTimeMicros(lastPlayedMs);

    Packet live0x08f3 =
        StageDynamicEventPushCodec.encodeSyncMonsterWaveInfo(
            new MonsterWaveInfo(500L, 250L, expectedMicros));
    RoomReconnectSnapshot snap =
        new RoomReconnectSnapshot(
            "room-wave",
            null,
            null,
            List.of(),
            new HiddenWaveWarningView(true, 500L, 250L, lastPlayedMs));
    Packet reconnect0x08f3 =
        findFrame(snap.encodeOrderedFrames(), StageDynamicEventPushCodec.OP_SYNC_MONSTER_WAVE_INFO);

    check(
        Arrays.equals(live0x08f3.body(), reconnect0x08f3.body()),
        "live and reconnect 0x08F3 wire bytes must be identical");
    MonsterWaveInfo decoded =
        StageDynamicEventPushCodec.decodeSyncMonsterWaveInfo(reconnect0x08f3.body());
    check(
        decoded.lastPlayedDate() == expectedMicros,
        "0x08F3 LastPlayedDate must equal toAppleDateTimeMicros(lastPlayedMs)");
  }

  private static void verifyAllEighteenOpcodesUnifiedInSingleCodec() {
    Set<Integer> unifiedOpcodes =
        Set.of(
            StageDynamicEventPushCodec.OP_ADD_RAID_PATTERN_BUFFS,
            StageDynamicEventPushCodec.OP_UPDATE_RAID_STAGE_STATE,
            StageDynamicEventPushCodec.OP_NOTIFY_FAIL_BUFF_IGNORED,
            StageDynamicEventPushCodec.OP_SECTOR_CLEAR,
            StageDynamicEventPushCodec.OP_ENABLE_WARP_GATE,
            StageDynamicEventPushCodec.OP_ON_SET_STEP_LEVEL_STAGE,
            StageDynamicEventPushCodec.OP_CHANGE_BUFF_DURATION,
            StageDynamicEventPushCodec.OP_ON_SPECIAL_TIME_ATTACK_CHANGE,
            StageDynamicEventPushCodec.OP_START_GUILD_TIME_RECORD,
            StageDynamicEventPushCodec.OP_RESET_GUILD_TIME_RECORD,
            StageDynamicEventPushCodec.OP_POP_STAGE_CLOSE,
            StageDynamicEventPushCodec.OP_DPS_STAGE_INFOS_CHANGE,
            StageDynamicEventPushCodec.OP_SYNC_MONSTER_WAVE_INFO,
            StageDynamicEventPushCodec.OP_CREATE_NPC,
            StageDynamicEventPushCodec.OP_POP_STAGE_SCHEDULE,
            StageDynamicEventPushCodec.OP_SET_POP_STAGE_INFOS,
            StageDynamicEventPushCodec.OP_SUMMON_NPC_BY_ITEM,
            StageDynamicEventPushCodec.OP_NOTIFY_INTRUSION);
    check(unifiedOpcodes.size() == 18, "StageDynamicEventPushCodec must cover all 18 distinct opcodes");
    for (int opcode : unifiedOpcodes) {
      check(
          P12BinaryWireCodec.supportsAnyS2c(opcode),
          "opcode 0x" + Integer.toHexString(opcode) + " must be registered in P12 catalog");
    }
  }

  @SuppressWarnings("deprecation")
  private static void verifyDeprecatedProxiesDelegateByteForByte() {
    long micros = StageDynamicEventPushCodec.toAppleDateTimeMicros(1_760_000_000_000L);
    check(
        micros == StageDynamicEventPushCodec_PR858.toAppleDateTimeMicros(1_760_000_000_000L),
        "PR858 proxy toAppleDateTimeMicros must match");
    Packet canonicalTa =
        StageDynamicEventPushCodec.encodeSpecialTimeAttackChange(
            new SpecialTimeAttackChange("TA_1", 1, 5L, false, false, micros, 0L));
    Packet proxyTa =
        StageDynamicEventPushCodec_PR858.encodeSpecialTimeAttackChange(
            new StageDynamicEventPushCodec_PR858.SpecialTimeAttackChange(
                "TA_1", 1, 5L, false, false, micros, 0L));
    check(Arrays.equals(canonicalTa.body(), proxyTa.body()), "PR858 proxy 0x2EB7 bytes must match");

    Packet canonicalWave =
        StageDynamicEventPushCodec.encodeSyncMonsterWaveInfo(new MonsterWaveInfo(10L, 5L, micros));
    Packet proxyWave =
        StageDynamicEventPushCodec_PR861.encodeSyncMonsterWaveInfo(
            new StageDynamicEventPushCodec_PR861.MonsterWaveInfo(10L, 5L, micros));
    check(
        Arrays.equals(canonicalWave.body(), proxyWave.body()),
        "PR861 proxy 0x08F3 bytes must match");

    Packet canonicalClose =
        StageDynamicEventPushCodec.encodePopStageClose(
            new StageDynamicEventPushCodec.PopStageClose(Map.of("A", "B"), List.of("C")));
    Packet proxyClose =
        StageDynamicEventPushCodec_PR858.encodePopStageClose(
            new StageDynamicEventPushCodec_PR858.PopStageClose(Map.of("A", "B"), List.of("C")));
    check(
        Arrays.equals(canonicalClose.body(), proxyClose.body()),
        "PR858 proxy 0xDF84 bytes must match");
  }

  private static void verifyStaticSourceGuardOnRoomReconnectSnapshot() throws Exception {
    Path sourcePath =
        Path.of("server-source/src/main/java/org/jfzr/expansion/l021/RoomReconnectSnapshot.java");
    if (!Files.exists(sourcePath)) {
      sourcePath = Path.of("src/main/java/org/jfzr/expansion/l021/RoomReconnectSnapshot.java");
    }
    String source = Files.readString(sourcePath, StandardCharsets.UTF_8);
    check(!source.contains("FLAG_INVINCIBLE_MARKER"), "RoomReconnectSnapshot must not contain FLAG_INVINCIBLE_MARKER");
    check(!source.contains("FLAG_BROKEN_MARKER"), "RoomReconnectSnapshot must not contain FLAG_BROKEN_MARKER");
    check(!source.contains("new Packet("), "RoomReconnectSnapshot must not hand-construct Packet");
    check(!source.contains("P12BinaryWireCodec.encodeS2c"), "RoomReconnectSnapshot must not bypass StageDynamicEventPushCodec");
    check(!source.contains("PacketWriter"), "RoomReconnectSnapshot must not use PacketWriter directly");
    check(!source.contains("PacketReader"), "RoomReconnectSnapshot must not use PacketReader directly");
  }

  private static Packet findFrame(List<Packet> frames, int opcode) {
    for (Packet frame : frames) {
      if (frame.opcode() == opcode) {
        return frame;
      }
    }
    throw new AssertionError("Missing expected opcode 0x" + Integer.toHexString(opcode));
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    checks++;
  }
}
