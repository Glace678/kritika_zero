// 【模块职责】验证 SboxCryptor 静态置换表对外防御性拷贝、256 行双射性与加载自校验。
// 【上游入口与下游输出】独立测试入口校验 SboxCryptor 与 SboxCryptorGenerator 契约。
// 【线程模型与不变量】单线程隔离合成测试；通过自定义 ClassLoader 隔离退化资源，不污染主类加载器。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更置换表加载逻辑后运行本测试与 Phase4TransportRegression。
package org.jfzr.zenith;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.crypto.SboxCryptorGenerator;

public final class L045SboxTableIntegrityTest {
  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static byte[] syntheticPayload(int length) {
    byte[] payload = new byte[length];
    for (int i = 0; i < length; i++) {
      payload[i] = (byte) ((i * 37 + 13) & 0xFF);
    }
    return payload;
  }

  private static void verifyDefensiveCopyIsolation() {
    byte[] plaintext = syntheticPayload(512);
    SboxCryptor existingEnc = SboxCryptor.forServerDownlink(0x13572468);
    SboxCryptor existingDec = SboxCryptor.forClientUplink(0x13572468);
    byte[] baselineCipher = SboxCryptor.forServerDownlink(0x13572468).encode(plaintext, 0, plaintext.length);

    byte[] exposedEncode = SboxCryptor.encodeTable();
    byte[] exposedDecode = SboxCryptor.decodeTable();
    Arrays.fill(exposedEncode, (byte) 0);
    Arrays.fill(exposedDecode, (byte) 0);

    require(
        Arrays.equals(SboxCryptor.encodeTable(), SboxCryptorGenerator.generateEncodeTable()),
        "mutating encodeTable() return value polluted internal encode table");
    require(
        Arrays.equals(SboxCryptor.decodeTable(), SboxCryptorGenerator.generateDecodeTable()),
        "mutating decodeTable() return value polluted internal decode table");

    byte[] existingOut = existingEnc.encode(plaintext, 0, plaintext.length);
    require(
        Arrays.equals(existingOut, baselineCipher),
        "existing SboxCryptor encode output changed after external table mutation");
    require(
        Arrays.equals(existingDec.decode(existingOut, 0, existingOut.length), plaintext),
        "existing SboxCryptor decode output changed after external table mutation");

    byte[] freshOut = existingEnc.fresh().encode(plaintext, 0, plaintext.length);
    require(
        Arrays.equals(freshOut, baselineCipher),
        "fresh() SboxCryptor output changed after external table mutation");

    SboxCryptor newEnc = SboxCryptor.forServerDownlink(0x13572468);
    SboxCryptor newDec = SboxCryptor.forClientUplink(0x13572468);
    byte[] newOut = newEnc.encode(plaintext, 0, plaintext.length);
    require(
        Arrays.equals(newOut, baselineCipher),
        "new SboxCryptor encode output changed after external table mutation");
    require(
        Arrays.equals(newDec.decode(newOut, 0, newOut.length), plaintext),
        "new SboxCryptor decode output changed after external table mutation");
  }

  private static void verifyBijectionAndOriginalVector() {
    SboxCryptorGenerator.verify();
    byte[] encTable = SboxCryptor.encodeTable();
    byte[] decTable = SboxCryptor.decodeTable();
    byte[] expectedEnc = SboxCryptorGenerator.generateEncodeTable();
    byte[] expectedDec = SboxCryptorGenerator.generateDecodeTable();

    require(Arrays.equals(encTable, expectedEnc), "encodeTable differs from original formula");
    require(Arrays.equals(decTable, expectedDec), "decodeTable differs from original formula");

    for (int row = 0; row < 256; row++) {
      boolean[] seenEnc = new boolean[256];
      boolean[] seenDec = new boolean[256];
      int base = row * 256;
      for (int col = 0; col < 256; col++) {
        int e = encTable[base + col] & 0xFF;
        int d = decTable[base + col] & 0xFF;
        require(!seenEnc[e], "encode row " + row + " is not bijective at value " + e);
        require(!seenDec[d], "decode row " + row + " is not bijective at value " + d);
        seenEnc[e] = true;
        seenDec[d] = true;
        require((decTable[base + e] & 0xFF) == col, "decode(encode(x)) != x at row " + row);
        require((encTable[base + d] & 0xFF) == col, "encode(decode(x)) != x at row " + row);
      }
    }

    int keyInit = 0x20260417;
    byte[] plaintext = syntheticPayload(300);
    byte[] expectedCipher = new byte[plaintext.length];
    for (int i = 0; i < plaintext.length; i++) {
      int row = SboxCryptor.rowOf(keyInit + i);
      expectedCipher[i] = expectedEnc[(row << 8) | (plaintext[i] & 0xFF)];
    }

    byte[] actualCipher = SboxCryptor.forServerDownlink(keyInit).encode(plaintext, 0, plaintext.length);
    require(Arrays.equals(actualCipher, expectedCipher), "ciphertext vector mismatch with original formula");
    byte[] roundTrip = SboxCryptor.forClientUplink(keyInit).decode(actualCipher, 0, actualCipher.length);
    require(Arrays.equals(roundTrip, plaintext), "round-trip plaintext mismatch");
  }

  private static void verifyIsolatedLoaderRejectsInvalidTable(
      String methodName, String resourceName, byte[] fakeBytes, String caseLabel) throws Exception {
    IsolatedSboxClassLoader loader = new IsolatedSboxClassLoader(resourceName, fakeBytes);
    Class<?> isolatedCryptor = loader.loadClass("org.jfzr.crypto.SboxCryptor");
    Method factory = isolatedCryptor.getMethod(methodName, int.class);
    try {
      factory.invoke(null, 0);
      throw new AssertionError("expected IllegalStateException for " + caseLabel);
    } catch (InvocationTargetException wrapped) {
      Throwable cause = wrapped.getCause();
      require(
          cause instanceof IllegalStateException,
          "expected IllegalStateException for " + caseLabel + ", got: " + cause);
    }
  }

  private static final class IsolatedSboxClassLoader extends ClassLoader {
    private final String overriddenResource;
    private final byte[] overriddenBytes;

    private IsolatedSboxClassLoader(String overriddenResource, byte[] overriddenBytes) {
      super(L045SboxTableIntegrityTest.class.getClassLoader());
      this.overriddenResource = overriddenResource;
      this.overriddenBytes = overriddenBytes;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if ("org.jfzr.crypto.SboxCryptor".equals(name)
          || "org.jfzr.crypto.SboxCryptorGenerator".equals(name)) {
        Class<?> loaded = findLoadedClass(name);
        if (loaded == null) {
          loaded = defineFromParentBytes(name);
        }
        if (resolve) {
          resolveClass(loaded);
        }
        return loaded;
      }
      return super.loadClass(name, resolve);
    }

    private Class<?> defineFromParentBytes(String name) throws ClassNotFoundException {
      String path = name.replace('.', '/') + ".class";
      try (InputStream in = getParent().getResourceAsStream(path)) {
        if (in == null) {
          throw new ClassNotFoundException(name);
        }
        byte[] bytes = in.readAllBytes();
        return defineClass(name, bytes, 0, bytes.length);
      } catch (IOException error) {
        throw new ClassNotFoundException(name, error);
      }
    }

    @Override
    public InputStream getResourceAsStream(String name) {
      if (overriddenResource.equals(name)) {
        return new ByteArrayInputStream(overriddenBytes);
      }
      return super.getResourceAsStream(name);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyDefensiveCopyIsolation();
    verifyBijectionAndOriginalVector();

    byte[] allZero = new byte[SboxCryptor.TABLE_SIZE];
    verifyIsolatedLoaderRejectsInvalidTable(
        "forServerDownlink", "sbox_encode.bin", allZero, "all-zero encode table");
    verifyIsolatedLoaderRejectsInvalidTable(
        "forClientUplink", "sbox_decode.bin", allZero, "all-zero decode table");

    byte[] nonBijective = SboxCryptorGenerator.generateEncodeTable();
    nonBijective[1] = nonBijective[0];
    verifyIsolatedLoaderRejectsInvalidTable(
        "forServerDownlink", "sbox_encode.bin", nonBijective, "non-bijective encode table");

    byte[] wrongFormula = SboxCryptorGenerator.generateDecodeTable();
    verifyIsolatedLoaderRejectsInvalidTable(
        "forServerDownlink", "sbox_encode.bin", wrongFormula, "formula-mismatched encode table");

    System.out.println("L045SboxTableIntegrityTest OK");
  }
}
