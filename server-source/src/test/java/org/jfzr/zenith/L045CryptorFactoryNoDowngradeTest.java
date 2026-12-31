// 【模块职责】验证 CryptorFactory 缺失 S-box 资源时严格失败阻断且不降级为明文。
// 【上游入口与下游输出】隔离类加载器与正常 classpath 分别调用 CryptorFactory 上下行工厂并断言结果。
// 【线程模型与不变量】单线程自包含回归测试，不读写外部数据库、网络或持久化资产。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 CryptorFactory 或 SboxCryptor 加载逻辑后需重新运行本测试。
package org.jfzr.zenith;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.security.CodeSource;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.crypto.SboxCryptor;

/** 隔离类加载器回归：验证 CryptorFactory 在缺表时抛出 IllegalStateException，正常时往返一致。 */
public final class L045CryptorFactoryNoDowngradeTest {
  private static final int[] TEST_KEYS = {-118295816, 0, 42, 67890};
  private static final int[] TEST_LENGTHS = {0, 1, 32, 255, 256, 257, 517, 4096};

  private L045CryptorFactoryNoDowngradeTest() {}

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static boolean isHiddenSboxResource(String name) {
    if (name == null) {
      return false;
    }
    String normalized = name.startsWith("/") ? name.substring(1) : name;
    return "sbox_encode.bin".equals(normalized) || "sbox_decode.bin".equals(normalized);
  }

  /** 子优先隔离类加载器：重新加载 org.jfzr.crypto.* 并隐藏 S-box 二进制资源。 */
  private static final class MissingSboxClassLoader extends URLClassLoader {
    MissingSboxClassLoader(URL codeLocation, ClassLoader parent) {
      super(new URL[] {codeLocation}, parent);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (!name.startsWith("org.jfzr.crypto.")) {
        return super.loadClass(name, resolve);
      }
      synchronized (getClassLoadingLock(name)) {
        Class<?> loaded = findLoadedClass(name);
        if (loaded == null) {
          loaded = findClass(name);
        }
        if (resolve) {
          resolveClass(loaded);
        }
        return loaded;
      }
    }

    @Override
    public URL getResource(String name) {
      if (isHiddenSboxResource(name)) {
        return null;
      }
      return super.getResource(name);
    }

    @Override
    public InputStream getResourceAsStream(String name) {
      if (isHiddenSboxResource(name)) {
        return null;
      }
      return super.getResourceAsStream(name);
    }

    @Override
    public URL findResource(String name) {
      if (isHiddenSboxResource(name)) {
        return null;
      }
      return super.findResource(name);
    }

    @Override
    public Enumeration<URL> findResources(String name) throws IOException {
      if (isHiddenSboxResource(name)) {
        return Collections.emptyEnumeration();
      }
      return super.findResources(name);
    }
  }

  private static void assertMissingSboxThrows(Class<?> isolatedFactory, String methodName, int key)
      throws Exception {
    Method factoryMethod = isolatedFactory.getMethod(methodName, int.class);
    try {
      Object returned = factoryMethod.invoke(null, key);
      boolean identity = false;
      if (returned != null) {
        Method isIdentityMethod = returned.getClass().getMethod("isIdentity");
        identity = Boolean.TRUE.equals(isIdentityMethod.invoke(returned));
      }
      throw new AssertionError(
          methodName
              + "("
              + key
              + ") 在缺失 S-box 时未抛出 IllegalStateException，反而返回了实例: "
              + returned
              + " (isIdentity="
              + identity
              + ")");
    } catch (InvocationTargetException invocationError) {
      Throwable cause = invocationError.getCause();
      require(
          cause instanceof IllegalStateException,
          methodName + " 预期抛出 IllegalStateException，实际抛出: " + cause);
      require(
          cause.getMessage() != null && !cause.getMessage().isBlank(),
          methodName + " 抛出的 IllegalStateException 缺少错误消息");
    }
  }

  private static void verifyFailClosedWhenSboxMissing() throws Exception {
    CodeSource codeSource = CryptorFactory.class.getProtectionDomain().getCodeSource();
    require(codeSource != null && codeSource.getLocation() != null, "无法定位 CryptorFactory 代码源");
    URL location = codeSource.getLocation();

    try (MissingSboxClassLoader isolatedLoader =
        new MissingSboxClassLoader(location, L045CryptorFactoryNoDowngradeTest.class.getClassLoader())) {
      Class<?> isolatedFactory = isolatedLoader.loadClass("org.jfzr.crypto.CryptorFactory");
      require(
          isolatedFactory.getClassLoader() == isolatedLoader,
          "隔离类加载器未独立加载 CryptorFactory");

      for (int key : TEST_KEYS) {
        assertMissingSboxThrows(isolatedFactory, "clientUplink", key);
        assertMissingSboxThrows(isolatedFactory, "serverDownlink", key);
      }
    }
    System.out.println("L045_MISSING_SBOX_FAIL_CLOSED=OK");
  }

  private static byte[] syntheticPayload(int length, int seed) {
    byte[] payload = new byte[length];
    for (int i = 0; i < length; i++) {
      payload[i] = (byte) ((i * 31 + seed * 17 + 7) & 0xFF);
    }
    return payload;
  }

  private static void verifyNormalRoundTrip() {
    for (int key : TEST_KEYS) {
      ICryptor downlink = CryptorFactory.serverDownlink(key);
      ICryptor uplink = CryptorFactory.clientUplink(key);
      require(downlink instanceof SboxCryptor, "serverDownlink 应返回 SboxCryptor");
      require(uplink instanceof SboxCryptor, "clientUplink 应返回 SboxCryptor");
      require(!downlink.isIdentity(), "serverDownlink 不得返回 isIdentity()==true");
      require(!uplink.isIdentity(), "clientUplink 不得返回 isIdentity()==true");

      for (int length : TEST_LENGTHS) {
        byte[] plain = syntheticPayload(length, key);
        byte[] cipher = downlink.encode(plain, 0, plain.length);
        if (length > 0) {
          require(!Arrays.equals(plain, cipher), "密文不应与明文完全一致，length=" + length);
        }
        byte[] restored = uplink.decode(cipher, 0, cipher.length);
        require(Arrays.equals(plain, restored), "encode/decode 往返不一致，length=" + length);

        byte[] inPlace = plain.clone();
        downlink.encodeInPlace(inPlace, 0, inPlace.length);
        if (length > 0) {
          require(!Arrays.equals(plain, inPlace), "原地加密后密文不应与明文一致，length=" + length);
        }
        uplink.decodeInPlace(inPlace, 0, inPlace.length);
        require(Arrays.equals(plain, inPlace), "encodeInPlace/decodeInPlace 往返不一致，length=" + length);
      }
    }
    System.out.println("L045_NORMAL_SBOX_ROUNDTRIP=OK");
  }

  public static void main(String[] args) throws Exception {
    verifyFailClosedWhenSboxMissing();
    verifyNormalRoundTrip();
    System.out.println("L045CryptorFactoryNoDowngradeTest PASSED");
  }
}
