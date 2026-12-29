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
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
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

      // Day 1 spin credits gold and inventory item atomically.
      Map<String, Object> day1 =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      check(intVal(day1, "Result") == 0, "stock day1 Result=0");
      check(Boolean.TRUE.equals(day1.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)), "gold sync flag");
      long expectedGold = 1000L + P12AttendanceRouletteService.rewardForPosition(1).gold();
      check(
          scalarInt(db, "SELECT gold FROM game_character WHERE id=6001") == (int) expectedGold,
          "stock gold credited");
      check(
          scalarInt(
                  db,
                  "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=6001"
                      + " AND item_id='Event_Bind_EnhanceStone'")
              == P12AttendanceRouletteService.rewardForPosition(1).count(),
          "stock item credited");
      check(
          "STOCK_INVENTORY_AND_WALLET".equals(
              scalarText(db, "SELECT delivery_mode FROM p12_attendance_roulette_reward_log")),
          "delivery_mode=STOCK_INVENTORY_AND_WALLET");

      // Day 2: maxPossessionLimit = 1 is already reached -> RewardInventory.Full rolls back gold + state.
      clock.advanceDays(1);
      boolean rejected = false;
      try {
        call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      } catch (BusinessRejectionException expected) {
        rejected = true;
      }
      check(rejected, "full inventory rejects day2 spin");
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
      // MaxPossessionLimit = 1 allows Day 1 (count=1) and triggers RewardInventory.Full on Day 2.
      st.execute(
          "INSERT INTO ItemInfo VALUES (101, 'Event_Bind_EnhanceStone', 'MATERIAL', 99, 1, 'RARE', 100.0)");
    }
  }

  private static void verifyWaveRouterWireRoundTrip(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("roulette-wire.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        Session session = new Session("roulette-wire", null, null);
        session.characterId(7701);
        session.playerSerial(17701);
        session.account("WireTester");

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

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-attendance-roulette-");
    try {
      verifyCoreStateMachineAndRollback(tempDir);
      verifyStockInventoryGrantAndFullRollback(tempDir);
      verifyWaveRouterWireRoundTrip(tempDir);
      System.out.println(
          "{\"p12AttendanceRouletteAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }
}
