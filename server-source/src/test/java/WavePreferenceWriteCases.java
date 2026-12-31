// 【模块职责】验证 P12 偏好、计数与团队副本写事务的真实 SQLite 回执。
// 【上游入口与下游输出】PhaseDProgressionRegression 在独占合成数据库的两个写入通道调用。
// 【线程模型与不变量】只使用测试角色 31；失败行不应报告成功，随后正常重试必须可见。
// 【安全修改指南】不接触实际存档：用临时触发器模拟写入未发生及独立读回。
import java.sql.Connection;
import java.sql.Statement;
import java.sql.SQLException;
import java.util.List;
import java.util.function.Supplier;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.RaidInstanceService;

final class WavePreferenceWriteCases {
  private record WriteCase(String table, Runnable first, Runnable next, Supplier<String> read) {}

  static void check(Database database, P12WaveStateDao states, boolean batched) throws Exception {
    var cases = List.of(
        new WriteCase("p12_player_preferences",
            () -> states.putPreference(31, "motion", "first"),
            () -> states.putPreference(31, "motion", "next"),
            () -> states.getPreference(31, "motion", "missing")),
        new WriteCase("p12_progression_state",
            () -> states.upsertProgressionState(31, "progress", "first", 3),
            () -> states.upsertProgressionState(31, "progress", "next", 7),
            () -> states.loadProgressionValue(31, "progress", "missing")),
        new WriteCase("p12_autobattle_session",
            () -> states.upsertAutoBattle(31, "stage", "first", 3),
            () -> states.upsertAutoBattle(31, "stage", "next", 7),
            () -> autoBattleStatus(database)));
    for (var entry : cases) {
      exercise(database, entry);
    }
    require(states.loadProgressionLevel(31, "progress", 0) == 7, "progress count");
    System.out.println("WAVE_STATE_RECEIPTS writes=6 faults=6 retries=6");
    verifyCounterReceipts(states, batched);
    verifyAtomicWork(database, states);
    verifyRaidColumnRefresh(database, states);
  }

  private static void verifyRaidColumnRefresh(Database database, P12WaveStateDao states) throws Exception {
    String region = "WAVE_STORAGE_TEST";
    RaidInstanceService.configureEntryRequirement(states, region, 60, 10000);
    execute(database, "ALTER TABLE raid_member DROP COLUMN village_dps");
    RaidInstanceService.configureEntryRequirement(states, region, 65, 12000);
    try (var db = database.open(); var query = db.createStatement();
        var rows = query.executeQuery("SELECT count(*) FROM pragma_table_info('raid_member') WHERE name='village_dps'")) {
      require(rows.next() && rows.getInt(1) == 1, "changed raid schema did not restore the missing column");
    }
    var stored = RaidInstanceService.entryRequirement(states, region);
    require(stored.minLevel() == 65 && stored.minOverPower() == 12000, "write after raid migration");
  }

  private static void verifyAtomicWork(Database database, P12WaveStateDao states) throws Exception {
    execute(database, "CREATE TABLE ordinary_atomic_work(id INTEGER PRIMARY KEY)");
    int first = states.runAtomic(true, db -> writeAtomic(db, 1));
    require(first == 1, "ordinary atomic result");
    try {
      states.runAtomic(true, db -> {
        writeAtomic(db, 2);
        throw new P12WaveStateDao.BusinessRejectionException("ordinary rollback");
      });
      throw new AssertionError("business rejection swallowed");
    } catch (P12WaveStateDao.BusinessRejectionException expected) {
      require(expected.getMessage().equals("ordinary rollback"), "business error changed");
    }
    try {
      states.runAtomic(false, db -> {
        writeAtomic(db, 2);
        return writeAtomic(db, 1);
      });
      throw new AssertionError("SQL failure swallowed");
    } catch (IllegalStateException expected) {
      require(expected.getMessage().startsWith("P12 atomic "), "SQL error changed");
    }
    require(atomicCount(database) == 1, "partial atomic write survived");
    require(states.runAtomic(false, db -> writeAtomic(db, 2)) == 1, "normal retry");
    require(atomicCount(database) == 2, "normal retry not stored");
    System.out.println("WAVE_ATOMIC_WORK business and SQL rollback, normal retry exact");
  }

  private static int writeAtomic(Connection db, int id) throws SQLException {
    try (var insert = db.prepareStatement("INSERT INTO ordinary_atomic_work VALUES(?)")) {
      insert.setInt(1, id);
      return insert.executeUpdate();
    }
  }

  private static long atomicCount(Database database) throws SQLException {
    try (var db = database.open();
        var query = db.createStatement();
        var rows = query.executeQuery("SELECT count(*) FROM ordinary_atomic_work")) {
      require(rows.next(), "atomic count");
      return rows.getLong(1);
    }
  }

  private static void exercise(Database database, WriteCase entry) throws Exception {
    fault(database, entry, "INSERT", entry.first(), "missing");
    entry.first().run();
    require(entry.read().get().equals("first"), entry.table() + " first retry");
    fault(database, entry, "UPDATE", entry.next(), "first");
    entry.next().run();
    require(entry.read().get().equals("next"), entry.table() + " next retry");
  }

  private static void fault(Database database, WriteCase entry, String operation,
      Runnable write, String expected) throws Exception {
    execute(database, "CREATE TRIGGER state_write_unavailable BEFORE " + operation
        + " ON " + entry.table() + " BEGIN SELECT RAISE(IGNORE); END");
    boolean rejected = false;
    try {
      write.run();
    } catch (IllegalStateException failure) {
      rejected = failure.getCause() instanceof SQLException;
    } finally {
      execute(database, "DROP TRIGGER state_write_unavailable");
    }
    require(rejected, entry.table() + " must report incomplete " + operation);
    require(entry.read().get().equals(expected), entry.table() + " unchanged on failed write");
  }

  private static void execute(Database database, String sql) throws Exception {
    try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static String autoBattleStatus(Database database) {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement();
        var rows = statement.executeQuery("SELECT status, clear_count FROM p12_autobattle_session WHERE character_id=31")) {
      if (!rows.next()) {
        return "missing";
      }
      String status = rows.getString(1);
      require(rows.getInt(2) == (status.equals("first") ? 3 : 7), "autobattle count");
      return status;
    } catch (SQLException failure) {
      throw new IllegalStateException(failure);
    }
  }

  private static void verifyCounterReceipts(P12WaveStateDao states, boolean batched) throws Exception {
    int threads = 6;
    int rounds = 24;
    var gate = new java.util.concurrent.CountDownLatch(1);
    var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
    var futures = new java.util.ArrayList<java.util.concurrent.Future<int[][]>>();
    try {
      for (int worker = 0; worker < threads; worker++) {
        futures.add(pool.submit(() -> {
          gate.await();
          int[][] receipts = new int[3][rounds];
          for (int round = 0; round < rounds; round++) {
            receipts[0][round] = states.incrementProgressionLevel(17, "rank", "ready", 1);
            receipts[1][round] = states.incrementEventProgress(17, "daily", 1);
            receipts[2][round] = states.grantEntitlement(17, "gift", 1, 0);
          }
          return receipts;
        }));
      }
      gate.countDown();
      var progression = new java.util.HashSet<Integer>();
      var event = new java.util.HashSet<Integer>();
      var gifts = new java.util.HashSet<Integer>();
      for (var future : futures) {
        int[][] receipt = future.get(45, java.util.concurrent.TimeUnit.SECONDS);
        for (int level : receipt[0]) {
          progression.add(level);
        }
        for (int total : receipt[1]) {
          event.add(total);
        }
        for (int quantity : receipt[2]) {
          gifts.add(quantity);
        }
      }
      int total = threads * rounds;
      System.out.println("WAVE_RECEIPTS batched=" + batched + " levels=" + progression.size()
          + " events=" + event.size() + " gifts=" + gifts.size() + " writesPerCounter=" + total);
      for (int ordinal = 1; ordinal <= total; ordinal++) {
        require(progression.contains(ordinal) && event.contains(ordinal) && gifts.contains(ordinal),
            "each writer gets its own count");
      }
      require(states.loadProgressionLevel(17, "rank", 0) == total
          && states.loadEventProgress(17, "daily") == total, "final counters equal committed increments");
    } finally {
      pool.shutdownNow();
      require(pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS), "counter workers stopped");
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
