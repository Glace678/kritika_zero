package org.jfzr.protocol;

import java.util.List;
import java.util.Map;

public final class DyePointCodec {
  public static final int REQUEST = 57398;
  public static final int RESULT = 11305;

  private DyePointCodec() {}

  public static long product(byte[] payload) {
    if (payload.length != 4 && payload.length != 7) {
      throw new IllegalArgumentException("Invalid dye purchase request length");
    } else {
      long identifier = new PacketReader(payload).u32();
      if (identifier == 0L) {
        throw new IllegalArgumentException("Missing dye product");
      } else {
        return identifier;
      }
    }
  }

  public static Packet result(boolean enabled) {
    return new Packet(11305, new PacketWriter().u32(enabled ? 0L : 1L).toByteArray());
  }

  public static Packet changed(String changedKey, int changedIndex, Integer number) {
    if (changedIndex < 0) {
      throw new IllegalArgumentException("Negative dye balance");
    } else {
      return new Packet(
          44858,
          MiscProtocolCodec.encode(
              44858,
              Map.of(
                  "AccountId",
                  changedKey,
                  "ChangeInfos",
                  List.of(
                      Map.of(
                          "Key",
                          "DYE_POINT",
                          "Value",
                          Map.<String, String>of(
                              "NewValue",
                              Integer.toString(changedIndex),
                              "OldValue",
                              Integer.toString(number == null ? changedIndex : number)))))));
    }
  }
}
