// 【模块职责】验证 L014PetitionPacketHandler 与 L014PetitionWireCodec 的防洪委托、120码点/360字节限长映射、跨角色账号冷却与防静默吞包。
// 【上游入口与下游输出】独立 SQLite 回归测试，覆盖 Probe 2（125字标题）、账号级剩余冷却秒数与 ownerId<=0 显式回包。
// 【线程模型与不变量】单线程确定性时钟断言，不触碰生产库。
// 【验证入口】编译 server.jar 后运行 org.jfzr.expansion.L014PetitionWireAndHandlerTest。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l014.L014PetitionPacketHandler;
import org.jfzr.expansion.l014.L014PetitionPacketHandler.PetitionPersistenceDelegate;
import org.jfzr.expansion.l014.L014PetitionPacketHandler.RemainingCooldownQuery;
import org.jfzr.expansion.l014.L014PetitionWireCodec;
import org.jfzr.expansion.l014.L014PetitionWireCodec.DecodedReply;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;

public final class L014PetitionWireAndHandlerTest {
  private static final int[] CRC_TABLE = buildCrcTable();
  private static int passed;

  private L014PetitionWireAndHandlerTest() {}

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("FAIL: " + label);
    }
    passed++;
  }

  private static void testTitle125AndUtf8ByteBoundaries() {
    PetitionPersistenceDelegate neverCalled =
        (owner, title, content, category) -> {
          throw new AssertionError("Delegate must not run on overlong title");
        };

    // Probe 2: 125-char title MUST return RESULT_TITLE_TOO_LONG (3), never RESULT_MALFORMED_PACKET (1)
    String title125Ascii = "T".repeat(125);
    byte[] p125Ascii = L014PetitionWireCodec.encodeRequestPayload(title125Ascii, "body", 1);
    DecodedReply r125Ascii =
        L014PetitionWireCodec.decodeReply(
            L014PetitionPacketHandler.handleRawPayload(
                L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION, p125Ascii, 101L, neverCalled, id -> 15));
    check(
        r125Ascii.replyOpcode() == L014PetitionWireCodec.S2C_REQUEST_SEND_PETITION
            && r125Ascii.resultCode() == L014PetitionPacketHandler.RESULT_TITLE_TOO_LONG
            && r125Ascii.remainSeconds() == 15,
        "125 ASCII title returns RESULT_TITLE_TOO_LONG (3) with remain=15");

    String title125Cjk = "标".repeat(125);
    byte[] p125Cjk = L014PetitionWireCodec.encodeRequestPayload(title125Cjk, "正文内容", 1);
    DecodedReply r125Cjk =
        L014PetitionWireCodec.decodeReply(
            L014PetitionPacketHandler.handleNativePacket(
                wrapNativePacket(L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION, p125Cjk),
                101L,
                neverCalled,
                id -> 0));
    check(
        r125Cjk.resultCode() == L014PetitionPacketHandler.RESULT_TITLE_TOO_LONG,
        "125 CJK title returns RESULT_TITLE_TOO_LONG (3)");

    // 91 4-byte emoji = 91 code points (<=120) but 364 UTF-8 bytes (>360) -> RESULT_TITLE_TOO_LONG (3)
    String title91Emoji = "\uD83D\uDE00".repeat(91);
    byte[] p91Emoji = L014PetitionWireCodec.encodeRequestPayload(title91Emoji, "ok", 1);
    DecodedReply r91Emoji =
        L014PetitionWireCodec.decodeReply(
            L014PetitionPacketHandler.handleRawPayload(
                L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION, p91Emoji, 101L, neverCalled, id -> 0));
    check(
        r91Emoji.resultCode() == L014PetitionPacketHandler.RESULT_TITLE_TOO_LONG,
        "91 4-byte emoji (>360 UTF-8 bytes) returns RESULT_TITLE_TOO_LONG (3)");

    // Downstream IllegalArgumentException mapping for title/content exceeds max
    PetitionPersistenceDelegate throwsTitleTooLong =
        (owner, title, content, category) -> {
          throw new IllegalArgumentException("title exceeds max UTF-8 bytes 360");
        };
    PetitionPersistenceDelegate throwsContentTooLong =
        (owner, title, content, category) -> {
          throw new IllegalArgumentException("content exceeds max UTF-8 bytes 6000");
        };
    byte[] validPayload = L014PetitionWireCodec.encodeRequestPayload("short", "body", 1);
    DecodedReply mappedTitle =
        L014PetitionWireCodec.decodeReply(
            L014PetitionPacketHandler.handleRawPayload(
                0xCF2E, validPayload, 101L, throwsTitleTooLong, id -> 9));
    check(
        mappedTitle.resultCode() == L014PetitionPacketHandler.RESULT_TITLE_TOO_LONG
            && mappedTitle.remainSeconds() == 9,
        "downstream title exceeds max maps to RESULT_TITLE_TOO_LONG (3)");

    DecodedReply mappedContent =
        L014PetitionWireCodec.decodeReply(
            L014PetitionPacketHandler.handleRawPayload(
                0xCF2E, validPayload, 101L, throwsContentTooLong, id -> 7));
    check(
        mappedContent.resultCode() == L014PetitionPacketHandler.RESULT_CONTENT_TOO_LONG
            && mappedContent.remainSeconds() == 7,
        "downstream content exceeds max maps to RESULT_CONTENT_TOO_LONG (5)");
  }

  private static void testInvalidOwnerReturnsExplicitReplyNoSilentDrop() {
    PetitionPersistenceDelegate neverCalled =
        (owner, title, content, category) -> {
          throw new AssertionError("Delegate must not run when ownerId <= 0");
        };
    byte[] payload = L014PetitionWireCodec.encodeRequestPayload("Hello", "Body", 1);

    for (long badOwner : new long[] {0L, -1L, -999L}) {
      DecodedReply rCanon =
          L014PetitionWireCodec.decodeReply(
              L014PetitionPacketHandler.handleNativePacket(
                  wrapNativePacket(L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION, payload),
                  badOwner,
                  neverCalled,
                  id -> 30));
      check(
          rCanon.replyOpcode() == L014PetitionWireCodec.S2C_REQUEST_SEND_PETITION
              && rCanon.resultCode() == L014PetitionPacketHandler.RESULT_MALFORMED_PACKET
              && rCanon.remainSeconds() == 0,
          "ownerId=" + badOwner + " returns explicit 0xAF0C error reply instead of silent drop");

      DecodedReply rLegacy =
          L014PetitionWireCodec.decodeReply(
              L014PetitionPacketHandler.handleRawPayload(
                  L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION_LEGACY,
                  payload,
                  badOwner,
                  neverCalled,
                  id -> 30));
      check(
          rLegacy.replyOpcode() == L014PetitionWireCodec.S2C_REQUEST_SEND_PETITION_LEGACY
              && rLegacy.resultCode() == L014PetitionPacketHandler.RESULT_MALFORMED_PACKET
              && rLegacy.remainSeconds() == 0,
          "ownerId=" + badOwner + " returns explicit 0x48CE error reply instead of silent drop");
    }
  }

  private static void testCrossCharacterAndDeletedCharacterAccountCooldown() throws Exception {
    Path tmpDir = Files.createTempDirectory("l014-wire-handler-test-");
    try {
      Path dbPath = tmpDir.resolve("l014_wire.db");
      Properties props = new Properties();
      props.setProperty("singleplayer.rebalance.enabled", "true");
      try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
        db.applySchema();
        try (Connection conn = db.open();
            Statement st = conn.createStatement()) {
          st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'acc10','')");
          st.execute(
              "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
                  + "(101,10,0,'HeroA',1,60,1000),"
                  + "(102,10,1,'HeroB',2,55,1000)");
        }

        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.ofEpochSecond(1_700_500_000L));
        Clock mutableClock =
            new Clock() {
              @Override
              public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
              }

              @Override
              public Clock withZone(java.time.ZoneId zone) {
                return this;
              }

              @Override
              public Instant instant() {
                return nowRef.get();
              }
            };
        RemainingCooldownQuery cooldownQuery =
            id -> L014PetitionPacketHandler.queryRemainingCooldown(db, id, mutableClock);
        PetitionPersistenceDelegate delegate =
            L014PetitionPacketHandler.defaultDatabaseDelegate(db, mutableClock, cooldownQuery);

        // 1. CharA submits at t=0 -> RESULT_OK, remain=60
        byte[] p1 = L014PetitionWireCodec.encodeRequestPayload("A < B & C > D", "详情说明", 2);
        DecodedReply r1 =
            L014PetitionWireCodec.decodeReply(
                L014PetitionPacketHandler.handleNativePacket(
                    wrapNativePacket(0xCF2E, p1), 101L, delegate, cooldownQuery));
        check(
            r1.replyOpcode() == 0xAF0C
                && r1.resultCode() == L014PetitionPacketHandler.RESULT_OK
                && r1.remainSeconds() == 60,
            "CharA initial 0xCF2E submit succeeds with remain=60");

        // 2. CharB on same account submits at t+17 -> blocked with real remain=43
        nowRef.set(Instant.ofEpochSecond(1_700_500_017L));
        byte[] p2 = L014PetitionWireCodec.encodeRequestPayload("跨角色提交", "尝试绕过冷却", 2);
        DecodedReply r2 =
            L014PetitionWireCodec.decodeReply(
                L014PetitionPacketHandler.handleNativePacket(
                    wrapNativePacket(0xCF2E, p2), 102L, delegate, cooldownQuery));
        check(
            r2.replyOpcode() == 0xAF0C
                && r2.resultCode() == L014PetitionPacketHandler.RESULT_COOLDOWN_ACTIVE
                && r2.remainSeconds() == 43,
            "CharB same-account cooldown returns RESULT_COOLDOWN_ACTIVE (7) with real remain=43s (got "
                + r2.remainSeconds()
                + ")");

        // 3. Delete CharA & CharB, recreate CharC on same account 10, submit at t+40 -> real remain=20
        try (Connection conn = db.open();
            Statement st = conn.createStatement()) {
          st.execute("DELETE FROM game_character WHERE id IN (101,102)");
          st.execute(
              "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
                  + "VALUES(103,10,0,'HeroC',1,1,0)");
        }
        nowRef.set(Instant.ofEpochSecond(1_700_500_040L));
        DecodedReply r3 =
            L014PetitionWireCodec.decodeReply(
                L014PetitionPacketHandler.handleNativePacket(
                    wrapNativePacket(0xCF2E, p2), 103L, delegate, cooldownQuery));
        check(
            r3.resultCode() == L014PetitionPacketHandler.RESULT_COOLDOWN_ACTIVE
                && r3.remainSeconds() == 20,
            "recreated CharC still hits account quota cooldown with real remain=20s (got "
                + r3.remainSeconds()
                + ")");
      }
    } finally {
      try (var walk = Files.walk(tmpDir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static Packet wrapNativePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 0;
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    crc = crcStep(crc, total);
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

  private static int crcStep(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CRC_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildCrcTable() {
    int[] table = new int[256];
    for (int i = 0; i < 256; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }

  public static void main(String[] args) throws Exception {
    testTitle125AndUtf8ByteBoundaries();
    testInvalidOwnerReturnsExplicitReplyNoSilentDrop();
    testCrossCharacterAndDeletedCharacterAccountCooldown();
    System.out.println("L014PetitionWireAndHandlerTest PASSED (" + passed + " checks)");
  }
}
