// 【职责】验证 DailyReviveStore 读写异常传播、时钟回拨保护与 DailyGrants.accountLevel 单事务原子性。
// 【上下游】使用隔离 SQLite 库覆盖 FeatureDb 复活/特权/日切读写与 DailyGrants.accountLevel 并发及回滚路径。
// 【不变量】缺失行返回 0L 或 null 且缺失角色 404 不报错；SQL 故障一律抛出 IllegalStateException；时钟回拨不补发；并发日切 VIP 仅发 1 次。
// 【复核】分别覆盖正常行、缺失行、5 处写方法 SQL 故障、refreshDailyRevive 回拨、VIP 并发与失败回滚重试。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.data.Database;

public final class DailyReviveStoreRegression {
  private static void expect(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }

  private static void expectSqlFailure(Runnable action, String expectedToken, String label) {
    try {
      action.run();
    } catch (IllegalStateException failure) {
      expect(
          failure.getCause() instanceof SQLException,
          label + " should wrap SQLException, got: " + failure.getCause());
      expect(
          failure.getMessage() != null && failure.getMessage().contains(expectedToken),
          label + " message should mention " + expectedToken + ", got: " + failure.getMessage());
      return;
    }
    throw new AssertionError(label + " should throw IllegalStateException on SQL failure");
  }

  private static void seedSchema(Connection connection) throws Exception {
    try (var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, daily_time TEXT)");
      sql.execute(
          """
          CREATE TABLE game_character(
            id INTEGER PRIMARY KEY,
            account_id INTEGER,
            revive_stone INTEGER NOT NULL DEFAULT 0,
            revive_stone_daily INTEGER NOT NULL DEFAULT 0,
            revive_stone_pccafe INTEGER NOT NULL DEFAULT 0,
            revive_daily_date TEXT,
            daily_time TEXT
          )
          """);
      sql.execute(
          """
          CREATE TABLE account_vip(
            account_id INTEGER PRIMARY KEY,
            vip_point INTEGER,
            vip_step INTEGER,
            last_daily_grant TEXT,
            noble_ticket_expire TEXT,
            membership_expire TEXT,
            updated_at TEXT
          )
          """);
      sql.execute(
          "CREATE TABLE character_vip_reward(character_id INTEGER, step INTEGER,"
              + " PRIMARY KEY(character_id, step))");
      sql.execute("INSERT INTO account(id, daily_time) VALUES(77, '2026-12-27 08:00:00')");
      sql.execute(
          "INSERT INTO game_character(id, account_id, revive_stone, revive_stone_daily,"
              + " revive_stone_pccafe, revive_daily_date, daily_time)"
              + " VALUES(7, 77, 11, 3, 5, '2026-12-27', '2026-12-27 08:00:00')");
      sql.execute(
          "INSERT INTO account_vip(account_id, vip_point, vip_step, noble_ticket_expire)"
              + " VALUES(77, 95, 1, '2027-01-01 00:00:00')");
    }
  }

  private static void verifyNormalAndMissingRows(FeatureDb owner) {
    expect(owner.reviveStone(7) == 11L, "reviveStone normal row mismatch");
    expect(owner.reviveDaily(7) == 3L, "reviveDaily normal row mismatch");
    expect(owner.revivePcCafe(7) == 5L, "revivePcCafe normal row mismatch");
    expect(owner.accountIdOf(7) == 77L, "accountIdOf normal row mismatch");
    expect(
        "2027-01-01 00:00:00".equals(owner.nobleTicket(77)), "nobleTicket normal row mismatch");
    expect(
        "2026-12-27 08:00:00".equals(owner.dailyTime("account", 77)),
        "dailyTime normal row mismatch");

    expect(owner.reviveStone(404) == 0L, "reviveStone missing row should return 0L");
    expect(owner.reviveDaily(404) == 0L, "reviveDaily missing row should return 0L");
    expect(owner.revivePcCafe(404) == 0L, "revivePcCafe missing row should return 0L");
    expect(owner.accountIdOf(404) == 0L, "accountIdOf missing row should return 0L");
    expect(owner.nobleTicket(404) == null, "nobleTicket missing row should return null");
    expect(owner.dailyTime("account", 404) == null, "dailyTime missing row should return null");
    expect(
        Arrays.equals(owner.consumeRevive(404), new long[] {0L, 0L}),
        "consumeRevive missing role 404 should return [0, 0]");
    expect(
        owner.refreshDailyRevive(404, 9, "fixture-day") == 0L,
        "refreshDailyRevive missing role 404 should return 0");
  }

  private static void verifyRefreshClockRollbackGuard(Connection connection, FeatureDb owner)
      throws Exception {
    try (var sql = connection.createStatement()) {
      sql.execute("UPDATE game_character SET revive_stone_daily=1 WHERE id=7");
    }
    expect(
        owner.refreshDailyRevive(7, 9, "2026-12-26") == 1L,
        "clock rollback to earlier day must keep existing revive count");
    expect(
        owner.reviveDaily(7) == 1L,
        "clock rollback must not overwrite revive_stone_daily");
    expect(
        owner.refreshDailyRevive(7, 9, "2026-12-27") == 1L,
        "same day refresh must keep existing revive count");
    expect(
        owner.refreshDailyRevive(7, 4, "2026-12-28") == 4L,
        "strictly later business day should refresh revive count");
    expect(
        owner.refreshDailyRevive(7, 9, "2026-12-27") == 4L,
        "clock rollback after advancing day must keep new revive count");
  }

  private static int rewardCount(Connection connection) throws Exception {
    try (var sql = connection.createStatement();
        var rows = sql.executeQuery("SELECT COUNT(*) FROM character_vip_reward")) {
      return rows.next() ? rows.getInt(1) : 0;
    }
  }

  private static void verifySqlFailuresAndAccountLevelGuard(
      Connection connection, FeatureDb owner, FeatureService service) throws Exception {
    try (var sql = connection.createStatement()) {
      sql.execute("DROP TABLE account");
    }
    expectSqlFailure(() -> owner.dailyTime("account", 77), "account.daily_time", "dailyTime");
    expectSqlFailure(
        () -> owner.setDailyTime("account", 77, "2026-12-28 08:00:00"),
        "account.daily_time",
        "setDailyTime");

    DailyGrants.accountLevel(service, owner, 77);
    var vipAfterReadFailure = owner.vip(77);
    expect(
        vipAfterReadFailure != null
            && vipAfterReadFailure.point() == 95
            && vipAfterReadFailure.lastDaily() == null
            && rewardCount(connection) == 0,
        "accountLevel must not trigger daily VIP grant when dailyTime fails");

    try (var sql = connection.createStatement()) {
      sql.execute("DROP TABLE account_vip");
      sql.execute("DROP TABLE game_character");
    }
    expectSqlFailure(
        () -> owner.nobleTicket(77), "account_vip.noble_ticket_expire", "nobleTicket");
    expectSqlFailure(() -> owner.reviveStone(7), "revive_stone", "reviveStone");
    expectSqlFailure(() -> owner.reviveDaily(7), "revive_stone_daily", "reviveDaily");
    expectSqlFailure(() -> owner.revivePcCafe(7), "revive_stone_pccafe", "revivePcCafe");
    expectSqlFailure(() -> owner.accountIdOf(7), "account_id", "accountIdOf");
    expectSqlFailure(
        () -> owner.refreshDailyRevive(7, 3, "2026-12-29"),
        "revive_stone_daily",
        "refreshDailyRevive");
    expectSqlFailure(
        () -> owner.dailyRevival(7, LocalDateTime.of(2026, 12, 29, 8, 0)),
        "daily revival",
        "dailyRevival");
    expectSqlFailure(() -> owner.consumeRevive(7), "consume revive", "consumeRevive");
    expectSqlFailure(
        () -> owner.setDailyRevive(7, 3, "2026-12-29"),
        "revive_stone_daily",
        "setDailyRevive");
  }

  private static void verifyAtomicAccountLevelVipGrant(Path baseDir) throws Exception {
    Path atomicDb = baseDir.resolve("atomic-vip.db");
    LocalDateTime stamp = LocalDateTime.of(2026, 12, 28, 8, 0, 0);
    try (var database = new Database(atomicDb.toString());
        var connection = database.open()) {
      seedSchema(connection);
      try (var sql = connection.createStatement()) {
        sql.execute("UPDATE account SET daily_time=NULL WHERE id=77");
        sql.execute("UPDATE account_vip SET noble_ticket_expire=NULL WHERE account_id=77");
        sql.execute(
            """
            CREATE TRIGGER abort_vip_receipt BEFORE INSERT ON character_vip_reward
            BEGIN SELECT RAISE(ABORT, 'simulated vip failure'); END
            """);
      }
      var owner = new FeatureDb(database);
      var service = new FeatureService(owner);

      expectSqlFailure(
          () -> DailyGrants.accountLevel(service, owner, 77, stamp),
          "Daily account grant rolled back",
          "accountLevel vip failure");
      expect(
          owner.dailyTime("account", 77) == null
              && owner.vip(77).point() == 95
              && owner.vip(77).lastDaily() == null
              && rewardCount(connection) == 0,
          "VIP failure must roll back account.daily_time and VIP state");

      try (var sql = connection.createStatement()) {
        sql.execute("DROP TRIGGER abort_vip_receipt");
        sql.execute(
            """
            CREATE TRIGGER abort_account_daily_time BEFORE UPDATE OF daily_time ON account
            BEGIN SELECT RAISE(ABORT, 'simulated account.daily_time failure'); END
            """);
      }
      expectSqlFailure(
          () -> DailyGrants.accountLevel(service, owner, 77, stamp),
          "Daily account grant rolled back",
          "accountLevel daily_time failure");
      expect(
          owner.dailyTime("account", 77) == null
              && owner.vip(77).point() == 95
              && owner.vip(77).lastDaily() == null
              && rewardCount(connection) == 0,
          "account.daily_time failure must roll back VIP points and receipts in the same txn");

      try (var sql = connection.createStatement()) {
        sql.execute("DROP TRIGGER abort_account_daily_time");
      }

      int workers = 6;
      CountDownLatch gate = new CountDownLatch(1);
      List<Future<Boolean>> results = new ArrayList<>();
      try (var pool = Executors.newFixedThreadPool(workers)) {
        for (int i = 0; i < workers; i++) {
          results.add(
              pool.submit(
                  () -> {
                    gate.await();
                    return DailyGrants.accountLevel(service, owner, 77, stamp);
                  }));
        }
        gate.countDown();
        int grantedCount = 0;
        for (Future<Boolean> result : results) {
          if (result.get()) {
            grantedCount++;
          }
        }
        expect(
            grantedCount == 1,
            "concurrent accountLevel must grant VIP strictly once, got: " + grantedCount);
      }

      var vipAfter = owner.vip(77);
      expect(
          vipAfter.point() == 105
              && vipAfter.step() == 2
              && "2026-12-28".equals(vipAfter.lastDaily())
              && "2026-12-28 08:00:00".equals(owner.dailyTime("account", 77))
              && rewardCount(connection) == 2,
          "concurrent retry should commit VIP points, step receipts and account.daily_time once");

      expect(
          !DailyGrants.accountLevel(service, owner, 77, stamp.minusDays(1)),
          "clock rollback on accountLevel must not re-grant VIP");
      expect(owner.vip(77).point() == 105, "clock rollback changed VIP points");
    }
  }

  public static void main(String[] args) throws Exception {
    Path dbPath =
        args.length > 0
            ? Path.of(args[0])
            : Files.createTempDirectory("daily-revive-store-").resolve("fixture.db");
    Path baseDir = dbPath.toAbsolutePath().getParent();
    try (var database = new Database(dbPath.toString());
        var connection = database.open()) {
      seedSchema(connection);
      var owner = new FeatureDb(database);
      verifyNormalAndMissingRows(owner);
      verifyRefreshClockRollbackGuard(connection, owner);
      verifySqlFailuresAndAccountLevelGuard(connection, owner, new FeatureService(owner));
    }
    verifyAtomicAccountLevelVipGrant(baseDir);
    System.out.println(
        "PASS DailyReviveStore SQL failure propagation, clock-rollback guard,"
            + " and DailyGrants.accountLevel single-transaction atomicity");
  }
}
