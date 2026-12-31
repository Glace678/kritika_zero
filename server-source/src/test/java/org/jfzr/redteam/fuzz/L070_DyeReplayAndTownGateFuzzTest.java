/* 【模块职责】L070 染色防重放与城镇存活统一防线胶囊的实弹红队渗透与正向回归压测套件。
 * 【上游入口与下游输出】在独立临时 SQLite 库中驱动 SessionValuesDao、CashPointJournal、DyePointCodec、PlayerEquipInfoBuilder 与 AvatarDyes。
 * 【线程模型与不变量】单线程顺序执行并在 finally 中关闭 Database 及清理临时目录，断言失败立即抛出 AssertionError。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L070_DyeReplayAndTownGateGuard 或染色购买/编码逻辑后重新编译运行本套件。
 */

package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.economy.zenith.CashPointJournal;
import org.jfzr.feature.AppearanceCatalog;
import org.jfzr.feature.AvatarDyes;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.protocol.DyePointCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.PlayerEquipInfoBuilder;
import org.jfzr.redteam.guards.L070_DyeReplayAndTownGateGuard;
import org.jfzr.redteam.guards.L070_DyeReplayAndTownGateGuard.GuardVerdict;

/** 实弹打靶套件：验证重放购买、非法会话、非城镇/死亡态染色、空载荷与篡改 CRC-16 100% 拦截，合法流程 100% 放行。 */
public final class L070_DyeReplayAndTownGateFuzzTest {
  private static final long ACCOUNT_ID = 7001L;
  private static final long CHARACTER_ID = 7011L;
  private static final long PRODUCT_ID = 9001L;
  private static final int INITIAL_CASH = 500;
  private static final int PRODUCT_PRICE = 100;
  private static final int PRODUCT_POINTS = 10;
  private static final long INSTANCE_ID = 8001L;
  private static final int COLOR_RED = 101;
  private static final int COLOR_BLUE = 102;
  private static int assertionCount;

  private L070_DyeReplayAndTownGateFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l070-dye-replay-town-gate-");
    Path dbPath = tempDir.resolve("l070_dye.db");
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    try {
      seedDatabase(db, tempDir);
      runBaselineVulnerabilityProbes(db);
      runPurchaseReplayAndSessionGuards(db);
      runCodecAndTrailerIntegrityGuards();
      runTownAliveAndPositiveDyeChecks(db);
      System.out.println(
          "[SUMMARY] L070_DyeReplayAndTownGateFuzzTest PASSED (assertions=" + assertionCount + ")");
    } finally {
      db.close();
      deleteRecursively(tempDir);
    }
  }

  private static void runBaselineVulnerabilityProbes(Database db) throws Exception {
    boolean threwNpe = false;
    try {
      DyePointCodec.product(null);
    } catch (NullPointerException expected) {
      threwNpe = true;
    }
    require(threwNpe, "baseline DyePointCodec.product(null) must reproduce NPE");

    byte[] junk7 = Arrays.copyOf(new PacketWriter().u32(PRODUCT_ID).toByteArray(), 7);
    junk7[4] = 0x01;
    junk7[5] = (byte) 0xDE;
    junk7[6] = (byte) 0xAD;
    require(DyePointCodec.product(junk7) == PRODUCT_ID, "baseline 7-byte CRC bypass reproduced");

    byte[] forgedAA55 =
        appendRawTrailer(dyeBody(COLOR_RED, COLOR_BLUE), (byte) 0x05, (byte) 0xAA, (byte) 0x55);
    require(PlayerEquipInfoBuilder.dyes(forgedAA55).size() == 1, "baseline 0xAA55 blind strip reproduced");

    SessionValuesDao dao = new SessionValuesDao(db);
    SessionValuesDao.DyePurchase first = dao.buyDye(ACCOUNT_ID, CHARACTER_ID, PRODUCT_ID);
    SessionValuesDao.DyePurchase dup = dao.buyDye(ACCOUNT_ID, CHARACTER_ID, PRODUCT_ID);
    require(first.success() && dup.success(), "baseline 3-arg buyDye double charge reproduced");
    resetWallet(db, INITIAL_CASH, 0);
    System.out.println("[PASS] Scenario 1: 基线漏洞复现探针全部命中（NPE / 7B-CRC / 0xAA55 / 同窗口双扣）");
  }

  private static void runPurchaseReplayAndSessionGuards(Database db) throws Exception {
    AtomicLong clockMs = new AtomicLong(100_000L);
    CashPointJournal.ReplayKeyWindow window =
        new CashPointJournal.ReplayKeyWindow(CashPointJournal.DEFAULT_REPLAY_WINDOW_MS, clockMs::get);
    verifyInvalidPurchaseSessionsRejected(window);

    SessionValuesDao dao = new SessionValuesDao(db);
    String firstKey =
        L070_DyeReplayAndTownGateGuard.resolveValidatedDyeRequestKey(
            window, ACCOUNT_ID, CHARACTER_ID, PRODUCT_ID, true);
    require(firstKey.startsWith("dye-e036:"), "request key must use dye-e036 prefix");
    SessionValuesDao.DyePurchase first = dao.buyDye(ACCOUNT_ID, CHARACTER_ID, PRODUCT_ID, firstKey);
    require(
        first.success()
            && first.before() == 0
            && first.after() == PRODUCT_POINTS
            && first.cash() == INITIAL_CASH - PRODUCT_PRICE,
        "first guarded 0xE036 purchase must succeed with exact delta");

    clockMs.addAndGet(500L);
    String replayKey =
        L070_DyeReplayAndTownGateGuard.resolveValidatedDyeRequestKey(
            window, ACCOUNT_ID, CHARACTER_ID, PRODUCT_ID, true);
    require(replayKey.equals(firstKey), "same-window replay must resolve identical key");
    assertDuplicateCashRejected(dao, replayKey);
    require(
        queryInt(db, "SELECT cash_point FROM account WHERE id=" + ACCOUNT_ID)
            == INITIAL_CASH - PRODUCT_PRICE,
        "cash_point unchanged after blocked replay");
    require(dao.dyePoints(ACCOUNT_ID) == PRODUCT_POINTS, "dye points unchanged after blocked replay");

    clockMs.addAndGet(3_000L);
    String nextKey =
        L070_DyeReplayAndTownGateGuard.resolveValidatedDyeRequestKey(
            window, ACCOUNT_ID, CHARACTER_ID, PRODUCT_ID, true);
    require(!nextKey.equals(firstKey), "next window must resolve fresh request key");
    SessionValuesDao.DyePurchase second = dao.buyDye(ACCOUNT_ID, CHARACTER_ID, PRODUCT_ID, nextKey);
    require(
        second.success()
            && second.after() == PRODUCT_POINTS * 2
            && second.cash() == INITIAL_CASH - PRODUCT_PRICE * 2,
        "next-window legitimate purchase must succeed");
    System.out.println("[PASS] Scenario 2: 0xE036 会话守卫、同窗口重放拦截与跨窗口合法购买验证通过");
  }

  private static void verifyInvalidPurchaseSessionsRejected(CashPointJournal.ReplayKeyWindow window) {
    expectIllegalArgument(
        () -> L070_DyeReplayAndTownGateGuard.resolveValidatedDyeRequestKey(
            window, ACCOUNT_ID, CHARACTER_ID, PRODUCT_ID, false),
        "unselected role rejected");
    expectIllegalArgument(
        () -> L070_DyeReplayAndTownGateGuard.resolveValidatedDyeRequestKey(
            window, ACCOUNT_ID, 0L, PRODUCT_ID, true),
        "characterId=0 rejected");
    expectIllegalArgument(
        () -> L070_DyeReplayAndTownGateGuard.resolveValidatedDyeRequestKey(
            window, ACCOUNT_ID, -5L, PRODUCT_ID, true),
        "negative characterId rejected");
    expectIllegalArgument(
        () -> L070_DyeReplayAndTownGateGuard.resolveValidatedDyeRequestKey(
            window, 0L, CHARACTER_ID, PRODUCT_ID, true),
        "accountId=0 rejected");
    expectIllegalArgument(
        () -> L070_DyeReplayAndTownGateGuard.resolveValidatedDyeRequestKey(
            window, ACCOUNT_ID, CHARACTER_ID, 0L, true),
        "product=0 rejected");
    expectIllegalArgument(
        () -> L070_DyeReplayAndTownGateGuard.resolveValidatedDyeRequestKey(
            null, ACCOUNT_ID, CHARACTER_ID, PRODUCT_ID, true),
        "null ReplayKeyWindow rejected");
  }

  private static void assertDuplicateCashRejected(SessionValuesDao dao, String replayKey) {
    boolean replayBlocked = false;
    try {
      dao.buyDye(ACCOUNT_ID, CHARACTER_ID, PRODUCT_ID, replayKey);
    } catch (BusinessRejectionException expected) {
      replayBlocked = expected.getMessage().contains("Duplicate cash settlement");
    }
    require(replayBlocked, "same-window 0xE036 replay must throw Duplicate cash settlement");
  }

  private static void runCodecAndTrailerIntegrityGuards() {
    verifyPurchaseCodecGuards();
    verifyDyeTrailerGuards();
    System.out.println("[PASS] Scenario 3: 0xE036/0xB566 空载荷、长度边界与 CRC-16 尾帧完整性校验通过");
  }

  private static void verifyPurchaseCodecGuards() {
    expectIllegalArgument(
        () -> L070_DyeReplayAndTownGateGuard.decodePurchaseProductStrict(null), "null 0xE036");
    expectIllegalArgument(
        () -> L070_DyeReplayAndTownGateGuard.decodePurchaseProductStrict(new byte[0]), "empty 0xE036");
    expectIllegalArgument(
        () -> L070_DyeReplayAndTownGateGuard.decodePurchaseProductStrict(new byte[5]), "5-byte 0xE036");
    expectIllegalArgument(
        () -> L070_DyeReplayAndTownGateGuard.decodePurchaseProductStrict(new byte[4]), "product=0 4B");

    byte[] rawValid = new PacketWriter().u32(PRODUCT_ID).toByteArray();
    byte[] valid7 = wrapRealCrc16(L070_DyeReplayAndTownGateGuard.OP_DYE_PURCHASE, (byte) 0x09, rawValid);
    byte[] tampered7 = Arrays.copyOf(valid7, valid7.length);
    tampered7[6] ^= 0x01;
    expectIllegalArgument(
        () -> L070_DyeReplayAndTownGateGuard.decodePurchaseProductStrict(tampered7), "tampered 7B CRC");

    byte[] zero7 = wrapRealCrc16(L070_DyeReplayAndTownGateGuard.OP_DYE_PURCHASE, (byte) 0x02, new byte[4]);
    expectIllegalArgument(
        () -> L070_DyeReplayAndTownGateGuard.decodePurchaseProductStrict(zero7), "valid-CRC product=0");

    require(L070_DyeReplayAndTownGateGuard.decodePurchaseProductStrict(rawValid) == PRODUCT_ID, "valid 4B");
    require(L070_DyeReplayAndTownGateGuard.decodePurchaseProductStrict(valid7) == PRODUCT_ID, "valid 7B");
  }

  private static void verifyDyeTrailerGuards() {
    expectIllegalArgument(
        () -> L070_DyeReplayAndTownGateGuard.stripVerifiedDyePayload(null), "null 0xB566");
    expectIllegalArgument(
        () -> L070_DyeReplayAndTownGateGuard.stripVerifiedDyePayload(new byte[2049]), "oversized 0xB566");

    byte[] rawDye = dyeBody(COLOR_RED, COLOR_BLUE);
    byte[] forgedAA55 = appendRawTrailer(rawDye, (byte) 0x07, (byte) 0xAA, (byte) 0x55);
    expectIllegalArgument(
        () -> L070_DyeReplayAndTownGateGuard.stripVerifiedDyePayload(forgedAA55), "forged 0xAA55 CRC");

    byte[] passthrough = L070_DyeReplayAndTownGateGuard.stripVerifiedDyePayload(rawDye);
    require(Arrays.equals(passthrough, rawDye), "raw unframed 0xB566 preserved");
    require(PlayerEquipInfoBuilder.dyes(passthrough).size() == 1, "raw 0xB566 decodes");

    byte[] genuineAA55 = findGenuineAA55Frame();
    byte[] stripped = L070_DyeReplayAndTownGateGuard.stripVerifiedDyePayload(genuineAA55);
    require(stripped.length == genuineAA55.length - 3, "genuine CRC=0xAA55 stripped");
    require(PlayerEquipInfoBuilder.dyes(stripped).size() == 1, "stripped genuine CRC=0xAA55 decodes");
  }

  private static void runTownAliveAndPositiveDyeChecks(Database db) {
    assertRejected(
        L070_DyeReplayAndTownGateGuard.verifyTownAliveForDye(false, true, true, (int) CHARACTER_ID, 100.0),
        "ROLE_NOT_SELECTED");
    assertRejected(
        L070_DyeReplayAndTownGateGuard.verifyTownAliveForDye(true, true, true, 0, 100.0),
        "INVALID_CHARACTER_ID");
    assertRejected(
        L070_DyeReplayAndTownGateGuard.verifyTownAliveForDye(true, true, false, (int) CHARACTER_ID, 100.0),
        "NOT_IN_TOWN");
    assertRejected(
        L070_DyeReplayAndTownGateGuard.verifyTownAliveForDye(true, true, true, (int) CHARACTER_ID, 0.0),
        "CHARACTER_NOT_ALIVE");
    assertRejected(
        L070_DyeReplayAndTownGateGuard.verifyTownAliveForDye(true, true, true, (int) CHARACTER_ID, -1.0),
        "CHARACTER_NOT_ALIVE");
    assertRejected(
        L070_DyeReplayAndTownGateGuard.verifyTownAliveForDye(true, true, true, (int) CHARACTER_ID, Double.NaN),
        "CHARACTER_NOT_ALIVE");
    expectIllegalArgument(
        () -> L070_DyeReplayAndTownGateGuard.requireTownAliveForDye(
            true, true, false, (int) CHARACTER_ID, 100.0),
        "requireTownAliveForDye throws on dungeon combat");

    require(
        L070_DyeReplayAndTownGateGuard.verifyTownAliveForDye(true, true, true, (int) CHARACTER_ID, 120.0).allowed(),
        "online town alive allowed");
    require(
        L070_DyeReplayAndTownGateGuard.verifyTownAliveForDye(true, false, false, (int) CHARACTER_ID, 0.0).allowed(),
        "offline channel-less session allowed");

    L070_DyeReplayAndTownGateGuard.requireTownAliveForDye(true, true, true, (int) CHARACTER_ID, 120.0);
    byte[] verified = L070_DyeReplayAndTownGateGuard.stripVerifiedDyePayload(dyeBody(COLOR_RED, COLOR_BLUE));
    AvatarDyes.Wallet wallet = AvatarDyes.dye(db, CHARACTER_ID, PlayerEquipInfoBuilder.dyes(verified));
    require(wallet.oldPoints() == 20 && wallet.newPoints() == 10, "positive dye charge 20->10");
    require(
        AvatarDyes.palette(db, INSTANCE_ID).equals(Map.of(1, COLOR_RED, 2, COLOR_BLUE)),
        "positive dye persisted channels 1 and 2");
    System.out.println("[PASS] Scenario 4: 0xB566 在线城镇存活门禁与主城合法染色正向回归通过");
  }

  private static byte[] findGenuineAA55Frame() {
    for (int color = 1; color < 200_000; color++) {
      byte[] candidate = dyeBody(color, COLOR_BLUE);
      for (int seq = 0; seq < 256; seq++) {
        byte[] framed = wrapRealCrc16(L070_DyeReplayAndTownGateGuard.OP_DYE_AVATAR, (byte) seq, candidate);
        if (framed[framed.length - 2] == (byte) 0xAA && framed[framed.length - 1] == (byte) 0x55) {
          return framed;
        }
      }
    }
    throw new AssertionError("Failed to synthesize genuine CRC=0xAA55 frame");
  }

  private static byte[] dyeBody(int firstColor, int secondColor) {
    return new PacketWriter()
        .fieldTag("DyeAvatarInfos").u16(14652).u32(1)
        .fieldTag("item_0").fieldTag("7ce804c3ad055c82c36ff80e34bab0c5").u32(2).u32(1)
        .fieldTag("DyeChannelInfos").u16(52878).u32(2)
        .u32(1).u32(firstColor).u32(2).u32(secondColor)
        .toByteArray();
  }

  private static byte[] appendRawTrailer(byte[] payload, byte seq, byte hi, byte lo) {
    byte[] framed = Arrays.copyOf(payload, payload.length + 3);
    framed[payload.length] = seq;
    framed[payload.length + 1] = hi;
    framed[payload.length + 2] = lo;
    return framed;
  }

  private static byte[] wrapRealCrc16(int opcode, byte seq, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = seq;
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    int[] header = {
      total & 0xFF, (total >>> 8) & 0xFF, stream & 0xFF, (stream >>> 8) & 0xFF, opcode & 0xFF, (opcode >>> 8) & 0xFF
    };
    for (int b : header) {
      crc = crcStep(crc, b);
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i] & 0xFF);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static int crcStep(int crc, int input) {
    int value = ((crc >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      int poly = (value & 0x8000) != 0 ? 0x8005 : 0;
      value = ((value << 1) ^ poly) & 0xFFFF;
    }
    return ((crc << 8) & 0xFFFF) ^ value;
  }

  private static void seedDatabase(Database db, Path tempDir) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      createFixtureTables(st);
      insertFixtureRows(st);
    }
    AppearanceCatalog catalog = AppearanceCatalog.load(writeXmlFixture(tempDir));
    Method configure =
        SoloGuildProgress.class.getDeclaredMethod("configure", Database.class, AppearanceCatalog.class);
    configure.setAccessible(true);
    configure.invoke(null, db, catalog);
  }

  private static void createFixtureTables(Statement st) throws Exception {
    st.execute("CREATE TABLE p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1), fatigue INTEGER NOT NULL, sp INTEGER NOT NULL, skill TEXT NOT NULL)");
    st.execute("CREATE TABLE p3_guild_level(level INTEGER PRIMARY KEY, threshold INTEGER NOT NULL UNIQUE)");
    st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT, password_hash TEXT, cash_point INTEGER NOT NULL DEFAULT 0, bound_cash_point INTEGER NOT NULL DEFAULT 0)");
    st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, class_id INTEGER NOT NULL DEFAULT 1, name TEXT, delete_at TEXT)");
    st.execute("CREATE TABLE account_dye_point(account_id INTEGER PRIMARY KEY, points INTEGER NOT NULL)");
    st.execute("CREATE TABLE dye_point_product(oid_product INTEGER PRIMARY KEY, points INTEGER NOT NULL)");
    st.execute("CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY, price INTEGER NOT NULL, discount_price INTEGER NOT NULL DEFAULT 0, enabled INTEGER NOT NULL DEFAULT 1, is_cash_usable INTEGER NOT NULL DEFAULT 1)");
    st.execute("CREATE TABLE dye_point_purchase(id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL, oid_product INTEGER NOT NULL, cash_cost INTEGER NOT NULL, points_added INTEGER NOT NULL, old_points INTEGER NOT NULL, new_points INTEGER NOT NULL)");
    st.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, equipped INTEGER DEFAULT 0, expire_time TEXT)");
    st.execute("CREATE TABLE p3_worn(character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, instance INTEGER NOT NULL, visible INTEGER DEFAULT 1, PRIMARY KEY(character_id, tab, slot))");
    st.execute("CREATE TABLE p3_dye(instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL, PRIMARY KEY(instance, channel))");
    st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, Dyeable TEXT, EquipInfo_EquipPart TEXT)");
    st.execute("CREATE TABLE AvatarDyePaletteInfo(PaletteColorTable TEXT, RequiredDyePoint INTEGER, IsNormal TEXT)");
  }

  private static void insertFixtureRows(Statement st) throws Exception {
    st.execute("INSERT INTO account(id, login, password_hash, cash_point) VALUES(" + ACCOUNT_ID + ", 'l070_tester', '', " + INITIAL_CASH + ")");
    st.execute("INSERT INTO game_character(id, account_id, class_id, name) VALUES(" + CHARACTER_ID + ", " + ACCOUNT_ID + ", 1, 'L070DyeHero')");
    st.execute("INSERT INTO account_dye_point(account_id, points) VALUES(" + ACCOUNT_ID + ", 0)");
    st.execute("INSERT INTO dye_point_product(oid_product, points) VALUES(" + PRODUCT_ID + ", " + PRODUCT_POINTS + ")");
    st.execute("INSERT INTO direct_purchase_product(oid_product, price, discount_price, enabled, is_cash_usable) VALUES(" + PRODUCT_ID + ", " + PRODUCT_PRICE + ", 0, 1, 1)");
    st.execute("INSERT INTO ItemInfo(row_id, Id, Grade, Dyeable, EquipInfo_EquipPart) VALUES(1, 'Avatar_Head_DyeTest', 'RARE', 'true', 'HEAD')");
    st.execute("INSERT INTO character_inventory(id, character_id, item_id, item_row_id, equipped) VALUES(" + INSTANCE_ID + ", " + CHARACTER_ID + ", 'Avatar_Head_DyeTest', 1, 1)");
    st.execute("INSERT INTO p3_worn(character_id, tab, slot, instance, visible) VALUES(" + CHARACTER_ID + ", 2, 1, " + INSTANCE_ID + ", 1)");
    st.execute("INSERT INTO AvatarDyePaletteInfo(PaletteColorTable, RequiredDyePoint, IsNormal) VALUES('" + COLOR_RED + "|" + COLOR_BLUE + "', 5, 'true')");
  }

  private static Path writeXmlFixture(Path baseDir) throws IOException {
    Path resourceRoot = baseDir.resolve("res");
    Path dbDir = resourceRoot.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    String dyeXml =
        "<Root><AvatarDyeColorInfo><ColorInfoList>"
            + "<item><key value=\"0\"/><value value=\"(1.0,1.0,1.0,1.0)\"/></item>"
            + "<item><key value=\"" + COLOR_RED + "\"/><value value=\"(1.0,0.2,0.2,1.0)\"/></item>"
            + "<item><key value=\"" + COLOR_BLUE + "\"/><value value=\"(0.2,0.2,1.0,1.0)\"/></item>"
            + "</ColorInfoList></AvatarDyeColorInfo></Root>";
    Files.writeString(itemDir.resolve("AvatarDyeColorInfo.xml"), dyeXml);
    String guildXml =
        "<Root><GuildInfo><MaxLevel value=\"2\"/><XpTable><item value=\"0\"/><item value=\"100\"/></XpTable>"
            + "<ConnectionGainGuildXp value=\"10\"/><SpentFatigueGainGuildXp value=\"1\"/>"
            + "<SpGainPerLevelUp value=\"1\"/><Skills><item><Id value=\"SoloGuildSkill\"/></item></Skills></GuildInfo></Root>";
    Files.writeString(dbDir.resolve("GuildInfo.xml"), guildXml);
    return resourceRoot;
  }

  private static void resetWallet(Database db, int cash, int dyePoints) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE account SET cash_point=" + cash + " WHERE id=" + ACCOUNT_ID);
      st.execute("UPDATE account_dye_point SET points=" + dyePoints + " WHERE account_id=" + ACCOUNT_ID);
    }
  }

  private static int queryInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      require(rs.next(), "query returned no rows: " + sql);
      return rs.getInt(1);
    }
  }

  private static void assertRejected(GuardVerdict verdict, String expectedCode) {
    require(!verdict.allowed() && expectedCode.equals(verdict.code()), "expected " + expectedCode + " got " + verdict);
  }

  private static void expectIllegalArgument(Runnable action, String label) {
    boolean caught = false;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      caught = true;
    }
    require(caught, "expected IllegalArgumentException: " + label);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertionCount++;
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
