// 【模块职责】验证 Phase A 安全修复、防刷漏洞、GM 鉴权与 SQLi 拦截。
// 【上游入口与下游输出】独立 main 使用临时 SQLite 库验证网关、经济、铭刻、觉醒、作弊开关与控制台。
// 【线程模型与不变量】所有测试在隔离临时目录执行，绝不读取或修改真实存档数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增安全修复时补充正反两例并保持临时库清理完整。

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.DirectPurchaseMigration;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.AdminDbConsole;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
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
      testUnselectedCharacterGate(dir);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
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

  private static int queryInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      return rows.next() ? rows.getInt(1) : 0;
    }
  }

  private static void testUnselectedCharacterGate(Path dir) throws Exception {
    String prevFallback = System.getProperty("jfzr.replay.legacyFallback");
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path gateDbPath = dir.resolve("gate.db");
    ServerConfig config = new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331, gateDbPath.toString(), dir.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", SoloBalance.VANILLA);
    Database gateDb = new Database(config.databasePath(), SoloBalance.VANILLA);
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    try {
      seedGateDb(gateDb);
      Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, gateDb);
      GameHandler handler = new GameHandler(ctx);
      verifyUnselectedBlockedAndAllowed(handler, channel);
      verifyMissingAndValidCharacterStageOps(ctx, handler, channel);
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        gateDb.close();
      }
      Files.deleteIfExists(gateDbPath);
      Files.deleteIfExists(Path.of(gateDbPath + "-wal"));
      Files.deleteIfExists(Path.of(gateDbPath + "-shm"));
      if (prevFallback == null) {
        System.clearProperty("jfzr.replay.legacyFallback");
      } else {
        System.setProperty("jfzr.replay.legacyFallback", prevFallback);
      }
    }
  }

  private static void verifyUnselectedBlockedAndAllowed(GameHandler handler, EmbeddedChannel channel) {
    Session lobby = new Session("sec-lobby", channel, Stage.GAME);
    lobby.account("alice");
    lobby.accountId(1L);
    for (int op : new int[] {26606, 37951, 43422, 0x082F, 2408}) {
      handler.onPacket(lobby, new Packet(op, new byte[0]));
    }
    List<Integer> blockedOps = drainOpcodes(channel);
    check(!lobby.villageEntry() && lobby.currentStage() == null && lobby.entrySector() == null,
        "unselected session stage fields remain untouched");
    check(!lobby.enter151Pending() && lobby.combatSector() == null,
        "unselected session enter151Pending and combatSector remain untouched");
    check(!blockedOps.contains(42021) && !blockedOps.contains(11111) && blockedOps.isEmpty(),
        "unselected session receives no 0xA425/0x2B67 or game frames: " + blockedOps);

    handler.onPacket(lobby, new Packet(58300, new byte[0]));
    check(!drainOpcodes(channel).isEmpty(), "unselected OP_LIST_PLAYERS allowed");
    handler.onPacket(lobby, new Packet(43611, new byte[0]));
    check(drainOpcodes(channel).contains(60229), "unselected OP_REQUEST_SERVER_TIME allowed");
    handler.onPacket(lobby, new Packet(30099, new byte[0]));
    check(drainOpcodes(channel).contains(46965), "unselected OP_CASH_PRODUCT_LIST allowed");
    handler.onPacket(lobby, new Packet(0x80EA, signedEmptyEnvelope(0x80EA)));
    check(!drainOpcodes(channel).isEmpty(), "unselected gateway.settings 0x80EA allowed");
  }

  private static void verifyMissingAndValidCharacterStageOps(
      GameContext ctx, GameHandler handler, EmbeddedChannel channel) {
    Session stale = new Session("sec-stale", channel, Stage.GAME);
    stale.account("alice");
    stale.accountId(1L);
    stale.characterId(999999);
    handler.onPacket(stale, new Packet(26606, new byte[0]));
    handler.onPacket(stale, new Packet(37951, new byte[0]));
    List<Integer> staleOps = drainOpcodes(channel);
    check(!stale.villageEntry() && stale.currentStage() == null && stale.entrySector() == null
            && !stale.enter151Pending() && stale.combatSector() == null,
        "missing DB character early-returns without mutating session");
    check(!staleOps.contains(42021) && !staleOps.contains(11111),
        "missing DB character emits no 0xA425/0x2B67: " + staleOps);

    Session valid = new Session("sec-valid", channel, Stage.GAME);
    valid.account("alice");
    valid.accountId(1L);
    var role = ctx.characters().findById(1L);
    check(role != null, "seeded character exists for stage gate regression");
    valid.selectCharacter(role);
    handler.onPacket(valid, new Packet(26606, new byte[0]));
    List<Integer> enterOps = drainOpcodes(channel);
    check(valid.villageEntry() && "Ep01Village01".equals(valid.currentStage())
            && "Sector01".equals(valid.entrySector()) && enterOps.contains(42021),
        "valid character OP_STAGE_ENTER enters village and emits 0xA425: " + enterOps);
    handler.onPacket(valid, new Packet(37951, new byte[0]));
    List<Integer> returnOps = drainOpcodes(channel);
    check(valid.villageEntry() && "Ep01Village01".equals(valid.currentStage())
            && "Sector01".equals(valid.combatSector()) && returnOps.contains(11111),
        "valid character OP_RETURN_VILLAGE returns to village and emits 0x2B67: " + returnOps);
  }

  private static void seedGateDb(Database db) throws Exception {
    db.applySchema();
    DirectPurchaseMigration.apply(db);
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
      for (String col : List.of("revive_stone INTEGER NOT NULL DEFAULT 0",
          "revive_stone_daily INTEGER NOT NULL DEFAULT 0", "revive_daily_date TEXT",
          "revive_stone_pccafe INTEGER NOT NULL DEFAULT 0", "daily_time TEXT")) {
        s.execute("ALTER TABLE game_character ADD COLUMN " + col);
      }
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
          + " StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT,"
          + " ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT,"
          + " MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT,"
          + " EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
          + " _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS account_login_profile(account_id INTEGER PRIMARY KEY)");
      s.execute("CREATE TABLE IF NOT EXISTS account_dye_point(account_id INTEGER PRIMARY KEY, points INTEGER DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS account_protocol_option(account_id INTEGER PRIMARY KEY,"
          + " json_value TEXT NOT NULL, input_command_reset INTEGER NOT NULL DEFAULT 0, source TEXT, updated_at TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS account_secondary_password_state(account_id INTEGER PRIMARY KEY,"
          + " is_configured INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS input_command_default(ordinal INTEGER PRIMARY KEY,"
          + " binding_id TEXT NOT NULL, key_name TEXT NOT NULL, command_name TEXT NOT NULL,"
          + " key_state TEXT NOT NULL, active_state TEXT NOT NULL, with_key TEXT NOT NULL,"
          + " enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)");
      s.execute("INSERT OR IGNORE INTO input_command_default VALUES(0,'MOVE_UP','W','MOVE_UP','DOWN','ALL','',1,'test')");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT,"
          + " difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + " character_id INTEGER, origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS login_protocol_config(key TEXT PRIMARY KEY, value TEXT NOT NULL, evidence TEXT NOT NULL)");
      s.execute("INSERT OR IGNORE INTO login_protocol_config VALUES('default.channel.id','local-game','test'),"
          + "('world.id','local-world','test'),('payments.url','','test'),('portal.id','','test'),"
          + "('gateway.channel.id','local-login','test'),('period.event.elapsed.day','0','test')");
      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','Ep01Village01')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'Ep01Village01','VILLAGE','Sector01','(1,2)','(0,0,4,4)',"
          + "'0','0','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector01','(1,0,2)','village1','false')");
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'alice','x',50,25)");
      s.execute("INSERT OR IGNORE INTO account_login_profile(account_id) VALUES(1)");
      s.execute("INSERT OR IGNORE INTO account_dye_point VALUES(1,12)");
      s.execute("INSERT OR IGNORE INTO account_protocol_option(account_id,json_value,input_command_reset,source)"
          + " VALUES(1,'{\"OP\":[]}',0,'test')");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
          + " VALUES(1,1,0,'HeroA',1,1,0,100)");
      s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village)"
          + " VALUES(1,1,'Ep01Village01')");
    }
  }

  private static byte[] signedEmptyEnvelope(int opcode) {
    int total = FrameCodec.HEADER_LEN + 3;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    for (int b : new int[] {total & 0xFF, (total >>> 8) & 0xFF, stream & 0xFF, (stream >>> 8) & 0xFF,
        opcode & 0xFF, (opcode >>> 8) & 0xFF, 0}) {
      int value = ((crc >>> 8) ^ b) << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      crc = ((crc << 8) & 0xFFFF) ^ value;
    }
    return new byte[] {0, (byte) ((crc >>> 8) & 0xFF), (byte) (crc & 0xFF)};
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        for (int off = 0; off + 6 <= bytes.length; ) {
          int len = (bytes[off] & 255) | ((bytes[off + 1] & 255) << 8);
          if (len < 6 || len > bytes.length - off) {
            break;
          }
          opcodes.add((bytes[off + 4] & 255) | ((bytes[off + 5] & 255) << 8));
          off += len;
        }
      } finally {
        buf.release();
      }
    }
    return opcodes;
  }
}
