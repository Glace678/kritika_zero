// 【模块职责】验证 ScenePhysicsFactory 前置部署目录安全校验与 PracticeSceneBackend 装配失败回收。
// 【上游入口与下游输出】直接调用工厂与后端装配入口，断言拒绝非法路径并在构造异常时关闭物理提供者。
// 【线程模型与不变量】单线程独立测试，仅操作临时目录并在结束时清理系统属性与临时文件。
// 【安全修改指南】运行方式：编译后执行 org.jfzr.zenith.L041FactoryPathValidationTest。
package org.jfzr.zenith;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.jfzr.physics.authored.PracticeSceneBackend;
import org.jfzr.physics.authored.ScenePhysics;
import org.jfzr.physics.authored.ScenePhysicsFactory;

public final class L041FactoryPathValidationTest {
  private static final String ACTIVE_PROP = "jfzr.p14.authoredPracticeScene";
  private static final String DEPLOYMENT_PROP = "jfzr.p14.authoredPracticeDeployment";
  private static int assertions;

  private static void check(boolean valid, String label) {
    assertions++;
    if (!valid) {
      throw new AssertionError(label);
    }
  }

  private static void expectIllegalArgument(Path candidate, String label) throws IOException {
    try {
      ScenePhysicsFactory.open(true, candidate);
      throw new AssertionError("Expected IllegalArgumentException for " + label);
    } catch (IllegalArgumentException expected) {
      check(expected.getMessage() != null && !expected.getMessage().isBlank(), label + " message");
    }
  }

  private static void testDisabledShortCircuit(Path tempRoot, Path regularFile, Path symlinkDir)
      throws IOException {
    check(ScenePhysicsFactory.open(false, null) == null, "disabled null path");
    check(ScenePhysicsFactory.open(false, Path.of("relative/path")) == null, "disabled relative");
    check(
        ScenePhysicsFactory.open(false, tempRoot.resolve("missing")) == null,
        "disabled missing path");
    check(ScenePhysicsFactory.open(false, regularFile) == null, "disabled regular file");
    check(ScenePhysicsFactory.open(false, symlinkDir) == null, "disabled symlink dir");
  }

  private static void testInvalidPathsRejectedBeforeReflection(
      Path tempRoot, Path realDir, Path regularFile, Path symlinkDir, Path childViaSymlinkParent)
      throws IOException {
    expectIllegalArgument(null, "null deployment directory");
    expectIllegalArgument(Path.of("relative/deployment"), "relative path");
    expectIllegalArgument(realDir.resolve("..").resolve(realDir.getFileName()), "non-normalized path");
    expectIllegalArgument(tempRoot.resolve("does-not-exist"), "non-existent path");
    expectIllegalArgument(regularFile, "regular file path");
    expectIllegalArgument(symlinkDir, "symbolic link directory");
    expectIllegalArgument(childViaSymlinkParent, "parent symbolic link traversal");
  }

  private static void testValidRealDirectoryReachesProviderLookup(Path realDir) {
    try {
      ScenePhysicsFactory.open(true, realDir);
      throw new AssertionError("Expected IOException when optional provider is absent");
    } catch (IOException expected) {
      check(
          expected.getCause() instanceof ClassNotFoundException,
          "valid real directory should reach Class.forName provider lookup");
    }
  }

  private static void testConfiguredRejectsInvalidPaths(Path symlinkDir, Path regularFile) {
    String prevActive = System.getProperty(ACTIVE_PROP);
    String prevDeployment = System.getProperty(DEPLOYMENT_PROP);
    try {
      System.setProperty(ACTIVE_PROP, "true");
      System.setProperty(DEPLOYMENT_PROP, symlinkDir.toString());
      check(PracticeSceneBackend.configured(true) == null, "configured rejects symlink dir");

      System.setProperty(DEPLOYMENT_PROP, regularFile.toString());
      check(PracticeSceneBackend.configured(true) == null, "configured rejects regular file");

      System.setProperty(DEPLOYMENT_PROP, "relative/deployment");
      check(PracticeSceneBackend.configured(true) == null, "configured rejects relative path");
    } finally {
      restoreProperty(ACTIVE_PROP, prevActive);
      restoreProperty(DEPLOYMENT_PROP, prevDeployment);
    }
  }

  private static void testBackendAssemblyClosesProviderOnFailure() throws Exception {
    Method assemble =
        PracticeSceneBackend.class.getDeclaredMethod("assemble", ScenePhysics.class, Function.class);
    assemble.setAccessible(true);

    AtomicInteger closeCount = new AtomicInteger();
    ScenePhysics tracker = stubProvider(closeCount, null);
    Function<ScenePhysics, PracticeSceneBackend> failingRuntime =
        p -> {
          throw new IllegalStateException("simulated constructor failure");
        };
    Throwable caughtRuntime = invokeExpectingFailure(assemble, tracker, failingRuntime);
    check(caughtRuntime instanceof IllegalStateException, "runtime failure rethrown");
    check(closeCount.get() == 1, "provider closed once on RuntimeException");

    AtomicInteger closeCountSuppressed = new AtomicInteger();
    IllegalStateException closeError = new IllegalStateException("simulated close failure");
    ScenePhysics failingCloseTracker = stubProvider(closeCountSuppressed, closeError);
    Throwable caughtSuppressed =
        invokeExpectingFailure(assemble, failingCloseTracker, failingRuntime);
    check(caughtSuppressed instanceof IllegalStateException, "primary failure preserved");
    check(closeCountSuppressed.get() == 1, "provider close attempted once");
    check(
        caughtSuppressed.getSuppressed().length == 1
            && caughtSuppressed.getSuppressed()[0] == closeError,
        "close failure attached as suppressed");

    AtomicInteger closeCountError = new AtomicInteger();
    ScenePhysics errorTracker = stubProvider(closeCountError, null);
    Function<ScenePhysics, PracticeSceneBackend> failingError =
        p -> {
          throw new AssertionError("simulated fatal error");
        };
    Throwable caughtError = invokeExpectingFailure(assemble, errorTracker, failingError);
    check(caughtError instanceof AssertionError, "Error failure rethrown");
    check(closeCountError.get() == 1, "provider closed once on Error");
  }

  private static Throwable invokeExpectingFailure(
      Method assemble,
      ScenePhysics provider,
      Function<ScenePhysics, PracticeSceneBackend> constructor)
      throws IllegalAccessException {
    try {
      assemble.invoke(null, provider, constructor);
      throw new AssertionError("Expected assemble to throw");
    } catch (InvocationTargetException wrapped) {
      return wrapped.getCause();
    }
  }

  private static ScenePhysics stubProvider(AtomicInteger closeCount, RuntimeException closeError) {
    return new ScenePhysics() {
      @Override
      public Outcome evaluate(Geometry geometry, List<Joint> joints, List<Control> controls) {
        return new Outcome(List.of(), List.of());
      }

      @Override
      public void close() {
        closeCount.incrementAndGet();
        if (closeError != null) {
          throw closeError;
        }
      }
    };
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    try (var walk = Files.walk(root)) {
      for (Path entry : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(entry);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("l041-physics-factory-test-").toRealPath();
    try {
      Path realDir = Files.createDirectory(tempRoot.resolve("real-dir"));
      Path childDir = Files.createDirectory(realDir.resolve("nested"));
      Path regularFile = Files.writeString(tempRoot.resolve("plain.txt"), "not a dir");
      Path symlinkDir = Files.createSymbolicLink(tempRoot.resolve("symlink-dir"), realDir);
      Path childViaSymlinkParent = symlinkDir.resolve(childDir.getFileName());

      testDisabledShortCircuit(tempRoot, regularFile, symlinkDir);
      testInvalidPathsRejectedBeforeReflection(
          tempRoot, realDir, regularFile, symlinkDir, childViaSymlinkParent);
      testValidRealDirectoryReachesProviderLookup(realDir);
      testConfiguredRejectsInvalidPaths(symlinkDir, regularFile);
      testBackendAssemblyClosesProviderOnFailure();
      System.out.println("L041FactoryPathValidationTest PASS assertions=" + assertions);
    } finally {
      deleteTree(tempRoot);
    }
  }
}
