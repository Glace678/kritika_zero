/* 【模块职责】组装和检查六字节帧头，识别心跳与外层容器。
 * 【上游入口与下游输出】ConnectionHandler 解析入站帧；GameContext 出站组帧，区分 0x55E0、0x73DE、0xFCAA 流类型。
 * 【线程模型与不变量】以可用字节数校验长度；组帧与验帧不替代该连接的加密和会话认证。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整头长、容器或加密偏移后跑 Phase4TransportRegression。
 */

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
  private static final byte[] EMPTY_BODY = new byte[0];
  private final FrameCodec.Mode mode;
  private final int dumpLimit;

  public FrameCodec(FrameCodec.Mode inputMode, int inputDumpLimit) {
    this.mode = inputMode;
    this.dumpLimit = inputDumpLimit;
  }

  public FrameCodec.Mode mode() {
    return this.mode;
  }

  public int dumpLimit() {
    return this.dumpLimit;
  }

  private static void requireHeaderBytes(byte[] headerBytes, int minLength) {
    if (headerBytes == null || headerBytes.length < minLength) {
      throw new IllegalArgumentException(
          "帧头字节不足: len="
              + (headerBytes == null ? "null" : headerBytes.length)
              + ", required="
              + minLength);
    }
  }

  public static int peekTotalLength(byte[] headerBytes) {
    requireHeaderBytes(headerBytes, 2);
    return headerBytes[0] & 0xFF | (headerBytes[1] & 0xFF) << 8;
  }

  public static int peekStreamHash(byte[] headerBytes) {
    requireHeaderBytes(headerBytes, 4);
    return headerBytes[2] & 0xFF | (headerBytes[3] & 0xFF) << 8;
  }

  public static int peekOpcode(byte[] headerBytes) {
    requireHeaderBytes(headerBytes, HEADER_LEN);
    return headerBytes[4] & 0xFF | (headerBytes[5] & 0xFF) << 8;
  }

  public static boolean isKnownStreamHash(int inputStreamHash) {
    return inputStreamHash == 21984 || inputStreamHash == 29662 || inputStreamHash == 64682;
  }

  public static FrameCodec.Verdict validate(byte[] inputFrame, int available) {
    return validate(inputFrame, 0, available);
  }

  public static FrameCodec.Verdict validate(byte[] inputFrame, int offset, int available) {
    if (inputFrame == null
        || offset < 0
        || available < 0
        || offset > inputFrame.length
        || available > inputFrame.length - offset) {
      throw new IllegalArgumentException(
          "非法帧边界: len="
              + (inputFrame == null ? "null" : inputFrame.length)
              + ", offset="
              + offset
              + ", available="
              + available);
    }
    if (available < HEADER_LEN) {
      return FrameCodec.Verdict.needMore();
    }
    int totalLength = (inputFrame[offset] & 0xFF) | ((inputFrame[offset + 1] & 0xFF) << 8);
    int streamHash = (inputFrame[offset + 2] & 0xFF) | ((inputFrame[offset + 3] & 0xFF) << 8);
    int opcode = (inputFrame[offset + 4] & 0xFF) | ((inputFrame[offset + 5] & 0xFF) << 8);
    FrameCodec.Header header = new FrameCodec.Header(totalLength, streamHash, opcode);
    if (totalLength < HEADER_LEN) {
      return FrameCodec.Verdict.bad(FrameCodec.Reject.LEN_TOO_SMALL, header);
    }
    if (totalLength > MAX_FRAME_U16) {
      return FrameCodec.Verdict.bad(FrameCodec.Reject.LEN_TOO_LARGE, header);
    }
    if (!isKnownStreamHash(streamHash)) {
      return FrameCodec.Verdict.bad(FrameCodec.Reject.UNKNOWN_STREAM, header);
    }
    if (available < totalLength) {
      return FrameCodec.Verdict.incomplete(header);
    }
    return FrameCodec.Verdict.good(header);
  }

  public FrameCodec.Decoded tryDecode(byte[] inputFrame, int available) {
    if (this.mode == FrameCodec.Mode.DUMP) {
      return FrameCodec.Decoded.EMPTY;
    }
    FrameCodec.Verdict verdict = validate(inputFrame, available);
    if (!verdict.ok()) {
      if (verdict.fatal()) {
        log.warn(
            "帧头非法 [{}] 前6字节={} —— 拒绝该流（加密流不可重同步）",
            verdict.reject(),
            Hex.toHex(inputFrame, 0, Math.min(HEADER_LEN, available)));
      }
      return FrameCodec.Decoded.EMPTY;
    }
    int frameLength = verdict.header().totalLength();
    byte[] payload =
        frameLength == HEADER_LEN
            ? EMPTY_BODY
            : java.util.Arrays.copyOfRange(inputFrame, HEADER_LEN, frameLength);
    return new FrameCodec.Decoded(new Packet(verdict.header().opcode(), payload), frameLength);
  }

  public static byte[] assemble(int inputStreamHash, int unusedOpcode, byte[] packetTail) {
    if (packetTail == null) {
      throw new IllegalArgumentException("packetTail 不能为空");
    }
    int maxTailLen = MAX_FRAME_U16 - CRYPT_OFFSET;
    if (packetTail.length < 2 || packetTail.length > maxTailLen) {
      throw new IllegalArgumentException(
          "帧长越界: tailLen=" + packetTail.length + "，必须在 2.." + maxTailLen + " 之间");
    }
    if (!isKnownStreamHash(inputStreamHash)) {
      throw new IllegalArgumentException(
          "\u672a\u77e5\u6d41 hash 0x" + Integer.toHexString(inputStreamHash));
    }
    int totalLength = CRYPT_OFFSET + packetTail.length;
    byte[] frameBytes = new byte[totalLength];
    frameBytes[0] = (byte) (totalLength & 0xFF);
    frameBytes[1] = (byte) (totalLength >>> 8 & 0xFF);
    frameBytes[2] = (byte) (inputStreamHash & 0xFF);
    frameBytes[3] = (byte) (inputStreamHash >>> 8 & 0xFF);
    System.arraycopy(packetTail, 0, frameBytes, CRYPT_OFFSET, packetTail.length);
    return frameBytes;
  }

  /** Assemble an exclusively owned frame so cipher transforms can run in place. */
  public static byte[] packetBuffer(int stream, int opcode, byte[] body) {
    if (stream == HASH_NETSTREAM && body != null) {
      body = GameBatch.appearance(opcode, body);
    }

    int bodyLength = body == null ? 0 : body.length;
    if ((opcode & ~0xffff) != 0 || bodyLength > 65529 || !isKnownStreamHash(stream)) {
      throw new IllegalArgumentException("Invalid outbound frame");
    }

    int total = bodyLength + 6;
    byte[] frame = new byte[total];
    frame[0] = (byte) total;
    frame[1] = (byte) (total >>> 8);
    frame[2] = (byte) stream;
    frame[3] = (byte) (stream >>> 8);
    frame[4] = (byte) opcode;
    frame[5] = (byte) (opcode >>> 8);
    if (bodyLength != 0) {
      System.arraycopy(body, 0, frame, 6, bodyLength);
    }

    return frame;
  }

  public static byte[] tail(int inputOpcode, byte[] payload) {
    if ((inputOpcode & ~0xFFFF) != 0) {
      throw new IllegalArgumentException(
          "操作码越界: opcode=0x" + Integer.toHexString(inputOpcode) + "，必须在 0..65535 之间");
    }
    int maxPayloadLen = MAX_FRAME_U16 - HEADER_LEN;
    int payloadLen = payload == null ? 0 : payload.length;
    if (payloadLen > maxPayloadLen) {
      throw new IllegalArgumentException(
          "负载长度越界: payloadLen=" + payloadLen + "，最大允许 " + maxPayloadLen);
    }
    byte[] packetTail = new byte[2 + payloadLen];
    packetTail[0] = (byte) (inputOpcode & 0xFF);
    packetTail[1] = (byte) (inputOpcode >>> 8 & 0xFF);
    if (payload != null) {
      System.arraycopy(payload, 0, packetTail, 2, payloadLen);
    }
    return packetTail;
  }

  public static boolean isHeartbeat(byte[] inputFrame) {
    return inputFrame != null
        && inputFrame.length >= 6
        && peekStreamHash(inputFrame) == 29662
        && peekOpcode(inputFrame) == 567;
  }

  public static boolean isAdditionalHeader(byte[] inputFrame) {
    return inputFrame != null && inputFrame.length >= 6 && peekStreamHash(inputFrame) == 64682;
  }

  public static Packet unwrapContainer(byte[] inputFrame) {
    if (inputFrame == null
        || inputFrame.length < HEADER_LEN * 2
        || peekTotalLength(inputFrame) != inputFrame.length
        || peekStreamHash(inputFrame) != HASH_COMPRESSED
        || isHeartbeat(inputFrame)) {
      return null;
    }
    int innerStart = HEADER_LEN;
    FrameCodec.Verdict innerVerdict =
        validate(inputFrame, innerStart, inputFrame.length - innerStart);
    if (!innerVerdict.ok()) {
      return null;
    }
    FrameCodec.Header innerHeader = innerVerdict.header();
    if (innerHeader.streamHash() != HASH_NETSTREAM
        || innerHeader.totalLength() < HEADER_LEN
        || innerStart + innerHeader.totalLength() != inputFrame.length) {
      return null;
    }
    int innerBodyStart = innerStart + HEADER_LEN;
    byte[] innerBody =
        innerBodyStart == inputFrame.length
            ? EMPTY_BODY
            : java.util.Arrays.copyOfRange(inputFrame, innerBodyStart, inputFrame.length);
    return new Packet(innerHeader.opcode(), innerBody);
  }

  public static record Decoded(Packet frame, int consumed) {
    public static final FrameCodec.Decoded EMPTY = new FrameCodec.Decoded(null, 0);
  }

  public static record Header(int totalLength, int streamHash, int opcode) {}

  public static enum Mode {
    DUMP,
    FRAMED;

    private Mode() {}
  }

  public static enum Reject {
    OK,
    NEED_MORE,
    LEN_TOO_SMALL,
    LEN_TOO_LARGE,
    INCOMPLETE,
    UNKNOWN_STREAM;

    private Reject() {}
  }

  public static record Verdict(FrameCodec.Reject reject, FrameCodec.Header header) {
    public boolean ok() {
      return this.reject == FrameCodec.Reject.OK;
    }

    public boolean fatal() {
      return this.reject != FrameCodec.Reject.OK
          && this.reject != FrameCodec.Reject.NEED_MORE
          && this.reject != FrameCodec.Reject.INCOMPLETE;
    }

    static FrameCodec.Verdict needMore() {
      return new FrameCodec.Verdict(FrameCodec.Reject.NEED_MORE, null);
    }

    static FrameCodec.Verdict incomplete(FrameCodec.Header inputHeader) {
      return new FrameCodec.Verdict(FrameCodec.Reject.INCOMPLETE, inputHeader);
    }

    static FrameCodec.Verdict bad(FrameCodec.Reject reason, FrameCodec.Header inputHeader) {
      return new FrameCodec.Verdict(reason, inputHeader);
    }

    static FrameCodec.Verdict good(FrameCodec.Header inputHeader) {
      return new FrameCodec.Verdict(FrameCodec.Reject.OK, inputHeader);
    }
  }
}
