// 【职责】提供 launcher.key 无符号链接、常规文件、有界字节、POSIX 0600 权限与无控制字符的安全读取胶囊。
// 【上下游】供 LauncherApi.java:L135-L140 替换无防护 Files.readString 调用，返回已校验并去首尾空白的控制密钥。
// 【线程/不变量】无状态纯静态方法，线程安全；强约束祖先与目标非符号链接、常规文件、<=4096 字节、属主独占及长度 >=40。
// 【验证入口】执行 server-source/build.py 后运行 org.jfzr.redteam.fuzz.L075_LauncherKeyFileGuardTest 验证全部正反例。
package org.jfzr.redteam.guards;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Set;

/**
 * L075 安全防线胶囊：为启动器控制密钥文件（launcher.key）提供无符号链接、有界大小、属主权限与单行无控制字符校验。
 */
public final class L075_LauncherKeyFileGuard {
  public static final int MAX_KEY_BYTES = 4096;
  public static final int MIN_KEY_LENGTH = 40;

  private static final System.Logger LOG = System.getLogger(L075_LauncherKeyFileGuard.class.getName());
  private static final Set<PosixFilePermission> FORBIDDEN_POSIX_PERMISSIONS =
      EnumSet.of(
          PosixFilePermission.GROUP_READ,
          PosixFilePermission.GROUP_WRITE,
          PosixFilePermission.GROUP_EXECUTE,
          PosixFilePermission.OTHERS_READ,
          PosixFilePermission.OTHERS_WRITE,
          PosixFilePermission.OTHERS_EXECUTE);

  private L075_LauncherKeyFileGuard() {}

  /**
   * 安全读取启动器密钥文件：校验祖先目录与目标无符号链接、常规文件、大小 <= 4096 字节、POSIX 属主权限与单行无控制字符。
   */
  public static String readBoundedSecretFile(Path keyPath) throws IOException {
    Path normalized = normalizeAndValidatePath(keyPath);
    validateNoSymlinkAncestors(normalized);
    validateRegularBoundedTarget(normalized);
    validatePosixOwnerOnlyPermissions(normalized);
    byte[] rawBytes = readBoundedBytesNoFollow(normalized, MAX_KEY_BYTES);
    String decoded = decodeStrictUtf8(rawBytes);
    return extractAndValidateSecret(decoded);
  }

  private static Path normalizeAndValidatePath(Path keyPath) throws IOException {
    if (keyPath == null) {
      throw new IOException("Launcher key path must not be null");
    }
    String raw = keyPath.toString();
    if (raw.isEmpty() || containsAnyIsoControl(raw)) {
      throw new IOException("Launcher key path is invalid");
    }
    Path normalized = keyPath.toAbsolutePath().normalize();
    if (normalized.getRoot() == null || normalized.getParent() == null) {
      throw new IOException("Launcher key path must include a parent directory");
    }
    return normalized;
  }

  private static void validateNoSymlinkAncestors(Path normalized) throws IOException {
    Path parent = normalized.getParent();
    Path cursor = parent.getRoot();
    BasicFileAttributes rootAttrs =
        Files.readAttributes(cursor, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (rootAttrs.isSymbolicLink() || !rootAttrs.isDirectory()) {
      throw new IOException("Launcher key ancestor path is unsafe");
    }
    for (Path segment : parent) {
      cursor = cursor.resolve(segment);
      BasicFileAttributes attrs =
          Files.readAttributes(cursor, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
        throw new IOException("Launcher key ancestor path is unsafe");
      }
    }
  }

  private static void validateRegularBoundedTarget(Path normalized) throws IOException {
    BasicFileAttributes attrs =
        Files.readAttributes(normalized, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
      throw new IOException("Launcher key target must be a regular file");
    }
    if (attrs.size() > MAX_KEY_BYTES) {
      throw new IOException("Launcher key file exceeds maximum allowed size");
    }
  }

  private static void validatePosixOwnerOnlyPermissions(Path normalized) throws IOException {
    PosixFileAttributeView posixView =
        Files.getFileAttributeView(normalized, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    if (posixView == null) {
      return;
    }
    PosixFileAttributes posixAttrs;
    try {
      posixAttrs =
          Files.readAttributes(normalized, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    } catch (UnsupportedOperationException nonPosix) {
      LOG.log(System.Logger.Level.DEBUG, "POSIX permissions not supported on launcher key filesystem");
      return;
    }
    for (PosixFilePermission permission : posixAttrs.permissions()) {
      if (FORBIDDEN_POSIX_PERMISSIONS.contains(permission)) {
        throw new IOException("Launcher key file permissions must restrict group and other access");
      }
    }
  }

  private static byte[] readBoundedBytesNoFollow(Path normalized, int maxBytes) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 512));
    byte[] buffer = new byte[1024];
    int total = 0;
    try (InputStream in = Files.newInputStream(normalized, LinkOption.NOFOLLOW_LINKS)) {
      while (true) {
        int remaining = (maxBytes + 1) - total;
        int read = in.read(buffer, 0, Math.min(buffer.length, remaining));
        if (read < 0) {
          return out.toByteArray();
        }
        total += read;
        if (total > maxBytes) {
          throw new IOException("Launcher key file exceeds maximum allowed size");
        }
        out.write(buffer, 0, read);
      }
    }
  }

  private static String decodeStrictUtf8(byte[] rawBytes) throws IOException {
    CharsetDecoder decoder =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
    try {
      return decoder.decode(ByteBuffer.wrap(rawBytes)).toString();
    } catch (CharacterCodingException invalidUtf8) {
      throw new IOException("Launcher key file contains invalid UTF-8 sequence", invalidUtf8);
    }
  }

  private static String extractAndValidateSecret(String decoded) throws IOException {
    if (containsNonNewlineIsoControl(decoded)) {
      throw new IOException("Launcher key contains forbidden control characters");
    }
    String secret = decoded.trim();
    if (containsAnyIsoControl(secret)) {
      throw new IOException("Launcher key body must be a single line without control characters");
    }
    if (secret.length() < MIN_KEY_LENGTH) {
      throw new IllegalStateException("Invalid launcher control key");
    }
    return secret;
  }

  private static boolean containsAnyIsoControl(String text) {
    return text.codePoints().anyMatch(Character::isISOControl);
  }

  private static boolean containsNonNewlineIsoControl(String text) {
    return text.codePoints().anyMatch(cp -> Character.isISOControl(cp) && cp != '\r' && cp != '\n');
  }
}
