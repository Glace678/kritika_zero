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
import org.jfzr.expansion.l008.L008KickWireAdapter;
import org.jfzr.expansion.l008.L008RaidGuardStore;
import org.jfzr.expansion.l008.L008RaidGuardStore.GuardState;
import org.jfzr.expansion.l008.L008RaidGuardStore.LootCapQuote;
import org.jfzr.expansion.l008.L008TimeoutAndVoteCoordinator;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.RaidEvent;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;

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
      testStrict12ByteTargetValidationU64BoundsAndKickedEvent(dao);
    } finally {
      RaidInstanceService.setEventListener(originalListener);
      System.clearProperty(L008AntiKickPolicyEngine.FLAG_ENABLED);
      System.clearProperty(L008KickWireAdapter.ALLOW_LEGACY_1BYTE_PROP);
      System.clearProperty(L008TimeoutAndVoteCoordinator.PROP_DISCONNECT_GRACE_MS);
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: L008AntiKickAndVoteGuardTest (all 9 suites passed)");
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
        dao, 8102, RaidInstanceService.OP_ANSWER_KICK, votePayload12(8104L, 1), notices, now + 300);
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(answerAfterLock.get("Result")),
        "pending vote settlement blocked under 30% HP lock");
    check(notices.size() == 1 && notices.get(0).opcode() == L008AntiKickPolicyEngine.S2C_RAID_SYSTEM_MESSAGE,
        "0xCD99 notice pushed on blocked vote answer");

    Map<String, Object> altAnswer = intercept(
        dao, 8103, L008AntiKickPolicyEngine.OP_ANSWER_KICK_ALT, votePayload12(8104L, 1), notices, now + 350);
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
        dao, 8602, RaidInstanceService.OP_ANSWER_KICK, votePayload12(8603L, 1), null, now + 10);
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
        intercept(dao, 8702, RaidInstanceService.OP_ANSWER_KICK, votePayload12(8703L, 1), null, now + 5).get("VoteResult")),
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
        intercept(dao, 8801, RaidInstanceService.OP_ANSWER_KICK, votePayload12(8804L, 1), null, now + 5).get("Result")),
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
        intercept(dao, 8802, RaidInstanceService.OP_ANSWER_KICK, votePayload12(8804L, 1), null, now + 10).get("Result")),
        "same-account alt duplicate vote rejected");

    // Force raid state to CLEARED and verify vote answer is rejected and cleans up residual vote
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE raid_instance SET state='CLEARED' WHERE raid_serial=?")) {
        ps.setInt(1, raid);
        ps.executeUpdate();
      }
      return null;
    });
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(
        intercept(dao, 8803, RaidInstanceService.OP_ANSWER_KICK, votePayload12(8804L, 1), null, now + 15).get("Result")),
        "vote answer in CLEARED state rejected");
    check(voteCount(dao, raid) == 0, "vote answer in CLEARED state cleaned up residual vote");

    System.setProperty(L008AntiKickPolicyEngine.FLAG_ENABLED, "false");
    Map<String, Object> ov = new LinkedHashMap<>();
    boolean handled = L008AntiKickPolicyEngine.tryIntercept(
        dao, 8801, null, new Packet(RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8804L)), ov);
    check(!handled, "rollback flag -Djfzr.l008.antikick.enabled=false disables interception");
    System.clearProperty(L008AntiKickPolicyEngine.FLAG_ENABLED);
  }

  private static void testStrict12ByteTargetValidationU64BoundsAndKickedEvent(P12WaveStateDao dao)
      throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = createStartedRaid(dao, 8901, 4, wk, 3);
    long now = 1_700_000_800_000L;
    L008RaidGuardStore.updateBossHpRatio(dao, raid, 9_000, now);

    // 1) u64 overflow in kick initiate (> Integer.MAX_VALUE) must not truncate to valid targetId.
    long overflowTarget = (1L << 33) + 8904L;
    check(Integer.valueOf(1).equals(
        intercept(dao, 8901, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(overflowTarget), null, now).get("Result")),
        "u64 overflow targetId rejected in kick initiate");
    check(voteCount(dao, raid) == 0, "overflow kick initiate did not create vote");

    // Start valid vote against 8904.
    check(Integer.valueOf(0).equals(
        intercept(dao, 8901, RaidInstanceService.OP_KICK_MEMBER, u64Bytes(8904L), null, now).get("Result")),
        "valid vote started against 8904");

    // 2) Default allowLegacy1Byte=false rejects 1-byte vote payload.
    System.setProperty(L008KickWireAdapter.ALLOW_LEGACY_1BYTE_PROP, "false");
    check(Integer.valueOf(1).equals(
        intercept(dao, 8902, RaidInstanceService.OP_ANSWER_KICK, new byte[] {1}, null, now + 5).get("Result")),
        "1-byte vote payload rejected by default");

    // 3) Forged oidPlayer != vote.targetId() rejected without clearing active vote.
    check(Integer.valueOf(1).equals(
        intercept(dao, 8902, RaidInstanceService.OP_ANSWER_KICK, votePayload12(8903L, 1), null, now + 10).get("Result")),
        "forged oidPlayer != vote.targetId() rejected");
    check(voteCount(dao, raid) == 1 && memberCount(dao, raid) == 4,
        "forged oidPlayer did not mutate vote or members");

    // 4) u64 overflow oidPlayer (1L << 33) and voteResult=2 rejected.
    check(Integer.valueOf(1).equals(
        intercept(dao, 8902, RaidInstanceService.OP_ANSWER_KICK, votePayload12(1L << 33, 1), null, now + 15).get("Result")),
        "u64 overflow oidPlayer rejected in vote answer");
    check(Integer.valueOf(1).equals(
        intercept(dao, 8902, RaidInstanceService.OP_ANSWER_KICK, votePayload12(8904L, 2), null, now + 20).get("Result")),
        "voteResult=2 rejected in vote answer");

    // 5) Passing vote emits RaidEventType.KICKED post-commit.
    List<RaidEvent> events = new ArrayList<>();
    RaidInstanceService.RaidEventListener prev = RaidInstanceService.eventListener();
    RaidInstanceService.setEventListener(ev -> {
      events.add(ev);
      if (prev != null) {
        prev.onEvent(ev);
      }
    });
    try {
      Map<String, Object> passed = intercept(
          dao, 8902, RaidInstanceService.OP_ANSWER_KICK, votePayload12(8904L, 1), null, now + 25);
      check(Integer.valueOf(0).equals(passed.get("Result"))
          && Integer.valueOf(1).equals(passed.get("VoteResult")),
          "valid 12-byte YES vote passed");
      check(memberCount(dao, raid) == 3, "8904 removed after valid vote");
      boolean sawKicked = events.stream()
          .anyMatch(e -> e.type() == RaidEventType.KICKED
              && e.raidSerial() == raid && e.targetId() == 8904);
      check(sawKicked, "RaidEventType.KICKED emitted after vote kick");
    } finally {
      RaidInstanceService.setEventListener(prev);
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

  private static byte[] u64Bytes(long v) {
    return new PacketWriter().u64(v).toByteArray();
  }

  private static byte[] votePayload12(long oidPlayer, int voteResult) {
    return new PacketWriter().u64(oidPlayer).u32(voteResult).toByteArray();
  }

  private static long memberCount(P12WaveStateDao dao, int raidSerial) throws Exception {
    return scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raidSerial);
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
