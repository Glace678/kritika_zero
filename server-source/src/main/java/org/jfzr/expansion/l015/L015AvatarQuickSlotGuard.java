/* 【模块职责】为时装快捷栏登记（0x2483）与一键换装（0x951F）提供城镇存活门禁、职业等级条件校验与换装冷却拦截。
 * 【上游入口与下游输出】在 P12InventoryTransformService 派发至 P12TownAvatarQuickSlotService 前拦截非法请求，并在成功换装后标记 WearSync 刷新。
 * 【线程模型与不变量】只读校验与线程安全冷却存储配合使用；拒绝时固定写入原版 Result=1（0x2483 另写 Index=0L）且不产生写库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】校验规则须与 Phase3Gear.verifyWearCandidate 保持一致，改后运行 L015AvatarQuickSlotGuardTest。
 */

package org.jfzr.expansion.l015;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pre-dispatch guard for Avatar QuickSlot registration ({@code 0x2483}) and equip ({@code 0x951F}).
 */
public final class L015AvatarQuickSlotGuard {
  public static final String WEAR_SYNC_REQUIRED_KEY = "l015.avatarQuickSlotWearSync";
  public static final int AVATAR_PART_COUNT = 15;

  private static final Logger log = LoggerFactory.getLogger(L015AvatarQuickSlotGuard.class);
  private static final String AVATAR_INVENTORY_TAB = "AVATAR_TAB";
  private static final int REGIST_MAP_TAG = OpcodeHash.hash16("RegistSerialInfos");
  private static final Pattern LIMIT_LEVEL_PATTERN =
      Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");
  private static final List<String> AVATAR_PARTS =
      List.of(
          "FACE",
          "HEAD",
          "UPPERACC",
          "HAND",
          "UPPER",
          "BACK",
          "FOOT",
          "LOWER",
          "LOWERACC",
          "EVENT",
          "EVENT",
          "EVENT",
          "EVENT",
          "EVENT_WEAPON",
          "FOOTPRINT");

  private static final L015AvatarQuickSlotCooldownStore DEFAULT_COOLDOWN_STORE =
      new L015AvatarQuickSlotCooldownStore();

  private L015AvatarQuickSlotGuard() {}

  public static L015AvatarQuickSlotCooldownStore defaultCooldownStore() {
    return DEFAULT_COOLDOWN_STORE;
  }

  /** Clears default cooldown state when a character logs out or disconnects. */
  public static void onCharacterOffline(int characterId) {
    DEFAULT_COOLDOWN_STORE.clear(characterId);
  }

  /**
   * Verifies that {@code session} is online, bound to {@code characterId}, currently in a town
   * scene, and alive.
   */
  public static boolean isOnlineTownAlive(Session session, int characterId) {
    if (session == null || session.isRevoked()) {
      return false;
    }
    if (session.channel() != null && !session.channel().isActive()) {
      return false;
    }
    if (characterId <= 0 || session.characterId() != characterId) {
      return false;
    }
    return session.villageEntry() && session.combatPlayerHp() > 0.0;
  }

  /**
   * Pre-intercepts {@code 0x2483} avatar quickslot registration. Rejects with {@code Result=1} and
   * {@code Index=0L} on town/alive gate failure or any invalid avatar item.
   */
  public static boolean guardRegist(
      Database db,
      int characterId,
      Session session,
      Map<Integer, Long> partSerials,
      Map<String, Object> overrides) {
    if (overrides == null) {
      return false;
    }
    if (db == null
        || !isOnlineTownAlive(session, characterId)
        || !isValidRegistMap(partSerials)) {
      return rejectRegist(overrides);
    }
    try (Connection connection = db.open()) {
      if (!hasWearValidationTables(connection)) {
        return rejectRegist(overrides);
      }
      boolean hasSerialHi =
          TradeModels.columnExists(connection, "character_inventory", "item_serial_hi");
      boolean hasExpireTime =
          TradeModels.columnExists(connection, "character_inventory", "expire_time");
      for (Map.Entry<Integer, Long> entry : partSerials.entrySet()) {
        if (!verifyWearableAvatar(
            connection,
            characterId,
            entry.getKey(),
            entry.getValue(),
            hasSerialHi,
            hasExpireTime)) {
          return rejectRegist(overrides);
        }
      }
      return true;
    } catch (SQLException failure) {
      log.warn("[l015] guardRegist DB error for characterId={}: {}", characterId, failure.getMessage());
      return rejectRegist(overrides);
    }
  }

  /** Packet-level helper for concise router wiring on {@code 0x2483}. */
  public static boolean guardRegistPacket(
      Database db, int characterId, Session session, Packet packet, Map<String, Object> overrides) {
    Map<Integer, Long> partSerials = parseRegistPartSerials(packet == null ? null : packet.body());
    return guardRegist(db, characterId, session, partSerials, overrides);
  }

  /**
   * Pre-intercepts {@code 0x951F} avatar quickslot equip using the shared cooldown store.
   */
  public static boolean guardEquip(
      Database db, int characterId, Session session, int slotIndex, Map<String, Object> overrides) {
    return guardEquip(db, characterId, session, slotIndex, overrides, DEFAULT_COOLDOWN_STORE);
  }

  /**
   * Pre-intercepts {@code 0x951F} avatar quickslot equip using an explicit cooldown store.
   * Validates town-alive gate, every registered item's wear eligibility, and cooldown status.
   */
  public static boolean guardEquip(
      Database db,
      int characterId,
      Session session,
      int slotIndex,
      Map<String, Object> overrides,
      L015AvatarQuickSlotCooldownStore cooldownStore) {
    if (overrides == null) {
      return false;
    }
    if (db == null
        || cooldownStore == null
        || slotIndex < 0
        || !isOnlineTownAlive(session, characterId)) {
      return rejectEquip(overrides);
    }
    if (!verifyRegisteredSlotWearable(db, characterId, slotIndex)) {
      return rejectEquip(overrides);
    }
    if (cooldownStore.tryReserve(characterId) > 0L) {
      return rejectEquip(overrides);
    }
    return true;
  }

  /** Packet-level helper for concise router wiring on {@code 0x951F}. */
  public static boolean guardEquipPacket(
      Database db, int characterId, Session session, Packet packet, Map<String, Object> overrides) {
    Integer slotIndex = parseEquipSlotIndex(packet == null ? null : packet.body());
    if (slotIndex == null) {
      return rejectEquip(overrides);
    }
    return guardEquip(db, characterId, session, slotIndex, overrides, DEFAULT_COOLDOWN_STORE);
  }

  /**
   * Post-equip hook invoked after downstream {@code 0x951F} handling finishes. Records cooldown and
   * marks {@link #WEAR_SYNC_REQUIRED_KEY} only when {@code Result == 0}.
   */
  public static void onEquipCompleted(int characterId, Map<String, Object> overrides) {
    onEquipCompleted(characterId, overrides, DEFAULT_COOLDOWN_STORE);
  }

  /** Post-equip hook using an explicit cooldown store for deterministic tests. */
  public static void onEquipCompleted(
      int characterId,
      Map<String, Object> overrides,
      L015AvatarQuickSlotCooldownStore cooldownStore) {
    if (cooldownStore == null || characterId <= 0) {
      return;
    }
    if (overrides == null) {
      cooldownStore.releaseReservation(characterId);
      return;
    }
    Object result = overrides.get("Result");
    if (result instanceof Number code && code.intValue() == 0) {
      cooldownStore.commitSuccess(characterId);
      overrides.put(WEAR_SYNC_REQUIRED_KEY, Boolean.TRUE);
      return;
    }
    cooldownStore.releaseReservation(characterId);
  }

  private static boolean verifyRegisteredSlotWearable(Database db, int characterId, int slotIndex) {
    try (Connection connection = db.open()) {
      if (!hasWearValidationTables(connection)
          || !TradeModels.tableExists(connection, "p12_avatar_quickslot")) {
        return false;
      }
      Map<Integer, Long> saved = querySlotEntries(connection, characterId, slotIndex);
      if (saved.isEmpty()) {
        return false;
      }
      boolean hasSerialHi =
          TradeModels.columnExists(connection, "character_inventory", "item_serial_hi");
      boolean hasExpireTime =
          TradeModels.columnExists(connection, "character_inventory", "expire_time");
      for (Map.Entry<Integer, Long> entry : saved.entrySet()) {
        if (!verifyWearableAvatar(
            connection,
            characterId,
            entry.getKey(),
            entry.getValue(),
            hasSerialHi,
            hasExpireTime)) {
          return false;
        }
      }
      return true;
    } catch (SQLException failure) {
      log.warn("[l015] guardEquip DB error for characterId={}: {}", characterId, failure.getMessage());
      return false;
    }
  }

  private static Map<Integer, Long> querySlotEntries(
      Connection connection, int characterId, int slotIndex) throws SQLException {
    String sql =
        "SELECT part_slot, item_serial FROM p12_avatar_quickslot "
            + "WHERE character_id = ? AND slot_index = ? ORDER BY part_slot ASC";
    Map<Integer, Long> entries = new TreeMap<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, slotIndex);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          entries.put(rs.getInt(1), rs.getLong(2));
        }
      }
    }
    return entries;
  }

  private static boolean verifyWearableAvatar(
      Connection connection,
      int characterId,
      int partSlot,
      long itemSerial,
      boolean hasSerialHi,
      boolean hasExpireTime)
      throws SQLException {
    String expectedPart = avatarPart(partSlot);
    if (expectedPart == null || itemSerial == 0L) {
      return false;
    }
    String serialExpr =
        hasSerialHi
            ? "((COALESCE(v.item_serial_hi, 0) << 32) | (v.item_serial & 4294967295))"
            : "v.item_serial";
    String expireClause =
        hasExpireTime
            ? " AND (trim(coalesce(v.expire_time, ''), ' ' || char(9) || char(10) || char(13)) = ''"
                + " OR julianday(trim(v.expire_time, ' ' || char(9) || char(10) || char(13)))"
                + " > julianday('now'))"
            : "";
    String sql =
        "SELECT i.InventoryTab, i.EquipInfo_EquipPart, i.EquipInfo_EquipCategory,"
            + " i.EquipInfo_LimitLevel, i.StatusCondition_key, ch.level, cl.EquipCategories"
            + " FROM character_inventory v"
            + " JOIN ItemInfo i ON (v.item_row_id > 0 AND i.row_id = v.item_row_id AND i.Id = v.item_id)"
            + " OR (v.item_row_id <= 0 AND i.Id = v.item_id)"
            + " JOIN game_character ch ON ch.id = v.character_id"
            + " JOIN ClassInfo cl ON CAST(cl.ClassType AS INTEGER) = ch.class_id"
            + " WHERE v.character_id = ? AND " + serialExpr + " = ?"
            + " AND v.stack_count = 1"
            + expireClause
            + " ORDER BY cl.row_id LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, itemSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && matchesWearContract(rs, expectedPart);
      }
    }
  }

  private static boolean matchesWearContract(ResultSet rs, String expectedPart) throws SQLException {
    String inventoryTab = rs.getString(1);
    String equipPart = rs.getString(2);
    String equipCategory = rs.getString(3);
    String limitLevel = rs.getString(4);
    String statusCondition = rs.getString(5);
    int charLevel = rs.getInt(6);
    String classCategories = rs.getString(7);

    if (!AVATAR_INVENTORY_TAB.equals(inventoryTab) || !expectedPart.equals(equipPart)) {
      return false;
    }
    if (equipCategory == null || equipCategory.isBlank()) {
      return false;
    }
    if (!Arrays.asList(Objects.toString(classCategories, "").split("\\|")).contains(equipCategory)) {
      return false;
    }
    if (!isLevelAllowed(charLevel, limitLevel)) {
      return false;
    }
    return Objects.toString(statusCondition, "").isBlank();
  }

  private static boolean isLevelAllowed(int charLevel, String limitLevel) {
    Matcher matcher = LIMIT_LEVEL_PATTERN.matcher(Objects.toString(limitLevel, ""));
    if (!matcher.matches()) {
      return false;
    }
    int minLevel = Integer.parseInt(matcher.group(1));
    int maxLevel = Integer.parseInt(matcher.group(2));
    return charLevel >= minLevel && charLevel <= maxLevel;
  }

  private static boolean isValidRegistMap(Map<Integer, Long> partSerials) {
    if (partSerials == null || partSerials.isEmpty() || partSerials.size() > AVATAR_PART_COUNT) {
      return false;
    }
    Set<Long> seenSerials = new HashSet<>();
    for (Map.Entry<Integer, Long> entry : partSerials.entrySet()) {
      Integer partSlot = entry.getKey();
      Long itemSerial = entry.getValue();
      if (partSlot == null || itemSerial == null || avatarPart(partSlot) == null || itemSerial == 0L) {
        return false;
      }
      if (!seenSerials.add(itemSerial)) {
        return false;
      }
    }
    return true;
  }

  private static boolean hasWearValidationTables(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "character_inventory")
        && TradeModels.tableExists(connection, "ItemInfo")
        && TradeModels.tableExists(connection, "game_character")
        && TradeModels.tableExists(connection, "ClassInfo");
  }

  private static String avatarPart(int partSlot) {
    if (partSlot < 0 || partSlot >= AVATAR_PARTS.size()) {
      return null;
    }
    return AVATAR_PARTS.get(partSlot);
  }

  private static Map<Integer, Long> parseRegistPartSerials(byte[] body) {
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
    Map<Integer, Long> partSerials = new TreeMap<>();
    for (int i = 0; i < (int) count; i++) {
      int partSlot = (int) reader.u32();
      long itemSerial = reader.u64();
      if (partSerials.put(partSlot, itemSerial) != null) {
        return null;
      }
    }
    return partSerials;
  }

  private static Integer parseEquipSlotIndex(byte[] body) {
    if (body == null || body.length != 4) {
      return null;
    }
    long rawSlot = new PacketReader(body).u32();
    return rawSlot > Integer.MAX_VALUE ? null : (int) rawSlot;
  }

  private static boolean rejectRegist(Map<String, Object> overrides) {
    if (overrides != null) {
      overrides.put("Result", 1);
      overrides.put("Index", 0L);
    }
    return false;
  }

  private static boolean rejectEquip(Map<String, Object> overrides) {
    if (overrides != null) {
      overrides.put("Result", 1);
    }
    return false;
  }
}
