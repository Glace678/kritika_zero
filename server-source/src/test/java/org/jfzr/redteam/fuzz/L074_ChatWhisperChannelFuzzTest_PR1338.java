/* 【模块职责】L074 聊天防洪、10MB 巨包帧层/流控拦截、非法超长喇叭限流、O(1) 私聊索引与审计表裁剪压测套件。
 * 【上游入口与下游输出】独立 main 入口运行；驱动真实 FrameCodec、ConnectionHandler(InboundRateLimiter)、ChatSync 与 L074_ChatFloodAndLatencyGuard。
 * 【线程模型与不变量】主线程同步驱动 EmbeddedChannel 与独立临时 SQLite，结束后完整释放通道与临时目录，不触碰生产库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持 10MB 0 OOM、3/5s 拒绝限流、顶号防误删与索引执行计划全部断言为硬门禁。
 */
package org.jfzr.redteam.fuzz;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.economy.ChatSync;
import org.jfzr.economy.ChatSync.Status;
import org.jfzr.handler.StageHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L074_ChatFloodAndLatencyGuard;
import org.jfzr.redteam.guards.L074_ChatFloodAndLatencyGuard.OnlineNameIndex;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L074_ChatWhisperChannelFuzzTest_PR1338 {
  private static final int TEN_MB = 10 * 1024 * 1024;
  private static final int CHUNK_64K = 64 * 1024;
  private static int passed;

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("L074 断言失败: " + label);
    }
    passed++;
  }

  private static ConnectionHandler newConnectionHandler(
      SessionManager sessions, StageHandler handler, LongSupplier clock) throws Exception {
    Constructor<ConnectionHandler> ctor =
        ConnectionHandler.class.getDeclaredConstructor(
            SessionManager.class,
            FrameCodec.class,
            OpcodeRegistry.class,
            Stage.class,
            StageHandler.class,
            LongSupplier.class);
    ctor.setAccessible(true);
    return ctor.newInstance(
        sessions,
        new FrameCodec(FrameCodec.Mode.FRAMED, 64),
        new OpcodeRegistry(),
        Stage.GAME,
        handler,
        clock);
  }

  private static StageHandler countingHandler(AtomicInteger dispatchedFrames) {
    return new StageHandler() {
      @Override
      public Stage stage() {
        return Stage.GAME;
      }

      @Override
      public void onConnect(Session session) {}

      @Override
      public void onPacket(Session session, Packet packet) {
        dispatchedFrames.incrementAndGet();
      }
    };
  }

  private static void testFrameCodecAndRateLimiter10MbNoOom() throws Exception {
    check(FrameCodec.MAX_FRAME_U16 == 65535, "FrameCodec.MAX_FRAME_U16 应为 65535");
    boolean assembleRejected = false;
    try {
      FrameCodec.assemble(
          FrameCodec.HASH_NETSTREAM, ChatSync.OP_USE_MEGAPHONE, new byte[65532]);
    } catch (IllegalArgumentException expected) {
      assembleRejected = true;
    }
    check(assembleRejected, "FrameCodec.assemble 必须拒绝 >65535B 巨型帧");

    boolean packetBufRejected = false;
    try {
      FrameCodec.packetBuffer(
          FrameCodec.HASH_NETSTREAM, ChatSync.OP_USE_MEGAPHONE, new byte[TEN_MB]);
    } catch (IllegalArgumentException expected) {
      packetBufRejected = true;
    }
    check(packetBufRejected, "FrameCodec.packetBuffer 必须即刻拒绝 10MB 负载且不发生 OOM");

    byte[] badHeader = new byte[] {4, 0, (byte) 0xE0, 0x55, 0x79, (byte) 0xFE};
    check(
        FrameCodec.validate(badHeader, badHeader.length).reject()
            == FrameCodec.Reject.LEN_TOO_SMALL,
        "FrameCodec.validate 必须拦截 <6B 畸形帧头");

    verifySingle10MbBurstBlocked();
    verifyChunked10MbFloodBlocked();
  }

  private static void verifySingle10MbBurstBlocked() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicInteger dispatched = new AtomicInteger();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    ConnectionHandler handler = newConnectionHandler(sm, countingHandler(dispatched), clock::get);
    EmbeddedChannel ch = new EmbeddedChannel(handler);
    try {
      byte[] giantPayload = new byte[TEN_MB];
      ch.writeInbound(Unpooled.wrappedBuffer(giantPayload));
      check(!ch.isActive(), "单次 10MB 巨包必须被 InboundRateLimiter(256 KiB/s) 即刻断连拦截");
      check(dispatched.get() == 0, "10MB 巨包拦截后不得派发任何业务帧");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyChunked10MbFloodBlocked() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicInteger dispatched = new AtomicInteger();
    AtomicLong clock = new AtomicLong(2_000_000_000L);
    ConnectionHandler handler = newConnectionHandler(sm, countingHandler(dispatched), clock::get);
    EmbeddedChannel ch = new EmbeddedChannel(handler);
    int chunksBeforeClose = 0;
    try {
      byte[] chunk = new byte[CHUNK_64K];
      int totalChunks = TEN_MB / CHUNK_64K;
      for (int i = 0; i < totalChunks; i++) {
        if (!ch.isActive()) {
          break;
        }
        chunksBeforeClose++;
        ch.writeInbound(Unpooled.wrappedBuffer(chunk));
      }
      check(!ch.isActive(), "10MB 分片洪泛必须在超出 256 KiB/s 后立即断开连接");
      check(
          chunksBeforeClose <= 5,
          "64 KiB 分片至多在第 5 片(320 KiB > 256 KiB/s)即刻阻断, 实际=" + chunksBeforeClose);
      check(dispatched.get() == 0, "分片洪泛拦截期间不得派发任何伪造业务帧");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testOversizedMegaphoneThrottleAndLruCap() {
    L074_ChatFloodAndLatencyGuard guard = new L074_ChatFloodAndLatencyGuard();
    PacketWriter w = new PacketWriter();
    w.u32(1);
    w.u16(0);
    w.u16(5000);
    int peeked = L074_ChatFloodAndLatencyGuard.peekMegaphoneMessageWCharCount(w.toByteArray());
    check(peeked == 5000, "peekMegaphoneMessageWCharCount 应零分配读出越界宽字符数 5000");
    check(
        L074_ChatFloodAndLatencyGuard.peekMegaphoneMessageWCharCount(new byte[4]) == -1,
        "截断喇叭包前瞻应返回 -1");

    long t0 = 100_000L;
    int invalidCount = 0;
    int rateLimitedCount = 0;
    for (int i = 0; i < 10; i++) {
      Status st = guard.checkMegaphoneRawBoundsAndThrottle("FloodAcc", peeked, t0 + i * 50L);
      if (st == Status.INVALID_TEXT) {
        invalidCount++;
      } else if (st == Status.RATE_LIMITED) {
        rateLimitedCount++;
      }
    }
    check(invalidCount == 3, "10 连发超长喇叭前 3 次应返回 INVALID_TEXT, 实际=" + invalidCount);
    check(rateLimitedCount == 7, "10 连发超长喇叭后 7 次应触发 RATE_LIMITED, 实际=" + rateLimitedCount);
    check(
        guard.checkMegaphoneRawBoundsAndThrottle("floodacc", 16, t0 + 1_000L)
            == Status.RATE_LIMITED,
        "5s 惩罚窗口内同账号(大小写归一化)合法喇叭也必须返回 RATE_LIMITED");
    check(
        guard.checkMegaphoneRawBoundsAndThrottle("floodacc", 16, t0 + 5_500L) == Status.OK,
        "超过 5s 窗口后合法喇叭应恢复 OK");
    check(
        guard.checkMegaphoneRawBoundsAndThrottle("edge_acc", 480, t0) == Status.OK,
        "边界值 rawWCharCount=480 应放行");
    check(
        guard.checkMegaphoneRawBoundsAndThrottle("edge_acc", 481, t0 + 1) == Status.INVALID_TEXT,
        "边界值 rawWCharCount=481 应拦截");
    check(
        guard.checkMegaphoneRawBoundsAndThrottle("edge_acc", 0, t0 + 2) == Status.INVALID_TEXT,
        "边界值 rawWCharCount=0 应拦截");
    check(
        guard.checkMegaphoneRawBoundsAndThrottle(" ", 10, t0) == Status.INVALID_SENDER,
        "空账号应返回 INVALID_SENDER");

    for (int i = 0; i < 6000; i++) {
      guard.checkMegaphoneRawBoundsAndThrottle("bot_" + i, 999, t0 + 10_000L + (i % 100));
    }
    check(
        guard.bucketCount() <= L074_ChatFloodAndLatencyGuard.MAX_ACCOUNT_BUCKETS,
        "6000 恶意账号刷屏后限流桶数不得超过 4096 LRU 上限, 实际=" + guard.bucketCount());
  }

  private static Session makeSession(SessionManager sm, int charId, String account) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session s = new Session("l074-sess-" + charId, ch, Stage.GAME);
    s.account(account);
    s.characterId(charId);
    s.playerSerial(5000 + charId);
    s.villageEntry(true);
    s.currentStage("TownA");
    sm.add(s);
    return s;
  }

  private static void testOnlineNameIndexEdgeCasesAndBenchmark(Path tempDir) throws Exception {
    OnlineNameIndex index = new OnlineNameIndex();
    SessionManager sm = new SessionManager();
    Session s1 = makeSession(sm, 1, "acc_1");
    Session s2 = makeSession(sm, 1, "acc_1");
    try {
      check(index.register("HeroOld", s1), "登录注册应成功");
      check(index.lookup("HeroOld") == s1, "注册后 O(1) 查询应命中 s1");
      check(index.rename("HeroOld", "HeroNew", s1), "改名应成功");
      check(index.lookup("HeroOld") == null, "改名后旧键必须清理");
      check(index.lookup("HeroNew") == s1, "改名后新键应命中 s1");

      // 并发顶号重连：新会话 s2 先接管同名角色，旧会话 s1 随后触发延迟断线清理
      check(index.register("HeroNew", s2), "顶号新会话注册应成功");
      check(!index.unregister("HeroNew", s1), "旧会话按引用比对卸载不得误删新会话");
      check(index.lookup("HeroNew") == s2, "顶号后旧会话断线不得影响新会话路由");
      check(index.unregister(s2), "新会话正常下线应清理索引");
      check(index.lookup("HeroNew") == null, "新会话下线后应查无此人");

      // 失效通道惰性自愈
      Session s3 = makeSession(sm, 2, "acc_2");
      index.register("GhostRole", s3);
      ((EmbeddedChannel) s3.channel()).finishAndReleaseAll();
      check(index.lookup("GhostRole") == null, "已关闭通道的残留会话应被惰性剔除");
    } finally {
      ((EmbeddedChannel) s1.channel()).finishAndReleaseAll();
      ((EmbeddedChannel) s2.channel()).finishAndReleaseAll();
    }

    runWhisperRoutingBenchmark(tempDir);
  }

  private static void runWhisperRoutingBenchmark(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("whisper_bench.db");
    Database db = new Database(dbPath.toString());
    initCharacterTable(db);
    SessionManager sm = new SessionManager();
    OnlineNameIndex index = new OnlineNameIndex();
    List<Session> created = new ArrayList<>();
    int totalSessions = 64;
    try {
      for (int i = 1; i <= totalSessions; i++) {
        String name = "Player_" + i;
        insertCharacter(db, i, name);
        Session s = makeSession(sm, i, "bench_acc_" + i);
        index.register(name, s);
        created.add(s);
      }
      String target = "Player_" + totalSessions;
      CharacterDao dao = new CharacterDao(db);

      long tScanStart = System.nanoTime();
      Session scanHit = null;
      for (Session peer : sm.byStage(Stage.GAME)) {
        var ch = dao.findById(peer.characterId());
        if (ch != null && target.equals(ch.name())) {
          scanHit = peer;
          break;
        }
      }
      long scanUs = Math.max(1L, (System.nanoTime() - tScanStart) / 1_000L);

      long tIdxStart = System.nanoTime();
      Session idxHit = null;
      for (int r = 0; r < 1000; r++) {
        idxHit = index.lookup(target);
      }
      long idxTotalNs = Math.max(1L, System.nanoTime() - tIdxStart);
      long idxAvgNs = idxTotalNs / 1000L;

      check(scanHit != null && idxHit == scanHit, "O(1) 索引与 O(N) 查库必须命中同一会话");
      check(idxAvgNs < scanUs * 1_000L, "O(1) 索引单次查询耗时必须远低于 O(N) 同步查库");
      System.out.printf(
          "L074_BENCH sessions=%d o_n_db_scan_us=%d o_1_index_avg_ns=%d%n",
          totalSessions, scanUs, idxAvgNs);
    } finally {
      for (Session s : created) {
        ((EmbeddedChannel) s.channel()).finishAndReleaseAll();
      }
    }
  }

  private static void initCharacterTable(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, slot_index INTEGER, name TEXT, class_id INTEGER, level INTEGER, exp INTEGER, gold INTEGER, dia INTEGER,"
              + "part_head INTEGER, part_upper INTEGER, part_lower INTEGER, part_hand INTEGER, part_foot INTEGER, part_face INTEGER, part_eye INTEGER,"
              + "color_head INTEGER, color_upper INTEGER, color_lower INTEGER, color_hand INTEGER, color_foot INTEGER, color_face INTEGER, color_eye INTEGER)");
    }
  }

  private static void insertCharacter(Database db, int id, String name) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO game_character VALUES(?,?,0,?,1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0)")) {
      ps.setInt(1, id);
      ps.setInt(2, id);
      ps.setString(3, name);
      ps.executeUpdate();
    }
  }

  private static void testAuditIndexAndBoundedPrune(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("audit_prune.db");
    Database db = new Database(dbPath.toString());
    ChatSync.ensureSchema(db);
    try (Connection conn = db.open()) {
      check(!hasAuditIndex(conn), "存量 ChatSync.ensureSchema 建表后初始无 idx_chat_audit_channel_id");
      seedAuditRows(conn, 250);
      int pruned = L074_ChatFloodAndLatencyGuard.ensureAuditIndexAndPrune(conn, 100);
      check(pruned == 150, "250 行裁剪至 100 行应删除 150 行, 实际=" + pruned);
      check(hasAuditIndex(conn), "执行护栏后必须存在 idx_chat_audit_channel_id 索引");
      check(countRows(conn) == 100, "裁剪后剩余行数应为 100");
      check(minAuditId(conn) == 151L, "裁剪后应保留最新 100 行(id>=151)");
      check(queryPlanUsesAuditIndex(conn), "按 (channel, id DESC) 查询必须命中 idx_chat_audit_channel_id");
      int prunedAgain = L074_ChatFloodAndLatencyGuard.ensureAuditIndexAndPrune(conn, 100);
      check(prunedAgain == 0, "二次幂等调用不应再删除行");
    }
  }

  private static void seedAuditRows(Connection conn, int rows) throws Exception {
    String sql =
        "INSERT INTO chat_audit_log(channel,sender_char_id,sender_name,target_name,"
            + "message,design_type,delivered_count,created_at_ms) VALUES(?,?,?,?,?,?,?,?)";
    String[] channels = {"GLOBAL", "WHISPER", "MEGAPHONE"};
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 1; i <= rows; i++) {
        ps.setString(1, channels[i % channels.length]);
        ps.setInt(2, i);
        ps.setString(3, "Sender" + i);
        ps.setString(4, "Target" + i);
        ps.setString(5, "msg-" + i);
        ps.setString(6, "");
        ps.setInt(7, 1);
        ps.setLong(8, 1_700_000_000_000L + i);
        ps.executeUpdate();
      }
    }
  }

  private static boolean hasAuditIndex(Connection conn) throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA index_list('chat_audit_log')")) {
      while (rs.next()) {
        if (L074_ChatFloodAndLatencyGuard.AUDIT_INDEX_NAME.equals(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static int countRows(Connection conn) throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM chat_audit_log")) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static long minAuditId(Connection conn) throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT MIN(id) FROM chat_audit_log")) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static boolean queryPlanUsesAuditIndex(Connection conn) throws Exception {
    String sql =
        "EXPLAIN QUERY PLAN SELECT id, message FROM chat_audit_log "
            + "WHERE channel='WHISPER' ORDER BY id DESC LIMIT 20";
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        String detail = rs.getString("detail");
        if (detail != null && detail.contains(L074_ChatFloodAndLatencyGuard.AUDIT_INDEX_NAME)) {
          return true;
        }
      }
    }
    return false;
  }

  private static void deleteTree(Path dir) {
    try (var stream = Files.walk(dir)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ex) {
          System.err.println("[L074] 清理临时文件失败: " + path + " -> " + ex.getMessage());
        }
      });
    } catch (Exception ex) {
      System.err.println("[L074] 遍历临时目录失败: " + dir + " -> " + ex.getMessage());
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l074-chat-fuzz-");
    try {
      testFrameCodecAndRateLimiter10MbNoOom();
      testOversizedMegaphoneThrottleAndLruCap();
      testOnlineNameIndexEdgeCasesAndBenchmark(tempDir);
      testAuditIndexAndBoundedPrune(tempDir);
      System.out.println("PASS L074_ChatWhisperChannelFuzzTest checks=" + passed);
    } finally {
      deleteTree(tempDir);
    }
  }
}
