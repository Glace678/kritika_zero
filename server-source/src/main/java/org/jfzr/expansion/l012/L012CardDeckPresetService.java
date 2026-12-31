// 【模块职责】管理多预设卡组槽位存储、四重零信任白名单校验、悬空槽位自愈、协同摘要重算及镜像同步至 p9_card_deck_slot。
// 【上下游】由卡组预设路由与 L012CardDisassembleGuard 调用；委托 L012CardDeckPresetStore 读写并刷新 CollectionPassiveService。
// 【线程模型与不变量】所有写操作在单一 SQLite WriteTxn 内原子提交或回滚；只读接口严禁写库；同预设内唯一卡防重。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整预设上限或校验顺序前先核 INV-07；改后运行 L012DeckPresetAndSynergyTest。
package org.jfzr.expansion.l012;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.feature.CardDeckSupport;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.WriteTxn;

public final class L012CardDeckPresetService {
  public static final int MAX_PRESETS = 5;
  public static final int MAX_DECK_SLOTS = CardDeckSupport.MAX_DECK_SLOTS;

  public record PresetSlot(
      int presetIndex,
      int slotIndex,
      String cardId,
      int count,
      int level,
      int wins,
      int draws,
      int losses) {}

  public record ActiveDeckSnapshot(
      int activePreset, List<PresetSlot> slots, L012CardSynergyCalculator.SynergyResult synergy) {}

  private L012CardDeckPresetService() {}

  public static void ensureSchema(Connection connection) throws SQLException {
    L012CardDeckPresetStore.ensureSchema(connection, MAX_PRESETS, MAX_DECK_SLOTS);
  }

  public static void equipSlot(
      Database db,
      long accountId,
      int presetIndex,
      int slotIndex,
      String cardId,
      String resourceRoot,
      long nowSec)
      throws SQLException {
    require(db != null && accountId > 0, "invalid database or accountId");
    require(presetIndex >= 0 && presetIndex < MAX_PRESETS, "presetIndex out of range");
    require(slotIndex >= 0 && slotIndex < MAX_DECK_SLOTS, "slotIndex out of range");
    require(cardId != null && !cardId.isBlank(), "cardId must not be blank");
    boolean invalidated = false;
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      ensureSchema(connection);
      validateZeroTrustEquip(connection, accountId, presetIndex, slotIndex, cardId);
      L012CardDeckPresetStore.exec(
          connection,
          "INSERT INTO l012_card_deck_preset_slot(account_id,preset_index,slot_index,card_id,"
              + "updated_at) VALUES(?,?,?,?,?) ON CONFLICT(account_id,preset_index,slot_index)"
              + " DO UPDATE SET card_id=excluded.card_id,updated_at=excluded.updated_at",
          accountId, presetIndex, slotIndex, cardId, nowSec);
      int active = L012CardDeckPresetStore.ensureActivePresetRow(connection, accountId, nowSec);
      if (active == presetIndex) {
        mirrorActivePresetInTxn(connection, accountId, active, resourceRoot, nowSec);
        invalidated = true;
      }
      tx.commit();
    }
    if (invalidated) {
      CollectionPassiveService.invalidateAccount(accountId);
    }
  }

  public static void unequipSlot(
      Database db, long accountId, int presetIndex, int slotIndex, String resourceRoot, long nowSec)
      throws SQLException {
    require(db != null && accountId > 0, "invalid database or accountId");
    require(presetIndex >= 0 && presetIndex < MAX_PRESETS, "presetIndex out of range");
    require(slotIndex >= 0 && slotIndex < MAX_DECK_SLOTS, "slotIndex out of range");
    boolean invalidated = false;
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      ensureSchema(connection);
      int deleted =
          L012CardDeckPresetStore.exec(
              connection,
              "DELETE FROM l012_card_deck_preset_slot"
                  + " WHERE account_id=? AND preset_index=? AND slot_index=?",
              accountId, presetIndex, slotIndex);
      require(deleted == 1, "preset slot is empty");
      int active = L012CardDeckPresetStore.ensureActivePresetRow(connection, accountId, nowSec);
      if (active == presetIndex) {
        mirrorActivePresetInTxn(connection, accountId, active, resourceRoot, nowSec);
        invalidated = true;
      }
      tx.commit();
    }
    if (invalidated) {
      CollectionPassiveService.invalidateAccount(accountId);
    }
  }

  public static ActiveDeckSnapshot switchActivePreset(
      Database db, long accountId, int targetPresetIndex, String resourceRoot, long nowSec)
      throws SQLException {
    require(db != null && accountId > 0, "invalid database or accountId");
    require(targetPresetIndex >= 0 && targetPresetIndex < MAX_PRESETS, "presetIndex out of range");
    ActiveDeckSnapshot snapshot;
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      ensureSchema(connection);
      pruneAndValidatePresetBeforeSwitch(connection, accountId, targetPresetIndex);
      L012CardDeckPresetStore.exec(
          connection,
          "INSERT INTO l012_card_deck_active_preset(account_id,active_preset,updated_at)"
              + " VALUES(?,?,?) ON CONFLICT(account_id)"
              + " DO UPDATE SET active_preset=excluded.active_preset,"
              + "updated_at=excluded.updated_at",
          accountId, targetPresetIndex, nowSec);
      snapshot =
          mirrorActivePresetInTxn(connection, accountId, targetPresetIndex, resourceRoot, nowSec);
      tx.commit();
    }
    CollectionPassiveService.invalidateAccount(accountId);
    return snapshot;
  }

  /**
   * 事务内重算账号当前激活卡组的星级缩放与协同被动摘要并覆写 p9_card_deck_summary。
   * 优先读取 l012_card_deck_preset_slot（激活预设），若账号尚未使用多预设表则回退读取 p9_card_deck_slot。
   */
  public static void refreshDeckSummaryInTxn(
      Connection connection, long accountId, String resourceRoot) throws SQLException {
    if (connection == null
        || accountId <= 0
        || !L012CardDeckPresetStore.tableExists(connection, "p9_card_deck_summary")
        || !L012CardDeckPresetStore.tableExists(connection, "account_login_card")) {
      return;
    }
    List<PresetSlot> slots = readActiveSlotsForRefresh(connection, accountId);
    if (slots == null) {
      return;
    }
    L012CardSynergyCalculator.SynergyResult synergy = calculateSynergyForSlots(slots, resourceRoot);
    L012CardDeckPresetStore.persistMirrorSummary(connection, accountId, slots, synergy);
  }

  public static int activePreset(Database db, long accountId) throws SQLException {
    if (db == null || accountId <= 0) {
      return 0;
    }
    try (Connection connection = db.open()) {
      if (!L012CardDeckPresetStore.tableExists(connection, "l012_card_deck_active_preset")) {
        return 0;
      }
      return L012CardDeckPresetStore.readActivePresetOrDefault(connection, accountId);
    }
  }

  public static List<PresetSlot> listPresetSlots(Database db, long accountId, int presetIndex)
      throws SQLException {
    require(presetIndex >= 0 && presetIndex < MAX_PRESETS, "presetIndex out of range");
    if (db == null || accountId <= 0) {
      return List.of();
    }
    try (Connection connection = db.open()) {
      if (!L012CardDeckPresetStore.tableExists(connection, "l012_card_deck_preset_slot")
          || !L012CardDeckPresetStore.tableExists(connection, "account_login_card")) {
        return List.of();
      }
      return L012CardDeckPresetStore.readPresetSlots(connection, accountId, presetIndex);
    }
  }

  public static L012CardSynergyCalculator.SynergyResult evaluateActiveSynergy(
      Database db, long accountId, String resourceRoot) throws SQLException {
    if (db == null || accountId <= 0) {
      return emptySynergy();
    }
    try (Connection connection = db.open()) {
      if (!L012CardDeckPresetStore.tableExists(connection, "l012_card_deck_preset_slot")
          || !L012CardDeckPresetStore.tableExists(connection, "account_login_card")) {
        return emptySynergy();
      }
      int active =
          L012CardDeckPresetStore.tableExists(connection, "l012_card_deck_active_preset")
              ? L012CardDeckPresetStore.readActivePresetOrDefault(connection, accountId)
              : 0;
      List<PresetSlot> slots =
          L012CardDeckPresetStore.readPresetSlots(connection, accountId, active);
      return calculateSynergyForSlots(slots, resourceRoot);
    }
  }

  private static List<PresetSlot> readActiveSlotsForRefresh(Connection connection, long accountId)
      throws SQLException {
    boolean hasPresetTable =
        L012CardDeckPresetStore.tableExists(connection, "l012_card_deck_preset_slot");
    boolean hasLegacyTable =
        L012CardDeckPresetStore.tableExists(connection, "p9_card_deck_slot");
    if (!hasPresetTable && !hasLegacyTable) {
      return null;
    }
    if (hasPresetTable) {
      boolean hasActiveTable =
          L012CardDeckPresetStore.tableExists(connection, "l012_card_deck_active_preset");
      int active =
          hasActiveTable
              ? L012CardDeckPresetStore.readActivePresetOrDefault(connection, accountId)
              : 0;
      List<PresetSlot> presetSlots =
          L012CardDeckPresetStore.readPresetSlots(connection, accountId, active);
      if (!presetSlots.isEmpty() || !hasLegacyTable) {
        return presetSlots;
      }
      long activeRows =
          hasActiveTable
              ? L012CardDeckPresetStore.scalarLong(
                  connection,
                  "SELECT count(*) FROM l012_card_deck_active_preset WHERE account_id=?",
                  accountId)
              : 0L;
      if (activeRows > 0L) {
        return presetSlots;
      }
    }
    return L012CardDeckPresetStore.readLegacyDeckSlots(connection, accountId);
  }

  private static void validateZeroTrustEquip(
      Connection connection, long accountId, int presetIndex, int slotIndex, String cardId)
      throws SQLException {
    require(
        L012AutoBattleOwnershipGuard.isCardOwnedAndWhitelisted(connection, accountId, cardId),
        "card rejected by catalog whitelist or ownership check");
    long duplicateCount =
        L012CardDeckPresetStore.scalarLong(
            connection,
            "SELECT count(*) FROM l012_card_deck_preset_slot"
                + " WHERE account_id=? AND preset_index=? AND card_id=? AND slot_index<>?",
            accountId, presetIndex, cardId, slotIndex);
    require(duplicateCount == 0, "duplicate unique card in preset");
  }

  private static void pruneAndValidatePresetBeforeSwitch(
      Connection connection, long accountId, int presetIndex) throws SQLException {
    List<Integer> danglingSlots = new ArrayList<>();
    Set<String> uniqueCards = new LinkedHashSet<>();
    String sql =
        "SELECT slot_index, card_id FROM l012_card_deck_preset_slot"
            + " WHERE account_id=? AND preset_index=? ORDER BY slot_index";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setInt(2, presetIndex);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int slot = rs.getInt(1);
          String cardId = rs.getString(2);
          boolean owned =
              slot >= 0
                  && slot < MAX_DECK_SLOTS
                  && L012AutoBattleOwnershipGuard.isCardOwnedAndWhitelisted(
                      connection, accountId, cardId);
          if (!owned || !uniqueCards.add(cardId)) {
            danglingSlots.add(slot);
          }
        }
      }
    }
    for (int danglingSlot : danglingSlots) {
      L012CardDeckPresetStore.exec(
          connection,
          "DELETE FROM l012_card_deck_preset_slot"
              + " WHERE account_id=? AND preset_index=? AND slot_index=?",
          accountId, presetIndex, danglingSlot);
    }
  }

  private static ActiveDeckSnapshot mirrorActivePresetInTxn(
      Connection connection, long accountId, int activePreset, String resourceRoot, long nowSec)
      throws SQLException {
    List<PresetSlot> slots =
        L012CardDeckPresetStore.readPresetSlots(connection, accountId, activePreset);
    L012CardDeckPresetStore.exec(
        connection, "DELETE FROM p9_card_deck_slot WHERE account_id=?", accountId);
    for (PresetSlot slot : slots) {
      L012CardDeckPresetStore.exec(
          connection,
          "INSERT INTO p9_card_deck_slot(account_id,slot_index,card_id,updated_at) VALUES(?,?,?,?)",
          accountId, slot.slotIndex(), slot.cardId(), nowSec);
    }
    L012CardSynergyCalculator.SynergyResult synergy = calculateSynergyForSlots(slots, resourceRoot);
    L012CardDeckPresetStore.persistMirrorSummary(connection, accountId, slots, synergy);
    return new ActiveDeckSnapshot(activePreset, slots, synergy);
  }

  private static L012CardSynergyCalculator.SynergyResult calculateSynergyForSlots(
      List<PresetSlot> slots, String resourceRoot) {
    List<L012CardSynergyCalculator.EquippedCard> equipped = new ArrayList<>(slots.size());
    for (PresetSlot slot : slots) {
      equipped.add(new L012CardSynergyCalculator.EquippedCard(slot.cardId(), slot.level()));
    }
    return L012CardSynergyCalculator.calculate(resourceRoot, equipped);
  }

  private static L012CardSynergyCalculator.SynergyResult emptySynergy() {
    return new L012CardSynergyCalculator.SynergyResult(
        java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), List.of());
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }
}
