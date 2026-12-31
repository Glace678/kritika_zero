// 【模块职责】逐字节编解码公会 4 条轻量实时 S2C 推帧（0x3C05/0x2926/0xBE91/0xE33B）。
// 【上游入口与下游输出】L020GuildPushModule 调用编码产出 Packet，字段顺序严格对齐 p12_s2c_catalog.tsv。
// 【线程模型与不变量】无状态纯函数；拒绝空引用、内嵌 NUL 宽字符与越界 u32，解码须消费全部字节。
// 【安全修改指南（供人类与轻量 AI 阅读）】改字段布局后运行 L020GuildIsolationPushTest 并与 P12BinaryWireCodec 交叉核验。

package org.jfzr.expansion.l020;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

public final class L020GuildPushCodec {
  public static final int OP_MY_GUILD_INFO_CHANGED = 0x3C05;
  public static final int OP_MEMBER_INFO_CHANGED = 0x2926;
  public static final int OP_NOTICE_GUILD_CONTRIBUTION = 0xBE91;
  public static final int OP_GUILD_NOTICE_CHANGED = 0xE33B;

  public static final int CHANGE_TYPE_STRING = 0;
  public static final int CHANGE_TYPE_BOOL = 1;
  public static final int CHANGE_TYPE_INT = 2;

  public static final int GUILD_CHANGE_LEVEL = 1;
  public static final int GUILD_CHANGE_XP = 2;
  public static final int GUILD_CHANGE_PROMOTION = 3;

  public static final int MEMBER_CHANGE_GRADE = 1;
  public static final int MEMBER_CHANGE_TITLE = 2;
  public static final int MEMBER_CHANGE_MEMO = 3;
  public static final int MEMBER_CHANGE_ONLINE = 4;

  private static final long MAX_U32 = 0xFFFFFFFFL;
  private static final int MAX_WSTRING_UNITS = 32766;

  private L020GuildPushCodec() {}

  public record MyGuildInfoChanged(
      int changeType, int changeName, String strValue, boolean boolValue, long intValue) {
    public MyGuildInfoChanged {
      requireWireString(strValue, "StrValue");
      requireU32(intValue, "IntValue");
    }
  }

  public record MemberInfoChanged(
      String guildId, String playerId, int changeName, String changeValue, long causeEnum) {
    public MemberInfoChanged {
      requireWireString(guildId, "GuildId");
      requireWireString(playerId, "PlayerId");
      requireWireString(changeValue, "ChangeValue");
      requireU32(causeEnum, "CauseEnum");
    }
  }

  public record NoticeGuildContribution(String playerId, long deltaPoint) {
    public NoticeGuildContribution {
      requireWireString(playerId, "PlayerId");
      requireU32(deltaPoint, "DeltaPoint");
    }
  }

  public record GuildNoticeChanged(
      String guildId, String playerId, String title, String content) {
    public GuildNoticeChanged {
      requireWireString(guildId, "guildId");
      requireWireString(playerId, "playerId");
      requireWireString(title, "title");
      requireWireString(content, "content");
    }
  }

  public static Packet encodeMyGuildInfoChanged(MyGuildInfoChanged payload) {
    Objects.requireNonNull(payload, "payload");
    PacketWriter writer = new PacketWriter();
    writer.u32(Integer.toUnsignedLong(payload.changeType()));
    writer.u32(Integer.toUnsignedLong(payload.changeName()));
    writer.bytes(RoleListBuilder.wstr(payload.strValue()));
    writer.u8(payload.boolValue() ? 1 : 0);
    writer.u32(payload.intValue());
    return new Packet(OP_MY_GUILD_INFO_CHANGED, writer.toByteArray());
  }

  public static MyGuildInfoChanged decodeMyGuildInfoChanged(Packet packet) {
    requireOpcode(packet, OP_MY_GUILD_INFO_CHANGED);
    PacketReader reader = new PacketReader(packet.body());
    int changeType = (int) reader.u32();
    int changeName = (int) reader.u32();
    String strValue = readWideString(reader, "StrValue");
    boolean boolValue = readBool(reader, "BoolValue");
    long intValue = reader.u32();
    requireFullyRead(reader, OP_MY_GUILD_INFO_CHANGED);
    return new MyGuildInfoChanged(changeType, changeName, strValue, boolValue, intValue);
  }

  public static Packet encodeMemberInfoChanged(MemberInfoChanged payload) {
    Objects.requireNonNull(payload, "payload");
    PacketWriter writer = new PacketWriter();
    writer.bytes(RoleListBuilder.wstr(payload.guildId()));
    writer.bytes(RoleListBuilder.wstr(payload.playerId()));
    writer.u32(Integer.toUnsignedLong(payload.changeName()));
    writer.bytes(RoleListBuilder.wstr(payload.changeValue()));
    writer.u32(payload.causeEnum());
    return new Packet(OP_MEMBER_INFO_CHANGED, writer.toByteArray());
  }

  public static MemberInfoChanged decodeMemberInfoChanged(Packet packet) {
    requireOpcode(packet, OP_MEMBER_INFO_CHANGED);
    PacketReader reader = new PacketReader(packet.body());
    String guildId = readWideString(reader, "GuildId");
    String playerId = readWideString(reader, "PlayerId");
    int changeName = (int) reader.u32();
    String changeValue = readWideString(reader, "ChangeValue");
    long causeEnum = reader.u32();
    requireFullyRead(reader, OP_MEMBER_INFO_CHANGED);
    return new MemberInfoChanged(guildId, playerId, changeName, changeValue, causeEnum);
  }

  public static Packet encodeNoticeGuildContribution(NoticeGuildContribution payload) {
    Objects.requireNonNull(payload, "payload");
    PacketWriter writer = new PacketWriter();
    writer.bytes(RoleListBuilder.wstr(payload.playerId()));
    writer.u32(payload.deltaPoint());
    return new Packet(OP_NOTICE_GUILD_CONTRIBUTION, writer.toByteArray());
  }

  public static NoticeGuildContribution decodeNoticeGuildContribution(Packet packet) {
    requireOpcode(packet, OP_NOTICE_GUILD_CONTRIBUTION);
    PacketReader reader = new PacketReader(packet.body());
    String playerId = readWideString(reader, "PlayerId");
    long deltaPoint = reader.u32();
    requireFullyRead(reader, OP_NOTICE_GUILD_CONTRIBUTION);
    return new NoticeGuildContribution(playerId, deltaPoint);
  }

  public static Packet encodeGuildNoticeChanged(GuildNoticeChanged payload) {
    Objects.requireNonNull(payload, "payload");
    PacketWriter writer = new PacketWriter();
    writer.bytes(RoleListBuilder.wstr(payload.guildId()));
    writer.bytes(RoleListBuilder.wstr(payload.playerId()));
    writer.bytes(RoleListBuilder.wstr(payload.title()));
    writer.bytes(RoleListBuilder.wstr(payload.content()));
    return new Packet(OP_GUILD_NOTICE_CHANGED, writer.toByteArray());
  }

  public static GuildNoticeChanged decodeGuildNoticeChanged(Packet packet) {
    requireOpcode(packet, OP_GUILD_NOTICE_CHANGED);
    PacketReader reader = new PacketReader(packet.body());
    String guildId = readWideString(reader, "guildId");
    String playerId = readWideString(reader, "playerId");
    String title = readWideString(reader, "title");
    String content = readWideString(reader, "content");
    requireFullyRead(reader, OP_GUILD_NOTICE_CHANGED);
    return new GuildNoticeChanged(guildId, playerId, title, content);
  }

  static void requireWireString(String value, String fieldName) {
    if (value == null) {
      throw new IllegalArgumentException("Missing wire string: " + fieldName);
    }
    if (value.length() > MAX_WSTRING_UNITS || value.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Invalid wire string: " + fieldName);
    }
  }

  static void requireU32(long value, String fieldName) {
    if (value < 0L || value > MAX_U32) {
      throw new IllegalArgumentException("u32 out of range for " + fieldName + ": " + value);
    }
  }

  private static void requireOpcode(Packet packet, int expectedOpcode) {
    if (packet == null || packet.opcode() != expectedOpcode) {
      throw new IllegalArgumentException(
          "Unexpected guild push opcode, expected " + String.format("0x%04X", expectedOpcode));
    }
  }

  private static void requireFullyRead(PacketReader reader, int opcode) {
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread trailing bytes=" + reader.remaining() + " op=" + String.format("0x%04X", opcode));
    }
  }

  private static boolean readBool(PacketReader reader, String fieldName) {
    int raw = reader.u8();
    if (raw > 1) {
      throw new IllegalArgumentException("Invalid bool byte for " + fieldName + ": " + raw);
    }
    return raw == 1;
  }

  private static String readWideString(PacketReader reader, String fieldName) {
    int codeUnits = reader.u16();
    if (codeUnits <= 0) {
      throw new IllegalArgumentException("Missing NUL terminator for " + fieldName);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    int nulOffset = raw.length - 2;
    if (raw[nulOffset] != 0 || raw[nulOffset + 1] != 0) {
      throw new IllegalArgumentException("Unterminated wide string for " + fieldName);
    }
    String text = new String(raw, 0, nulOffset, StandardCharsets.UTF_16LE);
    if (text.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Embedded NUL in wide string for " + fieldName);
    }
    return text;
  }
}
