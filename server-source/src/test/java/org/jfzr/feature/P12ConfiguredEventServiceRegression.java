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
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12EventConfigStore.LuckyDrawPoolEntry;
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
    exec(db, "INSERT INTO account(id,login,banned) VALUES(1001,'Alice',0),(1002,'Bob',0),(1003,'Charlie',0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,level,gold,dia,delete_at,updated_at) VALUES"
        + "(101,1001,'AliceMain',40,10000,0,NULL,'2026-04-01 00:00:00'),"
        + "(104,1001,'AliceAlt',35,5000,0,NULL,'2026-04-01 00:00:00'),"
        + "(102,1002,'BobMain',35,5000,0,NULL,'2026-04-01 00:00:00'),"
        + "(103,1003,'CharlieFull',30,5000,0,NULL,'2026-04-01 00:00:00')");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
    exec(db, "INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
    exec(db, "INSERT INTO ItemInfo VALUES(5, 'Event_Bind_EnhanceStone', 'CONSUME_TAB', 99, 5, 'MIDDLE', 0.0)");
    exec(db, "INSERT INTO ItemInfo VALUES(6, 'Consume_FatiguePotion_Event', 'CONSUME_TAB', 99, 20, 'MIDDLE', 0.0)");
    exec(db, "INSERT INTO ItemInfo VALUES(7, 'Event_LuckyDraw_Ticket', 'CONSUME_TAB', 99, 99, 'MIDDLE', 0.0)");
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice) "
        + "VALUES(103,1,0,9001,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,5,0,1,'')");
  }

  private static long invTotal(Database db, int charId) throws Exception {
    return queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=" + charId);
  }

  private static long invCount(Database db, int charId, String itemId) throws Exception {
    return queryLong(
        db,
        "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id="
            + charId
            + " AND item_id='"
            + itemId
            + "'");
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
        + "('p12_event_config','p12_lucky_draw_config','p12_lucky_draw_pool',"
        + "'p14_school_attendance','p12_event_daily_participation','p12_event_reward_ledger')") == 0,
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
    Session bob = makeSession(102, 1002L, "Bob");
    Session charlie = makeSession(103, 1003L, "Charlie");
    Session aliceAlt = makeSession(104, 1001L, "Alice");
    long now = System.currentTimeMillis();

    List<LuckyDrawPoolEntry> multiItemPool = List.of(
        new LuckyDrawPoolEntry(10, "Event_Bind_EnhanceStone", 1, 150L, 50),
        new LuckyDrawPoolEntry(20, "Consume_FatiguePotion_Event", 2, 250L, 50));

    // 1. 禁止配置零成本免费抽奖
    boolean zeroCostRejected = false;
    try {
      P12EventConfigStore.configureLuckyDraw(dao, "lucky_draw:FreeAttempt", "", 0, 0L, multiItemPool);
    } catch (IllegalArgumentException expected) {
      zeroCostRejected = true;
    }
    check(zeroCostRejected, "0x6008 rejects zero-cost lucky draw configuration");

    // 2. 仅配置活动窗口但未配置扣费/奖池时 fail-closed 拒绝
    P12EventConfigStore.configureWindow(dao, "lucky_draw:SpringDraw", true, now - 60_000L, now + 60_000L);
    byte[] draw1 = new PacketWriter().bytes(RoleListBuilder.wstr("SpringDraw")).u32(1).toByteArray();
    long aliceGold0 = goldOf(db, 101);
    long aliceInv0 = invTotal(db, 101);
    LuckyDrawWireReply missingCfgReply = decodeLuckyDrawReply(
        dispatchRaw(db, alice, P12EventSessionService.OP_EVENT_LUCKY_DRAW, draw1).body());
    check(missingCfgReply.result() != 0 && missingCfgReply.rewardIndexes().isEmpty(),
        "0x6008 rejects when lucky_draw cost/pool config missing");
    check(goldOf(db, 101) == aliceGold0 && invTotal(db, 101) == aliceInv0,
        "0x6008 missing config keeps gold and inventory unchanged");

    // 3. 配置金币扣费 + 双道具奖池；余额不足必须整单回滚
    P12EventConfigStore.configureLuckyDraw(dao, "lucky_draw:SpringDraw", "", 0, 1_000L, multiItemPool);
    exec(db, "UPDATE game_character SET gold = 500 WHERE id = 104");
    LuckyDrawWireReply poorReply = decodeLuckyDrawReply(
        dispatchRaw(db, aliceAlt, P12EventSessionService.OP_EVENT_LUCKY_DRAW, draw1).body());
    check(poorReply.result() != 0 && poorReply.rewardIndexes().isEmpty(),
        "0x6008 insufficient gold rejected");
    check(goldOf(db, 104) == 500L && invTotal(db, 104) == 0L,
        "0x6008 insufficient gold rollback kept gold=500 and inv=0");
    check(queryLong(db, "SELECT count(*) FROM p12_event_daily_participation WHERE character_id=104 "
        + "AND event_key='lucky_draw:SpringDraw'") == 0L,
        "0x6008 insufficient gold rollback kept quota untouched");
    check(queryLong(db, "SELECT count(*) FROM p12_event_reward_ledger WHERE character_id=104 "
        + "AND opcode=" + P12EventSessionService.OP_EVENT_LUCKY_DRAW) == 0L,
        "0x6008 insufficient gold rollback wrote 0 ledger rows");

    // 4. 金币充足时执行 2 连抽：验证原子扣费、配置奖池发奖与账本一致
    long stoneBefore = invCount(db, 101, "Event_Bind_EnhanceStone");
    long potionBefore = invCount(db, 101, "Consume_FatiguePotion_Event");
    long goldBefore = goldOf(db, 101);
    byte[] draw2 = new PacketWriter().bytes(RoleListBuilder.wstr("SpringDraw")).u32(2).toByteArray();
    LuckyDrawWireReply reply2 = decodeLuckyDrawReply(
        dispatchRaw(db, alice, P12EventSessionService.OP_EVENT_LUCKY_DRAW, draw2).body());
    check(reply2.result() == 0 && "SpringDraw".equals(reply2.eventId()), "0x6008 draw2 Result=0");
    check(reply2.rewardIndexes().size() == 2, "0x6008 RewardIndexes size=2");
    long expectedStoneDelta = 0L;
    long expectedPotionDelta = 0L;
    long expectedRewardGold = 0L;
    for (int slotIdx : reply2.rewardIndexes()) {
      check(slotIdx == 10 || slotIdx == 20, "0x6008 slotIndex comes from configured pool: " + slotIdx);
      if (slotIdx == 10) {
        expectedStoneDelta += 1L;
        expectedRewardGold += 150L;
      } else {
        expectedPotionDelta += 2L;
        expectedRewardGold += 250L;
      }
    }
    check(invCount(db, 101, "Event_Bind_EnhanceStone") - stoneBefore == expectedStoneDelta,
        "0x6008 stone inventory delta matches drawn slots");
    check(invCount(db, 101, "Consume_FatiguePotion_Event") - potionBefore == expectedPotionDelta,
        "0x6008 potion inventory delta matches drawn slots");
    check(goldOf(db, 101) == goldBefore - 2_000L + expectedRewardGold,
        "0x6008 net gold equals -cost + reward");
    check(queryLong(db, "SELECT COALESCE(SUM(claim_count),0) FROM p12_event_reward_ledger "
        + "WHERE character_id=101 AND event_key='lucky_draw:SpringDraw' AND grant_status='GRANTED'") == 2L,
        "0x6008 ledger claim_count sum matches draw2");
    check(queryLong(db, "SELECT COALESCE(SUM(reward_qty),0) FROM p12_event_reward_ledger "
        + "WHERE character_id=101 AND event_key='lucky_draw:SpringDraw' "
        + "AND reward_item_id='Event_Bind_EnhanceStone'") == expectedStoneDelta,
        "0x6008 ledger stone qty matches actual grant");
    check(queryLong(db, "SELECT COALESCE(SUM(reward_qty),0) FROM p12_event_reward_ledger "
        + "WHERE character_id=101 AND event_key='lucky_draw:SpringDraw' "
        + "AND reward_item_id='Consume_FatiguePotion_Event'") == expectedPotionDelta,
        "0x6008 ledger potion qty matches actual grant");

    // 5. 当日已抽 2 次（上限 3 次），再请求 requestedCount=2 必须严格抛出 BusinessRejectionException 拒绝，禁止静默截断为 1
    long goldBeforeOver = goldOf(db, 101);
    long invBeforeOver = invTotal(db, 101);
    boolean overLimitThrew = false;
    try {
      P12ConfiguredEventService.defaultInstance()
          .handleLuckyDraw(
              dao,
              101,
              new Packet(P12EventSessionService.OP_EVENT_LUCKY_DRAW, draw2),
              new LinkedHashMap<>());
    } catch (BusinessRejectionException expected) {
      overLimitThrew = true;
    }
    check(overLimitThrew, "0x6008 over-limit requestedCount=2 throws BusinessRejectionException");
    LuckyDrawWireReply replyOver = decodeLuckyDrawReply(
        dispatchRaw(db, alice, P12EventSessionService.OP_EVENT_LUCKY_DRAW, draw2).body());
    check(replyOver.result() != 0 && replyOver.rewardIndexes().isEmpty(),
        "0x6008 over-limit wire reply rejected with empty RewardIndexes");
    check(goldOf(db, 101) == goldBeforeOver && invTotal(db, 101) == invBeforeOver,
        "0x6008 over-limit rejection kept gold and inventory unchanged");
    check(queryLong(db, "SELECT play_count FROM p12_event_daily_participation "
        + "WHERE character_id=101 AND event_key='lucky_draw:SpringDraw'") == 2L,
        "0x6008 over-limit rejection kept daily play_count=2");

    // 剩余 1 次请求 1 抽应成功，随后耗尽配额被拒绝
    LuckyDrawWireReply replyLast1 = decodeLuckyDrawReply(
        dispatchRaw(db, alice, P12EventSessionService.OP_EVENT_LUCKY_DRAW, draw1).body());
    check(replyLast1.result() == 0 && replyLast1.rewardIndexes().size() == 1,
        "0x6008 exact remaining=1 succeeds");
    LuckyDrawWireReply replyExhausted = decodeLuckyDrawReply(
        dispatchRaw(db, alice, P12EventSessionService.OP_EVENT_LUCKY_DRAW, draw1).body());
    check(replyExhausted.result() != 0 && replyExhausted.rewardIndexes().isEmpty(),
        "0x6008 exhausted daily quota rejected");

    // 6. 抽奖券扣费模式 + 双道具配置奖池 + 抽奖券不足回滚
    P12EventConfigStore.configureWindow(dao, "lucky_draw:TicketDraw", true, now - 60_000L, now + 60_000L);
    P12EventConfigStore.configureLuckyDraw(
        dao,
        "lucky_draw:TicketDraw",
        "Event_LuckyDraw_Ticket",
        2,
        0L,
        List.of(
            new LuckyDrawPoolEntry(1, "Event_Bind_EnhanceStone", 1, 100L, 1),
            new LuckyDrawPoolEntry(2, "Consume_FatiguePotion_Event", 3, 200L, 1)));
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice) "
        + "VALUES(102,1,0,9101,0,'Event_LuckyDraw_Ticket',7,'MIDDLE',0.0,3,0,1,'')");
    byte[] ticketDraw2 = new PacketWriter().bytes(RoleListBuilder.wstr("TicketDraw")).u32(2).toByteArray();
    long bobGold0 = goldOf(db, 102);
    LuckyDrawWireReply shortTicketReply = decodeLuckyDrawReply(
        dispatchRaw(db, bob, P12EventSessionService.OP_EVENT_LUCKY_DRAW, ticketDraw2).body());
    check(shortTicketReply.result() != 0 && shortTicketReply.rewardIndexes().isEmpty(),
        "0x6008 insufficient tickets (3 < 4) rejected");
    check(invCount(db, 102, "Event_LuckyDraw_Ticket") == 3L && goldOf(db, 102) == bobGold0,
        "0x6008 insufficient tickets rollback kept tickets=3 and gold unchanged");
    check(queryLong(db, "SELECT count(*) FROM p12_event_reward_ledger WHERE character_id=102 "
        + "AND event_key='lucky_draw:TicketDraw'") == 0L,
        "0x6008 insufficient tickets wrote 0 ledger rows");

    // 补充至 6 张抽奖券后执行 2 连抽（消耗 4 张，剩余 2 张）
    exec(db, "UPDATE character_inventory SET stack_count = 6 "
        + "WHERE character_id = 102 AND item_id = 'Event_LuckyDraw_Ticket'");
    LuckyDrawWireReply ticketOk = decodeLuckyDrawReply(
        dispatchRaw(db, bob, P12EventSessionService.OP_EVENT_LUCKY_DRAW, ticketDraw2).body());
    check(ticketOk.result() == 0 && ticketOk.rewardIndexes().size() == 2,
        "0x6008 ticket draw2 succeeds with RewardIndexes size=2");
    check(invCount(db, 102, "Event_LuckyDraw_Ticket") == 2L,
        "0x6008 ticket draw2 deducted 4 tickets (6 -> 2)");
    long bobExpStone = 0L;
    long bobExpPotion = 0L;
    long bobExpGold = 0L;
    for (int idx : ticketOk.rewardIndexes()) {
      check(idx == 1 || idx == 2, "0x6008 ticket draw slotIndex valid: " + idx);
      if (idx == 1) {
        bobExpStone += 1L;
        bobExpGold += 100L;
      } else {
        bobExpPotion += 3L;
        bobExpGold += 200L;
      }
    }
    check(invCount(db, 102, "Event_Bind_EnhanceStone") == bobExpStone
        && invCount(db, 102, "Consume_FatiguePotion_Event") == bobExpPotion,
        "0x6008 ticket draw granted exact configured items");
    check(goldOf(db, 102) == bobGold0 + bobExpGold, "0x6008 ticket draw granted exact slot gold");

    // 7. 明确验证不同 ItemInfo 道具配置槽位（Event_Bind_EnhanceStone 与 Consume_FatiguePotion_Event）均可准确发奖与记账
    P12EventConfigStore.configureWindow(dao, "lucky_draw:PotionOnly", true, now - 60_000L, now + 60_000L);
    P12EventConfigStore.configureLuckyDraw(
        dao,
        "lucky_draw:PotionOnly",
        "Event_LuckyDraw_Ticket",
        1,
        0L,
        List.of(new LuckyDrawPoolEntry(7, "Consume_FatiguePotion_Event", 2, 300L, 10)));
    long bobPotionBefore = invCount(db, 102, "Consume_FatiguePotion_Event");
    byte[] potionDraw1 = new PacketWriter().bytes(RoleListBuilder.wstr("PotionOnly")).u32(1).toByteArray();
    LuckyDrawWireReply potionReply = decodeLuckyDrawReply(
        dispatchRaw(db, bob, P12EventSessionService.OP_EVENT_LUCKY_DRAW, potionDraw1).body());
    check(potionReply.result() == 0 && potionReply.rewardIndexes().equals(List.of(7)),
        "0x6008 PotionOnly returned configured slotIndex=7");
    check(invCount(db, 102, "Consume_FatiguePotion_Event") - bobPotionBefore == 2L,
        "0x6008 PotionOnly granted 2 Consume_FatiguePotion_Event");
    check(queryLong(db, "SELECT count(*) FROM p12_event_reward_ledger WHERE character_id=102 "
        + "AND event_key='lucky_draw:PotionOnly' AND reward_item_id='Consume_FatiguePotion_Event' "
        + "AND reward_qty=2 AND claim_count=1 AND grant_status='GRANTED'") == 1L,
        "0x6008 PotionOnly ledger matches non-default ItemInfo item");

    // 8. 满包回滚（Charlie 已持有 5 个 Event_Bind_EnhanceStone 达到上限）：扣费金币与配额必须全部回滚
    P12EventConfigStore.configureWindow(dao, "lucky_draw:FullBagDraw", true, now - 60_000L, now + 60_000L);
    P12EventConfigStore.configureLuckyDraw(
        dao,
        "lucky_draw:FullBagDraw",
        "",
        0,
        500L,
        List.of(new LuckyDrawPoolEntry(0, "Event_Bind_EnhanceStone", 1, 100L, 10)));
    long charlieGoldBefore = goldOf(db, 103);
    byte[] fullDraw1 = new PacketWriter().bytes(RoleListBuilder.wstr("FullBagDraw")).u32(1).toByteArray();
    LuckyDrawWireReply replyFull = decodeLuckyDrawReply(
        dispatchRaw(db, charlie, P12EventSessionService.OP_EVENT_LUCKY_DRAW, fullDraw1).body());
    check(replyFull.result() != 0 && replyFull.rewardIndexes().isEmpty(), "0x6008 bag-full rejected");
    check(goldOf(db, 103) == charlieGoldBefore, "0x6008 bag-full rolled back gold cost");
    check(queryLong(db, "SELECT count(*) FROM p12_event_reward_ledger WHERE character_id=103") == 0,
        "0x6008 bag-full wrote 0 ledger rows");
    check(invTotal(db, 103) == 5, "0x6008 bag-full kept inventory at 5");

    // 9. 奖池含未登记于 ItemInfo 的非法道具时 fail-closed 拒绝并回滚
    P12EventConfigStore.configureWindow(dao, "lucky_draw:BadCatalog", true, now - 60_000L, now + 60_000L);
    P12EventConfigStore.configureLuckyDraw(
        dao,
        "lucky_draw:BadCatalog",
        "",
        0,
        100L,
        List.of(new LuckyDrawPoolEntry(0, "NonExistent_Item_999", 1, 50L, 10)));
    long bobGoldBeforeBad = goldOf(db, 102);
    byte[] badDraw1 = new PacketWriter().bytes(RoleListBuilder.wstr("BadCatalog")).u32(1).toByteArray();
    LuckyDrawWireReply badReply = decodeLuckyDrawReply(
        dispatchRaw(db, bob, P12EventSessionService.OP_EVENT_LUCKY_DRAW, badDraw1).body());
    check(badReply.result() != 0 && badReply.rewardIndexes().isEmpty(),
        "0x6008 pool item missing in ItemInfo rejected");
    check(goldOf(db, 102) == bobGoldBeforeBad, "0x6008 bad catalog kept gold unchanged");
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
        P12EventConfigStore.configureLuckyDraw(
            dao,
            "lucky_draw:record",
            "",
            0,
            100L,
            List.of(new LuckyDrawPoolEntry(0, "Event_Bind_EnhanceStone", 1, 50L, 10)));
        byte[] draw1 = new PacketWriter().bytes(RoleListBuilder.wstr("record")).u32(1).toByteArray();
        LuckyDrawWireReply reply = decodeLuckyDrawReply(
            dispatchRaw(db, hero, P12EventSessionService.OP_EVENT_LUCKY_DRAW, draw1).body());
        check(reply.result() != 0, "0x6008 rejects when ItemInfo catalog missing");
        check(goldOf(db, 201) == 1000L, "0x6008 missing catalog keeps gold unchanged");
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
