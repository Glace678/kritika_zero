// 【模块职责】验证 P12 活动东八区 06:00 业务日切、白名单校验、固定步长与并发事务幂等。
// 【上游入口与下游输出】由 Phase19ProgressionProof 调用，在隔离临时 SQLite 库上验证真实路由与 DAO。
// 【线程模型与不变量】并发压测 0x06D8 仅成功一次；UTC 时区下仍严格按东八区业务日去重且测试后恢复时区。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 Phase19ProgressionProof 即可执行全部断言，不触碰生产库。

package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12AttendanceRouletteService;
import org.jfzr.feature.P12ConfiguredEventService;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12BingoEventService;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

final class P12EventDailyLimitProof {
  private static final byte[] EMPTY = new byte[0];

  private P12EventDailyLimitProof() {}

  static void verify() throws Exception {
    Path dir = Files.createTempDirectory("phase19-p12-event-");
    Path dbPath = dir.resolve("events.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedActors(db);
        verifySchoolAttendanceUtcTimezone(db);
        verifyRecordEventWhitelistAndFixedStep(db);
        verifyConcurrentAttendRoulette(db);
        verifyMinigameDailyLimitsAndQueries(db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS P12 event UTC+8 business day, whitelist, fixed step, "
        + "daily limits, and concurrent 0x06D8 idempotency");
  }

  private static void seedActors(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE,"
          + " banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
          + " name TEXT, level INTEGER, gold INTEGER NOT NULL DEFAULT 10000,"
          + " dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT, updated_at TEXT)");
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL,"
          + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
          + " tab INTEGER NOT NULL, item_row_id INTEGER NOT NULL,"
          + " item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0,"
          + " enhance_level INTEGER NOT NULL DEFAULT 0, durability REAL NOT NULL DEFAULT 100,"
          + " grade TEXT NOT NULL DEFAULT 'NORMAL', option_choice TEXT NOT NULL DEFAULT '')");
      st.execute("CREATE TABLE character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo("
          + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml', 1, 24, 0)");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      st.execute("INSERT INTO inventory_tab_map VALUES('MATERIAL', 2, 'ROLE')");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL,"
          + " MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL,"
          + " Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute("INSERT INTO ItemInfo VALUES(101, 'Event_Bind_EnhanceStone', 'MATERIAL', 999, 0, 'RARE', 100.0)");
      st.execute("INSERT INTO account(id,login) VALUES(501,'UtcTester'),(502,'RaceTester')");
      st.execute("INSERT INTO game_character VALUES"
          + "(601,501,'HeroA',40,10000,0,NULL,'now'),(602,501,'HeroB',40,10000,0,NULL,'now'),(603,502,'HeroC',40,10000,0,NULL,'now')");
    }
  }

  private static void verifySchoolAttendanceUtcTimezone(Database db) throws Exception {
    TimeZone previous = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    try {
      need(DailyGrants.businessDay(LocalDateTime.of(2026, 6, 15, 5, 59, 59))
          .equals(LocalDate.of(2026, 6, 14)), "05:59 UTC+8 must belong to previous business day");
      need(DailyGrants.businessDay(LocalDateTime.of(2026, 6, 15, 6, 0, 0))
          .equals(LocalDate.of(2026, 6, 15)), "06:00 UTC+8 must roll over to new business day");
      Session heroA = actor(601, 501L, "UtcTester");
      Session heroB = actor(602, 501L, "UtcTester");
      String expectedDay = DailyGrants.businessDay().toString();
      var badEvent = dispatchReply(db, heroA, P12EventSessionService.OP_SCHOOL_ATTENDANCE_V2,
          RoleListBuilder.wstr("UnregisteredCampus"));
      need(!isSuccess(badEvent), "unregistered school eventId must be rejected");
      need(scalarLong(db, "SELECT count(*) FROM sqlite_master WHERE name='p14_school_attendance'") == 0
          || scalarLong(db, "SELECT count(*) FROM p14_school_attendance") == 0,
          "rejected school event must not persist rows");
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      long now = System.currentTimeMillis();
      P12EventConfigStore.configureWindow(dao, "school:Campus", true, now - 60_000L, now + 60_000L);
      var first = dispatchReply(db, heroA, P12EventSessionService.OP_SCHOOL_ATTENDANCE_V2,
          RoleListBuilder.wstr("Campus"));
      need(isSuccess(first) && intField(first, "AccountAttendCount") == 1,
          "first registered school attendance should succeed");
      var duplicate = dispatchReply(db, heroB, P12EventSessionService.OP_SCHOOL_ATTENDANCE_V2,
          RoleListBuilder.wstr("Campus"));
      need(!isSuccess(duplicate), "same-account same-business-day school attendance must fail");
      need(expectedDay.equals(scalarText(db,
          "SELECT server_day FROM p14_school_attendance WHERE account_id=501 AND event_id='Campus'")),
          "school attendance must record UTC+8 business day under UTC JVM timezone");
      need(scalarLong(db, "SELECT count(*) FROM p14_school_attendance WHERE account_id=501") == 1,
          "duplicate school attendance must not add rows");
    } finally {
      TimeZone.setDefault(previous);
    }
  }

  private static void verifyRecordEventWhitelistAndFixedStep(Database db) throws Exception {
    Session heroA = actor(601, 501L, "UtcTester");
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    long now = System.currentTimeMillis();
    P12EventConfigStore.configureWindow(dao, "lucky_draw:record", true, now - 60_000L, now + 60_000L);
    P12EventConfigStore.configureWindow(
        dao, P12ConfiguredEventService.PRESENT_READY_EVENT_KEY, true, now - 60_000L, now + 60_000L);
    byte[] badId = new PacketWriter().bytes(RoleListBuilder.wstr("evil_unregistered")).u32(1).toByteArray();
    need(!isSuccess(dispatchReply(db, heroA, P12EventSessionService.OP_EVENT_LUCKY_DRAW, badId)),
        "unregistered lucky draw eventId must be rejected");
    need(dao.loadEventProgress(601, "lucky_draw:evil_unregistered") == 0,
        "unregistered lucky draw must not write progress");
    byte[] hugeCount = new PacketWriter().bytes(RoleListBuilder.wstr("record")).u32(99999).toByteArray();
    need(!isSuccess(dispatchReply(db, heroA, P12EventSessionService.OP_EVENT_LUCKY_DRAW, hugeCount)),
        "oversized lucky draw count must be rejected");
    need(dao.loadEventProgress(601, "lucky_draw:record") == 0,
        "oversized lucky draw count must not write progress");
    byte[] validDraw = new PacketWriter().bytes(RoleListBuilder.wstr("record")).u32(3).toByteArray();
    need(isSuccess(dispatchReply(db, heroA, P12EventSessionService.OP_EVENT_LUCKY_DRAW, validDraw)),
        "first valid lucky draw should succeed");
    need(dao.loadEventProgress(601, "lucky_draw:record") == 3,
        "lucky draw consumes daily quota cap of 3 with real inventory grants");
    need(!isSuccess(dispatchReply(db, heroA, P12EventSessionService.OP_EVENT_LUCKY_DRAW, validDraw)),
        "second lucky draw on same business day must be rejected");
    need(dao.loadEventProgress(601, "lucky_draw:record") == 3,
        "rejected repeat lucky draw must keep progress unchanged");
    byte[] hugePresent = new PacketWriter().u64(602L).u32(500).toByteArray();
    need(!isSuccess(dispatchReply(db, heroA, P12EventSessionService.OP_EVENT_PRESENT_READY, hugePresent)),
        "oversized present ready count must be rejected");
    need(dao.loadEventProgress(601, "event_present_ready") == 0,
        "oversized present ready must not write progress");
    byte[] validPresent = new PacketWriter().u64(602L).u32(3).toByteArray();
    need(isSuccess(dispatchReply(db, heroA, P12EventSessionService.OP_EVENT_PRESENT_READY, validPresent)),
        "first valid present ready should succeed");
    need(dao.loadEventProgress(601, "event_present_ready") == 3,
        "present ready consumes daily quota cap of 3");
    need(!isSuccess(dispatchReply(db, heroA, P12EventSessionService.OP_EVENT_PRESENT_READY, validPresent)),
        "second present ready on same business day must be rejected");
    Session heroB = actor(602, 501L, "UtcTester");
    byte[] altPresent = new PacketWriter().u64(601L).u32(1).toByteArray();
    need(!isSuccess(dispatchReply(db, heroB, P12EventSessionService.OP_EVENT_PRESENT_READY, altPresent)),
        "same-account alt must be rejected after account daily present quota is exhausted");
    Session heroC = actor(603, 502L, "RaceTester");
    byte[] strangerPresent = new PacketWriter().u64(602L).u32(1).toByteArray();
    need(!isSuccess(dispatchReply(db, heroC, P12EventSessionService.OP_EVENT_PRESENT_READY, strangerPresent)),
        "stranger present ready to non-friend different account must be rejected");
  }

  private static void verifyConcurrentAttendRoulette(Database db) throws Exception {
    P12AttendanceRouletteService.configureEventWindow(
        new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db)), true, 0L, 0L);
    Session heroC = actor(603, 502L, "RaceTester");
    int threads = 12;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<Boolean>> results = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        results.add(pool.submit(() -> {
          ready.countDown();
          start.await();
          var reply = dispatchReply(db, heroC, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY);
          return isSuccess(reply);
        }));
      }
      ready.await();
      start.countDown();
      int succeeded = 0;
      for (Future<Boolean> future : results) {
        if (future.get()) {
          succeeded++;
        }
      }
      need(succeeded == 1, "concurrent 0x06D8 must succeed exactly once, got " + succeeded);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      need(dao.loadEventProgress(603, "continuous_attend") == 1,
          "concurrent 0x06D8 must increment continuous_attend exactly once");
    } finally {
      pool.shutdownNow();
    }
    verifyStandaloneBeginImmediateConcurrency(db);
  }

  private static void verifyStandaloneBeginImmediateConcurrency(Database db) throws Exception {
    P12WaveStateDao standaloneDao = new P12WaveStateDao(db, null);
    Session heroB = actor(602, 501L, "UtcTester");
    int threads = 8;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<Boolean>> results = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        results.add(pool.submit(() -> {
          ready.countDown();
          start.await();
          var overrides = new java.util.LinkedHashMap<String, Object>();
          overrides.put("Result", 0);
          P12EventSessionService.handleWave5(
              standaloneDao,
              602,
              heroB,
              "EventSystem",
              new Packet(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY),
              overrides);
          return isSuccess(overrides);
        }));
      }
      ready.await();
      start.countDown();
      int succeeded = 0;
      for (Future<Boolean> future : results) {
        if (future.get()) {
          succeeded++;
        }
      }
      need(succeeded == 1, "standalone BEGIN IMMEDIATE 0x06D8 must succeed once, got " + succeeded);
      need(standaloneDao.loadEventProgress(602, "continuous_attend") == 1,
          "standalone BEGIN IMMEDIATE 0x06D8 must increment continuous_attend once");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void verifyMinigameDailyLimitsAndQueries(Database db) {
    Session heroA = actor(601, 501L, "UtcTester");
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    need(!isSuccess(dispatchReply(db, heroA, P12EventSessionService.OP_BINGO_DATA, EMPTY)),
        "unconfigured bingo info query must be rejected");
    need(dao.loadEventProgress(601, "bingo_opens") == 0,
        "rejected bingo info query must not mutate progress");
    long now = System.currentTimeMillis();
    P12BingoEventService.registerEventWindow(
        dao, P12BingoEventService.DEFAULT_EVENT_ID, true, now - 60_000L, now + 600_000L);
    need(isSuccess(dispatchReply(db, heroA, P12EventSessionService.OP_BINGO_DATA, EMPTY)),
        "configured bingo info query should succeed");
    need(dao.loadEventProgress(601, "bingo_opens") == 0, "bingo info query must not mutate progress");
    need(isSuccess(dispatchReply(db, heroA, P12EventSessionService.OP_EVENT_PUZZLE_INFO, EMPTY)),
        "puzzle info query should succeed");
    need(dao.loadEventProgress(601, "puzzle_pieces") == 0, "puzzle info query must not mutate progress");
    // Stateful G02 event services (Bingo/Puzzle/Keypush/KriPet) require valid tickets,
    // board positions, or active sessions and must reject empty calls without free progress mutation.
    assertEmptyEventRejected(db, dao, heroA, P12EventSessionService.OP_EVENT_BINGO_USE, "bingo_opens");
    // GachaBoard (0x8001) uses its own persistent p12_gacha_board state machine (covered by P12GachaBoardRegression)
    // and never mutates the legacy gacha_board_ops counter.
    dispatchReply(db, heroA, P12EventSessionService.OP_EVENT_GACHA_PICK, EMPTY);
    need(dao.loadEventProgress(601, "gacha_board_ops") == 0, "0x8001 must not mutate legacy gacha_board_ops");
    assertEmptyEventRejected(db, dao, heroA, P12EventSessionService.OP_EVENT_PUZZLE_USE, "puzzle_pieces");
    assertEmptyEventRejected(
        db, dao, heroA, P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, "event_minigame_score");
    assertEmptyEventRejected(db, dao, heroA, P12EventSessionService.OP_EVENT_KRIPET_EXP, "kripet_exp");
  }

  private static void assertEmptyEventRejected(
      Database db, P12WaveStateDao dao, Session actor, int opcode, String key) {
    int before = dao.loadEventProgress(actor.characterId(), key);
    need(!isSuccess(dispatchReply(db, actor, opcode, EMPTY)),
        "empty call without stateful ticket/session must fail for 0x" + Integer.toHexString(opcode));
    need(dao.loadEventProgress(actor.characterId(), key) == before,
        "rejected empty call must not mutate progress for 0x" + Integer.toHexString(opcode));
  }

  private static Session actor(int characterId, long accountId, String login) {
    Session session = new Session("phase19-event-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account(login);
    session.playerSerial(characterId + 1000);
    return session;
  }

  private static Map<String, Object> dispatchReply(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    need(handled && sink.size() == 1, "expected one reply for 0x" + Integer.toHexString(opcode));
    if (opcode == P12EventSessionService.OP_EVENT_LUCKY_DRAW) {
      PacketReader reader = new PacketReader(sink.getFirst().body());
      int result = (int) reader.u32();
      return Map.of("Result", result);
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.getFirst().body());
  }

  private static boolean isSuccess(Map<String, Object> reply) {
    Object value = reply.get("Result");
    if (value instanceof Boolean flag) {
      return flag;
    }
    return value instanceof Number num && num.intValue() == 0;
  }

  private static int intField(Map<String, Object> reply, String key) {
    return ((Number) reply.get(key)).intValue();
  }

  private static long scalarLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      need(rs.next(), "missing scalar result: " + sql);
      return rs.getLong(1);
    }
  }

  private static String scalarText(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      need(rs.next(), "missing scalar text: " + sql);
      return rs.getString(1);
    }
  }

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
