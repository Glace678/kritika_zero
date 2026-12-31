// 【模块职责】管理组队小游戏格子道具的托管暂存、真实 0x76AE 载荷构建与结算期原子兑现/作废状态机。
// 【上游入口与下游输出】L007ActionAntiCheatShield 与 PartyMiniGameService 调用；读写 l007_minigame_tile_escrow 并通过 RewardInventory 兑现入包。
// 【线程模型与不变量】所有状态变更须在调用方 SQLite 事务内执行；未满 10s、started_at<=0、同账号、60s 冷却或超日上限一律作废且 0 入包，彻底禁止虚假 Gold 广播。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更托管表、时长守卫或兑现门控后运行 L007MiniGameAntiCheatTest 与 server-source/build.py。
package org.jfzr.expansion.l007;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PartyMiniGameBroadcaster;
import org.jfzr.pvp.PartyMiniGameService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L007TileRewardEscrow {
  private static final Logger log = LoggerFactory.getLogger(L007TileRewardEscrow.class);

  public static final String STATUS_PENDING = "PENDING";
  public static final String STATUS_REDEEMED = "REDEEMED";
  public static final String STATUS_VOIDED = "VOIDED";
  public static final String ENHANCE_STONE_ITEM_ID = "Event_Bind_EnhanceStone";
  public static final long MIN_REWARD_DURATION_MS = PartyMiniGameService.MIN_REWARD_DURATION_MS;
  public static final long REWARD_COOLDOWN_MS = PartyMiniGameService.MINIGAME_REWARD_COOLDOWN_MS;
  public static final int DAILY_REWARD_MATCH_LIMIT = PartyMiniGameService.DAILY_REWARD_MATCH_LIMIT;
  public static final int MAX_TILE_STONES_PER_MATCH = PartyMiniGameService.MAX_TILE_STONES_PER_MATCH;

  public record TileRewardSpec(String itemId, int count) {}

  public record EscrowEntry(
      long escrowId, long matchId, int characterId, int tilePos, String itemId, int count) {}

  public record StageResult(boolean staged, EscrowEntry entry, Packet tileRewardPacket) {
    public static final StageResult NONE = new StageResult(false, null, null);
  }

  public record RedeemedItem(int characterId, String itemId, int count) {}

  public record SettlementOutcome(
      long matchId,
      boolean eligibleDuration,
      long matchDurationMs,
      int redeemedEntries,
      int voidedEntries,
      List<RedeemedItem> redeemedItems,
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots) {}

  private static final Map<Integer, TileRewardSpec> VALID_TILE_REWARDS = Map.of(
      0, new TileRewardSpec(ENHANCE_STONE_ITEM_ID, 1),
      6, new TileRewardSpec(ENHANCE_STONE_ITEM_ID, 1),
      12, new TileRewardSpec(ENHANCE_STONE_ITEM_ID, 1),
      18, new TileRewardSpec(ENHANCE_STONE_ITEM_ID, 1));

  private static final String ESCROW_DDL =
      "CREATE TABLE IF NOT EXISTS l007_minigame_tile_escrow ("
          + "escrow_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "match_id INTEGER NOT NULL,"
          + "character_id INTEGER NOT NULL,"
          + "tile_pos INTEGER NOT NULL,"
          + "item_id TEXT NOT NULL,"
          + "count INTEGER NOT NULL CHECK (count > 0),"
          + "status TEXT NOT NULL DEFAULT 'PENDING',"
          + "created_at INTEGER NOT NULL,"
          + "resolved_at INTEGER NOT NULL DEFAULT 0)";

  private static final String ESCROW_IDX_DDL =
      "CREATE INDEX IF NOT EXISTS idx_l007_tile_escrow_match_char_status "
          + "ON l007_minigame_tile_escrow(match_id, character_id, status)";

  private L007TileRewardEscrow() {}

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(ESCROW_DDL);
      stmt.execute(ESCROW_IDX_DDL);
    }
  }

  public static TileRewardSpec lookupTileReward(int tilePos) {
    return VALID_TILE_REWARDS.get(tilePos);
  }

  public static long computeMatchDurationMs(long startedAt, long nowMillis) {
    if (startedAt <= 0L || nowMillis <= startedAt) {
      return 0L;
    }
    return nowMillis - startedAt;
  }

  public static boolean isDurationEligible(long startedAt, long nowMillis) {
    return computeMatchDurationMs(startedAt, nowMillis) >= MIN_REWARD_DURATION_MS;
  }

  public static StageResult stageTileReward(
      P12WaveStateDao dao, long matchId, int characterId, int actorSerial,
      int tilePos, boolean timedOut, long nowMillis) {
    if (dao == null || matchId <= 0L || characterId <= 0 || timedOut) {
      return StageResult.NONE;
    }
    if (lookupTileReward(tilePos) == null) {
      return StageResult.NONE;
    }
    return dao.runAtomic(true, conn ->
        stageTileRewardInConn(conn, matchId, characterId, actorSerial, tilePos, false, nowMillis));
  }

  public static StageResult stageTileRewardInConn(
      Connection conn, long matchId, int characterId, int actorSerial,
      int tilePos, boolean timedOut, long nowMillis) throws SQLException {
    if (conn == null || matchId <= 0L || characterId <= 0 || timedOut) {
      return StageResult.NONE;
    }
    TileRewardSpec spec = lookupTileReward(tilePos);
    if (spec == null || spec.count() <= 0) {
      return StageResult.NONE;
    }
    ensureSchema(conn);
    int allowedCount = computeAllowedStageCount(conn, matchId, characterId, spec);
    if (allowedCount <= 0) {
      return StageResult.NONE;
    }
    TileRewardSpec clampedSpec = new TileRewardSpec(spec.itemId(), allowedCount);
    long escrowId = insertPendingEntry(conn, matchId, characterId, tilePos, clampedSpec, nowMillis);
    EscrowEntry entry = new EscrowEntry(
        escrowId, matchId, characterId, tilePos, clampedSpec.itemId(), clampedSpec.count());
    int serial = actorSerial > 0 ? actorSerial : characterId;
    Packet packet = buildTruthfulTileRewardPacket(serial, entry);
    return new StageResult(true, entry, packet);
  }

  private static int computeAllowedStageCount(
      Connection conn, long matchId, int characterId, TileRewardSpec spec) throws SQLException {
    if (!ENHANCE_STONE_ITEM_ID.equals(spec.itemId())) {
      return spec.count();
    }
    int escrowUsed = queryMatchItemCount(conn, matchId, characterId, spec.itemId(), true);
    int mainlineGranted = L007EscrowGateQueries.queryGrantedTileStones(conn, matchId, characterId);
    int remaining = Math.max(0, MAX_TILE_STONES_PER_MATCH - escrowUsed - mainlineGranted);
    return Math.min(spec.count(), remaining);
  }

  public static Packet buildTruthfulTileRewardPacket(int actorSerial, EscrowEntry entry) {
    if (entry == null || entry.itemId() == null || entry.itemId().isBlank() || entry.count() <= 0) {
      return null;
    }
    return PartyMiniGameBroadcaster.encodeTileReward(
        actorSerial, entry.itemId(), entry.count(), entry.tilePos());
  }

  public static int voidForPlayer(
      P12WaveStateDao dao, long matchId, int characterId, long nowMillis) {
    if (dao == null || matchId <= 0L || characterId <= 0) {
      return 0;
    }
    return dao.runAtomic(true, conn -> voidForPlayerInConn(conn, matchId, characterId, nowMillis));
  }

  public static int voidForPlayerInConn(
      Connection conn, long matchId, int characterId, long nowMillis) throws SQLException {
    ensureSchema(conn);
    String sql = "UPDATE l007_minigame_tile_escrow SET status=?, resolved_at=? "
        + "WHERE match_id=? AND character_id=? AND status=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, STATUS_VOIDED);
      ps.setLong(2, nowMillis);
      ps.setLong(3, matchId);
      ps.setInt(4, characterId);
      ps.setString(5, STATUS_PENDING);
      return ps.executeUpdate();
    }
  }

  public static int voidForMatch(P12WaveStateDao dao, long matchId, long nowMillis) {
    if (dao == null || matchId <= 0L) {
      return 0;
    }
    return dao.runAtomic(true, conn -> voidForMatchInConn(conn, matchId, nowMillis));
  }

  public static int voidForMatchInConn(
      Connection conn, long matchId, long nowMillis) throws SQLException {
    ensureSchema(conn);
    String sql = "UPDATE l007_minigame_tile_escrow SET status=?, resolved_at=? "
        + "WHERE match_id=? AND status=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, STATUS_VOIDED);
      ps.setLong(2, nowMillis);
      ps.setLong(3, matchId);
      ps.setString(4, STATUS_PENDING);
      return ps.executeUpdate();
    }
  }

  public static SettlementOutcome settleAndRedeem(
      P12WaveStateDao dao, long matchId, List<Integer> participantIds,
      long startedAt, long nowMillis) {
    if (dao == null || matchId <= 0L) {
      return new SettlementOutcome(matchId, false, 0L, 0, 0, List.of(), List.of());
    }
    return dao.runAtomic(true, conn ->
        settleAndRedeemInConn(conn, matchId, participantIds, startedAt, nowMillis));
  }

  public static SettlementOutcome settleAndRedeemInConn(
      Connection conn, long matchId, List<Integer> participantIds,
      long startedAt, long nowMillis) throws SQLException {
    ensureSchema(conn);
    long durationMs = computeMatchDurationMs(startedAt, nowMillis);
    boolean durationOk = durationMs >= MIN_REWARD_DURATION_MS;
    List<Integer> players = participantIds == null ? List.of() : participantIds;
    if (!durationOk || players.isEmpty()
        || L007EscrowGateQueries.hasSameAccountPlayers(conn, players)) {
      int voided = voidForMatchInConn(conn, matchId, nowMillis);
      return new SettlementOutcome(matchId, durationOk, durationMs, 0, voided, List.of(), List.of());
    }
    return redeemEligiblePlayers(conn, matchId, players, durationMs, nowMillis);
  }

  private static SettlementOutcome redeemEligiblePlayers(
      Connection conn, long matchId, List<Integer> players, long durationMs, long nowMillis)
      throws SQLException {
    int redeemedCount = 0;
    int voidedCount = 0;
    List<RedeemedItem> redeemedItems = new ArrayList<>();
    List<P12StockSaveBridge.InventorySlotSync> syncedSlots = new ArrayList<>();
    for (int charId : players) {
      List<EscrowEntry> pending = loadPendingEntries(conn, matchId, charId);
      if (pending.isEmpty()) {
        continue;
      }
      if (!L007EscrowGateQueries.hasManualActionEligibility(conn, matchId, charId)
          || !L007EscrowGateQueries.isPlayerGateEligible(conn, charId, matchId, nowMillis)) {
        voidedCount += voidForPlayerInConn(conn, matchId, charId, nowMillis);
        continue;
      }
      int granted = grantPendingToInventory(
          conn, matchId, charId, pending, nowMillis, redeemedItems, syncedSlots);
      redeemedCount += granted;
      voidedCount += (pending.size() - granted);
    }
    return new SettlementOutcome(
        matchId, true, durationMs, redeemedCount, voidedCount,
        List.copyOf(redeemedItems), List.copyOf(syncedSlots));
  }

  private static int grantPendingToInventory(
      Connection conn, long matchId, int charId, List<EscrowEntry> pending, long nowMillis,
      List<RedeemedItem> redeemedItems, List<P12StockSaveBridge.InventorySlotSync> syncedSlots)
      throws SQLException {
    Map<String, List<EscrowEntry>> byItem = new LinkedHashMap<>();
    for (EscrowEntry entry : pending) {
      byItem.computeIfAbsent(entry.itemId(), ignored -> new ArrayList<>()).add(entry);
    }
    int redeemedEntries = 0;
    for (Map.Entry<String, List<EscrowEntry>> group : byItem.entrySet()) {
      redeemedEntries += redeemItemGroup(
          conn, matchId, charId, group.getKey(), group.getValue(),
          nowMillis, redeemedItems, syncedSlots);
    }
    return redeemedEntries;
  }

  private static int redeemItemGroup(
      Connection conn, long matchId, int charId, String itemId, List<EscrowEntry> entries,
      long nowMillis, List<RedeemedItem> redeemedItems,
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots) throws SQLException {
    int totalCount = sumCounts(entries);
    int toGrant = computeNetGrantCount(conn, matchId, charId, itemId, totalCount);
    if (toGrant <= 0 || !tryGiveItem(conn, charId, itemId, toGrant, syncedSlots)) {
      markEntriesStatus(conn, entries, STATUS_VOIDED, nowMillis);
      return 0;
    }
    redeemedItems.add(new RedeemedItem(charId, itemId, toGrant));
    return markSettledEntries(conn, entries, toGrant, nowMillis);
  }

  private static int computeNetGrantCount(
      Connection conn, long matchId, int charId, String itemId, int pendingCount)
      throws SQLException {
    if (!ENHANCE_STONE_ITEM_ID.equals(itemId)) {
      return Math.max(0, pendingCount);
    }
    int alreadyMainline = L007EscrowGateQueries.queryGrantedTileStones(conn, matchId, charId);
    int alreadyEscrow = queryMatchItemCount(conn, matchId, charId, itemId, false);
    int cappedPending = Math.min(MAX_TILE_STONES_PER_MATCH, Math.max(0, pendingCount));
    return Math.max(0, cappedPending - (alreadyMainline + alreadyEscrow));
  }

  private static int markSettledEntries(
      Connection conn, List<EscrowEntry> entries, int grantedCount, long nowMillis)
      throws SQLException {
    List<EscrowEntry> redeemed = new ArrayList<>();
    List<EscrowEntry> voided = new ArrayList<>();
    int remaining = grantedCount;
    for (EscrowEntry entry : entries) {
      if (remaining > 0) {
        redeemed.add(entry);
        remaining -= entry.count();
      } else {
        voided.add(entry);
      }
    }
    if (!redeemed.isEmpty()) {
      markEntriesStatus(conn, redeemed, STATUS_REDEEMED, nowMillis);
    }
    if (!voided.isEmpty()) {
      markEntriesStatus(conn, voided, STATUS_VOIDED, nowMillis);
    }
    return redeemed.size();
  }

  private static int queryMatchItemCount(
      Connection conn, long matchId, int characterId, String itemId, boolean includePending)
      throws SQLException {
    String sql = includePending
        ? "SELECT COALESCE(SUM(count), 0) FROM l007_minigame_tile_escrow "
            + "WHERE match_id=? AND character_id=? AND item_id=? AND status IN ('PENDING','REDEEMED')"
        : "SELECT COALESCE(SUM(count), 0) FROM l007_minigame_tile_escrow "
            + "WHERE match_id=? AND character_id=? AND item_id=? AND status='REDEEMED'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      ps.setString(3, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
      }
    }
  }

  private static boolean tryGiveItem(
      Connection conn, int charId, String itemId, int count,
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots) throws SQLException {
    if (count <= 0 || !L007EscrowGateQueries.isItemUsable(conn, itemId)) {
      return false;
    }
    try {
      List<FeatureDb.InventoryChange> changes = RewardInventory.give(conn, charId, itemId, count);
      if (changes.isEmpty()) {
        return false;
      }
      for (FeatureDb.InventoryChange change : changes) {
        syncedSlots.add(new P12StockSaveBridge.InventorySlotSync(
            change.item().tab(), change.item().slot(), change.added()));
      }
      return true;
    } catch (RewardInventory.Full full) {
      log.warn("[l007-escrow] inventory full char={} item={} count={}", charId, itemId, count);
      return false;
    } catch (SQLException sqlEx) {
      throw sqlEx;
    } catch (Exception ex) {
      log.warn("[l007-escrow] grant failed char={} item={}: {}", charId, itemId, ex.getMessage());
      return false;
    }
  }

  private static long insertPendingEntry(
      Connection conn, long matchId, int characterId, int tilePos,
      TileRewardSpec spec, long nowMillis) throws SQLException {
    String sql = "INSERT INTO l007_minigame_tile_escrow "
        + "(match_id, character_id, tile_pos, item_id, count, status, created_at, resolved_at) "
        + "VALUES (?, ?, ?, ?, ?, ?, ?, 0)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      ps.setInt(3, tilePos);
      ps.setString(4, spec.itemId());
      ps.setInt(5, spec.count());
      ps.setString(6, STATUS_PENDING);
      ps.setLong(7, nowMillis);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  private static List<EscrowEntry> loadPendingEntries(
      Connection conn, long matchId, int characterId) throws SQLException {
    String sql = "SELECT escrow_id, tile_pos, item_id, count FROM l007_minigame_tile_escrow "
        + "WHERE match_id=? AND character_id=? AND status=? ORDER BY escrow_id ASC";
    List<EscrowEntry> list = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      ps.setString(3, STATUS_PENDING);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          list.add(new EscrowEntry(
              rs.getLong(1), matchId, characterId, rs.getInt(2), rs.getString(3), rs.getInt(4)));
        }
      }
    }
    return list;
  }

  private static void markEntriesStatus(
      Connection conn, List<EscrowEntry> entries, String status, long nowMillis)
      throws SQLException {
    String sql = "UPDATE l007_minigame_tile_escrow SET status=?, resolved_at=? "
        + "WHERE escrow_id=? AND status=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (EscrowEntry entry : entries) {
        ps.setString(1, status);
        ps.setLong(2, nowMillis);
        ps.setLong(3, entry.escrowId());
        ps.setString(4, STATUS_PENDING);
        ps.executeUpdate();
      }
    }
  }

  private static int sumCounts(List<EscrowEntry> entries) {
    int total = 0;
    for (EscrowEntry entry : entries) {
      total += entry.count();
    }
    return total;
  }
}
