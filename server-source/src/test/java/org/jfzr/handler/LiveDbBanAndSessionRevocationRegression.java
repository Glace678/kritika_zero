// 【模块职责】隔离验证分级双源封禁复检（account.banned + p9_fairplay_bans）与统一账号级会话吊销闭环。
// 【上游入口与下游输出】使用临时 SQLite 库、Netty EmbeddedChannel 与真实 GameHandler/GatewayHandler/Router 验证。
// 【线程模型与不变量】所有测试在临时目录执行，绝不触碰真实存档，结束时释放全部通道并清理临时库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改双源封禁复检、节流周期或账号吊销逻辑后须复跑本回归。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class LiveDbBanAndSessionRevocationRegression {
  private static int assertions;

  private LiveDbBanAndSessionRevocationRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("LiveDbBanAndSessionRevocationRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    System.setProperty("jfzr.p9.banCheckFailClosed", "true");
    System.setProperty("jfzr.game.accountBanRecheckMs", "3000");
    System.setProperty("jfzr.p9.liveBanRecheckMs", "30000");

    Path dir = Files.createTempDirectory("live-db-ban-revocation-");
    Path dbPath = dir.resolve("live-ban.db");
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedDatabase(db);
      ctx = newGameContext(dir, dbPath, db);
      check(ctx.characters().markDeletedById(3002L), "seed LifeDel markDeletedById");
      check(ctx.characters().markDeletedById(3005L), "seed NormDel markDeletedById");
      GameHandler gameHandler = new GameHandler(ctx);
      GatewayHandler gatewayHandler = new GatewayHandler(ctx);

      testScenarioALifecycleRoutesZeroLatencyDbBan(ctx, db, gameHandler);
      testScenarioBHotPathThrottledDbBanRecheck(ctx, db, gameHandler);
      testScenarioCFairPlayAccountLevelRevocation(ctx, db, gameHandler, gatewayHandler);
      testScenarioDDbFailureFailClosedContract();
      testScenarioENormalUnbannedPathsAndLookupBudget(ctx, db, gameHandler);

      System.out.println(
          "LIVE_DB_BAN_AND_SESSION_REVOCATION_REGRESSION PASS assertions=" + assertions);
    } finally {
      System.setProperty("jfzr.p9.banCheckFailClosed", "true");
      System.setProperty("jfzr.game.accountBanRecheckMs", "3000");
      System.setProperty("jfzr.p9.liveBanRecheckMs", "30000");
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      cleanupDb(dir, dbPath);
    }
  }

  private static GameContext newGameContext(Path dir, Path dbPath, Database db) throws Exception {
    Path resourceRoot = resolveResourceRoot(dir);
    ServerConfig config =
        new ServerConfig(
            "127.0.0.1", 23333, 23332, 23331, dbPath.toString(), resourceRoot.toString(),
            ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
            false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", SoloBalance.VANILLA);
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Path resolveResourceRoot(Path fallback) {
    for (Path candidate :
        new Path[] {
          Path.of("resource-minimal"),
          Path.of("../resource-minimal"),
          Path.of("../../resource-minimal")
        }) {
      if (Files.isDirectory(candidate.resolve("Common/Script/Formula"))) {
        return candidate.toAbsolutePath().normalize();
      }
    }
    return fallback;
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    org.jfzr.data.EquipmentMigration.apply(db);
    String pwHash = GatewayHandler.hashSaltedPassword("StrongPass#2026");
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS login_channel("
              + "number INTEGER, id TEXT PRIMARY KEY, title TEXT, enabled INTEGER,"
              + " capacity INTEGER, min_pvp_point INTEGER, max_pvp_point INTEGER,"
              + " property_id TEXT, crowded_low INTEGER, crowded_high INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS login_protocol_config("
              + "key TEXT PRIMARY KEY, value TEXT NOT NULL, evidence TEXT NOT NULL DEFAULT 'test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_login_profile("
              + "account_id INTEGER PRIMARY KEY, premium_slots INTEGER NOT NULL DEFAULT 0,"
              + " kirenos_spent_fatigue INTEGER NOT NULL DEFAULT 0,"
              + " is_returnee INTEGER NOT NULL DEFAULT 0, return_expiration TEXT,"
              + " returnee_grade INTEGER NOT NULL DEFAULT 0,"
              + " yesterday_fatigue_used INTEGER NOT NULL DEFAULT 0,"
              + " return_attend_count INTEGER NOT NULL DEFAULT 0,"
              + " returnee_fatigue_seed_grade INTEGER NOT NULL DEFAULT 0,"
              + " leave_days INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_secondary_password_state("
              + "account_id INTEGER PRIMARY KEY, is_configured INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS DefaultStatusData("
              + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ChannelProperty("
              + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT, LevelRanges TEXT,"
              + " RegionIds TEXT, XpFactor TEXT, SwitchingVillageId TEXT, EnterLevel TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment("
              + "character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL,"
              + " source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP,"
              + " instance_id INTEGER, PRIMARY KEY(character_id, slot))");
      st.execute(
          "INSERT OR IGNORE INTO ChannelProperty(Id,LevelRanges,RegionIds,XpFactor,SwitchingVillageId,EnterLevel)"
              + " VALUES('prop','(1,70)','','1.0','','1')");
      st.execute(
          "INSERT OR IGNORE INTO login_channel VALUES("
              + "1,'local-game','LocalGame',1,1000,0,0,'prop',100,800)");
      st.execute(
          "INSERT OR IGNORE INTO login_protocol_config(key,value,evidence) VALUES"
              + "('default.channel.id','local-game','test'),"
              + "('world.id','local-world','test'),"
              + "('payments.url','','test'),"
              + "('portal.id','','test'),"
              + "('gateway.channel.id','local-login','test'),"
              + "('period.event.elapsed.day','0','test')");
      try (PreparedStatement ins =
          conn.prepareStatement(
              "INSERT INTO account(id,login,password_hash,publisher,banned,cash_point)"
                  + " VALUES(?,?,?,'tencent',0,100)")) {
        insertAccount(ins, 2001L, "LifeBanAcct", pwHash);
        insertAccount(ins, 2002L, "HotPathAcct", pwHash);
        insertAccount(ins, 2003L, "FairPlayAcct", pwHash);
        insertAccount(ins, 2004L, "NormalAcct", pwHash);
        insertAccount(ins, 2005L, "DeletedAcct", pwHash);
      }
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
              + " VALUES(3001,2001,0,'LifeHero',1,10,1000,0),"
              + "(3002,2001,1,'LifeDel',1,10,1000,0),"
              + "(3003,2003,0,'FpHero',1,10,1000,0),"
              + "(3004,2004,0,'NormHero',1,10,1000,0),"
              + "(3005,2004,1,'NormDel',1,10,1000,0)");
    }
  }

  private static void insertAccount(PreparedStatement ins, long id, String login, String pwHash)
      throws Exception {
    ins.setLong(1, id);
    ins.setString(2, login);
    ins.setString(3, pwHash);
    ins.executeUpdate();
  }

  private static void testScenarioALifecycleRoutesZeroLatencyDbBan(
      GameContext ctx, Database db, GameHandler gameHandler) throws Exception {
    System.setProperty("jfzr.game.accountBanRecheckMs", "60000");
    String account = "LifeBanAcct";
    int charCountBefore = ctx.characters().listByLogin(account).size();

    verifyLifecycleBlocked(
        ctx, db, gameHandler, account, 2001L, "OP_SELECT_PLAYER",
        new Packet(OpcodeCatalog.OP_SELECT_PLAYER, RoleListBuilder.wstr("LifeHero")),
        (g, s, p) -> RoleSelection.onSelectPlayer(g, s, p));

    verifyLifecycleBlocked(
        ctx, db, gameHandler, account, 2001L, "OP_CREATE_PLAYER",
        new Packet(OpcodeCatalog.OP_CREATE_PLAYER, RoleListBuilder.wstr("NewBannedHero")),
        (g, s, p) -> CharacterLifecycle.onCreatePlayer(g, s, p));

    verifyLifecycleBlocked(
        ctx, db, gameHandler, account, 2001L, "OP_DELETE_PLAYER",
        new Packet(OpcodeCatalog.OP_DELETE_PLAYER, RoleListBuilder.wstr("LifeHero")),
        (g, s, p) -> CharacterLifecycle.onDeletePlayer(g, s, p));

    verifyLifecycleBlocked(
        ctx, db, gameHandler, account, 2001L, "OP_RESTORE_PLAYER",
        new Packet(OpcodeCatalog.OP_RESTORE_PLAYER, RoleListBuilder.wstr("LifeDel")),
        (g, s, p) -> CharacterLifecycle.onRestorePlayer(g, s, p));

    verifyLifecycleBlocked(
        ctx, db, gameHandler, account, 2001L, "OP_GATEWAY_SELECTION_D102",
        new Packet(OpcodeCatalog.OP_GATEWAY_SELECTION_D102, new byte[0]),
        (g, s, p) -> g.onPacket(s, p));

    verifyLifecycleBlocked(
        ctx, db, gameHandler, account, 2001L, "OP_GATEWAY_SELECTION_F707",
        new Packet(OpcodeCatalog.OP_GATEWAY_SELECTION_F707, new byte[0]),
        (g, s, p) -> g.onPacket(s, p));

    check(
        ctx.characters().listByLogin(account).size() == charCountBefore,
        "Scenario A: character table unchanged after banned lifecycle requests");
    check(
        !ctx.characters().isDeletePendingById(3001L),
        "Scenario A: LifeHero not marked delete_pending");
    check(
        ctx.characters().isDeletePendingById(3002L),
        "Scenario A: LifeDel still delete_pending (not restored)");
  }

  @FunctionalInterface
  private interface PacketAction {
    void run(GameHandler game, Session session, Packet packet);
  }

  private static void verifyLifecycleBlocked(
      GameContext ctx,
      Database db,
      GameHandler gameHandler,
      String account,
      long accountId,
      String label,
      Packet packet,
      PacketAction action)
      throws Exception {
    setAccountBanned(db, account, false);
    EmbeddedChannel gameCh = new EmbeddedChannel();
    EmbeddedChannel gwCh = new EmbeddedChannel();
    Session gameSession = new Session("sc-a-game-" + label, gameCh, Stage.GAME);
    Session gwSession = new Session("sc-a-gw-" + label, gwCh, Stage.GATEWAY);
    gameSession.account(account);
    gameSession.accountId(accountId);
    gwSession.account(account);
    gwSession.accountId(accountId);
    ctx.sessions().add(gameSession);
    ctx.sessions().add(gwSession);
    ctx.sessions().claimAccountOwnership(gameSession);
    try {
      byte[] ticketBody = extractSwitchClaimBody(ctx.loginFrames().allowSwitchChannel(gwSession).body());
      // Prime hot-path cache so we prove lifecycle route is 0-latency regardless of TTL
      var noop = new Target<GameHandler>("test.prime", Preparation.IMMEDIATE, (h, s, p) -> {});
      check(
          gameHandler.dispatchTarget(
              gameSession, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]), noop, false),
          "Scenario A prime succeeds before ban: " + label);
      drainOutbound(gameCh);

      setAccountBanned(db, account, true);
      action.run(gameHandler, gameSession, packet);

      check(drainOutbound(gameCh) == 0, "Scenario A no business reply: " + label);
      check(gameSession.characterId() <= 0, "Scenario A no character bound: " + label);
      check(gameSession.isRevoked() && !gameCh.isOpen(), "Scenario A game revoked & closed: " + label);
      check(gwSession.isRevoked() && !gwCh.isOpen(), "Scenario A sibling gateway revoked & closed: " + label);

      Session lateGame = new Session("sc-a-late-" + label, null, Stage.GAME);
      check(
          !ctx.loginFrames().claimSwitch(lateGame, ticketBody),
          "Scenario A switch ticket invalidated: " + label);
    } finally {
      gameHandler.onDisconnect(gameSession);
      ctx.sessions().remove(gameSession);
      ctx.sessions().remove(gwSession);
      gameCh.finishAndReleaseAll();
      gwCh.finishAndReleaseAll();
      setAccountBanned(db, account, false);
    }
  }

  private static void testScenarioBHotPathThrottledDbBanRecheck(
      GameContext ctx, Database db, GameHandler gameHandler) throws Exception {
    String account = "HotPathAcct";
    setAccountBanned(db, account, false);
    System.setProperty("jfzr.game.accountBanRecheckMs", "50");

    EmbeddedChannel gameCh = new EmbeddedChannel();
    EmbeddedChannel gwCh = new EmbeddedChannel();
    Session gameSession = new Session("sc-b-game", gameCh, Stage.GAME);
    Session gwSession = new Session("sc-b-gw", gwCh, Stage.GATEWAY);
    gameSession.account(account);
    gameSession.accountId(2002L);
    gameSession.characterId(3001);
    gwSession.account(account);
    gwSession.accountId(2002L);
    ctx.sessions().add(gameSession);
    ctx.sessions().add(gwSession);
    ctx.sessions().claimAccountOwnership(gameSession);
    try {
      byte[] ticketBody = extractSwitchClaimBody(ctx.loginFrames().allowSwitchChannel(gwSession).body());
      AtomicInteger hits = new AtomicInteger();
      var target =
          new Target<GameHandler>(
              "test.hotPath", Preparation.IMMEDIATE, (h, s, p) -> hits.incrementAndGet());
      Packet pkt = new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]);

      for (int i = 0; i < 100; i++) {
        check(
            gameHandler.dispatchTarget(gameSession, pkt, target, false),
            "Scenario B unbanned dispatch #" + i);
      }
      check(hits.get() == 100, "Scenario B all 100 unbanned packets executed");

      setAccountBanned(db, account, true);
      Thread.sleep(60L);
      boolean allowedAfterBan = gameHandler.dispatchTarget(gameSession, pkt, target, false);
      check(!allowedAfterBan, "Scenario B banned packet blocked after TTL");
      check(hits.get() == 100, "Scenario B action not executed after DB ban");
      check(gameSession.isRevoked() && !gameCh.isOpen(), "Scenario B game session revoked & closed");
      check(gwSession.isRevoked() && !gwCh.isOpen(), "Scenario B sibling gateway revoked & closed");
      Session late = new Session("sc-b-late", null, Stage.GAME);
      check(!ctx.loginFrames().claimSwitch(late, ticketBody), "Scenario B switch ticket invalidated");
    } finally {
      gameHandler.onDisconnect(gameSession);
      ctx.sessions().remove(gameSession);
      ctx.sessions().remove(gwSession);
      gameCh.finishAndReleaseAll();
      gwCh.finishAndReleaseAll();
      setAccountBanned(db, account, false);
      System.setProperty("jfzr.game.accountBanRecheckMs", "3000");
    }

    // Also verify missing authenticated account (accountId > 0 deleted from DB) is blocked at 0ms
    System.setProperty("jfzr.game.accountBanRecheckMs", "0");
    EmbeddedChannel delCh = new EmbeddedChannel();
    Session delSession = new Session("sc-b-deleted", delCh, Stage.GAME);
    delSession.account("DeletedAcct");
    delSession.accountId(2005L);
    delSession.characterId(3001);
    ctx.sessions().add(delSession);
    ctx.sessions().claimAccountOwnership(delSession);
    try {
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement("DELETE FROM account WHERE id = 2005")) {
        ps.executeUpdate();
      }
      check(
          ctx.accounts().checkBanState(2005L, "DeletedAcct") == AccountDao.AccountBanState.MISSING,
          "Scenario B checkBanState returns MISSING for deleted account");
      AtomicInteger delHits = new AtomicInteger();
      var target =
          new Target<GameHandler>(
              "test.deleted", Preparation.IMMEDIATE, (h, s, p) -> delHits.incrementAndGet());
      boolean allowed =
          gameHandler.dispatchTarget(
              delSession, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]), target, false);
      check(!allowed && delHits.get() == 0, "Scenario B deleted authenticated account blocked");
      check(delSession.isRevoked() && !delCh.isOpen(), "Scenario B deleted account session revoked");
    } finally {
      gameHandler.onDisconnect(delSession);
      ctx.sessions().remove(delSession);
      delCh.finishAndReleaseAll();
      System.setProperty("jfzr.game.accountBanRecheckMs", "3000");
    }
  }

  private static void testScenarioCFairPlayAccountLevelRevocation(
      GameContext ctx, Database db, GameHandler gameHandler, GatewayHandler gatewayHandler)
      throws Exception {
    String account = "FairPlayAcct";

    // C1: GameHandler.dispatchTarget hitting FairPlayBanStore.checkLiveSessionBan
    long banId1;
    try (Connection conn = db.open()) {
      banId1 = FairPlayBanStore.ban(conn, "ACCOUNT", account, 3600L, "sc_c1_game", "gm");
    }
    EmbeddedChannel c1GameCh = new EmbeddedChannel();
    EmbeddedChannel c1GwCh = new EmbeddedChannel();
    Session c1Game = new Session("sc-c1-game", c1GameCh, Stage.GAME);
    Session c1Gw = new Session("sc-c1-gw", c1GwCh, Stage.GATEWAY);
    c1Game.account(account);
    c1Game.accountId(2003L);
    c1Game.characterId(3003);
    c1Gw.account(account);
    c1Gw.accountId(2003L);
    ctx.sessions().add(c1Game);
    ctx.sessions().add(c1Gw);
    ctx.sessions().claimAccountOwnership(c1Game);
    try {
      // Seed ticket before ban check (temporarily unban? No, unban first to issue ticket, then re-ban!)
      try (Connection conn = db.open()) {
        FairPlayBanStore.unban(conn, banId1, "prep");
      }
      byte[] ticket = extractSwitchClaimBody(ctx.loginFrames().allowSwitchChannel(c1Gw).body());
      try (Connection conn = db.open()) {
        banId1 = FairPlayBanStore.ban(conn, "ACCOUNT", account, 3600L, "sc_c1_game", "gm");
      }
      AtomicInteger hits = new AtomicInteger();
      var target =
          new Target<GameHandler>(
              "test.fpGame", Preparation.IMMEDIATE, (h, s, p) -> hits.incrementAndGet());
      boolean allowed =
          gameHandler.dispatchTarget(
              c1Game, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]), target, false);
      check(!allowed && hits.get() == 0, "Scenario C1 FairPlay blocks GameHandler.dispatchTarget");
      check(c1Game.isRevoked() && !c1GameCh.isOpen(), "Scenario C1 game session revoked & closed");
      check(c1Gw.isRevoked() && !c1GwCh.isOpen(), "Scenario C1 sibling gateway revoked & closed");
      check(
          !ctx.loginFrames().claimSwitch(new Session("sc-c1-late", null, Stage.GAME), ticket),
          "Scenario C1 switch ticket revoked");
    } finally {
      gameHandler.onDisconnect(c1Game);
      ctx.sessions().remove(c1Game);
      ctx.sessions().remove(c1Gw);
      c1GameCh.finishAndReleaseAll();
      c1GwCh.finishAndReleaseAll();
      try (Connection conn = db.open()) {
        FairPlayBanStore.unban(conn, banId1, "cleanup");
      }
    }

    // C2: GatewayHandler.handlePacket hitting FairPlayBanStore.checkLiveSessionBan
    // Use CHARACTER ban on gwSession (resolveActiveAccount only checks account/ip with charId=0,
    // so checkLiveSessionBan catches character ban and triggers revokeBannedGatewaySession!)
    EmbeddedChannel c2GwCh = new EmbeddedChannel();
    EmbeddedChannel c2GameCh = new EmbeddedChannel();
    Session c2Gw = new Session("sc-c2-gw", c2GwCh, Stage.GATEWAY);
    Session c2Game = new Session("sc-c2-game", c2GameCh, Stage.GAME);
    c2Gw.account(account);
    c2Gw.accountId(2003L);
    c2Gw.characterId(3003);
    c2Game.account(account);
    c2Game.accountId(2003L);
    ctx.sessions().add(c2Gw);
    ctx.sessions().add(c2Game);
    ctx.sessions().claimAccountOwnership(c2Game);
    long banId2 = 0L;
    try {
      byte[] ticket = extractSwitchClaimBody(ctx.loginFrames().allowSwitchChannel(c2Gw).body());
      try (Connection conn = db.open()) {
        banId2 = FairPlayBanStore.ban(conn, "CHARACTER", "3003", 3600L, "sc_c2_gw_char", "gm");
      }
      gatewayHandler.onPacket(c2Gw, new Packet(32119, new byte[0]));
      check(c2Gw.isRevoked() && !c2GwCh.isOpen(), "Scenario C2 gateway session revoked & closed");
      check(c2Game.isRevoked() && !c2GameCh.isOpen(), "Scenario C2 sibling game session revoked & closed");
      check(
          !ctx.loginFrames().claimSwitch(new Session("sc-c2-late", null, Stage.GAME), ticket),
          "Scenario C2 switch ticket revoked");
    } finally {
      gatewayHandler.onDisconnect(c2Gw);
      gameHandler.onDisconnect(c2Game);
      ctx.sessions().remove(c2Gw);
      ctx.sessions().remove(c2Game);
      c2GwCh.finishAndReleaseAll();
      c2GameCh.finishAndReleaseAll();
      if (banId2 > 0L) {
        try (Connection conn = db.open()) {
          FairPlayBanStore.unban(conn, banId2, "cleanup");
        }
      }
    }

    // C3: RoleSelection.onSelectPlayer hitting rejectSuspendedCharacter (CHARACTER ban)
    EmbeddedChannel c3GameCh = new EmbeddedChannel();
    EmbeddedChannel c3GwCh = new EmbeddedChannel();
    Session c3Game = new Session("sc-c3-game", c3GameCh, Stage.GAME);
    Session c3Gw = new Session("sc-c3-gw", c3GwCh, Stage.GATEWAY);
    c3Game.account(account);
    c3Game.accountId(2003L);
    c3Gw.account(account);
    c3Gw.accountId(2003L);
    ctx.sessions().add(c3Game);
    ctx.sessions().add(c3Gw);
    ctx.sessions().claimAccountOwnership(c3Game);
    long banId3 = 0L;
    try {
      byte[] ticket = extractSwitchClaimBody(ctx.loginFrames().allowSwitchChannel(c3Gw).body());
      try (Connection conn = db.open()) {
        banId3 = FairPlayBanStore.ban(conn, "CHARACTER", "3003", 3600L, "sc_c3_select", "gm");
      }
      RoleSelection.onSelectPlayer(
          gameHandler, c3Game, new Packet(OpcodeCatalog.OP_SELECT_PLAYER, RoleListBuilder.wstr("FpHero")));
      check(c3Game.characterId() <= 0, "Scenario C3 banned character not selected");
      check(c3Game.isRevoked() && !c3GameCh.isOpen(), "Scenario C3 game session revoked & closed");
      check(c3Gw.isRevoked() && !c3GwCh.isOpen(), "Scenario C3 sibling gateway revoked & closed");
      check(
          !ctx.loginFrames().claimSwitch(new Session("sc-c3-late", null, Stage.GAME), ticket),
          "Scenario C3 switch ticket revoked");
    } finally {
      gameHandler.onDisconnect(c3Game);
      ctx.sessions().remove(c3Game);
      ctx.sessions().remove(c3Gw);
      c3GameCh.finishAndReleaseAll();
      c3GwCh.finishAndReleaseAll();
      if (banId3 > 0L) {
        try (Connection conn = db.open()) {
          FairPlayBanStore.unban(conn, banId3, "cleanup");
        }
      }
    }
  }

  private static void testScenarioDDbFailureFailClosedContract() throws Exception {
    Path dir = Files.createTempDirectory("live-ban-failclosed-");
    Path dbPath = dir.resolve("broken.db");
    Database brokenDb = new Database(dbPath.toString(), SoloBalance.VANILLA);
    GameContext brokenCtx = null;
    try {
      seedDatabase(brokenDb);
      brokenCtx = newGameContext(dir, dbPath, brokenDb);
      GameHandler gameHandler = new GameHandler(brokenCtx);

      // Corrupt schema by dropping account table
      try (Connection conn = brokenDb.open();
          Statement st = conn.createStatement()) {
        st.execute("PRAGMA foreign_keys = OFF");
        st.execute("DROP TABLE account");
      }

      // Fail-closed (default true) on GameHandler.dispatchTarget
      System.setProperty("jfzr.p9.banCheckFailClosed", "true");
      System.setProperty("jfzr.game.accountBanRecheckMs", "0");
      EmbeddedChannel chClosed = new EmbeddedChannel();
      Session sClosed = new Session("sc-d-closed", chClosed, Stage.GAME);
      sClosed.account("NormalAcct");
      sClosed.accountId(2004L);
      sClosed.characterId(3004);
      brokenCtx.sessions().add(sClosed);
      brokenCtx.sessions().claimAccountOwnership(sClosed);
      try {
        AtomicInteger hits = new AtomicInteger();
        var target =
            new Target<GameHandler>(
                "test.failClosed", Preparation.IMMEDIATE, (h, s, p) -> hits.incrementAndGet());
        boolean allowed =
            gameHandler.dispatchTarget(
                sClosed, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]), target, false);
        check(!allowed && hits.get() == 0, "Scenario D fail-closed blocks dispatch on DB error");
        check(sClosed.isRevoked() && !chClosed.isOpen(), "Scenario D fail-closed revokes & closes session");
      } finally {
        gameHandler.onDisconnect(sClosed);
        brokenCtx.sessions().remove(sClosed);
        chClosed.finishAndReleaseAll();
      }

      // Fail-closed (default true) on SessionGatewayRouter.rejectIfBanned
      EmbeddedChannel chRouterClosed = new EmbeddedChannel();
      Session sRouterClosed = new Session("sc-d-router-closed", chRouterClosed, Stage.GAME);
      sRouterClosed.account("NormalAcct");
      sRouterClosed.accountId(2004L);
      brokenCtx.sessions().add(sRouterClosed);
      try {
        boolean rejected = SessionGatewayRouter.rejectIfBanned(gameHandler, sRouterClosed, "testFailClosed");
        check(rejected, "Scenario D rejectIfBanned returns true on DB error (fail-closed)");
        check(
            sRouterClosed.isRevoked() && !chRouterClosed.isOpen(),
            "Scenario D rejectIfBanned revokes & closes session on DB error");
      } finally {
        brokenCtx.sessions().remove(sRouterClosed);
        chRouterClosed.finishAndReleaseAll();
      }

      // Fail-open (jfzr.p9.banCheckFailClosed=false) on GameHandler.dispatchTarget and rejectIfBanned
      System.setProperty("jfzr.p9.banCheckFailClosed", "false");
      EmbeddedChannel chOpen = new EmbeddedChannel();
      Session sOpen = new Session("sc-d-open", chOpen, Stage.GAME);
      sOpen.account("NormalAcct");
      sOpen.accountId(2004L);
      sOpen.characterId(3004);
      brokenCtx.sessions().add(sOpen);
      brokenCtx.sessions().claimAccountOwnership(sOpen);
      try {
        AtomicInteger hits = new AtomicInteger();
        var target =
            new Target<GameHandler>(
                "test.failOpen", Preparation.IMMEDIATE, (h, s, p) -> hits.incrementAndGet());
        boolean allowed =
            gameHandler.dispatchTarget(
                sOpen, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]), target, false);
        check(allowed && hits.get() == 1, "Scenario D fail-open allows dispatch on DB error");
        check(!sOpen.isRevoked() && chOpen.isOpen(), "Scenario D fail-open keeps session open");
        check(
            !SessionGatewayRouter.rejectIfBanned(gameHandler, sOpen, "testFailOpen"),
            "Scenario D rejectIfBanned returns false on DB error when fail-open");
      } finally {
        gameHandler.onDisconnect(sOpen);
        brokenCtx.sessions().remove(sOpen);
        chOpen.finishAndReleaseAll();
      }
    } finally {
      System.setProperty("jfzr.p9.banCheckFailClosed", "true");
      System.setProperty("jfzr.game.accountBanRecheckMs", "3000");
      if (brokenCtx != null) {
        brokenCtx.close();
      } else {
        brokenDb.close();
      }
      cleanupDb(dir, dbPath);
    }
  }

  private static void testScenarioENormalUnbannedPathsAndLookupBudget(
      GameContext ctx, Database db, GameHandler gameHandler) throws Exception {
    System.setProperty("jfzr.p9.liveBanRecheckMs", "30000");
    System.setProperty("jfzr.game.accountBanRecheckMs", "3000");
    String account = "NormalAcct";
    setAccountBanned(db, account, false);

    EmbeddedChannel gameCh = new EmbeddedChannel();
    Session gameSession = new Session("sc-e-game", gameCh, Stage.GAME);
    gameSession.account(account);
    gameSession.accountId(2004L);
    ctx.sessions().add(gameSession);
    ctx.sessions().claimAccountOwnership(gameSession);
    try {
      // 1) Normal gateway selection sync (D102 & F707)
      gameHandler.onPacket(gameSession, new Packet(OpcodeCatalog.OP_GATEWAY_SELECTION_F707, new byte[0]));
      check(!gameSession.isRevoked() && gameCh.isOpen(), "Scenario E F707 keeps normal session open");
      check(drainOutbound(gameCh) > 0, "Scenario E F707 emits channelList reply");

      gameHandler.onPacket(gameSession, new Packet(OpcodeCatalog.OP_GATEWAY_SELECTION_D102, new byte[0]));
      check(!gameSession.isRevoked() && gameCh.isOpen(), "Scenario E D102 keeps normal session open");
      check(drainOutbound(gameCh) > 0, "Scenario E D102 emits reset ack reply");

      // 2) Normal create, delete, restore, and select guards pass without revoking
      check(
          !SessionGatewayRouter.rejectIfBanned(gameHandler, gameSession, "sc-e-normal"),
          "Scenario E rejectIfBanned allows normal account");
      CharacterLifecycle.onCreatePlayer(
          gameHandler,
          gameSession,
          new Packet(OpcodeCatalog.OP_CREATE_PLAYER, RoleListBuilder.wstr("X")));
      check(!gameSession.isRevoked() && gameCh.isOpen(), "Scenario E create guard passes for normal account");
      check(drainOutbound(gameCh) > 0, "Scenario E create emits normal reply");

      CharacterLifecycle.onDeletePlayer(
          gameHandler,
          gameSession,
          new Packet(OpcodeCatalog.OP_DELETE_PLAYER, RoleListBuilder.wstr("NonExistentChar")));
      check(!gameSession.isRevoked() && gameCh.isOpen(), "Scenario E delete guard passes for normal account");
      check(drainOutbound(gameCh) > 0, "Scenario E delete emits normal reply");

      CharacterLifecycle.onRestorePlayer(
          gameHandler,
          gameSession,
          new Packet(OpcodeCatalog.OP_RESTORE_PLAYER, RoleListBuilder.wstr("NonExistentChar")));
      check(!gameSession.isRevoked() && gameCh.isOpen(), "Scenario E restore guard passes for normal account");
      check(drainOutbound(gameCh) > 0, "Scenario E restore emits normal reply");

      RoleSelection.onSelectPlayer(
          gameHandler,
          gameSession,
          new Packet(OpcodeCatalog.OP_SELECT_PLAYER, RoleListBuilder.wstr("NormDel")));
      check(!gameSession.isRevoked() && gameCh.isOpen(), "Scenario E select guard passes for normal account");
      drainOutbound(gameCh);

      // 3) 1000 dispatches trigger exactly 1 FairPlay liveBanRecheckDbLookups
      gameSession.characterId(3004);
      AtomicInteger hits = new AtomicInteger();
      var target =
          new Target<GameHandler>(
              "test.normal1000", Preparation.IMMEDIATE, (h, s, p) -> hits.incrementAndGet());
      Packet ping = new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]);
      FairPlayBanStore.clearSessionRecheck(gameSession);
      long lookupsBefore = FairPlayBanStore.liveBanRecheckDbLookups();
      for (int i = 0; i < 1000; i++) {
        check(
            gameHandler.dispatchTarget(gameSession, ping, target, false),
            "Scenario E normal dispatch #" + i);
      }
      long lookupsAfter = FairPlayBanStore.liveBanRecheckDbLookups();
      check(hits.get() == 1000, "Scenario E all 1000 packets dispatched");
      check(
          lookupsAfter - lookupsBefore == 1L,
          "Scenario E 1000 packets trigger exactly 1 FairPlay DB lookup (got "
              + (lookupsAfter - lookupsBefore)
              + ")");
    } finally {
      gameHandler.onDisconnect(gameSession);
      ctx.sessions().remove(gameSession);
      gameCh.finishAndReleaseAll();
    }
  }

  private static void setAccountBanned(Database db, String login, boolean banned) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("UPDATE account SET banned = ? WHERE LOWER(login) = LOWER(?)")) {
      ps.setInt(1, banned ? 1 : 0);
      ps.setString(2, login);
      ps.executeUpdate();
    }
  }

  private static byte[] extractSwitchClaimBody(byte[] allowBody) {
    PacketReader reader = new PacketReader(allowBody);
    reader.u32(); // Result
    reader.u32(); // ServerIp
    reader.u16(); // ServerPort
    long key = reader.u64(); // AccountKey
    return new PacketWriter().u64(key).toByteArray();
  }

  private static int drainOutbound(EmbeddedChannel ch) {
    int count = 0;
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
      count++;
    }
    return count;
  }

  private static void cleanupDb(Path dir, Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dir);
  }
}
