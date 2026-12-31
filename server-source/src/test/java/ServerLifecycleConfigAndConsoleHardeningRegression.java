// 【模块职责】验证停服先断网再停调度、关闭锁同步、离线控制台全祖先防符号链接与脱敏审计、启动配置门禁及冷导入清理。
// 【上游入口与下游输出】独立回归入口，覆盖 ServerListenerRun、AdminDbConsole、ServerConfig、Bootstrap 与 ServerEntry 全链路加固契约。
// 【线程模型与不变量】所有测试在临时目录与随机回环端口隔离运行，结束后恢复系统属性与 Logback 监听并清理文件。
// 【安全修改指南】修改启停顺序、控制面同步、离线控制台或启动配置校验后必须运行本回归并保持 0 退出码。

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.channel.EventLoopGroup;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.Bootstrap;
import org.jfzr.ServerEntry;
import org.jfzr.ServerListenerRun;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.AdminDbConsole;
import org.jfzr.game.GameContext;
import org.slf4j.LoggerFactory;

public final class ServerLifecycleConfigAndConsoleHardeningRegression {
  private static int assertions;

  private ServerLifecycleConfigAndConsoleHardeningRegression() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("jfzr-hardening-regression-");
    try {
      verifyShutdownOrderClosesNetworkBeforeSchedulers(workDir);
      verifyConcurrentCloseDoesNotLeakControlOrConsole(workDir);
      verifyAdminDbConsoleAncestorSymlinkAndAuditLogs(workDir);
      verifyServerConfigPathTextAndSoloBalanceHardening(workDir);
      verifyServerConfigHardening(workDir);
      verifyBootstrapStrictPropertyParsing();
      verifyServerEntryImportFreshHardening(workDir);
      System.out.println(
          "PASS ServerLifecycleConfigAndConsoleHardeningRegression (" + assertions + " assertions)");
    } finally {
      deleteTree(workDir);
    }
  }

  private static void verifyShutdownOrderClosesNetworkBeforeSchedulers(Path workDir)
      throws Exception {
    int wsPort = freePort();
    int gwPort = freePort();
    int gamePort = freePort();
    Path dbPath = workDir.resolve("shutdown-order.db");
    ServerConfig config = testConfig("127.0.0.1", wsPort, gwPort, gamePort, dbPath, "INFO", "13");

    try (GameContext context = openContext(config)) {
      Constructor<ServerListenerRun> ctor =
          ServerListenerRun.class.getDeclaredConstructor(
              ServerConfig.class, GameContext.class, AutoCloseable.class);
      ctor.setAccessible(true);
      Method startMethod =
          ServerListenerRun.class.getDeclaredMethod(
              "start", boolean.class, boolean.class, boolean.class, boolean.class, long.class);
      startMethod.setAccessible(true);

      try (ServerListenerRun runtime = ctor.newInstance(config, context, null)) {
        startMethod.invoke(runtime, false, true, true, true, 30L);

        Thread hookAfterStart = (Thread) readField(runtime, "shutdownHook");
        check(
            hookAfterStart != null,
            "ShutdownHook must be registered during start() before awaitShutdown()");

        ScheduledExecutorService realTrade =
            (ScheduledExecutorService) readField(runtime, "tradeExpiryScheduler");
        EventLoopGroup boss = (EventLoopGroup) readField(runtime, "boss");
        EventLoopGroup worker = (EventLoopGroup) readField(runtime, "worker");
        check(realTrade != null && boss != null && worker != null, "Runtime resources must exist");

        AtomicBoolean networkClosedBeforeSchedulerStop = new AtomicBoolean(false);
        ScheduledExecutorService spyTrade =
            (ScheduledExecutorService)
                Proxy.newProxyInstance(
                    ScheduledExecutorService.class.getClassLoader(),
                    new Class<?>[] {ScheduledExecutorService.class},
                    (proxy, method, methodArgs) -> {
                      if ("shutdownNow".equals(method.getName())) {
                        boolean portsDown =
                            !isPortAccepting(wsPort)
                                && !isPortAccepting(gwPort)
                                && !isPortAccepting(gamePort);
                        boolean groupsDown = boss.isShuttingDown() && worker.isShuttingDown();
                        networkClosedBeforeSchedulerStop.set(portsDown && groupsDown);
                      }
                      return method.invoke(realTrade, methodArgs);
                    });
        writeField(runtime, "tradeExpiryScheduler", spyTrade);

        runtime.close();
        check(
            networkClosedBeforeSchedulerStop.get(),
            "TCP listeners and Netty boss/worker groups must shut down BEFORE stopSchedulers()");
        check(
            !Runtime.getRuntime().removeShutdownHook(hookAfterStart),
            "ShutdownHook must be unregistered after close()");
      }
    }
  }

  private static void verifyConcurrentCloseDoesNotLeakControlOrConsole(Path workDir)
      throws Exception {
    int wsPort = freePort();
    int gwPort = freePort();
    int gamePort = freePort();
    int adminPort = freePort();
    Path dbPath = workDir.resolve("concurrent-close.db");
    Path controlFile = workDir.resolve("concurrent.control.json");
    ServerConfig config = testConfig("127.0.0.1", wsPort, gwPort, gamePort, dbPath, "INFO", "13");

    try (GameContext context = openContext(config)) {
      Constructor<ServerListenerRun> ctor =
          ServerListenerRun.class.getDeclaredConstructor(
              ServerConfig.class, GameContext.class, AutoCloseable.class);
      ctor.setAccessible(true);
      Method publishConsole =
          ServerListenerRun.class.getDeclaredMethod("publishConsole", AdminControlPlane.class);
      publishConsole.setAccessible(true);
      Class<?> localControlClass = Class.forName("org.jfzr.LocalControl");
      Constructor<?> localControlCtor =
          localControlClass.getDeclaredConstructor(String.class, Runnable.class);
      localControlCtor.setAccessible(true);
      Method publishControl =
          ServerListenerRun.class.getDeclaredMethod("publishControl", localControlClass);
      publishControl.setAccessible(true);

      ServerListenerRun runtime = ctor.newInstance(config, context, null);
      AdminControlPlane lateConsole =
          new AdminControlPlane(
              context.database(),
              context.sessions(),
              adminPort,
              Map.of("admin", "LateCloseSecret!2026".toCharArray()));
      Object lateControl = localControlCtor.newInstance(controlFile.toString(), (Runnable) () -> {});
      check(isPortAccepting(adminPort), "AdminControlPlane must listen before late publish");
      check(Files.exists(controlFile), "LocalControl state file must exist before late publish");

      // Simulate shutdown hook winning controlLifecycleLock right before publishConsole/publishControl.
      runtime.close();

      boolean consoleAccepted = (Boolean) publishConsole.invoke(runtime, lateConsole);
      check(!consoleAccepted, "publishConsole must reject late console after closing=true");
      check(readField(runtime, "console") == null, "console field must remain null");
      check(!isPortAccepting(adminPort), "Late AdminControlPlane port must be closed immediately");

      boolean controlAccepted = (Boolean) publishControl.invoke(runtime, lateControl);
      check(!controlAccepted, "publishControl must reject late control after closing=true");
      check(readField(runtime, "control") == null, "control field must remain null");
      check(!Files.exists(controlFile), "Late LocalControl state file must be deleted immediately");
      check(
          canAcquireLock(controlFile.resolveSibling(controlFile.getFileName() + ".lock")),
          "Late LocalControl lock must be released immediately");
    }
  }

  private static void verifyAdminDbConsoleAncestorSymlinkAndAuditLogs(Path workDir)
      throws Exception {
    Path dbPath = workDir.resolve("admin-console.db");
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    Logger logger = (Logger) LoggerFactory.getLogger(AdminDbConsole.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      db.applySchema();

      // R2_12A: ancestor directory symlink traversal must be rejected.
      Path outsideDir = Files.createDirectories(workDir.resolve("outside-target"));
      Path outsideSub = Files.createDirectories(outsideDir.resolve("nested"));
      Path symlinkAncestor = Files.createSymbolicLink(workDir.resolve("symlink-ancestor"), outsideDir);
      Path cmdViaSymlink = symlinkAncestor.resolve("nested").resolve("admin_cmd.txt");
      Path outViaSymlink = symlinkAncestor.resolve("nested").resolve("admin_out.txt");
      Files.writeString(outsideSub.resolve("admin_cmd.txt"), "SELECT * FROM account LIMIT 1\n");

      boolean processed = AdminDbConsole.processCommandFile(db, cmdViaSymlink, outViaSymlink);
      check(!processed, "R2_12A: ancestor symlink command file must be denied");
      check(
          !Files.exists(outsideSub.resolve("admin_out.txt")),
          "R2_12A: must not write output through ancestor symlink");
      check(
          hasAuditLog(
              appender,
              "[admin-audit] source=local-file status=DENIED reason=unsafe_parent_directory"),
          "R2_12A: must log structured unsafe_parent_directory audit");

      // Symlink command file and oversized command file denials.
      Path safeDir = Files.createDirectories(workDir.resolve("safe-admin"));
      Path realCmd = safeDir.resolve("real_cmd.txt");
      Files.writeString(realCmd, "SELECT * FROM account LIMIT 1\n");
      Path symlinkCmd = Files.createSymbolicLink(safeDir.resolve("link_cmd.txt"), realCmd);
      appender.list.clear();
      check(
          !AdminDbConsole.processCommandFile(db, symlinkCmd, safeDir.resolve("out1.txt")),
          "Symlink command file must be denied");
      check(
          hasAuditLog(
              appender,
              "[admin-audit] source=local-file status=DENIED reason=unsafe_command_file"),
          "Symlink command file must emit unsafe_command_file audit");

      Path hugeCmd = safeDir.resolve("huge_cmd.txt");
      Files.write(hugeCmd, new byte[AdminDbConsole.MAX_CMD_BYTES + 32]);
      appender.list.clear();
      check(
          !AdminDbConsole.processCommandFile(db, hugeCmd, safeDir.resolve("out2.txt")),
          "Oversized command file must be denied");
      check(
          hasAuditLog(
              appender,
              "[admin-audit] source=local-file status=DENIED reason=command_too_large"),
          "Oversized command file must emit command_too_large audit");

      // Symlink output target denial.
      Path validCmd = safeDir.resolve("valid_cmd.txt");
      Files.writeString(validCmd, "SELECT * FROM account LIMIT 1\n");
      Path outsideVictim = outsideDir.resolve("victim.txt");
      Files.writeString(outsideVictim, "UNTOUCHED");
      Path symlinkOut = Files.createSymbolicLink(safeDir.resolve("link_out.txt"), outsideVictim);
      appender.list.clear();
      check(
          !AdminDbConsole.processCommandFile(db, validCmd, symlinkOut),
          "Symlink output target must be denied");
      check(
          "UNTOUCHED".equals(Files.readString(outsideVictim)),
          "Symlink output victim must remain untouched");
      check(
          hasAuditLog(
              appender,
              "[admin-audit] source=local-file status=DENIED reason=unsafe_output_target"),
          "Symlink output target must emit unsafe_output_target audit");

      // recordFailedCommand must emit sanitized structured audit without raw exception details.
      Path errOut = safeDir.resolve("error_out.txt");
      String secretToken = "/secret/abs/path/private-driver-detail";
      appender.list.clear();
      AdminDbConsole.recordFailedCommand(errOut, new SQLException("SQLITE_ERROR " + secretToken));
      check(
          "ERROR query_failed\n".equals(Files.readString(errOut)),
          "recordFailedCommand must write sanitized error code");
      check(
          hasAuditLog(
              appender,
              "[admin-audit] source=local-file status=ERROR error_code=query_failed exception=SQLException"),
          "recordFailedCommand must emit structured ERROR audit log");
      check(
          noLogContains(appender, secretToken),
          "recordFailedCommand must not leak raw failure.toString() or paths");
    } finally {
      logger.detachAppender(appender);
      appender.stop();
      db.close();
    }
  }

  private static void verifyServerConfigHardening(Path workDir) throws Exception {
    Path dbPath = workDir.resolve("cfg.db");
    // 1. Non-loopback bindAddress gate.
    withProperties(
        Map.of("jfzr.allowNonLoopbackBind", ""),
        () -> {
          for (String addr : List.of("0.0.0.0", "::", "192.168.1.20")) {
            IllegalArgumentException ex =
                expectIllegalArgument(
                    () -> testConfig(addr, 39038, 39036, 39035, dbPath, "INFO", "13"),
                    "non-loopback bind without opt-in: " + addr);
            check(
                "non_loopback_bind_requires_opt_in".equals(ex.getMessage()),
                "Expected non_loopback_bind_requires_opt_in, got: " + ex.getMessage());
          }
          // Loopback addresses remain allowed by default.
          ServerConfig lo1 = testConfig("127.0.0.1", 39038, 39036, 39035, dbPath, "INFO", "13");
          ServerConfig lo2 = testConfig("localhost", 39038, 39036, 39035, dbPath, "debug", "13");
          check("127.0.0.1".equals(lo1.bindAddress()), "127.0.0.1 must be allowed");
          check("DEBUG".equals(lo2.logLevel()), "log.level must be normalized to uppercase");
          check(
              lo2.maskedSummary().contains("logLevel=DEBUG"),
              "maskedSummary must output normalized uppercase logLevel");
        });

    // Strict "true" required (case-sensitive).
    withProperties(
        Map.of("jfzr.allowNonLoopbackBind", "TRUE"),
        () ->
            expectIllegalArgument(
                () -> testConfig("0.0.0.0", 39038, 39036, 39035, dbPath, "INFO", "13"),
                "non-strict TRUE must not bypass non-loopback gate"));

    withProperties(
        Map.of("jfzr.allowNonLoopbackBind", "true"),
        () -> {
          ServerConfig allowed =
              testConfig("0.0.0.0", 39038, 39036, 39035, dbPath, "INFO", "13");
          check("0.0.0.0".equals(allowed.bindAddress()), "0.0.0.0 allowed with strict opt-in");
        });

    // 2. log.level whitelist and log-injection rejection.
    for (String badLevel : List.of("INFO\nINJECTED=1", "WARN\r\nBAD", "VERBOSE", "", "   ")) {
      expectIllegalArgument(
          () -> testConfig("127.0.0.1", 39038, 39036, 39035, dbPath, badLevel, "13"),
          "invalid log.level: " + badLevel);
    }

    // 3. replyIndices eager validation in constructor.
    for (String badIndices : List.of("13,abc", "0", "18", "-1")) {
      expectIllegalArgument(
          () -> testConfig("127.0.0.1", 39038, 39036, 39035, dbPath, "INFO", badIndices),
          "invalid replyIndices: " + badIndices);
    }

    // 4. External -Djfzr.config symlink and >1 MiB rejection.
    Path validCfg = workDir.resolve("valid.properties");
    Files.writeString(validCfg, "bind.address=127.0.0.1\nlog.level=warn\n");
    Path symlinkCfg = Files.createSymbolicLink(workDir.resolve("link.properties"), validCfg);
    Path hugeCfg = workDir.resolve("huge.properties");
    Files.write(hugeCfg, new byte[1_048_577]);

    withProperties(
        Map.of("jfzr.config", validCfg.toString()),
        () -> {
          ServerConfig loaded = ServerConfig.load();
          check("WARN".equals(loaded.logLevel()), "valid external config must load and normalize");
        });

    withProperties(
        Map.of("jfzr.config", symlinkCfg.toString()),
        () -> expectIllegalState(ServerConfig::load, "symlink -Djfzr.config must be rejected"));

    withProperties(
        Map.of("jfzr.config", hugeCfg.toString()),
        () -> expectIllegalState(ServerConfig::load, "oversized -Djfzr.config must be rejected"));
  }

  private static void verifyServerConfigPathTextAndSoloBalanceHardening(Path workDir)
      throws Exception {
    Path validDb = workDir.resolve("path-text-valid.db");
    Path validRes = workDir.resolve("path-text-res");
    SoloBalance balance = SoloBalance.from(new Properties());
    String secretSegment = "/secret/internal/path";

    // 1. databasePath / resourceRoot with NUL, control characters, null, or blank must fail closed
    //    and never leak raw path fragments.
    for (String badPath :
        List.of(
            secretSegment + "\0bad",
            secretSegment + "\rbad",
            secretSegment + "\nbad",
            secretSegment + "\u001bbad",
            "",
            "   ")) {
      IllegalArgumentException dbEx =
          expectIllegalArgument(
              () ->
                  customConfig(
                      badPath, validRes.toString(), "一区", "COMFORTABLE", balance),
              "invalid databasePath");
      check(
          !dbEx.getMessage().contains(secretSegment),
          "databasePath error must not leak raw path: " + dbEx.getMessage());

      IllegalArgumentException resEx =
          expectIllegalArgument(
              () ->
                  customConfig(
                      validDb.toString(), badPath, "一区", "COMFORTABLE", balance),
              "invalid resourceRoot");
      check(
          !resEx.getMessage().contains(secretSegment),
          "resourceRoot error must not leak raw path: " + resEx.getMessage());
    }

    expectIllegalArgument(
        () -> customConfig(null, validRes.toString(), "一区", "COMFORTABLE", balance),
        "null databasePath");
    expectIllegalArgument(
        () -> customConfig(validDb.toString(), null, "一区", "COMFORTABLE", balance),
        "null resourceRoot");

    // 2. jfzr.resourceRoot runtime override with NUL/control characters must be rejected cleanly
    //    by resourceRoot() and checkLocalEnvironment() without leaking raw paths.
    ServerConfig validCfg =
        customConfig(validDb.toString(), validRes.toString(), "一区", "COMFORTABLE", balance);
    for (String badOverride :
        List.of(secretSegment + "\0override", secretSegment + "\noverride", secretSegment + "\u001b")) {
      withProperties(
          Map.of("jfzr.resourceRoot", badOverride),
          () -> {
            IllegalArgumentException propEx =
                expectIllegalArgument(validCfg::resourceRoot, "invalid jfzr.resourceRoot override");
            check(
                !propEx.getMessage().contains(secretSegment)
                    && propEx.getMessage().contains("<redacted>"),
                "jfzr.resourceRoot error must be redacted: " + propEx.getMessage());

            IllegalArgumentException envEx =
                expectIllegalArgument(
                    validCfg::checkLocalEnvironment,
                    "checkLocalEnvironment with invalid jfzr.resourceRoot");
            check(
                !envEx.getMessage().contains(secretSegment)
                    && envEx.getMessage().contains("<redacted>"),
                "checkLocalEnvironment error must not leak raw path: " + envEx.getMessage());
          });
    }

    // Blank jfzr.resourceRoot falls back to configured resourceRoot.
    withProperties(
        Map.of("jfzr.resourceRoot", "   "),
        () ->
            check(
                validRes.toString().equals(validCfg.resourceRoot()),
                "blank jfzr.resourceRoot must fall back to configured resourceRoot"));

    // 3. worldName / worldStatusText with control characters, blank, null, or >64 chars must fail.
    String overMax = "A".repeat(65);
    for (String badText : List.of("一区\r", "一区\nINJECT", "一区\u001b[31m", "", "   ", overMax)) {
      expectIllegalArgument(
          () -> customConfig(validDb.toString(), validRes.toString(), badText, "COMFORTABLE", balance),
          "invalid worldName");
      expectIllegalArgument(
          () -> customConfig(validDb.toString(), validRes.toString(), "一区", badText, balance),
          "invalid worldStatusText");
    }
    expectIllegalArgument(
        () -> customConfig(validDb.toString(), validRes.toString(), null, "COMFORTABLE", balance),
        "null worldName");
    expectIllegalArgument(
        () -> customConfig(validDb.toString(), validRes.toString(), "一区", null, balance),
        "null worldStatusText");

    // 4. soloBalance == null must be rejected.
    expectIllegalArgument(
        () -> customConfig(validDb.toString(), validRes.toString(), "一区", "COMFORTABLE", null),
        "null soloBalance");

    // 5. Valid Chinese worldName, normal relative paths, and paths with spaces remain allowed.
    ServerConfig chineseAndRelative =
        customConfig("data/jfzr.db", "../Resource", "一区", "COMFORTABLE", balance);
    check("一区".equals(chineseAndRelative.worldName()), "Chinese worldName must be allowed");
    check("../Resource".equals(chineseAndRelative.resourceRoot()), "relative resourceRoot allowed");

    ServerConfig spacedPaths =
        customConfig(
            workDir.resolve("dir with spaces/jfzr.db").toString(),
            workDir.resolve("res with spaces").toString(),
            "一区 电信",
            "GOOD 1",
            balance);
    check("一区 电信".equals(spacedPaths.worldName()), "display text with spaces must be allowed");
  }

  private static ServerConfig customConfig(
      String dbPath,
      String resourceRoot,
      String worldName,
      String worldStatusText,
      SoloBalance soloBalance) {
    return new ServerConfig(
        "127.0.0.1",
        39038,
        39036,
        39035,
        dbPath,
        resourceRoot,
        ServerConfig.FrameMode.FRAMED,
        4096,
        worldName,
        worldStatusText,
        "127.0.0.1",
        "INFO",
        false,
        65389,
        false,
        false,
        "13",
        false,
        6,
        8,
        30,
        15,
        false,
        "",
        soloBalance);
  }

  private static void verifyBootstrapStrictPropertyParsing() throws Exception {
    Method keepMethod = Bootstrap.class.getDeclaredMethod("guardianKeepCount");
    keepMethod.setAccessible(true);
    Method endgameMethod = Bootstrap.class.getDeclaredMethod("endgameEnabled");
    endgameMethod.setAccessible(true);
    Method boolPropMethod =
        Bootstrap.class.getDeclaredMethod("boolProp", String.class, boolean.class);
    boolPropMethod.setAccessible(true);

    withProperties(
        Map.of("jfzr.p9.keep", ""),
        () -> {
          check(
              Integer.valueOf(5).equals(keepMethod.invoke(null)),
              "unset jfzr.p9.keep must default to 5");
        });
    for (String good : List.of("1", "5", "365")) {
      withProperties(
          Map.of("jfzr.p9.keep", good),
          () ->
              check(
                  Integer.valueOf(Integer.parseInt(good)).equals(keepMethod.invoke(null)),
                  "valid jfzr.p9.keep=" + good));
    }
    for (String bad : List.of("abc", "0", "-1", "366", "12x", "   ")) {
      withProperties(
          Map.of("jfzr.p9.keep", bad),
          () ->
              expectReflectedIllegalArgument(
                  () -> keepMethod.invoke(null), "invalid jfzr.p9.keep=" + bad));
    }

    withProperties(
        Map.of("jfzr.p9.endgame", ""),
        () ->
            check(
                Boolean.TRUE.equals(endgameMethod.invoke(null)),
                "unset jfzr.p9.endgame must default to true"));
    withProperties(
        Map.of("jfzr.p9.endgame", "false"),
        () ->
            check(
                Boolean.FALSE.equals(endgameMethod.invoke(null)),
                "explicit false jfzr.p9.endgame"));
    for (String badBool : List.of("ture", "TRUE", "FALSE", "yes", "1", "   ")) {
      withProperties(
          Map.of("jfzr.p9.endgame", badBool),
          () ->
              expectReflectedIllegalArgument(
                  () -> endgameMethod.invoke(null), "invalid jfzr.p9.endgame=" + badBool));
      withProperties(
          Map.of("jfzr.combat.buffScheduler", badBool),
          () ->
              expectReflectedIllegalArgument(
                  () -> boolPropMethod.invoke(null, "jfzr.combat.buffScheduler", true),
                  "invalid boolProp=" + badBool));
    }
  }

  private static void verifyServerEntryImportFreshHardening(Path workDir) throws Exception {
    Method importFresh = ServerEntry.class.getDeclaredMethod("importFresh", ServerConfig.class);
    importFresh.setAccessible(true);

    // 1. Missing resource catalog must not leak normalized absolute path.
    Path missingRes = workDir.resolve("missing-res-root");
    Path targetDb1 = workDir.resolve("import-case1/out.db");
    ServerConfig missingResCfg =
        testConfigWithResource("127.0.0.1", 39038, 39036, 39035, targetDb1, missingRes);
    IllegalArgumentException missingEx =
        expectReflectedIllegalArgument(
            () -> importFresh.invoke(null, missingResCfg), "missing resource catalog");
    check(
        !missingEx.getMessage().contains(workDir.toString()),
        "Missing catalog error must not leak absolute path: " + missingEx.getMessage());

    // 2. Ancestor symlink in target.getParent() must be rejected.
    Path emptyCatalogRes = workDir.resolve("empty-catalog-res");
    Files.createDirectories(emptyCatalogRes.resolve("Common/Database"));
    Path realOutside = Files.createDirectories(workDir.resolve("real-db-outside"));
    Path symlinkParent = Files.createSymbolicLink(workDir.resolve("db-parent-link"), realOutside);
    Path targetViaLink = symlinkParent.resolve("nested/imported.db");
    ServerConfig symlinkDbCfg =
        testConfigWithResource("127.0.0.1", 39038, 39036, 39035, targetViaLink, emptyCatalogRes);
    IllegalArgumentException symlinkEx =
        expectReflectedIllegalArgument(
            () -> importFresh.invoke(null, symlinkDbCfg), "symlink ancestor target parent");
    check(
        !symlinkEx.getMessage().contains(workDir.toString()),
        "Symlink target error must not leak absolute path: " + symlinkEx.getMessage());

    // 3. Failed import cleans up .sdb-build-* by default and does not leak absolute paths.
    Path cleanParent = Files.createDirectories(workDir.resolve("import-clean-fail"));
    Path targetDb2 = cleanParent.resolve("fresh.db");
    ServerConfig failCfg =
        testConfigWithResource("127.0.0.1", 39038, 39036, 39035, targetDb2, emptyCatalogRes);
    withProperties(
        Map.of("jfzr.import.keepStagingOnError", ""),
        () -> {
          IllegalStateException failEx =
              expectReflectedIllegalState(
                  () -> importFresh.invoke(null, failCfg), "failed import default cleanup");
          check(
              !failEx.getMessage().contains(workDir.toString())
                  && !failEx.getMessage().contains(".sdb-build-"),
              "Failed import error must not leak absolute or staging path: " + failEx.getMessage());
          check(
              countStagingDirs(cleanParent) == 0,
              "Failed import must clean up .sdb-build-* staging directories by default");
        });

    // 4. Failed import retains .sdb-build-* when -Djfzr.import.keepStagingOnError=true.
    Path keepParent = Files.createDirectories(workDir.resolve("import-keep-fail"));
    Path targetDb3 = keepParent.resolve("fresh.db");
    ServerConfig keepCfg =
        testConfigWithResource("127.0.0.1", 39038, 39036, 39035, targetDb3, emptyCatalogRes);
    withProperties(
        Map.of("jfzr.import.keepStagingOnError", "true"),
        () -> {
          IllegalStateException failEx =
              expectReflectedIllegalState(
                  () -> importFresh.invoke(null, keepCfg), "failed import with keepStagingOnError");
          check(
              !failEx.getMessage().contains(workDir.toString()),
              "keepStagingOnError message must still not leak absolute path: "
                  + failEx.getMessage());
          check(
              countStagingDirs(keepParent) == 1,
              "keepStagingOnError=true must retain .sdb-build-* staging directory");
        });
  }

  private static long countStagingDirs(Path parent) throws IOException {
    try (var stream = Files.list(parent)) {
      return stream
          .filter(p -> p.getFileName().toString().startsWith(".sdb-build-"))
          .count();
    }
  }

  private static boolean hasAuditLog(ListAppender<ILoggingEvent> appender, String expected) {
    for (ILoggingEvent event : appender.list) {
      if (event.getFormattedMessage().contains(expected)) {
        return true;
      }
    }
    return false;
  }

  private static boolean noLogContains(ListAppender<ILoggingEvent> appender, String forbidden) {
    for (ILoggingEvent event : appender.list) {
      if (event.getFormattedMessage().contains(forbidden)) {
        return false;
      }
    }
    return true;
  }

  private static GameContext openContext(ServerConfig config) throws Exception {
    Database db = new Database(config.databasePath(), config.soloBalance());
    try {
      db.applySchema();
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } catch (Exception failure) {
      db.close();
      throw failure;
    }
  }

  private static ServerConfig testConfig(
      String bindAddress,
      int wsPort,
      int gwPort,
      int gamePort,
      Path dbPath,
      String logLevel,
      String replyIndices)
      throws Exception {
    Path resourceRoot = dbPath.getParent().resolve("test-resources");
    Path fontConfig =
        resourceRoot.resolve("Common").resolve("Database").resolve("FontConfig_zh-Hans.txt");
    if (!Files.exists(fontConfig)) {
      Files.createDirectories(fontConfig.getParent());
      Files.writeString(fontConfig, "tr \"TEST_LOCALE_KEY\" = \"测试\"\n", StandardCharsets.UTF_8);
    }
    Path formula =
        resourceRoot.resolve("Common").resolve("Script").resolve("Formula").resolve("ScoreFomula.lua");
    if (!Files.exists(formula)) {
      Files.createDirectories(formula.getParent());
      Files.writeString(
          formula,
          "function CalculateScore(avgChainkill, avgMultikill)\n"
              + "  return avgChainkill * 1.0 + avgMultikill * 1.0\n"
              + "end\n",
          StandardCharsets.ISO_8859_1);
    }
    return new ServerConfig(
        bindAddress,
        wsPort,
        gwPort,
        gamePort,
        dbPath.toAbsolutePath().toString(),
        resourceRoot.toString(),
        ServerConfig.FrameMode.FRAMED,
        4096,
        "测试区",
        "COMFORTABLE",
        "127.0.0.1",
        logLevel,
        false,
        65389,
        false,
        false,
        replyIndices,
        false,
        6,
        8,
        30,
        15,
        false,
        "",
        SoloBalance.from(new Properties()));
  }

  private static ServerConfig testConfigWithResource(
      String bindAddress, int wsPort, int gwPort, int gamePort, Path dbPath, Path resourceRoot) {
    return new ServerConfig(
        bindAddress,
        wsPort,
        gwPort,
        gamePort,
        dbPath.toAbsolutePath().toString(),
        resourceRoot.toAbsolutePath().toString(),
        ServerConfig.FrameMode.FRAMED,
        4096,
        "测试区",
        "COMFORTABLE",
        "127.0.0.1",
        "INFO",
        false,
        65389,
        false,
        false,
        "13",
        false,
        6,
        8,
        30,
        15,
        false,
        "",
        SoloBalance.from(new Properties()));
  }

  private static int freePort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
      return socket.getLocalPort();
    }
  }

  private static boolean isPortAccepting(int port) {
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 300);
      return true;
    } catch (Exception unreachable) {
      return false;
    }
  }

  private static boolean canAcquireLock(Path lockPath) {
    try (FileChannel channel =
        FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
      FileLock lock = channel.tryLock();
      if (lock == null) {
        return false;
      }
      lock.release();
      return true;
    } catch (Exception busy) {
      return false;
    }
  }

  private static Object readField(Object target, String name) throws Exception {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(target);
  }

  private static void writeField(Object target, String name, Object value) throws Exception {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }

  private static IllegalArgumentException expectIllegalArgument(
      ThrowingRunnable action, String label) throws Exception {
    try {
      action.run();
      throw new AssertionError("Expected IllegalArgumentException for " + label);
    } catch (IllegalArgumentException expected) {
      assertions++;
      return expected;
    }
  }

  private static IllegalStateException expectIllegalState(ThrowingRunnable action, String label)
      throws Exception {
    try {
      action.run();
      throw new AssertionError("Expected IllegalStateException for " + label);
    } catch (IllegalStateException expected) {
      assertions++;
      return expected;
    }
  }

  private static IllegalArgumentException expectReflectedIllegalArgument(
      ThrowingRunnable action, String label) throws Exception {
    try {
      action.run();
      throw new AssertionError("Expected InvocationTargetException(IllegalArgumentException) for " + label);
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof IllegalArgumentException expected) {
        assertions++;
        return expected;
      }
      throw new AssertionError("Unexpected cause for " + label, wrapped.getCause());
    }
  }

  private static IllegalStateException expectReflectedIllegalState(
      ThrowingRunnable action, String label) throws Exception {
    try {
      action.run();
      throw new AssertionError("Expected InvocationTargetException(IllegalStateException) for " + label);
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof IllegalStateException expected) {
        assertions++;
        return expected;
      }
      throw new AssertionError("Unexpected cause for " + label, wrapped.getCause());
    }
  }

  private static void withProperties(Map<String, String> overrides, ThrowingRunnable body)
      throws Exception {
    Map<String, String> previous = new LinkedHashMap<>();
    for (Map.Entry<String, String> entry : overrides.entrySet()) {
      previous.put(entry.getKey(), System.getProperty(entry.getKey()));
      if (entry.getValue().isEmpty()) {
        System.clearProperty(entry.getKey());
      } else {
        System.setProperty(entry.getKey(), entry.getValue());
      }
    }
    try {
      body.run();
    } finally {
      for (Map.Entry<String, String> entry : previous.entrySet()) {
        if (entry.getValue() == null) {
          System.clearProperty(entry.getKey());
        } else {
          System.setProperty(entry.getKey(), entry.getValue());
        }
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
