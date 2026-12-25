/* 【职责】在自有领主练习库的两次已登记出手之间读取排名，验证可见贡献总和。
 * 【上下游】真实数据库与原生业务函数；只在排名读取前提交另一名角色的正常伤害。
 * 【不变量】两个连接、一个新实例；查询行和分母必须属于同一快照，不调整任何伤害数值。
 * 【修改指南】保持先后顺序确定；不要用睡眠和随机碰撞代替读写交错。
 */
package org.jfzr.world.zenithboss;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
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

  private static void hit(Database db, long instance, int owner, Instant now) throws Exception {
    var result = WorldBossService.recordDamage(db, instance, owner, "practice", 0, 1, 100, now);
    if (!result.applied() || result.appliedDamage() != 100) {
      throw new AssertionError("ordinary practice contribution did not commit");
    }
  }
}
