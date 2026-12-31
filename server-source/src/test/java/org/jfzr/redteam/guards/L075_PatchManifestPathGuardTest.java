// 【模块职责】验证 L075_PatchManifestPathGuard 阻断符号链接逃逸、目录穿越、畸形路径与超大文件并放行合法清单。
// 【上游入口与下游输出】独立 main 入口在隔离临时目录构造符号链接与样本文件，结束后彻底清理临时目录。
// 【线程模型与不变量】单线程隔离执行，不接触生产数据；所有拒绝用例必须仅抛出 manifest_unavailable 且无路径泄露。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增边界场景后直接编译运行本类确认全部断言与清理通过。
package org.jfzr.redteam.guards;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

public final class L075_PatchManifestPathGuardTest {
  private static int assertions;

  private L075_PatchManifestPathGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path sandbox = Files.createTempDirectory("l075-guard-test-");
    try {
      runAllCases(sandbox);
    } finally {
      deleteTree(sandbox);
    }
    if (Files.exists(sandbox, LinkOption.NOFOLLOW_LINKS)) {
      throw new AssertionError("temp sandbox cleanup failed");
    }
    System.out.println("L075_PATCH_MANIFEST_PATH_GUARD_OK assertions=" + assertions);
  }

  private static void runAllCases(Path sandbox) throws Exception {
    Path allowedRoot = Files.createDirectories(sandbox.resolve("allowed-patches"));
    Path nestedDir = Files.createDirectories(allowedRoot.resolve("v1/release"));
    Path outsideDir = Files.createDirectories(sandbox.resolve("outside-secret"));

    Path validRootFile = allowedRoot.resolve("manifest.json");
    Files.writeString(validRootFile, "{\"version\":1}\n", StandardCharsets.UTF_8);

    Path validNestedFile = nestedDir.resolve("patch.idx");
    Files.writeString(validNestedFile, "ok", StandardCharsets.UTF_8);

    Path emptyFile = allowedRoot.resolve("empty.idx");
    Files.write(emptyFile, new byte[0]);

    Path exactLimitFile = allowedRoot.resolve("exact-16m.bin");
    Files.write(exactLimitFile, new byte[(int) L075_PatchManifestPathGuard.DEFAULT_MAX_BYTES]);

    Path oversizedFile = allowedRoot.resolve("over-16m.bin");
    Files.write(
        oversizedFile, new byte[(int) L075_PatchManifestPathGuard.DEFAULT_MAX_BYTES + 1]);

    Path outsideSecret = outsideDir.resolve("secret.txt");
    Files.writeString(outsideSecret, "TOP_SECRET_DATA", StandardCharsets.UTF_8);

    Path ancestorSymlink = Files.createSymbolicLink(allowedRoot.resolve("symdir"), outsideDir);
    Path leafSymlink =
        Files.createSymbolicLink(allowedRoot.resolve("leaf-escape.json"), outsideSecret);
    Path intraRootDirLink =
        Files.createSymbolicLink(allowedRoot.resolve("intra-dir-link"), nestedDir);
    Path intraRootLeafLink =
        Files.createSymbolicLink(allowedRoot.resolve("intra-leaf-link.json"), validRootFile);
    Path brokenLink =
        Files.createSymbolicLink(
            allowedRoot.resolve("broken.json"), outsideDir.resolve("does-not-exist.txt"));

    verifyValidCases(allowedRoot, validRootFile, validNestedFile, emptyFile, exactLimitFile);
    verifySymlinkRejections(
        allowedRoot,
        sandbox,
        ancestorSymlink,
        leafSymlink,
        intraRootDirLink,
        intraRootLeafLink,
        brokenLink);
    verifyTraversalAndMalformedRejections(allowedRoot, sandbox, outsideSecret);
    verifyBoundaryAndFileTypeRejections(allowedRoot, sandbox, nestedDir, oversizedFile);
  }

  private static void verifyValidCases(
      Path allowedRoot,
      Path validRootFile,
      Path validNestedFile,
      Path emptyFile,
      Path exactLimitFile)
      throws IOException {
    long maxBytes = L075_PatchManifestPathGuard.DEFAULT_MAX_BYTES;
    Path realRootFile = validRootFile.toRealPath();
    Path realNestedFile = validNestedFile.toRealPath();
    Path realEmptyFile = emptyFile.toRealPath();
    Path realExactLimitFile = exactLimitFile.toRealPath();

    assertEquals(
        realRootFile,
        L075_PatchManifestPathGuard.resolveVerifiedManifest("manifest.json", allowedRoot, maxBytes),
        "relative root manifest");
    assertEquals(
        realRootFile,
        L075_PatchManifestPathGuard.resolveVerifiedManifest(
            validRootFile.toAbsolutePath().toString(), allowedRoot, maxBytes),
        "absolute manifest inside allowedRoot");
    assertEquals(
        realNestedFile,
        L075_PatchManifestPathGuard.resolveVerifiedManifest(
            "v1/release/patch.idx", allowedRoot, maxBytes),
        "nested manifest");
    assertEquals(
        realEmptyFile,
        L075_PatchManifestPathGuard.resolveVerifiedManifest("empty.idx", allowedRoot, maxBytes),
        "0-byte manifest");
    assertEquals(
        realExactLimitFile,
        L075_PatchManifestPathGuard.resolveVerifiedManifest(
            "exact-16m.bin", allowedRoot, maxBytes),
        "exact 16 MiB boundary manifest");
  }

  private static void verifySymlinkRejections(
      Path allowedRoot,
      Path sandbox,
      Path ancestorSymlink,
      Path leafSymlink,
      Path intraRootDirLink,
      Path intraRootLeafLink,
      Path brokenLink) {
    long maxBytes = L075_PatchManifestPathGuard.DEFAULT_MAX_BYTES;

    assertRejected("symdir/secret.txt", allowedRoot, maxBytes, sandbox, "ancestor symlink rel");
    assertRejected(
        ancestorSymlink.resolve("secret.txt").toString(),
        allowedRoot,
        maxBytes,
        sandbox,
        "ancestor symlink abs");
    assertRejected("leaf-escape.json", allowedRoot, maxBytes, sandbox, "leaf symlink rel");
    assertRejected(
        leafSymlink.toString(), allowedRoot, maxBytes, sandbox, "leaf symlink abs");
    assertRejected(
        "intra-dir-link/patch.idx", allowedRoot, maxBytes, sandbox, "intra-root ancestor symlink");
    assertRejected(
        intraRootDirLink.resolve("patch.idx").toString(),
        allowedRoot,
        maxBytes,
        sandbox,
        "intra-root ancestor symlink abs");
    assertRejected(
        "intra-leaf-link.json", allowedRoot, maxBytes, sandbox, "intra-root leaf symlink");
    assertRejected(
        intraRootLeafLink.toString(),
        allowedRoot,
        maxBytes,
        sandbox,
        "intra-root leaf symlink abs");
    assertRejected("broken.json", allowedRoot, maxBytes, sandbox, "broken symlink");
    assertRejected(brokenLink.toString(), allowedRoot, maxBytes, sandbox, "broken symlink abs");
  }

  private static void verifyTraversalAndMalformedRejections(
      Path allowedRoot, Path sandbox, Path outsideSecret) {
    long maxBytes = L075_PatchManifestPathGuard.DEFAULT_MAX_BYTES;

    assertRejected("../outside-secret/secret.txt", allowedRoot, maxBytes, sandbox, "parent ../");
    assertRejected(
        "v1/../../outside-secret/secret.txt", allowedRoot, maxBytes, sandbox, "nested ../../");
    assertRejected(
        "v1/../manifest.json", allowedRoot, maxBytes, sandbox, "in-root .. segment");
    assertRejected(
        outsideSecret.toAbsolutePath().toString(),
        allowedRoot,
        maxBytes,
        sandbox,
        "absolute outside path");
    assertRejected("v1\\release\\patch.idx", allowedRoot, maxBytes, sandbox, "backslash path");
    assertRejected("..\\outside-secret\\secret.txt", allowedRoot, maxBytes, sandbox, "backslash ..");
    assertRejected("manifest.json\0.txt", allowedRoot, maxBytes, sandbox, "NUL byte");
    assertRejected("manifest.json\n", allowedRoot, maxBytes, sandbox, "newline control char");
    assertRejected("manifest.json\r", allowedRoot, maxBytes, sandbox, "CR control char");
    assertRejected("manifest\t.json", allowedRoot, maxBytes, sandbox, "tab control char");
    assertRejected("", allowedRoot, maxBytes, sandbox, "empty string");
    assertRejected("   ", allowedRoot, maxBytes, sandbox, "blank string");
    assertRejected(null, allowedRoot, maxBytes, sandbox, "null rawRef");
    assertRejected(
        "a".repeat(L075_PatchManifestPathGuard.MAX_RAW_REF_LENGTH + 1),
        allowedRoot,
        maxBytes,
        sandbox,
        "oversized rawRef length");
  }

  private static void verifyBoundaryAndFileTypeRejections(
      Path allowedRoot, Path sandbox, Path nestedDir, Path oversizedFile) {
    long maxBytes = L075_PatchManifestPathGuard.DEFAULT_MAX_BYTES;

    assertRejected("over-16m.bin", allowedRoot, maxBytes, sandbox, "oversized >16MiB rel");
    assertRejected(
        oversizedFile.toAbsolutePath().toString(),
        allowedRoot,
        maxBytes,
        sandbox,
        "oversized >16MiB abs");
    assertRejected("manifest.json", allowedRoot, 4L, sandbox, "exceeds custom maxBytes");
    assertRejected("manifest.json", allowedRoot, -1L, sandbox, "negative maxBytes");
    assertRejected("manifest.json", null, maxBytes, sandbox, "null allowedRoot");
    assertRejected(
        "manifest.json", sandbox.resolve("missing-root"), maxBytes, sandbox, "missing allowedRoot");
    assertRejected(".", allowedRoot, maxBytes, sandbox, "root directory itself");
    assertRejected("v1/release", allowedRoot, maxBytes, sandbox, "subdirectory not regular file");
    assertRejected(
        nestedDir.toAbsolutePath().toString(),
        allowedRoot,
        maxBytes,
        sandbox,
        "absolute subdirectory");
    assertRejected("missing.json", allowedRoot, maxBytes, sandbox, "nonexistent file");
  }

  private static void assertEquals(Path expected, Path actual, String label) {
    if (!expected.equals(actual)) {
      throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
    }
    assertions++;
  }

  private static void assertRejected(
      String rawRef, Path allowedRoot, long maxBytes, Path sandbox, String label) {
    try {
      Path resolved =
          L075_PatchManifestPathGuard.resolveVerifiedManifest(rawRef, allowedRoot, maxBytes);
      throw new AssertionError(label + ": expected rejection but resolved=" + resolved);
    } catch (IllegalArgumentException ex) {
      if (!L075_PatchManifestPathGuard.ERROR_CODE.equals(ex.getMessage())) {
        throw new AssertionError(
            label + ": unexpected message=" + ex.getMessage());
      }
      if (ex.getCause() != null) {
        throw new AssertionError(label + ": exception must not expose cause");
      }
      String msg = ex.getMessage();
      if (msg.contains(sandbox.toString()) || msg.contains("/") || msg.contains("\\")) {
        throw new AssertionError(label + ": error leaked host path=" + msg);
      }
      assertions++;
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
