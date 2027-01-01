/* 【模块职责】验证 L053 登录协议边界守卫在合法与恶意输入下的全部正反边界断言，并直测生产契约与 ShutDown 票据吊销。
 * 【上游入口与下游输出】独立 main 入口，使用合成字节流、隔离临时 SQLite 与 EmbeddedChannel 直测生产类与 L053_LoginProtocolBoundaryGuard。
 * 【线程模型与不变量】单线程确定性执行，不连接网络端口、不修改生产库，结束时自动清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 L053 守卫规则后同步更新本靶场正反用例并重跑。
 */

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.protocol.ClientLogon;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.LoginBusinessFrames;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L053_LoginProtocolBoundaryGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L053_LoginProtocolBoundaryFuzzTest {
  private static final int[] CRC16_TABLE = buildCrc16Table();
  private static int assertions;

  private L053_LoginProtocolBoundaryFuzzTest() {}

  public static void main(String[] args) throws Exception {
    testValidClientLogonPasses();
    testClientLogonRejectsWrongOpcodeAndTrailingBytes();
    testClientLogonRejectsEmbeddedNullAndOversizedNarrowStrings();
    testSwitchClaimTrailerValidation();
    testCanIssueSwitchTicketRejectsBannedAndInvalidAccounts();
    testRevokeAndCloseOnLogonFailurePairsAndOrdersActions();
    int baselineGuardAssertions = assertions;
    check(
        baselineGuardAssertions == 34,
        "baseline guard assertion count must remain 34, got " + baselineGuardAssertions);

    testProductionClientLogonContractGapsVsGuard();
    testProductionClaimSwitchAndShutdownTicketRevocation();
    testOnGatewayShutdownEdgeCases();
    System.out.println(
        "L053_LoginProtocolBoundaryFuzzTest OK: "
            + assertions
            + " assertions (baselineGuard="
            + baselineGuardAssertions
            + ")");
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

  private static void testProductionClientLogonContractGapsVsGuard() {
    byte[] validBody = buildLogonBody("hero01", "portal01", "token-ok", true, false, "sig-ok");

    // 1) Trailing dirty bytes: production ClientLogon.read accepts; guard rejects.
    byte[] withOneTrailing = Arrays.copyOf(validBody, validBody.length + 1);
    withOneTrailing[withOneTrailing.length - 1] = 0x7F;
    Packet trailing1Packet = new Packet(L053_LoginProtocolBoundaryGuard.OP_LOGON, withOneTrailing);
    ClientLogon prodTrailing1 = ClientLogon.read(trailing1Packet);
    check(
        "hero01".equals(prodTrailing1.account()),
        "prod ClientLogon.read reproduces trailing-1B acceptance gap");
    expectIllegalArgument(
        () -> L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(trailing1Packet),
        "guard must reject trailing-1B ClientLogon packet");

    byte[] withThreeTrailing = Arrays.copyOf(validBody, validBody.length + 3);
    withThreeTrailing[validBody.length] = 0x01;
    withThreeTrailing[validBody.length + 1] = (byte) 0xAA;
    withThreeTrailing[validBody.length + 2] = 0x55;
    Packet trailing3Packet = new Packet(L053_LoginProtocolBoundaryGuard.OP_LOGON, withThreeTrailing);
    ClientLogon prodTrailing3 = ClientLogon.read(trailing3Packet);
    check(
        "token-ok".equals(prodTrailing3.loginKey()),
        "prod ClientLogon.read reproduces trailing-3B acceptance gap");
    expectIllegalArgument(
        () -> L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(trailing3Packet),
        "guard must reject trailing-3B ClientLogon packet");

    // 2) Oversized narrow strings: production ClientLogon.read accepts; guard rejects.
    String longKey = "k".repeat(L053_LoginProtocolBoundaryGuard.MAX_LOGIN_KEY_BYTES + 44);
    Packet oversizedKeyPacket =
        new Packet(
            L053_LoginProtocolBoundaryGuard.OP_LOGON,
            buildLogonBody("hero01", "portal01", longKey, false, false, "sig"));
    ClientLogon prodOversizedKey = ClientLogon.read(oversizedKeyPacket);
    check(
        prodOversizedKey.loginKey().length() == longKey.length(),
        "prod ClientLogon.read reproduces oversized loginKey acceptance gap");
    expectIllegalArgument(
        () -> L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(oversizedKeyPacket),
        "guard must reject oversized loginKey");

    String longSig = "s".repeat(L053_LoginProtocolBoundaryGuard.MAX_GAME_SIGNATURE_BYTES + 88);
    Packet oversizedSigPacket =
        new Packet(
            L053_LoginProtocolBoundaryGuard.OP_LOGON,
            buildLogonBody("hero01", "portal01", "key-ok", false, false, longSig));
    ClientLogon prodOversizedSig = ClientLogon.read(oversizedSigPacket);
    check(
        prodOversizedSig.gameSignature().length() == longSig.length(),
        "prod ClientLogon.read reproduces oversized gameSignature acceptance gap");
    expectIllegalArgument(
        () -> L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(oversizedSigPacket),
        "guard must reject oversized gameSignature");

    // 3) Embedded NUL in narrow strings: production ClientLogon.read accepts; guard rejects.
    Packet embeddedKeyPacket =
        new Packet(
            L053_LoginProtocolBoundaryGuard.OP_LOGON,
            buildLogonBodyRawNarrow(
                "hero01",
                "portal01",
                new byte[] {'a', 'b', 0x00, 'c', 0x00},
                false,
                false,
                new byte[] {'s', 'i', 'g', 0x00}));
    ClientLogon prodEmbeddedKey = ClientLogon.read(embeddedKeyPacket);
    check(
        prodEmbeddedKey.loginKey().indexOf('\0') == 2,
        "prod ClientLogon.read reproduces embedded NUL in loginKey");
    expectIllegalArgument(
        () -> L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(embeddedKeyPacket),
        "guard must reject embedded NUL in loginKey");

    Packet embeddedSigPacket =
        new Packet(
            L053_LoginProtocolBoundaryGuard.OP_LOGON,
            buildLogonBodyRawNarrow(
                "hero01",
                "portal01",
                new byte[] {'k', 'e', 'y', 0x00},
                false,
                false,
                new byte[] {'s', 0x00, 'g', 0x00}));
    ClientLogon prodEmbeddedSig = ClientLogon.read(embeddedSigPacket);
    check(
        prodEmbeddedSig.gameSignature().indexOf('\0') == 1,
        "prod ClientLogon.read reproduces embedded NUL in gameSignature");
    expectIllegalArgument(
        () -> L053_LoginProtocolBoundaryGuard.validateClientLogonPacket(embeddedSigPacket),
        "guard must reject embedded NUL in gameSignature");
  }

  private static void testProductionClaimSwitchAndShutdownTicketRevocation() throws Exception {
    Path tempDir = Files.createTempDirectory("l053-protocol-boundary-live-");
    Path dbPath = tempDir.resolve("l053_boundary.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedLoginProtocolConfig(db);
      AccountDao accountDao = new AccountDao(db);
      accountDao.findOrCreate("hero01", "");
      ServerConfig config =
          new ServerConfig(
              "127.0.0.1",
              23333,
              23332,
              23331,
              dbPath.toString(),
              "",
              ServerConfig.FrameMode.FRAMED,
              4096,
              "TestWorld",
              "COMFORTABLE",
              "127.0.0.1",
              "INFO",
              false,
              65389,
              false,
              false,
              "13",
              false,
              6,
              8,
              30,
              15,
              false,
              "",
              SoloBalance.VANILLA);
      LoginBusinessFrames frames = new LoginBusinessFrames(db, config, accountDao, () -> 0);

      Session gwSession = new Session("l053-gw-live", null, Stage.GATEWAY);
      gwSession.account("hero01");
      verifyClaimSwitchTrailerLiveFire(frames, gwSession);
      verifyShutdownTicketRevocationLiveFire(frames, "hero01");
    } finally {
      deleteTreeQuietly(tempDir);
    }
  }

  private static void verifyClaimSwitchTrailerLiveFire(
      LoginBusinessFrames frames, Session gwSession) {
    // 1) Legacy 0-byte trailer: both guard bridge and production claimSwitch accept.
    byte[] zeroTrailerClaim = extractSwitchClaimBody(frames.allowSwitchChannel(gwSession).body());
    PacketReader zeroReader = readSwitchClaimPrefixReader(zeroTrailerClaim);
    check(
        L053_LoginProtocolBoundaryGuard.verifySwitchClaimEnvelopeTrailer(
            zeroTrailerClaim, zeroReader),
        "guard bridge must accept 0-byte legacy claimSwitch trailer");
    Session gameZero = new Session("l053-game-zero", null, Stage.GAME);
    check(
        frames.claimSwitch(gameZero, zeroTrailerClaim),
        "prod claimSwitch must accept valid 0-byte legacy trailer");

    // 2) Valid 3-byte NativeRequestEnvelope CRC16 trailer: both guard bridge and prod accept.
    byte[] validPayload = extractSwitchClaimBody(frames.allowSwitchChannel(gwSession).body());
    byte[] validEnvelopeClaim =
        appendEnvelopeTrailer(
            L053_LoginProtocolBoundaryGuard.OP_SWITCH_CHANNEL, validPayload, 0x05);
    PacketReader validEnvReader = readSwitchClaimPrefixReader(validEnvelopeClaim);
    check(
        L053_LoginProtocolBoundaryGuard.verifySwitchClaimEnvelopeTrailer(
            validEnvelopeClaim, validEnvReader),
        "guard bridge must accept valid 3-byte NativeRequestEnvelope CRC16 trailer");
    check(
        L053_LoginProtocolBoundaryGuard.isValidNativeEnvelopeTrailer(
            L053_LoginProtocolBoundaryGuard.OP_SWITCH_CHANNEL,
            validEnvelopeClaim,
            validPayload.length),
        "isValidNativeEnvelopeTrailer must accept valid 3-byte CRC16 trailer");
    Session gameValidEnv = new Session("l053-game-valid-env", null, Stage.GAME);
    check(
        frames.claimSwitch(gameValidEnv, validEnvelopeClaim),
        "prod claimSwitch must accept valid 3-byte envelope trailer");

    // 3) Tampered 3-byte CRC16 trailer: prod claimSwitch accepts (c76e293b7 gap); guard rejects.
    byte[] tamperedPayload = extractSwitchClaimBody(frames.allowSwitchChannel(gwSession).body());
    byte[] tamperedEnvelopeClaim =
        appendEnvelopeTrailer(
            L053_LoginProtocolBoundaryGuard.OP_SWITCH_CHANNEL, tamperedPayload, 0x09);
    tamperedEnvelopeClaim[tamperedEnvelopeClaim.length - 1] ^= 0xFF;
    PacketReader tamperedReader = readSwitchClaimPrefixReader(tamperedEnvelopeClaim);
    check(
        !L053_LoginProtocolBoundaryGuard.verifySwitchClaimEnvelopeTrailer(
            tamperedEnvelopeClaim, tamperedReader),
        "guard bridge must reject tampered 3-byte CRC16 trailer");
    check(
        !L053_LoginProtocolBoundaryGuard.isValidNativeEnvelopeTrailer(
            L053_LoginProtocolBoundaryGuard.OP_SWITCH_CHANNEL,
            tamperedEnvelopeClaim,
            tamperedPayload.length),
        "isValidNativeEnvelopeTrailer must reject tampered 3-byte CRC16 trailer");
    Session gameTampered = new Session("l053-game-tampered", null, Stage.GAME);
    check(
        frames.claimSwitch(gameTampered, tamperedEnvelopeClaim),
        "prod claimSwitch reproduces tampered 3-byte CRC16 acceptance gap");
  }

  private static void verifyShutdownTicketRevocationLiveFire(
      LoginBusinessFrames frames, String account) {
    // 1) Baseline GatewayBusinessRequests (c76e293b7:L62-L69) without revokeSwitchTickets:
    EmbeddedChannel baselineChannel = new EmbeddedChannel();
    Session gwBaseline = new Session("l053-gw-shutdown-baseline", baselineChannel, Stage.GATEWAY);
    gwBaseline.account(account);
    byte[] baselineClaim = extractSwitchClaimBody(frames.allowSwitchChannel(gwBaseline).body());
    gwBaseline.shutdownRequested(true);
    gwBaseline.revoke();
    baselineChannel.close();
    Session gameAfterBaselineShutdown = new Session("l053-game-after-baseline", null, Stage.GAME);
    check(
        frames.claimSwitch(gameAfterBaselineShutdown, baselineClaim),
        "baseline 0xE349 ShutDown without revokeSwitchTickets leaves issued ticket claimable");

    // 2) Guarded 0xE349 ShutDown via L053_LoginProtocolBoundaryGuard.onGatewayShutdown:
    EmbeddedChannel guardedChannel = new EmbeddedChannel();
    Session gwGuarded = new Session("l053-gw-shutdown-guarded", guardedChannel, Stage.GATEWAY);
    gwGuarded.account(account);
    byte[] guardedClaim = extractSwitchClaimBody(frames.allowSwitchChannel(gwGuarded).body());
    AtomicInteger revokedTickets = new AtomicInteger();
    L053_LoginProtocolBoundaryGuard.onGatewayShutdown(
        gwGuarded, () -> revokedTickets.set(frames.revokeSwitchTickets(gwGuarded.account())));
    check(gwGuarded.shutdownRequested(), "onGatewayShutdown must set shutdownRequested(true)");
    check(gwGuarded.isRevoked(), "onGatewayShutdown must revoke session");
    check(!guardedChannel.isOpen(), "onGatewayShutdown must close session channel");
    check(revokedTickets.get() == 1, "onGatewayShutdown must revoke issued switch ticket");
    Session gameAfterGuardedShutdown = new Session("l053-game-after-guarded", null, Stage.GAME);
    check(
        !frames.claimSwitch(gameAfterGuardedShutdown, guardedClaim),
        "claimSwitch must fail after guarded 0xE349 ShutDown revokes switch tickets");
  }

  private static void testOnGatewayShutdownEdgeCases() {
    check(
        L053_LoginProtocolBoundaryGuard.OP_GATEWAY_SHUTDOWN == 0xE349,
        "OP_GATEWAY_SHUTDOWN constant must match 0xE349");
    check(
        !L053_LoginProtocolBoundaryGuard.verifySwitchClaimEnvelopeTrailer(null, null),
        "verifySwitchClaimEnvelopeTrailer must reject null inputs");
    check(
        !L053_LoginProtocolBoundaryGuard.isValidNativeEnvelopeTrailer(
            L053_LoginProtocolBoundaryGuard.OP_SWITCH_CHANNEL, null, 0),
        "isValidNativeEnvelopeTrailer must reject null body");

    AtomicBoolean nullSessionRevoked = new AtomicBoolean(false);
    L053_LoginProtocolBoundaryGuard.onGatewayShutdown(null, () -> nullSessionRevoked.set(true));
    check(nullSessionRevoked.get(), "onGatewayShutdown must still run revokeTickets if session null");

    EmbeddedChannel failingChannel = new EmbeddedChannel();
    Session failingSession = new Session("l053-gw-shutdown-err", failingChannel, Stage.GATEWAY);
    boolean threw = false;
    try {
      L053_LoginProtocolBoundaryGuard.onGatewayShutdown(
          failingSession,
          () -> {
            throw new IllegalStateException("simulated revoke error");
          });
    } catch (IllegalStateException expected) {
      threw = true;
    }
    check(threw, "onGatewayShutdown must propagate revokeTickets exception");
    check(failingSession.shutdownRequested(), "shutdownRequested set even if revokeTickets throws");
    check(failingSession.isRevoked(), "session revoked even if revokeTickets throws");
    check(!failingChannel.isOpen(), "channel still closed in finally even if revokeTickets throws");
  }

  private static void seedLoginProtocolConfig(Database db) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS login_protocol_config ("
              + "key TEXT PRIMARY KEY, value TEXT NOT NULL)");
      statement.execute(
          "INSERT OR REPLACE INTO login_protocol_config(key, value) VALUES "
              + "('default.channel.id', 'CH_01'), ('gateway.channel.id', 'GW_01')");
    }
  }

  private static byte[] extractSwitchClaimBody(byte[] allowBody) {
    PacketReader reader = new PacketReader(allowBody);
    reader.u32();
    int start = reader.position();
    for (int i = 0; i < 3; i++) {
      int chars = reader.u16();
      reader.bytes(chars * 2);
    }
    return Arrays.copyOfRange(allowBody, start, reader.position());
  }

  private static PacketReader readSwitchClaimPrefixReader(byte[] claimBody) {
    PacketReader reader = new PacketReader(claimBody);
    for (int i = 0; i < 3; i++) {
      int chars = reader.u16();
      reader.bytes(chars * 2);
    }
    return reader;
  }

  private static void deleteTreeQuietly(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ignored) {
          // Best-effort cleanup of temp test directory.
        }
      });
    } catch (IOException ignored) {
      // Best-effort cleanup of temp test directory.
    }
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
