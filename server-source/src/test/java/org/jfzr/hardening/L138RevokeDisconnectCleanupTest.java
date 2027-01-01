// 【模块职责】验证先 revoke 后断连路径（正常登出、实时封禁、rejectIfBanned、路由熔断、LoadingGate 踢线、外部 revokeAccountSessions）的共享态清理与顶号驱逐幂等性。
// 【上游入口与下游输出】使用隔离临时 SQLite、EmbeddedChannel（挂载断连回调）与真实 GameContext/GameHandler/SessionGatewayRouter 验证五项共享态清理。
// 【线程模型与不变量】每个活跃会话共享态清理精确执行 1 次；重复 onDisconnect 或顶号后旧连接断连均不二次清理，也不污染新会话状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在隔离临时库运行；修改 GameHandler.onDisconnect、SessionGatewayRouter.rejectIfBanned 或顶号清理后须复跑。
package org.jfzr.hardening;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.feature.InteractiveNpcService;
import org.jfzr.feature.zenith.EndlessRiftSessionService;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;

public final class L138RevokeDisconnectCleanupTest {
  private static final int OP_SWITCH_CHANNEL = 46725;
  private static final int OP_REQUEST_SERVER_TIME = 43611;
  private static final int OP_LOGOFF = 0x7B9C;
  private static final int OP_STAGE_ENTER_MID = 0xD20F;
  private static int checks;

  private L138RevokeDisconnectCleanupTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("l138-revoke-disconnect-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedTempDb(db);
      ctx = constructContext(config, db);
      var handler = new GameHandler(ctx);

      testScenario1NormalLogOffDungeonAndVillage(ctx, handler);
      testScenario2LiveBanAndRejectIfBanned(ctx, handler);
      testScenario3RouteFailureCircuitBreakerAndLoadingGate(ctx, handler);
      testScenario4ExternalRevokeAccountSessions(ctx, handler);
      testScenario5TakeoverEvictionIdempotency(ctx, handler);

      System.out.println("PASS L138RevokeDisconnectCleanupTest checks=" + checks);
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDb(dir);
    }
  }

  private static void testScenario1NormalLogOffDungeonAndVillage(
      GameContext ctx, GameHandler handler) throws Exception {
    // Part 1A: Dungeon state (XP drain, trade cancel, online modes, loot purge)
    String account = "acct_s1_logoff_dungeon";
    CharacterDao.Character actor = createCharacter(ctx, account, 0, "S1Dungeon");
    CharacterDao.Character partner = createCharacter(ctx, "acct_s1_partner", 0, "S1Partner");
    var ch = newDisconnectChannel(handler);
    Session session = registerGameSession(ctx, "s1-dungeon", ch);
    attachSession(ch, session);
    try {
      handler.onPacket(session, issueSwitchPacket(ctx, account));
      bindDungeonCharacter(session, actor, "run-s1-logoff");
      String tradeId = seedSharedDungeonState(ctx, handler, session, actor, partner, "run-s1-logoff", 9101, 501);

      handler.onPacket(session, new Packet(OP_LOGOFF, new byte[0]));
      ch.runPendingTasks();

      check(session.isRevoked(), "S1A: session revoked after OP_LOGOFF");
      check(!ch.isOpen(), "S1A: channel closed after OP_LOGOFF");
      check(session.isSharedStateCleaned(), "S1A: sharedStateCleaned marked true");
      assertDungeonSharedStateCleaned(ctx, handler, session, actor.id(), tradeId, "run-s1-logoff", 9101, "S1A");

      // Verify idempotency: a second onDisconnect must not re-run cleanup.
      assertSecondDisconnectIsNoOp(ctx, handler, session, actor.id(), "run-s1-logoff", "S1A");
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }

    // Part 1B: Village state (persistVillageOnExit + trade + online modes)
    String villageAcct = "acct_s1_logoff_village";
    CharacterDao.Character villageActor = createCharacter(ctx, villageAcct, 0, "S1Village");
    var chV = newDisconnectChannel(handler);
    Session sessionV = registerGameSession(ctx, "s1-village", chV);
    attachSession(chV, sessionV);
    try {
      handler.onPacket(sessionV, issueSwitchPacket(ctx, villageAcct));
      sessionV.selectCharacter(villageActor);
      seedVillageProgress(ctx.database(), villageActor.id(), "Village_Before");
      sessionV.currentStage("Village_LogoffSaved");
      sessionV.villageEntry(true);

      handler.onPacket(sessionV, new Packet(OP_LOGOFF, new byte[0]));
      chV.runPendingTasks();

      check(
          "Village_LogoffSaved".equals(readCurrentVillage(ctx.database(), villageActor.id())),
          "S1B: persistVillageOnExit saved current_village on OP_LOGOFF");

      // Mutate DB and invoke onDisconnect again -> must not overwrite (proves strictly 1 execution).
      seedVillageProgress(ctx.database(), villageActor.id(), "Village_Canary");
      handler.onDisconnect(sessionV);
      check(
          "Village_Canary".equals(readCurrentVillage(ctx.database(), villageActor.id())),
          "S1B: second onDisconnect did not re-run persistVillageOnExit");
    } finally {
      ctx.sessions().remove(sessionV);
      chV.finishAndReleaseAll();
    }
  }

  private static void testScenario2LiveBanAndRejectIfBanned(
      GameContext ctx, GameHandler handler) throws Exception {
    // Part 2A: FairPlay live ban in GameHandler.dispatchTarget
    String liveBanAcct = "acct_s2_live_ban";
    CharacterDao.Character liveActor = createCharacter(ctx, liveBanAcct, 0, "S2LiveBan");
    CharacterDao.Character partnerA = createCharacter(ctx, "acct_s2_partner_a", 0, "S2PartnerA");
    var chA = newDisconnectChannel(handler);
    Session sessionA = registerGameSession(ctx, "s2-live-ban", chA);
    attachSession(chA, sessionA);
    try {
      handler.onPacket(sessionA, issueSwitchPacket(ctx, liveBanAcct));
      bindDungeonCharacter(sessionA, liveActor, "run-s2-liveban");
      String tradeId =
          seedSharedDungeonState(
              ctx, handler, sessionA, liveActor, partnerA, "run-s2-liveban", 9201, 502);

      try (Connection conn = ctx.database().open()) {
        FairPlayBanStore.ban(conn, "ACCOUNT", liveBanAcct, 3600L, "live_ban_regression", "qa");
      }
      FairPlayBanStore.clearSessionRecheck(sessionA);
      handler.onPacket(sessionA, new Packet(OP_REQUEST_SERVER_TIME, new byte[0]));
      chA.runPendingTasks();

      check(sessionA.isRevoked(), "S2A: live-banned session revoked");
      check(!chA.isOpen(), "S2A: live-banned channel closed");
      assertDungeonSharedStateCleaned(
          ctx, handler, sessionA, liveActor.id(), tradeId, "run-s2-liveban", 9201, "S2A");
      assertSecondDisconnectIsNoOp(ctx, handler, sessionA, liveActor.id(), "run-s2-liveban", "S2A");
    } finally {
      ctx.sessions().remove(sessionA);
      chA.finishAndReleaseAll();
    }

    // Part 2B: SessionGatewayRouter.rejectIfBanned with active channel
    String rejectAcct = "acct_s2_reject_ch";
    CharacterDao.Character rejectActor = createCharacter(ctx, rejectAcct, 0, "S2RejectCh");
    CharacterDao.Character partnerB = createCharacter(ctx, "acct_s2_partner_b", 0, "S2PartnerB");
    var chB = newDisconnectChannel(handler);
    Session sessionB = registerGameSession(ctx, "s2-reject-ch", chB);
    attachSession(chB, sessionB);
    try {
      handler.onPacket(sessionB, issueSwitchPacket(ctx, rejectAcct));
      bindDungeonCharacter(sessionB, rejectActor, "run-s2-reject-ch");
      String tradeId =
          seedSharedDungeonState(
              ctx, handler, sessionB, rejectActor, partnerB, "run-s2-reject-ch", 9202, 503);

      markAccountBannedInDb(ctx.database(), rejectAcct);
      invokeOnRequestServerTime(handler, sessionB);
      chB.runPendingTasks();

      check(sessionB.isRevoked(), "S2B: rejectIfBanned(channel!=null) revoked session");
      check(!chB.isOpen(), "S2B: rejectIfBanned(channel!=null) closed channel");
      assertDungeonSharedStateCleaned(
          ctx, handler, sessionB, rejectActor.id(), tradeId, "run-s2-reject-ch", 9202, "S2B");
      assertSecondDisconnectIsNoOp(ctx, handler, sessionB, rejectActor.id(), "run-s2-reject-ch", "S2B");
    } finally {
      ctx.sessions().remove(sessionB);
      chB.finishAndReleaseAll();
    }

    // Part 2C: SessionGatewayRouter.rejectIfBanned with channel == null
    String nullChAcct = "acct_s2_reject_null";
    CharacterDao.Character nullChActor = createCharacter(ctx, nullChAcct, 0, "S2RejectNull");
    CharacterDao.Character partnerC = createCharacter(ctx, "acct_s2_partner_c", 0, "S2PartnerC");
    Session sessionC = registerGameSession(ctx, "s2-reject-null", null);
    try {
      sessionC.account(nullChAcct);
      putActiveGameSession(handler, nullChAcct, sessionC);
      ctx.sessions().claimAccountOwnership(sessionC);
      bindDungeonCharacter(sessionC, nullChActor, "run-s2-reject-null");
      String tradeId =
          seedSharedDungeonState(
              ctx, handler, sessionC, nullChActor, partnerC, "run-s2-reject-null", 9203, 504);

      markAccountBannedInDb(ctx.database(), nullChAcct);
      invokeOnRequestServerTime(handler, sessionC);

      check(sessionC.isRevoked(), "S2C: rejectIfBanned(channel==null) revoked session");
      check(sessionC.isSharedStateCleaned(), "S2C: rejectIfBanned(channel==null) ran onDisconnect");
      assertDungeonSharedStateCleaned(
          ctx, handler, sessionC, nullChActor.id(), tradeId, "run-s2-reject-null", 9203, "S2C");
      assertSecondDisconnectIsNoOp(
          ctx, handler, sessionC, nullChActor.id(), "run-s2-reject-null", "S2C");
    } finally {
      ctx.sessions().remove(sessionC);
    }
  }

  private static void testScenario3RouteFailureCircuitBreakerAndLoadingGate(
      GameContext ctx, GameHandler handler) throws Exception {
    // Part 3A: Route failure circuit breaker (handleRouteFailure)
    String cbAcct = "acct_s3_circuit_breaker";
    CharacterDao.Character cbActor = createCharacter(ctx, cbAcct, 0, "S3Circuit");
    CharacterDao.Character partnerA = createCharacter(ctx, "acct_s3_partner_a", 0, "S3PartnerA");
    var chA = newDisconnectChannel(handler);
    Session sessionA = registerGameSession(ctx, "s3-circuit", chA);
    attachSession(chA, sessionA);
    String prevThreshold = System.getProperty("jfzr.game.maxConsecutiveRouteFailures");
    System.setProperty("jfzr.game.maxConsecutiveRouteFailures", "1");
    try {
      handler.onPacket(sessionA, issueSwitchPacket(ctx, cbAcct));
      bindDungeonCharacter(sessionA, cbActor, "run-s3-cb");
      String tradeId =
          seedSharedDungeonState(ctx, handler, sessionA, cbActor, partnerA, "run-s3-cb", 9301, 505);

      invokeHandleRouteFailure(handler, sessionA);
      chA.runPendingTasks();

      check(sessionA.isRevoked(), "S3A: circuit breaker revoked session");
      check(!chA.isOpen(), "S3A: circuit breaker closed channel");
      assertDungeonSharedStateCleaned(
          ctx, handler, sessionA, cbActor.id(), tradeId, "run-s3-cb", 9301, "S3A");
      assertSecondDisconnectIsNoOp(ctx, handler, sessionA, cbActor.id(), "run-s3-cb", "S3A");
    } finally {
      if (prevThreshold == null) {
        System.clearProperty("jfzr.game.maxConsecutiveRouteFailures");
      } else {
        System.setProperty("jfzr.game.maxConsecutiveRouteFailures", prevThreshold);
      }
      ctx.sessions().remove(sessionA);
      chA.finishAndReleaseAll();
    }

    // Part 3B: LoadingGate violation kick (closeLoadingGateViolation)
    String lgAcct = "acct_s3_loading_gate";
    CharacterDao.Character lgActor = createCharacter(ctx, lgAcct, 0, "S3Gate");
    CharacterDao.Character partnerB = createCharacter(ctx, "acct_s3_partner_b", 0, "S3PartnerB");
    var chB = newDisconnectChannel(handler);
    Session sessionB = registerGameSession(ctx, "s3-gate", chB);
    attachSession(chB, sessionB);
    try {
      handler.onPacket(sessionB, issueSwitchPacket(ctx, lgAcct));
      bindDungeonCharacter(sessionB, lgActor, "run-s3-gate");
      String tradeId =
          seedSharedDungeonState(
              ctx, handler, sessionB, lgActor, partnerB, "run-s3-gate", 9302, 506);

      LoadingGate gate = sessionB.gate();
      gate.open("s3-overflow");
      for (int i = 0; i <= LoadingGate.MAX_BUFFERED_FRAMES; i++) {
        gate.intercept(0xF704, new byte[] {1});
      }
      check(gate.overflowed(), "S3B: gate marked overflowed");

      handler.onPacket(sessionB, new Packet(OP_STAGE_ENTER_MID, new byte[4]));
      chB.runPendingTasks();

      check(sessionB.isRevoked(), "S3B: LoadingGate violation revoked session");
      check(!chB.isOpen(), "S3B: LoadingGate violation closed channel");
      assertDungeonSharedStateCleaned(
          ctx, handler, sessionB, lgActor.id(), tradeId, "run-s3-gate", 9302, "S3B");
      assertSecondDisconnectIsNoOp(ctx, handler, sessionB, lgActor.id(), "run-s3-gate", "S3B");
    } finally {
      ctx.sessions().remove(sessionB);
      chB.finishAndReleaseAll();
    }
  }

  private static void testScenario4ExternalRevokeAccountSessions(
      GameContext ctx, GameHandler handler) throws Exception {
    String account = "acct_s4_external_revoke";
    CharacterDao.Character actor = createCharacter(ctx, account, 0, "S4External");
    CharacterDao.Character partner = createCharacter(ctx, "acct_s4_partner", 0, "S4Partner");
    var ch = newDisconnectChannel(handler);
    Session session = registerGameSession(ctx, "s4-external", ch);
    attachSession(ch, session);
    try {
      handler.onPacket(session, issueSwitchPacket(ctx, account));
      bindDungeonCharacter(session, actor, "run-s4-external");
      String tradeId =
          seedSharedDungeonState(
              ctx, handler, session, actor, partner, "run-s4-external", 9401, 507);

      int revokedCount = ctx.sessions().revokeAccountSessions(account);
      ch.runPendingTasks();

      check(revokedCount >= 1, "S4: revokeAccountSessions revoked active session");
      check(session.isRevoked(), "S4: session revoked externally");
      check(!ch.isOpen(), "S4: channel closed by revokeAccountSessions");
      assertDungeonSharedStateCleaned(
          ctx, handler, session, actor.id(), tradeId, "run-s4-external", 9401, "S4");
      assertSecondDisconnectIsNoOp(ctx, handler, session, actor.id(), "run-s4-external", "S4");
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testScenario5TakeoverEvictionIdempotency(
      GameContext ctx, GameHandler handler) throws Exception {
    String account = "acct_s5_takeover";
    CharacterDao.Character actor = createCharacter(ctx, account, 0, "S5Actor");
    CharacterDao.Character partner = createCharacter(ctx, "acct_s5_partner", 0, "S5Partner");
    var oldCh = newDisconnectChannel(handler);
    var newCh = newDisconnectChannel(handler);
    Session oldSession = registerGameSession(ctx, "s5-old", oldCh);
    Session newSession = registerGameSession(ctx, "s5-new", newCh);
    attachSession(oldCh, oldSession);
    attachSession(newCh, newSession);
    try {
      handler.onPacket(oldSession, issueSwitchPacket(ctx, account));
      bindDungeonCharacter(oldSession, actor, "run-s5-old");
      String oldTradeId =
          seedSharedDungeonState(
              ctx, handler, oldSession, actor, partner, "run-s5-old", 9501, 508);

      // New login takes over the account and evicts oldSession via cleanEvictedSharedState.
      handler.onPacket(newSession, issueSwitchPacket(ctx, account));
      oldCh.runPendingTasks();

      check(oldSession.isRevoked(), "S5: oldSession revoked on takeover");
      check(oldSession.isSharedStateCleaned(), "S5: oldSession sharedStateCleaned marked by eviction");
      check(!newSession.isRevoked() && newCh.isOpen(), "S5: newSession active after takeover");
      check(ctx.sessions().isActiveAccountOwner(newSession), "S5: newSession owns account");
      assertDungeonSharedStateCleaned(
          ctx, handler, oldSession, actor.id(), oldTradeId, "run-s5-old", 9501, "S5-evict");

      // New session now binds the same character and establishes fresh shared state.
      bindDungeonCharacter(newSession, actor, "run-s5-new");
      String newTradeId =
          seedSharedDungeonState(
              ctx, handler, newSession, actor, partner, "run-s5-new", 9502, 509);

      // Late onDisconnect on oldSession must NOT clean again or pollute newSession's state.
      handler.onDisconnect(oldSession);

      check(
          "OPEN".equals(readTradeStatus(ctx.database(), newTradeId)),
          "S5: oldSession late disconnect did not cancel newSession trade");
      check(
          countMonsterLootDeaths(ctx.database(), actor.id(), "run-s5-new") == 1,
          "S5: oldSession late disconnect did not purge newSession loot");
      check(
          endlessRiftSessions(handler).containsKey(actor.id()),
          "S5: oldSession late disconnect did not clear newSession endlessRift");
      check(
          !newSession.takeExperienceDeaths().isEmpty(),
          "S5: oldSession late disconnect did not touch newSession pending XP");
    } finally {
      handler.onDisconnect(newSession);
      ctx.sessions().remove(oldSession);
      ctx.sessions().remove(newSession);
      oldCh.finishAndReleaseAll();
      newCh.finishAndReleaseAll();
    }
  }

  private static String seedSharedDungeonState(
      GameContext ctx,
      GameHandler handler,
      Session session,
      CharacterDao.Character actor,
      CharacterDao.Character partner,
      String runId,
      int npcInteractId,
      int monsterSerial)
      throws Exception {
    // 1. Active DB trade (cancelled by P12SocialService.onCharacterDisconnect)
    var tradeSvc = new TradeTransactionService(ctx.database());
    var trade = tradeSvc.beginOpenTrade(actor.id(), partner.id(), partner.name());
    check(
        "OPEN".equals(readTradeStatus(ctx.database(), trade.tradeId())),
        "seeded trade OPEN for " + runId);

    // 2. Pending monster XP death (drained by MonsterExperienceSync.drain)
    session.retryExperienceDeath(monsterSerial);

    // 3. Ground loot death row (purged by MonsterLootSync.purgeRunIfChanged)
    insertMonsterLootDeath(ctx.database(), actor.id(), runId, "Sec1", monsterSerial, "Npc_Goblin");
    check(
        countMonsterLootDeaths(ctx.database(), actor.id(), runId) == 1,
        "seeded monster_loot_death for " + runId);

    // 4. Online modes: EndlessRift + InteractiveNpc lock
    EndlessRiftSessionService rift = readField(GameHandler.class, handler, "endlessRift");
    rift.startRun(actor.id(), 77L);
    check(endlessRiftSessions(handler).containsKey(actor.id()), "seeded endlessRift for " + runId);
    StageRoom room = session.stageRoom();
    var lock =
        InteractiveNpcService.press(
            room, (int) actor.id(), session.playerSerial(), npcInteractId, () -> 1_000L, session);
    check(lock.accepted(), "seeded interactive NPC lock for " + runId);
    return trade.tradeId();
  }

  private static void assertDungeonSharedStateCleaned(
      GameContext ctx,
      GameHandler handler,
      Session session,
      long charId,
      String tradeId,
      String runId,
      int npcInteractId,
      String tag)
      throws Exception {
    check(
        session.takeExperienceDeaths().isEmpty(),
        tag + ": MonsterExperienceSync.drain consumed pending XP deaths");
    check(
        "ROLLED_BACK".equals(readTradeStatus(ctx.database(), tradeId)),
        tag + ": P12SocialService.onCharacterDisconnect cancelled active trade");
    check(
        !endlessRiftSessions(handler).containsKey(charId),
        tag + ": cleanupOnlineModesOnDisconnect cleared endlessRift session");
    check(
        countMonsterLootDeaths(ctx.database(), charId, runId) == 0,
        tag + ": MonsterLootSync.purgeRunIfChanged purged monster_loot_death");
    var probe =
        InteractiveNpcService.press(
            session.stageRoom(), (int) charId + 1000, 99999, npcInteractId, () -> 2_000L, null);
    check(probe.accepted(), tag + ": interactive NPC lock released on disconnect");
    InteractiveNpcService.releaseOwner(session.stageRoom(), 99999);
  }

  private static void assertSecondDisconnectIsNoOp(
      GameContext ctx,
      GameHandler handler,
      Session session,
      long charId,
      String runId,
      String tag)
      throws Exception {
    // Re-seed shared-state canaries and invoke onDisconnect a second time; none may be cleared.
    insertMonsterLootDeath(ctx.database(), charId, runId, "SecCanary", 888, "Npc_Canary");
    EndlessRiftSessionService rift = readField(GameHandler.class, handler, "endlessRift");
    rift.startRun(charId, 88L);

    handler.onDisconnect(session);

    check(
        countMonsterLootDeaths(ctx.database(), charId, runId) == 1,
        tag + ": second onDisconnect did not re-run MonsterLootSync.purgeRunIfChanged");
    check(
        endlessRiftSessions(handler).containsKey(charId),
        tag + ": second onDisconnect did not re-run cleanupOnlineModesOnDisconnect");
    // Clean up canary state
    rift.disconnectSession(charId);
  }

  private static void bindDungeonCharacter(
      Session session, CharacterDao.Character actor, String runId) {
    session.selectCharacter(actor);
    session.playerSerial((int) (7000 + actor.id()));
    session.currentStage("Stage_Test");
    session.combatSector("Sec1");
    session.dungeonRunId(runId);
    session.villageEntry(false);
  }

  private static EmbeddedChannel newDisconnectChannel(GameHandler handler) {
    var sessionRef = new Session[1];
    var disconnectCalls = new AtomicInteger();
    var ch =
        new EmbeddedChannel(
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                if (sessionRef[0] != null && disconnectCalls.incrementAndGet() == 1) {
                  handler.onDisconnect(sessionRef[0]);
                }
                super.channelInactive(ctx);
              }
            });
    ch.attr(io.netty.util.AttributeKey.<Session[]>valueOf("testSessionRef")).set(sessionRef);
    return ch;
  }

  private static void attachSession(EmbeddedChannel ch, Session session) {
    Session[] ref = ch.attr(io.netty.util.AttributeKey.<Session[]>valueOf("testSessionRef")).get();
    ref[0] = session;
  }

  private static void invokeOnRequestServerTime(GameHandler handler, Session session)
      throws Exception {
    Class<?> router = Class.forName("org.jfzr.handler.SessionGatewayRouter");
    Method m =
        router.getDeclaredMethod(
            "onRequestServerTime", GameHandler.class, Session.class, Packet.class);
    m.setAccessible(true);
    m.invoke(null, handler, session, new Packet(OP_REQUEST_SERVER_TIME, new byte[0]));
  }

  private static void invokeHandleRouteFailure(GameHandler handler, Session session)
      throws Exception {
    Target<GameHandler> dummyTarget =
        new Target<>(
            "test.circuit",
            Preparation.IMMEDIATE,
            (h, s, p) -> {});
    Method m =
        GameHandler.class.getDeclaredMethod(
            "handleRouteFailure",
            Session.class,
            Packet.class,
            Target.class,
            boolean.class,
            Exception.class);
    m.setAccessible(true);
    m.invoke(
        handler,
        session,
        new Packet(OP_REQUEST_SERVER_TIME, new byte[0]),
        dummyTarget,
        false,
        new RuntimeException("injected route failure"));
  }

  @SuppressWarnings("unchecked")
  private static void putActiveGameSession(GameHandler handler, String account, Session session)
      throws Exception {
    Map<String, Session> map = readField(GameHandler.class, handler, "activeGameSessions");
    map.put(account.trim().toLowerCase(java.util.Locale.ROOT), session);
  }

  @SuppressWarnings("unchecked")
  private static Map<Long, ?> endlessRiftSessions(GameHandler handler) throws Exception {
    EndlessRiftSessionService rift = readField(GameHandler.class, handler, "endlessRift");
    return readField(EndlessRiftSessionService.class, rift, "sessions");
  }

  private static CharacterDao.Character createCharacter(
      GameContext ctx, String account, int slot, String name) {
    ctx.accounts().findOrCreate(account, "");
    return ctx.characters().create(account, slot, name, 1, 20, null, null);
  }

  private static void markAccountBannedInDb(Database db, String account) throws Exception {
    try (Connection c = db.open()) {
      FairPlayBanStore.ban(c, "ACCOUNT", account, 3600L, "reject_if_banned_regression", "qa");
    }
  }

  private static void seedVillageProgress(Database db, long charId, String village)
      throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT INTO character_progress(character_id, enter_count, current_village, tutorial_done) "
                    + "VALUES(?, 1, ?, 1) "
                    + "ON CONFLICT(character_id) DO UPDATE SET current_village=excluded.current_village")) {
      ps.setLong(1, charId);
      ps.setString(2, village);
      ps.executeUpdate();
    }
  }

  private static String readCurrentVillage(Database db, long charId) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT current_village FROM character_progress WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static String readTradeStatus(Database db, String tradeId) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement("SELECT status FROM trade_sessions WHERE trade_id=?")) {
      ps.setString(1, tradeId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void insertMonsterLootDeath(
      Database db, long charId, String runId, String sectorId, int serial, String npcId)
      throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT OR REPLACE INTO monster_loot_death(character_id, run_id, sector_id, npc_serial, npc_id) "
                    + "VALUES(?, ?, ?, ?, ?)")) {
      ps.setLong(1, charId);
      ps.setString(2, runId);
      ps.setString(3, sectorId);
      ps.setInt(4, serial);
      ps.setString(5, npcId);
      ps.executeUpdate();
    }
  }

  private static int countMonsterLootDeaths(Database db, long charId, String runId)
      throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT COUNT(*) FROM monster_loot_death WHERE character_id=? AND run_id=?")) {
      ps.setLong(1, charId);
      ps.setString(2, runId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static <T> T readField(Class<?> owner, Object instance, String name) throws Exception {
    Field f = owner.getDeclaredField(name);
    f.setAccessible(true);
    return (T) f.get(instance);
  }

  private static Session registerGameSession(GameContext ctx, String id, Channel channel) {
    Session session = new Session(id, channel, Stage.GAME);
    ctx.sessions().add(session);
    return session;
  }

  private static Packet issueSwitchPacket(GameContext ctx, String account) {
    ctx.accounts().findOrCreate(account, "");
    var gatewayChannel = new EmbeddedChannel();
    try {
      Session gatewaySession = new Session("gw-" + account, gatewayChannel, Stage.GATEWAY);
      gatewaySession.account(account);
      Packet allow = ctx.loginFrames().allowSwitchChannel(gatewaySession);
      PacketReader reader = new PacketReader(allow.body());
      reader.u32();
      String channelId = readWide(reader);
      String accountId = readWide(reader);
      String sessionKey = readWide(reader);
      PacketWriter writer = new PacketWriter();
      writeWide(writer, channelId);
      writeWide(writer, accountId);
      writeWide(writer, sessionKey);
      return new Packet(OP_SWITCH_CHANNEL, writer.toByteArray());
    } finally {
      gatewayChannel.finishAndReleaseAll();
    }
  }

  private static String readWide(PacketReader reader) {
    int count = reader.u16();
    byte[] raw = reader.bytes(count * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void writeWide(PacketWriter writer, String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    writer.u16(text.length() + 1);
    writer.bytes(utf16);
    writer.u16(0);
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedTempDb(Database db) throws Exception {
    db.applySchema();
    TradeTransactionService.installSchema(db);
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS login_channel(number INTEGER, id TEXT PRIMARY KEY, title TEXT, enabled INTEGER, capacity INTEGER, min_pvp_point INTEGER, max_pvp_point INTEGER, property_id TEXT, crowded_low INTEGER, crowded_high INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS login_protocol_config(key TEXT PRIMARY KEY, value TEXT NOT NULL, evidence TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS account_login_profile(account_id INTEGER PRIMARY KEY, premium_slots INTEGER NOT NULL DEFAULT 0, kirenos_spent_fatigue INTEGER NOT NULL DEFAULT 0, is_returnee INTEGER NOT NULL DEFAULT 0, return_expiration TEXT, returnee_grade INTEGER NOT NULL DEFAULT 0, yesterday_fatigue_used INTEGER NOT NULL DEFAULT 0, return_attend_count INTEGER NOT NULL DEFAULT 0, returnee_fatigue_seed_grade INTEGER NOT NULL DEFAULT 0, leave_days INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS account_item_package_fever(account_id INTEGER NOT NULL, package_id INTEGER NOT NULL, point INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,package_id))");
      s.execute("CREATE TABLE IF NOT EXISTS monster_loot_death(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, npc_id TEXT NOT NULL, PRIMARY KEY(character_id, run_id, sector_id, npc_serial))");
      s.execute("CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, ordinal INTEGER NOT NULL, run_serial INTEGER, item_id TEXT NOT NULL, quantity INTEGER NOT NULL, gold INTEGER NOT NULL, grade TEXT NOT NULL, status_xml TEXT NOT NULL, x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL, npc_rank INTEGER NOT NULL, state TEXT NOT NULL DEFAULT 'GROUND', inventory_id INTEGER, created_at TEXT NOT NULL DEFAULT '')");
      s.execute("CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER PRIMARY KEY, status_xml TEXT NOT NULL)");
      s.execute("INSERT OR IGNORE INTO login_channel VALUES(1,'local-game','LocalGame',1,1000,0,0,'prop',100,800)");
      s.execute("INSERT OR IGNORE INTO login_protocol_config VALUES('default.channel.id','local-game','test'),('world.id','local-world','test'),('payments.url','','test'),('portal.id','','test'),('gateway.channel.id','local-login','test'),('period.event.elapsed.day','0','test')");
    }
  }

  private static void deleteTempDb(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    for (String f : new ArrayList<>(List.of("test.db-wal", "test.db-shm", "test.db-journal", "test.db"))) {
      Files.deleteIfExists(dir.resolve(f));
    }
    Files.deleteIfExists(dir);
  }

  private static void check(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }
}
