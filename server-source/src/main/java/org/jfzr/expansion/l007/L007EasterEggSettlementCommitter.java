// 【模块职责】将 L007 组队小游戏彩蛋结算以 SQLite 写事务原子落库，保证金币、复式总账、背包道具与 0x52B8 展示一致。
// 【上游入口与下游输出】由结算路径调用 settleAndCommit/settleAndCommitInConn；写 l007_easter_egg_settlement_ledger、game_character、economy_double_entry_journal 与 character_inventory。
// 【线程模型与不变量】ensureSchema 在事务外幂等建表；settleAndCommitInConn 必须在调用方写事务内运行；同 (match_id, character_id) 严格幂等不重复发奖。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更落库口径、金币上限或道具降级规则后运行 L007EasterEggSettlementAndBootstrapTest。
package org.jfzr.expansion.l007;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.ChestGrant;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.MatchSettlement;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.PlayerRunRecord;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.PlayerSettlement;
import org.jfzr.expansion.l007.L007MiniGameModeCatalog.ModeConfig;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.pvp.PartyMiniGameBroadcaster;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L007EasterEggSettlementCommitter {
  private static final Logger log = LoggerFactory.getLogger(L007EasterEggSettlementCommitter.class);

  public static final String LEDGER_TABLE = "l007_easter_egg_settlement_ledger";
  public static final String LEDGER_SOURCE = "minigame_easter_egg";
  public static final long GOLD_CAP = 2_147_483_647L;
  public static final String REJECT_GOLD_DEGRADED = "GOLD_CREDIT_DEGRADED";

  private static final String LEDGER_DDL =
      "CREATE TABLE IF NOT EXISTS l007_easter_egg_settlement_ledger ("
          + "match_id INTEGER NOT NULL,"
          + "character_id INTEGER NOT NULL,"
          + "business_day TEXT NOT NULL,"
          + "mode_code TEXT NOT NULL,"
          + "reward_gold INTEGER NOT NULL,"
          + "granted_item_id TEXT NOT NULL,"
          + "granted_item_count INTEGER NOT NULL,"
          + "reward_gated INTEGER NOT NULL,"
          + "gate_reject_reason TEXT NOT NULL,"
          + "settled_at INTEGER NOT NULL,"
          + "PRIMARY KEY (match_id, character_id))";

  public record CommittedMatchSettlement(
      long matchId,
      boolean newlyCommitted,
      MatchSettlement persistedSettlement,
      Map<Integer, List<P12StockSaveBridge.InventorySlotSync>> syncedSlotsByChar) {}

  private record LedgerRow(
      long rewardGold,
      String grantedItemId,
      int grantedItemCount,
      boolean rewardGated,
      String gateRejectReason) {}

  private record GoldCreditOutcome(long creditedGold, boolean degraded) {}

  private L007EasterEggSettlementCommitter() {}

  public static void ensureSchema(P12WaveStateDao dao) {
    if (dao == null || dao.database() == null) {
      throw new IllegalArgumentException("P12WaveStateDao and database are required");
    }
    try (Connection conn = dao.database().open()) {
      ensureSchema(conn);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to initialize " + LEDGER_TABLE + " schema", ex);
    }
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(LEDGER_DDL);
    }
  }

  public static CommittedMatchSettlement settleAndCommit(
      P12WaveStateDao dao, long matchId, ModeConfig mode, List<PlayerRunRecord> runs, long nowMs) {
    if (dao == null) {
      throw new IllegalArgumentException("P12WaveStateDao must not be null");
    }
    validateMatchId(matchId);
    ensureSchema(dao);
    return dao.runAtomic(
        true, conn -> settleAndCommitInConn(conn, matchId, mode, runs, nowMs));
  }

  public static CommittedMatchSettlement settleAndCommitInConn(
      Connection conn, long matchId, ModeConfig mode, List<PlayerRunRecord> runs, long nowMs)
      throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    validateMatchId(matchId);
    MatchSettlement computed = L007MiniGameEasterEggSettler.settle(mode, runs, nowMs);
    ensureSchema(conn);

    boolean anyNewlyCommitted = false;
    List<PlayerSettlement> persistedRows = new ArrayList<>(computed.rankings().size());
    Map<Integer, List<P12StockSaveBridge.InventorySlotSync>> syncedByChar = new LinkedHashMap<>();
    String businessDayStr = computed.businessDay().toString();

    for (PlayerSettlement row : computed.rankings()) {
      LedgerRow existing = findLedgerRow(conn, matchId, row.characterId());
      if (existing != null) {
        persistedRows.add(rebuildFromLedger(row, existing));
        continue;
      }
      anyNewlyCommitted = true;
      PlayerSettlement persisted = commitSinglePlayer(
          conn, matchId, businessDayStr, computed.mode().modeCode(), row, nowMs, syncedByChar);
      persistedRows.add(persisted);
    }

    MatchSettlement persistedSettlement = new MatchSettlement(
        computed.mode(),
        computed.businessDay(),
        computed.totalTeamScore(),
        computed.teamMilestoneReached(),
        List.copyOf(persistedRows));
    return new CommittedMatchSettlement(
        matchId, anyNewlyCommitted, persistedSettlement, Collections.unmodifiableMap(syncedByChar));
  }

  private static PlayerSettlement commitSinglePlayer(
      Connection conn,
      long matchId,
      String businessDayStr,
      String modeCode,
      PlayerSettlement row,
      long nowMs,
      Map<Integer, List<P12StockSaveBridge.InventorySlotSync>> syncedByChar)
      throws SQLException {
    if (row.rewardGated()) {
      insertLedgerRow(
          conn, matchId, row.characterId(), businessDayStr, modeCode,
          0L, "", 0, true, row.gateRejectReason(), nowMs);
      return row;
    }

    GoldCreditOutcome goldOut = creditGoldAndJournal(conn, matchId, row.characterId(), row.rewardGold());
    List<P12StockSaveBridge.InventorySlotSync> charSlots = new ArrayList<>();
    List<ChestGrant> grantedChests = grantChestsToInventory(
        conn, row.characterId(), row.easterEggChests(), charSlots);
    if (!charSlots.isEmpty()) {
      syncedByChar.put(row.characterId(), List.copyOf(charSlots));
    }

    String grantedItemId = grantedChests.isEmpty() ? "" : grantedChests.getFirst().itemId();
    int grantedItemCount = grantedChests.isEmpty() ? 0 : grantedChests.getFirst().count();
    String rejectReason = goldOut.degraded() ? REJECT_GOLD_DEGRADED : "";

    insertLedgerRow(
        conn, matchId, row.characterId(), businessDayStr, modeCode,
        goldOut.creditedGold(), grantedItemId, grantedItemCount, false, rejectReason, nowMs);

    return new PlayerSettlement(
        row.rank(),
        row.characterId(),
        row.actorSerial(),
        row.playerName(),
        row.finalScore(),
        row.finishTimeMs(),
        goldOut.creditedGold(),
        row.activityPoints(),
        row.perfectFinish(),
        List.copyOf(grantedChests),
        false,
        rejectReason);
  }

  private static GoldCreditOutcome creditGoldAndJournal(
      Connection conn, long matchId, int charId, long rewardGold) throws SQLException {
    if (rewardGold <= 0L) {
      return new GoldCreditOutcome(0L, false);
    }
    if (rewardGold > GOLD_CAP || !L007EscrowGateQueries.hasTable(conn, "game_character")) {
      return new GoldCreditOutcome(0L, true);
    }
    int updated = executeGoldCasUpdate(conn, charId, rewardGold);
    if (updated != 1) {
      log.warn("[l007-easter-egg] gold CAS skipped (missing char or cap) match={} char={} gold={}",
          matchId, charId, rewardGold);
      return new GoldCreditOutcome(0L, true);
    }
    long goldAfter = queryCharacterGold(conn, charId);
    String requestKey = "l007_easter_egg:" + matchId + ":" + charId;
    UnifiedGameLedgerRepository ledger =
        new UnifiedGameLedgerRepository(conn, PartyMiniGameBroadcaster.S2C_END, requestKey);
    ledger.grant(charId, LEDGER_SOURCE, "GOLD", 0L, rewardGold, goldAfter);
    return new GoldCreditOutcome(rewardGold, false);
  }

  private static int executeGoldCasUpdate(Connection conn, int charId, long rewardGold)
      throws SQLException {
    String sql = "UPDATE game_character SET gold = gold + ? WHERE id = ? AND gold + ? <= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, rewardGold);
      ps.setInt(2, charId);
      ps.setLong(3, rewardGold);
      ps.setLong(4, GOLD_CAP);
      return ps.executeUpdate();
    }
  }

  private static long queryCharacterGold(Connection conn, int charId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static List<ChestGrant> grantChestsToInventory(
      Connection conn,
      int charId,
      List<ChestGrant> plannedChests,
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots)
      throws SQLException {
    if (plannedChests == null || plannedChests.isEmpty()) {
      return List.of();
    }
    List<ChestGrant> granted = new ArrayList<>(plannedChests.size());
    for (ChestGrant chest : plannedChests) {
      if (tryGiveSingleChest(conn, charId, chest, syncedSlots)) {
        granted.add(chest);
      }
    }
    return granted;
  }

  private static boolean tryGiveSingleChest(
      Connection conn,
      int charId,
      ChestGrant chest,
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots)
      throws SQLException {
    if (chest == null || chest.count() <= 0 || !L007EscrowGateQueries.isItemUsable(conn, chest.itemId())) {
      return false;
    }
    try {
      List<FeatureDb.InventoryChange> changes =
          RewardInventory.give(conn, charId, chest.itemId(), chest.count());
      if (changes.isEmpty()) {
        return false;
      }
      for (FeatureDb.InventoryChange change : changes) {
        syncedSlots.add(new P12StockSaveBridge.InventorySlotSync(
            change.item().tab(), change.item().slot(), change.added()));
      }
      return true;
    } catch (RewardInventory.Full full) {
      log.warn("[l007-easter-egg] inventory full char={} item={} count={}",
          charId, chest.itemId(), chest.count());
      return false;
    } catch (SQLException sqlEx) {
      throw sqlEx;
    } catch (Exception ex) {
      log.warn("[l007-easter-egg] item grant failed char={} item={}: {}",
          charId, chest.itemId(), ex.getMessage());
      return false;
    }
  }

  private static LedgerRow findLedgerRow(Connection conn, long matchId, int charId)
      throws SQLException {
    String sql = "SELECT reward_gold, granted_item_id, granted_item_count, reward_gated, gate_reject_reason "
        + "FROM " + LEDGER_TABLE + " WHERE match_id = ? AND character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      ps.setInt(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new LedgerRow(
            rs.getLong(1),
            rs.getString(2),
            rs.getInt(3),
            rs.getInt(4) != 0,
            rs.getString(5));
      }
    }
  }

  private static void insertLedgerRow(
      Connection conn,
      long matchId,
      int charId,
      String businessDay,
      String modeCode,
      long rewardGold,
      String grantedItemId,
      int grantedItemCount,
      boolean rewardGated,
      String gateRejectReason,
      long settledAt)
      throws SQLException {
    String sql = "INSERT OR IGNORE INTO " + LEDGER_TABLE
        + " (match_id, character_id, business_day, mode_code, reward_gold,"
        + " granted_item_id, granted_item_count, reward_gated, gate_reject_reason, settled_at)"
        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      ps.setInt(2, charId);
      ps.setString(3, businessDay);
      ps.setString(4, modeCode);
      ps.setLong(5, rewardGold);
      ps.setString(6, grantedItemId == null ? "" : grantedItemId);
      ps.setInt(7, Math.max(0, grantedItemCount));
      ps.setInt(8, rewardGated ? 1 : 0);
      ps.setString(9, gateRejectReason == null ? "" : gateRejectReason);
      ps.setLong(10, settledAt);
      ps.executeUpdate();
    }
  }

  private static PlayerSettlement rebuildFromLedger(PlayerSettlement computed, LedgerRow ledger) {
    List<ChestGrant> chests = List.of();
    if (ledger.grantedItemCount() > 0 && ledger.grantedItemId() != null && !ledger.grantedItemId().isBlank()) {
      String reason = computed.easterEggChests().isEmpty()
          ? "PERSISTED"
          : computed.easterEggChests().getFirst().reason();
      chests = List.of(new ChestGrant(ledger.grantedItemId(), ledger.grantedItemCount(), reason));
    }
    return new PlayerSettlement(
        computed.rank(),
        computed.characterId(),
        computed.actorSerial(),
        computed.playerName(),
        computed.finalScore(),
        computed.finishTimeMs(),
        ledger.rewardGold(),
        ledger.rewardGated() ? 0 : computed.activityPoints(),
        computed.perfectFinish(),
        chests,
        ledger.rewardGated(),
        ledger.gateRejectReason() == null ? "" : ledger.gateRejectReason());
  }

  private static void validateMatchId(long matchId) {
    if (matchId <= 0L) {
      throw new IllegalArgumentException("matchId must be positive: " + matchId);
    }
  }
}
