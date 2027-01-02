/* 【模块职责】验证 0xC843 主入口与 0xC844 兼容别名骰子洗练闭环、0xC843 碰撞双路径分流及 P12 标准 Map 解码。
 * 【上游入口与下游输出】直接通过 P12WaveRouter.dispatch 驱动临时 SQLite 库与临时 XML 夹具，输出断言统计。
 * 【线程模型与不变量】每次运行独占临时目录与数据库并在 finally 清理；不污染全局配置或正式存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 ReforgeDiceService、P12WaveRouter 或 P12ValueFields 后以 java -ea 运行本回归。
 */

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ReforgeDiceRegression {
  private static final int OP_REFORGE_DICE_WIRE = P12InventoryTransformService.OP_REFORGE_DICE_WIRE;
  private static final int OP_REFORGE_DICE_LEGACY = P12InventoryTransformService.OP_REFORGE_DICE;
  private static final int OP_REFORGE_DICE = OP_REFORGE_DICE_LEGACY;
  private static final int S2C_REFORGE_DICE = 0x6768;
  private static final int OP_BUY_GOLD_INFO = P12EconomyService.OP_CASH_EXCHANGE_BUY_INFO;
  private static final int S2C_BUY_GOLD_INFO = 0x27C7;
  private static final Set<String> WHITELIST =
      Set.of("EVT_OPT_ATK_01", "EVT_OPT_CRIT_02", "EVT_OPT_HP_03", "EVT_OPT_DMG_04");

  private static int assertions;

  private ReforgeDiceRegression() {}

  private record DecodedReforgeReply(int result, Map<Integer, String> options) {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("ReforgeDiceRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-reforge-dice-");
    Path dbPath = tempDir.resolve("dice-test.db");
    Path resourceDir = tempDir.resolve("Resource");
    String prevResourceProp = System.getProperty("jfzr.resourceRoot");
    try {
      writeXmlFixtures(resourceDir);
      System.setProperty("jfzr.resourceRoot", resourceDir.toString());
      runAllChecks(dbPath, resourceDir);
      System.out.println("{\"reforgeDiceAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      if (prevResourceProp == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevResourceProp);
      }
      deleteRecursively(tempDir);
    }
  }

  private static void runAllChecks(Path dbPath, Path resourceDir) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedStockSchema(db);
        Session player1 = makeSession(101, 10001, "DiceTester1");
        verifyCashExchange0xC843Intact(db, player1);
        verifyDdlRollbackImmunity(db, player1);
        Map<Integer, String> firstRoll = verifyPositiveReforgeAndReload(db, dbPath, player1);
        verifySingleSlotAndLegacy0xC844(db, dbPath, player1);
        verifyOnline0xC843DualPath(db, dbPath);
        verifyLockPreservation(db, player1, firstRoll);
        verifyRejectionAndRollbackCases(db, player1);
        verifyOnlineTownAliveCircuitBreakerAndSessionMismatch(db, player1);
        verifyMalformed0xC843Rejection(db, player1);
        verifyUnknownNonEmptyContainersStillFailClosed();
        verifyExpiryAndZeroStackGuards(dbPath.getParent().resolve("dice-expiry-test.db"));
        verifySingleStackAndEquipmentCatalogGuards(
            dbPath.getParent().resolve("dice-stack-equip-test.db"));
        verifyMissingXmlFailClosed(db, resourceDir, player1);
        verifyCashExchange0xC843Intact(db, player1);
        verifyInventorySlotSyncAndWire60812(dbPath.getParent().resolve("dice-sync.db"), resourceDir);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyDdlRollbackImmunity(Database db, Session player1) throws Exception {
    DecodedReforgeReply rejected = sendReforge(db, player1, OP_REFORGE_DICE_WIRE, 0, 19, 1001L);
    check(rejected.result() != 0, "first call with insufficient material rejected");
    check(rejected.options().isEmpty(), "rejected call returns empty ChangeEventOptionIds");
    check(readGold(db, 101) == 50000L, "gold unchanged after insufficient material rollback");
    check(readMaterialCount(db, 101, "Mat_Dice_Stone") == 1, "material unchanged after rollback");

    updateMaterialCount(db, 2001L, 30);
  }

  private static Map<Integer, String> verifyPositiveReforgeAndReload(
      Database db, Path dbPath, Session player1) throws Exception {
    DecodedReforgeReply reply = sendReforge(db, player1, OP_REFORGE_DICE_WIRE, 0, 19, 1001L);
    check(reply.result() == 0, "0xC843 valid reforge succeeds with Result=0");
    check(reply.options().size() == 3, "0xC843 valid reforge returns 3 event option slots");
    for (int slot = 0; slot < 3; slot++) {
      String optId = reply.options().get(slot);
      check(WHITELIST.contains(optId), "slot " + slot + " option in whitelist: " + optId);
    }
    check(readGold(db, 101) == 45000L, "gold atomically deducted by 5000");
    check(readMaterialCount(db, 101, "Mat_Dice_Stone") == 27, "material atomically deducted by 3");
    check(readReforgeCount(db, 101, 1001L) == 1, "reforge_count initialized to 1");

    try (Database reopened = new Database(dbPath.toString());
        Connection conn = reopened.open()) {
      Map<Integer, String> persisted = ReforgeDiceService.loadDiceEventOptions(conn, 101, 1001L);
      check(persisted.equals(reply.options()), "persisted options match 0x6768 decodeReply on fresh connection");
    }
    return reply.options();
  }

  private static void verifySingleSlotAndLegacy0xC844(
      Database db, Path dbPath, Session player1) throws Exception {
    DecodedReforgeReply singleSlot = sendReforge(db, player1, OP_REFORGE_DICE_WIRE, 0, 20, 1004L);
    check(singleSlot.result() == 0, "1-slot dice reforge via 0xC843 succeeds");
    check(singleSlot.options().size() == 1, "1-slot dice decodeReply returns 1 entry");
    check(WHITELIST.contains(singleSlot.options().get(0)), "1-slot option in whitelist");
    try (Database reopened = new Database(dbPath.toString());
        Connection conn = reopened.open()) {
      Map<Integer, String> persisted = ReforgeDiceService.loadDiceEventOptions(conn, 101, 1004L);
      check(persisted.equals(singleSlot.options()), "1-slot persisted options match decodeReply");
    }

    DecodedReforgeReply legacy = sendReforge(db, player1, OP_REFORGE_DICE_LEGACY, 0, 20, 1004L);
    check(legacy.result() == 0, "0xC844 compatibility alias still succeeds");
    check(legacy.options().size() == 1, "0xC844 compatibility alias returns 1 option");
  }

  private static void verifyOnline0xC843DualPath(Database db, Path dbPath) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session online = new Session("dice-online-101", channel, null);
      online.characterId(101);
      online.playerSerial(10001);
      online.account("DiceTester1");

      List<Packet> buyReplies = new ArrayList<>();
      byte[] emptyEnvelope = wrapNativeEnvelope(OP_BUY_GOLD_INFO, new byte[0], 1);
      boolean buyHandled =
          P12WaveRouter.dispatch(
              db, online, new Packet(OP_BUY_GOLD_INFO, emptyEnvelope), buyReplies::add);
      check(buyHandled && buyReplies.size() == 1, "online 0xC843 empty envelope handled");
      check(buyReplies.get(0).opcode() == S2C_BUY_GOLD_INFO, "online 0xC843 empty replies 0x27C7");
      Map<String, Object> buyDecoded =
          P12BinaryWireCodec.decodeReply(S2C_BUY_GOLD_INFO, buyReplies.get(0).body());
      check(((Number) buyDecoded.get("Result")).intValue() == 0, "online 0xC843 buy info Result=0");

      long goldBefore = readGold(db, 101);
      int matBefore = readMaterialCount(db, 101, "Mat_Dice_Stone");
      byte[] rawReforge = new PacketWriter().u32(0).u32(20).u64(1004L).toByteArray();
      byte[] reforgeEnvelope = wrapNativeEnvelope(OP_REFORGE_DICE_WIRE, rawReforge, 2);
      DecodedReforgeReply reforgeReply =
          sendRawReforge(db, online, OP_REFORGE_DICE_WIRE, reforgeEnvelope);
      check(reforgeReply.result() == 0, "online 0xC843 reforge envelope succeeds");
      check(reforgeReply.options().size() == 1, "online 0xC843 reforge returns 1 option");
      check(readGold(db, 101) == goldBefore - 2000L, "online 0xC843 deducted gold");
      check(readMaterialCount(db, 101, "Mat_Dice_Stone") == matBefore - 1, "online 0xC843 deducted material");
      try (Database reopened = new Database(dbPath.toString());
          Connection conn = reopened.open()) {
        check(
            ReforgeDiceService.loadDiceEventOptions(conn, 101, 1004L).equals(reforgeReply.options()),
            "online 0xC843 persisted options match decodeReply");
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyLockPreservation(
      Database db, Session player1, Map<Integer, String> previousOptions) throws Exception {
    long goldBefore = readGold(db, 101);
    int matBefore = readMaterialCount(db, 101, "Mat_Dice_Stone");
    String lockedOption = previousOptions.get(0);
    DecodedReforgeReply reply = sendReforge(db, player1, OP_REFORGE_DICE_WIRE, 0, 19, 1001L, 0);
    check(reply.result() == 0, "0xC843 reforge with locked slot 0 succeeds");
    check(reply.options().size() == 3, "locked reforge still returns 3 slots");
    check(lockedOption.equals(reply.options().get(0)), "locked slot 0 preserved across reforge");
    check(readReforgeCount(db, 101, 1001L) == 2, "reforge_count incremented to 2");
    check(readGold(db, 101) == goldBefore - 5000L, "gold deducted on locked reforge");
    check(readMaterialCount(db, 101, "Mat_Dice_Stone") == matBefore - 3, "material deducted on locked reforge");
  }

  private static void verifyRejectionAndRollbackCases(Database db, Session player1) throws Exception {
    long goldBefore = readGold(db, 101);
    int matBefore = readMaterialCount(db, 101, "Mat_Dice_Stone");
    Map<Integer, String> optsBefore = loadOptions(db, 101, 1001L);

    DecodedReforgeReply nonDice = sendReforge(db, player1, OP_REFORGE_DICE_WIRE, 0, 1, 1002L);
    check(nonDice.result() != 0 && nonDice.options().isEmpty(), "non-dice item rejected");

    DecodedReforgeReply otherOwner = sendReforge(db, player1, OP_REFORGE_DICE_WIRE, 0, 19, 1003L);
    check(otherOwner.result() != 0 && otherOwner.options().isEmpty(), "other player dice rejected");

    DecodedReforgeReply malformedLegacy =
        sendRawReforge(db, player1, OP_REFORGE_DICE_LEGACY, new byte[] {1, 2, 3, 4});
    check(malformedLegacy.result() != 0 && malformedLegacy.options().isEmpty(), "0xC844 short payload rejected");

    setGold(db, 101, 1000L);
    DecodedReforgeReply poorGold = sendReforge(db, player1, OP_REFORGE_DICE_WIRE, 0, 19, 1001L);
    check(poorGold.result() != 0 && poorGold.options().isEmpty(), "insufficient gold rejected");
    check(readGold(db, 101) == 1000L, "gold unchanged on insufficient gold rejection");
    check(readMaterialCount(db, 101, "Mat_Dice_Stone") == matBefore, "material unchanged on gold rejection");

    setGold(db, 101, goldBefore);
    updateMaterialCount(db, 2001L, 2);
    DecodedReforgeReply poorMat = sendReforge(db, player1, OP_REFORGE_DICE_WIRE, 0, 19, 1001L);
    check(poorMat.result() != 0 && poorMat.options().isEmpty(), "insufficient material rejected");
    check(readGold(db, 101) == goldBefore, "gold rolled back when material deduction fails");
    check(readMaterialCount(db, 101, "Mat_Dice_Stone") == 2, "material unchanged on rollback");
    check(loadOptions(db, 101, 1001L).equals(optsBefore), "existing dice options unchanged on rollback");

    updateMaterialCount(db, 2001L, matBefore);
  }

  private static void verifyOnlineTownAliveCircuitBreakerAndSessionMismatch(
      Database db, Session offlinePlayer1) throws Exception {
    long goldBefore = readGold(db, 101);
    int matBefore = readMaterialCount(db, 101, "Mat_Dice_Stone");
    int countBefore = readReforgeCount(db, 101, 1001L);
    Map<Integer, String> optsBefore = loadOptions(db, 101, 1001L);
    byte[] rawBody = new PacketWriter().u32(0).u32(19).u64(1001L).toByteArray();
    byte[] envBody = wrapNativeEnvelope(OP_REFORGE_DICE, rawBody, 1);

    EmbeddedChannel channel = new EmbeddedChannel();
    String prevStockSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    try {
      Session online = new Session("dice-online-101", channel, Stage.GAME);
      online.characterId(101);
      online.playerSerial(10001);
      online.account("DiceTester1");

      // 1. Online dungeon (non-town) and dead states rejected with zero mutations.
      online.villageEntry(false);
      online.combatPlayerHp(100.0);
      DecodedReforgeReply dungeonReply = sendRawReforge(db, online, envBody);
      check(dungeonReply.result() == 1 && dungeonReply.options().isEmpty(),
          "online dungeon 0xC844 returns Result=1");

      online.villageEntry(true);
      online.combatPlayerHp(0.0);
      DecodedReforgeReply deadReply = sendRawReforge(db, online, envBody);
      check(deadReply.result() == 1 && deadReply.options().isEmpty(),
          "online dead 0xC844 returns Result=1");

      online.villageEntry(false);
      online.combatPlayerHp(0.0);
      DecodedReforgeReply dungeonDeadReply = sendRawReforge(db, online, envBody);
      check(dungeonDeadReply.result() == 1 && dungeonDeadReply.options().isEmpty(),
          "online dungeon+dead 0xC844 returns Result=1");

      // 2. Circuit breaker jfzr.p12.stockSync=false rejects both online and offline 0xC844.
      online.villageEntry(true);
      online.combatPlayerHp(100.0);
      System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
      DecodedReforgeReply breakerOnline = sendRawReforge(db, online, envBody);
      check(breakerOnline.result() == 1 && breakerOnline.options().isEmpty(),
          "stockSync=false rejects online 0xC844");
      DecodedReforgeReply breakerOffline = sendReforge(db, offlinePlayer1, 0, 19, 1001L);
      check(breakerOffline.result() == 1 && breakerOffline.options().isEmpty(),
          "stockSync=false rejects offline 0xC844");
      restoreSystemProp(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);

      // 3. Session characterId mismatch rejected directly at ReforgeDiceService entry.
      Session player2 = makeSession(102, 10002, "DiceTester2");
      Map<String, Object> mismatchOverrides = new LinkedHashMap<>();
      ReforgeDiceService.handleReforgeDice(
          new P12WaveStateDao(db), 101, player2, new Packet(OP_REFORGE_DICE, rawBody), mismatchOverrides);
      check(Integer.valueOf(1).equals(mismatchOverrides.get("Result")),
          "session characterId mismatch rejects 0xC844");

      // Verify zero gold/material/option mutations across all negative checks.
      check(readGold(db, 101) == goldBefore, "guard rejections leave gold unchanged");
      check(readMaterialCount(db, 101, "Mat_Dice_Stone") == matBefore,
          "guard rejections leave material unchanged");
      check(readReforgeCount(db, 101, 1001L) == countBefore,
          "guard rejections leave reforge_count unchanged");
      check(loadOptions(db, 101, 1001L).equals(optsBefore),
          "guard rejections leave dice options unchanged");

      // 4. Online alive-in-town with stockSync enabled still succeeds.
      DecodedReforgeReply aliveTownOk = sendRawReforge(db, online, envBody);
      check(aliveTownOk.result() == 0 && aliveTownOk.options().size() == 3,
          "online alive-in-town 0xC844 succeeds");
      check(readGold(db, 101) == goldBefore - 5000L, "online alive-in-town deducts gold");
      check(readMaterialCount(db, 101, "Mat_Dice_Stone") == matBefore - 3,
          "online alive-in-town deducts material");
      check(readReforgeCount(db, 101, 1001L) == countBefore + 1,
          "online alive-in-town increments reforge_count");
    } finally {
      restoreSystemProp(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);
      channel.finishAndReleaseAll();
    }
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return body;
  }

  private static void restoreSystemProp(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void verifyMalformed0xC843Rejection(Database db, Session player1) throws Exception {
    long goldBefore = readGold(db, 101);
    int matBefore = readMaterialCount(db, 101, "Mat_Dice_Stone");
    Map<Integer, String> optsBefore = loadOptions(db, 101, 1001L);

    assertMalformed0xC843Rejected(db, player1, new byte[12], "12-byte truncated 0xC843");
    byte[] badLockCount = new PacketWriter().u32(0).u32(19).u64(1001L).u32(99).toByteArray();
    assertMalformed0xC843Rejected(db, player1, badLockCount, "lockCount out-of-bounds 0xC843");

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session online = new Session("dice-bad-crc", channel, null);
      online.characterId(101);
      online.playerSerial(10001);
      online.account("DiceTester1");
      byte[] badCrc = new PacketWriter().u32(0).u32(19).u64(1001L).u8(1).u16(0x1234).toByteArray();
      assertMalformed0xC843Rejected(db, online, badCrc, "online invalid CRC 0xC843");
    } finally {
      channel.finishAndReleaseAll();
    }

    check(readGold(db, 101) == goldBefore, "malformed 0xC843 deducts 0 gold");
    check(readMaterialCount(db, 101, "Mat_Dice_Stone") == matBefore, "malformed 0xC843 deducts 0 material");
    check(loadOptions(db, 101, 1001L).equals(optsBefore), "malformed 0xC843 does not mutate dice state");
  }

  private static void assertMalformed0xC843Rejected(
      Database db, Session session, byte[] body, String label) {
    List<Packet> replies = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(db, session, new Packet(OP_REFORGE_DICE_WIRE, body), replies::add);
    check(handled && replies.size() == 1, label + " produces 1 reply");
    Packet reply = replies.get(0);
    check(reply.opcode() == S2C_BUY_GOLD_INFO, label + " does not route to ReforgeDice");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(reply.opcode(), reply.body());
    check(((Number) decoded.get("Result")).intValue() != 0, label + " fails closed with Result != 0");
  }

  private static void verifyUnknownNonEmptyContainersStillFailClosed() {
    Packet nonEmptyUnknownMap =
        P12BinaryWireCodec.encodeS2c(
            0x53F6,
            Map.of(
                "Licenses",
                P12BinaryWireCodec.ContainerPayload.mapOf(
                    List.of(
                        Map.entry(
                            new PacketWriter().u32(1).toByteArray(),
                            RoleListBuilder.wstr("LIC_01"))))));
    boolean mapRejected = false;
    try {
      P12BinaryWireCodec.decodeReply(0x53F6, nonEmptyUnknownMap.body());
    } catch (IllegalArgumentException expected) {
      mapRejected = true;
    }
    check(mapRejected, "non-whitelisted non-empty map (0x53F6) still throws IllegalArgumentException");

    Packet nonEmptyUnknownArray =
        P12BinaryWireCodec.encodeS2c(
            0x421A,
            Map.of(
                "Results",
                P12BinaryWireCodec.ContainerPayload.arrayOf(
                    List.of(new PacketWriter().u32(1).toByteArray()), 0)));
    boolean arrayRejected = false;
    try {
      P12BinaryWireCodec.decodeReply(0x421A, nonEmptyUnknownArray.body());
    } catch (IllegalArgumentException expected) {
      arrayRejected = true;
    }
    check(arrayRejected, "non-whitelisted non-empty array (0x421A) still throws IllegalArgumentException");
  }

  private static void verifyExpiryAndZeroStackGuards(Path expiryDbPath) throws Exception {
    try (Database db = new Database(expiryDbPath.toString())) {
      try {
        seedExpiryStockSchema(db);
        Session player = makeSession(101, 10001, "DiceTester1");

        // 1. Only expired reforge stones on permanent dice -> rejected, gold & expired stones unchanged.
        DecodedReforgeReply expiredMat =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 0, 19, 1001L);
        check(expiredMat.result() != 0 && expiredMat.options().isEmpty(), "expired reforge stone rejected");
        check(readGold(db, 101) == 50000L, "expired reforge stone leaves gold unchanged");
        check(readRowStack(db, 2001L) == 10, "expired reforge stone stack unchanged");
        check(readReforgeCount(db, 101, 1001L) == 0, "expired reforge stone writes 0 reforge rows");

        // 2. Add unexpired stone stack alongside expired stack -> skips expired and consumes unexpired.
        try (Connection conn = db.open();
            Statement st = conn.createStatement()) {
          st.execute(
              "INSERT INTO character_inventory VALUES "
                  + "(2002, 101, 1, 1, 'Mat_Dice_Stone', 5, 0, datetime('now', '+1 day'))");
        }
        DecodedReforgeReply mixedOk =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 0, 19, 1001L);
        check(mixedOk.result() == 0 && mixedOk.options().size() == 3, "mixed expired+unexpired stones succeeds");
        check(readRowStack(db, 2001L) == 10, "expired stone stack untouched during mixed reforge");
        check(readRowStack(db, 2002L) == 2, "unexpired stone stack deducted by 3");

        // 3. Expired target dice (by instanceId and by tab+slot) -> rejected, no reforge state written.
        long goldBefore = readGold(db, 101);
        DecodedReforgeReply expiredTargetById =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 0, 20, 1004L);
        check(expiredTargetById.result() != 0 && expiredTargetById.options().isEmpty(),
            "expired target dice by instanceId rejected");
        DecodedReforgeReply expiredTargetBySlot =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 0, 20, 0L);
        check(expiredTargetBySlot.result() != 0 && expiredTargetBySlot.options().isEmpty(),
            "expired target dice by slot rejected");
        check(readGold(db, 101) == goldBefore, "expired target dice leaves gold unchanged");
        check(readRowStack(db, 2002L) == 2, "expired target dice leaves material unchanged");
        check(readReforgeCount(db, 101, 1004L) == 0, "expired target dice writes 0 reforge rows");

        // 4. Zero-stack target dice (by instanceId and by tab+slot) -> rejected, no reforge state written.
        DecodedReforgeReply zeroStackById =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 0, 21, 1005L);
        check(zeroStackById.result() != 0 && zeroStackById.options().isEmpty(),
            "stack_count=0 target dice by instanceId rejected");
        DecodedReforgeReply zeroStackBySlot =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 0, 21, 0L);
        check(zeroStackBySlot.result() != 0 && zeroStackBySlot.options().isEmpty(),
            "stack_count=0 target dice by slot rejected");
        check(readGold(db, 101) == goldBefore, "stack_count=0 target dice leaves gold unchanged");
        check(readRowStack(db, 2002L) == 2, "stack_count=0 target dice leaves material unchanged");
        check(readReforgeCount(db, 101, 1005L) == 0, "stack_count=0 target dice writes 0 reforge rows");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void seedExpiryStockSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE)");
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
              + "updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "tab INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1, "
              + "equipped INTEGER NOT NULL DEFAULT 0, expire_time TEXT)");
      st.execute("INSERT INTO account VALUES (1, 'DiceTester1')");
      st.execute(
          "INSERT INTO game_character VALUES "
              + "(101, 1, 'DiceTester1', 50000, 0, datetime('now'))");
      st.execute(
          "INSERT INTO character_inventory VALUES "
              + "(1001, 101, 0, 19, 'Item_Dice_Mythic_01', 1, 1, NULL), "
              + "(1004, 101, 0, 20, 'Item_Dice_Mythic_01', 1, 0, datetime('now', '-1 hour')), "
              + "(1005, 101, 0, 21, 'Item_Dice_Mythic_01', 0, 0, NULL), "
              + "(2001, 101, 1, 0, 'Mat_Dice_Stone', 10, 0, datetime('now', '-1 hour'))");
    }
  }

  static void verifySingleStackAndEquipmentCatalogGuards(Path guardDbPath) throws Exception {
    try (Database db = new Database(guardDbPath.toString())) {
      try {
        seedEquipmentCatalogGuardSchema(db);
        Session player = makeSession(101, 10001, "DiceTester1");
        long goldBefore = readGold(db, 101);
        int matBefore = readMaterialCount(db, 101, "Mat_Dice_Stone");

        // 1. MATERIAL_TAB stacked item (stack_count=5) matching ItemPrefix="Dice_" -> rejected.
        DecodedReforgeReply matStackById =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 1, 5, 3001L);
        check(matStackById.result() != 0 && matStackById.options().isEmpty(),
            "MATERIAL_TAB stack_count=5 target by instanceId rejected");
        DecodedReforgeReply matStackBySlot =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 1, 5, 0L);
        check(matStackBySlot.result() != 0 && matStackBySlot.options().isEmpty(),
            "MATERIAL_TAB stack_count=5 target by tab+slot rejected");
        check(readReforgeCount(db, 101, 3001L) == 0,
            "MATERIAL_TAB stack_count=5 writes 0 p12_dice_reforge_state rows");

        // 2. EQUIPMENT_TAB item with stack_count=2 -> rejected.
        DecodedReforgeReply equipStack2ById =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 0, 10, 3002L);
        check(equipStack2ById.result() != 0 && equipStack2ById.options().isEmpty(),
            "EQUIPMENT_TAB stack_count=2 target by instanceId rejected");
        DecodedReforgeReply equipStack2BySlot =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 0, 10, 0L);
        check(equipStack2BySlot.result() != 0 && equipStack2BySlot.options().isEmpty(),
            "EQUIPMENT_TAB stack_count=2 target by tab+slot rejected");
        check(readReforgeCount(db, 101, 3002L) == 0,
            "EQUIPMENT_TAB stack_count=2 writes 0 p12_dice_reforge_state rows");

        // 3. ItemInfo fail-closed checks on tab=0 stack_count=1 items.
        DecodedReforgeReply missingCatalog =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 0, 11, 3003L);
        check(missingCatalog.result() != 0 && missingCatalog.options().isEmpty(),
            "missing ItemInfo entry rejected fail-closed");
        check(readReforgeCount(db, 101, 3003L) == 0,
            "missing ItemInfo entry writes 0 p12_dice_reforge_state rows");

        DecodedReforgeReply blankPart =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 0, 12, 3004L);
        check(blankPart.result() != 0 && blankPart.options().isEmpty(),
            "blank EquipInfo_EquipPart rejected fail-closed");
        check(readReforgeCount(db, 101, 3004L) == 0,
            "blank EquipInfo_EquipPart writes 0 p12_dice_reforge_state rows");

        DecodedReforgeReply wrongCatalogTab =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 0, 13, 3005L);
        check(wrongCatalogTab.result() != 0 && wrongCatalogTab.options().isEmpty(),
            "non-EQUIPMENT_TAB ItemInfo entry in tab=0 rejected fail-closed");
        check(readReforgeCount(db, 101, 3005L) == 0,
            "non-EQUIPMENT_TAB ItemInfo entry writes 0 p12_dice_reforge_state rows");

        // Verify zero currency/material mutations across all invalid targets.
        check(readGold(db, 101) == goldBefore, "invalid targets leave gold unchanged");
        check(readMaterialCount(db, 101, "Mat_Dice_Stone") == matBefore,
            "invalid targets leave material unchanged");

        // 4. Valid single-stack (stack_count=1) equipment dice succeeds (unequipped & equipped).
        DecodedReforgeReply validBag =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 0, 14, 3006L);
        check(validBag.result() == 0 && validBag.options().size() == 2,
            "valid single-stack bag dice equipment succeeds");
        check(readReforgeCount(db, 101, 3006L) == 1,
            "valid single-stack bag dice persists p12_dice_reforge_state");

        DecodedReforgeReply validEquipped =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 0, 15, 3007L);
        check(validEquipped.result() == 0 && validEquipped.options().size() == 2,
            "valid single-stack equipped dice equipment succeeds");
        check(readReforgeCount(db, 101, 3007L) == 1,
            "valid single-stack equipped dice persists p12_dice_reforge_state");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
    verifyMinimalSchemaWithoutTabAndItemInfo(
        guardDbPath.getParent().resolve("dice-minimal-no-tab.db"));
  }

  private static void seedEquipmentCatalogGuardSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE)");
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
              + "updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "tab INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1, "
              + "equipped INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE ItemInfo("
              + "Id TEXT PRIMARY KEY, InventoryTab TEXT, EquipInfo_EquipPart TEXT)");
      st.execute("INSERT INTO account VALUES (1, 'DiceTester1')");
      st.execute(
          "INSERT INTO game_character VALUES "
              + "(101, 1, 'DiceTester1', 50000, 0, datetime('now'))");
      st.execute(
          "INSERT INTO ItemInfo VALUES "
              + "('Dice_Mat_Stack', 'MATERIAL_TAB', ''), "
              + "('Dice_Equip_Valid', 'EQUIPMENT_TAB', 'DICE'), "
              + "('Dice_Blank_Part', 'EQUIPMENT_TAB', '   '), "
              + "('Dice_Wrong_Catalog_Tab', 'MATERIAL_TAB', 'DICE')");
      st.execute(
          "INSERT INTO character_inventory VALUES "
              + "(3001, 101, 1, 5, 'Dice_Mat_Stack', 5, 0), "
              + "(3002, 101, 0, 10, 'Dice_Equip_Valid', 2, 0), "
              + "(3003, 101, 0, 11, 'Dice_Missing_Catalog', 1, 0), "
              + "(3004, 101, 0, 12, 'Dice_Blank_Part', 1, 0), "
              + "(3005, 101, 0, 13, 'Dice_Wrong_Catalog_Tab', 1, 0), "
              + "(3006, 101, 0, 14, 'Dice_Equip_Valid', 1, 0), "
              + "(3007, 101, 0, 15, 'Dice_Equip_Valid', 1, 1), "
              + "(2001, 101, 1, 0, 'Mat_Dice_Stone', 20, 0)");
    }
  }

  private static void verifyMinimalSchemaWithoutTabAndItemInfo(Path minimalDbPath)
      throws Exception {
    try (Database db = new Database(minimalDbPath.toString())) {
      try {
        try (Connection conn = db.open();
            Statement st = conn.createStatement()) {
          st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE)");
          st.execute(
              "CREATE TABLE game_character("
                  + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, "
                  + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
                  + "updated_at TEXT)");
          st.execute(
              "CREATE TABLE character_inventory("
                  + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
                  + "slot_index INTEGER NOT NULL, item_id TEXT NOT NULL, "
                  + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0)");
          st.execute("INSERT INTO account VALUES (1, 'DiceTester1')");
          st.execute(
              "INSERT INTO game_character VALUES "
                  + "(101, 1, 'DiceTester1', 50000, 0, datetime('now'))");
          st.execute(
              "INSERT INTO character_inventory VALUES "
                  + "(4001, 101, 1, 'Dice_Equip_Valid', 1, 0), "
                  + "(4002, 101, 2, 'Dice_Equip_Valid', 2, 0), "
                  + "(4003, 101, 3, 'Mat_Dice_Stone', 10, 0)");
        }
        Session player = makeSession(101, 10001, "DiceTester1");
        DecodedReforgeReply stackedRejected =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 0, 2, 4002L);
        check(stackedRejected.result() != 0 && stackedRejected.options().isEmpty(),
            "minimal schema still rejects stack_count=2");
        DecodedReforgeReply singleOk =
            sendReforge(db, player, OP_REFORGE_DICE_WIRE, 0, 1, 4001L);
        check(singleOk.result() == 0 && singleOk.options().size() == 2,
            "minimal schema without tab/ItemInfo still allows valid stack_count=1 dice");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static int readRowStack(Database db, long rowId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id = ?")) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void verifyMissingXmlFailClosed(
      Database db, Path resourceDir, Session player1) throws Exception {
    long goldBefore = readGold(db, 101);
    int matBefore = readMaterialCount(db, 101, "Mat_Dice_Stone");
    deleteRecursively(resourceDir);
    DecodedReforgeReply missingXml = sendReforge(db, player1, OP_REFORGE_DICE_WIRE, 0, 19, 1001L);
    check(missingXml.result() != 0, "missing XML fail-closed returns Result != 0");
    check(missingXml.options().isEmpty(), "missing XML returns empty ChangeEventOptionIds");
    check(readGold(db, 101) == goldBefore, "missing XML deducts 0 gold");
    check(readMaterialCount(db, 101, "Mat_Dice_Stone") == matBefore, "missing XML deducts 0 material");
  }

  private static void verifyCashExchange0xC843Intact(Database db, Session player1) {
    List<Packet> replies = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(db, player1, new Packet(OP_BUY_GOLD_INFO, new byte[0]), replies::add);
    check(handled && replies.size() == 1, "0xC843 RequestBuyGoldInfo still handled");
    check(replies.get(0).opcode() == S2C_BUY_GOLD_INFO, "0xC843 still replies with 0x27C7");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(S2C_BUY_GOLD_INFO, replies.get(0).body());
    check(((Number) decoded.get("Result")).intValue() == 0, "0xC843 Result == 0");
  }

  private static DecodedReforgeReply sendReforge(
      Database db, Session session, int tab, int slot, long instanceId, int... lockedSlots) {
    return sendReforge(db, session, OP_REFORGE_DICE, tab, slot, instanceId, lockedSlots);
  }

  private static DecodedReforgeReply sendReforge(
      Database db, Session session, int opcode, int tab, int slot, long instanceId, int... lockedSlots) {
    PacketWriter writer = new PacketWriter().u32(tab).u32(slot).u64(instanceId);
    if (lockedSlots.length > 0) {
      writer.u32(lockedSlots.length);
      for (int locked : lockedSlots) {
        writer.u32(locked);
      }
    }
    return sendRawReforge(db, session, opcode, writer.toByteArray());
  }

  private static DecodedReforgeReply sendRawReforge(Database db, Session session, byte[] body) {
    return sendRawReforge(db, session, OP_REFORGE_DICE, body);
  }

  @SuppressWarnings("unchecked")
  private static DecodedReforgeReply sendRawReforge(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add);
    check(handled && replies.size() == 1, "0x" + Integer.toHexString(opcode) + " dispatched with 1 reply");
    Packet reply = replies.get(0);
    check(reply.opcode() == S2C_REFORGE_DICE, "reforge reply opcode is 0x6768");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(S2C_REFORGE_DICE, reply.body());
    int result = ((Number) decoded.get("Result")).intValue();
    Object rawOptions = decoded.get("ChangeEventOptionIds");
    check(rawOptions instanceof Map<?, ?>, "decodeReply returns Map for ChangeEventOptionIds");
    return new DecodedReforgeReply(result, (Map<Integer, String>) rawOptions);
  }

  private static Session makeSession(int characterId, int serial, String accountName) {
    Session session = new Session("dice-test-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(serial);
    session.account(accountName);
    return session;
  }

  private static void seedStockSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE)");
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
              + "updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "tab INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1, "
              + "equipped INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO account VALUES (1, 'DiceTester1'), (2, 'DiceTester2')");
      st.execute(
          "INSERT INTO game_character VALUES "
              + "(101, 1, 'DiceTester1', 50000, 0, datetime('now')), "
              + "(102, 2, 'DiceTester2', 50000, 0, datetime('now'))");
      st.execute(
          "INSERT INTO character_inventory VALUES "
              + "(1001, 101, 0, 19, 'Item_Dice_Mythic_01', 1, 1), "
              + "(1002, 101, 0, 1, 'Sword_Iron_01', 1, 0), "
              + "(1003, 102, 0, 19, 'Item_Dice_Mythic_01', 1, 1), "
              + "(1004, 101, 0, 20, 'Item_Dice_Single_01', 1, 1), "
              + "(2001, 101, 1, 0, 'Mat_Dice_Stone', 1, 0)");
    }
  }

  private static void writeXmlFixtures(Path resourceDir) throws Exception {
    Path dbDir = resourceDir.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    String eventOptionsXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <EventOptionInfoList>
          <EventOptionInfo><EventOptionId value="EVT_OPT_ATK_01"/></EventOptionInfo>
          <EventOptionInfo><EventOptionId value="EVT_OPT_CRIT_02"/></EventOptionInfo>
          <EventOptionInfo><EventOptionId value="EVT_OPT_HP_03"/></EventOptionInfo>
          <EventOptionInfo><EventOptionId value="EVT_OPT_DMG_04"/></EventOptionInfo>
        </EventOptionInfoList>
        """;
    String diceInfoXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <DiceInfoList>
          <DiceInfo>
            <ItemId value="Item_Dice_Mythic_01"/>
            <MaterialItemId value="Mat_Dice_Stone"/>
            <MaterialCount value="3"/>
            <GoldCost value="5000"/>
            <OptionSlotCount value="3"/>
            <AllowLock value="true"/>
            <MaxLockCount value="2"/>
            <EventOptionPool>
              <Option EventOptionId="EVT_OPT_ATK_01" Weight="30"/>
              <Option EventOptionId="EVT_OPT_CRIT_02" Weight="30"/>
              <Option EventOptionId="EVT_OPT_HP_03" Weight="20"/>
              <Option EventOptionId="EVT_OPT_DMG_04" Weight="20"/>
            </EventOptionPool>
          </DiceInfo>
          <DiceInfo>
            <ItemId value="Item_Dice_Single_01"/>
            <MaterialItemId value="Mat_Dice_Stone"/>
            <MaterialCount value="1"/>
            <GoldCost value="2000"/>
            <OptionSlotCount value="1"/>
            <AllowLock value="false"/>
            <MaxLockCount value="0"/>
            <EventOptionPool>
              <Option EventOptionId="EVT_OPT_ATK_01" Weight="50"/>
              <Option EventOptionId="EVT_OPT_CRIT_02" Weight="50"/>
            </EventOptionPool>
          </DiceInfo>
          <DiceInfo>
            <ItemPrefix value="Dice_"/>
            <MaterialItemId value="Mat_Dice_Stone"/>
            <MaterialCount value="1"/>
            <GoldCost value="1000"/>
            <OptionSlotCount value="2"/>
            <AllowLock value="false"/>
            <MaxLockCount value="0"/>
            <EventOptionPool>
              <Option EventOptionId="EVT_OPT_ATK_01" Weight="50"/>
              <Option EventOptionId="EVT_OPT_CRIT_02" Weight="50"/>
            </EventOptionPool>
          </DiceInfo>
        </DiceInfoList>
        """;
    Files.writeString(dbDir.resolve("EventOptionInfoList.xml"), eventOptionsXml, StandardCharsets.UTF_8);
    Files.writeString(itemDir.resolve("DiceInfo.xml"), diceInfoXml, StandardCharsets.UTF_8);
  }

  private static long readGold(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void setGold(Database db, int characterId, long gold) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("UPDATE game_character SET gold = ? WHERE id = ?")) {
      ps.setLong(1, gold);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  private static int readMaterialCount(Database db, int characterId, String itemId) throws Exception {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND equipped = 0";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void updateMaterialCount(Database db, long rowId, int count) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("UPDATE character_inventory SET stack_count = ? WHERE id = ?")) {
      ps.setInt(1, count);
      ps.setLong(2, rowId);
      ps.executeUpdate();
    }
  }

  private static int readReforgeCount(Database db, int characterId, long instanceId) throws Exception {
    String sql =
        "SELECT COALESCE(MAX(reforge_count), 0) FROM p12_dice_reforge_state "
            + "WHERE character_id = ? AND instance_id = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static Map<Integer, String> loadOptions(Database db, int characterId, long instanceId)
      throws Exception {
    try (Connection conn = db.open()) {
      return ReforgeDiceService.loadDiceEventOptions(conn, characterId, instanceId);
    }
  }

  private static void verifyInventorySlotSyncAndWire60812(Path dbPath, Path resourceDir)
      throws Exception {
    writeXmlFixtures(resourceDir);
    System.setProperty("jfzr.resourceRoot", resourceDir.toString());
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString());
        GameContext ctx = openGameContext(dbPath, db)) {
      try {
        seedStockSchema(db);
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("DROP TABLE game_character");
          st.execute("CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 1, slot_index INTEGER NOT NULL DEFAULT 0, "
              + "name TEXT DEFAULT 'DiceTester1', class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 60, "
              + "exp INTEGER NOT NULL DEFAULT 0, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
              + "part_head INTEGER DEFAULT 0, part_upper INTEGER DEFAULT 0, part_lower INTEGER DEFAULT 0, "
              + "part_hand INTEGER DEFAULT 0, part_foot INTEGER DEFAULT 0, part_face INTEGER DEFAULT 0, part_eye INTEGER DEFAULT 0, "
              + "color_head INTEGER DEFAULT 0, color_upper INTEGER DEFAULT 0, color_lower INTEGER DEFAULT 0, "
              + "color_hand INTEGER DEFAULT 0, color_foot INTEGER DEFAULT 0, color_face INTEGER DEFAULT 0, color_eye INTEGER DEFAULT 0, "
              + "updated_at TEXT)");
          st.execute("INSERT INTO game_character(id, account_id, name, gold, dia, updated_at) "
              + "VALUES (101, 1, 'DiceTester1', 50000, 0, datetime('now'))");
          st.execute("ALTER TABLE character_inventory ADD COLUMN item_row_id INTEGER DEFAULT 0");
          st.execute("ALTER TABLE character_inventory ADD COLUMN grade TEXT DEFAULT 'RARE'");
          st.execute("ALTER TABLE character_inventory ADD COLUMN durability REAL DEFAULT 100.0");
          st.execute("ALTER TABLE character_inventory ADD COLUMN enhance_level INTEGER NOT NULL DEFAULT 0");
          st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT");
          st.execute("ALTER TABLE character_inventory ADD COLUMN option_choice TEXT");
          st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, ItemLevel INTEGER, EquipInfo_EquipPart TEXT, "
              + "src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_MaxDurability TEXT)");
          st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
          st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
              + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
              + "value REAL NOT NULL, source TEXT NOT NULL)");
          st.execute("INSERT INTO character_inventory(id, character_id, tab, slot_index, item_id, stack_count, equipped) "
              + "VALUES (2002, 101, 1, 1, 'Mat_Dice_Stone', 3, 0)");
        }
        Session online = new Session("dice-online-101", channel, Stage.GAME);
        online.characterId(101);
        online.playerSerial(10001);
        online.account("DiceTester1");
        byte[] body = new PacketWriter().u32(0).u32(19).u64(1001L).toByteArray();

        // 1. Cross-slot deduction: slot 0 (1->deleted) + slot 1 (3->1) emits 2 60812 frames + 9317
        drainPackets(channel);
        check(P12WaveRouter.tryHandle(ctx, online, signed(OP_REFORGE_DICE, body)),
            "online 0xC844 cross-slot tryHandle succeeds");
        List<Packet> frames1 = drainPackets(channel);
        check(frames1.stream().anyMatch(p -> p.opcode() == 9317), "online 0xC844 emits gold sync 9317");
        List<Packet> inv1 = frames1.stream().filter(p -> p.opcode() == 60812).toList();
        check(inv1.size() == 2, "online 0xC844 cross-slot emits 2 60812 frames");
        assertSlotSync60812(inv1.get(0), 1, 0, 0);
        assertSlotSync60812(inv1.get(1), 1, 1, 1);

        // 2. Insufficient material (only 1 stone left < 3) omits STOCK_INVENTORY_SYNC_KEY and emits 0 60812
        P12WaveStateDao dao = new P12WaveStateDao(db);
        Map<String, Object> failOverrides = new LinkedHashMap<>();
        ReforgeDiceService.handleReforgeDice(dao, 101, online, signed(OP_REFORGE_DICE, body), failOverrides);
        check(Integer.valueOf(1).equals(failOverrides.get("Result")), "insufficient 0xC844 fails");
        check(!failOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
            "failed 0xC844 omits STOCK_INVENTORY_SYNC_KEY");
        drainPackets(channel);
        P12WaveRouter.tryHandle(ctx, online, signed(OP_REFORGE_DICE, body));
        check(drainPackets(channel).stream().noneMatch(p -> p.opcode() == 60812),
            "failed 0xC844 emits zero 60812 frames");

        // 3. Exact depletion (3 -> deleted) at (tab=1, slot=1) emits 1 empty 60812 frame
        updateMaterialCount(db, 2002L, 3);
        drainPackets(channel);
        check(P12WaveRouter.tryHandle(ctx, online, signed(OP_REFORGE_DICE, body)),
            "online 0xC844 depletion tryHandle succeeds");
        List<Packet> inv2 = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
        check(inv2.size() == 1, "online 0xC844 depletion emits 1 60812 empty frame");
        assertSlotSync60812(inv2.get(0), 1, 1, 0);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Packet signed(int opcode, byte[] body) {
    byte[] wire = Arrays.copyOf(body, body.length + 3);
    byte[] frame = new PacketWriter().u16(FrameCodec.HEADER_LEN + wire.length)
        .u16(FrameCodec.HASH_NETSTREAM).u16(opcode).bytes(body).u8(0).toByteArray();
    int crc = 0;
    for (byte part : frame) {
      crc ^= (part & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = (crc << 1 ^ ((crc & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return new Packet(opcode, wire);
  }

  private static GameContext openGameContext(Path dbPath, Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS character_quest("
          + "character_id INTEGER, quest_id TEXT, on_notice INTEGER NOT NULL DEFAULT 0, notice_order INTEGER)");
    }
    String prevDb = System.getProperty("jfzr.db.path");
    System.setProperty("jfzr.db.path", dbPath.toString());
    try {
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(ServerConfig.load(), db);
    } finally {
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            out.add(new Packet(op, Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len)));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static void assertSlotSync60812(Packet packet, int expectedTab, int expectedSlot, int expectedStack) {
    Map<String, Object> decoded = ActorInventoryNativeCodec.decode(60812, packet.body()).values();
    check(((Number) decoded.get("TabIndex")).intValue() == expectedTab, "60812 TabIndex=" + expectedTab);
    check(((Number) decoded.get("SlotIndex")).intValue() == expectedSlot, "60812 SlotIndex=" + expectedSlot);
    Map<String, Object> itemInfo = (Map<String, Object>) decoded.get("ItemInfo");
    if (expectedStack == 0) {
      check(((Number) itemInfo.get("ItemHash")).longValue() == 0L, "60812 empty slot ItemHash=0");
    } else {
      check(((Number) itemInfo.get("StackCount")).intValue() == expectedStack, "60812 StackCount=" + expectedStack);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      List<Path> paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
