// 【模块职责】验证 CryptorFactory 的 fail-closed 行为与正常 S-box 协议帧加解密往返。
// 【上游入口与下游输出】独立回归测试入口，覆盖异常注入、非法返回值、资源缺失隔离与正常帧往返。
// 【线程模型与不变量】单线程隔离夹具，使用自定义类加载器隔离缺失资源测试，不污染全局 S-box 缓存。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类 main 方法验证全部断言。
package org.jfzr.crypto;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.util.Arrays;
import java.util.function.IntFunction;

public final class CryptorFactoryFailClosedRegression {
  private static final int TEST_KEY = 0xF8F2F2F8;

  private CryptorFactoryFailClosedRegression() {}

  public static void main(String[] args) throws Exception {
    assertSupplierExceptionFailsClosed();
    assertInvalidSupplierReturnFailsClosed();
    assertMissingSboxResourceFailsClosed();
    assertNormalProtocolFrameRoundTrip();
    System.out.println("PASS: CryptorFactoryFailClosedRegression");
  }

  private static void assertSupplierExceptionFailsClosed() {
    IllegalStateException missingTable =
        new IllegalStateException("simulated missing /sbox_decode.bin");
    RuntimeException corruptedTable = new RuntimeException("simulated corrupted sbox");

    assertThrowsWithCause(
        "clientUplink/IllegalStateException",
        () -> CryptorFactory.clientUplink(TEST_KEY, k -> { throw missingTable; }),
        missingTable);
    assertThrowsWithCause(
        "serverDownlink/IllegalStateException",
        () -> CryptorFactory.serverDownlink(TEST_KEY, k -> { throw missingTable; }),
        missingTable);
    assertThrowsWithCause(
        "clientUplink/RuntimeException",
        () -> CryptorFactory.clientUplink(TEST_KEY, k -> { throw corruptedTable; }),
        corruptedTable);
    assertThrowsWithCause(
        "serverDownlink/RuntimeException",
        () -> CryptorFactory.serverDownlink(TEST_KEY, k -> { throw corruptedTable; }),
        corruptedTable);
  }

  private static void assertInvalidSupplierReturnFailsClosed() {
    IntFunction<ICryptor> nullSupplier = k -> null;
    IntFunction<ICryptor> identitySupplier = k -> IdentityCryptor.INSTANCE;

    assertThrowsIllegalState(
        "clientUplink/null", () -> CryptorFactory.clientUplink(TEST_KEY, nullSupplier));
    assertThrowsIllegalState(
        "serverDownlink/null", () -> CryptorFactory.serverDownlink(TEST_KEY, nullSupplier));
    assertThrowsIllegalState(
        "clientUplink/identity", () -> CryptorFactory.clientUplink(TEST_KEY, identitySupplier));
    assertThrowsIllegalState(
        "serverDownlink/identity", () -> CryptorFactory.serverDownlink(TEST_KEY, identitySupplier));
  }

  private static void assertMissingSboxResourceFailsClosed() throws Exception {
    MissingSboxClassLoader loader =
        new MissingSboxClassLoader(CryptorFactory.class.getClassLoader());
    Class<?> isolatedFactory = loader.loadClass("org.jfzr.crypto.CryptorFactory");
    if (isolatedFactory == CryptorFactory.class) {
      throw new AssertionError("expected isolated CryptorFactory class space");
    }

    assertIsolatedMethodFails(isolatedFactory, "clientUplink", "/sbox_decode.bin");
    assertIsolatedMethodFails(isolatedFactory, "serverDownlink", "/sbox_encode.bin");
  }

  private static void assertIsolatedMethodFails(
      Class<?> isolatedFactory, String methodName, String expectedResource) throws Exception {
    Method method = isolatedFactory.getMethod(methodName, int.class);
    try {
      Object returned = method.invoke(null, TEST_KEY);
      throw new AssertionError(
          methodName + " should fail closed when " + expectedResource + " is missing, got: " + returned);
    } catch (InvocationTargetException wrapped) {
      Throwable cause = wrapped.getCause();
      if (!(cause instanceof IllegalStateException)) {
        throw new AssertionError(
            methodName + " expected IllegalStateException, got: " + cause, cause);
      }
      if (!containsMessage(cause, expectedResource)) {
        throw new AssertionError(
            methodName + " exception chain missing resource detail " + expectedResource + ": " + cause,
            cause);
      }
    }
  }

  private static void assertNormalProtocolFrameRoundTrip() {
    ICryptor downlink = CryptorFactory.serverDownlink(TEST_KEY);
    ICryptor uplink = CryptorFactory.clientUplink(TEST_KEY);
    if (downlink == null || downlink.isIdentity()) {
      throw new AssertionError("serverDownlink must return a non-identity cryptor");
    }
    if (uplink == null || uplink.isIdentity()) {
      throw new AssertionError("clientUplink must return a non-identity cryptor");
    }

    byte[] original = new byte[68];
    original[0] = 0x44;
    original[1] = 0x00;
    original[2] = 0x12;
    original[3] = 0x34;
    for (int i = 4; i < original.length; i++) {
      original[i] = (byte) ((i * 31 + 7) & 0xFF);
    }

    byte[] frame = original.clone();
    downlink.encodeInPlace(frame, 4, frame.length - 4);
    for (int i = 0; i < 4; i++) {
      if (frame[i] != original[i]) {
        throw new AssertionError("4-byte frame header modified at index " + i);
      }
    }
    if (Arrays.equals(frame, original)) {
      throw new AssertionError("encrypted payload must differ from plaintext");
    }

    uplink.decodeInPlace(frame, 4, frame.length - 4);
    if (!Arrays.equals(frame, original)) {
      throw new AssertionError("decoded frame does not match original bytes");
    }
  }

  private static void assertThrowsWithCause(
      String label, Runnable action, Throwable expectedCause) {
    try {
      action.run();
      throw new AssertionError(label + " must throw IllegalStateException");
    } catch (IllegalStateException actual) {
      if (!containsCause(actual, expectedCause)) {
        throw new AssertionError(label + " lost expected cause: " + expectedCause, actual);
      }
    }
  }

  private static void assertThrowsIllegalState(String label, Runnable action) {
    try {
      action.run();
      throw new AssertionError(label + " must throw IllegalStateException");
    } catch (IllegalStateException expected) {
      // Expected fail-closed behavior.
    }
  }

  private static boolean containsCause(Throwable root, Throwable target) {
    for (Throwable current = root; current != null; current = current.getCause()) {
      if (current == target) {
        return true;
      }
    }
    return false;
  }

  private static boolean containsMessage(Throwable root, String token) {
    for (Throwable current = root; current != null; current = current.getCause()) {
      String message = current.getMessage();
      if (message != null && message.contains(token)) {
        return true;
      }
    }
    return false;
  }

  private static final class MissingSboxClassLoader extends ClassLoader {
    private final ClassLoader delegate;

    private MissingSboxClassLoader(ClassLoader delegate) {
      super(delegate);
      this.delegate = delegate;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (!name.startsWith("org.jfzr.crypto.")) {
        return super.loadClass(name, resolve);
      }
      Class<?> loaded = findLoadedClass(name);
      if (loaded == null) {
        loaded = defineIsolatedClass(name);
      }
      if (resolve) {
        resolveClass(loaded);
      }
      return loaded;
    }

    private Class<?> defineIsolatedClass(String name) throws ClassNotFoundException {
      String resource = name.replace('.', '/') + ".class";
      try (InputStream in = delegate.getResourceAsStream(resource)) {
        if (in == null) {
          throw new ClassNotFoundException(name);
        }
        byte[] bytes = in.readAllBytes();
        return defineClass(name, bytes, 0, bytes.length);
      } catch (IOException failure) {
        throw new ClassNotFoundException(name, failure);
      }
    }

    @Override
    public URL getResource(String name) {
      if (isBlockedSbox(name)) {
        return null;
      }
      return super.getResource(name);
    }

    @Override
    public InputStream getResourceAsStream(String name) {
      if (isBlockedSbox(name)) {
        return null;
      }
      return super.getResourceAsStream(name);
    }

    private static boolean isBlockedSbox(String name) {
      if (name == null) {
        return false;
      }
      String normalized = name.startsWith("/") ? name.substring(1) : name;
      return "sbox_encode.bin".equals(normalized) || "sbox_decode.bin".equals(normalized);
    }
  }
}
