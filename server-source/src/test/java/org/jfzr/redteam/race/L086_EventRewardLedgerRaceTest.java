/* 【模块职责】复现 EventRewardLedger 7 参重载 N3 数量拼键绕过，并实测验证 L086_EventRewardLedgerGuard 预热建表、无数量污染幂等键与 32 线程并发防线。
 * 【上游入口与下游输出】独立运行于临时 SQLite 库，调用真实 EventRewardLedger（7 参/8 参）与 L086_EventRewardLedgerGuard，输出结构化实测结果。
 * 【线程模型与不变量】并发压测采用 32 线程 CyclicBarrier 同步齐射；验证写事务内 PRAGMA schema_version 零变更（零 DDL），并在 finally 中释放临时库与批引擎。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L086_EventRewardLedgerGuard 或完成 EventRewardLedger 接线后运行本类 main 校验退出码为 0。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.progression.social.EventRewardLedger;
import org.jfzr.redteam.guards.L086_EventRewardLedgerGuard;

/**
 * L086 live race & guard verification suite for {@link EventRewardLedger} and {@link
 * L086_EventRewardLedgerGuard}.
 */
public final class L086_EventRewardLedgerRaceTest {
  private static final AtomicInteger CHECKS = new AtomicInteger();
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static final int CONCURRENT_THREADS = 32;
  private static final int OP_LUCKY_DRAW = P12EventSessionService.OP_EVENT_LUCKY_DRAW;
  private static final String EVENT_KEY = "lucky_draw:record";

  private L086_EventRewardLedgerRaceTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static void expectRejection(Runnable action, String label) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      CHECKS.incrementAndGet();
      return;
    }
    throw new AssertionError("FAIL: expected BusinessRejectionException for " + label);
  }

  private static long cstMillis(int year, int month, int day, int hour, int min, int sec, int ms) {
    return ZonedDateTime.of(year, month, day, hour, min, sec, ms * 1_000_000, CST)
        .toInstant()
        .toEpochMilli();
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "查询无返回行: " + sql);
      return rs.getLong(1);
    }
  }

  private static long schemaVersion(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA schema_version")) {
      check(rs.next(), "PRAGMA schema_version 应返回行");
      return rs.getLong(1);
    }
  }

  private static long ledgerRows(Database db, int characterId) throws SQLException {
    return queryLong(
        db, "SELECT COUNT(*) FROM p12_event_reward_ledger WHERE character_id=" + characterId);
  }

  private static long totalStones(Database db, int characterId) throws SQLException {
    return queryLong(
        db,
        "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
            + "WHERE character_id="
            + characterId
            + " AND item_id='"
            + EventRewardLedger.DEFAULT_REWARD_ITEM
            + "'");
  }

  private static void seedInventorySchema(Database db) throws SQLException {
    exec(
        db,
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE,"
            + " banned INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT,"
            + " level INTEGER, gold INTEGER, dia INTEGER DEFAULT 0, delete_at TEXT)");
    exec(db, "CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
    exec(
        db,
        "CREATE TABLE InventoryExtendLevelInfo("
            + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
            + " MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT,"
            + " EquipInfo_MaxDurability REAL)");
    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT,"
            + " slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT,"
            + " item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT,"
            + " tab INT, option_choice TEXT, UNIQUE(character_id, tab, slot_index))");
    exec(
        db,
        "INSERT INTO account(id,login,banned) VALUES"
            + "(1,'N3Probe',0),(2,'GuardedCount',0),(3,'GuardedRace',0),(4,'GuardedCrossDay',0)");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,name,level,gold,dia,delete_at) VALUES"
            + "(101,1,'N3Hero',50,10000,0,NULL),"
            + "(102,2,'CountHero',50,10000,0,NULL),"
            + "(103,3,'RaceHero',50,10000,0,NULL),"
            + "(104,4,'CrossDayHero',50,10000,0,NULL)");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
    exec(db, "INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
    exec(
        db,
        "INSERT INTO ItemInfo VALUES(5, '"
            + EventRewardLedger.DEFAULT_REWARD_ITEM
            + "', 'CONSUME_TAB', 99, 99, 'MIDDLE', 0.0)");
  }

  private static void deleteTempDb(Path dir, Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dir);
  }

  private static void testKeyAndBoundaryUnit() {
    expectRejection(() -> L086_EventRewardLedgerGuard.businessDayOf(0L), "nowMillis == 0");
    expectRejection(() -> L086_EventRewardLedgerGuard.businessDayOf(-1L), "nowMillis == -1");
    expectRejection(
        () -> L086_EventRewardLedgerGuard.dailyIdempotencyKey(0L, 0L), "key nowMillis == 0");
    expectRejection(
        () -> L086_EventRewardLedgerGuard.dailyIdempotencyKey(Long.MIN_VALUE, 0L),
        "key nowMillis == MIN_VALUE");
    expectRejection(
        () -> L086_EventRewardLedgerGuard.dailyIdempotencyKey(1_781_500_000_000L, -5L),
        "negative recipientOid");

    long beforeCut = cstMillis(2026, 6, 15, 5, 59, 59, 999);
    long atCut = cstMillis(2026, 6, 15, 6, 0, 0, 0);
    check(
        LocalDate.of(2026, 6, 14).equals(L086_EventRewardLedgerGuard.businessDayOf(beforeCut)),
        "05:59:59.999 CST 应归属前一日 2026-06-14");
    check(
        LocalDate.of(2026, 6, 15).equals(L086_EventRewardLedgerGuard.businessDayOf(atCut)),
        "06:00:00.000 CST 应切换至当日 2026-06-15");

    String keyBefore = L086_EventRewardLedgerGuard.dailyIdempotencyKey(beforeCut, 0L);
    String keyAtCut = L086_EventRewardLedgerGuard.dailyIdempotencyKey(atCut, 0L);
    String keyWithRecipient = L086_EventRewardLedgerGuard.dailyIdempotencyKey(atCut, 202L);
    check("daily:2026-06-14:0".equals(keyBefore), "日切前幂等键格式正确: " + keyBefore);
    check("daily:2026-06-15:0".equals(keyAtCut), "日切后幂等键格式正确: " + keyAtCut);
    check(
        "daily:2026-06-15:202".equals(keyWithRecipient),
        "含收礼人幂等键格式正确: " + keyWithRecipient);
  }

  private static void testWarmupCacheAndLegacyUpgrade() throws Exception {
    Path dir = Files.createTempDirectory("l086-ledger-warmup-");
    Path dbPath = dir.resolve("warmup.db");
    try (Database db = new Database(dbPath.toString())) {
      exec(
          db,
          "CREATE TABLE p12_event_reward_ledger("
              + "ledger_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "opcode INTEGER NOT NULL,"
              + "event_key TEXT NOT NULL,"
              + "recipient_oid INTEGER NOT NULL DEFAULT 0,"
              + "claim_count INTEGER NOT NULL,"
              + "reward_item_id TEXT NOT NULL DEFAULT '',"
              + "reward_qty INTEGER NOT NULL DEFAULT 0,"
              + "grant_status TEXT NOT NULL,"
              + "created_at INTEGER NOT NULL)");
      try (Connection conn = db.open()) {
        check(!L086_EventRewardLedgerGuard.isSchemaReady(conn), "未升级遗留表应判定为未就绪");
        expectRejection(
            () -> {
              try {
                L086_EventRewardLedgerGuard.requireSchemaReadyInTx(conn);
              } catch (SQLException ex) {
                throw new RuntimeException(ex);
              }
            },
            "requireSchemaReadyInTx before warmup");
      }
      check(!L086_EventRewardLedgerGuard.isSchemaWarmed(db), "预热前缓存状态应为 false");
      check(L086_EventRewardLedgerGuard.ensureSchemaOutsideTx(db), "首次预热应返回 true");
      check(L086_EventRewardLedgerGuard.isSchemaWarmed(db), "预热后缓存状态应为 true");
      check(!L086_EventRewardLedgerGuard.ensureSchemaOutsideTx(db), "重复预热应命中缓存返回 false");
      try (Connection conn = db.open()) {
        long verBefore = schemaVersion(conn);
        L086_EventRewardLedgerGuard.requireSchemaReadyInTx(conn);
        long verAfter = schemaVersion(conn);
        check(verBefore == verAfter, "requireSchemaReadyInTx 严格只读零 DDL");
      }
    } finally {
      deleteTempDb(dir, dbPath);
    }
  }

  private static void runBaselineN3CountBypass(P12WaveStateDao dao) throws SQLException {
    long now = cstMillis(2026, 6, 15, 10, 0, 0, 0);
    dao.runAtomic(
        true,
        conn -> {
          EventRewardLedger.recordAndGrant(conn, 101, OP_LUCKY_DRAW, EVENT_KEY, 0L, 1, now);
          return Boolean.TRUE;
        });
    dao.runAtomic(
        true,
        conn -> {
          EventRewardLedger.recordAndGrant(conn, 101, OP_LUCKY_DRAW, EVENT_KEY, 0L, 2, now);
          return Boolean.TRUE;
        });
    long rows = ledgerRows(dao.database(), 101);
    long stones = totalStones(dao.database(), 101);
    check(
        rows == 2L && stones == 3L,
        "基线 7 参重载应复现 N3 绕过: ledgerRows=" + rows + " totalStones=" + stones);
    System.out.println(
        "NEW_PROBE_N3_LEDGER_COUNT_BYPASS: ledgerRows=" + rows + " totalStones=" + stones);
  }

  private static void runGuardedDifferentCountSameDay(P12WaveStateDao dao) throws SQLException {
    long now = cstMillis(2026, 6, 15, 11, 0, 0, 0);
    String idemKey = L086_EventRewardLedgerGuard.dailyIdempotencyKey(now, 0L);

    long[] versions =
        dao.runAtomic(
            true,
            conn -> {
              long before = schemaVersion(conn);
              L086_EventRewardLedgerGuard.requireSchemaReadyInTx(conn);
              EventRewardLedger.recordAndGrant(
                  conn, 102, OP_LUCKY_DRAW, EVENT_KEY, idemKey, 0L, 1, now);
              long after = schemaVersion(conn);
              return new long[] {before, after};
            });
    check(versions[0] == versions[1], "首次发奖写事务内 schema_version 零变更（零 DDL）");

    expectRejection(
        () ->
            dao.runAtomic(
                true,
                conn -> {
                  L086_EventRewardLedgerGuard.requireSchemaReadyInTx(conn);
                  EventRewardLedger.recordAndGrant(
                      conn, 102, OP_LUCKY_DRAW, EVENT_KEY, idemKey, 0L, 2, now);
                  return Boolean.TRUE;
                }),
        "same day different count rejected");

    long rows = ledgerRows(dao.database(), 102);
    long stones = totalStones(dao.database(), 102);
    check(
        rows == 1L && stones == 1L,
        "胶囊防护下同日不同 count 仅允许 1 行台账 1 份奖励: rows=" + rows + " stones=" + stones);
    System.out.println(
        "[GUARDED SAME_DAY_DIFF_COUNT] ledgerRows="
            + rows
            + " totalStones="
            + stones
            + " txSchemaDelta="
            + (versions[1] - versions[0]));
  }

  private static void runGuardedCrossDayBoundary(P12WaveStateDao dao) throws SQLException {
    long beforeCut = cstMillis(2026, 6, 15, 5, 59, 59, 999);
    long atCut = cstMillis(2026, 6, 15, 6, 0, 0, 0);
    String keyDay1 = L086_EventRewardLedgerGuard.dailyIdempotencyKey(beforeCut, 0L);
    String keyDay2 = L086_EventRewardLedgerGuard.dailyIdempotencyKey(atCut, 0L);

    dao.runAtomic(
        true,
        conn -> {
          L086_EventRewardLedgerGuard.requireSchemaReadyInTx(conn);
          EventRewardLedger.recordAndGrant(
              conn, 104, OP_LUCKY_DRAW, EVENT_KEY, keyDay1, 0L, 1, beforeCut);
          return Boolean.TRUE;
        });
    dao.runAtomic(
        true,
        conn -> {
          L086_EventRewardLedgerGuard.requireSchemaReadyInTx(conn);
          EventRewardLedger.recordAndGrant(
              conn, 104, OP_LUCKY_DRAW, EVENT_KEY, keyDay2, 0L, 1, atCut);
          return Boolean.TRUE;
        });
    long rows = ledgerRows(dao.database(), 104);
    long stones = totalStones(dao.database(), 104);
    check(
        rows == 2L && stones == 2L,
        "跨 06:00 CST 营业日切换应允许新营业日独立领奖: rows=" + rows + " stones=" + stones);
  }

  private static void executeBarrierWorker(
      P12WaveStateDao dao,
      CyclicBarrier barrier,
      long now,
      int claimCount,
      AtomicInteger granted,
      AtomicInteger rejected,
      AtomicInteger ddlChanges) {
    try {
      barrier.await();
      String idemKey = L086_EventRewardLedgerGuard.dailyIdempotencyKey(now, 0L);
      dao.runAtomic(
          true,
          conn -> {
            long verBefore = schemaVersion(conn);
            L086_EventRewardLedgerGuard.requireSchemaReadyInTx(conn);
            EventRewardLedger.recordAndGrant(
                conn, 103, OP_LUCKY_DRAW, EVENT_KEY, idemKey, 0L, claimCount, now);
            if (schemaVersion(conn) != verBefore) {
              ddlChanges.incrementAndGet();
            }
            return Boolean.TRUE;
          });
      granted.incrementAndGet();
    } catch (BusinessRejectionException expected) {
      rejected.incrementAndGet();
    } catch (Exception ex) {
      throw new RuntimeException(ex);
    }
  }

  private static void runGuarded32ThreadBarrierRace(P12WaveStateDao dao) throws Exception {
    long now = cstMillis(2026, 6, 15, 12, 0, 0, 0);
    long schemaBeforeRace = querySchemaVersion(dao.database());

    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    CyclicBarrier barrier = new CyclicBarrier(CONCURRENT_THREADS);
    AtomicInteger granted = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    AtomicInteger ddlChanges = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(CONCURRENT_THREADS);

    try {
      for (int i = 0; i < CONCURRENT_THREADS; i++) {
        final int claimCount = (i % 2 == 0) ? 1 : 2;
        futures.add(
            pool.submit(
                () ->
                    executeBarrierWorker(
                        dao, barrier, now, claimCount, granted, rejected, ddlChanges)));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }

    long schemaAfterRace = querySchemaVersion(dao.database());
    verifyBarrierRaceOutcome(
        dao.database(), granted.get(), rejected.get(), ddlChanges.get(),
        schemaBeforeRace, schemaAfterRace);
  }

  private static long querySchemaVersion(Database db) throws SQLException {
    try (Connection conn = db.open()) {
      return schemaVersion(conn);
    }
  }

  private static void verifyBarrierRaceOutcome(
      Database db,
      int granted,
      int rejected,
      int ddlChanges,
      long schemaBeforeRace,
      long schemaAfterRace)
      throws SQLException {
    long rows = ledgerRows(db, 103);
    long stones = totalStones(db, 103);
    long winnerCount =
        queryLong(db, "SELECT claim_count FROM p12_event_reward_ledger WHERE character_id=103");
    check(
        granted == 1 && rejected == CONCURRENT_THREADS - 1,
        "32 线程齐射应严格仅 1 次成功 31 次拒绝: granted=" + granted + " rejected=" + rejected);
    check(rows == 1L, "32 线程齐射台账行数应为 1: rows=" + rows);
    check(
        stones == winnerCount,
        "32 线程齐射发奖份数应与唯一胜出者一致: stones=" + stones + " winnerCount=" + winnerCount);
    check(
        ddlChanges == 0 && schemaBeforeRace == schemaAfterRace,
        "32 线程写事务内零 DDL: ddlChanges=" + ddlChanges);
    System.out.println(
        "[GUARDED 32T_BARRIER] threads="
            + CONCURRENT_THREADS
            + " granted="
            + granted
            + " rejected="
            + rejected
            + " ledgerRows="
            + rows
            + " totalStones="
            + stones
            + " txSchemaDelta="
            + (schemaAfterRace - schemaBeforeRace));
  }

  private static void testLiveSqliteScenarios() throws Exception {
    Path dir = Files.createTempDirectory("l086-ledger-race-");
    Path dbPath = dir.resolve("ledger_race.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedInventorySchema(db);
        var batchEngine = P12WaveRouter.batchEngineFor(db);
        P12WaveStateDao dao = new P12WaveStateDao(db, batchEngine);
        check(
            L086_EventRewardLedgerGuard.ensureSchemaOutsideTx(dao),
            "事务外首次预热应建表并返回 true");
        check(
            !L086_EventRewardLedgerGuard.ensureSchemaOutsideTx(dao),
            "事务外重复预热应命中 WeakHashMap 缓存返回 false");

        runBaselineN3CountBypass(dao);
        runGuardedDifferentCountSameDay(dao);
        runGuardedCrossDayBoundary(dao);
        runGuarded32ThreadBarrierRace(dao);

        if (batchEngine != null) {
          P12WaveRouter.flushBatchEngine(db);
          check(batchEngine.errors() == 0L, "batchEngine errors() 应为 0");
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTempDb(dir, dbPath);
    }
  }

  public static void main(String[] args) throws Exception {
    testKeyAndBoundaryUnit();
    testWarmupCacheAndLegacyUpgrade();
    testLiveSqliteScenarios();
    System.out.println(
        "{\"l086EventRewardLedgerRaceAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }
}
