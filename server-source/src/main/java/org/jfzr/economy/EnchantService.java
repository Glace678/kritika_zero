/* 【模块职责】提供装备附魔的施加、替换、查询与移除服务，持久化至 SQLite。
 * 【上游入口与下游输出】供路由/物品编解码/市场列表调用；写入 character_item_enchants 并扣减卷轴库存。
 * 【线程模型与不变量】写操作均在 BEGIN IMMEDIATE 事务中完成，卷轴消耗与附魔写入原子提交或回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更槽位或属性计算后跑 PhaseDProgressionRegression 校验回滚与编解码。
 */

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.util.InventoryTabIndex;

/** Persistent enchant service backed by SQLite character_item_enchants. */
public final class EnchantService {
  public static final int MAX_ENCHANT_SLOTS = 4;
  private static final int ALLOWED_EQUIP_ENCHANT_SLOTS = 1;

  private static final Set<String> AVATAR_ONLY_PARTS =
      Set.of("AVATAR", "COSTUME", "AVATAR_WEAPON", "AVATAR_HEAD", "AVATAR_UPPER",
          "AVATAR_LOWER", "AVATAR_HAND", "AVATAR_FOOT", "BACK", "FACE", "UPPERACC", "LOWERACC",
          "WING", "BADGE", "WAPPEN", "EVENT", "EVENT_WEAPON", "FOOTPRINT");
  private static final Set<String> EQUIP_PARTS =
      Set.of("MAIN_WEAPON", "SUB_WEAPON", "HEAD", "UPPER", "LOWER", "HAND", "FOOT",
          "SHOULDER", "BELT", "EAR", "NECK", "FINGER", "BRACELET", "DICE", "BELTACC",
          "AETHERARTIFACT", "CATALAPIS", "TALISMAN");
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
  private static volatile Path defaultResourceRoot;
  private final Database db;
  private final Path resourceRoot;

  public record EnchantEntry(
      long inventoryId, int slotIndex, String enchantId, String scrollItemId, String grade,
      String statKey, String increaseType, float statValue, float relativeRate, long appliedAt) {}

  public record ApplyResult(
      EnchantEntry entry, String replacedEnchantId, long scrollInventoryId, int remainingScrolls,
      boolean targetEquipped) {
    public ApplyResult(
        EnchantEntry entry, String replacedEnchantId, long scrollInventoryId, int remainingScrolls) {
      this(entry, replacedEnchantId, scrollInventoryId, remainingScrolls, false);
    }
  }

  public record SlotApplyResult(
      ApplyResult applyResult,
      long targetInventoryId,
      String wornSlot,
      int scrollTab,
      int scrollSlot,
      boolean wardrobeWorn) {
    public SlotApplyResult(
        ApplyResult applyResult,
        long targetInventoryId,
        String wornSlot,
        int scrollTab,
        int scrollSlot) {
      this(applyResult, targetInventoryId, wornSlot, scrollTab, scrollSlot, false);
    }
  }

  private record TargetRef(long inventoryId, String wornSlot, boolean wardrobeWorn) {}

  public EnchantService(Database db) {
    this(db, resolveDefaultResourceRoot());
  }

  public EnchantService(Database db, Path resourceRoot) {
    if (db == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    this.db = db;
    this.resourceRoot = resourceRoot;
  }

  public static void installDefaultDatabase(Database db) {
    defaultDatabase = db;
  }

  public static void clearDefaultDatabase() {
    defaultDatabase = null;
  }

  public static void installDefaultResourceRoot(Path resourceRoot) {
    defaultResourceRoot = resourceRoot;
  }

  public static void clearDefaultResourceRoot() {
    defaultResourceRoot = null;
  }

  private static Path resolveDefaultResourceRoot() {
    Path installed = defaultResourceRoot;
    if (installed != null) {
      return installed;
    }
    String prop = System.getProperty("jfzr.test.resources");
    if (prop != null && !prop.isBlank()) {
      Path fromProp = Path.of(prop);
      if (Files.isDirectory(fromProp)) {
        return fromProp;
      }
    }
    Path local = Path.of("Resource");
    return Files.isRegularFile(local.resolve("Common/Database/EnchantInfoList.xml")) ? local : null;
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
      EconomyTransaction.requireActiveCharacter(conn, characterId);
      TargetRef target = resolveTargetRef(conn, characterId, targetTab, targetSlot, worn);
      long scrollId = resolveBagInventoryId(conn, characterId, scrollTab, scrollSlot, "Enchant scroll");
      if (target.inventoryId() == scrollId) {
        throw new IllegalArgumentException("Enchant target and scroll cannot be the same item");
      }
      ApplyResult applied =
          commitEnchant(
              conn, characterId, target.inventoryId(), scrollId, enchantSlot, false, rng, resourceRoot);
      tx.commit();
      return new SlotApplyResult(
          applied,
          target.inventoryId(),
          target.wornSlot(),
          scrollTab,
          scrollSlot,
          target.wardrobeWorn());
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
    if (enchantSlot < 0 || enchantSlot >= ALLOWED_EQUIP_ENCHANT_SLOTS) {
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
          resolveBagInventoryId(conn, characterId, targetTab, targetSlot, "Enchant target"),
          null,
          false);
    }
    if (targetTab == 0) {
      return resolveBasicWornTarget(conn, characterId, targetSlot);
    }
    if (targetTab == 1 || targetTab == 2) {
      return resolveWardrobeWornTarget(conn, characterId, targetTab, targetSlot);
    }
    throw new IllegalArgumentException("Unsupported equipped enchant tab: " + targetTab);
  }

  private static TargetRef resolveBasicWornTarget(
      Connection conn, long characterId, int targetSlot) throws SQLException {
    if (!TradeModels.tableExists(conn, "character_equipment")
        || !TradeModels.tableExists(conn, "equipment_slot_map")) {
      throw new IllegalArgumentException("Equipped slot map unavailable");
    }
    String sql =
        "SELECT v.id, m.slot FROM character_inventory v "
            + "JOIN character_equipment e ON e.character_id=v.character_id AND e.instance_id=v.id "
            + "JOIN equipment_slot_map m ON m.slot=e.slot AND m.enabled=1 "
            + "AND m.equip_tab='BASIC' AND m.tab_index=0 "
            + "WHERE v.character_id=? AND m.slot_index=? AND v.equipped=1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, targetSlot);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Equipped enchant target not found");
        }
        TargetRef ref = new TargetRef(rs.getLong(1), rs.getString(2), false);
        if (rs.next()) {
          throw new IllegalArgumentException("Ambiguous equipped enchant target");
        }
        return ref;
      }
    }
  }

  private static TargetRef resolveWardrobeWornTarget(
      Connection conn, long characterId, int targetTab, int targetSlot) throws SQLException {
    if (!TradeModels.tableExists(conn, "p3_worn")) {
      throw new IllegalArgumentException("Worn wardrobe slot table unavailable");
    }
    String sql =
        "SELECT v.id FROM p3_worn w "
            + "JOIN character_inventory v ON v.character_id = w.character_id AND v.id = w.instance "
            + "WHERE w.character_id = ? AND w.tab = ? AND w.slot = ? AND v.equipped = 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, targetTab);
      ps.setInt(3, targetSlot);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Equipped enchant target not found");
        }
        TargetRef ref = new TargetRef(rs.getLong(1), null, true);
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
      EnchantWireQueries.readOwnedItem(conn, characterId, targetInventoryId);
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
      if (!TradeModels.tableExists(conn, "character_item_enchants")) {
        return List.of();
      }
      return EnchantWireQueries.loadEnchants(conn, characterId, targetInventoryId);
    }
  }

  /** Read-only batch aggregation by equipment instance_id for status calculation callers. */
  public Map<Long, List<EnchantEntry>> queryEnchantsByInstanceIds(
      long characterId, Collection<Long> instanceIds) throws SQLException {
    if (characterId <= 0L || instanceIds == null || instanceIds.isEmpty()) {
      return Map.of();
    }
    try (Connection conn = db.open()) {
      return EnchantWireQueries.loadEnchantsByInstanceIds(conn, characterId, instanceIds);
    }
  }

  /** Read-only batch aggregation on an existing Connection (no DDL/writes). */
  public static Map<Long, List<EnchantEntry>> loadEnchantsByInstanceIds(
      Connection conn, long characterId, Collection<Long> instanceIds) throws SQLException {
    return EnchantWireQueries.loadEnchantsByInstanceIds(conn, characterId, instanceIds);
  }

  private ApplyResult applyInternal(
      long characterId, long targetId, long scrollId, int slotIndex,
      boolean requireExisting, RandomGenerator rng)
      throws SQLException {
    if (characterId <= 0 || targetId <= 0 || scrollId <= 0 || targetId == scrollId) {
      throw new IllegalArgumentException("Invalid enchant item identifiers");
    }
    if (slotIndex < 0 || slotIndex >= ALLOWED_EQUIP_ENCHANT_SLOTS || rng == null) {
      throw new IllegalArgumentException("Invalid enchant slot index: " + slotIndex);
    }
    try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      ApplyResult result = commitEnchant(
          conn, characterId, targetId, scrollId, slotIndex, requireExisting, rng, resourceRoot);
      tx.commit();
      return result;
    }
  }

  private static ApplyResult commitEnchant(
      Connection conn, long characterId, long targetId, long scrollId, int slotIndex,
      boolean requireExisting, RandomGenerator rng, Path resourceRoot)
      throws SQLException {
    EnchantWireQueries.ItemSnap target = EnchantWireQueries.readOwnedItem(conn, characterId, targetId);
    EnchantWireQueries.ItemSnap scroll = EnchantWireQueries.readOwnedItem(conn, characterId, scrollId);
    EnchantSdbResolver.EnchantSpec spec =
        EnchantSdbResolver.resolve(
            conn, scroll.itemId(), scroll.paramsKey(), scroll.paramsVal(),
            scroll.statusKey(), scroll.statusVal(), resourceRoot);
    validateCompatibility(conn, characterId, target, scroll, spec, slotIndex);
    ensureNotMarketEscrowed(conn, target.id());
    ensureNoCrossSlotDuplicate(conn, target.id(), slotIndex, spec);
    String previous = findExistingEnchantId(conn, target.id(), slotIndex);
    if (requireExisting && previous == null) {
      throw new IllegalArgumentException("No existing enchant to replace at slot " + slotIndex);
    }
    float statVal = spec.rollValue(rng);
    if (!Float.isFinite(statVal) || statVal == 0.0f) {
      throw new IllegalStateException("Rolled invalid enchant stat value: " + statVal);
    }
    int remaining = consumeScroll(conn, characterId, scroll.id(), scroll.stackCount());
    long now = System.currentTimeMillis() / 1000L;
    EnchantEntry entry =
        new EnchantEntry(target.id(), slotIndex, spec.enchantId(), scroll.itemId(), scroll.grade(),
            spec.statKey(), spec.increaseType(), statVal, spec.relativeRate(), now);
    upsertEnchant(conn, characterId, entry);
    return new ApplyResult(entry, previous, scroll.id(), remaining, target.equipped());
  }

  private static int allowedEnchantSlots(EnchantWireQueries.ItemSnap target) {
    return ALLOWED_EQUIP_ENCHANT_SLOTS;
  }

  private static void validateCompatibility(
      Connection conn,
      long characterId,
      EnchantWireQueries.ItemSnap target,
      EnchantWireQueries.ItemSnap scroll,
      EnchantSdbResolver.EnchantSpec spec,
      int slotIndex)
      throws SQLException {
    if (slotIndex < 0 || slotIndex >= allowedEnchantSlots(target)) {
      throw new IllegalArgumentException("Invalid enchant slot index: " + slotIndex);
    }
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
    String targetPart = EnchantSdbResolver.canonicalPart(target.equipPart());
    boolean targetIsAvatar =
        "AVATAR_TAB".equals(target.inventoryTab()) || AVATAR_ONLY_PARTS.contains(targetPart);
    boolean targetIsEquip =
        !"AVATAR_TAB".equals(target.inventoryTab()) && EQUIP_PARTS.contains(targetPart);
    if (isAvatarScroll && !targetIsAvatar) {
      throw new IllegalArgumentException(
          "Avatar enchant scroll incompatible with part: " + target.equipPart());
    }
    if (isEquipScroll && !targetIsEquip) {
      throw new IllegalArgumentException(
          "Equipment enchant scroll incompatible with part: " + target.equipPart());
    }
    if (spec == null || spec.allowedParts().isEmpty()) {
      throw new IllegalArgumentException(
          "Missing valid SDB enchant definition for scroll: " + scroll.itemId());
    }
    if (!spec.allowedParts().contains(targetPart)) {
      throw new IllegalArgumentException(
          "Enchant scroll " + scroll.itemId() + " incompatible with part: " + target.equipPart());
    }
    if (isUnidentifiedTarget(target)) {
      throw new IllegalArgumentException(
          "Cannot enchant unidentified equipment: " + target.itemId());
    }
    validateScrollLimits(conn, characterId, target, scroll);
  }

  private static boolean isUnidentifiedTarget(EnchantWireQueries.ItemSnap target) {
    String identifiedFlag = target.equipIdentified() == null ? "" : target.equipIdentified().trim();
    boolean requiresIdentify =
        "false".equalsIgnoreCase(identifiedFlag) || "0".equals(identifiedFlag);
    if (!requiresIdentify) {
      return false;
    }
    String optionChoice = target.optionChoice();
    return optionChoice == null || optionChoice.isBlank();
  }

  private static void validateScrollLimits(
      Connection conn,
      long characterId,
      EnchantWireQueries.ItemSnap target,
      EnchantWireQueries.ItemSnap scroll)
      throws SQLException {
    var gradeRange = EquipmentIdentificationValues.parseLimitRange(scroll.targetLimitGrade());
    if (!EquipmentIdentificationValues.isUnlimited(gradeRange)
        && !gradeRange.has(EquipmentIdentificationValues.gradeRank(target.grade()))) {
      throw new IllegalArgumentException(
          "Enchant target grade " + target.grade()
              + " out of scroll limit " + scroll.targetLimitGrade());
    }
    var itemLevelRange =
        EquipmentIdentificationValues.parseLimitRange(scroll.targetLimitItemLevel());
    if (!EquipmentIdentificationValues.isUnlimited(itemLevelRange)
        && !itemLevelRange.has(target.level())) {
      throw new IllegalArgumentException(
          "Enchant target item level " + target.level()
              + " out of scroll limit " + scroll.targetLimitItemLevel());
    }
    var charLevelRange = EquipmentIdentificationValues.parseLimitRange(scroll.limitLevel());
    if (!EquipmentIdentificationValues.isUnlimited(charLevelRange)) {
      Integer charLevel = EnchantWireQueries.readCharacterLevel(conn, characterId);
      if (charLevel != null && !charLevelRange.has(charLevel)) {
        throw new IllegalArgumentException(
            "Character level " + charLevel + " out of scroll limit " + scroll.limitLevel());
      }
    }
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

  private static void ensureNotMarketEscrowed(Connection conn, long inventoryId)
      throws SQLException {
    String sql =
        "SELECT 1 FROM character_item_enchants WHERE inventory_id=? AND market_product_id!=0 LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, inventoryId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          throw new IllegalStateException("Item is market-escrowed and read-only: " + inventoryId);
        }
      }
    }
  }

  private static void ensureNoCrossSlotDuplicate(
      Connection conn, long inventoryId, int slotIndex, EnchantSdbResolver.EnchantSpec spec)
      throws SQLException {
    String sql =
        "SELECT slot_index, enchant_id, stat_key FROM character_item_enchants "
            + "WHERE inventory_id=? AND slot_index<>?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, inventoryId);
      ps.setInt(2, slotIndex);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if (isDuplicateEnchant(rs.getString(2), rs.getString(3), spec)) {
            throw new IllegalArgumentException(
                "Duplicate enchant across slots on item " + inventoryId
                    + " (conflicts with slot " + rs.getInt(1) + ")");
          }
        }
      }
    }
  }

  private static boolean isDuplicateEnchant(
      String existingEnchantId, String existingStatKey, EnchantSdbResolver.EnchantSpec spec) {
    return equalsIgnoreCaseNonBlank(existingEnchantId, spec.enchantId())
        || equalsIgnoreCaseNonBlank(existingStatKey, spec.statKey());
  }

  private static boolean equalsIgnoreCaseNonBlank(String a, String b) {
    return a != null && b != null && !a.isBlank() && !b.isBlank() && a.equalsIgnoreCase(b);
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
            + "applied_at=excluded.applied_at"
            + " WHERE character_item_enchants.market_product_id=0";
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
    EconomyTransaction.requireActiveCharacter(conn, characterId);
    String sql =
        "DELETE FROM character_item_enchants "
            + "WHERE character_id=? AND inventory_id=? AND slot_index=? AND market_product_id=0";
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

  public static int bindMarketProductEnchants(
      Connection conn, long characterId, long marketProductId, long inventoryId, long escrowedItemUid)
      throws SQLException {
    return EnchantWireQueries.bindMarketProductEnchants(
        conn, characterId, marketProductId, inventoryId, escrowedItemUid);
  }

  public static Map<Integer, String> loadMarketEnchantIds(Connection conn, long marketProductId)
      throws SQLException {
    return EnchantWireQueries.queryMarketEnchantIds(conn, marketProductId);
  }

  public static Map<Integer, String> loadMarketEnchantIds(long marketProductId) {
    Database current = defaultDatabase;
    if (current == null || marketProductId == 0L) {
      return Map.of();
    }
    try (Connection conn = current.open()) {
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
