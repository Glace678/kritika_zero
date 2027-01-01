// 【模块职责】隔离 SQLite 实弹靶场，验证 L068_CashExchangeReplayGuard 拦截 0xBB33/0xCB21/0x057A 原包重放并放行正常递增序列成交。
// 【上游入口与下游输出】独立运行 main 入口，在临时 SQLite 库上对比基线重放漏洞与守卫拦截效果，核对总金钻守恒。
// 【线程模型与不变量】单测独占临时目录与 EmbeddedChannel 在线会话，结束清理临时文件，严禁触碰正式数据库。
// 【安全修改指南】编译后以 java -ea org.jfzr.redteam.fuzz.L068_CashExchangeReplayFuzzTest 运行。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L068_CashExchangeReplayGuard;
import org.jfzr.redteam.guards.L068_CashExchangeReplayGuard.EnvelopeVerdict;
import org.jfzr.redteam.guards.L068_EconomyBoundaryAndReplayGuard.ReplayVerdict;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L068_CashExchangeReplayFuzzTest {
  private static final long INITIAL_GOLD_PER_PLAYER = 10_000L;
  private static final long INITIAL_DIA_PER_PLAYER = 500L;
  private static int assertions;

  private L068_CashExchangeReplayFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l068-cash-exchange-replay-");
    try {
      testBaselineVulnerabilitiesReproduced(tempDir);
      testGuardedRegister0xBB33ReplayBlocked(tempDir);
      testGuardedPartialBuy0xCB21TripleReplayBlocked(tempDir);
      testNormalIncrementingPartialAndFullFillsConserved(tempDir);
      testUnregister0x057AReplayWraparoundAndRollback(tempDir);
      System.out.println("PASS L068_CashExchangeReplayFuzzTest assertions=" + assertions);
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void testBaselineVulnerabilitiesReproduced(Path dir) throws Exception {
    Path dbPath = dir.resolve("baseline-replay.db");
    EmbeddedChannel sellerCh = new EmbeddedChannel();
    EmbeddedChannel buyerCh = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedStockSchema(db);
      Session seller = makeOnlineSession(201, 1L, "Seller", sellerCh);
      Session buyer = makeOnlineSession(202, 2L, "BuyerA", buyerCh);

      Packet regPacket = buildRegisterPacket(1000, 100, 24, (byte) 1);
      Map<String, Object> reg1 = dispatchRawPacket(db, seller, regPacket);
      Map<String, Object> reg2 = dispatchRawPacket(db, seller, regPacket);
      long order1 = ((Number) reg1.get("CashExchangeSerial")).longValue();
      long order2 = ((Number) reg2.get("CashExchangeSerial")).longValue();
      check(order1 > 0L && order2 > order1, "基线 0xBB33 重放确实创建 2 笔订单");
      check(wallet(db, 201)[0] == 8_000L, "基线 0xBB33 重放确实扣减卖家 2 次金币");

      Packet buyPacket = buildBuyGoldPacket(order1, 200, 20, (byte) 10);
      int okCount = 0;
      for (int i = 0; i < 3; i++) {
        Map<String, Object> reply = dispatchRawPacket(db, buyer, buyPacket);
        if (((Number) reply.get("Result")).intValue() == 0) {
          okCount++;
        }
      }
      check(okCount == 3, "基线 0xCB21 原包连发 3 次确实全部返回 Result=0");
      check(wallet(db, 202)[1] == 440L, "基线 0xCB21 原包连发 3 次确实扣走 3 倍点券 (60 dia)");
      System.out.println(
          "BASELINE_REPRODUCED: 0xBB33_orders=2 0xCB21_replay3_ok=" + okCount + " buyerDia=440");
    } finally {
      sellerCh.finishAndReleaseAll();
      buyerCh.finishAndReleaseAll();
    }
  }

  private static void testGuardedRegister0xBB33ReplayBlocked(Path dir) throws Exception {
    Path dbPath = dir.resolve("guarded-register.db");
    EmbeddedChannel sellerCh = new EmbeddedChannel();
    L068_CashExchangeReplayGuard guard = new L068_CashExchangeReplayGuard();
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedStockSchema(db);
      Session seller = makeOnlineSession(201, 1L, "Seller", sellerCh);
      long goldTotal = totalGold(db);
      long diaTotal = totalDia(db);

      Packet regPacket = buildRegisterPacket(1000, 100, 24, (byte) 5);
      int accepted = 0;
      int blocked = 0;
      for (int i = 0; i < 3; i++) {
        EnvelopeVerdict verdict = guard.verifyRegisterEnvelopeDetailed(seller, regPacket);
        if (verdict.accepted()) {
          accepted++;
          Map<String, Object> reply = dispatchRawPacket(db, seller, regPacket);
          check(((Number) reply.get("CashExchangeSerial")).longValue() > 0L, "首次 0xBB33 挂单成功");
        } else {
          blocked++;
          check("duplicate_write_envelope_seq".equals(verdict.reason()), "重复 0xBB33 返回序列重复原因");
        }
      }
      check(accepted == 1 && blocked == 2, "0xBB33 原包重放仅首次放行，其余 2 次 100% 拦截");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_cash_exchange_order") == 1L, "仅生成 1 笔挂单");
      check(wallet(db, 201)[0] == 9_000L, "卖家仅扣款 1 次 (1000 gold)");

      // Stale sequence (seq=4 < prev=5) must also be rejected
      Packet staleReg = buildRegisterPacket(500, 50, 24, (byte) 4);
      EnvelopeVerdict staleVerdict = guard.verifyRegisterEnvelopeDetailed(seller, staleReg);
      check(
          !staleVerdict.accepted() && "stale_write_envelope_seq".equals(staleVerdict.reason()),
          "旧序列号 0xBB33 必须被单调序列守卫拦截");

      // Next monotonic sequence (seq=6) must succeed
      Packet nextReg = buildRegisterPacket(500, 50, 24, (byte) 6);
      check(guard.verifyRegisterEnvelopeDetailed(seller, nextReg).accepted(), "递增序列 0xBB33 正常放行");
      dispatchRawPacket(db, seller, nextReg);
      check(queryLong(db, "SELECT COUNT(*) FROM p12_cash_exchange_order") == 2L, "新序列号创建第 2 笔挂单");
      check(totalGold(db) == goldTotal && totalDia(db) == diaTotal, "0xBB33 测试后总金钻严格守恒");
      System.out.println("GUARDED_0xBB33_REPLAY: accepted=1 blocked=2 orders=1 => BLOCKED");
    } finally {
      sellerCh.finishAndReleaseAll();
    }
  }

  private static void testGuardedPartialBuy0xCB21TripleReplayBlocked(Path dir) throws Exception {
    Path dbPath = dir.resolve("guarded-partial-buy.db");
    EmbeddedChannel sellerCh = new EmbeddedChannel();
    EmbeddedChannel buyerCh = new EmbeddedChannel();
    L068_CashExchangeReplayGuard guard = new L068_CashExchangeReplayGuard();
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedStockSchema(db);
      Session seller = makeOnlineSession(201, 1L, "Seller", sellerCh);
      Session buyer = makeOnlineSession(202, 2L, "BuyerA", buyerCh);
      long goldTotal = totalGold(db);
      long diaTotal = totalDia(db);

      Packet regPacket = buildRegisterPacket(1000, 100, 24, (byte) 1);
      check(guard.verifyRegisterEnvelopeDetailed(seller, regPacket).accepted(), "卖家挂单信封放行");
      long orderId =
          ((Number) dispatchRawPacket(db, seller, regPacket).get("CashExchangeSerial")).longValue();

      Packet buyPacket = buildBuyGoldPacket(orderId, 200, 20, (byte) 10);
      long now = 1_750_000_000_000L;
      int executed = 0;
      int blocked = 0;
      String firstIdemKey = null;
      String firstEnvId = null;

      for (int i = 0; i < 3; i++) {
        EnvelopeVerdict env = guard.verifyBuyGoldEnvelopeDetailed(buyer, buyPacket);
        if (!env.accepted()) {
          blocked++;
          continue;
        }
        firstEnvId = env.envelopeId();
        firstIdemKey =
            guard.verifyPartialFillOrReject(orderId, 202, env.sequence(), env.envelopeId(), now + i);
        Map<String, Object> reply = dispatchRawPacket(db, buyer, buyPacket);
        check(((Number) reply.get("Result")).intValue() == 0, "首次 0xCB21 部分成交成功");
        executed++;
      }

      check(executed == 1 && blocked == 2, "0xCB21 原包连发 3 次仅执行首次，后 2 次 100% 拦截");
      check(wallet(db, 202)[0] == 10_200L && wallet(db, 202)[1] == 480L, "买家仅扣 1 次点券 (20 dia)");
      check(wallet(db, 201)[1] == 520L, "卖家仅收到 1 次点券 (20 dia)");
      check(
          queryLong(db, "SELECT gold FROM economy_cash_escrow WHERE order_id=?", orderId) == 800L,
          "托管剩余金币准确为 800");

      // Defense-in-depth: even if envelope sequence were bypassed, PartialFillReplayGuard still
      // blocks the same (orderId, buyerId, seq, envelopeId) after remGold mutated 1000 -> 800.
      String capturedEnvId = firstEnvId;
      ReplayVerdict secondLayer =
          guard.acquirePartialFill(orderId, 202, 10, capturedEnvId, now + 50L);
      check(
          !secondLayer.accepted()
              && secondLayer.duplicate()
              && firstIdemKey.equals(secondLayer.idempotencyKey()),
          "即使绕过信封层，固定客户端幂等键仍 100% 拦截部分成交重放");
      expectThrows(
          BusinessRejectionException.class,
          () -> guard.verifyPartialFillOrReject(orderId, 202, 10, capturedEnvId, now + 60L),
          "verifyPartialFillOrReject 重复重放必须抛出 BusinessRejectionException");

      check(totalGold(db) == goldTotal && totalDia(db) == diaTotal, "0xCB21 防重放后总金钻严格守恒");
      System.out.println(
          "GUARDED_0xCB21_REPLAY3: executed=1 blocked=2 buyerDia=480 remGold=800 => BLOCKED");
    } finally {
      sellerCh.finishAndReleaseAll();
      buyerCh.finishAndReleaseAll();
    }
  }

  private static void testNormalIncrementingPartialAndFullFillsConserved(Path dir)
      throws Exception {
    Path dbPath = dir.resolve("normal-incrementing.db");
    EmbeddedChannel sellerCh = new EmbeddedChannel();
    EmbeddedChannel buyerCh = new EmbeddedChannel();
    L068_CashExchangeReplayGuard guard = new L068_CashExchangeReplayGuard();
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedStockSchema(db);
      Session seller = makeOnlineSession(201, 1L, "Seller", sellerCh);
      Session buyer = makeOnlineSession(202, 2L, "BuyerA", buyerCh);
      long goldTotal = totalGold(db);
      long diaTotal = totalDia(db);

      Packet regPacket = buildRegisterPacket(1000, 100, 24, (byte) 20);
      check(guard.verifyRegisterEnvelopeDetailed(seller, regPacket).accepted(), "正常挂单放行");
      long orderId =
          ((Number) dispatchRawPacket(db, seller, regPacket).get("CashExchangeSerial")).longValue();

      long now = 1_750_000_100_000L;
      // 1st partial buy: 300 gold / 30 dia (seq=30)
      Packet buy1 = buildBuyGoldPacket(orderId, 300, 30, (byte) 30);
      EnvelopeVerdict env1 = guard.verifyBuyGoldEnvelopeDetailed(buyer, buy1);
      check(env1.accepted(), "第 1 次递增序列部分成交信封放行");
      guard.verifyPartialFillOrReject(orderId, 202, env1.sequence(), env1.envelopeId(), now);
      check(((Number) dispatchRawPacket(db, buyer, buy1).get("Result")).intValue() == 0, "第 1 次部分成交成功");

      // 2nd partial buy: 300 gold / 30 dia (seq=31)
      Packet buy2 = buildBuyGoldPacket(orderId, 300, 30, (byte) 31);
      EnvelopeVerdict env2 = guard.verifyBuyGoldEnvelopeDetailed(buyer, buy2);
      check(env2.accepted(), "第 2 次递增序列部分成交信封放行");
      guard.verifyPartialFillOrReject(orderId, 202, env2.sequence(), env2.envelopeId(), now + 10L);
      check(((Number) dispatchRawPacket(db, buyer, buy2).get("Result")).intValue() == 0, "第 2 次部分成交成功");

      // Final full fill of remaining 400 gold / 40 dia (seq=32) - preserves buy_gold:<orderSerial>
      Packet buy3 = buildBuyGoldPacket(orderId, 400, 40, (byte) 32);
      EnvelopeVerdict env3 = guard.verifyBuyGoldEnvelopeDetailed(buyer, buy3);
      check(env3.accepted(), "终笔全量成交信封放行");
      check(((Number) dispatchRawPacket(db, buyer, buy3).get("Result")).intValue() == 0, "终笔全量成交成功");

      check(wallet(db, 201)[0] == 9_000L && wallet(db, 201)[1] == 600L, "卖家最终余额精确 (9000G, 600D)");
      check(wallet(db, 202)[0] == 11_000L && wallet(db, 202)[1] == 400L, "买家最终余额精确 (11000G, 400D)");
      check(
          queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow WHERE order_id=?", orderId) == 0L,
          "终笔成交后托管彻底清空");
      check(
          "MATCHED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", orderId)),
          "订单终态为 MATCHED");
      check(totalGold(db) == goldTotal && totalDia(db) == diaTotal, "分批部分+全量成交总金钻严格守恒");
      System.out.println("NORMAL_INCREMENTING_FILLS: partial2+full1=ALL_OK conservation=EXACT");
    } finally {
      sellerCh.finishAndReleaseAll();
      buyerCh.finishAndReleaseAll();
    }
  }

  private static void testUnregister0x057AReplayWraparoundAndRollback(Path dir) throws Exception {
    Path dbPath = dir.resolve("unregister-wraparound.db");
    EmbeddedChannel sellerCh = new EmbeddedChannel();
    L068_CashExchangeReplayGuard guard = new L068_CashExchangeReplayGuard();
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedStockSchema(db);
      Session seller = makeOnlineSession(201, 1L, "Seller", sellerCh);

      // Wraparound check: 254 -> 255 -> 0 -> 1 must all be accepted
      Packet reg254 = buildRegisterPacket(400, 40, 24, (byte) 254);
      check(guard.verifyRegisterEnvelopeDetailed(seller, reg254).accepted(), "seq=254 挂单放行");
      long orderId =
          ((Number) dispatchRawPacket(db, seller, reg254).get("CashExchangeSerial")).longValue();

      // Cancel with seq=255, then replay seq=255 (blocked)
      Packet cancel255 = buildUnregisterPacket(orderId, (byte) 255);
      check(guard.verifyUnregisterEnvelopeDetailed(seller, cancel255).accepted(), "seq=255 撤单首次放行");
      dispatchRawPacket(db, seller, cancel255);
      check(!guard.verifyUnregisterEnvelopeDetailed(seller, cancel255).accepted(), "seq=255 撤单重放拦截");
      check(wallet(db, 201)[0] == INITIAL_GOLD_PER_PLAYER, "撤单后卖家托管金币全额退回");

      // Wraparound to seq=0 and seq=1 succeeds; replaying 255 after 0 is blocked
      Packet reg0 = buildRegisterPacket(300, 30, 24, (byte) 0);
      check(guard.verifyRegisterEnvelopeDetailed(seller, reg0).accepted(), "seq=255->0 回绕放行");
      Packet stale255 = buildRegisterPacket(300, 30, 24, (byte) 255);
      check(!guard.verifyRegisterEnvelopeDetailed(seller, stale255).accepted(), "回绕后重放 seq=255 拦截");
      Packet reg1 = buildRegisterPacket(300, 30, 24, (byte) 1);
      check(guard.verifyRegisterEnvelopeDetailed(seller, reg1).accepted(), "seq=0->1 递增放行");

      // Tampered CRC16 must fail closed
      byte[] tampered = reg1.body().clone();
      tampered[tampered.length - 1] ^= 0x01;
      check(
          !guard
              .verifyRegisterEnvelopeDetailed(
                  seller, new Packet(P12EconomyService.OP_CASH_EXCHANGE_REGISTER, tampered))
              .accepted(),
          "篡改 CRC16 的封包必须 fail-closed 拦截");

      // Rollback release allows legitimate retry with same key
      long now = 1_750_000_200_000L;
      String key = guard.verifyPartialFillOrReject(999L, 202, 77L, "opcb21-seq4d-crc1234", now);
      guard.releasePartialFill(key);
      String retried =
          guard.verifyPartialFillOrReject(999L, 202, 77L, "opcb21-seq4d-crc1234", now + 5L);
      check(key.equals(retried), "事务回滚释放幂等键后允许合法重试");
    } finally {
      sellerCh.finishAndReleaseAll();
    }
  }

  private static Session makeOnlineSession(
      int charId, long accountId, String account, EmbeddedChannel channel) {
    Session s = new Session("l068-replay-" + charId, channel, Stage.GAME);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(account);
    s.villageEntry(true);
    return s;
  }

  private static Packet buildRegisterPacket(int gold, int cash, int hours, byte seq) {
    byte[] payload = new PacketWriter().u32(gold).u32(cash).u32(hours).toByteArray();
    int opcode = P12EconomyService.OP_CASH_EXCHANGE_REGISTER;
    return new Packet(opcode, withValidTrailer(opcode, payload, seq));
  }

  private static Packet buildBuyGoldPacket(long orderSerial, int gold, int cash, byte seq) {
    byte[] payload = new PacketWriter().u64(orderSerial).u32(gold).u32(cash).toByteArray();
    int opcode = P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD;
    return new Packet(opcode, withValidTrailer(opcode, payload, seq));
  }

  private static Packet buildUnregisterPacket(long orderId, byte seq) {
    byte[] payload = new PacketWriter().u64(orderId).toByteArray();
    int opcode = P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER;
    return new Packet(opcode, withValidTrailer(opcode, payload, seq));
  }

  private static Map<String, Object> dispatchRawPacket(Database db, Session actor, Packet packet) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, packet, sink::add);
    if (sink.isEmpty()) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(packet.opcode()), sink.get(0).body());
  }

  private static byte[] withValidTrailer(int opcode, byte[] payload, byte seq) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = seq;
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    crc = crc16Step(crc, total);
    crc = crc16Step(crc, total >>> 8);
    crc = crc16Step(crc, stream);
    crc = crc16Step(crc, stream >>> 8);
    crc = crc16Step(crc, opcode);
    crc = crc16Step(crc, opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crc16Step(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static int crc16Step(int crc, int input) {
    crc ^= (input & 0xFF) << 8;
    for (int bit = 0; bit < 8; bit++) {
      int poly = (crc & 0x8000) != 0 ? 0x8005 : 0;
      crc = ((crc << 1) ^ poly) & 0xFFFF;
    }
    return crc;
  }

  private static void seedStockSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
            + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
            + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
            + " delete_at TEXT, updated_at TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS track2_mail("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL,"
            + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
            + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL DEFAULT 0,"
            + " item TEXT NOT NULL DEFAULT '', quantity INTEGER NOT NULL DEFAULT 0,"
            + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
            + " deleted INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
            + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
            + " source_key TEXT NOT NULL,"
            + " mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
            + " PRIMARY KEY(owner,source_key))");
    exec(db, "INSERT INTO account VALUES(1,'Seller',0,0),(2,'BuyerA',0,0)");
    exec(
        db,
        "INSERT INTO game_character VALUES"
            + "(201,1,'Seller',"
            + INITIAL_GOLD_PER_PLAYER
            + ","
            + INITIAL_DIA_PER_PLAYER
            + ",NULL,'now'),"
            + "(202,2,'BuyerA',"
            + INITIAL_GOLD_PER_PLAYER
            + ","
            + INITIAL_DIA_PER_PLAYER
            + ",NULL,'now')");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static String queryString(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static long[] wallet(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT gold, dia FROM game_character WHERE id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character wallet exists: " + charId);
        return new long[] {rs.getLong(1), rs.getLong(2)};
      }
    }
  }

  private static long totalGold(Database db) throws Exception {
    long players = queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM game_character");
    long escrow =
        tableExists(db, "economy_cash_escrow")
            ? queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM economy_cash_escrow")
            : 0L;
    return players + escrow;
  }

  private static long totalDia(Database db) throws Exception {
    return queryLong(db, "SELECT COALESCE(SUM(dia), 0) FROM game_character");
  }

  private static boolean tableExists(Database db, String table) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L068_CashExchangeReplayFuzzTest failed: " + label);
    }
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, Runnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (Throwable caught) {
      if (expected.isInstance(caught)) {
        return;
      }
      throw new AssertionError(
          "Expected " + expected.getSimpleName() + " for [" + label + "] but got " + caught,
          caught);
    }
    throw new AssertionError("Expected " + expected.getSimpleName() + " for [" + label + "]");
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                  // 临时目录清理失败不影响单测断言结果
                }
              });
    } catch (Exception ignored) {
      // 临时目录遍历失败不影响单测断言结果
    }
  }
}
