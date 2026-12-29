// 【模块职责】拥有一次普通服务端监听生命周期，释放已创建的线程、调度器、连接和数据库。
// 【上下游】Bootstrap 完成自有静态数据初始化后调用；仍按原顺序预载、监听及交接本机退出。
// 【线程模型与不变量】只有启动线程创建资源；退出钩子与正常控制信号共用幂等关闭。
// 【安全修改指南】不改变任何端口、身份、协议及服务开关；改后跑隔离真三端口和失败清理。
package org.jfzr;

import io.netty.channel.EventLoopGroup;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.handler.WorldStatusHandler;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.net.TcpService;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ServerListenerRun implements AutoCloseable {
  public static final String AUCTION_EXPIRY_SCHEDULER_PROP = "jfzr.p9.auction.expiryScheduler";
  public static final String AUCTION_EXPIRY_INTERVAL_PROP = "jfzr.p9.auction.expiryIntervalSec";
  private static final long DEFAULT_AUCTION_EXPIRY_INTERVAL_SEC = 30L;
  private static final long MIN_AUCTION_EXPIRY_INTERVAL_SEC = 5L;
  private static final Logger log = LoggerFactory.getLogger(Bootstrap.class);
  private final ServerConfig config;
  private final GameContext context;
  private final ArrayList<TcpService> listeners = new ArrayList<>();
  private final CountDownLatch shutdownSignal = new CountDownLatch(1);
  private final AtomicBoolean closing = new AtomicBoolean();
  private EventLoopGroup boss, worker;
  private SqliteWriteBatchEngine lane;
  private BuffTickScheduler buffScheduler;
  private MonsterAiScheduler aiScheduler;
  private AuctionExpiryScheduler auctionExpiryScheduler;
  private ScheduledExecutorService tradeExpiryScheduler;
  private LauncherApi launcher;

  private ServerListenerRun(ServerConfig config, GameContext context) {
    this.config = config;
    this.context = context;
  }

  public static boolean isAuctionExpirySchedulerEnabled() {
    return Boolean.parseBoolean(System.getProperty(AUCTION_EXPIRY_SCHEDULER_PROP, "true"));
  }

  public static long auctionExpiryIntervalSec() {
    long raw = Long.getLong(AUCTION_EXPIRY_INTERVAL_PROP, DEFAULT_AUCTION_EXPIRY_INTERVAL_SEC);
    return Math.max(MIN_AUCTION_EXPIRY_INTERVAL_SEC, raw);
  }

  public static AuctionExpiryScheduler startAuctionExpirySchedulerIfEnabled(Database db) {
    if (!isAuctionExpirySchedulerEnabled()) {
      return null;
    }
    var scheduler = new AuctionExpiryScheduler(db, auctionExpiryIntervalSec());
    scheduler.start();
    return scheduler;
  }

  static void run(ServerConfig config, GameContext context, boolean endgame,
      boolean buff, boolean ai, boolean auctionExpiry, long auctionExpiryIntervalSec) throws Exception {
    try (var runtime = new ServerListenerRun(config, context)) {
      runtime.start(endgame, buff, ai, auctionExpiry, auctionExpiryIntervalSec);
      runtime.awaitShutdown();
    }
  }

  private void start(boolean endgame, boolean buff, boolean ai,
      boolean auctionExpiry, long auctionExpiryIntervalSec) throws Exception {
    context.preloadStages();
    boss = TcpService.createSharedBoss();
    worker = TcpService.createSharedWorker();
    listeners.add(new TcpService(config.bindAddress(), config.worldStatusPort(), Stage.WORLD_STATUS,
        new WorldStatusHandler(context), context, boss, worker));
    listeners.add(new TcpService(config.bindAddress(), config.gatewayPort(), Stage.GATEWAY,
        new GatewayHandler(context), context, boss, worker));
    if (endgame && context.database().solo().enabled()) {
      lane = new SqliteWriteBatchEngine(context.database(), 5, 2);
    }
    listeners.add(new TcpService(config.bindAddress(), config.gamePort(), Stage.GAME,
        new GameHandler(context, lane), context, boss, worker));
    startSchedulers(buff, ai, auctionExpiry, auctionExpiryIntervalSec);
    for (TcpService listener : listeners) {
      listener.start();
    }
    if (Boolean.getBoolean("jfzr.launcher.enabled")) {
      launcher = new LauncherApi(context);
    }
  }

  private void startSchedulers(
      boolean buff, boolean ai, boolean auctionExpiry, long auctionExpiryIntervalSec) {
    if (buff) {
      buffScheduler = new BuffTickScheduler(this::broadcast, null);
      org.jfzr.feature.P12CombatReports.bindDefaultBuffScheduler(buffScheduler);
      buffScheduler.start();
    }
    if (ai) {
      aiScheduler = new MonsterAiScheduler(() -> MonsterAiScheduler.TargetSnapshot.NONE,
          null, this::broadcast);
      aiScheduler.start();
    }
    if (auctionExpiry) {
      auctionExpiryScheduler =
          new AuctionExpiryScheduler(context.database(), auctionExpiryIntervalSec);
      auctionExpiryScheduler.start();
    }
    long pendingTtl = TradeTransactionService.pendingTtlSec();
    long openTtl = TradeTransactionService.openTtlSec();
    tradeExpiryScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
      Thread thread = new Thread(runnable, "trade-expiry-sweep");
      thread.setDaemon(true);
      return thread;
    });
    tradeExpiryScheduler.scheduleWithFixedDelay(
        () -> sweepStaleTrades(pendingTtl, openTtl), 30L, 30L, TimeUnit.SECONDS);
  }

  private void sweepStaleTrades(long pendingTtl, long openTtl) {
    try {
      var report = TradeTransactionService.expireStaleSessions(
          context.database(), Instant.now().getEpochSecond(), pendingTtl, openTtl);
      if (report.sessionsRolledBack() > 0) {
        log.info("[trade] expired stale sessions={} items={} gold={} dia={}",
            report.sessionsRolledBack(), report.itemsReturned(),
            report.goldReturned(), report.diaReturned());
      }
    } catch (Exception failure) {
      log.warn("[trade] stale session sweep failed: {}", failure.getMessage());
    }
  }

  private void broadcast(Packet packet) {
    if (packet == null) {
      return;
    }
    for (var session : context.sessions().byStage(Stage.GAME)) {
      if (session.characterId() > 0 && session.channel() != null && session.channel().isActive()) {
        context.sendPacket(session, packet);
      }
    }
  }

  private void awaitShutdown() throws Exception {
    Runtime.getRuntime().addShutdownHook(new Thread(this::close, "server-shutdown"));
    log.info("服务端就绪。客户端 systemconfig 请指向 gateway={}:{}",
        config.advertiseHost(), config.gatewayPort());
    log.info("当前 opcode 待实现清单: {}", context.unhandledOpcodes());
    reportHeap();
    String controlFile = System.getProperty("jfzr.control.file", "");
    try (var console = org.jfzr.admin.AdminControlPlane.configured(
            context.database(), context.sessions(), lane);
        LocalControl control = controlFile.isBlank()
            ? null : new LocalControl(controlFile, shutdownSignal::countDown)) {
      shutdownSignal.await();
    }
  }

  private static void reportHeap() throws Exception {
    if (!Boolean.getBoolean("jfzr.p9.heapInfo")) {
      return;
    }
    // Same local JVM diagnostic as before; it opens no separate listener.
    var commands = java.lang.management.ManagementFactory.getPlatformMBeanServer();
    var object = new javax.management.ObjectName("com.sun.management:type=DiagnosticCommand");
    Object info = commands.invoke(object, "gcHeapInfo", new Object[] {new String[0]},
        new String[] {String[].class.getName()});
    log.info("P9_HEAP {}", info);
  }

  @Override
  public void close() {
    if (!closing.compareAndSet(false, true)) {
      return;
    }
    log.info("收到退出信号，正在关闭 ...");
    try {
      stopSchedulers();
      context.stopReturneeExitObservations();
      listeners.forEach(TcpService::close);
      TcpService.shutdownGroup(boss);
      TcpService.shutdownGroup(worker);
      if (launcher != null) {
        launcher.close();
      }
      releaseLane();
      context.close();
    } finally {
      shutdownSignal.countDown();
    }
  }

  private void stopSchedulers() {
    org.jfzr.handler.CombatActionRouter.clearCombatReportListener();
    org.jfzr.admin.LiveGmOperator.setGlobalNoticeBroadcaster(null);
    if (auctionExpiryScheduler != null) {
      auctionExpiryScheduler.close();
    }
    if (aiScheduler != null) {
      aiScheduler.close();
    }
    if (buffScheduler != null) {
      buffScheduler.close();
      org.jfzr.feature.P12CombatReports.bindDefaultBuffScheduler(null);
    }
    if (tradeExpiryScheduler != null) {
      tradeExpiryScheduler.shutdownNow();
      tradeExpiryScheduler = null;
    }
  }

  private void releaseLane() {
    if (lane == null) {
      return;
    }
    try {
      lane.close();
    } catch (java.sql.SQLException laneCloseFailure) {
      log.warn("P9 lane close", laneCloseFailure);
    }
  }

  public static final class AuctionExpiryScheduler implements AutoCloseable {
    private static final Logger schedulerLog =
        LoggerFactory.getLogger(AuctionExpiryScheduler.class);
    private static final AtomicInteger threadSeq = new AtomicInteger(1);
    private final Database db;
    private final long intervalSec;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile ScheduledExecutorService executor;
    private volatile ScheduledFuture<?> task;

    public AuctionExpiryScheduler(Database db, long intervalSec) {
      this.db = db;
      this.intervalSec = Math.max(MIN_AUCTION_EXPIRY_INTERVAL_SEC, intervalSec);
    }

    public long intervalSec() {
      return intervalSec;
    }

    public boolean isRunning() {
      return running.get();
    }

    public synchronized void start() {
      if (!running.compareAndSet(false, true)) {
        return;
      }
      ScheduledExecutorService pool =
          Executors.newSingleThreadScheduledExecutor(this::newDaemonThread);
      this.executor = pool;
      this.task =
          pool.scheduleWithFixedDelay(this::safeTick, 0L, intervalSec, TimeUnit.SECONDS);
    }

    public synchronized void stop() {
      if (!running.compareAndSet(true, false)) {
        return;
      }
      ScheduledFuture<?> currentTask = this.task;
      this.task = null;
      if (currentTask != null) {
        currentTask.cancel(false);
      }
      ScheduledExecutorService pool = this.executor;
      this.executor = null;
      if (pool == null) {
        return;
      }
      pool.shutdownNow();
      try {
        pool.awaitTermination(2L, TimeUnit.SECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        schedulerLog.warn("[auction] Interrupted while stopping AuctionExpiryScheduler");
      }
    }

    @Override
    public void close() {
      stop();
    }

    private void safeTick() {
      if (!Phase9Auction.isEnabled()) {
        return;
      }
      try {
        Phase9Auction.ExpiryReport report =
            Phase9Auction.settleExpiredListings(db, Instant.now().getEpochSecond());
        if (report.expiredReturned() > 0 || report.wonSettled() > 0) {
          schedulerLog.info(
              "[auction] Settled expired listings: returned={} won={} fees={}",
              report.expiredReturned(), report.wonSettled(), report.totalFees());
        }
      } catch (Exception failure) {
        schedulerLog.warn(
            "[auction] Expiry settlement tick failed: {}", failure.getMessage(), failure);
      }
    }

    private Thread newDaemonThread(Runnable runnable) {
      Thread thread = new Thread(runnable, "jfzr-auction-expiry-" + threadSeq.getAndIncrement());
      thread.setDaemon(true);
      return thread;
    }
  }
}
