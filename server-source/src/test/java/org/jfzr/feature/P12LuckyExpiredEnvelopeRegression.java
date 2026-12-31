/* 【模块职责】回归验证 0x57F3 (OP_LUCKY_EVENT_EXPIRED) 在线写信封校验、防重放序号与离线兼容及死分支清理。
 * 【上游入口与下游输出】经 P12WaveRouter/P12WaveHandlers 派发 0x57F3，校验在线非法帧拒绝、合法帧写库与 stateful_ack 零回包。
 * 【线程模型与不变量】隔离临时 SQLite 库与 EmbeddedChannel 单线程运行；非法在线请求不改写 e2_lucky_state 与 e2_lucky_affix_state。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.feature.P12LuckyExpiredEnvelopeRegression 运行。
 */

package org.jfzr.feature;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class P12LuckyExpiredEnvelopeRegression {
  private static final int OP_EXPIRED = ContractAndLuckyService.OP_LUCKY_EVENT_EXPIRED;
  private static final int OP_CHANGE = ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER;
  private static final int[] CRC16_TABLE = buildCrc16Table();
  private static int assertions;

  private P12LuckyExpiredEnvelopeRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("P12LuckyExpiredEnvelopeRegression failed: " + label);
    }
  }

  private static int[] buildCrc16Table() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }

  private static int crcStep(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CRC16_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static byte[] wrapEnvelope(int opcode, byte[] payload, int seq) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[body.length - 3] = (byte) (seq & 0xFF);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = crcStep(crcStep(crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8),
        stream), stream >>> 8), opcode), opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static Session makeSession(
      String id, EmbeddedChannel ch, int charId, long accountId, String account) {
    Session s = new Session(id, ch, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(account);
    s.villageEntry(true);
    return s;
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE p12_lucky_config(round_id INTEGER PRIMARY KEY,"
        + " min_number INTEGER, max_number INTEGER, draw_cost_gold INTEGER,"
        + " fix_cost_gold INTEGER, active INTEGER)");
    exec(db, "INSERT INTO account VALUES(1, 'Alice', 1000, 0), (2, 'Bob', 1000, 0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101, 1, 'Alice', 50000, 0, NULL, 'now'),"
        + "(102, 2, 'Bob', 50000, 0, NULL, 'now')");
    exec(db, "INSERT INTO p12_lucky_config VALUES(50, 1, 100, 100, 200, 1)");
  }

  private static List<Packet> dispatch(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "P12WaveRouter handled op=0x" + Integer.toHexString(opcode));
    return sink;
  }

  private static void assertNotExpired(Database db, int charId, String stage) throws Exception {
    check(queryLong(db, "SELECT event_active FROM e2_lucky_state WHERE character_id=?", charId) == 1L,
        stage + ": event_active remains 1");
    check(queryLong(db,
        "SELECT COALESCE(MAX(expired_round_id), 0) FROM e2_lucky_affix_state WHERE character_id=?",
        charId) == 0L, stage + ": expired_round_id not written");
  }

  private static void verifyOnlineRejections(
      Database db, P12WaveStateDao dao, Session onlineAlice, EmbeddedChannel blankCh) throws Exception {
    P12BinaryWireCodec.RouteSchema expSchema = P12BinaryWireCodec.route(OP_EXPIRED);

    // Seed active state for Alice via valid enveloped 0x1D57 (seq=7)
    byte[] changeBody = wrapEnvelope(OP_CHANGE, new PacketWriter().u32(42).toByteArray(), 7);
    List<Packet> initReplies = dispatch(db, onlineAlice, OP_CHANGE, changeBody);
    check(initReplies.size() == 1, "online 0x1D57 seq=7 succeeds");
    assertNotExpired(db, 101, "after init");

    // 1. Unenveloped 0x57F3 rejected
    Map<String, Object> noEnv = P12WaveHandlers.applyBusinessLogic(
        dao, onlineAlice, expSchema, new Packet(OP_EXPIRED, new byte[0]));
    check(Integer.valueOf(1).equals(noEnv.get("Result")), "unenveloped 0x57F3 returns Result=1");
    check(dispatch(db, onlineAlice, OP_EXPIRED, new byte[0]).isEmpty(),
        "unenveloped 0x57F3 keeps stateful_ack 0 replies");
    assertNotExpired(db, 101, "unenveloped");

    // 2. Blank account with valid CRC16 envelope rejected
    Session blankAccount = makeSession("online-blank", blankCh, 101, 1L, "");
    byte[] validForBlank = wrapEnvelope(OP_EXPIRED, new byte[0], 11);
    Map<String, Object> blankRes = P12WaveHandlers.applyBusinessLogic(
        dao, blankAccount, expSchema, new Packet(OP_EXPIRED, validForBlank));
    check(Integer.valueOf(1).equals(blankRes.get("Result")), "blank account 0x57F3 returns Result=1");
    check(dispatch(db, blankAccount, OP_EXPIRED, validForBlank).isEmpty(),
        "blank account 0x57F3 keeps stateful_ack 0 replies");
    assertNotExpired(db, 101, "blank account");

    // 3. Tampered CRC16 rejected
    byte[] tampered = wrapEnvelope(OP_EXPIRED, new byte[0], 8);
    tampered[tampered.length - 1] ^= 0x01;
    Map<String, Object> tamperedRes = P12WaveHandlers.applyBusinessLogic(
        dao, onlineAlice, expSchema, new Packet(OP_EXPIRED, tampered));
    check(Integer.valueOf(1).equals(tamperedRes.get("Result")), "tampered CRC16 0x57F3 returns Result=1");
    assertNotExpired(db, 101, "tampered crc");

    // 4. Non-empty payload with valid CRC16 rejected (expected 0..0 bytes)
    byte[] extraPayload = wrapEnvelope(OP_EXPIRED, new byte[] {1, 2, 3, 4}, 9);
    Map<String, Object> extraRes = P12WaveHandlers.applyBusinessLogic(
        dao, onlineAlice, expSchema, new Packet(OP_EXPIRED, extraPayload));
    check(Integer.valueOf(1).equals(extraRes.get("Result")), "extra payload 0x57F3 returns Result=1");
    assertNotExpired(db, 101, "extra payload");

    // 5. Replayed sequence number (seq=7) rejected
    byte[] replaySeq = wrapEnvelope(OP_EXPIRED, new byte[0], 7);
    Map<String, Object> replayRes = P12WaveHandlers.applyBusinessLogic(
        dao, onlineAlice, expSchema, new Packet(OP_EXPIRED, replaySeq));
    check(Integer.valueOf(1).equals(replayRes.get("Result")), "replayed seq=7 0x57F3 returns Result=1");
    assertNotExpired(db, 101, "replayed seq");
  }

  private static void verifyOnlineValidAndOfflineCompat(
      Database db, P12WaveStateDao dao, Session onlineAlice) throws Exception {
    P12BinaryWireCodec.RouteSchema expSchema = P12BinaryWireCodec.route(OP_EXPIRED);

    // Valid online 0x57F3 with incremented seq=8 succeeds and emits 0 S2C replies
    byte[] validSeq8 = wrapEnvelope(OP_EXPIRED, new byte[0], 8);
    List<Packet> replies = dispatch(db, onlineAlice, OP_EXPIRED, validSeq8);
    check(replies.isEmpty(), "valid online 0x57F3 emits 0 S2C replies (stateful_ack)");
    check(queryLong(db, "SELECT event_active FROM e2_lucky_state WHERE character_id=101") == 0L,
        "valid online 0x57F3 sets event_active=0");
    check(queryLong(db, "SELECT expired_round_id FROM e2_lucky_affix_state WHERE character_id=101") == 50L,
        "valid online 0x57F3 records expired_round_id=50");

    // Immediate replay of seq=8 rejected
    Map<String, Object> replay8 = P12WaveHandlers.applyBusinessLogic(
        dao, onlineAlice, expSchema, new Packet(OP_EXPIRED, validSeq8));
    check(Integer.valueOf(1).equals(replay8.get("Result")), "replayed seq=8 0x57F3 returns Result=1");

    // Offline session (channel == null) raw empty payload remains compatible
    Session offlineBob = makeSession("offline-bob", null, 102, 2L, "Bob");
    dispatch(db, offlineBob, OP_CHANGE, new PacketWriter().u32(77).toByteArray());
    assertNotExpired(db, 102, "offline bob init");
    List<Packet> offlineReplies = dispatch(db, offlineBob, OP_EXPIRED, new byte[0]);
    check(offlineReplies.isEmpty(), "offline 0x57F3 emits 0 S2C replies");
    check(queryLong(db, "SELECT event_active FROM e2_lucky_state WHERE character_id=102") == 0L,
        "offline 0x57F3 sets event_active=0");
    check(queryLong(db, "SELECT expired_round_id FROM e2_lucky_affix_state WHERE character_id=102") == 50L,
        "offline 0x57F3 records expired_round_id=50");
  }

  private static void verifyWhitelistAndDeadBranchRemoved(P12WaveStateDao dao) {
    check(P12EconomyService.isLuckyWriteOpcode(OP_EXPIRED),
        "isLuckyWriteOpcode includes OP_LUCKY_EVENT_EXPIRED");
    Session offline = makeSession("wave2-direct", null, 101, 1L, "Alice");
    Map<String, Object> overrides = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao, 101, offline, "LuckyNumbersSystem", new Packet(OP_EXPIRED, new byte[0]), overrides);
    check(overrides.isEmpty(), "P12EconomyService.handleWave2 no longer handles lucky opcodes");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("p12-lucky-expired-envelope-");
    Path dbPath = tempDir.resolve("lucky-expired-envelope.db");
    EmbeddedChannel aliceCh = new EmbeddedChannel();
    EmbeddedChannel blankCh = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedSchema(db);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        Session onlineAlice = makeSession("online-alice", aliceCh, 101, 1L, "Alice");
        verifyWhitelistAndDeadBranchRemoved(dao);
        verifyOnlineRejections(db, dao, onlineAlice, blankCh);
        verifyOnlineValidAndOfflineCompat(db, dao, onlineAlice);
        System.out.println("{\"p12LuckyExpiredEnvelopeAssertions\":" + assertions + ",\"status\":\"PASS\"}");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      aliceCh.finishAndReleaseAll();
      blankCh.finishAndReleaseAll();
      try (var walk = Files.walk(tempDir)) {
        walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
