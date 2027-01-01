// 【模块职责】回归验证 ConsoleData.hashBoundedRegularFile 拦截祖先目录及末级文件符号链接并允许真实常规文件读取。
// 【上游入口与下游输出】通过反射调用 ConsoleData.view("patches", ..., VIEWER)，校验返回字节数、SHA-256、异常标识与缓存清空。
// 【线程模型与不变量】单线程在独立真实临时目录中执行，退出时恢复 jfzr.p9.patchManifest 并清理临时文件。
// 【修改后的验证入口】执行 python3 build.py 后编译并运行 org.jfzr.hardening.L126PatchManifestSymlinkTest。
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
  private static final String MANIFEST_PROP = "jfzr.p9.patchManifest";
  private static int assertions;

  private L126PatchManifestSymlinkTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l126-patch-manifest-symlink-").toRealPath();
    String priorProp = System.getProperty(MANIFEST_PROP);
    try {
      Path dbFile = root.resolve("console.db");
      try (Database db = new Database(dbFile.toString());
          SqliteWriteBatchEngine sql = new SqliteWriteBatchEngine(db, 8, 2)) {
        Object consoleData = newConsoleData(db, new SessionManager(), sql);
        Method viewMethod = resolveViewMethod(consoleData.getClass());
        Object viewerRole = resolveViewerRole();
        Field patchCacheField = resolvePatchCacheField(consoleData.getClass());

        verifyValidRegularFile(root, consoleData, viewMethod, viewerRole, patchCacheField);
        verifyAncestorDirectorySymlinkRejected(
            root, consoleData, viewMethod, viewerRole, patchCacheField);
        verifyNestedAncestorSymlinkRejected(
            root, consoleData, viewMethod, viewerRole, patchCacheField);
        verifyLeafFileSymlinkRejected(root, consoleData, viewMethod, viewerRole, patchCacheField);
      }
    } finally {
      restoreProperty(priorProp);
      deleteTree(root);
    }
    System.out.println("L126PatchManifestSymlinkTest PASS assertions=" + assertions);
  }

  private static void verifyValidRegularFile(
      Path root, Object consoleData, Method viewMethod, Object viewerRole, Field patchCacheField)
      throws Exception {
    Path manifestDir = Files.createDirectories(root.resolve("real-dir"));
    Path manifestFile = manifestDir.resolve("release-manifest.json");
    byte[] payload = "{\"version\":\"p9-real\",\"files\":3}\n".getBytes(StandardCharsets.UTF_8);
    Files.write(manifestFile, payload);
    String expectedSha = sha256Hex(payload);

    System.setProperty(MANIFEST_PROP, manifestFile.toString());
    List<?> rows = (List<?>) viewMethod.invoke(consoleData, "patches", Map.of(), viewerRole);
    check(rows.size() == 1, "真实常规文件应返回 1 条补丁摘要");
    Map<?, ?> row = (Map<?, ?>) rows.getFirst();
    check("release-manifest.json".equals(row.get("manifest")), "应返回正确的文件名");
    check(Long.valueOf(payload.length).equals(row.get("bytes")), "应返回准确的字节数");
    check(expectedSha.equals(row.get("sha256")), "应返回准确的 SHA-256 摘要");
    check(patchCacheField.get(consoleData) != null, "成功读取后应填充 patchCache");
  }

  private static void verifyAncestorDirectorySymlinkRejected(
      Path root, Object consoleData, Method viewMethod, Object viewerRole, Field patchCacheField)
      throws Exception {
    Path outsideDir = Files.createDirectories(root.resolve("outside-secret"));
    Files.writeString(outsideDir.resolve("patch.json"), "{\"secret\":\"outside-data\"}");
    Path symParent = Files.createSymbolicLink(root.resolve("sym-ancestor"), outsideDir);

    System.setProperty(MANIFEST_PROP, symParent.resolve("patch.json").toString());
    assertManifestUnavailable(
        consoleData, viewMethod, viewerRole, patchCacheField, "direct_ancestor_symlink");
  }

  private static void verifyNestedAncestorSymlinkRejected(
      Path root, Object consoleData, Method viewMethod, Object viewerRole, Field patchCacheField)
      throws Exception {
    Path outsideNested = Files.createDirectories(root.resolve("outside-nested/inner"));
    Files.writeString(outsideNested.resolve("deep.json"), "{\"secret\":\"deep-outside\"}");
    Path realParent = Files.createDirectories(root.resolve("real-parent"));
    Path symMid =
        Files.createSymbolicLink(realParent.resolve("sym-mid"), root.resolve("outside-nested"));

    System.setProperty(MANIFEST_PROP, symMid.resolve("inner/deep.json").toString());
    assertManifestUnavailable(
        consoleData, viewMethod, viewerRole, patchCacheField, "nested_ancestor_symlink");
  }

  private static void verifyLeafFileSymlinkRejected(
      Path root, Object consoleData, Method viewMethod, Object viewerRole, Field patchCacheField)
      throws Exception {
    Path targetFile = root.resolve("outside-leaf-target.txt");
    Files.writeString(targetFile, "leaf-symlink-target-secret");
    Path leafSymlink = Files.createSymbolicLink(root.resolve("leaf-manifest.json"), targetFile);

    System.setProperty(MANIFEST_PROP, leafSymlink.toString());
    assertManifestUnavailable(
        consoleData, viewMethod, viewerRole, patchCacheField, "leaf_file_symlink");
  }

  private static void assertManifestUnavailable(
      Object consoleData,
      Method viewMethod,
      Object viewerRole,
      Field patchCacheField,
      String caseName)
      throws Exception {
    Throwable thrown = null;
    try {
      viewMethod.invoke(consoleData, "patches", Map.of(), viewerRole);
    } catch (InvocationTargetException ex) {
      thrown = ex.getCause();
    }
    check(
        thrown instanceof IllegalArgumentException
            && "manifest_unavailable".equals(thrown.getMessage()),
        caseName + " 必须抛出 IllegalArgumentException(\"manifest_unavailable\"), got=" + thrown);
    check(patchCacheField.get(consoleData) == null, caseName + " 拒绝后必须清空 patchCache");
  }

  private static Object newConsoleData(
      Database db, SessionManager sessions, SqliteWriteBatchEngine sql) throws Exception {
    Class<?> clazz = Class.forName("org.jfzr.admin.ConsoleData");
    Constructor<?> ctor =
        clazz.getDeclaredConstructor(
            Database.class,
            SessionManager.class,
            SqliteWriteBatchEngine.class,
            SqliteWriteBatchEngine.class,
            LiveGmOperator.class);
    ctor.setAccessible(true);
    return ctor.newInstance(db, sessions, sql, null, null);
  }

  private static Method resolveViewMethod(Class<?> consoleDataClass) throws Exception {
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    Method method =
        consoleDataClass.getDeclaredMethod("view", String.class, Map.class, roleClass);
    method.setAccessible(true);
    return method;
  }

  private static Object resolveViewerRole() throws Exception {
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    for (Object constant : roleClass.getEnumConstants()) {
      if ("VIEWER".equals(((Enum<?>) constant).name())) {
        return constant;
      }
    }
    throw new AssertionError("VIEWER role constant not found");
  }

  private static Field resolvePatchCacheField(Class<?> consoleDataClass) throws Exception {
    Field field = consoleDataClass.getDeclaredField("patchCache");
    field.setAccessible(true);
    return field;
  }

  private static String sha256Hex(byte[] data) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    return HexFormat.of().formatHex(digest.digest(data));
  }

  private static void restoreProperty(String priorProp) {
    if (priorProp == null) {
      System.clearProperty(MANIFEST_PROP);
    } else {
      System.setProperty(MANIFEST_PROP, priorProp);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
