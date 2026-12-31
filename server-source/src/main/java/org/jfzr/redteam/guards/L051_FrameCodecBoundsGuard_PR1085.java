/* 【模块职责】为 FrameCodec 提供严格前置边界校验与防静默补零的安全切片胶囊（L051）。
 * 【上游入口与下游输出】供传输层与离线解包工具替代直调 FrameCodec.validate/tryDecode，输出受控 Verdict 或 Decoded。
 * 【线程模型与不变量】无共享可变状态、线程安全；绝不先读数组再校验、绝不发生 offset+available 溢出、绝不静默零填充。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改边界判定或空体帧契约后运行 org.jfzr.redteam.fuzz.CryptoFrameFuzzTest_PR1085。
 */

package org.jfzr.redteam.guards;

import java.util.Arrays;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L051_FrameCodecBoundsGuard_PR1085 {
  private static final Logger log = LoggerFactory.getLogger(L051_FrameCodecBoundsGuard_PR1085.class);
  public static final int MAX_FRAME_LEN = FrameCodec.MAX_FRAME_U16;
  private static final byte[] EMPTY_BODY = new byte[0];
  private static final FrameCodec.Verdict OUT_OF_BOUNDS_VERDICT =
      new FrameCodec.Verdict(FrameCodec.Reject.LEN_TOO_SMALL, null);

  private L051_FrameCodecBoundsGuard_PR1085() {}

  /**
   * 仅执行入参边界与防溢出前置检查；合法时返回 null，非法时返回致命拒绝结论。
   * 供次日 FrameCodec.validate 首行 1 行接线使用，避免与 safeValidate 互相递归。
   */
  public static FrameCodec.Verdict rejectIfOutOfBounds(
      byte[] inputFrame, int offset, int available) {
    if (inputFrame == null || offset < 0 || available < 0) {
      return OUT_OF_BOUNDS_VERDICT;
    }
    if (offset > inputFrame.length || available > inputFrame.length - offset) {
      return OUT_OF_BOUNDS_VERDICT;
    }
    return null;
  }

  public static FrameCodec.Verdict safeValidate(byte[] inputFrame, int available) {
    return safeValidate(inputFrame, 0, available);
  }

  public static FrameCodec.Verdict safeValidate(byte[] inputFrame, int offset, int available) {
    FrameCodec.Verdict boundsReject = rejectIfOutOfBounds(inputFrame, offset, available);
    if (boundsReject != null) {
      return boundsReject;
    }
    FrameCodec.Verdict verdict = FrameCodec.validate(inputFrame, offset, available);
    FrameCodec.Header header = verdict.header();
    if (header != null && header.totalLength() > MAX_FRAME_LEN) {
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
      if (verdict.fatal()) {
        logFatalHeader(verdict.reject(), inputFrame, available);
      }
      return FrameCodec.Decoded.EMPTY;
    }
    int frameLength = verdict.header().totalLength();
    if (frameLength < FrameCodec.MIN_FRAME
        || frameLength > MAX_FRAME_LEN
        || frameLength > inputFrame.length) {
      logFatalHeader(FrameCodec.Reject.LEN_TOO_LARGE, inputFrame, available);
      return FrameCodec.Decoded.EMPTY;
    }
    byte[] payload = slicePayload(inputFrame, frameLength);
    return new FrameCodec.Decoded(new Packet(verdict.header().opcode(), payload), frameLength);
  }

  private static byte[] slicePayload(byte[] inputFrame, int frameLength) {
    if (frameLength == FrameCodec.MIN_FRAME) {
      return EMPTY_BODY;
    }
    return Arrays.copyOfRange(inputFrame, FrameCodec.HEADER_LEN, frameLength);
  }

  private static void logFatalHeader(
      FrameCodec.Reject reject, byte[] inputFrame, int available) {
    int previewLen = 0;
    if (inputFrame != null && available > 0) {
      previewLen = Math.min(FrameCodec.HEADER_LEN, Math.min(available, inputFrame.length));
    }
    log.warn(
        "帧头非法 [{}] 前6字节={} —— 拒绝该流（加密流不可重同步）",
        reject,
        Hex.toHex(inputFrame, 0, previewLen));
  }
}
