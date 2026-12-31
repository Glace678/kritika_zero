/* 【模块职责】验证 L020 扩展模块的 0x0E58 逐字节编解码、0xF95E 实时只读同步与 10 连待办短窗口合帧不变量。
 * 【上游入口与下游输出】创建隔离临时 SQLite 数据库与可控时钟，测试 ActiveDailyTodoCodec、SocialBadgePushDispatcher_PR888 与 L020DailyBattlePassPushModule。
 * 【线程模型与不变量】确定性单线程可控时钟驱动，无 sleep 竞态；结束时清理临时库，不触碰真实存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行 org.jfzr.expansion.L020DailyBattlePassPushTest。
 */

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l020.ActiveDailyTodoCodec;
import org.jfzr.expansion.l020.L020DailyBattlePassPushModule;
import org.jfzr.feature.BattlePassRewardService;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.protocol.DailyMissionWire;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class L020DailyBattlePassPushTest {
  private static final int CHAR_ID = 201;
  private static final int CHAR_ID_B = 202;
  private static final String PLAYER_NAME = "L020Hero";
  private static final Instant BASE_TIME = Instant.parse("2026-12-30T08:00:00Z");

  private final Database db;
  private final P12WaveStateDao dao;
  private int assertions;

  private L020DailyBattlePassPushTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_daily_mission("
              + "owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, "
              + "accepted_at INTEGER NOT NULL, claimed_at INTEGER, points INTEGER NOT NULL DEFAULT 0, "
              + "PRIMARY KEY(owner, mission, period))");
      insertCharacter(st, CHAR_ID, PLAYER_NAME);
      insertCharacter(st, CHAR_ID_B, "L020Partner");
    }
    this.dao = new P12WaveStateDao(db);
    BattlePassRewardService.configureSeason(dao, BattlePassRewardService.DEFAULT_SEASON, true, 50, 2);
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l020-daily-bp-push-", ".db");
    try (Database database = new Database(dbFile.toString())) {
      L020DailyBattlePassPushTest suite = new L020DailyBattlePassPushTest(database);
      suite.runAll();
      System.out.println("L020DailyBattlePassPushTest PASS (" + suite.assertions + " assertions)");
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private void runAll() throws Exception {
    test0x0E58CatalogAndByteParity();
    testStageClearRealTimePushAndOrder();
    testBatchTenTodosCoalescingAndOrderInvariant();
    testFourFramePipelineAndMultiSessionIsolation();
  }

  private void test0x0E58CatalogAndByteParity() {
    P12BinaryWireCodec.S2cSchema schema = P12BinaryWireCodec.s2cSchema(0x0E58);
    check(schema != null, "0x0E58 schema must exist in p12_s2c_catalog.tsv");
    check(schema.s2cOpcode() == 3672, "0x0E58 decimal opcode == 3672");
    check("DailyTodoSystem".equals(schema.systemName()), "0x0E58 systemName == DailyTodoSystem");
    check("ActiveDailyTodoChanged".equals(schema.s2cMessage()), "0x0E58 message == ActiveDailyTodoChanged");
    check(schema.fields().size() == 2, "0x0E58 has exactly 2 catalog fields");
    check("PlayerId".equals(schema.fields().get(0).name()), "field[0] == PlayerId");
    check("wstring".equals(schema.fields().get(0).type()), "field[0].type == wstring");
    check("ChangeConditions".equals(schema.fields().get(1).name()), "field[1] == ChangeConditions");
    check(schema.fields().get(1).tag16() == 12906, "ChangeConditions tag16 == 12906");
    check(schema.fields().get(1).type16() == 14652, "ChangeConditions type16 == 14652");

    Packet emptyPacket = L020DailyBattlePassPushModule.encodeActiveDailyTodoChanged(PLAYER_NAME, List.of());
    check(emptyPacket.opcode() == 0x0E58, "empty 0x0E58 opcode");
    Map<String, Object> catalogDecoded = P12BinaryWireCodec.decodeS2c(0x0E58, emptyPacket.body());
    check(PLAYER_NAME.equals(catalogDecoded.get("PlayerId")), "catalog decode PlayerId");
    check(Long.valueOf(0L).equals(catalogDecoded.get("ChangeConditions")), "catalog decode empty count");
    ActiveDailyTodoCodec.DecodedChange decodedEmpty =
        L020DailyBattlePassPushModule.decodeActiveDailyTodoChanged(emptyPacket);
    check(PLAYER_NAME.equals(decodedEmpty.playerId()) && decodedEmpty.conditions().isEmpty(),
        "codec decode empty 0x0E58");

    List<DailyMissionService.State> states = List.of(
        new DailyMissionService.State("DailyTodo_Clear_01", false, Map.of("Stage_A", 1)),
        new DailyMissionService.State("DailyTodo_Clear_02", true, Map.of("Stage_B", 0)));
    Packet nonEmpty = L020DailyBattlePassPushModule.encodeActiveDailyTodoChanged(PLAYER_NAME, states);
    byte[] acceptedBody = DailyMissionWire.accepted(states).body();
    byte[] expectedBytes = new PacketWriter()
        .bytes(RoleListBuilder.wstr(PLAYER_NAME))
        .u16(12906)
        .u16(14652)
        .bytes(Arrays.copyOfRange(acceptedBody, 4, acceptedBody.length))
        .toByteArray();
    check(Arrays.equals(expectedBytes, nonEmpty.body()),
        "0x0E58 non-empty payload must match p12_s2c_catalog + ActiveCondition byte-for-byte");

    ActiveDailyTodoCodec.DecodedChange decoded =
        L020DailyBattlePassPushModule.decodeActiveDailyTodoChanged(nonEmpty);
    check(PLAYER_NAME.equals(decoded.playerId()), "decoded PlayerId matches");
    check(decoded.conditions().equals(states), "decoded ChangeConditions round-trip exact match");
    expectIllegal(() -> L020DailyBattlePassPushModule.encodeActiveDailyTodoChanged("bad\0id", List.of()),
        "embedded NUL PlayerId rejected");
  }

  private void testStageClearRealTimePushAndOrder() throws Exception {
    MutableClock clock = new MutableClock(BASE_TIME);
    List<EmittedFrame> sent = new ArrayList<>();
    try (L020DailyBattlePassPushModule module =
        new L020DailyBattlePassPushModule(50L, clock, (s, p) -> sent.add(new EmittedFrame(s.id(), p)), false)) {
      Session session = testSession("sess-stage", CHAR_ID);
      insertClaimedDailyRow(CHAR_ID, "DailyTodo_Stage_01", "2026-12-30", 120);
      List<DailyMissionService.State> changed = List.of(
          new DailyMissionService.State("DailyTodo_Stage_01", true, Map.of("Stage_Forest", 0)));
      module.onDailyProgressChanged(
          session, PLAYER_NAME, changed, List.of("DailyTodo_Stage_01"), clock.instant(), dao, true);
      check(sent.isEmpty(), "frames stay buffered before short window expires");
      clock.advanceMillis(50L);
      int flushed = module.flushDue();
      check(flushed == 3 && sent.size() == 3, "stage clear flushes 3 ordered frames");
      check(sent.get(0).packet().opcode() == 0x0E58, "frame[0] == 0x0E58");
      check(sent.get(1).packet().opcode() == 0x5584, "frame[1] == 0x5584");
      check(sent.get(2).packet().opcode() == 0xF95E, "frame[2] == 0xF95E");

      ActiveDailyTodoCodec.DecodedChange decoded0E58 =
          L020DailyBattlePassPushModule.decodeActiveDailyTodoChanged(sent.get(0).packet());
      check(decoded0E58.conditions().equals(changed), "0x0E58 stage state matches");
      List<String> completed = decodeCompleteIds(sent.get(1).packet());
      check(List.of("DailyTodo_Stage_01").equals(completed), "0x5584 CompleteIds matches");
      verifySyncBattlePassWire(sent.get(2).packet().body(), 120L, 1L);
    }
  }

  private void testBatchTenTodosCoalescingAndOrderInvariant() throws Exception {
    MutableClock clock = new MutableClock(BASE_TIME.plusSeconds(60));
    List<EmittedFrame> sent = new ArrayList<>();
    try (L020DailyBattlePassPushModule module =
        new L020DailyBattlePassPushModule(50L, clock, (s, p) -> sent.add(new EmittedFrame(s.id(), p)), false)) {
      Session session = testSession("sess-batch10", CHAR_ID_B);
      List<String> expectedOrder = new ArrayList<>(10);
      for (int i = 1; i <= 10; i++) {
        String id = String.format("DailyTodo_Batch_%02d", i);
        expectedOrder.add(id);
        DailyMissionService.State mid =
            new DailyMissionService.State(id, false, Map.of("Stage_" + i, 1));
        module.onDailyProgressChanged(session, "L020Partner", List.of(mid), List.of(), clock.instant(), dao, false);
        insertClaimedDailyRow(CHAR_ID_B, id, "2026-12-30", 100);
        DailyMissionService.State done =
            new DailyMissionService.State(id, true, Map.of("Stage_" + i, 0));
        module.onDailyProgressChanged(
            session, "L020Partner", List.of(done), List.of(id, id), clock.instant(), dao, true);
        clock.advanceMillis(3L);
      }
      check(module.flushDue() == 0 && sent.isEmpty(), "10-todo burst within 30ms not yet flushed");
      clock.advanceMillis(25L);
      int count = module.flushDue();
      check(count == 3 && sent.size() == 3, "10-todo burst coalesced into exactly 3 frames");
      check(sent.get(0).packet().opcode() == 0x0E58, "coalesced frame[0] == 0x0E58");
      check(sent.get(1).packet().opcode() == 0x5584, "coalesced frame[1] == 0x5584");
      check(sent.get(2).packet().opcode() == 0xF95E, "coalesced frame[2] == 0xF95E");

      ActiveDailyTodoCodec.DecodedChange decoded0E58 =
          L020DailyBattlePassPushModule.decodeActiveDailyTodoChanged(sent.get(0).packet());
      check(decoded0E58.conditions().size() == 10, "coalesced 0x0E58 contains latest state of all 10 todos");
      for (int i = 0; i < 10; i++) {
        DailyMissionService.State st = decoded0E58.conditions().get(i);
        check(expectedOrder.get(i).equals(st.id()) && st.completable(),
            "0x0E58 item[" + i + "] has latest completable=true state");
      }
      List<String> completedIds = decodeCompleteIds(sent.get(1).packet());
      check(expectedOrder.equals(completedIds), "0x5584 preserves all 10 completed IDs in strict order");
      verifySyncBattlePassWire(sent.get(2).packet().body(), 1000L, 1L);
    }
  }

  private void testFourFramePipelineAndMultiSessionIsolation() {
    MutableClock clock = new MutableClock(BASE_TIME.plusSeconds(120));
    List<EmittedFrame> sent = new ArrayList<>();
    try (L020DailyBattlePassPushModule module =
        new L020DailyBattlePassPushModule(50L, clock, (s, p) -> sent.add(new EmittedFrame(s.id(), p)), false)) {
      Session sessA = testSession("sess-A", CHAR_ID);
      Session sessB = testSession("sess-B", CHAR_ID_B);
      DailyMissionService.State acc =
          new DailyMissionService.State("DailyTodo_Once_001", false, Map.of("Stage_A", 2));
      DailyMissionService.State chg =
          new DailyMissionService.State("DailyTodo_Once_001", true, Map.of("Stage_A", 0));

      module.onDailyAccepted(sessA, List.of(acc));
      module.onDailyProgressChanged(sessA, PLAYER_NAME, List.of(chg), List.of("DailyTodo_Once_001"), clock.instant(), dao, true);
      clock.advanceMillis(30L);
      module.onDailyAccepted(sessB, List.of(acc));
      clock.advanceMillis(20L);

      int flushedA = module.flushDue();
      check(flushedA == 4 && sent.size() == 4, "sess-A flushes all 4 frames at t=50ms");
      check(sent.get(0).sessionId().equals("sess-A") && sent.get(0).packet().opcode() == 0x8F32, "order[0]=0x8F32");
      check(sent.get(1).sessionId().equals("sess-A") && sent.get(1).packet().opcode() == 0x0E58, "order[1]=0x0E58");
      check(sent.get(2).sessionId().equals("sess-A") && sent.get(2).packet().opcode() == 0x5584, "order[2]=0x5584");
      check(sent.get(3).sessionId().equals("sess-A") && sent.get(3).packet().opcode() == 0xF95E, "order[3]=0xF95E");
      check(module.dispatcher().pendingSessionCount() == 1, "sess-B still pending");

      module.clearSession(sessB);
      clock.advanceMillis(100L);
      check(module.flushDue() == 0 && sent.size() == 4, "cleared sess-B emits nothing");
    }
  }

  private void verifySyncBattlePassWire(byte[] body, long expectedBp, long expectedGrade) {
    PacketReader reader = new PacketReader(body);
    check(reader.u16() == 16655 && reader.u16() == 17110, "0xF95E Info struct_hdr 16655:17110");
    check(reader.u32() == expectedBp, "0xF95E Bp == " + expectedBp);
    check(reader.u32() == expectedGrade, "0xF95E Grade == " + expectedGrade);
    check(reader.u16() == 65431 && reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG,
        "0xF95E RewardedLevel map header");
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      reader.u32();
      reader.u32();
    }
    reader.u64(); // RoyalOidPlayer
    check(reader.u16() == 34328 && reader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
        "0xF95E SeasonExpiry header");
    check(reader.u64() > 0L, "0xF95E SeasonExpiry > 0");
    check(reader.remaining() == 0, "0xF95E zero unread trailing bytes");
  }

  private List<String> decodeCompleteIds(Packet packet) {
    check(packet.opcode() == 0x5584, "0x5584 opcode check");
    PacketReader reader = new PacketReader(packet.body());
    check(reader.u16() == OpcodeHash.hash16("CompleteIds") && reader.u16() == 14652,
        "0x5584 CompleteIds header");
    int count = (int) reader.u32();
    List<String> ids = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      ids.add(readWideString(reader));
    }
    check(reader.u16() == OpcodeHash.hash16("CompletedTime") && reader.u16() == 30425,
        "0x5584 CompletedTime header");
    check(reader.u64() > 0L, "0x5584 CompletedTime > 0");
    check(reader.remaining() == 0, "0x5584 zero unread trailing bytes");
    return ids;
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    byte[] raw = reader.bytes(codeUnits * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static Session testSession(String id, int charId) {
    Session session = new Session(id, new EmbeddedChannel(), null);
    session.characterId(charId);
    return session;
  }

  private static void insertCharacter(Statement st, int id, String name) throws Exception {
    st.execute("INSERT INTO account(id,login,cash_point) VALUES(" + id + ",'l020_" + id + "',0)");
    st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,gold) VALUES("
        + id + "," + id + ",0,'" + name + "',70,1000)");
  }

  private void insertClaimedDailyRow(int charId, String mission, String period, int points)
      throws Exception {
    String sql =
        "INSERT OR REPLACE INTO p4_daily_mission(owner,mission,period,accepted_at,claimed_at,points)"
            + " VALUES(?,?,?,?,?,?)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, mission);
      ps.setString(3, period);
      ps.setLong(4, BASE_TIME.getEpochSecond());
      ps.setLong(5, BASE_TIME.getEpochSecond());
      ps.setInt(6, points);
      ps.executeUpdate();
    }
  }

  private void expectIllegal(Runnable action, String label) {
    try {
      action.run();
      throw new AssertionError("Expected IllegalArgumentException: " + label);
    } catch (IllegalArgumentException expected) {
      assertions++;
    }
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }

  private record EmittedFrame(String sessionId, Packet packet) {}

  private static final class MutableClock extends Clock {
    private Instant now;

    private MutableClock(Instant initial) {
      this.now = initial;
    }

    private void advanceMillis(long deltaMillis) {
      this.now = this.now.plusMillis(deltaMillis);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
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
}
