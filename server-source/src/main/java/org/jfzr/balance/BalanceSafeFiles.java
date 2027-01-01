// 【模块职责】为离线平衡与审计 CLI 提供无符号链接、常规文件校验与有界读写门禁。
// 【上游入口与下游输出】供 CareerInputs、EconomyWorkbench 与 WorldBalanceAudit 统一调用，阻断符号链接逃逸与无界读取。
// 【线程模型与不变量】无状态静态工具；任何输入与输出路径在打开/创建前先验 NOFOLLOW_LINKS，超限即抛 IOException。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 及 BalanceCliSafeIoRegression、L128EquilibriumRedTeamTest。

package org.jfzr.balance;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Properties;

/**
 * Shared fail-closed file I/O guards for offline balance and audit CLIs.
 * Rejects symbolic links, non-regular files (such as FIFOs), and oversized inputs.
 */
public final class BalanceSafeFiles {
  public static final int MAX_PROPERTIES_BYTES = 256 * 1024;
  public static final int MAX_TSV_BYTES = 16 * 1024 * 1024;
  public static final int MAX_TSV_LINES = 200_000;
  private static final int READ_BUFFER_BYTES = 8 * 1024;

  private BalanceSafeFiles() {}

  public static Properties loadProperties(Path path) throws IOException {
    return loadProperties(path, MAX_PROPERTIES_BYTES);
  }

  public static Properties loadProperties(Path path, int maxBytes) throws IOException {
    byte[] rawBytes = readBoundedRegularFile(path, maxBytes);
    Properties properties = new Properties();
    try (InputStreamReader reader =
        new InputStreamReader(new ByteArrayInputStream(rawBytes), StandardCharsets.UTF_8)) {
      properties.load(reader);
    }
    return properties;
  }

  public static List<String> readBoundedUtf8Lines(Path path, int maxBytes, int maxLines)
      throws IOException {
    if (maxLines <= 0) {
      throw new IllegalArgumentException("maxLines must be positive: " + maxLines);
    }
    byte[] rawBytes = readBoundedRegularFile(path, maxBytes);
    List<String> lines = new ArrayList<>();
    try (BufferedReader reader =
        new BufferedReader(
            new InputStreamReader(new ByteArrayInputStream(rawBytes), StandardCharsets.UTF_8))) {
      for (String line = reader.readLine(); line != null; line = reader.readLine()) {
        if (lines.size() >= maxLines) {
          throw new IOException("File exceeds maximum line limit (" + maxLines + "): " + path);
        }
        lines.add(line);
      }
    }
    return lines;
  }

  public static byte[] readBoundedRegularFile(Path path, int maxBytes) throws IOException {
    Objects.requireNonNull(path, "path");
    if (maxBytes <= 0) {
      throw new IllegalArgumentException("maxBytes must be positive: " + maxBytes);
    }
    rejectSymlinkAncestors(path);
    BasicFileAttributes attrs =
        Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
      throw new IOException("Path must be a regular non-symlink file: " + path);
    }
    if (attrs.size() > maxBytes) {
      throw new IOException("File size exceeds limit (" + maxBytes + " bytes): " + path);
    }
    try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
      return readBoundedBytes(input, maxBytes, path);
    }
  }

  public static void requireRegularDirectory(Path directory) throws IOException {
    Objects.requireNonNull(directory, "directory");
    rejectSymlinkAncestors(directory);
    BasicFileAttributes attrs =
        Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
      throw new IOException("Path must be a regular non-symlink directory: " + directory);
    }
  }

  public static void validateOutputDirectoryPath(Path output) throws IOException {
    Objects.requireNonNull(output, "output");
    Path tmpRoot = resolveSystemTempRoot();
    Path current = output.getRoot();
    for (int index = 0; index < output.getNameCount(); index++) {
      current = current == null ? output.getName(index) : current.resolve(output.getName(index));
      if (isSystemTempPrefix(current, tmpRoot, output)) {
        continue;
      }
      verifyOptionalDirectoryComponent(current);
    }
    verifyOptionalDirectoryComponent(output);
  }

  public static Path prepareOutputDirectory(Path output) throws IOException {
    validateOutputDirectoryPath(output);
    Files.createDirectories(output);
    requireRegularDirectory(output);
    return output;
  }

  public static BufferedWriter newCreateNewUtf8Writer(Path path) throws IOException {
    Objects.requireNonNull(path, "path");
    Path parent = path.getParent();
    if (parent != null) {
      requireRegularDirectory(parent);
    }
    if (Files.isSymbolicLink(path)) {
      throw new IOException("Refusing to write through symbolic link: " + path);
    }
    return Files.newBufferedWriter(
        path,
        StandardCharsets.UTF_8,
        StandardOpenOption.CREATE_NEW,
        StandardOpenOption.WRITE,
        LinkOption.NOFOLLOW_LINKS);
  }

  private static byte[] readBoundedBytes(InputStream input, int maxBytes, Path path)
      throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, READ_BUFFER_BYTES));
    byte[] buffer = new byte[READ_BUFFER_BYTES];
    long total = 0L;
    while (true) {
      int read = input.read(buffer);
      if (read < 0) {
        return out.toByteArray();
      }
      total += read;
      if (total > maxBytes) {
        throw new IOException("File size exceeds limit (" + maxBytes + " bytes): " + path);
      }
      out.write(buffer, 0, read);
    }
  }

  private static void rejectSymlinkAncestors(Path path) throws IOException {
    Path tmpRoot = resolveSystemTempRoot();
    Path current = path.getRoot();
    int ancestorCount = path.getNameCount() - 1;
    for (int index = 0; index < ancestorCount; index++) {
      current = current == null ? path.getName(index) : current.resolve(path.getName(index));
      if (isSystemTempPrefix(current, tmpRoot, path)) {
        continue;
      }
      if (Files.isSymbolicLink(current)) {
        throw new IOException("Path contains symbolic link component: " + current);
      }
    }
  }

  private static void verifyOptionalDirectoryComponent(Path component) throws IOException {
    BasicFileAttributes attrs;
    try {
      attrs = Files.readAttributes(component, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    } catch (NoSuchFileException missing) {
      return;
    }
    if (attrs.isSymbolicLink()) {
      throw new IOException("Output path contains symbolic link: " + component);
    }
    if (!attrs.isDirectory()) {
      throw new IOException("Output path component is not a directory: " + component);
    }
  }

  private static Path resolveSystemTempRoot() {
    String raw = System.getProperty("java.io.tmpdir", "");
    if (raw == null || raw.isBlank()) {
      return null;
    }
    return Path.of(raw).toAbsolutePath().normalize();
  }

  private static boolean isSystemTempPrefix(Path candidate, Path tmpRoot, Path targetPath) {
    if (tmpRoot == null || !targetPath.isAbsolute()) {
      return false;
    }
    return targetPath.normalize().startsWith(tmpRoot) && tmpRoot.startsWith(candidate);
  }
}
