/* 【模块职责】全链路回归验证账号级二级密码 PBKDF2 加盐存储、6 条协议状态机、选角前路由与会话认证态清理。
 * 【上游入口与下游输出】经真实 GameHandler.onPacket、FeatureCommandRouter 与 SessionValuesDao 在隔离临时 SQLite 上核验。
 * 【线程模型与不变量】单 JVM 嵌入式通道顺序执行；选角前仅放行 6 条二级密码协议，且 p12_player_preferences 不得写入 character_id<=0 记录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时隔离数据库，不触碰正式存档或网络端口。
 */

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class P12SecondPasswordRegression {
  private static final int OP_P12_NON_SECOND_PWD = 0xA177;
  private static final int OP_REQUEST_SERVER_TIME = 43611;
  private static final int OP_SECOND_PASSWORD = 48859;
  private static final int OP_LIST_PLAYERS = 58300;
  private static final int OP_SELECT_PLAYER = 0x8CAF;
  private static final int OP_CREATE_PLAYER = 0xCC17;
  private static final int OP_DELETE_PLAYER = 0x395E;
  private static final int OP_RESTORE_PLAYER = 0x6A7E;
  private static final int OP_SWAP_SELECT_SLOT = 0x3E07;
  private static final int OP_SORT_SELECT_SLOT = 0xE411;
  private static final int OP_STAGE_ENTER = 26606;
  private static final int OP_SYNC_PROGRESS = 2828;
  private static final int F_SELECT_PLAYER = 5564;
  private static final int F_CREATE_PLAYER = 1230;
  private static final int F_DELETE_PLAYER = 43570;
  private static final int F_RESTORE_PLAYER = 11629;
  private static final int F_SECOND_PASSWORD_STATE = 61336;
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private P12SecondPasswordRegression() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static GameContext openTestContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void bootstrapTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_secondary_password_state("
              + "account_id INTEGER PRIMARY KEY,"
              + "is_configured INTEGER NOT NULL DEFAULT 0 CHECK(is_configured IN(0,1)))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_protocol_option("
              + "account_id INTEGER PRIMARY KEY,"
              + "json_value TEXT NOT NULL,"
              + "input_command_reset INTEGER NOT NULL DEFAULT 0,"
              + "source TEXT NOT NULL DEFAULT 'test',"
              + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_login_profile("
              + "account_id INTEGER PRIMARY KEY,"
              + "second_password_reset TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo("
              + "row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT, DefaultStage TEXT,"
              + " IsCreateableClass TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO ClassInfo(ClassType, Id, DefaultStage, IsCreateableClass)"
              + " VALUES ('11', 'WARRIOR', 'FixtureStage', 'true')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Skill("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassId TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, StageType TEXT,"
              + " DefaultSector TEXT, ClearExp INTEGER, ClearGold INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Quest("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO gameplay_setting(key, value) VALUES ('default_village', 'FixtureVillage')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS class_skill("
              + "class_code TEXT, skill_id TEXT, source TEXT, sort_idx INTEGER)");
    }
  }

  private static void seedAccountRows(Database db, long accountId) throws Exception {
    try (Connection conn = db.open()) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT OR IGNORE INTO account_protocol_option(account_id,json_value,input_command_reset,source)"
                  + " VALUES(?, '{\"OP\":[{\"Name\":\"SecondPassword_NotUse\",\"Value\":\"true\"}]}', 0, 'test')")) {
        ps.setLong(1, accountId);
        ps.executeUpdate();
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT OR IGNORE INTO account_login_profile(account_id, second_password_reset) VALUES(?, NULL)")) {
        ps.setLong(1, accountId);
        ps.executeUpdate();
      }
    }
  }

  private static String queryString(Database db, String sql, long accountId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static long countInvalidPreferenceRows(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      try (ResultSet rs =
          st.executeQuery(
              "SELECT name FROM sqlite_master WHERE type='table' AND name='p12_player_preferences'")) {
        if (!rs.next()) {
          return 0L;
        }
      }
      try (ResultSet rs =
          st.executeQuery(
              "SELECT count(*) FROM p12_player_preferences WHERE character_id <= 0")) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int offset = 0;
          while (offset < raw.length) {
            var verdict = FrameCodec.validate(raw, offset, raw.length - offset);
            check(verdict.ok(), "valid outbound frame");
            int end = offset + verdict.header().totalLength();
            byte[] body = Arrays.copyOfRange(raw, offset + FrameCodec.HEADER_LEN, end);
            packets.add(new Packet(verdict.header().opcode(), body));
            offset = end;
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = 0;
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

  private static Map<String, Object> sendAndDecode(
      GameHandler handler, EmbeddedChannel channel, Session session, int c2sOpcode, byte[] body) {
    drainPackets(channel);
    handler.onPacket(session, new Packet(c2sOpcode, wrapNativeEnvelope(c2sOpcode, body)));
    List<Packet> replies = drainPackets(channel);
    var route = P12BinaryWireCodec.route(c2sOpcode);
    Packet matched = null;
    for (Packet reply : replies) {
      if (reply.opcode() == route.s2cOpcode()) {
        matched = reply;
        break;
      }
    }
    check(
        matched != null,
        "expected S2C 0x"
            + Integer.toHexString(route.s2cOpcode())
            + " for C2S 0x"
            + Integer.toHexString(c2sOpcode));
    return P12BinaryWireCodec.decodeReply(route, matched.body());
  }

  private static void verifySaltedPbkdf2AndNoEmptyBypass(Database db, long acc1, long acc2)
      throws Exception {
    SessionValuesDao dao = new SessionValuesDao(db);
    check(
        dao.secondPasswordState(acc1) == SessionValuesDao.SECOND_PASSWORD_STATE_NOT_CONFIGURED,
        "unconfigured account reports state=3");
    check(
        !dao.authenticateSecondPassword(acc1, "", System.currentTimeMillis()).success(),
        "empty store must never bypass auth with empty input");
    check(
        !dao.authenticateSecondPassword(acc1, "123456", System.currentTimeMillis()).success(),
        "empty store must never bypass auth with non-empty input");
    check(
        !SessionValuesDao.verifySecondPasswordHash("123456", ""),
        "verifySecondPasswordHash rejects empty stored hash");

    check(dao.createSecondPassword(acc1, "246810").success(), "acc1 create succeeds");
    check(dao.createSecondPassword(acc2, "246810").success(), "acc2 create succeeds");

    String hash1 =
        queryString(
            db, "SELECT password_hash FROM account_secondary_password_state WHERE account_id=?", acc1);
    String hash2 =
        queryString(
            db, "SELECT password_hash FROM account_secondary_password_state WHERE account_id=?", acc2);
    check(hash1 != null && hash1.startsWith("pbkdf2_sha256$"), "acc1 uses PBKDF2WithHmacSHA256");
    check(hash2 != null && hash2.startsWith("pbkdf2_sha256$"), "acc2 uses PBKDF2WithHmacSHA256");
    check(!hash1.equals(hash2), "identical passwords on different accounts use distinct random salts");
    check(
        dao.secondPasswordState(acc1) == SessionValuesDao.SECOND_PASSWORD_STATE_CONFIGURED,
        "configured account reports state=0");

    // Clean up acc1/acc2 so downstream pre-character tests start cleanly.
    check(dao.deleteSecondPassword(acc1, "246810", System.currentTimeMillis()).success(), "cleanup acc1");
    check(dao.deleteSecondPassword(acc2, "246810", System.currentTimeMillis()).success(), "cleanup acc2");
  }

  private static void verifySyncOptionMissingEntryAndHotPathDdl(
      Database db, long acc2, Path tempDir) throws Exception {
    SessionValuesDao dao = new SessionValuesDao(db);

    // 1. syncSecurityOption must insert SecondPassword_NotUse="false" when missing on create.
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "UPDATE account_protocol_option SET json_value=? WHERE account_id=?")) {
      ps.setString(1, "{\"OP\":[{\"Name\":\"OtherOption\",\"Value\":\"1\"}]}");
      ps.setLong(2, acc2);
      ps.executeUpdate();
    }
    long ensureCountBefore = SessionValuesDao.secondPasswordSchemaEnsureCount();
    long nowMs = System.currentTimeMillis();
    check(dao.createSecondPassword(acc2, "987654").success(), "acc2 create with missing option succeeds");
    String optionAfterCreate =
        queryString(db, "SELECT json_value FROM account_protocol_option WHERE account_id=?", acc2);
    check(
        optionAfterCreate != null
            && optionAfterCreate.contains("\"Name\":\"SecondPassword_NotUse\"")
            && optionAfterCreate.contains("\"Value\":\"false\"")
            && optionAfterCreate.contains("\"Name\":\"OtherOption\""),
        "syncSecurityOption inserts SecondPassword_NotUse=false when missing on configured=true");

    // 2. Consecutive second-password writes on the same DB must not re-run DDL in the hot path.
    check(
        dao.authenticateSecondPassword(acc2, "987654", nowMs).success(),
        "consecutive auth succeeds without hot-path DDL");
    check(
        dao.changeSecondPassword(acc2, "987654", "556677", nowMs).success(),
        "consecutive change succeeds without hot-path DDL");
    check(
        dao.requestResetSecondPassword(acc2, nowMs).success(),
        "consecutive reset request succeeds without hot-path DDL");
    check(
        dao.deleteSecondPassword(acc2, "556677", nowMs).success(),
        "consecutive delete succeeds without hot-path DDL");
    String optionAfterDelete =
        queryString(db, "SELECT json_value FROM account_protocol_option WHERE account_id=?", acc2);
    check(
        optionAfterDelete != null && optionAfterDelete.contains("\"Value\":\"true\""),
        "delete updates inserted SecondPassword_NotUse back to true");
    check(
        SessionValuesDao.secondPasswordSchemaEnsureCount() == ensureCountBefore,
        "consecutive second-password writes do not re-execute schema DDL");

    // 3. Separate DB path initializes independently, and dropped table triggers auto-rebuild once.
    Path isolatedPath = tempDir.resolve("second-pwd-isolated.db");
    try (Database isolatedDb = new Database(isolatedPath.toString())) {
      SessionValuesDao isolatedDao = new SessionValuesDao(isolatedDb);
      check(
          isolatedDao.createSecondPassword(9001L, "112233").success(),
          "isolated DB initializes schema independently");
      check(
          SessionValuesDao.secondPasswordSchemaEnsureCount() == ensureCountBefore + 1,
          "new DB path executes schema ensure once");
      try (Connection conn = isolatedDb.open();
          Statement st = conn.createStatement();
          ResultSet rs = st.executeQuery("PRAGMA table_info(account_secondary_password_state)")) {
        String updatedAtDefault = null;
        while (rs.next()) {
          if ("updated_at".equals(rs.getString("name"))) {
            updatedAtDefault = rs.getString("dflt_value");
          }
        }
        check(
            "''".equals(updatedAtDefault),
            "account_secondary_password_state.updated_at uses unified constant default ''");
      }
      try (Connection conn = isolatedDb.open(); Statement st = conn.createStatement()) {
        st.execute("DROP TABLE account_secondary_password_state");
      }
      check(
          isolatedDao.createSecondPassword(9002L, "445566").success(),
          "dropped table invalidates cache and rebuilds schema automatically");
      check(
          SessionValuesDao.secondPasswordSchemaEnsureCount() == ensureCountBefore + 2,
          "auto-rebuild increments schema ensure count once");
    } finally {
      Files.deleteIfExists(isolatedPath);
      Files.deleteIfExists(Path.of(isolatedPath + "-wal"));
      Files.deleteIfExists(Path.of(isolatedPath + "-shm"));
    }
  }

  private static void verifyPreCharacterFullLifecycleAndGuards(
      GameContext ctx,
      GameHandler handler,
      Database db,
      long accountId,
      String login,
      CharacterDao.Character char1,
      CharacterDao.Character char2)
      throws Exception {
    SessionValuesDao dao = new SessionValuesDao(db);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("pre-char-sp", channel, Stage.GAME);
      session.account(login);
      session.accountId(accountId);
      check(session.characterId() == -1, "pre-character session starts with characterId == -1");
      check(!session.secondPasswordAuthenticated(), "new session starts unauthenticated");
      ctx.sessions().add(session);
      ctx.sessions().claimAccountOwnership(session);

      // 1. Non-second-password P12 opcodes MUST stay blocked pre-character.
      handler.onPacket(session, new Packet(OP_P12_NON_SECOND_PWD, new byte[0]));
      handler.onPacket(
          session,
          new Packet(P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET, new byte[] {1, 2, 3, 4}));
      check(
          drainPackets(channel).isEmpty(),
          "non-second-password P12 opcodes must remain blocked pre-character");

      // 2. Empty password creation is rejected; auth on unconfigured account is rejected.
      Map<String, Object> emptyCreate =
          sendAndDecode(
              handler,
              channel,
              session,
              P12EventSessionService.OP_CREATE_SECOND_PWD,
              RoleListBuilder.wstr(""));
      check(((Number) emptyCreate.get("Result")).intValue() != 0, "0x22E7 rejects empty password");
      Map<String, Object> unconfAuth =
          sendAndDecode(
              handler,
              channel,
              session,
              P12EventSessionService.OP_AUTH_SECOND_PWD,
              RoleListBuilder.wstr("135790"));
      check(((Number) unconfAuth.get("Result")).intValue() != 0, "0x9E2C rejects unconfigured account");
      check(!session.secondPasswordAuthenticated(), "failed 0x9E2C keeps session unauthenticated");

      // 3. Pre-character 0x22E7 Create succeeds, syncs account_secondary_password_state & option.
      Map<String, Object> createOk =
          sendAndDecode(
              handler,
              channel,
              session,
              P12EventSessionService.OP_CREATE_SECOND_PWD,
              RoleListBuilder.wstr("135790"));
      check(((Number) createOk.get("Result")).intValue() == 0, "pre-char 0x22E7 create succeeds");
      check(
          dao.secondPasswordState(accountId) == SessionValuesDao.SECOND_PASSWORD_STATE_CONFIGURED,
          "0x22E7 syncs account_secondary_password_state.is_configured=1");
      String optionJsonAfterCreate =
          queryString(
              db, "SELECT json_value FROM account_protocol_option WHERE account_id=?", accountId);
      check(
          optionJsonAfterCreate != null && optionJsonAfterCreate.contains("\"Value\":\"false\""),
          "0x22E7 syncs SecondPassword_NotUse=false");

      // Duplicate create rejected.
      Map<String, Object> dupCreate =
          sendAndDecode(
              handler,
              channel,
              session,
              P12EventSessionService.OP_CREATE_SECOND_PWD,
              RoleListBuilder.wstr("999999"));
      check(((Number) dupCreate.get("Result")).intValue() != 0, "0x22E7 rejects duplicate create");

      // 4. Pre-character 0x9E2C Auth: wrong password increments RetryCount; valid password authenticates.
      Map<String, Object> badAuth1 =
          sendAndDecode(
              handler,
              channel,
              session,
              P12EventSessionService.OP_AUTH_SECOND_PWD,
              RoleListBuilder.wstr("000000"));
      check(((Number) badAuth1.get("Result")).intValue() != 0, "0x9E2C wrong password fails");
      check(((Number) badAuth1.get("RetryCount")).intValue() == 1, "0x9E2C RetryCount increments to 1");
      check(((Number) badAuth1.get("AuthState")).intValue() == 0, "0x9E2C AuthState=0 on failure");
      check(!session.secondPasswordAuthenticated(), "wrong password leaves session unauthenticated");

      Map<String, Object> okAuth =
          sendAndDecode(
              handler,
              channel,
              session,
              P12EventSessionService.OP_AUTH_SECOND_PWD,
              RoleListBuilder.wstr("135790"));
      check(((Number) okAuth.get("Result")).intValue() == 0, "pre-char 0x9E2C valid password succeeds");
      check(((Number) okAuth.get("RetryCount")).intValue() == 0, "0x9E2C resets RetryCount to 0");
      check(((Number) okAuth.get("AuthState")).intValue() == 1, "0x9E2C AuthState=1 on success");
      check(session.secondPasswordAuthenticated(), "0x9E2C sets session.secondPasswordAuthenticated=true");

      // 5. Pre-character 0x85BE Change: empty new password rejected; valid change updates hash.
      byte[] emptyNewChange =
          new PacketWriter()
              .bytes(RoleListBuilder.wstr("135790"))
              .bytes(RoleListBuilder.wstr(""))
              .toByteArray();
      Map<String, Object> badChangeEmpty =
          sendAndDecode(
              handler, channel, session, P12EventSessionService.OP_CHANGE_SECOND_PWD, emptyNewChange);
      check(
          ((Number) badChangeEmpty.get("Result")).intValue() != 0,
          "0x85BE rejects empty new password");

      byte[] validChange =
          new PacketWriter()
              .bytes(RoleListBuilder.wstr("135790"))
              .bytes(RoleListBuilder.wstr("654321"))
              .toByteArray();
      Map<String, Object> okChange =
          sendAndDecode(
              handler, channel, session, P12EventSessionService.OP_CHANGE_SECOND_PWD, validChange);
      check(((Number) okChange.get("Result")).intValue() == 0, "pre-char 0x85BE change succeeds");
      check(((Number) okChange.get("RetryCount")).intValue() == 0, "0x85BE RetryCount=0 on success");

      // Old password no longer works; new password works.
      Map<String, Object> oldPwdFail =
          sendAndDecode(
              handler,
              channel,
              session,
              P12EventSessionService.OP_AUTH_SECOND_PWD,
              RoleListBuilder.wstr("135790"));
      check(((Number) oldPwdFail.get("Result")).intValue() != 0, "old password rejected after 0x85BE");
      Map<String, Object> newPwdOk =
          sendAndDecode(
              handler,
              channel,
              session,
              P12EventSessionService.OP_AUTH_SECOND_PWD,
              RoleListBuilder.wstr("654321"));
      check(((Number) newPwdOk.get("Result")).intValue() == 0, "new password accepted after 0x85BE");

      // 6. Reset cooldown flow (0x6995 + 0x3B22) pre-character.
      // 0x3B22 without prior 0x6995 MUST fail and preserve password.
      Map<String, Object> earlyDeleteNoReset =
          sendAndDecode(
              handler,
              channel,
              session,
              P12EventSessionService.OP_DELETE_SECOND_PWD_RESET,
              new byte[0]);
      check(
          Boolean.FALSE.equals(earlyDeleteNoReset.get("IsSuccess")),
          "0x3B22 without 0x6995 reset request fails");
      check(
          ((Number) earlyDeleteNoReset.get("OldSecondPasswordState")).intValue() == 0,
          "0x3B22 reports OldSecondPasswordState=0 while configured");
      check(
          ((Number) earlyDeleteNoReset.get("OldSecondPasswordResetDateTime")).longValue() == 0L,
          "0x3B22 reports OldSecondPasswordResetDateTime=0 when no reset pending");

      // Initiate reset with a 1-second cooldown (ceiling-to-second => <= 2.0s) for deterministic verification.
      System.setProperty(SessionValuesDao.PROP_SECOND_PASSWORD_RESET_COOLDOWN_MS, "1000");
      long resetDateTimeMicros;
      try {
        Map<String, Object> resetReq =
            sendAndDecode(
                handler, channel, session, P12EventSessionService.OP_RESET_SECOND_PWD, new byte[0]);
        check(Boolean.TRUE.equals(resetReq.get("IsSuccess")), "pre-char 0x6995 reset request succeeds");
        resetDateTimeMicros = ((Number) resetReq.get("ResetDateTime")).longValue();
        check(resetDateTimeMicros > 0L, "0x6995 returns positive ResetDateTime");

        // Verify account_login_profile.second_password_reset matches ResetDateTime identically.
        String profileResetIso =
            queryString(
                db, "SELECT second_password_reset FROM account_login_profile WHERE account_id=?", accountId);
        check(profileResetIso != null && !profileResetIso.isBlank(), "0x6995 syncs second_password_reset");
        LocalDateTime parsedProfileTime = FeaturePackets.parseExpire(profileResetIso);
        check(parsedProfileTime != null, "second_password_reset parses cleanly via FeaturePackets.parseExpire");
        long logOnMicros = LoginProtocolCodec.appleMicroseconds(parsedProfileTime);
        check(
            logOnMicros == resetDateTimeMicros,
            "LogOn second_password_reset matches 0x6995 ResetDateTime identically");

        // Password is STILL intact during cooldown; premature 0x3B22 MUST fail!
        Map<String, Object> prematureResetDel =
            sendAndDecode(
                handler,
                channel,
                session,
                P12EventSessionService.OP_DELETE_SECOND_PWD_RESET,
                new byte[0]);
        check(
            Boolean.FALSE.equals(prematureResetDel.get("IsSuccess")),
            "0x3B22 before cooldown expiry is rejected");
        check(
            ((Number) prematureResetDel.get("OldSecondPasswordResetDateTime")).longValue()
                == resetDateTimeMicros,
            "premature 0x3B22 reports consistent OldSecondPasswordResetDateTime");
        check(
            dao.secondPasswordState(accountId) == SessionValuesDao.SECOND_PASSWORD_STATE_CONFIGURED,
            "premature 0x3B22 preserves configured state");

        // Wait for cooldown to expire (ceiling-to-second is at most +1999ms), then 0x3B22 succeeds.
        Thread.sleep(2100L);
        Map<String, Object> completedResetDel =
            sendAndDecode(
                handler,
                channel,
                session,
                P12EventSessionService.OP_DELETE_SECOND_PWD_RESET,
                new byte[0]);
        check(
            Boolean.TRUE.equals(completedResetDel.get("IsSuccess")),
            "pre-char 0x3B22 after cooldown expiry succeeds");
        check(
            ((Number) completedResetDel.get("OldSecondPasswordState")).intValue() == 0,
            "completed 0x3B22 reports OldSecondPasswordState=0");
        check(
            ((Number) completedResetDel.get("OldSecondPasswordResetDateTime")).longValue()
                == resetDateTimeMicros,
            "completed 0x3B22 reports matching OldSecondPasswordResetDateTime");
        check(
            dao.secondPasswordState(accountId) == SessionValuesDao.SECOND_PASSWORD_STATE_NOT_CONFIGURED,
            "completed 0x3B22 resets state to 3");
        check(
            queryString(
                    db,
                    "SELECT second_password_reset FROM account_login_profile WHERE account_id=?",
                    accountId)
                == null,
            "completed 0x3B22 clears account_login_profile.second_password_reset");
        check(!session.secondPasswordAuthenticated(), "completed 0x3B22 clears session auth flag");
      } finally {
        System.clearProperty(SessionValuesDao.PROP_SECOND_PASSWORD_RESET_COOLDOWN_MS);
      }

      // 7. Re-create, test 0xD30B Delete (wrong then valid) and lockout threshold.
      Map<String, Object> recreate =
          sendAndDecode(
              handler,
              channel,
              session,
              P12EventSessionService.OP_CREATE_SECOND_PWD,
              RoleListBuilder.wstr("778899"));
      check(((Number) recreate.get("Result")).intValue() == 0, "re-create after reset succeeds");

      // Trigger 5 consecutive failures -> lockout; 6th attempt with CORRECT password MUST fail.
      System.setProperty(SessionValuesDao.PROP_SECOND_PASSWORD_LOCKOUT_MS, "60000");
      try {
        for (int attempt = 1; attempt <= SessionValuesDao.SECOND_PASSWORD_MAX_FAILURES; attempt++) {
          Map<String, Object> fail =
              sendAndDecode(
                  handler,
                  channel,
                  session,
                  P12EventSessionService.OP_AUTH_SECOND_PWD,
                  RoleListBuilder.wstr("bad" + attempt));
          check(((Number) fail.get("Result")).intValue() != 0, "wrong attempt " + attempt + " fails");
          check(
              ((Number) fail.get("RetryCount")).intValue() == attempt,
              "RetryCount accumulates to " + attempt);
        }
        Map<String, Object> lockedValid =
            sendAndDecode(
                handler,
                channel,
                session,
                P12EventSessionService.OP_AUTH_SECOND_PWD,
                RoleListBuilder.wstr("778899"));
        check(
            ((Number) lockedValid.get("Result")).intValue() != 0,
            "correct password rejected while account is locked");
        check(
            ((Number) lockedValid.get("RetryCount")).intValue()
                == SessionValuesDao.SECOND_PASSWORD_MAX_FAILURES,
            "locked account reports max RetryCount");
      } finally {
        System.clearProperty(SessionValuesDao.PROP_SECOND_PASSWORD_LOCKOUT_MS);
      }

      // Clear lockout via future timestamp in DAO, then authenticate and test 0xD30B delete.
      long afterLockout = System.currentTimeMillis() + 120_000L;
      check(
          dao.authenticateSecondPassword(accountId, "778899", afterLockout).success(),
          "auth succeeds after lockout expiry and resets fail_count");

      Map<String, Object> authAfterUnlock =
          sendAndDecode(
              handler,
              channel,
              session,
              P12EventSessionService.OP_AUTH_SECOND_PWD,
              RoleListBuilder.wstr("778899"));
      check(((Number) authAfterUnlock.get("Result")).intValue() == 0, "0x9E2C succeeds after unlock");
      check(session.secondPasswordAuthenticated(), "session authenticated before character selection");

      // 8. Character switch preserves secondPasswordAuthenticated; account switch / revoke clears it.
      session.selectCharacter(char1);
      check(session.characterId() == char1.id(), "selected char1");
      check(
          session.secondPasswordAuthenticated(),
          "selecting char1 preserves secondPasswordAuthenticated");
      session.selectCharacter(char2);
      check(session.characterId() == char2.id(), "switched to char2");
      check(
          session.secondPasswordAuthenticated(),
          "switching to char2 on same account preserves secondPasswordAuthenticated");

      // 0xD30B delete with wrong password fails, with valid password succeeds.
      Map<String, Object> delWrong =
          sendAndDecode(
              handler,
              channel,
              session,
              P12EventSessionService.OP_DELETE_SECOND_PWD,
              RoleListBuilder.wstr("000000"));
      check(((Number) delWrong.get("Result")).intValue() != 0, "0xD30B wrong password fails");
      check(((Number) delWrong.get("RetryCount")).intValue() == 1, "0xD30B wrong password RetryCount=1");

      Map<String, Object> delValid =
          sendAndDecode(
              handler,
              channel,
              session,
              P12EventSessionService.OP_DELETE_SECOND_PWD,
              RoleListBuilder.wstr("778899"));
      check(((Number) delValid.get("Result")).intValue() == 0, "0xD30B valid password succeeds");
      check(
          dao.secondPasswordState(accountId) == SessionValuesDao.SECOND_PASSWORD_STATE_NOT_CONFIGURED,
          "0xD30B sets is_configured=0");
      check(!session.secondPasswordAuthenticated(), "0xD30B clears secondPasswordAuthenticated");
      String optionJsonAfterDelete =
          queryString(
              db, "SELECT json_value FROM account_protocol_option WHERE account_id=?", accountId);
      check(
          optionJsonAfterDelete != null && optionJsonAfterDelete.contains("\"Value\":\"true\""),
          "0xD30B syncs SecondPassword_NotUse=true");

      // Test account switch and revoke clearing secondPasswordAuthenticated.
      session.secondPasswordAuthenticated(true);
      session.account("other_account");
      check(
          !session.secondPasswordAuthenticated(),
          "Session.account(...) switch clears secondPasswordAuthenticated");

      session.account(login);
      session.accountId(accountId);
      session.secondPasswordAuthenticated(true);
      session.accountId(accountId + 1L);
      check(
          !session.secondPasswordAuthenticated(),
          "Session.accountId(...) switch clears secondPasswordAuthenticated");

      session.secondPasswordAuthenticated(true);
      session.revoke();
      check(
          !session.secondPasswordAuthenticated(),
          "Session.revoke() clears secondPasswordAuthenticated");

      // 9. Unauthenticated pre-character session (accountId <= 0) must be blocked.
      EmbeddedChannel unauthChannel = new EmbeddedChannel();
      try {
        Session unauth = new Session("pre-char-no-acc", unauthChannel, Stage.GAME);
        unauth.account(login);
        // accountId stays -1L
        ctx.sessions().add(unauth);
        ctx.sessions().claimAccountOwnership(unauth);
        handler.onPacket(
            unauth,
            new Packet(
                P12EventSessionService.OP_CREATE_SECOND_PWD,
                wrapNativeEnvelope(
                    P12EventSessionService.OP_CREATE_SECOND_PWD, RoleListBuilder.wstr("112233"))));
        check(
            drainPackets(unauthChannel).isEmpty(),
            "pre-character second password packet with accountId<=0 must be blocked");
      } finally {
        unauthChannel.finishAndReleaseAll();
      }

      // 10. Verify zero p12_player_preferences rows with character_id <= 0.
      P12WaveRouter.flushBatchEngine(db);
      check(
          countInvalidPreferenceRows(db) == 0L,
          "p12_player_preferences must have 0 rows with character_id <= 0");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyLiveChannelNativeEnvelopeEnforcement(
      GameContext ctx, GameHandler handler, Database db, long accountId, String login)
      throws Exception {
    SessionValuesDao dao = new SessionValuesDao(db);
    EmbeddedChannel channel = new EmbeddedChannel();
    P12EventSessionService.clearSecurityKeyboardStateForTest();
    try {
      Session session = new Session("pre-char-env", channel, Stage.GAME);
      session.account(login);
      session.accountId(accountId);
      ctx.sessions().add(session);
      ctx.sessions().claimAccountOwnership(session);

      // 1. 0x22E7 without envelope, truncated (<3B), tampered CRC-16, and valid envelope with trailing byte
      //    must be rejected without DB mutation.
      byte[] createPayload = RoleListBuilder.wstr("246810");
      byte[] createWithTrailing = Arrays.copyOf(createPayload, createPayload.length + 1);
      createWithTrailing[createPayload.length] = 0x42;
      byte[] tamperedCreate = wrapNativeEnvelope(P12EventSessionService.OP_CREATE_SECOND_PWD, createPayload);
      tamperedCreate[tamperedCreate.length - 1] ^= 0x01;
      for (byte[] badBody :
          new byte[][] {
            createPayload,
            new byte[] {0x01, 0x02},
            tamperedCreate,
            wrapNativeEnvelope(P12EventSessionService.OP_CREATE_SECOND_PWD, createWithTrailing)
          }) {
        drainPackets(channel);
        handler.onPacket(session, new Packet(P12EventSessionService.OP_CREATE_SECOND_PWD, badBody));
        List<Packet> replies = drainPackets(channel);
        check(replies.size() == 1, "bad envelope/trailing 0x22E7 emits rejection reply");
        Map<String, Object> decoded =
            P12BinaryWireCodec.decodeReply(
                P12BinaryWireCodec.route(P12EventSessionService.OP_CREATE_SECOND_PWD),
                replies.get(0).body());
        check(((Number) decoded.get("Result")).intValue() != 0, "bad envelope/trailing 0x22E7 Result!=0");
        check(
            dao.secondPasswordState(accountId) == SessionValuesDao.SECOND_PASSWORD_STATE_NOT_CONFIGURED,
            "bad envelope/trailing 0x22E7 must not configure password");
      }

      // Configure password with valid envelope, then test bad envelopes and trailing bytes on remaining 5 opcodes.
      Map<String, Object> createOk =
          sendAndDecode(
              handler, channel, session, P12EventSessionService.OP_CREATE_SECOND_PWD, createPayload);
      check(((Number) createOk.get("Result")).intValue() == 0, "valid envelope 0x22E7 succeeds");
      String hashBefore =
          queryString(
              db, "SELECT password_hash FROM account_secondary_password_state WHERE account_id=?", accountId);

      // 2. 0x9E2C, 0x85BE, 0xD30B bad envelopes and trailing bytes must return Result!=0 and keep auth/hash untouched.
      byte[] changePayload =
          new PacketWriter()
              .bytes(RoleListBuilder.wstr("246810"))
              .bytes(RoleListBuilder.wstr("112233"))
              .toByteArray();
      int[] resultOpcodes = {
        P12EventSessionService.OP_AUTH_SECOND_PWD,
        P12EventSessionService.OP_CHANGE_SECOND_PWD,
        P12EventSessionService.OP_DELETE_SECOND_PWD
      };
      byte[][] resultPayloads = {createPayload, changePayload, createPayload};
      for (int i = 0; i < resultOpcodes.length; i++) {
        int op = resultOpcodes[i];
        byte[] raw = resultPayloads[i];
        byte[] withTrailing = Arrays.copyOf(raw, raw.length + 1);
        withTrailing[raw.length] = 0x7F;
        byte[] tampered = wrapNativeEnvelope(op, raw);
        tampered[tampered.length - 1] ^= 0x01;
        for (byte[] badBody :
            new byte[][] {raw, new byte[] {0x05}, tampered, wrapNativeEnvelope(op, withTrailing)}) {
          drainPackets(channel);
          handler.onPacket(session, new Packet(op, badBody));
          List<Packet> replies = drainPackets(channel);
          check(replies.size() == 1, "bad envelope/trailing 0x" + Integer.toHexString(op) + " emits reply");
          Map<String, Object> decoded =
              P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(op), replies.get(0).body());
          check(
              ((Number) decoded.get("Result")).intValue() != 0,
              "bad envelope/trailing 0x" + Integer.toHexString(op) + " rejected");
          check(!session.secondPasswordAuthenticated(), "bad envelope/trailing keeps session unauthenticated");
          check(
              hashBefore.equals(
                  queryString(
                      db,
                      "SELECT password_hash FROM account_secondary_password_state WHERE account_id=?",
                      accountId)),
              "bad envelope/trailing preserves password_hash");
        }
      }

      // 3. 0x6995 and 0x3B22 bad envelopes and non-empty trailing payloads must be rejected (suppressed) without DB mutation.
      for (int op :
          new int[] {
            P12EventSessionService.OP_RESET_SECOND_PWD,
            P12EventSessionService.OP_DELETE_SECOND_PWD_RESET
          }) {
        byte[] tampered = wrapNativeEnvelope(op, new byte[0]);
        tampered[tampered.length - 1] ^= 0x01;
        byte[] validEnvelopeTrailing = wrapNativeEnvelope(op, new byte[] {0x42});
        for (byte[] badBody :
            new byte[][] {new byte[0], new byte[] {0x01, 0x02}, tampered, validEnvelopeTrailing}) {
          drainPackets(channel);
          handler.onPacket(session, new Packet(op, badBody));
          check(
              drainPackets(channel).isEmpty(),
              "bad envelope/trailing 0x" + Integer.toHexString(op) + " suppresses unresolved live reply");
          check(
              queryString(
                      db,
                      "SELECT second_password_reset FROM account_login_profile WHERE account_id=?",
                      accountId)
                  == null,
              "bad envelope/trailing 0x" + Integer.toHexString(op) + " must not schedule reset");
          check(
              hashBefore.equals(
                  queryString(
                      db,
                      "SELECT password_hash FROM account_secondary_password_state WHERE account_id=?",
                      accountId)),
              "bad envelope/trailing 0x" + Integer.toHexString(op) + " preserves password_hash");
        }
      }

      // 4. 0x841D over live channel (via P12WaveRouter.dispatch): rejects bad envelopes, accepts valid envelope.
      byte[] validKb = wrapNativeEnvelope(P12EventSessionService.OP_CREATE_SECURITY_KB, new byte[0]);
      byte[] tamperedKb = Arrays.copyOf(validKb, validKb.length);
      tamperedKb[tamperedKb.length - 1] ^= 0x01;
      for (byte[] badKb : new byte[][] {new byte[0], new byte[] {0x01, 0x02}, tamperedKb}) {
        List<Packet> kbSink = new ArrayList<>();
        P12WaveRouter.dispatch(
            db, session, new Packet(P12EventSessionService.OP_CREATE_SECURITY_KB, badKb), kbSink::add);
        check(kbSink.size() == 1, "bad envelope 0x841D emits rejection reply");
        Map<String, Object> kbReply =
            P12BinaryWireCodec.decodeReply(
                P12BinaryWireCodec.route(P12EventSessionService.OP_CREATE_SECURITY_KB),
                kbSink.get(0).body());
        check(((Number) kbReply.get("Result")).intValue() != 0, "bad envelope 0x841D Result!=0");
        check(
            P12EventSessionService.activeSecurityKeyboardSeed(session) == 0,
            "bad envelope 0x841D must not store active seed");
      }

      List<Packet> okKbSink = new ArrayList<>();
      P12WaveRouter.dispatch(
          db, session, new Packet(P12EventSessionService.OP_CREATE_SECURITY_KB, validKb), okKbSink::add);
      check(okKbSink.size() == 1, "valid envelope 0x841D emits reply");
      Map<String, Object> okKbReply =
          P12BinaryWireCodec.decodeReply(
              P12BinaryWireCodec.route(P12EventSessionService.OP_CREATE_SECURITY_KB),
              okKbSink.get(0).body());
      check(((Number) okKbReply.get("Result")).intValue() == 0, "valid envelope 0x841D Result=0");
      int kbSeed = ((Number) okKbReply.get("Seed")).intValue();
      check(kbSeed >= 1 && kbSeed <= 0x00FFFFFF, "valid envelope 0x841D seed in 24-bit range");
      check(
          P12EventSessionService.activeSecurityKeyboardSeed(session) == kbSeed,
          "valid envelope 0x841D stores active seed for session");

      // Clean up password with valid envelope.
      Map<String, Object> cleanDel =
          sendAndDecode(
              handler, channel, session, P12EventSessionService.OP_DELETE_SECOND_PWD, createPayload);
      check(((Number) cleanDel.get("Result")).intValue() == 0, "cleanup 0xD30B succeeds and consumes seed");
      check(
          P12EventSessionService.activeSecurityKeyboardSeed(session) == 0,
          "0xD30B consumes active security keyboard seed");
    } finally {
      P12EventSessionService.clearSecurityKeyboardStateForTest();
      channel.finishAndReleaseAll();
    }
  }

  private static byte[] buildCreatePacketBody(String name, int classType) {
    PacketWriter writer = new PacketWriter();
    writer.bytes(RoleListBuilder.wstr(name));
    writer.u32(0L);
    writer.u32(classType);
    writer.u16(OpcodeHash.hash16("CustomizingData"));
    writer.u16(OpcodeHash.hash16("Apple::CustomizingData"));
    writer.u16(OpcodeHash.hash16("CustomizingPartDatas"));
    writer.u16(14652);
    writer.u32(0L);
    writer.u32(0L);
    return writer.toByteArray();
  }

  private static int readU32LE(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }

  private static boolean hasReplyResult(List<Packet> packets, int opcode, boolean expectZero) {
    for (Packet packet : packets) {
      if (packet.opcode() == opcode && packet.body().length >= 4) {
        int result = readU32LE(packet.body(), 0);
        if (expectZero ? result == 0 : result != 0) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean hasOpcode(List<Packet> packets, int opcode) {
    for (Packet packet : packets) {
      if (packet.opcode() == opcode) {
        return true;
      }
    }
    return false;
  }

  private static void verifySecondPasswordGateEnforcement(
      GameContext ctx,
      GameHandler handler,
      Database db,
      long unconfAccountId,
      String unconfLogin,
      long confAccountId,
      String confLogin)
      throws Exception {
    SessionValuesDao spDao = new SessionValuesDao(db);
    CharacterDao charDao = ctx.characters();

    // 1. Unconfigured account can directly create, select, delete, and restore without 2nd pwd.
    check(
        spDao.secondPasswordState(unconfAccountId)
            == SessionValuesDao.SECOND_PASSWORD_STATE_NOT_CONFIGURED,
        "unconf account starts without second password");
    EmbeddedChannel unconfChannel = new EmbeddedChannel();
    try {
      Session unconfSession = new Session("gate-unconf", unconfChannel, Stage.GAME);
      unconfSession.account(unconfLogin);
      unconfSession.accountId(unconfAccountId);
      unconfSession.secondPasswordRequired(false);
      ctx.sessions().add(unconfSession);
      ctx.sessions().claimAccountOwnership(unconfSession);

      drainPackets(unconfChannel);
      handler.onPacket(
          unconfSession, new Packet(OP_CREATE_PLAYER, buildCreatePacketBody("UnconfHero", 11)));
      check(
          charDao.findByName(unconfLogin, "UnconfHero") != null,
          "unconfigured account can directly create character");

      drainPackets(unconfChannel);
      handler.onPacket(
          unconfSession, new Packet(OP_SELECT_PLAYER, RoleListBuilder.wstr("UnconfHero")));
      check(
          unconfSession.characterId() > 0,
          "unconfigured account can directly select character");

      drainPackets(unconfChannel);
      handler.onPacket(
          unconfSession, new Packet(OP_DELETE_PLAYER, RoleListBuilder.wstr("UnconfHero")));
      check(
          charDao.isDeletePending(unconfLogin, "UnconfHero"),
          "unconfigured account can directly delete character");

      drainPackets(unconfChannel);
      handler.onPacket(
          unconfSession, new Packet(OP_RESTORE_PLAYER, RoleListBuilder.wstr("UnconfHero")));
      check(
          !charDao.isDeletePending(unconfLogin, "UnconfHero"),
          "unconfigured account can directly restore character");

      // In-session 0x22E7 create immediately enables secondPasswordRequired without reconnecting.
      Map<String, Object> inSessionCreate =
          sendAndDecode(
              handler,
              unconfChannel,
              unconfSession,
              P12EventSessionService.OP_CREATE_SECOND_PWD,
              RoleListBuilder.wstr("314159"));
      check(
          ((Number) inSessionCreate.get("Result")).intValue() == 0,
          "in-session 0x22E7 create succeeds");
      check(
          unconfSession.secondPasswordRequired() && !unconfSession.secondPasswordAuthenticated(),
          "in-session 0x22E7 immediately sets secondPasswordRequired=true, authenticated=false");
      drainPackets(unconfChannel);
      handler.onPacket(
          unconfSession, new Packet(OP_DELETE_PLAYER, RoleListBuilder.wstr("UnconfHero")));
      check(
          !charDao.isDeletePending(unconfLogin, "UnconfHero"),
          "in-session 0x22E7 immediately blocks 0x395E without reconnecting");

      // In-session 0xD30B delete immediately clears secondPasswordRequired without reconnecting.
      Map<String, Object> inSessionDelete =
          sendAndDecode(
              handler,
              unconfChannel,
              unconfSession,
              P12EventSessionService.OP_DELETE_SECOND_PWD,
              RoleListBuilder.wstr("314159"));
      check(
          ((Number) inSessionDelete.get("Result")).intValue() == 0,
          "in-session 0xD30B delete succeeds");
      check(
          !unconfSession.secondPasswordRequired() && !unconfSession.secondPasswordAuthenticated(),
          "in-session 0xD30B immediately clears secondPasswordRequired");
      drainPackets(unconfChannel);
      handler.onPacket(
          unconfSession, new Packet(OP_DELETE_PLAYER, RoleListBuilder.wstr("UnconfHero")));
      check(
          charDao.isDeletePending(unconfLogin, "UnconfHero"),
          "in-session 0xD30B immediately unblocks 0x395E without reconnecting");
    } finally {
      unconfChannel.finishAndReleaseAll();
    }

    // 2. Configured account: configure second password, sync via OP_SECOND_PASSWORD / session state,
    // verify all lifecycle & gameplay packets are blocked before 0x9E2C auth.
    check(spDao.createSecondPassword(confAccountId, "246810").success(), "configure 2nd pwd for gate test");
    CharacterDao.Character activeChar = charDao.create(confAccountId, 0, "ConfActive", 11);
    CharacterDao.Character pendingChar = charDao.create(confAccountId, 1, "ConfPending", 11);
    check(activeChar != null && pendingChar != null, "seed characters for configured account");
    check(charDao.markDeleted(confLogin, "ConfPending"), "mark ConfPending delete-pending");

    EmbeddedChannel confChannel = new EmbeddedChannel();
    try {
      Session confSession = new Session("gate-conf", confChannel, Stage.GAME);
      confSession.account(confLogin);
      confSession.accountId(confAccountId);
      ctx.sessions().add(confSession);
      ctx.sessions().claimAccountOwnership(confSession);

      // Whitelisted OP_SECOND_PASSWORD syncs secondPasswordRequired=true and replies 61336.
      drainPackets(confChannel);
      handler.onPacket(confSession, new Packet(OP_SECOND_PASSWORD, new byte[0]));
      List<Packet> stateReplies = drainPackets(confChannel);
      check(hasOpcode(stateReplies, F_SECOND_PASSWORD_STATE), "OP_SECOND_PASSWORD allowed before auth");
      check(confSession.secondPasswordRequired(), "OP_SECOND_PASSWORD syncs secondPasswordRequired=true");
      check(!confSession.secondPasswordAuthenticated(), "session starts unauthenticated for 2nd pwd");

      // Whitelisted OP_REQUEST_SERVER_TIME and OP_LIST_PLAYERS remain allowed.
      drainPackets(confChannel);
      handler.onPacket(confSession, new Packet(OP_REQUEST_SERVER_TIME, new byte[0]));
      check(!drainPackets(confChannel).isEmpty(), "OP_REQUEST_SERVER_TIME allowed before 2nd pwd auth");

      drainPackets(confChannel);
      handler.onPacket(confSession, new Packet(OP_LIST_PLAYERS, new byte[0]));
      check(!drainPackets(confChannel).isEmpty(), "OP_LIST_PLAYERS allowed before 2nd pwd auth");

      // Blocked OP_SELECT_PLAYER (0x8CAF) -> emits F_SELECT_PLAYER NG, characterId stays -1.
      drainPackets(confChannel);
      handler.onPacket(
          confSession, new Packet(OP_SELECT_PLAYER, RoleListBuilder.wstr("ConfActive")));
      List<Packet> selectBlocked = drainPackets(confChannel);
      check(
          hasReplyResult(selectBlocked, F_SELECT_PLAYER, false),
          "blocked 0x8CAF emits F_SELECT_PLAYER NG reply");
      check(confSession.characterId() == -1, "blocked 0x8CAF must not select character");

      // Blocked OP_CREATE_PLAYER (0xCC17) -> emits F_CREATE_PLAYER NG, no DB row created.
      drainPackets(confChannel);
      handler.onPacket(
          confSession, new Packet(OP_CREATE_PLAYER, buildCreatePacketBody("BlockedHero", 11)));
      List<Packet> createBlocked = drainPackets(confChannel);
      check(
          hasReplyResult(createBlocked, F_CREATE_PLAYER, false),
          "blocked 0xCC17 emits F_CREATE_PLAYER NG reply");
      check(
          charDao.findByName(confLogin, "BlockedHero") == null,
          "blocked 0xCC17 must not insert into game_character");

      // Blocked OP_DELETE_PLAYER (0x395E) -> emits F_DELETE_PLAYER NG, DB untouched.
      drainPackets(confChannel);
      handler.onPacket(
          confSession, new Packet(OP_DELETE_PLAYER, RoleListBuilder.wstr("ConfActive")));
      List<Packet> deleteBlocked = drainPackets(confChannel);
      check(
          hasReplyResult(deleteBlocked, F_DELETE_PLAYER, false),
          "blocked 0x395E emits F_DELETE_PLAYER NG reply");
      check(
          !charDao.isDeletePending(confLogin, "ConfActive"),
          "blocked 0x395E must not mark character deleted");

      // Blocked OP_RESTORE_PLAYER (0x6A7E) -> emits F_RESTORE_PLAYER NG, DB untouched.
      drainPackets(confChannel);
      handler.onPacket(
          confSession, new Packet(OP_RESTORE_PLAYER, RoleListBuilder.wstr("ConfPending")));
      List<Packet> restoreBlocked = drainPackets(confChannel);
      check(
          hasReplyResult(restoreBlocked, F_RESTORE_PLAYER, false),
          "blocked 0x6A7E emits F_RESTORE_PLAYER NG reply");
      check(
          charDao.isDeletePending(confLogin, "ConfPending"),
          "blocked 0x6A7E must not clear delete_at");

      // Blocked slot mutation (0x3E07 / 0xE411) and gameplay packets produce zero outbound frames.
      drainPackets(confChannel);
      handler.onPacket(confSession, new Packet(OP_SWAP_SELECT_SLOT, new byte[0]));
      handler.onPacket(confSession, new Packet(OP_SORT_SELECT_SLOT, new byte[0]));
      handler.onPacket(confSession, new Packet(OP_STAGE_ENTER, new byte[0]));
      handler.onPacket(confSession, new Packet(OP_SYNC_PROGRESS, new byte[4]));
      handler.onPacket(confSession, new Packet(OP_P12_NON_SECOND_PWD, new byte[0]));
      check(
          drainPackets(confChannel).isEmpty(),
          "blocked slot and gameplay packets before 2nd pwd auth must produce zero outbound frames");

      // 3. Authenticate via 0x9E2C -> secondPasswordAuthenticated=true, all operations allowed.
      Map<String, Object> authOk =
          sendAndDecode(
              handler,
              confChannel,
              confSession,
              P12EventSessionService.OP_AUTH_SECOND_PWD,
              RoleListBuilder.wstr("246810"));
      check(((Number) authOk.get("Result")).intValue() == 0, "0x9E2C valid password succeeds");
      check(confSession.secondPasswordAuthenticated(), "0x9E2C sets secondPasswordAuthenticated=true");

      drainPackets(confChannel);
      handler.onPacket(
          confSession, new Packet(OP_CREATE_PLAYER, buildCreatePacketBody("AllowedHero", 11)));
      check(
          charDao.findByName(confLogin, "AllowedHero") != null,
          "0xCC17 allowed after 0x9E2C auth");

      drainPackets(confChannel);
      handler.onPacket(
          confSession, new Packet(OP_DELETE_PLAYER, RoleListBuilder.wstr("AllowedHero")));
      check(
          charDao.isDeletePending(confLogin, "AllowedHero"),
          "0x395E allowed after 0x9E2C auth");

      drainPackets(confChannel);
      handler.onPacket(
          confSession, new Packet(OP_RESTORE_PLAYER, RoleListBuilder.wstr("AllowedHero")));
      check(
          !charDao.isDeletePending(confLogin, "AllowedHero"),
          "0x6A7E allowed after 0x9E2C auth");

      drainPackets(confChannel);
      handler.onPacket(
          confSession, new Packet(OP_SELECT_PLAYER, RoleListBuilder.wstr("ConfActive")));
      check(
          confSession.characterId() == activeChar.id(),
          "0x8CAF allowed after 0x9E2C auth");

      drainPackets(confChannel);
      handler.onPacket(confSession, new Packet(OP_SYNC_PROGRESS, new byte[4]));
      check(!drainPackets(confChannel).isEmpty(), "in-game OP_SYNC_PROGRESS allowed after 0x9E2C auth");

      // 4. Account switch and revoke clear secondPasswordAuthenticated and re-block unauthenticated requests.
      confSession.account(unconfLogin);
      check(
          !confSession.secondPasswordAuthenticated() && !confSession.secondPasswordRequired(),
          "account switch clears both secondPasswordAuthenticated and secondPasswordRequired");
      confSession.account(confLogin);
      confSession.accountId(confAccountId);
      confSession.secondPasswordRequired(true);
      drainPackets(confChannel);
      handler.onPacket(
          confSession, new Packet(OP_DELETE_PLAYER, RoleListBuilder.wstr("ConfActive")));
      check(
          !charDao.isDeletePending(confLogin, "ConfActive"),
          "after account switch without re-auth, 0x395E is blocked again");

      // Authenticate, then revoke -> clears flags and blocks all packets.
      Map<String, Object> reAuth =
          sendAndDecode(
              handler,
              confChannel,
              confSession,
              P12EventSessionService.OP_AUTH_SECOND_PWD,
              RoleListBuilder.wstr("246810"));
      check(((Number) reAuth.get("Result")).intValue() == 0, "re-auth succeeds");
      check(confSession.secondPasswordAuthenticated(), "re-auth sets authenticated=true");
      confSession.revoke();
      check(
          !confSession.secondPasswordAuthenticated() && !confSession.secondPasswordRequired(),
          "revoke clears secondPasswordAuthenticated and secondPasswordRequired");
      drainPackets(confChannel);
      handler.onPacket(
          confSession, new Packet(OP_DELETE_PLAYER, RoleListBuilder.wstr("ConfActive")));
      check(
          !charDao.isDeletePending(confLogin, "ConfActive"),
          "revoked session cannot execute 0x395E");
    } finally {
      confChannel.finishAndReleaseAll();
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("p12-second-pwd-");
    Path dbPath = tempDir.resolve("second-pwd.db");
    Path resRoot = Path.of("resource-minimal").toAbsolutePath();
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resRoot.toString());
    System.setProperty("jfzr.keepalive.enabled", "false");
    ServerConfig config = ServerConfig.load();
    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      bootstrapTables(db);
      org.jfzr.data.EquipmentMigration.apply(db, config.resourceRoot());
      try (GameContext ctx = openTestContext(config, db)) {
        AccountDao accountDao = new AccountDao(db);
        var acc1 = accountDao.findOrCreate("sp_acc_one", "");
        var acc2 = accountDao.findOrCreate("sp_acc_two", "");
        var accUnconf = accountDao.findOrCreate("sp_gate_unconf", "");
        var accConf = accountDao.findOrCreate("sp_gate_conf", "");
        seedAccountRows(db, acc1.id());
        seedAccountRows(db, acc2.id());
        seedAccountRows(db, accUnconf.id());
        seedAccountRows(db, accConf.id());

        CharacterDao charDao = new CharacterDao(db);
        CharacterDao.Character char1 = charDao.create(acc1.id(), 0, "SpHeroOne", 11);
        CharacterDao.Character char2 = charDao.create(acc1.id(), 1, "SpHeroTwo", 11);
        check(char1.id() > 0 && char2.id() > 0, "fixture characters created");

        GameHandler handler = new GameHandler(ctx);
        try {
          verifySaltedPbkdf2AndNoEmptyBypass(db, acc1.id(), acc2.id());
          verifySyncOptionMissingEntryAndHotPathDdl(db, acc2.id(), tempDir);
          verifyPreCharacterFullLifecycleAndGuards(
              ctx, handler, db, acc1.id(), acc1.login(), char1, char2);
          verifyLiveChannelNativeEnvelopeEnforcement(ctx, handler, db, acc1.id(), acc1.login());
          verifySecondPasswordGateEnforcement(
              ctx, handler, db, accUnconf.id(), accUnconf.login(), accConf.id(), accConf.login());
          P12WaveRouter.flushBatchEngine(db);
          check(
              P12WaveRouter.batchEngineFor(db).errors() == 0L,
              "batchEngine errors()==0");
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
    System.out.println("{\"p12SecondPasswordAssertions\":" + CHECKS.get() + ",\"status\":\"PASS\"}");
  }
}
