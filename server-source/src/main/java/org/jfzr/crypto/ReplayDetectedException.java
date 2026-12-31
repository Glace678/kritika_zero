// 【模块职责】表示上行帧解密在会话防重放窗口内命中重复密文块。
// 【上游入口与下游输出】由 SboxCryptor.decodeFrameChecked 抛出，供网络层记录或断开连接。
// 【线程模型与不变量】不可变异常值对象，携带拒绝时的起始行号、长度与计数器快照。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整字段后运行 L045SboxReplayAndBoundsTest 复核拒绝契约。
package org.jfzr.crypto;

public final class ReplayDetectedException extends IllegalStateException {
  private final int startRow;
  private final int length;
  private final int counter;

  public ReplayDetectedException(int startRow, int length, int counter) {
    super(
        String.format(
            "replay detected: startRow=%d length=%d counter=0x%08X",
            startRow & 0xFF, length, counter));
    this.startRow = startRow & 0xFF;
    this.length = length;
    this.counter = counter;
  }

  public int startRow() {
    return this.startRow;
  }

  public int length() {
    return this.length;
  }

  public int counter() {
    return this.counter;
  }
}
