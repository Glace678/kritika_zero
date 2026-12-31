/* 【模块职责】提供探索特效引用的路径规范化清洗与玩家白名单前缀策略，阻断路径穿越与非玩家特效注入。
 * 【上游入口与下游输出】被 L024SafeExplorationCatalogScanner 与 L024ExplorationEffectGuard 只读调用，输出不可变校验结果。
 * 【线程模型与不变量】纯无状态工具类，线程安全；绝不放行 `..`、驱动器前缀、前导 `/`、空字节及 Boss/怪物/GM 前缀。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持 FALLBACK_EFFECT 与原版常量一致，修改后运行 L024ExplorationCatalogGuardTest 验证。
 */

package org.jfzr.expansion.l024;

import java.util.Locale;
import java.util.Set;

public final class L024EffectPathPolicy {
  public static final String FALLBACK_EFFECT = "Effect/Common/Zenith_SafeFallback_Aura.effectInfo";
  private static final String EFFECT_SUFFIX = ".effectinfo";
  private static final int MAX_REF_LENGTH = 260;

  private static final Set<String> FORBIDDEN_TOKENS = Set.of(
      "boss", "mon", "monster", "mob", "npc", "enemy", "raid", "raidboss", "worldboss",
      "gm", "admin", "debug", "system", "trap", "hazard");

  public record SanitizeResult(
      boolean valid, String normalizedPath, String lowerFileName, String rejectionCode) {
    public static SanitizeResult ok(String normalizedPath, String lowerFileName) {
      return new SanitizeResult(true, normalizedPath, lowerFileName, "");
    }

    public static SanitizeResult rejected(String rejectionCode) {
      return new SanitizeResult(false, "", "", rejectionCode);
    }
  }

  private L024EffectPathPolicy() {}

  public static SanitizeResult sanitizeRef(String rawRef) {
    if (rawRef == null || rawRef.isBlank()) {
      return SanitizeResult.rejected("EMPTY_REF");
    }
    String trimmed = rawRef.strip();
    if (trimmed.length() > MAX_REF_LENGTH) {
      return SanitizeResult.rejected("REF_TOO_LONG");
    }
    if (containsUnsafeControlOrDrive(trimmed)) {
      return SanitizeResult.rejected("UNSAFE_CONTROL_OR_DRIVE");
    }
    String normalized = trimmed.replace('\\', '/');
    if (normalized.startsWith("/") || normalized.endsWith("/")) {
      return SanitizeResult.rejected("LEADING_OR_TRAILING_SLASH");
    }
    if (!hasSafeSegments(normalized)) {
      return SanitizeResult.rejected("PATH_TRAVERSAL_OR_INVALID_SEGMENT");
    }
    String lowerName = extractLowerFileName(normalized);
    if (!lowerName.endsWith(EFFECT_SUFFIX) || lowerName.length() <= EFFECT_SUFFIX.length()) {
      return SanitizeResult.rejected("INVALID_EFFECT_SUFFIX");
    }
    return SanitizeResult.ok(normalized, lowerName);
  }

  public static boolean isPlayerAllowedEffect(String normalizedPath) {
    if (normalizedPath == null || normalizedPath.isBlank()) {
      return false;
    }
    String[] segments = normalizedPath.split("/");
    for (int i = 0; i < segments.length; i++) {
      String seg = segments[i];
      String body = (i == segments.length - 1) ? stripExtension(seg) : seg;
      if (containsForbiddenToken(body)) {
        return false;
      }
    }
    return true;
  }

  public static boolean isFallbackEffect(String normalizedPath) {
    return normalizedPath != null && FALLBACK_EFFECT.equalsIgnoreCase(normalizedPath);
  }

  private static boolean containsUnsafeControlOrDrive(String value) {
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (ch == '\0' || ch < 0x20 || ch == 0x7F || ch == ':') {
        return true;
      }
    }
    return false;
  }

  private static boolean hasSafeSegments(String normalized) {
    String[] segments = normalized.split("/", -1);
    if (segments.length == 0) {
      return false;
    }
    for (String seg : segments) {
      if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg) || !isSafeSegmentChars(seg)) {
        return false;
      }
    }
    return true;
  }

  private static boolean isSafeSegmentChars(String segment) {
    for (int i = 0; i < segment.length(); i++) {
      char ch = segment.charAt(i);
      boolean ok = (ch >= 'a' && ch <= 'z')
          || (ch >= 'A' && ch <= 'Z')
          || (ch >= '0' && ch <= '9')
          || ch == '_' || ch == '-' || ch == '.';
      if (!ok) {
        return false;
      }
    }
    return true;
  }

  private static String extractLowerFileName(String normalized) {
    int slash = normalized.lastIndexOf('/');
    String name = slash >= 0 ? normalized.substring(slash + 1) : normalized;
    return name.toLowerCase(Locale.ROOT);
  }

  private static String stripExtension(String fileName) {
    int dot = fileName.lastIndexOf('.');
    return dot > 0 ? fileName.substring(0, dot) : fileName;
  }

  private static boolean containsForbiddenToken(String segment) {
    int len = segment.length();
    int start = -1;
    for (int i = 0; i <= len; i++) {
      boolean alnum = i < len && isAsciiAlnum(segment.charAt(i));
      if (alnum && start < 0) {
        start = i;
      } else if (!alnum && start >= 0) {
        if (containsForbiddenCamelToken(segment.substring(start, i))) {
          return true;
        }
        start = -1;
      }
    }
    return false;
  }

  private static boolean containsForbiddenCamelToken(String word) {
    int start = 0;
    for (int i = 1; i < word.length(); i++) {
      if (isCamelBoundary(word, i)) {
        if (isForbiddenWordToken(word.substring(start, i))) {
          return true;
        }
        start = i;
      }
    }
    return isForbiddenWordToken(word.substring(start));
  }

  private static boolean isCamelBoundary(String word, int index) {
    char curr = word.charAt(index);
    if (!Character.isUpperCase(curr)) {
      return false;
    }
    char prev = word.charAt(index - 1);
    if (Character.isLowerCase(prev) || Character.isDigit(prev)) {
      return true;
    }
    return Character.isUpperCase(prev)
        && index + 1 < word.length()
        && Character.isLowerCase(word.charAt(index + 1));
  }

  private static boolean isForbiddenWordToken(String rawToken) {
    String lower = rawToken.toLowerCase(Locale.ROOT);
    if (FORBIDDEN_TOKENS.contains(lower)) {
      return true;
    }
    String stripped = stripTrailingDigits(lower);
    return !stripped.isEmpty() && FORBIDDEN_TOKENS.contains(stripped);
  }

  private static String stripTrailingDigits(String lowerToken) {
    int end = lowerToken.length();
    while (end > 0 && Character.isDigit(lowerToken.charAt(end - 1))) {
      end--;
    }
    return lowerToken.substring(0, end);
  }

  private static boolean isAsciiAlnum(char ch) {
    return (ch >= 'a' && ch <= 'z')
        || (ch >= 'A' && ch <= 'Z')
        || (ch >= '0' && ch <= '9');
  }
}
