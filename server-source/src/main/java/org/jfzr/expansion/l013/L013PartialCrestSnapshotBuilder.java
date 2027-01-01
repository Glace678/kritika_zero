// 【模块职责】依据 native_structured_schema.xml:49 与 0xA78D (42893) 构建原生安全门控与 32KiB 分片纹章快照。
// 【上下游】只读 p9_traits 与 p4_account_collection；默认输出与 RolePartialNativeCodec 对齐的空 CrestInfos，显式开启门控后支持分片编码。
// 【线程模型与不变量】严格只读、无状态；默认不向真实客户端发送未认证 Apple::CrestInfo，分片每帧严格不超过 maxBodyBytes。
// 【修改后的验证入口】编译 server-source/build.py 后运行 L013BookmarkAndSyncTest 与 L013WireSafetyTest。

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
import java.util.logging.Logger;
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
  private static final Logger LOG =
      Logger.getLogger(L013PartialCrestSnapshotBuilder.class.getName());
  public static final String PROP_ALLOW_UNCERTIFIED_NATIVE_STRUCT =
      "jfzr.l013.crestSnapshot.allowUncertifiedNativeStruct";
  public static final int OPCODE = 0xA78D; // 42893
  public static final int FIELD_TAG_CREST_INFOS = 58990;
  public static final int FIELD_TAG_PET_STORAGE_INFOS = 33899;
  public static final int MAP_TYPE_TAG = P12BinaryWireCodec.MAP_TYPE_TAG; // 52878
  public static final int ARRAY_TYPE_TAG = P12BinaryWireCodec.ARRAY_TYPE_TAG; // 14652
  public static final int CREST_INFO_TYPE_TAG = OpcodeHash.hash16("Apple::CrestInfo");
  public static final int DEFAULT_MAX_PACKET_BYTES = 32768;
  private static final int MAX_WIRE_BODY_BYTES = 65500;
  private static final int EMPTY_CONTAINERS_BYTES = 16; // 8B CrestInfos header + 8B PetStorageInfos
  private static final int ENTRY_VALUE_HEADER_BYTES = 4; // u16 item_second_N + u16 CREST_INFO_TYPE_TAG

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

  public static boolean isUncertifiedNativeStructAllowed() {
    return Boolean.getBoolean(PROP_ALLOW_UNCERTIFIED_NATIVE_STRUCT);
  }

  public static List<CrestInfo> loadCrestInfos(Database db, long accountId, long characterId)
      throws SQLException {
    Objects.requireNonNull(db, "db");
    if (accountId <= 0L || characterId <= 0L) {
      throw new IllegalArgumentException("accountId and characterId must be positive");
    }
    LinkedHashMap<String, MutableCrest> crests = new LinkedHashMap<>();
    try (Connection conn = db.open()) {
      readAccountCrests(conn, accountId, crests);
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

  public static List<Packet> buildPackets(
      Database db, long accountId, long characterId, String accountName, String playerName)
      throws SQLException {
    return buildPackets(
        db, accountId, characterId, accountName, playerName, DEFAULT_MAX_PACKET_BYTES);
  }

  public static List<Packet> buildPackets(
      Database db,
      long accountId,
      long characterId,
      String accountName,
      String playerName,
      int maxBodyBytes)
      throws SQLException {
    List<CrestInfo> crestInfos = loadCrestInfos(db, accountId, characterId);
    return encodeChunked(new Snapshot(accountName, playerName, crestInfos), maxBodyBytes);
  }

  public static Packet encode(Snapshot snapshot) {
    return encode(snapshot, DEFAULT_MAX_PACKET_BYTES);
  }

  public static Packet encode(Snapshot snapshot, int maxPacketBytes) {
    Objects.requireNonNull(snapshot, "snapshot");
    if (maxPacketBytes < 32 || maxPacketBytes > MAX_WIRE_BODY_BYTES) {
      throw new IllegalArgumentException("Invalid maxPacketBytes: " + maxPacketBytes);
    }
    List<Map.Entry<byte[], byte[]>> mapEntries = List.of();
    if (isUncertifiedNativeStructAllowed() && !snapshot.crestInfos().isEmpty()) {
      mapEntries = new ArrayList<>(snapshot.crestInfos().size());
      for (CrestInfo info : snapshot.crestInfos()) {
        mapEntries.add(serializeCrestEntry(info));
      }
    }
    Packet packet = encodeFrame(snapshot.accountId(), snapshot.playerId(), mapEntries);
    if (packet.bodyLength() > maxPacketBytes) {
      throw new IllegalArgumentException(
          "0xA78D packet size " + packet.bodyLength() + " exceeds limit " + maxPacketBytes);
    }
    return packet;
  }

  public static List<Packet> encodeChunked(Snapshot snapshot) {
    return encodeChunked(snapshot, DEFAULT_MAX_PACKET_BYTES);
  }

  public static List<Packet> encodeChunked(Snapshot snapshot, int maxBodyBytes) {
    Objects.requireNonNull(snapshot, "snapshot");
    int effectiveLimit = normalizeChunkLimit(maxBodyBytes);
    if (!isUncertifiedNativeStructAllowed() || snapshot.crestInfos().isEmpty()) {
      return List.of(encodeFrame(snapshot.accountId(), snapshot.playerId(), List.of()));
    }
    int fixedOverhead = fixedFrameOverhead(snapshot.accountId(), snapshot.playerId());
    if (fixedOverhead > effectiveLimit) {
      LOG.warning(
          "0xA78D frame header ("
              + fixedOverhead
              + "B) exceeds maxBodyBytes="
              + effectiveLimit
              + "; emitting safe empty CrestInfos");
      return List.of(encodeFrame(snapshot.accountId(), snapshot.playerId(), List.of()));
    }
    return splitIntoChunks(snapshot, fixedOverhead, effectiveLimit);
  }

  private static List<Packet> splitIntoChunks(
      Snapshot snapshot, int fixedOverhead, int effectiveLimit) {
    List<Packet> packets = new ArrayList<>();
    List<Map.Entry<byte[], byte[]>> current = new ArrayList<>();
    int currentBytes = fixedOverhead;
    for (CrestInfo info : snapshot.crestInfos()) {
      Map.Entry<byte[], byte[]> wireEntry = serializeCrestEntry(info);
      int entryBytes =
          wireEntry.getKey().length + ENTRY_VALUE_HEADER_BYTES + wireEntry.getValue().length;
      if (fixedOverhead + entryBytes > effectiveLimit) {
        LOG.warning(
            "Skipping oversized 0xA78D CrestInfo id="
                + info.crestId()
                + " bytes="
                + entryBytes
                + " limit="
                + effectiveLimit);
        continue;
      }
      if (!current.isEmpty() && currentBytes + entryBytes > effectiveLimit) {
        packets.add(encodeFrame(snapshot.accountId(), snapshot.playerId(), current));
        current.clear();
        currentBytes = fixedOverhead;
      }
      current.add(wireEntry);
      currentBytes += entryBytes;
    }
    if (!current.isEmpty() || packets.isEmpty()) {
      packets.add(encodeFrame(snapshot.accountId(), snapshot.playerId(), current));
    }
    return List.copyOf(packets);
  }

  private static int normalizeChunkLimit(int maxBodyBytes) {
    if (maxBodyBytes <= 0) {
      LOG.warning(
          "Invalid 0xA78D maxBodyBytes="
              + maxBodyBytes
              + "; falling back to "
              + DEFAULT_MAX_PACKET_BYTES);
      return DEFAULT_MAX_PACKET_BYTES;
    }
    return Math.min(maxBodyBytes, MAX_WIRE_BODY_BYTES);
  }

  private static int fixedFrameOverhead(String accountId, String playerId) {
    return RoleListBuilder.wstr(accountId).length
        + RoleListBuilder.wstr(playerId).length
        + EMPTY_CONTAINERS_BYTES;
  }

  private static Packet encodeFrame(
      String accountId, String playerId, List<Map.Entry<byte[], byte[]>> mapEntries) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    overrides.put("AccountId", accountId);
    overrides.put("PlayerId", playerId);
    if (mapEntries.isEmpty()) {
      overrides.put("CrestInfos", ContainerPayload.mapOf(List.of()));
    } else {
      overrides.put("CrestInfos", ContainerPayload.mapOf(mapEntries, 0, CREST_INFO_TYPE_TAG));
    }
    overrides.put("PetStorageInfos", ContainerPayload.arrayOf(List.of(), 0));
    return P12BinaryWireCodec.encodeS2c(OPCODE, overrides);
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
        entry.enhanceLevel = Math.max(entry.enhanceLevel, value);
      }
    } else if (key.startsWith("growth:")) {
      String id = key.substring("growth:".length());
      if (!id.isBlank()) {
        MutableCrest entry = crests.computeIfAbsent(id, MutableCrest::new);
        entry.growthStage = Math.max(entry.growthStage, value);
      }
    }
  }
}
