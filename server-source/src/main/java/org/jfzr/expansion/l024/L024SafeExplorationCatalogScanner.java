/* 【模块职责】零信任扫描探索资源根目录，拒绝符号链接逃逸与根越界并构建不可变玩家特效白名单与安全回退表。
 * 【上游入口与下游输出】读取 Resource/AppleMain/Effect 与 Resource/Common/Database/Stage，输出不可变 ScanCatalog 给 L024ExplorationEffectGuard。
 * 【线程模型与不变量】扫描后所有集合完全不可变、线程安全；绝不跟随符号链接、绝不修改原版资源、绝不泄露服务器真实绝对路径。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持原版宽字符 XML 解析语义与根边界校验，修改后运行 L024ExplorationCatalogGuardTest 验证。
 */

package org.jfzr.expansion.l024;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.feature.zenith.ExplorationEffectCatalogService;

public final class L024SafeExplorationCatalogScanner {
  private static final String SUFFIX = ".effectInfo";
  private static final Pattern EFFECT_REF =
      Pattern.compile("([A-Za-z0-9_.:/\\\\-]+\\.effectInfo)", Pattern.CASE_INSENSITIVE);
  public static final long MAX_STAGE_FILE_BYTES = 16L * 1024L * 1024L;
  private static final int EFFECT_SCAN_DEPTH = 6;
  private static final int STAGE_SCAN_DEPTH = 3;

  public record ScanCatalog(
      int scannedStages,
      int indexedPlayerEffects,
      int missingRefs,
      int rejectedSymlinks,
      int rejectedBoundaryEscapes,
      int rejectedNonPlayerEffects,
      int rejectedUnsafeRefs,
      Set<String> playerAllowedEffectNames,
      Set<String> playerAllowedEffectPaths,
      Map<String, String> canonicalEffectByLowerPath,
      Map<String, String> fallbackByRef,
      Map<String, String> fallbackByLowerRef,
      List<ExplorationEffectCatalogService.FallbackBinding> bindings) {
    public static ScanCatalog empty() {
      return new ScanCatalog(
          0, 0, 0, 0, 0, 0, 0,
          Set.of(), Set.of(), Map.of(), Map.of(), Map.of(), List.of());
    }
  }

  private static final class ScanCounters {
    int rejectedSymlinks;
    int rejectedBoundaryEscapes;
    int rejectedNonPlayerEffects;
    int rejectedUnsafeRefs;
  }

  private L024SafeExplorationCatalogScanner() {}

  public static ScanCatalog scan(Path resourceRoot) throws IOException {
    if (resourceRoot == null) {
      throw new IllegalArgumentException("Resource root must not be null");
    }
    Path realRoot = resourceRoot.toRealPath();
    if (!Files.isDirectory(realRoot, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("Resource root is not a directory");
    }
    ScanCounters counters = new ScanCounters();
    Set<String> playerNames = new LinkedHashSet<>();
    Set<String> playerPaths = new LinkedHashSet<>();
    Map<String, String> canonicalByLowerPath = new LinkedHashMap<>();
    scanEffectDirectory(realRoot, counters, playerNames, playerPaths, canonicalByLowerPath);

    List<ExplorationEffectCatalogService.FallbackBinding> bindings = new ArrayList<>();
    Map<String, String> fallback = new LinkedHashMap<>();
    Map<String, String> fallbackLower = new LinkedHashMap<>();
    int scannedStages = scanStageDirectory(
        realRoot, counters, canonicalByLowerPath, fallback, fallbackLower, bindings);

    return new ScanCatalog(
        scannedStages,
        canonicalByLowerPath.size(),
        bindings.size(),
        counters.rejectedSymlinks,
        counters.rejectedBoundaryEscapes,
        counters.rejectedNonPlayerEffects,
        counters.rejectedUnsafeRefs,
        Set.copyOf(playerNames),
        Set.copyOf(playerPaths),
        Map.copyOf(canonicalByLowerPath),
        Map.copyOf(fallback),
        Map.copyOf(fallbackLower),
        List.copyOf(bindings));
  }

  private static void scanEffectDirectory(
      Path realRoot, ScanCounters counters, Set<String> playerNames,
      Set<String> playerPaths, Map<String, String> canonicalByLowerPath) throws IOException {
    Path effectRoot = realRoot.resolve("AppleMain").resolve("Effect");
    Path verifiedRoot = verifyContainedDirectory(realRoot, effectRoot, counters);
    if (verifiedRoot == null) {
      return;
    }
    Path realAppleMain = realRoot.resolve("AppleMain").toRealPath();
    if (!realAppleMain.startsWith(realRoot)) {
      counters.rejectedBoundaryEscapes++;
      return;
    }
    List<Path> safeFiles = collectSafeFiles(realRoot, verifiedRoot, EFFECT_SCAN_DEPTH, counters);
    for (Path file : safeFiles) {
      indexEffectFile(realAppleMain, file, counters, playerNames, playerPaths, canonicalByLowerPath);
    }
  }

  private static void indexEffectFile(
      Path realAppleMain, Path realFile, ScanCounters counters,
      Set<String> playerNames, Set<String> playerPaths, Map<String, String> canonicalByLowerPath) {
    String lowerName = realFile.getFileName().toString().toLowerCase(Locale.ROOT);
    if (!lowerName.endsWith(".effectinfo") && !lowerName.endsWith(".xml")) {
      return;
    }
    Path relPath = realAppleMain.relativize(realFile);
    String relative = relPath.toString().replace('\\', '/');
    if (relPath.isAbsolute() || "..".equals(relative) || relative.startsWith("../")) {
      counters.rejectedBoundaryEscapes++;
      return;
    }
    if (!L024EffectPathPolicy.isPlayerAllowedEffect(relative)) {
      counters.rejectedNonPlayerEffects++;
      return;
    }
    String lowerRelative = relative.toLowerCase(Locale.ROOT);
    playerNames.add(lowerName);
    playerPaths.add(lowerRelative);
    canonicalByLowerPath.putIfAbsent(lowerRelative, relative);
  }

  private static int scanStageDirectory(
      Path realRoot, ScanCounters counters, Map<String, String> canonicalByLowerPath,
      Map<String, String> fallback, Map<String, String> fallbackLower,
      List<ExplorationEffectCatalogService.FallbackBinding> bindings) throws IOException {
    Path stageRoot = realRoot.resolve("Common").resolve("Database").resolve("Stage");
    Path verifiedRoot = verifyContainedDirectory(realRoot, stageRoot, counters);
    if (verifiedRoot == null) {
      return 0;
    }
    List<Path> stageFiles = collectSafeFiles(realRoot, verifiedRoot, STAGE_SCAN_DEPTH, counters);
    int scanned = 0;
    for (Path stage : stageFiles) {
      if (!stage.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xml")) {
        continue;
      }
      if (!isSafeRegularFileInsideRoot(realRoot, stage, counters)) {
        continue;
      }
      scanned++;
      inspectStageFile(stage, counters, canonicalByLowerPath, fallback, fallbackLower, bindings);
    }
    return scanned;
  }

  private static Path verifyContainedDirectory(
      Path realRoot, Path candidate, ScanCounters counters) {
    if (!candidate.startsWith(realRoot)) {
      counters.rejectedBoundaryEscapes++;
      return null;
    }
    if (candidate.equals(realRoot)) {
      return realRoot;
    }
    Path current = realRoot;
    for (Path segment : realRoot.relativize(candidate)) {
      current = verifySingleDirectoryStep(realRoot, current.resolve(segment), counters);
      if (current == null) {
        return null;
      }
    }
    return current;
  }

  private static Path verifySingleDirectoryStep(
      Path realRoot, Path stepPath, ScanCounters counters) {
    if (!Files.exists(stepPath, LinkOption.NOFOLLOW_LINKS)) {
      return null;
    }
    if (Files.isSymbolicLink(stepPath)) {
      counters.rejectedSymlinks++;
      return null;
    }
    try {
      Path realStep = stepPath.toRealPath();
      if (!realStep.startsWith(realRoot)
          || !Files.isDirectory(realStep, LinkOption.NOFOLLOW_LINKS)) {
        counters.rejectedBoundaryEscapes++;
        return null;
      }
      return realStep;
    } catch (IOException e) {
      counters.rejectedBoundaryEscapes++;
      return null;
    }
  }

  private static List<Path> collectSafeFiles(
      Path realRoot, Path startDir, int maxDepth, ScanCounters counters) throws IOException {
    List<Path> files = new ArrayList<>();
    Files.walkFileTree(
        startDir,
        EnumSet.noneOf(FileVisitOption.class),
        maxDepth,
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
            if (attrs.isSymbolicLink()) {
              counters.rejectedSymlinks++;
              return FileVisitResult.SKIP_SUBTREE;
            }
            return isWithinRoot(realRoot, dir, counters)
                ? FileVisitResult.CONTINUE
                : FileVisitResult.SKIP_SUBTREE;
          }

          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
            if (attrs.isSymbolicLink()) {
              counters.rejectedSymlinks++;
              return FileVisitResult.CONTINUE;
            }
            if (!attrs.isRegularFile()) {
              return FileVisitResult.CONTINUE;
            }
            Path realFile = resolveWithinRoot(realRoot, file, counters);
            if (realFile != null) {
              files.add(realFile);
            }
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult visitFileFailed(Path file, IOException exc) {
            counters.rejectedBoundaryEscapes++;
            return FileVisitResult.CONTINUE;
          }
        });
    return files;
  }

  private static boolean isWithinRoot(Path realRoot, Path candidate, ScanCounters counters) {
    return resolveWithinRoot(realRoot, candidate, counters) != null;
  }

  private static Path resolveWithinRoot(Path realRoot, Path candidate, ScanCounters counters) {
    try {
      Path resolved = candidate.toRealPath();
      if (!resolved.startsWith(realRoot)) {
        counters.rejectedBoundaryEscapes++;
        return null;
      }
      return resolved;
    } catch (IOException e) {
      counters.rejectedBoundaryEscapes++;
      return null;
    }
  }

  private static boolean isSafeRegularFileInsideRoot(
      Path realRoot, Path file, ScanCounters counters) {
    if (Files.isSymbolicLink(file)) {
      counters.rejectedSymlinks++;
      return false;
    }
    Path resolved = resolveWithinRoot(realRoot, file, counters);
    return resolved != null && Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS);
  }

  private static void inspectStageFile(
      Path realStage, ScanCounters counters, Map<String, String> canonicalByLowerPath,
      Map<String, String> fallback, Map<String, String> fallbackLower,
      List<ExplorationEffectCatalogService.FallbackBinding> bindings) throws IOException {
    long fileSize;
    try {
      fileSize = Files.size(realStage);
    } catch (IOException e) {
      counters.rejectedUnsafeRefs++;
      return;
    }
    if (fileSize > MAX_STAGE_FILE_BYTES) {
      counters.rejectedUnsafeRefs++;
      return;
    }
    byte[] raw = Files.readAllBytes(realStage);
    Charset encoding = stageEncoding(raw);
    if (!hasEffectSuffix(raw, encoding)) {
      return;
    }
    String content = new String(raw, encoding);
    Matcher match = EFFECT_REF.matcher(content);
    for (int dot = nextEffectDot(content, 0); dot >= 0; dot = nextEffectDot(content, dot + 1)) {
      int start = findRefStart(content, dot);
      if (start < dot && match.region(start, content.length()).lookingAt()) {
        rememberSanitizedBinding(
            realStage, match.group(1), counters, canonicalByLowerPath, fallback, fallbackLower,
            bindings);
        dot = match.end() - 1;
      }
    }
  }

  private static int findRefStart(String content, int dot) {
    int start = dot;
    while (start > 0 && isCandidatePathChar(content.charAt(start - 1))) {
      start--;
    }
    return start;
  }

  private static void rememberSanitizedBinding(
      Path realStage, String rawRef, ScanCounters counters,
      Map<String, String> canonicalByLowerPath,
      Map<String, String> fallback, Map<String, String> fallbackLower,
      List<ExplorationEffectCatalogService.FallbackBinding> bindings) {
    L024EffectPathPolicy.SanitizeResult sanitized = L024EffectPathPolicy.sanitizeRef(rawRef);
    if (!sanitized.valid()) {
      counters.rejectedUnsafeRefs++;
      return;
    }
    if (!L024EffectPathPolicy.isPlayerAllowedEffect(sanitized.normalizedPath())) {
      counters.rejectedNonPlayerEffects++;
      return;
    }
    String normalized = sanitized.normalizedPath();
    String lowerKey = normalized.toLowerCase(Locale.ROOT);
    if (canonicalByLowerPath.containsKey(lowerKey)) {
      return;
    }
    if (fallbackLower.putIfAbsent(lowerKey, L024EffectPathPolicy.FALLBACK_EFFECT) == null) {
      fallback.put(normalized, L024EffectPathPolicy.FALLBACK_EFFECT);
      bindings.add(new ExplorationEffectCatalogService.FallbackBinding(
          realStage.getFileName().toString(), normalized, L024EffectPathPolicy.FALLBACK_EFFECT));
    }
  }

  private static Charset stageEncoding(byte[] raw) {
    if (raw.length < Integer.BYTES) {
      return StandardCharsets.ISO_8859_1;
    }
    int first = ByteBuffer.wrap(raw).getInt();
    if (first == 0xfffe0000 || first == 0x3c000000) {
      return Charset.forName("UTF-32LE");
    }
    if (first == 0x0000feff || first == 0x0000003c) {
      return Charset.forName("UTF-32BE");
    }
    return switch (first >>> 16) {
      case 0xfffe, 0xfeff -> StandardCharsets.UTF_16;
      case 0x3c00 -> StandardCharsets.UTF_16LE;
      case 0x003c -> StandardCharsets.UTF_16BE;
      default -> StandardCharsets.ISO_8859_1;
    };
  }

  private static boolean hasEffectSuffix(byte[] raw, Charset encoding) {
    int width = 1;
    int offset = 0;
    switch (encoding.name()) {
      case "UTF-16LE" -> width = 2;
      case "UTF-16BE" -> {
        width = 2;
        offset = 1;
      }
      case "UTF-16" -> {
        width = 2;
        offset = raw[0] == (byte) 0xff ? 0 : 1;
      }
      case "UTF-32LE" -> width = 4;
      case "UTF-32BE" -> {
        width = 4;
        offset = 3;
      }
      default -> {}
    }
    String suffix = ".effectinfo";
    int limit = raw.length - (suffix.length() - 1) * width;
    for (int index = offset; index < limit; index += width) {
      if (raw[index] == '.' && matchesSuffix(raw, index, width, suffix)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesSuffix(byte[] raw, int index, int width, String suffix) {
    for (int match = 1; match < suffix.length(); match++) {
      if ((raw[index + match * width] | 32) != suffix.charAt(match)) {
        return false;
      }
    }
    return true;
  }

  private static boolean isCandidatePathChar(char ch) {
    return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
        || (ch >= '0' && ch <= '9') || "_.:/\\-".indexOf(ch) >= 0;
  }

  private static int nextEffectDot(String text, int from) {
    for (int dot = text.indexOf('.', from); dot >= 0; dot = text.indexOf('.', dot + 1)) {
      if (text.regionMatches(true, dot, SUFFIX, 0, SUFFIX.length())) {
        return dot;
      }
    }
    return -1;
  }
}
