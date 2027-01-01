/* 【模块职责】端到端回归 C11 接入的 9 条 EventSystem 路由正常路径、去重、前置校验与原生协议回包。
 * 【上游入口与下游输出】在隔离临时 SQLite 库驱动 P12WaveRouter/P12WaveHandlers 与各子系统服务，校验库表与线包。
 * 【线程模型与不变量】所有用例独占临时库并在退出前关闭批引擎及删除临时文件，不访问正式玩家存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后执行 java -ea org.jfzr.feature.P12C11EventRoutesRegression。
 */

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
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
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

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
        verifyPowerRanking0xD347(database);
        verifyLevelReserve0x69A9(database);
        verifyParkingVillage0x1B0B(database);
        verifyRecommendFriend0x6326(database);
        verifyLevelReserveAutoClaimOnLevelUp(database);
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

    // Grant a generic minigame ticket and verify ticket-funded 0xBFD4 play does not set gold sync.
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
    Map<String, Object> dupReward = dispatchReply(
        database, hero, P12EventSessionService.OP_EVENT_MINIGAME_REWARD, u32Body(900));
    check(intVal(dupReward, "Result") == 1, "0x3458 same-day duplicate reward rejected");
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

      // Equal or lower target level than current level (60) must be rejected with zero DB rows.
      List<Packet> equalLevelSink = new ArrayList<>();
      P12WaveRouter.dispatch(
          database, liveHero, signedOnlinePacket(P12EventSessionService.OP_EVENT_LEVEL_RESERVE, u32Body(60)),
          equalLevelSink::add);
      check(equalLevelSink.isEmpty(), "0x69A9 rejects target_level == current_level (60)");

      List<Packet> lowerLevelSink = new ArrayList<>();
      P12WaveRouter.dispatch(
          database, liveHero, signedOnlinePacket(P12EventSessionService.OP_EVENT_LEVEL_RESERVE, u32Body(1)),
          lowerLevelSink::add);
      check(lowerLevelSink.isEmpty(), "0x69A9 rejects target_level < current_level (1)");
      check(
          queryScalarInt(database, "SELECT COUNT(*) FROM p12_level_reserve WHERE character_id = " + CHAR_HERO) == 0,
          "0x69A9 rejected reservations write 0 rows");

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

  private static void verifyLevelReserveAutoClaimOnLevelUp(Database database) throws Exception {
    execSql(
        database,
        "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT NOT NULL UNIQUE,"
            + "promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,level INTEGER NOT NULL DEFAULT 1,"
            + "capacity INTEGER NOT NULL DEFAULT 50,novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,"
            + "notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',"
            + "notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,"
            + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    execSql(
        database,
        "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,"
            + "grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT NOT NULL DEFAULT '',"
            + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
    execSql(
        database,
        "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
    execSql(
        database,
        "INSERT OR IGNORE INTO guild_rule(key,value,source) VALUES"
            + "('novice_leave_level','15','test'),('novice_join_level','1','test')");
    execSql(
        database,
        "CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY,"
            + "state TEXT NOT NULL,updated_at INTEGER NOT NULL)");
    execSql(
        database,
        "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL,slot TEXT NOT NULL,"
            + "equip_id INTEGER NOT NULL,source TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,"
            + "instance_id INTEGER,PRIMARY KEY(character_id,slot))");
    execSql(
        database,
        "ALTER TABLE character_inventory ADD COLUMN expire_time TEXT");
    execSql(database, "ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0");
    execSql(database, "ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0");
    execSql(database, "ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER NOT NULL DEFAULT 0");
    execSql(database, "ALTER TABLE game_character ADD COLUMN daily_time TEXT");
    execSql(
        database,
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT,"
            + " BaseClass TEXT, DefaultStage TEXT, ActionListId TEXT, StageDefaultActionId TEXT,"
            + " VillageDefaultActionId TEXT, DefaultCustomizing_SelectedSkinColorIndex INTEGER,"
            + " DefaultQuest TEXT NOT NULL DEFAULT '')");
    execSql(
        database,
        "INSERT OR IGNORE INTO ClassInfo(ClassType, Id, BaseClass, DefaultStage, ActionListId,"
            + " StageDefaultActionId, VillageDefaultActionId, DefaultCustomizing_SelectedSkinColorIndex)"
            + " VALUES ('0','WARRIOR','WARRIOR','FixtureStage','WARRIOR_ACT','Stand','Stand',0)");
    execSql(database, "ALTER TABLE ItemInfo ADD COLUMN ItemLevel INTEGER NOT NULL DEFAULT 1");
    execSql(database, "ALTER TABLE ItemInfo ADD COLUMN EquipInfo_EquipPart TEXT NOT NULL DEFAULT ''");
    execSql(database, "ALTER TABLE ItemInfo ADD COLUMN src_file TEXT NOT NULL DEFAULT ''");
    execSql(database, "ALTER TABLE ItemInfo ADD COLUMN EquipInfo_Status_key TEXT NOT NULL DEFAULT ''");
    execSql(database, "ALTER TABLE ItemInfo ADD COLUMN EquipInfo_Status_value REAL NOT NULL DEFAULT 0");
    execSql(database, "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL NOT NULL DEFAULT 0)");
    execSql(database, "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL DEFAULT 0)");
    execSql(database, "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER PRIMARY KEY, player_serial INTEGER NOT NULL UNIQUE CHECK(player_serial>0), source TEXT NOT NULL, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    execSql(database, "CREATE TABLE IF NOT EXISTS character_protocol_customizing(character_id INTEGER NOT NULL, part_type TEXT NOT NULL, mesh_index INTEGER NOT NULL, color1_index INTEGER NOT NULL, color2_index INTEGER NOT NULL, source TEXT NOT NULL, PRIMARY KEY(character_id, part_type))");
    execSql(database, "CREATE TABLE IF NOT EXISTS character_protocol_customizing_state(character_id INTEGER PRIMARY KEY, skin_index INTEGER NOT NULL, source TEXT NOT NULL)");
    execSql(database, "CREATE TABLE IF NOT EXISTS character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, skill_id TEXT NOT NULL, bonus_point INTEGER NOT NULL DEFAULT 0, bonus_cooldown REAL NOT NULL DEFAULT 0, catalapis_consume_count INTEGER NOT NULL DEFAULT 0, overclock_point INTEGER NOT NULL DEFAULT 0, UNIQUE(character_id, skill_id))");
    execSql(database, "CREATE TABLE IF NOT EXISTS role_protocol_default(scope TEXT NOT NULL, field_path TEXT NOT NULL, value_type TEXT NOT NULL, value TEXT NOT NULL, source TEXT NOT NULL, PRIMARY KEY(scope, field_path))");
    execSql(database, "CREATE TABLE IF NOT EXISTS character_protocol_value(character_id INTEGER NOT NULL, scope TEXT NOT NULL, field_path TEXT NOT NULL, value_type TEXT NOT NULL, value TEXT NOT NULL, source TEXT NOT NULL, PRIMARY KEY(character_id, scope, field_path))");
    execSql(database, "CREATE TABLE IF NOT EXISTS role_protocol_equipment_group(tab_index INTEGER PRIMARY KEY CHECK(tab_index>=0), slot_count INTEGER NOT NULL CHECK(slot_count>=0), source TEXT NOT NULL)");
    execSql(database, "CREATE TABLE IF NOT EXISTS role_protocol_status_type(status_key TEXT PRIMARY KEY, status_type TEXT NOT NULL, source TEXT NOT NULL)");
    execSql(database, "CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default(status_key TEXT PRIMARY KEY, status_type TEXT NOT NULL, value TEXT NOT NULL, source TEXT NOT NULL)");
    execSql(database, "CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
    execSql(database, "CREATE TABLE IF NOT EXISTS DefaultStatusData (row_id INTEGER PRIMARY KEY AUTOINCREMENT, Key TEXT, StatusType TEXT, Range TEXT)");
    execSql(database, "INSERT INTO DefaultStatusData(Key, StatusType, Range) VALUES"
        + "('AttackPower','Int','(0, 9999999)'),('Armor','Float','(0, 9999999)'),"
        + "('MaxHp','Int','(1, 9999999)'),('CriticalDamageRate','Float','(0, 100)'),"
        + "('DamagePlusRate','Float','(-10, 100)'),('DamagePlus','Float','(-999999, 999999)'),"
        + "('DamageMinusRate','Float','(-10, 100)'),('DamageMinus','Float','(-999999, 999999)'),"
        + "('TierAttackPower','Float','(0, 9999999)'),('CriticalDamageRatePlusToMonster','Float','(0, 100)')");
    execSql(database, "CREATE TABLE IF NOT EXISTS p3_status_revision (character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0)");
    execSql(database, "CREATE TABLE IF NOT EXISTS account_vip (account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");
    execSql(database, "CREATE TABLE IF NOT EXISTS vip_effect_status (vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
    execSql(database, "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat (character_id INTEGER, status_key TEXT, value INTEGER)");
    execSql(database, "CREATE TABLE IF NOT EXISTS Quest (row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT, Category TEXT, src_file TEXT, AcceptNpc TEXT, CompleteNpc TEXT, MinLevel INTEGER DEFAULT 1)");
    execSql(database, "CREATE TABLE IF NOT EXISTS character_quest (character_id INTEGER NOT NULL, quest_id TEXT NOT NULL, state TEXT NOT NULL, PRIMARY KEY(character_id, quest_id))");
    execSql(database, "CREATE TABLE IF NOT EXISTS character_skill (character_id INTEGER NOT NULL, skill_id TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, skill_id))");
    execSql(database, "CREATE TABLE IF NOT EXISTS skill_level_growth_rule (skill_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)");
    execSql(database, "CREATE TABLE IF NOT EXISTS gameplay_setting (key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL DEFAULT '')");
    execSql(database, "INSERT OR IGNORE INTO gameplay_setting(key, value, source) VALUES ('promotion.skill_tab_index', '0', 'test')");
    execSql(database, "CREATE TABLE IF NOT EXISTS quest_stage_license_reward(quest_id TEXT NOT NULL,event TEXT NOT NULL,stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,source TEXT NOT NULL,PRIMARY KEY(quest_id,event,stage_id,difficulty))");
    execSql(database, "CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT NOT NULL,stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,source TEXT NOT NULL,PRIMARY KEY(class_code,stage_id,difficulty))");
    execSql(database, "CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER NOT NULL,stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,oid INTEGER NOT NULL,license_type INTEGER NOT NULL DEFAULT 0,source TEXT NOT NULL,granted_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,stage_id,difficulty),UNIQUE(oid))");
    execSql(database, "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT, StageType TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT)");
    execSql(database, "CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER NOT NULL, quest_id TEXT NOT NULL, PRIMARY KEY(character_id, quest_id))");
    execSql(database, "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER NOT NULL)");
    System.setProperty("jfzr.resource.root", Path.of("resource-minimal").toAbsolutePath().toString());
    System.setProperty("jfzr.keepalive.enabled", "false");
    ServerConfig config = ServerConfig.load();
    EmbeddedChannel levelUpChannel = new EmbeddedChannel();
    try (GameContext ctx = openTestContext(config, database)) {
      Session session = new Session("c11-levelup-hero", levelUpChannel, Stage.GAME);
      session.characterId(CHAR_HERO);
      session.accountId(2001L);
      session.playerSerial(68105);
      session.villageEntry(true);

      long goldBefore = readGold(database, CHAR_HERO);
      int itemBefore = readItemCount(database, CHAR_HERO, P12SocialActivityEventService.REWARD_ITEM_LEVEL_RESERVE);
      CharacterProgressionDao.State before65 = new CharacterProgressionDao.State(60, 5000L, 0);
      CharacterProgressionDao.State after65 = new CharacterProgressionDao.State(65, 9000L, 5);
      ProgressionSync.publish(
          ctx, session, new CharacterProgressionDao.Change(true, before65, after65, 4000L));

      check(
          queryScalarInt(
              database,
              "SELECT claimed FROM p12_level_reserve WHERE character_id = " + CHAR_HERO + " AND target_level = 65")
              == 1,
          "0x69A9 level 65 reservation atomically marked claimed=1 on level up");
      check(
          queryScalarInt(
              database,
              "SELECT claimed FROM p12_level_reserve WHERE character_id = " + CHAR_HERO + " AND target_level = 70")
              == 0,
          "0x69A9 level 70 reservation remains claimed=0 until reached");
      check(
          readGold(database, CHAR_HERO) == goldBefore + P12SocialActivityEventService.LEVEL_RESERVE_GOLD_REWARD,
          "0x69A9 level 65 auto-claim granted gold");
      check(
          readItemCount(database, CHAR_HERO, P12SocialActivityEventService.REWARD_ITEM_LEVEL_RESERVE)
              == itemBefore + 1,
          "0x69A9 level 65 auto-claim granted reward item");
      List<Packet> levelUpPackets = drainOutbound(levelUpChannel);
      check(
          levelUpPackets.stream().anyMatch(p -> p.opcode() == 60812),
          "0x69A9 level 65 auto-claim pushed 60812 backpack sync packet");

      // Full-inventory level-up to 70 must not break ProgressionSync and must keep claimed=0.
      int currentItemCount =
          readItemCount(database, CHAR_HERO, P12SocialActivityEventService.REWARD_ITEM_LEVEL_RESERVE);
      execSql(
          database,
          "UPDATE ItemInfo SET MaxPossessionLimit = "
              + currentItemCount
              + " WHERE Id = '"
              + P12SocialActivityEventService.REWARD_ITEM_LEVEL_RESERVE
              + "'");
      try {
        long goldBefore70 = readGold(database, CHAR_HERO);
        CharacterProgressionDao.State after70 =
            new CharacterProgressionDao.State(70, 12000L, 10);
        ProgressionSync.publish(
            ctx, session, new CharacterProgressionDao.Change(true, after65, after70, 3000L));
        check(
            queryScalarInt(
                database,
                "SELECT claimed FROM p12_level_reserve WHERE character_id = " + CHAR_HERO + " AND target_level = 70")
                == 0,
            "0x69A9 full inventory keeps claimed=0 without breaking level-up");
        check(
            readGold(database, CHAR_HERO) == goldBefore70,
            "0x69A9 full inventory rollback keeps gold unchanged");
      } finally {
        execSql(
            database,
            "UPDATE ItemInfo SET MaxPossessionLimit = 0 WHERE Id = '"
                + P12SocialActivityEventService.REWARD_ITEM_LEVEL_RESERVE
                + "'");
      }
      P12WaveRouter.shutdownBatchEngine(database);
    } finally {
      NpcClassifier.bindDatabase(null);
      levelUpChannel.finishAndReleaseAll();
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
    int itemsBefore =
        readItemCount(database, CHAR_HERO, P12SocialActivityEventService.REWARD_ITEM_PARKING_VILLAGE);

    // Not in village -> rejected even with spoofed client stayMinutes=60.
    Map<String, Object> notInVillage = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PARKING_VILLAGE),
        new Packet(P12EventSessionService.OP_EVENT_PARKING_VILLAGE, u32Body(60)));
    check(intVal(notInVillage, "Result") == 1, "0x1B0B rejected when not in village");

    // Freshly entered village (< 1 minute) -> rejected for both client stayMinutes=0 and 60.
    hero.villageEntry(true);
    Map<String, Object> tooEarlyZero = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PARKING_VILLAGE),
        new Packet(P12EventSessionService.OP_EVENT_PARKING_VILLAGE, u32Body(0)));
    check(intVal(tooEarlyZero, "Result") == 1, "0x1B0B rejected when stay < 1 min (client 0)");

    Map<String, Object> tooEarlySpoofed = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PARKING_VILLAGE),
        new Packet(P12EventSessionService.OP_EVENT_PARKING_VILLAGE, u32Body(60)));
    check(intVal(tooEarlySpoofed, "Result") == 1, "0x1B0B rejected when stay < 1 min (client 60)");
    check(readGold(database, CHAR_HERO) == goldBefore, "0x1B0B early rejection wrote 0 gold");
    check(
        readItemCount(database, CHAR_HERO, P12SocialActivityEventService.REWARD_ITEM_PARKING_VILLAGE)
            == itemsBefore,
        "0x1B0B early rejection wrote 0 items");

    // Stayed 7 minutes on server -> succeeds and records server-computed minutes (ignoring spoofed 60).
    hero.villageEnteredAtMillis(System.currentTimeMillis() - 7L * 60_000L);
    Map<String, Object> first = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PARKING_VILLAGE),
        new Packet(P12EventSessionService.OP_EVENT_PARKING_VILLAGE, u32Body(60)));
    check(intVal(first, "Result") == 0, "0x1B0B active claim Result=0");
    check(
        readGold(database, CHAR_HERO) == goldBefore + P12SocialActivityEventService.PARKING_VILLAGE_GOLD_REWARD,
        "0x1B0B granted gold");
    check(
        readItemCount(database, CHAR_HERO, P12SocialActivityEventService.REWARD_ITEM_PARKING_VILLAGE)
            == itemsBefore + 1,
        "0x1B0B granted Event_Bind_EnhanceStone");
    int recordedMinutes =
        queryScalarInt(
            database,
            "SELECT stay_minutes FROM p12_parking_village_claim WHERE character_id = "
                + CHAR_HERO
                + " ORDER BY claimed_at DESC LIMIT 1");
    check(
        recordedMinutes >= 7 && recordedMinutes <= 8,
        "0x1B0B recorded server stay_minutes instead of client spoofed 60: " + recordedMinutes);

    Map<String, Object> dup = P12WaveHandlers.applyBusinessLogic(
        dao, hero, P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_PARKING_VILLAGE),
        new Packet(P12EventSessionService.OP_EVENT_PARKING_VILLAGE, u32Body(60)));
    check(intVal(dup, "Result") == 1, "0x1B0B same-day duplicate rejected");

    long nextDayMs = ZonedDateTime.now(SHANGHAI).plusDays(1).withHour(7).toInstant().toEpochMilli();
    hero.villageEnteredAtMillis(nextDayMs - 15L * 60_000L);
    Map<String, Object> nextDay = new LinkedHashMap<>();
    P12SocialActivityEventService.handleParkingVillage(
        dao, CHAR_HERO, hero, new Packet(P12EventSessionService.OP_EVENT_PARKING_VILLAGE, u32Body(0)),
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

  private static int queryScalarInt(Database database, String sql) throws Exception {
    try (Connection conn = database.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "queryScalarInt returned no row: " + sql);
      return rs.getInt(1);
    }
  }

  private static void execSql(Database database, String sql) throws Exception {
    try (Connection conn = database.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static GameContext openTestContext(ServerConfig config, Database database) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, database);
  }

  private static List<Packet> drainOutbound(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int offset = 0;
          while (offset < raw.length) {
            var verdict = FrameCodec.validate(raw, offset, raw.length - offset);
            check(verdict.ok(), "valid outbound frame");
            int end = offset + verdict.header().totalLength();
            byte[] body = Arrays.copyOfRange(raw, offset + FrameCodec.HEADER_LEN, end);
            packets.add(new Packet(verdict.header().opcode(), body));
            offset = end;
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }
}
