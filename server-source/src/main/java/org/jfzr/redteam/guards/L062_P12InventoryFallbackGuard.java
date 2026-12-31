/* 【模块职责】拦截 P12 背包系统未实现兜底操作码的在线与未选角请求，强制 fail-closed。
 * 【上游入口与下游输出】供 P12InventoryTransformService.handleInventory 兜底前调用，写入 Result=1 及未解析回包抑制标记。
 * 【线程模型与不变量】无状态纯函数，可在网络事件循环与测试线程并发调用；离线脚本且 characterId>0 时保持放行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改拦截条件或回包抑制策略后运行 InventorySlotOverflowFuzzTest 回归。
 */

package org.jfzr.redteam.guards;

import java.util.Map;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.session.Session;

/**
 * Online fail-closed guard capsule for unimplemented {@code InventorySystem} fallback opcodes in
 * {@code P12InventoryTransformService#handleInventory}.
 *
 * <p>Mirrors {@code P12InventoryTransformService#handleItemTransform}'s online/missing-session
 * rejection while also rejecting unauthenticated {@code characterId <= 0} invocations and
 * suppressing unresolved wire replies whose schema carries no {@code Result} field (for example,
 * {@code 0x3213 RequestItemLockState -> ItemLockStateChangeList}).
 */
public final class L062_P12InventoryFallbackGuard {
  public static final String RESULT_KEY = "Result";
  public static final int RESULT_REJECTED = 1;
  public static final String SUPPRESS_UNRESOLVED_REPLY_KEY = "zenith.suppressUnresolvedReply";

  private L062_P12InventoryFallbackGuard() {}

  /**
   * Evaluates whether an unimplemented {@code InventorySystem} fallback request must be rejected
   * fail-closed before mutating {@code p12_progression_state}.
   *
   * @return {@code true} when the session is null, online ({@code channel() != null}), or
   *     {@code characterId <= 0}; {@code false} for offline script/replay invocations with a
   *     positive {@code characterId}.
   */
  public static boolean rejectUnimplementedOnlineFallback(
      Session clientSession, int characterId, int opcode, Map<String, Object> overrides) {
    if (!shouldReject(clientSession, characterId)) {
      return false;
    }
    if (overrides != null) {
      overrides.put(RESULT_KEY, RESULT_REJECTED);
      if (lacksResultReplyField(opcode)) {
        overrides.put(SUPPRESS_UNRESOLVED_REPLY_KEY, Boolean.TRUE);
      }
    }
    return true;
  }

  private static boolean shouldReject(Session clientSession, int characterId) {
    return clientSession == null || clientSession.channel() != null || characterId <= 0;
  }

  private static boolean lacksResultReplyField(int opcode) {
    P12BinaryWireCodec.RouteSchema route = P12BinaryWireCodec.route(opcode);
    if (route == null) {
      return true;
    }
    if (!route.emitsReply()) {
      return false;
    }
    for (P12BinaryWireCodec.FieldSpec field : route.fields()) {
      if (RESULT_KEY.equals(field.name())) {
        return false;
      }
    }
    return true;
  }
}
