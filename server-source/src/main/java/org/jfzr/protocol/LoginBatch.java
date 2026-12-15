/*
 * 【模块职责】按顺序组装网关的登录业务帧批次。
 * 【上游入口与下游输出】GatewayHandler 调用 load/byOpcode；每帧由当前 GameBatch 内的 LoginBusinessFrames 生成。
 * 【线程模型与不变量】要求同一请求线程与会话有效；不会从其他角色缓存装配登录帧。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整顺序后跑 zenith_native_journey.py 的网关登录前置。
 */
package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.List;

public final class LoginBatch {
  private LoginBatch() {}

  public static List<LoginBatch.Frame> load() {
    ArrayList entries = new ArrayList();

    for (int index = 1; index <= 17; index++) {
      Packet packet = GameBatch.context().loginFrames().byIndex(GameBatch.session(), index);
      entries.add(
          new LoginBatch.Frame(
              index, packet.opcode(), packet.body(), "server login business protocol"));
    }

    return List.copyOf(entries);
  }

  public static LoginBatch.Frame byOpcode(int byOpcodeIndex) {
    return load().stream()
        .filter(frame -> frame.opcode() == byOpcodeIndex)
        .findFirst()
        .orElse(null);
  }

  public static record Frame(int idx, int opcode, byte[] body, String name) {
    public String opcodeHex() {
      return "0x" + Integer.toHexString(this.opcode).toUpperCase();
    }
  }
}
