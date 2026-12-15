/*
 * 【模块职责】标识不能写入普通诊断日志的敏感协议包体。
 * 【上游入口与下游输出】ConnectionHandler 与 GameContext 记录帧时调用；包括 0xB685 登录交接等包。
 * 【线程模型与不变量】仅决定日志表现，不改变真正收发；敏感帧不能退化为可读十六进制。
 * 【安全修改指南（供人类与轻量 AI 阅读）】加敏感字段时核对两处上游日志；跑 Phase4TransportRegression 后检查私有日志。
 */
package org.jfzr.protocol;

public final class FramePrivacy {
  private FramePrivacy() {}

  public static boolean sensitive(int op) {
    return switch (op) {
      case 28971, 22454, 28780, 46725, 0x80ea, 0xf969, 0x0867, 0x9ccc, 0xcb66, 0x3096, 0x28f6 ->
          true;
      default -> false;
    };
  }

  public static String preview(int op, byte[] data) {
    if (sensitive(op)) {
      return "[redacted]";
    }

    if (!Boolean.getBoolean("jfzr.diagnostics.frames")) {
      return "[disabled]";
    }

    return org.jfzr.util.Hex.toHex(data, 0, Math.min(data.length, 96));
  }
}
