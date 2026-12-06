package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

public final class OpcodeHash {
  private static final int MULT = 31;
  private static final long MOD = 64000000L;

  private OpcodeHash() {
  }

  public static int of(String var0) {
    return hash16(md5Hex(var0)) & 65535;
  }

  public static long hash(String var0) {
    long var1 = 0L;

    for (int var3 = 0; var3 < var0.length(); var3++) {
      long var4 = (long)var0.charAt(var3);
      var1 = (var4 % 31L + var1 * 31L) % 64000000L;
    }

    return var1;
  }

  public static int hash16(String var0) {
    return (int)(hash(var0) & 65535L);
  }

  public static String md5Hex(String var0) {
    try {
      MessageDigest var1 = MessageDigest.getInstance("MD5");
      byte[] var2 = var1.digest(var0.getBytes(StandardCharsets.UTF_8));
      StringBuilder var3 = new StringBuilder(32);

      for (byte var7 : var2) {
        var3.append(String.format("%02x", var7));
      }

      return var3.toString().toLowerCase(Locale.ROOT);
    } catch (Exception var8) {
      throw new IllegalStateException("MD5 \u4e0d\u53ef\u7528", var8);
    }
  }

  public static int of(String var0, String var1, String var2) {
    return of("Apple::Protocol::" + var0 + "::" + var1 + "::" + var2);
  }
}
