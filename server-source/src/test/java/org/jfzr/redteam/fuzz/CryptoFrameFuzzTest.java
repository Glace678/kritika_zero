// 【模块职责】无头验证 L051_CryptoContractGuard 的防明文降级、只读 S-box 快照隔离与切片越界阻断契约。
// 【上游入口与下游输出】依赖编译后的 server.jar 与 app/lib，无需外部数据库即可独立执行模糊与回归测试。
// 【线程模型与不变量】单线程配合本地 Netty LocalChannel 验证强制关链；严禁修改或污染 SboxCryptor 静态表。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L051_CryptoContractGuard 时须全量通过本测试及 server-source/test.py。
package org.jfzr.redteam.fuzz;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.jfzr.crypto.ICryptor;
import org.jfzr.crypto.IdentityCryptor;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.redteam.guards.L051_CryptoContractGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class CryptoFrameFuzzTest {
  private static int checks;

  private CryptoFrameFuzzTest() {}

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
    checks++;
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, Runnable action, String label) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expected.isInstance(thrown)) {
        checks++;
        return;
      }
      throw new AssertionError(
          label + ": expected " + expected.getName() + " but got " + thrown.getClass().getName(),
          thrown);
    }
    throw new AssertionError(label + ": expected " + expected.getName() + " but nothing thrown");
  }

  private static void testSafeTableCopiesIsolateStaticTables() {
    byte[] rawEncode = SboxCryptor.encodeTable();
    byte[] rawDecode = SboxCryptor.decodeTable();
    byte originalEnc0 = rawEncode[0];
    byte originalEncLast = rawEncode[SboxCryptor.TABLE_SIZE - 1];
    byte originalDec0 = rawDecode[0];
    byte originalDecLast = rawDecode[SboxCryptor.TABLE_SIZE - 1];

    byte[] encCopy = L051_CryptoContractGuard.safeEncodeTableCopy();
    byte[] decCopy = L051_CryptoContractGuard.safeDecodeTableCopy();
    check(encCopy != rawEncode, "safeEncodeTableCopy must not return static array reference");
    check(decCopy != rawDecode, "safeDecodeTableCopy must not return static array reference");
    check(encCopy.length == SboxCryptor.TABLE_SIZE, "encode table copy length mismatch");
    check(decCopy.length == SboxCryptor.TABLE_SIZE, "decode table copy length mismatch");
    check(Arrays.equals(encCopy, rawEncode), "encode table copy content mismatch");
    check(Arrays.equals(decCopy, rawDecode), "decode table copy content mismatch");

    encCopy[0] = (byte) (originalEnc0 ^ 0xFF);
    encCopy[SboxCryptor.TABLE_SIZE - 1] = (byte) (originalEncLast ^ 0x55);
    decCopy[0] = (byte) (originalDec0 ^ 0xFF);
    decCopy[SboxCryptor.TABLE_SIZE - 1] = (byte) (originalDecLast ^ 0x55);

    check(SboxCryptor.encodeTable()[0] == originalEnc0, "encodeTable[0] was polluted");
    check(
        SboxCryptor.encodeTable()[SboxCryptor.TABLE_SIZE - 1] == originalEncLast,
        "encodeTable[last] was polluted");
    check(SboxCryptor.decodeTable()[0] == originalDec0, "decodeTable[0] was polluted");
    check(
        SboxCryptor.decodeTable()[SboxCryptor.TABLE_SIZE - 1] == originalDecLast,
        "decodeTable[last] was polluted");

    byte[] freshEncCopy = L051_CryptoContractGuard.safeEncodeTableCopy();
    check(freshEncCopy[0] == originalEnc0, "fresh safeEncodeTableCopy saw polluted byte");

    expectThrows(
        IllegalStateException.class,
        () -> L051_CryptoContractGuard.safeTableSnapshot(null),
        "safeTableSnapshot(null)");
    expectThrows(
        IllegalStateException.class,
        () -> L051_CryptoContractGuard.safeTableSnapshot(new byte[16]),
        "safeTableSnapshot(short)");
  }

  private static void testSafeSliceTransformBlocksZeroPad() {
    byte[] payload4B = new byte[] {0x11, 0x22, 0x33, 0x44};
    expectThrows(
        IndexOutOfBoundsException.class,
        () -> L051_CryptoContractGuard.safeSliceTransform(IdentityCryptor.INSTANCE, true, payload4B, 2, 10),
        "identity encode (4B, offset=2, len=10)");
    expectThrows(
        IndexOutOfBoundsException.class,
        () -> L051_CryptoContractGuard.safeSliceTransform(IdentityCryptor.INSTANCE, false, payload4B, 2, 10),
        "identity decode (4B, offset=2, len=10)");
    expectThrows(
        IndexOutOfBoundsException.class,
        () -> L051_CryptoContractGuard.safeSliceTransform(IdentityCryptor.INSTANCE, true, payload4B, -1, 2),
        "negative offset");
    expectThrows(
        IndexOutOfBoundsException.class,
        () -> L051_CryptoContractGuard.safeSliceTransform(IdentityCryptor.INSTANCE, true, payload4B, 0, -1),
        "negative length");
    expectThrows(
        IndexOutOfBoundsException.class,
        () -> L051_CryptoContractGuard.safeSliceTransform(IdentityCryptor.INSTANCE, true, payload4B, Integer.MAX_VALUE, 2),
        "int overflow slice");
    expectThrows(
        NullPointerException.class,
        () -> L051_CryptoContractGuard.safeSliceTransform(null, true, payload4B, 0, 4),
        "null cryptor");
    expectThrows(
        NullPointerException.class,
        () -> L051_CryptoContractGuard.safeSliceTransform(IdentityCryptor.INSTANCE, true, null, 0, 0),
        "null payload");

    byte[] identitySlice =
        L051_CryptoContractGuard.safeSliceTransform(IdentityCryptor.INSTANCE, true, payload4B, 1, 2);
    check(
        Arrays.equals(identitySlice, new byte[] {0x22, 0x33}),
        "explicit IdentityCryptor valid slice must preserve bytes");
  }

  private static void testRequireCryptorAndRoundTripFuzz() {
    int handshakeKey = -118295816;
    SboxCryptor downlink = L051_CryptoContractGuard.requireServerDownlink(handshakeKey);
    SboxCryptor uplink = L051_CryptoContractGuard.requireClientUplink(handshakeKey);
    check(!downlink.isIdentity(), "downlink must not be identity");
    check(!uplink.isIdentity(), "uplink must not be identity");
    check(downlink.keyInit() == handshakeKey, "downlink keyInit mismatch");
    check(uplink.keyInit() == handshakeKey, "uplink keyInit mismatch");

    expectThrows(
        IllegalStateException.class,
        () ->
            L051_CryptoContractGuard.requireCryptor(
                () -> {
                  throw new RuntimeException("simulated missing sbox_encode.bin");
                },
                "fuzz-downlink"),
        "fail-closed on RuntimeException");
    expectThrows(
        IllegalStateException.class,
        () -> L051_CryptoContractGuard.requireCryptor(() -> null, "fuzz-null"),
        "fail-closed on null cryptor");

    Random rng = new Random(0x1051_CAFE_1234L);
    for (int i = 0; i < 128; i++) {
      int totalLen = rng.nextInt(128);
      byte[] frame = new byte[totalLen];
      rng.nextBytes(frame);
      int offset = totalLen == 0 ? 0 : rng.nextInt(totalLen + 1);
      int length = rng.nextInt(totalLen - offset + 1);

      byte[] cipher =
          L051_CryptoContractGuard.safeSliceTransform(downlink, true, frame, offset, length);
      byte[] plain =
          L051_CryptoContractGuard.safeSliceTransform(uplink, false, cipher, 0, cipher.length);
      byte[] expected = Arrays.copyOfRange(frame, offset, offset + length);
      check(Arrays.equals(plain, expected), "Sbox round-trip mismatch at iteration " + i);

      int badLength = (totalLen - offset) + 1 + rng.nextInt(16);
      expectThrows(
          IndexOutOfBoundsException.class,
          () ->
              L051_CryptoContractGuard.safeSliceTransform(
                  IdentityCryptor.INSTANCE, true, frame, offset, badLength),
          "fuzz out-of-bounds slice at iteration " + i);
    }
  }

  private static void injectCryptorField(Session session, String fieldName, ICryptor cryptor) {
    try {
      Field field = Session.class.getDeclaredField(fieldName);
      field.setAccessible(true);
      field.set(session, cryptor);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("Failed to inject Session." + fieldName, failure);
    }
  }

  private static void testAssertNonPlaintextSession() {
    Session plaintextSession = new Session("l051-plaintext-prehandshake", null, Stage.GAME);
    check(!plaintextSession.cryptEnabled(), "fresh session should start unencrypted");
    L051_CryptoContractGuard.assertNonPlaintextSession(plaintextSession);
    checks++;

    Session validEncrypted = new Session("l051-valid-encrypted", null, Stage.GAME);
    validEncrypted.enableCrypt(-118295816, -118295816);
    check(validEncrypted.cryptEnabled(), "enableCrypt must enable crypt");
    L051_CryptoContractGuard.assertNonPlaintextSession(validEncrypted);
    checks++;

    Session pseudoNoChannel = new Session("l051-pseudo-no-channel", null, Stage.GAME);
    pseudoNoChannel.enableCrypt(-118295816, -118295816);
    injectCryptorField(pseudoNoChannel, "enc", IdentityCryptor.INSTANCE);
    expectThrows(
        IllegalStateException.class,
        () -> L051_CryptoContractGuard.assertNonPlaintextSession(pseudoNoChannel),
        "reject pseudo-encrypted session without channel");

    verifyPseudoEncryptedClosesChannel("enc", IdentityCryptor.INSTANCE, "l051-close-enc-identity");
    verifyPseudoEncryptedClosesChannel("dec", IdentityCryptor.INSTANCE, "l051-close-dec-identity");
    verifyPseudoEncryptedClosesChannel("enc", new FakeNonSboxCryptor(), "l051-close-enc-fake");
  }

  private static void verifyPseudoEncryptedClosesChannel(
      String fieldName, ICryptor badCryptor, String addrName) {
    var worker = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var accepting = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var addr = new LocalAddress(addrName);
    Channel listener = null;
    Channel ch = null;
    try {
      listener =
          new ServerBootstrap()
              .group(accepting)
              .channel(LocalServerChannel.class)
              .childHandler(
                  new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel child) {
                      child.pipeline().addLast(new ChannelInboundHandlerAdapter());
                    }
                  })
              .bind(addr)
              .syncUninterruptibly()
              .channel();
      ch =
          new Bootstrap()
              .group(worker)
              .channel(LocalChannel.class)
              .handler(new ChannelInboundHandlerAdapter())
              .connect(addr)
              .syncUninterruptibly()
              .channel();

      Session session = new Session(addrName, ch, Stage.GAME);
      session.enableCrypt(-118295816, -118295816);
      injectCryptorField(session, fieldName, badCryptor);
      check(ch.isOpen(), addrName + ": channel must be open before guard check");

      expectThrows(
          IllegalStateException.class,
          () -> L051_CryptoContractGuard.assertNonPlaintextSession(session),
          addrName + ": guard must reject pseudo-encrypted session");

      ch.closeFuture().awaitUninterruptibly(2, TimeUnit.SECONDS);
      check(!ch.isOpen(), addrName + ": guard must force-close channel on pseudo-encrypted session");
    } finally {
      if (ch != null && ch.isOpen()) {
        ch.close().syncUninterruptibly();
      }
      if (listener != null) {
        listener.close().syncUninterruptibly();
      }
      worker.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      accepting.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static final class FakeNonSboxCryptor implements ICryptor {
    @Override
    public String name() {
      return "fake-non-sbox";
    }

    @Override
    public byte[] encode(byte[] payload, int offset, int length) {
      return Arrays.copyOfRange(payload, offset, offset + length);
    }

    @Override
    public byte[] decode(byte[] payload, int offset, int length) {
      return Arrays.copyOfRange(payload, offset, offset + length);
    }

    @Override
    public ICryptor fresh() {
      return new FakeNonSboxCryptor();
    }
  }

  public static void main(String[] args) {
    testSafeTableCopiesIsolateStaticTables();
    testSafeSliceTransformBlocksZeroPad();
    testRequireCryptorAndRoundTripFuzz();
    testAssertNonPlaintextSession();
    System.out.println("CryptoFrameFuzzTest: " + checks + " checks passed");
  }
}
