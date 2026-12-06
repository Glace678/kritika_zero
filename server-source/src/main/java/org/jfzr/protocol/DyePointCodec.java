package org.jfzr.protocol;

import java.util.List;
import java.util.Map;

public final class DyePointCodec {
  public static final int REQUEST = 57398;
  public static final int RESULT = 11305;

  private DyePointCodec() {
  }

  public static long product(byte[] var0) {
    if (var0.length != 4 && var0.length != 7) {
      throw new IllegalArgumentException("Invalid dye purchase request length");
    } else {
      long var1 = new PacketReader(var0).u32();
      if (var1 == 0L) {
        throw new IllegalArgumentException("Missing dye product");
      } else {
        return var1;
      }
    }
  }

  public static Packet result(boolean var0) {
    return new Packet(11305, new PacketWriter().u32(var0 ? 0L : 1L).toByteArray());
  }

  public static Packet changed(String var0, int var1, Integer var2) {
    if (var1 < 0) {
      throw new IllegalArgumentException("Negative dye balance");
    } else {
      return new Packet(
        44858,
        MiscProtocolCodec.encode(
          44858,
          Map.of(
            "AccountId",
            var0,
            "ChangeInfos",
            List.of(
              Map.of(
                "Key",
                "DYE_POINT",
                "Value",
                Map.<String, String>of("NewValue", Integer.toString(var1), "OldValue", Integer.toString(var2 == null ? var1 : var2))
              )
            )
          )
        )
      );
    }
  }
}
