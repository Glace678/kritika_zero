package org.jfzr.util;

public final class SlotKey {
  private SlotKey() {
  }

  public static int of(int var0) {
    String var1 = "item_" + var0;
    int var2 = 0;

    for (int var3 = 0; var3 < var1.length(); var3++) {
      var2 = (var1.charAt(var3) % 31 + var2 * 31) % 64000000;
    }

    return var2 & 65535;
  }
}
