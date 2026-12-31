/* 【模块职责】用可控 Clock 回归验证 p12_attendance_roulette 去重、续签、断签重置、查询一致与异常回滚。
 * 【上游入口与下游输出】main 在隔离临时库驱动 P12AttendanceRouletteService 与 P12WaveRouter，输出断言计数。
 * 【线程模型与不变量】每组测试独占临时 SQLite 库并显式关闭批引擎与临时文件，不依赖宿主机时钟。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 java -ea org.jfzr.feature.P12AttendanceRouletteRegression 校验所有分支。
 */

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

/** Targeted regression suite for {@link P12AttendanceRouletteService}. */
public final class P12AttendanceRouletteRegression {
  private static final byte[] EMPTY = new byte[0];
  private static int assertions;

  private P12AttendanceRouletteRegression() {}

  private static final class MutableClock extends Clock {
    private final ZoneId zone;
    private Instant current;

    private MutableClock(LocalDate date, ZoneId zone) {
      this.zone = zone;
      this.current = date.atTime(10, 0).atZone(zone).toInstant();
    }

    private void advanceDays(long days) {
      this.current = this.current.plusSeconds(days * 86400L);
    }

    private void setInstant(Instant next) {
      this.current = next;
    }

    @Override
    public ZoneId getZone() {
      return zone;
    }

    @Override
    public Clock withZone(ZoneId nextZone) {
      return new MutableClock(LocalDate.ofInstant(current, nextZone), nextZone);
    }

    @Override
    public Instant instant() {
      return current;
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12AttendanceRouletteRegression failed: " + label);
    }
  }

  private static Map<String, Object> call(
      P12AttendanceRouletteService service, P12WaveStateDao dao, int characterId, int opcode) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean handled = service.handle(dao, characterId, opcode, new Packet(opcode, EMPTY), overrides);
    check(handled, "opcode handled: 0x" + Integer.toHexString(opcode));
    return overrides;
  }

  private static int intVal(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static int scalarInt(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static String scalarText(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static void verifyCoreStateMachineAndRollback(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("roulette-core.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 3, 1), ZoneOffset.UTC);
    P12AttendanceRouletteService service = new P12AttendanceRouletteService(clock);
    int actorId = 5001;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId, 999);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 1. Read-only queries before any attendance return zeros without creating rows.
      Map<String, Object> initInfo =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_CONTINUOUS_ATTEND);
      Map<String, Object> initCount =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_COUNT);
      check(intVal(initInfo, "Result") == 0, "initial 0x1725 Result=0");
      check(intVal(initInfo, "ContinuousAttendCount") == 0, "initial ContinuousAttendCount=0");
      check(intVal(initInfo, "AttendRoulettePosition") == 0, "initial AttendRoulettePosition=0");
      check(intVal(initCount, "AttendCount") == 0, "initial 0x175A AttendCount=0");

      // 2. Day 1 first spin succeeds and synchronizes 0x1725 / 0x175A.
      P12AttendanceRouletteService.configureEventWindow(dao, true, 0L, 0L);
      Map<String, Object> day1 =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      check(intVal(day1, "Result") == P12AttendanceRouletteService.RESULT_OK, "day1 Result=0");
      check(intVal(day1, "AttendRoulettePosition") == 1, "day1 position=1");
      check("Event_Bind_EnhanceStone".equals(day1.get("ItemId")), "day1 reward item");
      check(intVal(day1, "Count") > 0, "day1 reward count positive");
      verifyQueries(service, dao, actorId, 1, 1, 1, "day1 post-spin");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette_reward_log") == 1,
          "day1 ledger count=1");

      // 3. Same-day second spin rejected with explicit non-zero code and no DB change.
      Map<String, Object> dup =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      check(
          intVal(dup, "Result") == P12AttendanceRouletteService.RESULT_ALREADY_ATTENDED_TODAY,
          "same-day duplicate returns explicit error code 2");
      check(intVal(dup, "Count") == 0 && "".equals(dup.get("ItemId")), "duplicate grants no item");
      check(intVal(dup, "AttendRoulettePosition") == 1, "duplicate preserves current position");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette_reward_log") == 1,
          "duplicate does not write ledger");

      // 4. Re-login (fresh DAO instance) preserves persisted state and still blocks duplicate.
      P12WaveStateDao reloginDao = new P12WaveStateDao(db);
      verifyQueries(service, reloginDao, actorId, 1, 1, 1, "day1 relogin");
      Map<String, Object> reloginDup =
          call(service, reloginDao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      check(
          intVal(reloginDup, "Result")
              == P12AttendanceRouletteService.RESULT_ALREADY_ATTENDED_TODAY,
          "relogin same-day duplicate still rejected");

      // 5. Clock +1 day (Day 2): streak continues to 2, position advances to 2.
      clock.advanceDays(1);
      verifyQueries(service, reloginDao, actorId, 1, 1, 1, "day2 pre-spin streak still valid");
      Map<String, Object> day2 =
          call(service, reloginDao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      check(intVal(day2, "Result") == 0 && intVal(day2, "AttendRoulettePosition") == 2, "day2 spin");
      verifyQueries(service, reloginDao, actorId, 2, 2, 2, "day2 post-spin");

      // 6. Clock +3 days (Day 5, gap >= 2 days): display continuous resets to 0 before spin,
      //    position stays 2, total stays 2; spinning resets continuous_days to 1.
      clock.advanceDays(3);
      verifyQueries(service, reloginDao, actorId, 0, 2, 2, "day5 pre-spin broken streak display");
      Map<String, Object> day5 =
          call(service, reloginDao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      check(intVal(day5, "Result") == 0 && intVal(day5, "AttendRoulettePosition") == 3, "day5 spin");
      verifyQueries(service, reloginDao, actorId, 1, 3, 3, "day5 post-spin reset continuous=1");
      check(
          "2026-03-05".equals(
              scalarText(db, "SELECT last_attend_date FROM p12_attendance_roulette WHERE character_id=5001")),
          "day5 last_attend_date persisted");

      // 7. Reward grant failure on Day 6 rolls back entire transaction atomically.
      clock.advanceDays(1);
      P12AttendanceRouletteService failingService =
          new P12AttendanceRouletteService(
              clock,
              (conn, cid, eid, date, pos, reward, ts) -> {
                throw new BusinessRejectionException("simulated reward failure");
              });
      boolean threw = false;
      try {
        call(failingService, reloginDao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      } catch (BusinessRejectionException expected) {
        threw = true;
      }
      check(threw, "reward failure propagated as BusinessRejectionException");
      verifyQueries(service, reloginDao, actorId, 1, 3, 3, "day6 after rollback unchanged");
      check(
          "2026-03-05".equals(
              scalarText(db, "SELECT last_attend_date FROM p12_attendance_roulette WHERE character_id=5001")),
          "rollback preserved last_attend_date=2026-03-05");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette_reward_log") == 3,
          "rollback preserved ledger count=3");

      // Recovery: valid spin on Day 6 still succeeds after previous rollback.
      Map<String, Object> day6 =
          call(service, reloginDao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      check(intVal(day6, "Result") == 0 && intVal(day6, "AttendRoulettePosition") == 4, "day6 recovery");
      verifyQueries(service, reloginDao, actorId, 2, 4, 4, "day6 post-recovery");

      // 8. Wraparound across 12 slots (positions 5..11, 0, 1).
      for (int step = 0; step < 9; step++) {
        clock.advanceDays(1);
        Map<String, Object> spin =
            call(service, reloginDao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
        int expectedPos = (4 + step + 1) % 12;
        check(intVal(spin, "Result") == 0, "wrap spin " + step + " ok");
        check(intVal(spin, "AttendRoulettePosition") == expectedPos, "wrap pos=" + expectedPos);
      }
      verifyQueries(service, reloginDao, actorId, 11, 1, 13, "post-wraparound state");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyQueries(
      P12AttendanceRouletteService service,
      P12WaveStateDao dao,
      int actorId,
      int expectedContinuous,
      int expectedPosition,
      int expectedTotal,
      String phase) {
    Map<String, Object> info =
        call(service, dao, actorId, P12EventSessionService.OP_EVENT_CONTINUOUS_ATTEND);
    Map<String, Object> count =
        call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_COUNT);
    check(intVal(info, "Result") == 0, phase + " 0x1725 Result=0");
    check(
        intVal(info, "ContinuousAttendCount") == expectedContinuous,
        phase + " ContinuousAttendCount=" + expectedContinuous);
    check(
        intVal(info, "AttendRoulettePosition") == expectedPosition,
        phase + " AttendRoulettePosition=" + expectedPosition);
    check(intVal(count, "AttendCount") == expectedTotal, phase + " AttendCount=" + expectedTotal);
  }

  private static void verifyStockInventoryGrantAndFullRollback(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("roulette-stock.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 4, 1), ZoneOffset.UTC);
    P12AttendanceRouletteService service = new P12AttendanceRouletteService(clock);
    int actorId = 6001;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.configureEventWindow(dao, true, 0L, 0L);

      // Day 1 spin credits gold and inventory item atomically.
      Map<String, Object> day1 =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      P12AttendanceRouletteService.RouletteReward day1Reward =
          P12AttendanceRouletteService.rewardForPosition(1);
      check(intVal(day1, "Result") == 0, "stock day1 Result=0");
      check(Boolean.TRUE.equals(day1.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)), "gold sync flag");
      check(
          !day1.containsKey(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY),
          "stock day1 does not set duplicate STOCK_ITEMS_SYNC_KEY");
      check(
          day1.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> slots
              && !slots.isEmpty()
              && slots.stream()
                  .filter(P12StockSaveBridge.InventorySlotSync.class::isInstance)
                  .map(P12StockSaveBridge.InventorySlotSync.class::cast)
                  .mapToInt(P12StockSaveBridge.InventorySlotSync::acquiredDelta)
                  .sum()
                  == day1Reward.count(),
          "stock day1 sets non-empty STOCK_INVENTORY_SYNC_KEY with matching acquiredDelta");
      long expectedGold = 1000L + day1Reward.gold();
      check(
          scalarInt(db, "SELECT gold FROM game_character WHERE id=6001") == (int) expectedGold,
          "stock gold credited");
      check(
          scalarInt(
                  db,
                  "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=6001"
                      + " AND item_id='Event_Bind_EnhanceStone'")
              == day1Reward.count(),
          "stock item credited");
      check(
          "STOCK_INVENTORY_AND_WALLET".equals(
              scalarText(db, "SELECT delivery_mode FROM p12_attendance_roulette_reward_log")),
          "delivery_mode=STOCK_INVENTORY_AND_WALLET");

      // Same-day duplicate spin must not set inventory or gold sync keys.
      Map<String, Object> dup =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      check(
          intVal(dup, "Result") == P12AttendanceRouletteService.RESULT_ALREADY_ATTENDED_TODAY,
          "stock same-day duplicate returns Result=2");
      check(
          !dup.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
          "stock duplicate does not set STOCK_INVENTORY_SYNC_KEY");
      check(
          !dup.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
          "stock duplicate does not set STOCK_GOLD_SYNC_KEY");

      // Day 2: maxPossessionLimit = 1 is already reached -> RewardInventory.Full rolls back gold + state.
      clock.advanceDays(1);
      Map<String, Object> day2Overrides = new LinkedHashMap<>();
      boolean rejected = false;
      try {
        service.handle(
            dao,
            actorId,
            P12EventSessionService.OP_EVENT_ATTEND_ROULETTE,
            new Packet(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY),
            day2Overrides);
      } catch (BusinessRejectionException expected) {
        rejected = true;
      }
      check(rejected, "full inventory rejects day2 spin");
      check(
          !day2Overrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
          "full inventory rollback does not set STOCK_INVENTORY_SYNC_KEY");
      check(
          !day2Overrides.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
          "full inventory rollback does not set STOCK_GOLD_SYNC_KEY");
      check(
          scalarInt(db, "SELECT gold FROM game_character WHERE id=6001") == (int) expectedGold,
          "full inventory rolled back gold");
      check(
          scalarInt(db, "SELECT total_days FROM p12_attendance_roulette WHERE character_id=6001") == 1,
          "full inventory rolled back attendance state");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette_reward_log") == 1,
          "full inventory rolled back reward ledger");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void seedStockTables(Database db, int actorId) throws SQLException {
    seedStockTables(db, actorId, 1);
  }

  private static void seedStockTables(Database db, int actorId, int maxPossessionLimit)
      throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
              + "updated_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, level, gold, dia) "
              + "VALUES (" + actorId + ", 1, 'RouletteHero', 60, 1000, 0)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
              + "enhance_level INTEGER NOT NULL DEFAULT 0, durability REAL NOT NULL DEFAULT 100, "
              + "grade TEXT NOT NULL DEFAULT 'NORMAL', option_choice TEXT NOT NULL DEFAULT '')");
      st.execute(
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 24, 0)");
      st.execute(
          "CREATE TABLE inventory_tab_map("
              + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      st.execute("INSERT INTO inventory_tab_map VALUES ('MATERIAL', 2, 'ROLE')");
      st.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
              + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
              + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES (101, 'Event_Bind_EnhanceStone', 'MATERIAL', 99, "
              + maxPossessionLimit
              + ", 'RARE', 100.0)");
    }
  }

  private static void verifyWaveRouterWireRoundTrip(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("roulette-wire.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedStockTables(db, 7701, 999);
        Session session = new Session("roulette-wire", null, null);
        session.characterId(7701);
        session.playerSerial(17701);
        session.account("WireTester");
        P12AttendanceRouletteService.configureEventWindow(new P12WaveStateDao(db), true, 0L, 0L);

        List<Packet> sink = new ArrayList<>();
        P12WaveRouter.dispatch(
            db, session, new Packet(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY), sink::add);
        Map<String, Object> first =
            P12BinaryWireCodec.decodeReply(
                P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE),
                sink.get(0).body());
        check(intVal(first, "Result") == 0 && intVal(first, "AttendRoulettePosition") == 1, "wire first 0x06D8");

        sink.clear();
        P12WaveRouter.dispatch(
            db, session, new Packet(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY), sink::add);
        Map<String, Object> second =
            P12BinaryWireCodec.decodeReply(
                P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE),
                sink.get(0).body());
        check(
            intVal(second, "Result") == P12AttendanceRouletteService.RESULT_ALREADY_ATTENDED_TODAY,
            "wire duplicate 0x06D8 returns Result=2");

        sink.clear();
        P12WaveRouter.dispatch(
            db, session, new Packet(P12EventSessionService.OP_EVENT_CONTINUOUS_ATTEND, EMPTY), sink::add);
        Map<String, Object> info =
            P12BinaryWireCodec.decodeReply(
                P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_CONTINUOUS_ATTEND),
                sink.get(0).body());
        check(
            intVal(info, "ContinuousAttendCount") == 1 && intVal(info, "AttendRoulettePosition") == 1,
            "wire 0x1725 matches 0x06D8");

        sink.clear();
        P12WaveRouter.dispatch(
            db, session, new Packet(P12EventSessionService.OP_EVENT_ATTEND_COUNT, EMPTY), sink::add);
        Map<String, Object> count =
            P12BinaryWireCodec.decodeReply(
                P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_ATTEND_COUNT),
                sink.get(0).body());
        check(intVal(count, "AttendCount") == 1, "wire 0x175A matches total_days");

        P12WaveRouter.flushBatchEngine(db);
        SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(db);
        check(engine != null && engine.errors() == 0L, "wire batch engine 0 errors");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyBusinessDayBoundaryRollbackAndCorruptedDate(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("roulette-calendar-rollback.db");
    // Use an arbitrary non-Shanghai zone (America/Los_Angeles) to verify clock.getZone() is ignored.
    MutableClock clock =
        new MutableClock(LocalDate.of(2026, 12, 28), ZoneId.of("America/Los_Angeles"));
    P12AttendanceRouletteService service = new P12AttendanceRouletteService(clock);
    int actorId = 8101;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId, 999);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.configureEventWindow(dao, true, 0L, 0L);

      // Asia/Shanghai 2026-12-29 05:59:59 (UTC 2026-12-28T21:59:59Z) -> business day 2026-12-28.
      clock.setInstant(Instant.parse("2026-12-28T21:59:59Z"));
      Map<String, Object> beforeCut =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      check(intVal(beforeCut, "Result") == P12AttendanceRouletteService.RESULT_OK, "05:59:59 CST spin ok");
      check(
          "2026-12-28".equals(
              scalarText(db, "SELECT last_attend_date FROM p12_attendance_roulette WHERE character_id=8101")),
          "05:59:59 CST maps to business day 2026-12-28");

      // Asia/Shanghai 2026-12-29 06:00:00 (UTC 2026-12-28T22:00:00Z) -> business day 2026-12-29.
      clock.setInstant(Instant.parse("2026-12-28T22:00:00Z"));
      Map<String, Object> atCut =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      check(intVal(atCut, "Result") == P12AttendanceRouletteService.RESULT_OK, "06:00:00 CST spin ok");
      check(
          "2026-12-29".equals(
              scalarText(db, "SELECT last_attend_date FROM p12_attendance_roulette WHERE character_id=8101")),
          "06:00:00 CST maps to business day 2026-12-29");
      verifyQueries(service, dao, actorId, 2, 2, 2, "06:00:00 CST streak=2");

      // UTC midnight 2026-12-29T00:00:01Z (Asia/Shanghai 08:00:01) must NOT reset business day.
      clock.setInstant(Instant.parse("2026-12-29T00:00:01Z"));
      Map<String, Object> afterUtcMidnight =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      check(
          intVal(afterUtcMidnight, "Result")
              == P12AttendanceRouletteService.RESULT_ALREADY_ATTENDED_TODAY,
          "UTC midnight does not reset attendance day");

      // Clock rollback from 2026-12-29 back to 2026-12-28 must reject without modifying state or ledger.
      clock.setInstant(Instant.parse("2026-12-28T10:00:00Z"));
      Map<String, Object> rollbackSpin =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      check(
          intVal(rollbackSpin, "Result")
              == P12AttendanceRouletteService.RESULT_ALREADY_ATTENDED_TODAY,
          "clock rollback rejected with RESULT_ALREADY_ATTENDED_TODAY");
      check(intVal(rollbackSpin, "Count") == 0 && "".equals(rollbackSpin.get("ItemId")),
          "clock rollback grants no reward");
      check(
          "2026-12-29".equals(
              scalarText(db, "SELECT last_attend_date FROM p12_attendance_roulette WHERE character_id=8101")),
          "clock rollback preserves last_attend_date=2026-12-29");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette_reward_log") == 2,
          "clock rollback preserves ledger count=2");

      // Corrupted last_attend_date must fail-closed and roll back without granting reward.
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "UPDATE p12_attendance_roulette SET last_attend_date='CORRUPTED-DATE' WHERE character_id=8101");
      }
      clock.setInstant(Instant.parse("2026-12-30T10:00:00Z"));
      boolean failedClosed = false;
      try {
        call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      } catch (IllegalStateException expected) {
        failedClosed = true;
      }
      check(failedClosed, "corrupted last_attend_date fails closed with IllegalStateException");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette_reward_log") == 2,
          "corrupted last_attend_date writes no reward ledger");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyConcurrentSameDaySpinsGrantOnce(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("roulette-concurrent.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 12, 29), ZoneOffset.UTC);
    P12AttendanceRouletteService service = new P12AttendanceRouletteService(clock);
    int actorId = 8201;
    int threads = 6;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId, 999);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.configureEventWindow(dao, true, 0L, 0L);
      P12AttendanceRouletteService.ensureSchema(dao);
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      CountDownLatch ready = new CountDownLatch(threads);
      CountDownLatch start = new CountDownLatch(1);
      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger dupCount = new AtomicInteger();
      try {
        List<Future<Void>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
          futures.add(
              pool.submit(
                  () -> {
                    ready.countDown();
                    start.await();
                    Map<String, Object> result =
                        call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
                    int code = intVal(result, "Result");
                    if (code == P12AttendanceRouletteService.RESULT_OK) {
                      okCount.incrementAndGet();
                    } else if (code == P12AttendanceRouletteService.RESULT_ALREADY_ATTENDED_TODAY) {
                      dupCount.incrementAndGet();
                    }
                    return null;
                  }));
        }
        ready.await();
        start.countDown();
        for (Future<Void> future : futures) {
          future.get();
        }
      } finally {
        pool.shutdownNow();
      }
      check(okCount.get() == 1, "concurrent spins grant exactly once (ok=" + okCount.get() + ")");
      check(dupCount.get() == threads - 1, "concurrent duplicate spins rejected");
      check(
          scalarInt(db, "SELECT total_days FROM p12_attendance_roulette WHERE character_id=8201") == 1,
          "concurrent spins persist total_days=1");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette_reward_log") == 1,
          "concurrent spins persist single reward ledger row");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyEventWindowFailClosed(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("roulette-event-window.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 5, 10), ZoneOffset.UTC);
    P12AttendanceRouletteService service = new P12AttendanceRouletteService(clock);
    int actorId = 9001;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long now = clock.millis();

      // 1. Unconfigured window: fail-closed with zero DDL and zero wallet/inventory/state writes.
      assertSpinRejected(service, dao, actorId, "unconfigured window");
      check(
          scalarInt(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_event_config'") == 0,
          "unconfigured rejection does not create p12_event_config");
      check(
          scalarInt(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_attendance_roulette'") == 0,
          "unconfigured rejection does not create p12_attendance_roulette");
      check(
          scalarInt(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_attendance_roulette_reward_log'") == 0,
          "unconfigured rejection does not create p12_attendance_roulette_reward_log");
      assertStockUnchanged(db, actorId, 1000, 0, "unconfigured window");
      verifyQueries(service, dao, actorId, 0, 0, 0, "unconfigured read-only queries");

      // Wire router also returns non-zero Result without creating event/roulette tables.
      try {
        Session session = new Session("roulette-window-wire", null, null);
        session.characterId(actorId);
        session.playerSerial(19001);
        session.account("WindowTester");
        List<Packet> sink = new ArrayList<>();
        P12WaveRouter.dispatch(
            db, session, new Packet(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY), sink::add);
        Map<String, Object> wireReply =
            P12BinaryWireCodec.decodeReply(
                P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE),
                sink.get(0).body());
        check(intVal(wireReply, "Result") != 0, "wire unconfigured 0x06D8 returns non-zero Result");
        check(
            scalarInt(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_event_config'") == 0,
            "wire unconfigured does not create p12_event_config");
        check(
            scalarInt(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_attendance_roulette'") == 0,
            "wire unconfigured does not create p12_attendance_roulette");
        assertStockUnchanged(db, actorId, 1000, 0, "wire unconfigured");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
        P12EventConfigStore.resetHighWaterForTesting();
      }

      // 2. Disabled window (enabled=false).
      P12AttendanceRouletteService.configureEventWindow(dao, false, 0L, 0L);
      assertSpinRejected(service, dao, actorId, "disabled window");
      check(
          scalarInt(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_attendance_roulette'") == 0,
          "disabled rejection does not create p12_attendance_roulette");
      assertStockUnchanged(db, actorId, 1000, 0, "disabled window");

      // 3. Not-yet-started window (nowMillis < startAtMillis).
      P12AttendanceRouletteService.configureEventWindow(dao, true, now + 60_000L, now + 120_000L);
      assertSpinRejected(service, dao, actorId, "not-yet-started window");
      check(
          scalarInt(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_attendance_roulette'") == 0,
          "not-yet-started rejection does not create p12_attendance_roulette");
      assertStockUnchanged(db, actorId, 1000, 0, "not-yet-started window");

      // 4. Expired window (nowMillis > endAtMillis).
      P12AttendanceRouletteService.configureEventWindow(dao, true, now - 120_000L, now - 60_000L);
      assertSpinRejected(service, dao, actorId, "expired window");
      check(
          scalarInt(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_attendance_roulette'") == 0,
          "expired rejection does not create p12_attendance_roulette");
      assertStockUnchanged(db, actorId, 1000, 0, "expired window");

      // 5. Inverted window (startAt > endAt): rejected at configure time AND fail-closed in-tx if DB corrupted.
      boolean invertedConfigRejected = false;
      try {
        P12AttendanceRouletteService.configureEventWindow(dao, true, now + 60_000L, now - 60_000L);
      } catch (IllegalArgumentException expected) {
        invertedConfigRejected = true;
      }
      check(invertedConfigRejected, "configureEventWindow rejects inverted window");
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT OR REPLACE INTO p12_event_config(event_key, enabled, start_at, end_at, updated_at) "
                + "VALUES ('" + P12AttendanceRouletteService.eventKey(null) + "', 1, "
                + (now + 60_000L) + ", " + (now - 60_000L) + ", " + now + ")");
      }
      assertSpinRejected(service, dao, actorId, "inverted window");
      try (Connection conn = db.open()) {
        check(
            !P12EventConfigStore.isEventActiveInTx(
                conn, P12AttendanceRouletteService.eventKey(null), now),
            "isEventActiveInTx rejects inverted window");
      }

      // 6. Active window succeeds; subsequent day after disabling/expiring rejects without mutating state.
      P12AttendanceRouletteService.configureEventWindow(dao, true, now - 60_000L, now + 60_000L);
      try (Connection conn = db.open()) {
        check(
            P12EventConfigStore.isEventActiveInTx(
                conn, P12AttendanceRouletteService.eventKey(P12AttendanceRouletteService.DEFAULT_EVENT_ID), now),
            "isEventActiveInTx accepts active window");
      }
      Map<String, Object> activeSpin =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      check(intVal(activeSpin, "Result") == P12AttendanceRouletteService.RESULT_OK, "active window spin ok");
      int goldAfterActive = 1000 + (int) P12AttendanceRouletteService.rewardForPosition(1).gold();
      int itemsAfterActive = P12AttendanceRouletteService.rewardForPosition(1).count();
      assertStockUnchanged(db, actorId, goldAfterActive, itemsAfterActive, "post-active spin");

      clock.advanceDays(1);
      assertSpinRejected(service, dao, actorId, "expired on next day");
      check(
          scalarInt(db, "SELECT total_days FROM p12_attendance_roulette WHERE character_id=" + actorId) == 1,
          "expired next-day rejection preserves roulette state row");
      assertStockUnchanged(db, actorId, goldAfterActive, itemsAfterActive, "expired on next day");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void assertSpinRejected(
      P12AttendanceRouletteService service, P12WaveStateDao dao, int actorId, String phase) {
    boolean rejected = false;
    try {
      call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
    } catch (BusinessRejectionException expected) {
      rejected = true;
    }
    check(rejected, phase + " throws BusinessRejectionException");
  }

  private static void assertStockUnchanged(
      Database db, int actorId, int expectedGold, int expectedItems, String phase) throws SQLException {
    check(
        scalarInt(db, "SELECT gold FROM game_character WHERE id=" + actorId) == expectedGold,
        phase + " preserves gold=" + expectedGold);
    check(
        scalarInt(
                db,
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id="
                    + actorId
                    + " AND item_id='Event_Bind_EnhanceStone'")
            == expectedItems,
        phase + " preserves item count=" + expectedItems);
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void verifyMissingStockAndCatalogFailClosed(Path tempDir) throws Exception {
    Path noStockDb = tempDir.resolve("roulette-nostock.db");
    Path missingItemDb = tempDir.resolve("roulette-noitem.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 6, 1), ZoneOffset.UTC);
    P12AttendanceRouletteService service = new P12AttendanceRouletteService(clock);
    int actorId = 9101;
    try (Database db = new Database(noStockDb.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.configureEventWindow(dao, true, 0L, 0L);
      assertSpinRejected(service, dao, actorId, "missing stock tables");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette") == 0,
          "missing stock tables rolls back p12_attendance_roulette");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette_reward_log") == 0,
          "missing stock tables rolls back reward log");
    } finally {
      deleteDbFiles(noStockDb);
    }
    try (Database db = new Database(missingItemDb.toString())) {
      seedStockTables(db, actorId, 999);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("DELETE FROM ItemInfo WHERE Id = 'Event_Bind_EnhanceStone'");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.configureEventWindow(dao, true, 0L, 0L);
      assertSpinRejected(service, dao, actorId, "missing ItemInfo catalog row");
      check(
          scalarInt(db, "SELECT gold FROM game_character WHERE id=" + actorId) == 1000,
          "missing ItemInfo rolls back gold");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette") == 0,
          "missing ItemInfo rolls back p12_attendance_roulette");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette_reward_log") == 0,
          "missing ItemInfo rolls back reward log");
    } finally {
      deleteDbFiles(missingItemDb);
    }
  }

  private static void verifyMonotonicClockRollbackRejectsExpiredWindow(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("roulette-monotonic-rollback.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 7, 1), ZoneOffset.UTC);
    P12AttendanceRouletteService service = new P12AttendanceRouletteService(clock);
    int actorRoulette = 9201;
    int actorRegular = 9202;
    P12EventConfigStore.resetHighWaterForTesting();
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorRoulette, 999);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO game_character(id, account_id, name, level, gold, dia) "
                + "VALUES (" + actorRegular + ", 2, 'RegularHero', 60, 1000, 0)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long windowStart = clock.millis() - 60_000L;
      long windowEnd = clock.millis() + 60_000L;
      P12AttendanceRouletteService.configureEventWindow(dao, true, windowStart, windowEnd);
      P12AttendanceRouletteService.configureEventWindow(
          dao, P12AttendanceRouletteService.REGULAR_EVENT_ID, true, windowStart, windowEnd);

      // Advance high-water mark past windowEnd (simulating server time moving past event end).
      long pastEnd = windowEnd + 60_000L;
      long jumped = P12EventConfigStore.monotonicNowMillis(pastEnd);
      check(jumped >= pastEnd, "monotonic high-water advanced past window end");

      // Clock is still inside [windowStart, windowEnd] (simulating clock rollback):
      // un-attended characters must be rejected on both 0x06D8 and 0x4D29 with zero writes/DDL.
      assertSpinRejected(service, dao, actorRoulette, "0x06D8 clock rollback past expired window");
      boolean regularRejected = false;
      try {
        call(service, dao, actorRegular, P12EventSessionService.OP_EVENT_ATTENDANCE);
      } catch (BusinessRejectionException expected) {
        regularRejected = true;
      }
      check(regularRejected, "0x4D29 clock rollback past expired window throws BusinessRejectionException");
      check(
          scalarInt(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_attendance_roulette'") == 0,
          "clock rollback rejection creates no p12_attendance_roulette table");
      assertStockUnchanged(db, actorRoulette, 1000, 0, "0x06D8 clock rollback");
      assertStockUnchanged(db, actorRegular, 1000, 0, "0x4D29 clock rollback");
    } finally {
      P12EventConfigStore.resetHighWaterForTesting();
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyRegularAttendancePreDdlGateAndProgressKeyIsolation(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("roulette-0x4d29-gate-isolation.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 8, 1), ZoneOffset.UTC);
    P12AttendanceRouletteService service = new P12AttendanceRouletteService(clock);
    int actorId = 9301;
    P12EventConfigStore.resetHighWaterForTesting();
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId, 999);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE p12_event_progress("
                + "character_id INTEGER NOT NULL,"
                + "event_key TEXT NOT NULL,"
                + "progress_value INTEGER NOT NULL DEFAULT 0,"
                + "updated_at INTEGER NOT NULL DEFAULT 0,"
                + "PRIMARY KEY(character_id, event_key))");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 1. 0x4D29 with unconfigured window fails closed BEFORE ensureSchema (zero DDL).
      boolean unconfiguredRejected = false;
      try {
        call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTENDANCE);
      } catch (BusinessRejectionException expected) {
        unconfiguredRejected = true;
      }
      check(unconfiguredRejected, "0x4D29 unconfigured window throws BusinessRejectionException");
      check(
          scalarInt(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_attendance_roulette'") == 0,
          "0x4D29 unconfigured rejection does not create p12_attendance_roulette");
      check(
          scalarInt(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p12_attendance_roulette_reward_log'") == 0,
          "0x4D29 unconfigured rejection does not create p12_attendance_roulette_reward_log");
      assertStockUnchanged(db, actorId, 1000, 0, "0x4D29 unconfigured window");

      // 2. 0x06D8 (DEFAULT) builds a 2-day streak -> p12_event_progress('continuous_attend') = 2.
      P12AttendanceRouletteService.configureEventWindow(dao, true, 0L, 0L);
      P12AttendanceRouletteService.configureEventWindow(
          dao, P12AttendanceRouletteService.REGULAR_EVENT_ID, true, 0L, 0L);
      P12AttendanceRouletteService.configureEventWindow(dao, "EVT_CUSTOM_ATTEND", true, 0L, 0L);

      Map<String, Object> day1 =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      check(intVal(day1, "Result") == P12AttendanceRouletteService.RESULT_OK, "isolation day1 0x06D8 ok");
      clock.advanceDays(1);
      Map<String, Object> day2 =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      check(intVal(day2, "Result") == P12AttendanceRouletteService.RESULT_OK, "isolation day2 0x06D8 ok");
      check(
          scalarInt(
                  db,
                  "SELECT progress_value FROM p12_event_progress WHERE character_id="
                      + actorId
                      + " AND event_key='continuous_attend'")
              == 2,
          "0x06D8 day2 writes continuous_attend=2");

      // 3. 0x4D29 (REGULAR_ATTENDANCE & custom eventId) must NOT overwrite continuous_attend=2.
      Map<String, Object> regular =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTENDANCE);
      check(intVal(regular, "Result") == P12AttendanceRouletteService.RESULT_OK, "isolation 0x4D29 REGULAR ok");

      Map<String, Object> customOverrides = new LinkedHashMap<>();
      boolean customHandled =
          service.handle(
              dao,
              actorId,
              P12EventSessionService.OP_EVENT_ATTENDANCE,
              new Packet(
                  P12EventSessionService.OP_EVENT_ATTENDANCE,
                  RoleListBuilder.wstr("EVT_CUSTOM_ATTEND")),
              customOverrides);
      check(customHandled && intVal(customOverrides, "Result") == P12AttendanceRouletteService.RESULT_OK,
          "isolation 0x4D29 custom event ok");

      check(
          scalarInt(
                  db,
                  "SELECT progress_value FROM p12_event_progress WHERE character_id="
                      + actorId
                      + " AND event_key='continuous_attend'")
              == 2,
          "0x4D29 does not overwrite DEFAULT continuous_attend=2");
      check(
          scalarInt(
                  db,
                  "SELECT progress_value FROM p12_event_progress WHERE character_id="
                      + actorId
                      + " AND event_key='continuous_attend:REGULAR_ATTENDANCE'")
              == 1,
          "0x4D29 writes isolated continuous_attend:REGULAR_ATTENDANCE=1");
      check(
          scalarInt(
                  db,
                  "SELECT progress_value FROM p12_event_progress WHERE character_id="
                      + actorId
                      + " AND event_key='continuous_attend:EVT_CUSTOM_ATTEND'")
              == 1,
          "0x4D29 writes isolated continuous_attend:EVT_CUSTOM_ATTEND=1");
    } finally {
      P12EventConfigStore.resetHighWaterForTesting();
      deleteDbFiles(dbPath);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-attendance-roulette-");
    try {
      P12EventConfigStore.resetHighWaterForTesting();
      verifyCoreStateMachineAndRollback(tempDir);
      P12EventConfigStore.resetHighWaterForTesting();
      verifyStockInventoryGrantAndFullRollback(tempDir);
      P12EventConfigStore.resetHighWaterForTesting();
      verifyWaveRouterWireRoundTrip(tempDir);
      P12EventConfigStore.resetHighWaterForTesting();
      verifyBusinessDayBoundaryRollbackAndCorruptedDate(tempDir);
      P12EventConfigStore.resetHighWaterForTesting();
      verifyConcurrentSameDaySpinsGrantOnce(tempDir);
      P12EventConfigStore.resetHighWaterForTesting();
      verifyEventWindowFailClosed(tempDir);
      P12EventConfigStore.resetHighWaterForTesting();
      verifyMissingStockAndCatalogFailClosed(tempDir);
      P12EventConfigStore.resetHighWaterForTesting();
      verifyMonotonicClockRollbackRejectsExpiredWindow(tempDir);
      P12EventConfigStore.resetHighWaterForTesting();
      verifyRegularAttendancePreDdlGateAndProgressKeyIsolation(tempDir);
      System.out.println(
          "{\"p12AttendanceRouletteAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      P12EventConfigStore.resetHighWaterForTesting();
      Files.deleteIfExists(tempDir);
    }
  }
}
