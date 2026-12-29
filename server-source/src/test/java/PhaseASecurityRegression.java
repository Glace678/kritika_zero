// 【模块职责】验证 Phase A 安全修复、防刷漏洞、GM 鉴权与 SQLi 拦截。
// 【上游入口与下游输出】独立 main 使用临时 SQLite 库验证网关、经济、铭刻、觉醒、作弊开关与控制台。
// 【线程模型与不变量】所有测试在隔离临时目录执行，绝不读取或修改真实存档数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增安全修复时补充正反两例并保持临时库清理完整。

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.AdminDbConsole;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.AccountRegistry;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class PhaseASecurityRegression {
  private static int assertions;

  private PhaseASecurityRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Phase A security check failed: " + label);
    }
  }

  private static void expectThrows(ThrowingRunnable action, String label) {
    boolean threw = false;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      threw = true;
    } catch (Exception unexpected) {
      throw new AssertionError("Unexpected exception for " + label, unexpected);
    }
    check(threw, label);
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("phase-a-security-");
    Path dbPath = dir.resolve("sec.db");
    try (Database db = new Database(dbPath.toString())) {
      seedSchema(db);
      testGatewayAuthAndCollisions(db);
      testCashShopAndLucky(db);
      testImprintingAndAwakening(db);
      testCombatCheatFlags(db);
      testAdminDbConsoleSqli(db);
      testAccountSessionExclusivity(dir);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir.resolve("exclusivity.db"));
      Files.deleteIfExists(dir.resolve("exclusivity.db-wal"));
      Files.deleteIfExists(dir.resolve("exclusivity.db-shm"));
      Files.deleteIfExists(dir);
    }
    System.out.println("PHASE_A_SECURITY_REGRESSION PASS assertions=" + assertions);
  }

  private static void seedSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account(id INTEGER PRIMARY KEY AUTOINCREMENT, login TEXT UNIQUE NOT NULL,"
              + " password_hash TEXT NOT NULL, publisher TEXT DEFAULT 'tencent',"
              + " banned INTEGER NOT NULL DEFAULT 0, cash_point INTEGER NOT NULL DEFAULT 0,"
              + " bound_cash_point INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
              + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 0,"
              + " delete_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
              + " item_id TEXT NOT NULL, tab INTEGER NOT NULL DEFAULT 3,"
              + " slot_index INTEGER NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
              + " equipped INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER,"
              + " price_point INTEGER NOT NULL, discount_price INTEGER DEFAULT 0,"
              + " on_shelf INTEGER NOT NULL DEFAULT 1, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
              + " is_gold_usable INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
              + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
      st.execute("CREATE TABLE p12_lucky_config(round_id INTEGER PRIMARY KEY,"
          + " min_number INTEGER, max_number INTEGER, draw_cost_gold INTEGER, active INTEGER)");
      st.execute("CREATE TABLE p12_gm_privilege(account_login TEXT PRIMARY KEY, gm_level INTEGER)");
    }
  }

  private static void testGatewayAuthAndCollisions(Database db) throws Exception {
    System.clearProperty(GatewayHandler.ALLOW_TEST_AUTO_CREATE_PROP);
    check(GatewayHandler.authenticateOrCreateAccount(db, "ghost_user", "secret123") == -1L,
        "unknown account rejected by default");
    check(GatewayHandler.authenticateOrCreateAccount(db, "ghost_user", "") == -1L,
        "empty password rejected");
    String emptySha = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(login,password_hash,cash_point) VALUES('legacy_empty','" + emptySha + "',500)");
      st.execute("INSERT INTO account(login,password_hash,cash_point) VALUES('alice','"
          + GatewayHandler.hashSaltedPassword("StrongPass1!") + "',500)");
    }
    check(GatewayHandler.authenticateOrCreateAccount(db, "legacy_empty", "anything") == -1L,
        "legacy unsalted empty hash rejected");
    check(GatewayHandler.authenticateOrCreateAccount(db, "alice", "") == -1L,
        "existing account empty password rejected");
    check(GatewayHandler.authenticateOrCreateAccount(db, "alice", "wrongpass") == -1L,
        "existing account wrong password rejected");
    long aliceId = GatewayHandler.authenticateOrCreateAccount(db, "alice", "StrongPass1!");
    check(aliceId > 0L, "valid salted password returns DB auto-increment ID");
    System.setProperty("jfzr.launcher.enabled", "true");
    try {
      check(!LauncherApi.acceptNativeLogon("alice", "", false), "launcher rejects empty key");
    } finally {
      System.clearProperty("jfzr.launcher.enabled");
    }
    verifyMod64MCollisionFixed(db);
  }

  private static void verifyMod64MCollisionFixed(Database db) {
    System.setProperty(GatewayHandler.ALLOW_TEST_AUTO_CREATE_PROP, "true");
    try {
      check(GatewayHandler.authenticateOrCreateAccount(db, "shortpw", "123") == -1L,
          "auto-create rejects short password");
      long id1 = GatewayHandler.authenticateOrCreateAccount(db, "acc_001", "PassWordA1");
      long id2 = GatewayHandler.authenticateOrCreateAccount(db, "acc_O01", "PassWordB1");
      long id3 = GatewayHandler.authenticateOrCreateAccount(db, "acc_n01", "PassWordC1");
      check(id1 > 0L && id2 > 0L && id3 > 0L, "three colliding names created with opt-in");
      check(id1 != id2 && id2 != id3 && id1 != id3, "DB auto-increment IDs never collide mod 64M");
      check(!GatewayHandler.accountDigest("acc_001").equals(GatewayHandler.accountDigest("acc_O01")),
          "SHA-256 digests differ for old mod-64M collision pair");
    } finally {
      System.clearProperty(GatewayHandler.ALLOW_TEST_AUTO_CREATE_PROP);
    }
  }

  private static void testCashShopAndLucky(Database db) throws Exception {
    long aliceId = GatewayHandler.lookupExistingAccountId(db, "alice");
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_character(id,account_id,name,level,gold) VALUES(101," + aliceId + ",'Alice',60,1000)");
    }
    P12WaveStateDao dao = new P12WaveStateDao(db);
    Session alice = new Session("sec-alice", null, null);
    alice.account("alice");
    alice.accountId(aliceId);
    alice.characterId(101);
    int[] blockedOps = {
      P12EconomyService.OP_CASHSHOP_CHARGE_CASH,
      P12EconomyService.OP_CASHSHOP_USE_COUPON,
      P12EconomyService.OP_CASHSHOP_EXPAND_SOUL,
      P12EconomyService.OP_CASHSHOP_BUY_CUSTOM,
      P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS,
      P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT,
      P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS,
      P12EconomyService.OP_CASHSHOP_VIP_BOOST,
      P12EconomyService.OP_CASHSHOP_PERIOD_PKG,
      P12EconomyService.OP_CASHSHOP_BANK_EXPAND,
      P12EconomyService.OP_CASHSHOP_PLANT_SLOT,
      P12EconomyService.OP_CASHSHOP_MULTI_PET
    };
    for (int op : blockedOps) {
      Map<String, Object> out = new LinkedHashMap<>();
      byte[] payload = op == P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS
          ? new PacketWriter().u32(99).toByteArray() : new byte[0];
      P12EconomyService.handleWave2(dao, 101, alice, "CashShopSystem", new Packet(op, payload), out);
      Object res = out.get("Result");
      boolean rejected = Integer.valueOf(1).equals(res) || "PAYMENT_REQUIRED".equals(res);
      check(rejected, "unconfigured/free CashShop rejected op=0x" + Integer.toHexString(op));
    }
    check(dao.countTableRows("p12_cashshop_entitlement", 101) == 0, "zero free entitlements granted");
    verifyConfiguredCashShopAndLucky(db, dao, alice, aliceId);
  }

  private static void verifyConfiguredCashShopAndLucky(
      Database db, P12WaveStateDao dao, Session alice, long aliceId) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO cash_product(product_id,oid_product,price_point,on_shelf,is_cash_usable)"
          + " VALUES('entitlement_4977',701,300,1,1)");
    }
    Map<String, Object> okOut = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao, 101, alice, "CashShopSystem", new Packet(P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]), okOut);
    check(Integer.valueOf(0).equals(okOut.get("Result")), "configured VIP boost deducted & succeeded");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=" + aliceId) == 200, "cash reduced 500->200");
    Map<String, Object> poorOut = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao, 101, alice, "CashShopSystem", new Packet(P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]), poorOut);
    check(Integer.valueOf(1).equals(poorOut.get("Result")), "insufficient cash rejected");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=" + aliceId) == 200, "cash unchanged on reject");
    verifyLuckyAndBettingRules(db, dao, alice);
  }

  private static void verifyLuckyAndBettingRules(Database db, P12WaveStateDao dao, Session alice)
      throws Exception {
    Map<String, Object> betOut = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao, 101, alice, "BettingSystem",
        new Packet(P12EconomyService.OP_BETTING_REQUEST, new PacketWriter().u32(1).u32(50).toByteArray()), betOut);
    check(Integer.valueOf(1).equals(betOut.get("Result")), "betting rejected without stockSync gold deduction");
    Map<String, Object> luckyReject = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao, 101, alice, "LuckyNumbersSystem",
        new Packet(P12EconomyService.OP_LUCKY_DRAW, new byte[0]), luckyReject);
    check(Integer.valueOf(1).equals(luckyReject.get("Result")), "unconfigured lucky draw rejected");
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO p12_lucky_config(round_id,min_number,max_number,draw_cost_gold,active)"
          + " VALUES(1,1,10,100,1)");
    }
    Map<String, Object> badNum = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao, 101, alice, "LuckyNumbersSystem",
        new Packet(P12EconomyService.OP_LUCKY_CHANGE_NUMBER, new PacketWriter().u32(99).toByteArray()), badNum);
    check(Integer.valueOf(1).equals(badNum.get("Result")), "out-of-range lucky number rejected");
    Map<String, Object> drawOk = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao, 101, alice, "LuckyNumbersSystem",
        new Packet(P12EconomyService.OP_LUCKY_DRAW, new byte[0]), drawOk);
    check(drawOk.get("Number") instanceof Long, "configured lucky draw succeeded with RNG number");
    check(queryInt(db, "SELECT gold FROM game_character WHERE id=101") == 900, "lucky draw deducted 100 gold");
  }

  private static void testImprintingAndAwakening(Database db) throws Exception {
    expectThrows(() -> Phase8GameplayRouter.equipImprinting(db, 101, 0, "Fake_Imp", 20),
        "unowned imprinting equip rejected");
    expectThrows(() -> Phase8GameplayRouter.disassembleImprinting(db, 101, "Fake_Imp", 0, 5),
        "unowned imprinting disassembly blocked (no coin mint)");
    expectThrows(() -> Phase8GameplayRouter.composeImprinting(db, 101, "Imp_A", 0, 1),
        "free compose rejected without coins");
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO character_inventory(character_id,item_id,tab,slot_index,stack_count,equipped,enhance_level)"
          + " VALUES(101,'Imp_A',3,0,4,0,0)");
    }
    expectThrows(() -> Phase8GameplayRouter.equipImprinting(db, 101, 0, "Imp_A", 5),
        "forged imprinting grade rejected");
    expectThrows(() -> Phase8GameplayRouter.equipImprinting(db, 101, 99, "Imp_A", 0),
        "invalid imprinting slotType rejected");
    check(Phase8GameplayRouter.equipImprinting(db, 101, 0, "Imp_A", 0) == 0,
        "valid owned imprinting equipped");
    int afterDisasm = Phase8GameplayRouter.disassembleImprinting(db, 101, "Imp_A", 0, 2);
    check(afterDisasm == 2, "disassembly consumed 2 owned items and granted 2 coins");
    check(queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=101 AND item_id='Imp_A' AND enhance_level=0") == 2,
        "inventory stack decremented 4->2");
    Phase8GameplayRouter.updateImprintingCoins(db, 101, 18);
    int afterCompose = Phase8GameplayRouter.composeImprinting(db, 101, "Imp_A", 1, 1);
    check(afterCompose == 0, "compose deducted 20 coins and 2x grade-0 materials");
    check(queryInt(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=101 AND item_id='Imp_A' AND enhance_level=1") == 1,
        "compose granted 1x grade-1 imprinting");
    expectThrows(() -> Phase8GameplayRouter.updateImprintingCoins(db, 101, -1),
        "negative coin delta rejected when balance insufficient");
    verifyAwakeningBounds();
  }

  private static void verifyAwakeningBounds() {
    Phase8GameplayRouter.setServerAwakeningGauge(101, 200L);
    expectThrows(() -> Phase8GameplayRouter.validateAndConsumeAwakeningGauge(101, true, 1000L, 0L, 200L, 1000L),
        "premature awakening activation rejected");
    expectThrows(() -> Phase8GameplayRouter.validateAndConsumeAwakeningGauge(101, false, 1000L, 0L, 999L, 1000L),
        "forged higher awakening gauge rejected");
    expectThrows(() -> Phase8GameplayRouter.validateAndConsumeAwakeningGauge(101, false, 1000L, 0L, 100L, 5000L),
        "forged awakening maxPoint rejected");
    expectThrows(() -> Phase8GameplayRouter.validateAndConsumeAwakeningGauge(101, false, 1000L, 9L, 100L, 1000L),
        "invalid awakening gaugeIndex rejected");
    Phase8GameplayRouter.setServerAwakeningGauge(101, 1000L);
    long remaining = Phase8GameplayRouter.validateAndConsumeAwakeningGauge(101, true, 1000L, 0L, 1000L, 1000L);
    check(remaining == 0L && Phase8GameplayRouter.serverAwakeningGauge(101) == 0L,
        "valid full awakening activation consumes gauge to 0");
  }

  private static void testCombatCheatFlags(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    Session normal = new Session("sec-normal", null, null);
    normal.account("alice");
    normal.characterId(101);
    for (int op : new int[] {
        P12CombatStageService.OP_SET_SKILL_INFINITE, P12CombatStageService.OP_IGNORE_COOLDOWN}) {
      Map<String, Object> out = new LinkedHashMap<>();
      P12CombatStageService.handleWave1(dao, 101, normal, "ActionSystem", new Packet(op, new byte[] {1}), out);
      check(Integer.valueOf(1).equals(out.get("Result")), "unprivileged cheat flag rejected op=0x" + Integer.toHexString(op));
    }
    check("".equals(dao.getPreference(101, "skill_infinite_mode", "")), "skill_infinite_mode not persisted");
    check("".equals(dao.loadProgressionValue(101, "ignore_cooldown", "")), "ignore_cooldown not persisted");
    System.setProperty(P12CombatStageService.GM_ACCOUNTS_PROP, "gm_tester");
    try {
      Session gm = new Session("sec-gm", null, null);
      gm.account("gm_tester");
      gm.characterId(101);
      Map<String, Object> gmOut = new LinkedHashMap<>();
      P12CombatStageService.handleWave1(
          dao, 101, gm, "ActionSystem", new Packet(P12CombatStageService.OP_SET_SKILL_INFINITE, new byte[] {1}), gmOut);
      check("true".equals(dao.getPreference(101, "skill_infinite_mode", "")), "allowlisted GM can toggle flag");
    } finally {
      System.clearProperty(P12CombatStageService.GM_ACCOUNTS_PROP);
    }
  }

  private static void testAdminDbConsoleSqli(Database db) throws Exception {
    String[] attacks = {
      "SELECT * FROM account; DROP TABLE account;--",
      "SELECT * FROM account UNION SELECT 1,'x','y','z',0,0,0 FROM account",
      "DELETE FROM account WHERE id=1",
      "INSERT INTO account(login,password_hash) VALUES('evil','hash')",
      "UPDATE account SET cash_point=999999 WHERE login='alice'",
      "SELECT * FROM sqlite_master",
      "SELECT * FROM account WHERE login = 'alice' OR '1'='1'",
      "SELECT id, bogus_col FROM account"
    };
    for (String attack : attacks) {
      String reply = AdminDbConsole.execute(db, attack);
      check(reply.startsWith("REJECT"), "SQLi/write blocked: " + attack);
    }
    String ok = AdminDbConsole.execute(db, "SELECT id, login FROM account WHERE login = 'alice' LIMIT 5");
    check(ok.contains("login=alice") && ok.contains("OK rows=1"), "safe parameterized SELECT succeeded");
    check(queryInt(db, "SELECT COUNT(*) FROM account") >= 1, "account table intact after SQLi attempts");
  }

  private static void testAccountSessionExclusivity(Path dir) throws Exception {
    verifySessionManagerOwnership();
    verifyAccountRegistrySingleTicketEviction();
    verifyDisplacedDisconnectIsolation(dir);
  }

  private static void verifySessionManagerOwnership() {
    SessionManager sessions = new SessionManager();
    Session oldSess = new Session("old-game-1", null, Stage.GAME);
    oldSess.account("alice");
    Session newSess = new Session("new-game-2", null, Stage.GAME);
    newSess.account("alice");

    check(sessions.claimAccountOwnership(oldSess) == null, "first game ownership claim returns null");
    check(sessions.isActiveAccountOwner(oldSess), "oldSess owns account initially");
    check(sessions.claimAccountOwnership(newSess) == oldSess, "second game ownership claim returns oldSess");
    check(sessions.isActiveAccountOwner(newSess), "newSess is active account owner after takeover");
    check(!sessions.isActiveAccountOwner(oldSess), "oldSess lost account ownership after takeover");
    check(!sessions.releaseAccountOwnership(oldSess), "releasing displaced oldSess returns false");
    check(sessions.isActiveAccountOwner(newSess), "releasing oldSess does not affect newSess ownership");
    check(sessions.releaseAccountOwnership(newSess), "releasing active newSess returns true");
    check(!sessions.isActiveAccountOwner(newSess), "newSess no longer owns account after release");
  }

  private static void verifyAccountRegistrySingleTicketEviction() {
    AccountRegistry registry = new AccountRegistry();
    String token1 = registry.issue("Local", "alice");
    String token2 = registry.issue("Local", "alice");
    check(!registry.claim("Local", "alice", token1), "older pending ticket evicted for same account");
    check(registry.claim("Local", "alice", token2), "latest pending ticket can be claimed once");
    check(!registry.claim("Local", "alice", token2), "latest pending ticket cannot be claimed twice");
  }

  private static void verifyDisplacedDisconnectIsolation(Path dir) throws Exception {
    Path dbPath = dir.resolve("exclusivity.db");
    Path resDir = Files.isDirectory(Path.of("resource-minimal"))
        ? Path.of("resource-minimal")
        : Path.of("../resource-minimal");
    ServerConfig base = ServerConfig.load();
    ServerConfig config =
        new ServerConfig(
            base.bindAddress(), base.worldStatusPort(), base.gatewayPort(), base.gamePort(),
            dbPath.toString(), resDir.toAbsolutePath().toString(), base.frameMode(), base.frameDumpLimit(),
            base.worldName(), base.worldStatusText(), base.advertiseHost(), base.logLevel(),
            base.worldStatusReplyEnabled(), base.worldStatusReplyOp(), base.handshakeReplyEnabled(),
            base.loginBatchReplayEnabled(), base.loginBatchReplyIndices(), base.autoAdvanceEnabled(),
            base.autoAdvanceSec(), base.roleListFrom(), base.roleListTo(), base.keepAliveSec(),
            base.keepAliveEnabled(), base.worldStatusPushHex(), base.soloBalance());
    try (Database gameDb = new Database(dbPath.toString(), config.soloBalance())) {
      gameDb.applySchema();
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(config, gameDb)) {
        GameHandler handler = new GameHandler(ctx);
        Field partyField = GameHandler.class.getDeclaredField("partyService");
        partyField.setAccessible(true);
        PartyRuntimeService partyService = (PartyRuntimeService) partyField.get(handler);
        verifyDisconnectFlow(ctx, handler, partyService);
      }
    }
  }

  private static void verifyDisconnectFlow(
      GameContext ctx, GameHandler handler, PartyRuntimeService partyService) throws Exception {
    long accId = ctx.accounts().findOrCreate("alice", "").id();
    int charId = Math.toIntExact(ctx.characters().create(accId, 0, "Alice", 1).id());
    EmbeddedChannel oldCh = new EmbeddedChannel();
    EmbeddedChannel newCh = new EmbeddedChannel();
    try {
      Session oldSess = new Session("disc-old", oldCh, Stage.GAME);
      oldSess.account("alice");
      oldSess.accountId(accId);
      oldSess.characterId(charId);
      oldSess.currentStage("TownA");
      oldSess.villageEntry(true);

      Session newSess = new Session("disc-new", newCh, Stage.GAME);
      newSess.account("alice");
      newSess.accountId(accId);
      newSess.characterId(charId);
      newSess.currentStage("TownB");
      newSess.villageEntry(true);

      try (Connection conn = ctx.database().open();
          Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
            + " _parent_table TEXT, _parent_row_id TEXT, _ordinal INTEGER)");
        st.execute("INSERT INTO character_progress(character_id, current_village) VALUES(" + charId + ", 'TownB')");
      }
      ctx.sessions().add(oldSess);
      ctx.sessions().add(newSess);
      check(ctx.sessions().claimAccountOwnership(oldSess) == null, "oldSess claims ownership first");
      check(ctx.sessions().claimAccountOwnership(newSess) == oldSess, "newSess displaces oldSess");
      oldSess.revoke();

      partyService.createParty(newSess, "ExclusivityParty", "TownB", 0, "", 0, 4, "", true);
      check(partyService.memberIdsOf(charId).contains(charId), "newSess joined party before oldSess disconnect");

      String villageSql = "SELECT current_village FROM character_progress WHERE character_id=" + charId;
      handler.onDisconnect(oldSess);
      check("TownB".equals(queryString(ctx.database(), villageSql)),
          "displaced oldSess disconnect does not overwrite current_village with TownA");
      check(partyService.memberIdsOf(charId).contains(charId),
          "displaced oldSess disconnect does not kick newSess from party");
      check(ctx.sessions().isActiveAccountOwner(newSess),
          "newSess retains ownership after displaced oldSess disconnect");

      newSess.currentStage("TownC");
      newSess.villageEntry(true);
      handler.onDisconnect(newSess);
      check("TownC".equals(queryString(ctx.database(), villageSql)),
          "active newSess disconnect persists current_village TownC");
      check(!partyService.memberIdsOf(charId).contains(charId),
          "active newSess disconnect removes party membership");
      check(!ctx.sessions().isActiveAccountOwner(newSess),
          "active newSess releases ownership on disconnect");
    } finally {
      oldCh.finishAndReleaseAll();
      newCh.finishAndReleaseAll();
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      return rows.next() ? rows.getString(1) : "";
    }
  }

  private static int queryInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      return rows.next() ? rows.getInt(1) : 0;
    }
  }
}
