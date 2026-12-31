// 【模块职责】实弹验证 L094 防线胶囊的交易 FIRST_CONFIRMED 边缘断线回滚与对手解冻推送、出站 EventLoop 串行批写及 64 路断线 DB 卸载。
// 【上游入口与下游输出】在隔离临时 SQLite 与真实 Netty 回环通道上驱动 TradeTransactionService 与 L094_OutboundAndDisconnectNotifyGuard。
// 【线程模型与不变量】断言资产守恒 conservationDelta==0、pendingEscrowCount==0、peerPushPacketSentByDisconnectHook==1、100% EventLoop 归位及回调 <5ms。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译执行本类，确认三项混沌场景全部通过且临时目录已清理。

package org.jfzr.redteam;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.TradeModels.TradeSession;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.redteam.guards.L094_OutboundAndDisconnectNotifyGuard;

public final class ChaosNetworkPartitionDropTest {
  private static final int OP_TRADE_CANCEL = 0x91E0;
  private static final int CONCURRENT_DISCONNECTS = 64;
  private static final int TRADE_STRESS_ROUNDS = 20;
  private static int checks;

  private ChaosNetworkPartitionDropTest() {}

  public static void main(String[] args) throws Exception {
    verifyTradeFirstConfirmedDisconnectAndPeerPush();
    verifyOutboundWriteSerializedOnOwnerEventLoop();
    verify64WayDisconnectDbWriteOffloadLatencyAndOrder();
    System.out.println("PASS ChaosNetworkPartitionDropTest checks=" + checks);
  }

  private static void verifyTradeFirstConfirmedDisconnectAndPeerPush() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l094-trade-drop-");
    LoopbackPair pair = openLoopback();
    try (Database db = new Database(dir.resolve("trade.db").toString(), SoloBalance.VANILLA)) {
      initTradeSchema(db);
      seedItem(db, 1L, 0, 9001L);
      seedItem(db, 2L, 0, 9002L);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);

      runSingleFirstConfirmedDrop(db, trade, pair, 1L, 2L, 9001L, 9002L, true);
      for (int round = 0; round < TRADE_STRESS_ROUNDS; round++) {
        boolean aliceDrops = (round & 1) == 0;
        long dropper = aliceDrops ? 1L : 2L;
        long peer = aliceDrops ? 2L : 1L;
        runSingleFirstConfirmedDrop(db, trade, pair, dropper, peer, 9001L, 9002L, false);
      }
      System.out.println(
          "OK tradeFirstConfirmedDrop: conservationDelta=0 pendingEscrowCount=0 "
              + "peerPushPacketSentByDisconnectHook=1 stressRounds="
              + TRADE_STRESS_ROUNDS);
    } finally {
      pair.close();
      deleteTree(dir);
    }
  }

  private static void runSingleFirstConfirmedDrop(
      Database db,
      TradeTransactionService trade,
      LoopbackPair pair,
      long dropperId,
      long peerId,
      long aliceUid,
      long bobUid,
      boolean verifyWireFrame)
      throws Exception {
    long goldBefore = totalGold(db);
    long diaBefore = totalDia(db);
    var session = trade.beginOpenTrade(1L, 2L, "Bob");
    trade.putItem(1L, session.tradeId(), 0, 0, 1, aliceUid);
    trade.putItem(2L, session.tradeId(), 0, 0, 1, bobUid);
    trade.putCurrencyOffer(1L, session.tradeId(), 2500L, 120L);
    trade.putCurrencyOffer(2L, session.tradeId(), 1500L, 80L);

    TradeSession latest = trade.getSession(session.tradeId());
    TradeSession confirmed = trade.firstConfirm(dropperId, session.tradeId(), latest.version());
    check("FIRST_CONFIRMED".equals(confirmed.status()), "trade reached FIRST_CONFIRMED");

    TradeSession cancelled = trade.cancelActiveTradeForCharacter(dropperId);
    check(cancelled != null && "ROLLED_BACK".equals(cancelled.status()), "trade rolled back");

    long resolvedPeer =
        L094_OutboundAndDisconnectNotifyGuard.resolvePeerCharacterId(
            dropperId, cancelled.initiatorId(), cancelled.partnerId());
    check(resolvedPeer == peerId, "resolved online peer character ID");

    AtomicInteger peerPushPacketSentByDisconnectHook = new AtomicInteger(0);
    CountDownLatch wireLatch = new CountDownLatch(1);
    long numericTradeId =
        L094_OutboundAndDisconnectNotifyGuard.stableTradeNumericId(cancelled.tradeId());
    boolean notified =
        L094_OutboundAndDisconnectNotifyGuard.notifyTradePeerOnDisconnect(
            resolvedPeer,
            numericTradeId,
            (targetPeer, tid) -> {
              check(targetPeer == peerId && tid > 0L, "peer notification args valid");
              byte[] frame = FrameCodec.packetBuffer(21984, OP_TRADE_CANCEL, new byte[] {1});
              boolean queued =
                  L094_OutboundAndDisconnectNotifyGuard.writeFrameSerialized(
                      pair.serverChannel, frame);
              check(queued, "peer unfreeze packet queued on EventLoop");
              peerPushPacketSentByDisconnectHook.incrementAndGet();
              wireLatch.countDown();
            });

    long conservationDelta = Math.abs((totalGold(db) - goldBefore)) + Math.abs((totalDia(db) - diaBefore));
    long pendingEscrowCount = countPendingEscrows(db);
    check(notified, "notifyTradePeerOnDisconnect returned true");
    check(conservationDelta == 0L, "conservationDelta == 0");
    check(pendingEscrowCount == 0L, "pendingEscrowCount == 0");
    check(peerPushPacketSentByDisconnectHook.get() == 1, "peerPushPacketSentByDisconnectHook == 1");
    check(scalar(db, "SELECT count(*) FROM character_inventory") == 2L, "both items returned");
    if (verifyWireFrame) {
      check(wireLatch.await(3, TimeUnit.SECONDS), "peer push callback completed");
      check(pair.awaitReceivedBytes(1, 3000L), "peer channel received unfreeze bytes");
    }
  }

  private static void verifyOutboundWriteSerializedOnOwnerEventLoop() throws Exception {
    LoopbackPair pair = openLoopback();
    ExecutorService callers = Executors.newFixedThreadPool(8);
    try {
      int totalWrites = 64;
      CountDownLatch done = new CountDownLatch(totalWrites);
      AtomicInteger inEventLoopCount = new AtomicInteger(0);
      AtomicReference<Thread> ownerThread = new AtomicReference<>();
      AtomicInteger threadMismatches = new AtomicInteger(0);

      for (int i = 0; i < totalWrites; i++) {
        byte[] frame = FrameCodec.packetBuffer(21984, OP_TRADE_CANCEL, new byte[] {(byte) i});
        callers.execute(
            () -> {
              boolean routed =
                  L094_OutboundAndDisconnectNotifyGuard.writeSerializedOnLoop(
                      pair.serverChannel,
                      () -> {
                        if (pair.serverChannel.eventLoop().inEventLoop()) {
                          inEventLoopCount.incrementAndGet();
                        }
                        Thread current = Thread.currentThread();
                        ownerThread.compareAndSet(null, current);
                        if (ownerThread.get() != current) {
                          threadMismatches.incrementAndGet();
                        }
                        WriteBatchScope.write(pair.serverChannel, frame);
                        done.countDown();
                      });
              check(routed, "off-loop write routed to owner EventLoop");
            });
      }

      check(done.await(5, TimeUnit.SECONDS), "all 64 off-loop writes executed");
      check(inEventLoopCount.get() == totalWrites, "100% writes ran on owner EventLoop");
      check(threadMismatches.get() == 0, "all writes serialized on single owner thread");
      check(pair.awaitReceivedBytes(totalWrites, 5000L), "client received serialized frames");

      pair.serverChannel.close().sync();
      boolean closedResult =
          L094_OutboundAndDisconnectNotifyGuard.writeSerializedOnLoop(
              pair.serverChannel, () -> {});
      check(!closedResult, "inactive channel rejected cleanly");
      System.out.println(
          "OK outboundLoopSerialization: writes="
              + totalWrites
              + " inEventLoop="
              + inEventLoopCount.get()
              + " threadMismatches=0");
    } finally {
      callers.shutdownNow();
      pair.close();
    }
  }

  private static void verify64WayDisconnectDbWriteOffloadLatencyAndOrder() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l094-db-offload-");
    ExecutorService dbWriter =
        L094_OutboundAndDisconnectNotifyGuard.newBoundedDisconnectDbExecutor(128);
    try (Database db = new Database(dir.resolve("pvp_disconnect.db").toString(), SoloBalance.VANILLA)) {
      exec(db, "CREATE TABLE disconnect_audit (seq INTEGER PRIMARY KEY, char_id INTEGER NOT NULL)");
      List<Integer> observedOrder = Collections.synchronizedList(new ArrayList<>());
      CountDownLatch done = new CountDownLatch(CONCURRENT_DISCONNECTS);
      AtomicLong maxSingleSubmitNanos = new AtomicLong(0L);

      long totalStart = System.nanoTime();
      for (int i = 0; i < CONCURRENT_DISCONNECTS; i++) {
        int seq = i;
        long t0 = System.nanoTime();
        boolean accepted =
            L094_OutboundAndDisconnectNotifyGuard.offloadDisconnectDbWrite(
                dbWriter,
                () -> {
                  recordDisconnectAudit(db, seq, 1000 + seq);
                  observedOrder.add(seq);
                  done.countDown();
                });
        long singleElapsed = System.nanoTime() - t0;
        maxSingleSubmitNanos.accumulateAndGet(singleElapsed, Math::max);
        check(accepted, "disconnect DB task accepted seq=" + seq);
      }
      long totalSubmitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - totalStart);
      double maxSingleMs = maxSingleSubmitNanos.get() / 1_000_000.0;

      check(maxSingleMs < 5.0, "EventLoop offload callback < 5ms (actual=" + maxSingleMs + "ms)");
      check(done.await(10, TimeUnit.SECONDS), "all 64 SQLite disconnect writes finished");
      check(observedOrder.size() == CONCURRENT_DISCONNECTS, "64 tasks executed");
      for (int i = 0; i < CONCURRENT_DISCONNECTS; i++) {
        check(observedOrder.get(i) == i, "FIFO order preserved at index " + i);
      }
      check(
          scalar(db, "SELECT count(*) FROM disconnect_audit") == CONCURRENT_DISCONNECTS,
          "all 64 disconnect SQLite rows persisted");

      verifyOffloadFaultIsolationAndBackpressure(dbWriter);
      System.out.println(
          "OK disconnectDbOffload: tasks=64 totalSubmitMs="
              + totalSubmitMs
              + " maxCallbackMs="
              + String.format(java.util.Locale.ROOT, "%.3f", maxSingleMs)
              + " fifoOrder=100%");
    } finally {
      dbWriter.shutdownNow();
      deleteTree(dir);
    }
  }

  private static void verifyOffloadFaultIsolationAndBackpressure(ExecutorService dbWriter)
      throws Exception {
    CountDownLatch afterFault = new CountDownLatch(1);
    check(
        L094_OutboundAndDisconnectNotifyGuard.offloadDisconnectDbWrite(
            dbWriter,
            () -> {
              throw new IllegalStateException("simulated sqlite failure");
            }),
        "faulting task accepted");
    check(
        L094_OutboundAndDisconnectNotifyGuard.offloadDisconnectDbWrite(
            dbWriter, afterFault::countDown),
        "follow-up task accepted after fault");
    check(afterFault.await(3, TimeUnit.SECONDS), "worker survived task exception");

    ExecutorService tiny = L094_OutboundAndDisconnectNotifyGuard.newBoundedDisconnectDbExecutor(1);
    CountDownLatch blocker = new CountDownLatch(1);
    try {
      check(
          L094_OutboundAndDisconnectNotifyGuard.offloadDisconnectDbWrite(
              tiny, () -> awaitQuietly(blocker)),
          "tiny active task accepted");
      check(
          L094_OutboundAndDisconnectNotifyGuard.offloadDisconnectDbWrite(tiny, () -> {}),
          "tiny queued task accepted");
      check(
          !L094_OutboundAndDisconnectNotifyGuard.offloadDisconnectDbWrite(tiny, () -> {}),
          "overflow task cleanly rejected");
    } finally {
      blocker.countDown();
      tiny.shutdownNow();
    }
  }

  private static void recordDisconnectAudit(Database db, int seq, int charId) {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("INSERT INTO disconnect_audit(seq,char_id) VALUES(?,?)")) {
      ps.setInt(1, seq);
      ps.setInt(2, charId);
      ps.executeUpdate();
    } catch (Exception ex) {
      throw new IllegalStateException("SQLite write failed seq=" + seq, ex);
    }
  }

  private static void initTradeSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, "
              + "dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute(
          "INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),"
              + "(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute(
          "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, "
              + "character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, "
              + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, "
              + "durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, "
              + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, "
              + "InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, "
              + "Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, "
              + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute(
          "INSERT INTO game_character(id,name,gold,dia,level) "
              + "VALUES (1,'Alice',10000,500,60),(2,'Bob',8000,300,60)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,"
              + "Grade,MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',"
              + "60,'RARE',1)");
      EnchantService.ensureSchema(conn);
    }
  }

  private static void seedItem(Database db, long ownerId, int slot, long uid) throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
            + "enhance_level,option_choice) VALUES("
            + ownerId + "," + (500 + slot) + "," + slot + "," + uid
            + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,7,'ATK+7')");
  }

  private static long totalGold(Database db) throws Exception {
    return scalar(db, "SELECT coalesce(sum(gold), 0) FROM game_character");
  }

  private static long totalDia(Database db) throws Exception {
    return scalar(db, "SELECT coalesce(sum(dia), 0) FROM game_character");
  }

  private static long countPendingEscrows(Database db) throws Exception {
    long heldItems = scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE state='HELD'");
    long heldCurr = scalar(db, "SELECT count(*) FROM trade_escrow_currency WHERE state='HELD'");
    long activeSess =
        scalar(
            db,
            "SELECT count(*) FROM trade_sessions WHERE status IN ('PENDING','OPEN','FIRST_CONFIRMED')");
    return heldItems + heldCurr + activeSess;
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(java.util.Comparator.reverseOrder()).forEach(ChaosNetworkPartitionDropTest::deleteOne);
    } catch (Exception ex) {
      System.err.println("[L094-test] temp walk skipped: " + root + " (" + ex.getMessage() + ")");
    }
  }

  private static void deleteOne(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (Exception ex) {
      System.err.println("[L094-test] temp delete skipped: " + path + " (" + ex.getMessage() + ")");
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("Assertion failed: " + label);
    }
    checks++;
  }

  private static LoopbackPair openLoopback() throws Exception {
    EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    EventLoopGroup worker = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
    AtomicReference<Channel> acceptedRef = new AtomicReference<>();
    CountDownLatch acceptedLatch = new CountDownLatch(1);
    AtomicInteger receivedBytes = new AtomicInteger(0);

    Channel serverBind = new ServerBootstrap()
        .group(boss, worker)
        .channel(NioServerSocketChannel.class)
        .childHandler(new ChannelInitializer<SocketChannel>() {
          @Override
          protected void initChannel(SocketChannel ch) {
            acceptedRef.set(ch);
            acceptedLatch.countDown();
          }
        })
        .bind("127.0.0.1", 0)
        .sync()
        .channel();

    int port = ((InetSocketAddress) serverBind.localAddress()).getPort();
    Channel client = connectCountingClient(worker, port, receivedBytes);
    check(acceptedLatch.await(3, TimeUnit.SECONDS), "loopback server accepted client");
    return new LoopbackPair(boss, worker, serverBind, acceptedRef.get(), client, receivedBytes);
  }

  private static Channel connectCountingClient(
      EventLoopGroup worker, int port, AtomicInteger receivedBytes) throws Exception {
    return new Bootstrap()
        .group(worker)
        .channel(NioSocketChannel.class)
        .handler(new ChannelInitializer<SocketChannel>() {
          @Override
          protected void initChannel(SocketChannel ch) {
            ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                if (msg instanceof ByteBuf buf) {
                  receivedBytes.addAndGet(buf.readableBytes());
                  buf.release();
                }
              }
            });
          }
        })
        .connect("127.0.0.1", port)
        .sync()
        .channel();
  }

  private record LoopbackPair(
      EventLoopGroup boss,
      EventLoopGroup worker,
      Channel serverBind,
      Channel serverChannel,
      Channel clientChannel,
      AtomicInteger receivedBytes)
      implements AutoCloseable {
    boolean awaitReceivedBytes(int minBytes, long timeoutMs) throws InterruptedException {
      long deadline = System.currentTimeMillis() + timeoutMs;
      while (System.currentTimeMillis() < deadline) {
        if (receivedBytes.get() >= minBytes) {
          return true;
        }
        Thread.sleep(10L);
      }
      return receivedBytes.get() >= minBytes;
    }

    @Override
    public void close() {
      clientChannel.close();
      serverChannel.close();
      serverBind.close();
      worker.shutdownGracefully(0, 1, TimeUnit.SECONDS);
      boss.shutdownGracefully(0, 1, TimeUnit.SECONDS);
    }
  }
}
