// 【模块职责】定向验证 FairPlay 登录器续票拦截、多管理器踢线、运行期版本号复查、货币提交后审计、协议场景校验与跨容器 OID 碰撞检测。
// 【上游入口与下游输出】使用隔离临时 SQLite 库、EmbeddedChannel、本机临时端口 LauncherApi 与真实 Handler/EconomyTransaction 链路验证。
// 【线程模型与不变量】所有测试在独立临时目录运行并在 finally 中清理状态与系统属性，不修改生产数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 FairPlayBanStore、LauncherApi、FairPlayReportBridge、EconomyTransaction 或 Handler 接线后复跑本回归。
package org.jfzr.handler;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.ServerSocket;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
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
      testEnforceSwitchDuplicateOidAndCurrencyBanAndKick(dir);
      testCrossContainerMailAndEscrowSeedAudit(dir);
      testSkillPreCheckAndCaptchaGate(dir, ctx, gameHandler);
      testProtocolEnforceBlockAndSequenceReplay(ctx, gameHandler);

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

  private static void testEnforceSwitchDuplicateOidAndCurrencyBanAndKick(Path dir)
      throws Exception {
    Database enforceDb = new Database(dir.resolve("enforce-switch.db").toString(), SoloBalance.VANILLA);
    String prevEnforce = System.getProperty("jfzr.p9.fairplayEnforce");
    EmbeddedChannel chOffDup = new EmbeddedChannel();
    EmbeddedChannel chOffCurr = new EmbeddedChannel();
    EmbeddedChannel chOnDup = new EmbeddedChannel();
    EmbeddedChannel chOnCurr = new EmbeddedChannel();
    Session sOffDup = new Session("enf-off-dup", chOffDup, Stage.GAME);
    Session sOffCurr = new Session("enf-off-curr", chOffCurr, Stage.GAME);
    Session sOnDup = new Session("enf-on-dup", chOnDup, Stage.GAME);
    Session sOnCurr = new Session("enf-on-curr", chOnCurr, Stage.GAME);
    try {
      try (Connection conn = enforceDb.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE character_inventory ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "character_id INTEGER NOT NULL, "
                + "item_serial INTEGER NOT NULL, "
                + "item_serial_hi INTEGER NOT NULL)");
        st.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) "
                + "VALUES (8101, 888001, 0), (8102, 888001, 0)");
      }
      sOffDup.account("enforce_off_dup");
      sOffDup.characterId(8101);
      sOffCurr.account("enforce_off_curr");
      sOffCurr.characterId(8103);
      sOnDup.account("enforce_on_dup");
      sOnDup.characterId(8101);
      sOnCurr.account("enforce_on_curr");
      sOnCurr.characterId(8104);

      // 1) 关闭强执开关：不写封禁表且不踢线
      System.setProperty("jfzr.p9.fairplayEnforce", "false");
      List<EconomyAndProtocolValidator.Collision> offCollisions =
          FairPlayReportBridge.auditInventorySnapshot(enforceDb, sOffDup);
      check(offCollisions.size() == 1, "enforce=false still detects BAG vs BAG DUPLICATE_OID");
      check(
          FairPlayBanStore.activeBan(enforceDb, "enforce_off_dup", 8101L, "") == null,
          "enforce=false does not persist DUPLICATE_OID ban");
      check(chOffDup.isOpen(), "enforce=false keeps DUPLICATE_OID channel open");

      FairPlayReportBridge.auditCurrencyDelta(
          enforceDb, sOffCurr, EconomyAndProtocolValidator.Source.SHOP, 100L, 10L, 999L);
      FairPlayReportBridge.auditCurrencyDelta(
          enforceDb, sOffCurr, EconomyAndProtocolValidator.Source.SHOP, 100L, 10L, 999L);
      check(
          FairPlayBanStore.activeBan(enforceDb, "enforce_off_curr", 8103L, "") == null,
          "enforce=false does not persist CURRENCY ban");
      check(chOffCurr.isOpen(), "enforce=false keeps CURRENCY channel open");

      // 2) 开启强执开关：DUPLICATE_OID 与超阈值 CURRENCY 均写封禁表并断开在线会话
      System.setProperty("jfzr.p9.fairplayEnforce", "true");
      List<EconomyAndProtocolValidator.Collision> onCollisions =
          FairPlayReportBridge.auditInventorySnapshot(enforceDb, sOnDup);
      check(onCollisions.size() == 1, "enforce=true detects BAG vs BAG DUPLICATE_OID");
      check(
          FairPlayBanStore.activeBan(enforceDb, "enforce_on_dup", 8101L, "") != null,
          "enforce=true persists DUPLICATE_OID ban in p9_fairplay_bans");
      check(!chOnDup.isOpen() && sOnDup.isRevoked(), "enforce=true kicks DUPLICATE_OID session");

      FairPlayReportBridge.auditCurrencyDelta(
          enforceDb, sOnCurr, EconomyAndProtocolValidator.Source.SHOP, 100L, 10L, 999L);
      FairPlayReportBridge.auditCurrencyDelta(
          enforceDb, sOnCurr, EconomyAndProtocolValidator.Source.SHOP, 100L, 10L, 999L);
      check(
          FairPlayBanStore.activeBan(enforceDb, "enforce_on_curr", 8104L, "") != null,
          "enforce=true persists CURRENCY ban in p9_fairplay_bans");
      check(!chOnCurr.isOpen() && sOnCurr.isRevoked(), "enforce=true kicks CURRENCY session");
    } finally {
      restoreProperty("jfzr.p9.fairplayEnforce", prevEnforce);
      FairPlayReportBridge.clear(sOffDup);
      FairPlayReportBridge.clear(sOffCurr);
      FairPlayReportBridge.clear(sOnDup);
      FairPlayReportBridge.clear(sOnCurr);
      chOffDup.finishAndReleaseAll();
      chOffCurr.finishAndReleaseAll();
      chOnDup.finishAndReleaseAll();
      chOnCurr.finishAndReleaseAll();
      enforceDb.close();
    }
  }

  private static void testCrossContainerMailAndEscrowSeedAudit(Path dir) throws Exception {
    Database seedDb = new Database(dir.resolve("cross-seed.db").toString(), SoloBalance.VANILLA);
    Session session301 = new Session("seed-char-301", null, Stage.GAME);
    session301.account("seed_acct_301");
    session301.characterId(301);
    String prevEnforce = System.getProperty("jfzr.p9.fairplayEnforce");
    System.setProperty("jfzr.p9.fairplayEnforce", "false");
    try {
      try (Connection conn = seedDb.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE character_inventory ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "character_id INTEGER NOT NULL, "
                + "item_serial INTEGER NOT NULL, "
                + "item_serial_hi INTEGER NOT NULL)");
        st.execute(
            "CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL)");
        st.execute(
            "CREATE TABLE mail_attachments ("
                + "attach_id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "mail_id INTEGER NOT NULL, "
                + "item_uid INTEGER NOT NULL, "
                + "state TEXT NOT NULL)");
        st.execute(
            "CREATE TABLE trade_escrow_items ("
                + "escrow_id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "owner_id INTEGER NOT NULL, "
                + "item_uid INTEGER NOT NULL, "
                + "state TEXT NOT NULL)");
        // 角色 301 无任何背包行，仅在 mail_attachments(HELD) 持有 999001；角色 302 在 BAG 持有同一 OID
        st.execute("INSERT INTO track2_mail(id, owner) VALUES (1, 301)");
        st.execute("INSERT INTO mail_attachments(mail_id, item_uid, state) VALUES (1, 999001, 'HELD')");
        st.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) "
                + "VALUES (302, 999001, 0)");
      }
      List<EconomyAndProtocolValidator.Collision> mailCollisions =
          FairPlayReportBridge.auditInventorySnapshot(seedDb, session301);
      check(
          mailCollisions.size() == 1
              && mailCollisions.get(0).signal().kind() == Signal.Kind.DUPLICATE_OID,
          "cross-container MAIL(301) vs BAG(302) detects 1 DUPLICATE_OID (got "
              + mailCollisions.size()
              + ")");

      // 切换为 trade_escrow_items(HELD) 种子复验
      try (Connection conn = seedDb.open();
          Statement st = conn.createStatement()) {
        st.execute("DELETE FROM mail_attachments");
        st.execute("DELETE FROM character_inventory");
        st.execute("INSERT INTO trade_escrow_items(owner_id, item_uid, state) VALUES (301, 999002, 'HELD')");
        st.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) "
                + "VALUES (302, 999002, 0)");
      }
      List<EconomyAndProtocolValidator.Collision> escrowCollisions =
          FairPlayReportBridge.auditInventorySnapshot(seedDb, session301);
      check(
          escrowCollisions.size() == 1
              && escrowCollisions.get(0).signal().kind() == Signal.Kind.DUPLICATE_OID,
          "cross-container ESCROW(301) vs BAG(302) detects 1 DUPLICATE_OID (got "
              + escrowCollisions.size()
              + ")");
    } finally {
      restoreProperty("jfzr.p9.fairplayEnforce", prevEnforce);
      FairPlayReportBridge.clear(session301);
      seedDb.close();
    }
  }

  private static void testSkillPreCheckAndCaptchaGate(
      Path dir, GameContext ctx, GameHandler gameHandler) throws Exception {
    String prevEnforce = System.getProperty("jfzr.p9.fairplayEnforce");
    // 1) 技能前置校验：准备最小技能目录 XML，验证蓝量不足与冷却违规时均在 useSkill 前拦截
    Path skillResRoot = dir.resolve("skill-res");
    Path skillDir = skillResRoot.resolve("Common/Database/Skill");
    Files.createDirectories(skillDir);
    String skillId = "Test_FairPlay_Slash";
    Files.writeString(
        skillDir.resolve("TestSkill.xml"),
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
            + "<Root><Skills><item>"
            + "<Id value=\"" + skillId + "\"/>"
            + "<SkillType value=\"ACTIVE\"/>"
            + "<SkillDetailInfo>"
            + "<AttackNum value=\"1\"/>"
            + "<MaxLevel value=\"10\"/>"
            + "<AttackPowerRate value=\"1.0\"/>"
            + "<AttackPowerRatePerLevel value=\"0.1\"/>"
            + "<ConsumeMp value=\"50\"/>"
            + "<Cooldown value=\"5.0\"/>"
            + "</SkillDetailInfo>"
            + "</item></Skills></Root>",
        StandardCharsets.UTF_8);
    Database skillDb = new Database(dir.resolve("skill-gate.db").toString(), SoloBalance.VANILLA);
    GameContext skillCtx = null;
    EmbeddedChannel skillCh = new EmbeddedChannel();
    Session skillSession = new Session("skill-gate-1", skillCh, Stage.GAME);
    EmbeddedChannel capCh = new EmbeddedChannel();
    Session capSession = new Session("captcha-gate-1", capCh, Stage.GAME);
    try {
      skillDb.applySchema();
      skillCtx = constructContext(buildConfig(dir.resolve("skill-gate.db"), skillResRoot.toString()), skillDb);
      GameHandler skillHandler = new GameHandler(skillCtx);
      skillSession.account("skill_gate_acct");
      skillSession.characterId(6099);
      skillSession.playerSerial(1001);
      skillSession.villageEntry(false);
      skillSession.actorStatusValues(java.util.Map.of("MaxMp", 100.0));
      skillSession.combatPlayerMp(10.0);

      int skillHash = org.jfzr.protocol.ItemHash.of(skillId);
      Packet castPkt = buildNativeSkillPacket(skillHash, 1);

      System.setProperty("jfzr.p9.fairplayEnforce", "true");
      CombatActionRouter.applySkillAndPublishMana(skillHandler, skillSession, castPkt);
      check(
          FairPlayReportBridge.lastSignal(skillSession).kind() == Signal.Kind.RESOURCE,
          "insufficient MP triggers RESOURCE signal before useSkill");
      check(skillSession.combatPlayerMp() == 10.0, "rejected MP cast does not deduct MP");
      check(!containsOpcode(skillCh, 8730), "rejected MP cast sends no status sync packet");

      // 冷却违规：使用独立角色/会话，先消耗一次合法施法窗口，紧接着在 5s 冷却内再次施法
      EmbeddedChannel skillCdCh = new EmbeddedChannel();
      Session skillCdSession = new Session("skill-gate-cd", skillCdCh, Stage.GAME);
      skillCdSession.account("skill_gate_acct_cd");
      skillCdSession.characterId(6100);
      skillCdSession.playerSerial(1002);
      skillCdSession.villageEntry(false);
      skillCdSession.actorStatusValues(java.util.Map.of("MaxMp", 100.0));
      skillCdSession.combatPlayerMp(100.0);
      try {
        check(
            FairPlayReportBridge.checkSkillCast(skillDb, skillCdSession, skillHash, 5000L, 50L)
                .allowedEvent(),
            "initial skill cast primes cooldown window");
        CombatActionRouter.applySkillAndPublishMana(
            skillHandler, skillCdSession, buildNativeSkillPacket(skillHash, 2));
        check(
            FairPlayReportBridge.lastSignal(skillCdSession).kind() == Signal.Kind.COOLDOWN,
            "cooldown violation triggers COOLDOWN signal before useSkill");
        check(
            skillCdSession.combatPlayerMp() == 100.0,
            "rejected cooldown cast does not deduct MP");
        check(
            !containsOpcode(skillCdCh, 8730),
            "rejected cooldown cast sends no status sync packet");
      } finally {
        FairPlayReportBridge.clear(skillCdSession);
        skillCdCh.close();
      }

      // 2) 验证码门控：待答期间阻断高危经济/副本路由，白名单放行验证码应答与心跳
      System.setProperty("jfzr.p9.fairplayEnforce", "false");
      capSession.account("captcha_gate_acct");
      capSession.characterId(6101);
      capSession.villageEntry(true);
      ctx.sessions().add(capSession);
      ctx.sessions().claimAccountOwnership(capSession);
      org.jfzr.feature.P12EventSessionService.issueCaptchaChallenge(null, 6101, "ABCD");
      check(
          org.jfzr.feature.P12EventSessionService.hasPendingCaptcha(6101),
          "pending captcha issued for char 6101");

      AtomicInteger shopHits = new AtomicInteger();
      AtomicInteger stageHits = new AtomicInteger();
      AtomicInteger captchaHits = new AtomicInteger();
      AtomicInteger clockHits = new AtomicInteger();
      var shopTarget =
          new Target<GameHandler>("economy.shop", Preparation.IMMEDIATE, (h, s, p) -> shopHits.incrementAndGet());
      var stageTarget =
          new Target<GameHandler>("stage.clear", Preparation.IMMEDIATE, (h, s, p) -> stageHits.incrementAndGet());
      var captchaTarget =
          new Target<GameHandler>("binary", Preparation.IMMEDIATE, (h, s, p) -> captchaHits.incrementAndGet());
      var clockTarget =
          new Target<GameHandler>("gateway.clock", Preparation.IMMEDIATE, (h, s, p) -> clockHits.incrementAndGet());

      gameHandler.dispatchTarget(capSession, new Packet(OpcodeCatalog.OP_ECONOMY_SHOP_2878, new byte[4]), shopTarget, true);
      gameHandler.dispatchTarget(capSession, new Packet(OpcodeCatalog.OP_STAGE_CLEAR, new byte[4]), stageTarget, true);
      check(shopHits.get() == 0, "pending captcha blocks high-risk economy.shop route");
      check(stageHits.get() == 0, "pending captcha blocks high-risk stage.clear route");

      gameHandler.dispatchTarget(
          capSession,
          new Packet(org.jfzr.feature.P12EventSessionService.OP_VALIDATE_CAPTCHA, new byte[4]),
          captchaTarget,
          true);
      gameHandler.dispatchTarget(
          capSession,
          new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]),
          clockTarget,
          true);
      check(captchaHits.get() == 1, "pending captcha whitelists OP_VALIDATE_CAPTCHA route");
      check(clockHits.get() == 1, "pending captcha whitelists heartbeat clock route");
    } finally {
      restoreProperty("jfzr.p9.fairplayEnforce", prevEnforce);
      org.jfzr.feature.P12EventSessionService.clearCaptchaState(6101);
      FairPlayReportBridge.clear(skillSession);
      FairPlayReportBridge.clear(capSession);
      gameHandler.onDisconnect(capSession);
      ctx.sessions().remove(capSession);
      skillCh.finishAndReleaseAll();
      capCh.finishAndReleaseAll();
      if (skillCtx != null) {
        skillCtx.close();
      } else {
        skillDb.close();
      }
    }
  }

  private static void testProtocolEnforceBlockAndSequenceReplay(
      GameContext ctx, GameHandler gameHandler) {
    String prevEnforce = System.getProperty("jfzr.p9.fairplayEnforce");
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session("proto-seq-1", ch, Stage.GAME);
    try {
      System.setProperty("jfzr.p9.fairplayEnforce", "true");
      session.account("proto_seq_acct");
      session.characterId(6201);
      ctx.sessions().add(session);
      ctx.sessions().claimAccountOwnership(session);

      AtomicInteger shopHits = new AtomicInteger();
      AtomicInteger orderHits = new AtomicInteger();
      var shopTarget =
          new Target<GameHandler>("economy.shop", Preparation.IMMEDIATE, (h, s, p) -> shopHits.incrementAndGet());
      var orderTarget =
          new Target<GameHandler>("economy.order", Preparation.IMMEDIATE, (h, s, p) -> orderHits.incrementAndGet());

      // 1) 跨场景违规：STAGE 中发 economy.shop -> 检出 PHASE 且强执阻断
      session.villageEntry(false);
      gameHandler.dispatchTarget(session, new Packet(OpcodeCatalog.OP_ECONOMY_SHOP_2878, new byte[8]), shopTarget, true);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.PHASE,
          "cross-scene economy.shop in STAGE produces PHASE signal");
      check(shopHits.get() == 0, "enforce mode blocks cross-scene economy.shop execution");

      // 2) 客户端序号重放：使用独立角色，在 TOWN 中发有效 NativeRequestEnvelope 报文，验证递增放行与重放触发 SEQUENCE 并阻断
      session.characterId(6202);
      session.villageEntry(true);
      Packet seq7 = buildNativeEnvelopePacket(0x3356, new byte[] {1, 2, 3, 4}, 7);
      gameHandler.dispatchTarget(session, seq7, orderTarget, true);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "first client seq=7 returns OK");
      check(orderHits.get() == 1, "first client seq=7 executes route");

      Packet seq8 = buildNativeEnvelopePacket(0x3356, new byte[] {1, 2, 3, 4}, 8);
      gameHandler.dispatchTarget(session, seq8, orderTarget, true);
      check(FairPlayReportBridge.lastSignal(session) == Signal.OK, "monotonic client seq=8 returns OK");
      check(orderHits.get() == 2, "monotonic client seq=8 executes route");

      gameHandler.dispatchTarget(session, seq8, orderTarget, true);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.SEQUENCE,
          "replayed client seq=8 triggers SEQUENCE signal");
      check(orderHits.get() == 2, "enforce mode blocks replayed seq=8 route execution");
    } finally {
      restoreProperty("jfzr.p9.fairplayEnforce", prevEnforce);
      FairPlayReportBridge.clear(session);
      gameHandler.onDisconnect(session);
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static Packet buildNativeSkillPacket(int skillHash, int seqByte) {
    byte[] payload = new byte[18];
    payload[0] = (byte) (skillHash & 0xFF);
    payload[1] = (byte) ((skillHash >>> 8) & 0xFF);
    payload[2] = (byte) ((skillHash >>> 16) & 0xFF);
    payload[3] = (byte) ((skillHash >>> 24) & 0xFF);
    return buildNativeEnvelopePacket(OpcodeCatalog.OP_USE_SKILL, payload, seqByte);
  }

  private static Packet buildNativeEnvelopePacket(int opcode, byte[] payload, int seqByte) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = (byte) (seqByte & 0xFF);
    int total = org.jfzr.protocol.FrameCodec.HEADER_LEN + body.length;
    int stream = org.jfzr.protocol.FrameCodec.HASH_NETSTREAM;
    int crc = crcStep(0, total);
    crc = crcStep(crc, total >>> 8);
    crc = crcStep(crc, stream);
    crc = crcStep(crc, stream >>> 8);
    crc = crcStep(crc, opcode);
    crc = crcStep(crc, opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int crcStep(int crc, int input) {
    int value = ((crc >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((crc << 8) & 0xFFFF) ^ value;
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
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

  private static boolean containsOpcode(EmbeddedChannel ch, int opcode) {
    for (Object msg : ch.outboundMessages()) {
      if (msg instanceof Packet pkt && pkt.opcode() == opcode) {
        return true;
      }
    }
    return false;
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
