package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;

public final class PacketReader {
  private final byte[] data;
  private int pos;

  public PacketReader(byte[] var1) {
    this(var1, 0);
  }

  public PacketReader(byte[] var1, int var2) {
    this.data = var1 == null ? new byte[0] : var1;
    this.pos = var2;
  }

  public int position() {
    return this.pos;
  }

  public int remaining() {
    return this.data.length - this.pos;
  }

  public int u8() {
    return this.data[this.pos++] & 0xFF;
  }

  public int u16() {
    int var1 = this.data[this.pos] & 255 | (this.data[this.pos + 1] & 255) << 8;
    this.pos += 2;
    return var1;
  }

  public long u32() {
    long var1 = (long)this.data[this.pos] & 255L
      | ((long)this.data[this.pos + 1] & 255L) << 8
      | ((long)this.data[this.pos + 2] & 255L) << 16
      | ((long)this.data[this.pos + 3] & 255L) << 24;
    this.pos += 4;
    return var1;
  }

  public long u64() {
    long var1 = 0L;

    for (int var3 = 0; var3 < 8; var3++) {
      var1 |= ((long)this.data[this.pos + var3] & 255L) << 8 * var3;
    }

    this.pos += 8;
    return var1;
  }

  public byte[] bytes(int var1) {
    byte[] var2 = new byte[var1];
    System.arraycopy(this.data, this.pos, var2, 0, var1);
    this.pos += var1;
    return var2;
  }

  public String lenPrefixedUtf8() {
    int var1 = this.u16();
    return new String(this.bytes(var1), StandardCharsets.UTF_8);
  }

  public byte[] rest() {
    return this.bytes(this.remaining());
  }
}
