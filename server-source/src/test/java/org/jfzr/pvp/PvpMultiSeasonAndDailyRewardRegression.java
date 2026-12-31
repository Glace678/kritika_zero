/* 【模块职责】验证 pvp_player_rating 复合主键无损迁移、多赛季轮换软重置与每日 PVP 参战/首胜发奖幂等闭环。
 * 【上游入口与下游输出】使用隔离临时 SQLite 库调用 PvpMatchService、PvpMatchViews 与 P12WaveRouter。
 * 【线程模型与不变量】老库迁移幂等无损且维持 rating>=0 约束；历史赛季只读保留；同日不双领、同账号不刷奖、跨日自动刷新。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更赛季切换、软重置或每日 PVP 奖励规则后运行本回归与既有 8 组 PVP 回归。
 */
package org.jfzr.pvp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class PvpMultiSeasonAndDailyRewardRegression {
  private PvpMultiSeasonAndDailyRewardRegression() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private static int queryInt(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void verifySoftResetFormulaBounds() {
    check(PvpMatchService.softResetRating(2400) == 1700, "master 2400 soft reset");
    check(PvpMatchService.softResetRating(2200) == 1600, "master 2200 soft reset");
    check(PvpMatchService.softResetRating(2000) == 1500, "diamond 2000 soft reset");
    check(PvpMatchService.softResetRating(1800) == 1400, "platinum 1800 soft reset");
    check(PvpMatchService.softResetRating(1600) == 1300, "gold 1600 soft reset");
    check(PvpMatchService.softResetRating(1500) == 1250, "silver 1500 soft reset");
    check(PvpMatchService.softResetRating(1200) == 1100, "bronze 1200 soft reset");
    check(PvpMatchService.softResetRating(0) == 500, "zero rating soft reset");
    check(PvpMatchService.softResetRating(-150) == 500, "negative rating clamped before soft reset");
  }

  private static void verifyLegacySinglePkMigrationAndSeasonRotation(Path dir) throws Exception {
    Path dbFile = dir.resolve("legacy_multi_season.sqlite");
    try (Database db = new Database(dbFile.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
            + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT INTO game_character VALUES(101, 11, 0, 0), (102, 12, 0, 0), (103, 13, 0, 0)");
        st.execute("CREATE TABLE pvp_player_rating ("
            + "character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL DEFAULT '', "
            + "rating INTEGER NOT NULL DEFAULT 1500, deviation REAL NOT NULL DEFAULT 350.0, "
            + "volatility REAL NOT NULL DEFAULT 0.06, wins INTEGER NOT NULL DEFAULT 0, "
            + "losses INTEGER NOT NULL DEFAULT 0, draws INTEGER NOT NULL DEFAULT 0, "
            + "streak INTEGER NOT NULL DEFAULT 0, max_streak INTEGER NOT NULL DEFAULT 0, "
            + "season_id INTEGER NOT NULL DEFAULT 1, tier TEXT NOT NULL DEFAULT 'SILVER', "
            + "season_reward_claimed INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)");
        st.execute("CREATE TABLE pvp_season_state ("
            + "season_id INTEGER PRIMARY KEY, is_ended INTEGER NOT NULL DEFAULT 0, "
            + "ended_at INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT INTO pvp_player_rating("
            + "character_id,player_name,rating,deviation,volatility,wins,losses,draws,"
            + "streak,max_streak,season_id,tier,season_reward_claimed,updated_at) VALUES "
            + "(101,'DiamondAce',2150,80.0,0.06,20,5,1,4,7,1,'DIAMOND',0,1000),"
            + "(102,'SilverFox',1520,120.0,0.06,5,4,0,1,3,1,'SILVER',0,1000),"
            + "(103,'LegacyNeg',-80,300.0,0.06,0,12,0,0,0,1,'IRON',0,1000)");
        PvpMatchService.ensureSchema(conn);
        // Re-running ensureSchema must be idempotent
        PvpMatchService.ensureSchema(conn);
      }

      // Verify composite PK (season_id, character_id)
      int pkCols = queryInt(db,
          "SELECT COUNT(*) FROM pragma_table_info('pvp_player_rating') WHERE pk > 0");
      check(pkCols == 2, "expected 2 composite PK columns, got " + pkCols);

      P12WaveStateDao dao = new P12WaveStateDao(db);
      check(PvpMatchService.activeSeasonId(dao) == 1, "active season defaults to 1");

      var s1Ace = PvpMatchService.playerSeasonRating(dao, 101, 1);
      check(s1Ace != null && s1Ace.rating() == 2150 && s1Ace.peakRating() == 2150
          && s1Ace.wins() == 20 && s1Ace.losses() == 5 && s1Ace.draws() == 1
          && s1Ace.streak() == 4 && s1Ace.maxStreak() == 7 && "DIAMOND".equals(s1Ace.tier()),
          "migrated season 1 Ace data preserved: " + s1Ace);

      var s1Neg = PvpMatchService.playerSeasonRating(dao, 103, 1);
      check(s1Neg != null && s1Neg.rating() == 0 && s1Neg.peakRating() == 0 && s1Neg.losses() == 12,
          "migrated legacy negative rating clamped to 0: " + s1Neg);

      // Play a Season 1 match where 102 beats 101 so 101's peak_rating stays 2150 while rating drops
      long t1 = Instant.parse("2026-12-28T12:00:00Z").toEpochMilli();
      var q1 = PvpMatchService.enqueue(dao, 101, "DiamondAce", "RANKED_1V1");
      var q2 = PvpMatchService.enqueue(dao, 102, "SilverFox", "RANKED_1V1");
      check(!q1.matched() && q2.matched(), "season 1 match paired");
      PvpMatchService.settleMatch(dao, q2.roomSerial(), 102, 101, false, t1);
      var s1AceAfterLoss = PvpMatchService.playerSeasonRating(dao, 101, 1);
      check(s1AceAfterLoss.rating() < 2150 && s1AceAfterLoss.peakRating() == 2150,
          "season 1 peak_rating preserved after loss: " + s1AceAfterLoss);

      // Rotate Season 1 -> Season 2
      long rotateTime = Instant.parse("2026-12-29T00:00:00Z").toEpochMilli();
      var rot = PvpMatchService.rotateSeason(dao, rotateTime);
      check(rot.rotated() && rot.previousSeasonId() == 1 && rot.newSeasonId() == 2
          && rot.carriedOverPlayers() == 3, "rotated season 1 -> 2 with 3 players: " + rot);
      check(PvpMatchService.activeSeasonId(dao) == 2, "active season is now 2");

      // Season 1 historical data intact and season 1 reward claimable once idempotently
      var s1HistAce = PvpMatchService.playerSeasonRating(dao, 101, 1);
      check(s1HistAce != null && s1HistAce.rating() == s1AceAfterLoss.rating()
          && s1HistAce.peakRating() == 2150 && s1HistAce.wins() == 20 && s1HistAce.losses() == 6,
          "season 1 historical rating intact after rotation: " + s1HistAce);

      var reward1 = PvpMatchService.claimSeasonReward(dao, 101, 1);
      var reward1Dup = PvpMatchService.claimSeasonReward(dao, 101, 1);
      check(reward1.claimed() && reward1.goldReward() > 0L && !reward1Dup.claimed(),
          "season 1 reward claimed once idempotently: " + reward1);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == reward1.goldReward(),
          "season 1 gold credited once");

      // Season 2 soft reset ratings match formula and stay >= 0
      var s2Ace = PvpMatchService.playerSeasonRating(dao, 101, 2);
      var s2Neg = PvpMatchService.playerSeasonRating(dao, 103, 2);
      int expectedAceS2 = PvpMatchService.softResetRating(s1AceAfterLoss.rating());
      check(s2Ace != null && s2Ace.rating() == expectedAceS2 && s2Ace.peakRating() == expectedAceS2
          && s2Ace.wins() == 0 && s2Ace.losses() == 0 && s2Ace.streak() == 0
          && PvpMatchService.tierForRating(expectedAceS2).equals(s2Ace.tier()),
          "season 2 Ace soft reset verified: " + s2Ace);
      check(s2Neg != null && s2Neg.rating() == PvpMatchService.softResetRating(0)
          && s2Neg.rating() >= 0, "season 2 low-rating soft reset non-negative: " + s2Neg);

      // Season 2 match writes season_id=2 and leaves Season 1 untouched
      var s2q1 = PvpMatchService.enqueue(dao, 101, "DiamondAce", "RANKED_1V1");
      var s2q2 = PvpMatchService.enqueue(dao, 102, "SilverFox", "RANKED_1V1");
      check(!s2q1.matched() && s2q2.matched(), "season 2 match paired");
      var s2Settle = PvpMatchService.settleMatch(dao, s2q2.roomSerial(), 101, 102, false, rotateTime + 1000L);
      check(s2Settle.winnerAfter() > s2Settle.winnerBefore(), "season 2 rating updated");
      check(queryInt(db, "SELECT season_id FROM pvp_match_history WHERE match_id=?", s2Settle.matchId()) == 2,
          "season 2 match history tagged with season_id=2");
      var s1StillIntact = PvpMatchService.playerSeasonRating(dao, 101, 1);
      check(s1StillIntact.rating() == s1AceAfterLoss.rating() && s1StillIntact.wins() == 20,
          "season 2 match did not mutate season 1 record");

      // Season-scoped leaderboards & packet handler tournament registration use Season 2
      List<PvpMatchService.PvpRankRow> lb1 = PvpMatchService.leaderboard(dao, 1, 10);
      List<PvpMatchService.PvpRankRow> lb2 = PvpMatchService.leaderboard(dao, 10);
      check(lb1.size() == 3 && lb2.size() == 3, "both seasons have 3 leaderboard rows");
      check(lb1.getFirst().rating() != lb2.getFirst().rating(), "season 1 and season 2 leaderboards distinct");

      Session s101 = new Session("s2-101", null, null);
      s101.characterId(101);
      s101.account("DiamondAce");
      Map<String, Object> tournOut = new LinkedHashMap<>();
      PvpMatchService.handlePacket(dao, 101, s101, new Packet(PvpMatchService.OP_APPLY_TOURN, new byte[0]), tournOut);
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_tournament_entry WHERE season_id=2 AND character_id=101") == 1,
          "OP_APPLY_TOURN registered under active season 2");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void verifyDailyPvpRewardsIdempotencyAndRollover(Path dir) throws Exception {
    Path dbFile = dir.resolve("daily_pvp_rewards.sqlite");
    try (Database db = new Database(dbFile.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
            + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT INTO game_character VALUES"
            + "(201, 2001, 0, 0), (202, 2002, 0, 0), (203, 2001, 0, 0), (204, 2004, 0, 0)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long day1 = Instant.parse("2026-12-29T10:00:00Z").toEpochMilli();
      long day2 = Instant.parse("2026-12-30T00:05:00Z").toEpochMilli();

      // Match 1 on Day 1: 201 beats 202 -> progress recorded only, NOT pre-claimed!
      int room1 = matchPair(dao, 201, "Alpha", 202, "Beta");
      PvpMatchService.settleMatch(dao, room1, 201, 202, false, day1);
      var p201M1 = PvpMatchService.dailyPvpProgress(dao, 201, day1);
      var p202M1 = PvpMatchService.dailyPvpProgress(dao, 202, day1);
      long expectedBothGold = PvpMatchService.DAILY_PARTICIPATION_GOLD + PvpMatchService.DAILY_FIRST_WIN_GOLD;
      int expectedBothPts = PvpMatchService.DAILY_PARTICIPATION_POINTS + PvpMatchService.DAILY_FIRST_WIN_POINTS;
      check(p201M1.matchesPlayed() == 1 && p201M1.wins() == 1
          && !p201M1.participationClaimed() && !p201M1.firstWinClaimed()
          && p201M1.totalRewardGold() == 0L && p201M1.totalRewardPoints() == 0,
          "winner progress recorded without pre-claim: " + p201M1);
      check(p202M1.matchesPlayed() == 1 && p202M1.wins() == 0
          && !p202M1.participationClaimed() && !p202M1.firstWinClaimed()
          && p202M1.totalRewardGold() == 0L && p202M1.totalRewardPoints() == 0,
          "loser progress recorded without pre-claim: " + p202M1);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=201") == 0L,
          "201 wallet unchanged before explicit claim");

      // First claim for 201 credits participation + first win to game_character.gold; replay returns 0
      var claim201First = PvpMatchService.claimDailyPvpReward(dao, 201, day1);
      var claim201Dup = PvpMatchService.claimDailyPvpReward(dao, 201, day1);
      check(claim201First.claimed() && claim201First.participationClaimed() && claim201First.firstWinClaimed()
          && claim201First.grantedGold() == expectedBothGold && claim201First.grantedPoints() == expectedBothPts,
          "201 first claim granted both rewards: " + claim201First);
      check(!claim201Dup.claimed() && claim201Dup.grantedGold() == 0L
          && claim201Dup.totalRewardGold() == expectedBothGold,
          "201 second claim idempotent: " + claim201Dup);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=201") == expectedBothGold,
          "201 wallet credited exactly once");

      // 202 claims participation only after Match 1 loss
      var claim202Part = PvpMatchService.claimDailyPvpReward(dao, 202, day1);
      check(claim202Part.claimed() && claim202Part.participationClaimed() && !claim202Part.firstWinClaimed()
          && claim202Part.grantedGold() == PvpMatchService.DAILY_PARTICIPATION_GOLD
          && claim202Part.grantedPoints() == PvpMatchService.DAILY_PARTICIPATION_POINTS,
          "202 claimed participation only: " + claim202Part);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=202")
          == PvpMatchService.DAILY_PARTICIPATION_GOLD, "202 wallet credited participation gold");

      // Match 2 on Day 1: 202 beats 201 -> 202 unlocks first-win only; 201 gets no duplicate reward
      int room2 = matchPair(dao, 201, "Alpha", 202, "Beta");
      PvpMatchService.settleMatch(dao, room2, 202, 201, false, day1 + 60_000L);
      var claim201AfterM2 = PvpMatchService.claimDailyPvpReward(dao, 201, day1);
      var claim202Win = PvpMatchService.claimDailyPvpReward(dao, 202, day1);
      check(!claim201AfterM2.claimed() && claim201AfterM2.matchesPlayed() == 2
          && claim201AfterM2.grantedGold() == 0L,
          "201 no duplicate reward on match 2: " + claim201AfterM2);
      check(claim202Win.claimed() && claim202Win.participationClaimed() && claim202Win.firstWinClaimed()
          && claim202Win.grantedGold() == PvpMatchService.DAILY_FIRST_WIN_GOLD
          && claim202Win.grantedPoints() == PvpMatchService.DAILY_FIRST_WIN_POINTS
          && claim202Win.totalRewardGold() == expectedBothGold
          && claim202Win.totalRewardPoints() == expectedBothPts,
          "202 claimed first-win without duplicate participation: " + claim202Win);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=202") == expectedBothGold,
          "202 wallet total equals participation + first win");

      // Match 3 on Day 1: 202 wins again -> neither receives extra daily rewards
      int room3 = matchPair(dao, 201, "Alpha", 202, "Beta");
      PvpMatchService.settleMatch(dao, room3, 202, 201, false, day1 + 120_000L);
      var claim202M3 = PvpMatchService.claimDailyPvpReward(dao, 202, day1);
      check(!claim202M3.claimed() && claim202M3.matchesPlayed() == 3 && claim202M3.wins() == 2
          && claim202M3.grantedGold() == 0L && claim202M3.totalRewardGold() == expectedBothGold,
          "no extra reward on repeat win same day: " + claim202M3);

      // Same-account custom room (201 & 203 share account 2001) must NOT grant daily progress
      try (Connection conn = db.open()) {
        int dirtyRoom = PvpMatchStore.insertRoom(
            conn, "SelfFarm", 201, "1V1", "1V1", "Arena01", 2, 3, false, true, day1);
        PvpMatchStore.upsertRoomMember(conn, dirtyRoom, 201, "Alpha", 1, 0, true);
        PvpMatchStore.upsertRoomMember(conn, dirtyRoom, 203, "Alt", 2, 1, true);
        PvpMatchService.recordResult(conn, dirtyRoom, false, 203, 201, false, day1 + 180_000L);
      }
      var p203 = PvpMatchService.dailyPvpProgress(dao, 203, day1);
      check(p203.matchesPlayed() == 0 && p203.wins() == 0 && !p203.participationClaimed()
          && p203.totalRewardGold() == 0L, "same-account match blocked from daily progress: " + p203);

      // Next UTC calendar day refreshes daily rewards cleanly while preserving Day 1
      int roomDay2 = matchPair(dao, 201, "Alpha", 202, "Beta");
      PvpMatchService.settleMatch(dao, roomDay2, 201, 202, false, day2);
      var p201Day2Before = PvpMatchService.dailyPvpProgress(dao, 201, day2);
      check("2026-12-30".equals(p201Day2Before.dayKey()) && p201Day2Before.matchesPlayed() == 1
          && p201Day2Before.wins() == 1 && !p201Day2Before.participationClaimed()
          && !p201Day2Before.firstWinClaimed(),
          "next day progress starts unclaimed: " + p201Day2Before);
      var p201Day2Claim = PvpMatchService.claimDailyPvpReward(dao, 201, day2);
      var p201Day1Check = PvpMatchService.dailyPvpProgress(dao, 201, day1);
      check(p201Day2Claim.claimed() && p201Day2Claim.grantedGold() == expectedBothGold,
          "next day refreshes daily rewards: " + p201Day2Claim);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=201") == expectedBothGold * 2L,
          "201 wallet credited again on day 2");
      check("2026-12-29".equals(p201Day1Check.dayKey()) && p201Day1Check.matchesPlayed() == 3,
          "previous day ledger preserved: " + p201Day1Check);

      // Direct claimDailyPvpReward on an unclaimed eligible row credits wallet once and blocks replay
      try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO pvp_daily_reward_progress("
              + "day_key,character_id,matches_played,wins,participation_claimed,first_win_claimed,"
              + "reward_gold,reward_points,updated_at) VALUES(?,204,1,1,0,0,0,0,?)")) {
        ps.setString(1, PvpMatchService.dayKey(day2));
        ps.setLong(2, day2);
        ps.executeUpdate();
      }
      var claim1 = PvpMatchService.claimDailyPvpReward(dao, 204, day2);
      var claim2 = PvpMatchService.claimDailyPvpReward(dao, 204, day2);
      check(claim1.claimed() && claim1.grantedGold() == expectedBothGold
          && claim1.grantedPoints() == expectedBothPts && !claim2.claimed() && claim2.grantedGold() == 0L,
          "claimDailyPvpReward grants once and blocks replay: " + claim1 + " / " + claim2);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=204") == expectedBothGold,
          "wallet credited exactly once for 204");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static int matchPair(P12WaveStateDao dao, int p1, String n1, int p2, String n2) {
    var q1 = PvpMatchService.enqueue(dao, p1, n1, "RANKED_1V1");
    check(!q1.matched(), "first player queued");
    var q2 = PvpMatchService.enqueue(dao, p2, n2, "RANKED_1V1");
    check(q2.matched() && q2.roomSerial() > 0, "second player matched");
    return q2.roomSerial();
  }

  private static Session makeSession(String id, int charId, String name) {
    Session s = new Session(id, null, null);
    s.characterId(charId);
    s.account(name);
    return s;
  }

  private static Map<String, Object> sendOp(
      P12WaveStateDao dao, int charId, Session session, int opcode) {
    Map<String, Object> out = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, charId, session, new Packet(opcode, new byte[0]), out);
    return out;
  }

  private static String queryString(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void verifyCrossSeasonRankInviteScoreBoardAndPrelim(Path dir) throws Exception {
    Path dbFile = dir.resolve("cross_season_context.sqlite");
    try (Database db = new Database(dbFile.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
            + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT INTO game_character VALUES(301,31,0,0),(302,32,0,0),(303,33,0,0)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long t1 = Instant.parse("2026-12-28T10:00:00Z").toEpochMilli();
      // Season 1: 301 连胜 2 场建立显著高于 Season 2 的旧赛季积分与连胜
      PvpMatchService.settleMatch(dao, matchPair(dao, 301, "S1Champ", 302, "S1Runner"), 301, 302, false, t1);
      PvpMatchService.settleMatch(dao, matchPair(dao, 301, "S1Champ", 302, "S1Runner"), 301, 302, false, t1 + 60_000L);
      var s1Champ = PvpMatchService.playerSeasonRating(dao, 301, 1);
      check(s1Champ != null && s1Champ.wins() == 2 && s1Champ.streak() == 2,
          "season 1 stats seeded: " + s1Champ);

      // 轮换至 Season 2 并完成 1 场 Season 2 排位赛（301 胜 302，当季胜场=1、连胜=1）
      long t2 = Instant.parse("2026-12-29T01:00:00Z").toEpochMilli();
      var rot = PvpMatchService.rotateSeason(dao, t2);
      check(rot.rotated() && rot.newSeasonId() == 2, "rotated to season 2: " + rot);
      int s2Room = matchPair(dao, 301, "S1Champ", 302, "S1Runner");
      PvpMatchService.settleMatch(dao, s2Room, 301, 302, false, t2 + 60_000L);

      var s2Champ = PvpMatchService.playerSeasonRating(dao, 301, 2);
      var s2Runner = PvpMatchService.playerSeasonRating(dao, 302, 2);
      check(s2Champ != null && s2Runner != null && s2Champ.rating() != s1Champ.rating(),
          "season 2 ratings distinct from season 1");

      verifySeason2RankInviteAndScoreBoard(dao, s2Champ, s2Runner);
      verifySeason2TournamentPrelimProgression(db, dao, t2 + 120_000L);
    } finally {
      PvpMatchService.setOnlineSessionSupplier(List::of);
      Files.deleteIfExists(dbFile);
    }
  }

  private static void verifySeason2RankInviteAndScoreBoard(
      P12WaveStateDao dao,
      PvpMatchService.SeasonRatingSnapshot s2Champ,
      PvpMatchService.SeasonRatingSnapshot s2Runner) {
    Session s301 = makeSession("cs-301", 301, "S1Champ");
    Session s302 = makeSession("cs-302", 302, "S1Runner");
    Session s303 = makeSession("cs-303", 303, "S1Guest");

    // OP_RANK_LIST 与当季 summary / playerSeasonRating 100% 一致
    var summary301 = PvpMatchViews.summary(dao, 301);
    var rankSnap = PvpMatchViews.rankListSnapshot(dao, 301);
    Map<String, Object> rankOut = sendOp(dao, 301, s301, PvpMatchService.OP_RANK_LIST);
    check(Integer.valueOf(0).equals(rankOut.get("Result")), "OP_RANK_LIST succeeded");
    check(Long.valueOf(s2Champ.rating()).equals(rankOut.get("BattlePoint")),
        "OP_RANK_LIST BattlePoint matches Season 2: " + rankOut.get("BattlePoint"));
    check(summary301.rating() == s2Champ.rating() && rankSnap.rating() == s2Champ.rating()
        && rankSnap.grade() == summary301.grade()
        && !rankSnap.myRanks().isEmpty() && rankSnap.myRanks().getFirst().wins() == 1
        && !rankSnap.recordInfos().isEmpty() && rankSnap.recordInfos().getFirst().maxStreak() == 1,
        "rankListSnapshot matches Season 2 without Season 1 bleed: " + rankSnap);

    // OP_INVITE_PLAYER_LIST 返回 Season 2 候选评分
    PvpMatchService.setOnlineSessionSupplier(() -> List.of(s301, s302, s303));
    Map<String, Object> inviteOut = sendOp(dao, 303, s303, PvpMatchService.OP_INVITE_PLAYER_LIST);
    check(Integer.valueOf(0).equals(inviteOut.get("Result"))
        && Long.valueOf(2L).equals(inviteOut.get("TotalCount")),
        "OP_INVITE_PLAYER_LIST returned 2 candidates: " + inviteOut);
    var candidates = PvpMatchViews.listInvitablePlayers(dao, 303, List.of(s301, s302, s303));
    for (var c : candidates) {
      int expected = c.characterId() == 301 ? s2Champ.rating() : s2Runner.rating();
      check(c.rating() == expected, "invite candidate uses Season 2 rating: " + c);
    }

    // OP_SCORE_BOARD 与 OP_MVP 严格使用 Season 2 胜场与连胜（1/1 而非 Season 1 的 2/2）
    Map<String, Object> sbOut = sendOp(dao, 301, s301, PvpMatchService.OP_SCORE_BOARD);
    check(Integer.valueOf(0).equals(sbOut.get("Result")) && sbOut.get("Players") != null,
        "OP_SCORE_BOARD succeeded: " + sbOut);
    Map<String, Object> mvpOut = sendOp(dao, 301, s301, PvpMatchService.OP_MVP);
    check(Integer.valueOf(0).equals(mvpOut.get("Result"))
        && Integer.valueOf(1).equals(mvpOut.get("WinningStreak"))
        && Long.valueOf(1L).equals(mvpOut.get("WinCount")),
        "OP_MVP returns Season 2 streak=1 wins=1 (no Season 1 bleed): " + mvpOut);
  }

  private static void verifySeason2TournamentPrelimProgression(
      Database db, P12WaveStateDao dao, long nowMs) throws Exception {
    Session s301 = makeSession("t2-301", 301, "S1Champ");
    Session s302 = makeSession("t2-302", 302, "S1Runner");
    check(Integer.valueOf(0).equals(sendOp(dao, 301, s301, PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "301 apply Season 2 tournament");
    check(Integer.valueOf(0).equals(sendOp(dao, 302, s302, PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "302 apply Season 2 tournament");

    // 预赛第 1 场结算后：301 回到 REGISTERED 且 prelim_wins=1, room_serial=0
    sendOp(dao, 301, s301, PvpMatchService.OP_JOIN_PRELIM);
    Map<String, Object> p1 = sendOp(dao, 302, s302, PvpMatchService.OP_JOIN_PRELIM);
    int prelimRoom1 = ((Number) p1.get("RoomSerial")).intValue();
    check(prelimRoom1 > 0, "Season 2 prelim match 1 paired");
    PvpMatchService.settleMatch(dao, prelimRoom1, 301, 302, false, nowMs);
    check("REGISTERED".equals(queryString(db,
        "SELECT state FROM pvp_tournament_entry WHERE season_id=2 AND character_id=301")),
        "Season 2 prelim winner returned to REGISTERED");
    check(queryInt(db, "SELECT prelim_wins FROM pvp_tournament_entry WHERE season_id=2 AND character_id=301") == 1
        && queryInt(db, "SELECT room_serial FROM pvp_tournament_entry WHERE season_id=2 AND character_id=301") == 0,
        "Season 2 prelim winner wins=1 and room_serial=0");
    check("REGISTERED".equals(queryString(db,
        "SELECT state FROM pvp_tournament_entry WHERE season_id=2 AND character_id=302"))
        && queryInt(db, "SELECT room_serial FROM pvp_tournament_entry WHERE season_id=2 AND character_id=302") == 0,
        "Season 2 prelim loser returned to REGISTERED with room_serial=0");

    // 预赛第 2 场继续匹配并结算：301 晋级 QUALIFIED_FINALS 且 room_serial=0
    sendOp(dao, 301, s301, PvpMatchService.OP_JOIN_PRELIM);
    Map<String, Object> p2 = sendOp(dao, 302, s302, PvpMatchService.OP_JOIN_PRELIM);
    int prelimRoom2 = ((Number) p2.get("RoomSerial")).intValue();
    check(prelimRoom2 > 0 && prelimRoom2 != prelimRoom1, "Season 2 prelim match 2 paired");
    PvpMatchService.settleMatch(dao, prelimRoom2, 301, 302, false, nowMs + 60_000L);
    check("QUALIFIED_FINALS".equals(queryString(db,
        "SELECT state FROM pvp_tournament_entry WHERE season_id=2 AND character_id=301"))
        && queryInt(db, "SELECT prelim_wins FROM pvp_tournament_entry WHERE season_id=2 AND character_id=301") == 2
        && queryInt(db, "SELECT room_serial FROM pvp_tournament_entry WHERE season_id=2 AND character_id=301") == 0,
        "Season 2 prelim winner promoted to QUALIFIED_FINALS with wins=2 and room_serial=0");
  }

  private static void verifyWalletOverflowRollbackAndRetry(Path dir) throws Exception {
    Path dbFile = dir.resolve("wallet_overflow_rollback.sqlite");
    try (Database db = new Database(dbFile.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
            + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT INTO game_character VALUES(401, 4001, 2147483500, 0), (402, 4002, 0, 0)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long day = Instant.parse("2026-12-30T10:00:00Z").toEpochMilli();
      int room = matchPair(dao, 401, "CapHero", 402, "CapFoe");
      PvpMatchService.settleMatch(dao, room, 401, 402, false, day);
      check(PvpMatchService.closeSeason(dao, PvpMatchService.DEFAULT_SEASON_ID),
          "close season 1 for overflow test");

      // Daily reward claim overflows gold -> rolls back flags and keeps wallet unchanged
      var dailyOverflow = PvpMatchService.claimDailyPvpReward(dao, 401, day);
      check(!dailyOverflow.claimed() && dailyOverflow.grantedGold() == 0L,
          "daily reward rejected on wallet overflow: " + dailyOverflow);
      check(queryInt(db, "SELECT participation_claimed FROM pvp_daily_reward_progress "
          + "WHERE day_key=? AND character_id=401", PvpMatchService.dayKey(day)) == 0,
          "participation_claimed rolled back to 0");
      check(queryInt(db, "SELECT first_win_claimed FROM pvp_daily_reward_progress "
          + "WHERE day_key=? AND character_id=401", PvpMatchService.dayKey(day)) == 0,
          "first_win_claimed rolled back to 0");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=401") == 2147483500L,
          "gold unchanged after daily overflow rollback");

      // Season reward claim overflows gold -> rolls back season_reward_claimed and keeps wallet unchanged
      var seasonOverflow = PvpMatchService.claimSeasonReward(dao, 401, PvpMatchService.DEFAULT_SEASON_ID);
      check(!seasonOverflow.claimed() && seasonOverflow.goldReward() == 0L && seasonOverflow.diaReward() == 0L,
          "season reward rejected on wallet overflow: " + seasonOverflow);
      check(queryInt(db, "SELECT season_reward_claimed FROM pvp_player_rating "
          + "WHERE season_id=1 AND character_id=401") == 0,
          "season_reward_claimed rolled back to 0");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=401") == 2147483500L
          && queryLong(db, "SELECT dia FROM game_character WHERE id=401") == 0L,
          "wallet unchanged after season overflow rollback");

      // Reduce gold to 1000 -> both claims now succeed once and block replay
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE game_character SET gold=1000 WHERE id=401");
      }
      long expectedDailyGold = PvpMatchService.DAILY_PARTICIPATION_GOLD + PvpMatchService.DAILY_FIRST_WIN_GOLD;
      var dailyOk = PvpMatchService.claimDailyPvpReward(dao, 401, day);
      var dailyDup = PvpMatchService.claimDailyPvpReward(dao, 401, day);
      check(dailyOk.claimed() && dailyOk.grantedGold() == expectedDailyGold && !dailyDup.claimed(),
          "daily reward succeeds after freeing wallet space: " + dailyOk);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=401") == 1000L + expectedDailyGold,
          "daily gold credited accurately after retry");

      var seasonOk = PvpMatchService.claimSeasonReward(dao, 401, PvpMatchService.DEFAULT_SEASON_ID);
      var seasonDup = PvpMatchService.claimSeasonReward(dao, 401, PvpMatchService.DEFAULT_SEASON_ID);
      check(seasonOk.claimed() && seasonOk.goldReward() > 0L && seasonOk.diaReward() > 0L && !seasonDup.claimed(),
          "season reward succeeds after freeing wallet space: " + seasonOk);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=401")
          == 1000L + expectedDailyGold + seasonOk.goldReward(),
          "season gold credited accurately after retry");
      check(queryLong(db, "SELECT dia FROM game_character WHERE id=401") == seasonOk.diaReward(),
          "season dia credited accurately after retry");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("pvp-multi-season-daily-");
    try {
      verifySoftResetFormulaBounds();
      verifyLegacySinglePkMigrationAndSeasonRotation(dir);
      verifyDailyPvpRewardsIdempotencyAndRollover(dir);
      verifyCrossSeasonRankInviteScoreBoardAndPrelim(dir);
      verifyWalletOverflowRollbackAndRetry(dir);
      System.out.println("PASS: PvpMultiSeasonAndDailyRewardRegression (migration, rotation, soft-reset, daily rewards, cross-season context, overflow rollback)");
    } finally {
      Files.deleteIfExists(dir);
    }
  }
}
