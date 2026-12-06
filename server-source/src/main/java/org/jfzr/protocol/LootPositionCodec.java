package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public final class LootPositionCodec {
  private LootPositionCodec() {
  }

  public static boolean supports(int var0) {
    return Set.of(26332, 63650, 16108, 43186, 4985, 2408, 7810).contains(var0);
  }

  public static List<LootPositionCodec.Position> read(int var0, byte[] var1) {
    if (!supports(var0)) {
      return List.of();
    } else if (var1 == null) {
      throw new IllegalArgumentException("Missing actor-position body");
    } else {
      try {
        PacketReader var2 = new PacketReader(var1);
        ArrayList var3 = new ArrayList();
        if (var0 == 7810) {
          expect(var2.u16() == OpcodeHash.hash16("SyncList") && var2.u16() == 52878);
          int var4 = count(var2, 4096);

          for (int var5 = 0; var5 < var4; var5++) {
            int var6 = (int)var2.u32();
            expect(var2.u16() == OpcodeHash.hash16("item_second_" + var5) && var2.u16() == 5073);
            var3.add(position(var2, var6));

            for (int var7 = 0; var7 < 5; var7++) {
              finite(var2);
            }

            bool(var2);
            bool(var2);
          }
        } else if (var0 != 26332 && var0 != 63650 && var0 != 16108) {
          int var10 = (int)var2.u32();
          var3.add(position(var2, var10));
          if (var0 == 43186) {
            var2.u32();
          } else if (var0 == 4985) {
            for (int var13 = 0; var13 < 4; var13++) {
              var2.u16();
            }
          } else {
            for (int var14 = 0; var14 < 3; var14++) {
              finite(var2);
            }
          }
        } else {
          int var9 = (int)var2.u32();
          var2.u32();
          var2.u32();
          if (bool(var2)) {
            expect(var2.u16() == OpcodeHash.hash16("Params") && var2.u16() == 52878);
            int var11 = count(var2, 128);

            for (int var15 = 0; var15 < var11; var15++) {
              QuestCodec.readString(var2);
              QuestCodec.readString(var2);
            }
          }

          var3.add(position(var2, var9));

          for (int var12 = 0; var12 < 4; var12++) {
            var2.u16();
          }

          finite(var2);
          if (var0 != 63650) {
            var2.u32();
            var2.u32();
            finite(var2);
            bool(var2);
          }

          if (var0 == 16108) {
            var2.u32();
            var2.u16();
            bool(var2);
          }
        }

        expect(var2.remaining() == 0 || var2.remaining() == 3);
        return List.copyOf(var3);
      } catch (IndexOutOfBoundsException var8) {
        throw new IllegalArgumentException("Truncated actor-position report", var8);
      }
    }
  }

  private static LootPositionCodec.Position position(PacketReader var0, int var1) {
    return new LootPositionCodec.Position(var1, finite(var0), finite(var0), finite(var0));
  }

  private static float finite(PacketReader var0) {
    float var1 = Float.intBitsToFloat((int)var0.u32());
    expect(Float.isFinite(var1));
    return var1;
  }

  private static boolean bool(PacketReader var0) {
    int var1 = var0.u8();
    expect(var1 <= 1);
    return var1 != 0;
  }

  private static int count(PacketReader var0, int var1) {
    long var2 = var0.u32();
    expect(var2 <= (long)var1);
    return (int)var2;
  }

  private static void expect(boolean var0) {
    if (!var0) {
      throw new IllegalArgumentException("Invalid native actor-position representation");
    }
  }

  public static record Position(int serial, float x, float y, float z) {
    public float[] vector() {
      return new float[]{this.x, this.y, this.z};
    }
  }
}
