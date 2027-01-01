/* 【模块职责】32 线程 CyclicBarrier 红队齐射并发靶场，实弹验证 6 条核心领奖/拆包/翻牌链路资产守恒与 SQL-CAS 胶囊。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中并发驱动 ConsumableUseDao、P12GachaBoardService、P12BingoEventService、P12AttendanceRouletteService、P12OnTimeAndPeriodEventService、ProgressionRewardGrantor 与 L083_PackageGachaCasGuard。
 * 【线程模型与不变量】每组用例独占临时目录与 32 线程 CyclicBarrier 同步起跑，结束后显式关闭批引擎与线程池并清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】编译后以 java -ea org.jfzr.redteam.race.PackageGachaClaimRaceTest 运行，6 组齐射与 CAS 单测必须 100% 通过。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.P12AttendanceRouletteService;
import org.jfzr.feature.P12BingoEventService;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12GachaBoardService;
import org.jfzr.feature.P12OnTimeAndPeriodEventService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.ProgressionRewardGrantor;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L083_PackageGachaCasGuard;
import org.jfzr.session.Session;

/** L083 32-thread CyclicBarrier live concurrency race suite across 6 reward/asset chains. */
public final class PackageGachaClaimRaceTest {
  private static final int THREADS = 32;
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.parse("2026-06-15T10:00:00Z"), ZoneOffset.UTC);
  private static final AtomicInteger ASSERTIONS = new AtomicInteger();

  private PackageGachaClaimRaceTest() {}

  public static void main(String[] args) throws Exception {
    runScenario1SinglePackage32Threads();
    runScenario2Gacha10Tickets32Threads();
    runScenario3Bingo10TicketsAutoSelect32Threads();
    runScenario4AttendanceRouletteSameDay32Threads();
    runScenario5PeriodMixedOpcodes32Threads();
    runScenario6LevelMilestone32Threads();
    L083_PackageGachaCasGuard.runSelfTest();
    check(true, "L083_PackageGachaCasGuard self-test passed");
    System.out.println(
        "PASS PackageGachaClaimRaceTest: 6/6 32-thread scenarios + CAS guard ("
            + ASSERTIONS.get() + " assertions)");
  }

  private static void runScenario1SinglePackage32Threads() throws Exception {
    Path dir = Files.createTempDirectory("l083-s1-pkg-");
    Path dbPath = dir.resolve("s1-pkg.db");
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try (Database db = new Database(dbPath.toString())) {
      seedPackageSchema(db);
      ConsumableUseDao dao = new ConsumableUseDao(db);
      List<ConsumableUseDao.Outcome> outcomes =
          fire32(pool, idx -> dao.open(1001L, 1, 0, true, false, "L083_SINGLE_PKG", 1, Map.of()));
      int ok = 0;
      int rejected = 0;
      for (ConsumableUseDao.Outcome o : outcomes) {
        if (o.ok()) {
          ok++;
        } else {
          rejected++;
        }
      }
      check(ok == 1 && rejected == 31, "S1 single package 32T: ok=" + ok + " rejected=" + rejected);
      check(
          queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=1001 AND item_id='L083_SINGLE_PKG'")
              == 0L,
          "S1 remaining package count == 0");
      check(
          queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=1001 AND item_id='REWARD_GEM'")
              == 1L,
          "S1 reward gem count == 1");
      check(
          queryLong(db, "SELECT COUNT(*) FROM character_item_use_event WHERE character_id=1001") == 1L,
          "S1 usage event rows == 1");
      System.out.println("[PASS] S1 Single Package Open 32T: ok=1, rejected=31, reward=1");
    } finally {
      shutdownAndClean(pool, null, dbPath, dir);
    }
  }

  private static void runScenario2Gacha10Tickets32Threads() throws Exception {
    Path dir = Files.createTempDirectory("l083-s2-gacha-");
    Path dbPath = dir.resolve("s2-gacha.db");
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    Database db = new Database(dbPath.toString());
    try {
      seedGachaSchema(db, 2001, 10);
      String eventId = "L083_GACHA_32T";
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      P12GachaBoardService.configureEventWindow(dao, eventId, true, 0L, 0L);
      byte[] autoPickBody = RoleListBuilder.wstr(eventId);
      List<Integer> codes = fire32(pool, idx -> {
        List<Packet> sink = new ArrayList<>();
        P12WaveRouter.dispatch(
            db, makeSession(2001, "Gacha32T"),
            new Packet(P12EventSessionService.OP_EVENT_GACHA_PICK, autoPickBody), sink::add);
        Map<String, Object> dec = P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EventSessionService.OP_EVENT_GACHA_PICK), sink.get(0).body());
        return ((Number) dec.get("Result")).intValue();
      });
      int ok = (int) codes.stream().filter(c -> c == P12GachaBoardService.ERR_OK).count();
      int rejected = THREADS - ok;
      check(ok == 10 && rejected == 22, "S2 gacha 10-ticket 32T: ok=" + ok + " rejected=" + rejected);
      int mask = (int) queryLong(
          db, "SELECT opened_mask FROM p12_gacha_board WHERE character_id=2001 AND event_id='" + eventId + "'");
      check(Integer.bitCount(mask) == 10, "S2 opened_mask bitCount == 10, got " + Integer.bitCount(mask));
      try (Connection conn = db.open()) {
        check(
            RewardInventory.count(conn, 2001, P12GachaBoardService.COST_ITEM_ID) == 0L,
            "S2 remaining gacha tickets == 0");
      }
      check(
          queryLong(db, "SELECT COUNT(*) FROM p12_gacha_board_reward_ledger WHERE character_id=2001 AND event_id='" + eventId + "'")
              == 10L,
          "S2 gacha ledger rows == 10");
      check(
          queryLong(db, "SELECT COUNT(DISTINCT cell_index) FROM p12_gacha_board_reward_ledger WHERE character_id=2001 AND event_id='" + eventId + "'")
              == 10L,
          "S2 gacha ledger distinct cells == 10");
      System.out.println("[PASS] S2 Gacha Board 10-Ticket 32T: ok=10, maskBits=10, tickets=0, ledger=10");
    } finally {
      shutdownAndClean(pool, db, dbPath, dir);
    }
  }

  private static void runScenario3Bingo10TicketsAutoSelect32Threads() throws Exception {
    Path dir = Files.createTempDirectory("l083-s3-bingo-");
    Path dbPath = dir.resolve("s3-bingo.db");
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    Database db = new Database(dbPath.toString());
    try {
      seedBingoSchema(db, 3001, 10);
      String eventId = "L083_BINGO_32T";
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      long now = System.currentTimeMillis();
      P12BingoEventService.registerEventWindow(dao, eventId, true, now - 60_000L, now + 600_000L);
      byte[] autoDrawBody = new PacketWriter()
          .bytes(RoleListBuilder.wstr(eventId))
          .u32(1)
          .u32(0)
          .u16(0)
          .u32(P12BingoEventService.AUTO_SELECT)
          .toByteArray();
      Set<Integer> drawnCells = Collections.synchronizedSet(new HashSet<>());
      List<Integer> codes = fire32(pool, idx -> {
        List<Packet> sink = new ArrayList<>();
        P12WaveRouter.dispatch(
            db, makeSession(3001, "Bingo32T"),
            new Packet(P12EventSessionService.OP_EVENT_BINGO_USE, autoDrawBody), sink::add);
        PacketReader reader = new PacketReader(sink.get(0).body());
        int result = (int) reader.u32();
        if (result == 0) {
          reader.u32(); // TabIndex
          reader.u16(); // SlotIndex
          int selectedCell = (int) reader.u32();
          drawnCells.add(selectedCell);
        }
        return result;
      });
      int ok = (int) codes.stream().filter(c -> c == 0).count();
      int rejected = THREADS - ok;
      check(ok == 10 && rejected == 22, "S3 bingo 10-ticket 32T: ok=" + ok + " rejected=" + rejected);
      check(drawnCells.size() == 10, "S3 distinct drawn cells == 10, got " + drawnCells.size());
      int mask = (int) queryLong(
          db, "SELECT opened_mask FROM p12_bingo_board WHERE character_id=3001 AND event_id='" + eventId + "'");
      check(Integer.bitCount(mask) == 10, "S3 bingo opened_mask bitCount == 10");
      check(
          queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=3001 AND item_id='" + P12BingoEventService.NORMAL_TICKET_ITEM_ID + "'")
              == 0L,
          "S3 remaining bingo tickets == 0");
      System.out.println("[PASS] S3 Bingo 10-Ticket AUTO_SELECT 32T: ok=10, maskBits=10, tickets=0");
    } finally {
      shutdownAndClean(pool, db, dbPath, dir);
    }
  }

  private static void runScenario4AttendanceRouletteSameDay32Threads() throws Exception {
    Path dir = Files.createTempDirectory("l083-s4-roulette-");
    Path dbPath = dir.resolve("s4-roulette.db");
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    Database db = new Database(dbPath.toString());
    try {
      seedStockTablesForPeriodAndLevel(db, 4001, 60, 1000L);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      P12AttendanceRouletteService service = new P12AttendanceRouletteService(FIXED_CLOCK);
      P12AttendanceRouletteService.configureEventWindow(dao, true, 0L, 0L);
      List<Integer> codes = fire32(pool, idx -> {
        Map<String, Object> overrides = new LinkedHashMap<>();
        service.handle(
            dao, 4001, P12EventSessionService.OP_EVENT_ATTEND_ROULETTE,
            new Packet(P12EventSessionService.OP_EVENT_ATTEND_ROULETTE, new byte[0]), overrides);
        return ((Number) overrides.get("Result")).intValue();
      });
      int ok = (int) codes.stream().filter(c -> c == P12AttendanceRouletteService.RESULT_OK).count();
      int dup = (int) codes.stream()
          .filter(c -> c == P12AttendanceRouletteService.RESULT_ALREADY_ATTENDED_TODAY).count();
      check(ok == 1 && dup == 31, "S4 attendance roulette 32T: ok=" + ok + " dup=" + dup);
      check(
          queryLong(db, "SELECT total_days FROM p12_attendance_roulette WHERE character_id=4001") == 1L,
          "S4 total_days == 1");
      check(
          queryLong(db, "SELECT continuous_days FROM p12_attendance_roulette WHERE character_id=4001") == 1L,
          "S4 continuous_days == 1");
      check(
          queryLong(db, "SELECT COUNT(*) FROM p12_attendance_roulette_reward_log WHERE character_id=4001") == 1L,
          "S4 reward log rows == 1");
      System.out.println("[PASS] S4 Attendance Roulette Same-Day 32T: ok=1, duplicate=31, log=1");
    } finally {
      shutdownAndClean(pool, db, dbPath, dir);
    }
  }

  private static void runScenario5PeriodMixedOpcodes32Threads() throws Exception {
    Path dir = Files.createTempDirectory("l083-s5-period-");
    Path dbPath = dir.resolve("s5-period.db");
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    Database db = new Database(dbPath.toString());
    try {
      seedStockTablesForPeriodAndLevel(db, 5001, 60, 1000L);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      P12OnTimeAndPeriodEventService service = new P12OnTimeAndPeriodEventService(FIXED_CLOCK);
      String eventKey = "L083_PERIOD_32T";
      P12EventConfigStore.configureWindow(dao, eventKey, true, 0L, 0L);
      P12OnTimeAndPeriodEventService.configureReward(
          dao, eventKey, 0, "Event_Bind_EnhanceStone", 2, 5000L, 0);
      byte[] reqBody = new PacketWriter().bytes(RoleListBuilder.wstr(eventKey)).u32(0).toByteArray();
      List<Integer> codes = fire32(pool, idx -> {
        int opcode = (idx % 2 == 0)
            ? P12OnTimeAndPeriodEventService.OP_REQUEST_PERIOD_EVENTS_REWARD
            : P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD;
        Map<String, Object> overrides = new LinkedHashMap<>();
        service.handle(dao, 5001, opcode, new Packet(opcode, reqBody), overrides);
        return ((Number) overrides.get("Result")).intValue();
      });
      int ok = (int) codes.stream().filter(c -> c == P12OnTimeAndPeriodEventService.RESULT_OK).count();
      int rejected = THREADS - ok;
      check(ok == 1 && rejected == 31, "S5 period mixed 0x566E/0x0AC7 32T: ok=" + ok + " rejected=" + rejected);
      check(
          queryLong(db, "SELECT gold FROM game_character WHERE id=5001") == 6000L,
          "S5 gold == 1000 + 5000 (exact +1x)");
      check(
          queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=5001 AND item_id='Event_Bind_EnhanceStone'")
              == 2L,
          "S5 reward stone == 2 (exact +1x)");
      check(
          queryLong(db, "SELECT COUNT(*) FROM p12_event_period_claim WHERE character_id=5001 AND event_key='" + eventKey + "'")
              == 1L,
          "S5 period claim rows == 1");
      System.out.println("[PASS] S5 Period Mixed 0x566E/0x0AC7 32T: ok=1, rejected=31, gold=+5000");
    } finally {
      shutdownAndClean(pool, db, dbPath, dir);
    }
  }

  private static void runScenario6LevelMilestone32Threads() throws Exception {
    Path dir = Files.createTempDirectory("l083-s6-level-");
    Path dbPath = dir.resolve("s6-level.db");
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try (Database db = new Database(dbPath.toString())) {
      seedStockTablesForPeriodAndLevel(db, 6001, 30, 2000L);
      try (Connection conn = db.open()) {
        ProgressionRewardGrantor.ensureSchema(conn);
      }
      List<ProgressionRewardGrantor.GrantResult> results =
          fire32(pool, idx -> ProgressionRewardGrantor.grantLevelReward(db, 6001L, 20));
      int newlyClaimed = (int) results.stream().filter(ProgressionRewardGrantor.GrantResult::newlyClaimed).count();
      int alreadyClaimed = THREADS - newlyClaimed;
      check(
          newlyClaimed == 1 && alreadyClaimed == 31,
          "S6 level milestone 32T: newlyClaimed=" + newlyClaimed + " already=" + alreadyClaimed);
      check(
          queryLong(db, "SELECT COUNT(*) FROM progression_reward_claim WHERE character_id=6001 AND reward_scope='LEVEL_UP' AND reward_key='lv_20'")
              == 1L,
          "S6 progression_reward_claim unique row == 1");
      check(
          queryLong(db, "SELECT gold FROM game_character WHERE id=6001") == 22_000L,
          "S6 gold == 2000 + 20000 (exact +1x)");
      System.out.println("[PASS] S6 Level Milestone 32T: newlyClaimed=1, already=31, gold=+20000");
    } finally {
      shutdownAndClean(pool, null, dbPath, dir);
    }
  }

  @FunctionalInterface
  private interface ThreadTask<T> {
    T run(int threadIndex) throws Exception;
  }

  private static <T> List<T> fire32(ExecutorService pool, ThreadTask<T> task) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Future<T>> futures = new ArrayList<>(THREADS);
    for (int i = 0; i < THREADS; i++) {
      final int idx = i;
      futures.add(pool.submit(() -> {
        barrier.await(15, TimeUnit.SECONDS);
        return task.run(idx);
      }));
    }
    List<T> results = new ArrayList<>(THREADS);
    for (Future<T> f : futures) {
      results.add(f.get(30, TimeUnit.SECONDS));
    }
    return results;
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("l083-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(characterId + 10_000);
    session.account(account);
    return session;
  }

  private static void seedPackageSchema(Database db) throws Exception {
    String itemXml =
        "<item><UsableInfo><UseEffect value=\"OPEN_ITEMPACKAGE\"/><CanUseInVillage value=\"true\"/>"
            + "<CooldownCategory value=\"NONE\"/>"
            + "<Params><item type=\"pair\"><key value=\"ItemPackageId\"/><value value=\"L083_SINGLE_PKG\"/></item></Params>"
            + "</UsableInfo></item>";
    String pkgXml =
        "<pkg><ItemPackageType value=\"NORMAL\"/><ItemPackageOpenType value=\"NORMAL\"/>"
            + "<PackageLists><item><ContainedItems><item><Probability value=\"1\"/>"
            + "<InfoType value=\"DEFAULT\"/><ItemList><item><Id value=\"REWARD_GEM\"/><Count value=\"1\"/></item></ItemList>"
            + "</item></ContainedItems></item></PackageLists></pkg>";
    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id INTEGER,level INTEGER,gold INTEGER)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType INTEGER)",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER,paid_expand_level INTEGER)",
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)",
        "CREATE TABLE inventory_tab_map(code TEXT,scope TEXT,tab_value INTEGER)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,EquipInfo_MaxDurability REAL)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_id TEXT,item_row_id INTEGER,grade TEXT DEFAULT 'NORMAL',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,tab INTEGER,option_choice TEXT DEFAULT '',expire_time TEXT,UNIQUE(character_id,tab,slot_index))",
        "CREATE TABLE gameplay_setting(key TEXT,value TEXT)",
        "CREATE TABLE ItemCooldownInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Cooldown INTEGER,src_file TEXT)",
        "CREATE TABLE consumable_item_definition(item_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE consumable_package_definition(package_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE character_item_cooldown(character_id INTEGER,category TEXT,expires_ms INTEGER,PRIMARY KEY(character_id,category))",
        "CREATE TABLE character_item_use_event(event_id TEXT,character_id INTEGER,item_id TEXT,inventory_id INTEGER,effect TEXT,result_detail TEXT)",
        "INSERT INTO game_character VALUES(1001,1,30,1000)",
        "INSERT INTO ClassInfo VALUES(1,'WARRIOR',1)",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')",
        "INSERT INTO gameplay_setting VALUES('consumable.max_package_open','10')",
        "INSERT INTO inventory_tab_map VALUES('CONSUME_TAB','ROLE',1),('REWARD_TAB','ROLE',2)",
        "INSERT INTO ItemInfo VALUES(1,'L083_SINGLE_PKG','CONSUME_TAB',10,0,'NORMAL',0),(2,'REWARD_GEM','REWARD_TAB',100,0,'NORMAL',0)",
        "INSERT INTO consumable_item_definition VALUES('L083_SINGLE_PKG','" + itemXml + "')",
        "INSERT INTO consumable_package_definition VALUES('L083_SINGLE_PKG','" + pkgXml + "')",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) VALUES(100,1001,0,0,100,'L083_SINGLE_PKG',1,1,0,1)");
  }

  private static void seedGachaSchema(Database db, int characterId, int tickets) throws Exception {
    exec(db,
        "CREATE TABLE character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
            + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
            + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
            + "grade TEXT, durability REAL DEFAULT 100.0, stack_count INTEGER NOT NULL DEFAULT 1, "
            + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
                + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
                + "VALUES(?,100,0,1,0,?,1,'NORMAL',100.0,?,0,0)")) {
      ps.setInt(1, characterId);
      ps.setString(2, P12GachaBoardService.COST_ITEM_ID);
      ps.setInt(3, tickets);
      ps.executeUpdate();
    }
  }

  private static void seedBingoSchema(Database db, int characterId, int tickets) throws Exception {
    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT)",
        "CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
            + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
            + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 1, "
            + "grade TEXT NOT NULL DEFAULT 'NORMAL', durability REAL NOT NULL DEFAULT 100.0, "
            + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
            + "tab INTEGER NOT NULL DEFAULT 0)",
        "INSERT INTO game_character VALUES (" + characterId + ", 1001, 'BingoHero')");
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
                + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
                + "VALUES(?,100,0,9001,0,?,1,'NORMAL',100.0,?,0,0)")) {
      ps.setInt(1, characterId);
      ps.setString(2, P12BingoEventService.NORMAL_TICKET_ITEM_ID);
      ps.setInt(3, tickets);
      ps.executeUpdate();
    }
  }

  private static void seedStockTablesForPeriodAndLevel(
      Database db, int characterId, int level, long initialGold) throws Exception {
    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)",
        "INSERT INTO game_character(id, account_id, name, level, gold, dia) VALUES ("
            + characterId + ", 1, 'L083Hero', " + level + ", " + initialGold + ", 0)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, durability REAL NOT NULL DEFAULT 100, grade TEXT NOT NULL DEFAULT 'NORMAL', option_choice TEXT NOT NULL DEFAULT '')",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE InventoryExtendLevelInfo(src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)",
        "INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 24, 0)",
        "CREATE TABLE inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)",
        "INSERT INTO inventory_tab_map VALUES ('MATERIAL', 2, 'ROLE')",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)",
        "INSERT INTO ItemInfo VALUES (1, 'Event_Bind_EnhanceStone', 'MATERIAL', 999, 0, 'NORMAL', 0.0)");
  }

  private static void exec(Database db, String... sqls) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : sqls) {
        st.execute(sql);
      }
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "scalar query returned row: " + sql);
      return rs.getLong(1);
    }
  }

  private static void check(boolean condition, String label) {
    ASSERTIONS.incrementAndGet();
    if (!condition) {
      throw new AssertionError("PackageGachaClaimRaceTest failed: " + label);
    }
  }

  private static void shutdownAndClean(
      ExecutorService pool, Database db, Path dbPath, Path dir) throws Exception {
    pool.shutdownNow();
    if (db != null) {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dir);
  }
}
