/* 【模块职责】加固验证挚友堆叠计数与档位领奖键归属账号级锚点，阻断同账号小号、删角及并发重领漏洞。
 * 【上游入口与下游输出】创建隔离临时 SQLite WAL 库，经 P12WaveRouter 驱动 FriendRequests 与 FriendLedger，校验线协议与账本。
 * 【线程模型与不变量】32 线程并发争抢同一档位精确仅 1 次成功；不触碰生产库，任何断言失败抛出 AssertionError。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 FriendRequests 或 FriendLedger 挚友堆叠逻辑后运行本类 main。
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

public final class L142BestFriendStackHardeningTest {
  private static final long ACCT_ALICE = 4294967353L;
  private static final long ACCT_BOB = 4294967371L;
  private static final byte[] EMPTY = new byte[0];

  private final AtomicInteger checks = new AtomicInteger();
  private final Database db;
  private final Session aliceMain = actor(101, ACCT_ALICE, "Alice");
  private final Session aliceAlt = actor(105, ACCT_ALICE, "Alice");
  private final Session aliceThird = actor(106, ACCT_ALICE, "Alice");
  private final Session bobMain = actor(102, ACCT_BOB, "Bob");

  private L142BestFriendStackHardeningTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting ("
          + "key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute("INSERT INTO gameplay_setting VALUES "
          + "('best_friend_stack_reward:default:1','gold:5000,points:100','test'),"
          + "('best_friend_stack_reward:default:2','gold:7000','test'),"
          + "('best_friend_stack_reward:default:3','gold:10000','test'),"
          + "('best_friend_stack_reward:default:4','gold:12000','test')");
      st.execute("INSERT INTO account(id,login) VALUES "
          + "(" + ACCT_ALICE + ",'Alice'),(" + ACCT_BOB + ",'Bob')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,gold) VALUES "
          + "(101," + ACCT_ALICE + ",0,'AliceChar',50,1000),"
          + "(105," + ACCT_ALICE + ",1,'AliceAlt',40,1000),"
          + "(106," + ACCT_ALICE + ",2,'AliceThird',35,1000),"
          + "(102," + ACCT_BOB + ",0,'BobChar',45,1000)");
    }
  }

  private static Session actor(int charId, long accountId, String login) {
    Session session = new Session("l142-bf-stack-" + charId, null, null);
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
      check(rs.next(), "查询未返回任何行: " + sql);
      return rs.getLong(1);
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
    check(handled && frames.size() == 1, "预期 1 条应答包: 0x" + Integer.toHexString(opcode));
    return frames.getFirst().body();
  }

  private boolean sendAndDecodeAccepted(Session session, int opcode, byte[] body) {
    byte[] bytes = raw(session, opcode, body);
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), bytes);
    Object result = decoded.get("Result");
    return result instanceof Boolean flag ? flag : ((Number) result).intValue() == 0;
  }

  private void expectResult(Session session, int opcode, byte[] body, boolean expected) {
    boolean accepted = sendAndDecodeAccepted(session, opcode, body);
    check(accepted == expected, "0x" + Integer.toHexString(opcode) + " 结果不符，期望=" + expected);
  }

  private static byte[] wide(String text) {
    return RoleListBuilder.wstr(text);
  }

  private static byte[] claimPayload(String eventId, int tier) {
    return new PacketWriter().bytes(wide(eventId)).u32(tier).toByteArray();
  }

  private void verifyStackInfo(
      Session session, String eventId, int expectedCount, List<Integer> expectedTiers) {
    byte[] payload = raw(session, P12FriendMentorService.OP_BEST_STACK_INFO, wide(eventId));
    SocialBody reader = new SocialBody(new Packet(0x6E88, payload));
    check(reader.number() == 0, "查询堆叠状态 Result 必须为 0");
    check(reader.number() == expectedCount, "BestFriendStackCount 不符，期望=" + expectedCount);
    check(reader.u16() == 17465 && reader.u16() == 14652, "RewardStackList 数组头不符");
    int count = reader.number();
    check(count == expectedTiers.size(), "RewardStackList 长度不符: " + count + " vs " + expectedTiers);
    for (int expectedTier : expectedTiers) {
      check(reader.number() == expectedTier, "RewardStackList 档位元素不符，期望=" + expectedTier);
    }
    reader.done();
  }

  private void seedBestFriendAndStack() {
    byte[] addBest = new PacketWriter().bytes(wide("Bob")).u64(ACCT_BOB).toByteArray();
    byte[] acceptBest = new PacketWriter().u32(2).u64(ACCT_ALICE).bytes(wide("Alice")).toByteArray();
    expectResult(aliceMain, P12FriendMentorService.OP_ADD_BEST_FRIEND, addBest, true);
    expectResult(bobMain, P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND, acceptBest, true);
    for (int i = 0; i < 5; i++) {
      expectResult(aliceMain, P12FriendMentorService.OP_SEND_BEST_PRESENT, EMPTY, true);
    }
  }

  private void testMainAndAltDuplicateClaimBlocked() throws Exception {
    verifyStackInfo(aliceMain, "default", 5, List.of());
    verifyStackInfo(aliceAlt, "default", 5, List.of());

    // 主号 AliceChar(101) 领取 default:1 成功，金币 1000 -> 6000
    expectResult(aliceMain, P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimPayload("default", 1), true);
    check(scalarLong("SELECT gold FROM game_character WHERE id=101") == 6000L, "主号领取 default:1 金币未到账");

    // 小号 AliceAlt(105) 查看状态应与主号一致，重复领取 default:1 必须 100% 被拒绝且金币不变
    verifyStackInfo(aliceAlt, "default", 5, List.of(1));
    expectResult(aliceAlt, P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimPayload("default", 1), false);
    check(scalarLong("SELECT gold FROM game_character WHERE id=105") == 1000L, "小号重复领取 default:1 导致金币异常增加");
  }

  private void testLegacySingleCharacterClaimCompatibility() throws Exception {
    // 模拟历史旧数据：仅在小号旧角色键写入 default:2 已领，无账号规范键
    exec("INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at) "
        + "VALUES (105,'best_friend_stack_claimed:default:2',1,1700000000000)");
    verifyStackInfo(aliceMain, "default", 5, List.of(1, 2));
    verifyStackInfo(aliceAlt, "default", 5, List.of(1, 2));
    expectResult(aliceMain, P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimPayload("default", 2), false);
    expectResult(aliceAlt, P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimPayload("default", 2), false);
    check(scalarLong("SELECT gold FROM game_character WHERE id=101") == 6000L, "历史已领档位被主号重复发放");
    check(scalarLong("SELECT gold FROM game_character WHERE id=105") == 1000L, "历史已领档位被小号重复发放");
  }

  private void testConcurrent32ThreadsCrossCharacterClaim() throws Exception {
    int threads = 32;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger successCount = new AtomicInteger();
    AtomicInteger rejectCount = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>(threads);
      for (int i = 0; i < threads; i++) {
        Session racer = (i % 2 == 0) ? aliceMain : aliceAlt;
        futures.add(pool.submit(() -> {
          ready.countDown();
          try {
            start.await();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("并发起跑被中断", interrupted);
          }
          boolean ok = sendAndDecodeAccepted(
              racer, P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimPayload("default", 4));
          if (ok) {
            successCount.incrementAndGet();
          } else {
            rejectCount.incrementAndGet();
          }
        }));
      }
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
    check(successCount.get() == 1, "32 线程并发争抢 default:4 必须精确仅 1 次成功，实际=" + successCount.get());
    check(rejectCount.get() == 31, "32 线程并发争抢 default:4 其余 31 次必须被拒绝，实际=" + rejectCount.get());
    long totalGold = scalarLong("SELECT SUM(gold) FROM game_character WHERE id IN (101,105)");
    check(totalGold == 19000L, "并发领奖后双角色总金币应为 6000+1000+12000=19000，实际=" + totalGold);
  }

  private void testDeleteMainCharacterDoesNotResetEligibility() throws Exception {
    // 软删除主号 AliceChar(101)
    exec("UPDATE game_character SET delete_at=1700000001000 WHERE id=101");
    verifyStackInfo(aliceAlt, "default", 5, List.of(1, 2, 4));
    expectResult(aliceAlt, P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimPayload("default", 1), false);
    expectResult(aliceAlt, P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimPayload("default", 4), false);

    // 小号仍可正常领取未领档位 default:3，金币发放到当前在线小号 105
    long altGoldBefore = scalarLong("SELECT gold FROM game_character WHERE id=105");
    expectResult(aliceAlt, P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimPayload("default", 3), true);
    check(scalarLong("SELECT gold FROM game_character WHERE id=105") == altGoldBefore + 10000L,
        "软删主号后小号领取未领档位 default:3 失败");

    // 硬删除主号 AliceChar(101)，切换第三个同账号角色 AliceThird(106) 仍受账号级已领记录约束
    exec("DELETE FROM game_character WHERE id=101");
    verifyStackInfo(aliceThird, "default", 5, List.of(1, 2, 3, 4));
    expectResult(aliceThird, P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimPayload("default", 1), false);
    expectResult(aliceThird, P12FriendMentorService.OP_BEST_STACK_COMPLETE, claimPayload("default", 3), false);
    check(scalarLong("SELECT gold FROM game_character WHERE id=106") == 1000L,
        "硬删主号后第三角色重复领奖导致金币异常增加");
  }

  private void run() throws Exception {
    seedBestFriendAndStack();
    testMainAndAltDuplicateClaimBlocked();
    testLegacySingleCharacterClaimCompatibility();
    testConcurrent32ThreadsCrossCharacterClaim();
    testDeleteMainCharacterDoesNotResetEligibility();
    P12WaveRouter.flushBatchEngine(db);
    check(P12WaveRouter.batchEngineFor(db).errors() == 0, "批写引擎存在未预期 SQL 错误");
    System.out.println("{\"test\":\"L142BestFriendStackHardeningTest\",\"assertions\":"
        + checks.get() + ",\"result\":\"PASS\"}");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l142-bf-stack-");
    Path dbPath = dir.resolve("hardening.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        new L142BestFriendStackHardeningTest(db).run();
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
