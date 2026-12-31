// 【模块职责】拦截祖先目录符号链接逃逸与启动器百分号编码路径绕过。
// 【上游入口与下游输出】供 ConsoleData 文件读取与 LauncherApi.route 路由解析调用，返回规范路径或抛出参数异常。
// 【线程模型与不变量】无状态纯函数，线程安全；仅允许真实规范路径且无符号链接祖先与未编码路由。
// 【修改后的验证入口】运行 org.jfzr.redteam.fuzz.AdminHttpControlFuzzTest 验证路径穿越与符号链接用例。
package org.jfzr.redteam.guards;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * Defense capsule for L075-F02 (ancestor directory symlink escape in ConsoleData) and L075-F03
 * (percent-encoded / non-canonical route bypass in LauncherApi).
 */
public final class L075_PathSymlinkGuard {
  private static final Pattern CANONICAL_API_PATH = Pattern.compile("^/[a-zA-Z0-9/_-]{1,128}$");

  private L075_PathSymlinkGuard() {}

  /**
   * Verifies that neither the target path nor any of its ancestor directories is a symbolic link.
   */
  public static Path assertNoAncestorSymlink(Path path) {
    if (path == null) {
      throw new IllegalArgumentException("path_missing");
    }
    String raw = path.toString();
    if (raw.isEmpty() || raw.codePoints().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException("path_invalid");
    }
    Path normalized = path.toAbsolutePath().normalize();
    Path current = normalized.getRoot();
    for (Path segment : normalized) {
      current = current == null ? segment : current.resolve(segment);
      if (Files.isSymbolicLink(current)) {
        throw new IllegalArgumentException("symlink_ancestor_forbidden");
      }
    }
    verifyRealPathMatches(normalized);
    return normalized;
  }

  /**
   * Extracts and validates raw (undecoded) HTTP request path, rejecting percent-encoding,
   * backslashes, double slashes, dot segments, and control characters.
   */
  public static String requireCanonicalRawPath(URI requestUri, String expectedPrefix) {
    if (requestUri == null) {
      throw new IllegalArgumentException("invalid_raw_path");
    }
    String rawPath = requestUri.getRawPath();
    if (rawPath == null || rawPath.isEmpty()) {
      throw new IllegalArgumentException("invalid_raw_path");
    }
    if (hasUnsafePathSyntax(rawPath, expectedPrefix)) {
      throw new IllegalArgumentException("invalid_raw_path");
    }
    if (!CANONICAL_API_PATH.matcher(rawPath).matches()) {
      throw new IllegalArgumentException("invalid_raw_path");
    }
    return rawPath;
  }

  private static boolean hasUnsafePathSyntax(String rawPath, String expectedPrefix) {
    if (expectedPrefix != null && !rawPath.startsWith(expectedPrefix)) {
      return true;
    }
    if (rawPath.indexOf('%') >= 0 || rawPath.indexOf('\\') >= 0 || rawPath.contains("//")) {
      return true;
    }
    if (rawPath.contains("/./")
        || rawPath.contains("/../")
        || rawPath.endsWith("/.")
        || rawPath.endsWith("/..")) {
      return true;
    }
    return rawPath.codePoints().anyMatch(Character::isISOControl);
  }

  private static void verifyRealPathMatches(Path normalized) {
    if (!Files.exists(normalized)) {
      return;
    }
    try {
      if (!normalized.toRealPath().equals(normalized)) {
        throw new IllegalArgumentException("symlink_ancestor_forbidden");
      }
    } catch (IOException ioError) {
      throw new IllegalArgumentException("path_unverifiable");
    }
  }
}
