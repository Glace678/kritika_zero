/* 【模块职责】实现星纹刻印碎片(0x1BF1)、星纹升级(0xD7DA)与只读星纹状态查询闭环。
 * 【上游入口与下游输出】P12InventoryTransformService 委托调用；单事务更新 character_inventory、game_character 与星纹规范化表，输出 StarEngraveData。
 * 【线程模型与不变量】无共享可变业务状态；独立 DDL 提交后才进入业务事务，缺配或校验失败整事务回滚并置 Result=1。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更扣费、状态机或隔离库兼容后运行 StarEngraveServiceRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.protocol.P12ItemWireHelper;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

/**
 * Authoritative server-side service for {@code 0x1BF1 StarEngraveMakingPiece} and
 * {@code 0xD7DA StarEngraveLevelUp}, plus read-only {@link P12ItemWireHelper.StarEngraveData}
 * loading for relogin and future {@code 0x0020} wire synchronization.
 */
public final class StarEngraveService {
  private static final int MAKE_PIECE_PAYLOAD_BYTES = 12;
  private static final int LEVEL_UP_PAYLOAD_BYTES = 8;
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();

  private static volatile DoubleSupplier randomRollSupplier = SECURE_RANDOM::nextDouble;

  private StarEngraveService() {}

  private record MakePieceRequest(long itemRowId, int pieceSlot) {}

  private record LevelUpRequest(long itemRowId) {}

  private record PieceState(boolean active, int attemptCount) {}

  private record MaterialRow(long rowId, int tab, int slotIndex, int stackCount) {}

  private record TargetEquipment(long itemRowId, int tab, int slotIndex, boolean equipped) {}

  private record MakePieceOutcome(
      int result,
      boolean makeSuccess,
      boolean goldDeducted,
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots,
      long equipStatusRefreshTargetId) {}

  private record LevelUpOutcome(
      int result,
      boolean goldDeducted,
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots,
      long equipStatusRefreshTargetId) {}

  static void setRandomRollSupplierForTest(DoubleSupplier supplier) {
    randomRollSupplier = supplier != null ? supplier : SECURE_RANDOM::nextDouble;
  }

  static void resetRandomRollSupplierForTest() {
    randomRollSupplier = SECURE_RANDOM::nextDouble;
  }

  public static byte[] encodeMakePieceRequest(long itemRowId, int pieceSlot) {
    return new PacketWriter().u64(itemRowId).u32(Integer.toUnsignedLong(pieceSlot)).toByteArray();
  }

  public static byte[] encodeLevelUpRequest(long itemRowId) {
    return new PacketWriter().u64(itemRowId).toByteArray();
  }

  public static void makePiece(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    if (!isEntryAllowed(stateDao, characterId, clientSession, packet)) {
      rejectMakePiece(overrides);
      return;
    }
    StarEngraveSchema.ensureStarEngraveSchema(stateDao);
    MakePieceRequest request = decodeMakePieceRequest(clientSession, packet);
    if (request == null) {
      rejectMakePiece(overrides);
      return;
    }
    MakePieceOutcome outcome = executeMakePieceTx(stateDao, characterId, request);
    overrides.put("Result", outcome.result());
    overrides.put("IsMakeSuccess", outcome.makeSuccess());
    if (outcome.goldDeducted()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    if (!outcome.syncedSlots().isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, outcome.syncedSlots());
    }
    if (outcome.equipStatusRefreshTargetId() > 0L) {
      overrides.put(
          P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY,
          outcome.equipStatusRefreshTargetId());
    }
  }

  public static void levelUp(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    if (!isEntryAllowed(stateDao, characterId, clientSession, packet)) {
      overrides.put("Result", 1);
      return;
    }
    StarEngraveSchema.ensureStarEngraveSchema(stateDao);
    LevelUpRequest request = decodeLevelUpRequest(clientSession, packet);
    if (request == null) {
      overrides.put("Result", 1);
      return;
    }
    LevelUpOutcome outcome = executeLevelUpTx(stateDao, characterId, request);
    overrides.put("Result", outcome.result());
    if (outcome.goldDeducted()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    if (!outcome.syncedSlots().isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, outcome.syncedSlots());
    }
    if (outcome.equipStatusRefreshTargetId() > 0L) {
      overrides.put(
          P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY,
          outcome.equipStatusRefreshTargetId());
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

  public static P12ItemWireHelper.StarEngraveData loadStarEngraveData(
      P12WaveStateDao stateDao, int characterId, long itemRowId) {
    if (stateDao == null || stateDao.database() == null || characterId <= 0 || itemRowId <= 0L) {
      return new P12ItemWireHelper.StarEngraveData(0, Map.of());
    }
    if (stateDao.usesBatchEngine()) {
      stateDao.flush();
    }
    try (Connection connection = stateDao.database().open()) {
      if (!TradeModels.tableExists(connection, "p12_item_star_engrave")
          || !TradeModels.tableExists(connection, "p12_item_star_engrave_pieces")) {
        return new P12ItemWireHelper.StarEngraveData(0, Map.of());
      }
      int level = StarEngraveSchema.loadStarLevel(connection, characterId, itemRowId);
      Map<Integer, P12ItemWireHelper.PieceInfo> pieces =
          StarEngraveSchema.loadAllPieces(connection, characterId, itemRowId);
      return new P12ItemWireHelper.StarEngraveData(level, pieces);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load StarEngraveData", failure);
    }
  }

  public static Map<Long, P12ItemWireHelper.StarEngraveData> loadCharacterStarEngraveData(
      Connection connection, int characterId) throws SQLException {
    return StarEngraveSchema.loadAllStarEngraveData(connection, characterId);
  }

  public static Map<Long, P12ItemWireHelper.StarEngraveData> loadCharacterStarEngraveData(
      P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || stateDao.database() == null || characterId <= 0) {
      return Map.of();
    }
    if (stateDao.usesBatchEngine()) {
      stateDao.flush();
    }
    try (Connection connection = stateDao.database().open()) {
      return StarEngraveSchema.loadAllStarEngraveData(connection, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to batch load StarEngraveData", failure);
    }
  }

  public static Optional<P12ItemWireHelper.StarEngraveData> loadStarEngraveDataByRowId(
      Connection connection, long itemRowId) throws SQLException {
    return StarEngraveSchema.loadStarEngraveDataByRowId(connection, itemRowId);
  }

  private static MakePieceOutcome executeMakePieceTx(
      P12WaveStateDao stateDao, int characterId, MakePieceRequest request) {
    long nowMillis = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true, conn -> applyMakePieceInTx(conn, characterId, request, nowMillis));
    } catch (BusinessRejectionException rejected) {
      return new MakePieceOutcome(1, false, false, List.of(), 0L);
    }
  }

  private static MakePieceOutcome applyMakePieceInTx(
      Connection conn, int characterId, MakePieceRequest request, long nowMillis) throws SQLException {
    if (!hasStockTables(conn)) {
      return new MakePieceOutcome(1, false, false, List.of(), 0L);
    }
    if (!StockLedgerRows.hasStockCharacter(conn, characterId)) {
      throw new BusinessRejectionException("Unknown stock character");
    }
    StarEngraveRuleCatalog.RuleSet ruleSet = requireRuleSet();
    TargetEquipment target = assertOwnsItemInTx(conn, characterId, request.itemRowId());
    int currentLevel = StarEngraveSchema.loadStarLevel(conn, characterId, request.itemRowId());
    StarEngraveRuleCatalog.PieceRule pieceRule = requireLevelRule(ruleSet, currentLevel).pieceRule();
    if (request.pieceSlot() < 0 || request.pieceSlot() >= pieceRule.requiredPieces()) {
      throw new BusinessRejectionException("StarEngrave piece slot out of range");
    }
    PieceState existing = loadPieceStateInTx(conn, characterId, request.itemRowId(), request.pieceSlot());
    if (existing.active()) {
      throw new BusinessRejectionException("StarEngrave piece already active");
    }
    List<P12StockSaveBridge.InventorySlotSync> materialSlots =
        consumeMaterialsInTx(conn, characterId, request.itemRowId(), pieceRule.materials());
    boolean goldDeducted = deductGoldIfNeededInTx(conn, characterId, pieceRule.goldCost());
    double rate = pieceRule.successRateForAttempt(existing.attemptCount());
    boolean success = rate >= 1.0 || (rate > 0.0 && randomRollSupplier.getAsDouble() < rate);
    upsertStarLevelInTx(conn, characterId, request.itemRowId(), currentLevel, nowMillis);
    upsertPieceStateInTx(
        conn, characterId, request.itemRowId(), request.pieceSlot(), success, existing.attemptCount() + 1, nowMillis);
    return new MakePieceOutcome(
        0,
        success,
        goldDeducted,
        mergeTargetSlot(materialSlots, target),
        target.equipped() ? target.itemRowId() : 0L);
  }

  private static LevelUpOutcome executeLevelUpTx(
      P12WaveStateDao stateDao, int characterId, LevelUpRequest request) {
    long nowMillis = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true, conn -> applyLevelUpInTx(conn, characterId, request, nowMillis));
    } catch (BusinessRejectionException rejected) {
      return new LevelUpOutcome(1, false, List.of(), 0L);
    }
  }

  private static LevelUpOutcome applyLevelUpInTx(
      Connection conn, int characterId, LevelUpRequest request, long nowMillis) throws SQLException {
    if (!hasStockTables(conn)) {
      return new LevelUpOutcome(1, false, List.of(), 0L);
    }
    if (!StockLedgerRows.hasStockCharacter(conn, characterId)) {
      throw new BusinessRejectionException("Unknown stock character");
    }
    StarEngraveRuleCatalog.RuleSet ruleSet = requireRuleSet();
    TargetEquipment target = assertOwnsItemInTx(conn, characterId, request.itemRowId());
    int currentLevel = StarEngraveSchema.loadStarLevel(conn, characterId, request.itemRowId());
    StarEngraveRuleCatalog.LevelRule levelRule = requireLevelRule(ruleSet, currentLevel);
    assertAllPiecesActiveInTx(
        conn, characterId, request.itemRowId(), levelRule.pieceRule().requiredPieces());
    StarEngraveRuleCatalog.LevelUpRule levelUpRule = levelRule.levelUpRule();
    List<P12StockSaveBridge.InventorySlotSync> materialSlots =
        consumeMaterialsInTx(conn, characterId, request.itemRowId(), levelUpRule.materials());
    boolean goldDeducted = deductGoldIfNeededInTx(conn, characterId, levelUpRule.goldCost());
    upsertStarLevelInTx(conn, characterId, request.itemRowId(), currentLevel + 1, nowMillis);
    resetPiecesInTx(conn, characterId, request.itemRowId());
    return new LevelUpOutcome(
        0,
        goldDeducted,
        mergeTargetSlot(materialSlots, target),
        target.equipped() ? target.itemRowId() : 0L);
  }

  private static List<P12StockSaveBridge.InventorySlotSync> mergeTargetSlot(
      List<P12StockSaveBridge.InventorySlotSync> materialSlots, TargetEquipment target) {
    if (target.equipped() || target.slotIndex() < 0) {
      return materialSlots;
    }
    Set<P12StockSaveBridge.InventorySlotSync> merged = new LinkedHashSet<>(materialSlots);
    merged.add(new P12StockSaveBridge.InventorySlotSync(target.tab(), target.slotIndex(), 0));
    return List.copyOf(merged);
  }

  private static void resetPiecesInTx(Connection conn, int characterId, long itemRowId)
      throws SQLException {
    String sql =
        "DELETE FROM p12_item_star_engrave_pieces WHERE character_id = ? AND item_row_id = ?";
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setLong(2, itemRowId);
      statement.executeUpdate();
    }
  }

  private static StarEngraveRuleCatalog.RuleSet requireRuleSet() {
    Optional<StarEngraveRuleCatalog.RuleSet> catalogOpt = StarEngraveRuleCatalog.current();
    if (catalogOpt.isEmpty()) {
      throw new BusinessRejectionException("StarEngraveInfo.xml not loaded");
    }
    return catalogOpt.get();
  }

  private static StarEngraveRuleCatalog.LevelRule requireLevelRule(
      StarEngraveRuleCatalog.RuleSet ruleSet, int currentLevel) {
    return ruleSet
        .ruleForLevel(currentLevel)
        .orElseThrow(() -> new BusinessRejectionException("StarEngrave max level reached"));
  }

  private static MakePieceRequest decodeMakePieceRequest(Session clientSession, Packet packet) {
    byte[] payload = EconomyEnvelope.body(
        clientSession, packet, MAKE_PIECE_PAYLOAD_BYTES, MAKE_PIECE_PAYLOAD_BYTES);
    if (payload == null) {
      return null;
    }
    PacketReader reader = new PacketReader(payload);
    long itemRowId = reader.u64();
    int pieceSlot = (int) reader.u32();
    return itemRowId > 0L && pieceSlot >= 0 ? new MakePieceRequest(itemRowId, pieceSlot) : null;
  }

  private static LevelUpRequest decodeLevelUpRequest(Session clientSession, Packet packet) {
    byte[] payload = EconomyEnvelope.body(
        clientSession, packet, LEVEL_UP_PAYLOAD_BYTES, LEVEL_UP_PAYLOAD_BYTES);
    if (payload == null) {
      return null;
    }
    long itemRowId = new PacketReader(payload).u64();
    return itemRowId > 0L ? new LevelUpRequest(itemRowId) : null;
  }

  private static boolean hasStockTables(Connection conn) throws SQLException {
    return TradeModels.tableExists(conn, "game_character")
        && TradeModels.tableExists(conn, "character_inventory");
  }

  private static TargetEquipment assertOwnsItemInTx(Connection conn, int characterId, long itemRowId)
      throws SQLException {
    boolean hasTab = StockLedgerRows.hasColumn(conn, "character_inventory", "tab");
    String tabExpr = hasTab ? "tab" : "0";
    String tabClause = hasTab ? " AND (tab = 0 OR equipped = 1)" : "";
    String sql =
        "SELECT item_id, " + tabExpr + ", slot_index, equipped FROM character_inventory "
            + "WHERE id = ? AND character_id = ? AND stack_count = 1"
            + tabClause
            + unexpiredClause(conn)
            + " LIMIT 1";
    String itemId;
    int tab;
    int slotIndex;
    boolean equipped;
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, itemRowId);
      query.setInt(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Target item not eligible for StarEngrave");
        }
        itemId = rows.getString(1);
        tab = rows.getInt(2);
        slotIndex = rows.getInt(3);
        equipped = rows.getInt(4) != 0;
      }
    }
    if (itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("Target item id is blank");
    }
    assertEquipmentInItemInfo(conn, itemId);
    return new TargetEquipment(itemRowId, tab, slotIndex, equipped);
  }

  private static void assertEquipmentInItemInfo(Connection conn, String itemId) throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")) {
      return;
    }
    boolean hasTab = TradeModels.columnExists(conn, "ItemInfo", "InventoryTab");
    boolean hasEquipPart = TradeModels.columnExists(conn, "ItemInfo", "EquipInfo_EquipPart");
    String predicate;
    if (hasTab && hasEquipPart) {
      predicate = "(InventoryTab = 'EQUIPMENT_TAB' OR COALESCE(trim(EquipInfo_EquipPart), '') <> '')";
    } else if (hasTab) {
      predicate = "InventoryTab = 'EQUIPMENT_TAB'";
    } else if (hasEquipPart) {
      predicate = "COALESCE(trim(EquipInfo_EquipPart), '') <> ''";
    } else {
      return;
    }
    String sql = "SELECT 1 FROM ItemInfo WHERE Id = ? AND " + predicate + " LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Target item is not equipment: " + itemId);
        }
      }
    }
  }

  private static String unexpiredClause(Connection conn) throws SQLException {
    if (!StockLedgerRows.hasColumn(conn, "character_inventory", "expire_time")) {
      return "";
    }
    return " AND (expire_time IS NULL OR trim(expire_time) = '' OR datetime(expire_time) > datetime('now'))";
  }

  private static int loadStarLevelInTx(Connection conn, int characterId, long itemRowId)
      throws SQLException {
    String sql =
        "SELECT star_level FROM p12_item_star_engrave WHERE character_id = ? AND item_row_id = ?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setLong(2, itemRowId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static PieceState loadPieceStateInTx(
      Connection conn, int characterId, long itemRowId, int pieceSlot) throws SQLException {
    String sql =
        "SELECT active, attempt_count FROM p12_item_star_engrave_pieces "
            + "WHERE character_id = ? AND item_row_id = ? AND piece_slot = ?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setLong(2, itemRowId);
      query.setInt(3, pieceSlot);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? new PieceState(rows.getInt(1) == 1, rows.getInt(2)) : new PieceState(false, 0);
      }
    }
  }

  private static void assertAllPiecesActiveInTx(
      Connection conn, int characterId, long itemRowId, int requiredPieces) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM p12_item_star_engrave_pieces "
            + "WHERE character_id = ? AND item_row_id = ? AND active = 1 "
            + "AND piece_slot >= 0 AND piece_slot < ?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setLong(2, itemRowId);
      query.setInt(3, requiredPieces);
      try (ResultSet rows = query.executeQuery()) {
        int activeCount = rows.next() ? rows.getInt(1) : 0;
        if (activeCount != requiredPieces) {
          throw new BusinessRejectionException("Not all StarEngrave pieces are active");
        }
      }
    }
  }

  private static List<P12StockSaveBridge.InventorySlotSync> consumeMaterialsInTx(
      Connection conn, int characterId, long targetItemRowId,
      List<StarEngraveRuleCatalog.MaterialCost> materials) throws SQLException {
    Set<P12StockSaveBridge.InventorySlotSync> synced = new LinkedHashSet<>();
    for (StarEngraveRuleCatalog.MaterialCost cost : materials) {
      consumeSingleMaterialInTx(conn, characterId, targetItemRowId, cost.itemId(), cost.count(), synced);
    }
    return List.copyOf(synced);
  }

  private static void consumeSingleMaterialInTx(
      Connection conn, int characterId, long targetItemRowId, String itemId, int requiredCount,
      Set<P12StockSaveBridge.InventorySlotSync> synced)
      throws SQLException {
    List<MaterialRow> rows = findMaterialRowsInTx(conn, characterId, targetItemRowId, itemId);
    int remaining = requiredCount;
    for (MaterialRow row : rows) {
      if (remaining <= 0) {
        break;
      }
      int take = Math.min(remaining, row.stackCount());
      deductMaterialRowInTx(conn, characterId, row.rowId(), row.stackCount(), take);
      synced.add(new P12StockSaveBridge.InventorySlotSync(row.tab(), row.slotIndex(), 0));
      remaining -= take;
    }
    if (remaining > 0) {
      throw new BusinessRejectionException("Insufficient material: " + itemId);
    }
  }

  private static List<MaterialRow> findMaterialRowsInTx(
      Connection conn, int characterId, long targetItemRowId, String itemId) throws SQLException {
    String tabExpr = StockLedgerRows.hasColumn(conn, "character_inventory", "tab") ? "tab" : "0";
    String sql =
        "SELECT id, " + tabExpr + ", slot_index, stack_count FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND id <> ? AND equipped = 0 AND stack_count > 0"
            + unexpiredClause(conn)
            + " ORDER BY slot_index ASC, id ASC";
    List<MaterialRow> result = new ArrayList<>();
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setString(2, itemId);
      query.setLong(3, targetItemRowId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          result.add(new MaterialRow(rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getInt(4)));
        }
      }
    }
    return result;
  }

  private static void deductMaterialRowInTx(
      Connection conn, int characterId, long rowId, int currentStack, int take) throws SQLException {
    if (take < currentStack) {
      String updateSql =
          "UPDATE character_inventory SET stack_count = stack_count - ? "
              + "WHERE id = ? AND character_id = ? AND stack_count >= ?";
      try (PreparedStatement update = conn.prepareStatement(updateSql)) {
        update.setInt(1, take);
        update.setLong(2, rowId);
        update.setInt(3, characterId);
        update.setInt(4, take);
        if (update.executeUpdate() != 1) {
          throw new BusinessRejectionException("Concurrent material update detected");
        }
      }
      return;
    }
    String deleteSql =
        "DELETE FROM character_inventory WHERE id = ? AND character_id = ? AND stack_count >= ?";
    try (PreparedStatement delete = conn.prepareStatement(deleteSql)) {
      delete.setLong(1, rowId);
      delete.setInt(2, characterId);
      delete.setInt(3, take);
      if (delete.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent material delete detected");
      }
    }
  }

  private static boolean deductGoldIfNeededInTx(Connection conn, int characterId, long goldCost)
      throws SQLException {
    if (goldCost <= 0L) {
      return false;
    }
    StockLedgerRows.adjustCharacterWallet(conn, characterId, -goldCost, 0L);
    return true;
  }

  private static void upsertStarLevelInTx(
      Connection conn, int characterId, long itemRowId, int starLevel, long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_item_star_engrave (character_id, item_row_id, star_level, updated_at) "
            + "VALUES (?, ?, ?, ?) "
            + "ON CONFLICT(character_id, item_row_id) DO UPDATE SET "
            + "star_level = excluded.star_level, updated_at = excluded.updated_at";
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setLong(2, itemRowId);
      statement.setInt(3, starLevel);
      statement.setLong(4, nowMillis);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("Failed to upsert p12_item_star_engrave");
      }
    }
  }

  private static void upsertPieceStateInTx(
      Connection conn, int characterId, long itemRowId,
      int pieceSlot, boolean active, int attemptCount, long nowMillis) throws SQLException {
    String sql =
        "INSERT INTO p12_item_star_engrave_pieces "
            + "(character_id, item_row_id, piece_slot, active, attempt_count, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, item_row_id, piece_slot) DO UPDATE SET "
            + "active = excluded.active, attempt_count = excluded.attempt_count, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setLong(2, itemRowId);
      statement.setInt(3, pieceSlot);
      statement.setInt(4, active ? 1 : 0);
      statement.setInt(5, attemptCount);
      statement.setLong(6, nowMillis);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("Failed to upsert p12_item_star_engrave_pieces");
      }
    }
  }

  private static void rejectMakePiece(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("IsMakeSuccess", false);
  }
}
