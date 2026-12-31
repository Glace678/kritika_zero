// 【模块职责】依据 native_structured_schema.xml:49 与 0xA78D (42893) 定义构建非空 CrestInfos 快照并支持严格解码。
// 【上下游】优先直读账号级权威表 l013_crest_advancement 与 p4_account_collection，无表或无行时平滑降级读 p9_traits；输出标准 S2C 0xA78D 帧。
// 【线程模型与不变量】严格只读、无状态；编码包体受 maxPacketBytes 上限约束，往返解码零字节偏差。
// 【修改后的验证入口】编译 server-source/build.py 后运行 org.jfzr.expansion.L013BookmarkAndSyncTest 与 L013CrestAdvancementTest。

package org.jfzr.expansion.l013;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;

public final class L013PartialCrestSnapshotBuilder {
  public static final int OPCODE = 0xA78D; // 42893
  public static final int FIELD_TAG_CREST_INFOS = 58990;
  public static final int FIELD_TAG_PET_STORAGE_INFOS = 33899;
  public static final int MAP_TYPE_TAG = P12BinaryWireCodec.MAP_TYPE_TAG; // 52878
  public static final int ARRAY_TYPE_TAG = P12BinaryWireCodec.ARRAY_TYPE_TAG; // 14652
  public static final int CREST_INFO_TYPE_TAG = OpcodeHash.hash16("Apple::CrestInfo");
  public static final int DEFAULT_MAX_PACKET_BYTES = 32768;

  public record CrestInfo(String crestId, int unlockCount, int enhanceLevel, int growthStage) {
    public CrestInfo {
      Objects.requireNonNull(crestId, "crestId");
      if (crestId.isBlank()) {
        throw new IllegalArgumentException("crestId must not be blank");
      }
      if (unlockCount <= 0 || enhanceLevel < 0 || growthStage < 0) {
        throw new IllegalArgumentException("Invalid crest state values for " + crestId);
      }
    }
  }

  public record Snapshot(String accountId, String playerId, List<CrestInfo> crestInfos) {
    public Snapshot {
      Objects.requireNonNull(accountId, "accountId");
      Objects.requireNonNull(playerId, "playerId");
      crestInfos = List.copyOf(Objects.requireNonNull(crestInfos, "crestInfos"));
    }
  }

  private L013PartialCrestSnapshotBuilder() {}

  public static List<CrestInfo> loadCrestInfos(Database db, long accountId, long characterId)
      throws SQLException {
    Objects.requireNonNull(db, "db");
    if (accountId <= 0L || characterId <= 0L) {
      throw new IllegalArgumentException("accountId and characterId must be positive");
    }
    LinkedHashMap<String, MutableCrest> crests = new LinkedHashMap<>();
    try (Connection conn = db.open()) {
      readAccountCrests(conn, accountId, crests);
      readAccountAdvancements(conn, accountId, crests);
      readCharacterTraits(conn, characterId, crests);
    }
    return crests.values().stream()
        .filter(c -> c.unlockCount > 0)
        .sorted(Comparator.comparing(c -> c.crestId))
        .map(MutableCrest::toRecord)
        .toList();
  }

  public static Packet buildPacket(
      Database db, long accountId, long characterId, String accountName, String playerName)
      throws SQLException {
    return buildPacket(
        db, accountId, characterId, accountName, playerName, DEFAULT_MAX_PACKET_BYTES);
  }

  public static Packet buildPacket(
      Database db,
      long accountId,
      long characterId,
      String accountName,
      String playerName,
      int maxPacketBytes)
      throws SQLException {
    List<CrestInfo> crestInfos = loadCrestInfos(db, accountId, characterId);
    return encode(new Snapshot(accountName, playerName, crestInfos), maxPacketBytes);
  }

  public static Packet encode(Snapshot snapshot) {
    return encode(snapshot, DEFAULT_MAX_PACKET_BYTES);
  }

  public static Packet encode(Snapshot snapshot, int maxPacketBytes) {
    Objects.requireNonNull(snapshot, "snapshot");
    if (maxPacketBytes < 32 || maxPacketBytes > 65500) {
      throw new IllegalArgumentException("Invalid maxPacketBytes: " + maxPacketBytes);
    }
    List<Map.Entry<byte[], byte[]>> mapEntries = new ArrayList<>(snapshot.crestInfos().size());
    for (CrestInfo info : snapshot.crestInfos()) {
      mapEntries.add(serializeCrestEntry(info));
    }
    Map<String, Object> overrides = new LinkedHashMap<>();
    overrides.put("AccountId", snapshot.accountId());
    overrides.put("PlayerId", snapshot.playerId());
    overrides.put("CrestInfos", ContainerPayload.mapOf(mapEntries, 0, CREST_INFO_TYPE_TAG));
    overrides.put("PetStorageInfos", ContainerPayload.arrayOf(List.of(), 0));
    Packet packet = P12BinaryWireCodec.encodeS2c(OPCODE, overrides);
    if (packet.bodyLength() > maxPacketBytes) {
      throw new IllegalArgumentException(
          "0xA78D packet size " + packet.bodyLength() + " exceeds limit " + maxPacketBytes);
    }
    return packet;
  }

  public static Snapshot decode(Packet packet) {
    Objects.requireNonNull(packet, "packet");
    if (packet.opcode() != OPCODE) {
      throw new IllegalArgumentException(
          "Expected opcode 0xA78D (42893), got " + packet.opcodeHex());
    }
    return decode(packet.body());
  }

  public static Snapshot decode(byte[] body) {
    PacketReader reader = new PacketReader(body);
    String accountId = QuestCodec.readString(reader);
    String playerId = QuestCodec.readString(reader);
    List<CrestInfo> crestInfos = readCrestMap(reader);
    verifyEmptyPetStorage(reader);
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread trailing bytes in 0xA78D payload: " + reader.remaining());
    }
    return new Snapshot(accountId, playerId, crestInfos);
  }

  private static List<CrestInfo> readCrestMap(PacketReader reader) {
    int fieldTag = reader.u16();
    int typeTag = reader.u16();
    if (fieldTag != FIELD_TAG_CREST_INFOS || typeTag != MAP_TYPE_TAG) {
      throw new IllegalArgumentException(
          "Invalid CrestInfos map header: field=" + fieldTag + " type=" + typeTag);
    }
    long count = reader.u32();
    if (count > 65535L) {
      throw new IllegalArgumentException("Oversized CrestInfos map: " + count);
    }
    List<CrestInfo> out = new ArrayList<>((int) count);
    for (int index = 0; index < count; index++) {
      out.add(readCrestEntry(reader, index));
    }
    return List.copyOf(out);
  }

  private static CrestInfo readCrestEntry(PacketReader reader, int index) {
    String key = QuestCodec.readString(reader);
    int valTag = reader.u16();
    int valType = reader.u16();
    if (valTag != P12BinaryWireCodec.mapValueTag16(index) || valType != CREST_INFO_TYPE_TAG) {
      throw new IllegalArgumentException(
          "Invalid CrestInfos value tag at index " + index + ": " + valTag + "/" + valType);
    }
    String crestId = QuestCodec.readString(reader);
    if (!key.equals(crestId)) {
      throw new IllegalArgumentException(
          "Mismatched CrestInfos key=" + key + " value.crestId=" + crestId);
    }
    int unlockCount = (int) reader.u32();
    int enhanceLevel = (int) reader.u32();
    int growthStage = (int) reader.u32();
    return new CrestInfo(crestId, unlockCount, enhanceLevel, growthStage);
  }

  private static void verifyEmptyPetStorage(PacketReader reader) {
    int fieldTag = reader.u16();
    int typeTag = reader.u16();
    if (fieldTag != FIELD_TAG_PET_STORAGE_INFOS || typeTag != ARRAY_TYPE_TAG) {
      throw new IllegalArgumentException(
          "Invalid PetStorageInfos header: field=" + fieldTag + " type=" + typeTag);
    }
    long count = reader.u32();
    if (count != 0L) {
      throw new IllegalArgumentException("Unexpected non-empty PetStorageInfos count: " + count);
    }
  }

  private static Map.Entry<byte[], byte[]> serializeCrestEntry(CrestInfo info) {
    byte[] keyBytes = RoleListBuilder.wstr(info.crestId());
    byte[] valueBytes =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(info.crestId()))
            .u32(info.unlockCount())
            .u32(info.enhanceLevel())
            .u32(info.growthStage())
            .toByteArray();
    return new AbstractMap.SimpleImmutableEntry<>(keyBytes, valueBytes);
  }

  private static final class MutableCrest {
    final String crestId;
    int unlockCount;
    int enhanceLevel;
    int growthStage;
    boolean authoritative;

    MutableCrest(String crestId) {
      this.crestId = crestId;
    }

    CrestInfo toRecord() {
      return new CrestInfo(crestId, unlockCount, enhanceLevel, growthStage);
    }
  }

  private static void readAccountCrests(
      Connection conn, long accountId, Map<String, MutableCrest> crests) throws SQLException {
    if (!TradeModels.tableExists(conn, "p4_account_collection")) {
      return;
    }
    String sql =
        "SELECT collection_id FROM p4_account_collection"
            + " WHERE account_id=? AND category='CREST' ORDER BY collection_id";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String id = rs.getString(1);
          if (id != null && !id.isBlank()) {
            MutableCrest entry = crests.computeIfAbsent(id, MutableCrest::new);
            entry.unlockCount = Math.max(entry.unlockCount, 1);
          }
        }
      }
    }
  }

  private static void readAccountAdvancements(
      Connection conn, long accountId, Map<String, MutableCrest> crests) throws SQLException {
    if (!TradeModels.tableExists(conn, "l013_crest_advancement")) {
      return;
    }
    String sql =
        "SELECT crest_id, enhance_level,"
            + " (slot0_growth + slot1_growth + slot2_growth + slot3_growth)"
            + " FROM l013_crest_advancement WHERE account_id=? ORDER BY crest_id";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          applyAdvancementRow(rs.getString(1), rs.getInt(2), rs.getInt(3), crests);
        }
      }
    }
  }

  private static void applyAdvancementRow(
      String id, int enhanceLevel, int totalGrowth, Map<String, MutableCrest> crests) {
    if (id == null || id.isBlank()) {
      return;
    }
    MutableCrest entry = crests.computeIfAbsent(id, MutableCrest::new);
    entry.enhanceLevel = Math.max(0, enhanceLevel);
    entry.growthStage = Math.max(0, totalGrowth);
    entry.authoritative = true;
  }

  private static void readCharacterTraits(
      Connection conn, long characterId, Map<String, MutableCrest> crests) throws SQLException {
    if (!TradeModels.tableExists(conn, "p9_traits")) {
      return;
    }
    String sql =
        "SELECT k, v FROM p9_traits WHERE owner=?"
            + " AND (k LIKE 'crest:%' OR k LIKE 'enhance:%' OR k LIKE 'growth:%') ORDER BY k";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          applyTraitRow(rs.getString(1), rs.getInt(2), crests);
        }
      }
    }
  }

  private static void applyTraitRow(String key, int value, Map<String, MutableCrest> crests) {
    if (key == null || value <= 0) {
      return;
    }
    if (key.startsWith("crest:")) {
      String id = key.substring("crest:".length());
      if (!id.isBlank()) {
        MutableCrest entry = crests.computeIfAbsent(id, MutableCrest::new);
        entry.unlockCount = Math.max(entry.unlockCount, value);
      }
    } else if (key.startsWith("enhance:")) {
      String id = key.substring("enhance:".length());
      if (!id.isBlank()) {
        MutableCrest entry = crests.computeIfAbsent(id, MutableCrest::new);
        if (!entry.authoritative) {
          entry.enhanceLevel = Math.max(entry.enhanceLevel, value);
        }
      }
    } else if (key.startsWith("growth:")) {
      String id = key.substring("growth:".length());
      if (!id.isBlank()) {
        MutableCrest entry = crests.computeIfAbsent(id, MutableCrest::new);
        if (!entry.authoritative) {
          entry.growthStage = Math.max(entry.growthStage, value);
        }
      }
    }
  }
}
