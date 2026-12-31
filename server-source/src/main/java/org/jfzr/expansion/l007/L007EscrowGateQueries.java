// 【模块职责】为 L007 格子道具托管结算提供 SQLite 同账号互斥、60s 冷却、UTC 日上限与物品可用性查询。
// 【上游入口与下游输出】仅由 L007TileRewardEscrow 在事务内调用；只读查询 minigame_match、l007_minigame_tile_escrow 与 ItemInfo。
// 【线程模型与不变量】无状态工具类，必须在调用方已开启的 SQLite 连接内执行；不自行开启或提交事务。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更冷却或日上限 SQL 口径后运行 L007MiniGameAntiCheatTest 与 server-source/build.py。
package org.jfzr.expansion.l007;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class L007EscrowGateQueries {
  private static final long DAY_MS = 86_400_000L;

  private L007EscrowGateQueries() {}

  static boolean isPlayerGateEligible(
      Connection conn, int charId, long currentMatchId, long nowMillis) throws SQLException {
    long accountId = resolveAccountId(conn, charId);
    long lastRewardAt = queryLastRewardedAt(conn, charId, accountId, currentMatchId);
    if (lastRewardAt > 0L && nowMillis - lastRewardAt < L007TileRewardEscrow.REWARD_COOLDOWN_MS) {
      return false;
    }
    long dayStart = nowMillis - Math.floorMod(nowMillis, DAY_MS);
    int dailyCount = queryDailyRewardedMatches(conn, charId, accountId, dayStart, currentMatchId);
    return dailyCount < L007TileRewardEscrow.DAILY_REWARD_MATCH_LIMIT;
  }

  static boolean hasSameAccountPlayers(Connection conn, List<Integer> players) throws SQLException {
    if (!hasTable(conn, "game_character")) {
      return false;
    }
    Set<Long> seen = new HashSet<>();
    for (int charId : players) {
      long accountId = resolveAccountId(conn, charId);
      if (accountId > 0L && !seen.add(accountId)) {
        return true;
      }
    }
    return false;
  }

  static boolean isItemUsable(Connection conn, String itemId) throws SQLException {
    if (!hasTable(conn, "ItemInfo")
        || !hasTable(conn, "inventory_tab_map")
        || !hasTable(conn, "character_inventory")) {
      return false;
    }
    String sql = "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m "
        + "ON m.code=i.InventoryTab AND m.code<>'PENDING' WHERE i.Id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static int queryGrantedTileStones(Connection conn, long matchId, int charId)
      throws SQLException {
    if (matchId <= 0L || charId <= 0
        || !hasTable(conn, "minigame_player")
        || !hasColumn(conn, "minigame_player", "granted_tile_stones")) {
      return 0;
    }
    String sql = "SELECT granted_tile_stones FROM minigame_player "
        + "WHERE match_id=? AND character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      ps.setInt(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
      }
    }
  }

  static boolean hasManualActionEligibility(Connection conn, long matchId, int charId)
      throws SQLException {
    if (matchId <= 0L || charId <= 0 || !hasTable(conn, "minigame_round_log")) {
      return true;
    }
    if (!isMatchTrackedInMainline(conn, matchId, charId)) {
      return true;
    }
    String sql = "SELECT COUNT(*) FROM minigame_round_log "
        + "WHERE match_id=? AND character_id=? AND is_auto_timeout=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      ps.setInt(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  private static boolean isMatchTrackedInMainline(Connection conn, long matchId, int charId)
      throws SQLException {
    if (hasTable(conn, "minigame_match")
        && existsBySingleLong(conn, "SELECT 1 FROM minigame_match WHERE match_id=? LIMIT 1", matchId)) {
      return true;
    }
    if (hasTable(conn, "minigame_player")
        && existsByMatchAndChar(
            conn, "SELECT 1 FROM minigame_player WHERE match_id=? AND character_id=? LIMIT 1",
            matchId, charId)) {
      return true;
    }
    return existsBySingleLong(
        conn, "SELECT 1 FROM minigame_round_log WHERE match_id=? LIMIT 1", matchId);
  }

  private static boolean existsBySingleLong(Connection conn, String sql, long param)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean existsByMatchAndChar(
      Connection conn, String sql, long matchId, int charId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      ps.setInt(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    String sql = "PRAGMA table_info(" + tableName + ")";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  static boolean hasTable(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long resolveAccountId(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0 || !hasTable(conn, "game_character")) {
      return 0L;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT account_id FROM game_character WHERE id=? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long queryLastRewardedAt(
      Connection conn, int charId, long accountId, long excludeMatchId) throws SQLException {
    long lastGold = queryLastGoldRewardedAt(conn, charId, accountId, excludeMatchId);
    long lastEscrow = queryLastEscrowRedeemedAt(conn, charId, accountId, excludeMatchId);
    return Math.max(lastGold, lastEscrow);
  }

  private static long queryLastGoldRewardedAt(
      Connection conn, int charId, long accountId, long excludeMatchId) throws SQLException {
    if (!hasTable(conn, "minigame_match") || !hasTable(conn, "minigame_player")) {
      return 0L;
    }
    boolean byAccount = accountId > 0L && hasTable(conn, "game_character");
    String sql = byAccount
        ? "SELECT COALESCE(MAX(m.ended_at), 0) FROM minigame_player p "
            + "JOIN minigame_match m ON m.match_id=p.match_id "
            + "JOIN game_character gc ON gc.id=p.character_id "
            + "WHERE m.state='ENDED' AND p.reward_gold>0 AND m.match_id<>? AND gc.account_id=?"
        : "SELECT COALESCE(MAX(m.ended_at), 0) FROM minigame_player p "
            + "JOIN minigame_match m ON m.match_id=p.match_id "
            + "WHERE m.state='ENDED' AND p.reward_gold>0 AND m.match_id<>? AND p.character_id=?";
    return querySingleLong(conn, sql, excludeMatchId, byAccount ? accountId : charId);
  }

  private static long queryLastEscrowRedeemedAt(
      Connection conn, int charId, long accountId, long excludeMatchId) throws SQLException {
    boolean byAccount = accountId > 0L && hasTable(conn, "game_character");
    String sql = byAccount
        ? "SELECT COALESCE(MAX(e.resolved_at), 0) FROM l007_minigame_tile_escrow e "
            + "JOIN game_character gc ON gc.id=e.character_id "
            + "WHERE e.status='REDEEMED' AND e.match_id<>? AND gc.account_id=?"
        : "SELECT COALESCE(MAX(e.resolved_at), 0) FROM l007_minigame_tile_escrow e "
            + "WHERE e.status='REDEEMED' AND e.match_id<>? AND e.character_id=?";
    return querySingleLong(conn, sql, excludeMatchId, byAccount ? accountId : charId);
  }

  private static int queryDailyRewardedMatches(
      Connection conn, int charId, long accountId, long dayStart, long excludeMatchId)
      throws SQLException {
    Set<Long> rewardedMatches = new HashSet<>();
    collectDailyGoldMatches(conn, charId, accountId, dayStart, excludeMatchId, rewardedMatches);
    collectDailyEscrowMatches(conn, charId, accountId, dayStart, excludeMatchId, rewardedMatches);
    return rewardedMatches.size();
  }

  private static void collectDailyGoldMatches(
      Connection conn, int charId, long accountId, long dayStart,
      long excludeMatchId, Set<Long> out) throws SQLException {
    if (!hasTable(conn, "minigame_match") || !hasTable(conn, "minigame_player")) {
      return;
    }
    boolean byAccount = accountId > 0L && hasTable(conn, "game_character");
    String sql = byAccount
        ? "SELECT DISTINCT m.match_id FROM minigame_player p "
            + "JOIN minigame_match m ON m.match_id=p.match_id "
            + "JOIN game_character gc ON gc.id=p.character_id "
            + "WHERE m.state='ENDED' AND p.reward_gold>0 AND m.ended_at>=? "
            + "AND m.match_id<>? AND gc.account_id=?"
        : "SELECT DISTINCT m.match_id FROM minigame_player p "
            + "JOIN minigame_match m ON m.match_id=p.match_id "
            + "WHERE m.state='ENDED' AND p.reward_gold>0 AND m.ended_at>=? "
            + "AND m.match_id<>? AND p.character_id=?";
    collectMatchIds(conn, sql, dayStart, excludeMatchId, byAccount ? accountId : charId, out);
  }

  private static void collectDailyEscrowMatches(
      Connection conn, int charId, long accountId, long dayStart,
      long excludeMatchId, Set<Long> out) throws SQLException {
    boolean byAccount = accountId > 0L && hasTable(conn, "game_character");
    String sql = byAccount
        ? "SELECT DISTINCT e.match_id FROM l007_minigame_tile_escrow e "
            + "JOIN game_character gc ON gc.id=e.character_id "
            + "WHERE e.status='REDEEMED' AND e.resolved_at>=? AND e.match_id<>? AND gc.account_id=?"
        : "SELECT DISTINCT e.match_id FROM l007_minigame_tile_escrow e "
            + "WHERE e.status='REDEEMED' AND e.resolved_at>=? AND e.match_id<>? AND e.character_id=?";
    collectMatchIds(conn, sql, dayStart, excludeMatchId, byAccount ? accountId : charId, out);
  }

  private static void collectMatchIds(
      Connection conn, String sql, long dayStart, long excludeMatchId, long ownerKey,
      Set<Long> out) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, dayStart);
      ps.setLong(2, excludeMatchId);
      ps.setLong(3, ownerKey);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getLong(1));
        }
      }
    }
  }

  private static long querySingleLong(
      Connection conn, String sql, long param1, long param2) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param1);
      ps.setLong(2, param2);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }
}
