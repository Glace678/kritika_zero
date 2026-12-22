// 【模块职责】组织本机服务启动、静态资料导入和监听器生命周期。
// 【上游入口与下游输出】接收启动参数，把配置、数据库和监听服务交接给运行阶段。
// 【线程模型与不变量】启动主线程组织初始化，退出时释放监听及工作资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整启动顺序后，用新建隔离库验证导入、开服和退出。
package org.jfzr;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Locale;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.sdb.LocalizeImporter;
import org.jfzr.data.sdb.RelationBuilder;
import org.jfzr.data.sdb.SdbImporter;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.handler.WorldStatusHandler;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.net.TcpService;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Bootstrap {
  private static final Logger log = LoggerFactory.getLogger(Bootstrap.class);

  public Bootstrap() {}

  public static void main(String[] arguments) throws Exception {
    ServerConfig serverConfig = ServerConfig.load();
    List<String> options = Arrays.asList(arguments);
    if (options.isEmpty()) {
      preflight(serverConfig);
    }
    log.info(
        "JFZR 学习用服务端启动 | 绑定={} WS={} GW={} GAME={}",
        new Object[] {
          serverConfig.bindAddress(),
          serverConfig.worldStatusPort(),
          serverConfig.gatewayPort(),
          serverConfig.gamePort()
        });
    log.info("Source build: TCP framing, Sbox encryption, SQLite and gameplay modules enabled");
    boolean protect = options.isEmpty() && Boolean.getBoolean("jfzr.p9.guardian");
    try (var guard =
        protect
            ? new org.jfzr.data.SaveGuardianService(
                Path.of(serverConfig.databasePath()), Integer.getInteger("jfzr.p9.keep", 5))
            : null) {
      if (guard != null && guard.recoverIfNeeded()) {
        log.warn("Recovered a verified offline snapshot");
      }

      run(serverConfig, options, guard);
    }
  }

  private static boolean endgameEnabled() {
    return Boolean.parseBoolean(System.getProperty("jfzr.p9.endgame", "true"));
  }

  private static boolean boolProp(String key, boolean fallback) {
    return Boolean.parseBoolean(System.getProperty(key, String.valueOf(fallback)));
  }

  private static void run(
      ServerConfig serverConfig, List<String> options, org.jfzr.data.SaveGuardianService guard)
      throws Exception {
    GameContext gameContext = GameContext.create(serverConfig);
    installCoreServices(gameContext);
    if (options.isEmpty()
        && endgameEnabled()
        && gameContext.database().solo().enabled()) {
      org.jfzr.feature.Phase9Endgame.install(gameContext.database());
    }
    if (guard != null) {
      guard.start();
    }

    if (options.contains("--schema-only")) {
      log.info("--schema-only 完成，退出");
      gameContext.close();
    } else if (options.contains("--cn-name") || options.contains("--localize")) {
      Locale.load(serverConfig.resourceRoot());
      log.info("开始中文对齐（为每张表的 Name/Desc 等列补 *_cn），本地化条目 {} 条", Locale.size());
      LocalizeImporter.Report importReport =
          new LocalizeImporter(gameContext.database()).localizeAll();
      log.info("中文对齐结果：{}", importReport);
      gameContext.close();
    } else if (options.contains("--relink")) {
      log.info("开始重建表间关系（父键解析 / 外键指针 / 索引 / 视图）...");
      log.info("关系重建结果：{}", new RelationBuilder(gameContext.database()).build());
      log.info("提示：需要完整的关系普查表 sdb_relation（340 条引用 + 解析率）时，运行 node tools/relink_db.mjs");
      gameContext.close();
    } else if (options.contains("--seed-characters")) {
      seedCharacters(gameContext, options);
    } else if (options.contains("--import-sdb")) {
      importData(serverConfig, gameContext);
    } else {
      startListeners(serverConfig, gameContext);
    }
  }

  private static String resolveSeedAccount(List<String> options) {
    for (String option : options) {
      if (option.startsWith("--seed-account=")) {
        String value = option.substring("--seed-account=".length()).trim();
        if (!value.isEmpty()) {
          return value;
        }
      }
    }
    String property = System.getProperty("jfzr.seed.account", "").trim();
    if (property.isEmpty()) {
      throw new IllegalArgumentException(
          "Missing seed account: pass --seed-account=<login> or -Djfzr.seed.account=<login>");
    }
    return property;
  }

  private static void seedCharacters(GameContext gameContext, List<String> options)
      throws Exception {
    record Seed(int slot, String name, String classCode) {}
    String seedLogin = resolveSeedAccount(options);
    AccountDao.Account seedAccount = gameContext.accounts().findOrCreate(seedLogin, "");

    for (Seed seedCharacter :
        List.of(
            new Seed(0, "浮生若梦彡", "SIDECHARACTER1"),
            new Seed(1, "浮生如梦", "THIEF"),
            new Seed(2, "浮生如梦彡", "SIDECHARACTER3"))) {
      int seedClassId = gameContext.classIdOf(seedCharacter.classCode());
      CharacterDao.Character existingCharacter =
          gameContext.characters().findByLoginAndName(seedLogin, seedCharacter.name());
      long characterId;
      if (existingCharacter != null) {
        log.info(
            "  角色已存在 slot={} name='{}' id={} classId={}",
            new Object[] {
              seedCharacter.slot(),
              seedCharacter.name(),
              existingCharacter.id(),
              existingCharacter.classId()
            });
        characterId = existingCharacter.id();
      } else {
        CharacterDao.Character newCharacter =
            gameContext
                .characters()
                .create(seedAccount.id(), seedCharacter.slot(), seedCharacter.name(), seedClassId);
        characterId = newCharacter.id();
        log.info(
            "  + 补角色 slot={} name='{}' classCode={} classId={} id={}",
            new Object[] {
              seedCharacter.slot(),
              seedCharacter.name(),
              seedCharacter.classCode(),
              seedClassId,
              newCharacter.id()
            });
      }

      gameContext.seedAppearanceFromFrames(characterId, seedCharacter.name());
    }

    log.info(
        "--seed-characters 完成：账号 {} 现有 {} 个角色",
        seedAccount.login(),
        gameContext.characters().listByLogin(seedAccount.login()).size());
    gameContext.close();
  }

  private static void importData(ServerConfig serverConfig, GameContext gameContext)
      throws Exception {
    Path databasePath = Path.of(serverConfig.resourceRoot()).resolve("Common").resolve("Database");
    log.info("开始导入 SDB: {}", databasePath.toAbsolutePath());
    var tableResults = new SdbImporter(gameContext.database()).importAll(databasePath);
    log.info("SDB 导入完成：{} 张表", tableResults.size());

    for (SdbImporter.TableResult tableResult : tableResults) {
      log.info(
          "  {} <- {} ({} 行, {} 列)",
          new Object[] {
            tableResult.table(), tableResult.sourceFile(), tableResult.rows(), tableResult.columns()
          });
    }

    log.info("SDB 导入后自动补中文列 ...");
    Locale.load(serverConfig.resourceRoot());
    log.info("中文对齐结果：{}", new LocalizeImporter(gameContext.database()).localizeAll());
    log.info("SDB 导入后自动重建表间关系 ...");
    log.info("关系重建结果：{}", new RelationBuilder(gameContext.database()).build());
    log.info("提示：完整关系登记表见 node tools/relink_db.mjs（写入 sdb_relation）");
    gameContext.close();
  }

  private static void installCoreServices(GameContext gameContext) throws Exception {
    var db = gameContext.database();
    org.jfzr.economy.EnchantService.installDefaultDatabase(db);
    org.jfzr.economy.TradeTransactionService.installSchema(db);
    var recovered = org.jfzr.economy.TradeTransactionService.recoverPendingEscrows(db);
    if (recovered.sessionsRolledBack() > 0) {
      log.warn(
          "Recovered pending trade escrows: sessions={} items={} gold={} dia={}",
          recovered.sessionsRolledBack(),
          recovered.itemsReturned(),
          recovered.goldReturned(),
          recovered.diaReturned());
    }
    org.jfzr.feature.Phase9Auction.installSchema(db);
    org.jfzr.admin.LiveGmOperator.setGlobalNoticeBroadcaster(gameContext::sendPacket);
    org.jfzr.handler.CombatActionRouter.setCombatReportListener(
        (ctx, session, packet) -> {
          if (packet != null && !isDirectCombatReport(packet.opcode())) {
            org.jfzr.feature.P12CombatReports.handle(ctx, session, packet);
          }
        });
  }

  private static boolean isDirectCombatReport(int opcode) {
    return opcode == org.jfzr.feature.P12CombatReports.OP_DAMAGE
        || opcode == org.jfzr.feature.P12CombatReports.OP_HEAL
        || opcode == org.jfzr.feature.P12CombatReports.OP_CHANGE_HP_RESULTS
        || opcode == org.jfzr.feature.P12CombatReports.OP_CHANGE_MP_RESULTS;
  }

  private static void broadcastToGameSessions(GameContext gameContext, org.jfzr.protocol.Packet packet) {
    if (packet == null) {
      return;
    }
    for (var session : gameContext.sessions().byStage(Stage.GAME)) {
      if (session.characterId() > 0 && session.channel() != null && session.channel().isActive()) {
        gameContext.sendPacket(session, packet);
      }
    }
  }

  private static void startListeners(ServerConfig serverConfig, GameContext gameContext)
      throws Exception {
    gameContext.preloadStages();
    var sharedBoss = TcpService.createSharedBoss();
    var sharedWorker = TcpService.createSharedWorker();
    ArrayList<TcpService> listeners = new ArrayList<>();
    listeners.add(
        new TcpService(
            serverConfig.bindAddress(),
            serverConfig.worldStatusPort(),
            Stage.WORLD_STATUS,
            new WorldStatusHandler(gameContext),
            gameContext,
            sharedBoss,
            sharedWorker));
    listeners.add(
        new TcpService(
            serverConfig.bindAddress(),
            serverConfig.gatewayPort(),
            Stage.GATEWAY,
            new GatewayHandler(gameContext),
            gameContext,
            sharedBoss,
            sharedWorker));
    org.jfzr.admin.SqliteWriteBatchEngine lane;
    try {
      lane =
          endgameEnabled() && gameContext.database().solo().enabled()
              ? new org.jfzr.admin.SqliteWriteBatchEngine(gameContext.database(), 5, 2)
              : null;
    } catch (Exception failure) {
      TcpService.shutdownGroup(sharedBoss);
      TcpService.shutdownGroup(sharedWorker);
      gameContext.close();
      throw failure;
    }
    listeners.add(
        new TcpService(
            serverConfig.bindAddress(),
            serverConfig.gamePort(),
            Stage.GAME,
            new GameHandler(gameContext, lane),
            gameContext,
            sharedBoss,
            sharedWorker));

    org.jfzr.combat.BuffTickScheduler buffScheduler = null;
    org.jfzr.combat.ai.MonsterAiScheduler aiScheduler = null;
    LauncherApi launcherApi;
    try {
      if (boolProp("jfzr.combat.buffScheduler", true)) {
        buffScheduler =
            new org.jfzr.combat.BuffTickScheduler(
                pkt -> broadcastToGameSessions(gameContext, pkt), null);
        org.jfzr.feature.P12CombatReports.bindDefaultBuffScheduler(buffScheduler);
        buffScheduler.start();
      }
      if (boolProp("jfzr.combat.aiScheduler", true)) {
        aiScheduler =
            new org.jfzr.combat.ai.MonsterAiScheduler(
                () -> org.jfzr.combat.ai.MonsterAiScheduler.TargetSnapshot.NONE,
                null,
                pkt -> broadcastToGameSessions(gameContext, pkt));
        aiScheduler.start();
      }
      for (TcpService service : listeners) {
        service.start();
      }
      launcherApi =
          Boolean.getBoolean("jfzr.launcher.enabled") ? new LauncherApi(gameContext) : null;
    } catch (Exception startupFailure) {
      stopSchedulers(buffScheduler, aiScheduler);
      gameContext.stopReturneeExitObservations();
      listeners.forEach(TcpService::close);
      TcpService.shutdownGroup(sharedBoss);
      TcpService.shutdownGroup(sharedWorker);
      releaseLane(lane);
      gameContext.close();
      throw startupFailure;
    }

    waitForShutdown(
        serverConfig,
        gameContext,
        listeners,
        sharedBoss,
        sharedWorker,
        lane,
        launcherApi,
        buffScheduler,
        aiScheduler);
  }

  private static void stopSchedulers(
      org.jfzr.combat.BuffTickScheduler buffScheduler,
      org.jfzr.combat.ai.MonsterAiScheduler aiScheduler) {
    org.jfzr.handler.CombatActionRouter.clearCombatReportListener();
    org.jfzr.admin.LiveGmOperator.setGlobalNoticeBroadcaster(null);
    if (aiScheduler != null) {
      aiScheduler.close();
    }
    if (buffScheduler != null) {
      buffScheduler.close();
      org.jfzr.feature.P12CombatReports.bindDefaultBuffScheduler(null);
    }
  }

  private static void waitForShutdown(
      ServerConfig serverConfig,
      GameContext gameContext,
      List<TcpService> listeners,
      io.netty.channel.EventLoopGroup sharedBoss,
      io.netty.channel.EventLoopGroup sharedWorker,
      org.jfzr.admin.SqliteWriteBatchEngine lane,
      LauncherApi launcherApi,
      org.jfzr.combat.BuffTickScheduler buffScheduler,
      org.jfzr.combat.ai.MonsterAiScheduler aiScheduler)
      throws Exception {
    CountDownLatch shutdownSignal = new CountDownLatch(1);
    java.util.concurrent.atomic.AtomicBoolean closing =
        new java.util.concurrent.atomic.AtomicBoolean();
    Runnable cleanup =
        () -> {
          if (!closing.compareAndSet(false, true)) {
            return;
          }

          log.info("收到退出信号，正在关闭 ...");
          stopSchedulers(buffScheduler, aiScheduler);
          gameContext.stopReturneeExitObservations();
          listeners.forEach(TcpService::close);
          TcpService.shutdownGroup(sharedBoss);
          TcpService.shutdownGroup(sharedWorker);
          if (launcherApi != null) {
            launcherApi.close();
          }

          releaseLane(lane);
          gameContext.close();
          shutdownSignal.countDown();
        };
    Runtime.getRuntime().addShutdownHook(new Thread(cleanup, "server-shutdown"));
    log.info(
        "服务端就绪。客户端 systemconfig 请指向 gateway={}:{}",
        serverConfig.advertiseHost(),
        serverConfig.gatewayPort());
    log.info("当前 opcode 待实现清单: {}", gameContext.unhandledOpcodes());
    if (Boolean.getBoolean("jfzr.p9.heapInfo")) {
      // Same DiagnosticCommand operation as jcmd GC.heap_info, without opening a diagnostics
      // listener.
      var commands = java.lang.management.ManagementFactory.getPlatformMBeanServer();
      var object = new javax.management.ObjectName("com.sun.management:type=DiagnosticCommand");
      Object info =
          commands.invoke(
              object,
              "gcHeapInfo",
              new Object[] {new String[0]},
              new String[] {String[].class.getName()});
      log.info("P9_HEAP {}", info);
    }
    String controlFile = System.getProperty("jfzr.control.file", "");
    try (var console =
            org.jfzr.admin.AdminControlPlane.configured(
                gameContext.database(), gameContext.sessions(), lane);
        LocalControl control =
            controlFile.isBlank()
                ? null
                : new LocalControl(controlFile, shutdownSignal::countDown)) {
      shutdownSignal.await();
    } finally {
      cleanup.run();
    }
  }

  private static void releaseLane(org.jfzr.admin.SqliteWriteBatchEngine lane) {
    if (lane == null) {
      return;
    }

    try {
      lane.close();
    } catch (InterruptedException interruptedException) {
      Thread.currentThread().interrupt();
      log.warn("P9 shutdown interrupted", interruptedException);
    } catch (Exception laneCloseFailure) {
      log.warn("P9 lane close", laneCloseFailure);
    }
  }

  private static void preflight(ServerConfig config) throws Exception {
    if (!java.nio.file.Files.isRegularFile(
        Path.of(config.resourceRoot(), "Common", "Database", "DBList.xml"))) {
      throw new IllegalArgumentException(
          "Resource root does not contain Common/Database/DBList.xml: " + config.resourceRoot());
    }
    java.util.Set<Integer> ports = new java.util.HashSet<>();
    for (int port : new int[] {config.worldStatusPort(), config.gatewayPort(), config.gamePort()}) {
      if (port < 1 || port > 65535 || !ports.add(port)) {
        throw new IllegalArgumentException(
            "Ports must be distinct and between 1 and 65535: " + port);
      }
      try (java.net.ServerSocket socket = new java.net.ServerSocket()) {
        socket.setReuseAddress(false);
        socket.bind(new java.net.InetSocketAddress(config.bindAddress(), port));
      } catch (java.io.IOException ioException) {
        throw new java.io.IOException(
            "Cannot listen on "
                + config.bindAddress()
                + ":"
                + port
                + "; stop the other server or choose different ports",
            ioException);
      }
    }
  }
}
