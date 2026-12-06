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

  private SkillBarChangePacket() {
  }

  public static SkillBarChangePacket.Result parse(byte[] var0) {
    if (var0 != null && var0.length >= 10) {
      int var1 = readU32(var0, 0);
      int var2 = readU16(var0, 4);
      if (var0.length >= 14 && readU32(var0, 10) == -1) {
        SkillBarChangePacket.Result var6 = new SkillBarChangePacket.Result(var1, null);
        return var6.valid() ? var6 : null;
      } else if (var2 >= 2 && var2 <= 60) {
        int var3 = var2 * 2;
        if (6 + var3 > var0.length) {
          return null;
        } else {
          String var4 = new String(var0, 6, var3, StandardCharsets.UTF_16LE).replace("\u0000", "");
          SkillBarChangePacket.Result var5 = new SkillBarChangePacket.Result(var1, var4);
          return var5.valid() ? var5 : null;
        }
      } else {
        return null;
      }
    } else {
      return null;
    }
  }

  private static int readU16(byte[] var0, int var1) {
    return var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8;
  }

  private static int readU32(byte[] var0, int var1) {
    return var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8 | (var0[var1 + 2] & 0xFF) << 16 | (var0[var1 + 3] & 0xFF) << 24;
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
