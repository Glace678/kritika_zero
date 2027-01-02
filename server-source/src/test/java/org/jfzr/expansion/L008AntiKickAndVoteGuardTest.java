// 【模块职责】L008 反黑装备状态机、0xD9CF 权限/阈值钳制、投票活性与托管分账上限的红队攻防自动化测试。
// 【上游入口与下游输出】独立 main 入口，使用隔离临时 SQLite 库验证所有红队探针与既有防线回归，不触碰生产库。
// 【线程模型与不变量】单 JVM 串行执行；测试结束后恢复 RaidInstanceService 事件监听器与系统属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增 L008 拦截规则或分账逻辑后在此补充正向与对抗断言。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l008.L008AntiKickPolicyEngine;
import org.jfzr.expansion.l008.L008RaidGuardStore;
import org.jfzr.expansion.l008.L008RaidGuardStore.GuardState;
import org.jfzr.expansion.l008.L008RaidGuardStore.LootCapQuote;
import org.jfzr.expansion.l008.L008TimeoutAndVoteCoordinator;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService;

public final class L008AntiKickAndVoteGuardTest {
  private L008AntiKickAndVoteGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l008-antikick-test-");
    Path dbPath = dir.resolve("l008_guard.db");
    RaidInstanceService.RaidEventListener originalListener = RaidInstanceService.eventListener();
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      RaidInstanceService.setEventListener(
          L008TimeoutAndVoteCoordinator.createEventListener(dao, originalListener));
      testBossLowHpAndSettlementHardLock(dao);
      testFinalPhaseFallbackLock(dao);
      testTwoPlayerInstantKickBlocked(dao);
      testRemoveTimeoutLeaderAndGraceClamping(dao);
      testStaleVoteCleanupAndGhostVoterPruning(dao);
      testDelayedMembersExcludedFromVoteDenominator(dao);
      testEscrowAntiArbitrageLootCapAndLeecherFilter(dao);
      testBaselineDefensesStateCheckAndRollbackFlag(dao);
      testFinalPhaseHardLockNotBypassedByEarlyHpReport(dao);
      testDelayedMemberBarredAndRejectVoteNeverKicks(dao);
      testLeaderTransferVoteRaceDoubleLayerDefense(dao, originalListener);
      testPersistentKickCooldownDualDimensionAndRestart(dao, dbPath);
    } finally {
      RaidInstanceService.setEventListener(originalListener);
      System.clearProperty(L008AntiKickPolicyEngine.FLAG_ENABLED);
      System.clearProperty(L008TimeoutAndVoteCoordinator.PROP_DISCONNECT_GRACE_MS);
      System.clearProperty(L008RaidGuardStore.PROP_KICK_INITIATOR_COOLDOWN_MS);
      System.clearProperty(L008RaidGuardStore.PROP_KICK_TARGET_COOLDOWN_MS);
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: L008AntiKickAndVoteGuardTest (all 12 suites passed)");
  }

  private static void testBossLowHpAndSettlementHardLock(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = createStartedRaid(dao, 8101, 4, wk, 3);
    long now = 1_700_000_000_000L;
    RaidInstanceService.recordMemberDamage(dao, raid, 8104, 9_990_000L);

    GuardState healthy = L008RaidGuardStore.updateBossHpRatio(dao, raid, 5_000, now);
    check(healthy != null && !healthy.antikickLocked(), "50% HP stays unlocked");

    List<Packet> notices = new ArrayList<>();
    Map<String, Object> startVote = intercept(
        dao, 8101, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8104L), notices, now);
    check(Integer.valueOf(0).equals(startVote.get("Result")), "vote initiated at 50% HP");

    GuardState lowHp = L008RaidGuardStore.updateBossHpRatio(dao, raid, 3_000, now + 100);
    check(lowHp != null && lowHp.antikickLocked(), "30% HP activates antikick_locked");

    GuardState healed = L008RaidGuardStore.updateBossHpRatio(dao, raid, 8_000, now + 200);
    check(healed != null && healed.antikickLocked(), "antikick_locked is monotonic and cannot unlock");

    Map<String, Object> answerAfterLock = intercept(
        dao, 8102, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}, notices, now + 300);
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(answerAfterLock.get("Result")),
        "pending vote settlement blocked under 30% HP lock");
    check(notices.size() == 1 && notices.get(0).opcode() == L008AntiKickPolicyEngine.S2C_RAID_SYSTEM_MESSAGE,
        "0xCD99 notice pushed on blocked vote answer");

    Map<String, Object> altAnswer = intercept(
        dao, 8103, L008AntiKickPolicyEngine.OP_ANSWER_KICK_ALT, new byte[] {1}, notices, now + 350);
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(altAnswer.get("Result")),
        "0x7CF9 alt vote answer blocked under 30% HP lock");

    Map<String, Object> kickBlocked = intercept(
        dao, 8101, L008AntiKickPolicyEngine.OP_KICK_MEMBER_ALT, u64Bytes(8104L), notices, now + 400);
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(kickBlocked.get("Result")),
        "0x7227 kick initiate blocked under 30% HP lock");
    check(memberCount(dao, raid) == 4, "all 4 members retained under low-HP lock");
    check(memberDamage(dao, raid, 8104) == 9_990_000L, "target damage retained under low-HP lock");
    var escrow = L008RaidGuardStore.loadEscrow(dao, raid, 8104);
    check(escrow != null && escrow.peakDamageDealt() == 9_990_000L, "target damage escrowed on block");

    int raid2 = createStartedRaid(dao, 8151, 4, wk, 3);
    L008RaidGuardStore.engageSettlementLock(dao, raid2, 30_000L, now);
    List<Packet> settleNotices = new ArrayList<>();
    Map<String, Object> settleKick = intercept(
        dao, 8151, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8154L), settleNotices, now + 5_000L);
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(settleKick.get("Result")),
        "settlement countdown lock blocks kick");
    check(settleNotices.size() == 1 && settleNotices.get(0).opcode() == 0xCD99,
        "settlement lock emits 0xCD99 notice");

    L008RaidGuardStore.resetOnRaidRetry(dao, raid2, now + 40_000L);
    GuardState reset = L008RaidGuardStore.loadGuardState(dao, raid2);
    check(reset != null && !reset.antikickLocked(), "resetOnRaidRetry clears lock");
  }

  private static void testFinalPhaseFallbackLock(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = createStartedRaid(dao, 8201, 4, wk, 3);
    long now = 1_700_000_100_000L;
    RaidInstanceService.completeCurrentStage(dao, raid, "stage_2", 100);
    List<Packet> notices = new ArrayList<>();
    Map<String, Object> res = intercept(
        dao, 8201, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8204L), notices, now);
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(res.get("Result")),
        "final-phase fallback lock triggers when no Boss HP reported");
    check(notices.size() == 1 && notices.get(0).opcode() == 0xCD99,
        "final-phase fallback emits 0xCD99 notice");
  }

  private static void testTwoPlayerInstantKickBlocked(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = createStartedRaid(dao, 8301, 2, wk, 3);
    long now = 1_700_000_200_000L;
    RaidInstanceService.recordMemberDamage(dao, raid, 8302, 9_990_000L);
    L008RaidGuardStore.updateBossHpRatio(dao, raid, 9_000, now);

    Map<String, Object> kickRes = intercept(
        dao, 8301, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8302L), null, now);
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(kickRes.get("Result")),
        "PROBE3: 2-player IN_PROGRESS instant kick rejected");
    check(memberCount(dao, raid) == 2, "PROBE3: membersAfter == 2");
    check(memberDamage(dao, raid, 8302) == 9_990_000L, "PROBE3: carry damage preserved");
  }

  private static void testRemoveTimeoutLeaderAndGraceClamping(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = createStartedRaid(dao, 8401, 3, wk, 3);
    long now = 1_700_000_300_000L;
    RaidInstanceService.recordMemberDamage(dao, raid, 8403, 500_000L);
    check(RaidInstanceService.markMemberDelayed(dao, raid, 8403, now - 50L), "8403 delayed 50ms ago");

    Map<String, Object> nonLeader = intercept(
        dao, 8402, RaidInstanceService.OP_REMOVE_TIMEOUT, u64Bytes(1L), null, now);
    check(Integer.valueOf(1).equals(nonLeader.get("Result")),
        "PROBE4: non-leader 0xD9CF rejected");
    check(memberCount(dao, raid) == 3, "PROBE4: non-leader removed 0 members");

    Map<String, Object> leaderTooEarly = intercept(
        dao, 8401, RaidInstanceService.OP_REMOVE_TIMEOUT, u64Bytes(1L), null, now);
    check(Integer.valueOf(1).equals(leaderTooEarly.get("Result")),
        "PROBE4: leader 0xD9CF with client thresholdMs=1 rejected at 50ms");
    check(memberCount(dao, raid) == 3, "PROBE4: 50ms delayed member still protected");

    Map<String, Object> leaderAfterGrace = intercept(
        dao, 8401, RaidInstanceService.OP_REMOVE_TIMEOUT, u64Bytes(1L), null, now + 180_000L);
    check(Integer.valueOf(0).equals(leaderAfterGrace.get("Result")),
        "PROBE4: leader 0xD9CF succeeds after >= 180_000ms");
    check(Integer.valueOf(1).equals(leaderAfterGrace.get("RemovedCount")), "RemovedCount == 1");
    check(memberCount(dao, raid) == 2, "timed-out member removed after 180s grace");
    var esc = L008RaidGuardStore.loadEscrow(dao, raid, 8403);
    check(esc != null && esc.peakDamageDealt() == 500_000L, "timed-out member damage escrowed");
  }

  private static void testStaleVoteCleanupAndGhostVoterPruning(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = createStartedRaid(dao, 8501, 5, wk, 3);
    long now = 1_700_000_400_000L;
    L008RaidGuardStore.updateBossHpRatio(dao, raid, 9_000, now);

    Map<String, Object> vote1 = intercept(
        dao, 8501, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8504L), null, now);
    check(Integer.valueOf(0).equals(vote1.get("Result")), "initial vote against 8504 started");
    check(voteCount(dao, raid) == 1, "vote row exists");

    check(leaveRaidViaPacket(dao, 8504), "target 8504 left raid");
    check(voteCount(dao, raid) == 0, "PROBE6: stale raid_kick_vote cleared immediately on target leave");

    Map<String, Object> vote2 = intercept(
        dao, 8501, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8505L), null, now + 10);
    check(Integer.valueOf(0).equals(vote2.get("Result")),
        "PROBE6: new vote against 8505 succeeds with 0 delay");

    check(leaveRaidViaPacket(dao, 8501), "initiator 8501 left raid");
    String yesAfterLeave = yesVoters(dao, raid);
    check(!yesAfterLeave.contains("8501"), "ghost voter 8501 pruned from yes_voters");
  }

  private static void testDelayedMembersExcludedFromVoteDenominator(P12WaveStateDao dao)
      throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = createStartedRaid(dao, 8601, 5, wk, 3);
    long now = 1_700_000_500_000L;
    L008RaidGuardStore.updateBossHpRatio(dao, raid, 9_000, now);

    check(RaidInstanceService.markMemberDelayed(dao, raid, 8604, now - 5_000L), "8604 delayed");
    check(RaidInstanceService.markMemberDelayed(dao, raid, 8605, now - 5_000L), "8605 delayed");

    Map<String, Object> init = intercept(
        dao, 8601, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8603L), null, now);
    check(Integer.valueOf(0).equals(init.get("Result")), "8601 initiated vote against 8603");

    Map<String, Object> pass = intercept(
        dao, 8602, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}, null, now + 10);
    check(Integer.valueOf(0).equals(pass.get("Result"))
        && Integer.valueOf(1).equals(pass.get("VoteResult")),
        "PROBE7: unanimous online voters (2/2) pass vote despite 2 delayed members");
    check(memberCount(dao, raid) == 4, "PROBE7: target 8603 removed");
  }

  private static void testEscrowAntiArbitrageLootCapAndLeecherFilter(P12WaveStateDao dao)
      throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = createStartedRaid(dao, 8701, 4, wk, 3);
    long now = 1_700_000_600_000L;
    L008RaidGuardStore.updateBossHpRatio(dao, raid, 9_000, now);

    RaidInstanceService.recordMemberDamage(dao, raid, 8701, 5_000_000L);
    RaidInstanceService.recordMemberDamage(dao, raid, 8702, 4_000_000L);
    RaidInstanceService.recordMemberDamage(dao, raid, 8703, 3_000_000L);
    RaidInstanceService.recordMemberDamage(dao, raid, 8704, 1L); // PROBE8 1-damage leecher

    L008RaidGuardStore.syncRaidEscrowFromMembers(dao, raid, 1_000L, now);
    LootCapQuote beforeKick = L008RaidGuardStore.computeAntiArbitrageLootCap(
        dao, raid, 30_000L, 300L, 1_000L);
    check(beforeKick.remainingEligibleCount() == 3 && beforeKick.protectedEscrowCount() == 3,
        "PROBE8: 1-damage leecher excluded from eligible denominator");
    check(beforeKick.maxGoldPerMember() == 10_000L && beforeKick.maxDiaPerMember() == 100L,
        "baseline cap is 10000 gold / 100 dia across 3 real contributors");

    check(Integer.valueOf(0).equals(
        intercept(dao, 8701, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8703L), null, now).get("Result")),
        "start vote against 8703");
    check(Integer.valueOf(1).equals(
        intercept(dao, 8702, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}, null, now + 5).get("VoteResult")),
        "kick 8703 passed");

    LootCapQuote afterKick = L008RaidGuardStore.computeAntiArbitrageLootCap(
        dao, raid, 30_000L, 300L, 1_000L);
    check(afterKick.remainingEligibleCount() == 2 && afterKick.protectedEscrowCount() == 3,
        "escrow preserves original 3-contributor denominator");
    check(afterKick.effectiveDenominator() == 3, "effectiveDenominator == max(2, 3) == 3");
    check(afterKick.maxGoldPerMember() == 10_000L && afterKick.maxDiaPerMember() == 100L,
        "kicking contributor cannot inflate remaining members' gold/dia share");
  }

  private static void testBaselineDefensesStateCheckAndRollbackFlag(P12WaveStateDao dao)
      throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = createStartedRaid(dao, 8801, 4, wk, 3);
    long now = 1_700_000_700_000L;
    L008RaidGuardStore.updateBossHpRatio(dao, raid, 9_000, now);

    check(Integer.valueOf(1).equals(
        intercept(dao, 8801, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8801L), null, now).get("Result")),
        "self-kick rejected");
    check(Integer.valueOf(1).equals(
        intercept(dao, 8802, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8801L), null, now).get("Result")),
        "kick leader rejected");

    PacketWriter tampered = new PacketWriter().u64(8804L).u32(raid + 999);
    check(Integer.valueOf(1).equals(
        intercept(dao, 8801, RaidInstanceService.OP_KICK_MEMBER, tampered.toByteArray(), null, now).get("Result")),
        "cross-instance raidSerial tampering rejected");

    check(Integer.valueOf(0).equals(
        intercept(dao, 8801, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8804L), null, now).get("Result")),
        "valid kick vote started");
    check(Integer.valueOf(1).equals(
        intercept(dao, 8801, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}, null, now + 5).get("Result")),
        "duplicate vote by initiator rejected");

    // Force same account_id on 8802 as 8801 to verify single-account duplicate vote block
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE raid_member SET account_id=? WHERE raid_serial=? AND character_id=?")) {
        ps.setLong(1, 88010L);
        ps.setInt(2, raid);
        ps.setInt(3, 8802);
        ps.executeUpdate();
      }
      return null;
    });
    check(Integer.valueOf(1).equals(
        intercept(dao, 8802, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}, null, now + 10).get("Result")),
        "same-account alt duplicate vote rejected");

    // Force raid state to CLEARED and verify vote answer is rejected
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE raid_instance SET state='CLEARED' WHERE raid_serial=?")) {
        ps.setInt(1, raid);
        ps.executeUpdate();
      }
      return null;
    });
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(
        intercept(dao, 8803, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}, null, now + 15).get("Result")),
        "vote answer in CLEARED state rejected");

    System.setProperty(L008AntiKickPolicyEngine.FLAG_ENABLED, "false");
    Map<String, Object> ov = new LinkedHashMap<>();
    boolean handled = L008AntiKickPolicyEngine.tryIntercept(
        dao, 8801, null, new Packet(RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8804L)), ov);
    check(!handled, "rollback flag -Djfzr.l008.antikick.enabled=false disables interception");
    System.clearProperty(L008AntiKickPolicyEngine.FLAG_ENABLED);
  }

  private static void testFinalPhaseHardLockNotBypassedByEarlyHpReport(P12WaveStateDao dao)
      throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = createStartedRaid(dao, 8901, 4, wk, 3);
    long now = 1_700_001_000_000L;
    RaidInstanceService.recordMemberDamage(dao, raid, 8904, 8_880_000L);
    GuardState p1 = L008RaidGuardStore.updateBossHpRatio(dao, raid, 9_000, now);
    check(p1 != null && !p1.antikickLocked(), "DEFECT-1: P1 90% HP creates unlocked guard row");

    // Advance raid to final phase (current_phase = 2 = max_phases - 1)
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE raid_instance SET current_phase=2 WHERE raid_serial=?")) {
        ps.setInt(1, raid);
        ps.executeUpdate();
      }
      return null;
    });

    List<Packet> notices = new ArrayList<>();
    Map<String, Object> kick1 = intercept(
        dao, 8901, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8904L), notices, now + 100);
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(kick1.get("Result")),
        "DEFECT-1: 0x4701 blocked in final phase even after P1 90% HP report");
    check(notices.size() == 1 && notices.get(0).opcode() == L008AntiKickPolicyEngine.S2C_RAID_SYSTEM_MESSAGE,
        "DEFECT-1: 0xCD99 notice pushed on 0x4701 final-phase block");

    Map<String, Object> kick2 = intercept(
        dao, 8901, L008AntiKickPolicyEngine.OP_KICK_MEMBER_ALT, u64Bytes(8904L), notices, now + 200);
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(kick2.get("Result")),
        "DEFECT-1: 0x7227 blocked in final phase even after P1 90% HP report");
    check(memberCount(dao, raid) == 4, "DEFECT-1: target member preserved");
    var escrow = L008RaidGuardStore.loadEscrow(dao, raid, 8904);
    check(escrow != null && escrow.peakDamageDealt() == 8_880_000L,
        "DEFECT-1: target damage escrowed on final-phase block");

    // Non-final phase (current_phase = 0) at 50% HP must still allow initiating vote
    int nonFinalRaid = createStartedRaid(dao, 8921, 4, wk, 3);
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE raid_instance SET current_phase=0 WHERE raid_serial=?")) {
        ps.setInt(1, nonFinalRaid);
        ps.executeUpdate();
      }
      return null;
    });
    L008RaidGuardStore.updateBossHpRatio(dao, nonFinalRaid, 5_000, now);
    Map<String, Object> allowed = intercept(
        dao, 8921, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8924L), null, now + 300);
    check(Integer.valueOf(0).equals(allowed.get("Result")),
        "DEFECT-1: non-final phase at 50% HP still allows kick vote");
  }

  private static void testDelayedMemberBarredAndRejectVoteNeverKicks(P12WaveStateDao dao)
      throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid3 = createStartedRaid(dao, 9001, 3, wk, 3);
    long now = 1_700_001_100_000L;
    L008RaidGuardStore.updateBossHpRatio(dao, raid3, 9_000, now);

    // A(9001) initiates kick against C(9003), then B(9002) becomes delayed
    Map<String, Object> init3 = intercept(
        dao, 9001, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(9003L), null, now);
    check(Integer.valueOf(0).equals(init3.get("Result")), "DEFECT-2: 3-player kick vote initiated");
    check(RaidInstanceService.markMemberDelayed(dao, raid3, 9002, now + 10), "DEFECT-2: B marked delayed");

    Map<String, Object> delayedNo = intercept(
        dao, 9002, RaidInstanceService.OP_ANSWER_KICK, new byte[] {0}, null, now + 20);
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(delayedNo.get("Result"))
        && Integer.valueOf(0).equals(delayedNo.get("VoteResult")),
        "DEFECT-2: delayed B reject vote rejected with Result=6 VoteResult=0");
    check(memberCount(dao, raid3) == 3, "DEFECT-2: C remains member after delayed B reject vote");

    Map<String, Object> delayedYes = intercept(
        dao, 9002, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}, null, now + 30);
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(delayedYes.get("Result"))
        && Integer.valueOf(0).equals(delayedYes.get("VoteResult")),
        "DEFECT-2: delayed B approve vote rejected with Result=6 VoteResult=0");
    check(memberCount(dao, raid3) == 3, "DEFECT-2: C remains member after delayed B approve vote");

    // Delayed member directly initiating OP_KICK_MEMBER must also be rejected with Result=6
    Map<String, Object> delayedInit = intercept(
        dao, 9002, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(9003L), null, now + 40);
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(delayedInit.get("Result")),
        "DEFECT-2: delayed member initiating kick returns Result=6");

    // 4-player raid (A=9011, B=9012, C=9013, D=9014): A kicks D, B delayed, online C votes NO
    int raid4 = createStartedRaid(dao, 9011, 4, wk, 3);
    L008RaidGuardStore.updateBossHpRatio(dao, raid4, 9_000, now);
    check(Integer.valueOf(0).equals(
        intercept(dao, 9011, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(9014L), null, now).get("Result")),
        "DEFECT-2: 4-player kick vote initiated");
    check(RaidInstanceService.markMemberDelayed(dao, raid4, 9012, now + 10), "DEFECT-2: B delayed in 4p");

    Map<String, Object> onlineNo = intercept(
        dao, 9013, RaidInstanceService.OP_ANSWER_KICK, new byte[] {0}, null, now + 20);
    int vr = ((Number) onlineNo.get("VoteResult")).intValue();
    check(Integer.valueOf(0).equals(onlineNo.get("Result")) && (vr == 2 || vr == 0),
        "DEFECT-2: online C reject vote yields VoteResult=2 or 0, never 1 (actual=" + vr + ")");
    check(memberCount(dao, raid4) == 4, "DEFECT-2: D remains member after online C reject vote");
  }

  private static void testLeaderTransferVoteRaceDoubleLayerDefense(
      P12WaveStateDao dao, RaidInstanceService.RaidEventListener originalListener) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    long now = 1_700_001_200_000L;

    // Path A: With L008TimeoutAndVoteCoordinator event listener wired
    int raidA = createStartedRaid(dao, 9101, 3, wk, 3);
    L008RaidGuardStore.updateBossHpRatio(dao, raidA, 9_000, now);
    check(Integer.valueOf(0).equals(
        intercept(dao, 9101, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(9102L), null, now).get("Result")),
        "DEFECT-3A: 9101 initiates kick vote against 9102");
    check(voteCount(dao, raidA) == 1, "DEFECT-3A: active vote exists before leader transfer");

    check(changeLeaderViaPacket(dao, 9101, 9102), "DEFECT-3A: 0xD5DC transfers leader to 9102");
    check(voteCount(dao, raidA) == 0, "DEFECT-3A: LEADER_CHANGED auto-clears active vote targeting new leader");
    Map<String, Object> voteAfterA = intercept(
        dao, 9103, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}, null, now + 50);
    check(!Integer.valueOf(0).equals(voteAfterA.get("Result")),
        "DEFECT-3A: 9103 vote fails after LEADER_CHANGED cleared vote");
    check(leaderId(dao, raidA) == 9102 && isMember(dao, raidA, 9102),
        "DEFECT-3A: new leader 9102 remains leader and member");

    // Path B: Without L008 event listener (in-tx leaderId == targetId fallback defense)
    RaidInstanceService.setEventListener(originalListener);
    try {
      int raidB = createStartedRaid(dao, 9111, 3, wk, 3);
      L008RaidGuardStore.updateBossHpRatio(dao, raidB, 9_000, now);
      check(Integer.valueOf(0).equals(
          intercept(dao, 9111, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(9112L), null, now).get("Result")),
          "DEFECT-3B: 9111 initiates kick vote against 9112");
      check(changeLeaderViaPacket(dao, 9111, 9112), "DEFECT-3B: 0xD5DC transfers leader to 9112 without listener");
      check(voteCount(dao, raidB) == 1, "DEFECT-3B: stale vote still exists without listener");

      Map<String, Object> voteAfterB = intercept(
          dao, 9113, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}, null, now + 50);
      check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(voteAfterB.get("Result")),
          "DEFECT-3B: in-tx leaderId==targetId check blocks vote with Result=6");
      check(voteCount(dao, raidB) == 0, "DEFECT-3B: in-tx fallback clears stale vote");
      check(leaderId(dao, raidB) == 9112 && isMember(dao, raidB, 9112),
          "DEFECT-3B: new leader 9112 remains leader and member");
    } finally {
      RaidInstanceService.setEventListener(
          L008TimeoutAndVoteCoordinator.createEventListener(dao, originalListener));
    }
  }

  private static void testPersistentKickCooldownDualDimensionAndRestart(
      P12WaveStateDao dao, Path dbPath) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = createStartedRaid(dao, 9201, 4, wk, 3);
    long now = 1_700_001_300_000L;
    L008RaidGuardStore.updateBossHpRatio(dao, raid, 9_000, now);

    // A(9201) initiates kick against C(9203); B(9202) and D(9204) reject -> VoteResult=2
    check(Integer.valueOf(0).equals(
        intercept(dao, 9201, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(9203L), null, now).get("Result")),
        "DEFECT-4: A initiates kick against C");
    check(Integer.valueOf(0).equals(
        intercept(dao, 9202, RaidInstanceService.OP_ANSWER_KICK, new byte[] {0}, null, now + 10).get("VoteResult")),
        "DEFECT-4: first NO vote keeps pending");
    check(Integer.valueOf(2).equals(
        intercept(dao, 9204, RaidInstanceService.OP_ANSWER_KICK, new byte[] {0}, null, now + 20).get("VoteResult")),
        "DEFECT-4: second NO vote rejects kick");

    // Within 150ms: initiator cooldown blocks A->C and A->D; target cooldown blocks B->C
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(
        intercept(dao, 9201, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(9203L), null, now + 50).get("Result")),
        "DEFECT-4: A->C blocked within 150ms");
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(
        intercept(dao, 9201, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(9204L), null, now + 100).get("Result")),
        "DEFECT-4: A->D blocked by initiator cooldown within 150ms");
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(
        intercept(dao, 9202, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(9203L), null, now + 150).get("Result")),
        "DEFECT-4: B->C blocked by target cooldown within 150ms");

    // Simulate process restart with fresh Database + P12WaveStateDao on the same SQLite file
    try (Database restartedDb = new Database(dbPath.toString())) {
      P12WaveStateDao restartedDao = new P12WaveStateDao(restartedDb);
      check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(
          intercept(restartedDao, 9201, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(9204L),
              null, now + 30_000L).get("Result")),
          "DEFECT-4: initiator cooldown persists across restart at now+30s");
      check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(
          intercept(restartedDao, 9202, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(9203L),
              null, now + 30_000L).get("Result")),
          "DEFECT-4: target cooldown persists across restart at now+30s");
      check(Integer.valueOf(0).equals(
          intercept(restartedDao, 9201, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(9203L),
              null, now + 61_000L).get("Result")),
          "DEFECT-4: kick allowed after 60s cooldown expires at now+61s");
    }

    // Trigger DISBANDED event and verify cooldown rows for raid are purged
    check(cooldownCount(dao, raid) > 0, "DEFECT-4: cooldown rows exist before DISBANDED");
    L008TimeoutAndVoteCoordinator.handleRaidEvent(
        dao, new RaidInstanceService.RaidEvent(
            RaidInstanceService.RaidEventType.DISBANDED, raid, 9201, 0, "", now + 62_000L));
    check(cooldownCount(dao, raid) == 0, "DEFECT-4: DISBANDED clears l008_raid_kick_cooldown for raid");

    // Verify 0ms config disables throttling without code change
    System.setProperty(L008RaidGuardStore.PROP_KICK_INITIATOR_COOLDOWN_MS, "0");
    System.setProperty(L008RaidGuardStore.PROP_KICK_TARGET_COOLDOWN_MS, "0");
    try {
      int raidNoCd = createStartedRaid(dao, 9221, 4, wk, 3);
      L008RaidGuardStore.updateBossHpRatio(dao, raidNoCd, 9_000, now);
      check(Integer.valueOf(0).equals(
          intercept(dao, 9221, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(9223L), null, now).get("Result")),
          "DEFECT-4: kick started with 0ms cooldown");
      intercept(dao, 9222, RaidInstanceService.OP_ANSWER_KICK, new byte[] {0}, null, now + 5);
      intercept(dao, 9224, RaidInstanceService.OP_ANSWER_KICK, new byte[] {0}, null, now + 10);
      check(Integer.valueOf(0).equals(
          intercept(dao, 9221, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(9223L), null, now + 20).get("Result")),
          "DEFECT-4: 0ms cooldown allows immediate re-initiate");
    } finally {
      System.clearProperty(L008RaidGuardStore.PROP_KICK_INITIATOR_COOLDOWN_MS);
      System.clearProperty(L008RaidGuardStore.PROP_KICK_TARGET_COOLDOWN_MS);
    }
  }

  private static int createStartedRaid(
      P12WaveStateDao dao, int baseCharId, int size, String weekKey, int maxPhases) {
    int raid = RaidInstanceService.createRaid(
        dao, baseCharId, baseCharId * 10L, "L" + baseCharId, "TestRaid", "RgRd01", maxPhases);
    check(raid > 0, "raid created");
    for (int i = 1; i < size; i++) {
      int cid = baseCharId + i;
      check(RaidInstanceService.joinRaid(dao, raid, cid, cid * 10L, "M" + cid, i + 1, weekKey),
          "member joined: " + cid);
    }
    check(RaidInstanceService.startRaid(dao, raid, baseCharId, weekKey), "raid started");
    return raid;
  }

  private static Map<String, Object> intercept(
      P12WaveStateDao dao, int charId, int opcode, byte[] body,
      List<Packet> noticeSink, long nowMs) {
    Map<String, Object> ov = new LinkedHashMap<>();
    boolean handled = L008AntiKickPolicyEngine.tryIntercept(
        dao, charId, null, new Packet(opcode, body), ov,
        noticeSink != null ? noticeSink::add : null, nowMs);
    check(handled, "expected L008 to handle opcode 0x" + Integer.toHexString(opcode));
    return ov;
  }

  private static boolean leaveRaidViaPacket(P12WaveStateDao dao, int characterId) {
    Map<String, Object> ov = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, characterId, null, new Packet(RaidInstanceService.OP_LEAVE_RAID, new byte[0]), ov);
    return Integer.valueOf(0).equals(ov.get("Result"));
  }

  private static boolean changeLeaderViaPacket(P12WaveStateDao dao, int actorId, int newLeaderId) {
    Map<String, Object> ov = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, actorId, null, new Packet(RaidInstanceService.OP_CHANGE_LEADER, u64Bytes(newLeaderId)), ov);
    return Integer.valueOf(0).equals(ov.get("Result"));
  }

  private static byte[] u64Bytes(long v) {
    return new PacketWriter().u64(v).toByteArray();
  }

  private static long memberCount(P12WaveStateDao dao, int raidSerial) throws Exception {
    return scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raidSerial);
  }

  private static boolean isMember(P12WaveStateDao dao, int raidSerial, int charId) throws Exception {
    return scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raidSerial
        + " AND character_id=" + charId) > 0;
  }

  private static long leaderId(P12WaveStateDao dao, int raidSerial) throws Exception {
    return scalarLong(dao, "SELECT leader_id FROM raid_instance WHERE raid_serial=" + raidSerial);
  }

  private static long cooldownCount(P12WaveStateDao dao, int raidSerial) throws Exception {
    return scalarLong(dao, "SELECT COUNT(*) FROM l008_raid_kick_cooldown WHERE raid_serial=" + raidSerial);
  }

  private static long memberDamage(P12WaveStateDao dao, int raidSerial, int charId) throws Exception {
    return scalarLong(dao, "SELECT damage_dealt FROM raid_member WHERE raid_serial=" + raidSerial
        + " AND character_id=" + charId);
  }

  private static long voteCount(P12WaveStateDao dao, int raidSerial) throws Exception {
    return scalarLong(dao, "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=" + raidSerial);
  }

  private static String yesVoters(P12WaveStateDao dao, int raidSerial) throws Exception {
    try (Connection c = dao.database().open();
        PreparedStatement ps = c.prepareStatement(
            "SELECT yes_voters FROM raid_kick_vote WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static long scalarLong(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection c = dao.database().open();
        PreparedStatement ps = c.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
  }
}
