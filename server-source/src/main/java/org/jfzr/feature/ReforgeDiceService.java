/* 【模块职责】执行骰子词条洗练（0xC844）的归属校验、原子扣费、权重抽词条、持久化与回包编码。
 * 【上游入口与下游输出】由 P12InventoryTransformService 委托；读写 character_inventory、game_character 与 p12_dice_reforge_state。
 * 【线程模型与不变量】先独立提交 DDL，再在单次 runAtomic 内完成扣费与落盘；缺配置或异常一律 fail-closed。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动扣费、锁定或编码后运行 ReforgeDiceRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.feature.ReforgeDiceCatalog.DiceRule;
import org.jfzr.feature.ReforgeDiceCatalog.WeightedOption;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class ReforgeDiceService {
  private static final int EQUIPMENT_TAB = 0;
  private static final int MIN_BODY_BYTES = 16;
  private static final int MAX_LOCK_SLOTS = 16;
  private static final int MAX_BODY_BYTES = 20 + MAX_LOCK_SLOTS * 4;
  private static final SecureRandom RNG = new SecureRandom();

  private ReforgeDiceService() {}

  private record ReforgeRequest(int tabIndex, int slotIndex, long instanceId, Set<Integer> lockedSlots) {}

  private record TargetDice(long instanceId, String itemId) {}

  private record ExistingState(Map<Integer, String> optionsBySlot, int maxReforgeCount) {}

  private record MaterialStack(long rowId, int tab, int slotIndex, int stackCount) {}

  private record ReforgeOutcome(
      Map<Integer, String> optionsBySlot,
      boolean goldDeducted,
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots) {}

  public static void handleReforgeDice(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (!isEntryAllowed(stateDao, characterId, clientSession, packet)) {
      overrides.put("Result", 1);
      return;
    }
    byte[] payload = EconomyEnvelope.body(clientSession, packet, MIN_BODY_BYTES, MAX_BODY_BYTES);
    ReforgeRequest request = decodeRequest(payload);
    if (request == null) {
      overrides.put("Result", 1);
      return;
    }
    ReforgeDiceCatalog catalog = ReforgeDiceCatalog.loadConfigured(stateDao);
    if (catalog == null || !catalog.hasDiceRules()) {
      overrides.put("Result", 1);
      return;
    }
    ReforgeDiceSchema.ensureDiceReforgeSchema(stateDao);
    try {
      ReforgeOutcome outcome = executeReforgeAtomic(stateDao, characterId, request, catalog);
      overrides.put("Result", 0);
      overrides.put("ChangeEventOptionIds", encodeChangeEventOptions(outcome.optionsBySlot()));
      if (outcome.goldDeducted()) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
      if (!outcome.syncedSlots().isEmpty()) {
        overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, outcome.syncedSlots());
      }
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
    }
  }

  private static boolean isEntryAllowed(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet) {
    return stateDao != null
        && characterId > 0
        && clientSession != null
        && packet != null
        && P12StockSaveBridge.isEnabled()
        && clientSession.characterId() == characterId;
  }

  public static Map<Integer, String> loadDiceEventOptions(
      Connection connection, int characterId, long instanceId) throws SQLException {
    if (connection == null || characterId <= 0 || instanceId <= 0L) {
      return Map.of();
    }
    if (!TradeModels.tableExists(connection, "p12_dice_reforge_state")) {
      return Map.of();
    }
    String sql =
        "SELECT option_slot, event_option_id FROM p12_dice_reforge_state "
            + "WHERE character_id = ? AND instance_id = ? ORDER BY option_slot ASC";
    LinkedHashMap<Integer, String> result = new LinkedHashMap<>();
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setLong(2, instanceId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          result.put(rows.getInt(1), rows.getString(2));
        }
      }
    }
    return Collections.unmodifiableMap(result);
  }

  public static Map<Long, Map<Integer, String>> loadCharacterDiceEventOptions(
      Connection connection, int characterId) throws SQLException {
    return ReforgeDiceSchema.loadCharacterDiceEventOptions(connection, characterId);
  }

  public static Map<Long, Map<Integer, String>> loadCharacterDiceEventOptions(
      P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || stateDao.database() == null || characterId <= 0) {
      return Map.of();
    }
    if (stateDao.usesBatchEngine()) {
      stateDao.flush();
    }
    try (Connection connection = stateDao.database().open()) {
      return loadCharacterDiceEventOptions(connection, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to batch load dice event options", failure);
    }
  }

  public static Map<String, Float> resolveEventOptionBonuses(
      org.jfzr.data.Database database, String eventOptionId) {
    ReforgeDiceCatalog catalog = ReforgeDiceCatalog.loadConfigured(database);
    return catalog == null ? Map.of() : catalog.optionStatusBonuses(eventOptionId);
  }

  private static ReforgeRequest decodeRequest(byte[] payload) {
    if (payload == null || payload.length < MIN_BODY_BYTES) {
      return null;
    }
    PacketReader reader = new PacketReader(payload);
    int tabIndex = (int) reader.u32();
    int slotIndex = (int) reader.u32();
    long instanceId = reader.u64();
    if (tabIndex < 0 || instanceId < 0L || (instanceId == 0L && slotIndex < 0)) {
      return null;
    }
    if (reader.remaining() == 0) {
      return new ReforgeRequest(tabIndex, slotIndex, instanceId, Set.of());
    }
    if (reader.remaining() < 4) {
      return null;
    }
    long lockCount = reader.u32();
    if (lockCount < 0L || lockCount > MAX_LOCK_SLOTS || lockCount * 4L != reader.remaining()) {
      return null;
    }
    Set<Integer> locked = new LinkedHashSet<>((int) lockCount);
    for (int i = 0; i < lockCount; i++) {
      int lockedSlot = (int) reader.u32();
      if (lockedSlot < 0 || !locked.add(lockedSlot)) {
        return null;
      }
    }
    return new ReforgeRequest(tabIndex, slotIndex, instanceId, Collections.unmodifiableSet(locked));
  }

  private static ReforgeOutcome executeReforgeAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      ReforgeRequest request,
      ReforgeDiceCatalog catalog) {
    long nowMillis = System.currentTimeMillis();
    return stateDao.runAtomic(
        true,
        connection -> {
          verifyStockTablesAndOwner(connection, characterId);
          TargetDice target = resolveTargetDice(connection, characterId, request);
          DiceRule rule = catalog.matchDice(target.itemId());
          if (rule == null) {
            throw new BusinessRejectionException("Item is not a reforgeable dice: " + target.itemId());
          }
          ExistingState existing = loadExistingState(connection, characterId, target.instanceId());
          validateLockedSlots(request.lockedSlots(), rule, existing.optionsBySlot());
          if (rule.goldCost() > 0L) {
            StockLedgerRows.adjustCharacterWallet(connection, characterId, -rule.goldCost(), 0L);
          }
          List<P12StockSaveBridge.InventorySlotSync> syncedSlots =
              rule.materialCount() > 0
                  ? deductMaterialsInTx(
                      connection, characterId, target.instanceId(), rule.materialItemId(), rule.materialCount())
                  : List.of();
          Map<Integer, String> rolled = rollOptions(rule, request.lockedSlots(), existing.optionsBySlot());
          persistOptionsInTx(
              connection, characterId, target.instanceId(), rolled, existing.maxReforgeCount() + 1, nowMillis);
          return new ReforgeOutcome(rolled, rule.goldCost() > 0L, syncedSlots);
        });
  }

  private static void verifyStockTablesAndOwner(Connection connection, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")
        || !TradeModels.tableExists(connection, "character_inventory")) {
      throw new BusinessRejectionException("Stock save tables unavailable");
    }
    if (!StockLedgerRows.hasStockCharacter(connection, characterId)) {
      throw new BusinessRejectionException("Unknown stock character: " + characterId);
    }
  }

  private static TargetDice resolveTargetDice(
      Connection connection, int characterId, ReforgeRequest request) throws SQLException {
    if (request.tabIndex() != EQUIPMENT_TAB) {
      throw new BusinessRejectionException("Target dice must be in equipment tab: " + request.tabIndex());
    }
    boolean hasTab = StockLedgerRows.hasColumn(connection, "character_inventory", "tab");
    boolean hasEquipped = StockLedgerRows.hasColumn(connection, "character_inventory", "equipped");
    String expireClause = unexpiredClause(connection);
    TargetDice target =
        request.instanceId() > 0L
            ? resolveTargetByInstanceId(connection, characterId, request, hasTab, expireClause)
            : resolveTargetByBagSlot(connection, characterId, request, hasTab, hasEquipped, expireClause);
    verifyEquipmentCatalogIfPresent(connection, target.itemId());
    return target;
  }

  private static TargetDice resolveTargetByInstanceId(
      Connection connection,
      int characterId,
      ReforgeRequest request,
      boolean hasTab,
      String expireClause)
      throws SQLException {
    String tabCol = hasTab ? "tab" : "0";
    String sql =
        "SELECT id, item_id, " + tabCol + ", slot_index FROM character_inventory "
            + "WHERE id = ? AND character_id = ? AND stack_count = 1"
            + expireClause
            + " LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, request.instanceId());
      query.setInt(2, characterId);
      return readVerifiedInstanceTarget(query, request, hasTab);
    }
  }

  private static TargetDice resolveTargetByBagSlot(
      Connection connection,
      int characterId,
      ReforgeRequest request,
      boolean hasTab,
      boolean hasEquipped,
      String expireClause)
      throws SQLException {
    String tabClause = hasTab ? " AND tab = ?" : "";
    String equippedClause = hasEquipped ? " AND equipped = 0" : "";
    String sql =
        "SELECT id, item_id FROM character_inventory "
            + "WHERE character_id = ?"
            + tabClause
            + " AND slot_index = ?"
            + equippedClause
            + " AND stack_count = 1"
            + expireClause
            + " LIMIT 2";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      int idx = 1;
      query.setInt(idx++, characterId);
      if (hasTab) {
        query.setInt(idx++, request.tabIndex());
      }
      query.setInt(idx, request.slotIndex());
      return readSingleTargetDice(query);
    }
  }

  private static TargetDice readVerifiedInstanceTarget(
      PreparedStatement query, ReforgeRequest request, boolean hasTab) throws SQLException {
    try (ResultSet rows = query.executeQuery()) {
      if (!rows.next()) {
        throw new BusinessRejectionException("Target dice not found for character");
      }
      long instanceId = rows.getLong(1);
      String itemId = rows.getString(2);
      int rowTab = rows.getInt(3);
      int rowSlot = rows.getInt(4);
      if (itemId == null || itemId.isBlank()) {
        throw new BusinessRejectionException("Ambiguous or invalid dice target");
      }
      if (hasTab && rowTab != request.tabIndex()) {
        throw new BusinessRejectionException("Target dice tab mismatch");
      }
      if (request.slotIndex() >= 0 && rowSlot != request.slotIndex()) {
        throw new BusinessRejectionException("Target dice slot mismatch");
      }
      return new TargetDice(instanceId, itemId);
    }
  }

  private static void verifyEquipmentCatalogIfPresent(Connection connection, String itemId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.columnExists(connection, "ItemInfo", "InventoryTab")
        || !TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_EquipPart")) {
      return;
    }
    String sql =
        "SELECT 1 FROM ItemInfo WHERE Id = ? "
            + "AND InventoryTab = 'EQUIPMENT_TAB' "
            + "AND COALESCE(trim(EquipInfo_EquipPart), '') <> '' LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Target item is not catalog equipment: " + itemId);
        }
      }
    }
  }

  private static String unexpiredClause(Connection connection) throws SQLException {
    if (!StockLedgerRows.hasColumn(connection, "character_inventory", "expire_time")) {
      return "";
    }
    return " AND (expire_time IS NULL OR trim(expire_time) = '' OR datetime(expire_time) > datetime('now'))";
  }

  private static TargetDice readSingleTargetDice(PreparedStatement query) throws SQLException {
    try (ResultSet rows = query.executeQuery()) {
      if (!rows.next()) {
        throw new BusinessRejectionException("Target dice not found for character");
      }
      long instanceId = rows.getLong(1);
      String itemId = rows.getString(2);
      if (rows.next() || itemId == null || itemId.isBlank()) {
        throw new BusinessRejectionException("Ambiguous or invalid dice target");
      }
      return new TargetDice(instanceId, itemId);
    }
  }

  private static ExistingState loadExistingState(
      Connection connection, int characterId, long instanceId) throws SQLException {
    String sql =
        "SELECT option_slot, event_option_id, reforge_count FROM p12_dice_reforge_state "
            + "WHERE character_id = ? AND instance_id = ? ORDER BY option_slot ASC";
    LinkedHashMap<Integer, String> options = new LinkedHashMap<>();
    int maxCount = 0;
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setLong(2, instanceId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          options.put(rows.getInt(1), rows.getString(2));
          maxCount = Math.max(maxCount, rows.getInt(3));
        }
      }
    }
    return new ExistingState(options, maxCount);
  }

  private static void validateLockedSlots(
      Set<Integer> lockedSlots, DiceRule rule, Map<Integer, String> existing) {
    if (lockedSlots.isEmpty()) {
      return;
    }
    if (!rule.allowLock()
        || lockedSlots.size() > rule.maxLockCount()
        || lockedSlots.size() >= rule.slotCount()) {
      throw new BusinessRejectionException("Option slot lock exceeds rule limits");
    }
    for (int slot : lockedSlots) {
      if (slot < 0 || slot >= rule.slotCount() || !existing.containsKey(slot)) {
        throw new BusinessRejectionException("Invalid or uninitialized locked option slot: " + slot);
      }
    }
  }

  private static List<P12StockSaveBridge.InventorySlotSync> deductMaterialsInTx(
      Connection connection, int characterId, long targetInstanceId, String materialItemId, int need)
      throws SQLException {
    List<MaterialStack> stacks = loadMaterialStacks(connection, characterId, targetInstanceId, materialItemId);
    Set<P12StockSaveBridge.InventorySlotSync> synced = new LinkedHashSet<>();
    int remaining = need;
    for (MaterialStack stack : stacks) {
      if (remaining <= 0) {
        break;
      }
      int take = Math.min(remaining, stack.stackCount());
      applyMaterialRowDeduction(connection, characterId, stack.rowId(), stack.stackCount(), take);
      synced.add(new P12StockSaveBridge.InventorySlotSync(stack.tab(), stack.slotIndex(), 0));
      remaining -= take;
    }
    if (remaining > 0) {
      throw new BusinessRejectionException("Insufficient reforge material: " + materialItemId);
    }
    return List.copyOf(synced);
  }

  private static List<MaterialStack> loadMaterialStacks(
      Connection connection, int characterId, long targetInstanceId, String materialItemId)
      throws SQLException {
    String tabExpr = StockLedgerRows.hasColumn(connection, "character_inventory", "tab") ? "tab" : "0";
    String sql =
        "SELECT id, " + tabExpr + ", slot_index, stack_count FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND equipped = 0 AND id != ? AND stack_count > 0"
            + unexpiredClause(connection)
            + " ORDER BY slot_index ASC, id ASC";
    List<MaterialStack> stacks = new ArrayList<>();
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setString(2, materialItemId);
      query.setLong(3, targetInstanceId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          stacks.add(
              new MaterialStack(rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getInt(4)));
        }
      }
    }
    return stacks;
  }

  private static void applyMaterialRowDeduction(
      Connection connection, int characterId, long rowId, int currentStack, int take)
      throws SQLException {
    if (take < currentStack) {
      String updateSql =
          "UPDATE character_inventory SET stack_count = stack_count - ? "
              + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count >= ?";
      try (PreparedStatement update = connection.prepareStatement(updateSql)) {
        update.setInt(1, take);
        update.setLong(2, rowId);
        update.setInt(3, characterId);
        update.setInt(4, take);
        if (update.executeUpdate() != 1) {
          throw new BusinessRejectionException("Concurrent material stack update failed");
        }
      }
      return;
    }
    String deleteSql =
        "DELETE FROM character_inventory "
            + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count = ?";
    try (PreparedStatement delete = connection.prepareStatement(deleteSql)) {
      delete.setLong(1, rowId);
      delete.setInt(2, characterId);
      delete.setInt(3, currentStack);
      if (delete.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent material stack delete failed");
      }
    }
  }

  private static Map<Integer, String> rollOptions(
      DiceRule rule, Set<Integer> lockedSlots, Map<Integer, String> existing) {
    LinkedHashMap<Integer, String> rolled = new LinkedHashMap<>(rule.slotCount() * 2);
    for (int slot = 0; slot < rule.slotCount(); slot++) {
      if (lockedSlots.contains(slot)) {
        rolled.put(slot, existing.get(slot));
      } else {
        rolled.put(slot, pickWeightedOption(rule));
      }
    }
    return Collections.unmodifiableMap(rolled);
  }

  private static String pickWeightedOption(DiceRule rule) {
    long target = RNG.nextLong(rule.totalWeight());
    long cursor = 0L;
    List<WeightedOption> pool = rule.optionPool();
    for (WeightedOption option : pool) {
      cursor += option.weight();
      if (target < cursor) {
        return option.eventOptionId();
      }
    }
    return pool.getLast().eventOptionId();
  }

  private static void persistOptionsInTx(
      Connection connection,
      int characterId,
      long instanceId,
      Map<Integer, String> optionsBySlot,
      int reforgeCount,
      long nowMillis)
      throws SQLException {
    String deleteSql =
        "DELETE FROM p12_dice_reforge_state WHERE character_id = ? AND instance_id = ?";
    try (PreparedStatement delete = connection.prepareStatement(deleteSql)) {
      delete.setInt(1, characterId);
      delete.setLong(2, instanceId);
      delete.executeUpdate();
    }
    String insertSql =
        "INSERT INTO p12_dice_reforge_state "
            + "(character_id, instance_id, option_slot, event_option_id, reforge_count, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?)";
    try (PreparedStatement insert = connection.prepareStatement(insertSql)) {
      for (Map.Entry<Integer, String> entry : optionsBySlot.entrySet()) {
        insert.setInt(1, characterId);
        insert.setLong(2, instanceId);
        insert.setInt(3, entry.getKey());
        insert.setString(4, entry.getValue());
        insert.setInt(5, reforgeCount);
        insert.setLong(6, nowMillis);
        if (insert.executeUpdate() != 1) {
          throw new BusinessRejectionException("Failed to persist dice reforge option");
        }
      }
    }
  }

  private static P12BinaryWireCodec.ContainerPayload encodeChangeEventOptions(
      Map<Integer, String> optionsBySlot) {
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(optionsBySlot.size());
    for (Map.Entry<Integer, String> entry : optionsBySlot.entrySet()) {
      byte[] keyBytes = new PacketWriter().u32(entry.getKey()).toByteArray();
      byte[] valueBytes = RoleListBuilder.wstr(entry.getValue());
      entries.add(Map.entry(keyBytes, valueBytes));
    }
    return P12BinaryWireCodec.ContainerPayload.mapOf(entries);
  }

  public static boolean matchesReforgePayload(Session clientSession, Packet packet) {
    if (clientSession == null || packet == null) {
      return false;
    }
    byte[] payload = EconomyEnvelope.body(clientSession, packet, MIN_BODY_BYTES, MAX_BODY_BYTES);
    return decodeRequest(payload) != null;
  }
}
