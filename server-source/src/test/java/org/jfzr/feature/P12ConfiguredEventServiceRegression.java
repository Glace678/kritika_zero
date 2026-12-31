/* 【模块职责】端到端回归验证 P12EventSessionService 接管的五条活动路由配置驱动、真实发奖、回滚与 06:00 CST 日切。
 * 【上游入口与下游输出】在独立临时 SQLite 库上调用 P12WaveRouter 与 P12ConfiguredEventService，校验二进制回包、库存、金币与台账。
 * 【线程模型与不变量】仅操作临时目录库并在结束时关闭批处理引擎和清理文件；所有断言验证真实数据库落盘。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 P12ConfiguredEventService 或 P12EventRewardSupport 后运行本类 main。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class P12ConfiguredEventServiceRegression {
  private static final AtomicInteger CHECKS = new AtomicInteger();
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static final int REWARD_INDEXES_TAG16 = 43666;

  private P12ConfiguredEventServiceRegression() {}

  private static final class MutableClock extends Clock {
    private Instant now;

    MutableClock(Instant initial) {
      this.now = initial;
    }

    void set(Instant next) {
      this.now = next;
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
      return now;
    }
  }

  private record LuckyDrawWireReply(int result, String eventId, List<Integer> rewardIndexes) {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no rows: " + sql);
      return rs.getLong(1);
    }
  }

  private static Session makeSession(int charId, long accountId, String account) {
    Session session = new Session("p12-cfg-event-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.account(account);
    session.playerSerial(charId + 5000);
    return session;
  }

  private static void seedFullSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, gold INTEGER, dia INTEGER DEFAULT 0, delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
    exec(db, "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL)");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, option_choice TEXT, UNIQUE(character_id, tab, slot_index))");
    exec(db, "CREATE TABLE p12_friend_relation(character_id INTEGER NOT NULL, target_name TEXT NOT NULL, relation_type TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, target_name, relation_type))");
    exec(db, "INSERT INTO account(id,login,banned) VALUES(1001,'Alice',0),(1002,'Bob',0),(1003,'Charlie',0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,level,gold,dia,delete_at,updated_at) VALUES"
        + "(101,1001,'AliceMain',40,10000,0,NULL,'2026-04-01 00:00:00'),"
        + "(104,1001,'AliceAlt',35,5000,0,NULL,'2026-04-01 00:00:00'),"
        + "(102,1002,'BobMain',35,5000,0,NULL,'2026-04-01 00:00:00'),"
        + "(103,1003,'CharlieFull',30,5000,0,NULL,'2026-04-01 00:00:00')");
    exec(db, "INSERT INTO p12_friend_relation VALUES"
        + "(101,'BobMain','FRIEND','',1),(102,'AliceMain','FRIEND','',1),"
        + "(102,'CharlieFull','FRIEND','',1),(103,'BobMain','FRIEND','',1)");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
    exec(db, "INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
    exec(db, "INSERT INTO ItemInfo VALUES(5, 'Event_Bind_EnhanceStone', 'CONSUME_TAB', 99, 5, 'MIDDLE', 0.0)");
    exec(db, "INSERT INTO ItemInfo VALUES(6, 'Consume_FatiguePotion_Event', 'CONSUME_TAB', 99, 20, 'MIDDLE', 0.0)");
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice) "
        + "VALUES(103,1,0,9001,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,5,0,1,'')");
  }

  private static long invTotal(Database db, int charId) throws Exception {
    return queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=" + charId);
  }

  private static long goldOf(Database db, int charId) throws Exception {
    return queryLong(db, "SELECT gold FROM game_character WHERE id=" + charId);
  }

  private static Packet dispatchRaw(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "expected 1 reply for 0x" + Integer.toHexString(opcode));
    return sink.getFirst();
  }

  private static Map<String, Object> dispatchAndDecode(Database db, Session session, int opcode, byte[] body) {
    Packet reply = dispatchRaw(db, session, opcode, body);
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
  }

  private static LuckyDrawWireReply decodeLuckyDrawReply(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int result = (int) reader.u32();
    int codeUnits = reader.u16();
    byte[] rawStr = reader.bytes(codeUnits * 2);
    String eventId = new String(rawStr, 0, rawStr.length - 2, StandardCharsets.UTF_16LE);
    int tag16 = reader.u16();
    int type16 = reader.u16();
    check(tag16 == REWARD_INDEXES_TAG16 && type16 == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        "0x6008 RewardIndexes array header mismatch");
    int count = (int) reader.u32();
    List<Integer> indexes = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      indexes.add((int) reader.u32());
    }
    check(reader.remaining() == 0, "0x6008 reply unread bytes: " + reader.remaining());
    return new LuckyDrawWireReply(result, eventId, List.copyOf(indexes));
  }

  private static void testFailClosedUnconfigured(Database db) throws Exception {
    Session alice = makeSession(101, 1001L, "Alice");
    long inv101 = invTotal(db, 101);
    long inv102 = invTotal(db, 102);
    long gold101 = goldOf(db, 101);
    long gold102 = goldOf(db, 102);

    Map<String, Object> v1 = dispatchAndDecode(
        db, alice, P12EventSessionService.OP_SCHOOL_ATTENDANCE_V1, new byte[0]);
    check(((Number) v1.get("Result")).intValue() != 0, "unconfigured 0xD634 rejected");

    for (String compatSchool : List.of("Campus", "P12_SCHOOL_ATTENDANCE_DEFAULT")) {
      Map<String, Object> v2 = dispatchAndDecode(
          db, alice, P12EventSessionService.OP_SCHOOL_ATTENDANCE_V2, RoleListBuilder.wstr(compatSchool));
      check(((Number) v2.get("Result")).intValue() != 0,
          "unconfigured 0x8E56(" + compatSchool + ") rejected");
    }

    for (String compatDraw : List.of("record", "P12_LUCKY_DRAW_DEFAULT")) {
      byte[] draw1 = new PacketWriter().bytes(RoleListBuilder.wstr(compatDraw)).u32(1).toByteArray();
      LuckyDrawWireReply drawReply = decodeLuckyDrawReply(
          dispatchRaw(db, alice, P12EventSessionService.OP_EVENT_LUCKY_DRAW, draw1).body());
      check(drawReply.result() != 0 && drawReply.rewardIndexes().isEmpty(),
          "unconfigured 0x6008(" + compatDraw + ") rejected");
    }

    byte[] present1 = new PacketWriter().u64(102L).u32(1).toByteArray();
    Map<String, Object> presentReply = dispatchAndDecode(
        db, alice, P12EventSessionService.OP_EVENT_PRESENT_READY, present1);
    check(((Number) presentReply.get("Result")).intValue() != 0, "unconfigured 0x1E9B rejected");

    check(invTotal(db, 101) == inv101 && invTotal(db, 102) == inv102,
        "fail-closed rejections wrote 0 inventory");
    check(goldOf(db, 101) == gold101 && goldOf(db, 102) == gold102,
        "fail-closed rejections wrote 0 gold");
    check(queryLong(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN "
        + "('p12_event_config','p14_school_attendance','p12_event_daily_participation','p12_event_reward_ledger')") == 0,
        "fail-closed rejections created 0 event tables");
  }

  private static void testSchoolAttendance(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    Session alice = makeSession(101, 1001L, "Alice");
    Session aliceAlt = makeSession(104, 1001L, "Alice");
    Session charlie = makeSession(103, 1003L, "Charlie");

    // Unconfigured Spring2026 rejected.
    Map<String, Object> unconfigured = dispatchAndDecode(
        db, alice, P12EventSessionService.OP_SCHOOL_ATTENDANCE_V2, RoleListBuilder.wstr("Spring2026"));
    check(((Number) unconfigured.get("Result")).intValue() != 0, "unconfigured school:Spring2026 rejected");

    // Configure school:Spring2026 active -> succeeds with invDelta + goldDelta > 0.
    long now = System.currentTimeMillis();
    P12EventConfigStore.configureWindow(dao, "school:Spring2026", true, now - 60_000L, now + 60_000L);
    long invBefore = invTotal(db, 101);
    long goldBefore = goldOf(db, 101);
    Map<String, Object> v2Reply = dispatchAndDecode(
        db, alice, P12EventSessionService.OP_SCHOOL_ATTENDANCE_V2, RoleListBuilder.wstr("Spring2026"));
    check(((Number) v2Reply.get("Result")).intValue() == 0, "school:Spring2026 Result=0");
    check(((Number) v2Reply.get("AccountAttendCount")).intValue() == 1, "school:Spring2026 AccountAttendCount=1");
    check("Spring2026".equals(v2Reply.get("EventId")), "school:Spring2026 EventId preserved");
    long invDelta = invTotal(db, 101) - invBefore;
    long goldDelta = goldOf(db, 101) - goldBefore;
    check(invDelta > 0 && goldDelta > 0 && (invDelta + goldDelta) > 0, "0x8E56 granted real item + gold");

    // Same-account same-day duplicate rejected via alt character.
    Map<String, Object> dupReply = dispatchAndDecode(
        db, aliceAlt, P12EventSessionService.OP_SCHOOL_ATTENDANCE_V2, RoleListBuilder.wstr("Spring2026"));
    check(((Number) dupReply.get("Result")).intValue() != 0, "0x8E56 same-account same-day rejected");

    // Full inventory rollback for Charlie (at MaxPossessionLimit=5).
    Map<String, Object> fullReply = dispatchAndDecode(
        db, charlie, P12EventSessionService.OP_SCHOOL_ATTENDANCE_V2, RoleListBuilder.wstr("Spring2026"));
    check(((Number) fullReply.get("Result")).intValue() != 0, "0x8E56 full inventory rejected");
    check(queryLong(db, "SELECT count(*) FROM p14_school_attendance WHERE account_id=1003") == 0,
        "0x8E56 rollback kept p14_school_attendance clean");

    // V1 0xD634 requires explicit school:default window, grants real reward & deduplicates.
    P12EventConfigStore.configureWindow(
        dao, P12ConfiguredEventService.SCHOOL_DEFAULT_KEY, true, now - 60_000L, now + 60_000L);
    long v1InvBefore = invTotal(db, 101);
    long v1GoldBefore = goldOf(db, 101);
    Map<String, Object> v1Reply = dispatchAndDecode(
        db, alice, P12EventSessionService.OP_SCHOOL_ATTENDANCE_V1, new byte[0]);
    check(((Number) v1Reply.get("Result")).intValue() == 0, "0xD634 Result=0");
    check(((Number) v1Reply.get("AccountAttendCount")).intValue() == 1, "0xD634 AccountAttendCount=1");
    check((invTotal(db, 101) - v1InvBefore) + (goldOf(db, 101) - v1GoldBefore) > 0, "0xD634 granted reward");
    Map<String, Object> v1Dup = dispatchAndDecode(
        db, alice, P12EventSessionService.OP_SCHOOL_ATTENDANCE_V1, new byte[0]);
    check(((Number) v1Dup.get("Result")).intValue() != 0, "0xD634 same-day duplicate rejected");

    // Explicitly disabled compat key "Campus" is rejected.
    P12EventConfigStore.configureWindow(dao, "school:Campus", false, now - 60_000L, now + 60_000L);
    Map<String, Object> disabledCampus = dispatchAndDecode(
        db, alice, P12EventSessionService.OP_SCHOOL_ATTENDANCE_V2, RoleListBuilder.wstr("Campus"));
    check(((Number) disabledCampus.get("Result")).intValue() != 0, "explicitly disabled school:Campus rejected");
  }

  private static void testLuckyDraw(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    Session alice = makeSession(101, 1001L, "Alice");
    Session charlie = makeSession(103, 1003L, "Charlie");
    long now = System.currentTimeMillis();
    P12EventConfigStore.configureWindow(dao, "lucky_draw:SpringDraw", true, now - 60_000L, now + 60_000L);

    // Draw 2 -> RewardIndexes size == 2 == invDelta.
    long invBefore = invTotal(db, 101);
    long goldBefore = goldOf(db, 101);
    byte[] draw2 = new PacketWriter().bytes(RoleListBuilder.wstr("SpringDraw")).u32(2).toByteArray();
    LuckyDrawWireReply reply2 = decodeLuckyDrawReply(
        dispatchRaw(db, alice, P12EventSessionService.OP_EVENT_LUCKY_DRAW, draw2).body());
    check(reply2.result() == 0 && "SpringDraw".equals(reply2.eventId()), "0x6008 draw2 Result=0");
    check(reply2.rewardIndexes().size() == 2, "0x6008 RewardIndexes size=2");
    check(invTotal(db, 101) - invBefore == 2, "0x6008 invDelta matches RewardIndexes size=2");
    check(goldOf(db, 101) > goldBefore, "0x6008 gold bonus granted");
    check(queryLong(db, "SELECT count(*) FROM p12_event_reward_ledger WHERE character_id=101 "
        + "AND opcode=" + P12EventSessionService.OP_EVENT_LUCKY_DRAW
        + " AND grant_status='GRANTED' AND reward_qty=2 AND claim_count=2") == 1,
        "0x6008 GRANTED ledger matches qty=2");

    // Request 5 when remaining daily quota is 1 -> clamped to 1, RewardIndexes size == 1 == invDelta.
    long invBefore2 = invTotal(db, 101);
    byte[] draw5 = new PacketWriter().bytes(RoleListBuilder.wstr("SpringDraw")).u32(5).toByteArray();
    LuckyDrawWireReply replyClamped = decodeLuckyDrawReply(
        dispatchRaw(db, alice, P12EventSessionService.OP_EVENT_LUCKY_DRAW, draw5).body());
    check(replyClamped.result() == 0 && replyClamped.rewardIndexes().size() == 1, "0x6008 clamped to remaining 1");
    check(invTotal(db, 101) - invBefore2 == 1, "0x6008 clamped invDelta=1");

    // Exhausted daily quota rejected.
    LuckyDrawWireReply replyExhausted = decodeLuckyDrawReply(
        dispatchRaw(db, alice, P12EventSessionService.OP_EVENT_LUCKY_DRAW, draw2).body());
    check(replyExhausted.result() != 0 && replyExhausted.rewardIndexes().isEmpty(), "0x6008 exhausted rejected");

    // Bag-full rollback for Charlie.
    LuckyDrawWireReply replyFull = decodeLuckyDrawReply(
        dispatchRaw(db, charlie, P12EventSessionService.OP_EVENT_LUCKY_DRAW, draw2).body());
    check(replyFull.result() != 0, "0x6008 bag-full rejected");
    check(queryLong(db, "SELECT count(*) FROM p12_event_reward_ledger WHERE character_id=103") == 0,
        "0x6008 bag-full wrote 0 ledger rows");
    check(invTotal(db, 103) == 5, "0x6008 bag-full kept inventory at 5");
  }

  private static void testLuckyDrawNoSilentLedgerOnly() throws Exception {
    Path dir = Files.createTempDirectory("p12-no-ledger-only-");
    Path dbPath = dir.resolve("no_items.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, gold INTEGER)");
        exec(db, "INSERT INTO game_character VALUES(201, 2001, 'NoCatalogHero', 40, 1000)");
        Session hero = makeSession(201, 2001L, "NoCatalog");
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        long now = System.currentTimeMillis();
        P12EventConfigStore.configureWindow(dao, "lucky_draw:record", true, now - 60_000L, now + 60_000L);
        byte[] draw1 = new PacketWriter().bytes(RoleListBuilder.wstr("record")).u32(1).toByteArray();
        LuckyDrawWireReply reply = decodeLuckyDrawReply(
            dispatchRaw(db, hero, P12EventSessionService.OP_EVENT_LUCKY_DRAW, draw1).body());
        check(reply.result() != 0, "0x6008 rejects when ItemInfo catalog missing");
        check(queryLong(db, "SELECT count(*) FROM p12_event_reward_ledger WHERE character_id=201") == 0,
            "0x6008 never writes LEDGER_ONLY(qty=0)");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTempDb(dir, dbPath);
    }
  }

  private static void testPresentReady(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    Session alice = makeSession(101, 1001L, "Alice");
    Session bob = makeSession(102, 1002L, "Bob");
    long now = System.currentTimeMillis();
    P12EventConfigStore.configureWindow(
        dao, P12ConfiguredEventService.PRESENT_READY_EVENT_KEY, true, now - 60_000L, now + 60_000L);

    // Request 5 -> server-authoritative daily cap 3; ReceiveCount == invDelta == ledger == 3.
    long bobInvBefore = invTotal(db, 102);
    byte[] req5 = new PacketWriter().u64(102L).u32(5).toByteArray();
    Map<String, Object> reply = dispatchAndDecode(
        db, alice, P12EventSessionService.OP_EVENT_PRESENT_READY, req5);
    check(((Number) reply.get("Result")).intValue() == 0, "0x1E9B Result=0");
    check(((Number) reply.get("TargetOidPlayer")).longValue() == 102L, "0x1E9B TargetOidPlayer=102");
    int receiveCount = ((Number) reply.get("ReceiveCount")).intValue();
    long bobInvDelta = invTotal(db, 102) - bobInvBefore;
    check(receiveCount == 3 && bobInvDelta == 3, "0x1E9B ReceiveCount=3 equals real invDelta=3");
    check(queryLong(db, "SELECT count(*) FROM p12_event_reward_ledger WHERE character_id=101 "
        + "AND opcode=" + P12EventSessionService.OP_EVENT_PRESENT_READY
        + " AND claim_count=3 AND reward_qty=3 AND grant_status='GRANTED'") == 1,
        "0x1E9B ledger claim_count & reward_qty match ReceiveCount=3");

    // Same-day repeat rejected.
    Map<String, Object> dupReply = dispatchAndDecode(
        db, alice, P12EventSessionService.OP_EVENT_PRESENT_READY, req5);
    check(((Number) dupReply.get("Result")).intValue() != 0, "0x1E9B same-day repeat rejected");

    // Full recipient rollback.
    byte[] toFull = new PacketWriter().u64(103L).u32(2).toByteArray();
    Map<String, Object> fullReply = dispatchAndDecode(
        db, bob, P12EventSessionService.OP_EVENT_PRESENT_READY, toFull);
    check(((Number) fullReply.get("Result")).intValue() != 0, "0x1E9B full recipient rejected");
    check(dao.loadEventProgress(102, P12ConfiguredEventService.PRESENT_READY_EVENT_KEY) == 0,
        "0x1E9B rollback kept progress=0");

    // Explicitly disabled in P12EventConfigStore -> rejected.
    P12EventConfigStore.configureWindow(
        dao, P12ConfiguredEventService.PRESENT_READY_EVENT_KEY, false, now - 60_000L, now + 60_000L);
    Map<String, Object> disabled = dispatchAndDecode(
        db, bob, P12EventSessionService.OP_EVENT_PRESENT_READY, new PacketWriter().u64(102L).u32(1).toByteArray());
    check(((Number) disabled.get("Result")).intValue() != 0, "0x1E9B disabled event rejected");
  }

  private static void testPresentReadyHardening(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    long now = System.currentTimeMillis();
    P12EventConfigStore.configureWindow(
        dao, P12ConfiguredEventService.PRESENT_READY_EVENT_KEY, true, now - 60_000L, now + 60_000L);

    exec(db, "INSERT INTO account(id,login,banned) VALUES"
        + "(1004,'FarmerAcct',0),(1005,'FriendA',0),(1006,'FriendB',0),"
        + "(1007,'RecipientAcct',0),(1008,'StrangerAcct',0),(1009,'RaceAcct',0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,level,gold,dia,delete_at,updated_at) VALUES"
        + "(111,1004,'FarmLv1A',1,1000,0,NULL,'2026-04-01 00:00:00'),"
        + "(112,1004,'FarmLv1B',1,1000,0,NULL,'2026-04-01 00:00:00'),"
        + "(113,1004,'FarmLv1C',1,1000,0,NULL,'2026-04-01 00:00:00'),"
        + "(114,1004,'FarmLv1D',1,1000,0,NULL,'2026-04-01 00:00:00'),"
        + "(115,1004,'FarmMain',40,1000,0,NULL,'2026-04-01 00:00:00'),"
        + "(116,1005,'FriendAChar',40,1000,0,NULL,'2026-04-01 00:00:00'),"
        + "(117,1006,'FriendBChar',40,1000,0,NULL,'2026-04-01 00:00:00'),"
        + "(118,1007,'TargetHero',40,1000,0,NULL,'2026-04-01 00:00:00'),"
        + "(119,1008,'StrangerChar',40,1000,0,NULL,'2026-04-01 00:00:00'),"
        + "(120,1009,'RaceCharA',40,1000,0,NULL,'2026-04-01 00:00:00'),"
        + "(121,1009,'RaceCharB',40,1000,0,NULL,'2026-04-01 00:00:00'),"
        + "(122,1009,'RaceTarget',40,1000,0,NULL,'2026-04-01 00:00:00')");
    exec(db, "INSERT INTO p12_friend_relation VALUES"
        + "(116,'TargetHero','FRIEND','',1),(118,'FriendAChar','FRIEND','',1),"
        + "(117,'TargetHero','FRIEND','',1),(118,'FriendBChar','FRIEND','',1)");

    // 1. Lv1 split-request tier cap: daily total cap is 1; second requestedCount=1 rejected.
    Session farmLv1A = makeSession(111, 1004L, "FarmerAcct");
    byte[] toFarmMain1 = new PacketWriter().u64(115L).u32(1).toByteArray();
    Map<String, Object> lv1First = dispatchAndDecode(
        db, farmLv1A, P12EventSessionService.OP_EVENT_PRESENT_READY, toFarmMain1);
    check(((Number) lv1First.get("Result")).intValue() == 0
        && ((Number) lv1First.get("ReceiveCount")).intValue() == 1,
        "0x1E9B Lv1 first request grants 1");
    Map<String, Object> lv1Second = dispatchAndDecode(
        db, farmLv1A, P12EventSessionService.OP_EVENT_PRESENT_READY, toFarmMain1);
    check(((Number) lv1Second.get("Result")).intValue() != 0,
        "0x1E9B Lv1 second split request rejected by daily tier cap");

    // 2. Same-account multi-alt farming cap: 3 alts succeed (1 each), 4th alt rejected by account/recipient cap 3.
    Session farmLv1B = makeSession(112, 1004L, "FarmerAcct");
    Session farmLv1C = makeSession(113, 1004L, "FarmerAcct");
    Session farmLv1D = makeSession(114, 1004L, "FarmerAcct");
    check(((Number) dispatchAndDecode(db, farmLv1B, P12EventSessionService.OP_EVENT_PRESENT_READY, toFarmMain1).get("Result")).intValue() == 0,
        "0x1E9B alt B grants 1 (total 2)");
    check(((Number) dispatchAndDecode(db, farmLv1C, P12EventSessionService.OP_EVENT_PRESENT_READY, toFarmMain1).get("Result")).intValue() == 0,
        "0x1E9B alt C grants 1 (total 3)");
    check(((Number) dispatchAndDecode(db, farmLv1D, P12EventSessionService.OP_EVENT_PRESENT_READY, toFarmMain1).get("Result")).intValue() != 0,
        "0x1E9B alt D rejected at account/recipient daily cap 3");
    check(invTotal(db, 115) == 3, "0x1E9B FarmMain received strictly 3 items");

    // 3. Multi-account friends to same recipient: recipient daily cap 3 enforced across distinct accounts.
    Session friendA = makeSession(116, 1005L, "FriendA");
    Session friendB = makeSession(117, 1006L, "FriendB");
    Map<String, Object> friendAReply = dispatchAndDecode(
        db, friendA, P12EventSessionService.OP_EVENT_PRESENT_READY, new PacketWriter().u64(118L).u32(2).toByteArray());
    check(((Number) friendAReply.get("Result")).intValue() == 0
        && ((Number) friendAReply.get("ReceiveCount")).intValue() == 2,
        "0x1E9B FriendA grants 2 to TargetHero");
    // Direct service call verifies TARGET_STOCK_ITEMS_SYNC_KEY is emitted for cross-character online sync.
    Map<String, Object> syncOverrides = new LinkedHashMap<>();
    P12ConfiguredEventService.defaultInstance().handlePresentReady(
        dao,
        117,
        new Packet(P12EventSessionService.OP_EVENT_PRESENT_READY, new PacketWriter().u64(118L).u32(3).toByteArray()),
        syncOverrides);
    check(((Number) syncOverrides.get("ReceiveCount")).intValue() == 1,
        "0x1E9B FriendB clamped to remaining recipient cap 1");
    Object targetSyncObj = syncOverrides.get(P12EventRewardSupport.TARGET_STOCK_ITEMS_SYNC_KEY);
    check(targetSyncObj instanceof P12EventRewardSupport.TargetInventorySync targetSync
        && targetSync.targetOwner() == 118L
        && !targetSync.changes().isEmpty(),
        "0x1E9B cross-character gift emits target online inventory sync payload");
    Map<String, Object> friendBExtra = dispatchAndDecode(
        db, friendB, P12EventSessionService.OP_EVENT_PRESENT_READY, new PacketWriter().u64(118L).u32(1).toByteArray());
    check(((Number) friendBExtra.get("Result")).intValue() != 0,
        "0x1E9B recipient daily cap 3 blocks further gifts");
    check(invTotal(db, 118) == 3, "0x1E9B TargetHero total received strictly 3");

    // 4. Stranger injection blocked (including one-way non-reciprocal friend and blocked friend).
    Session stranger = makeSession(119, 1008L, "StrangerAcct");
    long targetBeforeStranger = invTotal(db, 118);
    Map<String, Object> strangerReply = dispatchAndDecode(
        db, stranger, P12EventSessionService.OP_EVENT_PRESENT_READY, new PacketWriter().u64(118L).u32(1).toByteArray());
    check(((Number) strangerReply.get("Result")).intValue() != 0, "0x1E9B stranger injection rejected");
    exec(db, "INSERT INTO p12_friend_relation VALUES(119,'TargetHero','FRIEND','',1)");
    Map<String, Object> oneWayReply = dispatchAndDecode(
        db, stranger, P12EventSessionService.OP_EVENT_PRESENT_READY, new PacketWriter().u64(118L).u32(1).toByteArray());
    check(((Number) oneWayReply.get("Result")).intValue() != 0, "0x1E9B one-way friend rejected");
    exec(db, "INSERT INTO p12_friend_relation VALUES(118,'StrangerChar','FRIEND','',1),(118,'StrangerChar','BLOCKED','',1)");
    Map<String, Object> blockedReply = dispatchAndDecode(
        db, stranger, P12EventSessionService.OP_EVENT_PRESENT_READY, new PacketWriter().u64(118L).u32(1).toByteArray());
    check(((Number) blockedReply.get("Result")).intValue() != 0, "0x1E9B blocked friend rejected");
    check(invTotal(db, 118) == targetBeforeStranger, "0x1E9B stranger/blocked left target inventory unchanged");
    check(queryLong(db, "SELECT count(*) FROM p12_event_reward_ledger WHERE character_id=119") == 0,
        "0x1E9B stranger/blocked wrote 0 ledger rows");

    // 4b. Same-account daily cap across distinct recipients (AliceAlt 104 blocked after AliceMain 101 sent 3).
    Session aliceAlt = makeSession(104, 1001L, "Alice");
    Map<String, Object> altAcrossRecipients = dispatchAndDecode(
        db, aliceAlt, P12EventSessionService.OP_EVENT_PRESENT_READY, new PacketWriter().u64(104L).u32(1).toByteArray());
    check(((Number) altAcrossRecipients.get("Result")).intValue() != 0,
        "0x1E9B same-account alt rejected across different recipients after account cap 3");

    // 5. Concurrent replay across 8 threads (two same-account senders targeting RaceTarget 122).
    Session raceA = makeSession(120, 1009L, "RaceAcct");
    Session raceB = makeSession(121, 1009L, "RaceAcct");
    int threads = 8;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<Integer>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        Session actor = (i % 2 == 0) ? raceA : raceB;
        futures.add(pool.submit(() -> {
          ready.countDown();
          start.await();
          Map<String, Object> res = dispatchAndDecode(
              db, actor, P12EventSessionService.OP_EVENT_PRESENT_READY,
              new PacketWriter().u64(122L).u32(2).toByteArray());
          return ((Number) res.get("Result")).intValue() == 0
              ? ((Number) res.get("ReceiveCount")).intValue()
              : 0;
        }));
      }
      ready.await();
      start.countDown();
      int totalGranted = 0;
      for (Future<Integer> future : futures) {
        totalGranted += future.get();
      }
      check(totalGranted == 3, "0x1E9B concurrent total ReceiveCount == 3, got " + totalGranted);
      check(invTotal(db, 122) == 3, "0x1E9B concurrent RaceTarget inventory == 3");
      check(queryLong(db, "SELECT COALESCE(SUM(reward_qty),0) FROM p12_event_reward_ledger WHERE recipient_oid=122") == 3,
          "0x1E9B concurrent ledger total == 3");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testFatigueEventReadOnly(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    Instant beforeCut = Instant.parse("2026-04-01T21:59:59Z"); // 2026-04-02 05:59:59 CST
    Instant afterCut = Instant.parse("2026-04-01T22:00:00Z");  // 2026-04-02 06:00:00 CST
    MutableClock clock = new MutableClock(beforeCut);
    P12ConfiguredEventService service = new P12ConfiguredEventService(clock);
    Packet emptyFatigue = new Packet(P12EventSessionService.OP_EVENT_FATIGUE, new byte[0]);

    // Inactive default: strictly read-only.
    Map<String, Object> inactiveOverrides = new LinkedHashMap<>();
    service.handleFatigueEvent(dao, 102, emptyFatigue, inactiveOverrides);
    check(Boolean.FALSE.equals(inactiveOverrides.get("IsActive")), "0x0F7C inactive IsActive=false");

    // Active window covering both beforeCut and afterCut: read-only across 06:00 CST rollover.
    P12EventConfigStore.configureWindow(
        dao,
        P12EventConfigStore.EVENT_KEY_FATIGUE,
        true,
        beforeCut.toEpochMilli() - 60_000L,
        afterCut.toEpochMilli() + 60_000L);

    long inv102Before = invTotal(db, 102);
    long gold102Before = goldOf(db, 102);
    Map<String, Object> firstOverrides = new LinkedHashMap<>();
    service.handleFatigueEvent(dao, 102, emptyFatigue, firstOverrides);
    check(Boolean.TRUE.equals(firstOverrides.get("IsActive")), "0x0F7C active IsActive=true");
    check(!firstOverrides.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY), "0x0F7C no gold sync flag");
    check(!firstOverrides.containsKey(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY), "0x0F7C no item sync flag");
    check(invTotal(db, 102) == inv102Before && goldOf(db, 102) == gold102Before,
        "0x0F7C active query wrote 0 inventory and 0 gold");

    clock.set(afterCut);
    Map<String, Object> nextDayOverrides = new LinkedHashMap<>();
    service.handleFatigueEvent(dao, 102, emptyFatigue, nextDayOverrides);
    check(Boolean.TRUE.equals(nextDayOverrides.get("IsActive")), "0x0F7C next-day IsActive=true");
    check(invTotal(db, 102) == inv102Before && goldOf(db, 102) == gold102Before,
        "0x0F7C next-day query remained strictly read-only");

    // Active window at wall-clock now: full-inventory character 103 gets Result=0, IsActive=true and 0 writes.
    long now = System.currentTimeMillis();
    P12EventConfigStore.configureWindow(
        dao, P12EventConfigStore.EVENT_KEY_FATIGUE, true, now - 60_000L, now + 60_000L);
    Session charlie = makeSession(103, 1003L, "Charlie");
    long inv103Before = invTotal(db, 103);
    long gold103Before = goldOf(db, 103);
    Map<String, Object> fullReply = dispatchAndDecode(
        db, charlie, P12EventSessionService.OP_EVENT_FATIGUE, new byte[0]);
    check(((Number) fullReply.get("Result")).intValue() == 0, "0x0F7C full-bag char 103 Result=0");
    check(Boolean.TRUE.equals(fullReply.get("IsActive")), "0x0F7C full-bag char 103 IsActive=true");
    check(invTotal(db, 103) == inv103Before && goldOf(db, 103) == gold103Before,
        "0x0F7C full-bag char 103 wrote 0 inventory and 0 gold");
    check(queryLong(db, "SELECT count(*) FROM p12_event_daily_participation WHERE event_key='"
        + P12EventConfigStore.EVENT_KEY_FATIGUE + "'") == 0,
        "0x0F7C wrote 0 rows to p12_event_daily_participation");
    check(queryLong(db, "SELECT count(*) FROM p12_event_reward_ledger WHERE opcode="
        + P12EventSessionService.OP_EVENT_FATIGUE) == 0,
        "0x0F7C wrote 0 rows to p12_event_reward_ledger");

    // Malformed non-empty 0x0F7C request with trailing bytes rejected.
    Map<String, Object> malformedReply = dispatchAndDecode(
        db, charlie, P12EventSessionService.OP_EVENT_FATIGUE, new byte[] {0x01});
    check(((Number) malformedReply.get("Result")).intValue() != 0,
        "0x0F7C trailing bytes rejected");
  }

  private static void deleteTempDb(Path dir, Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dir);
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p12-configured-events-");
    Path dbPath = dir.resolve("events.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedFullSchema(db);
        testFailClosedUnconfigured(db);
        testSchoolAttendance(db);
        testLuckyDraw(db);
        testPresentReady(db);
        testPresentReadyHardening(db);
        testFatigueEventReadOnly(db);
        P12WaveRouter.flushBatchEngine(db);
        check(P12WaveRouter.batchEngineFor(db).errors() == 0L, "batchEngine errors()==0");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTempDb(dir, dbPath);
    }
    testLuckyDrawNoSilentLedgerOnly();
    System.out.println("{\"p12ConfiguredEventServiceAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }
}
