package org.jfzr.protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Objects;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.LZMAInputStream;
import org.tukaani.xz.LZMAOutputStream;

public final class RawLzmaCodec {
  private static final int MAX_BYTES = 67108864;

  private RawLzmaCodec() {
  }

  public static RawLzmaCodec.Compressed compress(byte[] var0, RawLzmaCodec.Properties var1) {
    return compress(var0, var1, false);
  }

  public static RawLzmaCodec.Compressed compress(byte[] var0, RawLzmaCodec.Properties var1, boolean var2) {
    if (var0 != null && var0.length <= 67108864) {
      Objects.requireNonNull(var1);

      try {
        LZMA2Options var3 = new LZMA2Options(5);
        var3.setNiceLen(32);
        var3.setLcLp(var1.lc(), var1.lp());
        var3.setPb(var1.pb());
        var3.setDictSize(var1.dictionarySize());
        ByteArrayOutputStream var4 = new ByteArrayOutputStream();
        LZMAOutputStream var5 = new LZMAOutputStream(var4, var3, var2);

        try {
          var5.write(var0);
        } catch (Throwable var9) {
          try {
            var5.close();
          } catch (Throwable var8) {
            var9.addSuppressed(var8);
          }

          throw var9;
        }

        var5.close();
        return new RawLzmaCodec.Compressed(var4.toByteArray(), var1, var0.length);
      } catch (IOException var10) {
        throw new IllegalArgumentException("Cannot compress business data", var10);
      }
    } else {
      throw new IllegalArgumentException("Invalid raw data size");
    }
  }

  public static EventConfigurationCodec.RawLzmaCompressor compressor(RawLzmaCodec.Properties var0) {
    return var1 -> {
      RawLzmaCodec.Compressed var2 = compress(var1, var0);
      return new EventConfigurationCodec.LzmaBlock(var2.bytes(), var2.properties().encode());
    };
  }

  public static byte[] decompress(byte[] var0, RawLzmaCodec.Properties var1, int var2) {
    if (var0 != null && var0.length != 0 && var0.length <= 67108864 && var2 >= 0 && var2 <= 67108864) {
      Objects.requireNonNull(var1);

      try {
        ByteArrayInputStream var3 = new ByteArrayInputStream(var0);
        ByteArrayOutputStream var4 = new ByteArrayOutputStream(Math.min(var2, 65536));
        LZMAInputStream var5 = new LZMAInputStream(var3, -1L, var1.encode()[0], var1.dictionarySize());

        try {
          byte[] var6 = new byte[8192];

          int var7;
          while ((var7 = var5.read(var6)) >= 0) {
            if (var7 > var2 - var4.size()) {
              throw new IllegalArgumentException("LZMA output exceeds allowed size");
            }

            var4.write(var6, 0, var7);
          }

          if (var3.available() != 0) {
            throw new IllegalArgumentException("Unread compressed suffix");
          }
        } catch (Throwable var9) {
          try {
            var5.close();
          } catch (Throwable var8) {
            var9.addSuppressed(var8);
          }

          throw var9;
        }

        var5.close();
        return var4.toByteArray();
      } catch (IOException var10) {
        throw new IllegalArgumentException("Cannot decode LZMA stream", var10);
      }
    } else {
      throw new IllegalArgumentException("Invalid LZMA input limits");
    }
  }

  public static byte[] decompressSized(byte[] var0, RawLzmaCodec.Properties var1, int var2) {
    if (var0 != null && var0.length != 0 && var0.length <= 67108864 && var2 >= 0 && var2 <= 67108864) {
      Objects.requireNonNull(var1);

      try {
        ByteArrayInputStream var3 = new ByteArrayInputStream(var0);
        LZMAInputStream var4 = new LZMAInputStream(var3, (long)var2, var1.encode()[0], var1.dictionarySize());

        byte[] var6;
        try {
          byte[] var5 = var4.readNBytes(var2);
          if (var5.length != var2 || var4.read() != -1 || var3.available() != 0) {
            throw new IllegalArgumentException("LZMA stream size differs from expected raw size");
          }

          var6 = var5;
        } catch (Throwable var8) {
          try {
            var4.close();
          } catch (Throwable var7) {
            var8.addSuppressed(var7);
          }

          throw var8;
        }

        var4.close();
        return var6;
      } catch (IOException var9) {
        throw new IllegalArgumentException("Cannot decode sized LZMA stream", var9);
      }
    } else {
      throw new IllegalArgumentException("Invalid LZMA input limits");
    }
  }

  public static record Compressed(byte[] bytes, RawLzmaCodec.Properties properties, int rawSize) {
    public Compressed(byte[] bytes, RawLzmaCodec.Properties properties, int rawSize) {
      Objects.requireNonNull(bytes);
      Objects.requireNonNull(properties);
      if (bytes.length != 0 && bytes.length <= 67108864 && rawSize >= 0 && rawSize <= 67108864) {
        bytes = (byte[])bytes.clone();
        this.bytes = bytes;
        this.properties = properties;
        this.rawSize = rawSize;
      } else {
        throw new IllegalArgumentException("Invalid compressed data size");
      }
    }

    public byte[] bytes() {
      return (byte[])this.bytes.clone();
    }
  }

  public static record Properties(int lc, int lp, int pb, int dictionarySize) {
    public Properties(int lc, int lp, int pb, int dictionarySize) {
      if (lc >= 0 && lp >= 0 && lc + lp <= 4 && pb >= 0 && pb <= 4 && dictionarySize >= 4096 && dictionarySize <= 67108864) {
        this.lc = lc;
        this.lp = lp;
        this.pb = pb;
        this.dictionarySize = dictionarySize;
      } else {
        throw new IllegalArgumentException("Unsupported LZMA properties");
      }
    }

    public byte[] encode() {
      return new PacketWriter().u8((this.pb * 5 + this.lp) * 9 + this.lc).u32((long)this.dictionarySize).toByteArray();
    }

    public static RawLzmaCodec.Properties decode(byte[] var0) {
      if (var0 != null && var0.length == 5) {
        int var1 = var0[0] & 255;
        PacketReader var2 = new PacketReader(var0);
        var2.u8();
        long var3 = var2.u32();
        if (var1 < 225 && var3 <= 67108864L) {
          return new RawLzmaCodec.Properties(var1 % 9, var1 / 9 % 5, var1 / 45, (int)var3);
        } else {
          throw new IllegalArgumentException("Invalid LZMA property block");
        }
      } else {
        throw new IllegalArgumentException("LZMA properties require five bytes");
      }
    }
  }
}
