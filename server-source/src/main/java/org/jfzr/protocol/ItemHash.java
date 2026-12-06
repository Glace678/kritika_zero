package org.jfzr.protocol;

public final class ItemHash {
  private ItemHash() {
  }

  public static int of(String var0) {
    if (var0 != null && !var0.isEmpty()) {
      int var1 = 0;

      for (int var2 = 0; var2 < var0.length() && var0.charAt(var2) != 0; var2++) {
        var1 = var1 * 65599 + var0.charAt(var2);
      }

      return var1;
    } else {
      throw new IllegalArgumentException("Missing item definition id");
    }
  }
}
