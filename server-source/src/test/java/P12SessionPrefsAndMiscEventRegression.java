/* 【模块职责】定向回归验证 0xDEDD/0x5C9F 原始配置持久化、0x0F7C 疲劳窗口开关与 0x6008/0x1E9B 事务发奖台账。
 * 【上游入口与下游输出】创建临时 SQLite 库，经 P12WaveRouter 派发并校验数据库状态与 S2C 解码结果。
 * 【线程模型与不变量】覆盖空包不覆盖、只读查询不误写计数、库存满整笔回滚与建表不随业务回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 python3 server-source/build.py，再编译执行本类 main。
 */

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12SessionPrefsService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.progression.social.EventRewardLedgerService;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class P12SessionPrefsAndMiscEventRegression {
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
    CHECKS.incrementAndGet();
  }

  public static void main(String[] args) throws Exception {
    verifySessionPrefsAndFatigueWindow();
    verifyMinimalDbEventLedgerDegradation();
    verifyStockDbEventRewardAndRollback();
    System.out.println(
        "{\"p12SessionPrefsAndMiscEventAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }

  private static Session makeSession(int characterId, long accountId, String account) {
    Session session = new Session("p12-prefs-test-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account(account);
    session.playerSerial(characterId + 1000);
    return session;
  }

  private static Map<String, Object> dispatchReply(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "route handled 0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "single reply for 0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static void dispatchAck(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "ack route handled 0x" + Integer.toHexString(opcode));
    check(sink.isEmpty(), "stateful_ack emits no reply 0x" + Integer.toHexString(opcode));
  }

  private static void verifySessionPrefsAndFatigueWindow() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-p12-prefs-");
    Path dbPath = dir.resolve("prefs.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        Session actor = makeSession(201, 9001L, "PrefsTester");
        byte[] hudPayload = new byte[] {0x01, 0x02, (byte) 0xFE, (byte) 0xFF, 0x10, 0x20, 0x30, 0x40};
        byte[] optionPayload = new PacketWriter()
            .u64(201L)
            .bytes(RoleListBuilder.wstr("PrefsHero"))
            .u16(12)
            .bytes("key=v1;snd=8".getBytes())
            .toByteArray();

        dispatchAck(db, actor, P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET, hudPayload);
        dispatchAck(db, actor, P12EventSessionService.OP_UPDATE_PLAYER_OPTION, optionPayload);
        P12WaveRouter.flushBatchEngine(db);

        // Relogin readback via a fresh DAO instance must restore exact bytes.
        P12WaveStateDao freshDao = new P12WaveStateDao(db);
        String rawStoredHud = freshDao.getPreference(201, "session_pref_dedd", "");
        String rawStoredOpt = freshDao.getPreference(201, "session_pref_5c9f", "");
        check(!"SAVED".equals(rawStoredHud) && !rawStoredHud.isEmpty(), "0xDEDD no longer writes SAVED");
        check(!"SAVED".equals(rawStoredOpt) && !rawStoredOpt.isEmpty(), "0x5C9F no longer writes SAVED");

        Optional<byte[]> restoredHud = P12SessionPrefsService.loadCustomHudOffset(freshDao, 201);
        Optional<byte[]> restoredOpt = P12SessionPrefsService.loadPlayerOption(freshDao, 201);
        check(restoredHud.isPresent() && Arrays.equals(hudPayload, restoredHud.get()),
            "0xDEDD relogin readback exact bytes");
        check(restoredOpt.isPresent() && Arrays.equals(optionPayload, restoredOpt.get()),
            "0x5C9F relogin readback exact bytes");

        // Empty packets must not overwrite valid saved preferences.
        dispatchAck(db, actor, P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET, new byte[0]);
        dispatchAck(db, actor, P12EventSessionService.OP_UPDATE_PLAYER_OPTION, new byte[0]);
        P12WaveRouter.flushBatchEngine(db);

        check(Arrays.equals(hudPayload, P12SessionPrefsService.loadCustomHudOffset(freshDao, 201).orElseThrow()),
            "0xDEDD empty packet preserves previous config");
        check(Arrays.equals(optionPayload, P12SessionPrefsService.loadPlayerOption(freshDao, 201).orElseThrow()),
            "0x5C9F empty packet preserves previous config");

        // Fatigue event (0x0F7C): unconfigured -> false, and strictly read-only.
        Map<String, Object> fatigueUnconfigured =
            dispatchReply(db, actor, P12EventSessionService.OP_EVENT_FATIGUE, new byte[0]);
        check(Boolean.FALSE.equals(fatigueUnconfigured.get("IsActive")), "0x0F7C default false when unconfigured");
        check(freshDao.loadEventProgress(201, "fatigue_event_checks") == 0,
            "0x0F7C does not write fatigue_event_checks");

        long now = System.currentTimeMillis();
        P12WaveStateDao sharedDao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        P12SessionPrefsService.upsertEventWindow(
            sharedDao, P12SessionPrefsService.EVENT_KEY_FATIGUE, true, now - 60_000L, now + 60_000L);
        Map<String, Object> fatigueActive =
            dispatchReply(db, actor, P12EventSessionService.OP_EVENT_FATIGUE, new byte[0]);
        check(Boolean.TRUE.equals(fatigueActive.get("IsActive")), "0x0F7C true inside active window");

        P12SessionPrefsService.upsertEventWindow(
            sharedDao, P12SessionPrefsService.EVENT_KEY_FATIGUE, false, now - 60_000L, now + 60_000L);
        Map<String, Object> fatigueDisabled =
            dispatchReply(db, actor, P12EventSessionService.OP_EVENT_FATIGUE, new byte[0]);
        check(Boolean.FALSE.equals(fatigueDisabled.get("IsActive")), "0x0F7C false when disabled");

        P12SessionPrefsService.upsertEventWindow(
            sharedDao, P12SessionPrefsService.EVENT_KEY_FATIGUE, true, now - 120_000L, now - 60_000L);
        Map<String, Object> fatigueExpired =
            dispatchReply(db, actor, P12EventSessionService.OP_EVENT_FATIGUE, new byte[0]);
        check(Boolean.FALSE.equals(fatigueExpired.get("IsActive")), "0x0F7C false when window expired");
        check(freshDao.loadEventProgress(201, "fatigue_event_checks") == 0,
            "0x0F7C remains read-only after repeated queries");

        P12WaveRouter.flushBatchEngine(db);
        SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(db);
        check(engine != null && engine.errors() == 0L, "zero batch errors in prefs/fatigue test");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTempDb(dir, dbPath);
    }
  }

  private static void verifyMinimalDbEventLedgerDegradation() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-p12-min-event-");
    Path dbPath = dir.resolve("minimal.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        Session actor = makeSession(301, 9002L, "MinimalTester");
        // Empty/malformed packets must safely reject without uncaught exceptions.
        Map<String, Object> emptyLucky =
            dispatchReply(db, actor, P12EventSessionService.OP_EVENT_LUCKY_DRAW, new byte[0]);
        check(((Number) emptyLucky.get("Result")).intValue() != 0, "0x6008 empty packet rejected");
        Map<String, Object> emptyPresent =
            dispatchReply(db, actor, P12EventSessionService.OP_EVENT_PRESENT_READY, new byte[0]);
        check(((Number) emptyPresent.get("Result")).intValue() != 0, "0x1E9B empty packet rejected");

        // Valid 0x6008 in minimal DB degrades to LEDGER_ONLY while keeping count contract.
        byte[] drawBody = new PacketWriter().bytes(RoleListBuilder.wstr("record")).u32(3).toByteArray();
        Map<String, Object> drawReply =
            dispatchReply(db, actor, P12EventSessionService.OP_EVENT_LUCKY_DRAW, drawBody);
        check(((Number) drawReply.get("Result")).intValue() == 0, "0x6008 minimal succeeds");
        check("record".equals(drawReply.get("EventId")), "0x6008 EventId echoed");

        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        check(dao.loadEventProgress(301, "lucky_draw:record") == 3, "0x6008 progress=3");
        check(EventRewardLedgerService.countLedgerRows(dao, 301, P12EventSessionService.OP_EVENT_LUCKY_DRAW) == 1,
            "0x6008 ledger row recorded");

        // Overflow must reject and keep both progress and ledger unchanged.
        byte[] overflowBody =
            new PacketWriter().bytes(RoleListBuilder.wstr("record")).u32(Integer.MAX_VALUE).toByteArray();
        Map<String, Object> overflowReply =
            dispatchReply(db, actor, P12EventSessionService.OP_EVENT_LUCKY_DRAW, overflowBody);
        check(((Number) overflowReply.get("Result")).intValue() != 0, "0x6008 overflow rejected");
        check(dao.loadEventProgress(301, "lucky_draw:record") == 3, "0x6008 overflow kept progress=3");
        check(EventRewardLedgerService.countLedgerRows(dao, 301, P12EventSessionService.OP_EVENT_LUCKY_DRAW) == 1,
            "0x6008 overflow did not insert ledger row");

        // Valid 0x1E9B preserves TargetOidPlayer and ReceiveCount wire contract.
        byte[] presentBody = new PacketWriter().u64(556677L).u32(3).toByteArray();
        Map<String, Object> presentReply =
            dispatchReply(db, actor, P12EventSessionService.OP_EVENT_PRESENT_READY, presentBody);
        check(((Number) presentReply.get("Result")).intValue() == 0, "0x1E9B minimal succeeds");
        check(((Number) presentReply.get("TargetOidPlayer")).longValue() == 556677L,
            "0x1E9B TargetOidPlayer=556677");
        check(((Number) presentReply.get("ReceiveCount")).intValue() == 3, "0x1E9B ReceiveCount=3");
        check(dao.loadEventProgress(301, "event_present_ready") == 3, "0x1E9B progress=3");
        check(EventRewardLedgerService.countLedgerRows(dao, 301, P12EventSessionService.OP_EVENT_PRESENT_READY) == 1,
            "0x1E9B ledger row recorded");
        check(EventRewardLedgerService.STATUS_LEDGER_ONLY.equals(
            queryLedgerStatus(db, 301, P12EventSessionService.OP_EVENT_PRESENT_READY)),
            "0x1E9B minimal DB status is LEDGER_ONLY");

        P12WaveRouter.flushBatchEngine(db);
        check(P12WaveRouter.batchEngineFor(db).errors() == 0L, "zero batch errors in minimal DB test");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTempDb(dir, dbPath);
    }
  }

  private static void verifyStockDbEventRewardAndRollback() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-p12-stock-event-");
    Path dbPath = dir.resolve("stock.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedStockInventoryDb(db, 401, 5);
        Session actor = makeSession(401, 9003L, "StockTester");
        P12WaveStateDao dao = new P12WaveStateDao(db);

        // 0x6008 grants 3 real items + ledger + progress atomically.
        byte[] drawBody = new PacketWriter().bytes(RoleListBuilder.wstr("spring")).u32(3).toByteArray();
        Map<String, Object> drawReply =
            dispatchReply(db, actor, P12EventSessionService.OP_EVENT_LUCKY_DRAW, drawBody);
        check(((Number) drawReply.get("Result")).intValue() == 0, "0x6008 stock grant succeeds");
        check(dao.loadEventProgress(401, "lucky_draw:spring") == 3, "0x6008 stock progress=3");
        check(countItem(db, 401, EventRewardLedgerService.DEFAULT_REWARD_ITEM_ID) == 3L,
            "0x6008 granted 3 items to character_inventory");
        check(EventRewardLedgerService.STATUS_GRANTED.equals(
            queryLedgerStatus(db, 401, P12EventSessionService.OP_EVENT_LUCKY_DRAW)),
            "0x6008 ledger status is GRANTED");

        // 0x1E9B grants 2 more items (reaches MaxPossessionLimit=5).
        byte[] presentBody = new PacketWriter().u64(556677L).u32(2).toByteArray();
        Map<String, Object> presentReply =
            dispatchReply(db, actor, P12EventSessionService.OP_EVENT_PRESENT_READY, presentBody);
        check(((Number) presentReply.get("Result")).intValue() == 0, "0x1E9B stock grant succeeds");
        check(dao.loadEventProgress(401, "event_present_ready") == 2, "0x1E9B stock progress=2");
        check(countItem(db, 401, EventRewardLedgerService.DEFAULT_REWARD_ITEM_ID) == 5L,
            "0x1E9B granted 2 items (total 5)");
        check(EventRewardLedgerService.STATUS_GRANTED.equals(
            queryLedgerStatus(db, 401, P12EventSessionService.OP_EVENT_PRESENT_READY)),
            "0x1E9B ledger status is GRANTED");

        // Exceeding MaxPossessionLimit=5 triggers RewardInventory.Full -> full atomic rollback.
        byte[] overLimitDraw = new PacketWriter().bytes(RoleListBuilder.wstr("spring")).u32(1).toByteArray();
        Map<String, Object> rejectedDraw =
            dispatchReply(db, actor, P12EventSessionService.OP_EVENT_LUCKY_DRAW, overLimitDraw);
        check(((Number) rejectedDraw.get("Result")).intValue() != 0, "0x6008 rejected when inventory full");
        check(dao.loadEventProgress(401, "lucky_draw:spring") == 3,
            "0x6008 rollback preserved progress=3");
        check(EventRewardLedgerService.countLedgerRows(dao, 401, P12EventSessionService.OP_EVENT_LUCKY_DRAW) == 1,
            "0x6008 rollback did not add ledger row");
        check(countItem(db, 401, EventRewardLedgerService.DEFAULT_REWARD_ITEM_ID) == 5L,
            "0x6008 rollback preserved inventory count=5");

        byte[] overLimitPresent = new PacketWriter().u64(556677L).u32(1).toByteArray();
        Map<String, Object> rejectedPresent =
            dispatchReply(db, actor, P12EventSessionService.OP_EVENT_PRESENT_READY, overLimitPresent);
        check(((Number) rejectedPresent.get("Result")).intValue() != 0, "0x1E9B rejected when inventory full");
        check(dao.loadEventProgress(401, "event_present_ready") == 2,
            "0x1E9B rollback preserved progress=2");
        check(EventRewardLedgerService.countLedgerRows(dao, 401, P12EventSessionService.OP_EVENT_PRESENT_READY) == 1,
            "0x1E9B rollback did not add ledger row");
        check(countItem(db, 401, EventRewardLedgerService.DEFAULT_REWARD_ITEM_ID) == 5L,
            "0x1E9B rollback preserved inventory count=5");

        P12WaveRouter.flushBatchEngine(db);
        check(P12WaveRouter.batchEngineFor(db).errors() == 0L, "zero batch errors in stock DB test");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTempDb(dir, dbPath);
    }
  }

  private static void seedStockInventoryDb(Database db, int characterId, int maxPossessionLimit)
      throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login) VALUES(9003,'StockTester')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,gold) "
          + "VALUES(" + characterId + ",9003,0,'StockHero',50,10000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,"
              + "slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,"
              + "item_serial_hi INTEGER NOT NULL DEFAULT 0,"
              + "item_id TEXT NOT NULL,"
              + "item_row_id INTEGER NOT NULL DEFAULT 1,"
              + "grade TEXT NOT NULL DEFAULT 'Common',"
              + "durability REAL NOT NULL DEFAULT 100.0,"
              + "stack_count INTEGER NOT NULL DEFAULT 1,"
              + "equipped INTEGER NOT NULL DEFAULT 0,"
              + "tab INTEGER NOT NULL DEFAULT 0,"
              + "option_choice TEXT DEFAULT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
              + "character_id INTEGER PRIMARY KEY,"
              + "paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo ("
              + "ExpandLevel INTEGER,"
              + "SlotSize INTEGER,"
              + "CashInventoryNumber INTEGER,"
              + "src_file TEXT)");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map ("
              + "code TEXT PRIMARY KEY,"
              + "tab_value INTEGER NOT NULL,"
              + "scope TEXT NOT NULL DEFAULT 'ROLE')");
      st.execute("INSERT OR REPLACE INTO inventory_tab_map(code,tab_value,scope) VALUES('CONSUME_TAB',1,'ROLE')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo ("
              + "row_id INTEGER PRIMARY KEY,"
              + "Id TEXT NOT NULL,"
              + "InventoryTab TEXT NOT NULL,"
              + "MaxStackCount INTEGER NOT NULL,"
              + "MaxPossessionLimit INTEGER NOT NULL,"
              + "Grade TEXT NOT NULL,"
              + "EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit,Grade,EquipInfo_MaxDurability) "
              + "VALUES(7001,'"
              + EventRewardLedgerService.DEFAULT_REWARD_ITEM_ID
              + "','CONSUME_TAB',99,"
              + maxPossessionLimit
              + ",'Rare',0.0)");
    }
  }

  private static long countItem(Database db, int characterId, String itemId) throws Exception {
    try (Connection conn = db.open()) {
      return RewardInventory.count(conn, characterId, itemId);
    }
  }

  private static String queryLedgerStatus(Database db, int characterId, int opcode) throws Exception {
    String sql =
        "SELECT grant_status FROM p12_event_reward_ledger "
            + "WHERE character_id=? AND opcode=? ORDER BY ledger_id DESC LIMIT 1";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, opcode);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "expected ledger row for opcode 0x" + Integer.toHexString(opcode));
        return rs.getString(1);
      }
    }
  }

  private static void deleteTempDb(Path dir, Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dir);
  }
}
