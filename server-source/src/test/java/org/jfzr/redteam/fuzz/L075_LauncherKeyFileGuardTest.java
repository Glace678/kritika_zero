// 【职责】验证 L075_LauncherKeyFileGuard 安全密钥读取胶囊的全部正反例与边界条件。
// 【上下游】直接测试 org.jfzr.redteam.guards.L075_LauncherKeyFileGuard，覆盖符号链接、有界读取、POSIX 权限与控制字符校验。
// 【线程/不变量】单进程独立执行，零外部网络与数据库依赖；所有临时文件均在 /tmp 临时目录创建并在 finally 中彻底清理。
// 【验证入口】javac --release 21 -encoding UTF-8 -Xlint:all -Werror 编译后通过 java -ea 运行 main。
package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.Set;
import java.util.stream.Stream;
import org.jfzr.redteam.guards.L075_LauncherKeyFileGuard;

public final class L075_LauncherKeyFileGuardTest {
  private static final String VALID_KEY = "k0123456789abcdef0123456789abcdef0123456789";
  private static final Set<PosixFilePermission> PERM_0600 =
      PosixFilePermissions.fromString("rw-------");
  private static final Set<PosixFilePermission> PERM_0400 =
      PosixFilePermissions.fromString("r--------");
  private static final Set<PosixFilePermission> PERM_0644 =
      PosixFilePermissions.fromString("rw-r--r--");
  private static final Set<PosixFilePermission> PERM_0640 =
      PosixFilePermissions.fromString("rw-r-----");
  private static final Set<PosixFilePermission> PERM_0604 =
      PosixFilePermissions.fromString("rw----r--");

  private static int assertions;

  private L075_LauncherKeyFileGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("l075-launcher-key-guard-");
    try {
      testValidOwnerOnlyKeys(tempRoot);
      testExactMaxSizeBoundary(tempRoot);
      testSymlinkToProcVersionRejected(tempRoot);
      testParentDirectorySymlinkRejected(tempRoot);
      testNonRegularAndMissingTargetsRejected(tempRoot);
      testOversizedFileRejected(tempRoot);
      testPosixGroupAndOtherPermissionsRejected(tempRoot);
      testControlCharactersAndMultilineRejected(tempRoot);
      testShortKeyAndNullPathRejected(tempRoot);
    } finally {
      deleteRecursively(tempRoot);
    }
    System.out.println("L075_LauncherKeyFileGuardTest PASS: assertions=" + assertions);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
    assertions++;
  }

  private static void expectIOException(ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (IOException expected) {
      assertions++;
      return;
    } catch (Throwable unexpected) {
      throw new AssertionError("期望抛出 IOException（" + message + "），实际抛出: " + unexpected, unexpected);
    }
    throw new AssertionError("期望抛出 IOException 但未抛出: " + message);
  }

  private static void testValidOwnerOnlyKeys(Path tempRoot) throws Exception {
    Path key0600 = writeKeyFile(tempRoot.resolve("valid_0600.key"), VALID_KEY + "\n", PERM_0600);
    String read0600 = L075_LauncherKeyFileGuard.readBoundedSecretFile(key0600);
    check(VALID_KEY.equals(read0600), "0600 合法单行密钥（带尾部 LF）应正常读取");

    Path keyCrlf = writeKeyFile(tempRoot.resolve("valid_crlf.key"), VALID_KEY + "\r\n", PERM_0600);
    String readCrlf = L075_LauncherKeyFileGuard.readBoundedSecretFile(keyCrlf);
    check(VALID_KEY.equals(readCrlf), "0600 合法单行密钥（带尾部 CRLF）应正常读取");

    Path key0400 = writeKeyFile(tempRoot.resolve("valid_0400.key"), VALID_KEY, PERM_0400);
    String read0400 = L075_LauncherKeyFileGuard.readBoundedSecretFile(key0400);
    check(VALID_KEY.equals(read0400), "0400 只读属主合法密钥应正常读取");
  }

  private static void testExactMaxSizeBoundary(Path tempRoot) throws Exception {
    String exactMax = "a".repeat(L075_LauncherKeyFileGuard.MAX_KEY_BYTES);
    Path maxFile = writeKeyFile(tempRoot.resolve("exact_4096.key"), exactMax, PERM_0600);
    String readMax = L075_LauncherKeyFileGuard.readBoundedSecretFile(maxFile);
    check(exactMax.equals(readMax), "恰好 4096 字节的合法密钥应放行");
  }

  private static void testSymlinkToProcVersionRejected(Path tempRoot) throws Exception {
    Path procVersion = Path.of("/proc/version");
    Path target =
        Files.exists(procVersion)
            ? procVersion
            : writeKeyFile(tempRoot.resolve("external_target.txt"), VALID_KEY, PERM_0600);
    Path symlinkKey = tempRoot.resolve("launcher_symlink.key");
    Files.createSymbolicLink(symlinkKey, target);
    expectIOException(
        () -> L075_LauncherKeyFileGuard.readBoundedSecretFile(symlinkKey),
        "指向 /proc/version 或外部文件的符号链接必须被拒绝");
  }

  private static void testParentDirectorySymlinkRejected(Path tempRoot) throws Exception {
    Path realDir = Files.createDirectories(tempRoot.resolve("real_dir"));
    writeKeyFile(realDir.resolve("launcher.key"), VALID_KEY, PERM_0600);
    Path linkDir = tempRoot.resolve("link_dir");
    Files.createSymbolicLink(linkDir, realDir);
    expectIOException(
        () -> L075_LauncherKeyFileGuard.readBoundedSecretFile(linkDir.resolve("launcher.key")),
        "父目录为符号链接时必须被拒绝");
  }

  private static void testNonRegularAndMissingTargetsRejected(Path tempRoot) throws Exception {
    Path dirTarget = Files.createDirectories(tempRoot.resolve("not_a_file.key"));
    expectIOException(
        () -> L075_LauncherKeyFileGuard.readBoundedSecretFile(dirTarget),
        "目录目标非常规文件必须被拒绝");
    expectIOException(
        () -> L075_LauncherKeyFileGuard.readBoundedSecretFile(tempRoot.resolve("missing.key")),
        "不存在的密钥文件必须抛出 IOException");
  }

  private static void testOversizedFileRejected(Path tempRoot) throws Exception {
    String oversized = "b".repeat(L075_LauncherKeyFileGuard.MAX_KEY_BYTES + 1);
    Path overFile = writeKeyFile(tempRoot.resolve("oversized_4097.key"), oversized, PERM_0600);
    expectIOException(
        () -> L075_LauncherKeyFileGuard.readBoundedSecretFile(overFile),
        "超过 4096 字节的密钥文件必须被拒绝");
  }

  private static void testPosixGroupAndOtherPermissionsRejected(Path tempRoot) throws Exception {
    if (Files.getFileAttributeView(tempRoot, PosixFileAttributeView.class) == null) {
      return;
    }
    Path key0644 = writeKeyFile(tempRoot.resolve("perm_0644.key"), VALID_KEY, PERM_0644);
    expectIOException(
        () -> L075_LauncherKeyFileGuard.readBoundedSecretFile(key0644),
        "POSIX 0644 组/其他可读权限必须被拒绝");

    Path key0640 = writeKeyFile(tempRoot.resolve("perm_0640.key"), VALID_KEY, PERM_0640);
    expectIOException(
        () -> L075_LauncherKeyFileGuard.readBoundedSecretFile(key0640),
        "POSIX 0640 组可读权限必须被拒绝");

    Path key0604 = writeKeyFile(tempRoot.resolve("perm_0604.key"), VALID_KEY, PERM_0604);
    expectIOException(
        () -> L075_LauncherKeyFileGuard.readBoundedSecretFile(key0604),
        "POSIX 0604 其他用户可读权限必须被拒绝");
  }

  private static void testControlCharactersAndMultilineRejected(Path tempRoot) throws Exception {
    Path lfMulti = writeKeyFile(tempRoot.resolve("multiline_lf.key"), VALID_KEY + "\nextra_line", PERM_0600);
    expectIOException(
        () -> L075_LauncherKeyFileGuard.readBoundedSecretFile(lfMulti),
        "含换行多行内容（LF）的密钥体必须被拒绝");

    Path crlfMulti = writeKeyFile(tempRoot.resolve("multiline_crlf.key"), VALID_KEY + "\r\nextra_line", PERM_0600);
    expectIOException(
        () -> L075_LauncherKeyFileGuard.readBoundedSecretFile(crlfMulti),
        "含回车换行多行内容（CRLF）的密钥体必须被拒绝");

    Path crMulti = writeKeyFile(tempRoot.resolve("multiline_cr.key"), VALID_KEY + "\rextra_line", PERM_0600);
    expectIOException(
        () -> L075_LauncherKeyFileGuard.readBoundedSecretFile(crMulti),
        "含孤立回车（CR）的密钥体必须被拒绝");

    Path nulKey = writeKeyFile(tempRoot.resolve("nul_control.key"), "\0" + VALID_KEY, PERM_0600);
    expectIOException(
        () -> L075_LauncherKeyFileGuard.readBoundedSecretFile(nulKey),
        "含前导 NUL 控制字符的密钥文件必须被拒绝");

    Path tabKey = writeKeyFile(tempRoot.resolve("tab_control.key"), VALID_KEY + "\t1234", PERM_0600);
    expectIOException(
        () -> L075_LauncherKeyFileGuard.readBoundedSecretFile(tabKey),
        "含制表符控制字符的密钥体必须被拒绝");
  }

  private static void testShortKeyAndNullPathRejected(Path tempRoot) throws Exception {
    Path shortKey = writeKeyFile(tempRoot.resolve("short_39.key"), "x".repeat(39), PERM_0600);
    try {
      L075_LauncherKeyFileGuard.readBoundedSecretFile(shortKey);
      throw new AssertionError("长度不足 40 字节的密钥应抛出 IllegalStateException");
    } catch (IllegalStateException expected) {
      assertions++;
    }
    expectIOException(
        () -> L075_LauncherKeyFileGuard.readBoundedSecretFile(null),
        "null 路径必须被拒绝");
  }

  private static Path writeKeyFile(Path path, String content, Set<PosixFilePermission> perms)
      throws IOException {
    Files.writeString(path, content, StandardCharsets.UTF_8);
    if (Files.getFileAttributeView(path, PosixFileAttributeView.class) != null) {
      Files.setPosixFilePermissions(path, perms);
    }
    return path;
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      for (Path node : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(node);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
