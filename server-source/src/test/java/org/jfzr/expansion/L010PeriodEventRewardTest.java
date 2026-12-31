/* 【模块职责】验证 L010 周期活动 0x40B8/0x566E 双号解码、0x2DA1 推包、并发防双花与 Stock 回滚不吞奖。
 * 【上游入口与下游输出】main 在隔离临时 SQLite 库驱动 L010PeriodEventRewardService 与 L010EventWireCodec，输出断言计数。
 * 【线程模型与不变量】每组测试独占临时库与单调递进 Clock；并发场景使用 CountDownLatch 对齐 50 线程同步冲刺。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 java -ea org.jfzr.expansion.L010PeriodEventRewardTest 校验全部四类门禁场景。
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l010.L010EventWireCodec;
import org.jfzr.expansion.l010.L010EventWireCodec.DecodedRewardRequest;
import org.jfzr.expansion.l010.L010PeriodEventRewardService;
import org.jfzr.expansion.l010.L010PeriodEventRewardService.ClaimOutcome;
import org.jfzr.expansion.l010.L010PeriodEventRewardService.ClaimScope;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12OnTimeAndPeriodEventService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.Packet;
import org.jfzr.world.zenithboss.WorldBossQueries;

/** Verification suite for L010 dual-opcode period event reward hardening. */
public final class L010PeriodEventRewardTest {
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static int assertions;

  private L010PeriodEventRewardTest() {}

  private static final class FixedClock extends Clock {
    private final Instant current;

    private FixedClock(Instant current) {
      this.current = current;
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
    Path tempDir = Files.createTempDirectory("l010-period-event-test-");
    try {
      Instant baseTime = Instant.now().plusSeconds(3600);
      verifyWireCodecDualOpcodeAndBounds();
      verifyForgedInactiveExpiredAndP4Push(tempDir, baseTime);
      verifyConcurrentAccountWideReplay(tempDir, baseTime.plusSeconds(60));
      verifyStockDisabledAndInventoryFullRollback(tempDir, baseTime.plusSeconds(120));
      verifyPartialBatchAndLegacyOpcodeClaim(tempDir, baseTime.plusSeconds(180));
      System.out.println("L010PeriodEventRewardTest PASS (" + assertions + " assertions)");
    } finally {
      deleteDirectory(tempDir);
    }
  }

  private static void verifyWireCodecDualOpcodeAndBounds() {
    check(L010PeriodEventRewardService.supports(0x40B8), "0x40B8 supported");
    check(L010PeriodEventRewardService.supports(0x566E), "0x566E supported");
    check(!L010PeriodEventRewardService.supports(0x0AC7), "unrelated opcode not supported");

    byte[] single = L010EventWireCodec.encodeSingleRequest("PERIOD_SINGLE_A");
    DecodedRewardRequest singleDecoded = L010EventWireCodec.decodePeriodRewardRequest(single);
    check(singleDecoded.valid(), "single wstring valid");
    check(List.of("PERIOD_SINGLE_A").equals(singleDecoded.eventIds()), "single wstring id");
    check(singleDecoded.rewardTier() == 0, "single wstring default tier 0");

    byte[] singleTier = L010EventWireCodec.encodeSingleRequest("PERIOD_SINGLE_B", 2);
    DecodedRewardRequest tierDecoded = L010EventWireCodec.decodePeriodRewardRequest(singleTier);
    check(tierDecoded.valid(), "single wstring + tier valid");
    check(tierDecoded.rewardTier() == 2, "single wstring tier 2");

    List<String> multiIds = List.of("PERIOD_M1", "PERIOD_M2", "PERIOD_M3");
    byte[] multiBody = L010EventWireCodec.encodeEventIdsRequest(multiIds, 1);
    DecodedRewardRequest multiDecoded = L010EventWireCodec.decodePeriodRewardRequest(multiBody);
    check(multiDecoded.valid(), "EventIds array valid");
    check(multiIds.equals(multiDecoded.eventIds()), "EventIds array exact order");
    check(multiDecoded.rewardTier() == 1, "EventIds array tier 1");

    List<String> tooMany = new ArrayList<>();
    for (int index = 0; index < 65; index++) {
      tooMany.add("EV_" + index);
    }
    byte[] oversized = L010EventWireCodec.encodeEventIdsRequest(tooMany);
    check(!L010EventWireCodec.decodePeriodRewardRequest(oversized).valid(), "65 items rejected");

    Packet pushPacket = L010EventWireCodec.encodeSendEventsRewardFailed(multiIds);
    check(pushPacket.opcode() == 0x2DA1, "push opcode 0x2DA1");
    List<String> roundTrip = L010EventWireCodec.decodeSendEventsRewardFailed(pushPacket);
    check(multiIds.equals(roundTrip), "0x2DA1 EventIds round-trip exact match");
  }

  private static void verifyForgedInactiveExpiredAndP4Push(Path tempDir, Instant now)
      throws Exception {
    Path dbPath = tempDir.resolve("forged.db");
    long nowMs = now.toEpochMilli();
    L010PeriodEventRewardService service = new L010PeriodEventRewardService(new FixedClock(now));
    try (Database database = new Database(dbPath.toString())) {
      seedStockSchema(database, 99);
      insertCharacter(database, 1001, 5001L, "HeroForged", 1000L);
      P12WaveStateDao stateDao = new P12WaveStateDao(database);

      P12EventConfigStore.configureWindow(stateDao, "EV_EXPIRED", true, nowMs - 20_000L, nowMs - 1_000L);
      P12EventConfigStore.configureWindow(stateDao, "EV_FUTURE", true, nowMs + 10_000L, nowMs + 60_000L);
      P12EventConfigStore.configureWindow(stateDao, "EV_DISABLED", false, nowMs - 10_000L, nowMs + 60_000L);
      P12OnTimeAndPeriodEventService.configureReward(stateDao, "EV_EXPIRED", 0, "Event_Box", 1, 500L, 0);
      P12OnTimeAndPeriodEventService.configureReward(stateDao, "EV_FUTURE", 0, "Event_Box", 1, 500L, 0);
      P12OnTimeAndPeriodEventService.configureReward(stateDao, "EV_DISABLED", 0, "Event_Box", 1, 500L, 0);

      List<String> forgedIds = List.of("EV_EXPIRED", "EV_FUTURE", "EV_DISABLED", "EV_NONEXISTENT");
      Packet request = new Packet(0x40B8, L010EventWireCodec.encodeEventIdsRequest(forgedIds));
      Map<String, Object> overrides = new LinkedHashMap<>();
      boolean handled = service.handle(stateDao, 1001, 5001L, 0x40B8, request, overrides);
      check(handled, "forged 0x40B8 handled");
      check(intVal(overrides, "Result") == 1, "forged 0x40B8 rejected");
      Packet push = extractSinglePush(overrides);
      check(forgedIds.equals(L010EventWireCodec.decodeSendEventsRewardFailed(push)),
          "0x2DA1 carries all 4 forged IDs");

      List<Packet> directSent = new ArrayList<>();
      ClaimOutcome p4Outcome = service.handleWithSender(
          stateDao, 1001, 5001L, request, new LinkedHashMap<>(), directSent::add);
      check(p4Outcome.result() == 1, "P4 forged request rejected");
      check(directSent.size() == 1, "P4 sender received 1 push packet");
      check(forgedIds.equals(L010EventWireCodec.decodeSendEventsRewardFailed(directSent.get(0))),
          "P4 0x2DA1 carries all 4 forged IDs");
      check(queryGold(database, 1001) == 1000L, "forged claim granted 0 gold");
      check(queryClaimCount(database) == 0, "forged claim left 0 ledger rows");
    }
  }

  private static void verifyConcurrentAccountWideReplay(Path tempDir, Instant now)
      throws Exception {
    Path dbPath = tempDir.resolve("concurrent.db");
    long nowMs = now.toEpochMilli();
    L010PeriodEventRewardService service = new L010PeriodEventRewardService(new FixedClock(now));
    try (Database database = new Database(dbPath.toString())) {
      seedStockSchema(database, 99);
      insertCharacter(database, 2001, 7777L, "AltOne", 1000L);
      insertCharacter(database, 2002, 7777L, "AltTwo", 1000L);
      P12WaveStateDao stateDao = new P12WaveStateDao(database);

      P12EventConfigStore.configureWindow(stateDao, "EV_ACC_ONCE", true, nowMs - 5_000L, nowMs + 60_000L);
      P12OnTimeAndPeriodEventService.configureReward(stateDao, "EV_ACC_ONCE", 0, "Event_Box", 2, 500L, 0);
      L010PeriodEventRewardService.configureEventScope(stateDao, "EV_ACC_ONCE", ClaimScope.ACCOUNT);

      int threads = 50;
      CountDownLatch ready = new CountDownLatch(threads);
      CountDownLatch start = new CountDownLatch(1);
      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger rejectedWithPush = new AtomicInteger();
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      try {
        List<Future<?>> futures = launchReplayWave(
            pool, threads, ready, start, service, stateDao, okCount, rejectedWithPush);
        ready.await();
        start.countDown();
        for (Future<?> future : futures) {
          future.get();
        }
      } finally {
        pool.shutdownNow();
      }
      check(okCount.get() == 1, "50-thread cross-char replay succeeded exactly once");
      check(rejectedWithPush.get() == 49, "49 concurrent replays rejected with 0x2DA1");
      long totalGold = queryGold(database, 2001) + queryGold(database, 2002);
      long totalItems = queryItemCount(database, 2001, "Event_Box")
          + queryItemCount(database, 2002, "Event_Box");
      check(totalGold == 2500L, "account total gold increased by exactly 500");
      check(totalItems == 2L, "account total items increased by exactly 2");
      check(queryClaimCount(database) == 1, "exactly 1 ACC ledger row committed");
    }
  }

  private static List<Future<?>> launchReplayWave(
      ExecutorService pool, int threads, CountDownLatch ready, CountDownLatch start,
      L010PeriodEventRewardService service, P12WaveStateDao stateDao,
      AtomicInteger okCount, AtomicInteger rejectedWithPush) {
    byte[] payload = L010EventWireCodec.encodeEventIdsRequest(List.of("EV_ACC_ONCE"));
    List<Future<?>> futures = new ArrayList<>(threads);
    for (int index = 0; index < threads; index++) {
      int charId = (index % 2 == 0) ? 2001 : 2002;
      futures.add(pool.submit(() -> {
        ready.countDown();
        awaitLatch(start);
        Map<String, Object> overrides = new LinkedHashMap<>();
        service.handle(stateDao, charId, 7777L, 0x40B8, new Packet(0x40B8, payload), overrides);
        if (intVal(overrides, "Result") == 0) {
          okCount.incrementAndGet();
          return;
        }
        Packet push = extractSinglePush(overrides);
        List<String> failed = L010EventWireCodec.decodeSendEventsRewardFailed(push);
        if (List.of("EV_ACC_ONCE").equals(failed)) {
          rejectedWithPush.incrementAndGet();
        }
      }));
    }
    return futures;
  }

  private static void verifyStockDisabledAndInventoryFullRollback(Path tempDir, Instant now)
      throws Exception {
    long nowMs = now.toEpochMilli();
    L010PeriodEventRewardService service = new L010PeriodEventRewardService(new FixedClock(now));
    verifyStockDisabledRollback(tempDir.resolve("stock-disabled.db"), service, nowMs);
    verifyInventoryFullRollback(tempDir.resolve("inv-full.db"), service, nowMs);
  }

  private static void verifyStockDisabledRollback(
      Path dbPath, L010PeriodEventRewardService service, long nowMs) throws Exception {
    String previous = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    try (Database database = new Database(dbPath.toString())) {
      seedStockSchema(database, 99);
      insertCharacter(database, 3001, 8001L, "NoStock", 1000L);
      P12WaveStateDao stateDao = new P12WaveStateDao(database);
      P12EventConfigStore.configureWindow(stateDao, "EV_NO_STOCK", true, nowMs - 5_000L, nowMs + 60_000L);
      P12OnTimeAndPeriodEventService.configureReward(stateDao, "EV_NO_STOCK", 0, "Event_Box", 1, 500L, 0);

      System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
      Map<String, Object> overrides = new LinkedHashMap<>();
      Packet packet = new Packet(0x40B8, L010EventWireCodec.encodeSingleRequest("EV_NO_STOCK"));
      service.handle(stateDao, 3001, 8001L, 0x40B8, packet, overrides);
      check(intVal(overrides, "Result") == 1, "stock disabled rejected");
      Packet push = extractSinglePush(overrides);
      check(List.of("EV_NO_STOCK").equals(L010EventWireCodec.decodeSendEventsRewardFailed(push)),
          "stock disabled emits 0x2DA1");
      check(queryClaimCount(database) == 0, "stock disabled leaves 0 claim rows");
      check(queryGold(database, 3001) == 1000L, "stock disabled leaves gold unchanged");
    } finally {
      restoreProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, previous);
    }
  }

  private static void verifyInventoryFullRollback(
      Path dbPath, L010PeriodEventRewardService service, long nowMs) throws Exception {
    try (Database database = new Database(dbPath.toString())) {
      seedStockSchema(database, 1);
      insertCharacter(database, 3002, 8002L, "FullBag", 1000L);
      P12WaveStateDao stateDao = new P12WaveStateDao(database);
      P12EventConfigStore.configureWindow(stateDao, "EV_FULL_BAG", true, nowMs - 5_000L, nowMs + 60_000L);
      P12OnTimeAndPeriodEventService.configureReward(stateDao, "EV_FULL_BAG", 0, "Event_Box", 2, 500L, 0);

      Map<String, Object> overrides = new LinkedHashMap<>();
      Packet packet = new Packet(0x40B8, L010EventWireCodec.encodeSingleRequest("EV_FULL_BAG"));
      service.handle(stateDao, 3002, 8002L, 0x40B8, packet, overrides);
      check(intVal(overrides, "Result") == 1, "inventory full rejected");
      Packet push = extractSinglePush(overrides);
      check(List.of("EV_FULL_BAG").equals(L010EventWireCodec.decodeSendEventsRewardFailed(push)),
          "inventory full emits 0x2DA1");
      check(queryClaimCount(database) == 0, "inventory full rolls back claim row");
      check(queryGold(database, 3002) == 1000L, "inventory full rolls back gold credit");
      check(queryItemCount(database, 3002, "Event_Box") == 0L, "inventory full grants 0 items");
    }
  }

  private static void verifyPartialBatchAndLegacyOpcodeClaim(Path tempDir, Instant now)
      throws Exception {
    Path dbPath = tempDir.resolve("partial-legacy.db");
    long nowMs = now.toEpochMilli();
    L010PeriodEventRewardService service = new L010PeriodEventRewardService(new FixedClock(now));
    try (Database database = new Database(dbPath.toString())) {
      seedStockSchema(database, 99);
      insertCharacter(database, 4001, 9001L, "LegacyHero", 1000L);
      P12WaveStateDao stateDao = new P12WaveStateDao(database);

      P12EventConfigStore.configureWindow(stateDao, "EV_OK", true, nowMs - 5_000L, nowMs + 60_000L);
      P12EventConfigStore.configureWindow(stateDao, "EV_BAD", true, nowMs - 20_000L, nowMs - 1_000L);
      P12OnTimeAndPeriodEventService.configureReward(stateDao, "EV_OK", 0, "Event_Box", 3, 250L, 0);
      P12OnTimeAndPeriodEventService.configureReward(stateDao, "EV_BAD", 0, "Event_Box", 3, 250L, 0);

      byte[] batchBody = L010EventWireCodec.encodeEventIdsRequest(List.of("EV_OK", "EV_BAD"));
      Map<String, Object> overrides = new LinkedHashMap<>();
      service.handle(stateDao, 4001, 9001L, 0x566E, new Packet(0x566E, batchBody), overrides);
      check(intVal(overrides, "Result") == 1, "partial failure reports Result=1");
      check(Boolean.TRUE.equals(overrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "partial batch records gold sync for succeeded event");
      Packet push = extractSinglePush(overrides);
      check(List.of("EV_BAD").equals(L010EventWireCodec.decodeSendEventsRewardFailed(push)),
          "0x2DA1 reports only failed EV_BAD");
      check(queryGold(database, 4001) == 1250L, "EV_OK gold credited via legacy 0x566E");
      check(queryItemCount(database, 4001, "Event_Box") == 3L, "EV_OK items credited");
      check(queryClaimCount(database) == 1, "only EV_OK recorded in ledger");
    }
  }

  private static void seedStockSchema(Database database, int maxPossession) throws SQLException {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      statement.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
              + "enhance_level INTEGER NOT NULL DEFAULT 0, durability REAL NOT NULL DEFAULT 100, "
              + "grade TEXT NOT NULL DEFAULT 'NORMAL', option_choice TEXT NOT NULL DEFAULT '')");
      statement.execute(
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      statement.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      statement.execute("INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 24, 0)");
      statement.execute(
          "CREATE TABLE inventory_tab_map("
              + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      statement.execute("INSERT INTO inventory_tab_map VALUES ('MATERIAL', 2, 'ROLE')");
      statement.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
              + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
              + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      statement.execute(
          "INSERT INTO ItemInfo VALUES (101, 'Event_Box', 'MATERIAL', 99, "
              + maxPossession + ", 'RARE', 100.0)");
    }
  }

  private static void insertCharacter(
      Database database, int characterId, long accountId, String name, long gold)
      throws SQLException {
    String sql =
        "INSERT INTO game_character(id, account_id, name, level, gold, dia) "
            + "VALUES (?, ?, ?, 60, ?, 0)";
    try (Connection connection = database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setLong(2, accountId);
      statement.setString(3, name);
      statement.setLong(4, gold);
      statement.executeUpdate();
    }
  }

  private static long queryGold(Database database, int characterId) throws SQLException {
    String sql = "SELECT gold FROM game_character WHERE id = ?";
    try (Connection connection = database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getLong(1) : -1L;
      }
    }
  }

  private static long queryItemCount(Database database, int characterId, String itemId)
      throws SQLException {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ?";
    try (Connection connection = database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static int queryClaimCount(Database database) throws SQLException {
    String sql = "SELECT COUNT(*) FROM l010_period_event_claim";
    try (Connection connection = database.open();
        PreparedStatement statement = connection.prepareStatement(sql);
        ResultSet rows = statement.executeQuery()) {
      return rows.next() ? rows.getInt(1) : -1;
    }
  }

  private static Packet extractSinglePush(Map<String, Object> overrides) {
    Object raw = overrides.get(WorldBossQueries.PUSH_PACKETS_KEY);
    check(raw instanceof List<?>, "PUSH_PACKETS_KEY present as list");
    List<?> list = (List<?>) raw;
    check(list.size() == 1 && list.get(0) instanceof Packet, "single 0x2DA1 push packet present");
    return (Packet) list.get(0);
  }

  private static int intVal(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted waiting on test latch", interrupted);
    }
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
      List<Path> paths = stream.sorted((left, right) -> right.compareTo(left)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L010PeriodEventRewardTest failed: " + label);
    }
  }
}
