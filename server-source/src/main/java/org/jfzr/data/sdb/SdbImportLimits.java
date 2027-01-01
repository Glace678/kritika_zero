/* 【模块职责】定义 SDB XML 离线导入的目录、文件体积与解析结构硬上限，并提供受限流式文件读取。
 * 【上游入口与下游输出】仅供 SdbImporter 与同包测试读取默认限额与安全字节流，不触碰数据库。
 * 【线程模型与不变量】纯不可变记录与无状态静态工具；所有限额必须为正数，超限立即熔断不 OOM。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改默认上限后需同步复跑 L048SdbXmlIntegrityTest 与既有 SDB 回归。
 */

package org.jfzr.data.sdb;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

record SdbImportLimits(
    int maxDirectoryDepth,
    int maxXmlFiles,
    long maxFileBytes,
    int maxElementDepth,
    int maxRecordsPerFile,
    int maxFieldsPerRow,
    int maxFieldChars) {

  static final int DEFAULT_MAX_DIRECTORY_DEPTH = 16;
  static final int DEFAULT_MAX_XML_FILES = 4_096;
  static final long DEFAULT_MAX_FILE_BYTES = 64L * 1024L * 1024L;
  static final int DEFAULT_MAX_ELEMENT_DEPTH = 64;
  static final int DEFAULT_MAX_RECORDS_PER_FILE = 500_000;
  static final int DEFAULT_MAX_FIELDS_PER_ROW = 1_000;
  static final int DEFAULT_MAX_FIELD_CHARS = 1_024 * 1_024;
  private static final int READ_BUFFER_SIZE = 64 * 1024;

  static final SdbImportLimits DEFAULT =
      new SdbImportLimits(
          DEFAULT_MAX_DIRECTORY_DEPTH,
          DEFAULT_MAX_XML_FILES,
          DEFAULT_MAX_FILE_BYTES,
          DEFAULT_MAX_ELEMENT_DEPTH,
          DEFAULT_MAX_RECORDS_PER_FILE,
          DEFAULT_MAX_FIELDS_PER_ROW,
          DEFAULT_MAX_FIELD_CHARS);

  SdbImportLimits {
    if (maxDirectoryDepth <= 0
        || maxXmlFiles <= 0
        || maxFileBytes <= 0L
        || maxElementDepth <= 0
        || maxRecordsPerFile <= 0
        || maxFieldsPerRow <= 0
        || maxFieldChars <= 0) {
      throw new IllegalArgumentException("SDB 导入上限参数必须全部为正数");
    }
  }

  static byte[] readRegularFileBytes(Path safeFile, long maxBytes) throws IOException {
    if (maxBytes <= 0L) {
      throw new IllegalArgumentException("单文件字节上限必须为正数: " + maxBytes);
    }
    try (var input = Files.newInputStream(safeFile, LinkOption.NOFOLLOW_LINKS)) {
      BasicFileAttributes attrs =
          Files.readAttributes(safeFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (attrs.size() > maxBytes) {
        throw new IllegalArgumentException(
            "SDB 文件体积超出上限: " + safeFile.getFileName() + " (" + attrs.size() + " > " + maxBytes + " bytes)");
      }
      int initialCapacity = (int) Math.min(Math.max(attrs.size(), 256L), READ_BUFFER_SIZE);
      var output = new ByteArrayOutputStream(initialCapacity);
      byte[] buffer = new byte[READ_BUFFER_SIZE];
      long total = 0L;
      int read;
      while ((read = input.read(buffer)) != -1) {
        total += read;
        if (total > maxBytes) {
          throw new IllegalArgumentException(
              "SDB 文件流式读取超出上限: " + safeFile.getFileName() + " (>" + maxBytes + " bytes)");
        }
        output.write(buffer, 0, read);
      }
      return output.toByteArray();
    }
  }

  static Path resolveRealRoot(Path directory) {
    if (directory == null) {
      throw new IllegalArgumentException("SDB 目录不能为空");
    }
    Path normalized = directory.toAbsolutePath().normalize();
    if (!Files.isDirectory(normalized)) {
      throw new IllegalArgumentException("不是目录: " + normalized);
    }
    try {
      Path realRoot = normalized.toRealPath();
      if (!Files.isDirectory(realRoot, LinkOption.NOFOLLOW_LINKS)) {
        throw new IllegalArgumentException("不是目录: " + realRoot);
      }
      return realRoot;
    } catch (IOException failure) {
      throw new IllegalArgumentException("无法解析真实目录: " + normalized, failure);
    }
  }

  List<Path> collectXmlFiles(Path realRoot) {
    List<Path> files = new ArrayList<>();
    try (Stream<Path> walk = Files.walk(realRoot, maxDirectoryDepth + 1)) {
      for (Path path : (Iterable<Path>) walk::iterator) {
        collectXmlCandidate(realRoot, path, files);
      }
    } catch (IOException | UncheckedIOException failure) {
      throw new IllegalStateException("枚举目录失败: " + realRoot, failure);
    }
    Collections.sort(files);
    return files;
  }

  private void collectXmlCandidate(Path realRoot, Path path, List<Path> files) throws IOException {
    if (Files.isSymbolicLink(path)) {
      throw new IllegalArgumentException("SDB 目录不允许符号链接: " + path);
    }
    int depth = path.equals(realRoot) ? 0 : realRoot.relativize(path).getNameCount();
    if (depth > maxDirectoryDepth) {
      throw new IllegalArgumentException("SDB 目录深度超出上限: " + depth + " > " + maxDirectoryDepth);
    }
    if (!isXmlRegularFile(path)) {
      return;
    }
    if (files.size() >= maxXmlFiles) {
      throw new IllegalArgumentException("SDB XML 文件总数超出上限: > " + maxXmlFiles);
    }
    files.add(verifySafeFile(realRoot, path));
  }

  private static boolean isXmlRegularFile(Path path) {
    return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
        && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xml");
  }

  static Path verifySafeFile(Path realRoot, Path file) throws IOException {
    if (Files.isSymbolicLink(file)) {
      throw new IllegalArgumentException("SDB 源文件不允许符号链接: " + file);
    }
    Path realFile = file.toRealPath();
    if (!realFile.startsWith(realRoot)
        || !Files.isRegularFile(realFile, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("SDB 源文件越界或非常规文件: " + file);
    }
    return realFile;
  }
}
