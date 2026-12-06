package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

public final class PacketWriter {
  private final ByteArrayOutputStream out = new ByteArrayOutputStream(64);

  public PacketWriter() {
  }

  public PacketWriter u8(int var1) {
    this.out.write(var1 & 0xFF);
    return this;
  }

  public PacketWriter u16(int var1) {
    this.out.write(var1 & 0xFF);
    this.out.write(var1 >>> 8 & 0xFF);
    return this;
  }

  public PacketWriter u32(long var1) {
    this.out.write((int)(var1 & 255L));
    this.out.write((int)(var1 >>> 8 & 255L));
    this.out.write((int)(var1 >>> 16 & 255L));
    this.out.write((int)(var1 >>> 24 & 255L));
    return this;
  }

  public PacketWriter u64(long var1) {
    for (int var3 = 0; var3 < 8; var3++) {
      this.out.write((int)(var1 >>> 8 * var3 & 255L));
    }

    return this;
  }

  public PacketWriter fieldTag(String var1) {
    return this.u16(OpcodeHash.hash16(var1));
  }

  public PacketWriter f32(float var1) {
    int var2 = Float.floatToRawIntBits(var1);

    for (int var3 = 0; var3 < 4; var3++) {
      this.out.write(var2 >>> 8 * var3 & 0xFF);
    }

    return this;
  }

  public PacketWriter f64(double var1) {
    long var3 = Double.doubleToRawLongBits(var1);

    for (int var5 = 0; var5 < 8; var5++) {
      this.out.write((int)(var3 >>> 8 * var5 & 255L));
    }

    return this;
  }

  public PacketWriter bytes(byte[] var1) {
    if (var1 != null) {
      this.out.writeBytes(var1);
    }

    return this;
  }

  public PacketWriter fixedBytes(byte[] var1, int var2) {
    for (int var3 = 0; var3 < var2; var3++) {
      this.out.write(var1 != null && var3 < var1.length ? var1[var3] & 255 : 0);
    }

    return this;
  }

  public PacketWriter lenPrefixedUtf8(String var1) {
    byte[] var2 = var1 == null ? new byte[0] : var1.getBytes(StandardCharsets.UTF_8);
    this.u16(var2.length);
    return this.bytes(var2);
  }

  public PacketWriter fixedUtf16(String var1, int var2) {
    Charset var3 = StandardCharsets.UTF_16LE;
    byte[] var4 = var1 == null ? new byte[0] : var1.getBytes(var3);
    return this.fixedBytes(var4, var2 * 2);
  }

  public int size() {
    return this.out.size();
  }

  public byte[] toByteArray() {
    return this.out.toByteArray();
  }
}
