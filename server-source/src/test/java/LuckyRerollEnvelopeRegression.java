// 【模块职责】验证 0xCD42 词条重铸信封白名单对 0 或 4 字节载荷、防重放与畸形长度拦截的契约一致性。
// 【上游入口与下游输出】经 P12EconomyService.handleWave2 与 P12WaveRouter.dispatch 派发 0xCD42 并校验回包 Type、扣费与复式账本。
// 【线程模型与不变量】单测独占隔离临时 SQLite 库，校验合法重铸准确扣费记账、非法长度/无信封/重放包严格拒收且零扣费。
// 【安全修改指南】以 java -ea LuckyRerollEnvelopeRegression 运行，不得修改正式玩家存档或原版经济费率。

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
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class LuckyRerollEnvelopeRegression {
  private static final int OP_REROLL = P12EconomyService.OP_LUCKY_REROLL_AFFIX;
  private static int assertions;

  private LuckyRerollEnvelopeRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("LuckyRerollEnvelopeRegression failed: " + label);
    }
  }

  private static Session makeOfflineSession(int charId, long accountId, String name) {
    Session s = new Session("lucky-reroll-offline-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static Session makeOnlineSession(EmbeddedChannel ch, int charId, long accountId, String name) {
    Session s = new Session("lucky-reroll-online-" + charId, ch, Stage.GAME);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    s.villageEntry(true);
    return s;
  }

  private static byte[] u32Body(int value) {
    return new PacketWriter().u32(value).toByteArray();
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

  private static void verifyJournalBalanced(Database db, long expectedTxCount, long expectedGoldConsumed)
      throws Exception {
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

  private static Map<String, Object> callEconomyService(
      P12WaveStateDao dao, Session session, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao, session.characterId(), session, "", new Packet(OP_REROLL, body), overrides);
    return overrides;
  }

  private static int intField(Map<String, Object> map, String key) {
    Object value = map.get(key);
    check(value instanceof Number, "field " + key + " is numeric");
    return ((Number) value).intValue();
  }

  private static long[] dispatchWireReroll(Database db, Session actor, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, actor, new Packet(OP_REROLL, body), sink::add);
    check(handled && sink.size() == 1, "P12WaveRouter handled 0xCD42 with single reply");
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(OP_REROLL);
    check(sink.get(0).opcode() == schema.s2cOpcode(), "S2C opcode matches 0xCD42 route schema");
    PacketReader reader = new PacketReader(sink.get(0).body());
    return new long[] {reader.u32(), reader.u32()};
  }

  private static void verifyOfflineChannel(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeOfflineSession(101, 1L, "Alice");

    Map<String, Object> empty = callEconomyService(dao, alice, new byte[0]);
    check(intField(empty, "Result") == 0 && intField(empty, "Type") == 1,
        "offline 0-byte 0xCD42 returns Result=0, Type=1");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 9900L,
        "offline 0-byte 0xCD42 deducts 100 gold");
    verifyJournalBalanced(db, 1L, 100L);

    Map<String, Object> type2 = callEconomyService(dao, alice, u32Body(2));
    check(intField(type2, "Result") == 0 && intField(type2, "Type") == 2,
        "offline 4-byte rerollType=2 returns Result=0, Type=2");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 9800L,
        "offline 4-byte rerollType=2 deducts 100 gold");
    verifyJournalBalanced(db, 2L, 200L);

    Map<String, Object> type0 = callEconomyService(dao, alice, u32Body(0));
    check(intField(type0, "Result") == 0 && intField(type0, "Type") == 1,
        "offline 4-byte rerollType=0 clamps to Type=1");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 9700L,
        "offline 4-byte rerollType=0 deducts 100 gold");
    verifyJournalBalanced(db, 3L, 300L);

    for (int badLen : new int[] {1, 2, 3, 8}) {
      Map<String, Object> bad = callEconomyService(dao, alice, new byte[badLen]);
      check(intField(bad, "Result") == 1, "offline malformed len=" + badLen + " rejected");
    }
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 9700L,
        "offline malformed payloads deduct 0 gold");
    verifyJournalBalanced(db, 3L, 300L);

    long[] wireOffline = dispatchWireReroll(db, alice, u32Body(2));
    check(wireOffline[0] == 0L && wireOffline[1] == 2L,
        "P12WaveRouter offline 4-byte rerollType=2 returns Result=0, Type=2");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 9600L,
        "P12WaveRouter offline 4-byte 0xCD42 deducts 100 gold");
    verifyJournalBalanced(db, 4L, 400L);
  }

  private static void verifyOnlineChannel(Database db, P12WaveStateDao dao) throws Exception {
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session onlineBob = makeOnlineSession(ch, 102, 2L, "Bob");

      // Bare packets without envelope must be rejected with 0 gold deducted
      check(intField(callEconomyService(dao, onlineBob, new byte[0]), "Result") == 1,
          "online bare 0-byte 0xCD42 rejected");
      check(intField(callEconomyService(dao, onlineBob, u32Body(2)), "Result") == 1,
          "online bare 4-byte 0xCD42 rejected");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == 10000L,
          "online bare 0xCD42 deducts 0 gold");

      // Valid enveloped 0-byte (seq=1) -> Result=0, Type=1
      byte[] env0 = wrapNativeEnvelope(OP_REROLL, new byte[0], 1);
      Map<String, Object> ok0 = callEconomyService(dao, onlineBob, env0);
      check(intField(ok0, "Result") == 0 && intField(ok0, "Type") == 1,
          "online enveloped 0-byte 0xCD42 returns Result=0, Type=1");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == 9900L,
          "online enveloped 0-byte 0xCD42 deducts 100 gold");
      verifyJournalBalanced(db, 5L, 500L);

      // Valid enveloped 4-byte rerollType=2 (seq=2) -> Result=0, Type=2
      byte[] env4 = wrapNativeEnvelope(OP_REROLL, u32Body(2), 2);
      Map<String, Object> ok4 = callEconomyService(dao, onlineBob, env4);
      check(intField(ok4, "Result") == 0 && intField(ok4, "Type") == 2,
          "online enveloped 4-byte rerollType=2 returns Result=0, Type=2");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == 9800L,
          "online enveloped 4-byte 0xCD42 deducts 100 gold");
      verifyJournalBalanced(db, 6L, 600L);

      // Replayed seq=2 must be rejected with 0 gold deducted
      Map<String, Object> replay = callEconomyService(dao, onlineBob, env4);
      check(intField(replay, "Result") == 1, "online replayed seq=2 0xCD42 rejected");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == 9800L,
          "online replay deducts 0 gold");
      verifyJournalBalanced(db, 6L, 600L);

      verifyOnlineMalformedAndWire(db, dao, onlineBob, 3);
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyOnlineMalformedAndWire(
      Database db, P12WaveStateDao dao, Session onlineBob, int startSeq) throws Exception {
    int seq = startSeq;
    for (int badLen : new int[] {1, 2, 3, 8}) {
      byte[] badEnv = wrapNativeEnvelope(OP_REROLL, new byte[badLen], seq++);
      check(intField(callEconomyService(dao, onlineBob, badEnv), "Result") == 1,
          "online enveloped malformed len=" + badLen + " rejected");
    }
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == 9800L,
        "online malformed payloads deduct 0 gold");
    verifyJournalBalanced(db, 6L, 600L);

    // Wire-level P12WaveRouter path (P12WaveHandlers -> verifyLuckyWriteEnvelope)
    byte[] envWire = wrapNativeEnvelope(OP_REROLL, u32Body(3), seq);
    long[] wireOnline = dispatchWireReroll(db, onlineBob, envWire);
    check(wireOnline[0] == 0L && wireOnline[1] == 3L,
        "P12WaveRouter online enveloped 4-byte rerollType=3 returns Result=0, Type=3");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == 9700L,
        "P12WaveRouter online 4-byte 0xCD42 deducts 100 gold");
    verifyJournalBalanced(db, 7L, 700L);
  }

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
}
