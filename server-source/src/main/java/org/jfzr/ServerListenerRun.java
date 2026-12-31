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
  private final Object controlLifecycleLock = new Object();
  private volatile Consumer<String> closeStepListener;
  private volatile EventLoopGroup boss, worker;
  private volatile SqliteWriteBatchEngine lane;
  private volatile BuffTickScheduler buffScheduler;
  private volatile MonsterAiScheduler aiScheduler;
  private volatile AuctionExpiryScheduler auctionExpiryScheduler;
  private volatile ScheduledExecutorService tradeExpiryScheduler;
  private volatile LauncherApi launcher;
  private volatile org.jfzr.admin.AdminControlPlane console;
  private volatile LocalControl control;
  private boolean telemetryStarted;
  private volatile AutoCloseable guardian;
  private final SaveGuardianService sharedGuardian;
  private volatile Thread shutdownHook;

  private record ShutdownSnapshot(
      LocalControl control,
      org.jfzr.admin.AdminControlPlane console,
      LauncherApi launcher,
      List<TcpService> listeners,
      EventLoopGroup boss,
      EventLoopGroup worker,
      boolean telemetryStarted,
      AuctionExpiryScheduler auctionExpiryScheduler,
      MonsterAiScheduler aiScheduler,
      BuffTickScheduler buffScheduler,
      ScheduledExecutorService tradeExpiryScheduler,
      SqliteWriteBatchEngine lane) {}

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
    if (closing.get()) {
      return;
    }
    AdminControlPlane.ensureHttpTimeoutsConfigured();
    try {
      context.preloadStages();
    } catch (Exception failure) {
      if (closing.get()) {
        return;
      }
      throw failure;
    }
    if (closing.get()) {
      return;
    }
    SqliteWriteBatchEngine createdLane = createAndPublishLane(endgame);
    if (closing.get()) {
      return;
    }
    if (!startAndPublishNetwork(createdLane)) {
      return;
    }
    if (!publishTelemetry(org.jfzr.runtime.p18.RuntimeTelemetry.startIfRequested())) {
      return;
    }
    if (!startSchedulers(buff, ai, auctionExpiry, auctionExpiryIntervalSec)) {
      return;
    }
    if (Boolean.getBoolean("jfzr.launcher.enabled") && !closing.get()) {
      LauncherApi createdLauncher;
      try {
        createdLauncher = new LauncherApi(context);
      } catch (Exception failure) {
        if (closing.get()) {
          return;
        }
        throw failure;
      }
      publishLauncher(createdLauncher);
    }
  }

  private SqliteWriteBatchEngine createAndPublishLane(boolean endgame) throws Exception {
    if (!endgame || !context.database().solo().enabled() || closing.get()) {
      return null;
    }
    SqliteWriteBatchEngine created;
    try {
      created = new SqliteWriteBatchEngine(context.database(), 5, 2);
    } catch (Exception failure) {
      if (closing.get()) {
        return null;
      }
      throw failure;
    }
    return publishLane(created) ? created : null;
  }

  private boolean startAndPublishNetwork(SqliteWriteBatchEngine sharedLane) throws Exception {
    if (closing.get()) {
      return false;
    }
    EventLoopGroup createdBoss = TcpService.createSharedBoss();
    EventLoopGroup createdWorker = null;
    java.util.ArrayList<TcpService> startedListeners = new java.util.ArrayList<>(3);
    try {
      createdWorker = TcpService.createSharedWorker();
      List<TcpService> candidates = List.of(
          new TcpService(config.bindAddress(), config.worldStatusPort(), Stage.WORLD_STATUS,
              new WorldStatusHandler(context), context, createdBoss, createdWorker),
          new TcpService(config.bindAddress(), config.gatewayPort(), Stage.GATEWAY,
              new GatewayHandler(context), context, createdBoss, createdWorker),
          new TcpService(config.bindAddress(), config.gamePort(), Stage.GAME,
              new GameHandler(context, sharedLane), context, createdBoss, createdWorker));
      for (TcpService candidate : candidates) {
        if (closing.get()) {
          destroyUnpublishedNetwork(startedListeners, createdBoss, createdWorker, "late");
          return false;
        }
        candidate.start();
        startedListeners.add(candidate);
      }
    } catch (Exception failure) {
      destroyUnpublishedNetwork(startedListeners, createdBoss, createdWorker, "failed");
      if (closing.get()) {
        return false;
      }
      throw failure;
    }
    boolean accepted;
    synchronized (controlLifecycleLock) {
      accepted = !closing.get();
      if (accepted) {
        boss = createdBoss;
        worker = createdWorker;
        listeners.addAll(startedListeners);
      }
    }
    if (!accepted) {
      destroyUnpublishedNetwork(startedListeners, createdBoss, createdWorker, "late");
    }
    return accepted;
  }

  private void destroyUnpublishedNetwork(
      List<TcpService> startedListeners,
      EventLoopGroup createdBoss,
      EventLoopGroup createdWorker,
      String suffix) {
    for (int i = 0; i < startedListeners.size(); i++) {
      TcpService listener = startedListeners.get(i);
      closeStep("tcp-listener-" + i + "-" + suffix, listener::close);
    }
    closeStep("netty-boss-" + suffix, () -> TcpService.shutdownGroup(createdBoss));
    closeStep("netty-worker-" + suffix, () -> TcpService.shutdownGroup(createdWorker));
  }

  private boolean publishLane(SqliteWriteBatchEngine created) {
    boolean accepted;
    synchronized (controlLifecycleLock) {
      accepted = !closing.get();
      if (accepted) {
        lane = created;
      }
    }
    if (!accepted) {
      closeStep("sqlite-write-lane-late", () -> releaseLane(created));
    }
    return accepted;
  }

  private boolean publishTelemetry(boolean started) {
    boolean accepted;
    synchronized (controlLifecycleLock) {
      accepted = !closing.get();
      if (accepted && started) {
        telemetryStarted = true;
      }
    }
    if (!accepted && started) {
      closeStep("runtime-telemetry-late", org.jfzr.runtime.p18.RuntimeTelemetry::stop);
    }
    return accepted;
  }

  private boolean publishLauncher(LauncherApi created) {
    boolean accepted;
    synchronized (controlLifecycleLock) {
      accepted = !closing.get();
      if (accepted) {
        launcher = created;
      }
    }
    if (!accepted) {
      closeStep("launcher-api-late", () -> closeIfPresent(created));
    }
    return accepted;
  }

  private boolean startSchedulers(
      boolean buff, boolean ai, boolean auctionExpiry, long auctionExpiryIntervalSec) {
    if (buff && !startAndPublishBuffScheduler()) {
      return false;
    }
    if (ai && !startAndPublishAiScheduler()) {
      return false;
    }
    if (auctionExpiry && !startAndPublishAuctionScheduler(auctionExpiryIntervalSec)) {
      return false;
    }
    return startAndPublishTradeScheduler();
  }

  private boolean startAndPublishBuffScheduler() {
    if (closing.get()) {
      return false;
    }
    BuffTickScheduler created = new BuffTickScheduler(this::broadcast, null);
    created.start();
    boolean accepted;
    synchronized (controlLifecycleLock) {
      accepted = !closing.get();
      if (accepted) {
        buffScheduler = created;
        org.jfzr.feature.P12CombatReports.bindDefaultBuffScheduler(created);
      }
    }
    if (!accepted) {
      closeStep("buff-scheduler-late", created::close);
    }
    return accepted;
  }

  private boolean startAndPublishAiScheduler() {
    if (closing.get()) {
      return false;
    }
    MonsterAiScheduler created =
        new MonsterAiScheduler(() -> MonsterAiScheduler.TargetSnapshot.NONE, null, this::broadcast);
    created.start();
    boolean accepted;
    synchronized (controlLifecycleLock) {
      accepted = !closing.get();
      if (accepted) {
        aiScheduler = created;
      }
    }
    if (!accepted) {
      closeStep("monster-ai-scheduler-late", created::close);
    }
    return accepted;
  }

  private boolean startAndPublishAuctionScheduler(long auctionExpiryIntervalSec) {
    if (closing.get()) {
      return false;
    }
    AuctionExpiryScheduler created =
        new AuctionExpiryScheduler(context.database(), auctionExpiryIntervalSec);
    created.start();
    boolean accepted;
    synchronized (controlLifecycleLock) {
      accepted = !closing.get();
      if (accepted) {
        auctionExpiryScheduler = created;
      }
    }
    if (!accepted) {
      closeStep("auction-expiry-scheduler-late", created::close);
    }
    return accepted;
  }

  private boolean startAndPublishTradeScheduler() {
    if (closing.get()) {
      return false;
    }
    long pendingTtl = TradeTransactionService.pendingTtlSec();
    long openTtl = TradeTransactionService.openTtlSec();
    ScheduledExecutorService created = Executors.newSingleThreadScheduledExecutor(runnable -> {
      Thread thread = new Thread(runnable, "trade-expiry-sweep");
      thread.setDaemon(true);
      return thread;
    });
    created.scheduleWithFixedDelay(
        () -> sweepStaleTrades(pendingTtl, openTtl), 30L, 30L, TimeUnit.SECONDS);
    boolean accepted;
    synchronized (controlLifecycleLock) {
      accepted = !closing.get();
      if (accepted) {
        tradeExpiryScheduler = created;
      }
    }
    if (!accepted) {
      closeStep("trade-expiry-scheduler-late", () -> stopTradeExpiryScheduler(created));
    }
    return accepted;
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

  private ShutdownSnapshot beginClose() {
    synchronized (controlLifecycleLock) {
      if (!closing.compareAndSet(false, true)) {
        return null;
      }
      ShutdownSnapshot snapshot = new ShutdownSnapshot(
          control,
          console,
          launcher,
          List.copyOf(listeners),
          boss,
          worker,
          telemetryStarted,
          auctionExpiryScheduler,
          aiScheduler,
          buffScheduler,
          tradeExpiryScheduler,
          lane);
      control = null;
      console = null;
      launcher = null;
      listeners.clear();
      boss = null;
      worker = null;
      telemetryStarted = false;
      auctionExpiryScheduler = null;
      aiScheduler = null;
      buffScheduler = null;
      tradeExpiryScheduler = null;
      lane = null;
      return snapshot;
    }
  }

  @Override
  public void close() {
    ShutdownSnapshot snapshot = beginClose();
    if (snapshot == null) {
      return;
    }
    log.info("收到退出信号，正在关闭 ...");
    try {
      // 阶段 1（先停入流）：关闭本地控制、管理面、启动器 HTTP 与 TCP 监听及 Netty 事件循环。
      closeStep("local-control", () -> closeIfPresent(snapshot.control()));
      closeStep("admin-console", () -> closeIfPresent(snapshot.console()));
      closeStep("launcher-api", () -> closeIfPresent(snapshot.launcher()));
      closeListenersAndGroups(snapshot.listeners(), snapshot.boss(), snapshot.worker());
      // 阶段 2（排空业务与停止调度器）：入流已停，安全卸载静态回调与后台调度器。
      stopSchedulers(
          snapshot.auctionExpiryScheduler(),
          snapshot.aiScheduler(),
          snapshot.buffScheduler(),
          snapshot.tradeExpiryScheduler());
      if (snapshot.telemetryStarted()) {
        closeStep("runtime-telemetry", org.jfzr.runtime.p18.RuntimeTelemetry::stop);
      }
      closeStep("returnee-observations", () -> {
        if (context != null) {
          context.stopReturneeExitObservations();
        }
      });
      // 阶段 3（落盘刷出与释放底层资源）：刷空批写队列、落盘守护快照、关闭数据库上下文。
      closeStep("sqlite-write-lane", () -> releaseLane(snapshot.lane()));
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

  private void closeListenersAndGroups(
      List<TcpService> activeListeners, EventLoopGroup activeBoss, EventLoopGroup activeWorker) {
    for (int i = 0; i < activeListeners.size(); i++) {
      TcpService listener = activeListeners.get(i);
      closeStep("tcp-listener-" + i, listener::close);
    }
    closeStep("netty-boss", () -> TcpService.shutdownGroup(activeBoss));
    closeStep("netty-worker", () -> TcpService.shutdownGroup(activeWorker));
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

  private void stopSchedulers(
      AuctionExpiryScheduler auction,
      MonsterAiScheduler ai,
      BuffTickScheduler buff,
      ScheduledExecutorService trade) {
    closeStep("combat-report-listener", org.jfzr.handler.CombatActionRouter::clearCombatReportListener);
    closeStep("gm-notice-broadcaster", () -> org.jfzr.admin.LiveGmOperator.setGlobalNoticeBroadcaster(null));
    if (auction != null) {
      closeStep("auction-expiry-scheduler", auction::close);
    }
    if (ai != null) {
      closeStep("monster-ai-scheduler", ai::close);
    }
    if (buff != null) {
      closeStep("buff-scheduler", buff::close);
      closeStep("combat-reports-buff-unbind",
          () -> org.jfzr.feature.P12CombatReports.bindDefaultBuffScheduler(null));
    }
    if (trade != null) {
      closeStep("trade-expiry-scheduler", () -> stopTradeExpiryScheduler(trade));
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

  private void releaseLane(SqliteWriteBatchEngine currentLane) {
    if (currentLane == null) {
      return;
    }
    try {
      currentLane.close();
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
