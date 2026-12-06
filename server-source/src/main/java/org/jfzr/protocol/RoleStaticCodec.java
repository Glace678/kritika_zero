package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

public final class RoleStaticCodec {
  public static final int OPCODE = 15240;

  private RoleStaticCodec() {
  }

  public static byte[] encode(RoleStaticCodec.Partial var0) {
    Objects.requireNonNull(var0);
    PacketWriter var1 = new PacketWriter();
    string(var1, var0.accountId);
    object(var1, "StaticInfo", "Apple::StaticPlayerInfo");
    RoleStaticCodec.StaticInfo var2 = var0.staticInfo;
    string(var1, var2.playerName);
    var1.u64(var2.playerSerial);
    string(var1, var2.playerGender);
    string(var1, var2.classType);
    date(var1, "CreatedDateTime", var2.createdMicroseconds);
    date(var1, "DeletedDateTime", var2.deletedMicroseconds);
    return var1.u8(var2.deleted ? 1 : 0).toByteArray();
  }

  public static RoleStaticCodec.Partial decode(byte[] var0) {
    Objects.requireNonNull(var0);
    PacketReader var1 = new PacketReader(var0);
    String var2 = string(var1);
    object(var1, "StaticInfo", "Apple::StaticPlayerInfo");
    String var3 = string(var1);
    long var4 = var1.u64();
    String var6 = string(var1);
    String var7 = string(var1);
    long var8 = date(var1, "CreatedDateTime");
    long var10 = date(var1, "DeletedDateTime");
    int var12 = var1.u8();
    if (var12 <= 1 && var1.remaining() == 0) {
      return new RoleStaticCodec.Partial(var2, new RoleStaticCodec.StaticInfo(var3, var4, var6, var7, var8, var10, var12 == 1));
    } else {
      throw new IllegalArgumentException("Invalid static player suffix");
    }
  }

  private static void validString(String var0) {
    if (var0 == null || var0.length() > 65534 || var0.indexOf(0) >= 0) {
      throw new IllegalArgumentException("Invalid static player string");
    }
  }

  private static void string(PacketWriter var0, String var1) {
    var0.u16(var1.length() + 1).bytes(var1.getBytes(StandardCharsets.UTF_16LE)).u16(0);
  }

  private static String string(PacketReader var0) {
    int var1 = var0.u16();
    if (var1 != 0 && var1 * 2 <= var0.remaining()) {
      byte[] var2 = var0.bytes(var1 * 2);
      if (var2[var2.length - 2] == 0 && var2[var2.length - 1] == 0) {
        String var3 = new String(var2, 0, var2.length - 2, StandardCharsets.UTF_16LE);
        validString(var3);
        return var3;
      } else {
        throw new IllegalArgumentException("Unterminated static player string");
      }
    } else {
      throw new IllegalArgumentException("Invalid static player string length");
    }
  }

  private static void object(PacketWriter var0, String var1, String var2) {
    var0.fieldTag(var1).fieldTag(var2);
  }

  private static void object(PacketReader var0, String var1, String var2) {
    if (var0.u16() != OpcodeHash.hash16(var1) || var0.u16() != OpcodeHash.hash16(var2)) {
      throw new IllegalArgumentException("Unexpected static player object " + var1);
    }
  }

  private static void date(PacketWriter var0, String var1, long var2) {
    object(var0, var1, "Apple::DateTime");
    var0.u64(var2);
  }

  private static long date(PacketReader var0, String var1) {
    object(var0, var1, "Apple::DateTime");
    return var0.u64();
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
    String playerName, long playerSerial, String playerGender, String classType, long createdMicroseconds, long deletedMicroseconds, boolean deleted
  ) {
    public StaticInfo(
      String playerName, long playerSerial, String playerGender, String classType, long createdMicroseconds, long deletedMicroseconds, boolean deleted
    ) {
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
