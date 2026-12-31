// 【模块职责】实现 0x4FBB UseCardItem 的过期守卫、ItemInfo 参数映射、原子扣耗发卡与后置同步。
// 【上游入口与下游输出】由卡牌路由在 0x4FBB 入口调用；读写 character_inventory 与 account_login_card 并回调 L012CardSyncAndCacheHook。
// 【线程模型与不变量】先校验过期与白名单映射再原子扣减与入库，失败全量回滚；仅在事务提交后触发被动缓存失效与状态同步。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 ItemInfo 参数键或时间解析规则后须运行 L012SyncAndUseCardItemTest。
package org.jfzr.expansion.l012;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

/**
 * Guarded handler for {@code UseCardItem (0x4FBB)}. Validates inventory item expiration against UTC
 * time and resolves target card ID via {@code ItemInfo.UsableInfo_Params_key} (with explicit
 * {@code RandomCardInfo} whitelist fallback) before atomically consuming the item and minting
 * cards.
 */
public final class L012UseCardItemHandler {
  public static final int OPCODE_USE_CARD_ITEM = 0x4FBB;
  public static final int DEFAULT_CARD_ITEM_TAB = 1;
  private static final int MAX_SLOT_EXCLUSIVE = 4096;
  private static final int MAX_MINT_COUNT = 999;

  private static final Set<String> PREFERRED_CARD_PARAM_KEYS =
      Set.of("cardid", "randomcardid", "card", "cardkey");
  private static final DateTimeFormatter SQLITE_UTC_DATETIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final DateTimeFormatter SQLITE_UTC_DATETIME_FRAC =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

  private final L012CardSyncAndCacheHook syncHook;
  private final Clock clock;

  /** Result of a committed {@code 0x4FBB} use-card-item operation. */
  public record UseCardResult(
      String itemId,
      String resolvedCardId,
      int count,
      L012CardSyncAndCacheHook.SyncOutcome syncOutcome) {}

  private record InventorySlotRow(long rowId, String itemId, int stackCount, String expireTime) {}

  private record ItemParamEntry(String key, String value) {}

  public L012UseCardItemHandler(L012CardSyncAndCacheHook syncHook, Clock clock) {
    this.syncHook = syncHook == null ? L012CardSyncAndCacheHook.defaultHook() : syncHook;
    this.clock = clock == null ? Clock.systemUTC() : clock;
  }

  public static L012UseCardItemHandler defaultHandler() {
    return new L012UseCardItemHandler(L012CardSyncAndCacheHook.defaultHook(), Clock.systemUTC());
  }

  /** Executes {@code 0x4FBB} on default consumable tab (1). */
  public UseCardResult useCardItem(
      Database db,
      long accountId,
      long characterId,
      int slotIndex,
      int count,
      GameContext ctx,
      Session session)
      throws SQLException {
    return useCardItem(
        db, accountId, characterId, slotIndex, DEFAULT_CARD_ITEM_TAB, count, ctx, session);
  }

  /** In-transaction result for 0x4FBB before post-commit sync hook runs. */
  public record UseCardTxnResult(String itemId, String resolvedCardId, int count) {}

  /** Executes {@code 0x4FBB} inside an existing write transaction without post-commit sync. */
  public static UseCardTxnResult useCardItemInTxn(
      Connection connection,
      long accountId,
      long characterId,
      int slotIndex,
      int tab,
      int count,
      Instant nowUtc)
      throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("Connection must not be null for 0x4FBB");
    }
    validateOwnerAndBounds(accountId, characterId, slotIndex, count);
    Instant effectiveNow = nowUtc == null ? Instant.now() : nowUtc;
    InventorySlotRow chosen = loadUniqueInventorySlot(connection, characterId, slotIndex, tab, count);
    validateNotExpired(chosen.expireTime(), effectiveNow);
    String resolvedCardId = resolveTargetCardId(connection, chosen.itemId());
    consumeInventoryStack(connection, chosen.rowId(), characterId, count);
    mintCard(connection, accountId, resolvedCardId, count);
    return new UseCardTxnResult(chosen.itemId(), resolvedCardId, count);
  }

  /** Executes {@code 0x4FBB} atomically with expiration guard, ItemInfo mapping, and post-sync. */
  public UseCardResult useCardItem(
      Database db,
      long accountId,
      long characterId,
      int slotIndex,
      int tab,
      int count,
      GameContext ctx,
      Session session)
      throws SQLException {
    if (db == null) {
      throw new IllegalArgumentException("Invalid database or owner identifiers for 0x4FBB");
    }
    validateOwnerAndBounds(accountId, characterId, slotIndex, count);
    Instant nowUtc = clock.instant();
    UseCardTxnResult txnResult;
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      txnResult = useCardItemInTxn(connection, accountId, characterId, slotIndex, tab, count, nowUtc);
      tx.commit();
    }
    L012CardSyncAndCacheHook.SyncOutcome outcome =
        syncHook.onCardWriteCommitted(accountId, OPCODE_USE_CARD_ITEM, true, ctx, session);
    return new UseCardResult(txnResult.itemId(), txnResult.resolvedCardId(), count, outcome);
  }

  private static void validateOwnerAndBounds(
      long accountId, long characterId, int slotIndex, int count) {
    if (accountId <= 0 || characterId <= 0) {
      throw new IllegalArgumentException("Invalid database or owner identifiers for 0x4FBB");
    }
    if (slotIndex < 0 || slotIndex >= MAX_SLOT_EXCLUSIVE) {
      throw new IllegalArgumentException("Invalid inventory slot index: " + slotIndex);
    }
    if (count < 1 || count > MAX_MINT_COUNT) {
      throw new IllegalArgumentException("Invalid card item use count: " + count);
    }
  }

  private static InventorySlotRow loadUniqueInventorySlot(
      Connection connection, long characterId, int slotIndex, int tab, int count)
      throws SQLException {
    boolean hasExpire = columnExists(connection, "character_inventory", "expire_time");
    String expireExpr = hasExpire ? "expire_time" : "NULL";
    String sql =
        "SELECT id, item_id, stack_count, "
            + expireExpr
            + " FROM character_inventory"
            + " WHERE character_id=? AND slot_index=? AND equipped=0 AND stack_count>=?"
            + (tab >= 0 ? " AND tab=?" : "");
    InventorySlotRow found;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, slotIndex);
      ps.setInt(3, count);
      if (tab >= 0) {
        ps.setInt(4, tab);
      }
      try (ResultSet rs = ps.executeQuery()) {
        found = readUniqueSlotRow(rs);
      }
    }
    if (found == null || found.itemId() == null || found.itemId().isBlank()) {
      throw new IllegalArgumentException("No usable card item found at slot " + slotIndex);
    }
    return found;
  }

  private static InventorySlotRow readUniqueSlotRow(ResultSet rs) throws SQLException {
    InventorySlotRow found = null;
    while (rs.next()) {
      if (found != null) {
        throw new IllegalArgumentException("Ambiguous inventory slot for 0x4FBB");
      }
      found = new InventorySlotRow(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getString(4));
    }
    return found;
  }

  /** Rejects items with {@code expire_time <= nowUtc}; allows {@code null} or blank permanent items. */
  static void validateNotExpired(String expireTime, Instant nowUtc) {
    if (expireTime == null || expireTime.isBlank()) {
      return;
    }
    Instant expireInstant = parseExpireInstantUtc(expireTime.trim());
    if (expireInstant == null || !expireInstant.isAfter(nowUtc)) {
      throw new IllegalArgumentException("Card item is expired: " + expireTime);
    }
  }

  static Instant parseExpireInstantUtc(String raw) {
    Instant parsed = tryParseInstant(raw);
    if (parsed != null) {
      return parsed;
    }
    parsed = tryParseLocalDateTimeUtc(raw);
    if (parsed != null) {
      return parsed;
    }
    return tryParseLocalDateUtc(raw);
  }

  private static Instant tryParseInstant(String raw) {
    try {
      return Instant.parse(raw);
    } catch (DateTimeParseException ignored) {
      // Fall through to OffsetDateTime parsing.
    }
    try {
      return OffsetDateTime.parse(raw).toInstant();
    } catch (DateTimeParseException ignored) {
      return null;
    }
  }

  private static Instant tryParseLocalDateTimeUtc(String raw) {
    try {
      return LocalDateTime.parse(raw).toInstant(ZoneOffset.UTC);
    } catch (DateTimeParseException ignored) {
      // Try SQLite space-separated timestamp formats.
    }
    for (DateTimeFormatter fmt : List.of(SQLITE_UTC_DATETIME, SQLITE_UTC_DATETIME_FRAC)) {
      try {
        return LocalDateTime.parse(raw, fmt).toInstant(ZoneOffset.UTC);
      } catch (DateTimeParseException ignored) {
        // Try next formatter.
      }
    }
    return null;
  }

  private static Instant tryParseLocalDateUtc(String raw) {
    try {
      return LocalDate.parse(raw).atStartOfDay(ZoneOffset.UTC).toInstant();
    } catch (DateTimeParseException ignored) {
      return null;
    }
  }

  /**
   * Read-only lookup via {@code ItemInfo.UsableInfo_Params_key -> RandomCardInfo.Id}. Falls back
   * to {@code itemId} only when no card parameter mapping exists and {@code itemId} is explicitly
   * present in {@code RandomCardInfo}.
   */
  static String resolveTargetCardId(Connection connection, String itemId) throws SQLException {
    List<ItemParamEntry> params = readItemParams(connection, itemId);
    boolean hadPreferredKey = false;
    for (ItemParamEntry entry : params) {
      if (!isPreferredCardKey(entry.key())) {
        continue;
      }
      hadPreferredKey = true;
      if (isKnownRandomCard(connection, entry.value())) {
        return entry.value();
      }
    }
    if (hadPreferredKey) {
      throw new IllegalArgumentException(
          "Mapped ItemInfo card parameter not found in RandomCardInfo for item: " + itemId);
    }
    for (ItemParamEntry entry : params) {
      if (isKnownRandomCard(connection, entry.value())) {
        return entry.value();
      }
    }
    if (isKnownRandomCard(connection, itemId)) {
      return itemId;
    }
    throw new IllegalArgumentException(
        "Item cannot be mapped to any RandomCardInfo entry: " + itemId);
  }

  private static boolean isPreferredCardKey(String key) {
    return key != null && PREFERRED_CARD_PARAM_KEYS.contains(key.trim().toLowerCase(Locale.ROOT));
  }

  private static List<ItemParamEntry> readItemParams(Connection connection, String itemId)
      throws SQLException {
    if (!columnExists(connection, "ItemInfo", "UsableInfo_Params_key")
        || !columnExists(connection, "ItemInfo", "UsableInfo_Params_value")) {
      return List.of();
    }
    var out = new java.util.ArrayList<ItemParamEntry>();
    String sql =
        "SELECT UsableInfo_Params_key, UsableInfo_Params_value FROM ItemInfo"
            + " WHERE Id=? AND coalesce(UsableInfo_Params_key,'')!=''"
            + " AND coalesce(UsableInfo_Params_value,'')!='' ORDER BY rowid";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new ItemParamEntry(rs.getString(1).trim(), rs.getString(2).trim()));
        }
      }
    }
    return out;
  }

  private static boolean isKnownRandomCard(Connection connection, String cardId)
      throws SQLException {
    if (cardId == null || cardId.isBlank()) {
      return false;
    }
    try (PreparedStatement ps =
        connection.prepareStatement("SELECT 1 FROM RandomCardInfo WHERE Id=? LIMIT 1")) {
      ps.setString(1, cardId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void consumeInventoryStack(
      Connection connection, long rowId, long characterId, int count) throws SQLException {
    int deleted =
        execUpdate(
            connection,
            "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?",
            rowId,
            characterId,
            count);
    if (deleted == 1) {
      return;
    }
    int updated =
        execUpdate(
            connection,
            "UPDATE character_inventory SET stack_count=stack_count-?"
                + " WHERE id=? AND character_id=? AND stack_count>?",
            count,
            rowId,
            characterId,
            count);
    if (updated != 1) {
      throw new IllegalArgumentException("Failed to consume card item stack atomically");
    }
  }

  private static void mintCard(Connection connection, long accountId, String cardId, int count)
      throws SQLException {
    execUpdate(
        connection,
        "INSERT INTO account_login_card(account_id,card_id,count) VALUES(?,?,?)"
            + " ON CONFLICT(account_id,card_id) DO UPDATE SET count=count+excluded.count",
        accountId,
        cardId,
        count);
  }

  private static int execUpdate(Connection connection, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  private static boolean columnExists(Connection connection, String tableName, String columnName)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }
}
