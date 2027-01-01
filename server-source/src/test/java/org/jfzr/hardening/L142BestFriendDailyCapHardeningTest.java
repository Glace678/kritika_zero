/* 【模块职责】加固验证挚友每日送礼/收礼配额与待领队列收敛至账号级作用域，阻断小号解绑重绑与并发超发。
 * 【上游入口与下游输出】创建隔离临时 SQLite WAL 库，经 P12WaveRouter 驱动 FriendRequests 与 FriendLedger，校验线协议与账本。
 * 【线程模型与不变量】32 线程并发压测单日送礼与收礼严格不超过 5 次；兼容历史待领键且不触碰生产库，失败即抛 AssertionError。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 FriendLedger 挚友每日上限或待领队列逻辑后运行本类 main。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class L142BestFriendDailyCapHardeningTest {
  private static final int CONCURRENCY = 32;
  private static final long ACCT_A = 81001L;
  private static final long ACCT_B = 81002L;
  private static final long ACCT_C = 81003L;
  private static final long ACCT_D = 81004L;
  private static final long ACCT_E = 81005L;
  private static final long ACCT_F = 81006L;
  private static final byte[] EMPTY = new byte[0];

  private final AtomicInteger checks = new AtomicInteger();
  private final Database db;
  private final P12WaveStateDao dao;

  // Scenario 1 (POC 2): A1/A2 <-> B1/B2, plus C1 to test B2 recv daily cap
  private final Session a1 = actor(101, ACCT_A, "AcctA");
  private final Session a2 = actor(102, ACCT_A, "AcctA");
  private final Session b1 = actor(201, ACCT_B, "AcctB");
  private final Session b2 = actor(202, ACCT_B, "AcctB");
  private final Session c1 = actor(301, ACCT_C, "AcctC");

  // Scenario 2 (Pending compatibility): D1/D2 <-> E1/E2
  private final Session d1 = actor(401, ACCT_D, "AcctD");
  private final Session d2 = actor(402, ACCT_D, "AcctD");
  private final Session e1 = actor(501, ACCT_E, "AcctE");
  private final Session e2 = actor(502, ACCT_E, "AcctE");

  // Scenario 3 (32-thread concurrency): F1/F2 <-> C2 (C1 is used in scenario 1; give F/G dedicated pair)
  private static final long ACCT_G = 81007L;
  private final Session f1 = actor(601, ACCT_F, "AcctF");
  private final Session f2 = actor(602, ACCT_F, "AcctF");
  private final Session g1 = actor(701, ACCT_G, "AcctG");
  private final Session g2 = actor(702, ACCT_G, "AcctG");

  private L142BestFriendDailyCapHardeningTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting ("
          + "key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute("INSERT INTO gameplay_setting VALUES "
          + "('best_friend_present_reward','gold:1000','test')");
      st.execute("INSERT INTO account(id,login) VALUES "
          + "(" + ACCT_A + ",'AcctA'),"
          + "(" + ACCT_B + ",'AcctB'),"
          + "(" + ACCT_C + ",'AcctC'),"
          + "(" + ACCT_D + ",'AcctD'),"
          + "(" + ACCT_E + ",'AcctE'),"
          + "(" + ACCT_F + ",'AcctF'),"
          + "(" + ACCT_G + ",'AcctG')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,gold) VALUES "
          + "(101," + ACCT_A + ",0,'CharA1',50,1000),"
          + "(102," + ACCT_A + ",1,'CharA2',45,1000),"
          + "(201," + ACCT_B + ",0,'CharB1',50,1000),"
          + "(202," + ACCT_B + ",1,'CharB2',45,1000),"
          + "(301," + ACCT_C + ",0,'CharC1',50,1000),"
          + "(401," + ACCT_D + ",0,'CharD1',50,1000),"
          + "(402," + ACCT_D + ",1,'CharD2',45,1000),"
          + "(501," + ACCT_E + ",0,'CharE1',50,1000),"
          + "(502," + ACCT_E + ",1,'CharE2',45,1000),"
          + "(601," + ACCT_F + ",0,'CharF1',50,1000),"
          + "(602," + ACCT_F + ",1,'CharF2',45,1000),"
          + "(701," + ACCT_G + ",0,'CharG1',50,1000),"
          + "(702," + ACCT_G + ",1,'CharG2',45,1000)");
    }
    this.dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  private static Session actor(int charId, long accountId, String login) {
    Session session = new Session("l142-bf-cap-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.account(login);
    session.playerSerial(charId + 3000);
    return session;
  }

  private static String utcDay() {
    return LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.BASIC_ISO_DATE);
  }

  private static byte[] wide(String text) {
    return RoleListBuilder.wstr(text);
  }

  private static byte[] addBestPayload(String targetLogin, long targetAccountId) {
    return new PacketWriter().bytes(wide(targetLogin)).u64(targetAccountId).toByteArray();
  }

  private static byte[] acceptBestPayload(long peerAccountId, String peerLogin) {
    return new PacketWriter().u32(2).u64(peerAccountId).bytes(wide(peerLogin)).toByteArray();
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
      check(rs.next(), "查询未返回任何行: " + sql);
      return rs.getLong(1);
    }
  }

  private void exec(String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private boolean sendAndDecodeAccepted(Session session, int opcode, byte[] body) {
    List<Packet> frames = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), frames::add);
    check(handled && frames.size() == 1, "预期 1 条应答包: 0x" + Integer.toHexString(opcode));
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), frames.getFirst().body());
    Object result = decoded.get("Result");
    return result instanceof Boolean flag ? flag : ((Number) result).intValue() == 0;
  }

  private void expectResult(Session session, int opcode, byte[] body, boolean expected) {
    boolean accepted = sendAndDecodeAccepted(session, opcode, body);
    check(accepted == expected, "0x" + Integer.toHexString(opcode) + " 结果不符，期望=" + expected);
  }

  private void bindBestFriends(Session sender, Session receiver) {
    expectResult(
        sender,
        P12FriendMentorService.OP_ADD_BEST_FRIEND,
        addBestPayload(receiver.account(), receiver.accountId()),
        true);
    expectResult(
        receiver,
        P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND,
        acceptBestPayload(sender.accountId(), sender.account()),
        true);
  }

  private void testAltUnbindRebindBlockedForSendAndRecv() throws Exception {
    String day = utcDay();
    bindBestFriends(a1, b1);

    // Round 1: A1 -> B1 sends 5 and B1 receives 5
    for (int i = 0; i < 5; i++) {
      expectResult(a1, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY, true);
    }
    expectResult(a1, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY, false);
    for (int i = 0; i < 5; i++) {
      expectResult(b1, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("AcctA"), true);
    }
    expectResult(b1, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("AcctA"), false);

    check(dao.loadEventProgress(0, "best_sent_day_acct:" + ACCT_A + ":" + day + ":" + ACCT_B) == 5,
        "账号级送礼日计数未收敛到 5");
    check(dao.loadEventProgress(0, "best_recv_day_acct:" + ACCT_B + ":" + day) == 5,
        "账号级收礼日计数未收敛到 5");
    check(dao.loadEventProgress(0, "best_friend_stack_acct:" + ACCT_A + ":default") == 5,
        "AcctA 堆叠层数应为 5");
    check(dao.loadEventProgress(0, "best_friend_stack_acct:" + ACCT_B + ":default") == 5,
        "AcctB 堆叠层数应为 5");
    check(scalarLong("SELECT SUM(gold) FROM game_character WHERE account_id=" + ACCT_B) == 7000L,
        "AcctB 5 次收礼后总金币应为 2000+5000=7000");

    // Cancel A1 <-> B1 and rebind using alts A2 <-> B2
    expectResult(a1, P12FriendMentorService.OP_CANCEL_BEST_FRIEND, EMPTY, true);
    bindBestFriends(a2, b2);

    // Round 2 send by A2 must be rejected immediately (daily_present_send_limit)
    expectResult(a2, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY, false);
    check(dao.loadEventProgress(0, "best_sent_day_acct:" + ACCT_A + ":" + day + ":" + ACCT_B) == 5,
        "小号重绑后送礼日计数发生异常增长");
    check(dao.loadEventProgress(0, "best_friend_pending_acct:" + ACCT_B + ":" + ACCT_A) == 0,
        "被拒绝的小号送礼污染了账号级待领队列");
    check(dao.loadEventProgress(0, "best_friend_stack_acct:" + ACCT_A + ":default") == 5,
        "被拒绝的小号送礼导致 AcctA 堆叠层数增长");
    check(scalarLong("SELECT SUM(gold) FROM game_character WHERE account_id=" + ACCT_B) == 7000L,
        "被拒绝的小号送礼导致 AcctB 金币变化");

    // Verify B2 daily receive cap also holds after rebinding to another friend C1
    expectResult(a2, P12FriendMentorService.OP_CANCEL_BEST_FRIEND, EMPTY, true);
    bindBestFriends(c1, b2);
    expectResult(c1, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY, true);
    expectResult(b2, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("AcctC"), false);
    check(dao.loadEventProgress(0, "best_recv_day_acct:" + ACCT_B + ":" + day) == 5,
        "小号重绑后收礼日计数发生异常增长");
    check(dao.loadEventProgress(0, "best_friend_pending_acct:" + ACCT_B + ":" + ACCT_C) == 1,
        "收礼超限回滚后待领队列不应被错误扣减");
    check(dao.loadEventProgress(0, "best_friend_stack_acct:" + ACCT_B + ":default") == 5,
        "被拒绝的小号收礼导致 AcctB 堆叠层数增长");
    check(scalarLong("SELECT SUM(gold) FROM game_character WHERE account_id=" + ACCT_B) == 7000L,
        "被拒绝的小号收礼导致 AcctB 金币超发");
  }

  private void testPendingGiftCrossAltRebindAndLegacyCompat() throws Exception {
    bindBestFriends(d1, e1);

    // D1 sends 2 gifts to E1
    expectResult(d1, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY, true);
    expectResult(d1, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY, true);
    check(dao.loadEventProgress(0, "best_friend_pending_acct:" + ACCT_E + ":" + ACCT_D) == 2,
        "账号级待领队列应为 2");
    check(dao.loadEventProgress(501, "best_friend_pending_acct:" + ACCT_D) == 2,
        "兼容镜像待领队列应为 2");

    // 1. Before unbind: E2 (alt of E) claims 1st gift cleanly
    expectResult(e2, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("AcctD"), true);
    check(scalarLong("SELECT gold FROM game_character WHERE id=502") == 2000L,
        "解绑前小号 E2 领取礼物金币未到账");

    // 2. Unbind D1 <-> E1 and rebind D2 <-> E2: E2 claims 2nd unclaimed gift sent by D1
    expectResult(d1, P12FriendMentorService.OP_CANCEL_BEST_FRIEND, EMPTY, true);
    bindBestFriends(d2, e2);
    expectResult(e2, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("AcctD"), true);
    check(scalarLong("SELECT gold FROM game_character WHERE id=502") == 3000L,
        "解绑重绑后小号 E2 领取未领礼物失败");
    // Must not allow double-claim via stale legacy mirror
    expectResult(e2, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("AcctD"), false);
    check(dao.loadEventProgress(0, "best_friend_pending_acct:" + ACCT_E + ":" + ACCT_D) == 0,
        "账号级待领队列应归零");
    check(dao.loadEventProgress(501, "best_friend_pending_acct:" + ACCT_D) == 0,
        "镜像历史待领队列应同步归零");

    // 3. Hot-upgrade fallback: legacy character-scoped best_friend_pending_acct:<peerAccountId> on E1
    exec("INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at) "
        + "VALUES (501,'best_friend_pending_acct:" + ACCT_D + "',1,1700000000000) "
        + "ON CONFLICT(character_id,event_key) DO UPDATE SET progress_value=1");
    expectResult(e2, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("AcctD"), true);
    expectResult(e2, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("AcctD"), false);
    check(scalarLong("SELECT gold FROM game_character WHERE id=502") == 4000L,
        "历史 best_friend_pending_acct 回退领取失败");

    // 4. Hot-upgrade fallback: oldest legacy key best_friend_pending:<peerAnchor> on E2
    exec("INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at) "
        + "VALUES (502,'best_friend_pending:402',1,1700000000000)");
    expectResult(e2, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("AcctD"), true);
    expectResult(e2, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("AcctD"), false);
    check(scalarLong("SELECT gold FROM game_character WHERE id=502") == 5000L,
        "历史 best_friend_pending:<peerAnchor> 回退领取失败");
  }

  private void testConcurrent32ThreadsSendAndRecvCap() throws Exception {
    String day = utcDay();
    bindBestFriends(f1, g1);

    int sendSucceeded = runConcurrent32(f1, f2, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY);
    check(sendSucceeded == 5, "32 线程并发送礼成功次数必须精确为 5，实际=" + sendSucceeded);
    check(dao.loadEventProgress(0, "best_sent_day_acct:" + ACCT_F + ":" + day + ":" + ACCT_G) == 5,
        "并发送礼后账号级日计数必须为 5");
    check(dao.loadEventProgress(0, "best_friend_pending_acct:" + ACCT_G + ":" + ACCT_F) == 5,
        "并发送礼后账号级待领队列必须为 5");
    check(dao.loadEventProgress(0, "best_friend_stack_acct:" + ACCT_F + ":default") == 5,
        "并发送礼后 AcctF 堆叠层数必须为 5");

    int recvSucceeded = runConcurrent32(
        g1, g2, P12FriendMentorService.OP_RECV_BEST_PRESENT, wide("AcctF"));
    check(recvSucceeded == 5, "32 线程并发收礼成功次数必须精确为 5，实际=" + recvSucceeded);
    check(dao.loadEventProgress(0, "best_recv_day_acct:" + ACCT_G + ":" + day) == 5,
        "并发收礼后账号级日计数必须为 5");
    check(dao.loadEventProgress(0, "best_friend_pending_acct:" + ACCT_G + ":" + ACCT_F) == 0,
        "并发收礼后账号级待领队列必须归零");
    check(dao.loadEventProgress(701, "best_friend_pending_acct:" + ACCT_F) == 0,
        "并发收礼后镜像待领队列必须归零");
    check(dao.loadEventProgress(0, "best_friend_stack_acct:" + ACCT_G + ":default") == 5,
        "并发收礼后 AcctG 堆叠层数必须为 5");
    long totalGoldG = scalarLong("SELECT SUM(gold) FROM game_character WHERE account_id=" + ACCT_G);
    check(totalGoldG == 7000L, "并发收礼后 AcctG 总金币应为 2000+5000=7000，实际=" + totalGoldG);
  }

  private int runConcurrent32(Session primary, Session alt, int opcode, byte[] payload)
      throws Exception {
    CountDownLatch ready = new CountDownLatch(CONCURRENCY);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger succeeded = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
    try {
      List<Future<?>> futures = new ArrayList<>(CONCURRENCY);
      for (int i = 0; i < CONCURRENCY; i++) {
        Session racer = (i % 2 == 0) ? primary : alt;
        futures.add(pool.submit(() -> {
          ready.countDown();
          try {
            start.await();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("并发起跑被中断", interrupted);
          }
          if (sendAndDecodeAccepted(racer, opcode, payload)) {
            succeeded.incrementAndGet();
          }
        }));
      }
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
      return succeeded.get();
    } finally {
      pool.shutdownNow();
    }
  }

  private void run() throws Exception {
    testAltUnbindRebindBlockedForSendAndRecv();
    testPendingGiftCrossAltRebindAndLegacyCompat();
    testConcurrent32ThreadsSendAndRecvCap();
    P12WaveRouter.flushBatchEngine(db);
    check(P12WaveRouter.batchEngineFor(db).errors() == 0, "批写引擎存在未预期 SQL 错误");
    System.out.println("{\"test\":\"L142BestFriendDailyCapHardeningTest\",\"assertions\":"
        + checks.get() + ",\"result\":\"PASS\"}");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l142-bf-daily-cap-");
    Path dbPath = dir.resolve("hardening.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        new L142BestFriendDailyCapHardeningTest(db).run();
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
