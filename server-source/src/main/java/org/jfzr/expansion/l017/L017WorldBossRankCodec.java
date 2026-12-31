/* 【模块职责】为世界 Boss 0x979A/0x921A/0xCDCA 提供与 p12_wire_schemas.tsv 字节对齐的 Ranks 容器编解码器。
 * 【上游入口与下游输出】由 L017WorldBossProtocolRouter 与离线回归测试调用；输出标准 Packet/ContainerPayload 与类型化排行页对象。
 * 【线程模型与不变量】无状态纯函数；严格校验 Ranks 字段标签(59689)、数组标签(14652)、item_N 标签、元素 type16 与零剩余字节。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁更改字段顺序或类型标签；调整后运行 L017ProtocolRoutingTest 验证往返一致。
 */

package org.jfzr.expansion.l017;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

public final class L017WorldBossRankCodec {
  public static final int S2C_INDIV_RANK = 0x979A;
  public static final int S2C_GUILD_RANK = 0x921A;
  public static final int S2C_INDIV_MY_RANK = 0xCDCA;

  public static final int RANKS_FIELD_TAG = 59689;
  public static final int ARRAY_TYPE_TAG = P12BinaryWireCodec.ARRAY_TYPE_TAG;
  public static final int INDIV_ELEM_TYPE16 =
      OpcodeHash.hash16("Apple::WorldBossIndividualRankInfo");
  public static final int GUILD_ELEM_TYPE16 =
      OpcodeHash.hash16("Apple::WorldBossGuildRankInfo");

  private static final int MAX_RANK_ITEMS = 65535;
  private static final int MIN_INDIV_ELEM_BYTES = 4 + 8 + 4 + 4 + 8 + 8;
  private static final int MIN_GUILD_ELEM_BYTES = 4 + 8 + 4 + 4 + 8 + 4;

  public record IndividualRankEntry(
      int rank,
      long characterId,
      String playerName,
      int classType,
      long totalDamage,
      long guildId) {
    public IndividualRankEntry {
      playerName = playerName == null ? "" : playerName;
    }
  }

  public record GuildRankEntry(
      int rank,
      long guildId,
      String guildName,
      int guildLevel,
      long totalDamage,
      int memberCount) {
    public GuildRankEntry {
      guildName = guildName == null ? "" : guildName;
    }
  }

  public record IndividualRankPage(
      int result,
      long pageIndex,
      long pageCount,
      long totalCount,
      List<IndividualRankEntry> ranks) {
    public IndividualRankPage {
      ranks = ranks == null ? List.of() : List.copyOf(ranks);
    }
  }

  public record GuildRankPage(
      int result,
      long pageIndex,
      long pageCount,
      long totalCount,
      List<GuildRankEntry> ranks) {
    public GuildRankPage {
      ranks = ranks == null ? List.of() : List.copyOf(ranks);
    }
  }

  private L017WorldBossRankCodec() {}

  /** 编码个人排位元素为可传入 P12BinaryWireCodec overrides 的 ContainerPayload。 */
  public static ContainerPayload encodeIndividualContainer(List<IndividualRankEntry> entries) {
    if (entries == null || entries.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(entries.size());
    for (IndividualRankEntry entry : entries) {
      items.add(encodeIndividualElement(entry));
    }
    return ContainerPayload.arrayOf(items, INDIV_ELEM_TYPE16);
  }

  /** 编码公会排位元素为可传入 P12BinaryWireCodec overrides 的 ContainerPayload。 */
  public static ContainerPayload encodeGuildContainer(List<GuildRankEntry> entries) {
    if (entries == null || entries.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(entries.size());
    for (GuildRankEntry entry : entries) {
      items.add(encodeGuildElement(entry));
    }
    return ContainerPayload.arrayOf(items, GUILD_ELEM_TYPE16);
  }

  /** 编码 0x979A（个人排位）或 0xCDCA（我的排位）S2C 完整数据包。 */
  public static Packet encodeIndividualRankPacket(int s2cOpcode, IndividualRankPage page) {
    if (s2cOpcode != S2C_INDIV_RANK && s2cOpcode != S2C_INDIV_MY_RANK) {
      throw new IllegalArgumentException(
          "Unsupported individual rank S2C opcode: 0x" + Integer.toHexString(s2cOpcode));
    }
    if (page == null) {
      throw new IllegalArgumentException("IndividualRankPage must not be null");
    }
    PacketWriter writer = new PacketWriter();
    writePageHeader(writer, page.result(), page.pageIndex(), page.pageCount(), page.totalCount());
    writeRanksArrayHeader(writer, page.ranks().size());
    for (int i = 0; i < page.ranks().size(); i++) {
      writer.u16(P12BinaryWireCodec.itemTag16(i)).u16(INDIV_ELEM_TYPE16);
      writer.bytes(encodeIndividualElement(page.ranks().get(i)));
    }
    return new Packet(s2cOpcode, writer.toByteArray());
  }

  /** 编码 0x921A（公会排位）S2C 完整数据包。 */
  public static Packet encodeGuildRankPacket(GuildRankPage page) {
    if (page == null) {
      throw new IllegalArgumentException("GuildRankPage must not be null");
    }
    PacketWriter writer = new PacketWriter();
    writePageHeader(writer, page.result(), page.pageIndex(), page.pageCount(), page.totalCount());
    writeRanksArrayHeader(writer, page.ranks().size());
    for (int i = 0; i < page.ranks().size(); i++) {
      writer.u16(P12BinaryWireCodec.itemTag16(i)).u16(GUILD_ELEM_TYPE16);
      writer.bytes(encodeGuildElement(page.ranks().get(i)));
    }
    return new Packet(S2C_GUILD_RANK, writer.toByteArray());
  }

  /** 解码 0x979A 或 0xCDCA 数据包（支持空与非空 Ranks 容器）。 */
  public static IndividualRankPage decodeIndividualRankPacket(Packet packet) {
    if (packet == null) {
      throw new IllegalArgumentException("Packet must not be null");
    }
    return decodeIndividualRankBody(packet.opcode(), packet.body());
  }

  /** 解码 0x979A 或 0xCDCA 负载体（支持空与非空 Ranks 容器）。 */
  public static IndividualRankPage decodeIndividualRankBody(int s2cOpcode, byte[] body) {
    if (s2cOpcode != S2C_INDIV_RANK && s2cOpcode != S2C_INDIV_MY_RANK) {
      throw new IllegalArgumentException(
          "Unsupported individual rank S2C opcode: 0x" + Integer.toHexString(s2cOpcode));
    }
    PacketReader reader = new PacketReader(body);
    int result = (int) reader.u32();
    long pageIndex = reader.u32();
    long pageCount = reader.u32();
    long totalCount = reader.u32();
    int count = readRanksArrayCount(reader, MIN_INDIV_ELEM_BYTES);
    List<IndividualRankEntry> ranks = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      verifyItemHeader(reader, i, INDIV_ELEM_TYPE16);
      ranks.add(readIndividualElement(reader));
    }
    verifyFullyConsumed(reader, s2cOpcode);
    return new IndividualRankPage(result, pageIndex, pageCount, totalCount, ranks);
  }

  /** 解码 0x921A 公会排位数据包（支持空与非空 Ranks 容器）。 */
  public static GuildRankPage decodeGuildRankPacket(Packet packet) {
    if (packet == null) {
      throw new IllegalArgumentException("Packet must not be null");
    }
    if (packet.opcode() != S2C_GUILD_RANK) {
      throw new IllegalArgumentException(
          "Unsupported guild rank S2C opcode: 0x" + Integer.toHexString(packet.opcode()));
    }
    return decodeGuildRankBody(packet.body());
  }

  /** 解码 0x921A 公会排位负载体（支持空与非空 Ranks 容器）。 */
  public static GuildRankPage decodeGuildRankBody(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int result = (int) reader.u32();
    long pageIndex = reader.u32();
    long pageCount = reader.u32();
    long totalCount = reader.u32();
    int count = readRanksArrayCount(reader, MIN_GUILD_ELEM_BYTES);
    List<GuildRankEntry> ranks = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      verifyItemHeader(reader, i, GUILD_ELEM_TYPE16);
      ranks.add(readGuildElement(reader));
    }
    verifyFullyConsumed(reader, S2C_GUILD_RANK);
    return new GuildRankPage(result, pageIndex, pageCount, totalCount, ranks);
  }

  private static byte[] encodeIndividualElement(IndividualRankEntry entry) {
    return new PacketWriter()
        .u32(entry.rank())
        .u64(entry.characterId())
        .bytes(RoleListBuilder.wstr(entry.playerName()))
        .u32(entry.classType())
        .u64(entry.totalDamage())
        .u64(entry.guildId())
        .toByteArray();
  }

  private static byte[] encodeGuildElement(GuildRankEntry entry) {
    return new PacketWriter()
        .u32(entry.rank())
        .u64(entry.guildId())
        .bytes(RoleListBuilder.wstr(entry.guildName()))
        .u32(entry.guildLevel())
        .u64(entry.totalDamage())
        .u32(entry.memberCount())
        .toByteArray();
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

  private static GuildRankEntry readGuildElement(PacketReader reader) {
    int rank = (int) reader.u32();
    long guildId = reader.u64();
    String guildName = readWideString(reader);
    int guildLevel = (int) reader.u32();
    long totalDamage = reader.u64();
    int memberCount = (int) reader.u32();
    return new GuildRankEntry(rank, guildId, guildName, guildLevel, totalDamage, memberCount);
  }

  private static void writePageHeader(
      PacketWriter writer, int result, long pageIndex, long pageCount, long totalCount) {
    writer.u32(result).u32(pageIndex).u32(pageCount).u32(totalCount);
  }

  private static void writeRanksArrayHeader(PacketWriter writer, int count) {
    writer.u16(RANKS_FIELD_TAG).u16(ARRAY_TYPE_TAG).u32(count);
  }

  private static int readRanksArrayCount(PacketReader reader, int minElementBytes) {
    int actualFieldTag = reader.u16();
    int actualArrayTag = reader.u16();
    if (actualFieldTag != RANKS_FIELD_TAG || actualArrayTag != ARRAY_TYPE_TAG) {
      throw new IllegalArgumentException(
          "Ranks container header mismatch: tag=" + actualFieldTag + " type=" + actualArrayTag);
    }
    long count = reader.u32();
    if (count < 0L || count > MAX_RANK_ITEMS) {
      throw new IllegalArgumentException("Ranks element count out of bounds: " + count);
    }
    if (count * (long) minElementBytes > reader.remaining()) {
      throw new IllegalArgumentException(
          "Ranks element count exceeds remaining bytes: count=" + count);
    }
    return (int) count;
  }

  private static void verifyItemHeader(PacketReader reader, int index, int expectedType16) {
    int expectedItemTag = P12BinaryWireCodec.itemTag16(index);
    int actualItemTag = reader.u16();
    int actualType16 = reader.u16();
    if (actualItemTag != expectedItemTag || actualType16 != expectedType16) {
      throw new IllegalArgumentException(
          "Ranks item header mismatch at index " + index
              + ": tag=" + actualItemTag + " type=" + actualType16);
    }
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

  private static void verifyFullyConsumed(PacketReader reader, int s2cOpcode) {
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread rank reply bytes remaining=" + reader.remaining()
              + " op=0x" + Integer.toHexString(s2cOpcode));
    }
  }
}
