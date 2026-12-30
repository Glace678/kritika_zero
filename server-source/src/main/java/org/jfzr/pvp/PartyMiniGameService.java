// 【模块职责】基于 SQLite 管理组队小游戏回合、棋盘位置、计时、真实计分与排名奖励。
// 【上游入口与下游输出】P12SocialService 按 7 个 PartyMiniGameSystem opcode 委派至此。
// 【线程模型与不变量】所有修改走 runAtomic；彻底移除固定加分假桩，结算奖励严格幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更棋盘或奖励规则后运行 PhaseEPvpRaidRegression。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class PartyMiniGameService {
  public static final int BOARD_TILES = 24;
  public static final int DEFAULT_TIME_LIMIT_SEC = 180;
  public static final int MIN_PLAYERS = 2;
  public static final int MAX_PLAYERS = 4;
  public static final long MINIGAME_REWARD_COOLDOWN_MS = 60_000L;
  public static final int DAILY_REWARD_MATCH_LIMIT = 10;
  public static final long MIN_REWARD_DURATION_MS = 10_000L;
  private static final long DAY_MS = 86_400_000L;
  public static final int OP_START = 0x029F;
  public static final int OP_ACTION = 0x63BE;
  public static final int OP_GOAL_EVENT_STAGE = 0x7391;
  public static final int OP_AUTO_MATCHING = 0x808B;
  public static final int OP_READY = 0x8268;
  public static final int OP_SELECT_MODE = 0x8627;
  public static final int OP_END_EVENT_STAGE = 0xB86D;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_START, OP_ACTION, OP_GOAL_EVENT_STAGE, OP_AUTO_MATCHING,
      OP_READY, OP_SELECT_MODE, OP_END_EVENT_STAGE);

  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS minigame_match (match_id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "party_id TEXT NOT NULL,mode_type INTEGER NOT NULL,board_index INTEGER NOT NULL,"
        + "state TEXT NOT NULL,host_id INTEGER NOT NULL DEFAULT 0,"
        + "current_turn INTEGER NOT NULL DEFAULT 0,"
        + "max_rounds INTEGER NOT NULL DEFAULT 10,active_actor_id INTEGER NOT NULL DEFAULT 0,"
        + "started_at INTEGER NOT NULL DEFAULT 0,time_limit_sec INTEGER NOT NULL DEFAULT 180,"
        + "ended_at INTEGER NOT NULL DEFAULT 0,reward_granted INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS minigame_player (match_id INTEGER NOT NULL,"
        + "character_id INTEGER NOT NULL,player_name TEXT NOT NULL,"
        + "is_ready INTEGER NOT NULL DEFAULT 0,board_position INTEGER NOT NULL DEFAULT 0,"
        + "score INTEGER NOT NULL DEFAULT 0,laps_completed INTEGER NOT NULL DEFAULT 0,"
        + "lap_time_ms INTEGER NOT NULL DEFAULT 0,"
        + "time_over_count INTEGER NOT NULL DEFAULT 0,rank_order INTEGER NOT NULL DEFAULT 0,"
        + "reward_gold INTEGER NOT NULL DEFAULT 0,reward_claimed INTEGER NOT NULL DEFAULT 0,"
        + "updated_at INTEGER NOT NULL,PRIMARY KEY (match_id,character_id))",
    "CREATE TABLE IF NOT EXISTS minigame_round_log (log_id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "match_id INTEGER NOT NULL,round_number INTEGER NOT NULL,character_id INTEGER NOT NULL,"
        + "dice_roll INTEGER NOT NULL,prev_position INTEGER NOT NULL,new_position INTEGER NOT NULL,"
        + "delta_score INTEGER NOT NULL,created_at INTEGER NOT NULL)"
  };

  private PartyMiniGameService() {}

  public record ActionResult(
      long matchId, int turnNumber, int diceRoll, int prevPos, int newPos,
      int deltaScore, int totalScore, int timeOverCount, int nextActorId) {}

  public record PlayerFinalRow(
      int rank, int characterId, String playerName, int score, long lapTimeMs, long rewardGold) {}

  public record EndStageResult(long matchId, boolean newlySettled, List<PlayerFinalRow> rankings) {}

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        stmt.execute(ddl);
      }
    }
    ensureColumn(conn, "minigame_match", "host_id", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(conn, "minigame_player", "laps_completed", "INTEGER NOT NULL DEFAULT 0");
  }

  private static void ensureColumn(
      Connection conn, String table, String column, String definition) throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return;
        }
      }
    }
    try (Statement alter = conn.createStatement()) {
      alter.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
    }
  }

  public static long autoMatch(
      P12WaveStateDao dao, int characterId, String playerName, int modeType) {
    if (dao == null || characterId <= 0) {
      return 0L;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long activeMatch = findActiveMatchIdInConn(conn, characterId);
      if (activeMatch > 0L) {
        return activeMatch;
      }
      long accountId = PvpMatchStore.resolveAccountId(conn, characterId);
      if (accountId > 0L && hasSameAccountActiveMatch(conn, characterId, accountId)) {
        return 0L;
      }
      long matchId = findOpenLobby(conn, modeType, accountId);
      if (matchId <= 0L) {
        matchId = createLobby(conn, characterId, modeType);
      }
      upsertPlayer(conn, matchId, characterId, playerName, System.currentTimeMillis());
      return matchId;
    });
  }

  private static boolean hasSameAccountActiveMatch(
      Connection conn, int characterId, long accountId) throws SQLException {
    String sql = "SELECT 1 FROM minigame_match m "
        + "JOIN minigame_player p ON p.match_id=m.match_id "
        + "JOIN game_character gc ON gc.id=p.character_id "
        + "WHERE m.state<>'ENDED' AND p.character_id<>? AND gc.account_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long findOpenLobby(Connection conn, int modeType, long accountId)
      throws SQLException {
    String sql = accountId > 0L
        ? "SELECT m.match_id FROM minigame_match m WHERE m.state='LOBBY' AND m.mode_type=? "
            + "AND (SELECT COUNT(*) FROM minigame_player p WHERE p.match_id=m.match_id) < ? "
            + "AND NOT EXISTS (SELECT 1 FROM minigame_player p "
            + "JOIN game_character gc ON gc.id=p.character_id "
            + "WHERE p.match_id=m.match_id AND gc.account_id=?) "
            + "ORDER BY m.match_id ASC LIMIT 1"
        : "SELECT m.match_id FROM minigame_match m WHERE m.state='LOBBY' AND m.mode_type=? "
            + "AND (SELECT COUNT(*) FROM minigame_player p WHERE p.match_id=m.match_id) < ? "
            + "ORDER BY m.match_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, modeType);
      ps.setInt(2, MAX_PLAYERS);
      if (accountId > 0L) {
        ps.setLong(3, accountId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long createLobby(Connection conn, int hostId, int modeType) throws SQLException {
    String sql = "INSERT INTO minigame_match(party_id,mode_type,board_index,state,host_id,time_limit_sec) "
        + "VALUES(?,?,1,'LOBBY',?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, "mg-" + hostId);
      ps.setInt(2, modeType);
      ps.setInt(3, hostId);
      ps.setInt(4, DEFAULT_TIME_LIMIT_SEC);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  public static boolean selectMode(P12WaveStateDao dao, long matchId, int actorId, int modeType) {
    if (dao == null || matchId <= 0L || actorId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE minigame_match SET mode_type=? WHERE match_id=? AND state='LOBBY' AND host_id=?")) {
        ps.setInt(1, modeType);
        ps.setLong(2, matchId);
        ps.setInt(3, actorId);
        return ps.executeUpdate() == 1;
      }
    });
  }

  public static boolean setReady(P12WaveStateDao dao, long matchId, int characterId, boolean ready) {
    if (dao == null || matchId <= 0L || characterId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE minigame_player SET is_ready=?, updated_at=? WHERE match_id=? AND character_id=? "
              + "AND EXISTS (SELECT 1 FROM minigame_match WHERE match_id=? AND state='LOBBY')")) {
        ps.setInt(1, ready ? 1 : 0);
        ps.setLong(2, System.currentTimeMillis());
        ps.setLong(3, matchId);
        ps.setInt(4, characterId);
        ps.setLong(5, matchId);
        return ps.executeUpdate() == 1;
      }
    });
  }

  public static boolean startMatch(P12WaveStateDao dao, long matchId, int actorId, long nowMillis) {
    if (dao == null || matchId <= 0L || actorId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> startMatchAtomic(conn, matchId, actorId, nowMillis));
  }

  private static boolean startMatchAtomic(
      Connection conn, long matchId, int actorId, long nowMillis) throws SQLException {
    ensureSchema(conn);
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state, host_id FROM minigame_match WHERE match_id=?")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || !"LOBBY".equals(rs.getString(1)) || rs.getInt(2) != actorId) {
          return false;
        }
      }
    }
    int firstActorId = 0;
    int playerCount = 0;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT character_id, is_ready FROM minigame_player WHERE match_id=? ORDER BY character_id ASC")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if (rs.getInt(2) == 0) {
            return false;
          }
          if (firstActorId == 0) {
            firstActorId = rs.getInt(1);
          }
          playerCount++;
        }
      }
    }
    if (playerCount < MIN_PLAYERS) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE minigame_match SET state='PLAYING', active_actor_id=?, started_at=?, current_turn=0 "
            + "WHERE match_id=? AND state='LOBBY'")) {
      ps.setInt(1, firstActorId);
      ps.setLong(2, nowMillis);
      ps.setLong(3, matchId);
      return ps.executeUpdate() == 1;
    }
  }

  public static ActionResult performAction(
      P12WaveStateDao dao, long matchId, int characterId, int requestedRoll, long nowMillis) {
    if (dao == null || matchId <= 0L || characterId <= 0) {
      throw new BusinessRejectionException("Invalid minigame action");
    }
    int dice = requestedRoll >= 1 && requestedRoll <= 6
        ? requestedRoll
        : 1 + (int) (Math.abs((nowMillis ^ (characterId * 31L)) % 6L));
    return dao.runAtomic(true, conn -> actionAtomic(conn, matchId, characterId, dice, nowMillis));
  }

  private record PlayerActionState(int prevPos, int prevScore, int timeOvers) {}

  private static ActionResult actionAtomic(
      Connection conn, long matchId, int characterId, int dice, long nowMillis) throws SQLException {
    ensureSchema(conn);
    long startedAt = 0L;
    int limitSec = DEFAULT_TIME_LIMIT_SEC;
    int turn = 0;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state, current_turn, max_rounds, active_actor_id, started_at, time_limit_sec "
            + "FROM minigame_match WHERE match_id=?")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || !"PLAYING".equals(rs.getString(1))) {
          throw new BusinessRejectionException("MiniGame match not PLAYING: " + matchId);
        }
        int currentTurn = rs.getInt(2);
        int maxRounds = rs.getInt(3);
        if (rs.getInt(4) != characterId) {
          throw new BusinessRejectionException("Not active minigame actor: " + characterId);
        }
        if (currentTurn >= maxRounds) {
          throw new BusinessRejectionException("MiniGame max rounds reached: " + matchId);
        }
        turn = currentTurn + 1;
        startedAt = rs.getLong(5);
        limitSec = rs.getInt(6);
      }
    }
    boolean timedOut = startedAt > 0L && (nowMillis - startedAt) > limitSec * 1000L;
    PlayerActionState player = loadPlayerActionState(conn, matchId, characterId, timedOut);
    int rawNext = player.prevPos() + dice;
    boolean passedLap = rawNext >= BOARD_TILES;
    int newPos = rawNext % BOARD_TILES;
    int deltaScore = timedOut ? 0 : computeTileScore(dice, passedLap, newPos);
    int totalScore = player.prevScore() + deltaScore;
    int nextActorId = findNextActorId(conn, matchId, characterId);
    recordActionRows(conn, matchId, turn, characterId, nextActorId, dice,
        player.prevPos(), newPos, passedLap, deltaScore, totalScore, player.timeOvers(), nowMillis);
    return new ActionResult(
        matchId, turn, dice, player.prevPos(), newPos, deltaScore, totalScore,
        player.timeOvers(), nextActorId);
  }

  private static PlayerActionState loadPlayerActionState(
      Connection conn, long matchId, int characterId, boolean timedOut) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT board_position, score, time_over_count FROM minigame_player WHERE match_id=? AND character_id=?")) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Player not in minigame: " + characterId);
        }
        int timeOvers = rs.getInt(3) + (timedOut ? 1 : 0);
        return new PlayerActionState(rs.getInt(1), rs.getInt(2), timeOvers);
      }
    }
  }

  private static int findNextActorId(Connection conn, long matchId, int currentActorId)
      throws SQLException {
    List<Integer> players = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT character_id FROM minigame_player WHERE match_id=? ORDER BY character_id ASC")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          players.add(rs.getInt(1));
        }
      }
    }
    int idx = players.indexOf(currentActorId);
    return players.get((idx + 1) % players.size());
  }

  private static int computeTileScore(int dice, boolean passedLap, int tile) {
    int tileBonus = 5;
    if (tile % 6 == 0) {
      tileBonus = 45;
    } else if (tile % 3 == 0) {
      tileBonus = 20;
    }
    int lapBonus = passedLap ? 120 : 0;
    return dice * 10 + tileBonus + lapBonus;
  }

  public static long goalEventStage(
      P12WaveStateDao dao, long matchId, int characterId, long nowMillis) {
    if (dao == null || matchId <= 0L || characterId <= 0) {
      throw new BusinessRejectionException("Invalid minigame goal report");
    }
    return dao.runAtomic(true, conn -> goalEventStageAtomic(conn, matchId, characterId, nowMillis));
  }

  private static long goalEventStageAtomic(
      Connection conn, long matchId, int characterId, long nowMillis) throws SQLException {
    ensureSchema(conn);
    long startedAt = 0L;
    int limitSec = DEFAULT_TIME_LIMIT_SEC;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT started_at, time_limit_sec FROM minigame_match WHERE match_id=? AND state='PLAYING'")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("MiniGame match not PLAYING: " + matchId);
        }
        startedAt = rs.getLong(1);
        limitSec = rs.getInt(2);
      }
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT laps_completed, lap_time_ms FROM minigame_player WHERE match_id=? AND character_id=?")) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Player not in minigame: " + characterId);
        }
        if (rs.getInt(1) < 1) {
          throw new BusinessRejectionException("Player has not completed a lap: " + characterId);
        }
        if (rs.getLong(2) != 0L) {
          throw new BusinessRejectionException("Player goal already recorded: " + characterId);
        }
      }
    }
    long lapMs = Math.max(1L, nowMillis - startedAt);
    long limitMs = Math.max(1000L, limitSec * 1000L);
    int speedBonus = lapMs < limitMs ? (int) ((limitMs - lapMs) / 1000L) : 0;
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_player SET lap_time_ms=?, score=score+?, updated_at=? "
            + "WHERE match_id=? AND character_id=? AND lap_time_ms=0")) {
      up.setLong(1, lapMs);
      up.setInt(2, speedBonus);
      up.setLong(3, nowMillis);
      up.setLong(4, matchId);
      up.setInt(5, characterId);
      if (up.executeUpdate() != 1) {
        throw new BusinessRejectionException("Player goal already recorded: " + characterId);
      }
    }
    return lapMs;
  }

  public static EndStageResult endEventStage(P12WaveStateDao dao, long matchId, long nowMillis) {
    return endEventStage(dao, matchId, 0, nowMillis);
  }

  public static EndStageResult endEventStage(
      P12WaveStateDao dao, long matchId, int actorId, long nowMillis) {
    if (dao == null || matchId <= 0L || actorId < 0) {
      throw new BusinessRejectionException("Invalid minigame end request");
    }
    return dao.runAtomic(true, conn -> endStageAtomic(conn, matchId, actorId, nowMillis));
  }

  private static EndStageResult endActiveEventStage(
      P12WaveStateDao dao, int actorId, long nowMillis) {
    if (dao == null || actorId <= 0) {
      throw new BusinessRejectionException("Invalid minigame end request");
    }
    EndStageResult result = dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long matchId = findActiveMatchIdInConn(conn, actorId);
      if (matchId <= 0L) {
        return null;
      }
      return endStageAtomic(conn, matchId, actorId, nowMillis);
    });
    if (result == null) {
      throw new BusinessRejectionException("No active minigame match: " + actorId);
    }
    return result;
  }

  private record MatchEndSnapshot(
      String state, int rewardGranted, int currentTurn, int maxRounds,
      long startedAt, int limitSec, int hostId) {}

  private static MatchEndSnapshot loadMatchEndSnapshot(Connection conn, long matchId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state, reward_granted, current_turn, max_rounds, started_at, time_limit_sec, host_id "
            + "FROM minigame_match WHERE match_id=?")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("MiniGame match not found: " + matchId);
        }
        return new MatchEndSnapshot(
            rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
            rs.getLong(5), rs.getInt(6), rs.getInt(7));
      }
    }
  }

  private static boolean isPlayerInMatch(Connection conn, long matchId, int characterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM minigame_player WHERE match_id=? AND character_id=?")) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static EndStageResult endStageAtomic(
      Connection conn, long matchId, int actorId, long nowMillis) throws SQLException {
    ensureSchema(conn);
    MatchEndSnapshot snap = loadMatchEndSnapshot(conn, matchId);
    if (actorId > 0 && !isPlayerInMatch(conn, matchId, actorId)) {
      throw new BusinessRejectionException("Player not in minigame: " + actorId);
    }
    if (snap.rewardGranted() != 0) {
      return new EndStageResult(matchId, false, loadRankedPlayers(conn, matchId, false));
    }
    if (!"PLAYING".equals(snap.state())) {
      throw new BusinessRejectionException("MiniGame match not PLAYING: " + matchId);
    }
    List<PlayerFinalRow> ordered = loadRankedPlayers(conn, matchId, true);
    if (ordered.size() < MIN_PLAYERS) {
      throw new BusinessRejectionException("MiniGame has insufficient players: " + matchId);
    }
    boolean timedOut = snap.startedAt() > 0L
        && (nowMillis - snap.startedAt()) >= snap.limitSec() * 1000L;
    boolean anyGoal = ordered.stream().anyMatch(row -> row.lapTimeMs() > 0L);
    boolean allGoals = ordered.stream().allMatch(row -> row.lapTimeMs() > 0L);
    boolean hostOrInternalGoalEnd = anyGoal && (actorId == 0 || actorId == snap.hostId());
    if (snap.currentTurn() < snap.maxRounds()
        && !timedOut && !allGoals && !hostOrInternalGoalEnd) {
      throw new BusinessRejectionException("MiniGame completion condition not met: " + matchId);
    }
    if (snap.currentTurn() <= 0 && timedOut) {
      List<PlayerFinalRow> zeroRows = ordered.stream()
          .map(r -> new PlayerFinalRow(
              r.rank(), r.characterId(), r.playerName(), r.score(), r.lapTimeMs(), 0L))
          .toList();
      updatePlayerSettlementRows(conn, matchId, zeroRows, nowMillis, false);
      closeMatchWithoutReward(conn, matchId, nowMillis);
      return new EndStageResult(matchId, true, zeroRows);
    }
    List<PlayerFinalRow> settledRows = applyRewardCaps(conn, ordered, snap.startedAt(), nowMillis);
    settleMatchRows(conn, matchId, settledRows, nowMillis);
    return new EndStageResult(matchId, true, settledRows);
  }

  private static List<PlayerFinalRow> applyRewardCaps(
      Connection conn, List<PlayerFinalRow> ordered, long startedAt, long nowMillis)
      throws SQLException {
    long[] accountIds = new long[ordered.size()];
    Set<Long> seenAccounts = new HashSet<>();
    boolean hasSameAccountPlayers = false;
    for (int i = 0; i < ordered.size(); i++) {
      long accountId = PvpMatchStore.resolveAccountId(conn, ordered.get(i).characterId());
      accountIds[i] = accountId;
      if (accountId > 0L && !seenAccounts.add(accountId)) {
        hasSameAccountPlayers = true;
      }
    }
    long matchDurationMs = startedAt > 0L ? nowMillis - startedAt : MIN_REWARD_DURATION_MS;
    List<PlayerFinalRow> capped = new ArrayList<>(ordered.size());
    for (int i = 0; i < ordered.size(); i++) {
      PlayerFinalRow row = ordered.get(i);
      long gold = hasSameAccountPlayers
          ? 0L
          : cappedRewardGold(conn, row.characterId(), accountIds[i],
              row.rewardGold(), matchDurationMs, nowMillis);
      capped.add(new PlayerFinalRow(
          row.rank(), row.characterId(), row.playerName(), row.score(), row.lapTimeMs(), gold));
    }
    return capped;
  }

  private static long cappedRewardGold(
      Connection conn, int characterId, long accountId, long baseGold,
      long matchDurationMs, long nowMillis) throws SQLException {
    if (baseGold <= 0L || matchDurationMs < MIN_REWARD_DURATION_MS) {
      return 0L;
    }
    long lastEndedAt = queryLastRewardedMatchEndedAt(conn, characterId, accountId);
    if (lastEndedAt > 0L && nowMillis - lastEndedAt < MINIGAME_REWARD_COOLDOWN_MS) {
      return 0L;
    }
    long dayStart = nowMillis - Math.floorMod(nowMillis, DAY_MS);
    if (queryDailyRewardedMatchCount(conn, characterId, accountId, dayStart)
        >= DAILY_REWARD_MATCH_LIMIT) {
      return 0L;
    }
    return baseGold;
  }

  private static long queryLastRewardedMatchEndedAt(
      Connection conn, int characterId, long accountId) throws SQLException {
    String sql = accountId > 0L
        ? "SELECT COALESCE(MAX(m.ended_at), 0) FROM minigame_player p "
            + "JOIN minigame_match m ON m.match_id=p.match_id "
            + "JOIN game_character gc ON gc.id=p.character_id "
            + "WHERE m.state='ENDED' AND p.reward_gold>0 AND gc.account_id=?"
        : "SELECT COALESCE(MAX(m.ended_at), 0) FROM minigame_player p "
            + "JOIN minigame_match m ON m.match_id=p.match_id "
            + "WHERE m.state='ENDED' AND p.reward_gold>0 AND p.character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (accountId > 0L) {
        ps.setLong(1, accountId);
      } else {
        ps.setInt(1, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int queryDailyRewardedMatchCount(
      Connection conn, int characterId, long accountId, long dayStart) throws SQLException {
    String sql = accountId > 0L
        ? "SELECT COUNT(*) FROM minigame_player p "
            + "JOIN minigame_match m ON m.match_id=p.match_id "
            + "JOIN game_character gc ON gc.id=p.character_id "
            + "WHERE m.state='ENDED' AND p.reward_gold>0 AND m.ended_at>=? AND gc.account_id=?"
        : "SELECT COUNT(*) FROM minigame_player p "
            + "JOIN minigame_match m ON m.match_id=p.match_id "
            + "WHERE m.state='ENDED' AND p.reward_gold>0 AND m.ended_at>=? AND p.character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, dayStart);
      if (accountId > 0L) {
        ps.setLong(2, accountId);
      } else {
        ps.setInt(2, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void settleMatchRows(
      Connection conn, long matchId, List<PlayerFinalRow> ordered, long nowMillis)
      throws SQLException {
    updatePlayerSettlementRows(conn, matchId, ordered, nowMillis, true);
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_match SET state='ENDED', reward_granted=1, ended_at=? WHERE match_id=?")) {
      up.setLong(1, nowMillis);
      up.setLong(2, matchId);
      up.executeUpdate();
    }
  }

  private static void updatePlayerSettlementRows(
      Connection conn, long matchId, List<PlayerFinalRow> ordered, long nowMillis,
      boolean creditWallets) throws SQLException {
    for (PlayerFinalRow row : ordered) {
      try (PreparedStatement up = conn.prepareStatement(
          "UPDATE minigame_player SET rank_order=?, reward_gold=?, reward_claimed=1, updated_at=? "
              + "WHERE match_id=? AND character_id=?")) {
        up.setInt(1, row.rank());
        up.setLong(2, row.rewardGold());
        up.setLong(3, nowMillis);
        up.setLong(4, matchId);
        up.setInt(5, row.characterId());
        up.executeUpdate();
      }
      if (creditWallets && row.rewardGold() > 0L) {
        PvpMatchStore.creditWalletIfPresent(conn, row.characterId(), row.rewardGold(), 0L);
      }
    }
  }

  private static List<PlayerFinalRow> loadRankedPlayers(
      Connection conn, long matchId, boolean computeRewards) throws SQLException {
    String sql = "SELECT p.character_id, p.player_name, p.score, p.lap_time_ms, p.reward_gold, "
        + "(SELECT COUNT(*) FROM minigame_round_log r "
        + "WHERE r.match_id=p.match_id AND r.character_id=p.character_id) AS action_count "
        + "FROM minigame_player p WHERE p.match_id=? "
        + "ORDER BY p.score DESC, CASE WHEN p.lap_time_ms>0 THEN p.lap_time_ms ELSE 999999999 END ASC, "
        + "p.character_id ASC";
    List<PlayerFinalRow> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          int score = rs.getInt(3);
          int actionCount = rs.getInt(6);
          long reward = rs.getLong(5);
          if (computeRewards) {
            reward = (actionCount == 0 && score == 0) ? 0L : rewardForRank(rank, score);
          }
          out.add(new PlayerFinalRow(rank++, rs.getInt(1), rs.getString(2), score, rs.getLong(4), reward));
        }
      }
    }
    return out;
  }

  private static long rewardForRank(int rank, int score) {
    long base = 100L;
    if (rank == 1) {
      base = 500L;
    } else if (rank == 2) {
      base = 300L;
    } else if (rank == 3) {
      base = 200L;
    }
    return base + Math.max(0L, score);
  }

  public static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return;
    }
    int op = packet.opcode();
    long now = System.currentTimeMillis();
    String name = session != null && session.account() != null ? session.account() : "";
    int serial = session != null ? session.playerSerial() : characterId;
    overrides.put("ActorSerial", serial);
    try {
      dispatchPacket(dao, characterId, name, serial, op, now, overrides);
      overrides.put("Result", 0);
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
      if (op == OP_GOAL_EVENT_STAGE || op == OP_END_EVENT_STAGE) {
        overrides.put("zenith.suppressUnresolvedReply", true);
      }
    }
  }

  private static void dispatchPacket(
      P12WaveStateDao dao, int characterId, String name, int serial, int op, long now,
      Map<String, Object> overrides) {
    if (op == OP_AUTO_MATCHING) {
      if (autoMatch(dao, characterId, name, 1) <= 0L) {
        throw new BusinessRejectionException("Auto match failed: " + characterId);
      }
      return;
    }
    if (op == OP_END_EVENT_STAGE) {
      endActiveEventStage(dao, characterId, now);
      overrides.put("IsFinalSector", true);
      return;
    }
    long matchId = findActiveMatchId(dao, characterId);
    if (matchId <= 0L) {
      throw new BusinessRejectionException("No active minigame match: " + characterId);
    }
    if (op == OP_START) {
      if (!startMatch(dao, matchId, characterId, now)) {
        throw new BusinessRejectionException("Start minigame rejected: " + matchId);
      }
      overrides.put("FirstPlayerIndex", 0L);
      overrides.put("MarbleBoardIndex", 1L);
    } else if (op == OP_READY) {
      if (!setReady(dao, matchId, characterId, true)) {
        throw new BusinessRejectionException("Ready rejected: " + matchId);
      }
      overrides.put("IsReady", true);
    } else if (op == OP_SELECT_MODE) {
      if (!selectMode(dao, matchId, characterId, 1)) {
        throw new BusinessRejectionException("Select mode rejected: " + matchId);
      }
      overrides.put("Type", 1);
    } else if (op == OP_ACTION) {
      ActionResult res = performAction(dao, matchId, characterId, 0, now);
      overrides.put("TotalTurnCount", (long) res.turnNumber());
      overrides.put("DiceNumber", (long) res.diceRoll());
      overrides.put("NewPosition", (long) res.newPos());
      overrides.put("TimeOverCount", (long) res.timeOverCount());
      overrides.put("NextActorSerial", res.nextActorId());
    } else if (op == OP_GOAL_EVENT_STAGE) {
      long lapMs = goalEventStage(dao, matchId, characterId, now);
      overrides.put("PlayerSerial", serial);
      overrides.put("LapTime", lapMs / 1000.0f);
    }
  }

  public static void onDisconnect(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return;
    }
    dao.runAtomic(true, conn -> {
      onDisconnectAtomic(conn, characterId);
      return null;
    });
  }

  private static void onDisconnectAtomic(Connection conn, int characterId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "minigame_match")
        || !PvpMatchService.hasTable(conn, "minigame_player")) {
      return;
    }
    long matchId = 0L;
    String state = "";
    int activeActorId = 0;
    int hostId = 0;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT m.match_id, m.state, m.active_actor_id, m.host_id FROM minigame_match m "
            + "JOIN minigame_player p ON p.match_id=m.match_id "
            + "WHERE p.character_id=? AND m.state<>'ENDED' ORDER BY m.match_id DESC LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return;
        }
        matchId = rs.getLong(1);
        state = rs.getString(2);
        activeActorId = rs.getInt(3);
        hostId = rs.getInt(4);
      }
    }
    try (PreparedStatement del = conn.prepareStatement(
        "DELETE FROM minigame_player WHERE match_id=? AND character_id=?")) {
      del.setLong(1, matchId);
      del.setInt(2, characterId);
      del.executeUpdate();
    }
    List<Integer> remaining = loadRemainingPlayerIds(conn, matchId);
    long now = System.currentTimeMillis();
    if ("LOBBY".equals(state)) {
      if (remaining.isEmpty()) {
        closeMatchWithoutReward(conn, matchId, now);
      } else if (hostId == characterId) {
        transferLobbyHost(conn, matchId, remaining.getFirst());
      }
      return;
    }
    if ("PLAYING".equals(state)) {
      if (remaining.size() < 2) {
        closeMatchWithoutReward(conn, matchId, now);
      } else if (activeActorId == characterId) {
        int nextActor = selectNextActor(remaining, characterId);
        try (PreparedStatement up = conn.prepareStatement(
            "UPDATE minigame_match SET active_actor_id=? WHERE match_id=?")) {
          up.setInt(1, nextActor);
          up.setLong(2, matchId);
          up.executeUpdate();
        }
      }
    }
  }

  private static List<Integer> loadRemainingPlayerIds(Connection conn, long matchId) throws SQLException {
    List<Integer> ids = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT character_id FROM minigame_player WHERE match_id=? ORDER BY character_id ASC")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
  }

  private static void transferLobbyHost(Connection conn, long matchId, int newHostId)
      throws SQLException {
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_match SET host_id=? WHERE match_id=? AND state='LOBBY'")) {
      up.setInt(1, newHostId);
      up.setLong(2, matchId);
      up.executeUpdate();
    }
  }

  private static void closeMatchWithoutReward(Connection conn, long matchId, long now) throws SQLException {
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_match SET state='ENDED', reward_granted=1, ended_at=? WHERE match_id=?")) {
      up.setLong(1, now);
      up.setLong(2, matchId);
      up.executeUpdate();
    }
  }

  private static int selectNextActor(List<Integer> remaining, int departedId) {
    for (int id : remaining) {
      if (id > departedId) {
        return id;
      }
    }
    return remaining.getFirst();
  }


  private static long findActiveMatchId(P12WaveStateDao dao, int characterId) {
    if (characterId <= 0) {
      return 0L;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      return findActiveMatchIdInConn(conn, characterId);
    });
  }

  private static long findActiveMatchIdInConn(Connection conn, int characterId)
      throws SQLException {
    String sql = "SELECT m.match_id FROM minigame_match m JOIN minigame_player p "
        + "ON p.match_id=m.match_id WHERE p.character_id=? AND m.state<>'ENDED' "
        + "ORDER BY m.match_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void upsertPlayer(
      Connection conn, long matchId, int characterId, String name, long now) throws SQLException {
    String sql = "INSERT OR IGNORE INTO minigame_player(match_id,character_id,player_name,updated_at) "
        + "VALUES(?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      ps.setString(3, name == null ? "" : name);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
  }

  private static void recordActionRows(
      Connection conn, long matchId, int turn, int characterId, int nextActorId, int dice,
      int prevPos, int newPos, boolean passedLap, int deltaScore, int totalScore, int timeOvers,
      long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE minigame_player SET board_position=?, score=?, time_over_count=?, "
            + "laps_completed=laps_completed+?, updated_at=? WHERE match_id=? AND character_id=?")) {
      ps.setInt(1, newPos);
      ps.setInt(2, totalScore);
      ps.setInt(3, timeOvers);
      ps.setInt(4, passedLap ? 1 : 0);
      ps.setLong(5, now);
      ps.setLong(6, matchId);
      ps.setInt(7, characterId);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE minigame_match SET current_turn=?, active_actor_id=? WHERE match_id=?")) {
      ps.setInt(1, turn);
      ps.setInt(2, nextActorId);
      ps.setLong(3, matchId);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO minigame_round_log(match_id,round_number,character_id,dice_roll,"
            + "prev_position,new_position,delta_score,created_at) VALUES(?,?,?,?,?,?,?,?)")) {
      ps.setLong(1, matchId);
      ps.setInt(2, turn);
      ps.setInt(3, characterId);
      ps.setInt(4, dice);
      ps.setInt(5, prevPos);
      ps.setInt(6, newPos);
      ps.setInt(7, deltaScore);
      ps.setLong(8, now);
      ps.executeUpdate();
    }
  }
}