/* 【模块职责】验证全部 12 条活动/防流失发奖路由与 P12EventRewardBridge 在缺库存表、缺 ItemInfo 或禁用同步桥时严格 fail-closed 回滚。
 * 【上游入口与下游输出】main 构造隔离临时库驱动 6 个服务与 P12EventRewardBridge，校验非零拒绝码/异常、0 资格账本写入与 0 部分金币入账。
 * 【线程模型与不变量】每组场景独占临时 SQLite 库，结束即清理；P12StockSaveBridge 系统属性在 finally 还原。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 java -ea org.jfzr.feature.P12EventRewardBridgeFailClosedRegression 核验 12 条路由负向回滚。
 */

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

/** Fail-closed negative regression across all 12 C11 reward routes and P12EventRewardBridge. */
public final class P12EventRewardBridgeFailClosedRegression {
  private static final int CHAR_ACTOR = 4001;
  private static final int CHAR_FRIEND = 4002;
  private static final long INITIAL_GOLD = 5_000L;
  private static final long NOW_MS = Instant.parse("2026-07-01T10:00:00Z").toEpochMilli();
  private static final Clock FIXED_CLOCK = Clock.fixed(Instant.ofEpochMilli(NOW_MS), ZoneOffset.UTC);
  private static final byte[] EMPTY = new byte[0];

  private static int assertions;

  private P12EventRewardBridgeFailClosedRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12EventRewardBridgeFailClosedRegression failed: " + label);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static Session makeSession(int characterId, int accountId, String account) {
    Session session = new Session("fc-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.playerSerial(10_000 + characterId);
    session.account(account);
    return session;
  }

  private static void seedBaseSchema(Database db, boolean withInventory, boolean withItemInfo)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
              + "level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL DEFAULT 0, "
              + "dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL DEFAULT '')");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, level, gold, dia) VALUES "
              + "(" + CHAR_ACTOR + ", 401, 'FailActor', 60, " + INITIAL_GOLD + ", 0), "
              + "(" + CHAR_FRIEND + ", 402, 'FailFriend', 60, " + INITIAL_GOLD + ", 0)");
      if (withInventory) {
        st.execute(
            "CREATE TABLE character_inventory("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
                + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
                + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
                + "tab INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
                + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, "
                + "equipped INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, "
                + "durability REAL NOT NULL DEFAULT 100, grade TEXT NOT NULL DEFAULT 'NORMAL', "
                + "option_choice TEXT NOT NULL DEFAULT '')");
      }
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
      if (withItemInfo) {
        st.execute(
            "INSERT INTO ItemInfo VALUES "
                + "(101, 'Event_Bind_EnhanceStone', 'MATERIAL', 99, 99, 'RARE', 100.0), "
                + "(102, 'Event_OnTime_Box', 'MATERIAL', 99, 99, 'RARE', 100.0), "
                + "(103, 'P12_Bingo_Stack_Reward_1', 'MATERIAL', 99, 99, 'RARE', 100.0)");
      }
    }
  }

  private static void configureEvents(Database db, P12WaveStateDao dao) throws Exception {
    P12AttendanceRouletteService.configureEventWindow(dao, true, 0L, 0L);
    P12AttendanceRouletteService.configureEventWindow(
        dao, P12AttendanceRouletteService.REGULAR_EVENT_ID, true, 0L, 0L);
    P12EventConfigStore.configureWindow(dao, "evt_ontime", true, 0L, 0L);
    P12EventConfigStore.configureWindow(dao, "evt_period", true, 0L, 0L);
    P12EventConfigStore.configureWindow(dao, "evt_keep", true, 0L, 0L);
    P12OnTimeAndPeriodEventService.configureReward(dao, "evt_ontime", 0, "Event_OnTime_Box", 1, 500L, 0);
    P12OnTimeAndPeriodEventService.configureReward(dao, "evt_period", 0, "Event_OnTime_Box", 1, 500L, 0);
    P12OnTimeAndPeriodEventService.configureReward(dao, "evt_keep", 0, "Event_OnTime_Box", 1, 500L, 0);
    P12EventConfigStore.configureWindow(dao, P12SocialActivityEventService.EVENT_KEY_PARKING_VILLAGE, true, 0L, 0L);
    P12EventConfigStore.configureWindow(dao, P12SocialActivityEventService.EVENT_KEY_RECOMMEND_FRIEND, true, 0L, 0L);
    P12EventConfigStore.configureWindow(dao, P12ConfiguredEventService.PRESENT_READY_EVENT_KEY, true, 0L, 0L);
    P12EventConfigStore.configureWindow(dao, P12ConfiguredEventService.SCHOOL_DEFAULT_KEY, true, 0L, 0L);
    P12EventConfigStore.configureWindow(dao, "school:Campus", true, 0L, 0L);
    P12EventConfigStore.configureWindow(dao, P12PreventLeavingTimeAttackService.EVENT_KEY_PREVENT_LEAVING, true, 0L, 0L);
    P12PreventLeavingTimeAttackService.markReady(dao, CHAR_ACTOR, 3_600_000L, NOW_MS);
    P12BingoEventService.ensureSchema(db);
    P12BingoEventService.registerEventWindow(dao, "EVT_BINGO_FC", true, 0L, 0L);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO p12_bingo_board("
              + "character_id, event_id, board_number, opened_mask, claimed_line_mask, "
              + "stack_reward_mask, reset_count, updated_at) "
              + "VALUES (" + CHAR_ACTOR + ", 'EVT_BINGO_FC', 1, 31, 1, 0, 0, " + NOW_MS + ")");
    }
    P12OnTimeAndPeriodEventService ontime = new P12OnTimeAndPeriodEventService(FIXED_CLOCK);
    Map<String, Object> startOut = new LinkedHashMap<>();
    ontime.handle(
        dao,
        CHAR_ACTOR,
        P12OnTimeAndPeriodEventService.OP_START_KEEP_CONNECTION_EVENT,
        new Packet(
            P12OnTimeAndPeriodEventService.OP_START_KEEP_CONNECTION_EVENT,
            RoleListBuilder.wstr("evt_keep")),
        startOut);
    check(Integer.valueOf(0).equals(startOut.get("Result")), "setup keep_conn started");
  }

  private static void assertThrowsRejection(String label, Runnable action) {
    boolean rejected = false;
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      rejected = true;
    }
    check(rejected, label + " throws BusinessRejectionException");
  }

  private static void verifyAll12RoutesFailClosed(
      Path dbPath, String scenario, boolean withInventory, boolean withItemInfo, boolean bridgeEnabled)
      throws Exception {
    String prevFlag = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, withInventory, withItemInfo);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      configureEvents(db, dao);
      if (!bridgeEnabled) {
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
      }
      Session actor = makeSession(CHAR_ACTOR, 401, "FailActor");

      // 1 & 2: 0x06D8 and 0x4D29
      P12AttendanceRouletteService roulette = new P12AttendanceRouletteService(FIXED_CLOCK);
      assertThrowsRejection(
          scenario + " 0x06D8",
          () ->
              roulette.handle(
                  dao,
                  CHAR_ACTOR,
                  P12EventSessionService.OP_EVENT_ATTEND_ROULETTE,
                  new Packet(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, EMPTY),
                  new LinkedHashMap<>()));
      assertThrowsRejection(
          scenario + " 0x4D29",
          () ->
              roulette.handle(
                  dao,
                  CHAR_ACTOR,
                  P12EventSessionService.OP_EVENT_ATTENDANCE,
                  new Packet(P12EventSessionService.OP_EVENT_ATTENDANCE, EMPTY),
                  new LinkedHashMap<>()));

      // 3, 4, 5: 0x0AC7, 0x566E, 0xD55C
      P12OnTimeAndPeriodEventService ontime = new P12OnTimeAndPeriodEventService(FIXED_CLOCK);
      verifyOnTimeRejected(ontime, dao, P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD, "evt_ontime", scenario + " 0x0AC7");
      verifyOnTimeRejected(ontime, dao, P12OnTimeAndPeriodEventService.OP_REQUEST_PERIOD_EVENTS_REWARD, "evt_period", scenario + " 0x566E");
      verifyOnTimeRejected(ontime, dao, P12OnTimeAndPeriodEventService.OP_END_KEEP_CONNECTION_EVENT, "evt_keep", scenario + " 0xD55C");

      // 6 & 7: 0x1B0B and 0x6326
      assertThrowsRejection(
          scenario + " 0x1B0B",
          () ->
              P12SocialActivityEventService.handleParkingVillage(
                  dao,
                  CHAR_ACTOR,
                  new Packet(P12EventSessionService.OP_EVENT_PARKING_VILLAGE, EMPTY),
                  new LinkedHashMap<>(),
                  NOW_MS));
      assertThrowsRejection(
          scenario + " 0x6326",
          () ->
              P12SocialActivityEventService.handleRecommendFriend(
                  dao,
                  CHAR_ACTOR,
                  new Packet(
                      P12EventSessionService.OP_EVENT_RECOMMEND_FRIEND,
                      RoleListBuilder.wstr("FailFriend")),
                  new LinkedHashMap<>(),
                  NOW_MS));

      // 8, 9, 10: 0x1E9B, 0xD634, 0x8E56
      P12ConfiguredEventService configured = new P12ConfiguredEventService(FIXED_CLOCK);
      assertThrowsRejection(
          scenario + " 0x1E9B",
          () ->
              configured.handlePresentReady(
                  dao,
                  CHAR_ACTOR,
                  new Packet(
                      P12EventSessionService.OP_EVENT_PRESENT_READY,
                      new PacketWriter().u64(CHAR_FRIEND).u32(1).toByteArray()),
                  new LinkedHashMap<>()));
      assertThrowsRejection(
          scenario + " 0xD634",
          () ->
              configured.handleSchoolAttendance(
                  dao,
                  CHAR_ACTOR,
                  actor,
                  new Packet(P12EventSessionService.OP_SCHOOL_ATTENDANCE_V1, EMPTY),
                  new LinkedHashMap<>()));
      assertThrowsRejection(
          scenario + " 0x8E56",
          () ->
              configured.handleSchoolAttendance(
                  dao,
                  CHAR_ACTOR,
                  actor,
                  new Packet(
                      P12EventSessionService.OP_SCHOOL_ATTENDANCE_V2,
                      RoleListBuilder.wstr("Campus")),
                  new LinkedHashMap<>()));

      // 11: 0x20C3
      byte[] stackBody =
          new PacketWriter().bytes(RoleListBuilder.wstr("EVT_BINGO_FC")).u32(1).toByteArray();
      assertThrowsRejection(
          scenario + " 0x20C3",
          () ->
              P12BingoEventService.handle(
                  dao,
                  CHAR_ACTOR,
                  P12EventSessionService.OP_EVENT_BINGO_STACK_REWARD,
                  stackBody,
                  new LinkedHashMap<>()));

      // 12: 0x15A9
      assertThrowsRejection(
          scenario + " 0x15A9",
          () ->
              P12PreventLeavingTimeAttackService.handle(
                  dao,
                  CHAR_ACTOR,
                  actor,
                  new Packet(P12EventSessionService.OP_PREVENT_LEAVING_REWARD, EMPTY),
                  new LinkedHashMap<>(),
                  NOW_MS));

      // Direct P12EventRewardBridge.grantRewardItemInTx
      assertThrowsRejection(
          scenario + " P12EventRewardBridge.grantRewardItemInTx",
          () ->
              dao.runAtomic(
                  true,
                  conn ->
                      P12EventRewardBridge.grantRewardItemInTx(
                          conn, CHAR_ACTOR, "Event_Bind_EnhanceStone", 1, null, "full")));

      assertZeroMutationAndNoPartialGold(db, scenario);
    } finally {
      if (prevFlag == null) {
        System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
      } else {
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevFlag);
      }
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    }
  }

  private static void verifyOnTimeRejected(
      P12OnTimeAndPeriodEventService service,
      P12WaveStateDao dao,
      int opcode,
      String eventKey,
      String label) {
    Map<String, Object> out = new LinkedHashMap<>();
    service.handle(dao, CHAR_ACTOR, opcode, new Packet(opcode, RoleListBuilder.wstr(eventKey)), out);
    check(
        out.get("Result") instanceof Number n && n.intValue() != 0,
        label + " returns non-zero Result");
  }

  private static void assertZeroMutationAndNoPartialGold(Database db, String scenario)
      throws Exception {
    check(
        queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ACTOR) == INITIAL_GOLD,
        scenario + " actor gold unchanged");
    check(
        queryLong(db, "SELECT count(*) FROM p12_event_period_claim") == 0,
        scenario + " p12_event_period_claim count=0");
    check(
        queryLong(db, "SELECT count(*) FROM p12_attendance_roulette") == 0,
        scenario + " p12_attendance_roulette count=0");
    check(
        queryLong(db, "SELECT count(*) FROM p12_attendance_roulette_reward_log") == 0,
        scenario + " p12_attendance_roulette_reward_log count=0");
    check(
        queryLong(db, "SELECT count(*) FROM p12_event_reward_ledger") == 0,
        scenario + " p12_event_reward_ledger count=0");
    check(
        queryLong(db, "SELECT count(*) FROM p14_school_attendance") == 0,
        scenario + " p14_school_attendance count=0");
    check(
        queryLong(db, "SELECT count(*) FROM p12_parking_village_claim") == 0,
        scenario + " p12_parking_village_claim count=0");
    check(
        queryLong(db, "SELECT count(*) FROM p12_recommend_friend") == 0,
        scenario + " p12_recommend_friend count=0");
    check(
        queryLong(
                db,
                "SELECT stack_reward_mask FROM p12_bingo_board WHERE character_id="
                    + CHAR_ACTOR
                    + " AND event_id='EVT_BINGO_FC'")
            == 0,
        scenario + " p12_bingo_board.stack_reward_mask=0");
    check(
        queryLong(db, "SELECT count(*) FROM p12_bingo_reward_ledger") == 0,
        scenario + " p12_bingo_reward_ledger count=0");
    check(
        queryLong(
                db,
                "SELECT count(*) FROM p12_prevent_leaving_time_attack "
                    + "WHERE character_id=" + CHAR_ACTOR + " AND state='CLAIMED'")
            == 0,
        scenario + " p12_prevent_leaving_time_attack not CLAIMED");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-reward-failclosed-");
    try {
      verifyAll12RoutesFailClosed(
          tempDir.resolve("missing-inventory.db"), "missing_inventory", false, true, true);
      verifyAll12RoutesFailClosed(
          tempDir.resolve("missing-iteminfo.db"), "missing_iteminfo", true, false, true);
      verifyAll12RoutesFailClosed(
          tempDir.resolve("bridge-disabled.db"), "bridge_disabled", true, true, false);
      System.out.println(
          "{\"p12EventRewardBridgeFailClosedAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }
}
