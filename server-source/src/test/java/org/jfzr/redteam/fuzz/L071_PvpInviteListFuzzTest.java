// 【模块职责】验证 L071 PvP 邀请列表脱敏与上限守卫胶囊：覆盖房主/成员鉴权、2 秒频控、禁泄账号名、150 会话 64 人/48 KiB 上限与批量评分查询。
// 【上游入口与下游输出】在隔离临时 SQLite 上驱动 L071_PvpInviteListGuard 与编码器，验证响应计数、字节大小与零账号名泄漏。
// 【线程模型与不变量】单测独占临时 SQLite 并使用可控虚拟时钟，运行结束后清理临时文件；任一断言失败即抛出 AssertionError。
// 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea -cp ... org.jfzr.redteam.fuzz.L071_PvpInviteListFuzzTest 运行，不修改存量业务源码。

package org.jfzr.redteam.fuzz;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.redteam.guards.L071_PvpInviteListGuard;
import org.jfzr.redteam.guards.L071_PvpInviteListGuard.DecisionStatus;
import org.jfzr.redteam.guards.L071_PvpInviteListGuard.InviteListResult;
import org.jfzr.redteam.guards.L071_PvpInviteListGuard.RoomAccessPolicy;
import org.jfzr.redteam.guards.L071_PvpInviteListGuard.SafeInviteCandidate;
import org.jfzr.session.Session;

public final class L071_PvpInviteListFuzzTest {
  private static int assertions;

  private L071_PvpInviteListFuzzTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L071_PvpInviteListFuzzTest failed: " + label);
    }
  }

  private static Session makeSession(int charId, String accountLogin) {
    Session s = new Session("l071-pvp-" + charId, null, null);
    s.characterId(charId);
    s.accountId(charId + 10_000L);
    s.account(accountLogin);
    return s;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT)");
    exec(
        db,
        "CREATE TABLE pvp_room("
            + "room_serial INTEGER PRIMARY KEY AUTOINCREMENT, room_name TEXT NOT NULL, "
            + "host_id INTEGER NOT NULL, state TEXT NOT NULL)");
    exec(
        db,
        "CREATE TABLE pvp_room_member("
            + "room_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
            + "player_name TEXT NOT NULL, PRIMARY KEY(room_serial, character_id))");
    exec(
        db,
        "CREATE TABLE pvp_season_state("
            + "season_id INTEGER PRIMARY KEY, is_active INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE pvp_player_rating("
            + "season_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
            + "rating INTEGER NOT NULL DEFAULT 1500, PRIMARY KEY(season_id, character_id))");
    exec(db, "INSERT INTO pvp_season_state(season_id, is_active) VALUES(2, 1)");
  }

  private static void insertCharacter(Database db, int charId, String nickname) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("INSERT INTO game_character(id, name) VALUES(?, ?)")) {
      ps.setInt(1, charId);
      ps.setString(2, nickname);
      ps.executeUpdate();
    }
  }

  private static void insertRating(Database db, int seasonId, int charId, int rating)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO pvp_player_rating(season_id, character_id, rating) VALUES(?, ?, ?)")) {
      ps.setInt(1, seasonId);
      ps.setInt(2, charId);
      ps.setInt(3, rating);
      ps.executeUpdate();
    }
  }

  private static void insertRoom(
      Database db, int roomSerial, int hostId, String state, int... memberIds) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO pvp_room(room_serial, room_name, host_id, state) VALUES(?, ?, ?, ?)")) {
      ps.setInt(1, roomSerial);
      ps.setString(2, "Arena-" + roomSerial);
      ps.setInt(3, hostId);
      ps.setString(4, state);
      ps.executeUpdate();
    }
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO pvp_room_member(room_serial, character_id, player_name) "
                    + "VALUES(?, ?, ?)")) {
      for (int memberId : memberIds) {
        ps.setInt(1, roomSerial);
        ps.setInt(2, memberId);
        ps.setString(3, "Member-" + memberId);
        ps.executeUpdate();
      }
    }
  }

  private static byte[] encodeFullReply(InviteListResult result) {
    ContainerPayload list = L071_PvpInviteListGuard.encodeInvitePlayerList(result.candidates());
    Map<String, Object> overrides = new HashMap<>();
    overrides.put("PlayerList", list);
    overrides.put("TotalCount", (long) result.candidates().size());
    overrides.put("Result", result.resultCode());
    return P12BinaryWireCodec.encodeReply(
            P12BinaryWireCodec.route(PvpMatchService.OP_INVITE_PLAYER_LIST), overrides)
        .body();
  }

  private static boolean containsBytes(byte[] haystack, byte[] needle) {
    if (needle.length == 0 || needle.length > haystack.length) {
      return false;
    }
    for (int i = 0; i <= haystack.length - needle.length; i++) {
      boolean match = true;
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          match = false;
          break;
        }
      }
      if (match) {
        return true;
      }
    }
    return false;
  }

  private static void assertNoAccountLeaked(
      InviteListResult result, byte[] wireReply, Collection<Session> sessions) {
    for (Session s : sessions) {
      if (s == null || s.account() == null || s.account().isBlank()) {
        continue;
      }
      String secretAccount = s.account();
      for (SafeInviteCandidate c : result.candidates()) {
        check(
            !secretAccount.equals(c.playerName()) && !c.playerName().contains(secretAccount),
            "candidate playerName must never contain s.account(): " + secretAccount);
      }
      byte[] utf16 = secretAccount.getBytes(StandardCharsets.UTF_16LE);
      byte[] utf8 = secretAccount.getBytes(StandardCharsets.UTF_8);
      check(
          !containsBytes(wireReply, utf16) && !containsBytes(wireReply, utf8),
          "wire payload must never contain s.account(): " + secretAccount);
    }
  }

  private static void testRoomAuthAndRateLimit(Database db, P12WaveStateDao dao) throws Exception {
    AtomicLong clock = new AtomicLong(100_000L);
    L071_PvpInviteListGuard guard =
        new L071_PvpInviteListGuard(
            L071_PvpInviteListGuard.DEFAULT_MIN_QUERY_INTERVAL_MS,
            L071_PvpInviteListGuard.DEFAULT_MAX_CANDIDATES,
            L071_PvpInviteListGuard.DEFAULT_MAX_PAYLOAD_BYTES,
            RoomAccessPolicy.HOST_ONLY,
            clock::get);

    insertCharacter(db, 1, "HostHero");
    insertCharacter(db, 2, "MemberHero");
    insertCharacter(db, 3, "OutsiderHero");
    insertCharacter(db, 4, "SettledHost");
    insertCharacter(db, 5, "LobbyTarget");
    insertRating(db, 2, 5, 1850);
    insertRoom(db, 10, 1, "WAITING", 1, 2);
    insertRoom(db, 11, 4, "SETTLED", 4);

    List<Session> online =
        List.of(
            makeSession(1, "acct_host_secret"),
            makeSession(2, "acct_member_secret"),
            makeSession(3, "acct_outsider_secret"),
            makeSession(4, "acct_settled_secret"),
            makeSession(5, "acct_target_secret"));

    // Outsider denied
    InviteListResult outsiderRes = guard.listSafeInvitablePlayers(dao, 3, online);
    check(
        !outsiderRes.allowed()
            && outsiderRes.status() == DecisionStatus.NO_ACTIVE_ROOM
            && outsiderRes.resultCode() != 0
            && outsiderRes.candidates().isEmpty(),
        "outsider without active room must be rejected");

    // Non-host room member denied under default HOST_ONLY policy
    InviteListResult memberDenied = guard.listSafeInvitablePlayers(dao, 2, online);
    check(
        !memberDenied.allowed()
            && memberDenied.status() == DecisionStatus.NOT_ROOM_HOST
            && memberDenied.candidates().isEmpty(),
        "non-host member must be rejected under HOST_ONLY policy");

    // Settled room host denied
    InviteListResult settledRes = guard.listSafeInvitablePlayers(dao, 4, online);
    check(
        !settledRes.allowed() && settledRes.status() == DecisionStatus.NO_ACTIVE_ROOM,
        "settled room host must be rejected");

    // Active member allowed when ACTIVE_MEMBER policy is explicitly chosen
    InviteListResult memberAllowed =
        guard.listSafeInvitablePlayers(dao, 2, online, RoomAccessPolicy.ACTIVE_MEMBER);
    check(
        memberAllowed.allowed() && memberAllowed.candidates().size() == 3,
        "active member allowed under ACTIVE_MEMBER policy (targets: 3, 4, 5)");

    // Active host allowed
    InviteListResult hostFirst = guard.listSafeInvitablePlayers(dao, 1, online);
    check(
        hostFirst.allowed() && hostFirst.resultCode() == 0 && hostFirst.candidates().size() == 3,
        "active host allowed on first call");

    // 2-second rate limit: +1999ms rejected, +2000ms allowed
    clock.addAndGet(1_999L);
    InviteListResult throttled = guard.listSafeInvitablePlayers(dao, 1, online);
    check(
        !throttled.allowed()
            && throttled.status() == DecisionStatus.RATE_LIMITED
            && throttled.resultCode() == L071_PvpInviteListGuard.CODE_RATE_LIMITED
            && throttled.candidates().isEmpty(),
        "host query within 2000ms must be rate limited");

    clock.addAndGet(1L);
    InviteListResult hostSecond = guard.listSafeInvitablePlayers(dao, 1, online);
    check(
        hostSecond.allowed() && hostSecond.candidates().size() == 3,
        "host query at >= 2000ms must be allowed");
  }

  private static void test150SessionsCapSanitizationAndBatchRating(
      Database db, P12WaveStateDao dao) throws Exception {
    AtomicLong clock = new AtomicLong(500_000L);
    L071_PvpInviteListGuard guard =
        new L071_PvpInviteListGuard(
            L071_PvpInviteListGuard.DEFAULT_MIN_QUERY_INTERVAL_MS,
            L071_PvpInviteListGuard.DEFAULT_MAX_CANDIDATES,
            L071_PvpInviteListGuard.DEFAULT_MAX_PAYLOAD_BYTES,
            RoomAccessPolicy.HOST_ONLY,
            clock::get);

    int hostId = 1000;
    insertCharacter(db, hostId, "ArenaCaptain");
    insertRoom(db, 20, hostId, "WAITING", hostId);

    List<Session> sessions = new ArrayList<>(155);
    sessions.add(makeSession(hostId, "login_secret_host_1000"));

    // 150 online candidate sessions:
    // - 10 missing DB character name (must be skipped, never leak s.account())
    // - 5 cached in guard's characterNameCache without DB row (must use cache, never s.account())
    // - 135 backed by game_character.name and pvp_player_rating
    for (int i = 1; i <= 150; i++) {
      int cid = 2000 + i;
      Session s = makeSession(cid, "login_secret_acct_" + cid);
      sessions.add(s);
      if (i <= 10) {
        // Intentionally omit game_character row to verify no fallback to s.account()
        continue;
      }
      if (i <= 15) {
        guard.registerCharacterName(cid, "CachedNick_" + cid);
      } else {
        insertCharacter(db, cid, "CharNick_" + cid);
      }
      insertRating(db, 2, cid, 1200 + (i * 7));
    }

    InviteListResult res = guard.listSafeInvitablePlayers(dao, hostId, sessions);
    check(res.allowed() && res.resultCode() == 0, "150-session host query must succeed");
    check(
        res.candidates().size() == 64,
        "150 online sessions must be capped at exactly 64 candidates, got "
            + res.candidates().size());
    check(
        res.payloadBytes() <= L071_PvpInviteListGuard.DEFAULT_MAX_PAYLOAD_BYTES,
        "estimated payload bytes <= 48 KiB: " + res.payloadBytes());

    byte[] wireReply = encodeFullReply(res);
    check(
        wireReply.length <= L071_PvpInviteListGuard.DEFAULT_MAX_PAYLOAD_BYTES,
        "encoded wire reply <= 48 KiB: " + wireReply.length);
    assertNoAccountLeaked(res, wireReply, sessions);

    // Verify skipped missing-name IDs (2001..2010) are absent, cached IDs (2011..2015) present,
    // and ratings/grades match DB values from batch IN (...) query.
    Set<Integer> returnedIds = new HashSet<>();
    for (SafeInviteCandidate c : res.candidates()) {
      check(returnedIds.add(c.characterId()), "no duplicate candidate IDs");
      check(c.characterId() > 2010, "missing-name candidates 2001..2010 must be skipped");
      int idx = c.characterId() - 2000;
      String expectedName = (idx <= 15 ? "CachedNick_" : "CharNick_") + c.characterId();
      int expectedRating = 1200 + (idx * 7);
      int expectedGrade = PvpMatchService.gradeForRating(expectedRating);
      check(expectedName.equals(c.playerName()), "nickname matches for " + c.characterId());
      check(c.rating() == expectedRating, "batch rating matches for " + c.characterId());
      check(c.grade() == expectedGrade, "grade matches for " + c.characterId());
    }
  }

  private static void testByteBudgetHardCap(Database db, P12WaveStateDao dao) throws Exception {
    AtomicLong clock = new AtomicLong(900_000L);
    L071_PvpInviteListGuard guard =
        new L071_PvpInviteListGuard(
            L071_PvpInviteListGuard.DEFAULT_MIN_QUERY_INTERVAL_MS,
            L071_PvpInviteListGuard.DEFAULT_MAX_CANDIDATES,
            L071_PvpInviteListGuard.DEFAULT_MAX_PAYLOAD_BYTES,
            RoomAccessPolicy.HOST_ONLY,
            clock::get);

    int hostId = 5000;
    insertCharacter(db, hostId, "BudgetHost");
    insertRoom(db, 30, hostId, "WAITING", hostId);

    // Each 1000-char nickname takes ~2020 bytes on wire -> 48 KiB fits ~24 candidates (< 64).
    char[] padding = new char[1000];
    Arrays.fill(padding, 'K');
    String longPrefix = new String(padding);

    List<Session> sessions = new ArrayList<>(65);
    sessions.add(makeSession(hostId, "secret_budget_host"));
    for (int i = 1; i <= 64; i++) {
      int cid = 6000 + i;
      sessions.add(makeSession(cid, "secret_budget_acct_" + cid));
      insertCharacter(db, cid, longPrefix + "_" + cid);
      insertRating(db, 2, cid, 1500);
    }

    InviteListResult res = guard.listSafeInvitablePlayers(dao, hostId, sessions);
    check(res.allowed(), "byte-budget test query must succeed");
    check(
        res.candidates().size() > 0 && res.candidates().size() < 64,
        "48 KiB byte cap must truncate before 64 candidates, got " + res.candidates().size());
    byte[] wireReply = encodeFullReply(res);
    check(
        wireReply.length <= L071_PvpInviteListGuard.DEFAULT_MAX_PAYLOAD_BYTES,
        "wire reply must stay <= 48 KiB, got " + wireReply.length);
    assertNoAccountLeaked(res, wireReply, sessions);
  }

  private static void testRandomizedFuzzInvariants(Database db, P12WaveStateDao dao)
      throws Exception {
    AtomicLong clock = new AtomicLong(2_000_000L);
    L071_PvpInviteListGuard guard =
        new L071_PvpInviteListGuard(
            L071_PvpInviteListGuard.DEFAULT_MIN_QUERY_INTERVAL_MS,
            L071_PvpInviteListGuard.DEFAULT_MAX_CANDIDATES,
            L071_PvpInviteListGuard.DEFAULT_MAX_PAYLOAD_BYTES,
            RoomAccessPolicy.HOST_ONLY,
            clock::get);

    int hostId = 9000;
    insertCharacter(db, hostId, "FuzzHost");
    insertRoom(db, 40, hostId, "WAITING", hostId);

    for (int i = 1; i <= 180; i++) {
      int cid = 9000 + i;
      if (i % 5 != 0) {
        insertCharacter(db, cid, "FuzzPlayer_" + cid);
      }
      if (i % 3 != 0) {
        insertRating(db, 2, cid, 1000 + (i * 11));
      }
    }

    Random rng = new Random(0x7071CAFE_2026L);
    for (int round = 0; round < 40; round++) {
      clock.addAndGet(2_000L);
      int count = rng.nextInt(180);
      List<Session> online = new ArrayList<>(count + 2);
      for (int i = 0; i < count; i++) {
        int cid = 9001 + rng.nextInt(180);
        Session s = makeSession(cid, "fuzz_secret_login_" + cid + "_" + round);
        if (rng.nextInt(6) == 0) {
          s.revoke();
        }
        online.add(s);
      }
      InviteListResult res = guard.listSafeInvitablePlayers(dao, hostId, online);
      check(res.allowed(), "fuzz round " + round + " allowed");
      check(res.candidates().size() <= 64, "fuzz round " + round + " count <= 64");
      byte[] wire = encodeFullReply(res);
      check(
          wire.length <= L071_PvpInviteListGuard.DEFAULT_MAX_PAYLOAD_BYTES,
          "fuzz round " + round + " wire <= 48 KiB");
      assertNoAccountLeaked(res, wire, online);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l071-pvp-invite-fuzz-");
    Path dbPath = tmpDir.resolve("pvp_invite_guard.db");
    try {
      Database db = new Database(dbPath.toString());
      seedSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      testRoomAuthAndRateLimit(db, dao);
      test150SessionsCapSanitizationAndBatchRating(db, dao);
      testByteBudgetHardCap(db, dao);
      testRandomizedFuzzInvariants(db, dao);

      System.out.println(
          "L071_PvpInviteListFuzzTest PASSED (" + assertions + " assertions)");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tmpDir);
    }
  }
}
