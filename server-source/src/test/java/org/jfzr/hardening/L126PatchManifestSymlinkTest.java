// 【模块职责】回归验证 ConsoleData.view("patches") 拦截祖先目录符号链接与末级符号链接，同时放行合法常规文件。
// 【上游入口与下游输出】直接反射调用 ConsoleData.view("patches", ..., VIEWER)，核对异常消息、patchCache 清理与哈希返回值。
// 【线程模型与不变量】所有测试文件位于独立临时真实目录（先经 toRealPath 解析），退出时清理临时目录并恢复系统属性。
// 【修改后的验证入口】在 server-source 执行 python3 build.py 后编译并运行 org.jfzr.hardening.L126PatchManifestSymlinkTest。
package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class L126PatchManifestSymlinkTest {
  private static final String PATCH_MANIFEST_PROP = "jfzr.p9.patchManifest";
  private static int assertions;

  private L126PatchManifestSymlinkTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path rawDir = Files.createTempDirectory("l126-patch-manifest-symlink-");
    Path workDir = rawDir.toRealPath();
    String priorProp = System.getProperty(PATCH_MANIFEST_PROP);
    try (Database db = new Database(workDir.resolve("console.db").toString());
        SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 8, 2)) {
      db.applySchema();
      Object consoleData = createConsoleData(db, new SessionManager(), sql);
      Object viewerRole = findEnumConstant(Class.forName("org.jfzr.admin.AdminAuth$Role"), "VIEWER");
      Method viewMethod =
          consoleData
              .getClass()
              .getDeclaredMethod("view", String.class, Map.class, viewerRole.getClass());
      viewMethod.setAccessible(true);
      Field patchCacheField = consoleData.getClass().getDeclaredField("patchCache");
      patchCacheField.setAccessible(true);

      verifyRealRegularFileAllowed(workDir, consoleData, viewMethod, viewerRole, patchCacheField);
      verifyAncestorSymlinkRejected(workDir, consoleData, viewMethod, viewerRole, patchCacheField);
      verifyNestedAncestorSymlinkRejected(
          workDir, consoleData, viewMethod, viewerRole, patchCacheField);
      verifyTerminalSymlinkRejected(workDir, consoleData, viewMethod, viewerRole, patchCacheField);
    } finally {
      restoreProperty(PATCH_MANIFEST_PROP, priorProp);
      deleteTree(workDir);
    }
    System.out.println("L126PatchManifestSymlinkTest PASS assertions=" + assertions);
  }

  @SuppressWarnings("unchecked")
  private static void verifyRealRegularFileAllowed(
      Path workDir,
      Object consoleData,
      Method viewMethod,
      Object viewerRole,
      Field patchCacheField)
      throws Exception {
    Path realDir = Files.createDirectories(workDir.resolve("real-patches"));
    Path manifest = realDir.resolve("release.json");
    byte[] payload = "{\"version\":\"1.2.6\",\"files\":3}\n".getBytes(StandardCharsets.UTF_8);
    Files.write(manifest, payload);
    String expectedSha = sha256Hex(payload);

    System.setProperty(PATCH_MANIFEST_PROP, manifest.toString());
    List<Map<String, Object>> rows =
        (List<Map<String, Object>>) viewMethod.invoke(consoleData, "patches", Map.of(), viewerRole);
    check(rows.size() == 1, "真实常规文件应返回 1 条 manifest 记录");
    Map<String, Object> row = rows.getFirst();
    check("release.json".equals(row.get("manifest")), "manifest 文件名应匹配");
    check(Long.valueOf(payload.length).equals(row.get("bytes")), "bytes 应与真实文件字节数一致");
    check(expectedSha.equals(row.get("sha256")), "sha256 应与真实文件摘要一致");
    check(patchCacheField.get(consoleData) != null, "合法读取后应写入 patchCache");
  }

  private static void verifyAncestorSymlinkRejected(
      Path workDir,
      Object consoleData,
      Method viewMethod,
      Object viewerRole,
      Field patchCacheField)
      throws Exception {
    Path outsideDir = Files.createDirectories(workDir.resolve("outside-secret"));
    Path secretFile = outsideDir.resolve("secret.txt");
    Files.writeString(secretFile, "outside-secret-payload", StandardCharsets.UTF_8);

    Path symlinkDir = Files.createSymbolicLink(workDir.resolve("sym-ancestor"), outsideDir);
    Path escapedPath = symlinkDir.resolve("secret.txt");
    System.setProperty(PATCH_MANIFEST_PROP, escapedPath.toString());

    assertManifestUnavailable(consoleData, viewMethod, viewerRole, "ancestor_symlink");
    check(patchCacheField.get(consoleData) == null, "祖先符号链接被拒后必须清空 patchCache");
  }

  private static void verifyNestedAncestorSymlinkRejected(
      Path workDir,
      Object consoleData,
      Method viewMethod,
      Object viewerRole,
      Field patchCacheField)
      throws Exception {
    Path outsideNested = Files.createDirectories(workDir.resolve("outside-nested/sub/leaf"));
    Files.writeString(outsideNested.resolve("patch.json"), "nested-secret", StandardCharsets.UTF_8);

    Path symMid = Files.createSymbolicLink(workDir.resolve("sym-mid"), workDir.resolve("outside-nested"));
    Path escapedNested = symMid.resolve("sub").resolve("leaf").resolve("patch.json");
    System.setProperty(PATCH_MANIFEST_PROP, escapedNested.toString());

    assertManifestUnavailable(consoleData, viewMethod, viewerRole, "nested_ancestor_symlink");
    check(patchCacheField.get(consoleData) == null, "多级祖先符号链接被拒后必须清空 patchCache");
  }

  private static void verifyTerminalSymlinkRejected(
      Path workDir,
      Object consoleData,
      Method viewMethod,
      Object viewerRole,
      Field patchCacheField)
      throws Exception {
    Path realDir = Files.createDirectories(workDir.resolve("terminal-check"));
    Path targetFile = realDir.resolve("target.txt");
    Files.writeString(targetFile, "terminal-symlink-target", StandardCharsets.UTF_8);
    Path terminalLink = Files.createSymbolicLink(realDir.resolve("manifest-link.txt"), targetFile);

    System.setProperty(PATCH_MANIFEST_PROP, terminalLink.toString());
    assertManifestUnavailable(consoleData, viewMethod, viewerRole, "terminal_symlink");
    check(patchCacheField.get(consoleData) == null, "末级符号链接被拒后必须清空 patchCache");
  }

  private static void assertManifestUnavailable(
      Object consoleData, Method viewMethod, Object viewerRole, String caseName) throws Exception {
    boolean threwExpected = false;
    Throwable actualCause = null;
    try {
      viewMethod.invoke(consoleData, "patches", Map.of(), viewerRole);
    } catch (InvocationTargetException ex) {
      actualCause = ex.getCause();
      threwExpected =
          actualCause instanceof IllegalArgumentException
              && "manifest_unavailable".equals(actualCause.getMessage());
    }
    check(
        threwExpected,
        caseName
            + " 必须抛出 IllegalArgumentException(\"manifest_unavailable\"), got="
            + actualCause);
  }

  private static Object createConsoleData(
      Database db, SessionManager sessions, SqliteWriteBatchEngine sql) throws Exception {
    Class<?> consoleDataClass = Class.forName("org.jfzr.admin.ConsoleData");
    Constructor<?> ctor =
        consoleDataClass.getDeclaredConstructor(
            Database.class,
            SessionManager.class,
            SqliteWriteBatchEngine.class,
            SqliteWriteBatchEngine.class,
            LiveGmOperator.class);
    ctor.setAccessible(true);
    return ctor.newInstance(db, sessions, sql, null, null);
  }

  private static Object findEnumConstant(Class<?> enumClass, String name) {
    for (Object constant : enumClass.getEnumConstants()) {
      if (name.equals(((Enum<?>) constant).name())) {
        return constant;
      }
    }
    throw new IllegalStateException("Missing enum constant: " + name);
  }

  private static String sha256Hex(byte[] data) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    return HexFormat.of().formatHex(digest.digest(data));
  }

  private static void restoreProperty(String key, String priorValue) {
    if (priorValue == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, priorValue);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort cleanup of temp test directory.
                }
              });
    }
  }
}
