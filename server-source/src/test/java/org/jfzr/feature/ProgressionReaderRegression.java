// 【模块职责】验证空奖励面板只读、钱包写失败整笔回滚与重复申领奖励只发一次。
// 【上游入口与下游输出】由常规 PhaseDProgressionRegression 在其自有临时 SQLite 库运行。
// 【线程模型与不变量】事务外的独立连接核对账本、库存及金币；不使用真实玩家存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留第一次读取前后的 schema_version 和失败后重试。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.Database;

public final class ProgressionReaderRegression {
  private static final String CLAIMS = "SELECT count(*) FROM sqlite_master WHERE name='progression_reward_claim'";

  private ProgressionReaderRegression() {}

  public static void emptyReads(Database db) throws Exception {
    try (Connection observer = db.open()) {
      long version = number(observer, "PRAGMA schema_version");
      require(number(observer, CLAIMS) == 0, "fresh character already owns a ledger");
      require(ProgressionRewardGrantor.claimedLevelRewards(db, 1).isEmpty(), "expected no levels");
      require(!claimed(db, 15), "unexpected level claim");
      require(number(observer, CLAIMS) == 0 && number(observer, "PRAGMA schema_version") == version,
          "opening an empty reward panel wrote schema");
    }
    System.out.println("PASS opening empty level-reward panel preserves schema and returns no claims");
  }

  public static void walletFailureAndRetry(Database db) throws Exception {
    String wallet = "SELECT gold FROM game_character WHERE id=1";
    String stones = "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
        + "WHERE character_id=1 AND item_id='Event_Bind_EnhanceStone'";
    try (Connection observer = db.open(); var statement = observer.createStatement()) {
      require(claimed(db, 15) && !claimed(db, 14), "expected independent existing/missing levels");
      long gold = number(observer, wallet);
      long count = number(observer, stones);
      statement.execute("CREATE TRIGGER test_reward_wallet BEFORE UPDATE OF gold ON game_character "
          + "WHEN OLD.id=1 BEGIN SELECT RAISE(ABORT,'normal wallet failure'); END");
      try {
        ProgressionRewardGrantor.grantLevelReward(db, 1, 14);
        throw new AssertionError("wallet failure unexpectedly accepted");
      } catch (SQLException failure) {
        require(failure.getMessage().contains("normal wallet failure"), "wrong SQL failure");
      } finally {
        statement.execute("DROP TRIGGER test_reward_wallet");
      }
      require(!claimed(db, 14) && number(observer, wallet) == gold && number(observer, stones) == count,
          "wallet failure leaked item, claim or gold");
      var granted = ProgressionRewardGrantor.grantLevelReward(db, 1, 14);
      var duplicate = ProgressionRewardGrantor.grantLevelReward(db, 1, 14);
      require(granted.newlyClaimed() && !duplicate.newlyClaimed() && duplicate.items().isEmpty(),
          "retry or duplicate ownership incorrect");
      require(number(observer, wallet) == gold + 14000 && number(observer, stones) == count + 1,
          "retry did not deposit exactly one item and one gold reward");
      require(ProgressionRewardGrantor.claimedLevelRewards(db, 1).equals(List.of(14, 15)),
          "persisted level order or duplicates incorrect");
    }
    System.out.println("PASS wallet failure rolled back item/claim/gold; retry and replay granted exactly once");
  }

  private static boolean claimed(Database db, int level) throws SQLException {
    return ProgressionRewardGrantor.hasClaimed(db, 1, ProgressionRewardGrantor.SCOPE_LEVEL_UP, "lv_" + level);
  }

  private static long number(Connection conn, String sql) throws SQLException {
    try (var statement = conn.createStatement(); var rows = statement.executeQuery(sql)) {
      rows.next();
      return rows.getLong(1);
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
