// 【模块职责】组织本机服务启动、静态资料导入和监听器生命周期。
// 【上游入口与下游输出】接收启动参数，把配置、数据库和监听服务交接给运行阶段。
// 【线程模型与不变量】启动主线程组织初始化，退出时释放监听及工作资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整启动顺序后，用新建隔离库验证导入、开服和退出。
package org.jfzr;

import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Locale;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.sdb.LocalizeImporter;
import org.jfzr.data.sdb.RelationBuilder;
import org.jfzr.game.GameContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Bootstrap {
  private static final Logger log = LoggerFactory.getLogger(Bootstrap.class);
  private static final String SEED_ACCOUNT_PREFIX = "--seed-account=";
  private static final String SUPPORTED_ARGS =
      "(none), --schema-only, --cn-name, --localize, --relink, --import-sdb,"
          + " --seed-characters [--seed-account=<login>]";
  public static final String CRASH_MAX_RESTARTS_PROP = "jfzr.crash.maxRestarts";
  public static final String CRASH_BASE_BACKOFF_MS_PROP = "jfzr.crash.baseBackoffMs";
  public static final String CRASH_MAX_BACKOFF_MS_PROP = "jfzr.crash.maxBackoffMs";
  public static final String CRASH_RESET_WINDOW_MS_PROP = "jfzr.crash.resetWindowMs";

  @FunctionalInterface
  public interface ThrowingRunnable {
    void run() throws Exception;
  }

  @FunctionalInterface
  public interface BackoffSleeper {
    void sleep(long millis) throws InterruptedException;
  }

  enum Mode {
    SERVE,
    SCHEMA_ONLY,
    LOCALIZE,
    RELINK,
    SEED_CHARACTERS,
    IMPORT_SDB
  }

  public Bootstrap() {}

  static Mode parseMode(String[] arguments) {
    if (arguments == null) {
      throw unsupportedArguments(null);
    }
    if (arguments.length == 0) {
      return Mode.SERVE;
    }
    for (String arg : arguments) {
      if (arg == null || arg.isBlank()) {
        throw unsupportedArguments(arguments);
      }
    }
    if (arguments.length == 1) {
      Mode single = parseSingleMode(arguments[0]);
      if (single != null) {
        return single;
      }
      throw unsupportedArguments(arguments);
    }
    if (arguments.length == 2 && isValidSeedPair(arguments[0], arguments[1])) {
      return Mode.SEED_CHARACTERS;
    }
    throw unsupportedArguments(arguments);
  }

  private static Mode parseSingleMode(String arg) {
    return switch (arg) {
      case "--schema-only" -> Mode.SCHEMA_ONLY;
      case "--cn-name", "--localize" -> Mode.LOCALIZE;
      case "--relink" -> Mode.RELINK;
      case "--import-sdb" -> Mode.IMPORT_SDB;
      case "--seed-characters" -> Mode.SEED_CHARACTERS;
      default -> null;
    };
  }

  private static boolean isValidSeedPair(String first, String second) {
    return ("--seed-characters".equals(first) && isValidSeedAccount(second))
        || ("--seed-characters".equals(second) && isValidSeedAccount(first));
  }

  private static boolean isValidSeedAccount(String option) {
    return option.startsWith(SEED_ACCOUNT_PREFIX)
        && !option.substring(SEED_ACCOUNT_PREFIX.length()).trim().isEmpty();
  }

  private static IllegalArgumentException unsupportedArguments(String[] arguments) {
    return new IllegalArgumentException(
        "Unsupported CLI arguments: "
            + Arrays.toString(arguments)
            + ". Supported: "
            + SUPPORTED_ARGS);
  }

  public static void main(String[] arguments) throws Exception {
    AdminControlPlane.ensureHttpTimeoutsConfigured();
    Mode mode = parseMode(arguments);
    List<String> options = Arrays.asList(arguments);
    if (mode == Mode.SEED_CHARACTERS) {
      resolveSeedAccount(options);
    }
    ServerConfig serverConfig = ServerConfig.load();
    int guardianKeep = resolveGuardianKeep();
    if (mode == Mode.IMPORT_SDB) {
      ServerEntry.importFresh(serverConfig);
      return;
    }
    if (mode == Mode.SERVE) {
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
    if (mode == Mode.SERVE) {
      runServeWithBackoff(serverConfig, options);
      return;
    }
    run(serverConfig, mode, options, null, null, GameContext::create);
  }

  private static void runServeWithBackoff(ServerConfig serverConfig, List<String> options)
      throws Exception {
    int maxRestarts = Math.max(0, Integer.getInteger(CRASH_MAX_RESTARTS_PROP, 0));
    long baseMs = Math.max(1L, Long.getLong(CRASH_BASE_BACKOFF_MS_PROP, 1000L));
    long maxMs = Math.max(baseMs, Long.getLong(CRASH_MAX_BACKOFF_MS_PROP, 30000L));
    long resetMs = Math.max(0L, Long.getLong(CRASH_RESET_WINDOW_MS_PROP, 60000L));
    runWithRestartBackoff(
        maxRestarts, baseMs, maxMs, resetMs, serverConfig::checkLocalEnvironment,
        () -> runServeOnce(serverConfig, options), System::currentTimeMillis, Thread::sleep);
  }

  private static void runServeOnce(ServerConfig serverConfig, List<String> options)
      throws Exception {
    boolean protect = boolProp("jfzr.p9.guardian", false);
    int keepCount = guardianKeepCount();
    var rawGuard =
        protect
            ? new org.jfzr.data.SaveGuardianService(Path.of(serverConfig.databasePath()), keepCount)
            : null;
    try (AutoCloseable guardClose = idempotentClose(rawGuard)) {
      if (rawGuard != null && rawGuard.recoverIfNeeded()) {
        log.warn("Recovered a verified offline snapshot");
      }
      run(serverConfig, Mode.SERVE, options, rawGuard, guardClose, GameContext::create);
    }
  }

  public static void runWithRestartBackoff(
      int maxRestarts, long baseBackoffMs, long maxBackoffMs, long resetWindowMs,
      ThrowingRunnable envCheck, ThrowingRunnable attempt,
      LongSupplier clockMs, BackoffSleeper sleeper) throws Exception {
    int allowedRestarts = Math.max(0, maxRestarts);
    int consecutiveRestarts = 0;
    while (true) {
      long startedAt = clockMs.getAsLong();
      try {
        attempt.run();
        return;
      } catch (Exception failure) {
        long elapsed = Math.max(0L, clockMs.getAsLong() - startedAt);
        if (resetWindowMs > 0L && elapsed >= resetWindowMs) {
          consecutiveRestarts = 0;
        }
        if (isNonRetryableFailure(failure) || consecutiveRestarts >= allowedRestarts) {
          logRestartAborted(failure, consecutiveRestarts, allowedRestarts);
          throw failure;
        }
        long delayMs = computeBackoffMs(baseBackoffMs, maxBackoffMs, consecutiveRestarts);
        consecutiveRestarts++;
        log.warn("服务运行异常，准备第 {}/{} 次退避重启（等待 {}ms）: {}",
            consecutiveRestarts, allowedRestarts, delayMs, failure.getMessage());
        sleepBeforeRestart(sleeper, delayMs);
        recheckEnvironmentBeforeRetry(envCheck);
      }
    }
  }

  static long computeBackoffMs(long baseBackoffMs, long maxBackoffMs, int failureIndex) {
    long safeBase = Math.max(1L, baseBackoffMs);
    long safeMax = Math.max(safeBase, maxBackoffMs);
    long delay = safeBase;
    for (int i = 0; i < failureIndex && delay < safeMax; i++) {
      delay = delay > safeMax / 2L ? safeMax : delay * 2L;
    }
    return delay;
  }

  static boolean isNonRetryableFailure(Throwable failure) {
    if (Thread.currentThread().isInterrupted()) {
      return true;
    }
    Throwable current = failure;
    for (int depth = 0; current != null && depth < 16; depth++) {
      if (current instanceof IllegalArgumentException
          || current instanceof FileAlreadyExistsException
          || current instanceof InterruptedException) {
        return true;
      }
      current = current.getCause();
    }
    return false;
  }

  private static void logRestartAborted(Exception failure, int restarts, int allowedRestarts) {
    if (isNonRetryableFailure(failure)) {
      log.error("命中不可重试异常（配置/参数或中断信号），立即快速失败: {}", failure.getMessage());
      return;
    }
    if (allowedRestarts > 0) {
      log.error("已达到最大连续重启次数 {}/{}，熔断停止: {}", restarts, allowedRestarts, failure.getMessage());
    }
  }

  private static void sleepBeforeRestart(BackoffSleeper sleeper, long delayMs)
      throws InterruptedException {
    try {
      sleeper.sleep(delayMs);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw interrupted;
    }
  }

  private static void recheckEnvironmentBeforeRetry(ThrowingRunnable envCheck) throws Exception {
    if (envCheck == null) {
      return;
    }
    try {
      envCheck.run();
    } catch (Exception envFailure) {
      log.warn("退避重试前环境检查失败（可能存在僵尸端口占用），中止重试: {}", envFailure.getMessage());
      throw envFailure;
    }
  }

  public static int resolveGuardianKeep() {
    String raw = System.getProperty("jfzr.p9.keep");
    if (raw == null || raw.isBlank()) {
      return 5;
    }
    int keep;
    try {
      keep = Integer.parseInt(raw.trim());
    } catch (NumberFormatException ex) {
      throw new IllegalArgumentException(
          "jfzr.p9.keep must be an integer between 2 and 64", ex);
    }
    if (keep < 2 || keep > 64) {
      throw new IllegalArgumentException(
          "jfzr.p9.keep must be between 2 and 64, got " + keep);
    }
    return keep;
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

  static int guardianKeepCount() {
    String raw = System.getProperty("jfzr.p9.keep");
    if (raw == null) {
      return 5;
    }
    String trimmed = raw.trim();
    if (trimmed.isEmpty() || !isAsciiDigits(trimmed)) {
      throw new IllegalArgumentException("Invalid integer for jfzr.p9.keep");
    }
    int value;
    try {
      value = Integer.parseInt(trimmed);
    } catch (NumberFormatException ex) {
      throw new IllegalArgumentException("Invalid integer for jfzr.p9.keep", ex);
    }
    if (value < 1 || value > 365) {
      throw new IllegalArgumentException("jfzr.p9.keep must be between 1 and 365");
    }
    return value;
  }

  private static boolean isAsciiDigits(String text) {
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
      if (ch < '0' || ch > '9') {
        return false;
      }
    }
    return true;
  }

  private static boolean endgameEnabled() {
    return boolProp("jfzr.p9.endgame", true);
  }

  private static boolean boolProp(String key, boolean fallback) {
    String raw = System.getProperty(key);
    if (raw == null) {
      return fallback;
    }
    String trimmed = raw.trim();
    if ("true".equals(trimmed)) {
      return true;
    }
    if ("false".equals(trimmed)) {
      return false;
    }
    throw new IllegalArgumentException("Invalid boolean for " + key);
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
    Mode mode = parseMode(options == null ? null : options.toArray(String[]::new));
    run(serverConfig, mode, options, guard, guardianClose, contextFactory);
  }

  private static void run(
      ServerConfig serverConfig,
      Mode mode,
      List<String> options,
      org.jfzr.data.SaveGuardianService guard,
      AutoCloseable guardianClose,
      Function<ServerConfig, GameContext> contextFactory)
      throws Exception {
    try (GameContext gameContext = contextFactory.apply(serverConfig)) {
      try {
        installCoreServices(gameContext);
        if (mode == Mode.SERVE
            && endgameEnabled()
            && gameContext.database().solo().enabled()) {
          org.jfzr.feature.Phase9Endgame.install(gameContext.database());
        }
        if (guard != null) {
          guard.start();
        }
        dispatchMode(serverConfig, mode, options, gameContext, guard, guardianClose);
      } finally {
        org.jfzr.admin.LiveGmOperator.setGlobalNoticeBroadcaster(null);
        org.jfzr.handler.CombatActionRouter.clearCombatReportListener();
      }
    }
  }

  private static void dispatchMode(
      ServerConfig serverConfig,
      Mode mode,
      List<String> options,
      GameContext gameContext,
      org.jfzr.data.SaveGuardianService guard,
      AutoCloseable guardianClose)
      throws Exception {
    switch (mode) {
      case SCHEMA_ONLY -> log.info("--schema-only 完成，退出");
      case LOCALIZE -> runLocalize(serverConfig, gameContext);
      case RELINK -> runRelink(gameContext);
      case SEED_CHARACTERS -> seedCharacters(gameContext, options);
      case SERVE -> startListeners(serverConfig, gameContext, guard, guardianClose);
      case IMPORT_SDB ->
          throw new IllegalStateException("IMPORT_SDB must be delegated before GameContext creation");
    }
  }

  private static void runLocalize(ServerConfig serverConfig, GameContext gameContext)
      throws Exception {
    Locale.load(serverConfig.resourceRoot());
    log.info("开始中文对齐（为每张表的 Name/Desc 等列补 *_cn），本地化条目 {} 条", Locale.size());
    LocalizeImporter.Report importReport =
        new LocalizeImporter(gameContext.database()).localizeAll();
    log.info("中文对齐结果：{}", importReport);
  }

  private static void runRelink(GameContext gameContext) throws Exception {
    log.info("开始重建表间关系（父键解析 / 外键指针 / 索引 / 视图）...");
    log.info("关系重建结果：{}", new RelationBuilder(gameContext.database()).build());
    log.info("提示：需要完整的关系普查表 sdb_relation（340 条引用 + 解析率）时，运行 node tools/relink_db.mjs");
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
      ServerConfig config,
      GameContext context,
      org.jfzr.data.SaveGuardianService guard,
      AutoCloseable guardianClose) throws Exception {
    ServerListenerRun.run(config, context, endgameEnabled(),
        boolProp("jfzr.combat.buffScheduler", true), boolProp("jfzr.combat.aiScheduler", true),
        boolProp(ServerListenerRun.AUCTION_EXPIRY_SCHEDULER_PROP, true),
        ServerListenerRun.auctionExpiryIntervalSec(), guardianClose, guard);
  }
}
