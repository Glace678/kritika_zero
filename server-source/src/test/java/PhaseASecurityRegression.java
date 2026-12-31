// 【模块职责】验证 Phase A 安全修复、防刷漏洞、GM 鉴权与 SQLi 拦截。
// 【上游入口与下游输出】独立 main 使用临时 SQLite 库验证网关、经济、铭刻、觉醒、作弊开关与控制台。
// 【线程模型与不变量】所有测试在隔离临时目录执行，绝不读取或修改真实存档数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增安全修复时补充正反两例并保持临时库清理完整。

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import io.netty.channel.embedded.EmbeddedChannel;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import org.slf4j.LoggerFactory;
import io.netty.buffer.ByteBuf;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.stream.Stream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.DirectPurchaseMigration;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.feature.AdminDbConsole;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.launcher.LauncherAccounts;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.protocol.LoginBusinessFrames;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.session.AccountRegistry;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.SessionManager;
import org.slf4j.LoggerFactory;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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
      testAdminDbConsoleFileIo(db);
      testAdminDbConsoleBlobBoundsAndErrorAudit();
      testSwitchChannelClaimAndBanCheck(db, dbPath);

      testAccountSessionExclusivity(dir);

      testUnselectedCharacterGate(dir);
      testPendingCaptchaDispatchGateAndReloginResend(dir);
      testGatewayEntryAndRelogonGuard(dir);
      testAccountLoginNocaseAndLauncherBan(dir);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir.resolve("exclusivity.db"));
      Files.deleteIfExists(dir.resolve("exclusivity.db-wal"));
      Files.deleteIfExists(dir.resolve("exclusivity.db-shm"));
      Files.deleteIfExists(dir);
    }
    testP12EntitlementSecurity();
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
              + " raw_blob BLOB, delete_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL,"
              + " slot_index INTEGER NOT NULL DEFAULT 0, item_serial INTEGER NOT NULL,"
              + " item_serial_hi INTEGER DEFAULT 0, item_row_id INTEGER NOT NULL DEFAULT 0,"
              + " item_id TEXT NOT NULL, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100,"
              + " tab INTEGER NOT NULL DEFAULT 3, stack_count INTEGER NOT NULL DEFAULT 1,"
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
      st.execute("CREATE TABLE login_protocol_config(key TEXT PRIMARY KEY, value TEXT NOT NULL)");
      st.execute("INSERT INTO login_protocol_config(key,value) VALUES('default.channel.id','CH_01')");
      st.execute("INSERT INTO login_protocol_config(key,value) VALUES('gateway.channel.id','GW_01')");
      st.execute("CREATE TABLE ImprintingInfo(Id TEXT PRIMARY KEY, BigImprintingTag TEXT)");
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
    verifyLauncherAndSeedAccountAuth(db, emptySha);
    verifyMod64MCollisionFixed(db);
  }

  private static void verifyLauncherAndSeedAccountAuth(Database db, String emptySha)
      throws Exception {
    LauncherAccounts launcher = new LauncherAccounts(db);
    check(!launcher.authenticate("legacy_empty", ""),
        "launcher rejects empty password on unsalted empty SHA-256 account");
    check(!launcher.authenticate("legacy_empty", "anything"),
        "launcher rejects non-empty password on unsalted empty SHA-256 account");
    check(!launcher.authenticate("alice", ""), "launcher rejects empty password for alice");
    check(!launcher.authenticate("alice", null), "launcher rejects null password for alice");
    check(!launcher.authenticate("alice", "wrongpass"), "launcher rejects wrong password for alice");
    check(launcher.authenticate("alice", "StrongPass1!"),
        "launcher accepts valid PBKDF2 password for alice");

    byte[] salt = "1234567890abcdef".getBytes(StandardCharsets.UTF_8);
    MessageDigest sha = MessageDigest.getInstance("SHA-256");
    sha.update(salt);
    String saltedShaHash =
        "sha256$"
            + Base64.getEncoder().encodeToString(salt)
            + "$"
            + HexFormat.of().formatHex(sha.digest("SaltedPass1!".getBytes(StandardCharsets.UTF_8)));
    String lowIterHash =
        "pbkdf2$999$"
            + Base64.getEncoder().encodeToString(salt)
            + "$"
            + Base64.getEncoder().encodeToString(new byte[32]);
    try (Connection conn = db.open();
        PreparedStatement insert =
            conn.prepareStatement("INSERT INTO account(login,password_hash) VALUES(?,?)")) {
      insert.setString(1, "salted_sha");
      insert.setString(2, saltedShaHash);
      insert.executeUpdate();
      insert.setString(1, "pbkdf2_low_iter");
      insert.setString(2, lowIterHash);
      insert.executeUpdate();
      insert.setString(1, "pbkdf2_malformed");
      insert.setString(2, "pbkdf2$notanumber$!!!$@@@");
      insert.executeUpdate();
    }
    check(launcher.authenticate("salted_sha", "SaltedPass1!"),
        "launcher accepts valid sha256$<salt>$<hex> password");
    check(!launcher.authenticate("salted_sha", "WrongPass1!"),
        "launcher rejects wrong sha256$<salt>$<hex> password");
    check(!launcher.authenticate("pbkdf2_low_iter", "StrongPass1!"),
        "launcher rejects out-of-bounds PBKDF2 iteration count");
    check(!launcher.authenticate("pbkdf2_malformed", "StrongPass1!"),
        "launcher rejects malformed pbkdf2 record without throwing");
    verifySeedAccountAuth(db, launcher, emptySha);
  }

  private static void verifySeedAccountAuth(
      Database db, LauncherAccounts launcher, String emptySha) throws Exception {
    AccountDao accountDao = new AccountDao(db);
    AccountDao.Account seedEmpty = accountDao.findOrCreate("seed_empty", "");
    check(seedEmpty.id() > 0L, "AccountDao.findOrCreate creates seed_empty account");
    String seedHash = queryString(db, "SELECT password_hash FROM account WHERE login='seed_empty'");
    check(!emptySha.equalsIgnoreCase(seedHash), "seed_empty does not persist unsalted SHA-256('')");
    check(!launcher.authenticate("seed_empty", ""),
        "launcher rejects empty password on seed_empty account");
    check(!launcher.authenticate("seed_empty", "!locked"),
        "launcher rejects locked sentinel on seed_empty account");
    AccountDao.Account seedWithPass = accountDao.findOrCreate("seed_with_pass", "SeedPass1!");
    check(seedWithPass.id() > 0L, "AccountDao.findOrCreate creates seed_with_pass account");
    check(launcher.authenticate("seed_with_pass", "SeedPass1!"),
        "launcher accepts salted password created via AccountDao.findOrCreate");
    check(!launcher.authenticate("seed_with_pass", "wrong"),
        "launcher rejects wrong password created via AccountDao.findOrCreate");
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
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS ImprintingInfo(Id TEXT PRIMARY KEY, BigImprintingTag TEXT)");
      st.execute("INSERT OR IGNORE INTO ImprintingInfo(Id, BigImprintingTag) VALUES('Imp_A', '')");
    }
    expectThrows(() -> Phase8GameplayRouter.equipImprinting(db, 101, 0, "Fake_Imp", 20),
        "unowned imprinting equip rejected");
    expectThrows(() -> Phase8GameplayRouter.disassembleImprinting(db, 101, "Fake_Imp", 0, 5),
        "unowned imprinting disassembly blocked (no coin mint)");
    expectThrows(() -> Phase8GameplayRouter.composeImprinting(db, 101, "Imp_A", 0, 1),
        "grade=0 compose rejected");
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,tab,stack_count,equipped,enhance_level)"
          + " VALUES(101,0,0,1,'Imp_A',3,4,0,0),(101,0,0,2,'Cheap_Potion',1,10,0,0)");
    }
    expectThrows(() -> Phase8GameplayRouter.disassembleImprinting(db, 101, "Cheap_Potion", 0, 5),
        "non-catalog tab=1 item disassembly rejected");
    expectThrows(() -> Phase8GameplayRouter.equipImprinting(db, 101, 0, "Imp_A", 5),
        "forged imprinting grade rejected");
    expectThrows(() -> Phase8GameplayRouter.equipImprinting(db, 101, 99, "Imp_A", 0),
        "invalid imprinting slotType rejected");
    check(Phase8GameplayRouter.equipImprinting(db, 101, 0, "Imp_A", 0) == 0,
        "valid owned imprinting equipped");
    int afterDisasm = Phase8GameplayRouter.disassembleImprinting(db, 101, "Imp_A", 0, 2);
    check(afterDisasm == 2, "disassembly consumed 2 owned items and granted 2 coins");
    check(queryInt(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=101 AND item_id='Imp_A' AND enhance_level=0") == 2,
        "inventory total decremented 4->2 (1 equipped + 1 unequipped)");
    check(queryInt(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=101 AND item_id='Imp_A' AND equipped=1 AND stack_count=1") == 1,
        "equipped imprinting bound to dedicated equipped=1 instance");
    Phase8GameplayRouter.updateImprintingCoins(db, 101, 18);
    expectThrows(() -> Phase8GameplayRouter.composeImprinting(db, 101, "Imp_A", 0, 1),
        "grade=0 zero-material compose rejected even with coins");
    expectThrows(() -> Phase8GameplayRouter.composeImprinting(db, 101, "Imp_A", 1, 1),
        "compose rejected when equipped imprinting is not unequipped");
    Phase8GameplayRouter.unequipImprinting(db, 101, 0);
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
    verifyAwakeningLifecycleAndBroadcast();
  }

  private static Packet buildDeadlyModePacket(
      int serial, int activated, long fullGauge, long gaugeIndex, long point, long maxPoint) {
    byte[] payload =
        new PacketWriter()
            .u32(serial)
            .u8(activated)
            .fieldTag("GaugeData")
            .fieldTag("Apple::GaugeData")
            .u32(fullGauge)
            .u32(gaugeIndex)
            .u32(point)
            .u32(maxPoint)
            .toByteArray();
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int opcode = 0x4DF6;
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    int[] header = {
      total & 0xFF, (total >>> 8) & 0xFF, stream & 0xFF, (stream >>> 8) & 0xFF,
      opcode & 0xFF, (opcode >>> 8) & 0xFF
    };
    for (int b : header) {
      int v = ((crc >>> 8) ^ b) << 8;
      for (int bit = 0; bit < 8; bit++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      crc = ((crc << 8) & 0xFFFF) ^ v;
    }
    for (int i = 0; i < body.length - 2; i++) {
      int v = ((crc >>> 8) ^ (body[i] & 0xFF)) << 8;
      for (int bit = 0; bit < 8; bit++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      crc = ((crc << 8) & 0xFFFF) ^ v;
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static void verifyAwakeningLifecycleAndBroadcast() {
    int charId = 1091;
    Phase8GameplayRouter.clearAwakeningState(charId);
    check(Phase8GameplayRouter.serverAwakeningGauge(charId) == 0L, "cleared awakening gauge is 0");

    // 1) chargeServerAwakeningGauge accumulates and caps at 1000L
    check(Phase8GameplayRouter.chargeServerAwakeningGauge(charId, 0L) == 0L, "zero delta ignored");
    check(Phase8GameplayRouter.chargeServerAwakeningGauge(charId, -50L) == 0L, "negative delta ignored");
    check(Phase8GameplayRouter.chargeServerAwakeningGauge(charId, 250L) == 250L, "charge accumulates");
    check(Phase8GameplayRouter.chargeServerAwakeningGauge(charId, 900L) == 1000L, "charge caps at 1000");

    // 2) applyAuthoritativeDeadlyGaugeReport rejects zero-hit stepping, forged old/new, and only allows downward reconciliation
    Phase8GameplayRouter.clearAwakeningState(charId);
    check(
        Phase8GameplayRouter.applyAuthoritativeDeadlyGaugeReport(charId, 900L, 950L, 100L) == -1L,
        "forged oldGauge rejected when server gauge is 0");
    check(
        Phase8GameplayRouter.applyAuthoritativeDeadlyGaugeReport(charId, 0L, 1050L, 2000L) == -1L,
        "deadly gauge above 1000 rejected");
    check(
        Phase8GameplayRouter.applyAuthoritativeDeadlyGaugeReport(charId, -1L, 0L, 100L) == -1L,
        "negative reportedOld rejected");
    check(
        Phase8GameplayRouter.applyAuthoritativeDeadlyGaugeReport(charId, 1001L, 0L, 100L) == -1L,
        "reportedOld above max rejected");

    // Zero-hit 10-step 0x7F54 flood (0->100->...->1000) all rejected
    for (int step = 0; step < 10; step++) {
      long oldVal = step * 100L;
      long newVal = (step + 1) * 100L;
      check(
          Phase8GameplayRouter.applyAuthoritativeDeadlyGaugeReport(charId, oldVal, newVal, 100L)
              == -1L,
          "zero-hit stepping report rejected step=" + step);
    }
    check(
        Phase8GameplayRouter.serverAwakeningGauge(charId) == 0L,
        "server gauge stays 0 after 10 stepping reports without combat hits");

    // P12CombatReports 0x7F54 delegates to authoritative check and counts all 10 stepping spikes
    Session reportSess = new Session("awk-report-" + charId, null, null);
    reportSess.characterId(charId);
    reportSess.playerSerial(8801);
    for (int step = 0; step < 10; step++) {
      int oldVal = step * 100;
      int newVal = (step + 1) * 100;
      P12CombatReports.handle(
          reportSess,
          new Packet(
              P12CombatReports.OP_DEADLY_GAUGE,
              new PacketWriter().u32(8801).u32(oldVal).u32(newVal).toByteArray()),
          null,
          null);
    }
    check(
        P12CombatReports.stateOf(reportSess).rejectedGaugeSpikes == 10,
        "P12CombatReports 0x7F54 rejects all 10 zero-hit stepping packets");
    check(
        Phase8GameplayRouter.serverAwakeningGauge(charId) == 0L,
        "server gauge remains 0 after P12CombatReports 10-packet flood");
    P12CombatReports.clearState(reportSess);

    // Server combat charge -> downward reconcile accepted, upward forge rejected
    check(
        Phase8GameplayRouter.chargeServerAwakeningGauge(charId, 200L) == 200L,
        "server combat charge raises gauge to 200");
    check(
        Phase8GameplayRouter.applyAuthoritativeDeadlyGaugeReport(charId, 200L, 250L, 100L) == -1L,
        "upward 0x7F54 report above server gauge rejected");
    check(
        Phase8GameplayRouter.serverAwakeningGauge(charId) == 200L,
        "server gauge unchanged after upward report rejection");
    check(
        Phase8GameplayRouter.applyAuthoritativeDeadlyGaugeReport(charId, 200L, 150L, 100L) == 150L,
        "downward 0x7F54 reconciliation accepted");
    check(
        Phase8GameplayRouter.serverAwakeningGauge(charId) == 150L,
        "server gauge reconciled downward to 150");

    // 3) handleDeadlySkillMode room/village guard, broadcast to same-stage peer, active-mode guard, concurrency, deactivation, expiry
    EmbeddedChannel senderCh = new EmbeddedChannel();
    EmbeddedChannel samePeerCh = new EmbeddedChannel();
    EmbeddedChannel otherPeerCh = new EmbeddedChannel();
    try {
      Path tmpDir = Files.createTempDirectory("jfzr-awk-mode-");
      ServerConfig base = ServerConfig.load();
      Path resDir = Files.isDirectory(Path.of("resource-minimal"))
          ? Path.of("resource-minimal")
          : Path.of("../resource-minimal");
      ServerConfig cfg =
          new ServerConfig(
              base.bindAddress(), base.worldStatusPort(), base.gatewayPort(), base.gamePort(),
              tmpDir.resolve("awk.db").toString(), resDir.toAbsolutePath().toString(),
              base.frameMode(), base.frameDumpLimit(), base.worldName(), base.worldStatusText(),
              base.advertiseHost(), base.logLevel(), base.worldStatusReplyEnabled(),
              base.worldStatusReplyOp(), base.handshakeReplyEnabled(), base.loginBatchReplayEnabled(),
              base.loginBatchReplyIndices(), base.autoAdvanceEnabled(), base.autoAdvanceSec(),
              base.roleListFrom(), base.roleListTo(), base.keepAliveSec(), base.keepAliveEnabled(),
              base.worldStatusPushHex(), base.soloBalance());
      try (Database awkDb = new Database(tmpDir.resolve("awk.db").toString(), cfg.soloBalance())) {
        awkDb.applySchema();
        Constructor<GameContext> ctor =
            GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
        ctor.setAccessible(true);
        try (GameContext ctx = ctor.newInstance(cfg, awkDb)) {
          Session townSess = new Session("awk-town", senderCh, Stage.GAME);
          townSess.characterId(charId);
          townSess.playerSerial(0);
          townSess.currentStage("Village_01");
          Phase8GameplayRouter.setServerAwakeningGauge(charId, 1000L);
          expectThrows(
              () ->
                  Phase8GameplayRouter.handleDeadlySkillMode(
                      ctx, townSess, buildDeadlyModePacket(0, 1, 1000L, 0L, 1000L, 1000L), 1000L),
              "town activation without bound combat room rejected");

          // Village session with positive playerSerial and default stageRoom must still be rejected
          Session villageBypassSess = new Session("awk-village-bypass", senderCh, Stage.GAME);
          villageBypassSess.characterId(charId);
          villageBypassSess.villageEntry(true);
          villageBypassSess.playerSerial(8801);
          villageBypassSess.currentStage("Village_01");
          villageBypassSess.stageRoom();
          expectThrows(
              () ->
                  Phase8GameplayRouter.handleDeadlySkillMode(
                      ctx,
                      villageBypassSess,
                      buildDeadlyModePacket(8801, 1, 1000L, 0L, 1000L, 1000L),
                      1000L),
              "village session with playerSerial and default stageRoom rejected");
          check(
              Phase8GameplayRouter.serverAwakeningGauge(charId) == 1000L,
              "gauge not consumed on rejected village activation");

          // Non-village session without dungeonRunId must be rejected
          Session noRunSess = new Session("awk-no-run", senderCh, Stage.GAME);
          noRunSess.characterId(charId);
          noRunSess.villageEntry(false);
          noRunSess.playerSerial(8801);
          noRunSess.currentStage("Dungeon_A");
          noRunSess.stageRoom();
          expectThrows(
              () ->
                  Phase8GameplayRouter.handleDeadlySkillMode(
                      ctx, noRunSess, buildDeadlyModePacket(8801, 1, 1000L, 0L, 1000L, 1000L), 1000L),
              "activation without dungeonRunId rejected");

          Session combatSess = new Session("awk-combat", senderCh, Stage.GAME);
          combatSess.characterId(charId);
          combatSess.playerSerial(8801);
          combatSess.currentStage("Dungeon_A");
          combatSess.dungeonRunId("run-awk-1");
          combatSess.stageRoom(); // bind combat room

          Session samePeer = new Session("awk-peer-same", samePeerCh, Stage.GAME);
          samePeer.characterId(charId + 1);
          samePeer.currentStage("Dungeon_A");
          samePeer.dungeonRunId("run-awk-1");

          Session otherPeer = new Session("awk-peer-other", otherPeerCh, Stage.GAME);
          otherPeer.characterId(charId + 2);
          otherPeer.currentStage("Dungeon_B");
          otherPeer.dungeonRunId("run-awk-2");

          ctx.sessions().add(combatSess);
          ctx.sessions().add(samePeer);
          ctx.sessions().add(otherPeer);

          long t0 = System.currentTimeMillis();
          Phase8GameplayRouter.handleDeadlySkillMode(
              ctx, combatSess, buildDeadlyModePacket(8801, 1, 1000L, 1L, 1000L, 1000L), t0);
          check(
              Phase8GameplayRouter.isAwakeningModeActive(charId, t0 + 1000L),
              "awakening mode active after combat activation");
          check(Phase8GameplayRouter.serverAwakeningGauge(charId) == 0L, "gauge consumed to 0");
          check(drainOpcodes(senderCh).contains(0x4DF6), "sender received 0x4DF6 activate");
          check(drainOpcodes(samePeerCh).contains(0x4DF6), "same-stage peer received 0x4DF6 broadcast");
          check(drainOpcodes(otherPeerCh).isEmpty(), "different-stage peer did not receive broadcast");

          // While active: chargeServerAwakeningGauge and applyAuthoritativeDeadlyGaugeReport refuse to raise gauge
          check(
              Phase8GameplayRouter.chargeServerAwakeningGauge(charId, 100L) == 0L,
              "chargeServerAwakeningGauge blocked during active awakening mode");
          check(
              Phase8GameplayRouter.applyAuthoritativeDeadlyGaugeReport(charId, 0L, 0L, 100L) == -1L,
              "applyAuthoritativeDeadlyGaugeReport rejected during active awakening mode");
          // Re-entrant activation while active rejected
          expectThrows(
              () ->
                  Phase8GameplayRouter.handleDeadlySkillMode(
                      ctx,
                      combatSess,
                      buildDeadlyModePacket(8801, 1, 1000L, 1L, 0L, 1000L),
                      t0 + 1000L),
              "re-entrant activation rejected while awakening mode active");

          // Valid manual deactivation broadcasts close
          Phase8GameplayRouter.handleDeadlySkillMode(
              ctx, combatSess, buildDeadlyModePacket(8801, 0, 1000L, 1L, 0L, 1000L), t0 + 2000L);
          check(
              !Phase8GameplayRouter.isAwakeningModeActive(charId, t0 + 2000L),
              "awakening mode inactive after manual deactivation");
          check(drainOpcodes(senderCh).contains(0x4DF6), "sender received 0x4DF6 close");
          check(drainOpcodes(samePeerCh).contains(0x4DF6), "same-stage peer received 0x4DF6 close");

          // Duplicate deactivation when inactive rejected
          expectThrows(
              () ->
                  Phase8GameplayRouter.handleDeadlySkillMode(
                      ctx, combatSess, buildDeadlyModePacket(8801, 0, 1000L, 1L, 0L, 1000L),
                      t0 + 2500L),
              "duplicate deactivation rejected when inactive");

          // Re-activate and verify expiry convergence + close broadcast
          Phase8GameplayRouter.setServerAwakeningGauge(charId, 1000L);
          Phase8GameplayRouter.handleDeadlySkillMode(
              ctx, combatSess, buildDeadlyModePacket(8801, 1, 1000L, 2L, 1000L, 1000L), t0 + 3000L);
          drainOpcodes(senderCh);
          drainOpcodes(samePeerCh);
          long tExpired = t0 + 3000L + Phase8GameplayRouter.AWAKENING_MODE_DURATION_MS;
          check(
              Phase8GameplayRouter.expireAwakeningModeIfNeeded(ctx, combatSess, tExpired),
              "expireAwakeningModeIfNeeded converged expired mode");
          check(
              !Phase8GameplayRouter.isAwakeningModeActive(charId, tExpired),
              "mode inactive after expiry");
          check(drainOpcodes(senderCh).contains(0x4DF6), "sender received expiry close 0x4DF6");
          check(drainOpcodes(samePeerCh).contains(0x4DF6), "same-stage peer received expiry close");

          // 8-thread concurrent activation on full gauge must allow exactly 1 success and 7 rejections
          Phase8GameplayRouter.clearAwakeningState(charId);
          Phase8GameplayRouter.setServerAwakeningGauge(charId, 1000L);
          int threads = 8;
          CountDownLatch ready = new CountDownLatch(threads);
          CountDownLatch start = new CountDownLatch(1);
          CountDownLatch done = new CountDownLatch(threads);
          AtomicInteger successCount = new AtomicInteger();
          AtomicInteger failureCount = new AtomicInteger();
          long tConcurrent = tExpired + 1000L;
          for (int i = 0; i < threads; i++) {
            Thread worker =
                new Thread(
                    () -> {
                      ready.countDown();
                      try {
                        start.await();
                        Phase8GameplayRouter.handleDeadlySkillMode(
                            ctx,
                            combatSess,
                            buildDeadlyModePacket(8801, 1, 1000L, 1L, 1000L, 1000L),
                            tConcurrent);
                        successCount.incrementAndGet();
                      } catch (IllegalArgumentException expected) {
                        failureCount.incrementAndGet();
                      } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                      } finally {
                        done.countDown();
                      }
                    });
            worker.start();
          }
          ready.await();
          start.countDown();
          done.await();
          check(
              successCount.get() == 1 && failureCount.get() == threads - 1,
              "concurrent 8-thread awakening activation allows exactly 1 success (got "
                  + successCount.get()
                  + " ok, "
                  + failureCount.get()
                  + " rejected)");
          check(
              Phase8GameplayRouter.serverAwakeningGauge(charId) == 0L
                  && Phase8GameplayRouter.isAwakeningModeActive(charId, tConcurrent + 100L),
              "post-concurrency gauge consumed to 0 and mode active");

          // 4) clearAwakeningState removes state cleanly
          Phase8GameplayRouter.setServerAwakeningGauge(charId, 777L);
          Phase8GameplayRouter.clearAwakeningState(charId);
          check(
              Phase8GameplayRouter.serverAwakeningGauge(charId) == 0L
                  && !Phase8GameplayRouter.isAwakeningModeActive(charId, tExpired),
              "clearAwakeningState resets gauge and mode");

          // 5) Linear decay projection + 15s boundary client Activated=0 broadcasts to sender & peer
          long tDecay0 = tExpired + 1_000L;
          Phase8GameplayRouter.setServerAwakeningGauge(charId, 1000L);
          Phase8GameplayRouter.handleDeadlySkillMode(
              ctx, combatSess, buildDeadlyModePacket(8801, 1, 1000L, 1L, 1000L, 1000L), tDecay0);
          drainOpcodes(senderCh);
          drainOpcodes(samePeerCh);
          drainOpcodes(otherPeerCh);
          long g0 = Phase8GameplayRouter.serverAwakeningGauge(charId, tDecay0);
          long g5 = Phase8GameplayRouter.serverAwakeningGauge(charId, tDecay0 + 5_000L);
          long g10 = Phase8GameplayRouter.serverAwakeningGauge(charId, tDecay0 + 10_000L);
          long g15 =
              Phase8GameplayRouter.serverAwakeningGauge(
                  charId, tDecay0 + Phase8GameplayRouter.AWAKENING_MODE_DURATION_MS);
          check(
              g0 == 1000L && g0 > g5 && g5 > g10 && g10 > g15 && g15 == 0L,
              "awakening effective gauge decays monotonically over 15s window");

          long tBoundary = tDecay0 + Phase8GameplayRouter.AWAKENING_MODE_DURATION_MS;
          Phase8GameplayRouter.handleDeadlySkillMode(
              ctx, combatSess, buildDeadlyModePacket(8801, 0, 1000L, 1L, 0L, 1000L), tBoundary);
          check(
              !Phase8GameplayRouter.isAwakeningModeActive(charId, tBoundary),
              "15s boundary client close converged mode to inactive");
          List<Integer> boundarySenderOps = drainOpcodes(senderCh);
          List<Integer> boundaryPeerOps = drainOpcodes(samePeerCh);
          check(
              boundarySenderOps.size() == 1 && boundarySenderOps.get(0) == 0x4DF6,
              "15s boundary client close sent 1x 0x4DF6 to sender");
          check(
              boundaryPeerOps.size() == 1 && boundaryPeerOps.get(0) == 0x4DF6,
              "15s boundary client close broadcast 1x 0x4DF6 to same-stage peer");
          check(drainOpcodes(otherPeerCh).isEmpty(), "15s boundary close skipped other-stage peer");

          // 6) Real Netty EventLoop scheduled expiry + stale timer token isolation
          long tSched0 = tBoundary + 1_000L;
          Phase8GameplayRouter.setServerAwakeningGauge(charId, 1000L);
          Phase8GameplayRouter.handleDeadlySkillMode(
              ctx, combatSess, buildDeadlyModePacket(8801, 1, 1000L, 1L, 1000L, 1000L), tSched0);
          drainOpcodes(senderCh);
          drainOpcodes(samePeerCh);
          senderCh.advanceTimeBy(7_000L, TimeUnit.MILLISECONDS);
          senderCh.runScheduledPendingTasks();
          check(
              Phase8GameplayRouter.isAwakeningModeActive(charId, tSched0 + 7_000L)
                  && drainOpcodes(senderCh).isEmpty()
                  && drainOpcodes(samePeerCh).isEmpty(),
              "scheduled expiry does not fire before 15s");
          senderCh.advanceTimeBy(8_000L, TimeUnit.MILLISECONDS);
          senderCh.runScheduledPendingTasks();
          check(
              !Phase8GameplayRouter.isAwakeningModeActive(charId, tSched0 + 15_000L),
              "Netty EventLoop timer automatically converged expired awakening mode");
          check(
              drainOpcodes(senderCh).contains(0x4DF6) && drainOpcodes(samePeerCh).contains(0x4DF6),
              "Netty EventLoop timer broadcast 0x4DF6 close to sender and same-stage peer");
          check(drainOpcodes(otherPeerCh).isEmpty(), "Netty EventLoop timer skipped other-stage peer");

          // Manual cancel + re-activate must not be closed prematurely by old timer
          long tReAct1 = tSched0 + 20_000L;
          Phase8GameplayRouter.setServerAwakeningGauge(charId, 1000L);
          Phase8GameplayRouter.handleDeadlySkillMode(
              ctx, combatSess, buildDeadlyModePacket(8801, 1, 1000L, 1L, 1000L, 1000L), tReAct1);
          drainOpcodes(senderCh);
          drainOpcodes(samePeerCh);
          senderCh.advanceTimeBy(2_000L, TimeUnit.MILLISECONDS);
          Phase8GameplayRouter.handleDeadlySkillMode(
              ctx,
              combatSess,
              buildDeadlyModePacket(8801, 0, 1000L, 1L, 0L, 1000L),
              tReAct1 + 2_000L);
          drainOpcodes(senderCh);
          drainOpcodes(samePeerCh);
          long tReAct2 = tReAct1 + 5_000L;
          senderCh.advanceTimeBy(3_000L, TimeUnit.MILLISECONDS);
          Phase8GameplayRouter.setServerAwakeningGauge(charId, 1000L);
          Phase8GameplayRouter.handleDeadlySkillMode(
              ctx, combatSess, buildDeadlyModePacket(8801, 1, 1000L, 1L, 1000L, 1000L), tReAct2);
          drainOpcodes(senderCh);
          drainOpcodes(samePeerCh);
          senderCh.advanceTimeBy(11_000L, TimeUnit.MILLISECONDS);
          senderCh.runScheduledPendingTasks();
          check(
              Phase8GameplayRouter.isAwakeningModeActive(charId, tReAct2 + 11_000L)
                  && drainOpcodes(senderCh).isEmpty()
                  && drainOpcodes(samePeerCh).isEmpty(),
              "cancelled/stale timer cannot close newer activation");
          senderCh.advanceTimeBy(4_000L, TimeUnit.MILLISECONDS);
          senderCh.runScheduledPendingTasks();
          check(
              !Phase8GameplayRouter.isAwakeningModeActive(charId, tReAct2 + 15_000L)
                  && drainOpcodes(senderCh).contains(0x4DF6)
                  && drainOpcodes(samePeerCh).contains(0x4DF6),
              "new activation timer converges at its own 15s deadline");

          // 7) Cross-run and village scene changes silently clear state without mis-broadcast
          long tScene = tReAct2 + 20_000L;
          Phase8GameplayRouter.setServerAwakeningGauge(charId, 1000L);
          Phase8GameplayRouter.handleDeadlySkillMode(
              ctx, combatSess, buildDeadlyModePacket(8801, 1, 1000L, 1L, 1000L, 1000L), tScene);
          drainOpcodes(senderCh);
          drainOpcodes(samePeerCh);
          combatSess.dungeonRunId("run-awk-new");
          senderCh.advanceTimeBy(15_000L, TimeUnit.MILLISECONDS);
          senderCh.runScheduledPendingTasks();
          check(
              !Phase8GameplayRouter.isAwakeningModeActive(charId, tScene + 15_000L)
                  && drainOpcodes(senderCh).isEmpty()
                  && drainOpcodes(samePeerCh).isEmpty(),
              "expiry after dungeonRunId change clears state silently without mis-broadcast");

          long tVillage = tScene + 20_000L;
          Phase8GameplayRouter.setServerAwakeningGauge(charId, 1000L);
          Phase8GameplayRouter.handleDeadlySkillMode(
              ctx, combatSess, buildDeadlyModePacket(8801, 1, 1000L, 1L, 1000L, 1000L), tVillage);
          drainOpcodes(senderCh);
          drainOpcodes(samePeerCh);
          combatSess.villageEntry(true);
          senderCh.advanceTimeBy(15_000L, TimeUnit.MILLISECONDS);
          senderCh.runScheduledPendingTasks();
          check(
              !Phase8GameplayRouter.isAwakeningModeActive(charId, tVillage + 15_000L)
                  && drainOpcodes(senderCh).isEmpty()
                  && drainOpcodes(samePeerCh).isEmpty(),
              "expiry after returning to village clears state silently without mis-broadcast");

          // 8) onSceneLeave clears awakening state and cancels timer
          combatSess.villageEntry(false);
          combatSess.dungeonRunId("run-awk-leave");
          long tLeave = tVillage + 20_000L;
          Phase8GameplayRouter.setServerAwakeningGauge(charId, 1000L);
          Phase8GameplayRouter.handleDeadlySkillMode(
              ctx, combatSess, buildDeadlyModePacket(8801, 1, 1000L, 1L, 1000L, 1000L), tLeave);
          drainOpcodes(senderCh);
          drainOpcodes(samePeerCh);
          Phase8GameplayRouter.onSceneLeave(awkDb, combatSess, tLeave + 1_000L);
          check(
              !Phase8GameplayRouter.isAwakeningModeActive(charId, tLeave + 1_000L)
                  && Phase8GameplayRouter.serverAwakeningGauge(charId) == 0L,
              "onSceneLeave clears active awakening state");
        }
      }
    } catch (Exception e) {
      throw new AssertionError("verifyAwakeningLifecycleAndBroadcast failed", e);
    } finally {
      senderCh.finishAndReleaseAll();
      samePeerCh.finishAndReleaseAll();
      otherPeerCh.finishAndReleaseAll();
    }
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
    String selectAll = AdminDbConsole.execute(db, "SELECT * FROM account LIMIT 5");
    check(selectAll.contains("OK rows="), "SELECT * FROM account succeeded with safe columns");
    check(selectAll.contains("login=alice"), "SELECT * FROM account returns non-sensitive columns");
    check(!selectAll.toLowerCase(Locale.ROOT).contains("password_hash"),
        "SELECT * FROM account excludes password_hash column");
    for (String hash : queryAccountPasswordHashes(db)) {
      check(!selectAll.contains(hash), "SELECT * FROM account does not leak password_hash value");
    }
    check(AdminDbConsole.execute(db, "SELECT password_hash FROM account LIMIT 5").startsWith("REJECT"),
        "explicit SELECT password_hash rejected");
    check(AdminDbConsole.execute(db, "SELECT id, PASSWORD_HASH FROM account LIMIT 5").startsWith("REJECT"),
        "explicit mixed-case SELECT PASSWORD_HASH rejected");
    check(AdminDbConsole.execute(db, "SELECT id FROM account WHERE password_hash = 'x' LIMIT 5").startsWith("REJECT"),
        "WHERE password_hash filter rejected");
    check(queryInt(db, "SELECT COUNT(*) FROM account") >= 1, "account table intact after SQLi attempts");

    // Verify game_character.raw_blob exclusion, duplicate/excess column rejection, and truncation.
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("UPDATE game_character SET raw_blob = ? WHERE id = 101")) {
      ps.setBytes(1, "RAW_BLOB_SECRET_BYTES_12345".getBytes(StandardCharsets.UTF_8));
      ps.executeUpdate();
    }
    String charAll = AdminDbConsole.execute(db, "SELECT * FROM game_character LIMIT 5");
    check(charAll.contains("OK rows=") && charAll.contains("name=Alice"), "SELECT * FROM game_character succeeded");
    check(!charAll.toLowerCase(Locale.ROOT).contains("raw_blob"), "SELECT * FROM game_character excludes raw_blob");
    check(!charAll.contains("RAW_BLOB_SECRET_BYTES_12345"), "SELECT * FROM game_character does not leak raw_blob bytes");
    check(AdminDbConsole.execute(db, "SELECT raw_blob FROM game_character LIMIT 1").startsWith("REJECT"),
        "explicit SELECT raw_blob rejected");
    check(AdminDbConsole.execute(db, "SELECT id, RAW_BLOB FROM game_character LIMIT 1").startsWith("REJECT"),
        "mixed-case SELECT RAW_BLOB rejected");
    check(AdminDbConsole.execute(db, "SELECT id FROM game_character WHERE raw_blob = 'x' LIMIT 1").startsWith("REJECT"),
        "WHERE raw_blob filter rejected");

    StringBuilder dupCols = new StringBuilder();
    for (int i = 0; i < 30; i++) {
      if (i > 0) {
        dupCols.append(", ");
      }
      dupCols.append("id");
    }
    check(AdminDbConsole.execute(db, "SELECT " + dupCols + " FROM account LIMIT 1").startsWith("REJECT"),
        "30x duplicate column query rejected");
    check(AdminDbConsole.execute(db, "SELECT name, NAME FROM game_character LIMIT 1").startsWith("REJECT"),
        "case-insensitive duplicate column query rejected");
    StringBuilder tooManyCols = new StringBuilder();
    for (int i = 1; i <= AdminDbConsole.MAX_SELECTED_COLUMNS + 1; i++) {
      if (i > 1) {
        tooManyCols.append(", ");
      }
      tooManyCols.append("col_").append(i);
    }
    check(AdminDbConsole.execute(db, "SELECT " + tooManyCols + " FROM account LIMIT 1").startsWith("REJECT"),
        "query with > 32 columns rejected");

    testAdminDbConsoleTruncationAndBinaryRedaction(db);
  }

  private static void testAdminDbConsoleTruncationAndBinaryRedaction(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS feature_state(id INTEGER PRIMARY KEY,"
          + " c1 TEXT, c2 TEXT, c3 TEXT, c4 TEXT, c5 TEXT, bin_col BLOB)");
      String overlongCell = "A".repeat(AdminDbConsole.MAX_CELL_CHARS + 128);
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO feature_state(id, c1, c2, c3, c4, c5, bin_col) VALUES(?,?,?,?,?,?,?)")) {
        ps.setInt(1, 1);
        ps.setString(2, overlongCell);
        ps.setString(3, "short");
        ps.setString(4, "short");
        ps.setString(5, "short");
        ps.setString(6, "short");
        ps.setBytes(7, "BINARY_PAYLOAD_DO_NOT_LEAK".getBytes(StandardCharsets.UTF_8));
        ps.executeUpdate();
      }
      String cellOut = AdminDbConsole.execute(db, "SELECT id, c1, bin_col FROM feature_state WHERE id = 1 LIMIT 5");
      check(cellOut.contains("c1=" + "A".repeat(AdminDbConsole.MAX_CELL_CHARS - 3) + "..."),
          "overlong cell truncated to MAX_CELL_CHARS with ellipsis");
      check(!cellOut.contains("A".repeat(AdminDbConsole.MAX_CELL_CHARS + 1)),
          "overlong cell does not exceed MAX_CELL_CHARS");
      check(cellOut.contains("bin_col=<binary omitted>") && !cellOut.contains("BINARY_PAYLOAD_DO_NOT_LEAK"),
          "defensive binary column redacted as <binary omitted>");
      check(cellOut.contains("OK rows=1 truncated=true"), "truncated cell sets truncated=true marker");

      String chunk = "B".repeat(500);
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO feature_state(id, c1, c2, c3, c4, c5) VALUES(?,?,?,?,?,?)")) {
        for (int i = 2; i <= 160; i++) {
          ps.setInt(1, i);
          ps.setString(2, chunk);
          ps.setString(3, chunk);
          ps.setString(4, chunk);
          ps.setString(5, chunk);
          ps.setString(6, chunk);
          ps.addBatch();
        }
        ps.executeBatch();
      }
      String largeOut = AdminDbConsole.execute(db, "SELECT c1, c2, c3, c4, c5 FROM feature_state LIMIT 200");
      check(largeOut.length() <= AdminDbConsole.MAX_OUTPUT_CHARS,
          "large result output bounded by MAX_OUTPUT_CHARS, got " + largeOut.length());
      check(largeOut.endsWith("truncated=true\n"), "large result output includes truncated=true marker");
    } finally {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("DROP TABLE IF EXISTS feature_state");
      }
    }
  }

  private static Path tryCreateSymbolicLink(Path link, Path target) throws IOException {
    try {
      return Files.createSymbolicLink(link, target);
    } catch (UnsupportedOperationException | java.nio.file.FileSystemException unprivileged) {
      return null;
    }
  }

  private static void testAdminDbConsoleFileIo(Database db) throws Exception {
    Path workDir = Files.createTempDirectory("admin-db-console-io-");
    Path realSubdir = Files.createDirectory(workDir.resolve("real-dir"));
    Path linkSubdir = tryCreateSymbolicLink(workDir.resolve("link-dir"), realSubdir);
    boolean symlinksSupported = linkSubdir != null;
    Path sensitiveRead = workDir.resolve("sensitive-read.txt");
    Path sensitiveWrite = workDir.resolve("sensitive-write.txt");
    Files.writeString(sensitiveRead, "SELECT id, login FROM account LIMIT 1\n", StandardCharsets.UTF_8);
    Files.writeString(sensitiveWrite, "SENTINEL_UNTOUCHED", StandardCharsets.UTF_8);
    try {
      Path cmd = workDir.resolve("admin_cmd.txt");
      Path out = workDir.resolve("admin_out.txt");

      // 1. Valid regular command file succeeds, consumes CMD, and writes OUT with 0600 (POSIX).
      Files.writeString(cmd, "\ufeffSELECT id, login FROM account WHERE login = 'alice' LIMIT 5", StandardCharsets.UTF_8);
      check(AdminDbConsole.processCommandFile(db, cmd, out), "valid regular CMD file processed");
      check(Files.notExists(cmd, LinkOption.NOFOLLOW_LINKS), "valid regular CMD consumed");
      String outText = Files.readString(out, StandardCharsets.UTF_8);
      check(outText.contains("login=alice") && outText.contains("OK rows=1"), "valid CMD produced expected output");
      if (out.getFileSystem().supportedFileAttributeViews().contains("posix")) {
        String perms = PosixFilePermissions.toString(Files.getPosixFilePermissions(out, LinkOption.NOFOLLOW_LINKS));
        check("rw-------".equals(perms), "OUT file created with 0600 POSIX permissions, got " + perms);
      }

      // 2. Boundary size (exact 64 KiB) is accepted.
      String baseQuery = "SELECT id, login FROM account WHERE login = 'alice' LIMIT 5";
      String exactMax = baseQuery + " ".repeat(AdminDbConsole.MAX_CMD_BYTES - baseQuery.length());
      Files.writeString(cmd, exactMax, StandardCharsets.UTF_8);
      check(Files.size(cmd) == AdminDbConsole.MAX_CMD_BYTES, "exact 64 KiB CMD prepared");
      check(AdminDbConsole.processCommandFile(db, cmd, out), "exact 64 KiB CMD accepted");
      check(Files.notExists(cmd, LinkOption.NOFOLLOW_LINKS), "exact 64 KiB CMD consumed");

      // 3. Oversized CMD (> 64 KiB) is rejected and safely cleaned up without modifying OUT.
      Files.deleteIfExists(out);
      String oversized = "SELECT id FROM account LIMIT 1" + " ".repeat(AdminDbConsole.MAX_CMD_BYTES);
      Files.writeString(cmd, oversized, StandardCharsets.UTF_8);
      check(Files.size(cmd) > AdminDbConsole.MAX_CMD_BYTES, "oversized CMD prepared");
      check(!AdminDbConsole.processCommandFile(db, cmd, out), "oversized CMD (>64 KiB) rejected");
      check(Files.notExists(cmd, LinkOption.NOFOLLOW_LINKS), "oversized CMD safely cleaned up");
      check(Files.notExists(out, LinkOption.NOFOLLOW_LINKS), "OUT not created for oversized CMD");

      if (symlinksSupported) {
        // 4. Symlink CMD is rejected without tampering with target or writing OUT.
        Path symlinkCmd = Files.createSymbolicLink(workDir.resolve("cmd_link.txt"), sensitiveRead);
        check(!AdminDbConsole.processCommandFile(db, symlinkCmd, out), "symlink CMD rejected");
        check(Files.isSymbolicLink(symlinkCmd), "symlink CMD left untouched");
        check(Files.notExists(out, LinkOption.NOFOLLOW_LINKS), "OUT not created for symlink CMD");
        check("SELECT id, login FROM account LIMIT 1\n".equals(Files.readString(sensitiveRead, StandardCharsets.UTF_8)),
            "symlink CMD target untouched");

        // 5. Symlink OUT (existing target & dangling target) is rejected with zero target tampering.
        Path symlinkOut = Files.createSymbolicLink(workDir.resolve("out_link.txt"), sensitiveWrite);
        Files.writeString(cmd, baseQuery, StandardCharsets.UTF_8);
        check(!AdminDbConsole.processCommandFile(db, cmd, symlinkOut), "symlink OUT rejected");
        check("SENTINEL_UNTOUCHED".equals(Files.readString(sensitiveWrite, StandardCharsets.UTF_8)),
            "symlink OUT target untouched");
        check(Files.isSymbolicLink(symlinkOut), "symlink OUT preserved");

        Path danglingTarget = workDir.resolve("dangling-secret.txt");
        Path danglingOut = Files.createSymbolicLink(workDir.resolve("dangling_out.txt"), danglingTarget);
        Files.writeString(cmd, baseQuery, StandardCharsets.UTF_8);
        check(!AdminDbConsole.processCommandFile(db, cmd, danglingOut), "dangling symlink OUT rejected");
        check(Files.notExists(danglingTarget, LinkOption.NOFOLLOW_LINKS), "dangling symlink target not created");

        // 6. Symlink parent directory for CMD or OUT is rejected.
        Path linkedDirCmd = linkSubdir.resolve("admin_cmd.txt");
        Path linkedDirOut = linkSubdir.resolve("admin_out.txt");
        Files.writeString(realSubdir.resolve("admin_cmd.txt"), baseQuery, StandardCharsets.UTF_8);
        check(!AdminDbConsole.processCommandFile(db, linkedDirCmd, out), "symlink parent CMD rejected");
        Files.writeString(cmd, baseQuery, StandardCharsets.UTF_8);
        check(!AdminDbConsole.processCommandFile(db, cmd, linkedDirOut), "symlink parent OUT rejected");
        check(Files.notExists(realSubdir.resolve("admin_out.txt"), LinkOption.NOFOLLOW_LINKS),
            "symlink parent OUT target not created");

        // 6b. Symlink ancestor directory with regular direct parent is rejected, while regular multi-level path succeeds.
        Path nestedReal = Files.createDirectory(realSubdir.resolve("nested"));
        Path nestedRegularCmd = nestedReal.resolve("regular_cmd.txt");
        Path nestedRegularOut = nestedReal.resolve("regular_out.txt");
        Files.writeString(nestedRegularCmd, baseQuery, StandardCharsets.UTF_8);
        check(AdminDbConsole.processCommandFile(db, nestedRegularCmd, nestedRegularOut),
            "nested regular multi-level path succeeds");
        check(Files.readString(nestedRegularOut, StandardCharsets.UTF_8).contains("OK rows=1"),
            "nested regular multi-level path produced expected output");

        Path ancestorCmdTarget = nestedReal.resolve("ancestor_cmd.txt");
        Path ancestorOutTarget = nestedReal.resolve("ancestor_out.txt");
        Files.writeString(ancestorCmdTarget, baseQuery, StandardCharsets.UTF_8);
        Path ancestorLinkedCmd = linkSubdir.resolve("nested").resolve("ancestor_cmd.txt");
        Path ancestorLinkedOut = linkSubdir.resolve("nested").resolve("ancestor_out.txt");
        Files.deleteIfExists(out);
        check(!AdminDbConsole.processCommandFile(db, ancestorLinkedCmd, out),
            "symlink ancestor CMD rejected even when direct parent is regular dir");
        check(Files.exists(ancestorCmdTarget, LinkOption.NOFOLLOW_LINKS),
            "symlink ancestor CMD target left untouched");
        check(Files.notExists(out, LinkOption.NOFOLLOW_LINKS),
            "OUT not created for symlink ancestor CMD");

        Files.writeString(cmd, baseQuery, StandardCharsets.UTF_8);
        check(!AdminDbConsole.processCommandFile(db, cmd, ancestorLinkedOut),
            "symlink ancestor OUT rejected even when direct parent is regular dir");
        check(Files.notExists(ancestorOutTarget, LinkOption.NOFOLLOW_LINKS),
            "symlink ancestor OUT target not created");
      }

      // 7. Closed database failure writes sanitized error code and emits [admin-audit] status=ERROR.
      ch.qos.logback.classic.Logger auditLogger =
          (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(AdminDbConsole.class);
      ListAppender<ILoggingEvent> auditAppender = new ListAppender<>();
      auditAppender.start();
      auditLogger.addAppender(auditAppender);
      try {
        Path closedDbPath = workDir.resolve("closed-secret-path.db");
        Database closedDb = new Database(closedDbPath.toString());
        closedDb.close();
        Files.writeString(cmd, baseQuery, StandardCharsets.UTF_8);
        Exception caughtClosed = null;
        try {
          AdminDbConsole.processCommandFile(closedDb, cmd, out);
        } catch (Exception ex) {
          caughtClosed = ex;
        }
        check(caughtClosed instanceof SQLException, "closed DB throws SQLException");
        check(hasAdminAuditError(auditAppender.list, "local-file", "account", "query_failed"),
            "closed DB processCommandFile emits [admin-audit] status=ERROR code=query_failed");
        AdminDbConsole.recordFailedCommand(out, caughtClosed);
        String errOut = Files.readString(out, StandardCharsets.UTF_8);
        check("ERROR query_failed\n".equals(errOut), "closed DB writes sanitized ERROR query_failed, got: " + errOut);
        check(!errOut.contains("SQLException") && !errOut.contains("Database is closed")
            && !errOut.contains(closedDbPath.toString()),
            "error output does not leak exception class, message, or file path");

        auditAppender.list.clear();
        Exception caughtDirect = null;
        try {
          AdminDbConsole.execute(closedDb, baseQuery);
        } catch (Exception ex) {
          caughtDirect = ex;
        }
        check(caughtDirect instanceof SQLException, "closed DB direct execute throws SQLException");
        check(hasAdminAuditError(auditAppender.list, "direct", "account", "query_failed"),
            "closed DB direct execute emits [admin-audit] status=ERROR code=query_failed");

        // 7b. SQLite busy/lock timeout maps to query_timeout and emits [admin-audit] status=ERROR code=query_timeout.
        AdminDbConsole.recordFailedCommand(
            out,
            new SQLiteException("[SQLITE_BUSY] The database file is locked (database is locked)",
                SQLiteErrorCode.SQLITE_BUSY));
        check("ERROR query_timeout\n".equals(Files.readString(out, StandardCharsets.UTF_8)),
            "SQLiteException(SQLITE_BUSY) writes ERROR query_timeout");
        AdminDbConsole.recordFailedCommand(
            out,
            new SQLiteException("[SQLITE_BUSY_TIMEOUT] busy timeout", SQLiteErrorCode.SQLITE_BUSY_TIMEOUT));
        check("ERROR query_timeout\n".equals(Files.readString(out, StandardCharsets.UTF_8)),
            "SQLiteException(SQLITE_BUSY_TIMEOUT) writes ERROR query_timeout");

        auditAppender.list.clear();
        Path lockedDbPath = workDir.resolve("locked-timeout.db");
        try (Database lockedDb = new Database(lockedDbPath.toString())) {
          seedSchema(lockedDb);
          try (Connection locker = DriverManager.getConnection("jdbc:sqlite:" + lockedDbPath);
              Statement lockStmt = locker.createStatement()) {
            lockStmt.execute("PRAGMA locking_mode = EXCLUSIVE");
            lockStmt.execute("BEGIN EXCLUSIVE");
            Files.writeString(cmd, baseQuery, StandardCharsets.UTF_8);
            Exception caughtLocked = null;
            try {
              AdminDbConsole.processCommandFile(lockedDb, cmd, out);
            } catch (Exception ex) {
              caughtLocked = ex;
            }
            lockStmt.execute("ROLLBACK");
            check(caughtLocked instanceof SQLException, "locked SQLite DB throws SQLException");
            check(hasAdminAuditError(auditAppender.list, "local-file", "account", "query_timeout"),
                "locked SQLite DB emits [admin-audit] status=ERROR table=account code=query_timeout");
            AdminDbConsole.recordFailedCommand(out, caughtLocked);
            check("ERROR query_timeout\n".equals(Files.readString(out, StandardCharsets.UTF_8)),
                "locked SQLite DB recordFailedCommand writes ERROR query_timeout");
          }
        }
      } finally {
        auditLogger.detachAppender(auditAppender);
        auditAppender.stop();
      }

      AdminDbConsole.recordFailedCommand(out, new SQLTimeoutException("slow query on /secret/path.db"));
      check("ERROR query_timeout\n".equals(Files.readString(out, StandardCharsets.UTF_8)),
          "SQLTimeoutException writes ERROR query_timeout");
      AdminDbConsole.recordFailedCommand(out, new IOException("/etc/shadow permission denied"));
      check("ERROR io_failed\n".equals(Files.readString(out, StandardCharsets.UTF_8)),
          "IOException writes ERROR io_failed");
      AdminDbConsole.recordFailedCommand(out, new RuntimeException("internal secret stack detail"));
      check("ERROR command_failed\n".equals(Files.readString(out, StandardCharsets.UTF_8)),
          "generic Exception writes ERROR command_failed");

      // 8. Verify no leaked temporary output files remain.
      try (Stream<Path> entries = Files.list(workDir)) {
        long tempCount = entries.filter(p -> p.getFileName().toString().startsWith(".admin_out_")).count();
        check(tempCount == 0, "no leaked .admin_out_ temp files");
      }
    } finally {
      try (Stream<Path> walk = Files.walk(workDir)) {
        List<Path> paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
        for (Path p : paths) {
          Files.deleteIfExists(p);
        }
      }
    }
  }

  private static void testAdminDbConsoleBlobBoundsAndErrorAudit() throws Exception {
    Path workDir = Files.createTempDirectory("admin-db-console-bounds-");
    Path dbPath = workDir.resolve("bounds.db");
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
                + " name TEXT NOT NULL)");
        st.execute("CREATE TABLE feature_state(k TEXT PRIMARY KEY, v TEXT, bin_col BLOB)");

        byte[] largeBlob = new byte[32_768];
        Arrays.fill(largeBlob, (byte) 0x41);
        byte[] tailMarker = "BLOB_END_SENTINEL".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(tailMarker, 0, largeBlob, largeBlob.length - tailMarker.length, tailMarker.length);

        try (PreparedStatement ins =
            conn.prepareStatement("INSERT INTO feature_state(k,v,bin_col) VALUES(?,?,?)")) {
          ins.setString(1, "blob_large");
          ins.setString(2, "BlobHero");
          ins.setBytes(3, largeBlob);
          ins.executeUpdate();

          ins.setString(1, "blob_empty");
          ins.setString(2, "EmptyBlobHero");
          ins.setBytes(3, new byte[0]);
          ins.executeUpdate();

          ins.setString(1, "blob_null");
          ins.setString(2, "NullBlobHero");
          ins.setObject(3, null);
          ins.executeUpdate();

          ins.setString(1, "blob_text");
          ins.setString(2, "TextInBlobHero");
          ins.setString(3, "plain_text_in_blob_col");
          ins.executeUpdate();

          ins.setString(1, "ctrl_row");
          ins.setString(2, "line1\r\nline2\tline3");
          ins.setObject(3, null);
          ins.executeUpdate();

          // 508 'a' + 2-char surrogate pair emoji + extra tail -> must not split surrogate pair at MAX_CELL_CHARS - 3.
          String surrogateLong = "a".repeat(AdminDbConsole.MAX_CELL_CHARS - 4) + "\uD83D\uDE80" + "TAIL_SENTINEL";
          ins.setString(1, "surrogate_row");
          ins.setString(2, surrogateLong);
          ins.setObject(3, null);
          ins.executeUpdate();

          String wideUtf8Value = "汉".repeat(AdminDbConsole.MAX_CELL_CHARS + 50);
          for (int i = 0; i < 200; i++) {
            ins.setString(1, String.format("wide_%03d", i));
            ins.setString(2, wideUtf8Value);
            ins.setObject(3, null);
            ins.executeUpdate();
          }
        }
      }

      // 1. BLOB column placeholder, zero-byte BLOB, NULL, and dynamic-typed text in BLOB column.
      String blobOut =
          AdminDbConsole.execute(db, "SELECT k, v, bin_col FROM feature_state WHERE k = 'blob_large' LIMIT 5");
      check(blobOut.contains("bin_col=<binary omitted>"), "32 KiB BLOB formatted as <binary omitted>");
      check(!blobOut.contains("BLOB_END_SENTINEL"), "32 KiB BLOB raw bytes not leaked");
      check(blobOut.endsWith("OK rows=1\n"), "BLOB query preserves OK rows=1 footer");

      String emptyBlobOut =
          AdminDbConsole.execute(db, "SELECT k, bin_col FROM feature_state WHERE k = 'blob_empty' LIMIT 5");
      check(emptyBlobOut.contains("bin_col=<binary omitted>"), "zero-byte BLOB formatted as <binary omitted>");

      String nullBlobOut =
          AdminDbConsole.execute(db, "SELECT k, bin_col FROM feature_state WHERE k = 'blob_null' LIMIT 5");
      check(nullBlobOut.contains("bin_col=null"), "NULL in BLOB column formatted as null");

      String textBlobOut =
          AdminDbConsole.execute(db, "SELECT k, bin_col FROM feature_state WHERE k = 'blob_text' LIMIT 5");
      check(
          textBlobOut.contains("bin_col=plain_text_in_blob_col"),
          "SQLite dynamic TEXT in BLOB column not misclassified as BLOB");

      // 2. Control character sanitization and surrogate-safe MAX_CELL_CHARS truncation.
      String ctrlOut =
          AdminDbConsole.execute(db, "SELECT k, v FROM feature_state WHERE k = 'ctrl_row' LIMIT 5");
      check(ctrlOut.contains("v=line1  line2 line3"), "control chars replaced with spaces");
      check(ctrlOut.split("\n").length == 2, "control chars do not break single-row output format");

      String surrogateOut =
          AdminDbConsole.execute(db, "SELECT k, v FROM feature_state WHERE k = 'surrogate_row' LIMIT 5");
      check(surrogateOut.contains("a".repeat(AdminDbConsole.MAX_CELL_CHARS - 4) + "..."),
          "over-limit surrogate-boundary cell truncated cleanly with ellipsis");
      check(surrogateOut.contains("OK rows=1 truncated=true\n"), "surrogate truncation sets truncated=true");
      check(!surrogateOut.contains("TAIL_SENTINEL"), "truncated tail not emitted");
      String surrogateValueLine = surrogateOut.split("\n")[0];
      for (int i = 0; i < surrogateValueLine.length(); i++) {
        char ch = surrogateValueLine.charAt(i);
        check(!Character.isHighSurrogate(ch), "no orphan high surrogate after MAX_CELL_CHARS truncation");
        check(!Character.isLowSurrogate(ch), "no orphan low surrogate after MAX_CELL_CHARS truncation");
      }

      // 3. Total output UTF-8 byte limit (MAX_OUTPUT_BYTES) with OK rows=... truncated=true footer.
      String wideOut = AdminDbConsole.execute(db, "SELECT k, v FROM feature_state LIMIT 200");
      int totalBytes = wideOut.getBytes(StandardCharsets.UTF_8).length;
      check(totalBytes > 0 && totalBytes <= AdminDbConsole.MAX_OUTPUT_BYTES,
          "emitted UTF-8 output stays within MAX_OUTPUT_BYTES, got " + totalBytes);
      check(wideOut.length() <= AdminDbConsole.MAX_OUTPUT_CHARS,
          "emitted output stays within MAX_OUTPUT_CHARS, got " + wideOut.length());
      String[] wideLines = wideOut.split("\n");
      int emittedLines = wideLines.length - 1;
      check(emittedLines > 0 && emittedLines < 200,
          "oversized multi-row UTF-8 output truncated before 200 rows, got " + emittedLines);
      check(
          wideOut.endsWith("OK rows=" + emittedLines + " truncated=true\n"),
          "truncated UTF-8 output preserves OK rows=" + emittedLines + " truncated=true footer");
    }

    // 4. SQL exception audit logging.
    Path closedDbPath = workDir.resolve("closed.db");
    Database closedDb = new Database(closedDbPath.toString());
    closedDb.close();

    Logger consoleLogger = (Logger) LoggerFactory.getLogger(AdminDbConsole.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    consoleLogger.addAppender(appender);
    try {
      boolean threwSql = false;
      try {
        AdminDbConsole.execute(closedDb, "SELECT id FROM game_character LIMIT 1");
      } catch (SQLException expected) {
        threwSql = true;
      }
      check(threwSql, "closed DB query still propagates SQLException");
      boolean foundErrorAudit =
          appender.list.stream()
              .map(ILoggingEvent::getFormattedMessage)
              .anyMatch(
                  msg ->
                      msg.contains("[admin-audit]")
                          && msg.contains("source=direct")
                          && msg.contains("status=ERROR")
                          && msg.contains("table=game_character")
                          && msg.contains("error=SQLException"));
      check(foundErrorAudit, "SQLException emits [admin-audit] status=ERROR log");
    } finally {
      consoleLogger.detachAppender(appender);
      appender.stop();
    }

    try (Stream<Path> walk = Files.walk(workDir)) {
      List<Path> paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static boolean hasAdminAuditError(
      List<ILoggingEvent> events, String source, String table, String code) {
    for (ILoggingEvent event : events) {
      String msg = event.getFormattedMessage();
      if (msg != null
          && msg.contains("[admin-audit]")
          && msg.contains("source=" + source)
          && msg.contains("operator=")
          && msg.contains("status=ERROR")
          && msg.contains("table=" + table)
          && msg.contains("code=" + code)) {
        return true;
      }
    }
    return false;
  }

  private static void testP12EntitlementSecurity() throws Exception {
    Path dir = Files.createTempDirectory("phase-a-p12-ent-");
    Path dbPath = dir.resolve("ent.db");
    try (Database db = new Database(dbPath.toString())) {
      seedFullEntitlementSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session alice = makeSession("alice_ent", 1L, 201);
      Session bob = makeSession("bob_ent", 2L, 202);
      verifyCrossCategoryOidRejected(db, dao, alice);
      verifyWhitelistLimitsAndStock(db, dao, alice, bob);
      verifyAtomicPreferenceRollback(db, dao, alice);
      verifyGoldLedgerAndLogAccuracy(db, dao, alice);
      verifyIntrusionRenewBillingAndCap(db, dao, alice);
      verifyP12VipDriftAndMinimalSchema(db, dao, bob);
      verifyP12IntervalAndTimezoneBoundary(db, dao, alice);
      verifyP12ConcurrentBattlePassReplay(db, dao, alice);
      verifyDirectPurchaseFailClosedGuards(dir);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static Session makeSession(String account, long accountId, int charId) {
    Session session = new Session("sec-" + account, null, null);
    session.account(account);
    session.accountId(accountId);
    session.characterId(charId);
    return session;
  }

  private static void seedFullEntitlementSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL,"
              + " password_hash TEXT NOT NULL DEFAULT '', cash_point INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
              + " name TEXT NOT NULL, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 60,"
              + " gold INTEGER NOT NULL DEFAULT 0, delete_at TEXT)");
      st.execute(
          "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0,"
              + " vip_step INTEGER NOT NULL DEFAULT 1, membership_expire TEXT)");
      st.execute(
          "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER NOT NULL DEFAULT 0,"
              + " category TEXT NOT NULL DEFAULT '', price_point INTEGER NOT NULL DEFAULT 0,"
              + " discount_price INTEGER NOT NULL DEFAULT 0, on_shelf INTEGER NOT NULL DEFAULT 1,"
              + " is_cash_usable INTEGER NOT NULL DEFAULT 1, is_gold_usable INTEGER NOT NULL DEFAULT 0,"
              + " usable_class INTEGER NOT NULL DEFAULT 0, is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
              + " sale_period_start TEXT DEFAULT '', sale_period_end TEXT DEFAULT '',"
              + " limit_week TEXT DEFAULT '', limit_time TEXT DEFAULT '',"
              + " purchase_limit INTEGER NOT NULL DEFAULT 0, account_max_quantity INTEGER NOT NULL DEFAULT 0,"
              + " limit_product_count INTEGER NOT NULL DEFAULT 0, sold_count INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER,"
              + " character_id INTEGER, product_id TEXT, price_point INTEGER, cash_point_after INTEGER, result TEXT)");
      st.execute("INSERT INTO account(id,login,cash_point) VALUES(1,'alice_ent',2000),(2,'bob_ent',2000)");
      st.execute("INSERT INTO game_character(id,account_id,name,class_id,gold) VALUES(201,1,'Alice',1,5000),(202,2,'Bob',2,5000)");
      st.execute("INSERT INTO account_vip(account_id,vip_step,membership_expire) VALUES(1,2,'2099-01-01 00:00:00')");
    }
  }

  private static void verifyCrossCategoryOidRejected(Database db, P12WaveStateDao dao, Session alice)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,is_cash_usable)"
          + " VALUES('normal_potion_9001',9001,'CONSUME',90,1,1)");
    }
    byte[] oid9001 = new PacketWriter().u32(9001).toByteArray();
    Map<String, Object> bpOut = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem", new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, oid9001), bpOut);
    check(Integer.valueOf(1).equals(bpOut.get("Result")), "0xE58D rejects CONSUME oid=9001");
    Map<String, Object> cpOut = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem", new Packet(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, oid9001), cpOut);
    check("PAYMENT_REQUIRED".equals(cpOut.get("Result")), "0xE0E9 rejects CONSUME oid=9001");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 2000, "cash_point untouched on oid bypass");
    check(dao.countTableRows("p12_cashshop_entitlement", 201) == 0, "no entitlement row on oid bypass");
    check(queryInt(db, "SELECT COUNT(*) FROM p12_player_preferences WHERE character_id=201") == 0, "no preference row on oid bypass");
  }

  private static void verifyWhitelistLimitsAndStock(
      Database db, P12WaveStateDao dao, Session alice, Session bob) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,"
          + "is_cash_usable,usable_class,is_buyable_vip,limit_product_count,sold_count)"
          + " VALUES('battle_pass_s1',9002,'BATTLE_PASS',500,1,1,1,1,1,0)");
    }
    byte[] oid9002 = new PacketWriter().u32(9002).toByteArray();
    Map<String, Object> bobOut = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 202, bob, "CashShopSystem", new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, oid9002), bobOut);
    check(Integer.valueOf(1).equals(bobOut.get("Result")), "wrong class/non-VIP rejected for battle pass");
    Map<String, Object> firstOut = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem", new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, oid9002), firstOut);
    check(Integer.valueOf(9002).equals(firstOut.get("OidProduct")), "whitelisted battle pass succeeded");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 1500, "battle pass deducted 500 cash");
    check(queryInt(db, "SELECT sold_count FROM cash_product WHERE oid_product=9002") == 1, "sold_count incremented to 1");
    check("true".equals(dao.getPreference(201, "battle_pass_purchased", "")), "battle_pass_purchased persisted in tx");
    Map<String, Object> dupOut = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem", new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, oid9002), dupOut);
    check(Integer.valueOf(1).equals(dupOut.get("Result")), "duplicate battle pass purchase rejected");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 1500, "balance unchanged on duplicate");
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("UPDATE cash_product SET usable_class=0, is_buyable_vip=0 WHERE oid_product=9002");
    }
    Map<String, Object> soldOut = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 202, bob, "CashShopSystem", new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, oid9002), soldOut);
    check(Integer.valueOf(1).equals(soldOut.get("Result")), "sold-out battle pass rejected for second character");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=2") == 2000, "bob balance unchanged when sold out");
  }

  private static void verifyAtomicPreferenceRollback(Database db, P12WaveStateDao dao, Session alice)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,is_cash_usable,limit_product_count,sold_count)"
          + " VALUES('custom_package_9003',9003,'CUSTOM_PACKAGE',300,1,1,5,0)");
      st.execute("CREATE TRIGGER fail_custom_pref BEFORE INSERT ON p12_player_preferences"
          + " WHEN NEW.pref_key='cashshop_custom_pkg' BEGIN SELECT RAISE(ABORT,'sim_pref_fail'); END");
    }
    boolean threw = false;
    try {
      P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem",
          new Packet(P12EconomyService.OP_CASHSHOP_BUY_CUSTOM, new PacketWriter().u32(9003).toByteArray()), new LinkedHashMap<>());
    } catch (IllegalStateException expected) {
      threw = true;
    }
    check(threw, "preference write failure aborts atomic tx");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 1500, "cash rolled back on pref failure");
    check(queryInt(db, "SELECT sold_count FROM cash_product WHERE oid_product=9003") == 0, "sold_count rolled back");
    check(queryInt(db, "SELECT COUNT(*) FROM p12_cashshop_entitlement WHERE character_id=201 AND product_key='custom_package'") == 0,
        "entitlement rolled back on pref failure");
    check("".equals(dao.getPreference(201, "cashshop_custom_pkg", "")), "preference absent after rollback");
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("DROP TRIGGER fail_custom_pref");
    }
  }

  private static void verifyGoldLedgerAndLogAccuracy(Database db, P12WaveStateDao dao, Session alice)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,is_cash_usable,is_gold_usable)"
          + " VALUES('entitlement_c6c4',9004,'ENTITLEMENT',400,1,0,1)");
    }
    Map<String, Object> out = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_PLANT_SLOT, new byte[0]), out);
    check(Integer.valueOf(0).equals(out.get("Result")), "gold-only entitlement succeeded");
    check(queryInt(db, "SELECT gold FROM game_character WHERE id=201") == 4600, "gold reduced 5000->4600");
    check(queryInt(db, "SELECT COUNT(*) FROM economy_double_entry_journal WHERE asset_type='GOLD' AND reason_opcode="
        + P12EconomyService.OP_CASHSHOP_PLANT_SLOT) == 2, "double-entry GOLD debit/credit written");
    check(queryInt(db, "SELECT COALESCE(SUM(delta_amount),1) FROM economy_double_entry_journal WHERE asset_type='GOLD' AND reason_opcode="
        + P12EconomyService.OP_CASHSHOP_PLANT_SLOT) == 0, "GOLD journal pair balanced to zero");
    int loggedCashAfter = queryInt(db, "SELECT cash_point_after FROM cash_purchase_log WHERE product_id='entitlement_c6c4' ORDER BY id DESC LIMIT 1");
    check(loggedCashAfter == 1500 && loggedCashAfter != 4600, "cash_purchase_log records true cash_point not gold balance");
  }

  private static void verifyIntrusionRenewBillingAndCap(Database db, P12WaveStateDao dao, Session alice)
      throws Exception {
    Map<String, Object> uncfg = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]), uncfg);
    check(Integer.valueOf(1).equals(uncfg.get("Result")), "unconfigured 0x2184 rejected fail-closed");
    check(dao.loadProgressionLevel(201, "intrusion_shop_renew", 0) == 0, "intrusion_shop_renew stays 0 when unconfigured");
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,is_cash_usable,purchase_limit)"
          + " VALUES('entitlement_2184',9005,'ENTITLEMENT',100,1,1,2)");
    }
    Map<String, Object> r1 = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem", new Packet(P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]), r1);
    check(Integer.valueOf(1).equals(r1.get("RenewalCount")), "0x2184 1st renew succeeds count=1");
    Map<String, Object> r2 = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem", new Packet(P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]), r2);
    check(Integer.valueOf(2).equals(r2.get("RenewalCount")), "0x2184 2nd renew succeeds count=2");
    Map<String, Object> r3 = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem", new Packet(P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]), r3);
    check(Integer.valueOf(1).equals(r3.get("Result")), "0x2184 3rd renew rejected at purchase_limit=2");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 1300, "0x2184 deducted 200 total and held on 3rd reject");
    check(dao.loadProgressionLevel(201, "intrusion_shop_renew", 0) == 2, "intrusion_shop_renew capped at 2");
  }

  private static void verifyP12VipDriftAndMinimalSchema(
      Database db, P12WaveStateDao dao, Session bob) throws Exception {
    DateTimeFormatter ts = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,"
          + "is_cash_usable,usable_class,is_buyable_vip,limit_product_count,sold_count)"
          + " VALUES('battle_pass_vip1',9006,'BATTLE_PASS',200,1,1,0,1,5,0),"
          + "('battle_pass_vip2',9007,'BATTLE_PASS',200,1,1,0,2,5,0)");
      st.execute("INSERT INTO account_vip(account_id,vip_point,vip_step,membership_expire)"
          + " VALUES(2,300,3,NULL)");
    }
    int bobCash0 = queryInt(db, "SELECT cash_point FROM account WHERE id=2");
    Map<String, Object> v1Out = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 202, bob, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, new PacketWriter().u32(9006).toByteArray()), v1Out);
    check(Integer.valueOf(1).equals(v1Out.get("Result")),
        "P12 0xE58D rejects vip_step=3 NULL membership for is_buyable_vip=1");
    Map<String, Object> v2Out = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 202, bob, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, new PacketWriter().u32(9007).toByteArray()), v2Out);
    check(Integer.valueOf(1).equals(v2Out.get("Result")),
        "P12 0xE58D rejects vip_step=3 NULL membership for is_buyable_vip=2");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=2") == bobCash0,
        "P12 rejected VIP drift zero debit");
    check(queryInt(db, "SELECT sold_count FROM cash_product WHERE oid_product=9006") == 0
            && queryInt(db, "SELECT sold_count FROM cash_product WHERE oid_product=9007") == 0,
        "P12 rejected VIP drift zero sold_count");
    check(dao.countTableRows("p12_cashshop_entitlement", 202) == 0,
        "P12 rejected VIP drift zero entitlement");

    LocalDateTime shanghaiNow = ZonedDateTime.now(ZoneId.of("Asia/Shanghai")).toLocalDateTime();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("ALTER TABLE account_vip ADD COLUMN noble_ticket_expire TEXT");
      try (PreparedStatement upd = conn.prepareStatement(
          "UPDATE account_vip SET vip_step=1, membership_expire=NULL, noble_ticket_expire=? WHERE account_id=2")) {
        upd.setString(1, shanghaiNow.plusMinutes(5).format(ts));
        upd.executeUpdate();
      }
    }
    Map<String, Object> nobleOk = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 202, bob, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, new PacketWriter().u32(9007).toByteArray()), nobleOk);
    check(Integer.valueOf(9007).equals(nobleOk.get("OidProduct")),
        "P12 0xE58D accepts active noble_ticket_expire for is_buyable_vip=2");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=2") == bobCash0 - 200,
        "P12 active noble_ticket debited 200");
    check(queryInt(db, "SELECT sold_count FROM cash_product WHERE oid_product=9007") == 1,
        "P12 active noble_ticket incremented sold_count");
  }

  private static void verifyP12IntervalAndTimezoneBoundary(
      Database db, P12WaveStateDao dao, Session alice) throws Exception {
    DateTimeFormatter ts = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    LocalDateTime shanghaiNow = ZonedDateTime.now(ZoneId.of("Asia/Shanghai")).toLocalDateTime();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_cashshop_entitlement WHERE character_id=201 AND product_key='battle_pass'");
      st.execute("ALTER TABLE cash_product ADD COLUMN purchase_interval INTEGER NOT NULL DEFAULT 0");
      st.execute("INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,"
          + "is_cash_usable,usable_class,is_buyable_vip,purchase_interval,limit_product_count,sold_count)"
          + " VALUES('battle_pass_interval',9008,'BATTLE_PASS',200,1,1,0,0,60,5,0)");
      try (PreparedStatement ins = conn.prepareStatement(
          "INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,"
              + "is_cash_usable,usable_class,is_buyable_vip,sale_period_start,sale_period_end,limit_product_count,sold_count)"
              + " VALUES(?,?,?,?,1,1,0,1,?,?,5,0)")) {
        ins.setString(1, "battle_pass_tz_expired");
        ins.setLong(2, 9009L);
        ins.setString(3, "BATTLE_PASS");
        ins.setInt(4, 200);
        ins.setString(5, shanghaiNow.minusHours(1).format(ts));
        ins.setString(6, shanghaiNow.minusMinutes(1).format(ts));
        ins.executeUpdate();
        ins.setString(1, "battle_pass_tz_active");
        ins.setLong(2, 9010L);
        ins.setString(3, "BATTLE_PASS");
        ins.setInt(4, 200);
        ins.setString(5, shanghaiNow.minusMinutes(1).format(ts));
        ins.setString(6, shanghaiNow.plusMinutes(1).format(ts));
        ins.executeUpdate();
      }
    }
    int aliceCash0 = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
    Map<String, Object> intervalOut = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, new PacketWriter().u32(9008).toByteArray()), intervalOut);
    check(Integer.valueOf(1).equals(intervalOut.get("Result")),
        "P12 0xE58D rejects purchase_interval=60");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == aliceCash0,
        "P12 purchase_interval reject zero debit");

    try (Connection conn = db.open();
        PreparedStatement upd = conn.prepareStatement(
            "UPDATE account_vip SET vip_step=1, membership_expire=?, noble_ticket_expire=NULL WHERE account_id=1")) {
      upd.setString(1, shanghaiNow.minusMinutes(1).format(ts));
      upd.executeUpdate();
    }
    Map<String, Object> tzExpVip = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, new PacketWriter().u32(9010).toByteArray()), tzExpVip);
    check(Integer.valueOf(1).equals(tzExpVip.get("Result")),
        "P12 rejects Asia/Shanghai membership_expire 1m ago");

    try (Connection conn = db.open();
        PreparedStatement upd = conn.prepareStatement(
            "UPDATE account_vip SET vip_step=1, membership_expire=?, noble_ticket_expire=NULL WHERE account_id=1")) {
      upd.setString(1, shanghaiNow.plusMinutes(1).format(ts));
      upd.executeUpdate();
    }
    Map<String, Object> tzExpSale = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, new PacketWriter().u32(9009).toByteArray()), tzExpSale);
    check(Integer.valueOf(1).equals(tzExpSale.get("Result")),
        "P12 rejects Asia/Shanghai sale_period_end 1m ago");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == aliceCash0,
        "P12 timezone boundary rejections zero debit");

    Map<String, Object> tzActive = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, new PacketWriter().u32(9010).toByteArray()), tzActive);
    check(Integer.valueOf(9010).equals(tzActive.get("OidProduct")),
        "P12 accepts Asia/Shanghai active 1m boundary window and VIP");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == aliceCash0 - 200,
        "P12 timezone active boundary debited 200");
  }

  private static void verifyP12ConcurrentBattlePassReplay(
      Database db, P12WaveStateDao dao, Session alice) throws Exception {
    DateTimeFormatter ts = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    LocalDateTime shanghaiNow = ZonedDateTime.now(ZoneId.of("Asia/Shanghai")).toLocalDateTime();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_cashshop_entitlement WHERE character_id=201 AND product_key='battle_pass'");
      st.execute("UPDATE account SET cash_point=1000 WHERE id=1");
      st.execute("INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,"
          + "is_cash_usable,usable_class,is_buyable_vip,limit_product_count,sold_count)"
          + " VALUES('battle_pass_concurrent',9011,'BATTLE_PASS',400,1,1,0,1,5,0)");
      try (PreparedStatement upd = conn.prepareStatement(
          "UPDATE account_vip SET vip_step=1, membership_expire=?, noble_ticket_expire=NULL WHERE account_id=1")) {
        upd.setString(1, shanghaiNow.plusMinutes(10).format(ts));
        upd.executeUpdate();
      }
    }
    byte[] oid9011 = new PacketWriter().u32(9011).toByteArray();
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger rejectCount = new AtomicInteger();
    List<Throwable> errors = new ArrayList<>();
    Runnable task = () -> {
      ready.countDown();
      try {
        start.await();
        Map<String, Object> out = new LinkedHashMap<>();
        P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem",
            new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, oid9011), out);
        if (Integer.valueOf(9011).equals(out.get("OidProduct"))) {
          okCount.incrementAndGet();
        } else if (Integer.valueOf(1).equals(out.get("Result"))) {
          rejectCount.incrementAndGet();
        }
      } catch (Throwable err) {
        synchronized (errors) {
          errors.add(err);
        }
      }
    };
    Thread t1 = new Thread(task, "p12-bp-race-1");
    Thread t2 = new Thread(task, "p12-bp-race-2");
    t1.start();
    t2.start();
    ready.await();
    start.countDown();
    t1.join(5000L);
    t2.join(5000L);
    check(errors.isEmpty(), "concurrent battle pass threw no unexpected errors: " + errors);
    check(okCount.get() == 1 && rejectCount.get() == 1,
        "concurrent battle pass yields exactly 1 success and 1 reject (ok="
            + okCount.get() + ", reject=" + rejectCount.get() + ")");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == 600,
        "concurrent battle pass conserved cash_point=600");
    check(queryInt(db, "SELECT sold_count FROM cash_product WHERE oid_product=9011") == 1,
        "concurrent battle pass conserved sold_count=1");
  }

  private static List<String> queryAccountPasswordHashes(Database db) throws Exception {
    List<String> hashes = new ArrayList<>();
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement("SELECT password_hash FROM account");
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        String hash = rows.getString(1);
        if (hash != null && !hash.isEmpty()) {
          hashes.add(hash);
        }
      }
    }
    check(!hashes.isEmpty(), "test DB has seeded account password hashes");
    return hashes;
  }

  private static void testSwitchChannelClaimAndBanCheck(Database db, Path dbPath) throws Exception {
    AccountDao accountDao = new AccountDao(db);
    check(accountDao.findByLogin(null) == null, "findByLogin returns null for null");
    check(accountDao.findByLogin("   ") == null, "findByLogin returns null for blank");
    check(accountDao.findByLogin("no_such_user") == null, "findByLogin does not auto-create");
    long aliceId = GatewayHandler.lookupExistingAccountId(db, "alice");
    ServerConfig config =
        new ServerConfig(
            "127.0.0.1", 23333, 23332, 23331, dbPath.toString(), "", ServerConfig.FrameMode.FRAMED,
            4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO", false, 65389, false, false,
            "13", false, 6, 8, 30, 15, false, "", SoloBalance.VANILLA);
    LoginBusinessFrames frames = new LoginBusinessFrames(db, config, accountDao, () -> 0);

    Session gwAlice = new Session("sec-gw-alice", null, Stage.GATEWAY);
    gwAlice.account("alice");
    byte[] validClaim = extractSwitchClaimBody(frames.allowSwitchChannel(gwAlice).body());
    Session gameSession = new Session("sec-game-alice", null, Stage.GAME);
    check(frames.claimSwitch(gameSession, validClaim), "valid switch-channel claim succeeds");
    check("alice".equals(gameSession.account()), "claimSwitch binds session account");
    check(gameSession.accountId() == aliceId && aliceId > 0L, "claimSwitch binds DB accountId");

    byte[] preBanClaim = extractSwitchClaimBody(frames.allowSwitchChannel(gwAlice).body());
    setAccountBanned(db, aliceId, true);
    try {
      Session bannedSession = new Session("sec-game-banned", null, Stage.GAME);
      check(!frames.claimSwitch(bannedSession, preBanClaim), "banned account rejected at claimSwitch");
      check(bannedSession.account().isEmpty(), "rejected claimSwitch leaves account empty");
      check(bannedSession.accountId() == -1L, "rejected claimSwitch leaves accountId unbound");

      System.setProperty(P12CombatStageService.GM_ACCOUNTS_PROP, "alice");
      try {
        check(
            !P12CombatStageService.hasGmPrivilege(new P12WaveStateDao(db), gameSession),
            "online banned session blocked by hasGmPrivilege");
      } finally {
        System.clearProperty(P12CombatStageService.GM_ACCOUNTS_PROP);
      }
    } finally {
      setAccountBanned(db, aliceId, false);
    }

    verifySelectCharacterAndAccountReset(gameSession, aliceId);
  }

  private static void verifySelectCharacterAndAccountReset(Session gameSession, long aliceId) {
    CharacterDao.Character foreignRole =
        new CharacterDao.Character(202L, aliceId + 1L, 0, "Foreign", 1, 1, 0L, 0L, 0L, null, null);
    boolean threwMismatch = false;
    try {
      gameSession.selectCharacter(foreignRole);
    } catch (IllegalStateException expected) {
      threwMismatch = true;
    }
    check(threwMismatch, "selectCharacter rejects foreign accountId");
    gameSession.account("bob");
    check(gameSession.accountId() == -1L, "session.account switch resets accountId to -1");
    gameSession.selectCharacter(foreignRole);
    check(gameSession.accountId() == aliceId + 1L, "selectCharacter syncs unbound session accountId");
  }

  private static byte[] extractSwitchClaimBody(byte[] allowBody) {
    PacketReader reader = new PacketReader(allowBody);
    reader.u32();
    int start = 4;
    for (int i = 0; i < 3; i++) {
      int chars = reader.u16();
      reader.bytes(chars * 2);
    }
    int end = allowBody.length - reader.remaining();
    return Arrays.copyOfRange(allowBody, start, end);
  }

  private static void setAccountBanned(Database db, long accountId, boolean banned) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement("UPDATE account SET banned = ? WHERE id = ?")) {
      stmt.setInt(1, banned ? 1 : 0);
      stmt.setLong(2, accountId);
      stmt.executeUpdate();
    }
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
      verifyUnselectedBlockedAndAllowed(ctx, handler, channel);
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

  private static void verifyUnselectedBlockedAndAllowed(
      GameContext ctx, GameHandler handler, EmbeddedChannel channel) {
    Session lobby = new Session("sec-lobby", channel, Stage.GAME);
    lobby.account("alice");
    lobby.accountId(1L);
    ctx.sessions().add(lobby);
    ctx.sessions().claimAccountOwnership(lobby);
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
    check(drainOpcodes(channel).isEmpty(), "unselected OP_CASH_PRODUCT_LIST blocked");
    handler.onPacket(lobby, new Packet(0x97DB, new byte[0]));
    check(drainOpcodes(channel).isEmpty(), "unselected OP_GATEWAY_COMMAND blocked");
    handler.onPacket(lobby, new Packet(0x80EA, signedEmptyEnvelope(0x80EA)));
    check(!drainOpcodes(channel).isEmpty(), "unselected gateway.settings 0x80EA allowed");
  }

  private static void verifyMissingAndValidCharacterStageOps(
      GameContext ctx, GameHandler handler, EmbeddedChannel channel) {
    Session stale = new Session("sec-stale", channel, Stage.GAME);
    stale.account("alice");
    stale.accountId(1L);
    stale.characterId(999999);
    ctx.sessions().add(stale);
    ctx.sessions().claimAccountOwnership(stale);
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
    ctx.sessions().add(valid);
    ctx.sessions().claimAccountOwnership(valid);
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

  private static void testPendingCaptchaDispatchGateAndReloginResend(Path dir) throws Exception {
    Path captchaDbPath = dir.resolve("captcha-gate.db");
    Path resMinimal = Path.of("resource-minimal");
    if (!Files.isDirectory(resMinimal)) {
      resMinimal = Path.of("../resource-minimal");
    }
    ServerConfig config = new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331, captchaDbPath.toString(),
        resMinimal.toAbsolutePath().toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", SoloBalance.VANILLA);
    Database captchaDb = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedGateDb(captchaDb);
      try (Connection gc = captchaDb.open(); Statement gst = gc.createStatement()) {
        gst.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
        gst.execute("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id TEXT NOT NULL UNIQUE, promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 1, capacity INTEGER NOT NULL DEFAULT 30, novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0, notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '', notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        gst.execute("CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, grade TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL)");
        gst.execute("CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, memo TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL, PRIMARY KEY(guild_id, character_id))");
        gst.execute("CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, inviter_id INTEGER NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(guild_id, character_id))");
        gst.execute("CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY, state TEXT NOT NULL, updated_at INTEGER NOT NULL)");
        gst.execute("INSERT OR IGNORE INTO guild_rule(key, value, source) VALUES('novice_join_level','1','test'),('novice_leave_level','50','test'),('novice_id','novice_guild','test'),('novice_capacity','100','test'),('novice_level','1','test'),('novice_name','Novice','test'),('novice_master','Master','test'),('novice_notice_title','','test'),('novice_notice_content','','test')");
        gst.execute("INSERT OR IGNORE INTO game_guild(guild_id, level, capacity, novice, hidden) VALUES('novice_guild', 1, 100, 1, 1)");
        gst.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
        gst.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
        gst.execute("INSERT INTO InventoryExtendLevelInfo(ExpandLevel, SlotSize, CashInventoryNumber, src_file) VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
        gst.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY CHECK(id=1), base_max INTEGER NOT NULL, source TEXT NOT NULL)");
        gst.execute("CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT NOT NULL, step_level INTEGER NOT NULL, bonus INTEGER NOT NULL, source TEXT NOT NULL, PRIMARY KEY(vip_step, step_level))");
        gst.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
        gst.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max, source) VALUES(1, 100, 'test')");
        gst.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0)");
        gst.execute("CREATE TABLE IF NOT EXISTS tutorial_progress_marker(tutorial_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1)");
        gst.execute("CREATE TABLE IF NOT EXISTS character_tutorial_state(character_id INTEGER NOT NULL, tutorial_id TEXT NOT NULL, PRIMARY KEY(character_id, tutorial_id))");
        gst.execute("CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy(tutorial_id TEXT PRIMARY KEY, suppress_notice INTEGER NOT NULL DEFAULT 0)");
        gst.execute("CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER NOT NULL, equip_part TEXT NOT NULL, PRIMARY KEY(character_id, equip_part))");
        gst.execute("CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INTEGER NOT NULL)");
        gst.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL DEFAULT 'ROLE', code TEXT NOT NULL DEFAULT 'NORMAL')");
        gst.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT, AcceptNpcId TEXT, CompleteNpcId TEXT)");
        gst.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER NOT NULL, quest_id TEXT NOT NULL, state TEXT NOT NULL, on_notice INTEGER NOT NULL DEFAULT 0, notice_order INTEGER, quest_type TEXT, PRIMARY KEY(character_id, quest_id))");
        gst.execute("CREATE TABLE IF NOT EXISTS character_quest_objective(character_id INTEGER NOT NULL, quest_id TEXT NOT NULL, condition_type TEXT NOT NULL, condition_key TEXT NOT NULL, required_count INTEGER NOT NULL DEFAULT 0, remaining_count INTEGER NOT NULL DEFAULT 0, approved_stages TEXT NOT NULL DEFAULT '')");
        gst.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER NOT NULL, quest_id TEXT NOT NULL, completed_count INTEGER NOT NULL DEFAULT 1, completed_at INTEGER NOT NULL DEFAULT 0, submitted_at INTEGER, archived_at INTEGER, quest_type TEXT, PRIMARY KEY(character_id, quest_id))");
        gst.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT, definition_xml TEXT)");
        gst.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT NOT NULL DEFAULT '', stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, source TEXT NOT NULL DEFAULT 'test')");
        gst.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT NOT NULL)");
        gst.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT)");
        gst.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(quest_id TEXT NOT NULL, event TEXT NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL)");
        gst.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, license_type INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL DEFAULT '', granted_at TEXT DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, stage_id, difficulty))");
        gst.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER NOT NULL)");
        gst.execute("CREATE TABLE IF NOT EXISTS character_item_quick_slot(character_id INTEGER NOT NULL, skill_tab INTEGER NOT NULL DEFAULT 0, slot INTEGER NOT NULL, item_id TEXT NOT NULL, PRIMARY KEY(character_id, skill_tab, slot))");
        try { gst.execute("ALTER TABLE ClassInfo ADD COLUMN DefaultQuest TEXT"); } catch (Exception ignored) {}
      }
      org.jfzr.data.RoleProtocolMigration.apply(captchaDb, config.resourceRoot());
      Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, captchaDb);
      GameHandler handler = new GameHandler(ctx);
      verifyPendingCaptchaDispatchGateAndReloginResend(ctx, handler);
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        captchaDb.close();
      }
      Files.deleteIfExists(captchaDbPath);
      Files.deleteIfExists(Path.of(captchaDbPath + "-wal"));
      Files.deleteIfExists(Path.of(captchaDbPath + "-shm"));
    }
  }

  private static void verifyPendingCaptchaDispatchGateAndReloginResend(
      GameContext ctx, GameHandler handler) {
    java.util.concurrent.atomic.AtomicLong fakeNow =
        new java.util.concurrent.atomic.AtomicLong(1_700_600_000_000L);
    P12EventSessionService.setCaptchaClockForTest(fakeNow::get);
    P12EventSessionService.clearCaptchaStateForTest();
    try {
      // 1. Pending captcha blocks OP_STAGE_ENTER (26606), allows 0xABA7 and OP_LOGOFF,
      //    and resumes OP_STAGE_ENTER immediately after passing 0xABA7.
      EmbeddedChannel ch1 = new EmbeddedChannel();
      try {
        Session s1 = new Session("sec-captcha-1", ch1, Stage.GAME);
        s1.account("alice");
        s1.accountId(1L);
        var role = ctx.characters().findById(1L);
        check(role != null, "seeded character exists for captcha gate regression");
        s1.selectCharacter(role);
        ctx.sessions().add(s1);
        ctx.sessions().claimAccountOwnership(s1);

        check(P12EventSessionService.issueCaptchaChallenge(ctx, s1), "issue captcha on s1");
        List<Packet> issuedPackets = drainPackets(ch1, ctx.frameCodec());
        Packet issue1 =
            issuedPackets.stream()
                .filter(p -> p.opcode() == P12EventSessionService.OP_ISSUE_CAPTCHA)
                .findFirst()
                .orElse(null);
        check(issue1 != null, "s1 receives 0x8A67");
        String key1 =
            String.valueOf(
                P12BinaryWireCodec.decodeS2c(
                        P12EventSessionService.OP_ISSUE_CAPTCHA, issue1.body())
                    .get("Key"));

        handler.onPacket(s1, new Packet(26606, new byte[0]));
        check(
            drainOpcodes(ch1).isEmpty() && s1.currentStage() == null,
            "pending captcha blocks OP_STAGE_ENTER in GameHandler.dispatchTarget");

        handler.onPacket(
            s1,
            new Packet(
                P12EventSessionService.OP_VALIDATE_CAPTCHA,
                wrapSignedEnvelope(
                    P12EventSessionService.OP_VALIDATE_CAPTCHA,
                    new PacketWriter().bytes(RoleListBuilder.wstr(key1)).toByteArray())));
        List<Packet> passPackets = drainPackets(ch1, ctx.frameCodec());
        check(passPackets.size() == 1, "0xABA7 allowed during pending captcha");
        check(!P12EventSessionService.hasPendingCaptcha(1), "0xABA7 clears pending captcha");

        handler.onPacket(s1, new Packet(26606, new byte[0]));
        check(
            drainOpcodes(ch1).contains(42021),
            "OP_STAGE_ENTER resumes immediately after passing 0xABA7");

        // Re-issue and verify OP_LOGOFF (0x7B9C) is allowed during pending captcha.
        check(P12EventSessionService.issueCaptchaChallenge(ctx, s1), "re-issue captcha before logoff");
        drainOpcodes(ch1);
        handler.onPacket(s1, new Packet(P12EventSessionService.OP_LOGOFF, new byte[0]));
        check(drainOpcodes(ch1).contains(0xD925), "OP_LOGOFF allowed during pending captcha");
        check(P12EventSessionService.hasPendingCaptcha(1), "pending captcha survives OP_LOGOFF");
      } finally {
        ch1.finishAndReleaseAll();
      }

      // 2. Relogin via OP_SELECT_PLAYER (36015) resends 0x8A67 and preserves failCount/cooldown.
      byte[] selectHeroA = RoleListBuilder.wstr("HeroA");
      String rotatedAfterCooldown;
      EmbeddedChannel ch2 = new EmbeddedChannel();
      try {
        Session s2 = new Session("sec-captcha-2", ch2, Stage.GAME);
        s2.account("alice");
        s2.accountId(1L);
        ctx.sessions().add(s2);
        ctx.sessions().claimAccountOwnership(s2);

        handler.onPacket(s2, new Packet(36015, selectHeroA));
        List<Packet> burst2 = drainPackets(ch2, ctx.frameCodec());
        check(
            burst2.stream().anyMatch(p -> p.opcode() == P12EventSessionService.OP_ISSUE_CAPTCHA),
            "relogin OP_SELECT_PLAYER resends pending 0x8A67");

        byte[] wrongAnswer =
            wrapSignedEnvelope(
                P12EventSessionService.OP_VALIDATE_CAPTCHA,
                new PacketWriter().bytes(RoleListBuilder.wstr("BADKEY")).toByteArray());
        String rotated = "";
        for (int i = 0; i < 3; i++) {
          handler.onPacket(
              s2, new Packet(P12EventSessionService.OP_VALIDATE_CAPTCHA, wrongAnswer));
          List<Packet> reps = drainPackets(ch2, ctx.frameCodec());
          check(reps.size() == 1, "wrong 0xABA7 emits reply");
          Map<String, Object> f =
              P12BinaryWireCodec.decodeReply(
                  P12BinaryWireCodec.route(P12EventSessionService.OP_VALIDATE_CAPTCHA),
                  reps.get(0).body());
          rotated = String.valueOf(f.get("NewCaptchaKey"));
        }
        rotatedAfterCooldown = rotated;
        handler.onDisconnect(s2);
        ctx.sessions().remove(s2);
      } finally {
        ch2.finishAndReleaseAll();
      }

      EmbeddedChannel ch3 = new EmbeddedChannel();
      try {
        Session s3 = new Session("sec-captcha-3", ch3, Stage.GAME);
        s3.account("alice");
        s3.accountId(1L);
        ctx.sessions().add(s3);
        ctx.sessions().claimAccountOwnership(s3);

        handler.onPacket(s3, new Packet(36015, selectHeroA));
        Packet resent =
            drainPackets(ch3, ctx.frameCodec()).stream()
                .filter(p -> p.opcode() == P12EventSessionService.OP_ISSUE_CAPTCHA)
                .reduce((a, b) -> b)
                .orElse(null);
        check(resent != null, "relogin in cooldown resends 0x8A67");
        String resentKey =
            String.valueOf(
                P12BinaryWireCodec.decodeS2c(
                        P12EventSessionService.OP_ISSUE_CAPTCHA, resent.body())
                    .get("Key"));
        check(rotatedAfterCooldown.equals(resentKey), "resent 0x8A67 keeps rotated key");

        fakeNow.addAndGet(5_000L);
        byte[] correctBody =
            wrapSignedEnvelope(
                P12EventSessionService.OP_VALIDATE_CAPTCHA,
                new PacketWriter().bytes(RoleListBuilder.wstr(resentKey)).toByteArray());
        handler.onPacket(s3, new Packet(P12EventSessionService.OP_VALIDATE_CAPTCHA, correctBody));
        Map<String, Object> cdFields =
            P12BinaryWireCodec.decodeReply(
                P12BinaryWireCodec.route(P12EventSessionService.OP_VALIDATE_CAPTCHA),
                drainPackets(ch3, ctx.frameCodec()).get(0).body());
        check(
            ((Number) cdFields.get("Result")).intValue() == 2
                && ((Number) cdFields.get("FailCount")).intValue() == 3,
            "relogin preserves failCount=3 and cooldown");

        fakeNow.addAndGet(26_000L);
        handler.onPacket(s3, new Packet(P12EventSessionService.OP_VALIDATE_CAPTCHA, correctBody));
        Map<String, Object> okFields =
            P12BinaryWireCodec.decodeReply(
                P12BinaryWireCodec.route(P12EventSessionService.OP_VALIDATE_CAPTCHA),
                drainPackets(ch3, ctx.frameCodec()).get(0).body());
        check(((Number) okFields.get("Result")).intValue() == 0, "0xABA7 unlocks after cooldown");

        // 3. Exceeding 5-minute TTL stops relogin resend and allows fresh issueCaptchaChallenge.
        check(P12EventSessionService.issueCaptchaChallenge(ctx, s3), "issue before TTL expiry");
        drainOpcodes(ch3);
        handler.onDisconnect(s3);
        ctx.sessions().remove(s3);
      } finally {
        ch3.finishAndReleaseAll();
      }

      fakeNow.addAndGet(5L * 60L * 1000L + 1_000L);
      EmbeddedChannel ch4 = new EmbeddedChannel();
      try {
        Session s4 = new Session("sec-captcha-4", ch4, Stage.GAME);
        s4.account("alice");
        s4.accountId(1L);
        ctx.sessions().add(s4);
        ctx.sessions().claimAccountOwnership(s4);

        handler.onPacket(s4, new Packet(36015, selectHeroA));
        check(
            drainPackets(ch4, ctx.frameCodec()).stream()
                .noneMatch(p -> p.opcode() == P12EventSessionService.OP_ISSUE_CAPTCHA),
            "expired challenge is not resent on relogin after >5m TTL");
        check(
            P12EventSessionService.issueCaptchaChallenge(ctx, s4),
            "fresh issueCaptchaChallenge succeeds after >5m TTL");
        check(
            drainOpcodes(ch4).contains(P12EventSessionService.OP_ISSUE_CAPTCHA),
            "fresh 0x8A67 emitted after >5m TTL");
      } finally {
        ch4.finishAndReleaseAll();
      }
    } finally {
      P12EventSessionService.setCaptchaClockForTest(null);
      P12EventSessionService.clearCaptchaStateForTest();
      P12WaveRouter.shutdownBatchEngine(ctx.database());
    }
  }

  private static byte[] wrapSignedEnvelope(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = 0;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int crc = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      crc ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        crc = ((crc << 1) ^ ((crc & 0x8000) == 0 ? 0 : 0x8005)) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (crc >>> 8);
    body[payload.length + 2] = (byte) crc;
    return body;
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel, FrameCodec codec) {
    channel.runPendingTasks();
    List<Packet> packets = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        byte[] raw = new byte[buf.readableBytes()];
        buf.readBytes(raw);
        Packet inner = FrameCodec.unwrapContainer(raw);
        if (inner != null) {
          packets.add(inner);
          continue;
        }
        FrameCodec.Decoded decoded = codec.tryDecode(raw, raw.length);
        if (decoded.frame() != null) {
          packets.add(decoded.frame());
        }
      } finally {
        buf.release();
      }
    }
    return packets;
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
      s.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo("
              + "row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT, BaseStatusId TEXT,"
              + " ActionListId TEXT, StageDefaultActionId TEXT, VillageDefaultActionId TEXT,"
              + " DefaultCustomizing_SelectedSkinColorIndex INTEGER DEFAULT 0,"
              + " DefaultStage TEXT, IsCreateableClass TEXT)");
      s.execute(
          "INSERT OR IGNORE INTO ClassInfo(ClassType, Id, BaseStatusId, ActionListId,"
              + " StageDefaultActionId, VillageDefaultActionId, DefaultStage, IsCreateableClass)"
              + " VALUES ('1', 'WARRIOR', 'Strength', 'WarriorAction', 'Stand', 'Stand',"
              + " 'Ep01Village01', 'true')");
      s.execute(
          "CREATE TABLE IF NOT EXISTS DefaultStatusData("
              + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      s.execute(
          "INSERT OR IGNORE INTO DefaultStatusData(row_id, Key, StatusType, Range) VALUES"
              + " (1,'AttackPower','Int','(0, 999999999)'),"
              + " (2,'MaxHp','Int','(1, 999999999)'),"
              + " (3,'MaxMp','Int','(1, 999999999)')");
      s.execute(
          "CREATE TABLE IF NOT EXISTS Skill("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT,"
              + " SkillType TEXT, IsCatalapisSkill TEXT, SkillDetailInfo_SpToLearn INTEGER,"
              + " SkillDetailInfo_MinLevelToLearn INTEGER, SkillDetailInfo_LearnInterval INTEGER,"
              + " SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_AutoLearnSkillLevel INTEGER,"
              + " SkillDetailInfo_LimitedLevel INTEGER)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS promotion_default_quick_slot("
              + "class_id TEXT, slot INTEGER, skill_id TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS skill_level_growth_rule("
              + "skill_id TEXT PRIMARY KEY, enabled INTEGER)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS character_quick_slot_state("
              + "character_id INTEGER PRIMARY KEY)");
      s.execute("INSERT OR IGNORE INTO character_quick_slot_state(character_id) VALUES(1)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment ("
              + "character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL,"
              + " source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP,"
              + " instance_id INTEGER, PRIMARY KEY(character_id, slot))");
      s.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0,"
              + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER DEFAULT 0,"
              + " item_row_id INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL DEFAULT '',"
              + " grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100,"
              + " tab INTEGER NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
              + " equipped INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, EquipPosition TEXT, Grade TEXT, LimitLevel TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT, EquipInfo_MaxDurability TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT NOT NULL, item_level INTEGER, grade TEXT, equip_category TEXT, equip_part TEXT, base_status_id TEXT, attack_power REAL, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS EquipSlotIndex(slot_name TEXT PRIMARY KEY, slot_index INTEGER NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT, equip_tab TEXT, tab_index INTEGER, slot_index INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))");
      s.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER NOT NULL, status_key TEXT NOT NULL, factor REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(level, status_key))");
      s.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY, attack_power REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY, panel_attack_power REAL NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER DEFAULT 0, tier TEXT DEFAULT 'BRONZE', sub INTEGER DEFAULT 1)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL, status_key TEXT NOT NULL, value INTEGER DEFAULT 0, PRIMARY KEY(character_id, status_key))");
      s.execute("CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_title(character_id INTEGER NOT NULL, oid INTEGER NOT NULL, title_id TEXT NOT NULL, PRIMARY KEY(character_id, oid))");
      s.execute("CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT)");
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

  private static void testGatewayEntryAndRelogonGuard(Path dir) throws Exception {
    Path gwDbPath = dir.resolve("gw-guard.db");
    ServerConfig config = new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331, gwDbPath.toString(), dir.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", SoloBalance.VANILLA);
    Database gwDb = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedGateDb(gwDb);
      try (Connection conn = gwDb.open();
          PreparedStatement upd = conn.prepareStatement("UPDATE account SET password_hash=? WHERE login='alice'");
          PreparedStatement ins = conn.prepareStatement(
              "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(2,'bob',?,50,25)")) {
        upd.setString(1, GatewayHandler.hashSaltedPassword("AlicePass1!"));
        upd.executeUpdate();
        ins.setString(1, GatewayHandler.hashSaltedPassword("BobPass1!"));
        ins.executeUpdate();
      }
      Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, gwDb);
      GatewayHandler gateway = new GatewayHandler(ctx);
      try {
        verifyUnauthenticatedGatewayRejected(ctx, gateway);
        verifyAuthenticatedGatewayAndRelogonBlocked(gateway, 1L);
      } finally {
        gateway.close();
      }
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        gwDb.close();
      }
      Files.deleteIfExists(gwDbPath);
      Files.deleteIfExists(Path.of(gwDbPath + "-wal"));
      Files.deleteIfExists(Path.of(gwDbPath + "-shm"));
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

  private static void verifyUnauthenticatedGatewayRejected(GameContext ctx, GatewayHandler gateway) {
    int[] blockedOps = {33002, 63849, 58185, 63239, 32119, 0x9999};
    for (int op : blockedOps) {
      EmbeddedChannel ch = new EmbeddedChannel();
      try {
        Session unauth = new Session("gw-unauth-" + op, ch, Stage.GATEWAY);
        gateway.onPacket(unauth, new Packet(op, new byte[0]));
        check(unauth.isRevoked(), "unauthenticated gateway op=0x" + Integer.toHexString(op) + " revokes session");
        check(!ch.isOpen(), "unauthenticated gateway op=0x" + Integer.toHexString(op) + " closes channel");
        check(!unauth.keepAliveStarted(), "unauthenticated gateway op does not start keepAlive");
        check(!unauth.shutdownRequested(), "unauthenticated gateway op does not set shutdownRequested");
        check(drainOpcodes(ch).isEmpty(), "unauthenticated gateway op emits no business frames");
        gateway.onPacket(unauth, buildLogonPacket("alice", "AlicePass1!"));
        check(unauth.account().isEmpty(), "revoked gateway session ignores subsequent OP_LOGON");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    check(!ctx.unhandledOpcodes().contains(0x9999),
        "unauthenticated unknown opcode does not pollute unhandledOpcodes");
  }

  private static void verifyAuthenticatedGatewayAndRelogonBlocked(GatewayHandler gateway, long aliceId) {
    EmbeddedChannel okCh = new EmbeddedChannel();
    try {
      Session ok = new Session("gw-auth-ok", okCh, Stage.GATEWAY);
      gateway.onPacket(ok, buildLogonPacket("alice", "AlicePass1!"));
      awaitEmbeddedLogon(okCh, ok);
      check(okCh.isOpen() && !ok.isRevoked(), "valid OP_LOGON keeps gateway channel open");
      check("alice".equals(ok.account()) && ok.accountId() == aliceId, "valid OP_LOGON binds account and id");
      check(ok.keepAliveStarted(), "valid OP_LOGON starts keepAlive");
      gateway.onPacket(ok, new Packet(58185, new byte[0]));
      check(
          ok.shutdownRequested() && ok.isRevoked() && !okCh.isOpen(),
          "authenticated gateway session revokes and closes on 58185");
    } finally {
      okCh.finishAndReleaseAll();
    }

    for (String target : new String[] {"bob", "alice"}) {
      String password = "bob".equals(target) ? "BobPass1!" : "AlicePass1!";
      EmbeddedChannel ch = new EmbeddedChannel();
      try {
        Session sess = new Session("gw-relogon-" + target, ch, Stage.GATEWAY);
        gateway.onPacket(sess, buildLogonPacket("alice", "AlicePass1!"));
        awaitEmbeddedLogon(ch, sess);
        check("alice".equals(sess.account()) && sess.accountId() == aliceId && ch.isOpen(),
            "initial OP_LOGON succeeds before duplicate logon check");
        gateway.onPacket(sess, buildLogonPacket(target, password));
        check(sess.isRevoked(), "duplicate OP_LOGON (" + target + ") revokes session");
        check(!ch.isOpen(), "duplicate OP_LOGON (" + target + ") closes channel");
        check("alice".equals(sess.account()) && sess.accountId() == aliceId,
            "duplicate OP_LOGON (" + target + ") does not overwrite bound account");
      } finally {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static Packet buildLogonPacket(String account, String loginKey) {
    PacketWriter w = new PacketWriter();
    byte[] accBytes = account.getBytes(StandardCharsets.UTF_16LE);
    w.u16(account.length() + 1);
    w.bytes(accBytes);
    w.u16(0);
    w.u16(1);
    w.u16(0);
    byte[] keyBytes = loginKey.getBytes(StandardCharsets.ISO_8859_1);
    w.u16(keyBytes.length + 1);
    w.bytes(keyBytes);
    w.u8(0);
    w.u8(0);
    w.u8(0);
    w.u16(4);
    w.bytes("sig".getBytes(StandardCharsets.ISO_8859_1));
    w.u8(0);
    return new Packet(28971, w.toByteArray());
  }

  private static void testAccountLoginNocaseAndLauncherBan(Path dir) throws Exception {
    Path dbPath = dir.resolve("nocase-ban.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      LauncherAccounts launcher = new LauncherAccounts(db);
      AccountDao accountDao = new AccountDao(db);

      launcher.register("AliceUser", "StrongPass1!");
      expectThrows(
          () -> launcher.register("aliceuser", "OtherPass1!"),
          "register rejects lowercase variant aliceuser after AliceUser");
      expectThrows(
          () -> launcher.register("ALICEUSER", "OtherPass1!"),
          "register rejects uppercase variant ALICEUSER after AliceUser");
      verifyNocaseIndexAndLookups(db, launcher, accountDao);
      verifyLauncherCharsetAndFairPlayBan(db, launcher);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    }
  }

  private static void verifyNocaseIndexAndLookups(
      Database db, LauncherAccounts launcher, AccountDao accountDao) throws Exception {
    boolean rawConflict = false;
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(login,password_hash) VALUES('aliceuser','x')");
    } catch (SQLException expected) {
      rawConflict = true;
    }
    check(rawConflict, "schema.sql idx_account_login_nocase blocks case-variant INSERT");

    AccountDao.Account byExact = accountDao.findByLogin("AliceUser");
    AccountDao.Account byLower = accountDao.findByLogin("aliceuser");
    AccountDao.Account createdLower = accountDao.findOrCreate("aliceuser", "OtherPass1!");
    check(byExact != null && byLower != null && byExact.id() == byLower.id(),
        "AccountDao.findByLogin matches case-insensitively");
    check(createdLower.id() == byExact.id(),
        "AccountDao.findOrCreate reuses existing case-variant account");
    check(queryInt(db, "SELECT COUNT(*) FROM account") == 1,
        "account table contains only one row for AliceUser/aliceuser");

    long gwExact = GatewayHandler.lookupExistingAccountId(db, "AliceUser");
    long gwLower = GatewayHandler.lookupExistingAccountId(db, "aliceuser");
    check(gwExact == byExact.id() && gwLower == byExact.id(),
        "GatewayHandler.lookupExistingAccountId matches case-insensitively");
    System.setProperty(GatewayHandler.ALLOW_TEST_AUTO_CREATE_PROP, "true");
    try {
      check(GatewayHandler.authenticateOrCreateAccount(db, "aliceuser", "OtherPass1!") == -1L,
          "GatewayHandler rejects wrong password on case-variant without creating duplicate");
      check(GatewayHandler.authenticateOrCreateAccount(db, "aliceuser", "StrongPass1!") == byExact.id(),
          "GatewayHandler authenticates case-variant with original password");
    } finally {
      System.clearProperty(GatewayHandler.ALLOW_TEST_AUTO_CREATE_PROP);
    }
    check(launcher.authenticate("AliceUser", "StrongPass1!"),
        "launcher authenticates AliceUser before ban");
    check(launcher.authenticate("aliceuser", "StrongPass1!"),
        "launcher authenticates aliceuser before ban");
  }

  private static void verifyLauncherCharsetAndFairPlayBan(Database db, LauncherAccounts launcher)
      throws Exception {
    String tooLong = "a".repeat(33);
    expectThrows(() -> launcher.register("bad.name", "StrongPass1!"),
        "launcher rejects dot in account name");
    expectThrows(() -> launcher.register("bad-name", "StrongPass1!"),
        "launcher rejects hyphen in account name");
    expectThrows(() -> launcher.register(tooLong, "StrongPass1!"),
        "launcher rejects 33-char account name");
    check(!GatewayHandler.isValidAccountName("bad.name")
            && !GatewayHandler.isValidAccountName("bad-name")
            && !GatewayHandler.isValidAccountName(tooLong),
        "GatewayHandler aligns charset and length bounds with LauncherAccounts");
    check(!launcher.authenticate(tooLong, "StrongPass1!"),
        "launcher.authenticate rejects 33-char account name");

    long banId;
    try (Connection conn = db.open()) {
      banId = FairPlayBanStore.ban(conn, "ACCOUNT", "aliceuser", 3600L, "nocase_test", "gm");
    }
    check(banId > 0L, "FairPlayBanStore recorded active ACCOUNT ban");
    check(!launcher.authenticate("AliceUser", "StrongPass1!"),
        "launcher rejects AliceUser when FairPlay ACCOUNT ban is active");
    check(!launcher.authenticate("aliceuser", "StrongPass1!"),
        "launcher rejects aliceuser when FairPlay ACCOUNT ban is active");
    check(FairPlayBanStore.activeBan(db, "AliceUser", 0L, "") != null,
        "FairPlayBanStore.activeBan matches AliceUser");

    try (Connection conn = db.open()) {
      check(FairPlayBanStore.unban(conn, banId, "gm"), "FairPlayBanStore unban succeeded");
    }
    check(launcher.authenticate("AliceUser", "StrongPass1!"),
        "launcher accepts AliceUser again after FairPlay unban");
  }

  private static void verifyConcurrentBattlePassReplay(Database db, P12WaveStateDao dao, Session bob)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,"
          + "is_cash_usable,limit_product_count,sold_count)"
          + " VALUES('battle_pass_s2',9006,'BATTLE_PASS',500,1,1,10,0)");
    }
    byte[] oid9006 = new PacketWriter().u32(9006).toByteArray();
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Map<String, Object>> f1 = pool.submit(() -> {
        start.await();
        Map<String, Object> out = new LinkedHashMap<>();
        P12EconomyService.handleWave2(
            dao, 202, bob, "CashShopSystem", new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, oid9006), out);
        return out;
      });
      Future<Map<String, Object>> f2 = pool.submit(() -> {
        start.await();
        Map<String, Object> out = new LinkedHashMap<>();
        P12EconomyService.handleWave2(
            dao, 202, bob, "CashShopSystem", new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, oid9006), out);
        return out;
      });
      start.countDown();
      Map<String, Object> r1 = f1.get();
      Map<String, Object> r2 = f2.get();
      int okCount = (Integer.valueOf(9006).equals(r1.get("OidProduct")) ? 1 : 0)
          + (Integer.valueOf(9006).equals(r2.get("OidProduct")) ? 1 : 0);
      int rejCount = (Integer.valueOf(1).equals(r1.get("Result")) ? 1 : 0)
          + (Integer.valueOf(1).equals(r2.get("Result")) ? 1 : 0);
      check(okCount == 1 && rejCount == 1, "concurrent 0xE58D replay yields 1 success and 1 reject");
    } finally {
      pool.shutdownNow();
    }
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=2") == 1500, "concurrent 0xE58D deducts once");
    check(queryInt(db, "SELECT sold_count FROM cash_product WHERE oid_product=9006") == 1, "concurrent 0xE58D increments sold_count once");
    check(queryInt(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE character_id=202 AND product_id='battle_pass_s2'") == 1,
        "concurrent 0xE58D writes 1 purchase log");
    check(queryInt(db, "SELECT max_unlocked_grade FROM battle_pass_progress WHERE character_id=202 AND season_id='S1'") == 2,
        "concurrent 0xE58D unlocks battle_pass_progress");
  }

  private static void verifySoulExpandQuotaBoundary(Database db, P12WaveStateDao dao, Session alice)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,is_cash_usable,purchase_limit)"
          + " VALUES('entitlement_5d2',9007,'ENTITLEMENT',50,1,1,0)");
    }
    int cashBefore = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
    for (int i = 1; i <= 8; i++) {
      Map<String, Object> out = new LinkedHashMap<>();
      P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem",
          new Packet(P12EconomyService.OP_CASHSHOP_EXPAND_SOUL, new byte[0]), out);
      long expectedCapacity = 16L + i * 8L;
      check(Long.valueOf(expectedCapacity).equals(out.get("SoulCapacity")),
          "0x05D2 expand #" + i + " reaches SoulCapacity=" + expectedCapacity);
    }
    int cashAfter8 = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
    check(cashAfter8 == cashBefore - 400, "0x05D2 deducted 400 cash across 8 expands");
    Map<String, Object> ninth = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_EXPAND_SOUL, new byte[0]), ninth);
    check(Integer.valueOf(1).equals(ninth.get("Result")), "0x05D2 9th expand rejected by default quota cap 8");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashAfter8, "0x05D2 9th reject leaves cash unchanged");
    check(queryInt(db, "SELECT used_count FROM p12_cashshop_quota WHERE character_id=201 AND quota_key='soul_capacity_expand'") == 8,
        "0x05D2 quota used_count capped at 8");
    check(dao.loadProgressionLevel(201, "soul_capacity_delta", 0) == 64, "0x05D2 soul_capacity_delta capped at 64");
  }

  private static void verifyVipBoostActiveDedupAndExpiry(Database db, P12WaveStateDao dao, Session alice)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,is_cash_usable,purchase_limit)"
          + " VALUES('entitlement_4977',9008,'ENTITLEMENT',100,1,1,0)");
    }
    int cashBefore = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
    long beforePurchase = System.currentTimeMillis();
    Map<String, Object> first = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]), first);
    check(Integer.valueOf(0).equals(first.get("Result")), "0x4977 first VIP boost succeeds");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBefore - 100, "0x4977 first purchase deducts 100");
    long firstExpiresAt = queryLong(db, "SELECT expires_at FROM p12_cashshop_quota WHERE character_id=201 AND quota_key='vip_boost'");
    check(firstExpiresAt >= beforePurchase + 30L * 86400_000L - 5_000L, "0x4977 sets ~30d expires_at");

    Map<String, Object> activeDup = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]), activeDup);
    check(Integer.valueOf(1).equals(activeDup.get("Result")), "0x4977 repeat purchase while active rejected");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBefore - 100, "0x4977 active reject deducts zero");
    check(queryInt(db, "SELECT used_count FROM p12_cashshop_quota WHERE character_id=201 AND quota_key='vip_boost'") == 1,
        "0x4977 active reject keeps used_count=1");

    long expiredBoundary = System.currentTimeMillis() - 1L;
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "UPDATE p12_cashshop_quota SET expires_at=? WHERE character_id=201 AND quota_key='vip_boost'")) {
      ps.setLong(1, expiredBoundary);
      ps.executeUpdate();
    }
    long beforeRenew = System.currentTimeMillis();
    Map<String, Object> renew = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 201, alice, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]), renew);
    check(Integer.valueOf(0).equals(renew.get("Result")), "0x4977 renewal succeeds after 1ms past expiry");
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == cashBefore - 200, "0x4977 renewal deducts 100");
    check(queryInt(db, "SELECT used_count FROM p12_cashshop_quota WHERE character_id=201 AND quota_key='vip_boost'") == 2,
        "0x4977 renewal increments used_count to 2");
    long renewedExpiresAt = queryLong(db, "SELECT expires_at FROM p12_cashshop_quota WHERE character_id=201 AND quota_key='vip_boost'");
    check(renewedExpiresAt >= beforeRenew + 30L * 86400_000L - 5_000L, "0x4977 renewal refreshes expires_at");
  }

  private static void verifyDirectPurchaseFailClosedGuards(Path dir) throws Exception {
    Path guardDbPath = dir.resolve("p12-direct-fail-closed.db");
    try (Database guardDb = new Database(guardDbPath.toString())) {
      seedDirectFailClosedSecurityDb(guardDb);
      P12WaveStateDao dao = new P12WaveStateDao(guardDb);
      Session alice = makeSession("sec_direct_alice", 1L, 301);

      // 正例：0x2184 首次免费刷新（104100801）放行且不扣费
      Map<String, Object> freeOut = new LinkedHashMap<>();
      P12EconomyService.handleWave2(dao, 301, alice, "CashShopSystem",
          new Packet(P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]), freeOut);
      check(Integer.valueOf(0).equals(freeOut.get("Result"))
              && Integer.valueOf(1).equals(freeOut.get("RenewalCount")),
          "security 0x2184 free 1st renewal succeeds");
      check(queryInt(guardDb, "SELECT cash_point FROM account WHERE id=1") == 50000,
          "security 0x2184 free 1st renewal deducts 0");

      // 反例 1：过期 sale_period_micros 拒绝 0x2263/0xA2CB/0x4977(含104100402)/0x2184
      LocalDateTime shanghaiNow = ZonedDateTime.now(ZoneId.of("Asia/Shanghai")).toLocalDateTime();
      long expiredMicros = RoleProtocolDefaults.micros(shanghaiNow.minusHours(1));
      execSql(guardDb, "UPDATE direct_purchase_product SET sale_period_micros=" + expiredMicros
          + " WHERE oid_product IN(105000023,104100501,104100401,104100802)");
      assertDirectOffersFailClosed(guardDb, dao, alice, 50000, "expired sale_period_micros");

      // 反例 2：全服售罄 limit_product_count=1, sold_count=1（104100402 校验父行 104100401）
      execSql(guardDb, "UPDATE direct_purchase_product SET sale_period_micros=0,"
          + " limit_product_count=1, sold_count=1"
          + " WHERE oid_product IN(105000023,104100501,104100401,104100802)");
      assertDirectOffersFailClosed(guardDb, dao, alice, 50000, "sold-out limit_product_count");

      // 反例 3：异常折扣 discount_price = price + 100 按 fail-closed 拒绝
      execSql(guardDb, "UPDATE direct_purchase_product SET limit_product_count=5, sold_count=0,"
          + " discount_price=price+100 WHERE oid_product IN(105000023,104100501,104100401,104100802)");
      execSql(guardDb, "UPDATE direct_purchase_relation SET discount_price=price+100 WHERE oid_product=104100402");
      assertDirectOffersFailClosed(guardDb, dao, alice, 50000, "invalid discount_price > price");

      // 正例：恢复合法折扣、有效档期与库存后全部协议正常成交
      verifyDirectOffersHappyPath(guardDb, dao, alice);
    } finally {
      Files.deleteIfExists(guardDbPath);
      Files.deleteIfExists(Path.of(guardDbPath + "-wal"));
      Files.deleteIfExists(Path.of(guardDbPath + "-shm"));
    }
  }

  private static void seedDirectFailClosedSecurityDb(Database db) throws Exception {
    execSql(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL,"
        + " password_hash TEXT NOT NULL DEFAULT '', cash_point INTEGER NOT NULL DEFAULT 0)");
    execSql(db, "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0,"
        + " vip_step INTEGER NOT NULL DEFAULT 1, membership_expire TEXT DEFAULT '')");
    execSql(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
        + " name TEXT NOT NULL, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 60,"
        + " gold INTEGER NOT NULL DEFAULT 0, delete_at TEXT)");
    execSql(db, "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER NOT NULL DEFAULT 0,"
        + " category TEXT NOT NULL DEFAULT '', price_point INTEGER NOT NULL DEFAULT 0,"
        + " discount_price INTEGER NOT NULL DEFAULT 0, on_shelf INTEGER NOT NULL DEFAULT 1,"
        + " is_cash_usable INTEGER NOT NULL DEFAULT 1, is_gold_usable INTEGER NOT NULL DEFAULT 0)");
    execSql(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER,"
        + " character_id INTEGER, product_id TEXT, price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    execSql(db, "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
        + " product_id TEXT NOT NULL, product_name TEXT NOT NULL, price INTEGER NOT NULL,"
        + " discount_price INTEGER NOT NULL DEFAULT 0, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
        + " is_gold_usable INTEGER NOT NULL DEFAULT 0, usable_class INTEGER NOT NULL DEFAULT 0,"
        + " min_level INTEGER NOT NULL DEFAULT 0, max_level INTEGER NOT NULL DEFAULT 0,"
        + " is_buyable_vip INTEGER NOT NULL DEFAULT 0, sale_period_start TEXT NOT NULL DEFAULT '',"
        + " sale_period_end TEXT NOT NULL DEFAULT '', sale_period_micros INTEGER NOT NULL DEFAULT 0,"
        + " limit_week TEXT NOT NULL DEFAULT '', limit_time TEXT NOT NULL DEFAULT '',"
        + " purchase_limit INTEGER NOT NULL DEFAULT 0, account_max_quantity INTEGER NOT NULL DEFAULT 0,"
        + " purchase_interval INTEGER NOT NULL DEFAULT 0, limit_product_count INTEGER NOT NULL DEFAULT 0,"
        + " sold_count INTEGER NOT NULL DEFAULT 0, enabled INTEGER NOT NULL DEFAULT 1)");
    execSql(db, "CREATE TABLE direct_purchase_relation(parent_oid_product INTEGER NOT NULL,"
        + " ordinal INTEGER NOT NULL, oid_product INTEGER NOT NULL, product_id TEXT NOT NULL,"
        + " product_name TEXT NOT NULL, expire_product INTEGER NOT NULL DEFAULT 0,"
        + " item_count INTEGER NOT NULL DEFAULT 1, price INTEGER NOT NULL,"
        + " discount_price INTEGER NOT NULL DEFAULT 0, discount_rate INTEGER NOT NULL DEFAULT 0,"
        + " PRIMARY KEY(parent_oid_product, ordinal))");
    execSql(db, "INSERT INTO account(id,login,cash_point) VALUES(1,'sec_direct_alice',50000)");
    execSql(db, "INSERT INTO game_character(id,account_id,name,class_id,level,gold)"
        + " VALUES(301,1,'SecDirectAlice',1,60,5000)");
    for (int i = 1; i <= 8; i++) {
      execSql(db, "INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,is_cash_usable)"
          + " VALUES('sec_cand_" + i + "'," + (92000 + i) + ",'GENERAL'," + (100 * i) + ",1,1)");
    }
    execSql(db, "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,"
        + "discount_price,is_cash_usable,enabled) VALUES"
        + "(105000023,'CN_Membership30days_01_Bind','疾风贵族（30天）',1500,1200,1,1),"
        + "(104100501,'#direct#','疾风贵族白银座升级券',5800,5000,1,1),"
        + "(104100401,'#direct#','疾风贵族加速秘药（3天）',450,400,1,1),"
        + "(104100801,'#direct#','刷新列表（第1次）',0,0,1,1),"
        + "(104100802,'#direct#','刷新列表（第2次）',100,80,1,1)");
    execSql(db, "INSERT INTO direct_purchase_relation(parent_oid_product,ordinal,oid_product,"
        + "product_id,product_name,price,discount_price) VALUES"
        + "(104100401,1,104100402,'#direct#','疾风贵族加速秘药（7天）',1050,900)");
  }

  private static void assertDirectOffersFailClosed(
      Database db, P12WaveStateDao dao, Session alice, int expectedCash, String label) throws Exception {
    int[][] ops = {
      {P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND, 105000023},
      {P12EconomyService.OP_CASHSHOP_VIP_STEP_UP, 104100501},
      {P12EconomyService.OP_CASHSHOP_VIP_BOOST, 104100401},
      {P12EconomyService.OP_CASHSHOP_VIP_BOOST, 104100402},
      {P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, 0}
    };
    for (int[] pair : ops) {
      byte[] body = pair[1] > 0 ? new PacketWriter().u32(pair[1]).toByteArray() : new byte[0];
      Map<String, Object> out = new LinkedHashMap<>();
      P12EconomyService.handleWave2(dao, 301, alice, "CashShopSystem", new Packet(pair[0], body), out);
      check(Integer.valueOf(1).equals(out.get("Result")),
          "security " + label + " rejects 0x" + Integer.toHexString(pair[0]) + "(" + pair[1] + ")");
    }
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=1") == expectedCash,
        "security " + label + " leaves cash untouched");
  }

  private static void verifyDirectOffersHappyPath(
      Database db, P12WaveStateDao dao, Session alice) throws Exception {
    LocalDateTime shanghaiNow = ZonedDateTime.now(ZoneId.of("Asia/Shanghai")).toLocalDateTime();
    long validMicros = RoleProtocolDefaults.micros(shanghaiNow.plusHours(2));
    execSql(db, "UPDATE direct_purchase_product SET sale_period_micros=" + validMicros
        + ", discount_price=1200 WHERE oid_product=105000023");
    execSql(db, "UPDATE direct_purchase_product SET sale_period_micros=" + validMicros
        + ", discount_price=5000 WHERE oid_product=104100501");
    execSql(db, "UPDATE direct_purchase_product SET sale_period_micros=" + validMicros
        + ", discount_price=400 WHERE oid_product=104100401");
    execSql(db, "UPDATE direct_purchase_product SET sale_period_micros=" + validMicros
        + ", discount_price=80 WHERE oid_product=104100802");
    execSql(db, "UPDATE direct_purchase_relation SET discount_price=900 WHERE oid_product=104100402");

    int[][] ops = {
      {P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND, 105000023},
      {P12EconomyService.OP_CASHSHOP_VIP_STEP_UP, 104100501},
      {P12EconomyService.OP_CASHSHOP_VIP_BOOST, 104100401},
      {P12EconomyService.OP_CASHSHOP_VIP_BOOST, 104100402},
      {P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, 0}
    };
    for (int[] pair : ops) {
      byte[] body = pair[1] > 0 ? new PacketWriter().u32(pair[1]).toByteArray() : new byte[0];
      Map<String, Object> out = new LinkedHashMap<>();
      P12EconomyService.handleWave2(dao, 301, alice, "CashShopSystem", new Packet(pair[0], body), out);
      check(Integer.valueOf(0).equals(out.get("Result")),
          "security happy path succeeds 0x" + Integer.toHexString(pair[0]) + "(" + pair[1] + ")");
    }
    check(queryInt(db, "SELECT cash_point FROM account WHERE id=1")
            == 50000 - 1200 - 5000 - 400 - 900 - 80,
        "security happy path deducted exact discount prices");
    check(queryInt(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100401") == 2,
        "security happy path parent 104100401 sold_count=2");
    check(queryInt(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE character_id=301"
            + " AND product_id='direct_104100402' AND result='OK'") == 1,
        "security happy path logged child direct_104100402");
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "queryLong returned empty: " + sql);
      return rs.getLong(1);
    }
  }
}
