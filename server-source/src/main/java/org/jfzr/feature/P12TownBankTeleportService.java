/* 【模块职责】收敛 0x2D13 仓库到期解锁、0x5C02 商店回城传送与 0xD388 点券词条应用的门控与原子持久化。
 * 【上游入口与下游输出】由 P12InventoryTransformService 委托；通过 InventoryActionDao 与 P12WaveStateDao 落库并填充 overrides。
 * 【线程模型与不变量】阶段 A 对未验证 C2S 在线包 fail-closed 零写入；阶段 B 在单次 runAtomic 事务内原子提交或全量回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】未核实客户端载荷前严禁猜测字节偏移；改动后运行 P12TownConvenienceRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

final class P12TownBankTeleportService {
  private P12TownBankTeleportService() {}

  private record TeleportPlan(String targetVillage, String startingSector) {}

  private record CashOptionRule(String cashOptionId, String statusKey, double statusValue, String equipPart) {}

  private record CashOptionOutcome(
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots,
      boolean targetEquipped,
      long targetInstanceId) {}

  /** Phase A packet gate for 0x2D13 BankSystem::UnlockBankItemExpired (C2S wire layout unverified). */
  public static void handleUnlockBankExpired(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (isOfflineEmptyProbe(clientSession, packet)) {
      return;
    }
    if (!passesOnlineGuard(stateDao, characterId, clientSession)) {
      overrides.put("Result", 1);
      return;
    }
    // Fail-closed until JFZR.exe C2S payload layout for 0x2D13 is verified.
    overrides.put("Result", 1);
  }

  /** Phase A packet gate for 0x5C02 ShopSystem::TeleportToVillage (C2S wire layout unverified). */
  public static void handleShopTeleportVillage(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (isOfflineEmptyProbe(clientSession, packet)) {
      return;
    }
    if (!passesOnlineGuard(stateDao, characterId, clientSession)) {
      overrides.put("Result", 1);
      return;
    }
    // Fail-closed until JFZR.exe C2S payload layout for 0x5C02 is verified.
    overrides.put("Result", 1);
  }

  /** Phase A packet gate for 0xD388 ItemTransformSystem::ApplyCashOption (C2S wire layout unverified). */
  public static void handleApplyCashOption(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (isOfflineEmptyProbe(clientSession, packet)) {
      overrides.put("Result", 1);
      overrides.put("BlockExpiration", 0L);
      return;
    }
    if (!passesOnlineGuard(stateDao, characterId, clientSession)) {
      overrides.put("Result", 1);
      overrides.put("BlockExpiration", 0L);
      return;
    }
    // Fail-closed until JFZR.exe C2S payload layout for 0xD388 is verified.
    overrides.put("Result", 1);
    overrides.put("BlockExpiration", 0L);
  }

  /** Phase B atomic closed loop for 0x2D13 once C2S fields are decoded by a verified parser. */
  public static boolean unlockBankExpired(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int category,
      int page,
      int slot,
      long nowMillis,
      Map<String, Object> overrides) {
    if (!passesOnlineGuard(stateDao, characterId, clientSession)) {
      overrides.put("Result", 1);
      return false;
    }
    ensureBankLockTableCommitted(stateDao);
    try {
      stateDao.runAtomic(
          true,
          connection ->
              InventoryActionDao.unlockExpiredBankItemInTx(
                  connection, characterId, category, page, slot, nowMillis));
      overrides.put("Result", 0);
      return true;
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
      return false;
    }
  }

  /** Phase B atomic closed loop for 0x5C02 once C2S fields are decoded by a verified parser. */
  public static boolean shopTeleportVillage(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int fixedNpcHash,
      Map<String, Object> overrides) {
    if (!passesOnlineGuard(stateDao, characterId, clientSession)) {
      overrides.put("Result", 1);
      return false;
    }
    String visibleNpc = clientSession.visibleNpc(fixedNpcHash);
    if (visibleNpc == null || visibleNpc.isBlank()) {
      overrides.put("Result", 1);
      return false;
    }
    try {
      TeleportPlan plan =
          stateDao.runAtomic(
              true, connection -> executeShopTeleportInTx(connection, characterId, visibleNpc));
      overrides.put("Result", 0);
      overrides.put(
          P12StockSaveBridge.TELEPORT_VILLAGE_SYNC_KEY,
          new P12StockSaveBridge.VillageTravelSync(plan.targetVillage(), plan.startingSector()));
      return true;
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
      return false;
    }
  }

  /** Phase B atomic closed loop for 0xD388 once C2S fields are decoded by a verified parser. */
  public static boolean applyCashOption(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int cashTab,
      int cashSlot,
      long targetInstanceId,
      String cashOptionId,
      Map<String, Object> overrides) {
    if (!passesOnlineGuard(stateDao, characterId, clientSession)) {
      overrides.put("Result", 1);
      overrides.put("BlockExpiration", 0L);
      return false;
    }
    try {
      CashOptionOutcome outcome =
          stateDao.runAtomic(
              true,
              connection ->
                  executeCashOptionInTx(
                      connection, characterId, cashTab, cashSlot, targetInstanceId, cashOptionId));
      overrides.put("Result", 0);
      overrides.put("BlockExpiration", 0L);
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, outcome.syncedSlots());
      if (outcome.targetEquipped()) {
        overrides.put(
            P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY, outcome.targetInstanceId());
      }
      return true;
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
      overrides.put("BlockExpiration", 0L);
      return false;
    }
  }

  private static boolean isOfflineEmptyProbe(Session clientSession, Packet packet) {
    return clientSession != null
        && clientSession.channel() == null
        && packet != null
        && packet.bodyLength() == 0;
  }

  private static boolean passesOnlineGuard(
      P12WaveStateDao stateDao, int characterId, Session clientSession) {
    if (stateDao == null || stateDao.database() == null || clientSession == null || characterId <= 0) {
      return false;
    }
    if (!isOnlineTownAlive(clientSession)) {
      return false;
    }
    return P12StockSaveBridge.hasStockOwner(stateDao, characterId);
  }

  private static boolean isOnlineTownAlive(Session session) {
    if (session.channel() == null) {
      return true;
    }
    return session.villageEntry() && session.characterId() > 0 && session.combatPlayerHp() > 0.0;
  }

  private static void ensureBankLockTableCommitted(P12WaveStateDao stateDao) {
    try (Connection connection = stateDao.database().open()) {
      InventoryActionDao.ensureBankItemLockSchema(connection);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to ensure p12_bank_item_lock schema", failure);
    }
  }

  private static TeleportPlan executeShopTeleportInTx(
      Connection connection, int characterId, String visibleNpc) throws SQLException {
    String targetVillage = resolveShopTargetVillage(connection, visibleNpc);
    String startingSector = verifyVillageAndStartingSector(connection, targetVillage);
    verifyVillageLicense(connection, characterId, targetVillage);
    persistVillageProgress(connection, characterId, targetVillage);
    return new TeleportPlan(targetVillage, startingSector);
  }

  private static String resolveShopTargetVillage(Connection connection, String npcId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "FixedNpcInfo")
        || !relationExists(connection, "v_shop")) {
      throw new BusinessRejectionException("Shop SDB tables unavailable");
    }
    boolean hasShopRowId = TradeModels.columnExists(connection, "FixedNpcInfo", "Shop_row_id");
    String sql =
        hasShopRowId
            ? "SELECT s.TargetVillage FROM FixedNpcInfo f "
                + "JOIN v_shop s ON (s.shop_row_id = f.Shop_row_id OR s.shop_id = f.ShopId) "
                + "WHERE f.Id = ? LIMIT 1"
            : "SELECT s.TargetVillage FROM FixedNpcInfo f "
                + "JOIN v_shop s ON s.shop_id = f.ShopId WHERE f.Id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, npcId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("NPC is not a canonical teleport shop: " + npcId);
        }
        String village = rows.getString(1);
        if (village == null || village.isBlank()) {
          throw new BusinessRejectionException("Shop has no TargetVillage configured");
        }
        return village.trim();
      }
    }
  }

  private static boolean relationExists(Connection connection, String name) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, name);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static String verifyVillageAndStartingSector(Connection connection, String targetVillage)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "StageInfo")) {
      throw new BusinessRejectionException("StageInfo table unavailable");
    }
    String sql =
        "SELECT StartingSectorId FROM StageInfo WHERE Id = ? AND StageType = 'VILLAGE' LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, targetVillage);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Target is not a valid village: " + targetVillage);
        }
        String sector = rows.getString(1);
        if (sector == null || sector.isBlank()) {
          throw new BusinessRejectionException("Target village has no starting sector");
        }
        return sector.trim();
      }
    }
  }

  private static void verifyVillageLicense(
      Connection connection, int characterId, String targetVillage) throws SQLException {
    if (!TradeModels.tableExists(connection, "character_stage_license")) {
      throw new BusinessRejectionException("Stage license table unavailable");
    }
    String sql =
        "SELECT 1 FROM character_stage_license WHERE character_id = ? AND stage_id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setString(2, targetVillage);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Village not unlocked for character: " + targetVillage);
        }
      }
    }
  }

  private static void persistVillageProgress(
      Connection connection, int characterId, String targetVillage) throws SQLException {
    if (!TradeModels.tableExists(connection, "character_progress")) {
      throw new BusinessRejectionException("character_progress table unavailable");
    }
    String sql =
        """
        INSERT INTO character_progress
          (character_id, enter_count, current_village, last_enter_at)
        VALUES (?, 1, ?, datetime('now'))
        ON CONFLICT(character_id) DO UPDATE SET
          enter_count = character_progress.enter_count + 1,
          current_village = excluded.current_village,
          last_enter_at = excluded.last_enter_at
        """;
    try (PreparedStatement update = connection.prepareStatement(sql)) {
      update.setInt(1, characterId);
      update.setString(2, targetVillage);
      if (update.executeUpdate() != 1) {
        throw new BusinessRejectionException("Village progress did not persist");
      }
    }
  }

  private static CashOptionOutcome executeCashOptionInTx(
      Connection connection,
      int characterId,
      int cashTab,
      int cashSlot,
      long targetInstanceId,
      String cashOptionId)
      throws SQLException {
    if (cashOptionId == null || cashOptionId.isBlank() || targetInstanceId <= 0L) {
      throw new BusinessRejectionException("Invalid cash option request");
    }
    InventoryActionDao.ConsumedItem consumed =
        InventoryActionDao.consumeInventoryStackInTx(connection, characterId, cashTab, cashSlot, 1);
    if (consumed.rowId() == targetInstanceId) {
      throw new BusinessRejectionException("Cash option item cannot target itself");
    }
    CashOptionRule rule = loadCashOptionRule(connection, consumed.itemId(), cashOptionId);
    verifyTargetEquipPart(connection, characterId, targetInstanceId, rule.equipPart());
    InventoryActionDao.CashOptionTarget target =
        InventoryActionDao.applyCashOptionStatusInTx(
            connection, characterId, targetInstanceId, rule.cashOptionId(),
            rule.statusKey(), rule.statusValue());
    if (UnifiedGameLedgerRepository.enabled()) {
      var ledger =
          new UnifiedGameLedgerRepository(
              connection, P12InventoryTransformService.OP_APPLY_CASH_OPTION, null);
      ledger.consume(
          characterId,
          "cash_option",
          UnifiedGameLedgerRepository.item(consumed.itemId()),
          consumed.rowId(),
          1L,
          consumed.remaining());
    }
    List<P12StockSaveBridge.InventorySlotSync> synced = new ArrayList<>(2);
    synced.add(new P12StockSaveBridge.InventorySlotSync(consumed.tab(), consumed.slot(), 0));
    if (!target.equipped()) {
      synced.add(new P12StockSaveBridge.InventorySlotSync(target.tab(), target.slot(), 0));
    }
    return new CashOptionOutcome(List.copyOf(synced), target.equipped(), target.instanceId());
  }

  private static CashOptionRule loadCashOptionRule(
      Connection connection, String cashItemId, String requestedOptionId) throws SQLException {
    if (!TradeModels.tableExists(connection, "CashOptionTable")
        || !TradeModels.tableExists(connection, "CashOption")) {
      throw new BusinessRejectionException("CashOption SDB tables unavailable");
    }
    if (!TradeModels.columnExists(connection, "CashOption", "StatusKey")
        || !TradeModels.columnExists(connection, "CashOption", "StatusValue")) {
      throw new BusinessRejectionException("CashOption status columns unavailable");
    }
    boolean hasEquipPart = TradeModels.columnExists(connection, "CashOption", "EquipPart");
    String partCol = hasEquipPart ? ", o.EquipPart" : ", ''";
    String sql =
        "SELECT o.Id, o.StatusKey, o.StatusValue"
            + partCol
            + " FROM CashOptionTable c "
            + "JOIN CashOption o ON o.Id = c.CashOptionId "
            + "WHERE c.Id = ? AND o.Id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, cashItemId);
      query.setString(2, requestedOptionId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Cash item does not match CashOption rule");
        }
        String key = rows.getString(2);
        double value = rows.getDouble(3);
        String equipPart = rows.getString(4);
        if (key == null || key.isBlank() || !Double.isFinite(value)) {
          throw new BusinessRejectionException("Malformed CashOption status definition");
        }
        return new CashOptionRule(rows.getString(1), key.trim(), value, equipPart == null ? "" : equipPart.trim());
      }
    }
  }

  private static void verifyTargetEquipPart(
      Connection connection, int characterId, long targetInstanceId, String requiredPart)
      throws SQLException {
    if (requiredPart.isEmpty()) {
      return;
    }
    if (!TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_EquipPart")) {
      throw new BusinessRejectionException("ItemInfo equip part metadata unavailable");
    }
    String sql =
        "SELECT i.EquipInfo_EquipPart FROM character_inventory v "
            + "JOIN ItemInfo i ON i.row_id = v.item_row_id AND i.Id = v.item_id "
            + "WHERE v.id = ? AND v.character_id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, targetInstanceId);
      query.setInt(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Target item metadata missing");
        }
        String actual = rows.getString(1);
        if (actual == null || !requiredPart.equalsIgnoreCase(actual.trim())) {
          throw new BusinessRejectionException("Target equipment part does not match CashOption");
        }
      }
    }
  }
}
