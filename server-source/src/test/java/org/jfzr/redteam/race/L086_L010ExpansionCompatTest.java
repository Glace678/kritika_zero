/* 【模块职责】验证 L086_L010ExpansionCompatGuard 的跨表在线时长读取对齐、高金币 gain=0 放行与重置扣费同步/单调时钟防回拨契约。
 * 【上游入口与下游输出】main 在独立临时 SQLite 库上驱动真实 L010OnTimeSessionGuard 与守卫胶囊，输出断言汇总 JSON。
 * 【线程模型与不变量】单测自建临时 SQLite 库并在 finally 清理，不修改任何存量业务源码，不将 L010 扩张包接入生产路由。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更守卫签名或断言后运行 build.py 并独立执行本类 main 验证全绿。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.expansion.l010.L010DailyTodoResetService.PaymentUsed;
import org.jfzr.expansion.l010.L010DailyTodoResetService.RejectReason;
import org.jfzr.expansion.l010.L010DailyTodoResetService.ResetOutcome;
import org.jfzr.expansion.l010.L010OnTimeSessionGuard;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.redteam.guards.L086_L010ExpansionCompatGuard;

/** Verification suite for L086_L010ExpansionCompatGuard pre-wiring contracts. */
public final class L086_L010ExpansionCompatTest {
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static final long NANOS_PER_SECOND = 1_000_000_000L;
  private static final long HIGH_GOLD = 2_147_483_700L;
  private static int assertions;

  private L086_L010ExpansionCompatTest() {}

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L086_L010ExpansionCompatTest failed: " + message);
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void seedCharacterTable(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, "
              + "gold INTEGER NOT NULL DEFAULT 0, delete_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, level, gold, delete_at) "
              + "VALUES (1001, 10, 'HighGoldHero', 60, " + HIGH_GOLD + ", NULL)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, level, gold, delete_at) "
              + "VALUES (1002, 10, 'NearMaxGold', 60, " + (Long.MAX_VALUE - 10L) + ", NULL)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, level, gold, delete_at) "
              + "VALUES (1003, 10, 'DeletedHero', 60, 500, '2026-06-01T00:00:00Z')");
    }
  }

  private static long queryGold(Connection conn, long owner) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  /** Verifies cross-table alignment on l010_ontime_daily_state (1800s written -> 1800s read). */
  private static void verifyDailyOnTimeTableAlignment(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-l010-ontime.db");
    Instant t0 = ZonedDateTime.of(2026, 6, 15, 10, 0, 0, 0, CST).toInstant();
    String today = L010OnTimeSessionGuard.businessDayForMillis(t0.toEpochMilli());
    String nextDay = L010OnTimeSessionGuard.businessDayForMillis(t0.plusSeconds(86_400L).toEpochMilli());
    AtomicLong monoNs = new AtomicLong(10_000L * NANOS_PER_SECOND);
    L010OnTimeSessionGuard sessionGuard =
        new L010OnTimeSessionGuard(Clock.fixed(t0, CST), monoNs::get);

    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // Missing table returns 0 cleanly (strictly read-only).
      try (Connection conn = db.open()) {
        long missingSec =
            L086_L010ExpansionCompatGuard.readDailyOnTimeSeconds(
                conn, 1001, "EVT_L010_30MIN", today, monoNs.get());
        check(missingSec == 0L, "missing table returns 0s");
      }

      // Write 1800s via L010OnTimeSessionGuard into l010_ontime_daily_state.
      L010OnTimeSessionGuard.ensureSchema(dao);
      long startMono = monoNs.get();
      dao.runAtomic(
          true,
          conn -> {
            sessionGuard.activateInTx(
                conn, 1001, "EVT_L010_30MIN", "sess-A", t0.toEpochMilli(), startMono);
            return Boolean.TRUE;
          });
      long after1800sMono = startMono + 1800L * NANOS_PER_SECOND;
      dao.runAtomic(
          true,
          conn -> {
            long settled =
                sessionGuard.pauseAndSettleInTx(
                    conn, 1001, "EVT_L010_30MIN", "sess-A",
                    t0.plusSeconds(1800).toEpochMilli(), after1800sMono);
            check(settled == 1800L, "sessionGuard settled 1800s");
            return Boolean.TRUE;
          });

      try (Connection conn = db.open()) {
        long readPaused =
            L086_L010ExpansionCompatGuard.readDailyOnTimeSeconds(
                conn, 1001, "EVT_L010_30MIN", today, after1800sMono);
        check(readPaused == 1800L, "l010_ontime_daily_state 1800s read == 1800 (actual=" + readPaused + ")");

        long readOtherDay =
            L086_L010ExpansionCompatGuard.readDailyOnTimeSeconds(
                conn, 1001, "EVT_L010_30MIN", nextDay, after1800sMono);
        check(readOtherDay == 0L, "different business day returns 0s");
      }

      verifyActiveClampingAndRemoval(dao, sessionGuard, t0, today, after1800sMono);
      System.out.println("ONTIME_ALIGN: stored_sec=1800 guard_read_sec=1800 clamped_max=86400 status=PASS");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyActiveClampingAndRemoval(
      P12WaveStateDao dao,
      L010OnTimeSessionGuard sessionGuard,
      Instant t0,
      String today,
      long resumeMono)
      throws SQLException {
    dao.runAtomic(
        true,
        conn -> {
          sessionGuard.activateInTx(
              conn, 1001, "EVT_L010_30MIN", "sess-B", t0.plusSeconds(1900).toEpochMilli(), resumeMono);
          return Boolean.TRUE;
        });

    try (Connection conn = dao.database().open()) {
      // Active accumulation: 1800s + 120s = 1920s.
      long activeSec =
          L086_L010ExpansionCompatGuard.readDailyOnTimeSeconds(
              conn, 1001, "EVT_L010_30MIN", today, resumeMono + 120L * NANOS_PER_SECOND);
      check(activeSec == 1920L, "active accumulation == 1920s (actual=" + activeSec + ")");

      // Monotonic rollback (nowMonoNs < startedMonoNs) contributes 0s.
      long rollbackSec =
          L086_L010ExpansionCompatGuard.readDailyOnTimeSeconds(
              conn, 1001, "EVT_L010_30MIN", today, resumeMono - 500L * NANOS_PER_SECOND);
      check(rollbackSec == 1800L, "monotonic rollback keeps 1800s (actual=" + rollbackSec + ")");

      // Upper clamp strictly caps at 86400s.
      long clampedSec =
          L086_L010ExpansionCompatGuard.readDailyOnTimeSeconds(
              conn, 1001, "EVT_L010_30MIN", today, resumeMono + 200_000L * NANOS_PER_SECOND);
      check(clampedSec == 86_400L, "daily seconds clamped to 86400 (actual=" + clampedSec + ")");
    }

    // REMOVED state returns 0s to block post-remove claim bypass.
    dao.runAtomic(
        true,
        conn -> {
          sessionGuard.removeInTx(
              conn, 1001, "EVT_L010_30MIN", "sess-B",
              t0.plusSeconds(2000).toEpochMilli(), resumeMono + 60L * NANOS_PER_SECOND);
          return Boolean.TRUE;
        });
    try (Connection conn = dao.database().open()) {
      long removedSec =
          L086_L010ExpansionCompatGuard.readDailyOnTimeSeconds(
              conn, 1001, "EVT_L010_30MIN", today, resumeMono + 120L * NANOS_PER_SECOND);
      check(removedSec == 0L, "REMOVED status returns 0s (actual=" + removedSec + ")");
    }
  }

  /** Verifies gain == 0 pass-through above Integer.MAX_VALUE and overflow-safe accumulation. */
  private static void verifyHighGoldCreditSafe(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-l010-gold.db");
    try (Database db = new Database(dbPath.toString())) {
      seedCharacterTable(db);
      try (Connection conn = db.open()) {
        // High-gold character (2,147,483,700 > Integer.MAX_VALUE) claiming gain == 0 succeeds.
        long afterZero = L086_L010ExpansionCompatGuard.creditGoldSafeInTx(conn, 1001L, 0);
        check(afterZero == HIGH_GOLD, "gain=0 returns high gold unchanged (" + afterZero + ")");
        check(queryGold(conn, 1001L) == HIGH_GOLD, "gain=0 leaves DB gold unchanged");

        // Positive gain accumulates safely above Integer.MAX_VALUE without int32 cap error.
        long afterGain = L086_L010ExpansionCompatGuard.creditGoldSafeInTx(conn, 1001L, 500);
        check(afterGain == HIGH_GOLD + 500L, "gain=500 safe 64-bit credit (" + afterGain + ")");
        check(queryGold(conn, 1001L) == HIGH_GOLD + 500L, "DB reflects 64-bit credit");

        // Long.MAX_VALUE overflow is rejected cleanly.
        boolean overflowRejected = false;
        try {
          L086_L010ExpansionCompatGuard.creditGoldSafeInTx(conn, 1002L, 100);
        } catch (IllegalArgumentException expected) {
          overflowRejected = true;
        }
        check(overflowRejected, "Long.MAX_VALUE overflow throws IllegalArgumentException");

        // Negative gain and soft-deleted character are rejected.
        boolean negativeRejected = false;
        try {
          L086_L010ExpansionCompatGuard.creditGoldSafeInTx(conn, 1001L, -1);
        } catch (IllegalArgumentException expected) {
          negativeRejected = true;
        }
        check(negativeRejected, "negative gain rejected");

        boolean deletedRejected = false;
        try {
          L086_L010ExpansionCompatGuard.creditGoldSafeInTx(conn, 1003L, 0);
        } catch (IllegalArgumentException expected) {
          deletedRejected = true;
        }
        check(deletedRejected, "soft-deleted character rejected");
      }
      System.out.println("HIGH_GOLD_SAFE: initial=" + HIGH_GOLD + " gain0_ok=true gain500=" + (HIGH_GOLD + 500L));
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  /** Verifies reset debit sync overrides (gold & ticket backpack) and monotonic clock rollback guard. */
  private static void verifyResetSyncAndMonotonicClock() {
    Instant tFuture = ZonedDateTime.of(2030, 1, 10, 12, 0, 0, 0, CST).toInstant();
    Instant tRollback = tFuture.minusSeconds(3600);
    DailyMissionService.Achievement ach = new DailyMissionService.Achievement(2, 5, 0, 1, false);

    // 1. Gold-paid reset emits STOCK_GOLD_SYNC_KEY and monotonic timestamp.
    ResetOutcome goldOutcome =
        new ResetOutcome(true, RejectReason.NONE, PaymentUsed.GOLD, "Hero", 9000L, 1, List.of(), ach);
    Map<String, Object> goldOverrides =
        L086_L010ExpansionCompatGuard.buildResetSyncOverrides(
            goldOutcome, List.of(), Clock.fixed(tFuture, CST));
    check(
        Boolean.TRUE.equals(goldOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "gold reset sets STOCK_GOLD_SYNC_KEY=true");
    check(
        !goldOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "gold-only reset omits STOCK_INVENTORY_SYNC_KEY");
    long tsAfterFuture = ((Number) goldOverrides.get(L086_L010ExpansionCompatGuard.MONOTONIC_TS_OVERRIDE_KEY)).longValue();
    check(tsAfterFuture >= tFuture.toEpochMilli(), "monotonic timestamp advances to >= tFuture");

    // 2. Ticket-paid reset with rolled-back clock emits STOCK_INVENTORY_SYNC_KEY and blocks rollback.
    FeatureDb.InvRow beforeRow =
        new FeatureDb.InvRow(77L, 4, 2, 501L, "ITEM_RESET_TICKET", 3, false, null);
    FeatureDb.InvRow afterRow =
        new FeatureDb.InvRow(77L, 4, 2, 501L, "ITEM_RESET_TICKET", 2, false, null);
    List<InventorySlotSync> ticketSlots =
        L086_L010ExpansionCompatGuard.toRemovedInventorySlotSyncs(
            List.of(new RewardInventory.Removed(beforeRow, afterRow)));
    check(ticketSlots.size() == 1 && ticketSlots.get(0).tab() == 2 && ticketSlots.get(0).slot() == 4,
        "toRemovedInventorySlotSyncs maps tab=2 slot=4");

    ResetOutcome ticketOutcome =
        new ResetOutcome(true, RejectReason.NONE, PaymentUsed.TICKET, "Hero", 9000L, 2, List.of(), ach);
    Map<String, Object> ticketOverrides =
        L086_L010ExpansionCompatGuard.buildResetSyncOverrides(
            ticketOutcome, ticketSlots, Clock.fixed(tRollback, CST));
    check(
        !Boolean.TRUE.equals(ticketOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "ticket-only reset omits STOCK_GOLD_SYNC_KEY");
    Object invObj = ticketOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
    check(invObj instanceof List<?> list && list.size() == 1,
        "ticket reset populates STOCK_INVENTORY_SYNC_KEY with 1 slot");
    long tsAfterRollback =
        ((Number) ticketOverrides.get(L086_L010ExpansionCompatGuard.MONOTONIC_TS_OVERRIDE_KEY)).longValue();
    check(tsAfterRollback >= tsAfterFuture, "monotonic clock blocks rollback (" + tsAfterRollback + " >= " + tsAfterFuture + ")");

    // 3. Failed reset emits neither gold nor inventory sync markers.
    ResetOutcome failedOutcome =
        new ResetOutcome(false, RejectReason.INSUFFICIENT_FUNDS, PaymentUsed.NONE, "Hero", 0L, 0, List.of(), ach);
    Map<String, Object> failedOverrides =
        L086_L010ExpansionCompatGuard.buildResetSyncOverrides(failedOutcome, ticketSlots, tRollback.toEpochMilli());
    check(!failedOverrides.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY), "failed reset omits gold sync");
    check(!failedOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY), "failed reset omits inv sync");

    System.out.println(
        "RESET_SYNC: gold_sync=true ticket_inv_slots=1 rollback_blocked="
            + (tsAfterRollback >= tsAfterFuture));
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l086-l010-compat-");
    try {
      verifyDailyOnTimeTableAlignment(tempDir);
      verifyHighGoldCreditSafe(tempDir);
      verifyResetSyncAndMonotonicClock();
      System.out.println("{\"l086L010ExpansionCompatAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }
}
