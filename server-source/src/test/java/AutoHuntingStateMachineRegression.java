/* 【模块职责】验证自动挂机狩猎（0xDA0D/0x7AF6/0xEDBA）的状态机流转、封顶发奖、幂等防重领与 DDL 预提交。
 * 【上游入口与下游输出】创建隔离 SQLite 库并通过 P12WaveRouter.dispatch 端到端测试，输出 JSON 断言汇总。
 * 【线程模型与不变量】所有测试使用临时目录隔离库，绝不触碰生产存档；每条协议回包均验证 0 字节未读。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 AutoHuntingService 后独立运行本回归及 P12AllWavesRegression。
 */

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.AutoHuntingService;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class AutoHuntingStateMachineRegression {
  private static final int OP_ENTER = P12ProgressionMiscService.OP_ENTER_AUTO_HUNTING;
  private static final int OP_REWARD = P12ProgressionMiscService.OP_REWARD_AUTO_HUNTING;
  private static final int OP_CANCEL = P12ProgressionMiscService.OP_CANCEL_AUTO_HUNTING;
  private static final int S2C_ENTER = 0xA55D;
  private static final int S2C_REWARD = 0xA3BE;
  private static final int S2C_CANCEL = 0x07A4;
  private static final int TAG_OID_PLAYERS = 38440;
  private static final byte[] EMPTY = new byte[0];

  private final AtomicInteger assertions = new AtomicInteger();

  public static void main(String[] args) throws Exception {
    AutoHuntingStateMachineRegression runner = new AutoHuntingStateMachineRegression();
    runner.runAll();
    System.out.println(
        "{\"autoHuntingAssertions\":" + runner.assertions.get() + ",\"status\":\"PASS\"}");
  }

  private void runAll() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-auto-hunting-reg-");
    Database db = new Database(tempDir.resolve("hunting.db").toString());
    db.applySchema();
    seedCharacters(db);

    verifyNormalLifecycle(db);
    verifyUnenteredAndDuplicateReward(db);
    verifyAdmissionAndCancelFlow(db);
    verifyDurationCapAndClockRollback(db);
    verifyDdlPrecommitSurvivesRollback(tempDir);
  }

  private void seedCharacters(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id, login) VALUES (1, 'HunterA'), (2, 'HunterB'), (3, 'HunterC')");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, level, gold) VALUES "
              + "(101, 1, 0, 'BladeOne', 50, 1000),"
              + "(102, 2, 0, 'BladeTwo', 3, 2000),"
              + "(103, 3, 0, 'BladeThree', 60, 500)");
    }
  }

  private void verifyNormalLifecycle(Database db) throws Exception {
    Session hunter = offlineSession(101, 1L, "HunterA");
    byte[] enterBody = encodeEnter("Region_Forest", 5);
    List<Packet> enterFrames = dispatch(db, hunter, OP_ENTER, enterBody);
    check(enterFrames.size() == 1, "enter emits single S2C frame");
    Packet enterReply = enterFrames.get(0);
    check(enterReply.opcode() == S2C_ENTER, "enter S2C opcode is 0xA55D");
    decodeEnterSuccess(enterReply.body(), 101L);

    try (Connection conn = db.open()) {
      AutoHuntingService.AutoHuntingSnapshot snap = AutoHuntingService.loadSnapshot(conn, 101);
      check(AutoHuntingService.STATUS_ACTIVE.equals(snap.status()), "snapshot status ACTIVE");
      check("Region_Forest".equals(snap.regionId()), "snapshot regionId matches");
      check(snap.stepLevel() == 5, "snapshot stepLevel matches");
      check(snap.startedAt() > 0L, "snapshot startedAt set");
      check(snap.isTodayAutoHunting(), "snapshot isTodayAutoHunting true");
    }
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    check("ACTIVE".equals(dao.loadProgressionValue(101, "auto_hunting", "")), "progression ACTIVE");

    shiftStartedAt(db, 101, -30L * 60L);
    List<Packet> rewardFrames = dispatch(db, hunter, OP_REWARD, EMPTY);
    check(rewardFrames.size() == 1, "reward emits single S2C frame");
    Packet rewardReply = rewardFrames.get(0);
    check(rewardReply.opcode() == S2C_REWARD, "reward S2C opcode is 0xA3BE");
    List<byte[]> items =
        P12BinaryWireCodec.decodeFixedArrayS2c(S2C_REWARD, rewardReply.body(), 4, false);
    check(items.size() == 1, "Results array has 1 element");
    check(new PacketReader(items.get(0)).u32() == 0L, "Results[0] == 0");

    long expectedGold = 1000L + 30L * (AutoHuntingService.GOLD_PER_MINUTE_BASE
        + 5L * AutoHuntingService.GOLD_PER_MINUTE_STEP);
    check(readGold(db, 101) == expectedGold, "gold credited accurately for 30 min");
    check("REWARDED".equals(dao.loadProgressionValue(101, "auto_hunting", "")), "progression REWARDED");
    try (Connection conn = db.open()) {
      AutoHuntingService.AutoHuntingSnapshot snap = AutoHuntingService.loadSnapshot(conn, 101);
      check(AutoHuntingService.STATUS_REWARDED.equals(snap.status()), "snapshot status REWARDED");
      check(snap.huntingTimeMin() == 30, "hunting_time_min recorded as 30");
      check(snap.settledAt() > 0L, "settled_at recorded");
    }
  }

  private void verifyUnenteredAndDuplicateReward(Database db) throws Exception {
    Session fresh = offlineSession(102, 2L, "HunterB");
    long goldBefore = readGold(db, 102);
    List<Packet> offlineReject = dispatch(db, fresh, OP_REWARD, EMPTY);
    check(offlineReject.size() == 1, "offline probe emits empty Results frame");
    Map<String, Object> decodedEmpty =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_REWARD), offlineReject.get(0).body());
    check(((Number) decodedEmpty.get("Results")).longValue() == 0L, "unentered reward Results count=0");
    check(readGold(db, 102) == goldBefore, "unentered reward does not change gold");

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session online = new Session("live-102", channel, null);
      online.characterId(102);
      online.accountId(2L);
      online.account("HunterB");
      byte[] wrapped = wrapNativeEnvelope(OP_REWARD, EMPTY);
      List<Packet> onlineReject = new ArrayList<>();
      boolean onlineHandled =
          P12WaveRouter.dispatch(
              db,
              P12WaveRouter.batchEngineFor(db),
              online,
              new Packet(OP_REWARD, wrapped),
              onlineReject::add);
      check(onlineHandled, "online unentered reward route handled");
      check(onlineReject.isEmpty(), "online unentered reward suppressed by zenith.suppressUnresolvedReply");
      check(readGold(db, 102) == goldBefore, "online unentered reward does not change gold");
    } finally {
      channel.finishAndReleaseAll();
    }

    Session rewarded = offlineSession(101, 1L, "HunterA");
    long goldAfterFirst = readGold(db, 101);
    List<Packet> dupFrames = dispatch(db, rewarded, OP_REWARD, EMPTY);
    check(dupFrames.size() == 1, "duplicate reward offline returns empty Results");
    Map<String, Object> dupDecoded =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_REWARD), dupFrames.get(0).body());
    check(((Number) dupDecoded.get("Results")).longValue() == 0L, "duplicate reward Results count=0");
    check(readGold(db, 101) == goldAfterFirst, "duplicate reward must not re-grant gold");
  }

  private void verifyAdmissionAndCancelFlow(Database db) throws Exception {
    Session lowLevel = offlineSession(102, 2L, "HunterB");
    Map<String, Object> emptyEnter = decodeReply(db, lowLevel, OP_ENTER, EMPTY);
    check(((Number) emptyEnter.get("Result")).intValue() == 1, "empty enter rejected");
    check(((Number) emptyEnter.get("OidPlayers")).longValue() == 0L, "rejected enter OidPlayers empty");

    Map<String, Object> tooHighStep = decodeReply(db, lowLevel, OP_ENTER, encodeEnter("Region_High", 10));
    check(((Number) tooHighStep.get("Result")).intValue() == 1, "step > character level rejected");

    Map<String, Object> cancelIdle = decodeReply(db, lowLevel, OP_CANCEL, EMPTY);
    check(((Number) cancelIdle.get("Result")).intValue() == 1, "cancel without active session returns Result=1");

    List<Packet> enterOk = dispatch(db, lowLevel, OP_ENTER, encodeEnter("Region_Low", 2));
    check(enterOk.size() == 1, "valid enter succeeds");
    decodeEnterSuccess(enterOk.get(0).body(), 102L);

    Map<String, Object> dupEnter = decodeReply(db, lowLevel, OP_ENTER, encodeEnter("Region_Other", 2));
    check(((Number) dupEnter.get("Result")).intValue() == 1, "duplicate enter while ACTIVE rejected");

    Map<String, Object> cancelOk = decodeReply(db, lowLevel, OP_CANCEL, EMPTY);
    check(((Number) cancelOk.get("Result")).intValue() == 0, "cancel ACTIVE returns Result=0");
    check(((Number) cancelOk.get("OidPlayer")).longValue() == 102L, "cancel returns OidPlayer=102");

    long goldAfterCancel = readGold(db, 102);
    List<Packet> rewardAfterCancel = dispatch(db, lowLevel, OP_REWARD, EMPTY);
    Map<String, Object> decAfterCancel =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_REWARD), rewardAfterCancel.get(0).body());
    check(((Number) decAfterCancel.get("Results")).longValue() == 0L, "reward after CANCELLED rejected");
    check(readGold(db, 102) == goldAfterCancel, "reward after CANCELLED grants 0 gold");

    List<Packet> reEnter = dispatch(db, lowLevel, OP_ENTER, encodeEnter("Region_Low", 1));
    decodeEnterSuccess(reEnter.get(0).body(), 102L);
  }

  private void verifyDurationCapAndClockRollback(Database db) throws Exception {
    Session hunter = offlineSession(103, 3L, "HunterC");
    List<Packet> enterFrames = dispatch(db, hunter, OP_ENTER, encodeEnter("Region_Cap", 4));
    decodeEnterSuccess(enterFrames.get(0).body(), 103L);

    long goldBefore = readGold(db, 103);
    shiftStartedAt(db, 103, 600L);
    List<Packet> rollbackFrames = dispatch(db, hunter, OP_REWARD, EMPTY);
    Map<String, Object> rollbackDec =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_REWARD), rollbackFrames.get(0).body());
    check(((Number) rollbackDec.get("Results")).longValue() == 0L, "clock rollback rejected");
    check(readGold(db, 103) == goldBefore, "clock rollback produces no gold change");

    shiftStartedAt(db, 103, -610L);
    List<Packet> zeroMinFrames = dispatch(db, hunter, OP_REWARD, EMPTY);
    Map<String, Object> zeroMinDec =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_REWARD), zeroMinFrames.get(0).body());
    check(((Number) zeroMinDec.get("Results")).longValue() == 0L, "sub-minute duration rejected");
    check(readGold(db, 103) == goldBefore, "sub-minute duration produces no gold change");

    shiftStartedAt(db, 103, -1440L * 60L);
    List<Packet> capFrames = dispatch(db, hunter, OP_REWARD, EMPTY);
    List<byte[]> capItems =
        P12BinaryWireCodec.decodeFixedArrayS2c(S2C_REWARD, capFrames.get(0).body(), 4, false);
    check(capItems.size() == 1 && new PacketReader(capItems.get(0)).u32() == 0L, "capped reward succeeds");

    long expectedCappedGold =
        goldBefore
            + (long) AutoHuntingService.MAX_SESSION_MINUTES
                * (AutoHuntingService.GOLD_PER_MINUTE_BASE
                    + 4L * AutoHuntingService.GOLD_PER_MINUTE_STEP);
    check(readGold(db, 103) == expectedCappedGold, "reward gold strictly capped at MAX_SESSION_MINUTES");
    try (Connection conn = db.open()) {
      AutoHuntingService.AutoHuntingSnapshot snap = AutoHuntingService.loadSnapshot(conn, 103);
      check(snap.huntingTimeMin() == AutoHuntingService.MAX_SESSION_MINUTES, "recorded minutes capped");
    }
  }

  private void verifyDdlPrecommitSurvivesRollback(Path tempDir) throws Exception {
    Database bareDb = new Database(tempDir.resolve("bare-ddl.db").toString());
    Session actor = offlineSession(201, 20L, "NoTableUser");
    Map<String, Object> rejected = decodeReply(bareDb, actor, OP_ENTER, encodeEnter("Region_X", 1));
    check(((Number) rejected.get("Result")).intValue() == 1, "missing game_character safely rejected");
    try (Connection conn = bareDb.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p12_auto_hunting_session'");
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "p12_auto_hunting_session DDL survived business rollback");
    }
  }

  private void decodeEnterSuccess(byte[] body, long expectedOid) {
    PacketReader reader = new PacketReader(body);
    check(reader.u16() == TAG_OID_PLAYERS, "OidPlayers tag16 == 38440");
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "OidPlayers array type16 == 14652");
    check(reader.u32() == 1L, "OidPlayers count == 1");
    check(reader.u64() == expectedOid, "OidPlayers[0] == characterId");
    check(reader.u32() == 0L, "EnterAutoHuntingResult Result == 0");
    check(reader.remaining() == 0, "EnterAutoHuntingResult 0 unread bytes");
  }

  private byte[] encodeEnter(String regionId, int stepLevel) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(regionId))
        .u32(stepLevel)
        .toByteArray();
  }

  private byte[] wrapNativeEnvelope(int opcode, byte[] payload) {
    int totalLen = 6 + payload.length;
    return new PacketWriter()
        .u16(totalLen)
        .u16(opcode)
        .u16(0)
        .bytes(payload)
        .toByteArray();
  }

  private Session offlineSession(int characterId, long accountId, String account) {
    Session session = new Session("offline-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account(account);
    session.playerSerial(characterId + 500);
    return session;
  }

  private List<Packet> dispatch(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "route handled for op=0x" + Integer.toHexString(opcode));
    return sink;
  }

  private Map<String, Object> decodeReply(Database db, Session session, int opcode, byte[] body) {
    List<Packet> frames = dispatch(db, session, opcode, body);
    check(frames.size() == 1, "expected 1 reply frame for op=0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), frames.get(0).body());
  }

  private void shiftStartedAt(Database db, int characterId, long deltaSeconds) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.runAtomic(
        true,
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "UPDATE p12_auto_hunting_session SET started_at = started_at + ? WHERE character_id = ?")) {
            ps.setLong(1, deltaSeconds);
            ps.setInt(2, characterId);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private long readGold(Database db, int characterId) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.flush();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character exists for gold read");
        return rs.getLong(1);
      }
    }
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions.incrementAndGet();
  }
}
