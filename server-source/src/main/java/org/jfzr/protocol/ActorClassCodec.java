package org.jfzr.protocol;

import java.util.Arrays;

public final class ActorClassCodec {
  private ActorClassCodec() {
  }

  private static int afterActorIdentity(byte[] var0) {
    PacketReader var1 = new PacketReader(var0, 8);
    QuestCodec.readString(var1);
    QuestCodec.readString(var1);
    return var1.position();
  }

  public static int classTypeOffset(byte[] var0, String var1) {
    byte[] var2 = RoleListBuilder.wstr(var1);
    int var3 = -1;

    for (int var4 = afterActorIdentity(var0); var4 + var2.length <= var0.length; var4++) {
      if (Arrays.equals(var0, var4, var4 + var2.length, var2, 0, var2.length)) {
        if (var3 >= 0) {
          throw new IllegalArgumentException("Ambiguous actor ClassType: " + var1);
        }

        var3 = var4;
        var4 += var2.length - 1;
      }
    }

    return var3;
  }

  public static byte[] promotedClass(byte[] var0, String var1, String var2) {
    if (var1.equals(var2)) {
      return var0;
    } else {
      int var3 = classTypeOffset(var0, var1);
      if (var3 < 0) {
        if (classTypeOffset(var0, var2) >= 0) {
          return var0;
        } else {
          throw new IllegalArgumentException("Missing actor runtime ClassType");
        }
      } else if (var3 < 8) {
        throw new IllegalArgumentException("Missing PlayerSerial before ClassType");
      } else {
        return new PacketWriter()
          .bytes(Arrays.copyOfRange(var0, 0, var3))
          .bytes(RoleListBuilder.wstr(var2))
          .bytes(Arrays.copyOfRange(var0, var3 + RoleListBuilder.wstr(var1).length, var0.length))
          .toByteArray();
      }
    }
  }

  public static int levelOffset(byte[] var0, String var1) {
    int var2 = classTypeOffset(var0, var1);
    int var3 = var2 - 44;
    if (var3 < afterActorIdentity(var0)) {
      throw new IllegalArgumentException("Missing actor Level");
    } else {
      PacketReader var4 = new PacketReader(var0, var3 + 4);
      if (var4.u16() == OpcodeHash.hash16("CollisionGroup") && (var0[var3 + 10] & 255) <= 1 && (var0[var3 + 27] & 255) <= 1) {
        return var3;
      } else {
        throw new IllegalArgumentException("Unexpected native Actor scalar tail");
      }
    }
  }

  public static byte[] withLevel(byte[] var0, String var1, int var2) {
    if (var2 < 1) {
      throw new IllegalArgumentException("Invalid actor level");
    } else {
      int var3 = levelOffset(var0, var1);
      byte[] var4 = (byte[])var0.clone();

      for (int var5 = 0; var5 < 4; var5++) {
        var4[var3 + var5] = (byte)(var2 >>> 8 * var5);
      }

      return var4;
    }
  }
}
