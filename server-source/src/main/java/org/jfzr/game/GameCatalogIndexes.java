// 【模块职责】管理任务索引与已预载关卡目录的发布。
// 【上游入口与下游输出】GameContext 提供数据源，向角色和关卡查询返回索引。
// 【线程模型与不变量】完整构建后原子发布关卡目录；按原规则懒加载任务数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】改缓存时验证无半初始化数据，不把必要工作挪至监听之后。
// Lazy quest data and atomic publication of the preloaded stage index.
package org.jfzr.game;

import java.sql.SQLException;
import org.jfzr.data.dao.QuestRuntimeDao;

final class GameCatalogIndexes {
  private volatile QuestRuntimeDao stageQuestRuntime;
  private volatile StageEntryIndex stageEntryIndex;
  private final GameContext context;
  GameCatalogIndexes(GameContext context) { this.context = context; }

  QuestRuntimeDao stageQuestRuntime() {
    // GameHandler owns the first QuestSync before listener startup. Short-lived
    // QuestSync helpers (for example, level-up restore) must never rebuild this.
    QuestRuntimeDao current = this.stageQuestRuntime;
    if (current != null) {
      return current;
    }

    synchronized (context) {
      if (this.stageQuestRuntime == null) {
        this.stageQuestRuntime = new QuestRuntimeDao(context.database(), true);
      }
      return this.stageQuestRuntime;
    }
  }

  /** Static SDB only. Run after import/migrations and before accepting the first session. */
  void preloadStages() throws SQLException {
    if (stageEntryIndex != null || Boolean.getBoolean("jfzr.p14.stageSqlFallback")) {
      return;
    }

    StageEntryIndex snapshot;
    try (var connection = context.database().open()) {
      snapshot = StageEntryIndex.read(connection);
      context.stageInfos().preloadExploration(connection);
      if (snapshot != null) {
        context.stageInfos().preloadStartingPositions(connection);
      }
    }

    if (snapshot != null && Boolean.getBoolean("jfzr.p9.physics")) {
      org.jfzr.physics.StagePreloadCache.get(context.database());
    }
    stageEntryIndex = snapshot;
  }

  StageEntryIndex stageEntryIndex() {
    return stageEntryIndex;
  }

  void accept(QuestRuntimeDao ready) {
    stageQuestRuntime = ready;
  }
}
