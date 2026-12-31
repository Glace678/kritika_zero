// 【模块职责】用标准 zlib 与 URL 安全 Base64 封装版本化攻略文本，双方离线交换。
// 【上下游】规范 JSON 与 KRB1- 字符串互转；导入后仍必须核对原表，字符串不能授权写游戏。
// 【不变量】严格 UTF-8、固定上限、单个压缩流；不包含玩家名、角色序列、装备归属或服务器地址。
// 【修改指南】这只是可移植表示，不是签名；不要把能解码等同攻略可信。
package org.jfzr.feature.zenith.guides;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.*;

public final class GuideShareCode {
  static final int LIMIT = 16000;

  public static String encode(String json) throws IOException {
    GuideDocument.require(json != null, "guide input required");
    byte[] raw = json.getBytes(StandardCharsets.UTF_8);
    GuideDocument.require(raw.length <= LIMIT, "guide input too long");
    var out = new ByteArrayOutputStream();
    try (var compressed = new DeflaterOutputStream(out)) {
      compressed.write(raw);
    }
    return "KRB1-" + Base64.getUrlEncoder().withoutPadding().encodeToString(out.toByteArray());
  }

  public static String decode(String code) throws IOException {
    GuideDocument.require(
        code != null && code.startsWith("KRB1-") && code.length() <= 24000,
        "not a bounded KRB1 code");
    byte[] input = decodeCanonicalPayload(code.substring(5));
    var stream = new Inflater();
    try {
      stream.setInput(input);
      byte[] output = new byte[LIMIT + 1];
      int used = 0;
      while (!stream.finished() && used < output.length) {
        int n = stream.inflate(output, used, output.length - used);
        GuideDocument.require(n > 0 || stream.finished(), "incomplete guide stream");
        used += n;
      }
      GuideDocument.require(
          stream.finished() && used <= LIMIT && stream.getRemaining() == 0,
          "invalid guide envelope");
      return StandardCharsets.UTF_8
          .newDecoder()
          .decode(ByteBuffer.wrap(output, 0, used))
          .toString();
    } catch (DataFormatException e) {
      throw new IllegalArgumentException("invalid guide compression", e);
    } catch (CharacterCodingException e) {
      throw new IllegalArgumentException("invalid guide UTF-8", e);
    } finally {
      stream.end();
    }
  }

  private static byte[] decodeCanonicalPayload(String payload) {
    int len = payload.length();
    GuideDocument.require(len >= 2 && len % 4 != 1, "invalid guide base64");
    for (int i = 0; i < len; i++) {
      GuideDocument.require(isBase64UrlChar(payload.charAt(i)), "invalid guide base64");
    }
    byte[] input = Base64.getUrlDecoder().decode(payload);
    GuideDocument.require(
        Base64.getUrlEncoder().withoutPadding().encodeToString(input).equals(payload),
        "non-canonical guide base64");
    return input;
  }

  private static boolean isBase64UrlChar(char c) {
    return (c >= 'A' && c <= 'Z')
        || (c >= 'a' && c <= 'z')
        || (c >= '0' && c <= '9')
        || c == '-'
        || c == '_';
  }

  private GuideShareCode() {}
}
