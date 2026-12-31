// 【模块职责】统一账号级宠物忙碌态仲裁器，联合检查远征、出战、乘骑三态并解析宠物索引与售卖拦截。
// 【上游入口与下游输出】供宠物改造、远征派发、活动宠物与商店售卖在 WriteTxn 内委派调用；只读账号宠物状态表。
// 【线程模型与不变量】无共享可变状态，复用外层写事务连接或经 WriteTxn.withFiveSecondWait 获取一致性快照；同账号任意角色忙碌均拦截。
// 【修改后的验证入口】运行 L014PetMutexAndStorageTest、PetExpeditionMutexRegression 与 Phase9PetExpeditionRegression。

package org.jfzr.expansion.l014;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.WriteTxn;

/** Single authoritative account-wide pet busy-state arbiter across expedition, summoned, and riding. */
public final class L014PetMutexArbiter {
  public static final int DEFAULT_PET_TAB = 6;
  public static final int LEGACY_PET_TAB = 11;

  private static final String TABLE_CHARACTER = "game_character";
  private static final String TABLE_INVENTORY = "character_inventory";
  private static final String TABLE_COLLECTION = "p4_account_collection";
  private static final String TABLE_EXPLORE_BINDING = "p9_explore_pet_binding";
  private static final String TABLE_PET_INSTANCE = "p19_pet_instance";
  private static final String TABLE_SERVANT_RIDE = "p19_servant_ride_state";
  private static final String TABLE_KRIPET_GROWTH = "p12_kripet_growth";

  public enum BusyReason {
    EXPEDITION,
    SUMMONED,
    RIDING
  }

  public record BusyState(
      BusyReason reason, long accountId, long holderCharacterId, String petId, long petSerial) {}

  public record PetRef(long petSerial, String petId) {}

  public static final class MutexViolationException extends RuntimeException {
    private final BusyState state;

    public MutexViolationException(BusyState state, String message) {
      super(message);
      this.state = Objects.requireNonNull(state, "state");
    }

    public BusyState state() {
      return state;
    }

    public BusyReason reason() {
      return state.reason();
    }
  }

  private L014PetMutexArbiter() {}

  /** Acquires a {@link WriteTxn} and asserts the pet is idle across all characters of the account. */
  public static void assertPetIdleForMutation(
      Database db, long characterId, String petId, long petSerial) throws SQLException {
    if (db == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    try (Connection conn = db.open();
        WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
      assertPetIdleForMutation(conn, characterId, petId, petSerial);
      txn.commit();
    }
  }

  /** Asserts the pet is not in expedition, summoned, or riding on any character of the same account. */
  public static void assertPetIdleForMutation(
      Connection conn, long characterId, String petId, long petSerial) throws SQLException {
    Optional<BusyState> busy = findAccountBusyState(conn, characterId, petId, petSerial);
    if (busy.isPresent()) {
      BusyState s = busy.get();
      throw new MutexViolationException(
          s,
          "Pet busy (" + s.reason() + ") account=" + s.accountId()
              + " holder=" + s.holderCharacterId() + " petId=" + s.petId()
              + " serial=" + s.petSerial());
    }
  }

  /** Finds any active expedition/summoned/riding conflict across all characters of the account. */
  public static Optional<BusyState> findAccountBusyState(
      Connection conn, long characterId, String petId, long petSerial) throws SQLException {
    validateIdentityInput(conn, characterId, petId, petSerial);
    long accountId = resolveAccountId(conn, characterId);
    String normalizedPetId = resolveEffectivePetId(conn, petId, petSerial);

    Optional<BusyState> expedition = findAccountExpeditionBusy(conn, accountId, normalizedPetId, petSerial);
    if (expedition.isPresent()) {
      return expedition;
    }
    Optional<BusyState> summoned = findAccountSummonedBusy(conn, accountId, normalizedPetId, petSerial);
    if (summoned.isPresent()) {
      return summoned;
    }
    return findAccountRidingBusy(conn, accountId, normalizedPetId, petSerial);
  }

  /** Picks the first account-level collection pet idle across all characters of the account. */
  public static Optional<String> pickAccountAvailablePet(Connection conn, long characterId)
      throws SQLException {
    if (conn == null || characterId <= 0L) {
      throw new IllegalArgumentException("Invalid connection or characterId");
    }
    if (!TradeModels.tableExists(conn, TABLE_COLLECTION)) {
      return Optional.empty();
    }
    long accountId = resolveAccountId(conn, characterId);
    String sql =
        "SELECT collection_id FROM " + TABLE_COLLECTION
            + " WHERE account_id = ? AND category = 'PET' ORDER BY collection_id";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String candidate = rs.getString(1);
          if (candidate != null && !candidate.isBlank()
              && findAccountBusyState(conn, characterId, candidate, 0L).isEmpty()) {
            return Optional.of(candidate);
          }
        }
      }
    }
    return Optional.empty();
  }

  /** Pre-sale guard for {@code 0xFA1F} blocking expedition/summoned/riding pets on the pet tab. */
  public static void assertInventorySlotSellable(
      Connection conn, long characterId, int slotIndex) throws SQLException {
    if (conn == null || characterId <= 0L || slotIndex < 0) {
      throw new IllegalArgumentException("Invalid inventory slot sell check arguments");
    }
    assertInventorySlotSellable(conn, characterId, resolvePetTab(conn), slotIndex);
  }

  /** Tab-aware pre-sale guard for {@code 0xFA1F}; rejects negative {@code tabCategory}. */
  public static void assertInventorySlotSellable(
      Connection conn, long characterId, int tabCategory, int slotIndex) throws SQLException {
    if (conn == null || characterId <= 0L || slotIndex < 0 || tabCategory < 0) {
      throw new IllegalArgumentException("Invalid inventory slot sell check arguments");
    }
    if (!TradeModels.tableExists(conn, TABLE_INVENTORY)) {
      return;
    }
    long accountId = resolveAccountId(conn, characterId);
    boolean hasTab = TradeModels.columnExists(conn, TABLE_INVENTORY, "tab");
    boolean hasSerial = TradeModels.columnExists(conn, TABLE_INVENTORY, "item_serial");
    boolean hasEquipped = TradeModels.columnExists(conn, TABLE_INVENTORY, "equipped");
    int petTab = resolvePetTab(conn);
    String sql = buildSlotQuerySql(hasTab, hasSerial, hasEquipped);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindSlotQueryParams(ps, characterId, tabCategory, slotIndex, hasTab);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String itemId = rs.getString(1);
          long itemSerial = hasSerial ? rs.getLong(2) : 0L;
          int tab = hasTab ? rs.getInt(3) : -1;
          if (isPetCandidate(conn, accountId, itemId, itemSerial, tab, petTab)) {
            assertPetIdleForMutation(conn, characterId, itemId, itemSerial);
          }
        }
      }
    }
  }

  /** Resolves a 0-based {@code petIndex} to its real 64-bit {@code pet_serial} (0L if absent). */
  public static long resolvePetSerialByIndex(Connection conn, long characterId, int petIndex)
      throws SQLException {
    return resolvePetRefByIndex(conn, characterId, petIndex).map(PetRef::petSerial).orElse(0L);
  }

  /** Resolves a 0-based {@code petIndex} to both {@code pet_serial} and {@code pet_id}. */
  public static Optional<PetRef> resolvePetRefByIndex(
      Connection conn, long characterId, int petIndex) throws SQLException {
    if (conn == null || characterId <= 0L || petIndex < 0) {
      throw new IllegalArgumentException("Invalid arguments for resolvePetRefByIndex");
    }
    Optional<PetRef> fromKriPet = resolvePetFromKriPetGrowth(conn, characterId, petIndex);
    if (fromKriPet.isPresent()) {
      return fromKriPet;
    }
    Optional<PetRef> fromInstance = resolvePetFromInstanceTable(conn, characterId, petIndex);
    return fromInstance.isPresent()
        ? fromInstance
        : resolvePetFromInventoryTab(conn, characterId, petIndex);
  }

  private static void validateIdentityInput(
      Connection conn, long characterId, String petId, long petSerial) {
    if (conn == null || characterId <= 0L || petSerial < 0L) {
      throw new IllegalArgumentException("Invalid connection, characterId, or negative petSerial");
    }
    if ((petId == null || petId.isBlank()) && petSerial == 0L) {
      throw new IllegalArgumentException("Either petId or positive petSerial is required");
    }
  }

  private static long resolveAccountId(Connection conn, long characterId) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_CHARACTER)) {
      throw new IllegalArgumentException("Missing game_character table");
    }
    String sql = "SELECT account_id FROM " + TABLE_CHARACTER + " WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || rs.getLong(1) <= 0L) {
          throw new IllegalArgumentException("Character or account not found: " + characterId);
        }
        return rs.getLong(1);
      }
    }
  }

  private static String resolveEffectivePetId(Connection conn, String petId, long petSerial)
      throws SQLException {
    if (petId != null && !petId.isBlank()) {
      return petId.trim();
    }
    if (petSerial <= 0L) {
      return "";
    }
    String found = queryPetIdBySerial(conn, TABLE_PET_INSTANCE, "pet_id", "pet_serial", petSerial);
    return !found.isEmpty()
        ? found
        : queryPetIdBySerial(conn, TABLE_INVENTORY, "item_id", "item_serial", petSerial);
  }

  private static String queryPetIdBySerial(
      Connection conn, String table, String idCol, String serialCol, long serial)
      throws SQLException {
    if (!TradeModels.tableExists(conn, table)
        || !TradeModels.columnExists(conn, table, idCol)
        || !TradeModels.columnExists(conn, table, serialCol)) {
      return "";
    }
    String sql = "SELECT " + idCol + " FROM " + table + " WHERE " + serialCol + " = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, serial);
      try (ResultSet rs = ps.executeQuery()) {
        String value = rs.next() ? rs.getString(1) : null;
        return value == null ? "" : value.trim();
      }
    }
  }

  private static Optional<BusyState> findAccountExpeditionBusy(
      Connection conn, long accountId, String petId, long petSerial) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_EXPLORE_BINDING)) {
      return Optional.empty();
    }
    String ownerCol = resolveBindingOwnerColumn(conn);
    if (ownerCol == null) {
      return Optional.empty();
    }
    boolean hasPetId = TradeModels.columnExists(conn, TABLE_EXPLORE_BINDING, "pet_id");
    if (petSerial <= 0L && !hasPetId) {
      return Optional.empty();
    }
    String sql = buildAccountBusySql(
        TABLE_EXPLORE_BINDING, ownerCol, hasPetId ? "pet_id" : null, "pet_serial", null, petSerial > 0L);
    return executeBusyQuery(conn, sql, accountId, petId, petSerial, hasPetId, BusyReason.EXPEDITION);
  }

  private static Optional<BusyState> findAccountSummonedBusy(
      Connection conn, long accountId, String petId, long petSerial) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_PET_INSTANCE)) {
      return Optional.empty();
    }
    String sql = buildAccountBusySql(
        TABLE_PET_INSTANCE, "character_id", "pet_id", "pet_serial", "t.summoned = 1", petSerial > 0L);
    return executeBusyQuery(conn, sql, accountId, petId, petSerial, true, BusyReason.SUMMONED);
  }

  private static Optional<BusyState> findAccountRidingBusy(
      Connection conn, long accountId, String petId, long petSerial) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_SERVANT_RIDE)) {
      return Optional.empty();
    }
    String sql = buildAccountBusySql(
        TABLE_SERVANT_RIDE, "character_id", "servant_id", "servant_serial", "t.riding = 1", petSerial > 0L);
    return executeBusyQuery(conn, sql, accountId, petId, petSerial, true, BusyReason.RIDING);
  }

  private static String buildAccountBusySql(
      String table,
      String charCol,
      String idCol,
      String serialCol,
      String extraPred,
      boolean hasPositiveSerial) {
    String idSelect = idCol != null ? "t." + idCol : "''";
    String matchExpr;
    if (hasPositiveSerial) {
      matchExpr =
          idCol != null
              ? "(t."
                  + serialCol
                  + " = ? OR (COALESCE(t."
                  + serialCol
                  + ", 0) <= 0 AND ? <> '' AND t."
                  + idCol
                  + " = ?))"
              : "(t." + serialCol + " = ?)";
    } else {
      matchExpr = "(? <> '' AND t." + idCol + " = ?)";
    }
    String extra = extraPred != null ? " AND " + extraPred : "";
    return "SELECT t."
        + charCol
        + ", "
        + idSelect
        + ", t."
        + serialCol
        + " FROM "
        + table
        + " t JOIN "
        + TABLE_CHARACTER
        + " gc ON gc.id = t."
        + charCol
        + " WHERE gc.account_id = ?"
        + extra
        + " AND "
        + matchExpr
        + " LIMIT 1";
  }

  private static Optional<BusyState> executeBusyQuery(
      Connection conn,
      String sql,
      long accountId,
      String petId,
      long petSerial,
      boolean bindPetId,
      BusyReason reason)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      ps.setLong(idx++, accountId);
      if (petSerial > 0L) {
        ps.setLong(idx++, petSerial);
        if (bindPetId) {
          ps.setString(idx++, petId);
          ps.setString(idx, petId);
        }
      } else if (bindPetId) {
        ps.setString(idx++, petId);
        ps.setString(idx, petId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        String matchedId = rs.getString(2);
        return Optional.of(
            new BusyState(
                reason, accountId, rs.getLong(1), matchedId == null ? "" : matchedId, rs.getLong(3)));
      }
    }
  }

  private static String resolveBindingOwnerColumn(Connection conn) throws SQLException {
    if (TradeModels.columnExists(conn, TABLE_EXPLORE_BINDING, "owner")) {
      return "owner";
    }
    return TradeModels.columnExists(conn, TABLE_EXPLORE_BINDING, "character_id")
        ? "character_id"
        : null;
  }

  private static String buildSlotQuerySql(boolean hasTab, boolean hasSerial, boolean hasEquipped) {
    String serialExpr = hasSerial ? "COALESCE(item_serial, 0)" : "0";
    String tabExpr = hasTab ? "tab" : "-1";
    String tabClause = hasTab ? " AND tab = ?" : "";
    String equippedClause = hasEquipped ? " AND equipped = 0" : "";
    return "SELECT item_id, "
        + serialExpr
        + ", "
        + tabExpr
        + " FROM "
        + TABLE_INVENTORY
        + " WHERE character_id = ?"
        + tabClause
        + " AND slot_index = ?"
        + equippedClause;
  }

  private static void bindSlotQueryParams(
      PreparedStatement ps, long characterId, int tabCategory, int slotIndex, boolean filterTab)
      throws SQLException {
    ps.setLong(1, characterId);
    if (filterTab) {
      ps.setInt(2, tabCategory);
      ps.setInt(3, slotIndex);
    } else {
      ps.setInt(2, slotIndex);
    }
  }

  private static boolean isPetCandidate(
      Connection conn, long accountId, String itemId, long itemSerial, int tab, int petTab)
      throws SQLException {
    if ((itemId == null || itemId.isBlank()) && itemSerial <= 0L) {
      return false;
    }
    if (tab == petTab || tab == LEGACY_PET_TAB) {
      return true;
    }
    if (itemSerial > 0L && existsInTable(conn, TABLE_PET_INSTANCE, "pet_serial = ?", itemSerial, null)) {
      return true;
    }
    return itemId != null && !itemId.isBlank()
        && existsInTable(conn, TABLE_COLLECTION, "account_id = ? AND category = 'PET' AND collection_id = ?", accountId, itemId);
  }

  private static boolean existsInTable(
      Connection conn, String table, String where, long firstLong, String secondString)
      throws SQLException {
    if (!TradeModels.tableExists(conn, table)) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM " + table + " WHERE " + where + " LIMIT 1")) {
      ps.setLong(1, firstLong);
      if (secondString != null) {
        ps.setString(2, secondString);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int resolvePetTab(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, "inventory_tab_map")) {
      return DEFAULT_PET_TAB;
    }
    String sql =
        "SELECT tab_value FROM inventory_tab_map WHERE code = 'PET_TAB'"
            + " ORDER BY CASE WHEN scope = 'PET' THEN 0 ELSE 1 END, tab_value LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : DEFAULT_PET_TAB;
    }
  }

  private static Optional<PetRef> resolvePetFromKriPetGrowth(
      Connection conn, long characterId, int petIndex) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_KRIPET_GROWTH)
        || !TradeModels.columnExists(conn, TABLE_KRIPET_GROWTH, "character_id")
        || !TradeModels.columnExists(conn, TABLE_KRIPET_GROWTH, "pet_index")) {
      return Optional.empty();
    }
    boolean hasSerial = TradeModels.columnExists(conn, TABLE_KRIPET_GROWTH, "pet_serial");
    boolean hasPetId = TradeModels.columnExists(conn, TABLE_KRIPET_GROWTH, "pet_id");
    String selectCols =
        (hasSerial ? "COALESCE(pet_serial, 0)" : "0") + ", " + (hasPetId ? "COALESCE(pet_id, '')" : "''");
    String sql =
        "SELECT "
            + selectCols
            + " FROM "
            + TABLE_KRIPET_GROWTH
            + " WHERE character_id = ? AND pet_index = ? LIMIT 1";
    boolean rowExists;
    long serial = 0L;
    String petId = "";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, petIndex);
      try (ResultSet rs = ps.executeQuery()) {
        rowExists = rs.next();
        if (rowExists) {
          serial = rs.getLong(1);
          String rawId = rs.getString(2);
          petId = rawId == null ? "" : rawId.trim();
        }
      }
    }
    if (!rowExists) {
      return Optional.empty();
    }
    if (serial > 0L || !petId.isEmpty()) {
      String effectiveId =
          !petId.isEmpty() ? petId : resolveEffectivePetId(conn, "", serial);
      return Optional.of(new PetRef(serial, effectiveId));
    }
    int ordinal = 0;
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT count(*) FROM "
                + TABLE_KRIPET_GROWTH
                + " WHERE character_id = ? AND pet_index < ?")) {
      ps.setLong(1, characterId);
      ps.setInt(2, petIndex);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          ordinal = rs.getInt(1);
        }
      }
    }
    Optional<PetRef> byOrdinal = resolvePetFromInstanceTable(conn, characterId, ordinal);
    return byOrdinal.isPresent()
        ? byOrdinal
        : resolvePetFromInventoryTab(conn, characterId, petIndex);
  }

  private static Optional<PetRef> resolvePetFromInstanceTable(
      Connection conn, long characterId, int petIndex) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_PET_INSTANCE)) {
      return Optional.empty();
    }
    String sql =
        "SELECT pet_serial, pet_id FROM " + TABLE_PET_INSTANCE
            + " WHERE character_id = ? ORDER BY pet_serial ASC LIMIT 1 OFFSET ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, petIndex);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        String petId = rs.getString(2);
        return Optional.of(new PetRef(rs.getLong(1), petId == null ? "" : petId));
      }
    }
  }

  private static Optional<PetRef> resolvePetFromInventoryTab(
      Connection conn, long characterId, int petIndex) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_INVENTORY)
        || !TradeModels.columnExists(conn, TABLE_INVENTORY, "item_serial")
        || !TradeModels.columnExists(conn, TABLE_INVENTORY, "tab")) {
      return Optional.empty();
    }
    int petTab = resolvePetTab(conn);
    boolean hasEquipped = TradeModels.columnExists(conn, TABLE_INVENTORY, "equipped");
    String sql =
        "SELECT item_serial, item_id FROM " + TABLE_INVENTORY
            + " WHERE character_id = ? AND tab IN (?, ?) AND slot_index = ? AND item_serial > 0"
            + (hasEquipped ? " AND equipped = 0" : "")
            + " ORDER BY CASE WHEN tab = ? THEN 0 ELSE 1 END, id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, petTab);
      ps.setInt(3, LEGACY_PET_TAB);
      ps.setInt(4, petIndex);
      ps.setInt(5, petTab);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        String petId = rs.getString(2);
        return Optional.of(new PetRef(rs.getLong(1), petId == null ? "" : petId));
      }
    }
  }
}
