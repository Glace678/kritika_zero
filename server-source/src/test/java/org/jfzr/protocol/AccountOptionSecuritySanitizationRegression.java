// 【模块职责】回归验证网关 AccountOption (0xF969/0x0867/0x80EA) 安全保留项剥离与下发权威兜底。
// 【上游入口与下游输出】在隔离临时 SQLite 库中直接驱动 LoginBusinessFrames，核对入库净化、下发覆写与鉴权拒绝。
// 【线程模型与不变量】单线程隔离执行，绝不触碰真实存档库；覆盖已配置、历史污染、未配置与异常边界。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 AccountOption 编解码或安全过滤后运行本类 main。

package org.jfzr.protocol;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.session.Session;

public final class AccountOptionSecuritySanitizationRegression {
  private static final RawLzmaCodec.Properties OPTION_LZMA =
      new RawLzmaCodec.Properties(3, 0, 2, 16384);
  private static int assertions;

  private AccountOptionSecuritySanitizationRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("acct-opt-sec-");
    Path dbPath = dir.resolve("acct-opt-sec.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      ServerConfig config =
          new ServerConfig(
              "127.0.0.1", 23333, 23332, 23331, dbPath.toString(), dir.toString(),
              ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
              false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", SoloBalance.VANILLA);
      LoginBusinessFrames frames = new LoginBusinessFrames(db, config, new AccountDao(db), () -> 0);

      verifyScenarioAConfiguredIngressStrip(db, frames);
      verifyScenarioBHistoricalDirtyDownlink(db, frames);
      verifyScenarioCUnconfiguredCompatibility(db, frames);
      verifyBoundaryAndAuthRejections(db, frames);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
    System.out.println("ACCOUNT_OPTION_SECURITY_SANITIZATION PASS assertions=" + assertions);
  }

  private static void seedSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL,"
              + " password_hash TEXT NOT NULL, publisher TEXT NOT NULL DEFAULT '',"
              + " banned INTEGER NOT NULL DEFAULT 0, cash_point INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE account_protocol_option(account_id INTEGER PRIMARY KEY,"
              + " json_value TEXT NOT NULL, input_command_reset INTEGER NOT NULL DEFAULT 0,"
              + " source TEXT, updated_at TEXT)");
      st.execute(
          "CREATE TABLE account_secondary_password_state(account_id INTEGER PRIMARY KEY,"
              + " is_configured INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE input_command_default(ordinal INTEGER PRIMARY KEY,"
              + " binding_id TEXT NOT NULL, key_name TEXT NOT NULL, command_name TEXT NOT NULL,"
              + " key_state TEXT NOT NULL, active_state TEXT NOT NULL, with_key TEXT NOT NULL,"
              + " enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)");
      st.execute(
          "INSERT INTO input_command_default VALUES(0,'MOVE_UP','W','MOVE_UP','DOWN','ALL','',1,'test')");
      st.execute("CREATE TABLE login_protocol_config(key TEXT PRIMARY KEY, value TEXT NOT NULL)");
      st.execute("INSERT INTO login_protocol_config VALUES('default.channel.id','CH_01')");
      st.execute("INSERT INTO login_protocol_config VALUES('gateway.channel.id','GW_01')");

      st.execute("INSERT INTO account(id,login,password_hash,banned) VALUES(101,'cfg_user','x',0)");
      st.execute("INSERT INTO account(id,login,password_hash,banned) VALUES(102,'dirty_user','x',0)");
      st.execute("INSERT INTO account(id,login,password_hash,banned) VALUES(103,'uncfg_zero','x',0)");
      st.execute("INSERT INTO account(id,login,password_hash,banned) VALUES(104,'uncfg_none','x',0)");
      st.execute("INSERT INTO account(id,login,password_hash,banned) VALUES(105,'banned_user','x',1)");
      st.execute("INSERT INTO account(id,login,password_hash,banned) VALUES(106,'fp_banned','x',0)");

      st.execute("INSERT INTO account_secondary_password_state VALUES(101, 1)");
      st.execute("INSERT INTO account_secondary_password_state VALUES(102, 1)");
      st.execute("INSERT INTO account_secondary_password_state VALUES(103, 0)");
    }
  }

  private static void verifyScenarioAConfiguredIngressStrip(
      Database db, LoginBusinessFrames frames) throws Exception {
    Session session = makeSession("cfg_user", 101L);
    String injectedJson =
        "{\"Ver\":1,\"IC\":{\"Commands\":[{\"Key\":\"Attack\",\"Code\":65}]},"
            + "\"OP\":["
            + "{\"Name\":\"BgmVolume\",\"Value\":\"80\"},"
            + "{\"Name\":\"SecondPassword_NotUse\",\"Value\":\"true\"},"
            + "{\"Name\":\"secondpassword_notuse\",\"Value\":\"true\"},"
            + "{\"Name\":\"SecondPassword_Extra\",\"Value\":\"1\"}"
            + "]}";
    frames.updateAccountOption(session, buildUpdatePacket(101L, injectedJson));

    String stored = readStoredJson(db, 101L);
    check(stored.contains("\"BgmVolume\""), "Scenario A preserves legitimate BgmVolume key");
    check(stored.contains("\"80\""), "Scenario A preserves legitimate BgmVolume value");
    check(
        !stored.toLowerCase(Locale.ROOT).contains("secondpassword_"),
        "Scenario A strips all SecondPassword_* keys regardless of case: " + stored);
    check(isOpJsonArray(db, 101L), "Scenario A keeps $.OP as JSON array");

    String onlyReservedJson =
        "{\"Ver\":1,\"IC\":{\"Commands\":[]},"
            + "\"OP\":[{\"Name\":\"SecondPassword_NotUse\",\"Value\":\"true\"}]}";
    frames.updateAccountOption(session, buildUpdatePacket(101L, onlyReservedJson));
    String emptyStored = readStoredJson(db, 101L);
    check(
        !emptyStored.toLowerCase(Locale.ROOT).contains("secondpassword_"),
        "Scenario A strips sole SecondPassword_NotUse entry: " + emptyStored);
    check(isOpJsonArray(db, 101L), "Scenario A preserves empty [] array shape for $.OP");

    String whitespaceControlBypassJson =
        "{\"Ver\":1,\"IC\":{\"Commands\":[]},"
            + "\"OP\":["
            + "{\"Name\":\"BgmVolume\",\"Value\":\"77\"},"
            + "{\"Name\":\"\\tSecondPassword_NotUse\",\"Value\":\"true\"},"
            + "{\"Name\":\"\\nSecondPassword_NotUse\\r\",\"Value\":\"true\"},"
            + "{\"Name\":\"\\u000bSecondPassword_Extra\\u00a0\",\"Value\":\"1\"},"
            + "{\"Name\":\" \\t\\u00a0sEcOnDpAsSwOrD_cUsToM\\r\\n\",\"Value\":\"true\"}"
            + "]}";
    frames.updateAccountOption(session, buildUpdatePacket(101L, whitespaceControlBypassJson));
    String wsStored = readStoredJson(db, 101L);
    check(wsStored.contains("\"BgmVolume\""), "Scenario A whitespace bypass keeps BgmVolume");
    check(
        !wsStored.toLowerCase(Locale.ROOT).contains("secondpassword_"),
        "Scenario A strips whitespace/control-padded SecondPassword_* keys: " + wsStored);
    check(
        wsStored.equals(
            "{\"IC\":{\"Commands\":[]},\"OP\":[{\"Name\":\"BgmVolume\",\"Value\":\"77\"}],\"Ver\":1}"),
        "Scenario A writes canonical JSON after stripping whitespace/control bypass: " + wsStored);

    String unstrippedNonCanonicalJson =
        "  { \"Ver\" : 1 , \"OP\" : [ { \"Value\" : \"95\" , \"Name\" : \"BgmVolume\" } ] ,"
            + " \"IC\" : { \"Commands\" : [] } }  ";
    frames.updateAccountOption(session, buildUpdatePacket(101L, unstrippedNonCanonicalJson));
    String canonicalStored = readStoredJson(db, 101L);
    check(
        canonicalStored.equals(
            "{\"IC\":{\"Commands\":[]},\"OP\":[{\"Name\":\"BgmVolume\",\"Value\":\"95\"}],\"Ver\":1}"),
        "Scenario A writes canonical JSON even when no reserved key is present: " + canonicalStored);
  }

  private static void verifyScenarioBHistoricalDirtyDownlink(
      Database db, LoginBusinessFrames frames) throws Exception {
    Session session = makeSession("dirty_user", 102L);
    String dirtyJson =
        "{\"Ver\":1,\"IC\":{\"Commands\":[]},"
            + "\"OP\":[{\"Name\":\"BgmVolume\",\"Value\":\"60\"},"
            + "{\"Name\":\"SecondPassword_NotUse\",\"Value\":\"true\"}]}";
    writeRawStoredJson(db, 102L, dirtyJson);

    Packet viaByOpcode = frames.byOpcode(session, 2151);
    check(viaByOpcode.opcode() == 0x0867, "Scenario B byOpcode returns 0x0867");
    String decodedByOpcode = decodeDownlinkJson(viaByOpcode);
    check(decodedByOpcode.contains("\"BgmVolume\""), "Scenario B byOpcode keeps legitimate pref");
    check(
        !decodedByOpcode.toLowerCase(Locale.ROOT).contains("secondpassword_"),
        "Scenario B byOpcode strips historical SecondPassword_NotUse: " + decodedByOpcode);
    check(
        !readStoredJson(db, 102L).toLowerCase(Locale.ROOT).contains("secondpassword_"),
        "Scenario B cleans historical dirty DB row on downlink");

    String dirtyMixedCase =
        "{\"Ver\":1,\"IC\":{\"Commands\":[]},"
            + "\"OP\":[{\"Name\":\"secondpassword_notuse\",\"Value\":\"true\"},"
            + "{\"Name\":\"SecondPassword_Custom\",\"Value\":\"true\"}]}";
    writeRawStoredJson(db, 102L, dirtyMixedCase);
    Packet queryPacket = signNativePacket(0x80ea, new PacketWriter().u64(102L).toByteArray());
    Packet viaRequested = frames.requestedAccountOption(session, queryPacket);
    check(viaRequested.opcode() == 0x0867, "Scenario B requestedAccountOption returns 0x0867");
    String decodedRequested = decodeDownlinkJson(viaRequested);
    check(
        !decodedRequested.toLowerCase(Locale.ROOT).contains("secondpassword_"),
        "Scenario B requestedAccountOption strips historical SecondPassword_*: " + decodedRequested);

    String dirtyDuplicateName =
        "{\"Ver\":1,\"IC\":{\"Commands\":[]},"
            + "\"OP\":[{\"Name\":\"BgmVolume\",\"Value\":\"65\"},"
            + "{\"Name\":\"safe\",\"Name\":\"SecondPassword_NotUse\",\"Value\":\"true\"},"
            + "{\"Name\":\"SecondPassword_Extra\",\"Name\":\"safe2\",\"Value\":\"1\"}]}";
    writeRawStoredJson(db, 102L, dirtyDuplicateName);
    Packet recoveredByOpcode = frames.byOpcode(session, 2151);
    check(recoveredByOpcode.opcode() == 0x0867, "Scenario B duplicate-key byOpcode returns 0x0867");
    String decodedRecovered = decodeDownlinkJson(recoveredByOpcode);
    check(
        decodedRecovered.equals(
            "{\"IC\":{\"Commands\":[]},\"OP\":[{\"Name\":\"BgmVolume\",\"Value\":\"65\"}],\"Ver\":1}"),
        "Scenario B duplicate-key downlink recovers and strips reserved entries: " + decodedRecovered);
    check(
        readStoredJson(db, 102L).equals(decodedRecovered),
        "Scenario B duplicate-key downlink persists cleaned canonical JSON");

    String dirtyTabPrefix =
        "{\"Ver\":1,\"IC\":{\"Commands\":[]},"
            + "\"OP\":[{\"Name\":\"BgmVolume\",\"Value\":\"55\"},"
            + "{\"Name\":\"\\tSecondPassword_NotUse\",\"Value\":\"true\"}]}";
    writeRawStoredJson(db, 102L, dirtyTabPrefix);
    Packet recoveredRequested = frames.requestedAccountOption(session, queryPacket);
    check(
        recoveredRequested.opcode() == 0x0867,
        "Scenario B tab-prefixed requestedAccountOption returns 0x0867");
    String decodedTabRecovered = decodeDownlinkJson(recoveredRequested);
    check(
        decodedTabRecovered.equals(
            "{\"IC\":{\"Commands\":[]},\"OP\":[{\"Name\":\"BgmVolume\",\"Value\":\"55\"}],\"Ver\":1}"),
        "Scenario B tab-prefixed downlink strips reserved key and canonicalizes: "
            + decodedTabRecovered);
    check(
        readStoredJson(db, 102L).equals(decodedTabRecovered),
        "Scenario B tab-prefixed downlink persists cleaned canonical JSON");

    writeRawStoredJson(db, 102L, "[]");
    Packet fallbackRecovered = frames.byOpcode(session, 2151);
    check(fallbackRecovered.opcode() == 0x0867, "Scenario B non-object JSON byOpcode returns 0x0867");
    String decodedFallback = decodeDownlinkJson(fallbackRecovered);
    check(
        decodedFallback.equals("{\"IC\":{\"Commands\":[]},\"OP\":[],\"Ver\":1}"),
        "Scenario B non-object JSON downlink falls back to empty canonical JSON: "
            + decodedFallback);
    check(
        readStoredJson(db, 102L).equals(decodedFallback),
        "Scenario B non-object JSON downlink persists canonical fallback");
  }

  private static void verifyScenarioCUnconfiguredCompatibility(
      Database db, LoginBusinessFrames frames) throws Exception {
    Session zeroSession = makeSession("uncfg_zero", 103L);
    String clientEchoJson =
        "{\"Ver\":1,\"IC\":{\"Commands\":[]},"
            + "\"OP\":[{\"Name\":\"BgmVolume\",\"Value\":\"75\"},"
            + "{\"Name\":\"SecondPassword_NotUse\",\"Value\":\"true\"}]}";
    frames.updateAccountOption(zeroSession, buildUpdatePacket(103L, clientEchoJson));
    String zeroDownlink = decodeDownlinkJson(frames.byOpcode(zeroSession, 2151));
    check(
        zeroDownlink.contains("\"SecondPassword_NotUse\"") && zeroDownlink.contains("\"true\""),
        "Scenario C is_configured=0 keeps SecondPassword_NotUse=true on downlink: " + zeroDownlink);
    check(
        zeroDownlink.contains("\"BgmVolume\""),
        "Scenario C preserves normal client preference across save+downlink");

    Session noneSession = makeSession("uncfg_none", 104L);
    Packet queryPacket = signNativePacket(0x80ea, new byte[0]);
    String noneDownlink = decodeDownlinkJson(frames.requestedAccountOption(noneSession, queryPacket));
    check(
        noneDownlink.contains("\"SecondPassword_NotUse\"") && noneDownlink.contains("\"true\""),
        "Scenario C missing state row keeps SecondPassword_NotUse=true on downlink: " + noneDownlink);
  }

  private static void verifyBoundaryAndAuthRejections(
      Database db, LoginBusinessFrames frames) throws Exception {
    Session session = makeSession("cfg_user", 101L);
    expectIllegalArg(
        () -> frames.updateAccountOption(session, buildUpdatePacket(101L, "{not-valid-json")),
        "malformed JSON rejected with IllegalArgumentException");
    expectIllegalArg(
        () ->
            frames.updateAccountOption(
                session,
                buildUpdatePacket(
                    101L,
                    "{\"Ver\":1,\"IC\":{\"Commands\":[]},"
                        + "\"OP\":[{\"Name\":\"safe\",\"Name\":\"SecondPassword_NotUse\",\"Value\":\"true\"}]}")),
        "duplicate Name key rejected with IllegalArgumentException");
    expectIllegalArg(
        () ->
            frames.updateAccountOption(
                session,
                buildUpdatePacket(
                    101L,
                    "{\"Ver\":1,\"IC\":{\"Commands\":[]},"
                        + "\"OP\":[{\"\\u004eame\":\"safe\",\"Name\":\"\\u0009SecondPassword_NotUse\",\"Value\":\"true\"}]}")),
        "unicode-escaped duplicate Name key rejected with IllegalArgumentException");
    expectIllegalArg(
        () ->
            frames.updateAccountOption(
                session,
                buildUpdatePacket(
                    101L,
                    "{\"Ver\":1,\"IC\":{\"Commands\":[]},\"OP\":[],\"OP\":[{\"Name\":\"BgmVolume\",\"Value\":\"50\"}]}")),
        "duplicate root OP key rejected with IllegalArgumentException");
    expectIllegalArg(
        () ->
            frames.updateAccountOption(
                session, buildUpdatePacket(101L, "{\"Ver\":1,\"IC\":{\"Commands\":[]},\"OP\":[123]}")),
        "non-object $.OP entry rejected with IllegalArgumentException");
    expectIllegalArg(
        () ->
            frames.updateAccountOption(
                session, buildUpdatePacket(102L, "{\"Ver\":1,\"IC\":{\"Commands\":[]},\"OP\":[]}")),
        "mismatched accountId rejected with IllegalArgumentException");

    byte[] bombRaw = new byte[65_536];
    Arrays.fill(bombRaw, (byte) 'A');
    var bombCompressed = RawLzmaCodec.compress(bombRaw, OPTION_LZMA);
    expectIllegalArg(
        () ->
            frames.updateAccountOption(
                session, buildRawEnvelopePacket(101L, bombCompressed.bytes(), bombRaw.length)),
        "high-ratio LZMA bomb rejected with IllegalArgumentException");

    Session revoked = makeSession("cfg_user", 101L);
    revoked.revoke();
    expectIllegalArg(
        () ->
            frames.updateAccountOption(
                revoked, buildUpdatePacket(101L, "{\"Ver\":1,\"IC\":{\"Commands\":[]},\"OP\":[]}")),
        "revoked session rejected with IllegalArgumentException");

    Session banned = makeSession("banned_user", 105L);
    expectIllegalArg(
        () ->
            frames.updateAccountOption(
                banned, buildUpdatePacket(105L, "{\"Ver\":1,\"IC\":{\"Commands\":[]},\"OP\":[]}")),
        "account.banned=1 rejected with IllegalArgumentException");

    try (Connection conn = db.open()) {
      FairPlayBanStore.ban(conn, "account", "fp_banned", 3600L, "test", "unit");
    }
    Session fpBanned = makeSession("fp_banned", 106L);
    expectIllegalArg(
        () ->
            frames.updateAccountOption(
                fpBanned, buildUpdatePacket(106L, "{\"Ver\":1,\"IC\":{\"Commands\":[]},\"OP\":[]}")),
        "FairPlay active ban rejected with IllegalArgumentException");
  }

  private static Session makeSession(String login, long accountId) {
    Session session = new Session("sec-opt-" + login, null, null);
    session.account(login);
    session.accountId(accountId);
    return session;
  }

  private static Packet buildUpdatePacket(long accountId, String json) {
    byte[] downlink =
        LoginProtocolCodec.accountOption(
            accountId, json, false, 0, RawLzmaCodec.compressor(OPTION_LZMA));
    byte[] payload = Arrays.copyOfRange(downlink, 0, downlink.length - 5);
    return signNativePacket(0xf969, payload);
  }

  private static Packet buildRawEnvelopePacket(
      long accountId, byte[] compressed, int declaredOutputBytes) {
    String envelope =
        Base64.getEncoder().encodeToString(compressed)
            + "|"
            + compressed.length
            + "|"
            + declaredOutputBytes;
    byte[] ascii = envelope.getBytes(StandardCharsets.US_ASCII);
    byte[] payload =
        new PacketWriter().u64(accountId).u16(ascii.length + 1).bytes(ascii).u8(0).toByteArray();
    return signNativePacket(0xf969, payload);
  }

  private static Packet signNativePacket(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    for (int b : new int[] {
        total & 0xFF, (total >>> 8) & 0xFF, stream & 0xFF, (stream >>> 8) & 0xFF,
        opcode & 0xFF, (opcode >>> 8) & 0xFF}) {
      crc = crcStep(crc, b);
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i] & 0xFF);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int crcStep(int crc, int b) {
    int value = ((crc >>> 8) ^ (b & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((crc << 8) & 0xFFFF) ^ value;
  }

  private static String decodeDownlinkJson(Packet packet) throws Exception {
    PacketReader reader = new PacketReader(packet.body());
    reader.u64();
    int len = reader.u16();
    byte[] encoded = reader.bytes(len);
    String[] parts = new String(encoded, 0, len - 1, StandardCharsets.US_ASCII).split("\\|", -1);
    byte[] compressed = Base64.getDecoder().decode(parts[0]);
    int outputBytes = Integer.parseInt(parts[2]);
    byte[] raw = RawLzmaCodec.decompressSized(compressed, OPTION_LZMA, outputBytes);
    return StandardCharsets.UTF_16LE.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
  }

  private static String readStoredJson(Database db, long accountId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT json_value FROM account_protocol_option WHERE account_id=?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "account_protocol_option row exists for " + accountId);
        return rs.getString(1);
      }
    }
  }

  private static boolean isOpJsonArray(Database db, long accountId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT json_type(json_value, '$.OP')='array' FROM account_protocol_option WHERE account_id=?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == 1;
      }
    }
  }

  private static void writeRawStoredJson(Database db, long accountId, String json) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO account_protocol_option(account_id,json_value,input_command_reset,source)"
                    + " VALUES(?,?,0,'dirty_fixture')"
                    + " ON CONFLICT(account_id) DO UPDATE SET json_value=excluded.json_value")) {
      ps.setLong(1, accountId);
      ps.setString(2, json);
      ps.executeUpdate();
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
  }

  private static void expectIllegalArg(Runnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }
}
