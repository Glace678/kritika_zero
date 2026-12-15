/*
 * 【模块职责】编解码角色静态身份及外观相关字段。
 * 【上游入口与下游输出】RoleBusinessFrames 与 RoleTemplates 使用 0x3B88 的静态角色段。
 * 【线程模型与不变量】单包读写；账户名与角色标识不可混同，不改角色本身。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改字段后跑 p4_feature_completion_e2e.py 的选角和重登。
 */
package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

public final class RoleStaticCodec {
  public static final int OPCODE = 15240;

  private RoleStaticCodec() {}

  public static byte[] encode(RoleStaticCodec.Partial partial) {
    Objects.requireNonNull(partial);
    PacketWriter packetWriter = new PacketWriter();
    string(packetWriter, partial.accountId);
    object(packetWriter, "StaticInfo", "Apple::StaticPlayerInfo");
    RoleStaticCodec.StaticInfo currentStaticInfo = partial.staticInfo;
    string(packetWriter, currentStaticInfo.playerName);
    packetWriter.u64(currentStaticInfo.playerSerial);
    string(packetWriter, currentStaticInfo.playerGender);
    string(packetWriter, currentStaticInfo.classType);
    date(packetWriter, "CreatedDateTime", currentStaticInfo.createdMicroseconds);
    date(packetWriter, "DeletedDateTime", currentStaticInfo.deletedMicroseconds);
    return packetWriter.u8(currentStaticInfo.deleted ? 1 : 0).toByteArray();
  }

  public static RoleStaticCodec.Partial decode(byte[] payload) {
    Objects.requireNonNull(payload);
    PacketReader packetReader = new PacketReader(payload);
    String currentString = string(packetReader);
    object(packetReader, "StaticInfo", "Apple::StaticPlayerInfo");
    String localString = string(packetReader);
    long u64 = packetReader.u64();
    String string2 = string(packetReader);
    String string3 = string(packetReader);
    long currentDate = date(packetReader, "CreatedDateTime");
    long localDate = date(packetReader, "DeletedDateTime");
    int number = packetReader.u8();
    if (number <= 1 && packetReader.remaining() == 0) {
      return new RoleStaticCodec.Partial(
          currentString,
          new RoleStaticCodec.StaticInfo(
              localString, u64, string2, string3, currentDate, localDate, number == 1));
    } else {
      throw new IllegalArgumentException("Invalid static player suffix");
    }
  }

  private static void validString(String validStringKey) {
    if (validStringKey == null
        || validStringKey.length() > 65534
        || validStringKey.indexOf(0) >= 0) {
      throw new IllegalArgumentException("Invalid static player string");
    }
  }

  private static void string(PacketWriter packetWriter, String stringKey) {
    packetWriter
        .u16(stringKey.length() + 1)
        .bytes(stringKey.getBytes(StandardCharsets.UTF_16LE))
        .u16(0);
  }

  private static String string(PacketReader packetReader) {
    int u16 = packetReader.u16();
    if (u16 != 0 && u16 * 2 <= packetReader.remaining()) {
      byte[] bytes = packetReader.bytes(u16 * 2);
      if (bytes[bytes.length - 2] == 0 && bytes[bytes.length - 1] == 0) {
        String text = new String(bytes, 0, bytes.length - 2, StandardCharsets.UTF_16LE);
        validString(text);
        return text;
      } else {
        throw new IllegalArgumentException("Unterminated static player string");
      }
    } else {
      throw new IllegalArgumentException("Invalid static player string length");
    }
  }

  private static void object(PacketWriter packetWriter, String objectKey, String inputObjectKey) {
    packetWriter.fieldTag(objectKey).fieldTag(inputObjectKey);
  }

  private static void object(PacketReader packetReader, String objectKey, String inputObjectKey) {
    if (packetReader.u16() != OpcodeHash.hash16(objectKey)
        || packetReader.u16() != OpcodeHash.hash16(inputObjectKey)) {
      throw new IllegalArgumentException("Unexpected static player object " + objectKey);
    }
  }

  private static void date(PacketWriter packetWriter, String dateKey, long dateId) {
    object(packetWriter, dateKey, "Apple::DateTime");
    packetWriter.u64(dateId);
  }

  private static long date(PacketReader packetReader, String dateKey) {
    object(packetReader, dateKey, "Apple::DateTime");
    return packetReader.u64();
  }

  public static record Partial(String accountId, RoleStaticCodec.StaticInfo staticInfo) {
    public Partial(String accountId, RoleStaticCodec.StaticInfo staticInfo) {
      RoleStaticCodec.validString(accountId);
      Objects.requireNonNull(staticInfo);
      this.accountId = accountId;
      this.staticInfo = staticInfo;
    }
  }

  public static record StaticInfo(
      String playerName,
      long playerSerial,
      String playerGender,
      String classType,
      long createdMicroseconds,
      long deletedMicroseconds,
      boolean deleted) {
    public StaticInfo(
        String playerName,
        long playerSerial,
        String playerGender,
        String classType,
        long createdMicroseconds,
        long deletedMicroseconds,
        boolean deleted) {
      RoleStaticCodec.validString(playerName);
      RoleStaticCodec.validString(playerGender);
      RoleStaticCodec.validString(classType);
      this.playerName = playerName;
      this.playerSerial = playerSerial;
      this.playerGender = playerGender;
      this.classType = classType;
      this.createdMicroseconds = createdMicroseconds;
      this.deletedMicroseconds = deletedMicroseconds;
      this.deleted = deleted;
    }
  }
}
