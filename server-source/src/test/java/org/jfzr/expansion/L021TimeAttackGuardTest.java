/* 【模块职责】验证 L021 五项 S2C 协议逐字节编解码、单调时钟竞速节点推帧与超时 0xDF84 强关守卫。
 * 【上游入口与下游输出】直接调用 StageDynamicEventPushCodec_PR858、AuthoritativeTimeAttackController 与 P12BinaryWireCodec 校验。
 * 【线程模型与不变量】纯内存确定性单测，使用可注入单调时钟与墙钟验证 100% 拒收迟到通关与仅发一次 0xDF84。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L021 编解码或状态机后，运行 build.py 并编译运行本测试类。
 */

package org.jfzr.expansion;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.expansion.l021.AuthoritativeTimeAttackController;
import org.jfzr.expansion.l021.AuthoritativeTimeAttackController.TimeAttackTimeoutException;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR858;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR858.DpsStageInfo;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR858.PopStageClose;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR858.SpecialTimeAttackChange;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;

public final class L021TimeAttackGuardTest {
  private static final long SEC = 1_000_000_000L;

  public static void main(String[] args) {
    verifyCatalogAndWireCodecExactBytes();
    verifyMilestonesDpsAndResetFlow();
    verifyTimeoutSingleEmitAndWallClockRollbackImmunity();
    verifyLateClearWithoutPriorTickTriggersCloseAndRejects();
    verifyInTimeClearSucceedsAndPreventsPostClearTimeout();
    verifyNanoWrapAroundSafety();
    verifySingleTickCrossingMultipleMilestonesEmitsOneFrame();
    System.out.println("L021_TIME_ATTACK_GUARD_TEST passed=true all_checks=7");
  }

  private static void verifyCatalogAndWireCodecExactBytes() {
    // 1. 0x2EB7 OnSpecialTimeAttackChange
    long endMicros = StageDynamicEventPushCodec_PR858.toAppleDateTimeMicros(1_760_000_000_000L);
    long doneMicros = StageDynamicEventPushCodec_PR858.toAppleDateTimeMicros(1_760_000_045_000L);
    SpecialTimeAttackChange expectedChange =
        new SpecialTimeAttackChange("TA_L021_BOSS", 2, 18L, true, false, endMicros, doneMicros);
    Packet p2eb7 = StageDynamicEventPushCodec_PR858.encodeSpecialTimeAttackChange(expectedChange);
    require(p2eb7.opcode() == 0x2EB7, "0x2EB7 opcode mismatch");
    SpecialTimeAttackChange decodedChange =
        StageDynamicEventPushCodec_PR858.decodeSpecialTimeAttackChange(p2eb7.body());
    require(expectedChange.equals(decodedChange), "0x2EB7 roundtrip mismatch");
    Map<String, Object> catalog2eb7 = P12BinaryWireCodec.decodeS2c(0x2EB7, p2eb7.body());
    require("TA_L021_BOSS".equals(catalog2eb7.get("TimeAttackId")), "0x2EB7 TimeAttackId");
    require(Long.valueOf(2L).equals(catalog2eb7.get("ChangeType")), "0x2EB7 ChangeType");
    require(Long.valueOf(18L).equals(catalog2eb7.get("SpentFatigue")), "0x2EB7 SpentFatigue");
    require(Boolean.TRUE.equals(catalog2eb7.get("IsComplete")), "0x2EB7 IsComplete");
    require(Boolean.FALSE.equals(catalog2eb7.get("IsReward")), "0x2EB7 IsReward");
    require(Long.valueOf(endMicros).equals(catalog2eb7.get("EndTime")), "0x2EB7 EndTime");
    require(Long.valueOf(doneMicros).equals(catalog2eb7.get("CompletedTime")), "0x2EB7 CompletedTime");

    // 2. 0xE25C StartGuildTimeRecord (EMPTY)
    Packet pe25c = StageDynamicEventPushCodec_PR858.encodeStartGuildTimeRecord();
    require(pe25c.opcode() == 0xE25C && pe25c.bodyLength() == 0, "0xE25C must be empty");
    StageDynamicEventPushCodec_PR858.decodeStartGuildTimeRecord(pe25c.body());
    require(P12BinaryWireCodec.decodeS2c(0xE25C, pe25c.body()).isEmpty(), "0xE25C catalog decode");

    // 3. 0xF51E ResetGuildTimeRecord (EMPTY)
    Packet pf51e = StageDynamicEventPushCodec_PR858.encodeResetGuildTimeRecord();
    require(pf51e.opcode() == 0xF51E && pf51e.bodyLength() == 0, "0xF51E must be empty");
    StageDynamicEventPushCodec_PR858.decodeResetGuildTimeRecord(pf51e.body());
    require(P12BinaryWireCodec.decodeS2c(0xF51E, pf51e.body()).isEmpty(), "0xF51E catalog decode");

    // 4. 0xDF84 PopStageClose (empty -> catalog decode; populated -> typed roundtrip)
    Packet emptyClose =
        StageDynamicEventPushCodec_PR858.encodePopStageClose(new PopStageClose(Map.of(), List.of()));
    require(emptyClose.opcode() == 0xDF84, "0xDF84 opcode mismatch");
    Map<String, Object> catalogDf84 = P12BinaryWireCodec.decodeS2c(0xDF84, emptyClose.body());
    require(Long.valueOf(0L).equals(catalogDf84.get("CurrentPopStageList")), "0xDF84 empty map");
    require(Long.valueOf(0L).equals(catalogDf84.get("ClosedPopStageList")), "0xDF84 empty array");

    Map<String, String> currentPop = new LinkedHashMap<>();
    currentPop.put("Stage_Active_A", "OPEN");
    List<String> closedPop = List.of("Stage_TimeAttack_01", "Stage_TimeAttack_02");
    Packet populatedClose =
        StageDynamicEventPushCodec_PR858.encodePopStageClose(new PopStageClose(currentPop, closedPop));
    PopStageClose decodedClose =
        StageDynamicEventPushCodec_PR858.decodePopStageClose(populatedClose.body());
    require(currentPop.equals(decodedClose.currentPopStages()), "0xDF84 current map mismatch");
    require(closedPop.equals(decodedClose.closedPopStages()), "0xDF84 closed list mismatch");

    // 5. 0x4719 DpsStageInfosChange
    DpsStageInfo expectedDps = new DpsStageInfo("Stage_TimeAttack_01", 987_654_321_012L);
    Packet p4719 = StageDynamicEventPushCodec_PR858.encodeDpsStageInfosChange(expectedDps);
    require(p4719.opcode() == 0x4719, "0x4719 opcode mismatch");
    require(
        expectedDps.equals(StageDynamicEventPushCodec_PR858.decodeDpsStageInfosChange(p4719.body())),
        "0x4719 roundtrip mismatch");
    Map<String, Object> catalog4719 = P12BinaryWireCodec.decodeS2c(0x4719, p4719.body());
    require("Stage_TimeAttack_01".equals(catalog4719.get("StageId")), "0x4719 StageId");
    require(Long.valueOf(987_654_321_012L).equals(catalog4719.get("DpsPoint")), "0x4719 DpsPoint");
  }

  private static void verifyMilestonesDpsAndResetFlow() {
    AtomicLong nano = new AtomicLong(10_000L * SEC);
    AtomicLong wall = new AtomicLong(1_760_000_000_000L);
    List<Packet> sent = new ArrayList<>();
    var controller =
        new AuthoritativeTimeAttackController(
            "Stage_Speed_01",
            "TA_RUN_100",
            120L,
            AuthoritativeTimeAttackController.DEFAULT_MILESTONES_SECONDS,
            nano::get,
            wall::get,
            sent::add);

    List<Packet> started = controller.start();
    require(started.size() == 2, "start must emit 2 packets");
    require(started.get(0).opcode() == 0xE25C, "first packet must be 0xE25C");
    require(started.get(1).opcode() == 0x2EB7, "second packet must be 0x2EB7");

    // Advance to 61s remaining -> no milestone yet
    nano.addAndGet(59L * SEC);
    require(controller.tick().isEmpty(), "no milestone at 61s remaining");

    // Advance through 60s, 30s, 10s, 5s, 3s, 1s milestones
    long[] remainingTargets = {60L, 30L, 10L, 5L, 3L, 1L};
    int milestoneCount = 0;
    for (long targetRemaining : remainingTargets) {
      nano.set(controller.deadlineNanos() - targetRemaining * SEC);
      List<Packet> tickPackets = controller.tick();
      require(tickPackets.size() == 1, "expected 1 milestone packet at " + targetRemaining + "s");
      require(tickPackets.get(0).opcode() == 0x2EB7, "milestone packet must be 0x2EB7");
      SpecialTimeAttackChange decoded =
          StageDynamicEventPushCodec_PR858.decodeSpecialTimeAttackChange(tickPackets.get(0).body());
      require(
          decoded.changeType() == AuthoritativeTimeAttackController.CHANGE_TYPE_MILESTONE,
          "milestone changeType mismatch");
      milestoneCount++;
      // Duplicate tick at same timestamp must not re-emit
      require(controller.tick().isEmpty(), "duplicate tick must not re-emit milestone");
    }
    require(milestoneCount == 6, "all 6 milestones must fire");

    // DPS updates emit 0x4719 only on change
    List<Packet> dps1 = controller.recordDps(125_000L);
    require(dps1.size() == 1 && dps1.get(0).opcode() == 0x4719, "DPS push must emit 0x4719");
    require(controller.recordDps(125_000L).isEmpty(), "identical DPS must not re-emit");
    List<Packet> dps2 = controller.recordDps(250_000L);
    require(dps2.size() == 1, "updated DPS must emit 0x4719");
    require(
        StageDynamicEventPushCodec_PR858.decodeDpsStageInfosChange(dps2.get(0).body()).dpsPoint()
            == 250_000L,
        "DPS value mismatch");

    // Reset emits 0xF51E
    List<Packet> resetPackets = controller.reset();
    require(resetPackets.size() == 1 && resetPackets.get(0).opcode() == 0xF51E, "reset emits 0xF51E");
    require(!controller.isTimedOut() && !controller.isCleared(), "reset must clear flags");
  }

  private static void verifyTimeoutSingleEmitAndWallClockRollbackImmunity() {
    AtomicLong nano = new AtomicLong(500L * SEC);
    AtomicLong wall = new AtomicLong(1_760_000_000_000L);
    List<Packet> sent = new ArrayList<>();
    var controller =
        new AuthoritativeTimeAttackController(
            "Stage_Boss_Timeout",
            "TA_BOSS_01",
            30L,
            AuthoritativeTimeAttackController.DEFAULT_MILESTONES_SECONDS,
            nano::get,
            wall::get,
            sent::add);

    controller.start();
    // Simulate malicious client or NTP rollback turning wall clock back 2 hours
    wall.addAndGet(-7_200_000L);
    // Advance monotonic clock to exact deadline
    nano.set(controller.deadlineNanos());

    List<Packet> timeoutPackets = controller.tick();
    require(timeoutPackets.size() == 1, "timeout must emit 1 packet");
    require(timeoutPackets.get(0).opcode() == 0xDF84, "timeout packet must be 0xDF84");
    PopStageClose close =
        StageDynamicEventPushCodec_PR858.decodePopStageClose(timeoutPackets.get(0).body());
    require(
        List.of("Stage_Boss_Timeout").equals(close.closedPopStages()),
        "closedPopStages must contain timed-out stageId");
    require(controller.isTimedOut() && controller.isClosedByTimeout(), "closedByTimeout must be true");

    // Repeated ticks, late DPS, and late clear checks must NEVER emit a second 0xDF84
    nano.addAndGet(15L * SEC);
    require(controller.tick().isEmpty(), "second tick after timeout must emit nothing");
    require(controller.recordDps(999_999L).isEmpty(), "DPS after timeout must be suppressed");
    require(!controller.canAcceptClear(), "canAcceptClear must reject after timeout");
    expectTimeoutException(() -> controller.assertClearAllowed(), "assertClearAllowed must throw");
    expectTimeoutException(() -> controller.completeClear(), "completeClear must throw");

    long closeCount = sent.stream().filter(pkt -> pkt.opcode() == 0xDF84).count();
    require(closeCount == 1L, "0xDF84 must be emitted exactly once, got " + closeCount);
  }

  private static void verifyLateClearWithoutPriorTickTriggersCloseAndRejects() {
    AtomicLong nano = new AtomicLong(1_000L * SEC);
    AtomicLong wall = new AtomicLong(1_760_000_000_000L);
    List<Packet> sent = new ArrayList<>();
    var controller =
        new AuthoritativeTimeAttackController(
            "Stage_NoTick_LateClear",
            "TA_NOTICK_01",
            60L,
            AuthoritativeTimeAttackController.DEFAULT_MILESTONES_SECONDS,
            nano::get,
            wall::get,
            sent::add);

    controller.start();
    // Client freezes local timer; server tick hasn't run yet, but monotonic clock passed deadline
    nano.set(controller.deadlineNanos() + 1L);
    expectTimeoutException(
        () -> controller.assertClearAllowed(), "late clear without tick must be rejected");
    require(controller.isClosedByTimeout(), "assertClearAllowed must latch closedByTimeout");

    // Second late clear attempt must also be rejected without emitting duplicate 0xDF84
    require(!controller.canAcceptClear(), "subsequent canAcceptClear must return false");
    long closeCount = sent.stream().filter(pkt -> pkt.opcode() == 0xDF84).count();
    require(closeCount == 1L, "0xDF84 must be backfilled exactly once, got " + closeCount);
  }

  private static void verifyInTimeClearSucceedsAndPreventsPostClearTimeout() {
    AtomicLong nano = new AtomicLong(2_000L * SEC);
    AtomicLong wall = new AtomicLong(1_760_000_000_000L);
    List<Packet> sent = new ArrayList<>();
    var controller =
        new AuthoritativeTimeAttackController(
            "Stage_Clear_OK",
            "TA_CLEAR_01",
            60L,
            AuthoritativeTimeAttackController.DEFAULT_MILESTONES_SECONDS,
            nano::get,
            wall::get,
            sent::add);

    controller.start();
    nano.set(controller.deadlineNanos() - 1L);
    require(controller.canAcceptClear(), "1ns before deadline must allow clear");
    List<Packet> clearPackets = controller.completeClear();
    require(clearPackets.size() == 1 && clearPackets.get(0).opcode() == 0x2EB7, "clear emits 0x2EB7");
    SpecialTimeAttackChange done =
        StageDynamicEventPushCodec_PR858.decodeSpecialTimeAttackChange(clearPackets.get(0).body());
    require(done.complete() && done.completedTimeMicros() > 0L, "completion fields must be set");
    require(controller.isCleared() && !controller.isClosedByTimeout(), "cleared flag mismatch");

    // Advancing past deadline after clear must NOT emit 0xDF84
    nano.set(controller.deadlineNanos() + 10L * SEC);
    require(controller.tick().isEmpty(), "post-clear tick must emit nothing");
    require(!controller.isClosedByTimeout(), "post-clear must remain not timed out");
    long closeCount = sent.stream().filter(pkt -> pkt.opcode() == 0xDF84).count();
    require(closeCount == 0L, "cleared stage must never emit 0xDF84");
  }

  private static void verifyNanoWrapAroundSafety() {
    // Start 5 seconds before Long.MAX_VALUE so deadline wraps into negative long territory
    AtomicLong nano = new AtomicLong(Long.MAX_VALUE - 5L * SEC);
    AtomicLong wall = new AtomicLong(1_760_000_000_000L);
    List<Packet> sent = new ArrayList<>();
    var controller =
        new AuthoritativeTimeAttackController(
            "Stage_Wrap",
            "TA_WRAP_01",
            10L,
            new long[] {5L, 1L},
            nano::get,
            wall::get,
            sent::add);

    controller.start();
    // 1 second before wrap (still 6s remaining)
    nano.set(Long.MAX_VALUE - 1L * SEC);
    require(controller.canAcceptClear(), "before wrap deadline must allow clear");

    // 4 seconds after wrap (1s remaining)
    nano.set(Long.MIN_VALUE + 4L * SEC);
    require(controller.canAcceptClear(), "after wrap but before deadline must allow clear");

    // 5 seconds after wrap (at/past deadline)
    nano.set(controller.deadlineNanos());
    require(!controller.canAcceptClear(), "at wrapped deadline must reject clear");
    require(controller.isClosedByTimeout(), "wrapped deadline must latch timeout");
  }

  private static void verifySingleTickCrossingMultipleMilestonesEmitsOneFrame() {
    AtomicLong nano = new AtomicLong(3_000L * SEC);
    AtomicLong wall = new AtomicLong(1_760_000_000_000L);
    List<Packet> sent = new ArrayList<>();
    var controller =
        new AuthoritativeTimeAttackController(
            "Stage_MultiMilestone",
            "TA_COALESCE_01",
            120L,
            AuthoritativeTimeAttackController.DEFAULT_MILESTONES_SECONDS,
            nano::get,
            wall::get,
            sent::add);

    controller.start();
    // 70s remaining -> before 60s milestone
    nano.set(controller.deadlineNanos() - 70L * SEC);
    require(controller.tick().isEmpty(), "70s remaining must emit 0 milestone frames");

    // Jump in a single tick from 70s remaining directly to 8s remaining (crossing 60s/30s/10s)
    nano.set(controller.deadlineNanos() - 8L * SEC);
    List<Packet> coalesced = controller.tick();
    require(coalesced.size() == 1, "crossing 60s/30s/10s in one tick must emit exactly 1 frame");
    require(coalesced.get(0).opcode() == 0x2EB7, "coalesced milestone frame must be 0x2EB7");
    SpecialTimeAttackChange decoded =
        StageDynamicEventPushCodec_PR858.decodeSpecialTimeAttackChange(coalesced.get(0).body());
    require(
        decoded.changeType() == AuthoritativeTimeAttackController.CHANGE_TYPE_MILESTONE,
        "coalesced frame must be CHANGE_TYPE_MILESTONE");

    // Repeating tick at 8s remaining must not re-emit; 5s milestone must still fire next
    require(controller.tick().isEmpty(), "repeat tick at 8s remaining must emit nothing");
    nano.set(controller.deadlineNanos() - 5L * SEC);
    List<Packet> nextMilestone = controller.tick();
    require(nextMilestone.size() == 1 && nextMilestone.get(0).opcode() == 0x2EB7,
        "next uncrossed 5s milestone must still emit 1 frame");
  }

  private static void expectTimeoutException(Runnable action, String message) {
    try {
      action.run();
    } catch (TimeAttackTimeoutException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
