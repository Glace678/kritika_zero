/*
 * 【模块职责】为显式开启的本地诊断生成一个探针包体。
 * 【上游入口与下游输出】GameHandler.prepareSession 在诊断开关与间隔允许时调用 build/describe。
 * 【线程模型与不变量】只产生诊断字节，不判断玩家认证、场景完成或其他业务结果。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改格式后与 FrameCodec 的附加流解析核对，跑 Phase4TransportRegression。
 */
package org.jfzr.protocol;

public final class FcaaProbe {
  private static final int PAYLOAD_LEN = 6;

  private FcaaProbe() {}

  public static byte[] build() {
    int number = (int) (System.nanoTime() & 65535L);
    byte[] buffer = new byte[18];
    buffer[0] = 1;
    buffer[1] = 0;
    buffer[2] = (byte) (number & 0xFF);
    buffer[3] = (byte) (number >>> 8 & 0xFF);
    buffer[4] = 0;
    buffer[5] = 0;
    buffer[6] = 6;
    buffer[7] = 0;
    byte[] currentBuffer = new byte[4 + buffer.length];
    int length = currentBuffer.length;
    currentBuffer[0] = (byte) (length & 0xFF);
    currentBuffer[1] = (byte) (length >>> 8 & 0xFF);
    currentBuffer[2] = -86;
    currentBuffer[3] = -4;
    System.arraycopy(buffer, 0, currentBuffer, 4, buffer.length);
    return currentBuffer;
  }

  public static String describe(byte[] payload) {
    return payload == null
        ? "null"
        : String.format(
            "total=%d hash=0x%04X bodyLen=%d", payload.length, 64682, payload.length - 4);
  }
}
