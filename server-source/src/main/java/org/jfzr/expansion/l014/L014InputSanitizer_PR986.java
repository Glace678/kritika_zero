// 【模块职责】兼容转发壳：已收敛至 L014InputSanitizer，保留公开签名防止外部引用断裂。
// 【上下游】全部校验与净化方法直接转发至 L014InputSanitizer（底层委托 org.jfzr.util.TextSanitizer），不再在入库前做 HTML 实体转义。
// 【线程模型与不变量】无状态纯函数转发，线程安全；新代码应直接调用 L014InputSanitizer。
// 【验证入口】执行 L014PetitionFloodAndInjectionTest 与 L014PetitionFloodGuardTest。

package org.jfzr.expansion.l014;

/**
 * Deprecated forwarding shell preserved for compatibility; delegates to {@link L014InputSanitizer}.
 *
 * @deprecated Use {@link L014InputSanitizer} directly.
 */
@Deprecated
public final class L014InputSanitizer_PR986 {
  public static final int MAX_TITLE_LENGTH = L014InputSanitizer.MAX_TITLE_CODE_POINTS;
  public static final int MAX_TARGET_NAME_LENGTH = L014InputSanitizer.MAX_TARGET_NAME_CODE_POINTS;
  public static final int MAX_CONTENT_LENGTH = L014InputSanitizer.MAX_CONTENT_CODE_POINTS;
  public static final int MAX_REASON_LENGTH = L014InputSanitizer.MAX_REASON_CODE_POINTS;
  public static final int MAX_RESOLUTION_LENGTH = L014InputSanitizer.MAX_RESOLUTION_NOTE_LENGTH;
  public static final int MAX_CONSECUTIVE_NEWLINES = L014InputSanitizer.MAX_CONSECUTIVE_NEWLINES;

  private L014InputSanitizer_PR986() {}

  public static void rejectNulAndBidi(String value, String fieldName) {
    L014InputSanitizer.rejectNulAndBidi(value, fieldName);
  }

  public static void rejectNulAndBidi(String value, String fieldName, boolean allowNewline) {
    L014InputSanitizer.rejectNulAndBidi(value, fieldName, allowNewline);
  }

  public static String sanitizeTitle(String title) {
    return L014InputSanitizer.sanitizeTitle(title);
  }

  public static String sanitizeTargetName(String targetName) {
    return L014InputSanitizer.sanitizeTargetName(targetName);
  }

  public static String sanitizeContent(String content) {
    return L014InputSanitizer.sanitizeContent(content);
  }

  public static String sanitizeReason(String reason) {
    return L014InputSanitizer.sanitizeReason(reason);
  }

  public static String sanitizeOptionalResolution(String resolution) {
    return L014InputSanitizer.sanitizeOptionalResolution(resolution);
  }

  static String normalizeAndBoundNewlines(String input) {
    return L014InputSanitizer.normalizeAndBoundNewlines(input);
  }

  /**
   * @deprecated Persistence-time HTML entity escaping is removed to prevent double-escaping;
   *     escape only at the output layer ({@link L014InputSanitizer#toJson} / {@link
   *     L014InputSanitizer#escapeCsvCell}).
   */
  @Deprecated
  public static String escapePlainText(String input) {
    return input == null ? "" : input;
  }
}
