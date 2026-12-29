/* 【模块职责】用可控时钟验证连续签到轮盘的自然日去重、连续递增、断签归1、重登保持与异常回滚。
 * 【上游入口与下游输出】创建隔离临时 SQLite 库，调用 P12AttendanceRouletteService 与 P12WaveRouter 并校验数据库行。
 * 【线程模型与不变量】所有用例使用固定 ZoneId 与可变测试时钟，不依赖宿主机日期且不修改真实存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更签到轮盘逻辑后执行 java -ea org.jfzr.feature.P12AttendanceRouletteRegression。
 */

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class P12AttendanceRouletteRegression {
  private static final ZoneId ZONE = ZoneId.of("UTC");
  private static final byte[] EMPTY = new byte[0];
  private static int assertions;

  private P12AttendanceRouletteRegression() {}

  private static final class MutableClock extends Clock {
    private Instant instant;

    private MutableClock(LocalDate date) {
      this.instant = date.atStartOfDay(ZONE).plusHours(10).toInstant();
    }

    private void setDate(LocalDate date) {
      this.instant = date.atStartOfDay(ZONE).plusHours(10).toInstant();
    }

    @Override
    public ZoneId getZone() {
      return ZONE;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return instant;
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12AttendanceRouletteRegression failed: " + label);
    }
  }

  private static String scalar(Database database, String sql) throws Exception {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(sql)) {
      check(rows.next(), "query returned no row: " + sql);
      return rows.getString(1);
    }
  }

  private static int number(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static void verifyDailyDedupStreakAndRelogin(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("roulette-core.db");
    LocalDate day1 = LocalDate.of(2026, 6, 10);
    MutableClock clock = new MutableClock(day1);
    P12AttendanceRouletteService service = new P12AttendanceRouletteService(clock);
    int charId = 7101;

    try (Database database = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(database);

      // 1. Read-only queries before any spin return 0 without creating rows.
      Map<String, Object> info0 = new LinkedHashMap<>();
      service.queryContinuousAttendInfo(
          dao, charId, new Packet(P12EventSessionService.OP_EVENT_CONTINUOUS_ATTEND, EMPTY), info0);
      check(number(info0, "Result") == 0, "initial 0x1725 Result=0");
      check(number(info0, "ContinuousAttendCount") == 0, "initial 0x1725 ContinuousAttendCount=0");
      check(number(info0, "AttendRoulettePosition") == 0, "initial 0x1725 AttendRoulettePosition=0");

      Map<String, Object> count0 = new LinkedHashMap<>();
      service.queryAttendCount(
          dao, charId, new Packet(P12EventSessionService.OP_EVENT_ATTEND_COUNT, EMPTY), count0);
      check(number(count0, "AttendCount") == 0, "initial 0x175A AttendCount=0");

      // 2. Day 1 first spin succeeds.
      Map<String, Object> spin1 = new LinkedHashMap<>();
      service.playAttendRoulette(
          dao, charId, new Packet(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY), spin1);
      check(number(spin1, "Result") == 0, "day1 first spin Result=0");
      check(number(spin1, "AttendRoulettePosition") == 1, "day1 position=1");
      check("Event_Bind_EnhanceStone".equals(spin1.get("ItemId")), "day1 reward item id");
      check(number(spin1, "Count") == 1, "day1 reward count=1");
      check("1".equals(scalar(database, "SELECT count(*) FROM p12_idempotency_ledger")), "day1 ledger row");

      // 0x1725 and 0x175A match immediately.
      Map<String, Object> info1 = new LinkedHashMap<>();
      service.queryContinuousAttendInfo(
          dao, charId, new Packet(P12EventSessionService.OP_EVENT_CONTINUOUS_ATTEND, EMPTY), info1);
      check(number(info1, "ContinuousAttendCount") == 1, "day1 0x1725 ContinuousAttendCount=1");
      check(number(info1, "AttendRoulettePosition") == 1, "day1 0x1725 AttendRoulettePosition=1");

      Map<String, Object> count1 = new LinkedHashMap<>();
      service.queryAttendCount(
          dao, charId, new Packet(P12EventSessionService.OP_EVENT_ATTEND_COUNT, EMPTY), count1);
      check(number(count1, "AttendCount") == 1, "day1 0x175A AttendCount=1");

      // 3. Same-day duplicate spin is rejected and DB stays unchanged.
      Map<String, Object> dup1 = new LinkedHashMap<>();
      service.playAttendRoulette(
          dao, charId, new Packet(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY), dup1);
      check(
          number(dup1, "Result") == P12AttendanceRouletteService.RESULT_ALREADY_ATTENDED,
          "same-day duplicate rejected with non-zero code");
      check(number(dup1, "Count") == 0, "same-day duplicate grants 0 items");
      check(
          "1|1|1".equals(
              scalar(
                  database,
                  "SELECT continuous_days || '|' || total_days || '|' || roulette_position "
                      + "FROM p12_attendance_roulette WHERE character_id=7101")),
          "same-day duplicate leaves DB unchanged");
      check("1".equals(scalar(database, "SELECT count(*) FROM p12_idempotency_ledger")), "duplicate no ledger");

      // 4. Relogin persistence: fresh DAO + service instance on same DB.
      P12WaveStateDao reloginDao = new P12WaveStateDao(database);
      P12AttendanceRouletteService reloginService = new P12AttendanceRouletteService(clock);
      Map<String, Object> reloginInfo = new LinkedHashMap<>();
      reloginService.queryContinuousAttendInfo(
          reloginDao,
          charId,
          new Packet(P12EventSessionService.OP_EVENT_CONTINUOUS_ATTEND, EMPTY),
          reloginInfo);
      check(number(reloginInfo, "ContinuousAttendCount") == 1, "relogin preserves streak");
      check(number(reloginInfo, "AttendRoulettePosition") == 1, "relogin preserves position");
      Map<String, Object> reloginDup = new LinkedHashMap<>();
      reloginService.playAttendRoulette(
          reloginDao,
          charId,
          new Packet(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY),
          reloginDup);
      check(
          number(reloginDup, "Result") == P12AttendanceRouletteService.RESULT_ALREADY_ATTENDED,
          "relogin still rejects same-day duplicate");

      // 5. Day 2 (+1 day): streak increments to 2.
      clock.setDate(day1.plusDays(1));
      Map<String, Object> spin2 = new LinkedHashMap<>();
      service.playAttendRoulette(
          dao, charId, new Packet(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY), spin2);
      check(number(spin2, "Result") == 0, "day2 spin Result=0");
      check(number(spin2, "AttendRoulettePosition") == 2, "day2 position=2");
      Map<String, Object> info2 = new LinkedHashMap<>();
      service.queryContinuousAttendInfo(
          dao, charId, new Packet(P12EventSessionService.OP_EVENT_CONTINUOUS_ATTEND, EMPTY), info2);
      check(number(info2, "ContinuousAttendCount") == 2, "day2 0x1725 streak=2");
      check(number(info2, "AttendRoulettePosition") == 2, "day2 0x1725 position=2");

      // 6. Day 5 (+3 days after day 2): broken streak before spin, resets to 1 on spin.
      clock.setDate(day1.plusDays(4));
      Map<String, Object> brokenInfo = new LinkedHashMap<>();
      service.queryContinuousAttendInfo(
          dao,
          charId,
          new Packet(P12EventSessionService.OP_EVENT_CONTINUOUS_ATTEND, EMPTY),
          brokenInfo);
      check(number(brokenInfo, "ContinuousAttendCount") == 0, "gap>=2 days 0x1725 displays streak=0");
      check(number(brokenInfo, "AttendRoulettePosition") == 2, "gap>=2 days 0x1725 keeps last position=2");

      Map<String, Object> spin5 = new LinkedHashMap<>();
      service.playAttendRoulette(
          dao, charId, new Packet(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY), spin5);
      check(number(spin5, "Result") == 0, "day5 spin Result=0");
      check(number(spin5, "AttendRoulettePosition") == 1, "day5 position resets to 1");
      check(
          "1|3|1".equals(
              scalar(
                  database,
                  "SELECT continuous_days || '|' || total_days || '|' || roulette_position "
                      + "FROM p12_attendance_roulette WHERE character_id=7101")),
          "day5 DB has continuous=1, total=3, position=1");
      Map<String, Object> count5 = new LinkedHashMap<>();
      service.queryAttendCount(
          dao, charId, new Packet(P12EventSessionService.OP_EVENT_ATTEND_COUNT, EMPTY), count5);
      check(number(count5, "AttendCount") == 3, "day5 0x175A AttendCount=3");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyInventoryGrantAndAtomicRollback(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("roulette-inv.db");
    LocalDate day1 = LocalDate.of(2026, 7, 1);
    MutableClock clock = new MutableClock(day1);
    P12AttendanceRouletteService service = new P12AttendanceRouletteService(clock);
    int charId = 7201;

    try (Database database = new Database(dbPath.toString())) {
      seedInventoryTables(database);
      P12WaveStateDao dao = new P12WaveStateDao(database);

      // Day 1: succeeds and grants 1 real stack into character_inventory (MaxPossessionLimit = 1).
      Map<String, Object> spin1 = new LinkedHashMap<>();
      service.playAttendRoulette(
          dao, charId, new Packet(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY), spin1);
      check(number(spin1, "Result") == 0, "stock inventory spin1 Result=0");
      check(
          "1".equals(
              scalar(
                  database,
                  "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=7201 AND item_id='Event_Bind_EnhanceStone'")),
          "stock inventory granted 1 Event_Bind_EnhanceStone");

      // Day 2: MaxPossessionLimit=1 triggers RewardInventory.Full -> entire transaction rolls back.
      clock.setDate(day1.plusDays(1));
      Map<String, Object> spin2 = new LinkedHashMap<>();
      service.playAttendRoulette(
          dao, charId, new Packet(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY), spin2);
      check(
          number(spin2, "Result") == P12AttendanceRouletteService.RESULT_REWARD_FAILED,
          "full inventory reward failure returns non-zero Result");
      check(
          "2026-07-01|1|1|1".equals(
              scalar(
                  database,
                  "SELECT last_attend_date || '|' || continuous_days || '|' || total_days || '|' || roulette_position "
                      + "FROM p12_attendance_roulette WHERE character_id=7201")),
          "reward failure rolled back p12_attendance_roulette");
      check(
          "1".equals(scalar(database, "SELECT count(*) FROM p12_idempotency_ledger")),
          "reward failure rolled back p12_idempotency_ledger");
      check(
          "1".equals(
              scalar(
                  database,
                  "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=7201 AND item_id='Event_Bind_EnhanceStone'")),
          "reward failure kept inventory unchanged");
    } finally {
      deleteDbFiles(dbPath);
    }

    // Also verify schema survives when the very first business transaction rolls back on a brand-new DB.
    Path freshDbPath = tempDir.resolve("roulette-fresh-rollback.db");
    try (Database freshDb = new Database(freshDbPath.toString())) {
      seedInventoryTables(freshDb);
      try (Connection conn = freshDb.open();
          Statement st = conn.createStatement()) {
        // Pre-fill item to hit MaxPossessionLimit=1 on the very first spin.
        st.execute(
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
                + "VALUES(7202,0,0,1,0,'Event_Bind_EnhanceStone',1,'RARE',0,1,0,1)");
      }
      P12WaveStateDao freshDao = new P12WaveStateDao(freshDb);
      Map<String, Object> failedFirst = new LinkedHashMap<>();
      service.playAttendRoulette(
          freshDao,
          7202,
          new Packet(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY),
          failedFirst);
      check(
          number(failedFirst, "Result") == P12AttendanceRouletteService.RESULT_REWARD_FAILED,
          "fresh DB first-spin reward failure returns non-zero");
      check(
          "1".equals(
              scalar(
                  freshDb,
                  "SELECT count(*) FROM sqlite_schema WHERE type='table' AND name='p12_attendance_roulette'")),
          "ensureSchema outside runAtomic survives first-spin rollback");
      check(
          "0".equals(scalar(freshDb, "SELECT count(*) FROM p12_attendance_roulette")),
          "rolled back first spin leaves 0 rows");
    } finally {
      deleteDbFiles(freshDbPath);
    }
  }

  private static void verifyWaveRouterIntegration(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("roulette-router.db");
    try (Database database = new Database(dbPath.toString())) {
      try {
        Session session = new Session("roulette-router-test", null, null);
        session.characterId(7301);
        session.playerSerial(43001);
        session.account("RouletteTester");

        Map<String, Object> first = dispatchAndDecode(database, session, 0x06D8, EMPTY);
        check(number(first, "Result") == 0, "router 0x06D8 first Result=0");
        check(number(first, "AttendRoulettePosition") == 1, "router 0x06D8 first position=1");

        Map<String, Object> dup = dispatchAndDecode(database, session, 0x06D8, EMPTY);
        check(number(dup, "Result") != 0, "router 0x06D8 same-day duplicate rejected");

        Map<String, Object> info = dispatchAndDecode(database, session, 0x1725, EMPTY);
        check(number(info, "Result") == 0, "router 0x1725 Result=0");
        check(number(info, "ContinuousAttendCount") == 1, "router 0x1725 ContinuousAttendCount=1");
        check(number(info, "AttendRoulettePosition") == 1, "router 0x1725 AttendRoulettePosition=1");

        Map<String, Object> count = dispatchAndDecode(database, session, 0x175A, EMPTY);
        check(number(count, "AttendCount") == 1, "router 0x175A AttendCount=1");

        Map<String, Object> malformed =
            dispatchAndDecode(database, session, 0x06D8, new byte[] {(byte) 0xFF, (byte) 0xFF});
        check(number(malformed, "Result") != 0, "router 0x06D8 malformed payload rejected");

        P12WaveRouter.flushBatchEngine(database);
        check(P12WaveRouter.batchEngineFor(database).errors() == 0L, "router WAL batch engine 0 errors");
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static Map<String, Object> dispatchAndDecode(
      Database database, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(database, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "dispatched 0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static void seedInventoryTables(Database database) throws Exception {
    try (Connection conn = database.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      st.execute("INSERT INTO inventory_tab_map VALUES('MATERIAL', 1, 'COMMON')");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL,"
              + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL,"
              + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES(1, 'Event_Bind_EnhanceStone', 'MATERIAL', 99, 1, 'RARE', 0.0)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,"
              + "slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,"
              + "item_serial_hi INTEGER NOT NULL DEFAULT 0,"
              + "item_id TEXT NOT NULL,"
              + "item_row_id INTEGER NOT NULL,"
              + "grade TEXT NOT NULL,"
              + "durability REAL NOT NULL DEFAULT 0,"
              + "stack_count INTEGER NOT NULL,"
              + "equipped INTEGER NOT NULL DEFAULT 0,"
              + "tab INTEGER NOT NULL DEFAULT 0,"
              + "option_choice TEXT)");
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-attend-roulette-");
    try {
      verifyDailyDedupStreakAndRelogin(tempDir);
      verifyInventoryGrantAndAtomicRollback(tempDir);
      verifyWaveRouterIntegration(tempDir);
      System.out.println(
          "{\"p12AttendanceRouletteAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }
}
