/* 【模块职责】解析并执行 SDB 静态 XML 的外部 SHA-256 基线清单完备性预检与核验，支持自动清单与强制模式。
 * 【上游入口与下游输出】SdbImporter.importAll 在写库前解析清单并预检全量文件集合与摘要，逐文件二次核验。
 * 【线程模型与不变量】实例构建后不可变；清单启用时拒绝空清单、缺文件、清单外文件与任何哈希失配，不写入数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更清单格式或严格模式属性后需复跑 L048SdbXmlIntegrityTest。
 */

package org.jfzr.data.sdb;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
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
    if (explicitManifest != null) {
      if (explicitManifest.isEmpty()) {
        throw new IllegalArgumentException("显式 SDB 基线清单不能为空");
      }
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

  void verifyBeforeImport(Path realRoot, List<Path> files, SdbImportLimits limits) {
    if (!active) {
      return;
    }
    Map<String, Path> actualBySource = indexCandidateFiles(realRoot, files);
    verifyCompleteness(actualBySource);
    for (var entry : actualBySource.entrySet()) {
      String digest = computeSafeSha256(realRoot, entry.getValue(), entry.getKey(), limits);
      verify(entry.getKey(), digest);
    }
  }

  private static Map<String, Path> indexCandidateFiles(Path realRoot, List<Path> files) {
    Map<String, Path> actualBySource = new LinkedHashMap<>();
    for (Path file : files) {
      String sourceFile = realRoot.relativize(file).toString().replace('\\', '/');
      actualBySource.put(sourceFile, file);
    }
    return actualBySource;
  }

  private void verifyCompleteness(Map<String, Path> actualBySource) {
    List<String> missing = new ArrayList<>();
    for (String expectedFile : expectedByFile.keySet()) {
      if (!actualBySource.containsKey(expectedFile)) {
        missing.add(expectedFile);
      }
    }
    List<String> unlisted = new ArrayList<>();
    for (String actualFile : actualBySource.keySet()) {
      if (!expectedByFile.containsKey(actualFile)) {
        unlisted.add(actualFile);
      }
    }
    if (!missing.isEmpty() && !unlisted.isEmpty()) {
      throw new IllegalStateException(
          "SDB 基线清单完备性校验失败: 缺失文件=" + missing + ", 清单外文件=" + unlisted);
    }
    if (!missing.isEmpty()) {
      throw new IllegalStateException("SDB 基线清单缺失受保护文件: " + missing);
    }
    if (!unlisted.isEmpty()) {
      throw new IllegalStateException("SDB 基线清单存在未登记文件: " + unlisted);
    }
  }

  private static String computeSafeSha256(
      Path realRoot, Path file, String sourceFile, SdbImportLimits limits) {
    try {
      Path safeFile = SdbImportLimits.verifySafeFile(realRoot, file);
      byte[] bytes = SdbImportLimits.readRegularFileBytes(safeFile, limits.maxFileBytes());
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (IOException failure) {
      throw new IllegalStateException("预检读取 SDB 文件失败: " + sourceFile, failure);
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("缺少 SHA-256 算法实现", failure);
    }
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
      Map<String, String> entries = parseManifestText(content);
      if (entries.isEmpty()) {
        throw new IllegalStateException("SDB 基线清单内容为空: " + manifestPath);
      }
      return entries;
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
