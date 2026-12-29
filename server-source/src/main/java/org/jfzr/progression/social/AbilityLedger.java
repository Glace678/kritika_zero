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
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

public final class AbilityLedger {
  public static final int MAX_EQUIP_SLOTS = 8;
  public static final int EQUIP_ABILITY_INFO_TYPE_TAG =
      OpcodeHash.hash16("Apple::Protocol::FromServer::ActorSystem::EquipAbilities::EquipAbilityInfo");
  private static final String EQUIP_SLOT_PREFIX = "ability_equip_slot:";
  private static final String EQUIP_SLOT_LIKE = "ability\\_equip\\_slot:%";

  public record EquippedAbility(int slotIndex, String effectId, int level) {}

  private AbilityLedger() {}

  public static void upgrade(
      P12WaveStateDao dao, int characterId, Session session, Packet packet, Map<String, Object> reply) {
    SocialBody body = new SocialBody(packet);
    String effectId = body.id();
    body.done();
    long ownerId = session.accountId();
    require(characterId > 0 && ownerId > 0 && characterId == session.characterId(), "no actor");
    Map<String, Object> receipt = dao.runAtomic(true, connection -> {
      int remaining = spend(connection, characterId, ownerId, effectId);
      int level = advance(connection, characterId, "ability:" + effectId, effectId);
      advance(connection, characterId, "ability_level", effectId);
      return Map.of("EffectId", effectId, "Level", level, "AbilityPoint", remaining);
    });
    reply.putAll(receipt);
  }

  public static void equip(
      P12WaveStateDao dao, int characterId, Session session, Packet packet, Map<String, Object> reply) {
    TreeMap<Integer, String> requested = parseEquipRequest(packet);
    long ownerId = session.accountId();
    require(characterId > 0 && ownerId > 0 && characterId == session.characterId(), "no actor");
    List<EquippedAbility> equipped = dao.runAtomic(true, connection ->
        replaceEquippedSlots(connection, characterId, ownerId, requested));
    reply.put("Result", 0);
    reply.put("EquipAbilityInfos", encodeEquipInfos(equipped));
  }

  public static List<EquippedAbility> loadEquipped(P12WaveStateDao dao, int characterId) {
    if (characterId <= 0) {
      return List.of();
    }
    return dao.runAtomic(false, connection -> readEquippedSlots(connection, characterId));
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
      require(slotIndex >= 0 && slotIndex < MAX_EQUIP_SLOTS, "slot index out of bounds");
      require(requested.put(slotIndex, effectId) == null, "duplicate equip slot");
      require(seenEffects.add(effectId), "duplicate ability effect");
    }
    body.done();
    return requested;
  }

  private static List<EquippedAbility> replaceEquippedSlots(
      Connection connection, int characterId, long ownerId, TreeMap<Integer, String> requested)
      throws SQLException {
    verifyCharacterOwner(connection, characterId, ownerId);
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

  private static void verifyCharacterOwner(Connection connection, int characterId, long accountId)
      throws SQLException {
    String available = "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='game_character'";
    try (PreparedStatement statement = connection.prepareStatement(available);
        ResultSet rows = statement.executeQuery()) {
      require(rows.next(), "missing character directory");
    }
    String ownerSql = "SELECT 1 FROM game_character WHERE id=? AND account_id=?";
    try (PreparedStatement statement = connection.prepareStatement(ownerSql)) {
      statement.setInt(1, characterId);
      statement.setLong(2, accountId);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "character not owned by session");
      }
    }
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

  private static List<EquippedAbility> readEquippedSlots(Connection connection, int characterId)
      throws SQLException {
    String sql = """
        SELECT state_key, state_value, level_value FROM p12_progression_state
        WHERE character_id=? AND state_key LIKE ? ESCAPE '\\'
          AND typeof(level_value)='integer' AND level_value > 0
        """;
    List<EquippedAbility> slots = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, EQUIP_SLOT_LIKE);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          int slotIndex = parseSlotIndex(rows.getString(1));
          String effectId = rows.getString(2);
          if (slotIndex >= 0 && effectId != null && !effectId.isBlank()) {
            slots.add(new EquippedAbility(slotIndex, effectId, rows.getInt(3)));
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

  private static int spend(Connection connection, int characterId, long accountId, String effectId)
      throws SQLException {
    String available = "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='game_character'";
    try (PreparedStatement statement = connection.prepareStatement(available);
        ResultSet rows = statement.executeQuery()) {
      require(rows.next(), "missing character directory");
    }
    String sql = """
        UPDATE p12_progression_state SET level_value=level_value-1,updated_at=?
        WHERE character_id=? AND state_key='ability_points' AND state_value=?
          AND typeof(level_value)='integer' AND level_value BETWEEN 1 AND 2147483647
          AND EXISTS(SELECT 1 FROM game_character ch WHERE ch.id=? AND ch.account_id=?)
        RETURNING level_value
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, System.currentTimeMillis());
      statement.setInt(2, characterId);
      statement.setString(3, effectId);
      statement.setInt(4, characterId);
      statement.setLong(5, accountId);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "no points for this owner and effect");
        return rows.getInt(1);
      }
    }
  }

  private static int advance(Connection connection, int characterId, String key, String effectId)
      throws SQLException {
    String sql = """
        INSERT INTO p12_progression_state(character_id,state_key,state_value,level_value,updated_at)
        VALUES(?,?,?,1,?)
        ON CONFLICT(character_id,state_key) DO UPDATE SET
          state_value=excluded.state_value, level_value=level_value+1,updated_at=excluded.updated_at
        WHERE typeof(level_value)='integer' AND level_value>=0 AND level_value<2147483647
        RETURNING level_value
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, key);
      statement.setString(3, effectId);
      statement.setLong(4, System.currentTimeMillis());
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "ability level overflow");
        return rows.getInt(1);
      }
    }
  }
}
