/* 【模块职责】端到端回归 C11 接入的 9 条 EventSystem 路由正常路径、去重、前置校验与原生协议回包。
 * 【上游入口与下游输出】在隔离临时 SQLite 库驱动 P12WaveRouter/P12WaveHandlers 与各子系统服务，校验库表与线包。
 * 【线程模型与不变量】所有用例独占临时库并在退出前关闭批引擎及删除临时文件，不访问正式玩家存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后执行 java -ea org.jfzr.feature.P12C11EventRoutesRegression。
 */

package org.jfzr.feature;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

/** End-to-end regression for all 9 newly wired P12 EventSystem routes. */
public final class P12C11EventRoutesRegression {
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private static final byte[] EMPTY = new byte[0];
  private static final int CHAR_HERO = 8101;
  private static final int CHAR_HERO_ALT = 8102;
  private static final int CHAR_FRIEND = 8103;
  private static final int CHAR_TOP = 8104;
  private static int assertions;

  private P12C11EventRoutesRegression() {}

  private static final class MutableClock extends Clock {
    private Instant now;

    private MutableClock(Instant initial) {
      this.now = initial;
    }

    private void set(Instant next) {
      this.now = next;
    }

    @Override
    public ZoneId getZone() {
      return SHANGHAI;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-c11-");
    Path dbPath = tempDir.resolve("c11-events.db");
    try (Database database = new Database(dbPath.toString())) {
      try {
        seedWorld(database);
        verifyAttendance0x4D29(database);
        verifyPuzzleAttendance0xA5C7(database);
        verifyGenericMinigame0xBFD4And0x3458(database);
        verifyBuildingReward0xBF01(database);
        verifyRewardClaimLegacyMigration();
        verifyPowerRanking0xD347(database);
        verifyLevelReserve0x69A9(database);
        verifyParkingVillage0x1B0B(database);
        verifyRecommendFriend0x6326(database);
        System.out.println("{\"p12C11EventRoutesAssertions\":" + assertions + ",\"status\":\"PASS\"}");
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12C11EventRoutesRegression failed: " + label);
    }
  }

  private static Session makeSession(int characterId, long accountId, String account) {
    Session session = new Session("c11-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account(account);
    session.playerSerial(60_000 + characterId);
    return session;
  }

  private static void seedWorld(Database database) throws Exception {
    database.applySchema();
    try (Connection conn = database.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO account(id, login) VALUES "
              + "(2001, 'HeroAcc'), (2002, 'FriendAcc'), (2003, 'TopAcc')");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, level, exp, gold) VALUES "
              + "(8101, 2001, 0, 'HeroMain', 60, 5000, 100000), "
              + "(8102, 2001, 1, 'HeroAlt', 45, 2000, 50000), "
              + "(8103, 2002, 0, 'BestBuddy', 55, 3000, 50000), "
              + "(8104, 2003, 0, 'ServerKing', 70, 99999, 50000)");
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
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 24, 0)");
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
              + "(102, 'Event_Puzzle_Piece', 'MATERIAL', 999, 0, 'NORMAL', 100.0)");
    }
  }

  private static void verifyAttendance0x4D29(Database database) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(database);
    Instant beforeCut = ZonedDateTime.of(2026, 6, 10, 5, 55, 0, 0, SHANGHAI).toInstant();
    Instant afterCut = ZonedDateTime.of(2026, 6, 10, 6, 5, 0, 0, SHANGHAI).toInstant();
    MutableClock clock = new MutableClock(beforeCut);
    P12AttendanceRouletteService service = new P12AttendanceRouletteService(clock);

    Map<String, Object> inactiveOverrides = new LinkedHashMap<>();
    boolean inactiveRejected = false;
    try {
      service.handle(
          dao, CHAR_HERO, P12EventSessionService.OP_EVENT_ATTENDANCE,
          new Packet(P12EventSessionService.OP_EVENT_ATTENDANCE, EMPTY), inactiveOverrides);
    } catch (P12WaveStateDao.BusinessRejectionException expected) {
      inactiveRejected = true;
    }
    check(inactiveRejected, "0x4D29 rejected when event window unconfigured");
    check(
        !inactiveOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "0x4D29 inactive does not set STOCK_INVENTORY_SYNC_KEY");
    check(
        !inactiveOverrides.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
        "0x4D29 inactive does not set STOCK_GOLD_SYNC_KEY");

    P12AttendanceRouletteService.configureEventWindow(
        dao, P12AttendanceRouletteService.REGULAR_EVENT_ID, true, 0L, 0L);
    P12AttendanceRouletteService.configureEventWindow(dao, "EVT_JUNE", true, 0L, 0L);

    long goldBefore = readGold(database, CHAR_HERO);
    int itemsBefore = readItemCount(database, CHAR_HERO, "Event_Bind_EnhanceStone");
    Map<String, Object> first = new LinkedHashMap<>();
    check(
        service.handle(
            dao, CHAR_HERO, P12EventSessionService.OP_EVENT_ATTENDANCE,
            new Packet(P12EventSessionService.OP_EVENT_ATTENDANCE, EMPTY), first),
        "0x4D29 handled");
    check(intVal(first, "Result") == 0, "0x4D29 first claim Result=0");
    check(Boolean.TRUE.equals(first.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)), "0x4D29 gold sync");
    check(
        totalAcquiredDelta(first) == P12AttendanceRouletteService.rewardForPosition(1).count(),
        "0x4D29 first claim sets non-empty STOCK_INVENTORY_SYNC_KEY");
    check(
        !first.containsKey(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY),
        "0x4D29 does not set duplicate STOCK_ITEMS_SYNC_KEY");
    check(readGold(database, CHAR_HERO) > goldBefore, "0x4D29 granted gold");
    check(readItemCount(database, CHAR_HERO, "Event_Bind_EnhanceStone") > itemsBefore, "0x4D29 granted item");

    Map<String, Object> dupOverrides = new LinkedHashMap<>();
    boolean dupRejected = false;
    try {
      service.handle(
          dao, CHAR_HERO, P12EventSessionService.OP_EVENT_ATTENDANCE,
          new Packet(P12EventSessionService.OP_EVENT_ATTENDANCE, EMPTY), dupOverrides);
    } catch (P12WaveStateDao.BusinessRejectionException expected) {
      dupRejected = true;
    }
    check(dupRejected, "0x4D29 same-day duplicate rejected");
    check(
        !dupOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "0x4D29 duplicate does not set STOCK_INVENTORY_SYNC_KEY");
    check(
        !dupOverrides.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
        "0x4D29 duplicate does not set STOCK_GOLD_SYNC_KEY");

    clock.set(afterCut);
    Map<String, Object> nextDay = new LinkedHashMap<>();
    service.handle(
        dao, CHAR_HERO, P12EventSessionService.OP_EVENT_ATTENDANCE,
        new Packet(P12EventSessionService.OP_EVENT_ATTENDANCE, EMPTY), nextDay);
    check(intVal(nextDay, "Result") == 0, "0x4D29 after 06:00 CST rollover succeeds");
    check(totalAcquiredDelta(nextDay) > 0, "0x4D29 next-day claim sets STOCK_INVENTORY_SYNC_KEY");

    // Also verify live P12WaveHandlers route registration for 0x4D29.
    Session hero = makeSession(CHAR_HERO, 2001L, "HeroAcc");
    Map<String, Object> liveOverrides = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_ATTENDANCE),
        new Packet(P12EventSessionService.OP_EVENT_ATTENDANCE, RoleListBuilder.wstr("EVT_JUNE")));
    check(intVal(liveOverrides, "Result") == 0, "0x4D29 via P12WaveHandlers Result=0");
    check(totalAcquiredDelta(liveOverrides) > 0, "0x4D29 via P12WaveHandlers sets STOCK_INVENTORY_SYNC_KEY");
    check(
        !liveOverrides.containsKey(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY),
        "0x4D29 via P12WaveHandlers does not set duplicate STOCK_ITEMS_SYNC_KEY");
  }

  private static void verifyPuzzleAttendance0xA5C7(Database database) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(database);
    Session hero = makeSession(CHAR_HERO, 2001L, "HeroAcc");
    byte[] eventBody = RoleListBuilder.wstr("PUZZLE_C11");

    Map<String, Object> inactive = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE),
        new Packet(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE, eventBody));
    check(intVal(inactive, "Result") == 1, "0xA5C7 rejected when inactive");
    check(
        !inactive.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "0xA5C7 inactive does not set STOCK_INVENTORY_SYNC_KEY");

    P12EventConfigStore.configureWindow(dao, "PUZZLE_C11", true, 0L, 0L);
    int piecesBefore = readItemCount(database, CHAR_HERO, P12PuzzleEventService.ATTENDANCE_REWARD_ITEM_ID);
    Map<String, Object> first = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE),
        new Packet(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE, eventBody));
    check(intVal(first, "Result") == 0, "0xA5C7 active claim Result=0");
    check(totalAcquiredDelta(first) == 1, "0xA5C7 active claim sets STOCK_INVENTORY_SYNC_KEY delta=1");
    check(
        !first.containsKey(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY),
        "0xA5C7 does not set duplicate STOCK_ITEMS_SYNC_KEY");
    check(
        readItemCount(database, CHAR_HERO, P12PuzzleEventService.ATTENDANCE_REWARD_ITEM_ID) == piecesBefore + 1,
        "0xA5C7 granted Event_Puzzle_Piece");

    Map<String, Object> dup = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE),
        new Packet(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE, eventBody));
    check(intVal(dup, "Result") == 1, "0xA5C7 same-day duplicate rejected");
    check(
        !dup.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "0xA5C7 duplicate does not set STOCK_INVENTORY_SYNC_KEY");

    long nextDayMs = ZonedDateTime.now(SHANGHAI).plusDays(1).withHour(7).toInstant().toEpochMilli();
    Map<String, Object> nextDay = new LinkedHashMap<>();
    P12PuzzleEventService.handleActivePuzzleAttendance(
        dao, CHAR_HERO, new Packet(P12EventSessionService.OP_EVENT_PUZZLE_ATTENDANCE, eventBody),
        nextDay, nextDayMs);
    check(intVal(nextDay, "Result") == 0, "0xA5C7 next 06:00 CST day succeeds");
    check(totalAcquiredDelta(nextDay) == 1, "0xA5C7 next-day claim sets STOCK_INVENTORY_SYNC_KEY delta=1");
  }

  private static void verifyGenericMinigame0xBFD4And0x3458(Database database) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(database);
    Session hero = makeSession(CHAR_HERO, 2001L, "HeroAcc");
    P12EventConfigStore.configureWindow(
        dao, P12MinigameEventService.EVENT_KEY_GENERIC_MINIGAME, true, 0L, 0L);

    Map<String, Object> noPlayReward = dispatchReply(
        database, hero, P12EventSessionService.OP_EVENT_MINIGAME_REWARD, u32Body(500));
    check(intVal(noPlayReward, "Result") == 1, "0x3458 rejected without prior 0xBFD4 play");

    long goldBeforePlay = readGold(database, CHAR_HERO);
    Map<String, Object> play = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_MINIGAME_PLAY),
        new Packet(P12EventSessionService.OP_EVENT_MINIGAME_PLAY, u32Body(1)));
    check(intVal(play, "Result") == 0, "0xBFD4 play Result=0");
    check(
        readGold(database, CHAR_HERO) == goldBeforePlay - P12MinigameEventService.GENERIC_GOLD_COST,
        "0xBFD4 without ticket deducted GENERIC_GOLD_COST");
    check(
        Boolean.TRUE.equals(play.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "0xBFD4 gold deduction sets STOCK_GOLD_SYNC_KEY");
    check(
        !play.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "0xBFD4 does not set STOCK_INVENTORY_SYNC_KEY");

    Map<String, Object> doublePlay = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_MINIGAME_PLAY),
        new Packet(P12EventSessionService.OP_EVENT_MINIGAME_PLAY, u32Body(1)));
    check(intVal(doublePlay, "Result") == 1, "0xBFD4 rejects overlapping active session");
    check(
        !doublePlay.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
        "0xBFD4 rejected overlapping session does not set STOCK_GOLD_SYNC_KEY");

    long goldBefore = readGold(database, CHAR_HERO);
    int itemsBefore = readItemCount(database, CHAR_HERO, P12MinigameEventService.REWARD_ITEM_GENERIC);
    Map<String, Object> rewardOverrides = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_MINIGAME_REWARD),
        new Packet(P12EventSessionService.OP_EVENT_MINIGAME_REWARD, u32Body(800)));
    check(intVal(rewardOverrides, "Result") == 0, "0x3458 reward Result=0");
    check(
        Boolean.TRUE.equals(rewardOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "0x3458 sets STOCK_GOLD_SYNC_KEY");
    check(
        rewardOverrides.get(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY) instanceof List<?> list && !list.isEmpty(),
        "0x3458 sets STOCK_ITEMS_SYNC_KEY");
    check(
        readGold(database, CHAR_HERO) == goldBefore + P12MinigameEventService.GENERIC_GOLD_REWARD,
        "0x3458 granted gold");
    check(
        readItemCount(database, CHAR_HERO, P12MinigameEventService.REWARD_ITEM_GENERIC) == itemsBefore + 1,
        "0x3458 granted item");
    check(
        !P12MinigameEventService.loadState(dao, CHAR_HERO, P12MinigameEventService.GAME_GENERIC)
            .activeSession(),
        "0x3458 round 1 resets active_session=0");

    // Round 2: ticket-funded 0xBFD4 play does not set gold sync, and 0x3458 succeeds with claim_seq=2.
    grantEventProgress(database, CHAR_HERO, P12MinigameEventService.TICKET_GENERIC, 1);
    long goldBeforeTicketPlay = readGold(database, CHAR_HERO);
    Map<String, Object> play2 = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_MINIGAME_PLAY),
        new Packet(P12EventSessionService.OP_EVENT_MINIGAME_PLAY, u32Body(1)));
    check(intVal(play2, "Result") == 0, "0xBFD4 second play with ticket succeeds");
    check(
        readGold(database, CHAR_HERO) == goldBeforeTicketPlay,
        "0xBFD4 with ticket does not deduct gold");
    check(
        !play2.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
        "0xBFD4 with ticket does not set STOCK_GOLD_SYNC_KEY");
    check(
        !play2.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "0xBFD4 with ticket does not set STOCK_INVENTORY_SYNC_KEY");

    int itemsBeforeR2 = readItemCount(database, CHAR_HERO, P12MinigameEventService.REWARD_ITEM_GENERIC);
    Map<String, Object> reward2 = dispatchReply(
        database, hero, P12EventSessionService.OP_EVENT_MINIGAME_REWARD, u32Body(900));
    check(intVal(reward2, "Result") == 0, "0x3458 round 2 reward succeeds");
    check(
        readGold(database, CHAR_HERO) == goldBeforeTicketPlay + P12MinigameEventService.GENERIC_GOLD_REWARD,
        "0x3458 round 2 granted gold");
    check(
        readItemCount(database, CHAR_HERO, P12MinigameEventService.REWARD_ITEM_GENERIC) == itemsBeforeR2 + 1,
        "0x3458 round 2 granted item");
    check(
        !P12MinigameEventService.loadState(dao, CHAR_HERO, P12MinigameEventService.GAME_GENERIC)
            .activeSession(),
        "0x3458 round 2 resets active_session=0");

    Map<String, Object> duplicateUnstarted = dispatchReply(
        database, hero, P12EventSessionService.OP_EVENT_MINIGAME_REWARD, u32Body(900));
    check(intVal(duplicateUnstarted, "Result") == 1, "0x3458 without active session rejected");

    // Rounds 3..5: gold-funded 0xBFD4 -> 0x3458 all succeed and reset active_session=0.
    for (int round = 3; round <= P12MinigameEventService.GENERIC_DAILY_LIMIT; round++) {
      long roundGoldBefore = readGold(database, CHAR_HERO);
      int roundItemsBefore = readItemCount(database, CHAR_HERO, P12MinigameEventService.REWARD_ITEM_GENERIC);
      Map<String, Object> roundPlay = dispatchReply(
          database, hero, P12EventSessionService.OP_EVENT_MINIGAME_PLAY, u32Body(1));
      check(intVal(roundPlay, "Result") == 0, "0xBFD4 round " + round + " succeeds");
      check(
          readGold(database, CHAR_HERO) == roundGoldBefore - P12MinigameEventService.GENERIC_GOLD_COST,
          "0xBFD4 round " + round + " deducted gold");

      Map<String, Object> roundReward = dispatchReply(
          database, hero, P12EventSessionService.OP_EVENT_MINIGAME_REWARD, u32Body(700 + round * 10));
      check(intVal(roundReward, "Result") == 0, "0x3458 round " + round + " succeeds");
      check(
          readGold(database, CHAR_HERO)
              == roundGoldBefore
                  - P12MinigameEventService.GENERIC_GOLD_COST
                  + P12MinigameEventService.GENERIC_GOLD_REWARD,
          "0x3458 round " + round + " granted gold");
      check(
          readItemCount(database, CHAR_HERO, P12MinigameEventService.REWARD_ITEM_GENERIC)
              == roundItemsBefore + 1,
          "0x3458 round " + round + " granted item");
      check(
          !P12MinigameEventService.loadState(dao, CHAR_HERO, P12MinigameEventService.GAME_GENERIC)
              .activeSession(),
          "0x3458 round " + round + " resets active_session=0");
    }

    List<Integer> claimSeqs = readClaimSeqs(database, CHAR_HERO, P12MinigameEventService.GAME_GENERIC);
    check(claimSeqs.equals(List.of(1, 2, 3, 4, 5)), "p12_minigame_reward_claim recorded claim_seq 1..5");

    // Round 6: rejected before charging gold.
    long goldBeforeRound6 = readGold(database, CHAR_HERO);
    Map<String, Object> round6Play = dispatchReply(
        database, hero, P12EventSessionService.OP_EVENT_MINIGAME_PLAY, u32Body(1));
    check(intVal(round6Play, "Result") == 1, "0xBFD4 round 6 rejected at daily limit");
    check(readGold(database, CHAR_HERO) == goldBeforeRound6, "0xBFD4 round 6 does not deduct gold");
    check(
        !P12MinigameEventService.loadState(dao, CHAR_HERO, P12MinigameEventService.GAME_GENERIC)
            .activeSession(),
        "0xBFD4 round 6 keeps active_session=0");
  }

  private static void verifyBuildingReward0xBF01(Database database) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(database);
    Session hero = makeSession(CHAR_HERO, 2001L, "HeroAcc");
    P12EventConfigStore.configureWindow(
        dao, P12MinigameEventService.EVENT_KEY_BUILDING, true, 0L, 0L);

    Map<String, Object> noBuild = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_BUILDING_REWARD),
        new Packet(P12EventSessionService.OP_EVENT_BUILDING_REWARD, EMPTY));
    check(intVal(noBuild, "Result") == 1, "0xBF01 rejected without prior 0xA3D1 building record");

    Map<String, Object> build = dispatchReply(
        database, hero, P12EventSessionService.OP_EVENT_BUILDING, u32Body(2));
    check(intVal(build, "Result") == 0 && intVal(build, "BuildingFloorCount") == 2, "0xA3D1 built 2 floors");

    Map<String, Object> unmetFloor = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_BUILDING_REWARD),
        new Packet(P12EventSessionService.OP_EVENT_BUILDING_REWARD, u32Body(5)));
    check(intVal(unmetFloor, "Result") == 1, "0xBF01 rejected when floor requirement not met");

    long goldBefore = readGold(database, CHAR_HERO);
    int itemsBefore = readItemCount(database, CHAR_HERO, P12MinigameEventService.REWARD_ITEM_BUILDING);
    Map<String, Object> reward = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_BUILDING_REWARD),
        new Packet(P12EventSessionService.OP_EVENT_BUILDING_REWARD, u32Body(2)));
    check(intVal(reward, "Result") == 0, "0xBF01 reward Result=0");
    check(Boolean.TRUE.equals(reward.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)), "0xBF01 gold sync");
    check(
        reward.get(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY) instanceof List<?> list && !list.isEmpty(),
        "0xBF01 item sync");
    check(
        readGold(database, CHAR_HERO) == goldBefore + P12MinigameEventService.BUILDING_EVENT_BONUS_GOLD,
        "0xBF01 granted gold");
    check(
        readItemCount(database, CHAR_HERO, P12MinigameEventService.REWARD_ITEM_BUILDING) == itemsBefore + 1,
        "0xBF01 granted item");

    Map<String, Object> dup = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_BUILDING_REWARD),
        new Packet(P12EventSessionService.OP_EVENT_BUILDING_REWARD, EMPTY));
    check(intVal(dup, "Result") == 1, "0xBF01 same-day duplicate rejected");

    // Next business day (after 06:00 CST): 0xBF01 without same-day 0xA3D1 must be rejected.
    long nextDayMs = ZonedDateTime.now(SHANGHAI).plusDays(1).withHour(7).toInstant().toEpochMilli();
    long goldBeforeNextDayNoBuild = readGold(database, CHAR_HERO);
    int itemsBeforeNextDayNoBuild =
        readItemCount(database, CHAR_HERO, P12MinigameEventService.REWARD_ITEM_BUILDING);
    boolean nextDayNoBuildRejected = false;
    try {
      P12MinigameEventService.handleBuildingEventReward(
          dao,
          CHAR_HERO,
          new Packet(P12EventSessionService.OP_EVENT_BUILDING_REWARD, EMPTY),
          new LinkedHashMap<>(),
          nextDayMs);
    } catch (P12WaveStateDao.BusinessRejectionException expected) {
      nextDayNoBuildRejected = true;
    }
    check(nextDayNoBuildRejected, "0xBF01 next-day without 0xA3D1 rejected");
    check(
        readGold(database, CHAR_HERO) == goldBeforeNextDayNoBuild,
        "0xBF01 next-day without 0xA3D1 grants zero gold");
    check(
        readItemCount(database, CHAR_HERO, P12MinigameEventService.REWARD_ITEM_BUILDING)
            == itemsBeforeNextDayNoBuild,
        "0xBF01 next-day without 0xA3D1 grants zero items");

    // Next business day: after participating via 0xA3D1, 0xBF01 succeeds once and rejects duplicate.
    Map<String, Object> nextDayBuild = new LinkedHashMap<>();
    P12MinigameEventService.handleBuilding(
        dao,
        CHAR_HERO,
        new Packet(P12EventSessionService.OP_EVENT_BUILDING, u32Body(1)),
        nextDayBuild,
        nextDayMs);
    check(intVal(nextDayBuild, "Result") == 0, "0xA3D1 next-day build succeeds");

    long goldBeforeNextDayReward = readGold(database, CHAR_HERO);
    int itemsBeforeNextDayReward =
        readItemCount(database, CHAR_HERO, P12MinigameEventService.REWARD_ITEM_BUILDING);
    Map<String, Object> nextDayReward = new LinkedHashMap<>();
    P12MinigameEventService.handleBuildingEventReward(
        dao,
        CHAR_HERO,
        new Packet(P12EventSessionService.OP_EVENT_BUILDING_REWARD, EMPTY),
        nextDayReward,
        nextDayMs);
    check(intVal(nextDayReward, "Result") == 0, "0xBF01 next-day after 0xA3D1 succeeds");
    check(
        readGold(database, CHAR_HERO)
            == goldBeforeNextDayReward + P12MinigameEventService.BUILDING_EVENT_BONUS_GOLD,
        "0xBF01 next-day granted 700 gold");
    check(
        readItemCount(database, CHAR_HERO, P12MinigameEventService.REWARD_ITEM_BUILDING)
            == itemsBeforeNextDayReward + 1,
        "0xBF01 next-day granted 1 enhance stone");

    boolean nextDayDupRejected = false;
    try {
      P12MinigameEventService.handleBuildingEventReward(
          dao,
          CHAR_HERO,
          new Packet(P12EventSessionService.OP_EVENT_BUILDING_REWARD, EMPTY),
          new LinkedHashMap<>(),
          nextDayMs);
    } catch (P12WaveStateDao.BusinessRejectionException expected) {
      nextDayDupRejected = true;
    }
    check(nextDayDupRejected, "0xBF01 next-day duplicate rejected");
  }

  private static void verifyRewardClaimLegacyMigration() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-claim-migrate-");
    Path dbPath = tempDir.resolve("legacy-claim.db");
    try (Database legacyDb = new Database(dbPath.toString())) {
      try (Connection conn = legacyDb.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE p12_minigame_reward_claim ("
                + "character_id INTEGER NOT NULL, "
                + "game_type TEXT NOT NULL, "
                + "business_day TEXT NOT NULL, "
                + "milestone_value INTEGER NOT NULL DEFAULT 0, "
                + "reward_item_id TEXT NOT NULL, "
                + "reward_count INTEGER NOT NULL CHECK(reward_count > 0), "
                + "gold_granted INTEGER NOT NULL DEFAULT 0 CHECK(gold_granted >= 0), "
                + "claimed_at INTEGER NOT NULL, "
                + "PRIMARY KEY (character_id, game_type, business_day))");
        st.execute(
            "INSERT INTO p12_minigame_reward_claim VALUES "
                + "(8101, 'GENERIC_MINIGAME', '2026-06-09', 777, 'Event_Bind_EnhanceStone', 1, 600, 1717900000000)");
      }
      P12WaveStateDao legacyDao = new P12WaveStateDao(legacyDb);
      legacyDao.runAtomic(
          true,
          conn -> {
            P12MinigameEventService.ensureSchema(conn);
            return null;
          });
      // Re-run ensureSchema to confirm idempotency.
      legacyDao.runAtomic(
          true,
          conn -> {
            P12MinigameEventService.ensureSchema(conn);
            return null;
          });
      try (Connection conn = legacyDb.open()) {
        check(
            TradeModels.columnExists(conn, "p12_minigame_reward_claim", "claim_seq"),
            "legacy migration added claim_seq column");
        try (PreparedStatement ps =
                conn.prepareStatement(
                    "SELECT claim_seq, milestone_value, gold_granted FROM p12_minigame_reward_claim "
                        + "WHERE character_id = 8101 AND game_type = 'GENERIC_MINIGAME' "
                        + "AND business_day = '2026-06-09'");
            ResultSet rs = ps.executeQuery()) {
          check(rs.next(), "legacy reward claim row preserved after migration");
          check(rs.getInt(1) == 1, "legacy reward claim migrated with claim_seq=1");
          check(rs.getInt(2) == 777 && rs.getLong(3) == 600L, "legacy reward claim data intact");
        }
        try (Statement st = conn.createStatement()) {
          st.executeUpdate(
              "INSERT INTO p12_minigame_reward_claim "
                  + "(character_id, game_type, business_day, claim_seq, milestone_value, "
                  + "reward_item_id, reward_count, gold_granted, claimed_at) VALUES "
                  + "(8101, 'GENERIC_MINIGAME', '2026-06-09', 2, 888, 'Event_Bind_EnhanceStone', 1, 600, 1717900005000)");
        }
        check(
            readClaimSeqs(legacyDb, 8101, P12MinigameEventService.GAME_GENERIC).equals(List.of(1, 2)),
            "migrated table accepts claim_seq=2 for same business_day");
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyPowerRanking0xD347(Database database) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(database);
    Session hero = makeSession(CHAR_HERO, 2001L, "HeroAcc");

    Map<String, Object> inactive = dispatchReply(
        database, hero, P12EventSessionService.OP_EVENT_POWER_RANKING, EMPTY);
    check(intVal(inactive, "Result") == 1, "0xD347 rejected when inactive");

    P12EventConfigStore.configureWindow(
        dao, P12SocialActivityEventService.EVENT_KEY_POWER_RANKING, true, 0L, 0L);
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(
        database, hero, new Packet(P12EventSessionService.OP_EVENT_POWER_RANKING, EMPTY), sink::add);
    check(handled && sink.size() == 1, "0xD347 emits single reply");
    PacketReader reader = new PacketReader(sink.get(0).body());
    check(reader.u32() == 0L, "0xD347 wire Result=0");
    // TopRanks array header
    check(reader.u16() == 21170 && reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "TopRanks header");
    long topCount = reader.u32();
    check(topCount == 4L, "0xD347 TopRanks returns all 4 characters, got " + topCount);
    // Read rank #1 element and verify ServerKing (level 70) is #1
    reader.u16();
    check(reader.u16() == P12SocialActivityEventService.RANK_ELEM_TYPE16, "rank elem type16");
    check(reader.u32() == 1L, "rank #1 index");
    check(reader.u64() == CHAR_TOP, "rank #1 is ServerKing");
    String firstName = readWstr(reader);
    check("ServerKing".equals(firstName), "rank #1 name is ServerKing");
    check(reader.u32() == 70L, "rank #1 level=70");
    check(reader.u64() > 70_000L, "rank #1 power > 70000");
    for (int i = 1; i < topCount; i++) {
      skipRankElement(reader);
    }
    // NearRanks array header
    check(reader.u16() == 37440 && reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "NearRanks header");
    long nearCount = reader.u32();
    check(nearCount >= 3L, "0xD347 NearRanks populated around HeroMain");
    for (int i = 0; i < nearCount; i++) {
      skipRankElement(reader);
    }
    check(reader.remaining() == 0, "0xD347 zero unread bytes");
  }

  private static void verifyLevelReserve0x69A9(Database database) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(database);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session liveHero = new Session("c11-live-hero", channel, null);
      liveHero.characterId(CHAR_HERO);
      liveHero.accountId(2001L);
      liveHero.account("HeroAcc");
      liveHero.playerSerial(68101);

      List<Packet> inactiveSink = new ArrayList<>();
      P12WaveRouter.dispatch(
          database, liveHero, signedOnlinePacket(P12EventSessionService.OP_EVENT_LEVEL_RESERVE, u32Body(65)),
          inactiveSink::add);
      check(inactiveSink.isEmpty(), "0x69A9 suppressed when event inactive");

      P12EventConfigStore.configureWindow(
          dao, P12SocialActivityEventService.EVENT_KEY_LEVEL_RESERVE, true, 0L, 0L);
      List<Packet> activeSink = new ArrayList<>();
      P12WaveRouter.dispatch(
          database, liveHero, signedOnlinePacket(P12EventSessionService.OP_EVENT_LEVEL_RESERVE, u32Body(65)),
          activeSink::add);
      check(activeSink.size() == 1, "0x69A9 emits LevelReserveUserInfoChange without suppress=true");
      check(activeSink.get(0).opcode() == 533, "0x69A9 S2C opcode=533");
      List<byte[]> items = P12BinaryWireCodec.decodeFixedArrayS2c(533, activeSink.get(0).body(), 13, true);
      check(items.size() == 1, "0x69A9 ReserveInfos has 1 entry");
      PacketReader r = new PacketReader(items.get(0));
      check(r.u32() == 65L && r.u8() == 0 && r.u64() > 0L, "0x69A9 ReserveInfo level=65");

      // Duplicate target level must be rejected (suppressed on live channel)
      List<Packet> dupSink = new ArrayList<>();
      P12WaveRouter.dispatch(
          database, liveHero, signedOnlinePacket(P12EventSessionService.OP_EVENT_LEVEL_RESERVE, u32Body(65)),
          dupSink::add);
      check(dupSink.isEmpty(), "0x69A9 duplicate level reservation rejected");

      // Reserving another level succeeds and returns both entries
      List<Packet> secondSink = new ArrayList<>();
      P12WaveRouter.dispatch(
          database, liveHero, signedOnlinePacket(P12EventSessionService.OP_EVENT_LEVEL_RESERVE, u32Body(70)),
          secondSink::add);
      check(secondSink.size() == 1, "0x69A9 second distinct level reservation succeeds");
      List<byte[]> items2 = P12BinaryWireCodec.decodeFixedArrayS2c(533, secondSink.get(0).body(), 13, true);
      check(items2.size() == 2, "0x69A9 ReserveInfos now has 2 entries");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Packet signedOnlinePacket(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    byte[] frame = new PacketWriter()
        .u16(FrameCodec.HEADER_LEN + body.length)
        .u16(FrameCodec.HASH_NETSTREAM)
        .u16(opcode)
        .bytes(payload)
        .u8(0)
        .toByteArray();
    for (byte b : frame) {
      crc ^= (b & 0xFF) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static void verifyParkingVillage0x1B0B(Database database) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(database);
    Session hero = makeSession(CHAR_HERO, 2001L, "HeroAcc");

    Map<String, Object> inactive = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PARKING_VILLAGE),
        new Packet(P12EventSessionService.OP_EVENT_PARKING_VILLAGE, u32Body(30)));
    check(intVal(inactive, "Result") == 1, "0x1B0B rejected when inactive");

    P12EventConfigStore.configureWindow(
        dao, P12SocialActivityEventService.EVENT_KEY_PARKING_VILLAGE, true, 0L, 0L);
    long goldBefore = readGold(database, CHAR_HERO);
    Map<String, Object> first = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PARKING_VILLAGE),
        new Packet(P12EventSessionService.OP_EVENT_PARKING_VILLAGE, u32Body(30)));
    check(intVal(first, "Result") == 0, "0x1B0B active claim Result=0");
    check(
        readGold(database, CHAR_HERO) == goldBefore + P12SocialActivityEventService.PARKING_VILLAGE_GOLD_REWARD,
        "0x1B0B granted gold");

    Map<String, Object> dup = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PARKING_VILLAGE),
        new Packet(P12EventSessionService.OP_EVENT_PARKING_VILLAGE, u32Body(60)));
    check(intVal(dup, "Result") == 1, "0x1B0B same-day duplicate rejected");

    long nextDayMs = ZonedDateTime.now(SHANGHAI).plusDays(1).withHour(7).toInstant().toEpochMilli();
    Map<String, Object> nextDay = new LinkedHashMap<>();
    P12SocialActivityEventService.handleParkingVillage(
        dao, CHAR_HERO, new Packet(P12EventSessionService.OP_EVENT_PARKING_VILLAGE, u32Body(30)),
        nextDay, nextDayMs);
    check(intVal(nextDay, "Result") == 0, "0x1B0B next 06:00 CST day succeeds");
  }

  private static void verifyRecommendFriend0x6326(Database database) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(database);
    Session hero = makeSession(CHAR_HERO, 2001L, "HeroAcc");
    Session heroAlt = makeSession(CHAR_HERO_ALT, 2001L, "HeroAcc");
    P12EventConfigStore.configureWindow(
        dao, P12SocialActivityEventService.EVENT_KEY_RECOMMEND_FRIEND, true, 0L, 0L);

    Map<String, Object> selfChar = dispatchReply(
        database, hero, P12EventSessionService.OP_EVENT_RECOMMEND_FRIEND, RoleListBuilder.wstr("HeroMain"));
    check(intVal(selfChar, "Result") == 1, "0x6326 rejects self character recommendation");

    Map<String, Object> selfAcc = dispatchReply(
        database, hero, P12EventSessionService.OP_EVENT_RECOMMEND_FRIEND, RoleListBuilder.wstr("HeroAlt"));
    check(intVal(selfAcc, "Result") == 1, "0x6326 rejects same-account alt recommendation");

    Map<String, Object> missingTarget = dispatchReply(
        database, hero, P12EventSessionService.OP_EVENT_RECOMMEND_FRIEND, RoleListBuilder.wstr("GhostChar"));
    check(intVal(missingTarget, "Result") == 1, "0x6326 rejects unknown target character");

    long goldBefore = readGold(database, CHAR_HERO);
    Map<String, Object> valid = dispatchReply(
        database, hero, P12EventSessionService.OP_EVENT_RECOMMEND_FRIEND, RoleListBuilder.wstr("BestBuddy"));
    check(intVal(valid, "Result") == 0, "0x6326 valid friend recommendation Result=0");
    check(
        readGold(database, CHAR_HERO) == goldBefore + P12SocialActivityEventService.RECOMMEND_FRIEND_GOLD_REWARD,
        "0x6326 granted gold");

    Map<String, Object> dupSameChar = dispatchReply(
        database, hero, P12EventSessionService.OP_EVENT_RECOMMEND_FRIEND, RoleListBuilder.wstr("ServerKing"));
    check(intVal(dupSameChar, "Result") == 1, "0x6326 rejects duplicate recommendation on same character");

    Map<String, Object> dupAltChar = dispatchReply(
        database, heroAlt, P12EventSessionService.OP_EVENT_RECOMMEND_FRIEND, RoleListBuilder.wstr("ServerKing"));
    check(intVal(dupAltChar, "Result") == 1, "0x6326 rejects duplicate recommendation on same-account alt");
  }

  private static Map<String, Object> dispatchReply(
      Database database, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(database, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "dispatchReply single reply op=0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static byte[] u32Body(int value) {
    return new PacketWriter().u32(value).toByteArray();
  }

  private static int intVal(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static String readWstr(PacketReader reader) {
    int units = reader.u16();
    byte[] bytes = reader.bytes((units - 1) * 2);
    reader.u16();
    return new String(bytes, java.nio.charset.StandardCharsets.UTF_16LE);
  }

  private static void skipRankElement(PacketReader reader) {
    reader.u16();
    reader.u16();
    reader.u32();
    reader.u64();
    readWstr(reader);
    reader.u32();
    reader.u64();
  }

  private static long readGold(Database database, int characterId) throws Exception {
    try (Connection conn = database.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "gold row exists for " + characterId);
        return rs.getLong(1);
      }
    }
  }

  private static int totalAcquiredDelta(Map<String, Object> overrides) {
    if (!(overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> slots)) {
      return 0;
    }
    int total = 0;
    for (Object entry : slots) {
      if (entry instanceof P12StockSaveBridge.InventorySlotSync sync) {
        total += sync.acquiredDelta();
      }
    }
    return total;
  }

  private static void grantEventProgress(
      Database database, int characterId, String eventKey, int delta) throws Exception {
    try (Connection conn = database.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO p12_event_progress(character_id, event_key, progress_value, updated_at) "
                + "VALUES (?, ?, ?, ?) "
                + "ON CONFLICT(character_id, event_key) DO UPDATE SET "
                + "progress_value = progress_value + excluded.progress_value, "
                + "updated_at = excluded.updated_at")) {
      ps.setInt(1, characterId);
      ps.setString(2, eventKey);
      ps.setInt(3, delta);
      ps.setLong(4, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static List<Integer> readClaimSeqs(
      Database database, int characterId, String gameType) throws Exception {
    List<Integer> seqs = new ArrayList<>();
    try (Connection conn = database.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT claim_seq FROM p12_minigame_reward_claim "
                + "WHERE character_id = ? AND game_type = ? ORDER BY claim_seq")) {
      ps.setInt(1, characterId);
      ps.setString(2, gameType);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          seqs.add(rs.getInt(1));
        }
      }
    }
    return seqs;
  }

  private static int readItemCount(Database database, int characterId, String itemId) throws Exception {
    try (Connection conn = database.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                + "WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }
}
