// 【模块职责】在独立内存 SQLite 里核对正常关卡奖励的提交、重复回执和存储故障回滚。
// 【上游入口与下游输出】直接走 StageClearRewards 的生产事务；不连接游戏或访问任何正式角色。
// 【线程模型与不变量】同一连接顺序执行；只有真实提交的奖励才可留下对应账本。
// 【安全修改指南（供人类与轻量 AI 阅读）】不要为通过回归而更改关卡底值，或把假的经验库做成默认后备。
package org.jfzr.handler;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

public final class StageClearRewardsRegression {
  private static final byte[] CLEAR = new byte[4];

  public static void main(String[] args) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:"); var sql = db.createStatement()) {
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
      sql.execute("INSERT INTO game_character VALUES (7,100)");
      sql.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClearExp INTEGER, ClearGold INTEGER)");
      sql.execute("INSERT INTO StageInfo VALUES(1,'training',0,7)");
      var first = StageClearRewards.commit(db, 7, "run1", "training", "NORMAL", 2, CLEAR);
      if (!first.committed() || first.goldBefore() != 100 || first.goldAfter() != 107) {
        throw new AssertionError("Normal stage clear did not award seven gold");
      }
      var twice = StageClearRewards.commit(db, 7, "run1", "training", "NORMAL", 2, CLEAR);
      if (!twice.alreadyCleared() || twice.committed()) {
        throw new AssertionError("Repeated clear wrote another award");
      }
      sql.execute("UPDATE StageInfo SET ClearExp=8");
      try {
        // This temporary DB intentionally has no progression table. Gold must not outlive that failure.
        StageClearRewards.commit(db, 7, "run2", "training", "NORMAL", 2, CLEAR);
        throw new AssertionError("Unavailable XP storage produced a success");
      } catch (SQLException expected) {
        if (expected.getMessage() == null || expected.getMessage().isBlank()) {
          throw new AssertionError("Storage cause missing", expected);
        }
      }
      if (scalar(db, "SELECT gold FROM game_character WHERE id=7") != 107
          || scalar(db, "SELECT count(*) FROM stage_clear_commit") != 1) {
        throw new AssertionError("A failed settlement left gold or a partial receipt");
      }
    }
    System.out.println("PASS: credit, duplicate, failed XP rolls back both gold and clear receipt");
  }

  private static long scalar(Connection db, String query) throws SQLException {
    try (var sql = db.createStatement(); var rows = sql.executeQuery(query)) {
      if (!rows.next()) {
        throw new AssertionError("Expected a result");
      }
      return rows.getLong(1);
    }
  }
}
