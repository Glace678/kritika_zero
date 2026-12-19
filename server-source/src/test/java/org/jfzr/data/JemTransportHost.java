/*
 * 【模块职责】隔离测试组合，用正式监听、授权和任务处理器跑普通玩家路径。
 * 【上游入口与下游输出】只读经校验的小型原件投影，输出本机会话和一次就绪通知。
 * 【线程模型与不变量】三个监听共用常规事件线程；标准输入关闭就回收所有独立服务。
 * 【安全修改指南】仅测试；不改 Bootstrap、认证或加密。禁止运行于公共地址或真实玩家库。
 */
package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.handler.WorldStatusHandler;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.net.TcpService;
import org.jfzr.session.Stage;
import org.jfzr.world.quest.QuestXmlCorpus;

public final class JemTransportHost {
  private JemTransportHost() {}

  public static void main(String[] args) throws Exception {
    Path input = Path.of(args[0]).toRealPath();
    Path work = Path.of(args[1]).toRealPath();
    Path assets = Path.of(args[2]).toRealPath();
    var configuration = ServerConfig.load();
    validate(input, work, assets, configuration);
    Path target = work.resolve("test-only.db");
    if (args[3].equals("initialize")) {
      require(!Files.exists(target), "fresh test-only DB required");
      Files.copy(input, target);
      prepare(target, assets);
    } else {
      verifyColdRestart(work, target, args[3]);
    }
    var constructor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    constructor.setAccessible(true);
    try (var game = constructor.newInstance(configuration,
        new Database(target.toString(), configuration.soloBalance()))) {
      listen(game, configuration);
    }
  }

  private static void validate(Path input, Path work, Path assets, ServerConfig cfg) throws Exception {
    String reference = "07c75e86cd446d5a4bec749db63c6d0fc9768a023f4bd88c53969e94f0872b76";
    require(reference.equals(QuestXmlCorpus.digest(input)), "unapproved zero-player projection");
    require(work.getFileName().toString().startsWith("owned-transport-") && !input.startsWith(work)
        && !work.startsWith(assets) && !assets.startsWith(work), "overlapping live test paths");
    require(cfg.databasePath().equals(work.resolve("test-only.db").toString())
        && cfg.resourceRoot().equals(assets.toString()),
        "unexpected destination");
    require(cfg.bindAddress().equals("127.0.0.1") && cfg.advertiseHost().equals("127.0.0.1")
        && Boolean.getBoolean("jfzr.launcher.enabled") && cfg.loginBatchReplayEnabled()
        && cfg.frameMode() == ServerConfig.FrameMode.FRAMED, "not the normal authorized loopback test");
    var ports = List.of(cfg.worldStatusPort(), cfg.gatewayPort(), cfg.gamePort(),
        Integer.getInteger("jfzr.launcher.port", 0));
    require(ports.stream().allMatch(port -> port > 1024 && port < 65536)
        && new HashSet<>(ports).size() == 4, "nonunique fixed isolated listeners");
    Path key = Path.of(System.getProperty("jfzr.launcher.key")).toRealPath();
    require(key.getParent().equals(work) && key.getFileName().toString().equals("local-launcher.key"),
        "unauthorized control credential location");
  }

  private static void verifyColdRestart(Path work, Path target, String digest) throws Exception {
    Path seal = work.resolve("closed-test-only.sha256");
    require(digest.matches("[a-f0-9]{64}") && Files.isRegularFile(seal) && !Files.isSymbolicLink(seal)
        && Files.readString(seal).trim().equals(digest), "unsealed test fixture restart");
    require(Files.isRegularFile(target) && !Files.isSymbolicLink(target) && Files.size(target) <= 8 * 1024 * 1024
        && digest.equals(QuestXmlCorpus.digest(target)), "unexpected close-state test bytes");
  }

  private static void prepare(Path target, Path assets) throws Exception {
    try (var db = new Database(target.toString())) {
      JemGuideTrial.setup(db, assets, "chain");
      JemGuideTrial.installOriginalRules(db, assets);
      DirectPurchaseMigration.apply(db);
      LoginProtocolMigration.apply(db, assets.toString());
      InputCommandMigration.apply(db, assets.toString());
      LoginConfigurationMigration.apply(db, assets.toString());
    }
  }

  private static void listen(GameContext game, ServerConfig cfg) throws Exception {
    var boss = TcpService.createSharedBoss();
    var workers = TcpService.createSharedWorker();
    var listeners = new ArrayList<TcpService>();
    listeners.add(new TcpService(cfg.bindAddress(), cfg.worldStatusPort(), Stage.WORLD_STATUS,
        new WorldStatusHandler(game), game, boss, workers));
    listeners.add(new TcpService(cfg.bindAddress(), cfg.gatewayPort(), Stage.GATEWAY,
        new GatewayHandler(game), game, boss, workers));
    listeners.add(new TcpService(cfg.bindAddress(), cfg.gamePort(), Stage.GAME,
        new GameHandler(game), game, boss, workers));
    try (var launcher = new LauncherApi(game)) {
      for (var listener : listeners) {
        listener.start();
      }
      System.out.println("QA_LOOPBACK_READY");
      System.out.flush();
      while (System.in.read() != -1) {
        // Driver closes its control pipe when observation is complete.
      }
    } finally {
      listeners.forEach(TcpService::close);
      TcpService.shutdownGroup(boss);
      TcpService.shutdownGroup(workers);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }
}
