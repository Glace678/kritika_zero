/* 【模块职责】验证 L069_AttendanceRouletteFailClosedGuard 在缺库存表、缺角色、缺道具配置与满包时的严格 fail-closed 回滚。
 * 【上游入口与下游输出】在隔离临时 SQLite 库上驱动 P12AttendanceRouletteService(clock, guard)，校验 0 状态漂移与正常发奖契约。
 * 【线程模型与不变量】每个用例独占临时 SQLite 数据库并在 finally 清理；不修改存量生产代码或正式存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后运行 java -ea org.jfzr.redteam.fuzz.L069_AttendanceRouletteFailClosedTest。
 */

package org.jfzr.redteam.fuzz;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12AttendanceRouletteService;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L069_AttendanceRouletteFailClosedGuard;

/** Unit and rollback verification suite for {@link L069_AttendanceRouletteFailClosedGuard}. */
public final class L069_AttendanceRouletteFailClosedTest {
  private static final byte[] EMPTY = new byte[0];
  private static final String REWARD_ITEM = "Event_Bind_EnhanceStone";
  private static int assertions;

  private L069_AttendanceRouletteFailClosedTest() {}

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
    Path tempDir = Files.createTempDirectory("l069-roulette-failclosed-");
    try {
      verifyNoStockDbFailClosed(tempDir);
      verifyMissingItemDbFailClosed(tempDir);
      verifyMissingCharacterFailClosed(tempDir);
      verifyMissingInventoryTableRollsBackGold(tempDir);
      verifyFullInventoryRollbackAndNormalContract(tempDir);
      System.out.println(
          "{\"suite\":\"L069_AttendanceRouletteFailClosedTest\","
              + "\"assertions\":" + assertions + ","
              + "\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }

  private static P12AttendanceRouletteService guardedService(Clock clock) {
    return new P12AttendanceRouletteService(
        clock, L069_AttendanceRouletteFailClosedGuard::grantRewardStrictInTx);
  }

  private static void verifyNoStockDbFailClosed(Path tempDir) throws Exception {
    Path noStockDb = tempDir.resolve("roulette-nostock.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 6, 1), ZoneOffset.UTC);
    P12AttendanceRouletteService service = guardedService(clock);
    int actorId = 9101;
    try (Database db = new Database(noStockDb.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.configureEventWindow(dao, true, 0L, 0L);
      P12AttendanceRouletteService.configureEventWindow(
          dao, P12AttendanceRouletteService.REGULAR_EVENT_ID, true, 0L, 0L);

      Map<String, Object> rouletteOverrides =
          assertOpcodeRejected(
              service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, "noStockDb 0x06D8");
      assertNoSyncOverrides(rouletteOverrides, "noStockDb 0x06D8");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette") == 0,
          "noStockDb rolls back p12_attendance_roulette");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette_reward_log") == 0,
          "noStockDb rolls back p12_attendance_roulette_reward_log");

      Map<String, Object> regularOverrides =
          assertOpcodeRejected(
              service, dao, actorId, P12EventSessionService.OP_EVENT_ATTENDANCE, "noStockDb 0x1724");
      assertNoSyncOverrides(regularOverrides, "noStockDb 0x1724");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette") == 0,
          "noStockDb regular attendance keeps p12_attendance_roulette empty");

      Map<String, Object> info =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_CONTINUOUS_ATTEND);
      Map<String, Object> count =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_COUNT);
      check(intVal(info, "ContinuousAttendCount") == 0, "noStockDb 0x1725 continuous=0");
      check(intVal(info, "AttendRoulettePosition") == 0, "noStockDb 0x1725 position=0");
      check(intVal(count, "AttendCount") == 0, "noStockDb 0x175A count=0");
    } finally {
      deleteDbFiles(noStockDb);
    }
  }

  private static void verifyMissingItemDbFailClosed(Path tempDir) throws Exception {
    Path missingItemDb = tempDir.resolve("roulette-noitem.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 6, 1), ZoneOffset.UTC);
    P12AttendanceRouletteService service = guardedService(clock);
    int actorId = 9102;
    try (Database db = new Database(missingItemDb.toString())) {
      seedStockTables(db, actorId, 999);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("DELETE FROM ItemInfo WHERE Id = '" + REWARD_ITEM + "'");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.configureEventWindow(dao, true, 0L, 0L);

      Map<String, Object> overrides =
          assertOpcodeRejected(
              service,
              dao,
              actorId,
              P12EventSessionService.OP_EVENT_ATTEND_ROULETTE,
              "missingItemDb 0x06D8");
      assertNoSyncOverrides(overrides, "missingItemDb 0x06D8");
      check(
          scalarInt(db, "SELECT gold FROM game_character WHERE id=" + actorId) == 1000,
          "missingItemDb rolls back game_character.gold to 1000");
      check(
          scalarInt(db, "SELECT count(*) FROM character_inventory") == 0,
          "missingItemDb writes 0 inventory rows");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette") == 0,
          "missingItemDb rolls back p12_attendance_roulette");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette_reward_log") == 0,
          "missingItemDb rolls back p12_attendance_roulette_reward_log");
    } finally {
      deleteDbFiles(missingItemDb);
    }
  }

  private static void verifyMissingCharacterFailClosed(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("roulette-nochar.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 6, 1), ZoneOffset.UTC);
    P12AttendanceRouletteService service = guardedService(clock);
    int seededActorId = 9103;
    int missingActorId = 9999;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, seededActorId, 999);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.configureEventWindow(dao, true, 0L, 0L);

      Map<String, Object> overrides =
          assertOpcodeRejected(
              service,
              dao,
              missingActorId,
              P12EventSessionService.OP_EVENT_ATTEND_ROULETTE,
              "missingCharacterDb 0x06D8");
      assertNoSyncOverrides(overrides, "missingCharacterDb 0x06D8");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette") == 0,
          "missingCharacterDb rolls back p12_attendance_roulette");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette_reward_log") == 0,
          "missingCharacterDb rolls back reward log");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyMissingInventoryTableRollsBackGold(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("roulette-noinv.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 6, 1), ZoneOffset.UTC);
    P12AttendanceRouletteService service = guardedService(clock);
    int actorId = 9104;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId, 999);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("DROP TABLE character_inventory");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.configureEventWindow(dao, true, 0L, 0L);

      Map<String, Object> overrides =
          assertOpcodeRejected(
              service,
              dao,
              actorId,
              P12EventSessionService.OP_EVENT_ATTEND_ROULETTE,
              "missingInventoryTableDb 0x06D8");
      assertNoSyncOverrides(overrides, "missingInventoryTableDb 0x06D8");
      check(
          scalarInt(db, "SELECT gold FROM game_character WHERE id=" + actorId) == 1000,
          "missingInventoryTableDb rolls back gold to 1000");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette") == 0,
          "missingInventoryTableDb rolls back p12_attendance_roulette");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette_reward_log") == 0,
          "missingInventoryTableDb rolls back reward log");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyFullInventoryRollbackAndNormalContract(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("roulette-normal-and-full.db");
    MutableClock clock = new MutableClock(LocalDate.of(2026, 6, 1), ZoneOffset.UTC);
    P12AttendanceRouletteService service = guardedService(clock);
    int actorId = 9105;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId, 1);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.configureEventWindow(dao, true, 0L, 0L);

      // Day 1 succeeds under normal stock schema and preserves gold + inventory sync keys.
      Map<String, Object> day1 =
          call(service, dao, actorId, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE);
      P12AttendanceRouletteService.RouletteReward day1Reward =
          P12AttendanceRouletteService.rewardForPosition(1);
      check(intVal(day1, "Result") == P12AttendanceRouletteService.RESULT_OK, "normal day1 ok");
      check(intVal(day1, "AttendRoulettePosition") == 1, "normal day1 pos=1");
      check(Boolean.TRUE.equals(day1.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)), "day1 gold sync");
      check(
          day1.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> slots
              && slots.stream()
                      .filter(P12StockSaveBridge.InventorySlotSync.class::isInstance)
                      .map(P12StockSaveBridge.InventorySlotSync.class::cast)
                      .mapToInt(P12StockSaveBridge.InventorySlotSync::acquiredDelta)
                      .sum()
                  == day1Reward.count(),
          "day1 inventory sync matches reward count");
      int expectedGold = 1000 + (int) day1Reward.gold();
      check(
          scalarInt(db, "SELECT gold FROM game_character WHERE id=" + actorId) == expectedGold,
          "day1 gold credited");
      check(
          scalarInt(
                  db,
                  "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id="
                      + actorId
                      + " AND item_id='"
                      + REWARD_ITEM
                      + "'")
              == day1Reward.count(),
          "day1 item credited");
      check(
          L069_AttendanceRouletteFailClosedGuard.DELIVERY_MODE_STRICT.equals(
              scalarText(db, "SELECT delivery_mode FROM p12_attendance_roulette_reward_log")),
          "day1 ledger delivery_mode=STOCK_INVENTORY_AND_WALLET");

      // Day 2 hits maxPossessionLimit=1 -> RewardInventory.Full -> rolls back gold + state.
      clock.advanceDays(1);
      Map<String, Object> day2Overrides =
          assertOpcodeRejected(
              service,
              dao,
              actorId,
              P12EventSessionService.OP_EVENT_ATTEND_ROULETTE,
              "full inventory day2");
      assertNoSyncOverrides(day2Overrides, "full inventory day2");
      check(
          scalarInt(db, "SELECT gold FROM game_character WHERE id=" + actorId) == expectedGold,
          "full inventory day2 rolls back gold");
      check(
          scalarInt(db, "SELECT total_days FROM p12_attendance_roulette WHERE character_id=" + actorId)
              == 1,
          "full inventory day2 rolls back attendance state");
      check(
          scalarInt(db, "SELECT count(*) FROM p12_attendance_roulette_reward_log") == 1,
          "full inventory day2 rolls back reward ledger");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static Map<String, Object> call(
      P12AttendanceRouletteService service, P12WaveStateDao dao, int characterId, int opcode) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean handled = service.handle(dao, characterId, opcode, new Packet(opcode, EMPTY), overrides);
    check(handled, "opcode handled: 0x" + Integer.toHexString(opcode));
    return overrides;
  }

  private static Map<String, Object> assertOpcodeRejected(
      P12AttendanceRouletteService service,
      P12WaveStateDao dao,
      int actorId,
      int opcode,
      String phase) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean rejected = false;
    try {
      service.handle(dao, actorId, opcode, new Packet(opcode, EMPTY), overrides);
    } catch (BusinessRejectionException expected) {
      rejected = true;
    }
    check(rejected, phase + " throws BusinessRejectionException");
    return overrides;
  }

  private static void assertNoSyncOverrides(Map<String, Object> overrides, String phase) {
    check(
        !overrides.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
        phase + " does not set STOCK_GOLD_SYNC_KEY");
    check(
        !overrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        phase + " does not set STOCK_INVENTORY_SYNC_KEY");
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
              + "VALUES (" + actorId + ", 1, 'RouletteGuardHero', 60, 1000, 0)");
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
          "INSERT INTO ItemInfo VALUES (101, '"
              + REWARD_ITEM
              + "', 'MATERIAL', 99, "
              + maxPossessionLimit
              + ", 'RARE', 100.0)");
    }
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

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L069_AttendanceRouletteFailClosedTest failed: " + label);
    }
  }
}
