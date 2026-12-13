package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

public final class OpcodeHash {
  private static final int MULT = 31;
  private static final long MOD = 64000000L;

  private OpcodeHash() {}

  public static int of(String ofKey) {
    return hash16(md5Hex(ofKey)) & 65535;
  }

  public static long hash(String index) {
    long identifier = 0L;

    for (int currentIndex = 0; currentIndex < index.length(); currentIndex++) {
      long charAt = (long) index.charAt(currentIndex);
      identifier = (charAt % 31L + identifier * 31L) % 64000000L;
    }

    return identifier;
  }

  public static int hash16(String hash16Key) {
    return (int) (hash(hash16Key) & 65535L);
  }

  public static String md5Hex(String md5HexKey) {
    try {
      MessageDigest messageDigest = MessageDigest.getInstance("MD5");
      byte[] digest = messageDigest.digest(md5HexKey.getBytes(StandardCharsets.UTF_8));
      StringBuilder textBuilder = new StringBuilder(32);

      for (byte flag : digest) {
        textBuilder.append(String.format("%02x", flag));
      }

      return textBuilder.toString().toLowerCase(Locale.ROOT);
    } catch (Exception failure) {
      throw new IllegalStateException("MD5 \u4e0d\u53ef\u7528", failure);
    }
  }

  public static int of(String ofKey, String inputOfKey, String localOfKey) {
    return of("Apple::Protocol::" + ofKey + "::" + inputOfKey + "::" + localOfKey);
  }
}
