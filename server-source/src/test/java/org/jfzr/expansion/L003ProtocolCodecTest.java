// 【模块职责】验证 L003 双 Opcode 映射、严格 C2S 解码、畸形包 fuzz 拒单与 S2C 4 字节小端回包。
// 【上游入口与下游输出】独立内存回归测试，覆盖 L003ClassChangeCodec 与 L003ClassChangeEndpoint，不依赖数据库或外网。
// 【线程模型与不变量】纯内存单线程确定性测试；断言所有异常/未提交/畸形路径均返回非零错误码且永不返回 Result=0。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 org.jfzr.expansion.l003 任意编解码或错误码映射时必须运行本测试。

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.expansion.l003.L003ClassChangeCodec;
import org.jfzr.expansion.l003.L003ClassChangeCodec.DecodeResult;
import org.jfzr.expansion.l003.L003ClassChangeCodec.DecodedRequest;
import org.jfzr.expansion.l003.L003ClassChangeCodec.WireSchemaVersion;
import org.jfzr.expansion.l003.L003ClassChangeEndpoint;
import org.jfzr.expansion.l003.L003ClassChangeService;
import org.jfzr.expansion.l003.L003ClassChangeService.ExecutionResult;
import org.jfzr.expansion.l003.L003ErrorCode;
import org.jfzr.expansion.l003.L003RejectionException;
import org.jfzr.expansion.l003.L003SkillMigrationEngine;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L003ProtocolCodecTest {
  private L003ProtocolCodecTest() {}

  public static void main(String[] args) throws Exception {
    verifyDualOpcodeMapping();
    verifyS2cFourByteLittleEndianEncoding();
    verifyValidV1AndV2DecodingWithAndWithoutNativeTrailer();
    verifyMalformedAndFuzzRejection();
    verifyEndpointSuccessAndFailClosedPaths();
    verifyFourSessionGates();
    verifyBusinessRejectionExceptionMapping();
    System.out.println("l003_protocol_codec_test: all checks passed");
  }

  private static void verifyDualOpcodeMapping() {
    assertTrue(L003ClassChangeCodec.isSupportedRequestOpcode(0x259A), "0x259A supported");
    assertTrue(L003ClassChangeCodec.isSupportedRequestOpcode(0xA970), "0xA970 supported");
    assertTrue(!L003ClassChangeCodec.isSupportedRequestOpcode(0x1234), "0x1234 unsupported");
    assertEquals(0x2724, L003ClassChangeCodec.replyOpcodeFor(0x259A), "0x259A -> 0x2724");
    assertEquals(0x3768, L003ClassChangeCodec.replyOpcodeFor(0xA970), "0xA970 -> 0x3768");
    expectIllegalArg("unsupported replyOpcodeFor", () -> L003ClassChangeCodec.replyOpcodeFor(0x9999));
  }

  private static void verifyS2cFourByteLittleEndianEncoding() {
    Packet okFormula = L003ClassChangeCodec.encodeResultForRequest(0x259A, 0);
    assertEquals(0x2724, okFormula.opcode(), "formula reply opcode");
    assertEquals(4, okFormula.bodyLength(), "formula reply exact 4 bytes");
    assertBytes(new byte[] {0x00, 0x00, 0x00, 0x00}, okFormula.body(), "LE i32 0");
    assertEquals(0, L003ClassChangeCodec.decodeResult(okFormula), "decode LE 0");

    Packet errBinary = L003ClassChangeCodec.encodeResultForRequest(0xA970, 0x01020304);
    assertEquals(0x3768, errBinary.opcode(), "binary reply opcode");
    assertEquals(4, errBinary.bodyLength(), "binary reply exact 4 bytes");
    assertBytes(new byte[] {0x04, 0x03, 0x02, 0x01}, errBinary.body(), "LE i32 0x01020304");
    assertEquals(0x01020304, L003ClassChangeCodec.decodeResult(errBinary), "decode LE positive");

    Packet negReply = L003ClassChangeCodec.encodeResult(0x3768, -1);
    assertBytes(new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}, negReply.body(), "LE i32 -1");
    assertEquals(-1, L003ClassChangeCodec.decodeResult(negReply), "decode LE -1");

    expectIllegalArg("S2C wrong opcode", () -> L003ClassChangeCodec.encodeResult(0x259A, 0));
    expectIllegalArg("S2C truncated 3B", () -> L003ClassChangeCodec.decodeResult(new Packet(0x2724, new byte[3])));
    expectIllegalArg("S2C oversized 5B", () -> L003ClassChangeCodec.decodeResult(new Packet(0x3768, new byte[5])));
  }

  private static void verifyValidV1AndV2DecodingWithAndWithoutNativeTrailer() {
    int[] requestOpcodes = {0x259A, 0xA970};
    int[] replyOpcodes = {0x2724, 0x3768};
    for (int i = 0; i < requestOpcodes.length; i++) {
      int reqOp = requestOpcodes[i];
      int repOp = replyOpcodes[i];

      Packet v1 = L003ClassChangeCodec.encodeC2sV1(reqOp, 2, 17, "WARRIOR_BERSERKER");
      DecodeResult v1Res = L003ClassChangeCodec.decodeC2s(v1, WireSchemaVersion.V1_TAB_SLOT_TARGET_CLASS);
      assertTrue(v1Res.isValid(), "V1 valid decode for op " + reqOp);
      DecodedRequest v1Req = v1Res.request();
      assertEquals(reqOp, v1Req.requestOpcode(), "V1 request opcode");
      assertEquals(repOp, v1Req.replyOpcode(), "V1 reply opcode");
      assertEquals(2, v1Req.tabIndex(), "V1 tabIndex");
      assertEquals(17, v1Req.slotIndex(), "V1 slotIndex");
      assertEquals("WARRIOR_BERSERKER", v1Req.targetClassId(), "V1 targetClassId");
      assertTrue(!v1Req.nativeTrailerVerified(), "V1 raw without trailer");

      Packet v1Framed = new Packet(reqOp, withValidNativeTrailer(reqOp, v1.body()));
      DecodeResult v1FramedRes =
          L003ClassChangeCodec.decodeC2s(v1Framed, WireSchemaVersion.V1_TAB_SLOT_TARGET_CLASS);
      assertTrue(v1FramedRes.isValid(), "V1 with valid CRC trailer");
      assertTrue(v1FramedRes.request().nativeTrailerVerified(), "V1 trailer verified flag");

      Packet v2 = L003ClassChangeCodec.encodeC2sV2(reqOp, 9876543210123L, "ROGUE_CATACROBAT");
      DecodeResult v2Res = L003ClassChangeCodec.decodeC2s(v2, WireSchemaVersion.V2_ITEM_UID_TARGET_CLASS);
      assertTrue(v2Res.isValid(), "V2 valid decode for op " + reqOp);
      assertEquals(9876543210123L, v2Res.request().itemInstanceUid(), "V2 itemInstanceUid");
      assertEquals("ROGUE_CATACROBAT", v2Res.request().targetClassId(), "V2 targetClassId");

      // Version mismatch must fail closed (never silently reinterpret V1 bytes as V2).
      DecodeResult crossVersion =
          L003ClassChangeCodec.decodeC2s(v1, WireSchemaVersion.V2_ITEM_UID_TARGET_CLASS);
      assertTrue(!crossVersion.isValid(), "V1 payload rejected under V2 schema");
      assertTrue(crossVersion.errorCode() != 0, "cross-version error non-zero");
    }
  }

  private static void verifyMalformedAndFuzzRejection() {
    for (int op : new int[] {0x259A, 0xA970}) {
      // Null / empty / oversized payloads.
      assertRejected(L003ClassChangeCodec.decodeC2s(new Packet(op, null)), L003ClassChangeCodec.ERR_MALFORMED_PAYLOAD, "null body");
      assertRejected(L003ClassChangeCodec.decodeC2s(new Packet(op, new byte[0])), L003ClassChangeCodec.ERR_MALFORMED_PAYLOAD, "empty body");
      assertRejected(L003ClassChangeCodec.decodeC2s(new Packet(op, new byte[257])), L003ClassChangeCodec.ERR_MALFORMED_PAYLOAD, "oversized body");

      // Every truncated prefix of a valid V1 packet must be rejected.
      Packet validV1 = L003ClassChangeCodec.encodeC2sV1(op, 1, 5, "MAGE_SHADOWMAGE");
      for (int cut = 1; cut < validV1.bodyLength(); cut++) {
        byte[] prefix = Arrays.copyOf(validV1.body(), cut);
        DecodeResult res = L003ClassChangeCodec.decodeC2s(new Packet(op, prefix));
        assertTrue(!res.isValid() && res.errorCode() != 0, "truncated V1 cut=" + cut);
      }

      // Trailing garbage (1B, 2B, 3B invalid CRC, 4B) must be rejected.
      for (int extra : new int[] {1, 2, 3, 4}) {
        byte[] withGarbage = Arrays.copyOf(validV1.body(), validV1.bodyLength() + extra);
        withGarbage[withGarbage.length - 1] = 0x5A;
        assertRejected(
            L003ClassChangeCodec.decodeC2s(new Packet(op, withGarbage)),
            L003ClassChangeCodec.ERR_MALFORMED_PAYLOAD,
            "trailing garbage len+" + extra);
      }

      // Corrupted CRC in 3-byte native trailer must be rejected.
      byte[] badTrailer = withValidNativeTrailer(op, validV1.body());
      badTrailer[badTrailer.length - 1] ^= 0x01;
      assertRejected(
          L003ClassChangeCodec.decodeC2s(new Packet(op, badTrailer)),
          L003ClassChangeCodec.ERR_MALFORMED_PAYLOAD,
          "corrupted CRC trailer");

      // Out-of-bounds tab / slot and non-positive UID.
      byte[] badTab = new PacketWriter().u32(99L).u16(0).bytes(RoleListBuilder.wstr("WARRIOR")).toByteArray();
      assertRejected(L003ClassChangeCodec.decodeC2s(new Packet(op, badTab)), L003ClassChangeCodec.ERR_INVALID_SLOT_OR_UID, "tab out of bounds");

      byte[] badSlot = new PacketWriter().u32(0L).u16(600).bytes(RoleListBuilder.wstr("WARRIOR")).toByteArray();
      assertRejected(L003ClassChangeCodec.decodeC2s(new Packet(op, badSlot)), L003ClassChangeCodec.ERR_INVALID_SLOT_OR_UID, "slot out of bounds");

      byte[] zeroUid = new PacketWriter().u64(0L).bytes(RoleListBuilder.wstr("WARRIOR")).toByteArray();
      assertRejected(
          L003ClassChangeCodec.decodeC2s(new Packet(op, zeroUid), WireSchemaVersion.V2_ITEM_UID_TARGET_CLASS),
          L003ClassChangeCodec.ERR_INVALID_SLOT_OR_UID,
          "zero UID");

      // Illegal UTF-16LE strings: missing NUL, interior NUL, unpaired surrogate, illegal chars, zero codeUnits.
      byte[] missingNul = new PacketWriter().u32(0L).u16(1).u16(3).u16('A').u16('B').u16('C').toByteArray();
      assertRejected(L003ClassChangeCodec.decodeC2s(new Packet(op, missingNul)), L003ClassChangeCodec.ERR_INVALID_UTF16_STRING, "missing NUL");

      byte[] interiorNul = new PacketWriter().u32(0L).u16(1).u16(4).u16('A').u16(0).u16('B').u16(0).toByteArray();
      assertRejected(L003ClassChangeCodec.decodeC2s(new Packet(op, interiorNul)), L003ClassChangeCodec.ERR_INVALID_UTF16_STRING, "interior NUL");

      byte[] loneSurrogate = new PacketWriter().u32(0L).u16(1).u16(4).u16('A').u16(0xD800).u16('B').u16(0).toByteArray();
      assertRejected(L003ClassChangeCodec.decodeC2s(new Packet(op, loneSurrogate)), L003ClassChangeCodec.ERR_INVALID_UTF16_STRING, "lone high surrogate");

      byte[] illegalChars = new PacketWriter().u32(0L).u16(1).bytes(RoleListBuilder.wstr("WARRIOR;DROP")).toByteArray();
      assertRejected(L003ClassChangeCodec.decodeC2s(new Packet(op, illegalChars)), L003ClassChangeCodec.ERR_INVALID_TARGET_CLASS, "illegal SQL/special char");

      byte[] zeroLenStr = new PacketWriter().u32(0L).u16(1).u16(0).toByteArray();
      assertRejected(L003ClassChangeCodec.decodeC2s(new Packet(op, zeroLenStr)), L003ClassChangeCodec.ERR_INVALID_UTF16_STRING, "zero codeUnits");
    }

    // Unsupported opcode in decodeC2s.
    assertRejected(
        L003ClassChangeCodec.decodeC2s(new Packet(0x1111, new byte[] {1, 2, 3, 4})),
        L003ClassChangeCodec.ERR_UNSUPPORTED_OPCODE,
        "unsupported opcode");
  }

  private static void verifyEndpointSuccessAndFailClosedPaths() {
    Session validSession = new Session("test-sess-1", null, Stage.GAME);
    validSession.characterId(42);
    Session unauthenticatedSession = new Session("test-sess-nochar", null, Stage.GAME);
    Session revokedSession = new Session("test-sess-revoked", null, Stage.GAME);
    revokedSession.characterId(42);
    revokedSession.revoke();

    // 1. Committed success on both 0x259A -> 0x2724 and 0xA970 -> 0x3768.
    AtomicInteger serviceCalls = new AtomicInteger();
    L003ClassChangeService okService = (ctx, sess, req) -> {
      serviceCalls.incrementAndGet();
      return ExecutionResult.committedSuccess();
    };
    L003ClassChangeEndpoint okEndpoint = L003ClassChangeEndpoint.withService(okService);
    for (int[] pair : new int[][] {{0x259A, 0x2724}, {0xA970, 0x3768}}) {
      List<Packet> replies = new ArrayList<>();
      Packet req = L003ClassChangeCodec.encodeC2sV1(pair[0], 0, 3, "WARRIOR_DOOMBLADE");
      assertTrue(okEndpoint.dispatch(null, validSession, req, replies::add), "dispatched op " + pair[0]);
      assertEquals(1, replies.size(), "one S2C reply emitted");
      assertEquals(pair[1], replies.get(0).opcode(), "expected S2C opcode");
      assertEquals(4, replies.get(0).bodyLength(), "expected 4B S2C reply");
      assertEquals(0, L003ClassChangeCodec.decodeResult(replies.get(0)), "committed Result=0");
    }
    assertEquals(2, serviceCalls.get(), "service invoked twice for valid requests");

    // 2. Malformed payload MUST NOT invoke service and MUST return non-zero error.
    Packet truncated = new Packet(0xA970, new byte[] {0x01, 0x02});
    Packet malformedReply = okEndpoint.handlePacket(null, validSession, truncated);
    assertEquals(0x3768, malformedReply.opcode(), "malformed 0xA970 replies on 0x3768");
    assertEquals(L003ClassChangeCodec.ERR_MALFORMED_PAYLOAD, L003ClassChangeCodec.decodeResult(malformedReply), "malformed error code");
    assertEquals(2, serviceCalls.get(), "service NOT called on malformed payload");

    // 3. Invalid / revoked session MUST NOT invoke service and MUST return ERR_INVALID_SESSION.
    Packet validReq = L003ClassChangeCodec.encodeC2sV1(0x259A, 0, 1, "ROGUE_VALKYRIE");
    assertEquals(
        L003ClassChangeCodec.ERR_INVALID_SESSION,
        L003ClassChangeCodec.decodeResult(okEndpoint.handlePacket(null, null, validReq)),
        "null session rejected");
    assertEquals(
        L003ClassChangeCodec.ERR_INVALID_SESSION,
        L003ClassChangeCodec.decodeResult(okEndpoint.handlePacket(null, unauthenticatedSession, validReq)),
        "no-character session rejected");
    assertEquals(
        L003ClassChangeCodec.ERR_INVALID_SESSION,
        L003ClassChangeCodec.decodeResult(okEndpoint.handlePacket(null, revokedSession, validReq)),
        "revoked session rejected");
    assertEquals(2, serviceCalls.get(), "service NOT called on invalid sessions");

    // 4. Unwired service MUST fail closed with ERR_SERVICE_UNAVAILABLE (never Result=0).
    L003ClassChangeEndpoint unwired = L003ClassChangeEndpoint.withService(null);
    Packet unwiredReply = unwired.handlePacket(null, validSession, validReq);
    assertEquals(L003ClassChangeCodec.ERR_SERVICE_UNAVAILABLE, L003ClassChangeCodec.decodeResult(unwiredReply), "unwired fails closed");

    // 5. Business rejection preserves exact non-zero error code.
    L003ClassChangeEndpoint rejectEndpoint =
        L003ClassChangeEndpoint.withService((ctx, s, r) -> ExecutionResult.rejected(205, "NOT_IN_TOWN"));
    Packet bizReply = rejectEndpoint.handlePacket(null, validSession, validReq);
    assertEquals(205, L003ClassChangeCodec.decodeResult(bizReply), "business error code preserved");

    // 6. Anti-fake-success guard: resultCode==0 with transactionCommitted==false MUST be blocked.
    L003ClassChangeEndpoint fakeSuccessEndpoint =
        L003ClassChangeEndpoint.withService((ctx, s, r) -> new ExecutionResult(0, false, "uncommitted"));
    Packet guardReply = fakeSuccessEndpoint.handlePacket(null, validSession, validReq);
    assertEquals(
        L003ClassChangeCodec.ERR_UNCOMMITTED_TRANSACTION,
        L003ClassChangeCodec.decodeResult(guardReply),
        "uncommitted Result=0 blocked");

    // 7. Service exception MUST NOT escape or become Result=0.
    L003ClassChangeEndpoint throwingEndpoint =
        L003ClassChangeEndpoint.withService((ctx, s, r) -> {
          throw new IllegalStateException("simulated DB lock failure");
        });
    Packet errReply = throwingEndpoint.handlePacket(null, validSession, validReq);
    assertEquals(L003ClassChangeCodec.ERR_INTERNAL_ERROR, L003ClassChangeCodec.decodeResult(errReply), "exception mapped to ERR_INTERNAL_ERROR");

    // 8. WaveRouter static takeover ignores unrelated opcodes and fails closed on 0xA970 when unwired.
    L003ClassChangeEndpoint.bindDefaultService(null);
    List<Packet> waveReplies = new ArrayList<>();
    assertTrue(
        !L003ClassChangeEndpoint.tryHandleFromWaveRouter(null, validSession, new Packet(0x1234, new byte[4]), waveReplies::add),
        "unrelated opcode not intercepted");
    assertTrue(
        L003ClassChangeEndpoint.tryHandleFromWaveRouter(null, validSession, L003ClassChangeCodec.encodeC2sV1(0xA970, 0, 0, "MAGE_FROSTMAGE"), waveReplies::add),
        "0xA970 intercepted by WaveRouter takeover");
    assertEquals(1, waveReplies.size(), "one reply from WaveRouter takeover");
    assertEquals(0x3768, waveReplies.get(0).opcode(), "WaveRouter takeover reply opcode 0x3768");
    assertEquals(
        L003ClassChangeCodec.ERR_SERVICE_UNAVAILABLE,
        L003ClassChangeCodec.decodeResult(waveReplies.get(0)),
        "WaveRouter takeover never returns fake Result=0");
  }

  private static void verifyFourSessionGates() throws Exception {
    AtomicInteger serviceCalls = new AtomicInteger();
    L003ClassChangeEndpoint endpoint =
        L003ClassChangeEndpoint.withService(
            (ctx, sess, req) -> {
              serviceCalls.incrementAndGet();
              return ExecutionResult.committedSuccess();
            });
    Packet req = L003ClassChangeCodec.encodeC2sV1(0x259A, 0, 1, "WARRIOR_DOOMBLADE");

    // Gate 1: shutdownRequested must be rejected before invoking service.
    Session shuttingDown = new Session("gate-shutdown", null, Stage.GAME);
    shuttingDown.characterId(101);
    shuttingDown.shutdownRequested(true);
    assertEquals(
        L003ClassChangeCodec.ERR_INVALID_SESSION,
        L003ClassChangeCodec.decodeResult(endpoint.handlePacket(null, shuttingDown, req)),
        "shutdownRequested session rejected");
    assertEquals(0, serviceCalls.get(), "service NOT called on shutdownRequested");

    // Gate 2: open LoadingGate must be rejected; closing it allows execution.
    Session loading = new Session("gate-loading", null, Stage.GAME);
    loading.characterId(102);
    loading.gate().open("portal-loading");
    assertEquals(
        L003ClassChangeCodec.ERR_INVALID_SESSION,
        L003ClassChangeCodec.decodeResult(endpoint.handlePacket(null, loading, req)),
        "loading-gate-open session rejected");
    assertEquals(0, serviceCalls.get(), "service NOT called while loading gate open");
    loading.gate().discard("loading-finished");
    assertEquals(
        L003ClassChangeCodec.RESULT_OK,
        L003ClassChangeCodec.decodeResult(endpoint.handlePacket(null, loading, req)),
        "loading-gate-closed session allowed");
    assertEquals(1, serviceCalls.get(), "service invoked once loading gate closed");

    // Gate 3: secondPasswordRequired without authentication must be rejected; once authed allowed.
    Session unauthed2p = new Session("gate-2p", null, Stage.GAME);
    unauthed2p.characterId(103);
    unauthed2p.secondPasswordRequired(true);
    assertEquals(
        L003ClassChangeCodec.ERR_INVALID_SESSION,
        L003ClassChangeCodec.decodeResult(endpoint.handlePacket(null, unauthed2p, req)),
        "unauthenticated second-password session rejected");
    assertEquals(1, serviceCalls.get(), "service NOT called before second password auth");
    unauthed2p.secondPasswordAuthenticated(true);
    assertEquals(
        L003ClassChangeCodec.RESULT_OK,
        L003ClassChangeCodec.decodeResult(endpoint.handlePacket(null, unauthed2p, req)),
        "authenticated second-password session allowed");
    assertEquals(2, serviceCalls.get(), "service invoked after second password auth");

    // Gate 4: active account ownership under real GameContext (takeover / displaced session).
    verifyActiveAccountOwnerGate(endpoint, req, serviceCalls);
  }

  private static void verifyActiveAccountOwnerGate(
      L003ClassChangeEndpoint endpoint, Packet req, AtomicInteger serviceCalls) throws Exception {
    Path workDir = Files.createTempDirectory("l003-codec-owner-");
    Path dbPath = workDir.resolve("owner.db");
    Path resDir = workDir.resolve("res");
    Files.createDirectories(resDir);
    EmbeddedChannel chOld = new EmbeddedChannel();
    EmbeddedChannel chNew = new EmbeddedChannel();
    GameContext ctx = null;
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      ctx = createGameContext(buildTestConfig(dbPath, resDir), db);

      Session oldSess = new Session("gate-owner-old", chOld, Stage.GAME);
      oldSess.account("l003_owner_acct");
      oldSess.characterId(201);
      // Not yet claimed in SessionManager -> rejected.
      assertEquals(
          L003ClassChangeCodec.ERR_INVALID_SESSION,
          L003ClassChangeCodec.decodeResult(endpoint.handlePacket(ctx, oldSess, req)),
          "unregistered session rejected by active-owner gate");
      int callsBefore = serviceCalls.get();

      ctx.sessions().claimAccountOwnership(oldSess);
      assertEquals(
          L003ClassChangeCodec.RESULT_OK,
          L003ClassChangeCodec.decodeResult(endpoint.handlePacket(ctx, oldSess, req)),
          "active owner session allowed");
      assertEquals(callsBefore + 1, serviceCalls.get(), "service invoked for active owner");

      // New login takes over account ownership -> oldSess is displaced and must be rejected.
      Session newSess = new Session("gate-owner-new", chNew, Stage.GAME);
      newSess.account("l003_owner_acct");
      newSess.characterId(201);
      ctx.sessions().claimAccountOwnership(newSess);

      assertEquals(
          L003ClassChangeCodec.ERR_INVALID_SESSION,
          L003ClassChangeCodec.decodeResult(endpoint.handlePacket(ctx, oldSess, req)),
          "displaced/non-owner session rejected");
      assertEquals(callsBefore + 1, serviceCalls.get(), "service NOT called for displaced session");

      assertEquals(
          L003ClassChangeCodec.RESULT_OK,
          L003ClassChangeCodec.decodeResult(endpoint.handlePacket(ctx, newSess, req)),
          "new active owner session allowed");
      assertEquals(callsBefore + 2, serviceCalls.get(), "service invoked for new active owner");
    } finally {
      if (ctx != null) {
        ctx.close();
      }
      chOld.finishAndReleaseAll();
      chNew.finishAndReleaseAll();
      deleteTree(workDir);
    }
  }

  private static void verifyBusinessRejectionExceptionMapping() {
    Session validSession = new Session("biz-reject-sess", null, Stage.GAME);
    validSession.characterId(301);
    Packet req = L003ClassChangeCodec.encodeC2sV1(0x259A, 0, 2, "WARRIOR_DOOMBLADE");

    // All 21 L003ErrorCode values thrown via L003RejectionException must map to ERR_BUSINESS_REJECTED(8).
    L003ErrorCode[] allCodes = L003ErrorCode.values();
    assertTrue(allCodes.length >= 21, "expected all L003ErrorCode variants");
    for (L003ErrorCode code : allCodes) {
      L003ClassChangeEndpoint ep =
          L003ClassChangeEndpoint.withService(
              (ctx, s, r) -> {
                throw new L003RejectionException(code, "simulated rejection: " + code);
              });
      Packet reply = ep.handlePacket(null, validSession, req);
      assertEquals(0x2724, reply.opcode(), "rejection reply opcode");
      assertEquals(
          L003ClassChangeCodec.ERR_BUSINESS_REJECTED,
          L003ClassChangeCodec.decodeResult(reply),
          "L003RejectionException(" + code + ") -> ERR_BUSINESS_REJECTED(8)");
    }

    // L003SkillMigrationEngine.Rejected must also map to ERR_BUSINESS_REJECTED(8).
    for (L003SkillMigrationEngine.Reason reason : L003SkillMigrationEngine.Reason.values()) {
      L003ClassChangeEndpoint ep =
          L003ClassChangeEndpoint.withService(
              (ctx, s, r) -> {
                throw new L003SkillMigrationEngine.Rejected(reason, "simulated migration reject: " + reason);
              });
      Packet reply = ep.handlePacket(null, validSession, req);
      assertEquals(
          L003ClassChangeCodec.ERR_BUSINESS_REJECTED,
          L003ClassChangeCodec.decodeResult(reply),
          "L003SkillMigrationEngine.Rejected(" + reason + ") -> ERR_BUSINESS_REJECTED(8)");
    }

    // Unexpected internal exception must still map to ERR_INTERNAL_ERROR(9).
    L003ClassChangeEndpoint internalErrEp =
        L003ClassChangeEndpoint.withService(
            (ctx, s, r) -> {
              throw new RuntimeException("unexpected crash");
            });
    assertEquals(
        L003ClassChangeCodec.ERR_INTERNAL_ERROR,
        L003ClassChangeCodec.decodeResult(internalErrEp.handlePacket(null, validSession, req)),
        "unknown RuntimeException -> ERR_INTERNAL_ERROR(9)");
  }

  private static ServerConfig buildTestConfig(Path dbPath, Path resDir) {
    ServerConfig base = ServerConfig.load();
    return new ServerConfig(
        base.bindAddress(),
        base.worldStatusPort(),
        base.gatewayPort(),
        base.gamePort(),
        dbPath.toString(),
        resDir.toAbsolutePath().toString(),
        base.frameMode(),
        base.frameDumpLimit(),
        base.worldName(),
        base.worldStatusText(),
        base.advertiseHost(),
        base.logLevel(),
        base.worldStatusReplyEnabled(),
        base.worldStatusReplyOp(),
        base.handshakeReplyEnabled(),
        base.loginBatchReplayEnabled(),
        base.loginBatchReplyIndices(),
        base.autoAdvanceEnabled(),
        base.autoAdvanceSec(),
        base.roleListFrom(),
        base.roleListTo(),
        base.keepAliveSec(),
        base.keepAliveEnabled(),
        base.worldStatusPushHex(),
        base.soloBalance());
  }

  private static GameContext createGameContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      var paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static byte[] withValidNativeTrailer(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    crc = crc16Step(crc, total);
    crc = crc16Step(crc, total >>> 8);
    crc = crc16Step(crc, stream);
    crc = crc16Step(crc, stream >>> 8);
    crc = crc16Step(crc, opcode);
    crc = crc16Step(crc, opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crc16Step(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static int crc16Step(int crc, int input) {
    crc ^= (input & 0xFF) << 8;
    for (int bit = 0; bit < 8; bit++) {
      int poly = (crc & 0x8000) != 0 ? 0x8005 : 0;
      crc = ((crc << 1) ^ poly) & 0xFFFF;
    }
    return crc;
  }

  private static void assertRejected(DecodeResult result, int expectedCode, String label) {
    if (result.isValid() || result.errorCode() != expectedCode) {
      throw new AssertionError(
          label + ": expected rejected code=" + expectedCode
              + " but got valid=" + result.isValid() + " code=" + result.errorCode()
              + " reason=" + result.errorReason());
    }
  }

  private static void assertTrue(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
  }

  private static void assertEquals(long expected, long actual, String label) {
    if (expected != actual) {
      throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertEquals(String expected, String actual, String label) {
    if (!expected.equals(actual)) {
      throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertBytes(byte[] expected, byte[] actual, String label) {
    if (!Arrays.equals(expected, actual)) {
      throw new AssertionError(
          label + ": expected=" + Arrays.toString(expected) + " actual=" + Arrays.toString(actual));
    }
  }

  private static void expectIllegalArg(String label, Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(label + ": expected IllegalArgumentException");
  }
}
