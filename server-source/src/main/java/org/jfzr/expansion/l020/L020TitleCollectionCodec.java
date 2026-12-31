/* 【模块职责】逐字节编解码 6 条成就称号与图鉴 S2C 协议，字段顺序与标签严格对齐 p12_s2c_catalog.tsv。
 * 【上游入口与下游输出】SocialBadgePushDispatcher 与 L020SessionBadgeCoalescer 调用编码，单测校验双向往返。
 * 【线程模型与不变量】无状态纯函数；所有 wstring 采用 UTF-16LE 含零终止码元计数，u32 校验无符号边界。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整字段顺序或容器标签后运行 L020TitleCollectionPushTest 与 build.py。
 */

package org.jfzr.expansion.l020;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

/**
 * Byte-exact S2C wire codec for the 6 L020 title and collection opcodes defined in
 * {@code p12_s2c_catalog.tsv}.
 */
public final class L020TitleCollectionCodec {
  public static final int OP_COMPLETE_TITLE_SUB_GROUP = 0x297C; // 10620
  public static final int OP_CHANGE_TITLE_SUB_GROUP_STEP_REWARD = 0xE4FA; // 58618
  public static final int OP_PARTIAL_LIST_PLAYERS_ACTIVE_TITLES = 0xEC12; // 60434
  public static final int OP_SYNC_ITEM_COLLECTION_INFO = 0x9FB5; // 40885
  public static final int OP_SYNC_APPEARANCE_CHANGE_COLLECTION_INFO = 0xE093; // 57491
  public static final int OP_SUMMON_NPC_COLLECT_COUNTS_CHANGED = 0xA9EC; // 43500

  public static final int TAG_TITLES_MAP = 50588;
  public static final int TAG_ITEM_COLLECTION_LIST_MAP = 46418;
  public static final int TAG_TRANSFORM_COLLECTION_ARRAY = 1133;
  public static final int TAG_VEHICLE_COLLECTION_ARRAY = 33869;

  public static final int TYPE_ARRAY = P12BinaryWireCodec.ARRAY_TYPE_TAG; // 14652
  public static final int TYPE_MAP = P12BinaryWireCodec.MAP_TYPE_TAG; // 52878

  private static final long MAX_U32 = 0xFFFFFFFFL;
  private static final int MAX_CONTAINER_ITEMS = 65535;

  public static final Set<Integer> ALLOWED_OPCODES =
      Set.of(
          OP_COMPLETE_TITLE_SUB_GROUP,
          OP_CHANGE_TITLE_SUB_GROUP_STEP_REWARD,
          OP_PARTIAL_LIST_PLAYERS_ACTIVE_TITLES,
          OP_SYNC_ITEM_COLLECTION_INFO,
          OP_SYNC_APPEARANCE_CHANGE_COLLECTION_INFO,
          OP_SUMMON_NPC_COLLECT_COUNTS_CHANGED);

  private L020TitleCollectionCodec() {}

  public record CompleteTitleSubGroupMsg(String subGroupId) {
    public CompleteTitleSubGroupMsg {
      subGroupId = nonNull(subGroupId);
    }
  }

  public record ChangeTitleSubGroupStepRewardMsg(String subGroupId, long newStep) {
    public ChangeTitleSubGroupStepRewardMsg {
      subGroupId = nonNull(subGroupId);
      requireU32(newStep, "NewStep");
    }
  }

  public record PartialListPlayersActiveTitlesMsg(
      String accountId,
      String playerId,
      String groupId,
      Map<String, String> titles) {
    public PartialListPlayersActiveTitlesMsg {
      accountId = nonNull(accountId);
      playerId = nonNull(playerId);
      groupId = nonNull(groupId);
      titles = copyStringMap(titles);
    }
  }

  public record SyncItemCollectionInfoMsg(Map<String, Long> itemCollectionList) {
    public SyncItemCollectionInfoMsg {
      itemCollectionList = copyU32Map(itemCollectionList);
    }
  }

  public record SyncAppearanceChangeCollectionInfoMsg(
      List<String> transformCollection, List<String> vehicleCollection) {
    public SyncAppearanceChangeCollectionInfoMsg {
      transformCollection = copyStringList(transformCollection);
      vehicleCollection = copyStringList(vehicleCollection);
    }
  }

  public record SummonNpcCollectCountsChangedMsg(String npcId, long count) {
    public SummonNpcCollectCountsChangedMsg {
      npcId = nonNull(npcId);
      requireU32(count, "Count");
    }
  }

  public static boolean isL020Opcode(int opcode) {
    return ALLOWED_OPCODES.contains(opcode);
  }

  // 1) 0x297C (10620) TitleSystem::CompleteTitleSubGroup: SubGroupId|wstring|0|0
  public static Packet encodeCompleteTitleSubGroup(String subGroupId) {
    PacketWriter writer = new PacketWriter();
    writeWstr(writer, nonNull(subGroupId));
    return new Packet(OP_COMPLETE_TITLE_SUB_GROUP, writer.toByteArray());
  }

  public static CompleteTitleSubGroupMsg decodeCompleteTitleSubGroup(byte[] body) {
    PacketReader reader = new PacketReader(body);
    String subGroupId = readWstr(reader);
    requireEnd(reader, OP_COMPLETE_TITLE_SUB_GROUP);
    return new CompleteTitleSubGroupMsg(subGroupId);
  }

  // 2) 0xE4FA (58618) TitleSystem::ChangeTitleSubGroupStepReward: SubGroupId|wstring|0|0;NewStep|u32|0|0
  public static Packet encodeChangeTitleSubGroupStepReward(String subGroupId, long newStep) {
    requireU32(newStep, "NewStep");
    PacketWriter writer = new PacketWriter();
    writeWstr(writer, nonNull(subGroupId));
    writer.u32(newStep);
    return new Packet(OP_CHANGE_TITLE_SUB_GROUP_STEP_REWARD, writer.toByteArray());
  }

  public static ChangeTitleSubGroupStepRewardMsg decodeChangeTitleSubGroupStepReward(byte[] body) {
    PacketReader reader = new PacketReader(body);
    String subGroupId = readWstr(reader);
    long newStep = reader.u32();
    requireEnd(reader, OP_CHANGE_TITLE_SUB_GROUP_STEP_REWARD);
    return new ChangeTitleSubGroupStepRewardMsg(subGroupId, newStep);
  }

  // 3) 0xEC12 (60434) (Root)::PartialListPlayersActiveTitles:
  //    AccountId|wstring|0|0;PlayerId|wstring|0|0;GroupId|wstring|0|0;Titles|map|50588|52878
  public static Packet encodePartialListPlayersActiveTitles(
      String accountId, String playerId, String groupId, Map<String, String> titles) {
    Map<String, String> safeTitles = copyStringMap(titles);
    PacketWriter writer = new PacketWriter();
    writeWstr(writer, nonNull(accountId));
    writeWstr(writer, nonNull(playerId));
    writeWstr(writer, nonNull(groupId));
    writer.u16(TAG_TITLES_MAP).u16(TYPE_MAP).u32(safeTitles.size());
    for (Map.Entry<String, String> entry : safeTitles.entrySet()) {
      writeWstr(writer, entry.getKey());
      writeWstr(writer, entry.getValue());
    }
    return new Packet(OP_PARTIAL_LIST_PLAYERS_ACTIVE_TITLES, writer.toByteArray());
  }

  public static PartialListPlayersActiveTitlesMsg decodePartialListPlayersActiveTitles(byte[] body) {
    PacketReader reader = new PacketReader(body);
    String accountId = readWstr(reader);
    String playerId = readWstr(reader);
    String groupId = readWstr(reader);
    int count = readContainerCount(reader, TAG_TITLES_MAP, TYPE_MAP);
    LinkedHashMap<String, String> titles = new LinkedHashMap<>(count * 2);
    for (int i = 0; i < count; i++) {
      String key = readWstr(reader);
      String value = readWstr(reader);
      titles.put(key, value);
    }
    requireEnd(reader, OP_PARTIAL_LIST_PLAYERS_ACTIVE_TITLES);
    return new PartialListPlayersActiveTitlesMsg(accountId, playerId, groupId, titles);
  }

  // 4) 0x9FB5 (40885) CollectionSystem::SyncItemCollectionInfo: ItemCollectionList|map|46418|52878
  public static Packet encodeSyncItemCollectionInfo(Map<String, Long> itemCollectionList) {
    Map<String, Long> safeItems = copyU32Map(itemCollectionList);
    PacketWriter writer = new PacketWriter();
    writer.u16(TAG_ITEM_COLLECTION_LIST_MAP).u16(TYPE_MAP).u32(safeItems.size());
    for (Map.Entry<String, Long> entry : safeItems.entrySet()) {
      writeWstr(writer, entry.getKey());
      writer.u32(entry.getValue());
    }
    return new Packet(OP_SYNC_ITEM_COLLECTION_INFO, writer.toByteArray());
  }

  public static SyncItemCollectionInfoMsg decodeSyncItemCollectionInfo(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int count = readContainerCount(reader, TAG_ITEM_COLLECTION_LIST_MAP, TYPE_MAP);
    LinkedHashMap<String, Long> items = new LinkedHashMap<>(count * 2);
    for (int i = 0; i < count; i++) {
      String key = readWstr(reader);
      long value = reader.u32();
      items.put(key, value);
    }
    requireEnd(reader, OP_SYNC_ITEM_COLLECTION_INFO);
    return new SyncItemCollectionInfoMsg(items);
  }

  // 5) 0xE093 (57491) CollectionSystem::SyncAppearanceChangeCollectionInfo:
  //    TransformCollection|array|1133|14652;VehicleCollection|array|33869|14652
  public static Packet encodeSyncAppearanceChangeCollectionInfo(
      List<String> transformCollection, List<String> vehicleCollection) {
    List<String> safeTransforms = copyStringList(transformCollection);
    List<String> safeVehicles = copyStringList(vehicleCollection);
    PacketWriter writer = new PacketWriter();
    writeWstrArray(writer, TAG_TRANSFORM_COLLECTION_ARRAY, safeTransforms);
    writeWstrArray(writer, TAG_VEHICLE_COLLECTION_ARRAY, safeVehicles);
    return new Packet(OP_SYNC_APPEARANCE_CHANGE_COLLECTION_INFO, writer.toByteArray());
  }

  public static SyncAppearanceChangeCollectionInfoMsg decodeSyncAppearanceChangeCollectionInfo(
      byte[] body) {
    PacketReader reader = new PacketReader(body);
    List<String> transforms = readWstrArray(reader, TAG_TRANSFORM_COLLECTION_ARRAY);
    List<String> vehicles = readWstrArray(reader, TAG_VEHICLE_COLLECTION_ARRAY);
    requireEnd(reader, OP_SYNC_APPEARANCE_CHANGE_COLLECTION_INFO);
    return new SyncAppearanceChangeCollectionInfoMsg(transforms, vehicles);
  }

  // 6) 0xA9EC (43500) CollectionSystem::SummonNpcCollectCountsChanged: NpcId|wstring|0|0;Count|u32|0|0
  public static Packet encodeSummonNpcCollectCountsChanged(String npcId, long count) {
    requireU32(count, "Count");
    PacketWriter writer = new PacketWriter();
    writeWstr(writer, nonNull(npcId));
    writer.u32(count);
    return new Packet(OP_SUMMON_NPC_COLLECT_COUNTS_CHANGED, writer.toByteArray());
  }

  public static SummonNpcCollectCountsChangedMsg decodeSummonNpcCollectCountsChanged(byte[] body) {
    PacketReader reader = new PacketReader(body);
    String npcId = readWstr(reader);
    long count = reader.u32();
    requireEnd(reader, OP_SUMMON_NPC_COLLECT_COUNTS_CHANGED);
    return new SummonNpcCollectCountsChangedMsg(npcId, count);
  }

  private static void writeWstr(PacketWriter writer, String text) {
    writer.bytes(RoleListBuilder.wstr(text));
  }

  private static String readWstr(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wide string length: " + codeUnits);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      throw new IllegalArgumentException("Unterminated wide string");
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void writeWstrArray(PacketWriter writer, int tag16, List<String> items) {
    writer.u16(tag16).u16(TYPE_ARRAY).u32(items.size());
    for (String item : items) {
      writeWstr(writer, item);
    }
  }

  private static List<String> readWstrArray(PacketReader reader, int expectedTag16) {
    int count = readContainerCount(reader, expectedTag16, TYPE_ARRAY);
    List<String> items = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      items.add(readWstr(reader));
    }
    return List.copyOf(items);
  }

  private static int readContainerCount(PacketReader reader, int expectedTag16, int expectedType16) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag16 || actualType != expectedType16) {
      throw new IllegalArgumentException(
          "Container header mismatch: tag=" + actualTag + " type=" + actualType);
    }
    long count = reader.u32();
    if (count < 0L || count > MAX_CONTAINER_ITEMS) {
      throw new IllegalArgumentException("Container count out of bounds: " + count);
    }
    return (int) count;
  }

  private static void requireEnd(PacketReader reader, int opcode) {
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread trailing bytes=" + reader.remaining() + " opcode=" + opcode);
    }
  }

  private static void requireU32(long value, String fieldName) {
    if (value < 0L || value > MAX_U32) {
      throw new IllegalArgumentException(fieldName + " out of u32 range: " + value);
    }
  }

  private static String nonNull(String value) {
    return value == null ? "" : value;
  }

  private static Map<String, String> copyStringMap(Map<String, String> source) {
    if (source == null || source.isEmpty()) {
      return Map.of();
    }
    LinkedHashMap<String, String> copy = new LinkedHashMap<>(source.size() * 2);
    for (Map.Entry<String, String> entry : source.entrySet()) {
      String key = Objects.requireNonNull(entry.getKey(), "Map key must not be null");
      copy.put(key, nonNull(entry.getValue()));
    }
    return java.util.Collections.unmodifiableMap(copy);
  }

  private static Map<String, Long> copyU32Map(Map<String, Long> source) {
    if (source == null || source.isEmpty()) {
      return Map.of();
    }
    LinkedHashMap<String, Long> copy = new LinkedHashMap<>(source.size() * 2);
    for (Map.Entry<String, Long> entry : source.entrySet()) {
      String key = Objects.requireNonNull(entry.getKey(), "Map key must not be null");
      long value = Objects.requireNonNull(entry.getValue(), "Map value must not be null");
      requireU32(value, "ItemCollectionList[" + key + "]");
      copy.put(key, value);
    }
    return java.util.Collections.unmodifiableMap(copy);
  }

  private static List<String> copyStringList(List<String> source) {
    if (source == null || source.isEmpty()) {
      return List.of();
    }
    List<String> copy = new ArrayList<>(source.size());
    for (String item : source) {
      copy.add(nonNull(item));
    }
    return List.copyOf(copy);
  }
}
