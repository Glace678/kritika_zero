package org.jfzr.protocol;

import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FrameCodec {
  private static final Logger log = LoggerFactory.getLogger(FrameCodec.class);
  public static final int HEADER_LEN = 6;
  public static final int CRYPT_OFFSET = 4;
  public static final int MIN_FRAME = 6;
  public static final int MAX_FRAME_U16 = 65535;
  public static final int MAX_FRAME_BYTES = 1048576;
  public static final int HASH_NETSTREAM = 21984;
  public static final int HASH_COMPRESSED = 29662;
  public static final int HASH_ADDITIONAL = 64682;
  public static final int OP_HEARTBEAT = 567;
  private static final byte[] EMPTY_BODY=new byte[0];
  private final FrameCodec.Mode mode;
  private final int dumpLimit;

  public FrameCodec(FrameCodec.Mode var1, int var2) {
    this.mode = var1;
    this.dumpLimit = var2;
  }

  public FrameCodec.Mode mode() {
    return this.mode;
  }

  public int dumpLimit() {
    return this.dumpLimit;
  }

  public static int peekTotalLength(byte[] var0) {
    return var0[0] & 0xFF | (var0[1] & 0xFF) << 8;
  }

  public static int peekStreamHash(byte[] var0) {
    return var0[2] & 0xFF | (var0[3] & 0xFF) << 8;
  }

  public static int peekOpcode(byte[] var0) {
    return var0[4] & 0xFF | (var0[5] & 0xFF) << 8;
  }

  public static boolean isKnownStreamHash(int var0) {
    return var0 == 21984 || var0 == 29662 || var0 == 64682;
  }

  public static FrameCodec.Verdict validate(byte[] var0, int var1) {
    return validate(var0, 0, var1);
  }

  public static FrameCodec.Verdict validate(byte[] var0, int off, int var1) {
    if (var1 < 6) {
      return FrameCodec.Verdict.needMore();
    } else {
      int var2 = var0[off] & 0xFF | (var0[off + 1] & 0xFF) << 8;
      int var3 = var0[off + 2] & 0xFF | (var0[off + 3] & 0xFF) << 8;
      FrameCodec.Header var4 = new FrameCodec.Header(var2, var3, var0[off + 4] & 0xFF | (var0[off + 5] & 0xFF) << 8);
      if (var2 < 6) {
        return FrameCodec.Verdict.bad(FrameCodec.Reject.LEN_TOO_SMALL, var4);
      } else if (var2 > 1048576) {
        return FrameCodec.Verdict.bad(FrameCodec.Reject.LEN_TOO_LARGE, var4);
      } else if (!isKnownStreamHash(var3)) {
        return FrameCodec.Verdict.bad(FrameCodec.Reject.UNKNOWN_STREAM, var4);
      } else {
        return var1 < var2 ? FrameCodec.Verdict.incomplete(var4) : FrameCodec.Verdict.good(var4);
      }
    }
  }

  public FrameCodec.Decoded tryDecode(byte[] var1, int var2) {
    if (this.mode == FrameCodec.Mode.DUMP) {
      return FrameCodec.Decoded.EMPTY;
    } else {
      FrameCodec.Verdict var3 = validate(var1, var2);
      if (!var3.ok()) {
        if (var3.fatal()) {
          log.warn(
            "\u5e27\u5934\u975e\u6cd5 [{}] \u524d6\u5b57\u8282={} \u2014\u2014 \u62d2\u7edd\u8be5\u6d41\uff08\u52a0\u5bc6\u6d41\u4e0d\u53ef\u91cd\u540c\u6b65\uff09",
            var3.reject(),
            Hex.toHex(var1, 0, Math.min(6, var2))
          );
        }

        return FrameCodec.Decoded.EMPTY;
      } else {
        int var4 = var3.header().totalLength();
        byte[] var5 = var4==6 ? EMPTY_BODY : java.util.Arrays.copyOfRange(var1,6,var4);
        return new FrameCodec.Decoded(new Packet(var3.header().opcode(), var5), var4);
      }
    }
  }

  public static byte[] assemble(int var0, int var1, byte[] var2) {
    int var3 = 4 + var2.length;
    if (var3 < 6 || var3 > 65535) {
      throw new IllegalArgumentException(
        "\u5e27\u957f\u8d8a\u754c: total=" + var3 + "\uff08body=" + (var2.length - 2) + "\uff09\u5fc5\u987b\u5728 6..65535 \u4e4b\u95f4"
      );
    } else if (!isKnownStreamHash(var0)) {
      throw new IllegalArgumentException("\u672a\u77e5\u6d41 hash 0x" + Integer.toHexString(var0));
    } else {
      byte[] var4 = new byte[var3];
      var4[0] = (byte)(var3 & 0xFF);
      var4[1] = (byte)(var3 >>> 8 & 0xFF);
      var4[2] = (byte)(var0 & 0xFF);
      var4[3] = (byte)(var0 >>> 8 & 0xFF);
      System.arraycopy(var2, 0, var4, 4, var2.length);
      return var4;
    }
  }

  /** Assemble an exclusively owned frame so cipher transforms can run in place. */
  public static byte[] packetBuffer(int stream, int opcode, byte[] body) {
    if(stream==HASH_NETSTREAM && body!=null)body=GameBatch.appearance(opcode,body);
    int n = body == null ? 0 : body.length;
    if ((opcode & ~0xffff) != 0 || n > 65529 || !isKnownStreamHash(stream)) throw new IllegalArgumentException("Invalid outbound frame");
    int total = n+6;
    byte[] frame = new byte[total];
    frame[0]=(byte)total; frame[1]=(byte)(total>>>8);
    frame[2]=(byte)stream; frame[3]=(byte)(stream>>>8);
    frame[4]=(byte)opcode; frame[5]=(byte)(opcode>>>8);
    if (n != 0) System.arraycopy(body,0,frame,6,n);
    return frame;
  }

  public static byte[] tail(int var0, byte[] var1) {
    byte[] var2 = new byte[2 + (var1 == null ? 0 : var1.length)];
    var2[0] = (byte)(var0 & 0xFF);
    var2[1] = (byte)(var0 >>> 8 & 0xFF);
    if (var1 != null) {
      System.arraycopy(var1, 0, var2, 2, var1.length);
    }

    return var2;
  }

  public static boolean isHeartbeat(byte[] var0) {
    return var0 != null && var0.length >= 6 && peekStreamHash(var0) == 29662 && peekOpcode(var0) == 567;
  }

  public static boolean isAdditionalHeader(byte[] var0) {
    return var0 != null && var0.length >= 6 && peekStreamHash(var0) == 64682;
  }

  public static Packet unwrapContainer(byte[] var0) {
    if (var0 != null && var0.length >= 12) {
      if (peekStreamHash(var0) != 29662) {
        return null;
      } else if (isHeartbeat(var0)) {
        return null;
      } else {
        int var1 = var0.length - 4;

        for (int var2 = 6; var2 <= var1; var2++) {
          if ((var0[var2] & 255) == 224 && (var0[var2 + 1] & 255) == 85) {
            if (var2 + 4 > var0.length) {
              return null;
            }

            int var3 = var0[var2 + 2] & 255 | (var0[var2 + 3] & 255) << 8;
            byte[] var4 = new byte[var0.length - var2 - 4];
            System.arraycopy(var0, var2 + 4, var4, 0, var4.length);
            return new Packet(var3, var4);
          }
        }

        return null;
      }
    } else {
      return null;
    }
  }

  public static record Decoded(Packet frame, int consumed) {
    public static final FrameCodec.Decoded EMPTY = new FrameCodec.Decoded(null, 0);
  }

  public static record Header(int totalLength, int streamHash, int opcode) {
  }

  public static enum Mode {
    DUMP,
    FRAMED;

    private Mode() {
    }
  }

  public static enum Reject {
    OK,
    NEED_MORE,
    LEN_TOO_SMALL,
    LEN_TOO_LARGE,
    INCOMPLETE,
    UNKNOWN_STREAM;

    private Reject() {
    }
  }

  public static record Verdict(FrameCodec.Reject reject, FrameCodec.Header header) {
    public boolean ok() {
      return this.reject == FrameCodec.Reject.OK;
    }

    public boolean fatal() {
      return this.reject != FrameCodec.Reject.OK && this.reject != FrameCodec.Reject.NEED_MORE && this.reject != FrameCodec.Reject.INCOMPLETE;
    }

    static FrameCodec.Verdict needMore() {
      return new FrameCodec.Verdict(FrameCodec.Reject.NEED_MORE, null);
    }

    static FrameCodec.Verdict incomplete(FrameCodec.Header var0) {
      return new FrameCodec.Verdict(FrameCodec.Reject.INCOMPLETE, var0);
    }

    static FrameCodec.Verdict bad(FrameCodec.Reject var0, FrameCodec.Header var1) {
      return new FrameCodec.Verdict(var0, var1);
    }

    static FrameCodec.Verdict good(FrameCodec.Header var0) {
      return new FrameCodec.Verdict(FrameCodec.Reject.OK, var0);
    }
  }
}
