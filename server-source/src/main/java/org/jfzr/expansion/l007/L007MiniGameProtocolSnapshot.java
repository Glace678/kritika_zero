// 【模块职责】构造并校验 L007 组队小游戏每日次数快照、0x52B8 结算奖励包与 0xE230 跨日重置帧。
// 【上游入口与下游输出】对齐主线 UTC 00:00 日边界，只读查询 SQLite minigame_player/minigame_match 并复用 P12BinaryWireCodec 与 NativeStructuredCodec。
// 【线程模型与不变量】优先以 SQLite 领奖记录为权威来源（内存 ConcurrentHashMap 仅作无 DB 单测兜底）；0x52B8 默认安全空数组兼容原生客户端。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更线格式、SQL 统计口径或切日逻辑后运行 L007MiniGameModesAndSnapshotTest。
package org.jfzr.expansion.l007;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.ChestGrant;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.MatchSettlement;
import org.jfzr.expansion.l007.L007MiniGameEasterEggSettler.PlayerSettlement;
import org.jfzr.expansion.l007.L007MiniGameModeCatalog.ModeConfig;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PartyMiniGameBroadcaster;

public final class L007MiniGameProtocolSnapshot {
  public static final long UTC_DAY_MS = 86_400_000L;
  public static final boolean DEFAULT_EXPERIMENTAL_END_REWARD_LAYOUT = false;
  public static final int S2C_END = PartyMiniGameBroadcaster.S2C_END; // 0x52B8 (21176)
  public static final int S2C_RESET = 0xE230; // 57904
  public static final int COUNT_INFO_LIST_FIELD_TAG =
      OpcodeHash.hash16("PartyMiniGameCountInfoList"); // 28044
  public static final int END_REWARD_LIST_FIELD_TAG =
      OpcodeHash.hash16("PlayerEndRewardInfoList"); // 59577
  public static final int PLAYER_END_REWARD_TYPE16 =
      OpcodeHash.hash16("Apple::Protocol::FromServer::PartyMiniGameSystem::End::PlayerEndRewardInfo");

  public record PlayerEndRewardEntry(
      int rank,
      int actorSerial,
      String playerName,
      int finalScore,
      long rewardGold,
      int activityPoints,
      boolean perfectFinish,
      String easterEggChestItemId,
      int easterEggChestCount) {}

  public record DecodedEndPayload(int endType, List<PlayerEndRewardEntry> rewards) {}

  public static final class DailyCountLedger {
    private final P12WaveStateDao dao;
    private final ConcurrentHashMap<Integer, CharacterDayBucket> buckets = new ConcurrentHashMap<>();

    private record CharacterDayBucket(LocalDate businessDay, Map<Integer, Integer> countsByHash) {}

    public DailyCountLedger() {
      this(null);
    }

    public DailyCountLedger(P12WaveStateDao dao) {
      this.dao = dao;
    }

    public int recordPlay(int characterId, int modeHash, long nowMs) {
      if (characterId <= 0) {
        throw new IllegalArgumentException("characterId must be positive: " + characterId);
      }
      LocalDate today = businessDayOf(nowMs);
      int[] updatedCount = new int[1];
      buckets.compute(
          characterId,
          (ignored, existing) -> {
            Map<Integer, Integer> nextMap = new LinkedHashMap<>();
            if (existing != null && today.equals(existing.businessDay())) {
              nextMap.putAll(existing.countsByHash());
            }
            int nextVal = nextMap.getOrDefault(modeHash, 0) + 1;
            nextMap.put(modeHash, nextVal);
            updatedCount[0] = nextVal;
            return new CharacterDayBucket(today, Collections.unmodifiableMap(nextMap));
          });
      return updatedCount[0];
    }

    public Map<Integer, Integer> queryCounts(int characterId, long nowMs) {
      if (dao != null) {
        return queryDailyCountsFromDb(dao, characterId, nowMs);
      }
      LocalDate today = businessDayOf(nowMs);
      CharacterDayBucket bucket = buckets.get(characterId);
      if (bucket == null || !today.equals(bucket.businessDay())) {
        return Map.of();
      }
      return bucket.countsByHash();
    }

    public int queryTotalPlays(int characterId, long nowMs) {
      int total = 0;
      for (int count : queryCounts(characterId, nowMs).values()) {
        total += count;
      }
      return total;
    }

    public Optional<Packet> pollCrossDayReset(long previousMs, long nowMs) {
      if (!crossedBusinessDay(previousMs, nowMs)) {
        return Optional.empty();
      }
      LocalDate today = businessDayOf(nowMs);
      buckets.entrySet().removeIf(entry -> !today.equals(entry.getValue().businessDay()));
      return Optional.of(encodeResetPacket(L007MiniGameModeCatalog.allModeHashes()));
    }
  }

  private L007MiniGameProtocolSnapshot() {}

  public static long dayStartMillis(long nowMillis) {
    return nowMillis - Math.floorMod(nowMillis, UTC_DAY_MS);
  }

  public static LocalDate businessDayOf(long nowMs) {
    return LocalDate.ofEpochDay(Math.floorDiv(nowMs, UTC_DAY_MS));
  }

  public static long businessDayStartMs(long nowMs) {
    return dayStartMillis(nowMs);
  }

  public static boolean crossedBusinessDay(long previousMs, long currentMs) {
    return dayStartMillis(previousMs) != dayStartMillis(currentMs);
  }

  public static Map<Integer, Integer> queryDailyCountsFromDb(
      P12WaveStateDao dao, int characterId, long nowMs) {
    if (dao == null || characterId <= 0) {
      return Map.of();
    }
    return dao.runRead(conn -> queryDailyCountsFromDb(conn, characterId, nowMs));
  }

  public static Map<Integer, Integer> queryDailyCountsFromDb(
      Connection conn, int characterId, long nowMs) throws SQLException {
    if (conn == null || characterId <= 0) {
      return Map.of();
    }
    long dayStartMs = dayStartMillis(nowMs);
    long dayEndMs = dayStartMs + UTC_DAY_MS;
    Map<Integer, Integer> byModeType =
        L007EscrowGateQueries.queryDailyCountsByModeType(conn, characterId, dayStartMs, dayEndMs);
    if (byModeType.isEmpty()) {
      return Map.of();
    }
    Map<Integer, Integer> byModeHash = new LinkedHashMap<>(byModeType.size() * 2);
    for (Map.Entry<Integer, Integer> entry : byModeType.entrySet()) {
      int modeHash =
          L007MiniGameModeCatalog.findByModeType(entry.getKey())
              .map(ModeConfig::modeHash)
              .orElse(entry.getKey());
      byModeHash.merge(modeHash, Math.max(0, entry.getValue()), Integer::sum);
    }
    return Collections.unmodifiableMap(byModeHash);
  }

  public static int queryDailyTotalPlaysFromDb(P12WaveStateDao dao, int characterId, long nowMs) {
    int total = 0;
    for (int count : queryDailyCountsFromDb(dao, characterId, nowMs).values()) {
      total += count;
    }
    return total;
  }

  public static List<Map<String, Object>> toDynamicSnapshotEntries(
      Map<Integer, Integer> countsByModeHash) {
    if (countsByModeHash == null || countsByModeHash.isEmpty()) {
      return List.of();
    }
    List<Map<String, Object>> entries = new ArrayList<>(countsByModeHash.size());
    for (Map.Entry<Integer, Integer> entry : countsByModeHash.entrySet()) {
      Map<String, Object> pair = new LinkedHashMap<>(4);
      pair.put("Key", entry.getKey());
      pair.put("Value", Math.max(0, entry.getValue()));
      entries.add(Collections.unmodifiableMap(pair));
    }
    return List.copyOf(entries);
  }

  public static byte[] encodePartyMiniGameCountInfoList(Map<Integer, Integer> countsByModeHash) {
    PacketWriter writer = new PacketWriter();
    writer.u16(COUNT_INFO_LIST_FIELD_TAG).u16(P12BinaryWireCodec.MAP_TYPE_TAG);
    if (countsByModeHash == null || countsByModeHash.isEmpty()) {
      writer.u32(0L);
      return writer.toByteArray();
    }
    writer.u32(countsByModeHash.size());
    for (Map.Entry<Integer, Integer> entry : countsByModeHash.entrySet()) {
      writer.u32(Integer.toUnsignedLong(entry.getKey()));
      writer.u32(Math.max(0, entry.getValue()));
    }
    return writer.toByteArray();
  }

  public static Map<Integer, Integer> decodePartyMiniGameCountInfoList(byte[] payload) {
    PacketReader reader = new PacketReader(payload);
    int fieldTag = reader.u16();
    int typeTag = reader.u16();
    if (fieldTag != COUNT_INFO_LIST_FIELD_TAG || typeTag != P12BinaryWireCodec.MAP_TYPE_TAG) {
      throw new IllegalArgumentException(
          "PartyMiniGameCountInfoList header mismatch: tag=" + fieldTag + ", type=" + typeTag);
    }
    long count = reader.u32();
    if (count > 65535L) {
      throw new IllegalArgumentException("Invalid PartyMiniGameCountInfoList count: " + count);
    }
    Map<Integer, Integer> result = new LinkedHashMap<>((int) count * 2);
    for (int i = 0; i < count; i++) {
      int modeHash = (int) reader.u32();
      int playCount = (int) reader.u32();
      result.put(modeHash, playCount);
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread PartyMiniGameCountInfoList bytes: " + reader.remaining());
    }
    return Collections.unmodifiableMap(result);
  }

  public static Packet encodeEndPacket(int endType, MatchSettlement settlement) {
    return encodeEndPacket(endType, settlement, DEFAULT_EXPERIMENTAL_END_REWARD_LAYOUT);
  }

  public static Packet encodeEndPacket(
      int endType, MatchSettlement settlement, boolean experimentalRewardLayout) {
    if (settlement == null) {
      throw new IllegalArgumentException("MatchSettlement must not be null");
    }
    if (!experimentalRewardLayout) {
      return PartyMiniGameBroadcaster.encodeEnd(endType);
    }
    List<PlayerEndRewardEntry> entries = new ArrayList<>(settlement.rankings().size());
    for (PlayerSettlement row : settlement.rankings()) {
      ChestGrant primaryChest =
          row.easterEggChests().isEmpty() ? null : row.easterEggChests().getFirst();
      String chestId = primaryChest == null ? "" : primaryChest.itemId();
      int chestCount = primaryChest == null ? 0 : primaryChest.count();
      entries.add(
          new PlayerEndRewardEntry(
              row.rank(),
              row.actorSerial(),
              row.playerName(),
              row.finalScore(),
              row.rewardGold(),
              row.activityPoints(),
              row.perfectFinish(),
              chestId,
              chestCount));
    }
    return encodeEndEntries(endType, entries, true);
  }

  public static Packet encodeEndEntries(int endType, List<PlayerEndRewardEntry> entries) {
    return encodeEndEntries(endType, entries, DEFAULT_EXPERIMENTAL_END_REWARD_LAYOUT);
  }

  public static Packet encodeEndEntries(
      int endType, List<PlayerEndRewardEntry> entries, boolean experimentalRewardLayout) {
    if (!experimentalRewardLayout) {
      return PartyMiniGameBroadcaster.encodeEnd(endType);
    }
    List<byte[]> encodedItems = new ArrayList<>(entries == null ? 0 : entries.size());
    if (entries != null) {
      for (PlayerEndRewardEntry entry : entries) {
        encodedItems.add(encodeEndRewardEntry(entry));
      }
    }
    Map<String, Object> fields = new LinkedHashMap<>(4);
    fields.put("EndType", endType);
    fields.put(
        "PlayerEndRewardInfoList",
        ContainerPayload.arrayOf(encodedItems, PLAYER_END_REWARD_TYPE16));
    return P12BinaryWireCodec.encodeS2c(S2C_END, fields);
  }

  public static DecodedEndPayload decodeEndPacket(Packet packet) {
    if (packet == null || packet.opcode() != S2C_END) {
      throw new IllegalArgumentException("Expected 0x52B8 End packet");
    }
    PacketReader reader = new PacketReader(packet.body());
    int endType = (int) reader.u32();
    int fieldTag = reader.u16();
    int typeTag = reader.u16();
    if (fieldTag != END_REWARD_LIST_FIELD_TAG || typeTag != P12BinaryWireCodec.ARRAY_TYPE_TAG) {
      throw new IllegalArgumentException(
          "PlayerEndRewardInfoList header mismatch: tag=" + fieldTag + ", type=" + typeTag);
    }
    long count = reader.u32();
    if (count > 65535L) {
      throw new IllegalArgumentException("Invalid PlayerEndRewardInfoList count: " + count);
    }
    List<PlayerEndRewardEntry> entries = new ArrayList<>((int) count);
    for (int i = 0; i < count; i++) {
      entries.add(decodeEndRewardEntry(reader, i));
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("Unread 0x52B8 End bytes: " + reader.remaining());
    }
    return new DecodedEndPayload(endType, List.copyOf(entries));
  }

  public static Packet encodeResetPacket(List<Integer> miniGameHashes) {
    List<Map<String, Object>> hashItems = new ArrayList<>();
    if (miniGameHashes != null) {
      for (Integer hash : miniGameHashes) {
        if (hash != null) {
          hashItems.add(Map.of("Value", Integer.toUnsignedLong(hash)));
        }
      }
    }
    byte[] body = NativeStructuredCodec.encode(S2C_RESET, Map.of("MiniGameHashes", hashItems));
    return new Packet(S2C_RESET, body);
  }

  @SuppressWarnings("unchecked")
  public static List<Integer> decodeResetPacket(Packet packet) {
    if (packet == null || packet.opcode() != S2C_RESET) {
      throw new IllegalArgumentException("Expected 0xE230 Reset packet");
    }
    NativeWireCodec.Decoded decoded = NativeStructuredCodec.decode(S2C_RESET, packet.body());
    Object rawList = decoded.values().get("MiniGameHashes");
    if (!(rawList instanceof List<?> items)) {
      throw new IllegalArgumentException("Missing MiniGameHashes list in 0xE230 Reset");
    }
    List<Integer> hashes = new ArrayList<>(items.size());
    for (Object item : items) {
      if (!(item instanceof Map<?, ?> entry) || !(entry.get("Value") instanceof Number number)) {
        throw new IllegalArgumentException("Invalid MiniGameHashes element in 0xE230 Reset");
      }
      hashes.add(number.intValue());
    }
    return List.copyOf(hashes);
  }

  private static byte[] encodeEndRewardEntry(PlayerEndRewardEntry entry) {
    String playerName = entry.playerName() == null ? "" : entry.playerName();
    String chestItemId = entry.easterEggChestItemId() == null ? "" : entry.easterEggChestItemId();
    return new PacketWriter()
        .u32(entry.rank())
        .u32(entry.actorSerial())
        .bytes(RoleListBuilder.wstr(playerName))
        .u32(entry.finalScore())
        .u64(entry.rewardGold())
        .u32(entry.activityPoints())
        .u8(entry.perfectFinish() ? 1 : 0)
        .bytes(RoleListBuilder.wstr(chestItemId))
        .u32(entry.easterEggChestCount())
        .toByteArray();
  }

  private static PlayerEndRewardEntry decodeEndRewardEntry(PacketReader reader, int index) {
    int itemTag = reader.u16();
    int elemType = reader.u16();
    if (itemTag != P12BinaryWireCodec.itemTag16(index) || elemType != PLAYER_END_REWARD_TYPE16) {
      throw new IllegalArgumentException("PlayerEndRewardInfo item header mismatch at " + index);
    }
    int rank = (int) reader.u32();
    int actorSerial = (int) reader.u32();
    String playerName = readWideString(reader);
    int finalScore = (int) reader.u32();
    long rewardGold = reader.u64();
    int activityPoints = (int) reader.u32();
    int perfectRaw = reader.u8();
    if (perfectRaw > 1) {
      throw new IllegalArgumentException("Invalid perfectFinish bool byte: " + perfectRaw);
    }
    String chestItemId = readWideString(reader);
    int chestCount = (int) reader.u32();
    return new PlayerEndRewardEntry(
        rank,
        actorSerial,
        playerName,
        finalScore,
        rewardGold,
        activityPoints,
        perfectRaw == 1,
        chestItemId,
        chestCount);
  }

  private static String readWideString(PacketReader reader) {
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
}
