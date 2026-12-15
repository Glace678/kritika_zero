/*
 * 【模块职责】承载已识别的 opcode 和未解释业务包体。
 * 【上游入口与下游输出】FrameCodec 解出 Packet，GameHandler 据 opcode 分派，GameContext 重新组帧。
 * 【线程模型与不变量】不复制 byte[]；跨事件循环移交时由调用方负责分离，不能把 record 当深不可变。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改封装时跑 Phase4TransportRegression；不要把包体和 6 字节帧头混为一谈。
 */
package org.jfzr.protocol;

public record Packet(int opcode, byte[] body) {
  public static final int UNKNOWN_OPCODE = -1;

  public int bodyLength() {
    return this.body == null ? 0 : this.body.length;
  }

  public String opcodeHex() {
    return this.opcode == -1 ? "?" : String.format("0x%04X", this.opcode);
  }
}
