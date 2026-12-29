/* 【职责】在自有领主练习库的两次已登记出手之间读取排名，验证可见贡献总和。
 * 【上下游】真实数据库与原生业务函数；只在排名读取前提交另一名角色的正常伤害。
 * 【不变量】两个连接、一个新实例；查询行和分母必须属于同一快照，不调整任何伤害数值。
 * 【修改指南】保持先后顺序确定；不要用睡眠和随机碰撞代替读写交错。
 */
package org.jfzr.world.zenithboss;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.data.Database;

public final class WorldBossBoardRegression {
  private WorldBossBoardRegression() {}

  public static void concurrentContribution(Database db) throws Exception {
    Instant now = Instant.parse("2026-12-20T12:01:35Z");
    long instance = WorldBossService.spawnInstance(db, 71, 1, "practice", "practice", 1000L,
        now.minusSeconds(5), now.plusSeconds(30)).instanceId();
    hit(db, instance, 101, now);
    hit(db, instance, 102, now);
    var advanced = new AtomicBoolean();
    try (var connection = db.open()) {
      var scheduled = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
          new Class<?>[] {Connection.class}, (proxy, method, arguments) -> {
            if (method.getName().equals("prepareStatement")
                && arguments[0] instanceof String sql && sql.startsWith("SELECT character_id,player_name")
                && advanced.compareAndSet(false, true)) {
              hit(db, instance, 101, now);
            }
            try {
              return method.invoke(connection, arguments);
            } catch (InvocationTargetException failure) {
              throw failure.getCause();
            }
          });
      var rows = WorldBossService.leaderboard(scheduled, instance, 10);
      double sum = rows.stream().mapToDouble(WorldBossService.DamageEntry::sharePercent).sum();
      if (!advanced.get() || rows.size() != 2 || rows.getFirst().totalDamage() != 200
          || Math.abs(sum - 100) > 1e-8) {
        throw new AssertionError("live leaderboard reported a mixed share total: " + sum);
      }
      System.out.println("World boss ordinary two-connection damage total: " + sum + "%");
    }
  }

  public static void main(String[] args) throws Exception {
    try (Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      WorldBossService.ensureSchema(connection);
      seedClaimPractice(connection);
      if (args.length == 1 && "rank".equals(args[0])) {
        verifyRankClaims(connection);
      } else {
        ignoredReceipt(connection);
      }
    }
  }

  private static void seedClaimPractice(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.executeUpdate("INSERT INTO wb_instances(instance_id,boss_index,boss_level,"
          + "stage_id,npc_id,max_hp,current_hp,status,window_start,window_end,finish_character_id)"
          + " VALUES(1,1,1,'practice','practice',1000000,0,'KILLED',1,2,7)");
      statement.executeUpdate("WITH RECURSIVE ids(id) AS (SELECT 1 UNION ALL"
          + " SELECT id+1 FROM ids WHERE id<10003)"
          + " INSERT INTO wb_damage_log(instance_id,character_id,player_name,total_damage,updated_at)"
          + " SELECT 1,id,'practice',CASE WHEN id=10003 THEN 0 ELSE 100 END,"
          + " CASE WHEN id=7 THEN 1 ELSE 2 END FROM ids");
    }
  }

  private static void verifyRankClaims(Connection connection) throws SQLException {
    var board = WorldBossService.leaderboard(connection, 1, 10000);
    Instant now = Instant.ofEpochSecond(2);
    if (board.size() != 10000) {
      throw new AssertionError("practice rank boundary fixture mismatch");
    }
    for (long owner : new long[] {7, 1, 2, 8, 9999, 10000, 10001, 10002, 10003, 19000}) {
      int expected = board.stream().filter(row -> row.characterId() == owner)
          .mapToInt(WorldBossService.DamageEntry::rank).findFirst().orElse(0);
      var result = WorldBossRewards.claimTx(connection, 1, owner, null, now);
      if (result.claimed() != (expected > 0) || result.rank() != expected) {
        throw new AssertionError("rank or cutoff changed for " + owner + ": " + result);
      }
      if (expected > 0 && !WorldBossRewards.claimTx(connection, 1, owner, null, now).alreadyClaimed()) {
        throw new AssertionError("ordinary repeated claim must not grant twice");
      }
      System.out.println(owner + ":" + result);
    }
    System.out.println("World boss real SQLite ranked claim equivalence: PASS");
  }

  private static void ignoredReceipt(Connection connection) throws SQLException {
    Instant now = Instant.ofEpochSecond(2);
    try (var statement = connection.createStatement()) {
      statement.executeUpdate("CREATE TRIGGER deny_practice_claim BEFORE INSERT ON wb_reward_claims"
          + " BEGIN SELECT RAISE(IGNORE); END");
      expectIgnoredClaim(connection, now);
      statement.executeUpdate("DROP TRIGGER deny_practice_claim");
    }
    if (WorldBossService.hasClaimed(connection, 1, 7)) {
      throw new AssertionError("ignored claim unexpectedly wrote a receipt");
    }
    var retry = WorldBossRewards.claimTx(connection, 1, 7, null, now);
    if (!retry.claimed() || retry.rank() != 1 || retry.finishBonusPoints() != 500
        || !WorldBossRewards.claimTx(connection, 1, 7, null, now).alreadyClaimed()) {
      throw new AssertionError("normal retry or duplicate handling changed");
    }
    System.out.println("World boss ignored receipt rejected, real retry and repeat: PASS");
  }

  private static void expectIgnoredClaim(Connection connection, Instant now) throws SQLException {
    try {
      WorldBossRewards.claimTx(connection, 1, 7, null, now);
      throw new AssertionError("unwritten reward was reported as an existing receipt");
    } catch (SQLException failure) {
      if (!failure.getMessage().contains("receipt was not written")) {
        throw failure;
      }
    }
  }

  private static void hit(Database db, long instance, int owner, Instant now) throws Exception {
    var result = WorldBossService.recordDamage(db, instance, owner, "practice", 0, 1, 100, now);
    if (!result.applied() || result.appliedDamage() != 100) {
      throw new AssertionError("ordinary practice contribution did not commit");
    }
  }
}
