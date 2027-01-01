/* 【模块职责】提供奇雷诺斯宠物喂养与进化的事务内单调窗口复核、缺背包表 fail-closed 断言、按需最小扣卡计算与只读查询守卫。
 * 【上游入口与下游输出】供 P12KriPetEventService 事务内外单行挂载调用，依托 P12EventConfigStore、L086_InTxClockWindowGuard 与 RewardInventory。
 * 【线程模型与不变量】全静态无状态纯函数与事务内复用连接校验；只读查询走 runAtomic(false) 且绝不建表；异常一律抛 BusinessRejectionException 触发整单回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改扣卡钳制、窗口复核或错误码映射后，运行 python3 server-source/build.py 与 L086_KriPetEventRaceTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12KriPetEventService;
import org.jfzr.feature.P12KriPetEventService.GrowthState;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.redteam.guards.L086_InTxClockWindowGuard.TxClockSnapshot;

/**
 * Fail-closed feeding, in-transaction event window, capped card consumption, and read-only lookup
 * guard capsule for {@link P12KriPetEventService}.
 */
public final class L086_KriPetEventGuard {
  public static final String TABLE_CHARACTER_INVENTORY = "character_inventory";
  public static final String TABLE_KRIPET_GROWTH = "p12_kripet_growth";
  public static final String TABLE_EVENT_PROGRESS = "p12_event_progress";

  private static final String SQL_SELECT_GROWTH =
      "SELECT stage, exp, max_exp FROM p12_kripet_growth WHERE character_id = ? AND pet_index = ?";
  private static final String SQL_UPSERT_GROWTH =
      "INSERT INTO p12_kripet_growth (character_id, pet_index, stage, exp, max_exp, updated_at) "
          + "VALUES (?, ?, ?, ?, ?, ?) "
          + "ON CONFLICT(character_id, pet_index) DO UPDATE SET "
          + "stage = excluded.stage, exp = excluded.exp, max_exp = excluded.max_exp, "
          + "updated_at = excluded.updated_at";
  private static final String SQL_INSERT_EVOLVE_PROGRESS =
      "INSERT INTO p12_event_progress (character_id, event_key, progress_value, updated_at) "
          + "VALUES (?, ?, 1, ?) ON CONFLICT(character_id, event_key) DO NOTHING";

  /** Computed minimal card consumption and resulting capped experience for a feed operation. */
  public record FeedPlan(int effectiveCardCount, int cappedExp, int remainingExpBefore) {}

  /** Outcome of a guarded in-transaction feed operation. */
  public record GuardedFeedResult(
      GrowthState state, int consumedCards, List<InventorySlotSync> syncedSlots) {}

  /** Outcome of a guarded in-transaction evolution operation. */
  public record GuardedEvolveResult(
      GrowthState state, int grantedRewardCount, List<InventorySlotSync> syncedSlots) {}

  private record StackRow(long rowId, int stackCount, int tab, int slotIndex) {}

  private L086_KriPetEventGuard() {}

  /** Re-verifies {@code kripet_event} inside the active write transaction using UTC monotonic clock. */
  public static long requireEventActiveInTx(Connection connection, AtomicInteger rejectCode)
      throws SQLException {
    return requireEventActiveInTx(connection, Clock.systemUTC(), rejectCode);
  }

  /** Re-verifies {@code kripet_event} in-tx via monotonic clock snapshot; returns monotonic millis. */
  public static long requireEventActiveInTx(
      Connection connection, Clock clock, AtomicInteger rejectCode) throws SQLException {
    TxClockSnapshot snapshot = L086_InTxClockWindowGuard.captureInTx(clock);
    requireEventActiveInTx(
        connection, P12KriPetEventService.EVENT_KEY, snapshot.monotonicNowMillis(), rejectCode);
    return snapshot.monotonicNowMillis();
  }

  /** Atomically verifies {@code eventKey} is active in-tx at {@code monotonicNowMillis}. */
  public static void requireEventActiveInTx(
      Connection connection, String eventKey, long monotonicNowMillis, AtomicInteger rejectCode)
      throws SQLException {
    if (connection == null
        || !P12EventConfigStore.isEventActiveInTx(connection, eventKey, monotonicNowMillis)) {
      setRejectCode(rejectCode, P12KriPetEventService.RESULT_EVENT_INACTIVE);
      throw new BusinessRejectionException("kripet event inactive inside transaction: " + eventKey);
    }
  }

  /** Fail-closed assertion requiring {@code character_inventory} to exist before feeding (N5 fix). */
  public static void requireInventoryTableInTx(Connection connection, AtomicInteger rejectCode)
      throws SQLException {
    if (connection == null || !TradeModels.tableExists(connection, TABLE_CHARACTER_INVENTORY)) {
      setRejectCode(rejectCode, P12KriPetEventService.RESULT_INSUFFICIENT_EXP_CARD);
      throw new BusinessRejectionException(
          "character_inventory table missing for kripet feed (fail-closed)");
    }
  }

  /** Computes minimal cards needed to fill {@code maxExp - currentExp}, clamped to {@code requestedCards}. */
  public static int computeEffectiveCardCount(int currentExp, int maxExp, int requestedCards) {
    return computeEffectiveCardCount(
        currentExp, maxExp, requestedCards, P12KriPetEventService.DEFAULT_CARD_EXP);
  }

  /** Computes minimal cards needed at {@code cardExp} per card, clamped to {@code requestedCards}. */
  public static int computeEffectiveCardCount(
      int currentExp, int maxExp, int requestedCards, int cardExp) {
    if (maxExp <= 0 || cardExp <= 0 || requestedCards <= 0) {
      return 0;
    }
    int clampedCurrent = Math.max(0, currentExp);
    if (clampedCurrent >= maxExp) {
      return 0;
    }
    long remainingExp = (long) maxExp - clampedCurrent;
    long neededCards = (remainingExp + cardExp - 1L) / cardExp;
    return (int) Math.min(requestedCards, neededCards);
  }

  /**
   * Computes a {@link FeedPlan} for {@code current} and {@code requestedCards}, rejecting already
   * full pets with {@link P12KriPetEventService#RESULT_EXP_ALREADY_FULL}.
   */
  public static FeedPlan planFeedInTx(
      GrowthState current, int requestedCards, AtomicInteger rejectCode) {
    Objects.requireNonNull(current, "current");
    if (requestedCards <= 0 || requestedCards > P12KriPetEventService.MAX_CARDS_PER_USE) {
      setRejectCode(rejectCode, P12KriPetEventService.RESULT_INVALID_REQUEST);
      throw new BusinessRejectionException("invalid kripet feed cardCount: " + requestedCards);
    }
    if (current.exp() >= current.maxExp()) {
      setRejectCode(rejectCode, P12KriPetEventService.RESULT_EXP_ALREADY_FULL);
      throw new BusinessRejectionException("kripet exp already at stage cap");
    }
    int remaining = current.maxExp() - Math.max(0, current.exp());
    int effectiveCards =
        computeEffectiveCardCount(
            current.exp(), current.maxExp(), requestedCards, P12KriPetEventService.DEFAULT_CARD_EXP);
    long gain = (long) effectiveCards * P12KriPetEventService.DEFAULT_CARD_EXP;
    int cappedExp = (int) Math.min(current.maxExp(), (long) Math.max(0, current.exp()) + gain);
    return new FeedPlan(effectiveCards, cappedExp, remaining);
  }

  /**
   * Read-only lookup for {@code p12_kripet_growth} using {@link P12WaveStateDao#runAtomic} with
   * {@code immediate = false}. Never executes DDL or acquires an immediate write lock.
   */
  public static GrowthState loadGrowthStateReadOnly(
      P12WaveStateDao stateDao, int characterId, int petIndex) {
    if (stateDao == null || characterId <= 0 || !isValidPetIndex(petIndex)) {
      return initialState();
    }
    return stateDao.runAtomic(
        false, connection -> loadGrowthReadOnlyInTx(connection, characterId, petIndex));
  }

  /**
   * Executes a full fail-closed guarded feed inside an active write transaction: re-checks the
   * monotonic event window, clamps required card count to remaining exp, requires
   * {@code character_inventory}, deducts only {@code effectiveCardCount} cards, and upserts growth.
   */
  public static GuardedFeedResult executeGuardedFeedInTx(
      Connection connection,
      int characterId,
      int petIndex,
      int requestedCards,
      String itemId,
      Clock clock,
      AtomicInteger rejectCode)
      throws SQLException {
    if (characterId <= 0 || !isValidPetIndex(petIndex)) {
      setRejectCode(rejectCode, P12KriPetEventService.RESULT_INVALID_REQUEST);
      throw new BusinessRejectionException("invalid kripet feed target");
    }
    long nowMillis = requireEventActiveInTx(connection, clock, rejectCode);
    GrowthState current = loadGrowthReadOnlyInTx(connection, characterId, petIndex);
    FeedPlan plan = planFeedInTx(current, requestedCards, rejectCode);
    requireInventoryTableInTx(connection, rejectCode);
    List<InventorySlotSync> synced =
        consumeExpCardsInTx(connection, characterId, itemId, plan.effectiveCardCount(), rejectCode);
    GrowthState next = new GrowthState(current.stage(), plan.cappedExp(), current.maxExp());
    upsertGrowthInTx(connection, characterId, petIndex, next, nowMillis);
    return new GuardedFeedResult(next, plan.effectiveCardCount(), synced);
  }

  /**
   * Executes a full fail-closed guarded evolution inside an active write transaction: re-checks the
   * monotonic event window, validates stage/exp caps, advances stage, and atomically deduplicates
   * and grants the evolution reward item.
   */
  public static GuardedEvolveResult executeGuardedEvolveInTx(
      Connection connection,
      int characterId,
      int petIndex,
      Clock clock,
      AtomicInteger rejectCode)
      throws SQLException {
    if (characterId <= 0 || !isValidPetIndex(petIndex)) {
      setRejectCode(rejectCode, P12KriPetEventService.RESULT_INVALID_REQUEST);
      throw new BusinessRejectionException("invalid kripet evolve target");
    }
    long nowMillis = requireEventActiveInTx(connection, clock, rejectCode);
    GrowthState current = loadGrowthReadOnlyInTx(connection, characterId, petIndex);
    validateEvolutionEligibility(current, rejectCode);
    int nextStage = current.stage() + 1;
    GrowthState next =
        new GrowthState(nextStage, 0, P12KriPetEventService.maxExpForStage(nextStage));
    upsertGrowthInTx(connection, characterId, petIndex, next, nowMillis);
    return grantEvolutionRewardInTx(connection, characterId, petIndex, nextStage, nowMillis, next, rejectCode);
  }

  private static void validateEvolutionEligibility(GrowthState current, AtomicInteger rejectCode) {
    if (current.stage() >= P12KriPetEventService.MAX_STAGE) {
      setRejectCode(rejectCode, P12KriPetEventService.RESULT_MAX_STAGE_REACHED);
      throw new BusinessRejectionException("kripet already at max stage");
    }
    if (current.exp() < current.maxExp()) {
      setRejectCode(rejectCode, P12KriPetEventService.RESULT_EXP_NOT_FULL);
      throw new BusinessRejectionException("kripet exp below stage max_exp");
    }
  }

  private static GuardedEvolveResult grantEvolutionRewardInTx(
      Connection connection,
      int characterId,
      int petIndex,
      int nextStage,
      long nowMillis,
      GrowthState next,
      AtomicInteger rejectCode)
      throws SQLException {
    boolean shouldGrant = true;
    if (TradeModels.tableExists(connection, TABLE_EVENT_PROGRESS)) {
      String key = "kripet_evolve_reward:pet_" + petIndex + ":stage_" + nextStage;
      try (PreparedStatement stmt = connection.prepareStatement(SQL_INSERT_EVOLVE_PROGRESS)) {
        stmt.setInt(1, characterId);
        stmt.setString(2, key);
        stmt.setLong(3, nowMillis);
        shouldGrant = stmt.executeUpdate() == 1;
      }
    }
    if (!shouldGrant) {
      return new GuardedEvolveResult(next, 0, List.of());
    }
    int rewardCount = P12KriPetEventService.evolutionRewardCountForStage(nextStage);
    requireInventoryTableInTx(connection, rejectCode);
    try {
      List<FeatureDb.InventoryChange> changes =
          RewardInventory.give(
              connection, characterId, P12KriPetEventService.EVOLUTION_REWARD_ITEM_ID, rewardCount);
      return new GuardedEvolveResult(next, rewardCount, toSyncedSlots(changes));
    } catch (RewardInventory.Full full) {
      setRejectCode(rejectCode, P12KriPetEventService.RESULT_INVENTORY_FULL);
      throw new BusinessRejectionException("inventory full for kripet evolution reward");
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw new BusinessRejectionException("kripet evolution reward failed: " + failure.getMessage());
    }
  }

  private static GrowthState loadGrowthReadOnlyInTx(
      Connection connection, int characterId, int petIndex) throws SQLException {
    if (connection == null || !TradeModels.tableExists(connection, TABLE_KRIPET_GROWTH)) {
      return initialState();
    }
    try (PreparedStatement stmt = connection.prepareStatement(SQL_SELECT_GROWTH)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, petIndex);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return initialState();
        }
        return new GrowthState(rows.getInt(1), rows.getInt(2), rows.getInt(3));
      }
    }
  }

  private static void upsertGrowthInTx(
      Connection connection, int characterId, int petIndex, GrowthState state, long nowMillis)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(SQL_UPSERT_GROWTH)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, petIndex);
      stmt.setInt(3, state.stage());
      stmt.setInt(4, state.exp());
      stmt.setInt(5, state.maxExp());
      stmt.setLong(6, nowMillis);
      stmt.executeUpdate();
    }
  }

  private static List<InventorySlotSync> consumeExpCardsInTx(
      Connection connection,
      int characterId,
      String itemId,
      int needed,
      AtomicInteger rejectCode)
      throws SQLException {
    List<StackRow> stacks = queryExpCardStacks(connection, characterId, itemId);
    long owned = 0L;
    for (StackRow row : stacks) {
      owned += row.stackCount();
    }
    if (owned < needed) {
      setRejectCode(rejectCode, P12KriPetEventService.RESULT_INSUFFICIENT_EXP_CARD);
      throw new BusinessRejectionException("insufficient kripet exp cards");
    }
    return deductCardStacks(connection, characterId, stacks, needed);
  }

  private static List<InventorySlotSync> deductCardStacks(
      Connection connection, int characterId, List<StackRow> stacks, int needed)
      throws SQLException {
    List<InventorySlotSync> synced = new ArrayList<>();
    int remaining = needed;
    for (StackRow row : stacks) {
      if (remaining <= 0) {
        break;
      }
      int take = Math.min(remaining, row.stackCount());
      deductInventoryRow(connection, characterId, row, take);
      if (row.slotIndex() >= 0) {
        synced.add(new InventorySlotSync(row.tab(), row.slotIndex(), 0));
      }
      remaining -= take;
    }
    return synced;
  }

  private static List<StackRow> queryExpCardStacks(
      Connection connection, int characterId, String itemId) throws SQLException {
    String normalized = itemId == null ? "" : itemId.trim().toUpperCase(Locale.ROOT);
    boolean exactItem = !normalized.isEmpty();
    if (exactItem && !P12KriPetEventService.isAllowedExpCardItemId(normalized)) {
      throw new BusinessRejectionException("disallowed kripet exp card item_id");
    }
    boolean hasEquipped = TradeModels.columnExists(connection, TABLE_CHARACTER_INVENTORY, "equipped");
    boolean hasSlot = TradeModels.columnExists(connection, TABLE_CHARACTER_INVENTORY, "slot_index");
    boolean hasTab = TradeModels.columnExists(connection, TABLE_CHARACTER_INVENTORY, "tab");
    boolean hasExpire = TradeModels.columnExists(connection, TABLE_CHARACTER_INVENTORY, "expire_time");
    String sql = buildExpCardQuerySql(exactItem, hasEquipped, hasSlot, hasTab, hasExpire);
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(
          2, exactItem ? normalized : P12KriPetEventService.DEFAULT_EXP_CARD_ITEM_ID);
      try (ResultSet rows = stmt.executeQuery()) {
        return readAllowedStacks(rows);
      }
    }
  }

  private static String buildExpCardQuerySql(
      boolean exactItem, boolean hasEquipped, boolean hasSlot, boolean hasTab, boolean hasExpire) {
    String itemClause =
        exactItem
            ? "AND UPPER(item_id) = ? "
            : "AND (item_id = ? OR UPPER(item_id) LIKE '%KRIPET%EXP%CARD%') ";
    String equippedClause = hasEquipped ? "AND equipped = 0 " : "";
    String slotExpr = hasSlot ? "slot_index" : "-1";
    String tabExpr = hasTab ? "tab" : "0";
    String slotClause = hasSlot ? "AND slot_index >= 0 " : "";
    String expireClause =
        hasExpire
            ? "AND (COALESCE(expire_time, '') = '' OR julianday(expire_time) > julianday('now')) "
            : "";
    return "SELECT id, stack_count, item_id, " + tabExpr + ", " + slotExpr
        + " FROM character_inventory WHERE character_id = ? "
        + itemClause
        + equippedClause
        + slotClause
        + expireClause
        + "AND stack_count > 0 ORDER BY id ASC";
  }

  private static List<StackRow> readAllowedStacks(ResultSet rows) throws SQLException {
    List<StackRow> stacks = new ArrayList<>();
    while (rows.next()) {
      if (P12KriPetEventService.isAllowedExpCardItemId(rows.getString(3))) {
        stacks.add(new StackRow(rows.getLong(1), rows.getInt(2), rows.getInt(4), rows.getInt(5)));
      }
    }
    return stacks;
  }

  private static void deductInventoryRow(
      Connection connection, int characterId, StackRow row, int take) throws SQLException {
    boolean deleteRow = take >= row.stackCount();
    String sql =
        deleteRow
            ? "DELETE FROM character_inventory WHERE id = ? AND character_id = ? AND stack_count = ?"
            : "UPDATE character_inventory SET stack_count = stack_count - ? "
                + "WHERE id = ? AND character_id = ? AND stack_count = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      if (deleteRow) {
        stmt.setLong(1, row.rowId());
        stmt.setInt(2, characterId);
        stmt.setInt(3, row.stackCount());
      } else {
        stmt.setInt(1, take);
        stmt.setLong(2, row.rowId());
        stmt.setInt(3, characterId);
        stmt.setInt(4, row.stackCount());
      }
      if (stmt.executeUpdate() != 1) {
        throw new SQLException("Failed to deduct kripet exp card row id=" + row.rowId());
      }
    }
  }

  private static List<InventorySlotSync> toSyncedSlots(List<FeatureDb.InventoryChange> changes) {
    if (changes == null || changes.isEmpty()) {
      return List.of();
    }
    List<InventorySlotSync> synced = new ArrayList<>(changes.size());
    for (FeatureDb.InventoryChange change : changes) {
      if (change != null && change.item() != null) {
        synced.add(new InventorySlotSync(change.item().tab(), change.item().slot(), change.added()));
      }
    }
    return List.copyOf(synced);
  }

  private static boolean isValidPetIndex(int petIndex) {
    return petIndex >= 0 && petIndex <= P12KriPetEventService.MAX_PET_INDEX;
  }

  private static GrowthState initialState() {
    return new GrowthState(0, 0, P12KriPetEventService.STAGE_MAX_EXP[0]);
  }

  private static void setRejectCode(AtomicInteger rejectCode, int code) {
    if (rejectCode != null) {
      rejectCode.set(code);
    }
  }
}
