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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;

/** Persistent enchant service backed by SQLite character_item_enchants. */
public final class EnchantService {
  public static final int MAX_ENCHANT_SLOTS = 4;

  private static final Set<String> AVATAR_PARTS =
      Set.of("AVATAR", "COSTUME", "AVATAR_WEAPON", "AVATAR_HEAD", "AVATAR_UPPER",
          "AVATAR_LOWER", "AVATAR_HAND", "AVATAR_FOOT", "WING", "BADGE", "WAPPEN");
  private static final Set<String> EQUIP_PARTS =
      Set.of("MAIN_WEAPON", "SUB_WEAPON", "HEAD", "UPPER", "LOWER", "HAND", "FOOT",
          "SHOULDER", "BELT", "EAR", "NECK", "FINGER", "RING", "BRACELET", "DICE", "BELTACC");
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
    return applyInternal(characterId, targetInventoryId, scrollInventoryId, slotIndex, false, ThreadLocalRandom.current());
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

  public boolean removeEnchant(long characterId, long targetInventoryId, int slotIndex)
      throws SQLException {
    if (characterId <= 0 || targetInventoryId <= 0 || slotIndex < 0 || slotIndex >= MAX_ENCHANT_SLOTS) {
      throw new IllegalArgumentException("Invalid enchant removal parameters");
    }
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        ensureSchema(conn);
        boolean removed = deleteOwnedEnchant(conn, characterId, targetInventoryId, slotIndex);
        tx.execute("COMMIT");
        return removed;
      } catch (Exception ex) {
        rollbackQuietly(tx, ex);
        throw ex;
      }
    }
  }

  public List<EnchantEntry> queryEnchants(long characterId, long targetInventoryId)
      throws SQLException {
    if (characterId <= 0 || targetInventoryId <= 0) {
      return List.of();
    }
    try (Connection conn = db.open()) {
      ensureSchema(conn);
      return loadEnchants(conn, characterId, targetInventoryId);
    }
  }

  private record ItemSnap(long id, String itemId, int stackCount, boolean equipped, String equipPart, String grade, int level, String useEffect) {}

  private ApplyResult applyInternal(
      long characterId, long targetId, long scrollId, int slotIndex, boolean requireExisting, RandomGenerator rng)
      throws SQLException {
    if (characterId <= 0 || targetId <= 0 || scrollId <= 0 || targetId == scrollId) {
      throw new IllegalArgumentException("Invalid enchant item identifiers");
    }
    if (slotIndex < 0 || slotIndex >= MAX_ENCHANT_SLOTS || rng == null) {
      throw new IllegalArgumentException("Invalid enchant slot index: " + slotIndex);
    }
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        ensureSchema(conn);
        ApplyResult result = commitEnchant(conn, characterId, targetId, scrollId, slotIndex, requireExisting, rng);
        tx.execute("COMMIT");
        return result;
      } catch (Exception ex) {
        rollbackQuietly(tx, ex);
        throw ex;
      }
    }
  }

  private static ApplyResult commitEnchant(
      Connection conn, long characterId, long targetId, long scrollId, int slotIndex, boolean requireExisting, RandomGenerator rng)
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
        new EnchantEntry(target.id(), slotIndex, scroll.itemId(), scroll.itemId(), scroll.grade(), statKey, "PLUS", statVal, 0.0f, now);
    upsertEnchant(conn, characterId, entry);
    return new ApplyResult(entry, previous, scroll.id(), remaining);
  }

  private static ItemSnap readOwnedItem(Connection conn, long characterId, long inventoryId)
      throws SQLException {
    String sql =
        "SELECT v.id,v.item_id,v.stack_count,v.equipped,COALESCE(i.EquipInfo_EquipPart,''),"
            + "COALESCE(i.Grade,'LOW'),CAST(COALESCE(NULLIF(i.ItemLevel,''),'1') AS INTEGER),"
            + "COALESCE(i.UsableInfo_UseEffect,'') "
            + "FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id "
            + "WHERE v.id=? AND v.character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, inventoryId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Item not owned by character: " + inventoryId);
        }
        return new ItemSnap(
            rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4) != 0,
            rs.getString(5).toUpperCase(Locale.ROOT), rs.getString(6).toUpperCase(Locale.ROOT),
            Math.max(1, rs.getInt(7)), rs.getString(8).toUpperCase(Locale.ROOT));
      }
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
      throw new IllegalArgumentException("Avatar enchant scroll incompatible with part: " + target.equipPart());
    }
    if (isEquipScroll && !EQUIP_PARTS.contains(target.equipPart())) {
      throw new IllegalArgumentException("Equipment enchant scroll incompatible with part: " + target.equipPart());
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
      ps.executeUpdate();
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

  private static List<EnchantEntry> loadEnchants(Connection conn, long characterId, long inventoryId)
      throws SQLException {
    String sql =
        "SELECT inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,"
            + "increase_type,stat_value,relative_rate,applied_at "
            + "FROM character_item_enchants WHERE character_id=? AND inventory_id=? ORDER BY slot_index";
    List<EnchantEntry> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, inventoryId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new EnchantEntry(
              rs.getLong(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getString(5),
              rs.getString(6), rs.getString(7), rs.getFloat(8), rs.getFloat(9), rs.getLong(10)));
        }
      }
    }
    return List.copyOf(out);
  }

  public static void bindMarketProductEnchants(Connection conn, long marketProductId, long inventoryId)
      throws SQLException {
    ensureSchema(conn);
    String sql = "UPDATE character_item_enchants SET market_product_id=? WHERE inventory_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, marketProductId);
      ps.setLong(2, inventoryId);
      ps.executeUpdate();
    }
  }

  public static Map<Integer, String> loadMarketEnchantIds(long marketProductId) {
    Database current = defaultDatabase;
    if (current == null || marketProductId == 0L) {
      return Map.of();
    }
    try (Connection conn = current.open()) {
      ensureSchema(conn);
      return queryMarketEnchantIds(conn, marketProductId);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to load market enchant IDs for product " + marketProductId, ex);
    }
  }

  private static Map<Integer, String> queryMarketEnchantIds(Connection conn, long marketProductId)
      throws SQLException {
    String sql = "SELECT slot_index,enchant_id FROM character_item_enchants WHERE market_product_id=? ORDER BY slot_index";
    Map<Integer, String> out = new LinkedHashMap<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, marketProductId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.put(rs.getInt(1), rs.getString(2));
        }
      }
    }
    return Map.copyOf(out);
  }

  public static List<Map<String, Object>> toWireEnchants(List<EnchantEntry> entries) {
    if (entries == null || entries.isEmpty()) {
      return List.of();
    }
    List<Map<String, Object>> wireList = new ArrayList<>(entries.size());
    for (EnchantEntry e : entries) {
      Map<String, Object> statusNode = new LinkedHashMap<>();
      statusNode.put("Id", e.statKey());
      statusNode.put("IncreaseType", e.increaseType());
      statusNode.put("Value", e.statValue());
      statusNode.put("RelativeRate", e.relativeRate());
      Map<String, Object> enchantData = new LinkedHashMap<>();
      enchantData.put("Id", e.enchantId());
      enchantData.put("Statuses", List.of(Map.of("Value", statusNode)));
      enchantData.put("EventOptions", List.of());
      Map<String, Object> mapEntry = new LinkedHashMap<>();
      mapEntry.put("Key", Integer.toUnsignedLong(e.slotIndex()));
      mapEntry.put("Value", enchantData);
      wireList.add(mapEntry);
    }
    return List.copyOf(wireList);
  }

  public static List<Map<String, Object>> loadWireEnchantsBySerial(long itemSerial) {
    Database current = defaultDatabase;
    if (current == null || itemSerial <= 0L) {
      return List.of();
    }
    try (Connection conn = current.open()) {
      ensureSchema(conn);
      return queryWireEnchantsBySerial(conn, itemSerial);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to load enchants for item serial " + itemSerial, ex);
    }
  }

  private static List<Map<String, Object>> queryWireEnchantsBySerial(Connection conn, long serial)
      throws SQLException {
    String sql =
        "SELECT e.inventory_id,e.slot_index,e.enchant_id,e.scroll_item_id,e.grade,e.stat_key,"
            + "e.increase_type,e.stat_value,e.relative_rate,e.applied_at "
            + "FROM character_item_enchants e JOIN character_inventory v ON v.id=e.inventory_id "
            + "WHERE v.item_serial=? ORDER BY e.slot_index";
    List<EnchantEntry> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, serial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new EnchantEntry(
              rs.getLong(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getString(5),
              rs.getString(6), rs.getString(7), rs.getFloat(8), rs.getFloat(9), rs.getLong(10)));
        }
      }
    }
    return toWireEnchants(out);
  }

  private static void rollbackQuietly(Statement tx, Exception original) {
    try {
      tx.execute("ROLLBACK");
    } catch (SQLException rollbackErr) {
      original.addSuppressed(rollbackErr);
    }
  }
}
