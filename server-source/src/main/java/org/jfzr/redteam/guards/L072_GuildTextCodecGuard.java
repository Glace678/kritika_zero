// 【模块职责】提供 L072 公会文本幂等限长清洗、严格 UTF-16LE 解码与 3 字节信封尾剥离守卫。
// 【上游入口与下游输出】离线由 GuildWarBankFuzzTest 验证；次日热路径接线后供 GuildGovernance、NativeWireCodec 与 GuildExpeditionService 单行委派。
// 【线程模型与不变量】无状态纯静态工具类，线程安全；转义后必满足码点/字节/换行上限，严格拒绝孤立代理、内嵌 NUL 与非法尾随字节。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改本类后运行 python3 server-source/build.py 与 GuildWarBankFuzzTest 验证全量边界断言。
package org.jfzr.redteam.guards;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Stateless security guard capsule for L072 guild text sanitization and strict UTF-16LE wire decoding.
 *
 * <p>Note: Runtime interception takes effect only after hot-path single-line wiring is completed
 * in the next-day write window (see {@code docs/redteam_audit/L072_exploit_dossier.md}).
 */
public final class L072_GuildTextCodecGuard {
  public static final int NATIVE_ENVELOPE_TRAILER_BYTES = 3;
  public static final int DEFAULT_MAX_CONSECUTIVE_NEWLINES = 2;

  private L072_GuildTextCodecGuard() {}

  /**
   * Normalizes newlines, validates raw code points, applies idempotent HTML entity escaping,
   * and enforces post-escape code point, UTF-16LE byte, and newline bounds.
   *
   * @return sanitized string within all bounds, or {@code null} if invalid or out of bounds
   */
  public static String sanitizeBoundedIdempotent(
      String raw,
      int maxCodePoints,
      int maxEscapedUtf16Bytes,
      boolean allowNewline,
      int maxNewlines) {
    if (maxCodePoints < 0 || maxEscapedUtf16Bytes < 0 || maxNewlines < 0) {
      return null;
    }
    String text = raw == null ? "" : raw;
    long rawCharCap = Math.max((long) maxCodePoints * 4L, (long) maxEscapedUtf16Bytes);
    if (text.length() > rawCharCap) {
      return null;
    }
    if (allowNewline) {
      text = text.replace("\r\n", "\n").replace('\r', '\n');
    }
    if (hasInvalidCodePoint(text, allowNewline)) {
      return null;
    }
    if (allowNewline && exceedsNewlineLimits(text, maxNewlines)) {
      return null;
    }
    String escaped = escapeIdempotent(text);
    int escapedCodePoints = escaped.codePointCount(0, escaped.length());
    long escapedUtf16Bytes = (long) escaped.length() * 2L;
    if (escapedCodePoints > maxCodePoints || escapedUtf16Bytes > maxEscapedUtf16Bytes) {
      return null;
    }
    return escaped;
  }

  /**
   * Strictly decodes a UTF-16LE byte slice using {@link CodingErrorAction#REPORT} and rejects
   * lone surrogates, malformed byte sequences, odd lengths, and embedded {@code U+0000}.
   */
  public static String decodeStrictUtf16Le(byte[] body, int offset, int byteLen) {
    if (body == null || offset < 0 || byteLen < 0 || offset > body.length - byteLen) {
      throw new IllegalArgumentException("Invalid UTF-16LE slice bounds");
    }
    if ((byteLen & 1) != 0) {
      throw new IllegalArgumentException("Odd UTF-16LE byte length: " + byteLen);
    }
    if (byteLen == 0) {
      return "";
    }
    CharsetDecoder decoder =
        StandardCharsets.UTF_16LE
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
    String decoded;
    try {
      decoded = decoder.decode(ByteBuffer.wrap(body, offset, byteLen)).toString();
    } catch (CharacterCodingException malformed) {
      throw new IllegalArgumentException("Malformed UTF-16LE sequence", malformed);
    }
    if (decoded.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Embedded NUL character in UTF-16LE string");
    }
    return decoded;
  }

  /**
   * Strips the 3-byte native envelope trailer passed through by {@code P12WaveRouter} when present,
   * strictly decodes up to {@code maxArgs} length-prefixed NUL-terminated UTF-16LE arguments,
   * and returns {@code null} on embedded NUL, lone surrogates, truncation, or trailing dirty bytes.
   */
  public static List<String> decodeWideArgsStrict(byte[] body, int maxArgs) {
    if (maxArgs < 0) {
      return null;
    }
    if (body == null || body.length == 0) {
      return List.of();
    }
    int effectiveLen = resolveEffectivePayloadLength(body.length);
    if (effectiveLen < 0) {
      return null;
    }
    List<String> out = new ArrayList<>(Math.min(maxArgs, 4));
    int pos = 0;
    while (pos < effectiveLen) {
      if (out.size() >= maxArgs || pos + 4 > effectiveLen) {
        return null;
      }
      int units = (body[pos] & 0xFF) | ((body[pos + 1] & 0xFF) << 8);
      int end = pos + 2 + units * 2;
      if (units < 1 || end > effectiveLen || body[end - 2] != 0 || body[end - 1] != 0) {
        return null;
      }
      String arg = decodeArgOrNull(body, pos + 2, (units - 1) * 2);
      if (arg == null) {
        return null;
      }
      out.add(arg);
      pos = end;
    }
    return List.copyOf(out);
  }

  private static int resolveEffectivePayloadLength(int totalLength) {
    if ((totalLength & 1) == 0) {
      return totalLength;
    }
    if (totalLength < NATIVE_ENVELOPE_TRAILER_BYTES) {
      return -1;
    }
    return totalLength - NATIVE_ENVELOPE_TRAILER_BYTES;
  }

  private static String decodeArgOrNull(byte[] body, int offset, int byteLen) {
    try {
      return decodeStrictUtf16Le(body, offset, byteLen);
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  private static boolean hasInvalidCodePoint(String value, boolean allowNewline) {
    return value.codePoints().anyMatch(c -> isDisallowedCodePoint(c, allowNewline));
  }

  private static boolean isDisallowedCodePoint(int codePoint, boolean allowNewline) {
    if (allowNewline && codePoint == '\n') {
      return false;
    }
    return Character.isISOControl(codePoint)
        || Character.getType(codePoint) == Character.FORMAT
        || Character.getType(codePoint) == Character.SURROGATE
        || codePoint == 0x2028
        || codePoint == 0x2029;
  }

  private static boolean exceedsNewlineLimits(String text, int maxNewlines) {
    int total = 0;
    int consecutive = 0;
    int consecutiveCap = Math.min(maxNewlines, DEFAULT_MAX_CONSECUTIVE_NEWLINES);
    for (int i = 0; i < text.length(); i++) {
      if (text.charAt(i) != '\n') {
        consecutive = 0;
        continue;
      }
      total++;
      consecutive++;
      if (total > maxNewlines || consecutive > consecutiveCap) {
        return true;
      }
    }
    return false;
  }

  private static String escapeIdempotent(String text) {
    StringBuilder out = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
      if (ch == '&') {
        i = appendNormalizedAmpersand(text, i, out);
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

  private static int appendNormalizedAmpersand(String text, int index, StringBuilder out) {
    if (text.startsWith("&amp;", index)) {
      out.append("&amp;");
      return index + 4;
    }
    if (text.startsWith("&lt;", index)) {
      out.append("&lt;");
      return index + 3;
    }
    if (text.startsWith("&gt;", index)) {
      out.append("&gt;");
      return index + 3;
    }
    out.append("&amp;");
    return index;
  }
}
