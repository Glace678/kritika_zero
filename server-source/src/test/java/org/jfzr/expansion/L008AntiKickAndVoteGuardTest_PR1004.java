// 【模块职责】L008 红队攻防与回归测试：验证残血/结算/最终阶段硬锁、2人团禁秒踢、0xD9CF 权限钳制、投票活性与托管分账。
// 【上游入口与下游输出】使用 java.io.tmpdir 临时 SQLite 库独立运行，不触碰生产库。
// 【线程模型与不变量】单 JVM 串行执行；测试结束恢复事件监听器与通知回调并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L008 任意策略或 SQL 后必须重新运行本套件与 PhaseEPvpRaidRegression。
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
import org.jfzr.expansion.l008.L008AntiKickPolicyEngine_PR1004;
import org.jfzr.expansion.l008.L008RaidGuardStore_PR1004;
import org.jfzr.expansion.l008.L008TimeoutAndVoteCoordinator_PR1004;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService;

public final class L008AntiKickAndVoteGuardTest_PR1004 {
  private L008AntiKickAndVoteGuardTest_PR1004() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l008-guard-test-");
    Path dbPath = dir.resolve("l008_guard.db");
    RaidInstanceService.RaidEventListener prevListener = RaidInstanceService.eventListener();
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L008TimeoutAndVoteCoordinator_PR1004.installEventListener(dao);
      testBossLowHpAndOneWayLatch(dao);
      testSettlementLockAndFinalPhaseFallback(dao);
      testNonActiveStateAnswerKickRejected(dao);
      testProbe3TwoPlayerInstantKickBlocked(dao);
      testProbe4TimeoutNonLeaderAnd1MsClamp(dao);
      testProbe6StaleVoteAndGhostVoteCleanup(dao);
      testProbe7DelayedMembersExcludedFromQuorum(dao);
      testEscrowAntiArbitrageAndLeecherFilter(dao);
      testBaselineDefensesAndRollbackFlag(dao);
    } finally {
      RaidInstanceService.setEventListener(prevListener);
      L008AntiKickPolicyEngine_PR1004.setNoticeSink(null);
      System.clearProperty(L008RaidGuardStore_PR1004.FLAG_ENABLED);
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: L008AntiKickAndVoteGuardTest_PR1004 (全部 9 项红队与回归测试通过)");
  }

  private static void testBossLowHpAndOneWayLatch(P12WaveStateDao dao) throws Exception {
    List<Integer> notifiedMembers = new ArrayList<>();
    List<Integer> noticeOpcodes = new ArrayList<>();
    L008AntiKickPolicyEngine_PR1004.setNoticeSink((members, pkt) -> {
      notifiedMembers.addAll(members);
      noticeOpcodes.add(pkt.opcode());
    });
    String wk = RaidInstanceService.weekKey(Instant.now());
    int raid = createStartedRaid(dao, 1001, new int[] {1002, 1003, 1004}, 3, wk);
    RaidInstanceService.recordMemberDamage(dao, raid, 1004, 9_990_000L);
    long now = System.currentTimeMillis();

    // 残血前先发起投票（此时 Boss 血量 80% 未触发硬锁）
    L008RaidGuardStore_PR1004.updateBossHpRatio(dao, raid, 8_000, now);
    Map<String, Object> startVote = intercept(
        dao, 1001, L008AntiKickPolicyEngine_PR1004.OP_KICK_MEMBER, u64Bytes(1004L), now);
    check(Integer.valueOf(0).equals(startVote.get("Result")), "80%血量允许正常发起投票");

    // Boss 掉血至 30%（3000 bps），触发单向硬锁
    L008RaidGuardStore_PR1004.GuardState locked =
        L008RaidGuardStore_PR1004.updateBossHpRatio(dao, raid, 3_000, now + 100L);
    check(locked.antikickLocked(), "Boss 3000 bps 自动置位 antikick_locked");

    // 已有投票结算（0x97F0 与 0x7CF9）均被拒绝且推送 0xCD99
    Map<String, Object> ans1 = intercept(
        dao, 1002, L008AntiKickPolicyEngine_PR1004.OP_ANSWER_KICK, new byte[] {1}, now + 200L);
    check(Integer.valueOf(1).equals(ans1.get("Result")), "残血期 0x97F0 投票结算被拒绝");
    Map<String, Object> ans2 = intercept(
        dao, 1003, L008AntiKickPolicyEngine_PR1004.OP_ANSWER_KICK_ALT, new byte[] {1}, now + 250L);
    check(Integer.valueOf(1).equals(ans2.get("Result")), "残血期 0x7CF9 投票结算被拒绝");

    // 新发起踢人（0x4701 与 0x7227）被拒绝
    Map<String, Object> kickAlt = intercept(
        dao, 1001, L008AntiKickPolicyEngine_PR1004.OP_KICK_MEMBER_ALT, u64Bytes(1003L), now + 300L);
    check(Integer.valueOf(1).equals(kickAlt.get("Result")), "残血期 0x7227 发起踢人被拒绝");
    check(noticeOpcodes.contains(L008AntiKickPolicyEngine_PR1004.S2C_RAID_NOTICE), "触发 0xCD99 通知");
    check(notifiedMembers.contains(1004), "0xCD99 通知覆盖全团成员");

    // Boss 回血至 8000 bps 不得解锁（单向锁死）
    L008RaidGuardStore_PR1004.GuardState afterHeal =
        L008RaidGuardStore_PR1004.updateBossHpRatio(dao, raid, 8_000, now + 400L);
    check(afterHeal.antikickLocked(), "同场战斗回血不可回退解锁");
    check(memberCount(dao, raid) == 4, "主力成员 1004 保留");
    check(memberDamage(dao, raid, 1004) == 9_990_000L, "主力伤害贡献完整保留");

    // 失败重开后允许 resetOnRaidRetry 解锁
    check(RaidInstanceService.failRaid(dao, raid, 1001), "团本标记失败");
    check(L008RaidGuardStore_PR1004.resetOnRaidRetry(dao, raid, now + 500L), "失败后允许重置锁");
    check(!L008RaidGuardStore_PR1004.loadGuardState(dao, raid).antikickLocked(), "重置后锁解除");
    L008AntiKickPolicyEngine_PR1004.setNoticeSink(null);
  }

  private static void testSettlementLockAndFinalPhaseFallback(P12WaveStateDao dao) throws Exception {
    List<Integer> noticeOpcodes = new ArrayList<>();
    L008AntiKickPolicyEngine_PR1004.setNoticeSink((members, pkt) -> noticeOpcodes.add(pkt.opcode()));
    String wk = RaidInstanceService.weekKey(Instant.now());
    long now = System.currentTimeMillis();

    // 1. 结算倒计时锁
    int raidSettle = createStartedRaid(dao, 1101, new int[] {1102, 1103, 1104}, 3, wk);
    L008RaidGuardStore_PR1004.engageSettlementLock(dao, raidSettle, 60_000L, now);
    Map<String, Object> kickSettle = intercept(
        dao, 1101, L008AntiKickPolicyEngine_PR1004.OP_KICK_MEMBER, u64Bytes(1104L), now + 1_000L);
    check(Integer.valueOf(1).equals(kickSettle.get("Result"))
        && L008RaidGuardStore_PR1004.REASON_SETTLEMENT_WINDOW.equals(kickSettle.get("LockReason")),
        "结算倒计时窗口拒绝踢人");

    // 2. 上游未上报 Boss HP 时，推进到最终阶段（current_phase >= max_phases - 1）降级触发硬锁
    int raidFallback = createStartedRaid(dao, 1201, new int[] {1202, 1203, 1204}, 3, wk);
    execSql(dao, "UPDATE raid_instance SET current_phase = 2 WHERE raid_serial = " + raidFallback);
    Map<String, Object> kickFinal = intercept(
        dao, 1201, L008AntiKickPolicyEngine_PR1004.OP_KICK_MEMBER, u64Bytes(1204L), now + 1_000L);
    check(Integer.valueOf(1).equals(kickFinal.get("Result"))
        && L008RaidGuardStore_PR1004.REASON_FINAL_PHASE.equals(kickFinal.get("LockReason")),
        "未上报 Boss HP 时最终阶段降级触发防踢硬锁");
    check(noticeOpcodes.contains(L008AntiKickPolicyEngine_PR1004.S2C_RAID_NOTICE), "降级锁推送 0xCD99");
    L008AntiKickPolicyEngine_PR1004.setNoticeSink(null);
  }

  private static void testNonActiveStateAnswerKickRejected(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    long now = System.currentTimeMillis();
    int raid = createStartedRaid(dao, 1301, new int[] {1302, 1303, 1304}, 3, wk);
    Map<String, Object> init = intercept(
        dao, 1301, L008AntiKickPolicyEngine_PR1004.OP_KICK_MEMBER, u64Bytes(1304L), now);
    check(Integer.valueOf(0).equals(init.get("Result")), "进行中发起投票成功");

    // 模拟团本已通关（CLEARED），此时尝试结算旧投票必须拒绝
    execSql(dao, "UPDATE raid_instance SET state = 'CLEARED' WHERE raid_serial = " + raid);
    Map<String, Object> ansCleared = intercept(
        dao, 1302, L008AntiKickPolicyEngine_PR1004.OP_ANSWER_KICK, new byte[] {1}, now + 100L);
    check(Integer.valueOf(1).equals(ansCleared.get("Result")), "CLEARED 状态拒绝投票结算");
    check(memberCount(dao, raid) == 4, "CLEARED 状态下成员不被移除");
  }

  private static void testProbe3TwoPlayerInstantKickBlocked(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    long now = System.currentTimeMillis();
    int raid = createStartedRaid(dao, 2001, new int[] {2002}, 3, wk);
    RaidInstanceService.recordMemberDamage(dao, raid, 2002, 9_990_000L);

    Map<String, Object> kick = intercept(
        dao, 2001, L008AntiKickPolicyEngine_PR1004.OP_KICK_MEMBER, u64Bytes(2002L), now);
    check(Integer.valueOf(1).equals(kick.get("Result")), "PROBE3: 2人团进行中禁止单方秒踢");
    check(Integer.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(kick.get("ConditionResult")),
        "PROBE3: 返回 COND_INVALID_STATE");
    check(memberCount(dao, raid) == 2, "PROBE3: membersAfter == 2");
    check(memberDamage(dao, raid, 2002) == 9_990_000L, "PROBE3: 999万伤害主力完整保留");
  }

  private static void testProbe4TimeoutNonLeaderAnd1MsClamp(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    long now = System.currentTimeMillis();
    int raid = createStartedRaid(dao, 3001, new int[] {3002, 3003}, 3, wk);
    RaidInstanceService.recordMemberDamage(dao, raid, 3003, 500_000L);
    check(RaidInstanceService.markMemberDelayed(dao, raid, 3003, now - 50L), "3003 仅断线 50ms");

    // 非队长调用 0xD9CF 传入 thresholdMs=1 -> 立即拒绝
    Map<String, Object> nonLeader = intercept(
        dao, 3002, L008AntiKickPolicyEngine_PR1004.OP_REMOVE_TIMEOUT, u64Bytes(1L), now);
    check(Integer.valueOf(1).equals(nonLeader.get("Result")), "PROBE4: 非队长调用 0xD9CF 被拒绝");
    check(memberCount(dao, raid) == 3, "PROBE4: 非队长无法移除延迟队友");

    // 队长调用 0xD9CF 传入 thresholdMs=1（断线仅 50ms）-> 强制按 180_000ms 计算，不移除
    Map<String, Object> leaderEarly = intercept(
        dao, 3001, L008AntiKickPolicyEngine_PR1004.OP_REMOVE_TIMEOUT, u64Bytes(1L), now);
    check(Integer.valueOf(0).equals(leaderEarly.get("Result"))
        && Integer.valueOf(0).equals(leaderEarly.get("RemovedCount")),
        "PROBE4: 队长传 thresholdMs=1 且仅断线 50ms 时 RemovedCount==0");
    check(memberCount(dao, raid) == 3, "PROBE4: 未满 180s 宽限期不得移除");

    // 断线满 180_000L ms 后，队长再次调用 -> 允许移除且伤害托管
    Map<String, Object> leaderAfterGrace = intercept(
        dao, 3001, L008AntiKickPolicyEngine_PR1004.OP_REMOVE_TIMEOUT, u64Bytes(1L),
        now - 50L + RaidInstanceService.DEFAULT_DISCONNECT_GRACE_MS);
    check(Integer.valueOf(0).equals(leaderAfterGrace.get("Result"))
        && Integer.valueOf(1).equals(leaderAfterGrace.get("RemovedCount")),
        "PROBE4: 断线满 180_000ms 后允许队长移除");
    check(memberCount(dao, raid) == 2, "PROBE4: 3003 已移除");
    L008RaidGuardStore_PR1004.ContribEscrow escrow = L008RaidGuardStore_PR1004.loadMemberEscrow(dao, raid, 3003);
    check(escrow != null && escrow.peakDamageDealt() == 500_000L, "超时移除前已持久化托管峰值伤害");
  }

  private static void testProbe6StaleVoteAndGhostVoteCleanup(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    long now = System.currentTimeMillis();
    int raid = createStartedRaid(dao, 4001, new int[] {4002, 4003, 4004, 4005}, 3, wk);

    // 4001 发起踢出 4005，4002 投赞成票
    check(Integer.valueOf(0).equals(intercept(
        dao, 4001, L008AntiKickPolicyEngine_PR1004.OP_KICK_MEMBER, u64Bytes(4005L), now).get("Result")),
        "发起踢 4005 投票成功");
    check(Integer.valueOf(0).equals(intercept(
        dao, 4002, L008AntiKickPolicyEngine_PR1004.OP_ANSWER_KICK, new byte[] {1}, now + 10L).get("Result")),
        "4002 投票成功");
    check(voteCount(dao, raid) == 1, "当前存在活跃投票");

    // 4005 主动离队 -> 监听器立即清空 raid_kick_vote，0 延迟可发起新投票
    Map<String, Object> leaveOv = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, 4005, null, new Packet(RaidInstanceService.OP_LEAVE_RAID, new byte[0]), leaveOv);
    check(voteCount(dao, raid) == 0, "PROBE6: 目标离队后 raid_kick_vote 立即清空");

    Map<String, Object> newVote = intercept(
        dao, 4001, L008AntiKickPolicyEngine_PR1004.OP_KICK_MEMBER, u64Bytes(4004L), now + 20L);
    check(Integer.valueOf(0).equals(newVote.get("Result")), "PROBE6: 目标离队后可立即发起新投票");

    // 4002 投票后主动离队 -> 从 yes_voters 移除消除幽灵票
    check(Integer.valueOf(0).equals(intercept(
        dao, 4002, L008AntiKickPolicyEngine_PR1004.OP_ANSWER_KICK, new byte[] {0}, now + 30L).get("Result")),
        "4002 投反对票");
    Map<String, Object> leaveVoter = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, 4002, null, new Packet(RaidInstanceService.OP_LEAVE_RAID, new byte[0]), leaveVoter);
    String noVoters = scalarString(dao, "SELECT no_voters FROM raid_kick_vote WHERE raid_serial=" + raid);
    check(noVoters == null || !noVoters.contains("4002"), "PROBE6: 离队投票者已从 no_voters 移除");
  }

  private static void testProbe7DelayedMembersExcludedFromQuorum(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    long now = System.currentTimeMillis();
    int raid = createStartedRaid(dao, 5001, new int[] {5002, 5003, 5004, 5005}, 3, wk);

    // 5004、5005 断线延迟（is_delayed=1），在线仅剩 5001、5002、5003（共3人，排除目标5003后在线可投分母=2）
    check(RaidInstanceService.markMemberDelayed(dao, raid, 5004, now - 10_000L), "5004 延迟");
    check(RaidInstanceService.markMemberDelayed(dao, raid, 5005, now - 10_000L), "5005 延迟");

    Map<String, Object> init = intercept(
        dao, 5001, L008AntiKickPolicyEngine_PR1004.OP_KICK_MEMBER, u64Bytes(5003L), now);
    check(Integer.valueOf(0).equals(init.get("Result")), "PROBE7: 在线3人允许发起投票");

    Map<String, Object> pass = intercept(
        dao, 5002, L008AntiKickPolicyEngine_PR1004.OP_ANSWER_KICK, new byte[] {1}, now + 100L);
    check(Integer.valueOf(0).equals(pass.get("Result"))
        && Integer.valueOf(1).equals(pass.get("VoteResult")),
        "PROBE7: 排除延迟成员后在线全员赞成(2/2)立即通过");
    check(memberCount(dao, raid) == 4, "PROBE7: 5003 已被移除");
  }

  private static void testEscrowAntiArbitrageAndLeecherFilter(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    long now = System.currentTimeMillis();
    int raid = createStartedRaid(dao, 6001, new int[] {6002, 6003, 6004, 6005}, 3, wk);
    RaidInstanceService.recordMemberDamage(dao, raid, 6001, 200_000L);
    RaidInstanceService.recordMemberDamage(dao, raid, 6002, 200_000L);
    RaidInstanceService.recordMemberDamage(dao, raid, 6003, 200_000L);
    RaidInstanceService.recordMemberDamage(dao, raid, 6004, 200_000L);
    RaidInstanceService.recordMemberDamage(dao, raid, 6005, 1L); // PROBE8: 1伤害挂机号

    L008RaidGuardStore_PR1004.EscrowLootCap before =
        L008RaidGuardStore_PR1004.computeEscrowLootCap(dao, raid, 10_000L, 400L);
    check(before.remainingEligibleCount() == 4
        && before.protectedEscrowCount() == 4
        && before.effectiveDivisor() == 4
        && before.maxGoldPerMember() == 2_500L
        && before.maxDiaPerMember() == 100L,
        "过滤 1 伤害挂机号后原始有效人数=4，单人上限 2500金/100钻");

    // 合法投票踢出 6004（其贡献已托管）
    check(Integer.valueOf(0).equals(intercept(
        dao, 6001, L008AntiKickPolicyEngine_PR1004.OP_KICK_MEMBER, u64Bytes(6004L), now).get("Result")),
        "发起踢 6004");
    check(Integer.valueOf(0).equals(intercept(
        dao, 6002, L008AntiKickPolicyEngine_PR1004.OP_ANSWER_KICK, new byte[] {1}, now + 10L).get("Result")),
        "6002 赞成");
    Map<String, Object> passed = intercept(
        dao, 6003, L008AntiKickPolicyEngine_PR1004.OP_ANSWER_KICK, new byte[] {1}, now + 20L);
    check(Integer.valueOf(1).equals(passed.get("VoteResult")), "6004 被投票踢出");

    L008RaidGuardStore_PR1004.EscrowLootCap after =
        L008RaidGuardStore_PR1004.computeEscrowLootCap(dao, raid, 10_000L, 400L);
    check(after.remainingEligibleCount() == 3
        && after.protectedEscrowCount() == 4
        && after.effectiveDivisor() == 4
        && after.maxGoldPerMember() == 2_500L
        && after.maxDiaPerMember() == 100L,
        "踢人后托管分母仍为 4，剩余成员单人金币/钻石上限不增加，消除黑装备套利");
  }

  private static void testBaselineDefensesAndRollbackFlag(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    long now = System.currentTimeMillis();
    int raid = createStartedRaid(dao, 7001, new int[] {7002, 7003, 7004}, 3, wk);

    // 自踢、踢团长、跨实例 raidSerial 篡改均拒绝
    check(Integer.valueOf(1).equals(intercept(
        dao, 7002, L008AntiKickPolicyEngine_PR1004.OP_KICK_MEMBER, u64Bytes(7002L), now).get("Result")),
        "自踢被拒绝");
    check(Integer.valueOf(1).equals(intercept(
        dao, 7002, L008AntiKickPolicyEngine_PR1004.OP_KICK_MEMBER, u64Bytes(7001L), now).get("Result")),
        "踢团长被拒绝");
    check(Integer.valueOf(1).equals(intercept(
        dao, 7001, L008AntiKickPolicyEngine_PR1004.OP_KICK_MEMBER,
        u64AndU32Bytes(7004L, raid + 999), now).get("Result")),
        "跨实例 raidSerial 篡改被拒绝");

    // 重复投票拒绝
    check(Integer.valueOf(0).equals(intercept(
        dao, 7001, L008AntiKickPolicyEngine_PR1004.OP_KICK_MEMBER, u64Bytes(7004L), now).get("Result")),
        "正常发起投票");
    check(Integer.valueOf(1).equals(intercept(
        dao, 7001, L008AntiKickPolicyEngine_PR1004.OP_ANSWER_KICK, new byte[] {1}, now + 10L).get("Result")),
        "发起者重复投票被拒绝");
    check(Integer.valueOf(1).equals(intercept(
        dao, 7004, L008AntiKickPolicyEngine_PR1004.OP_ANSWER_KICK, new byte[] {0}, now + 20L).get("Result")),
        "被踢目标自投被拒绝");

    // 回滚开关 -Djfzr.l008.antikick.enabled=false 立即停用拦截
    System.setProperty(L008RaidGuardStore_PR1004.FLAG_ENABLED, "false");
    Map<String, Object> ov = new LinkedHashMap<>();
    boolean intercepted = L008AntiKickPolicyEngine_PR1004.tryIntercept(
        dao, 7002, null, new Packet(L008AntiKickPolicyEngine_PR1004.OP_KICK_MEMBER, u64Bytes(7004L)),
        ov, now + 30L);
    check(!intercepted, "关闭开关后立即停用 L008 拦截");
    System.clearProperty(L008RaidGuardStore_PR1004.FLAG_ENABLED);
  }

  private static int createStartedRaid(
      P12WaveStateDao dao, int leaderId, int[] memberIds, int maxPhases, String wk) {
    int raid = RaidInstanceService.createRaid(
        dao, leaderId, leaderId * 10L, "L" + leaderId, "L008Raid", "RgRd01", maxPhases);
    check(raid > 0, "createRaid failed");
    for (int id : memberIds) {
      check(RaidInstanceService.joinRaid(dao, raid, id, id * 10L, "M" + id, 1, wk),
          "joinRaid failed for " + id);
    }
    check(RaidInstanceService.startRaid(dao, raid, leaderId, wk), "startRaid failed");
    return raid;
  }

  private static Map<String, Object> intercept(
      P12WaveStateDao dao, int actorId, int opcode, byte[] body, long nowMs) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean handled = L008AntiKickPolicyEngine_PR1004.tryIntercept(
        dao, actorId, null, new Packet(opcode, body), overrides, nowMs);
    check(handled, "expected L008 to intercept opcode 0x" + Integer.toHexString(opcode));
    return overrides;
  }

  private static byte[] u64Bytes(long v) {
    PacketWriter w = new PacketWriter();
    w.u64(v);
    return w.toByteArray();
  }

  private static byte[] u64AndU32Bytes(long v1, int v2) {
    PacketWriter w = new PacketWriter();
    w.u64(v1);
    w.u32(v2);
    return w.toByteArray();
  }

  private static int memberCount(P12WaveStateDao dao, int raidSerial) throws Exception {
    return (int) scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raidSerial);
  }

  private static int voteCount(P12WaveStateDao dao, int raidSerial) throws Exception {
    return (int) scalarLong(dao, "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=" + raidSerial);
  }

  private static long memberDamage(P12WaveStateDao dao, int raidSerial, int charId) throws Exception {
    return scalarLong(dao, "SELECT damage_dealt FROM raid_member WHERE raid_serial="
        + raidSerial + " AND character_id=" + charId);
  }

  private static long scalarLong(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String scalarString(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static void execSql(P12WaveStateDao dao, String sql) {
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.executeUpdate();
      }
      return null;
    });
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("L008 断言失败: " + msg);
    }
  }
}
