/* 【模块职责】以真实 SQLite WAL 与 32 线程并发压测验证 L086_SocialActivityEventGuard 的空包零停留拦截、到期 TOCTOU、跨 06:00 CST 回拨防重领与并发守恒。
 * 【上游入口与下游输出】在 JFZR_RESOURCE_ROOT=resource-minimal 下独立运行 main；驱动真实 P12SocialActivityEventService 与 L086_SocialActivityEventGuard。
 * 【线程模型与不变量】所有时钟锚定未来业务日并单调前推，结束时关闭 SqliteWriteBatchEngine 并清理 /tmp 临时库，不污染生产存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L086_SocialActivityEventGuard 或 P12SocialActivityEventService 后重新编译并运行本测试。
 */

package org.jfzr.redteam.race;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12SocialActivityEventService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L086_SocialActivityEventGuard;
import org.jfzr.redteam.guards.L086_SocialActivityEventGuard.ParkingClaimPolicy;

/**
 * Live SQLite + 32-thread race verification suite for {@link L086_SocialActivityEventGuard}.
 */
public final class L086_SocialActivityEventRaceTest {
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static final AtomicInteger CHECKS = new AtomicInteger();
  private static final int THREADS = 32;
  private static final long INITIAL_GOLD = 1_000L;
  private static final String REWARD_ITEM = P12SocialActivityEventService.REWARD_ITEM_PARKING_VILLAGE;
  private static final long REWARD_GOLD = P12SocialActivityEventService.PARKING_VILLAGE_GOLD_REWARD;

  private static final int CHAR_BASELINE = 9101;
  private static final int CHAR_GUARD_ZERO = 9102;
  private static final int CHAR_GUARD_ALT_SAME_ACC = 9103;
  private static final int CHAR_CHAR_DEDUP_A = 9104;
  private static final int CHAR_CHAR_DEDUP_B = 9105;
  private static final int CHAR_FULL_BAG = 9106;
  private static final int CHAR_TOCTOU_DISABLE = 9107;
  private static final int CHAR_TOCTOU_EXPIRY = 9108;
  private static final int CHAR_ROLLBACK = 9109;
  private static final int CHAR_RACE_SINGLE = 9110;
  private static final int CHAR_RACE_MULTI_BASE = 9200;
  private static final int CHAR_POST_DISABLE_BASE = 9300;

  private L086_SocialActivityEventRaceTest() {}

  private static final class MutableClock extends Clock {
    private final AtomicReference<Instant> current;

    MutableClock(Instant initial) {
      this.current = new AtomicReference<>(initial);
    }

    void set(Instant next) {
      this.current.set(next);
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
      return current.get();
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("kz-l086-social-");
    Database database = new Database(tempDir.resolve("l086_social.db").toString());
    try (SqliteWriteBatchEngine batchEngine = new SqliteWriteBatchEngine(database, 5, 2)) {
      P12WaveStateDao stateDao = new P12WaveStateDao(database, batchEngine);
      seedWorld(database);

      long anchor =
          Math.max(System.currentTimeMillis(), Instant.parse("2026-06-20T00:00:00Z").toEpochMilli());
      LocalDate day0 = DailyGrants.businessDay(Instant.ofEpochMilli(anchor)).plusDays(10);
      MutableClock clock = new MutableClock(cstInstant(day0, LocalTime.of(10, 0, 0)));

      testBaselineEmptyPacketExploit(database, stateDao);
      testZeroStayAndEmptyPacketGuard(database, stateDao, clock, day0);
      testAccountDedupAndFullBagRollback(database, stateDao, clock, day0);
      testWindowDisableAndExpiryToctou(database, stateDao, clock, day0.plusDays(1));
      testClockRollbackAcrossSixAmCst(database, stateDao, clock, day0.plusDays(2));
      test32ThreadConcurrencyAndMidFlightDisable(database, stateDao, clock, day0.plusDays(3));

      System.out.println(
          "{\"l086SocialActivityEventRaceAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void seedWorld(Database database) throws Exception {
    database.applySchema();
    try (Connection conn = database.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
              + "enhance_level INTEGER NOT NULL DEFAULT 0, durability REAL NOT NULL DEFAULT 100, "
              + "grade TEXT NOT NULL DEFAULT 'NORMAL', option_choice TEXT NOT NULL DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 24, 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES ('MATERIAL', 2, 'ROLE')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
              + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
              + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES "
              + "(101, 'Event_Bind_EnhanceStone', 'MATERIAL', 999, 0, 'RARE', 100.0), "
              + "(102, 'Filler_Stone', 'MATERIAL', 1, 0, 'NORMAL', 100.0)");

      insertAccountAndChar(st, 3001L, "AccBase", CHAR_BASELINE, 0, "BaseChar");
      insertAccountAndChar(st, 3002L, "AccGuard", CHAR_GUARD_ZERO, 0, "GuardMain");
      insertCharOnly(st, 3002L, CHAR_GUARD_ALT_SAME_ACC, 1, "GuardAlt");
      insertAccountAndChar(st, 3003L, "AccCharDedup", CHAR_CHAR_DEDUP_A, 0, "CharDedupA");
      insertCharOnly(st, 3003L, CHAR_CHAR_DEDUP_B, 1, "CharDedupB");
      insertAccountAndChar(st, 3004L, "AccFullBag", CHAR_FULL_BAG, 0, "FullBagChar");
      insertAccountAndChar(st, 3005L, "AccToctouD", CHAR_TOCTOU_DISABLE, 0, "ToctouD");
      insertAccountAndChar(st, 3006L, "AccToctouE", CHAR_TOCTOU_EXPIRY, 0, "ToctouE");
      insertAccountAndChar(st, 3007L, "AccRollback", CHAR_ROLLBACK, 0, "RollbackChar");
      insertAccountAndChar(st, 3008L, "AccRace1", CHAR_RACE_SINGLE, 0, "RaceSingle");
      for (int i = 0; i < THREADS; i++) {
        insertAccountAndChar(
            st, 4000L + i, "AccMulti" + i, CHAR_RACE_MULTI_BASE + i, 0, "Multi" + i);
        insertAccountAndChar(
            st, 5000L + i, "AccPost" + i, CHAR_POST_DISABLE_BASE + i, 0, "Post" + i);
      }
      // Fill all 24 MATERIAL slots of CHAR_FULL_BAG with non-stackable filler items
      for (int slot = 0; slot < 24; slot++) {
        st.execute(
            "INSERT INTO character_inventory(character_id, slot_key, slot_index, tab, "
                + "item_row_id, item_id, stack_count) VALUES ("
                + CHAR_FULL_BAG
                + ", "
                + slot
                + ", "
                + slot
                + ", 2, 102, 'Filler_Stone', 1)");
      }
    }
  }

  private static void insertAccountAndChar(
      Statement st, long accId, String login, int charId, int slot, String name) throws Exception {
    st.execute("INSERT INTO account(id, login) VALUES (" + accId + ", '" + login + "')");
    insertCharOnly(st, accId, charId, slot, name);
  }

  private static void insertCharOnly(
      Statement st, long accId, int charId, int slot, String name) throws Exception {
    st.execute(
        "INSERT INTO game_character(id, account_id, slot_index, name, level, exp, gold) VALUES ("
            + charId
            + ", "
            + accId
            + ", "
            + slot
            + ", '"
            + name
            + "', 60, 1000, "
            + INITIAL_GOLD
            + ")");
  }

  /** Reproduces baseline c76e293b7 empty-packet zero-stay exploit on P12SocialActivityEventService. */
  private static void testBaselineEmptyPacketExploit(Database db, P12WaveStateDao dao)
      throws Exception {
    P12EventConfigStore.configureWindow(
        dao, P12SocialActivityEventService.EVENT_KEY_PARKING_VILLAGE, true, 0L, 0L);
    long goldBefore = readGold(db, CHAR_BASELINE);
    int itemBefore = readItemCount(db, CHAR_BASELINE, REWARD_ITEM);
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean handled =
        P12SocialActivityEventService.handle(
            dao,
            CHAR_BASELINE,
            P12EventSessionService.OP_EVENT_PARKING_VILLAGE,
            new Packet(P12EventSessionService.OP_EVENT_PARKING_VILLAGE, new byte[0]),
            overrides);
    long goldAfter = readGold(db, CHAR_BASELINE);
    int itemAfter = readItemCount(db, CHAR_BASELINE, REWARD_ITEM);
    check(handled && Integer.valueOf(0).equals(overrides.get("Result")), "baseline empty packet accepted");
    check(goldAfter == goldBefore + REWARD_GOLD, "baseline empty packet granted 600 gold");
    check(itemAfter == itemBefore + 1, "baseline empty packet granted 1 stone");
    System.out.println(
        "BASELINE_EMPTY_PACKET: reproduced=true result=0 goldBefore="
            + goldBefore
            + " goldAfter="
            + goldAfter
            + " itemDelta="
            + (itemAfter - itemBefore));
  }

  /** Verifies 100% rejection for empty payload, stayMinutes <= 0, and insufficient server stay. */
  private static void testZeroStayAndEmptyPacketGuard(
      Database db, P12WaveStateDao dao, MutableClock clock, LocalDate day) throws Exception {
    P12EventConfigStore.configureWindow(
        dao, P12SocialActivityEventService.EVENT_KEY_PARKING_VILLAGE, true, 0L, 0L);
    long nowMs = cstMillis(day, LocalTime.of(10, 30, 0));
    clock.set(Instant.ofEpochMilli(nowMs));
    long stayStart30mAgo = nowMs - 30L * 60_000L;
    long stayStart9mAgo = nowMs - 9L * 60_000L;

    List<byte[]> badPayloads =
        List.of(new byte[0], new byte[] {1, 2}, u32Body(0), u32Body(-5), u32Body(9));
    int rejectedCount = 0;
    for (byte[] body : badPayloads) {
      if (expectRejected(
          () ->
              L086_SocialActivityEventGuard.handleParkingVillageGuarded(
                  dao,
                  CHAR_GUARD_ZERO,
                  parkingPacket(body),
                  stayStart30mAgo,
                  true,
                  new LinkedHashMap<>(),
                  clock,
                  L086_SocialActivityEventGuard.DEFAULT_POLICY,
                  null))) {
        rejectedCount++;
      }
    }
    // Client claims 30 min, but server stay is 0 min or 9 min (< 10 min threshold)
    if (expectRejected(
        () ->
            L086_SocialActivityEventGuard.handleParkingVillageGuarded(
                dao,
                CHAR_GUARD_ZERO,
                parkingPacket(u32Body(30)),
                nowMs,
                true,
                new LinkedHashMap<>(),
                clock,
                L086_SocialActivityEventGuard.DEFAULT_POLICY,
                null))) {
      rejectedCount++;
    }
    if (expectRejected(
        () ->
            L086_SocialActivityEventGuard.handleParkingVillageGuarded(
                dao,
                CHAR_GUARD_ZERO,
                parkingPacket(u32Body(30)),
                stayStart9mAgo,
                true,
                new LinkedHashMap<>(),
                clock,
                L086_SocialActivityEventGuard.DEFAULT_POLICY,
                null))) {
      rejectedCount++;
    }
    // Require town presence policy rejects non-town session
    ParkingClaimPolicy townPolicy = new ParkingClaimPolicy(10, true, false);
    if (expectRejected(
        () ->
            L086_SocialActivityEventGuard.handleParkingVillageGuarded(
                dao,
                CHAR_GUARD_ZERO,
                parkingPacket(u32Body(30)),
                stayStart30mAgo,
                false,
                new LinkedHashMap<>(),
                clock,
                townPolicy,
                null))) {
      rejectedCount++;
    }

    check(rejectedCount == 8, "all 8 invalid/zero-stay/out-of-town requests rejected (100%)");
    check(readGold(db, CHAR_GUARD_ZERO) == INITIAL_GOLD, "rejected requests grant 0 gold");
    check(readItemCount(db, CHAR_GUARD_ZERO, REWARD_ITEM) == 0, "rejected requests grant 0 items");
    check(countClaims(db, CHAR_GUARD_ZERO) == 0, "rejected requests insert 0 claim rows");

    // Valid claim with server stay >= 10 min and inTown=true succeeds with exact original rewards
    Map<String, Object> okOverrides = new LinkedHashMap<>();
    L086_SocialActivityEventGuard.handleParkingVillageGuarded(
        dao,
        CHAR_GUARD_ZERO,
        parkingPacket(u32Body(30)),
        stayStart30mAgo,
        true,
        okOverrides,
        clock,
        townPolicy,
        null);
    check(Integer.valueOf(0).equals(okOverrides.get("Result")), "valid guarded claim Result=0");
    check(
        Boolean.TRUE.equals(okOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "valid guarded claim sets STOCK_GOLD_SYNC_KEY");
    check(
        okOverrides.containsKey(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY),
        "valid guarded claim sets STOCK_ITEMS_SYNC_KEY");
    check(
        readGold(db, CHAR_GUARD_ZERO) == INITIAL_GOLD + REWARD_GOLD,
        "valid guarded claim grants exact 600 gold");
    check(
        readItemCount(db, CHAR_GUARD_ZERO, REWARD_ITEM) == 1,
        "valid guarded claim grants exact 1 stone");
    System.out.println(
        "GUARD_ZERO_STAY: invalidRejected="
            + rejectedCount
            + "/8 validGoldDelta="
            + (readGold(db, CHAR_GUARD_ZERO) - INITIAL_GOLD)
            + " validItemDelta="
            + readItemCount(db, CHAR_GUARD_ZERO, REWARD_ITEM));
  }

  /** Verifies account-level dedup switch vs character-level mode and fail-closed full-bag rollback. */
  private static void testAccountDedupAndFullBagRollback(
      Database db, P12WaveStateDao dao, MutableClock clock, LocalDate day) throws Exception {
    long nowMs = cstMillis(day, LocalTime.of(10, 35, 0));
    clock.set(Instant.ofEpochMilli(nowMs));
    long stayStart = nowMs - 20L * 60_000L;

    // CHAR_GUARD_ZERO (acc 3002) already claimed today -> CHAR_GUARD_ALT_SAME_ACC rejected when dedupByAccount=true
    ParkingClaimPolicy accountPolicy = new ParkingClaimPolicy(10, false, true);
    check(
        expectRejected(
            () ->
                L086_SocialActivityEventGuard.handleParkingVillageGuarded(
                    dao,
                    CHAR_GUARD_ALT_SAME_ACC,
                    parkingPacket(u32Body(20)),
                    stayStart,
                    true,
                    new LinkedHashMap<>(),
                    clock,
                    accountPolicy,
                    null)),
        "dedupByAccount=true rejects alt character on same account");
    check(readGold(db, CHAR_GUARD_ALT_SAME_ACC) == INITIAL_GOLD, "blocked alt gets 0 gold");

    // dedupByAccount=false preserves character-level claim for two characters on acc 3003
    L086_SocialActivityEventGuard.handleParkingVillageGuarded(
        dao,
        CHAR_CHAR_DEDUP_A,
        parkingPacket(u32Body(20)),
        stayStart,
        true,
        new LinkedHashMap<>(),
        clock,
        L086_SocialActivityEventGuard.DEFAULT_POLICY,
        null);
    L086_SocialActivityEventGuard.handleParkingVillageGuarded(
        dao,
        CHAR_CHAR_DEDUP_B,
        parkingPacket(u32Body(20)),
        stayStart,
        true,
        new LinkedHashMap<>(),
        clock,
        L086_SocialActivityEventGuard.DEFAULT_POLICY,
        null);
    check(
        readGold(db, CHAR_CHAR_DEDUP_A) == INITIAL_GOLD + REWARD_GOLD
            && readGold(db, CHAR_CHAR_DEDUP_B) == INITIAL_GOLD + REWARD_GOLD,
        "dedupByAccount=false allows per-character claims");

    // Full inventory rolls back both claim row and 600 gold (fail-closed)
    check(
        expectRejected(
            () ->
                L086_SocialActivityEventGuard.handleParkingVillageGuarded(
                    dao,
                    CHAR_FULL_BAG,
                    parkingPacket(u32Body(20)),
                    stayStart,
                    true,
                    new LinkedHashMap<>(),
                    clock,
                    L086_SocialActivityEventGuard.DEFAULT_POLICY,
                    null)),
        "full bag throws BusinessRejectionException");
    check(readGold(db, CHAR_FULL_BAG) == INITIAL_GOLD, "full bag rolls back 600 gold");
    check(countClaims(db, CHAR_FULL_BAG) == 0, "full bag rolls back claim row");
  }

  /** Verifies in-tx window recheck blocks admin-disable and expiry TOCTOU for 0x1B0B, 0x69A9, 0x6326. */
  private static void testWindowDisableAndExpiryToctou(
      Database db, P12WaveStateDao dao, MutableClock clock, LocalDate day) throws Exception {
    long tStart = cstMillis(day, LocalTime.of(10, 0, 0));
    long tEnd = cstMillis(day, LocalTime.of(10, 30, 0));
    clock.set(Instant.ofEpochMilli(tStart + 20L * 60_000L));
    P12EventConfigStore.configureWindow(
        dao, P12SocialActivityEventService.EVENT_KEY_PARKING_VILLAGE, true, tStart, tEnd);

    // 1. Admin disable TOCTOU barrier
    CountDownLatch preCheckPassed = new CountDownLatch(1);
    CountDownLatch adminDisabled = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Boolean> player =
          pool.submit(
              () -> {
                long preNow = clock.millis();
                check(
                    P12EventConfigStore.isEventActive(
                        dao, P12SocialActivityEventService.EVENT_KEY_PARKING_VILLAGE, preNow),
                    "pre-lock isEventActive passes to open TOCTOU window");
                preCheckPassed.countDown();
                check(adminDisabled.await(5, TimeUnit.SECONDS), "await admin disable");
                return expectRejected(
                    () ->
                        L086_SocialActivityEventGuard.handleParkingVillageGuarded(
                            dao,
                            CHAR_TOCTOU_DISABLE,
                            parkingPacket(u32Body(20)),
                            preNow - 20L * 60_000L,
                            true,
                            new LinkedHashMap<>(),
                            clock,
                            L086_SocialActivityEventGuard.DEFAULT_POLICY,
                            null));
              });
      Future<Void> admin =
          pool.submit(
              () -> {
                check(preCheckPassed.await(5, TimeUnit.SECONDS), "await pre-lock check");
                P12EventConfigStore.configureWindow(
                    dao, P12SocialActivityEventService.EVENT_KEY_PARKING_VILLAGE, false, tStart, tEnd);
                adminDisabled.countDown();
                return null;
              });
      admin.get(5, TimeUnit.SECONDS);
      check(Boolean.TRUE.equals(player.get(5, TimeUnit.SECONDS)), "admin disable TOCTOU blocked");
      check(readGold(db, CHAR_TOCTOU_DISABLE) == INITIAL_GOLD, "admin disable TOCTOU 0 gold");
      check(countClaims(db, CHAR_TOCTOU_DISABLE) == 0, "admin disable TOCTOU 0 claim rows");
    } finally {
      pool.shutdownNow();
    }

    // 2. Expiry TOCTOU for 0x1B0B, 0x69A9, 0x6326
    P12EventConfigStore.configureWindow(
        dao, P12SocialActivityEventService.EVENT_KEY_PARKING_VILLAGE, true, tStart, tEnd);
    P12EventConfigStore.configureWindow(
        dao, P12SocialActivityEventService.EVENT_KEY_LEVEL_RESERVE, true, tStart, tEnd);
    P12EventConfigStore.configureWindow(
        dao, P12SocialActivityEventService.EVENT_KEY_RECOMMEND_FRIEND, true, tStart, tEnd);
    long beforeEnd = tEnd - 500L;
    clock.set(Instant.ofEpochMilli(beforeEnd));
    check(
        P12EventConfigStore.isEventActive(
            dao, P12SocialActivityEventService.EVENT_KEY_PARKING_VILLAGE, beforeEnd),
        "pre-lock before endAt passes");

    clock.set(Instant.ofEpochMilli(tEnd + 1_000L));
    check(
        expectRejected(
            () ->
                L086_SocialActivityEventGuard.handleParkingVillageGuarded(
                    dao,
                    CHAR_TOCTOU_EXPIRY,
                    parkingPacket(u32Body(20)),
                    tStart,
                    true,
                    new LinkedHashMap<>(),
                    clock,
                    L086_SocialActivityEventGuard.DEFAULT_POLICY,
                    null)),
        "0x1B0B expired window rejected in tx");
    check(readGold(db, CHAR_TOCTOU_EXPIRY) == INITIAL_GOLD, "0x1B0B expiry 0 gold");
    check(
        expectRejected(
            () ->
                L086_SocialActivityEventGuard.executeActiveSocialWrite(
                    dao,
                    P12SocialActivityEventService.EVENT_KEY_LEVEL_RESERVE,
                    clock,
                    (conn, stamp) -> Boolean.TRUE)),
        "0x69A9 expired window rejected in tx");
    check(
        expectRejected(
            () ->
                L086_SocialActivityEventGuard.executeActiveSocialWrite(
                    dao,
                    P12SocialActivityEventService.EVENT_KEY_RECOMMEND_FRIEND,
                    clock,
                    (conn, stamp) -> Boolean.TRUE)),
        "0x6326 expired window rejected in tx");
    System.out.println("GUARD_TOCTOU: adminDisableBlocked=true expiryBlockedRoutes=3/3");
  }

  /** Verifies cross-06:00 CST clock rollback cannot revert businessDay to yesterday for re-claim. */
  private static void testClockRollbackAcrossSixAmCst(
      Database db, P12WaveStateDao dao, MutableClock clock, LocalDate day) throws Exception {
    P12EventConfigStore.configureWindow(
        dao, P12SocialActivityEventService.EVENT_KEY_PARKING_VILLAGE, true, 0L, 0L);
    Instant afterCut = cstInstant(day, LocalTime.of(6, 15, 0));
    Instant rolledBackBeforeCut = cstInstant(day, LocalTime.of(5, 55, 0));
    long stayStart = cstMillis(day, LocalTime.of(6, 0, 0));

    // Sanity check: raw rollback instant maps to day - 1
    check(
        DailyGrants.businessDay(rolledBackBeforeCut).equals(day.minusDays(1)),
        "raw 05:55 CST belongs to previous business day");

    clock.set(afterCut);
    L086_SocialActivityEventGuard.handleParkingVillageGuarded(
        dao,
        CHAR_ROLLBACK,
        parkingPacket(u32Body(15)),
        stayStart,
        true,
        new LinkedHashMap<>(),
        clock,
        L086_SocialActivityEventGuard.DEFAULT_POLICY,
        null);
    check(readGold(db, CHAR_ROLLBACK) == INITIAL_GOLD + REWARD_GOLD, "day D claim grants 600 gold");
    check(countClaims(db, CHAR_ROLLBACK) == 1, "day D claim inserts 1 row");

    // Roll clock back across 06:00 CST -> monotonic high-water keeps businessDay == day D -> rejected
    clock.set(rolledBackBeforeCut);
    check(
        expectRejected(
            () ->
                L086_SocialActivityEventGuard.handleParkingVillageGuarded(
                    dao,
                    CHAR_ROLLBACK,
                    parkingPacket(u32Body(15)),
                    stayStart - 30L * 60_000L,
                    true,
                    new LinkedHashMap<>(),
                    clock,
                    L086_SocialActivityEventGuard.DEFAULT_POLICY,
                    null)),
        "cross-06:00 CST clock rollback re-claim must be rejected");
    check(
        readGold(db, CHAR_ROLLBACK) == INITIAL_GOLD + REWARD_GOLD,
        "clock rollback grants 0 additional gold");
    check(readItemCount(db, CHAR_ROLLBACK, REWARD_ITEM) == 1, "clock rollback grants 0 extra stone");
    check(countClaims(db, CHAR_ROLLBACK) == 1, "clock rollback inserts 0 extra claim rows");
    System.out.println("GUARD_CLOCK_ROLLBACK: blocked=true claims=1 goldDelta=600");
  }

  /** Verifies 32-thread single-character conservation (1/32) and 0 penetration after mid-flight disable. */
  private static void test32ThreadConcurrencyAndMidFlightDisable(
      Database db, P12WaveStateDao dao, MutableClock clock, LocalDate day) throws Exception {
    P12EventConfigStore.configureWindow(
        dao, P12SocialActivityEventService.EVENT_KEY_PARKING_VILLAGE, true, 0L, 0L);
    long nowMs = cstMillis(day, LocalTime.of(12, 0, 0));
    clock.set(Instant.ofEpochMilli(nowMs));
    long stayStart = nowMs - 30L * 60_000L;

    // Part A: 32 threads hammer same character
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger rejectCount = new AtomicInteger();
    CountDownLatch ready = new CountDownLatch(THREADS);
    CountDownLatch go = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try {
      List<Future<?>> futures = new ArrayList<>(THREADS);
      for (int i = 0; i < THREADS; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  if (!awaitQuietly(go)) {
                    return;
                  }
                  try {
                    L086_SocialActivityEventGuard.handleParkingVillageGuarded(
                        dao,
                        CHAR_RACE_SINGLE,
                        parkingPacket(u32Body(30)),
                        stayStart,
                        true,
                        new LinkedHashMap<>(),
                        clock,
                        L086_SocialActivityEventGuard.DEFAULT_POLICY,
                        null);
                    okCount.incrementAndGet();
                  } catch (BusinessRejectionException expected) {
                    rejectCount.incrementAndGet();
                  }
                }));
      }
      check(ready.await(5, TimeUnit.SECONDS), "all 32 threads ready");
      go.countDown();
      for (Future<?> f : futures) {
        f.get(15, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    check(okCount.get() == 1, "32-thread single-char strictly 1 granted, got " + okCount.get());
    check(rejectCount.get() == THREADS - 1, "32-thread single-char strictly 31 rejected");
    check(
        readGold(db, CHAR_RACE_SINGLE) == INITIAL_GOLD + REWARD_GOLD,
        "32-thread single-char gold delta == 600");
    check(readItemCount(db, CHAR_RACE_SINGLE, REWARD_ITEM) == 1, "32-thread single-char item == 1");
    check(countClaims(db, CHAR_RACE_SINGLE) == 1, "32-thread single-char claim rows == 1");

    // Part B: 32 distinct characters race mid-flight admin disable + 32 post-disable wave
    AtomicInteger midOk = new AtomicInteger();
    AtomicInteger midRej = new AtomicInteger();
    CountDownLatch midReady = new CountDownLatch(THREADS + 1);
    CountDownLatch midGo = new CountDownLatch(1);
    ExecutorService poolB = Executors.newFixedThreadPool(THREADS + 1);
    try {
      List<Future<?>> futures = new ArrayList<>(THREADS + 1);
      for (int i = 0; i < THREADS; i++) {
        final int charId = CHAR_RACE_MULTI_BASE + i;
        futures.add(
            poolB.submit(
                () -> {
                  midReady.countDown();
                  if (!awaitQuietly(midGo)) {
                    return;
                  }
                  try {
                    L086_SocialActivityEventGuard.handleParkingVillageGuarded(
                        dao,
                        charId,
                        parkingPacket(u32Body(30)),
                        stayStart,
                        true,
                        new LinkedHashMap<>(),
                        clock,
                        L086_SocialActivityEventGuard.DEFAULT_POLICY,
                        null);
                    midOk.incrementAndGet();
                  } catch (BusinessRejectionException expected) {
                    midRej.incrementAndGet();
                  }
                }));
      }
      futures.add(
          poolB.submit(
              () -> {
                midReady.countDown();
                if (!awaitQuietly(midGo)) {
                  return;
                }
                P12EventConfigStore.configureWindow(
                    dao, P12SocialActivityEventService.EVENT_KEY_PARKING_VILLAGE, false, 0L, 0L);
              }));
      check(midReady.await(5, TimeUnit.SECONDS), "all mid-flight threads ready");
      midGo.countDown();
      for (Future<?> f : futures) {
        f.get(15, TimeUnit.SECONDS);
      }

      // Post-disable 32-thread wave must have 0 penetration
      AtomicInteger postOk = new AtomicInteger();
      AtomicInteger postRej = new AtomicInteger();
      CountDownLatch postReady = new CountDownLatch(THREADS);
      CountDownLatch postGo = new CountDownLatch(1);
      List<Future<?>> postFutures = new ArrayList<>(THREADS);
      for (int i = 0; i < THREADS; i++) {
        final int charId = CHAR_POST_DISABLE_BASE + i;
        postFutures.add(
            poolB.submit(
                () -> {
                  postReady.countDown();
                  if (!awaitQuietly(postGo)) {
                    return;
                  }
                  try {
                    L086_SocialActivityEventGuard.handleParkingVillageGuarded(
                        dao,
                        charId,
                        parkingPacket(u32Body(30)),
                        stayStart,
                        true,
                        new LinkedHashMap<>(),
                        clock,
                        L086_SocialActivityEventGuard.DEFAULT_POLICY,
                        null);
                    postOk.incrementAndGet();
                  } catch (BusinessRejectionException expected) {
                    postRej.incrementAndGet();
                  }
                }));
      }
      check(postReady.await(5, TimeUnit.SECONDS), "all post-disable threads ready");
      postGo.countDown();
      for (Future<?> f : postFutures) {
        f.get(15, TimeUnit.SECONDS);
      }

      check(midOk.get() + midRej.get() == THREADS, "mid-flight all 32 accounted for");
      check(postOk.get() == 0 && postRej.get() == THREADS, "post-disable 0/32 penetration");

      long totalMultiGoldDelta = 0L;
      int totalMultiItems = 0;
      for (int i = 0; i < THREADS; i++) {
        int charId = CHAR_RACE_MULTI_BASE + i;
        totalMultiGoldDelta += readGold(db, charId) - INITIAL_GOLD;
        totalMultiItems += readItemCount(db, charId, REWARD_ITEM);
      }
      check(
          totalMultiGoldDelta == midOk.get() * REWARD_GOLD,
          "mid-flight gold conservation matches committed count");
      check(totalMultiItems == midOk.get(), "mid-flight item conservation matches committed count");

      long postGoldDelta = 0L;
      for (int i = 0; i < THREADS; i++) {
        postGoldDelta += readGold(db, CHAR_POST_DISABLE_BASE + i) - INITIAL_GOLD;
      }
      check(postGoldDelta == 0L, "post-disable wave total gold delta == 0");

      System.out.println(
          "GUARD_32T_RACE: singleCharOk="
              + okCount.get()
              + "/"
              + THREADS
              + " midFlightOk="
              + midOk.get()
              + " midFlightRej="
              + midRej.get()
              + " postDisablePenetration="
              + postOk.get()
              + "/"
              + THREADS);
    } finally {
      poolB.shutdownNow();
    }
  }

  private static boolean expectRejected(Runnable action) {
    try {
      action.run();
      return false;
    } catch (BusinessRejectionException expected) {
      return true;
    }
  }

  private static boolean awaitQuietly(CountDownLatch latch) {
    try {
      return latch.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private static Packet parkingPacket(byte[] body) {
    return new Packet(P12EventSessionService.OP_EVENT_PARKING_VILLAGE, body);
  }

  private static byte[] u32Body(int value) {
    return new PacketWriter().u32(value).toByteArray();
  }

  private static long readGold(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int readItemCount(Database db, int characterId, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countClaims(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM p12_parking_village_claim WHERE character_id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static Instant cstInstant(LocalDate date, LocalTime time) {
    return ZonedDateTime.of(date, time, CST).toInstant();
  }

  private static long cstMillis(LocalDate date, LocalTime time) {
    return cstInstant(date, time).toEpochMilli();
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L086_SocialActivityEventRaceTest FAILED: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  System.err.println("Warn: failed to clean temp path " + path);
                }
              });
    }
  }
}
