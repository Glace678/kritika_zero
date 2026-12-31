// 【模块职责】离线红队对抗压测套件，验证 L072 攻城跨周重放、非占领领奖、零出刀 Boss 领奖与换会同周重领防线。
// 【上游入口与下游输出】直接驱动 L072_RewardReplayGuard 与独立临时 SQLite 库，输出逐项断言日志并自动清理临时目录。
// 【线程模型与不变量】单进程隔离临时数据库运行，不触碰生产存档与既有业务代码；所有攻击向量必须 100% 拦截。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L072_RewardReplayGuard 或次日接线后运行本套件复验所有攻防用例。
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.redteam.guards.L072_RewardReplayGuard;

public final class GuildWarBankFuzzTest_PR1315 {
  private static final long ONE_WEEK_SEC = 7L * 86_400L;
  private static final long ONE_WEEK_MS = ONE_WEEK_SEC * 1000L;
  private static final long BASE_EPOCH_SEC = 1_767_571_200L; // 2026-01-05T00:00:00Z (Monday)

  private GuildWarBankFuzzTest_PR1315() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l072-guild-war-bank-fuzz-");
    Path dbPath = tempDir.resolve("l072_fuzz.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedOfflineSchema(dao);
      testSiegeStaleAttendanceAndOwnership(dao);
      testBossZeroDamageAndCrossGuildReplay(dao);
      testBossSubstitutePolicyWithCrossGuildLock(dao);
      System.out.println("PASS: GuildWarBankFuzzTest");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }

  private static void seedOfflineSchema(P12WaveStateDao dao) {
    dao.runAtomic(true, conn -> {
      try (Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS guild_siege_zone ("
                + "zone_id INTEGER PRIMARY KEY, owner_guild_id INTEGER NOT NULL, "
                + "occupied_at INTEGER NOT NULL, state TEXT NOT NULL)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS guild_boss_member_progress ("
                + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
                + "boss_point INTEGER NOT NULL DEFAULT 0, rewarded_level INTEGER NOT NULL DEFAULT 0, "
                + "highest_cleared_stage_level INTEGER NOT NULL DEFAULT 0, "
                + "last_reward_reacquisitionable INTEGER NOT NULL DEFAULT 0, "
                + "updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (guild_id, character_id))");
      }
      return null;
    });
  }

  private static void testSiegeStaleAttendanceAndOwnership(P12WaveStateDao dao) {
    long nowSec = BASE_EPOCH_SEC + 3600L;
    long lastWeekSec = nowSec - ONE_WEEK_SEC;
    String currentCycle = GuildExpeditionService.siegeCycleKey(nowSec * 1000L);
    String lastCycle = GuildExpeditionService.siegeCycleKey(lastWeekSec * 1000L);
    check(!currentCycle.equals(lastCycle), "test timestamps must span different siege cycles");

    upsertSiegeZone(dao, 101, 10, nowSec, "OCCUPIED");

    String staleAttended = "101:" + lastWeekSec;
    expectReject(
        "siege stale last-week timestamp rejected",
        "NOT_ATTENDED",
        () -> dao.runAtomic(true, conn -> {
          L072_RewardReplayGuard.verifySiegeRewardEligibility(
              conn, 10, 101, staleAttended, currentCycle, nowSec);
          return null;
        }));

    expectReject(
        "siege missing timestamp token rejected",
        "NOT_ATTENDED",
        () -> dao.runAtomic(true, conn -> {
          L072_RewardReplayGuard.verifySiegeRewardEligibility(
              conn, 10, 101, "101", currentCycle, nowSec);
          return null;
        }));

    String currentAttended = "101:" + nowSec;
    upsertSiegeZone(dao, 101, 20, nowSec, "OCCUPIED");
    expectReject(
        "siege non-owner guild rejected",
        "NOT_ATTENDED",
        () -> dao.runAtomic(true, conn -> {
          L072_RewardReplayGuard.verifySiegeRewardEligibility(
              conn, 10, 101, currentAttended, currentCycle, nowSec);
          return null;
        }));

    upsertSiegeZone(dao, 101, 10, nowSec, "WITHDRAWN");
    expectReject(
        "siege withdrawn zone rejected",
        "NOT_ATTENDED",
        () -> dao.runAtomic(true, conn -> {
          L072_RewardReplayGuard.verifySiegeRewardEligibility(
              conn, 10, 101, currentAttended, currentCycle, nowSec);
          return null;
        }));

    upsertSiegeZone(dao, 101, 10, nowSec, "OCCUPIED");
    dao.runAtomic(true, conn -> {
      L072_RewardReplayGuard.verifySiegeRewardEligibility(
          conn, 10, 101, "99:" + lastWeekSec + "," + currentAttended, currentCycle, nowSec);
      return null;
    });
    System.out.println("  [OK] Siege stale-week, missing-timestamp, non-owner & withdrawn guards verified");
  }

  private static void testBossZeroDamageAndCrossGuildReplay(P12WaveStateDao dao) {
    long nowMs = (BASE_EPOCH_SEC + 7200L) * 1000L;
    long nextWeekMs = nowMs + ONE_WEEK_MS;
    String week1 = RaidInstanceService.weekKey(Instant.ofEpochMilli(nowMs));
    String week2 = RaidInstanceService.weekKey(Instant.ofEpochMilli(nextWeekMs));
    check(!week1.equals(week2), "boss rollover test must span different weekKey values");

    upsertBossProgress(dao, 10, 1001, 0L, 5, nowMs);
    expectReject(
        "boss zero-damage member rejected",
        "NO_BOSS_PARTICIPATION",
        () -> dao.runAtomic(true, conn -> {
          L072_RewardReplayGuard.acquireCrossGuildBossClaimLock(conn, 10, 1001, 1, nowMs);
          return null;
        }));

    upsertBossProgress(dao, 10, 1002, 5000L, 5, nowMs);
    for (int stage = 1; stage <= 5; stage++) {
      int level = stage;
      dao.runAtomic(true, conn -> {
        L072_RewardReplayGuard.acquireCrossGuildBossClaimLock(conn, 10, 1002, level, nowMs);
        return null;
      });
    }

    // Member leaves Guild 10 and joins Guild 20 in the same week
    upsertBossProgress(dao, 20, 1002, 5000L, 5, nowMs);
    for (int stage = 1; stage <= 5; stage++) {
      int level = stage;
      expectReject(
          "boss cross-guild same-week replay stage " + level + " rejected",
          "ALREADY_CLAIMED_THIS_WEEK",
          () -> dao.runAtomic(true, conn -> {
            L072_RewardReplayGuard.acquireCrossGuildBossClaimLock(conn, 20, 1002, level, nowMs);
            return null;
          }));
    }

    // Next week rollover unlocks stages 1..5 cleanly
    for (int stage = 1; stage <= 5; stage++) {
      int level = stage;
      dao.runAtomic(true, conn -> {
        L072_RewardReplayGuard.acquireCrossGuildBossClaimLock(conn, 20, 1002, level, nextWeekMs);
        return null;
      });
    }
    System.out.println("  [OK] Boss zero-damage rejection, cross-guild stages 1-5 replay lock & next-week unlock verified");
  }

  private static void testBossSubstitutePolicyWithCrossGuildLock(P12WaveStateDao dao) {
    long nowMs = (BASE_EPOCH_SEC + 7200L) * 1000L;
    upsertBossProgress(dao, 10, 1003, 0L, 5, nowMs);
    dao.runAtomic(true, conn -> {
      L072_RewardReplayGuard.acquireCrossGuildBossClaimLock(conn, 10, 1003, 1, nowMs, false);
      return null;
    });

    upsertBossProgress(dao, 20, 1003, 0L, 5, nowMs);
    expectReject(
        "boss substitute member still blocked across guilds in same week",
        "ALREADY_CLAIMED_THIS_WEEK",
        () -> dao.runAtomic(true, conn -> {
          L072_RewardReplayGuard.acquireCrossGuildBossClaimLock(conn, 20, 1003, 1, nowMs, false);
          return null;
        }));
    System.out.println("  [OK] Boss optional substitute mode still enforces cross-guild weekly lock");
  }

  private static void upsertSiegeZone(
      P12WaveStateDao dao, int zoneId, int ownerGuildId, long occupiedAt, String state) {
    dao.runAtomic(true, conn -> {
      String sql =
          "INSERT INTO guild_siege_zone(zone_id, owner_guild_id, occupied_at, state) "
              + "VALUES(?,?,?,?) ON CONFLICT(zone_id) DO UPDATE SET "
              + "owner_guild_id=excluded.owner_guild_id, occupied_at=excluded.occupied_at, "
              + "state=excluded.state";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, zoneId);
        ps.setInt(2, ownerGuildId);
        ps.setLong(3, occupiedAt);
        ps.setString(4, state);
        ps.executeUpdate();
      }
      return null;
    });
  }

  private static void upsertBossProgress(
      P12WaveStateDao dao, int guildId, int characterId, long bossPoint, int highestCleared, long nowMs) {
    dao.runAtomic(true, conn -> {
      String sql =
          "INSERT INTO guild_boss_member_progress("
              + "guild_id, character_id, boss_point, rewarded_level, highest_cleared_stage_level, "
              + "last_reward_reacquisitionable, updated_at) VALUES(?,?,?,0,?,0,?) "
              + "ON CONFLICT(guild_id, character_id) DO UPDATE SET "
              + "boss_point=excluded.boss_point, "
              + "highest_cleared_stage_level=excluded.highest_cleared_stage_level, "
              + "updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, guildId);
        ps.setInt(2, characterId);
        ps.setLong(3, bossPoint);
        ps.setInt(4, highestCleared);
        ps.setLong(5, nowMs);
        ps.executeUpdate();
      }
      return null;
    });
  }

  private static void expectReject(String label, String expectedMessage, Runnable action) {
    try {
      action.run();
    } catch (BusinessRejectionException rejected) {
      check(
          expectedMessage.equals(rejected.getMessage()),
          label + ": expected '" + expectedMessage + "', got '" + rejected.getMessage() + "'");
      return;
    }
    throw new AssertionError(label + ": expected BusinessRejectionException(" + expectedMessage + ")");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }
}
