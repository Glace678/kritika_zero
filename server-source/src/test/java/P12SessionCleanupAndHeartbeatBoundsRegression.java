/* 【模块职责】定向回归验证登出、断线、切角与顶号主路径上的安全键盘/验证码/心跳状态清理及心跳表有界驱逐。
 * 【上游入口与下游输出】使用临时 SQLite 库、GameHandler 与 P12EventSessionService 验证清理契约与容量上限。
 * 【线程模型与不变量】测试绝不触碰真实存档库；通过可注入时钟确定性验证过期驱逐与最老条目淘汰，结束后回收资源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 P12EventSessionService 或 SessionGatewayRouter 清理逻辑后运行本类 main。
 */

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class P12SessionCleanupAndHeartbeatBoundsRegression {
  private static final int OP_LOGOFF = P12EventSessionService.OP_LOGOFF;
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private P12SessionCleanupAndHeartbeatBoundsRegression() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static void issueSecurityKeyboard(P12WaveStateDao dao, Session session) {
    Map<String, Object> overrides = new HashMap<>();
    int charId = Math.max(0, session.characterId());
    P12EventSessionService.handleWave5(
        dao,
        charId,
        session,
        "SessionSystem",
        new Packet(P12EventSessionService.OP_CREATE_SECURITY_KB, new byte[0]),
        overrides);
    check(
        Integer.valueOf(0).equals(overrides.get("Result")),
        "0x841D must succeed for session=" + session.id());
    check(
        P12EventSessionService.activeSecurityKeyboardSeed(session) > 0,
        "0x841D must store active seed for session=" + session.id());
  }

  private static void recordAlive(P12WaveStateDao dao, Session session) {
    Map<String, Object> overrides = new HashMap<>();
    P12EventSessionService.handleWave5(
        dao,
        session.characterId(),
        session,
        "SessionSystem",
        new Packet(P12EventSessionService.OP_ALIVE, new byte[0]),
        overrides);
  }

  private static ServerConfig testConfig(Path dbPath) {
    Path resDir =
        Files.isDirectory(Path.of("resource-minimal"))
            ? Path.of("resource-minimal")
            : Path.of("../resource-minimal");
    ServerConfig base = ServerConfig.load();
    return new ServerConfig(
        base.bindAddress(), base.worldStatusPort(), base.gatewayPort(), base.gamePort(),
        dbPath.toString(), resDir.toAbsolutePath().toString(), base.frameMode(), base.frameDumpLimit(),
        base.worldName(), base.worldStatusText(), base.advertiseHost(), base.logLevel(),
        base.worldStatusReplyEnabled(), base.worldStatusReplyOp(), base.handshakeReplyEnabled(),
        base.loginBatchReplayEnabled(), base.loginBatchReplyIndices(), base.autoAdvanceEnabled(),
        base.autoAdvanceSec(), base.roleListFrom(), base.roleListTo(), base.keepAliveSec(),
        false, base.worldStatusPushHex(), base.soloBalance());
  }

  private static void resetAllSessionState() {
    P12EventSessionService.clearSecurityKeyboardStateForTest();
    P12EventSessionService.clearCaptchaStateForTest();
    P12EventSessionService.clearHeartbeatStateForTest();
    P12EventSessionService.setHeartbeatClockForTest(null);
    P12EventSessionService.setSecurityKeyboardClockForTest(null);
    P12EventSessionService.setCaptchaClockForTest(null);
  }

  private static void testPreCharacterLogoffAndDisconnect(GameHandler handler, GameContext ctx) {
    resetAllSessionState();
    P12WaveStateDao dao = new P12WaveStateDao(ctx.database(), null);

    // 1a. Pre-character 0x841D -> onLogOff clears seed immediately.
    Session preLogoff = new Session("prechar-logoff", null, Stage.GAME);
    preLogoff.characterId(0);
    preLogoff.accountId(7001L);
    preLogoff.account("precharLogoffUser");
    check(ctx.sessions().claimAccountOwnership(preLogoff) == null, "preLogoff claims ownership");
    issueSecurityKeyboard(dao, preLogoff);
    check(
        P12EventSessionService.trackedSecurityKeyboardSeedCount() == 1,
        "pre-char seed tracked before onLogOff");

    handler.onPacket(preLogoff, new Packet(OP_LOGOFF, new byte[0]));
    check(
        P12EventSessionService.activeSecurityKeyboardSeed(preLogoff) == 0,
        "pre-char activeSecurityKeyboardSeed==0 after onLogOff");
    check(
        P12EventSessionService.trackedSecurityKeyboardSeedCount() == 0,
        "pre-char seed entry removed from map after onLogOff");

    // 1b. Pre-character 0x841D -> onDisconnect clears seed immediately.
    Session preDisc = new Session("prechar-disconnect", null, Stage.GAME);
    preDisc.characterId(0);
    preDisc.accountId(7002L);
    preDisc.account("precharDiscUser");
    check(ctx.sessions().claimAccountOwnership(preDisc) == null, "preDisc claims ownership");
    issueSecurityKeyboard(dao, preDisc);
    check(
        P12EventSessionService.trackedSecurityKeyboardSeedCount() == 1,
        "pre-char seed tracked before onDisconnect");

    handler.onDisconnect(preDisc);
    check(
        P12EventSessionService.activeSecurityKeyboardSeed(preDisc) == 0,
        "pre-char activeSecurityKeyboardSeed==0 after onDisconnect");
    check(
        P12EventSessionService.trackedSecurityKeyboardSeedCount() == 0,
        "pre-char seed entry removed from map after onDisconnect");
  }

  private static void testSelectedCharacterLogoffDisconnectAndSwitch(
      GameHandler handler, GameContext ctx, long accId, int charId) throws Exception {
    resetAllSessionState();
    P12WaveStateDao dao = new P12WaveStateDao(ctx.database(), null);

    // 2a. Selected character -> Alive + Captcha + SecKb -> onLogOff clears all three.
    EmbeddedChannel logoffCh = new EmbeddedChannel();
    try {
      Session sLogoff = new Session("char-logoff", logoffCh, Stage.GAME);
      sLogoff.account("cleanupUser");
      sLogoff.accountId(accId);
      sLogoff.characterId(charId);
      check(ctx.sessions().claimAccountOwnership(sLogoff) == null, "sLogoff claims ownership");

      Session noChannelView = new Session("char-logoff", null, Stage.GAME);
      noChannelView.account("cleanupUser");
      noChannelView.accountId(accId);
      noChannelView.characterId(charId);
      issueSecurityKeyboard(dao, noChannelView);
      recordAlive(dao, noChannelView);
      P12EventSessionService.issueCaptchaChallenge(dao, charId);

      check(P12EventSessionService.lastAliveTimestampMs(charId) > 0L, "alive recorded before LogOff");
      check(P12EventSessionService.hasPendingCaptcha(charId), "captcha pending before LogOff");
      check(
          P12EventSessionService.activeSecurityKeyboardSeed(sLogoff) > 0,
          "secKb active before LogOff");

      handler.onPacket(sLogoff, new Packet(OP_LOGOFF, new byte[0]));
      check(
          P12EventSessionService.lastAliveTimestampMs(charId) == 0L,
          "onLogOff clears lastAliveTimestampMs immediately");
      check(
          P12EventSessionService.aliveHeartbeatCount(charId) == 0L,
          "onLogOff clears aliveHeartbeatCount immediately");
      check(
          !P12EventSessionService.hasPendingCaptcha(charId),
          "onLogOff clears pending captcha immediately");
      check(
          P12EventSessionService.activeSecurityKeyboardSeed(sLogoff) == 0,
          "onLogOff clears activeSecurityKeyboardSeed immediately");
      check(
          P12EventSessionService.trackedSecurityKeyboardSeedCount() == 0,
          "onLogOff removes secKb entry from map");

      // Channel close triggering onDisconnect after onLogOff must remain idempotent.
      handler.onDisconnect(sLogoff);
      check(P12EventSessionService.lastAliveTimestampMs(charId) == 0L, "post-LogOff disconnect idempotent");
    } finally {
      logoffCh.finishAndReleaseAll();
    }

    // 2b. Selected character -> Alive + Captcha + SecKb -> onDisconnect clears all three.
    Session sDisc = new Session("char-disconnect", null, Stage.GAME);
    sDisc.account("cleanupUser");
    sDisc.accountId(accId);
    sDisc.characterId(charId);
    check(ctx.sessions().claimAccountOwnership(sDisc) == null, "sDisc claims ownership");
    issueSecurityKeyboard(dao, sDisc);
    recordAlive(dao, sDisc);
    P12EventSessionService.issueCaptchaChallenge(dao, charId);

    handler.onDisconnect(sDisc);
    check(
        P12EventSessionService.lastAliveTimestampMs(charId) == 0L,
        "onDisconnect clears lastAliveTimestampMs");
    check(
        !P12EventSessionService.hasPendingCaptcha(charId),
        "onDisconnect clears pending captcha");
    check(
        P12EventSessionService.activeSecurityKeyboardSeed(sDisc) == 0,
        "onDisconnect clears activeSecurityKeyboardSeed");
    check(
        P12EventSessionService.trackedSecurityKeyboardSeedCount() == 0,
        "onDisconnect removes secKb entry from map");

    // 2c. Character switch (unbindActiveCharacter) clears old character's heartbeat/captcha/secKb.
    Session sSwitch = new Session("char-switch", null, Stage.GAME);
    sSwitch.account("cleanupUser");
    sSwitch.accountId(accId);
    sSwitch.characterId(charId);
    check(ctx.sessions().claimAccountOwnership(sSwitch) == null, "sSwitch claims ownership");
    issueSecurityKeyboard(dao, sSwitch);
    recordAlive(dao, sSwitch);
    P12EventSessionService.issueCaptchaChallenge(dao, charId);

    Class<?> routerClass = Class.forName("org.jfzr.handler.SessionGatewayRouter");
    Method unbind =
        routerClass.getDeclaredMethod("unbindActiveCharacter", GameHandler.class, Session.class);
    unbind.setAccessible(true);
    unbind.invoke(null, handler, sSwitch);

    check(sSwitch.characterId() == -1, "unbindActiveCharacter resets characterId to -1");
    check(
        P12EventSessionService.lastAliveTimestampMs(charId) == 0L,
        "unbindActiveCharacter clears old character lastAliveTimestampMs");
    check(
        !P12EventSessionService.hasPendingCaptcha(charId),
        "unbindActiveCharacter clears old character captcha");
    check(
        P12EventSessionService.activeSecurityKeyboardSeed(sSwitch) == 0,
        "unbindActiveCharacter clears security keyboard seed");
    check(
        P12EventSessionService.trackedSecurityKeyboardSeedCount() == 0,
        "unbindActiveCharacter removes secKb entry from map");

    // Release ownership for next test.
    handler.onDisconnect(sSwitch);
  }

  private static void testTakeoverPreservesNewSessionCharacterState(
      GameHandler handler, GameContext ctx, long accId, int charId) {
    resetAllSessionState();
    P12WaveStateDao dao = new P12WaveStateDao(ctx.database(), null);

    Session oldSession = new Session("takeover-old", null, Stage.GAME);
    oldSession.account("takeoverUser");
    oldSession.accountId(accId);
    oldSession.characterId(charId);
    check(ctx.sessions().claimAccountOwnership(oldSession) == null, "oldSession claims ownership");
    issueSecurityKeyboard(dao, oldSession);

    Session newSession = new Session("takeover-new", null, Stage.GAME);
    newSession.account("takeoverUser");
    newSession.accountId(accId);
    newSession.characterId(charId);
    Session displaced = ctx.sessions().claimAccountOwnership(newSession);
    check(displaced == oldSession, "newSession displaces oldSession");

    issueSecurityKeyboard(dao, newSession);
    int newSeed = P12EventSessionService.activeSecurityKeyboardSeed(newSession);
    recordAlive(dao, newSession);
    P12EventSessionService.issueCaptchaChallenge(dao, charId);

    // Disconnected old session has persistSharedState == false; must only clear its own secKb seed.
    handler.onDisconnect(oldSession);
    check(
        P12EventSessionService.activeSecurityKeyboardSeed(oldSession) == 0,
        "kicked old session clears its own security keyboard seed");
    check(
        P12EventSessionService.activeSecurityKeyboardSeed(newSession) == newSeed,
        "kicked old session preserves new session security keyboard seed");
    check(
        P12EventSessionService.lastAliveTimestampMs(charId) > 0L,
        "kicked old session preserves new session heartbeat");
    check(
        P12EventSessionService.hasPendingCaptcha(charId),
        "kicked old session preserves new session pending captcha");

    // Now disconnecting the active new session cleans everything.
    handler.onDisconnect(newSession);
    check(P12EventSessionService.lastAliveTimestampMs(charId) == 0L, "new session disconnect clears heartbeat");
    check(!P12EventSessionService.hasPendingCaptcha(charId), "new session disconnect clears captcha");
    check(P12EventSessionService.trackedSecurityKeyboardSeedCount() == 0, "all secKb seeds cleared");
  }

  private static void testOnSessionDisconnectIdempotency(Database db) {
    resetAllSessionState();
    P12WaveStateDao dao = new P12WaveStateDao(db, null);

    P12EventSessionService.onSessionDisconnect(null, true);
    P12EventSessionService.onSessionDisconnect(null, false);
    P12EventSessionService.clearHeartbeatState(0);
    P12EventSessionService.clearHeartbeatState(-5);

    Session actor = new Session("idem-session", null, Stage.GAME);
    actor.account("idemUser");
    actor.accountId(8001L);
    actor.characterId(801);
    issueSecurityKeyboard(dao, actor);
    recordAlive(dao, actor);
    P12EventSessionService.issueCaptchaChallenge(dao, 801);

    P12EventSessionService.onSessionDisconnect(actor, false);
    check(
        P12EventSessionService.activeSecurityKeyboardSeed(actor) == 0,
        "onSessionDisconnect(false) clears security keyboard seed");
    check(
        P12EventSessionService.lastAliveTimestampMs(801) > 0L
            && P12EventSessionService.hasPendingCaptcha(801),
        "onSessionDisconnect(false) preserves character heartbeat and captcha");

    P12EventSessionService.onSessionDisconnect(actor, true);
    P12EventSessionService.onSessionDisconnect(actor, true);
    check(P12EventSessionService.lastAliveTimestampMs(801) == 0L, "repeated onSessionDisconnect(true) idempotent");
    check(!P12EventSessionService.hasPendingCaptcha(801), "repeated onSessionDisconnect(true) keeps captcha clear");
  }

  private static void testHeartbeatBoundedEviction(Database db) {
    resetAllSessionState();
    AtomicLong fakeNow = new AtomicLong(1_700_000_000_000L);
    P12EventSessionService.setHeartbeatClockForTest(fakeNow::get);
    P12WaveStateDao dao = new P12WaveStateDao(db, null);
    try {
      int limit = P12EventSessionService.MAX_SESSION_HEARTBEATS;
      // 1. Insert 2 stale entries first, then advance clock past 10-minute TTL and fill remaining slots.
      for (int id = 1; id <= 2; id++) {
        Session s = new Session("hb-stale-" + id, null, Stage.GAME);
        s.characterId(id);
        recordAlive(dao, s);
      }
      fakeNow.addAndGet(11L * 60L * 1000L);
      Session oldestFresh = new Session("hb-fresh-3", null, Stage.GAME);
      oldestFresh.characterId(3);
      recordAlive(dao, oldestFresh);
      fakeNow.addAndGet(1L);
      for (int id = 4; id <= limit; id++) {
        Session s = new Session("hb-fresh-" + id, null, Stage.GAME);
        s.characterId(id);
        recordAlive(dao, s);
      }
      check(
          P12EventSessionService.trackedHeartbeatCount() == limit,
          "heartbeat map fills cleanly up to MAX_SESSION_HEARTBEATS");

      // Updating an existing entry at capacity does not evict anything.
      Session existing = new Session("hb-existing", null, Stage.GAME);
      existing.characterId(limit);
      recordAlive(dao, existing);
      check(
          P12EventSessionService.aliveHeartbeatCount(limit) == 2L
              && P12EventSessionService.trackedHeartbeatCount() == limit,
          "updating existing character at capacity increments count without eviction");

      // Inserting one new character triggers stale-entry eviction first.
      Session triggerStale = new Session("hb-trigger-stale", null, Stage.GAME);
      triggerStale.characterId(limit + 1);
      recordAlive(dao, triggerStale);
      check(
          P12EventSessionService.lastAliveTimestampMs(1) == 0L
              && P12EventSessionService.lastAliveTimestampMs(2) == 0L,
          "expired heartbeats evicted first when capacity exceeded");
      check(
          P12EventSessionService.lastAliveTimestampMs(limit + 1) == fakeNow.get(),
          "newly inserted heartbeat retained after stale eviction");
      check(
          P12EventSessionService.trackedHeartbeatCount() == limit - 1,
          "tracked count reflects 2 stale evicted and 1 inserted");

      // 2. Refill to capacity with all-fresh entries, where charId=3 is oldest; inserting new evicts oldest.
      fakeNow.addAndGet(1_000L);
      Session refill = new Session("hb-refill", null, Stage.GAME);
      refill.characterId(limit + 2);
      recordAlive(dao, refill);
      check(
          P12EventSessionService.trackedHeartbeatCount() == limit,
          "map back at MAX_SESSION_HEARTBEATS with all-fresh entries");

      // Advance timestamps of all except id=3? No, id=3..limit have earlier ts than limit+1, limit+2.
      // Give id=3 a strictly oldest timestamp by refreshing none; actually id=3..limit all share same ts.
      // Make id=limit+3 strictly newer and verify total size stays bounded at <= limit.
      fakeNow.addAndGet(1_000L);
      Session firstOverflow = new Session("hb-overflow-3", null, Stage.GAME);
      firstOverflow.characterId(limit + 3);
      recordAlive(dao, firstOverflow);
      check(
          P12EventSessionService.lastAliveTimestampMs(3) == 0L,
          "strictly oldest fresh heartbeat evicted when all entries are within TTL");
      check(
          P12EventSessionService.trackedHeartbeatCount() <= limit,
          "SESSION_HEARTBEATS never exceeds MAX_SESSION_HEARTBEATS on first fresh overflow");
      for (int extra = 4; extra <= 10; extra++) {
        Session overflow = new Session("hb-overflow-" + extra, null, Stage.GAME);
        overflow.characterId(limit + extra);
        recordAlive(dao, overflow);
        check(
            P12EventSessionService.trackedHeartbeatCount() <= limit,
            "SESSION_HEARTBEATS never exceeds MAX_SESSION_HEARTBEATS on overflow " + extra);
      }
      check(
          P12EventSessionService.lastAliveTimestampMs(limit + 10) == fakeNow.get(),
          "latest overflow heartbeat retained");
    } finally {
      resetAllSessionState();
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(java.util.Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort temp cleanup.
                }
              });
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p12-session-cleanup-");
    Path dbPath = dir.resolve("cleanup.db");
    ServerConfig config = testConfig(dbPath);
    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(config, db)) {
        GameHandler handler = new GameHandler(ctx);
        long accId = ctx.accounts().findOrCreate("cleanupUser", "").id();
        int charId = Math.toIntExact(ctx.characters().create(accId, 0, "CleanupHero", 1).id());
        try (Connection conn = ctx.database().open();
            Statement st = conn.createStatement()) {
          st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
          st.execute(
              "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
                  + " _parent_table TEXT, _parent_row_id TEXT, _ordinal INTEGER)");
          st.execute(
              "INSERT INTO character_progress(character_id, current_village) VALUES("
                  + charId
                  + ", 'InitialTown')");
        }

        testPreCharacterLogoffAndDisconnect(handler, ctx);
        testSelectedCharacterLogoffDisconnectAndSwitch(handler, ctx, accId, charId);
        testTakeoverPreservesNewSessionCharacterState(handler, ctx, accId, charId);
        testOnSessionDisconnectIdempotency(db);
        testHeartbeatBoundedEviction(db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      resetAllSessionState();
      deleteTree(dir);
    }
    System.out.println(
        "{\"p12SessionCleanupAndHeartbeatBoundsAssertions\":"
            + CHECKS.get()
            + ",\"status\":\"PASS\"}");
  }
}
