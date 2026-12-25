// 【职责】从现有账号登录与角色就绪共享的每日服务验证积分和角色阶段回执。
// 【上下游】W03 仅创建隔离 SQLite 账号，调用正常 DailyGrants.accountLevel 与 FeatureService。
// 【不变量】回执写入中断时不推进账号日与积分，重试不重复计算，不给其他账号记账。
// 【复核】两个本账号角色各两级、另一个账号、当天重入和刷新后的角色阶段回执。
package org.jfzr.feature;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;

public final class DailyVipGrantRegression {
  private static void expect(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }

  private static void create(Connection connection) throws Exception {
    try (var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY,daily_time TEXT)");
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER)");
      sql.execute("""
          CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,vip_point INTEGER,vip_step INTEGER,
            last_daily_grant TEXT,noble_ticket_expire TEXT,membership_expire TEXT,updated_at TEXT)
          """);
      sql.execute("CREATE TABLE character_vip_reward(character_id INTEGER,step INTEGER,PRIMARY KEY(character_id,step))");
      sql.execute("INSERT INTO account(id) VALUES(77),(78)");
      sql.execute("INSERT INTO game_character VALUES(701,77),(702,77),(780,78)");
      sql.execute("INSERT INTO account_vip(account_id,vip_point,vip_step) VALUES(77,95,1)");
      sql.execute("""
          CREATE TRIGGER fixture_receipt_offline BEFORE INSERT ON character_vip_reward
          WHEN NEW.character_id=702 AND NEW.step=2 BEGIN SELECT RAISE(ABORT,'fixture daily ledger offline'); END
          """);
    }
  }

  private static List<String> receipts(Connection connection) throws Exception {
    var output = new ArrayList<String>();
    try (var sql = connection.createStatement();
        var rows = sql.executeQuery("SELECT character_id,step FROM character_vip_reward ORDER BY character_id,step")) {
      while (rows.next()) {
        output.add(rows.getInt(1) + ":" + rows.getInt(2));
      }
    }
    return output;
  }

  private static void check(Connection connection, FeatureDb owner, FeatureService service) throws Exception {
    DailyGrants.accountLevel(service, owner, 77);
    var first = owner.vip(77);
    expect(first.point() == 95 && first.lastDaily() == null && receipts(connection).isEmpty(),
        "daily points or day marker committed without the matching role receipts");
    expect(owner.dailyTime("account", 77) == null, "daily-time marker advanced despite rollback");
    try (var sql = connection.createStatement()) {
      sql.execute("DROP TRIGGER fixture_receipt_offline");
    }
    DailyGrants.accountLevel(service, owner, 77);
    var granted = owner.vip(77);
    var all = List.of("701:1", "701:2", "702:1", "702:2");
    expect(granted.point() == 105 && granted.step() == 2, "original daily points or threshold changed");
    expect(receipts(connection).equals(all), "missing role, duplicate step or other account credited");
    expect(owner.dailyTime("account", 77) != null && granted.lastDaily() != null, "missing committed day markers");
    DailyGrants.accountLevel(service, owner, 77);
    expect(!service.dailyVip(77), "character-ready route duplicated today's grant");
    expect(owner.vip(77).point() == 105 && receipts(connection).equals(all), "same day replay changed ledger values");
  }

  public static void main(String[] args) throws Exception {
    try (var database = new Database(Path.of(args[0]).toString()); var connection = database.open()) {
      create(connection);
      var owner = new FeatureDb(database);
      check(connection, owner, new FeatureService(owner));
    }
    System.out.println("PASS daily point/role receipt transaction, login retry and same-day replay");
  }
}
