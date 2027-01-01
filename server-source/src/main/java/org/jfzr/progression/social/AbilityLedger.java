/* 【模块职责】管理角色隔离养成点扣点升级、已解锁能力核验及分槽位装配持久化。
 * 【上游入口与下游输出】0x3BAC → 0xD03C 与 0xB95D → 0xACDA；读写 p12_progression_state 账本与槽位键。
 * 【线程模型与不变量】WAL 单写事务原子校验归属与解锁状态并全量替换槽位；不改角色原存档与 XML 数值。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持升级与装配同事务语义，运行 AbilityEquipLedgerRegression 与 ZenithSocialRegression。
 */

package org.jfzr.progression.social;

import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.SocialBody;

public final class AbilityLedger {
  public static final int MAX_EQUIP_SLOTS = 8;
  public static final int DEFAULT_MAX_ABILITY_LEVEL = 100;
  public static final String POINTS_POOL_KEY = "ability_points";
  public static final String POINTS_POOL_VALUE = "POOL";
  public static final int EQUIP_ABILITY_INFO_TYPE_TAG =
      OpcodeHash.hash16("Apple::Protocol::FromServer::ActorSystem::EquipAbilities::EquipAbilityInfo");
  private static final String EFFECT_POINTS_PREFIX = "ability_points:";
  private static final String EFFECT_POINTS_LIKE = "ability\\_points:%";
  private static final String CLAIM_KEY_PREFIX = "ability_point_claim:";
  private static final String EQUIP_SLOT_PREFIX = "ability_equip_slot:";
  private static final String EQUIP_SLOT_LIKE = "ability\\_equip\\_slot:%";
  private static final int MAX_EFFECT_ID_LENGTH = 64;
  private static final int MAX_CLAIM_KEY_LENGTH = 128;
  private static final Pattern EFFECT_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_.-]{1,64}$");

  public record EquippedAbility(int slotIndex, String effectId, int level) {}

  private AbilityLedger() {}

  public static void upgrade(
      P12WaveStateDao dao, int characterId, Session session, Packet packet, Map<String, Object> reply) {
    SocialBody body = new SocialBody(packet);
    String effectId = body.id();
    body.done();
    requireValidEffectId(effectId);
    requireSessionIdentity(session, characterId);
    Map<String, Object> receipt = dao.runAtomic(true, connection -> {
      verifyCharacterOwner(connection, session, characterId);
      int maxLevel = resolveMaxAbilityLevel(connection, effectId);
      int remaining = spend(connection, characterId, effectId);
      int level = advance(connection, characterId, "ability:" + effectId, effectId, maxLevel);
      advance(connection, characterId, "ability_level", effectId, Integer.MAX_VALUE);
      syncEquippedSlotLevel(connection, characterId, effectId, level, System.currentTimeMillis());
      return Map.of("EffectId", effectId, "Level", level, "AbilityPoint", remaining);
    });
    reply.putAll(receipt);
  }

  public static int grantAbilityPoints(
      Connection conn, int characterId, int delta, int maxPointsCap, String claimKey)
      throws SQLException {
    require(conn != null, "missing connection");
    require(characterId > 0, "invalid character");
    require(delta > 0, "invalid ability point delta");
    require(maxPointsCap > 0, "invalid ability points cap");
    require(claimKey != null && !claimKey.isBlank(), "blank claim key");
    String normalizedKey = claimKey.trim();
    require(normalizedKey.length() <= MAX_CLAIM_KEY_LENGTH, "claim key too long");
    verifyActiveCharacter(conn, characterId);

    int currentPool = readPoolPoints(conn, characterId);
    long totalEarned = saturatingAdd(
        readTotalSpendablePoints(conn, characterId), readTotalAbilityLevels(conn, characterId));
    long nowMillis = System.currentTimeMillis();
    if (!recordPointClaim(conn, characterId, normalizedKey, delta, nowMillis)) {
      return currentPool;
    }
    long headroom = Math.max(0L, (long) maxPointsCap - totalEarned);
    int granted = (int) Math.min(delta, headroom);
    if (granted <= 0) {
      return currentPool;
    }
    return creditPoolPoints(conn, characterId, granted, nowMillis);
  }

  public static void equip(
      P12WaveStateDao dao, int characterId, Session session, Packet packet, Map<String, Object> reply) {
    TreeMap<Integer, String> requested = parseEquipRequest(packet);
    requireSessionIdentity(session, characterId);
    List<EquippedAbility> equipped = dao.runAtomic(true, connection ->
        replaceEquippedSlots(connection, session, characterId, requested));
    reply.put("Result", 0);
    reply.put("EquipAbilityInfos", encodeEquipInfos(equipped));
  }

  public static List<EquippedAbility> loadEquipped(P12WaveStateDao dao, int characterId) {
    if (characterId <= 0) {
      return List.of();
    }
    return dao.runAtomic(false, connection -> readEquippedSlots(connection, characterId));
  }

  public static List<EquippedAbility> loadEquipped(Connection connection, int characterId)
      throws SQLException {
    if (!hasProgressionState(connection, characterId)) {
      return List.of();
    }
    return readEquippedSlots(connection, characterId);
  }

  public static int loadPoolPoints(Connection connection, int characterId) throws SQLException {
    if (!hasProgressionState(connection, characterId)) {
      return 0;
    }
    return readPoolPoints(connection, characterId);
  }

  private static boolean hasProgressionState(Connection connection, int characterId)
      throws SQLException {
    return connection != null
        && characterId > 0
        && TradeModels.tableExists(connection, "p12_progression_state");
  }

  /**
   * Projects equipped ability slots into DynamicInfo.EquipAbilities entries matching
   * RoleDynamicNativeCodec (list&lt;{Key: i32, Value: u32}&gt;).
   *
   * <p>Encoding contract: Key = slotIndex (i32, 0..MAX_EQUIP_SLOTS-1), Value = level (u32).
   * Cross-boundary callers (RoleSaveProjection) should verify client-side unpacking semantics
   * before wiring.
   */
  public static List<Map<String, Object>> toDynamicEquipAbilities(List<EquippedAbility> equipped) {
    if (equipped == null || equipped.isEmpty()) {
      return List.of();
    }
    List<Map<String, Object>> entries = new ArrayList<>(equipped.size());
    for (EquippedAbility slot : equipped) {
      entries.add(Map.of("Key", slot.slotIndex(), "Value", Integer.toUnsignedLong(slot.level())));
    }
    return List.copyOf(entries);
  }

  public static List<Map<String, Object>> loadEquippedDynamicEntries(
      Connection connection, int characterId) throws SQLException {
    return toDynamicEquipAbilities(loadEquipped(connection, characterId));
  }

  private static TreeMap<Integer, String> parseEquipRequest(Packet packet) {
    SocialBody body = new SocialBody(packet);
    int count = body.number();
    require(count >= 0 && count <= MAX_EQUIP_SLOTS, "invalid equip count");
    TreeMap<Integer, String> requested = new TreeMap<>();
    Set<String> seenEffects = new HashSet<>(count * 2);
    for (int index = 0; index < count; index++) {
      int slotIndex = body.number();
      String effectId = body.id();
      requireValidEffectId(effectId);
      require(slotIndex >= 0 && slotIndex < MAX_EQUIP_SLOTS, "slot index out of bounds");
      require(requested.put(slotIndex, effectId) == null, "duplicate equip slot");
      require(seenEffects.add(effectId), "duplicate ability effect");
    }
    body.done();
    return requested;
  }

  private static List<EquippedAbility> replaceEquippedSlots(
      Connection connection, Session session, int characterId, TreeMap<Integer, String> requested)
      throws SQLException {
    verifyCharacterOwner(connection, session, characterId);
    List<EquippedAbility> resolved = new ArrayList<>(requested.size());
    for (Map.Entry<Integer, String> entry : requested.entrySet()) {
      int unlockedLevel = queryUnlockedLevel(connection, characterId, entry.getValue());
      resolved.add(new EquippedAbility(entry.getKey(), entry.getValue(), unlockedLevel));
    }
    clearEquippedSlots(connection, characterId);
    long nowMillis = System.currentTimeMillis();
    for (EquippedAbility slot : resolved) {
      upsertEquippedSlot(connection, characterId, slot, nowMillis);
    }
    return List.copyOf(resolved);
  }

  private static void requireSessionIdentity(Session session, int characterId) {
    require(
        session != null
            && characterId > 0
            && session.accountId() > 0L
            && session.account() != null
            && !session.account().isBlank()
            && characterId == session.characterId(),
        "no actor");
  }

  private static void verifyCharacterOwner(Connection connection, Session session, int characterId)
      throws SQLException {
    requireSessionIdentity(session, characterId);
    CommunityIdentity actor = CommunityIdentity.owner(connection, session);
    require(
        actor.characterId() == characterId && actor.accountId() == session.accountId(),
        "character not owned by session");
  }

  private static void verifyActiveCharacter(Connection connection, int characterId)
      throws SQLException {
    CommunityIdentity.requireDirectory(connection);
    require(
        CommunityIdentity.findByCharacterId(connection, characterId).isPresent(),
        "character unavailable");
  }

  private static int queryUnlockedLevel(Connection connection, int characterId, String effectId)
      throws SQLException {
    String sql = """
        SELECT level_value FROM p12_progression_state
        WHERE character_id=? AND state_key=?
          AND typeof(level_value)='integer' AND level_value > 0
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, "ability:" + effectId);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "ability not unlocked");
        return rows.getInt(1);
      }
    }
  }

  private static void clearEquippedSlots(Connection connection, int characterId)
      throws SQLException {
    String sql =
        "DELETE FROM p12_progression_state WHERE character_id=? AND state_key LIKE ? ESCAPE '\\'";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, EQUIP_SLOT_LIKE);
      statement.executeUpdate();
    }
  }

  private static void upsertEquippedSlot(
      Connection connection, int characterId, EquippedAbility slot, long nowMillis)
      throws SQLException {
    String sql = """
        INSERT INTO p12_progression_state(character_id,state_key,state_value,level_value,updated_at)
        VALUES(?,?,?,?,?)
        ON CONFLICT(character_id,state_key) DO UPDATE SET
          state_value=excluded.state_value,
          level_value=excluded.level_value,
          updated_at=excluded.updated_at
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, EQUIP_SLOT_PREFIX + slot.slotIndex());
      statement.setString(3, slot.effectId());
      statement.setInt(4, slot.level());
      statement.setLong(5, nowMillis);
      statement.executeUpdate();
    }
  }

  private static void syncEquippedSlotLevel(
      Connection connection, int characterId, String effectId, int level, long nowMillis)
      throws SQLException {
    String sql = "UPDATE p12_progression_state SET level_value=?, updated_at=? "
        + "WHERE character_id=? AND state_key LIKE ? ESCAPE '\\' AND state_value=?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, level);
      statement.setLong(2, nowMillis);
      statement.setInt(3, characterId);
      statement.setString(4, EQUIP_SLOT_LIKE);
      statement.setString(5, effectId);
      statement.executeUpdate();
    }
  }

  private static List<EquippedAbility> readEquippedSlots(Connection connection, int characterId)
      throws SQLException {
    String sql = """
        SELECT slot.state_key, slot.state_value, auth.level_value
        FROM p12_progression_state slot
        JOIN p12_progression_state auth
          ON auth.character_id = slot.character_id AND auth.state_key = 'ability:' || slot.state_value
        WHERE slot.character_id=? AND slot.state_key LIKE ? ESCAPE '\\'
          AND typeof(auth.level_value)='integer' AND auth.level_value BETWEEN 1 AND 2147483647
        """;
    List<EquippedAbility> slots = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, EQUIP_SLOT_LIKE);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          int slotIndex = parseSlotIndex(rows.getString(1));
          String effectId = rows.getString(2);
          int level = rows.getInt(3);
          if (slotIndex >= 0 && effectId != null && !effectId.isBlank() && level > 0) {
            slots.add(new EquippedAbility(slotIndex, effectId, level));
          }
        }
      }
    }
    slots.sort(Comparator.comparingInt(EquippedAbility::slotIndex));
    return List.copyOf(slots);
  }

  private static int parseSlotIndex(String stateKey) {
    if (stateKey == null || !stateKey.startsWith(EQUIP_SLOT_PREFIX)) {
      return -1;
    }
    String suffix = stateKey.substring(EQUIP_SLOT_PREFIX.length());
    if (suffix.isEmpty() || suffix.length() > 2) {
      return -1;
    }
    for (int index = 0; index < suffix.length(); index++) {
      char ch = suffix.charAt(index);
      if (ch < '0' || ch > '9') {
        return -1;
      }
    }
    int parsed = Integer.parseInt(suffix);
    if (parsed < 0 || parsed >= MAX_EQUIP_SLOTS) {
      return -1;
    }
    return parsed;
  }

  private static ContainerPayload encodeEquipInfos(List<EquippedAbility> equipped) {
    if (equipped.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(equipped.size());
    for (EquippedAbility slot : equipped) {
      byte[] encoded = new PacketWriter()
          .u32(slot.slotIndex())
          .bytes(RoleListBuilder.wstr(slot.effectId()))
          .u32(slot.level())
          .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, EQUIP_ABILITY_INFO_TYPE_TAG);
  }

  private static int spend(Connection connection, int characterId, String effectId)
      throws SQLException {
    long nowMillis = System.currentTimeMillis();
    Integer remaining =
        trySpend(connection, characterId, POINTS_POOL_KEY, POINTS_POOL_VALUE, nowMillis);
    if (remaining != null) {
      return remaining;
    }
    remaining = trySpend(connection, characterId, EFFECT_POINTS_PREFIX + effectId, null, nowMillis);
    if (remaining != null) {
      return remaining;
    }
    remaining = trySpend(connection, characterId, POINTS_POOL_KEY, effectId, nowMillis);
    require(remaining != null, "no points for this owner and effect");
    return remaining;
  }

  private static Integer trySpend(
      Connection connection, int characterId, String stateKey, String stateValue, long nowMillis)
      throws SQLException {
    String valueClause = stateValue != null ? " AND state_value=?" : "";
    String sql = "UPDATE p12_progression_state SET level_value=level_value-1,updated_at=? "
        + "WHERE character_id=? AND state_key=?" + valueClause
        + " AND typeof(level_value)='integer' AND level_value BETWEEN 1 AND 2147483647 "
        + "RETURNING level_value";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, nowMillis);
      statement.setInt(2, characterId);
      statement.setString(3, stateKey);
      if (stateValue != null) {
        statement.setString(4, stateValue);
      }
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : null;
      }
    }
  }

  private static int advance(
      Connection connection, int characterId, String key, String effectId, int maxLevel)
      throws SQLException {
    String sql = "INSERT INTO p12_progression_state"
        + "(character_id,state_key,state_value,level_value,updated_at) VALUES(?,?,?,1,?) "
        + "ON CONFLICT(character_id,state_key) DO UPDATE SET state_value=excluded.state_value,"
        + "level_value=level_value+1,updated_at=excluded.updated_at "
        + "WHERE typeof(level_value)='integer' AND level_value>=0 AND level_value<? "
        + "RETURNING level_value";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, key);
      statement.setString(3, effectId);
      statement.setLong(4, System.currentTimeMillis());
      statement.setInt(5, maxLevel);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "ability level cap reached");
        return rows.getInt(1);
      }
    }
  }

  private static void requireValidEffectId(String effectId) {
    require(
        effectId != null
            && effectId.length() <= MAX_EFFECT_ID_LENGTH
            && EFFECT_ID_PATTERN.matcher(effectId).matches(),
        "invalid ability effect id");
  }

  private static int resolveMaxAbilityLevel(Connection connection, String effectId)
      throws SQLException {
    String catalogTable = firstExistingTable(connection, "AbilityInfo", "AbilityEffectInfo");
    if (catalogTable == null) {
      return DEFAULT_MAX_ABILITY_LEVEL;
    }
    String maxCol = firstExistingColumn(connection, catalogTable, "MaxLevel", "max_level");
    String selectExpr = maxCol != null ? maxCol : "1";
    String sql = "SELECT " + selectExpr + " FROM " + catalogTable + " WHERE Id=? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, effectId);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "unknown ability effect");
        if (maxCol == null) {
          return DEFAULT_MAX_ABILITY_LEVEL;
        }
        int configured = rows.getInt(1);
        return configured <= 0
            ? DEFAULT_MAX_ABILITY_LEVEL
            : Math.min(configured, DEFAULT_MAX_ABILITY_LEVEL);
      }
    }
  }

  private static String firstExistingTable(Connection connection, String... tables)
      throws SQLException {
    for (String table : tables) {
      if (TradeModels.tableExists(connection, table)
          && TradeModels.columnExists(connection, table, "Id")) {
        return table;
      }
    }
    return null;
  }

  private static String firstExistingColumn(Connection connection, String table, String... cols)
      throws SQLException {
    for (String col : cols) {
      if (TradeModels.columnExists(connection, table, col)) {
        return col;
      }
    }
    return null;
  }

  private static boolean recordPointClaim(
      Connection conn, int characterId, String claimKey, int delta, long nowMillis)
      throws SQLException {
    String sql = "INSERT OR IGNORE INTO p12_progression_state"
        + "(character_id,state_key,state_value,level_value,updated_at) VALUES(?,?,'CLAIMED',?,?)";
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, CLAIM_KEY_PREFIX + claimKey);
      statement.setInt(3, delta);
      statement.setLong(4, nowMillis);
      return statement.executeUpdate() == 1;
    }
  }

  private static int readPoolPoints(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT state_value, typeof(level_value), level_value FROM p12_progression_state "
        + "WHERE character_id=? AND state_key=?";
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, POINTS_POOL_KEY);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return 0;
        }
        String stateValue = rows.getString(1);
        require("integer".equals(rows.getString(2)), "corrupted ability point pool");
        long value = rows.getLong(3);
        require(value >= 0L && value <= Integer.MAX_VALUE, "corrupted ability point pool");
        return POINTS_POOL_VALUE.equals(stateValue) ? (int) value : 0;
      }
    }
  }

  private static long readTotalSpendablePoints(Connection conn, int characterId)
      throws SQLException {
    String sql = "SELECT typeof(level_value), level_value FROM p12_progression_state "
        + "WHERE character_id=? AND (state_key=? OR state_key LIKE ? ESCAPE '\\')";
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, POINTS_POOL_KEY);
      statement.setString(3, EFFECT_POINTS_LIKE);
      try (ResultSet rows = statement.executeQuery()) {
        return sumValidatedLevels(rows, "corrupted ability points");
      }
    }
  }

  private static long saturatingAdd(long left, long right) {
    if (right > 0L && left > Long.MAX_VALUE - right) {
      return Long.MAX_VALUE;
    }
    return left + right;
  }

  private static long readTotalAbilityLevels(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT typeof(level_value), level_value FROM p12_progression_state "
        + "WHERE character_id=? AND state_key LIKE 'ability:%'";
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return sumValidatedLevels(rows, "corrupted ability level");
      }
    }
  }

  private static long sumValidatedLevels(ResultSet rows, String errorMessage) throws SQLException {
    long total = 0L;
    while (rows.next()) {
      require("integer".equals(rows.getString(1)), errorMessage);
      long value = rows.getLong(2);
      require(value >= 0L && value <= Integer.MAX_VALUE, errorMessage);
      total = saturatingAdd(total, value);
    }
    return total;
  }

  private static void migrateLegacyEffectPointsIfPresent(
      Connection conn, int characterId, long nowMillis) throws SQLException {
    String sql = "SELECT state_value, typeof(level_value), level_value "
        + "FROM p12_progression_state WHERE character_id=? AND state_key=?";
    String legacyEffectId;
    int legacyPoints;
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, POINTS_POOL_KEY);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return;
        }
        String stateValue = rows.getString(1);
        if (POINTS_POOL_VALUE.equals(stateValue)) {
          return;
        }
        require("integer".equals(rows.getString(2)), "corrupted legacy ability points");
        long value = rows.getLong(3);
        require(value >= 0L && value <= Integer.MAX_VALUE, "corrupted legacy ability points");
        requireValidEffectId(stateValue);
        legacyEffectId = stateValue;
        legacyPoints = (int) value;
      }
    }
    if (legacyPoints > 0) {
      mergeLegacyEffectPoints(conn, characterId, legacyEffectId, legacyPoints, nowMillis);
    }
  }

  private static void mergeLegacyEffectPoints(
      Connection conn, int characterId, String effectId, int points, long nowMillis)
      throws SQLException {
    String sql = "INSERT INTO p12_progression_state"
        + "(character_id,state_key,state_value,level_value,updated_at) VALUES(?,?,?,?,?) "
        + "ON CONFLICT(character_id,state_key) DO UPDATE SET state_value=excluded.state_value,"
        + "level_value=level_value+excluded.level_value,updated_at=excluded.updated_at "
        + "WHERE typeof(level_value)='integer' AND level_value>=0 "
        + "AND level_value<=2147483647-excluded.level_value RETURNING level_value";
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, EFFECT_POINTS_PREFIX + effectId);
      statement.setString(3, effectId);
      statement.setInt(4, points);
      statement.setLong(5, nowMillis);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "legacy ability point migration overflow");
      }
    }
  }

  private static int creditPoolPoints(
      Connection conn, int characterId, int granted, long nowMillis) throws SQLException {
    require(granted > 0, "invalid ability point grant");
    int currentPool = readPoolPoints(conn, characterId);
    require((long) currentPool + granted <= Integer.MAX_VALUE, "ability point pool overflow");
    migrateLegacyEffectPointsIfPresent(conn, characterId, nowMillis);
    String sql = "INSERT INTO p12_progression_state"
        + "(character_id,state_key,state_value,level_value,updated_at) VALUES(?,?,?,?,?) "
        + "ON CONFLICT(character_id,state_key) DO UPDATE SET state_value=excluded.state_value,"
        + "level_value=CASE WHEN state_value=? THEN level_value+excluded.level_value "
        + "ELSE excluded.level_value END, updated_at=excluded.updated_at "
        + "WHERE typeof(level_value)='integer' AND level_value>=0 "
        + "AND (state_value!=? OR level_value<=2147483647-excluded.level_value) "
        + "RETURNING level_value";
    try (PreparedStatement statement = conn.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, POINTS_POOL_KEY);
      statement.setString(3, POINTS_POOL_VALUE);
      statement.setInt(4, granted);
      statement.setLong(5, nowMillis);
      statement.setString(6, POINTS_POOL_VALUE);
      statement.setString(7, POINTS_POOL_VALUE);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "ability point credit failed");
        return rows.getInt(1);
      }
    }
  }
}
