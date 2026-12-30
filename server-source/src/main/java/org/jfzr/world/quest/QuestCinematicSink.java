// 【模块职责】定义在线任务过场事件的可插拔下发槽接口与上下文载荷。
// 【上游入口与下游输出】QuestCinematicDispatcher 在事务提交后投递 DispatchCue；默认由 QuestCinematicRecording 消费。
// 【线程模型与不变量】只读消费已解析事件；实现异常由调用方隔离，绝不阻断或回滚任务状态与奖励。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更签名后同步回归 QuestCinematicDispatcherRegression 与 QuestCinematicLocalJfrSmoke。

package org.jfzr.world.quest;

import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

@FunctionalInterface
public interface QuestCinematicSink {
  void emit(Context context, QuestCinematicDispatcher.DispatchCue cue);

  record Context(
      GameContext gameContext,
      Session session,
      CharacterDao.Character character,
      boolean fresh) {}
}
