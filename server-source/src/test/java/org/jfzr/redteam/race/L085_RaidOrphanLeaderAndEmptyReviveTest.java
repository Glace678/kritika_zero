// 【模块职责】L085 孤儿队长防护与零成员空团复活拦截 32 线程实弹回归测试，验证移交清票、投票复核、终态清零与重启成员资格门禁。
// 【上游入口与下游输出】独立 main 入口，使用临时 SQLite 库与 CyclicBarrier(32) 验证 L085_RaidLeaderAndReviveV2Guard 与 RaidInstanceService。
// 【线程模型与不变量】32 线程并发交错执行队长移交/投票结算与空团重启，确保 leader_id 恒存在于 raid_member 且 0 成员空团零复活。
// 【安全修改指南（供人类与轻量 AI 阅读）】通过 javac + java 直接执行，零外部 JUnit 依赖，并在 finally 自动清理临时数据库。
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
import java.util.concurrent.CyclicBarrier;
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
import org.jfzr.redteam.guards.L085_RaidLeaderAndReviveV2Guard;

public final class L085_RaidOrphanLeaderAndEmptyReviveTest {
  private static final int THREADS = 32;
  private static final int RACE_ROUNDS = 12;
  private static final String WEEK_KEY =
      RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));

  private L085_RaidOrphanLeaderAndEmptyReviveTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l085-orphan-leader-revive-");
    Path dbPath = dir.resolve("l085_v2.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedCharacters(dao);

      testSequentialKickTransferAnswerAndManage(dao);
      testVoteRejectedWhenBelowThreeMembers(dao);
      testConcurrentLeaderTransferVsKickVote32Threads(dao);
      testEmptyFailedRaid32ThreadReviveBlocked(dao);
      testNormalNonEmptyFailedRaidRetrySucceeds(dao);

      System.out.println(
          "PASS: L085_RaidOrphanLeaderAndEmptyReviveTest (all 5 V2 guard suites verified)");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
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
      for (int id = 201; id <= 800; id++) {
        if (id > 201) {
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

  private static void testSequentialKickTransferAnswerAndManage(P12WaveStateDao dao)
      throws Exception {
    int raid = createInProgressRaid(dao, "L085_V2_SEQ", 201, 202, 203, 204);

    // 1. Initiate OP_KICK_MEMBER targeting 203
    Map<String, Object> kickOv = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, 201, null, new Packet(RaidInstanceService.OP_KICK_MEMBER, encodeTargetId(203)),
        kickOv);
    check(Integer.valueOf(0).equals(kickOv.get("Result")), "OP_KICK_MEMBER(203) should succeed");
    check(countKickVotes(dao, raid) == 1, "raid_kick_vote should exist before leader transfer");

    // 2. Guarded OP_CHANGE_LEADER(203) clears vote targeting 203 in same write tx
    Map<String, Object> transferOv = new LinkedHashMap<>();
    L085_RaidLeaderAndReviveV2Guard.handleGuardedChangeLeader(dao, 201, 203, transferOv);
    check(Integer.valueOf(0).equals(transferOv.get("Result")), "guarded leader transfer succeeds");
    check(Integer.valueOf(raid).equals(transferOv.get("RaidSerial")), "RaidSerial matches");
    check(Long.valueOf(203L).equals(transferOv.get("ChangeLeaderOidAccount")),
        "ChangeLeaderOidAccount matches new leader");
    check(countKickVotes(dao, raid) == 0,
        "raid_kick_vote targeting 203 must be cleared immediately on transfer");
    check(queryLeaderId(dao, raid) == 203, "raid_instance.leader_id must be 203");
    check(queryIsLeaderFlag(dao, raid, 203) == 1, "raid_member.is_leader must be 1 for 203");
    check(queryIsLeaderFlag(dao, raid, 201) == 0, "raid_member.is_leader must be 0 for 201");

    // 3. Subsequent OP_ANSWER_KICK(YES) is rejected because vote was already cleared
    Map<String, Object> afterClearVoteOv = new LinkedHashMap<>();
    L085_RaidLeaderAndReviveV2Guard.handleGuardedAnswerKick(
        dao, 202, new byte[] {1}, afterClearVoteOv);
    check(Integer.valueOf(1).equals(afterClearVoteOv.get("Result")),
        "OP_ANSWER_KICK(YES) after cleared vote must fail");
    check(countMember(dao, raid, 203) == 1, "leader203InMember=1 after cleared vote");

    // 4. Double-insurance: even if a stale vote targeting current leader 203 exists,
    //    handleGuardedAnswerKick detects leader_id == target_id, deletes vote, and rejects
    insertKickVote(dao, raid, 201, 203, "201", "");
    Map<String, Object> staleVoteOv = new LinkedHashMap<>();
    L085_RaidLeaderAndReviveV2Guard.handleGuardedAnswerKick(
        dao, 202, new byte[] {1}, staleVoteOv);
    check(Integer.valueOf(1).equals(staleVoteOv.get("Result")),
        "stale vote targeting current leader 203 must be rejected");
    check(Integer.valueOf(L085_RaidLeaderAndReviveV2Guard.VOTE_RESULT_REJECTED)
        .equals(staleVoteOv.get("VoteResult")), "VoteResult must be REJECTED(2)");
    check(countKickVotes(dao, raid) == 0, "stale vote targeting leader 203 deleted");
    check(countMember(dao, raid, 203) == 1, "leader203InMember=1 preserved");
    check(queryLeaderId(dao, raid) == 203, "dbLeader=203 remains valid non-orphan");

    // 5. Management opcodes OP_EDIT_RAID and OP_RAID_FAIL must NOT be locked
    Map<String, Object> editOv = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, 203, null,
        new Packet(RaidInstanceService.OP_EDIT_RAID, encodeEditRaid("Leader203Edit", false)),
        editOv);
    check(Integer.valueOf(0).equals(editOv.get("Result")),
        "OP_EDIT_RAID by new leader 203 must succeed, got " + editOv);

    Map<String, Object> failOv = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(
        dao, 203, null,
        new Packet(RaidInstanceService.OP_RAID_FAIL, encodeOptionalSerial(raid)), failOv);
    check(Boolean.TRUE.equals(failOv.get("IsSuccess")),
        "OP_RAID_FAIL by new leader 203 must succeed, got " + failOv);
    check("FAILED".equals(queryRaidState(dao, raid)), "raid transitioned to FAILED by leader 203");

    System.out.println("  [OK] Case 1 sequential kick->transfer->answer->edit/fail: "
        + "voteClearedOnTransfer=1, leader203InMember=1, editResult=0, failSuccess=true");
  }

  private static void testVoteRejectedWhenBelowThreeMembers(P12WaveStateDao dao) throws Exception {
    int raid = createInProgressRaid(dao, "L085_V2_MIN3", 221, 222, 223);
    insertKickVote(dao, raid, 221, 223, "221", "");
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?")) {
        ps.setInt(1, raid);
        ps.setInt(2, 222);
        ps.executeUpdate();
      }
      return null;
    });

    Map<String, Object> voteOv = new LinkedHashMap<>();
    L085_RaidLeaderAndReviveV2Guard.handleGuardedAnswerKick(dao, 221, new byte[] {1}, voteOv);
    check(Integer.valueOf(1).equals(voteOv.get("Result")),
        "vote with <3 active members must be rejected");
    check(Integer.valueOf(L085_RaidLeaderAndReviveV2Guard.VOTE_RESULT_REJECTED)
        .equals(voteOv.get("VoteResult")), "VoteResult must be REJECTED(2) when <3 members");
    check(countKickVotes(dao, raid) == 0, "invalidated <3-member vote deleted");
    check(countMember(dao, raid, 223) == 1, "target 223 not kicked when <3 members");
    System.out.println("  [OK] Case 2 <3-member vote guard: VoteResult=2, targetPreserved=1");
  }

  private static void testConcurrentLeaderTransferVsKickVote32Threads(P12WaveStateDao dao)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    int orphanLeaderCount = 0;
    try {
      for (int round = 0; round < RACE_ROUNDS; round++) {
        int base = 300 + round * 10;
        int m1 = base + 1;
        int m2 = base + 2;
        int m3 = base + 3;
        int m4 = base + 4;
        int raid = createInProgressRaid(dao, "L085_RACE_" + round, m1, m2, m3, m4);

        Map<String, Object> kickOv = new LinkedHashMap<>();
        RaidInstanceService.handlePacket(
            dao, m1, null, new Packet(RaidInstanceService.OP_KICK_MEMBER, encodeTargetId(m3)),
            kickOv);
        check(Integer.valueOf(0).equals(kickOv.get("Result")), "round " + round + " kick started");

        CyclicBarrier barrier = new CyclicBarrier(THREADS);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < THREADS; t++) {
          final int idx = t;
          futures.add(pool.submit(() -> {
            barrier.await();
            Map<String, Object> ov = new LinkedHashMap<>();
            if (idx % 4 == 0) {
              L085_RaidLeaderAndReviveV2Guard.handleGuardedChangeLeader(dao, m1, m3, ov);
            } else {
              int voter = (idx % 2 == 0) ? m2 : m4;
              L085_RaidLeaderAndReviveV2Guard.handleGuardedAnswerKick(dao, voter, new byte[] {1}, ov);
            }
            return null;
          }));
        }
        for (Future<?> f : futures) {
          f.get();
        }

        int leaderId = queryLeaderId(dao, raid);
        int leaderInMember = countMember(dao, raid, leaderId);
        if (leaderId <= 0 || leaderInMember != 1) {
          orphanLeaderCount++;
        }
        check(leaderId > 0 && leaderInMember == 1,
            "round " + round + " orphan leader detected: leaderId=" + leaderId);
        check(countKickVotesTargeting(dao, raid, leaderId) == 0,
            "round " + round + " stale vote still targets current leader " + leaderId);

        Map<String, Object> editOv = new LinkedHashMap<>();
        RaidInstanceService.handlePacket(
            dao, leaderId, null,
            new Packet(RaidInstanceService.OP_EDIT_RAID, encodeEditRaid("PostRace_" + round, false)),
            editOv);
        check(Integer.valueOf(0).equals(editOv.get("Result")),
            "round " + round + " OP_EDIT_RAID failed for surviving leader " + leaderId);
      }
    } finally {
      pool.shutdownNow();
    }
    check(orphanLeaderCount == 0, "orphanLeaderCount must be 0, got " + orphanLeaderCount);
    System.out.println("  [OK] Case 3 32-thread leader-transfer vs answer-kick (" + RACE_ROUNDS
        + " rounds): orphanLeaderCount=0");
  }

  private static void testEmptyFailedRaid32ThreadReviveBlocked(P12WaveStateDao dao)
      throws Exception {
    // Subcase A: all members leave -> markEmptyTerminalState clears leader_id=0
    int emptyCleanRaid = createInProgressRaid(dao, "L085_EMPTY_CLEAN", 501, 502, 503);
    insertKickVote(dao, emptyCleanRaid, 501, 503, "501", "");
    long now = System.currentTimeMillis();
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "DELETE FROM raid_member WHERE raid_serial=?")) {
        ps.setInt(1, emptyCleanRaid);
        ps.executeUpdate();
      }
      boolean transitioned = L085_RaidLeaderAndReviveV2Guard.ensureValidLeaderAfterRemoval(
          conn, emptyCleanRaid, 501, now);
      check(transitioned, "ensureValidLeaderAfterRemoval must transition empty raid to FAILED");
      return null;
    });
    check("FAILED".equals(queryRaidState(dao, emptyCleanRaid)), "empty raid state=FAILED");
    check(queryLeaderId(dao, emptyCleanRaid) == 0, "empty raid leader_id=0");
    check(queryLeaderAccountId(dao, emptyCleanRaid) == 0L, "empty raid leader_account_id=0");
    check(queryIsRecruit(dao, emptyCleanRaid) == 0, "empty raid is_recruit=0");
    check(countMembers(dao, emptyCleanRaid) == 0, "empty raid members=0");
    check(countKickVotes(dao, emptyCleanRaid) == 0, "empty raid kick votes cleared");

    int revivedClean = runConcurrentRetry32Threads(dao, emptyCleanRaid, 501);
    check(revivedClean == 0, "clean empty FAILED raid must have revivedCount=0, got " + revivedClean);
    check("FAILED".equals(queryRaidState(dao, emptyCleanRaid)), "state remains FAILED");
    check(countMembers(dao, emptyCleanRaid) == 0, "members remains 0");
    check(queryIsRecruit(dao, emptyCleanRaid) == 0, "is_recruit remains 0");
    check(queryLeaderId(dao, emptyCleanRaid) == 0, "leader_id remains 0");

    // Subcase B: legacy 0-member FAILED raid that still has orphan leader_id=511
    int emptyLegacyRaid = createInProgressRaid(dao, "L085_EMPTY_LEGACY", 511, 512, 513);
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "DELETE FROM raid_member WHERE raid_serial=?")) {
        ps.setInt(1, emptyLegacyRaid);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE raid_instance SET state='FAILED', is_recruit=0 WHERE raid_serial=?")) {
        ps.setInt(1, emptyLegacyRaid);
        ps.executeUpdate();
      }
      return null;
    });
    check(queryLeaderId(dao, emptyLegacyRaid) == 511, "legacy empty raid retains orphan leader_id=511");

    int revivedLegacy = runConcurrentRetry32Threads(dao, emptyLegacyRaid, 511);
    check(revivedLegacy == 0,
        "legacy empty FAILED raid with orphan leader must have revivedCount=0, got " + revivedLegacy);
    check("FAILED".equals(queryRaidState(dao, emptyLegacyRaid)), "legacy state remains FAILED");
    check(countMembers(dao, emptyLegacyRaid) == 0, "legacy members remains 0");
    check(queryIsRecruit(dao, emptyLegacyRaid) == 0, "legacy is_recruit remains 0");

    System.out.println("  [OK] Case 4 32-thread empty FAILED revive blocked: "
        + "revivedCount=0 (clean=0, legacyOrphan=0), state=FAILED, members=0, is_recruit=0, leader_id=0");
  }

  private static int runConcurrentRetry32Threads(
      P12WaveStateDao dao, int raidSerial, int actorId) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    AtomicInteger revived = new AtomicInteger();
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int t = 0; t < THREADS; t++) {
        futures.add(pool.submit(() -> {
          barrier.await();
          boolean ok = dao.runAtomic(true, conn ->
              L085_RaidLeaderAndReviveV2Guard.guardRetryFailedRaid(
                  conn, raidSerial, actorId, System.currentTimeMillis()));
          if (ok) {
            revived.incrementAndGet();
          }
          return null;
        }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    return revived.get();
  }

  private static void testNormalNonEmptyFailedRaidRetrySucceeds(P12WaveStateDao dao)
      throws Exception {
    int raid = createInProgressRaid(dao, "L085_NORMAL_RETRY", 601, 602, 603);
    check(RaidInstanceService.failRaid(dao, raid), "raid transitioned to FAILED");
    check("FAILED".equals(queryRaidState(dao, raid)), "state is FAILED before retry");
    check(countMembers(dao, raid) == 3, "non-empty raid still has 3 members");

    // Non-leader member cannot retry
    boolean nonLeaderOk = dao.runAtomic(true, conn ->
        L085_RaidLeaderAndReviveV2Guard.guardRetryFailedRaid(
            conn, raid, 602, System.currentTimeMillis()));
    check(!nonLeaderOk, "non-leader 602 must be rejected from retrying FAILED raid");
    check("FAILED".equals(queryRaidState(dao, raid)), "state stays FAILED after non-leader attempt");

    // Current leader who is still in raid_member succeeds
    boolean leaderOk = dao.runAtomic(true, conn ->
        L085_RaidLeaderAndReviveV2Guard.guardRetryFailedRaid(
            conn, raid, 601, System.currentTimeMillis()));
    check(leaderOk, "active leader 601 must succeed retrying non-empty FAILED raid");
    check("RECRUITING".equals(queryRaidState(dao, raid)), "state transitioned to RECRUITING");
    check(queryIsRecruit(dao, raid) == 1, "is_recruit=1 after valid retry");
    check(countMembers(dao, raid) == 3, "all 3 members preserved after valid retry");
    check(queryLeaderId(dao, raid) == 601, "leader_id remains 601");

    System.out.println("  [OK] Case 5 normal non-empty FAILED raid retry: "
        + "nonLeaderRejected=true, leaderRetry=true, state=RECRUITING, members=3");
  }

  private static void insertKickVote(
      P12WaveStateDao dao, int raidSerial, int initiatorId, int targetId,
      String yesVoters, String noVoters) {
    long now = System.currentTimeMillis();
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO raid_kick_vote(raid_serial,initiator_id,target_id,yes_voters,"
              + "no_voters,started_at,expires_at) VALUES(?,?,?,?,?,?,?)")) {
        ps.setInt(1, raidSerial);
        ps.setInt(2, initiatorId);
        ps.setInt(3, targetId);
        ps.setString(4, yesVoters);
        ps.setString(5, noVoters);
        ps.setLong(6, now);
        ps.setLong(7, now + 60_000L);
        ps.executeUpdate();
      }
      return null;
    });
  }

  private static int queryLeaderId(P12WaveStateDao dao, int raidSerial) {
    return dao.runRead(conn -> queryInt(
        conn, "SELECT leader_id FROM raid_instance WHERE raid_serial=?", raidSerial));
  }

  private static long queryLeaderAccountId(P12WaveStateDao dao, int raidSerial) {
    return dao.runRead(conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT leader_account_id FROM raid_instance WHERE raid_serial=?")) {
        ps.setInt(1, raidSerial);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : -1L;
        }
      }
    });
  }

  private static String queryRaidState(P12WaveStateDao dao, int raidSerial) {
    return dao.runRead(conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT state FROM raid_instance WHERE raid_serial=?")) {
        ps.setInt(1, raidSerial);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getString(1) : "";
        }
      }
    });
  }

  private static int queryIsRecruit(P12WaveStateDao dao, int raidSerial) {
    return dao.runRead(conn -> queryInt(
        conn, "SELECT is_recruit FROM raid_instance WHERE raid_serial=?", raidSerial));
  }

  private static int queryIsLeaderFlag(P12WaveStateDao dao, int raidSerial, int characterId) {
    return dao.runRead(conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT is_leader FROM raid_member WHERE raid_serial=? AND character_id=?")) {
        ps.setInt(1, raidSerial);
        ps.setInt(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : -1;
        }
      }
    });
  }

  private static int countMember(P12WaveStateDao dao, int raidSerial, int characterId) {
    return dao.runRead(conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT COUNT(*) FROM raid_member WHERE raid_serial=? AND character_id=?")) {
        ps.setInt(1, raidSerial);
        ps.setInt(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    });
  }

  private static int countMembers(P12WaveStateDao dao, int raidSerial) {
    return dao.runRead(conn -> queryInt(
        conn, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=?", raidSerial));
  }

  private static int countKickVotes(P12WaveStateDao dao, int raidSerial) {
    return dao.runRead(conn -> queryInt(
        conn, "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=?", raidSerial));
  }

  private static int countKickVotesTargeting(P12WaveStateDao dao, int raidSerial, int targetId) {
    return dao.runRead(conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial=? AND target_id=?")) {
        ps.setInt(1, raidSerial);
        ps.setInt(2, targetId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    });
  }

  private static int queryInt(Connection conn, String sql, int param) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static byte[] encodeTargetId(int targetId) {
    PacketWriter w = new PacketWriter();
    w.u32(targetId);
    return w.toByteArray();
  }

  private static byte[] encodeOptionalSerial(int raidSerial) {
    PacketWriter w = new PacketWriter();
    w.u32(raidSerial);
    return w.toByteArray();
  }

  private static byte[] encodeEditRaid(String title, boolean isRecruit) {
    PacketWriter w = new PacketWriter();
    w.bytes(RoleListBuilder.wstr(title));
    w.u8(isRecruit ? 1 : 0);
    return w.toByteArray();
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
