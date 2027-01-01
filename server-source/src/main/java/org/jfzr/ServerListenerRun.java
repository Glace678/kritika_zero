// 【模块职责】拥有一次普通服务端监听生命周期，释放已创建的线程、调度器、连接和数据库。
// 【上下游】Bootstrap 完成自有静态数据初始化后调用；仍按原顺序预载、监听及交接本机退出。
// 【线程模型与不变量】只有启动线程创建资源；退出钩子与正常控制信号共用幂等关闭。
// 【安全修改指南】不改变任何端口、身份、协议及服务开关；改后跑隔离真三端口和失败清理。
package org.jfzr;

import io.netty.channel.EventLoopGroup;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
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
  private static final Logger log = LoggerFactory.getLogger(ServerListenerRun.class);
  private final ServerConfig config;
  private final GameContext context;
  private final List<TcpService> listeners = new CopyOnWriteArrayList<>();
  private final CountDownLatch shutdownSignal = new CountDownLatch(1);
  private final AtomicBoolean closing = new AtomicBoolean();
  private final AtomicBoolean shutdownHookRegistered = new AtomicBoolean();
  private final Object controlLifecycleLock = new Object();
  private volatile Consumer<String> closeStepListener;
  private volatile EventLoopGroup boss, worker;
  private volatile SqliteWriteBatchEngine lane;
  private volatile BuffTickScheduler buffScheduler;
  private volatile MonsterAiScheduler aiScheduler;
  private volatile AuctionExpiryScheduler auctionExpiryScheduler;
  private volatile ScheduledExecutorService tradeExpiryScheduler;
  private volatile org.jfzr.redteam.guards.L099_WalCheckpointWatchdogGuard walWatchdog;
  private volatile LauncherApi launcher;
  private volatile org.jfzr.admin.AdminControlPlane console;
  private volatile LocalControl control;
  private volatile AutoCloseable guardian;
  private final SaveGuardianService sharedGuardian;
  private volatile Thread shutdownHook;

  @FunctionalInterface
  private interface ThrowingClose {
    void close() throws Exception;
  }

  ServerListenerRun(ServerConfig config, GameContext context, AutoCloseable guardian) {
    this(config, context, guardian, null);
  }

  ServerListenerRun(
      ServerConfig config,
      GameContext context,
      AutoCloseable guardian,
      SaveGuardianService sharedGuardian) {
    this.config = config;
    this.context = context;
    this.guardian = guardian;
    this.sharedGuardian = sharedGuardian;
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
    run(config, context, endgame, buff, ai, auctionExpiry, auctionExpiryIntervalSec, null);
  }

  static void run(ServerConfig config, GameContext context, boolean endgame,
      boolean buff, boolean ai, boolean auctionExpiry, long auctionExpiryIntervalSec,
      AutoCloseable guardian) throws Exception {
    run(config, context, endgame, buff, ai, auctionExpiry, auctionExpiryIntervalSec, guardian, null);
  }

  static void run(ServerConfig config, GameContext context, boolean endgame,
      boolean buff, boolean ai, boolean auctionExpiry, long auctionExpiryIntervalSec,
      AutoCloseable guardian, SaveGuardianService sharedGuardian) throws Exception {
    try (var runtime = new ServerListenerRun(config, context, guardian, sharedGuardian)) {
      runtime.start(endgame, buff, ai, auctionExpiry, auctionExpiryIntervalSec);
      runtime.awaitShutdown();
    }
  }

  public void setCloseStepListener(Consumer<String> listener) {
    this.closeStepListener = listener;
  }

  void start(boolean endgame, boolean buff, boolean ai,
      boolean auctionExpiry, long auctionExpiryIntervalSec) throws Exception {
    registerShutdownHookOnce();
    AdminControlPlane.ensureHttpTimeoutsConfigured();
    context.preloadStages();
    if (closing.get()) {
      return;
    }
    boss = TcpService.createSharedBoss();
    worker = TcpService.createSharedWorker();
    listeners.add(new TcpService(config.bindAddress(), config.worldStatusPort(), Stage.WORLD_STATUS,
        new WorldStatusHandler(context), context, boss, worker));
    listeners.add(new TcpService(config.bindAddress(), config.gatewayPort(), Stage.GATEWAY,
        new GatewayHandler(context), context, boss, worker));
    if (endgame && context.database().solo().enabled()) {
      lane = org.jfzr.redteam.guards.L099_SqliteBatchBackpressureGuard.sharedEngineFor(
          context.database(), 5, 2);
    }
    listeners.add(new TcpService(config.bindAddress(), config.gamePort(), Stage.GAME,
        new GameHandler(context, lane), context, boss, worker));
    for (TcpService listener : listeners) {
      if (closing.get()) {
        return;
      }
      listener.start();
    }
    if (closing.get()) {
      return;
    }
    org.jfzr.runtime.p18.RuntimeTelemetry.startIfRequested();
    startSchedulers(buff, ai, auctionExpiry, auctionExpiryIntervalSec);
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
    walWatchdog =
        org.jfzr.redteam.guards.L099_WalCheckpointWatchdogGuard.startDefaultIfEnabled(
            context.database());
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

  private void registerShutdownHookOnce() {
    synchronized (controlLifecycleLock) {
      if (shutdownHook != null || closing.get()) {
        return;
      }
      Thread hook = new Thread(this::close, "server-shutdown");
      try {
        Runtime.getRuntime().addShutdownHook(hook);
        shutdownHook = hook;
      } catch (IllegalStateException shuttingDown) {
        log.debug("JVM 正在退出，跳过注册 server-shutdown 钩子");
      }
    }
  }

  private boolean publishConsole(org.jfzr.admin.AdminControlPlane created) {
    boolean accepted;
    synchronized (controlLifecycleLock) {
      accepted = !closing.get();
      if (accepted) {
        console = created;
      }
    }
    if (!accepted) {
      closeStep("admin-console-late", () -> closeIfPresent(created));
    }
    return accepted;
  }

  private boolean publishControl(LocalControl created) {
    boolean accepted;
    synchronized (controlLifecycleLock) {
      accepted = !closing.get();
      if (accepted) {
        control = created;
      }
    }
    if (!accepted) {
      closeStep("local-control-late", () -> closeIfPresent(created));
    }
    return accepted;
  }

  void awaitShutdown() throws Exception {
    registerShutdownHookOnce();
    log.info("服务端就绪。客户端 systemconfig 请指向 gateway={}:{}",
        config.advertiseHost(), config.gatewayPort());
    log.info("当前 opcode 待实现清单: {}", context.unhandledOpcodes());
    reportHeap();
    if (closing.get()) {
      return;
    }
    var createdConsole = org.jfzr.admin.AdminControlPlane.configured(
        context.database(), context.sessions(), lane, sharedGuardian);
    if (!publishConsole(createdConsole)) {
      return;
    }
    String controlFile = System.getProperty("jfzr.control.file", "");
    if (!controlFile.isBlank()) {
      LocalControl createdControl = new LocalControl(controlFile, shutdownSignal::countDown);
      if (!publishControl(createdControl)) {
        return;
      }
    }
    shutdownSignal.await();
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
    LocalControl activeControl;
    org.jfzr.admin.AdminControlPlane activeConsole;
    synchronized (controlLifecycleLock) {
      if (!closing.compareAndSet(false, true)) {
        return;
      }
      activeControl = control;
      control = null;
      activeConsole = console;
      console = null;
    }
    log.info("收到退出信号，正在关闭 ...");
    try {
      // 阶段 1（先停入流）：关闭本地控制、管理面、启动器 HTTP 与 TCP 监听及 Netty 事件循环。
      closeStep("local-control", () -> closeIfPresent(activeControl));
      closeStep("admin-console", () -> closeIfPresent(activeConsole));
      closeStep("launcher-api", () -> closeIfPresent(launcher));
      closeListenersAndGroups();
      // 阶段 2（排空业务与停止调度器）：入流已停，安全卸载静态回调与后台调度器。
      stopSchedulers();
      closeStep("returnee-observations", () -> {
        if (context != null) {
          context.stopReturneeExitObservations();
        }
      });
      // 阶段 3（落盘刷出与释放底层资源）：刷空批写队列、落盘守护快照、关闭数据库上下文。
      closeStep("sqlite-write-lane", this::releaseLane);
      closeStep("save-guardian", () -> closeIfPresent(guardian));
      closeStep("game-context", () -> closeIfPresent(context));
    } finally {
      shutdownSignal.countDown();
      unregisterShutdownHook();
    }
  }

  private void closeStep(String name, ThrowingClose action) {
    Consumer<String> listener = closeStepListener;
    if (listener != null) {
      try {
        listener.accept(name);
      } catch (Exception failure) {
        log.debug("关闭步骤观察器 {} 异常: {}", name, failure.getMessage());
      }
    }
    try {
      action.close();
    } catch (Exception failure) {
      log.warn("关闭步骤 {} 失败: {}", name, failure.getMessage(), failure);
    }
  }

  private static void closeIfPresent(AutoCloseable resource) throws Exception {
    if (resource != null) {
      resource.close();
    }
  }

  private void closeListenersAndGroups() {
    for (int i = 0; i < listeners.size(); i++) {
      TcpService listener = listeners.get(i);
      closeStep("tcp-listener-" + i, listener::close);
    }
    closeStep("netty-boss", () -> TcpService.shutdownGroup(boss));
    closeStep("netty-worker", () -> TcpService.shutdownGroup(worker));
  }

  private void unregisterShutdownHook() {
    Thread hook = shutdownHook;
    if (hook == null || Thread.currentThread() == hook) {
      return;
    }
    try {
      Runtime.getRuntime().removeShutdownHook(hook);
    } catch (IllegalStateException shuttingDown) {
      log.debug("JVM 正在退出，跳过注销 server-shutdown 钩子");
    }
  }

  private void stopSchedulers() {
    closeStep("combat-report-listener", org.jfzr.handler.CombatActionRouter::clearCombatReportListener);
    closeStep("gm-notice-broadcaster", () -> org.jfzr.admin.LiveGmOperator.setGlobalNoticeBroadcaster(null));
    AuctionExpiryScheduler auction = auctionExpiryScheduler;
    if (auction != null) {
      closeStep("auction-expiry-scheduler", auction::close);
    }
    MonsterAiScheduler ai = aiScheduler;
    if (ai != null) {
      closeStep("monster-ai-scheduler", ai::close);
    }
    BuffTickScheduler buff = buffScheduler;
    if (buff != null) {
      closeStep("buff-scheduler", buff::close);
      closeStep("combat-reports-buff-unbind",
          () -> org.jfzr.feature.P12CombatReports.bindDefaultBuffScheduler(null));
    }
    ScheduledExecutorService trade = tradeExpiryScheduler;
    tradeExpiryScheduler = null;
    if (trade != null) {
      closeStep("trade-expiry-scheduler", () -> stopTradeExpiryScheduler(trade));
    }
    var watchdog = walWatchdog;
    walWatchdog = null;
    if (watchdog != null) {
      closeStep("wal-checkpoint-watchdog", watchdog::close);
    }
  }

  private static void stopTradeExpiryScheduler(ScheduledExecutorService scheduler) {
    scheduler.shutdownNow();
    try {
      scheduler.awaitTermination(2L, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      log.warn("[trade] Interrupted while stopping tradeExpiryScheduler");
    }
  }

  private void releaseLane() {
    lane = null;
    if (context == null || context.database() == null) {
      return;
    }
    try {
      org.jfzr.redteam.guards.L099_SqliteBatchBackpressureGuard.releaseSharedEngine(
          context.database());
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
