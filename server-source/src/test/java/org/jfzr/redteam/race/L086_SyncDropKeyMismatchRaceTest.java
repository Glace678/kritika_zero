/* 【模块职责】在隔离临时 SQLite 库上复现 L086 的 P7/P8 同步丢失与键失配缺陷，并验证 L086_SyncAndKeyIsolationGuard 全部守卫契约。
 * 【上游入口与下游输出】独立 main 入口驱动 P12AttendanceRouletteService、P12PuzzleEventService、BattlePassRewardService 与守卫类，输出断言汇总 JSON。
 * 【线程模型与不变量】每组测试独占临时 SQLite 库并在 finally 清理 WAL/SHM；32 线程并发不双领，零修改既有源码与存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后以 java -ea org.jfzr.redteam.race.L086_SyncDropKeyMismatchRaceTest 运行全部断言。
 */

package org.jfzr.redteam.race;

import io.netty.channel.embedded.EmbeddedChannel;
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
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.BattlePassRewardService;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12AttendanceRouletteService;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12PuzzleEventService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.progression.social.EventRewardLedger;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L086_SyncAndKeyIsolationGuard;
import org.jfzr.session.Session;

/** Automated regression and guard verification suite for L086 P7/P8 sync and key defects. */
public final class L086_SyncDropKeyMismatchRaceTest {
  private static final byte[] EMPTY = new byte[0];
  private static int assertions;

  private L086_SyncDropKeyMismatchRaceTest() {}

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

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l086-race-");
    try {
      verifyP7AttendanceRaceSyncDropAndGuard(tempDir);
      verifyP8PuzzleKeyMismatchSyncDropAndGuard(tempDir);
      verifyBattlePassSyncPushDecodeAndEmit(tempDir);
      verifyLegacyEventRewardLedgerGuard(tempDir);
      System.out.println("{\"l086Assertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyP7AttendanceRaceSyncDropAndGuard(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-p7.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 6, 1), ZoneOffset.UTC);
    P12AttendanceRouletteService service = new P12AttendanceRouletteService(clock);
    int actorId = 7101;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.configureEventWindow(dao, true, 0L, 0L);
      P12AttendanceRouletteService.configureEventWindow(
          dao, P12AttendanceRouletteService.REGULAR_EVENT_ID, true, 0L, 0L);

      Map<String, Object> winningOverrides = run32ThreadRouletteRace(service, dao, actorId);
      boolean hasGoldSync =
          Boolean.TRUE.equals(winningOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY));
      boolean hasItemSync =
          winningOverrides.containsKey(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY)
              || winningOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
      check(hasGoldSync, "P7 baseline: 0x06D8 sets STOCK_GOLD_SYNC_KEY");
      check(!hasItemSync, "P7 baseline defect: 0x06D8 drops inventory sync key");
      check(
          itemCount(db, actorId, "Event_Bind_EnhanceStone") > 0,
          "P7 baseline: DB inventory actually increased");

      clock.advanceDays(1);
      callRoulette(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      clock.advanceDays(1);
      callRoulette(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      check(
          readProgress(db, actorId, "continuous_attend") == 3,
          "P7 baseline: continuous_attend reaches 3 after 3 consecutive 0x06D8 spins");

      callRoulette(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTENDANCE);
      check(
          readProgress(db, actorId, "continuous_attend") == 1,
          "P7 baseline defect: 0x4D29 overwrites continuous_attend 3 -> 1");

      verifyP7GuardIsolationAndSync(db, dao, actorId, clock.millis());
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static Map<String, Object> run32ThreadRouletteRace(
      P12AttendanceRouletteService service, P12WaveStateDao dao, int actorId) throws Exception {
    int threads = 32;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger dupCount = new AtomicInteger();
    List<Map<String, Object>> winners = new ArrayList<>();
    try {
      List<Future<Void>> futures = new ArrayList<>(threads);
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  start.await();
                  Map<String, Object> overrides =
                      callRoulette(
                          service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
                  int code = ((Number) overrides.get("Result")).intValue();
                  if (code == P12AttendanceRouletteService.RESULT_OK) {
                    okCount.incrementAndGet();
                    synchronized (winners) {
                      winners.add(overrides);
                    }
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
    check(okCount.get() == 1, "P7 32-thread race grants exactly once");
    check(dupCount.get() == threads - 1, "P7 32-thread race rejects 31 duplicates");
    return winners.get(0);
  }

  private static void verifyP7GuardIsolationAndSync(
      Database db, P12WaveStateDao dao, int actorId, long nowMillis) throws Exception {
    String defaultKey =
        L086_SyncAndKeyIsolationGuard.continuousAttendProgressKey(
            P12AttendanceRouletteService.DEFAULT_EVENT_ID);
    String regularKey =
        L086_SyncAndKeyIsolationGuard.continuousAttendProgressKey(
            P12AttendanceRouletteService.REGULAR_EVENT_ID);
    check("continuous_attend".equals(defaultKey), "guard preserves default continuous_attend key");
    check(
        "continuous_attend:REGULAR_ATTENDANCE".equals(regularKey),
        "guard isolates 0x4D29 progress key");

    upsertProgress(db, actorId, defaultKey, 3, nowMillis);
    upsertProgress(db, actorId, regularKey, 1, nowMillis);
    check(readProgress(db, actorId, defaultKey) == 3, "guard keeps 0x06D8 streak at 3");
    check(readProgress(db, actorId, regularKey) == 1, "guard writes 0x4D29 streak to isolated key");

    List<FeatureDb.InventoryChange> changes =
        giveItemInTx(dao, actorId, "Event_Bind_EnhanceStone", 1);
    Map<String, Object> guardedOverrides = new LinkedHashMap<>();
    L086_SyncAndKeyIsolationGuard.applyRouletteInventorySync(guardedOverrides, changes, true);
    check(
        Boolean.TRUE.equals(guardedOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "guard sets STOCK_GOLD_SYNC_KEY");
    check(
        guardedOverrides.get(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY) instanceof List<?> list
            && list.size() == changes.size(),
        "guard populates STOCK_ITEMS_SYNC_KEY with RewardInventory changes");
  }

  private static void verifyP8PuzzleKeyMismatchSyncDropAndGuard(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-p8.db");
    int actorId = 8101;
    String eventId = "PZ1";
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12PuzzleEventService.configureEventWindow(dao, eventId, true, 0L, 0L);

      Packet req =
          new Packet(
              P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE, RoleListBuilder.wstr(eventId));
      boolean rejected = false;
      try {
        P12PuzzleEventService.handleActivePuzzleAttendance(
            dao, actorId, req, new LinkedHashMap<>());
      } catch (BusinessRejectionException expected) {
        rejected = true;
      }
      check(rejected, "P8 baseline defect: PZ1 configured via service is rejected by 0xA5C7");

      int beforeCount = itemCount(db, actorId, P12PuzzleEventService.ATTENDANCE_REWARD_ITEM_ID);
      P12EventConfigStore.configureWindow(dao, eventId, true, 0L, 0L);
      Map<String, Object> overrides = new LinkedHashMap<>();
      P12PuzzleEventService.handleActivePuzzleAttendance(dao, actorId, req, overrides);
      int afterCount = itemCount(db, actorId, P12PuzzleEventService.ATTENDANCE_REWARD_ITEM_ID);
      check(afterCount - beforeCount == 1, "P8 baseline: DB puzzle item delta is +1");
      check(
          !overrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
          "P8 baseline defect: 0xA5C7 drops STOCK_INVENTORY_SYNC_KEY");

      String guardKey = L086_SyncAndKeyIsolationGuard.puzzleConfigKey(eventId);
      check("puzzle:PZ1".equals(guardKey), "guard normalizes puzzle config key to puzzle:PZ1");
      check(
          P12EventConfigStore.isEventActive(dao, guardKey),
          "guard puzzle config key matches configureEventWindow row");

      List<FeatureDb.InventoryChange> changes =
          giveItemInTx(dao, actorId, P12PuzzleEventService.ATTENDANCE_REWARD_ITEM_ID, 1);
      List<InventorySlotSync> slots = L086_SyncAndKeyIsolationGuard.toInventorySlotSyncs(changes);
      Map<String, Object> guardedOverrides = new LinkedHashMap<>();
      L086_SyncAndKeyIsolationGuard.applyPuzzleInventorySync(guardedOverrides, slots);
      check(
          guardedOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> list
              && list.size() == slots.size()
              && !list.isEmpty(),
          "guard populates STOCK_INVENTORY_SYNC_KEY for 0xA5C7");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyBattlePassSyncPushDecodeAndEmit(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-bp.db");
    int actorId = 8201;
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      BattlePassRewardService.configureSeason(
          dao, BattlePassRewardService.DEFAULT_SEASON, true, 10, 2);
      Packet built =
          BattlePassRewardService.buildSyncBattlePassPush(
              dao, actorId, new BattlePassRewardService.SeasonConfig("S1", 10, 2), 250);
      Map<String, Object> overrides = new LinkedHashMap<>();
      overrides.put(
          BattlePassRewardService.OVERRIDE_SYNC_BP_OPCODE,
          BattlePassRewardService.S2C_SYNC_BATTLE_PASS);
      overrides.put(
          BattlePassRewardService.OVERRIDE_SYNC_BP_PUSH_HEX,
          HexFormat.of().formatHex(built.body()));

      Optional<Packet> decoded = L086_SyncAndKeyIsolationGuard.decodeBattlePassSyncPush(overrides);
      check(decoded.isPresent(), "guard decodes valid syncBattlePassPushHex");
      check(
          decoded.get().opcode() == BattlePassRewardService.S2C_SYNC_BATTLE_PASS,
          "decoded push packet has opcode 0xF95E");
      check(
          Arrays.equals(built.body(), decoded.get().body()),
          "decoded push packet payload matches built 0xF95E bytes");

      check(
          L086_SyncAndKeyIsolationGuard.decodeBattlePassSyncPush(Map.of()).isEmpty(),
          "guard ignores missing syncBattlePassPushHex");
      check(
          L086_SyncAndKeyIsolationGuard.decodeBattlePassSyncPush(
                  Map.of(BattlePassRewardService.OVERRIDE_SYNC_BP_PUSH_HEX, "ABC"))
              .isEmpty(),
          "guard rejects odd-length hex");
      check(
          L086_SyncAndKeyIsolationGuard.decodeBattlePassSyncPush(
                  Map.of(BattlePassRewardService.OVERRIDE_SYNC_BP_PUSH_HEX, "ZZZZ"))
              .isEmpty(),
          "guard rejects non-hex characters");

      List<Packet> offlineSink = new ArrayList<>();
      Session offlineSession = new Session("l086-offline", null, null);
      check(
          !L086_SyncAndKeyIsolationGuard.emitBattlePassSyncPush(
              offlineSession, overrides, offlineSink::add),
          "guard suppresses push when session channel is null");
      check(offlineSink.isEmpty(), "offline sink receives 0 push packets");

      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        List<Packet> onlineSink = new ArrayList<>();
        Session onlineSession = new Session("l086-online", channel, null);
        check(
            L086_SyncAndKeyIsolationGuard.emitBattlePassSyncPush(
                onlineSession, overrides, onlineSink::add),
            "guard emits push when session channel is active");
        check(
            onlineSink.size() == 1
                && onlineSink.get(0).opcode() == BattlePassRewardService.S2C_SYNC_BATTLE_PASS,
            "online sink receives exactly one 0xF95E packet");
      } finally {
        channel.finishAndReleaseAll();
      }
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyLegacyEventRewardLedgerGuard(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-ledger.db");
    int actorId = 8301;
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L086_SyncAndKeyIsolationGuard.ensureLedgerSchemaOutsideTx(dao);
      check(
          scalarInt(
                  db,
                  "SELECT count(*) FROM sqlite_master WHERE type='index' AND name='"
                      + L086_SyncAndKeyIsolationGuard.LEDGER_IDEMPOTENT_INDEX
                      + "'")
              == 1,
          "guard pre-creates unique idempotency index on p12_event_reward_ledger");

      boolean missingSchemaRejected = false;
      try (Connection conn = db.open()) {
        L086_SyncAndKeyIsolationGuard.requireGrantableLedgerInventory(
            conn, actorId, EventRewardLedger.DEFAULT_REWARD_ITEM);
      } catch (BusinessRejectionException expected) {
        missingSchemaRejected = true;
      }
      check(
          missingSchemaRejected,
          "guard rejects missing inventory schema instead of silent LEDGER_ONLY");

      seedStockTables(db, actorId);
      try (Connection conn = db.open()) {
        L086_SyncAndKeyIsolationGuard.requireGrantableLedgerInventory(
            conn, actorId, EventRewardLedger.DEFAULT_REWARD_ITEM);
      }
      check(true, "guard accepts grantable stock inventory schema");

      boolean ledgerOnlyRejected = false;
      try {
        L086_SyncAndKeyIsolationGuard.requireStrictGrantStatus(
            EventRewardLedger.STATUS_LEDGER_ONLY, 0);
      } catch (BusinessRejectionException expected) {
        ledgerOnlyRejected = true;
      }
      check(ledgerOnlyRejected, "guard rejects STATUS_LEDGER_ONLY");
      L086_SyncAndKeyIsolationGuard.requireStrictGrantStatus(EventRewardLedger.STATUS_GRANTED, 1);
      check(true, "guard accepts STATUS_GRANTED with positive qty");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static List<FeatureDb.InventoryChange> giveItemInTx(
      P12WaveStateDao dao, int characterId, String itemId, int count) {
    return dao.runAtomic(
        true,
        conn -> {
          try {
            return RewardInventory.give(conn, characterId, itemId, count);
          } catch (SQLException sqlFailure) {
            throw sqlFailure;
          } catch (Exception failure) {
            throw new IllegalStateException("RewardInventory.give failed in test", failure);
          }
        });
  }

  private static Map<String, Object> callRoulette(
      P12AttendanceRouletteService service, P12WaveStateDao dao, int characterId, int opcode) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean handled = service.handle(dao, characterId, opcode, new Packet(opcode, EMPTY), overrides);
    check(handled, "roulette opcode handled: 0x" + Integer.toHexString(opcode));
    return overrides;
  }

  private static void seedStockTables(Database db, int actorId) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INT, paid_expand_level INT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, "
              + "slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
              + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, "
              + "tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, "
              + "UNIQUE(character_id, tab, slot_index))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, "
              + "MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, "
              + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, UsableInfo_UseEffect TEXT, "
              + "EquipInfo_InitialEnhanceLevel TEXT, EnhanceInfo_InitialEnhanceLevel TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_event_progress("
              + "character_id INTEGER NOT NULL, event_key TEXT NOT NULL, "
              + "progress_value INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY(character_id, event_key))");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES('MATERIAL_TAB',3,'ROLE')");
      st.execute(
          "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES("
              + "1,'Event_Bind_EnhanceStone','MATERIAL_TAB',999,999,'NORMAL',0,'','1','','','')");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES("
              + "2,'Event_Puzzle_Piece','MATERIAL_TAB',999,999,'NORMAL',0,'','1','','','')");
      st.execute(
          "INSERT OR IGNORE INTO account(id,login,cash_point) VALUES("
              + actorId
              + ",'l086_user_"
              + actorId
              + "',0)");
      st.execute(
          "INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,level,gold) VALUES("
              + actorId
              + ","
              + actorId
              + ",0,'L086Hero"
              + actorId
              + "',50,1000)");
    }
  }

  private static void upsertProgress(
      Database db, int characterId, String eventKey, int value, long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at) "
            + "VALUES(?,?,?,?) ON CONFLICT(character_id,event_key) DO UPDATE SET "
            + "progress_value=excluded.progress_value,updated_at=excluded.updated_at";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, eventKey);
      ps.setInt(3, value);
      ps.setLong(4, nowMillis);
      ps.executeUpdate();
    }
  }

  private static int readProgress(Database db, int characterId, String eventKey)
      throws SQLException {
    String sql =
        "SELECT progress_value FROM p12_event_progress WHERE character_id = ? AND event_key = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, eventKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static int itemCount(Database db, int characterId, String itemId) throws SQLException {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND equipped = 0";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int scalarInt(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L086_SyncDropKeyMismatchRaceTest failed: " + label);
    }
  }
}
