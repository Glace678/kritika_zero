// 【模块职责】独立单测验证 L014PetitionWireCodec 与 L014PetitionPacketHandler 的双 Opcode 编解码、i32 回包与防吞包边界。
// 【上游入口与下游输出】直接调用 org.jfzr.expansion.l014 包与临时 SQLite 库，不触碰任何存量生产数据库。
// 【线程模型与不变量】单线程确定性断言；覆盖 0xCF2E/0xC50F、0xAF0C/0x48CE 逐字节校验、2000/2001 字符与时钟回拨钳制。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增协议边界或错误码时同步补齐正向与负向逐字节断言。
package org.jfzr.expansion;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l014.L014PetitionPacketHandler;
import org.jfzr.expansion.l014.L014PetitionPacketHandler.PetitionPersistenceDelegate;
import org.jfzr.expansion.l014.L014PetitionPacketHandler.SubmissionOutcome;
import org.jfzr.expansion.l014.L014PetitionWireCodec;
import org.jfzr.expansion.l014.L014PetitionWireCodec.DecodeError;
import org.jfzr.expansion.l014.L014PetitionWireCodec.DecodeException;
import org.jfzr.expansion.l014.L014PetitionWireCodec.DecodedReply;
import org.jfzr.expansion.l014.L014PetitionWireCodec.DecodedRequest;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;

public final class L014PetitionCodecTest {
  private static final int[] CRC_TABLE = buildCrcTable();
  private static int passed;

  private L014PetitionCodecTest() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAIL: " + label);
    }
    passed++;
  }

  private static void expectDecodeError(Runnable op, DecodeError expected, String label) {
    try {
      op.run();
    } catch (DecodeException ex) {
      if (ex.error() == expected) {
        passed++;
        return;
      }
      throw new AssertionError(
          "Expected DecodeError." + expected + " for " + label + ", got " + ex.error(), ex);
    }
    throw new AssertionError("Expected DecodeException(" + expected + ") for " + label);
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

  private static void testDualOpcodeRoundTrip() {
    int[] opcodes = {
      L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION,
      L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION_LEGACY
    };
    for (int op : opcodes) {
      byte[] payload = L014PetitionWireCodec.encodeRequestPayload("卡门反馈", "角色在副本门口卡住", 3);
      DecodedRequest fromRaw = L014PetitionWireCodec.decodePayload(op, payload);
      check(fromRaw.requestOpcode() == op, "raw opcode preserved 0x" + Integer.toHexString(op));
      check("卡门反馈".equals(fromRaw.title()), "raw title decoded");
      check("角色在副本门口卡住".equals(fromRaw.content()), "raw content decoded");
      check(fromRaw.category() == 3, "raw category decoded");

      Packet wrapped = wrapNativePacket(op, payload);
      DecodedRequest fromPacket = L014PetitionWireCodec.decodePacket(wrapped);
      check(fromPacket.equals(fromRaw), "native packet round-trip matches raw");
    }
  }

  private static void testExactI32ReplyBytes() {
    Packet canonicalReply =
        L014PetitionWireCodec.encodeReply(L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION, 0, 60);
    check(
        canonicalReply.opcode() == L014PetitionWireCodec.S2C_REQUEST_SEND_PETITION,
        "0xCF2E maps to 0xAF0C");
    byte[] expected60 = new byte[] {0x00, 0x00, 0x00, 0x00, 0x3C, 0x00, 0x00, 0x00};
    check(
        Arrays.equals(canonicalReply.body(), expected60),
        "0xAF0C encodes remain=60 as little-endian i32 0x0000003C");
    int remainAsI32 =
        ByteBuffer.wrap(canonicalReply.body(), 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    check(remainAsI32 == 0x0000003C && remainAsI32 != 0x42700000, "remain is 60, NOT f32 0x42700000");

    Packet legacyReply =
        L014PetitionWireCodec.encodeReply(
            L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION_LEGACY, 7, 42);
    check(
        legacyReply.opcode() == L014PetitionWireCodec.S2C_REQUEST_SEND_PETITION_LEGACY,
        "0xC50F maps to 0x48CE");
    byte[] expectedErr = new byte[] {0x07, 0x00, 0x00, 0x00, 0x2A, 0x00, 0x00, 0x00};
    check(
        Arrays.equals(legacyReply.body(), expectedErr),
        "0x48CE encodes result=7, remain=42 as exact i32 bytes");

    DecodedReply decoded = L014PetitionWireCodec.decodeReply(legacyReply);
    check(
        decoded.replyOpcode() == 0x48CE
            && decoded.resultCode() == 7
            && decoded.remainSeconds() == 42,
        "decodeReply recovers exact fields");

    Packet clampedNeg =
        L014PetitionWireCodec.encodeReply(L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION, 1, -15);
    DecodedReply decodedNeg = L014PetitionWireCodec.decodeReply(clampedNeg);
    check(decodedNeg.remainSeconds() == 0, "negative remainSeconds clamped to 0");
  }

  private static void testLengthBoundariesAndNoSilentDrop() {
    AtomicInteger delegateCalls = new AtomicInteger();
    PetitionPersistenceDelegate stub =
        (owner, title, content, category) -> {
          delegateCalls.incrementAndGet();
          return SubmissionOutcome.accepted(1001L, 60);
        };

    // 120 码点（360 UTF-8 字节）标题 + 2000 码点正文：边界合法，必须通过
    String title120 = "标".repeat(120);
    String content2000 = "正".repeat(2000);
    byte[] validMax = L014PetitionWireCodec.encodeRequestPayload(title120, content2000, 100);
    Packet okReply =
        L014PetitionPacketHandler.handleRawPayload(
            L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION, validMax, 42L, stub, id -> 0);
    DecodedReply okDecoded = L014PetitionWireCodec.decodeReply(okReply);
    check(okDecoded.replyOpcode() == 0xAF0C, "2000-char valid body replies 0xAF0C");
    check(okDecoded.resultCode() == L014PetitionPacketHandler.RESULT_OK, "2000-char body accepted");
    check(okDecoded.remainSeconds() == 60, "accepted reply carries 60s cooldown");
    check(delegateCalls.get() == 1, "delegate invoked once for valid 2000-char body");

    // 2001 码元正文：必须返回显式 S2C 错误回执而非静默吞包
    String content2001 = "超".repeat(2001);
    byte[] overlongContent = L014PetitionWireCodec.encodeRequestPayload("标题", content2001, 1);
    Packet overReply =
        L014PetitionPacketHandler.handleRawPayload(
            L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION, overlongContent, 42L, stub, id -> 19);
    DecodedReply overDecoded = L014PetitionWireCodec.decodeReply(overReply);
    check(overDecoded.replyOpcode() == 0xAF0C, "2001-char error replies 0xAF0C");
    check(
        overDecoded.resultCode() == L014PetitionPacketHandler.RESULT_CONTENT_TOO_LONG,
        "2001-char body returns RESULT_CONTENT_TOO_LONG instead of swallowing");
    check(overDecoded.remainSeconds() == 19, "error reply preserves real remaining cooldown");
    check(delegateCalls.get() == 1, "delegate not invoked for 2001-char body");

    // 121 码点标题：返回 RESULT_TITLE_TOO_LONG
    byte[] overlongTitle = L014PetitionWireCodec.encodeRequestPayload("A".repeat(121), "ok", 1);
    DecodedReply titleErr =
        L014PetitionWireCodec.decodeReply(
            L014PetitionPacketHandler.handleRawPayload(
                L014PetitionWireCodec.C2S_REQUEST_SEND_PETITION_LEGACY,
                overlongTitle,
                42L,
                stub,
                id -> 0));
    check(titleErr.replyOpcode() == 0x48CE, "legacy 0xC50F error replies 0x48CE");
    check(
        titleErr.resultCode() == L014PetitionPacketHandler.RESULT_TITLE_TOO_LONG,
        "121-char title returns RESULT_TITLE_TOO_LONG");

    // 空标题、空正文、非法分类
    DecodedReply emptyTitle =
        L014PetitionWireCodec.decodeReply(
            L014PetitionPacketHandler.handleRawPayload(
                0xCF2E, L014PetitionWireCodec.encodeRequestPayload("   ", "body", 1), 42L, stub, id -> 0));
    check(
        emptyTitle.resultCode() == L014PetitionPacketHandler.RESULT_TITLE_EMPTY,
        "blank title returns RESULT_TITLE_EMPTY");

    DecodedReply emptyContent =
        L014PetitionWireCodec.decodeReply(
            L014PetitionPacketHandler.handleRawPayload(
                0xCF2E, L014PetitionWireCodec.encodeRequestPayload("title", "", 1), 42L, stub, id -> 0));
    check(
        emptyContent.resultCode() == L014PetitionPacketHandler.RESULT_CONTENT_EMPTY,
        "empty content returns RESULT_CONTENT_EMPTY");

    DecodedReply badCat =
        L014PetitionWireCodec.decodeReply(
            L014PetitionPacketHandler.handleRawPayload(
                0xCF2E, L014PetitionWireCodec.encodeRequestPayload("title", "body", 101), 42L, stub, id -> 0));
    check(
        badCat.resultCode() == L014PetitionPacketHandler.RESULT_INVALID_CATEGORY,
        "category 101 returns RESULT_INVALID_CATEGORY");
  }

  private static void testMalformedWireAndTruncationCases() {
    PetitionPersistenceDelegate neverCalled =
        (owner, title, content, category) -> {
          throw new AssertionError("Persistence delegate must not be called on malformed wire");
        };

    // 1. 代理截断导致不完整 UTF-16LE 字节流（奇数截断）
    byte[] full = L014PetitionWireCodec.encodeRequestPayload("Hello", "World", 1);
    byte[] truncatedOdd = Arrays.copyOf(full, 7);
    expectDecodeError(
        () -> L014PetitionWireCodec.decodePayload(0xCF2E, truncatedOdd),
        DecodeError.TRUNCATED_PAYLOAD,
        "odd-byte truncated UTF-16LE rejected");
    DecodedReply truncReply =
        L014PetitionWireCodec.decodeReply(
            L014PetitionPacketHandler.handleRawPayload(0xCF2E, truncatedOdd, 42L, neverCalled, id -> 12));
    check(
        truncReply.resultCode() == L014PetitionPacketHandler.RESULT_MALFORMED_PACKET
            && truncReply.remainSeconds() == 12,
        "truncated UTF-16LE returns explicit S2C error reply without throwing");

    // 2. 缺失 NUL 终止符
    PacketWriter noNul = new PacketWriter();
    noNul.u16(2).bytes("AB".getBytes(StandardCharsets.UTF_16LE));
    expectDecodeError(
        () -> L014PetitionWireCodec.decodePayload(0xCF2E, noNul.toByteArray()),
        DecodeError.UNTERMINATED_STRING,
        "missing NUL terminator rejected");

    // 3. 字符串内部嵌 \0
    byte[] embeddedNul = L014PetitionWireCodec.encodeRequestPayload("A\0B", "Body", 1);
    expectDecodeError(
        () -> L014PetitionWireCodec.decodePayload(0xCF2E, embeddedNul),
        DecodeError.EMBEDDED_NUL,
        "embedded NUL rejected");

    // 4. 尾字节残留（remaining() != 0）
    byte[] withTrailing = Arrays.copyOf(full, full.length + 1);
    withTrailing[withTrailing.length - 1] = 0x7F;
    expectDecodeError(
        () -> L014PetitionWireCodec.decodePayload(0xCF2E, withTrailing),
        DecodeError.TRAILING_BYTES,
        "trailing byte rejected");
    DecodedReply trailingReply =
        L014PetitionWireCodec.decodeReply(
            L014PetitionPacketHandler.handleRawPayload(0xC50F, withTrailing, 42L, neverCalled, id -> 0));
    check(
        trailingReply.replyOpcode() == 0x48CE
            && trailingReply.resultCode() == L014PetitionPacketHandler.RESULT_MALFORMED_PACKET,
        "trailing bytes return explicit 0x48CE error");

    // 5. 总包体超过 16384 字节
    byte[] oversized = new byte[L014PetitionWireCodec.MAX_PACKET_BYTES + 1];
    expectDecodeError(
        () -> L014PetitionWireCodec.decodePayload(0xCF2E, oversized),
        DecodeError.PACKET_TOO_LARGE,
        "oversized >16384 payload rejected");

    // 6. 原生校验尾错误（损坏 CRC）
    Packet badCrc = wrapNativePacket(0xCF2E, full);
    badCrc.body()[badCrc.bodyLength() - 1] ^= 0xFF;
    DecodedReply badCrcReply =
        L014PetitionWireCodec.decodeReply(
            L014PetitionPacketHandler.handleNativePacket(badCrc, 42L, neverCalled, id -> 5));
    check(
        badCrcReply.replyOpcode() == 0xAF0C
            && badCrcReply.resultCode() == L014PetitionPacketHandler.RESULT_MALFORMED_PACKET
            && badCrcReply.remainSeconds() == 5,
        "invalid native checksum returns explicit S2C error");
  }

  private static void testCooldownClampingAndClockRollback() {
    check(
        L014PetitionWireCodec.computeRemainingCooldownSeconds(60, 1015, 1000) == 45,
        "normal cooldown remaining 45s");
    check(
        L014PetitionWireCodec.computeRemainingCooldownSeconds(60, 1060, 1000) == 0,
        "exact expiry cooldown remaining 0s");
    check(
        L014PetitionWireCodec.computeRemainingCooldownSeconds(60, 1100, 1000) == 0,
        "past expiry cooldown clamped to 0s");
    check(
        L014PetitionWireCodec.computeRemainingCooldownSeconds(60, 990, 1000) == 60,
        "clock rollback clamped non-negative and bounded by cooldownSec");
    check(
        L014PetitionWireCodec.computeRemainingCooldownSeconds(60, 1000, 0) == 0,
        "no previous petition returns 0s");
  }

  private static void testEndToEndSqlitePersistenceAndCooldown() throws Exception {
    Path tmpDir = Files.createTempDirectory("l014-petition-codec-test-");
    try {
      Path dbPath = tmpDir.resolve("l014_test.db");
      Properties props = new Properties();
      props.setProperty("singleplayer.rebalance.enabled", "true");
      try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
        db.applySchema();
        try (Connection conn = db.open();
            Statement st = conn.createStatement()) {
          st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'u1','')");
          st.execute(
              "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
                  + "VALUES(10,1,0,'Hero10',1,50,1000)");
        }
        Clock clock = Clock.fixed(Instant.now(), ZoneOffset.UTC);
        var cooldownQuery =
            (L014PetitionPacketHandler.RemainingCooldownQuery)
                id -> L014PetitionPacketHandler.queryRemainingCooldown(db, id, clock);
        PetitionPersistenceDelegate delegate =
            L014PetitionPacketHandler.defaultDatabaseDelegate(db, clock, cooldownQuery);

        byte[] p1 = L014PetitionWireCodec.encodeRequestPayload("首条工单", "测试 0xCF2E 入库", 2);
        DecodedReply r1 =
            L014PetitionWireCodec.decodeReply(
                L014PetitionPacketHandler.handleNativePacket(
                    wrapNativePacket(0xCF2E, p1), 10L, delegate, cooldownQuery));
        check(r1.replyOpcode() == 0xAF0C && r1.resultCode() == 0 && r1.remainSeconds() == 60,
            "first SQLite submit succeeds with 0xAF0C result=0 remain=60");

        byte[] p2 = L014PetitionWireCodec.encodeRequestPayload("第二条工单", "冷却期内应返回真实剩余秒数", 2);
        DecodedReply r2 =
            L014PetitionWireCodec.decodeReply(
                L014PetitionPacketHandler.handleNativePacket(
                    wrapNativePacket(0xC50F, p2), 10L, delegate, cooldownQuery));
        check(
            r2.replyOpcode() == 0x48CE
                && r2.resultCode() == L014PetitionPacketHandler.RESULT_COOLDOWN_ACTIVE
                && r2.remainSeconds() > 0
                && r2.remainSeconds() <= 60,
            "cooldown rejection replies 0x48CE with real remainSeconds in (0, 60]");
      }
    } finally {
      try (var walk = Files.walk(tmpDir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  public static void main(String[] args) throws Exception {
    testDualOpcodeRoundTrip();
    testExactI32ReplyBytes();
    testLengthBoundariesAndNoSilentDrop();
    testMalformedWireAndTruncationCases();
    testCooldownClampingAndClockRollback();
    testEndToEndSqlitePersistenceAndCooldown();
    System.out.println("L014PetitionCodecTest PASSED (" + passed + " checks)");
  }
}
