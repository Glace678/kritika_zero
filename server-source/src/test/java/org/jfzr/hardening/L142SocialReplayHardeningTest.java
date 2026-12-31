/* 【模块职责】验证好友与挚友申请/同意在 32 线程并发重放、伪造同意、拉黑与上限下的幂等与推送收敛。
 * 【上游入口与下游输出】创建隔离临时 SQLite，调用 P12WaveRouter 并发分发并拦截 FriendPushBridge 实时推送。
 * 【线程模型与不变量】32 线程门闩同步压测单一 WAL 库；每条状态跃迁仅允许精确 1 次成功与 1 次对应推送。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 FriendLedger 或 FriendRequests 后运行本类 main 校验并发幂等。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
import org.jfzr.feature.P12SocialService.SocialPacketPusher;
import org.jfzr.feature.P12SocialService.SocialPresenceLookup;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.FriendPushBridge;

public final class L142SocialReplayHardeningTest {
  private static final int CONCURRENCY = 32;
  private static final long ACCT_ALICE = 7001L;
  private static final long ACCT_BOB = 7002L;
  private static final long ACCT_CASEY = 7003L;
  private static final long ACCT_DANA = 7004L;
  private static final byte[] EMPTY = new byte[0];

  private record PushedFrame(String scope, long targetId, int opcode, byte[] payload) {}

  private record ReplayOutcome(int succeeded, int rejected) {}

  private final AtomicInteger checks = new AtomicInteger();
  private final Database db;
  private final Session alice = actor(101, ACCT_ALICE, "Alice");
  private final Session bob = actor(102, ACCT_BOB, "Bob");
  private final Session casey = actor(103, ACCT_CASEY, "Casey");
  private final Session dana = actor(104, ACCT_DANA, "Dana");
  private final List<PushedFrame> pushed = new CopyOnWriteArrayList<>();

  private L142SocialReplayHardeningTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login) VALUES "
          + "(" + ACCT_ALICE + ",'Alice'),"
          + "(" + ACCT_BOB + ",'Bob'),"
          + "(" + ACCT_CASEY + ",'Casey'),"
          + "(" + ACCT_DANA + ",'Dana')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES "
          + "(101," + ACCT_ALICE + ",0,'Wind',50),"
          + "(102," + ACCT_BOB + ",0,'Snow',48),"
          + "(103," + ACCT_CASEY + ",0,'Rain',52),"
          + "(104," + ACCT_DANA + ",0,'Mist',45)");
    }
    installStubCallbacks();
  }

  private void installStubCallbacks() {
    P12SocialService.setSocialPresenceLookup(new SocialPresenceLookup() {
      @Override
      public Optional<OnlineCharacterPresence> findOnlineCharacter(int characterId) {
        return Optional.empty();
      }

      @Override
      public boolean isAccountOnline(long accountId) {
        return false;
      }
    });
    P12SocialService.setSocialPacketPusher(new SocialPacketPusher() {
      @Override
      public void pushToCharacter(int characterId, int opcode, byte[] payload) {
        pushed.add(new PushedFrame("char", characterId, opcode, payload));
      }

      @Override
      public void pushToAccount(long accountId, int opcode, byte[] payload) {
        pushed.add(new PushedFrame("acct", accountId, opcode, payload));
      }
    });
  }

  private static Session actor(int charId, long accountId, String login) {
    Session session = new Session("l142-replay-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.account(login);
    session.playerSerial(charId + 2000);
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

  private void exec(String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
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

  private boolean dispatchOnce(Session session, int opcode, byte[] body) {
    List<Packet> frames = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), frames::add);
    check(handled && frames.size() == 1, "expected 1 reply for 0x" + Integer.toHexString(opcode));
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), frames.getFirst().body());
    Object result = decoded.get("Result");
    return result instanceof Boolean flag ? flag : ((Number) result).intValue() == 0;
  }

  private ReplayOutcome replayConcurrent(Session session, int opcode, byte[] body) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
    CountDownLatch ready = new CountDownLatch(CONCURRENCY);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Boolean>> futures = new ArrayList<>(CONCURRENCY);
    try {
      for (int i = 0; i < CONCURRENCY; i++) {
        futures.add(pool.submit(() -> {
          ready.countDown();
          start.await();
          return dispatchOnce(session, opcode, body);
        }));
      }
      ready.await();
      start.countDown();
      int ok = 0;
      int fail = 0;
      for (Future<Boolean> future : futures) {
        if (future.get()) {
          ok++;
        } else {
          fail++;
        }
      }
      return new ReplayOutcome(ok, fail);
    } finally {
      pool.shutdownNow();
    }
  }

  private void testFriendConcurrentReplay() throws Exception {
    pushed.clear();
    ReplayOutcome addOutcome = replayConcurrent(
        alice, P12FriendMentorService.OP_ADD_FRIEND, pair("Snow", "Wind"));
    check(addOutcome.succeeded() == 1 && addOutcome.rejected() == CONCURRENCY - 1,
        "OP_ADD_FRIEND replay expected 1/31, got " + addOutcome);
    check(pushed.size() == 1
        && pushed.getFirst().opcode() == FriendPushBridge.OP_S2C_CHANGE_FRIEND_APPLY_INFO
        && pushed.getFirst().targetId() == 102L,
        "OP_ADD_FRIEND expected exactly 1 apply push to Bob, got " + pushed);
    check(scalarLong("SELECT COUNT(*) FROM p12_friend_relation "
        + "WHERE character_id=101 AND target_name='Snow' AND relation_type='FRIEND'") == 1L,
        "OP_ADD_FRIEND row count mismatch");

    pushed.clear();
    ReplayOutcome respOutcome = replayConcurrent(
        bob, P12FriendMentorService.OP_RESPONSE_ADD_FRIEND, friendResp(1, "Wind", "Snow"));
    check(respOutcome.succeeded() == 1 && respOutcome.rejected() == CONCURRENCY - 1,
        "OP_RESPONSE_ADD_FRIEND replay expected 1/31, got " + respOutcome);
    check(pushed.size() == 1
        && pushed.getFirst().opcode() == FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO
        && pushed.getFirst().targetId() == 101L,
        "OP_RESPONSE_ADD_FRIEND expected exactly 1 friend-info push to Alice, got " + pushed);
    check(scalarLong("SELECT COUNT(*) FROM p12_friend_relation "
        + "WHERE character_id=102 AND target_name='Wind' AND relation_type='FRIEND'") == 1L,
        "OP_RESPONSE_ADD_FRIEND row count mismatch");

    // Already mutual friends: duplicate apply must be rejected with zero pushes
    pushed.clear();
    check(!dispatchOnce(alice, P12FriendMentorService.OP_ADD_FRIEND, pair("Snow", "Wind")),
        "duplicate OP_ADD_FRIEND while already mutual friends must be rejected");
    check(pushed.isEmpty(), "rejected duplicate OP_ADD_FRIEND must not push");
  }

  private void testBestFriendConcurrentReplay() throws Exception {
    pushed.clear();
    ReplayOutcome addBest = replayConcurrent(
        alice, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Bob", ACCT_BOB));
    check(addBest.succeeded() == 1 && addBest.rejected() == CONCURRENCY - 1,
        "OP_ADD_BEST_FRIEND replay expected 1/31, got " + addBest);
    check(pushed.isEmpty(), "OP_ADD_BEST_FRIEND must not emit extra pushes");
    check(scalarLong("SELECT COUNT(*) FROM p12_best_friend_relation "
        + "WHERE character_id=101 AND target_login='Bob'") == 1L,
        "OP_ADD_BEST_FRIEND row count mismatch");

    pushed.clear();
    ReplayOutcome respBest = replayConcurrent(
        bob, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, bestResp(2, ACCT_ALICE, "Alice"));
    check(respBest.succeeded() == 1 && respBest.rejected() == CONCURRENCY - 1,
        "OP_RESP_ADD_BEST_FRIEND replay expected 1/31, got " + respBest);
    check(pushed.isEmpty(), "OP_RESP_ADD_BEST_FRIEND must not emit extra pushes");
    check(scalarLong("SELECT COUNT(*) FROM p12_best_friend_relation "
        + "WHERE character_id=102 AND target_login='Alice'") == 1L,
        "OP_RESP_ADD_BEST_FRIEND row count mismatch");

    // Already mutual best friends: duplicate apply must be rejected
    check(!dispatchOnce(alice, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Bob", ACCT_BOB)),
        "duplicate OP_ADD_BEST_FRIEND while already mutual best friends must be rejected");
  }

  private void testForgedAcceptsAndBlockedGuards() throws Exception {
    pushed.clear();
    for (int mode : new int[] {1, 2}) {
      check(!dispatchOnce(casey, P12FriendMentorService.OP_RESPONSE_ADD_FRIEND,
          friendResp(mode, "Snow", "Rain")),
          "forged OP_RESPONSE_ADD_FRIEND without pending invite must be rejected");
      check(!dispatchOnce(casey, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND,
          bestResp(mode, ACCT_BOB, "Bob")),
          "forged OP_RESP_ADD_BEST_FRIEND without pending invite must be rejected");
    }
    check(pushed.isEmpty(), "forged accepts must not emit pushes");
    check(scalarLong("SELECT COUNT(*) FROM p12_friend_relation WHERE character_id=103") == 0L,
        "forged friend accept persisted row");
    check(scalarLong("SELECT COUNT(*) FROM p12_best_friend_relation WHERE character_id=103") == 0L,
        "forged best friend accept persisted row");

    // Target blocks actor -> apply must be rejected with zero pushes
    check(dispatchOnce(dana, P12FriendMentorService.OP_ADD_BLOCKING, wide("Rain")),
        "Dana blocking Casey failed");
    pushed.clear();
    check(!dispatchOnce(casey, P12FriendMentorService.OP_ADD_FRIEND, pair("Mist", "Rain")),
        "OP_ADD_FRIEND against blocker must be rejected");
    check(!dispatchOnce(casey, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Dana", ACCT_DANA)),
        "OP_ADD_BEST_FRIEND against blocker must be rejected");
    check(pushed.isEmpty(), "blocked apply must not emit pushes");
    check(dispatchOnce(dana, P12FriendMentorService.OP_DELETE_BLOCKING, wide("Rain")),
        "Dana unblocking Casey failed");
  }

  private void testDeleteAndReapplyLifecycle() throws Exception {
    // Delete friend and re-establish cleanly
    pushed.clear();
    check(dispatchOnce(alice, P12FriendMentorService.OP_DELETE_FRIEND, pair("Snow", "Wind")),
        "OP_DELETE_FRIEND failed");
    pushed.clear();
    check(dispatchOnce(alice, P12FriendMentorService.OP_ADD_FRIEND, pair("Snow", "Wind")),
        "re-apply OP_ADD_FRIEND after delete failed");
    check(pushed.size() == 1
        && pushed.getFirst().opcode() == FriendPushBridge.OP_S2C_CHANGE_FRIEND_APPLY_INFO,
        "re-apply OP_ADD_FRIEND expected 1 apply push");
    pushed.clear();
    check(dispatchOnce(bob, P12FriendMentorService.OP_RESPONSE_ADD_FRIEND,
        friendResp(1, "Wind", "Snow")),
        "re-accept OP_RESPONSE_ADD_FRIEND after delete failed");
    check(pushed.size() == 1
        && pushed.getFirst().opcode() == FriendPushBridge.OP_S2C_CHANGE_FRIEND_INFO,
        "re-accept OP_RESPONSE_ADD_FRIEND expected 1 friend-info push");

    // Cancel best friend and re-establish cleanly
    check(dispatchOnce(alice, P12FriendMentorService.OP_CANCEL_BEST_FRIEND, EMPTY),
        "OP_CANCEL_BEST_FRIEND failed");
    check(dispatchOnce(alice, P12FriendMentorService.OP_ADD_BEST_FRIEND, target("Bob", ACCT_BOB)),
        "re-apply OP_ADD_BEST_FRIEND after cancel failed");
    check(dispatchOnce(bob, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND,
        bestResp(2, ACCT_ALICE, "Alice")),
        "re-accept OP_RESP_ADD_BEST_FRIEND after cancel failed");
  }

  private void testConcurrentQuotaEnforcement() throws Exception {
    // 1. Best friend hard limit (1) under concurrent applies to two different targets
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
    CountDownLatch ready = new CountDownLatch(CONCURRENCY);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Boolean>> bestFutures = new ArrayList<>(CONCURRENCY);
    try {
      for (int i = 0; i < CONCURRENCY; i++) {
        boolean toBob = (i % 2) == 0;
        byte[] payload = toBob ? target("Bob", ACCT_BOB) : target("Dana", ACCT_DANA);
        bestFutures.add(pool.submit(() -> {
          ready.countDown();
          start.await();
          return dispatchOnce(casey, P12FriendMentorService.OP_ADD_BEST_FRIEND, payload);
        }));
      }
      ready.await();
      start.countDown();
      int ok = 0;
      for (Future<Boolean> future : bestFutures) {
        if (future.get()) {
          ok++;
        }
      }
      check(ok == 1, "concurrent best-friend quota race expected 1 success, got " + ok);
      check(scalarLong("SELECT COUNT(*) FROM p12_best_friend_relation WHERE character_id=103") == 1L,
          "best-friend quota exceeded MAX_BEST_FRIENDS");
    } finally {
      pool.shutdownNow();
    }

    // 2. Friend hard limit (100): seed 99 synthetic friends for Casey, then race 2 new targets
    for (int i = 0; i < 99; i++) {
      exec("INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
          + "VALUES(103,'NpcFriend_" + i + "','FRIEND','',1000)");
    }
    ExecutorService friendPool = Executors.newFixedThreadPool(CONCURRENCY);
    CountDownLatch friendReady = new CountDownLatch(CONCURRENCY);
    CountDownLatch friendStart = new CountDownLatch(1);
    List<Future<Boolean>> friendFutures = new ArrayList<>(CONCURRENCY);
    try {
      for (int i = 0; i < CONCURRENCY; i++) {
        boolean toAlice = (i % 2) == 0;
        byte[] payload = toAlice ? pair("Wind", "Rain") : pair("Mist", "Rain");
        friendFutures.add(friendPool.submit(() -> {
          friendReady.countDown();
          friendStart.await();
          return dispatchOnce(casey, P12FriendMentorService.OP_ADD_FRIEND, payload);
        }));
      }
      friendReady.await();
      friendStart.countDown();
      int ok = 0;
      for (Future<Boolean> future : friendFutures) {
        if (future.get()) {
          ok++;
        }
      }
      check(ok == 1, "concurrent friend quota race expected 1 success at 99/100, got " + ok);
      check(scalarLong("SELECT COUNT(*) FROM p12_friend_relation "
          + "WHERE character_id=103 AND relation_type='FRIEND'") == 100L,
          "friend quota exceeded MAX_FRIENDS");
    } finally {
      friendPool.shutdownNow();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l142-social-replay-");
    Database db = new Database(dir.resolve("synthetic.db").toString());
    try {
      L142SocialReplayHardeningTest test = new L142SocialReplayHardeningTest(db);
      test.testFriendConcurrentReplay();
      test.testBestFriendConcurrentReplay();
      test.testForgedAcceptsAndBlockedGuards();
      test.testDeleteAndReapplyLifecycle();
      test.testConcurrentQuotaEnforcement();
      System.out.println("PASS: L142SocialReplayHardeningTest assertions=" + test.checks.get());
    } finally {
      P12SocialService.setSocialPresenceLookup(null);
      P12SocialService.setSocialPacketPusher(null);
      P12WaveRouter.shutdownBatchEngine(db);
      Files.walk(dir)
          .sorted((a, b) -> b.compareTo(a))
          .forEach(p -> {
            try {
              Files.deleteIfExists(p);
            } catch (Exception ignored) {
              // Best-effort temp directory cleanup after test completion.
            }
          });
    }
  }
}
