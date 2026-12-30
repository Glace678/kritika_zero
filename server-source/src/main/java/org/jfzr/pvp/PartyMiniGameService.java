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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class PartyMiniGameService {
  public static final int BOARD_TILES = 24;
  public static final int DEFAULT_TIME_LIMIT_SEC = 180;
  public static final int MIN_PLAYERS = 2;
  public static final int MAX_PLAYERS = 4;
  public static final int MIN_MODE_TYPE = 1;
  public static final int MAX_MODE_TYPE = 1000;
  public static final int RANK_ENTRY_TYPE16 =
      OpcodeHash.hash16("Apple::Protocol::FromServer::PartyMiniGameSystem::EndEventStage::RankInfo");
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

  private static final ConcurrentHashMap<Long, ConcurrentHashMap<Integer, Integer>>
      MATCH_PLAYER_SERIALS = new ConcurrentHashMap<>();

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

  public record StartMatchResult(
      boolean started, long matchId, int firstActorId, int firstPlayerIndex, int boardIndex) {}

  public record ActionResult(
      long matchId, int turnNumber, int diceRoll, int prevPos, int newPos,
      int deltaScore, int totalScore, int timeOverCount, int nextActorId) {}

  public record PlayerFinalRow(
      int rank, int characterId, String playerName, int score, long lapTimeMs, long rewardGold) {}

  public record EndStageResult(long matchId, boolean newlySettled, List<PlayerFinalRow> rankings) {}

  public static int resolvePlayerSerial(long matchId, int characterId) {
    if (matchId <= 0L || characterId <= 0) {
      return characterId;
    }
    ConcurrentHashMap<Integer, Integer> roomSerials = MATCH_PLAYER_SERIALS.get(matchId);
    if (roomSerials != null) {
      Integer serial = roomSerials.get(characterId);
      if (serial != null && serial > 0) {
        return serial;
      }
    }
    return PartyMiniGameBroadcaster.resolveSerial(matchId, characterId);
  }

  private static void registerPlayerSerial(long matchId, int characterId, Session session) {
    if (matchId <= 0L || characterId <= 0 || session == null) {
      return;
    }
    int serial = session.playerSerial();
    if (serial > 0) {
      MATCH_PLAYER_SERIALS
          .computeIfAbsent(matchId, ignored -> new ConcurrentHashMap<>())
          .put(characterId, serial);
    }
  }

  private static void unregisterPlayerSerial(long matchId, int characterId, boolean closeMatch) {
    if (matchId <= 0L) {
      return;
    }
    if (closeMatch) {
      MATCH_PLAYER_SERIALS.remove(matchId);
      return;
    }
    ConcurrentHashMap<Integer, Integer> roomSerials = MATCH_PLAYER_SERIALS.get(matchId);
    if (roomSerials != null) {
      roomSerials.remove(characterId);
      if (roomSerials.isEmpty()) {
        MATCH_PLAYER_SERIALS.remove(matchId, roomSerials);
      }
    }
  }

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
      long matchId = findOpenLobby(conn, modeType);
      if (matchId <= 0L) {
        matchId = createLobby(conn, characterId, modeType);
      }
      upsertPlayer(conn, matchId, characterId, playerName, System.currentTimeMillis());
      return matchId;
    });
  }

  private static long findOpenLobby(Connection conn, int modeType) throws SQLException {
    String sql = "SELECT m.match_id FROM minigame_match m WHERE m.state='LOBBY' AND m.mode_type=? "
        + "AND (SELECT COUNT(*) FROM minigame_player p WHERE p.match_id=m.match_id) < ? "
        + "ORDER BY m.match_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, modeType);
      ps.setInt(2, MAX_PLAYERS);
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
    return startMatchDetailed(dao, matchId, actorId, nowMillis).started();
  }

  public static StartMatchResult startMatchDetailed(
      P12WaveStateDao dao, long matchId, int actorId, long nowMillis) {
    if (dao == null || matchId <= 0L || actorId <= 0) {
      return new StartMatchResult(false, matchId, 0, 0, 0);
    }
    return dao.runAtomic(true, conn -> startMatchAtomic(conn, matchId, actorId, nowMillis));
  }

  private static StartMatchResult startMatchAtomic(
      Connection conn, long matchId, int actorId, long nowMillis) throws SQLException {
    ensureSchema(conn);
    int boardIndex = 1;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state, host_id, board_index FROM minigame_match WHERE match_id=?")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || !"LOBBY".equals(rs.getString(1)) || rs.getInt(2) != actorId) {
          return new StartMatchResult(false, matchId, 0, 0, 0);
        }
        boardIndex = rs.getInt(3);
      }
    }
    List<Integer> orderedIds = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT character_id, is_ready FROM minigame_player WHERE match_id=? ORDER BY character_id ASC")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if (rs.getInt(2) == 0) {
            return new StartMatchResult(false, matchId, 0, 0, 0);
          }
          orderedIds.add(rs.getInt(1));
        }
      }
    }
    if (orderedIds.size() < MIN_PLAYERS) {
      return new StartMatchResult(false, matchId, 0, 0, 0);
    }
    int firstActorId = orderedIds.getFirst();
    int firstPlayerIndex = orderedIds.indexOf(firstActorId);
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE minigame_match SET state='PLAYING', active_actor_id=?, started_at=?, current_turn=0 "
            + "WHERE match_id=? AND state='LOBBY'")) {
      ps.setInt(1, firstActorId);
      ps.setLong(2, nowMillis);
      ps.setLong(3, matchId);
      if (ps.executeUpdate() != 1) {
        return new StartMatchResult(false, matchId, 0, 0, 0);
      }
      return new StartMatchResult(true, matchId, firstActorId, firstPlayerIndex, boardIndex);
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
    settleMatchRows(conn, matchId, ordered, nowMillis);
    return new EndStageResult(matchId, true, ordered);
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

  public static void setPacketSender(BiConsumer<Session, Packet> sender) {
    PartyMiniGameBroadcaster.setPacketSender(sender);
  }

  public static void resetPacketSender() {
    PartyMiniGameBroadcaster.resetPacketSender();
  }

  public static int roomSessionCount(long matchId) {
    return PartyMiniGameBroadcaster.roomSessionCount(matchId);
  }

  public static boolean hasRoom(long matchId) {
    return PartyMiniGameBroadcaster.hasRoom(matchId);
  }

  private record DispatchOutcome(
      long matchId, int s2cOpcode, ActionResult actionResult, EndStageResult endResult,
      boolean pointsChanged) {}

  private record DisconnectOutcome(
      long matchId, String state, String playerName, int nextActorId, boolean closedEarly) {}

  public static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return;
    }
    int op = packet.opcode();
    long now = System.currentTimeMillis();
    String name = session != null && session.account() != null ? session.account() : "";
    int serial = PartyMiniGameBroadcaster.resolveSerialFromSession(session, characterId);
    overrides.put("ActorSerial", serial);
    try {
      DispatchOutcome outcome =
          dispatchPacket(dao, characterId, session, name, serial, op, packet.body(), now, overrides);
      overrides.put("Result", 0);
      publishAfterDispatch(dao, outcome, characterId, serial, session, overrides);
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
      if (op == OP_GOAL_EVENT_STAGE || op == OP_END_EVENT_STAGE) {
        overrides.put("zenith.suppressUnresolvedReply", true);
      }
    }
  }

  private static DispatchOutcome dispatchPacket(
      P12WaveStateDao dao, int characterId, Session session, String name, int serial, int op,
      byte[] body, long now, Map<String, Object> overrides) {
    if (op == OP_AUTO_MATCHING) {
      int modeType = decodeModeType(body, "AutoMatching");
      long matchedId = autoMatch(dao, characterId, name, modeType);
      if (matchedId <= 0L) {
        throw new BusinessRejectionException("Auto match failed: " + characterId);
      }
      registerPlayerSerial(matchedId, characterId, session);
      return new DispatchOutcome(matchedId, 0, null, null, false);
    }
    if (op == OP_END_EVENT_STAGE) {
      validateEndEventStageBody(body);
      EndStageResult endResult = endActiveEventStage(dao, characterId, now);
      registerPlayerSerial(endResult.matchId(), characterId, session);
      overrides.put("Rank", encodeRankPayload(endResult.matchId(), endResult.rankings()));
      overrides.put("IsFinalSector", true);
      return new DispatchOutcome(
          endResult.matchId(), PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE, null, endResult, false);
    }
    long matchId = findActiveMatchId(dao, characterId);
    if (matchId <= 0L) {
      throw new BusinessRejectionException("No active minigame match: " + characterId);
    }
    registerPlayerSerial(matchId, characterId, session);
    return dispatchActiveMatchPacket(dao, matchId, characterId, serial, op, body, now, overrides);
  }

  private static DispatchOutcome dispatchActiveMatchPacket(
      P12WaveStateDao dao, long matchId, int characterId, int serial, int op,
      byte[] body, long now, Map<String, Object> overrides) {
    if (op == OP_START) {
      validateStartBody(body);
      StartMatchResult started = startMatchDetailed(dao, matchId, characterId, now);
      if (!started.started()) {
        throw new BusinessRejectionException("Start minigame rejected: " + matchId);
      }
      overrides.put("FirstPlayerIndex", (long) started.firstPlayerIndex());
      overrides.put("MarbleBoardIndex", (long) started.boardIndex());
      overrides.put("ActorSerial", resolvePlayerSerial(matchId, started.firstActorId()));
      return new DispatchOutcome(matchId, PartyMiniGameBroadcaster.S2C_START, null, null, false);
    }
    if (op == OP_READY) {
      boolean isReady = decodeReadyFlag(body);
      if (!setReady(dao, matchId, characterId, isReady)) {
        throw new BusinessRejectionException("Ready rejected: " + matchId);
      }
      overrides.put("IsReady", isReady);
      return new DispatchOutcome(matchId, PartyMiniGameBroadcaster.S2C_READY, null, null, false);
    }
    if (op == OP_SELECT_MODE) {
      int modeType = decodeModeType(body, "SelectMode");
      if (!selectMode(dao, matchId, characterId, modeType)) {
        throw new BusinessRejectionException("Select mode rejected: " + matchId);
      }
      List<Integer> memberIds = loadOrderedMatchPlayers(dao, matchId);
      overrides.put("Type", modeType);
      overrides.put("PlayerSerialList", encodePlayerSerialList(matchId, memberIds));
      return new DispatchOutcome(
          matchId, PartyMiniGameBroadcaster.S2C_SELECT_MODE, null, null, false);
    }
    if (op == OP_ACTION) {
      validateActionBody(body);
      ActionResult res = performAction(dao, matchId, characterId, 0, now);
      overrides.put("TotalTurnCount", (long) res.turnNumber());
      overrides.put("DiceNumber", (long) res.diceRoll());
      overrides.put("NewPosition", (long) res.newPos());
      overrides.put("TimeOverCount", (long) res.timeOverCount());
      overrides.put("NextActorSerial", resolvePlayerSerial(matchId, res.nextActorId()));
      return new DispatchOutcome(
          matchId, PartyMiniGameBroadcaster.S2C_ACTION, res, null, res.deltaScore() > 0);
    }
    if (op == OP_GOAL_EVENT_STAGE) {
      validateGoalEventStageBody(body);
      long lapMs = goalEventStage(dao, matchId, characterId, now);
      overrides.put("PlayerSerial", resolvePlayerSerial(matchId, characterId));
      overrides.put("LapTime", lapMs / 1000.0f);
      return new DispatchOutcome(matchId, PartyMiniGameBroadcaster.S2C_GOAL_EVENT_STAGE, null, null, true);
    }
    return new DispatchOutcome(matchId, 0, null, null, false);
  }

  private static void publishAfterDispatch(
      P12WaveStateDao dao, DispatchOutcome outcome, int characterId, int serial, Session session,
      Map<String, Object> overrides) {
    if (outcome == null || outcome.matchId() <= 0L) {
      return;
    }
    if (outcome.endResult() != null) {
      publishEndStage(outcome.matchId(), characterId, session, outcome.endResult(), overrides);
      return;
    }
    PartyMiniGameBroadcaster.register(outcome.matchId(), characterId, session);
    if (outcome.s2cOpcode() > 0) {
      PartyMiniGameBroadcaster.broadcastReplyToOthers(
          outcome.matchId(), characterId, outcome.s2cOpcode(), overrides);
    }
    if (outcome.actionResult() != null) {
      publishTileRewardIfEarned(outcome.matchId(), serial, outcome.actionResult());
    }
    if (outcome.pointsChanged()) {
      publishChangedEventPoints(dao, outcome.matchId());
    }
  }

  private static void publishEndStage(
      long matchId, int actorId, Session session, EndStageResult endResult,
      Map<String, Object> overrides) {
    if (!endResult.newlySettled()) {
      PartyMiniGameBroadcaster.broadcastReplyToOthers(
          matchId, actorId, PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE, overrides);
      return;
    }
    PartyMiniGameBroadcaster.register(matchId, actorId, session);
    Map<Integer, Session> members = PartyMiniGameBroadcaster.clearRoom(matchId);
    if (members.isEmpty()) {
      return;
    }
    Packet stageReply =
        P12BinaryWireCodec.encodeS2c(PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE, overrides);
    PartyMiniGameBroadcaster.deliverToMap(members, actorId, stageReply);
    Packet endPush = PartyMiniGameBroadcaster.encodeEnd(PartyMiniGameBroadcaster.END_TYPE_NORMAL);
    PartyMiniGameBroadcaster.deliverToMap(members, 0, endPush);
  }

  private static void publishTileRewardIfEarned(long matchId, int serial, ActionResult action) {
    if (action.deltaScore() <= 0 || action.newPos() % 3 != 0) {
      return;
    }
    long count = action.newPos() % 6 == 0 ? 45L : 20L;
    Packet rewardPush =
        PartyMiniGameBroadcaster.encodeTileReward(serial, "Gold", count, action.newPos());
    PartyMiniGameBroadcaster.broadcastToAll(matchId, rewardPush);
  }

  private static void publishChangedEventPoints(P12WaveStateDao dao, long matchId) {
    if (!PartyMiniGameBroadcaster.hasRoom(matchId)) {
      return;
    }
    Map<Integer, Integer> scores = loadMatchScores(dao, matchId);
    if (scores.isEmpty()) {
      return;
    }
    Packet pointPush = PartyMiniGameBroadcaster.encodeChangedEventPoint(matchId, scores);
    PartyMiniGameBroadcaster.broadcastToAll(matchId, pointPush);
  }

  private static Map<Integer, Integer> loadMatchScores(P12WaveStateDao dao, long matchId) {
    return dao.runAtomic(false, conn -> {
      Map<Integer, Integer> scores = new LinkedHashMap<>();
      String sql = "SELECT character_id, score FROM minigame_player WHERE match_id=? ORDER BY character_id ASC";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, matchId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            scores.put(rs.getInt(1), rs.getInt(2));
          }
        }
      }
      return scores;
    });
  }

  public static boolean kickPlayer(P12WaveStateDao dao, long matchId, int targetCharacterId) {
    if (dao == null || targetCharacterId <= 0) {
      return false;
    }
    DisconnectOutcome outcome =
        dao.runAtomic(true, conn -> removePlayerAtomic(conn, matchId, targetCharacterId));
    if (outcome == null) {
      return false;
    }
    publishPlayerRemoved(outcome, targetCharacterId, true);
    return true;
  }

  private static int decodeModeType(byte[] body, String opName) {
    if (body == null || body.length == 0) {
      return MIN_MODE_TYPE;
    }
    if (body.length != 4) {
      throw new BusinessRejectionException(opName + " invalid payload length: " + body.length);
    }
    int modeType = (int) new PacketReader(body).u32();
    if (modeType < MIN_MODE_TYPE || modeType > MAX_MODE_TYPE) {
      throw new BusinessRejectionException(opName + " modeType out of range: " + modeType);
    }
    return modeType;
  }

  private static boolean decodeReadyFlag(byte[] body) {
    if (body == null || body.length == 0) {
      return true;
    }
    if (body.length != 1) {
      throw new BusinessRejectionException("Ready invalid payload length: " + body.length);
    }
    int raw = new PacketReader(body).u8();
    if (raw > 1) {
      throw new BusinessRejectionException("Ready invalid bool byte: " + raw);
    }
    return raw == 1;
  }

  private static void validateActionBody(byte[] body) {
    if (body == null || body.length == 0) {
      return;
    }
    if (body.length != 4) {
      throw new BusinessRejectionException("Action invalid payload length: " + body.length);
    }
    int actionParam = (int) new PacketReader(body).u32();
    if (actionParam < 0) {
      throw new BusinessRejectionException("Action invalid parameter: " + actionParam);
    }
  }

  private static void validateStartBody(byte[] body) {
    if (body == null || body.length == 0) {
      return;
    }
    if (body.length != 4) {
      throw new BusinessRejectionException("Start invalid payload length: " + body.length);
    }
    int startParam = (int) new PacketReader(body).u32();
    if (startParam < 0) {
      throw new BusinessRejectionException("Start invalid parameter: " + startParam);
    }
  }

  private static void validateGoalEventStageBody(byte[] body) {
    if (body == null || body.length == 0) {
      return;
    }
    if (body.length != 4) {
      throw new BusinessRejectionException("GoalEventStage invalid payload length: " + body.length);
    }
    float reportedLap = Float.intBitsToFloat((int) new PacketReader(body).u32());
    if (!Float.isFinite(reportedLap) || reportedLap < 0.0f) {
      throw new BusinessRejectionException("GoalEventStage invalid lap payload");
    }
  }

  private static void validateEndEventStageBody(byte[] body) {
    if (body == null || body.length == 0) {
      return;
    }
    if (body.length != 1) {
      throw new BusinessRejectionException("EndEventStage invalid payload length: " + body.length);
    }
    int raw = new PacketReader(body).u8();
    if (raw > 1) {
      throw new BusinessRejectionException("EndEventStage invalid bool byte: " + raw);
    }
  }

  private static List<Integer> loadOrderedMatchPlayers(P12WaveStateDao dao, long matchId) {
    return dao.runAtomic(false, conn -> {
      ensureSchema(conn);
      return loadRemainingPlayerIds(conn, matchId);
    });
  }

  private static ContainerPayload encodePlayerSerialList(long matchId, List<Integer> characterIds) {
    if (characterIds == null || characterIds.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(characterIds.size());
    for (int charId : characterIds) {
      items.add(new PacketWriter().u32(resolvePlayerSerial(matchId, charId)).toByteArray());
    }
    return ContainerPayload.arrayOf(items, 0);
  }

  private static ContainerPayload encodeRankPayload(long matchId, List<PlayerFinalRow> rankings) {
    if (rankings == null || rankings.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rankings.size());
    for (PlayerFinalRow row : rankings) {
      String playerName = row.playerName() == null ? "" : row.playerName();
      byte[] encoded = new PacketWriter()
          .u32(row.rank())
          .u32(resolvePlayerSerial(matchId, row.characterId()))
          .bytes(RoleListBuilder.wstr(playerName))
          .u32(row.score())
          .u64(row.lapTimeMs())
          .u64(row.rewardGold())
          .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, RANK_ENTRY_TYPE16);
  }

  public static void onDisconnect(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return;
    }
    DisconnectOutcome outcome =
        dao.runAtomic(true, conn -> removePlayerAtomic(conn, 0L, characterId));
    publishPlayerRemoved(outcome, characterId, false);
  }

  private static DisconnectOutcome removePlayerAtomic(
      Connection conn, long requiredMatchId, int characterId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "minigame_match")
        || !PvpMatchService.hasTable(conn, "minigame_player")) {
      return null;
    }
    long matchId = 0L;
    String state = "";
    int activeActorId = 0;
    int hostId = 0;
    String playerName = "";
    String sql = requiredMatchId > 0L
        ? "SELECT m.match_id, m.state, m.active_actor_id, m.host_id, p.player_name "
            + "FROM minigame_match m JOIN minigame_player p ON p.match_id=m.match_id "
            + "WHERE p.character_id=? AND m.match_id=? AND m.state<>'ENDED' LIMIT 1"
        : "SELECT m.match_id, m.state, m.active_actor_id, m.host_id, p.player_name "
            + "FROM minigame_match m JOIN minigame_player p ON p.match_id=m.match_id "
            + "WHERE p.character_id=? AND m.state<>'ENDED' ORDER BY m.match_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      if (requiredMatchId > 0L) {
        ps.setLong(2, requiredMatchId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        matchId = rs.getLong(1);
        state = rs.getString(2);
        activeActorId = rs.getInt(3);
        hostId = rs.getInt(4);
        playerName = rs.getString(5);
      }
    }
    try (PreparedStatement del = conn.prepareStatement(
        "DELETE FROM minigame_player WHERE match_id=? AND character_id=?")) {
      del.setLong(1, matchId);
      del.setInt(2, characterId);
      del.executeUpdate();
    }
    return finalizePlayerRemovalAtomic(
        conn, matchId, state, activeActorId, hostId, characterId, playerName);
  }

  private static DisconnectOutcome finalizePlayerRemovalAtomic(
      Connection conn, long matchId, String state, int activeActorId, int hostId,
      int characterId, String playerName) throws SQLException {
    List<Integer> remaining = loadRemainingPlayerIds(conn, matchId);
    long now = System.currentTimeMillis();
    if ("LOBBY".equals(state)) {
      if (remaining.isEmpty()) {
        closeMatchWithoutReward(conn, matchId, now);
        unregisterPlayerSerial(matchId, characterId, true);
        return new DisconnectOutcome(matchId, state, playerName, 0, true);
      }
      unregisterPlayerSerial(matchId, characterId, false);
      if (hostId == characterId) {
        transferLobbyHost(conn, matchId, remaining.getFirst());
      }
      return new DisconnectOutcome(matchId, state, playerName, 0, false);
    }
    if ("PLAYING".equals(state)) {
      if (remaining.size() < 2) {
        closeMatchWithoutReward(conn, matchId, now);
        unregisterPlayerSerial(matchId, characterId, true);
        return new DisconnectOutcome(matchId, state, playerName, 0, true);
      }
      unregisterPlayerSerial(matchId, characterId, false);
      int nextActor = activeActorId;
      if (activeActorId == characterId) {
        nextActor = selectNextActor(remaining, characterId);
        try (PreparedStatement up = conn.prepareStatement(
            "UPDATE minigame_match SET active_actor_id=? WHERE match_id=?")) {
          up.setInt(1, nextActor);
          up.setLong(2, matchId);
          up.executeUpdate();
        }
      }
      return new DisconnectOutcome(matchId, state, playerName, nextActor, false);
    }
    return new DisconnectOutcome(matchId, state, playerName, 0, false);
  }

  private static void publishPlayerRemoved(
      DisconnectOutcome outcome, int characterId, boolean sendKick) {
    if (outcome == null) {
      return;
    }
    Session removedSession = PartyMiniGameBroadcaster.unregister(outcome.matchId(), characterId);
    if (sendKick && removedSession != null) {
      PartyMiniGameBroadcaster.sendSafe(removedSession, PartyMiniGameBroadcaster.encodeKick());
    }
    int departedSerial = PartyMiniGameBroadcaster.resolveSerialFromSession(removedSession, characterId);
    int nextActorSerial = outcome.nextActorId() > 0
        ? PartyMiniGameBroadcaster.resolveSerial(outcome.matchId(), outcome.nextActorId())
        : 0;
    Packet leavePush =
        PartyMiniGameBroadcaster.encodeLeave(outcome.playerName(), departedSerial, nextActorSerial);
    if (outcome.closedEarly()) {
      Map<Integer, Session> remaining = PartyMiniGameBroadcaster.clearRoom(outcome.matchId());
      PartyMiniGameBroadcaster.deliverToMap(remaining, 0, leavePush);
      if ("PLAYING".equals(outcome.state()) && !remaining.isEmpty()) {
        Packet endPush =
            PartyMiniGameBroadcaster.encodeEnd(PartyMiniGameBroadcaster.END_TYPE_EARLY_CLOSE);
        PartyMiniGameBroadcaster.deliverToMap(remaining, 0, endPush);
      }
      return;
    }
    PartyMiniGameBroadcaster.broadcastToAll(outcome.matchId(), leavePush);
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