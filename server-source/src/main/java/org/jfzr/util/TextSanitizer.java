// 【模块职责】提供统一的 Unicode 码点安全判定、UTF-8 字节长度计算与文本双维度限长校验。
// 【上游入口与下游输出】供聊天、社交、工单与建角等非 Astra 文本入口调用；合法返回原文，非法抛出 IllegalArgumentException。
// 【线程模型与不变量】纯无状态静态工具类，线程安全；统一拦截 NUL、ISO 控制符、BiDi/FORMAT、孤立代理对、行段分隔符与非字符。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更校验规则后运行 L150StringSanitizationTest 与 ChatSenderSanitizationRegression。
package org.jfzr.util;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

public final class TextSanitizer {
  private TextSanitizer() {}

  public static boolean isDisallowedCodePoint(int cp) {
    if (cp == 0 || !Character.isValidCodePoint(cp)) {
      return true;
    }
    if (Character.isISOControl(cp)) {
      return true;
    }
    int type = Character.getType(cp);
    if (type == Character.FORMAT || type == Character.SURROGATE) {
      return true;
    }
    if (cp == 0x2028 || cp == 0x2029) {
      return true;
    }
    return (cp >= 0xFDD0 && cp <= 0xFDEF) || ((cp & 0xFFFF) >= 0xFFFE);
  }

  public static boolean isDisallowedCodePoint(int cp, boolean allowNewlines) {
    if (allowNewlines && (cp == '\n' || cp == '\r' || cp == '\t')) {
      return false;
    }
    return isDisallowedCodePoint(cp);
  }

  public static boolean hasDisallowedCodePoint(String value) {
    return hasDisallowedCodePoint(value, false);
  }

  public static boolean hasDisallowedCodePoint(String value, boolean allowNewlines) {
    if (value == null || value.isEmpty()) {
      return false;
    }
    for (int i = 0; i < value.length(); ) {
      int cp = value.codePointAt(i);
      i += Character.charCount(cp);
      if (isDisallowedCodePoint(cp, allowNewlines)) {
        return true;
      }
    }
    return false;
  }

  public static int utf8Length(String value) {
    if (value == null || value.isEmpty()) {
      return 0;
    }
    int bytes = 0;
    for (int i = 0; i < value.length(); ) {
      int cp = value.codePointAt(i);
      i += Character.charCount(cp);
      bytes += utf8ByteLengthOfCodePoint(cp);
    }
    return bytes;
  }

  public static String validateText(String raw, int maxCodePoints, int maxUtf8Bytes) {
    return validateText(raw, maxCodePoints, maxUtf8Bytes, false);
  }

  public static String validateText(
      String raw, int maxCodePoints, int maxUtf8Bytes, boolean allowNewlines) {
    if (raw == null) {
      throw new IllegalArgumentException("Text must not be null");
    }
    if (maxCodePoints < 0 || maxUtf8Bytes < 0) {
      throw new IllegalArgumentException("Invalid text limits");
    }
    int codePoints = 0;
    int utf8Bytes = 0;
    for (int i = 0; i < raw.length(); ) {
      int cp = raw.codePointAt(i);
      i += Character.charCount(cp);
      if (isDisallowedCodePoint(cp, allowNewlines)) {
        throw new IllegalArgumentException("Text contains disallowed code point");
      }
      codePoints++;
      if (codePoints > maxCodePoints) {
        throw new IllegalArgumentException("Text exceeds max code points");
      }
      utf8Bytes += utf8ByteLengthOfCodePoint(cp);
      if (utf8Bytes > maxUtf8Bytes) {
        throw new IllegalArgumentException("Text exceeds max UTF-8 bytes");
      }
    }
    return raw;
  }

  public static boolean isValidText(String raw, int maxCodePoints, int maxUtf8Bytes) {
    return isValidText(raw, maxCodePoints, maxUtf8Bytes, false);
  }

  public static boolean isValidText(
      String raw, int maxCodePoints, int maxUtf8Bytes, boolean allowNewlines) {
    if (raw == null || maxCodePoints < 0 || maxUtf8Bytes < 0) {
      return false;
    }
    int codePoints = 0;
    int utf8Bytes = 0;
    for (int i = 0; i < raw.length(); ) {
      int cp = raw.codePointAt(i);
      i += Character.charCount(cp);
      if (isDisallowedCodePoint(cp, allowNewlines)) {
        return false;
      }
      codePoints++;
      utf8Bytes += utf8ByteLengthOfCodePoint(cp);
      if (codePoints > maxCodePoints || utf8Bytes > maxUtf8Bytes) {
        return false;
      }
    }
    return true;
  }

  public static String decodeStrictUtf16Le(byte[] bytes, int offset, int length) {
    if (bytes == null) {
      throw new IllegalArgumentException("UTF-16LE bytes must not be null");
    }
    if (offset < 0 || length < 0 || offset > bytes.length - length) {
      throw new IllegalArgumentException("UTF-16LE slice out of bounds");
    }
    if ((length & 1) != 0) {
      throw new IllegalArgumentException("UTF-16LE byte length must be even");
    }
    if (length == 0) {
      return "";
    }
    String decoded;
    try {
      decoded =
          StandardCharsets.UTF_16LE
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(bytes, offset, length))
              .toString();
    } catch (CharacterCodingException ex) {
      throw new IllegalArgumentException("Malformed UTF-16LE input", ex);
    }
    for (int i = 0; i < decoded.length(); ) {
      int cp = decoded.codePointAt(i);
      i += Character.charCount(cp);
      if (cp == 0 || Character.getType(cp) == Character.SURROGATE) {
        throw new IllegalArgumentException("UTF-16LE payload contains NUL or isolated surrogate");
      }
    }
    return decoded;
  }

  public static String truncateByCodePoints(String value, int maxCodePoints, int maxUtf8Bytes) {
    if (maxCodePoints < 0 || maxUtf8Bytes < 0) {
      throw new IllegalArgumentException("Invalid truncation limits");
    }
    if (value == null || value.isEmpty() || maxCodePoints == 0 || maxUtf8Bytes == 0) {
      return "";
    }
    int codePoints = 0;
    int utf8Bytes = 0;
    int endIndex = 0;
    while (endIndex < value.length()) {
      int cp = value.codePointAt(endIndex);
      int cpBytes = utf8ByteLengthOfCodePoint(cp);
      if (codePoints + 1 > maxCodePoints || utf8Bytes + cpBytes > maxUtf8Bytes) {
        break;
      }
      codePoints++;
      utf8Bytes += cpBytes;
      endIndex += Character.charCount(cp);
    }
    return endIndex == value.length() ? value : value.substring(0, endIndex);
  }

  private static int utf8ByteLengthOfCodePoint(int cp) {
    if (cp <= 0x7F) {
      return 1;
    }
    if (cp <= 0x7FF) {
      return 2;
    }
    if (cp <= 0xFFFF) {
      return Character.isSurrogate((char) cp) ? 1 : 3;
    }
    return 4;
  }
}
