// 【模块职责】定义显隐落盘后的可选 AOI 外观广播回调契约。
// 【上游入口与下游输出】L015VisibilityCommitPipeline 在实质变更提交且单快照发布后回调；下游接入城镇广播器。
// 【线程模型与不变量】仅在实质变更落盘后触发一次；幂等短路或限流丢弃不得触发回调。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更回调签名须同步更新 L015VisibilityCommitPipeline 与 L015VisibilityGuardTest。

package org.jfzr.expansion.l015;

import org.jfzr.game.GameContext;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;

/** Optional downstream broadcast hook invoked after a committed visibility change. */
@FunctionalInterface
public interface L015AppearanceBroadcastCoordinator {
  void onAppearanceChanged(
      GameContext context, Session session, RoleBusinessFrames.Snapshot snapshot, int opcode);
}
