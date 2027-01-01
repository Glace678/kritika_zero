// 【模块职责】定向验证 FairPlay 登录器续票拦截、多管理器踢线、运行期版本号复查、货币提交后审计、协议场景校验与跨容器 OID 碰撞检测。
// 【上游入口与下游输出】使用隔离临时 SQLite 库、EmbeddedChannel、本机临时端口 LauncherApi 与真实 Handler/EconomyTransaction 链路验证。
// 【线程模型与不变量】所有测试在独立临时目录运行并在 finally 中清理状态与系统属性，不修改生产数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 FairPlayBanStore、LauncherApi、FairPlayReportBridge、EconomyTransaction 或 Handler 接线后复跑本回归。
package org.jfzr.handler;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.WriteTxn;
import org.jfzr.feature.zenith.EndlessRiftSessionService;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.launcher.LauncherAccounts;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class FairPlayHooksAndBanRecheckRegression {
  private static int checks;

  private FairPlayHooksAndBanRecheckRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("fairplay-hooks-recheck-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      db.applySchema();
      ctx = constructContext(config, db);
      var gameHandler = new GameHandler(ctx);
      var gatewayHandler = new GatewayHandler(ctx);

      testLauncherTicketRenewalAndAcceptBlocked(dir, ctx, db);
      testMultiSessionManagerKickOnEnforceDecision(db);
      testLiveBanRecheckGameAndGateway(ctx, db, gameHandler, gatewayHandler);
      testCurrencyHooksPostCommitAndRollback(db);
      testProtocolScenePhaseDetection(ctx, gameHandler);
      testCrossContainerInventoryOidCollision(dir);
      testLiveAccountTableBanBlocksGameHandler(ctx, db, gameHandler);
      testGmBanMultiSessionManagerKickAndSuperAdminIpGuard(db);
      testUncommittedWriteTxnZeroEpochBypass(db);

      System.out.println("PASS FairPlayHooksAndBanRecheckRegression checks=" + checks);
    } finally {
      System.clearProperty("jfzr.p9.liveBanRecheckMs");
      System.clearProperty("jfzr.launcher.key");
      System.clearProperty("jfzr.launcher.port");
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteDir(dir);
    }
  }

  private static void testLauncherTicketRenewalAndAcceptBlocked(
      Path dir, GameContext ctx, Database db) throws Exception {
    String controlKey = "0123456789abcdef0123456789abcdef0123456789abcdef";
    Path keyFile = dir.resolve("launcher.key");
    Files.writeString(keyFile, controlKey, StandardCharsets.UTF_8);
    int port = findFreePort();
    System.setProperty("jfzr.launcher.key", keyFile.toString());
    System.setProperty("jfzr.launcher.port", Integer.toString(port));

    new LauncherAccounts(db).register("CaseUser", "StrongPass123");

    try (LauncherApi api = new LauncherApi(ctx)) {
      HttpClient http = HttpClient.newHttpClient();
      HttpResponse<String> loginResp =
          postForm(
              http,
              port,
              controlKey,
              "/api/login",
              "account=CaseUser&password=StrongPass123");
      check(loginResp.statusCode() == 200, "launcher login succeeds before ban");
      String sessionToken = extractJsonString(loginResp.body(), "session");
      check(!sessionToken.isEmpty(), "launcher login returns session token");

      HttpResponse<String> ticketBefore =
          postForm(http, port, controlKey, "/api/ticket", "session=" + sessionToken);
      check(ticketBefore.statusCode() == 200, "ticket issued before ban");
      String preBanTicket = extractJsonString(ticketBefore.body(), "ticket");
      check(!preBanTicket.isEmpty(), "pre-ban ticket non-empty");

      try (Connection conn = db.open()) {
        long banId = FairPlayBanStore.ban(conn, "ACCOUNT", "caseuser", 3600L, "test", "gm");
        check(banId > 0L, "FairPlayBanStore.ban returns banId");
      }
      check(queryAccountBannedFlag(db, "CaseUser") == 0, "account.banned remains 0");

      HttpResponse<String> ticketAfter =
          postForm(http, port, controlKey, "/api/ticket", "session=" + sessionToken);
      check(ticketAfter.statusCode() == 401, "banned session /api/ticket returns 401");

      check(
          !LauncherApi.accept("CaseUser", preBanTicket),
          "pre-issued ticket rejected by LauncherApi.accept after FairPlay ban");
    }
  }

  private static void testMultiSessionManagerKickOnEnforceDecision(Database db) throws Exception {
    SessionManager gwMgr = new SessionManager();
    SessionManager gameMgr = new SessionManager();
    EmbeddedChannel gwCh = new EmbeddedChannel();
    EmbeddedChannel gameCh = new EmbeddedChannel();
    try {
      FairPlayBanStore.bindSessions(db, gwMgr);
      FairPlayBanStore.bindSessions(db, gameMgr);
      // Passing null must NOT clear existing managers on the same Database.
      FairPlayBanStore.bindSessions(db, null);

      Session gwSession = new Session("multi-gw-1", gwCh, Stage.GATEWAY);
      gwSession.account("multi_kick_acct");
      gwMgr.add(gwSession);

      Session gameSession = new Session("multi-game-1", gameCh, Stage.GAME);
      gameSession.account("multi_kick_acct");
      gameSession.characterId(77);
      gameMgr.add(gameSession);

      var decision =
          new FairPlayEnforcementEngine.Decision(
              77L,
              System.currentTimeMillis(),
              new EconomyAndProtocolValidator()
                  .currency(1000L, EconomyAndProtocolValidator.Source.SHOP, 100L, 10L, 999L),
              100.0,
              FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
              false);
      long banId =
          FairPlayBanStore.enforceDecision(db, null, decision, "multi_kick_acct", "", true);
      check(banId > 0L, "enforceDecision persisted AUTO_SUSPEND ban");
      check(gwSession.isRevoked() && !gwCh.isOpen(), "gateway session revoked and closed");
      check(gameSession.isRevoked() && !gameCh.isOpen(), "game session revoked and closed");
    } finally {
      FairPlayBanStore.unbindSessions(db, gwMgr);
      FairPlayBanStore.unbindSessions(db, gameMgr);
      gwCh.finishAndReleaseAll();
      gameCh.finishAndReleaseAll();
    }
  }

  private static void testLiveBanRecheckGameAndGateway(
      GameContext ctx, Database db, GameHandler gameHandler, GatewayHandler gatewayHandler)
      throws Exception {
    System.setProperty("jfzr.p9.liveBanRecheckMs", "30000");
    EmbeddedChannel gameCh = new EmbeddedChannel();
    EmbeddedChannel gwCh = new EmbeddedChannel();
    try {
      Session gameSession = new Session("live-game-1", gameCh, Stage.GAME);
      gameSession.account("live_recheck_game");
      gameSession.characterId(101);
      ctx.sessions().add(gameSession);
      ctx.sessions().claimAccountOwnership(gameSession);

      AtomicInteger hits = new AtomicInteger();
      var target =
          new Target<GameHandler>(
              "test.liveBan", Preparation.IMMEDIATE, (h, s, p) -> hits.incrementAndGet());
      Packet ping = new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]);

      long lookupsBefore = FairPlayBanStore.liveBanRecheckDbLookups();
      for (int i = 0; i < 1000; i++) {
        gameHandler.dispatchTarget(gameSession, ping, target, false);
      }
      long lookupsAfter = FairPlayBanStore.liveBanRecheckDbLookups();
      check(hits.get() == 1000, "all 1000 packets dispatched for unbanned game session");
      check(
          lookupsAfter - lookupsBefore == 1L,
          "1000 packets for unbanned session trigger exactly 1 DB lookup (got "
              + (lookupsAfter - lookupsBefore)
              + ")");

      // Now ban via FairPlayBanStore.ban (bumps banEpoch) -> immediate block on next packet
      try (Connection conn = db.open()) {
        FairPlayBanStore.ban(conn, "ACCOUNT", "live_recheck_game", 3600L, "epoch_ban", "gm");
      }
      gameHandler.dispatchTarget(gameSession, ping, target, false);
      check(hits.get() == 1000, "banned game session packet blocked before action");
      check(gameSession.isRevoked() && !gameCh.isOpen(), "banned game session revoked and closed");

      // Gateway fallback recheck via raw SQL insert (no banEpoch bump) + short liveBanRecheckMs
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "INSERT OR IGNORE INTO account(login,password_hash,publisher,banned) "
                + "VALUES('live_recheck_gw','h','tencent',0)");
      }
      Session gwSession = new Session("live-gw-1", gwCh, Stage.GATEWAY);
      gwSession.account("live_recheck_gw");
      ctx.sessions().add(gwSession);
      Packet gwPkt = new Packet(32119, new byte[0]);
      gatewayHandler.onPacket(gwSession, gwPkt);
      check(!gwSession.isRevoked() && gwCh.isOpen(), "unbanned gateway session stays open");

      try (Connection conn = db.open();
          PreparedStatement ps =
              conn.prepareStatement(
                  "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
                      + "VALUES(?,0,'ACCOUNT','live_recheck_gw','raw_sql_ban','ext',1)")) {
        ps.setLong(1, System.currentTimeMillis() / 1000L);
        ps.executeUpdate();
      }
      System.setProperty("jfzr.p9.liveBanRecheckMs", "1");
      Thread.sleep(10L);
      gatewayHandler.onPacket(gwSession, gwPkt);
      check(gwSession.isRevoked() && !gwCh.isOpen(), "gateway session revoked on fallback recheck");

      gameHandler.onDisconnect(gameSession);
      gatewayHandler.onDisconnect(gwSession);
      ctx.sessions().remove(gameSession);
      ctx.sessions().remove(gwSession);
    } finally {
      System.setProperty("jfzr.p9.liveBanRecheckMs", "30000");
      gameCh.finishAndReleaseAll();
      gwCh.finishAndReleaseAll();
    }
  }

  private static void testCurrencyHooksPostCommitAndRollback(Database db) throws Exception {
    long burstCharId = 5001L;
    long rollbackCharId = 5002L;
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO account(id,login,password_hash,publisher,banned) "
              + "VALUES(500,'econ_test','h','tencent',0)");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) "
              + "VALUES(5001,500,0,'BurstChar',1,60,100000,100000),"
              + "(5002,500,1,'RollbackChar',1,60,50000,50000)");
    }

    // Invoke EconomyTransaction.gold via reflection inside TradeModels.runImmediate (same EconomyTransaction.write)
    Class<?> econTxClass = Class.forName("org.jfzr.economy.EconomyTransaction");
    Method goldMethod =
        econTxClass.getDeclaredMethod("gold", Connection.class, long.class, long.class);
    goldMethod.setAccessible(true);

    // 20 EconomyTransaction.gold + 15 TradeModels.adjustCharacterCurrency = 35 (> 30 token bucket)
    for (int i = 0; i < 20; i++) {
      TradeModels.runImmediate(
          db,
          conn -> {
            goldMethod.invoke(null, conn, burstCharId, -10L);
            return null;
          });
    }
    for (int i = 0; i < 15; i++) {
      TradeModels.runImmediate(
          db, conn -> TradeModels.adjustCharacterCurrency(conn, burstCharId, "gold", -10L));
    }
    check(
        queryGold(db, burstCharId) == 100000L - 350L,
        "all 35 currency transactions committed cleanly");
    Signal burstSignal = FairPlayReportBridge.lastCharacterCurrencySignal(db, burstCharId);
    check(
        burstSignal.kind() == Signal.Kind.CURRENCY,
        "35 rapid currency mutations trigger CURRENCY signal (got " + burstSignal.kind() + ")");

    // Rollback must NOT emit any audit signal
    boolean threw = false;
    try {
      TradeModels.runImmediate(
          db,
          conn -> {
            TradeModels.adjustCharacterCurrency(conn, rollbackCharId, "gold", -100L);
            throw new IllegalStateException("forced rollback");
          });
    } catch (IllegalStateException expected) {
      threw = true;
    }
    check(threw, "rollback transaction threw as expected");
    check(queryGold(db, rollbackCharId) == 50000L, "rolled back gold unchanged");
    check(
        FairPlayReportBridge.lastCharacterCurrencySignal(db, rollbackCharId) == Signal.OK,
        "rolled back transaction emits no currency audit signal");
  }

  private static void testProtocolScenePhaseDetection(GameContext ctx, GameHandler gameHandler) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session("phase-scene-1", ch, Stage.GAME);
    try {
      session.account("phase_acct");
      session.characterId(6001);
      ctx.sessions().add(session);
      ctx.sessions().claimAccountOwnership(session);

      var orderTarget =
          new Target<GameHandler>("economy.order", Preparation.IMMEDIATE, (h, s, p) -> {});
      var bankTarget =
          new Target<GameHandler>("character.bank", Preparation.IMMEDIATE, (h, s, p) -> {});
      var combatTarget =
          new Target<GameHandler>(
              "combat.statusBuffAction", Preparation.IMMEDIATE, (h, s, p) -> {});
      Packet small = new Packet(0x1234, new byte[16]);

      // In STAGE (villageEntry == false, stageRoom != null): town-only routes -> PHASE
      session.villageEntry(false);
      gameHandler.dispatchTarget(session, small, orderTarget, true);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.PHASE,
          "economy.order in STAGE triggers PHASE");

      gameHandler.dispatchTarget(session, small, bankTarget, true);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.PHASE,
          "character.bank in STAGE triggers PHASE");

      // In STAGE: combat.statusBuffAction -> OK
      gameHandler.dispatchTarget(session, small, combatTarget, true);
      check(
          FairPlayReportBridge.lastSignal(session) == Signal.OK,
          "combat.statusBuffAction in STAGE returns OK");

      // In TOWN (villageEntry == true): town-only routes -> OK
      session.villageEntry(true);
      gameHandler.dispatchTarget(session, small, orderTarget, true);
      check(
          FairPlayReportBridge.lastSignal(session) == Signal.OK,
          "economy.order in TOWN returns OK");

      // In TOWN: combat.statusBuffAction -> PHASE
      gameHandler.dispatchTarget(session, small, combatTarget, true);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.PHASE,
          "combat.statusBuffAction in TOWN triggers PHASE");
    } finally {
      FairPlayReportBridge.clear(session);
      gameHandler.onDisconnect(session);
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testCrossContainerInventoryOidCollision(Path dir) throws Exception {
    Database minDb = new Database(dir.resolve("minimal-inv.db").toString(), SoloBalance.VANILLA);
    Session session = new Session("inv-audit-1", null, Stage.GAME);
    session.account("inv_acct");
    session.characterId(7001);
    try {
      try (Connection conn = minDb.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE character_inventory ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "character_id INTEGER NOT NULL, "
                + "item_serial INTEGER NOT NULL, "
                + "item_serial_hi INTEGER NOT NULL)");
        st.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) "
                + "VALUES (7001, 1001, 1), (7001, 2002, 2)");
      }

      // Minimal DB without mail_attachments / trade_escrow_items must not throw
      List<EconomyAndProtocolValidator.Collision> clean =
          FairPlayReportBridge.auditInventorySnapshot(minDb, session);
      check(clean.isEmpty(), "minimal DB without mail/escrow tables returns empty collisions");

      // Now add track2_mail, mail_attachments (HELD), and trade_escrow_items (HELD) colliding with BAG
      long bagOid1 = Integer.toUnsignedLong(1001) | (1L << 32);
      long bagOid2 = Integer.toUnsignedLong(2002) | (2L << 32);
      try (Connection conn = minDb.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL)");
        st.execute("INSERT INTO track2_mail(id, owner) VALUES (10, 7001)");
        st.execute(
            "CREATE TABLE mail_attachments ("
                + "attach_id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "mail_id INTEGER NOT NULL, "
                + "item_uid INTEGER NOT NULL, "
                + "state TEXT NOT NULL)");
        st.execute(
            "INSERT INTO mail_attachments(mail_id, item_uid, state) VALUES (10, "
                + bagOid1
                + ", 'HELD')");
        st.execute(
            "CREATE TABLE trade_escrow_items ("
                + "escrow_id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "owner_id INTEGER NOT NULL, "
                + "item_uid INTEGER NOT NULL, "
                + "state TEXT NOT NULL)");
        st.execute(
            "INSERT INTO trade_escrow_items(owner_id, item_uid, state) VALUES (7001, "
                + bagOid2
                + ", 'HELD')");
      }

      List<EconomyAndProtocolValidator.Collision> collisions =
          FairPlayReportBridge.auditInventorySnapshot(minDb, session);
      check(collisions.size() == 2, "detects both BAG+MAIL and BAG+ESCROW duplicate OIDs");
      boolean hasMail =
          collisions.stream()
              .anyMatch(
                  c ->
                      c.signal().kind() == Signal.Kind.DUPLICATE_OID
                          && (c.first().location() == EconomyAndProtocolValidator.Container.MAIL
                              || c.second().location()
                                  == EconomyAndProtocolValidator.Container.MAIL));
      boolean hasEscrow =
          collisions.stream()
              .anyMatch(
                  c ->
                      c.signal().kind() == Signal.Kind.DUPLICATE_OID
                          && (c.first().location() == EconomyAndProtocolValidator.Container.ESCROW
                              || c.second().location()
                                  == EconomyAndProtocolValidator.Container.ESCROW));
      check(hasMail, "collision list includes MAIL container DUPLICATE_OID");
      check(hasEscrow, "collision list includes ESCROW container DUPLICATE_OID");
    } finally {
      FairPlayReportBridge.clear(session);
      minDb.close();
    }
  }

  private static void testLiveAccountTableBanBlocksGameHandler(
      GameContext ctx, Database db, GameHandler gameHandler) throws Exception {
    System.setProperty("jfzr.p9.liveBanRecheckMs", "30000");
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO account(id,login,password_hash,publisher,banned) "
              + "VALUES(8101,'acct_ban_live','h','tencent',0)");
    }
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session("acct-ban-live-1", ch, Stage.GAME);
    session.account("acct_ban_live");
    session.characterId(8101);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    try {
      Method handlePacket =
          GameHandler.class.getDeclaredMethod("handlePacket", Session.class, Packet.class);
      handlePacket.setAccessible(true);
      Packet riftStatus = new Packet(EndlessRiftSessionService.OP_RIFT_STATUS, new byte[0]);

      boolean beforeReply = (boolean) handlePacket.invoke(gameHandler, session, riftStatus);
      check(beforeReply, "OP_RIFT_STATUS succeeds before account.banned=1");
      check(!session.isRevoked() && ch.isOpen(), "session stays open before account.banned=1");

      try (Connection conn = db.open();
          PreparedStatement ps =
              conn.prepareStatement("UPDATE account SET banned=1 WHERE LOWER(login)=?")) {
        ps.setString(1, "acct_ban_live");
        ps.executeUpdate();
      }
      FairPlayBanStore.clearSessionRecheck(session);

      boolean afterReply = (boolean) handlePacket.invoke(gameHandler, session, riftStatus);
      check(!afterReply, "OP_RIFT_STATUS returns false after account.banned=1");
      check(session.isRevoked(), "session is revoked after account.banned=1");
      check(!ch.isOpen(), "channel is closed after account.banned=1");
    } finally {
      FairPlayBanStore.clearSessionRecheck(session);
      gameHandler.onDisconnect(session);
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testGmBanMultiSessionManagerKickAndSuperAdminIpGuard(Database db)
      throws Exception {
    SessionManager gmSessions = new SessionManager();
    SessionManager gameSessions = new SessionManager();
    FairPlayBanStore.bindSessions(db, gmSessions);
    FairPlayBanStore.bindSessions(db, gameSessions);

    EmbeddedChannel gmCh = new EmbeddedChannel();
    EmbeddedChannel gameCh = new EmbeddedChannel();
    EmbeddedChannel gmIpCh = channelWithRemoteIp("203.0.113.77", 40001);
    EmbeddedChannel gamePlayerIpCh = channelWithRemoteIp("203.0.113.77", 40002);
    EmbeddedChannel gameSuperIpCh = channelWithRemoteIp("203.0.113.77", 40003);

    try (SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 5, 2)) {
      LiveGmOperator gm = new LiveGmOperator(db, gmSessions, sql);
      try {
        Session s1 = new Session("gm-multi-1", gmCh, Stage.GATEWAY);
        s1.account("multi_gm_target");
        gmSessions.add(s1);

        Session s2 = new Session("game-multi-1", gameCh, Stage.GAME);
        s2.account("multi_gm_target");
        s2.characterId(8201);
        gameSessions.add(s2);

        Map<String, Object> banRes =
            invokeGmExecute(
                gm,
                "admin",
                "SUPER_ADMIN",
                Map.of(
                    "action", "ban",
                    "target_type", "ACCOUNT",
                    "target_value", "multi_gm_target",
                    "duration", "3600",
                    "reason", "multi_mgr_test"));
        check(Boolean.TRUE.equals(banRes.get("ok")), "GM account ban succeeds");
        check(((Number) banRes.get("kicked")).intValue() == 2, "GM account ban kicks both managers");
        check(s1.isRevoked() && !gmCh.isOpen(), "gmSessions s1 revoked and closed");
        check(s2.isRevoked() && !gameCh.isOpen(), "gameSessions s2 revoked and closed");

        Session gmNormalIp = new Session("gm-ip-norm", gmIpCh, Stage.GATEWAY);
        gmNormalIp.account("ip_norm_gm");
        gmSessions.add(gmNormalIp);

        Session gameNormalIp = new Session("game-ip-norm", gamePlayerIpCh, Stage.GAME);
        gameNormalIp.account("ip_norm_game");
        gameNormalIp.characterId(8202);
        gameSessions.add(gameNormalIp);

        Session gameSuperIp = new Session("game-ip-super", gameSuperIpCh, Stage.GAME);
        gameSuperIp.account("admin");
        gameSuperIp.characterId(8203);
        gameSessions.add(gameSuperIp);

        Map<String, Object> ipBanRes =
            invokeGmExecute(
                gm,
                "regular_gm",
                "GM_OPERATOR",
                Map.of(
                    "action", "ban",
                    "target_type", "IP",
                    "target_value", "203.0.113.77",
                    "duration", "3600",
                    "reason", "ip_guard_test"));
        check(Boolean.TRUE.equals(ipBanRes.get("ok")), "non-super-admin IP ban succeeds");
        check(
            gmNormalIp.isRevoked() && !gmIpCh.isOpen(),
            "non-super-admin IP ban kicks gmSessions normal user");
        check(
            gameNormalIp.isRevoked() && !gamePlayerIpCh.isOpen(),
            "non-super-admin IP ban kicks gameSessions normal user");
        check(
            !gameSuperIp.isRevoked() && gameSuperIpCh.isOpen(),
            "non-super-admin IP ban preserves protected super-admin session on bound gameSessions");
      } finally {
        gm.close();
      }
    } finally {
      FairPlayBanStore.unbindSessions(db, gmSessions);
      FairPlayBanStore.unbindSessions(db, gameSessions);
      gmCh.finishAndReleaseAll();
      gameCh.finishAndReleaseAll();
      gmIpCh.finishAndReleaseAll();
      gamePlayerIpCh.finishAndReleaseAll();
      gameSuperIpCh.finishAndReleaseAll();
    }
  }

  private static void testUncommittedWriteTxnZeroEpochBypass(Database db) throws Exception {
    System.setProperty("jfzr.p9.liveBanRecheckMs", "30000");
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session("txn-race-1", ch, Stage.GAME);
    session.account("txn_race_acct");
    session.characterId(8301);
    try (Connection conn = db.open();
        WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
      long banId =
          FairPlayBanStore.ban(conn, "ACCOUNT", "txn_race_acct", 3600L, "txn_race_test", "gm");
      check(banId > 0L, "uncommitted WriteTxn ban returns banId");

      // Concurrent check before commit via another connection sees uncommitted clean state.
      Map<String, Object> beforeCommit = FairPlayBanStore.checkLiveSessionBan(db, session);
      check(beforeCommit == null, "checkLiveSessionBan before commit returns null");

      txn.commit();
      FairPlayBanStore.notifyCommittedBanChange(db, "ACCOUNT", "txn_race_acct");

      // Without clearing cache and within 30s window, checkLiveSessionBan must immediately see ban.
      Map<String, Object> afterCommit = FairPlayBanStore.checkLiveSessionBan(db, session);
      check(
          afterCommit != null,
          "checkLiveSessionBan immediately sees committed ban without 30s cache bypass");
    } finally {
      FairPlayBanStore.clearSessionRecheck(session);
      ch.finishAndReleaseAll();
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> invokeGmExecute(
      LiveGmOperator gm, String user, String roleName, Map<String, String> args) throws Exception {
    Class<?> authClass = Class.forName("org.jfzr.admin.AdminAuth");
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Object role = Enum.valueOf((Class<Enum>) roleClass, roleName);
    Constructor<?> loginCtor =
        loginClass.getDeclaredConstructor(
            String.class, roleClass, String.class, long.class, String.class);
    loginCtor.setAccessible(true);
    Object login = loginCtor.newInstance(user, role, "csrf-test", Long.MAX_VALUE, "127.0.0.1");
    Method execute =
        LiveGmOperator.class.getDeclaredMethod("execute", loginClass, Map.class);
    execute.setAccessible(true);
    return (Map<String, Object>) execute.invoke(gm, login, args);
  }

  private static EmbeddedChannel channelWithRemoteIp(String ip, int port) {
    return new EmbeddedChannel() {
      @Override
      protected SocketAddress remoteAddress0() {
        return new InetSocketAddress(ip, port);
      }
    };
  }

  private static HttpResponse<String> postForm(
      HttpClient http, int port, String controlKey, String path, String body) throws Exception {
    HttpRequest req =
        HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:" + port + path))
            .header("X-JFZR-Control", controlKey)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();
    return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private static String extractJsonString(String json, String field) {
    Matcher m = Pattern.compile("\"" + Pattern.quote(field) + "\":\"([^\"]*)\"").matcher(json);
    return m.find() ? m.group(1) : "";
  }

  private static int findFreePort() throws Exception {
    try (ServerSocket ss = new ServerSocket(0)) {
      return ss.getLocalPort();
    }
  }

  private static int queryAccountBannedFlag(Database db, String login) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT banned FROM account WHERE LOWER(login)=?")) {
      ps.setString(1, login.toLowerCase(java.util.Locale.ROOT));
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static long queryGold(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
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

  private static void check(boolean pass, String label) {
    if (!pass) {
      throw new AssertionError("FAILED: " + label);
    }
    checks++;
  }

  private static void deleteDir(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
        }
      });
    } catch (Exception ignored) {
    }
  }
}
