/* 【模块职责】验证 L010 统一 P12 门面、共享防双花账本、Stock 强制 fail-closed 与单调在线表回归门禁。
 * 【上游入口与下游输出】main 在隔离临时 SQLite 库驱动 L010ExpansionRouter 与 L010ExpansionRouter_PR1002，输出断言计数。
 * 【线程模型与不变量】每组测试使用独立临时库与单调递增时钟；严禁回退 P12EventConfigStore 高水位时间戳。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 java -ea org.jfzr.expansion.L010P12UnifiedFacadeTest 验证全部 4 类回归场景。
 */

package org.jfzr.expansion;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l010.L010EventWireCodec;
import org.jfzr.expansion.l010.L010ExpansionRouter;
import org.jfzr.expansion.l010.L010ExpansionRouter_PR1002;
import org.jfzr.expansion.l010.L010OnTimeSessionGuard;
import org.jfzr.expansion.l010.L010PeriodEventRewardService;
import org.jfzr.expansion.l010.L010PeriodEventRewardService.ClaimScope;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12OnTimeAndPeriodEventService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.world.zenithboss.WorldBossQueries;

/** Deterministic regression suite for unified L010 P12 facade, shared ledger, and Stock fail-closed. */
public final class L010P12UnifiedFacadeTest {
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static final long NANOS_PER_SEC = 1_000_000_000L;
  private static int assertions;

  private L010P12UnifiedFacadeTest() {}

  private static final class MutableClock extends Clock {
    private Instant current;

    private MutableClock(Instant initial) {
      this.current = initial;
    }

    private void advanceSeconds(long seconds) {
      this.current = this.current.plusSeconds(seconds);
    }

    @Override
    public ZoneId getZone() {
      return CST;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return current;
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l010-unified-p12-");
    try {
      verifyUnifiedFacadeSupportsAllTenOpcodes();
      Instant t1 = ZonedDateTime.of(2026, 7, 1, 10, 0, 0, 0, CST).toInstant();
      verifyCrossOpcodeAlternatingDedup(tempDir, t1);
      Instant t2 = ZonedDateTime.of(2026, 7, 1, 11, 0, 0, 0, CST).toInstant();
      verifyStockFailClosedOnRewardAndRemovePaths(tempDir, t2);
      Instant t3 = ZonedDateTime.of(2026, 7, 1, 14, 0, 0, 0, CST).toInstant();
      verifyLegacyOnTimeTableBypassRejected(tempDir, t3);
      Instant t4 = ZonedDateTime.of(2026, 7, 2, 5, 55, 0, 0, CST).toInstant();
      verifyCrossDayZeroSecondRejectedAcrossOpcodes(tempDir, t4);
      System.out.println("L010P12UnifiedFacadeTest PASS (" + assertions + " assertions)");
    } finally {
      deleteDirectory(tempDir);
    }
  }

  private static void verifyUnifiedFacadeSupportsAllTenOpcodes() {
    int[] tenOpcodes = {
      0x40B8, 0x566E, 0x486D, 0x78AA, 0x0ABE, 0x3243, 0xD55C, 0x0AC7, 0x58BC, 0x920A
    };
    for (int opcode : tenOpcodes) {
      check(L010ExpansionRouter.supportsP12(opcode),
          "unified facade supports 0x" + Integer.toHexString(opcode));
    }
    check(!L010ExpansionRouter.supportsP12(0x4719), "P4 0x4719 isolated from P12 facade");
  }

  /** Scenario 1: Alternating 0x566E, 0x40B8, and 0x0AC7 claims succeed strictly once with 0 double-spend. */
  private static void verifyCrossOpcodeAlternatingDedup(Path tempDir, Instant now) throws Exception {
    Path dbPath = tempDir.resolve("cross-opcode-dedup.db");
    MutableClock clock = new MutableClock(now);
    AtomicLong mono = new AtomicLong(100_000_000_000L);
    L010OnTimeSessionGuard guard = new L010OnTimeSessionGuard(clock, mono::get);
    L010ExpansionRouter_PR1002 router = new L010ExpansionRouter_PR1002(guard);
    long nowMs = now.toEpochMilli();
    try (Database db = new Database(dbPath.toString())) {
      seedStockSchema(db, true, true);
      insertCharacter(db, 101, 9001L, "CharA", 1000L);
      insertCharacter(db, 102, 9001L, "CharB", 1000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      P12EventConfigStore.configureWindow(dao, "EVT_ALT_CHAR", true, nowMs - 60_000L, nowMs + 86_400_000L);
      P12OnTimeAndPeriodEventService.configureReward(dao, "EVT_ALT_CHAR", 0, "Event_Box", 2, 500L, 0);
      P12EventConfigStore.configureWindow(dao, "EVT_ALT_ACC", true, nowMs - 60_000L, nowMs + 86_400_000L);
      P12OnTimeAndPeriodEventService.configureReward(dao, "EVT_ALT_ACC", 0, "Event_Box", 1, 300L, 0);
      L010PeriodEventRewardService.configureEventScope(dao, "EVT_ALT_ACC", ClaimScope.ACCOUNT);

      // Character-scoped: 0x566E succeeds -> 0x40B8 rejected -> 0x0AC7 rejected.
      Map<String, Object> r1 = call(router, dao, 101, 9001L, "s1", 0x566E,
          L010EventWireCodec.encodeSingleRequest("EVT_ALT_CHAR", 0));
      check(intVal(r1, "Result") == 0, "0x566E first claim succeeds");
      Map<String, Object> r2 = call(router, dao, 101, 9001L, "s1", 0x40B8,
          L010EventWireCodec.encodeEventIdsRequest(List.of("EVT_ALT_CHAR"), 0));
      assertRejectedWithPush(r2, List.of("EVT_ALT_CHAR"), "0x40B8 duplicate rejected");
      Map<String, Object> r3 = call(router, dao, 101, 9001L, "s1", 0x0AC7,
          L010EventWireCodec.encodeSingleRequest("EVT_ALT_CHAR", 0));
      assertRejectedWithPush(r3, List.of("EVT_ALT_CHAR"), "0x0AC7 duplicate rejected");

      check(queryGold(db, 101) == 1500L, "CharA gold credited strictly once (+500)");
      check(queryItemCount(db, 101, "Event_Box") == 2L, "CharA items credited strictly once (+2)");

      // Account-scoped: CharA claims via 0x0AC7 -> CharB alternating 0x40B8 & 0x566E rejected.
      Map<String, Object> a1 = call(router, dao, 101, 9001L, "s1", 0x0AC7,
          L010EventWireCodec.encodeSingleRequest("EVT_ALT_ACC", 0));
      check(intVal(a1, "Result") == 0, "account-wide 0x0AC7 succeeds for CharA");
      Map<String, Object> a2 = call(router, dao, 102, 9001L, "s2", 0x40B8,
          L010EventWireCodec.encodeEventIdsRequest(List.of("EVT_ALT_ACC"), 0));
      assertRejectedWithPush(a2, List.of("EVT_ALT_ACC"), "account-wide 0x40B8 blocked for CharB");
      Map<String, Object> a3 = call(router, dao, 102, 9001L, "s2", 0x566E,
          L010EventWireCodec.encodeSingleRequest("EVT_ALT_ACC", 0));
      assertRejectedWithPush(a3, List.of("EVT_ALT_ACC"), "account-wide 0x566E blocked for CharB");
      check(queryGold(db, 102) == 1000L, "CharB gold unchanged");
      check(queryUnifiedClaimCount(db) == 2, "exactly 2 rows in unified l010_period_event_claim");

      // Legacy compat: pre-existing row in p12_event_period_claim blocks double-claim via 0x40B8/0x0AC7.
      P12EventConfigStore.configureWindow(dao, "EVT_LEGACY_CLAIMED", true, nowMs - 60_000L, nowMs + 86_400_000L);
      P12OnTimeAndPeriodEventService.configureReward(dao, "EVT_LEGACY_CLAIMED", 0, "Event_Box", 1, 200L, 0);
      insertLegacyClaimRow(db, 101, "EVT_LEGACY_CLAIMED", 0,
          L010OnTimeSessionGuard.businessDayForMillis(nowMs), nowMs);
      assertRejectedWithPush(
          call(router, dao, 101, 9001L, "s1", 0x40B8,
              L010EventWireCodec.encodeEventIdsRequest(List.of("EVT_LEGACY_CLAIMED"), 0)),
          List.of("EVT_LEGACY_CLAIMED"), "0x40B8 blocks legacy p12_event_period_claim double-claim");
      assertRejectedWithPush(
          call(router, dao, 101, 9001L, "s1", 0x0AC7,
              L010EventWireCodec.encodeSingleRequest("EVT_LEGACY_CLAIMED", 0)),
          List.of("EVT_LEGACY_CLAIMED"), "0x0AC7 blocks legacy p12_event_period_claim double-claim");
      check(queryGold(db, 101) == 1800L, "CharA gold unchanged after legacy-blocked claims");
    }
  }

  private static void insertLegacyClaimRow(
      Database db, int characterId, String eventKey, int tier, String day, long nowMs)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO p12_event_period_claim "
                + "(character_id, event_key, reward_tier, business_day_cst, item_id, item_count, "
                + "gold_amount, claimed_at) VALUES (?, ?, ?, ?, 'Event_Box', 1, 200, ?)")) {
      ps.setInt(1, characterId);
      ps.setString(2, eventKey);
      ps.setInt(3, tier);
      ps.setString(4, day);
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }

  /** Scenario 2: Stock disabled / missing character table / missing inventory tables fail closed. */
  private static void verifyStockFailClosedOnRewardAndRemovePaths(Path tempDir, Instant now)
      throws Exception {
    verifyStockBridgeDisabledFailClosed(tempDir.resolve("stock-off.db"), now);
    verifyMissingCharacterTableFailClosed(tempDir.resolve("no-char-table.db"), now);
    verifyMissingInventoryTablesFailClosed(tempDir.resolve("no-inv-table.db"), now);
  }

  private static void verifyStockBridgeDisabledFailClosed(Path dbPath, Instant now) throws Exception {
    String previous = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    MutableClock clock = new MutableClock(now);
    AtomicLong mono = new AtomicLong(200_000_000_000L);
    L010OnTimeSessionGuard guard = new L010OnTimeSessionGuard(clock, mono::get);
    L010ExpansionRouter_PR1002 router = new L010ExpansionRouter_PR1002(guard);
    long nowMs = now.toEpochMilli();
    try (Database db = new Database(dbPath.toString())) {
      seedStockSchema(db, true, true);
      insertCharacter(db, 201, 9101L, "BridgeOff", 1000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      configureActiveReward(dao, "EVT_FAIL_OFF", nowMs, 0);
      call(router, dao, 201, 9101L, "s-off", 0x3243, RoleListBuilder.wstr("EVT_FAIL_OFF"));

      System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
      assertRejectedWithPush(
          call(router, dao, 201, 9101L, "s-off", 0x0AC7,
              L010EventWireCodec.encodeSingleRequest("EVT_FAIL_OFF", 0)),
          List.of("EVT_FAIL_OFF"), "0x0AC7 fails closed when Stock bridge disabled");
      assertRejectedWithPush(
          call(router, dao, 201, 9101L, "s-off", 0xD55C,
              L010EventWireCodec.encodeSingleRequest("EVT_FAIL_OFF", 0)),
          List.of("EVT_FAIL_OFF"), "0xD55C fails closed when Stock bridge disabled");
      Map<String, Object> rm = call(router, dao, 201, 9101L, "s-off", 0x0ABE,
          RoleListBuilder.wstr("EVT_FAIL_OFF"));
      check(intVal(rm, "Result") == 0, "0x0ABE removes active row cleanly without writing claim");
      check(queryUnifiedClaimCount(db) == 0, "0 dangling claim rows when Stock bridge disabled");
      check(queryGold(db, 201) == 1000L, "gold unchanged when Stock bridge disabled");
    } finally {
      restoreProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, previous);
    }
  }

  private static void verifyMissingCharacterTableFailClosed(Path dbPath, Instant now)
      throws Exception {
    MutableClock clock = new MutableClock(now);
    AtomicLong mono = new AtomicLong(300_000_000_000L);
    L010OnTimeSessionGuard guard = new L010OnTimeSessionGuard(clock, mono::get);
    L010ExpansionRouter_PR1002 router = new L010ExpansionRouter_PR1002(guard);
    long nowMs = now.toEpochMilli();
    try (Database db = new Database(dbPath.toString())) {
      seedStockSchema(db, false, true);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      configureActiveReward(dao, "EVT_NO_CHAR", nowMs, 0);
      call(router, dao, 202, 9102L, "s-nc", 0x3243, RoleListBuilder.wstr("EVT_NO_CHAR"));

      assertRejectedWithPush(
          call(router, dao, 202, 9102L, "s-nc", 0x0AC7,
              L010EventWireCodec.encodeSingleRequest("EVT_NO_CHAR", 0)),
          List.of("EVT_NO_CHAR"), "0x0AC7 fails closed when game_character table missing");
      assertRejectedWithPush(
          call(router, dao, 202, 9102L, "s-nc", 0xD55C,
              L010EventWireCodec.encodeSingleRequest("EVT_NO_CHAR", 0)),
          List.of("EVT_NO_CHAR"), "0xD55C fails closed when game_character table missing");
      call(router, dao, 202, 9102L, "s-nc", 0x0ABE, RoleListBuilder.wstr("EVT_NO_CHAR"));
      check(queryUnifiedClaimCount(db) == 0, "0 dangling claim rows when game_character missing");
    }
  }

  private static void verifyMissingInventoryTablesFailClosed(Path dbPath, Instant now)
      throws Exception {
    MutableClock clock = new MutableClock(now);
    AtomicLong mono = new AtomicLong(400_000_000_000L);
    L010OnTimeSessionGuard guard = new L010OnTimeSessionGuard(clock, mono::get);
    L010ExpansionRouter_PR1002 router = new L010ExpansionRouter_PR1002(guard);
    long nowMs = now.toEpochMilli();
    try (Database db = new Database(dbPath.toString())) {
      seedStockSchema(db, true, false);
      insertCharacter(db, 203, 9103L, "NoInv", 1000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      configureActiveReward(dao, "EVT_NO_INV", nowMs, 0);
      call(router, dao, 203, 9103L, "s-ni", 0x3243, RoleListBuilder.wstr("EVT_NO_INV"));

      assertRejectedWithPush(
          call(router, dao, 203, 9103L, "s-ni", 0x0AC7,
              L010EventWireCodec.encodeSingleRequest("EVT_NO_INV", 0)),
          List.of("EVT_NO_INV"), "0x0AC7 fails closed when inventory tables missing");
      assertRejectedWithPush(
          call(router, dao, 203, 9103L, "s-ni", 0xD55C,
              L010EventWireCodec.encodeSingleRequest("EVT_NO_INV", 0)),
          List.of("EVT_NO_INV"), "0xD55C fails closed when inventory tables missing");
      call(router, dao, 203, 9103L, "s-ni", 0x0ABE, RoleListBuilder.wstr("EVT_NO_INV"));
      check(queryUnifiedClaimCount(db) == 0, "0 dangling claim rows when inventory tables missing");
      check(queryGold(db, 203) == 1000L, "gold rolled back when inventory tables missing");
    }
  }

  /** Scenario 3: Legacy p12_event_ontime_state offline data MUST NOT satisfy 0x40B8 / 0x0AC7. */
  private static void verifyLegacyOnTimeTableBypassRejected(Path tempDir, Instant now)
      throws Exception {
    Path dbPath = tempDir.resolve("legacy-ontime-bypass.db");
    MutableClock clock = new MutableClock(now);
    AtomicLong mono = new AtomicLong(500_000_000_000L);
    L010OnTimeSessionGuard guard = new L010OnTimeSessionGuard(clock, mono::get);
    L010ExpansionRouter_PR1002 router = new L010ExpansionRouter_PR1002(guard);
    long nowMs = now.toEpochMilli();
    try (Database db = new Database(dbPath.toString())) {
      seedStockSchema(db, true, true);
      insertCharacter(db, 301, 9201L, "OfflineSpoof", 1000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      configureActiveReward(dao, "EVT_ONLINE_180M", nowMs, 10_800);

      // Inject fake 3h+ online duration ONLY into legacy wall-clock table p12_event_ontime_state.
      P12OnTimeAndPeriodEventService.ensureSchema(dao);
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "INSERT INTO p12_event_ontime_state "
                  + "(character_id, event_key, event_kind, status, started_at_ms, accumulated_seconds, updated_at) "
                  + "VALUES (?, ?, 'ONTIME', 'ACTIVE', ?, 10800, ?)")) {
        ps.setInt(1, 301);
        ps.setString(2, "EVT_ONLINE_180M");
        ps.setLong(3, nowMs - 10_800_000L);
        ps.setLong(4, nowMs);
        ps.executeUpdate();
      }

      // l010_ontime_daily_state has 0s -> 0x40B8, 0x566E, and 0x0AC7 MUST reject with 0x2DA1.
      assertRejectedWithPush(
          call(router, dao, 301, 9201L, "s-spoof", 0x40B8,
              L010EventWireCodec.encodeEventIdsRequest(List.of("EVT_ONLINE_180M"), 0)),
          List.of("EVT_ONLINE_180M"), "0x40B8 ignores legacy p12_event_ontime_state and pushes 0x2DA1");
      assertRejectedWithPush(
          call(router, dao, 301, 9201L, "s-spoof", 0x566E,
              L010EventWireCodec.encodeSingleRequest("EVT_ONLINE_180M", 0)),
          List.of("EVT_ONLINE_180M"), "0x566E ignores legacy p12_event_ontime_state and pushes 0x2DA1");
      assertRejectedWithPush(
          call(router, dao, 301, 9201L, "s-spoof", 0x0AC7,
              L010EventWireCodec.encodeSingleRequest("EVT_ONLINE_180M", 0)),
          List.of("EVT_ONLINE_180M"), "0x0AC7 ignores legacy p12_event_ontime_state and pushes 0x2DA1");
      check(queryGold(db, 301) == 1000L, "legacy bypass granted 0 gold");
      check(queryUnifiedClaimCount(db) == 0, "legacy bypass left 0 claim rows");
    }
  }

  /** Scenario 4: Crossing 06:00 CST resets online duration to 0; Day-2 0s claim rejected with 0x2DA1. */
  private static void verifyCrossDayZeroSecondRejectedAcrossOpcodes(Path tempDir, Instant beforeCut)
      throws Exception {
    Path dbPath = tempDir.resolve("crossday-0600.db");
    MutableClock clock = new MutableClock(beforeCut);
    AtomicLong mono = new AtomicLong(600_000_000_000L);
    L010OnTimeSessionGuard guard = new L010OnTimeSessionGuard(clock, mono::get);
    L010ExpansionRouter_PR1002 router = new L010ExpansionRouter_PR1002(guard);
    long nowMs = beforeCut.toEpochMilli();
    try (Database db = new Database(dbPath.toString())) {
      seedStockSchema(db, true, true);
      insertCharacter(db, 401, 9301L, "CrossDayHero", 1000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      configureActiveReward(dao, "EVT_DAILY_120S", nowMs, 120);

      // Day 1 (05:55 -> 05:57 CST): activate and stay online 120s -> 0x40B8 succeeds.
      check(intVal(call(router, dao, 401, 9301L, "s-d1", 0x486D,
          RoleListBuilder.wstr("EVT_DAILY_120S")), "Result") == 0, "Day 1 activate succeeded");
      clock.advanceSeconds(120L);
      mono.addAndGet(120L * NANOS_PER_SEC);
      Map<String, Object> d1Ok = call(router, dao, 401, 9301L, "s-d1", 0x40B8,
          L010EventWireCodec.encodeEventIdsRequest(List.of("EVT_DAILY_120S"), 0));
      check(intVal(d1Ok, "Result") == 0, "Day 1 0x40B8 claim succeeded after 120s");
      check(queryGold(db, 401) == 1500L, "Day 1 gold credited (+500)");

      // Advance 181s -> 06:00:01 CST (Day 2, 0s online).
      clock.advanceSeconds(181L);
      mono.addAndGet(181L * NANOS_PER_SEC);
      assertRejectedWithPush(
          call(router, dao, 401, 9301L, "s-d1", 0x40B8,
              L010EventWireCodec.encodeEventIdsRequest(List.of("EVT_DAILY_120S"), 0)),
          List.of("EVT_DAILY_120S"), "Day 2 0s 0x40B8 claim rejected with 0x2DA1");
      assertRejectedWithPush(
          call(router, dao, 401, 9301L, "s-d1", 0x0AC7,
              L010EventWireCodec.encodeSingleRequest("EVT_DAILY_120S", 0)),
          List.of("EVT_DAILY_120S"), "Day 2 0s 0x0AC7 claim rejected with 0x2DA1");
      check(queryGold(db, 401) == 1500L, "Day 2 rejected claims did not modify gold");
    }
  }

  private static void configureActiveReward(
      P12WaveStateDao dao, String eventKey, long nowMs, int minOnlineSec) {
    P12EventConfigStore.configureWindow(dao, eventKey, true, nowMs - 60_000L, nowMs + 86_400_000L);
    P12OnTimeAndPeriodEventService.configureReward(
        dao, eventKey, 0, "Event_Box", 1, 500L, minOnlineSec);
  }

  private static Map<String, Object> call(
      L010ExpansionRouter_PR1002 router, P12WaveStateDao dao, int characterId,
      long accountId, String sessionToken, int opcode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean handled = router.handleP12(
        dao, characterId, accountId, sessionToken, opcode, new Packet(opcode, body), overrides);
    check(handled, "handled opcode 0x" + Integer.toHexString(opcode));
    return overrides;
  }

  private static void assertRejectedWithPush(
      Map<String, Object> overrides, List<String> expectedFailedIds, String label) {
    check(intVal(overrides, "Result") == 1, label + " -> Result=1");
    Object raw = overrides.get(WorldBossQueries.PUSH_PACKETS_KEY);
    check(raw instanceof List<?> list && list.size() == 1 && list.get(0) instanceof Packet,
        label + " -> single 0x2DA1 packet pushed");
    Packet push = (Packet) ((List<?>) raw).get(0);
    check(push.opcode() == 0x2DA1, label + " -> opcode 0x2DA1");
    check(expectedFailedIds.equals(L010EventWireCodec.decodeSendEventsRewardFailed(push)),
        label + " -> EventIds match");
  }

  private static void seedStockSchema(Database db, boolean withCharacter, boolean withInventory)
      throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      if (withCharacter) {
        st.execute(
            "CREATE TABLE game_character("
                + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, "
                + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      }
      if (withInventory) {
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
        st.execute("INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 24, 0)");
        st.execute(
            "CREATE TABLE inventory_tab_map("
                + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
        st.execute("INSERT INTO inventory_tab_map VALUES ('MATERIAL', 2, 'ROLE')");
        st.execute(
            "CREATE TABLE ItemInfo("
                + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
                + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
                + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
        st.execute("INSERT INTO ItemInfo VALUES (101, 'Event_Box', 'MATERIAL', 99, 99, 'RARE', 100.0)");
      }
    }
  }

  private static void insertCharacter(Database db, int id, long accountId, String name, long gold)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_character(id, account_id, name, level, gold, dia) VALUES (?, ?, ?, 60, ?, 0)")) {
      ps.setInt(1, id);
      ps.setLong(2, accountId);
      ps.setString(3, name);
      ps.setLong(4, gold);
      ps.executeUpdate();
    }
  }

  private static long queryGold(Database db, int characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static long queryItemCount(Database db, int characterId, String itemId)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int queryUnifiedClaimCount(Database db) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM l010_period_event_claim");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static int intVal(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteDirectory(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L010P12UnifiedFacadeTest failed: " + label);
    }
  }
}
