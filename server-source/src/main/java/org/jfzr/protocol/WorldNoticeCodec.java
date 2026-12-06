package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class WorldNoticeCodec {
  private WorldNoticeCodec() {
  }

  public static byte[] encode(WorldNoticeCodec.Notice var0) {
    if (var0.type() >= 0L && var0.type() <= 4294967295L) {
      PacketWriter var1 = new PacketWriter().u32(var0.type());
      LoginProtocolCodec.wide(var1, var0.playerId());
      var1.u32((long)var0.level());
      LoginProtocolCodec.wide(var1, var0.targetItemName());
      LoginProtocolCodec.strings(var1, "ResultItemNames", var0.resultItemNames());
      return var1.u64(var0.linkItemRdbSerial()).u32((long)var0.gold()).toByteArray();
    } else {
      throw new IllegalArgumentException("notice type");
    }
  }

  public static WorldNoticeCodec.Notice decode(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);

    try {
      long var2 = var1.u32();
      String var4 = wide(var1);
      int var5 = (int)var1.u32();
      String var6 = wide(var1);
      if (var1.u16() == OpcodeHash.hash16("ResultItemNames") && var1.u16() == OpcodeHash.hash16("array")) {
        long var7 = var1.u32();
        if (var7 > (long)(var1.remaining() / 4)) {
          throw new IllegalArgumentException("notice array size");
        } else {
          ArrayList var9 = new ArrayList();

          for (int var10 = 0; (long)var10 < var7; var10++) {
            var9.add(wide(var1));
          }

          long var14 = var1.u64();
          int var12 = (int)var1.u32();
          if (var1.remaining() != 0) {
            throw new IllegalArgumentException("unread notice bytes");
          } else {
            return new WorldNoticeCodec.Notice(var2, var4, var5, var6, var9, var14, var12);
          }
        }
      } else {
        throw new IllegalArgumentException("notice array tags");
      }
    } catch (IndexOutOfBoundsException var13) {
      throw new IllegalArgumentException("truncated notice", var13);
    }
  }

  private static String wide(PacketReader var0) {
    int var1 = var0.u16();
    if (var1 >= 1 && var1 * 2 <= var0.remaining()) {
      byte[] var2 = var0.bytes(var1 * 2);
      if (var2[var2.length - 1] == 0 && var2[var2.length - 2] == 0) {
        String var3 = new String(var2, 0, var2.length - 2, StandardCharsets.UTF_16LE);
        if (var3.indexOf(0) >= 0) {
          throw new IllegalArgumentException("notice embedded NUL");
        } else {
          return var3;
        }
      } else {
        throw new IllegalArgumentException("notice string terminator");
      }
    } else {
      throw new IllegalArgumentException("notice string length");
    }
  }

  public static record Notice(long type, String playerId, int level, String targetItemName, List<String> resultItemNames, long linkItemRdbSerial, int gold) {
    public Notice(long type, String playerId, int level, String targetItemName, List<String> resultItemNames, long linkItemRdbSerial, int gold) {
      resultItemNames = List.copyOf(resultItemNames);
      this.type = type;
      this.playerId = playerId;
      this.level = level;
      this.targetItemName = targetItemName;
      this.resultItemNames = resultItemNames;
      this.linkItemRdbSerial = linkItemRdbSerial;
      this.gold = gold;
    }
  }
}
