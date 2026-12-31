/* 【模块职责】按 p12_s2c_catalog.tsv:L10 协议将黑名单记录分片编码为 0x3BF5 (PartialListBlockRequestInfo) 并推送。
 * 【上游入口与下游输出】登录初始化或黑名单变更时调用；使用 ContainerPayload.mapOf 与 P12BinaryWireCodec 编码并经 P12SocialService 推送。
 * 【线程模型与不变量】无状态纯函数加只读数据库读取；默认每片 50 条避免单包超限，推送器未就绪或离线角色安全跳过。
 * 【安全修改指南（供人类与轻量 AI 阅读）】核对 15349 (0x3BF5) 目录字段与 map 元素布局后运行 L009FriendQueriesAndPushTest。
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
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.FriendLedger;
import org.jfzr.social.community.FriendQueries.BlockingRecord;

/**
 * Chunked S2C pusher for 0x3BF5 (15349) {@code PartialListBlockRequestInfo}.
 */
public final class L009BlockListPartialPusher {
  public static final int OP_S2C_PARTIAL_LIST_BLOCK_REQUEST_INFO = 0x3BF5;
  public static final int DEFAULT_CHUNK_SIZE = 50;
  public static final int TAG_BLOCK_REQUEST = 9986;
  public static final int TYPE_BLOCK_REQUEST = 54829;
  public static final int TAG_LIST_MAP = 36095;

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
    int headerBytes = estimateChunkHeaderBytes(accountId, playerId);
    int maxEntryBudget = L009FriendQuotaAndFrameGuard.MAX_OUTBOUND_FRAME_BYTES - headerBytes;
    if (maxEntryBudget <= 0) {
      throw new IllegalArgumentException(
          "0x3BF5 header exceeds outbound frame budget: " + headerBytes);
    }
    int targetEntryBudget =
        Math.min(
            maxEntryBudget,
            Math.max(
                1, L009FriendQuotaAndFrameGuard.DEFAULT_SAFE_FRAME_PAYLOAD_BYTES - headerBytes));
    List<Packet> chunks = new ArrayList<>();
    List<BlockingRecord> currentSlice = new ArrayList<>(Math.min(chunkSize, blockingRecords.size()));
    int currentBytes = 0;
    for (BlockingRecord record : blockingRecords) {
      int entryBytes = estimateBlockingMapEntryBytes(record);
      if (entryBytes > maxEntryBudget) {
        throw new IllegalArgumentException(
            "single 0x3BF5 entry exceeds outbound frame budget: "
                + entryBytes
                + " > "
                + maxEntryBudget);
      }
      boolean exceedsCount = currentSlice.size() >= chunkSize;
      boolean exceedsBytes = currentBytes + entryBytes > targetEntryBudget;
      if (!currentSlice.isEmpty() && (exceedsCount || exceedsBytes)) {
        chunks.add(encodeChunk(accountId, playerId, currentSlice));
        currentSlice.clear();
        currentBytes = 0;
      }
      currentSlice.add(record);
      currentBytes += entryBytes;
    }
    if (!currentSlice.isEmpty()) {
      chunks.add(encodeChunk(accountId, playerId, currentSlice));
    }
    return List.copyOf(chunks);
  }

  private static int estimateChunkHeaderBytes(String accountId, String playerId) {
    return L009FriendQuotaAndFrameGuard.estimateWstrBytes(accountId)
        + L009FriendQuotaAndFrameGuard.estimateWstrBytes(playerId)
        + 12;
  }

  private static int estimateBlockingMapEntryBytes(BlockingRecord item) {
    int keyBytes = L009FriendQuotaAndFrameGuard.estimateWstrBytes(item.characterName());
    int valueBytes =
        8
            + 8
            + L009FriendQuotaAndFrameGuard.estimateWstrBytes(item.characterName())
            + L009FriendQuotaAndFrameGuard.estimateWstrBytes(item.className())
            + 4
            + L009FriendQuotaAndFrameGuard.estimateWstrBytes(item.memo());
    return keyBytes + 4 + valueBytes;
  }

  public static Packet encodeChunk(
      String accountId, String playerId, List<BlockingRecord> slice) {
    List<Map.Entry<byte[], byte[]>> mapEntries = new ArrayList<>(slice.size());
    for (BlockingRecord item : slice) {
      byte[] key = RoleListBuilder.wstr(item.characterName() == null ? "" : item.characterName());
      byte[] value = L009FriendQueryCodec.encodeBlockingItem(item);
      mapEntries.add(Map.entry(key, value));
    }
    ContainerPayload mapPayload =
        ContainerPayload.mapOf(mapEntries, 0, L009FriendQueryCodec.TYPE_BLOCKING_INFO);
    Map<String, Object> overrides = new LinkedHashMap<>();
    overrides.put("AccountId", accountId == null ? "" : accountId);
    overrides.put("PlayerId", playerId == null ? "" : playerId);
    overrides.put("List", mapPayload);
    return P12BinaryWireCodec.encodeS2c(OP_S2C_PARTIAL_LIST_BLOCK_REQUEST_INFO, overrides);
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
