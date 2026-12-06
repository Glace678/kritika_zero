package org.jfzr.protocol;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

public final class SkillActionCodec {
  public static final int LEARN = 63728;
  public static final int LEARN_MULTIPLE = 62357;
  public static final int LEARN_RESULT = 16799;

  private SkillActionCodec() {
  }

  public static SkillActionCodec.Request read(int var0, byte[] var1) {
    if (var0 == 63728) {
      if (var1.length != 7) {
        throw new IllegalArgumentException("Invalid LearnSkill size");
      } else {
        return new SkillActionCodec.Request(0, List.of(new SkillActionCodec.Target((int)new PacketReader(var1).u32(), -1, 0)));
      }
    } else if (var0 == 62357 && var1.length >= 15) {
      PacketReader var2 = new PacketReader(var1);
      int var3 = (int)var2.u32();
      long var4 = (long)OpcodeHash.hash16("associative_array") << 16 | (long)OpcodeHash.hash16("RequestLearnSkillList");
      if (var2.u32() != var4) {
        throw new IllegalArgumentException("Wrong RequestLearnSkillList tag");
      } else {
        long var6 = var2.u32();
        if (var6 >= 1L && var6 <= 512L && (long)var1.length == 15L + var6 * 14L) {
          ArrayList var8 = new ArrayList();
          HashSet var9 = new HashSet();
          int var10 = 0;

          while ((long)var10 < var6) {
            int var11 = (int)var2.u32();
            long var12 = (long)OpcodeHash.hash16("pair") << 16 | (long)OpcodeHash.hash16("item_second_" + var10);
            if (var9.add(var11) && var2.u32() == var12) {
              long var14 = var2.u32();
              int var16 = var2.u16();
              if (var14 >= 1L && var14 <= 2147483647L) {
                var8.add(new SkillActionCodec.Target(var11, (int)var14, var16));
                var10++;
                continue;
              }

              throw new IllegalArgumentException("Invalid requested skill level");
            }

            throw new IllegalArgumentException("Duplicate skill or wrong level pair tag");
          }

          return new SkillActionCodec.Request(var3, List.copyOf(var8));
        } else {
          throw new IllegalArgumentException("Invalid learned skill count");
        }
      }
    } else {
      throw new IllegalArgumentException("Invalid LearnSkillMultiple");
    }
  }

  public static byte[] result(int var0, List<Integer> var1, int var2) {
    PacketWriter var3 = new PacketWriter().u32((long)var0).u16(OpcodeHash.hash16("SkillHashes")).u16(OpcodeHash.hash16("array")).u32((long)var1.size());

    for (int var5 : var1) {
      var3.u32(Integer.toUnsignedLong(var5));
    }

    return var3.u16(var2)
      .u16(OpcodeHash.hash16("BlockExpiration"))
      .u16(OpcodeHash.hash16("Apple::DateTime"))
      .u64(RoleProtocolDefaults.micros(LocalDateTime.of(1900, 1, 1, 0, 0)))
      .toByteArray();
  }

  public static record Request(int tab, List<SkillActionCodec.Target> targets) {
  }

  public static record Target(int hash, int level, int overclock) {
  }
}
