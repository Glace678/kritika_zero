/* 【模块职责】标识不能写入普通诊断日志的敏感协议包体。
 * 【上游入口与下游输出】ConnectionHandler 与 GameContext 记录帧时调用；包括 0xB685 登录交接等包。
 * 【线程模型与不变量】仅决定日志表现，不改变真正收发；敏感帧不能退化为可读十六进制。
 * 【安全修改指南（供人类与轻量 AI 阅读）】加敏感字段时核对两处上游日志；跑 Phase4TransportRegression 后检查私有日志。
 */

package org.jfzr.protocol;

public final class FramePrivacy {
  private FramePrivacy() {}

  public static boolean sensitive(int op) {
    return switch (op) {
      // 登录认证与频道交接
      case 0x712B, 0x57B6, 0x706C, 0xB685,
          // 账号选项与设置
          0x80EA, 0xF969, 0x0867,
          // 二级密码（OP_CREATE/CHANGE/AUTH/DELETE_SECOND_PWD）
          0x22E7, 0x85BE, 0x9E2C, 0xD30B,
          // 邮件读写、领取、删除、发送与列表（MailSend / MailList S2C & C2S）
          0x9CCC, 0xCB66, 0x3096, 0x28F6, 0x59D4, 0x95D3, 0xF150 ->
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

    if (data == null || data.length == 0) {
      return "";
    }

    return org.jfzr.util.Hex.toHex(data, 0, Math.min(data.length, 96));
  }
}
