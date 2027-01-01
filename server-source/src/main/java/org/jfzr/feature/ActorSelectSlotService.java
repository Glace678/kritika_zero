/* 【模块职责】处理选角槽位交换（0x3E07）与排序（0xE411）的原生信封校验与原子槽位更新。
 * 【上游入口与下游输出】P12ProgressionMiscService 派发；在单次 runAtomic 事务内安全更新 game_character.slot_index。
 * 【线程模型与不变量】仅允许已认证账号选角前未进服会话（accountId > 0 且 characterId <= 0）且通过二次密码门禁；两阶段临时负槽位保证不违背 UNIQUE(account_id, slot_index)。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更槽位约束或编码后运行 ActorMiscRoutesRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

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
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

final class ActorSelectSlotService {
  static final int SELECT_SLOT_INFO_TYPE16 =
      OpcodeHash.hash16("Apple::Protocol::SelectSlotInfo");
  static final int SORT_BY_SLOT_COMPACT = 0;
  static final int SORT_BY_LEVEL_DESC = 1;
  static final int SORT_BY_NAME_ASC = 2;
  static final int SORT_BY_CLASS_ASC = 3;
  static final int SORT_BY_ID_ASC = 4;

  private record SlotCharacter(long id, int slotIndex, String name, int classId, int level) {}

  private ActorSelectSlotService() {}

  static void swap(
      P12WaveStateDao stateDao,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    Packet decoded = accountBusinessPacket(clientSession, packet);
    SocialBody body = new SocialBody(decoded);
    int slotA = body.number();
    int slotB = body.number();
    body.done();
    require(isValidSlot(slotA) && isValidSlot(slotB), "slot index out of bounds");
    require(slotA != slotB, "swap slots must differ");

    long accountId = clientSession.accountId();
    List<SlotCharacter> updated = stateDao.runAtomic(
        true, conn -> swapSlotsTx(conn, clientSession, accountId, slotA, slotB));
    overrides.put("Result", 0);
    overrides.put("SelectSlotList", encodeSelectSlots(updated));
  }

  static void sort(
      P12WaveStateDao stateDao,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    Packet decoded = accountBusinessPacket(clientSession, packet);
    SocialBody body = new SocialBody(decoded);
    int sortType = body.number();
    body.done();
    require(sortType >= SORT_BY_SLOT_COMPACT && sortType <= SORT_BY_ID_ASC, "unsupported sort type");

    long accountId = clientSession.accountId();
    List<SlotCharacter> updated = stateDao.runAtomic(
        true, conn -> sortSlotsTx(conn, clientSession, accountId, sortType));
    overrides.put("Result", 0);
    overrides.put("SelectSlotList", encodeSelectSlots(updated));
  }

  static Packet accountBusinessPacket(Session session, Packet packet) {
    require(session != null && session.accountId() > 0L, "missing authenticated account");
    require(session.characterId() <= 0, "character already selected");
    require(packet != null && packet.body() != null, "missing application payload");
    if (session.channel() == null) {
      return packet;
    }
    require(session.account() != null && !session.account().isBlank(), "unbound session");
    try {
      byte[] payload = NativeRequestEnvelope.payload(packet, 0, 65526);
      return new Packet(packet.opcode(), payload);
    } catch (IllegalArgumentException invalid) {
      throw new BusinessRejectionException("invalid native request envelope");
    }
  }

  private static List<SlotCharacter> swapSlotsTx(
      Connection conn, Session clientSession, long accountId, int slotA, int slotB)
      throws SQLException {
    requireSecondPasswordGate(conn, clientSession, accountId);
    requireTableExists(conn, "game_character");
    int maxSlots = CharacterDao.maxCharacterSlotsInTx(conn, accountId);
    require(slotA < maxSlots && slotB < maxSlots, "slot index out of bounds");
    Set<Integer> deletedSlots = loadDeletedSlots(conn, accountId);
    require(!deletedSlots.contains(slotA) && !deletedSlots.contains(slotB),
        "target slot occupied by pending-delete character");

    List<SlotCharacter> active = loadActiveCharacters(conn, accountId);
    SlotCharacter charA = findBySlot(active, slotA);
    SlotCharacter charB = findBySlot(active, slotB);
    require(charA != null || charB != null, "no active character in requested slots");

    if (charA != null) {
      updateSlot(conn, accountId, charA.id(), -(slotA + 1));
    }
    if (charB != null) {
      updateSlot(conn, accountId, charB.id(), -(slotB + 1));
    }
    if (charA != null) {
      updateSlot(conn, accountId, charA.id(), slotB);
    }
    if (charB != null) {
      updateSlot(conn, accountId, charB.id(), slotA);
    }
    return loadActiveCharacters(conn, accountId);
  }

  private static List<SlotCharacter> sortSlotsTx(
      Connection conn, Session clientSession, long accountId, int sortType) throws SQLException {
    requireSecondPasswordGate(conn, clientSession, accountId);
    requireTableExists(conn, "game_character");
    int maxSlots = CharacterDao.maxCharacterSlotsInTx(conn, accountId);
    Set<Integer> deletedSlots = loadDeletedSlots(conn, accountId);
    List<SlotCharacter> active = new ArrayList<>(loadActiveCharacters(conn, accountId));
    require(!active.isEmpty(), "no active characters to sort");

    List<Integer> targetSlots = availableTargetSlots(deletedSlots, active.size(), maxSlots);
    require(targetSlots.size() == active.size(), "insufficient free slots");

    active.sort(comparatorFor(sortType));
    for (int index = 0; index < active.size(); index++) {
      updateSlot(conn, accountId, active.get(index).id(), -(index + 1));
    }
    for (int index = 0; index < active.size(); index++) {
      updateSlot(conn, accountId, active.get(index).id(), targetSlots.get(index));
    }
    return loadActiveCharacters(conn, accountId);
  }

  private static Comparator<SlotCharacter> comparatorFor(int sortType) {
    return switch (sortType) {
      case SORT_BY_LEVEL_DESC -> Comparator.comparingInt(SlotCharacter::level)
          .reversed()
          .thenComparingLong(SlotCharacter::id);
      case SORT_BY_NAME_ASC -> Comparator.comparing(SlotCharacter::name)
          .thenComparingLong(SlotCharacter::id);
      case SORT_BY_CLASS_ASC -> Comparator.comparingInt(SlotCharacter::classId)
          .thenComparing(Comparator.comparingInt(SlotCharacter::level).reversed())
          .thenComparingLong(SlotCharacter::id);
      case SORT_BY_ID_ASC -> Comparator.comparingLong(SlotCharacter::id);
      default -> Comparator.comparingInt(SlotCharacter::slotIndex)
          .thenComparingLong(SlotCharacter::id);
    };
  }

  private static List<Integer> availableTargetSlots(
      Set<Integer> deletedSlots, int needed, int maxSlots) {
    List<Integer> free = new ArrayList<>(needed);
    for (int slot = 0; slot < maxSlots && free.size() < needed; slot++) {
      if (!deletedSlots.contains(slot)) {
        free.add(slot);
      }
    }
    return free;
  }

  private static List<SlotCharacter> loadActiveCharacters(Connection conn, long accountId)
      throws SQLException {
    String sql =
        "SELECT id, slot_index, name, class_id, level FROM game_character "
            + "WHERE account_id = ? AND delete_at IS NULL ORDER BY slot_index ASC, id ASC";
    List<SlotCharacter> result = new ArrayList<>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          result.add(new SlotCharacter(
              rows.getLong(1), rows.getInt(2), rows.getString(3), rows.getInt(4), rows.getInt(5)));
        }
      }
    }
    return result;
  }

  private static Set<Integer> loadDeletedSlots(Connection conn, long accountId)
      throws SQLException {
    String sql =
        "SELECT slot_index FROM game_character WHERE account_id = ? AND delete_at IS NOT NULL";
    Set<Integer> deleted = new HashSet<>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          deleted.add(rows.getInt(1));
        }
      }
    }
    return deleted;
  }

  private static void updateSlot(Connection conn, long accountId, long characterId, int newSlot)
      throws SQLException {
    String sql =
        "UPDATE game_character SET slot_index = ?, updated_at = datetime('now') "
            + "WHERE id = ? AND account_id = ? AND delete_at IS NULL";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, newSlot);
      stmt.setLong(2, characterId);
      stmt.setLong(3, accountId);
      require(stmt.executeUpdate() == 1, "character slot update failed");
    }
  }

  private static SlotCharacter findBySlot(List<SlotCharacter> list, int slot) {
    for (SlotCharacter item : list) {
      if (item.slotIndex() == slot) {
        return item;
      }
    }
    return null;
  }

  private static boolean isValidSlot(int slot) {
    return slot >= 0 && slot < CharacterDao.MAX_TOTAL_ROLE_SLOTS;
  }

  private static void requireSecondPasswordGate(
      Connection conn, Session clientSession, long accountId) throws SQLException {
    if (clientSession.secondPasswordAuthenticated()) {
      return;
    }
    if (!tableExists(conn, "account_secondary_password_state")) {
      return;
    }
    String sql = "SELECT is_configured FROM account_secondary_password_state WHERE account_id = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        boolean configured = rows.next() && rows.getInt(1) != 0;
        require(!configured, "second password authentication required");
      }
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type = 'table' AND name = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tableName);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void requireTableExists(Connection conn, String tableName) throws SQLException {
    require(tableExists(conn, tableName), "missing table: " + tableName);
  }

  private static ContainerPayload encodeSelectSlots(List<SlotCharacter> slots) {
    if (slots.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(slots.size());
    for (SlotCharacter slot : slots) {
      byte[] encoded = new PacketWriter()
          .u32(slot.slotIndex())
          .u64(slot.id())
          .bytes(RoleListBuilder.wstr(slot.name()))
          .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, SELECT_SLOT_INFO_TYPE16);
  }
}
