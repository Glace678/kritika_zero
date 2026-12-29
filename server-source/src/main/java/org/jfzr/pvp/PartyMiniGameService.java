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
        + "state TEXT NOT NULL,current_turn INTEGER NOT NULL DEFAULT 0,"
        + "max_rounds INTEGER NOT NULL DEFAULT 10,active_actor_id INTEGER NOT NULL DEFAULT 0,"
        + "started_at INTEGER NOT NULL DEFAULT 0,time_limit_sec INTEGER NOT NULL DEFAULT 180,"
        + "ended_at INTEGER NOT NULL DEFAULT 0,reward_granted INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS minigame_player (match_id INTEGER NOT NULL,"
        + "character_id INTEGER NOT NULL,player_name TEXT NOT NULL,"
        + "is_ready INTEGER NOT NULL DEFAULT 0,board_position INTEGER NOT NULL DEFAULT 0,"
        + "score INTEGER NOT NULL DEFAULT 0,lap_time_ms INTEGER NOT NULL DEFAULT 0,"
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
      int deltaScore, int totalScore, int timeOverCount) {}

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
  }

  public static long autoMatch(
      P12WaveStateDao dao, int characterId, String playerName, int modeType) {
    if (dao == null || characterId <= 0) {
      return 0L;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long matchId = 0L;
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT match_id FROM minigame_match WHERE state='LOBBY' AND mode_type=? ORDER BY match_id ASC LIMIT 1")) {
        ps.setInt(1, modeType);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            matchId = rs.getLong(1);
          }
        }
      }
      if (matchId <= 0L) {
        String ins = "INSERT INTO minigame_match(party_id,mode_type,board_index,state,time_limit_sec) "
            + "VALUES(?,?,1,'LOBBY',?)";
        try (PreparedStatement ps = conn.prepareStatement(ins, Statement.RETURN_GENERATED_KEYS)) {
          ps.setString(1, "mg-" + characterId);
          ps.setInt(2, modeType);
          ps.setInt(3, DEFAULT_TIME_LIMIT_SEC);
          ps.executeUpdate();
          try (ResultSet keys = ps.getGeneratedKeys()) {
            matchId = keys.next() ? keys.getLong(1) : 0L;
          }
        }
      }
      upsertPlayer(conn, matchId, characterId, playerName, System.currentTimeMillis());
      return matchId;
    });
  }

  public static boolean selectMode(P12WaveStateDao dao, long matchId, int modeType) {
    if (dao == null || matchId <= 0L) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE minigame_match SET mode_type=? WHERE match_id=? AND state='LOBBY'")) {
        ps.setInt(1, modeType);
        ps.setLong(2, matchId);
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
          "UPDATE minigame_player SET is_ready=?, updated_at=? WHERE match_id=? AND character_id=?")) {
        ps.setInt(1, ready ? 1 : 0);
        ps.setLong(2, System.currentTimeMillis());
        ps.setLong(3, matchId);
        ps.setInt(4, characterId);
        return ps.executeUpdate() == 1;
      }
    });
  }

  public static boolean startMatch(P12WaveStateDao dao, long matchId, int actorId, long nowMillis) {
    if (dao == null || matchId <= 0L || actorId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE minigame_match SET state='PLAYING', active_actor_id=?, started_at=?, current_turn=0 "
              + "WHERE match_id=? AND state='LOBBY'")) {
        ps.setInt(1, actorId);
        ps.setLong(2, nowMillis);
        ps.setLong(3, matchId);
        return ps.executeUpdate() == 1;
      }
    });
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

  private static ActionResult actionAtomic(
      Connection conn, long matchId, int characterId, int dice, long nowMillis) throws SQLException {
    ensureSchema(conn);
    long startedAt = 0L;
    int limitSec = DEFAULT_TIME_LIMIT_SEC;
    int turn = 0;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state, current_turn, started_at, time_limit_sec FROM minigame_match WHERE match_id=?")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || !"PLAYING".equals(rs.getString(1))) {
          throw new BusinessRejectionException("MiniGame match not PLAYING: " + matchId);
        }
        turn = rs.getInt(2) + 1;
        startedAt = rs.getLong(3);
        limitSec = rs.getInt(4);
      }
    }
    boolean timedOut = startedAt > 0L && (nowMillis - startedAt) > limitSec * 1000L;
    int prevPos = 0;
    int prevScore = 0;
    int timeOvers = 0;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT board_position, score, time_over_count FROM minigame_player WHERE match_id=? AND character_id=?")) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Player not in minigame: " + characterId);
        }
        prevPos = rs.getInt(1);
        prevScore = rs.getInt(2);
        timeOvers = rs.getInt(3) + (timedOut ? 1 : 0);
      }
    }
    int rawNext = prevPos + dice;
    int newPos = rawNext % BOARD_TILES;
    int deltaScore = timedOut ? 0 : computeTileScore(dice, rawNext >= BOARD_TILES, newPos);
    int totalScore = prevScore + deltaScore;
    recordActionRows(conn, matchId, turn, characterId, dice, prevPos, newPos, deltaScore, totalScore, timeOvers, nowMillis);
    return new ActionResult(matchId, turn, dice, prevPos, newPos, deltaScore, totalScore, timeOvers);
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
    return dao.runAtomic(true, conn -> {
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
      long lapMs = Math.max(1L, nowMillis - startedAt);
      long limitMs = Math.max(1000L, limitSec * 1000L);
      int speedBonus = lapMs < limitMs ? (int) ((limitMs - lapMs) / 1000L) : 0;
      try (PreparedStatement up = conn.prepareStatement(
          "UPDATE minigame_player SET lap_time_ms=?, score=score+?, updated_at=? WHERE match_id=? AND character_id=?")) {
        up.setLong(1, lapMs);
        up.setInt(2, speedBonus);
        up.setLong(3, nowMillis);
        up.setLong(4, matchId);
        up.setInt(5, characterId);
        up.executeUpdate();
      }
      return lapMs;
    });
  }

  public static EndStageResult endEventStage(P12WaveStateDao dao, long matchId, long nowMillis) {
    if (dao == null || matchId <= 0L) {
      throw new BusinessRejectionException("Invalid minigame end request");
    }
    return dao.runAtomic(true, conn -> endStageAtomic(conn, matchId, nowMillis));
  }

  private static EndStageResult endStageAtomic(Connection conn, long matchId, long nowMillis)
      throws SQLException {
    ensureSchema(conn);
    int rewardGranted = 0;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT reward_granted FROM minigame_match WHERE match_id=?")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("MiniGame match not found: " + matchId);
        }
        rewardGranted = rs.getInt(1);
      }
    }
    List<PlayerFinalRow> ordered = loadRankedPlayers(conn, matchId, rewardGranted == 0);
    if (rewardGranted != 0) {
      return new EndStageResult(matchId, false, ordered);
    }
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
      PvpMatchStore.creditWalletIfPresent(conn, row.characterId(), row.rewardGold(), 0L);
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_match SET state='ENDED', reward_granted=1, ended_at=? WHERE match_id=?")) {
      up.setLong(1, nowMillis);
      up.setLong(2, matchId);
      up.executeUpdate();
    }
    return new EndStageResult(matchId, true, ordered);
  }

  private static List<PlayerFinalRow> loadRankedPlayers(
      Connection conn, long matchId, boolean computeRewards) throws SQLException {
    String sql = "SELECT character_id, player_name, score, lap_time_ms, reward_gold "
        + "FROM minigame_player WHERE match_id=? "
        + "ORDER BY score DESC, CASE WHEN lap_time_ms>0 THEN lap_time_ms ELSE 999999999 END ASC, character_id ASC";
    List<PlayerFinalRow> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          int score = rs.getInt(3);
          long reward = computeRewards ? rewardForRank(rank, score) : rs.getLong(5);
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
    long matchId = findOrCreateActive(dao, characterId, name, op);
    overrides.put("Result", 0);
    overrides.put("ActorSerial", serial);
    if (op == OP_START) {
      startMatch(dao, matchId, characterId, now);
      overrides.put("FirstPlayerIndex", 0L);
      overrides.put("MarbleBoardIndex", 1L);
    } else if (op == OP_READY) {
      setReady(dao, matchId, characterId, true);
      overrides.put("IsReady", true);
    } else if (op == OP_SELECT_MODE) {
      selectMode(dao, matchId, 1);
      overrides.put("Type", 1);
    } else if (op == OP_ACTION) {
      ActionResult res = performAction(dao, matchId, characterId, 0, now);
      overrides.put("TotalTurnCount", (long) res.turnNumber());
      overrides.put("DiceNumber", (long) res.diceRoll());
      overrides.put("NewPosition", (long) res.newPos());
      overrides.put("TimeOverCount", (long) res.timeOverCount());
      overrides.put("NextActorSerial", serial);
    } else if (op == OP_GOAL_EVENT_STAGE) {
      long lapMs = goalEventStage(dao, matchId, characterId, now);
      overrides.put("PlayerSerial", serial);
      overrides.put("LapTime", lapMs / 1000.0f);
    } else if (op == OP_END_EVENT_STAGE) {
      endEventStage(dao, matchId, now);
      overrides.put("IsFinalSector", true);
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
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT m.match_id, m.state, m.active_actor_id FROM minigame_match m "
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

  private static long findOrCreateActive(
      P12WaveStateDao dao, int characterId, String name, int op) {
    if (op == OP_AUTO_MATCHING) {
      return autoMatch(dao, characterId, name, 1);
    }
    long existing = dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT m.match_id FROM minigame_match m JOIN minigame_player p ON p.match_id=m.match_id "
              + "WHERE p.character_id=? AND m.state<>'ENDED' ORDER BY m.match_id DESC LIMIT 1")) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    });
    return existing > 0L ? existing : autoMatch(dao, characterId, name, 1);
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
      Connection conn, long matchId, int turn, int characterId, int dice,
      int prevPos, int newPos, int deltaScore, int totalScore, int timeOvers, long now)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE minigame_player SET board_position=?, score=?, time_over_count=?, updated_at=? "
            + "WHERE match_id=? AND character_id=?")) {
      ps.setInt(1, newPos);
      ps.setInt(2, totalScore);
      ps.setInt(3, timeOvers);
      ps.setLong(4, now);
      ps.setLong(5, matchId);
      ps.setInt(6, characterId);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE minigame_match SET current_turn=? WHERE match_id=?")) {
      ps.setInt(1, turn);
      ps.setLong(2, matchId);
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