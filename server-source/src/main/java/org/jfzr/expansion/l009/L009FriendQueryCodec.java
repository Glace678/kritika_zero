/* 【模块职责】为好友总览(0x07F6)、申请列表(0x54EF)与黑名单(0x5D87)提供原生二进制数组编解码与 Apple 微秒换算。
 * 【上游入口与下游输出】L009FriendQueryHandler 与 L009BlockListPartialPusher 调用；输出符合 AllM::Net::StreamWriter 的二进制包体。
 * 【线程模型与不变量】无状态纯函数；所有容器严格写入 ContainerPayload 头与元素 type16，LastUpdateDate 统一为 Apple 微秒。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更字段顺序前核对 native_structured_schema.xml 与 p12_s2c_catalog.tsv，并运行 L009FriendQueriesAndPushTest。
 */

package org.jfzr.expansion.l009;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
import org.jfzr.feature.P12SocialService.SocialPresenceLookup;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.social.community.FriendQueries.BlockingRecord;
import org.jfzr.social.community.FriendQueries.FriendApplyRecord;
import org.jfzr.social.community.FriendQueries.FriendRecord;

/**
 * Binary wire codec for L009 friend query replies (0x07F6, 0x54EF, 0x5D87) and shared struct items.
 */
public final class L009FriendQueryCodec {
  public static final int OP_S2C_FRIEND_INFOS = 0x07F6;
  public static final int OP_S2C_FRIEND_APPLY_INFOS = 0x54EF;
  public static final int OP_S2C_BLOCKING_LIST = 0x5D87;

  public static final int TYPE_FRIEND_INFO = 17610;
  public static final int TYPE_FRIEND_APPLY_INFO = 17668;
  public static final int TYPE_BLOCKING_INFO = 25601;
  public static final int TYPE_RANK_INFO = 30264;

  public static final int ARRAY_ITEM_HEADER_BYTES = 4;
  public static final int FRIEND_INFOS_OUTER_BYTES = 44;
  public static final int FRIEND_APPLY_INFOS_OUTER_BYTES = 20;
  public static final int BLOCKING_LIST_OUTER_BYTES = 12;

  private static final int FRIEND_INFO_FIXED_BYTES = 75;
  private static final int FRIEND_APPLY_FIXED_BYTES = 41;
  private static final int BLOCKING_INFO_FIXED_BYTES = 20;

  public static final int TAG_FRIENDS = OpcodeHash.hash16("Friends");
  public static final int TAG_MY_RANK_INFO = OpcodeHash.hash16("MyRankInfo");
  public static final int TAG_SENT_REQUESTS = OpcodeHash.hash16("SentRequests");
  public static final int TAG_RECEIVED_REQUESTS = OpcodeHash.hash16("ReceivedRequests");
  public static final int TAG_BLOCKING_LISTS = OpcodeHash.hash16("BlockingLists");
  public static final int TAG_LAST_UPDATE_DATE = OpcodeHash.hash16("LastUpdateDate");
  public static final int TAG_PRESENT_SEND_DATETIME = OpcodeHash.hash16("PresentSendDateTime");
  public static final int TAG_DELETED_DATETIME = OpcodeHash.hash16("DeletedDateTime");

  /** Microseconds between 1400-01-01T00:00:00Z (Apple::DateTime epoch) and 1970-01-01T00:00:00Z. */
  public static final long APPLE_EPOCH_OFFSET_MICROS =
      ChronoUnit.MICROS.between(
          LocalDateTime.of(1400, 1, 1, 0, 0),
          LocalDateTime.of(1970, 1, 1, 0, 0));

  private L009FriendQueryCodec() {}

  public record DecodedFriendEntry(
      long oidPlayer,
      String characterName,
      String channelId,
      String channelName,
      String currentStageId,
      String className,
      String memo,
      int level,
      boolean online,
      boolean inParty,
      long rankValue1,
      long rankValue2,
      long lastUpdateDateMicros,
      int pvpGradeNumber,
      long oidPresentSend,
      long presentSendDateTimeMicros,
      long oidPresentReceive,
      boolean overcome) {}

  public record DecodedRankInfo(long rankValue1, long rankValue2, long lastUpdateDateMicros) {}

  public record DecodedFriendInfos(
      int result, List<DecodedFriendEntry> friends, DecodedRankInfo myRankInfo) {}

  public record DecodedApplyEntry(
      long oidApply,
      long oidAccount,
      long oidPlayer,
      String characterName,
      String className,
      int level,
      boolean overcome,
      long deletedDateTimeMicros) {}

  public record DecodedFriendApplyInfos(
      int result, List<DecodedApplyEntry> sentRequests, List<DecodedApplyEntry> receivedRequests) {}

  public record DecodedBlockingEntry(
      long oidBlock,
      long oidPlayer,
      String characterName,
      String className,
      int level,
      String memo) {}

  public record DecodedBlockingList(int result, List<DecodedBlockingEntry> blockingLists) {}

  public static long toAppleMicros(long epochMs) {
    if (epochMs <= 0L) {
      return 0L;
    }
    return epochMs * 1000L + APPLE_EPOCH_OFFSET_MICROS;
  }

  public static byte[] encodeFriendInfoItem(
      FriendRecord friend, Optional<OnlineCharacterPresence> live) {
    PacketWriter writer = new PacketWriter();
    writer.u64(friend.characterId());
    writer.bytes(L009FriendQuotaAndFrameGuard.encodeSafeWstr(safe(friend.characterName())));
    writer.bytes(
        L009FriendQuotaAndFrameGuard.encodeSafeWstr(
            live.map(OnlineCharacterPresence::channelId).orElse("")));
    writer.bytes(
        L009FriendQuotaAndFrameGuard.encodeSafeWstr(
            live.map(OnlineCharacterPresence::channelName).orElse("")));
    writer.bytes(
        L009FriendQuotaAndFrameGuard.encodeSafeWstr(
            live.map(OnlineCharacterPresence::currentStageId).orElse("")));
    writer.bytes(L009FriendQuotaAndFrameGuard.encodeSafeWstr(safe(friend.className())));
    writer.bytes(L009FriendQuotaAndFrameGuard.encodeSafeWstr(safe(friend.memo())));
    writer.u32(friend.level());
    writer.u8(live.isPresent() ? 1 : 0);
    writer.u8(live.map(OnlineCharacterPresence::inParty).orElse(false) ? 1 : 0);
    // 数据源缺口：FriendLedger 暂未持久化 RankValue1/2 与好友赠礼 OID/时间，保持明确零值不伪造数据。
    writer.u64(0L);
    writer.u64(0L);
    writeDateTime(writer, TAG_LAST_UPDATE_DATE, toAppleMicros(friend.updatedAt()));
    writer.u32(live.map(OnlineCharacterPresence::pvpGradeNumber).orElse(0));
    writer.u64(0L);
    writeDateTime(writer, TAG_PRESENT_SEND_DATETIME, 0L);
    writer.u64(0L);
    writer.u8(0);
    return writer.toByteArray();
  }

  public static byte[] encodeFriendApplyItem(FriendApplyRecord item) {
    PacketWriter writer = new PacketWriter();
    writer.u64(item.oidApply());
    writer.u64(item.accountId());
    writer.u64(item.characterId());
    writer.bytes(L009FriendQuotaAndFrameGuard.encodeSafeWstr(safe(item.characterName())));
    writer.bytes(L009FriendQuotaAndFrameGuard.encodeSafeWstr(safe(item.className())));
    writer.u32(item.level());
    writer.u8(0);
    writeDateTime(writer, TAG_DELETED_DATETIME, 0L);
    return writer.toByteArray();
  }

  public static byte[] encodeBlockingItem(BlockingRecord item) {
    PacketWriter writer = new PacketWriter();
    writer.u64(item.oidBlock());
    writer.u64(item.characterId());
    writer.bytes(L009FriendQuotaAndFrameGuard.encodeSafeWstr(safe(item.characterName())));
    writer.bytes(L009FriendQuotaAndFrameGuard.encodeSafeWstr(safe(item.className())));
    writer.u32(item.level());
    writer.bytes(L009FriendQuotaAndFrameGuard.encodeSafeWstr(safe(item.memo())));
    return writer.toByteArray();
  }

  public static int estimateFriendInfoItemBytes(
      FriendRecord friend, Optional<OnlineCharacterPresence> live) {
    return FRIEND_INFO_FIXED_BYTES
        + L009FriendQuotaAndFrameGuard.estimateWstrBytes(safe(friend.characterName()))
        + L009FriendQuotaAndFrameGuard.estimateWstrBytes(
            live.map(OnlineCharacterPresence::channelId).orElse(""))
        + L009FriendQuotaAndFrameGuard.estimateWstrBytes(
            live.map(OnlineCharacterPresence::channelName).orElse(""))
        + L009FriendQuotaAndFrameGuard.estimateWstrBytes(
            live.map(OnlineCharacterPresence::currentStageId).orElse(""))
        + L009FriendQuotaAndFrameGuard.estimateWstrBytes(safe(friend.className()))
        + L009FriendQuotaAndFrameGuard.estimateWstrBytes(safe(friend.memo()));
  }

  public static int estimateFriendInfoArrayEntryBytes(
      FriendRecord friend, Optional<OnlineCharacterPresence> live) {
    return ARRAY_ITEM_HEADER_BYTES + estimateFriendInfoItemBytes(friend, live);
  }

  public static int estimateFriendApplyItemBytes(FriendApplyRecord item) {
    return FRIEND_APPLY_FIXED_BYTES
        + L009FriendQuotaAndFrameGuard.estimateWstrBytes(safe(item.characterName()))
        + L009FriendQuotaAndFrameGuard.estimateWstrBytes(safe(item.className()));
  }

  public static int estimateFriendApplyArrayEntryBytes(FriendApplyRecord item) {
    return ARRAY_ITEM_HEADER_BYTES + estimateFriendApplyItemBytes(item);
  }

  public static int estimateBlockingItemBytes(BlockingRecord item) {
    return BLOCKING_INFO_FIXED_BYTES
        + L009FriendQuotaAndFrameGuard.estimateWstrBytes(safe(item.characterName()))
        + L009FriendQuotaAndFrameGuard.estimateWstrBytes(safe(item.className()))
        + L009FriendQuotaAndFrameGuard.estimateWstrBytes(safe(item.memo()));
  }

  public static int estimateBlockingArrayEntryBytes(BlockingRecord item) {
    return ARRAY_ITEM_HEADER_BYTES + estimateBlockingItemBytes(item);
  }

  public static String truncateUtf16Safely(String value, int maxCodeUnits) {
    String text = safe(value);
    int limit = Math.max(0, Math.min(maxCodeUnits, L009FriendQuotaAndFrameGuard.MAX_WSTR_CODE_UNITS - 1));
    if (text.length() <= limit) {
      return text;
    }
    int cut = limit;
    if (cut > 0 && Character.isHighSurrogate(text.charAt(cut - 1))) {
      cut--;
    }
    return text.substring(0, cut);
  }

  public static ContainerPayload toFriendContainerPayload(
      List<FriendRecord> friends, SocialPresenceLookup presence) {
    List<byte[]> items = new ArrayList<>(friends.size());
    for (FriendRecord friend : friends) {
      Optional<OnlineCharacterPresence> live =
          presence == null ? Optional.empty() : presence.findOnlineCharacter(friend.characterId());
      items.add(encodeFriendInfoItem(friend, live));
    }
    return ContainerPayload.arrayOf(items, TYPE_FRIEND_INFO);
  }

  public static ContainerPayload toApplyContainerPayload(List<FriendApplyRecord> applies) {
    List<byte[]> items = new ArrayList<>(applies.size());
    for (FriendApplyRecord item : applies) {
      items.add(encodeFriendApplyItem(item));
    }
    return ContainerPayload.arrayOf(items, TYPE_FRIEND_APPLY_INFO);
  }

  public static ContainerPayload toBlockingContainerPayload(List<BlockingRecord> blocking) {
    List<byte[]> items = new ArrayList<>(blocking.size());
    for (BlockingRecord item : blocking) {
      items.add(encodeBlockingItem(item));
    }
    return ContainerPayload.arrayOf(items, TYPE_BLOCKING_INFO);
  }

  public static Packet encodeFriendInfos(
      int result,
      List<FriendRecord> friends,
      SocialPresenceLookup presence,
      long myRankUpdatedAtMs) {
    ContainerPayload payload = toFriendContainerPayload(friends, presence);
    PacketWriter writer = new PacketWriter();
    writer.u32(result);
    writeArrayContainer(writer, TAG_FRIENDS, payload);
    writer.u16(TAG_MY_RANK_INFO).u16(TYPE_RANK_INFO);
    // 数据源缺口：MyRankInfo.RankValue1/2 在 FriendLedger 无独立持久化来源，保持零值。
    writer.u64(0L);
    writer.u64(0L);
    writeDateTime(writer, TAG_LAST_UPDATE_DATE, toAppleMicros(myRankUpdatedAtMs));
    return new Packet(OP_S2C_FRIEND_INFOS, writer.toByteArray());
  }

  public static Packet encodeFriendApplyInfos(
      int result, List<FriendApplyRecord> sent, List<FriendApplyRecord> received) {
    PacketWriter writer = new PacketWriter();
    writer.u32(result);
    writeArrayContainer(writer, TAG_SENT_REQUESTS, toApplyContainerPayload(sent));
    writeArrayContainer(writer, TAG_RECEIVED_REQUESTS, toApplyContainerPayload(received));
    return new Packet(OP_S2C_FRIEND_APPLY_INFOS, writer.toByteArray());
  }

  public static Packet encodeBlockingList(int result, List<BlockingRecord> blocking) {
    PacketWriter writer = new PacketWriter();
    writer.u32(result);
    writeArrayContainer(writer, TAG_BLOCKING_LISTS, toBlockingContainerPayload(blocking));
    return new Packet(OP_S2C_BLOCKING_LIST, writer.toByteArray());
  }

  public static DecodedFriendInfos decodeFriendInfos(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int result = (int) reader.u32();
    int count = readArrayHeader(reader, TAG_FRIENDS);
    List<DecodedFriendEntry> friends = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      expectItemHeader(reader, i, TYPE_FRIEND_INFO);
      friends.add(readFriendEntry(reader));
    }
    expectPair(reader, TAG_MY_RANK_INFO, TYPE_RANK_INFO, "MyRankInfo");
    long rank1 = reader.u64();
    long rank2 = reader.u64();
    long rankUpdated = readDateTime(reader, TAG_LAST_UPDATE_DATE);
    requireEnd(reader, OP_S2C_FRIEND_INFOS);
    return new DecodedFriendInfos(
        result, List.copyOf(friends), new DecodedRankInfo(rank1, rank2, rankUpdated));
  }

  public static DecodedFriendApplyInfos decodeFriendApplyInfos(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int result = (int) reader.u32();
    List<DecodedApplyEntry> sent = readApplyArray(reader, TAG_SENT_REQUESTS);
    List<DecodedApplyEntry> received = readApplyArray(reader, TAG_RECEIVED_REQUESTS);
    requireEnd(reader, OP_S2C_FRIEND_APPLY_INFOS);
    return new DecodedFriendApplyInfos(result, sent, received);
  }

  public static DecodedBlockingList decodeBlockingList(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int result = (int) reader.u32();
    int count = readArrayHeader(reader, TAG_BLOCKING_LISTS);
    List<DecodedBlockingEntry> entries = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      expectItemHeader(reader, i, TYPE_BLOCKING_INFO);
      entries.add(readBlockingEntry(reader));
    }
    requireEnd(reader, OP_S2C_BLOCKING_LIST);
    return new DecodedBlockingList(result, List.copyOf(entries));
  }

  public static DecodedBlockingEntry readBlockingEntry(PacketReader reader) {
    return new DecodedBlockingEntry(
        reader.u64(),
        reader.u64(),
        readWideString(reader),
        readWideString(reader),
        (int) reader.u32(),
        readWideString(reader));
  }

  public static String readWideString(PacketReader reader) {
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

  private static void writeArrayContainer(
      PacketWriter writer, int fieldTag, ContainerPayload payload) {
    writer.u16(fieldTag).u16(P12BinaryWireCodec.ARRAY_TYPE_TAG);
    List<byte[]> items = payload.arrayItems();
    writer.u32(items.size());
    for (int i = 0; i < items.size(); i++) {
      if (payload.elemType16() > 0) {
        writer.u16(P12BinaryWireCodec.itemTag16(i)).u16(payload.elemType16());
      }
      writer.bytes(items.get(i));
    }
  }

  private static void writeDateTime(PacketWriter writer, int tag16, long appleMicros) {
    writer.u16(tag16).u16(P12BinaryWireCodec.DATETIME_TYPE_TAG).u64(appleMicros);
  }

  private static long readDateTime(PacketReader reader, int expectedTag) {
    expectPair(reader, expectedTag, P12BinaryWireCodec.DATETIME_TYPE_TAG, "date_time");
    return reader.u64();
  }

  private static int readArrayHeader(PacketReader reader, int expectedTag) {
    expectPair(reader, expectedTag, P12BinaryWireCodec.ARRAY_TYPE_TAG, "array");
    return (int) reader.u32();
  }

  private static void expectItemHeader(PacketReader reader, int index, int expectedType) {
    expectPair(reader, P12BinaryWireCodec.itemTag16(index), expectedType, "item_" + index);
  }

  private static void expectPair(
      PacketReader reader, int expectedTag, int expectedType, String label) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != expectedType) {
      throw new IllegalArgumentException(
          "Header mismatch for " + label + ": got " + actualTag + ":" + actualType);
    }
  }

  private static DecodedFriendEntry readFriendEntry(PacketReader reader) {
    return new DecodedFriendEntry(
        reader.u64(),
        readWideString(reader),
        readWideString(reader),
        readWideString(reader),
        readWideString(reader),
        readWideString(reader),
        readWideString(reader),
        (int) reader.u32(),
        reader.u8() == 1,
        reader.u8() == 1,
        reader.u64(),
        reader.u64(),
        readDateTime(reader, TAG_LAST_UPDATE_DATE),
        (int) reader.u32(),
        reader.u64(),
        readDateTime(reader, TAG_PRESENT_SEND_DATETIME),
        reader.u64(),
        reader.u8() == 1);
  }

  private static List<DecodedApplyEntry> readApplyArray(PacketReader reader, int fieldTag) {
    int count = readArrayHeader(reader, fieldTag);
    List<DecodedApplyEntry> entries = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      expectItemHeader(reader, i, TYPE_FRIEND_APPLY_INFO);
      entries.add(new DecodedApplyEntry(
          reader.u64(),
          reader.u64(),
          reader.u64(),
          readWideString(reader),
          readWideString(reader),
          (int) reader.u32(),
          reader.u8() == 1,
          readDateTime(reader, TAG_DELETED_DATETIME)));
    }
    return List.copyOf(entries);
  }

  private static void requireEnd(PacketReader reader, int opcode) {
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread bytes remaining=" + reader.remaining() + " op=0x" + Integer.toHexString(opcode));
    }
  }

  private static String safe(String value) {
    return value == null ? "" : value;
  }
}
