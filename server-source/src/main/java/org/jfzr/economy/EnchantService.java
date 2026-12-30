/* 【模块职责】提供装备附魔的施加、替换、查询与移除服务，持久化至 SQLite。
 * 【上游入口与下游输出】供路由/物品编解码/市场列表调用；写入 character_item_enchants 并扣减卷轴库存。
 * 【线程模型与不变量】写操作均在 BEGIN IMMEDIATE 事务中完成，卷轴消耗与附魔写入原子提交或回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更槽位或属性计算后跑 PhaseDProgressionRegression 校验回滚与编解码。
 */

package org.jfzr.economy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.feature.WriteTxn;
import org.jfzr.util.InventoryTabIndex;

/** Persistent enchant service backed by SQLite character_item_enchants. */
public final class EnchantService {
  public static final int MAX_ENCHANT_SLOTS = 4;

  private static final Set<String> AVATAR_PARTS =
      Set.of("AVATAR", "COSTUME", "AVATAR_WEAPON", "AVATAR_HEAD", "AVATAR_UPPER",
          "AVATAR_LOWER", "AVATAR_HAND", "AVATAR_FOOT", "WING", "BADGE", "WAPPEN");
  private static final Set<String> EQUIP_PARTS =
      Set.of("MAIN_WEAPON", "SUB_WEAPON", "HEAD", "UPPER", "LOWER", "HAND", "FOOT",
          "SHOULDER", "BELT", "EAR", "EARRING", "NECK", "NECKLACE", "FINGER", "RING",
          "BRACELET", "DICE", "BELTACC");
  private static final Map<String, Float> GRADE_MULT =
      Map.of("LOW", 1.0f, "MIDDLE", 1.4f, "HIGH", 1.9f, "RARE", 2.6f, "LEGENDARY", 3.5f, "MYTH", 4.5f);
  private static final String SCHEMA_SQL =
      "CREATE TABLE IF NOT EXISTS character_item_enchants ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "character_id INTEGER NOT NULL,"
          + "inventory_id INTEGER NOT NULL,"
          + "slot_index INTEGER NOT NULL,"
          + "enchant_id TEXT NOT NULL,"
          + "scroll_item_id TEXT NOT NULL,"
          + "grade TEXT NOT NULL DEFAULT '',"
          + "stat_key TEXT NOT NULL DEFAULT '',"
          + "increase_type TEXT NOT NULL DEFAULT 'PLUS',"
          + "stat_value REAL NOT NULL DEFAULT 0.0,"
          + "relative_rate REAL NOT NULL DEFAULT 0.0,"
          + "market_product_id INTEGER NOT NULL DEFAULT 0,"
          + "applied_at INTEGER NOT NULL,"
          + "UNIQUE(inventory_id, slot_index))";

  private static volatile Database defaultDatabase;
  private final Database db;

  public record EnchantEntry(
      long inventoryId, int slotIndex, String enchantId, String scrollItemId, String grade,
      String statKey, String increaseType, float statValue, float relativeRate, long appliedAt) {}

  public record ApplyResult(
      EnchantEntry entry, String replacedEnchantId, long scrollInventoryId, int remainingScrolls) {}

  public record SlotApplyResult(
      ApplyResult applyResult,
      long targetInventoryId,
      String wornSlot,
      int scrollTab,
      int scrollSlot) {}

  private record TargetRef(long inventoryId, String wornSlot) {}

  public EnchantService(Database db) {
    if (db == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    this.db = db;
  }

  public static void installDefaultDatabase(Database db) {
    defaultDatabase = db;
  }

  public static void clearDefaultDatabase() {
    defaultDatabase = null;
  }
  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(SCHEMA_SQL);
    }
  }
  public ApplyResult applyEnchant(
      long characterId, long targetInventoryId, long scrollInventoryId, int slotIndex)
      throws SQLException {
    return applyInternal(characterId, targetInventoryId, scrollInventoryId, slotIndex,
        false, ThreadLocalRandom.current());
  }

  public ApplyResult applyEnchant(
      long characterId, long targetInventoryId, long scrollInventoryId, int slotIndex, RandomGenerator rng)
      throws SQLException {
    return applyInternal(characterId, targetInventoryId, scrollInventoryId, slotIndex, false, rng);
  }
  public ApplyResult replaceEnchant(
      long characterId, long targetInventoryId, long scrollInventoryId, int slotIndex, RandomGenerator rng)
      throws SQLException {
    return applyInternal(characterId, targetInventoryId, scrollInventoryId, slotIndex, true, rng);
  }

  public SlotApplyResult applyEnchantAtSlot(
      long characterId,
      int targetTab,
      int targetSlot,
      boolean worn,
      int scrollTab,
      int scrollSlot,
      int enchantSlot)
      throws SQLException {
    return applyEnchantAtSlot(
        characterId,
        targetTab,
        targetSlot,
        worn,
        scrollTab,
        scrollSlot,
        enchantSlot,
        ThreadLocalRandom.current());
  }

  public SlotApplyResult applyEnchantAtSlot(
      long characterId,
      int targetTab,
      int targetSlot,
      boolean worn,
      int scrollTab,
      int scrollSlot,
      int enchantSlot,
      RandomGenerator rng)
      throws SQLException {
    validateSlotApplyArgs(
        characterId, targetTab, targetSlot, worn, scrollTab, scrollSlot, enchantSlot, rng);
    try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      TargetRef target = resolveTargetRef(conn, characterId, targetTab, targetSlot, worn);
      long scrollId = resolveBagInventoryId(conn, characterId, scrollTab, scrollSlot, "Enchant scroll");
      if (target.inventoryId() == scrollId) {
        throw new IllegalArgumentException("Enchant target and scroll cannot be the same item");
      }
      ApplyResult applied =
          commitEnchant(conn, characterId, target.inventoryId(), scrollId, enchantSlot, false, rng);
      tx.commit();
      return new SlotApplyResult(applied, target.inventoryId(), target.wornSlot(), scrollTab, scrollSlot);
    }
  }

  private static void validateSlotApplyArgs(
      long characterId,
      int targetTab,
      int targetSlot,
      boolean worn,
      int scrollTab,
      int scrollSlot,
      int enchantSlot,
      RandomGenerator rng) {
    if (characterId <= 0 || targetSlot < 0 || scrollSlot < 0 || rng == null) {
      throw new IllegalArgumentException("Invalid enchant slot request parameters");
    }
    if (targetTab < 0 || targetTab >= InventoryTabIndex.TAB_COUNT
        || scrollTab < 0 || scrollTab >= InventoryTabIndex.TAB_COUNT) {
      throw new IllegalArgumentException("Invalid enchant inventory tab");
    }
    if (enchantSlot < 0 || enchantSlot >= MAX_ENCHANT_SLOTS) {
      throw new IllegalArgumentException("Invalid enchant slot index: " + enchantSlot);
    }
    if (!worn && targetTab == scrollTab && targetSlot == scrollSlot) {
      throw new IllegalArgumentException("Enchant target and scroll share the same bag slot");
    }
  }

  private static TargetRef resolveTargetRef(
      Connection conn, long characterId, int targetTab, int targetSlot, boolean worn)
      throws SQLException {
    if (!worn) {
      return new TargetRef(
          resolveBagInventoryId(conn, characterId, targetTab, targetSlot, "Enchant target"), null);
    }
    if (!TradeModels.tableExists(conn, "character_equipment")
        || !TradeModels.tableExists(conn, "equipment_slot_map")) {
      throw new IllegalArgumentException("Equipped slot map unavailable");
    }
    String sql =
        "SELECT v.id, m.slot FROM character_inventory v "
            + "JOIN character_equipment e ON e.character_id=v.character_id AND e.instance_id=v.id "
            + "JOIN equipment_slot_map m ON m.slot=e.slot AND m.enabled=1 AND m.equip_tab='BASIC' "
            + "WHERE v.character_id=? AND m.tab_index=? AND m.slot_index=? AND v.equipped=1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, targetTab);
      ps.setInt(3, targetSlot);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Equipped enchant target not found");
        }
        TargetRef ref = new TargetRef(rs.getLong(1), rs.getString(2));
        if (rs.next()) {
          throw new IllegalArgumentException("Ambiguous equipped enchant target");
        }
        return ref;
      }
    }
  }

  private static long resolveBagInventoryId(
      Connection conn, long characterId, int tab, int slot, String label) throws SQLException {
    String sql =
        "SELECT id FROM character_inventory "
            + "WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException(label + " not found");
        }
        long id = rs.getLong(1);
        if (rs.next()) {
          throw new IllegalArgumentException("Ambiguous " + label);
        }
        return id;
      }
    }
  }

  public boolean removeEnchant(long characterId, long targetInventoryId, int slotIndex)
      throws SQLException {
    if (characterId <= 0 || targetInventoryId <= 0 || slotIndex < 0 || slotIndex >= MAX_ENCHANT_SLOTS) {
      throw new IllegalArgumentException("Invalid enchant removal parameters");
    }
    try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      boolean removed = deleteOwnedEnchant(conn, characterId, targetInventoryId, slotIndex);
      tx.commit();
      return removed;
    }
  }

  public List<EnchantEntry> queryEnchants(long characterId, long targetInventoryId)
      throws SQLException {
    if (characterId <= 0 || targetInventoryId <= 0) {
      return List.of();
    }
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      return EnchantWireQueries.loadEnchants(conn, characterId, targetInventoryId);
    }
  }

  private record ItemSnap(
      long id, String itemId, int stackCount, boolean equipped, String equipPart,
      String grade, int level, String useEffect) {}

  private ApplyResult applyInternal(
      long characterId, long targetId, long scrollId, int slotIndex,
      boolean requireExisting, RandomGenerator rng)
      throws SQLException {
    if (characterId <= 0 || targetId <= 0 || scrollId <= 0 || targetId == scrollId) {
      throw new IllegalArgumentException("Invalid enchant item identifiers");
    }
    if (slotIndex < 0 || slotIndex >= MAX_ENCHANT_SLOTS || rng == null) {
      throw new IllegalArgumentException("Invalid enchant slot index: " + slotIndex);
    }
    try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      ApplyResult result = commitEnchant(
          conn, characterId, targetId, scrollId, slotIndex, requireExisting, rng);
      tx.commit();
      return result;
    }
  }

  private static ApplyResult commitEnchant(
      Connection conn, long characterId, long targetId, long scrollId, int slotIndex,
      boolean requireExisting, RandomGenerator rng)
      throws SQLException {
    ItemSnap target = readOwnedItem(conn, characterId, targetId);
    ItemSnap scroll = readOwnedItem(conn, characterId, scrollId);
    validateCompatibility(target, scroll);
    String previous = findExistingEnchantId(conn, target.id(), slotIndex);
    if (requireExisting && previous == null) {
      throw new IllegalArgumentException("No existing enchant to replace at slot " + slotIndex);
    }
    String statKey = deriveStatKey(scroll.itemId());
    float statVal = rollStatValue(scroll.grade(), scroll.level(), statKey, rng);
    if (!Float.isFinite(statVal) || statVal <= 0.0f) {
      throw new IllegalStateException("Rolled invalid enchant stat value: " + statVal);
    }
    int remaining = consumeScroll(conn, characterId, scroll.id(), scroll.stackCount());
    long now = System.currentTimeMillis() / 1000L;
    EnchantEntry entry =
        new EnchantEntry(target.id(), slotIndex, scroll.itemId(), scroll.itemId(), scroll.grade(),
            statKey, "PLUS", statVal, 0.0f, now);
    upsertEnchant(conn, characterId, entry);
    return new ApplyResult(entry, previous, scroll.id(), remaining);
  }

  private static ItemSnap readOwnedItem(Connection conn, long characterId, long inventoryId)
      throws SQLException {
    boolean hasExpire = TradeModels.columnExists(conn, "character_inventory", "expire_time");
    boolean hasTab = TradeModels.columnExists(conn, "character_inventory", "tab");
    boolean hasItemTab = TradeModels.columnExists(conn, "ItemInfo", "InventoryTab");
    String sql =
        "SELECT v.id,v.item_id,v.stack_count,v.equipped,COALESCE(i.EquipInfo_EquipPart,''),"
            + "COALESCE(i.Grade,'LOW'),CAST(COALESCE(NULLIF(i.ItemLevel,''),'1') AS INTEGER),"
            + "COALESCE(i.UsableInfo_UseEffect,''),"
            + (hasExpire ? "COALESCE(v.expire_time,'')," : "'',")
            + (hasTab ? "COALESCE(v.tab,0)," : "0,")
            + (hasItemTab ? "COALESCE(i.InventoryTab,'') " : "'' ")
            + "FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id "
            + "WHERE v.id=? AND v.character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, inventoryId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Item not owned by character: " + inventoryId);
        }
        validateItemState(conn, inventoryId, rs.getString(9), rs.getInt(10), rs.getString(11));
        return new ItemSnap(
            rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4) != 0,
            rs.getString(5).toUpperCase(Locale.ROOT), rs.getString(6).toUpperCase(Locale.ROOT),
            Math.max(1, rs.getInt(7)), rs.getString(8).toUpperCase(Locale.ROOT));
      }
    }
  }

  private static void validateItemState(
      Connection conn, long inventoryId, String expireTime, int tab, String inventoryTab)
      throws SQLException {
    if (expireTime != null && !expireTime.isBlank()) {
      LocalDateTime parsed;
      try {
        parsed = FeaturePackets.parseExpire(expireTime);
      } catch (DateTimeParseException ex) {
        throw new IllegalArgumentException("Invalid item expiration: " + inventoryId, ex);
      }
      if (parsed == null || !parsed.isAfter(LocalDateTime.now())) {
        throw new IllegalArgumentException("Item has expired: " + inventoryId);
      }
    }
    if (tab < 0 || tab >= InventoryTabIndex.TAB_COUNT) {
      throw new IllegalArgumentException("Invalid inventory tab: " + tab);
    }
    String normTab = inventoryTab == null ? "" : inventoryTab.trim().toUpperCase(Locale.ROOT);
    if ("QUEST_TAB".equals(normTab) || "PENDING".equals(normTab)) {
      throw new IllegalArgumentException("Unsupported inventory tab: " + normTab);
    }
    if (!normTab.isEmpty() && TradeModels.tableExists(conn, "inventory_tab_map")) {
      EnchantWireQueries.verifyMappedTab(conn, normTab, tab);
    }
  }

  private static void validateCompatibility(ItemSnap target, ItemSnap scroll) {
    if (target.stackCount() != 1) {
      throw new IllegalArgumentException("Enchant target must be a single equipment instance");
    }
    if (scroll.equipped() || scroll.stackCount() < 1) {
      throw new IllegalArgumentException("Enchant scroll is unavailable");
    }
    boolean isAvatarScroll = "ENCHANT_AVATAR".equals(scroll.useEffect());
    boolean isEquipScroll = "ENCHANT".equals(scroll.useEffect());
    if (!isAvatarScroll && !isEquipScroll) {
      throw new IllegalArgumentException("Item is not an enchant scroll: " + scroll.itemId());
    }
    if (isAvatarScroll && !AVATAR_PARTS.contains(target.equipPart())) {
      throw new IllegalArgumentException(
          "Avatar enchant scroll incompatible with part: " + target.equipPart());
    }
    if (isEquipScroll && !EQUIP_PARTS.contains(target.equipPart())) {
      throw new IllegalArgumentException(
          "Equipment enchant scroll incompatible with part: " + target.equipPart());
    }
  }

  private static String deriveStatKey(String scrollItemId) {
    String lower = scrollItemId.toLowerCase(Locale.ROOT);
    if (lower.contains("critical") || lower.contains("crit")) {
      return "CriticalRate";
    }
    if (lower.contains("armor") || lower.contains("def")) {
      return "DefensePower";
    }
    if (lower.contains("hp") || lower.contains("vital")) {
      return "MaxHp";
    }
    if (lower.contains("mp")) {
      return "MaxMp";
    }
    if (lower.contains("speed") || lower.contains("haste")) {
      return "AttackSpeed";
    }
    return "AttackPower";
  }

  private static float rollStatValue(String grade, int itemLevel, String statKey, RandomGenerator rng) {
    float mult = GRADE_MULT.getOrDefault(grade, 1.0f);
    float base = 12.0f;
    float levelFactor = 1.0f + itemLevel * 0.08f;
    if ("MaxHp".equals(statKey)) {
      base = 60.0f;
    } else if ("AttackSpeed".equals(statKey)) {
      base = 0.02f;
      levelFactor = 1.0f + itemLevel * 0.005f;
    }
    float variance = 0.85f + (rng.nextFloat() * 0.30f);
    return Math.round(base * mult * levelFactor * variance * 100.0f) / 100.0f;
  }

  private static String findExistingEnchantId(Connection conn, long inventoryId, int slotIndex)
      throws SQLException {
    String sql = "SELECT enchant_id FROM character_item_enchants WHERE inventory_id=? AND slot_index=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, inventoryId);
      ps.setInt(2, slotIndex);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static int consumeScroll(Connection conn, long characterId, long scrollId, int stackCount)
      throws SQLException {
    String sql = stackCount == 1
        ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=1"
        : "UPDATE character_inventory SET stack_count=stack_count-1 WHERE id=? AND character_id=? AND stack_count=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, scrollId);
      ps.setLong(2, characterId);
      if (stackCount != 1) {
        ps.setInt(3, stackCount);
      }
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Enchant scroll stack changed concurrently");
      }
      return stackCount - 1;
    }
  }

  private static void upsertEnchant(Connection conn, long characterId, EnchantEntry entry)
      throws SQLException {
    String sql =
        "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
            + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,applied_at)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(inventory_id,slot_index) DO UPDATE SET"
            + " character_id=excluded.character_id,enchant_id=excluded.enchant_id,"
            + "scroll_item_id=excluded.scroll_item_id,grade=excluded.grade,"
            + "stat_key=excluded.stat_key,increase_type=excluded.increase_type,"
            + "stat_value=excluded.stat_value,relative_rate=excluded.relative_rate,"
            + "applied_at=excluded.applied_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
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
        throw new SQLException("The enchant write did not store exactly one slot");
      }
    }
  }

  private static boolean deleteOwnedEnchant(Connection conn, long characterId, long inventoryId, int slotIndex)
      throws SQLException {
    String sql = "DELETE FROM character_item_enchants WHERE character_id=? AND inventory_id=? AND slot_index=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, inventoryId);
      ps.setInt(3, slotIndex);
      return ps.executeUpdate() > 0;
    }
  }

  public static int bindMarketProductEnchants(
      Connection conn, long characterId, long marketProductId, long inventoryId)
      throws SQLException {
    if (characterId <= 0L || marketProductId == 0L || inventoryId <= 0L) {
      throw new IllegalArgumentException("Invalid market enchant binding parameters");
    }
    ensureSchema(conn);
    String sql =
        "UPDATE character_item_enchants SET market_product_id=? "
            + "WHERE character_id=? AND inventory_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, marketProductId);
      ps.setLong(2, characterId);
      ps.setLong(3, inventoryId);
      int updated = ps.executeUpdate();
      if (updated <= 0) {
        throw new IllegalArgumentException(
            "No owned enchants bound for character " + characterId + " inventory " + inventoryId);
      }
      return updated;
    }
  }

  @Deprecated
  public static void bindMarketProductEnchants(Connection conn, long marketProductId, long inventoryId)
      throws SQLException {
    long ownerId = EnchantWireQueries.resolveInventoryOwner(conn, inventoryId);
    if (ownerId <= 0L) {
      throw new IllegalArgumentException("Inventory item not found for market bind: " + inventoryId);
    }
    bindMarketProductEnchants(conn, ownerId, marketProductId, inventoryId);
  }

  public static Map<Integer, String> loadMarketEnchantIds(long marketProductId) {
    Database current = defaultDatabase;
    if (current == null || marketProductId == 0L) {
      return Map.of();
    }
    try (Connection conn = current.open()) {
      ensureSchema(conn);
      return EnchantWireQueries.queryMarketEnchantIds(conn, marketProductId);
    } catch (SQLException ex) {
      throw new IllegalStateException(
          "Failed to load market enchant IDs for product " + marketProductId, ex);
    }
  }

  public static List<Map<String, Object>> toWireEnchants(List<EnchantEntry> entries) {
    return EnchantWireQueries.toWireEnchants(entries);
  }

  public static List<Map<String, Object>> loadWireEnchants(
      Connection conn, long characterId, long inventoryId) throws SQLException {
    if (conn == null || characterId <= 0L || inventoryId <= 0L
        || !TradeModels.tableExists(conn, "character_item_enchants")) {
      return List.of();
    }
    return toWireEnchants(EnchantWireQueries.loadEnchants(conn, characterId, inventoryId));
  }

  public static List<Map<String, Object>> loadWireEnchants(long characterId, long inventoryId) {
    Database current = defaultDatabase;
    if (current == null || characterId <= 0L || inventoryId <= 0L) {
      return List.of();
    }
    try (Connection conn = current.open()) {
      return loadWireEnchants(conn, characterId, inventoryId);
    } catch (SQLException ex) {
      throw new IllegalStateException(
          "Failed to load enchants for character " + characterId + " item " + inventoryId, ex);
    }
  }

  public static List<Map<String, Object>> loadWireEnchantsByInventoryId(long inventoryId) {
    Database current = defaultDatabase;
    if (current == null || inventoryId <= 0L) {
      return List.of();
    }
    try (Connection conn = current.open()) {
      if (!TradeModels.tableExists(conn, "character_item_enchants")) {
        return List.of();
      }
      return EnchantWireQueries.queryWireEnchantsByInventoryId(conn, inventoryId);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to load enchants for inventory " + inventoryId, ex);
    }
  }

  public static List<Map<String, Object>> loadWireEnchantsBySerial(long characterId, long itemSerial) {
    return characterId <= 0L ? List.of() : loadWireBySerialInternal(characterId, itemSerial);
  }

  @Deprecated
  public static List<Map<String, Object>> loadWireEnchantsBySerial(long itemSerial) {
    return loadWireBySerialInternal(0L, itemSerial);
  }

  private static List<Map<String, Object>> loadWireBySerialInternal(long characterId, long itemSerial) {
    Database current = defaultDatabase;
    if (current == null || itemSerial <= 0L) {
      return List.of();
    }
    try (Connection conn = current.open()) {
      if (!TradeModels.tableExists(conn, "character_item_enchants")) {
        return List.of();
      }
      return EnchantWireQueries.queryWireEnchantsBySerial(conn, characterId, itemSerial);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to load enchants for item serial " + itemSerial, ex);
    }
  }

}
