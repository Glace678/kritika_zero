// 【模块职责】验证 L094 团本全员断线超时死锁基线复现、全局扫尾自愈、单角色惰性对账、宽限期防误踢与周期调度器。
// 【上游入口与下游输出】独立 main 与 runAll 入口；驱动真实 RaidInstanceService、P12WaveStateDao、SQLite 与 L094_RaidDisconnectDeadlockGuard。
// 【线程模型与不变量】每个用例使用隔离 /tmp SQLite 数据库并在 finally 清理；周期调度测试在退出前关闭后台线程。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L094_RaidDisconnectDeadlockGuard 后须全量运行本回归测试并确认 0 存量文件被改动。

package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.EntryPolicy;
import org.jfzr.pvp.RaidInstanceService.RaidActionResult;
import org.jfzr.pvp.RaidInstanceService.StartRaidPolicy;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L094_RaidDisconnectDeadlockGuard;
import org.jfzr.redteam.guards.L094_RaidDisconnectDeadlockGuard.ReconcileResult;
import org.jfzr.redteam.guards.L094_RaidDisconnectDeadlockGuard.SweepReport;

public final class L094_RaidDisconnectDeadlockTest {
  private static final long GRACE_MS = L094_RaidDisconnectDeadlockGuard.DEFAULT_DISCONNECT_GRACE_MS;
  private static final long EXPIRED_OFFSET_MS = 200_000L;
  private static final long WITHIN_GRACE_OFFSET_MS = 30_000L;
  private static final String TEST_REGION = "RgRd01";

  private L094_RaidDisconnectDeadlockTest() {}

  public static void main(String[] args) throws Exception {
    runAll();
  }

  public static void runAll() throws Exception {
    testBaselineTwoPlayerDeadlockRepro();
    testGlobalSweepRecoversTwoPlayerDeadlock();
    testSingleCharacterReconcileAndSoloRaidRecovery();
    testWithinGracePeriodNotEvictedAndAutoJoinSucceeds();
    testPeriodicSweeperRecoversAndStopsCleanly();
    System.out.println("PASS: L094_RaidDisconnectDeadlockTest (all 5 suites passed)");
  }

  public static void testBaselineTwoPlayerDeadlockRepro() throws Exception {
    Path dbPath = Files.createTempFile("l094-baseline-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      String weekKey = RaidInstanceService.weekKey(Instant.now());
      int raidSerial = createAndStartTwoPlayerRaid(dao, 1001, 1002, weekKey);
      RaidInstanceService.onDisconnect(dao, 1001);
      RaidInstanceService.onDisconnect(dao, 1002);
      long expiredLogoutMs = System.currentTimeMillis() - EXPIRED_OFFSET_MS;
      rollbackLogoutTime(dao, raidSerial, expiredLogoutMs);

      Map<String, Object> rejoin1 =
          dispatchOpcode(dao, 1001, RaidInstanceService.OP_AUTO_JOIN_DELAY, intBytes(raidSerial));
      Map<String, Object> rejoin2 =
          dispatchOpcode(dao, 1002, RaidInstanceService.OP_AUTO_JOIN_DELAY, intBytes(raidSerial));
      Map<String, Object> removeTimeoutByMember =
          dispatchOpcode(dao, 1002, RaidInstanceService.OP_REMOVE_TIMEOUT, longBytes(GRACE_MS));
      check(Integer.valueOf(1).equals(rejoin1.get("Result")), "baseline 1001 OP_AUTO_JOIN_DELAY must fail");
      check(Integer.valueOf(1).equals(rejoin2.get("Result")), "baseline 1002 OP_AUTO_JOIN_DELAY must fail");
      check(
          Integer.valueOf(1).equals(removeTimeoutByMember.get("Result")),
          "baseline delayed non-leader OP_REMOVE_TIMEOUT must fail");

      RaidActionResult createBlocked = createRaid(dao, 1001, "BlockedNewRaid");
      check(!createBlocked.success(), "baseline createRaidWithPolicy(1001) must fail");
      check(
          "Character already in an active raid".equals(createBlocked.message()),
          "baseline create error message mismatch: " + createBlocked.message());

      int otherRaid = createRaid(dao, 9001, "OtherRecruitRaid").raidSerial();
      check(otherRaid > 0, "unrelated leader 9001 can create recruit raid");
      RaidActionResult joinBlocked =
          RaidInstanceService.joinRaidWithPolicy(
              dao, otherRaid, 1002, 10020L, "Hero1002", 1, weekKey, EntryPolicy.LEGACY);
      check(!joinBlocked.success(), "baseline joinRaidWithPolicy(1002) must fail");
      check(countZombieInProgressRaids(dao) == 1, "baseline zombie IN_PROGRESS raid remains stuck");
    } finally {
      cleanupDbFiles(dbPath);
    }
  }

  public static void testGlobalSweepRecoversTwoPlayerDeadlock() throws Exception {
    Path dbPath = Files.createTempFile("l094-sweep-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      String weekKey = RaidInstanceService.weekKey(Instant.now());
      int raidSerial = createAndStartTwoPlayerRaid(dao, 1001, 1002, weekKey);
      insertKickVote(dao, raidSerial, 1001, 1002);
      RaidInstanceService.onDisconnect(dao, 1001);
      RaidInstanceService.onDisconnect(dao, 1002);
      long nowMs = System.currentTimeMillis();
      rollbackLogoutTime(dao, raidSerial, nowMs - EXPIRED_OFFSET_MS);

      RaidActionResult beforeCreate = createRaid(dao, 1001, "BeforeSweep");
      check(!beforeCreate.success(), "before sweep createRaidWithPolicy(1001) must fail");

      SweepReport report =
          L094_RaidDisconnectDeadlockGuard.sweepExpiredDelayedRaids(dao, nowMs, GRACE_MS);
      check(report.scannedRaids() == 1, "sweep scannedRaids=1");
      check(report.evictedMembers() == 2, "sweep evictedMembers=2");
      check(report.disbandedRaids() == 1, "sweep disbandedRaids=1");
      check(countZombieInProgressRaids(dao) == 0, "zombie IN_PROGRESS count must be 0 after sweep");
      check("DISBANDED".equals(queryRaidState(dao, raidSerial)), "old raid state must be DISBANDED");
      check(countKickVotes(dao, raidSerial) == 0, "raid_kick_vote must be pruned");

      RaidActionResult afterCreate = createRaid(dao, 1001, "AfterSweep");
      check(afterCreate.success() && afterCreate.raidSerial() > 0, "after sweep createRaidWithPolicy(1001) ok");
      RaidActionResult afterJoin =
          RaidInstanceService.joinRaidWithPolicy(
              dao, afterCreate.raidSerial(), 1002, 10020L, "Hero1002", 1, weekKey, EntryPolicy.LEGACY);
      check(afterJoin.success(), "after sweep joinRaidWithPolicy(1002) ok");
    } finally {
      cleanupDbFiles(dbPath);
    }
  }

  public static void testSingleCharacterReconcileAndSoloRaidRecovery() throws Exception {
    Path dbPath = Files.createTempFile("l094-reconcile-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      String weekKey = RaidInstanceService.weekKey(Instant.now());
      long nowMs = System.currentTimeMillis();

      int soloRaid = createRaid(dao, 1001, "SoloRaid").raidSerial();
      check(
          RaidInstanceService.startRaidWithPolicy(dao, soloRaid, 1001, weekKey, StartRaidPolicy.LEGACY)
              .success(),
          "solo raid started");
      RaidInstanceService.onDisconnect(dao, 1001);
      rollbackLogoutTime(dao, soloRaid, nowMs - EXPIRED_OFFSET_MS);
      check(!createRaid(dao, 1001, "SoloBlocked").success(), "solo raid deadlocked before reconcile");

      ReconcileResult soloRes =
          L094_RaidDisconnectDeadlockGuard.reconcileCharacterBeforeRaidAction(
              dao, 1001, nowMs, GRACE_MS);
      check(soloRes.cleaned() && soloRes.raidDisbanded(), "solo reconcile cleans and disbands");
      check(countZombieInProgressRaids(dao) == 0, "solo zombie IN_PROGRESS count=0");
      check(createRaid(dao, 1001, "SoloRecovered").success(), "solo player creates new raid");

      int duoRaid = createAndStartTwoPlayerRaid(dao, 2001, 2002, weekKey);
      RaidInstanceService.onDisconnect(dao, 2001);
      rollbackLogoutTime(dao, duoRaid, nowMs - EXPIRED_OFFSET_MS);

      ReconcileResult leaderRes =
          L094_RaidDisconnectDeadlockGuard.reconcileCharacterBeforeRaidAction(
              dao, 2001, nowMs, GRACE_MS);
      check(leaderRes.cleaned() && !leaderRes.raidDisbanded(), "expired leader evicted without disband");
      check(leaderRes.newLeaderId() == 2002, "leadership handed over to online member 2002");
      check("IN_PROGRESS".equals(queryRaidState(dao, duoRaid)), "duo raid remains IN_PROGRESS");
      check(queryLeaderId(dao, duoRaid) == 2002, "raid_instance.leader_id updated to 2002");
      check(createRaid(dao, 2001, "FormerLeaderNewRaid").success(), "evicted 2001 can create new raid");
    } finally {
      cleanupDbFiles(dbPath);
    }
  }

  public static void testWithinGracePeriodNotEvictedAndAutoJoinSucceeds() throws Exception {
    Path dbPath = Files.createTempFile("l094-grace-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      String weekKey = RaidInstanceService.weekKey(Instant.now());
      int raidSerial = createAndStartTwoPlayerRaid(dao, 3001, 3002, weekKey);
      RaidInstanceService.onDisconnect(dao, 3001);
      RaidInstanceService.onDisconnect(dao, 3002);
      long nowMs = System.currentTimeMillis();
      rollbackLogoutTime(dao, raidSerial, nowMs - WITHIN_GRACE_OFFSET_MS);

      SweepReport report =
          L094_RaidDisconnectDeadlockGuard.sweepExpiredDelayedRaids(dao, nowMs, GRACE_MS);
      check(report.evictedMembers() == 0, "within grace sweep evictedMembers=0");
      check(report.disbandedRaids() == 0, "within grace sweep disbandedRaids=0");

      ReconcileResult reconcile =
          L094_RaidDisconnectDeadlockGuard.reconcileCharacterBeforeRaidAction(
              dao, 3001, nowMs, GRACE_MS);
      check(!reconcile.cleaned() && !reconcile.raidDisbanded(), "within grace reconcile is no-op");
      check(queryMemberDelayed(dao, raidSerial, 3001) == 1, "member 3001 stays is_delayed=1");

      Map<String, Object> autoJoin =
          dispatchOpcode(dao, 3001, RaidInstanceService.OP_AUTO_JOIN_DELAY, intBytes(raidSerial));
      check(Integer.valueOf(0).equals(autoJoin.get("Result")), "within grace OP_AUTO_JOIN_DELAY Result=0");
      check(
          Integer.valueOf(raidSerial).equals(autoJoin.get("RaidSerial")),
          "within grace OP_AUTO_JOIN_DELAY returns original raidSerial");
      check(queryMemberDelayed(dao, raidSerial, 3001) == 0, "member 3001 restored to online");
    } finally {
      cleanupDbFiles(dbPath);
    }
  }

  public static void testPeriodicSweeperRecoversAndStopsCleanly() throws Exception {
    Path dbPath = Files.createTempFile("l094-periodic-", ".db");
    ScheduledExecutorService sweeper = null;
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      String weekKey = RaidInstanceService.weekKey(Instant.now());
      int raidSerial = createAndStartTwoPlayerRaid(dao, 4001, 4002, weekKey);
      RaidInstanceService.onDisconnect(dao, 4001);
      RaidInstanceService.onDisconnect(dao, 4002);
      rollbackLogoutTime(dao, raidSerial, System.currentTimeMillis() - EXPIRED_OFFSET_MS);

      sweeper = L094_RaidDisconnectDeadlockGuard.startPeriodicSweeper(dao, 1L, GRACE_MS);
      long deadline = System.currentTimeMillis() + 5_000L;
      while (countZombieInProgressRaids(dao) > 0 && System.currentTimeMillis() < deadline) {
        Thread.sleep(100L);
      }
      check(countZombieInProgressRaids(dao) == 0, "periodic sweeper disbanded zombie raid");
      check(createRaid(dao, 4001, "AfterPeriodicSweep").success(), "4001 unlocked after periodic sweep");
    } finally {
      if (sweeper != null) {
        sweeper.shutdownNow();
        sweeper.awaitTermination(3L, TimeUnit.SECONDS);
      }
      cleanupDbFiles(dbPath);
    }
  }

  private static int createAndStartTwoPlayerRaid(
      P12WaveStateDao dao, int leaderId, int memberId, String weekKey) {
    RaidActionResult created = createRaid(dao, leaderId, "L094DuoRaid");
    check(created.success() && created.raidSerial() > 0, "create duo raid ok");
    RaidActionResult joined =
        RaidInstanceService.joinRaidWithPolicy(
            dao,
            created.raidSerial(),
            memberId,
            memberId * 10L,
            "Hero" + memberId,
            1,
            weekKey,
            EntryPolicy.LEGACY);
    check(joined.success(), "join duo raid ok");
    RaidActionResult started =
        RaidInstanceService.startRaidWithPolicy(
            dao, created.raidSerial(), leaderId, weekKey, StartRaidPolicy.LEGACY);
    check(started.success(), "start duo raid ok");
    return created.raidSerial();
  }

  private static RaidActionResult createRaid(P12WaveStateDao dao, int leaderId, String title) {
    return RaidInstanceService.createRaidWithPolicy(
        dao, leaderId, leaderId * 10L, "Hero" + leaderId, title, TEST_REGION, 3, EntryPolicy.LEGACY);
  }

  private static Map<String, Object> dispatchOpcode(
      P12WaveStateDao dao, int characterId, int opcode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    RaidInstanceService.handlePacket(dao, characterId, null, new Packet(opcode, body), overrides);
    return overrides;
  }

  private static void rollbackLogoutTime(P12WaveStateDao dao, int raidSerial, long logoutTimeMs) {
    dao.runAtomic(
        true,
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "UPDATE raid_member SET logout_time_ms = ? "
                      + "WHERE raid_serial = ? AND is_delayed = 1")) {
            ps.setLong(1, logoutTimeMs);
            ps.setInt(2, raidSerial);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private static void insertKickVote(
      P12WaveStateDao dao, int raidSerial, int initiatorId, int targetId) {
    long now = System.currentTimeMillis();
    dao.runAtomic(
        true,
        conn -> {
          String sql = "INSERT OR REPLACE INTO raid_kick_vote("
              + "raid_serial, initiator_id, target_id, yes_voters, no_voters, started_at, expires_at) "
              + "VALUES(?,?,?,?,?,?,?)";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, raidSerial);
            ps.setInt(2, initiatorId);
            ps.setInt(3, targetId);
            ps.setString(4, String.valueOf(initiatorId));
            ps.setString(5, "");
            ps.setLong(6, now);
            ps.setLong(7, now + 60_000L);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private static int countZombieInProgressRaids(P12WaveStateDao dao) {
    return dao.runRead(
        conn -> {
          try (PreparedStatement ps =
                  conn.prepareStatement("SELECT COUNT(*) FROM raid_instance WHERE state = 'IN_PROGRESS'");
              ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
          }
        });
  }

  private static int countKickVotes(P12WaveStateDao dao, int raidSerial) {
    return dao.runRead(
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement("SELECT COUNT(*) FROM raid_kick_vote WHERE raid_serial = ?")) {
            ps.setInt(1, raidSerial);
            try (ResultSet rs = ps.executeQuery()) {
              return rs.next() ? rs.getInt(1) : 0;
            }
          }
        });
  }

  private static String queryRaidState(P12WaveStateDao dao, int raidSerial) {
    return dao.runRead(
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement("SELECT state FROM raid_instance WHERE raid_serial = ?")) {
            ps.setInt(1, raidSerial);
            try (ResultSet rs = ps.executeQuery()) {
              return rs.next() ? rs.getString(1) : "";
            }
          }
        });
  }

  private static int queryLeaderId(P12WaveStateDao dao, int raidSerial) {
    return dao.runRead(
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement("SELECT leader_id FROM raid_instance WHERE raid_serial = ?")) {
            ps.setInt(1, raidSerial);
            try (ResultSet rs = ps.executeQuery()) {
              return rs.next() ? rs.getInt(1) : 0;
            }
          }
        });
  }

  private static int queryMemberDelayed(P12WaveStateDao dao, int raidSerial, int characterId) {
    return dao.runRead(
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "SELECT is_delayed FROM raid_member WHERE raid_serial = ? AND character_id = ?")) {
            ps.setInt(1, raidSerial);
            ps.setInt(2, characterId);
            try (ResultSet rs = ps.executeQuery()) {
              return rs.next() ? rs.getInt(1) : -1;
            }
          }
        });
  }

  private static byte[] intBytes(int value) {
    PacketWriter writer = new PacketWriter();
    writer.u32(value);
    return writer.toByteArray();
  }

  private static byte[] longBytes(long value) {
    PacketWriter writer = new PacketWriter();
    writer.u64(value);
    return writer.toByteArray();
  }

  private static void cleanupDbFiles(Path dbPath) {
    deleteQuietly(dbPath);
    deleteQuietly(Path.of(dbPath.toString() + "-wal"));
    deleteQuietly(Path.of(dbPath.toString() + "-shm"));
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (Exception ignored) {
      System.err.println("[L094] cleanup warning for " + path + ": " + ignored.getMessage());
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("L094_RaidDisconnectDeadlockTest FAILED: " + msg);
    }
  }
}
