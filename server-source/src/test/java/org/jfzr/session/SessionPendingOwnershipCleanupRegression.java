// 【模块职责】验证 Session 侧 pendingOwnershipCleanup 标记解耦活跃写入权与断连清理权的 5 个核心场景。
// 【上游入口与下游输出】在隔离临时 SQLite 库与 EmbeddedChannel 上驱动真实 GameContext/GameHandler/SessionManager。
// 【线程模型与不变量】所有测试在临时目录执行并显式释放通道与上下文，验证吊销必清理、顶号不误清与严格幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 Session/SessionManager 所有权或断连清理路径后须复跑本用例。

package org.jfzr.session;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;

public final class SessionPendingOwnershipCleanupRegression {
  private static final int OP_LOGOFF = 0x7B9C;
  private static int checks;

  private SessionPendingOwnershipCleanupRegression() {}

  private static void check(boolean condition, String label) {
    checks++;
    if (!condition) {
      throw new AssertionError("SessionPendingOwnershipCleanupRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path workDir = Files.createTempDirectory("session-pending-cleanup-");
    Path dbPath = workDir.resolve("cleanup.db");
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      ctx = openContext(workDir, dbPath, db);
      GameHandler game = new GameHandler(ctx);
      verifyScenario1OpLogOff(ctx, game);
      verifyScenario1OpLogOffNullChannel(ctx, game);
      verifyScenario2RevokeAccountSessions(ctx, game);
      verifyScenario3ReapInactive(ctx, game);
      verifyScenario3ReapInactiveClosedAndNullChannel(ctx);
      verifyScenario4DisplacementDoesNotCleanOld(ctx, game);
      verifyScenario5InactiveAndGatewayRevoke(ctx);
      System.out.println("SESSION_PENDING_OWNERSHIP_CLEANUP_OK checks=" + checks);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(workDir);
    }
  }

  private static GameContext openContext(Path workDir, Path dbPath, Database db) throws Exception {
    db.applySchema();
    ServerConfig config =
        new ServerConfig(
            "127.0.0.1", 23343, 23342, 23341, dbPath.toString(), workDir.toString(),
            ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
            false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", SoloBalance.VANILLA);
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static CharacterDao.Character seedAccountAndRole(
      GameContext ctx, String login, String roleName) {
    ctx.accounts().findOrCreate(login, "hash");
    CharacterDao.Character role = ctx.characters().create(login, 0, roleName, 1, 20, null, null);
    check(role != null, "seed character for " + login);
    return role;
  }

  private static Session bindActiveGameSession(
      GameContext ctx, String id, EmbeddedChannel ch, String login, CharacterDao.Character role) {
    Session session = new Session(id, ch, Stage.GAME);
    session.account(login);
    session.accountId(role.accountId());
    session.selectCharacter(role);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    check(ctx.sessions().isActiveAccountOwner(session), "session must own account: " + id);
    return session;
  }

  // 场景 1：OP_LOGOFF (0x7B9C) 主动下线
  private static void verifyScenario1OpLogOff(GameContext ctx, GameHandler game) {
    String login = "sc1_logoff_acc";
    CharacterDao.Character role = seedAccountAndRole(ctx, login, "Sc1Hero");
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = bindActiveGameSession(ctx, "sc1-logoff", ch, login, role);
    try {
      game.onPacket(session, new Packet(OP_LOGOFF, new byte[0]));
      check(session.isRevoked(), "S1: OP_LOGOFF must revoke session");
      check(ctx.sessions().activeAccountOwner(login) == null, "S1: active owner cleared on logoff");

      // 重复 revoke() 幂等且不清除待执行清理凭据
      session.revoke();
      ch.close().syncUninterruptibly();
      game.onDisconnect(session);

      check(session.isSharedStateCleaned(), "S1: onDisconnect must clean shared state");
      check(!session.tryClaimCharacterDetach(), "S1: character detach must already be claimed");
      check(
          !ctx.sessions().releaseAccountOwnership(session),
          "S1: repeated releaseAccountOwnership must return false");
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyScenario1OpLogOffNullChannel(GameContext ctx, GameHandler game) {
    String login = "sc1_logoff_null_acc";
    CharacterDao.Character role = seedAccountAndRole(ctx, login, "Sc1NullHero");
    Session session = bindActiveGameSession(ctx, "sc1-logoff-null", null, login, role);
    try {
      game.onPacket(session, new Packet(OP_LOGOFF, new byte[0]));
      check(session.isRevoked(), "S1-null: OP_LOGOFF must revoke session");
      check(session.isSharedStateCleaned(), "S1-null: null-channel logoff must clean shared state");
      check(!session.tryClaimCharacterDetach(), "S1-null: character detach must be claimed");
      check(
          !ctx.sessions().releaseAccountOwnership(session),
          "S1-null: repeated releaseAccountOwnership must return false");
    } finally {
      ctx.sessions().remove(session);
    }
  }

  // 场景 2：revokeAccountSessions 封禁踢出
  private static void verifyScenario2RevokeAccountSessions(GameContext ctx, GameHandler game) {
    String login = "sc2_ban_kick_acc";
    CharacterDao.Character role = seedAccountAndRole(ctx, login, "Sc2Hero");
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = bindActiveGameSession(ctx, "sc2-ban", ch, login, role);
    try {
      int revokedCount = ctx.sessions().revokeAccountSessions(login);
      check(revokedCount == 1, "S2: revokeAccountSessions must revoke active session");
      check(session.isRevoked(), "S2: session must be revoked");
      check(ctx.sessions().activeAccountOwner(login) == null, "S2: activeAccountOwner must be null");

      game.onDisconnect(session);
      check(session.isSharedStateCleaned(), "S2: onDisconnect must clean shared state");
      check(!session.tryClaimCharacterDetach(), "S2: character detach must be claimed");
      check(
          !ctx.sessions().releaseAccountOwnership(session),
          "S2: second releaseAccountOwnership must return false");
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  // 场景 3：reapInactive 空闲超时回收
  private static void verifyScenario3ReapInactive(GameContext ctx, GameHandler game) {
    String login = "sc3_reap_idle_acc";
    CharacterDao.Character role = seedAccountAndRole(ctx, login, "Sc3Hero");
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = bindActiveGameSession(ctx, "sc3-reap", ch, login, role);
    try {
      List<Session> reaped = ctx.sessions().reapInactive(Duration.ZERO);
      check(reaped.contains(session), "S3: reapInactive must reap idle session");
      check(session.isRevoked(), "S3: reaped session must be revoked");
      check(!ch.isOpen(), "S3: reaped session channel must be closed");
      check(ctx.sessions().activeAccountOwner(login) == null, "S3: active owner must be null");

      game.onDisconnect(session);
      check(session.isSharedStateCleaned(), "S3: onDisconnect must clean shared state after reap");
      check(!session.tryClaimCharacterDetach(), "S3: character detach must be claimed");
      check(
          !ctx.sessions().releaseAccountOwnership(session),
          "S3: second releaseAccountOwnership must return false");
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyScenario3ReapInactiveClosedAndNullChannel(GameContext ctx) {
    SessionManager localManager = new SessionManager();
    Session nullChSession = new Session("sc3-reap-null", null, Stage.GAME);
    nullChSession.account("sc3_null_reap");
    localManager.add(nullChSession);
    localManager.claimAccountOwnership(nullChSession);
    List<Session> reaped = localManager.reapInactive(Duration.ZERO);
    check(reaped.contains(nullChSession), "S3-null: reapInactive must reap null-channel session");
    check(
        !localManager.releaseAccountOwnership(nullChSession),
        "S3-null: null-channel reap must consume pending cleanup to avoid dangling token");

    EmbeddedChannel closedCh = new EmbeddedChannel();
    Session closedSession = new Session("sc3-reap-closed", closedCh, Stage.GAME);
    closedSession.account("sc3_closed_reap");
    localManager.add(closedSession);
    localManager.claimAccountOwnership(closedSession);
    closedCh.close().syncUninterruptibly();
    localManager.reapInactive(Duration.ZERO);
    check(
        !localManager.releaseAccountOwnership(closedSession),
        "S3-closed: already-closed channel reap must consume pending cleanup");
    closedCh.finishAndReleaseAll();
  }

  // 场景 4：顶号替换防误清
  private static void verifyScenario4DisplacementDoesNotCleanOld(GameContext ctx, GameHandler game) {
    String login = "sc4_displace_acc";
    CharacterDao.Character role = seedAccountAndRole(ctx, login, "Sc4Hero");
    EmbeddedChannel chA = new EmbeddedChannel();
    EmbeddedChannel chB = new EmbeddedChannel();
    Session sessionA = bindActiveGameSession(ctx, "sc4-a", chA, login, role);
    Session sessionB = new Session("sc4-b", chB, Stage.GAME);
    sessionB.account(login);
    sessionB.accountId(role.accountId());
    sessionB.selectCharacter(role);
    ctx.sessions().add(sessionB);
    try {
      Session displaced = ctx.sessions().claimAccountOwnership(sessionB);
      check(displaced == sessionA, "S4: claimAccountOwnership(B) must displace A");
      check(ctx.sessions().isActiveAccountOwner(sessionB), "S4: B must be active owner");

      sessionA.revoke();
      check(
          !ctx.sessions().releaseAccountOwnership(sessionA),
          "S4: displaced A releaseAccountOwnership must return false");
      game.onDisconnect(sessionA);
      check(!sessionA.isSharedStateCleaned(), "S4: displaced A must not clean shared state");
      check(ctx.sessions().isActiveAccountOwner(sessionB), "S4: B must remain active owner");
    } finally {
      ctx.sessions().remove(sessionA);
      ctx.sessions().remove(sessionB);
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
    }
  }

  // 场景 5：非活跃/网关会话吊销
  private static void verifyScenario5InactiveAndGatewayRevoke(GameContext ctx) {
    String login = "sc5_inactive_acc";
    EmbeddedChannel gwCh = new EmbeddedChannel();
    EmbeddedChannel gameCh = new EmbeddedChannel();
    Session gwSession = new Session("sc5-gw", gwCh, Stage.GATEWAY);
    gwSession.account(login);
    ctx.sessions().add(gwSession);

    Session unboundGame = new Session("sc5-unbound-game", gameCh, Stage.GAME);
    unboundGame.account(login);
    ctx.sessions().add(unboundGame);
    try {
      gwSession.revoke();
      check(
          !ctx.sessions().releaseAccountOwnership(gwSession),
          "S5: revoked GATEWAY session must return false on releaseAccountOwnership");

      ctx.sessions().revokeAccountSessions(login);
      check(
          !ctx.sessions().releaseAccountOwnership(unboundGame),
          "S5: revoked non-owner GAME session must return false on releaseAccountOwnership");

      // 换绑账号也不置位 pendingOwnershipCleanup
      EmbeddedChannel switchCh = new EmbeddedChannel();
      Session switchSession = new Session("sc5-switch-acc", switchCh, Stage.GAME);
      switchSession.account("sc5_acc_old");
      ctx.sessions().add(switchSession);
      ctx.sessions().claimAccountOwnership(switchSession);
      switchSession.account("sc5_acc_new");
      check(
          !ctx.sessions().releaseAccountOwnership(switchSession),
          "S5: account rebind must not set pendingOwnershipCleanup");
      ctx.sessions().remove(switchSession);
      switchCh.finishAndReleaseAll();
    } finally {
      ctx.sessions().remove(gwSession);
      ctx.sessions().remove(unboundGame);
      gwCh.finishAndReleaseAll();
      gameCh.finishAndReleaseAll();
    }
  }
}
