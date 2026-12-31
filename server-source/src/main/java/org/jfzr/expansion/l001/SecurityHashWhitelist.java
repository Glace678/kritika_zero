// 【模块职责】维护不可变资源与 DLL 哈希白名单注册表，并校验 0x35DF 与 0xA14C 指纹。
// 【上游入口与下游输出】从外部只读配置或构建器加载快照，校验客户端上报路径与哈希并输出 Signal。
// 【线程模型与不变量】构建后内部映射与集合深度不可变，查询无锁线程安全，仅接受合法 32/64 位十六进制哈希。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整未知模块策略或路径规范化后运行 L001DriftAndWhitelistTest 回归。

package org.jfzr.expansion.l001;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.Signal.Kind;

/**
 * Immutable whitelist registry for {@code 0x35DF CheckResourceHash} and
 * {@code 0xA14C CheckDllHash}.
 */
public final class SecurityHashWhitelist {
  public static final int OPCODE_CHECK_RESOURCE_HASH = 0x35DF;
  public static final int OPCODE_CHECK_DLL_HASH = 0xA14C;

  private static final int QUARANTINE_WEIGHT = 85;
  private static final int HARD_SUSPEND_WEIGHT = 100;

  public enum UnknownDllPolicy {
    QUARANTINE,
    AUTO_SUSPEND
  }

  private final Map<String, Set<String>> resourceHashes;
  private final Map<String, Set<String>> dllHashes;
  private final UnknownDllPolicy unknownDllPolicy;

  private SecurityHashWhitelist(
      Map<String, Set<String>> resourceHashes,
      Map<String, Set<String>> dllHashes,
      UnknownDllPolicy unknownDllPolicy) {
    this.resourceHashes = deepImmutableCopy(resourceHashes);
    this.dllHashes = deepImmutableCopy(dllHashes);
    this.unknownDllPolicy = Objects.requireNonNull(unknownDllPolicy, "unknownDllPolicy");
  }

  public static Builder builder() {
    return new Builder();
  }

  public static SecurityHashWhitelist loadFromFile(
      Path configPath, UnknownDllPolicy unknownDllPolicy) throws IOException {
    Objects.requireNonNull(configPath, "configPath");
    List<String> lines = Files.readAllLines(configPath, StandardCharsets.UTF_8);
    return loadFromLines(lines, unknownDllPolicy);
  }

  public static SecurityHashWhitelist loadFromLines(
      List<String> lines, UnknownDllPolicy unknownDllPolicy) {
    Objects.requireNonNull(lines, "lines");
    Builder builder = builder().unknownDllPolicy(unknownDllPolicy);
    for (int index = 0; index < lines.size(); index++) {
      parseConfigLine(lines.get(index), index + 1, builder);
    }
    return builder.build();
  }

  public Map<String, Set<String>> resourceSnapshot() {
    return resourceHashes;
  }

  public Map<String, Set<String>> dllSnapshot() {
    return dllHashes;
  }

  public UnknownDllPolicy unknownDllPolicy() {
    return unknownDllPolicy;
  }

  public Signal verifyResourceHash(String rawPath, String rawHash) {
    String normalizedPath = normalizePath(rawPath);
    if (normalizedPath.isEmpty()) {
      return Signal.OK;
    }
    Set<String> allowedHashes = resourceHashes.get(normalizedPath);
    if (allowedHashes == null) {
      return Signal.OK;
    }
    String normalizedHash = tryNormalizeHash(rawHash);
    if (normalizedHash != null && allowedHashes.contains(normalizedHash)) {
      return Signal.OK;
    }
    return hardTamperSignal();
  }

  public Signal verifyDllHash(String rawModuleOrPath, String rawHash) {
    String normalizedPath = normalizePath(rawModuleOrPath);
    if (normalizedPath.isEmpty()) {
      return unknownDllSignal();
    }
    Set<String> allowedHashes = resolveDllAllowedHashes(normalizedPath);
    if (allowedHashes == null) {
      return unknownDllSignal();
    }
    String normalizedHash = tryNormalizeHash(rawHash);
    if (normalizedHash != null && allowedHashes.contains(normalizedHash)) {
      return Signal.OK;
    }
    return hardTamperSignal();
  }

  public static String normalizePath(String rawPath) {
    if (rawPath == null) {
      return "";
    }
    String trimmed = rawPath.trim();
    if (trimmed.isEmpty()) {
      return "";
    }
    String replaced = trimmed.replace('\\', '/');
    StringBuilder collapsed = new StringBuilder(replaced.length());
    boolean previousSlash = false;
    for (int i = 0; i < replaced.length(); i++) {
      char ch = replaced.charAt(i);
      if (ch == '/') {
        if (!previousSlash) {
          collapsed.append('/');
          previousSlash = true;
        }
      } else {
        collapsed.append(ch);
        previousSlash = false;
      }
    }
    String result = stripLeadingPrefix(collapsed.toString());
    return result.toLowerCase(Locale.ROOT);
  }

  public static String normalizeHash(String rawHash) {
    String normalized = tryNormalizeHash(rawHash);
    if (normalized == null) {
      throw new IllegalArgumentException("hash must be 32 or 64 hexadecimal characters");
    }
    return normalized;
  }

  private Set<String> resolveDllAllowedHashes(String normalizedPath) {
    Set<String> exact = dllHashes.get(normalizedPath);
    if (exact != null) {
      return exact;
    }
    int slashIndex = normalizedPath.lastIndexOf('/');
    if (slashIndex >= 0 && slashIndex + 1 < normalizedPath.length()) {
      return dllHashes.get(normalizedPath.substring(slashIndex + 1));
    }
    return null;
  }

  private Signal unknownDllSignal() {
    if (unknownDllPolicy == UnknownDllPolicy.AUTO_SUSPEND) {
      return hardTamperSignal();
    }
    return new Signal(Kind.RESOURCE, QUARANTINE_WEIGHT, 1.0, 0.0, false);
  }

  private static Signal hardTamperSignal() {
    return new Signal(Kind.RESOURCE, HARD_SUSPEND_WEIGHT, 1.0, 0.0, true);
  }

  private static String stripLeadingPrefix(String value) {
    String current = value;
    while (current.startsWith("./") || current.startsWith("/")) {
      current = current.startsWith("./") ? current.substring(2) : current.substring(1);
    }
    return current;
  }

  private static String tryNormalizeHash(String rawHash) {
    if (rawHash == null) {
      return null;
    }
    String trimmed = rawHash.trim().toLowerCase(Locale.ROOT);
    int length = trimmed.length();
    if (length != 32 && length != 64) {
      return null;
    }
    for (int i = 0; i < length; i++) {
      char ch = trimmed.charAt(i);
      boolean digit = ch >= '0' && ch <= '9';
      boolean hexLetter = ch >= 'a' && ch <= 'f';
      if (!digit && !hexLetter) {
        return null;
      }
    }
    return trimmed;
  }

  private static void parseConfigLine(String rawLine, int lineNumber, Builder builder) {
    if (rawLine == null) {
      return;
    }
    String trimmed = rawLine.trim();
    if (trimmed.isEmpty() || trimmed.startsWith("#")) {
      return;
    }
    String[] parts = trimmed.split("\\|", -1);
    if (parts.length != 3) {
      throw new IllegalArgumentException("invalid whitelist entry at line " + lineNumber);
    }
    String category = parts[0].trim().toLowerCase(Locale.ROOT);
    String path = parts[1].trim();
    String[] hashes = parts[2].split(",");
    for (String hash : hashes) {
      addByCategory(builder, category, path, hash, lineNumber);
    }
  }

  private static void addByCategory(
      Builder builder, String category, String path, String hash, int lineNumber) {
    if ("resource".equals(category) || "res".equals(category)) {
      builder.addResourceHash(path, hash);
      return;
    }
    if ("dll".equals(category) || "module".equals(category)) {
      builder.addDllHash(path, hash);
      return;
    }
    throw new IllegalArgumentException(
        "unknown whitelist category '" + category + "' at line " + lineNumber);
  }

  private static Map<String, Set<String>> deepImmutableCopy(Map<String, Set<String>> source) {
    Map<String, Set<String>> copy = new LinkedHashMap<>();
    for (Map.Entry<String, Set<String>> entry : source.entrySet()) {
      copy.put(entry.getKey(), Set.copyOf(entry.getValue()));
    }
    return Map.copyOf(copy);
  }

  public static final class Builder {
    private final Map<String, Set<String>> resources = new LinkedHashMap<>();
    private final Map<String, Set<String>> dlls = new LinkedHashMap<>();
    private UnknownDllPolicy unknownDllPolicy = UnknownDllPolicy.QUARANTINE;

    public Builder unknownDllPolicy(UnknownDllPolicy policy) {
      this.unknownDllPolicy = Objects.requireNonNull(policy, "policy");
      return this;
    }

    public Builder addResourceHash(String rawPath, String rawHash) {
      addEntry(resources, rawPath, rawHash);
      return this;
    }

    public Builder addDllHash(String rawModuleOrPath, String rawHash) {
      addEntry(dlls, rawModuleOrPath, rawHash);
      return this;
    }

    public SecurityHashWhitelist build() {
      return new SecurityHashWhitelist(resources, dlls, unknownDllPolicy);
    }

    private static void addEntry(
        Map<String, Set<String>> target, String rawPath, String rawHash) {
      String normalizedPath = normalizePath(rawPath);
      if (normalizedPath.isEmpty()) {
        throw new IllegalArgumentException("whitelist path must not be blank");
      }
      String normalizedHash = normalizeHash(rawHash);
      target.computeIfAbsent(normalizedPath, unused -> new LinkedHashSet<>()).add(normalizedHash);
    }
  }
}
