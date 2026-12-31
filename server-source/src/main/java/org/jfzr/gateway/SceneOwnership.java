// 【模块职责】验证创建角色包中的无符号序号确实属于当前场景。
// 【上游入口与下游输出】GameHandler 从 RoleBusinessFrames 取得 0x1DD9；校验通过后才允许发布身份。
// 【线程模型与不变量】无共享变量；缺体、内存身份为空或线序号不匹配都拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改原生身份帧布局时重跑 ZenithIdentityRegression 和 gameplay_e2e.py。
package org.jfzr.gateway;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.jfzr.session.Session;

public final class SceneOwnership {
  private SceneOwnership() {
    throw new AssertionError("No instances");
  }

  public static boolean matches(int expectedSerial, byte[] body) {
    if (expectedSerial == 0 || body == null || body.length < 8) {
      return false;
    }
    int actual = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getInt(4);
    return expectedSerial == actual;
  }

  public static SceneTransitionGate.TransitionDecision verifyWithEpoch(
      SceneTransitionGate gate,
      Session session,
      int expectedSerial,
      byte[] body,
      long packetEpoch,
      SceneTransitionGate.ScenePolicy policy) {
    SceneTransitionGate activeGate = gate != null ? gate : SceneTransitionGate.DEFAULT;
    SceneTransitionGate.TransitionDecision epochDecision =
        activeGate.validateInFlight(session, packetEpoch, policy);
    if (!epochDecision.allowed()) {
      return epochDecision;
    }
    if (!matches(expectedSerial, body)) {
      return SceneTransitionGate.TransitionDecision.deny(
          SceneTransitionGate.DenyReason.OWNERSHIP_MISMATCH,
          epochDecision.currentEpoch(),
          packetEpoch,
          epochDecision.phase(),
          epochDecision.transitioning());
    }
    return epochDecision;
  }

  public static boolean matchesSessionEpoch(
      SceneTransitionGate gate,
      Session session,
      int expectedSerial,
      byte[] body,
      long packetEpoch,
      SceneTransitionGate.ScenePolicy policy) {
    return verifyWithEpoch(gate, session, expectedSerial, body, packetEpoch, policy).allowed();
  }
}
