/* 【模块职责】端到端回归验证 9 条在线定时/周期/生效活动路由、真实库存/金币发奖、06:00 CST 业务日去重与原生线协议回包。
 * 【上游入口与下游输出】main 在隔离临时库驱动 P12OnTimeAndPeriodEventService 与 P12WaveRouter，输出断言总数。
 * 【线程模型与不变量】每组测试独占临时 SQLite 库与可控 Clock，结束后显式关闭引擎并清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 java -ea org.jfzr.feature.P12LoopC11EventRegression 校验 9 条路由闭环。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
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
import java.time.ZonedDateTime;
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
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

/** End-to-end regression suite for {@link P12OnTimeAndPeriodEventService}. */
public final class P12LoopC11EventRegression {
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static int assertions;

  private P12LoopC11EventRegression() {}

  private static final class MutableClock extends Clock {
    private Instant current;

    private MutableClock(Instant initial) {
      this.current = initial;
    }

    private void advanceSeconds(long seconds) {
      this.current = this.current.plusSeconds(seconds);
    }

    private void setInstant(Instant next) {
      this.current = next;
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

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12LoopC11EventRegression failed: " + label);
    }
  }

  private static byte[] wstrBody(String eventKey) {
    return RoleListBuilder.wstr(eventKey);
  }

  private static byte[] wstrAndTierBody(String eventKey, int tier) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(eventKey)).u32(tier).toByteArray();
  }

  private static Map<String, Object> call(
      P12OnTimeAndPeriodEventService service,
      P12WaveStateDao dao,
      int actorId,
      int opcode,
      byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean handled = service.handle(dao, actorId, opcode, new Packet(opcode, body), overrides);
    check(handled, "opcode handled: 0x" + Integer.toHexString(opcode));
    return overrides;
  }

  private static Map<String, Object> callWithSession(
      P12OnTimeAndPeriodEventService service,
      P12WaveStateDao dao,
      int actorId,
      int opcode,
      byte[] body,
      String sessionToken) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean handled = service.handle(dao, actorId, opcode, new Packet(opcode, body), overrides, sessionToken);
    check(handled, "opcode handled: 0x" + Integer.toHexString(opcode));
    return overrides;
  }

  private static int intVal(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static String readWideString(PacketReader reader) {
    int units = reader.u16();
    byte[] raw = reader.bytes(units * 2);
    check(raw.length >= 2 && raw[raw.length - 2] == 0 && raw[raw.length - 1] == 0, "wstring NUL terminated");
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static List<String> decodeWstrPayload(Object value) {
    check(value instanceof P12BinaryWireCodec.ContainerPayload, "RegistOnTimeEvent is ContainerPayload");
    P12BinaryWireCodec.ContainerPayload payload = (P12BinaryWireCodec.ContainerPayload) value;
    check(payload.elemType16() == 0, "RegistOnTimeEvent elemType16 == 0");
    List<String> result = new ArrayList<>(payload.arrayItems().size());
    for (byte[] item : payload.arrayItems()) {
      PacketReader reader = new PacketReader(item);
      result.add(readWideString(reader));
      check(reader.remaining() == 0, "wstr item 0 unread bytes");
    }
    return result;
  }

  private static List<String> decodeRegistOnTimeWire(byte[] body, int expectedResult) {
    check(body != null && body.length > 0, "0x0267 wire body non-empty");
    PacketReader reader = new PacketReader(body);
    int result = (int) reader.u32();
    check(result == expectedResult, "0x0267 wire Result == " + expectedResult);
    check(reader.u16() == 52503, "0x0267 wire RegistOnTimeEvent tag16 == 52503");
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "0x0267 wire ARRAY_TYPE_TAG == 14652");
    int count = (int) reader.u32();
    List<String> keys = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      keys.add(readWideString(reader));
    }
    check(reader.remaining() == 0, "0x0267 wire 0 unread trailing bytes");
    return keys;
  }

  private static long queryGold(Database db, int actorId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, actorId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static long queryItemCount(Database db, int actorId, String itemId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, actorId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int queryCount(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static void seedStockTables(Database db, int actorId, int maxPossession) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, level, gold, dia) "
              + "VALUES (" + actorId + ", 1, 'C11Hero', 60, 1000, 0)");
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
      st.execute(
          "INSERT INTO ItemInfo VALUES (101, 'Event_OnTime_Box', 'MATERIAL', 99, "
              + maxPossession + ", 'RARE', 100.0)");
      st.execute(
          "INSERT INTO ItemInfo VALUES (102, 'Event_Period_Stone', 'MATERIAL', 99, "
              + maxPossession + ", 'RARE', 100.0)");
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void verifyFullLifecycleAndBusinessDayDedup(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("c11-lifecycle.db");
    Instant day1 = ZonedDateTime.of(2026, 6, 1, 10, 0, 0, 0, CST).toInstant();
    MutableClock clock = new MutableClock(day1);
    P12OnTimeAndPeriodEventService service = new P12OnTimeAndPeriodEventService(clock);
    int actorId = 8101;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId, 99);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 1. Read-only 0x78AA on empty DB returns empty list and does not create table.
      Map<String, Object> initialQuery =
          call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_ONTIME_EVENT, new byte[0]);
      check(intVal(initialQuery, "Result") == 0, "initial 0x78AA Result=0");
      check(decodeWstrPayload(initialQuery.get("RegistOnTimeEvent")).isEmpty(), "initial 0x78AA empty");

      // 2. Unconfigured event requests must be rejected with Result=1.
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT,
          wstrBody("UNCONFIGURED")), "Result") == 1, "unconfigured 0x486D rejected");
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_START_KEEP_CONNECTION_EVENT,
          wstrBody("UNCONFIGURED")), "Result") == 1, "unconfigured 0x3243 rejected");
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_END_KEEP_CONNECTION_EVENT,
          wstrBody("UNCONFIGURED")), "Result") == 1, "unconfigured 0xD55C rejected");
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD,
          wstrBody("UNCONFIGURED")), "Result") == 1, "unconfigured 0x0AC7 rejected");
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_PERIOD_EVENTS_REWARD,
          wstrBody("UNCONFIGURED")), "Result") == 1, "unconfigured 0x566E rejected");
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_ADD_EFFECTIVE_EVENT,
          wstrBody("UNCONFIGURED")), "Result") == 1, "unconfigured 0x58BC rejected");

      // 3. Configure event windows & rewards in DB tables.
      long winStart = day1.minusSeconds(3600).toEpochMilli();
      long winEnd = day1.plusSeconds(86400 * 7L).toEpochMilli();
      P12EventConfigStore.configureWindow(dao, "EVT_ONTIME_1", true, winStart, winEnd);
      P12EventConfigStore.configureWindow(dao, "EVT_PERIOD_1", true, winStart, winEnd);
      P12EventConfigStore.configureWindow(dao, "EVT_EFFECTIVE_1", true, winStart, winEnd);
      P12OnTimeAndPeriodEventService.configureReward(dao, "EVT_ONTIME_1", 0, "Event_OnTime_Box", 1, 500L, 60);
      P12OnTimeAndPeriodEventService.configureReward(dao, "EVT_ONTIME_1", 1, "Event_OnTime_Box", 2, 1000L, 120);
      P12OnTimeAndPeriodEventService.configureReward(dao, "EVT_PERIOD_1", 0, "Event_Period_Stone", 3, 750L, 0);

      // 4. 0x486D register -> 0x78AA returns non-empty list containing EVT_ONTIME_1.
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT,
          wstrBody("EVT_ONTIME_1")), "Result") == 0, "0x486D registered EVT_ONTIME_1");
      Map<String, Object> queryAfterAdd =
          call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_ONTIME_EVENT, new byte[0]);
      check(intVal(queryAfterAdd, "Result") == 0, "0x78AA after add Result=0");
      List<String> regList = decodeWstrPayload(queryAfterAdd.get("RegistOnTimeEvent"));
      check(regList.size() == 1 && "EVT_ONTIME_1".equals(regList.get(0)), "0x78AA returns EVT_ONTIME_1");

      // 5. 0x3243 start keep-connection -> advance 120s -> 0xD55C accumulates & grants tier 0 reward.
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_START_KEEP_CONNECTION_EVENT,
          wstrBody("EVT_ONTIME_1")), "Result") == 0, "0x3243 started");
      clock.advanceSeconds(120);
      Map<String, Object> endKeep =
          call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_END_KEEP_CONNECTION_EVENT,
              wstrAndTierBody("EVT_ONTIME_1", 0));
      check(intVal(endKeep, "Result") == 0, "0xD55C Result=0");
      check(Boolean.TRUE.equals(endKeep.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)), "0xD55C gold sync key");
      check(endKeep.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> s && !s.isEmpty(),
          "0xD55C inventory sync key");
      check(queryGold(db, actorId) == 1500L, "0xD55C granted +500 gold");
      check(queryItemCount(db, actorId, "Event_OnTime_Box") == 1L, "0xD55C granted 1 Event_OnTime_Box");
      P12OnTimeAndPeriodEventService.OnTimeState stAfterEnd =
          service.loadStateReadOnly(dao, actorId, "EVT_ONTIME_1");
      check(stAfterEnd != null && stAfterEnd.accumulatedSeconds() == 120L, "accumulated_seconds == 120");

      // 6. 0x0AC7 claim tier 1 (requires 120s) & 0x566E claim EVT_PERIOD_1 tier 0.
      Map<String, Object> claimEvent =
          call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD,
              wstrAndTierBody("EVT_ONTIME_1", 1));
      check(intVal(claimEvent, "Result") == 0, "0x0AC7 Result=0");
      check(Boolean.TRUE.equals(claimEvent.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)), "0x0AC7 gold sync");
      check(claimEvent.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> s2 && !s2.isEmpty(),
          "0x0AC7 inventory sync");
      check(queryGold(db, actorId) == 2500L, "0x0AC7 granted +1000 gold");
      check(queryItemCount(db, actorId, "Event_OnTime_Box") == 3L, "0x0AC7 granted +2 Event_OnTime_Box");

      Map<String, Object> claimPeriod =
          call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_PERIOD_EVENTS_REWARD,
              wstrAndTierBody("EVT_PERIOD_1", 0));
      check(intVal(claimPeriod, "Result") == 0, "0x566E Result=0");
      check(Boolean.TRUE.equals(claimPeriod.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)), "0x566E gold sync");
      check(claimPeriod.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> s3 && !s3.isEmpty(),
          "0x566E inventory sync");
      check(queryGold(db, actorId) == 3250L, "0x566E granted +750 gold");
      check(queryItemCount(db, actorId, "Event_Period_Stone") == 3L, "0x566E granted +3 Event_Period_Stone");

      // 7. Same 06:00 CST business day (next calendar day 05:59:59 CST) duplicate claims rejected.
      clock.setInstant(ZonedDateTime.of(2026, 6, 2, 5, 59, 59, 0, CST).toInstant());
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD,
          wstrAndTierBody("EVT_ONTIME_1", 1)), "Result") == 1, "0x0AC7 same CST business day rejected");
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_PERIOD_EVENTS_REWARD,
          wstrAndTierBody("EVT_PERIOD_1", 0)), "Result") == 1, "0x566E same CST business day rejected");
      check(queryGold(db, actorId) == 3250L, "duplicate claims did not change gold");

      // 8. Cross 06:00 CST boundary -> on-time requires fresh accumulation; pure period (min=0) succeeds directly.
      clock.setInstant(ZonedDateTime.of(2026, 6, 2, 6, 0, 1, 0, CST).toInstant());
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD,
          wstrAndTierBody("EVT_ONTIME_1", 1)), "Result") == 1, "0x0AC7 next CST business day zero-online rejected");
      P12OnTimeAndPeriodEventService.OnTimeState stAfterRollover =
          service.loadStateReadOnly(dao, actorId, "EVT_ONTIME_1");
      check(stAfterRollover != null && stAfterRollover.accumulatedSeconds() == 0L,
          "cross-day rollover reset accumulated_seconds to 0");
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT,
          wstrBody("EVT_ONTIME_1")), "Result") == 0, "Day 2 0x486D reactivated EVT_ONTIME_1");
      clock.advanceSeconds(120);
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD,
          wstrAndTierBody("EVT_ONTIME_1", 1)), "Result") == 0, "0x0AC7 next CST business day succeeds after 120s");
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_PERIOD_EVENTS_REWARD,
          wstrAndTierBody("EVT_PERIOD_1", 0)), "Result") == 0, "0x566E next CST business day succeeds");
      check(queryGold(db, actorId) == 5000L, "next business day gold increased");
      check(queryItemCount(db, actorId, "Event_OnTime_Box") == 5L, "next day Event_OnTime_Box == 5");
      check(queryItemCount(db, actorId, "Event_Period_Stone") == 6L, "next day Event_Period_Stone == 6");

      // 9. 0x0ABE remove on-time, verify REMOVED blocks same-day and next-day claims, then 0x58BC/0x920A.
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REMOVE_ONTIME_EVENT,
          wstrBody("EVT_ONTIME_1")), "Result") == 0, "0x0ABE removed EVT_ONTIME_1");
      P12OnTimeAndPeriodEventService.OnTimeState stRemoved =
          service.loadStateReadOnly(dao, actorId, "EVT_ONTIME_1");
      check(stRemoved != null && "REMOVED".equals(stRemoved.status())
          && stRemoved.accumulatedSeconds() == 0L && stRemoved.startedAtMs() == 0L,
          "0x0ABE cleared accumulated_seconds and started_at_ms");
      Map<String, Object> queryAfterRemove =
          call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_ONTIME_EVENT, new byte[0]);
      check(decodeWstrPayload(queryAfterRemove.get("RegistOnTimeEvent")).isEmpty(), "0x78AA empty after 0x0ABE");
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD,
          wstrAndTierBody("EVT_ONTIME_1", 0)), "Result") == 1, "REMOVED blocks same-day 0x0AC7");
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_PERIOD_EVENTS_REWARD,
          wstrAndTierBody("EVT_ONTIME_1", 0)), "Result") == 1, "REMOVED blocks same-day 0x566E");
      clock.setInstant(ZonedDateTime.of(2026, 6, 3, 6, 0, 1, 0, CST).toInstant());
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD,
          wstrAndTierBody("EVT_ONTIME_1", 0)), "Result") == 1, "REMOVED blocks next-day 0x0AC7");
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_PERIOD_EVENTS_REWARD,
          wstrAndTierBody("EVT_ONTIME_1", 0)), "Result") == 1, "REMOVED blocks next-day 0x566E");

      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_ADD_EFFECTIVE_EVENT,
          wstrBody("EVT_EFFECTIVE_1")), "Result") == 0, "0x58BC added EVT_EFFECTIVE_1");
      Map<String, Object> removeEff =
          call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REMOVE_EFFECTIVE_EVENT,
              wstrBody("EVT_EFFECTIVE_1"));
      check(intVal(removeEff, "Result") == 0, "0x920A Result=0");
      check("EVT_EFFECTIVE_1".equals(removeEff.get("EventId")), "0x920A EventId == EVT_EFFECTIVE_1");
      check(removeEff.get("zenith.suppressUnresolvedReply") == null, "0x920A does not suppress reply");
      Map<String, Object> removeEffAgain =
          call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REMOVE_EFFECTIVE_EVENT,
              wstrBody("EVT_EFFECTIVE_1"));
      check(intVal(removeEffAgain, "Result") == 1 && "".equals(removeEffAgain.get("EventId")),
          "duplicate 0x920A rejected with empty EventId");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyWaveRouterWireRoundTripAndRollback(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("c11-wire.db");
    int actorId = 8201;
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedStockTables(db, actorId, 1); // maxPossession=1 triggers RewardInventory.Full on count=2
        P12WaveStateDao dao = new P12WaveStateDao(db);
        long now = System.currentTimeMillis();
        P12EventConfigStore.configureWindow(dao, "WIRE_EVT", true, now - 60_000L, now + 3_600_000L);
        P12EventConfigStore.configureWindow(dao, "FULL_EVT", true, now - 60_000L, now + 3_600_000L);
        P12OnTimeAndPeriodEventService.configureReward(dao, "FULL_EVT", 0, "Event_OnTime_Box", 2, 999L, 0);

        Session session = new Session("c11-wire", null, null);
        session.characterId(actorId);
        session.playerSerial(18201);
        session.account("C11WireTester");

        // 0x486D via P12WaveRouter -> stateful_ack
        List<Packet> sink = new ArrayList<>();
        check(P12WaveRouter.dispatch(db, session,
            new Packet(P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT, wstrBody("WIRE_EVT")), sink::add),
            "router handled 0x486D");
        check(sink.isEmpty(), "0x486D stateful_ack emits no S2C");

        // 0x78AA via P12WaveRouter -> 0x0267 RegistOnTimeEvent (never suppressed, real wire payload)
        check(P12WaveRouter.dispatch(db, session,
            new Packet(P12OnTimeAndPeriodEventService.OP_REQUEST_ONTIME_EVENT, new byte[0]), sink::add),
            "router handled 0x78AA");
        check(sink.size() == 1 && sink.get(0).opcode() == 0x0267, "0x78AA emitted 0x0267 RegistOnTimeEvent");
        List<String> wireKeys = decodeRegistOnTimeWire(sink.get(0).body(), 0);
        check(wireKeys.size() == 1 && "WIRE_EVT".equals(wireKeys.get(0)),
            "0x0267 wire RegistOnTimeEvent == [WIRE_EVT]");

        // 0x78AA malformed body via P12WaveRouter -> Result=1 with empty RegistOnTimeEvent array
        sink.clear();
        check(P12WaveRouter.dispatch(db, session,
            new Packet(P12OnTimeAndPeriodEventService.OP_REQUEST_ONTIME_EVENT, new byte[] {0x01, 0x02}),
            sink::add),
            "router handled malformed 0x78AA");
        check(sink.size() == 1 && sink.get(0).opcode() == 0x0267,
            "malformed 0x78AA emitted 0x0267 RegistOnTimeEvent");
        List<String> rejectKeys = decodeRegistOnTimeWire(sink.get(0).body(), 1);
        check(rejectKeys.isEmpty(), "malformed 0x78AA wire RegistOnTimeEvent empty");

        // 0x58BC + 0x920A via P12WaveRouter -> 0xABDA RemoveEffectiveEvent with EventId wstring
        sink.clear();
        P12WaveRouter.dispatch(db, session,
            new Packet(P12OnTimeAndPeriodEventService.OP_ADD_EFFECTIVE_EVENT, wstrBody("WIRE_EVT")), sink::add);
        P12WaveRouter.dispatch(db, session,
            new Packet(P12OnTimeAndPeriodEventService.OP_REMOVE_EFFECTIVE_EVENT, wstrBody("WIRE_EVT")), sink::add);
        check(sink.size() == 1 && sink.get(0).opcode() == 0xABDA, "0x920A emitted 0xABDA RemoveEffectiveEvent");
        Map<String, Object> decAbda =
            P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(0x920A), sink.get(0).body());
        check("WIRE_EVT".equals(decAbda.get("EventId")), "0xABDA wire EventId == WIRE_EVT");

        // Inventory full rollback: gold and claim row must both roll back.
        Map<String, Object> fullRes = P12WaveHandlers.applyBusinessLogic(
            dao, session, P12BinaryWireCodec.route(0x0AC7),
            new Packet(0x0AC7, wstrAndTierBody("FULL_EVT", 0)));
        check(intVal(fullRes, "Result") == 1, "inventory full rejected with Result=1");
        check(queryGold(db, actorId) == 1000L, "inventory full rolled back gold");
        check(queryCount(db, "SELECT COUNT(*) FROM p12_event_period_claim") == 0,
            "inventory full rolled back claim row");

        // Malformed / empty packet safety across all 9 opcodes.
        int[] all9 = {0x486D, 0x78AA, 0x0ABE, 0x3243, 0xD55C, 0x0AC7, 0x566E, 0x58BC, 0x920A};
        byte[] bad = new byte[] {0x7F, 0x00, 0x01};
        for (int op : all9) {
          Map<String, Object> badRes = P12WaveHandlers.applyBusinessLogic(
              dao, session, P12BinaryWireCodec.route(op), new Packet(op, bad));
          check(intVal(badRes, "Result") == 1, "malformed 0x" + Integer.toHexString(op) + " -> Result=1");
          check(badRes.get("zenith.suppressUnresolvedReply") == null,
              "malformed 0x" + Integer.toHexString(op) + " never suppresses");
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyOfflineLogoffDoesNotAccumulate(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("c11-offline-logoff.db");
    Instant day1 = ZonedDateTime.of(2026, 6, 1, 10, 0, 0, 0, CST).toInstant();
    MutableClock clock = new MutableClock(day1);
    P12OnTimeAndPeriodEventService service = new P12OnTimeAndPeriodEventService(clock);
    int actorId = 8301;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId, 99);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12EventConfigStore.configureWindow(dao, "EVT_OFFLINE", true,
          day1.minusSeconds(60).toEpochMilli(), day1.plusSeconds(86400).toEpochMilli());
      P12OnTimeAndPeriodEventService.configureReward(dao, "EVT_OFFLINE", 0, "Event_OnTime_Box", 1, 500L, 1800);

      check(intVal(callWithSession(service, dao, actorId,
          P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT, wstrBody("EVT_OFFLINE"), "S1"), "Result") == 0,
          "offline test: S1 activated");
      clock.advanceSeconds(600);
      service.onSessionDisconnect(dao, actorId, "S1");
      clock.advanceSeconds(1800);
      check(intVal(callWithSession(service, dao, actorId,
          P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD,
          wstrAndTierBody("EVT_OFFLINE", 0), "S2"), "Result") == 1,
          "offline test: 0x0AC7 rejected after logoff + 30m offline");
      P12OnTimeAndPeriodEventService.OnTimeState st = service.loadStateReadOnly(dao, actorId, "EVT_OFFLINE");
      check(st != null && "PAUSED".equals(st.status()) && st.accumulatedSeconds() == 600L,
          "offline test: state PAUSED with accumulated_seconds == 600");
      check(queryGold(db, actorId) == 1000L, "offline test: gold unchanged");
      check(queryItemCount(db, actorId, "Event_OnTime_Box") == 0L, "offline test: inventory unchanged");

      // End-to-end OP_LOGOFF wiring via P12EventSessionService.handleWave5.
      long wallNow = System.currentTimeMillis();
      P12EventConfigStore.configureWindow(dao, "EVT_LOGOFF_WIRE", true,
          wallNow - 60_000L, wallNow + 3_600_000L);
      Session wireSess = new Session("sess-wire-logoff", null, null);
      wireSess.characterId(actorId);
      wireSess.account("LogoffTester");
      Map<String, Object> actOut = new LinkedHashMap<>();
      P12EventSessionService.handleWave5(dao, actorId, wireSess, "EventSystem",
          new Packet(P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT, wstrBody("EVT_LOGOFF_WIRE")), actOut);
      check(intVal(actOut, "Result") == 0, "handleWave5 0x486D activated EVT_LOGOFF_WIRE");
      P12EventSessionService.handleWave5(dao, actorId, wireSess, "SessionSystem",
          new Packet(P12EventSessionService.OP_LOGOFF, new byte[0]), new LinkedHashMap<>());
      P12OnTimeAndPeriodEventService.OnTimeState wirePaused =
          P12OnTimeAndPeriodEventService.defaultInstance().loadStateReadOnly(dao, actorId, "EVT_LOGOFF_WIRE");
      check(wirePaused != null && "PAUSED".equals(wirePaused.status()) && wirePaused.startedAtMs() == 0L,
          "handleWave5 OP_LOGOFF paused EVT_LOGOFF_WIRE");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyAbnormalDisconnectNewSessionDoesNotAccumulate(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("c11-abnormal-disconnect.db");
    Instant day1 = ZonedDateTime.of(2026, 6, 1, 10, 0, 0, 0, CST).toInstant();
    MutableClock clock = new MutableClock(day1);
    P12OnTimeAndPeriodEventService service = new P12OnTimeAndPeriodEventService(clock);
    int actorId = 8302;
    P12EventSessionService.clearHeartbeatStateForTest();
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId, 99);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12EventConfigStore.configureWindow(dao, "EVT_DROP", true,
          day1.minusSeconds(60).toEpochMilli(), day1.plusSeconds(86400).toEpochMilli());
      P12OnTimeAndPeriodEventService.configureReward(dao, "EVT_DROP", 0, "Event_OnTime_Box", 1, 500L, 1800);

      check(intVal(callWithSession(service, dao, actorId,
          P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT, wstrBody("EVT_DROP"), "S1"), "Result") == 0,
          "drop test: S1 activated");
      clock.advanceSeconds(1800);
      check(intVal(callWithSession(service, dao, actorId,
          P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD,
          wstrAndTierBody("EVT_DROP", 0), "S2"), "Result") == 1,
          "drop test: S2 0x0AC7 rejected without OP_LOGOFF");
      check(queryGold(db, actorId) == 1000L, "drop test: gold unchanged");
      check(queryItemCount(db, actorId, "Event_OnTime_Box") == 0L, "drop test: inventory unchanged");
    } finally {
      P12EventSessionService.clearHeartbeatStateForTest();
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyWindowCloseToctouConcurrency(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("c11-toctou-window.db");
    Instant activeInstant = ZonedDateTime.of(2026, 6, 1, 10, 0, 0, 0, CST).toInstant();
    Instant expiredInstant = activeInstant.plusSeconds(120);
    ThreadLocal<AtomicInteger> perThreadClockCalls = ThreadLocal.withInitial(AtomicInteger::new);
    Clock toctouClock = new Clock() {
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
        return perThreadClockCalls.get().getAndIncrement() == 0 ? activeInstant : expiredInstant;
      }
    };
    P12OnTimeAndPeriodEventService service = new P12OnTimeAndPeriodEventService(toctouClock);
    int actorId = 8303;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId, 99);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12EventConfigStore.configureWindow(dao, "EVT_TOCTOU", true,
          activeInstant.minusSeconds(60).toEpochMilli(), activeInstant.plusSeconds(60).toEpochMilli());
      P12OnTimeAndPeriodEventService.configureReward(dao, "EVT_TOCTOU", 0, "Event_Period_Stone", 1, 500L, 0);

      int threads = 16;
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      CountDownLatch startGate = new CountDownLatch(1);
      List<Future<Integer>> futures = new ArrayList<>(threads);
      int[] ops = {
          P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD,
          P12OnTimeAndPeriodEventService.OP_REQUEST_PERIOD_EVENTS_REWARD,
          P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT
      };
      try {
        for (int i = 0; i < threads; i++) {
          final int op = ops[i % ops.length];
          final String sess = "T" + i;
          futures.add(pool.submit(() -> {
            perThreadClockCalls.get().set(0);
            startGate.await();
            byte[] payload = op == P12OnTimeAndPeriodEventService.OP_ADD_ONTIME_EVENT
                ? wstrBody("EVT_TOCTOU") : wstrAndTierBody("EVT_TOCTOU", 0);
            Map<String, Object> res = callWithSession(service, dao, actorId, op, payload, sess);
            return intVal(res, "Result");
          }));
        }
        startGate.countDown();
        for (Future<Integer> future : futures) {
          check(future.get() == 1, "TOCTOU concurrent call rejected with Result=1");
        }
      } finally {
        pool.shutdownNow();
      }
      check(queryCount(db, "SELECT COUNT(*) FROM p12_event_period_claim") == 0,
          "TOCTOU concurrent test: 0 claim rows inserted");
      check(queryGold(db, actorId) == 1000L, "TOCTOU concurrent test: gold unchanged");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyLegacySchemaMigrationAndCrossDayReset(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("c11-legacy-migration.db");
    Instant day1 = ZonedDateTime.of(2026, 6, 1, 10, 0, 0, 0, CST).toInstant();
    Instant day2 = ZonedDateTime.of(2026, 6, 2, 6, 1, 0, 0, CST).toInstant();
    MutableClock clock = new MutableClock(day2);
    P12OnTimeAndPeriodEventService service = new P12OnTimeAndPeriodEventService(clock);
    int actorId = 8304;
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId, 99);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE p12_event_ontime_state ("
                + "character_id INTEGER NOT NULL, event_key TEXT NOT NULL, "
                + "event_kind TEXT NOT NULL DEFAULT 'ONTIME', status TEXT NOT NULL DEFAULT 'ACTIVE', "
                + "started_at_ms INTEGER NOT NULL DEFAULT 0, accumulated_seconds INTEGER NOT NULL DEFAULT 0, "
                + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, event_key))");
        st.execute(
            "INSERT INTO p12_event_ontime_state "
                + "(character_id, event_key, event_kind, status, started_at_ms, accumulated_seconds, updated_at) "
                + "VALUES (" + actorId + ", 'EVT_LEGACY', 'ONTIME', 'ACTIVE', "
                + day1.toEpochMilli() + ", 1800, " + day1.toEpochMilli() + ")");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12EventConfigStore.configureWindow(dao, "EVT_LEGACY", true,
          day1.minusSeconds(60).toEpochMilli(), day2.plusSeconds(86400).toEpochMilli());

      // Read-only 0x78AA before migration must filter yesterday's ACTIVE row without failing.
      Map<String, Object> roQuery =
          call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_ONTIME_EVENT, new byte[0]);
      check(decodeWstrPayload(roQuery.get("RegistOnTimeEvent")).isEmpty(),
          "legacy pre-migration 0x78AA filters yesterday's ACTIVE row");

      P12OnTimeAndPeriodEventService.ensureSchema(dao);
      P12OnTimeAndPeriodEventService.configureReward(dao, "EVT_LEGACY", 0, "Event_OnTime_Box", 1, 500L, 1800);
      try (Connection conn = db.open()) {
        check(TradeModels.columnExists(conn, "p12_event_ontime_state", "business_day_cst"),
            "legacy migration added business_day_cst column");
        check(TradeModels.columnExists(conn, "p12_event_ontime_state", "session_token"),
            "legacy migration added session_token column");
      }
      check(intVal(call(service, dao, actorId, P12OnTimeAndPeriodEventService.OP_REQUEST_EVENT_REWARD,
          wstrAndTierBody("EVT_LEGACY", 0)), "Result") == 1,
          "legacy migration Day 2 zero-online 0x0AC7 rejected");
      P12OnTimeAndPeriodEventService.OnTimeState st = service.loadStateReadOnly(dao, actorId, "EVT_LEGACY");
      check(st != null && st.accumulatedSeconds() == 0L,
          "legacy migration Day 2 reset accumulated_seconds to 0");
      check(queryGold(db, actorId) == 1000L, "legacy migration: gold unchanged");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-c11-regression-");
    try {
      verifyFullLifecycleAndBusinessDayDedup(tempDir);
      verifyWaveRouterWireRoundTripAndRollback(tempDir);
      verifyOfflineLogoffDoesNotAccumulate(tempDir);
      verifyAbnormalDisconnectNewSessionDoesNotAccumulate(tempDir);
      verifyWindowCloseToctouConcurrency(tempDir);
      verifyLegacySchemaMigrationAndCrossDayReset(tempDir);
      System.out.println("{\"p12LoopC11EventAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }
}
