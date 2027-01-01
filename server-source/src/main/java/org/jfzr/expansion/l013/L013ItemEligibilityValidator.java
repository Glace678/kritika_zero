// 【模块职责】精准定位并校验 character_inventory 指定 (tab, slot) 实例的 UID、模板、穿戴、托管锁、过期与强化门槛。
// 【上下游】由 L013ItemCollectionRegisterHandler 在 WriteTxn 内调用；只读查询背包、装备及交易/拍卖/邮件托管表。
// 【线程模型与不变量】无内部可变状态，不在本类内提交事务或修改数据；任何异常时间、歧义槽位或托管锁定一律 fail-closed 拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增锁定来源或校验维度时同步补充 L013ItemCollectionRegisterTest 正反例。
package org.jfzr.expansion.l013;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.feature.CollectionPassiveService.Entry;

public final class L013ItemEligibilityValidator {
  public static final int MAX_TAB = 16;
  public static final int MAX_SLOT = 4096;

  private static final String CANONICAL_UID_EXPR =
      "COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295)),0),id)";

  public record ValidatedSlotItem(
      long rowId,
      long itemUid,
      String itemId,
      int tab,
      int slotIndex,
      int stackCount,
      int enhanceLevel) {}

  public static final class ValidationException extends IllegalArgumentException {
    private final String reasonCode;

    public ValidationException(String reasonCode, String message) {
      super(message);
      this.reasonCode = reasonCode;
    }

    public String reasonCode() {
      return reasonCode;
    }
  }

  private record SlotRow(
      long rowId,
      long itemUid,
      String itemId,
      int tab,
      int slotIndex,
      int stackCount,
      int equipped,
      int enhanceLevel,
      String expireTime) {}

  private L013ItemEligibilityValidator() {}

  public static void verifyPrerequisiteRegistrations(
      Connection connection, long accountId, Entry entry) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(entry, "entry");
    for (String prerequisite : entry.registrations()) {
      long present =
          scalar(
              connection,
              "SELECT count(*) FROM p4_account_collection"
                  + " WHERE account_id=? AND category=? AND collection_id=?",
              accountId,
              entry.category().name(),
              prerequisite);
      if (present != 1L) {
        throw new ValidationException(
            "prerequisite_missing",
            "Prerequisite collection not registered: "
                + entry.category().name()
                + ":"
                + prerequisite);
      }
    }
  }

  public static List<ValidatedSlotItem> validateAllTargets(
      Connection connection,
      long characterId,
      Entry entry,
      int tab,
      int slotIndex,
      int requiredEnhanceLevel)
      throws SQLException {
    ValidatedSlotItem primary =
        validate(connection, characterId, entry, tab, slotIndex, requiredEnhanceLevel);
    if (entry.targetItems().size() <= 1) {
      return List.of(primary);
    }
    List<ValidatedSlotItem> matched = new ArrayList<>(entry.targetItems().size());
    matched.add(primary);
    Set<Long> usedRowIds = new LinkedHashSet<>();
    usedRowIds.add(primary.rowId());
    for (String targetItemId : entry.targetItems()) {
      if (targetItemId.equals(primary.itemId())) {
        continue;
      }
      ValidatedSlotItem companion =
          findEligibleTargetSlot(
              connection, characterId, entry, targetItemId, requiredEnhanceLevel, usedRowIds);
      usedRowIds.add(companion.rowId());
      matched.add(companion);
    }
    return List.copyOf(matched);
  }

  public static ValidatedSlotItem validate(
      Connection connection,
      long characterId,
      Entry entry,
      int tab,
      int slotIndex,
      int requiredEnhanceLevel)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(entry, "entry");
    validateBounds(characterId, tab, slotIndex, entry);
    SlotRow row = loadUniqueSlotRow(connection, characterId, tab, slotIndex);
    return validateLoadedRow(connection, characterId, entry, row, requiredEnhanceLevel);
  }

  private static ValidatedSlotItem validateLoadedRow(
      Connection connection,
      long characterId,
      Entry entry,
      SlotRow row,
      int requiredEnhanceLevel)
      throws SQLException {
    verifyBasicItemFields(row, entry, requiredEnhanceLevel);
    verifyNotEquippedInTables(connection, characterId, row.rowId());
    verifyUniqueItemUid(connection, characterId, row.rowId(), row.itemUid());
    verifyNotEscrowLocked(connection, characterId, row.itemUid(), row.tab(), row.slotIndex());
    verifyNotExpired(connection, row.expireTime());
    return new ValidatedSlotItem(
        row.rowId(),
        row.itemUid(),
        row.itemId(),
        row.tab(),
        row.slotIndex(),
        row.stackCount(),
        row.enhanceLevel());
  }

  private static ValidatedSlotItem findEligibleTargetSlot(
      Connection connection,
      long characterId,
      Entry entry,
      String targetItemId,
      int requiredEnhanceLevel,
      Set<Long> usedRowIds)
      throws SQLException {
    List<SlotRow> candidates = loadCandidateRows(connection, characterId, targetItemId);
    String lastReason = null;
    for (SlotRow candidate : candidates) {
      if (usedRowIds.contains(candidate.rowId())
          || candidate.tab() < 0
          || candidate.tab() >= MAX_TAB
          || candidate.slotIndex() < 0
          || candidate.slotIndex() >= MAX_SLOT) {
        continue;
      }
      try {
        return validateLoadedRow(connection, characterId, entry, candidate, requiredEnhanceLevel);
      } catch (ValidationException ineligible) {
        lastReason = ineligible.reasonCode();
      }
    }
    String detail = lastReason == null ? "" : " (last=" + lastReason + ")";
    throw new ValidationException(
        "missing_target_item",
        "Missing eligible target item " + targetItemId + " for collection " + entry.id() + detail);
  }

  private static List<SlotRow> loadCandidateRows(
      Connection connection, long characterId, String itemId) throws SQLException {
    String sql =
        buildSlotSelectClause(connection)
            + " FROM character_inventory WHERE character_id=? AND item_id=?"
            + " ORDER BY tab ASC, slot_index ASC, id ASC";
    List<SlotRow> rows = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(readSlotRow(rs));
        }
      }
    }
    return rows;
  }

  private static void validateBounds(long characterId, int tab, int slotIndex, Entry entry) {
    if (characterId <= 0L) {
      throw new ValidationException("invalid_character", "Invalid character id: " + characterId);
    }
    if (tab < 0 || tab >= MAX_TAB || slotIndex < 0 || slotIndex >= MAX_SLOT) {
      throw new ValidationException(
          "invalid_slot_bounds",
          "Slot out of bounds: tab=" + tab + ", slot=" + slotIndex);
    }
    if (entry.targetItems().isEmpty()) {
      throw new ValidationException(
          "no_target_items", "Collection entry has no target items: " + entry.id());
    }
  }

  private static String buildSlotSelectClause(Connection connection) throws SQLException {
    boolean hasSerialHi =
        TradeModels.columnExists(connection, "character_inventory", "item_serial_hi");
    boolean hasEnhance =
        TradeModels.columnExists(connection, "character_inventory", "enhance_level");
    boolean hasExpire =
        TradeModels.columnExists(connection, "character_inventory", "expire_time");
    boolean hasEquipped =
        TradeModels.columnExists(connection, "character_inventory", "equipped");
    boolean hasTab = TradeModels.columnExists(connection, "character_inventory", "tab");
    String uidExpr = hasSerialHi ? CANONICAL_UID_EXPR : "COALESCE(NULLIF(item_serial,0),id)";
    return "SELECT id, "
        + uidExpr
        + ", item_id, "
        + (hasTab ? "COALESCE(tab,0)" : "0")
        + ", slot_index, stack_count, "
        + (hasEquipped ? "COALESCE(equipped,0)" : "0")
        + ", "
        + (hasEnhance ? "COALESCE(enhance_level,0)" : "0")
        + ", "
        + (hasExpire ? "expire_time" : "NULL");
  }

  private static SlotRow readSlotRow(ResultSet rs) throws SQLException {
    return new SlotRow(
        rs.getLong(1),
        rs.getLong(2),
        rs.getString(3),
        rs.getInt(4),
        rs.getInt(5),
        rs.getInt(6),
        rs.getInt(7),
        rs.getInt(8),
        rs.getString(9));
  }

  private static SlotRow loadUniqueSlotRow(
      Connection connection, long characterId, int tab, int slotIndex) throws SQLException {
    String sql =
        buildSlotSelectClause(connection)
            + " FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, tab);
      ps.setInt(3, slotIndex);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new ValidationException(
              "slot_empty", "No inventory item at tab=" + tab + ", slot=" + slotIndex);
        }
        SlotRow row = readSlotRow(rs);
        if (rs.next()) {
          throw new ValidationException(
              "ambiguous_slot", "Multiple rows at tab=" + tab + ", slot=" + slotIndex);
        }
        return row;
      }
    }
  }

  private static void verifyBasicItemFields(
      SlotRow row, Entry entry, int requiredEnhanceLevel) {
    if (row.rowId() <= 0L || row.itemUid() == 0L) {
      throw new ValidationException("invalid_item_uid", "Invalid item instance UID");
    }
    if (row.itemId() == null || !entry.targetItems().contains(row.itemId())) {
      throw new ValidationException(
          "item_mismatch",
          "Slot item " + row.itemId() + " does not match collection " + entry.id());
    }
    if (row.stackCount() <= 0) {
      throw new ValidationException("empty_stack", "Slot item stack_count must be positive");
    }
    if (row.equipped() != 0) {
      throw new ValidationException("equipped", "Equipped item cannot be registered");
    }
    if (row.enhanceLevel() < requiredEnhanceLevel) {
      throw new ValidationException(
          "enhance_level_insufficient",
          "Enhance level " + row.enhanceLevel() + " below required " + requiredEnhanceLevel);
    }
  }

  private static void verifyNotEquippedInTables(
      Connection connection, long characterId, long rowId) throws SQLException {
    if (TradeModels.tableExists(connection, "character_equipment")
        && TradeModels.columnExists(connection, "character_equipment", "instance_id")
        && exists(
            connection,
            "SELECT 1 FROM character_equipment WHERE character_id=? AND instance_id=? LIMIT 1",
            characterId,
            rowId)) {
      throw new ValidationException("equipped", "Item instance is referenced in character_equipment");
    }
    if (TradeModels.tableExists(connection, "p3_worn")
        && exists(
            connection,
            "SELECT 1 FROM p3_worn WHERE character_id=? AND instance=? LIMIT 1",
            characterId,
            rowId)) {
      throw new ValidationException("equipped", "Item instance is worn in p3_worn");
    }
  }

  private static void verifyUniqueItemUid(
      Connection connection, long characterId, long rowId, long itemUid) throws SQLException {
    if (StockIdentity.hasIdentityColumns(connection)
        && TradeModels.tableExists(connection, "economy_auction_escrow")) {
      try {
        long canonical = StockIdentity.owned(connection, characterId, rowId);
        if (canonical != itemUid) {
          throw new ValidationException("invalid_item_uid", "Item UID diverged from StockIdentity");
        }
        return;
      } catch (RuntimeException rejected) {
        throw new ValidationException("invalid_item_uid", rejected.getMessage());
      }
    }
    boolean hasSerialHi =
        TradeModels.columnExists(connection, "character_inventory", "item_serial_hi");
    String uidExpr = hasSerialHi ? CANONICAL_UID_EXPR : "COALESCE(NULLIF(item_serial,0),id)";
    long count =
        scalar(
            connection,
            "SELECT count(*) FROM character_inventory WHERE " + uidExpr + "=?",
            itemUid);
    if (count != 1L) {
      throw new ValidationException("invalid_item_uid", "Item UID is not unique in inventory");
    }
  }

  private static void verifyNotEscrowLocked(
      Connection connection, long characterId, long itemUid, int tab, int slotIndex)
      throws SQLException {
    checkTradeEscrow(connection, characterId, itemUid, tab, slotIndex);
    checkAuctionEscrow(connection, characterId, itemUid, tab, slotIndex);
    checkMailEscrow(connection, characterId, itemUid, tab, slotIndex);
  }

  private static void checkTradeEscrow(
      Connection connection, long characterId, long itemUid, int tab, int slotIndex)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "trade_escrow_items")) {
      return;
    }
    boolean locked =
        exists(
            connection,
            "SELECT 1 FROM trade_escrow_items WHERE state='HELD'"
                + " AND (item_uid=? OR origin_uid=? OR (owner_id=? AND tab=? AND origin_slot=?))"
                + " LIMIT 1",
            itemUid,
            itemUid,
            characterId,
            tab,
            slotIndex);
    if (locked) {
      throw new ValidationException("trade_locked", "Item is locked in active trade escrow");
    }
  }

  private static void checkAuctionEscrow(
      Connection connection, long characterId, long itemUid, int tab, int slotIndex)
      throws SQLException {
    if (TradeModels.tableExists(connection, "auction_listings")
        && exists(
            connection,
            "SELECT 1 FROM auction_listings WHERE status='ACTIVE'"
                + " AND (item_uid=? OR origin_uid=? OR (seller_id=? AND tab=? AND origin_slot=?))"
                + " LIMIT 1",
            itemUid,
            itemUid,
            characterId,
            tab,
            slotIndex)) {
      throw new ValidationException("auction_locked", "Item is locked in active auction listing");
    }
    if (TradeModels.tableExists(connection, "economy_auction_escrow")
        && exists(
            connection,
            "SELECT 1 FROM economy_auction_escrow"
                + " WHERE item_uid=? OR origin_uid=? OR (seller=? AND tab=? AND origin_slot=?)"
                + " LIMIT 1",
            itemUid,
            itemUid,
            characterId,
            tab,
            slotIndex)) {
      throw new ValidationException("auction_locked", "Item is locked in economy_auction_escrow");
    }
  }

  private static void checkMailEscrow(
      Connection connection, long characterId, long itemUid, int tab, int slotIndex)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "mail_attachments")) {
      return;
    }
    boolean byUid =
        exists(
            connection,
            "SELECT 1 FROM mail_attachments WHERE state='HELD'"
                + " AND (item_uid=? OR origin_uid=?) LIMIT 1",
            itemUid,
            itemUid);
    if (byUid) {
      throw new ValidationException("mail_locked", "Item is locked in mail attachment escrow");
    }
    if (!TradeModels.tableExists(connection, "track2_mail")) {
      return;
    }
    boolean byOriginSlot =
        exists(
            connection,
            "SELECT 1 FROM mail_attachments a JOIN track2_mail m ON m.id=a.mail_id"
                + " WHERE a.state='HELD' AND m.owner=? AND m.claimed=0 AND m.deleted=0"
                + " AND a.tab=? AND a.origin_slot=? LIMIT 1",
            characterId,
            tab,
            slotIndex);
    if (byOriginSlot) {
      throw new ValidationException("mail_locked", "Slot item is locked in unclaimed mail escrow");
    }
  }

  private static void verifyNotExpired(Connection connection, String expireTime)
      throws SQLException {
    if (expireTime == null || expireTime.isBlank()) {
      return;
    }
    long valid =
        scalar(
            connection,
            "SELECT CASE WHEN julianday(?) > julianday('now') THEN 1 ELSE 0 END",
            expireTime.trim());
    if (valid != 1L) {
      throw new ValidationException(
          "expired", "Item is expired or has invalid expire_time: " + expireTime);
    }
  }

  private static boolean exists(Connection connection, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long scalar(Connection connection, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }
}
