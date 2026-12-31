/* 【模块职责】回归好友/挚友每日赠礼上限、CanSend 真实计算与挚友累计活动查询/领奖闭环。
 * 【上游入口与下游输出】创建独立临时 SQLite，调用 P12WaveRouter 与 FriendRequests，校验线协议与账本。
 * 【线程模型与不变量】单测隔离 WAL 临时库；绝不触碰生产库或外部资源，验证失败即抛 AssertionError。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 FriendLedger 或 FriendRequests 后运行本类 main。
 */

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.FriendQueries;
import org.jfzr.social.community.FriendRequests;
import org.jfzr.social.community.SocialBody;

public final class FriendGiftAndStackRegression {
  private static final long ACCT_A = 4294967353L;
  private static final long ACCT_B = 4294967371L;
  private static final long ACCT_C = 4294967399L;
  private static final byte[] EMPTY = new byte[0];

  private final AtomicInteger checks = new AtomicInteger();
  private final Database db;
  private final P12WaveStateDao dao;
  private final Session alice = actor(101, ACCT_A, "Alice");
  private final Session aliceAlt = actor(104, ACCT_A, "Alice");
  private final Session bob = actor(102, ACCT_B, "Bob");
  private final Session casey = actor(103, ACCT_C, "Casey");

  private FriendGiftAndStackRegression(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting ("
          + "key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map ("
          + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL DEFAULT 'EVENT')");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES ('CONSUME', 2, 'EVENT')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo ("
          + "row_id INTEGER PRIMARY KEY, Id TEXT UNIQUE NOT NULL, InventoryTab TEXT NOT NULL,"
          + " MaxStackCount INTEGER NOT NULL DEFAULT 99, MaxPossessionLimit INTEGER NOT NULL DEFAULT 0,"
          + " Grade TEXT NOT NULL DEFAULT 'RARE', EquipInfo_MaxDurability REAL NOT NULL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO ItemInfo VALUES "
          + "(9001, 'Event_BestFriend_Box', 'CONSUME', 99, 0, 'RARE', 0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL,"
          + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
          + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
          + " grade TEXT NOT NULL DEFAULT '', durability REAL NOT NULL DEFAULT 0,"
          + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
          + " tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT NOT NULL DEFAULT '')");
      st.execute("INSERT INTO account(id,login) VALUES "
          + "(" + ACCT_A + ",'Alice'),(" + ACCT_B + ",'Bob'),(" + ACCT_C + ",'Casey')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,gold) VALUES "
          + "(101," + ACCT_A + ",0,'Wind',50,1000),"
          + "(104," + ACCT_A + ",1,'Zephyr',42,1000),"
          + "(102," + ACCT_B + ",0,'Snow',45,1000),"
          + "(103," + ACCT_C + ",0,'Rain',60,1000)");
    }
    dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  private static Session actor(int charId, long accountId, String login) {
    Session session = new Session("gift-reg-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.account(login);
    session.playerSerial(charId + 800);
    return session;
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks.incrementAndGet();
  }

  private long scalarLong(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no row: " + sql);
      return rs.getLong(1);
    }
  }

  private long accountProgress(long accountId, String eventKey) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT progress_value FROM p12_account_social_progress WHERE account_id=? AND event_key=?")) {
      ps.setLong(1, accountId);
      ps.setString(2, eventKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private void exec(String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private byte[] raw(Session session, int opcode, byte[] body) {
    List<Packet> frames = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), frames::add);
    check(handled && frames.size() == 1, "expected 1 reply for 0x" + Integer.toHexString(opcode));
    return frames.getFirst().body();
  }

  private Map<String, Object> expect(Session session, int opcode, byte[] body, boolean success) {
    byte[] bytes = raw(session, opcode, body);
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), bytes);
    Object result = decoded.get("Result");
    boolean accepted = result instanceof Boolean flag ? flag : ((Number) result).intValue() == 0;
    check(accepted == success, "unexpected result for 0x" + Integer.toHexString(opcode) + ": " + decoded);
    return decoded;
  }

  private static byte[] wide(String text) {
    return RoleListBuilder.wstr(text);
  }

  private static byte[] pair(String first, String second) {
    return new PacketWriter().bytes(wide(first)).bytes(wide(second)).toByteArray();
  }

  private static byte[] target(String account, long oid) {
    return new PacketWriter().bytes(wide(account)).u64(oid).toByteArray();
  }

  private static byte[] friendResp(int response, String peerName, String actorName) {
    return new PacketWriter().u32(response).bytes(wide(peerName)).bytes(wide(actorName)).toByteArray();
  }

  private static byte[] bestResp(int accept, long peerAccountId, String peerLogin) {
    return new PacketWriter().u32(accept).u64(peerAccountId).bytes(wide(peerLogin)).toByteArray();
  }

  private void testFriendDailyLimitAndCanSend() throws Exception {
    // Establish mutual FRIEND between Alice(101/Wind) <-> Bob(102/Snow) and Casey(103/Rain) <-> Bob(102/Snow)
    expect(alice, P12FriendMentorService.OP_ADD_FRIEND, pair("Snow", "Wind"), true);
    expect(bob, P12FriendMentorService.OP_RESPONSE_ADD_FRIEND, friendResp(1, "Wind", "Snow"), true);
    expect(casey, P12FriendMentorService.OP_ADD_FRIEND, pair("Snow", "Rain"), true);
    expect(bob, P12FriendMentorService.OP_RESPONSE_ADD_FRIEND, friendResp(1, "Rain", "Snow"), true);

    // 1. Same-day duplicate SendPresent to same friend must be rejected on 2nd attempt
    expect(alice, P12FriendMentorService.OP_SEND_PRESENT, pair("Snow", "Wind"), true);
    check(dao.loadEventProgress(102, "friend_pending:101") == 1, "first friend_pending missing");
    expect(alice, P12FriendMentorService.OP_SEND_PRESENT, pair("Snow", "Wind"), false);
    check(dao.loadEventProgress(102, "friend_pending:101") == 1, "rejected duplicate SendPresent mutated pending");

    // 2. ReceivePresent when Bob has NOT sent to Alice today -> CanSend == true
    exec("INSERT INTO gameplay_setting VALUES ('friend_present_reward','gold:250,points:10','test')");
    Map<String, Object> recvFromAlice = expect(
        bob, P12FriendMentorService.OP_RECEIVE_PRESENT, pair("Wind", "Snow"), true);
    check(Boolean.TRUE.equals(recvFromAlice.get("CanSend")), "CanSend must be true before reciprocating");
    check(dao.loadEventProgress(102, "friend_pending:101") == 0, "friend_pending not decremented");
    check(scalarLong("SELECT gold FROM game_character WHERE id=102") == 1250L, "friend present gold not settled");
    check(dao.loadEventProgress(102, "friendship_points") == 10, "friendship_points not settled");
    expect(bob, P12FriendMentorService.OP_RECEIVE_PRESENT, pair("Wind", "Snow"), false);

    // 3. ReceivePresent when Bob HAS already sent to Casey today -> CanSend == false
    expect(casey, P12FriendMentorService.OP_SEND_PRESENT, pair("Snow", "Rain"), true);
    expect(bob, P12FriendMentorService.OP_SEND_PRESENT, pair("Rain", "Snow"), true);
    Map<String, Object> recvFromCasey = expect(
        bob, P12FriendMentorService.OP_RECEIVE_PRESENT, pair("Rain", "Snow"), true);
    check(Boolean.FALSE.equals(recvFromCasey.get("CanSend")), "CanSend must be false after sending today");
    check(scalarLong("SELECT gold FROM game_character WHERE id=102") == 1500L, "second present gold not settled");
  }

  private void testBestFriendDailyLimitAndStackClosure() throws Exception {
    // Establish mutual BEST_FRIEND between Alice(101) and Bob(102)
    expect(alice, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Bob", ACCT_B), true);
    expect(bob, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, bestResp(2, ACCT_A, "Alice"), true);

    // 1. Send up to daily cap (5) succeeds; 6th same-day send is rejected without mutating pending/stack
    for (int i = 1; i <= 5; i++) {
      Map<String, Object> sent = expect(alice, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY, true);
      check(((Number) sent.get("GiftCount")).intValue() == i, "unexpected GiftCount=" + sent.get("GiftCount"));
    }
    expect(alice, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY, false);
    check(accountProgress(ACCT_B, "best_friend_pending_acct:" + ACCT_A) == 5L,
        "6th send mutated best_friend_pending_acct");
    check(accountProgress(ACCT_A, "best_friend_stack:default") == 5L, "6th send mutated best_friend_stack");

    // 2. Receive up to daily cap (5) succeeds and advances Bob's stack count
    for (int i = 1; i <= 5; i++) {
      expect(bob, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("Alice"), true);
    }
    check(accountProgress(ACCT_B, "best_friend_stack:default") == 5L, "bob stack count not incremented");
    verifyStackInfo(bob, "default", 5, List.of());

    // 3. Query RequestBestFriendStackEventInfo (0x9BEC): BestFriendStackCount == 5, RewardStackList == []
    verifyStackInfo(alice, "default", 5, List.of());

    // 4. Missing authoritative config must explicitly reject (Result=1)
    byte[] claimTier1 = new PacketWriter().bytes(wide("default")).u32(1).toByteArray();
    expect(alice, P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimTier1, false);
    check(scalarLong("SELECT gold FROM game_character WHERE id=101") == 1000L, "missing config granted gold");

    // 5. Seed authoritative tier rewards and claim tier 1 (gold+points) and tier 3 (gold+item)
    exec("INSERT INTO gameplay_setting VALUES ('best_friend_stack_reward:default:1','gold:5000,points:100','test')");
    exec("INSERT INTO gameplay_setting VALUES ('best_friend_stack_reward:default:3','gold:10000,item:Event_BestFriend_Box:2','test')");
    exec("INSERT INTO gameplay_setting VALUES ('best_friend_stack_reward:default:10','gold:50000','test')");

    // Unmet tier (10 > 5) must be rejected
    byte[] claimTier10 = new PacketWriter().bytes(wide("default")).u32(10).toByteArray();
    expect(alice, P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimTier10, false);

    // Claim tier 1 succeeds
    Map<String, Object> claimed1 = expect(alice, P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimTier1, true);
    check(((Number) claimed1.get("RewardStackCount")).intValue() == 1, "RewardStackCount mismatch for tier 1");
    check(scalarLong("SELECT gold FROM game_character WHERE id=101") == 6000L, "tier 1 gold not settled");
    check(dao.loadEventProgress(101, "friendship_points") == 100, "tier 1 points not settled");

    // Duplicate claim of tier 1 must be rejected without double-granting
    expect(alice, P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimTier1, false);
    check(scalarLong("SELECT gold FROM game_character WHERE id=101") == 6000L, "duplicate claim granted gold");

    // Claim tier 3 via FriendRequests.apply directly to verify stock sync keys as well
    byte[] claimTier3 = new PacketWriter().bytes(wide("default")).u32(3).toByteArray();
    Map<String, Object> directReply = new HashMap<>();
    FriendRequests.apply(
        dao, 101, alice, new Packet(P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimTier3), directReply);
    check(((Number) directReply.get("RewardStackCount")).intValue() == 3, "tier 3 RewardStackCount mismatch");
    check(Boolean.TRUE.equals(directReply.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)), "missing gold sync key");
    check(directReply.get(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY) instanceof List<?> items && !items.isEmpty(),
        "missing items sync key");
    check(scalarLong("SELECT gold FROM game_character WHERE id=101") == 16000L, "tier 3 gold not settled");
    check(scalarLong("SELECT stack_count FROM character_inventory WHERE character_id=101 AND item_id='Event_BestFriend_Box'") == 2L,
        "tier 3 inventory item not granted");

    // 6. Query RequestBestFriendStackEventInfo (0x9BEC) again: RewardStackList == [1, 3]
    verifyStackInfo(alice, "default", 5, List.of(1, 3));

    // 7. Configured p12_event_config eventId advances on best-friend gift
    P12EventConfigStore.configureWindow(dao, "best_friend_stack:BF_SPRING", true, 0L, 0L);
    expect(bob, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY, true);
    verifyStackInfo(bob, "BF_SPRING", 1, List.of());
  }

  private void testAccountLevelAntiAbuseAndLegacyCompat() throws Exception {
    // Case 3: Same-account alt character sees claimed tiers and cannot double-claim tier 1
    verifyStackInfo(aliceAlt, "default", 5, List.of(1, 3));
    byte[] claimTier1 = new PacketWriter().bytes(wide("default")).u32(1).toByteArray();
    expect(aliceAlt, P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimTier1, false);
    check(scalarLong("SELECT gold FROM game_character WHERE id=104") == 1000L,
        "alt double-claim granted gold");
    check(dao.loadEventProgress(104, "friendship_points") == 0,
        "alt double-claim granted friendship_points");
    check(scalarLong("SELECT COUNT(*) FROM character_inventory WHERE character_id=104") == 0L,
        "alt double-claim granted items");

    // Case 1: Unbind and rebind with same-account alt character still hits daily send cap (5)
    long pendingBefore = accountProgress(ACCT_B, "best_friend_pending_acct:" + ACCT_A);
    long stackBefore = accountProgress(ACCT_A, "best_friend_stack:default");
    expect(alice, P12FriendMentorService.OP_CANCEL_BEST_FRIEND, EMPTY, true);
    expect(aliceAlt, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Bob", ACCT_B), true);
    expect(bob, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, bestResp(2, ACCT_A, "Alice"), true);
    expect(aliceAlt, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY, false);
    check(accountProgress(ACCT_B, "best_friend_pending_acct:" + ACCT_A) == pendingBefore,
        "alt rebind send mutated peer pending");
    check(accountProgress(ACCT_A, "best_friend_stack:default") == stackBefore,
        "alt rebind send mutated own stack");

    // Case 2: Unbind Bob and bind new target account Casey on same day still hits daily send cap
    expect(aliceAlt, P12FriendMentorService.OP_CANCEL_BEST_FRIEND, EMPTY, true);
    expect(aliceAlt, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Casey", ACCT_C), true);
    expect(casey, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, bestResp(2, ACCT_A, "Alice"), true);
    expect(aliceAlt, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY, false);
    check(accountProgress(ACCT_C, "best_friend_pending_acct:" + ACCT_A) == 0L,
        "target switch send mutated new target pending");

    // Case 4: Legacy p12_event_progress pending gift & claimed stack tier & gift count fallback
    exec("INSERT INTO gameplay_setting VALUES ('best_friend_stack_reward:LEGACY_EVT:1','gold:3000','test')");
    exec("INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at) VALUES "
        + "(103,'best_friend_gifts_acct',7,1700000000000),"
        + "(103,'best_friend_pending_acct:" + ACCT_A + "',1,1700000000000),"
        + "(103,'best_friend_stack:LEGACY_EVT',2,1700000000000),"
        + "(103,'best_friend_stack_claimed:LEGACY_EVT:1',1,1700000000000)");
    try (Connection conn = db.open()) {
      var aliceSnap = FriendQueries.findBestFriendSnapshot(conn, ACCT_A).orElseThrow();
      check(aliceSnap.giftCount() == 5,
          "expected account-level giftCount=5 for ACCT_A, got " + aliceSnap.giftCount());
      var caseyLegacySnap = FriendQueries.findBestFriendSnapshot(conn, ACCT_C).orElseThrow();
      check(caseyLegacySnap.giftCount() == 7,
          "expected legacy fallback giftCount=7 for ACCT_C, got " + caseyLegacySnap.giftCount());
    }
    expect(casey, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("Alice"), true);
    check(dao.loadEventProgress(103, "best_friend_pending_acct:" + ACCT_A) == 0,
        "legacy pending gift not consumed");
    try (Connection conn = db.open()) {
      var caseyAcctSnap = FriendQueries.findBestFriendSnapshot(conn, ACCT_C).orElseThrow();
      check(caseyAcctSnap.giftCount() == 1,
          "expected account-level giftCount=1 for ACCT_C after receive, got " + caseyAcctSnap.giftCount());
    }
    verifyStackInfo(casey, "LEGACY_EVT", 2, List.of(1));
    byte[] claimLegacyTier1 = new PacketWriter().bytes(wide("LEGACY_EVT")).u32(1).toByteArray();
    expect(casey, P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimLegacyTier1, false);
    check(scalarLong("SELECT gold FROM game_character WHERE id=103") == 1000L,
        "legacy claimed tier granted duplicate gold");
  }

  private void verifyStackInfo(Session session, String eventId, int expectedCount, List<Integer> expectedTiers) {
    byte[] payload = raw(session, P12FriendMentorService.OP_BEST_STACK_INFO, wide(eventId));
    SocialBody reader = new SocialBody(new Packet(0x6E88, payload));
    check(reader.number() == 0, "stack info Result != 0");
    check(reader.number() == expectedCount, "BestFriendStackCount mismatch for " + eventId);
    check(reader.u16() == 17465 && reader.u16() == 14652, "RewardStackList array header mismatch");
    int count = reader.number();
    check(count == expectedTiers.size(), "RewardStackList size mismatch: " + count + " vs " + expectedTiers);
    for (int expectedTier : expectedTiers) {
      check(reader.number() == expectedTier, "RewardStackList tier element mismatch");
    }
    reader.done();
  }

  private void run() throws Exception {
    testFriendDailyLimitAndCanSend();
    testBestFriendDailyLimitAndStackClosure();
    testAccountLevelAntiAbuseAndLegacyCompat();
    P12WaveRouter.flushBatchEngine(db);
    check(P12WaveRouter.batchEngineFor(db).errors() == 0, "unexpected SQL error");
    System.out.println("{\"assertions\":" + checks.get() + ",\"result\":\"PASS\"}");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("friend-gift-stack-");
    Path dbPath = dir.resolve("synthetic.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        new FriendGiftAndStackRegression(db).run();
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }
}
