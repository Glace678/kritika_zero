/* 【模块职责】按 p12_s2c_catalog.tsv:L10 协议将黑名单记录按条数与 65,529B 字节预算分片编码为 0x3BF5 (PartialListBlockRequestInfo) 并推送。
 * 【上游入口与下游输出】登录初始化或黑名单变更时调用；使用 ContainerPayload.mapOf 与 P12BinaryWireCodec 编码并经 P12SocialService 推送。
 * 【线程模型与不变量】无状态纯函数加只读数据库读取；单片条数上限 50 且受 60,000B 安全预算/65,529B 硬上限约束，推送器未就绪或离线角色安全跳过。
 * 【安全修改指南（供人类与轻量 AI 阅读）】核对 15349 (0x3BF5) 目录字段与 map 元素布局后运行 L009FriendQueriesAndPushTest 与 L009FrameBudgetAndCodecTest。
 */

package org.jfzr.expansion.l009;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l009.L009FriendQueryCodec.DecodedBlockingEntry;
import org.jfzr.feature.P12SocialService;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.FriendLedger;
import org.jfzr.social.community.FriendQueries.BlockingRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Chunked S2C pusher for 0x3BF5 (15349) {@code PartialListBlockRequestInfo}.
 */
public final class L009BlockListPartialPusher {
  public static final int OP_S2C_PARTIAL_LIST_BLOCK_REQUEST_INFO = 0x3BF5;
  public static final int DEFAULT_CHUNK_SIZE = 50;
  public static final int TAG_BLOCK_REQUEST = 9986;
  public static final int TYPE_BLOCK_REQUEST = 54829;
  public static final int TAG_LIST_MAP = 36095;

  private static final int OUTER_FIXED_HEADER_BYTES = 12;
  private static final int MAP_VALUE_HEADER_BYTES = 4;
  private static final Logger log = LoggerFactory.getLogger(L009BlockListPartialPusher.class);

  private L009BlockListPartialPusher() {}

  public record DecodedBlockListChunk(
      String accountId,
      String playerId,
      Map<String, DecodedBlockingEntry> entries) {}

  private record BlockListOwnerSnapshot(
      CommunityIdentity actor, List<BlockingRecord> blocking) {}

  public static int pushAllForCharacter(P12WaveStateDao dao, Session session) {
    return pushAllForCharacter(dao, session, DEFAULT_CHUNK_SIZE);
  }

  public static int pushAllForCharacter(P12WaveStateDao dao, Session session, int chunkSize) {
    if (!L009FriendQueryHandler.isEnabled() || dao == null || session == null) {
      return 0;
    }
    BlockListOwnerSnapshot snapshot =
        dao.runRead(
            conn -> {
              CommunityIdentity actor = CommunityIdentity.owner(conn, session);
              List<BlockingRecord> blocking = FriendLedger.listBlocking(conn, actor.characterId());
              return new BlockListOwnerSnapshot(actor, blocking);
            });
    return pushChunks(
        snapshot.actor().characterId(),
        snapshot.actor().login(),
        snapshot.actor().name(),
        snapshot.blocking(),
        chunkSize);
  }

  public static int pushChunks(
      int targetCharacterId,
      String accountId,
      String playerId,
      List<BlockingRecord> blockingRecords) {
    return pushChunks(targetCharacterId, accountId, playerId, blockingRecords, DEFAULT_CHUNK_SIZE);
  }

  public static int pushChunks(
      int targetCharacterId,
      String accountId,
      String playerId,
      List<BlockingRecord> blockingRecords,
      int chunkSize) {
    if (!L009FriendQueryHandler.isEnabled()
        || targetCharacterId <= 0
        || blockingRecords == null
        || blockingRecords.isEmpty()) {
      return 0;
    }
    List<Packet> packets = encodeChunks(accountId, playerId, blockingRecords, chunkSize);
    for (Packet packet : packets) {
      P12SocialService.socialPacketPusher()
          .pushToCharacter(targetCharacterId, OP_S2C_PARTIAL_LIST_BLOCK_REQUEST_INFO, packet.body());
    }
    return packets.size();
  }

  public static int estimateChunkHeaderBytes(String accountId, String playerId) {
    return L009FriendQuotaAndFrameGuard.estimateWstrBytes(safe(accountId))
        + L009FriendQuotaAndFrameGuard.estimateWstrBytes(safe(playerId))
        + OUTER_FIXED_HEADER_BYTES;
  }

  public static int estimateMapEntryBytes(BlockingRecord item) {
    return L009FriendQuotaAndFrameGuard.estimateWstrBytes(safe(item.characterName()))
        + MAP_VALUE_HEADER_BYTES
        + L009FriendQueryCodec.estimateBlockingItemBytes(item);
  }

  public static List<Packet> encodeChunks(
      String accountId,
      String playerId,
      List<BlockingRecord> blockingRecords,
      int chunkSize) {
    if (chunkSize <= 0) {
      throw new IllegalArgumentException("chunkSize must be positive: " + chunkSize);
    }
    if (blockingRecords == null || blockingRecords.isEmpty()) {
      return List.of();
    }
    String safeAccountId = validateHeaderWstr(accountId, "AccountId");
    String safePlayerId = validateHeaderWstr(playerId, "PlayerId");
    int payloadBudget = resolvePayloadBudget(safeAccountId, safePlayerId);
    List<Packet> chunks = new ArrayList<>();
    List<BlockingRecord> currentSlice = new ArrayList<>(Math.min(chunkSize, blockingRecords.size()));
    int currentBytes = 0;
    for (BlockingRecord rawItem : blockingRecords) {
      BlockingRecord item = fitRecordWithinBudget(rawItem, payloadBudget);
      if (item == null) {
        continue;
      }
      int entryBytes = estimateMapEntryBytes(item);
      if (!currentSlice.isEmpty()
          && (currentSlice.size() >= chunkSize || currentBytes + entryBytes > payloadBudget)) {
        chunks.add(encodeChunk(safeAccountId, safePlayerId, currentSlice));
        currentSlice.clear();
        currentBytes = 0;
      }
      currentSlice.add(item);
      currentBytes += entryBytes;
    }
    if (!currentSlice.isEmpty()) {
      chunks.add(encodeChunk(safeAccountId, safePlayerId, currentSlice));
    }
    return List.copyOf(chunks);
  }

  public static Packet encodeChunk(
      String accountId, String playerId, List<BlockingRecord> slice) {
    String safeAccountId = validateHeaderWstr(accountId, "AccountId");
    String safePlayerId = validateHeaderWstr(playerId, "PlayerId");
    List<Map.Entry<byte[], byte[]>> mapEntries = new ArrayList<>(slice.size());
    for (BlockingRecord item : slice) {
      byte[] key = L009FriendQuotaAndFrameGuard.encodeSafeWstr(safe(item.characterName()));
      byte[] value = L009FriendQueryCodec.encodeBlockingItem(item);
      mapEntries.add(Map.entry(key, value));
    }
    ContainerPayload mapPayload =
        ContainerPayload.mapOf(mapEntries, 0, L009FriendQueryCodec.TYPE_BLOCKING_INFO);
    Map<String, Object> overrides = new LinkedHashMap<>();
    overrides.put("AccountId", safeAccountId);
    overrides.put("PlayerId", safePlayerId);
    overrides.put("List", mapPayload);
    return P12BinaryWireCodec.encodeS2c(OP_S2C_PARTIAL_LIST_BLOCK_REQUEST_INFO, overrides);
  }

  private static int resolvePayloadBudget(String accountId, String playerId) {
    int headerBytes = estimateChunkHeaderBytes(accountId, playerId);
    int safeBudget = L009FriendQuotaAndFrameGuard.DEFAULT_SAFE_FRAME_PAYLOAD_BYTES - headerBytes;
    if (safeBudget > 0) {
      return safeBudget;
    }
    int hardBudget = L009FriendQuotaAndFrameGuard.MAX_OUTBOUND_FRAME_BYTES - headerBytes;
    if (hardBudget > 0) {
      log.warn(
          "[l009] 0x3BF5 headerBytes={} exceeds safe target, falling back to hardBudget={}",
          headerBytes,
          hardBudget);
      return hardBudget;
    }
    throw new IllegalArgumentException(
        "0x3BF5 header exceeds outbound frame budget: headerBytes=" + headerBytes);
  }

  private static BlockingRecord fitRecordWithinBudget(BlockingRecord item, int payloadBudget) {
    int entryBytes = estimateMapEntryBytes(item);
    if (entryBytes <= payloadBudget) {
      return item;
    }
    String originalMemo = safe(item.memo());
    int nonMemoBytes = entryBytes - L009FriendQuotaAndFrameGuard.estimateWstrBytes(originalMemo);
    int maxMemoWireBytes = payloadBudget - nonMemoBytes;
    if (maxMemoWireBytes < 4) {
      log.warn(
          "[l009] skipping oversized 0x3BF5 blocking entry charId={} nonMemoBytes={} budget={}",
          item.characterId(),
          nonMemoBytes,
          payloadBudget);
      return null;
    }
    int maxMemoUnits = (maxMemoWireBytes - 4) / 2;
    String trimmedMemo = L009FriendQueryCodec.truncateUtf16Safely(originalMemo, maxMemoUnits);
    log.warn(
        "[l009] truncated oversized 0x3BF5 blocking memo charId={} from {} to {} units (budget={})",
        item.characterId(),
        originalMemo.length(),
        trimmedMemo.length(),
        payloadBudget);
    return new BlockingRecord(
        item.oidBlock(),
        item.characterId(),
        item.characterName(),
        item.className(),
        item.level(),
        trimmedMemo,
        item.updatedAt());
  }

  private static String validateHeaderWstr(String value, String fieldName) {
    String text = safe(value);
    if (text.length() + 1 > L009FriendQuotaAndFrameGuard.MAX_WSTR_CODE_UNITS) {
      throw new IllegalArgumentException(
          "0x3BF5 " + fieldName + " exceeds u16 wstr limit: " + (text.length() + 1));
    }
    return text;
  }

  private static String safe(String value) {
    return value == null ? "" : value;
  }

  public static DecodedBlockListChunk decodeChunk(byte[] body) {
    PacketReader reader = new PacketReader(body);
    String accountId = L009FriendQueryCodec.readWideString(reader);
    String playerId = L009FriendQueryCodec.readWideString(reader);
    expectHeader(reader, TAG_BLOCK_REQUEST, TYPE_BLOCK_REQUEST, "BlockRequest");
    expectHeader(reader, TAG_LIST_MAP, P12BinaryWireCodec.MAP_TYPE_TAG, "List");
    int count = (int) reader.u32();
    Map<String, DecodedBlockingEntry> entries = new LinkedHashMap<>(count * 2);
    for (int i = 0; i < count; i++) {
      String key = L009FriendQueryCodec.readWideString(reader);
      expectHeader(
          reader,
          P12BinaryWireCodec.mapValueTag16(i),
          L009FriendQueryCodec.TYPE_BLOCKING_INFO,
          "item_second_" + i);
      DecodedBlockingEntry value = L009FriendQueryCodec.readBlockingEntry(reader);
      entries.put(key, value);
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread 0x3BF5 bytes remaining=" + reader.remaining());
    }
    return new DecodedBlockListChunk(accountId, playerId, Map.copyOf(entries));
  }

  private static void expectHeader(
      PacketReader reader, int expectedTag, int expectedType, String label) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != expectedType) {
      throw new IllegalArgumentException(
          "0x3BF5 header mismatch for " + label + ": got " + actualTag + ":" + actualType);
    }
  }
}
