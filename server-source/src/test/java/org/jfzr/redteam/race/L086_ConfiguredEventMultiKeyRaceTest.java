/* 【模块职责】实测验证 L086 多键别名绕过漏洞、守卫胶囊归一化语义与接线后单日限额回归效果。
 * 【上游入口与下游输出】独立运行于临时 SQLite 库，覆盖守卫单元测试、P5a/P5b/P5c 基线探针与接线后模拟回归。
 * 【线程模型与不变量】并发压测使用固定 32 线程屏障齐射；所有临时库与 P12WaveRouter 批处理引擎在 finally 中彻底释放。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 L086_ConfiguredEventKeyGuard 或次日接线逻辑后运行本类 main 校验退出码为 0。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12ConfiguredEventService;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L086_ConfiguredEventKeyGuard;
import org.jfzr.session.Session;

/**
 * L086 自动化实测套件：守卫单元测试 + 基线多键绕过复现(P5b/P5c)与 32 线程单键对照(P5a) + 接线后模拟验证。
 */
public final class L086_ConfiguredEventMultiKeyRaceTest {
  private static final AtomicInteger CHECKS = new AtomicInteger();
  private static final int CONCURRENT_THREADS = 32;
  private static final int LUCKY_DRAW_DAILY_LIMIT = 3;
  private static final String BUSINESS_DAY = "2026-04-02";

  private static final String SQL_SCHOOL_DEDUP =
      "INSERT INTO p14_school_attendance(account_id,event_id,server_day) VALUES(?,?,?) "
          + "ON CONFLICT(account_id,event_id,server_day) DO NOTHING";

  private static final String SQL_DAILY_QUOTA =
      "INSERT INTO p12_event_daily_participation("
          + "character_id,event_key,business_day,play_count,updated_at) "
          + "VALUES(?,?,?,?,?) "
          + "ON CONFLICT(character_id,event_key,business_day) DO UPDATE SET "
          + "play_count = play_count + excluded.play_count, "
          + "updated_at = excluded.updated_at "
          + "WHERE play_count + excluded.play_count <= ?";

  private L086_ConfiguredEventMultiKeyRaceTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "查询无返回行: " + sql);
      return rs.getLong(1);
    }
  }

  private static Session makeSession(int charId, long accountId, String account) {
    Session session = new Session("l086-race-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.account(account);
    session.playerSerial(charId + 8000);
    return session;
  }

  private static void seedFullSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, gold INTEGER, dia INTEGER DEFAULT 0, delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
    exec(db, "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL)");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, option_choice TEXT, UNIQUE(character_id, tab, slot_index))");
    exec(db, "INSERT INTO account(id,login,banned) VALUES(2001,'ProbeSchool',0),(2002,'ProbeLucky',0),(2003,'ProbeRace',0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,level,gold,dia,delete_at,updated_at) VALUES"
        + "(201,2001,'SchoolHero',40,10000,0,NULL,'2026-04-02 00:00:00'),"
        + "(202,2002,'LuckyHero',40,10000,0,NULL,'2026-04-02 00:00:00'),"
        + "(203,2003,'RaceHero',40,10000,0,NULL,'2026-04-02 00:00:00')");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
    exec(db, "INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
    exec(db, "INSERT INTO ItemInfo VALUES(5, 'Event_Bind_EnhanceStone', 'CONSUME_TAB', 99, 99, 'MIDDLE', 0.0)");
  }

  private static void ensureDedupTables(Database db) throws Exception {
    exec(db, "CREATE TABLE IF NOT EXISTS p14_school_attendance("
        + "account_id INTEGER NOT NULL, event_id TEXT NOT NULL, server_day TEXT NOT NULL, "
        + "PRIMARY KEY(account_id,event_id,server_day)) WITHOUT ROWID");
    exec(db, "CREATE TABLE IF NOT EXISTS p12_event_daily_participation("
        + "character_id INTEGER NOT NULL, event_key TEXT NOT NULL, business_day TEXT NOT NULL, "
        + "play_count INTEGER NOT NULL DEFAULT 0 CHECK(play_count >= 0), updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY(character_id,event_key,business_day)) WITHOUT ROWID");
  }

  private static long invTotal(Database db, int charId) throws Exception {
    return queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=" + charId);
  }

  private static long goldOf(Database db, int charId) throws Exception {
    return queryLong(db, "SELECT gold FROM game_character WHERE id=" + charId);
  }

  private static Packet dispatchRaw(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "路由应返回 1 个回包: 0x" + Integer.toHexString(opcode));
    return sink.getFirst();
  }

  private static int dispatchResult(Database db, Session session, int opcode, byte[] body) {
    Packet reply = dispatchRaw(db, session, opcode, body);
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
    return ((Number) decoded.get("Result")).intValue();
  }

  private static int dispatchLuckyDrawResult(Database db, Session session, String eventId, int count) {
    byte[] payload = new PacketWriter().bytes(RoleListBuilder.wstr(eventId)).u32(count).toByteArray();
    Packet reply = dispatchRaw(db, session, P12EventSessionService.OP_EVENT_LUCKY_DRAW, payload);
    return (int) new PacketReader(reply.body()).u32();
  }

  private static void deleteTempDb(Path dir, Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dir);
  }

  private static void testGuardKeyNormalization() {
    String v1Key = L086_ConfiguredEventKeyGuard.canonicalSchoolDedupKey(false, "");
    String v2EmptyKey = L086_ConfiguredEventKeyGuard.canonicalSchoolDedupKey(true, "");
    String v2CampusKey = L086_ConfiguredEventKeyGuard.canonicalSchoolDedupKey(true, "Campus");
    String v2DefaultKey =
        L086_ConfiguredEventKeyGuard.canonicalSchoolDedupKey(true, "P12_SCHOOL_ATTENDANCE_DEFAULT");
    check(P12ConfiguredEventService.SCHOOL_DEFAULT_KEY.equals(v1Key), "V1 归一化为 school:default");
    check(v1Key.equals(v2EmptyKey), "V2 空键与 V1 归一键一致");
    check(v1Key.equals(v2CampusKey), "V2 Campus 归一化为 school:default");
    check(v1Key.equals(v2DefaultKey), "V2 P12_SCHOOL_ATTENDANCE_DEFAULT 归一化为 school:default");
    check(
        "school:Spring2026".equals(L086_ConfiguredEventKeyGuard.canonicalSchoolDedupKey(true, "Spring2026")),
        "自定义校园活动键保持独立");

    String recordKey = L086_ConfiguredEventKeyGuard.canonicalLuckyDrawQuotaKey("record");
    String defaultDrawKey =
        L086_ConfiguredEventKeyGuard.canonicalLuckyDrawQuotaKey("P12_LUCKY_DRAW_DEFAULT");
    check("lucky_draw:default".equals(recordKey), "record 归一化为 lucky_draw:default");
    check(recordKey.equals(defaultDrawKey), "P12_LUCKY_DRAW_DEFAULT 归一化为 lucky_draw:default");
    check(
        "lucky_draw:SpringDraw".equals(L086_ConfiguredEventKeyGuard.canonicalLuckyDrawQuotaKey("SpringDraw")),
        "自定义抽奖活动键保持独立");
  }

  private static void testGuardResolveAllowedInTx() throws Exception {
    Path dir = Files.createTempDirectory("l086-guard-unit-");
    Path dbPath = dir.resolve("guard_unit.db");
    long now = 1_775_100_000_000L;
    try (Database db = new Database(dbPath.toString())) {
      try {
        try (Connection conn = db.open()) {
          check(
              L086_ConfiguredEventKeyGuard.resolveAllowedInTx(
                  conn, "school:Campus", "school:default", true, now),
              "无配置表时按 compatAllowed=true 放行");
          check(
              !L086_ConfiguredEventKeyGuard.resolveAllowedInTx(
                  conn, "school:Spring2026", "school:Spring2026", false, now),
              "无配置表时按 compatAllowed=false 拒绝");
          check(!TradeModels.tableExists(conn, "p12_event_config"), "resolveAllowedInTx 严格只读不建表");
        }
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        P12EventConfigStore.configureWindow(dao, "school:Campus", false, now - 60_000L, now + 60_000L);
        P12EventConfigStore.configureWindow(dao, "school:default", false, now - 60_000L, now + 60_000L);
        P12EventConfigStore.configureWindow(dao, "lucky_draw:default", true, now - 120_000L, now - 60_000L);
        P12EventConfigStore.configureWindow(dao, "school:Spring2026", true, now - 60_000L, now + 60_000L);
        try (Connection conn = db.open()) {
          check(
              !L086_ConfiguredEventKeyGuard.resolveAllowedInTx(
                  conn, "school:Campus", "school:default", true, now),
              "原始键显式禁用覆盖 compatAllowed=true");
          check(
              !L086_ConfiguredEventKeyGuard.resolveAllowedInTx(
                  conn, "school:P12_SCHOOL_ATTENDANCE_DEFAULT", "school:default", true, now),
              "规范键显式禁用覆盖未配置别名的 compatAllowed=true");
          check(
              !L086_ConfiguredEventKeyGuard.resolveAllowedInTx(
                  conn, "lucky_draw:record", "lucky_draw:default", true, now),
              "规范键时间窗过期覆盖 compatAllowed=true");
          check(
              L086_ConfiguredEventKeyGuard.resolveAllowedInTx(
                  conn, "school:Spring2026", "school:Spring2026", false, now),
              "自定义活动显式启用覆盖 compatAllowed=false");
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTempDb(dir, dbPath);
    }
  }

  private static void runBaselineP5bSchoolProbe(Database db) throws Exception {
    Session hero = makeSession(201, 2001L, "ProbeSchool");
    long goldBefore = goldOf(db, 201);
    long invBefore = invTotal(db, 201);
    int r1 = dispatchResult(db, hero, P12EventSessionService.OP_SCHOOL_ATTENDANCE_V1, new byte[0]);
    int r2 = dispatchResult(
        db, hero, P12EventSessionService.OP_SCHOOL_ATTENDANCE_V2, RoleListBuilder.wstr("Campus"));
    int r3 = dispatchResult(
        db,
        hero,
        P12EventSessionService.OP_SCHOOL_ATTENDANCE_V2,
        RoleListBuilder.wstr("P12_SCHOOL_ATTENDANCE_DEFAULT"));
    int grants = countTrue(r1 == 0, r2 == 0, r3 == 0);
    long goldDelta = goldOf(db, 201) - goldBefore;
    long invDelta = invTotal(db, 201) - invBefore;
    check(grants == 3 && goldDelta == 1500L && invDelta == 3L,
        "P5b 基线应复现单日 3 次签到绕过: grants=" + grants + ", gold=" + goldDelta + ", inv=" + invDelta);
    System.out.println(
        "[BASELINE P5b] bypassed=true same_day_grants=" + grants
            + " gold_delta=" + goldDelta + " inv_delta=" + invDelta);
  }

  private static void runBaselineP5cLuckyDrawProbe(Database db) throws Exception {
    Session hero = makeSession(202, 2002L, "ProbeLucky");
    long invBefore = invTotal(db, 202);
    int draws = 0;
    for (int i = 0; i < 3; i++) {
      if (dispatchLuckyDrawResult(db, hero, "record", 1) == 0) {
        draws++;
      }
      if (dispatchLuckyDrawResult(db, hero, "P12_LUCKY_DRAW_DEFAULT", 1) == 0) {
        draws++;
      }
    }
    long invDelta = invTotal(db, 202) - invBefore;
    check(draws == 6 && invDelta == 6L,
        "P5c 基线应复现单日 6 次抽奖绕过: draws=" + draws + ", inv=" + invDelta);
    System.out.println(
        "[BASELINE P5c] bypassed=true same_day_draws=" + draws + " inv_delta=" + invDelta);
  }

  private static void runBaselineP5aSingleKeyRace(Database db) throws Exception {
    Session hero = makeSession(203, 2003L, "ProbeRace");
    long invBefore = invTotal(db, 203);
    int[] counts = runConcurrentLuckyDraw(CONCURRENT_THREADS, idx ->
        dispatchLuckyDrawResult(db, hero, "record", 1) == 0);
    long invDelta = invTotal(db, 203) - invBefore;
    check(counts[0] == 3 && counts[1] == 29 && invDelta == 3L,
        "P5a 单键 32 线程阴性对照失败: granted=" + counts[0] + ", rejected=" + counts[1] + ", inv=" + invDelta);
    System.out.println(
        "[BASELINE P5a] negative_control=PASS threads=" + CONCURRENT_THREADS
            + " granted=" + counts[0] + " rejected=" + counts[1] + " inv_delta=" + invDelta);
  }

  private interface BoolAction {
    boolean run(int index) throws Exception;
  }

  private static int[] runConcurrentLuckyDraw(int threads, BoolAction action) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<Boolean>> futures = new ArrayList<>(threads);
    try {
      for (int i = 0; i < threads; i++) {
        final int idx = i;
        futures.add(pool.submit(() -> {
          ready.countDown();
          go.await();
          return action.run(idx);
        }));
      }
      ready.await();
      go.countDown();
      int granted = 0;
      int rejected = 0;
      for (Future<Boolean> f : futures) {
        if (Boolean.TRUE.equals(f.get())) {
          granted++;
        } else {
          rejected++;
        }
      }
      return new int[] {granted, rejected};
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testBaselineProbes() throws Exception {
    Path dir = Files.createTempDirectory("l086-baseline-probe-");
    Path dbPath = dir.resolve("baseline.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedFullSchema(db);
        runBaselineP5bSchoolProbe(db);
        runBaselineP5cLuckyDrawProbe(db);
        runBaselineP5aSingleKeyRace(db);
        P12WaveRouter.flushBatchEngine(db);
        check(P12WaveRouter.batchEngineFor(db).errors() == 0L, "基线探针 batchEngine errors()==0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTempDb(dir, dbPath);
    }
  }

  private static boolean tryGuardedSchoolAttendance(
      P12WaveStateDao dao, long accountId, boolean isV2, String rawEventId, long nowMillis) {
    String rawConfigKey = isV2
        ? P12ConfiguredEventService.SCHOOL_KEY_PREFIX + rawEventId
        : P12ConfiguredEventService.SCHOOL_DEFAULT_KEY;
    String dedupKey = L086_ConfiguredEventKeyGuard.canonicalSchoolDedupKey(isV2, rawEventId);
    boolean compatAllowed =
        !isV2 || L086_ConfiguredEventKeyGuard.COMPAT_SCHOOL_ALIASES.contains(rawEventId);
    return dao.runAtomic(true, conn -> {
      if (!L086_ConfiguredEventKeyGuard.resolveAllowedInTx(
          conn, rawConfigKey, dedupKey, compatAllowed, nowMillis)) {
        return false;
      }
      try (PreparedStatement stmt = conn.prepareStatement(SQL_SCHOOL_DEDUP)) {
        stmt.setLong(1, accountId);
        stmt.setString(2, dedupKey);
        stmt.setString(3, BUSINESS_DAY);
        return stmt.executeUpdate() == 1;
      }
    });
  }

  private static boolean tryGuardedLuckyDraw(
      P12WaveStateDao dao, int characterId, String rawEventId, long nowMillis) {
    String rawConfigKey = P12ConfiguredEventService.LUCKY_DRAW_KEY_PREFIX + rawEventId;
    String quotaKey = L086_ConfiguredEventKeyGuard.canonicalLuckyDrawQuotaKey(rawEventId);
    boolean compatAllowed =
        L086_ConfiguredEventKeyGuard.COMPAT_LUCKY_DRAW_ALIASES.contains(rawEventId);
    return dao.runAtomic(true, conn -> {
      if (!L086_ConfiguredEventKeyGuard.resolveAllowedInTx(
          conn, rawConfigKey, quotaKey, compatAllowed, nowMillis)) {
        return false;
      }
      return consumeQuotaInTx(conn, characterId, quotaKey, nowMillis);
    });
  }

  private static boolean consumeQuotaInTx(
      Connection conn, int characterId, String quotaKey, long nowMillis) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(SQL_DAILY_QUOTA)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, quotaKey);
      stmt.setString(3, BUSINESS_DAY);
      stmt.setInt(4, 1);
      stmt.setLong(5, nowMillis);
      stmt.setInt(6, LUCKY_DRAW_DAILY_LIMIT);
      return stmt.executeUpdate() == 1;
    }
  }

  private static int countTrue(boolean... flags) {
    int count = 0;
    for (boolean flag : flags) {
      if (flag) {
        count++;
      }
    }
    return count;
  }

  private static void verifyGuardedCases(P12WaveStateDao dao, long now) throws Exception {
    boolean s1 = tryGuardedSchoolAttendance(dao, 3001L, false, "", now);
    boolean s2 = tryGuardedSchoolAttendance(dao, 3001L, true, "Campus", now);
    boolean s3 = tryGuardedSchoolAttendance(dao, 3001L, true, "P12_SCHOOL_ATTENDANCE_DEFAULT", now);
    int schoolGrants = countTrue(s1, s2, s3);
    check(s1 && !s2 && !s3 && schoolGrants == 1,
        "接线后校园签到跨三别名应严格限制为 1 次: grants=" + schoolGrants);

    int seqDraws = 0;
    for (int i = 0; i < 3; i++) {
      if (tryGuardedLuckyDraw(dao, 301, "record", now)) {
        seqDraws++;
      }
      if (tryGuardedLuckyDraw(dao, 301, "P12_LUCKY_DRAW_DEFAULT", now)) {
        seqDraws++;
      }
    }
    check(seqDraws == 3, "接线后幸运抽奖跨双别名顺序请求应严格限制为 3 次: draws=" + seqDraws);

    int[] raceCounts = runConcurrentLuckyDraw(CONCURRENT_THREADS, idx -> {
      String alias = (idx % 2 == 0) ? "record" : "P12_LUCKY_DRAW_DEFAULT";
      return tryGuardedLuckyDraw(dao, 302, alias, now);
    });
    check(raceCounts[0] == 3 && raceCounts[1] == 29,
        "接线后 32 线程跨双别名并发应严格限制为 3 次: granted=" + raceCounts[0] + ", rejected=" + raceCounts[1]);

    P12EventConfigStore.configureWindow(dao, "school:Spring2026", true, now - 60_000L, now + 60_000L);
    P12EventConfigStore.configureWindow(dao, "lucky_draw:SpringDraw", true, now - 60_000L, now + 60_000L);
    check(tryGuardedSchoolAttendance(dao, 3001L, true, "Spring2026", now), "自定义校园活动与默认键隔离");
    check(tryGuardedLuckyDraw(dao, 301, "SpringDraw", now), "自定义幸运抽奖活动与默认键隔离");

    System.out.println(
        "[GUARDED SIM] school_same_day_grants=" + schoolGrants
            + " lucky_same_day_draws=" + seqDraws
            + " lucky_32t_dual_alias_granted=" + raceCounts[0]
            + " lucky_32t_dual_alias_rejected=" + raceCounts[1]);
  }

  private static void testGuardedPostWiringSimulation() throws Exception {
    Path dir = Files.createTempDirectory("l086-guarded-sim-");
    Path dbPath = dir.resolve("guarded.db");
    long now = 1_775_100_000_000L;
    try (Database db = new Database(dbPath.toString())) {
      try {
        ensureDedupTables(db);
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        verifyGuardedCases(dao, now);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTempDb(dir, dbPath);
    }
  }

  public static void main(String[] args) throws Exception {
    testGuardKeyNormalization();
    testGuardResolveAllowedInTx();
    testBaselineProbes();
    testGuardedPostWiringSimulation();
    System.out.println(
        "{\"l086ConfiguredEventMultiKeyRaceAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }
}
