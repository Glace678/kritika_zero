/* 【模块职责】回归验证 P12EconomyService 竞猜选项边界、负哨兵防线、零赢家退款置顶、数组下注封包与写事务内封盘时钟。
 * 【上游入口与下游输出】在隔离临时 SQLite 上经 P12WaveRouter 分发 0x30A2/0xAB57 封包并校验钱包、注单与奖池账务。
 * 【线程模型与不变量】主线程顺序验证四项契约，封盘排队场景使用独立工作线程复现写锁阻塞跨越 close_at。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 java -ea org.jfzr.feature.P12BettingValidationAndClaimRegression 运行。
 */

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class P12BettingValidationAndClaimRegression {
  private static int assertions;

  private P12BettingValidationAndClaimRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("P12BettingValidationAndClaimRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("p12-bet-reg-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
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

  private static long goldOf(Database db, int charId) throws Exception {
    return queryLong(db, "SELECT gold FROM game_character WHERE id = ?", charId);
  }

  private static Map<String, Object> dispatch(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    if (sink.isEmpty()) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static int resultCode(Map<String, Object> reply) {
    return ((Number) reply.get("Result")).intValue();
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "INSERT INTO account VALUES(1,'Alice',5000,0),(2,'Bob',5000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'Alice',100000,1000,NULL,''),"
        + "(102,2,'Bob',100000,1000,NULL,'')");
  }

  private static void verifyOptionBoundsAndSentinelGuard(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    P12EconomyService.openBettingRound(dao, 501, System.currentTimeMillis() + 60_000L, 500);
    long goldBefore = goldOf(db, 101);

    // 负数与越界选项必须返回 Result=1 且零扣款零落表
    int[] invalidOptions = {-1, -42, 64, 999999};
    for (int option : invalidOptions) {
      byte[] body = new PacketWriter().u32(option).u32(1000).toByteArray();
      Map<String, Object> reply = dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, body);
      check(resultCode(reply) == 1, "非法选项 " + option + " 下注被拒绝");
    }
    check(goldOf(db, 101) == goldBefore, "非法选项下注不扣金币");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 501") == 0L,
        "非法选项下注零落表");

    // 边界合法选项 0 与 63 允许正常下注
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(0).u32(200).toByteArray())) == 0, "边界选项 0 允许下注");
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(63).u32(300).toByteArray())) == 0, "边界选项 63 允许下注");

    // 开奖拒绝负数与越界 winningOption
    boolean rejectedNeg = false;
    try {
      P12EconomyService.settleBettingRound(dao, 501, -1, "BadNeg");
    } catch (BusinessRejectionException expected) {
      rejectedNeg = true;
    }
    check(rejectedNeg, "settleBettingRound 拒绝 winningOption=-1");

    boolean rejectedHigh = false;
    try {
      P12EconomyService.settleBettingRound(dao, 501, 64, "BadHigh");
    } catch (BusinessRejectionException expected) {
      rejectedHigh = true;
    }
    check(rejectedHigh, "settleBettingRound 拒绝 winningOption=64");

    // 手工预置历史 winning_option = -1 异常已结算行，领奖入口必须返回 0L 且不动账
    exec(db, "UPDATE p12_betting_round SET state = 'SETTLED', winning_option = -1,"
        + " settled_total_pool = 500, settled_win_pool = 500 WHERE round_id = 501");
    exec(db, "UPDATE p12_betting_ticket SET option_id = -1 WHERE round_id = 501");
    long goldBeforeClaim = goldOf(db, 101);
    Map<String, Object> sentinelReply = dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
    check(Boolean.FALSE.equals(sentinelReply.get("IsSucceeded")), "负哨兵历史行领奖被拦截返回 IsSucceeded=false");
    check(goldOf(db, 101) == goldBeforeClaim, "负哨兵历史行领奖不错派金币");
    exec(db, "UPDATE p12_betting_ticket SET status = 'LOST' WHERE round_id = 501");
  }

  private static void verifyZeroWinnerRefundPriority(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");

    // Round 502: Alice 押输且未调用 0xAB57 清理
    P12EconomyService.openBettingRound(dao, 502, System.currentTimeMillis() + 60_000L, 500);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(1000).toByteArray())) == 0, "Round 502 Alice 押选项 1");
    check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(1000).toByteArray())) == 0, "Round 502 Bob 押选项 2");
    P12EconomyService.settleBettingRound(dao, 502, 2, "BobWins502");

    // Round 503: Alice 命中零赢家全额退款
    P12EconomyService.openBettingRound(dao, 503, System.currentTimeMillis() + 60_000L, 500);
    long aliceBeforeRound503 = goldOf(db, 101);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(1500).toByteArray())) == 0, "Round 503 Alice 押注 1500");
    P12EconomyService.settleBettingRound(dao, 503, 9, "NoWinner503");

    // 首次调用 0xAB57 必须优先命中 Round 503 零赢家退款
    Map<String, Object> firstClaim = dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
    check(Boolean.TRUE.equals(firstClaim.get("IsSucceeded")), "存在旧输轮次时首次领奖即命中零赢家全额退款");
    check(goldOf(db, 101) == aliceBeforeRound503, "首次领奖全额退回 Round 503 本金 1500");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 503 AND status = 'REFUNDED'") == 1L,
        "Round 503 票据标记为 REFUNDED");

    // 二次调用 0xAB57 仅清理旧输轮次，绝不重复退款
    Map<String, Object> secondClaim = dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
    check(Boolean.FALSE.equals(secondClaim.get("IsSucceeded")), "二次领奖不重复退款");
    check(goldOf(db, 101) == aliceBeforeRound503, "二次领奖后钱包金额不变");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 502 AND character_id = 101 AND status = 'LOST'") == 1L,
        "旧输轮次票据在二次调用后转为 LOST");
  }

  private static void verifyNativeArrayBettingPackets(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    P12EconomyService.openBettingRound(dao, 504, System.currentTimeMillis() + 60_000L, 0);
    long goldStart = goldOf(db, 101);

    // 12B 空元素头 (count=1 -> 100)
    byte[] pkt12 = new PacketWriter().u32(1).u16(1).u16(14652).u32(1).toByteArray();
    check(pkt12.length == 12, "12B 原生数组头长度校验");
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, pkt12)) == 0,
        "12B 原生数组下注成交");

    // 16B 携带 1 个 4B 元素 (count=1 -> 100)
    byte[] pkt16 = new PacketWriter().u32(1).u16(1).u16(14652).u32(1).u32(777).toByteArray();
    check(pkt16.length == 16, "16B 原生数组 4B 元素长度校验");
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, pkt16)) == 0,
        "16B 原生数组 4B 元素下注成交");

    // 20B 携带 1 个 8B 元素 (count=1 -> 100)
    byte[] pkt20 = new PacketWriter().u32(1).u16(1).u16(14652).u32(1).u64(888L).toByteArray();
    check(pkt20.length == 20, "20B 原生数组 8B 元素长度校验");
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, pkt20)) == 0,
        "20B 原生数组 8B 元素下注成交");

    // 20B 携带 2 个 4B 元素 (count=2 -> 200)
    byte[] pkt20Two4B = new PacketWriter().u32(2).u16(1).u16(14652).u32(2).u32(11).u32(22).toByteArray();
    check(pkt20Two4B.length == 20, "20B 双 4B 元素长度校验");
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, pkt20Two4B)) == 0,
        "20B 双 4B 元素下注成交");
    check(goldOf(db, 101) == goldStart - 500L, "合法原生数组封包精确扣款 500");

    // 畸形长度必须拒收且零扣款
    long goldBeforeBad = goldOf(db, 101);
    byte[] bad14 = new PacketWriter().u32(1).u16(1).u16(14652).u32(1).u16(0).toByteArray();
    byte[] bad18 = new PacketWriter().u32(1).u16(1).u16(14652).u32(1).u32(1).u16(0).toByteArray();
    byte[] badNonArray20 = new PacketWriter().u32(1).u32(0).u64(100L).u32(0).toByteArray();
    check(bad14.length == 14 && bad18.length == 18 && badNonArray20.length == 20, "畸形包长度构造校验");
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, bad14)) == 1,
        "14B 不匹配元素长度原生数组包被拒收");
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, bad18)) == 1,
        "18B 不匹配元素长度原生数组包被拒收");
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, badNonArray20)) == 1,
        "20B 非数组封包被拒收");
    check(goldOf(db, 101) == goldBeforeBad, "畸形封包拒收零扣款");
    P12EconomyService.settleBettingRound(dao, 504, 1, "ArrayChamp");
  }

  private static void verifyCloseTimeInTxClock(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    long closeAt = System.currentTimeMillis() + 250L;
    P12EconomyService.openBettingRound(dao, 505, closeAt, 0);
    long goldBefore = goldOf(db, 101);

    CountDownLatch writeLockHeld = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> blocker = pool.submit(() -> dao.runAtomic(true, conn -> {
        writeLockHeld.countDown();
        long waitMs = Math.max(80L, (closeAt + 120L) - System.currentTimeMillis());
        try {
          Thread.sleep(waitMs);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
        return null;
      }));
      check(writeLockHeld.await(5L, TimeUnit.SECONDS), "写锁阻塞线程成功进入写事务");
      check(System.currentTimeMillis() < closeAt, "下注请求在封盘时间 close_at 之前提交");

      byte[] betBody = new PacketWriter().u32(1).u32(1000).toByteArray();
      Future<Map<String, Object>> betFuture =
          pool.submit(() -> dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, betBody));

      blocker.get(5L, TimeUnit.SECONDS);
      Map<String, Object> betReply = betFuture.get(5L, TimeUnit.SECONDS);
      check(resultCode(betReply) == 1, "写锁排队跨越 close_at 后进入写事务的下注必须被拒绝");
      check(goldOf(db, 101) == goldBefore, "封盘后拒收零扣款");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 505") == 0L,
          "封盘后拒收零票据写入");
    } finally {
      pool.shutdownNow();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p12-betting-val-claim-");
    Path dbPath = dir.resolve("betting.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedSchema(db);
        P12WaveStateDao dao = new P12WaveStateDao(db);

        verifyOptionBoundsAndSentinelGuard(db, dao);
        verifyZeroWinnerRefundPriority(db, dao);
        verifyNativeArrayBettingPackets(db, dao);
        verifyCloseTimeInTxClock(db, dao);

        System.out.println("P12_BETTING_VALIDATION_AND_CLAIM_REGRESSION PASS assertions=" + assertions);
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
