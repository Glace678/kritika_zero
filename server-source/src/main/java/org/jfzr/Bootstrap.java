// 【模块职责】组织本机服务启动、静态资料导入和监听器生命周期。
// 【上游入口与下游输出】接收启动参数，把配置、数据库和监听服务交接给运行阶段。
// 【线程模型与不变量】启动主线程组织初始化，退出时释放监听及工作资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整启动顺序后，用新建隔离库验证导入、开服和退出。
package org.jfzr;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Locale;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.sdb.LocalizeImporter;
import org.jfzr.data.sdb.RelationBuilder;
import org.jfzr.data.sdb.SdbImporter;
import org.jfzr.game.GameContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Bootstrap {
  private static final Logger log = LoggerFactory.getLogger(Bootstrap.class);

  public Bootstrap() {}

  public static void main(String[] arguments) throws Exception {
    ServerConfig serverConfig = ServerConfig.load();
    List<String> options = Arrays.asList(arguments);
    if (options.isEmpty()) {
      serverConfig.checkLocalEnvironment();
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
    var rawGuard =
        protect
            ? new org.jfzr.data.SaveGuardianService(
                Path.of(serverConfig.databasePath()), Integer.getInteger("jfzr.p9.keep", 5))
            : null;
    try (AutoCloseable guardClose = idempotentClose(rawGuard)) {
      if (rawGuard != null && rawGuard.recoverIfNeeded()) {
        log.warn("Recovered a verified offline snapshot");
      }

      run(serverConfig, options, rawGuard, guardClose);
    }
  }

  static AutoCloseable idempotentClose(AutoCloseable resource) {
    if (resource == null) {
      return null;
    }
    AtomicBoolean closed = new AtomicBoolean();
    return () -> {
      if (closed.compareAndSet(false, true)) {
        resource.close();
      }
    };
  }

  private static boolean endgameEnabled() {
    return Boolean.parseBoolean(System.getProperty("jfzr.p9.endgame", "true"));
  }

  private static boolean boolProp(String key, boolean fallback) {
    return Boolean.parseBoolean(System.getProperty(key, String.valueOf(fallback)));
  }

  static void run(
      ServerConfig serverConfig, List<String> options, org.jfzr.data.SaveGuardianService guard)
      throws Exception {
    try (AutoCloseable guardClose = idempotentClose(guard)) {
      run(serverConfig, options, guard, guardClose);
    }
  }

  static void run(
      ServerConfig serverConfig,
      List<String> options,
      org.jfzr.data.SaveGuardianService guard,
      AutoCloseable guardianClose)
      throws Exception {
    run(serverConfig, options, guard, guardianClose, GameContext::create);
  }

  static void run(
      ServerConfig serverConfig,
      List<String> options,
      org.jfzr.data.SaveGuardianService guard,
      AutoCloseable guardianClose,
      Function<ServerConfig, GameContext> contextFactory)
      throws Exception {
    try (GameContext gameContext = contextFactory.apply(serverConfig)) {
      try {
        installCoreServices(gameContext);
        if (options.isEmpty()
            && endgameEnabled()
            && gameContext.database().solo().enabled()) {
          org.jfzr.feature.Phase9Endgame.install(gameContext.database());
        }
        if (guard != null) {
          guard.start();
        }
        dispatchMode(serverConfig, options, gameContext, guardianClose);
      } finally {
        org.jfzr.admin.LiveGmOperator.setGlobalNoticeBroadcaster(null);
        org.jfzr.handler.CombatActionRouter.clearCombatReportListener();
      }
    }
  }

  private static void dispatchMode(
      ServerConfig serverConfig,
      List<String> options,
      GameContext gameContext,
      AutoCloseable guardianClose)
      throws Exception {
    if (options.contains("--schema-only")) {
      log.info("--schema-only 完成，退出");
    } else if (options.contains("--cn-name") || options.contains("--localize")) {
      Locale.load(serverConfig.resourceRoot());
      log.info("开始中文对齐（为每张表的 Name/Desc 等列补 *_cn），本地化条目 {} 条", Locale.size());
      LocalizeImporter.Report importReport =
          new LocalizeImporter(gameContext.database()).localizeAll();
      log.info("中文对齐结果：{}", importReport);
    } else if (options.contains("--relink")) {
      log.info("开始重建表间关系（父键解析 / 外键指针 / 索引 / 视图）...");
      log.info("关系重建结果：{}", new RelationBuilder(gameContext.database()).build());
      log.info("提示：需要完整的关系普查表 sdb_relation（340 条引用 + 解析率）时，运行 node tools/relink_db.mjs");
    } else if (options.contains("--seed-characters")) {
      seedCharacters(gameContext, options);
    } else if (options.contains("--import-sdb")) {
      importData(serverConfig, gameContext);
    } else {
      startListeners(serverConfig, gameContext, guardianClose);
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

  private static void startListeners(
      ServerConfig config, GameContext context, AutoCloseable guardianClose) throws Exception {
    ServerListenerRun.run(config, context, endgameEnabled(),
        boolProp("jfzr.combat.buffScheduler", true), boolProp("jfzr.combat.aiScheduler", true),
        boolProp(ServerListenerRun.AUCTION_EXPIRY_SCHEDULER_PROP, true),
        ServerListenerRun.auctionExpiryIntervalSec(), guardianClose);
  }
}
