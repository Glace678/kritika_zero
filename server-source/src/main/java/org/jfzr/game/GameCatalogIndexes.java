// 【模块职责】管理任务索引与已预载关卡目录的发布。
// 【上游入口与下游输出】GameContext 提供数据源，向角色和关卡查询返回索引。
// 【线程模型与不变量】完整构建后原子发布关卡目录；按原规则懒加载任务数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】改缓存时验证无半初始化数据，不把必要工作挪至监听之后。
// Lazy quest data and atomic publication of the preloaded stage index.
package org.jfzr.game;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.TransactionRollback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.jfzr.data.dao.QuestRuntimeDao;

final class GameCatalogIndexes {
  private static final Logger log = LoggerFactory.getLogger(GameCatalogIndexes.class);
  private volatile QuestRuntimeDao stageQuestRuntime;
  private volatile StageEntryIndex stageEntryIndex;
  private volatile Throwable preloadFailure;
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
    Throwable priorFailure = preloadFailure;
    if (priorFailure != null) {
      throw new IllegalStateException("Stage catalog preload previously failed", priorFailure);
    }
    if (stageEntryIndex != null || Boolean.getBoolean("jfzr.p14.stageSqlFallback")) {
      return;
    }

    StageEntryIndex snapshot;
    try {
      snapshot = loadStageSnapshot();
    } catch (SQLException | RuntimeException | Error failure) {
      preloadFailure = failure;
      throw failure;
    }
    stageEntryIndex = snapshot;
    if (snapshot == null) {
      log.info("[stage-entry] No compatible static stage index; using the SQL reader");
    } else {
      log.info("[stage-entry] Ready before listeners: {} distinct stages", snapshot.stageCount());
    }
  }

  private StageEntryIndex loadStageSnapshot() throws SQLException {
    StageEntryIndex snapshot;
    try (var connection = context.database().open()) {
      snapshot = preloadStageProjection(connection, context.stageInfos());
    }
    if (snapshot != null && Boolean.getBoolean("jfzr.p9.physics")) {
      org.jfzr.physics.StagePreloadCache.get(context.database());
    }
    return snapshot;
  }

  // This is a fresh dedicated startup connection. Headers and spawn positions must describe one catalog.
  static StageEntryIndex preloadStageProjection(Connection connection, StageInfoDao stageInfos)
      throws SQLException {
    connection.setAutoCommit(false);
    try {
      var snapshot = StageEntryIndex.read(connection);
      stageInfos.preloadExploration(connection);
      if (snapshot != null) {
        stageInfos.preloadStartingPositions(connection);
      }
      connection.commit();
      return snapshot;
    } catch (SQLException | RuntimeException failure) {
      TransactionRollback.connection(connection, failure);
      throw failure;
    }
  }

  StageEntryIndex stageEntryIndex() {
    return stageEntryIndex;
  }

  void accept(QuestRuntimeDao ready) {
    stageQuestRuntime = ready;
  }
}
