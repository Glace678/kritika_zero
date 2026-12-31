/* 【模块职责】逐字节编解码 6 条成就称号与图鉴 S2C 协议，对齐 L013 0x9FB5 与 Apple::Title 布局。
 * 【上游入口与下游输出】SocialBadgePushDispatcher 与 L020SessionBadgeCoalescer 调用编码，单测校验金标与往返。
 * 【线程模型与不变量】无状态纯函数；严格校验宽串无 NUL/超长、u32 范围、容器上限与 32KB 分片边界。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整字段顺序或容器标签后运行 L020TitleCollectionPushTest 与 build.py。
 */

package org.jfzr.expansion.l020;

import static org.jfzr.expansion.l020.L020AppleTitleWire.copyCollectionList;
import static org.jfzr.expansion.l020.L020AppleTitleWire.copyEventList;
import static org.jfzr.expansion.l020.L020AppleTitleWire.copyFloatMap;
import static org.jfzr.expansion.l020.L020AppleTitleWire.copyStringList;
import static org.jfzr.expansion.l020.L020AppleTitleWire.encodeTitle;
import static org.jfzr.expansion.l020.L020AppleTitleWire.encodedItemCollectionEntryBytes;
import static org.jfzr.expansion.l020.L020AppleTitleWire.readBool;
import static org.jfzr.expansion.l020.L020AppleTitleWire.readContainerCount;
import static org.jfzr.expansion.l020.L020AppleTitleWire.readTitle;
import static org.jfzr.expansion.l020.L020AppleTitleWire.readWstr;
import static org.jfzr.expansion.l020.L020AppleTitleWire.readWstrArray;
import static org.jfzr.expansion.l020.L020AppleTitleWire.requireContainerCount;
import static org.jfzr.expansion.l020.L020AppleTitleWire.requireEnd;
import static org.jfzr.expansion.l020.L020AppleTitleWire.requireFiniteFloat;
import static org.jfzr.expansion.l020.L020AppleTitleWire.requireNonBlank;
import static org.jfzr.expansion.l020.L020AppleTitleWire.requireNonNullString;
import static org.jfzr.expansion.l020.L020AppleTitleWire.requireU32;
import static org.jfzr.expansion.l020.L020AppleTitleWire.serializeItemCollectionEntry;
import static org.jfzr.expansion.l020.L020AppleTitleWire.writeWstr;
import static org.jfzr.expansion.l020.L020AppleTitleWire.writeWstrArray;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.expansion.l013.L013SyncItemCollectionCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;

/**
 * Byte-exact S2C wire codec for the 6 L020 title and collection opcodes defined in
 * {@code p12_s2c_catalog.tsv}, aligned with L013 {@code Apple::ItemCollectionInfo} and
 * {@code Apple::Title}.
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
  public static final int VALUE_TYPE_TAG_ITEM_COLLECTION_INFO =
      L013SyncItemCollectionCodec.VALUE_TYPE_TAG; // 41342
  public static final int VALUE_TYPE_TAG_TITLE = L020AppleTitleWire.TYPE_TITLE;

  public static final int DEFAULT_MAX_PACKET_BYTES =
      L013SyncItemCollectionCodec.DEFAULT_MAX_PACKET_BYTES; // 32768
  public static final int MAX_CONTAINER_ITEMS = L020AppleTitleWire.MAX_CONTAINER_ITEMS; // 65535
  public static final int MAX_WIRE_STRING_LENGTH =
      L020AppleTitleWire.MAX_WIRE_STRING_LENGTH; // 65534

  private static final int MAP_HEADER_BYTES = 8; // u16 fieldTag + u16 typeTag + u32 count
  private static final int ENTRY_VALUE_HEADER_BYTES = 4; // u16 item_second_N + u16 valueTypeTag
  private static final int MAX_ALLOWED_PACKET_BYTES = 65500;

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
      subGroupId = requireNonBlank(subGroupId, "SubGroupId");
    }
  }

  public record ChangeTitleSubGroupStepRewardMsg(String subGroupId, long newStep) {
    public ChangeTitleSubGroupStepRewardMsg {
      subGroupId = requireNonBlank(subGroupId, "SubGroupId");
      requireU32(newStep, "NewStep");
    }
  }

  public record TitleEventOption(
      long hash,
      String skillId,
      long skillLevel,
      Map<String, Float> params,
      String parentType,
      long serial,
      boolean useInPvp,
      String abilityEffect,
      float abilityIncreaseValue) {
    public TitleEventOption {
      requireU32(hash, "Hash");
      skillId = requireNonNullString(skillId, "SkillId");
      requireU32(skillLevel, "SkillLevel");
      params = copyFloatMap(params, "Params");
      parentType = requireNonNullString(parentType, "ParentType");
      requireU32(serial, "Serial");
      abilityEffect = requireNonNullString(abilityEffect, "AbilityEffect");
      abilityIncreaseValue = requireFiniteFloat(abilityIncreaseValue, "AbilityIncreaseValue");
    }
  }

  public record TitlePeriodOption(
      Map<String, Float> status, List<TitleEventOption> eventOptions, long expirationTime) {
    public static final TitlePeriodOption EMPTY = new TitlePeriodOption(Map.of(), List.of(), 0L);

    public TitlePeriodOption {
      status = copyFloatMap(status, "PeriodOption.Status");
      eventOptions = copyEventList(eventOptions, "PeriodOption.EventOptions");
    }
  }

  public record TitleEntry(
      String titleId,
      long oidTitle,
      Map<String, Float> status,
      List<TitleEventOption> eventOptions,
      TitlePeriodOption periodOption,
      long expirationTime) {
    public TitleEntry {
      titleId = requireNonNullString(titleId, "TitleId");
      status = copyFloatMap(status, "Title.Status");
      eventOptions = copyEventList(eventOptions, "Title.EventOptions");
      periodOption = periodOption == null ? TitlePeriodOption.EMPTY : periodOption;
    }

    public static TitleEntry empty() {
      return new TitleEntry("", 0L, Map.of(), List.of(), TitlePeriodOption.EMPTY, 0L);
    }

    public static TitleEntry of(
        String titleId, long oidTitle, Map<String, Float> status, long expirationTime) {
      return new TitleEntry(
          titleId, oidTitle, status, List.of(), TitlePeriodOption.EMPTY, expirationTime);
    }
  }

  public record PartialListPlayersActiveTitlesMsg(
      String accountId, String playerId, String groupId, Map<String, TitleEntry> titles) {
    public PartialListPlayersActiveTitlesMsg {
      accountId = requireNonNullString(accountId, "AccountId");
      playerId = requireNonNullString(playerId, "PlayerId");
      groupId = requireNonNullString(groupId, "GroupId");
      titles = copyTitleMap(titles);
    }
  }

  public record ItemCollectionEntry(
      String storageKey,
      String category,
      String collectionId,
      long collectionIdHash,
      boolean registered,
      boolean bookmarked) {
    public ItemCollectionEntry {
      storageKey = requireNonNullString(storageKey, "storageKey");
      category = requireNonNullString(category, "category");
      collectionId = requireNonNullString(collectionId, "collectionId");
      requireU32(collectionIdHash, "collectionIdHash");
    }

    public static ItemCollectionEntry of(
        String category, String collectionId, boolean registered, boolean bookmarked) {
      String cleanCategory = category == null ? "" : category.trim();
      String cleanId = requireNonNullString(collectionId, "collectionId").trim();
      String key = cleanCategory.isEmpty() ? cleanId : cleanCategory + ":" + cleanId;
      return new ItemCollectionEntry(
          key, cleanCategory, cleanId, OpcodeHash.hash(cleanId), registered, bookmarked);
    }
  }

  public record SyncItemCollectionInfoMsg(List<ItemCollectionEntry> itemCollectionList) {
    public SyncItemCollectionInfoMsg {
      itemCollectionList = copyCollectionList(itemCollectionList);
    }
  }

  public record SyncAppearanceChangeCollectionInfoMsg(
      List<String> transformCollection, List<String> vehicleCollection) {
    public SyncAppearanceChangeCollectionInfoMsg {
      transformCollection = copyStringList(transformCollection, "TransformCollection");
      vehicleCollection = copyStringList(vehicleCollection, "VehicleCollection");
    }
  }

  public record SummonNpcCollectCountsChangedMsg(String npcId, long count) {
    public SummonNpcCollectCountsChangedMsg {
      npcId = requireNonNullString(npcId, "NpcId");
      requireU32(count, "Count");
    }
  }

  public static boolean isL020Opcode(int opcode) {
    return ALLOWED_OPCODES.contains(opcode);
  }

  // 1) 0x297C (10620) TitleSystem::CompleteTitleSubGroup: SubGroupId|wstring|0|0
  public static Packet encodeCompleteTitleSubGroup(String subGroupId) {
    PacketWriter writer = new PacketWriter();
    writeWstr(writer, requireNonBlank(subGroupId, "SubGroupId"));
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
    String cleanSubGroupId = requireNonBlank(subGroupId, "SubGroupId");
    requireU32(newStep, "NewStep");
    PacketWriter writer = new PacketWriter();
    writeWstr(writer, cleanSubGroupId);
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
      String accountId, String playerId, String groupId, Map<String, TitleEntry> titles) {
    Map<String, TitleEntry> safeTitles = copyTitleMap(titles);
    PacketWriter writer = new PacketWriter();
    writeWstr(writer, accountId);
    writeWstr(writer, playerId);
    writeWstr(writer, groupId);
    writer.u16(TAG_TITLES_MAP).u16(TYPE_MAP).u32(safeTitles.size());
    int index = 0;
    for (Map.Entry<String, TitleEntry> entry : safeTitles.entrySet()) {
      writeWstr(writer, entry.getKey());
      writer.u16(P12BinaryWireCodec.mapValueTag16(index)).u16(VALUE_TYPE_TAG_TITLE);
      writer.bytes(encodeTitle(entry.getValue()));
      index++;
    }
    return new Packet(OP_PARTIAL_LIST_PLAYERS_ACTIVE_TITLES, writer.toByteArray());
  }

  public static PartialListPlayersActiveTitlesMsg decodePartialListPlayersActiveTitles(byte[] body) {
    PacketReader reader = new PacketReader(body);
    String accountId = readWstr(reader);
    String playerId = readWstr(reader);
    String groupId = readWstr(reader);
    int count = readContainerCount(reader, TAG_TITLES_MAP, TYPE_MAP);
    LinkedHashMap<String, TitleEntry> titles = new LinkedHashMap<>(count * 2);
    for (int i = 0; i < count; i++) {
      String key = readWstr(reader);
      int valTag = reader.u16();
      int valType = reader.u16();
      if (valTag != P12BinaryWireCodec.mapValueTag16(i) || valType != VALUE_TYPE_TAG_TITLE) {
        throw new IllegalArgumentException(
            "Invalid 0xEC12 entry tag at index " + i + ": " + valTag + "/" + valType);
      }
      titles.put(key, readTitle(reader));
    }
    requireEnd(reader, OP_PARTIAL_LIST_PLAYERS_ACTIVE_TITLES);
    return new PartialListPlayersActiveTitlesMsg(accountId, playerId, groupId, titles);
  }

  // 4) 0x9FB5 (40885) CollectionSystem::SyncItemCollectionInfo: ItemCollectionList|map|46418|52878
  public static Packet encodeSyncItemCollectionInfo(List<ItemCollectionEntry> entries) {
    return encodeSyncItemCollectionInfo(entries, DEFAULT_MAX_PACKET_BYTES);
  }

  public static Packet encodeSyncItemCollectionInfo(
      List<ItemCollectionEntry> entries, int maxPacketBytes) {
    List<ItemCollectionEntry> safeEntries = copyCollectionList(entries);
    validateMaxPacketBytes(maxPacketBytes);
    List<Map.Entry<byte[], byte[]>> wireEntries = new ArrayList<>(safeEntries.size());
    for (ItemCollectionEntry entry : safeEntries) {
      wireEntries.add(serializeItemCollectionEntry(entry));
    }
    Packet packet =
        P12BinaryWireCodec.encodeS2c(
            OP_SYNC_ITEM_COLLECTION_INFO,
            Map.of(
                "ItemCollectionList",
                ContainerPayload.mapOf(wireEntries, 0, VALUE_TYPE_TAG_ITEM_COLLECTION_INFO)));
    if (packet.bodyLength() > maxPacketBytes) {
      throw new IllegalArgumentException(
          "0x9FB5 packet size " + packet.bodyLength() + " exceeds limit " + maxPacketBytes);
    }
    return packet;
  }

  public static List<Packet> encodeSyncItemCollectionInfoChunked(List<ItemCollectionEntry> entries) {
    return encodeSyncItemCollectionInfoChunked(entries, DEFAULT_MAX_PACKET_BYTES);
  }

  public static List<Packet> encodeSyncItemCollectionInfoChunked(
      List<ItemCollectionEntry> entries, int maxPacketBytes) {
    List<ItemCollectionEntry> safeEntries = copyCollectionList(entries);
    validateMaxPacketBytes(maxPacketBytes);
    if (safeEntries.isEmpty()) {
      return List.of(encodeSyncItemCollectionInfo(List.of(), maxPacketBytes));
    }
    List<Packet> packets = new ArrayList<>();
    List<ItemCollectionEntry> current = new ArrayList<>();
    int currentBytes = MAP_HEADER_BYTES;
    for (ItemCollectionEntry entry : safeEntries) {
      int entryBytes = encodedItemCollectionEntryBytes(entry, ENTRY_VALUE_HEADER_BYTES);
      if (MAP_HEADER_BYTES + entryBytes > maxPacketBytes) {
        throw new IllegalArgumentException(
            "Single ItemCollectionEntry exceeds maxPacketBytes: " + maxPacketBytes);
      }
      if (!current.isEmpty() && currentBytes + entryBytes > maxPacketBytes) {
        packets.add(encodeSyncItemCollectionInfo(current, maxPacketBytes));
        current.clear();
        currentBytes = MAP_HEADER_BYTES;
      }
      current.add(entry);
      currentBytes += entryBytes;
    }
    if (!current.isEmpty()) {
      packets.add(encodeSyncItemCollectionInfo(current, maxPacketBytes));
    }
    return List.copyOf(packets);
  }

  public static SyncItemCollectionInfoMsg decodeSyncItemCollectionInfo(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int count = readContainerCount(reader, TAG_ITEM_COLLECTION_LIST_MAP, TYPE_MAP);
    List<ItemCollectionEntry> items = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      String storageKey = readWstr(reader);
      int valTag = reader.u16();
      int valType = reader.u16();
      if (valTag != P12BinaryWireCodec.mapValueTag16(i)
          || valType != VALUE_TYPE_TAG_ITEM_COLLECTION_INFO) {
        throw new IllegalArgumentException(
            "Invalid 0x9FB5 entry tag at index " + i + ": " + valTag + "/" + valType);
      }
      long hash = reader.u32();
      boolean registered = readBool(reader, "registered");
      boolean bookmarked = readBool(reader, "bookmarked");
      String category = readWstr(reader);
      String collectionId = readWstr(reader);
      items.add(
          new ItemCollectionEntry(
              storageKey, category, collectionId, hash, registered, bookmarked));
    }
    requireEnd(reader, OP_SYNC_ITEM_COLLECTION_INFO);
    return new SyncItemCollectionInfoMsg(items);
  }

  // 5) 0xE093 (57491) CollectionSystem::SyncAppearanceChangeCollectionInfo:
  //    TransformCollection|array|1133|14652;VehicleCollection|array|33869|14652
  public static Packet encodeSyncAppearanceChangeCollectionInfo(
      List<String> transformCollection, List<String> vehicleCollection) {
    List<String> safeTransforms = copyStringList(transformCollection, "TransformCollection");
    List<String> safeVehicles = copyStringList(vehicleCollection, "VehicleCollection");
    PacketWriter writer = new PacketWriter();
    writeWstrArray(writer, TAG_TRANSFORM_COLLECTION_ARRAY, safeTransforms, "TransformCollection");
    writeWstrArray(writer, TAG_VEHICLE_COLLECTION_ARRAY, safeVehicles, "VehicleCollection");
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
    writeWstr(writer, npcId);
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

  static Map<String, TitleEntry> copyTitleMap(Map<String, TitleEntry> source) {
    if (source == null || source.isEmpty()) {
      return Map.of();
    }
    requireContainerCount(source.size(), "Titles");
    LinkedHashMap<String, TitleEntry> copy = new LinkedHashMap<>(source.size() * 2);
    for (Map.Entry<String, TitleEntry> entry : source.entrySet()) {
      String key = entry.getKey();
      TitleEntry value = entry.getValue();
      if (key == null || value == null) {
        throw new IllegalArgumentException("Titles map key and value must not be null");
      }
      copy.put(key, value);
    }
    return Collections.unmodifiableMap(copy);
  }

  private static void validateMaxPacketBytes(int maxPacketBytes) {
    if (maxPacketBytes < MAP_HEADER_BYTES || maxPacketBytes > MAX_ALLOWED_PACKET_BYTES) {
      throw new IllegalArgumentException("Invalid maxPacketBytes: " + maxPacketBytes);
    }
  }
}
