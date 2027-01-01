/* 【模块职责】实现活动宠物按 PetIndex 隔离的经验卡喂养封顶、库存扣减与进化阶段状态机。
 * 【上游入口与下游输出】P12EventSessionService 委派 0xF695/0xA5C1，读写 p12_kripet_growth 与可选库存/奖励表。
 * 【线程模型与不变量】DDL 在独立幂等 ensureSchema 提交；单次喂养/进化在原子事务内完成，失败不改状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整阶段曲线或校验规则后运行 P12KriPetEventRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.protocol.Packet;

/** Per-PetIndex growth and evolution state machine for EventSystem 0xF695 and 0xA5C1. */
public final class P12KriPetEventService {
  public static final String EVENT_KEY = "kripet_event";
  public static final int RESULT_OK = 0;
  public static final int RESULT_INVALID_REQUEST = 1;
  public static final int RESULT_EXP_ALREADY_FULL = 2;
  public static final int RESULT_INSUFFICIENT_EXP_CARD = 3;
  public static final int RESULT_EXP_NOT_FULL = 4;
  public static final int RESULT_MAX_STAGE_REACHED = 5;
  public static final int RESULT_EVENT_INACTIVE = 6;
  public static final int RESULT_INVENTORY_FULL = 7;
  public static final int RESULT_PET_ON_EXPEDITION = 8;

  public static final int[] STAGE_MAX_EXP = {100, 250, 500, 1000};
  public static final int MAX_STAGE = STAGE_MAX_EXP.length - 1;
  public static final int DEFAULT_CARD_EXP = 50;
  public static final int MAX_PET_INDEX = 1024;
  public static final int MAX_CARDS_PER_USE = 1000;
  public static final String DEFAULT_EXP_CARD_ITEM_ID = "EV_KRIPET_EXP_CARD";
  public static final String EVOLUTION_REWARD_ITEM_ID = "Event_Bind_EnhanceStone";
  public static final int[] EVOLUTION_REWARD_COUNTS = {0, 1, 2, 3};

  private static final Set<String> ALLOWED_EXP_CARD_ITEM_IDS = Set.of(DEFAULT_EXP_CARD_ITEM_ID);
  private static final Pattern SAFE_ITEM_ID_PATTERN =
      Pattern.compile("^[A-Z0-9](?:[A-Z0-9_-]*[A-Z0-9])?$");
  private static final Pattern ALLOWED_EXP_CARD_PATTERN =
      Pattern.compile("^[A-Z0-9_-]*KRIPET[A-Z0-9_-]*EXP[A-Z0-9_-]*CARD[A-Z0-9_-]*$");

  private static final String SCHEMA_DDL =
      "CREATE TABLE IF NOT EXISTS p12_kripet_growth ("
          + "character_id INTEGER NOT NULL,"
          + "pet_index INTEGER NOT NULL,"
          + "stage INTEGER NOT NULL DEFAULT 0 CHECK(stage >= 0),"
          + "exp INTEGER NOT NULL DEFAULT 0 CHECK(exp >= 0),"
          + "max_exp INTEGER NOT NULL CHECK(max_exp > 0),"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, pet_index))";

  private static final Object SCHEMA_LOCK = new Object();
  private static final WeakHashMap<Database, Boolean> SCHEMA_READY = new WeakHashMap<>();

  public record GrowthState(int stage, int exp, int maxExp) {}

  record FeedRequest(int petIndex, int cardCount, String itemId) {}

  private record StackRow(long rowId, int stackCount, int tab, int slotIndex) {}

  record FeedOutcome(GrowthState state, List<InventorySlotSync> syncedSlots) {}

  private P12KriPetEventService() {}

  public static boolean isAllowedExpCardItemId(String itemId) {
    String normalized = normalizeItemId(itemId);
    if (normalized.isEmpty()) {
      return false;
    }
    if (ALLOWED_EXP_CARD_ITEM_IDS.contains(normalized)) {
      return true;
    }
    return SAFE_ITEM_ID_PATTERN.matcher(normalized).matches()
        && ALLOWED_EXP_CARD_PATTERN.matcher(normalized).matches();
  }

  private static String normalizeItemId(String itemId) {
    return itemId == null ? "" : itemId.trim().toUpperCase(Locale.ROOT);
  }

  public static int maxExpForStage(int stage) {
    if (stage < 0) {
      return STAGE_MAX_EXP[0];
    }
    if (stage >= STAGE_MAX_EXP.length) {
      return STAGE_MAX_EXP[MAX_STAGE];
    }
    return STAGE_MAX_EXP[stage];
  }

  public static int evolutionRewardCountForStage(int stage) {
    if (stage <= 0) {
      return 0;
    }
    if (stage >= EVOLUTION_REWARD_COUNTS.length) {
      return EVOLUTION_REWARD_COUNTS[EVOLUTION_REWARD_COUNTS.length - 1];
    }
    return EVOLUTION_REWARD_COUNTS[stage];
  }

  public static void ensureSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    Database database = stateDao.database();
    synchronized (SCHEMA_LOCK) {
      if (Boolean.TRUE.equals(SCHEMA_READY.get(database))) {
        return;
      }
      stateDao.runAtomic(
          true,
          connection -> {
            ensureSchema(connection);
            return null;
          });
      SCHEMA_READY.put(database, Boolean.TRUE);
    }
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(SCHEMA_DDL);
    }
  }

  public static GrowthState loadGrowthState(
      P12WaveStateDao stateDao, int characterId, int petIndex) {
    if (stateDao == null || characterId <= 0 || !isValidPetIndex(petIndex)) {
      return initialState();
    }
    ensureSchema(stateDao);
    return stateDao.runAtomic(
        true, connection -> loadGrowthInTx(connection, characterId, petIndex));
  }

  public static void useExpCard(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    FeedRequest request = parseFeedRequest(packet == null ? null : packet.body());
    if (stateDao == null || characterId <= 0 || request == null) {
      writeFeedReply(overrides, RESULT_INVALID_REQUEST, 0, 0, STAGE_MAX_EXP[0]);
      return;
    }
    long nowMillis = P12EventConfigStore.monotonicNowMillis(System.currentTimeMillis());
    if (!P12EventConfigStore.isEventActive(stateDao, EVENT_KEY, nowMillis)) {
      writeFeedReply(overrides, RESULT_EVENT_INACTIVE, request.petIndex(), 0, STAGE_MAX_EXP[0]);
      return;
    }
    ensureSchema(stateDao);
    AtomicInteger rejectCode = new AtomicInteger(RESULT_OK);
    AtomicReference<GrowthState> snapshot = new AtomicReference<>(initialState());
    try {
      FeedOutcome outcome =
          stateDao.runAtomic(
              true,
              connection ->
                  applyFeedInTx(connection, characterId, request, rejectCode, snapshot, nowMillis));
      GrowthState updated = outcome.state();
      writeFeedReply(
          overrides, RESULT_OK, request.petIndex(), updated.exp(), updated.maxExp());
      P12EventRewardBridge.markInventorySync(overrides, outcome.syncedSlots());
    } catch (BusinessRejectionException rejected) {
      int code = rejectCode.get() != RESULT_OK ? rejectCode.get() : RESULT_INVALID_REQUEST;
      GrowthState current = snapshot.get();
      writeFeedReply(overrides, code, request.petIndex(), current.exp(), current.maxExp());
    }
  }

  public static void evolvePet(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    Integer petIndex = parseEvolvePetIndex(packet == null ? null : packet.body());
    if (stateDao == null || characterId <= 0 || petIndex == null) {
      writeEvolveReply(overrides, RESULT_INVALID_REQUEST, 0);
      return;
    }
    long nowMillis = P12EventConfigStore.monotonicNowMillis(System.currentTimeMillis());
    if (!P12EventConfigStore.isEventActive(stateDao, EVENT_KEY, nowMillis)) {
      writeEvolveReply(overrides, RESULT_EVENT_INACTIVE, petIndex);
      return;
    }
    ensureSchema(stateDao);
    AtomicInteger rejectCode = new AtomicInteger(RESULT_OK);
    try {
      List<InventorySlotSync> syncedSlots =
          stateDao.runAtomic(
              true,
              connection ->
                  applyEvolveInTx(connection, characterId, petIndex, rejectCode, nowMillis));
      writeEvolveReply(overrides, RESULT_OK, petIndex);
      P12EventRewardBridge.markInventorySync(overrides, syncedSlots);
    } catch (BusinessRejectionException rejected) {
      int code = rejectCode.get() != RESULT_OK ? rejectCode.get() : RESULT_INVALID_REQUEST;
      writeEvolveReply(overrides, code, petIndex);
    }
  }

  static FeedOutcome applyFeedInTx(
      Connection connection,
      int characterId,
      FeedRequest request,
      AtomicInteger rejectCode,
      AtomicReference<GrowthState> snapshot,
      long nowMillis)
      throws SQLException {
    if (!P12EventConfigStore.isEventActiveInTx(connection, EVENT_KEY, nowMillis)) {
      rejectCode.set(RESULT_EVENT_INACTIVE);
      throw new BusinessRejectionException("kripet event is not active");
    }
    GrowthState current = loadGrowthInTx(connection, characterId, request.petIndex());
    snapshot.set(current);
    if (isPetInExpedition(connection, characterId, request.petIndex())) {
      rejectCode.set(RESULT_PET_ON_EXPEDITION);
      throw new BusinessRejectionException("kripet is currently on expedition");
    }
    if (current.exp() >= current.maxExp()) {
      rejectCode.set(RESULT_EXP_ALREADY_FULL);
      throw new BusinessRejectionException("kripet exp already at stage cap");
    }
    List<InventorySlotSync> syncedSlots = List.of();
    if (TradeModels.tableExists(connection, "character_inventory")) {
      syncedSlots =
          consumeExpCardsInTx(
              connection, characterId, request.itemId(), request.cardCount(), rejectCode);
    }
    long gain = (long) request.cardCount() * DEFAULT_CARD_EXP;
    int cappedExp = (int) Math.min(current.maxExp(), current.exp() + gain);
    GrowthState next = new GrowthState(current.stage(), cappedExp, current.maxExp());
    upsertGrowthInTx(connection, characterId, request.petIndex(), next, nowMillis);
    return new FeedOutcome(next, syncedSlots);
  }

  static List<InventorySlotSync> applyEvolveInTx(
      Connection connection, int characterId, int petIndex, AtomicInteger rejectCode, long nowMillis)
      throws SQLException {
    if (!P12EventConfigStore.isEventActiveInTx(connection, EVENT_KEY, nowMillis)) {
      rejectCode.set(RESULT_EVENT_INACTIVE);
      throw new BusinessRejectionException("kripet event is not active");
    }
    GrowthState current = loadGrowthInTx(connection, characterId, petIndex);
    if (isPetInExpedition(connection, characterId, petIndex)) {
      rejectCode.set(RESULT_PET_ON_EXPEDITION);
      throw new BusinessRejectionException("kripet is currently on expedition");
    }
    if (current.stage() >= MAX_STAGE) {
      rejectCode.set(RESULT_MAX_STAGE_REACHED);
      throw new BusinessRejectionException("kripet already at max stage");
    }
    if (current.exp() < current.maxExp()) {
      rejectCode.set(RESULT_EXP_NOT_FULL);
      throw new BusinessRejectionException("kripet exp below stage max_exp");
    }
    int nextStage = current.stage() + 1;
    GrowthState next = new GrowthState(nextStage, 0, maxExpForStage(nextStage));
    upsertGrowthInTx(connection, characterId, petIndex, next, nowMillis);
    return recordEvolutionRewardInTx(
        connection, characterId, petIndex, nextStage, rejectCode, nowMillis);
  }

  private static GrowthState loadGrowthInTx(
      Connection connection, int characterId, int petIndex) throws SQLException {
    String sql =
        "SELECT stage, exp, max_exp FROM p12_kripet_growth WHERE character_id = ? AND pet_index = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setInt(2, petIndex);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return initialState();
        }
        int stage = rows.getInt(1);
        int exp = rows.getInt(2);
        int maxExp = rows.getInt(3);
        return new GrowthState(stage, exp, maxExp);
      }
    }
  }

  private static void upsertGrowthInTx(
      Connection connection, int characterId, int petIndex, GrowthState state, long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_kripet_growth (character_id, pet_index, stage, exp, max_exp, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, pet_index) DO UPDATE SET "
            + "stage = excluded.stage, exp = excluded.exp, max_exp = excluded.max_exp, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setInt(2, petIndex);
      statement.setInt(3, state.stage());
      statement.setInt(4, state.exp());
      statement.setInt(5, state.maxExp());
      statement.setLong(6, nowMillis);
      statement.executeUpdate();
    }
  }

  private static List<InventorySlotSync> recordEvolutionRewardInTx(
      Connection connection,
      int characterId,
      int petIndex,
      int newStage,
      AtomicInteger rejectCode,
      long nowMillis)
      throws SQLException {
    boolean shouldGrantItem = true;
    if (TradeModels.tableExists(connection, "p12_event_progress")) {
      String key = "kripet_evolve_reward:pet_" + petIndex + ":stage_" + newStage;
      String sql =
          "INSERT INTO p12_event_progress (character_id, event_key, progress_value, updated_at) "
              + "VALUES (?, ?, 1, ?) ON CONFLICT(character_id, event_key) DO NOTHING";
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setInt(1, characterId);
        statement.setString(2, key);
        statement.setLong(3, nowMillis);
        shouldGrantItem = statement.executeUpdate() == 1;
      }
    }
    if (!shouldGrantItem) {
      return List.of();
    }
    int rewardCount = evolutionRewardCountForStage(newStage);
    return P12EventRewardBridge.grantRewardItemInTx(
        connection,
        characterId,
        EVOLUTION_REWARD_ITEM_ID,
        rewardCount,
        () -> rejectCode.set(RESULT_INVENTORY_FULL),
        "inventory full for kripet evolution reward");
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
      rejectCode.set(RESULT_INSUFFICIENT_EXP_CARD);
      throw new BusinessRejectionException("insufficient kripet exp cards");
    }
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
    String normalizedItemId = normalizeItemId(itemId);
    boolean exactItem = !normalizedItemId.isEmpty();
    if (exactItem && !isAllowedExpCardItemId(normalizedItemId)) {
      throw new BusinessRejectionException("disallowed kripet exp card item_id");
    }
    boolean hasEquipped = StockLedgerRows.hasColumn(connection, "character_inventory", "equipped");
    boolean hasSlot = StockLedgerRows.hasColumn(connection, "character_inventory", "slot_index");
    boolean hasTab = StockLedgerRows.hasColumn(connection, "character_inventory", "tab");
    boolean hasExpireTime = StockLedgerRows.hasColumn(connection, "character_inventory", "expire_time");
    String itemClause =
        exactItem
            ? "AND UPPER(item_id) = ? "
            : "AND (item_id = ? OR UPPER(item_id) LIKE '%KRIPET%EXP%CARD%') ";
    String equippedClause = hasEquipped ? "AND equipped = 0 " : "";
    String slotExpr = hasSlot ? "slot_index" : "-1";
    String tabExpr = hasTab ? "tab" : "0";
    String slotClause = hasSlot ? "AND slot_index >= 0 " : "";
    String expireClause =
        hasExpireTime
            ? "AND (COALESCE(expire_time, '') = '' OR julianday(expire_time) > julianday('now')) "
            : "";
    String sql =
        "SELECT id, stack_count, item_id, " + tabExpr + ", " + slotExpr
            + " FROM character_inventory WHERE character_id = ? "
            + itemClause
            + equippedClause
            + slotClause
            + expireClause
            + "AND stack_count > 0 ORDER BY id ASC";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, exactItem ? normalizedItemId : DEFAULT_EXP_CARD_ITEM_ID);
      try (ResultSet rows = statement.executeQuery()) {
        return readAllowedStacks(rows);
      }
    }
  }

  private static List<StackRow> readAllowedStacks(ResultSet rows) throws SQLException {
    List<StackRow> stacks = new ArrayList<>();
    while (rows.next()) {
      if (isAllowedExpCardItemId(rows.getString(3))) {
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
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      if (deleteRow) {
        statement.setLong(1, row.rowId());
        statement.setInt(2, characterId);
        statement.setInt(3, row.stackCount());
      } else {
        statement.setInt(1, take);
        statement.setLong(2, row.rowId());
        statement.setInt(3, characterId);
        statement.setInt(4, row.stackCount());
      }
      if (statement.executeUpdate() != 1) {
        throw new SQLException("Failed to deduct kripet exp card row id=" + row.rowId());
      }
    }
  }

  private static FeedRequest parseFeedRequest(byte[] body) {
    if (body == null || body.length < 4) {
      return null;
    }
    int petIndex = P12WireDecoders.readIntAt(body, 0);
    if (!isValidPetIndex(petIndex)) {
      return null;
    }
    if (body.length == 4) {
      return new FeedRequest(petIndex, 1, "");
    }
    if (body.length < 8) {
      return null;
    }
    int cardCount = P12WireDecoders.readIntAt(body, 4);
    if (cardCount <= 0 || cardCount > MAX_CARDS_PER_USE) {
      return null;
    }
    if (body.length == 8) {
      return new FeedRequest(petIndex, cardCount, "");
    }
    int nextOff = P12WireDecoders.nextWideStringOffset(body, 8);
    if (nextOff != body.length) {
      return null;
    }
    String itemId = normalizeItemId(P12WireDecoders.tryReadWideStringAt(body, 8));
    if (itemId.isEmpty()) {
      return new FeedRequest(petIndex, cardCount, "");
    }
    if (!isAllowedExpCardItemId(itemId)) {
      return null;
    }
    return new FeedRequest(petIndex, cardCount, itemId);
  }

  private static Integer parseEvolvePetIndex(byte[] body) {
    if (body == null || body.length != 4) {
      return null;
    }
    int petIndex = P12WireDecoders.readIntAt(body, 0);
    return isValidPetIndex(petIndex) ? petIndex : null;
  }

  private static boolean isPetInExpedition(
      Connection connection, int characterId, int petIndex) throws SQLException {
    if (!TradeModels.tableExists(connection, "p9_explore_pet_binding")) {
      return false;
    }
    String ownerCol = null;
    if (TradeModels.columnExists(connection, "p9_explore_pet_binding", "owner")) {
      ownerCol = "owner";
    } else if (TradeModels.columnExists(connection, "p9_explore_pet_binding", "character_id")) {
      ownerCol = "character_id";
    }
    String sql =
        ownerCol != null
            ? "SELECT 1 FROM p9_explore_pet_binding WHERE " + ownerCol + " = ? AND pet_serial = ? LIMIT 1"
            : "SELECT 1 FROM p9_explore_pet_binding WHERE pet_serial = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      if (ownerCol != null) {
        statement.setInt(1, characterId);
        statement.setInt(2, petIndex);
      } else {
        statement.setInt(1, petIndex);
      }
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean isValidPetIndex(int petIndex) {
    return petIndex >= 0 && petIndex <= MAX_PET_INDEX;
  }

  private static GrowthState initialState() {
    return new GrowthState(0, 0, STAGE_MAX_EXP[0]);
  }

  private static void writeFeedReply(
      Map<String, Object> overrides, int result, int petIndex, int exp, int maxExp) {
    overrides.put("Result", result);
    overrides.put("PetIndex", petIndex);
    overrides.put("ResultExp", exp);
    overrides.put("MaxExp", maxExp);
  }

  private static void writeEvolveReply(
      Map<String, Object> overrides, int result, int petIndex) {
    overrides.put("Result", result);
    overrides.put("Index", petIndex);
  }
}
