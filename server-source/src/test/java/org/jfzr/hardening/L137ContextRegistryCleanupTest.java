// 【模块职责】验证 GameContext 关闭与构造失败回滚时对 GuildSync 与 CreateReplyBuilder 静态注册表的清理契约。
// 【上游入口与下游输出】独立回归入口，检验单上下文关闭、双上下文交错关闭及构造失败回滚场景下的引用释放与绑定保护。
// 【线程模型与不变量】所有测试在临时目录隔离运行，结束后恢复全局静态绑定并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 GameContext 静态注册或关闭清理逻辑后必须复跑本回归与 L137ContextLifecycleTest。

package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.game.GuildSync;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.WaveSpawner;

public final class L137ContextRegistryCleanupTest {
  private static int assertions;

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("jfzr-l137-registry-cleanup-");
    GameContext prevBound = currentCreateReplyContext();
    try {
      testSingleContextCloseUnregistersGuildSyncAndUnbindsCreateReply(workDir);
      testInterleavedContextsClosingOldDoesNotUnbindActive(workDir);
      testConstructorFailureBeforeBindDoesNotClobberExistingBinding(workDir);
      System.out.println("PASS L137ContextRegistryCleanupTest (" + assertions + " assertions)");
    } finally {
      CreateReplyBuilder.bind(prevBound);
      deleteTree(workDir);
    }
  }

  private static void testSingleContextCloseUnregistersGuildSyncAndUnbindsCreateReply(Path workDir)
      throws Exception {
    Path dbPath = workDir.resolve("single.db");
    Path resourceRoot = prepareMinimalResources(workDir.resolve("single-res"));
    ServerConfig config = testConfig(dbPath, resourceRoot);
    Database db = new Database(config.databasePath(), config.soloBalance());
    db.applySchema();
    WaveSpawner.View stages = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());

    GameContext ctx = newContext(config, db, stages);
    try {
      GuildSync.registerContext(ctx);
      check(guildContexts().get(db) == ctx, "single: 注册后 GuildSync.CONTEXTS 必须包含当前上下文");
      check(CreateReplyBuilder.available(), "single: 构造完成后 CreateReplyBuilder 必须可用");
      check(currentCreateReplyContext() == ctx, "single: CreateReplyBuilder 必须指向当前上下文");
    } finally {
      ctx.close();
    }

    check(!guildContexts().containsKey(db), "single: close() 后 GuildSync.CONTEXTS 不得残留已关闭 Database");
    check(!CreateReplyBuilder.available(), "single: close() 后 CreateReplyBuilder.available() 必须为 false");
    check(
        CreateReplyBuilder.buildOk("nonexistent", 0, "WARRIOR") == null,
        "single: close() 后调用 CreateReplyBuilder.buildOk 必须返回 null 而非访问已关闭数据库抛异常");

    // 重复关闭应保持幂等安全。
    ctx.close();
    check(!guildContexts().containsKey(db), "single: 重复 close() 后 GuildSync.CONTEXTS 仍不得包含该键");
    check(!CreateReplyBuilder.available(), "single: 重复 close() 后 CreateReplyBuilder 仍保持未绑定");
  }

  private static void testInterleavedContextsClosingOldDoesNotUnbindActive(Path workDir)
      throws Exception {
    Path resourceRoot = prepareMinimalResources(workDir.resolve("interleaved-res"));
    ServerConfig config1 = testConfig(workDir.resolve("ctx1.db"), resourceRoot);
    ServerConfig config2 = testConfig(workDir.resolve("ctx2.db"), resourceRoot);
    WaveSpawner.View stages = WaveSpawner.prepareResourceRoot(config1.effectiveResourceRoot());

    Database db1 = new Database(config1.databasePath(), config1.soloBalance());
    db1.applySchema();
    Database db2 = new Database(config2.databasePath(), config2.soloBalance());
    db2.applySchema();

    GameContext ctx1 = newContext(config1, db1, stages);
    GameContext ctx2 = null;
    try {
      GuildSync.registerContext(ctx1);
      check(currentCreateReplyContext() == ctx1, "interleaved: 创建 ctx1 后绑定应为 ctx1");

      ctx2 = newContext(config2, db2, stages);
      GuildSync.registerContext(ctx2);
      check(currentCreateReplyContext() == ctx2, "interleaved: 创建 ctx2 后应覆盖绑定为 ctx2");
      check(guildContexts().get(db1) == ctx1, "interleaved: GuildSync.CONTEXTS 应包含 ctx1");
      check(guildContexts().get(db2) == ctx2, "interleaved: GuildSync.CONTEXTS 应包含 ctx2");

      // 关闭旧上下文 ctx1 不得误清 ctx2 在 CreateReplyBuilder 中的活跃绑定。
      ctx1.close();
      check(!guildContexts().containsKey(db1), "interleaved: 关闭 ctx1 后 db1 必须从 GuildSync 移除");
      check(guildContexts().get(db2) == ctx2, "interleaved: 关闭 ctx1 不得影响 ctx2 的 GuildSync 注册");
      check(CreateReplyBuilder.available(), "interleaved: 关闭旧 ctx1 不得清空活跃 ctx2 的绑定");
      check(currentCreateReplyContext() == ctx2, "interleaved: 关闭旧 ctx1 后 CreateReplyBuilder 必须仍指向 ctx2");
    } finally {
      if (ctx2 != null) {
        ctx2.close();
      }
      ctx1.close();
    }

    check(!guildContexts().containsKey(db2), "interleaved: 关闭 ctx2 后 db2 必须从 GuildSync 移除");
    check(!CreateReplyBuilder.available(), "interleaved: 关闭活跃 ctx2 后 CreateReplyBuilder 必须解绑");
  }

  private static void testConstructorFailureBeforeBindDoesNotClobberExistingBinding(Path workDir)
      throws Exception {
    Path goodRes = prepareMinimalResources(workDir.resolve("good-res"));
    ServerConfig goodConfig = testConfig(workDir.resolve("good.db"), goodRes);
    Database goodDb = new Database(goodConfig.databasePath(), goodConfig.soloBalance());
    goodDb.applySchema();
    WaveSpawner.View goodStages = WaveSpawner.prepareResourceRoot(goodConfig.effectiveResourceRoot());

    Path badRes = prepareMinimalResources(workDir.resolve("bad-res"));
    Path guildXml = badRes.resolve("Common").resolve("Database").resolve("GuildInfo.xml");
    Files.createDirectories(guildXml.getParent());
    Files.writeString(guildXml, "<corrupt", StandardCharsets.UTF_8);
    ServerConfig badConfig = testConfig(workDir.resolve("bad.db"), badRes);
    Database badDb = new Database(badConfig.databasePath(), badConfig.soloBalance());
    badDb.applySchema();
    WaveSpawner.View badStages = WaveSpawner.prepareResourceRoot(badConfig.effectiveResourceRoot());

    try (GameContext activeCtx = newContext(goodConfig, goodDb, goodStages)) {
      GuildSync.registerContext(activeCtx);
      boolean failedAsExpected = false;
      try {
        newContext(badConfig, badDb, badStages);
      } catch (InvocationTargetException wrapped) {
        failedAsExpected = wrapped.getCause() instanceof IllegalStateException;
      }
      check(failedAsExpected, "ctor-fail-preserve: 损坏 GuildInfo.xml 必须触发构造异常");
      check(!guildContexts().containsKey(badDb), "ctor-fail-preserve: 失败上下文不得残留于 GuildSync");
      check(guildContexts().get(goodDb) == activeCtx, "ctor-fail-preserve: 失败回滚不得影响既有活跃上下文的 GuildSync");
      check(CreateReplyBuilder.available(), "ctor-fail-preserve: 绑定前构造失败不得清空既有 CreateReplyBuilder 绑定");
      check(
          currentCreateReplyContext() == activeCtx,
          "ctor-fail-preserve: 绑定前构造失败后 CreateReplyBuilder 必须仍指向既有活跃上下文");
    }

    check(!guildContexts().containsKey(goodDb), "ctor-fail-preserve: 活跃上下文关闭后 GuildSync 必须清空");
    check(!CreateReplyBuilder.available(), "ctor-fail-preserve: 活跃上下文关闭后 CreateReplyBuilder 必须解绑");
  }

  @SuppressWarnings("unchecked")
  private static Map<Database, GameContext> guildContexts() throws Exception {
    Field field = GuildSync.class.getDeclaredField("CONTEXTS");
    field.setAccessible(true);
    return (Map<Database, GameContext>) field.get(null);
  }

  private static GameContext currentCreateReplyContext() throws Exception {
    Field field = CreateReplyBuilder.class.getDeclaredField("context");
    field.setAccessible(true);
    return (GameContext) field.get(null);
  }

  private static GameContext newContext(
      ServerConfig config, Database db, WaveSpawner.View stages) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(
            ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db, stages);
  }

  private static Path prepareMinimalResources(Path resourceRoot) throws Exception {
    Path fontConfig =
        resourceRoot.resolve("Common").resolve("Database").resolve("FontConfig_zh-Hans.txt");
    Files.createDirectories(fontConfig.getParent());
    Files.writeString(fontConfig, "tr \"TEST_LOCALE_KEY\" = \"测试\"\n", StandardCharsets.UTF_8);

    Path formula =
        resourceRoot
            .resolve("Common")
            .resolve("Script")
            .resolve("Formula")
            .resolve("ScoreFomula.lua");
    Files.createDirectories(formula.getParent());
    Files.writeString(
        formula,
        "function CalculateScore(avgChainkill, avgMultikill)\n"
            + "  return avgChainkill * 1.0 + avgMultikill * 1.0\n"
            + "end\n",
        StandardCharsets.ISO_8859_1);
    return resourceRoot;
  }

  private static ServerConfig testConfig(Path dbPath, Path resourceRoot) {
    return new ServerConfig(
        "127.0.0.1",
        18001,
        18002,
        18003,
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

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions++;
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(L137ContextRegistryCleanupTest::deleteQuietly);
    } catch (Exception failure) {
      System.err.println("cleanup walk failed: " + failure.getMessage());
    }
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (Exception failure) {
      System.err.println("cleanup delete failed: " + failure.getMessage());
    }
  }
}
