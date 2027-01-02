/* 【模块职责】为附魔与拆附魔提供统一交易/拍卖行托管拦截、同槽预期版本 CAS 防覆写与卷轴复式账本记账桥接。
 * 【上游入口与下游输出】供 EnchantService.removeEnchant/commitEnchant/consumeScroll/upsertEnchant 单行接线调用；复用调用方 BEGIN IMMEDIATE 事务连接。
 * 【线程模型与不变量】无状态纯静态方法，不自行开启或提交事务；交易/拍卖行托管命中或同槽版本冲突必抛 IllegalStateException 触发回滚，严禁改动原版词条权重与数值曲线。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更托管表谓词、CAS 条件或账本桥接后运行 L081_EnchantRaceTest 验证交易态 100% 拦截与 8/32 线程 1:1 卷轴守恒。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

/**
 * L081 defense capsule for {@link EnchantService}: unified trade & market escrow blocking,
 * same-slot optimistic CAS anti-overwrite guard, and double-entry scroll consumption ledger bridge.
 */
public final class L081_EnchantTradeAndSlotCasGuard {
  /** Official C2S enchant opcode aligned with EconomyPacketRouter.ENCHANT. */
  public static final int ENCHANT_LEDGER_OPCODE = 0x9F50;

  /** System sink suffix written to UnifiedGameLedgerRepository (resolves to system:enchant). */
  public static final String ENCHANT_LEDGER_SINK = "enchant";

  private static final String SQL_CHECK_MARKET_ESCROW =
      "SELECT 1 FROM character_item_enchants WHERE inventory_id=? AND market_product_id!=0 LIMIT 1";

  private static final String SQL_CHECK_P12_TRADE_BY_CHAR =
      "SELECT trade_id, state FROM p12_trade_escrow "
          + "WHERE (initiator_id=? OR partner_id=?) "
          + "AND state NOT IN ('COMMITTED','ROLLED_BACK','CONSERVATION_ERROR') LIMIT 1";

  private static final String SQL_SCAN_P12_TRADE_ITEMS =
      "SELECT trade_id, state, items_a, items_b FROM p12_trade_escrow "
          + "WHERE state NOT IN ('COMMITTED','ROLLED_BACK','CONSERVATION_ERROR')";

  private static final String SQL_CHECK_TRADE_SESSION_BY_CHAR =
      "SELECT trade_id, status FROM trade_sessions "
          + "WHERE (initiator_id=? OR partner_id=?) "
          + "AND status NOT IN ('COMMITTED','ROLLED_BACK') LIMIT 1";

  private static final String SQL_CHECK_TRADE_ESCROW_ITEM =
      "SELECT trade_id FROM trade_escrow_items "
          + "WHERE state='HELD' AND (item_uid=? OR origin_uid=? OR item_uid=? OR origin_uid=?) LIMIT 1";

  private static final String SQL_READ_SLOT_VERSION =
      "SELECT enchant_id, applied_at FROM character_item_enchants "
          + "WHERE inventory_id=? AND slot_index=? LIMIT 1";

  private static final String SQL_INSERT_EMPTY_SLOT_CAS =
      "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
          + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,applied_at)"
          + " VALUES(?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(inventory_id,slot_index) DO NOTHING";

  private static final String SQL_UPDATE_EXISTING_SLOT_CAS_WITH_TS =
      "UPDATE character_item_enchants SET character_id=?,enchant_id=?,scroll_item_id=?,grade=?,"
          + "stat_key=?,increase_type=?,stat_value=?,relative_rate=?,applied_at=? "
          + "WHERE inventory_id=? AND slot_index=? AND market_product_id=0 "
          + "AND enchant_id=? AND applied_at=?";

  private static final String SQL_UPDATE_EXISTING_SLOT_CAS_BY_ID =
      "UPDATE character_item_enchants SET character_id=?,enchant_id=?,scroll_item_id=?,grade=?,"
          + "stat_key=?,increase_type=?,stat_value=?,relative_rate=?,applied_at=? "
          + "WHERE inventory_id=? AND slot_index=? AND market_product_id=0 AND enchant_id=?";

  /** Immutable snapshot of a single enchant slot version used for CAS verification. */
  public record SlotVersion(boolean present, String enchantId, long appliedAt) {
    public static SlotVersion empty() {
      return new SlotVersion(false, null, 0L);
    }

    public static SlotVersion of(String enchantId, long appliedAt) {
      if (enchantId == null || enchantId.isBlank()) {
        return empty();
      }
      return new SlotVersion(true, enchantId, appliedAt);
    }
  }

  private L081_EnchantTradeAndSlotCasGuard() {}

  /**
   * Fail-closed guard rejecting enchant or disenchant operations whenever the character or target
   * item is held in market escrow ({@code character_item_enchants.market_product_id}), Compat
   * bilateral trade escrow ({@code p12_trade_escrow} in {@code OPEN}/{@code ESCROW}/{@code LOCKED}
   * or any non-terminal state), or Live trade sessions ({@code trade_sessions} / {@code
   * trade_escrow_items}). Tolerates lightweight test databases where optional trade tables do not
   * exist.
   */
  public static void ensureNotTradeOrMarketEscrowed(
      Connection conn, long characterId, long targetInventoryId) throws SQLException {
    requireConnection(conn);
    if (characterId <= 0L || targetInventoryId <= 0L) {
      throw new IllegalArgumentException(
          "Invalid escrow guard arguments: characterId=" + characterId
              + ", targetInventoryId=" + targetInventoryId);
    }
    checkMarketEscrow(conn, targetInventoryId);
    long canonicalUid = resolveCanonicalItemUid(conn, characterId, targetInventoryId);
    checkP12TradeEscrow(conn, characterId, targetInventoryId, canonicalUid);
    checkTradeSessions(conn, characterId);
    checkTradeEscrowItems(conn, targetInventoryId, canonicalUid);
  }

  /** Reads the current enchant slot version snapshot for optimistic CAS callers. */
  public static SlotVersion readSlotVersion(Connection conn, long inventoryId, int slotIndex)
      throws SQLException {
    requireConnection(conn);
    if (inventoryId <= 0L || slotIndex < 0) {
      throw new IllegalArgumentException(
          "Invalid slot version query: inventoryId=" + inventoryId + ", slotIndex=" + slotIndex);
    }
    if (!TradeModels.tableExists(conn, "character_item_enchants")) {
      return SlotVersion.empty();
    }
    try (PreparedStatement ps = conn.prepareStatement(SQL_READ_SLOT_VERSION)) {
      ps.setLong(1, inventoryId);
      ps.setInt(2, slotIndex);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return SlotVersion.empty();
        }
        return SlotVersion.of(rs.getString(1), rs.getLong(2));
      }
    }
  }

  /**
   * Performs same-slot CAS upsert using a previously captured {@link SlotVersion}. Returns the
   * persisted {@code applied_at} timestamp (strictly monotonic on replacement to prevent
   * same-second ABA overwrites).
   */
  public static long upsertEnchantWithCas(
      Connection conn, long characterId, EnchantService.EnchantEntry entry, SlotVersion expected)
      throws SQLException {
    SlotVersion safeExpected = expected == null ? SlotVersion.empty() : expected;
    if (!safeExpected.present()) {
      return upsertEnchantWithCas(conn, characterId, entry, null, null);
    }
    return upsertEnchantWithCas(
        conn, characterId, entry, safeExpected.enchantId(), safeExpected.appliedAt());
  }

  /**
   * Performs same-slot CAS upsert against {@code expectedEnchantId} and optional {@code
   * expectedAppliedAt}. When {@code expectedEnchantId == null}, requires the slot to be empty via
   * {@code INSERT ... ON CONFLICT DO NOTHING}; otherwise requires an exact match on {@code
   * enchant_id} (and {@code applied_at} when non-null) with {@code market_product_id = 0}.
   */
  public static long upsertEnchantWithCas(
      Connection conn,
      long characterId,
      EnchantService.EnchantEntry entry,
      String expectedEnchantId,
      Long expectedAppliedAt)
      throws SQLException {
    requireConnection(conn);
    if (characterId <= 0L || entry == null || entry.inventoryId() <= 0L || entry.slotIndex() < 0) {
      throw new IllegalArgumentException("Invalid enchant CAS write parameters");
    }
    if (expectedEnchantId == null || expectedEnchantId.isBlank()) {
      return insertEmptySlotCas(conn, characterId, entry);
    }
    return updateExistingSlotCas(conn, characterId, entry, expectedEnchantId, expectedAppliedAt);
  }

  /**
   * Atomically consumes 1 enchant scroll with stack-count CAS and records a balanced double-entry
   * journal entry in {@link UnifiedGameLedgerRepository} inside the caller's transaction.
   *
   * @return remaining scroll stack count after consuming 1 unit.
   */
  public static int consumeScrollWithLedger(
      Connection conn,
      long characterId,
      long scrollInventoryId,
      String scrollItemId,
      int expectedStackCount,
      String requestKey)
      throws SQLException {
    requireConnection(conn);
    if (characterId <= 0L || scrollInventoryId <= 0L || expectedStackCount < 1) {
      throw new IllegalArgumentException("Invalid scroll consumption parameters");
    }
    long scrollUid = resolveCanonicalItemUid(conn, characterId, scrollInventoryId);
    String sql = expectedStackCount == 1
        ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=1"
        : "UPDATE character_inventory SET stack_count=stack_count-1 "
            + "WHERE id=? AND character_id=? AND stack_count=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, scrollInventoryId);
      ps.setLong(2, characterId);
      if (expectedStackCount != 1) {
        ps.setInt(3, expectedStackCount);
      }
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException(
            "Enchant scroll stack changed concurrently: scrollId=" + scrollInventoryId);
      }
    }
    int remaining = expectedStackCount - 1;
    recordScrollConsumption(
        conn, characterId, scrollInventoryId, scrollUid, scrollItemId, 1, remaining, requestKey);
    return remaining;
  }

  /**
   * Bridges enchant scroll consumption into {@link UnifiedGameLedgerRepository} inside the active
   * write transaction. No-ops gracefully when {@code -Djfzr.ledger.legacyFallback=true}.
   *
   * @return {@code true} if double-entry rows were posted, {@code false} when ledger is disabled.
   */
  public static boolean recordScrollConsumption(
      Connection conn,
      long characterId,
      long scrollInventoryId,
      long scrollItemUid,
      String scrollItemId,
      int consumedUnits,
      int remainingStack,
      String requestKey)
      throws SQLException {
    requireConnection(conn);
    if (characterId <= 0L || scrollInventoryId <= 0L || consumedUnits <= 0 || remainingStack < 0) {
      throw new IllegalArgumentException("Invalid enchant scroll ledger parameters");
    }
    if (scrollItemId == null || scrollItemId.isBlank()) {
      throw new IllegalArgumentException("Missing scroll item id for ledger posting");
    }
    if (!UnifiedGameLedgerRepository.enabled()) {
      return false;
    }
    long effectiveUid = scrollItemUid > 0L ? scrollItemUid : scrollInventoryId;
    var ledger = new UnifiedGameLedgerRepository(conn, ENCHANT_LEDGER_OPCODE, requestKey);
    ledger.consume(
        characterId,
        ENCHANT_LEDGER_SINK,
        UnifiedGameLedgerRepository.item(scrollItemId),
        effectiveUid,
        consumedUnits,
        remainingStack);
    return true;
  }

  /** Convenience overload for 1-line wiring right after {@code EnchantService.consumeScroll}. */
  public static boolean recordScrollConsumption(
      Connection conn,
      long characterId,
      long scrollInventoryId,
      String scrollItemId,
      int remainingStack)
      throws SQLException {
    long uid = resolveCanonicalItemUid(conn, characterId, scrollInventoryId);
    return recordScrollConsumption(
        conn, characterId, scrollInventoryId, uid, scrollItemId, 1, remainingStack, null);
  }

  private static void checkMarketEscrow(Connection conn, long targetInventoryId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "character_item_enchants")) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(SQL_CHECK_MARKET_ESCROW)) {
      ps.setLong(1, targetInventoryId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          throw new IllegalStateException(
              "Item is market-escrowed and read-only: inventoryId=" + targetInventoryId);
        }
      }
    }
  }

  private static void checkP12TradeEscrow(
      Connection conn, long characterId, long targetInventoryId, long canonicalUid)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_trade_escrow")) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(SQL_CHECK_P12_TRADE_BY_CHAR)) {
      ps.setLong(1, characterId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          throw new IllegalStateException(
              "Character is in active Compat trade escrow: tradeId=" + rs.getString(1)
                  + ", state=" + rs.getString(2) + ", inventoryId=" + targetInventoryId);
        }
      }
    }
    checkP12TradeEscrowItemMembership(conn, targetInventoryId, canonicalUid);
  }

  private static void checkP12TradeEscrowItemMembership(
      Connection conn, long targetInventoryId, long canonicalUid) throws SQLException {
    String rowToken = Long.toString(targetInventoryId);
    String uidToken = Long.toString(canonicalUid);
    try (PreparedStatement ps = conn.prepareStatement(SQL_SCAN_P12_TRADE_ITEMS);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (containsItemToken(rs.getString(3), rowToken, uidToken)
            || containsItemToken(rs.getString(4), rowToken, uidToken)) {
          throw new IllegalStateException(
              "Item is referenced by active Compat trade escrow: tradeId=" + rs.getString(1)
                  + ", state=" + rs.getString(2) + ", inventoryId=" + targetInventoryId);
        }
      }
    }
  }

  private static void checkTradeSessions(Connection conn, long characterId) throws SQLException {
    if (!TradeModels.tableExists(conn, "trade_sessions")) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(SQL_CHECK_TRADE_SESSION_BY_CHAR)) {
      ps.setLong(1, characterId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          throw new IllegalStateException(
              "Character is in active Live trade session: tradeId=" + rs.getString(1)
                  + ", status=" + rs.getString(2));
        }
      }
    }
  }

  private static void checkTradeEscrowItems(
      Connection conn, long targetInventoryId, long canonicalUid) throws SQLException {
    if (!TradeModels.tableExists(conn, "trade_escrow_items")) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(SQL_CHECK_TRADE_ESCROW_ITEM)) {
      ps.setLong(1, targetInventoryId);
      ps.setLong(2, targetInventoryId);
      ps.setLong(3, canonicalUid);
      ps.setLong(4, canonicalUid);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          throw new IllegalStateException(
              "Item is held in trade_escrow_items: tradeId=" + rs.getString(1)
                  + ", inventoryId=" + targetInventoryId);
        }
      }
    }
  }

  private static long insertEmptySlotCas(
      Connection conn, long characterId, EnchantService.EnchantEntry entry) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_INSERT_EMPTY_SLOT_CAS)) {
      ps.setLong(1, characterId);
      ps.setLong(2, entry.inventoryId());
      ps.setInt(3, entry.slotIndex());
      ps.setString(4, entry.enchantId());
      ps.setString(5, entry.scrollItemId());
      ps.setString(6, entry.grade());
      ps.setString(7, entry.statKey());
      ps.setString(8, entry.increaseType());
      ps.setFloat(9, entry.statValue());
      ps.setFloat(10, entry.relativeRate());
      ps.setLong(11, entry.appliedAt());
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException(
            "Enchant slot version conflict (expected empty slot): inventoryId="
                + entry.inventoryId() + ", slot=" + entry.slotIndex());
      }
      return entry.appliedAt();
    }
  }

  private static long updateExistingSlotCas(
      Connection conn,
      long characterId,
      EnchantService.EnchantEntry entry,
      String expectedEnchantId,
      Long expectedAppliedAt)
      throws SQLException {
    boolean checkTs = expectedAppliedAt != null;
    long nextAppliedAt = checkTs
        ? Math.max(entry.appliedAt(), expectedAppliedAt + 1L)
        : entry.appliedAt();
    String sql = checkTs
        ? SQL_UPDATE_EXISTING_SLOT_CAS_WITH_TS
        : SQL_UPDATE_EXISTING_SLOT_CAS_BY_ID;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, entry.enchantId());
      ps.setString(3, entry.scrollItemId());
      ps.setString(4, entry.grade());
      ps.setString(5, entry.statKey());
      ps.setString(6, entry.increaseType());
      ps.setFloat(7, entry.statValue());
      ps.setFloat(8, entry.relativeRate());
      ps.setLong(9, nextAppliedAt);
      ps.setLong(10, entry.inventoryId());
      ps.setInt(11, entry.slotIndex());
      ps.setString(12, expectedEnchantId);
      if (checkTs) {
        ps.setLong(13, expectedAppliedAt);
      }
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException(
            "Enchant slot version conflict (expected enchantId=" + expectedEnchantId
                + ", appliedAt=" + expectedAppliedAt + "): inventoryId="
                + entry.inventoryId() + ", slot=" + entry.slotIndex());
      }
      return nextAppliedAt;
    }
  }

  private static long resolveCanonicalItemUid(
      Connection conn, long characterId, long inventoryId) throws SQLException {
    if (!TradeModels.tableExists(conn, "character_inventory")) {
      return inventoryId;
    }
    boolean hasLo = TradeModels.columnExists(conn, "character_inventory", "item_serial");
    boolean hasHi = TradeModels.columnExists(conn, "character_inventory", "item_serial_hi");
    if (!hasLo) {
      return inventoryId;
    }
    String expr = hasHi
        ? "COALESCE(NULLIF(((COALESCE(item_serial_hi,0) << 32) | (item_serial & 4294967295)), 0), id)"
        : "COALESCE(NULLIF((item_serial & 4294967295), 0), id)";
    String sql = "SELECT " + expr + " FROM character_inventory WHERE id=? AND character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, inventoryId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          long uid = rs.getLong(1);
          return uid > 0L ? uid : inventoryId;
        }
      }
    }
    return inventoryId;
  }

  private static boolean containsItemToken(String raw, String rowToken, String uidToken) {
    if (raw == null || raw.isBlank()) {
      return false;
    }
    String[] tokens = raw.split("[^0-9]+");
    for (String token : tokens) {
      if (!token.isEmpty() && (token.equals(rowToken) || token.equals(uidToken))) {
        return true;
      }
    }
    return false;
  }

  private static void requireConnection(Connection conn) {
    if (conn == null) {
      throw new IllegalArgumentException("Database connection must not be null");
    }
  }
}
