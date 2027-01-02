// 【模块职责】同一场组队小游戏的排名、金币和格子道具只在同一结算事务发放一次。
// 【上游入口与下游输出】主动结算和计时器共同调用 settle；离队或无手动回合可走无奖励关闭。
// 【线程模型与不变量】先验证结束条件，再按历史账本限额；金币、库存与名次在原连接提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】对照正常对局、重复结算与跨日限额，核查重开 SQLite 后的表和有序奖励。
package org.jfzr.pvp;

import static org.jfzr.pvp.PartyMiniGameService.DAILY_REWARD_MATCH_LIMIT;
import static org.jfzr.pvp.PartyMiniGameService.MAX_TILE_STONES_PER_MATCH;
import static org.jfzr.pvp.PartyMiniGameService.MINIGAME_REWARD_COOLDOWN_MS;
import static org.jfzr.pvp.PartyMiniGameService.MIN_PLAYERS;
import static org.jfzr.pvp.PartyMiniGameService.MIN_REWARD_DURATION_MS;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.pvp.PartyMiniGameService.EndStageResult;
import org.jfzr.pvp.PartyMiniGameService.PlayerFinalRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class PartyMiniGameSettlement {
  private static final Logger log = LoggerFactory.getLogger(PartyMiniGameService.class);
  private static final String TILE_REWARD_ITEM_ID = "Event_Bind_EnhanceStone";
  private static final long DAY_MS = 86_400_000L;

  private PartyMiniGameSettlement() {}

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

  static EndStageResult settle(
      Connection conn, long matchId, int actorId, long nowMillis) throws SQLException {
    PartyMiniGameSchema.ensure(conn);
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
    boolean reachedMaxRounds = snap.currentTurn() >= snap.maxRounds();
    boolean timedOut = snap.startedAt() > 0L
        && (nowMillis - snap.startedAt()) >= snap.limitSec() * 1000L;
    boolean anyGoal = ordered.stream().anyMatch(row -> row.lapTimeMs() > 0L);
    boolean allGoals = ordered.stream().allMatch(row -> row.lapTimeMs() > 0L);
    boolean hostOrInternalGoalEnd = anyGoal && (actorId == 0 || actorId == snap.hostId());
    if (!reachedMaxRounds && !timedOut && !allGoals && !hostOrInternalGoalEnd) {
      throw new BusinessRejectionException("MiniGame completion condition not met: " + matchId);
    }
    int manualActionCount = queryManualActionCount(conn, matchId);
    if (manualActionCount == 0 && (timedOut || reachedMaxRounds)) {
      List<PlayerFinalRow> zeroRows = ordered.stream()
          .map(r -> new PlayerFinalRow(
              r.rank(), r.characterId(), r.playerName(), r.score(), r.lapTimeMs(), 0L, 0))
          .toList();
      updatePlayerSettlementRows(conn, matchId, zeroRows, nowMillis, false);
      closeWithoutRewards(conn, matchId, nowMillis);
      return new EndStageResult(matchId, true, zeroRows, Map.of());
    }
    List<PlayerFinalRow> cappedRows = applyRewardCaps(conn, ordered, snap.startedAt(), nowMillis);
    SettlementOutcome settled = settleMatchRows(conn, matchId, cappedRows, nowMillis);
    return new EndStageResult(matchId, true, settled.rankings(), settled.syncedByCharacter());
  }

  private record SettlementOutcome(
      List<PlayerFinalRow> rankings,
      Map<Integer, List<P12StockSaveBridge.InventorySlotSync>> syncedByCharacter) {}
  private static int queryManualActionCount(Connection conn, long matchId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COUNT(*) FROM minigame_round_log WHERE match_id=? AND is_auto_timeout=0")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static List<PlayerFinalRow> applyRewardCaps(
      Connection conn, List<PlayerFinalRow> ordered, long startedAt, long nowMillis)
      throws SQLException {
    long[] accountIds = new long[ordered.size()];
    Set<Long> seenAccounts = new HashSet<>();
    boolean hasSameAccountPlayers = false;
    for (int i = 0; i < ordered.size(); i++) {
      long accountId = PvpMatchmakingStore.resolveAccountId(conn, ordered.get(i).characterId());
      accountIds[i] = accountId;
      if (accountId > 0L && !seenAccounts.add(accountId)) {
        hasSameAccountPlayers = true;
      }
    }
    long matchDurationMs = startedAt > 0L ? nowMillis - startedAt : MIN_REWARD_DURATION_MS;
    List<PlayerFinalRow> capped = new ArrayList<>(ordered.size());
    for (int i = 0; i < ordered.size(); i++) {
      PlayerFinalRow row = ordered.get(i);
      boolean eligible = !hasSameAccountPlayers
          && (row.rewardGold() > 0L || row.tileStones() > 0)
          && isEligibleForMatchReward(
              conn, row.characterId(), accountIds[i], matchDurationMs, nowMillis);
      long gold = eligible ? row.rewardGold() : 0L;
      int stones = eligible ? Math.min(MAX_TILE_STONES_PER_MATCH, Math.max(0, row.tileStones())) : 0;
      capped.add(new PlayerFinalRow(
          row.rank(), row.characterId(), row.playerName(), row.score(), row.lapTimeMs(), gold, stones));
    }
    return capped;
  }

  private static boolean isEligibleForMatchReward(
      Connection conn, int characterId, long accountId, long matchDurationMs, long nowMillis)
      throws SQLException {
    if (matchDurationMs < MIN_REWARD_DURATION_MS) {
      return false;
    }
    long dayStart = nowMillis - Math.floorMod(nowMillis, DAY_MS);
    String identityJoin = "";
    String ownerColumn = "p.character_id";
    long owner = characterId;
    if (accountId > 0L) {
      identityJoin = "JOIN game_character gc ON gc.id=p.character_id ";
      ownerColumn = "gc.account_id";
      owner = accountId;
    }
    String sql = "SELECT COALESCE(MAX(m.ended_at),0), COUNT(CASE WHEN m.ended_at>=? THEN 1 END) "
        + "FROM minigame_player p JOIN minigame_match m ON m.match_id=p.match_id "
        + identityJoin + "WHERE m.state='ENDED' AND (p.reward_gold>0 OR p.granted_tile_stones>0) "
        + "AND " + ownerColumn + "=?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, dayStart);
      query.setLong(2, owner);
      try (ResultSet rewardHistory = query.executeQuery()) {
        rewardHistory.next(); // An aggregate without GROUP BY always returns one row.
        long lastEndedAt = rewardHistory.getLong(1);
        if (lastEndedAt > 0L && nowMillis - lastEndedAt < MINIGAME_REWARD_COOLDOWN_MS) {
          return false;
        }
        return rewardHistory.getInt(2) < DAILY_REWARD_MATCH_LIMIT;
      }
    }
  }

  private static SettlementOutcome settleMatchRows(
      Connection conn, long matchId, List<PlayerFinalRow> ordered, long nowMillis)
      throws SQLException {
    SettlementOutcome outcome = updatePlayerSettlementRows(conn, matchId, ordered, nowMillis, true);
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_match SET state='ENDED', reward_granted=1, ended_at=? WHERE match_id=?")) {
      up.setLong(1, nowMillis);
      up.setLong(2, matchId);
      up.executeUpdate();
    }
    return outcome;
  }

  private static SettlementOutcome updatePlayerSettlementRows(
      Connection conn, long matchId, List<PlayerFinalRow> ordered, long nowMillis,
      boolean creditWallets) throws SQLException {
    List<PlayerFinalRow> finalRows = new ArrayList<>(ordered.size());
    Map<Integer, List<P12StockSaveBridge.InventorySlotSync>> syncedByChar = new LinkedHashMap<>();
    for (PlayerFinalRow row : ordered) {
      List<P12StockSaveBridge.InventorySlotSync> slots = creditWallets && row.tileStones() > 0
          ? grantSettledTileStones(conn, matchId, row.characterId(), row.tileStones())
          : List.of();
      int grantedStones = slots.isEmpty() ? 0 : row.tileStones();
      if (!slots.isEmpty()) {
        syncedByChar.put(row.characterId(), slots);
      }
      persistPlayerSettlementRow(conn, matchId, row, grantedStones, nowMillis);
      if (creditWallets && row.rewardGold() > 0L) {
        PvpMatchStore.creditWalletIfPresent(conn, row.characterId(), row.rewardGold(), 0L);
      }
      finalRows.add(new PlayerFinalRow(
          row.rank(), row.characterId(), row.playerName(), row.score(), row.lapTimeMs(),
          row.rewardGold(), grantedStones));
    }
    return new SettlementOutcome(List.copyOf(finalRows), Map.copyOf(syncedByChar));
  }

  private static void persistPlayerSettlementRow(
      Connection conn, long matchId, PlayerFinalRow row, int grantedStones, long nowMillis)
      throws SQLException {
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_player SET rank_order=?, reward_gold=?, pending_tile_stones=0, "
            + "granted_tile_stones=?, reward_claimed=1, updated_at=? "
            + "WHERE match_id=? AND character_id=?")) {
      up.setInt(1, row.rank());
      up.setLong(2, row.rewardGold());
      up.setInt(3, grantedStones);
      up.setLong(4, nowMillis);
      up.setLong(5, matchId);
      up.setInt(6, row.characterId());
      up.executeUpdate();
    }
  }

  private static List<P12StockSaveBridge.InventorySlotSync> grantSettledTileStones(
      Connection conn, long matchId, int characterId, int stones) throws SQLException {
    if (stones <= 0 || !usableTileReward(conn, TILE_REWARD_ITEM_ID)) {
      return List.of();
    }
    try {
      List<FeatureDb.InventoryChange> changes =
          RewardInventory.give(conn, characterId, TILE_REWARD_ITEM_ID, stones);
      if (changes.isEmpty()) {
        return List.of();
      }
      List<P12StockSaveBridge.InventorySlotSync> slots = new ArrayList<>(changes.size());
      for (FeatureDb.InventoryChange change : changes) {
        slots.add(new P12StockSaveBridge.InventorySlotSync(
            change.item().tab(), change.item().slot(), change.added()));
      }
      return List.copyOf(slots);
    } catch (RewardInventory.Full full) {
      log.warn("[minigame] settled tile reward skipped (inventory full) match={} char={} stones={}",
          matchId, characterId, stones);
      return List.of();
    } catch (SQLException sqlEx) {
      throw sqlEx;
    } catch (Exception ex) {
      log.warn("[minigame] settled tile reward skipped match={} char={} stones={}: {}",
          matchId, characterId, stones, ex.getMessage());
      return List.of();
    }
  }

  private static List<PlayerFinalRow> loadRankedPlayers(
      Connection conn, long matchId, boolean computeRewards) throws SQLException {
    String sql = "SELECT p.character_id, p.player_name, p.score, p.lap_time_ms, p.reward_gold, "
        + "p.pending_tile_stones, p.granted_tile_stones, "
        + "(SELECT COUNT(*) FROM minigame_round_log r "
        + "WHERE r.match_id=p.match_id AND r.character_id=p.character_id AND r.is_auto_timeout=0) AS action_count "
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
          int actionCount = rs.getInt(8);
          long reward = rs.getLong(5);
          int stones = Math.max(0, rs.getInt(7));
          if (computeRewards) {
            boolean inactive = actionCount == 0 && score == 0;
            reward = inactive ? 0L : rewardForRank(rank, score);
            stones = inactive ? 0 : Math.min(MAX_TILE_STONES_PER_MATCH, Math.max(0, rs.getInt(6)));
          }
          out.add(new PlayerFinalRow(
              rank++, rs.getInt(1), rs.getString(2), score, rs.getLong(4), reward, stones));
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

  static void closeWithoutRewards(Connection conn, long matchId, long now) throws SQLException {
    try (PreparedStatement clear = conn.prepareStatement(
        "UPDATE minigame_player SET pending_tile_stones=0, updated_at=? WHERE match_id=?")) {
      clear.setLong(1, now);
      clear.setLong(2, matchId);
      clear.executeUpdate();
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_match SET state='ENDED', reward_granted=1, ended_at=? WHERE match_id=?")) {
      up.setLong(1, now);
      up.setLong(2, matchId);
      up.executeUpdate();
    }
  }

  static boolean usableTileReward(Connection conn, String itemId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "ItemInfo")
        || !PvpMatchService.hasTable(conn, "inventory_tab_map")
        || !PvpMatchService.hasTable(conn, "character_inventory")) {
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
}
