/* 【模块职责】处理城镇便捷功能中的时装快捷栏分页查询、登记持久化、一键换装与登录只读加载。
 * 【上游入口与下游输出】由 P12InventoryTransformService 派发 0x0F06/0x2483/0x951F，读写 p12_avatar_quickslot、character_inventory 与 p3_worn。
 * 【线程模型与不变量】所有写操作在 P12WaveStateDao.runAtomic 单写事务内完成，校验失败抛 BusinessRejectionException 全量回滚；容量恒为默认 8 加已购增量。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动后运行 AvatarQuickSlotTownConvenienceRegression、P12AllWavesRegression 与 P12DeepeningRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.WeakHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.util.SlotKey;

/**
 * Town convenience service for Avatar QuickSlot persistence, pagination queries, and atomic swaps.
 */
final class P12TownAvatarQuickSlotService {
  public static final int DEFAULT_CAPACITY = 8;
  public static final int MAX_CAPACITY = 40;
  public static final int MAX_PREMIUM_COUNT = MAX_CAPACITY - DEFAULT_CAPACITY;
  private static final int AVATAR_LOOK_TAB = 2;
  private static final int AVATAR_PART_COUNT = 15;
  private static final int DEFAULT_AVATAR_BAG_TAB = 4;
  private static final int REGIST_MAP_TAG = OpcodeHash.hash16("RegistSerialInfos");
  private static final Pattern LIMIT_LEVEL_PATTERN =
      Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");
  private static final String TABLE_NAME = "p12_avatar_quickslot";
  private static final String CAPACITY_KEY = "avatar_quickslot_capacity";
  private static final String CREATE_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS p12_avatar_quickslot ("
          + "character_id INTEGER NOT NULL,"
          + "slot_index INTEGER NOT NULL,"
          + "part_slot INTEGER NOT NULL,"
          + "item_serial INTEGER NOT NULL,"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, slot_index, part_slot))";

  private static final Map<Database, Boolean> SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());

  private P12TownAvatarQuickSlotService() {}

  private record PageRequest(int pageIndex, int countPerPage, boolean valid) {}

  private record RegistRequest(int slotIndex, Map<Integer, Long> partSerials) {}

  private record AvatarItemRow(long id, int tab, int slotIndex, boolean equipped) {}

  private record WornLocation(int tab, int slot) {}

  private record ValidEquipEntry(int partSlot, long itemSerial) {}

  private record EquipOutcome(
      List<P12StockSaveBridge.InventorySlotSync> syncedSlots, boolean wearChanged) {}

  /** Public read-only entry for login/character-sync frames to load persisted avatar quickslots. */
  public static Map<Integer, Map<Integer, Long>> loadAvatarQuickSlots(
      Database database, long characterId) {
    if (database == null || characterId <= 0L) {
      return Map.of();
    }
    try (Connection connection = database.open()) {
      return queryQuickSlots(connection, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load avatar quickslots", failure);
    }
  }

  /** Public read-only entry for login/character-sync frames to load expanded quickslot count. */
  public static long loadAvatarQuickSlotPremiumCount(Database database, long characterId) {
    if (database == null || characterId <= 0L) {
      return 0L;
    }
    try (Connection connection = database.open()) {
      return resolveExpandedCapacity(connection, (int) characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load avatar quickslot capacity", failure);
    }
  }

  static void handleAvatarQuickSlotList(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (stateDao == null || stateDao.database() == null) {
      overrides.put("Result", 1);
      return;
    }
    int capacity =
        characterId <= 0
            ? DEFAULT_CAPACITY
            : Math.min(
                MAX_CAPACITY,
                DEFAULT_CAPACITY
                    + Math.max(0, stateDao.loadProgressionLevel(characterId, CAPACITY_KEY, 0)));
    PageRequest req = parseListRequest(packet == null ? null : packet.body());
    if (!req.valid()) {
      overrides.put("Result", 1);
      overrides.put("PageIndex", 0L);
      overrides.put("CountPerPage", (long) DEFAULT_CAPACITY);
      overrides.put("Capacity", (long) capacity);
      return;
    }
    Map<Integer, Map<Integer, Long>> allSlots =
        stateDao.runRead(connection -> queryQuickSlots(connection, characterId));
    List<Map.Entry<byte[], byte[]>> outerEntries =
        encodePageEntries(allSlots, req.pageIndex(), req.countPerPage(), capacity);
    overrides.put("Result", 0);
    overrides.put("PageIndex", (long) req.pageIndex());
    overrides.put("CountPerPage", (long) req.countPerPage());
    overrides.put("Capacity", (long) capacity);
    if (!outerEntries.isEmpty()) {
      overrides.put(
          "AvatarQuickSlots",
          ContainerPayload.mapOf(outerEntries, 0, P12BinaryWireCodec.MAP_TYPE_TAG));
    }
  }

  static void handleRegistAvatarQuickSlot(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    RegistRequest req = parseRegistRequest(packet == null ? null : packet.body());
    if (stateDao == null || stateDao.database() == null || characterId <= 0 || req == null) {
      overrides.put("Result", 1);
      overrides.put("Index", 0L);
      return;
    }
    ensureSchema(stateDao);
    long nowMillis = System.currentTimeMillis();
    try {
      stateDao.runAtomic(
          true,
          connection -> {
            registInTransaction(connection, characterId, req, nowMillis);
            return null;
          });
      overrides.put("Result", 0);
      overrides.put("Index", (long) req.slotIndex());
      overrides.put("RegistSerialInfos", encodeSerialMap(req.partSerials()));
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
      overrides.put("Index", 0L);
    }
  }

  static void handleEquipAvatarQuickSlot(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    Integer slotIndex = parseEquipRequest(packet == null ? null : packet.body());
    if (stateDao == null || stateDao.database() == null || characterId <= 0 || slotIndex == null) {
      overrides.put("Result", 1);
      return;
    }
    ensureSchema(stateDao);
    try {
      EquipOutcome outcome =
          stateDao.runAtomic(
              true, connection -> equipInTransaction(connection, characterId, slotIndex));
      overrides.put("Result", 0);
      if (!outcome.syncedSlots().isEmpty()) {
        overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, outcome.syncedSlots());
      }
      if (outcome.wearChanged()) {
        overrides.put(P12StockSaveBridge.WEAR_SYNC_KEY, Boolean.TRUE);
      }
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
    }
  }

  private static void ensureSchema(P12WaveStateDao stateDao) {
    Database db = stateDao.database();
    if (Boolean.TRUE.equals(SCHEMA_READY.get(db))) {
      return;
    }
    stateDao.runAtomic(
        true,
        connection -> {
          try (Statement st = connection.createStatement()) {
            st.execute(CREATE_TABLE_SQL);
          }
          return null;
        });
    SCHEMA_READY.put(db, Boolean.TRUE);
  }

  private static int resolveEffectiveCapacity(Connection connection, int characterId)
      throws SQLException {
    return DEFAULT_CAPACITY + resolveExpandedCapacity(connection, characterId);
  }

  private static int resolveExpandedCapacity(Connection connection, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_progression_state")) {
      return 0;
    }
    String sql =
        "SELECT level_value FROM p12_progression_state "
            + "WHERE character_id = ? AND state_key = ? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, CAPACITY_KEY);
      try (ResultSet rs = ps.executeQuery()) {
        int expanded = rs.next() ? Math.max(0, rs.getInt(1)) : 0;
        return Math.min(MAX_PREMIUM_COUNT, expanded);
      }
    }
  }

  private static PageRequest parseListRequest(byte[] body) {
    if (body == null || body.length == 0) {
      return new PageRequest(0, DEFAULT_CAPACITY, true);
    }
    if (body.length != 8) {
      return new PageRequest(0, DEFAULT_CAPACITY, false);
    }
    PacketReader reader = new PacketReader(body);
    long pageIndex = reader.u32();
    long countPerPage = reader.u32();
    if (pageIndex > MAX_CAPACITY || countPerPage < 1L || countPerPage > MAX_CAPACITY) {
      return new PageRequest(0, DEFAULT_CAPACITY, false);
    }
    return new PageRequest((int) pageIndex, (int) countPerPage, true);
  }

  private static RegistRequest parseRegistRequest(byte[] body) {
    if (body == null || body.length < 12) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    long rawSlot = reader.u32();
    int tag16 = reader.u16();
    int type16 = reader.u16();
    long count = reader.u32();
    if (rawSlot > Integer.MAX_VALUE
        || tag16 != REGIST_MAP_TAG
        || type16 != P12BinaryWireCodec.MAP_TYPE_TAG
        || count < 1L
        || count > AVATAR_PART_COUNT
        || reader.remaining() != count * 12L) {
      return null;
    }
    TreeMap<Integer, Long> partSerials = new TreeMap<>();
    Set<Long> seenSerials = new HashSet<>();
    for (int i = 0; i < (int) count; i++) {
      int partSlot = (int) reader.u32();
      long itemSerial = reader.u64();
      if (partSlot < 0
          || partSlot >= AVATAR_PART_COUNT
          || itemSerial == 0L
          || partSerials.containsKey(partSlot)
          || !seenSerials.add(itemSerial)) {
        return null;
      }
      partSerials.put(partSlot, itemSerial);
    }
    return new RegistRequest((int) rawSlot, partSerials);
  }

  private static Integer parseEquipRequest(byte[] body) {
    if (body == null || body.length != 4) {
      return null;
    }
    long rawSlot = new PacketReader(body).u32();
    return rawSlot > Integer.MAX_VALUE ? null : (int) rawSlot;
  }

  private static Map<Integer, Map<Integer, Long>> queryQuickSlots(
      Connection connection, long characterId) throws SQLException {
    if (!TradeModels.tableExists(connection, TABLE_NAME)) {
      return Map.of();
    }
    String sql =
        "SELECT slot_index, part_slot, item_serial FROM p12_avatar_quickslot "
            + "WHERE character_id = ? ORDER BY slot_index ASC, part_slot ASC";
    TreeMap<Integer, TreeMap<Integer, Long>> grouped = new TreeMap<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          grouped
              .computeIfAbsent(rs.getInt(1), ignored -> new TreeMap<>())
              .put(rs.getInt(2), rs.getLong(3));
        }
      }
    }
    if (grouped.isEmpty()) {
      return Map.of();
    }
    TreeMap<Integer, Map<Integer, Long>> immutable = new TreeMap<>();
    for (Map.Entry<Integer, TreeMap<Integer, Long>> entry : grouped.entrySet()) {
      immutable.put(entry.getKey(), Collections.unmodifiableMap(entry.getValue()));
    }
    return Collections.unmodifiableMap(immutable);
  }

  private static List<Map.Entry<byte[], byte[]>> encodePageEntries(
      Map<Integer, Map<Integer, Long>> allSlots, int pageIndex, int countPerPage, int capacity) {
    long startSlot = (long) pageIndex * countPerPage;
    long endSlot = Math.min(capacity, startSlot + countPerPage);
    List<Map.Entry<byte[], byte[]>> outerEntries = new ArrayList<>();
    for (Map.Entry<Integer, Map<Integer, Long>> slotEntry : allSlots.entrySet()) {
      int slotIdx = slotEntry.getKey();
      if (slotIdx < startSlot || slotIdx >= endSlot || slotEntry.getValue().isEmpty()) {
        continue;
      }
      byte[] key = new PacketWriter().u32(slotIdx).toByteArray();
      PacketWriter inner = new PacketWriter().u32(slotEntry.getValue().size());
      for (Map.Entry<Integer, Long> partEntry : slotEntry.getValue().entrySet()) {
        inner.u32(partEntry.getKey()).u64(partEntry.getValue());
      }
      outerEntries.add(Map.entry(key, inner.toByteArray()));
    }
    return outerEntries;
  }

  private static ContainerPayload encodeSerialMap(Map<Integer, Long> partSerials) {
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(partSerials.size());
    for (Map.Entry<Integer, Long> entry : partSerials.entrySet()) {
      entries.add(
          Map.entry(
              new PacketWriter().u32(entry.getKey()).toByteArray(),
              new PacketWriter().u64(entry.getValue()).toByteArray()));
    }
    return ContainerPayload.mapOf(entries);
  }

  private static void registInTransaction(
      Connection connection, int characterId, RegistRequest req, long nowMillis) throws SQLException {
    int capacity = resolveEffectiveCapacity(connection, characterId);
    if (req.slotIndex() < 0 || req.slotIndex() >= capacity) {
      throw new BusinessRejectionException("Quickslot index out of bounds: " + req.slotIndex());
    }
    if (!hasWearQualificationSchema(connection)) {
      throw new BusinessRejectionException("Missing inventory, character, class, or ItemInfo schema");
    }
    boolean hasSerialHi =
        TradeModels.columnExists(connection, "character_inventory", "item_serial_hi");
    for (Map.Entry<Integer, Long> entry : req.partSerials().entrySet()) {
      if (findValidAvatarItem(connection, characterId, entry.getKey(), entry.getValue(), hasSerialHi)
          == null) {
        throw new BusinessRejectionException("Invalid avatar item serial=" + entry.getValue());
      }
    }
    try (PreparedStatement del =
        connection.prepareStatement(
            "DELETE FROM p12_avatar_quickslot WHERE character_id = ? AND slot_index = ?")) {
      del.setInt(1, characterId);
      del.setInt(2, req.slotIndex());
      del.executeUpdate();
    }
    String insSql =
        "INSERT INTO p12_avatar_quickslot(character_id,slot_index,part_slot,item_serial,updated_at)"
            + " VALUES(?,?,?,?,?)";
    try (PreparedStatement ins = connection.prepareStatement(insSql)) {
      for (Map.Entry<Integer, Long> entry : req.partSerials().entrySet()) {
        ins.setInt(1, characterId);
        ins.setInt(2, req.slotIndex());
        ins.setInt(3, entry.getKey());
        ins.setLong(4, entry.getValue());
        ins.setLong(5, nowMillis);
        ins.addBatch();
      }
      ins.executeBatch();
    }
  }

  private static EquipOutcome equipInTransaction(
      Connection connection, int characterId, int slotIndex) throws SQLException {
    if (slotIndex < 0 || slotIndex >= resolveEffectiveCapacity(connection, characterId)) {
      throw new BusinessRejectionException("Quickslot index out of bounds: " + slotIndex);
    }
    if (!hasWearQualificationSchema(connection) || !TradeModels.tableExists(connection, "p3_worn")) {
      throw new BusinessRejectionException("Missing wardrobe or inventory schema");
    }
    Map<Integer, Long> saved = queryQuickSlots(connection, characterId).getOrDefault(slotIndex, Map.of());
    if (saved.isEmpty()) {
      throw new BusinessRejectionException("Avatar quickslot is empty: " + slotIndex);
    }
    boolean hasSerialHi =
        TradeModels.columnExists(connection, "character_inventory", "item_serial_hi");
    List<ValidEquipEntry> validEntries = new ArrayList<>();
    List<Integer> staleParts = new ArrayList<>();
    for (Map.Entry<Integer, Long> entry : saved.entrySet()) {
      AvatarItemRow item =
          findValidAvatarItem(connection, characterId, entry.getKey(), entry.getValue(), hasSerialHi);
      if (item == null) {
        staleParts.add(entry.getKey());
      } else {
        validEntries.add(new ValidEquipEntry(entry.getKey(), entry.getValue()));
      }
    }
    if (validEntries.isEmpty()) {
      throw new BusinessRejectionException("All items in avatar quickslot are unavailable");
    }
    verifyTargetPartsUnlocked(connection, characterId, validEntries);
    deleteStaleParts(connection, characterId, slotIndex, staleParts);
    return applyAvatarSwaps(connection, characterId, validEntries, hasSerialHi);
  }

  private static boolean hasWearQualificationSchema(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "character_inventory")
        && TradeModels.tableExists(connection, "ItemInfo")
        && TradeModels.tableExists(connection, "game_character")
        && TradeModels.tableExists(connection, "ClassInfo")
        && TradeModels.columnExists(connection, "game_character", "level")
        && TradeModels.columnExists(connection, "game_character", "class_id")
        && TradeModels.columnExists(connection, "ClassInfo", "ClassType")
        && TradeModels.columnExists(connection, "ClassInfo", "EquipCategories")
        && TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_EquipCategory")
        && TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_LimitLevel")
        && TradeModels.columnExists(connection, "ItemInfo", "StatusCondition_key");
  }

  private static boolean isWearQualified(
      String equipCategory,
      String limitLevel,
      String statusConditionKey,
      int charLevel,
      String equipCategories) {
    if (equipCategory == null || equipCategory.isBlank()) {
      return false;
    }
    if (!Arrays.asList(Objects.toString(equipCategories, "").split("\\|"))
        .contains(equipCategory)) {
      return false;
    }
    Matcher levelMatcher = LIMIT_LEVEL_PATTERN.matcher(Objects.toString(limitLevel, ""));
    if (!levelMatcher.matches()) {
      return false;
    }
    int minLevel = Integer.parseInt(levelMatcher.group(1));
    int maxLevel = Integer.parseInt(levelMatcher.group(2));
    if (charLevel < minLevel || charLevel > maxLevel) {
      return false;
    }
    return Objects.toString(statusConditionKey, "").isBlank();
  }

  private static AvatarItemRow findValidAvatarItem(
      Connection connection, int characterId, int partSlot, long itemSerial, boolean hasSerialHi)
      throws SQLException {
    String expectedPart = Phase3Gear.part(AVATAR_LOOK_TAB, partSlot);
    String serialExpr =
        hasSerialHi
            ? "((COALESCE(v.item_serial_hi, 0) << 32) | (v.item_serial & 4294967295))"
            : "v.item_serial";
    String sql =
        "SELECT v.id, v.tab, v.slot_index, v.equipped, "
            + "i.EquipInfo_EquipCategory, i.EquipInfo_LimitLevel, i.StatusCondition_key, "
            + "ch.level, cl.EquipCategories "
            + "FROM character_inventory v "
            + "JOIN ItemInfo i ON (v.item_row_id > 0 AND i.row_id = v.item_row_id AND i.Id = v.item_id) "
            + "OR (v.item_row_id <= 0 AND i.Id = v.item_id) "
            + "JOIN game_character ch ON ch.id = v.character_id "
            + "JOIN ClassInfo cl ON CAST(cl.ClassType AS INTEGER) = ch.class_id "
            + "WHERE v.character_id = ? AND " + serialExpr + " = ? "
            + "AND v.stack_count = 1 AND i.InventoryTab = 'AVATAR_TAB' "
            + "AND i.EquipInfo_EquipPart = ? "
            + "AND (COALESCE(v.expire_time, '') = '' OR julianday(v.expire_time) > julianday('now')) "
            + "ORDER BY cl.rowid LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, itemSerial);
      ps.setString(3, expectedPart);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        if (!isWearQualified(
            rs.getString(5), rs.getString(6), rs.getString(7), rs.getInt(8), rs.getString(9))) {
          return null;
        }
        return new AvatarItemRow(rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getInt(4) != 0);
      }
    }
  }

  private static void verifyTargetPartsUnlocked(
      Connection connection, int characterId, List<ValidEquipEntry> entries) throws SQLException {
    if (!TradeModels.tableExists(connection, "equipment_slot_map")) {
      return;
    }
    boolean hasUnlock = TradeModels.tableExists(connection, "character_quest_equip_unlock");
    String mapSql =
        "SELECT enabled, required_unlock FROM equipment_slot_map WHERE tab_index=? AND slot_index=? LIMIT 1";
    String unlockSql =
        "SELECT 1 FROM character_quest_equip_unlock WHERE character_id=? AND equip_part=? LIMIT 1";
    for (ValidEquipEntry entry : entries) {
      String required = queryRequiredUnlock(connection, mapSql, entry.partSlot());
      if (required == null) {
        continue;
      }
      if (!hasUnlock || !existsRow(connection, unlockSql, characterId, required)) {
        throw new BusinessRejectionException("Avatar slot locked: " + required);
      }
    }
  }

  private static String queryRequiredUnlock(Connection connection, String sql, int partSlot)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, AVATAR_LOOK_TAB);
      ps.setInt(2, partSlot);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        if (rs.getInt(1) != 1) {
          throw new BusinessRejectionException("Avatar slot disabled: " + partSlot);
        }
        String req = rs.getString(2);
        return (req == null || req.isBlank()) ? null : req.trim();
      }
    }
  }

  private static void deleteStaleParts(
      Connection connection, int characterId, int slotIndex, List<Integer> staleParts)
      throws SQLException {
    if (staleParts.isEmpty()) {
      return;
    }
    String sql =
        "DELETE FROM p12_avatar_quickslot WHERE character_id=? AND slot_index=? AND part_slot=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int partSlot : staleParts) {
        ps.setInt(1, characterId);
        ps.setInt(2, slotIndex);
        ps.setInt(3, partSlot);
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  private static EquipOutcome applyAvatarSwaps(
      Connection connection, int characterId, List<ValidEquipEntry> entries, boolean hasSerialHi)
      throws SQLException {
    List<P12StockSaveBridge.InventorySlotSync> synced = new ArrayList<>();
    boolean wearChanged = false;
    for (ValidEquipEntry entry : entries) {
      AvatarItemRow current =
          findValidAvatarItem(
              connection, characterId, entry.partSlot(), entry.itemSerial(), hasSerialHi);
      if (current == null) {
        throw new BusinessRejectionException("Avatar item changed during equip");
      }
      if (swapSingleAvatar(connection, characterId, entry.partSlot(), current, synced)) {
        wearChanged = true;
      }
    }
    return new EquipOutcome(synced, wearChanged);
  }

  private static boolean swapSingleAvatar(
      Connection connection,
      int characterId,
      int partSlot,
      AvatarItemRow incoming,
      List<P12StockSaveBridge.InventorySlotSync> synced)
      throws SQLException {
    WornLocation incomingWorn = findWornByInstance(connection, characterId, incoming.id());
    if (incomingWorn != null
        && incomingWorn.tab() == AVATAR_LOOK_TAB
        && incomingWorn.slot() == partSlot) {
      return false;
    }
    if (incoming.equipped() && incomingWorn == null) {
      throw new BusinessRejectionException("Item marked equipped outside p3_worn");
    }
    Long displaced = findWornInstanceAt(connection, characterId, AVATAR_LOOK_TAB, partSlot);
    if (incomingWorn != null) {
      execOne(
          connection,
          "DELETE FROM p3_worn WHERE character_id=? AND tab=? AND slot=? AND instance=?",
          "Worn avatar changed",
          characterId, incomingWorn.tab(), incomingWorn.slot(), incoming.id());
    } else {
      execOne(
          connection,
          "UPDATE character_inventory SET equipped=1,slot_key=0,slot_index=-1 "
              + "WHERE id=? AND character_id=? AND equipped=0 AND tab=? AND slot_index=?",
          "Inventory item moved",
          incoming.id(), characterId, incoming.tab(), incoming.slotIndex());
      synced.add(new P12StockSaveBridge.InventorySlotSync(incoming.tab(), incoming.slotIndex(), 0));
    }
    if (displaced != null) {
      returnDisplacedWorn(connection, characterId, partSlot, displaced, incoming, incomingWorn, synced);
    }
    execOne(
        connection,
        "INSERT INTO p3_worn(character_id,tab,slot,instance) VALUES(?,?,?,?)",
        "Failed to save worn avatar",
        characterId, AVATAR_LOOK_TAB, partSlot, incoming.id());
    return true;
  }

  private static void returnDisplacedWorn(
      Connection connection,
      int characterId,
      int partSlot,
      long displacedId,
      AvatarItemRow incoming,
      WornLocation incomingWorn,
      List<P12StockSaveBridge.InventorySlotSync> synced)
      throws SQLException {
    execOne(
        connection,
        "DELETE FROM p3_worn WHERE character_id=? AND tab=? AND slot=? AND instance=?",
        "Worn avatar changed",
        characterId, AVATAR_LOOK_TAB, partSlot, displacedId);
    int returnTab = incomingWorn == null ? incoming.tab() : resolveAvatarBagTab(connection);
    int returnSlot =
        incomingWorn == null
            ? incoming.slotIndex()
            : findFreeBagSlot(connection, characterId, returnTab);
    execOne(
        connection,
        "UPDATE character_inventory SET equipped=0,slot_index=?,slot_key=?,tab=? "
            + "WHERE id=? AND character_id=? AND equipped=1",
        "Failed to return worn avatar",
        returnSlot, SlotKey.of(returnSlot), returnTab, displacedId, characterId);
    if (incomingWorn != null) {
      synced.add(new P12StockSaveBridge.InventorySlotSync(returnTab, returnSlot, 0));
    }
  }

  private static WornLocation findWornByInstance(
      Connection connection, int characterId, long instanceId) throws SQLException {
    String sql = "SELECT tab, slot FROM p3_worn WHERE character_id=? AND instance=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new WornLocation(rs.getInt(1), rs.getInt(2)) : null;
      }
    }
  }

  private static Long findWornInstanceAt(
      Connection connection, int characterId, int tab, int slot) throws SQLException {
    String sql = "SELECT instance FROM p3_worn WHERE character_id=? AND tab=? AND slot=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : null;
      }
    }
  }

  private static int resolveAvatarBagTab(Connection connection) throws SQLException {
    if (!TradeModels.tableExists(connection, "inventory_tab_map")) {
      return DEFAULT_AVATAR_BAG_TAB;
    }
    try (Statement st = connection.createStatement();
        ResultSet rs =
            st.executeQuery("SELECT tab_value FROM inventory_tab_map WHERE code='AVATAR_TAB' LIMIT 1")) {
      return rs.next() ? rs.getInt(1) : DEFAULT_AVATAR_BAG_TAB;
    }
  }

  private static int findFreeBagSlot(Connection connection, int characterId, int bagTab)
      throws SQLException {
    int cap = FeatureConfig.INVENTORY_CAP;
    try {
      cap = InventoryCapacityDao.capacity(connection, characterId, bagTab);
    } catch (Exception unavailable) {
      cap = FeatureConfig.INVENTORY_CAP;
    }
    Set<Integer> occupied = new HashSet<>();
    String sql =
        "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=? AND equipped=0";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, bagTab);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          occupied.add(rs.getInt(1));
        }
      }
    }
    for (int slot = 0; slot < cap; slot++) {
      if (!occupied.contains(slot)) {
        return slot;
      }
    }
    throw new BusinessRejectionException("Avatar bag has no free slot");
  }

  private static boolean existsRow(
      Connection connection, String sql, int characterId, String key) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void execOne(Connection connection, String sql, String err, Object... args)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException(err);
      }
    }
  }
}
