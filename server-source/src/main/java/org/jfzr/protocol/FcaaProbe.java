package org.jfzr.protocol;

public final class FcaaProbe {
  private static final int PAYLOAD_LEN = 6;

  private FcaaProbe() {
  }

  public static byte[] build() {
    int var0 = (int)(System.nanoTime() & 65535L);
    byte[] var1 = new byte[18];
    var1[0] = 1;
    var1[1] = 0;
    var1[2] = (byte)(var0 & 0xFF);
    var1[3] = (byte)(var0 >>> 8 & 0xFF);
    var1[4] = 0;
    var1[5] = 0;
    var1[6] = 6;
    var1[7] = 0;
    byte[] var2 = new byte[4 + var1.length];
    int var3 = var2.length;
    var2[0] = (byte)(var3 & 0xFF);
    var2[1] = (byte)(var3 >>> 8 & 0xFF);
    var2[2] = -86;
    var2[3] = -4;
    System.arraycopy(var1, 0, var2, 4, var1.length);
    return var2;
  }

  public static String describe(byte[] var0) {
    return var0 == null ? "null" : String.format("total=%d hash=0x%04X bodyLen=%d", var0.length, 64682, var0.length - 4);
  }
}
