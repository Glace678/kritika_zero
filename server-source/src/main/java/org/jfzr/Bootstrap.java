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

  public Bootstrap() {
  }

  public static void main(String[] var0) throws Exception {
    ServerConfig var1 = ServerConfig.load();
    List<String> var2 = Arrays.asList(var0);
    if (var2.isEmpty()) {
      preflight(var1);
    }
    log.info(
      "JFZR \u5b66\u4e60\u7528\u670d\u52a1\u7aef\u542f\u52a8 | \u7ed1\u5b9a={} WS={} GW={} GAME={}",
      new Object[]{var1.bindAddress(), var1.worldStatusPort(), var1.gatewayPort(), var1.gamePort()}
    );
    log.info("Source build: TCP framing, Sbox encryption, SQLite and gameplay modules enabled");
    boolean protect = var2.isEmpty() && Boolean.getBoolean("jfzr.p9.guardian");
    try (var guard = protect ? new org.jfzr.data.SaveGuardianService(Path.of(var1.databasePath()),
            Integer.getInteger("jfzr.p9.keep", 5)) : null) {
      if (guard != null && guard.recoverIfNeeded()) log.warn("Recovered a verified offline snapshot");
      run(var1, var2, guard);
    }
  }

  private static void run(ServerConfig var1, List<String> var2, org.jfzr.data.SaveGuardianService guard)
      throws Exception {
    GameContext var3 = GameContext.create(var1);
    if (var2.isEmpty() && Boolean.getBoolean("jfzr.p9.endgame") && var3.database().solo().enabled()) {
      org.jfzr.feature.Phase9Endgame.install(var3.database());
    }
    if (guard != null) guard.start();
    if (var2.contains("--schema-only")) {
      log.info("--schema-only \u5b8c\u6210\uff0c\u9000\u51fa");
      var3.close();
    } else if (var2.contains("--cn-name") || var2.contains("--localize")) {
      Locale.load(var1.resourceRoot());
      log.info(
        "\u5f00\u59cb\u4e2d\u6587\u5bf9\u9f50\uff08\u4e3a\u6bcf\u5f20\u8868\u7684 Name/Desc \u7b49\u5217\u8865 *_cn\uff09\uff0c\u672c\u5730\u5316\u6761\u76ee {} \u6761",
        Locale.size()
      );
      LocalizeImporter.Report var16 = new LocalizeImporter(var3.database()).localizeAll();
      log.info("\u4e2d\u6587\u5bf9\u9f50\u7ed3\u679c\uff1a{}", var16);
      var3.close();
    } else if (var2.contains("--relink")) {
      log.info(
        "\u5f00\u59cb\u91cd\u5efa\u8868\u95f4\u5173\u7cfb\uff08\u7236\u952e\u89e3\u6790 / \u5916\u952e\u6307\u9488 / \u7d22\u5f15 / \u89c6\u56fe\uff09..."
      );
      log.info("\u5173\u7cfb\u91cd\u5efa\u7ed3\u679c\uff1a{}", new RelationBuilder(var3.database()).build());
      log.info(
        "\u63d0\u793a\uff1a\u9700\u8981\u5b8c\u6574\u7684\u5173\u7cfb\u666e\u67e5\u8868 sdb_relation\uff08340 \u6761\u5f15\u7528 + \u89e3\u6790\u7387\uff09\u65f6\uff0c\u8fd0\u884c node tools/relink_db.mjs"
      );
      var3.close();
    } else {
      record Seed(int slot, String name, String classCode) {
      }

      if (var2.contains("--seed-characters")) {
        AccountDao.Account var15 = var3.accounts().findOrCreate("2592666767", "");

        for (Seed var23 : List.of(
          new Seed(0, "\u6d6e\u751f\u82e5\u68a6\u5f61", "SIDECHARACTER1"),
          new Seed(1, "\u6d6e\u751f\u5982\u68a6", "THIEF"),
          new Seed(2, "\u6d6e\u751f\u5982\u68a6\u5f61", "SIDECHARACTER3")
        )) {
          int var8 = var3.classIdOf(var23.classCode());
          CharacterDao.Character var9 = var3.characters().findByLoginAndName("2592666767", var23.name());
          long var10;
          if (var9 != null) {
            log.info("  \u89d2\u8272\u5df2\u5b58\u5728 slot={} name='{}' id={} classId={}", new Object[]{var23.slot(), var23.name(), var9.id(), var9.classId()});
            var10 = var9.id();
          } else {
            CharacterDao.Character var12 = var3.characters().create(var15.id(), var23.slot(), var23.name(), var8);
            var10 = var12.id();
            log.info(
              "  + \u8865\u89d2\u8272 slot={} name='{}' classCode={} classId={} id={}",
              new Object[]{var23.slot(), var23.name(), var23.classCode(), var8, var12.id()}
            );
          }

          var3.seedAppearanceFromFrames(var10, var23.name());
        }

        log.info(
          "--seed-characters \u5b8c\u6210\uff1a\u8d26\u53f7 {} \u73b0\u6709 {} \u4e2a\u89d2\u8272",
          var15.login(),
          var3.characters().listByLogin(var15.login()).size()
        );
        var3.close();
      } else if (var2.contains("--import-sdb")) {
        Path var14 = Path.of(var1.resourceRoot()).resolve("Common").resolve("Database");
        log.info("\u5f00\u59cb\u5bfc\u5165 SDB: {}", var14.toAbsolutePath());
        List var18 = new SdbImporter(var3.database()).importAll(var14);
        log.info("SDB \u5bfc\u5165\u5b8c\u6210\uff1a{} \u5f20\u8868", var18.size());

        for (SdbImporter.TableResult var7 : (java.lang.Iterable<SdbImporter.TableResult>)(java.lang.Iterable<?>)(var18)) {
          log.info("  {} <- {} ({} \u884c, {} \u5217)", new Object[]{var7.table(), var7.sourceFile(), var7.rows(), var7.columns()});
        }

        log.info("SDB \u5bfc\u5165\u540e\u81ea\u52a8\u8865\u4e2d\u6587\u5217 ...");
        Locale.load(var1.resourceRoot());
        log.info("\u4e2d\u6587\u5bf9\u9f50\u7ed3\u679c\uff1a{}", new LocalizeImporter(var3.database()).localizeAll());
        log.info("SDB \u5bfc\u5165\u540e\u81ea\u52a8\u91cd\u5efa\u8868\u95f4\u5173\u7cfb ...");
        log.info("\u5173\u7cfb\u91cd\u5efa\u7ed3\u679c\uff1a{}", new RelationBuilder(var3.database()).build());
        log.info("\u63d0\u793a\uff1a\u5b8c\u6574\u5173\u7cfb\u767b\u8bb0\u8868\u89c1 node tools/relink_db.mjs\uff08\u5199\u5165 sdb_relation\uff09");
        var3.close();
      } else {
        var sharedBoss = TcpService.createSharedBoss();
        var sharedWorker = TcpService.createSharedWorker();
        ArrayList<TcpService> var4 = new ArrayList<>();
        var4.add(new TcpService(var1.bindAddress(), var1.worldStatusPort(), Stage.WORLD_STATUS, new WorldStatusHandler(var3), var3, sharedBoss, sharedWorker));
        var4.add(new TcpService(var1.bindAddress(), var1.gatewayPort(), Stage.GATEWAY, new GatewayHandler(var3), var3, sharedBoss, sharedWorker));
        org.jfzr.admin.SqliteWriteBatchEngine lane;
        try {
          lane = Boolean.getBoolean("jfzr.p9.endgame") && var3.database().solo().enabled()
              ? new org.jfzr.admin.SqliteWriteBatchEngine(var3.database(),5,2) : null;
        } catch (Exception failure) {
          TcpService.shutdownGroup(sharedBoss);
          TcpService.shutdownGroup(sharedWorker);
          var3.close();
          throw failure;
        }
        var4.add(new TcpService(var1.bindAddress(), var1.gamePort(), Stage.GAME, new GameHandler(var3,lane), var3, sharedBoss, sharedWorker));

        LauncherApi var17;
        try {
          for (TcpService service : var4) {
            service.start();
          }
          var17 = Boolean.getBoolean("jfzr.launcher.enabled") ? new LauncherApi(var3) : null;
        } catch (Exception var13) {
          var4.forEach(TcpService::close);
          TcpService.shutdownGroup(sharedBoss);
          TcpService.shutdownGroup(sharedWorker);
          releaseLane(lane);
          var3.close();
          throw var13;
        }

        CountDownLatch var20 = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean closing = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable cleanup = () -> {
          if (!closing.compareAndSet(false, true)) return;
          log.info("\u6536\u5230\u9000\u51fa\u4fe1\u53f7\uff0c\u6b63\u5728\u5173\u95ed ...");
          var4.forEach(TcpService::close);
          TcpService.shutdownGroup(sharedBoss);
          TcpService.shutdownGroup(sharedWorker);
          if (var17 != null) {
            var17.close();
          }

          releaseLane(lane);
          var3.close();
          var20.countDown();
        };
        Runtime.getRuntime().addShutdownHook(new Thread(cleanup, "server-shutdown"));
        log.info(
          "\u670d\u52a1\u7aef\u5c31\u7eea\u3002\u5ba2\u6237\u7aef systemconfig \u8bf7\u6307\u5411 gateway={}:{}", var1.advertiseHost(), var1.gatewayPort()
        );
        log.info("\u5f53\u524d opcode \u5f85\u5b9e\u73b0\u6e05\u5355: {}", var3.unhandledOpcodes());
        if (Boolean.getBoolean("jfzr.p9.heapInfo")) {
          // Same DiagnosticCommand operation as jcmd GC.heap_info, without opening a diagnostics listener.
          var commands = java.lang.management.ManagementFactory.getPlatformMBeanServer();
          var object = new javax.management.ObjectName("com.sun.management:type=DiagnosticCommand");
          Object info = commands.invoke(object, "gcHeapInfo", new Object[]{new String[0]},
                  new String[]{String[].class.getName()});
          log.info("P9_HEAP {}", info);
        }
        String controlFile = System.getProperty("jfzr.control.file", "");
        try (var console = org.jfzr.admin.AdminControlPlane.configured(var3.database(), var3.sessions(),lane);
             LocalControl control = controlFile.isBlank() ? null : new LocalControl(controlFile, var20::countDown)) {
          var20.await();
        } finally {
          cleanup.run();
        }
      }
    }
  }

  private static void releaseLane(org.jfzr.admin.SqliteWriteBatchEngine lane) {
    if (lane==null)return;
    try { lane.close(); }
    catch(InterruptedException e){ Thread.currentThread().interrupt();log.warn("P9 shutdown interrupted",e); }
    catch(Exception e){ log.warn("P9 lane close",e); }
  }

  private static void preflight(ServerConfig config) throws Exception {
    if (!java.nio.file.Files.isRegularFile(Path.of(config.resourceRoot(), "Common", "Database", "DBList.xml"))) {
      throw new IllegalArgumentException("Resource root does not contain Common/Database/DBList.xml: " + config.resourceRoot());
    }
    java.util.Set<Integer> ports = new java.util.HashSet<>();
    for (int port : new int[]{config.worldStatusPort(), config.gatewayPort(), config.gamePort()}) {
      if (port < 1 || port > 65535 || !ports.add(port)) {
        throw new IllegalArgumentException("Ports must be distinct and between 1 and 65535: " + port);
      }
      try (java.net.ServerSocket socket = new java.net.ServerSocket()) {
        socket.setReuseAddress(false);
        socket.bind(new java.net.InetSocketAddress(config.bindAddress(), port));
      } catch (java.io.IOException e) {
        throw new java.io.IOException("Cannot listen on " + config.bindAddress() + ":" + port + "; stop the other server or choose different ports", e);
      }
    }
  }
}
