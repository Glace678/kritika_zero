/* 【模块职责】解析并执行 SDB 静态 XML 的外部 SHA-256 基线清单核验，支持自动清单与强制模式。
 * 【上游入口与下游输出】SdbImporter.importAll 在导入前解析清单，逐文件核验相对路径与小写 64 位摘要。
 * 【线程模型与不变量】实例构建后不可变；清单启用时拒绝清单外文件与任何哈希失配，不写入数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更清单格式或严格模式属性后需复跑 L048SdbXmlIntegrityTest。
 */

package org.jfzr.data.sdb;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

final class SdbManifestVerifier {
  static final String MANIFEST_FILE_NAME = "sdb-manifest.sha256";
  static final String REQUIRE_MANIFEST_PROPERTY = "jfzr.sdb.requireManifest";
  private static final long MAX_MANIFEST_BYTES = 16L * 1024L * 1024L;
  private static final SdbManifestVerifier INACTIVE = new SdbManifestVerifier(false, Map.of());

  private final boolean active;
  private final Map<String, String> expectedByFile;

  private SdbManifestVerifier(boolean active, Map<String, String> expectedByFile) {
    this.active = active;
    this.expectedByFile = expectedByFile;
  }

  static SdbManifestVerifier resolve(Path realRoot, Map<String, String> explicitManifest) {
    if (explicitManifest != null && !explicitManifest.isEmpty()) {
      return new SdbManifestVerifier(true, normalizeExplicitMap(explicitManifest));
    }
    Path manifestPath = realRoot.resolve(MANIFEST_FILE_NAME);
    if (Files.exists(manifestPath, LinkOption.NOFOLLOW_LINKS)) {
      return new SdbManifestVerifier(true, loadManifestFile(realRoot, manifestPath));
    }
    if (Boolean.getBoolean(REQUIRE_MANIFEST_PROPERTY)) {
      throw new IllegalStateException("强制清单模式下缺少基线清单文件: " + manifestPath);
    }
    return INACTIVE;
  }

  void verify(String sourceFile, String actualSha256) {
    if (!active) {
      return;
    }
    String expected = expectedByFile.get(sourceFile);
    if (expected == null) {
      throw new IllegalStateException("SDB 基线清单未登记该 XML 文件: " + sourceFile);
    }
    if (!expected.equals(actualSha256)) {
      throw new IllegalStateException(
          "SDB 文件 SHA-256 与基线清单不匹配: " + sourceFile + " (expected=" + expected + ", actual=" + actualSha256 + ")");
    }
  }

  private static Map<String, String> normalizeExplicitMap(Map<String, String> rawMap) {
    Map<String, String> normalized = new LinkedHashMap<>();
    for (var entry : rawMap.entrySet()) {
      String relPath = normalizeRelativePath(entry.getKey());
      String digest = validateLowerHexSha256(entry.getValue(), relPath);
      if (normalized.put(relPath, digest) != null) {
        throw new IllegalArgumentException("SDB 清单存在重复路径项: " + relPath);
      }
    }
    return Collections.unmodifiableMap(normalized);
  }

  private static Map<String, String> loadManifestFile(Path realRoot, Path manifestPath) {
    try {
      Path safeManifest = verifySafeManifestPath(realRoot, manifestPath);
      byte[] bytes = SdbImportLimits.readRegularFileBytes(safeManifest, MAX_MANIFEST_BYTES);
      String content = new String(bytes, StandardCharsets.UTF_8);
      return parseManifestText(content);
    } catch (IOException failure) {
      throw new IllegalStateException("读取 SDB 基线清单失败: " + manifestPath, failure);
    }
  }

  private static Path verifySafeManifestPath(Path realRoot, Path manifestPath) throws IOException {
    if (Files.isSymbolicLink(manifestPath)) {
      throw new IllegalArgumentException("SDB 基线清单不允许符号链接: " + manifestPath);
    }
    Path realFile = manifestPath.toRealPath();
    if (!realFile.startsWith(realRoot) || !Files.isRegularFile(realFile, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("SDB 基线清单越界或非常规文件: " + manifestPath);
    }
    return realFile;
  }

  private static Map<String, String> parseManifestText(String content) {
    Map<String, String> entries = new LinkedHashMap<>();
    String[] lines = content.split("\\R");
    for (int index = 0; index < lines.length; index++) {
      String line = index == 0 ? stripBom(lines[index]) : lines[index];
      String trimmed = line.trim();
      if (trimmed.isEmpty() || trimmed.startsWith("#")) {
        continue;
      }
      parseManifestLine(entries, trimmed, index + 1);
    }
    return Collections.unmodifiableMap(entries);
  }

  private static void parseManifestLine(Map<String, String> entries, String line, int lineNumber) {
    int splitAt = findFirstWhitespace(line);
    if (splitAt <= 0 || splitAt >= line.length() - 1) {
      throw new IllegalStateException("SDB 基线清单第 " + lineNumber + " 行格式非法");
    }
    String digest = line.substring(0, splitAt);
    String rawPath = line.substring(splitAt).trim();
    if (rawPath.startsWith("*")) {
      rawPath = rawPath.substring(1);
    }
    String relPath = normalizeRelativePath(rawPath);
    String validatedDigest = validateLowerHexSha256(digest, relPath);
    if (entries.put(relPath, validatedDigest) != null) {
      throw new IllegalStateException("SDB 基线清单存在重复路径项: " + relPath);
    }
  }

  private static String stripBom(String line) {
    return line.startsWith("\uFEFF") ? line.substring(1) : line;
  }

  private static int findFirstWhitespace(String text) {
    for (int i = 0; i < text.length(); i++) {
      if (Character.isWhitespace(text.charAt(i))) {
        return i;
      }
    }
    return -1;
  }

  private static String normalizeRelativePath(String rawPath) {
    if (rawPath == null || rawPath.isBlank()) {
      throw new IllegalArgumentException("SDB 清单路径不能为空");
    }
    String normalized = rawPath.trim().replace('\\', '/');
    while (normalized.startsWith("./")) {
      normalized = normalized.substring(2);
    }
    if (normalized.isEmpty() || normalized.startsWith("/") || normalized.contains("..")) {
      throw new IllegalArgumentException("SDB 清单路径非法: " + rawPath);
    }
    return normalized;
  }

  private static String validateLowerHexSha256(String digest, String relPath) {
    if (digest == null || digest.length() != 64) {
      throw new IllegalStateException("SDB 清单摘要非 64 位小写 SHA-256: " + relPath);
    }
    for (int i = 0; i < 64; i++) {
      char ch = digest.charAt(i);
      boolean hex = (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f');
      if (!hex) {
        throw new IllegalStateException("SDB 清单摘要包含非法字符: " + relPath);
      }
    }
    return digest;
  }
}
