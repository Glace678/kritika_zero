// 【模块职责】按 0x9FB5 (40885) 统一 map<wstring,u32> 状态位掩码编码/解码图鉴登记与收藏标记，并约束单包体积。
// 【上下游】只读 p4_account_collection 与 p9_book；输出与 L020TitleCollectionCodec 逐字节兼容的 S2C 0x9FB5 帧。
// 【线程模型与不变量】无状态只读编码；确定性排序、往返零字节偏差，每个分片包体严格不超过 maxPacketBytes。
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
  public static final int FLAG_REGISTERED = 0x1;
  public static final int FLAG_BOOKMARKED = 0x2;
  public static final int DEFAULT_MAX_PACKET_BYTES = 32768;
  private static final int MAP_HEADER_BYTES = 8; // u16 fieldTag + u16 typeTag + u32 count
  private static final int STATUS_MASK_BYTES = 4; // u32 bitmask (bit0=registered, bit1=bookmarked)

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
          key, cleanCategory, cleanId, OpcodeHash.hash(cleanId), registered, bookmarked);
    }

    public long statusMask() {
      return toStatusMask(registered, bookmarked);
    }
  }

  private L013SyncItemCollectionCodec() {}

  public static long toStatusMask(boolean registered, boolean bookmarked) {
    long mask = 0L;
    if (registered) {
      mask |= FLAG_REGISTERED;
    }
    if (bookmarked) {
      mask |= FLAG_BOOKMARKED;
    }
    return mask;
  }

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

  public static List<Packet> buildPackets(Database db, long accountId) throws SQLException {
    return buildPackets(db, accountId, DEFAULT_MAX_PACKET_BYTES);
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
    List<ItemCollectionEntry> sorted = sortEntries(entries);
    List<Map.Entry<byte[], byte[]>> wireEntries = new ArrayList<>(sorted.size());
    for (ItemCollectionEntry entry : sorted) {
      wireEntries.add(serializeEntry(entry));
    }
    Packet packet =
        P12BinaryWireCodec.encodeS2c(
            OPCODE, Map.of("ItemCollectionList", ContainerPayload.mapOf(wireEntries)));
    if (packet.bodyLength() > maxPacketBytes) {
      throw new IllegalArgumentException(
          "0x9FB5 packet size " + packet.bodyLength() + " exceeds limit " + maxPacketBytes);
    }
    return packet;
  }

  public static List<Packet> encodeChunked(List<ItemCollectionEntry> entries) {
    return encodeChunked(entries, DEFAULT_MAX_PACKET_BYTES);
  }

  public static List<Packet> encodeChunked(List<ItemCollectionEntry> entries, int maxPacketBytes) {
    Objects.requireNonNull(entries, "entries");
    validateMaxPacketBytes(maxPacketBytes);
    if (entries.isEmpty()) {
      return List.of(encode(List.of(), maxPacketBytes));
    }
    List<ItemCollectionEntry> sorted = sortEntries(entries);
    List<Packet> packets = new ArrayList<>();
    List<ItemCollectionEntry> current = new ArrayList<>();
    int currentBytes = MAP_HEADER_BYTES;
    for (ItemCollectionEntry entry : sorted) {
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
      out.add(readEntry(reader));
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread trailing bytes in 0x9FB5 payload: " + reader.remaining());
    }
    return List.copyOf(out);
  }

  private static List<ItemCollectionEntry> sortEntries(List<ItemCollectionEntry> entries) {
    List<ItemCollectionEntry> sorted = new ArrayList<>(entries.size());
    for (ItemCollectionEntry entry : entries) {
      sorted.add(Objects.requireNonNull(entry, "entry"));
    }
    sorted.sort(Comparator.comparing(ItemCollectionEntry::storageKey));
    return sorted;
  }

  private static ItemCollectionEntry readEntry(PacketReader reader) {
    String storageKey = QuestCodec.readString(reader);
    long statusMask = reader.u32();
    boolean registered = (statusMask & FLAG_REGISTERED) != 0L;
    boolean bookmarked = (statusMask & FLAG_BOOKMARKED) != 0L;
    String category = "";
    String collectionId = storageKey;
    int sep = storageKey.indexOf(':');
    if (sep > 0 && sep < storageKey.length() - 1) {
      category = storageKey.substring(0, sep);
      collectionId = storageKey.substring(sep + 1);
    }
    return new ItemCollectionEntry(
        storageKey, category, collectionId, OpcodeHash.hash(collectionId), registered, bookmarked);
  }

  private static Map.Entry<byte[], byte[]> serializeEntry(ItemCollectionEntry entry) {
    byte[] keyBytes = RoleListBuilder.wstr(entry.storageKey());
    byte[] valueBytes = new PacketWriter().u32(entry.statusMask()).toByteArray();
    return new AbstractMap.SimpleImmutableEntry<>(keyBytes, valueBytes);
  }

  private static int encodedEntryBytes(ItemCollectionEntry entry) {
    return RoleListBuilder.wstr(entry.storageKey()).length + STATUS_MASK_BYTES;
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
          storageKey, category, collectionId, OpcodeHash.hash(collectionId), registered, bookmarked);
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
