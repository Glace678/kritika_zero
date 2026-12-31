// 【模块职责】验证 L004 公会得分归属账本、冷启动回退对齐、师徒与公会封禁/删角过滤及达成时间确定性排序。
// 【上游入口与下游输出】直接驱动 L004GuildScoreAttributionStore、L004GuildRankQueryService、L004MentorRankQueryService 与 L004RankRouter。
// 【线程模型与不变量】单 JVM 临时 SQLite 库串行断言，零触碰线上库，验证只读不建表、退会 0 迁移与插入序无关排序。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L004 账本、查询或路由逻辑后运行本测试与 WorldBossMentorKirenosRankRegression。
package org.jfzr.expansion.l004;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.expansion.l004.L004GuildRankQueryService.GuildMemberRankRow;
import org.jfzr.expansion.l004.L004GuildRankQueryService.GuildRankRow;
import org.jfzr.expansion.l004.L004MentorRankQueryService.MentorRankRow;

public final class L004GuildMentorIsolationTest {
  private static int assertions;

  private L004GuildMentorIsolationTest() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 1 && args[0].startsWith("--stage-points=")) {
      verifyMilestoneReceipt(args[0].substring("--stage-points=".length()));
      return;
    }
    verifyMilestoneReceipt("points");
    verifyMilestoneReceipt("receipt");
    verifyEmptyReadOnlySafety();
    verifyColdStartFallbackPreventsMigration();
    verifyGuildLeaveKickRejoinZeroMigration();
    verifyGuildTieBreakingAndBanDeleteFilter(false);
    verifyGuildTieBreakingAndBanDeleteFilter(true);
    verifyMentorFilterAndDeterministicSort(false);
    verifyMentorFilterAndDeterministicSort(true);
    verifyRouterDispatch();
    System.out.println("PASS: L004GuildMentorIsolationTest assertions=" + assertions);
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L004GuildMentorIsolationTest failed: " + message);
    }
  }

  private static void withTempDb(String prefix, DbRunner runner) throws Exception {
    Path dir = Files.createTempDirectory(prefix);
    Path dbPath = dir.resolve("l004.db");
    try (Database db = new Database(dbPath.toString())) {
      runner.run(db, new P12WaveStateDao(db));
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir.resolve("l004.db-wal"));
      Files.deleteIfExists(dir.resolve("l004.db-shm"));
      Files.deleteIfExists(dir);
    }
  }

  @FunctionalInterface
  private interface DbRunner {
    void run(Database db, P12WaveStateDao dao) throws Exception;
  }

  private static void verifyMilestoneReceipt(String failingWrite) throws Exception {
    String event = switch (failingWrite) {
      case "points" -> "UPDATE OF milestone_points ON p12_mentor_binding";
      case "receipt" -> "INSERT ON p12_mentor_milestone_log";
      default -> throw new IllegalArgumentException("Unknown stage write: " + failingWrite);
    };
    withTempDb("mentor-clear-receipt-", (db, dao) -> {
      db.applySchema();
      try (var c = db.open(); var st = c.createStatement()) {
        P12FriendMentorService.ensureMentorSchema(c);
        st.execute("INSERT INTO p12_mentor_binding(mentor_id,apprentice_id,status,updated_at) "
            + "VALUES(401,402,'ACTIVE',0)");
        st.execute("CREATE TRIGGER hold_stage BEFORE " + event + " BEGIN SELECT RAISE(IGNORE); END");
      }
      List<Long> party = List.of(401L, 402L);
      try {
        P12FriendMentorService.onPartyStageCleared(dao, party, 7, "chapter-one");
        throw new AssertionError("A missing " + failingWrite + " write was reported as successful");
      } catch (IllegalStateException expected) {
        check(expected.getCause() instanceof java.sql.SQLException, "caller sees the storage failure");
      }
      try (var c = db.open(); var st = c.createStatement()) {
        try (var row = st.executeQuery("SELECT milestone_points, (SELECT COUNT(*) FROM "
            + "p12_mentor_milestone_log) FROM p12_mentor_binding")) {
          check(row.next() && row.getInt(1) == 0 && row.getInt(2) == 0, "rollback keeps both sides empty");
        }
        st.execute("DROP TRIGGER hold_stage");
      }
      check(P12FriendMentorService.onPartyStageCleared(dao, party, 7, "chapter-one") == 1,
          "retry adds the points");
      check(P12FriendMentorService.onPartyStageCleared(dao, party, 7, "chapter-one") == 0,
          "the same stage receipt is not awarded twice");
      try (var c = db.open(); var st = c.createStatement(); var row = st.executeQuery(
          "SELECT milestone_points,(SELECT COUNT(*) FROM p12_mentor_milestone_log) FROM p12_mentor_binding")) {
        check(row.next() && row.getInt(1) == 7 && row.getInt(2) == 1, "one committed clear, seven points");
      }
    });
  }

  private static void seedBaseTables(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_guild("
              + "id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE, "
              + "level INTEGER NOT NULL DEFAULT 1, notice_writer TEXT NOT NULL DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_member("
              + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
              + "grade TEXT NOT NULL DEFAULT 'NORMAL', joined_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_guild_competition("
              + "character_id INTEGER NOT NULL, mode TEXT NOT NULL, "
              + "score INTEGER NOT NULL DEFAULT 0, stage_cleared INTEGER NOT NULL DEFAULT 0, "
              + "season_key TEXT NOT NULL DEFAULT 'CURRENT', updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY (character_id, mode, season_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_mentor_binding("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, mentor_id INTEGER NOT NULL, "
              + "apprentice_id INTEGER NOT NULL, status TEXT NOT NULL, "
              + "milestone_points INTEGER NOT NULL DEFAULT 0, "
              + "graduation_claimed INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)");
    }
  }

  private static void insertAccountAndChar(
      Connection conn, int accId, int banned, int charId, String name, String deleteAt)
      throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT OR IGNORE INTO account(id, login, banned) VALUES(?, ?, ?)")) {
      ps.setInt(1, accId);
      ps.setString(2, "login_" + accId);
      ps.setInt(3, banned);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO game_character(id, account_id, slot_index, name, delete_at) VALUES(?, ?, ?, ?, ?)")) {
      ps.setInt(1, charId);
      ps.setInt(2, accId);
      ps.setInt(3, charId);
      ps.setString(4, name);
      ps.setString(5, deleteAt);
      ps.executeUpdate();
    }
  }

  private static boolean tableExists(Database db, String tableName) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  private static void verifyEmptyReadOnlySafety() throws Exception {
    withTempDb("l004-empty-", (db, dao) -> {
      check(L004GuildRankQueryService.queryGuildBossLeaderboard(dao, "CURRENT", 10).isEmpty(),
          "empty DB guild boss rank should be empty");
      check(L004GuildRankQueryService.queryGuildCompetitionLeaderboard(dao, "CURRENT", 10).isEmpty(),
          "empty DB guild competition rank should be empty");
      check(L004GuildRankQueryService.queryGuildBossMemberRanks(dao, 10, "CURRENT", 10).isEmpty(),
          "empty DB guild boss member ranks should be empty");
      check(L004GuildRankQueryService.querySelfGuildRank(dao, 101, "GUILD_BOSS", "CURRENT") == null,
          "empty DB self guild rank should be null");
      check(L004MentorRankQueryService.topMentorRanks(dao, 10).isEmpty(),
          "empty DB mentor rank should be empty");
      check(L004MentorRankQueryService.findMentorRank(dao, 101L) == null,
          "empty DB self mentor rank should be null");
      check(!tableExists(db, L004GuildScoreAttributionStore.TABLE_ATTRIBUTION),
          "read-only queries must not create l004_guild_score_attribution");
      check(!tableExists(db, "p12_mentor_binding"),
          "read-only queries must not create p12_mentor_binding");
    });
  }

  private static void verifyColdStartFallbackPreventsMigration() throws Exception {
    withTempDb("l004-coldstart-", (db, dao) -> {
      seedBaseTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        insertAccountAndChar(conn, 1, 0, 101, "Mercenary", null);
        insertAccountAndChar(conn, 2, 0, 102, "LegitMember", null);
        st.execute("INSERT INTO game_guild VALUES(10, 'GuildA', 5, 'LeadA')");
        st.execute("INSERT INTO game_guild VALUES(20, 'GuildB', 5, 'LeadB')");
        // Mercenary earned 900 in GuildA at t=1000, then left GuildA and joined GuildB at t=2000.
        st.execute("INSERT INTO p12_guild_competition VALUES(101, 'GUILD_BOSS', 900, 3, 'CURRENT', 1000)");
        st.execute("INSERT INTO guild_member VALUES(101, 20, 'NORMAL', 2000)");
        // LegitMember joined GuildB at t=2000 and earned 400 at t=2500 (updated_at >= joined_at).
        st.execute("INSERT INTO p12_guild_competition VALUES(102, 'GUILD_BOSS', 400, 2, 'CURRENT', 2500)");
        st.execute("INSERT INTO guild_member VALUES(102, 20, 'NORMAL', 2000)");
      }

      List<GuildRankRow> bossRanks =
          L004GuildRankQueryService.queryGuildBossLeaderboard(dao, "CURRENT", 10);
      check(bossRanks.size() == 2, "cold-start returns 2 guilds");
      check(bossRanks.get(0).guildId() == 20 && bossRanks.get(0).totalScore() == 400L,
          "cold-start GuildB only gets LegitMember 400, 0 migrated from Mercenary");
      check(bossRanks.get(1).guildId() == 10 && bossRanks.get(1).totalScore() == 0L,
          "cold-start GuildA has 0 legacy current-member score");
      check(!tableExists(db, L004GuildScoreAttributionStore.TABLE_ATTRIBUTION),
          "cold-start read must not create ledger table");
    });
  }

  private static void verifyGuildLeaveKickRejoinZeroMigration() throws Exception {
    withTempDb("l004-migration-", (db, dao) -> {
      seedBaseTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        insertAccountAndChar(conn, 1, 0, 101, "HighScorer", null);
        insertAccountAndChar(conn, 2, 0, 102, "GuildBMember", null);
        st.execute("INSERT INTO game_guild VALUES(10, 'GuildA', 7, 'MasterA')");
        st.execute("INSERT INTO game_guild VALUES(20, 'GuildB', 7, 'MasterB')");
        st.execute("INSERT INTO guild_member VALUES(101, 10, 'NORMAL', 900)");
        st.execute("INSERT INTO guild_member VALUES(102, 20, 'NORMAL', 900)");
      }

      check(L004GuildScoreAttributionStore.recordScoreForCurrentGuild(
          dao, 101, "GUILD_BOSS", "CURRENT", 1000L, 5, 1000L), "record boss score in GuildA");
      check(L004GuildScoreAttributionStore.recordScoreForCurrentGuild(
          dao, 101, "COMPETITION", "CURRENT", 800L, 0, 1005L), "record comp score in GuildA");

      // HighScorer leaves / is kicked from GuildA and joins GuildB.
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DELETE FROM guild_member WHERE character_id = 101");
        st.execute("INSERT INTO guild_member VALUES(101, 20, 'NORMAL', 2000)");
      }

      List<GuildRankRow> bossAfterMove =
          L004GuildRankQueryService.queryGuildBossLeaderboard(dao, "CURRENT", 10);
      check(bossAfterMove.get(0).guildId() == 10 && bossAfterMove.get(0).totalScore() == 1000L,
          "GuildA retains 1000 boss score after member leaves");
      check(bossAfterMove.get(1).guildId() == 20 && bossAfterMove.get(1).totalScore() == 0L,
          "GuildB receives 0 migrated boss score");

      List<GuildRankRow> compAfterMove =
          L004GuildRankQueryService.queryGuildCompetitionLeaderboard(dao, "CURRENT", 10);
      check(compAfterMove.get(0).guildId() == 10 && compAfterMove.get(0).totalScore() == 800L,
          "GuildA retains 800 competition score after member leaves");
      check(compAfterMove.get(1).guildId() == 20 && compAfterMove.get(1).totalScore() == 0L,
          "GuildB receives 0 migrated competition score");

      List<GuildMemberRankRow> guildBMembersBefore =
          L004GuildRankQueryService.queryGuildBossMemberRanks(dao, 20, "CURRENT", 10);
      check(guildBMembersBefore.isEmpty(), "GuildB member breakdown has 0 migrated entries");

      // HighScorer now earns 300 new boss score in GuildB.
      check(L004GuildScoreAttributionStore.recordScoreForCurrentGuild(
          dao, 101, "GUILD_BOSS", "CURRENT", 300L, 2, 2100L), "record new boss score in GuildB");

      List<GuildRankRow> bossAfterNewScore =
          L004GuildRankQueryService.queryGuildBossLeaderboard(dao, "CURRENT", 10);
      check(bossAfterNewScore.get(0).guildId() == 10 && bossAfterNewScore.get(0).totalScore() == 1000L,
          "GuildA remains at 1000");
      check(bossAfterNewScore.get(1).guildId() == 20 && bossAfterNewScore.get(1).totalScore() == 300L,
          "GuildB only has newly earned 300 score");

      List<GuildMemberRankRow> guildBMembersAfter =
          L004GuildRankQueryService.queryGuildBossMemberRanks(dao, 20, "CURRENT", 10);
      check(guildBMembersAfter.size() == 1 && guildBMembersAfter.get(0).characterId() == 101
          && guildBMembersAfter.get(0).score() == 300L,
          "GuildB member breakdown shows only new 300 score");
    });
  }

  private static void verifyGuildTieBreakingAndBanDeleteFilter(boolean reverseInsert) throws Exception {
    withTempDb("l004-guild-sort-", (db, dao) -> {
      seedBaseTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        insertAccountAndChar(conn, 1, 0, 101, "G10_M1", null);
        insertAccountAndChar(conn, 2, 0, 102, "G10_M2", null);
        insertAccountAndChar(conn, 3, 0, 201, "G20_M1", null);
        insertAccountAndChar(conn, 4, 0, 301, "G30_M1", null);
        insertAccountAndChar(conn, 5, 1, 401, "BannedChar", null);
        insertAccountAndChar(conn, 6, 0, 402, "DeletedChar", "2026-01-01T00:00:00Z");

        st.execute("INSERT INTO game_guild VALUES(30, 'Guild30', 9, 'M30')");
        st.execute("INSERT INTO game_guild VALUES(20, 'Guild20', 8, 'M20')");
        st.execute("INSERT INTO game_guild VALUES(10, 'Guild10', 10, 'M10')");
        st.execute("INSERT INTO game_guild VALUES(40, 'Guild40', 10, 'M40')");
        st.execute("INSERT INTO guild_member VALUES(101, 10, 'MASTER', 100)");
        st.execute("INSERT INTO guild_member VALUES(102, 10, 'NORMAL', 100)");
        st.execute("INSERT INTO guild_member VALUES(201, 20, 'MASTER', 100)");
        st.execute("INSERT INTO guild_member VALUES(301, 30, 'MASTER', 100)");
        st.execute("INSERT INTO guild_member VALUES(401, 40, 'MASTER', 100)");
        st.execute("INSERT INTO guild_member VALUES(402, 40, 'NORMAL', 100)");
      }

      // Guild20: 600 at t=200; Guild30: 600 at t=200 (tie on score & time -> guild_id 20 < 30)
      // Guild10: 600 via 300@t=100 + 300@t=250 -> first_achieved_at=250 (ranks after 20 & 30)
      // Guild40: 9999 from banned + 8888 from deleted -> filtered out -> total_score=0
      if (!reverseInsert) {
        L004GuildScoreAttributionStore.recordScoreDelta(dao, 101, 10, "GUILD_BOSS", "CURRENT", 300L, 1, 100L);
        L004GuildScoreAttributionStore.recordScoreDelta(dao, 102, 10, "GUILD_BOSS", "CURRENT", 300L, 1, 250L);
        L004GuildScoreAttributionStore.recordScoreDelta(dao, 201, 20, "GUILD_BOSS", "CURRENT", 600L, 2, 200L);
        L004GuildScoreAttributionStore.recordScoreDelta(dao, 301, 30, "GUILD_BOSS", "CURRENT", 600L, 2, 200L);
        L004GuildScoreAttributionStore.recordScoreDelta(dao, 401, 40, "GUILD_BOSS", "CURRENT", 9999L, 9, 50L);
        L004GuildScoreAttributionStore.recordScoreDelta(dao, 402, 40, "GUILD_BOSS", "CURRENT", 8888L, 8, 60L);
      } else {
        L004GuildScoreAttributionStore.recordScoreDelta(dao, 402, 40, "GUILD_BOSS", "CURRENT", 8888L, 8, 60L);
        L004GuildScoreAttributionStore.recordScoreDelta(dao, 401, 40, "GUILD_BOSS", "CURRENT", 9999L, 9, 50L);
        L004GuildScoreAttributionStore.recordScoreDelta(dao, 301, 30, "GUILD_BOSS", "CURRENT", 600L, 2, 200L);
        L004GuildScoreAttributionStore.recordScoreDelta(dao, 201, 20, "GUILD_BOSS", "CURRENT", 600L, 2, 200L);
        L004GuildScoreAttributionStore.recordScoreDelta(dao, 102, 10, "GUILD_BOSS", "CURRENT", 300L, 1, 250L);
        L004GuildScoreAttributionStore.recordScoreDelta(dao, 101, 10, "GUILD_BOSS", "CURRENT", 300L, 1, 100L);
      }

      List<GuildRankRow> firstQuery =
          L004GuildRankQueryService.queryGuildBossLeaderboard(dao, "CURRENT", 10);
      List<GuildRankRow> secondQuery =
          L004GuildRankQueryService.queryGuildBossLeaderboard(dao, "CURRENT", 10);
      check(firstQuery.equals(secondQuery), "repeated guild queries must be 100% identical");
      check(firstQuery.size() == 4, "all 4 guilds returned");
      check(firstQuery.get(0).guildId() == 20 && firstQuery.get(0).rank() == 1,
          "rank 1 must be Guild20 (600, t=200, id=20)");
      check(firstQuery.get(1).guildId() == 30 && firstQuery.get(1).rank() == 2,
          "rank 2 must be Guild30 (600, t=200, id=30)");
      check(firstQuery.get(2).guildId() == 10 && firstQuery.get(2).rank() == 3,
          "rank 3 must be Guild10 (600, t=250, id=10)");
      check(firstQuery.get(3).guildId() == 40 && firstQuery.get(3).totalScore() == 0L,
          "Guild40 banned/deleted scores must be filtered to 0");

      GuildRankRow self10 =
          L004GuildRankQueryService.querySelfGuildRank(dao, 101, "GUILD_BOSS", "CURRENT");
      check(self10 != null && self10.rank() == 3 && self10.guildId() == 10,
          "self guild rank matches leaderboard rank 3");

      // Member tie-break inside Guild10: both 300, char 101 achieved at t=100 < char 102 at t=250.
      List<GuildMemberRankRow> members10 =
          L004GuildRankQueryService.queryGuildBossMemberRanks(dao, 10, "CURRENT", 10);
      check(members10.size() == 2 && members10.get(0).characterId() == 101
          && members10.get(1).characterId() == 102,
          "member breakdown orders tied scores by achieved_at ASC");

      // Guild40 member breakdown must exclude banned & deleted characters.
      List<GuildMemberRankRow> members40 =
          L004GuildRankQueryService.queryGuildBossMemberRanks(dao, 40, "CURRENT", 10);
      check(members40.isEmpty(), "banned and deleted members excluded from member breakdown");
    });
  }

  private static void verifyMentorFilterAndDeterministicSort(boolean reverseInsert) throws Exception {
    withTempDb("l004-mentor-sort-", (db, dao) -> {
      seedBaseTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        insertAccountAndChar(conn, 1, 0, 501, "Mentor_Early", null);
        insertAccountAndChar(conn, 2, 0, 502, "Mentor_TieA", null);
        insertAccountAndChar(conn, 3, 0, 503, "Mentor_TieB", null);
        insertAccountAndChar(conn, 4, 0, 504, "Mentor_BrokenOnly", null);
        insertAccountAndChar(conn, 5, 1, 505, "Mentor_Banned", null);
        insertAccountAndChar(conn, 6, 0, 506, "Mentor_Deleted", "2026-01-02T00:00:00Z");

        String[] rows = {
            "INSERT INTO p12_mentor_binding(mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
                + "VALUES(501, 901, 'GRADUATED', 100, 1, 1000)",
            "INSERT INTO p12_mentor_binding(mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
                + "VALUES(501, 902, 'ACTIVE', 50, 0, 1100)",
            "INSERT INTO p12_mentor_binding(mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
                + "VALUES(502, 903, 'GRADUATED', 100, 1, 1200)",
            "INSERT INTO p12_mentor_binding(mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
                + "VALUES(502, 904, 'ACTIVE', 50, 0, 1300)",
            "INSERT INTO p12_mentor_binding(mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
                + "VALUES(503, 905, 'GRADUATED', 100, 1, 1200)",
            "INSERT INTO p12_mentor_binding(mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
                + "VALUES(503, 906, 'ACTIVE', 50, 0, 1400)",
            "INSERT INTO p12_mentor_binding(mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
                + "VALUES(504, 907, 'BROKEN', 999, 1, 500)",
            "INSERT INTO p12_mentor_binding(mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
                + "VALUES(504, 908, 'PENDING', 999, 0, 500)",
            "INSERT INTO p12_mentor_binding(mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
                + "VALUES(505, 909, 'GRADUATED', 999, 1, 100)",
            "INSERT INTO p12_mentor_binding(mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
                + "VALUES(506, 910, 'GRADUATED', 999, 1, 100)"
        };
        if (!reverseInsert) {
          for (String sql : rows) {
            st.execute(sql);
          }
        } else {
          for (int i = rows.length - 1; i >= 0; i--) {
            st.execute(rows[i]);
          }
        }
      }

      List<MentorRankRow> top1 = L004MentorRankQueryService.topMentorRanks(dao, 10);
      List<MentorRankRow> top2 = L004MentorRankQueryService.topMentorRanks(dao, 10);
      check(top1.equals(top2), "repeated mentor queries must be 100% identical");
      check(top1.size() == 3, "BROKEN/PENDING/banned/deleted mentors must be 100% filtered out");
      check(top1.get(0).mentorId() == 501L && top1.get(0).rank() == 1,
          "rank 1 must be 501 (MIN updated_at=1000)");
      check(top1.get(1).mentorId() == 502L && top1.get(1).rank() == 2,
          "rank 2 must be 502 (MIN updated_at=1200, mentor_id 502 < 503)");
      check(top1.get(2).mentorId() == 503L && top1.get(2).rank() == 3,
          "rank 3 must be 503 (MIN updated_at=1200, mentor_id 503)");

      MentorRankRow self503 = L004MentorRankQueryService.findMentorRank(dao, 503L);
      check(self503 != null && self503.rank() == 3, "findMentorRank matches topMentorRanks rank 3");
      check(L004MentorRankQueryService.findMentorRank(dao, 504L) == null,
          "BROKEN/PENDING mentor excluded from findMentorRank");
      check(L004MentorRankQueryService.findMentorRank(dao, 505L) == null,
          "banned mentor excluded from findMentorRank");
      check(L004MentorRankQueryService.findMentorRank(dao, 506L) == null,
          "deleted mentor excluded from findMentorRank");
    });
  }

  private static void verifyRouterDispatch() throws Exception {
    withTempDb("l004-router-", (db, dao) -> {
      check(L004RankRouter.supports(L004RankRouter.OP_GUILD_BOSS_RANK), "supports 0x6CDA");
      check(L004RankRouter.supports(L004RankRouter.OP_GUILD_COMP_RANK), "supports 0x73E9");
      check(L004RankRouter.supports(L004RankRouter.OP_MENTOR_RANK), "supports 0x1E48");
      check(!L004RankRouter.supports(0x0001), "rejects unknown opcode");

      Map<String, Object> overrides = new HashMap<>();
      check(L004RankRouter.dispatch(dao, 101, L004RankRouter.OP_GUILD_BOSS_RANK, overrides),
          "dispatches 0x6CDA");
      check(Integer.valueOf(0).equals(overrides.get("Result")), "0x6CDA Result=0");

      overrides.clear();
      check(L004RankRouter.dispatch(dao, 101, L004RankRouter.OP_GUILD_COMP_RANK, overrides),
          "dispatches 0x73E9");
      check(Integer.valueOf(0).equals(overrides.get("Result")), "0x73E9 Result=0");

      overrides.clear();
      check(L004RankRouter.dispatch(dao, 101, L004RankRouter.OP_MENTOR_RANK, overrides),
          "dispatches 0x1E48");
      check(Integer.valueOf(0).equals(overrides.get("Result")), "0x1E48 Result=0");

      check(!L004RankRouter.dispatch(dao, 101, 0x0001, overrides), "unknown opcode returns false");
    });
  }
}
