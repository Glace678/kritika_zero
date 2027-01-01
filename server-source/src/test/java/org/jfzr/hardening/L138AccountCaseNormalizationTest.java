/* 【模块职责】定向回归验证网关与游戏服回写库内规范账号及跨大小写会话索引、账号锁、删角驱逐与账号ID解析。
 * 【上游入口与下游输出】使用隔离临时 SQLite 库与 EmbeddedChannel 驱动 GatewayHandler、GameHandler、CharacterLifecycle 与 StagePresentationFrames。
 * 【线程模型与不变量】测试仅操作临时目录与临时库，结束后关闭 GameContext、Database 并清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 handler 账号归一化或顶号逻辑后运行本类 main。
 */

package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L138AccountCaseNormalizationTest {
  private static final int OP_LOGON = 28971;
  private static final int OP_SWITCH_CHANNEL = 46725;
  private static final String CANONICAL_LOGIN = "Alice";
  private static final String PASSWORD = "SecretPassword123!";
  private static final String HERO_NAME = "AliceHero";
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L138AccountCaseNormalizationTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l138-account-case-");
    try {
      testGatewayCanonicalLoginWriteback(tempDir);
      testGameHandlerSwitchCanonicalizationAndCrossCaseEviction(tempDir);
      testCharacterLifecycleCrossCaseDeleteEviction(tempDir);
      testStagePresentationResolveDbAccountId(tempDir);
      System.out.println(
          "PASS L138AccountCaseNormalizationTest checks=" + CHECKS.get());
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static ServerConfig testConfig(Path dbPath) {
    Path resDir =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal")
            : Path.of("../resource-minimal");
    ServerConfig base = ServerConfig.load();
    return new ServerConfig(
        base.bindAddress(),
        base.worldStatusPort(),
        base.gatewayPort(),
        base.gamePort(),
        dbPath.toString(),
        resDir.toAbsolutePath().toString(),
        base.frameMode(),
        base.frameDumpLimit(),
        base.worldName(),
        base.worldStatusText(),
        base.advertiseHost(),
        base.logLevel(),
        base.worldStatusReplyEnabled(),
        base.worldStatusReplyOp(),
        base.handshakeReplyEnabled(),
        false,
        base.loginBatchReplyIndices(),
        base.autoAdvanceEnabled(),
        base.autoAdvanceSec(),
        base.roleListFrom(),
        base.roleListTo(),
        base.keepAliveSec(),
        false,
        base.worldStatusPushHex(),
        base.soloBalance());
  }

  private static GameContext newGameContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static long seedMixedCaseAccount(Database db, String login, String password)
      throws Exception {
    String hash = GatewayHandler.hashSaltedPassword(password);
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO account(login, password_hash, publisher) VALUES(?, ?, 'tencent')",
                Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, login);
      ps.setString(2, hash);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        check(keys.next(), "seeded account must return generated id");
        return keys.getLong(1);
      }
    }
  }

  private static long seedCharacter(Database db, long accountId, String name) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO game_character(account_id, slot_index, name, class_id, level)"
                    + " VALUES(?, 0, ?, 1, 10)",
                Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, accountId);
      ps.setString(2, name);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        check(keys.next(), "seeded character must return generated id");
        return keys.getLong(1);
      }
    }
  }

  private static Packet buildLogonPacket(String account, String password) {
    byte[] narrowPass = (password + "\0").getBytes(StandardCharsets.ISO_8859_1);
    byte[] narrowSig = "sig\0".getBytes(StandardCharsets.ISO_8859_1);
    byte[] body =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(account))
            .bytes(RoleListBuilder.wstr(account))
            .u16(narrowPass.length)
            .bytes(narrowPass)
            .u8(0)
            .u8(0)
            .u16(narrowSig.length)
            .bytes(narrowSig)
            .toByteArray();
    return new Packet(OP_LOGON, body);
  }

  private static Packet buildSwitchChannelPacket(String channel, String account, String ticket) {
    byte[] body =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(channel))
            .bytes(RoleListBuilder.wstr(account))
            .bytes(RoleListBuilder.wstr(ticket))
            .toByteArray();
    return new Packet(OP_SWITCH_CHANNEL, body);
  }

  private static String issueSwitchTicket(GameContext ctx, String channel, String account)
      throws Exception {
    Field ticketsField = ctx.loginFrames().getClass().getDeclaredField("tickets");
    ticketsField.setAccessible(true);
    Object tickets = ticketsField.get(ctx.loginFrames());
    Method issue = tickets.getClass().getMethod("issue", String.class, String.class);
    return (String) issue.invoke(tickets, channel, account);
  }

  private static Object invokeAccountLock(GameHandler handler, String account) throws Exception {
    Method method = GameHandler.class.getDeclaredMethod("accountLock", String.class);
    method.setAccessible(true);
    return method.invoke(handler, account);
  }

  private static Session invokeActiveGameSession(GameHandler handler, String account)
      throws Exception {
    Method method = GameHandler.class.getDeclaredMethod("activeGameSession", String.class);
    method.setAccessible(true);
    return (Session) method.invoke(handler, account);
  }

  private static void testGatewayCanonicalLoginWriteback(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("gateway-canonical.db");
    ServerConfig config = testConfig(dbPath);
    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      long aliceId = seedMixedCaseAccount(db, CANONICAL_LOGIN, PASSWORD);
      seedCharacter(db, aliceId, HERO_NAME);

      try (GameContext ctx = newGameContext(config, db)) {
        GatewayHandler gateway = new GatewayHandler(ctx);
        for (String variant : List.of("alice", "ALICE", "aLiCe")) {
          EmbeddedChannel ch = new EmbeddedChannel();
          Session session = new Session("gw-" + variant, ch, Stage.GATEWAY);
          ctx.sessions().add(session);
          gateway.onPacket(session, buildLogonPacket(variant, PASSWORD));
          awaitEmbeddedLogon(ch, session);

          check(!session.isRevoked(), "gateway logon must succeed for variant=" + variant);
          check(
              CANONICAL_LOGIN.equals(session.account()),
              "gateway must write canonical login 'Alice' for variant="
                  + variant
                  + ", got="
                  + session.account());
          check(
              session.accountId() == aliceId,
              "gateway must bind accountId=" + aliceId + " for variant=" + variant);

          List<CharacterDao.Character> chars = ctx.characters().listByLogin(session.account());
          check(
              chars.size() == 1 && HERO_NAME.equals(chars.get(0).name()),
              "CharacterDao.listByLogin must return AliceHero for variant=" + variant);

          Method authenticatedAccount =
              ctx.loginFrames()
                  .getClass()
                  .getDeclaredMethod("authenticatedAccount", Session.class);
          authenticatedAccount.setAccessible(true);
          long authId = (long) authenticatedAccount.invoke(ctx.loginFrames(), session);
          check(
              authId == aliceId,
              "LoginBusinessFrames.authenticatedAccount must return "
                  + aliceId
                  + " for variant="
                  + variant
                  + ", got="
                  + authId);
          ch.finishAndReleaseAll();
        }

        // Banned account must still be blocked when logging in with a different case variant.
        try (Connection conn = db.open()) {
          FairPlayBanStore.ban(conn, "ACCOUNT", CANONICAL_LOGIN, 3600L, "case_ban_test", "qa");
        }
        EmbeddedChannel bannedCh = new EmbeddedChannel();
        Session bannedSession = new Session("gw-banned", bannedCh, Stage.GATEWAY);
        ctx.sessions().add(bannedSession);
        gateway.onPacket(bannedSession, buildLogonPacket("aLiCe", PASSWORD));
        awaitEmbeddedLogon(bannedCh, bannedSession);
        check(
            bannedSession.isRevoked(),
            "banned account must be revoked when logging in with case variant 'aLiCe'");
        check(!bannedCh.isOpen(), "banned session channel must be closed");
        bannedCh.finishAndReleaseAll();
      }
    }
  }

  private static void awaitEmbeddedLogon(EmbeddedChannel ch, Session session) {
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      ch.runPendingTasks();
      if (!session.account().isEmpty() || session.isRevoked() || !ch.isOpen()) {
        return;
      }
      try {
        Thread.sleep(10L);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    ch.runPendingTasks();
  }

  private static void testGameHandlerSwitchCanonicalizationAndCrossCaseEviction(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("game-eviction.db");
    ServerConfig config = testConfig(dbPath);
    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      long aliceId = seedMixedCaseAccount(db, CANONICAL_LOGIN, PASSWORD);

      try (GameContext ctx = newGameContext(config, db)) {
        GameHandler game = new GameHandler(ctx);

        // 1. Account locks must map all case variants to the exact same monitor.
        Object lockCanonical = invokeAccountLock(game, "Alice");
        check(
            lockCanonical == invokeAccountLock(game, "alice")
                && lockCanonical == invokeAccountLock(game, "ALICE")
                && lockCanonical == invokeAccountLock(game, "aLiCe"),
            "accountLock must return the same monitor object across all case variants");

        // 2. First session claims channel with canonical "Alice".
        String channelId = "ch-1";
        String ticket1 = issueSwitchTicket(ctx, channelId, "Alice");
        EmbeddedChannel ch1 = new EmbeddedChannel();
        Session s1 = new Session("game-s1", ch1, Stage.GAME);
        ctx.sessions().add(s1);
        game.onPacket(s1, buildSwitchChannelPacket(channelId, "Alice", ticket1));

        check(!s1.isRevoked(), "first game session must remain active");
        check(CANONICAL_LOGIN.equals(s1.account()), "first game session account must be Alice");
        check(s1.accountId() == aliceId, "first game session accountId must match");
        check(
            invokeActiveGameSession(game, "Alice") == s1
                && invokeActiveGameSession(game, "aLiCe") == s1,
            "activeGameSession lookup must be case-insensitive");

        // 3. Second session enters with case variant "aLiCe" -> canonicalized & evicts s1.
        String ticket2 = issueSwitchTicket(ctx, channelId, "aLiCe");
        EmbeddedChannel ch2 = new EmbeddedChannel();
        Session s2 = new Session("game-s2", ch2, Stage.GAME);
        ctx.sessions().add(s2);
        game.onPacket(s2, buildSwitchChannelPacket(channelId, "aLiCe", ticket2));

        check(!s2.isRevoked(), "second game session must become the active owner");
        check(
            CANONICAL_LOGIN.equals(s2.account()),
            "second game session account must be canonicalized to Alice, got=" + s2.account());
        check(s2.accountId() == aliceId, "second game session accountId must match");
        check(s1.isRevoked(), "first game session must be revoked by cross-case duplicate login");
        check(!ch1.isOpen(), "first game session channel must be closed");
        check(
            invokeActiveGameSession(game, "Alice") == s2
                && invokeActiveGameSession(game, "ALICE") == s2,
            "activeGameSession must point to second session across case variants");
        check(
            ctx.sessions().activeAccountOwner(CANONICAL_LOGIN) == s2,
            "SessionManager activeAccountOwner must point to second session");

        // 4. Defensive scan: an unnormalized session in SessionManager must also be evicted.
        EmbeddedChannel chStale = new EmbeddedChannel();
        Session stale = new Session("game-stale", chStale, Stage.GAME);
        stale.account("ALICE");
        ctx.sessions().add(stale);

        String ticket3 = issueSwitchTicket(ctx, channelId, "alice");
        EmbeddedChannel ch3 = new EmbeddedChannel();
        Session s3 = new Session("game-s3", ch3, Stage.GAME);
        ctx.sessions().add(s3);
        game.onPacket(s3, buildSwitchChannelPacket(channelId, "alice", ticket3));

        check(!s3.isRevoked(), "third game session must be active");
        check(s2.isRevoked(), "second session must be revoked by third session");
        check(stale.isRevoked(), "injected unnormalized 'ALICE' session must be evicted");
        check(!chStale.isOpen(), "injected unnormalized session channel must be closed");
        check(
            invokeActiveGameSession(game, "Alice") == s3,
            "activeGameSession must point to third session");

        // 5. Disconnect cleans up normalized activeGameSessions entry.
        game.onDisconnect(s3);
        check(
            invokeActiveGameSession(game, "Alice") == null
                && invokeActiveGameSession(game, "alice") == null,
            "onDisconnect must remove session from normalized activeGameSessions");

        ch1.finishAndReleaseAll();
        ch2.finishAndReleaseAll();
        chStale.finishAndReleaseAll();
        ch3.finishAndReleaseAll();
      }
    }
  }

  private static void testCharacterLifecycleCrossCaseDeleteEviction(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("delete-eviction.db");
    ServerConfig config = testConfig(dbPath);
    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      long aliceId = seedMixedCaseAccount(db, CANONICAL_LOGIN, PASSWORD);
      long heroId = seedCharacter(db, aliceId, HERO_NAME);

      try (GameContext ctx = newGameContext(config, db)) {
        GameHandler game = new GameHandler(ctx);

        EmbeddedChannel deleterCh = new EmbeddedChannel();
        Session deleter = new Session("del-owner", deleterCh, Stage.GAME);
        deleter.account(CANONICAL_LOGIN);
        deleter.accountId(aliceId);
        ctx.sessions().add(deleter);

        EmbeddedChannel concurrentCh = new EmbeddedChannel();
        Session concurrent = new Session("del-concurrent", concurrentCh, Stage.GAME);
        concurrent.account("aLiCe");
        concurrent.accountId(aliceId);
        concurrent.characterId((int) heroId);
        ctx.sessions().add(concurrent);

        EmbeddedChannel otherAccountCh = new EmbeddedChannel();
        Session otherAccount = new Session("del-other", otherAccountCh, Stage.GAME);
        otherAccount.account("Bob");
        otherAccount.characterId((int) heroId);
        ctx.sessions().add(otherAccount);

        Class<?> lifecycleClass = Class.forName("org.jfzr.handler.CharacterLifecycle");
        Method cleanup =
            lifecycleClass.getDeclaredMethod(
                "cleanupDeletedCharacterSessions",
                GameHandler.class,
                Session.class,
                String.class,
                long.class);
        cleanup.setAccessible(true);
        cleanup.invoke(null, game, deleter, CANONICAL_LOGIN, heroId);

        check(
            concurrent.isRevoked(),
            "CharacterLifecycle delete eviction must revoke concurrent cross-case session");
        check(
            !concurrentCh.isOpen(),
            "CharacterLifecycle delete eviction must close concurrent cross-case channel");
        check(
            !otherAccount.isRevoked() && otherAccountCh.isOpen(),
            "CharacterLifecycle delete eviction must not revoke unrelated account session");

        deleterCh.finishAndReleaseAll();
        concurrentCh.finishAndReleaseAll();
        otherAccountCh.finishAndReleaseAll();
      }
    }
  }

  private static void testStagePresentationResolveDbAccountId(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("stage-presentation.db");
    ServerConfig config = testConfig(dbPath);
    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      long aliceId = seedMixedCaseAccount(db, CANONICAL_LOGIN, PASSWORD);

      try (GameContext ctx = newGameContext(config, db)) {
        GameHandler game = new GameHandler(ctx);
        Class<?> framesClass = Class.forName("org.jfzr.handler.StagePresentationFrames");
        Method resolve =
            framesClass.getDeclaredMethod("resolveDbAccountId", GameHandler.class, Session.class);
        resolve.setAccessible(true);

        Session lowerSession = new Session("sp-lower", null, Stage.GAME);
        lowerSession.account("aLiCe");
        long resolvedLower = (long) resolve.invoke(null, game, lowerSession);
        check(
            resolvedLower == aliceId,
            "resolveDbAccountId must match 'aLiCe' -> " + aliceId + ", got=" + resolvedLower);

        Session upperSession = new Session("sp-upper", null, Stage.GAME);
        upperSession.account("ALICE");
        long resolvedUpper = (long) resolve.invoke(null, game, upperSession);
        check(
            resolvedUpper == aliceId,
            "resolveDbAccountId must match 'ALICE' -> " + aliceId + ", got=" + resolvedUpper);

        Session fastPathSession = new Session("sp-fast", null, Stage.GAME);
        fastPathSession.account("aLiCe");
        fastPathSession.accountId(999L);
        long resolvedFast = (long) resolve.invoke(null, game, fastPathSession);
        check(
            resolvedFast == 999L,
            "resolveDbAccountId must fast-path session.accountId() when > 0, got=" + resolvedFast);

        Session blankSession = new Session("sp-blank", null, Stage.GAME);
        long resolvedBlank = (long) resolve.invoke(null, game, blankSession);
        check(resolvedBlank == -1L, "resolveDbAccountId must return -1 for blank session");
      }
    }
  }

  private static void deleteRecursively(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                }
              });
    } catch (Exception ignored) {
    }
  }
}
