// 【模块职责】L085 团本斩杀期踢人与超时防抢奖实弹 32 线程并发与回归验证套件。
// 【上游入口与下游输出】直接调用 L085_RaidKillWindowKickGuard 与 RaidInstanceService，在隔离 /tmp SQLite 库上验证防线与基线不变量。
// 【线程模型与不变量】32 线程 CyclicBarrier 齐发竞争；测试结束后清理临时数据库文件，不污染仓库目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L085_RaidKillWindowKickGuard 后直接编译运行本类 main 方法。
package org.jfzr.redteam.race;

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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.RaidClearOutcome;
import org.jfzr.pvp.RaidInstanceService.RaidLootGrant;
import org.jfzr.redteam.guards.L085_RaidKillWindowKickGuard;
import org.jfzr.redteam.guards.L085_RaidKillWindowKickGuard.ContributorSnapshot;
import org.jfzr.redteam.guards.L085_RaidKillWindowKickGuard.KickDecision;

public final class WorldBossRaidRewardRaceTest_PR1319 {
  private static final String REGION = "RgRd01";
  private static final String WEEK_KEY = RaidInstanceService.weekKey(Instant.parse("2026-12-30T12:00:00Z"));

  private WorldBossRaidRewardRaceTest_PR1319() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l085-raid-guard-race-");
    try {
      verifySubATwoMemberKillWindowKickRace(tempDir);
      verifySubBRemoveTimeoutAuthAndGraceClamp(tempDir);
      verifyNormalRecruitingKickAndExpiredZeroDamageCleanup(tempDir);
      verifyNegativeControl32ThreadSingleSettlement(tempDir);
      System.out.println("PASS: WorldBossRaidRewardRaceTest (Sub-A, Sub-B, NormalFlow, 32-thread NegativeControl)");
    } finally {
      deleteDirectoryRecursively(tempDir);
    }
  }

  /** Sub-A 回归：2 人团 IN_PROGRESS 下 1 线程胶囊踢人 + 31 线程并发 completeRaidClear 竞争。 */
  private static void verifySubATwoMemberKillWindowKickRace(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("sub_a_kill_window.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      int leaderId = 1001;
      int carryId = 1002;
      int raidSerial = RaidInstanceService.createRaid(dao, leaderId, 10010L, "LeaderA", "SubA", REGION, 3);
      check(raidSerial > 0, "Sub-A raid created");
      check(RaidInstanceService.joinRaid(dao, raidSerial, carryId, 10020L, "CarryA", 1, WEEK_KEY), "Sub-A carry joined");
      check(RaidInstanceService.startRaid(dao, raidSerial, leaderId, WEEK_KEY), "Sub-A raid started");
      check(RaidInstanceService.recordMemberDamage(dao, raidSerial, leaderId, 10_000L), "Sub-A leader dmg");
      check(RaidInstanceService.recordMemberDamage(dao, raidSerial, carryId, 900_000L), "Sub-A carry dmg");
      advanceToFinalPhase(dao, raidSerial, 3);

      ContributorSnapshot snapshot = dao.runRead(
          conn -> L085_RaidKillWindowKickGuard.captureContributors(conn, raidSerial));
      check(snapshot.contributorIds().equals(List.of(leaderId, carryId)),
          "Sub-A immutable snapshot captured both contributors");

      // 确定性校验：2人团 IN_PROGRESS 零投票直踢被拒 + 斩杀窗口/有贡献者判定
      KickDecision preClearDecision = dao.runRead(
          conn -> L085_RaidKillWindowKickGuard.evaluateInProgressKick(conn, raidSerial, leaderId, carryId));
      check(!preClearDecision.allowed()
          && L085_RaidKillWindowKickGuard.REASON_TWO_MEMBER_DIRECT_KICK_BLOCKED.equals(preClearDecision.reason()),
          "Sub-A 2-member direct kick reason=" + preClearDecision.reason());
      KickDecision killWinDecision = dao.runRead(conn -> L085_RaidKillWindowKickGuard.canKickInProgress(
          conn, raidSerial, carryId,
          new L085_RaidKillWindowKickGuard.RaidState(raidSerial, leaderId, "IN_PROGRESS", 3, 3)));
      check(!killWinDecision.allowed()
          && L085_RaidKillWindowKickGuard.REASON_KILL_WINDOW_LOCKED.equals(killWinDecision.reason()),
          "Sub-A kill window reason=" + killWinDecision.reason());
      KickDecision contribDecision = dao.runRead(conn -> L085_RaidKillWindowKickGuard.canKickInProgress(
          conn, raidSerial, carryId,
          new L085_RaidKillWindowKickGuard.RaidState(raidSerial, leaderId, "IN_PROGRESS", 1, 3)));
      check(!contribDecision.allowed()
          && L085_RaidKillWindowKickGuard.REASON_CONTRIBUTOR_PROTECTED.equals(contribDecision.reason()),
          "Sub-A contributor reason=" + contribDecision.reason());

      CyclicBarrier barrier = new CyclicBarrier(32);
      AtomicInteger succeeded = new AtomicInteger();
      AtomicInteger rejected = new AtomicInteger();
      AtomicReference<RaidClearOutcome> clearOutcome = new AtomicReference<>();
      Map<String, Object> kickOverrides = new LinkedHashMap<>();
      AtomicReference<KickDecision> kickDecisionRef = new AtomicReference<>();

      ExecutorService pool = Executors.newFixedThreadPool(32);
      try {
        List<Future<?>> futures = new ArrayList<>(32);
        futures.add(pool.submit(() -> {
          awaitBarrier(barrier);
          byte[] kickBody = u64Payload(carryId);
          KickDecision dec = L085_RaidKillWindowKickGuard.handleGuardedKickMember(
              dao, leaderId, kickBody, kickOverrides);
          kickDecisionRef.set(dec);
        }));
        for (int i = 0; i < 31; i++) {
          futures.add(pool.submit(() -> {
            awaitBarrier(barrier);
            try {
              RaidClearOutcome out = RaidInstanceService.completeRaidClear(
                  dao, raidSerial, WEEK_KEY, 10_000L, 0L, "", 0);
              clearOutcome.set(out);
              succeeded.incrementAndGet();
            } catch (BusinessRejectionException expected) {
              rejected.incrementAndGet();
            }
          }));
        }
        for (Future<?> f : futures) {
          f.get();
        }
      } finally {
        pool.shutdownNow();
      }

      KickDecision kickDecision = kickDecisionRef.get();
      check(kickDecision != null && !kickDecision.allowed(), "Sub-A kick blocked by guard");
      check(Integer.valueOf(1).equals(kickOverrides.get("Result")), "Sub-A kick Result=1");
      check(succeeded.get() == 1 && rejected.get() == 30,
          "Sub-A settlement atomic: succeeded=" + succeeded.get() + ", rejected=" + rejected.get());

      RaidClearOutcome outcome = clearOutcome.get();
      check(outcome != null, "Sub-A clear outcome present");
      long leaderGold = goldFor(outcome, leaderId);
      long carryGold = goldFor(outcome, carryId);
      check(leaderGold == 5_000L && carryGold == 5_000L,
          "Sub-A split preserved: leaderGold=" + leaderGold + ", carryGold=" + carryGold);

      List<Integer> protectedAfter = dao.runRead(conn -> {
        try (PreparedStatement ps = conn.prepareStatement(
            "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?")) {
          ps.setInt(1, raidSerial);
          ps.setInt(2, carryId);
          ps.executeUpdate();
        }
        return L085_RaidKillWindowKickGuard.resolveProtectedContributors(conn, raidSerial, snapshot);
      });
      check(protectedAfter.equals(List.of(leaderId, carryId)),
          "Sub-A resolveProtectedContributors retains carryId from immutable snapshot");
      System.out.println("PASS [Sub-A]: kickResult=1, reason=" + kickDecision.reason()
          + ", leaderGold=" + leaderGold + ", carryGold=" + carryGold);
    }
  }

  /** Sub-B 回归：非队长 1ms 超时踢人被拒；队长 1ms 被钳制至 180_000L，短暂断线主力获 3000 金币。 */
  private static void verifySubBRemoveTimeoutAuthAndGraceClamp(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("sub_b_timeout_clamp.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      int leaderM1 = 2001;
      int memberM2 = 2002;
      int carry3 = 2003;
      int raidSerial = RaidInstanceService.createRaid(dao, leaderM1, 20010L, "M1", "SubB", REGION, 3);
      check(RaidInstanceService.joinRaid(dao, raidSerial, memberM2, 20020L, "M2", 1, WEEK_KEY), "Sub-B m2 joined");
      check(RaidInstanceService.joinRaid(dao, raidSerial, carry3, 20030L, "Carry3", 2, WEEK_KEY), "Sub-B carry3 joined");
      check(RaidInstanceService.startRaid(dao, raidSerial, leaderM1, WEEK_KEY), "Sub-B started");
      check(RaidInstanceService.recordMemberDamage(dao, raidSerial, leaderM1, 50_000L), "Sub-B m1 dmg");
      check(RaidInstanceService.recordMemberDamage(dao, raidSerial, memberM2, 50_000L), "Sub-B m2 dmg");
      check(RaidInstanceService.recordMemberDamage(dao, raidSerial, carry3, 800_000L), "Sub-B carry3 dmg");
      advanceToFinalPhase(dao, raidSerial, 3);

      long fiveSecondsAgo = System.currentTimeMillis() - 5_000L;
      check(RaidInstanceService.markMemberDelayed(dao, raidSerial, carry3, fiveSecondsAgo),
          "Sub-B carry3 marked delayed 5s ago");

      check(L085_RaidKillWindowKickGuard.sanitizeTimeoutThresholdMs(1L) == 180_000L,
          "Sub-B sanitizeTimeoutThresholdMs(1) == 180_000L");
      check(L085_RaidKillWindowKickGuard.sanitizeTimeoutThresholdMs(-50L) == 180_000L,
          "Sub-B sanitizeTimeoutThresholdMs(-50) == 180_000L");
      check(L085_RaidKillWindowKickGuard.sanitizeTimeoutThresholdMs(240_000L) == 240_000L,
          "Sub-B sanitizeTimeoutThresholdMs(240_000L) preserved");

      Map<String, Object> nonLeaderOv = new LinkedHashMap<>();
      L085_RaidKillWindowKickGuard.handleGuardedRemoveTimeout(dao, memberM2, u64Payload(1L), nonLeaderOv);
      check(Integer.valueOf(1).equals(nonLeaderOv.get("Result")), "Sub-B non-leader Result=1");
      long carry3AfterNonLeader = countMemberRow(dao, raidSerial, carry3);
      check(carry3AfterNonLeader == 1L, "Sub-B carry3InRaid=1 after non-leader attempt");

      Map<String, Object> leaderOv = new LinkedHashMap<>();
      L085_RaidKillWindowKickGuard.handleGuardedRemoveTimeout(dao, leaderM1, u64Payload(1L), leaderOv);
      check(Integer.valueOf(0).equals(leaderOv.get("Result")), "Sub-B leader Result=0");
      check(Long.valueOf(180_000L).equals(leaderOv.get("EffectiveThresholdMs")),
          "Sub-B leader threshold clamped to 180_000L");
      check(Integer.valueOf(0).equals(leaderOv.get("RemovedCount")), "Sub-B leader RemovedCount=0");
      long carry3AfterLeader = countMemberRow(dao, raidSerial, carry3);
      check(carry3AfterLeader == 1L, "Sub-B carry3InRaid=1 after leader 1ms attempt");

      // 主力在宽限期内重连归队（OP_AUTO_JOIN_DELAY），member_state 恢复为 1
      Map<String, Object> rejoinOv = new LinkedHashMap<>();
      byte[] rejoinBody = new PacketWriter().u32(raidSerial).toByteArray();
      RaidInstanceService.handlePacket(
          dao, carry3, null, new Packet(RaidInstanceService.OP_AUTO_JOIN_DELAY, rejoinBody), rejoinOv);
      check(Integer.valueOf(0).equals(rejoinOv.get("Result")), "Sub-B carry3 rejoined within 180s grace");

      RaidClearOutcome outcome = RaidInstanceService.completeRaidClear(
          dao, raidSerial, WEEK_KEY, 9_000L, 0L, "", 0);
      long g1 = goldFor(outcome, leaderM1);
      long g2 = goldFor(outcome, memberM2);
      long g3 = goldFor(outcome, carry3);
      check(g1 == 3_000L && g2 == 3_000L && g3 == 3_000L,
          "Sub-B 3-way split preserved: m1=" + g1 + ", m2=" + g2 + ", carry3=" + g3);
      System.out.println("PASS [Sub-B]: nonLeaderResult=1, carry3InRaid=" + carry3AfterLeader
          + ", m1=" + g1 + ", m2=" + g2 + ", carry3=" + g3);
    }
  }

  /** 正常管理路径回归：RECRUITING 期队长踢人，以及非斩杀期无贡献成员超 180s 断线清理。 */
  private static void verifyNormalRecruitingKickAndExpiredZeroDamageCleanup(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("normal_management.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      int leader = 3001;
      int idle = 3002;
      int ally = 3003;
      int raidSerial = RaidInstanceService.createRaid(dao, leader, 30010L, "LeadN", "Normal", REGION, 3);
      check(RaidInstanceService.joinRaid(dao, raidSerial, idle, 30020L, "Idle", 1, WEEK_KEY), "Normal idle joined");
      check(RaidInstanceService.joinRaid(dao, raidSerial, ally, 30030L, "Ally", 2, WEEK_KEY), "Normal ally joined");

      Map<String, Object> nonLeaderKickOv = new LinkedHashMap<>();
      KickDecision nonLeaderKick = L085_RaidKillWindowKickGuard.handleGuardedKickMember(
          dao, ally, u64Payload(idle), nonLeaderKickOv);
      check(!nonLeaderKick.allowed() && Integer.valueOf(1).equals(nonLeaderKickOv.get("Result")),
          "Normal RECRUITING non-leader kick rejected");

      Map<String, Object> leaderKickOv = new LinkedHashMap<>();
      KickDecision leaderKick = L085_RaidKillWindowKickGuard.handleGuardedKickMember(
          dao, leader, u64Payload(idle), leaderKickOv);
      check(leaderKick.allowed() && Integer.valueOf(0).equals(leaderKickOv.get("Result")),
          "Normal RECRUITING leader kick succeeded");
      check(countMemberRow(dao, raidSerial, idle) == 0L, "Normal idle removed in RECRUITING");

      int dcZeroDmg = 3004;
      check(RaidInstanceService.joinRaid(dao, raidSerial, dcZeroDmg, 30040L, "DcZero", 3, WEEK_KEY),
          "Normal dcZeroDmg joined");
      check(RaidInstanceService.startRaid(dao, raidSerial, leader, WEEK_KEY), "Normal raid started (phase 1/3)");
      long twoHundredSecondsAgo = System.currentTimeMillis() - 200_000L;
      check(RaidInstanceService.markMemberDelayed(dao, raidSerial, dcZeroDmg, twoHundredSecondsAgo),
          "Normal dcZeroDmg marked delayed 200s ago");

      Map<String, Object> cleanupOv = new LinkedHashMap<>();
      L085_RaidKillWindowKickGuard.handleGuardedRemoveTimeout(dao, leader, u64Payload(1L), cleanupOv);
      check(Integer.valueOf(0).equals(cleanupOv.get("Result"))
          && Integer.valueOf(1).equals(cleanupOv.get("RemovedCount")),
          "Normal expired zero-damage member removed after 180s grace");
      check(countMemberRow(dao, raidSerial, dcZeroDmg) == 0L, "Normal dcZeroDmg deleted");
      System.out.println("PASS [NormalFlow]: recruitingLeaderKick=0, expiredZeroDmgRemoved=1");
    }
  }

  /** 阴性对照：32 线程并发 completeRaidClear 维持单次结算原子性不变量。 */
  private static void verifyNegativeControl32ThreadSingleSettlement(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("negative_control_32t.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      int[] members = {4001, 4002, 4003, 4004};
      int raidSerial = RaidInstanceService.createRaid(dao, members[0], 40010L, "NC1", "NegCtrl", REGION, 3);
      for (int i = 1; i < members.length; i++) {
        check(RaidInstanceService.joinRaid(
            dao, raidSerial, members[i], members[i] * 10L, "NC" + (i + 1), i, WEEK_KEY), "NC member joined");
      }
      check(RaidInstanceService.startRaid(dao, raidSerial, members[0], WEEK_KEY), "NC started");
      for (int m : members) {
        check(RaidInstanceService.recordMemberDamage(dao, raidSerial, m, 250_000L), "NC dmg");
      }
      advanceToFinalPhase(dao, raidSerial, 3);

      CyclicBarrier barrier = new CyclicBarrier(32);
      AtomicInteger succeeded = new AtomicInteger();
      AtomicInteger rejected = new AtomicInteger();
      ExecutorService pool = Executors.newFixedThreadPool(32);
      try {
        List<Future<?>> futures = new ArrayList<>(32);
        for (int i = 0; i < 32; i++) {
          futures.add(pool.submit(() -> {
            awaitBarrier(barrier);
            try {
              RaidInstanceService.completeRaidClear(dao, raidSerial, WEEK_KEY, 12_000L, 40L, "", 0);
              succeeded.incrementAndGet();
            } catch (BusinessRejectionException expected) {
              rejected.incrementAndGet();
            }
          }));
        }
        for (Future<?> f : futures) {
          f.get();
        }
      } finally {
        pool.shutdownNow();
      }

      long lockouts = scalarLong(dao, "SELECT COUNT(*) FROM raid_weekly_lockout WHERE last_raid_serial=" + raidSerial);
      long lootRows = scalarLong(dao, "SELECT COUNT(*) FROM raid_loot_log WHERE raid_serial=" + raidSerial);
      check(succeeded.get() == 1 && rejected.get() == 31 && lockouts == 4L && lootRows == 4L,
          "NegativeControl mismatch: succeeded=" + succeeded.get() + ", rejected=" + rejected.get()
              + ", lockouts=" + lockouts + ", lootRows=" + lootRows);
      System.out.println("PASS [NegativeControl]: succeeded=" + succeeded.get()
          + ", rejected=" + rejected.get() + ", lockouts=" + lockouts + ", lootRows=" + lootRows);
    }
  }

  private static void advanceToFinalPhase(P12WaveStateDao dao, int raidSerial, int maxPhases) {
    for (int i = 0; i < maxPhases; i++) {
      RaidInstanceService.advancePhase(dao, raidSerial, 100);
    }
  }

  private static byte[] u64Payload(long value) {
    return new PacketWriter().u64(value).toByteArray();
  }

  private static long goldFor(RaidClearOutcome outcome, int characterId) {
    for (RaidLootGrant grant : outcome.grants()) {
      if (grant.characterId() == characterId) {
        return grant.goldReward();
      }
    }
    return 0L;
  }

  private static long countMemberRow(P12WaveStateDao dao, int raidSerial, int characterId) {
    return scalarLong(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raidSerial
        + " AND character_id=" + characterId);
  }

  private static long scalarLong(P12WaveStateDao dao, String sql) {
    return dao.runRead(conn -> {
      try (PreparedStatement ps = conn.prepareStatement(sql);
          ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    });
  }

  private static void awaitBarrier(CyclicBarrier barrier) {
    try {
      barrier.await();
    } catch (Exception ex) {
      throw new IllegalStateException("Barrier failed", ex);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void deleteDirectoryRecursively(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
