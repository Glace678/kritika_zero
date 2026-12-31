// 【模块职责】验证 0xCD42 词条重铸信封白名单对 0/4 字节载荷、在线防重放与畸形长度拦截的契约一致性。
// 【上游入口与下游输出】经 P12EconomyService.handleWave2 分发 0xCD42，校验回包 Result/Type、金币扣费与复式账本。
// 【线程模型与不变量】单测独占隔离临时 SQLite 库，确保合法请求扣费记账平衡且非法/重放请求零扣费。
// 【安全修改指南】编译 server.jar 后以 java -ea LuckyRerollEnvelopeRegression 运行，不触碰正式数据库。

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class LuckyRerollEnvelopeRegression {
  private static int assertions;

  private LuckyRerollEnvelopeRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("lucky-reroll-envelope-");
    Path dbPath = tempDir.resolve("lucky_reroll.db");
    try {
      Database db = new Database(dbPath.toString());
      seedSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyOfflineChannel(db, dao);
      verifyOnlineChannel(db, dao);
      System.out.println("{\"luckyRerollEnvelopeAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      try (var walk = Files.walk(tempDir)) {
        walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void verifyOfflineChannel(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(101, 1L, "Alice", null, null);

    Map<String, Object> emptyRes = dispatchReroll(dao, alice, new byte[0]);
    check(asInt(emptyRes.get("Result")) == 0, "offline 0-byte 0xCD42 succeeds");
    check(asInt(emptyRes.get("Type")) == 1, "offline 0-byte 0xCD42 defaults Type=1");
    check(goldOf(db, 101) == 9900L, "offline 0-byte 0xCD42 deducts 100 gold");
    verifyJournalBalanced(db, 1L, 100L);

    Map<String, Object> type2Res = dispatchReroll(dao, alice, u32(2));
    check(asInt(type2Res.get("Result")) == 0, "offline 4-byte rerollType=2 succeeds");
    check(asInt(type2Res.get("Type")) == 2, "offline 4-byte rerollType=2 echoes Type=2");
    check(goldOf(db, 101) == 9800L, "offline 4-byte rerollType=2 deducts 100 gold");
    verifyJournalBalanced(db, 2L, 200L);

    Map<String, Object> type0Res = dispatchReroll(dao, alice, u32(0));
    check(asInt(type0Res.get("Result")) == 0, "offline 4-byte rerollType=0 succeeds");
    check(asInt(type0Res.get("Type")) == 1, "offline 4-byte rerollType=0 clamps to Type=1");
    check(goldOf(db, 101) == 9700L, "offline 4-byte rerollType=0 deducts 100 gold");
    verifyJournalBalanced(db, 3L, 300L);

    for (int badLen : new int[] {1, 2, 3, 8}) {
      Map<String, Object> badRes = dispatchReroll(dao, alice, new byte[badLen]);
      check(asInt(badRes.get("Result")) == 1, "offline " + badLen + "-byte 0xCD42 rejected");
    }
    check(goldOf(db, 101) == 9700L, "offline malformed lengths deduct 0 gold");
    verifyJournalBalanced(db, 3L, 300L);
  }

  private static void verifyOnlineChannel(Database db, P12WaveStateDao dao) throws Exception {
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session bob = makeSession(102, 2L, "Bob", ch, Stage.GAME);
      verifyOnlineRejectsBareAndTampered(db, dao, bob);
      verifyOnlineValidAndReplay(db, dao, bob);
      verifyOnlineMalformedLengths(db, dao, bob);
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyOnlineRejectsBareAndTampered(
      Database db, P12WaveStateDao dao, Session bob) throws Exception {
    check(asInt(dispatchReroll(dao, bob, new byte[0]).get("Result")) == 1,
        "online bare 0-byte 0xCD42 rejected");
    check(asInt(dispatchReroll(dao, bob, u32(2)).get("Result")) == 1,
        "online bare 4-byte 0xCD42 rejected");

    byte[] tampered = wrapNativeEnvelope(P12EconomyService.OP_LUCKY_REROLL_AFFIX, u32(2), 1);
    tampered[tampered.length - 1] ^= 0x0F;
    check(asInt(dispatchReroll(dao, bob, tampered).get("Result")) == 1,
        "online tampered CRC16 4-byte 0xCD42 rejected");
    check(goldOf(db, 102) == 10000L, "online bare/tampered packets deduct 0 gold");
    verifyJournalBalanced(db, 3L, 300L);
  }

  private static void verifyOnlineValidAndReplay(
      Database db, P12WaveStateDao dao, Session bob) throws Exception {
    byte[] env0 = wrapNativeEnvelope(P12EconomyService.OP_LUCKY_REROLL_AFFIX, new byte[0], 1);
    Map<String, Object> res0 = dispatchReroll(dao, bob, env0);
    check(asInt(res0.get("Result")) == 0, "online enveloped 0-byte 0xCD42 succeeds");
    check(asInt(res0.get("Type")) == 1, "online enveloped 0-byte 0xCD42 returns Type=1");
    check(goldOf(db, 102) == 9900L, "online enveloped 0-byte 0xCD42 deducts 100 gold");
    verifyJournalBalanced(db, 4L, 400L);

    check(asInt(dispatchReroll(dao, bob, env0).get("Result")) == 1,
        "online replayed seq=1 0-byte 0xCD42 rejected");
    check(goldOf(db, 102) == 9900L, "online replay seq=1 deducts 0 gold");

    byte[] env4 = wrapNativeEnvelope(P12EconomyService.OP_LUCKY_REROLL_AFFIX, u32(2), 2);
    Map<String, Object> res4 = dispatchReroll(dao, bob, env4);
    check(asInt(res4.get("Result")) == 0, "online enveloped 4-byte rerollType=2 succeeds");
    check(asInt(res4.get("Type")) == 2, "online enveloped 4-byte rerollType=2 returns Type=2");
    check(goldOf(db, 102) == 9800L, "online enveloped 4-byte 0xCD42 deducts 100 gold");
    verifyJournalBalanced(db, 5L, 500L);

    check(asInt(dispatchReroll(dao, bob, env4).get("Result")) == 1,
        "online replayed seq=2 4-byte 0xCD42 rejected");
    check(goldOf(db, 102) == 9800L, "online replay seq=2 deducts 0 gold");
    verifyJournalBalanced(db, 5L, 500L);
  }

  private static void verifyOnlineMalformedLengths(
      Database db, P12WaveStateDao dao, Session bob) throws Exception {
    int seq = 3;
    for (int badLen : new int[] {2, 3, 8}) {
      byte[] badEnv = wrapNativeEnvelope(P12EconomyService.OP_LUCKY_REROLL_AFFIX, new byte[badLen], seq++);
      check(asInt(dispatchReroll(dao, bob, badEnv).get("Result")) == 1,
          "online enveloped " + badLen + "-byte 0xCD42 rejected");
    }
    check(goldOf(db, 102) == 9800L, "online malformed lengths deduct 0 gold");
    verifyJournalBalanced(db, 5L, 500L);
  }

  private static Map<String, Object> dispatchReroll(P12WaveStateDao dao, Session actor, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    Packet packet = new Packet(P12EconomyService.OP_LUCKY_REROLL_AFFIX, body);
    P12EconomyService.handleWave2(dao, actor.characterId(), actor, null, packet, overrides);
    return overrides;
  }

  private static byte[] u32(int value) {
    return new PacketWriter().u32(value).toByteArray();
  }

  private static int asInt(Object value) {
    check(value instanceof Number, "expected numeric field but got " + value);
    return ((Number) value).intValue();
  }

  private static Session makeSession(
      int charId, long accountId, String name, EmbeddedChannel ch, Stage stage) {
    Session s = new Session("lucky-reroll-" + charId + (ch == null ? "-off" : "-on"), ch, stage);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return body;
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
    exec(db, "INSERT INTO account VALUES(1,'Alice',1000,0),(2,'Bob',1000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'Alice',10000,0,NULL,'now'),"
        + "(102,2,'Bob',10000,0,NULL,'now')");
    exec(db, "INSERT INTO p12_lucky_config VALUES(30, 1, 100, 100, 200, 1)");
  }

  private static long goldOf(Database db, int charId) throws Exception {
    return queryLong(db, "SELECT gold FROM game_character WHERE id=?", charId);
  }

  private static void verifyJournalBalanced(
      Database db, long expectedTxCount, long expectedGoldConsumed) throws Exception {
    check(queryLong(db, "SELECT COUNT(*) FROM economy_ledger_tx") == expectedTxCount,
        "economy_ledger_tx count == " + expectedTxCount);
    check(queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal") == expectedTxCount * 2L,
        "double-entry journal has 2 rows per tx");
    check(queryLong(db, "SELECT COUNT(*) FROM (SELECT tx_id,pair_no FROM economy_double_entry_journal"
        + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
        "double-entry journal strictly balanced");
    check(queryLong(db, "SELECT balance FROM economy_system_account"
        + " WHERE account='system:sink:lucky' AND asset='GOLD'") == expectedGoldConsumed,
        "system:sink:lucky GOLD balance == " + expectedGoldConsumed);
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

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("LuckyRerollEnvelopeRegression failed: " + label);
    }
  }
}
