/* 【模块职责】确定性回归测试：验证 L020 元数据缓存、黑名单未知列 Fail-Closed、软删密友放行与 0xBCA0/0xDEE7 师徒守卫。
 * 【上游入口与下游输出】构造 SQLite 内存库与临时库，调用 L020SocialRelationQueries、L020FriendMentorPushModule 与 L020FramePrivacyGuard_PR872。
 * 【线程模型与不变量】每个用例独立清理元数据缓存、静态回调与临时文件，保证确定性可重复执行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L020 关系查询、师徒推帧或隐私脱敏后运行本类 main。
 */

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l020.L020FramePrivacyGuard_PR872;
import org.jfzr.expansion.l020.L020FriendMentorPushModule;
import org.jfzr.expansion.l020.L020MentoringInfoChangeCodec;
import org.jfzr.expansion.l020.L020SocialRelationQueries;
import org.jfzr.expansion.l020.L020ZeroTrustSocialPolicy;
import org.jfzr.expansion.l020.L020ZeroTrustSocialPolicy.Decision;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L020RelationQueryAndMentorOpcodeTest {
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private record SentFrame(int targetCharId, int opcode, byte[] payload) {}

  private static final class MutableClock extends Clock {
    private final AtomicLong millis = new AtomicLong(1_700_000_000_000L);

    void advance(Duration delta) {
      millis.addAndGet(delta.toMillis());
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
      return Instant.ofEpochMilli(millis.get());
    }
  }

  public static void main(String[] args) throws Exception {
    testInMemorySchemaMetadataCachedAcross100Auths();
    testUnknownSocialBlockColumnsFailClosed();
    testSoftDeletedBestFriendCreatorStillAuthorized();
    testMentorOpcodesBca0AndDee7GuardsAndRedaction();
    System.out.println("PASS L020RelationQueryAndMentorOpcodeTest checks=" + CHECKS.get());
  }

  private static void testInMemorySchemaMetadataCachedAcross100Auths() throws Exception {
    L020SocialRelationQueries.invalidateSchemaCache();
    L020SocialRelationQueries.resetSchemaProbeCount();
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:");
        Statement st = conn.createStatement()) {
      seedMinimalSocialTables(st);
      for (int i = 0; i < 100; i++) {
        check(
            L020SocialRelationQueries.isMutualBestFriend(conn, 1001L, 1002L),
            "expected mutual best friend at iteration " + i);
        check(
            !L020SocialRelationQueries.isMutuallyBlockedAccount(conn, 1001L, 1002L),
            "expected not blocked at iteration " + i);
      }
      long probes = L020SocialRelationQueries.schemaProbeCount();
      check(probes == 1L, "expected exactly 1 metadata probe across 100 auths, got " + probes);

      L020SocialRelationQueries.invalidateSchemaCache();
      check(
          L020SocialRelationQueries.isMutualBestFriend(conn, 1001L, 1002L),
          "expected mutual best friend after cache invalidation");
      check(
          L020SocialRelationQueries.schemaProbeCount() == 2L,
          "invalidateSchemaCache must trigger fresh probe");
    } finally {
      L020SocialRelationQueries.invalidateSchemaCache();
    }
  }

  private static void testUnknownSocialBlockColumnsFailClosed() throws Exception {
    L020SocialRelationQueries.invalidateSchemaCache();
    L020SocialRelationQueries.resetUnknownSocialBlockSchemaCount();
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:");
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE p12_social_block (foo_id INTEGER NOT NULL, bar_id INTEGER NOT NULL)");
      st.execute("INSERT INTO p12_social_block(foo_id, bar_id) VALUES (1, 2)");

      boolean blocked = L020SocialRelationQueries.isBlockedInSocialBlockTable(conn, 1001L, 1002L);
      check(blocked, "unknown p12_social_block columns must fail closed (return true)");
      check(
          L020SocialRelationQueries.unknownSocialBlockSchemaCount() >= 1L,
          "unknown social block schema warning counter must increment");
    } finally {
      L020SocialRelationQueries.invalidateSchemaCache();
    }
  }

  private static void testSoftDeletedBestFriendCreatorStillAuthorized() throws Exception {
    L020SocialRelationQueries.invalidateSchemaCache();
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:");
        Statement st = conn.createStatement()) {
      seedMinimalSocialTables(st);
      // 软删最初建立 BEST_FRIEND 关系的角色 101，同账号仍存在活跃角色 102
      st.execute("UPDATE game_character SET delete_at=1700000100 WHERE id=101");

      check(
          L020SocialRelationQueries.isMutualBestFriend(conn, 1001L, 1002L),
          "soft-deleting creator char must not reject account-level BEST_FRIEND in p12_friend_relation");

      // 同时验证隔离表 p12_best_friend_relation 路径
      st.execute(
          "CREATE TABLE p12_best_friend_relation ("
              + "character_id INTEGER NOT NULL, target_login TEXT NOT NULL)");
      st.execute(
          "INSERT INTO p12_best_friend_relation(character_id, target_login) "
              + "VALUES (101, 'AcctB'), (201, 'AcctA')");
      L020SocialRelationQueries.invalidateSchemaCache();
      check(
          L020SocialRelationQueries.isMutualBestFriend(conn, 1001L, 1002L),
          "soft-deleting creator char must not reject account-level BEST_FRIEND in p12_best_friend_relation");
    } finally {
      L020SocialRelationQueries.invalidateSchemaCache();
    }
  }

  private static void testMentorOpcodesBca0AndDee7GuardsAndRedaction() throws Exception {
    check(
        L020FramePrivacyGuard_PR872.isSensitive(0xBCA0),
        "L020FramePrivacyGuard_PR872.isSensitive(0xBCA0) must be true");
    check(
        L020FramePrivacyGuard_PR872.isSensitive(0xDEE7),
        "L020FramePrivacyGuard_PR872.isSensitive(0xDEE7) must be true");
    byte[] secret = "mentor=Alice;apprentice=Bob".getBytes(StandardCharsets.UTF_8);
    check(
        L020FramePrivacyGuard_PR872.REDACTED_TOKEN.equals(
            L020FramePrivacyGuard_PR872.preview(0xBCA0, secret)),
        "0xBCA0 preview must be redacted");
    check(
        L020FramePrivacyGuard_PR872.REDACTED_TOKEN.equals(
            L020FramePrivacyGuard_PR872.preview(0xDEE7, secret)),
        "0xDEE7 preview must be redacted");

    Path tempDir = Files.createTempDirectory("l020-mentor-opcode-");
    Path dbPath = tempDir.resolve("mentor.db");
    Database db = new Database(dbPath.toString());
    SessionManager sessions = new SessionManager();
    List<SentFrame> sent = new CopyOnWriteArrayList<>();
    MutableClock clock = new MutableClock();
    L020FriendMentorPushModule module = null;
    try {
      L020SocialRelationQueries.invalidateSchemaCache();
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        dao.ensureSchema(conn);
        P12FriendMentorService.ensureMentorSchema(conn);
        L020ZeroTrustSocialPolicy.ensureSocialBlockTable(conn);
        st.execute("INSERT INTO account(id,login) VALUES (8001,'MentorAcct'),(8002,'ApprenticeAcct')");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES"
                + "(401,8001,0,'MentorChar',10,60),"
                + "(402,8002,0,'ApprenticeChar',20,20)");
        st.execute(
            "INSERT INTO p12_mentor_binding(mentor_id,apprentice_id,status,updated_at) "
                + "VALUES (401,402,'ACTIVE',1000)");
      }
      registerSession(sessions, "s-mentor", 401, 8001L, "MentorAcct");
      registerSession(sessions, "s-apprentice", 402, 8002L, "ApprenticeAcct");
      module =
          L020FriendMentorPushModule.install(
              db,
              sessions,
              (session, packet) ->
                  sent.add(new SentFrame(session.characterId(), packet.opcode(), packet.body())),
              clock,
              Duration.ofSeconds(10));

      // 1. 正常师徒场景：0xBCA0 与 0xDEE7 均放行
      check(
          module.pushTotalMentoringInfoChange(401, Map.of("OidPlayer", 402L)),
          "normal 0xBCA0 must be delivered");
      check(
          module.pushOpponentMentoringBreakDenied(401, Map.of()),
          "normal 0xDEE7 with empty payload must be delivered");
      check(countSent(sent, 401, 0xBCA0) == 1, "expected 1 normal 0xBCA0 frame");
      check(countSent(sent, 401, 0xDEE7) == 1, "expected 1 normal 0xDEE7 frame");

      // 2. 防放大：冷却窗内重复推送 0xBCA0 被消抖抑制
      long beforeSuppressed = module.auditSnapshot().suppressedByDebounce();
      check(
          !module.pushTotalMentoringInfoChange(401, Map.of("OidPlayer", 402L)),
          "repeated 0xBCA0 inside cooldown window must be debounced");
      check(
          module.auditSnapshot().suppressedByDebounce() == beforeSuppressed + 1,
          "debounce counter must increment for 0xBCA0 storm");

      // 3. 缺失/无效 OidPlayer 的 0xBCA0 严格 Fail-Closed
      clock.advance(Duration.ofSeconds(15));
      sent.clear();
      long beforeInvalid = module.auditSnapshot().blockedByInvalidIdentity();
      check(
          !module.pushTotalMentoringInfoChange(401, Map.of()),
          "0xBCA0 without OidPlayer must fail closed");
      check(
          countSent(sent, 401, 0xBCA0) == 0,
          "0xBCA0 without OidPlayer must deliver 0 frames");
      check(
          module.auditSnapshot().blockedByInvalidIdentity() == beforeInvalid + 1,
          "invalid identity counter must increment for missing OidPlayer");

      // 4. 拉黑场景：0xBCA0 与 0xDEE7（含空 payload 与显式 OidPlayer）均被拦截
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO p12_social_block(blocker_account_id,blocked_account_id,created_at) "
                + "VALUES (8001,8002,2000)");
      }
      sent.clear();
      long beforeBlacklist = module.auditSnapshot().blockedByBlacklist();
      check(
          !module.pushTotalMentoringInfoChange(401, Map.of("OidPlayer", 402L)),
          "blocked 0xBCA0 must be intercepted");
      check(
          !module.pushOpponentMentoringBreakDenied(401, Map.of("OidPlayer", 402L)),
          "blocked 0xDEE7 with explicit OidPlayer must be intercepted");
      check(
          !module.pushOpponentMentoringBreakDenied(401, Map.of()),
          "blocked 0xDEE7 with empty payload must be intercepted via active mentor binding");
      check(sent.isEmpty(), "blocked mentor opcodes must leak 0 frames");
      check(
          module.auditSnapshot().blockedByBlacklist() == beforeBlacklist + 3,
          "blacklist counter must increment for all 3 blocked mentor pushes");

      // 5. 保留 0xEBEA 协议支持不退化
      check(
          module.pushMentoringInfoChange(401, 3, "MentorKeepAlive"),
          "0xEBEA support must remain intact");
      check(
          countSent(sent, 401, L020MentoringInfoChangeCodec.OP_S2C_MENTORING_INFO_CHANGE) == 1,
          "expected 1 0xEBEA frame");

      // 6. 验证策略类直接判定返回值
      L020ZeroTrustSocialPolicy policy = new L020ZeroTrustSocialPolicy(db);
      check(
          policy.authorizeMentorPush(402L, 401L, true) == Decision.BLOCKED_BLACKLIST,
          "direct policy check must return BLOCKED_BLACKLIST for blocked mentor pair");
    } finally {
      if (module != null) {
        module.uninstall();
      }
      P12FriendMentorService.setPushHook(null);
      L020SocialRelationQueries.invalidateSchemaCache();
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }

  private static void seedMinimalSocialTables(Statement st) throws Exception {
    st.execute("CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT NOT NULL, banned INTEGER NOT NULL DEFAULT 0)");
    st.execute(
        "CREATE TABLE game_character ("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, delete_at INTEGER)");
    st.execute(
        "CREATE TABLE p12_friend_relation ("
            + "character_id INTEGER NOT NULL, target_name TEXT NOT NULL, relation_type TEXT NOT NULL)");
    L020ZeroTrustSocialPolicy.ensureSocialBlockTable(st.getConnection());
    st.execute("INSERT INTO account(id, login, banned) VALUES (1001, 'AcctA', 0), (1002, 'AcctB', 0)");
    st.execute(
        "INSERT INTO game_character(id, account_id, name, delete_at) VALUES"
            + "(101, 1001, 'CharA1', NULL),"
            + "(102, 1001, 'CharA2', NULL),"
            + "(201, 1002, 'CharB1', NULL)");
    st.execute(
        "INSERT INTO p12_friend_relation(character_id, target_name, relation_type) VALUES"
            + "(101, 'AcctB', 'BEST_FRIEND'),"
            + "(201, 'AcctA', 'BEST_FRIEND')");
  }

  private static void registerSession(
      SessionManager sessions, String id, int charId, long accountId, String login) {
    Session s = new Session(id, new EmbeddedChannel(), Stage.GAME);
    s.characterId(charId);
    s.accountId(accountId);
    s.account(login);
    sessions.add(s);
  }

  private static int countSent(List<SentFrame> sent, int charId, int opcode) {
    int count = 0;
    for (SentFrame frame : sent) {
      if (frame.targetCharId() == charId && frame.opcode() == opcode) {
        count++;
      }
    }
    return count;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    CHECKS.incrementAndGet();
  }
}
