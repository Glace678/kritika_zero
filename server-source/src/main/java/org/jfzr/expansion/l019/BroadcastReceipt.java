// 【模块职责】承载单次全服广播调用的同步扇出回执，记录帧元信息与各类投递/跳过计数。
// 【上游入口与下游输出】由 ServerPushEventBroadcaster.broadcastToAuthenticatedGame 返回，供调用方审计结果。
// 【线程模型与不变量】不可变值对象；跨线程异步投递的最终落盘或二次复核结果以 metricsSnapshot() 为准。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整字段后同步更新 ServerPushEventBroadcaster 与 L019ServerPushEventBroadcasterTest。
package org.jfzr.expansion.l019;

public record BroadcastReceipt(
    int opcode,
    int frameLength,
    int attempted,
    int enqueued,
    int written,
    int skippedIneligible,
    int skippedOnLoopRecheck,
    int droppedUnwritable,
    int droppedRejected) {

  public static BroadcastReceipt empty(int opcode) {
    return new BroadcastReceipt(opcode, 0, 0, 0, 0, 0, 0, 0, 0);
  }
}
