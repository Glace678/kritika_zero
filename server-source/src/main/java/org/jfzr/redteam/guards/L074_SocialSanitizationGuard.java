// 【模块职责】提供全社交文本、多行邮件正文、建角角色名与日志输出的统一消毒与校验胶囊。
// 【上游入口与下游输出】供 CharacterLifecycle、MailSync、师徒/组队/PvP/团本等社交入口接线调用，输出无害化文本或阻断非法输入。
// 【线程模型与不变量】无状态纯函数工具类，线程安全；按 Unicode 码点计数不切碎代理对，拦截全部 C0/C1/DEL/FORMAT/孤立代理项并执行 Flash HTML 转义。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后执行 server-source/build.py 与 org.jfzr.redteam.fuzz.L074_ChatWhisperChannelFuzzTest 全矩阵校验。
package org.jfzr.redteam.guards;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;

/**
 * L074 统一社交文本、建角名称与日志安全消毒胶囊。
 *
 * <p>零冲突独立封装，不修改存量类与 Astra 禁区；后续各业务入口可按 1 行补丁方式接入。
 */
public final class L074_SocialSanitizationGuard {
  public static final int MIN_CHARACTER_NAME_CODE_POINTS = 2;
  public static final int MAX_CHARACTER_NAME_CODE_POINTS = 16;
  public static final int MAX_LOG_CODE_POINTS = 512;

  private static final int LINE_SEPARATOR = 0x2028;
  private static final int PARAGRAPH_SEPARATOR = 0x2029;
  private static final int ANSI_ESC = 0x1B;
  private static final String LOG_NULL_PLACEHOLDER = "<null>";
  private static final String LOG_TRUNCATED_SUFFIX = "...(truncated)";

  private static final Set<String> RESERVED_NAME_WORDS =
      Set.of("gm", "admin", "administrator", "system", "官方", "客服", "管理员", "系统");

  private L074_SocialSanitizationGuard() {}

  /**
   * 校验并消毒单行社交文本（如邮件标题、组队标题、房间名、团本标题、师徒公告等）。
   *
   * @param raw 原始输入文本
   * @param maxCodePoints 允许的最大 Unicode 码点数（非负）
   * @return 经 Flash HTML 转义（{@code & < >}）后的安全单行文本
   * @throws IllegalArgumentException 输入为 null、超出码点上限或包含任意非法控制/格式/代理字符时抛出
   */
  public static String sanitizeSingleLineText(String raw, int maxCodePoints) {
    return sanitizeTextInternal(raw, maxCodePoints, false);
  }

  /**
   * 校验并消毒多行社交文本（如邮件正文、公告正文等），仅允许纯 {@code \n} 换行并严格拒绝 {@code \r}。
   *
   * @param raw 原始输入文本
   * @param maxCodePoints 允许的最大 Unicode 码点数（非负）
   * @return 经 Flash HTML 转义（{@code & < >}）后的安全多行文本
   * @throws IllegalArgumentException 输入为 null、超出码点上限或包含 {@code \r} 及其他非法字符时抛出
   */
  public static String sanitizeMultiLineText(String raw, int maxCodePoints) {
    return sanitizeTextInternal(raw, maxCodePoints, true);
  }

  /**
   * 校验建角角色名，对齐 {@code P12TownRenameGivenNameService.isValidName} 白名单，
   * 并强化 Unicode NFKC 归一化一致性与保留词禁止。
   *
   * @param rawName 原始建角请求角色名
   * @return 通过校验的合法角色名
   * @throws IllegalArgumentException 名称为空、非 NFKC 规范、越界、含非法字符或命中保留词时抛出
   */
  public static String validateCharacterCreateName(String rawName) {
    String violation = findCharacterNameViolation(rawName);
    if (violation != null) {
      throw new IllegalArgumentException(violation);
    }
    return rawName;
  }

  /**
   * 判断建角角色名是否满足白名单、NFKC 与保留词策略。
   *
   * @param rawName 原始建角请求角色名
   * @return 合法返回 {@code true}，否则返回 {@code false}
   */
  public static boolean isValidCharacterCreateName(String rawName) {
    return findCharacterNameViolation(rawName) == null;
  }

  /**
   * 将任意外部输入无害化为单行安全日志文本，转义 {@code \r \n \t}、ANSI ESC 以及全部控制/格式/孤立代理字符，
   * 彻底阻断 CRLF 日志伪造与终端转义注入。永不抛出异常。
   *
   * @param raw 原始日志字段文本（允许为 {@code null}）
   * @return 安全单行日志字符串
   */
  public static String sanitizeForLog(String raw) {
    if (raw == null) {
      return LOG_NULL_PLACEHOLDER;
    }
    StringBuilder out = new StringBuilder(Math.min(raw.length() + 16, 1024));
    int offset = 0;
    int codePoints = 0;
    while (offset < raw.length()) {
      if (codePoints >= MAX_LOG_CODE_POINTS) {
        out.append(LOG_TRUNCATED_SUFFIX);
        break;
      }
      int cp = raw.codePointAt(offset);
      appendEscapedLogCodePoint(out, cp);
      offset += Character.charCount(cp);
      codePoints++;
    }
    return out.toString();
  }

  /**
   * 判断单个 Unicode 码点是否为被禁止的控制符、格式符、行/段分隔符或孤立代理项。
   *
   * @param codePoint Unicode 码点
   * @param allowNewline 是否允许纯 {@code \n}（仅多行文本模式为 {@code true}）
   * @return 禁止返回 {@code true}
   */
  public static boolean isForbiddenCodePoint(int codePoint, boolean allowNewline) {
    if (allowNewline && codePoint == '\n') {
      return false;
    }
    if (Character.isISOControl(codePoint)) {
      return true;
    }
    int type = Character.getType(codePoint);
    if (type == Character.FORMAT || type == Character.SURROGATE) {
      return true;
    }
    return codePoint == LINE_SEPARATOR || codePoint == PARAGRAPH_SEPARATOR;
  }

  /**
   * 执行 Flash HTML 文本实体转义（按 {@code & -> < -> >} 顺序避免二次转义）。
   *
   * @param text 已通过码点合法性检查的文本
   * @return 转义后的文本
   */
  public static String escapeFlashHtml(String text) {
    StringBuilder out = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
      if (ch == '&') {
        out.append("&amp;");
      } else if (ch == '<') {
        out.append("&lt;");
      } else if (ch == '>') {
        out.append("&gt;");
      } else {
        out.append(ch);
      }
    }
    return out.toString();
  }

  private static String sanitizeTextInternal(String raw, int maxCodePoints, boolean allowNewline) {
    if (raw == null) {
      throw new IllegalArgumentException("Text must not be null");
    }
    if (maxCodePoints < 0) {
      throw new IllegalArgumentException("maxCodePoints must be non-negative");
    }
    if (raw.length() > (long) maxCodePoints * 2L) {
      throw new IllegalArgumentException("Text exceeds maximum code unit bound");
    }
    int count = 0;
    int offset = 0;
    while (offset < raw.length()) {
      int cp = raw.codePointAt(offset);
      if (isForbiddenCodePoint(cp, allowNewline)) {
        throw new IllegalArgumentException(
            String.format(Locale.ROOT, "Forbidden code point U+%04X", cp));
      }
      offset += Character.charCount(cp);
      count++;
      if (count > maxCodePoints) {
        throw new IllegalArgumentException("Text exceeds maximum code point limit");
      }
    }
    return escapeFlashHtml(raw);
  }

  private static String findCharacterNameViolation(String rawName) {
    if (rawName == null || rawName.isEmpty()) {
      return "Character name must not be empty";
    }
    if (hasAnyForbiddenCodePoint(rawName)) {
      return "Character name contains forbidden control or format characters";
    }
    String normalized = Normalizer.normalize(rawName, Normalizer.Form.NFKC);
    if (!rawName.equals(normalized)) {
      return "Character name must be in NFKC canonical form";
    }
    int cpCount = normalized.codePointCount(0, normalized.length());
    if (cpCount < MIN_CHARACTER_NAME_CODE_POINTS || cpCount > MAX_CHARACTER_NAME_CODE_POINTS) {
      return "Character name length must be between 2 and 16 code points";
    }
    if (!hasOnlyAllowedNameChars(normalized)) {
      return "Character name contains disallowed characters";
    }
    String lower = normalized.toLowerCase(Locale.ROOT);
    for (String reserved : RESERVED_NAME_WORDS) {
      if (lower.contains(reserved)) {
        return "Character name contains reserved word";
      }
    }
    return null;
  }

  private static boolean hasAnyForbiddenCodePoint(String text) {
    int offset = 0;
    while (offset < text.length()) {
      int cp = text.codePointAt(offset);
      if (isForbiddenCodePoint(cp, false)) {
        return true;
      }
      offset += Character.charCount(cp);
    }
    return false;
  }

  private static boolean hasOnlyAllowedNameChars(String text) {
    int offset = 0;
    while (offset < text.length()) {
      int cp = text.codePointAt(offset);
      if (!isAllowedNameCodePoint(cp)) {
        return false;
      }
      offset += Character.charCount(cp);
    }
    return true;
  }

  private static boolean isAllowedNameCodePoint(int cp) {
    boolean digit = cp >= '0' && cp <= '9';
    boolean upper = cp >= 'A' && cp <= 'Z';
    boolean lower = cp >= 'a' && cp <= 'z';
    boolean cjk = cp >= 0x4E00 && cp <= 0x9FFF;
    return digit || upper || lower || cjk;
  }

  private static void appendEscapedLogCodePoint(StringBuilder out, int cp) {
    if (cp == '\r') {
      out.append("\\r");
      return;
    }
    if (cp == '\n') {
      out.append("\\n");
      return;
    }
    if (cp == '\t') {
      out.append("\\t");
      return;
    }
    if (cp == ANSI_ESC) {
      out.append("\\x1B");
      return;
    }
    if (isForbiddenCodePoint(cp, false)) {
      if (cp <= 0xFFFF) {
        out.append(String.format(Locale.ROOT, "\\u%04X", cp));
      } else {
        out.append(String.format(Locale.ROOT, "\\u{%06X}", cp));
      }
      return;
    }
    out.appendCodePoint(cp);
  }
}
