// 【模块职责】按 0x9FB5 (40885) 线缆结构编码/解码图鉴已登记状态与收藏高亮标记，并约束单包体积。
// 【上下游】只读 p4_account_collection 与 p9_book；输出标准 S2C 0x9FB5 帧供登录/切角同步管线发送。
// 【线程模型与不变量】无状态只读编码；往返解码零字节偏差，每个分片包体严格不超过 maxPacketBytes。
// 【修改后的验证入口】编译 server-source/build.py 后运行 org.jfzr.expansion.L013BookmarkAndSyncTest。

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

public final class L013SyncItemCollectionCodec {
  public static final int OPCODE = 0x9FB5; // 40885
  public static final int FIELD_TAG_ITEM_COLLECTION_LIST = 46418;
  public static final int MAP_TYPE_TAG = P12BinaryWireCodec.MAP_TYPE_TAG; // 52878
  public static final int VALUE_TYPE_TAG = OpcodeHash.hash16("Apple::ItemCollectionInfo");
  public static final int DEFAULT_MAX_PACKET_BYTES = 32768;
  private static final int MAP_HEADER_BYTES = 8; // u16 fieldTag + u16 typeTag + u32 count
  private static final int ENTRY_VALUE_HEADER_BYTES = 4; // u16 item_second_N + u16 VALUE_TYPE_TAG

  public record ItemCollectionEntry(
      String storageKey,
      String category,
      String collectionId,
      long collectionIdHash,
      boolean registered,
      boolean bookmarked) {
    public ItemCollectionEntry {
      Objects.requireNonNull(storageKey, "storageKey");
      Objects.requireNonNull(category, "category");
      Objects.requireNonNull(collectionId, "collectionId");
    }

    public static ItemCollectionEntry of(
        String category, String collectionId, boolean registered, boolean bookmarked) {
      String cleanCategory = category == null ? "" : category.trim();
      String cleanId = Objects.requireNonNull(collectionId, "collectionId").trim();
      String key = cleanCategory.isEmpty() ? cleanId : cleanCategory + ":" + cleanId;
      return new ItemCollectionEntry(
          key, cleanCategory, cleanId, L013CollectionHash.of(cleanId), registered, bookmarked);
    }
  }

  private L013SyncItemCollectionCodec() {}

  public static List<ItemCollectionEntry> loadForAccount(Database db, long accountId)
      throws SQLException {
    Objects.requireNonNull(db, "db");
    if (accountId <= 0L) {
      throw new IllegalArgumentException("accountId must be positive");
    }
    LinkedHashMap<String, MutableEntry> merged = new LinkedHashMap<>();
    try (Connection conn = db.open()) {
      readRegistered(conn, accountId, merged);
      readBookmarked(conn, accountId, merged);
    }
    return merged.values().stream()
        .sorted(Comparator.comparing(e -> e.storageKey))
        .map(MutableEntry::toRecord)
        .toList();
  }

  public static Packet buildPacket(Database db, long accountId) throws SQLException {
    return encode(loadForAccount(db, accountId), DEFAULT_MAX_PACKET_BYTES);
  }

  public static List<Packet> buildPackets(Database db, long accountId, int maxPacketBytes)
      throws SQLException {
    return encodeChunked(loadForAccount(db, accountId), maxPacketBytes);
  }

  public static Packet encode(List<ItemCollectionEntry> entries) {
    return encode(entries, DEFAULT_MAX_PACKET_BYTES);
  }

  public static Packet encode(List<ItemCollectionEntry> entries, int maxPacketBytes) {
    Objects.requireNonNull(entries, "entries");
    validateMaxPacketBytes(maxPacketBytes);
    List<Map.Entry<byte[], byte[]>> wireEntries = new ArrayList<>(entries.size());
    for (ItemCollectionEntry entry : entries) {
      wireEntries.add(serializeEntry(entry));
    }
    Packet packet =
        P12BinaryWireCodec.encodeS2c(
            OPCODE,
            Map.of(
                "ItemCollectionList",
                ContainerPayload.mapOf(wireEntries, 0, VALUE_TYPE_TAG)));
    if (packet.bodyLength() > maxPacketBytes) {
      throw new IllegalArgumentException(
          "0x9FB5 packet size " + packet.bodyLength() + " exceeds limit " + maxPacketBytes);
    }
    return packet;
  }

  public static List<Packet> encodeChunked(List<ItemCollectionEntry> entries, int maxPacketBytes) {
    Objects.requireNonNull(entries, "entries");
    validateMaxPacketBytes(maxPacketBytes);
    if (entries.isEmpty()) {
      return List.of(encode(List.of(), maxPacketBytes));
    }
    List<Packet> packets = new ArrayList<>();
    List<ItemCollectionEntry> current = new ArrayList<>();
    int currentBytes = MAP_HEADER_BYTES;
    for (ItemCollectionEntry entry : entries) {
      int entryBytes = encodedEntryBytes(entry);
      if (MAP_HEADER_BYTES + entryBytes > maxPacketBytes) {
        throw new IllegalArgumentException(
            "Single ItemCollectionEntry exceeds maxPacketBytes: " + maxPacketBytes);
      }
      if (!current.isEmpty() && currentBytes + entryBytes > maxPacketBytes) {
        packets.add(encode(current, maxPacketBytes));
        current.clear();
        currentBytes = MAP_HEADER_BYTES;
      }
      current.add(entry);
      currentBytes += entryBytes;
    }
    if (!current.isEmpty()) {
      packets.add(encode(current, maxPacketBytes));
    }
    return List.copyOf(packets);
  }

  public static List<ItemCollectionEntry> decode(Packet packet) {
    Objects.requireNonNull(packet, "packet");
    if (packet.opcode() != OPCODE) {
      throw new IllegalArgumentException(
          "Expected opcode 0x9FB5 (40885), got " + packet.opcodeHex());
    }
    return decode(packet.body());
  }

  public static List<ItemCollectionEntry> decode(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int fieldTag = reader.u16();
    int typeTag = reader.u16();
    if (fieldTag != FIELD_TAG_ITEM_COLLECTION_LIST || typeTag != MAP_TYPE_TAG) {
      throw new IllegalArgumentException(
          "Invalid 0x9FB5 header tags: field=" + fieldTag + " type=" + typeTag);
    }
    long count = reader.u32();
    if (count > 65535L) {
      throw new IllegalArgumentException("Oversized 0x9FB5 ItemCollectionList: " + count);
    }
    List<ItemCollectionEntry> out = new ArrayList<>((int) count);
    for (int index = 0; index < count; index++) {
      out.add(readEntry(reader, index));
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread trailing bytes in 0x9FB5 payload: " + reader.remaining());
    }
    return List.copyOf(out);
  }

  private static ItemCollectionEntry readEntry(PacketReader reader, int index) {
    String storageKey = QuestCodec.readString(reader);
    int valTag = reader.u16();
    int valType = reader.u16();
    if (valTag != P12BinaryWireCodec.mapValueTag16(index) || valType != VALUE_TYPE_TAG) {
      throw new IllegalArgumentException(
          "Invalid 0x9FB5 entry tag at index " + index + ": " + valTag + "/" + valType);
    }
    long hash = reader.u32();
    boolean registered = readFlag(reader, "registered");
    boolean bookmarked = readFlag(reader, "bookmarked");
    String category = QuestCodec.readString(reader);
    String collectionId = QuestCodec.readString(reader);
    return new ItemCollectionEntry(
        storageKey, category, collectionId, hash, registered, bookmarked);
  }

  private static boolean readFlag(PacketReader reader, String field) {
    int raw = reader.u8();
    if (raw > 1) {
      throw new IllegalArgumentException("Invalid boolean byte for " + field + ": " + raw);
    }
    return raw == 1;
  }

  private static Map.Entry<byte[], byte[]> serializeEntry(ItemCollectionEntry entry) {
    byte[] keyBytes = RoleListBuilder.wstr(entry.storageKey());
    byte[] valueBytes =
        new PacketWriter()
            .u32(entry.collectionIdHash())
            .u8(entry.registered() ? 1 : 0)
            .u8(entry.bookmarked() ? 1 : 0)
            .bytes(RoleListBuilder.wstr(entry.category()))
            .bytes(RoleListBuilder.wstr(entry.collectionId()))
            .toByteArray();
    return new AbstractMap.SimpleImmutableEntry<>(keyBytes, valueBytes);
  }

  private static int encodedEntryBytes(ItemCollectionEntry entry) {
    Map.Entry<byte[], byte[]> pair = serializeEntry(entry);
    return pair.getKey().length + ENTRY_VALUE_HEADER_BYTES + pair.getValue().length;
  }

  private static void validateMaxPacketBytes(int maxPacketBytes) {
    if (maxPacketBytes < MAP_HEADER_BYTES || maxPacketBytes > 65500) {
      throw new IllegalArgumentException("Invalid maxPacketBytes: " + maxPacketBytes);
    }
  }

  private static final class MutableEntry {
    final String storageKey;
    final String category;
    final String collectionId;
    boolean registered;
    boolean bookmarked;

    MutableEntry(String storageKey, String category, String collectionId) {
      this.storageKey = storageKey;
      this.category = category;
      this.collectionId = collectionId;
    }

    ItemCollectionEntry toRecord() {
      return new ItemCollectionEntry(
          storageKey,
          category,
          collectionId,
          L013CollectionHash.of(collectionId),
          registered,
          bookmarked);
    }
  }

  private static void readRegistered(
      Connection conn, long accountId, Map<String, MutableEntry> merged) throws SQLException {
    if (!TradeModels.tableExists(conn, "p4_account_collection")) {
      return;
    }
    String sql =
        "SELECT category, collection_id FROM p4_account_collection"
            + " WHERE account_id=? ORDER BY category, collection_id";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String category = rs.getString(1);
          String id = rs.getString(2);
          String key = category + ":" + id;
          MutableEntry entry =
              merged.computeIfAbsent(key, ignored -> new MutableEntry(key, category, id));
          entry.registered = true;
        }
      }
    }
  }

  private static void readBookmarked(
      Connection conn, long accountId, Map<String, MutableEntry> merged) throws SQLException {
    if (!TradeModels.tableExists(conn, "p9_book")) {
      return;
    }
    String sql = "SELECT k FROM p9_book WHERE account=? ORDER BY k";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          mergeBookmarkRow(rs.getString(1), merged);
        }
      }
    }
  }

  private static void mergeBookmarkRow(String rawKey, Map<String, MutableEntry> merged) {
    if (rawKey == null || rawKey.isBlank()) {
      return;
    }
    int sep = rawKey.indexOf(':');
    if (sep > 0 && sep < rawKey.length() - 1) {
      String category = rawKey.substring(0, sep);
      String id = rawKey.substring(sep + 1);
      MutableEntry entry =
          merged.computeIfAbsent(rawKey, ignored -> new MutableEntry(rawKey, category, id));
      entry.bookmarked = true;
      return;
    }
    MutableEntry legacyMatch = findUniqueById(merged, rawKey);
    if (legacyMatch != null) {
      legacyMatch.bookmarked = true;
      return;
    }
    MutableEntry entry =
        merged.computeIfAbsent(rawKey, ignored -> new MutableEntry(rawKey, "", rawKey));
    entry.bookmarked = true;
  }

  private static MutableEntry findUniqueById(Map<String, MutableEntry> merged, String id) {
    MutableEntry found = null;
    for (MutableEntry candidate : merged.values()) {
      if (!candidate.collectionId.equals(id)) {
        continue;
      }
      if (found != null) {
        return null;
      }
      found = candidate;
    }
    return found;
  }
}
