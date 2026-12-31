/* 【模块职责】提供 FrameCodec 严格边界校验与防静默补零切片胶囊，拦截空数组、负偏移、整型溢出与短数组声明长帧。
 * 【上游入口与下游输出】供红队回归及次日 FrameCodec.validate/tryDecode 单行接线调用，委托 FrameCodec.validate 并输出受控 Verdict/Decoded。
 * 【线程模型与不变量】无共享可变状态，线程安全；所有下标访问前强制满足 0 <= offset <= offset + available <= inputFrame.length 且 frameLength <= 65535。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改边界条件后运行 org.jfzr.redteam.fuzz.CryptoFrameFuzzTest；勿在本类中引入递归调用 codec.tryDecode。
 */

package org.jfzr.redteam.guards;

import java.util.Arrays;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L051_FrameCodecBoundsGuard {
  private static final Logger log = LoggerFactory.getLogger(L051_FrameCodecBoundsGuard.class);
  public static final int MAX_FRAME_BYTES = FrameCodec.MAX_FRAME_U16;
  private static final byte[] EMPTY_BODY = new byte[0];

  private L051_FrameCodecBoundsGuard() {}

  /** 防溢出边界校验：在任何数组下标访问前验证 0 <= offset 且 0 <= available <= inputFrame.length - offset。 */
  public static boolean hasValidBounds(byte[] inputFrame, int offset, int available) {
    if (inputFrame == null || offset < 0 || available < 0) {
      return false;
    }
    if (offset > inputFrame.length) {
      return false;
    }
    return available <= inputFrame.length - offset;
  }

  public static FrameCodec.Verdict safeValidate(byte[] inputFrame, int available) {
    return safeValidate(inputFrame, 0, available);
  }

  public static FrameCodec.Verdict safeValidate(byte[] inputFrame, int offset, int available) {
    if (!hasValidBounds(inputFrame, offset, available)) {
      return new FrameCodec.Verdict(FrameCodec.Reject.LEN_TOO_SMALL, null);
    }
    FrameCodec.Verdict verdict = FrameCodec.validate(inputFrame, offset, available);
    FrameCodec.Header header = verdict.header();
    if (header != null && header.totalLength() > MAX_FRAME_BYTES) {
      return new FrameCodec.Verdict(FrameCodec.Reject.LEN_TOO_LARGE, header);
    }
    return verdict;
  }

  public static FrameCodec.Decoded safeTryDecode(
      FrameCodec codec, byte[] inputFrame, int available) {
    if (codec == null || codec.mode() == FrameCodec.Mode.DUMP) {
      return FrameCodec.Decoded.EMPTY;
    }
    FrameCodec.Verdict verdict = safeValidate(inputFrame, 0, available);
    if (!verdict.ok() || verdict.header() == null) {
      logFatalVerdict(verdict, inputFrame, available);
      return FrameCodec.Decoded.EMPTY;
    }
    int frameLength = verdict.header().totalLength();
    if (frameLength < FrameCodec.HEADER_LEN
        || frameLength > MAX_FRAME_BYTES
        || frameLength > inputFrame.length
        || frameLength > available) {
      return FrameCodec.Decoded.EMPTY;
    }
    byte[] payload = slicePayload(inputFrame, frameLength);
    return new FrameCodec.Decoded(new Packet(verdict.header().opcode(), payload), frameLength);
  }

  private static byte[] slicePayload(byte[] inputFrame, int frameLength) {
    if (frameLength == FrameCodec.HEADER_LEN) {
      return EMPTY_BODY;
    }
    return Arrays.copyOfRange(inputFrame, FrameCodec.HEADER_LEN, frameLength);
  }

  private static void logFatalVerdict(
      FrameCodec.Verdict verdict, byte[] inputFrame, int available) {
    if (!verdict.fatal()) {
      return;
    }
    int previewLen = 0;
    if (inputFrame != null && available > 0) {
      previewLen = Math.min(FrameCodec.HEADER_LEN, Math.min(available, inputFrame.length));
    }
    log.warn(
        "L051 帧头或边界非法 [{}] 前{}字节={} —— 受控拒绝该流",
        verdict.reject(),
        previewLen,
        Hex.toHex(inputFrame, 0, previewLen));
  }
}
