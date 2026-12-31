// 【模块职责】L085 团本投票踢人状态机实弹并发与回归测试，验证孤儿队长防护、离队僵尸票拦截、目标离队清理与 32 线程同账号重放去重。
// 【上游入口与下游输出】独立 main 入口，使用 java.io.tmpdir 临时 SQLite 库测试 RaidInstanceService 与 L085_RaidKickVoteStateGuard。
// 【线程模型与不变量】覆盖单线程状态机回归及 32 线程并发重放/并发移交队长竞态，确保 leader_id 恒有效且选票去重。
// 【安全修改指南（供人类与轻量 AI 阅读）】通过 javac + java 直接执行，零修改存量代码且自动清理临时数据库。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.redteam.guards.L085_RaidKickVoteStateGuard;

public final class WorldBossRaidRewardRaceTest_PR1318 {
  private static final String WEEK_KEY =
      RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));

  private WorldBossRaidRewardRaceTest_PR1318() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l085-raid-kick-vote-test-");
    Path dbPath = dir.resolve("l085_kick_vote.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedCharacters(dao);

      testOrphanLeaderProtection(dao);
      testEnsureValidLeaderFallback(dao);
      testNonInProgressRaidAbortsVote(dao);
      testZombieVoteDoubleInsuranceProtection(dao);
      testZombieVotePruneOnMemberExit(dao);
      testTargetExitClearsVote(dao);
      testConcurrentSingleAccountReplay32Threads(dao);
      testConcurrentLeaderTransferVsApproveRace(dao);

      System.out.println("PASS: WorldBossRaidRewardRaceTest (all 8 L085 kick-vote guards verified)");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void seedCharacters(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 70,"
          + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      StringBuilder sb = new StringBuilder(
          "INSERT OR IGNORE INTO game_character(id, level, gold, dia) VALUES ");
      for (int id = 301; id <= 960; id++) {
        if (id > 301) {
          sb.append(',');
        }
        sb.append('(').append(id).append(",70,0,0)");
      }
      st.execute(sb.toString());
    }
  }

  private static int createInProgressRaid(P12WaveStateDao dao, String region, int... memberIds) {
    int leaderId = memberIds[0];
    int raidSerial = RaidInstanceService.createRaid(
        dao, leaderId, leaderId, "P" + leaderId, "Title_" + region, region, 3);
    check(raidSerial > 0, "createRaid failed for " + region);
    for (int i = 1; i < memberIds.length; i++) {
      int cid = memberIds[i];
      boolean joined = RaidInstanceService.joinRaid(
          dao, raidSerial, cid, cid, "P" + cid, 1, WEEK_KEY);
      check(joined, "joinRaid failed for char " + cid);
    }
    boolean started = RaidInstanceService.startRaid(dao, raidSerial, leaderId, WEEK_KEY);
    check(started, "startRaid failed for raid " + raidSerial);
    return raidSerial;
  }

  private static void testOrphanLeaderProtection(P12WaveStateDao dao) throws Exception {
    int raid = createInProgressRaid(dao, "L085_SUBA", 301, 302, 303, 304);

    Map<String, Object> kickOv = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, 301, null, new Packet(RaidInstanceService.OP_KICK_MEMBER, encodeTargetId(303)), kickOv);
    check(Integer.valueOf(0).equals(kickOv.get("Result")), "kick vote against 303 started");
    check(countKickVotes(dao, raid) == 1, "kick vote persisted before leader change");

    Map<String, Object> transferOv = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, 301, null, new Packet(RaidInstanceService.OP_CHANGE_LEADER, encodeTargetId(303)),
        transferOv);
    check(Integer.valueOf(0).equals(transferOv.get("Result")), "leader transferred to 303");
    check(queryLeaderId(dao, raid) == 303, "dbLeaderId is 303");

    Map<String, Object> voteOv = new LinkedHashMap<>();
    L085_RaidKickVoteStateGuard.handleGuardedAnswerKick(dao, 302, new byte[] {1}, voteOv);
    check(Integer.valueOf(1).equals(voteOv.get("Result")),
        "guarded vote rejects kicking current leader");
    check(Integer.valueOf(L085_RaidKickVoteStateGuard.VOTE_RESULT_REJECTED)
        .equals(voteOv.get("VoteResult")), "guarded vote returns REJECTED(2)");
    check(countKickVotes(dao, raid) == 0, "stale kick vote cleared after leader promotion");
    check(countMember(dao, raid, 303) == 1, "targetInMember=1 (leader 303 preserved)");
    check(queryLeaderId(dao, raid) == 303, "dbLeaderId=303 remains valid non-orphan");

    Map<String, Object> editOv = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, 303, null,
        new Packet(RaidInstanceService.OP_EDIT_RAID, encodeEditRaid("UpdatedBy303", true)), editOv);
    check(Integer.valueOf(0).equals(editOv.get("Result")),
        "OP_EDIT_RAID succeeds for valid leader 303 (management not locked)");
    System.out.println("  [OK] Sub-A orphan leader protection: targetInMember=1, dbLeaderId=303, editResult=0");
  }

  private static void testEnsureValidLeaderFallback(P12WaveStateDao dao) throws Exception {
    int raid = createInProgressRaid(dao, "L085_FALLBACK", 311, 312, 313);
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?")) {
        ps.setInt(1, raid);
        ps.setInt(2, 311);
        ps.executeUpdate();
      }
      boolean repaired = L085_RaidKickVoteStateGuard.ensureValidLeaderAfterRemoval(
          conn, raid, 311, System.currentTimeMillis());
      check(repaired, "ensureValidLeaderAfterRemoval repaired orphan leader");
      return null;
    });
    int newLeader = queryLeaderId(dao, raid);
    check(newLeader == 312, "leadership atomically transferred to next member 312, got " + newLeader);
    check(countMember(dao, raid, newLeader) == 1, "new leader exists in raid_member");
    System.out.println("  [OK] Defensive leader fallback: repaired leader_id=" + newLeader);
  }

  private static void testNonInProgressRaidAbortsVote(P12WaveStateDao dao) throws Exception {
    int raid = createInProgressRaid(dao, "L085_STATE", 321, 322, 323, 324);
    Map<String, Object> kickOv = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, 321, null, new Packet(RaidInstanceService.OP_KICK_MEMBER, encodeTargetId(324)), kickOv);
    check(Integer.valueOf(0).equals(kickOv.get("Result")), "kick vote started");
    check(RaidInstanceService.failRaid(dao, raid), "raid transitioned to FAILED");

    Map<String, Object> voteOv = new LinkedHashMap<>();
    L085_RaidKickVoteStateGuard.handleGuardedAnswerKick(dao, 322, new byte[] {1}, voteOv);
    check(Integer.valueOf(1).equals(voteOv.get("Result")), "FAILED raid aborts kick vote");
    check(Integer.valueOf(2).equals(voteOv.get("VoteResult")), "FAILED raid returns REJECTED(2)");
    check(countKickVotes(dao, raid) == 0, "vote deleted when raid left IN_PROGRESS");
    check(countMember(dao, raid, 324) == 1, "target not kicked after raid failed");
    System.out.println("  [OK] Non-IN_PROGRESS state guard: stale vote aborted and cleaned");
  }

  private static void testZombieVoteDoubleInsuranceProtection(P12WaveStateDao dao) throws Exception {
    // 4-member raid: 401 & 402 voted YES (e.g., shrunk from 5 or stale yes_voters), then both leave
    // WITHOUT calling pruneVoteOnMemberExit -> remaining 403 (C) votes NO against 404 (target).
    int raid = createInProgressRaid(dao, "L085_SUBB_DIRECT", 401, 402, 403, 404);
    long now = System.currentTimeMillis();
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO raid_kick_vote(raid_serial,initiator_id,target_id,yes_voters,"
              + "no_voters,started_at,expires_at) VALUES(?,?,?,?,?,?,?)")) {
        ps.setInt(1, raid);
        ps.setInt(2, 401);
        ps.setInt(3, 404);
        ps.setString(4, "401,402");
        ps.setString(5, "");
        ps.setLong(6, now);
        ps.setLong(7, now + 60_000L);
        ps.executeUpdate();
      }
      try (PreparedStatement del = conn.prepareStatement(
          "DELETE FROM raid_member WHERE raid_serial=? AND character_id IN (401, 402)")) {
        del.setInt(1, raid);
        del.executeUpdate();
      }
      L085_RaidKickVoteStateGuard.ensureValidLeaderAfterRemoval(conn, raid, 401, now);
      return null;
    });

    Map<String, Object> voteOv = new LinkedHashMap<>();
    L085_RaidKickVoteStateGuard.handleGuardedAnswerKick(dao, 403, new byte[] {0}, voteOv);
    check(Integer.valueOf(0).equals(voteOv.get("Result")), "C's NO vote accepted");
    check(Integer.valueOf(L085_RaidKickVoteStateGuard.VOTE_RESULT_REJECTED)
        .equals(voteOv.get("VoteResult")), "C's NO vote returns VoteResult=2(REJECTED)");
    check(countMember(dao, raid, 404) == 1, "targetInMember=1 (404 not mis-kicked by zombie votes)");
    check(countKickVotes(dao, raid) == 0, "vote cleaned up after rejection");
    System.out.println("  [OK] Sub-B zombie vote (double-insurance): VoteResult=2, targetInMember=1");
  }

  private static void testZombieVotePruneOnMemberExit(P12WaveStateDao dao) throws Exception {
    // Part 1: 4-member raid -> 2 yes voters exit with pruneVoteOnMemberExit -> vote cleared (<3 members)
    int raid4 = createInProgressRaid(dao, "L085_SUBB_PRUNE4", 501, 502, 503, 504);
    long now = System.currentTimeMillis();
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO raid_kick_vote(raid_serial,initiator_id,target_id,yes_voters,"
              + "no_voters,started_at,expires_at) VALUES(?,?,?,?,?,?,?)")) {
        ps.setInt(1, raid4);
        ps.setInt(2, 501);
        ps.setInt(3, 504);
        ps.setString(4, "501,502");
        ps.setString(5, "");
        ps.setLong(6, now);
        ps.setLong(7, now + 60_000L);
        ps.executeUpdate();
      }
      deleteMember(conn, raid4, 501);
      L085_RaidKickVoteStateGuard.pruneVoteOnMemberExit(conn, raid4, 501);
      check("502".equals(queryYesVoters(conn, raid4)), "501 pruned from yes_voters");
      deleteMember(conn, raid4, 502);
      L085_RaidKickVoteStateGuard.pruneVoteOnMemberExit(conn, raid4, 502);
      return null;
    });
    check(countKickVotes(dao, raid4) == 0, "vote auto-cleared when <3 members remain");
    check(countMember(dao, raid4, 504) == 1, "target 504 preserved");

    // Part 2: 5-member raid -> 1 of 2 yes voters exits -> pruned to 1 yes -> remaining 2 vote NO -> REJECTED
    int raid5 = createInProgressRaid(dao, "L085_SUBB_PRUNE5", 601, 602, 603, 604, 605);
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO raid_kick_vote(raid_serial,initiator_id,target_id,yes_voters,"
              + "no_voters,started_at,expires_at) VALUES(?,?,?,?,?,?,?)")) {
        ps.setInt(1, raid5);
        ps.setInt(2, 601);
        ps.setInt(3, 605);
        ps.setString(4, "601,602");
        ps.setString(5, "");
        ps.setLong(6, now);
        ps.setLong(7, now + 60_000L);
        ps.executeUpdate();
      }
      deleteMember(conn, raid5, 602);
      L085_RaidKickVoteStateGuard.pruneVoteOnMemberExit(conn, raid5, 602);
      check("601".equals(queryYesVoters(conn, raid5)), "602 pruned from yes_voters");
      return null;
    });
    Map<String, Object> ov1 = new LinkedHashMap<>();
    L085_RaidKickVoteStateGuard.handleGuardedAnswerKick(dao, 603, new byte[] {0}, ov1);
    check(Integer.valueOf(0).equals(ov1.get("Result")), "603 NO vote accepted");
    check(Integer.valueOf(0).equals(ov1.get("VoteResult")), "vote still pending after 1 NO / 3 eligible");

    Map<String, Object> ov2 = new LinkedHashMap<>();
    L085_RaidKickVoteStateGuard.handleGuardedAnswerKick(dao, 604, new byte[] {0}, ov2);
    check(Integer.valueOf(0).equals(ov2.get("Result")), "604 NO vote accepted");
    check(Integer.valueOf(2).equals(ov2.get("VoteResult")), "2 NO / 3 eligible returns REJECTED(2)");
    check(countMember(dao, raid5, 605) == 1, "target 605 stays in raid");
    System.out.println("  [OK] Sub-B pruneVoteOnMemberExit: departed yes-voters stripped, VoteResult=2");
  }

  private static void testTargetExitClearsVote(P12WaveStateDao dao) throws Exception {
    int raid = createInProgressRaid(dao, "L085_TARGET_EXIT", 701, 702, 703, 704);
    Map<String, Object> kickOv = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, 701, null, new Packet(RaidInstanceService.OP_KICK_MEMBER, encodeTargetId(704)), kickOv);
    check(Integer.valueOf(0).equals(kickOv.get("Result")), "kick vote against 704 created");
    check(countKickVotes(dao, raid) == 1, "vote exists before target exit");

    dao.runAtomic(true, conn -> {
      deleteMember(conn, raid, 704);
      L085_RaidKickVoteStateGuard.pruneVoteOnMemberExit(conn, raid, 704);
      return null;
    });
    check(countKickVotes(dao, raid) == 0, "raid_kick_vote immediately deleted on target exit");
    System.out.println("  [OK] Target exit cleanup: raid_kick_vote cleared immediately");
  }

  private static void testConcurrentSingleAccountReplay32Threads(P12WaveStateDao dao)
      throws Exception {
    int raid = createInProgressRaid(dao, "L085_REPLAY32", 801, 802, 803, 804, 805);
    Map<String, Object> kickOv = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, 801, null, new Packet(RaidInstanceService.OP_KICK_MEMBER, encodeTargetId(805)), kickOv);
    check(Integer.valueOf(0).equals(kickOv.get("Result")), "kick vote against 805 created");

    int threads = 32;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger accepted = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < threads; i++) {
        futures.add(pool.submit(() -> {
          ready.countDown();
          try {
            go.await();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
          }
          Map<String, Object> ov = new LinkedHashMap<>();
          L085_RaidKickVoteStateGuard.handleGuardedAnswerKick(dao, 802, new byte[] {1}, ov);
          if (Integer.valueOf(0).equals(ov.get("Result"))) {
            accepted.incrementAndGet();
          } else {
            rejected.incrementAndGet();
          }
        }));
      }
      ready.await();
      go.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    check(accepted.get() == 1, "exactly 1 vote accepted out of 32 threads, got " + accepted.get());
    check(rejected.get() == 31, "31 duplicate replays rejected, got " + rejected.get());
    check(countMember(dao, raid, 805) == 1, "target 805 not prematurely kicked by replay");
    String yesVoters = dao.runAtomic(false, conn -> queryYesVoters(conn, raid));
    check("801,802".equals(yesVoters), "yes_voters has exactly 801,802, got " + yesVoters);
    System.out.println("  [OK] 32-thread single-account replay: accepted=1, rejected=31, yes=" + yesVoters);
  }

  private static void testConcurrentLeaderTransferVsApproveRace(P12WaveStateDao dao)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      for (int round = 0; round < 10; round++) {
        int base = 900 + round * 5;
        int raid = createInProgressRaid(
            dao, "L085_RACE_" + round, base, base + 1, base + 2, base + 3);
        Map<String, Object> kickOv = new LinkedHashMap<>();
        RaidInstanceService.handlePacket(
            dao, base, null,
            new Packet(RaidInstanceService.OP_KICK_MEMBER, encodeTargetId(base + 2)), kickOv);
        check(Integer.valueOf(0).equals(kickOv.get("Result")), "race vote started round " + round);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<?> fTransfer = pool.submit(() -> {
          ready.countDown();
          awaitLatch(go);
          Map<String, Object> ov = new LinkedHashMap<>();
          RaidInstanceService.handlePacket(
              dao, base, null,
              new Packet(RaidInstanceService.OP_CHANGE_LEADER, encodeTargetId(base + 2)), ov);
        });
        Future<?> fApprove = pool.submit(() -> {
          ready.countDown();
          awaitLatch(go);
          Map<String, Object> ov = new LinkedHashMap<>();
          L085_RaidKickVoteStateGuard.handleGuardedAnswerKick(dao, base + 1, new byte[] {1}, ov);
        });
        ready.await();
        go.countDown();
        fTransfer.get();
        fApprove.get();

        int leaderId = queryLeaderId(dao, raid);
        check(countMember(dao, raid, leaderId) == 1,
            "round " + round + ": leader_id=" + leaderId + " must exist in raid_member");
      }
    } finally {
      pool.shutdownNow();
    }
    System.out.println("  [OK] 10-round concurrent OP_CHANGE_LEADER vs handleGuardedAnswerKick: 0 orphan leaders");
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static byte[] encodeTargetId(int targetId) {
    PacketWriter w = new PacketWriter();
    w.u32(targetId);
    return w.toByteArray();
  }

  private static byte[] encodeEditRaid(String title, boolean isRecruit) {
    PacketWriter w = new PacketWriter();
    w.bytes(RoleListBuilder.wstr(title));
    w.u8(isRecruit ? 1 : 0);
    return w.toByteArray();
  }

  private static void deleteMember(Connection conn, int raidSerial, int charId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, charId);
      ps.executeUpdate();
    }
  }

  private static int queryLeaderId(P12WaveStateDao dao, int raidSerial) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT leader_id FROM raid_instance WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static int countMember(P12WaveStateDao dao, int raidSerial, int charId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countKickVotes(P12WaveStateDao dao, int raidSerial) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String queryYesVoters(Connection conn, int raidSerial) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT yes_voters FROM raid_kick_vote WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("ASSERTION FAILED: " + message);
    }
  }
}
