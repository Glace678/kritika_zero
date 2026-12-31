/* 【模块职责】提供 L004 世界 Boss 战果与非空贡献榜列表容器的显式强类型线协议编解码器。
 * 【上游入口与下游输出】配合 L004WorldBossSnapshotReader 编解码 S2C 0xA1D7 与 0xCF54，避免触发无类型容器解码异常。
 * 【线程模型与不变量】无状态纯函数编解码；严格校验字段标签、元素类型哈希、UTF-16LE 终结符与零尾部残余字节。
 * 【安全修改指南（供人类与轻量 AI 阅读）】字节布局须与 p12_wire_schemas.tsv 完全对齐；变更后运行 L004WorldBossSnapshotTest。
 */

package org.jfzr.expansion.l004;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.jfzr.expansion.l004.L004WorldBossModels.ContributionResponseView;
import org.jfzr.expansion.l004.L004WorldBossModels.GuildSnapshotEntry;
import org.jfzr.expansion.l004.L004WorldBossModels.IndividualRankEntry;
import org.jfzr.expansion.l004.L004WorldBossModels.WorldBossResultView;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

public final class L004WireCodec {
  public static final int S2C_GET_WORLD_BOSS_RESULT = 0xA1D7;
  public static final int S2C_LIST_WORLD_BOSS_CONTRIB = 0xCF54;

  public static final int PLAYER_RANK_ARRAY_TAG16 = 36591;
  public static final int GUILD_RANK_ARRAY_TAG16 = 41314;

  public static final int WB_INDIV_RANK_ELEM_TYPE16 =
      OpcodeHash.hash16("Apple::WorldBossIndividualRankInfo");
  public static final int WB_GUILD_RANK_ELEM_TYPE16 =
      OpcodeHash.hash16("Apple::WorldBossGuildRankInfo");

  private static final int FINISH_DATA_TAG16 = 51999;
  private static final int FINISH_DATA_TYPE16 = 1221;
  private static final int PLAYER_STRUCT_TAG16 = 22370;
  private static final int PLAYER_STRUCT_TYPE16 = 41688;
  private static final int UPDATE_TIME_TAG16 = 61304;
  private static final int INDIV_STRUCT_TAG16 = 10074;
  private static final int GUILD_STRUCT_TAG16 = 60245;
  private static final int RANK_SUMMARY_TYPE16 = 50329;
  private static final int MAX_CONTAINER_ELEMENTS = 65535;

  private L004WireCodec() {}

  public static ContainerPayload toIndividualContainerPayload(List<IndividualRankEntry> rows) {
    if (rows == null || rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (IndividualRankEntry row : rows) {
      PacketWriter item = new PacketWriter();
      writeIndividualElement(item, row);
      items.add(item.toByteArray());
    }
    return ContainerPayload.arrayOf(items, WB_INDIV_RANK_ELEM_TYPE16);
  }

  public static ContainerPayload toGuildContainerPayload(List<GuildSnapshotEntry> rows) {
    if (rows == null || rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (GuildSnapshotEntry row : rows) {
      PacketWriter item = new PacketWriter();
      writeGuildElement(item, row);
      items.add(item.toByteArray());
    }
    return ContainerPayload.arrayOf(items, WB_GUILD_RANK_ELEM_TYPE16);
  }

  public static Packet encodeContributionReply(ContributionResponseView view) {
    ContributionResponseView safe = view == null ? ContributionResponseView.empty(0) : view;
    PacketWriter writer = new PacketWriter();
    writer.u32(safe.type());
    writeTypedArray(
        writer,
        PLAYER_RANK_ARRAY_TAG16,
        WB_INDIV_RANK_ELEM_TYPE16,
        safe.playerRanks(),
        L004WireCodec::writeIndividualElement);
    writeTypedArray(
        writer,
        GUILD_RANK_ARRAY_TAG16,
        WB_GUILD_RANK_ELEM_TYPE16,
        safe.guildRanks(),
        L004WireCodec::writeGuildElement);
    return new Packet(S2C_LIST_WORLD_BOSS_CONTRIB, writer.toByteArray());
  }

  public static ContributionResponseView decodeContributionReply(byte[] body) {
    if (body == null) {
      throw new IllegalArgumentException("Contribution reply body is null");
    }
    PacketReader reader = new PacketReader(body);
    int type = (int) reader.u32();
    List<IndividualRankEntry> players = readTypedArray(
        reader,
        PLAYER_RANK_ARRAY_TAG16,
        WB_INDIV_RANK_ELEM_TYPE16,
        L004WireCodec::readIndividualElement);
    List<GuildSnapshotEntry> guilds = readTypedArray(
        reader,
        GUILD_RANK_ARRAY_TAG16,
        WB_GUILD_RANK_ELEM_TYPE16,
        L004WireCodec::readGuildElement);
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread contribution reply bytes remaining=" + reader.remaining());
    }
    return new ContributionResponseView(type, players, guilds);
  }

  public static Packet encodeResultReply(WorldBossResultView view) {
    WorldBossResultView safe = view == null ? WorldBossResultView.empty() : view;
    PacketWriter writer = new PacketWriter();
    writer.u16(FINISH_DATA_TAG16).u16(FINISH_DATA_TYPE16);
    writer.u32(safe.bossIndex()).u32(safe.bossLevel()).u32(safe.hpPercent());
    writer.u16(PLAYER_STRUCT_TAG16).u16(PLAYER_STRUCT_TYPE16);
    writer.bytes(RoleListBuilder.wstr(safe.finishPlayerName()));
    writer.u32(safe.finishClassType());
    writer.u8(safe.overcome() ? 1 : 0);
    writer.u16(UPDATE_TIME_TAG16).u16(P12BinaryWireCodec.DATETIME_TYPE_TAG);
    writer.u64(safe.updateTimeTicks());
    writer.u16(INDIV_STRUCT_TAG16).u16(RANK_SUMMARY_TYPE16);
    writer.u32(safe.individualRank()).u32(safe.individualTotal()).u64(safe.individualDamage());
    writer.u16(GUILD_STRUCT_TAG16).u16(RANK_SUMMARY_TYPE16);
    writer.u32(safe.guildRank()).u32(safe.guildTotal()).u64(safe.guildDamage());
    return new Packet(S2C_GET_WORLD_BOSS_RESULT, writer.toByteArray());
  }

  public static WorldBossResultView decodeResultReply(byte[] body) {
    if (body == null) {
      throw new IllegalArgumentException("Result reply body is null");
    }
    PacketReader reader = new PacketReader(body);
    expectHeader(reader, FINISH_DATA_TAG16, FINISH_DATA_TYPE16, "FinishData");
    int bossIndex = (int) reader.u32();
    int bossLevel = (int) reader.u32();
    long hpPercent = reader.u32();
    expectHeader(reader, PLAYER_STRUCT_TAG16, PLAYER_STRUCT_TYPE16, "Player");
    String playerName = readWideString(reader);
    int classType = (int) reader.u32();
    boolean overcome = readBool(reader);
    expectHeader(reader, UPDATE_TIME_TAG16, P12BinaryWireCodec.DATETIME_TYPE_TAG, "UpdateTime");
    long updateTicks = reader.u64();
    expectHeader(reader, INDIV_STRUCT_TAG16, RANK_SUMMARY_TYPE16, "Individual");
    int indivRank = (int) reader.u32();
    long indivTotal = reader.u32();
    long indivDamage = reader.u64();
    expectHeader(reader, GUILD_STRUCT_TAG16, RANK_SUMMARY_TYPE16, "Guild");
    int guildRank = (int) reader.u32();
    long guildTotal = reader.u32();
    long guildDamage = reader.u64();
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread result reply bytes remaining=" + reader.remaining());
    }
    return new WorldBossResultView(
        0L, bossIndex, bossLevel, hpPercent, playerName, classType, overcome, updateTicks,
        indivRank, indivTotal, indivDamage, guildRank, guildTotal, guildDamage);
  }

  public static <T> void writeTypedArray(
      PacketWriter writer,
      int fieldTag16,
      int elemType16,
      List<T> items,
      BiConsumer<PacketWriter, T> elementEncoder) {
    writer.u16(fieldTag16).u16(P12BinaryWireCodec.ARRAY_TYPE_TAG);
    int count = items == null ? 0 : items.size();
    writer.u32(count);
    for (int index = 0; index < count; index++) {
      if (elemType16 > 0) {
        writer.u16(P12BinaryWireCodec.itemTag16(index)).u16(elemType16);
      }
      elementEncoder.accept(writer, items.get(index));
    }
  }

  public static <T> List<T> readTypedArray(
      PacketReader reader,
      int expectedFieldTag16,
      int expectedElemType16,
      Function<PacketReader, T> elementDecoder) {
    expectHeader(reader, expectedFieldTag16, P12BinaryWireCodec.ARRAY_TYPE_TAG, "Array");
    long rawCount = reader.u32();
    if (rawCount < 0L || rawCount > MAX_CONTAINER_ELEMENTS) {
      throw new IllegalArgumentException("Container element count out of bounds: " + rawCount);
    }
    int count = (int) rawCount;
    List<T> items = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      if (expectedElemType16 > 0) {
        expectHeader(
            reader,
            P12BinaryWireCodec.itemTag16(index),
            expectedElemType16,
            "ArrayItem[" + index + "]");
      }
      items.add(elementDecoder.apply(reader));
    }
    return List.copyOf(items);
  }

  private static void writeIndividualElement(PacketWriter writer, IndividualRankEntry row) {
    writer.u32(row.rank())
        .u64(row.characterId())
        .bytes(RoleListBuilder.wstr(row.playerName()))
        .u32(row.classType())
        .u64(row.totalDamage())
        .u64(row.guildId());
  }

  private static IndividualRankEntry readIndividualElement(PacketReader reader) {
    int rank = (int) reader.u32();
    long characterId = reader.u64();
    String playerName = readWideString(reader);
    int classType = (int) reader.u32();
    long totalDamage = reader.u64();
    long guildId = reader.u64();
    return new IndividualRankEntry(rank, characterId, playerName, classType, totalDamage, guildId);
  }

  private static void writeGuildElement(PacketWriter writer, GuildSnapshotEntry row) {
    writer.u32(row.rank())
        .u64(row.guildId())
        .bytes(RoleListBuilder.wstr(row.guildName()))
        .u32(row.guildLevel())
        .u64(row.totalDamage())
        .u32(row.memberCount());
  }

  private static GuildSnapshotEntry readGuildElement(PacketReader reader) {
    int rank = (int) reader.u32();
    long guildId = reader.u64();
    String guildName = readWideString(reader);
    int guildLevel = (int) reader.u32();
    long totalDamage = reader.u64();
    int memberCount = (int) reader.u32();
    return new GuildSnapshotEntry(
        rank, guildId, guildName, guildLevel, totalDamage, memberCount, 0L);
  }

  private static void expectHeader(
      PacketReader reader, int expectedTag, int expectedType, String label) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != expectedType) {
      throw new IllegalArgumentException(
          label + " header mismatch: expected=" + expectedTag + ":" + expectedType
              + " actual=" + actualTag + ":" + actualType);
    }
  }

  private static boolean readBool(PacketReader reader) {
    int raw = reader.u8();
    if (raw > 1) {
      throw new IllegalArgumentException("Invalid bool wire byte: " + raw);
    }
    return raw == 1;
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
