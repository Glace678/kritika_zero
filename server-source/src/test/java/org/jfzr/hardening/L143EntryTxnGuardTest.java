// 【模块职责】独立验证 StageEntryResourceTxn 的提交后/失败回滚钩子、日限回城点归属校验与疲劳配置容错解析。
// 【上游入口与下游输出】直接调用 StageEntryResourceTxn.execute 与 fatigueCostForStage，使用隔离临时 SQLite 库验证状态。
// 【线程模型与不变量】单线程隔离临时库运行，结束时删除临时目录，不依赖真实存档或外部服务器进程。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增用例需保持临时库自包含，不修改 Database.java 或跨包业务路由。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;

public final class L143EntryTxnGuardTest {
  private static final LocalDate DAY = LocalDate.of(2026, 12, 30);
  private static final String VILLAGE = "TestVillage";
  private static final String OTHER_VILLAGE = "OtherVillage";
  private static final String STAGE_DAILY = "TestStageDaily";
  private static final VipEffectsDao.Active VIP =
      new VipEffectsDao.Active(1, "BRONZE", false, Map.of());
  private static final ParallelMazeRules.EntryCheck NO_MAZE =
      new ParallelMazeRules.EntryCheck(true, "", null, 0, 0, false);

  private L143EntryTxnGuardTest() {}

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("l143-entry-txn-guard-");
    Path dbPath = tempRoot.resolve("guard.sqlite");
    Path resRoot = Files.createDirectories(tempRoot.resolve("resources"));
    try (Database db = new Database(dbPath.toString())) {
      prepareSchema(db);
      StageInfoDao stageInfos =
          new StageInfoDao(db, WaveSpawner.prepareResourceRoot(resRoot.toString()));
      testCommitFailureTriggersOnCommitFailureAndSkipsAfterCommit(db, stageInfos, resRoot);
      testCommitFailureHookExceptionIsSuppressed(db, stageInfos, resRoot);
      testCommitSuccessTriggersAfterCommitAndLegacyOverload(db, stageInfos, resRoot);
      testBeforeCommitFailureSkipsCommitHooks(db, stageInfos, resRoot);
      testInsertDailyWithReturnRejectsForgedReturnPoint(db, stageInfos, resRoot);
      testFatigueCostForStageResilientParsing(db, stageInfos);
      System.out.println("L143_ENTRY_TXN_GUARD_TEST OK");
    } finally {
      deleteRecursive(tempRoot);
    }
  }

  private static void prepareSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute("CREATE TABLE fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      st.execute("INSERT INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      st.execute(
          "CREATE TABLE vip_fatigue_rule("
              + "vip_step TEXT, step_level INTEGER, bonus INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO vip_fatigue_rule(vip_step, step_level, bonus) VALUES('BRONZE', 1, 0)");
      st.execute(
          "CREATE TABLE character_fatigue("
              + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL,"
              + " base_spent INTEGER NOT NULL DEFAULT 0,"
              + " membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE character_dungeon_entry("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT,"
              + " origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL,"
              + " entered_at TEXT NOT NULL)");
      st.execute("CREATE TABLE commit_guard_parent(id INTEGER PRIMARY KEY)");
      st.execute(
          "CREATE TABLE commit_guard_child("
              + "id INTEGER PRIMARY KEY, parent_id INTEGER NOT NULL"
              + " REFERENCES commit_guard_parent(id) DEFERRABLE INITIALLY DEFERRED)");
    }
  }

  private static StageEntryResourceTxn.Request buildRequest(
      long characterId,
      String originVillage,
      StageLicenseDao.ReturnPoint returnPoint,
      int fatigueCost,
      int maxDaily,
      Path resRoot) {
    return new StageEntryResourceTxn.Request(
        characterId,
        STAGE_DAILY,
        "NORMAL",
        originVillage,
        returnPoint,
        DAY,
        fatigueCost,
        VIP,
        maxDaily,
        null,
        resRoot.toString(),
        null,
        NO_MAZE);
  }

  private static void triggerDeferredFkFailure(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("INSERT INTO commit_guard_child(id, parent_id) VALUES(1, 999999)");
    }
  }

  private static void testCommitFailureTriggersOnCommitFailureAndSkipsAfterCommit(
      Database db, StageInfoDao stageInfos, Path resRoot) throws SQLException {
    long charId = 101L;
    var req = buildRequest(charId, VILLAGE, null, 5, 2, resRoot);
    var events = new ArrayList<String>();
    var onFailCount = new AtomicInteger();
    var afterCount = new AtomicInteger();

    SQLException caught = null;
    try {
      StageEntryResourceTxn.execute(
          db,
          stageInfos,
          req,
          (conn, recorded) -> {
            events.add("beforeCommit:" + recorded);
            triggerDeferredFkFailure(conn);
          },
          () -> {
            events.add("onCommitFailure");
            onFailCount.incrementAndGet();
          },
          () -> {
            events.add("afterCommit");
            afterCount.incrementAndGet();
          });
    } catch (SQLException expected) {
      caught = expected;
    }

    check(caught != null, "tx.commit() deferred FK violation must throw SQLException");
    check(onFailCount.get() == 1, "onCommitFailure must execute exactly once on commit failure");
    check(afterCount.get() == 0, "afterCommit must never execute on commit failure");
    check(
        events.equals(List.of("beforeCommit:true", "onCommitFailure")),
        "unexpected hook order on commit failure: " + events);
    check(baseSpent(db, charId) == 0, "fatigue deduction must roll back on commit failure");
    check(entryCount(db, charId) == 0, "daily entry insert must roll back on commit failure");
  }

  private static void testCommitFailureHookExceptionIsSuppressed(
      Database db, StageInfoDao stageInfos, Path resRoot) throws SQLException {
    long charId = 102L;
    var req = buildRequest(charId, VILLAGE, null, 3, 0, resRoot);
    var afterCount = new AtomicInteger();

    SQLException caught = null;
    try {
      StageEntryResourceTxn.execute(
          db,
          stageInfos,
          req,
          (conn, recorded) -> triggerDeferredFkFailure(conn),
          () -> {
            throw new IllegalStateException("cleanup boom");
          },
          afterCount::incrementAndGet);
    } catch (SQLException expected) {
      caught = expected;
    }

    check(caught != null, "original SQLException must still be thrown when onCommitFailure fails");
    check(afterCount.get() == 0, "afterCommit must not run when commit fails");
    check(
        caught.getSuppressed().length == 1
            && caught.getSuppressed()[0] instanceof IllegalStateException,
        "onCommitFailure exception must be attached as suppressed");
    check(baseSpent(db, charId) == 0, "fatigue must remain rolled back");
  }

  private static void testCommitSuccessTriggersAfterCommitAndLegacyOverload(
      Database db, StageInfoDao stageInfos, Path resRoot) throws SQLException {
    long charId = 201L;
    var validPoint = new StageLicenseDao.ReturnPoint(charId, VILLAGE, "Sector01", 1.5f, 2.5f, 3.5f);
    var req = buildRequest(charId, VILLAGE, validPoint, 4, 3, resRoot);
    var events = new ArrayList<String>();
    var onFailCount = new AtomicInteger();

    var outcome =
        StageEntryResourceTxn.execute(
            db,
            stageInfos,
            req,
            (conn, recorded) -> events.add("beforeCommit:" + recorded),
            () -> {
              events.add("onCommitFailure");
              onFailCount.incrementAndGet();
            },
            () -> events.add("afterCommit"));

    check(outcome != null, "valid 6-arg execute must succeed");
    check(outcome.entryRecorded(), "daily entry must be marked recorded");
    check(outcome.remainingDailyCount() == 2, "remaining daily count must decrement to 2");
    check(onFailCount.get() == 0, "onCommitFailure must not run on successful commit");
    check(
        events.equals(List.of("beforeCommit:true", "afterCommit")),
        "unexpected hook order on commit success: " + events);
    check(baseSpent(db, charId) == 4, "fatigue deduction must commit");
    check(entryCount(db, charId) == 1, "daily entry with valid returnPoint must commit");

    var legacyHookRan = new AtomicInteger();
    var legacyOutcome =
        StageEntryResourceTxn.execute(
            db, stageInfos, req, (conn, recorded) -> legacyHookRan.incrementAndGet());
    check(legacyOutcome != null, "legacy 4-arg execute overload must remain compatible");
    check(legacyHookRan.get() == 1, "legacy beforeCommit hook must execute");
    check(baseSpent(db, charId) == 8, "legacy overload must commit fatigue");
    check(entryCount(db, charId) == 2, "legacy overload must commit second daily entry");
  }

  private static void testBeforeCommitFailureSkipsCommitHooks(
      Database db, StageInfoDao stageInfos, Path resRoot) throws SQLException {
    long charId = 202L;
    var req = buildRequest(charId, VILLAGE, null, 2, 2, resRoot);
    var onFailCount = new AtomicInteger();
    var afterCount = new AtomicInteger();

    SQLException caught = null;
    try {
      StageEntryResourceTxn.execute(
          db,
          stageInfos,
          req,
          (conn, recorded) -> {
            throw new SQLException("beforeCommit aborted");
          },
          onFailCount::incrementAndGet,
          afterCount::incrementAndGet);
    } catch (SQLException expected) {
      caught = expected;
    }

    check(caught != null, "beforeCommit SQLException must propagate");
    check(onFailCount.get() == 0, "onCommitFailure must not run when beforeCommit throws");
    check(afterCount.get() == 0, "afterCommit must not run when beforeCommit throws");
    check(baseSpent(db, charId) == 0, "fatigue must roll back when beforeCommit throws");
    check(entryCount(db, charId) == 0, "daily entry must roll back when beforeCommit throws");
  }

  private static void testInsertDailyWithReturnRejectsForgedReturnPoint(
      Database db, StageInfoDao stageInfos, Path resRoot) throws SQLException {
    long charId = 301L;
    var wrongChar =
        new StageLicenseDao.ReturnPoint(charId + 1, VILLAGE, "Sector01", 10f, 20f, 30f);
    assertForgedReturnRejected(db, stageInfos, charId, VILLAGE, wrongChar, resRoot, "wrong char");

    var wrongVillage =
        new StageLicenseDao.ReturnPoint(charId, OTHER_VILLAGE, "Sector01", 10f, 20f, 30f);
    assertForgedReturnRejected(
        db, stageInfos, charId, VILLAGE, wrongVillage, resRoot, "wrong village");
  }

  private static void assertForgedReturnRejected(
      Database db,
      StageInfoDao stageInfos,
      long charId,
      String originVillage,
      StageLicenseDao.ReturnPoint forged,
      Path resRoot,
      String label)
      throws SQLException {
    var req = buildRequest(charId, originVillage, forged, 6, 3, resRoot);
    var beforeCount = new AtomicInteger();
    var onFailCount = new AtomicInteger();
    var afterCount = new AtomicInteger();

    IllegalArgumentException caught = null;
    try {
      StageEntryResourceTxn.execute(
          db,
          stageInfos,
          req,
          (conn, recorded) -> beforeCount.incrementAndGet(),
          onFailCount::incrementAndGet,
          afterCount::incrementAndGet);
    } catch (IllegalArgumentException expected) {
      caught = expected;
    }

    check(caught != null, "forged returnPoint (" + label + ") must throw IllegalArgumentException");
    check(beforeCount.get() == 0, "beforeCommit must not run for forged returnPoint: " + label);
    check(onFailCount.get() == 0, "onCommitFailure must not run for forged returnPoint: " + label);
    check(afterCount.get() == 0, "afterCommit must not run for forged returnPoint: " + label);
    check(baseSpent(db, charId) == 0, "fatigue must roll back for forged returnPoint: " + label);
    check(entryCount(db, charId) == 0, "no entry may be written for forged returnPoint: " + label);
  }

  private static void testFatigueCostForStageResilientParsing(Database db, StageInfoDao stageInfos)
      throws SQLException {
    String stageId = "GuardStage";
    String specificKey = "stage.fatigue_cost." + stageId;
    String defaultKey = "dungeon_entry.default_fatigue_cost";

    setSetting(db, specificKey, "not-a-number");
    setSetting(db, defaultKey, "4");
    check(
        StageEntryResourceTxn.fatigueCostForStage(stageInfos, stageId) == 4,
        "invalid specific must fall back to valid default_fatigue_cost");

    setSetting(db, specificKey, "1.5");
    setSetting(db, defaultKey, "999999999999");
    check(
        StageEntryResourceTxn.fatigueCostForStage(stageInfos, stageId) == 1,
        "invalid specific and overflow fallback must fall back to default 1");

    setSetting(db, specificKey, " 7 ");
    setSetting(db, defaultKey, "bad-default");
    check(
        StageEntryResourceTxn.fatigueCostForStage(stageInfos, stageId) == 7,
        "valid specific must win over invalid fallback");

    setSetting(db, specificKey, "-3");
    check(
        StageEntryResourceTxn.fatigueCostForStage(stageInfos, stageId) == 0,
        "negative specific integer must clamp to 0");

    deleteSetting(db, specificKey);
    deleteSetting(db, defaultKey);
    check(
        StageEntryResourceTxn.fatigueCostForStage(stageInfos, stageId) == 1,
        "missing settings must default to 1");
  }

  private static void setSetting(Database db, String key, String value) throws SQLException {
    String sql =
        "INSERT INTO gameplay_setting(key, value) VALUES(?, ?) "
            + "ON CONFLICT(key) DO UPDATE SET value=excluded.value";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, key);
      ps.setString(2, value);
      ps.executeUpdate();
    }
  }

  private static void deleteSetting(Database db, String key) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("DELETE FROM gameplay_setting WHERE key=?")) {
      ps.setString(1, key);
      ps.executeUpdate();
    }
  }

  private static int baseSpent(Database db, long characterId) throws SQLException {
    String sql = "SELECT base_spent FROM character_fatigue WHERE character_id=?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int entryCount(Database db, long characterId) throws SQLException {
    String sql = "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
