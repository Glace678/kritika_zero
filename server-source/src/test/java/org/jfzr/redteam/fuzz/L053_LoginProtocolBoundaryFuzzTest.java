/* 【模块职责】验证 L053 登录协议边界守卫在合法与恶意输入下的全部正反边界断言。
 * 【上游入口与下游输出】独立 main 入口，使用合成字节流与隔离 Session 直接测试 L053_LoginProtocolBoundaryGuard。
 * 【线程模型与不变量】单线程确定性执行，不读写数据库或网络端口，不依赖外部状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 L053 守卫规则后同步更新本靶场正反用例并重跑。
 */

package org.jfzr.redteam.fuzz;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.protocol.ClientLogon;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L053_LoginProtocolBoundaryGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L053_LoginProtocolBoundaryFuzzTest {
  private static final int[] CRC16_TABLE = buildCrc16Table();
  private static int assertions;

  private L053_LoginProtocolBoundaryFuzzTest() {}

  public static void main(String[] args) {
    testValidClientLogonPasses();
    testClientLogonRejectsWrongOpcodeAndTrailingBytes();
    testClientLogonRejectsEmbeddedNullAndOversizedNarrowStrings();
    testSwitchClaimTrailerValidation();
    testCanIssueSwitchTicketRejectsBannedAndInvalidAccounts();
    testRevokeAndCloseOnLogonFailurePairsAndOrdersActions();
    System.out.println("L053_LoginProtocolBoundaryFuzzTest OK: " + assertions + " assertions");
  }

  private static void testValidClientLogonPasses() {
    byte[] body =
        buildLogonBody("hero01", "portal01", "token-abc-123", true, false, "sig-v1");
    ClientLogon parsed =
        L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(
            new Packet(L053_LoginProtocolBoundaryGuard.OP_LOGON, body));
    check("hero01".equals(parsed.account()), "account mismatch");
    check("portal01".equals(parsed.portalUserId()), "portalUserId mismatch");
    check("token-abc-123".equals(parsed.loginKey()), "loginKey mismatch");
    check(parsed.otp(), "otp mismatch");
    check(!parsed.inGameWeb(), "inGameWeb mismatch");
    check("sig-v1".equals(parsed.gameSignature()), "gameSignature mismatch");
  }

  private static void testClientLogonRejectsWrongOpcodeAndTrailingBytes() {
    byte[] validBody = buildLogonBody("hero01", "portal01", "token-abc", false, true, "sig-ok");

    expectIllegalArgument(
        () -> L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(null),
        "null packet must fail");
    expectIllegalArgument(
        () -> L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(new Packet(0x1234, validBody)),
        "wrong opcode must fail");
    expectIllegalArgument(
        () ->
            L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(
                new Packet(L053_LoginProtocolBoundaryGuard.OP_LOGON, null)),
        "null body must fail");

    byte[] withTrailing = Arrays.copyOf(validBody, validBody.length + 1);
    withTrailing[withTrailing.length - 1] = 0x7F;
    expectIllegalArgument(
        () ->
            L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(
                new Packet(L053_LoginProtocolBoundaryGuard.OP_LOGON, withTrailing)),
        "trailing dirty byte on 0x712B logon must fail");

    byte[] withThreeTrailing = Arrays.copyOf(validBody, validBody.length + 3);
    withThreeTrailing[validBody.length] = 0x01;
    withThreeTrailing[validBody.length + 1] = (byte) 0xAA;
    withThreeTrailing[validBody.length + 2] = 0x55;
    expectIllegalArgument(
        () ->
            L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(
                new Packet(L053_LoginProtocolBoundaryGuard.OP_LOGON, withThreeTrailing)),
        "3 trailing bytes on 0x712B logon must fail");
  }

  private static void testClientLogonRejectsEmbeddedNullAndOversizedNarrowStrings() {
    byte[] embeddedInLoginKey =
        buildLogonBodyRawNarrow(
            "hero01",
            "portal01",
            new byte[] {'a', 'b', 0x00, 'c', 0x00},
            false,
            false,
            new byte[] {'s', 'i', 'g', 0x00});
    expectIllegalArgument(
        () ->
            L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(
                new Packet(L053_LoginProtocolBoundaryGuard.OP_LOGON, embeddedInLoginKey)),
        "embedded NUL in loginKey must fail");

    byte[] embeddedInSignature =
        buildLogonBodyRawNarrow(
            "hero01",
            "portal01",
            new byte[] {'k', 'e', 'y', 0x00},
            false,
            false,
            new byte[] {'s', 0x00, 'g', 0x00});
    expectIllegalArgument(
        () ->
            L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(
                new Packet(L053_LoginProtocolBoundaryGuard.OP_LOGON, embeddedInSignature)),
        "embedded NUL in gameSignature must fail");

    byte[] oversizedLoginKey =
        buildLogonBody(
            "hero01",
            "portal01",
            "k".repeat(L053_LoginProtocolBoundaryGuard.MAX_LOGIN_KEY_BYTES),
            false,
            false,
            "sig");
    expectIllegalArgument(
        () ->
            L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(
                new Packet(L053_LoginProtocolBoundaryGuard.OP_LOGON, oversizedLoginKey)),
        "oversized loginKey (>256B including NUL) must fail");

    byte[] oversizedSignature =
        buildLogonBody(
            "hero01",
            "portal01",
            "key-ok",
            false,
            false,
            "s".repeat(L053_LoginProtocolBoundaryGuard.MAX_GAME_SIGNATURE_BYTES));
    expectIllegalArgument(
        () ->
            L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(
                new Packet(L053_LoginProtocolBoundaryGuard.OP_LOGON, oversizedSignature)),
        "oversized gameSignature (>512B including NUL) must fail");
  }

  private static void testSwitchClaimTrailerValidation() {
    byte[] payload = buildSwitchPayload("ch-main", "hero01", "ticket-9f8e7d6c");
    check(
        L053_LoginProtocolBoundaryGuard.validateSwitchClaimTrailer(payload, payload.length, 0),
        "0-byte trailer must pass");

    byte[] validEnvelopeBody =
        appendEnvelopeTrailer(L053_LoginProtocolBoundaryGuard.OP_SWITCH_CHANNEL, payload, 0x07);
    check(
        L053_LoginProtocolBoundaryGuard.validateSwitchClaimTrailer(
            validEnvelopeBody, payload.length, 3),
        "valid 3-byte NativeRequestEnvelope CRC trailer must pass");
    check(
        !L053_LoginProtocolBoundaryGuard.validateSwitchClaimTrailer(
            validEnvelopeBody, payload.length, 3, false),
        "strict mode must reject 3-byte trailer");

    byte[] tamperedEnvelopeBody = Arrays.copyOf(validEnvelopeBody, validEnvelopeBody.length);
    tamperedEnvelopeBody[tamperedEnvelopeBody.length - 1] ^= 0x01;
    check(
        !L053_LoginProtocolBoundaryGuard.validateSwitchClaimTrailer(
            tamperedEnvelopeBody, payload.length, 3),
        "tampered 3-byte CRC trailer must fail");

    byte[] forgedLegacyTrailer = Arrays.copyOf(payload, payload.length + 3);
    forgedLegacyTrailer[payload.length] = 0x00;
    forgedLegacyTrailer[payload.length + 1] = (byte) 0xAA;
    forgedLegacyTrailer[payload.length + 2] = 0x55;
    check(
        !L053_LoginProtocolBoundaryGuard.validateSwitchClaimTrailer(
            forgedLegacyTrailer, payload.length, 3),
        "forged 0xAA55 trailer without valid CRC must fail");

    byte[] oneByteTrailer = Arrays.copyOf(payload, payload.length + 1);
    check(
        !L053_LoginProtocolBoundaryGuard.validateSwitchClaimTrailer(
            oneByteTrailer, payload.length, 1),
        "1-byte trailer must fail");
    check(
        !L053_LoginProtocolBoundaryGuard.validateSwitchClaimTrailer(payload, payload.length - 1, 0),
        "inconsistent offset/remaining must fail");
    check(
        !L053_LoginProtocolBoundaryGuard.validateSwitchClaimTrailer(null, 0, 0),
        "null body must fail");
  }

  private static void testCanIssueSwitchTicketRejectsBannedAndInvalidAccounts() {
    AccountDao.Account active = new AccountDao.Account(42L, "hero01", "tencent", false, 100);
    AccountDao.Account banned = new AccountDao.Account(43L, "cheater01", "tencent", true, 0);
    AccountDao.Account zeroId = new AccountDao.Account(0L, "ghost01", "tencent", false, 0);

    check(
        L053_LoginProtocolBoundaryGuard.canIssueSwitchTicket(active),
        "active non-banned account must be eligible");
    L053_LoginProtocolBoundaryGuard.requireSwitchTicketEligible(active);

    check(
        !L053_LoginProtocolBoundaryGuard.canIssueSwitchTicket(banned),
        "banned account must be rejected");
    check(
        !L053_LoginProtocolBoundaryGuard.canIssueSwitchTicket(zeroId),
        "non-positive account id must be rejected");
    check(
        !L053_LoginProtocolBoundaryGuard.canIssueSwitchTicket(null),
        "null account must be rejected");

    expectIllegalArgument(
        () -> L053_LoginProtocolBoundaryGuard.requireSwitchTicketEligible(banned),
        "requireSwitchTicketEligible must reject banned account");
  }

  private static void testRevokeAndCloseOnLogonFailurePairsAndOrdersActions() {
    Session session = new Session("fuzz-logon-1", null, Stage.GATEWAY);
    check(!session.isRevoked(), "fresh session must not be revoked");

    List<String> events = new ArrayList<>();
    Packet badPacket = new Packet(L053_LoginProtocolBoundaryGuard.OP_LOGON, new byte[] {0x01});
    boolean caught = false;
    try {
      L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(badPacket);
    } catch (RuntimeException expected) {
      caught = true;
      L053_LoginProtocolBoundaryGuard.revokeAndCloseOnLogonFailure(
          session,
          () -> {
            check(session.isRevoked(), "session must already be revoked when closeAction runs");
            events.add("closed");
          });
    }
    check(caught, "malformed logon packet must throw RuntimeException");
    check(session.isRevoked(), "session must be revoked after failure guard");
    check(events.equals(List.of("closed")), "closeAction must run exactly once");

    AtomicBoolean nullSessionClosed = new AtomicBoolean(false);
    L053_LoginProtocolBoundaryGuard.revokeAndCloseOnLogonFailure(
        null, () -> nullSessionClosed.set(true));
    check(nullSessionClosed.get(), "closeAction must still run when session is null");
  }

  private static byte[] buildLogonBody(
      String account,
      String portalUserId,
      String loginKey,
      boolean otp,
      boolean inGameWeb,
      String gameSignature) {
    return buildLogonBodyRawNarrow(
        account,
        portalUserId,
        narrowBytesWithNull(loginKey),
        otp,
        inGameWeb,
        narrowBytesWithNull(gameSignature));
  }

  private static byte[] buildLogonBodyRawNarrow(
      String account,
      String portalUserId,
      byte[] loginKeyBytes,
      boolean otp,
      boolean inGameWeb,
      byte[] gameSignatureBytes) {
    PacketWriter writer = new PacketWriter();
    writeWideString(writer, account);
    writeWideString(writer, portalUserId);
    writer.u16(loginKeyBytes.length).bytes(loginKeyBytes);
    writer.u8(otp ? 1 : 0);
    writer.u8(inGameWeb ? 1 : 0);
    writer.u16(gameSignatureBytes.length).bytes(gameSignatureBytes);
    return writer.toByteArray();
  }

  private static byte[] buildSwitchPayload(String channel, String account, String key) {
    PacketWriter writer = new PacketWriter();
    writeWideString(writer, channel);
    writeWideString(writer, account);
    writeWideString(writer, key);
    return writer.toByteArray();
  }

  private static void writeWideString(PacketWriter writer, String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    writer.u16(text.length() + 1).bytes(utf16).u16(0);
  }

  private static byte[] narrowBytesWithNull(String text) {
    byte[] raw = text.getBytes(StandardCharsets.ISO_8859_1);
    return Arrays.copyOf(raw, raw.length + 1);
  }

  private static byte[] appendEnvelopeTrailer(int opcode, byte[] payload, int sequenceByte) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) (sequenceByte & 0xFF);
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
    return body;
  }

  private static int crcStep(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CRC16_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildCrc16Table() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        int poly = (value & 0x8000) != 0 ? 0x8005 : 0;
        value = ((value << 1) ^ poly) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L053 boundary check failed: " + message);
    }
  }

  private static void expectIllegalArgument(Runnable action, String message) {
    boolean threw = false;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      threw = true;
    }
    check(threw, message);
  }
}
