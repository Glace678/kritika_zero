// 【模块职责】封装 L007 逃逸防重置账本与二人局保底结算的 SQLite 建表与读写查询。
// 【上游入口与下游输出】仅由同包 L007EscapePenaltyLedger 调用，操作 l007_pmg_escape_ledger 与既有 minigame_* 表。
// 【线程模型与不变量】ensureSchema 在事务外幂等建表；其余查询与写入在调用方 P12WaveStateDao 事务内执行。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构或列探测后运行 L007PartyMiniGameLifecycleTest。
package org.jfzr.expansion.l007;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;

final class L007EscapeLedgerStore {
  private static final String DDL_ESCAPE_LEDGER =
      "CREATE TABLE IF NOT EXISTS l007_pmg_escape_ledger ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "business_day TEXT NOT NULL,"
          + "match_id INTEGER NOT NULL,"
          + "character_id INTEGER NOT NULL,"
          + "account_id INTEGER NOT NULL DEFAULT 0,"
          + "reason TEXT NOT NULL,"
          + "escaped_at INTEGER NOT NULL,"
          + "cooldown_until INTEGER NOT NULL,"
          + "UNIQUE (match_id, character_id))";

  private static final String DDL_ESCAPE_DAY_INDEX =
      "CREATE INDEX IF NOT EXISTS idx_l007_pmg_escape_day_char "
          + "ON l007_pmg_escape_ledger (business_day, character_id)";

  private static final String DDL_ESCAPE_ACCT_INDEX =
      "CREATE INDEX IF NOT EXISTS idx_l007_pmg_escape_day_acct "
          + "ON l007_pmg_escape_ledger (business_day, account_id)";

  private L007EscapeLedgerStore() {}

  record MatchPlayerSnapshot(int characterId, String playerName, int score, int validActions) {}

  record PlayingMatchSnapshot(
      long matchId,
      String state,
      long startedAt,
      List<MatchPlayerSnapshot> players,
      boolean hasSameAccountPlayers) {}

  static void ensureSchema(P12WaveStateDao dao) {
    if (dao == null || dao.database() == null) {
      throw new IllegalArgumentException("P12WaveStateDao and database are required");
    }
    try (Connection conn = dao.database().open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(DDL_ESCAPE_LEDGER);
      stmt.execute(DDL_ESCAPE_DAY_INDEX);
      stmt.execute(DDL_ESCAPE_ACCT_INDEX);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to initialize l007_pmg_escape_ledger schema", ex);
    }
  }

  static int insertEscapeRow(
      Connection conn, String dayKey, long matchId, int characterId, long accountId,
      String reason, long escapedAt, long cooldownUntil) throws SQLException {
    String sql = "INSERT OR IGNORE INTO l007_pmg_escape_ledger("
        + "business_day, match_id, character_id, account_id, reason, escaped_at, cooldown_until) "
        + "VALUES(?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, dayKey);
      ps.setLong(2, matchId);
      ps.setInt(3, characterId);
      ps.setLong(4, accountId);
      ps.setString(5, reason);
      ps.setLong(6, escapedAt);
      ps.setLong(7, cooldownUntil);
      return ps.executeUpdate();
    }
  }

  static int countRewardedMatchesInDay(
      Connection conn, int characterId, long accountId, long dayStartMs, long dayEndMs)
      throws SQLException {
    if (!hasTable(conn, "minigame_match") || !hasTable(conn, "minigame_player")) {
      return 0;
    }
    boolean byAccount = accountId > 0L && hasColumn(conn, "game_character", "account_id");
    String sql = byAccount
        ? "SELECT COUNT(*) FROM minigame_player p "
            + "JOIN minigame_match m ON m.match_id=p.match_id "
            + "JOIN game_character gc ON gc.id=p.character_id "
            + "WHERE m.state='ENDED' AND p.reward_gold>0 "
            + "AND m.ended_at>=? AND m.ended_at<? AND gc.account_id=?"
        : "SELECT COUNT(*) FROM minigame_player p "
            + "JOIN minigame_match m ON m.match_id=p.match_id "
            + "WHERE m.state='ENDED' AND p.reward_gold>0 "
            + "AND m.ended_at>=? AND m.ended_at<? AND p.character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, dayStartMs);
      ps.setLong(2, dayEndMs);
      if (byAccount) {
        ps.setLong(3, accountId);
      } else {
        ps.setInt(3, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static int countEscapesInDay(
      Connection conn, int characterId, long accountId, String dayKey) throws SQLException {
    if (!hasTable(conn, "l007_pmg_escape_ledger")) {
      return 0;
    }
    String sql = accountId > 0L
        ? "SELECT COUNT(*) FROM l007_pmg_escape_ledger "
            + "WHERE business_day=? AND (account_id=? OR character_id=?)"
        : "SELECT COUNT(*) FROM l007_pmg_escape_ledger "
            + "WHERE business_day=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, dayKey);
      if (accountId > 0L) {
        ps.setLong(2, accountId);
        ps.setInt(3, characterId);
      } else {
        ps.setInt(2, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static long queryLatestCooldownUntil(
      Connection conn, int characterId, long accountId) throws SQLException {
    if (!hasTable(conn, "l007_pmg_escape_ledger")) {
      return 0L;
    }
    String sql = accountId > 0L
        ? "SELECT COALESCE(MAX(cooldown_until), 0) FROM l007_pmg_escape_ledger "
            + "WHERE account_id=? OR character_id=?"
        : "SELECT COALESCE(MAX(cooldown_until), 0) FROM l007_pmg_escape_ledger "
            + "WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (accountId > 0L) {
        ps.setLong(1, accountId);
        ps.setInt(2, characterId);
      } else {
        ps.setInt(1, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static long queryLastRewardedMatchEndedAt(
      Connection conn, int characterId, long accountId, long excludeMatchId) throws SQLException {
    if (!hasTable(conn, "minigame_match") || !hasTable(conn, "minigame_player")) {
      return 0L;
    }
    boolean byAccount = accountId > 0L && hasColumn(conn, "game_character", "account_id");
    String rewardCond = hasColumn(conn, "minigame_player", "granted_tile_stones")
        ? "(p.reward_gold>0 OR p.granted_tile_stones>0)"
        : "p.reward_gold>0";
    String sql = byAccount
        ? "SELECT COALESCE(MAX(m.ended_at), 0) FROM minigame_player p "
            + "JOIN minigame_match m ON m.match_id=p.match_id "
            + "JOIN game_character gc ON gc.id=p.character_id "
            + "WHERE m.state='ENDED' AND " + rewardCond + " AND m.match_id<>? AND gc.account_id=?"
        : "SELECT COALESCE(MAX(m.ended_at), 0) FROM minigame_player p "
            + "JOIN minigame_match m ON m.match_id=p.match_id "
            + "WHERE m.state='ENDED' AND " + rewardCond + " AND m.match_id<>? AND p.character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, excludeMatchId);
      if (byAccount) {
        ps.setLong(2, accountId);
      } else {
        ps.setInt(2, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static boolean hasSameAccountPlayersInMatch(Connection conn, long matchId) throws SQLException {
    if (matchId <= 0L
        || !hasTable(conn, "minigame_player")
        || !hasColumn(conn, "game_character", "account_id")) {
      return false;
    }
    String sql = "SELECT 1 FROM minigame_player p "
        + "JOIN game_character gc ON gc.id=p.character_id "
        + "WHERE p.match_id=? AND gc.account_id>0 "
        + "GROUP BY gc.account_id HAVING COUNT(DISTINCT p.character_id)>1 LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean hasSameAccountCharacters(
      Connection conn, List<MatchPlayerSnapshot> players) throws SQLException {
    if (players == null || players.size() < 2 || !hasColumn(conn, "game_character", "account_id")) {
      return false;
    }
    Set<Long> seenAccounts = new HashSet<>();
    for (MatchPlayerSnapshot player : players) {
      long accountId = resolveAccountIdSafe(conn, player.characterId());
      if (accountId > 0L && !seenAccounts.add(accountId)) {
        return true;
      }
    }
    return false;
  }

  static PlayingMatchSnapshot loadActiveMatchSnapshot(
      P12WaveStateDao dao, long matchIdHint, int characterId) {
    return dao.runAtomic(false, conn -> {
      if (!hasTable(conn, "minigame_match") || !hasTable(conn, "minigame_player")) {
        return null;
      }
      long[] matchMeta = findActiveMatchRow(conn, matchIdHint, characterId);
      if (matchMeta == null) {
        return null;
      }
      String state = queryMatchState(conn, matchMeta[0]);
      List<MatchPlayerSnapshot> players = loadMatchPlayers(conn, matchMeta[0]);
      boolean sameAccount = hasSameAccountPlayersInMatch(conn, matchMeta[0]);
      return new PlayingMatchSnapshot(matchMeta[0], state, matchMeta[1], players, sameAccount);
    });
  }

  static boolean creditSurvivorFloorAtomic(
      P12WaveStateDao dao, long matchId, int survivorCharId, long floorGold, long nowMillis) {
    return dao.runAtomic(
        true, conn -> creditSurvivorFloorInConn(conn, matchId, survivorCharId, floorGold, nowMillis));
  }

  static boolean creditSurvivorFloorInConn(
      Connection conn, long matchId, int survivorCharId, long floorGold, long nowMillis)
      throws SQLException {
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_player SET rank_order=1, reward_gold=?, reward_claimed=1, updated_at=? "
            + "WHERE match_id=? AND character_id=? AND reward_claimed=0")) {
      up.setLong(1, floorGold);
      up.setLong(2, nowMillis);
      up.setLong(3, matchId);
      up.setInt(4, survivorCharId);
      if (up.executeUpdate() != 1) {
        return false;
      }
    }
    if (!creditCharacterGoldIfPresent(conn, survivorCharId, floorGold, nowMillis)) {
      revertSurvivorFloorClaim(conn, matchId, survivorCharId, nowMillis);
      return false;
    }
    updateEndedAtIfClosed(conn, matchId, nowMillis);
    return true;
  }

  private static void revertSurvivorFloorClaim(
      Connection conn, long matchId, int survivorCharId, long nowMillis) throws SQLException {
    try (PreparedStatement revert = conn.prepareStatement(
        "UPDATE minigame_player SET rank_order=0, reward_gold=0, reward_claimed=0, updated_at=? "
            + "WHERE match_id=? AND character_id=?")) {
      revert.setLong(1, nowMillis);
      revert.setLong(2, matchId);
      revert.setInt(3, survivorCharId);
      revert.executeUpdate();
    }
  }

  private static void updateEndedAtIfClosed(
      Connection conn, long matchId, long nowMillis) throws SQLException {
    if (!hasTable(conn, "minigame_match")) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE minigame_match SET ended_at=? WHERE match_id=? AND state='ENDED'")) {
      ps.setLong(1, nowMillis);
      ps.setLong(2, matchId);
      ps.executeUpdate();
    }
  }

  static long resolveAccountIdSafe(Connection conn, int characterId) throws SQLException {
    if (!hasColumn(conn, "game_character", "account_id")) {
      return 0L;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT account_id FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long[] findActiveMatchRow(
      Connection conn, long matchIdHint, int characterId) throws SQLException {
    String sql = matchIdHint > 0L
        ? "SELECT m.match_id, m.started_at FROM minigame_match m "
            + "JOIN minigame_player p ON p.match_id=m.match_id "
            + "WHERE m.match_id=? AND p.character_id=? AND m.state<>'ENDED' LIMIT 1"
        : "SELECT m.match_id, m.started_at FROM minigame_match m "
            + "JOIN minigame_player p ON p.match_id=m.match_id "
            + "WHERE p.character_id=? AND m.state<>'ENDED' ORDER BY m.match_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (matchIdHint > 0L) {
        ps.setLong(1, matchIdHint);
        ps.setInt(2, characterId);
      } else {
        ps.setInt(1, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new long[] {rs.getLong(1), rs.getLong(2)} : null;
      }
    }
  }

  private static String queryMatchState(Connection conn, long matchId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state FROM minigame_match WHERE match_id=?")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static List<MatchPlayerSnapshot> loadMatchPlayers(Connection conn, long matchId)
      throws SQLException {
    boolean hasLog = hasTable(conn, "minigame_round_log");
    String sql = hasLog
        ? "SELECT p.character_id, p.player_name, p.score, "
            + "(SELECT COUNT(*) FROM minigame_round_log r "
            + "WHERE r.match_id=p.match_id AND r.character_id=p.character_id AND r.delta_score>0) "
            + "FROM minigame_player p WHERE p.match_id=? ORDER BY p.character_id ASC"
        : "SELECT p.character_id, p.player_name, p.score, 0 "
            + "FROM minigame_player p WHERE p.match_id=? ORDER BY p.character_id ASC";
    List<MatchPlayerSnapshot> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new MatchPlayerSnapshot(
              rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getInt(4)));
        }
      }
    }
    return out;
  }

  static boolean creditCharacterGoldIfPresent(
      Connection conn, int characterId, long rewardGold, long nowMillis) throws SQLException {
    if (rewardGold <= 0L || rewardGold > Integer.MAX_VALUE) {
      return false;
    }
    if (!hasColumn(conn, "game_character", "gold")) {
      return true;
    }
    boolean hasAuditCols = hasColumn(conn, "game_character", "updated_at")
        && hasColumn(conn, "game_character", "delete_at");
    if (hasAuditCols) {
      String sql = "UPDATE game_character SET gold = gold + ?, updated_at = ? "
          + "WHERE id = ? AND delete_at IS NULL AND typeof(gold) = 'integer' "
          + "AND gold + ? <= 2147483647";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, rewardGold);
        ps.setString(2, Instant.ofEpochMilli(nowMillis).toString());
        ps.setInt(3, characterId);
        ps.setLong(4, rewardGold);
        return ps.executeUpdate() == 1;
      }
    }
    String fallbackSql = "UPDATE game_character SET gold = gold + ? "
        + "WHERE id = ? AND typeof(gold) = 'integer' AND gold + ? <= 2147483647";
    try (PreparedStatement ps = conn.prepareStatement(fallbackSql)) {
      ps.setLong(1, rewardGold);
      ps.setInt(2, characterId);
      ps.setLong(3, rewardGold);
      return ps.executeUpdate() == 1;
    }
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    if (!hasTable(conn, tableName)) {
      return false;
    }
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }
}
