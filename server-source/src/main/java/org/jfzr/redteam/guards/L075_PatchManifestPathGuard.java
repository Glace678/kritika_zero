// 【模块职责】校验补丁清单路径规范化、无符号链接链路、允许根目录边界与文件体积上限。
// 【上游入口与下游输出】供 ConsoleData.patchSummary 接线调用；输入原始路径与根目录，输出已验证规范路径。
// 【线程模型与不变量】无状态纯工具类，线程安全；任何非法输入或越界仅抛出通用 manifest_unavailable 标识。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改路径校验逻辑后运行 L075_PatchManifestPathGuardTest 验证全量用例。
package org.jfzr.redteam.guards;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * Reusable path canonicalization and root-boundary guard for patch manifest resolution.
 *
 * <p>Blocks NUL/control characters, backslashes, relative traversal ({@code ..}), ancestor
 * symlinks, leaf symlinks, root escapes, non-regular files, and oversized files without leaking
 * host paths or OS exception details.
 */
public final class L075_PatchManifestPathGuard {
  public static final String ERROR_CODE = "manifest_unavailable";
  public static final String PATCH_ROOT_PROPERTY = "jfzr.p9.patchRoot";
  public static final long DEFAULT_MAX_BYTES = 16_777_216L;
  public static final int MAX_RAW_REF_LENGTH = 1024;

  private L075_PatchManifestPathGuard() {}

  /**
   * Resolves the allowed patch root directory from an optional configuration value or fallback.
   *
   * <p>When {@code configuredRoot} is non-blank, it is validated strictly and fails closed with
   * {@value #ERROR_CODE} if malformed, missing, non-directory, or containing any symlink segment.
   * When {@code configuredRoot} is null or spaces-only, {@code fallbackRoot} (or the normalized
   * working directory if null) is validated under the same non-symlink directory contract.
   */
  public static Path resolveAllowedRoot(String configuredRoot, Path fallbackRoot) {
    if (configuredRoot != null) {
      if (hasControlChar(configuredRoot)) {
        throw unavailable();
      }
      if (!configuredRoot.isBlank()) {
        validateRootText(configuredRoot);
        Path configuredPath = parseRawPath(configuredRoot);
        rejectParentTraversal(configuredPath);
        return verifyExistingNonSymlinkDirectory(configuredPath);
      }
    }
    Path candidate = fallbackRoot != null ? fallbackRoot : Path.of(".");
    return verifyExistingNonSymlinkDirectory(candidate);
  }

  public static Path resolveVerifiedManifest(String rawRef, Path allowedRoot, long maxBytes) {
    validateInputs(rawRef, allowedRoot, maxBytes);
    Path rawPath = parseRawPath(rawRef);
    rejectParentTraversal(rawPath);

    try {
      Path normalizedRoot = allowedRoot.toAbsolutePath().normalize();
      Path realRoot = normalizedRoot.toRealPath();
      if (!Files.isDirectory(realRoot, LinkOption.NOFOLLOW_LINKS)) {
        throw unavailable();
      }

      Path relative = extractRelativeUnderRoot(rawPath, normalizedRoot, realRoot);
      Path walked = walkWithoutSymlinks(realRoot, relative);
      return verifyCanonicalRegularFile(walked, realRoot, maxBytes);
    } catch (IOException | SecurityException | IllegalArgumentException ex) {
      throw unavailable();
    }
  }

  private static void validateInputs(String rawRef, Path allowedRoot, long maxBytes) {
    if (allowedRoot == null || maxBytes < 0L) {
      throw unavailable();
    }
    if (rawRef == null || rawRef.isBlank() || rawRef.length() > MAX_RAW_REF_LENGTH) {
      throw unavailable();
    }
    if (rawRef.indexOf('\\') >= 0 || hasControlChar(rawRef)) {
      throw unavailable();
    }
  }

  private static void validateRootText(String rootText) {
    if (rootText.length() > MAX_RAW_REF_LENGTH || rootText.indexOf('\\') >= 0) {
      throw unavailable();
    }
  }

  private static boolean hasControlChar(String text) {
    return text.codePoints().anyMatch(cp -> cp == 0 || Character.isISOControl(cp));
  }

  private static Path verifyExistingNonSymlinkDirectory(Path candidate) {
    try {
      Path normalized = candidate.toAbsolutePath().normalize();
      Path cursor = normalized.getRoot();
      if (cursor == null
          || Files.isSymbolicLink(cursor)
          || !Files.isDirectory(cursor, LinkOption.NOFOLLOW_LINKS)) {
        throw unavailable();
      }
      for (Path segment : normalized) {
        cursor = cursor.resolve(segment);
        if (Files.isSymbolicLink(cursor)
            || !Files.isDirectory(cursor, LinkOption.NOFOLLOW_LINKS)) {
          throw unavailable();
        }
      }
      return normalized.toRealPath();
    } catch (IOException | SecurityException | IllegalArgumentException ex) {
      throw unavailable();
    }
  }

  private static Path parseRawPath(String rawRef) {
    try {
      return Path.of(rawRef);
    } catch (InvalidPathException ex) {
      throw unavailable();
    }
  }

  private static void rejectParentTraversal(Path rawPath) {
    for (Path segment : rawPath) {
      if ("..".equals(segment.toString())) {
        throw unavailable();
      }
    }
  }

  private static Path extractRelativeUnderRoot(Path rawPath, Path normalizedRoot, Path realRoot) {
    if (!rawPath.isAbsolute()) {
      Path normalized = realRoot.resolve(rawPath).normalize();
      if (!normalized.startsWith(realRoot) || normalized.equals(realRoot)) {
        throw unavailable();
      }
      return realRoot.relativize(normalized);
    }

    Path normalized = rawPath.toAbsolutePath().normalize();
    if (normalized.startsWith(realRoot) && !normalized.equals(realRoot)) {
      return realRoot.relativize(normalized);
    }
    if (normalized.startsWith(normalizedRoot) && !normalized.equals(normalizedRoot)) {
      return normalizedRoot.relativize(normalized);
    }
    throw unavailable();
  }

  private static Path walkWithoutSymlinks(Path realRoot, Path relative) {
    if (relative.getNameCount() == 0) {
      throw unavailable();
    }
    Path current = realRoot;
    for (Path segment : relative) {
      String name = segment.toString();
      if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
        throw unavailable();
      }
      current = current.resolve(segment);
      if (Files.isSymbolicLink(current) || !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
        throw unavailable();
      }
    }
    return current;
  }

  private static Path verifyCanonicalRegularFile(Path walked, Path realRoot, long maxBytes)
      throws IOException {
    Path realFile = walked.toRealPath();
    if (!realFile.startsWith(realRoot) || realFile.equals(realRoot)) {
      throw unavailable();
    }
    if (!Files.isRegularFile(realFile, LinkOption.NOFOLLOW_LINKS)) {
      throw unavailable();
    }
    long size = Files.size(realFile);
    if (size < 0L || size > maxBytes) {
      throw unavailable();
    }
    return realFile;
  }

  private static IllegalArgumentException unavailable() {
    return new IllegalArgumentException(ERROR_CODE);
  }
}
