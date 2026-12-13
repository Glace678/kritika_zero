package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;

public final class SkillBarChangePacket {
  private static final int OFF_SLOT = 0;
  private static final int OFF_NAME_LEN = 4;
  private static final int OFF_NAME = 6;
  private static final int MIN_LENGTH = 10;
  private static final int MAX_NAME_CHARS = 60;
  public static final int MAX_SLOT = 32;
  private static final int OFF_EMPTY_MARK = 10;
  private static final int MARK_HAS_ENTRY = 1;
  private static final int MARK_EMPTY = -1;

  private SkillBarChangePacket() {}

  public static SkillBarChangePacket.Result parse(byte[] payload) {
    if (payload != null && payload.length >= 10) {
      int u32 = readU32(payload, 0);
      int u16 = readU16(payload, 4);
      if (payload.length >= 14 && readU32(payload, 10) == -1) {
        SkillBarChangePacket.Result result = new SkillBarChangePacket.Result(u32, null);
        return result.valid() ? result : null;
      } else if (u16 >= 2 && u16 <= 60) {
        int number = u16 * 2;
        if (6 + number > payload.length) {
          return null;
        } else {
          String text =
              new String(payload, 6, number, StandardCharsets.UTF_16LE).replace("\u0000", "");
          SkillBarChangePacket.Result currentResult = new SkillBarChangePacket.Result(u32, text);
          return currentResult.valid() ? currentResult : null;
        }
      } else {
        return null;
      }
    } else {
      return null;
    }
  }

  private static int readU16(byte[] payload, int offset) {
    return payload[offset] & 0xFF | (payload[offset + 1] & 0xFF) << 8;
  }

  private static int readU32(byte[] payload, int offset) {
    return payload[offset] & 0xFF
        | (payload[offset + 1] & 0xFF) << 8
        | (payload[offset + 2] & 0xFF) << 16
        | (payload[offset + 3] & 0xFF) << 24;
  }

  public static record Result(int slot, String name) {
    public boolean outsideBar() {
      return this.slot <= 0;
    }

    public boolean empty() {
      return this.name == null;
    }

    public boolean valid() {
      return this.slot >= 0 && this.slot <= 32 && (this.name == null || !this.name.isEmpty());
    }
  }
}
